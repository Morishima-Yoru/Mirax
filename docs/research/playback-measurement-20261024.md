目前可採接收端本地診斷；雙屏同攝是獨立驗證可見延遲、流暢度與畫質的較強方案，尚未實作或驗證。

# Playback measurement: corrected honest scheme (Mirax Android Miracast receiver, 2026-10-24, rev 2)

Scope: in-playback smoothness/drops/latency/quality only. No startup/reconnect/topology. No Windows product change, no new product dependency. No device operation done for this note. Corrections vs rev 1: FrameTimeline is NOT a Mirax panel-truth path; encoder-ID joins are NOT available; output PTS does NOT pair to PES.

## 0. Facts that constrain everything

- Perfetto FrameTimeline: "SurfaceViews are currently not supported" (explicit). Mirax plays into a SurfaceView surface, so FrameTimeline Actual/Expected tracks do not describe the video plane. Must not cite FrameTimeline as shown-on-panel truth. See https://perfetto.dev/docs/data-sources/frametimeline
- `H264SurfaceDecoder` line ~639 comment: "Output PTS is synthetic and may repeat, so it never pairs to PES." Codec output timestamps cannot be joined to RTP/PES identities. No independently decoded source frame IDs exist today because the native Windows Miracast encoder is not instrumented.
- `releaseOutputBuffer(render=true)` hands a buffer to the output Surface; it does not prove composition, timing, or single presentation. MediaCodec output-surface semantics: https://developer.android.com/reference/android/media/MediaCodec
- `SurfaceView` punches a hole in the view hierarchy with its surface on a separate layer behind/above the window; app-side View timing (gfxinfo/Choreographer) does not describe the video surface. See https://developer.android.com/reference/android/view/SurfaceView
- The 5 Hz precomputed-pattern control is a load-stability calibration aid, not representative 60 fps playback evidence. Tk `after` schedules a handler, not a display tick; a fixed low app-side rate must never be quoted as encoded/received/panel rate.
- Verified device evidence (`matched-baseline-1-trace-diagnostic.json` lines 56-58): 1427 render callbacks were excluded from local timing because every callback `nanoTime` equaled `output_pts_us * 1000`. Historical callback timestamps therefore cannot be assumed to be valid local `System.nanoTime` from API docs alone; on at least this device/build they echo the PTS-derived domain, not the local clock. Never mix the callback domain with packet/codec event clocks without a passing clock-sanity gate.

## 1. Primary: receiver-local fixed-workload diagnostics (no mapping assumptions, no product gain claims)

1. Use a predeclared fixed-load window (same device build, foreground, fixed resolution, thermal settle, repeated runs, alternate arms). Existing receiver evidence includes RTP sequence context, decoder input/output counts, dequeue/release local timestamps, callbacks and explicit errors. Source gaps or missing local releases are not visible freezes; sustained visible-freeze duration requires an independent observer and remains N/A today.
2. `onFrameRendered(presentationTimeUs, nanoTime)` semantics: codec reports a frame rendered to the output surface with its presentation time and a system-time sample; it is informational about the codec-to-surface handoff, not a photon timestamp. Reference: https://developer.android.com/reference/android/media/MediaCodec.OnFrameRenderedListener
3. Mandatory clock-sanity gate before using any callback timestamp: assert callbacks do NOT satisfy `nanoTime == presentationTimeUs * 1000` (or any fixed PTS-derived mapping) and do advance monotonically with the local event clock within a tolerance window; on failure, quarantine all callback timestamps to count-only diagnostics (callback count, missing-callback count) and exclude them from every latency/cadence computation. Rationale: verified baseline evidence showed 1427/1427 callbacks in the PTS-echoed domain.
4. Report engineering diagnostics such as release-burst shape; callback cadence remains N/A until independently validated. Never rename these "presented fps", "dropped panel frames", or "source-to-photon latency". The existing 5 Hz workload is non-representative calibration; a representative workload must be frozen separately before playback comparisons. No visible-freeze detector is currently established.
5. Narrowly scoped, UNVERIFIED, not photons: a SurfaceFlinger layer-timestamp affordance (e.g. per-layer `dumpsys SurfaceFlinger --latency`-style sampling or a Perfetto layer trace scoped to the Mirax video layer) may be researched later as a diagnostic hint only. Unverified on the GSI build, unverified for this SurfaceView path, and NOT a present-truth claim until validated against the optical route below.

## 2. Stronger alternative: two-screen same-camera optical route

Parent qualification: this is the proposed independent visual route with the current evidence, not a claim that no other validated method could work. Receiver-local improvements may be claimed narrowly if measured; panel and source-to-screen claims remain N/A without independent evidence. Optical sampling itself needs camera cadence, exposure, rolling-shutter/scanout, readability and uncertainty checks before quantitative claims.

1. Film the Windows source screen and the Android panel with one camera in a single frame; drive a visible changing pattern on the source (large frame counter + checksum readable on camera).
2. Match visible source-ID transitions against receiver-panel transitions in the same footage: this yields source-to-panel latency distribution, visible freeze/duplicate durations, and pattern-correctness (quality) evidence no log can provide.
3. Cost: camera rig, clock discipline, manual or scripted frame analysis. Still needs the matched-run discipline from s1 (same builds, foreground, thermal settle, repeated alternating runs).

## 3. Observer and quality limits

- Observer cost: timestamp/ID logging on hot threads adds CPU and allocation pressure; keep logging off the render path, no per-frame allocation, no per-frame I/O, no PixelCopy (known native RenderThread crash on the test GSI). Perfetto capture itself perturbs timing and its trace CAN contain process/device info, so never promise a trace free of identifiers; scrub and keep traces outside the repo under the existing playback evidence root.
- Existing quality diagnostics can include decoder errors and negotiated-format changes; independently observed freeze/black/corrupt frames are a proposed check, not an implemented detector. Unchanged audio/input paths or smoothness numbers do not prove unchanged visual quality. Optical evidence (s2), or another independently validated image method, is needed for visual claims.
- N/A / not researched here: photodiode latency hardware, ETW/PresentMon producer-side instrumentation (Windows product untouched by constraint), JankStats field monitoring.

## 4. Uncertain

- Whether any SurfaceFlinger layer-timestamp signal is stable and attributable on the test GSI build for this SurfaceView layer.
- Exact drop attribution (network vs decoder vs composer queue) remains unproven. Optical source IDs alone do not identify an RTP/PES/codec frame; a validated mapping would still be required for causal attribution.
- `OnFrameRenderedListener` completeness/batching behavior on the test build; treat callbacks as hints, not census. No fresh device run has been performed to revalidate the callback clock domain.
