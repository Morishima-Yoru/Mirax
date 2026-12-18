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
  synchronized; Synthetic E2E fixture offers and selects 320x240@24.
- Post-integration playback and ABR: default immediate AVC release fast path
  (no Vsync gating), release-safe playback telemetry and decoder diagnostics,
  loss-only runtime bitrate cap/IDR behavior, low-latency Wi-Fi lock, UIBC
  `touch_to_frame_ms` proxy, `microsoft_format_change_capability`, and the
  experimental timestamped-vsync setting (default off, moved to the bottom of
  Picture settings and labeled "Enable Vsync (experimental)").
- WFD2/no-VUI negotiation: WFD2 48-bit format tables and opt-in 1440p/4K
  standard modes, classic CEA timing-slot fixes, and M4-selected PLAY-mode
  binding when stream geometry has no VUI timing.
- Sink RTSP hardening: bounded control-message framing, Session header echo
  and SETUP requirement, strict CSeq/method/M4/trigger validation without
  state side effects, M16 keepalive timeout (negotiated or WFD 60 s default),
  and no redundant initial surface-loss keyframe request (#181).

## Verification

- Final code tree candidate `5da41c7` (docs-only release-note follow-up):
  `:app:testDebugUnitTest` passed 139 suites / 1855 tests / 0 failures /
  0 errors / 0 skipped; `:app:assembleRelease`, `:app:assembleDebug`,
  `:app:assembleDebugAndroidTest` and `:wfd-helper:packageHelperJar` all
  BUILD SUCCESSFUL.
- Release APK SHA-256 `a89158ab9bc36077a2186782169c9d04fe991e68105fc1ea0c1cbd2ccdb4bc14`;
  aapt2 confirms versionName `0.0.13`, versionCode `13`, no `android:debuggable`;
  apksigner confirms the Android Debug signing certificate (sideload only);
  the two DEX files include `Helper` and `PrimarySinkBeacon` with zero
  `synthetic` classes.
- Debug APK SHA-256 `1e7d439b24e742a3b812ee4493d34f9f9fae98a3067e9f4c6f28146c8463723f`;
  androidTest APK `bf2746f8fed48904a4a71e346cae40cbadfb960dbf9077397afd00f790186116`;
  helper jar `22166a35bc50dc1e2a5b383ca9d3321ce6758e5fd89a445db61b94495a929de7`.
- Earlier 0.0.13 candidate `97f982d` passed device Synthetic E2E 3/3 on HA1CSQTM
  (Android 14) and FILFVGGQGAF6WSSW (Android 15) with clean installs, installed
  SHA MATCH, dual uninstall and idle restore. The post-integration playback
  track (#171) has strict ABBA evidence on FILF/HA1; the final tree's
  WFD2/no-VUI, RTSP hardening and settings-label changes were verified by JVM
  tests and build only.
- Fold 5 was not touched.

## Known limits / UNKNOWN

- No fresh real-device or Windows E2E run was performed on the final tree;
  the retained Windows E2E harness was previously blocked by a hung host
  `SystemSettings.exe`. Real Windows negotiation, audio probe, native input,
  glass-to-glass latency, panel presentation and acoustic A/V sync remain
  UNKNOWN. JVM or build results are not platform or visual sign-off.
- Visual Vsync/tearing, black-screen/display continuity, runtime picture-mode
  switches, real-source latency/bitrate adaptation, controller-level mute on a
  live device stream, and hardware render-callback/presentation timing remain
  UNKNOWN.
- APK is signed with the Android debug keystore for sideload/testing only, not
  for Play Store distribution.
