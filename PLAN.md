# PLAN：移除 32 位支持（仅保留 N64 / arm64）

> 适用版本：`versionName 0.0.11.19`（versionCode 129）
> 本文中的行号基于当前 HEAD；代码改动后行号会漂移，以符号名为准。

## 1. 目标与非目标

### 目标

1. 只支持 arm64 固件、64 位应用、64 位 recovery。
2. 删除 14 个预编译 `.so`，其中包含全部 6 个无源码库。
3. 删除后**剩余 34 个 `.so` 全部能在本仓库找到源码**。
4. 直接体积收益约 **37.4 MiB**（`.so`）+ 约 **1.2 MiB**（Guest 资产）。

### 非目标

- 不修改 Debug 广播、网络 ADB、VNC 等既有功能。
- 不删除 `assets/engines/n64-*` 内的 32 位 guest 库（约 159 MiB），那是独立的、需要逐内核实测的后续工作。
- 不删除 recovery 仍可能使用的 `engines/common/librecshim.so`、`libaemushim.so`。
- 不重写 `native/` 下已无用的 C 源码，只把它们移出构建流程。

## 2. 现状基线

### 2.1 保留（34 个，全部有源码）

| 文件 | 数量 | 源码 |
|---|---:|---|
| `libaemu64_21..37.so` | 16 | `native/guest64/<tag>/{start.S,run64.c}` |
| `libbinderd64_21..37.so` | 16 | `native/guest64/<tag>/binderd.c` |
| `libaemuhost.so` | 1 | `native/hostjni/hostjni.c` |
| `libaemugl.so` | 1 | `native/glbridge/host.c` |

### 2.2 删除（14 个，约 39,167,072 字节）

| 文件 | 字节 | 唯一用途 |
|---|---:|---|
| `libqemu_senses.so` | 25,522,568 | KK 引擎跑 API < 4 |
| `libqemu_arm.so` | 4,663,728 | N64 跑 32 位 guest 程序 |
| `libqemu_gb.so` | 4,153,864 | `Engine.GB` |
| `libqemu_kk.so` | 4,051,288 | `Engine.KK` 与 32 位 recovery |
| `libglbridge.so` | 173,040 | KK 在 API < 21 的进程内 GL |
| `libglserverd_kk.so` | 171,192 | KK 的 GL 服务端 |
| `libsensesbinderd.so` | 156,176 | API < 4 的 binderd |
| `libbinderd_kk.so` | 89,864 | KK 的 binderd |
| `libbinderd_gb.so` | 89,864 | GB 的 binderd |
| `libglserverd_gb.so` | 57,832 | GB 的 GL 服务端 |
| `libdhdrun_kk.so` | 11,728 | KK 的程序启动器 |
| `libdhdrun_gb.so` | 12,576 | GB 的程序启动器 |
| `libdhdslot.so` | 7,648 | 仅 GB 的 `Slot` |
| `libglbuf.so` | 5,704 | 只被 glserverd 预加载 |

## 3. 实施顺序

必须按 Phase 1 → 2 → 3 → 4 → 5 的顺序做。先删 `.so` 再改代码会让旧镜像在启动时报
`translator ... is not executable`。

建议拆成 6 个可单独审查的提交：

1. `refactor: reject non-arm64 firmware at import`
2. `refactor: collapse Engine to N64`
3. `refactor: drop 32-bit branches in GuestVm/GuestRunner`
4. `refactor: drop 32-bit UI and slot/bridge sources`
5. `build: remove 32-bit native libraries and guest assets`
6. `ci: stop building 32-bit components`

---

## Phase 0：基线验证

1. 确认工作区干净：

   ```powershell
   git status --short
   ```

2. 先构建并安装当前版本，记录基线：

   ```powershell
   .\gradlew :app:assembleStandardDebug
   ```

3. 用一台 arm64 固件完成一次启动，记录：
   - 启动日志中 `engine` 行；
   - `gpuBridge64` 是否生效；
   - 64 位 recovery 是否可进；
   - 安装一个 64 位 APK 成功。

4. 记录待删文件的哈希，便于回滚核对：

   ```powershell
   Get-FileHash app/src/main/jniLibs/arm64-v8a/*.so -Algorithm SHA256 |
     Select-Object Hash, Path
   ```

---

## Phase 1：入口拒绝非 arm64 固件

### 1.1 `importer/Analyzer.kt`

- 在 `abi` 解析完成后（当前 `L52` 起）、返回 `GuestImage` 之前增加校验：

  ```kotlin
  if (abi != "arm64-v8a") throw IOException(
      "This build supports 64-bit ARM firmware only (image ABI: $abi)")
  ```

- 同步删除只服务 32 位固件的逻辑：
  - `L107`：64 位提示保留；非 arm64 的警告改由上面的异常取代。
  - `L111`：`val engine = Engine.forApi(api)` 简化为 `Engine.N64`。
  - `L112-L124`：`engine == Engine.GB || api < 14` 分支删除。
  - `L360`：`if (engine == Engine.KK) "131072" else "131072"` 简化为常量。

### 1.2 `core/GuestImage.kt`

- `L191-L195` 的 `effective()` 改为只返回 N64：

  ```kotlin
  fun effective(): GuestImage = copy(engine = Engine.N64)
  ```

- 删除 `legacyEngine`：`L39`、`L56`、`L97`。
- 删除 `native32`：`L45`、`L57`、`L100`。
- `L230` 的 `Engine.byId(...)` 保留（用于读取旧 JSON），但 `byId` 只返回 N64。

> JSON 解析使用 `optBoolean` / `optString`，旧文件里的多余字段不会导致崩溃。

### 1.3 旧容器处理

`VmActivity.onCreate` 已在 `L171-L173` 调用 `Analyzer.refresh(...).effective()`。
`effective()` 不再回退到 KK 后，非 arm64 镜像会继续走到 `GuestVm` 启动。为给出可读错误，
在 `GuestVm.start` 开头（`L262` 附近）增加：

```kotlin
require(img.abi == "arm64-v8a") {
    "This image (${img.abi}) is not supported: only 64-bit ARM firmware can boot"
}
```

验收：导入 32 位固件时在“Analyzing firmware”阶段直接失败；打开旧的 32 位容器时给出同一句提示。

---

## Phase 2：`Engine` 收敛为 N64

### 2.1 `core/Engine.kt`

- 删除 `GB`（`L21-L29`）和 `KK`（`L30-L38`）枚举项。
- `N64` 保留。
- `qemu`、`binderd`、`glserverd`、`runner`、`guestGles` 五个字段可以保留为空串，
  也可以整体删除；建议保留，减少调用点改动。
- `forApi`、`byId` 均返回 `N64`：

  ```kotlin
  fun forApi(api: Int): Engine = N64
  fun byId(id: String?): Engine = N64
  ```

### 2.2 `core/GuestRunner.kt`

| 位置 | 改动 |
|---|---|
| `L35` | 保留 `val engine` |
| `L37-L45` | `qemu` 只返回 `paths.nativeBin(kernel.runner)`；删除 SENSES 条件 |
| `L46` | `runner` 可删除 |
| `L47-L90` | `cmdline` 简化为 `listOf(qemu.absolutePath, prog) + argv`；删除 `runner`、`native32`、`-L/-0`、`-cpu arm926`、SENSES strace 分支 |
| `L133` | 删除 `AEMU64_QEMU` 设置 |
| `L135-L139` | 删除 `gpuBridge32` / `DHD_GL` 环境变量块 |
| `L155-L...` | `env()` 直接返回 `env64(extra)`；删除 32 位 `DHD_ENV_*` 分支 |

验收：`grep -n "Engine.KK\|Engine.GB\|native32\|libqemu_arm" app/src/main/java` 无结果。

---

## Phase 3：`GuestVm` 分支清理

按当前行号逐项处理（同一提交内完成）：

| 位置 | 现状 | 改动 |
|---|---|---|
| `L74` | `surface` setter 有 KK/GB 分支 | 只保留 `engine == N64 && kernel.gpuBridge64 -> GlHost.surface(v)` |
| `L133` | `dns` 判断 `img.engine == N64` | 简化为 `Kernel64.forApi(img.api).dnsLayoutProbe` |
| `L169-L170` | 32 位 recovery 用 `Engine.KK.qemu` | 改为 `val qemu = paths.nativeBin(kernel.runner)`；`!is64 -> error("only 64-bit recovery is supported")` |
| `L199-L203` | recovery 命令行三条分支 | 只保留 `is64` 一条 |
| `L264-L266` | `engine == N64` 条件日志 | 保留 N64 日志，删除三元分支 |
| `L316` | `ro.kernel.qemu` 区分 GB/api<4 | 固定 `"1"` |
| `L343` | `ro.kernel.qemu.gles` 含 `engine == GB` | 改为 `if (s.gpu && s.hwui) "1" else "0"` |
| `L360` | N64 SwiftShader 分支 | 保留 |
| `L369-L382` | N64 分支 + KK `glopen` 分支 | 删除 `L378-L382` 整段 |
| `L399` | `ro.aemu.host` 二选一 | 固定 `"native"` |
| `L414` | `!(engine == KK && img.api < 14)` | 简化为 `if (s.jit) "int:jit" else "int:fast"` |
| `L454` | `engine != Engine.N64` | 删除该条件（恒为 false） |
| `L619` | `GuestLmk(..., engine == KK && img.api < 14)` | 末参数固定 `false` |
| `L694-L728` | 多处 `engine == N64` / `engine != GB` | 删除 `engine != GB`，其余条件保留 |
| `L743-L768` | `startBinder` 三个分支 | 只保留 `Engine.N64` 分支，删除 KK 与 GB（含 `Slot.start`） |
| `L771-L809` | `glUp` 三个分支 | 只保留 `Engine.N64`；删除 `gpuBridge32` spawn（依赖 `n64Has32`） |
| `L812-L817` | `glServerEnv()` 只服务 glserverd | 整个函数删除 |
| `L822-L823` | `n64Has32` | 删除 |
| `L825` | `glInApp` | 删除（KK 专用） |
| `L1275-L1290` | 从 `engines/kk` 安装 audio_policy | 整段删除 |
| `L20` | “Native arm64 engine” 注释 | 保留 |

同时把 `engineFiles`（`L820`）保留，N64 仍用它判断内核自带文件。

验收：编译通过；启动 arm64 固件日志中不再出现 `engine qemu`、`binderd (:binder service)`、
`GPU bridge running in-app` 等 32 位分支文案。

---

## Phase 4：UI 与残留源码

### 4.1 调用点

| 文件 | 位置 | 改动 |
|---|---|---|
| `ui/VmActivity.kt` | `L187` | 删除 `Engine.GB -> 480x800`，固定用 `settings.width/height` |
| `ui/VmActivity.kt` | `L203-L209` | 删除 `useBridge`；`direct` 只保留 N64 条件；`guest.passthrough = false` |
| `ui/VmActivity.kt` | `L698` | 删除 `vm.glInApp` / `GlBridge.frames()`，帧数只用 `guest.rings` |
| `ui/SettingsSheet.kt` | `L70-L71` | 删除 `legacyEngine` 固定 2.x 分辨率分支 |
| `ui/SettingsSheet.kt` | `L103` | 删除“旧版引擎”开关 |
| `ui/SettingsSheet.kt` | `L104-L109` | 删除 `native32` 开关与 `has32` |
| `ui/MainActivity.kt` | `L317-L322` | 删除 `ExecutionChoiceDialog` 及其调用 |
| `ui/MainActivity.kt` | `L361-L368` | 删除 `has32` 与 `native32` 预设赋值 |
| `ui/MainActivity.kt` | `L464-L471` | 删除 `native32` 勾选项 |
| `ui/LibraryModel.kt` | `L146` | 删除 `native32` 写入 |
| `core/CrashDigest.kt` | `L94` | 保留（`effective()` 现在恒为 N64） |

### 4.2 删除不再被引用的源码

```powershell
git rm app/src/main/java/dev/lk/dhd/BinderSlot.java
git rm app/src/main/java/dev/lk/dhd/GlSlot.java
git rm app/src/main/java/dev/lk/dhd/Slot.java
git rm app/src/main/java/dev/lk/m7sense/GlBridge.java
```

确认 `dev/lk/dhd`、`dev/lk/m7sense` 目录已空后删除目录。

### 4.3 字符串资源

删除以下键（`values/strings.xml` 及各语言）：

- `vs_legacy`、`vs_legacy_sub`
- `vs_native32`、`vs_native32_sub`、`vs_native32_unsupported`
- `vs_fixed_2x`

验收：`./gradlew :app:assembleStandardDebug` 无未使用符号错误（项目已设 `lint.abortOnError=false`，
但 Kotlin 编译必须通过）。

---

## Phase 5：删除 14 个 `.so`

代码改完并编译通过后再执行：

```powershell
$libs = @(
  'libqemu_senses.so','libqemu_arm.so','libqemu_gb.so','libqemu_kk.so',
  'libglbridge.so','libglserverd_kk.so','libglserverd_gb.so',
  'libsensesbinderd.so','libbinderd_kk.so','libbinderd_gb.so',
  'libdhdrun_kk.so','libdhdrun_gb.so','libdhdslot.so','libglbuf.so'
)
foreach ($l in $libs) { git rm "app/src/main/jniLibs/arm64-v8a/$l" }
```

验收：

```powershell
(Get-ChildItem app/src/main/jniLibs/arm64-v8a -Filter *.so).Count   # 应为 34
```

---

## Phase 6：Guest 资产

### 6.1 必须保留

| 文件 | 原因 |
|---|---|
| `assets/engines/kk/aemu-stubs.jar` | N64 的 `TreeFixer` 在 `L766-L774` 读取它 |
| `assets/engines/common/camera.default64.so` | `TreeFixer` `L966-L978` 的 64 位回退 |
| `assets/engines/common/librecshim.so` | `RecoveryImage.prepare` `L77-L82` 预加载 |
| `assets/engines/common/libaemushim.so` | 同上，且 `GuestVm` recovery 环境 `L210` 引用 |

> 不要直接 `git rm -r assets/engines/kk`，会误删 `aemu-stubs.jar`。

### 6.2 可删除

```powershell
git rm -r app/src/main/assets/engines/gb
git rm -r app/src/main/assets/engines/senses
Get-ChildItem app/src/main/assets/engines/kk -File |
  Where-Object { $_.Name -ne 'aemu-stubs.jar' } |
  ForEach-Object { git rm $_.FullName }
git rm app/src/main/assets/engines/common/camera.default.so
git rm app/src/main/assets/engines/common/lights.default.so
git rm app/src/main/assets/engines/common/sensors.default.so
git rm app/src/main/assets/engines/common/aemu_true.so
git rm app/src/main/assets/engines/common/libcamera.none.so
```

`TreeFixer` 的 `@` 资产列表（`L924-L927`）在文件缺失时会走 `onFailure` 记一行
`missing from engine set`，不中断启动。若不想保留这条日志，把 `camera.default.so`、
`lights.default.so`、`sensors.default.so` 从该列表移除。

### 6.3 暂不处理

`assets/engines/n64-*` 下 124 个 `*#lib#*` 文件（约 159 MiB）不在本计划内。
它们可能被 32 位厂商服务加载，需要逐内核验证后再决定。

---

## Phase 7：构建脚本与 CI

### 7.1 `native/build_all.py`

| 位置 | 改动 |
|---|---|
| `L51` 起的默认流程 | 32 位 guest 组件（ashmem/lights/sensors/camera/audio/apwrap/glsplit）整体移到 `--legacy` 分支，默认不执行 |
| `L234` | 删除 `sh_in("glbridge", "build32.sh")` |
| `L220` | 从组件列表删除 `glbuf` |
| `L258-L263` | 删除 `libsensesbinderd.so` 构建 |
| `L101-L110` | 删除向 `gb/` 写 `libashmemshim.so` 的逻辑 |

保留 `native/glbuf`、`native/sensesbinderd`、`native/guestshim` 等源码目录，仅移出构建流程，
便于以后恢复。

### 7.2 `.github/workflows/release.yml`

| 位置 | 改动 |
|---|---|
| `L74-L80` | 删除 `audio.primary.v1.so` 重建（`engines/kk` 仅剩 jar） |
| `L83-L88` | 删除 `libsensesbinderd.so` 重建 |
| `L66-L73` | 可保留 `libaemushim.so` 重建（recovery 仍引用） |
| `L90-L94` | `python3 native/build_all.py --all` 改为默认流程（不带 `--legacy`） |

### 7.3 `app/build.gradle.kts`

无需改动。`packEngines`（`L23-L41`）会自动只打包剩余资产；
`noCompress` 与 `jniLibs.useLegacyPackaging` 保持原样。

---

## Phase 8：验证矩阵

| # | 场景 | 期望 |
|---|---|---|
| 1 | `.\gradlew :app:assembleStandardDebug` | 编译通过 |
| 2 | 导入 arm64 固件 | 成功，正常启动到桌面 |
| 3 | 导入 32 位固件 | 在 Analyze 阶段失败，提示仅支持 64 位 |
| 4 | 打开旧的 32 位容器 | 明确错误，不崩溃 |
| 5 | 64 位 recovery | 可进入，输入/挂载正常 |
| 6 | 32 位 recovery | 明确提示不支持 |
| 7 | `gpuBridge64` | 日志出现 GPU bridge，画面正常 |
| 8 | 安装 64 位 APK | 成功 |
| 9 | 安装 32 位 APK | `INSTALL_FAILED_NO_MATCHING_ABIS` |
| 10 | 日志检查 | 不出现 `translator`、`not executable`、`in-app GPU bridge` |
| 11 | `dumpsys`/`getprop` ABI | `ro.zygote=zygote64`，`abilist32` 为空 |
| 12 | APK 内容 | `lib/arm64-v8a` 下 34 个 `.so`，无 14 个已删文件 |
| 13 | 体积 | 相比基线减少约 38.6 MiB |
| 14 | 回归 | ADB、VNC、截图、安装、网络代理照常 |

日志检查命令：

```powershell
Select-String -Path app/build/outputs/logs/*.txt -Pattern 'not executable|libqemu_|glbridge|glserverd'
```

---

## 9. 回滚

1. 代码回滚：`git revert <merge-commit>`。
2. 二进制回滚：`git checkout HEAD~1 -- app/src/main/jniLibs/arm64-v8a`。
3. 资产回滚：`git checkout HEAD~1 -- app/src/main/assets/engines`。
4. 旧容器无需迁移：设置 JSON 中的 `legacyEngine`、`native32` 被移除后按默认值读取。

回滚后必须重新执行 Phase 0 的基线启动，确认旧的 32 位路径恢复。

---

## 10. 风险与缓解

| 风险 | 影响 | 缓解 |
|---|---|---|
| arm64 固件内含 32 位厂商守护进程 | 无法启动 | 明确不支持；文档标注；导入时无法静态判断，只能运行时提示 |
| 32 位 recovery | 无法进入 | `doRecovery` 提前报错，避免误以为镜像损坏 |
| 旧容器 | 打不开 | 库列表标记为“不支持的镜像”，保留数据不删除 |
| 误删 `kk/aemu-stubs.jar` | N64 缺 Java stub，蓝牙/网络/vold 异常 | 删除脚本显式排除；提交前 `git status` 核对 |
| `TreeFixer` 资产缺失日志 | 日志噪音 | 清理 `@` 列表或保留 |
| `native32` 移除不彻底 | 仍可能出现 32 位进程 | 用 `grep -rn "native32\|hasAArch32" app/src/main/java` 收尾 |

---

## 11. 验收标准

- [ ] `Engine` 只剩 `N64`，`forApi`/`byId` 不再返回其他值。
- [ ] 全仓库无 `Engine.KK`、`Engine.GB` 引用。
- [ ] 全仓库无 `native32`、`legacyEngine` 引用。
- [ ] `dev/lk/dhd`、`dev/lk/m7sense/GlBridge.java` 已删除。
- [ ] `jniLibs/arm64-v8a` 恰好 34 个 `.so`。
- [ ] 34 个 `.so` 都能在 `native/` 找到对应源码或构建脚本。
- [ ] `engines/gb`、`engines/senses` 已删除；`engines/kk` 只剩 `aemu-stubs.jar`。
- [ ] `build_all.py` 默认流程不再生成 32 位产物。
- [ ] CI 不再构建 `libsensesbinderd.so`。
- [ ] 验证矩阵 1–14 全部通过。
- [ ] APK 体积相比基线减少约 38.6 MiB。

---

## 12. 后续可选工作（不在本计划）

1. 逐内核评估删除 `n64-*` 下的 32 位 `#lib#` 资产（潜在 159 MiB）。
2. 评估把 `engines/kk/aemu-stubs.jar` 移到 `engines/common/`，去掉对 `kk` 目录名的依赖。
3. 若未来只保留少数内核，可进一步裁剪 `native/guest64` 的 tag 集合。
