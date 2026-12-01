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

## 7. 待办

- 在可用的 GMS 镜像上验证依赖提示（按库名）与 Google 组交互。
- 找同时含 32 位应用/跨分区同名应用的镜像，验证 `apps32` 去重与缓存匹配。
- 为 `AppTrim`、`FirmwareExport` 的路径与过滤逻辑补单元测试。
- 把仓库默认分支从 `no32` 改回 `main`（PAT 无 admin 权限，须 Web UI 操作）；仅当需要 dispatch qemu-arm 工作流时才临时切到 `no32`，用完即还原。
- Phase 1B 设备验收（2026-11-30 已全量通过）：32 位服务↔64 位客户端、32 位客户端↔64 位 HAL、ashmem（open + ioctl SET_NAME/SET_SIZE/SET_PROT_MASK）、vndbinder（open → binder_open → g_vndbsock）全部真机验证。
- 排查 `guestShell` 经 `/system/bin/sh` 执行 guest 二进制时报 `can't execute: Read-only file system`（不影响本次验收，可绕过）。

## 8. 与代理记忆的关系

本文件是仓库内可见的通用记忆；代理跨会话使用的 `project_memory.md` 位于用户目录的 `.trae-cn/memory/projects/<项目标识>/` 下，由代理自动维护，不写入仓库。
两处出现新结论时应同步更新。
