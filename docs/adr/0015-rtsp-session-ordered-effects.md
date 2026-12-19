# ADR 0015: RTSP sink session returns ordered domain effects

Status: Accepted, 2026-12-19

## Context

`RtspSinkSession` exposed its protocol state as public mutable fields (`state`,
`selectedMode`, `formatChosen`, `messageSelection`, UIBC endpoint fields,
`latencyRole`, `audioMuted`, `rtcpServerPort`, `terminalFailure`). The RTSP
pump in `PlaybackRun` inferred transitions by comparing `lastAudioMuted`,
`lastSelected` and `lastLatencyRole` and by reading `state` after every
exchange. Transactions, bitrate policy, latency proposals, UIBC state and M4
validation were mixed into the same field bag, and every consumer depended on
the storage shape rather than the transition it cared about.

## Decision

1. `RtspSinkSession` is the single transition owner with private state.
   `handle(message): RtspOutcome` and `tick(): RtspOutcome` return wire replies
   in flush order plus ordered domain effects:
   `ModeSelected`, `AudioMuteChanged`, `LatencyRoleChanged`,
   `UibcChanged(RtspUibcState)`, `PlaybackStarted(mode, localRtpPort,
   localRtcpPort, sourceRtcpPort, latencyRole)`, `PlaybackPaused` and
   `SessionEnded(reason, failure)`. `RtspOutcome` also carries `acceptedMode`
   for the negotiation trace; iterating it yields the replies.
2. `PlaybackRun` consumes only outcome effects. It applies state changes,
   reconciles UIBC from the effect-maintained endpoint/mode snapshot, admits
   media from the `PlaybackStarted` payload and stops on `SessionEnded`; it
   removes all field polling and diff variables (`lastAudioMuted`,
   `lastSelected`, `lastLatencyRole`, `reachedPlay`-by-`state`). Effects apply
   only after replies were written and flushed.
3. Command seams that can expire the exchange deadline (`requestIdr`,
   `requestUibcEnable`, `requestLatencyMode`, `requestLocalTeardown`,
   `offerFeedback`) queue any terminal `SessionEnded` effect for the pump to
   drain. `offerFeedback` keeps its synchronous write-result callback so cap
   commit/rollback stays atomic with the flush. Bitrate policy and RTSP
   transaction state remain private inside `RtspSinkSession`.
4. `acceptsAvcPictureMode(mode)` returns `RtspModeDecision(accepted, effect)`
   for the decoder-bound callback; a real mode change reports
   `ModeSelected` through the same effect path. `runtimeSelectedModeFor` stays
   the narrow decoder query for runtime M4 geometry.
5. `terminalFailureToForward(failure, reachedPlay)` consumes evidence carried
   by `SessionEnded` instead of reading session state. The internal immutable
   `snapshot` remains only for protocol tests and diagnostics; the pump never
   reads it. Protocol behavior, replies, timeouts, keepalive, UIBC endpoint
   generations, latency confirmation and failure evidence are preserved.

## Consequences

- Transition consequences have one owner and one ordering, independent of the
  pump's polling cadence; tests assert effects directly.
- `PlaybackRun` no longer knows session fields; new session state cannot leak
  into the pump as a hidden diff unless an effect is defined.
- Existing RTSP tests stay semantically intact through reply iteration,
  `snapshot` assertions and effect-based timeout/decision checks; a focused
  `RtspEffectTest` asserts effect order and flush-gated outcomes.
- ADR 0004 remains partially implemented/historical and links here; ADR 0014's
  deferred `RtspSinkSession` slice is delivered. ADR 0008 item 6's prose is
  corrected to note M4 priority is delegated to `WfdVideoFormatCodec.selectM4`
  via `WfdCapabilityTable.selectVideoMode`; no decision changes.
