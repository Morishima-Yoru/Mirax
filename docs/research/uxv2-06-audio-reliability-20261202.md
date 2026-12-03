# UX-V2 06 (#106): Audio Reliability Mute

**Verdict: `accepted` for impl-fix01 audio-reliability bundle (video/input no-regression; audio path proves no-crash / no-dropout-log only, audible UNKNOWN, not claimed).** Qualified runs: **2/2** live Extend `1920x1200@60` non-primary runs (1x 45 s `workload_v1.mp4` + 1x `latency_probe.py --enable-cast-input` n14). Unit: **775/775 across 61 suites (0 fail/err)** incl 13 new `Uxv2AudioReliabilityTest` tests. Video/input show no-regression per parent judgment (active-window spans differ, whole-trace and drops favor new, see limits); audio `acceptedFrames=0` in both generations, so live proves absence of crash/dropout logs, not audible output.

## Scope, Pins & Policy Record

- **Spec / Ticket**: `Morishima-Yoru/Mirax#100`, Ticket `#106` (`ply/checkpoint-20261129` HEAD `56b8fdc8bdc92d8a290e7251c60b0e2ce963a2e9`).
- **Candidate** (local archive `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-06-audio-20261203-01/`):

| Arm | Tree | Debug APK SHA-256 | Pre-assembly offline gate |
|---|---|---|---|
| **Impl-fix01 (qualified)** | `56b8fdc` + uncommitted 5 files 273+/11- +1 new test (365 lines) | `cc37a5854b8834a7726ca6646117807c0f0e223d64f7affe4e001354464fe0ae` | 775/775 across 61 suites (0/0/0); new `Uxv2AudioReliabilityTest` 13/0/0/0; bench pytest 145 passed + 132 subtests + flake8 0 (impl v1 evidence, unchanged by fix01 except +2 focus tests) |

- **Impl-fix01 product changes** (`impl-fix01/source.patch`, `impl-fix01/diff-stat.txt`, `impl-fix01/git-status.txt`):
  - `RtspSinkSession.kt`: new `audioMuted` var + `microsoft_audio_mute` parse (mute/muted/on/true/1 case-insensitive; unmute/off/false/0/supported/none/empty stay false); latency/format untouched.
  - `SinkConnectionController.kt`: pump polls `session.audioMuted` -> `audioPlayer.setMuted` + `source audio muted=` note on change; `audioSessionId` var + null/mismatch re-snapshot + `noteWarn`; `resolveAudioManager` seam + `publishAudioManager()` in `sync()` + `resetAudioManagerForTest()`; demux `setAudioDropListener` -> rate-limited `noteWarn`.
  - `LpcmAudioPlayer.kt`: `setMuted` keeps value + coalesced `applyMuteToOwned` on lifecycle path; `AndroidPcmOutput` 2x buffer (`doubledBufferSize` overflow-safe) + `setVolume` mute + `underrunCount` in `observeClock` + `AudioFocusOwner` seam (`request()` in start, `abandon()` in close; `SystemAudioFocusOwner` via `AudioManager` + `GAIN_TRANSIENT`/`USAGE_MEDIA`); `NO_PROGRESS` kill retained with `underruns=` detail.
  - `MpegTsDepacketizer.java`: `AudioDropReason` (`TEI_RESET/CC_RESET/BAD_STARTCODE/BAD_LENGTH/BAD_LPCM_HEADER/UNKNOWN_PID`) counters + 10 s per-reason rate-limit listener + `setClockMsForTest`.
  - `AudioDiagnostics.kt`: `muted` + `underrunCount` in snapshot/clock.
  - Tests: new `Uxv2AudioReliabilityTest.kt` 13 tests (`audioMute_parsesTrueAndFalseValues`, `audioMute_doesNotChangeLatencyOrFormat`, `setMuted_togglesBothWaysAndSurfacesInSnapshot`, `setMuted_survivesRestartOnReplacementOutput`, `sessionId_restartSurvival_resyncsToReplacement`, `doubledBufferSize_is2xAndOverflowSafe`, `underrunCount_surfacesVia10sSnapshotPath`, `audioFocus_requestedInStartAndAbandonedInClose`, `audioFocus_nullManagerIsNoOp`, `audioFocus_syncPublishesManagerAndResetClearsIt`, `audioDropCounters_countEachReasonAndRateLimitWarns`, `audioDropCounters_unknownPidWhenPmtLacksLpcm`, `audioDropCounters_validPcmStillDelivers`), XML `tests=13 skipped=0 failures=0 errors=0`. Footnote: `audioFocus_requestedInStartAndAbandonedInClose` is seam-contract only (exercises `FakeFocus` counters, never calls `AndroidPcmOutput.start()`/`close()`); real focus grant remains unobserved live, risk low (2 lines).
- **Device & host discipline**: Strictly `adb -s FILFVGGQGAF6WSSW` (`ro.product.model == 9469X`, API 35). Both qualified runs passed per-run `powercfg` AC `VIDEOIDLE / STANDBYIDLE / HIBERNATEIDLE == 0x00000000`, full on-device APK SHA-256 `cc37a5854b8834a7726ca6646117807c0f0e223d64f7affe4e001354464fe0ae` pre/post, `serial FILFVGGQGAF6WSSW` + `model 9469X` + `pm path /data/app/~~eCU1M0JhAAP5ocCdueXoQg==/me.trinitrix.mirax-V3iFLto0MPdM2LaJGgRtMg==/base.apk`, `status=complete`, `errors=[]`, `cli.rc=0`, `cli.stderr` empty, M4 `source selected 1920x1200@60`, workload `TargetIsPrimary=false` / `target_is_primary=false` on non-primary type-15 Miracast `\\.DISPLAY90` (source.json/report.json), probe `primary false` on non-primary type-15 Miracast `\\.DISPLAY91` (extend_result.json:120; probe has no source.json), `topology_restore.json` `status=0` / `activePaths=1`, QDC pre/post `activePaths=1` sole `HDP-V104` primary `miracast null` SAME, empty `adb reverse --list`, sentinel `absent`, p2p `InactiveState groupFormed false mGroup null`, `prefs_unchanged true` pre/post `d8a20ab88aa9e53a1b89bdb7f7e1190d157a856bfc5b91ad5714ed817440b680`.
- **Extend scope**: workload 2-path Extend (Miracast `DISPLAY90` non-primary + physical `HDP-V104` primary), probe 3-path Extend (Miracast `DISPLAY91` non-primary + `LC133LF2L01` + `HDP-V104`); both `1920x1200@60` non-primary type-15, 3-path authorized per uxv2-05 precedent; zero `SDC_SAVE_TO_DATABASE` writes (no per-run grep receipt in `live01/`, same as uxv2-05); disconnected host sole `HDP-V104`.

## Qualified Results: 45 s Workload (`workload_v1.mp4`, Extend `1920x1200@60`)

All numbers copied verbatim from canonical `report.json` (`tools/bench/trace_summary.py`); deltas are non-canonical arithmetic reference only.

| Run | APK | Run ID (`trace.csv` SHA-256) | `pes->codec` med / p95 / max (ms, `over_100`) | Active window span / frames / FPS | `source_pts_skips` loss (fps) | Wire gaps >=80 ms | `decode_dwell` p50 / p95 / max (ms) | `present_dwell` p50 / p95 (ms) | Render p50 / p95 (ms, `over_16_67` / `over_26`) |
|---|---|---|---:|---|---|---:|---:|---:|---|
| **01** | impl-fix01 (`cc37a585...`) | `1876ac4191b37623eb9360650ab01d7c` (`511c7fc7...`) | **3.566 / 5.722 / 20.868** (0) | **50.89 s / 2967 / 58.283** | 1.906 | 0 | 18.694 / 21.965 / 41.837 | 4.194 / 9.115 | 16.483 / 34.49 (1447 / 376) |
| B1 ref (`cbc1`, uxv2-05) | impl-02 (`43c98ab9...`) | `cbc1c0617b0c84afbdfe5913960b79ba` (`fcf92b8b...`) | 3.289 / 5.459 / 385.084 (1) | 28.925 s / 1712 / 59.153 | 0.899 | 0 | 17.633 / 21.126 / 31.058 | 4.009 / 7.503 | 16.983 / 24.847 (903 / 61) |

- **Canonical stages** (`report.json`): `numeric_events 42719`; `codec_input 3244`, `codec_output 3244`, `decoder_queued 3246`, `output_released 3244`, `packet_received 23252`, `pes_assembled 3246`, `surface_rendered 3243`.
- **Canonical drops**: `decoder_queued/invalid_config 2`, `output_released/burst_suppressed 1` (vs B1 `input_starved 130 / await_idr 77 / hard_backlog_cleared 50 / idr_backlog_cleared 11 / burst_suppressed 4`).
- **Whole trace**: `3243 f / 58.261 s / 55.646 fps` (vs B1 `50.849`, delta `+4.797`); static dilution `delta 2.637 head 0.0 s tail 7.371 s`; active `pes 2964 / 58.243 fps`.
- **Source** (`source.json`): `Rendered 2699`, `Dropped 0`, `Corrupted 0`, `PlaybackMilliseconds 45051`, `IsEnded true`, `ScreenCount 2`, `TargetBounds -1920,0,960x600`, `TargetDeviceName \\.\DISPLAY90`, `TargetIsPrimary false` (vs B1 `2654/28/0/45053/true/3`; source drops `28 -> 0`).
- **Wire**: `packets 22927`, `missing 0`, `reordered 0`, `duplicate 0`, `count_ge_80ms 0`; extra `rtp packets 23252` same zeros; `first_pes_to_first_codec 42.79 ms`.
- **Extra** (`report.json extra_metrics`): render `p50 16.796 p95 35.669 p99 43.087 max 76.998 mean 17.971 over 1648/569`; decode whole `p50 18.718 p95 22.008 max 49.029` (vs B1 whole max `3003.744`); present whole `p50 4.14 p95 8.986`; `max_queue_depth 1` (vs B1 `24`); `pes_pts_delta p50 16.667 p95 33.333 max 50.0`.
- **`source_pts_skips`**: `samples 2963 p50 16.667 p95 16.667 max 50.0 over_25 95 skipped 97 loss 1.906` (source-side skips, not receiver drops).
- **Extend/topology**: `topology_pre pathCount 1 modeCount 3`; `extend setStatus 0 usedFallback false activePaths 2 distinctSources 2 distinctTargets 2`, Miracast `DISPLAY90 1920x1200@60 non-primary baseTechnology 15`; `restore status 0 activePaths 1`.
- **FIN**: `cli.stdout:21` `[collector] Complete FIN promoted: .../trace_1876ac4191b37623eb9360650ab01d7c.csv`.
- **FPS ruling (parent)**: active `-0.87 fps (-1.5%)` is confounded by span mismatch (`50.89 s` vs `28.925 s`) plus higher source-side PTS-skip loss (`1.906` vs `0.899`) plus path-count asymmetry (new 2-path `DISPLAY90` vs B1 3-path `DISPLAY89`); whole-trace `+4.797`, source drops `28 -> 0`, wire `0/0`, burst `4 -> 1`, decode whole-max `3003.744 -> 49.029`, queue depth `24 -> 1` all favor new. `#106` is not a performance ticket (no A-B-B-A required); AC is no-regression, judged **non-regression**.

## Qualified Results: Input Probe (`latency_probe.py --enable-cast-input`)

All numbers copied verbatim from canonical `latency_report.json` (single Android `CLOCK_MONOTONIC` for `uibc_rtt`). Host dispatched 14 taps; `uibc_rtt` matched 14 samples; `win_oneway` 15 samples; `gestures` 15.

| Run | APK | Run ID (`trace.csv` SHA-256) | Cast input (taps) | **`uibc_rtt` `input->surface` p50 / p95=max (ms, n)** | `input->first_rtp` p50 / max (ms, n) | `rx_stage0_to_6` p50 / max (ms, n) | `pes->codec` med / p95 (ms) | Active FPS |
|---|---|---|---|---:|---:|---:|---:|---:|
| **02** | impl-fix01 (`cc37a585...`) | `a948a78f49240b31298d43d575fac1eb` (`c0b5806c...`) | `OcrAlreadyOn` `On->On` rc0 `ocr` (14) | **186.899 / 521.145** (14) | **124.17 / 336.432** (14) | **65.192 / 184.714** (14) | 3.749 / 6.104 | 46.295 |
| B2 ref (`f930`, uxv2-05) | impl-02 (`43c98ab9...`) | `f930a2458e97532406fc96e784171c5c` (`62085e4d...`) | `already_on` `On->On` rc0 `keyword` (14) | 201.839 / 557.868 (14) | 132.157 / 485.568 (14) | 67.767 / 77.712 (14) | 3.415 / 5.702 | 46.38 |

- **Key parity note (parent-verified)**: at `n=14`, `max == p95` in both arms (new `521.145/521.145`, B2 `557.868/557.868`), so `p50/max` vs `p50/p95` labels are numerically identical; comparison is apples-to-apples.
- **Full `uibc_rtt`**: `input->codec_input p50 164.454 max 497.626`, `input->pes p50 161.752 max 494.112`, `present_dwell p50 3.389 max 8.098`; `win_oneway win_present->surface p50 134.181 max 145.769 mean 132.775` (vs B2 `140.172`), `rx p50 78.024`, `present p50 8.221`, `drift 0.744 uncertainty 9.032`.
- **Canonical stages**: `numeric_events 45372`; `codec_input 3504`, `codec_output 3493`, `decoder_queued 3500`, `output_released 3493`, `packet_received 24392`, `pes_assembled 3500`, `surface_rendered 3490`.
- **Canonical drops**: `codec_input/input_starved 11`, `decoder_queued/invalid_config 7`, `output_released/burst_suppressed 3`; `first_pes_to_first_codec 100.84 ms`.
- **Active window**: `span_s 19.959`, `render_frames 925`, `render_fps 46.295`, `pes 925 / 46.345`. Probe active ~46 fps is stimulus-driven, not a workload FPS claim.
- **`source_pts_skips`**: `loss 15.432`, `skipped 308`, `max 46.589`, `over_25 307`.
- **Wire gaps**: `count_ge_80ms 0`, `packets 12159`, all zero.
- **Receiver**: render `p50 17.932 p95 39.139 max 112.408 over 527/315`; decode `p50 19.912 p95 24.699 max 34.454`; present `p50 4.126 p95 8.959`.
- **Cast input** (`cast_input_result.json`): `method OcrAlreadyOn`, `initialState On`, `finalState On`, `returncode 0`, `matched true`, `matchedBy ocr`, `enabled true`, `dismissedToasts 0`.
- **Extend/topology**: `topology_pre pathCount 1 modeCount 3`; `extend setStatus 0 usedFallback false activePaths 3 distinctSources 3 distinctTargets 3`, Miracast `DISPLAY91 1920x1200@60 non-primary baseTechnology 15`; `restore status 0 activePaths 1`; `prefs_unchanged true`.

## Audio Evaluation

- **Diagnostic shape (both runs, verbatim)**: every sample `sessionId=1`, `muted=false`, `acceptedFrames=0`, `underrunCount=null`, `clock NOT_MEASURED`, `SOURCE_PTS_MISSING`, `NO_AV_MARKER`, queues/inflight zero; `outputEpoch null -> 1` after init. Workload `logcat.txt` x6 (`:59/:97/:127/:158/:189/:219`); probe `logcat_monotonic.txt` x8 (`:59/:132/:167/:208/:294/:357/:420/:462`).
- **`acceptedFrames=0` in both generations (disclosed)**: B1 `cbc1` `logcat.txt` shows the same zero-frame x6 (old schema without `muted`/`underrunCount` fields). Live therefore evidences only **no-crash / no-dropout-log**; it does **not** evidence audible output, parity, or sync quality. Audible = **UNKNOWN, not PASS**.
- **Silence of corroborating logs (grep-verified)**: `MiraxAudio` 0, `AudioDrop` 0, `AudioFocus|focus` 0, `FATAL|AndroidRuntime|crash` 0 in both log files. Zero-log is consistent with no-dropout but proves nothing audible on its own.
- **Unexercised live paths (disclosed)**: source never sent `microsoft_audio_mute` in either run (`muted=false` throughout), so the mute wire value is proven by unit tests only, not against real Windows; `request()/abandon()` emit no log lines by design and no `dumpsys` focus receipt was captured, so on-device focus grant is unobserved (seam contract + null no-op + publish/reset covered by unit tests).
- **Missing sync anchors**: `SOURCE_PTS_MISSING` + `NO_AV_MARKER` in every sample; any A/V-sync claim is **UNKNOWN, not PASS**.
- **Audio verdict**: `no-regression on crash/dropout-log only`. No audibility, no quality, no sync claim.

## Excluded Attempts & Coverage Limits

- **Excluded attempts**: none in `live01/` (only `01-workload` + `02-probe`, both qualified, no retry dirs).
- **Video/input limits**: active-window span mismatch (`50.89 s` vs `28.925 s`) plus path-count asymmetry (new 2-path `DISPLAY90` vs B1 3-path `DISPLAY89`) confounds active-FPS comparison; probe is 3-path vs 3-path (`DISPLAY91` vs `DISPLAY89`); parent rules non-regression on whole-trace/drops/wire/queue evidence (non-perf ticket, no A-B-B-A required).
- **Audio limits**: zero-frame both gens; no audible verification; `workload_v1.mp4` audio-track presence UNKNOWN (`ffprobe` missing on host); mute wire value vs real Windows unverified; focus grant unobserved; no byte/packet-level audio-wire dump; sync anchors absent.
- **Hygiene**: `git diff --check` fails on trailing whitespace (CRLF-mixed new lines in `LpcmAudioPlayer.kt` / `MpegTsDepacketizer.java` / `RtspSinkSession.kt`); accepted as-is to preserve the qualified APK bytes.
- **Photon limits**: `displayed_pixels_verified = false` in both canonical JSONs (panel photon `N/A (software timestamps only; no camera)`, no camera).
- **UNKNOWN / N/A policy**: every UNKNOWN or N/A above is **not** a PASS.
- **Raw evidence root**: `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-06-audio-20261203-01/{impl,impl-fix01,live01}` and `C:/Users/User/AppData/Local/Temp/opencode/mirax/mirax_smoke_{1876ac4191b37623eb9360650ab01d7c,a948a78f49240b31298d43d575fac1eb}`.
