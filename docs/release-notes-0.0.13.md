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

- Offline `:app:assembleRelease :app:assembleDebug :app:assembleDebugAndroidTest
  :wfd-helper:packageHelperJar :app:testDebugUnitTest` on candidate `97f982d`
  (build tree `4f134c55591b0a198d6ee3c75d7301e6d93a2d49`): BUILD SUCCESSFUL,
  1815 tests / 0 failures / 0 errors / 0 skipped (exit 0).
- Release APK SHA-256 `40138d5f903080401df98fe9ed709666965f7fa1e4c3512a140236d1746f3531`;
  aapt2 confirms versionName `0.0.13`, versionCode `13`, no `android:debuggable`;
  apksigner confirms Android Debug signing certificate (sideload only); 11634
  DEX classes include `Helper` and `PrimarySinkBeacon`, zero `synthetic` classes.
- Debug APK SHA-256 `875f1578843030df548514a72b4b1671feb2e653c7e59408bd2b48f03609bfb9`;
  androidTest APK `19ca1003aa4d8861a3c61af08da3ff70d1b9605fb7353ae247e9729821f30637`;
  helper jar `22166a35bc50dc1e2a5b383ca9d3321ce6758e5fd89a445db61b94495a929de7`.
- Device Tier 1 on the final debug APK (clean install, installed SHA MATCH,
  `logcat -d`, dual uninstall, idle restore): PASS 3/3 on HA1CSQTM (Android 14,
  `HA1CSQTM-20261217T051211Z`) and FILFVGGQGAF6WSSW (Android 15,
  `FILFVGGQGAF6WSSW-20261217T051456Z`): synthetic loopback playback with 24 Hz
  mode, initially-off live touch gate, touch/panel disconnect, RTCP/cursor and
  LPCM audio start/stop.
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
