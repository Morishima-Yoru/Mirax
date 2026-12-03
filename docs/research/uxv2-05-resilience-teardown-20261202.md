# UX-V2 05 (#105): Resilience Teardown

**Verdict: `accepted` for impl-02 local TEARDOWN + resilience bundle (uncommitted working tree retained for parent review; no commit/push in this draft lane).** Qualified runs: **2/2** live Extend `1920x1200@60` runs (1x 45 s `workload_v1.mp4` + 1x `latency_probe.py --enable-cast-input` probe-retry). TEARDOWN wire note + `connection ended by user` + `P2P group down` observed in order in both runs; `OUTPUT_HARD_STALL` log count 0 in both runs; history newest-run contains `connection ended by user` count 1 in both runs.

## Scope, Pins & Policy Record

- **Spec / Ticket**: `Morishima-Yoru/Mirax#100`, Ticket `#105` (`ply/checkpoint-20261129` HEAD `225b07d9a9cdea6088d813c8f62133f3e36c4434`).
- **Draft lane**: offline only. No push/commit/gh/adb/display/SDC/VDD during report drafting. Only repo write is this file. Validation owner = parent inspects report + receipts.
- **Candidates** (local archive `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-05-resilience-teardown-20261202-01/`):

| Arm | Tree | Debug APK SHA-256 | Source patch SHA-256 | Pre-assembly offline gate |
|---|---|---|---|---|
| **Impl-01 (superseded, frozen)** | `225b07d` + uncommitted 6 files 77+/12- +1 new test | `0ce9d4d1d0d9a806fcc7f3eed8300e2e56419652f4528ded6fd697758d86a5c4` | `fdc66a7989a93da5fd24831fb26acb4f2317b614f51f1dd49525bea91b7e4520` | 762/762 Android tests (0 fail/err/skip) |
| **Impl-02 (qualified)** | `225b07d` + uncommitted 6 files 75+/9- +1 new test | `43c98ab9304cc089949a7677c87b6e2a5b50a3df913641235fb3e704191ff23c` | `73399bcee3c2f48e6f7a70cfff297904bd4f7280595f33e9a96184a35142b615` | 762/762 across 60 suites (0/0/0), bench 18+5+15+68=106 OK, flake8 0 |

- **Impl-02 product changes** (`impl-02/source.patch`, `impl-02/diff-stat.txt`, `impl-02/git-status.txt`):
  - `RtspSinkSession.kt`: new `requestLocalTeardown()` guard `state == PLAYING` + free wire (`hasOutstandingTransaction()` false); returns `teardownRequest()` bytes else empty.
  - `SinkConnectionController.kt`: `LOCAL_TEARDOWN_TIMEOUT_MS 400L` (marker const only, zero product refs; bounded holds via no-wait best-effort pump write, no main-thread wait); `IDR_BUSY_NOTE_MIN_INTERVAL_MS 1000L`; `dropActiveConnection()` pump-return when `playSession != null`; `controlTick()` best-effort TEARDOWN write + `RTSP >> TEARDOWN local end` note, else `local TEARDOWN skipped, wire busy` / `local TEARDOWN skipped, not playing`; watchGroup reason-before-finish (`SinkConnectionController.kt:423-426` `note(if (endedByUser) "connection ended by user" else "connection closed by source")` before `finishConnectionRun`); `endSession()` unconditional on alive gen; RTP rcvbuf `1024*1024` -> `4*1024*1024` + readback note/warn; IDR busy throttled `IDR waiting, wire busy` note.
  - `H264SurfaceDecoder.kt`: `OUTPUT_HARD_STALL_MS 3000 -> 1500` (hard wedge gate only); `HARD_PENDING_FRAMES = 24` unchanged; `OUTPUT_SOFT_STALL_MS == OUTPUT_HARD_STALL_MS == 1500` now equal, sparse `inFlight>=6` at 1500ms now hard-clears vs prior 3000ms, live 0 fires.
  - `FloatingBallService.kt`: trash-drop `confirmEndConnection` -> `requestEndConnection`.
  - Tests: `ControllerTransportLifetimeTest.kt` + `P2pBindingOwnersTest.kt` buffer `1048576 -> 4194304`; new `Uxv2ResilienceTeardownTest.kt` 8 tests (`localTeardown_guardRequiresPlayingAndFreeWire`, `disconnectReason_loggedViaAppendConnectionLog`, `localTeardownTimeout_isBounded400ms`, `rtpRcvbuf_requests4MibAndToleratesClamp`, `idrBusy_keepsLatchAndThrottlesNote`, `rtpRcvbuf_setterFailure_reportsFailureWithoutPublish`, `dropActiveConnection_withPumpSession_returnsWithoutRetire`, `hardStall_thresholdIs1500ms`), XML `tests=8 skipped=0 failures=0 errors=0`.
- **Device & host discipline**: Strictly `adb -s FILFVGGQGAF6WSSW` (`ro.product.model == 9469X`, API 35). Both qualified runs passed per-run `powercfg` AC `VIDEOIDLE / STANDBYIDLE / HIBERNATEIDLE == 0x00000000`, full on-device APK SHA-256 `43c98ab9304cc089949a7677c87b6e2a5b50a3df913641235fb3e704191ff23c` pre/post, `serial FILFVGGQGAF6WSSW` + `model 9469X` + `pm path /data/app/~~df-vJrsb4adXMgV3suGQMA==/me.trinitrix.mirax-uQLC0pxTM97knodBxlqMfA==/base.apk`, `status=complete`, `errors=[]`, `cli.rc=0`, `cli.stderr` empty, M4 `source selected 1920x1200@60` (0 mismatch), `TargetIsPrimary=false` / `target_is_primary=false` on non-primary type-15 Miracast display `\\.DISPLAY89`, `topology_restore.json` `status=0` / `activePaths=1`, QDC pre/post `activePaths=1` sole `HDP-V104` primary `miracast null` SAME, primary `CURRENT 2560x1080@29 monitors=1` SAME, disk `23254986752` (01) / `23241023488` (02b), host `{"suspects":[],"listeners":[],"castConnections":[]}`, empty `adb reverse --list`, sentinel `absent`, p2p pre `Disabled/Inactive groupFormed false mGroup null`, post `InactiveState groupFormed false mGroup null`.
- **User-authorized Extend scope**: 3-path Extend with physical primary `LC133LF2L01` authorized per `uxv2-03-rtp-submit-abba-20261202.md`; disconnected host sole `HDP-V104`; zero `SDC_SAVE_TO_DATABASE` writes (script grep 0 in `tools/bench/miracast_extend.ps1`, no grep receipt retained in this run dir; relies on uxv2-03 auth + `preExtendActive`/`preExtendDatabaseCurrent` diagnostics); `preExtendActive` 2 paths + `preExtendDatabaseCurrent topologyId=4 EXTEND` already held.

## Qualified Results: 45 s Workload (`workload_v1.mp4`, Extend `1920x1200@60`)

All numbers copied verbatim from canonical `report.json` (`tools/bench/trace_summary.py`); zero hand-derived primary metrics.

| Run | APK | Run ID (`trace.csv` SHA-256) | `pes->codec` med / p95 / max (ms, `over_100`) | Active window span / frames / FPS | `source_pts_skips` loss (fps) | Wire gaps >=80 ms | `decode_dwell` p50 / p95 / max (ms) | `present_dwell` p50 / p95 (ms) | Render p50 / p95 (ms, `over_16_67` / `over_26`) |
|---|---|---|---:|---|---|---:|---:|---:|---|
| **01** | impl-02 (`43c98ab9...`) | `cbc1c0617b0c84afbdfe5913960b79ba` (`fcf92b8b...`) | **3.289 / 5.459 / 385.084** (1) | **28.925 s / 1712 / 59.153** | 0.899 | 0 | 17.633 / 21.126 / 31.058 | 4.009 / 7.503 | 16.983 / 24.847 (903 / 61) |

- **Canonical stages** (`report.json`): `numeric_events 71446`; `codec_input 3302`, `codec_output 3172`, `decoder_queued 3369`, `output_released 3172`, `packet_received 51953`, `pes_assembled 3310`, `surface_rendered 3168`.
- **Canonical drops**: `codec_input/input_starved 130`, `decoder_queued/await_idr 77`, `decoder_queued/hard_backlog_cleared 50`, `decoder_queued/idr_backlog_cleared 11`, `output_released/burst_suppressed 4`.
- **Source** (`source.json`): `Rendered 2654`, `Dropped 28`, `Corrupted 0`, `PlaybackMilliseconds 45053`, `IsEnded true`, `ScreenCount 3`, `TargetBounds 1920,0,960x600`, `TargetDeviceName \\.\DISPLAY89`, `TargetIsPrimary false`. `Dropped 28` is source-side, `Corrupted 0`, `IsEnded true`.
- **Extra** (`report.json extra_metrics`): whole-trace `decode_dwell max 3003.744 ms` (disclosed, single max; active-window max is `31.058 ms` above); `max_queue_depth 24`; `rtp duplicate_count 20`, `missing_seq 0`, `reordered 0`.
- **Extend/topology** (`report.json` + `topology_pre.json` + `topology_restore.json` + `extend_result.json`): `topology_pre pathCount 1 modeCount 3`; `extend setStatus 0 usedFallback false activePaths 3 distinctSources 3 distinctTargets 3`, Miracast `DISPLAY89 1920x1200@60 non-primary baseTechnology 15`; `restore status 0 activePaths 1`; `prefs_unchanged true`, pre/post `d8a20ab88aa9e53a1b89bdb7f7e1190d157a856bfc5b91ad5714ed817440b680`.

## Qualified Results: Input Probe (`latency_probe.py --enable-cast-input`)

All numbers copied verbatim from canonical `latency_report.json` (single Android `CLOCK_MONOTONIC` for `uibc_rtt`). Host dispatched 14 taps (`tap_dispatch.json` indices 0-13); `uibc_rtt` matched 14 samples; `win_oneway` 15 samples; `gestures` 15 (`latency_report.json:130`) = `self_events` 15 / `win_oneway` 15 vs `uibc_events` 14 / taps 14 (`stimulus.json:13,141`).

| Run | APK | Run ID (`trace.csv` SHA-256) | Cast input (taps) | **`uibc_rtt` `input->surface` p50 / p95 (ms, n)** | `rx_stage0_to_6` p50 / p95 (ms, n) | `pes->codec` med / p95 (ms) | Active FPS |
|---|---|---|---|---:|---:|---:|---:|
| **02b** | impl-02 (`43c98ab9...`) | `f930a2458e97532406fc96e784171c5c` (`62085e4d...`) | `already_on` `On->On` rc0 `keyword` (14) | **201.839 / 557.868** (14) | **67.767 / 77.712** (14) | 3.415 / 5.702 | 46.38 |

- **Canonical stages**: `numeric_events 42445`; `codec_input 2976`, `codec_output 2976`, `decoder_queued 3019`, `output_released 2976`, `packet_received 24505`, `pes_assembled 3019`, `surface_rendered 2974`.
- **Canonical drops**: `decoder_queued/invalid_config 43`, `output_released/burst_suppressed 2`; `hard_backlog_cleared` absent = 0.
- **Active window**: `span_s 20.979`, `render_frames 974`, `render_fps 46.38`, `pes_count 974`, `pes_fps 46.427`. Probe active 46 fps is stimulus-driven, not workload comparison.
- **`source_pts_skips`**: `estimated_fps_loss 15.11`, `estimated_skipped_frames 317`, `max_ms 44.133`, `over_25ms 315`.
- **Wire gaps**: `count_ge_80ms 0`, `packets 12644`, `missing 0`, `reordered 0`, `duplicate 0`.
- **Receiver**: render `p50 17.991 p95 39.199 over_16_67 543 over_26 314`; decode `p50 19.744 p95 24.915 max 36.17`; present `p50 4.112 p95 9.058 max 17.621`.
- **Cast input** (`cast_input_result.json`): `method already_on`, `initialState On`, `finalState On`, `returncode 0`, `matchedBy keyword`, `enabled true`, `matched true`.
- **Extend/topology**: `topology_pre pathCount 1 modeCount 3`; `extend setStatus 0 usedFallback false activePaths 3 distinctSources 3 distinctTargets 3`, Miracast `DISPLAY89 1920x1200@60 non-primary`; `restore status 0 activePaths 1`; `prefs_unchanged false`, pre `7696dd6e5e58efe4264d45a65a9b95ec35fdab7956d4dbec2fa6cf566cfb9fa9` -> post `d8a20ab88aa9e53a1b89bdb7f7e1190d157a856bfc5b91ad5714ed817440b680` (pre inferred leftover from excluded `591d`, no direct prefs receipt in excluded `post/` which is empty; post equals canonical; gates PASS).

## TEARDOWN / Resilience Evaluation

### Local TEARDOWN sequence (verbatim logcat order)

| Run | `RTSP >> TEARDOWN local end` | `connection ended by user` | `P2P group down` | Skipped / send-failed |
|---|---|---|---|---|
| **01** | `post/logcat-teardown.txt:288` `12-03 10:58:37.473` | `:289` `12-03 10:58:37.502` | `:290` `12-03 10:58:38.507` | `local TEARDOWN skipped` 0, `send failed` 0 |
| **02b** | `post/logcat-teardown.txt:412` `1434805.549` | `:413` `1434805.576` | `:414` `1434806.082` | `local TEARDOWN skipped` 0, `send failed` 0 |

- **History**: `post/history-newest-run.txt` contains `connection ended by user` count 1 in both runs (01 `startedAt 2026-12-03T10:57:27.224000`, 02b `startedAt 2026-12-03T11:05:20.724000`; file uses verbatim `\n` / `\u003d` escaping). Live-01 history count 0 in both runs (workload `history-newest-run.txt` in-file grep 0; probe `post/history-newest-run.txt` absent, 0 by absence not in-file 0; ordering defect: `finishConnectionRun` before reason note; impl-02 fixes to reason-before-finish at `SinkConnectionController.kt:423-426`).
- **Wire shape**: no TEARDOWN byte dump beyond the 1-line note; wire bytes are `RtspSinkSession.kt:311-314` `teardownRequest()` (`TEARDOWN <presentationUrl> RTSP/1.0` + `Session:` + CSeq via `request()`).

### Hard-stall AC (`OUTPUT_HARD_STALL` path)

- **AC definition**: `#105` hard-stall zero counts the `OUTPUT_HARD_STALL` log path only. `hard stall` (case variants) grep count 0 in both `post/logcat-teardown.txt` files = **PASS**.
- **`hard_backlog_cleared = 50` in 01 is not a hard-stall trigger**: it is `HARD_PENDING_FRAMES` backlog clear (`HARD_PENDING_FRAMES = 24` unchanged), genuine 500 ms+ hitch, not a false trigger of tightened `1500 ms`:
  - 01 `:136` `present hitch gap_ms=524 ready=1 pending=23 in=1161 out=1153`
  - 01 `:138` `10:57:57.061 hard backlog; wait for IDR` + `:139` `RTSP >> IDR refresh` + `:141` `keyframe queued 54085 idr_to_keyframe_ms=33`
  - 01 `:143` `10:57:57.526 hard backlog; wait for IDR` then `awaitIdr true` drain + `:151` `keyframe queued 58587` recovery
  - Canonical `max_queue_depth 24` matches the `24`-frame wedge gate; trace `hard_backlog_cleared 50` (stage `decoder_queued`) in 01, 0 in 02b.
- **Tightened `1500 ms` did not false-fire** on sparse-desktop gaps; no `OUTPUT_HARD_STALL` in either run.

### RTP rcvbuf / IDR

- **rcvbuf**: both runs `:51` `W MiraxSink: RTP rcvbuf readback 8388608 exceeds requested 4194304`; no `RTP rcvbuf requested=` info line (inferred kernel doubling `4194304*2=8388608`). Warn-only, accepted.
- **IDR refresh**: 01 `:139` late (post-backlog, `CSeq: 5` 200 OK at `:140`); 02b `:60` early (`CSeq: 5` 200 OK at `:62`, `keyframe queued 3787 idr_to_keyframe_ms=838` at `:65`). `IDR waiting, wire busy` count 0 in both runs (throttled note never needed).

## Excluded Attempts & Coverage Limits

- **Excluded `591d245ce1ca1872f9ef1811143e6b79` probe (`02-probe`, `cli.rc=1`)**: `cast_enable_input.ps1` exceeded 35 s python timeout (`TimeoutExpired` in `latency_probe.py _enable_cast_input`, `cli.stderr:26-27`); `cast_pane.png` + `cast_pane-after.png` exist but `cast_input_result.json` never written; Extend `setStatus=0` `DISPLAY89 1920x1200@60 non-primary` reached; `topology_restore.json status=0 activePaths=1`; no TEARDOWN/stimulus/trace phase reached; not a product failure. `reason.txt` preserved; cleanup `force-stop Mirax` + `adb reverse --remove-all` (was `UsbFfs tcp:38479`) + `sentinel absent` + `p2p InactiveState mGroup null groupFormed false` + `QDC activePaths=1 sole HDP-V104` + `primary CURRENT 2560x1080@29` (indirect evidence via `reason.txt:4` + 02b `pre/` receipts, not via excluded `post/` which is empty). Retried in fresh dir `02b-probe-retry` per spec; this dir preserved as-is.
- **Superseded live-01 (impl-01, frozen, not qualification)**: `d41e9d4f64ff27485a6ce0b891ef8b24` workload + `8a93419bfc07df714bb28cb82e4a1832` probe, 2/2 `cli.rc=0`, but history `connection ended by user` count 0 due to ordering defect (finish before note; workload in-file grep 0, probe `post/history-newest-run.txt` absent = 0 by absence). Impl-02 supersedes with reason-before-finish.
- **Unverified / Limits**: `displayed_pixels_verified = false` in both canonical JSONs (panel photon `N/A (software timestamps only; no camera)`, no camera); no TEARDOWN byte dump beyond 1-line note (wire shape `RtspSinkSession.kt:311-314`); history escaping quoted verbatim; 01 whole-trace `decode max 3003.744 ms` disclosed (active-window max `31.058 ms`); 02b probe active `46.38 fps` is stimulus-driven, not a workload FPS claim.
- **Raw evidence root**: `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-05-resilience-teardown-20261202-01/{impl-01,impl-02,live-01,live-02}` and `C:/Users/User/AppData/Local/Temp/opencode/mirax/mirax_smoke_{cbc1c0617b0c84afbdfe5913960b79ba,f930a2458e97532406fc96e784171c5c,591d245ce1ca1872f9ef1811143e6b79}`.
