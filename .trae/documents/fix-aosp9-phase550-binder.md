# 修复 AOSP 9 phase 550 Binder 通道故障

## Context

当前镜像 `2w39md`（AOSP 9 / API 28 / arm64）最近一次启动中，宿主 `binderd` 在 22:16:23 以 139 退出。随后 `system_server` 在 `UsbService$Lifecycle.onBootPhase(550)` 中经 `UsbAlsaManager.systemReady()` 查询服务，因 `BinderProxy.transactNative()` 抛出 `Bad file descriptor`，最终 Zygote 退出、启动失败。`UsbService` 是故障暴露点，不能通过跳过 phase 550 或伪造服务规避。

旧版 `native/sensesbinderd/sensesbinderd.c` 曾修复同批次 epoll 事件访问已释放线程的问题，但当前 [binderd.c](file:///d:/vmshare/trae/AEmulator-CE/native/guest64/28/binderd.c) 主循环在每次 `on_message()` 后立即 `break` 并重新等待，旧 UAF 序列在当前代码不可达。因此必须先取得本次宿主 binderd 的崩溃 PC，再实施对应的最小修复。

## 实施方案

### 1. 固定 A/B 基线

- 保持镜像、启动设置、`libaemu64_28.so`、`bclient.c` 和 `libqemu_arm.so` 不变；本轮只允许 API 28 的 binderd 源码及其二进制变化。
- 记录本地和设备的 `libbinderd64_28.so` 哈希，保留故障启动的 host log、guest system/crash log 与 binderd 日志。
- 保留用户现有的 `32PLAN.md`、`memory.md` 和其他调试文件，不覆盖、不混入修改。

### 2. 用临时诊断确认 binderd 崩溃点

在 [native/guest64/28/binderd.c](file:///d:/vmshare/trae/AEmulator-CE/native/guest64/28/binderd.c) 临时加入最小诊断：

- SIGSEGV `SA_SIGINFO` 处理器，输出故障地址、PC、LR 和必要的加载基址，随后恢复默认处理并重新触发信号。
- 在 `on_message()`、`proc_release()`、`thread_release()` 记录进程/线程/FD 生命周期；若 PC 指向事务路径，再补充 `do_txn()`、`deliver()` 的对象标识。
- 使用保留符号和帧指针的 API 28 binderd 单目标构建，避免重编无关引擎资产；用 NDK 工具将 PC 符号化。

以相同镜像冷启动复现。只有“崩溃 PC + 对象生命周期记录”形成闭环后才确定补丁；若诊断版不能复现，则不能仅凭后续能启动宣称修复。

### 3. 修复实际崩溃点

- 按证据修改实际越界、重复释放或生命周期错误，保持 Binder 协议、32/64 位共用 ABI、FD 传递和服务注册语义不变。
- 若证据明确指向已释放的 `struct thread`，采用“退出进程链表后暂存，当前 epoll 批次不再使用后统一释放”的延迟回收，并让消息入口忽略已退休线程；保留现有每事件 `break`，不引入永久泄漏。
- 若 PC 指向 `proc_release()` 的 node/ref 清理、`txn_free()`、`deliver()` 或其他路径，则只修复对应对象，不套用 thread UAF 补丁。
- 不修改 `UsbService`，不增加 binderd 自动重启。重启会丢失节点、引用、context manager 和事务状态，不能恢复既有客户端。
- 本轮只改 API 28；其他 API 版本待该修复经设备验证后另行同步，避免同时改变全部已验证引擎。

### 4. 生成无插桩正式构建

- 删除临时崩溃处理器和生命周期跟踪，恢复 `-O2` 与 strip。
- 仅重建 `app/src/main/jniLibs/arm64-v8a/libbinderd64_28.so`，再运行 `gradlew.bat assembleStandardDebug` 并安装到测试设备。
- 核对最终源码 diff、二进制哈希和设备安装结果，确保临时探针及调试标记全部清理。

## 验证

1. **启动闭环**：正式修复版至少进行 3 次相同条件冷启动；每次均越过 phase 550，未出现 binderd/hwbinderd/vndbinderd 异常退出，日志出现 `★ system booted in …`，且 `sys.boot_completed=1` 或该镜像对应的 `dev.bootcomplete=1`。
2. **原暴露点**：完成启动后执行 `service check usb`、`service check audio` 和 `service list`，结果正常，无 `Bad file descriptor`、`Connection refused` 或空服务表；servicemanager PID 保持稳定。
3. **32/64 位回归**：检查 `audioserver`、`mediaserver`、`drmserver`、`mediadrm`、`mediacodec`、`cameraserver` PID 稳定；执行 media/audio/DRM/camera 的 `dumpsys` 查询。AudioFlinger dump 连续至少 5 次正常返回，无超时、无新增 `unsupported binder ioctl`，并保持此前 FD 泄漏修复不退化。
4. **构建检查**：`assembleStandardDebug` 成功；最终 `git diff --check` 无错误。Debug APK 仅用于本机验证，不对外分发。

## 预期关键文件

- `native/guest64/28/binderd.c`：临时诊断及经证据确认的最小正式修复。
- `app/src/main/jniLibs/arm64-v8a/libbinderd64_28.so`：由 API 28 单目标构建更新的二进制。
- `native/guest64/build.sh`、`app/src/main/java/app/aemu/core/GuestVm.kt`：仅复用现有构建参数和启动/日志机制，原则上不修改。
