# E2E Testing & Verification Guide

> **Two-Tier E2E (`#95`):** C4a retired the legacy Win+K `scripts/*.ps1` helpers. C4b added the **Tier 1 Synthetic Miracast Source** harness in the `debug`, `test`, and `androidTest` source sets for deterministic Android-side checks. **Tier 2 Real Win11 HITL smoke** uses manual Win+K and the Windows Win32 touch/pen probe at `tools/pointer-probe/MultiTouchProbe.cs` to verify real Windows interoperability. C4c completed Tier 1 under `#128` and published the [Tier 2 signoff checklist](../docs/research/c4c-tier2-hitl-signoff.md). Tier 2 remains **UNKNOWN** pending manual execution and signoff.

This guide covers Android-side `adb` and `UiAutomator` procedures for both tiers.

---

## 1. Core Toolchain & Prerequisites

To perform device-side App UI testing, we recommend setting up one of the following testing frameworks:
- **Python UIAutomator2 (Recommended for Agentic flow)**: run a script with `uv run --no-project --python 3.14 --with uiautomator2 python path/to/script.py`.
- **AndroidX UiAutomator**: `androidx.test.uiautomator:uiautomator` (for native instrumentation tests)

**Key Verification Targets**:
- **View Hierarchy (UiAutomator)**: Checks exposed Android nodes for visibility and non-empty bounds.
- **Logcat (ADB)**: Provides diagnostic context for codec, session, and P2P state.

---

## 2. Test Environment Setup

1. **Verify ADB Connection**:
   ```pwsh
   adb devices
   ```
2. **Preserve Logs**: Use `adb logcat -d` to collect logs without clearing the device buffer.
   * **Output location**: Write every experiment artifact — logcat dumps, probe logs, UI screenshots — into a single per-run directory under the OpenCode temp dir (`C:/Users/User/AppData/Local/Temp/opencode/mirax/<run-name>/`). Never scatter logs or screenshots into the repo root or working tree.

---

## 3. End-to-End Execution Flow

### Step A: Tier-Specific Setup
- **Tier 1:** Start `SyntheticProjectionDeviceTest` with Mirax cold and idle. Do not launch Mirax first: `MainActivity` must not be showing, `PictureActivity` must not exist, advertising and projection must be off, and there must be no active WFD owner. The test starts the synthetic source and opens `PictureActivity` after PLAY.
- **Tier 2:** Open Mirax and enable broadcasting. The operator opens Win+K and selects the intended sink.

### Step A1: Shizuku authorization dialog (standing pre-authorization)
The user has granted standing pre-authorization for future Mirax device tests: when a Shizuku authorization dialog appears, handle it via adb without waiting for the user. Use `adb -s <serial>` with the user-specified serial; confirm via UiAutomator dump that the foreground dialog is Shizuku's `Allow <AppLabel> to access Shizuku?` prompt (app label only, no package name in the dialog); attribute the requester to the Mirax package under test via launch context, foreground app, or activity task/caller info, never from dialog text alone. If the requester cannot be confirmed as the current Mirax test package, stop and ask. Tap `Allow` at its actual reported bounds, never hardcoded coordinates; then verify the dialog is gone, the Mirax test app is foreground again, and record the handling. Other devices, apps, permissions, WFD prompts, or data changes are out of scope: stop and wait.

### Step B: Assert Outcomes and Collect Diagnostics
Tier 1 passes on deterministic assertions: the session reaches the expected state, the decoder produces frames, and the projection UI is visible (including the Debug Overlay when enabled). For Tier 2, record the real Win11 connection, rendered picture, and native touch/pen evidence.

Use logcat for diagnosis and supporting evidence only; log messages do not determine pass or fail.
```pwsh
adb logcat -d -t 60 -s MiraxWfdBeacon:V MiraxSession:V MiraxSink:V MiraxH264:V PictureActivity:V
```

---

## 4. UI Component Assertions (UiAutomator)

When the stream is active and `PictureActivity` is in the foreground, check the enabled Debug Overlay's visibility and bounds. Use an in-process view assertion if the hierarchy does not expose the custom view. Use a screenshot to verify Canvas pixels; text selectors cannot read the drawn labels.

### Via direct ADB Dump (Fallback)
```pwsh
adb shell "uiautomator dump /sdcard/dump.xml && cat /sdcard/dump.xml" | Select-String "DebugOverlayView"
```
*Expected*: If exposed, the `DebugOverlayView` (or expected debug-overlay) node has visible, non-empty bounds. Never assert hardcoded single-device pixel bounds.

### Via Python UIAutomator2 (Preferred)
Example foreground check:
```python
import uiautomator2 as u2
d = u2.connect() # connects via adb
assert d.app_current()['package'] == "<mirax.package.name>"
```

---

## 5. Typical Troubleshooting

| Issue | Check | Where to look |
|---|---|---|
| Connection not initiated | Tier 1: source fixture startup. Tier 2: Win+K target selection, WFD privilege, and Wi-Fi Direct group. | `adb logcat -d -t 50 -s MiraxWfdBeacon:V MiraxPrivilege:V` |
| `PictureActivity` does not open | Session state and `BringProjectionToFront` effect | `MiraxSession.enterPlay()` and `SessionHost` effect handling |
| Overlay not updating | `showDebugOverlay` and `showPicture` while projection is active | `ProjectionDebugOverlayController.startUpdates()` and decoder stats |
| Overlay node missing from dump | Overlay disabled or not exposed in the hierarchy | Check `DebugOverlayView` visibility and bounds in-process; use a screenshot for drawn content |
