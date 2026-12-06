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

Starting in Android 14, AOSP defines `CONFIGURE_WIFI_DISPLAY` as `signature|knownSigner` (`knownCerts="@array/wifi_known_signers"`, empty by default in AOSP; OEM opt-in only) and grants it to `com.android.shell` (UID 2000) via the platform `privapp-permissions-platform.xml` CTS allowlist (`ConcurrencyTest#testP2pSetWfdInfo`).

A normal Play or sideloaded APK cannot call it directly. Elevated paths work via shell UID 2000 or UID 0, with no GMS requirement and no `UiAutomation` involvement.

Supported paths in priority order: **Shizuku** (shell UID 2000) -> **Rooted** (`su` helper, UID 0) -> **Manual ADB helper**. Stock OEM builds granting `CONFIGURE_WIFI_DISPLAY` neither to shell nor to sideloaded APKs (without root) are out of scope.

## Install (Shizuku path, recommended)

1. Install and start [Shizuku](https://shizuku.rikka.app/) on the device; enable it via wireless debugging or root as documented there.
2. Download the latest APK from [GitHub Releases](https://github.com/Morishima-Yoru/Mirax/releases/latest) and sideload it.
3. Open Mirax and grant Shizuku access when prompted.
4. Turn on broadcast in Mirax (or use the Quick Settings tile).
5. On Windows, press **Win+K**, pick the device, and allow input from the device when you want touch or pen input. Enable Touch in Mirax's Picture settings, then interact with the projected Windows content; pen availability depends on the device.

> The Release APK is signed with the Android debug keystore for sideload/testing only. It is not a Play Store signing key.

## Other privilege paths

| Privilege path | How Mirax gets the privilege |
|--------|------------------------------|
| **Shizuku** | Install Shizuku and authorize Mirax. Shell UID 2000 can call `setWfdInfo` on builds that grant that permission to `com.android.shell`. |
| **Rooted** | Magisk / KernelSU / `su`. Mirax starts the helper entry as UID 0 so the sink beacon runs with full WFD permission. |
| **Manual ADB helper** | No Shizuku or root. On compatible devices, sideload the APK and start its embedded helper from a connected PC over ADB. |

> **Unix-socket limit:** On builds that use `@mirax-helper` for manual ADB (including `aa4a143`), this fallback does not work on `HA1CSQTM` (Android 14, SELinux enforcing). SELinux denies `connectto` from Mirax (`untrusted_app`) to the shell helper (UID 2000), even when the helper starts. Use authorized Shizuku or the UID 0 helper instead on this setup. See [ADR 0007](docs/adr/0007-prevent-gesture-exit.md).

Prerequisites: Mirax APK installed, USB debugging on, and one authorized device listed by `adb devices`. No local build or `adb push` needed. Run from PowerShell 7.3+ on the PC:

```powershell
adb shell 'CLASSPATH=$(pm path me.trinitrix.mirax | cut -d: -f2 | tr -d "\r") app_process /system/bin me.trinitrix.mirax.helper.Helper'
```

Leave the ADB shell command running while Mirax uses the helper. Mirax prefers authorized Shizuku, then its root-started helper, then this manual ADB helper. The helper runs from the installed APK, so versions always match.

## Build from source

```powershell
.\gradlew.bat :app:assembleRelease
```

Output: `app/build/outputs/apk/release/`.

## Code layout

- [`app/`](app/) — Android sink UI and receive path
- [`wfd-helper/`](wfd-helper/) — Standalone Gradle module for the privileged WFD beacon and helper entry (embedded into `:app` for all three paths; `:wfd-helper:packageHelperJar` is dev/test only)
- [`tools/pointer-probe/`](tools/pointer-probe/) — Windows Win32 touch/pen probe for Tier 2 HITL verification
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
