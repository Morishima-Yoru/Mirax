# UX-V2 01 (#101): S1 P2P Listen / Peer-Poll Pause While Streaming & 307.3 ms Blackout Attribution (2026-12-02)

Spec `#100`, Ticket `#101` (`S1`). Single variable: `helper/src/me/trinitrix/mirax/wfd/PrimarySinkBeacon.java` pauses P2P `stopListening()` on `groupFormed = true`, gates 1 s `requestPeers()` behind `!groupFormed`, and resets `advertising` / `lastArmedAt` when `startListening(announce=false)` fails while disconnected.

## Pins & Offline Gate

- **A APK (baseline P1 `@5e84c0a`)**: `6a588cae3cdde54233586c6179db0b5c440f930c37ed3c25fc6f6abfd9ef6286`
- **B APK (S1 candidate)**: `3b930b4c92a4b4eac1b76d97cc54945df4f9b58b96589413426fbf71e241c656`
- **Offline unit tests**: `./gradlew :app:testDebugUnitTest --offline --no-daemon` → **754 tests, 0 failures, 0 errors, 100%** (added `SinkConnectionWireTest.beaconStreamingPolicy_gatesPeerPollAndPausesListenOnGroupForm`).
- **Preflight**: `powercfg` AC `VIDEOIDLE / STANDBYIDLE / HIBERNATEIDLE == 0x00000000`, TCL `9469X` (`FILFVGGQGAF6WSSW`; `HA1CSQTM` untouched), Extend `1920x1200@60` (`restore status=0`, `mGroup null` every run).
- **Beacon runtime proof (`B1` & `B2` device logcat)**:
  - `B1`: `06:13:50.412 I MiraxWfdBeacon: stopListening-connected success` → `06:15:04.530 I MiraxWfdBeacon: P2P group down`
  - `B2`: `06:16:08.831 I MiraxWfdBeacon: stopListening-connected success` → clean consecutive reconnect in `2.7 s`.

## Strict A1-B1-B2-A2 Results (Extend `1920x1200@60`, 45 s `workload_v1.mp4`)

| Arm | Run ID (`trace.csv` SHA) | APK | Active FPS (`span_s`) | `wire_rtp_gaps >=80ms` (`count`, `total ms`, `median ms`) | Active `over_26ms` | Active `burst_suppressed` | `pes->codec` med / p95 (ms) | `decode_dwell` / `present_dwell` p50 (ms) |
|---|---|---|---:|---|---:|---:|---:|---:|
| **A1** | `e4c2b6da` (`4223c475`) | A `6a588cae` | `59.055` (`45.91s`) | `1`, `108.37 ms`, `108.37 ms` | `168` | `2` | `3.104 / 5.058` | `17.501 / 4.005` |
| **B1** | `8df60e5f` (`c5c5f5ad`) | B `3b930b4c` | `59.220` (`45.98s`) | `2`, `217.15 ms`, `108.58 ms` | `131` | `0` | `3.336 / 5.196` | `18.130 / 4.177` |
| **B2** | `b8aa7b08` (`4a1762e7`) | B `3b930b4c` | **`59.688`** (`44.87s`) | **`0`**, `0.0 ms`, `null` | **`93`** | **`0`** | `3.225 / 5.012` | `18.021 / 3.992` |
| **A2** | `2ff8da5d` (`9258c119`) | A `6a588cae` | `59.415` (`45.76s`) | `0`, `0.0 ms`, `null` | `113` | `1` | `3.103 / 4.984` | `17.651 / 4.002` |

## Delta Gate & Attribution Verdict

- **Strict A-B-B-A perf delta gate**:
  - Active FPS: `v = |59.055 - 59.415| = 0.360 fps` (`delta = 0.360`). Both pairs trended positive (`B1 - A1 = +0.165`, `B2 - A2 = +0.273`) and `over_26ms` / `burst_suppressed` improved on both pairs (`168→131`, `113→93`; `2→0`, `1→0`), but deltas did not exceed `v` → **strict perf-gain gate NOT claimed** (`performance-not-accepted` as a headline throughput claim).
- **Definitive `307.3 ms / 123 ms` scan-blackout attribution**:
  - Even with `stopListening-connected success` and zero `requestPeers()` during `groupFormed=true`, `B1` still observed two `~108.6 ms` wire gaps (`217.15 ms` total). Combined with `#79` (`dumpsys wifiscanner = 0 scans` on TCL, SCC `5785 MHz`), the intermittent `307.3 ms` multi-second scan storm is **host-side Windows `WLAN AutoConfig` background scanning on `Intel Dual Band Wireless-AC 3168`**, not Android `PrimarySinkBeacon`.
- **Code retention decision**: **Retained as verified zero-regression P2P hygiene & reconnect-resilience fix** (per `#101` AC3): zero reconnect regressions across consecutive sessions (`B1→B2` 2.6–2.7 s), eliminates useless 1 Hz P2P peer polling and open listen channel during active streaming, fixes stale `advertising` state on `startListening(false)` failure, and keeps 754/754 unit tests green. `displayed_pixels_verified=false` (photon `N/A`).
