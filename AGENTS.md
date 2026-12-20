# Mirax agent guide

Mirax turns an Android 14+ phone into a Windows 11 Miracast second screen (Windows stays on inbox Win+K; the phone owns discovery, RTSP, decode and UIBC touch/stylus). It relies on a privileged helper for WFD advertising; see `README.md` and `docs/design.md`.

## Where things are

- `app/src/main/java/me/trinitrix/mirax/` — app code. Main packages: `session/` (session facade, settings, history), `wfd/` (owner/P2P, decoder, RTSP/RTP, UIBC, audio), `wfd/rtsp/`, `ui/home/` (home + settings), `ui/projection/` (picture, viewport, input, controls), `ui/standby/`, `data/`, `host/`, `gesture/`, `shell/`, `tile/`, `widget/`, `wifi/`, `wm/`.
- `wfd-helper/` — standalone privileged WFD beacon/helper module shared by the Shizuku, root and manual-ADB paths.
- `docs/CONTEXT.md` — domain glossary; use its terms and avoid the listed synonyms. `docs/adr/` — decisions; `docs/design.md` — architecture; `docs/agents/` — issue tracker, triage and domain-doc rules.
- This is Views/ViewBinding + plain Android/Kotlin/Java (Java 17, minSdk/targetSdk 34, compileSdk 36). There is no Compose, Timber, ViewModel, `domain/` or `di/` layer; don't add those patterns just to match generic boilerplate.
- Follow the loaded global instructions for language style and Git rules. Do not duplicate them here.

## Build and checks (Git Bash, repo root)

- JVM unit tests: `./gradlew :app:testDebugUnitTest --offline --no-daemon --console=plain --stacktrace` (focused: add `--tests me.trinitrix.mirax.ClassName[.method]`).
- Lint: `./gradlew :app:lintDebug :wfd-helper:lintDebug :app:detekt --offline --no-daemon --console=plain --stacktrace` (type-resolved Kotlin rules: add `:app:detektDebug`; run it before integrating into `dev` and in CI). Debug APK: `./gradlew :app:assembleDebug --offline --no-daemon --console=plain --stacktrace`. Drop `--offline` only when dependencies are not cached.
- Pre-commit: `.githooks/pre-commit` runs `git diff --cached --check` and `:app:detekt`; enable once per clone with `git config core.hooksPath .githooks`. CI (`.github/workflows/ci.yml`) runs unit tests, Android lint and `:app:detektDebug`.
- Run one Gradle invocation at a time; never parallelize Gradle or leave a daemon running. Give Gradle/adb commands explicit timeouts and check exit status and output evidence. Add `--stacktrace` on compile failures.
- A focused test is the default loop; run the broad suite once at the end of a settled pass. Reuse still-valid evidence.

## Device and E2E work

- Before any adb/UiAutomator/device test, read `.agents/e2e-testing.md`. A passing mention of E2E/device testing in conversation does not require loading the whole guide.
- Shared test devices are disposable: always clean-install (`adb uninstall me.trinitrix.mirax` then `adb install -r app/build/outputs/apk/debug/app-debug.apk`); never use in-place upgrades or versionCode checks.
- Privilege paths in order: authorized Shizuku -> root-started helper -> manual ADB helper (`README.md`). A missing or unauthorized Shizuku service is **not** a task blocker: use the supported Helper path when the test does not specifically require Shizuku, or handle the Shizuku authorization dialog via adb per `.agents/e2e-testing.md`.
- The manual ADB helper (`adb shell ... app_process ... Helper`) is a long-lived foreground server. Start it with the shell tool's `background: true`, redirect its output to a log file, keep its handle, and stop it before reinstalling the APK. Never run it as a blocking foreground command.
- Windows allow-input, display topology, Shizuku/Android permission dialogs and app UI prompts are test steps, not blockers. If a prompt/case cannot be attributed or observed, tap nothing, mark only that case NOT RUN, and continue independent cases. Do not idle waiting for the user.
- **HITL (APK playtest before integration)** in Mirax means: after unit tests and automated E2E tests finish, build an APK from the same candidate and give it to the maintainer for an exploratory playtest before integrating into `dev`. Development changes go directly onto `dev` without a PR; `main` receives releases only. HITL does not replace Synthetic E2E/Windows E2E automated checks or sign off automated cases.
- Synthetic E2E, Windows E2E, HITL and acceptance definitions are fixed when the goal/contract starts. Waiving an automated check, replacing a suite/HITL definition, or accepting UNKNOWN/NOT RUN requires explicit user approval recorded in `.scratch/goal-contract.md`; never redefine "goal met" after the fact.

## Autonomy, permissions and no-hang rules

- User autonomy: when the user has given a goal or autonomous mandate, make reasonable reversible decisions yourself and record them in the progress/state file. Do not re-ask for authority the user already granted. Never call the `question` tool (it is denied by configuration); it halts the session. Deliver updates and blockers as plain text.
- A **real blocker** is only: missing credentials/secrets, a paid commitment, an irreversible or public external action lacking approval, or a user-only decision with no safe default after one reasonable attempt. Everything else is not a blocker.
- Not blockers (do not stop or declare "blocked"): Android/Windows/Shizuku/WFD/UIBC permission dialogs, a denied tool call that has an allowed alternative, a failing test or command, a missing file, a slow command, ambiguous implementation details, an idle subagent, or a single transient tool rejection.
- On a tool/permission rejection, read the reason, retry once or use the allowed alternative; if a required action is denied and no allowed path exists, report the exact error as a handoff, not as a bare "permission blocked" and not by halting other work.
- Never hang: use timeouts and `background: true` for long-lived processes (helper, servers, `tailscale serve`, watchers); never poll or sleep in a loop, rely on completion notifications; check a stalled subagent once and continue other work. Keep a handle for anything you start and clean it up.
- Before ending a turn or claiming blocked/completed, show evidence: commands run, exit statuses, test results or artifact paths. A claim without evidence is not done.

## Goal continuity (context is expensive; do not rely on compaction)

- For `/goal` or any multi-turn autonomous run, keep `.scratch/goal-contract.md` in the active worktree (gitignored; target <= 25 lines / ~300 words) with:
  - Objective (short)
  - Acceptance: concrete, checkable bullets; fixed once the goal starts — changing it needs explicit user approval
  - Constraints and authorization
  - State: done / next concrete step / evidence paths
- Update the contract after each meaningful step and before ending a turn. It is the canonical resume state; the OpenCode `goal-contract` plugin injects it into goal turns. Keep it terse; put detailed logs/evidence in files and cite paths instead of pasting them into context.
- Do not mark a goal met unless every acceptance item has fresh evidence. UNKNOWN or NOT RUN is not PASS. Built-in `/goal` auto-continues (hard-coded limit 50 rounds per goal); use `/goal pause` or `/goal clear` at phase ends and do not loop `/goal resume` to evade the limit.

## Issue tracker and docs

- Issues/specs live in GitHub `Morishima-Yoru/Mirax`; use `gh` and the conventions in `docs/agents/issue-tracker.md`.
- Triage labels: `docs/agents/triage-labels.md` (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`).
- Read `docs/CONTEXT.md` and relevant `docs/adr/` before exploring or changing an area; don't flag absent docs; surface ADR conflicts explicitly rather than silently overriding them (see `docs/agents/domain.md`).
- Hardening rule for docs: do not copy volatile constants, line numbers or candidate versions into durable prose when a link/command can carry the truth; mark stale proposals as partial/superseded instead of rewriting history.

## Canonical checkout and durable evidence

- The active session worktree is the single canonical source tree. Never treat a clone or candidate copy under `%TEMP%` as source, and never run scripts from such copies. If an isolated candidate is required, use a persistent `git worktree` and record its path plus commit/tree hash.
- Write per-run artifacts (logs, screenshots, receipts) to the durable store `C:/Users/User/.local/share/opencode/artifacts/mirax/<run-name>/` (or another persistent store explicitly assigned by the task). Do not use `AppData/Local/Temp` as durable evidence. Working notes and `.scratch/goal-contract.md` stay in the worktree's gitignored `.scratch/`.
- Bind every receipt to the candidate commit/tree and artifact SHA-256, and cite repo-relative paths (not temp absolute paths) in handoffs.

## Project conventions

- Match surrounding code and keep comments, docstrings and annotations in English; reply to the user in Traditional Chinese unless they write in English.
- Logging uses `android.util.Log`; no Timber dependency. Prefer Kotlin with coroutines/Flow where already used, read-only collections and sealed state models.
- Avoid `!!`, raw `Any` and silent exception swallowing. Treat expected domain errors as data (`Result`) and preserve causes when throwing.
- Settings are persisted through `SharedPreferences`/DataStore; avoid adding new direct preference writes outside the existing settings/session path.
