# PLY Decision-4 Close — 2026-11-30

Ticket 02 decision-4-close. Zero tick, 0 code. No ledger edit, no spec edit, no commit.

## Rulings (4/4 stay `[ ]`)

| AC | Spec file:line | Status | Ruling | Evidence | Why no tick |
|---|---|---|---|---|---|
| 004 AC1 | `docs/spec/playback-improvement-20261030/04-receive-decode-isolation.md:54` | `[ ]` | not-triggered | `04:271-282` ITEM3: 41,215 frames, `input_starved` 0, RTP missing 0, `max_queue_depth=1`, `over_100_ms=0`; verdict `not-applicable`, 0 code added | `kickoff-decisions.md:25` fires only when 004 selected to change overload behavior. No queue shipped, no overload policy changed → trigger never fired |
| 005 AC1 | `docs/spec/playback-improvement-20261030/05-pts-presentation-queue.md:57` | `[ ]` | not-triggered | `05:304-346`: limits frozen (`PRESENT_QUEUE_MAX_FRAMES=4` / `120ms` / `512KiB`) then candidate rolled back, verdict `performance-not-accepted` (`05:333`), AC1/AC3-AC6 stay `[ ]`, live run never hit ceiling | Same `kickoff-decisions.md:25` gate. Freeze rolled back with code; no residual queue, no live overload event → trigger never fired |
| 008 AC2 | `docs/spec/playback-improvement-20261030/08-rtp-loss-recovery.md:56` | `[ ]` | N/A-candidate, awaits ruling | 4 current windows `report.json:94-99` all `reordered_count: 0` (see reuse table); 10 archived windows 0 repairs (`08:67-97`: 7 files 89 unseen seqs never repaired + 3 files 0/0 + `08:97` all 10 not-applicable) | Reorder-repair has no observed case, but only spec author/user can rule N/A. N/A≠PASS; stays `[ ]` until ruling |
| 024 AC2 | `docs/spec/playback-improvement-20261030/24-platform-hints-feasibility.md:61` | `[ ]` | blocked, awaits ruling | `24:136-141` numbers real (`first_surface_ready_after_first_pes_ms: 367.64`, `codec_init_attempt_to_start_ms: 14.082`), but `24:148-154` they answer startup decomposition, not scheduling/thermal/cadence; `24:156-161` `blocked` vs `No-go` wording undecided | AC2 asks for scheduling-evidence match; evidence answers a different question. Wording ruling belongs to spec author/user; stays `[ ]` |

## Reuse boundary (verbatim, no hand-calc)

<!-- Reused receipts. Read-only via read tool. Numbers copied verbatim from each report.json:94-99. -->

| Run | `report.json` lines | packets | missing_seq_count | reordered_count | duplicate_count |
|---|---|---:|---:|---:|---:|
| `mirax_smoke_1af6d56f95f6c1ae21b88ee197d0bbc4` | :94-99 | 37794 | 0 | 0 | 0 |
| `mirax_smoke_3e3b07946d3b9acd45ec99b4e66209c4` | :94-99 | 39594 | 0 | 0 | 0 |
| `mirax_smoke_35f1952fea5bde56c14bab8b92515769` | :94-99 | 526901 | 0 | 0 | 0 |
| `mirax_smoke_a4c6027ff51f33333096910e7f3677db` | :94-99 | 37980 | 0 | 0 | 0 |

Boundary: reuse covers RTP reorder/missing observation only. Does not prove zero network loss (`08:85` CSV lacks SSRC/epoch attribution), does not measure perf gain, does not substitute A-B-B-A (`acceptance.md:46-50`). No rerun performed.

## Cross-refs (all read-only, cited file:line)

- Gate: `kickoff-decisions.md:25`; acceptance rules: `acceptance.md:38-62` (esp. :46 A1-B1-B2-A2, :48 both-pair delta, :50 no-regression).
- Reconciliation: `docs/research/ply-round2-close-20261130.md:24-62` (54 open = DEVICE_ONLY 13 + CODE 30 + LIVE 7 + DECISION 4).
- Prior classification: `docs/research/ply-residual-sweep-20261130.md:77-81` (DECISION 4 honest classification, no ticks).

## Verdict

**0 ticks. DECISION 4/4 stay `[ ]`.** 004 AC1 + 005 AC1 not-triggered (gate never fired); 008 AC2 N/A-candidate + 024 AC2 blocked (both await spec-author/user ruling). UNKNOWN≠PASS, N/A≠PASS. No data contradiction found; no UNKNOWN marked.
