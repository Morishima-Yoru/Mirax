# ADR 0016: Frozen AVC offer as a typed domain value

Status: Accepted, 2026-12-20

## Context

`FrozenAvcOffer` extended `AbstractSet<VideoMode>` only so the frozen M3 offer
could travel in `SessionSnapshot.connectionOfferModes: Set<VideoMode>?`.
`ActiveConnectionState` stored it as a set and recovered it with
`as? FrozenAvcOffer`; `SinkConnectionController` repeated the cast and silently
returned when it failed; `WfdCapabilityTable` prepared the offer again on the
PLAY path. The preferred hint lived in a second snapshot field, and raw
pre-freeze advertisement modes shared the same snapshot property.

## Decision

1. `FrozenAvcOffer` is a public immutable domain value with `modes: Set<VideoMode>`,
   `preferredMode: VideoMode?`, `size`, `isEmpty`, `contains`, structural
   equality and one `prepare(offeredModes, preferred, touchEnabled)` factory
   plus `isOfferable`. It does not extend `AbstractSet` and has no
   "already frozen" shortcut in `prepare`.
2. `SessionSnapshot` carries `connectionOffer: FrozenAvcOffer?` directly. The
   `connectionOfferModes` and `connectionPreferredMode` fields are removed;
   the preferred hint is `connectionOffer?.preferredMode`. The same instance
   is visible from freeze through PLAYING and cleared on connection end.
3. `ActiveConnectionState` owns `connectionOffer: FrozenAvcOffer?`; `freezeOffer`
   prepares it once and enforces phase/single-freeze rules; `onSourceSelectedMode`
   checks membership in the frozen offer and rejects outside modes, while the
   legacy direct-selection path without an offer still accepts any
   Level-5.1-validated mode. Early raw advertisement-mode latching is removed
   from connection state because it only existed for the old snapshot field;
   next advertisement modes remain owned by the settings module.
4. `SinkConnectionController` reads `snap.connectionOffer` without a cast; a
   missing offer is logged and fails the offer request immediately (the
   request callback's finally fails the pending request and releases the
   waiter). `PlaybackOffer` carries the typed frozen offer; `WfdCapabilityTable`
   accepts a frozen offer directly on the PLAY path (internal primary
   constructor) and keeps its public `(modes, preferred, friendlyName,
   touchEnabled, maxBitrateBps)` constructor for standalone/test callers so
   preparation happens exactly once per flow.
5. The M4 priority hierarchy remains owned by `WfdVideoFormatCodec.selectM4`
   (via `WfdCapabilityTable.selectVideoMode`); ADR 0008 is unchanged.

## Consequences

- No `as? FrozenAvcOffer`, no Set adapter, and no duplicate prepare on the
  PLAY path; the snapshot interface states what it carries.
- Wire M3/M4 answers, interactive fallback rules, Microsoft mode guards,
  preferred ordering and frozen-offer membership behavior are preserved.
- Tests assert the typed value directly (`connectionOffer.modes` /
  `.preferredMode`, slice identity/equality); new `FrozenAvcOfferTest` covers
  ordering, fallback, unofferable filtering, no-reprepare table construction
  and typed snapshot exposure. ADR 0004 remains partially implemented and
  links here.
