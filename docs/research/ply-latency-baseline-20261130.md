# Round 2 Item 0: Software-Timestamp `input-to-surface_rendered` Baseline (2026-11-30)

## Scope & Method
- **Metric**: `input-to-surface_rendered` (software timestamps only; no camera, no manual steps).
- **Physical panel photon**: `N/A` (`displayed_pixels_verified=false` in all runs).
- **Clock integrity**: Never subtracts Windows QPC directly from Android `System.nanoTime()`.
  - Android `logcat -v monotonic` anchored to `trace.csv` `System.nanoTime()` via simultaneous `MiraxSink: first RTP packet` vs stage-0 row 0 (`anchor_offset_ns = -1,411,757 ns = -1.412 ms`).
  - Windows QPC ↔ Android trace clock calibrated via 10-ping persistent-`adb` min-RTT `MIRAX_SYNC` before and after stimulus (`clock_drift_ms = 0.380 ms` across 46.3 s; `uncertainty = ±15.191 ms` before / `±9.564 ms` after).
- **Tools**: `tools/bench/latency_probe.py`, `tools/bench/latency_stimulus.ps1`, `tools/bench/test_latency_probe.py` (12/12 unit tests OK, `flake8` clean, PowerShell parser OK).

## Frozen Baseline Run (APK B)
- **Receipt dir**: `C:/Users/User/AppData/Local/Temp/opencode/mirax/mirax_smoke_352a55c69bf02e122d91c5432b36447e`
- **Device**: TCL `9469X` (`FILFVGGQGAF6WSSW`, SDK 35), `prefs_unchanged=true`, `p2p_group_formed=true`, `status=complete`, `errors=[]`
- **APK**: Prewarm B `5636ff35fde26d172ab922e2ff1205bb43a28bf252ad647cdf076487071f84dc` (verified pre/post)
- **Host display (read-only)**: `CURRENT 1440x900@60`, `monitors=1`, `powercfg` AC `VIDEOIDLE/STANDBYIDLE/HIBERNATEIDLE = 0x00000000`
- **Trace SHA-256**: `994c51db919052292615228b838aa8f6cde00e69588e3a88f365eac8949848c8` (`14,993` events, `633` PES frames, `17` rising-edge visual spikes, `callback_timebase_verified=true`)

## Measured Numbers (B Baseline, 15/15 Black→Noise Pulses)

| Metric | Clock Domain | Samples | p50 (ms) | p95 (ms) | max (ms) | min (ms) | Notes |
|---|---|---:|---:|---:|---:|---:|---|
| `win_present_to_surface_rendered_ms` | Calibrated QPC→Mono | 15/15 | **116.737** | **129.335** | **129.335** | 43.674 | `±15.191 ms` calib uncertainty, `0.380 ms` drift |
| `rx_pipeline_stage0_to_6_ms` (noise spikes, 129–158 KB) | Android `System.nanoTime()` (single clock) | 15/15 | **68.100** | **80.536** | **80.536** | 60.732 | Zero offset error (`0→1` ~27–38 ms wire pacing, `1→3` ~4.0–7.5 ms, `3→4` ~17.4–30.9 ms MTK decode, `4→6` present dwell) |
| `present_dwell_ms` (`stage 4→6`, spikes) | Android `System.nanoTime()` (single clock) | 15/15 | **6.825** | **17.424** | **17.424** | 3.533 | — |
| `pes_assembly_to_codec_input` (all 628 frames, canonical `trace_summary.py`) | Android `System.nanoTime()` (single clock) | 628 | **4.449** | **10.821** | **22.454** | — | `over_100_ms=0`, `unmatched_inputs=0` (matches `35f1` 3.726/8.569/23.902 ms) |
| `uibc_rtt` (`input_to_surface_rendered_ms`) | Android `CLOCK_MONOTONIC` (single clock) | 0 | N/A | N/A | N/A | N/A | `win_uibc_input_not_received`: TCL sent 31 `MiraxUibc` writes (`M15` accepted, `hidType=2`, `port=50000`), Windows form received 0 `WM_LBUTTONDOWN`/`WM_POINTERDOWN` (Windows Cast input permission off/unrouted) |
| Physical panel photon | Camera (absent) | 0 | N/A | N/A | N/A | N/A | `displayed_pixels_verified=false` |

## Comparison vs Round-1 Reference (`35f1` & `ply-prewarm-abba-20261129.md`)
- `first_pes_to_first_codec_input_ms = 99.506 ms` (consistent with prewarm B `130.57–165.145 ms`, well below cold A `459.4–466.1 ms`).
- `pes_assembly_to_codec_input`: `4.449 / 10.821 / 22.454 ms` (`over_100_ms=0`), aligned with `35f1` (`3.726 / 8.569 / 23.902 ms`).
- Receiver burst suppression: `9` rows (`output_released/burst_suppressed`), `5` startup `invalid_config` drops; zero crashes, clean FIN.

## Verdict
- **Item 0**: **PASS (with documented scope limits)** — software-timestamp `input-to-surface_rendered` harness implemented, offline-verified (12/12 unit tests), and B baseline captured (`win_present_to_surface_rendered` p50 `116.737 ms`, receiver stage 0→6 p50 `68.100 ms`, present dwell p50 `6.825 ms`). UIBC single-clock RTT leg marked `UNKNOWN / win_uibc_input_not_received` (Windows did not deliver HIDC touch to the probe window despite Mirax M15 + 31 UIBC TCP writes). Physical panel photon remains `N/A`.
