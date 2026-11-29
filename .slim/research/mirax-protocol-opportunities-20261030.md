# Mirax playback improvement proposals

2026-10-30. Offline code/spec review only. The previous Goal remains cancelled. No device, test, build, production-code change or performance claim.
Scope: current dirty working tree, not proof of the installed APK. Preserve 1920x1200@60, full motion, picture quality, audio and input semantics.

## Decision
Prioritize the existing AVC receive pipeline and input path. Treat HEVC, high-fidelity chroma reconstruction and infrastructure transport as conditional product opportunities, not prerequisites to casting.

## Confirmed code facts
Paths below are under app/src/main/java/me/trinitrix/mirax/.
- wfd/SinkConnectionController.kt:425-438 adds 30Hz variants and remaps the interactive preferred mode. It does NOT remove every original 60Hz mode. First restore/check the intended 60Hz contract rather than claiming 30Hz smoothness as a gain.
- wfd/H264SurfaceDecoder.kt:479-505 creates AVC MediaCodec and configures a Surface. It prefers OMX.MTK.VIDEO.DECODER.AVC, then MIME fallback without an explicit hardware-capability check. Actual selected component is unverified.
- wfd/H264LowLatencyConfigurePolicy.kt:6-15 already implements vendor -> Android -> omitted low-latency keys. Do not propose simply adding low latency as new functionality.
- wfd/SinkConnectionController.kt:676-735 runs receive, demux and decoder submission on the RTP thread. wfd/H264SurfaceDecoder.kt:333,430-465,565-569 synchronizes and may wait for a codec input buffer.
- wfd/H264SurfaceDecoder.kt:654-666 explicitly renders only the last output in each drained burst. Other valid outputs are BURST_SUPPRESSED. IDR arrival and hard backlog also clear pending input (:347-378).
- Codec timestamps use frames * 1000 rather than source PES PTS (:583-586), and may repeat. The source PTS is exported to trace but not used for codec scheduling (SinkConnectionController.kt:724,735). Prior MTK timestamp-stall comments must be respected, not bypassed.
- The inspected video path has no software video transcoder, CPU YUV-to-RGB conversion, FFmpeg or libyuv. Compressed PES assembly copies exist; output already goes directly to Surface.
- rtsp/MpegTsDepacketizer.java:498 accepts PMT types 0x1B and 0x24, but the downstream decoder and NAL handling remain AVC-specific. Recognizing an HEVC PID is not HEVC support.
- wfd/UibcTouchChannel.kt:42-53 uses a single writer, :71 enables TCP_NODELAY. :372-402 creates separate packet tasks/writes and logs each packet. Executor backlog is unbounded. Coordinate math itself is small.
- rtsp/WfdVideoFormatCodec.kt:17,39-55,146-168 already contains 1920x1200 VESA modes and advertises AVC level 5.1. Do not claim microsoft_custom_video_formats is newly required just to name this existing mode.

## Near-term product changes, separate experiments
1. Capability/format consistency: compare offer, selected RTSP format, actual SPS/PPS, codec name/capabilities and measured stream. Derive supported modes from real decoder capabilities. Do not blindly set decoder profile/level equal to the advertised maximum, and do not convert missing performance-point metadata into automatic rejection.
2. RTP/codec separation: keep socket reception free from codec waits and long shared locks; use one codec owner and a bounded AU queue. Bound by bytes and age as well as count. Do not block UDP reception on a full downstream queue or silently discard valid frames. Overload must lead to explicit congestion/recovery handling, not hidden success.
3. Presentation timing: investigate source PTS normalization, wrap/discontinuity handling and an explicit local render-time mapping. Avoid both newest-only loss and hundreds of milliseconds of smoothing backlog. Simply releasing every burst buffer with render=true does not prove every frame is displayed. Do not mix asynchronous MediaCodec callbacks with synchronous dequeue APIs.
4. Codec choice: retain the proven target-device path, compare suitable hardware components and supported low-latency configurations only when actual feed-to-output delay warrants it. Configure acceptance is not proof the vendor key took effect. Software fallback must be visible rather than mistaken for hardware success.
5. Allocation/copy work: reuse bounded PES buffers and avoid unnecessary copies only after allocation/GC evidence. At an illustrative 20 Mbit/s the compressed payload is 2.5 MB/s; these copies are not uncompressed full-frame readbacks. No speculative C++ rewrite, GPU transfer or custom H.264 decoder.

6. Touch/pen: batch the complete existing report group into one writer task/write, preserve every HID frame and ordering/epoch/UP/CANCEL barriers. Remove per-event verbose logs while retaining errors. Avoid rebuilding session snapshots on every event. Do not equate Java flush calls with wire packets. Coalescing geometry/pressure samples or discarding MotionEvent history can change ink quality and is not an initial optimization. GPU offload is not justified for this small serialization path.
7. Network: distinguish receive-loop stalls, packet reordering, actual loss and sender/radio silence. A small bounded reorder window is conditional on observed disorder. Implement accurate RTCP timebase/wrap/SSRC accounting rather than fake loss or permanent jitter=0 (rtsp/RtcpReporter.kt:186-202). Separate corrupt/incomplete access units from valid frames; request an IDR only when reference recovery needs it, with rate limiting. Do not assume clean RR forces Windows to raise bitrate.
8. Sustained quality: measure thermal throttling, display cadence and A/V drift after the short diagnostic succeeds. Consider frame-rate hints or a shared media timeline only when a mismatch is demonstrated. They are not cures for 500ms without new video data.

## Codec and protocol boundaries
- Level is a conformance ceiling, not a speed setting. 1920x1200 progressive is 9000 macroblocks/frame and 540000 macroblocks/s at 60Hz. H.264 level4.2 allows MaxFS8704 and MaxMBPS522240, so it is insufficient; level5 satisfies those two bounds, subject to other level constraints. Advertising5.1 already exists and does not accelerate decoding.
- MS-WFDPE wfdx profile bits include HEVC Main/Main10, but Appendix A explicitly scopes wfdx to Windows10 v1511. Actual Windows build, M3/M4 and elementary stream must establish interoperability. Neither codec availability on Android nor PMT0x24 recognition proves Windows-native casting can use HEVC here. Supporting it also needs correct negotiation, typed stream propagation, VPS/SPS/PPS/NAL handling, decoder selection and recovery. No AV1 route was established.
- Codec negotiation is not control over the Windows encoder implementation. The receiver cannot use these parameters to select a particular hardware MFT or replace the native encoder. Runtime resolution/frame-rate change is not arbitrary live codec switching.
- microsoft_latency_management_capability describes receiver display-latency modes, not an unconditional sender low-latency command. Existing historical evidence documents normal-mode bursts too (docs/research/ha1csqtm-critical-evidence.md:17-18), refuting a high-only explanation. Application receive timestamps alone do not distinguish wire silence from a blocked receiver loop.
- RTCP, IDR, maximum bitrate, and MS-WDHCE cursor transport already exist. Verify correctness/use before calling them new features. The advertised maximum bitrate is a ceiling, not a target or quality guarantee.
- microsoft_format_change_capability is advertised supported, but SPS monitoring, format-change events and UI/input dimension updates are incomplete in the inspected path. Finish the contract or advertise honestly; this is not permission to lower the target mode.
- microsoft_diagnostics_capability is advertised supported without a complete matching implementation found in this review. Diagnostics improves interoperability/observability, not automatically playback throughput.
- microsoft_color_space_conversion is currently none. It can improve static colored text through a four-frame chroma reconstruction sequence. A future implementation needs PES frame-counter handling and a controlled hardware/GPU color path; merely advertising support is unsafe. This is a quality feature, not a general full-motion or congestion cure.
- MS-MICE is a separate infrastructure-transport opportunity if P2P airtime/concurrency is confirmed limiting. It needs discovery/security/connection work and a suitable existing network, not just a WFDPE flag. No topology, driver or Wi-Fi setting changes are proposed for immediate execution.
- Persistent available bandwidth below the information rate cannot preserve full detail, full motion,60fps and low latency simultaneously. First remove protocol/processing waste and evaluate a compatible more efficient codec or transport. Resolution/FPS/quality reduction would be a separately approved degradation mode, not success under this goal.

## Product order
P0: actual60Hz contract + one casting run identifying sender/network versus local feed/output delay.
P1: one evidence-selected video change; independently, lossless UIBC batching/log reduction is the clearest small input optimization. Do not bundle them into the same A/B build.
P2: timestamp/render scheduling, robust transport recovery, genuine format-change support, conditional hardware-codec comparison.
P3: HEVC interoperability, GPU chroma reconstruction, MS-MICE as separate scoped proposals.

Context7 quota was exhausted; official Microsoft and Android documentation was read directly. No new baseline or performance gain is claimed.

## Primary references
- H.264 Annex A: https://www.itu.int/rec/T-REC-H.264-202606-I/en
- MS-WFDPE codec/profile/level tables: https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/5806ab5b-10de-4aa7-90b2-72d5293c28a3
- MS-WFDPE Windows product qualifications: https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/6b66a34f-8b8b-461d-8261-6f285248c3b7
- Receiver latency semantics: https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/8ab20e7c-3119-461f-a638-ce8659fa0703
- Dynamic format-change obligations: https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/a0c3b265-f68b-450c-a815-4c8c7389e0ae
- High-fidelity chroma reconstruction: https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/efea2e38-5ca5-49c9-abf7-61b85df54dfd
- MediaCodec output timestamps, VSYNC drops and callback restrictions: https://developer.android.com/reference/android/media/MediaCodec
- Codec capability versus achievable/sustained performance: https://developer.android.com/reference/android/media/MediaCodecInfo.VideoCapabilities
- Infrastructure transport overview: https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-mice/ab6341b7-4fc7-41fd-a74d-3fe023455482
