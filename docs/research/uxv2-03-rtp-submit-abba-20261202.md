# UX-V2 03 (#103): RTP Submit Hotpath Strict A1-B1-B2-A2

**Verdict: `performance-not-accepted` for submit-side `BufferInfo` reuse (uncommitted B reverted to baseline A; zero product code retained).** Qualified arms: **4/4** (8/8 live Extend `1920x1200@60` runs complete: 4× 45 s `workload_v1.mp4` + 4× `latency_probe.py --enable-cast-input`). All paired comparisons failed `delta = max(v, r)` on the target `pes_assembly_to_codec_input` (`1→3`) metric and on single-clock `uibc_rtt`.

## Scope, Pins & Policy Record

- **Spec / Ticket**: `Morishima-Yoru/Mirax#100`, Ticket `#103` (`ply/checkpoint-20261129`).
- **Isolated A/B candidates** (local archive `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-03-bufferinfo-20261202-01/`):

| Arm | Android input | Debug APK SHA-256 | Pre-assembly offline gate |
|---|---|---|---|
| **A** | `d5530b6` (#102 + #101 rollback) | `e6c2e936fb83579aa9b479d9d7d2422e27126d56ec7ebb918c113cd8dbc57f0f` | 754/754 Android tests (0 fail/err/skip), 105/105 bench unittest, flake8 0 |
| **B** | A + reusable submit-side `MediaCodec.BufferInfo` (`B/source.patch` SHA `76b789ba…`) | `acc0bbe210b2672e32b77d45fa22d52c8c7a8dce144854e363aa68ad785b795a` | 754/754 Android tests (0 fail/err/skip), 105/105 bench unittest, flake8 0 |

- **Device & host discipline**: Strictly `adb -s FILFVGGQGAF6WSSW` (`ro.product.model == 9469X`, API 35; `HA1CSQTM` and `emulator-5554` untouched). Every qualified run passed per-run `powercfg` AC `VIDEOIDLE / STANDBYIDLE / HIBERNATEIDLE == 0x00000000`, full on-device APK SHA-256 verification, `status=complete`, `errors=[]`, `rc=0`, `FIN`, M4 `source selected 1920x1200@60` (0 mismatch), `TargetIsPrimary=false` on non-primary type-15 Miracast display, `topology_restore.json` `status=0` / `activePaths=1`, and independent post-check confirming sole disconnected `HDP-V104` (`1440x900@60`), `mGroup null` / `groupFormed=false`, empty `adb reverse --list`, and absent sentinel.
- **User-authorized Extend scope**: On 2026-12-02 the host owner explicitly authorized accepting Windows' physical primary choice during TCL Cast/Extend (`LC133LF2L01` when 3 paths active) while keeping disconnected host sole `HDP-V104 1440x900@60` with zero `SetMode` calls on physical displays. Read-only pre-Extend CCD diagnostics (`209934d`) confirmed `preExtendActive` already attached TCL in Extend (`1920x1200@60`, non-primary) and `preExtendDatabaseCurrent` already held `topologyId=4` (`EXTEND`), so **no `SDC_SAVE_TO_DATABASE` write was performed**.
- **Supporting test/bench commits kept cleanly outside product hotpath**: `a8fb07f` (read-only powercfg guard), `b8e27f6` (passive smoke reservation guard), `507b106` (autonomous drain-worker no-output retry test in `H264DecoderRemediationTest.kt`), `209934d` (pre-Extend CCD/DB diagnostics), `d8e1232` (`cast_enable_input.ps1` overlapping-toast dismissal).
- **Post-revert clean-tree verification**: `git diff d5530b6 HEAD -- app/src/main` is empty (zero unaccepted product deltas); `./gradlew :app:testDebugUnitTest --offline --no-daemon` passed **754/754** across 59 XML suites (0 failures, 0 errors, 0 skipped); `tools/bench` `unittest` passed **106/106** and `flake8` exited 0.

## Strict A1-B1-B2-A2 Results: 45 s Workload (`workload_v1.mp4`, Extend `1920x1200@60`)

All numbers copied verbatim from canonical `report.json` (`tools/bench/trace_summary.py`); zero hand-derived primary metrics.

| Arm | APK | Run ID (`trace.csv` SHA-256) | `pes→codec` med / p95 (ms) | Active FPS (`pes_fps`) | `source_pts_skips` loss (fps) | Wire gaps ≥80 ms | `decode_dwell` p50 / p95 (ms) | `present_dwell` p50 / p95 (ms) | Drops (`inv_cfg` / `burst`) |
|---|---|---|---:|---:|---:|---:|---:|---:|---|
| **A1** | A (`e6c2e936…`) | `87be37b331c26776787b73eb657d7811` (`0e6bd1a2…`) | **3.190 / 5.075** | **58.527** (58.527) | 1.585 | 0 | 17.965 / 21.443 | 3.963 / 7.611 | 6 / 1 |
| **B1** | B (`acc0bbe2…`) | `99105d943ca4d20d4e519dfdedd2f77d` (`a430afbd…`) | **3.553 / 5.374** | **59.268** (59.288) | 0.755 | 0 | 18.677 / 22.116 | 4.154 / 9.190 | 5 / 1 |
| **B2** | B (`acc0bbe2…`) | `54e87e6444d9ec87fd3168992e8601a3` (`91112120…`) | **3.218 / 5.081** | **58.661** (58.661) | 1.335 | 0 | 17.706 / 21.049 | 4.011 / 7.511 | 5 / 0 |
| **A2** | A (`e6c2e936…`) | `a9130efad79b6942c7d60b0a3c3fd7b9` (`cdc718ff…`) | **3.471 / 5.373** | **58.529** (58.549) | 1.541 | 3 (314.817 ms) | 18.664 / 21.972 | 4.207 / 9.168 | 8 / 2 |

### Paired Evaluation (`delta = max(v, r)`, where `v = |A1 - A2|` and `r = 0.001 ms` / `0.001 fps` canonical output resolution)

| Metric (direction) | `v = \|A1 - A2\|` | `delta = max(v, r)` | Pair 1 (`A1` vs `B1`) | Pair 2 (`A2` vs `B2`) | Verdict |
|---|---:|---:|---:|---:|---|
| `pes→codec` median (lower better) | `0.281 ms` | `0.281 ms` | `-0.363 ms` (B1 slower) | `+0.253 ms` (`<= 0.281 ms`) | **FAIL** (both pairs fail) |
| `pes→codec` p95 (lower better) | `0.298 ms` | `0.298 ms` | `-0.299 ms` (B1 slower) | `+0.292 ms` (`<= 0.298 ms`) | **FAIL** (both pairs fail) |
| Active FPS (higher better) | `0.002 fps` | `0.002 fps` | `+0.741 fps` | `+0.132 fps` | **Not established as B gain** — `active_fps + source_pts_skips.estimated_fps_loss` is `60.11 / 60.02 / 60.00 / 60.07` across A1/B1/B2/A2 (consistent with Windows source-side PTS-skip variance plus 3 wire gaps in A2, while target `1→3` latency did not improve) |

## Strict A1-B1-B2-A2 Results: Input Probe (`latency_probe.py --enable-cast-input`)

All numbers copied verbatim from canonical `latency_report.json` (single Android `CLOCK_MONOTONIC` for `uibc_rtt`). Host dispatched 14 taps (`tap_dispatch.json` indices 0–13) in all four qualified runs; `uibc_rtt` matched 14 / 14 / 15 / 15 samples respectively.

| Arm | APK | Run ID (`trace.csv` SHA-256) | Cast Input (taps) | **`uibc_rtt` `input→surface` p50 / p95 (ms, n)** | `pes→codec` med / p95 (ms) | `win_oneway` p50 / p95 (ms, unc) |
|---|---|---|---|---:|---:|---:|
| **A1** | A (`e6c2e936…`) | `83d04ec65ddb9dfa832ecf3e9d629fbf` (`5ab6f51f…`) | `Off→On` (14) | **153.715 / 882.782** (14) | 3.257 / 5.665 | 128.178 / 650.804 (±12.843) |
| **B1** | B (`acc0bbe2…`) | `17b276b60726e85bf334c3323fb281a5` (`c121bee5…`) | `Off→On` (14) | **163.405 / 517.776** (14) | 3.419 / 5.550 | 132.234 / 142.614 (±9.337) |
| **B2** | B (`acc0bbe2…`) | `fd0465a36d9b5fd35795120b9f6205d2` (`aab32040…`) | `OcrAlreadyOn` (14) | **179.621 / 421.209** (15) | 3.422 / 5.577 | 126.012 / 149.317 (±9.179) |
| **A2** | A (`e6c2e936…`) | `6885e5a28ba94d286c4a48ca7495e9a6` (`2839bbc4…`) | `OcrAlreadyOn` (14) | **165.665 / 447.857** (15) | 3.433 / 5.559 | 138.417 / 154.025 (±9.437) |

- **`uibc_rtt` `input→surface` p50 (lower better)**: `v = |153.715 - 165.665| = 11.950 ms` (`delta = 11.950 ms`); Pair 1 (`A1 - B1`) = `-9.690 ms` (B1 slower), Pair 2 (`A2 - B2`) = `-13.956 ms` (B2 slower) → **FAIL**.
- **Probe `pes→codec` median**: `v = 0.176 ms` (`delta = 0.176 ms`); Pair 1 = `-0.162 ms` (B1 slower), Pair 2 = `+0.011 ms` (`<= 0.176 ms`) → **FAIL**.

## Preliminary Diagnostic Stage Breakdown & Disposition of Other `#103` Sub-Items

Preliminary ad-hoc diagnostic split of A1 workload `87be37b331c26776787b73eb657d7811/trace.csv` (3,234 joined frames, `input_starved = 0`, `max_queue_depth = 1`; **not** canonical `trace_summary.py` acceptance evidence and **not** proof that unmeasured items would fail):

- **`1→2` (`PES_ASSEMBLED → DECODER_QUEUED`, NAL scan + slice/PPS validation + pending enqueue)**: p50 **`0.339 ms`**, p95 **`0.647 ms`**.
- **`2→3` (`DECODER_QUEUED → CODEC_INPUT`, `AndroidAvcCodecInput.queueInput` MediaCodec Binder IPC)**: p50 **`2.821 ms`**, p95 **`4.558 ms`** (unimodal distribution with `p05 = 1.799 ms`, **0/3,234** samples `< 1 ms`, 1 ms buckets `[0..7+ ms]` = `[0, 306, 1624, 941, 284, 56, 12, 11]`).

Disposition of every `#103` item:
1. **Submit-side `BufferInfo` reuse**: Tested in full 4/4 `A1-B1-B2-A2` → **`performance-not-accepted`**, uncommitted delta discarded (`H264SurfaceDecoder.kt`, `H264DecoderCodecInputSeamTest.kt` restored to baseline A; `e6c2e936…` reinstalled and verified on TCL `9469X`).
2. **Inline `releaseOutput()` removal (`H264SurfaceDecoder.kt`)**: Rejected offline — broke 7 PLY-013 unit tests checking codec retirement, exact releases, and trailing CSD across bursts (`uxv2-03-source-review.md` #1).
3. **Previous-GOP slice/PPS validation skip (`H264SurfaceDecoder.kt`)**: Rejected offline — violates PLY-013 isolation because a prior valid IDR cannot validate a later malformed or mixed-PPS AU (`uxv2-03-source-review.md` #4).
4. **Direct 65 KB PES pre-allocation (`MpegTsDepacketizer.java`)**: Rejected offline — allocates up to 65,532 B before payload arrival, adds truncation copies on short PES, does not optimize `pesLen == 0`, and risks aliasing retained `sample.bytes` (`uxv2-03-source-review.md` #3).
5. **`SpsParser.findNextNal` 2-byte skip & `AvcCodecInput` `dequeueInputBuffer(2_000)` removal**: **Not separately A-B-B-A tested** (carried over as unmeasured; not claimed pass or fail). The preliminary `1→2` diagnostic (`0.339 ms` p50 vs `0.281 ms` A-to-A drift) and `0` workload `input_starved` events indicate little expected headroom compared with `2→3` synchronous Binder IPC (`2.821 ms` p50). Note that `2→3` Binder IPC is distinct from `#104`'s primary `3→4` `decode_dwell` target, though `#104` Stage 4b (`MediaCodec.Callback` async mode) is where async input/output scheduling could be assessed separately. Test-only `507b106` is retained to guard autonomous drain-worker retry.

## Excluded Attempts & Coverage Limits

- **Excluded pre-exception A1 workload (`12e49cf40ef707d35da69d6a04a6778c`)**: Ran before the host owner approved OS physical-primary choice during Extend; diagnostic only (`3.040 / 5.090 ms`, `58.265 fps`).
- **Excluded B1 probe attempts (`fa0781af17a87376b45326d82e55975d`, `d09e17743695296ed5bb1167eadee795`)**: Two stacked Windows notification toasts (`cast_pane.png`) overlapped the Cast input checkbox (`cast_input_result` `Off`, `rc=1`, `win_uibc_events=0`); retained unoverwritten. Fixed in `d8e1232`, after which B1 retry (`17b276b6…`), B2 (`fd0465a3…`), and A2 (`6885e5a2…`) all succeeded with 14 dispatched host taps and `uibc_rtt.status = "ok"` (`14 / 15 / 15` matched RTT samples).
- **Unverified / Limits**: `displayed_pixels_verified = false` across all runs (panel photon `N/A`, no camera); `SpsParser` scan and `dequeueInputBuffer(2_000)` removal were not separately measured on-device; mixed WIP APK `e2e8bbbb` was excluded.
- **Raw evidence root**: `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-03-bufferinfo-20261202-01/{live-bufferinfo-03-A1,live-bufferinfo-04-B1-B2,live-bufferinfo-05-A2}` and corresponding `mirax_smoke_*` directories.
