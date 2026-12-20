# ADR 0017: Settings page modules, shared style kit, routing-only navigation

Status: Accepted, 2026-12-20

## Context

`SettingsPagesHost` was a 2,531-line, 116-function class that built and
updated all twelve settings destinations, rendered the drawer menu, owned the
shared style/widget kit and called persistence directly.
`MainNavigationController` reached into page fields (`modesRatio`, `modesSize`,
`hasSelectedMode`), held `suppressBroadcastNameCommit` /
`suppressMaxBitrateCommit` flags and hard-coded every settings page branch.
`MainActivity` forwarded ~40 one-line test proxies to its hosts, and sibling
hosts used `SettingsPagesHost` as their style kit.

## Decision

1. `SettingsStyle` implements `SettingsStyleApi`, the shared chrome seam
   (spacing/type, surfaces/ripple, field lines/validation, titles/hints/log,
   buttons/switches/choice chips, adaptive rows, `SettingLink`,
   `SettingLinkKind`, drawer labels, dialog focus handoff, programmatic-update
   guard). It owns no page content/state. Page modules delegate the seam with
   `SettingsStyleApi by style`.
2. `SettingsPage` is the page module contract: `signature`, `build`, `update`,
   `commitInlineEdit`, `returnFocusTag`, `redirectTarget`, `saveState`,
   `restoreState`, `centerContent`. One module per page family owns its
   transient state and editing guards: `BroadcastSettingsPage`,
   `AppSettingsPage` (APP + APPEARANCE), `LanguageSettingsPage`,
   `PictureSettingsPage`, `ModesSettingsPage` (MODES + RATES),
   `CustomSettingsPage`, `ControlSettingsPage`, `AboutSettingsPage`.
   `SettingsDrawer` owns drawer items/signature/binding/cards.
3. `SettingsPagesHost` is a thin router/registry: `Map<Page, SettingsPage>`
   plus `SettingsStyle`, drawer, language bind/unbind and routing methods
   (`buildPage`, `updatePage`, `signature`, `redirectTarget`,
   `returnFocusTag`, `commitInlineEdit`, `saveState`, `restoreState`,
   `renderDrawer`). Sibling hosts and navigation consume
   `activity.settings.style`.
4. `MainNavigationController` keeps stack, pane, motion, scroll, focus and
   drawer-swipe chrome only. It removes the two inline-commit suppress flags
   and `updatingControls`, routes settings pages through the registry, and
   calls `settings.commitInlineEdit(focused)` during editing handoff.
5. `MainActivity` removes the forwarding test proxies and keeps only its
   lifecycle shell and narrow lifecycle/test hooks. Android instrumentation
   tests access the owning host directly.
6. ADR-0011's native Material style and ADR-0004's partial-implementation
   status remain; wire, session and settings persistence behavior do not
   change.

## Consequences

- Each settings page family is locally owned; navigation no longer knows page
  internals or page-local state; inline edit guards live with their fields.
- Sibling hosts share one style seam; `SettingsPagesHost` shrinks to routing
  and registry responsibilities.
- Android instrumentation tests compile against the owning hosts directly;
  JVM/lint/detekt/compile/assemble/CI and cold Synthetic remain the executed
  gate. Full instrumentation execution is a recorded limit of this slice.
