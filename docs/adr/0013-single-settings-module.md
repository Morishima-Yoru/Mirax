# ADR 0013: Single settings module owns schema, persistence and commit

Status: Accepted, 2026-12-19

## Context

Preferences were re-encoded across `DisplayPreferences`, `SessionSettings`,
`SessionSnapshot`, `SessionAction`, `MiraxSession`, `SessionPreferences`,
`SessionHost` and UI call sites. `SessionPreferences` exposed ten feature-specific
`save*` methods over the `mirax_session` SharedPreferences and a process-global
write cache, while `SessionHost` and `SettingsPagesHost` called several of them
directly and bypassed the single commit path. `DisplayPreferences` was a shallow
12-field bag with per-field getters/setters, although ADR 0004 had named it a deep
module. `showDebugOverlay` was documented as persisted but was neither loaded nor
saved.

## Decision

1. One deep settings module (`SessionSettingsModule`) owns the `mirax_session`
   preference schema, defaults, validation/clamping, change calculation and
   commit, exposing a narrow `SettingsIntent` surface plus an immutable
   `SessionSettings` projection. `MiraxSession` adapts existing `SessionAction`
   values to the module and keeps `SessionAction`/`SessionSnapshot` compatibility;
   `SessionHost.commit` performs one commit after effects and reconciliation.
2. UI and session callers send settings intents and render projections only.
   `SettingsPagesHost` no longer touches preferences or persists directly; its
   switches and editors route through `SessionHost.applySettings`.
3. `SessionPreferences` is the SharedPreferences adapter behind the raw
   `SettingsPersistence` seam. Existing keys and encodings stay unchanged. A
   commit writes only keys whose encoded value changed since the last commit and
   removes the global resolution cache. Ordinary preferences use async `apply()`;
   the language channel keeps synchronous confirmed `commit()` with restore and
   uncertain-failure handling through `SessionStandbyLanguageGateway`.
4. The module owns all persisted `mirax_session` settings, including resolution
   and caps fields; `CapsAndProvisioning` becomes stateless catalog, validation
   and provisioning helpers. `showDebugOverlay` is explicitly process/runtime-only
   and never persisted. Existing defaults, clamps, special keys
   (`show_debug_messages_chosen`, `provisioning_consumed`) and the startup
   advertising reset are preserved. The standby `standby_preferences` DataStore
   (theme/media) stays outside this seam.
5. `DisplayPreferences` and the feature-specific `SessionPreferences.save*`
   methods are deleted. Tests use the module/adapter seam (or an in-memory
   `SettingsPersistence`) instead of reflection existence checks and scattered
   direct saves; the Android raw-XML baseline hash remains an observation only.

## Consequences

- `SessionSettings` and `exportSettings()` remain projections for evidence and
  tests; adding a persisted preference requires a schema entry, intent, validation
  in the module and focused seam tests.
- ADR 0004 stays partial/historical. Its item naming `DisplayPreferences` as a
  deep module, and the duplicate save paths around it, are superseded here.
- No storage migration or DataStore conversion occurs; legacy keys and values
  keep working.
