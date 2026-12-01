# UX-Improve 06 (#88): High-Refresh & 120 Hz Capability Ceiling Probe (2026-12-02)

Spec `#77`, Ticket `#88`. Controlled Extend-mode probe of the real `>60 Hz` / `120 Hz` ceiling on **Windows 11 24H2 (`MSMiracastSource/10.00.26100.6584`) + Intel HD Graphics 620 + TCL `9469X`** (120 Hz display panel; `c2.mtk.avc.decoder` hardware AVC limit `864,000 MB/s`).

## Verdict

- **Windows 11 24H2 Build `26100.6584` Miracast source is hard-capped at `60 Hz`** (`not-feasible` for `>60 Hz` streaming on this host build; zero product changes retained, experimental EDID/diagnostic edits reverted cleanly, TCL restored to accepted P1 APK `6a588cae`).
- **`1440x2200@120` / `2200x1440@120` (`1,490,400 MB/s`) is blocked simultaneously at three verified layers** (WFD/MS-WFDPE protocol & Win11 `26100.6584` source, H.264 Level 5.1 `983,040 MB/s`, and TCL `c2.mtk.avc.decoder` `864,000 MB/s`); per Phase-2 gating rules, no over-budget probe or `H264Level51` relaxation was executed.

## Protocol & Wire Findings

1. **Primary-source WFD R2.1 & MS-WFDPE limits**:
   - **WF-DTS 2.1 §5.4.1.1–3 (Tables 71–73, `wfd_video_formats` / `wfd2_video_formats`)**: all 48-bit CEA, VESA, and HH resolution bitmaps cap at `p60`; zero `>60 Hz` bits exist.
   - **MS-WFDPE §2.7.1.2 (`microsoft_video_formats`)**: 48-bit mask bits `0..20` cover 7 Surface 3:2 resolutions (`1920x1280`..`4500x3000`) at `p30 / p60 / p24` only; zero `>60 Hz` or `16:10` modes.
   - **MS-WFDPE §2.7.1.3 & Appendix A `<12>` (`microsoft_custom_video_formats`)**: only parameter syntactically able to express literal `width height refresh-rate` above 60 Hz (e.g., `0500 02D0 0078` for `1280x720@120`), gated to Win11 servicing updates (`KB5120998` / `KB5120996`); spec defines syntax only and makes no claim of Windows source `>60 Hz` encoding.
2. **Direct RTSP M3 wire observation on `MSMiracastSource/10.00.26100.6584`**:
   - Exact `microsoft_*` keys requested in M3 `GET_PARAMETER` (identical across all 4 runs): `microsoft_latency_management_capability`, `microsoft_format_change_capability`, `microsoft_diagnostics_capability`, `microsoft_cursor`, `microsoft_rtcp_capability`, `microsoft_video_formats`, `microsoft_max_bitrate`, `microsoft_multiscreen_projection`, `microsoft_audio_mute`, `microsoft_color_space_conversion`.
   - **`microsoft_custom_video_formats` was NOT requested** by `26100.6584`.
   - Even when Mirax unsolicitedly sent `microsoft_custom_video_formats: 0500 02D0 0078, 05A0 0384 0078, 0690 041A 0078, 0780 04B0 005A, 0898 05A0 003C, 0898 05A0 001E` **and** relaxed `wfd_display_edid` DTD + Range Limits (`V_max=90..120 Hz`, `H_max=120..133 kHz`, `pclk_max=270 MHz`), Windows 11 intersected the EDID preferred resolution strictly against the standard `<=60 Hz` WFD bitmap and exposed **zero** custom or `>60 Hz` modes in `EnumDisplaySettingsExW`.

## Phase 1 Live Receipts (In-Budget `<= 864,000 MB/s` & Level 5.1)

Experimental probe APK `29b01177129c1b3459efc254400dacdcb9e72283b391c177116d7d76500998b0` (dynamic `WfdEdid.putRange` + M3 diagnostic notes; reverted post-probe). All 4 runs passed `powercfg` AC `0x0 x3`, `complete`, `errors=[]`, `rc=0`, `FIN`, topology `restore status=0`, P2P `mGroup null`, `displayed_pixels_verified=false`.

| Advertised Preferred Mode (MB/s vs 864k cap) | EDID DTD / Range Limits Sent | Run ID (`trace.csv` SHA-256) | Win11 `EnumDisplaySettingsExW` (`>60 Hz` count) | M4 Selected (Init → Extend) | TCL Active-Window FPS (`pes_fps`) | TCL `pes->codec` p50 / p95 (ms) | TCL `decode_dwell` p50 / p95 (ms) | TCL `present_dwell` p50 / p95 (ms) |
|---|---|---|---:|---|---:|---:|---:|---:|
| **`1280x720@120`** (`432,000`, 50.0%; TCL perf-point=120) | `1280x720@120` (`pclk 133.4 MHz`, `V<=120 Hz`) | `mirax_smoke_5bb01b052007e416bb61f2bf05ec0c33` (`53084f8b`) | 7 std modes (`<=60 Hz`); **`0`** | `1440x900@60` → **`1280x720@60`** | **`59.363`** (`59.344`, `50.89s`) | `3.423 / 5.586` | `13.600 / 17.376` | `4.511 / 9.121` |
| **`1440x900@120`** (`615,600`, 71.3%) | `1440x900@120` (`pclk 182.8 MHz`, `V<=120 Hz`) | `mirax_smoke_29457c77b6e81957d22e2cd7854596f6` (`8972bcf4`) | 7 std modes (`<=60 Hz`); **`0`** | **`1440x900@60`** | **`58.897`** (`58.877`, `50.61s`) | `3.477 / 5.533` | `14.667 / 18.268` | `4.635 / 8.610` |
| **`1680x1050@120`** (`831,600`, 96.3%) | `1680x1050@120` (`pclk 243.3 MHz`, `V<=120 Hz`, `H<=133 kHz`) | `mirax_smoke_13ea3ff38d487472b27672fe9fcc057d` (`cf3a633d`) | 7 std modes (`<=60 Hz`); **`0`** | `1440x900@60` → **`1680x1050@30`**\* | Whole `28.105` (pre-switch 1.83s `55.131`) | `4.196 / 6.035` | `15.036 / 19.975` | `4.912 / 9.010` |
| **`1920x1200@90`** (`810,000`, 93.8%) | `1920x1200@90` (`pclk 234.4 MHz`, `V<=90 Hz`) | `mirax_smoke_8eeb6d66f5ad7b560916fdc94d81f82d` (`13dd0a35`) | 7 std modes (`<=60 Hz`); **`0`** | `1440x900@60` → **`1920x1200@60`** | **`58.787`** (`58.787`, `51.90s`) | `3.494 / 5.535` | `18.668 / 24.038` | `4.307 / 11.099` |

\* In `13ea3ff3`, `1680x1050@60` was intentionally unchecked while `touch_enabled=true` auto-added standard VESA `1680x1050@30`. Windows matched the EDID `1680x1050` resolution strictly against the standard bitmap and dropped to `30 Hz`, proving `1680x1050@120` in both EDID and `microsoft_custom_video_formats` was ignored.

## Phase 2 Analysis: Why `1440x2200@120` / `2200x1440@120` Cannot Work

Macroblock math: `ceil(2200/16) * ceil(1440/16) = 138 * 90 = 12,420 MB/frame` → `@60 Hz = 745,200 MB/s`, **`@120 Hz = 1,490,400 MB/s`**.

| Stack Layer | Limit / Observed Behavior | `2200x1440@60` (`745,200 MB/s`) | `2200x1440@120` / `1440x2200@120` (`1,490,400 MB/s`) |
|---|---|---|---|
| **1. WFD / MS-WFDPE & Win11 `26100.6584` Source** | Standard WFD/WFD2/MS bitmaps `<=60 Hz` and lack `2200x1440`; Build `26100.6584` never queries `microsoft_custom_video_formats` and ignores EDID `>60 Hz` | **Blocked on `26100.6584`** (not enumerated; requires servicing update with custom formats) | **HARD BLOCK #1** (not queried/parsed; source capped at 60 Hz) |
| **2. H.264 Codec Level (`H264Level51.kt`, WFD `level=0x40`)** | Level 5.1 max **`983,040 MB/s`** (Level 5.2 = `2,073,600 MB/s`) | Fits (`75.8%`) | **HARD BLOCK #2** (`1.52×` over Level 5.1; rejected by `H264Level51.kt`) |
| **3. Host GPU / Encoder (`Intel HD Graphics 620`)** | Kaby Lake Quick Sync AVC | Unexercised for `2200x1440` (blocked at Layer 1) | **Unexercised / N/A** (unreachable past Layer 1 on `26100.6584`) |
| **4. TCL `9469X` Hardware AVC Decoder (`c2.mtk.avc.decoder`)** | `/vendor/etc/media_codecs_c2.xml:141-156`: **`blocks-per-second 16..864,000 MB/s`** (`720p@120`, `1080p@60`, `1440p@30`) | Fits (`86.3%`) | **HARD BLOCK #3** (`1.725×` over hardware AVC cap; physical max at `2200x1440` is `69 Hz`) |

Note: Even though TCL `9469X`'s display panel runs at 120 Hz (`mode 1`, landscape default), our `#80` panel-120Hz sub-experiment already proved that forcing panel 120 Hz on a 60 Hz Miracast stream yields no latency or smoothness improvement (`performance-not-accepted`, reverted).

## Rollback & Cleanliness Verification

- Reverted experimental `WfdEdid.kt` and `SinkConnectionController.kt` (`git diff` empty; zero product code modified for `#88`).
- Re-installed accepted P1 APK `6a588cae3cdde54233586c6179db0b5c440f930c37ed3c25fc6f6abfd9ef6286` on TCL `9469X` (`FILFVGGQGAF6WSSW`), verified `pm path` + `sha256sum`, restored `1920x1200@60` Extend prefs, `mGroup null`, `adb reverse --list` empty, sentinel absent.
- Practical ceiling on this hardware + OS pair: **`1920x1200@60` in Extend mode** (`58.8–59.2` active FPS, `0` mode mismatch, `c2.mtk.avc.decoder` `51.8%` of `864k MB/s` cap).
