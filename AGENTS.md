# AGENTS.md

面向在本仓库工作的自动化代理与开发者的操作指南。面向用户的说明见 [README.md](README.md)，裁剪功能的计划与背景见 [CROPPLAN.md](CROPPLAN.md)。

## 项目简介

AEmulator CE：在 Android 手机上运行其他 Android 固件。GPL-3.0，基于 uxazu/AEmulator 修改。

- UI 在宿主应用主进程（`app.aemu`），客户机（guest）运行在独立进程 `app.aemu:vm`。
- 单模块 Android 应用，Kotlin + Jetpack Compose（Material3），无第三方依赖注入框架。
- 每个固件是一个独立“镜像”：内部沙盒 `/data/user/0/app.aemu/files/images/<id>/`，外加共享存储上的内存卡目录。

## 技术栈与构建

- `compileSdk 36` / `minSdk 26` / `targetSdk 28`（targetSdk 28 是有意为之：guest 二进制需从应用数据目录执行，规避 W^X 限制）。
- 仅支持 Android 7.0–17（API 24–37）的 `arm64-v8a` 固件，引擎为 N64；构建时 `packEngines` 会把 `app/src/main/assets/engines` 去重打包为 `assets/blobs/<sha1>` 与 `engines.idx`。
- Gradle 8.14.2，JDK 21，Android SDK 36。
- 变体：`standard`（`app.aemu`）、`clone`（`app.aemu.clone`）、`v0003`（`app.aemu.v0003`）。

前置：JDK 21、Android SDK 36。SDK 位置用 `ANDROID_HOME` 指向，或在根目录 `local.properties` 写 `sdk.dir=<SDK 路径>`；Gradle 通过 `JAVA_HOME` 找到 JDK。以下命令不含机器相关路径。

```bash
./gradlew assembleStandardDebug          # Unix
gradlew.bat assembleStandardDebug        # Windows
adb install -r app/build/outputs/apk/standard/debug/app-standard-debug.apk
```

单元测试：

```bash
./gradlew testStandardDebugUnitTest
```

## 目录职责

| 路径 | 职责 |
|---|---|
| `app/src/main/java/app/aemu/ui/` | Compose 界面；`MainActivity`（列表、对话框）、`LibraryModel`（唯一 ViewModel，负责导入/启动/裁剪/导出/删除）、`VmActivity`（客户机屏幕） |
| `app/src/main/java/app/aemu/core/` | 运行时核心：`GuestVm`（启动与 guest 生命周期）、`TreeFixer`（导入后清理与每次启动前的修补）、`ImageStore`（镜像存储、克隆、删除、`ImageOperationLock`）、`Sdcard`（共享内存卡）、`FirmwareExport` 等 |
| `app/src/main/java/app/aemu/core/trim/` | 固件裁剪：`AppTrim`（应用扫描/保护名单）、`SystemTrim`（系统冗余）、`Trimmer`（执行层） |
| `app/src/main/java/app/aemu/importer/` | 固件解包与识别：`Importer`、`Analyzer`、各容器/文件系统读取器 |
| `app/src/main/java/app/aemu/update/` | 应用自更新 |
| `app/src/main/res/values*` | 文案；`values` 为英文，`values-zh-rCN` 为中文 |

## 不可违反的约束

1. **只支持 Android 7.0–17（API 24–37）的 arm64-v8a 固件**。版本边界统一由 `FirmwareSupport` 判断；导入和包括 recovery 在内的启动入口都必须校验，启动时先拒绝越界镜像，再解析 kernel 或修改镜像树。导入时拒绝其他 ABI；32 位应用在导入时按目录整体移除，纯 Java 应用保留。
2. **修改镜像树前必须确保客户机已停止**。裁剪、导出、删除都要先确认或持有 `ImageOperationLock`（跨进程文件锁，`ImageStore.kt`）。VM 启动、裁剪、导出、删除共用这把锁。
3. **路径不得逃逸镜像根目录**。任何按归档路径落盘的代码都要做 canonical path 校验；遍历/删除时不得跟随符号链接跑到镜像外。
4. **不要移除 `com.google.android.ext.shared` / `com.google.android.ext.services`**。它们提供共享库，移除后下次开机 `PackageManagerService` 会报 `Missing required shared library`，镜像无法启动。它们在 `AppTrim` 中属于关键包，不显示、不可删除，也不在 Google 组件组内。
5. **裁剪/删除要恢复写权限**。`TreeFixer.protectOat` 会把 `system/framework/oat|arm|arm64` 与系统应用的 `oat` 设为只读；删除前必须递归 `u+w`（`ImageStore.wipe` 已处理）。
6. **Debug 构建不得对外分发**。Debug 包含无鉴权的导出广播入口，可被同设备应用用于执行 guest Shell 命令；网络 ADB 服务同样缺少认证。
7. **不要重新生成已删除的 32 位引擎资产**，构建脚本不要使用会重建全部资产的参数。

## 固件生命周期契约

### 导入

- `Importer` 支持 payload.bin、`.new.dat` + `.transfer.list`（可分片）、super.img、UPDATE.APP、KDZ/DZ、PAC、SIN、ZIP/7z/RAR/TAR 及嵌套归档。
- 导入后执行一次 `TreeFixer.sanitize()`；每次启动执行 `TreeFixer.fixup()`。
- 从 tar 归档导入时：`system` 条目标志完整 rootfs，此后接受其余顶层条目（`product`、`system_ext`、`apex`、`acct` 等）；仍保留越界校验。

### 导出

- 产物：`/sdcard/AEmulatorCE/exports/<镜像名>-<时间戳>.tar.gz`。
- 先写 `system`，保证导入端识别完整 rootfs；保留权限位、mtime、符号链接；指向镜像内部的绝对链接改写为相对链接；跳过设备节点、FIFO、socket。
- 排除 `dhd.owners` 与 `dhd.owners.seeded`：所有权表以 dev+inode 为键，回导后必须重新生成。
- 导出前检查剩余空间 ≥ 树大小 × 0.6；失败或取消时删除半成品。

### 裁剪

- 分“系统冗余”和“内置应用”两类；关键包不显示在列表中。
- Google 组件组仅含 `com.android.vending`、`com.google.android.gms`、`com.google.android.gsf`、`com.google.android.partnersetup`。
- 依赖提示按 `<uses-library>` 的真实库名匹配提供方 `<library android:name>`，不要把库名当包名。
- 纯 32 位应用由 `apps32` 组统一处理；选中该组时应用单项不得重复统计或生成重复目标。
- dalvik-cache 按完整应用路径匹配，兼容 `system/product` 与 `product` 等分区别名。
- 裁剪任务用令牌（`TrimRun`）管理生命周期，防止旧任务写回状态；失败项写入 `trim.log`。

### 删除

- 在持有 `ImageOperationLock` 的前提下删除内部镜像目录，并连带删除内存卡目录（`run/sdcard.path` 记录的路径、`AEmulatorCE/<名称> (<id>)`、`sdcard-<id>` 回退目录）。
- 清理无主内存卡目录时只处理带 `README-AEmulator.txt` 标记的目录，避免误删用户自建目录。
- 镜像忙导致删除被拒绝时，通过 `LibraryModel.notice` 一次性提示。

## 镜像存储布局

```
/data/user/0/app.aemu/files/images/<id>/     内部沙盒（root/、run/、image.json）
/sdcard/AEmulatorCE/<固件名> (<id>)/          共享内存卡（guest 的 /sdcard）
/sdcard/AEmulatorCE/exports|logs|trim/       导出包、日志、裁剪清单（按需生成）
```

## 设备验证（adb）

```powershell
# 导入（路径含空格时必须外层双引号 + 内层单引号，否则会在空格处截断）
adb shell "am start -n app.aemu/.ui.MainActivity --es import '/sdcard/AEmulatorCE/xxx.tar.gz'"

# 启动（ACTION_BOOT，id 为镜像目录名）
adb shell "am start -n app.aemu/.ui.MainActivity -a app.aemu.BOOT --es id <id>"

# 查看镜像与运行日志
adb shell "run-as app.aemu ls files/images/"
adb shell "run-as app.aemu cat files/images/<id>/run/aemu.log"
adb shell "run-as app.aemu cat files/images/<id>/run/alive"

# UI 自动化
adb shell "uiautomator dump /sdcard/ui.xml"
adb shell "cat /sdcard/ui.xml"
```

注意事项：

- `run-as app.aemu sh -c` 的工作目录不是应用数据目录，路径要用相对 `files/` 的形式或绝对路径。
- `Settings` 中转屏：`settings put system accelerometer_rotation 0; settings put system user_rotation 1`。
- `app.aemu` 的主进程与 `:vm` 是两个进程；跨进程互斥依赖文件锁，不要用标记文件替代。
- 删除镜像目录前若残留只读 oat 文件，先 `chmod -R u+w`。

## 编码约定

- 新增用户可见文案必须同时提供 `values/strings.xml`（英文）与 `values-zh-rCN/strings.xml`（中文）。
- 核心代码注释沿用英文；仓库中既有的俄语注释保留，不必翻译。
- 对话框与长任务由 `LibraryModel` 的 StateFlow 驱动，避免 Activity 重建后丢失进度或取消入口。
- `MainActivity.onCreate` 只在 `savedInstanceState == null` 时处理启动 Intent，防止旋转后重复导入。
- 修改镜像树的实现应复用 `Trimmer`、`ImageStore.wipe`、`ImageOperationLock`，不要在 UI 层直接操作文件。
- 提交前至少运行一次 `assembleStandardDebug`；不要提交 `keystore.properties` 或签名产物。
- AOSP源码可以通过镜像站获取: https://mirrors.tuna.tsinghua.edu.cn/git/AOSP/

## 项目记忆

- 仓库内通用记忆：[memory.md](memory.md)，记录关键决策、已知问题、环境、变更记录与待办。
- 代理跨会话记忆：由 Trae 的记忆机制维护（用户目录下 `.trae-cn/memory/projects/<项目标识>/project_memory.md`），不在仓库内，路径由代理自动解析。

新增约束或踩坑结论时两处同步；本文件只保留稳定的操作指南。
