# Technical Debt Documentation

Current truth as of 2026-12-18 (release 0.0.13). Values and APIs below live in code; verify the referenced source and tests instead of copying volatile constants or line numbers into this document.

## DisplayPreferences / SessionSettings

### 1. Auto-stop default policy is split by build type and source
- `SessionTypes.kt` and `DisplayPreferences.kt` declare the release default (five minutes); the debug source set overrides `AutoStopDefaults.DEFAULT_MINUTES` to disabled (`0`) so lab sessions do not expire.
- The policy is expressed in more than one place. If the default changes, update the policy owner and tests instead of patching individual screens.

### 2. `cameraCutoutAffectsLayout` default behavior
- Defaults to `false`, so dashboard content can sit under a punch-hole/notch unless the user opts in.
- Consider a `DisplayCutout`-aware or per-device default, and KDoc/tests for the chosen policy.

### 3. No settings schema version or migration
- `SessionPreferences.load` reads every key with hand-written fallbacks; there is no schema version or migration step.
- Adding or renaming a persistent setting requires a compatible fallback and a test. Session-only state such as `showDebugOverlay` must stay out of `SharedPreferences`.
- Consider a migration/version hook if preference keys or encodings change.

### 4. Persistence granularity and multiple write paths
- `SessionPreferences` exposes field-level saves plus bulk `saveResolutionSettings`, and callers (`SessionHost`, settings UI, gateways) write through different paths.
- This risks partial writes and two sources of truth. The settings single-owner refactor is the relevant architecture candidate.

### 5. `DisplayPreferences` is a shallow field bag with duplicate state
- `DisplayPreferences` holds mutable per-field getters/setters; `SessionSettings` and `SessionSnapshot` repeat the same fields; `MiraxSession.exportSettings()` copies values back.
- Consider making one settings module own schema/defaults/persistence/commit and making snapshot/export projections of it. A persistence layer now exists (`SessionPreferences`); the old claim that preferences were memory-only is obsolete.

## Other Tech Debt Items

### 6. `MiraxSession` facade still owns too much
- Helpers such as `AdvertisingState`, `CapsAndProvisioning` and `ConnectionDiagnosticsRepository` exist, but `MiraxSession` remains a large facade for action routing, snapshot composition, settings export and effect emission.
- See the status correction in [ADR 0004](adr/0004-session-decomposition.md); any further split needs its own decision/ADR.

### 7. Connected-device verification is not in CI
- JVM tests and Android instrumentation do not cover a live Windows Miracast source, Windows input or audio delivery. The Windows E2E harness in `tools/windows-e2e/` needs a host and assigned devices and produces triggered evidence, not a per-commit CI signal.
- Treat JVM/build results as neither platform sign-off nor acceptance evidence; use `.agents/e2e-testing.md` and the candidate's acceptance contract.

## Summary by Priority

| Priority | Item | Effort | Risk |
|----------|------|--------|------|
| 🔴 HIGH | Live Windows Miracast coverage outside CI | High | Hardware/regression blind spot |
| 🟡 MEDIUM | Auto-stop default split across sources/build types | Low | UX drift |
| 🟡 MEDIUM | `cameraCutoutAffectsLayout` default on cutout devices | Medium | Layout issues |
| 🟢 LOW | Settings schema migration | Medium | Future compatibility |
| 🟢 LOW | Persistence granularity / multiple write paths | Medium | Partial or duplicate writes |
| 🟢 LOW | `DisplayPreferences`/`SessionSettings` duplicate state | High | Architecture/maintainability |
| 🟢 LOW | `MiraxSession` further decomposition | High | Maintainability |

## Related Files

- `app/src/main/java/me/trinitrix/mirax/session/DisplayPreferences.kt`
- `app/src/main/java/me/trinitrix/mirax/session/SessionTypes.kt`
- `app/src/main/java/me/trinitrix/mirax/SessionPreferences.kt`
- `app/src/main/java/me/trinitrix/mirax/session/MiraxSession.kt`
- `app/src/main/java/me/trinitrix/mirax/SessionHost.kt`
