# UX-V2 04 (#104): Decoder Dwell Probe Strict A1-B1-B2-A2

**Verdict: `performance-not-accepted` for both Stage 4a-1 (`KEY_OPERATING_RATE` fallback ladder + startup readback) and Stage 4a-2 (timed `releaseOutputBuffer(index, System.nanoTime())`); Stage 4b (`MediaCodec.Callback` async refactor) is `SKIPPED`.** Qualified arms: **4/4** for each of the two independent `A1-B1-B2-A2` sequences (8/8 live Extend `1920x1200@60` runs per stage: 4x 45 s `workload_v1.mp4` + 4x `latency_probe.py --enable-cast-input`). All paired comparisons used `delta = max(v, r)` with `v = |A1 - A2|` and `r = 0.001 ms` / `0.001 fps` canonical output resolution.

## Scope, Pins & Policy Record

- **Spec / Ticket**: `#104` decoder dwell probe (`ply/checkpoint-20261129`), primary target `3->4` `decode_dwell`.
- **Baseline A** (shared by both stages): `0a7db6b` product tree, debug APK SHA-256 `e6c2e936fb83579aa9b479d9d7d2422e27126d56ec7ebb918c113cd8dbc57f0f` (reinstalled and verified on TCL `9469X` after each stage revert).
- **Stage 4a-1 B** (local archive `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-04-dwell-probe-20261202-01/B_4a1_operating_rate/`): `KEY_OPERATING_RATE` fallback ladder (`Short.MAX_VALUE` -> 120 -> omitted) preserving the low-latency phase, plus startup `inputFormat` / `outputFormat` / `supportedVendorParameters` readback (`B_4a1_operating_rate/source.patch` SHA `5368eba46f794c57defc88045c25ee11b6cfc31bae5a873a0f20e6a21b879f7a`). Debug APK SHA-256 `7dfe87474adec79763736de543119b6d4d7232a00a6597640d063a5be1339e59`. Pre-assembly offline gate: 761/761 Android tests (0 fail/err/skip), 106/106 bench unittest, flake8 exit 0.
- **Stage 4a-2 B** (local archive `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-04-dwell-probe-20261202-01/B_4a2_timed_release/`): timed `releaseOutputBuffer(index, System.nanoTime())` on rendered output buffers only, with boolean fallback (`B_4a2_timed_release/source.patch` SHA `4e2d25ebfe22191060006fd43a7198803c982dc54931937f962bb710a890c17c`). Debug APK SHA-256 `07d8446627ea418df7a7b387b3c7cbf5fb096917c92e83a8e459aad01c95b03b`. Pre-assembly offline gate: 756/756 Android tests (0 fail/err/skip), 106/106 bench unittest, flake8 exit 0.
- **Device & host discipline**: Strictly `adb -s FILFVGGQGAF6WSSW` (`ro.product.model == 9469X`, API 35; `HA1CSQTM` untouched). Every qualified run passed per-run `powercfg` AC `VIDEOIDLE / STANDBYIDLE / HIBERNATEIDLE == 0x00000000`, full on-device APK SHA-256 verification, `status=complete`, `errors=[]`, `rc=0`, `FIN`, M4 `source selected 1920x1200@60` (0 mismatch), `TargetIsPrimary=false` on non-primary type-15 Miracast display, `topology_restore.json` `status=0` / `activePaths=1`, and independent post-check confirming sole disconnected `HDP-V104`, `mGroup null` / `groupFormed=false`, empty `adb reverse --list`, and absent sentinel. The host owner authorized not locking to `1440x900@60`; pre/post primary-display snapshots retained per run instead (explicit `display SAME` gate only in `02c-B2-probe-retry2/post/gates.stdout`; `04-A2-workload` post-display file absent, restore `activePaths=1` only; sole `HDP-V104` display `CURRENT` drifted `1440x900@60` -> `2560x1080@29` across the long 4a-2 evening session, with TCL Extend always non-duplicate non-primary `1920x1200@60`, M4 0 mismatch, `setStatus=0`, restore `status=0`).
- **Post-revert clean-tree verification**: `git status --short --branch` shows clean `ply/checkpoint-20261129` at `0a7db6b`; `git diff --stat` and `git diff 0a7db6b HEAD -- app/src/main --stat` are empty (zero unaccepted product deltas); `./gradlew :app:testDebugUnitTest --offline --no-daemon` passed **754/754** across 59 XML suites (0 failures, 0 errors, 0 skipped); `tools/bench` `unittest` passed **106/106** and `flake8` exited 0 (logs in `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-04-dwell-probe-20261202-01/clean-verify/`).

## Stage 4a-1: `KEY_OPERATING_RATE` Ladder Strict A1-B1-B2-A2 Results

All workload numbers copied verbatim from canonical `report.json` (`tools/bench/trace_summary.py`); all probe numbers copied verbatim from canonical `latency_report.json` (single Android `CLOCK_MONOTONIC` for `uibc_rtt`); zero hand-derived primary metrics.

| Arm | APK | Workload run ID (`trace.csv` SHA-256) | `decode_dwell` p50 / p95 (ms) | `present_dwell` p50 / p95 (ms) | Probe run ID (`trace.csv` SHA-256) | `uibc_rtt` `input->surface` p50 / p95 (ms, n) | `rx_stage0_to_6` p50 / p95 (ms, n) |
|---|---|---|---|---:|---|---|---:|
| **A1** | A (`e6c2e936...`) | `b48aba5d87f76da698c1d3b74f69aee7` (`6bb735b0...`) | **17.762 / 21.263** | **3.994 / 7.541** | `5f1d77a9370ac5a7f2116094166d17cd` (`5c01b64b...`) | **178.897 / 857.959** (14) | **56.184 / 641.199** (14) |
| **B1** | B (`7dfe8747...`) | `5a0c31efdbd9c24799754edd87e4bcb8` (`0d4dd6c9...`) | **17.258 / 20.635** | **3.886 / 7.666** | `f1e6cb42a645476ed5ab39607cde680a` (`d4842c70...`) | **168.236 / 213.078** (14) | **57.771 / 61.128** (14) |
| **B2** | B (`7dfe8747...`) | `0c16a19b1f54681ed303f7f6d300d694` (`f6df3326...`) | **17.752 / 21.347** | **4.068 / 7.916** | `aeddee0276e4b8834e525d77a7b2fcd3` (`40f6a743...`) | **170.435 / 312.848** (15) | **58.366 / 135.689** (15) |
| **A2** | A (`e6c2e936...`) | `1bdccd5a01a80d704f0e13af2d321ab6` (`a51b65c7...`) | **17.605 / 21.225** | **3.989 / 7.563** | `5d1dfb8da82c0b4fdda8e47c3a45a2ee` (`b8349405...`) | **156.061 / 253.126** (14) | **58.029 / 64.954** (14) |

### Stage 4a-1 Paired Evaluation (`delta = max(v, r)`)

- **`decode_dwell` p50 (lower better)**: `v = |17.762 - 17.605| = 0.157 ms` (`delta = 0.157 ms`); Pair 1 (`A1 - B1`) = `+0.504 ms` (**PASS**); Pair 2 (`A2 - B2`) = `-0.147 ms` (B2 slower) → **FAIL**.
- **`decode_dwell` p95 (lower better)**: `v = |21.263 - 21.225| = 0.038 ms` (`delta = 0.038 ms`); Pair 1 (`A1 - B1`) = `+0.628 ms` (lone-PASS); Pair 2 (`A2 - B2`) = `-0.122 ms` (B2 slower) → **FAIL** (both pairs required).
- **`present_dwell` p50 (lower better)**: `v = |3.994 - 3.989| = 0.005 ms` (`delta = 0.005 ms`); Pair 1 (`A1 - B1`) = `+0.108 ms` (lone-PASS); Pair 2 (`A2 - B2`) = `-0.079 ms` (B2 slower) → **FAIL** (both pairs required).
- **`uibc_rtt` `input->surface` p50 (lower better)**: `v = |178.897 - 156.061| = 22.836 ms` (`delta = 22.836 ms`); Pair 1 (`A1 - B1`) = `+10.661 ms` (`<= 22.836 ms`), Pair 2 (`A2 - B2`) = `-14.374 ms` (B2 slower) → **FAIL**.
- **Probe `rx_stage0_to_6` p50**: `v = |56.184 - 58.029| = 1.845 ms` (`delta = 1.845 ms`); Pair 1 (`A1 - B1`) = `-1.587 ms` (B1 slower), Pair 2 (`A2 - B2`) = `-0.337 ms` (B2 slower) → **FAIL**.
- **Stage 4a-1 verdict: `performance-not-accepted`.** Startup readback (B1/B2 `logcat.txt`) shows `c2.mtk.avc.decoder` accepted `operatingRate=max` without error, while `inputFormat`/`outputFormat` omit the operating-rate key and `supportedVendorParameters` lists 21 `vendor.mtk.*` params with no C2 low-latency parameter, consistent with the key having no effect on this MTK path.

## Stage 4a-2: Timed `releaseOutputBuffer` Strict A1-B1-B2-A2 Results

### 45 s Workload (`workload_v1.mp4`, Extend `1920x1200@60`)

| Arm | APK | Run ID (`trace.csv` SHA-256) | `present_dwell` p50 / p95 (ms) | Render p50 / p95 / p99 (ms, `over_16_67` / `over_26`) | `decode_dwell` p50 / p95 (ms) | `pes->codec` med / p95 (ms) | Active FPS / `pes_fps` (`source_pts_skips` loss) | Wire gaps ≥80 ms |
|---|---|---|---|---:|---:|---:|---:|---:|---|
| **A1** | A (`e6c2e936...`) | `76d394a2875acca50caf69d4454dc5ac` (`22a0326f...`) | **4.111 / 9.327** | **16.498 / 24.889 / 38.001** (1343 / 110) | **18.226 / 22.994** | 3.291 / 5.408 | **59.259** / 59.387 (0.682) | 21 (2665.927 ms) |
| **B1** | B (`07d84466...`) | `cfe04e06f32d481374c85edddfdd80ed` (`65f42cda...`) | **4.003 / 7.863** | **16.958 / 28.405 / 37.080** (1611 / 213) | **17.801 / 21.135** | 3.230 / 5.237 | **58.060** / 57.984 (2.229) | 0 |
| **B2** | B (`07d84466...`) | `a0fe3e5036aff416dfdd16aa45afb93f` (`023d25ab...`) | **3.911 / 7.432** | **16.854 / 28.721 / 37.815** (1572 / 202) | **17.897 / 21.236** | 3.218 / 5.110 | **57.977** / 57.977 (2.156) | 0 |
| **A2** | A (`e6c2e936...`) | `9d71d63b3178aef60dd8a136068dc382` (`f908399e...`) | **4.123 / 9.063** | **16.088 / 35.217 / 43.743** (1322 / 366) | **18.666 / 22.055** | 3.546 / 5.492 | **59.156** / 59.136 (0.858) | 0 |

Workload drops (canonical `drop_reasons`): A1 `input_starved` 40 / `invalid_config` 9 / `burst_suppressed` 12; B1 `invalid_config` 23 / `burst_suppressed` 1; B2 `invalid_config` 2; A2 `invalid_config` 1 / `burst_suppressed` 1. Source `rendered/dropped`: A1 2699/0, B1 2694/4, B2 2695/3, A2 2699/0.

### Input Probe (`latency_probe.py --enable-cast-input`)

| Arm | APK | Run ID (`trace.csv` SHA-256) | Cast input | **`uibc_rtt` `input->surface` p50 / p95 (ms, n)** | `rx_stage0_to_6` p50 / p95 (ms, n) | Probe `pes->codec` med / p95 (ms) |
|---|---|---|---|---:|---:|---:|
| **A1** | A (`e6c2e936...`) | `fbca64bdd67fd46ea4ce44bb8b78cb5d` (`4f7de08a...`) | `OcrAlreadyOn` `On->On` rc0 | **150.003 / 452.498** (11) | **54.617 / 170.249** (11) | 3.245 / 5.399 |
| **B1** | B (`07d84466...`) | `42d790c98ff8161efec35218d5a8942a` (`6515366a...`) | `OcrClick` `Off->On` rc0 | **143.471 / 168.282** (13) | **56.051 / 60.529** (13) | 3.396 / 5.422 |
| **B2** | B (`07d84466...`) | `b449c71b41e960ca33c9a78c47691d7e` (`0b689d22...`) | `TogglePattern` `Off->On` rc0 | **172.040 / 761.649** (13) | **62.527 / 94.024** (13) | 3.111 / 5.442 |
| **A2** | A (`e6c2e936...`) | `46dca6c258d2639a56948a2c4fafa4d2` (`c9e9f696...`) | `OcrClick` `Off->On` rc0 | **178.352 / 627.402** (14) | **66.049 / 188.387** (14) | 3.339 / 5.473 |

### Stage 4a-2 Paired Evaluation (`delta = max(v, r)`)

- **`present_dwell` p50 (lower better)**: `v = |4.111 - 4.123| = 0.012 ms` (`delta = 0.012 ms`); Pair 1 (`A1 - B1`) = `+0.108 ms` (**PASS**); Pair 2 (`A2 - B2`) = `+0.212 ms` (**PASS**) → **PASS**.
- **`present_dwell` p95 (lower better)**: `v = |9.327 - 9.063| = 0.264 ms` (`delta = 0.264 ms`); Pair 1 = `+1.464 ms` (**PASS**); Pair 2 = `+1.631 ms` (**PASS**) → **PASS**.
- **Render interval p50 (lower better)**: `v = |16.498 - 16.088| = 0.410 ms` (`delta = 0.410 ms`); Pair 1 = `-0.460 ms` (B1 slower), Pair 2 = `-0.766 ms` (B2 slower) → **FAIL (B worse)**.
- **Render `over_16_67ms` (lower better)**: `v = |1343 - 1322| = 21` (`delta = 21`); Pair 1 = `-268` (B1 worse), Pair 2 = `-250` (B2 worse) → **FAIL (B worse)**.
- **Active FPS (higher better)**: `v = |59.259 - 59.156| = 0.103 fps` (`delta = 0.103 fps`); Pair 1 = `-1.199 fps` (B1 slower), Pair 2 = `-1.179 fps` (B2 slower) → **FAIL (B worse)**. `active_fps + source_pts_skips.estimated_fps_loss` is `59.94 / 60.29 / 60.13 / 60.01` across A1/B1/B2/A2, consistent with Windows source-side PTS-skip loss (correlation, not proven sole cause; B-side render/over regressions are receiver-side) (`0.682 / 2.229 / 2.156 / 0.858`).
- **`decode_dwell` p50 (lower better)**: `v = |18.226 - 18.666| = 0.44 ms` (`delta = 0.44 ms`); Pair 1 = `+0.425 ms` (`<= 0.44 ms`), Pair 2 = `+0.769 ms` (**PASS**) → **FAIL** (both pairs required).
- **`uibc_rtt` p50 (lower better)**: `v = |150.003 - 178.352| = 28.349 ms` (`delta = 28.349 ms`); Pair 1 = `+6.532 ms` (`<= 28.349 ms`), Pair 2 = `+6.312 ms` (`<= 28.349 ms`) → **FAIL**.
- **Probe `rx_stage0_to_6` p50 (lower better)**: `v = |54.617 - 66.049| = 11.432 ms` (`delta = 11.432 ms`); Pair 1 = `-1.434 ms` (B1 slower), Pair 2 = `+3.522 ms` (`<= 11.432 ms`) → **FAIL**.
- **Stage 4a-2 verdict: `performance-not-accepted`** due to smoothness / FPS (`render_interval`, `over_16_67ms`, active FPS), `uibc_rtt`, and `rx_stage0_to_6` failures plus B-side regressions, despite `present_dwell` passing both pairs.

## Stage 4b Decision: SKIP `MediaCodec.Callback` Async Refactor

4b stays unimplemented: `decode_dwell` sits at ~17-19 ms (about one 60 Hz frame of firmware reorder), 4a-1 operating-rate had no effect, and 4a-2 `present_dwell` gains were offset by smoothness/FPS regressions. Rewriting the P1 drain around async callbacks risks PLY-003/PLY-009/PLY-013 invariants for no demonstrated headroom; the spec permits honest rollback on the MTK 1-frame lock.

## Excluded Attempts & Coverage Limits

- **Excluded `ea73f536` B2 workload**: `run_live_trial.py` Extend action hit the 30 s `miracast_extend.ps1` timeout (`cli.rc=1`); `topology_restore.json` `status=0` / `activePaths=1` in the `finally` path. Replaced by qualified retry `a0fe3e50...` (`01b-B2-workload-retry`, `cli.rc=0`, `gates PASS`).
- **Excluded `c27473eb` B2 probe**: `cast_enable_input.ps1` (`-TimeoutSeconds 12`) hit the 35 s harness timeout (`cli.rc=1`, `TimeoutExpired` after 35 seconds in `02-B2-probe/cli.stderr`; 38 MB free per parent note, not re-verified in retained receipts); `cast_pane-after.png` is 0 bytes; restore `status=0` / `activePaths=1`. Post-attempt sole-`HDP-V104` `CURRENT` drifted `1440x900@60` -> `2560x1080@29` (`monitors=1` both pre and post). Replaced through `02b`/`02c` retries.
- **Excluded `fe4a1566` B2 probe retry 1 (`uxv2-04-4a2-B2-probe-r1`, `cli.rc=1`)**: `latency_probe.py` reported `live failed: stimulus not ready` after a transient source-side RTSP close (P2P group down ~5 s in the handshake-adjacent window); replaced by qualified `02c-B2-probe-retry2` (`b449c71b...`, `cli.rc=0`).
- **B2 `prefs_unchanged=false` (explained, metrics unaffected)**: both qualified B2 runs record pre `7696dd6e5e58...` (consistent with leftover from failed `ea73f536`, inference: ea73 dir holds only topology JSONs, no prefs SHA) -> post `d8a20ab88aa9...`; post equals the canonical value used by the A arms (A1 `76d394a2` and A2 `9d71d63b` both pre/post `d8a20ab88aa9...`, `prefs_unchanged=true`). `gates` still `PASS` for both B2 runs.
- **Wire-gap asymmetry (noted)**: 4a-2 A1 workload has 21 wire gaps (2665.927 ms) and A1 probe has 18 wire gaps (2715.362 ms), vs 0 gaps in B1/B2/A2 workload and B1/B2/A2 probe arms.
- **4a-2 A2 workload gates note**: `04-A2-workload/post/` contains only `p2p.*` (no `gates.*`), but `cli.rc=0`, `summary.json` `status=complete` / `errors=[]`, and `topology_restore.json` `status=0` / `activePaths=1` all confirm the qualified run.
- **Unverified / Limits**: `displayed_pixels_verified = false` across all runs (panel photon `N/A`, no camera). No claims beyond the paired gates above.
- **Raw evidence root**: `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-04-dwell-probe-20261202-01/{B_4a1_operating_rate,B_4a2_timed_release,live-4a1-01-A1-B1,live-4a1-02-B2-A2,live-4a2-01-A1-B1,live-4a2-02-B2-A2,clean-verify}` and corresponding `mirax_smoke_*` directories.
