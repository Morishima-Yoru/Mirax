# UX-V2 07 (#107): Cursor, Power, Thermal & Picture UX

**Verdict: `accepted` for fallback-only scope (copy-pixel cursor fallback + session completion/no-crash + parent non-regression); full `0x02` XOR left open, no performance claim.** Both live Extend `1920x1200@60` runs qualified (one 45 s `workload_v1.mp4`, one Cast-input probe). Offline unit tests passed **782/782 across 61 suites**. Live acceptance covers session completion, Wi-Fi lock acquire/release, and the parent ruling on active workload FPS and sampled UIBC RTT. It does not close the unobserved feature checks below.

## Scope, Pins & Policy Record

- **Spec / ticket**: `Morishima-Yoru/Mirax#100`, Wave 2 B3+B5 `#107` (`cursor-power-thermal-ux`), [frozen spec](ux-v2-goal-prompt-20261202.md#L30). Branch `ply/checkpoint-20261129`, HEAD `b6896555640d18207e473fec017ce90fa35b61a3`.
- **Candidate**: HEAD plus 20 uncommitted files (693 insertions, 257 deletions), pinned by `impl/{source.patch,diff-stat.txt,git-status.txt}`. Debug APK SHA-256 `6aeca5126af40584f5613c5761b64b5899a08a55603674608f7d4381a6700c9c`. `impl/unit-test-totals.txt`: 61 suites, 782 tests, 782 passed, 0 failures/errors/skips; `unit-gradle.exit.txt` and `assemble-gradle.exit.txt` both `0`.
- **Reference**: [accepted #106 impl-fix01](uxv2-06-audio-reliability-20261202.md), debug APK SHA-256 `cc37a5854b8834a7726ca6646117807c0f0e223d64f7affe4e001354464fe0ae`; its workload and probe are compared separately below.
- **Policy**: Observer OFF; reuse frozen `run_live_trial.py` and `tools/bench/latency_probe.py` receipts. Metrics come from the canonical `trace_summary.py` and `latency_probe.py` outputs; labeled arithmetic deltas are comparison notes. #107 is a function/no-regression ticket, not an A-B-B-A performance qualification. `UNKNOWN` and `N/A` are not PASS. The supplied #107 offline receipts are for Gradle unit tests and assembly; `tools/bench` gate is approved reuse of #106 `impl/bench-totals.txt` (`pytest` 145 passed + 132 subtests, `flake8` 0) on unchanged inputs (`git diff --name-only 56b8fdc HEAD -- tools/bench` empty, worktree clean, last bench change `d8e1232`).

**Frozen diff (`impl/diff-stat.txt`), by boundary:**

- **Product (12)**: `app/src/main/AndroidManifest.xml`; under `app/src/main/java/me/trinitrix/mirax`, `PictureActivity.kt`, `session/PicturePlacement.kt`, `session/PictureTouchMap.kt`, `session/SessionTypes.kt`, `wfd/CursorChannel.kt`, `wfd/DebugOverlayView.kt`, `wfd/H264SurfaceDecoder.kt`, `wfd/MicrosoftCursorChannel.kt`, `wfd/SinkConnectionController.kt`; `app/src/main/res/values/strings.xml` and `app/src/main/res/values-zh-rTW/strings.xml`.
- **Tests (7)**: under `app/src/test/java/me/trinitrix/mirax`, `session/PicturePlacementTest.kt`, `wfd/ControllerTransportLifetimeTest.kt`, `wfd/H264DecoderCodecInputSeamTest.kt`, `wfd/H264DecoderDrainCadenceTest.kt`, `wfd/MicrosoftCursorChannelTest.kt`, `wfd/MicrosoftCursorPacketsTest.kt`, `wfd/P2pBindingOwnersTest.kt`.
- **Docs (1)**: `docs/adr/0003-picture-scale.md` records centered native-size placement and cropping outside the panel.

**Parent-verified run gates (both PASS):**

- **Preflight and identity**: AC `VIDEOIDLE`, `STANDBYIDLE`, `HIBERNATEIDLE` each `0x00000000`. Serial `FILFVGGQGAF6WSSW`, TCL model `9469X` (API 35), `pm path` `/data/app/~~wwWj5wFI5x93tkYYepYvjg==/me.trinitrix.mirax-Jz79ISda_m4s7e1ypVwRxA==/base.apk`. Pre/post device SHA-256 matched the candidate above; `prefs_unchanged=true`, pre/post SHA-256 `d8a20ab88aa9e53a1b89bdb7f7e1190d157a856bfc5b91ad5714ed817440b680`.
- **Completion**: `summary.json` has `status=complete`, `errors=[]`; `cli.rc=0`, `cli.stderr` empty. Workload FIN promotion is explicit at `live01/01-workload/cli.stdout:21` (`Complete FIN promoted`). Probe `cli.stdout` points to `latency_report.json`; its completed summary and `trace.csv` are the probe's post-FIN artifacts (`tools/bench/latency_probe.py:1324-1349`).
- **Extend and cleanup**: Source selected `1920x1200@60` in workload `logcat.txt:23` and probe `logcat_monotonic.txt:23`; non-primary type-15 Miracast, `DISPLAY92` on 2 paths (workload) and `DISPLAY93` on 3 paths (probe). Both `topology_restore.json` receipts show `status=0`, `activePaths=1`. Pre/post `InspectMiracast.stdout` shows the same sole primary `HDP-V104`, `miracast=null`; reverse list empty, sentinel absent, P2P `InactiveState`, `groupFormed=false`, `mGroup=null` after cleanup.

## Qualified Results: 45 s Workload (`workload_v1.mp4`, Extend `1920x1200@60`)

Canonical `report.json` files: 01 `1facf8fb6a14240571b8ca54b0399afb` (trace SHA-256 `099af80f027ae68c62c2e6a6a59c8767cfa1f5e1064e667a4296c2e422f4c093`), #106 `1876ac4191b37623eb9360650ab01d7c` (trace SHA-256 `511c7fc74f6aa411d058ea8857805b3c268d3df705c1198ddaa3f57530cc9818`).

| Metric | 01 candidate | #106 reference |
|---|---:|---:|
| Active render (frames / span s / fps) | **1916 / 32.89 / 58.224** | 2967 / 50.89 / 58.283 |
| Active PES fps | 58.194 | 58.243 |
| Whole-trace render (frames / span s / fps) | 2967 / 59.747 / 49.643 | 3243 / 58.261 / 55.646 |
| `source_pts_skips` estimated fps loss | 1.946 | 1.906 |
| Source rendered / dropped / corrupted | 2162 / 378 / 0 | 2699 / 0 / 0 |
| Active wire gaps >=80 ms (count / total / max / median ms) | 3 / 356.078 / 166.764 / 99.113 | 0 / 0.0 / null / null |
| Active wire missing sequence / reordered | 0 / 0 | 0 / 0 |
| `pes->codec` median / p95 / max ms (`over_100_ms`) | 3.568 / 5.671 / 36.341 (0) | 3.566 / 5.722 / 20.868 (0) |
| Trace drops `invalid_config` / `burst_suppressed` | 6 / 2 | 2 / 1 |
| Whole render interval p50 / p95 ms (`over_16_67ms` / `over_26ms`) | 16.803 / 35.985 (1507 / 583) | 16.796 / 35.669 (1648 / 569) |
| Whole decode / present dwell p50 / p95 ms | 18.829 / 22.175; 4.118 / 9.082 | 18.718 / 22.008; 4.14 / 8.986 |

- **Source and trace**: `IsEnded=true`, `ScreenCount=2`, `TargetIsPrimary=false` in both workload arms (`DISPLAY92` vs `DISPLAY90`). Candidate `numeric_events=39553`. Dwell and interval rows are from `extra_metrics`. The wire row is active-window only; the whole-trace `extra_metrics.rtp.missing_seq_count` is `4` vs `0`.
- **Parent ruling**: Active render **non-regression** (`-0.059 fps`, non-canonical delta). Lower whole-trace FPS, extra wire gaps, and drop counts are disclosed, not explained away or treated as improvements. Window and source differences limit attribution (see Coverage Limits).

## Qualified Results: Input Probe (`latency_probe.py --enable-cast-input`)

Canonical `latency_report.json` files: 02 `a2e3d962d593d183e43efd8a028da423` (trace SHA-256 `dc4acb01b0eca845c9f827d5648f50971e3d4a503b2f8314d96bb9c0a7288bb0`), #106 `a948a78f49240b31298d43d575fac1eb` (trace SHA-256 `c0b5806c0a52fd3175644bc6b964096edae521999c525c0b79765dda9fd029ff`). UIBC RTT uses Android `CLOCK_MONOTONIC`. Both arms had 15 gestures and 14 matched samples; p95 equals max for the reported UIBC timings.

| Metric | 02 candidate | #106 reference |
|---|---:|---:|
| `uibc_rtt` input to surface p50 / p95=max ms (n) | **141.729 / 526.272 (14)** | 186.899 / 521.145 (14) |
| Input to surface mean / min ms | 185.23 / 126.578 | 235.536 / 161.97 |
| Input to codec input p50 / p95 ms | 122.37 / 506.648 | 164.454 / 497.626 |
| Input to first RTP p50 / p95 ms | 82.691 / 243.826 | 124.17 / 336.432 |
| RX stage 0 to 6 p50 / p95 ms | 60.096 / 311.627 | 65.192 / 184.714 |
| `pes->codec` median / p95 ms | 3.499 / 6.116 | 3.749 / 6.104 |
| Active render (frames / span s / fps) | 611 / 12.951 / 47.101 | 925 / 19.959 / 46.295 |
| Whole-trace render fps; active wire gaps >=80 ms | 42.334; 0 | 41.147; 0 |
| Trace drops `input_starved` / `invalid_config` / `burst_suppressed` | 8 / 2 / 10 | 11 / 7 / 3 |

- **Cast input**: both `cast_input_result.json` receipts report `OcrAlreadyOn`, `On -> On`, `returncode=0`, `matchedBy=ocr`.
- **Parent ruling**: Sampled UIBC RTT **non-regression**. Non-canonical deltas: p50 **-45.17 ms**, p95 **+5.127 ms**. This is a lower observed median and a slightly higher tail, not a latency improvement claim. Probe FPS reflects the stimulus, not workload performance.

## Cursor, Power, Thermal, Overlay & ACTUAL Evaluation

Log references below are line numbers in each run's `post/logcat-full.txt` under `live01/`. Both full logs had zero matches for `FATAL EXCEPTION`, `AndroidRuntime`/`MiraxSink` fatal, or Mirax force-finish.

- **Cursor**: The channel keeps the latest same-epoch point before the first shape. Once shape and geometry are ready, same-epoch moves update `translationX`/`translationY` without submitting `LayoutParams` or calling `requestLayout`; shape and geometry take the separate sizing path. Masked PNG `0x02` retains the wire type and resource caps; the Android fallback draws copy pixels only and does not advertise full XOR (fallback-only scope, full XOR left open). Both runs logged advertised/binding diagnostics only: hardware cursor on `19002` (01:2802, 02:2390) and `MiraxCursor` binding `epoch=1` with `Libcore setsockoptIfreq method unavailable` (01:2835, 02:2404). Those lines are not successful delivery or interface binding; they do not show a move, shape delivery, or real Windows cursor interoperability.
- **Power**: The per-PLAY owner manages `WIFI_MODE_FULL_LOW_LATENCY` and closes its resources on exit/cancel. `WifiService` recorded acquire `lockMode=4`, `uid=10246`, `packageName=me.trinitrix.mirax` and release for the same UID in both rounds (01:2796/6862, 02:2385/7711). App acquire logs at 01:2800 and 02:2387 explicitly say `P2P effect unknown`.
- **Thermal**: The same owner manages the `PowerManager` listener; `SEVERE` warns, `CRITICAL` or higher ends the session, without a resolution/FPS degrade path. Offline tests cover threshold mapping only. Live listener register/unregister was not observed; zero `SEVERE`/`CRITICAL` action lines means neither response was demonstrated. Bounded release under a stalled RTSP writer is not credited; only mapping plus the observed normal-disconnect release stands.
- **Overlay**: `PictureActivity` feeds `DebugOverlayView` a 500 ms snapshot of event-source PLAY counters: RTP gaps >=80 ms, burst suppression, input starvation, and the matching cached audio underrun count. Unobserved data displays `unknown`, not a synthetic zero. Decoder event branches have unit coverage; live overlay rows were not captured. Trace metrics are not overlay receipts.
- **`ACTUAL`**: Placement keeps native pixel size, centers the rectangle, and crops when larger than the panel, as recorded in ADR 0003. Unit tests cover smaller and larger picture geometry. Live centering was not checked.

## Excluded Attempts & Coverage Limits

- **Excluded attempts**: `live01/01-workload/preflight-wrapper-failed/` is retained as an excluded wrapper failure, not a product run. Earlier unqualified offline receipts are retained in `compile-failed-01/` (Kotlin compile error), `test-fixture-failed-02/` (`InvalidTestClassError`), and `full-unit-failed-03/` (780/782 passed, 2 failed). No excluded attempt was rerun for this report.
- **Comparability**: Workload topology is 2-path vs 2-path; probe is 3-path vs 3-path (`DISPLAY93` vs `DISPLAY91`). Workload active spans differ (`32.89 s` vs `50.89 s`), with PTS-skip loss `1.946` vs `1.906 fps` and source drops `378` vs `0`. These source/window differences confound FPS attribution despite the matched path count. The parent ruling is scoped to active workload FPS and sampled UIBC RTT, not every counter or tail.
- **UNKNOWN, not PASS**: Live cursor movement/shape change and Windows cursor interoperability, Wi-Fi lock effect on P2P, thermal listener lifecycle and response, overlay counters, visible `ACTUAL` centering, and control-panel rotation/layout remain unverified. True masked XOR needs access to the underlying video pixels; the separate `ImageView` copy-pixel fallback does not prove it. PLY-019 performance is UNKNOWN: the [cost probes](ply-cost-probes-20261130.md#L117) remain blocked, not N/A. No attributable real cursor traffic, layout cost, or qualified cursor performance comparison was captured. Both canonical reports have `displayed_pixels_verified=false`; panel photon is `N/A (software timestamps only; no camera)`.
- **Hygiene**: The frozen diff's `git diff --check` fails on trailing whitespace. Accepted as-is to preserve the qualified APK bytes; no whitespace cleanup or rebuild.
- **Raw evidence roots**: `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-07-cursor-power-20261203-01/` (`impl/`, `live01/`, and retained failures above). Canonical run directories under `C:/Users/User/AppData/Local/Temp/opencode/mirax/`: `mirax_smoke_1facf8fb6a14240571b8ca54b0399afb/`, `mirax_smoke_a2e3d962d593d183e43efd8a028da423/`; #106 references `mirax_smoke_1876ac4191b37623eb9360650ab01d7c/`, `mirax_smoke_a948a78f49240b31298d43d575fac1eb/`.
