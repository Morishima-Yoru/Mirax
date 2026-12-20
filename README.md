# Mirax

Mirror a Windows 11 desktop onto an Android 14+ phone over the inbox Miracast
receiver. Windows stays on **Win+K** with no extra driver or software: the phone
owns the sink — advertising, RTSP negotiation, decode, rendering, and UIBC touch
and stylus input.

Compatibility depends on which privilege path the device supports; this is not
a blanket guarantee for every stock OEM Android device.

Vocabulary: [`docs/CONTEXT.md`](docs/CONTEXT.md). Design:
[`docs/design.md`](docs/design.md). License: [MIT](LICENSE).

## Requirements

| Item | Detail |
|------|--------|
| Device | Android 14 (API 34) or later, Wi-Fi available |
| PC | Windows 11 with the inbox Win+K Miracast receiver |
| Privilege | One supported path below |

## Privilege mechanism

Miracast sink advertising calls `WifiP2pManager.setWfdInfo()`, which requires
`CONFIGURE_WIFI_DISPLAY`. On Android 14, AOSP defines that permission as
`signature|knownSigner` with an empty trusted-signer list; the platform Shell
package holds it as shell UID 2000. Sideloaded or Play-installed apps cannot
call it under their own UID. Mirax therefore uses one of these paths, in order
of preference:

1. **Authorized Shizuku** — shell UID 2000 (wireless debugging) or UID 0 (root).
2. **Root-started helper** — UID 0 via Magisk, KernelSU, or `su`.
3. **Manual ADB helper** — shell UID 2000 started from a connected PC over ADB.

No GMS or `UiAutomation` is required. See
[Android permission sources](docs/research/daemon-privilege.md) and
[ADR 0012](docs/adr/0012-shizuku-request-policy.md).

## Install and use (Shizuku path, recommended)

1. Install and start [Shizuku](https://shizuku.rikka.app/) on the device.
2. Download the latest APK from
   [GitHub Releases](https://github.com/Morishima-Yoru/Mirax/releases/latest) and
   sideload it.
3. Open Mirax. A release build asks for Shizuku access once after app
   initialization when Shizuku is running, Mirax is not yet authorized, and no
   other privilege owner resolves. If access was already denied or the receiver
   is unavailable, tap the broadcast control and choose **Open Shizuku
   authorization** in the **Broadcast unavailable** dialog.
4. Turn on broadcast in Mirax or from its Quick Settings tile. If prompted,
   allow Mirax, then turn broadcast on again. Mirax should show that it is
   waiting for a connection.
5. On Windows, press **Win+K**, select the device name Mirax shows, and choose
   **Extend**. If Windows mirrors instead, press **Win+P** and choose **Extend**.
6. For touch or stylus input, allow input from the device in Windows Cast and
   enable **Touch input** in Mirax settings. Stylus support depends on the
   device.

> Release APKs are signed with the Android debug keystore for sideloading and
> testing only; they are not Play Store submissions.

## Manual ADB helper (no Shizuku or root)

Prerequisites: the Mirax APK installed, USB debugging enabled, and the device
listed by `adb devices`. From the repository root in PowerShell 7.3+:

```powershell
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action start -Serial <serial>
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action verify -Serial <serial>
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action logs -Serial <serial>
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action stop -Serial <serial>
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action restart -Serial <serial>
```

`start` runs the helper embedded in the installed APK as shell UID 2000 in a
background host adb process (host logs and `helper.pid` under
`.scratch/adb-helper/<serial>/`), waits for readiness, then verifies the helper
PID and UID, the local wake port, and that the debug `status` command reports
`owner=HELPER`. `stop` kills the shell helper, removes the pid file, and
confirms the port closed. Stop the helper before replacing the APK, then start
it again so it runs from the new APK classpath; use `verify` to confirm.

Notes:

- The script targets the shell UID 2000 helper used by debug builds. An
  authorized Shizuku service outranks the helper; a rooted device's UID 0
  helper replaces the shell helper (the script refuses to stop it). Expect
  `owner=SHIZUKU` or a UID 0 helper in those environments.
- When the device hotspot is active, the app skips privilege probing and the
  helper path stays off.

## Projection controls and gesture protection

While projecting, the phone controls are reachable from the
**projection control panel**: by default a draggable handle that snaps to the
left or right edge, or optionally any volume key. The selected entry opens the
panel, which shows the connection summary and in-projection actions; Back only
closes the panel or a secondary page. See
[ADR 0006](docs/adr/0006-projection-control-entry.md).

**Prevent gesture exit** is an optional setting, off by default, that keeps the
system gestures from leaving the picture while it is active. It only takes
effect when the device supports the verified privilege path and the configured
entry is reachable; while active, leave projection through the control panel.
See [ADR 0007](docs/adr/0007-prevent-gesture-exit.md).

## Debug build: adb verification commands

Debug builds accept deterministic, allowlisted adb broadcasts; release builds
never register this receiver. Results are logged under the `MiraxDebugCmd`
logcat tag.

```powershell
# Report owner/helper/privilege status after a fresh probe.
adb -s <serial> shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command status

# Request Shizuku authorization without tapping the app.
adb -s <serial> shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command shizuku-request

# Present a mock device scenario on the real projection UI.
adb -s <serial> shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command mock

adb -s <serial> logcat -d -s MiraxDebugCmd:I
```

Debug builds never open the Shizuku permission dialog from the app UI;
`shizuku-request` is the explicit adb trigger. Release builds ask Shizuku once
after app initialization when no WFD owner resolves. See
[ADR 0012](docs/adr/0012-shizuku-request-policy.md).

## Build from source

Requires JDK 17 and the Android SDK (compile SDK 36; min/target SDK 34).

```powershell
.\gradlew.bat :app:assembleRelease
```

Output: `app/build/outputs/apk/release/`.

## Checks

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :wfd-helper:lintDebug :app:detekt :app:detektDebug
```

Enable the per-clone pre-commit hook once: `git config core.hooksPath .githooks`
(runs `git diff --cached --check` and `:app:detekt`). CI
(`.github/workflows/ci.yml`) runs debug unit tests, Android lint for both
modules, and `:app:detektDebug` on pushes and pull requests.

## Verification

- **Synthetic E2E** — Android instrumentation with a synthetic source covering
  receiver discovery, negotiation, picture, touch, panel, and disconnect; see
  [`.agents/e2e-testing.md`](.agents/e2e-testing.md).
- **Windows E2E** — unattended Windows 11 projection checks negotiation,
  advancing picture, and disconnect with sealed, offline-replayable evidence;
  see [`tools/windows-e2e/README.md`](tools/windows-e2e/README.md).
- **Exploratory playtest** — the maintainer tries the candidate APK on real
  hardware before merging product changes; it complements, not replaces, the
  automated suites.

Replaying saved evidence does not test another APK. CI is JVM, lint, and static
analysis only; hardware projection tests run locally on assigned devices and a
Windows host.

## Code layout

- [`app/`](app/) — Android sink: session state, WFD/RTSP/RTP/UIBC receive path,
  projection UI, settings, standby, and history.
- [`wfd-helper/`](wfd-helper/) — privileged WFD beacon and helper entry shared
  by the Shizuku, root, and manual ADB paths; embedded into `:app`.
- [`tools/adb-helper/`](tools/adb-helper/) — manual ADB helper lifecycle
  script.
- [`tools/windows-e2e/`](tools/windows-e2e/) — unattended Windows projection
  harness.
- [`tools/android-e2e/`](tools/android-e2e/) — Android evidence sealing and
  offline verification.
- [`tools/pointer-probe/`](tools/pointer-probe/) — observes native Windows
  touch and pen input during projection.
- [`docs/`](docs/) — design, vocabulary, ADRs, specs, research, and archive.

## Documentation map

| Document | Purpose |
|----------|---------|
| [`docs/design.md`](docs/design.md) | Current architecture (Traditional Chinese) |
| [`docs/CONTEXT.md`](docs/CONTEXT.md) | Normative vocabulary |
| [`docs/adr/README.md`](docs/adr/README.md) | Architecture decision records |
| [`docs/spec/`](docs/spec/) | As-built protocol and behavior specs |
| [`docs/research/README.md`](docs/research/README.md) | Active research notes |
| [`docs/archive/README.md`](docs/archive/README.md) | Historical Fold 5 / Samsung PoC records |
| [`AGENTS.md`](AGENTS.md) | Agent working agreements |

Issues live in [Morishima-Yoru/Mirax](https://github.com/Morishima-Yoru/Mirax).
