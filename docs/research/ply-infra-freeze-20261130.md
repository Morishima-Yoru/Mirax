# PLY Infra Freeze 20261130 (Ticket 01)

Record only. Zero tick, zero live, zero host change. No ledger edit, no commit,
no push. Numbers copied verbatim; no hand-derived metric. `UNKNOWN` is not
`PASS`; `N/A` is not `PASS`.

## Pins

| Component | Pin | Source |
|---|---|---|
| Branch | `ply/checkpoint-20261129` @ `4692b6351388bead64d425f34581e036fd01564c` (short `4692b63`) | shell `git log` + `git branch --show-current`, this item |
| Round-2 close | `4692b63` on top of queue `02d2f18`..`a004aa3` (8 commits) | `docs/research/ply-round2-close-20261130.md:64-75` |
| APK A current | `7c2b925a229ba81debbceef02ab682ac37270db08caa4008078c5f19c727c707` | `docs/research/ply-round2-close-20261130.md:97`; adb re-read this item, match |
| APK B prewarm | `5636ff35fde26d172ab922e2ff1205bb43a28bf252ad647cdf076487071f84dc` | `docs/research/ply-round2-close-20261130.md:98` |
| APK B removed | `2c3408fca5c8469098eafefa8a664fd66e4552d7fdde0dbdb537d6abf785a494` (`%TEMP%` backup only, tree rolled back `@091c579`) | `docs/research/ply-round2-close-20261130.md:99` |
| Runner | `C:/Users/User/AppData/Local/Temp/opencode/mirax/live-bench-20261129/run_live_trial.py` (exists, no edit) | `ls` this item |
| Metrics | `tools/bench/trace_summary.py` (exists, no edit) | `ls` this item |
| Material | `workload_v1.mp4` SHA `aef846da…` (no new hash computed this item) | `docs/research/ply-round2-close-20261130.md:101-102` |
| Round-2 totals | 200/254 checked, 54 open = DEVICE_ONLY 13 + CODE 30 + LIVE 7 + DECISION 4 | `.slim/deepwork/ses_e0470081fffe3JukoMoxaMocwq.md:4`; `docs/research/ply-round2-close-20261130.md:24-62` |

Run receipts under `C:/Users/User/AppData/Local/Temp/opencode/mirax/`:
`mirax_smoke_352a55c69bf02e122d91c5432b36447e`,
`mirax_smoke_a4c6027ff51f33333096910e7f3677db`,
`mirax_smoke_9e1b2c2e0fb2b313fe7ec2bc597d1171`,
`mirax_smoke_35f1952fea5bde56c14bab8b92515769`,
`mirax_smoke_3e3b07946d3b9acd45ec99b4e66209c4`,
`mirax_smoke_1af6d56f95f6c1ae21b88ee197d0bbc4`;
see `docs/research/ply-round2-close-20261130.md:82-94`.

## Verify Outputs (this item, verbatim)

- `git log --oneline -3`: `4692b63 docs(playback): close ROUND2 with total report 200/254`; `a004aa3 docs(playback): record ITEM7 residual sweep 0 ticks 41 classified`; `b344196 docs(playback): record ITEM6 device-only sweep 0 ticks 13 blocked`.
- `git status -sb`: `## ply/checkpoint-20261129` (clean, no dirty entries).
- `git branch --show-current`: `ply/checkpoint-20261129`.
- `adb -s FILFVGGQGAF6WSSW shell getprop ro.product.model`: `9469X` (match; HA1CSQTM never touched).
- `adb -s FILFVGGQGAF6WSSW shell pm path me.trinitrix.mirax`: `package:/data/app/~~I7PAoujRcKSpFYH0FT0KoQ==/me.trinitrix.mirax-vI-DwaEUMhHQTifk1kl6NQ==/base.apk`.
- `adb -s FILFVGGQGAF6WSSW shell sha256sum <base.apk>`: `7c2b925a229ba81debbceef02ab682ac37270db08caa4008078c5f19c727c707` (match, no block).
- `powercfg /query SCHEME_CURRENT SUB_VIDEO VIDEOIDLE` AC: `0x00000000`.
- `powercfg /query SCHEME_CURRENT SUB_SLEEP STANDBYIDLE` AC: `0x00000000`.
- `powercfg /query SCHEME_CURRENT SUB_SLEEP HIBERNATEIDLE` AC: `0x00000000`.
- `check_display_20261129.py`: `EnumDisplaySettings rc=1`, `CURRENT 1440x900@60 bits=32 flags=0`, `monitors=1` (read-only, no topology change).

## Reuse Boundary (binding)

- Old-APK evidence (`5636ff35`, code7-era) does not transfer to `7c2b925a`.
- Removed-code B data (`2c3408fc…`) does not bind the rolled-back tree `@091c579`; retained in ticket `05:322` only.
- Tail-only logcat (`35f1` M1/M2/M4/selected/decoder/SPS) stays `UNKNOWN`.
- `mirax_smoke_23e287d6…` (A1) discarded env-unstable; excluded, not cherry-picked around.

## Limits (binding, carried from `docs/research/ply-round2-close-20261130.md:104-125`)

- Host `1440x900@60`, not `1920x1200@60`; host offers `1920x1200` only `@23-30 Hz`; agent must not change host resolution.
- `1920x1200@60` absent in every window; M4-selected `1440x900@60` explicit mismatch.
- 30 Hz forbidden as baseline; old 30 Hz windows unusable.
- `displayed_pixels_verified=false` all windows; photon `N/A`.
- UIBC RTT `N/A` (TCL 31 writes, Windows form 0 received).
- No S Pen; frozen-material video layer `UNKNOWN`; touch/audio `UNKNOWN`.
- ITEM4 ordering deviation: valid As ran after Bs; any pairing post-hoc.

## Validation Handoff

Parent verifies this doc + `git status` + adb re-read before commit. No further
action in this ticket.
