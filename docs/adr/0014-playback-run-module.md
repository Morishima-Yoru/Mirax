# ADR 0014: Per-PLAY playback-run deep module behind platform adapters

Status: Accepted, 2026-12-19

## Context

`SinkConnectionController` was a 1,848-line process-wide object that mixed
Wi-Fi Direct group patrol, RTSP dialing, offer freezing, session-history
routing, the RTSP receive pump, media admission, decoder/audio/UIBC/cursor
attachment, playback power policy and teardown. Per-PLAY ordering was spread
across call sites and shared static fields; reader eviction and RTP-gap
recovery were classified inside reader callbacks. The controller could not be
driven in JVM tests without Android runtime and real sockets.

## Decision

1. One `PlaybackRun` deep module represents a single connected PLAY. The
   controller creates it after a successful dial and drives it through a
   small command surface: `execute`, `requestIdrForTouch`,
   `onDecoderNeedKeyframe`, `disconnect` and `resetRuntime`. The module owns
   the RTSP pump, media route admission, RTP reader, decoder/audio/UIBC/cursor
   attachments, playback power and local-end/teardown/reset order.
2. Platform details sit behind explicit adapters (`PlaybackSocket`,
   `PlaybackUdpSocket`, `PlaybackRtcp`, `PlaybackNetwork`, `PlaybackDecoder`,
   `PlaybackAudio`, `PlaybackUibc`, `PlaybackCursor`, `PlaybackPreferences`,
   `PlaybackPowerFactory`) plus a `PlaybackHost` seam for run/owner identity,
   main-thread dispatch, PLAY admission, session effects and diagnostics.
   `PlaybackSignals` carries group-down and superseded transitions back to
   the shell.
3. `PlaybackContinuityPolicy` is the single classification table for RTP
   gaps, media/video damage, evictions and source changes, including the
   RTP-gap log threshold; reader callbacks execute its ordered action instead
   of duplicating rules.
4. The controller shell keeps only group patrol/pairing, WM read and frozen
   offer negotiation, dialing, session-history/terminal fences, provisioning
   and Android wiring. No per-PLAY state or ambient controller globals are
   read by `PlaybackRun`.
5. Behavior is preserved: the RTSP/session exchange, UIBC admission, thermal
   policy, local-end window and reset ordering are moved without protocol or
   UI changes. `RtspSinkSession`'s mutable field bag and pump-side field
   diffing were delivered by [ADR 0015](0015-rtsp-session-ordered-effects.md):
   the session now returns ordered domain effects and the pump consumes only
   those effects.

## Consequences

- JVM tests can drive a complete synthetic PLAY exchange through fake
  adapters and assert admission, power, effects and teardown order without
  Android Looper, sockets or codecs.
- `SinkConnectionController` shrinks to shell responsibilities; Android
  implementations live in `AndroidPlaybackPorts`.
- The shell still owns offer negotiation and process-wide identity, so a new
  platform capability needs an adapter entry rather than reaching into the
  run.
- `DisplayPreferences`/settings work from ADR 0013 is untouched; ADR 0004's
  facade-and-deep-modules direction continues here without claiming that the
  whole session decomposition is complete.
