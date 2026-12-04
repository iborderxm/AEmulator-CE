# Debug Session: alook-install-aosp7
- **Status**: [RESOLVED]
- **progress_status**: done
- **Issue**: Alook 9.0 APK fails to install on the Android 7.1.1 image `tbjquz` (API 25).
- **Evidence Source**: `pm install` stdout through the guest shell (`run/shell.out`), `aapt dump badging`, `apksigner verify`, guest `ls`/`pm path`
- **Debug Server**: not used (existing local sink was sufficient)

## Reproduction Steps
1. Boot image `tbjquz` (vine-rom-7.1.1.zip, API 25).
2. Stage the APK in the shared card folder (`/storage/emulated/0/AEmulatorCE/... (tbjquz)/aemu-install.apk`).
3. Run the same command the in-app installer runs: `pm install -r /storage/sdcard/aemu-install.apk`.
4. Observe `Error: failed to write; /storage/sdcard/aemu-install.apk (No such file or directory)`.
5. Run `pm install -r /mnt/sdcard/aemu-install.apk` against the identical file: `Success`.

## APK facts (static)
- `package: com.alook.browser`, version 9.0, `minSdkVersion=23`, `targetSdkVersion=31`
- native code: `arm64-v8a` only
- signatures: v1 + v2 (both verify)
- size: 62,569,984 bytes

## Hypotheses & Verification
| ID | Hypothesis | Conclusion | Evidence |
|----|------------|------------|----------|
| H1 | APK minSdk > 25 (`INSTALL_FAILED_OLDER_SDK`) | REJECTED | badging shows minSdk 23; install from `/mnt/sdcard` returned `Success` |
| H2 | ABI mismatch / 32-bit-only libs | REJECTED | only arm64-v8a; install succeeded, `primaryCpuAbi` resolved |
| H3 | Signature/manifest incompatibility | REJECTED | v1+v2 signatures verify; same APK installs |
| H4 | Install source path unreadable inside the guest | CONFIRMED | `/storage/sdcard` is an empty placeholder; `/mnt/sdcard` install succeeds |
| H5 | installd/ART dexopt failure | REJECTED | the same APK dexopts and installs normally |

## Root cause
`Analyzer` stores the primary non-emulated volume of the firmware's `storage_list` as `image.json.sdcardPath`; for this 7.1 ROM that is the vold block mount `/storage/sdcard`. The native runner only redirects a fixed list of guest paths to the shared folder
(`/mnt/sdcard`, `/sdcard`, `/storage/emulated/0`, `/storage/emulated/legacy`, `/storage/self/primary`,
`/mnt/user/0/primary`, `/mnt/shell/emulated/0`, `/storage/sdcard0` — see `native/guest64/25/run64.c:171`).
`/storage/sdcard` therefore falls through to the empty placeholder directory created by `Sdcard.setup`, so the
in-app installer's `pm install -r ${img.sdcardPath}/aemu-install.apk` opened a non-existent file.

## Fix
- `app/src/main/java/app/aemu/core/Sdcard.kt`: added `const val GUEST_PATH = "/mnt/sdcard"` (the path every engine
  redirects to the shared folder).
- `app/src/main/java/app/aemu/ui/VmActivity.kt`: the APK install and the screenshot/recording media-scanner
  broadcasts now use `Sdcard.GUEST_PATH` instead of `img.sdcardPath`.

## Post-fix verification (after `assembleStandardDebug` + install)
- `pm uninstall alook.browser` → `Success`
- `pm install -r /mnt/sdcard/aemu-install.apk` → `Success`
- `pm path alook.browser` → `package:/data/app/alook.browser-1/base.apk`
- The old path still fails as expected: `Error: failed to write; /storage/sdcard/aemu-install.apk (No such file or directory)`

No instrumentation was added to the app; all evidence came from the existing guest shell sink, so there is nothing
to clean up.

## Runtime follow-up: can Alook start and reach Baidu?
- Launch: ActivityManager starts `alook.browser/.LauncherActivity` → `.BrowserActivity`; the window appears and then
  reports `WIN DEATH`.
- Crash (`files/images/tbjquz/run/zygote.log`): `aemu64: fatal signal 6 in /system/bin/app_process [RenderThread]`,
  abort in libc, backtrace frames inside `/data/app/alook.browser-1/lib/arm64/libxwalkcore.so` (Alook ships the
  XWalk/Chromium runtime). The same signature is recorded at 15:54:39, so it reproduces across boots.
- Network is fine: guest `ping -c 2 www.baidu.com` → 157.148.69.151, 31 ms, 0% loss. The bundled
  `org.chromium.webview_shell` loading `http://www.baidu.com` follows the redirect to
  `https://m.baidu.com/?from=...`, so app-level HTTP works.
- Rendering is not: the WebView page area stays white for Baidu and for plain-HTTP `neverssl.com`, and no
  `sandboxed_process` renderer appears next to the WebView process.
- Conclusion: Alook cannot be used on this image — its XWalk renderer aborts during startup. The failure is in the
  guest's Chromium graphics path, not in the APK compatibility, the install path, or the network.

## Engine-side GL/EGL follow-up
- Guest setup: the EGL driver is always SwiftShader — `system/lib64/egl/libEGL_emulation.so -> libEGL_swiftshader.so`.
  The bridge replaces GLES only (`libGLES_emulation.so` is a copy of `libGLES_aemu.so`), with
  `ro.hardware.egl=aemu`, `qemu.gles=1`, `ro.opengles.version=196609` and host GPU `Mali-G76 … ES 3.1 to the guest`.
- `glmode`/`debug.aemu.gl` only routes *contexts* (0 none, 1 programs, 2 programs + toolkit, 3 everything); it does
  not change where the EGL display comes from. Alook reproduced with 0, 1 and 2.
- Alook's XWalk forks a child from the browser process (`ps`: PPID = app, same command line, heap dump shows
  `--abi-list=arm64-v8a`). That child logs `libEGL validate_display:99 error 3008 (EGL_BAD_DISPLAY)`; the browser
  then aborts (signal 6, confirmed by Alook's crashsdk `RESWORB0KOOLA.signal`), with the main thread inside
  `NavigationControllerImpl_loadUrl`.
- Control probe (`/data/local/tmp/eglprobe`, removed afterwards): `dlopen(libEGL_swiftshader.so)` +
  `eglGetDisplay(0)` + `eglInitialize` succeed in both the parent and a `fork()` child, so SwiftShader itself is not
  the fork-unsafe part; the failing path is Chromium reaching EGL through the framework loader in a forked child.
- Fennec works: its `:gpu` process is a fresh process and gets a bridged GLES 3 context (`a GLES 3 context on the
  phone's GPU (6), thread Renderer`).
- Candidate fix (engine): provide a bridge EGL driver (replace `libEGL_emulation.so` with a `libEGL_aemu.so` built
  on the same host-renderer protocol), so display/config/context all come from the host and each child process opens
  its own connection. Medium-sized change; not implemented yet.

## Correction (2026-12-03): the EGL/fork hypothesis was wrong — real root cause is ashmem

The "Engine-side GL/EGL follow-up" conclusion above is **incorrect**. On-device probes disproved it, and the crash
was fixed by changing N64's ashmem emulation, not EGL.

### Evidence that EGL/fork is not the problem
Three arm64 probe binaries were compiled with the NDK clang, pushed to the guest, and run as guest root via the
`app.aemu.SHELL` broadcast:
1. **Pure framework EGL (no bridge), single-threaded:** the forked child's inherited `EGLDisplay` validates;
   `eglGetDisplay`/`eglInitialize` return `0x3000` (EGL_SUCCESS).
2. **Bridge loaded:** create + makeCurrent a GLES2 context and call `glClear` before forking; the child reaches the
   bridge (`fork to pid …: bridge connection + display reset`) and `eglCreateContext`/`eglMakeCurrent` succeed.
3. **Multi-threaded:** a second thread spins on `glClear`/`glFlush` while the main thread forks; the child's EGL still
   returns `0x3000`.

So `validate_display:99 EGL_BAD_DISPLAY` in the main log is a secondary, tolerated hiccup — it is **not** what aborts
the process.

### The real fatal (from `run/zygote.log`)
```
aemu64: fatal signal 6 in /system/bin/app_process [RenderThread]
[ERROR:platform_shared_memory_region_android.cc(190)] Ashmem region has a wrong protection mask: it is not read-only but it should be
[FATAL:platform_shared_memory_region_android.cc(54)] Check failed: CheckPlatformHandlePermissionsCorrespondToMode(fd.get(), mode, size).
```
All backtrace frames are in `libxwalkcore.so`. Chromium's check calls
`SharedMemoryRegionGetProtectionFlags(fd)` — which is `return ioctl(fd, ASHMEM_GET_PROT_MASK)` — and aborts when a
read-only region still reports `PROT_WRITE`.

### Root cause: N64 ashmem ioctl emulation
In `native/guest64/*/run64.c`, `ashmem_ioctl`:
- `case 5` (`ASHMEM_SET_PROT_MASK`) is a **no-op** — returns 0 without tracking or enforcing the mask.
- `case 6` (`ASHMEM_GET_PROT_MASK`) **hardcodes `return 7`** (PROT_READ|WRITE|EXEC) and never writes the user pointer.

A guest probe confirmed: `GET_PROT_MASK` returns 7 both before and after `SET_PROT_MASK(PROT_READ)`, so every region
reports writable → Chromium's read-only check always fails → `LOG(FATAL)`.

This buggy implementation existed in **7 variants**: 21, 22, 24, 25, 26, 27, 28. Variants 23 and 29–37 already used a
correct memfd-seal implementation (`F_ADD_SEALS`/`F_GET_SEALS` with `F_SEAL_FUTURE_WRITE`, creating the memfd with
`MFD_ALLOW_SEALING`). The seal lives on the memfd inode (kernel state), so it survives browser→renderer fd transfer
across processes — a per-process in-memory table would not.
(注：以上变体编号指本次调试时的引擎集合。2026-12-04 的 Android 7.0-only 清理（`OLD_VERSION_DEL.md`）已删除
n64-21/22/23 引擎资产，当前仓库中实际存在且曾带此缺陷的实现只剩 n64-24–28，正确的 memfd-seal 实现在 n64-29–37。)

### Fix
Ported the seal-based implementation (variants 29+，即已有的正确实现) to the buggy variants ——当时为 21、22、24–28
共 7 个（23 本就正确；清理后仅 24–28 随包分发）：
- `openat("/dev/ashmem")` → `memfd_create("aemu-ashmem", flags | MFD_ALLOW_SEALING)`.
- `SET_PROT_MASK` without `PROT_WRITE` → `fcntl(fd, F_ADD_SEALS, F_SEAL_FUTURE_WRITE)`.
- `GET_PROT_MASK` → `fcntl(fd, F_GET_SEALS)`; return `5` (no `PROT_WRITE`) if sealed, else `7`.

Guest probe after the fix: `GET_PROT_MASK` returns `5` after `SET_PROT_MASK(PROT_READ)` and `7` for a fresh region —
exactly what Chromium's check expects.

### Verification (image `tbjquz`, API 25)
Rebuilt `libaemu64_25.so` (and all 16 variants then in the repo — 清理前含 21/22/23；现在的基础变体集为
24–37 共 13 个，无 32，由 `Kernel64.forApi(32)` 映射到 31), `assembleStandardDebug`, reinstalled, booted. Alook 9.0 launches and
XWalk initializes cleanly (`JNI_OnLoad RegisterMainDexNatives Success`, `CreateUserPrefServiceIfNecessary`,
`PopulateWebPreferences`). `run/zygote.log` has **zero** new `platform_shared_memory_region` / `fatal signal 6`
entries. A screenshot confirms the home page fully paints (search bar, six colored quick-link icons, bottom nav bar) —
previously the RenderThread aborted at startup.

Also cleaned up: the diagnostic `LOG` lines added to `native/glbridge/guest.c` for the (disproven) EGL hypothesis
(`fork_check+`, `fork_install`, `fork to pid`) were removed; the fork-detection and `pthread_atfork` reset machinery
was kept as defense-in-depth. `libGLES_aemu.so` was rebuilt for all 15 egl tags.

### Follow-up (2026-12-04): aosp9 (API 28) still crashed — `st_dev` was the missing piece

API 25 / 27 images worked, but the same Alook 9.0 APK aborted on image `q9c9rx` (API 28) with the identical
`platform_shared_memory_region_android.cc(190)/(54)` ashmem mask CHECK. The seal-based runner code was already
identical in 25 and 28, so the difference is Chromium's own `ashmem_device_is_supported()` (disassembled from
Alook's `lib/arm64-v8a/libxwalkcore.so`, function at `0x221a178`):

- SDK < 28 → returns "supported" unconditionally → `ashmem_get_prot_region()` uses
  `ioctl(fd, ASHMEM_GET_PROT_MASK=0x7706)`, which the runner emulates via `F_GET_SEALS` → returns 5 → check passes.
- SDK >= 28 → calls `stat("/dev/ashmem")` and `fstat(fd)`; requires `S_IFCHR` **and non-zero `st_dev` equal for
  both** (Chromium compares `st_dev`). Otherwise it returns "unsupported" and `ashmem_get_prot_region()` falls
  back to an `mmap(NULL, pagesize, PROT_READ|PROT_WRITE, MAP_PRIVATE, fd, 0)` probe: failure ⇒ `PROT_READ`,
  success ⇒ `PROT_READ|PROT_WRITE`. Our `/dev/ashmem` regions are memfds, where a writable MAP_PRIVATE mapping
  always succeeds ⇒ region judged writable ⇒ "not read-only but it should be" ⇒ CHECK abort.
  (Probe evidence: with `st_dev=0`, guest issued **zero** `0x7706` ioctls and **zero** seal fcntls; the fallback
  mmap probe never returned "read-only".)

The runner already faked `stat("/dev/ashmem")` and `fstat(ashmem fd)` as `S_IFCHR|0666`, but left `st_dev = 0`.
Variants 29–37 already carried the correct fix (`st->st_dev = 6` on both fakes, comment "Chromium compares
st_dev"); **variant 28 was the only SDK>=28 build that missed it** — exactly the SDK boundary where the check
switches. Fix: port the same two `st_dev = 6` lines to `native/guest64/28/run64.c` and rebuild only
`libaemu64_28.so` (the 29+ tag set needs no change; 24–27 are unaffected because SDK < 28 takes the ioctl path).

Verification (image `q9c9rx`, API 28): after the fix the guest issues `0x7706` GET_PROT_MASK ioctls again,
`run/zygote.log` has zero `FATAL` / `fatal signal` entries, and a screenshot shows Baidu's home page fully
painted in Alook. Temporary ioctl/fcntl/mmap probes used for diagnosis were removed before the final build.

### Remaining (unrelated to this crash)
`org.chromium.webview_shell` no longer crashes (its ashmem FATAL is gone too), but its page content is still white.
That is a separate rendering issue in the system WebView (Chromium 55), not the ashmem crash fixed here — left for a
future investigation.


