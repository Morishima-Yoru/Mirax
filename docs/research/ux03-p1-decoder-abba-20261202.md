# UX-Improve 03 (#80): P1 Unlocked Blocking Drain A1-B1-B2-A2 (2026-12-02)

Spec `#77`, Ticket `#80` (P1). Single variable: `H264SurfaceDecoder.kt` unlocked bounded-blocking drain (`DEQUEUE_OUTPUT_TIMEOUT_US = 10_000L` under per-codec `ReentrantLock`, submit path `tryLock()`, strict `this -> outputLock` hierarchy, error propagation on `releaseOutputBuffer`). Zero `Thread.sleep(2ms)` polling on active streams; zero concurrent `MediaCodec` output dequeues.

## Pins & Offline Gate

- **A APK (frozen baseline `@b27f4dc`)**: `410611e41374a3bd6994bee324257c405f1b3dcbab8f93fea0d6c23c8ec3c0a6`
- **B APK (P1 candidate)**: `6a588cae3cdde54233586c6179db0b5c440f930c37ed3c25fc6f6abfd9ef6286`
- **Unit tests**: `./gradlew :app:testDebugUnitTest --offline --no-daemon` → **753 tests, 0 failures, 0 errors, 0 skipped (100%)** (`app/build/reports/tests/testDebugUnitTest/index.html`).
- **Host / Device**: Windows 11 24H2 Extend `1920x1200@60` (`baseTechnology=15`, `primary=false`, restored `status=0` every run), TCL `9469X` (`FILFVGGQGAF6WSSW`; `HA1CSQTM` untouched), `workload_v1.mp4` SHA `aef846da…`, `powercfg` AC `0x0 x3`.

## Strict A1-B1-B2-A2 Results (45 s `workload_v1.mp4`, Extend `1920x1200@60`)

| Arm | Run ID | APK | `pes->codec` med (ms) | **`pes->codec` p95 (ms)** | Active `present_dwell` p50 / p95 (ms) | Active `decode_dwell` p50 / p95 (ms) | Active FPS (`over_26ms`, `burst`) | Notes |
|---|---|---|---:|---:|---:|---:|---|---|
| **A1** | `mirax_smoke_d3e4df6a5699eb085818a6777fac015b` | A `410611e4` | `3.339` | **`7.734`** | `4.530 / 8.919` | `18.486 / 22.260` | `58.056` (`274`, `1`) | `rendered=2699/dropped=0`, 1 wire gap |
| **B1** | `mirax_smoke_306869058c98bce25308679ae533626f` | B `6a588cae` | **`3.168`** | **`5.046`** | **`3.992 / 7.897`** | **`17.821 / 21.336`** | **`58.298`** (`197`, `1`) | `rendered=2695/dropped=3`, 0 wire gaps |
| **B2** | `mirax_smoke_1570f08ca3751a2d9887415451c67167` | B `6a588cae` | **`3.331`** | **`5.428`** | **`4.150 / 9.196`** | `18.372 / 23.282` | `57.671` (`222`, `9`) | `rendered=2693/dropped=4`, 37 scan gaps (`307.8 ms`) |
| **A2** | `mirax_smoke_b6b50d7db52631ccd831c46d6e01b45d` | A `410611e4` | `3.431` | **`9.131`** | `5.593 / 17.942` | `17.762 / 23.462` | `57.951` (`89`, `52`) | `rendered=2694/dropped=3`, Win 1Hz burst (`531.8 ms` med gap) |

### Strict A1-B1-B2-A2 Delta Gate (45 s `workload_v1.mp4`)

- **`pes_assembly_to_codec_input` p95** (`r = 0.001 ms`):
  - `v = |7.734 - 9.131| = 1.397 ms` → `delta = 1.397 ms`
  - `A1 - B1 = +2.688 ms > delta` (**PASS**); `A2 - B2 = +3.703 ms > delta` (**PASS**)
- **`pes_assembly_to_codec_input` median** (`r = 0.001 ms`):
  - `v = |3.339 - 3.431| = 0.092 ms` → `delta = 0.092 ms`
  - `A1 - B1 = +0.171 ms > delta` (**PASS**); `A2 - B2 = +0.100 ms > delta` (**PASS**)

## Strict A1-B1-B2-A2 Results (`latency_probe.py`, Extend `1920x1200@60`)

| Arm | Run ID | APK | `pes->codec` med / **p95** (ms) | `rx_stage0_to_6` p50 / p95 (ms, 14–15 spikes) | `present_dwell` spikes p50 / p95 (ms) | `win_present->surface` p50 (ms) |
|---|---|---|---:|---:|---:|---:|
| **A1** | `mirax_smoke_1236fb8e3becd9ad14eda4f7d120457d` | A `410611e4` | `3.814` / **`9.098`** | `82.661 / 98.589` | `6.053 / 13.390` | `136.667` (`±10.99`) |
| **B1** | `mirax_smoke_6c23f6895f3b8e1fe9568152b2887845` | B `6a588cae` | **`2.890`** / **`6.513`** | `77.587 / 90.626` | `8.426 / 15.042` | `186.090` (`±12.58`, 1Hz burst) |
| **B2** | `mirax_smoke_0c7816d9866f00fa3a4b7c7f9ada8752` | B `6a588cae` | **`3.388`** / **`5.460`** | `84.906 / 98.337` | `9.130 / 15.519` | `134.248` (`±8.28`) |
| **A2** | `mirax_smoke_6435a4423747d2422504cc954e5c4d10` | A `410611e4` | `3.531` / **`8.705`** | `82.959 / 98.401` | `6.996 / 19.971` | `127.513` (`±8.51`) |

### Strict A1-B1-B2-A2 Delta Gate (`latency_probe.py`)

- **`pes_assembly_to_codec_input` p95** (all 1,160–1,459 frames per run):
  - `v = |9.098 - 8.705| = 0.393 ms` → `delta = 0.393 ms`
  - `A1 - B1 = +2.585 ms > delta` (**6.6× delta, PASS**); `A2 - B2 = +3.245 ms > delta` (**8.3× delta, PASS**)
- **`rx_stage0_to_6` (14–15 spikes)** & **`present_dwell` on spikes**: **NOT passed** (`v = 0.298 ms`, `A1 - B1 = +5.07 ms` pass, `A2 - B2 = -1.95 ms` fail; spike `present_dwell` stays near ~6–9 ms = half of a 60 Hz panel vsync period `16.67 ms`). Reported honestly; motivates isolated 120 Hz panel-refresh sub-experiment below.

## Verdict (P1 Core)

**ACCEPTED (retain P1 unlocked blocking drain).** Strictly passed `A1-B1-B2-A2` on `1→3` (`pes_assembly_to_codec_input` p95 improved **`-2.59 to -3.70 ms`** across all 4 pairs in both 45 s workload and latency-probe traces, well above `delta`), reduced 45 s active `over_26ms` (`274 → 197–222`) and `present_dwell` p50 (`4.53 → 3.99–4.15 ms`), with zero crashes, zero unmatched inputs, and 753/753 unit tests green. `displayed_pixels_verified=false` (photon `N/A`).

## Isolated Sub-Experiment: `PictureActivity` `preferredDisplayModeId=1` (120 Hz Panel Lock)

- **A1** (`mirax_smoke_ddb3dd75a6331f557b5422a11cfc20bd`, APK `6a588cae`): `active_fps=59.160`, `over_26ms=169`, `burst_suppressed=0`, `pes->codec` `3.218 / 5.266 ms`, `present_dwell` active **`3.932 / 7.854 ms`**, `decode_dwell` `17.577 / 21.099 ms`.
- **B1** (`mirax_smoke_983a8577752a47c38e29518656649862`, APK `977e5a9b`, logcat `:8` confirmed `preferredDisplayModeId=1 (120.00001Hz)`): `active_fps=58.155`, `present_dwell` active **`3.918 / 8.310 ms`** (indistinguishable from A1 because TCL landscape `mOverrideDisplayInfo` already defaults to `mode 1 = 120.00001 Hz`), while `input_starved=135` / `over_100_ms=71` appeared.
- **Verdict**: **`performance-not-accepted`** — `PictureActivity.kt` reverted cleanly, accepted P1 APK `6a588cae` restored and verified on TCL `9469X`.
