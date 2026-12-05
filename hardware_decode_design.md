# 硬件解码方案设计（AEmulator CE）

状态：设计稿 v3（2026-12-05）。v2：修正 OMX_TICKS 位数、单连接长轮询死锁（改双连接）、补 OMX ABI 探针与最小实现清单。v3（对照代码复核）：修正 park 文件名与回退路径、补协议线上格式（小端 + blob 4 字节对齐）与 socket 落位机制、统一双信用机制、补 FLUSH/EOS 跨连接时序与回退决策时机、修正 P2-1 哈希误配的正确性缺陷、补 M0 前提验证（设备当前离线，未能实测）。面向 aosp9（镜像 `q9c9rx`，API 28）首先落地 AVC（H.264）解码桥，逐步扩展到其他 API 级别与编码格式。

---

## 1. 背景与问题

当前 guest 视频链路为纯软解（2026-12-04 实测结论）：

```
guest NuPlayer → OMX.google.h264.decoder（软解，~0.2 fps @720×960）
  → ACodec ByteBuffer 模式 → SoftwareRenderer 拷入 gralloc（lock_ycbcr）
  → GL 桥 OP_IMAGE_BIND + OP_IMAGE_DATA 上传 YUV → host buf_fill 转 RGBA
```

瓶颈证据：

- host 侧 YUV 上传全链路很快（转换 7-25 ms、put 1 ms、往返 0-4 ms），非瓶颈；
- 解码器 30 秒仅产出 ~6 帧（`w_lock_ycbcr` 写计数停在 2，3 个 buffer 轮换）；
- NuPlayer 按音频时钟丢弃迟到的视频帧 → 系统播放器"能播完、有声、画面基本静止"。

结论：必须在 guest 之外引入宿主 SoC 的硬件解码器（host 侧 `MediaCodec`），guest 侧只保留协议转发与格式搬运。

## 2. 目标与非目标

**目标**

1. aosp9（API 28）guest 中 AVC 解码走宿主硬件 `MediaCodec`，720×960 视频 **P50 ≥ 24 fps**（口径见 8/13 节；最坏时延 43 ms 略超 24 fps 的 41.7 ms 预算，靠 P2-1 优化兜底）；
2. guest 媒体框架（NuPlayer/ACodec/BufferQueue/SurfaceFlinger）零改动——只替换一个 OMX 插件库；
3. 硬解码器初始化失败时自动回退到原软解（不比现状更差）；
4. 复用既有机制：引擎 overlay（`TreeFixer.installNative64`）、unix socket 服务（`UnixServer`，同 `CameraFeed`）、gralloc 写计数（`gralloc_wrap`）。

**非目标（本期）**

- 音频解码（软解压力小，维持 `OMX.google.aac.decoder` 等不变）；
- 硬编码、录屏转码；
- API 31+（OMX 已被移除，见第 11 节 Phase 3）；
- 零拷贝（见第 10 节 Phase 2 优化，本期先不做）。

## 3. 方案候选与选型

| 候选 | 思路 | 评估 |
|---|---|---|
| **A. OMX 解码器 shim 桥（选定）** | 用桥接实现替换 guest 的 `libstagefright_soft_avcdec.so`，压缩流经 socket 送宿主硬解，YUV 帧回填输出 buffer | guest 媒体框架零改动；与既有 overlay/socket/gralloc 机制完全同构；风险集中在 shim 的 OMX ABI 实现上 |
| B. C2/OMX HAL 桥 | 在宿主实现 `android.hardware.media.c2@1.0` HAL，guest 走标准 HAL 代理 | C2 HAL 生命周期/BufferCache/binder-hwbinder 透传复杂度极高；且 API 28 的默认路径仍是 OMX，收益不成比例 |
| C. 改 guest framework | 修改 `framework.jar`/`libstagefright` 插入桥接层 | 改动面大、难维护、破坏"镜像树最小修改"原则；不采用 |
| D. 共享内存直通 | memfd fd 经 SCM_RIGHTS 过 socket，宿主直接写 guest buffer | 不是独立方案，作为 A 的 Phase 2 优化项（见第 10 节） |

选 A。核心洞察：**当前软解路径中，"解码器输出 YUV byte buffer → SoftwareRenderer 拷入 gralloc → GL 桥上传"的后半段已经全部工作正常**，只需把"产出 YUV byte buffer"这一步从 guest 软解换成"宿主硬解 + socket 回传"。

## 4. 总体架构

```
┌─ guest mediaserver 进程（OMX 路径）────────────────────────────────────┐
│  NuPlayer → ACodec → [libstagefright_soft_avcdec.so ← 引擎 overlay 替换] │
│                          │ 输入: Annex-B 压缩流（OMX 输入 buffer）      │
│                          │ 输出: OMX_COLOR_FormatYUV420Planar byte buf  │
│                          ▼                                             │
│            /dev/socket/aemu_codec = root/dev/socket/aemu_codec          │
└──────────────────────────────────┬────────────────────────────────────┘
                                   │ 小端 8 字节包头 + blob（见 7 节）
┌─ host :vm 进程 ──────────────────▼────────────────────────────────────┐
│  CodecHost（Kotlin 服务，复用 CameraFeed/UnixServer 模式）              │
│    每个解码实例一个工作线程：MediaCodec 同步模式（宿主硬编解码器）      │
│    输出 getOutputImage() → 重打包为紧凑 YU12 → 回传 guest              │
└────────────────────────────────────────────────────────────────────────┘
                                   │
              （下游不变）ACodec SoftwareRenderer → gralloc_wrap 写计数
                        → GL 桥 OP_IMAGE_BIND/DATA → host 转 RGBA 上屏
```

宿主侧新增 Kotlin 服务 `CodecHost`（`app/src/main/java/app/aemu/core/CodecHost.kt`），由 `GuestVm` 与其他服务一起启动并监听 `paths.socket("aemu_codec")`。

**socket 落位机制（已对照代码确认）**：`VmPaths.socket(name) = File(root, "dev/socket/$name")`（`ImageStore.kt:29`），宿主监听的就是镜像根目录下的真实文件；guest 侧 C 常量 `AEMU_CODEC_SOCKET = "/dev/socket/aemu_codec"` 与 GL 桥的 `AEMU_GL_SOCKET`（`common.h:8`）同理——guest 的 rootfs 根即该目录，**不需要 runner 增加路径映射**。`TreeFixer.makeDevNodes()`（`TreeFixer.kt:860-863`）已在每次启动创建 `dev/socket/`，CodecHost 只需在 fixup 之后启动（对齐 `GlHost.start` 的时序）。

## 5. guest 侧：OMX 桥接组件（shim）

### 5.1 注入机制（复用引擎 overlay）

- 产物命名：`system#lib64#libstagefright_soft_avcdec.so`，放入 `app/src/main/assets/engines/n64-<tag>/` 层。预判 tag 24–30 的镜像含该库（OMX 平台软解在 S/API 31 起移除），但**以各 tag 镜像实测为准**——overlay 只对实际含该文件的 tag 产出（见第 12 节）。
- `TreeFixer.installNative64`（`TreeFixer.kt:560-565`）现有行为已满足：目标文件先 park 再覆盖。**注意 park 名沿用 asset 文件名，不是裸文件名**——`val parked = File(root, "system/.aemu-parked/$n")` 中 `n = "system#lib64#libstagefright_soft_avcdec.so"`，故原件落在 `system/.aemu-parked/system#lib64#libstagefright_soft_avcdec.so`（含 `#`）。回退路径必须按此拼装；且 `if (!parked.exists())` 意味着重复启动不会覆盖首次 park 的原件。
- 组件名保持 `OMX.google.h264.decoder` 不变，`media_codecs_google_video.xml` 与 `media_codecs_performance.xml` 无需修改，`MediaCodecList` 的选择逻辑不受影响。

### 5.2 组件实现

**ABI 入口**：AOSP 软解插件导出

```c
SoftOMXComponent* createSoftOMXComponent(const char* name,
    const OMX_CALLBACKTYPE* callbacks, OMX_PTR appData, OMX_COMPONENTTYPE** component);
```

- 不继承 AOSP 的 `SoftOMXComponent`/`SimpleSoftOMXComponent`（C++ 类 ABI 依赖 guest 的 `libstagefright.so` 布局，跨 API 版本脆弱）。**直接实现平铺的 `OMX_COMPONENTTYPE` 回调表**（纯 C 风格，只依赖 NDK 自带的 `OMX_Core.h`/`OMX_Video.h`），对目标 tag 逐一编译验证。入口符号仍名 `createSoftOMXComponent`（加载链为 `OMXStore` → `SoftOMXPlugin`/`libstagefrighthw` → dlopen 插件库 → dlsym；M0 需实测该版本确由 `libstagefright_soft_avcdec.so` 导出）。
- **前提待核实（M2 第一件事）**：`OMXStore::makeComponentInstance`（API 24–30 各版本）是否只消费出参 `*component`、忽略返回的 `SoftOMXComponent*` 指针。若某版本会对返回指针调用虚方法，平铺实现会在插件加载即崩。缓解：M2 先做 ABI 探针——空组件（仅正确应答 GetHandle/FreeHandle 与状态机空转）被 mediaserver 加载并完成一轮 create/destroy 不崩，再展开实现；若探针失败，回退方案是 vendored AOSP 头文件 + 插件运行时 `DT_NEEDED libstagefright.so` 复用真 `SoftOMXComponent` 基类（按 tag 编译）。
- **OMX 最小实现清单**（ACodec 对软解的实际调用面，缺一项即失败）：
  - 命令：`SetState`（Loaded↔Idle↔Executing↔Pause 全序列 + Flush）、`EmptyThisBuffer`/`FillThisBuffer` 及对应 Done 回调；
  - 缓冲：`UseBuffer`/`AllocateBuffer`/`FreeBuffer`（两端口）、`OMX_IndexParamPortDefinition`（get/set，含 buffer 数协商）；
  - 查询/设置：`OMX_IndexParamStandardComponentRole`、`OMX_IndexParamVideoInit`/`PortFormat` 枚举（index 0..n）、`OMX_IndexParamVideoPortFormat`/`ConfigVideoPortFormat`、`OMX_IndexParamVideoAvc`（profile/level 探测）、`OMX_IndexConfigVideoAVCIntraPeriod` 等 ACodec 会读的配置项要容忍未知 Index 返回 `OMX_ErrorUnsupportedIndex`（软解同样如此，ACodec 有预期）；
  - `OMX_IndexParamCompBufferSupplier` 应答 `OMX_ErrorUnsupportedIndex` 或正确的 buffer supplier 语义（ACodec 据此决定 buffer 分配方）；
  - 事件：`OMX_EventCmdComplete`、`OMX_EventPortSettingsChanged`、`OMX_EventError`、`OMX_EventBufferFlag`。
- **回退**：`dlopen("/system/.aemu-parked/system#lib64#libstagefright_soft_avcdec.so")` 拿到原始 `createSoftOMXComponent`（park 名见 5.1）；
- **回退决策时机**：必须在 `createSoftOMXComponent` 内**一次性、同步**完成——连两条 socket、`HELLO`+`CREATE`（带 200 ms 超时），成功则走桥接实现；失败则当场创建原软解组件并把它的 `OMX_COMPONENTTYPE*` 回填出参，此后该实例的所有 OMX 调用纯转发。**禁止在播放中途切换模式**：两套状态机（buffer 分配、端口协商、回调链）无法热切换，中途切换必然泄漏 buffer 或错发回调。

**端口布局**（与现路径对齐，`ACodec`/`SoftwareRenderer` 无需适配）：

- 输入端口：byte stream（Annex-B，含 start code），buffer 数 4，`nBufferSize` 沿用原定义（如 8192×k，按 `OMX_IndexParamPortDefinition` 应答）；
- 输出端口：`OMX_COLOR_FormatYUV420Planar`，`nStride = nFrameWidth`、`nSliceHeight = nFrameHeight`（紧凑无 padding）；
- 支持 `OMX_IndexParamVideoPortFormat`、`OMX_IndexConfigVideoPortFormat` 查询（NuPlayer 用它探测解码格式）。

**线程模型**（每个实例）：

- OMX 事件线程：处理 `EmptyThisBuffer/FillThisBuffer` 队列，向宿主排队输入、登记待填输出；
- 桥接线程 ×2：**每实例两条 socket 连接**（见第 7 节）——控制连接（请求-应答 + 宿主主动事件）与帧连接（流水线化 DEQUEUE）；
- 回调线程：按 OMX 约定通过 `callbacks->EventHandler` 投递 `OMX_EventCmdComplete`（StateTransition/Flush）、`OMX_EventPortSettingsChanged`、`OMX_EventBufferFlag`。

### 5.3 输出回填（关键路径）

`FillThisBuffer` 交给 shim 的输出 byte buffer 后：

1. 帧连接线程发一条流水线化的 `OP_CODEC_DEQUEUE`（带 `u32 seq`），宿主在帧就绪时以 `OP_CODEC_FRAME(seq)` 应答（紧凑 YU12，w/h/PTS）；
2. 按 `nStride=w` 写入 Y 平面、U/V 平面（各 `h/2` 行、行宽 `w/2`）；
3. 触发 `callback->EmptyBufferDone/FillBufferDone`——此后 `ACodec` 走既有 ByteBuffer→`SoftwareRenderer`→gralloc 路径，`gralloc_wrap.w_lock_ycbcr` 写计数自动递增，GL 桥现有 `wanted` 门控逻辑原样生效。

**本阶段不需要改 gralloc_wrap 和 GL 桥的任何代码。**

## 6. host 侧：CodecHost 服务

**位置**：`:vm` 进程，`GuestVm` 启动，Kotlin 实现。**实现范式以 `CameraFeed` + `UnixServer` 为准**（native guest HAL ↔ Kotlin unix socket 二进制帧，已含小端 `ByteBuffer` 先例，见 `CameraFeed.kt:141-144`），而非 `Sensors`（FIFO）或 `GlHost`（native .so）。

**职责**：

- accept `paths.socket("aemu_codec")` 的连接；每实例两条连接（控制 + 帧，见第 7 节），按首包类型（`HELLO`=控制 / `ATTACH`=帧）归组，便于 per-instance 隔离与崩溃恢复；
- 每实例一个工作线程：`MediaCodec.createDecoderByType("video/avc")` 同步模式；
- 输入：`queueInputBuffer`（Annex-B 直传；SPS/PPS 作为内联 NAL 或 `BUFFER_FLAG_CODEC_CONFIG`，见 9.1）；configure 时按 guest 端口声明的 `nBufferSize` 设置 `MediaFormat.KEY_MAX_INPUT_SIZE`，避免大 NAL 超出宿主 input buffer 容量（见 9.1）；
- 输出：`getOutputImage()` 读取三平面（与设备内部半平面/packed 布局解耦），重打包为紧凑 YU12（一次拷贝），`releaseOutputBuffer(false)`；
- 色彩元数据：读取输出 `MediaFormat` 的 `KEY_COLOR_RANGE` / `KEY_COLOR_STANDARD` / `KEY_COLOR_TRANSFER`；首期固定按 **BT.601 limited range** 与现有 `buf_fill` 一致，若设备报 BT.709/full 则登记差异并在 P2 前实测色彩（见第 14 节）；
- 分辨率变化：`INFO_OUTPUT_FORMAT_CHANGED` → 通知 guest 重配端口（见 9.2）；
- 实例数上限：读宿主 `MediaCodecList` 可用硬解码器数量（通常 2–4），超限时对连接回复 `CODEC_DECLINE`，guest shim 回退软解；
- 首选低功耗解码器：按 `MediaCodecInfo.CodecCapabilities.isSoftwareOnly()` / `isHardwareAccelerated()`（API 29+，宿主手机适用）过滤，避免误选 `c2.android.avc.decoder` 软解。

**线程与生命周期**：跟随 `GuestVm` 的停止流程销毁全部实例（`MediaCodec.stop/release`），确保镜像停止后不泄漏宿主编解码器；工作线程用独立的 `HandlerThread`，不阻塞 GL 桥线程。

## 7. 桥接协议

独立于 GL 桥（不复用其连接，避免与逐帧图像流量互相阻塞），但**复用 GL 桥的 8 字节包头风格**（`put32(op); put32(total)`，见 `guest.c:113-119`）。操作码占用新 enum（与 GL 桥 `OP_*` 0x4000 段区分，建议 0x6000 段）。

**线上格式（必须写死，宿主是 Kotlin 新实现，不像 GL host 是共享 C 头）**：

- 所有 `u32/u64/float` 均为**小端**：guest 的 `put32/put64` 是 `memcpy` 原生字节序（arm64），Kotlin 侧必须 `ByteBuffer.order(ByteOrder.LITTLE_ENDIAN)`（先例 `CameraFeed.kt:142`）；
- blob 沿用 `putblob`：`u32 length` + 数据 + **补齐到 4 字节的零填充**（`guest.c:120-129`），`total` 含 padding；宿主读完后必须跳过 `(4 - (len & 3)) & 3` 字节，否则后续包错位；
- 包头 `total` 是整个包的字节数（含 8 字节头），接收方按 total 分帧；单帧 YU12 blob 约 1 MB，需把 socket 缓冲区调大（GL 桥已 `setsockopt(SO_SNDBUF/SO_RCVBUF)`，`guest.c:1049-1050`）。

**连接拓扑：每个解码实例两条连接**。原因：DEQUEUE 是长轮询（宿主可能等待任意久才回帧），若与控制请求共用一条流式连接，长轮询未决期间 QUEUE 无法发出，输入会被卡死。两条连接解耦后，控制连接上 host→g 的主动事件也不受帧等待干扰：

- **控制连接**（首包 `HELLO`）：`CREATE/CONFIG/QUEUE/FLUSH/STOP`——严格请求-应答；`OP_CODEC_INPUT_AVAIL` 是宿主在此连接上的主动推送（只携带**增量信用**，见 9.5）；
- **帧连接**（首包 `ATTACH(handle)`）：`OP_CODEC_DEQUEUE` 请求可流水线化（shim 为每个待填输出 buffer 各发一条，带 `u32 seq`），宿主按帧就绪顺序逐条应答；`OP_CODEC_FLUSH` 时宿主对所有未决 DEQUEUE 回 `FLUSHED`。

| 操作码 | 方向 | 载荷 | 说明 |
|---|---|---|---|
| `OP_CODEC_HELLO` | g→h→g | `u32 proto_ver` → `u32 accepted` | 握手；宿主不可用时报错并触发 shim 回退 |
| `OP_CODEC_CREATE` | g→h→g | `u32 mime_id(AVC)` → `u64 handle` / 错误码 | 创建宿主 MediaCodec 实例；随后 shim 在同一监听口建立第二条连接（帧连接），首个包 `OP_CODEC_ATTACH(handle)` |
| `OP_CODEC_ATTACH` | g→h→g | `u64 handle` → `u32 ok` | 帧连接绑定到实例（见上） |
| `OP_CODEC_CONFIG` | g→h | `u64 handle`, blob(csd) | 可选：显式 csd-0/1（SPS/PPS） |
| `OP_CODEC_QUEUE` | g→h→g | `u64 handle`, `u64 pts_us`, `u32 flags`, blob(NAL) → `u32 credit_left` | 输入压缩流；flags: `CFG=1, EOS=2`；`credit_left` 是**处理后宿主剩余信用槽位**（唯一权威值，见 9.5） |
| `OP_CODEC_DEQUEUE` | g→h→g（帧连接，可多条未决） | `u64 handle`, `u32 seq` → `u32 seq`, `u32 status`, `u64 pts_us`, `u32 w,u32 h`, blob(YU12) | 取一帧；status: `FRAME=0, FORMAT_CHANGED=1, EOS=2, FLUSHED=3` |
| `OP_CODEC_FLUSH` | g→h→g | `u64 handle` → `u32 ok` | seek/flush 同步；**跨连接时序**：宿主先在帧连接对所有未决 DEQUEUE 回 `FLUSHED` 并刷完，再在控制连接回 `ok`（见 9.3） |
| `OP_CODEC_STOP` | g→h | `u64 handle` | 停止并释放（无应答，连接随后关闭） |
| `OP_CODEC_INPUT_AVAIL` | h→g | `u64 handle, u32 credit_delta` | 宿主释放 input buffer 的**增量唤醒**（不带绝对剩余值，只是提示 shim 重发挂起的输入；绝对信用以 `credit_left` 为准，见 9.5） |

**时序示例（正常播放）**：

```
控制连接: HELLO → CREATE(handle) → [CONFIG csd]
帧连接  : ATTACH(handle)
loop: OMX EmptyThisBuffer → OP_CODEC_QUEUE(nal) → credit_left（唯一权威信用值）
      OMX FillThisBuffer(output buf) → OP_CODEC_DEQUEUE(seq) → OP_CODEC_FRAME(seq) 回填
      （N 个输出 buffer ⇒ 最多 N 条未决 DEQUEUE，天然形成输出窗口）
seek: OMX Flush → OP_CODEC_FLUSH → 未决 DEQUEUE 依次收 FLUSHED → 收 ok
      → 回 OMX_EventCmdComplete(Flush)
eos : OP_CODEC_QUEUE(flags=EOS) → 某条未决 DEQUEUE 收 status=EOS
      → shim 对其余输出 buffer 打 OMX_BUFFERFLAG_EOS
```

**DEQUEUE 语义**：shim 的 OMX 输出端口是"预填"模型——ACodec 会提前把 N 个输出 buffer 压给 shim；shim 为每个待填 buffer 发一条 DEQUEUE 并记住 seq→buffer 映射，帧到达后按 seq 回填，无帧时 buffer 挂起（对应请求由宿主长轮询持有）。shim 桥接线程始终可自由收发控制连接，输入不被阻塞。

## 8. 数据通路与拷贝开销（Phase 1）

720×960 单帧 YU12 ≈ 1.04 MB。每帧路径：

| 步骤 | 拷贝 | 预估耗时 |
|---|---|---|
| 宿主硬解（SoC 硬件） | — | 3-10 ms |
| `getOutputImage` → 重打包 YU12（host） | 1 | 1-3 ms |
| socket host→guest blob | — | 1-4 ms |
| shim 写入输出 byte buffer | （即上面 blob 的目标，直接写入） | ~1 ms |
| ACodec `SoftwareRenderer` 拷入 gralloc | 1 | 2-4 ms |
| GL 桥读回 YU12 → 上传 host（现有路径） | 1 | 2-5 ms |
| host `buf_fill` YUV→RGBA（现有路径） | 1 | 7-16 ms |

合计每帧约 18-43 ms（**串行上界**；P50 预计 20-28 ms，因硬解与 GL 桥转换在不同进程/线程可部分重叠）。对照预算：24 fps = 41.7 ms、30 fps = 33.3 ms。因此 **Phase 1 的目标定为 P50 ≥ 24 fps（第 2/13 节）**，最坏 43 ms 会偶发丢 1 帧；稳定 30 fps 需 P2-1 省掉 7-16 ms 的重复转换后再评估。硬解释放了软解时占满的 QEMU 拦截线程。**与现路径相比唯一的净增量是 host→guest 的一次 YU12 传输与 repack**，其余步骤已存在。

## 9. 关键流程细节

### 9.1 CSD 与码流格式

- OMX 软解输入是带 start code 的 Annex-B；宿主 `MediaCodec` AVC 输入同样接受 Annex-B。
- SPS/PPS：NuPlayer 通常把 csd 作为首个输入 buffer（`OMX_BUFFERFLAG_CODECCONFIG`）送入。shim 收到 `CODECCONFIG` buffer → `OP_CODEC_CONFIG` 或按 `flags=CFG` 的 `OP_CODEC_QUEUE` 转发；若上层直接内联在流里，也一并转发（宿主 MediaCodec 能解析内联 SPS/PPS）。两路都支持，以实测为准。
- 转义：确保 shim 不拆包重组 NAL（按上层给的原样转发），避免丢 AU 边界。
- 输入 buffer 容量：guest OMX 输入端口声明的 `nBufferSize`（AOSP 软解常见 64–256 KB）可能超过宿主 MediaCodec 默认 input buffer。configure 时设 `MediaFormat.KEY_MAX_INPUT_SIZE` ≥ 该值；若单个 blob 仍超出宿主实际 `inputBuffer.capacity()`，宿主负责按 NAL 边界分片并重组后再 `queueInputBuffer`（分片逻辑放宿主，避免 shim 拆 AU）。

### 9.2 分辨率变化 / 自适应播放

1. 宿主收到 `INFO_OUTPUT_FORMAT_CHANGED` → 从帧连接的某条未决 `OP_CODEC_DEQUEUE` 以 `status=FORMAT_CHANGED, w, h` 应答；
2. shim 向 ACodec 发 `OMX_EventPortSettingsChanged(output port)`；
3. ACodec 走标准流程：暂停→`OMX_IndexParamPortDefinition` 查询新尺寸（shim 如实应答 w/h/stride）→重新分配输出 buffer→恢复。原软解支持的流程全部保留。

### 9.3 Seek / Flush / EOS

- `OMX_StateFlush` 命令 → shim 清空内部队列 + `OP_CODEC_FLUSH` + 等宿主确认后才回 `OMX_EventCmdComplete(OMX_CommandFlush)`。**跨连接严格顺序**：宿主收到 FLUSH → 停止喂新输入 → 帧连接上给每条未决 DEQUEUE 回 `FLUSHED`（并确认这些应答已写入 socket）→ 丢弃解码器缓存帧 → 控制连接回 `ok` → shim 才放行新输入。若 `ok` 早于 `FLUSHED`，shim 会误把 seek 前的旧帧当作 seek 后的帧回填，出现串台；
- EOS：`OMX_BUFFERFLAG_EOS` → `OP_CODEC_QUEUE(flags=EOS)` → 宿主 `queueInputBuffer(..., BUFFER_FLAG_END_OF_STREAM)` → 排空所有在途帧后把实例置为 `EOS_PENDING` 状态；**下一条** `OP_CODEC_DEQUEUE`（无论当时是否已有未决请求）回 `status=EOS`，且后续所有 DEQUEUE 都回 EOS，直到 STOP——EOS 不能只投递一次，否则当所有未决 DEQUEUE 已被耗尽时 EOS 将永远丢失，NuPlayer 无法结束播放。shim 收到 EOS 后对剩余输出 buffer 打 `OMX_BUFFERFLAG_EOS`。

### 9.4 PTS 与音视频同步

- `OMX nTimeStamp` ↔ `MediaCodec.presentationTimeUs`：AOSP 已把 `OMX_TICKS` 定义为 `int64_t`（nTimeStamp 为 64 位 µs，与 Khronos 原始高低位结构不同），因此协议侧 `u64 pts_us` **可原样进 `nTimeStamp`，无截断/溢出转换**；shim 只需在编译期断言 `sizeof(OMX_TICKS) == 8`，个别 tag 若头文件是 Khronos 原始定义则按高低位拆装；
- NuPlayer 仍按音频时钟决定丢弃视频帧——硬解跟得上后丢帧自然消失，无需改 NuPlayer。

### 9.5 流控

- 输入：**单一信用模型**，避免绝对值与增量推送混叠。`OP_CODEC_QUEUE` 应答 `credit_left` 是唯一权威值（宿主计数：初始 = MediaCodec 可排队 input buffer 数，每收一条 -1，每次 `dequeueInputBuffer` +1）；shim 只在 `credit_left > 0` 时继续转发，为 0 时把 OMX 输入 buffer 挂起。`OP_CODEC_INPUT_AVAIL` 只作为"信用从 0 回补"的唤醒通知（`credit_delta` 仅用于日志/断言，**不参与 shim 的计数**），shim 被唤醒后重发一条挂起的输入并根据新的 `credit_left` 决定是否继续。这样推送丢失/乱序都不会破坏状态机；
- 输出：未决 `OP_CODEC_DEQUEUE` 数量即窗口（= ACodec 输出端口 buffer 数，4-8）；宿主 MediaCodec 出帧快于 shim 消费时最多缓存 2 帧（约 2 MB），超过则等待未决请求，防止 host 侧内存膨胀。

## 10. Phase 2 优化路线（完成 Phase 1 后评估）

**P2-1 返回路径去重（收益最大，改动小，但须先解决键的正确性）**：硬解后的帧宿主已持有，但仍要等 guest 从 gralloc 读回再转 RGBA。可让 `buf_fill` 跳过已缓存帧的转换：codec 桥宿主侧按帧内容缓存已转好的 RGBA；shim 无从得知 SoftwareRenderer 写哪个 gralloc buffer，但 GL 桥 `OP_IMAGE_DATA` 收到的 YUV 与宿主解码输出内容一致，可用内容匹配。

- **键必须全帧且带 PTS**：`(w, h, pts_us, CRC32(全部 YU12 字节))`。全帧 1 MB 的 CRC32 约 0.3 ms，远低于省下的 7-16 ms；命中后再校验缓存条目的尺寸与 pts 一致才复用。
- **禁止用"Y 平面前 4 KB 哈希"之类前缀启发式**：静止画面、渐变/淡入、同一帧被重复渲染时前缀完全相同，会把 A 帧的 RGBA 贴到 B 帧上——这是**显示错误画面的正确性缺陷**，不是"漏配退化为现路径"。v2 中"漏配无害"的判断已作废。
- 缓存按 LRU 保留最近 4-8 帧（约 4-8×2.76 MB RGBA），`pts` 不同但内容相同的帧（静帧重复）仍各自成条，避免用错时序；预期省 7-16 ms/帧。

**P2-2 memfd 零拷贝（收益中，改动大）**：guest ashmem 是真 memfd（`run64.c`），可在 codec 协议加 `OP_CODEC_SHARE_FD`：shim 把输出 gralloc buffer 的 backing fd 用 `SCM_RIGHTS` 过 socket，宿主 mmap 后硬解输出直写、GL 桥读侧直读，消除 socket blob 与 SoftwareRenderer 拷贝。风险：fd 生命周期、buffer 复用时序，需要 GL 桥与 codec 桥共享 fd 表。

**P2-3 多格式扩展**：同 shim 模式复制到 `libstagefright_soft_hevcdec.so`、`libstagefright_soft_vpxdec.so`（宿主 `video/hevc`、`video/x-vnd.hevc`→`video/x-vnd.vp9`）。

## 11. Phase 3 路线：API 29+ / 31+

- **API 29-30**：`c2.android.avc.decoder`（`media.swcodec` APEX，Android 10 起）优先级高于 OMX.google。APEX 内库无法按 overlay 替换（dm-verity 校验）。方案：shim 改为注入 **vendor OMX 平台组件**——引擎层放 `system#etc#media_codecs_google_telephony.xml` 之外自定义 `media_codecs_aemu.xml` + 平台 OMX 插件 `libstagefright_aemu_codec.so`（注册 `OMX.aemu.h264.decoder`，rank 属性压过 C2 的软解 rank），`media_codecs.xml` 由 TreeFixer 追加 include。风险：API 29 的 `media_codecs.xml` include 顺序与 rank 解析需实测。
- **API 31+**：OMX 路径已删除，唯一入口是 Codec2。需要实现 **vendor C2 平台插件**（`libcodec2_aemu.so`，实现 `C2ComponentStore` + 组件，经 `libcodec2_vendor` 注册）桥到同一 CodecHost。工作量约为 OMX shim 的 2-3 倍，作为独立立项，不在本文档展开。

## 12. 构建与打包

```
native/codecbridge/
  common_codec.h      # 协议操作码、载荷布局（guest/host 各自 include 或对照实现）
  guest_shim.c        # OMX 平铺组件 + 桥接线程 + 回退逻辑
  build.sh            # sh build.sh <tag>：NDK clang --target=aarch64-linux-android<min>
                      #   产出 → app/src/main/assets/engines/n64-<tag>/system#lib64#libstagefright_soft_avcdec.so
```

- 与 grallocwrap 相同的构建产出约定（直接写引擎资产目录，`packEngines` 自动去重打包为 blobs + `engines.idx`）。
- 仅对实际含 `libstagefright_soft_avcdec.so` 的 tag 产出 overlay（预判 24-30；31+ 的 OMX 平台软解已被移除，以实测为准）；`build.sh` 应先检查引擎基线镜像中该文件存在（或由维护脚本核对），避免给不存在的路径造 overlay。
- 宿主侧 `CodecHost.kt` 与 `GuestVm.kt` 的接线属常规 Gradle 构建，无新增 so。

## 13. 验证方案

**开发期（单元/桌面）**

- 协议层 Kotlin/JVM 单测：包头编解码、`OP_CODEC_*` 载荷 round-trip、流控状态机；
- shim 的 OMX 状态机在 host 侧以桩回调自测（NDK 二进制 + minitests，跑在 host 命令行）。

**M0 前提验证（阻塞项，设备恢复在线后第一条执行）**：本轮审查时 `adb devices` 无设备，以下两点尚未实测，方案 A 完全依赖它们：

```bash
adb shell "run-as app.aemu ls -l files/images/q9c9rx/system/lib64/libstagefright_soft_avcdec.so"
adb exec-out run-as app.aemu cat files/images/q9c9rx/system/lib64/libstagefright_soft_avcdec.so > /tmp/avcdec.so
<NDK>/toolchains/llvm/prebuilt/*/bin/llvm-readelf -Ws /tmp/avcdec.so | grep createSoftOMXComponent
```

符号检查在 **PC 侧** 用 NDK 的 `llvm-readelf`（Android 设备上没有 `readelf`，`run-as ... sh -c 'readelf'` 会失败）；`adb exec-out run-as app.aemu cat` 取回的是二进制 stdout，勿用普通 `adb pull`（run-as 权限下路径不可直接 pull）。

即镜像中确有该库、且导出 `createSoftOMXComponent`（若该 tag 的软解内联在 `libstagefright_omx`/`libstagefrighthw` 或走 C2，则方案 A 的注入点不成立，需回到第 3 节重新选型）。同时经 guest shell（`app.aemu.SHELL`）执行 `dumpsys media.player` 或看播放日志，确认 `OMX.google.h264.decoder` 是当前实际选中的组件。

**设备验证（镜像 `q9c9rx`）**

1. `adb shell "run-as app.aemu ls -l files/images/q9c9rx/system/.aemu-parked/"` 确认 park 的文件名为 `system#lib64#libstagefright_soft_avcdec.so`（含 `#`）、overlay 已落位；
2. 启动镜像，播放 `test.mp4`（导入路径与解锁序列沿用 2026-12-04 记录）；
3. 查看 guest 侧 mediaserver 进程对应的 `run/*.log`（NuPlayer/ACodec/shim 均在此进程内）：确认 shim 日志（新 tag `aemu-codec`）出现 CREATE/FORMAT_CHANGED/EOS 全链路，无回退告警；
4. 帧率指标：连续截 3 张（间隔 0.5 s，先解锁）哈希应互不相同；写计数应持续递增（30 秒 ≥ 数百帧，对照软解的 ~6 帧）；
5. `dumpsys media.metrics`（guest 内）查看 `codec` 事件：解码器实例、帧数、丢帧为 0；
6. seek/暂停/后台切换/分辨率自适应（用一段含分辨率变化的多码流测试片）；
7. 回退验证：临时断开 CodecHost（或用不受支持镜像），确认自动退回软解、播放行为与现状一致。

**成功标准（与第 2/8 节口径一致）**：720×960 H.264 **P50 ≥ 24 fps、P90 ≥ 15 fps**（连续 30 s 统计逐帧到达间隔，而非仅看截图变化）；CPU 占用（guest 解码线程）显著下降（软解单线程占满 → 桥接线程 < 15%）；播放期间音频与视频持续同步（NuPlayer 无 "dropping video frame" 类日志刷屏）。

## 14. 风险与未决问题

| 风险 | 影响 | 缓解 |
|---|---|---|
| **M0 前提未验证**（设备离线）：镜像是否含 `libstagefright_soft_avcdec.so` 且导出 `createSoftOMXComponent`、`OMX.google.h264.decoder` 是否为实际选中组件 | 方案 A 注入点不成立，整个设计需重新选型 | M0 优先执行第 13 节的 `readelf`/`dumpsys media.player` 核查；不通过则转第 3 节候选 B/Phase 3 |
| OMX 平铺组件的状态机实现不完整（ACodec 期望的命令序列多） | 解码器加载失败或 hang | 严格对照 AOSP `SoftVideoDecoderOMXComponent` 的命令应答矩阵实现；开发期用 `OMXCodec`/`ACodec` 日志逐命令核对 |
| `createSoftOMXComponent` 符号/参数 ABI 在某 tag 上有差异；或某 tag 的 `OMXStore` 对插件返回的 `SoftOMXComponent*` 有额外消费（调用虚方法） | shim 加载失败或插件加载即崩 | 按 tag 单独编译；M2 先做空组件 ABI 探针（5.2），探针失败则改走 vendored 头 + 运行时链接 `libstagefright.so` 的回退实现 |
| 宿主 `getOutputImage` 对个别厂商解码器返回 null（packed 输出未走 Image） | 取不到平面 | `getOutputFormat().colorFormat` 检查；对返回 null 的实例改用 `ByteBuffer` + 按已知厂商布局 repack，或在 `CodecHost` 层直接回退软解标记 |
| 宿主硬解码器并发数不足（如相册预览同时占用） | 实例创建失败 | `CODEC_DECLINE` → shim 回退软解（每实例独立决策） |
| 分辨率切换时序竞争（FORMAT_CHANGED 与在途帧交错） | 花屏/崩溃 | flush 语义对齐（9.2/9.3），先收宿主确认再回 OMX 事件 |
| overlay 覆盖了第三方固件自带的修改版软解库 | 行为差异 | park 机制保留原件可回滚；`-own` 层固件验证一次覆盖顺序 |
| PTS 溢出/精度错位 | 音画不同步 | 协议侧 u64 为真值，实测长视频（>1 h）seek 与连续播放 |
| 宿主解码输出色彩元数据与 `buf_fill` 假定的 BT.601 limited 不一致（HD 片源常见 BT.709） | 颜色偏差（此前已修过一次颜色问题） | CodecHost 读取 `KEY_COLOR_*` 并记录；首期固定按 BT.601 limited 实测，不符则在 repack 或 `buf_fill` 加色彩矩阵分支 |
| 单个 NAL blob 超过宿主 MediaCodec input buffer 容量 | `queueInputBuffer` 抛异常、解码中断 | `KEY_MAX_INPUT_SIZE` 按端口协商；宿主按 NAL 边界分片重组（9.1） |
| 协议线上格式不一致（Kotlin 默认大端；blob 4 字节 padding 未跳过） | 所有包错位、握手即失败 | 7 节写死小端 + padding 规则；M1 单测用 guest 侧真实字节流做 round-trip |

## 15. 实施拆分

0. **M0 前提核查（阻塞，先于一切编码）**：设备恢复在线后按第 13 节确认注入点存在、`createSoftOMXComponent` 导出、`OMX.google.h264.decoder` 实际被选中；同时确认目标 tag 清单；
1. **M1 协议与宿主服务**：`common_codec.h` + `CodecHost.kt`（复用 `UnixServer`、小端 + padding 的协议栈、MediaCodec 同步封装、YU12 repack、实例管理）+ 协议单测；
2. **M2 guest shim**：平铺 OMX 组件框架（状态机、端口、命令应答）+ 桥接线程 + 回退软解；`build.sh` 按 tag 产出 overlay；
3. **M3 端到端打通**：`GuestVm` 接线 CodecHost；q9c9rx 全流程设备验证（第 13 节清单）；
4. **M4 鲁棒性**：seek/flush/EOS/分辨率变化用例、回退路径、多实例并发；
5. **M5 评估 Phase 2**：按第 10 节顺序落地 P2-1（返回路径去重），实测收益后再决定 P2-2/P2-3。
