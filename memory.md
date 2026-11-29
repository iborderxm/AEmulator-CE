# memory.md

本项目通用的长期记忆：关键决策、已知问题、环境与变更状态。面向代理的操作规范见 [AGENTS.md](AGENTS.md)，用户文档见 [README.md](README.md)。

维护方式：只追加结论，不记录过程；新内容按日期写入“变更记录”，长期有效的规则上移到对应章节；与代码冲突时以代码为准并更新本文件。

## 1. 项目定位

AEmulator CE：在 Android 手机上运行其他 Android 固件。GPL-3.0，基于 uxazu/AEmulator。

- 宿主 UI 在 `app.aemu` 主进程；客户机运行在 `app.aemu:vm` 进程。
- 单模块 Kotlin + Compose（Material3）；`compileSdk 36` / `minSdk 26` / `targetSdk 28`（有意固定，guest 二进制需从应用数据目录执行）。
- 仅 `arm64-v8a`，引擎 N64；不支持 32 位固件、32 位应用与 32 位 recovery。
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

## 4. 已知问题与限制

- 历史事故：曾把 `ext.shared` / `ext.services` 当作 Google 组件移除，导致镜像开机时报 `Missing required shared library:android.ext.services`；原始固件已丢失时无法恢复。现已在 `AppTrim` 中保护。
- 设备实测覆盖：导出→回导（分区、相对链接、`dhd.owners` 排除）、裁剪持锁时拒绝启动、旋转后对话框恢复、删除清理内存卡与无主目录、旋转不重复导入。
- 尚未设备实测：Google 组依赖提示（缺可用的 GMS 测试镜像 UI 路径）、`apps32` 去重、跨分区 dalvik-cache 匹配、删除与“启动瞬间”的竞争路径（仅代码级验证）。
- 导出的绝对符号链接改写（GMS `app_chimera` 场景）未在设备上命中真实案例。
- `pruneSdcards` 仅随删除触发；缺少 README 标记的目录不会被自动清理。
- 引擎 arm64-only，32 位固件/应用无运行路径，这是产品约束而非缺陷。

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

## 7. 待办

- 在可用的 GMS 镜像上验证依赖提示（按库名）与 Google 组交互。
- 找同时含 32 位应用/跨分区同名应用的镜像，验证 `apps32` 去重与缓存匹配。
- 为 `AppTrim`、`FirmwareExport` 的路径与过滤逻辑补单元测试。
- 提交 `AGENTS.md` 与本文件。

## 8. 与代理记忆的关系

本文件是仓库内可见的通用记忆；代理跨会话使用的 `project_memory.md` 位于用户目录的 `.trae-cn/memory/projects/<项目标识>/` 下，由代理自动维护，不写入仓库。
两处出现新结论时应同步更新。
