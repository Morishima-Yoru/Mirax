# E2E Testing & Verification Guide

> **Automated E2E:** Synthetic E2E checks the Android receiver with a synthetic source. Windows E2E requires a reusable automated harness driving real Windows 11 projection. The [C4c record](../docs/research/c4c-windows-e2e-hitl-signoff.md) documents Synthetic E2E and observation points, not a completed Windows E2E harness or run. Windows E2E remains **UNKNOWN** without attributable automated evidence. **HITL** means giving the owner the tested candidate as an APK for exploratory use after unit and E2E tests finish, before opening a PR to `main`. See the [domain definitions](../docs/CONTEXT.md#e2e-測試與驗證).

This guide covers Android-side `adb` and `UiAutomator` procedures for both E2E suites.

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
   * **Output location**: Write every experiment artifact — logcat dumps, probe logs, UI screenshots — into a single per-run directory under the durable store (`C:/Users/User/.local/share/opencode/artifacts/mirax/<run-name>/`). Never scatter logs or screenshots into the repo root or working tree. Bind receipts to the candidate commit/tree and artifact SHA-256, and cite repo-relative paths, not temp absolute paths.

---

## 3. End-to-End Execution Flow

### Step A: E2E Suite Setup
- **Synthetic E2E:** Start `SyntheticProjectionDeviceTest` with Mirax cold and idle. Do not launch Mirax first: `MainActivity` must not be showing, `PictureActivity` must not exist, advertising and projection must be off, and there must be no active WFD owner. The test starts the synthetic source and opens `PictureActivity` after PLAY.
- **Windows E2E:** On an authorized host and sink, the harness must initiate native Windows projection to that sink. A manually connected display does not verify initiation. If the harness is unavailable or the target is ambiguous, do not touch another display; mark the affected case NOT RUN and continue independent cases.
- **Discovery:** Find the designated advertising sink in Windows Cast. A remembered entry is sufficient when it connects to that sink in this run. With sink advertising and Windows discovery confirmed, absence of the target throughout the observation window is a discovery FAIL; negotiation remains NOT RUN. If same-name entries cannot be distinguished, record ambiguous identity and do not select one.
- **Extended output:** Capture negotiation from the start. Before displaying any pattern, resolve the current Mirax display output and ensure Windows is in Extend mode. Set Extend only if needed and leave it set afterward. The display number may change between sessions. If the output cannot be confirmed, do not show patterns; dependent cases remain NOT RUN.

### Step A1: Shizuku authorization dialog (standing pre-authorization)
The user has granted standing pre-authorization for future Mirax device tests: when a Shizuku authorization dialog appears, handle it via adb without waiting for the user. Use `adb -s <serial>` with the user-specified serial; confirm via UiAutomator dump that the foreground dialog is Shizuku's `Allow <AppLabel> to access Shizuku?` prompt (app label only, no package name in the dialog); attribute the requester to the Mirax package under test via launch context, foreground app, or activity task/caller info, never from dialog text alone. If the requester cannot be confirmed as the current Mirax test package, do not tap; record that check NOT RUN, continue independent work, and report it in the handoff. Tap `Allow` at its actual reported bounds, never hardcoded coordinates; then verify the dialog is gone, the Mirax test app is foreground again, and record the handling. Other devices, apps, permissions, WFD prompts, or data changes are out of scope: do not touch them; record the affected case NOT RUN and continue independent work.

### Step B: Assert Outcomes and Collect Diagnostics
Synthetic E2E passes on deterministic assertions: the session reaches the expected state, the decoder produces frames, and the projection UI is visible (including the Debug Overlay when enabled).

- **Negotiation:** Compare the host's M3 query, the sink's offer, the host's M4 selection and the actual stream. A standard preferred mode must match width, height and negotiated refresh rate. For a requested `microsoft_custom_video_formats` mode, waive that mode case only if the host negotiation shows no support; do not infer support from a Windows build or the sink's own response. If the host supports the extension and the sink correctly offered the target, choosing another mode fails the specified-mode case. An actual stream that contradicts an explicit selection fails. Missing evidence is UNKNOWN, not a waiver.
- **Picture:** Show every pattern on the target extended output. Patterns can share a session while pairing, negotiation and target are unchanged. On the phone, check this run's advancing marker separately from completeness and orientation: in proportional mode, all four distinct corner marks belong in their expected positions; letterboxing is valid.
- **Audio:** In a real projection session that negotiates LPCM, Windows plays a known sound, silence, then sound sequence. Check for that sequence in the PCM samples accepted by Mirax's Android `AudioTrack` in the same session. Record audio separately from picture. Run on the final PR candidate, or earlier after changes to audio playback, the RTP reader or the shared demultiplexer.
- **Touch:** All test touch input is simulated via ADB on the receiving device, for both finger and stylus. The short test targets a relative region of the pattern. Record the Windows native event; change the marker only if its tool type and region match the stimulus. Check event delivery and the matching marker returning to the phone separately. Keep the timestamps bound to the stimulus and its echo for functional replay.
- **Initial touch-off regression (required behavior):** Start with Mirax Touch off. Its M3 UIBC capability answer must still advertise HIDC. With Windows allow-input on and a negotiated UIBC port, verify that the phone forwards no new contacts while off. Turn Mirax Touch on during playback and repeat the ADB stimulus: require the correct Windows event and matching marker on the phone in the same projection session, without reconnecting. Turning it off again must end active contacts and block new ones while playback continues. Windows consent remains independent.
- **Scope:** [#138](https://github.com/Morishima-Yoru/Mirax/issues/138) (completed) established the functional E2E harness and offline verdict replay after the [debug Mock Device](https://github.com/Morishima-Yoru/Mirax/issues/137). Preserve raw observations needed for each functional verdict. The dedicated projection performance and quality evaluation harness is [#139 (0.1.1)](https://github.com/Morishima-Yoru/Mirax/issues/139), separate from functional acceptance. Older experiments are reference material only.

Use logcat for diagnosis and supporting evidence only; log messages do not determine pass or fail.
```pwsh
adb logcat -d -t 60 -s MiraxWfdBridge:V MiraxPrivilege:V MiraxSession:V MiraxSink:V MiraxH264:V MiraxAudio:V MiraxUibc:V
```

### Step C: Disconnect verdict

Test two intentional endings separately: Windows stops projection, or ADB drives the Mirax panel's end-and-confirm action. Record the action actually issued and verify projection and input have stopped and the sink can accept a new projection, before harness cleanup. A drop before the requested action is not evidence that the action worked.

An unexpected projection disconnect is **GLOBAL FAIL** for the entire run. Stop dispatching cases, leave unstarted cases NOT RUN and preserve prior results. Before cleanup, capture the active case/step and timestamps, Windows display topology, last RTSP exchange, last observed pattern/input marker, device state and `adb -s <serial> logcat -d` from the assigned sink. Then clean up owned resources. Reconnecting or retrying cannot turn the failed run green.

### Step D: Independent cases and offline verdicts

If an assertion fails but projection remains connected, preserve the FAIL. Leave cases that require the failed condition NOT RUN; continue independent cases only while their own preconditions still hold. For example, a 60 Hz preference negotiated at 30 Hz fails the specified-mode case, but does not by itself invalidate a correctly targeted input echo. The run cannot pass after a required case fails.

Use the same verdict rules live and offline. Bind each result to the original run, candidate, rule version and raw observations so it can be recomputed without another connection. Missing evidence stays UNKNOWN. Offline replay is not another execution and cannot credit a different APK.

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
| Connection not initiated | Synthetic E2E: source fixture startup. Windows E2E: Win+K target selection, WFD privilege, and Wi-Fi Direct group. | `adb logcat -d -t 50 -s MiraxWfdBridge:V MiraxPrivilege:V MiraxP2pBinder:V` |
| `PictureActivity` does not open | Session state and `BringProjectionToFront` effect | `MiraxSession.enterPlay()` and `SessionHost` effect handling |
| Overlay not updating | `showDebugOverlay` and `showPicture` while projection is active | `ProjectionDebugOverlayController.startUpdates()` and decoder stats |
| Overlay node missing from dump | Overlay disabled or not exposed in the hierarchy | Check `DebugOverlayView` visibility and bounds in-process; use a screenshot for drawn content |

## 6. Proposed E2E cadence

The E2E suite identifies the source; cadence identifies when to run a case. Both sink-side fresh pairing and ordinary reconnect are required behaviors. Windows keeps its record of the phone in both cases. A debug control sets a precondition; it does not prove which pairing path actually ran.

| When | Case and required observation | What triggers the run |
| --- | --- | --- |
| Development loop | Cold Synthetic E2E `SyntheticProjectionDeviceTest#loopbackPlayback_touch_panelDisconnect`: PLAY, fresh decode, input, panel and confirmed teardown. A repeated synthetic frame cannot prove a changing Windows desktop. | Default quick check for receiver behavior changes. If the full cycle exceeds the quick budget, require it for changes to RTSP/transport, decoder, input, or projection/session lifecycle. |
| Essential real-host case | With the pair retained and the session disconnected, Windows initiates projection to the assigned sink. Compare M3 offer, M4 selection and actual stream; read this run's advancing pattern at the sink; disconnect cleanly. | Promote to the development loop when affordable. Until then: changes to advertising/owner selection, `P2pNetworkBinder.bind`, RTSP offer/selection, RTP/decode/render, session teardown, or the Windows casting/topology driver. |
| Pairing cases | With no app-side host history, verify projection while the system pairing remains usable. Separately, with the sink unable to reuse the test peer's pairing, require evidence of fresh pairing and successful projection. The first result is not proof of the second. Never clear all peers to set up the latter. | App-state case: changes to `ConnectionHistory` storage/restore or source identity. Fresh-pair case: changes to `PrimarySinkBeacon` persistent-group discovery, peer admission/WPS, `SavedP2pGroups`, or the debug APK/Helper control for this condition. Pairing-path changes also trigger the retained-pair control. |
| Native input | Run the short positive with Windows allow-input and Mirax Touch both on. For each negative, turn off just one of the two and repeat the same ADB input. In both negatives the picture keeps advancing, with no matching Windows contact or new input marker. A both-off case adds no independent check. | Changes to `UibcTouchChannel`/HIDC reports, `ProjectionInputRouter`, `PictureTouchMap`/placement, pointer capture, or the shared P2P socket binding. |
| Functional media | Inspect the current run's advancing picture and, when negotiated, its known LPCM sequence at the software playback output. | Changes to `MpegTsDepacketizer` or the RTP reader trigger both video and audio checks; changes limited to `H264SurfaceDecoder` or `LpcmAudioPlayer` trigger the affected leg. |
| Pre-PR routine | On the final candidate, run the agreed secondary combinations once: e.g. alternate panel entry and return, non-default scale/geometry and display-mode combinations on the assigned devices. Use Android UI tests where a real Windows source adds no evidence. | Not per edit. Run on the final PR candidate; repeat only invalidated evidence. The release APK/Helper debug-control isolation audit also belongs here (an artifact check, not an E2E case); run it earlier if build types, manifests, source sets or Helper packaging change. |

**Cost and reuse:** Proposed quick budget: two minutes from ready artifacts through clean install, identity checks, assertions, evidence capture and restored device state, unattended and without a retry to get green. Track build time and host/device queue time separately; a case that routinely needs a booked Windows host is change-triggered even if its assertions are fast. Measure actual wall time and first-attempt failures before promoting a case. A known failure is not a stable pre-PR-only case. Changes to a case's fixture, observer, host/driver or device baseline invalidate that case's evidence. An untriggered case is not a new PASS; the active candidate's acceptance requirements still apply. The owner's APK playtest follows the automated checks.

## 7. Minimal Shizuku-scoped device test (ADR 0012)

Separate from universal E2E (which uses debug + the adb-shell Helper), `me.trinitrix.mirax.shizuku.ShizukuAssistanceDeviceTest` verifies that authorized Shizuku resolves as the WFD owner and that the production owner path reaches confirmed listening (`ScreenPhase.ADVERTISING`) through the shell-UID Shizuku user service while the app itself does not hold `CONFIGURE_WIFI_DISPLAY`. Run it only on an assigned device, after clean-installing the candidate debug and test APKs:

```powershell
adb -s <serial> uninstall me.trinitrix.mirax
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s <serial> shell am start -n me.trinitrix.mirax/.ui.home.MainActivity

# Deterministic debug trigger (ADR 0012 item 3).
adb -s <serial> shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command shizuku-request
adb -s <serial> logcat -d -s MiraxDebugCmd:I
```

If a Shizuku `Allow Mirax to access Shizuku?` dialog appears, handle it only per Step A1 above (confirm attribution to the Mirax package under test, tap `Allow` at its reported bounds, verify the dialog is gone and Mirax is foreground, record the handling). Confirm authorization with the debug status command (`result command=status status=accepted owner=SHIZUKU ... shizukuAuthorized=true ...`), then run the test and capture its logcat tag `MiraxShizukuTest`:

```powershell
adb -s <serial> shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command status
adb -s <serial> shell am instrument -w -e class me.trinitrix.mirax.shizuku.ShizukuAssistanceDeviceTest me.trinitrix.mirax.test/androidx.test.runner.AndroidJUnitRunner
adb -s <serial> logcat -d -s MiraxShizukuTest:I MiraxShellService:I MiraxWfdBridge:V MiraxDebugCmd:I
```

Missing Shizuku service or an ungranted permission skips the test (`UNKNOWN`/`NOT RUN`; never `PASS`). Never treat an unattributed dialog as authorization and never run Shizuku operations on devices outside the ticket assignment.
