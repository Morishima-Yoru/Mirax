# Prewarm A1-B1-B2-A2 verdict (2026-11-29)

Single variable: first-dial prewarm. A = `3d35d598…` (no prewarm). B = `5636ff35…` (prewarm).
Workload: `workload_v1.mp4` 1920x1200@60, observer off, 45 s natural end, TCL `9469X`, same Windows host.

## Primary metric: `first_pes_to_first_codec_input_ms` (lower is better)

| Run | APK | ms | Run id |
|-----|-----|----|--------|
| A1 | A | 466.088 | `91b652ab…` |
| B1 | B | 130.570 | `c9cf5fe6…` |
| B2 | B | 165.145 | `eb99fac4…` |
| A2 | A | 459.406 | `b332532a…` |

- A-to-A drift v = 6.682 ms. Resolution r is 0.001 ms (trace is microsecond based), so delta = max(v, r) = 6.682 ms.
- A1-B1 = 335.518 ms > delta. A2-B2 = 294.261 ms > delta. Both pairs pass. A drift is far below the gain.
- Diagnostic A0 `abba5821…` (459.262 ms) is not counted as a qualified A.

## Quality (no regression found)

| Run | src rendered/dropped/corrupted | render fps | p95 interval ms | decode p50 ms | max queue depth |
|-----|-------------------------------|-----------|-----------------|---------------|-----------------|
| A1 | 2690/5/0 | 48.29 | 38.9 | 20.33 | 18 |
| B1 | 2685/9/0 | 47.84 | 42.4 | 19.71 | 1 |
| B2 | 2695/3/0 | 52.00 | 37.6 | 19.59 | 1 |
| A2 | 2660/18/0 | 44.11 | 43.0 | 20.07 | 21 |

- B fps and p95 sit inside the A1-A2 spread. B source drops (9, 3) are within A (5, 18).
- B `over_100_ms` PES-to-codec = 0; A = 22-24 in diagnostic and A2.
- B logs 5-9 `invalid_config` drops on PES 0-8 before codec config is accepted. This is startup only and did not raise visible frame loss.
- Not measured: displayed pixels (`displayed_pixels_verified` false in all runs), cross-end latency, audio sync, touch and S Pen under the B build. Those stay open.

## Deviations
- Install via `adb -t 1 install -r --user 0`, not the pinned peer shell-v2 route.
- B startup milestones are null (no codec-start event before first PES), read as prewarm completed first.
- Source drops are non-zero in every run (3-56). Recorded as source stability limit.

## Verdict
Prewarm B cuts first-PES-to-first-codec-input by about 300 ms on both pairs. Quality did not regress on measured axes. Gate to the 10-minute integration run: passed.
