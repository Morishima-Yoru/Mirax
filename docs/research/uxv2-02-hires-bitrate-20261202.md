# UX-V2 02 (#102): S2+S3 Unlock `2160x1440@60` (`microsoft_video_formats`), WFD R2.1 12-Hex `wfd2_video_formats`, and 40 Mbps / No-`@30` Cleanup (2026-12-02)

Spec `#100`, Ticket `#102` (`S2 + S3`).

## Changes Landed

1. **MS-WFDPE §2.7.1.2 `microsoft_video_formats` (`WfdVideoFormatCodec.kt`, `WfdCapabilityTable.kt`, `RtspSinkSession.kt`)**:
   - Implemented the 21-bit Surface 3:2 table (`1920x1280`..`4500x3000` × `@30/@60/@24`), encoding advertised modes into 12-hex `microsoft_video_formats` (e.g., `2160x1440@60` = bit 4 = `000000000010`) and decoding M4 `microsoft_video_formats` selections in `RtspSinkSession.applyParameters()`.
2. **WF-DTS 2.1 §6.1.22 12-hex `wfd2_video_formats` (`WfdVideoFormatCodec.kt`, `WfdCapabilityTable.kt`)**:
   - Split `wfd2_video_formats` from legacy 10-hex `wfdx_video_formats` into compliant 48-bit (12-hex CEA/VESA/HH) two-tuple H.264 CHP (`04`) + CBP (`01`) Level 5.1 format.
   - Live wire catch: an initial prototype using `(idx << 2) | table` for the WFD2 native byte (`0x75` for `VESA[29]`) caused Win11 `26100.6584` to reject `wfd2_video_formats` and fall back to WFD 1.0 Baseline (`8554b42d`); fixing native byte to `00` (matching Table 74 / Win11 M4) restored full `wfd2_video_formats` High Profile Level 5.1 (`profile_idc=100, level_idc=51`) acceptance (`5040b252`).
3. **Interactive bitrate & `@30` cleanup (`SinkConnectionController.kt`, `MiraxSession.kt`)**:
   - Raised `INTERACTIVE_BITRATE_CAP_BPS` from `20_000_000L` to `StandardVideoModes.BITRATE_CAP_BPS` (`40_000_000L`), honoring user `microsoft_max_bitrate=40000000` while retaining the `12 Mbps` floor.
   - Removed unconditional `@30` touch-remap injection (`remappedInteractiveRefresh` / `advertisementModesWithTouchRemap`), eliminating unintended 30 Hz downgrades while preserving explicit user-checked modes and `H264Level51` guards.

## Verification

- **Offline unit tests**: `./gradlew :app:testDebugUnitTest --offline --no-daemon` → **755 tests, 0 failures, 0 errors, 100%** (updated `MiraxSessionTest` and added `WfdProtocolTest.microsoftVideoFormats_encodesAndAdmits2160x1440At60`).
- **Final APK SHA-256**: `fd1bcfe293da06332a20ac979fd6ac4a2be9cd71b489536ee751f5d314dddeb7` (`uxv2-02-B2-fd1bcfe2.apk`).

## Live Extend Receipts (TCL `9469X`, Win11 `26100.6584`, All Restored `status=0`, `mGroup null`)

| Run ID (`trace` SHA) | Mode / Test | Win11 `EnumDisplaySettingsExW` | M4 Selected & SPS | Active FPS (`span_s`) | `pes->codec` p50 / p95 (ms) | `decode_dwell` p50 / p95 (ms) | `present_dwell` p50 / p95 (ms) | Drops / Notes |
|---|---|---|---|---:|---:|---:|---:|---|
| **`af99382a`** (`9a44c4b2`) | **`2160x1440@60`** 45 s (`workload_v1`, earlier APK `7ebc169d`) | `2160x1440@60`, `1920x1280@60`, `1920x1200@60`, `1440x900@60` (**0 `@30`**) | MS bitmap `000000000010`, **`2160x1440@60`** (**0 mismatch**), `profile=100/L51`, advertised `max_bitrate=40M` | **`57.232`** (`50.92s`) | `3.362 / 5.254` | `20.759 / 24.476` | `4.054 / 8.886` | Source: 2,699 rendered, 0 dropped. Receiver: 3,173 codec inputs, 3,172 Surface callbacks, no recorded drop reasons; 0 wire gaps ≥80 ms. |
| **`5040b252`** (`f0cfe4a6`) | **`1920x1200@60`** 45 s (`fd1bcfe2`) | All 4 `@60` modes (**0 `@30`**) | **`1920x1200@60`** (**0 mismatch**), `wfd2` `01 04 0040`, `profile=100/L51`, advertised `max_bitrate=40M` | **`58.564`** (`49.83s`) | `3.376 / 5.527` | `18.233 / 22.508` | `4.123 / 8.936` | Source: 2,699 rendered, 0 dropped. Receiver: 4 active-window burst suppressions; 27 wire gaps ≥80 ms (median duration `124.180 ms`; median onset spacing `308.662 ms`). Cause `UNKNOWN` (#101). |
| **`cbd48150`** (`latency_report`) | **`2160x1440@60`** UIBC RTT (`fd1bcfe2`) | `\\.\DISPLAY67` (`1080x720` @ 200% DPI = `2160x1440`) | `2160x1440@60`, **`14/14` `WM_POINTERDOWN`** | `15/15` gestures | — | `rx 0->6`: `75.619 ms` | UIBC **`2.011 / 8.369`** | Single-clock **`uibc_rtt` p50 `187.297 ms`** (`min 164.471 ms`) |

## Recommendation & Limits

- Keep **`1920x1200@60`** as the default. **`2160x1440@60`** is an optional higher-resolution mode (+35% pixels; `729k MB/s` against the TCL's `864k MB/s` AVC limit). The earlier 2160 workload and final 2160 input probe establish negotiation and input delivery on this host, not identical performance across builds.
- `40000000` is the advertised ceiling, not measured throughput. These are 60 Hz modes, not evidence of support above 60 Hz. There was no single-variable A-B-B-A for a performance gain. `displayed_pixels_verified=false`; software timings do not measure panel photons.
