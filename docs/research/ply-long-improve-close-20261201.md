# Long-Improve Close: Total Report 201/254 (2026-12-01)

Record only. Zero live, zero tick in this close item. No host change, no build,
no install, no tuning, no ticket-file edit, no AC re-check. Numbers copied
verbatim from cited receipts; no hand-derived main metric. `UNKNOWN` is not
`PASS`; `N/A` is not `PASS`.

## Queue 01-10 Verdict Table (#64-73)

| Ticket | Issue | Commit(s) | Verdict | Key evidence (verbatim) | Receipt |
|---|---|---|---|---|---|
| 01 infra-freeze | #64 | `cec8b1e` | DONE record only | Branch `ply/checkpoint-20261129` @`4692b63`; APK A `7c2b925a…707` match; powercfg AC 0/0/0; `CURRENT 1440x900@60` read-only | `docs/research/ply-infra-freeze-20261130.md:1-63` |
| 02 decision-4-close | #65 | `ea09ed2` | DONE 0 ticks, 4/4 stay `[ ]` | 004 AC1 + 005 AC1 not-triggered; 008 AC2 N/A-candidate; 024 AC2 blocked; 4x `report.json:94-99` all `0` (37794,39594,526901,37980) | `docs/research/ply-decision-4-close-20261130.md:1-35` |
| 03 contract-host | #66 | none | OPEN BLOCKED remote | CIM Intel HD 620 2560x1080@59 + Parsec OK empty; WinForms DISPLAY1 1440x900 Primary; WMI 11 modes, 1920x1200 absent; `vdd: command not found` exit127; powercfg AC 0/0/0; netsh Yes/Yes | #66 comment @b27f4dc re-check; 0 topology change |
| 04 panel-truth | #67 | none | OPEN blocked by #66 | `displayed_pixels_verified=false` all windows; photon N/A; 0 ticks | no independent work; live pending #66 |
| 05 shizuku-exit | #68 | `202737e` + `d035d01` | DONE +1 AC8 | 015 AC8 `[x]` @d035d01, AC11 `[ ]` still; `WfdOwnerBridge.kt +145/-11`, `ShizukuGroupStateExitTest.kt +147` | `15-control-dispatch-fairness.md:69` now `[x]` |
| 06 format-layout | #69 | `210aa27` `f35fe06` `d34d460` `f3f9d9f` `1bbeb85` `c31208f` `49a9187` `b27f4dc` (8) | OPEN 0 ticks, AC2[] AC4[] | full 750/0/0 `index.html:23,29,35,51`; gap3/4/5 DONE; RTSP-stale + fallback + PLAY-default + androidTest0 + Win0 remain | #69 comments gap5 + reaudit @b27f4dc |
| 07 rtp-recovery | #70 | none | BLOCKED zero-diff | 08:56,57,58,60 all `[ ]`; 10 windows 0 repairs 08:67-97; 4x zeros; `RtpReorderWindow` glob 0; AC2 awaits ruling | #70 comment zero-diff |
| 08 cost-probes | #71 | `8eb22c1` | DONE blocked rulings | cursor 900/1000 pure-position submits; snapshot empty10840.5B/full14838.7B CPython-not-ART; flake8 exit0; 019 AC1 + 020 AC1 stay `[ ]` blocked | `docs/research/ply-cost-probes-20261130.md:1-151` |
| 09 device-instrument | #72 | none (reuse `1bbeb85` + `b27f4dc`) | OPEN 0 ticks, live pending #66 | overlay `PictureActivity.kt:1318` admit + `:1648-1653` null-clear; audio zero-diff ownsRtp-only; recheck @b27f4dc | #72 comment re-check @b27f4dc |
| 10 live-interop-close | #73 | none | OPEN blocked by #66 | strict close pending live; 0 ticks; no FIN/5-files this round | live pending #66 |

Long-improve AC delta: +1 = PLY-015 AC8 (ticket 05). All other 253 AC statuses
unchanged this round. Pre-round: 200 checked; post-round: 201 checked.

## 254 Reconciliation (201 checked + 53 open)

Audit: `grep "- \[ \]"` over `docs/spec/playback-improvement-20261030` = **53**;
`grep "- \[x\]"` = **201**; 254-53=201. Delta vs ROUND2 map (54) = 1 = AC8.

53 open = DEVICE_ONLY 13 + CODE 29 + LIVE 7 + DECISION 4.

### Per-ticket `[ ]` distribution (24 tickets)

| Ticket | `[ ]` | Open ACs | Bucket split | Func/Perf/Qual primary |
|---|---:|---|---|---|
| 01 | 0 | — | — | — |
| 02 | 1 | AC11 | DEVICE 1 | F1 |
| 03 | 0 | — | — | — |
| 04 | 7 | AC1,AC4,AC5,AC6,AC8,AC9,AC10 | DECISION 1 (AC1); CODE 4 (AC4-AC6,AC9); LIVE 2 (AC8,AC10) | F4 (AC1,AC4-AC6) / P2 (AC8,AC10) / Q1 (AC9) |
| 05 | 5 | AC1,AC3,AC4,AC5,AC6 | DECISION 1 (AC1); CODE 4 (AC3-AC6) | F5 |
| 06 | 1 | AC5 | DEVICE 1 | Q1 |
| 07 | 0 | — | — | — |
| 08 | 4 | AC2,AC3,AC4,AC6 | DECISION 1 (AC2); CODE 3 (AC3,AC4,AC6) | F4 |
| 09 | 2 | AC2,AC4 | CODE 2 | F2 |
| 10 | 0 | — | — | — |
| 11 | 0 | — | — | — |
| 12 | 0 | — | — | — |
| 13 | 1 | AC11 | DEVICE 1 | F1 |
| 14 | 1 | AC11 | DEVICE 1 | F1 |
| 15 | 1 | AC11 | DEVICE 1 (AC8 closed) | F1 |
| 16 | 1 | AC12 | DEVICE 1 | Q1 |
| 17 | 0 | — | — | — |
| 18 | 1 | AC12 | DEVICE 1 | Q1 |
| 19 | 11 | AC1-AC7,AC9-AC12 | CODE 8 (AC1-AC7,AC12); LIVE 3 (AC9-AC11) | F8 / P3 |
| 20 | 10 | AC1,AC3-AC8,AC10-AC12 | CODE 8; LIVE 2 (AC10,AC11) | F8 / P2 |
| 21 | 0 | — | — | — |
| 22 | 6 | AC4-AC9 | DEVICE 6 | Q6 |
| 23 | 0 | — | — | — |
| 24 | 1 | AC2 | DECISION 1 | F1 |
| Total | 53 | | DEVICE 13 + CODE 29 + LIVE 7 + DECISION 4 | F36 + P7 + Q10 |

Bucket check: DEVICE 1+1+1+1+1+1+1+6=13; CODE 4+4+3+2+8+8=29;
LIVE 2+3+2=7; DECISION 1+1+1+1=4. 13+29+7+4=53.

Function/Perf/Quality check (primary only): F 1+4+5+4+2+1+1+1+8+8+1=36;
P 2+3+2=7 (= LIVE 7); Q 1+1+1+1+6=10.
36+7+10=53. Secondary aspects noted: 19 AC10 / 20 AC11 carry
quality guardrails but count Perf-primary (LIVE); 04 AC9 is CODE but
Quality-primary; 06 AC5 / 16 AC12 / 18 AC12 / 22 AC4-AC9 are DEVICE
but Quality-primary. No double-count in totals.

## Commits Chain (13, branch `ply/checkpoint-20261129`, pre-close HEAD `b27f4dc`)

| # | SHA | Subject |
|---|---|---|
| 1 | `cec8b1eba32b39cdfe775b9522755a468093e0b5` | docs(playback): freeze long-improve infra pins |
| 2 | `ea09ed23ecbbea47c0da3925f8132058848a6273` | docs(playback): record decision-4 close rulings |
| 3 | `8eb22c1da3b1f50bb08d3b22cd1a3380a3c7daad` | docs(playback): record cost probes blocked rulings |
| 4 | `202737efaddca8e0f0cad88a0858990ed707565f` | fix(wfd): bound SHIZUKU sync owner query with deadline and slot release |
| 5 | `210aa27b7b4a838e69add6df21771363669e4beb` | fix(session): single-generation format propagation with Level51 reject |
| 6 | `d035d01050826302f4d16b8273b964809eeb094a` | docs(playback): close PLY-015 AC8 with bounded SHIZUKU evidence |
| 7 | `f35fe068fc4b7759d4c0dd99216d462b2ff6fabd` | fix(picture): gate format and input by layout generation |
| 8 | `d34d460136ca805041125b0c707624ed4f92b6b6` | fix(session): filter over-limit modes from advertisement |
| 9 | `f3f9d9f873b96ed4d728d2759d360aba0a4adbcb` | fix(picture): forward decoder format into session generation |
| 10 | `1bbeb85042a06d3c0d029a01dbd13ed90c7b423c` | fix(picture): gate cursor and crop by applied frame |
| 11 | `c31208f468c0cd46dac34ee68ef1e2163af545c1` | fix(picture): recheck decoder current size on UI thread |
| 12 | `49a91877b83ebad0febac8763facadcfc3fb5eee` | fix(session): admit only advertised modes with touch remap |
| 13 | `b27f4dcb8b1b338c437b3983e3dd56b78b418c3d` | fix(picture): gate UIBC and layout on session admit |

Tree state at close: product code = `@b27f4dc` (015 SHIZUKU bound +
06/09 format/layout gates). Zero live runs this round: 0 FIN, 0 5-file sets.

## Receipt List (reuse + fresh, no hand-calc)

Offline suites @b27f4dc (valid bindings, tree clean, no rerun for close):
`app/build/reports/tests/testDebugUnitTest/index.html:23` 750,
`:29` 0, `:35` 0, `:51` 100%.

Fresh preflight @b27f4dc (read-only, 0 topology change):
`adb -s FILFVGGQGAF6WSSW`: 9469X SDK35, base.apk
`7c2b925a229ba81debbceef02ab682ac37270db08caa4008078c5f19c727c707`
match, wm 1440x2200, P2P `mGroup null` IDLE `mActiveClients {}` reverse
empty; HA1CSQTM + emulator-5554 attached, never touched. Host powercfg AC
VIDEOIDLE/STANDBYIDLE/HIBERNATEIDLE `0x00000000` full. CIM Intel HD 620
2560x1080@59 + Parsec OK empty; WinForms DISPLAY1 1440x900 Primary
(CIM vs WinForms discrepancy UNKNOWN). WMI 11 modes, 1920x1200 absent.
`vdd -v`: command not found exit127. netsh Intel AC 3168 19.51.39.1:
Yes (Graphics Yes, Wi-Fi Yes).

ROUND2 run dirs reused for classification only (no new live):
`mirax_smoke_352a55c6…`, `a4c6027f…`, `9e1b2c2e…`, `35f1952f…`,
`3e3b0794…`, `1af6d56f…`; see `ply-round2-close-20261130.md:82-94`.

APK identities: A/current `7c2b925a…707`; B/prewarm `5636ff35…84dc`;
rolled-back B `%TEMP%` only `2c3408fc…494`.
Frozen material: `workload_v1.mp4` SHA `aef846da…` (no new hash).

## Deviations and Limits (binding on all long-improve verdicts)

- Host `1440x900@60` read-only now, not `1920x1200@60`; WMI offers
  1920x1200 never; agent never changes topology.
- `1920x1200@60` absent in every window; contract mode never observed.
- 30 Hz forbidden as baseline; old 30 Hz windows unusable.
- `displayed_pixels_verified=false` all windows; photon N/A.
- UIBC RTT N/A; no S Pen; video-layer / touch / audio UNKNOWN where noted.
- No qualified A-B-B-A this round (qualified A 0/2 for new code);
  no perf gain claimed; `performance-not-accepted` where ruled stays.
- Reuse boundary: old-APK (`5636ff35`) does not transfer to `7c2b925a`;
  removed-code B (`2c3408fc…`) does not bind tree; tail-only logcat stays
  UNKNOWN; netsh Yes/Yes is not interop proof.
- CIM vs WinForms current-mode discrepancy UNKNOWN, no change made.
- `UNKNOWN` is not `PASS`; `N/A` is not `PASS`; N/A-candidate and wording
  rulings belong to spec author/user only.

## Shutdown Statement

LONG-IMPROVE CLOSED 20261201. Queue 01-10 all recorded. 201/254 checked,
53 open fully classified (DEVICE 13 + CODE 29 + LIVE 7 + DECISION 4;
Func 36 + Perf 7 + Qual 10). No offline work pending, no AC ticks pending
from this round. Live pending manual #66 only.
next=idle.
