# ADR 0018: Projection presentation interlock as one deep module

Status: Accepted, 2026-12-20

## Context

Projection presentation and input interlock policy was split across
`ProjectionControlPanelHost`, `ProjectionInputRouter`,
`ProjectionViewportController` and `PictureActivity`. `render()` and
`updateProtectionWaiting()` each derived waiting state; admission, pointer
blocking, gesture exclusion and system-bar activation were re-derived inline
from synthesized booleans, while pure predicates lived in host files.

## Decision

1. `ProjectionPresentation` is the deep module for projection presentation and
   input interlock decisions. It takes `PresentationFacts` (session-facing
   fields, protection state with null meaning uninitialized coordinator,
   control release and pending transitions) and returns `PresentationDecision`
   (`presentation` READY/WAITING, `waiting`, `waitingChanged`, `panelSurface`
   WAITING_COVER/HIDDEN/HOLD_PENDING/VISIBLE, `transitionPending`). It owns the
   stored waiting interlock and the single `transitionPending` derivation.
2. Derived gates are module queries over sampled facts:
   `pictureInputAllowed`, `desktopInputAllowed`, `pointerBlocked`,
   `gestureExclusionActive`, plus static policy (`picturePresentation`,
   `admitsInteractivePicture`, `entryOperable`, `canceledPointerUp`,
   `cancelsArmedHandleBeforeSplit`, `systemBarsForProtection`,
   `fullscreenHost`). Existing top-level predicate names remain as thin
   compatibility delegates for tests.
3. `PictureActivity` owns one `ProjectionPresentation` and shares it with
   `ProjectionControlPanelHost` and `ProjectionInputRouter`.
   `ProjectionControlPanelHost.applyPresentation` evaluates facts, drops
   protected contacts only when `waitingChanged`, and renders the cover;
   `render()` renders `panelSurface`. `ProjectionViewportController` renders
   gesture exclusion from `gestureExclusionActive` and fullscreen scope from
   `fullscreenHost`; system bars receive `systemBarsForProtection`.
4. ADR-0007 ordering (end contacts, prove release, then open controls/show
   confirmation) and the UIBC generation proof remain unchanged.

## Consequences

- Waiting, panel-surface, admission, pointer, exclusion and system-bar
  decisions have one owner and one derivation; hosts only render/forward
  events and sample facts.
- Behavior, visuals and UIBC channel policy are unchanged. New JVM
  `ProjectionPresentationTest` covers the interlock and gates; existing
  gesture/protocol tests survive via delegates. ADR-0004 links here.
