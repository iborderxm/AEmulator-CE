# Android 7.0–17 固件的 32 位运行环境兼容方案

## 1. 背景

提交 `7860fff92706a3061a54b9675f4c7a59c220c4b3` 删除了旧 32 位引擎、AArch32 硬件执行入口和多个二进制资产，原因包括包内存在无法从本仓库源码完整审计、重建的闭源 `.so`。

当前 N64 引擎只原生执行 arm64 程序。部分 arm64 固件仍带有少量 32 位系统组件，例如：

- `audioserver` 缺失时，AudioService 等待 `media.audio_flinger`，系统无法继续启动；
- `mediaserver` 缺失时，`media.player` / `media.resource_manager` 不存在，时钟等应用可能在展开铃声或媒体 UI 时 ANR；
- `dex2oat` 只有 32 位时，首次启动编译失败或显著变慢；
- 某些 vendor 服务只有 32 位构建。

本方案不恢复旧提交中的闭源二进制，而是利用仍保留在 N64 中的 QEMU 兼容代码，接入一个**从公开源码和可审计补丁重新构建的 arm64 宿主版 qemu-arm**。

## 2. 结论与选型

一期采用：

> **arm64 N64 主引擎 + 独立 qemu-arm 用户态翻译进程 + 32 位 guest 的低地址 binder 兼容（共用 64 位 binder ABI）+ 现有 seccomp/虚拟设备兼容层。**

原因：

1. `native/guest64/*/run64.c` 已保留 ELF32 检测、QEMU 启动、信号和 `/proc` 兼容逻辑；
2. QEMU 的 `-B 0` 可保持 guest 地址与宿主地址一致，为现有 binder、ashmem 路径提供地址基础；
3. 不依赖手机是否支持 AArch32；
4. QEMU 可从公开源码构建，能够移除对旧闭源 `.so` 的依赖；
5. 不需要重新实现 ARM32 指令解释、Linux syscall 或线程/信号系统。

其中 **binder 结构 ABI 不是阻断项**：arm64 固件的 32 位进程与 64 位进程共用 64 位 binder ABI（依据见 §5.4），`bclient.c` 的结构解析无需转换。一期阻断项是**交回 32 位 guest 的指针必须低于 4 GB**；双向服务调用、FD、对象、ashmem 和大事务探针通过前，不得把 audioserver、mediaserver 的“可运行”列为已解决。

硬件 AArch32 直接执行只作为后续可选优化，不作为一期依赖。NativeBridge、libhoudini、libndk_translation 不适合作为独立 Android 系统守护进程的通用运行环境，不采用。

## 3. 支持范围

### 3.1 固件版本

只支持 Android 7.0–17：

| Android | API | N64 kernel tag |
|---|---:|---:|
| 7.0 | 24 | 24 |
| 7.1 | 25 | 25 |
| 8.0 | 26 | 26 |
| 8.1 | 27 | 27 |
| 9 | 28 | 28 |
| 10 | 29 | 29 |
| 11 | 30 | 30 |
| 12 / 12L | 31 / 32 | 31 |
| 13 | 33 | 33 |
| 14 | 34 | 34 |
| 15 | 35 | 35 |
| 16 | 36 | 36 |
| 17 | 37 | 37 |

统一支持区间为 `24..37`。`Kernel64.forApi()` 对 API 32 继续使用 Android 12 的 kernel 31 档案。

版本门禁同时覆盖：

- 新固件导入：超出范围直接拒绝；
- 已存在的越界镜像：禁止启动并给出明确提示；
- 无 `build.prop`、只能推测版本的镜像：推测结果同样必须在范围内。

一期不顺带删除 Android 5/6 的旧 profile 和资产，避免扩大改动；由统一门禁保证其不再进入导入或启动路径。后续若要清理，单独提交。

### 3.2 ABI 范围

支持：

- 主体为 arm64 的固件；
- 固件内部混合存在的 ARM32/Thumb 可执行程序及其私有库；
- 由 64 位进程间接 `execve` 的 32 位子程序，例如 dex2oat。

不支持：

- 纯 32 位固件；
- x86/x86_64/MIPS/RISC-V 固件翻译；
- 32 位 recovery；
- GB/KK 等旧引擎；
- 通过恢复旧闭源图形、相机、传感器或翻译器 `.so` 实现兼容。

### 3.3 应用范围

一期只承诺固件运行所需的 32 位系统组件，不开放完整的 32 位应用支持：

- `zygote_secondary` 继续保持关闭；
- 导入时纯 32 位应用的移除规则保持不变；
- 不恢复旧 `native32` 用户设置；
- 不承诺 32 位 WebView、游戏或应用 native 库兼容。

QEMU 通路本身可以为固件内部 exec 提供能力，但这不改变上述产品范围。以后若开放 32 位应用，必须另行设计 zygote、导入、裁剪和内存管理。

上述范围是**产品支持边界，不是进程级 ABI 沙箱**：`AEMU64_QEMU` 对整个 N64 环境生效，64 位应用理论上也可能间接触发 ARM32 `execve`。一期对此不作兼容保证，也不据此开放 32 位应用安装、zygote secondary 或应用 native 库支持。

## 4. 对历史提交的处理原则

### 4.1 可以参考的旧逻辑

可以从 `7860fff^` 参考以下设计，但应结合当前代码重新实现，而不是整文件回滚：

- `GuestRunner.env64()` 在翻译器可执行时设置 `AEMU64_QEMU`；
- `GuestVm.startService()` 只在“ELF32 且无翻译器”时跳过；
- 翻译器位于应用 native library 目录，避免从应用数据目录直接执行宿主工具；
- 32 位库路径与 64 位库路径分离。

### 4.2 禁止直接恢复的内容

不得从历史提交直接恢复：

- `libqemu_arm.so`、`libqemu_gb.so`、`libqemu_kk.so`、`libqemu_senses.so` 等旧二进制；
- 无对应源码的 GB/KK/SENSES 图形和硬件 HAL；
- `libaemushim.so` 等不属于 Android 7.0–17 N64 通路的旧 shim；
- 旧版仅依赖属性或 `/proc/cpuinfo` 的 AArch32 可用性判断。

允许保留名称 `libqemu_arm.so`，但文件必须是本次从公开源码重新构建的 **ELF64 AArch64 可执行程序**。名称中的 `arm` 表示其翻译 ARM32 guest，不表示它本身是 32 位程序。

## 5. 现有 N64 能力盘点

当前代码已经具备以下关键能力，实施时应优先复用。

### 5.1 ELF32 入口

`native/guest64/<tag>/run64.c`：

- 读取 ELF header，`EI_CLASS == ELFCLASS32` 时进入翻译路径；
- 未设置 `AEMU64_QEMU` 时报告 `32-bit program and no translator`；
- 设置后通过 qemu-arm 启动目标；
- 使用 `-B 0`，使 guest 地址与宿主地址一致；
- 使用 `-0 <argv0>` 保留 guest 进程看到的原始程序名和 linker namespace 判定依据。

### 5.2 库路径

`run64.c` 已按位数切换：

- 32 位：`/vendor/lib:/system/lib`；
- 64 位：`/vendor/lib64:/system/lib64`。

不需要在 Kotlin 层为 32 位服务单独复制一套环境变量逻辑。

### 5.3 系统调用和虚拟设备

QEMU 将 ARM32 Linux syscall 转为宿主调用后，仍进入 N64 现有兼容层：

- guest 路径重定向；
- `/proc`、`/sys` 和属性区域；
- binder/hwbinder/vndbinder；
- socket、DNS、输入、ashmem；
- 服务日志和崩溃报告。

### 5.4 ARM32/arm64 Binder ABI（已核实：arm64 固件共用 64 位 ABI）

binder 结构 ABI 由固件的内核/产品位宽决定，不是由进程位数决定。arm64 固件（`TARGET_ARCH=arm64`）运行在 64 位内核上，`TARGET_USES_64_BIT_BINDER` 为 true：其中的 32 位进程也用 64 位结构（`BINDER_WRITE_READ`=`0xc0306201`、`binder_write_read`=48、`binder_transaction_data`=64、offsets=8 字节、`flat_binder_object`=24 字节）。只有“64 位内核 + 纯 32 位用户空间”（`TARGET_ARCH=arm`）才强制 32 位 binder IPC；新内核的 `CONFIG_ANDROID_BINDER_IPC_32BIT` 已 `depends on !64BIT`。同一内核驱动只有一种结构布局，arm64 固件里的 64 位 `system_server` 已要求 64 位布局，32 位进程不可能例外。

历史代码印证同一点：

- 旧 N64 引擎里，arm64 固件的 32 位程序由闭源 `libqemu_arm.so` 翻译；该二进制不含任何 binder 实现（无 `binder`/`GUEST_BINDER`/`AEMU64_BINDER` 字符串）。binder ioctl 一直由同一份 `native/guest64/<api>/bclient.c` + `binderd64` 处理，该文件自初始提交 `e7d4754` 起从未有 32 位布局分支。
- `run64.c` 的既有注释写明设计前提：“Guest addresses are host addresses (-B 0), so binder and ashmem work unchanged.”
- 24B/40B/16B/4B 的 32 位 UAPI 只存在于已删除的 SENSES 域（`libsensesbinderd.so` + `sensesbinderd.c`，guest 是 Android 2.3 armeabi、32 位内核）。历史提交 `55c3fe1`/`dd458a7` 只改那个文件。早期计划把它误当成 arm64 固件里 32 位进程的 ABI。

因此一期**不实现 32↔64 结构转换**；按 32 位布局解读 arm64 固件的 binder 结构会直接读错内存。Phase 1B 只需处理地址空间：

| 交回 32 位 guest 的指针 | 处理 |
|---|---|
| `binder_mmap` 的映射 | 必须 <4 GB；否则按低地址 hint 重试，失败返回 `-ENOMEM` |
| `balloc` 的大块事务缓冲 | 同上（`g_is32` 时改用低地址 mmap） |
| `BR_TRANSACTION_SEC_CTX` 的 `"u:r:su:s0"` | 低地址分配一次；拿不到则不发 SEC_CTX，回落普通 `BR_TRANSACTION` |

`g_bmap` 由 guest 的 binder mmap 提供，`-B 0` 下本来就是 32 位地址，小事务从中分配。探针：`g_is32` 进程第一次 `BINDER_WRITE_READ` 时在 guest 日志打印“binder uses the 64-bit UAPI”；若 guest 传的是 `0xc0186201`，会走 `default` 分支并打印“unsupported binder ioctl 0x…c0186201”，说明该固件不是受支持的 arm64 用户空间组合。

兼容处理的位置（Phase 1B 调查结论）：**放在 N64 `bclient.c`，不放 QEMU ioctl 前端**。理由：

- binder ioctl **会**经过 QEMU 的 `do_ioctl` 命令表：不在表内的请求 QEMU 直接返回 `ENOTTY`，不产生宿主 syscall（QEMU 8.2.4 `linux-user/syscall.c`）。所以还需一个 QEMU 补丁，把未列出的 ioctl 原样转发宿主；转发后仍由 seccomp 过滤器捕获（过滤器在 exec 进 qemu-arm 后保留，见 `run64.c`），交给同一套 `bclient.c` 的 `binder_ioctl`。2026-11-30 真机验证确认：没有该补丁时 32 位 `audioserver` 的 `BINDER_VERSION` 得到 `ENOTTY` 并 abort。
- `qemu-arm -B 0` 使 guest 虚地址等于宿主虚地址，`bclient.c` 可直接解引用 guest 指针；32 位 guest 的差别只是它只能寻址低 4 GB。
- shim↔daemon 线协议（`bproto.h` 的 `c_hdr`/`c_txn`/`d_hdr`）带显式 64 位尺寸，与位数无关 → `binderd64` 完全不改，所有位数连同一个守护进程和服务域，天然满足“不得引入独立 SENSES `GUEST_BINDER` 域”的约束。
- `g_is32` 已在共享编译单元中可用（`bclient.c` 被 `run64.c` 直接 `#include`）。
- 矩阵审计：`native/guest64/<api>/bclient.c` 在 API 24–37 有 5 个漂移变体（{24,25}、{26,27,28}、{29,30}、{31,33,34,35}、{36,37}，API 32 无对应目录），`run64.c` 每版独立；32 位改动须覆盖全部 5 个 `bclient.c` 变体，不得假设各版本同步。

实现策略：`g_is32` 时只增加低地址分配兜底（`binder_mmap`、`balloc` 大块、SEC_CTX 字符串）和一次性 ABI 探针日志；结构、命令、offsets、对象和 FD 解析保持现有 64 位路径不变。无论哪种实现都不得把 32 位 binder 命令直接交给宿主 Android。

### 5.5 QEMU 特殊处理

现有代码已包含：

- `g_is32` 状态；
- QEMU signal handler 与 SIGSYS relay；
- `/proc/self/task` 中翻译器辅助线程的隐藏；
- QEMU 保留 guest 地址空间的 mmap 兼容；
- exec 子进程继承 `AEMU64_QEMU`；
- binder client 对 QEMU 地址映射的处理。

实施前先对 kernel 24–37 的 `run64.c` 和 `bclient.c` 做矩阵审计，不要假设各版本文件完全同步。

### 5.6 QEMU 补丁（Phase 2 真机验证新增）

QEMU 本身需要两处补丁，位于 `native/qemuarm/patches/`，由 `build-inner.sh` 用 `patch -p1` 应用到 8.2.4 源码，构建时随源码归档：

- `0001-linux-user-android-mmap-min-addr.patch`：Android 的 SELinux 拒绝应用读取 `/proc/sys/vm/mmap_min_addr`，QEMU 回退到 1 个 4 KiB 页。`-B 0` 需要从该地址开始预留整个 32 位空间，内核以 EPERM 拒绝低地址，QEMU 把 EPERM 误报为 “requires virtual address space that is in use”。回退值提高到 64 KiB（arm64 内核默认，且不低于 Android 的任何实际值）。
- `0002-linux-user-forward-unknown-ioctls.patch`：`do_ioctl` 命令表未列出的请求按内核语义原样转发宿主，而不是直接返回 `ENOTTY`。binder 的 ioctl 不在 QEMU 命令表内，必须转发后才能被 seccomp 兼容层看到。

`qemu-arm.yml` 把产物拆成 `qemu-arm-bin-<sha>-<run>`（约 2 MB，含二进制、清单、锁、许可，供设备迭代）与 `qemu-arm-sources-<sha>-<run>`（约 566 MB，仅审计用）；`qemu-arm-bootstrap.yml` 同样拆成 `qemu-arm-bootstrap-bin` 与 `qemu-arm-bootstrap-sources`。

## 6. 目标运行架构

```text
GuestVm.startService
        │ ProcessBuilder
        ▼
libaemu64_<tag>.so
        │ 检测 ELF32
        ├─ ELF64：保持当前原生路径
        │
        └─ ELF32：AEMU64_QEMU 存在时启动 qemu-arm
                         │
                         ▼
                  ARM32 guest 程序
                         │ Linux syscall
                         ▼
                  qemu-arm（arm64 宿主进程）
                         │ 宿主 syscall
                         ▼
                  N64 seccomp / 路径、属性兼容层
                         │
                         └─ binder/hwbinder
                              │ 低地址缓冲（<4 GB）
                              ▼
                         同一 guest binderd64 服务域
```

约束：

- qemu-arm 是独立进程，不作为 JNI 库加载；
- 不让 QEMU 直接绕过 N64 的 guest 路径和虚拟设备规则；
- binder/hwbinder 通路保持与 64 位进程相同的 64 位结构 ABI 和 guest 服务域，交回 32 位 guest 的缓冲与上下文指针必须低于 4 GB；
- 不把 guest 的 `/dev/binder` 错连到宿主 Android 的 servicemanager，也不引入独立的 SENSES `GUEST_BINDER` 域；
- **运行时**不通过 chroot、root 或修改宿主内核实现；隔离构建环境可使用 chroot/container，但与 guest 运行无关；
- 不改变 `targetSdk 28` 和现有机型执行约束。

## 7. 可重建与许可要求

### 7.1 源码来源与历史事实

必须区分两个文件：

- 被 `7860fff` 删除的旧 `libqemu_arm.so` **没有公开的对应源码**；历史提交 `172f008` 明确记录了这一点；
- `docs/thirdparty/senses/NOTICE` 描述的是 SENSES 的 `libqemu.so`，其 QEMU 8.2.4 补丁和新增源码只能作为公开参考实现，**不是旧 `libqemu_arm.so` 的对应源码**；
- `380f578` 曾用 SENSES 源码构建统一替换旧引擎二进制，随后在 `172f008` 回退，因此也不能把 SENSES 全量补丁视为已经验证兼容 N64 的证明。

一期固定采用以下路线，不再保留“寻找旧二进制对应源码”的分支：

1. 从上游 QEMU 8.2.4 linux-user 开始；原始归档 SHA-256 为 `ecf5537feab92641b99d7482f551f2195d3a5bd34acef9d52bfbff353a607397`；
2. 逐项审计并只移植当前 N64 实际需要的补丁，记录来源、修改理由和日期；
3. SENSES 可用于参考 Android syscall、binder 和静态构建经验，但不得全量套用它那套独立 binder daemon、路径、网络或虚拟设备实现；
4. 不恢复任何旧二进制，也不以“已有公开补丁”为由跳过对新产物完整对应源码和许可的审计。

### 7.2 构建环境与目录

本地不配置 QEMU 编译环境，标准构建统一由 GitHub Actions 的 arm64 Linux runner 完成。可以在隔离的 chroot/container 中使用 root 安装构建依赖，但这只属于构建过程；guest 运行时仍不需要 chroot、root 或修改宿主内核。

建议新增：

```text
native/qemuarm/
  build-android.sh          # 离线复现：读 lock、校验、建 chroot、构建、导出产物
  build-inner.sh            # chroot 内：构建静态 qemu-arm、审计链接输入、收集对应源码
  build-bootstrap.sh        # 一次性引导：拉取并校验基线输入、建 chroot、执行引导
  build-inner-bootstrap.sh  # chroot 内：枚举包集合并生成 dependencies.lock，再交接给 build-inner.sh
  verify-elf.py             # 校验产物：全静态、无 PT_INTERP/DT_NEEDED、16 KiB 页对齐
  dependencies.lock         # 基础系统、仓库快照、依赖包版本及哈希（由引导运行生成，禁止手编）
  patches/                  # 对上游 QEMU 的最小必要补丁（series 列出）
  src/                      # 自有新增源码（如确有需要）
  licenses/                 # QEMU 及全部静态依赖许可
  BUILD-MANIFEST.txt        # 构建输入、工具链和输出哈希（构建产物，不入库）
.github/workflows/
  qemu-arm.yml              # 离线复现构建（仅 workflow_dispatch，arm64）
  qemu-arm-bootstrap.yml    # 生成 dependencies.lock 的一次性引导（仅 workflow_dispatch，arm64）
```

不提交完整 QEMU 上游源码包；构建脚本按固定 URL 和 SHA-256 获取。基础 rootfs、Alpine 仓库快照和全部构建依赖必须锁定，不能只执行 `apk update` 后在清单里记录当时版本。补丁、自有源码、锁文件和许可文本进入仓库；清单用于审计，不能替代可重复取得的构建输入。

### 7.3 构建产物

输出：

```text
app/src/main/jniLibs/arm64-v8a/libqemu_arm.so
```

验收要求：

- ELF64、AArch64，能够从应用 native library 目录直接执行；
- **必须全静态**：没有 `PT_INTERP`，没有 `DT_NEEDED`，不能依赖 Android bionic 去执行 musl 动态二进制；
- 所有 `PT_LOAD` 满足 16 KiB 页对齐要求；
- `qemu-arm --version` 可运行；
- 仅构建 `arm-linux-user`，不携带无用 system emulator、UI 或 KVM 组件；
- 所有直接、间接、动态或静态依赖均来自公开且允许再分发的组件；不链接任何来源不明的宿主 `.so`；
- 保存编译器、Sysroot、依赖包及其源码版本、仓库快照、全部补丁、构建命令和输出哈希。

QEMU 作为独立进程运行，不与应用 JNI 链接。随包保留 QEMU 和静态依赖许可、修改说明及完整对应源码获取方式。

本项目必须为**实际发布的新二进制**提供完整对应源码和构建材料，包括上游源码、全部补丁、新增源码、静态依赖对应源码、构建脚本和锁文件；可以直接提供对应源码包，或提供能够取得全部固定版本源码的等效下载方式。不得只引用 SENSES 的仓库或其书面源码提供承诺来代替本项目的义务。

### 7.4 GitHub Actions 手动构建

新增 `.github/workflows/qemu-arm.yml`，作为唯一标准 QEMU 构建入口：

- 仅配置 `workflow_dispatch`，由维护者在 Actions 页面选择分支/提交并手动触发；不因 `push`、`pull_request` 自动执行完整 QEMU 构建；
- 使用 `ubuntu-24.04-arm` 或仓库实际可用的等价 arm64 GitHub-hosted runner，第一步检查 `uname -m` 为 `aarch64`，不可用时明确失败，不静默改出 x86_64 产物；
- workflow 权限最小化为 `contents: read`，第三方 Actions 固定到完整提交 SHA；不读取签名密钥，不自动提交二进制、不自动发布 Release，也不分发 Debug APK；
- 从干净 checkout 构建，所有补丁和新增源码必须位于本仓库；不得引用本地 `../SENSES`、Windows 绝对路径或开发机上的缓存；
- 调用 `native/qemuarm/build-android.sh`，随后检查 ELF64/AArch64、全静态、16 KiB 对齐和 `qemu-arm --version`，打印并校验 SHA-256；
- 上传以源码提交和 run id 命名的 Actions artifact，至少包含 `libqemu_arm.so`、`BUILD-MANIFEST.txt`、`dependencies.lock`、许可文本及本次实际使用的完整对应源码包；清单记录源码提交、workflow run id、工具链和输出哈希。

Actions artifact 只用于取回和验证，不能依赖其保留期限作为唯一的长期源码提供方式。正式发布时，对应源码包必须随 Release 或其他长期等效下载渠道提供。下载的二进制先完成 Android 设备上的 Phase 1A/1B 验证，再随独立提交纳入 `jniLibs`；CI 的 Linux 冒烟检查不能替代 N64、Binder 和真实固件验收。

## 8. 分阶段实施

### Phase 0：统一版本门禁

修改点：

- 定义唯一的支持范围和校验函数，避免导入、普通启动、ACTION_BOOT 与 recovery 各自写一套边界；
- `Analyzer.kt`：导入时只接受 API 24–37；未知、缺失或格式错误且无法可靠推测的版本按不支持处理，不能默认映射进支持区间；
- 所有启动入口：旧镜像超出范围时，在 `Kernel64.forApi()` 回退选择和 `TreeFixer` 修改镜像之前拒绝启动；
- `values/strings.xml` 与 `values-zh-rCN/strings.xml`：增加相同的范围说明；
- README、AGENTS、memory：将支持范围改为 Android 7.0–17。

验收：

- API 23、38 新导入均被拒绝；
- API 24、37 正常进入分析，API 32 明确使用 kernel 31；
- 缺失、空值、非数字 SDK 和无法识别的 release 均有明确失败结果；
- 已存在的越界镜像不会在启动后长时间卡死，也不会先被启动修补改写，而是立即显示不支持；
- 纯 32 位固件仍被 ABI 检查拒绝。

### Phase 1A：重建 qemu-arm 与基础/exec 探针

1. 建立可重复构建脚本、许可清单和两个仅支持 `workflow_dispatch` 的 GitHub Actions workflow：
   - `.github/workflows/qemu-arm-bootstrap.yml`（一次性引导）：在真实 arm64 runner 上从网络安装工具链、枚举已装包集合，生成 `native/qemuarm/dependencies.lock`，并交接给已审计的 `build-inner.sh` 完成构建与对应源码收集。基线输入的哈希固定且已与官方源核对：QEMU 8.2.4 上游归档、Alpine 3.20.10 aarch64 minirootfs、main/community APKINDEX。工具链包列表参考 SENSES（`samurai` 提供 `ninja`，含 `git`/`ca-certificates`/`abuild` 供源码收集）。
   - `.github/workflows/qemu-arm.yml`（离线复现）：`dependencies.lock` 提交后使用，全程不访问网络。
   脚本位于 `native/qemuarm/`：`build-android.sh`/`build-inner.sh`（复现路径）、`build-bootstrap.sh`/`build-inner-bootstrap.sh`（引导路径）、`verify-elf.py`。`dependencies.lock` 的包哈希必须来自真实 aarch64 运行，禁止手编或回填。
2. 手动触发 `qemu-arm-bootstrap`（arm64 CI），下载 artifact 审查 `dependencies.lock` 后提交；再触发 `qemu-arm` 做一次离线复现构建，核对全静态、16 KiB 对齐的 arm64 宿主版 qemu-arm 的 artifact 清单和哈希；
3. 从公开源码自行构建无闭源依赖的 ARM32 探针，覆盖：
   - `write/exit`；
   - `openat/read/close`；
   - `mmap/munmap/mprotect`；
   - `clone/futex`；
   - socket；
   - 基本信号、sigaltstack 和信号返回；
4. 增加 exec 链探针：arm64→ARM32、ARM32→ARM32，校验 argv0、环境变量、cwd、文件描述符和退出状态；
5. 静态探针通过后，再使用固件自己的 32 位 linker/libc 运行动态探针，验证 `/system/bin`、`/vendor/bin` 的 linker namespace 和 32 位库路径；
6. 分别用 kernel 24–37 的 runner 启动探针，确认路径落入镜像根目录、guest 地址映射正确、无宿主路径逃逸；
7. 对不支持的 ARM32 syscall 验证可诊断失败，不得以宿主路径直访或关闭 seccomp 作为通过手段。

Phase 1A/1B 的测试 harness 直接向独立 runner 传入候选 `AEMU64_QEMU`，不依赖 Phase 2 的自动环境接线。基础/exec 探针未通过前，不接入复杂服务；它们通过也不代表 binder 已可用。

### Phase 1B：ARM32 binder 互操作（按旧 N64 路线）

1. 不做 32↔64 结构转换（依据见 §5.4）：所有位数共用 64 位 binder ABI 和同一个 guest `binderd64` 服务域；不得启用 SENSES 的独立 `GUEST_BINDER` 域。
2. 为 `g_is32` 保证交回 guest 的指针低于 4 GB，覆盖 API 24–37 的全部 5 个 `bclient.c` 变体：
   - `binder_mmap` 返回高地址时按低地址 hint 重试，失败返回 `-ENOMEM`；
   - `balloc` 的大块事务缓冲改用低地址 mmap；
   - `BR_TRANSACTION_SEC_CTX` 的 `"u:r:su:s0"` 在低地址分配一次；拿不到则不发 SEC_CTX，回落普通 `BR_TRANSACTION`。
3. 增加一次性 ABI 探针日志：32 位进程首次 `BINDER_WRITE_READ` 时打印“binder uses the 64-bit UAPI”；若看到 `0xc0186201`，`binder_ioctl` 的 `default` 会打印“unsupported binder ioctl 0x…c0186201”，表示该固件不是受支持的 arm64 用户空间组合。
4. 设备互操作探针（2026-11-30 在 AOSP9 GSI、API 28 真机通过，含 ashmem + vndbinder 专项探针）：
   - 32 位服务注册，64 位客户端查询并调用：`service list` 含 audioserver 注册的 `media.audio_flinger`、`media.audio_policy`，64 位 `dumpsys` 取得完整 AudioFlinger/AudioPolicy 状态；
   - 32 位客户端调用 64 位服务：audioserver 经 hwbinder 打开 64 位 `audio-hal-2-0`，`dumpsys` 显示 HAL 流（Primary Output、HAL frame count 1024、Hardware status 0）；
   - binder 对象与 FD 随音频服务调用往返；ashmem 专项探针通过（audioserver open `/dev/ashmem` → `memfd_create` → `ioctl SET_NAME/SET_SIZE(16KB/1MB)/SET_PROT_MASK`，mmap 地址 < 4GB）；大事务当前服务路径未覆盖，暂不补（实际音频服务只用小块事务）；
   - binder、hwbinder、vndbinder 全部验证：32 位 mediacodec open `/dev/vndbinder` 并走 `binder_open -> g_vndbsock`（不是主 binder 也不是 hwbinder sock）；
   - 探针日志：32 位服务首次 `BINDER_WRITE_READ` 各打印一次 `32-bit guest: binder uses the 64-bit UAPI`，日志中无 `unsupported binder ioctl`；ashmem open/ioctl 与 vndbinder open/binder_open 各打印一条 `[32-bit probe]`。

   同时确认 `mediaserver`、`cameraserver`、`mediadrm`、`drmserver`、`mediacodec` 均由 qemu-arm 启动并保持运行（有 binder 流量），但未做各自客户端的专项调用。
5. 畸形输入、错误 offsets、越界指针和对端死亡必须安全报错，不得越界读写宿主地址；本轮不新增转换路径，原有校验保持不变。

**Phase 1B 全部探针通过**。代码与最小 Phase 2 接线（`GuestRunner` 设置 `AEMU64_QEMU`、`GuestVm` 放行 ELF32/EM_ARM）已完成；AOSP9 真机通过 32→64 注册、64→32 调用、32 位→64 位 HAL、ashmem 共享内存、vndbinder vendor 服务连接。可以进入 Phase 4 的音频/媒体服务验收。

2026-11-30 API 28 真机回归补记：AudioFlinger dump 曾因 `bclient` 在 `BC_FREE_BUFFER` 未关闭接收 FD 而等待 pipe EOF 至超时；已在事务缓冲区释放路径补齐 FD 收尾。连续 5 次 dump 均 0–1 秒返回、无 `DUMP TIMEOUT`，64 位音频 HAL 的 FD 在测试前后完全一致，AudioPolicy 对照通过。该结果仅证明跨位数 dump 与 FD 生命周期修复，不代替 Phase 4 的实际音频播放验收。

2026-11-30 mediacodec 补记：32 位 `android.hardware.media.omx@1.0-service` 在 vndbinder 打开后 abort 的直接原因是 QEMU 8.2.4 将 libminijail 的 `PR_SET_SECCOMP` 返回为 `EINVAL`，调用根本未到引擎。提交 `bbe2c4c` 的补丁仅把该请求转发给现有 seccomp 前端，由引擎在不移除外层过滤的前提下处理 guest 第二层过滤。ARM64 CI run `46414429590` 通过，产物 SHA-256 `fefa7c8e…`；干净启动中 mediacodec 常驻、无 seccomp failure/SIGABRT，AudioFlinger/AudioPolicy 查询及 AudioFlinger dump 通过。该结果不代替 Phase 4 的实际解码验收。

2026-11-30 64 位 binder 调用验证（AOSP9/API 28）：64 位客户端对 `media.audio_flinger`、`media.audio_policy`、`media.drm` 的 dump 成功；32 位 audioserver 与 64 位音频 HAL PID 稳定，HAL FD 前后一致，输出含 AudioOut_D/Hal stream。原生 64 位 servicemanager、hwservicemanager、SurfaceFlinger、audio-hal-2-0 的 maps 均无 QEMU，32 位媒体服务均有 QEMU 映射；service list 返回 129 个服务。**本轮不通过**：`media.player`、`media.resource_manager`、`drm.drmManager`、`media.camera` dump 均超时；system_server 因 `MemoryIntArray.nativeClose: Bad file descriptor` 退出后，`audio/display/input/mount` 不可用，重启复测仍未进入可用状态。尚未做引擎 A/B 或归因，不能把该 FD 错误直接算作某次修复的回归。

2026-11-30 `media.player`/`drm.drmManager` 超时复核：健康新启动中两者均立即 `RC=0`；按 AudioFlinger→AudioPolicy→MediaPlayer→DrmManager 原顺序、以及 audio/display/input/mount dump 后仍通过。每个目标连续 12 次 dump 均无超时，mediaserver PID/FD/线程稳定为 `25465/12/6`，drmserver 为 `25445/5/3`。因此旧超时是状态相关，不能归为两个服务必现的 dump 阻塞，也没有 FD/线程累积证据；但缺少旧失败时刻的 pipe 持有者和目标事务，直接等待点仍未定论，不能据此撤销上一轮失败记录或宣称完整验收通过。

2026-11-30 Phase 3 续验：独立通过项为 service list 130 项、AudioFlinger/AudioPolicy/MediaDrm、原生 64 位 SurfaceFlinger dump 103 行，以及 audioserver→音频 HAL 的 PID/FD 稳定（前后 SHA-256 `23d26a71…` 相同）。但首次续验的 system_server 在 21:09:15 以状态 1 退出，故该启动中的媒体 dump 超时和框架服务 not found 不计为有效 binder 结果。第二次改为 `sys.boot_completed=1` 后再稳定 10 秒的门控，system_server 又在 21:12:49 被 SIGKILL，150 秒未完成启动，矩阵按设计拒绝执行。**完整验收仍为阻塞/不通过**，MediaPlayer/ResourceManager/DrmManager/Camera 与框架服务尚待一次完成启动后的复测；未修改代码或归因。

### Phase 2：恢复启动接线与安全回退

#### `GuestRunner.kt`

由统一的翻译器检查提供可用路径，检查至少包括文件存在、可执行以及 ELF64/AArch64 身份；首次启用时还应通过 `qemu-arm --version` 和最小 ARM32 探针，失败时按翻译器不可用处理。预检使用独立 runner 并显式传入候选路径，不依赖尚未发布的全局 `AEMU64_QEMU`；预检结果至少在翻译器内容哈希或 kernel tag 变化时失效。`canExecute()` 只证明文件权限，不能单独代表翻译器可用。

检查通过后设置：

```text
AEMU64_QEMU=<native library 目录中的绝对路径>
```

翻译器缺失或预检失败时不设置该变量，保持全 64 位路径不受影响。

#### `GuestVm.kt` 与 `run64.c`

将当前直接服务启动逻辑：

```text
ELF32 → 一律跳过
```

调整为：

```text
ELF32 + EM_ARM + 有可用翻译器 → 交给 aemu64
ELF32 + EM_ARM + 无翻译器     → 记录原因并跳过
ELF32 + 非 EM_ARM             → 记录不支持的机器类型并跳过
ELF64 / 脚本                  → 保持原路径
```

间接 `execve` 不属于“直接服务跳过”：在 `run64.c` 重新执行 runner 之前识别 ARM32 且无翻译器的情况，尽可能向调用者返回 `ENOEXEC`，不得让新 runner 启动后直接退出并带走原调用进程。其他 ELF32 机器类型同样返回明确错误。

同时：

- ELF 检查必须验证完整 magic、`EI_CLASS` 和 `e_machine`，不能只按 `ELFCLASS32` 判断 ARM32；
- 不直接改变 `runsNatively()` 的全局语义：另设“当前可执行 guest”判断，保留 `ownVndkDir` 处“仅 ARM64 原生服务”的 64 位引擎文件注入条件；
- `N64_SKIP` 中的硬件无关服务跳过规则保持不变；
- `zygote_secondary` 继续跳过；
- recovery 仍只接受 64 位；
- 日志注明服务是原生 arm64 还是经 qemu-arm；
- exec 子进程通过现有 `run64.c` 继承翻译器路径，并通过 Phase 1A 的 exec 链探针；
- 不新增 UI 开关，自动检测、自动回退。

### Phase 3：按版本补齐兼容差异

逐个审计 kernel 24–37：

- ELF32 检测和 qemu-arm 参数是否一致；
- 32/64 位 `LD_LIBRARY_PATH` 切换是否存在；
- `AEMU64_QEMU` 是否在 exec 环境中继承；
- signal relay 是否清除被 QEMU 阻塞的 SIGSYS；
- `/proc/self/task`、`/proc/self/exe` 是否符合 guest 预期；
- `-B 0` 地址映射是否成立，Phase 1B 的低地址 binder 兼容是否在各版本保持同一 guest 服务域；
- ashmem、mmap、FD 和 binder 对象在 32/64 位进程间共享时是否保持布局与生命周期正确；
- linker namespace 对 `/system/bin`、`/vendor/bin` 的判定是否正确；
- 各版本新增 syscall 在 QEMU 8.2.4 中是否可用，必要时补最小补丁并验证失败回退。

同时审计不再成立的 arm64-only 假设：

- `TreeFixer` 的引擎文件替换、HAL 处理和 VNDK 注入必须区分 32/64 位服务；纯 32 位应用移除规则仍保持不变；
- `SystemTrim` 的 `system_lib`、`system_bins`、`vendor_lib`、`vendor_bins`、`vendor_hal32` 等组不能再以“64 位引擎永不读取”为依据。更新风险等级、说明和注释，并评估 audioserver、mediaserver、允许的 vendor 服务依赖闭包；
- `oat_arm`、`dalvik_arm`、纯 32 位应用等项是否仍可裁剪，按“不开放 32 位应用和 secondary zygote”的实际范围分别判断，不得与系统组件依赖混为一谈；
- 用户主动裁剪关键 32 位依赖前必须确认明确后果；裁剪后按实际组件缺失处理，仍受服务重启上限约束，不得由空 StandIn 冒充成功。

不得为追求一次性通过而全局关闭路径校验、seccomp 或 binder 隔离。

### Phase 4：关键系统组件功能验证

前置条件是 Phase 1A/1B 全部通过。按以下顺序推进：

1. `audioserver`；
2. `mediaserver`；
3. 固件内部间接执行的 `dex2oat`；
4. 确有必要且不在硬件跳过名单中的 vendor 服务。

长期驻留服务共同检查：

- 进程持续存活，服务注册到与 64 位框架相同的 guest 服务域，并能完成双向跨位数调用；
- 重启次数受现有限制，子进程仍能进入翻译路径；
- 不影响同镜像的 64 位服务；
- 翻译器不可用时，直接启动明确跳过、间接 exec 返回 `ENOEXEC`，而非崩溃、假成功或死循环。

各组件不得以“进程曾启动”作为完成标准：

| 组件 | 功能验收 |
|---|---|
| `audioserver` | AudioService 越过等待点；`media.audio_flinger` 等所需服务可跨位数调用；实际播放的 PCM 经引擎 audio HAL、`/dev/eac`、`AudioOut` 到达宿主 `AudioTrack` |
| `mediaserver` | `media.player`、`media.resource_manager` 等按固件需要可用；完成一次真实媒体调用，Android 12 时钟展开/编辑闹钟不再等待媒体服务或产生输入 ANR |
| `dex2oat` | 作为一次性程序正常退出，退出码正确，生成有效 oat/art 等预期产物，后续运行时能加载；**不要求它持续存活或注册 binder 服务** |
| vendor 服务 | 按具体 HAL 的双向 binder/hwbinder 调用和功能结果验收，不能只看进程存在 |

对仅支持“启动所需”而不承诺完整媒体功能的固件，必须在实测记录中明确限制，不能把服务注册成功等同于音频或视频播放成功。

### Phase 5：真实固件回归

至少覆盖：

| 固件 | 目标 |
|---|---|
| Android 7.1 arm64 | 原本正常的 64 位系统服务不回归 |
| Android 8.1 混合位数镜像 | audioserver 能启动，AudioService 越过等待点，并完成一次实际音频输出 |
| Android 9 GSI | 32 位 audioserver/dex2oat 分别通过服务和产物验收；与既有独立启动卡点分开记录 |
| Android 11 | 现有正常启动不回归 |
| Android 12 | 媒体服务可完成跨位数调用，时钟闹钟编辑不再因等待媒体服务 ANR |
| Android 15 或最新可用镜像 | 基础、exec、Binder 探针通过，64 位启动不回归 |

上述矩阵还必须在以下宿主条件下执行核心探针：

- 不提供 AArch32 硬件执行能力的纯 64 位宿主，证明路径没有暗中依赖硬件 ARM32；
- 16 KiB 页宿主，验证 QEMU 和现有 native runner 的装载、映射与对齐；
- 正常全 64 位固件，确认没有 QEMU 常驻进程和额外行为变化。

完整启动失败时，应先判断是否由 32 位翻译或 binder 低地址兼容问题引起；不得把已知的 BatteryStats、厂商 zygote 或其他独立问题算作 QEMU 修复失败。

### Phase 6：可选硬件 AArch32 加速

仅在 QEMU 版本稳定后评估。

旧 `CpuInfo.hasAArch32` 只检查 `Build.SUPPORTED_32_BIT_ABIS` 或 `/proc/cpuinfo` 特征，不足以证明设备允许执行 ARM32。新设计若启用硬件路径，必须使用：

1. 自编译、无 libc 的最小 ARM32 ELF；
2. 在隔离测试中实际 `execve`；
3. 校验预期退出码；
4. 失败时回退 qemu-arm。

硬件路径还需要独立实现 ARM EABI syscall、32 位结构体、binder 和现有 guest 虚拟设备接线。未完成这些工作前，不恢复旧 `native32` 设置入口。

## 9. 失败与回退策略

### 翻译器不可用或预检失败

- 直接启动的 ARM32 系统服务保持明确跳过逻辑；
- 64 位或 32 位进程间接 `execve` ARM32 时，尽可能返回 `ENOEXEC`，不能把直接服务的“跳过”语义套到 exec 调用者身上；
- 日志同时写出不可用原因、翻译器文件和 guest 程序；
- 不自动使用空 StandIn 冒充音频或媒体服务；
- 不让服务无限重启，不影响同镜像的全 64 位服务。

### 翻译器、binder 兼容层或服务崩溃

- 沿用现有服务重启上限；一次性程序记录退出码，不要求驻留；
- 默认记录 qemu-arm 版本、目标 ELF、兼容处理位置、退出码/信号和已完成的互操作阶段；
- 调试模式下允许 `QEMU_STRACE` 并记录最后 syscall，默认关闭，避免为“最后 syscall”长期保存全量跟踪；
- 能将问题缩小到单个服务时，不关闭整台 VM 的其他 64 位服务。

### 构建或许可审计失败

- 不打包该二进制；
- 功能自动退回当前 arm64-only 行为；
- 禁止以“临时验证”为由把旧闭源 `.so` 放入发布包。

## 10. 性能与资源约束

- QEMU 使用 TCG，dex2oat 等 CPU 密集任务明显慢于原生 arm64；
- 保留现有减少首次启动编译的策略，不因为有翻译器就强制全量 dexopt；
- 每个翻译进程都有独立 guest 地址空间和翻译缓存，应纳入现有 LMK/内存预算；
- 一期不启动 32 位 secondary zygote，避免应用数量放大内存开销；
- 默认不打印全量 syscall trace；
- 正常全 64 位固件不启动 QEMU，不应产生额外常驻开销。

## 11. 测试与发布门禁

### 构建检查

- `assembleStandardDebug` 通过；
- 单元测试通过；
- 无本地 QEMU 编译环境时，可从干净 checkout 手动触发 GitHub Actions，取得与源码提交、run id 和清单一一对应的产物；
- `libqemu_arm.so` 为 ELF64 AArch64，全静态，无 `PT_INTERP`、无 `DT_NEEDED`，`PT_LOAD` 满足 16 KiB 对齐；
- 所有新增二进制均可由固定源码、最小补丁、锁定依赖和固定工具链重建，并保存可核验的输入/输出哈希；
- 发布包包含必要许可、修改说明和本项目实际二进制对应的完整源码获取方式。

### 运行检查

- kernel 24–37 的 ARM32 基础、动态链接和 exec 链探针全部通过；
- 32/64 位 binder 双向互操作、FD、binder 对象、ashmem 和大事务探针通过，且处于同一 guest 服务域；
- 至少在不支持 AArch32 的纯 64 位宿主和 16 KiB 页宿主上通过核心探针；
- 全 64 位镜像无 QEMU 进程；
- 翻译器缺失或预检失败时，直接服务明确跳过，间接 exec 尽可能返回 `ENOEXEC`；
- 混合位数镜像的 audioserver、mediaserver、dex2oat 按 Phase 4 的功能标准工作，而非只检查进程存在；
- AOSP 11/12 等既有正常镜像启动无回归；
- 裁剪、路径逃逸、符号链接和 canonical path 校验不被新通路绕过。

### 文档同步

功能落地时同步更新：

- `README.md`：支持范围与 32 位系统组件兼容说明；
- `AGENTS.md`：修改“32 位无运行路径”和“不得重新生成 32 位资产”的旧约束，同时保留“不得恢复无公开对应源码的旧二进制”；
- `SystemTrim`、`TreeFixer` 相关注释和中英文案：反映混合位数系统组件的真实依赖与裁剪后果；
- `memory.md`：记录翻译器来源、版本、哈希、binder 结构 ABI 的实测依据、低地址兼容位置与限制；
- 第三方 NOTICE、依赖锁文件与构建清单，明确 SENSES 仅为参考实现而非旧 `libqemu_arm.so` 的对应源码。

## 12. 建议提交拆分

1. `feat: limit supported firmware to Android 7.0–17`；
2. `build: add auditable qemu-arm source build`；
3. `feat: add ARM32/arm64 binder interoperability`；
4. `feat: run 32-bit firmware services through qemu-arm`；
5. 按实际修复拆分各 Android 版本的兼容、TreeFixer 和 SystemTrim 调整；
6. `docs: update 32-bit compatibility support and provenance`。

版本门禁、QEMU 构建、binder 低地址兼容、Kotlin 接线和固件兼容修复不要混成一个提交，以便单独验证和回退。

## 13. 一期完成定义

同时满足以下条件才算完成：

- 只支持并只接受 Android 7.0–17 的 arm64 固件，所有启动入口使用同一版本门禁；
- 不恢复任何无法从公开对应源码重建的旧闭源 `.so`，并明确旧 `libqemu_arm.so` 没有公开对应源码；
- 无本地 QEMU 编译环境也可通过手动 GitHub Actions 从干净 checkout 重建；arm64 宿主版 qemu-arm 全静态、16 KiB 对齐，构建过程、最小补丁、锁定依赖、许可和本项目对应源码发布方式完整可审计；
- kernel 24–37 的基础、动态链接、exec 链探针通过；
- 32 位 guest 的 binder 兼容保持同一 64 位结构 ABI 与 guest 服务域，双向服务调用、FD、binder 对象、ashmem 和大事务探针通过；
- 32 位 audioserver、mediaserver 和固件内部 dex2oat 按各自功能标准验收，不以进程曾启动代替结果；
- 翻译器不可用或预检失败时，直接服务明确跳过，间接 exec 尽可能返回 `ENOEXEC`，不引入假服务或无限重启；
- 不开放纯 32 位固件、32 位 recovery、zygote secondary 或完整 32 位应用支持；
- 既有可正常启动的 arm64 固件无回归，纯 64 位宿主与 16 KiB 页宿主的核心探针通过。
