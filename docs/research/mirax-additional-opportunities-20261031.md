# Additional casting improvement candidates

Date: 2026-10-31. Offline review of the current working tree, not the installed APK. No device/test/build/product changes. Existing PLY-001–012 and the cancelled Goal are unchanged. These are candidates, not newly scheduled tickets or measured performance claims.

## Highest-priority additions

### A1. Preserve AVC configuration independently of picture backlog
- Fact: H264SurfaceDecoder.submitAccessUnit rejects every non-IDR input while awaitingKeyframe, including standalone SPS/PPS (339–345). An IDR clears pending input (347–350). Configuration NALs are permitted further downstream, but cannot reach it through this early gate.
- Trigger: valid sources send configuration separately from IDR, or decoder recreation needs configuration again. The observed source's packaging remains unverified.
- Candidate: bounded, generation-owned parameter-set storage keyed by parameter-set identity; feed the appropriate configuration before dependent pictures and preserve it across same-session decoder recreation. Reset at activity-connection boundaries. This is not PLY-009 dynamic resolution support.
- Check: public submit/reset cases for separate SPS, PPS, IDR; repeated parameter-set IDs; new connection; original bytes and picture identity preserved. Do not count configuration-only data as rendered pictures. Existing H264DecoderTraceLaneTest provides a partial seam.

### A2. RTSP transaction ownership and reply-driven state
- Fact: source triggers call request/playRequest directly (RtspSinkSession 118–134), bypassing guards used by requestIdr/requestUibcEnable. The single outstanding CSeq can be overwritten; PAUSE sets PAUSED before a matching successful response, without a PAUSE success branch in handleResponse.
- Candidate: one transaction-admission path; defer or explicitly reject conflicting triggers without overwriting outstanding ownership. Commit PAUSE/PLAY results from matching responses; retain timeout/error semantics.
- Check: existing WfdProtocolTest message/clock fixtures with IDR or M15 outstanding, then PAUSE/PLAY trigger, reordered responses, rejection and expiry. Improved reconnection/control behavior is distinct from steady-state FPS.

### A3. Control dispatch must not depend on a quiet socket
- Fact: SinkConnectionController 480–512 dispatches M15 and periodic timeout checks in the read-timeout branch, after synchronous groupState. WfdOwnerBridge.exchangeHelper 359–366 reads a LocalSocket response without an explicit read timeout.
- Candidate: service pending control and deadlines after message processing too; keep owner queries bounded and from delaying due control work. Reuse the control loop, not a new coordinator framework.
- Check: continuous inbound RTSP traffic plus due M15, delayed helper replies and transaction expiry. No live hangs or claimed source-speed improvement from synthetic tests.

### A4. Cancellable audio writes and non-overlapping output lifetime
- Fact: LpcmAudioPlayer.stop cancels a coroutine (62–66), whereas AndroidPcmOutput uses WRITE_BLOCKING (191–192). Output release is in the coroutine finally; a new output can start before the old blocking call returns. Positive partial writes already advance an offset correctly.
- Candidate: interruptible output lifetime or cooperative nonblocking writes with preserved offsets, explicit zero-progress handling and generation ownership. Do not merely replace the flag while retaining written<=0 as a fatal condition.
- Check: existing PcmOutput fake blocks or returns short/zero writes; stop/restart must release the old output without old audio contaminating a new activity connection. Actual hardware close behavior remains to be measured.

### A5. Audio queue age and hardware clock, not block count alone
- Fact: twelve 10ms PCM blocks bound queued content volume, not elapsed age or AudioTrack/hardware latency. Audio PES timestamps do not reach the player; there is no playback-clock observation at PcmOutput.
- Candidate: distinguish queued-content duration, actual queue age and hardware committed playback time. Only if sustained drift is demonstrated, design a source/audio clock relationship and separately evaluate drift compensation.
- Check: long playback with audio route changes and known A/V markers. Do not hide drift by dropping additional samples, slowing video or inventing timestamps. AudioTrack timestamp calls should be sparse after stabilization, per Android guidance. Resampling is not an initial change.

### A6. Bound cursor resources, decode once, isolate generations
- Fact: MicrosoftCursorChannel allocates ByteArray and BooleanArray from network totalImageBytes (145–148); the advertised 64x64 limit is not enforced before PNG decode (186–201). A repeated completion fragment can decode the same shape again. Queued main-thread callbacks read current listeners without a socket-generation check (136,200); close posts another mutable-listener callback (126–127).
- Candidate: validate encoded length and decoded dimensions before large allocation, mark each completed shape, keep assembly and callbacks generation-owned. Move cursor position with translation rather than changing layout margins on every update. Treat resource safety, lifecycle and layout cost as separate future changes.
- Check: oversized shape headers/PNG dimensions, duplicates and delayed callbacks across close/open. Cache only active bounded shapes. Never coalesce UIBC or pen input; any future display-position coalescing needs its own visual-quality check.

### A7. Cache stable snapshot projections without stale input eligibility
- Fact: PictureActivity asks for a full snapshot on touch, hover and cursor positioning. MiraxSession.snapshot rebuilds mode rows and copies the connection-history list. This is a shallow list copy, not rebuilding every historical record string. Handshake-log construction is conditional on CONNECTING and debug messages.
- Candidate: cache stable settings/history subprojections behind the existing snapshot seam; always refresh active input eligibility, contact barriers and generation-sensitive fields.
- Check: allocation and main-thread self-time with empty/full history under the same input stream. If the cost is insignificant, do not add cache invalidation complexity. This was a parked item, not PLY-006 batching.

### A8. Keep observational updates out of full product effects
- Fact: SessionHost.dispatchConnectionEvent routes AppendConnectionLog through commit (110–145), including preference-save and service/widget/tile/advertisement sync calls. These calls do not prove each event writes disk or restarts services. DebugOverlayView also requests layout on periodic tree updates even when geometry may be unchanged.
- Candidate: pure log append updates diagnostics without repeating unrelated effects; update unchanged overlay geometry only when needed. Preserve genuine connection-transition effects, errors and control occlusion semantics.
- Check: effect-call counts and public state equality for log-only versus real state transitions; overlay-on/off allocation/layout observations. No general event-bus or state-framework rewrite.

### A9. Make UDP and TCP network binding explicit
- Fact: P2pNetworkBinder's public Network.bindSocket branch only accepts Socket (102–109,165–176). DatagramSocket falls through reflection/private interface binding. Several RTP/RTCP/UIBC/cursor callers ignore the Boolean result; the RTSP dial path checks it.
- Candidate: where Android exposes a suitable P2P Network, use public binding for both socket types and report the actual bound/fallback state. Keep sockets unconnected while binding. A P2P Network may not be exposed on this device, so this is conditional, not proof routing is currently wrong.
- Check: existing available-network/route identity under authorized connections, including default-network changes and stale generations. Do not change process-wide routing, Windows settings or topology to make a test pass.

### A10. Conditional power, scheduler and display work
- Existing code already keeps the screen on, uses a foreground service, avoids unchanged Surface recreation and tries setOutputSurface before rebuilding the decoder. Do not reimplement those optimizations.
- Wi-Fi low-latency locks are not a universal P2P fix. Official requirements include an AP connection, screen on and foreground app; throughput and battery life may worsen. Only consider an observed applicable path, never infer applicability to a phone acting as P2P GO.
- CPU performance hints, thread scheduling and display-rate hints require evidence of runnable-thread delay, thermal throttling or cadence mismatch. They cannot repair missing input data and must preserve 60fps/full-quality semantics. Long-term heat and power regressions invalidate a short-term gain.

## Deferred until a counterexample exists
PES-to-AU boundary assumptions, parser/vectorized byte-copy changes and sample-rate drift compensation need actual relevant streams or timing evidence. There is no justification here for FFmpeg, a new encoder, GPU touch mapping, replacing SurfaceView with TextureView, or another measurement framework.

## Proposed promotion order
1. SPS/PPS preservation, RTSP transaction ownership, and cursor trust-boundary/resource correctness: small externally testable additions, no claim that they explain every current stall.
2. Audio lifetime and control-dispatch fairness if reconnect/control symptoms occur; snapshot/effect pruning when cost is visible.
3. Network binding, clock drift and power/display policy only after their triggering conditions are demonstrated.
Keep these as candidates until explicitly scoped. Do not enlarge PLY-001 or postpone its first real cast. No new Goal or tickets were created in this pass.

## Primary references and inspection anchors
- Android MediaCodec codec-specific data and post-flush resubmission: https://developer.android.com/reference/android/media/MediaCodec
- AudioTrack blocking/nonblocking/short writes and timestamp availability: https://developer.android.com/reference/android/media/AudioTrack
- Wi-Fi low-latency mode requirements and throughput/power tradeoffs: https://developer.android.com/reference/android/net/wifi/WifiManager#WIFI_MODE_FULL_LOW_LATENCY
- Public Socket/DatagramSocket network binding and unconnected requirement: https://developer.android.com/reference/android/net/Network
- Code anchors are relative to app/src/main/java/me/trinitrix/mirax/: wfd/H264SurfaceDecoder.kt, wfd/rtsp/RtspSinkSession.kt, wfd/SinkConnectionController.kt, wfd/WfdOwnerBridge.kt, wfd/LpcmAudioPlayer.kt, wfd/MicrosoftCursorChannel.kt, wfd/P2pNetworkBinder.kt, PictureActivity.kt, SessionHost.kt, session/MiraxSession.kt.
- Context7 quota was exhausted; official Android documentation was consulted directly. No empirical performance estimates are asserted.
