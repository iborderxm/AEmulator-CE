# Debug Session: aosp10-boot-failure

- **Status**: [OPEN]
- **progress_status**: analyzed
- **Issue**: 新导入的 `eze6ap`（Google Pixel 4 XL，Android 10/API 29）首次启动失败，`bootCount=0`；zygote 在预加载阶段退出，另有 SurfaceFlinger/HWC 独立故障。
- **Project Root**: d:\vmshare\trae\AEmulator-CE
- **Evidence Source**: 设备现有 `run/aemu.log`、`run/zygote.log`、`run/surfaceflinger.log`、APEX 目录及原始 APEX ZIP（existing local log path）
- **Evidence Directory**: C:\Users\iborder\AppData\Local\Temp\trae-debug\AEmulator-CE\aosp10-boot-failure（reserved; HTTP inactive）
- **Log File**: C:\Users\iborder\AppData\Local\Temp\trae-debug\AEmulator-CE\aosp10-boot-failure\trae-debug-log-aosp10-boot-failure.ndjson（not created; HTTP inactive）
- **Environment File**: C:\Users\iborder\AppData\Local\Temp\trae-debug\AEmulator-CE\aosp10-boot-failure\aosp10-boot-failure.env（not created; HTTP inactive）

## Reproduction Steps

1. 按修改时间与 `image.json` 确认最新导入的 AOSP10/API 29 镜像为 `eze6ap`。
2. 读取 19:49:16–19:50:01 的现有完整启动记录；无需再次启动即可观察到确定性的 zygote 失败。
3. 对照 BOOTCLASSPATH、解包目录与原始 `com.google.android.conscrypt.apex` 的 ZIP 条目和 manifest。

## Hypotheses & Verification

| ID | Hypothesis | Likelihood | Effort | Expected Signal | Evidence |
|----|------------|------------|--------|-----------------|----------|
| A | 引擎或 init 提前退出 | Medium | Low | aemu.log 出现 exec/linker/子进程致命退出，alive 停更 | REJECTED：引擎完成服务编排并运行到 19:50:01；zygote 已启动，失败在 Java 预加载 |
| B | 关键 native 服务崩溃或重启循环 | Medium | Low | servicemanager/surfaceflinger 等 fatal | CONFIRMED（并存故障）：SurfaceFlinger 报 `failed to get hwcomposer service` 后 code 134；netd/keystore 也循环崩溃。HWC 缺失的上游原因已确认为 device VINTF manifest 合并失败，见 H5 |
| C | system_server 的 API 29 服务或依赖启动失败 | Medium | Medium | 包扫描、共享库或系统服务异常阻断 boot | REJECTED：zygote 在预加载 `AndroidDigestFactory` 时死亡，system_server 尚未创建 |
| D | 系统已启动但显示链路失败 | Low | Low | boot 属性完成，同时 SurfaceFlinger/HWC 报错 | REJECTED：`bootCount=0`，zygote 致命退出；不是单纯无画面 |
| E | 导入树不完整或权限/SELinux 阻止访问 | Medium | Low | 缺文件、挂载失败或权限拒绝出现在启动早期 | CONFIRMED（准确说是解包位置错误）：APEX 内容未丢，但被放到文件名对应的 Google 目录，而非 manifest 声明的 canonical 目录 |

## Log Evidence

1. `files/images/eze6ap/run/aemu.log`：
   - 19:49:32 `zygote started`；19:49:33 `zygote exited, code 0`。
   - 19:49:35 记录 `E/Zygote: Error preloading com.android.org.bouncycastle.crypto.digests.AndroidDigestFactory` 与 `java.lang.AssertionError: Unable to configure default providers`，随后判定 `zygote: it died`。
   - 19:49:26 `surfaceflinger exited, code 134`；netd、keystore 等随后重启循环。
2. `files/images/eze6ap/run/zygote.log`：栈顶为 `sun.security.jca.Providers.<clinit>`，经 `Security.getProvider` 到 `AndroidDigestFactory.<clinit>`，发生在 `ZygoteInit.preloadClasses`，不是 system_server 服务异常。
3. `image.json` 的 BOOTCLASSPATH 指向 `/apex/com.android.conscrypt/javalib/conscrypt.jar`。
4. 设备目录：
   - `root/apex/com.android.conscrypt/` 为空。
   - 实际 `conscrypt.jar`（431814 字节）与 `libjavacrypto.so`（283736 字节）位于 `root/apex/com.google.android.conscrypt/`。
   - 后者 `apex_manifest.json` 明确为 `"name": "com.android.conscrypt"`。
5. 原始 `root/system/.aemu-parked/system#apex#com.google.android.conscrypt.apex` 的 ZIP 条目包含 `apex_manifest.json`，不包含 `apex_manifest.pb`；JSON 同样声明 `com.android.conscrypt`。
6. 当前 `ApexUnpacker.kt` 58–60 行只读取 `apex_manifest.pb`，为 null 时以包文件名作为模块名。因此 API 29 的 JSON-only APEX 被解包到 `com.google.android.conscrypt`，而 BOOTCLASSPATH 使用 canonical 名 `com.android.conscrypt`。
7. `files/images/eze6ap/run/surfaceflinger.log`：首个错误 `failed to get hwcomposer service`，随后 fatal signal 6；这是另一个会阻碍正常启动的问题，但不是 zygote Provider 异常的上游。

## Fix

- `ApexUnpacker.kt` now reads `apex_manifest.json` in addition to `apex_manifest.pb` and prefers either manifest's validated module name over the package filename.
- The original JSON manifest is preserved in the unpacked module when the payload does not already contain it.
- `assembleStandardDebug` succeeded with JDK 21 and the APK was installed on `192.168.31.51:5555`.
- Verification uses a fresh import of the original 1.9 GB factory ZIP because the old image's APEX archives were already parked and would not be unpacked again.

## Verification Conclusion

**APEX path fix VERIFIED on a fresh import (`giufmc`)**：

- `assembleStandardDebug` 与 `testStandardDebugUnitTest` 均成功；APK 已安装。
- 20:10:04 同样解包 7 个 APEX，但 `conscrypt.jar`（431814 字节）和 `libjavacrypto.so`（283736 字节）现位于 BOOTCLASSPATH 使用的 `root/apex/com.android.conscrypt/`；旧的 `root/apex/com.google.android.conscrypt/` 不再生成。`updatable-media.jar` 也位于 canonical `com.android.media`。
- Pre-fix：zygote 在启动后约 1 秒报 `Unable to configure default providers` 并退出。
- Post-fix：zygote 于 20:10:17 启动，`init.svc.zygote=running`，持续观察后 `zygote.log` 只有启动头，没有 Provider 异常或 zygote 退出记录。原始失败信号已消失。
- 附带改善：`netd` 不再像修复前那样立即 code 134；`media.swcodec` 成功启动。

**整机启动仍未完成**：SurfaceFlinger 依旧报 `failed to get hwcomposer service` 并 code 134；`activity`、`window`、`SurfaceFlinger` 服务均未注册。该结果符合本轮只修 APEX 的范围，HWC 问题保留为下一轮调试，不宣称整机已修复。

验证后 guest 已正常停止。未修改旧镜像 `eze6ap`；新镜像 `giufmc` 保留供后续 HWC 调试。

## HWC Investigation

| ID | Hypothesis | Expected Signal | Evidence |
|----|------------|-----------------|----------|
| H1 | 厂商 HWC 进程未完成注册（初始化卡死、依赖缺失或退出） | 注册失败、进程退出或 binder node 消失 | **REJECTED**：HWC PID 17245 的 `addWithChain` 返回 `status=0, bool=true`；node 在注册后仍存活，root `lshal` 的 `get` 返回远程 binder handle 13，并成功调用 HWC |
| H2 | SurfaceFlinger 与 HWC 存在启动顺序竞争 | 延迟启动后 transport/get 恢复 | **REJECTED**：20:57:40 延迟重启 PID 20956 后，`getTransport` 仍为 `EMPTY`，仍 code 134 |
| H3 | composer 接口版本或实例名不匹配 | 注册和查询的 fqName/instance 不同 | **REJECTED**：两侧均为 `android.hardware.graphics.composer@2.1::IComposer/default`；主 manifest 也声明 2.1/default |
| H4 | hwbinder 注册被 SELinux/hwservicemanager/转发层阻断 | add 失败、ACL 拒绝或 binder 转发失败 | **REJECTED（原假设）**：add 和直接 get 均成功，SELinux 为 `Disabled`，node 无提前释放；实际失败发生在 hwservicemanager 的 VINTF transport 判定，见 H5 |
| H5 | device VINTF manifest 合并失败，使 `getTransport` 返回 `EMPTY` | 移出冲突 fragment 后 transport 变为 `HWBINDER` | **CONFIRMED**：引擎 power 1.0 与固件 power 1.3 fragment 冲突；四组可回滚对照完全吻合 |

### HWC Runtime Evidence

1. 基线（全部 fragments）：
   - HWC 17245 注册事务创建 node，并在 `hwbinderd.log:567` 返回 `code 12 ... 0000000001000000`（add 成功）。
   - SurfaceFlinger 17354 在 `:1160` 查询同一名称，`:1164` 返回 `code 3 ... 0000000000000000`（Transport.EMPTY），随后 fatal。
   - root `lshal` 20406 在 `:9868` 的 `get` 返回 `data=28 offsets=8` 的 binder handle 13，并继续向 HWC 发事务；因此注册表和 binder 服务本身可用。
2. Android 10 `hwservicemanager::getTransport` 查询 framework/device VINTF manifest，而不是直接查询已注册服务。`libhidl::getRawServiceInternal` 在 transport 为 `EMPTY` 且非 legacy 时不会继续 `get`，所以 SurfaceFlinger 报 `failed to get hwcomposer service`。
3. 可回滚 manifest 对照（每次均停止 guest、改名 fragment，完成后恢复原目录）：

| 实验 | SurfaceFlinger 结果 |
|---|---|
| 全部 fragments | `getTransport=EMPTY`，原始 fatal |
| 无 fragments | `getTransport=HWBINDER`（`:1126`），`get` 返回 handle 11（`:1138`），原始 fatal 消失 |
| 仅 power 1.3 fragment | 四次 code 3 全为 `EMPTY`（`:1014/:1026/:1038/:1050`），复现失败 |
| 全部 fragments、仅排除 power 1.3 | `getTransport=HWBINDER`（`:1240`），`get` 返回 handle 13（`:1252`），继续调用 HWC |

4. 精确冲突：
   - 引擎 `n64-29-own/vendor#etc#vintf#manifest.xml:118-126` 已声明 `android.hardware.power` 1.0 / `IPower/default`。
   - Pixel fragment `android.hardware.power@1.3-service.pixel.xml` 又以另一个 `<hal>` 声明同包 1.3 / `IPower/default`。
   - Android 10 `HalManifest::shouldAdd` 对同包多个 `<hal>` 拒绝重复 **major version**；1.0 与 1.3 同属 major 1，因此合并报 `HAL "android.hardware.power" has a conflict`。
   - `fetchDeviceHalManifest` 将任一 fragment 合并错误作为整体失败，`VintfObject::Get` 随之把 device manifest 置空。于是 composer、configstore 等设备侧条目也无法取得 transport，而 framework manifest 中的 stats 等仍可返回 `HWBINDER`。
5. `manifest_android.hardware.health.storage@1.0.xml` 缺少 `format` 曾是候选，但源码确认 `format` 默认 `HIDL`，该假设被排除；`lshal` 自身的 media/PID SIGSEGV 是并存问题，不是 HWC 根因。

### HWC Fix

- `Kernel64` 新增 `manifestFragmentsConflictAside`，仅 A10（tag `29`）开启。
- `TreeFixer.parkConflictingManifestFragments()` 在文件拷贝之后运行：解析已安装的主清单与 `vendor/etc/vintf/manifest/*.xml`，若某 fragment 的 HAL 与主清单同名且 major 版本相交，就把整个 fragment 移到 `system/.aemu-parked/vendor#etc#vintf#manifest#<名称>`；fragment 中不冲突的 `<hal>` 保留在原文件。
- 不把 fragment 的 `<version>` 合并进主清单：实测向主清单的 power `<hal>` 追加 `1.3` 后，`getTransport` 仍为 `EMPTY`，SurfaceFlinger 继续 code 134；移除该声明（只保留引擎的 1.0）后恢复。因此采用“移出冲突 fragment、保留引擎声明”的策略，与四组对照中成功的状态一致。
- 设备验证（2026-12-02 22:13 启动，`giufmc`）：
  - `aemu.log` 记录 `android.hardware.power@1.3-service.pixel.xml: its android.hardware.power conflicts with the vendor manifest and is set aside`。
  - 该 fragment 已出现在 `.aemu-parked`，主清单 power 只声明 1.0。
  - SurfaceFlinger 22:13:07 启动，`surfaceflinger.log` 不再新增段落，也没有 `failed to get hwcomposer service`；`aemu.log` 无 `surfaceflinger exited`。
  - `idmap2d` 持续活动，说明 system_server 已在 SurfaceFlinger 之后启动。

### 后续阻塞（独立于 HWC）

HWC 修好后启动前进到新的阻塞点：`vendor.health-hal-2-0` 每次启动即 SIGABRT，栈顶为 `Cannot read /sys/devices/platform/soc/1d84000.ufshc/version`（`android.hardware.health@2.0-service.coral` 的 `LOG(FATAL)`）。`system_server` 的 `BatteryService.onStart` 经 `HealthServiceWrapper.init` 等待该已声明服务，主线程被 watchdog 判定阻塞，约 105 秒后 system_server 被杀、`zygote exited, code 137`。这是 Pixel 固件 health HAL 依赖 UFS 控制器节点的问题，与本次 HWC/VINTF 修复无关，需另开一轮处理（例如由 `TreeFixer` 提供该 sysfs 版本节点）。

### Health HAL Investigation

| ID | Hypothesis | Expected Signal | Evidence |
|----|------------|-----------------|----------|
| S1 | health 服务读取的 UFS 版本节点在 guest 中不存在 | `open/read` 失败 | **CONFIRMED**：镜像 `root/sys` 下只有 `class`、`devices/system`、`power`，没有 `devices/platform` |
| S2 | 权限或 SELinux 阻止读取 | `EACCES`/avc denied | **REJECTED**：guest SELinux 为 `Disabled`，节点本身不存在 |
| S3 | 服务启动方式或 HAL 版本不匹配 | 注册失败、找不到服务 | **REJECTED**：服务正常启动并完成初始化，崩溃发生在读取节点时 |
| S4 | 宿主 sysfs 也没有该节点 | 宿主路径不存在 | **CONFIRMED**：宿主为 Kirin 990（HWLIO），`/sys/devices/platform/soc` 不存在 |
| S5 | coral HealthService 把可选存储健康探测当作致命错误 | `LOG(FATAL)` 后 abort | **CONFIRMED**：二进制的 `device/google/coral/health/HealthService.cpp` 字符串包含该路径与 `Cannot read`，崩溃栈落在 libbase + libc abort |

关键机制：

1. guest 的绝对路径由 `run64.c:150-167` 翻译：`/sys` 优先使用镜像内的伪 sysfs（`<镜像>/sys/...`），文件不存在时回落到宿主真实 `/sys`。该 UFS 节点在镜像里没有，回落后的宿主也没有。
2. `vendor/bin/hw/android.hardware.health@2.0-service.coral` 的字符串包含 `/sys/devices/platform/soc/1d84000.ufshc/version`、`.../health/lifetimeA`、`.../health/lifetimeB`、`.../health/eol` 和 `/sys/block/sda/stat`，`1d84000.ufshc` 是 SM8150（Pixel 4）的 UFS 控制器地址。
3. coral 的 HealthService 把这次读取失败写成 `LOG(FATAL) << "Cannot read " << path`；崩溃记录的 `[sp+248]` 正是这条完整消息，回溯帧为 `libbase.so` → 服务二进制 → `libc` abort（signal 6）。
4. 这是 Pixel 固件的存储健康探测（UFS 寿命/eol），并非健康 HAL 启动所必需；但实现为致命错误，因此在该 guest 环境必然崩溃。
5. 后果链：主清单声明 `android.hardware.health` 2.0 → `BatteryService` 等待该已声明 HAL → 服务每 3 秒重启一次并始终 abort → 主线程超时 → watchdog 杀 system_server → zygote 137。

修复方向（本轮未实施）：在镜像 `root/sys/devices/platform/soc/1d84000.ufshc/` 下提供 `version`、`health/lifetimeA`、`health/lifetimeB`、`health/eol` 及 `/sys/block/sda/stat`，或让引擎跳过该固件 health 服务、改用通用 health 实现。若选择补节点，`version` 的内容需符合 coral 代码的解析预期，否则可能在后续解析处再次 `LOG(FATAL)`。

### Health HAL Fix（方案 2，已实施并验证）

- `Kernel64` 新增 `ownVendorGsiFiles`：A10 的自有 vendor 固件也从 `n64-29-gsi` 层装入 goldfish health 服务的二进制、rc 与两份 `aemu-health` HIDL 库。
- A10 的 `firmwareAside` 增加 `vendor#etc#init#android.hardware.health@2.0-service.coral.rc`：固件的 coral rc 被移入 `system/.aemu-parked`，不再定义服务。
- goldfish rc 的服务名与 coral 相同（都是 `vendor.health-hal-2-0`），因此移出固件 rc 后只剩通用实现；`ownLibDirs` 继续把 `vendor/lib64/aemu-health` 设为该服务的库路径。
- 2026-12-02 22:29 设备验证：
  - `aemu.log`：`android.hardware.health@2.0-service.coral.rc: the firmware's own file is set aside`（22:29:25）；`vendor.health-hal-2-0 started`（22:29:30）。
  - 镜像中同时存在 `android.hardware.health@2.0-service.goldfish` 与 `.coral`，但只有 goldfish 的 rc 生效。
  - `run/vendor.health-hal-2-0.log` 的 mtime 停在 22:18，未新增崩溃段落（此前 coral 每 3 秒一段）。
  - `hwbinderd.log` 记录 `android.hardware.health@2.0::IHealth` 注册成功。
  - guest 系统日志出现 `StartBatteryService`、`HealthServiceWrapper listening to instance default`，BatteryService 不再等待。
  - system_server 继续执行到 `startOtherServices` 的后段，原 105 秒 health 等待被杀的问题消失。

### 新的阻塞点（与 health 无关）

22:31:23 system_server 仍被 watchdog 杀死（zygote 137），阻塞栈为：

```
com.android.server.HardwarePropertiesManagerService.nativeInit(Native Method)
com.android.server.HardwarePropertiesManagerService.<init>(...:65)
com.android.server.SystemServer.startOtherServices(SystemServer.java:1550)
*** WATCHDOG KILLING SYSTEM PROCESS: Blocked in handler on main thread (main)
```

`nativeInit` 调用 `getThermalHalLocked()` → `IThermal::getService()`；thermal 2.0 由保留的固件 fragment 声明，但对应程序 `vendor.thermal-hal-2-0` 因名称不含 `android.hardware.*@x.y` 被 `halWanted` 跳过。已声明的 HAL 永远不注册时，`getService()` 会无限重试，主线程因此超时。该问题在 health 修复前被 BatteryService 更早的阻塞掩盖；需另开一轮处理（移出 thermal fragment，或让该服务按 HAL 名启动）。

### Thermal HAL Fix（方案 2，已实施并验证）

- `Kernel64.manifestFragmentsParked = listOf("android.hardware.thermal")`（仅 A10）：声明“本 guest 没有服务可运行”的 HAL 包。
- `TreeFixer.parkConflictingManifestFragments` 更名为 `parkUnusableManifestFragments`，同时处理两类 fragment：
  - 与引擎主清单同名且 major 版本相交（原逻辑）；
  - 声明了 `manifestFragmentsParked` 中的 HAL（本次新增）。
  fragment 整体移入 `system/.aemu-parked`，其余不冲突声明留在原文件。
- 2026-12-02 22:38 设备验证：
  - `aemu.log`：`android.hardware.thermal@2.0-service.pixel.xml: android.hardware.thermal set aside (no service here runs it)`（22:38:30）。
  - `zygote started`（22:38:43）；之后无 watchdog、无 `zygote exited`，VM 持续存活（PID 27431）。
  - guest 系统日志出现 `System now ready` 与 `Posting BOOT_COMPLETED user #0`——整机完成启动。
  - 仍有非阻塞噪声：`vendor.face-hal-1-0` code 139 重启、个别应用 `BOOT_COMPLETED` 接收超时。

### Biometrics HAL disabled（人脸 / 指纹）

- A10 的 `manifestFragmentsParked` 增加 `android.hardware.biometrics.face` 与 `android.hardware.biometrics.fingerprint`。
- 人脸：`manifest_face.xml` 声明 face 1.0，程序 `vendor.face-hal-1-0` 因没有摄像头/算法硬件而 code 139 循环；fragment 被移入 `.aemu-parked` 后，device manifest 不再声明该 HAL，程序也不再启动。
- 指纹：该 Pixel 4 XL 固件本身没有指纹 HAL——`vendor/bin/hw` 无对应程序、`vendor/etc/init` 无 rc、fragment 与主清单均无 `fingerprint` 声明。列表项作为策略保留，对已有指纹 HAL 的 A10 固件同样生效。
- 2026-12-02 22:45 验证：
  - `aemu.log`：`manifest_face.xml: android.hardware.biometrics.face set aside (no service here runs it)`（22:45:40）。
  - `vendor.face-hal-1-0` 只出现在 `vendor HALs not in the manifest, not started` 列表中，之后的启动列表与崩溃日志都不再出现。
  - guest 日志仍为 `System now ready`、`Posting BOOT_COMPLETED user #0`，VM 持续存活。

### 黑屏 Investigation（启动完成但桌面黑屏）

症状：启动完成后可见状态栏（时间、电池）与底部导航栏，客户机桌面区域纯黑。

- 截图确认：可见的状态栏/导航栏是**宿主手机**的（Huawei 样式、宿主 10:57），不是 guest 的 SystemUI。
- `dumpsys window windows`：只有 4 个窗口（AssistPreviewPanel、DockedStackDivider、Settings 首页、NexusLauncher），全部 `mHasSurface=false`、`mViewVisibility=0x8`、`isOnScreen=false`；没有任何 SystemUI 窗口。`dumpsys window policy` 显示 `showing=true`（KeyguardServiceDelegate）。
- guest 日志：`Process com.android.systemui has crashed too many times: killing!`，PID 6886/6994/7091/7193… 约每 2.4 秒一轮；`Wallpaper service gone`、`binder died for pkg=com.android.systemui`。
- dropbox 崩溃栈（`system_app_crash@…txt`）：

```
java.lang.IllegalArgumentException: sensor cannot be null
  at android.hardware.SystemSensorManager.requestTriggerSensorImpl(SystemSensorManager.java:219)
  at android.hardware.SensorManager.requestTriggerSensor(SensorManager.java:1745)
  at com.android.systemui.util.AsyncSensorManager…(AsyncSensorManager.java:135)
```

- `dumpsys sensorservice`：`No Sensors on the device`（`devInitCheck : 0`），即 guest 框架拿到的传感器列表为空。
- 引擎的 `sensors-hal-1-0` 确实启动并注册（hwbinderd 记录 `android.hardware.sensors@1.0::ISensors/default`）；`/dev/aemu_sensors` 存在，镜像内 `vendor|system/lib64/hw/sensors.default.so` 都是 AEmulator 模块（声明 `AEmulator 3-axis Accelerometer`）。固件的 `vendor.sensors-hal-2-0` 因名称不在 `halWanted` 模式内未启动。
- 实验：`pm disable com.android.systemui/.doze.DozeService` 后重启 SystemUI，崩溃仍以相同栈继续（已恢复 enabled），说明请求 trigger sensor 的不只是 DozeService，而是 SystemUI 内另一处 Pixel 专有路径。
- 因果链：传感器列表为空 → SystemUI 某组件以 null 调用 `requestTriggerSensor` → SystemUI 进程崩溃循环 → 锁屏/状态栏/壁纸窗口都不存在 → guest 画面全黑；Launcher 进程存活但 `STOPPED`，Settings/Launcher 均报 `top resumed state loss timeout`。宿主 VmActivity 的装饰（宿主状态栏/导航栏）仍可见。

修复（已实施并验证）：

列表为空的根因有两处，缺一不可：
1. A10 的 `android.hardware.sensors@1.0-impl.so` 是 Google 的 **MultiHal**：`stat("/vendor/etc/sensors/hals.conf")` 成功后，从该文件逐行读取子 HAL 的绝对路径，`dlopen` 后按 `HAL_MODULE_INFO_SYM_AS_STR` 取符号——其值为 **`"HMI"`**（`hardware/libhardware/include/hardware/hardware.h`，在 impl 二进制里也能找到两处 `HMI` 字符串），不是 `"H"`。镜像里缺少 `hals.conf`，且 64 位 `sensors.default.so` 一度只导出 `H`，MultiHal 的 `sub_hw_modules` 因此为空，`getSensorsList` 返回 0 条。
2. `sensors_hal.c` 需要提供一次性 trigger sensor，否则即使列表非空，`getDefaultSensor(TYPE_SIGNIFICANT_MOTION)` 仍为 null，SystemUI 继续崩溃。

最终改动：
- `native/sensorshal/sensors_hal.c`：保留加速度计，新增 5 个一次性传感器（significant_motion=17、pick_up_gesture=25、wrist_tilt_gesture=26、stationary_detect=29、motion_detect=30），`minDelay=-1`、`maxDelay=0`，flags = `SENSOR_FLAG_WAKE_UP | SENSOR_FLAG_ONE_SHOT_MODE (2<<1)`；`activate` 对 trigger handle 置位 `trigger_mask`，`poll` 消费后清除并回一条事件；`flush` 支持 trigger handle。导出符号改回 `HMI`。
- `app/src/main/assets/engines/n64-29/vendor#etc#sensors#hals.conf`（新增，内容仅 `/vendor/lib64/hw/sensors.default.so`）。
- `app/src/main/assets/engines/n64-29/` 下 `vendor|system#lib64#hw#sensors.default.so` 用 aarch64 构建替换。

验证（`giufmc`，23:41 启动）：
- `dumpsys sensorservice`：`Total 6 h/w sensors`，`android.sensor.significant_motion(17)` 等五条均 `one-shot / wakeUp`。
- 框架实际请求了 trigger sensor：`Recent Sensor events` 出现 `AEmulator Pick-up Gesture` 事件。
- guest `dev/log/system` 中 `sensor cannot be null` 与 `crashed too many times` 计数均为 0。
- `dumpsys window windows`：`StatusBar`、NexusLauncher、Settings 均 `mHasSurface=true / isOnScreen=true`，`mSystemBooted=true mDisplayEnabled=true`；按 HOME 后截图可见日期、Dock 图标、搜索栏与导航栏，黑屏消失。


## Final Evidence Gate

- **Evidence Sources**: adb 设备 `192.168.31.51:5555` 上 pre-fix `eze6ap` 与 post-fix `giufmc` 的 `aemu.log`、`zygote.log`、APEX 目录和原始 APEX ZIP；`giufmc` 的 HWC/SurfaceFlinger hwbinder 事务、引擎与固件 VINTF manifest、四组可回滚 fragment 对照，以及 Android 10 `hwservicemanager`、`libhidl`、VINTF 源码。
- **progress_status**: fixed（APEX、HWC、health、thermal、人脸/指纹 HAL、传感器列表与黑屏均已验证）
- **Hypothesis Conclusions**: A/C/D REJECTED；B/E/H5 CONFIRMED；H1/H2/H3/H4 REJECTED。传感器列表为空：MultiHal 缺少 `hals.conf` + 子 HAL 导出名错误（`H` 而非 `HMI`）CONFIRMED。
- **Primary Conclusion**: CONFIRMED — APEX FIX VERIFIED（API 29 JSON manifest 现参与解包目录命名，Conscrypt/Provider 原始失败已消失）；HWC FIX VERIFIED（引擎 power 1.0 与 Pixel power 1.3 fragment 的重复 major version 使 device VINTF manifest 整体失效，A10 现将冲突 fragment 自动移出，SurfaceFlinger 不再报 `failed to get hwcomposer service`，也不再 code 134）；SENSORS FIX VERIFIED（MultiHal 经 `hals.conf` 加载 `sensors.default.so` 并列出 6 个传感器，SystemUI 不再因 null trigger sensor 崩溃，桌面与状态栏正常绘制）。
- **Remaining Blocker**: 无已知阻塞。
- **Scope & Cleanup**: 本轮实施了 HWC 修复但未宣称整机已开机；原 10 个 vendor fragments 已恢复（power fragment 由新逻辑按设计移入 `.aemu-parked`），临时 manifest/日志与插桩标记已删除；binderd 源码及原始二进制已恢复，最终 Standard Debug APK 构建、安装成功；传感器修复后又重建并安装了 APK，`giufmc` 以新包启动完成验证（guest 保持运行以便复查）。
