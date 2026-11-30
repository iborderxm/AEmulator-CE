# Debug Session: mediacodec-vndbinder-abort
- **Status**: [CLOSED]
- **progress_status**: verified
- **Issue**: On AOSP9/API 28, the 32-bit mediacodec process opens /dev/vndbinder through qemu-arm and enters g_vndbsock, then aborts with SIGABRT (exit 134).
- **Project Root**: d:\vmshare\trae\AEmulator-CE
- **Evidence Source**: existing guest per-service stderr logs, especially run/mediacodec.log; targeted native instrumentation only if the existing assertion is insufficient
- **Evidence Directory**: C:\Users\iborder\AppData\Local\Temp\trae-mediacodec-vndbinder-abort
- **NDJSON Path**: C:\Users\iborder\AppData\Local\Temp\trae-mediacodec-vndbinder-abort\trae-debug-log-mediacodec-vndbinder-abort.ndjson
- **Environment Path**: C:\Users\iborder\AppData\Local\Temp\trae-mediacodec-vndbinder-abort\mediacodec-vndbinder-abort.env

## Reproduction Steps
1. Boot AOSP9 GSI image 2w39md (API 28) with the qemu-arm 32-bit service path enabled.
2. Observe the mediacodec process and its run/mediacodec.log.
3. Confirm the existing /dev/vndbinder and binder_open -> g_vndbsock probes, then capture the last assertion/fatal line and process state before exit 134.

## Hypotheses & Verification
| ID | Hypothesis | Evidence Required | Conclusion |
|----|------------|-------------------|------------|
| A | vndbinder context-manager/defaultServiceManager/addService failure triggers a fatal branch | The fatal service-manager assertion would precede the minijail failure | REJECTED as the abort cause |
| B | SG/PTR/FDA/FD transaction handling corrupts or rejects a vndbinder Parcel | transaction/object trace paired with the fatal Parcel/HIDL assertion | REJECTED as the abort cause |
| C | low-address buffer mapping or daemon reply protocol drives ProcessState/IPCThreadState into a fatal branch | mapping/reply values at the abort | REJECTED as the abort cause |
| D | binder initialization completes and a later codec/OMX configuration check aborts | successful binder registration followed by a configuration fatal line | REJECTED: the later fatal component is libminijail, not codec configuration |
| E | QEMU rejects PR_SET_SECCOMP before the AEmulator seccomp handler sees it, so libminijail aborts | fatal seccomp line plus absence of the engine prctl probe | CONFIRMED |

## Log Evidence
- Existing boot logs repeatedly show /dev/vndbinder open and binder_open -> g_vndbsock followed by SIGABRT/exit 134.
- Manual reproduction with LIBC_FATAL_STDERR_=1 returned MANUAL_RC=134. Before the QEMU signal dump, libminijail logged `prctl(seccomp_filter) failed: Invalid argument`; bionic then logged `failed to read response to DumpRequest packet: Message too long` during crash handling.
- A temporary API 28 run64 prctl probe printed no `[mc-debug]` entry during the same reproduction, proving that PR_SET_SECCOMP did not reach the engine.
- Pristine QEMU 8.2.4 linux-user/syscall.c explicitly returns TARGET_EINVAL for PR_SET_SECCOMP. The old N64 guestshim accepts and drops this second filter while preserving the outer filter.
- `0003-linux-user-forward-guest-seccomp.patch` forwards only PR_SET_SECCOMP to the existing engine handler; `git apply --check` passes against pristine QEMU 8.2.4 source.

## Verification Conclusion
The abort was caused by QEMU rejecting libminijail's PR_SET_SECCOMP with EINVAL, not by vndbinder open or a binder transaction. The bionic DumpRequest error was secondary crash-handling fallout.

## Minimal Fix
Commit bbe2c4c adds `0003-linux-user-forward-guest-seccomp.patch`. QEMU now forwards only PR_SET_SECCOMP to AEmulator's existing seccomp front end. The handler accepts the guest-owned second filter without installing a mismatched 32-bit sock_fprog/AUDIT_ARCH_ARM program on the aarch64 QEMU process; the engine's outer filter remains active. PR_GET_SECCOMP and other disabled prctl operations are unchanged.

## Post-Fix Verification
- ARM64 CI run 46414429590 succeeded. The manifest source_commit is bbe2c4c1959cc90f2d38547d0fd0d29defa881fc and lists patch 0003 in the applied series.
- CI and device libqemu_arm.so SHA-256 are both `fefa7c8e516abf6175fe05762456c32ac16e132415420fbec49ff3efe0d171c3`.
- With the temporary probe, the guest's two `prctl option=22 mode=2` calls reached the engine; the prior `prctl(seccomp_filter) failed` and SIGABRT disappeared.
- After removing the probe and binder verbose switch, mediacodec PID 12232 stayed resident across repeated samples. The current boot log contains one vndbinder open/g_vndbsock route and the 64-bit binder UAPI confirmation, with zero seccomp failures and zero SIGABRT.
- AudioFlinger and AudioPolicy `service check` both returned 0/found. AudioFlinger dump returned 0 with 54 lines and no DUMP TIMEOUT; VM alive PID was 12013.
- Device libaemu64_28.so returned to the probe-free SHA-256 `76d35ca9fcae4ca202fbf575b772d5af90193b20b103c949ee124768aece805d`.
- `post-fix-verification.txt` contains the pre-fix/post-fix comparison. This verifies the original abort and service residency, not actual codec decoding or a separate vndbinder transaction suite.
- An auxiliary `service list` invocation hit its 10-second bound in one later run while binderd remained asleep and direct service checks/dump succeeded; this intermittent client behavior is not claimed as fixed by this session.

## Final Evidence Gate
- **Evidence Sources**: pre-fix-mediacodec.log, pre-fix-manual-mediacodec.log, the removed run64 prctl probe, CI run 46414429590 and manifest, post-fix-verification.txt, final clean-boot service log and process samples
- **progress_status**: verified
- **Hypothesis Conclusions**: A/B/C/D REJECTED; E CONFIRMED, fixed, and verified
