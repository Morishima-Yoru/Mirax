# Windows 11 projection checks

`Invoke-HostE2e.ps1` is the single unattended Windows E2E entry for the assigned
host, phone and sink. It owns host reset and preflight, clean install and seed,
cold launch/advertising, the three retained projection legs (`panel`, `windows`,
`readiness`), cleanup, evidence sealing and the offline aggregate verdict. It is
not run by CI; CI stays JVM/lint only. Device baseline and functional observation
rules are in the [device E2E guide](../../.agents/e2e-testing.md).

Do not preconnect the display, run `Invoke-Leg.ps1` directly, or use the pointer
probe's desktop-wide `Main` as a driver. `Invoke-Retained.ps1` is the leg driver
invoked by the host entry (and remains available for operator-only fallback).
Map #184 owns the refactor; B9 #190 is the terminal proof and is not claimed
complete by this guide.

`#138` was closed **superseded**, not completed. Its five uncovered follow-up
items — native contact + echo, one-sided input negatives, same-session Touch
on/off, peer-scoped fresh pairing and overlay pixels — remain descoped follow-up
coverage and are never claimed complete. `#139` (0.1.1 performance/quality
harness) remains valid and reuses this harness later; it is not part of the B9
gate.

## Assigned baseline and reset authority

- **Host:** assigned Windows 11 host (`DESKTOP-2JHJLHH`), `zh-TW` UI, interactive
  active console session, unlocked, no LogonUI, Miracast/Extend available. Run
  from an unlocked console in that session; other locales/builds are out of
  scope.
- **Phone:** only an assigned serial (`HA1CSQTM` Android 14,
  `FILFVGGQGAF6WSSW` TCL Android 15 or `RFCW91N2T2T` Samsung Galaxy Z Fold 5
  Android 16), English UI (`en`/`en-*`), user 0, unlocked with launcher
  foreground, Wi-Fi Direct idle. Serial is checked with `get-serialno` on every
  leg.
- **Sink:** the assigned phone's currently advertised Mirax receiver name
  (`TrebleDroid vanilla` on `HA1CSQTM`). Never touch an unassigned display,
  device or foreground app.
- **Machine-checked preflight:** `Invoke-MiraxHostReset` runs first, then the
  host preflight writes `preflight.json` (host identity, Windows, interactive,
  active console session, no LogonUI, `zh-TW` locale, no stale
  `SystemSettings`/`ControlCenterWindow`/pattern window, nonzero foreground, and
  the selector/label baseline extracted from the Windows/phone driver scripts).
  `HostPipeline.ps1` writes `phone-preflight.json` (`en`/`en-*` locale). Drift
  or an unmet precondition stops before dispatch; do not bypass it.
- **Reset authority (owner override, 2026-12-19, map #184):** on the assigned
  host/session the harness may stop assigned-session `SystemSettings`
  processes, close visible `ControlCenterWindow`/`WindowsPattern` windows and
  verify no residual state, recording every action and final state in
  `host-reset.jsonl`. It refuses the wrong host/session, interactive/LogonUI
  violations, or an active Miracast topology (`tech=15`) with no restorer.
  Unrelated foreground apps/documents and other devices/displays are untouched.
  Reset runs before preflight and again after cleanup.
- **Toolchain:** PowerShell 7.5+ STA, Git, ADB, Android SDK/JDK, offline Gradle,
  and offline `uv` with CPython 3.14 and `uiautomator2==3.10.2`.
- **Candidate binding:** bind the clean committed reviewed Git tree
  (`git rev-parse 'HEAD^{tree}'`); the index must match and no unstaged changes
  or untracked files may exist under checked source/observer directories.
  Sealing records `HEAD` commit/tree and `--checkout` replay requires the
  checkout `HEAD`/tree to match, so a staged-only `git write-tree` cannot pass
  checkout replay. Use an absolute `artifacts.sha256` with lowercase SHA-256,
  space, `*`, repo-relative path for
  `app/build/outputs/apk/debug/app-debug.apk`,
  `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` and
  `wfd-helper/build/outputs/helper/mirax-helper.jar`. Never edit the manifest
  to explain a mismatch.
- **Evidence store:** pass a **new** RunDir under
  `C:/Users/User/.local/share/opencode/artifacts/mirax/<run-name>/`. Save the
  host invocation's stdout/stderr and exit status beside that RunDir in the
  same artifact parent, not inside the checkout. Old Temp evidence is
  historical/irretrievable.

## Unattended run

```powershell
$serial = '<assigned-serial>'
$sinkName = '<advertised-receiver-name>'
$sourceHost = '<assigned-host>'
$manifest = '<absolute-path>/artifacts.sha256'
$runDir = '<new-durable-run-dir>'
$tree = git rev-parse 'HEAD^{tree}'
pwsh -NoProfile -NonInteractive -STA -File tools/windows-e2e/Invoke-HostE2e.ps1 `
    -Serial $serial -SinkName $sinkName -SourceHost $sourceHost `
    -ExpectedTree $tree -ArtifactManifest $manifest -RunDir $runDir
```

The pipeline performs, in order:

1. Host reset ledger, host preflight and phone locale preflight.
2. Clean uninstall of exactly `me.trinitrix.mirax` and `me.trinitrix.mirax.test`,
   install both candidate APKs and clear restored app data with
   `pm clear me.trinitrix.mirax` (Fold 5 otherwise restores legacy preinstalled
   preferences from backup). The retained driver's
   `Confirm-MiraxCandidate` then checks the exact installed `base.apk` SHA-256
   for both packages via `pm path`/`sha256sum` before each leg.
3. Seed only the new app's `shared_prefs/mirax_session.xml` from
   `tools/windows-e2e/standard.xml` (or `custom.xml` with `-CustomMode`) via
   `run-as`, verify its device hash, and require absent
   `files/datastore/connection_history.preferences_pb` before launch.
4. Launch the receiver, verify PID and foreground `MainActivity`, start the
   adb-shell Helper (`tools/adb-helper/mirax-adb-helper.ps1`, owner `HELPER`),
   and start advertising through `sink_ui.py start`.
5. Run the retained driver with `-DeferSeal`: legs `panel` (phone-panel end),
   `windows` (Windows Cast end) and `readiness` (PLAY after the previous stop
   proves the prior sink retired; end from Windows, then the follow-up
   `ready-after-end.jsonl` probe proves the listening dashboard with
   `sinkReady=true`, or leaves that proof `UNKNOWN`).
6. In `finally`, stop advertising, stop the Helper and archive its logs until
   after stop, stop the receiver, uninstall both packages and run host reset.
   Write `cleanup.json`, `run-actions.json` and `host-error.log` on failure.
7. Seal the complete run tree (`manifest.json` + `verdict.json`) whenever the
   retained driver produced pending metadata; cleanup/sealing failures propagate
   non-zero. Early preflight/install failures stop before any retained manifest.

**Options** (unrequested `-CustomMode`/`-AudioProbe`/`-ObserveGroup`/`-ObserveOverlay`
appear in `matrix.changeTriggered` as `NOT_RUN`; requested `-CustomMode`/
`-AudioProbe` add required results on retained legs, while requested
`-ObserveGroup`/`-ObserveOverlay` add optional `PASS`/`UNKNOWN` proof states):

| Option | Effect and checks |
| --- | --- |
| none | Standard `standard.xml`, `1280x720@30` with standard fallback, proportional picture. |
| `-CustomMode` | Use `custom.xml`; offer `1536x960@30` with `1280x720@30` only as a standard fallback. Waive the custom case only when complete host negotiation shows no extension support; fallback/stream consistency still fail explicitly. |
| `-AudioProbe` | First leg plays a short sound/silence/sound sequence; check PCM accepted by Mirax's Android `AudioTrack`, not speaker volume. May combine with `-CustomMode`. Only the first leg is probed, while requested audio adds required `audioSequence` results on every retained leg, so a live probe run can stay `UNKNOWN`. |
| `-InspectInput` | Standard profile, no audio, not with `-ObserveGroup`/`-ObserveOverlay`; requires a dedicated console with empty initial digitizer routes. Observes Windows input consent and mapped digitizers on the first leg and restores only its own change on the same link. It never sends contacts and cannot prove contact, echo, one-sided negatives or live Touch switching. |
| `-ObserveGroup` | First (`panel`) leg; `-InspectInput` disallowed; may combine with `-CustomMode`/`-AudioProbe`. Checks empty app history and saved-group snapshots (`panel/group.json` digests, not raw identifiers). It does not prove which pairing path ran; an incomplete observation stays `UNKNOWN` (`group-error.log`). |
| `-ObserveOverlay` | Standard profile alone with Windows input consent already `Off`; only the final readiness connection uses a 60-second pattern and opens the panel to Other settings → Show debug info. `overlayPixels` requires a drawn frame-counter change and FPS-line growth with stable label pixels and advancing source tags (it does not grade performance or prove input); missing/altered layout or incomplete observation stays `UNKNOWN` (`overlay-error.log`). |

Option validation: `-InspectInput` requires the standard profile without audio
and is not combined with `-ObserveGroup`/`-ObserveOverlay`; `-ObserveOverlay`
requires the standard profile alone; `-AudioProbe` may accompany
`-CustomMode`. An invalid combination stops before dispatch.

**Discovery:** a leg stops before dispatch when the bounded search ends without
a unique target. A verified absence after the full search (complete sampling, no
gap over one second and listening/home evidence on both sides) records
`discovery-<leg>` with discovery `FAIL` and negotiation `NOT_RUN`; ambiguous
duplicates, incomplete sampling or missing listening evidence record a discovery
`UNKNOWN` with negotiation `NOT_RUN`. Opener failure before the picker was
identified writes no discovery record and fails the leg. In the host pipeline
that failed/ambiguous retained exit is a control failure, so the aggregate is
`FAIL` (never `PASS`). Never retry the leg, dismiss an unverified pane or treat
an unopened picker as evidence of absence.

**No retries:** a leg/case is dispatched once. Bounded waits/polls inside a case
are allowed, but a failed leg/case or whole run is never re-dispatched to get
green; preserve the failure and hand off. An unexpected projection disconnect is
**GLOBAL FAIL** and stops dispatch. A nonfatal assertion failure is preserved;
only independent cases whose own preconditions still hold may continue. Missing
or ambiguous evidence stays `UNKNOWN`/`NOT_RUN`, never `PASS`. Timing is
measured per run; there is no evidenced fixed two-minute Windows budget.

## Evidence and offline replay

The sealed run tree contains `manifest.json`, canonical `verdict.json`,
per-leg `<leg>.v1.json`/`<leg>.verdict.json`/`<leg>.verdict.err`, raw `panel/`,
`windows/` and `readiness/` observations (including `readiness/ready-after-end.jsonl`),
`preflight.json`, `phone-preflight.json`, `host-reset.jsonl`, `receiver.json`,
`run-actions.json`, `cleanup.json`, helper/advertise logs, `artifacts.sha256`,
`candidate.json` and `retained.exit`.

- `manifest.json` (`ruleVersion` 1) seals the whole run tree: candidate
  commit/tree, host/serial/sink/profile/PID, app/test APK and Helper hashes,
  artifact manifest hash, all observer hashes, options, every non-output file
  hash, per-leg records and per-leg verdict/error hashes. The manifest itself
  and output verdicts are excluded from the evidence map. `kind` is
  `windows-host-retained` for the host pipeline and `windows-retained` for a
  direct driver run.
- `verdict.json` (`mirax-windows-evidence-verdict-v1`) contains per-leg case
  results, explicit `required`, `changeTriggered`, `waived`, `notRun` (the five
  #138/#189 follow-ups are always `NOT_RUN` with reason) and `controlFailures`
  matrices, plus one `aggregate`: `FAIL` on any control failure or `FAIL` result
  in a leg; `UNKNOWN` on missing legs, required `UNKNOWN`/`NOT_RUN`, requested
  optional `UNKNOWN` or no passing required result; `PASS` only when all
  required results pass (or a mode waiver is valid) and controls pass.
- **Standalone offline replay** needs no Gradle, device or network:

```powershell
$runDir = '<absolute-run-dir>'
$tree = '<40-hex-tree>'
$checkout = '<clean-checkout>'
python -B tools/windows-e2e/verify_evidence.py $runDir --expected-tree $tree --checkout $checkout
```

It rejects duplicate JSON keys, unsafe/link paths, extra/unaccounted files,
missing or tampered evidence, wrong observer/artifact/candidate bindings,
contradictory sealed verdict files and checkout/tree mismatches. Exit `0`
means integrity is valid (even when the recomputed aggregate is `FAIL` or
`UNKNOWN`); exit `2` means integrity/binding/checkout failure. Success prints
canonical sorted single-line JSON plus newline and must match `verdict.json`
byte-for-byte across repeats. Missing/tampered/wrong-candidate tests fail closed
or recompute `UNKNOWN`, never `PASS`.

Per-leg grading still runs through
`./gradlew.bat -q :app:replayWindowsE2e "-PwindowsE2eRecord=<absolute-record-path>" --offline --stacktrace --console plain`
during sealing to create each sealed `<leg>.verdict.json`; the standalone
verifier above is the offline authority and does not require Gradle.

## Troubleshooting and handoff

| Symptom | Inspect first | Rule / next action |
| --- | --- | --- |
| Preflight failure or selector drift | `preflight.json`, `phone-preflight.json` | Fix the assigned host/session/locale or script baseline; do not bypass or tap unrelated UI. |
| Reset refused or residual state | `host-reset.jsonl` | Wrong host/session, LogonUI, active `tech=15` topology or residual windows/packages must stop closed; hand off rather than killing unrelated state. |
| Helper/advertise/install failure | `host-error.log`, `adb-helper/`, `advertise-start.log`, `cleanup.json`, `run-actions.json` | Preserve raw failure; verify cleanup independently; never retry the same run to green. |
| Leg/discovery/optional observation UNKNOWN | `<leg>/discovery.json`, `<leg>/*-error.log`, `ready-after-end.jsonl`, sealed `verdict.json` | Missing/ambiguous evidence stays UNKNOWN/NOT_RUN; only a new clean run is new evidence. |
| Artifact or tree mismatch | `candidate.json`, `artifacts.sha256`, `--checkout` verification | Rebuild/bind the reviewed candidate; never patch a manifest or reuse evidence for another tree. |

**Operator-only fallback:** `Invoke-Retained.ps1` can drive a manually prepared
and advertising receiver (caller owns clean install, reset and final cleanup),
and `-CheckReceiver` performs the cold receiver lease check without projection
(`-PrepareDashboard` accepts only a trusted, time-bounded script block). These
are handoff/diagnostic paths, not substitutes for `Invoke-HostE2e.ps1`.

For durable evidence, resolve from `artifacts/mirax/INDEX.md` (one line per run,
no hash dumps), the run's `*-resolution.md` and `.scratch/goal-contract.md` beside
the live map #184 tickets. Old Temp paths are historical only.
