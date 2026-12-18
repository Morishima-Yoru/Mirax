# Mirax 0.1.0 (unreleased draft — superseded)

> **Historical draft — never released.** 0.1.0 did not ship; this note describes an abandoned candidate and is not current release notes or acceptance evidence. The actual release is [0.0.13](release-notes-0.0.13.md) (versionCode 13, main `133d5e9`).

Mirax turns an Android 14+ device into a Windows 11 Miracast second screen.
Windows uses its inbox Win+K Cast picker; Mirax owns discovery, RTSP, decode,
and UIBC touch/pen input on the device.

## Requirements

- Android 14 (API 34) or later with Wi-Fi.
- Windows 11 with the inbox Win+K Miracast receiver.
- One supported privilege path: authorized Shizuku, root-started helper, or
  manual ADB helper. The release APK is signed with the Android debug keystore
  for sideloading only, not for Play Store distribution.

## Changes

- Separates activity, session, gesture-protection, and projection-control
  responsibilities across the app.
- Moves the privileged WFD beacon and helper into the Gradle `:wfd-helper`
  module. The helper is embedded in every privilege path in the APK;
  `:wfd-helper:packageHelperJar` produces a standalone development artifact.
- Helper transport tries the root Unix socket first and falls back to
  authenticated Binder rendezvous for the shell helper. On HA1CSQTM (Android 14,
  SELinux enforcing), the shell helper always uses Binder. Prefer authorized
  Shizuku on that device.
- Adds debug-only AVC sample and RTSP negotiation observation for verification;
  release packaging excludes synthetic/test classes.
- Adds automated E2E tooling: a synthetic source for loopback receiver checks
  and Windows E2E automated projection checks with offline replay of saved
  receipts. These tools do not replace device or host testing.

## Verification on 0.1.0 candidate

Artifacts: release `73d2034715f61cb7c9f555fa020860ac5ef9c801f5619ce23d0c097e0111eb76`,
debug `2087ec2d5e5a5c0f2820e139a8629b5bcf33bc2217498ef5baa5140496b82562`,
standalone helper jar `22166a35bc50dc1e2a5b383ca9d3321ce6758e5fd89a445db61b94495a929de7`.
These notes cover development candidate tree
`0f940c58e71fe4015cef72b0dda6b3945ec3c120`; no public release has been
published from them.

- Offline: debug unit tests 1682/1682, release unit tests 1585/1585, lint 0
  errors (230 warnings); release APK and helper jar assembled.
- Release audit: two DEX files, 11432 descriptors, Helper and
  PrimarySinkBeacon present, synthetic package classes absent.
- HA1CSQTM: full retained regression 275 unique named terminals green; Synthetic E2E
  cold and initially-off receipts green; one automated Windows projection
  session negotiated 1280x720@30 with advancing picture, panel audio sequence,
  intentional ends, and cleanup.
- FILFVGGQGAF6WSSW: Synthetic E2E cold receipt and retained rows 22, 23, and 25 green.

## Known limits

- The automated Windows run covers HA1CSQTM only; TCL and Fold 5 have no
  Windows projection run on this candidate.
- The 40-row function-retention matrix is only partially evidenced: most rows
  remain UNKNOWN on HA1CSQTM and TCL, and Fold 5 was withdrawn before testing.
  Unknown rows are not passes.
- Windows E2E native Windows touch/pen delivery, input echo, and peer-specific
  pairing cases remained incomplete at that time.
- Comparing the release APK with the debug APK does not replace the owner
  exploratory playtest; owner sign-off and the final release gate are not
  implied by these notes.
