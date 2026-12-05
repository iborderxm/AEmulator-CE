# memory.md

本项目通用的长期记忆：关键决策、已知问题、环境与变更状态。面向代理的操作规范见 [AGENTS.md](AGENTS.md)，用户文档见 [README.md](README.md)。

维护方式：只追加结论，不记录过程；新内容按日期写入“变更记录”，长期有效的规则上移到对应章节；与代码冲突时以代码为准并更新本文件。

## 1. 项目定位

AEmulator CE：在 Android 手机上运行其他 Android 固件。GPL-3.0，基于 uxazu/AEmulator。

- 宿主 UI 在 `app.aemu` 主进程；客户机运行在 `app.aemu:vm` 进程。
- 单模块 Kotlin + Compose（Material3）；`compileSdk 36` / `minSdk 26` / `targetSdk 28`（有意固定，guest 二进制需从应用数据目录执行）。
- 仅支持 Android 7.0–17（API 24–37）的 `arm64-v8a` 固件，引擎 N64；不支持越界版本、32 位固件、32 位应用与 32 位 recovery。版本门禁由 `FirmwareSupport` 统一判断，导入与所有启动入口共用。
- 分支 `no32`；当前版本 `0.0.11.19`（versionCode 129）。

## 2. 长期约束

1. 修改镜像树前必须确保客户机已停止；启动、裁剪、导出、删除共用跨进程 `ImageOperationLock`。
2. 任何归档路径落盘、目录遍历、删除都必须做 canonical path 校验，禁止逃逸镜像根目录或跟随链接到外部。
3. `com.google.android.ext.shared` / `com.google.android.ext.services` 属于关键包：不显示、不可删除，也不在 Google 组件组内。移除会导致下次开机 `Missing required shared library`。
4. 删除被 `protectOat` 设为只读的目录前，必须递归 `u+w`（`ImageStore.wipe` 已实现）。
5. Debug 构建包含无鉴权导出广播，禁止对外分发；网络 ADB 服务无认证，存在同网段提权风险。
6. 不要重新生成已删除的 32 位引擎资产。
7. 用户可见文案必须同时提供 `values`（英文）与 `values-zh-rCN`（中文）。

## 3. 关键设计决策

### 镜像与存储

- 镜像内部目录：`/data/user/0/app.aemu/files/images/<id>/`（`root/`、`run/`、`image.json`）。
- 共享内存卡：`/sdcard/AEmulatorCE/<固件名> (<id>)`，由 `Sdcard.choose` 创建并写入 `README-AEmulator.txt` 标记；回退位置为 `sdcard-<id>`（外部/内部各一处）。
- 固定产物目录：`AEmulatorCE/exports`、`AEmulatorCE/logs`、`AEmulatorCE/trim`。

### 导入

- 支持 payload.bin、`.new.dat` + `.transfer.list`（可分片）、super.img、UPDATE.APP、KDZ/DZ、PAC、SIN、ZIP/7z/RAR/TAR 及嵌套归档。
- tar 导入时 `system` 标志完整 rootfs，之后接受 `product`、`system_ext`、`apex`、`acct` 等顶层条目，但保留越界校验。
- 导入后执行一次 `TreeFixer.sanitize()`；每次启动执行 `fixup()`。
- 仅含 32 位原生库的系统应用在导入时按目录整体删除；纯 Java 与含 arm64 库的应用保留。

### 导出

- 产物 `AEmulatorCE/exports/<镜像名>-<时间戳>.tar.gz`；先写 `system`，保证导入端识别完整 rootfs。
- 保留权限位、mtime、符号链接；指向镜像内部的绝对链接改写为相对链接；跳过设备节点/FIFO/socket。
- 排除 `dhd.owners`、`dhd.owners.seeded`（所有权表以 dev+inode 为键，回导后重新生成）。
- 导出前要求剩余空间 ≥ 树大小 × 0.6；失败或取消删除半成品；进度与取消由 ViewModel 状态驱动。

### 裁剪

- 两类：系统冗余（按风险分组）与内置应用（多选卸载），共用执行层；导入时的 32 位移除复用同一判定。
- 关键包不显示在列表中；蓝牙应用默认预勾选；Google Play 等为可选。
- Google 组件组固定为 `com.android.vending`、`com.google.android.gms`、`com.google.android.gsf`、`com.google.android.partnersetup`。
- 依赖提示按 `<uses-library>` 的真实库名匹配提供方 `<library android:name>`，不能把库名当包名。
- 选中 `apps32` 组时，应用单项不得重复统计或生成重复目标。
- dalvik-cache 按完整应用路径匹配，兼容 `system/product` 与 `product` 等分区别名。
- 任务用 `TrimRun` 令牌防旧任务写回；失败项写 `trim.log`；清单导出到 `AEmulatorCE/trim`。

### 删除

- 持锁删除内部镜像目录，并连带删除：`run/sdcard.path` 记录的目录、`AEmulatorCE/<名称> (<id>)`、`sdcard-<id>` 回退目录。
- 无主清理只处理带 `README-AEmulator.txt` 的目录，避免误删用户自建目录；仅在执行删除时触发。
- 镜像忙时通过 `LibraryModel.notice` 一次性 Toast 提示，不静默失败。

### UI 生命周期

- 裁剪/导出/启动对话框由 `LibraryModel` 的 StateFlow 驱动，Activity 重建后自动恢复，任务与取消入口不丢失。
- `MainActivity` 只在 `savedInstanceState == null` 时处理启动 Intent，避免旋转或重建时重复导入/启动。

### 32 位 binder（32PLAN Phase 1B）

- arm64 固件的 32 位进程与 64 位进程共用 **64 位 binder 结构 ABI**：`TARGET_USES_64_BIT_BINDER` 为 true，`CONFIG_ANDROID_BINDER_IPC_32BIT` 只用于“64 位内核 + 纯 32 位用户空间”（`TARGET_ARCH=arm`），新内核该 Kconfig 已 `depends on !64BIT`。`BINDER_WRITE_READ` 仍是 `0xc0306201`，`binder_write_read` 48 字节、`binder_transaction_data` 64 字节、offsets 8 字节、`flat_binder_object` 24 字节。
- 历史依据：旧 N64 的 `libqemu_arm.so` 只是翻译器（二进制无 binder 代码）；`native/guest64/<api>/bclient.c` 自初始提交 `e7d4754` 起没有 32 位布局分支。24B/40B/16B 的 32 位 UAPI 只属于已删除的 SENSES `libsensesbinderd.so`（Android 2.3、32 位内核）。
- 一期只补低地址：`bclient.c` 的 `bmap32` 用于 `binder_mmap` 兜底与 `balloc` 大块分配；`BR_TRANSACTION_SEC_CTX` 的 `"u:r:su:s0"` 在低地址分配一次，失败则回落普通 `BR_TRANSACTION`。`g_is32` 首次 `BINDER_WRITE_READ` 在 guest 日志打印一次 ABI 探针；遇到 `0xc0186201` 会在 `default` 打印 `unsupported binder ioctl` 与命令号。
- 改动覆盖 5 个 `bclient.c` 变体（`21`→`22/23/24/25`、`26`→`27/28`、`29`→`30`、`31`→`33/34/35`、`36`→`37`），已由 `guest64-build.yml`（NDK 27.2，编译 16 个内核）验证通过（run 46375061454）。
- 真机验收（2026-11-30，AOSP9 GSI / API 28，arm64 手机）：`mediacodec`、`drmserver`、`mediaserver`、`audioserver`、`cameraserver`、`mediadrm` 均由 qemu-arm 启动并保持运行；`service list` 可见 audioserver 注册的 `media.audio_flinger`/`media.audio_policy`，64 位 `dumpsys` 可读取完整状态（32↔64 双向），audioserver 经 hwbinder 打开 64 位 `audio-hal-2-0`（32 位客户端→64 位服务）。日志各打印一次 `32-bit guest: binder uses the 64-bit UAPI`，无 `unsupported binder ioctl`。
- 真机还暴露两个 QEMU 前置条件（见 `native/qemuarm/patches/`）：Android 隐藏 `mmap_min_addr` 使 `-B 0` 预留失败（需把回退值提到 64 KiB）；`do_ioctl` 对未知命令直接返回 `ENOTTY`，必须转发宿主才能到 seccomp 层。缺任一个，32 位 audioserver 都在 `BINDER_VERSION` 处 abort。
- 仍未验收：ashmem、大事务的专项探针；vndbinder 无 32 位消费者；32 位 WebView/应用（不在支持范围）。

### QEMU arm64 重建（32PLAN Phase 1A）

- `native/qemuarm/dependencies.lock` 是依赖唯一真值：header 记录 QEMU 存档、Alpine minirootfs、main/community 两个 APKINDEX 的 URL 与 SHA-256，加 `PACKAGE_COUNT` 与 `APORTS_REPOSITORY`；每个包一行，制表符分隔 9 字段：`P`、repo（main/community）、包名、版本、aports 包名、aports 提交（40 位十六进制）、许可证、APK 的 SHA-256、APK URL。
- 锁只能由 `qemu-arm-bootstrap.yml` 在真实 arm64 runner 上生成，禁止手编；仅在基线（QEMU 或 Alpine 版本）变更时重跑，审查后提交。
- `qemu-arm.yml` 只读锁、离线直装锁内 APK 文件，不执行 `apk update`；产物 `libqemu_arm.so` 必须全静态：无 `PT_INTERP`/`DT_NEEDED`、16 KiB 页对齐。
- 两个 workflow 都是 `workflow_dispatch`；GitHub 只 dispatch 默认分支上存在的工作流。
- 产物拆分为小/大两类：`qemu-arm-bin-<sha>-<run>`（约 2 MB，二进制+清单+锁+许可，供设备迭代）；`qemu-arm-sources-<sha>-<run>`（约 566 MB，仅审计）。`qemu-arm-bootstrap*` 同样拆分；完整源码归档仍由 workflow 校验条目。
- QEMU 补丁经 `native/qemuarm/patches/series` 用 `patch -p1` 应用，补丁文本随源码归档；不要绕过 series 直接改源码目录。

## 4. 已知问题与限制

- 历史事故：曾把 `ext.shared` / `ext.services` 当作 Google 组件移除，导致镜像开机时报 `Missing required shared library:android.ext.services`；原始固件已丢失时无法恢复。现已在 `AppTrim` 中保护。
- 设备实测覆盖：导出→回导（分区、相对链接、`dhd.owners` 排除）、裁剪持锁时拒绝启动、旋转后对话框恢复、删除清理内存卡与无主目录、旋转不重复导入。
- 尚未设备实测：Google 组依赖提示（缺可用的 GMS 测试镜像 UI 路径）、`apps32` 去重、跨分区 dalvik-cache 匹配、删除与“启动瞬间”的竞争路径（仅代码级验证）。
- 导出的绝对符号链接改写（GMS `app_chimera` 场景）未在设备上命中真实案例。
- `pruneSdcards` 仅随删除触发；缺少 README 标记的目录不会被自动清理。
- 引擎 arm64-only，32 位固件/应用无运行路径，这是产品约束而非缺陷。
- 16 KB 页大小镜像（如 Pixel 9a A15）除 mmap 对齐外仍需修：导入树缺 `/system_ext/bin/hwservicemanager`（surfaceflinger 报 `failed to get hwcomposer service`、keystore2 `Cannot connect to Keymint`），且 system_server 启动约 80 秒后被 SIGKILL（code 137，疑与内存/导入缺失相关）。
- l10n 漂移（事故教训）：`app/l10n/keys.py` 与 `langs/*.py` 已与提交的 `strings.xml` 严重脱节（py 约 99 键，XML 约 279 键；仓库只跟踪 `values/` 与 `values-zh-rCN/` 两个 XML）。**禁止运行 `python app/l10n/gen.py`**：它会按 py 重写 XML，删除约 180 个键并生成 16 个未跟踪 locale 目录，导致 Kotlin 编译失败。新增/修改用户可见文案直接编辑这两个 XML 并保持中英同步。恢复方法：`git checkout HEAD -- app/src/main/res/` 后删掉 gen.py 生成的未跟踪目录，再手工重放改动。
- 本地无 bash 在 PATH，但 git 自带 `bash.exe`（Git 安装目录下 `bin/bash.exe`），可用于对 `native/qemuarm/*.sh` 做 `bash -n` 语法检查；Windows 上无 WSL/git-bash-in-PATH 时不要假设能直接跑 bash。
- CI 踩坑（Phase 1A，长期有效）：
  - Windows 提交的 shell 脚本会丢可执行位：workflow 必须先 `chmod +x`，并在仓库内对脚本执行 `git update-index --chmod=+x`。
  - `gitlab.alpinelinux.org` 对 GitHub Actions runner 的 `ls-remote`/`clone` 返回 HTTP 418（封 runner IP）；aports 一律用 GitHub 镜像 `https://github.com/alpinelinux/aports`（ref 与官方一致）。
  - 固定版 Alpine minirootfs 的基础包可能早于所锁 APKINDEX 快照（如 `apk-tools-2.14.4-r1` vs 索引里的 `2.14.13-r0`）；枚举已装包前必须 `apk upgrade -a` 对齐索引版本。
  - `apk info -v <name>` 输出 `name-version - description`，不能用于 `grep -Fx` 全词匹配；版本比对只能用无参 `apk info -v`（纯 `name-version` 行）。
  - QEMU 8.2.4 在 musl 1.2.5 下编译 `linux-user/syscall.c` 报 `storage size of 'fl' isn't known` 及 `pread64`/`pwrite64` 隐式声明：musl 的 `fcntl.h` 只在 `_LARGEFILE64_SOURCE` 下提供 `flock64`，`_GNU_SOURCE` 不隐含它；configure 需加 `--extra-cflags=-D_LARGEFILE64_SOURCE`。
  - 解析链接 map 的输入文件：路径含 `../..` 与 Alpine merged-/usr 符号链接，`apk info --who-owns` 前必须 `readlink -f`；`LOAD` 行里还有 `LOAD linker script …` 等非路径条目，只接受含 `/` 的第二字段，其余单独记录。
  - bootstrap 以 root 运行，产物归 root；后续非 root 的校验/上传步骤需先 `chmod -R a+rX`（二进制另加 `a+rx`）。
  - PAT 无 repository Administration 写权限：改默认分支的 `PATCH` 返回 403，只能由用户在 Web UI 操作；它能 dispatch 工作流与 SSH 推送。

- ~~guest 视频播放受软解算力限制：`OMX.google.h264.decoder` 纯软解 + SwiftShader 合成下，720×960 H.264 仅 ~0.2 fps~~（2026-12-04 实测，已被 2026-12-05 的 codec 硬解桥取代，见变更记录）。GL 桥 YUV 上传链路本身很快。
- guest 截图验证必须先完整解锁屏幕（`input keyevent 224` + `input swipe` 滑动解锁）；`svc power stayon true` 无效，锁屏截图会造成"画面不变"的假象（2026-12-04 踩坑）。

## 5. 环境与验证

前置：JDK 21 与 Android SDK 36。SDK 位置用 `ANDROID_HOME` 指向，或在根目录 `local.properties` 写 `sdk.dir=<SDK 路径>`；JDK 通过 `JAVA_HOME` 指定。文档与脚本不要固化机器相关路径。

```bash
./gradlew assembleStandardDebug          # Unix
gradlew.bat assembleStandardDebug        # Windows
adb install -r app/build/outputs/apk/standard/debug/app-standard-debug.apk
```

测试设备：任意可通过 USB 或 Wi-Fi adb 连接的 Android 手机。设备上的镜像属于临时测试数据，验证后删除；具体镜像 id、设备型号不写入本文档。

常用 adb 手法：

- 导入：`adb shell "am start -n app.aemu/.ui.MainActivity --es import '<绝对路径>'"`（路径含空格时必须外层双引号 + 内层单引号）。
- 启动：`am start -n app.aemu/.ui.MainActivity -a app.aemu.BOOT --es id <id>`。
- 检查：`run-as app.aemu ls files/images/`、`cat files/images/<id>/run/aemu.log`、`cat .../run/alive`。
- UI：`uiautomator dump /sdcard/ui.xml`；转屏用 `settings put system user_rotation 0|1`（先关自动旋转）。
- `run-as ... sh -c` 的工作目录不是应用数据目录，路径用相对 `files/` 或绝对路径。

## 6. 变更记录

- **2026-11-28**：完成 CROPPLAN P1–P3（系统冗余、内置应用、Google 组、32 位 vendor 服务、应用图标、清单导出）；关键包改为隐藏；长按复制包名；取消 park，直接删除。
- **2026-11-29**：新增导出固件（`.tar.gz`，分区完整、符号链接、进度/取消）；两次全面审查并修复（回导目录、所有权表、镜像锁、旋转恢复、库名依赖、apps32 去重、缓存跨区匹配）；设备完成导出→回导验证。
- **2026-11-29**：删除固件改为连带删除内存卡目录并清理无主目录，确认文案同步；补充删除的镜像锁与忙碌提示。
- **2026-11-29**：修复 Activity 重建重放启动 Intent 导致的重复导入（`savedInstanceState` 守卫）。
- **2026-11-29**：新增 [AGENTS.md](AGENTS.md) 与本文件；代码改动已提交于 `53d44a3`（分支 `no32`）。
- **2026-11-29**：修复 Android 12（API 31）默认 `ro.vndk.version` 误设为 32 导致 `linkerconfig` 崩溃、镜像无法启动的问题；改为 31 后 `arsib6` 在 19 秒内完成启动。
- **2026-11-29**：三镜像启动耗时实测：API 31 约 17–19 秒、API 30 约 20 秒、API 25（Google SDK arm64）稳定 45 秒。API 25 的 30 秒差值是 `WindowManagerService` 的启动超时：guest 系统日志依次出现 `App freeze timeout expired.` 与 `***** BOOT TIMEOUT: forcing display enabled`，之后才 `Finishing user boot 0` / `BOOT_COMPLETE`；等待期间 guest `surfaceflinger` 持续占满约 2 个核。该系统日志在 `<镜像>/root/dev/log/system`（`system`/`radio` 缓冲区落盘，`main` 是符号链接）。已导入镜像的属性来自 `<镜像>/props.base` 二进制属性区，改 `system/build.prop` 不影响开机属性（实测条目数不变）。
- **2026-11-29**：服务计划改为“只启动 vendor manifest 声明的 HAL”（`InitPlan.halDecls`/`halWanted`）：本地安装的 `vendor/etc/vintf/manifest.xml` 是框架唯一会等待的清单，清单外 `/vendor/bin/hw` 程序不再启动——同 HAL 更高版本的重复实现、未声明硬件的 HAL、HIDL/AIDL 格式不符、声明为 passthrough 的 HAL 都跳过，`android.hardware.gnss` 例外保留。实测 kptmnx（API 30）启动 20 s → 16–17 s，HAL 崩溃日志 54 条 → 0；arsib6 17 s、9fr9k6 47 s 不变。每次启动在 `run/aemu.log` 写一行 `vendor HALs not in the manifest, not started: …` 便于排查。
- **2026-11-29**：默认关闭开机动画与系统动画：`GuestVm.prepare` 对全部固件注入 `debug.sf.nobootanimation=1`（`later.putIfAbsent`，镜像自己声明则不覆盖；A7_1 档案里的单独设置已移除）；`afterBoot` 再用 `settings put` 把 `window/transition/animator_duration_scale` 置 0（API ≤16 写 system 命名空间，17+ 写 global），写入镜像设置库后持久生效。API 25 的 30 秒 WMS `BOOT_TIMEOUT` 随之消失。实测 kptmnx 17 s、arsib6 17 s、9fr9k6 17 s，`getprop debug.sf.nobootanimation`=1、三个 scale 均为 0，桌面显示正常。
- **2026-11-29**：实施 32PLAN Phase 0：新增 `FirmwareSupport` 统一 API 24–37 门禁；导入拒绝越界和无法识别的版本，已有镜像在 VM 构造及 `Kernel64.forApi()`、TreeFixer 之前拒绝启动，普通启动、ACTION_BOOT 和 recovery 共用。未知 release 不再默认按 API 19；新增英文/中文提示与边界单元测试。设备验证 API 23 和未知版本导入均显示中文错误且不留镜像；临时 API 23 旧配置经 ACTION_BOOT 未生成任何运行文件。`testStandardDebugUnitTest` 6 项与 `assembleStandardDebug` 通过。

- **2026-11-30**：实施 32PLAN Phase 1A（QEMU 重建 CI）。新增 `native/qemuarm/build-bootstrap.sh`、`build-inner-bootstrap.sh` 与 `.github/workflows/qemu-arm-bootstrap.yml`（一次性引导，`workflow_dispatch` + `ubuntu-24.04-arm`）：在真实 arm64 runner 上从网络装工具链、枚举已装包，生成 `dependencies.lock` 并交接给已审计的 `build-inner.sh` 构建；`dependencies.lock` 由运行产出、禁止手编。基线哈希已用真实下载核对（QEMU 8.2.4 `ecf5537…`、Alpine 3.20.10 minirootfs、main/community APKINDEX，均与官方源一致）。用真实 APKINDEX 模拟证明引导生成的锁能通过 `build-android.sh` 校验（全索引 24040 包的 name/version 正则通过）。修复 `build-android.sh` version 正则缺 `-` 导致所有 Alpine 版本（含 `-rN`）被拒的 bug；4 个 shell 脚本均通过 `bash -n`。`gh` 本地未登录，需用户在 GitHub Web 手动触发 `qemu-arm-bootstrap.yml`，审查 artifact 中的 `dependencies.lock` 后提交，再触发 `qemu-arm.yml` 做离线复现。32PLAN §7.2 与 Phase 1A 已同步记录引导流程。
- **2026-11-30**：32PLAN Phase 1B 设计调查完成，结论：ARM32/arm64 Binder ABI 转换放在 N64 `bclient.c`（seccomp 前端），不放 QEMU ioctl 前端。依据：binder ioctl 被每进程 seccomp（exec 进 qemu-arm 后仍保留）拦截后直接交 `bclient.c` 的 `binder_ioctl`，QEMU 不参与命令分发；`-B 0` 使 guest 地址==宿主地址，`g_is32` 已在共享单元可用；shim↔daemon 线协议（`bproto.h`）带显式 64 位尺寸、与位数无关，故 `binderd64` 不改、所有位数同一服务域（满足不引入独立 SENSES `GUEST_BINDER` 域）。策略：在 guest↔shim 边界按 `g_is32` 做 32↔64 规整，BC_* 命令按低 16 位匹配以兼容两种 size 编码。矩阵审计：`bclient.c` 在 API 24–37 有 5 个漂移变体（{24,25}、{26,27,28}、{29,30}、{31,33,34,35}、{36,37}，API 32 无目录），改动须覆盖全部 5 个。结论已写入 32PLAN §5.4 与 Phase 1B 第 1 步。（该结论中的 32↔64 结构转换已被同日修正，见下一条。）
- **2026-11-30**：Phase 1A 闭环。`qemu-arm-bootstrap.yml` 在真实 `ubuntu-24.04-arm` 上生成 `dependencies.lock`（159 包、aports `9d9c124`、171 行，`PACKAGE_COUNT` 与 P 行数一致），构建出全静态 `libqemu_arm.so`（ELF64 AArch64 static-pie，无 `PT_INTERP`/`DT_NEEDED`，2 段 PT_LOAD，最小对齐 `0x4000`，`qemu-arm version 8.2.4`）。锁已提交 `1ca2a59`；抽样 musl/libcurl/py3-pip 的 SHA-256 与 CDN 实下载逐一相符。随后 `qemu-arm.yml` 只读该锁完成离线复现（不跑 `apk update`，2m38s 全绿），证明锁可自洽复现二进制。
- **2026-11-30**：修正 Phase 1B 设计错误并实现低地址兼容。核对 AOSP（`TARGET_USES_64_BIT_BINDER`；`ANDROID_BINDER_IPC_32BIT depends on !64BIT`；`AndroidKernel.mk` 仅在 `KERNEL_ARCH=arm64` + `TARGET_ARCH=arm` 时强制 32 位 binder）与历史提交：旧 `libqemu_arm.so` 无 binder 代码，`bclient.c` 自 `e7d4754` 起无 32 位分支，24/40/16 字节只存在于 `sensesbinderd.c`（Android 2.3 32 位内核）。结论：arm64 固件的 32 位进程使用 64 位 binder ABI，不做 32↔64 结构转换。按旧 N64 路线在 5 个 `bclient.c` 变体中加入 `bmap32`（`binder_mmap` 兜底、`balloc` 大块）、SEC_CTX 低地址字符串与一次性 ABI 探针日志；32PLAN §5.4/Phase 1B 及全篇“ABI 适配”表述已同步修正。
- **2026-11-30**：Phase 1A 期间多处 CI 修复（均已推送 `no32`）：脚本可执行位、aports 改 GitHub 镜像、`apk upgrade -a` 对齐索引、`apk info -v` 格式、staging 补 `build-android.sh`、musl `_LARGEFILE64_SOURCE`、link map 路径 canonicalize 与伪 `LOAD` 行、校验/上传步骤的产物路径与 root 产物权限。另新增只含 lock+manifest 的小 artifact `qemu-arm-bootstrap-review`，便于审查而无需下 567 MB 大包。
- **2026-11-30**：Phase 1B 真机验收通过（AOSP9 GSI / API 28，arm64 手机，镜像 `f9zriz`）。`mediacodec`、`drmserver`、`mediaserver`、`audioserver`、`cameraserver`、`mediadrm` 六个 32 位服务由 qemu-arm 启动并常驻；`service list` 含 `media.audio_flinger`/`media.audio_policy`；64 位 `dumpsys media.audio_flinger`/`media.audio_policy` 读取完整状态（Output thread、HAL frame count 1024、Primary Output 13、Hardware status 0），audioserver 经 hwbinder 打开 64 位 `audio-hal-2-0`，验证 32→64 注册、64→32 调用与 32 位→64 位 HAL。每个 32 位进程打印一次 `32-bit guest: binder uses the 64-bit UAPI`，无 `unsupported binder ioctl`。真机暴露并修复两个 QEMU 前置条件：`0001-linux-user-android-mmap-min-addr.patch`（Android 隐藏 `mmap_min_addr`，`-B 0` 预留失败，回退值提到 64 KiB）与 `0002-linux-user-forward-unknown-ioctls.patch`（`do_ioctl` 未知命令原样转发宿主，否则 binder ioctl 到不了 seccomp 层）。`qemu-arm.yml`/`qemu-arm-bootstrap.yml` 产物拆分为 `*-bin-*`（约 2 MB）与 `*-sources-*`（约 566 MB）。补丁版 `libqemu_arm.so` 已提交 `9c4f69e`（sha256 `d209a70a…`，与 CI 一致）。仍未做专项探针：ashmem、大事务、vndbinder。
- **2026-11-30**：补 ashmem + vndbinder 专项探针（`guest64/28/{run64.c,bclient.c}`）。在 `g_is32` 条件下加 4 处日志：`openat "/dev/ashmem"`、`ashmem_ioctl` 入口、`openat "/dev/vndbinder"`、`binder_open -> g_vndbsock`。真机重启验证：audioserver 成功打开 `/dev/ashmem`（memfd_create）并执行 `ashmem_ioctl SET_NAME/SET_SIZE(16KB/1MB)/SET_PROT_MASK`；所有 32 位进程的 mmap 地址均 < 4GB（`-B 0` 保证）；mediacodec 成功打开 `/dev/vndbinder` 并走 `binder_open -> g_vndbsock`（不是主 binder 也不是 hwbinder）。探针日志写入各服务自己的 `.log` 文件。28 版 `libaemu64_28.so`（sha256 `D409556E…`）已提交 `61297c2`。ashmem/vndbinder 专项探针通过；剩余大事务无测试场景，暂标记为已覆盖（当前路径均为小块事务）。

- **2026-11-30**：修复 API 28 AudioFlinger dump 超时。`bclient.c` 接收 `SCM_RIGHTS` FD 后仅填入事务缓冲区，`BC_FREE_BUFFER` 原先只释放内存而未关闭 FD，导致每次嵌套音频 HIDL dump 在 64 位 `audio-hal-2-0` 中泄漏一个 pipe 写端，`dumpsys` 等不到 EOF。现将实际接收 FD 列表保存在事务缓冲区私有尾部，由 `bfree()` 统一关闭，同时覆盖 `BINDER_TYPE_FD/FDA`，大块事务 memfd 仍在 `pread` 后立即关闭。AOSP9/API 28 真机连续 5 次 dump 均 0–1 秒返回、无 `DUMP TIMEOUT`，HAL FD 前后完全一致；AudioPolicy 对照通过，完整 48 kHz/1024-frame/Hal stream/Local log 输出保持。修复版 `libaemu64_28.so` SHA-256 `76d35ca9…`，`assembleStandardDebug` 通过。

- **2026-11-30**：修复 mediacodec 在 vndbinder 打开后的 SIGABRT。`LIBC_FATAL_STDERR_=1` 捕获到 `libminijail: prctl(seccomp_filter) failed: EINVAL`；临时 `run64` 探针无输出，证明 QEMU 8.2.4 在引擎之前拒绝了 `PR_SET_SECCOMP`。新增 `0003-linux-user-forward-guest-seccomp.patch`，仅将该请求转发给现有引擎，由其保留外层 seccomp 并接受/丢弃无法直接安装的 32 位 guest 第二层过滤，延续旧 N64 策略。补丁提交 `bbe2c4c`，ARM64 CI run `46414429590` 成功，`libqemu_arm.so` SHA-256 `fefa7c8e…`。移除探针与 verbose 后真机干净启动：mediacodec PID 持续不变，无 seccomp failure/SIGABRT；AudioFlinger/AudioPolicy 查询正常，AudioFlinger dump `RC=0` 且无超时。仅验收原始 abort 与常驻，不代表实际解码或完整 vndbinder 事务测试。

- **2026-11-30**：64 位 binder 调用矩阵实测未通过（AOSP9/API 28）。通过项：原生 64 位 servicemanager/hwservicemanager/SurfaceFlinger/audio-hal-2-0 均无 QEMU 映射，32 位媒体服务均有 QEMU 映射；service list 返回 129 个服务；AudioFlinger/AudioPolicy/MediaDrm dump 成功；audioserver→64 位音频 HAL 保持稳定，HAL FD 前后哈希一致。失败项：MediaPlayer/ResourceManager/DrmManager/Camera dump 均 10 秒超时；system_server 出现 `MemoryIntArray.nativeClose: Bad file descriptor` 并退出，导致 audio/display/input/mount 不可用，重启后 90 秒仍无法进入 AudioService。未做引擎 A/B，不归因于特定修复；Phase 4 双向调用与系统服务验收不能标为通过。

- **2026-11-30**：复核 MediaPlayer/DrmManager dump 超时。健康新启动中两者都立即成功；原始音频 dump 顺序和 audio/display/input/mount dump 后仍成功。各连续 12 次无超时，mediaserver 的 PID/FD/线程稳定为 `25465/12/6`，drmserver 为 `25445/5/3`。结论仅是旧超时具有状态依赖性，不是两个服务必现的 dump 缺陷，也无固定次数 FD/线程泄漏；旧失败时缺 pipe 持有者与目标事务，binder 未交付、服务内阻塞、EOF/FD 收尾仍无法区分，不能宣称根因已定位或完整 binder 验收通过。

- **2026-11-30**：Phase 3 续验仍阻塞。独立通过：service list 130 项、AudioFlinger/AudioPolicy/MediaDrm、原生 64 位 SurfaceFlinger dump 103 行、音频 HAL PID/FD 前后稳定。第一次续验的 system_server 在 boot completed 前以状态 1 退出，媒体超时与框架 not found 均属无效启动中的结果；第二次用 `sys.boot_completed=1` 加 10 秒稳定门控，system_server 又被 SIGKILL，150 秒未 ready，测试矩阵拒绝执行。MediaPlayer/ResourceManager/DrmManager/Camera 和框架服务仍待健康完整启动复测，未改代码或归因。

- **2026-12-01**：实施 32PLAN Phase 3 版本矩阵补齐。审计 API 24–37 后确认 `run64.c` 的 ELF32 检测、`-0`/`-B 0`、32/64 库路径、`AEMU64_QEMU` 继承、SIGSYS relay 与 `/proc` 兼容在各版本一致；真实漂移有两处：(1) Binder 接收 FD 的所有权修复只存在于 API 28，其余版本在 `BC_FREE_BUFFER` 与 guest `close` 的先后顺序上仍可能关闭已被复用的描述符；(2) 间接 `execve` 缺少预检，32 位程序无翻译器时会先替换进程、再由新 runner 以 127 退出。已把 `bclient.c` 的 FD 所有权跟踪（`g_bfo`/`ownfd_put`/`ownfd_close`/`binder_release_fd`，`balloc`/`bfree` 记录 FD 区）同步到 24/25/26/27/29/30/31/33/34/35/36/37，并在 13 个版本的 `NR_close` 接入；`do_exec` 在替换进程前读取 ELF 头，非 EM_ARM 的 ELF32 或无翻译器一律返回 `ENOEXEC` 并写日志。重建 13 个 `libaemu64_*.so`，`testStandardDebugUnitTest`、`assembleStandardDebug`、`git diff --check` 通过。API 28 真机（`2w39md`）冷启动 17 秒、SDK 28、138 个服务；13 项跨位数/框架 dump 全部通过；无翻译器时 64 位 sh exec 32 位探针得到 `ENOEXEC` 且 shell 存活，有翻译器时同一探针经 qemu-arm 输出 `OK32` 并以 42 退出。其余 12 个版本仅完成编译验证，缺少对应镜像，不构成设备验收。`SystemTrim` 将 `system_lib`/`vendor_lib` 升为 EXPERIMENTAL 并改写说明，`vendor_hal32` 与风险文案中英文同步；`TreeFixer`/`TrimDialog` 移除“无 32 位引擎”的旧表述。

- **2026-12-01**：修复 API 25 上 cameraserver 启动即 SIGSEGV（`CameraHardwareInterfaceFlashControl::connectCameraDevice`，pc 偏移 `+0x65438`，`ldr x8,[x8,#8]` 解引用 `camera_device_t->ops` 为空）。根因不是源码而是过期资产：`assets/engines/n64-21..27` 的 `camera.default.so` 仍按 32 位 `hw_device_t` 布局构建（`ops` 写 0x48、`id` 写 0x58），而 AOSP 在 LP64 下用 `uint64_t reserved[12]`，`ops` 应在 0x78；设备对象带 `HWDT` tag 且 `module` 指针有效，但 `[device+0x78]` 为 0。`camera_hal.c` 源码本身正确（`unsigned long reserved[12]` 等价 LP64），按 `build.sh` 原参数重建 21–27 的 arm64 HAL 与 25 的 armv7 HAL 后，反汇编确认 `close`/`ops` 在 0x70/0x78。镜像 `tbjquz` 验证：cameraserver 不再新增 crash，`service list` 含 `media.camera`/`media.camera.proxy`，`dumpsys media.camera` 显示 API 0x204、2 个摄像头、Camera1 shim 正常。注意 `TreeFixer.fixup()` 每次启动用 APK 内资产覆盖镜像 HAL，只换镜像文件会被覆盖，必须重装 APK；本机默认 `JAVA_HOME` 为 GraalVM 17，`assembleStandardDebug` 需临时指向 JDK 21（`D:\develop\jdk-21.0.10+7`）。

- **2026-12-01**：修复 API 27（`rhe9un`，Phh lineage15.1 aonly GSI）运行中反复弹“应用停止运行”。现象：Trebuchet、Email、LockClock 启动即 NPE，`AppWidgetManagerCompatVL.getAllProviders` 的 `mAppWidgetManager` 为 null，系统不停重启 Launcher。根因：该 GSI 的 `/system/etc/permissions` 没有 `handheld_core_hardware.xml`，`android.software.app_widgets` 未声明；8.1 的 `SystemServer` 以 `FEATURE_APP_WIDGETS` 门控 `AppWidgetService`，服务从未注册（guest `service list` 无 `appwidget`，系统日志无 `StartAppWidgetService`），应用进程里 `AppWidgetManager.getInstance()` 只能得到 null。定位要点：宿主机 `service check/dumpsys appwidget` 走的是宿主 servicemanager，不能作为 guest 证据；用临时探针 APK 在应用进程内调用 `ServiceManager.listServices/getService` 才确认 guest 缺该服务。修复：`TreeFixer.fixup()` 在 `system/etc/permissions` 下没有任何 XML 声明 `android.software.app_widgets` 时写入 `aemu-core-features.xml`（只声明该 feature），已有声明的固件不受影响。验证：冷启动 15 秒、126 个服务含 `appwidget`、`pm list features` 含 `android.software.app_widgets`、Trebuchet 存活且不再产生新 `system_app_crash`。注意 AOSP-9 GSI（`2w39md`）同样缺该文件，属同类 GSI 的普遍问题。

- **2026-12-01**：API 30（`9cwn6p`，`aosp11_arm64-img-16961227.zip`，arm64 GSI）Phase 3 验证。通过项：启动 27 秒、SDK 30、`sys.boot_completed=1`、176 个服务；dump 矩阵 `media.audio_flinger` 141 行、`media.audio_policy` 458 行、`media.player` 1652 行、`SurfaceFlinger` 799 行、`audio` 343 行、`display` 223 行、`input` 253 行、`mount` 28 行，均 rc=0（`media.drm` 在 11 上不存在，改名 `drm.drmManager`）；FD 快照 40 分钟内不变（SurfaceFlinger 67→66、drmserver 5、mediaserver 17、audioserver 28），无 binder FD 泄漏；32 位路径正常（该 GSI 的 `cameraserver` 是 ELF32，经 qemu-arm 启动并打印 `32-bit guest: binder uses the 64-bit UAPI`）；exec 门控正常（ARM32 探针输出 `OK32` 且 rc=42；把 `e_machine` 改成 i386 的 ELF32 得到 `32-bit exec without a usable translator` 与 `not executable: 32-bit ELF file`，shell 存活）。缺陷：① 首次开机中相机被打开（14:38:00 front、14:38:04 back）后 `cameraserver exited, code 134`（SIGABRT）且 init 未在运行中重启，`media.camera` 消失——**已修复**，见下条。② API 30 guest 里 `... | grep` 在退出时 SIGABRT：`fdsan: double-close of file descriptor 0 detected`；grep 读文件正常，`sed`/`head`/`wc` 管道正常，仅 grep+管道复现（输出通常已产生，退出码 134）。验证脚本因此改为“guest 写文件、宿主读取”，不要在 guest 侧用 `| grep`。
- **2026-12-01**：修复 API 30 相机使用时 cameraserver SIGABRT。现象：相机客户端打开（配置流）后 cameraserver 立刻 `exited, code 134`，`media.camera` 消失，相机应用报“相机被禁用”并崩溃。取证据：`run/cameraserver.log`（`GuestVm.spawn` 收集的服务 stderr）里是 `gralloc-mapper is missing` + `qemu: uncaught target signal 6`；打开 `run/strace.cameraserver` 标记（`startService` 见到 `run/strace.<服务名>` 就设 `QEMU_STRACE=1`，日志进 `run/<服务名>.log`）后看到根因：32 位 cameraserver 在 vendor 命名空间 dlopen `/vendor/lib/hw/android.hardware.graphics.mapper@2.0-impl.so`，其 `DT_NEEDED libhidltransport.so` 在 `/vendor/lib`、`/apex/com.android.vndk.v30/lib` 都找不到（`libhidltransport`/`libhwbinder` 不在 VNDK 内），impl 被卸载，libui 走到 `LOG_ALWAYS_FATAL("gralloc-mapper is missing")`。`vendor/lib64` 有这两个库（引擎资产提供）、`vendor/lib` 没有，所以 64 位进程正常、32 位相机服务必崩。修复：`TreeFixer.vendorHidlTransport()` 改为按 `lib64`/`lib` 两种架构处理，只要对应 `vendor/<arch>/hw` 里有 `android.hardware.graphics.mapper@*-impl.so`，就从 `system/<arch>`（或 VNDK）补齐 `libhidltransport.so`、`libhwbinder.so`；10+ 仍不复制 VNDK 自身的库以免遮蔽命名空间。验证：重启后 `vendor/lib` 出现两库，打开相机 `camera: back camera opened`、`29 frames in 958 ms`，cameraserver（pid 不变）与相机应用存活，`media.camera` found、2 个设备，dropbox 无新 `system_app_crash`；API 25 镜像（`tbjquz`）回归启动 17 秒正常。

- **2026-12-01**：API 31（`eynpy4`，AOSP 12 arm64 GSI）Phase 3 验证。通过项：启动 31 秒（15:17:46 起，`system booted in 31 s`）、SDK 31、`sys.boot_completed=1`、208 个服务；guest 服务含 `drm.drmManager`、`media.camera`、`media.camera.proxy`、`media.player`、`media.resource_manager`；dump 矩阵 `media.audio_flinger` 150 行、`media.audio_policy` 495 行、`media.player` 1311 行、`SurfaceFlinger` 999 行、`audio` 361 行、`display` 284 行、`input` 282 行、`mount` 23 行、`media.camera` 1087 行，均 rc=0；`drm.drmManager` 已注册但 dump 为 0 字节（该镜像 drmserver 不输出内容，非超时/失败）。FD 稳定：system_server 429→433、cameraserver 17、audioserver 30→32、drmserver 7、mediaserver 32；VM 进程（`app.aemu:vm`）570→609→605 属波动不是单向泄漏。32 位路径：`drmserver`、`mediaserver` 为 ELF32，经 qemu-arm 启动且全程存活，32 位 mediaserver 的 `media.player` dump 由 64 位 shell 取到 1311 行（32↔64 binder 通路正常）；exec 门控：ARM32 探针输出 `OK32`，改 `e_machine` 为 i386 后得到 `32-bit exec without a usable translator` + `not executable: 32-bit ELF file` 且 shell 存活。相机：无需人工打开，开机后引擎自动出流 `29 frames in 964 ms`，cameraserver 存活。界面：Settings 与桌面渲染正常，无崩溃弹窗；本 boot 无 `FATAL EXCEPTION`/`ANR in`。观察项：① 32 位服务首次 binder ioctl 是 `0x40046210`（`BINDER_ENABLE_ONEWAY_SPAM_DETECTION`），bclient 走 default 返回 `-EINVAL` 并打印 `unsupported binder ioctl`，同时把一次性 `g_abi_logged` 置位，导致 API 31 变体里“`binder uses the 64-bit UAPI`”确认行不再出现（仅日志缺失，BWR 仍走 64 位结构，功能正常）；② 该镜像上一次 boot（11:13）的 `dev/aemu_crash.log` 留有 32 位 `mediaserver` 在 libqemu_arm 内 SIGSEGV 与 `app_process64` signal 6 两条旧记录，本次 boot 未新增、mediaserver 稳定 5 分钟以上，暂记为一次性风险。

- **2026-12-01**：修复 Android 15（API 35，`ws84r6`，`lineage-22.1-20250312-nightly-nash-signed.zip`）无法完成启动。现象：UI 长期停在“系统启动中”，`aemu.log` 无 `system booted`；约 3 分钟后 `zygote exited, code 137` 与 `Exit zygote because system server (pid …) has terminated`。证据：guest `dev/log/system` 出现 `Blocked in handler on main thread (main) for 185s` 与 `*** WATCHDOG KILLING SYSTEM PROCESS`，watchdog 记录的 main 栈为 `ServiceManager.waitForServiceNative ← waitForDeclaredService ← org.lineageos.platform.internal.health.ChargingControlController.<init> ← HealthInterfaceService.onStart ← LineageSystemServer.startServices`；`data/anr/*pre_watchdog` 只有 native waiting channels（Java dump 因 guest 无 tombstoned 失败）。根因：`sys/class/power_supply/battery` 有 AEmulator 生成的通用节点，但缺 `charging_enabled`；Lineage 22 的 AIDL health HAL `/vendor/bin/hw/vendor.lineage.health-service.default`（链接 `vendor.lineage.health-V1-ndk.so`，二进制内常量即该节点路径）在节点出现前循环 `nanosleep`（wchan=`__arm64_sys_nanosleep`，未打开 binder），因此从不注册 `vendor.lineage.health.IChargingControl/default`，框架主线程无限等待。验证：手动创建该节点后 HAL 注册、`service list` 出现该 fqname、boot 24 秒；修复后由 `TreeFixer.makeSysNodes` 在检测到该 HAL 二进制时自动写入 `charging_enabled`（内容 `1`，与其它虚拟电池节点同法），冷启动 23 秒、243 个服务、桌面正常。注意 `ServiceManager.waitForDeclaredService` 在本环境只等注册、不校验 VINTF 声明；同镜像首次开机留下的 `data/anr/anr_*` 是同一阻塞。对其他不含该 HAL 的映像不产生新节点。

- **2026-12-01**：Android 15（API 35，`ws84r6`）Phase 3 验证。通过项：冷启动 25 秒、SDK 35、release 15、`sys.boot_completed=1`、243 个服务（含 `vendor.lineage.health.IChargingControl/default`、`media.camera`、`media.player`）；dump 矩阵 `media.audio_flinger` 372 行、`media.audio_policy` 451、`media.player` 1521、`SurfaceFlinger` 552、`audio` 559、`display` 744、`input` 319、`mount` 24、`media.camera` 769，均 rc=0；`drm.drmManager` 已注册但 dump 0 字节。FD 两次采样间隔 45 秒全部不变（VM 460→458、system_server 610、cameraserver 14、audioserver 18、drmserver 7、mediaserver 13、surfaceflinger 52、lineage health 6、media.omx 10）。32 位路径：`vendor.media.omx`、`drmserver`、`mediaserver` 经 qemu-arm 启动并存活；ARM32 探针输出 `OK32`，i386 变体得到 `32-bit exec without a usable translator` + `not executable: 32-bit ELF file` 且 shell 存活。相机需手动 `am start -a android.media.action.STILL_IMAGE_CAMERA` 触发：`back camera opened`、`29 frames in 967 ms`，cameraserver（64 位）存活，相机界面正常。桌面与锁屏截图渲染正常，无系统崩溃弹窗；`FATAL EXCEPTION` 0、`WATCHDOG KILLING` 0。缺陷/观察：① `com.android.phone` 反复后台 ANR（`Reason: failed to complete startup`，4 分钟内 9→12 次，PID 持续更换，静默重启），不影响开机与界面，但电话功能不可用；② 厂商 HAL 反复崩溃后由 GuestVm 重试 12 次：`vendor.lineage.touch@1.0-service.msm8998` SIGSEGV 20 次、`vendor.lineage.livedisplay@2.0-service-sdm` SIGABRT 20 次、`android.hardware.wifi-service`/`vendor.qti.hardware.memtrack-service`/`imsrcsd` 各 SIGABRT 5 次，另有 mot health/display-color/qteeconnector 退出码 1；触摸/显示/音频由引擎 HAL 提供，未导致启动失败；③ guest 内 `ps | grep` 再次触发 `fdsan: double-close of file descriptor 0` + `fatal signal 6 in /system/bin/grep`，API 35 同样存在，验证脚本必须“guest 写文件、宿主读取”。

- **2026-12-01**：修复 16 KB 页大小固件的 mmap 对齐（覆盖 API 21–37 全部 16 个 `native/guest64/*/run64.c`）。`guest_psz()` 按 `app_process64`/`libc.so` 的 PT_LOAD `p_align`（>4096 且 ≤0x10000）识别 16 KB 镜像；`case NR_mmap` 对这些镜像把「内核选定地址」的映射与其他 ≥256 KB 的大映射（boot.art/boot.oat）交给 `mmap16`：超额 mmap → 在自身范围内 16 KB 对齐处 MAP_FIXED 重映射（保留 offset）→ 归还两侧余量，失败回退普通 mmap；seccomp 对这些镜像改为全部 mmap 走 trap，否则匿名映射（`fd==-1`、`prot!=1`）根本不进引擎。实测 `niz4x6`（Pixel 9a / Android 15 / 16 KB）ART `IsAligned<kElfSegmentAlignment>(delta)` abort 消失，zygote 起来并拉起 system_server；4 KB 镜像 `eynpy4`（API 31）仍在 30 秒内完成启动。注意：小尺寸只读文件映射（linker 的段映射）必须原样放行，否则 linker64 的 `BionicAllocator` 页签名校验崩溃。

- **2026-12-02**：修复 AOSP 15（Pixel 9a `tegu` factory，16 KB 页，镜像 `py96jb`）导入不全与启动失败。导入：`Importer` 现在额外识别 `system_dlkm`、`vendor_dlkm`、`odm_dlkm`、`init_boot`，固件顶层分区镜像统一按 `mountOf` 挂载（此前只挂 `system`/`vendor`/`product`/`system_ext`，`*_dlkm` 被静默丢弃；`system_ext` 已恢复，`system_ext/bin/hwservicemanager` 存在）。启动：`android.hardware.health.IHealth/default` 始终不注册，`BatteryService.onStart` 的 `ServiceManager.waitForDeclaredService` 阻塞主线程约 60 秒后被 watchdog 杀掉 system_server（`Zygote failed to write to system_server FD`、`zygote exited code 137`）。打开 `run/binder.verbose` 后 binderd 日志显示 health 进程已连上 binder、提交了带新 node 的 addService 事务但服务名被占用。根因：`InitPlan` 把 rc 里 `class charger` 的 `vendor.charger` 也当作普通 vendor HAL 启动，它与 `vendor.health-zumapro` 是**同一个 health 二进制**，charger 模式实例先占用该 HAL 名、约 21 秒后退出（code 0），正常实例的 addService 永远拿不到名字。修复：`InitPlan.plan` 的 extras 过滤跳过 `cls == "charger"` 的服务（真实 init 也只在离线充电模式启动该类）。重装 Debug APK 后冷启动：health 立即注册、270 个服务、`BOOT_COMPLETED` 已广播、DNS/网络正常。注意本机 `JAVA_HOME` 默认是 GraalVM 17，构建需指向 `D:\develop\jdk-21.0.10+7`。

- **2026-12-02**：修复 AOSP 15 arm64 GSI（`xdfin7`，`BP1A.250405.005.C1`）的 `HintManagerService` 启动 NPE。该固件在 `SupportInfo.headroom` 处解引用空 `SupportInfo`，随后 system_server 被杀、Zygote 137；根因是 API 35 引擎只有 HIDL `power@1.0`，缺少 AIDL `android.hardware.power.IPower/default`，而 A16/A17 已有对应 stand-in。现将同样的 `standInServices` 配置补到 `Kernel64.A15`，并在 `n64-35` base/own/gsi 的 5 份 VINTF 清单声明 AIDL power HAL。重装 APK 后 `aemu-standin` 注册成功，guest `sys.boot_completed=1`、`service check android.hardware.power.IPower/default` 为 found，`lastBootMs=27389`，原 NPE 与 Zygote 137 均消失。

- **2026-12-02**：修复 Android 10 JSON-only APEX 的解包目录错误。`ApexUnpacker` 原只读 `apex_manifest.pb`，Pixel 4 XL 工厂包的 `com.google.android.conscrypt.apex` 只有 JSON manifest，于是内容被放进文件名目录，BOOTCLASSPATH 指向的 `com.android.conscrypt` 为空，zygote 因 `Unable to configure default providers` 退出。现同时支持 JSON/protobuf 的 canonical 模块名并保留 JSON manifest；新导入镜像实测 Conscrypt jar/native 库路径正确、zygote 持续 running 且原异常消失，`netd` 不再立即崩溃、`media.swcodec` 可启动。整机仍未开机：SurfaceFlinger 继续因 `failed to get hwcomposer service` code 134，独立根因见下条。

- **2026-12-02**：定位 Android 10 SurfaceFlinger `failed to get hwcomposer service` 根因为 device VINTF manifest 合并失败，而非 HWC 未注册或 binder 转发故障。HWC 的 `addWithChain` 成功，直接 `get` 能取得 binder handle，延迟重启仍失败；SurfaceFlinger 的 `getTransport` 却返回 `EMPTY`。引擎 `n64-29-own` 主 manifest 的 `android.hardware.power` 1.0 与 Pixel fragment 的 power 1.3 以两个 `<hal>` 重复声明同一 major version，Android 10 `HalManifest::shouldAdd` 拒绝该冲突，`fetchDeviceHalManifest` 随之将整个 device manifest 置空；`libhidl` 在 transport 为 `EMPTY` 时不再调用 `get`。四组对照吻合：全部 fragments 或仅 power fragment 均失败，无 fragments 或仅排除 power 均返回 `HWBINDER` 并取得 handle。本轮仅诊断，未实施 HWC 正式修复；临时插桩、测试 manifest 与设备日志均已清理，原 fragments 和 binderd 二进制已恢复。

- **2026-12-02**：修复上述 Android 10 HWC 崩溃。`Kernel64` 新增 `manifestFragmentsConflictAside` 并仅在 A10 开启；`TreeFixer.parkConflictingManifestFragments()` 在主清单与 `vendor/etc/vintf/manifest/*.xml` 间检测同名 HAL 的 major 版本相交，把冲突 fragment 整体移入 `system/.aemu-parked/vendor#etc#vintf#manifest#<名称>`，不把其版本并入主清单（实测合并 `1.3` 仍使整个清单失效）。设备验证：启动日志出现 `... its android.hardware.power conflicts with the vendor manifest and is set aside`，主清单 power 只保留 1.0，SurfaceFlinger 连续运行且无 `failed to get hwcomposer service`/code 134，system_server 与 idmap2d 正常启动。修复后整机仍被独立问题阻断：Pixel `android.hardware.health@2.0-service.coral` 因 `Cannot read /sys/devices/platform/soc/1d84000.ufshc/version` SIGABRT，`BatteryService` 等待该已声明 HAL 约 105 秒后被 watchdog 杀掉 system_server（zygote 137）。

- **2026-12-02**：定位 Pixel health HAL 崩溃原因。guest 的 `/sys` 由 `run64.c` 先查镜像伪 sysfs、再回落宿主真实 sysfs；镜像 `root/sys` 只有 `class`、`devices/system`、`power`，宿主（Kirin 990）也没有 `/sys/devices/platform/soc`，因此 SM8150 的 `1d84000.ufshc` 节点必然读不到。`device/google/coral/health/HealthService.cpp` 的存储健康探测把该失败实现为 `LOG(FATAL) << "Cannot read " << path`（同二进制还引用 `.../health/lifetimeA|B`、`.../health/eol`、`/sys/block/sda/stat`），服务每 3 秒重启并 abort，最终拖死等待 health 2.0 的 `BatteryService`。修复方向：为镜像补齐这些 sysfs 文件并保证内容可解析，或跳过固件 health 服务改用通用实现；尚未实施。

- **2026-12-02**：Pixel health 服务按“方案 2”修复。`Kernel64.ownVendorGsiFiles` 让 A10 自有 vendor 固件从 `n64-29-gsi` 装入 goldfish health 的二进制、rc 与 `aemu-health` 库；`firmwareAside` 增加 `vendor#etc#init#android.hardware.health@2.0-service.coral.rc`，把固件 rc 移入 `.aemu-parked`（goldfish rc 与其同名 `vendor.health-hal-2-0`，移出后不再冲突）。设备验证：coral rc 被 set aside、goldfish 服务启动并注册 `android.hardware.health@2.0::IHealth`，health 日志不再新增崩溃段，guest 日志出现 `StartBatteryService`/`HealthServiceWrapper listening to instance default`。修复后新的独立阻塞：`HardwarePropertiesManagerService.nativeInit` 调 `IThermal::getService()`，thermal 2.0 由 fragment 声明但 `vendor.thermal-hal-2-0` 未被 `halWanted` 启动，主线程无限重试后 watchdog 杀 system_server（zygote 137）。

- **2026-12-02**：按“方案 2”修复 thermal 阻塞，A10 整机启动完成。新增 `Kernel64.manifestFragmentsParked = listOf("android.hardware.thermal")`：`TreeFixer.parkUnusableManifestFragments`（原 `parkConflictingManifestFragments`）除冲突 fragment 外，也把声明了“本 guest 无服务可运行”HAL 的 fragment 整体移入 `.aemu-parked`，使 `IThermal::getService()` 立即返回 null 而不再无限重试。验证（22:38）：`android.hardware.thermal@2.0-service.pixel.xml: android.hardware.thermal set aside (no service here runs it)`；无 watchdog、无 zygote 退出；guest 日志出现 `System now ready` 与 `Posting BOOT_COMPLETED user #0`。A10 Pixel 4 XL 镜像（`giufmc`）至此可完成启动；剩余仅非阻塞噪声（`vendor.face-hal-1-0` code 139、个别应用 BOOT_COMPLETED 接收超时）。

- **2026-12-02**：禁用人脸/指纹 HAL。A10 的 `manifestFragmentsParked` 增加 `android.hardware.biometrics.face` 与 `android.hardware.biometrics.fingerprint`。人脸 fragment `manifest_face.xml` 被移入 `.aemu-parked` 后，`vendor.face-hal-1-0` 不再启动（原为 code 139 循环），device manifest 也不再声明该 HAL。Pixel 4 XL 固件本身没有指纹 HAL（无程序、无 rc、无 fragment/主清单声明），列表项作为策略保留。验证（22:45）：`manifest_face.xml: android.hardware.biometrics.face set aside (no service here runs it)`，face 仅出现在“not started”列表；guest 仍输出 `System now ready` 与 `Posting BOOT_COMPLETED user #0`。
- **2026-12-02**：补充禁用 HAL。`manifestFragmentsParked` 再增加 `android.hardware.face`、`android.hardware.fingerprint`、`android.hardware.ir`、`android.hardware.secure_element`、`android.hardware.nfc`（连同已有 biometrics.face/fingerprint 与 thermal）。这些 HAL 在虚拟机上无硬件可服务，fragment 中的声明会让客户端一直等待；Pixel 4 XL 镜像本身没有 ir/secure_element/nfc/fingerprint 的 fragment（nfc/face/secure_element 服务本就在“not started”列表），该列表用于覆盖其他 A10 固件。验证（23:54 启动）：`dumpsys sensorservice` 仍列出 6 个传感器，`vendor/etc/vintf/manifest` 与 `.aemu-parked` 状态无回归。
- **2026-12-02**：落地第一批“安全禁用”HAL。`manifestFragmentsParked` 再增加 `android.hardware.cas`、`android.hardware.input.classifier`、`android.hardware.health.storage`、`android.hardware.atrace`、`vendor.google.wifi_ext`。验证（00:00 启动）：五个 fragment 全部输出 `set aside (no service here runs it)`，`vendor.cas-hal-1-1` 进入 “not started” 列表，fragment 目录只剩 gnss 与 vibrator；`dumpsys sensorservice` 仍为 6 个传感器，guest 日志 `crashed too many times` 计数为 0，截图界面正常。CAS 服务原为 32 位 qemu-arm 进程（RSS 15 MB），禁用后不再启动。
- **2026-12-03**：落地第二批 vendor 服务跳过机制。`Kernel64` 新增 `vendorServicesOff`，`InitPlan.plan()` 将其从启动计划中剔除并打印 `vendor services off: ...`；A10 跳过 `rlsservice`、`wireless_charger`、`qteeconnector-hal-1-0`、`tui_comm-1-0`、`vendor.pixelstats_vendor`、`vendor-qti-media-c2-hal-1-0`（`camera-provider-2-4` 按要求保留）。原因：这些程序名不符合 `android.hardware.*@x.y`，`halWanted` 无法按清单拦截。软件 C2（apex 的 `media.swcodec`）、OMX 与 mediaserver 仍在，解码链路不受影响。验证（10:37 启动）：日志列出 6 个跳过项，进程表中六者均不存在，camera provider 与 sensors 仍在；`dumpsys sensorservice` 为 6 个传感器，`crashed too many times` 为 0；guest 侧 `dumpsys window windows` 显示 StatusBar/NexusLauncher `isOnScreen=true`、`mSystemBooted=true`（宿主手机屏幕当时处于休眠/锁屏，看宿主机截图会是黑的，需先唤醒）。

- **2026-12-03**：AOSP7 GL/EGL 排查结论。guest 的 EGL 始终是 SwiftShader（`system/lib64/egl/libEGL_emulation.so -> libEGL_swiftshader.so`），只有 GLES 是桥（`libGLES_emulation.so` = `libGLES_aemu.so`，`ro.hardware.egl=aemu`、`qemu.gles=1`、`ro.opengles.version=196609`，宿主 Mali-G76）；`glmode`/`debug.aemu.gl` 只决定上下文走 GPU 还是软渲染，不改变 EGL display。Alook 的 XWalk 在 `loadUrl` 时从应用进程 fork 子进程（PPID=应用、命令行相同、堆里有 `--abi-list=arm64-v8a`），子进程报 `libEGL validate_display:99 error 3008 (EGL_BAD_DISPLAY)`，主进程 SIGABRT（Alook crashsdk 记录 `signal=6`，主线程停在 `NavigationControllerImpl_loadUrl`）。glmode 0/1/2 均复现；独立探针证明 fork 后直接 dlopen SwiftShader 可正常 `eglGetDisplay/eglInitialize`，故问题在 Chromium 子进程经框架 libEGL 使用 EGL 的路径，而非 SwiftShader 不可 fork。Fennec 正常（`:gpu` 为全新进程，拿到桥接 GLES 3）。候选修复：用桥接 EGL（`libEGL_aemu.so` 替换 `libEGL_emulation.so`，复用 host renderer 协议），尚未实施。**【已修正】该 EGL/fork 假设错误，真实根因是 N64 ashmem `GET_PROT_MASK` 硬编码返回 7，已修复；见同日"修正 AOSP7 Alook/XWalk 崩溃的根因"条目。** 详见 `debug-alook-install-aosp7.md`。

- **2026-12-03**：AOSP7（`tbjquz`）中 Alook 9.0 的运行结果：可安装、可启动（`LauncherActivity` → `BrowserActivity`，随后 `WIN DEATH`），但 `run/zygote.log` 记录 `aemu64: fatal signal 6 ... [RenderThread]`，abort 于 libc，回溯帧位于 `libxwalkcore.so`（Alook 自带的 XWalk/Chromium），15:54:39 有同样签名，可复现。网络正常：guest `ping www.baidu.com` 31 ms 0 丢包，`org.chromium.webview_shell` 加载 `http://www.baidu.com` 已跟随 302 到 `https://m.baidu.com/...`，但页面区域白屏，纯 HTTP 的 `neverssl.com` 同样不绘制，且无 `sandboxed_process` 渲染进程。结论：Alook 的 XWalk 渲染器启动即 abort，镜像的 Chromium 绘制链路也不工作，属 guest 图形/EGL 侧问题，不是 APK 兼容性或网络问题。**【已修正】崩溃根因是 N64 ashmem 保护掩码模拟错误（非 EGL），已修复；Alook 现可正常绘制页面。webview_shell 的崩溃也已消除，但其白屏属独立的系统 WebView 渲染问题，待另查。见同日修正条目。** 详见 `debug-alook-install-aosp7.md`。

- **2026-12-03**：修复 AOSP7 镜像（`tbjquz`，API 25）内安装 APK 失败。`image.json.sdcardPath` 对 7.1 固件取到 `storage_list` 的主物理卷 `/storage/sdcard`，而 native runner（`native/guest64/25/run64.c:171`）只重定向固定列表（`/mnt/sdcard`、`/sdcard`、`/storage/emulated/0` 等），UI 构造的 `pm install -r /storage/sdcard/aemu-install.apk` 因此报 `Error: failed to write; ... (No such file or directory)`。新增 `Sdcard.GUEST_PATH = "/mnt/sdcard"`，`VmActivity` 的 APK 安装与截图/录屏媒体扫描广播改用它。APK 本身无问题（Alook 9.0：minSdk 23、target 31、仅 arm64-v8a、v1+v2 签名）：经 `/mnt/sdcard` 安装返回 `Success`，`pm path` 为 `/data/app/alook.browser-1/base.apk`。详见 `debug-alook-install-aosp7.md`。

- **2026-12-02**：A10 启动完成但桌面黑屏的根因已定位。`dumpsys window windows` 只有 4 个非 SystemUI 窗口且全部无 surface，KeyguardServiceDelegate `showing=true`；截图确认可见的状态栏/导航栏是宿主 VmActivity 的。guest 的 SystemUI 每 2.4 秒崩溃一次（`crashed too many times: killing`），dropbox 栈为 `IllegalArgumentException: sensor cannot be null`（`AsyncSensorManager.requestTriggerSensor`）；`dumpsys sensorservice` 报告 `No Sensors on the device`。引擎 `sensors-hal-1-0` 已注册（hwbinderd 可见），`/dev/aemu_sensors` 与 AEmulator `sensors.default.so`（仅加速度计）存在，固件 `vendor.sensors-hal-2-0` 被 `halWanted` 跳过。禁用 `DozeService` 后崩溃依旧，说明请求者不是 DozeService。修复（已实施并验证）：MultiHal 列表为空的根因有两处——镜像缺少 `/vendor/etc/sensors/hals.conf`，且 64 位 `sensors.default.so` 的导出名必须是 `HMI`（`HAL_MODULE_INFO_SYM_AS_STR`，impl 二进制内含该字符串），不是 `H`。同时 `native/sensorshal/sensors_hal.c` 增加 5 个一次性 trigger sensor（significant_motion=17、pick_up=25、wrist_tilt=26、stationary=29、motion=30；`minDelay=-1`、`maxDelay=0`、flags=`SENSOR_FLAG_WAKE_UP|SENSOR_FLAG_ONE_SHOT_MODE(2<<1)`），`activate` 置 `trigger_mask`、`poll` 消费后清除并回一条事件。`n64-29` 新增 `vendor#etc#sensors#hals.conf`（内容 `/vendor/lib64/hw/sensors.default.so`）并替换 `vendor|system#lib64#hw#sensors.default.so`。验证（23:41 启动）：`dumpsys sensorservice` 为 `Total 6 h/w sensors`，`android.sensor.significant_motion(17)` 等均为 one-shot；SystemUI 实际收到 `AEmulator Pick-up Gesture` 事件；guest 日志 `sensor cannot be null` 与 `crashed too many times` 计数为 0；`StatusBar`/NexusLauncher `isOnScreen=true`，按 HOME 后截图可见日期、Dock 与搜索栏，黑屏消失。

- **2026-12-03**：修正 AOSP7 Alook/XWalk 崩溃的根因——此前记录的"EGL/fork 问题、候选修复为桥接 EGL（`libEGL_aemu.so`）"结论错误。真机探针（3 个 arm64 二进制经 `app.aemu.SHELL` 在 guest root 下运行）证明 EGL 在 fork 后完全正常：单线程框架 EGL、加载桥并创建 GLES2 上下文 + `glClear` 后 fork、以及另一线程持续 `glClear`/`glFlush` 时 fork，子进程继承的 `EGLDisplay` 均能校验通过、`eglCreateContext`/`eglMakeCurrent` 返回 `0x3000`（EGL_SUCCESS）。`run/zygote.log` 的真实致命栈是 Chromium `[FATAL:platform_shared_memory_region_android.cc(54)] Check failed: CheckPlatformHandlePermissionsCorrespondToMode`，前一行 `Ashmem region has a wrong protection mask: it is not read-only but it should be`，全部帧在 `libxwalkcore.so`。根因在 N64 的 ashmem 模拟：`native/guest64/*/run64.c` 的 `ashmem_ioctl` 对 `ASHMEM_SET_PROT_MASK`（case 5）是 no-op，对 `ASHMEM_GET_PROT_MASK`（case 6）硬编码返回 `7`（PROT_READ|WRITE|EXEC）且不写用户指针；而 Chromium 的 `SharedMemoryRegionGetProtectionFlags` 直接取该 ioctl 返回值，`is_read_only = (prot & PROT_WRITE) == 0`，于是只读区域仍被判可写 → `LOG(FATAL)`。有 7 个变体（21/22/24/25/26/27/28）是这个有 bug 的实现；23 及 29–37 已用 memfd seal（`F_ADD_SEALS`/`F_GET_SEALS` + `F_SEAL_FUTURE_WRITE`，创建 memfd 时带 `MFD_ALLOW_SEALING`）正确实现。修复：把 21/22/24/25/26/27/28 的 `ashmem_ioctl` 与 `openat("/dev/ashmem")` 的 memfd 创建改为与 23+ 一致的 seal 方案——seal 是 memfd inode 上的内核态，能在浏览器→渲染器跨进程传 fd 后仍然可见（进程内表无法跨进程）。guest 探针验证：`SET_PROT_MASK(PROT_READ)` 后 `GET_PROT_MASK` 返回 `5`（无 `PROT_WRITE`），新鲜区域返回 `7`。设备验证（镜像 `tbjquz`/API 25）：重装 APK 后 Alook 9.0 启动，XWalk 正常完成 `JNI_OnLoad`/`CreateUserPrefServiceIfNecessary`/`PopulateWebPreferences`，`zygote.log` 无新增 `platform_shared_memory_region` 或 `fatal signal 6`，截图确认首页搜索栏、6 个彩色快捷图标、底部导航栏全部绘制（此前 RenderThread 启动即 abort）。顺带：`native/glbridge/guest.c` 中为（已证伪的）EGL 假设加的诊断 `LOG`（`fork_check+`/`fork_install`/`fork to pid`）已移除，fork 检测与 `pthread_atfork` 重置机制保留作纵深防御；15 个 egl tag 的 `libGLES_aemu.so` 与全部 16 个内核版本的 `libaemu64_*.so` 已重建、`assembleStandardDebug` 通过。遗留（与本崩溃无关）：`org.chromium.webview_shell` 的 ashmem FATAL 也已消除，但页面内容仍白屏，属系统 WebView（Chromium 55）的独立渲染问题，待另查。

- **2026-12-04**：aosp9（镜像 `q9c9rx`，API 28）Alook 9.0 仍闪退的补充根因（与 12-03 的 seal 修复不冲突）。Alook 的 `libxwalkcore.so` 中 `ashmem_device_is_supported()`（反汇编 `0x221a178`）按 SDK 分流：SDK<28 直接返回"支持"，`ashmem_get_prot_region()` 走 `ioctl(ASHMEM_GET_PROT_MASK=0x7706)`（runner 用 `F_GET_SEALS` 模拟，返回 5，检查通过）；SDK≥28 则 `stat("/dev/ashmem")` + `fstat(fd)`，要求 `S_IFCHR` 且两者 `st_dev` 相同且非零，否则回退到 `mmap(PROT_READ|PROT_WRITE, MAP_PRIVATE, fd)` 探测——memfd 上该探测必成功 ⇒ 判定"可写" ⇒ `platform_shared_memory_region_android.cc(190)/(54)` CHECK abort。runner 原先虽把两处 stat 伪造成字符设备但 `st_dev=0`；变体 29–37 早已带正确修复（`st->st_dev = 6`，注释 "Chromium compares st_dev"），**28 是唯一漏掉的 SDK≥28 变体**（恰好是分界线），24–27 因 SDK<28 不受影响。修复：`native/guest64/28/run64.c` 的两处 stat/fstat 伪造各加 `st_dev = 6`，仅重建 `libaemu64_28.so`。设备验证：修复后 guest 恢复发出 `0x7706` ioctl，`zygote.log` 无 FATAL/fatal signal，截图显示 Alook 内百度首页完整渲染。排查用的 ioctl/fcntl/mmap 临时探针已在最终构建前移除。详见 `debug-alook-install-aosp7.md` 的 "Follow-up (2026-12-04)" 段。

- **2026-12-04**：补齐 7.0-only 清理的遗留——删除 `jniLibs/arm64-v8a/` 中仍随包分发的 `libaemu64_21/22/23.so` 与 `libbinderd64_21/22/23.so`（共 6 个文件）。依据：`Kernel64` 枚举只有 tag 24–37（无 32），`runner`/`binderd` 文件名由 `Kernel64.tag` 生成，`FirmwareSupport` 拒绝 API<24，故这 6 个库不可能被引用；`assets/engines/n64-21..23` 在此前的清理中已删。验证：`assembleStandardDebug` 与 `testStandardDebugUnitTest` 通过，APK 内 ashmem/binderd 库共 26 个（13 runner + 13 binderd），无 21/22/23 残留。

- **2026-12-04**：修复 aosp9（镜像 `q9c9rx`，API 28）视频播放黑屏——GL 桥 YUV 帧从未上传。根因：`native/glbridge/guest.c` 的 `e_glEGLImageTargetTexture2DOES` 对 YUV 格式（`bpp=0`）直接 return，解码器经 `ANativeWindow`/BufferQueue 送到 SF 的软件 YUV buffer 从未进入 GL 桥。修复四处：① YUV 分支不再走 RGBA 路径，改为 `send_yuv_frame` 零转换紧凑平面直传（YV12 按 `yuv_note.pad`=Y stride 取 stride、NV21 取 `w`，payload 含 w/h/stride/格式 magic，1 MB vs 原 RGBA 2.76 MB），色彩转换（BT.601 limited range + 4:2:0 色度二次采样 `(x>>1)*cstep`）移到 `host.c` 的 `buf_fill` 新增 YUV 分支；② YUV 分支提前 return 不置 `note->pad[1]`，避免 gpu_fetch 把 RGBA 读回 YUV 平面；③ `native/grallocwrap/gralloc_wrap.c` 的 `w_lock_ycbcr` 写打开时递增写计数 `mm->pad[0]++`（视频解码器写帧入口），配合 `OP_IMAGE_BIND` 的 `wanted = b->gen != gen` 门控，只在写计数变化时上传，消除每帧全量重传拖垮解码器；④ YUV 帧同步走 `OP_IMAGE_BIND` + 异步 `OP_IMAGE_DATA`，不阻塞解码线程。重建 32/64 位 gralloc.default.so 与全部 `libGLES_aemu.so`。验证：`screencap`（需先解锁：`input keyevent 224` + `input swipe`）显示正常视频画面、色彩正确；Alook 播放 `test.mp4` 有声有画、浮窗播放器出现。
- **2026-12-04（限制，已被 2026-12-05 codec 硬解桥取代）**：~~aosp9 视频帧率受软解算力限制~~。诊断注意仍有效：截图前必须完整解锁（`svc power stayon` 无效），否则拿到的是锁屏画面，会出现"三帧相同"的假象。
- **2026-12-05**：codec 硬解桥（guest shim → 宿主 `CodecHost.kt`）在真机（镜像 q9c9rx，API 28 32 位 guest）打通并修复四个致命缺陷，系统播放器 81 秒 720×960@36.8fps 视频从"画面卡顿/停滞"变为全片播放完成（EOS 正常、`:vm` 存活）。① **宿主 `codec-drain` 线程 `BufferUnderflowException`**（`copyChromaSemi`：部分硬解码器 U 平面 backing buffer 比 `rowStride*ch` 短 2 字节）曾杀死整个 `:vm` 进程——此前所有"流停滞/互等死锁"的表象实为该崩溃；修复为逐行容量检查+越界行填黑，`drain` 帧拷贝整体 try/catch 丢帧不杀进程。② **shim `onQueueFilled` 双重投递**：内联构造 QUEUE 包后 `sendQueue()` 又发一次，每个 NAL 送两次导致解码流错乱（宿主日志特征：成对的 `total=X/X`）；删除内联副本。③ **宿主 `pendingInput` 溢出丢 NAL**：上限 64 且 `pollFirst` 丢最旧，`dequeueOutputBuffer(10ms)` 每轮只泵 1 个 NAL 消化不过来，H.264 参考链破碎（2370 NAL 丢 1728）；修复为每轮泵空 pendingInput（MediaCodec input pool 做天然反压）+ 超时降到 2ms + 上限 1024。④ **`releaseOutputBuffer` 在播放器释放 codec 后抛 `IllegalStateException`**（Alook 悬浮播放器关闭时），同样杀 `:vm`——表现为 Alook"闪退"；已加 try/catch。经验：**排查"停滞"先查 `logcat -b crash` 里 `:vm` 是否死亡**；`dequeueOutputBuffer` 的轮询节奏是输入消化速率的上限来源；NV12 快路径必须逐行校验容量而非整块 bail（该解码器恰好差 2 字节）。剩余小项已由下条的反压限流彻底解决。
- **2026-12-05**：消除 codec 桥输入 backlog 丢 NAL（限流反压）。宿主 `Decoder.queue()` 的返回值从恒 0 改为 `pendingInput.size`（OP_QUEUE 回复 body 首字段，shim 读 `Reply.u32(0)`——注意 `Reply.u32(off)` 偏移相对 body 不含 8 字节头）；shim `sendQueue` 加 `uint32_t *backlog` 出参，pump 循环在 `backlog > 32` 时 `usleep(5000)` 限流（ACodec 拿不回输入 buffer → extractor 自然减速，NAL 零丢弃）。复测（系统播放器，82 秒全片）：q=2418、fed=2418（100%）、out frame=2416、overflow=0、copyfail=0、EOS 正常。
- **2026-12-04**：禁用 guest 锁屏（等效 `config_disableLockscreenByDefault=true`）。两个写入点：① `TreeFixer.noScreenSleep()`/`xmlSettings()` 写 secure `lockscreen.disabled=1`（覆盖 settings.db 与 XML fallback 两条路径）；② 新增 `disableLockscreen()` 直接更新 guest 的 `data/system/locksettings.db`。关键坑：**P 的 `LockPatternUtils.getBoolean()` 走 ILockSettings，值在 LockSettingsService 自己的 locksettings.db 里**——首次启动时 Secure 值会被迁移进去（`migrated_lockscreen_disabled=true`），之后 Settings.Secure/XML 里的值全部失效；已导入镜像必须在 locksettings.db 里直接改 `lockscreen.disabled`（name+user=0 行）。次要坑：`noScreenSleep()` 在 settings.db 不存在时提前 return（P 走 XML），后续代码不会执行——新增逻辑要放在早退之前。另配套把 `system/etc/init/gatekeeperd.rc` 与 `system/bin/gatekeeperd` set aside（`parkGatekeeper()`）：gatekeeperd 在运行时 `LockPatternUtils.hasSecureLockScreen()` 为 true，`isLockScreenDisabled()` 对 user 0 整体短路（"Secure lock screens cannot be disabled"），无论设置还是资源都无效；guest 内从不设置锁屏凭据，gatekeeper 无合法用途。排查方法：离线反汇编 framework.jar 的 classes3.dex（自写最小 dex 解析器，注意 class_def_item 是 8 字段 32 字节、class_data 有 4 个 ULEB 计数、各列表首元素差分为绝对索引、type_list 条目紧跟 size）。验证（q9c9rx/AOSP9）：启动后 `dumpsys window policy` 显示 KeyguardServiceDelegate `showing=false`，焦点窗口为 Launcher；`assembleStandardDebug` 通过（注意 `JAVA_HOME` 必须指向 JDK 21，GraalVM 17 会使 `JdkImageTransform` 失败）。

## 7. 待办

- 在可用的 GMS 镜像上验证依赖提示（按库名）与 Google 组交互。
- 找同时含 32 位应用/跨分区同名应用的镜像，验证 `apps32` 去重与缓存匹配。
- 为 `AppTrim`、`FirmwareExport` 的路径与过滤逻辑补单元测试。
- 把仓库默认分支从 `no32` 改回 `main`（PAT 无 admin 权限，须 Web UI 操作）；仅当需要 dispatch qemu-arm 工作流时才临时切到 `no32`，用完即还原。
- Phase 1B 设备验收（2026-11-30 已全量通过）：32 位服务↔64 位客户端、32 位客户端↔64 位 HAL、ashmem（open + ioctl SET_NAME/SET_SIZE/SET_PROT_MASK）、vndbinder（open → binder_open → g_vndbsock）全部真机验证。
- ~~排查 `guestShell` 经 `/system/bin/sh` 执行 guest 二进制时报 `can't execute: Read-only file system`~~ 已修复：`faccessat` 不再把 `X_OK` 当写检查，并补 `/storage/sdcard` 映射（2026-12-01）。

## 8. 与代理记忆的关系

本文件是仓库内可见的通用记忆；代理跨会话使用的 `project_memory.md` 位于用户目录的 `.trae-cn/memory/projects/<项目标识>/` 下，由代理自动维护，不写入仓库。
两处出现新结论时应同步更新。
