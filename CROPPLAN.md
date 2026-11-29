# 固件裁剪（Crop）功能设计方案

> 目标：为**已导入**的镜像提供原地裁剪能力，回收在 64 位-only 引擎里永远用不到的数据，并允许移除固件预装应用。
> 适用范围：`app.aemu` 中已导入的 guest 树（`files/images/<id>/root`），不涉及重新导入。

---

## 1. 背景

本项目的引擎已收敛为 N64（arm64 原生）：

- `GuestImage.effective()` 恒返回 `Engine.N64`（`core/GuestImage.kt`）。
- 导入时拒绝非 `arm64-v8a` 固件（`importer/Analyzer.kt`）。
- guest 属性里 `ro.product.cpu.abilist` 只含 `arm64-v8a`、`abilist32` 为空（`core/GuestVm.kt`）。
- 引擎不提供 32 位 qemu / 32 位 zygote。

因此固件里的 32 位库、32 位 ART 产物、只带 32 位原生库的应用都属于"永远用不到"的数据。导入路径已经会自动移除纯 32 位系统应用（`core/TreeFixer.kt` 的 `remove32BitApps()`，由 `sanitize()` 调用），但：

- `sanitize()` 只在导入时执行一次（`importer/Importer.kt`），**已导入镜像吃不到**；
- 用户也无法自行卸载固件预装应用。

---

## 2. 两类裁剪

| | 类型 1：系统冗余裁剪 | 类型 2：内置应用裁剪 |
|---|---|---|
| 对象 | 库/编译产物/缓存等"数据" | 固件预装的应用包 |
| 选择方式 | 按风险级别勾选类别 | 逐个应用多选（可搜索） |
| 粒度 | 目录/文件集合 | 应用目录（含 split、oat） |
| 默认 | 只勾 SAFE | 不勾（纯 32 位、蓝牙相关应用预勾选） |
| 主要收益 | `system/lib`、`vendor/lib`、`oat/arm`、`dalvik-cache/arm` | `system/app`、`priv-app`、产品分区应用（kptmnx 上 `system/app` 共 823M） |

两类共用同一套执行层（路径校验、只读位恢复、统计、日志、`image.json` 更新）。

---

## 3. 现状与约束

| 事实 | 位置 | 影响 |
|---|---|---|
| `sanitize()` 只在导入时调用 | `importer/Importer.kt`（`TreeFixer(...).sanitize()`） | 需要独立裁剪入口，不能重跑整个 `sanitize()` |
| `sanitize()` 还会 park 厂商 HAL 模块 | `core/TreeFixer.kt` | 重跑可能挪走引擎后来安装的文件，必须把规则抽出来单独用 |
| `protectOat()` 将 `framework/{oat,arm,arm64}`、`app/*/oat` 设为只读 | `core/TreeFixer.kt` | 删除前需递归恢复写权限（`ImageStore.wipe` 已有先例） |
| 引擎会往 `system/lib64`、`system/lib/egl` 写自己的文件 | `core/TreeFixer.kt` | `system/lib` 不能整目录删，需排除白名单 |
| 镜像运行时文件被 guest 进程占用 | `core/GuestVm.kt` | 裁剪必须在 VM 停止时进行 |
| `image.json` 的 `sizeBytes` 由导入时写入 | `core/ImageStore.kt` | 裁剪后需重算并保存 |
| `LibraryModel` 已有 clone / delete / resetData 等镜像操作 | `ui/LibraryModel.kt` | 裁剪入口沿用同样的模式 |

AOSP11（kptmnx）实测占用：

| 路径 | 大小 |
|---|---|
| `system/lib` | 73M |
| `system/lib64` | 220M（在用，不裁） |
| `system/framework/arm` | 13M |
| `system/framework/arm64` | 13M（在用，不裁） |
| `vendor/lib` | 65M |
| `system/app` | 823M |

---

## 4. 类型 1：系统冗余裁剪

按风险分组，每项显示"预计释放"。

| 级别 | 类别 | 典型收益 | 判据 / 说明 |
|---|---|---|---|
| SAFE | 纯 32 位系统应用 | 视固件 | 无 `lib/arm64-v8a/`、有 32 位原生库（已有实现） |
| SAFE | `system/framework/arm` | ~13M | 仅当 `framework/arm64` 存在 |
| SAFE | `data/dalvik-cache/arm` | 视启动次数 | `abilist32=""` 下不会读取 |
| SAFE | 已删应用的 dalvik-cache 条目 | 少量 | 与类型 2 联动 |
| CAUTION | 各应用 `oat/arm` | 厂商固件 100~500M | 仅当同目录存在 `oat/arm64`；否则放 CAUTION 并提示首启变慢 |
| CAUTION | `system/lib`（排除 `egl` 与引擎文件） | ~73M | 需同批删除 `system/bin/*32` 类 32 位可执行文件 |
| CAUTION | `vendor/lib` | ~65M | 32 位 vendor 服务本就无法运行 |
| EXPERIMENTAL | 32 位 vendor HAL 服务二进制 | 小 | init 会 exec 失败（当前也失败），可能触发 VINTF 等待 |
| 不做 | 重打包 APK 去掉 `lib/armeabi-v7a` | 大 | 破坏签名/digest，收益与风险不划算 |
| 不做 | 删除 `/data/data` 中的孤儿数据 | 小 | 属用户数据，仅在类型 2 中可选 |

执行规则：

- 每项对应一组目标路径，删除前逐个校验并统计大小；
- `system/lib`/`vendor/lib` 的整目录删除必须跳过：`system/lib/egl`、引擎资产（SwiftShader、guestshim、stub jar 等）、以及所有非 32 位的 ELF（删除前按 ELF class 校验，只删 `ELFCLASS32`）；
- `oat/arm` 删除后 ART 需要重新编译或 JIT，首启会变慢，需在 UI 提示。

---

## 5. 类型 2：内置应用裁剪

### 5.1 枚举模型

```kotlin
data class FirmwareApp(
    val pkg: String?,          // AndroidManifest 的 package；解析失败为 null
    val label: String?,        // 字面量 label，或回退到目录名
    val dir: File,             // /system/app/Foo（或单个 Foo.apk）
    val apks: List<File>,      // base + split APK
    val bytes: Long,           // 应用目录（含 oat）大小
    val cacheBytes: Long,      // 对应 data/dalvik-cache 条目大小
    val only32: Boolean,       // 纯 32 位原生库
    val privileged: Boolean,   // 来自 priv-app
    val critical: Boolean,     // 命中保护名单
    val reason: String?,       // 例如 "纯 32 位，无法运行" / "系统关键组件"
)
```

扫描范围（与类型 1 一致）：

```
system/app, system/priv-app
system/product/app, system/product/priv-app
system/system_ext/app, system/system_ext/priv-app
product/app, product/priv-app
system_ext/app, system_ext/priv-app
vendor/app, vendor/priv-app
odm/app, odm/priv-app
```

用户安装的应用不在列表中（不在系统分区，也无法通过删文件卸载）。

### 5.2 Manifest 解析

新增 `ApkManifest`：

- 用 `java.util.zip.ZipFile` 读取 `AndroidManifest.xml`（支持 STORED / DEFLATED）；
- 解析 AXML：`RES_XML_TYPE` → 字符串池 → `START_ELEMENT`；
- 提取：
  - `<manifest package="...">` → 包名；
  - `<application android:label="...">`：字面量字符串直接使用，资源引用则回退目录名；
  - `android:sharedUserId`、`<uses-library>`（用于依赖提示，可后置）。

Phase 1 不做图标、不解析 `resources.arsc`；Phase 2 再解析默认语言字符串以显示真实应用名。

### 5.3 保护名单

关键包默认不可删除（UI 置灰）。至少包括：

```
android
com.android.systemui
com.android.settings
com.android.launcher*        （前缀）
com.android.phone / com.android.telephony*
com.android.providers.*       （前缀）
com.android.packageinstaller
com.android.permissioncontroller
com.android.webview / com.google.android.webview
com.android.shell
com.android.documentsui
com.android.inputmethod.*     （删了没有输入法）
com.google.android.gms        （默认保护；仅"Google 组件组"可整体移除）
```

其余应用允许删除；标"系统关键"的项若允许强制删除，需要二次确认。

**蓝牙不在保护名单**：虚拟机没有蓝牙硬件，引擎也不提供蓝牙 HAL，Bluetooth 应用启动即报错，删除没有功能损失。识别规则（任一命中即视为蓝牙应用，默认预勾选）：

- 包名前缀 `com.android.bluetooth`（含 `com.android.bluetoothmidiservice`）；
- 包名包含 `.bluetooth`（覆盖 `com.mediatek.bluetooth`、`com.samsung.android.bluetooth`、`com.qualcomm.qti.bluetooth` 等厂商套件）；
- 目录名含 `Bluetooth` 且未命中上述规则的，仅在列表中标记提示，不自动勾选。

**Google Play 可选移除**：Play 商店不是系统必需组件，可选移除，默认不勾：

- `com.android.vending`（Play 商店）——删除后无法从商店安装/更新应用，引擎自带的 APK 安装入口不受影响，不影响开机；
- `com.google.android.gsf`（Google 服务框架）——标 CAUTION，依赖 Google 登录的应用可能异常；
- `com.google.android.gms` 仍在保护名单（大量应用依赖它）；彻底去 Google 化走下面的"Google 组件组"。

**Google 组件组（P3）**：把 Play 商店与 Google 基础组件作为一个整体移除，UI 上是单独勾选项，展开显示组成员：

- `com.android.vending`（Play 商店）
- `com.google.android.gms`（GMS Core，可能含多个目录与分片 APK）
- `com.google.android.gsf`（Google 服务框架）
- `com.google.android.partnersetup`

`com.google.android.ext.shared` / `ext.services` 不在此组：它们提供的共享库被其它包以 `<uses-library>` 声明，移除后下次开机 system_server 会以 `Missing required shared library` 崩溃，因此列为关键包、不显示。

行为：

- 一次删除全部成员（应用目录 + dalvik-cache 条目），组内 GMS 不再受保护名单限制，但需二次确认；
- 可选同批删除 `data/data` 下对应目录（默认关闭）；
- `system/etc/permissions`、`system/etc/sysconfig` 里的 Google 配置保留（引用不存在的包无害）。

### 5.4 删除范围

每个应用：

1. 应用目录（含 `oat/`、split APK）：先递归恢复写权限，再 `deleteRecursively`；
2. `data/dalvik-cache` 中对应条目（`system@app@<Apk>@classes.*`，含 `arm/` 下的残留）；
3. 可选（默认关闭）：`data/data/<pkg>`、`data/user/0/<pkg>` 等用户数据；
4. 写入 `run/trim.log`。

已启动过的镜像存在 `data/system/packages.xml`：PackageManager 下次启动扫描时会丢弃已不存在的系统包，无需手改。

### 5.5 UI

- 列表项：应用名（或目录名）/ 包名 / 大小 / 标记（`纯 32 位`、`系统关键`、`有数据`）；
- 搜索、全选"可安全移除"、清空；
- 顶部统计：已选 N 项，预计释放 X MB（含 dalvik-cache）；
- 纯 32 位应用默认预勾选；
- 蓝牙相关应用默认预勾选（见 5.3，虚拟机无蓝牙）；
- 可选组（Google Play 等）单独列出、默认不勾；
- 执行前确认：列出将删除的包名，声明不可恢复；
- 进度与取消；失败项跳过并汇总。

---

## 6. 公共执行层

```kotlin
class Trimmer(ctx, paths, img, log) {
    fun planSystem(levels: Set<Risk>): List<SystemItem>       // 只扫描，不删除
    fun planApps(filter: String?): List<FirmwareApp>          // 枚举内置应用
    fun apply(targets: List<Target>, progress, cancelled): TrimResult
}
```

- **前置检查**：镜像必须处于停止状态；运行中则提示先关机。
- **写权限**：删除前对目标递归 `setWritable(true)`，复用/抽取 `ImageStore.wipe` 的实现。
- **路径安全**：目标 `canonicalPath` 必须以镜像 `root` 开头；跳过符号链接本身；解析 `system/product -> /product` 这类链接到真实路径。
- **引擎文件白名单**：`system/lib/egl`、引擎安装的 `system/lib64` 文件、`system/.aemu-parked` 不参与整目录删除。
- **幂等**：每次重新扫描，已删除项不出现，重复执行无副作用。
- **统计与收尾**：删除后更新 `image.json` 的 `sizeBytes`（递归 `du`），写 `run/trim.log`，UI 显示实际释放量。
- **不可恢复**：直接删除（与导入时的 32 位应用移除保持一致），UI 明确提示。

---

## 7. 模块结构

```
app/src/main/java/app/aemu/core/trim/
  Trimmer.kt       // 公共执行层：校验、写权限、删除、统计、日志、sizeBytes
  SystemTrim.kt    // 类型 1：Risk/SystemItem/plan/apply
  AppTrim.kt       // 类型 2：枚举、保护名单、plan/apply
  ApkManifest.kt   // AXML 解析：package / label / sharedUserId / uses-library
```

改动点：

- `core/TreeFixer.kt`：把 `remove32BitApps()`、`apkAbis()` 移到 `SystemTrim`（或 `Trimmer`），`sanitize()` 调用之，导入与手动裁剪共用判定；
- `ui/LibraryModel.kt`：新增 `trimPlan(img)`、`trim(img, selection)`，模式参照现有 `clone()` / `delete()`；
- `ui/MainActivity.kt`（及镜像菜单所在页面）：新增「裁剪空间」入口与双页签对话框；
- `core/ImageStore.kt`：保存更新后的 `sizeBytes`（`update(img) { ... }` 已具备）。

---

## 8. 风险与限制（需在 UI 说明）

1. 删除系统关键包可能导致无法开机或无桌面：靠保护名单 + 二次确认。
2. Phase 1 不解析应用依赖（`uses-library`、`sharedUserId`、Provider 引用）；Phase 2 在列表中提示"被 X 依赖"。
3. 厂商应用可能被系统服务硬编码引用（例如 Settings 中的入口），删除后相关入口报错，属预期。
4. `oat/arm`、`system/lib` 删除不影响能否启动，但首启会变慢（ART 重新编译）。
5. 裁剪不可逆；建议提供"导出应用清单"（包名 + 大小）到 sdcard 备查。
6. 删除蓝牙应用后，设置中的"蓝牙"入口会消失或点击报错：虚拟机无蓝牙硬件，属预期。
7. 删除 Play 商店后无法从商店安装/更新应用；引擎自带的 APK 安装入口仍可用。
8. 整体移除 Google 组件组后，依赖 GMS 的第三方应用（地图、YouTube 等）会无法使用或闪退；系统本身可正常启动（组成员不含 SystemUI/Settings 等关键包）。

---

## 9. 分阶段实施

- **P1**
  - 抽出 `Trimmer` / `SystemTrim`，导入路径复用；
  - 类型 1 的 SAFE 项；
  - 类型 2 的枚举（包名、大小、32 位标记）、保护名单、蓝牙预勾选、可选组（Google Play）、删除；
  - 双页签 UI + 统计 + 日志 + `sizeBytes` 更新；
  - 设备验证：kptmnx / qm2q9m。
- **P2**
  - 类型 1 的 CAUTION（`oat/arm`、`system/lib`、`vendor/lib`，按 ELF class 过滤）；
  - 类型 2 的真实应用名（`resources.arsc`）、依赖提示、可选删除用户数据。
- **P3**
  - EXPERIMENTAL：32 位 vendor HAL 服务；
  - Google 组件组整体移除（见 5.3）：组成员清单、一次删除、可选清数据；
  - 应用图标、裁剪报告导出。

---

## 10. 测试计划

1. **合成镜像**（tar 方式导入，已验证可行）
   - 应用：纯 32 位、双 ABI、纯 Java、关键包（如伪造 `com.android.systemui`）；
   - 类型 1：伪造 `framework/arm` + `framework/arm64`、`dalvik-cache/arm`、`oat/arm`；
   - 断言：plan 的大小、保护名单置灰、删除结果、`sizeBytes` 更新。
2. **真机 kptmnx / qm2q9m**
   - 先 dry-run 对比 `du`；
   - 执行类型 1 SAFE + 删除一个安全 vendor 应用；
   - 冷启动验证 `sys.boot_completed=1`、桌面出帧、DNS、`pm list packages` 数量变化。
3. **回归**：新导入镜像仍自动移除纯 32 位应用；导入后启动正常。

---

## 11. 待确认

1. 保护名单策略：**禁止删除**（推荐） vs 允许强制删除但需二次确认。
2. 类型 1 的 SAFE 项是否包含 `framework/arm`、`dalvik-cache/arm`（当前方案包含）。
3. 类型 2 是否需要"删除用户数据"选项（当前默认关闭、P2 实现）。
4. 是否需要"导出应用清单"（当前列为 P3）。
5. 蓝牙默认预勾选后，是否同时删除其用户数据（当前默认不删，与其它应用一致）。
6. Google 组件组成员范围（当前：vending / gms / gsf / partnersetup；ext.shared / ext.services 因共享库依赖列为关键包）。
