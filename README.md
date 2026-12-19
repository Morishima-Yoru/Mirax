# Mirax

Use a general Android 14+ device (`minSdk = 34`) as a Windows 11 Miracast second screen. Windows stays on inbox Win+K; zero Windows driver or software. The device owns the sink: discovery, RTSP, decode, and UIBC touch/pen input.

Compatibility depends on privilege availability. This is not a blanket guarantee for all stock OEM Android devices.

Vocabulary: [`docs/CONTEXT.md`](docs/CONTEXT.md). Design: [`docs/design.md`](docs/design.md).

## Requirements

| Item | Detail |
|------|--------|
| Device | Android 14 (API 34)+, Wi-Fi available |
| PC | Windows 11 with inbox Win+K Miracast |
| Privilege | One supported privilege path below |

## Privilege mechanism

Miracast sink advertising calls `WifiP2pManager.setWfdInfo()`, which requires `CONFIGURE_WIFI_DISPLAY`.

On Android 14, AOSP defines `CONFIGURE_WIFI_DISPLAY` as `signature|knownSigner`. The list of additional trusted signers is empty by default. AOSP's Shell package requests the permission and is signed with the platform certificate, so shell UID 2000 has it. The platform XML also lists it for a CTS Wi-Fi test; running CTS or installing Google Play services does not grant it. See the [Android permission sources](docs/research/daemon-privilege.md).

A normal Play or sideloaded APK cannot call it directly. Elevated paths work via shell UID 2000 or UID 0, with no GMS requirement and no `UiAutomation` involvement.

Mirax prefers authorized **Shizuku**, then a **root-started helper** (UID 0), then a **manual ADB helper** (shell UID 2000). On an unrooted device the shell must have the WFD permission for the ADB or wireless-debugging Shizuku path to work. Mirax does not advertise under the sideloaded app's own UID.

## Install (Shizuku path, recommended)

1. Install and start [Shizuku](https://shizuku.rikka.app/) on the device; enable it via wireless debugging or root as documented there.
2. Download the latest APK from [GitHub Releases](https://github.com/Morishima-Yoru/Mirax/releases/latest) and sideload it.
3. Open Mirax. A release build asks for Shizuku access once after app initialization when Shizuku is running, Mirax is not yet authorized, and no other privilege owner resolves. If access was already denied or the receiver is unavailable, tap the broadcast control. In the **Broadcast unavailable** dialog, choose **Open Shizuku authorization** if offered, then allow access for Mirax.
4. Turn on broadcast in Mirax or use its Quick Settings tile. If no privilege path is available, the tile can request access to a running Shizuku service. If prompted, allow Mirax and turn on broadcast again. Check that Mirax is waiting for a connection.
5. On Windows, press **Win+K** and select the name shown in Mirax. Choose **Extend** for a second desktop. If Windows mirrors your PC, press **Win+P** and select **Extend**.
6. For finger or stylus input, allow input from the device in Windows Cast. In Mirax, open the projection control panel, go to settings and turn on **Touch input**. Either switch can block input while the picture keeps playing. Stylus support depends on the device.

> The Release APK is signed with the Android debug keystore for sideload/testing only. It is not a Play Store signing key.

## Other privilege paths

| Privilege path | How Mirax gets the privilege |
|--------|------------------------------|
| **Shizuku** | Authorize Mirax to use the Shizuku service. Its identity depends on how it was started: shell UID 2000 via debugging, or UID 0 via root. |
| **Rooted** | Magisk / KernelSU / `su`. Mirax starts the helper entry as UID 0 so the sink beacon runs with full WFD permission. |
| **Manual ADB helper** | No Shizuku or root. On compatible devices, sideload the APK and start its embedded helper from a connected PC over ADB. |

Mirax tries the root Unix socket first and falls back to authenticated Binder rendezvous for the shell helper. On `HA1CSQTM` (Android 14, SELinux enforcing), SELinux blocked the `@mirax-helper` Unix socket in `aa4a143` even though the helper started, so the shell helper there always uses the TCP wake on `127.0.0.1:24638` plus Binder. The separate [#136 candidate](https://github.com/Morishima-Yoru/Mirax/issues/136) (`3b0500c`) verified commands and replies over authenticated Binder with the helper from the installed APK.

Prerequisites: Mirax APK installed, USB debugging on, and one authorized device listed by `adb devices`. No local build or `adb push` needed. Run from PowerShell 7.3+ on the repo root:

```powershell
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action start -Serial <serial>
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action verify -Serial <serial>
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action logs -Serial <serial>
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action stop -Serial <serial>
pwsh -File tools/adb-helper/mirax-adb-helper.ps1 -Action restart -Serial <serial>
```

`start` runs the helper from the installed APK classpath as shell UID 2000 in a background host adb process (host stdout/stderr logs and `helper.pid` under `.scratch/adb-helper/<serial>/`), waits for readiness, then verifies the helper PID is shell UID 2000, `127.0.0.1:24638` is listening, and the app reports `owner=HELPER` through the debug `status` adb command. It prints the helper, privilege and debug logcat tags (`MiraxHelper`, `MiraxHelperAuth`, `MiraxHelperClient`, `MiraxHelperRendezvous`, `MiraxPrivilege`, `MiraxDebugCmd`). `verify` repeats those checks; `stop` kills the shell helper, removes the pid file and confirms the wake port closed; `restart` does both.

Stop the helper (`stop`) before replacing the APK, install the new APK, then `start` again so the helper runs from the newly installed APK classpath. A running process alone does not prove Mirax can reach it; use `verify`.

Notes:
- The script targets the shell UID 2000 helper used by debug builds, and the app owner check relies on the debug `status` command ([ADR 0012](docs/adr/0012-shizuku-request-policy.md)). An authorized Shizuku service outranks the helper; a rooted device's `RootHelper` replaces the shell helper with UID 0 (the script refuses to stop a non-shell helper). In those environments expect `owner=SHIZUKU` or a UID 0 helper instead.
- When the device hotspot is active the app skips privilege probing and the helper path stays off.

## Debug build: adb verification commands

Debug builds accept deterministic, allowlisted adb broadcasts for verification; release builds never register this receiver. Results are logged under the `MiraxDebugCmd` logcat tag as `result ...` lines.

```powershell
# Report owner/helper/privilege status after a fresh probe.
adb -s <serial> shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command status

# Request Shizuku authorization without tapping the app (debug only).
adb -s <serial> shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command shizuku-request

# Present a mock device scenario on the real projection UI.
adb -s <serial> shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command mock

adb -s <serial> logcat -d -s MiraxDebugCmd:I
```

The debug build never opens the Shizuku permission dialog from the app UI; `shizuku-request` is its explicit adb trigger. Release builds ask Shizuku once after app initialization when no WFD owner resolves. See [ADR 0012](docs/adr/0012-shizuku-request-policy.md).

## Build from source

```powershell
.\gradlew.bat :app:assembleRelease
```

Output: `app/build/outputs/apk/release/`.

## Checks

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :wfd-helper:lintDebug :app:detekt :app:detektDebug
```

Enable the local pre-commit hook once per clone: `git config core.hooksPath .githooks` (runs `git diff --cached --check` and `:app:detekt`). CI runs unit tests, Android lint and `:app:detektDebug` for pushes and pull requests (`.github/workflows/ci.yml`).

## Verification

[Synthetic E2E](.agents/e2e-testing.md) uses a synthetic source to test the Android receiver. [Windows E2E](tools/windows-e2e/README.md) starts real Windows 11 projection and checks negotiation, the changing picture on the phone and disconnects. Replaying a saved result does not test another APK. After automation, the maintainer tries the same candidate APK before the PR. This playtest does not replace either E2E suite.

## Code layout

- [`app/`](app/) — Android sink UI and receive path
- [`wfd-helper/`](wfd-helper/) — Standalone Gradle module for the privileged WFD beacon and helper entry (embedded into `:app` for all three paths; `:wfd-helper:packageHelperJar` is dev/test only)
- [`tools/pointer-probe/`](tools/pointer-probe/): observes native Windows touch and pen input during projection.
- [`docs/research/`](docs/research/) — Key research notes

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

## For agents

Issues live in `Morishima-Yoru/Mirax`. See [`AGENTS.md`](AGENTS.md).
