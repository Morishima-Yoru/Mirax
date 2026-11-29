建議採用預渲染確定性全動態+文字影片搭配現有 Windows 瀏覽器 HTMLVideoElement（requestVideoFrameCallback + getVideoPlaybackQuality）作為最小主方案，觀測提交至合成器（submitted-to-compositor）之來源節奏而非螢幕或編碼器輸出。

# Representative Playback Source Workload & Observer (2026-10-24, rev 2)

## 1. Option Comparison (Primary-Source Grounded)

| Dimension | Option A (Recommended): Pre-rendered deterministic clip + Windows Browser `HTMLVideoElement` (`requestVideoFrameCallback` + `getVideoPlaybackQuality`) | Option B: Native Player (`ffplay`/VLC) + Source ETW (`PresentMon` / DXGI ETW) |
| --- | --- | --- |
| **Dev Dependencies & Privilege** | Requires dev-only offline `ffmpeg` (plus pinned font file) to generate the MP4 and an existing desktop browser (Edge/Chrome) for playback; no Windows product dependency or admin elevation. | Requires Administrator / `Performance Log Users` ETW session privileges (`--restart_as_admin`) and external `PresentMon` binary ([PresentMon README](https://github.com/GameTechDev/PresentMon/blob/main/README-ConsoleApplication.md)). |
| **Observable Boundary** | Browser media pipeline **submitted-to-compositor** (`presentationTime`, `presentedFrames`) plus media PTS (`mediaTime`) and cumulative decode/display drop counters (`droppedVideoFrames`, `totalVideoFrames`) ([WICG rVFC](https://wicg.github.io/video-rvfc/), [W3C Playback Quality](https://w3c.github.io/media-playback-quality/)). | DXGI `Present()` call cadence (`MsBetweenPresents`) and local DWM flip (`MsBetweenDisplayChange`, `Dropped`). Raw `Present()` is NOT video frame cadence (player UI/blits fire `Present()`) and lacks native media PTS/frame-ID mapping. |
| **Miracast Encode / Screen Truth** | **Neither.** Does not prove WFD encode, RTP transmit, or panel scanout. | **Neither.** Local desktop flip does not prove Miracast virtual-display capture or WFD H.264 encode ([MS Wireless Projection](https://learn.microsoft.com/en-us/windows-hardware/design/device-experiences/wireless-projection-receiver-manufacturers)). |

**Decision:** Select **Option A**. It observes browser compositor submissions and cumulative media playback counters without elevation or confusing raw DXGI `Present()` / `window.requestAnimationFrame()` ticks with video frame progression.

## 2. Deterministic v1 Clip Contract (Deferred Render Until Mode Known)

- **No Down-Tuning Rule:** Do **not** reuse the 480x270@5Hz Tk calibration pattern as steady-state playback, and do **not** pre-render or guess a historical mode (`1280x720@30` vs `1920x1080@60`) while the experiment machine is busy. Render and freeze artifacts only after reading the live negotiated WFD resolution and rational frame rate (`W_NEG x H_NEG @ FPS_NUM/FPS_DEN`).
- **Duration & Rational Frame Inventory:** Generate a single non-looping **45 s** clip covering **10 s warmup** (`[0s, 10s)`) + **30 s steady-state window** (`[10s, 40s)`) + **5 s tail buffer** (`[40s, 45s)`). Because rational FPS (`FPS_NUM/FPS_DEN`, e.g., `60000/1001`) need not yield an integer frame count, define total frames as `N = floor(45 * FPS_NUM / FPS_DEN)` and freeze an explicit `ffprobe` PTS/frame inventory table (`frame_idx -> pkt_pts_time`) alongside the file.
- **v1 Visual Content & Lossy Reference Discipline:**
   1. **v1 Proposed Content (`testsrc2` + `drawtext`, not rendered or verified):** Full-motion `testsrc2` background plus a high-contrast frame/PTS label. The example below does not yet implement fine text rows or a quality chart; those reference checks must be implemented and inspected before quality admission. Dual-corner binary CRC grids are not needed for the first local diagnostic and are not implemented. `host_pattern.py` has no CLI rawvideo pipe mode and requires no code changes here.
  2. **Reproducibility & Lossy Source Freezing:** Pin the exact `ffmpeg` version/command line and an explicit TrueType font file path (`FONT_PATH` + font SHA-256). Because `-crf 14` H.264 is lossy compression, freeze the **exact generated MP4 file SHA-256** (reused identically across baseline and candidate runs) plus **sampled decoded PNG reference frames** extracted from that frozen MP4.
- **Illustrative Generation & PTS Inventory Recipe (NOT an executed/validated command; do NOT run while busy):**
  ```bash
  # Run once after confirming W_NEG, H_NEG, FPS_NUM, FPS_DEN, and FONT_PATH on released hardware:
   N=$((45 * FPS_NUM / FPS_DEN))
   ffmpeg -n -f lavfi -i "testsrc2=size=${W_NEG}x${H_NEG}:rate=${FPS_NUM}/${FPS_DEN}:duration=45,drawbox=x=0:y=0:w=560:h=120:color=black@0.85:t=fill,drawtext=fontfile='${FONT_PATH}':text='MIRAX V1 FRM %{frame_num} PTS %{pts\:hms}':x=16:y=24:fontsize=36:fontcolor=white:expansion=normal" -frames:v "$N" -c:v libx264 -pix_fmt yuv420p -crf 14 -g 30 -bf 0 -movflags +faststart workload_v1.mp4
   ffprobe -v error -select_streams v:0 -show_frames -show_entries frame=pts_time -of json workload_v1.mp4 > workload_v1_pts_inventory.json
   ```
   Use a newly claimed output directory. Assign frame ordinals from the decoded inventory order; `n` is not an ffprobe frame field. Validate actual PTS/count/duration rather than assuming nominal duration. Windows `FONT_PATH` drive-colon escaping inside an FFmpeg filter needs validation; a relative font file in the exclusive run directory avoids that ambiguity. This recipe has not passed a Windows execution check.

## 3. Source Observer Semantics & Honest Capability Matrix

The browser plays `<video src="workload_v1.mp4" muted playsinline>` without looping during the 45 s capture. `window.requestAnimationFrame()` measures VSync/UI callbacks and **must never** be reported as video FPS. Per the WICG specification, `requestVideoFrameCallback` (`rVFC`) is best-effort on the main thread: callbacks may fire one v-sync late or miss multiple compositor-submitted frames if the main thread is busy ([WICG rVFC](https://wicg.github.io/video-rvfc/)).

| Source Field / Metric | API Source | What It Can Distinguish (Within Source Compositor Boundary) | What Is `N/A` (Cannot Prove) |
| --- | --- | --- | --- |
| `droppedVideoFrames` & `totalVideoFrames` | `video.getVideoPlaybackQuality()` | Browser cumulative pre-decode or late-decode drops vs total frames (`displayed = totalVideoFrames - droppedVideoFrames`). Authoritative for browser-internal drops ([W3C Playback Quality](https://w3c.github.io/media-playback-quality/)). | **N/A** for WFD capture drops, Windows encoder ABR frame skipping, Wi-Fi/RTP loss, or Android `MediaCodec` / `SurfaceView` drops. |
| `presentedFrames` vs `mediaTime` | `rVFC` `metadata` | Comparing `delta_presented = meta.presentedFrames - prev.presentedFrames` against `delta_pts_idx` (from the frozen PTS inventory) distinguishes: (a) `delta_presented == 1 && delta_pts_idx == 1`: single-frame step observed; (b) `delta_presented > 1`: **callback missed/coalesced** intermediate frames that *were* submitted to the compositor (NOT a video drop). `mediaTime` jumps alone **never** prove dropped video frames without checking `delta_presented` and `droppedVideoFrames`. | **N/A** for physical monitor scanout, Miracast virtual display capture, or receiver `MediaCodec` output PTS (receiver output PTS is synthetic/repeating). |
| `presentationTime` & `expectedDisplayTime` | `rVFC` `metadata` (`DOMHighResTimeStamp`) | Inter-callback compositor submission intervals (`delta_presentationTime` only when `delta_presented == 1`) and browser-estimated composition lead (`expectedDisplayTime - now`). | **N/A** for cross-clock source-to-sink latency (`DOMHighResTimeStamp`/QPC and Android `System.nanoTime()` are unsynchronized). |

- **Single Non-Contradictory Source Gate Rule:**
   1. **Source Drop Gate:** Require `delta_droppedVideoFrames == 0` across recorded snapshots bracketing the intended `[10s, 40s)` media interval. Keep the actual snapshot media times/creation times; cumulative counters are not frame-specific and the exact interval is not established by labeling a callback "10s". Counter reset, seek, reload, buffering or non-unit playback speed rejects the comparison.
  2. **Callback Completeness Rule (No Interpolation):** If every callback step in `[10s, 40s)` satisfies `delta_presented == 1` and matches the PTS inventory, the run is eligible for full inter-frame `presentationTime` cadence distribution (`p50`/`p95`). If any callback misses compositor submissions (`delta_presented > 1`), the callback trace is **ineligible for full cadence distribution claims**—report it strictly as a **source counter diagnostic** (`totalVideoFrames`, `droppedVideoFrames`, callback miss count) and **never** fabricate or interpolate missing sample timestamps.

### Minimal Source Observer Snippet (Embedded in Local HTML Harness)
```javascript
const log = [];
function onFrame(now, meta) {
  const q = video.getVideoPlaybackQuality();
  log.push({
    now, pres: meta.presentationTime, exp: meta.expectedDisplayTime,
    presented: meta.presentedFrames, mediaTime: meta.mediaTime,
    total: q.totalVideoFrames, dropped: q.droppedVideoFrames
  });
  if (!video.ended) video.requestVideoFrameCallback(onFrame);
}
video.requestVideoFrameCallback(onFrame);
```

## 4. Window Alignment, Observer On/Off, Quality & Representativeness Limits

1. **Unresolved Cross-Clock Window Containment & Source Pacing Honesty:**
   - Source `[10s, 40s)` is sliced by `mediaTime in [10.0, 40.0)`. However, because Windows `DOMHighResTimeStamp`/QPC and Android `System.nanoTime()` are unsynchronized, receiver `t0` is **not** automatically aligned to `mediaTime == 0`, and a fixed `+-1 s` receiver guard band **cannot** prove that the receiver's `[10s, 40s)` slice covers the exact same 30 s source window.
   - **Explicit Contract Blocker:** Cross-clock window containment remains **UNRESOLVED**. No matched steady-state trace may claim aligned source-to-receiver window containment until the parent contract freezes a bounded receiver-local session/stream-start marker (with quantified transition uncertainty) or an independent visual alignment check—do **not** build a clock-sync subsystem.
   - **Source Pacing vs Receiver Arrival:** Passing the browser source gate (`delta_droppedVideoFrames == 0`) does **NOT** guarantee smooth WFD transmission. Historical diagnostic evidence on a prior setup (`docs/research/win11-source-burst-pacing.md`, historical reference only, not a verified claim about the current device state) showed Windows `microsoft_latency_management_capability: high` compressing ~30 AUs into ~0.5 s bursts followed by ~550 ms RTP gaps even when the local desktop was smooth. Always inspect receiver RTP AU arrival intervals alongside source counters.
2. **Source Observer Off vs On Verification:**
   - Two single runs (1 ON, 1 OFF) cannot separate observer overhead from run-to-run variance. Bounding observer perturbation requires comparing repeated **A-A baseline noise** against matched **rVFC-ON vs rVFC-OFF** runs once hardware is free.
   - In **rVFC-OFF** mode, `setTimeout` snapshots of `getVideoPlaybackQuality()` + `video.currentTime` near `10 s` and `40 s` are wall-clock timer approximations, not exact media-frame boundaries; always record the actual `video.currentTime` and `creationTime` at each snapshot.
3. **Picture Quality Pass/Fail Scheme & Optional Optical Route:**
   - **Mandatory Non-Optical Gate:** Negotiated WFD resolution/FPS unchanged; `H264SurfaceDecoder` configuration/scaling flags unchanged; zero new `MediaCodec` error/corrupt logs; no frame-suppression shortcuts.
   - **Visual / Optical Route (Current Proposed Alternative, Not Mandatory for Receiver-Local Claims):** Unchanged logs cannot prove visual absence of macroblocking or freeze. Single-camera dual-screen optical capture is the currently proposed independent visual verification route in `docs/research/playback-measurement-20261024.md` (not a universal impossibility claim against other future validated image methods), and is **not mandatory** for narrow receiver-local queueing/dwell claims. Never use `PixelCopy` (crashes `RenderThread` on test GSI) or Perfetto `FrameTimeline` (`SurfaceView` is unsupported: https://perfetto.dev/docs/data-sources/frametimeline).
4. **Representativeness Limits vs Real User Scenario:**
   - Local MP4 playback in `<video>` exercises full-screen video composition and WFD encode, but omits DRM/protected paths, network streaming jitter, audio-video lip-sync adjustments, and interactive desktop input bursts.
5. **Values to Confirm Only After Busy Machine Release:**
   - Live negotiated WFD mode (`W_NEG x H_NEG @ FPS_NUM/FPS_DEN`) and active Windows projection topology (Duplicate vs Extend, fullscreen vs windowed placement).
   - Browser version, `edge://gpu` hardware decode status, pinned `ffmpeg` version, `FONT_PATH` SHA-256, frozen `workload_v1.mp4` SHA-256, PTS inventory CSV, and sampled decoded reference PNG hashes.
   - Feasibility of a bounded receiver-local window-start marker for `[10s, 40s)` containment and repeated A-A / ON-OFF run variance.

## 5. Primary References
- WICG `HTMLVideoElement.requestVideoFrameCallback()`: https://wicg.github.io/video-rvfc/
- MDN `requestVideoFrameCallback()`: https://developer.mozilla.org/en-US/docs/Web/API/HTMLVideoElement/requestVideoFrameCallback
- W3C `Media Playback Quality` (`getVideoPlaybackQuality`): https://w3c.github.io/media-playback-quality/
- FFmpeg Filters Documentation (`testsrc2`, `drawtext`, `drawbox`): https://ffmpeg.org/ffmpeg-filters.html
- Microsoft Wireless Projection Receiver Considerations: https://learn.microsoft.com/en-us/windows-hardware/design/device-experiences/wireless-projection-receiver-manufacturers
- Microsoft Validating Wireless Projection: https://learn.microsoft.com/en-us/windows-hardware/design/device-experiences/wireless-projection-validation
- PresentMon Console Application Documentation: https://github.com/GameTechDev/PresentMon/blob/main/README-ConsoleApplication.md
- Perfetto FrameTimeline (`SurfaceView` exclusion): https://perfetto.dev/docs/data-sources/frametimeline
