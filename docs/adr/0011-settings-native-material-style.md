# ADR 0011: Keep Mirax's native Material style when reorganizing settings

Status: Accepted, 2026-12-16

For [#141](https://github.com/Morishima-Yoru/Mirax/issues/141), the web prototype describes what belongs on each page, how pages share the available space, and how users navigate. Its CSS and simulated controls reflect browser limitations, not approval to restyle Android.

Use the existing Mirax Android Material theme and the pre-reorganization controls at `4fd1923` as the visual reference for the drawer, settings and connection history. Keep their typography, rounded surfaces, choice states and touch feedback. Preserve the reorganized content, responsive panes, wrapping, focus indicators and accessible touch targets. A change to the visual language requires separate approval; this decision does not change the standby artwork or projection panel.

Preserve the original drawer and history spacing, even if the list needs to scroll. Keep history details on the page without an extra rounded panel. In settings, distinguish links that open a child pane from actions that stay on the page. Use rounded cards for child pages, flat rows aligned with switches for actions, trailing chevrons for choosers and blue help icons without a fill. Standard mode rows pair a resolution with its enabled rate count; keep the full description for screen readers.

Use a Material single-choice dialog for both picture scale and the control panel shortcut. The gesture protection switch represents the saved preference only. This supersedes the inline status presentation in [ADR 0007](0007-prevent-gesture-exit.md) on the settings page, not the runtime protection states or their enforcement. The drawer needs no separate close icon: Back, Escape and the labeled scrim dismiss it.
