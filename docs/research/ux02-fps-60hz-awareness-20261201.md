# UX-Improve 02 (#79): 60Hz FPS Deficit Awareness & 4-Bucket Attribution (2026-12-01)

Spec `#77`, Ticket `#79`. Diagnosis & instrumentation only; **zero product performance code modified**. Every metric below is produced directly by `tools/bench/trace_summary.py` (`fps_60hz_awareness` additive schema; 15/15 unit tests OK, `flake8` clean). `UNKNOWN` is not `PASS`; `N/A` is not `PASS`.

## 4-Bucket Comparison: Duplicate `1440x900@60` vs Extend `1920x1200@60`

| Run | Mode / APK | Whole FPS (`span_s`) | **Active FPS** (`span_s`) | **B1: Static Dilution** (`+fps`, head+tail cut) | **B2: Source PTS Skips** (`p95 ms`, `>25ms`, est. loss) | **B3: Wire RTP Gaps ≥80ms** (`count`, `total ms`, `median ms`, **onset period**) | **B4: Receiver Drops & Dwell** (`burst`, `starved`, `over_26`, `decode p50/p95`, `present p50/p95`) |
|---|---|---:|---:|---|---|---|---|
| Dup A2 `3e3b0794` | `1440x900@60` (`7c2b925a`) | `51.609` (`54.274s`) | **`55.790`** (`46.514s`) | `+4.181 fps` (`0.0 + 7.759s`) | `30.878 ms`, `183`, **`-4.171 fps`** | `2`, `166.0 ms`, `83.0 ms`, `29.8s` (0 miss/reord/dup) | `burst=3`, `starved=0`, `over_26=363`, dec `15.50/19.37`, pres `4.74/10.02 ms` |
| Dup A3 `1af6d56f` | `1440x900@60` (`7c2b925a`) | `48.941` (`54.841s`) | **`54.401`** (`46.837s`) | `+5.460 fps` (`0.0 + 8.004s`) | `31.522 ms`, `242`, **`-5.423 fps`** | `3`, `282.5 ms`, `91.4 ms`, `22.5s` (0/0/0) | `burst=2`, `starved=0`, `over_26=419`, dec `15.63/19.37`, pres `4.95/10.18 ms` |
| Dup 10m `35f1952f` | `1440x900@60` (`5636ff35`) | `56.319` (`630.943s`) | **`56.316`** (`630.547s`) | `-0.003 fps` (`0.0 + 0.396s`) | `29.011 ms`, `2199`, **`-3.559 fps`** | **`30`**, `3642.4 ms`, `123.3 ms`, **`307.416 ms`** (0/0/0) | `burst=60`, `starved=0`, `over_26=4741`, dec `15.47/19.54`, pres `4.61/10.01 ms` |
| **Ext v1 `fa3d4bef`** | **`1920x1200@60`** (`410611e4`) | `54.456` (`61.040s`) | **`57.808`** (`48.955s`, PES `58.094`) | `+3.352 fps` (`5.443 + 6.642s`) | **`16.667 ms`**, `59`, **`-1.920 fps`** | **`32`**, `3906.5 ms`, `123.8 ms`, **`307.264 ms`** (0/0/0) | `burst=15`, `starved=0`, `over_26=283`, dec `18.78/23.56`, pres `4.73/11.99 ms` |
| **Ext p2 `e7fdf3f2`** | **`1920x1200@60`** (`410611e4`) | `51.948` (`61.042s`) | **`56.840`** (`44.986s`, PES `57.373`) | `+4.892 fps` (`7.900 + 8.157s`) | **`17.844 ms`**, `106`, **`-2.623 fps`** | **`27`**, `3352.8 ms`, `123.2 ms`, **`307.378 ms`** (0/0/1) | `burst=5`, `starved=77`, `over_26=285`, dec `19.13/23.65`, pres `4.87/11.75 ms` |

## Definitive Findings (Why "FPS < 60" Happened — Separated by Layer)

1. **Bucket 1 — Measurement Dilution (+3.35 to +5.46 fps artificial drop)**:
   In 45 s trials, `span_s` includes `7.8–16.1 s` of pre/post sparse static desktop. Trimming to the active ≥40 PES/s playback window immediately accounts for `+3.35–5.46 fps` of the apparent deficit.
2. **Bucket 2 — Duplicate-Mode Source Frame Skipping (Fixed by Extend!)**:
   In Duplicate mode (`A2`/`A3`/`35f1`), Windows skipped frames steadily inside active playback (`PES pts delta` p95 `29.01–31.52 ms`, `3.56–5.42 fps` lost — `55.79 + 4.17 = 59.96 fps`). Switching to **Extend (`1920x1200@60`)** cut source PTS skips by **65–75%** (`p95` dropped to **`16.667 ms`** in `fa3d4bef`, `active_fps` rose to **`57.808`**).
3. **Bucket 3 — Periodic ~307.3 ms / ~123 ms Off-Channel Blackout Burst (Now the #1 Active Deficit in Extend!)**:
   - Across `fa3d4bef`, `e7fdf3f2`, AND 10-min `35f1`, `trace_summary.py` isolated the **exact same signature to 0.15 ms**: `27–32` consecutive `~123 ms` RTP blackouts spaced every **`307.26–307.42 ms`** (= **3 × 102.4 ms 802.11 Beacon Intervals**), lasting **~8.3–9.8 s**, crashing ABR bitrate (`11,055 → 3,908 kbps` in `fa3d4bef`; `10,359 → 3,643 kbps` in `e7fdf3f2`).
   - Outside that 8.3 s burst, `fa3d4bef` ran **23 consecutive seconds at 60.00 fps / up to `11,285 kbps` with zero RTP gaps** (`logcat.txt:253-336`).
   - **On-device & host Wi-Fi evidence**:
     - Host `Intel(R) Dual Band Wireless-AC 3168` STA (`Homie`) = **5 GHz Ch 157 (`5785 MHz`)**.
     - TCL `9469X` STA (`Homie`) = **`5785 MHz`**; TCL `p2p0` (`GroupClient`) across all `12-01` sessions = **`channelFrequency=5785`** → **SCC (single-channel concurrency), NOT static MCC**.
     - TCL `dumpsys wifiscanner` recorded **0 scans** during `22:01:18–22:08:00` → Android `WifiScanner` ruled out.
     - **Observed code & host candidates (not yet mutated in `#79`)**: (a) Windows `WLAN AutoConfig` background scan on `Intel AC 3168` (`netsh wlan show settings` confirms AutoConfig enabled on `Wi-Fi`), AND/OR (b) `helper/src/me/trinitrix/mirax/wfd/PrimarySinkBeacon.java:295,328-348` never calls `stopListening()` after `groupFormed` flips `true` and continues calling `manager.requestPeers()` every 1 s while streaming. Both remain **attributed candidates (UNKNOWN which owns the 307 ms burst until isolated test)**; neither is claimed fixed here.
4. **Bucket 4 — Receiver-Side Jitter & Dwell (Direct Target of `#80` P1)**:
   - Receiver frame drops (`burst_suppressed`: `5–15` in 45 s, occurring mainly on catch-up after 123 ms wire gaps) cost `< 0.3 fps`, while **`present_dwell_ms` p50 `4.73–4.87 ms` / p95 `11.75–11.99 ms`** plus **`pes_assembly_to_codec_input` median `3.53 ms` / p95 `8.18 ms`** add ~8–20 ms of pure receiver latency and inflate `over_16_67ms` (`1,173–1,282`) and `over_26ms` (`283–285`).

## Guidance for `#80` → `#81`

- `#80` (P1 `H264SurfaceDecoder` lock-split / zero-sleep drain) directly targets **Bucket 4** (`1→3` `3.53/8.18 ms` + `4→6` `4.73/11.99 ms`, plus `present_dwell` on spikes `7.01/19.91 ms`).
- `#81` (P2 `MpegTsDepacketizer` `pesLen==0` probe) targets `0→1` (`first_rtp → PES_ASSEMBLED`).
- Product code untouched in `#79`.
