# Mirax playback measurement contract (2026-10-24)

Status: G1 audit conditionally accepted; execution contract remains draft and baseline admission BLOCKED. No accepted baseline or product improvement.
Goal: `76e06c21-ae5b-4dd7-93fc-5afe3748b491`.
Evidence root: `C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-76e06c21/`.

## Boundaries

- Improve App playback-time smoothness, drops, and latency without reducing picture quality. Startup, reconnect, and Windows topology are not optimization targets.
- Keep the shipped Windows product unchanged and dependency-free. Development tools are permitted but must not become product requirements.
- Preserve inherited dirty changes, App data, old goals/worktrees, all failed attempts, and prior claims. Use new exclusive run directories. No silent installation, permission approval, foreground takeover, reconnect, or topology manipulation.
- Baseline count starts at zero. Historical FIN traces provide diagnostic evidence, not matched performance evidence. The historical installed digest is not proof of the currently installed APK.
- Machine reservation: the user has explicitly marked the experiment machine busy. No ADB inventory, foreground polling, GUI inspection, source workload, installation or live capture while reserved. Offline design, saved-evidence analysis and unit tests may continue. The parent must pause the Goal and hand back when a free machine is required; availability must come from the user, not polling.

## 1. What can be claimed

| Claim | Minimum evidence | Present status |
| --- | --- | --- |
| Receiver PES-to-codec-input dwell | Same-session/generation unique PES identity, successful input event, monotonic local event timestamps, accepted export | Available mechanism; not measured under matched playback load |
| Receiver queue/backlog and explicit rejection reasons | Queue depth, timestamped reason events, successful inputs, PES health and RTP sequence context | Diagnostic counts; not source-frame drop rate |
| Codec output/release cadence | Local `CODEC_OUTPUT`/`OUTPUT_RELEASED` event timestamps and render-request flags, steady-state window | Decoder-side only; not panel FPS |
| Surface callback cadence | Independently validated callback clock and completeness | N/A until validated; historical clock echoed synthetic PTS |
| Visible cadence, repeated/missing displayed source IDs | Independently observed source and receiver image sequence with measurement uncertainty | N/A; no current optical or validated video-layer evidence |
| Source-to-screen latency | Same-camera source/receiver observations of the same visible IDs, or independently validated identity+clock mapping | N/A; Windows QPC and Android clocks are not synchronized |
| Picture quality does not regress | Unchanged negotiation/decoding policy plus matched visual detail, text, motion, color and freeze checks | Not established by unchanged settings alone |

Never pair output PTS or callbacks to PES by order/equality: output PTS is synthetic and may repeat, and output/callback events carry UNKNOWN PES identity. `framesDropped=0` is a hard-coded field, not a measurement. `currentFps`, submit-to-frame, and present-hitch logs describe local release behavior, not panel truth.

Official FrameTimeline documentation explicitly excludes SurfaceView: https://perfetto.dev/docs/data-sources/frametimeline . Do not use app UI jank or gfxinfo as video-layer drops. Other SurfaceFlinger/Perfetto facilities require a separate layer/clock validity check before use; no new profiler framework is required for the first diagnostic.

## 2. Two-stage workload, no tuning to pass

### Calibration only

Reuse the existing 150-frame, 480x270, mixed/seed=1/run=1/step=2, absolute 200 ms Tk producer and its existing fixed gate. Freeze generator SHA-256, ordered content digest, dimensions, placement, frame IDs, and achieved submit timing. Require all 150 IDs in order, 149 intervals within 100-300 ms, p95 absolute interval deviation <=40 ms, total submission span 29.3-30.3 s, p95 submit duration <=100 ms, and maximum submit duration <=200 ms. A miss rejects the attempt; do not lower the rate or silently retry into the same claim.

This is a 5 Hz application-submission calibration, not representative 60 fps playback, source capture, encode, transmit, or displayed cadence. The existing smoke runner starts a new connection and operates Windows UI; it is not an attach-to-current-playback collector and must not be launched merely because a phone is connected.

### Representative playback

Before the first accepted playback baseline, freeze one deterministic full-detail motion/text workload that exercises the user's symptom at the current negotiated mode. Record the source file/content hash, application/version, playback interval/loop boundary, placement/scale, source observation, and target mode. Do not choose a reduced resolution, reduced target FPS, or easier content to manufacture a gain.

A bounded 30-second steady-state window after at least 10 seconds of uninterrupted playback is the initial budget. Freeze the window rule before capture. Keep startup and teardown outside it. Record enough boundary context to exclude left/right-censored PES dwell joins. If the symptom cannot be reproduced in this window, record that fact and revise the contract explicitly before new attempts; do not select only favorable intervals after capture.

The representative workload recipe and observer semantics can be specified offline; actual negotiated mode, generated-content hash and observer calibration cannot be filled from stale evidence. No full-playback performance claim may be made from calibration alone.

Offline source selection: use one pre-rendered deterministic full-motion/text clip in the existing Windows browser, with `HTMLVideoElement.requestVideoFrameCallback()` and `getVideoPlaybackQuality()` as source-media diagnostics. Prefer a single 45-second, non-looping clip (10 seconds warmup, 30 seconds intended observation, 5 seconds tail). Generate at the freshly verified WFD mode, preserve rational FPS and inspect the actual frame PTS inventory. Freeze the resulting file, generator/font hashes, decoded reference frames, browser version and playback settings before either arm. FFmpeg is a development dependency only. Do not execute rendering or playback on the reserved machine now.

These browser APIs report the browser media/compositor boundary, not the Windows WFD encoder or receiver screen. A callback `mediaTime` jump can be a missed callback, not a dropped source frame; preserve `presentedFrames` progression and browser drop counters separately. Incomplete callbacks invalidate complete-cadence claims, not every useful aggregate diagnostic. See the source-workload research note for primary references. Do not lower the workload FPS or simplify content if the source fails to sustain it.

Two clock-local slices named "10-40 seconds" do not prove a common content interval. The receiver start cannot simply be first RTP/codec input plus ten seconds while the source start is browser media time. Before admitting a paired run, record an independently justified bounded alignment/containment rule and its uncertainty. If unavailable, save the trace as receiver-local diagnosis only, not an accepted matched baseline. Arbitrary guard bands, wall-clock subtraction, PTS equality and favorable post-hoc window choice are forbidden.

### Required freeze record before baseline admission

Create one new per-experiment record before capture: workload hash and source application/version; exact segment and loop start; native source/negotiated mode; placement/scale; actual source observer and acceptance bounds; 10-second warmup plus 30-second measurement window; APK hashes/signers and inherited-code provenance; thermal/power/network state; trace settings; paired quality observers and pass/fail thresholds. Missing entries block admission. Do not invent values from historical sessions. A 5 Hz calibration record cannot fill the representative-playback slot.

Quality checks must name who/what observes both arms and what is compared: text/detail, color, motion/freeze, black/corrupt output, negotiated format and decode errors. If only format/error diagnostics are available, label visual quality N/A and do not close the no-regression requirement. Do not lower target FPS/resolution, discard more valid frames, or change codec quality as a workaround.

Callbacks remain count-only and excluded from timing in the first diagnostic; validating them is not a prerequisite to PES-to-input analysis. If later enabled, predeclare an independent local-clock observation, plausibility/delivery-delay bounds, zero/PTS-echo and domain checks, and completeness denominator. Observer-off/on calibration measures observer cost; it does not prove clock validity or callback completeness. Passing a numeric sanity check alone cannot establish panel presentation. Leave these metrics N/A rather than adding speculative instrumentation.

## 3. Matched comparison and acceptance

- Same physical receiver/build/codec, source/driver, negotiated resolution/FPS/profile/color behavior, scaling, audio/input settings, Wi-Fi path, source workload, power mode, and measurement observers. Record thermal status and battery/charging; reject throttling/state mismatches rather than averaging them away.
- Freeze both APK hashes/signers and code provenance. Identify inherited differences separately from the one playback change. The old reset candidate is not an untouched baseline and has no demonstrated playback benefit.
- Minimum screening budget: two accepted windows per build in A-B-B-A order. Preserve failed/excluded runs and reasons. This is screening, not a statistical confidence claim; inconsistent direction or noise comparable to effect means inconclusive, not improvement.
- Use identical trace/export/optical settings in both arms. Establish one observer-off/on calibration before trusting observer-heavy evidence. If overhead is not bounded, qualify all numbers as instrumented-only.
- Existing trace is debug-only, armed once at session creation. It cannot attach retroactively to a live unarmed session. Its export continuously drains a bounded ring; require owner/session/generation consistency, gap-free ordinals, no overflow, and authenticated FIN. Invalid transport means rejected evidence, not zero drops.
- For every metric report sample count, observation duration, join coverage/censored samples, p50/p95 where meaningful, explicit reason counts, and per-run results. Do not compute network loss from callback-count differences.
- An App change requires a reproduced playback bottleneck and a focused RED test or equivalent red-capable replay first. Static suspicions alone do not authorize optimization. Do not alter frame suppression, valid-frame retention, negotiated mode, or codec quality to make latency look lower.

### Build identity and screening order

1. After user releases the machine, identify and preserve the installed APK and its signer without uninstalling or clearing data. This establishes rollback provenance, not a matched baseline automatically.
2. Prefer A and B built from the same frozen source snapshot, B differing only by the measured playback fix. Record inherited dirty changes as part of A. If current installed-source provenance cannot be established, do not compare that APK with the current dirty tree and attribute all differences to one fix. Notify the user before the necessary A installation; do not silently use the old uninstalled reset candidate.
3. First obtain two repeatable A windows. A single trace is diagnostic only. Reproduce the symptom, inspect local dwell/rejections and bound observer impact before proposing a fix. If A cannot repeat, resolve measurement uncertainty rather than tuning the App.
4. After the focused fix and regression checks, perform A-B-B-A screening with unchanged observers and predeclared rejection rules. Preserve initial A observations separately; do not reuse a window after its relevant source, build, mode or observer changes.
5. A credible local improvement requires the same direction in both matched comparisons, exceeding the observed A-to-A variation, without worse rejection/error behavior or quality failure. Otherwise report inconclusive. This is a screening rule, not a confidence interval or proof of panel improvement.

### Operational quality gate

Quality is a separate outcome, not a prerequisite for viewing a diagnostic trace. Failure to observe quality blocks the final no-regression claim, not honest local diagnosis.

| Check | Evidence and rejection rule | Limit |
| --- | --- | --- |
| Mode/policy | Same negotiated input/output geometry, intended FPS, profile/color/scaling settings and no new valid-frame discard policy. Any mismatch rejects the pair. | Configuration alone is insufficient. |
| Text and fine detail | Preserve the same labeled source reference frames and matched receiver captures for A/B; compare smallest readable text and line patterns at the same physical view/scale. Any new unreadability, missing lines or obvious smoothing rejects the candidate. | A human qualitative check is labeled qualitative; no invented PSNR/SSIM. |
| Color and corruption | Compare identical labeled neutral/color ramps and high-contrast regions. New clipping, tint, black/green/corrupt output or decoder errors rejects the candidate. Existing errors are reported, not silently normalized away. | Image observation must be shown to include the video layer; UI hierarchy is not an image. |
| Motion and freezes | Observe the same full 30-second segment on each arm; retain the recording/observation method. New visible tearing, freezes, repetitions or missing content rejects the candidate. If observer resolution cannot distinguish them, mark quantitative cadence/drop rate N/A. | No frame-by-frame count without sufficient sample rate and readable IDs. |
| Audio/input | Keep enabled state and paths unchanged; record obvious new interruptions or input regressions separately. | No measured audio/input benefit claimed. |

Use a separate, matched visual-quality pass if image capture perturbs timing. Never mix heavy screen recording into one timed arm only. Do not use the known-unsafe PixelCopy path. A camera or verified compositor screenshot may be evaluated when the machine is free; neither is assumed present or valid now. Quantitative image metrics require matched frame identity, geometry and color handling, not a screenshot of a different frame. Failed/noisy comparisons stay failed or N/A, never "quality unchanged" by default.

## 4. Safety and ownership

Parent owns all live operations. Specialists may analyze saved artifacts, never operate the same device concurrently. Before every state-changing operation, freshly verify the sole authorized target, identity, foreground, and intended state. Check App version/signer/data-preservation route before installation; notify the user and use a non-destructive update only if authorized. Preserve the original APK for an explicitly approved rollback; never uninstall or clear data.

A foreground change to another app or permission dialog stops live work. Do not approve permissions or dismiss dialogs automatically. No logcat clearing is necessary. No Windows display changes or Cast reconnect are implied by this contract. If tracing requires a fresh session, obtain a scheduled, bounded run rather than hijacking existing playback.

## 5. Verification budget and stop rules

| Owner | Work | Evidence required |
| --- | --- | --- |
| Parent | Harness trust and run acceptance | Targeted offline producer/collector/summary tests; immutable run artifacts |
| Parent | Device, data, foreground and build safety | Fresh scoped read-only checks; no stale preflight reuse |
| Implementation lane | Measured App root cause | Targeted RED/GREEN plus affected regression/build checks |
| Parent | Matched local and visual comparison | Two accepted windows per build, quality checks, raw evidence links |
| Oracle | Independent gate | Metric semantics, source/receiver clock separation, unchanged quality constraints |

Stop without a gain claim if the device is unavailable, another foreground owns the phone, the source load is not comparable, mapping/clocks are invalid, quality evidence is insufficient, or observed differences are inconclusive. Preserve useful local diagnostics but label unmeasured gains N/A.

## Current evidence

- `readonly-preflight-01`: sole historical USB target visible; no device input.
- `readonly-preflight-02`: matching identity, Android SDK 34, Mirax PictureActivity foreground at 07:18:54 UTC.
- `readonly-playback-snapshot-01`: fresh guard at 07:22:18 UTC found Shizuku permission activity; aborted before package/logcat capture. No screenshot, input, install, trace arming, data clearing, or reconnect.
- `offline-bench-tests-01/pytest.txt`: producer/collector/summary tests, 35 passed and 3 subtests passed. This is tool validation, not playback validation.

Historical reports and failed claims remain unchanged. Live baseline count: **0**. Measured product gains: **N/A**.

## Hardware hand-back boundary

Offline work stops after the workload/observer semantics and window analyzer have been reviewed and unit-tested. At that point pause the Goal and ask for a free-machine notice, not immediate permission clicks or a reconnect. The first reserved session is a feasibility/preflight session, not a promised baseline:

1. Fresh read-only identity, foreground, installed APK/signer, actual negotiated mode and source placement check; preserve data and report blockers without taking over the foreground.
2. Resolve baseline build provenance and whether a notified, non-destructive A installation or trace-armed fresh connection is required. Obtain the relevant permission before either; do not run the inherited automatic connection script merely to collect diagnostics.
3. Verify the source observer at the existing mode and the bounded receiver-window alignment. Freeze source and quality observers only with real evidence. If the selected route cannot be supported, retain that failed trial and stop before declaring a baseline.

Until the user explicitly reports availability: no ADB polling, screenshot, browser launch, topology query/change, rendering workload, installation or live tracing. The independent device-preflight task stays blocked even while offline tasks complete.

## Offline window analyzer

`tools/bench/trace_summary.py` now accepts an explicit receiver-local half-open window. Omitting both arguments preserves the legacy report; supplying only one bound or leaving the packet-observation span fails closed. The command reads existing artifacts and prints JSON; it never controls a device or selects a window automatically.

```bash
uv run --no-project --python 3.14 tools/bench/trace_summary.py "$RUN_DIR" --window-start-ns "$RECEIVER_START_NS" --window-end-ns "$RECEIVER_END_NS"
```

`RUN_DIR` must be the existing approved direct `mirax_smoke_*` layout accepted by the collector/summarizer. Do not move/rename a historical claim or manufacture a `summary.json` completion status to pass this guard. Save any analysis output in a new exclusive artifact directory, not over an old report. The CLI validates the existing completion record and full CSV before reporting the window; this is not standalone proof that source load, actual presentation or quality was controlled.

`playback_window` includes successful input counts, separate failed attempts, local stage/reason counts, within-window PES assembly-to-input dwell, left/right censoring and unmatched samples. Output/release gaps are decoder-local events only; release cadence includes release-without-render events and is not visible cadence. Unverified surface callbacks are excluded entirely from window timing/counts, with a separate whole-trace excluded-callback count. Empty coverage or missing samples are not zero dropped frames. Read sample counts with every percentile. All display/callback-timebase verification flags remain false.

Parent verification: `window-summary-parent-02/pytest.txt` reports **70 tests and 36 subtests passed** using explicit CPython 3.14 via `uv`; default flake8 and `git diff --check` passed. The earlier parent check `window-summary-parent-01` found two E501 lines despite the child lint claim; that failed artifact remains intact. These checks establish analyzer/harness behavior on synthetic fixtures, not App performance or real baseline admission.

G2 initial review found two uncovered analyzer defects; its failed verdict is retained. The bounded correction now reports `max_queue_depth: null` without queue samples (observed zero remains zero), rejects negative queue depth anywhere, and validates output/release local clocks across the full trace before slicing. Invalid historical traces may now be rejected; their files and claims are not rewritten. Parent independently verified the corrected source in `window-remediation-parent-01`: **71 tests and 36 subtests passed**, default flake8 and diff-check passed. The earlier 70-test result is superseded for analyzer readiness, not erased or promoted to playback evidence. G2 focused re-review attempt 2/3 **passed for offline hand-back only** (`.slim/deepwork/playback-76e06c21/g2-readiness-rereview.md`); runtime G2 remains open and baseline stays **0**. Hardware-dependent work waits for the user's availability notice; no further busy-machine probes are authorized.
