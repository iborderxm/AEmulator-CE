# Debug Session: audioflinger-dump-timeout
- **Status**: [CLOSED]
- **progress_status**: verified
- **Issue**: 64-bit dumpsys receives the complete AudioFlinger state from the 32-bit service but still reports DUMP TIMEOUT after 10 or 30 seconds.
- **Evidence Source**: live `/proc/<pid>/fd` ownership snapshots during and after reproduction, plus dumpsys output and per-service logs
- **Evidence Directory**: C:\Users\iborder\AppData\Local\Temp\trae-audioflinger-dump-timeout

## Reproduction Steps
1. Boot AOSP9 GSI image 2w39md (API 28).
2. Invoke the guest 64-bit dumpsys through libaemu64_28.so for media.audio_flinger.
3. Observe complete AudioFlinger state followed by DUMP TIMEOUT; compare with media.audio_policy and media.player.
4. Two seconds into the dump, identify the client's pipe inode and enumerate every `/proc/[0-9]*/fd` holder of that inode; repeat after the timeout.

## Hypotheses & Verification
| ID | Hypothesis | Likelihood | Effort | Evidence |
|----|------------|------------|--------|----------|
| A | AudioFlinger::dump does not return after writing Local log | Medium | Medium | INCONCLUSIVE: complete output alone does not prove return from the 32-bit dump function |
| B | dump returns but the final binder reply is not completed | Medium | Medium | INCONCLUSIVE: no transaction-completion trace was collected |
| C | a pipe writer FD remains open after the nested 64-bit audio HAL dump | High | Low | CONFIRMED: the audio HAL retains three writers for each dump pipe, including after timeout |
| D | the writer closes and the wait is solely in the 64-bit dumpsys client | Low | Low | REJECTED: the client owns only the read end while another process owns live write ends |

## Log Evidence
- `pipe-holder-processes.txt`: client PID 16475 has only `fd 4 -> pipe:[804761801]` (`lr-x`, read end). PID 14256 has `fd 20/21/22 -> pipe:[804761801]` (`l-wx`, three write ends). PID 14256 is the 64-bit `android.hardware.audio@2.0-service` running under `libaemu64_28.so`.
- `audio-hal-fd-after.txt`: after timeout, PID 14256 still owns the same three writers. Five successive reproductions leave five distinct pipe inodes with three writers each: fd 8-10, 11-13, 14-16, 17-19, and 20-22.
- `audioserver-fd-during-after.txt`: the 32-bit audioserver has no additional dump-pipe writer during or after the operation.
- `client-and-daemon-fd.txt`: another reproduction likewise shows only the client's read end; the main binder daemon has no dump-pipe writer.
- Normal control: `media.audio_policy` dump completes without the timeout; AudioFlinger additionally performs nested audio HIDL HAL dump calls.

## Verification Conclusion
The end wait was the 64-bit dumpsys client's wait for pipe EOF after receiving the AudioFlinger dump data. EOF could not occur while the 64-bit audio HAL process retained write descriptors for that pipe.

## Root Cause
`bclient.c:bread()` installed descriptors received through `SCM_RIGHTS` into the delivered transaction buffer, but the `BC_FREE_BUFFER` path called `bfree()` to release only its memory. Unlike the kernel binder driver's transaction-buffer release, it never closed the received `BINDER_TYPE_FD`/`BINDER_TYPE_FDA` descriptors. Each nested audio HIDL debug call therefore leaked its dump-pipe writer in the audio HAL process.

## Minimal Fix
In API 28 `bclient.c`, store the actual received descriptor list in private trailing storage of the transaction allocation. `bfree()` closes exactly that saved list before unmapping or recycling the buffer. The large-payload memfd remains separate and is closed immediately after `pread`; it is not included in the saved list. This avoids trusting guest-modifiable Parcel contents at free time and covers both FD object forms without changing binderd.

## Post-Fix Verification
- Built `libaemu64_28.so` successfully and ran `assembleStandardDebug`; the APK installed successfully. Host and installed device library SHA-256 both equal `76d35ca9fcae4ca202fbf575b772d5af90193b20b103c949ee124768aece805d`.
- `post-fix-verification.txt`: five consecutive AudioFlinger dumps returned `RC=0` in 0-1 seconds with 52 output lines and zero `DUMP TIMEOUT` markers.
- Audio HAL PID 22577 had exactly the same fd 0-7 targets before and after all five runs; no dump-pipe writers accumulated.
- Dump content still includes the complete Output thread, 48 kHz/1024-frame HAL state, Hal stream dump, and final Local log entry.
- AudioPolicy control returned `RC=0`, zero timeout markers; VM alive PID remained 22164.

## Final Evidence Gate
- **Evidence Sources**: pre-fix `/proc/<pid>/fd` snapshots and post-fix `post-fix-verification.txt`; complete dumpsys output; normal AudioPolicy control
- **progress_status**: verified
- **Hypothesis Conclusions**: A/B INCONCLUSIVE; C CONFIRMED and fixed; D REJECTED
