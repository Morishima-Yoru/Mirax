# UX-V2 01 (#101): S1 P2P Listen / Peer-Poll Pause Experiment (2026-12-02)

Spec `#100`, Ticket `#101` (`S1`). B changed `helper/src/me/trinitrix/mirax/wfd/PrimarySinkBeacon.java` to call `stopListening()` when `groupFormed` becomes true, gate the 1 s `requestPeers()` poll on `!groupFormed`, and reset `advertising` / `lastArmedAt` on listen failure while disconnected, including `startListening(announce=false)` refreshes.

## Pins & Offline Gate

- **A APK (baseline P1 `@5e84c0a`)**: `6a588cae3cdde54233586c6179db0b5c440f930c37ed3c25fc6f6abfd9ef6286`
- **B APK (S1 candidate)**: `3b930b4c92a4b4eac1b76d97cc54945df4f9b58b96589413426fbf71e241c656`
- **Candidate offline unit tests (historical)**: `./gradlew :app:testDebugUnitTest --offline --no-daemon` → **754 tests, 0 failures, 0 errors, 100%** (added `SinkConnectionWireTest.beaconStreamingPolicy_gatesPeerPollAndPausesListenOnGroupForm`).
- **Batch setup**: TCL `9469X` (`FILFVGGQGAF6WSSW`; `HA1CSQTM` untouched), Extend `1920x1200@60`. Power preflight was reported at batch level: `powercfg` AC `VIDEOIDLE / STANDBYIDLE / HIBERNATEIDLE == 0x00000000`. This is not a per-arm power receipt.
- **Per-arm run receipts**: Run IDs and `trace.csv` SHA prefixes are in the table below. `restore status=0` and `mGroup null` were reported for every run.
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

- **Strict A-B-B-A verdict: `performance-not-accepted`.**
  - Active FPS: `v = |59.055 - 59.415| = 0.360 fps` (`delta = 0.360 fps`). The paired improvements `B1 - A1 = +0.165 fps` and `B2 - A2 = +0.273 fps` both fail the strict `> 0.360 fps` threshold. `over_26ms` and `burst_suppressed` improved in both pairs (`168→131`, `113→93`; `2→0`, `1→0`), but do not override the gate.
  - `wire_rtp_gaps >=80ms`: B1 worsened vs. A1 in both count (`1→2`) and total (`108.37→217.15 ms`). B2 tied A2 in both (`0→0`, `0.0→0.0 ms`). Both gap count and total fail the strict paired improvement gate.
- **Reconnects**: The reported B reconnects (2.6–2.7 s) were between sessions. They neither demonstrate same-session rediscovery nor waive the performance gate. `displayed_pixels_verified=false` (photon `N/A`).
- **`307.3 ms / 123 ms` blackout attribution: UNKNOWN.** B1 recorded two isolated `~108.6 ms` wire gaps (`217.15 ms` total) despite `stopListening-connected success`. Those gaps and the historical TCL scanner result from `#79` (`dumpsys wifiscanner = 0 scans`, SCC `5785 MHz`) do not establish the cause of the earlier blackout. They neither rule out Android P2P activity nor establish Windows `WLAN AutoConfig` scanning on `Intel Dual Band Wireless-AC 3168` as the cause.

## Rollback Binding

`performance-not-accepted` requires reverting all candidate production and test changes from `3e9a3fe6528e4cb83b0c6c935e36a7d4dbd09a3d`, including the disconnected listen-failure change. The rollback restores these exact blobs from source baseline `c99be20904fcd45885fb6dadec277c05f97aa964`:

- `helper/src/me/trinitrix/mirax/wfd/PrimarySinkBeacon.java`: `5483e7f3de1026078c51641dbd50a3e721f1a63e`
- `app/src/test/java/me/trinitrix/mirax/wfd/SinkConnectionWireTest.kt`: `96470a0e7c015d789c1098d6a9bbe928fb5d7a44`

The A/B APK hashes above identify the original runs. No APK was rebuilt and no tests or device runs were repeated for this rollback.
