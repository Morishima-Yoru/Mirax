# Round 2 Close: Total Report 200/254 (2026-11-30)

Record only. Zero live, zero tick in this close item. No host change, no build,
no install, no tuning, no ticket-file edit, no AC re-check. Numbers copied
verbatim from cited receipts; no hand-derived main metric. `UNKNOWN` is not
`PASS`; `N/A` is not `PASS`.

## Queue 0-7 Verdict Table

| Item | Commit | Verdict | Key metrics (verbatim) | Receipt runID | Verdict lines |
|---|---|---|---|---|---|
| 0 latency baseline | `02d2f18` | PASS with scope limits | `win_present_to_surface_rendered` p50 `116.737` p95 `129.335`; `rx_stage0_to_6` p50 `68.100` p95 `80.536`; `present_dwell` p50 `6.825` p95 `17.424`; `pes_assembly_to_codec_input` `4.449/10.821/22.454`, `over_100_ms=0`, `unmatched_inputs=0`; `uibc_rtt` N/A (`win_uibc_input_not_received`); photon N/A | `mirax_smoke_352a55c69bf02e122d91c5432b36447e` (APK B `5636ff35…84dc`) | `ply-latency-baseline-20261130.md:20-27,35` |
| 1 PLY-015 helper deadline | `84412ea` | AC7 `[x]`, AC10 `[x]`; AC8 `[ ]` CODE_GAP; AC11 `[ ]` DEVICE_ONLY | 58 suites / 734 tests / 0 fail; `ControlDispatchFairnessTest` 16/16; live B: M1/M2/M3/M4/SETUP/PLAY/IDR/M15/End all pass, `first_pes_to_first_codec_input=128.681 ms`, RTP `37,980` pkts 0 loss 0 reorder | `mirax_smoke_a4c6027ff51f33333096910e7f3677db` (APK `5636ff35…84dc`) | `15-control-dispatch-fairness.md:348-356` |
| 2 PLY-002 live 60Hz | `139bd6d` | AC11 `[ ]` PARTIAL/BLOCKED | `preferred=1440x2200@60 modes=4`, M4-selected `1440x900@60` explicit mismatch, `c2.mtk.avc.decoder`, SPS `100/51`; `first_pes_to_first_codec_input=173.155 ms`; RTP `36,569` pkts 0/0 | `mirax_smoke_9e1b2c2e0fb2b313fe7ec2bc597d1171` (APK `7c2b925a…707`) | `02-60hz-contract.md:158-165` |
| 3 PLY-004 blockage review | `091c579` | `not-applicable`, 0 code changes | 41,215 frames / 612,674 RTP; 0 `input_starved`, 0 RTP missing, `max_queue_depth=1`, `over_100_ms=0` | `35f1952f…` + `a4c6027f…` + `9e1b2c2e…` + `352a55c6…` | `04-receive-decode-isolation.md:271-282` |
| 4 PLY-005 ABBA | `4e4a1f7` | `performance-not-accepted`, rolled back `@091c579` | A1 discarded env-unstable; A3 qualified (burst3, RTP 37794/0); burst v=3 delta=3 both-pair fail; guardrails B worse than both As (render p95 +3.3-5.8 ms); ordering deviation (both As after both Bs) | A3 `mirax_smoke_1af6d56f95f6c1ae21b88ee197d0bbc4`, A2 `3e3b0794…`, B1 `f2f7a516`, B2 `bda10e43`, A1 `23e287d6` discarded | `05-pts-presentation-queue.md:320-346` |
| 5 quality baseline | `908eea1` | Recorded, no tuning | A2+A3 on `7c2b925a`: `1440x900@60` selected explicit mismatch, SPS `100/51`, `c2.mtk.avc.decoder` hw, offer cap `20000000`, runtime bitrate A3 1714-8074 / A2 2289-8497 kbps; `35f1` PASS binds old `5636ff35` only | A3 `1af6d56f…`, A2 `3e3b0794…`, `35f1952f…` (old-APK long-stable only) | `ply-quality-baseline-20261130.md:123-131` |
| 6 DEVICE_ONLY sweep | `b344196` | 0 ticks, 13/13 stay `[ ]` blocked | 13 rows re-read, all `[ ]`; L1/L2 skipped, L3 blocked; reuse receipts classification-only | Reuse: `9e1b2c2e…`, `a4c6027f…`, A2/A3, offline suites | `ply-device-only-sweep-20261130.md:29-31` |
| 7 residual sweep | `a004aa3` | 0 ticks, 41/41 stay `[ ]`, CODE 30 + LIVE 7 + DECISION 4 | 41 rows re-read, all `[ ]`; no overlap with ITEM6 | Reuse: A3/A2 `report.json:45-52`, RTP `missing=0` rows, offline suites | `ply-residual-sweep-20261130.md:83-85` |

Round-2 AC delta: +2 = PLY-015 AC7 + AC10 (ITEM1). All other 252 AC statuses
unchanged this round. Pre-round baseline: 198 checked; post-round: 200 checked.

## 254 Reconciliation (200 checked + 54 open)

Audit: `grep "- \[ \]"` over `docs/spec/playback-improvement-20261030` = **54**;
`grep "- \[x\]"` = **200**; 254-54=200. Delta vs pre-ITEM1 map (56) = 2 = AC7+AC10.

54 open = DEVICE_ONLY 13 + CODE 30 + LIVE 7 + DECISION 4.

### Per-ticket `[ ]` distribution (24 tickets)

| Ticket | `[ ]` | Open ACs | Bucket split |
|---|---:|---|---|
| 01 | 0 | — | — |
| 02 | 1 | AC11 | DEVICE_ONLY 1 |
| 03 | 0 | — | — |
| 04 | 7 | AC1,AC4,AC5,AC6,AC8,AC9,AC10 | DECISION 1 (AC1); CODE 4 (AC4,AC5,AC6,AC9); LIVE 2 (AC8,AC10) |
| 05 | 5 | AC1,AC3,AC4,AC5,AC6 | DECISION 1 (AC1); CODE 4 (AC3-AC6) |
| 06 | 1 | AC5 | DEVICE_ONLY 1 |
| 07 | 0 | — | — |
| 08 | 4 | AC2,AC3,AC4,AC6 | DECISION 1 (AC2 N/A-candidate); CODE 3 (AC3,AC4,AC6) |
| 09 | 2 | AC2,AC4 | CODE 2 |
| 10 | 0 | — | — |
| 11 | 0 | — | — |
| 12 | 0 | — | — |
| 13 | 1 | AC11 | DEVICE_ONLY 1 |
| 14 | 1 | AC11 | DEVICE_ONLY 1 |
| 15 | 2 | AC8,AC11 | CODE 1 (AC8); DEVICE_ONLY 1 (AC11) |
| 16 | 1 | AC12 | DEVICE_ONLY 1 |
| 17 | 0 | — | — |
| 18 | 1 | AC12 | DEVICE_ONLY 1 |
| 19 | 11 | AC1-AC7,AC9-AC12 | CODE 8 (AC1-AC7,AC12); LIVE 3 (AC9,AC10,AC11) |
| 20 | 10 | AC1,AC3-AC8,AC10-AC12 | CODE 8 (AC1,AC3-AC8,AC12); LIVE 2 (AC10,AC11) |
| 21 | 0 | — | — |
| 22 | 6 | AC4-AC9 | DEVICE_ONLY 6 |
| 23 | 0 | — | — |
| 24 | 1 | AC2 | DECISION 1 (blocked, awaits ruling) |
| Total | 54 | | DEVICE_ONLY 13 + CODE 30 + LIVE 7 + DECISION 4 |

Bucket check: DEVICE_ONLY 1+1+1+1+1+1+1+6=13; CODE 4+4+1+3+2+8+8=30;
LIVE 2+3+2=7; DECISION 1+1+1+1=4. 13+30+7+4=54.

## Commits Chain (8, branch `ply/checkpoint-20261129`)

| # | SHA | Subject |
|---|---|---|
| 1 | `02d2f18c915084bf7a9532f81ebae80070fa2bc9` | feat(bench): add software-timestamp latency probe and B baseline |
| 2 | `84412ea5704e773d7a79d316c3af1879d2b0bb66` | fix(wfd): restore PLY-015 helper deadline JVM tests and verify AC7/AC10 |
| 3 | `139bd6dc3a9f8a7e9e9798788b98213c3a283185` | docs(playback): record PLY-002 live 60Hz negotiation on 7c2b925a |
| 4 | `091c579d5aa6bf75c88a2d2ed60866e35dfbc671` | docs(playback): confirm PLY-004 not-applicable across 41,215 real frames |
| 5 | `4e4a1f701ea7d037aecddde6687e92e31f2df65c` | docs(playback): rule PLY-005 performance-not-accepted with A3 + rollback |
| 6 | `908eea1f0ffc54b5b0b5ec1c2b010a8786e95164` | docs(playback): record ITEM5 quality baseline on 7c2b925a |
| 7 | `b344196ae4e2453dfa5fb9cd8db0d890d7c4ed3b` | docs(playback): record ITEM6 device-only sweep 0 ticks 13 blocked |
| 8 | `a004aa31c6850cdb11fc00ad25583d71f6ec35bd` | docs(playback): record ITEM7 residual sweep 0 ticks 41 classified |

Tree state at close: product code = `@091c579` (ITEM4 rollback complete; B queue
code removed from tree, candidate evidence retained in ticket `05:322` only).

## Receipt List

Run dirs under `C:/Users/User/AppData/Local/Temp/opencode/mirax/`:

| runID | Label / role | APK | Status |
|---|---|---|---|
| `mirax_smoke_352a55c69bf02e122d91c5432b36447e` | ITEM0 latency B baseline, 15/15 pulses | `5636ff35…84dc` | complete |
| `mirax_smoke_a4c6027ff51f33333096910e7f3677db` | ITEM1 PLY-015 live 45 s | `5636ff35…84dc` | complete, rc=0 |
| `mirax_smoke_9e1b2c2e0fb2b313fe7ec2bc597d1171` | ITEM2 PLY-002 live 45 s | `7c2b925a…707` | complete, rc=0 |
| `mirax_smoke_35f1952fea5bde56c14bab8b92515769` | Round-1 10-min B PASS (old-APK long-stable only) | `5636ff35…84dc` | complete, 14/14 loops |
| `mirax_smoke_23e287d6…` | ITEM4 A1, discarded | `7c2b925a…707` | env-unstable, excluded |
| `mirax_smoke_3e3b07946d3b9acd45ec99b4e66209c4` | ITEM4 A2 / ITEM5 quality window | `7c2b925a…707` | complete |
| `mirax_smoke_f2f7a516…` | ITEM4 B1 (removed code) | `2c3408fc…` rolled back | complete, not reusable to tree |
| `mirax_smoke_bda10e43…` | ITEM4 B2 (removed code) | `2c3408fc…` rolled back | complete, not reusable to tree |
| `mirax_smoke_1af6d56f95f6c1ae21b88ee197d0bbc4` | ITEM4 A3 qualified / ITEM5 quality window | `7c2b925a…707` | complete, rc=0 |

APK identities:
- A / current: `7c2b925a229ba81debbceef02ab682ac37270db08caa4008078c5f19c727c707`
- B / prewarm: `5636ff35fde26d172ab922e2ff1205bb43a28bf252ad647cdf076487071f84dc`
- ITEM4 B (rolled back, `%TEMP%` backup only): `2c3408fca5c8469098eafefa8a664fd66e4552d7fdde0dbdb537d6abf785a494`

Frozen material: `workload_v1.mp4` SHA `aef846da…` (as cited in `02:161`,
`15:351`; no new hash computed this item).

## Deviations and Limits (binding on all Round-2 verdicts)

- Host `1440x900@60`, not `1920x1200@60`: host offers `1920x1200` only `@23-30 Hz`;
  topology read-only locked `1440x900@60`; agent must not change host resolution.
- `1920x1200@60` absent in every window: contract mode (`acceptance.md:39`) never
  observed; M4-selected `1440x900@60` with explicit mismatch (`logcat.txt:22`).
- 30 Hz forbidden as baseline (`acceptance.md:41`); old 30 Hz windows unusable.
- `displayed_pixels_verified=false` in all windows: panel presentation unprovable;
  photon `N/A`; callback timebase verified but callback is not panel proof.
- UIBC RTT `N/A`: TCL sent 31 `MiraxUibc` writes, Windows form received 0
  (`ply-latency-baseline-20261130.md:26`).
- No S Pen: zero-manual environment, no stylus input.
- Frozen-material video layer (text, fine lines, color text, fast motion, freeze
  per `acceptance.md:54`): `UNKNOWN` in all Round-2 windows.
- Touch / audio quality: `UNKNOWN` (no audio leg, no input leg in passive runs).
- ITEM4 ordering deviation: valid As (A2 15:00Z, A3 15:41Z) both ran after Bs
  (B1 14:44Z, B2 14:54Z); any pairing post-hoc, not strict A1-B1-B2-A2.
- A1 `23e287d6` env-unstable: burst79, RTP 10441+56 missing, 45x gap 452-578 ms;
  discarded, not cherry-picked around.
- Reuse boundary: old-APK evidence (`5636ff35`, code7-era) does not transfer to
  `7c2b925a`; removed-code B data (`2c3408fc…`) does not bind the rolled-back
  tree; tail-only logcat (`35f1` M1/M2/M4/selected/decoder/SPS) stays `UNKNOWN`.

## Shutdown Statement

ROUND2 CLOSED 20261130. Queue 0-7 all recorded. 200/254 checked, 54 open with
full bucket classification and per-ticket distribution above. No live runs
pending, no product changes pending, no AC ticks pending from this round.
next=idle.
