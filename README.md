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
3. Open Mirax. Opening the app does not request Shizuku access. If the receiver is unavailable, tap the broadcast control. In the **Broadcast unavailable** dialog, choose **Open Shizuku authorization** if offered, then allow access for Mirax.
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

Check which helper transport your APK uses. On `HA1CSQTM` (Android 14, SELinux enforcing), SELinux blocked the `@mirax-helper` Unix socket in `aa4a143` even though the helper started. Development build `971b8db` also uses that socket. Prefer authorized Shizuku on this setup. The separate [#136 candidate](https://github.com/Morishima-Yoru/Mirax/issues/136) (`3b0500c`) verified commands and replies over authenticated Binder with the helper from the installed APK. Loopback only wakes that helper. This result covers the command channel, not real Windows projection or other builds.

Prerequisites: Mirax APK installed, USB debugging on, and one authorized device listed by `adb devices`. No local build or `adb push` needed. Run from PowerShell 7.3+ on the PC:

```powershell
adb shell 'CLASSPATH=$(pm path me.trinitrix.mirax | cut -d: -f2 | tr -d "\r") app_process /system/bin me.trinitrix.mirax.helper.Helper'
```

Leave the ADB command running while Mirax uses the helper. Stop it before replacing the APK, then start it again from the newly installed version. A running process alone does not prove Mirax can reach it.

## Build from source

```powershell
.\gradlew.bat :app:assembleRelease
```

Output: `app/build/outputs/apk/release/`.

## Verification

[Tier 1](.agents/e2e-testing.md) uses a synthetic source to test the Android receiver. [Tier 2](tools/tier2/README.md) starts real Windows 11 projection and checks negotiation, the changing picture on the phone and disconnects. Replaying a saved result does not test another APK. After automation, the maintainer tries the same candidate APK before the PR. This playtest does not replace either tier.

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
| [`AGENTS.md`](AGENTS.md) / [`.agents/AGENTS.md`](.agents/AGENTS.md) | Agent working agreements |

## For agents

Issues live in `Morishima-Yoru/Mirax`. See [`.agents/AGENTS.md`](.agents/AGENTS.md).
