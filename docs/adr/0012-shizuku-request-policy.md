# ADR 0012: Shizuku request policy, debug adb commands, and the adb-shell Helper debug path

Status: Accepted, 2026-12-19

## Context

Mirax prefers authorized Shizuku, then a root-started helper, then a manual ADB helper. The owner's intended policy (debug never asks Shizuku and uses an adb-shell-started Helper; release asks Shizuku on launch; Shizuku tests stay separate and minimal) was never committed as an ADR or spec. Commit `be79f27` removed the launch request from all builds, `25c0bb2` and `4fd1923` left only explicit broadcast-unavailable dialog or tile requests, and `MainActivity` called `OpenApp` before the first privilege report. Debug and release therefore behaved identically, and release needed the dialog's last action to request Shizuku.

## Decision

1. **Release Shizuku request.** A release build asks Shizuku once per process after app initialization completes: on the first privilege report that follows `OpenApp` (or immediately when privilege was already reported), and only when Shizuku is running, unauthorized, and no WFD owner resolves (no helper, no authorized Shizuku). Explicit fallback entry points remain: the Quick Settings tile, broadcast start, and the broadcast-unavailable dialog's "Open Shizuku authorization" button, all routed through the same session decision and once-per-process guard. The host performs the platform call through `SessionEffect.RequestShizukuPermission`.
2. **Debug never asks.** A debug build never opens the Shizuku permission dialog from any path (launch, tile, broadcast, dialog action); the dialog action is hidden through `canOfferShizukuPermission == false`. An already authorized Shizuku service still resolves as owner. Owner priority is unchanged.
3. **Debug adb reserved-command surface.** The debug build exposes one allowlisted, debug-only adb-triggered verification command surface: `DebugCommandReceiver`, canonical action `me.trinitrix.mirax.debug.COMMAND` with a `command` extra (`mock`, `shizuku-request`, `status`), plus the legacy mock action `me.trinitrix.mirax.mock.PROJECTION`. Mutating commands re-check the debuggable flag and idle session at execution time, malformed or unknown payloads are rejected without touching the live session, and every command writes a deterministic `result ...` line under logcat tag `MiraxDebugCmd`. The receiver is declared only in `src/debug/AndroidManifest.xml`; release never registers it or its actions. Further verification-only triggers must join the same allowlist.
4. **Stable adb-shell Helper debug workflow.** The debug path gets a repeatable in-repo script and docs to start the Helper from the installed APK classpath as shell UID 2000, verify UID 2000 plus `127.0.0.1:24638` plus app owner, capture logs, and stop/restart across APK replacement. The helper probe must not block the main thread for 250 ms and must log clear failure state. Transport, RootHelper behavior and owner priority are unchanged.
5. **Separate minimal Shizuku test.** A separate minimal Shizuku-scoped test proves, after a deterministic adb debug trigger, that the app receives Shizuku assistance and relevant modules indirectly obtain WFD permission through it. It is not mixed into the universal E2E; missing Shizuku records UNKNOWN/NOT RUN, never PASS. Universal E2E uses debug with the Helper.
6. **Issue disposition.** #112's cutover acceptance was completed by #113/#114/#136; it is closed. #115 (non-root Helper gesture lease lifecycle over TCP) stays open and is outside this policy.

## Consequences

- Release behavior changes only for the Shizuku request timing and the uniform once-per-process decision; debug no longer shows Shizuku permission prompts.
- The policy lives in a build-type source-set object (`ShizukuRequestDefaults` in `src/debug` and `src/release`) injected into `MiraxSession`, matching `AutoStopDefaults`; JVM tests exercise both policies explicitly.
- `OpenApp` no longer depends on the Activity call order relative to the first privilege report: the session remembers the open and evaluates on the next report.
- Tracked under wayfinder map #184: A3 (#187, items 1-2), A4 (#197, item 3), A5 (#198, item 4) and A6 (#199, item 5).
