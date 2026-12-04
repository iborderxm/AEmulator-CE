# 移除 Android 7.0 以下固件支持代码方案

> 目标：项目只支持 Android 7.0–17（API 24–37）的 arm64-v8a 固件。清理目前仍残留在代码、资产、构建脚本、文档和测试中的 API <24 兼容逻辑。
> 状态：已按本方案实施完成。以下行号基于实施前的仓库状态，实际代码以当前工作区为准。

## 1. 背景与可行性

仓库已有统一版本门禁 `FirmwareSupport`：

- `app/src/main/java/app/aemu/core/FirmwareSupport.kt:7-19`：`MIN_API = 24`、`MAX_API = 37`、`isSupported()` / `requireSupported()`。
- `app/src/main/java/app/aemu/importer/Analyzer.kt:34-35`：导入时校验。
- `app/src/main/java/app/aemu/core/GuestVm.kt:26-33`：启动时校验，且在 `Kernel64.forApi()` 之前。
- `app/src/main/java/app/aemu/ui/VmActivity.kt:169-187`：从 `ImageStore` / `Analyzer.refresh()` 加载镜像后再校验，覆盖 `ACTION_BOOT` 与 recovery 共用路径。

因此 API <24 的镜像不会进入导入或启动流程，相关分支是门禁后不可达代码。`32PLAN.md:64` 已明确“一期不顺带删除 Android 5/6 的旧 profile 和资产……后续若要清理，单独提交”，本方案即该后续清理。

## 2. 清理原则

1. 只删“guest 固件版本 <24”专用逻辑，不动 host 侧 `Build.VERSION.SDK_INT` 判断。
2. 只删不可达的旧分支，不删 API 24+ 仍会走的行为。例如 `api >= 23` 的 Vold 事件、`registeredNetwork`、`qcomHandles`、7.x 的 DNS field-by-field 返回路径都要保留。
3. 不把“32 位固件”与“arm64 固件中混合的 32 位 guest 程序”混为一谈；后者仍支持（`32PLAN.md:66-72`）。
4. 删除前确认消费点全量搜索，避免误删仍被 API 24+ 使用的字段或资产。
5. 分提交实施，每步可编译、可测试。

## 3. 移除清单

### 3.1 旧内核 profile（`app/src/main/java/app/aemu/core/Kernel64.kt`）

- 删除 `A5_0("21", 21..21, ...)`（约 `:230-232`）。
- 删除 `A5_1("22", 22..22, ...)`（约 `:233-245`）。
- 删除 `A6("23", 23..23, ...)`（约 `:246-254`）。
- 保留 `A7_0("24")` / `A7_1("25")`（`:255-266`）及之后所有 profile。
- 修改 `Kernel64.forApi()`（`:617`）：
  - 当前：`entries.firstOrNull { api in it.apis } ?: entries.lastOrNull { api > it.apis.last } ?: A6`
  - 删除 `A6` 后改为“支持范围内最近的老 kernel”作为兜底；`api = 32` 映射到 `A12`（实际取 kernel 31）的行为不变，边界测试 `FirmwareSupportTest.kt:33-34` 必须继续通过。

### 3.2 只被旧 profile 使用的字段及消费点

| 字段 | 定义（`Kernel64.kt`） | 消费点 | 处理 |
|---|---|---|---|
| `eglCfgTags` | `:52-53` | `TreeFixer.kt:646-661`（5.x `egl.cfg`） | 字段与消费点一起删 |
| `taskMapsIsSelfMaps` | `:54-56` | `TreeFixer.kt:711-724` | 删该字段块；`mainStackMaps()`（`:1941-1954`）在 API≥23 已无条件做同一件事，必须保留 |
| `bootImageInCache` | `:75-77` | `TreeFixer.kt:666-678` | 一起删 |
| `ethernetStandIn` | `:78-80` | `GuestVm.kt:710` | 一起删；`registeredNetwork`（`:707`）保留 |
| `exynosHandles` | `:57-60` | `TreeFixer.kt:597`、`:688-706` | 一起删；`qcomHandles`（`:685,688,697`）保留。删完后 `exynosLibgui()`（`:444`）也不再被引用，可一并删除 |
| `wideAudioFormat` | `:69-71` | 全仓库仅定义在旧 profile（`A5_1`/`A6`），无读取点 | 删字段（含 native 侧已确认无引用） |
| `dnsLayoutProbe` | `:96-98` | `GuestVm.kt:138`、`DnsProxy.kt:17,22,68-75,127-137` | 一起删；`DnsProxy` 构造参数 `probe` 也可删，见 3.5 |
| `xmlSettings` | `:72-74` | 无 `kernel.xmlSettings` 读取；仅 `A6`/`A7_0`/`A7_1` 等 profile 传 `true` | 删字段并删所有 profile 中的 `xmlSettings = true` 实参；`TreeFixer.xmlSettings()`（`:1778`）是独立函数，必须保留 |

### 3.3 旧资产与 native 构建

- 删除目录：`app/src/main/assets/engines/n64-21/`、`n64-22/`、`n64-23/`。
- 删除目录：`native/guest64/21/`、`22/`、`23/`。
- 删除 `native/grallocwrap/build23.sh`，并删除 `native/build_all.py:259-260` 对其调用。
- `native/build_all.py:213-214` 按 `native/guest64/` 下数字目录遍历，删除旧目录后自动不再构建旧 kernel，无需改遍历逻辑。
- `app/build.gradle.kts:17-41` 的 `packEngines` 按目录打包，删除资产后 APK 自动缩减。
- 实施记录：`native/gles1fix/build.sh` 主要为共享的 `n64-gl` 打 SwiftShader GLESv1 补丁，24+ 仍需要，因此保留主逻辑；只删除了脚本末尾针对已移除的 n64-22/23 的构建段落，并同步了 `native/build_all.py` 的注释。

### 3.4 旧 Android 1.x framebuffer 补丁

- 删除整个 `app/src/main/java/app/aemu/core/FbDirectPatch.kt`（`API_RANGE = 1..2`，仅 Android 1.0/1.1）。
- 删除 `TreeFixer.kt:264` 的 `FbDirectPatch.apply(root, img.api, log)` 调用。

### 3.5 门禁后不可达的旧 API 分支

`app/src/main/java/app/aemu/importer/Analyzer.kt`：

- `:78-82`：`api >= 17` 恒真，条件可简化，行为保留。
- `:87`：`api <= 13 -> "/mnt/sdcard"`、`api <= 16 -> "/storage/sdcard0"` 分支删除。
- `:111-112`：`abi.startsWith("arm64") && api != 23` 的过时实验性警告、`api >= 21` 的 ART/SELinux 警告删除或改写。注意不要把 7.x 的 arm64 警告一并删掉后忘了给 24/25 合理提示。
- `:125`：`skin.startsWith("MIUI") && api >= 21` 条件恒真，保留 MIUI 分辨率逻辑，去掉冗余判断。
- `:151`：`runtime = if (api >= 21) "art" else "dalvik"` 固定为 `"art"`。
- `:210-227`：`synthBuildProp()` 中 `23/21/19/18/16/10` 推断可缩减；`else -> 10 to "2.3"` 仍要保留或改成明确的越界值，使“无 build.prop 且无法识别”的镜像被 `requireSupported()` 拒绝，而不是误判为支持版本。
- `:229-242`：`guessApi()` 中 1.0–6.0 字符串映射可缩减，但保留识别旧版本并返回越界值的能力。
- `:252-254`：Infinix/Tecno 的 `api >= 21 -> XUI` 与旧 AOSP 分支删除，`api >= 23 -> XOS/HiOS` 保留。
- `:331-344`：`bootclasspathGuess()` 的 `api <=10 / <=18 / <=20` 列表删除；`api in 21..25` 收窄为 `24..25`（24/25 的 jar 列表保留）。
- `:370-371,381`：`LMK_DEFAULTS` 与 `api <=15` 分支、`heapsize` 的 `64m` 分支删除。

`app/src/main/java/app/aemu/core/InitPlan.kt`：

- `:311-313`：`api <= 17` 的 keystore socket 权限分支删除。
- `:315-316`：`api >= 14` 恒真，简化为固定 socket 权限，行为保留。
- `:318`：`api >= 11` 恒真，简化，行为保留。
- `:134`（`api >= 26/30` 分档）、`:216-218,225-226,241,326-332`（`api >= 26/29`）保留。

`app/src/main/java/app/aemu/core/TreeFixer.kt`：

- `:213`（含 `:209-212` 注释）：Android 1.x 的 `/dev/stdout` liblog 路径改写删除。
- `:368-376`：`api >= 11` 恒真、`api >= 21` 恒真；保留 7.0+ 去掉 WAKE 的行为，仅简化条件。
- `:404-408`：`api >= 11` 恒真，简化，行为保留。
- `:597`、`:688-706`：`exynosHandles` / `ownSf` 相关分支删除，但 `:688` 循环中的 `qcomHandles` 与 `:685` 的 `qcomSf` 必须保留。
- `:711-724`：`taskMapsIsSelfMaps` 字段块删除；同功能的 `mainStackMaps()`（`:1941-1954`）在 API≥23 已无条件执行，不能一起删。
- `:971-975`：`makeUserZeroLink()` 中 `api < 14` 的 return 删除；`api >= 24` 创建用户目录保留。
- `:1019-1021`：`api < 4` ashmem 扩容删除。
- `:1553`：`api < 16` 无 `audio_policy.conf` 的 return 删除。
- `:1713-1715`：`skipPreBoot()` 中 `api < 14` return 删除。
- `:1737-1740`：过时的 API 12+/ABX 注释更新。
- `:1752-1761`：`api >= 17` 恒真，固定为 `global` namespace。
- `:1856`：`healthdRelativeSysfs()` 的 `api < 21` return 恒假，删除判断，保留函数体（7.0+ 的 healthd 仍需要）。
- `:1882`：`personalityNoop()` 的 `api < 23` return 恒假，删除判断，保留函数体（32-bit guest 程序兼容仍需要）。
- `:1929,1933`：`parkNfc()` 中 `api >= 24` 的 owners 链接保留；`api < 21` return 恒假，删除判断，保留移动 NFC 应用的逻辑。
- `:1942`：`mainStackMaps()` 的 `api < 23` return 恒假，删除判断，保留函数体。

`app/src/main/java/app/aemu/core/GuestVm.kt`：

- `:119-121`（实际判断在 `:120`）：`img.api < 14` 固定 44100Hz 分支删除。
- `:122-123`：删除 `RilStub` / `VoldStub` 的 `api` 构造参数后，同步修改这两处调用（前提是 3.5 Stubs 段的参数清理完成）。
- `:138`：删除 `DnsProxy` 的 `probe`（以及随之无用的 `api`）参数后，同步改为 `DnsProxy(paths, ::log)`。
- `:350-354`、`:370`：Android 1.x surfaceflinger / `ro.sf.hw` 属性删除。
- `:388-390`：`api >= 24 && !gpu` 的 EGL 设置保留。
- `:424`：`img.api in 19..20` 的 `persist.sys.dalvik.vm.lib=libdvm.so` 分支删除。
- `:427`：`img.api >= 19` 恒真，简化为直接设置 `ro.zygote.disable_gl_preload=1`。
- `:583`：`VoldStub(paths, img.sdcardPath, ::log, name)` 使用了默认 `api = 19`，在 API≥24 下会走旧 socket announce 路径；删除旧路径前必须改为显式传 `api = img.api`，否则第三方 vold socket（如 Samsung `usbstorage`）行为改变。
- `:693-697`：`img.api >= 9` 恒真、`btName` 的 `api >= 17` 恒真；固定为 `bluetooth_manager`，`BtStub` 保留。
- `:1000`：`img.api < 16` 的 bootanim 早退分支删除，其余 `bootDoneAt` / `procs` 判断保留。
- `:1029`：`img.api >= 24` 恒真，简化为直接调用 `enableHome()`。
- `:1032-1038`：`img.api <= 16` 的 `system` namespace 分支删除，`global` 保留。

`app/src/main/java/app/aemu/core/DnsProxy.kt`：

- `:17`、`:22`：构造函数 `probe: Boolean` 参数删除，`block` 改为直接初始化为 `false`；`api` 参数在删除 `:133` 分支后也无引用，可一并删除并修改 `GuestVm.kt:138` 调用。
- `:68-75`：`block == null` 首包探测旧/新 `struct addrinfo` 布局删除；`block` 不再为 `null`，相关分支一并简化。
- `:127-137`：`block == true` 的 48 字节布局与 `else if (api <= 21)` 的 32 字节布局删除；field-by-field 返回路径（`:138-142`）必须保留，7.x 仍可能需要。
- `:159`：`gethostbyname` 的 5.0 参数顺序注释更新。

`app/src/main/java/app/aemu/core/Stubs.kt`：

- `RilStub` / `VoldStub` 的 `api: Int = 19` 默认值（`:23-27`、`:383-390`）：简化后 `api` 参数将完全无引用，应删除参数本身并同步修改 `GuestVm.kt:122,123,583`。注意 `:583` 当前依赖这个默认值，不能只删旧路径而不改调用。
- `:117,241,256,267,269`：`api >= 14/16/18` 恒真条件简化为固定值，行为保留（`:256` 的 Samsung 4.3 `CallDetails` 字段对 7.x Samsung 固件仍可能需要）。
- `:240,278-280`：Android 2.3 的 `SIM ready=4` 与 `dataCall()` 的 `api < 14` 旧格式分支删除。
- `:432-447`：`api >= 23` 的 volume reset/mount/unmount event 分支保留。
- `:448-454`：`volume list`（`:450-452`）在 API≥24 仍可达，**不能删**；只有其后的 fallback `volume mount/unmount`（`:453-454`）因前面已有 `api >= 23` 分支而不可达，可删。
- `:485-490`：`announce()` 在 `api >= 23` 时直接 return，函数体对 API≥24 是死代码；且 `rescan()`（`:492-495`）在全仓库没有任何调用点，`announce()` / `rescan()` 可整体删除（含 `:487` 旧 announce 消息格式）。
- `:207-208`：5.0+ SIM logical channels 请求失败伪装保留。
- `:20,34,215-218` 等提到 2.3/4.3/5.1 的注释同步更新（`:34-38` 的 `samsung` 标志是行为代码，保留）。

其他：

- `app/src/main/java/app/aemu/core/GuestRunner.kt:145`：`guestRamMb()` 的 `<=10/15/19/23` 典型内存档位改为 4096，host 内存上限逻辑保留。
- `app/src/main/java/app/aemu/core/InputService.kt:165-178`：MIUI `api < 21`、TouchWiz `api in 14..18` 的 recents 分支删除，`api >= 11` 分支保留。
- `app/src/main/java/app/aemu/core/PropArea.kt:36`：`create(f: File, api: Int = 19)` 的默认值仍是旧版本残留；全仓库唯一调用点 `Analyzer.kt:382` 已显式传 `api`，建议删掉默认值或改为 24，避免误建 v1 属性区。`:35-57` 的 v1/v2 双格式本身必须保留。

### 3.6 文档、多语言资源与测试

- `docs/readme/texts.py:7,16,20,34`：过时的 Android 2.3–17 / Android 5 experimental / “64-bit Android 7 needs planned arm64 engine” 文案改为 7.0–17。
- `app/l10n/langs/` 下共 18 个文件，除 `en.py`、`zh-CN.py` 已更新外，**其余 16 个**（`ar,de,es,fa,fr,hi,id,it,ja,ko,pl,pt-BR,ru,tr,uk,vi`）都仍是 Android 2.3–6.0 / 2.3–4.4 + 5.0–17 的旧文案，需同步为 7.0–17 / API 24–37（含 `ja.py:19,31`）。
- `app/src/test/java/app/aemu/RomMatrixTest.kt`：
  - `:9-22` 的本地 `guessApi()` 与 `:57-63` 的旧版本断言（1.0/2.2/2.3/4.1/4.4/5.0/6.0）随生产代码缩减；
  - `:103-111` 的 Infinix/Tecno 旧 XUI/AOSP 断言删除，保留 `api >= 23` 的 XOS/HiOS 断言；
  - `:76,92,96` 的 TouchWiz/HTC/Sony 断言用的是旧 release 字符串，但只用于 skin 识别、不经过版本门禁，可保留；若改 `guessApi()` 需确认这些断言仍成立。
- `app/src/test/java/app/aemu/FirmwareSupportTest.kt`：23/24/37/38 边界测试（`:14-29`）与 API 32→A12 映射测试（`:32-35`）必须保留。
- `CHANGELOG.md:6` 等历史记录不改。
- `README.md`、`AGENTS.md`、`memory.md`、`32PLAN.md` 中现有 7.0–17 描述保持不变。

## 4. 必须保留（防误删）

1. `FirmwareSupport` 门禁及其在导入、`VmActivity`、`GuestVm` 中的调用。
2. `Kernel64` 中 `A7_0` 至 `A17` 全部 profile，以及 `forApi(32)` 的 A12 回退。
3. host 侧所有 `Build.VERSION.SDK_INT` 判断：`AppUpdateManager.kt:201`、`VmActivity.kt:311`、`Theme.kt:83`、`AppSettingsActivity.kt:160`、`MainActivity.kt:155-156,494`、`CrashReport.kt:40`、`CrashDigest.kt:96` 等。
4. `PropArea.kt:35-57`：API 24/25 用 v1、26+ 用 v2，两套都要保留。
5. `DnsProxy` 的 field-by-field 返回路径；`Stubs.kt` 的 5.0+ RIL 伪装、`api >= 23` 的 Vold volume event、`volume list` 分支，以及 `LogdSink`（`Stubs.kt:570`，`GuestVm.kt:127` 使用）。
6. `Kernel64.registeredNetwork`、`qcomHandles`、`irFollowsHal` 在 A7+ 的使用，以及 APEX/sepolicy 等 API 24+/26+/29+ 适配。注意 `Kernel64.xmlSettings` 字段是例外：它没有读取点，随旧 profile 一起删；要保留的是 `TreeFixer.xmlSettings()` 函数和 A7+ 的 XML settings 行为。
7. `TreeFixer` 的 `healthdRelativeSysfs()`、`personalityNoop()`、`parkNfc()`、`mainStackMaps()`：它们的 `<21` / `<23` 早退只是恒假守卫，API≥24 仍依赖函数体（尤其 32-bit guest 程序的 `PER_LINUX32` 与 `/proc/self/maps` 修补）。
8. `app/src/main/assets/engines/kk/aemu-stubs.jar`：`TreeFixer.kt:729` 仍在读取；`PLAN.md:280-285` 明确警告不要删 `kk` 目录。
9. `native/gralloc5/build.sh`：名字含 5，但实际是 Android 17 / native arm64 engine 的 mapper。
10. arm64 固件内部混合的 32-bit guest 程序/服务兼容，以及 recovery shim（`libaemushim` / `librecshim`）。
11. `Importer` / `Formats.kt` 的 YAFFS2、Samsung zImage、toolbox 旧 applet 等归档/格式读取器：属于导入能力，不是版本门禁路径，本次不动。

## 5. 建议执行顺序

| 步骤 | 内容 | 验证 |
|---|---|---|
| 1 | 删除 `Kernel64` 旧 profile + 资产 + native 目录 + `build23.sh`；修正 `forApi()` 回退 | `assembleStandardDebug`、`testStandardDebugUnitTest` |
| 2 | 删除旧 profile 专属字段及 `TreeFixer` / `GuestVm` / `DnsProxy` 消费点；同步删除 `exynosLibgui()`、`RilStub`/`VoldStub`/`DnsProxy` 的废弃参数与调用点 | 全量编译，确认无未使用声明 |
| 3 | 删除 `FbDirectPatch` 及调用 | 全量编译 |
| 4 | 删除 Vold 旧 socket 路径并简化其余 `<24` 条件分支。实施时直接在第 2 步删除了 `VoldStub.api` 参数，所有 stub（含第三方 vold socket 的额外 stub）统一走 API≥24 的 event 路径，因此无需再单独给 `GuestVm.kt:583` 传 `api = img.api` | 单测 + 真机导入/启动冒烟（含第三方 vold socket） |
| 5 | 同步文档、16 个 l10n 语言文件、测试 | 文档构建/检查 |
| 6 | 单独提交，不与其他重构混在一起 | 提交前再次 `assembleStandardDebug` |

## 6. 验收标准

- 全仓库搜索不再有 API <24 的可达兼容逻辑（`api <= 13`、`api <= 16`、`api < 21`、`api <= 23` 等旧分支）；仅剩文档/历史记录中的描述。
- `FirmwareSupportTest.kt` 的 23 拒绝、24/37 通过、38 拒绝、API 32 映射测试全部通过。
- 旧版本固件仍被导入和启动入口明确拒绝，并给出提示。
- API 24/25 的 v1 属性区、7.x 的 DNS/SurfaceFlinger/EGL 行为未见回归；32-bit guest 程序的 `PER_LINUX32` 与 `/proc/self/maps` 修补仍生效。
- `Stubs.kt` 的 `volume list` 与 volume event 仍响应；所有 `VoldStub`（含第三方 vold socket 的额外 stub）统一走 event 路径，不再依赖默认 `api = 19`。
- APK 体积因删除 `n64-21/22/23` 资产而下降。

## 7. 实施与验证记录（2026-12-04）

- `assembleStandardDebug`：通过（仅剩 `Icons.Rounded.VolumeUp/Down` 的既存弃用警告）。
- `testStandardDebugUnitTest`：通过。
- 设备：adb -connected `192.168.43.1:5555`，安装 `app-standard-debug.apk` 成功，主 Activity 冷启动正常。
- API 25（7.1）镜像 `tbjquz`：19 秒开机，`aemu-bt`/`aemu-net` 正常，DNS field-by-field 解析成功。
- API 35 镜像 `xdfin7`：26 秒开机，新日志格式 `api=35 engine=N64 qemu=1`，`alive` 正常。

### 补充清理（同日）

- `docs/readme/texts.py`：除英文外的 17 种语言 `about` / `fw_intro` / `how_text` 全部改为 Android 7.0–17 arm64 描述，删除旧 32-bit/QEMU 文案；删除全部 18 个字典的 `n_lollipop` / `n_arm64` 死键。
- `site/i18n.js`：由 `python docs/readme/gen_site.py` 重新生成，同步上述文案与键删除。注意 `texts.py` 尾部的 `_FORUM` 覆盖块（固件表格已迁论坛）会用论坛文案覆盖所有语言的 `fw_title` / `fw_intro`，因此 `fw_intro` 的新文案在生成的 README / 网站中不直接显示，仅作为表格迁回时的备用文本。
- `app/l10n/keys.py` 与 18 个 `app/l10n/langs/*.py`：删除代码无引用的 `vs_fixed_2x` 键。
- 注意：`docs/readme/gen.py` 会覆盖仓库自带的中文 `README.md` 并生成 `docs/i18n/`，`app/l10n/gen.py` 会生成仓库未跟踪的 16 个 `values-*` 目录且丢失现有自定义字符串；本次未采用这两个生成器的输出，已恢复其覆盖的文件并删除误建目录。
