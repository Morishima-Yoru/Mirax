# E2E Testing & Verification Guide

Mirax has two automated E2E layers plus a separate minimal Shizuku check. CI is
JVM/lint only (`.github/workflows/ci.yml`: `:app:testDebugUnitTest`,
`:app:lintDebug`, `:wfd-helper:lintDebug`, `:app:detektDebug`); it never runs a
device or Windows host.

- **Windows host E2E (unattended):** the single entry
  `tools/windows-e2e/Invoke-HostE2e.ps1` on the assigned host, phone and sink.
  It owns reset/preflight, clean install and seed, Helper/advertising launch,
  the three retained projection legs (`panel`, `windows`, `readiness`), cleanup,
  evidence sealing and the offline aggregate verdict. Exact command, options,
  host reset authority and troubleshooting are in the
  [Windows E2E guide](../tools/windows-e2e/README.md).
- **Android instrumentation E2E:** cold Synthetic quick case plus local/device
  regression cases on the assigned phones. Evidence lives under the run-scoped
  external files directory, with per-case structured records and an offline
  verifier. Windows E2E uses the debug APK and the adb-shell Helper path, not
  Shizuku.
- **Shizuku verification:** separate minimal `ShizukuAssistanceDeviceTest`;
  see §7.

Map #184 owns this refactor; B9 #190 is the terminal unattended-rerun proof and
is not claimed complete by this guide. **#138 was closed superseded, not
completed.** Its five descoped follow-up items — native contact + echo,
one-sided input negatives, same-session Touch on/off, peer-scoped fresh pairing
and overlay pixels — remain follow-up coverage and are never claimed complete.
**#139** (0.1.1 performance/quality evaluation harness) remains valid, reuses
this harness later and is not part of the B9 gate. **HITL** means giving the
owner the tested candidate APK for exploratory use after automated checks,
before integrating into `dev` (development pushes go directly to `dev`, no PR
required; `main` receives releases only); the owner waived HITL for map #184
changes. See the [domain definitions](../docs/CONTEXT.md#e2e-測試與驗證).

## 1. Assigned environment, baseline and reset boundaries

- **Assigned hardware only:** phones `HA1CSQTM` (Vanilla Android 14),
  `FILFVGGQGAF6WSSW` (TCL Android 15) and `RFCW91N2T2T` (Samsung Galaxy Z Fold 5,
  Android 16), and the assigned Windows 11 host (`DESKTOP-2JHJLHH`, session 1).
  Never touch an unassigned device or display.
- **Phone baseline:** exact `adb get-serialno` match, user 0, awake/unlocked
  display, launcher foreground, English locale (`en`/`en-*`), Wi-Fi Direct idle,
  no foreign dialog, and explicit privilege state. Unattended E2E uses the debug
  APK with the adb-shell Helper (`tools/adb-helper/mirax-adb-helper.ps1`, owner
  `HELPER`); Shizuku is separate.
- **Windows baseline:** unlocked interactive active console session, no
  LogonUI, `zh-TW` UI, Miracast/Extend available, no stale
  `SystemSettings`/Cast/pattern window, and a single identifiable assigned
  sink. The Windows host driver uses Traditional Chinese selectors/labels and
  English phone controls; preflight asserts that selector/label baseline before
  dispatch and stops early on drift with `preflight.json`/`phone-preflight.json`.
- **Clean install and binding:** derive the reviewed Git tree from a clean
  checkout (`git rev-parse 'HEAD^{tree}'`), bind it with the candidate APK/test
  APK/Helper hashes in `artifacts.sha256`, clean-uninstall both Mirax packages,
  install both APKs and compare installed hashes. Clear restored app data with
  `adb -s <serial> shell pm clear me.trinitrix.mirax` after install before any
  seed or launch; Fold 5 restores legacy preinstalled preferences from Android
  backup otherwise. Seed `shared_prefs/mirax_session.xml` from
  `standard.xml`/`custom.xml` only on the newly installed app via `run-as` and
  verify its hash; require empty history absence before launch where applicable.
  Never clear all system peers.
- **Logs and preservation:** never run `logcat -c`. Use `logcat -d` for
  diagnosis and supporting evidence; JUnit assertions/structured verdicts, not
  log text, decide pass/fail. Preserve raw failures untouched.
- **Host reset authority (owner override for map #184, 2026-12-19):** on the
  assigned host/session the harness may stop assigned-session `SystemSettings`,
  close visible Cast/pattern windows and verify residual state on every run,
  recording actions/final states in `host-reset.jsonl`. It refuses the wrong
  host/session, LogonUI/interactivity violations, or active Miracast topology
  (`tech=15`) when restoration is unavailable. Unrelated apps/documents and
  other devices/displays are out of scope. Details:
  [Windows E2E guide](../tools/windows-e2e/README.md).
- **No retry:** a leg/case is dispatched once; bounded waits inside a case are
  allowed, but never re-dispatch a failed leg/case or rerun the whole run to get
  green. A required failure or missing/ambiguous evidence can never become PASS.

## 2. Unattended flows

### Windows retained projection

Run the single host entry `tools/windows-e2e/Invoke-HostE2e.ps1` as documented in
the [Windows E2E guide](../tools/windows-e2e/README.md). It owns reset/preflight,
clean install and seed, Helper/advertising launch, the retained driver (three
legs `panel`, `windows`, `readiness`), cleanup and sealing. The final readiness
leg is followed by a `ready-after-end.jsonl` probe proving the listening
dashboard, so the last leg is not structurally UNKNOWN; an incomplete probe or
other missing proof still yields `UNKNOWN`, never `PASS`. Early
preflight/install failures stop before any retained manifest, and requested
option profiles follow the trigger table below.

### Android cold Synthetic quick case

With an assigned, unlocked phone whose launcher is foreground and `<run-id>` a
new run identifier, clean-install both candidate APKs and run the cold quick
case:

```powershell
$serial = '<assigned-serial>'
$runId = '<new-run-id>'
$runDir = '<new-absolute-durable-run-dir>'
adb -s $serial uninstall me.trinitrix.mirax
adb -s $serial uninstall me.trinitrix.mirax.test
adb -s $serial install -r app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s $serial shell pm clear me.trinitrix.mirax
adb -s $serial shell input keyevent KEYCODE_WAKEUP
adb -s $serial shell wm dismiss-keyguard
adb -s $serial shell input keyevent KEYCODE_HOME
adb -s $serial shell am instrument -w -r -e miraxRunId $runId `
    -e class 'me.trinitrix.mirax.synthetic.SyntheticProjectionDeviceTest#loopbackPlayback_touch_panelDisconnect' `
    me.trinitrix.mirax.test/androidx.test.runner.AndroidJUnitRunner
```

The case starts cold/idle: no `MainActivity`, `PictureActivity`, advertising,
projection or WFD owner. The test starts the synthetic source and opens
`PictureActivity` after PLAY; assertions cover deterministic session state,
decoded frames and projection UI. `DeviceBaseline.evidenceDir` writes under the
target app's external files directory (`.../files/mirax-evidence/<miraxRunId>/`),
never `app.cacheDir`. Pull that run directory into the durable store before
uninstalling both packages:

```powershell
adb -s $serial pull "/sdcard/Android/data/me.trinitrix.mirax/files/mirax-evidence/$runId/." $runDir
adb -s $serial shell am force-stop me.trinitrix.mirax
adb -s $serial uninstall me.trinitrix.mirax.test
adb -s $serial uninstall me.trinitrix.mirax
```

### Android structured per-case records and offline replay

Opt-in `DeviceBaselineRule(prefix, structured = true)` (class-level rule on
`SyntheticProjectionDeviceTest` and `ProjectionPanelEntryTest`) stores sealed
per-case evidence in the same run-scoped directory. Every executed method in
those classes writes a record; the quick and two panel-drag cases populate
actions/assertions:

- `cases/<label>/record.json`: rule version, class/method, outcome, start time,
  duration, pre/post baseline references and hashes, timed `actions`, named
  `assertions`, bounded `logcat.txt` slice hash/bytes and final screenshot
  hash/bytes; write errors are recorded without hiding the original failure.
- `baseline-<label>-pre.json` / `baseline-<label>-post.json` (long labels are
  truncated; read exact paths from `record.json`): device/session/prefs/history
  snapshots (`stateSha256`) using the shared baseline rule (`-post` is the final
  state).
- `cases/<label>/logcat.txt`: raw tail captured with `logcat -d -v threadtime -t
  1200` (never clears the buffer) and `screenshot.png` from `UiDevice`.
- `PASS` requires the recorded `junit.completed` marker and all assertions to
  pass, valid pre/post baselines, non-empty logcat/screenshot slices and no
  errors; JUnit assumption skips become explicit `NOT_RUN` with a reason; other
  failures stay `FAIL`. Missing/forged records recompute `UNKNOWN`/`FAIL`, never
  `PASS`.

Seal and verify offline (stdlib-only; no Gradle/device/network):

```powershell
$runDir = '<absolute-run-dir>'
$commit = '<40-hex-commit>'
$tree = '<40-hex-tree>'
$serial = '<assigned-serial>'
$checkout = '<clean-checkout>'
python -B tools/android-e2e/evidence.py seal `
    --run-dir $runDir --commit $commit --tree $tree --serial $serial `
    --app-apk app/build/outputs/apk/debug/app-debug.apk `
    --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Repeat --required <case-label> to mark only that label required.
python -B tools/android-e2e/evidence.py verify `
    --run-dir $runDir --expected-tree $tree --checkout $checkout
```

`seal` writes canonical `manifest.json` (commit/tree/serial/APK hashes, required
labels, evidence and record hashes) and `verdict.json`. Without `--required`,
every sealed case label is required; pass `--required <label>` to mark the
declared B9/gate subset. `verify` recomputes per-case and aggregate outcomes; a
forged or contradictory per-case claim recomputes to `UNKNOWN`/`FAIL` with exit
0 (never `PASS`). Byte-mismatched existing `verdict.json`, tampered/extra/missing
or linked files, duplicate keys and wrong tree/checkout/APK hashes fail with
exit 2; integrity-valid output with `FAIL`/`UNKNOWN` exits 0. The verdict
carries `required`, `changeTriggered` and `notRun` matrices, including the five
`#138/#189` follow-ups explicitly `NOT_RUN` (never claimed complete).

## 3. Declared matrix, triggers and timing

| Lane | Cases | Role / trigger |
| --- | --- | --- |
| **B9 gate (`E2E_GATE`)** | Cold Synthetic quick (`SyntheticProjectionDeviceTest#loopbackPlayback_touch_panelDisconnect`); Windows retained 3 legs (`panel`, `windows`, `readiness`) through `Invoke-HostE2e.ps1` with only requested profile options; host-driven cold receiver lease check (`RetainedInputDeviceTest#holdRetainedReceiver` via `Invoke-Retained.ps1 -CheckReceiver`) | Declared reduced gate for B9 #190. Explicit `UNKNOWN`/`NOT_RUN` never counts as `PASS`. Cold Synthetic alone cannot prove Windows behavior. |
| **Change-triggered profiles** | Windows options `-CustomMode`, `-AudioProbe`, `-InspectInput`, `-ObserveGroup`, `-ObserveOverlay` | Run only for affected code or when chosen. Requested `-CustomMode`/`-AudioProbe` add required `customMode`/`audioSequence` leg results; requested `-ObserveGroup`/`-ObserveOverlay` add optional `PASS`/`UNKNOWN` proof states; `-InspectInput` adds no contact/echo result; unrequested `-CustomMode`/`-AudioProbe`/`-ObserveGroup`/`-ObserveOverlay` appear in `changeTriggered` as `NOT_RUN`. None closes the five descoped #138 follow-ups. |
| **Local/device regression** | Remaining `LOCAL_UI_REGRESSION` and `CHANGE_TRIGGERED` `androidTest` classes; full class triage in B3 #204 (`b3-20261219/lane-matrix.md` in the durable store) | Not the automatic B9 gate; run when the affected area changes or for a full candidate regression on assigned phones. |
| **JVM/CI** | `:app:testDebugUnitTest` (including moved `ConnectionHistoryLimitTest`), lint and detekt as in `.github/workflows/ci.yml` | Every PR; no device/host execution in CI. |

Recheck the Windows retained path after changes to advertising, routing,
negotiation, video, teardown or Cast; pairing/input/media changes trigger the
corresponding functional observations below. `#139` remains available for
performance/quality measurement using the same harness, separate from functional
acceptance.

**Timing is measured, not asserted.** The cold Synthetic quick path keeps the
B2 target of ≤2 minutes from ready artifacts through clean install, identity
checks, assertions, evidence capture and restored state, unattended and without
retry; record actual wall time, build time and first-attempt failures separately.
Windows legs use bounded discovery/wait windows and three sequential
connections, recording host/device wall-clock separately from build/queue time;
there is no evidenced 2-minute Windows claim. Per-case Android records include
measured duration; Windows evidence keeps leg timestamps. Changes to a
fixture/observer/driver/device baseline invalidate that case's prior evidence;
untriggered evidence is not a new PASS.

## 4. Functional observation and verdict rules

- **Negotiation:** compare host M3 query, sink offer, host M4 selection and the
  actual stream. A standard preferred mode must match width, height and
  negotiated refresh rate. For `microsoft_custom_video_formats`, waive only if
  complete host negotiation shows no extension support; fallback and stream
  consistency are never waived. Missing evidence is `UNKNOWN`, not a waiver.
- **Picture:** record the run's advancing marker separately from corner/geometry
  completeness. In proportional mode all four distinct corner marks belong in
  their expected positions; letterboxing is valid.
- **Audio:** when LPCM is negotiated, play a known sound/silence/sound sequence
  and check that sequence in PCM accepted by Android `AudioTrack`; record audio
  separately from picture.
- **Input observation:** the current harness sends no ADB contact stimulus and
  the v1 Windows collector binds no Windows native event or returned marker
  (`inputDelivery`/`inputEcho` stay `NOT_RUN`). `-InspectInput` only observes
  Windows consent and digitizer mapping. Native contact/echo, one-sided
  negatives and live Touch switching remain the descoped #138 follow-up
  coverage; timestamps and independent delivery/echo checks are required when
  that follow-up is implemented.
- **Ending / disconnect:** test Windows-initiated stop and phone panel end
  separately. Record the actual action; verify projection/input stopped and the
  sink can accept a new projection (`next PLAY` readiness or the final
  `ready-after-end.jsonl` dashboard proof). A stop before the requested action
  is not evidence the action worked. An unexpected drop is **GLOBAL FAIL**:
  stop dispatch, leave unstarted cases `NOT_RUN`, preserve active step/timestamps,
  topology, RTSP/UIBC state, picture/marker evidence and `logcat -d`, then clean
  up owned resources; reconnecting/retrying cannot make it green.
- **Nonfatal failure:** preserve `FAIL`; only independent cases whose own
  preconditions still hold may continue. Any required failure or missing
  evidence excludes `PASS`.
- **UI component checks:** with the stream active and `PictureActivity` in front,
  check the Debug Overlay's semantic/visible bounds via UiAutomator or an
  in-process assertion when the custom view is not exposed; use a composed
  screenshot for drawn canvas pixels, never hardcoded single-device bounds.

## 5. Evidence store, offline replay and durable memory

- New evidence lives only under
  `C:/Users/User/.local/share/opencode/artifacts/mirax/<run-name>/` (or another
  durable store explicitly assigned by the task). Old
  `C:/Users/User/AppData/Local/Temp/opencode/mirax/...` paths are historical and
  irretrievable; never cite temp paths as evidence. Bind receipts/resolution
  comments to the candidate commit/tree and durable artifact paths.
- A run resolution (`<run-name>/*-resolution.md`) is the authoritative summary
  with exact commands, exit statuses, evidence paths and limits. Raw logs/JSON,
  sealed manifests and per-run `verdict.json` are frozen evidence; do not edit,
  rerun or rewrite them for bookkeeping.
- **Windows offline replay:** standalone `python -B
  tools/windows-e2e/verify_evidence.py <run-dir> --expected-tree <tree>
  --checkout <clean-checkout>` (no Gradle/device/network) validates the sealed
  manifest/rule version/all evidence/record/observer/APK/binding hashes, checks
  the candidate checkout when supplied, recomputes per-leg and aggregate
  verdicts deterministically, and emits byte-identical canonical JSON; missing,
  tampered or wrong-candidate evidence fails closed (`exit 2`) or recomputes
  `UNKNOWN`, never `PASS`. See the [Windows E2E guide](../tools/windows-e2e/README.md)
  for sealed tree contents and verdict matrix semantics.
- **Android offline replay:** `tools/android-e2e/evidence.py verify` (above)
  recomputes from sealed baseline/record/slice evidence with no Gradle, device
  or network.
- **Map and compact memory:** live map #184 and its child tickets are canonical.
  Resume by reading open children in locked order, claiming the first unblocked
  ticket and keeping its concise resolution comment; `artifacts/mirax/INDEX.md`
  is the compact evidence index (one line per run, no hash dumps) and
  `.scratch/goal-contract.md` in the active worktree is the short resume state.
  Open raw logs only for a named failure.

## 6. Troubleshooting and handoff

| Area | Inspect first | Rule / handoff |
| --- | --- | --- |
| Android case/setup | `cases/<label>/record.json`, baseline pre/post JSON, captured logcat/screenshot, `MiraxBaseline`/`MiraxCaseEvidence` logs | Unconfirmed preconditions become `NOT_RUN`; missing slices/errors recompute `UNKNOWN`, never `PASS`; re-prepare a clean baseline rather than mutating stored peers. |
| Binding mismatch | `candidate.json`, `artifacts.sha256`, `--checkout`/`--expected-tree` verification | Rebuild/bind the reviewed candidate; never patch a manifest or credit a different APK/tree. |
| Windows host/leg issues | See the Windows guide's troubleshooting table | Preflight/reset/Helper/discovery failures stop closed or stay `UNKNOWN`; never retry the same run to green. |

## 7. Minimal Shizuku-scoped device test (ADR 0012)

Separate from unattended E2E (which uses the debug APK + adb-shell Helper),
`me.trinitrix.mirax.shizuku.ShizukuAssistanceDeviceTest` verifies that
authorized Shizuku resolves as WFD owner and reaches confirmed listening
(`ScreenPhase.ADVERTISING`) through the shell-UID Shizuku user service while the
app does not hold `CONFIGURE_WIFI_DISPLAY`. Run only on an assigned device after
clean-uninstalling/installing both candidate APKs. With
`$serial = '<assigned-serial>'` and candidate APK paths from a clean build:

```powershell
adb -s $serial uninstall me.trinitrix.mirax
adb -s $serial uninstall me.trinitrix.mirax.test
adb -s $serial install -r app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s $serial shell pm clear me.trinitrix.mirax
adb -s $serial shell am start -n me.trinitrix.mirax/.ui.home.MainActivity
adb -s $serial shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command shizuku-request
adb -s $serial shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command status
adb -s $serial shell am instrument -w -e class me.trinitrix.mirax.shizuku.ShizukuAssistanceDeviceTest me.trinitrix.mirax.test/androidx.test.runner.AndroidJUnitRunner
adb -s $serial logcat -d -s MiraxShizukuTest:I MiraxShellService:I MiraxWfdBridge:V MiraxDebugCmd:I
```

The debug status command prints deterministic `result command=status ...` lines
(including `owner=SHIZUKU ... shizukuAuthorized=true` when authorized).

**Step A1 — Shizuku authorization dialog:** a Shizuku authorization dialog may
be handled only under standing pre-authorization: use `adb -s $serial`, verify
via UiAutomator dump that the foreground dialog is Shizuku's
`Allow <AppLabel> to access Shizuku?` prompt, and attribute the requester to the
Mirax package under test via launch context, foreground app or activity
task/caller info — never dialog text alone. If attribution is not confirmed, do
not tap; record that check `NOT RUN`, continue independent work and report it.
Tap `Allow` only at actual reported bounds, then verify the dialog is gone and
Mirax is foreground again. Never touch other devices, apps, permissions or data.
Missing Shizuku service or ungranted permission skips the test as
`UNKNOWN`/`NOT RUN`, never `PASS`.
