# UX-V2 08 (#108): HIDC Keyboard, Mouse & Touch

**Verdict: `accepted within scope`.** Windows target receipt for four input classes, center-tap accuracy, session completion, and workload-scoped non-regression, on a canonical probe report with a real `trace_summary`. AC2 (RTT parity and off-center accuracy) remains **OPEN and unchecked**.

## Scope, Pins & Policy Record

- **Spec / ticket**: `Morishima-Yoru/Mirax#100`, Wave 2 B4 `#108` (`uibc-hidc-keyboard-mouse`), [frozen spec](ux-v2-goal-prompt-20261202.md#L31). Branch `ply/checkpoint-20261129`, baseline HEAD `7a422be` ([#107](uxv2-07-cursor-power-ux-20261202.md) CLOSED).
- **Candidate**: 5-commit train on `7a422be`: `5d673c3` (uibc) → `d65da7e` (picture) → `d528df8` (rtsp) → `2275cae` (tests) → `13ba600` (bench), plus this docs commit. Debug APK SHA-256 `230f598968c39cee8027cdd7257ae42bc562addc34f814ce66034dd8874c5d13` for the round12 runs below. Prior `7383edc2f801617549fd7565915b6974aef0ae25ec528a7b92a0ade70aa6eed7` (round11) and `47eb528fbc8e967a3e77f77577209e2fde421042219dbd7569578a3309589958` are superseded by the lift-loss/M15/count-dedupe rebuild and retained as history only.
- **Offline gates**: app **800/800 across 61 suites**, 0 failures/errors/skips; bench **145/145** (`test_playback_source` excluded, needs pytest); `uvx flake8` rc0; `git diff --check` rc0.
- **Policy**: Observer OFF. Only canonical `trace_summary.py` / `latency_probe.py` outputs are judged. Not an A-B-B-A performance qualification. Superseded runs and raw failures are retained separately. `UNKNOWN` and `N/A` are not PASS.

## Parent-Verified Run Gates

**Device pin**: TCL `9469X`, serial `FILFVGGQGAF6WSSW`; `pm path` `/data/app/~~uCRicB8yWtChzG0xOKlbHQ==/me.trinitrix.mirax-q764w0uVMXjtQUFzNH7Hjg==/base.apk`. Preferences identical before and after both runs, SHA-256 `d8a20ab88aa9e53a1b89bdb7f7e1190d157a856bfc5b91ad5714ed817440b680`.

| Gate | 01 workload | 02 guard-v6 probe |
|---|---|---|
| Power / identity | AC `VIDEOIDLE`/`STANDBYIDLE`/`HIBERNATEIDLE` = `0x00000000`; APK SHA match | Same three AC values zero; same APK SHA |
| Completion | `status=complete`, `errors=[]`, `play_rc=0`, FIN, QPC 10+10 | `status=complete`, `errors=[]`, rc0, FIN, QPC 10+10 |
| Extend | `DISPLAY117`, non-primary, `1920x1200@60`, `baseTech=15`, `setStatus=0`, `usedFallback=false`; `activePaths=3`, `preExtendActive=2` | `DISPLAY117`, non-primary, `1920x1200@60`, `setStatus=0`, no fallback; `activePaths=3`, `preExtendActive=2` |
| DB topology | `topologyId=4`, `dbResolutionUnknown=true` | `topologyId=4`, `dbResolutionUnknown=true` |
| Restore and cleanup | `status=0`, `activePaths=1`, sole primary `HDP-V104`; P2P `InactiveState`/`mGroup null`/`groupFormed=false`; reverse empty, sentinel absent | Same, plus logcat buffers pre==post 16 MiB x5; all read at runner exit with no manual repair |

## Qualified Workload: 45 s `workload_v1.mp4`, Extend `1920x1200@60`

Canonical `report.json`: `mirax_smoke_3451d46c02f2a91670b2442a5540a98b`; #107 reference `mirax_smoke_1facf8fb6a14240571b8ca54b0399afb`.

| Metric | #108 | #107 reference |
|---|---:|---:|
| Active render (frames / span s / fps) | **2890 / 48.960 / 59.007** | 58.224 fps |
| Active PES (count / fps) | 2888 / 58.987 | Not compared |
| Whole-trace render (frames / span s / fps) | 3396 / 67.448 / 50.335 | Not compared |
| Active wire gaps >=80 ms | 0 (`total_gap_ms=0.0`, `max_gap_ms=null`) | 3 |
| Source rendered / dropped / corrupted | 2699 / 0 / 0 | Not compared |
| Source target bounds | `4480,0,1280x800` on `DISPLAY117` (playback window; Extend physical mode is `1920x1200@60`) | Not compared |
| `pes->codec` median / p95 / max ms (`over_100`) | 3.303 / 5.568 / 330.642 (8) | Not compared |
| Trace drops `input_starved` / `idr_backlog_cleared` / `burst_suppressed` | 8 / 6 / 3 whole-trace; active-window receiver `burst_suppressed_count` 0 / `invalid_config_count` 0 / `input_starved_count` 0 | Not compared |
| Active paths / non-primary target | 3 / `DISPLAY117` | 2 / `DISPLAY92` |

## Qualified Input Probe: Extend, Cast Input Enabled

Canonical run `mirax_smoke_049b2e6915c9faf4b8826c63c6449121`; #107 probe `mirax_smoke_a2e3d962d593d183e43efd8a028da423`.
- `run_mode.json`: `mixed=true`, `guard_version=6`. Cast input: `initialState=On`, `finalState=On`, `matchedBy=ocr`, `method=OcrAlreadyOn`, rc0, `enabled=true`.
- `stimulus.json`: `target_window_verified=true`, `target_is_primary=false`, device `\\.\DISPLAY117`.

| Windows target receipt | Count |
|---|---:|
| Touch | 14 |
| Right mouse button | 1 |
| Mouse wheel | 1 |
| Keyboard | 1 |

**Coordinate check (center taps only)**: `status=ok`, 14/14; expected `(5440,600)`, reported `(5440,599)`; error 1.0 px on every tap, bound 100 px.

| Metric | #108 | #107 reference |
|---|---:|---:|
| `uibc_rtt` p50 / p95=max ms (n) | **189.218 / 554.149 (14)**, `status=ok` | 141.729 / 526.272 (14) |
| `uibc_rtt` mean / min ms | 211.369 / 162.716 | Not compared |
| `input_to_first_rtp` / `input_to_pes` / `input_to_codec_input` p50 ms | 148.306 / 169.057 / 171.073 | Not compared |
| `rx_pipeline` `stage0_to_6` p50 ms | 40.107 | Not compared |
| `present_dwell` p50 / p95 ms | 2.189 / 5.162 | Not compared |
| Active render (frames / span s / fps) | 915 / 19.975 / 45.757 | Not compared |
| Whole-trace render (frames / span s / fps) | 10697 / 281.278 / 38.026 | Not compared |
| Active wire gaps >=80 ms | **0** (`total_gap_ms=0.0`, `max_gap_ms=null`) | 0 |
| Active wire packets; missing / reorder / dup | 11341; 0 / 0 / 0 | Not compared |
| `pes->codec` median / p95 / max ms (`over_100`) | 3.990 / 5.917 / 13.146 (0) | 3.499 / 6.116 |
| Trace drops `invalid_config` / `burst_suppressed` / `input_starved` | 5 / 4 / 0 | Not compared |

`uibc_rtt`: `status=ok`, 14 tap-window gestures, 14 matched samples. All 14 tap-window gestures matched; no unmatched gesture this run. `win_uibc_events=17` across 40 observed UIBC writes.
`win_oneway`: 15 samples; clock drift 2.125 ms, uncertainty 9.510 ms; `present_dwell` p50 11.300 ms, RX p50 68.434 ms, `present_to_surface` p50 126.643 ms.

## Evaluation & Remediations

- **Workload ruling**: active render FPS held at 59.007 with zero active wire gaps and one non-primary three-path Extend target. Non-regression is limited to active FPS and wire gaps for this workload; it does not cover the `pes->codec` tail. Path counts differ from #107. Canonical `pes->codec` shows 8 samples over 100 ms (max 330.642) and drops `input_starved` 8 / `idr_backlog_cleared` 6 / `burst_suppressed` 3; not compared to #107, no stability claim beyond this run.
- **AC2 remains open**: RTT p50 is 47.5 ms slower than #107 and p95 27.9 ms slower, on single sample sets whose methods differ (#107 grouped all writes into 15 gestures; #108 filters the tap window to 14 taps / 14 matched). RTT parity is not established. Center taps do not establish off-center finger or pen accuracy.
- **Probe gaps**: this run measured **0** active wire gaps at >=80 ms, whereas the earlier build measured 23. Both are single runs of the same probe class, so neither the earlier blocker nor its absence is treated as a stable property; no repeatability claim is made.
- **Guard v5 → v6**: an exact `SurfaceView` class match never found the video leaf; AOSP Android 15 exposes it as `android.view.View`. Four byte-identical failure XMLs (SHA-256 `9f4da287e73dd773f931a2509d8e8cfdff140c2677ec075f873655509dd16f2d`) contain 8 nodes and one video leaf at `[0,32][2200,1407]`. The explicit `R.id.picture_surface` tag lets the guard match by resource ID, while `GUARD_VERSION=6` retains the pinned window token, per-tap re-validation, retry-once, and dialog/duplicate/invalid-bounds/overlay refusals with failure XML and focus diagnostics.
- **UIBC ownership**: authorization is bound to the owning RTSP socket and generation; `updateUibcIfOwned` under `transportGate` prevents a retired pump from enabling or reconfiguring its successor, and a UIBC port change retires the old endpoint before a new selection is applied. `P2pBindingOwnersTest` covers both. Digitizer submits, pen, and releases are fenced by the admitted input generation; a same-port HID reselect+disable preserves old-layout terminal lifts via the enable-queue epoch while stale active reports are rejected; explicit capability `none` clears the port and device selections, revokes the pending M15 via the endpoint generation so a late 200 OK cannot enable the reselected endpoint, and the controller retires the endpoint.
- **Runner integrity (sealed for 02; live-verified round12)**: the focus-gated `KEYCODE_BACK`, cleanup-confirmed success, and `--analyze-only` nonzero-on-failure guards below apply to the 02 `latency_probe.py` runner only. The frozen 01 `run_live_trial.py` only records a previously seen `PictureActivity`, does not re-verify focus before Back, and does not gate its exit code on cleanup readback; 01's external receipts prove this run cleaned up, not the guards. For 02: `summary.json` is published only after cleanup and withdrawal is attempted on any failure with the runner returning nonzero; guarded success requires a clean canonical `trace_summary`, no `run_failure.json`, and confirmed cleanup, and `--analyze-only` exits nonzero on failure (145 bench tests). Strict Extend has no `DisplaySwitch.exe` fallback and exits nonzero for any nonzero `setStatus`. Recovery sends `KEYCODE_BACK` only after verified `PictureActivity` focus for the run; no live focus refusal occurred, and the refusal branch is covered offline. Logcat buffers are captured before resize and restored with verified readback (pre==post 16 MiB across all five buffers). Merged logcat deducts overlap by occurrence count, order-preserving. Mixed 02 reports carry explicit `android_mouse_hit_target: unverified`.

## Excluded Attempts & Coverage Limits

- **Superseded round11 APK `7383edc2` (lift-loss/M15/count-dedupe rebuild)**: 01 `59c390b2`, 02 `fa242f34`. Their numbers were oracle-verified against their own canonicals but do not evidence this build; retained as history only.
- **Superseded parent build APK `47eb528f` (pre-remediation)**: 01 `3d4aeaf6`, 02 `bbe99735`. Their numbers were oracle-verified against their own canonicals but do not evidence the remediated build; retained as history only.
- **Superseded APKs, not evidence for this build**: `20afb1b5` (01 `0b162937`, 02 `9c68a7d6`), `a4a92dcc` (01 `1acb8137`, plus six 02 failures across rounds 2-3), `5241485b` (01 `72a6e8d5`, 02 `c88a9100`), `73938a10` (round-5 02 `0e38488f`, `f4d7624b`, `9112a97c`).
- **Round 6/7/8 02 failures on prior APK `47eb528f`**: `070840c6`, `b78992ed`, `f15fffe4` (Mixed tail window), `34e980a7`, `92f12b60`, `611ae5ff` (probe wait shorter than the tail), `8ada6873`, `dd57c663`, `09bcec3c` (logcat ring evicted the tap marks). `ede951df` (old runner rc=0) retains its completion and cleanup receipts, but its canonical gate failed (`trace_summary.error=ValueError` in the original `latency_report.json`); it is superseded only for that block.
- **Older history**: APK `0b019ea3`, 01 `b4fa84a4`, 02 `81df0688`. Six retained FAILs (`1bac18bb`, `cd35fea3`, `9af06eed`, `54637f6e`, `9135e905`, `ba9812e3`) stopped before `stimulus.ready` with 0 RTT samples and no `stimulus.json`; pre-stimulus guard failures do not measure post-dispatch loss.
- **UNKNOWN, not PASS**: Type-3 live concurrency, M15 transitions, 10-contact simultaneity, off-center finger/pen accuracy, DPI, audible audio, persisted DB resolution (distinct from the active Extend mode), and RTT repeatability. Left/middle buttons, hover, modifiers, and release handling were outside the receipt scope. Android mouse hit target is explicitly unverified.
- **Displayed pixels / photon**: `displayed_pixels_verified=false`; panel photon `N/A` (software timestamps only). Target receipt and software timing do not verify visible pixels.

## Raw Evidence Roots

- **This build**: `C:/Users/User/AppData/Local/Temp/opencode/mirax/wave2-108-round12-live-20261204T181217Z/` (`01/` and `02-attempt-1/` preflight, cleanup readback, runner rc), plus canonical dirs `mirax_smoke_3451d46c02f2a91670b2442a5540a98b/` and `mirax_smoke_049b2e6915c9faf4b8826c63c6449121/`.
- **Retained history**: under `C:/Users/User/AppData/Local/Temp/opencode/mirax/`, the `wave2-108-*` receipt trees and every `mirax_smoke_<run-id>/` directory keyed by the IDs above, including the superseded `47eb528f` round6/round10 and `7383edc2` round11 trees.
