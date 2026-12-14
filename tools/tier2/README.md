# Windows 11 projection checks

Use **`Invoke-Retained.ps1`** from the root of the isolated candidate. It starts Windows Cast itself. Do not preconnect the display, run `Invoke-Leg.ps1` directly, or use the pointer probe's desktop-wide `Main` as a driver. This is a development test on an assigned, disposable sink and an exclusive Windows console, not a prerequisite for using Mirax.

## Prepare a run

- Use an unlocked, interactive Windows 11 console with Miracast available, no projection, no open Cast pane or test window, and a single identifiable advertising target. The current connected-page selectors require the Traditional Chinese Windows labels and the phone controls require English. Leave Extend selected. Do not change displays during a run. Close your own Windows Settings normally before starting. If a `SystemSettings` process remains in this session, stop; do not terminate it or bypass the guard.
- Use PowerShell 7.5+ in STA, Git, ADB, the project's Android SDK and JDK, and `uv` with CPython 3.14 and `uiautomator2==3.10.2` available offline. Gradle must also be ready offline.
- Bind a reviewed Git **tree**, not a commit ID, to the built APKs and Helper. For a clean committed tree use `git rev-parse 'HEAD^{tree}'`; for an intentionally staged candidate use its reviewed `git write-tree` value. The index must match, with no unstaged source drift or untracked files under the checked source and observer directories. Keep all evidence outside the checkout.
- Use the approved `artifacts.sha256` from that build. Format: lowercase SHA-256, space, `*`, repository-relative path (`sha256sum -b` in Git Bash). Required paths: `app/build/outputs/apk/debug/app-debug.apk`, `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` and `wfd-helper/build/outputs/helper/mirax-helper.jar`. Do not create a new manifest to explain away a mismatch. A matching JAR is not proof it ran.
- Record the assigned serial, firmware, foreground, rotation, privilege owner, Wi-Fi and idle Wi-Fi Direct state. Uninstall the existing test and app packages first. Clean-install both APKs on that serial and compare each installed `base.apk` SHA-256 to its build entry. Resolve each path with `adb -s <serial> shell pm path <package>` and require one base APK. Stop on an unconfirmed uninstall or mismatched hash.
- Before first launch clear auto-restored data for **only those two newly installed packages** on the disposable sink. Use `run-as me.trinitrix.mirax` to provision `shared_prefs/mirax_session.xml` from `tools/tier2/standard.xml` or `custom.xml` and check the device file hash. For the empty-history case verify `files/datastore/connection_history.preferences_pb` is absent before launch and again before Cast. This does **not** erase system pairings or prove which pairing path ran. Never clear all peers.
- For a **cold receiver check** only, stop preparation here. Use the command below with `-CheckReceiver` **instead of** `-AppPid $appPid`, without any profile options. Use a clean `standard.xml` install with `RetainedInputDeviceTest#holdRetainedReceiver` in the verified test APK, an unlocked default launcher and idle Wi-Fi Direct. Android stops the app when instrumentation starts and ends. Never run this against a running receiver. Check `runner.log` for matching READY and ACKED, `markers.log` for ACK and RELEASE, and `retired.log` for PID retirement. No activity, broadcast, Cast, contact or projection verdict is requested. If the driver fails, check the actual phone state independently before removing either package. Clean-install again before a separate run.
- For projection, cold-launch Mirax with the assigned privilege path. Follow the [device guide](../../.agents/e2e-testing.md) for attributed dialogs. Check the exact visible receiver name, app PID, unlocked Mirax foreground and idle group. Start advertising with `uv run --offline --no-project --python 3.14 --with uiautomator2==3.10.2 python tools/tier2/sink_ui.py <serial> <pid> '<name>' start`. Do not approve unrelated prompts or use another sink.

## Run one profile

Set `$serial`, `$appPid`, `$sinkName`, `$sourceHost`, `$tree` and `$manifest` to the verified assignment and candidate. `$run` is a **new** directory, for example `C:/Users/User/AppData/Local/Temp/opencode/mirax/c4c-tier2-<UTC>/real`. Save stdout, stderr, exit status and preparation/cleanup evidence in its parent, never inside the receipt directory.

```powershell
pwsh -NoProfile -NonInteractive -STA -File tools/tier2/Invoke-Retained.ps1 `
    -Serial $serial -AppPid $appPid -SinkName $sinkName -SourceHost $sourceHost `
    -ExpectedTree $tree -ArtifactManifest $manifest -RunDir $run
```

| Option | What the run exercises |
| --- | --- |
| None | Standard `1280x720@30`, proportional picture. The phone is turned to landscape relative to its natural orientation. |
| `-CustomMode` | Use `custom.xml` for every leg. Offer `1536x960@30` with `1280x720@30` as the only standard fallback. A waiver needs complete host negotiation showing no support; it does not waive fallback or stream consistency. |
| `-AudioProbe` | Play a short sound, silence, sound sequence only on the associated Windows endpoint. Check PCM accepted by Android playback, not speaker volume. May accompany `-CustomMode`. |
| `-InspectInput` | Standard only, without audio. Observe consent and mapped digitizers. On a dedicated desktop that started without digitizers, an attributed Off → On can admit a passive preview. Reinspect after focus changes and restore only our own change on the same link. Never interpret this as a delivered contact or echo. |
| `-ObserveGroup` | Without `-InspectInput`. On the first leg, check for an absent history file before Cast and the same saved group before, during and after PLAY. `panel/group.json` contains per-run digests, not raw group identifiers. `savedGroupWithEmptyHistory` does not establish which handshake ran or prove fresh pairing. An incomplete observation stays UNKNOWN; check `panel/group-error.log`. No pairings are removed. |
| `-ObserveOverlay` | Use alone with `standard.xml` and Windows input already off. Only the final `readiness` connection uses a 60-second pattern and a narrower 64-bit tag. After five ordinary geometry samples it opens the phone panel, selects Other settings → Show debug info and closes the panel. The verified Windows stop ends this last leg. No interaction with the Windows input setting. |

For `-ObserveOverlay`, inspect `readiness/panel-open.png`, `overlay-{1,2}.png`, `overlay-ui.jsonl`, `overlay-captures.jsonl` and `overlay.json`. `overlayPixels` looks for a change in the drawn frame counter and growth of the FPS line with stable label pixels and advancing source tags. It does not read the numbers, grade performance, prove native input or use covered corners to judge geometry. There is no scroll or tap fallback. Missing controls, altered layout or incomplete observations leave this check UNKNOWN; retain `overlay-error.log` if present.

The three connections are `panel`, `windows` and `readiness`. Each resolves its own extended output, observes the offer, selection, actual AVC mode and returning pattern, then requests an end. The next PLAY, not merely a closed socket, proves the previous sink was ready. The last connection's own readiness normally remains UNKNOWN. Inspect `input-error.log` and `audio-error.log` when present: a successful process exit does not make every requested observation successful.

If the verified Cast list never offers a unique target, the driver stops. A `discovery-<leg>` record uses the attempt nonce, **not** an RTSP session ID. Inspect `discovery.json`, the redacted inventory counts and `ready.jsonl` / `ready-after.jsonl`. Discovery fails only after a full 22-second search, no exact matches, no sampling gap over one second and the same named English Matter home visibly waiting on both sides. A checked switch alone can mean startup. Duplicate names, incomplete sampling or missing listening evidence stay UNKNOWN. Negotiation is NOT_RUN for a verified pre-dispatch stop. An opener failure before the picker was identified is not evidence of an absent sink. Do not retry the leg or dismiss an unverified pane.

## Verify and retire

For a saved `panel.v1.json` (or the other two records), set `$record` to its absolute path. The following does not connect to the phone or desktop. Compare its JSON output with the corresponding `.verdict.json`. Keep the original evidence tree intact; changing a referenced file, losing the session binding or using a different APK cannot earn credit.

```powershell
./gradlew.bat -q :app:replayTier2 "-Ptier2Record=$record" --offline --stacktrace --console plain --max-workers=1
```

On a drop stop all dispatch, preserve the original diagnostics and mark the run GLOBAL FAIL. On a nonfatal assertion preserve the failure; only independent cases with valid prerequisites can continue. Do not resume a failed leg. Missing evidence is not a pass. Before cleanup record topology, RTSP/UIBC state, the active step, picture and marker evidence, sink state and `adb -s <serial> logcat -d`. If still connected, end only the independently revalidated original projection through its own phone panel. Never toggle an unverified permission, disconnect another display, or count cleanup as an intentional stop test.

Verify no projection, test window, owned picker, projection digitizer mappings or peer flows remain. Preserve local input devices; only the passive preview requires an empty digitizer baseline. With the same idle Mirax PID and receiver name, use the preparation command with `stop` instead of `start` if still advertising. Confirm both installed hashes before uninstalling the test and app packages. Check package/process removal, original rotation, launcher, Wi-Fi, group and privilege service. Record every failure, unknown and unstarted case in `SUMMARY.md` beside the run.

## When to run

See [#138](https://github.com/Morishima-Yoru/Mirax/issues/138) for the full functional scope. The quick cold Tier 1 selector `SyntheticProjectionDeviceTest#loopbackPlayback_touch_panelDisconnect` runs separately before any app launch. It cannot prove Windows behavior. Recheck the real retained path after changes to advertising, routing, negotiation, video, teardown or Cast. Pairing changes also need peer-scoped fresh pairing. Input changes need actual ADB finger and stylus, Windows native events, matching returned markers, each one-sided negative and initially-off live switching. `-InspectInput` alone covers none of those contacts. RTP/demultiplexing changes require both picture and audio; playback-only changes require audio. Before a PR run the agreed secondary combinations, full device regression and release isolation audit on the same candidate. Owner APK exploration follows automation; it is not a replacement for missing cases.
