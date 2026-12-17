# Mirax 0.0.13 (versionCode 13)

Release 0.0.13 integrates the playback/picture improvement track onto the
0.0.12 baseline. Windows stays on the inbox Win+K Cast path; Mirax remains an
Android 14+ sink for discovery, RTSP, decode, audio playout and UIBC input.

## Changes

- Playback pipeline A-H: bounded RTCP receiver reports and adaptive receiver
  role negotiation; single-owner RTSP transaction/deferred-trigger handling;
  frozen AVC offer with M3/M4 validation; RTP/PES demux with bounded reorder,
  shared video/audio playout depth and the new `PlayoutDepthPacer`; hardware
  AVC decoder selection with bound SPS/PPS, IDR gating, stall recovery;
  runtime picture-mode changes; Vsync-paced frame release; viewport/input
  mapping, UIBC digitizers/packet batching and cursor channels.
- Slice I completion: per-PLAY `PresentationClock` shared with the decoder,
  90 kHz sample timestamps, clocked LPCM submission, `microsoft_audio_mute`
  parsing applied through `setMuted`, bounded player queue with explicit
  overflow logging, and a single audio-clock reset on source change.
- Merge/integration fixes: UIBC endpoint authorization is tied to the visible
  picture while local touch/panel remain live forwarding gates; an in-flight
  UIBC dial is reused across M15 enable; session diagnostics log access is
  synchronized; Tier 1 synthetic fixture offers and selects 320x240@24.

## Verification

- Offline `:app:testDebugUnitTest` on candidate `a054baa`: 1815 tests, 0
  failures, 0 errors, 0 skipped (exit 0).
- Offline `assembleDebug`, `assembleDebugAndroidTest` and
  `:wfd-helper:packageHelperJar` succeeded; debug APK SHA-256
  `33b8b36c703e0b1158e11236db0ca3dc54fed4f3bdfef783e51246d4decf154f`,
  androidTest APK `19ca1003aa4d8861a3c61af08da3ff70d1b9605fb7353ae247e9729821f30637`,
  helper jar `22166a35bc50dc1e2a5b383ca9d3321ce6758e5fd89a445db61b94495a929de7`.
- Device Tier 1 (clean install, installed SHA MATCH, `logcat -d`, dual
  uninstall, idle restore): PASS 3/3 on HA1CSQTM (Android 14) and
  FILFVGGQGAF6WSSW (Android 15): synthetic loopback playback with 24 Hz mode,
  initially-off live touch gate, touch/panel disconnect, RTCP/cursor and LPCM
  audio start/stop.
- Fold 5 was not touched.

## Known limits / UNKNOWN

- Windows Tier 2 retained harness was not run: the interactive host session
  held a pre-existing hung `SystemSettings.exe` and the harness guard requires
  closing it normally without terminating it. Real Windows projection
  negotiation, audio probe and native input on this candidate remain UNKNOWN.
- Visual Vsync/tearing, black-screen/display continuity, runtime picture-mode
  switches, real-source latency/bitrate adaptation, controller-level mute on a
  live device stream, and hardware render-callback/presentation timing remain
  UNKNOWN. JVM or synthetic Tier 1 results are not platform or visual sign-off.
- APK is signed with the Android debug keystore for sideload/testing only, not
  for Play Store distribution.
