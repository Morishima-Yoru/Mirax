# UX-Improve 05 (#87): Autonomous Cast Input Enablement & Single-Clock UIBC RTT (2026-12-02)

Spec `#77`, Ticket `#87` (P3). First autonomous Windows 11 Cast input-permission enablement + verified Extend-display `WM_POINTERDOWN` delivery + single-clock Android `CLOCK_MONOTONIC` `uibc_rtt` measurement.

## Mechanism (`tools/bench/cast_enable_input.ps1` + `tools/bench/latency_probe.py`)

- **MDM policy check (read-only)**: `HKLM:\SOFTWARE\Microsoft\PolicyManager\default\WirelessDisplay\AllowUserInputFromWirelessDisplayReceiver` `value = 1` (not policy-blocked).
- **Win11 24H2 UI discovery**: Opening `Win+K` (`ms-settings-connectabledevices:devicediscovery`) shows the connected `9469X` card collapsed (`已連線 - 延伸`). Clicking taskbar `SystemTrayIcon` `"無線顯示器 投射到 9469X"` opens the connected `ControlCenterWindow` flyout exposing `[ ] 允許來自此裝置上的滑鼠、鍵盤及其他輸入`.
- **Idempotent OCR + accent-pixel verification**: `cast_enable_input.ps1` strips spaces in WinRT CJK OCR (`Test-OcrInputLine`), samples saturated Windows accent pixels in the checkbox square left of the label (`Count-CheckboxAccentPixels`: `0` when unchecked, `360–816` when checked), skips clicking if already `On` (`>= 40`), clicks label center if `Off`, verifies `accentAfter >= 40` (`cast_pane-after.png`), and dismisses with `Esc`.
- **Offline gates**: `cast_enable_input.ps1 -SelfTest` OK, `test_latency_probe.py` 16/16 OK, `flake8` clean.

## Live Receipts (APK `6a588cae`, Extend `1920x1200@60`, TCL `9469X`, All Restored `status=0`)

| Run ID | Cast Input Result | Extend Target & Win `WM_POINTERDOWN` | **`uibc_rtt` `input->surface` p50 / min / p95 (ms, single clock)** | `input->first_rtp` p50 (ms) | `rx_stage0_to_6` (UIBC) p50 / p95 (ms) | `present_dwell` (UIBC) p50 / p95 (ms) | Source Wire Regime |
|---|---|---|---|---|---|---|---|
| **`mirax_smoke_71f547f34dacb5dedd40cc090bc9e7be`** (clean) | `OcrClick`, `Off->On`, accent `0 -> 816`, `rc=0` | `\\.\DISPLAY59` (`x=1920,y=0`, `!Primary`), **`14/14` `msg=582`** | **`134.038` / `121.376` / `208.585`** (`14` samples, `anchor=-1.062 ms`) | **`76.935`** (`min 64.946`) | **`56.880` / `60.290`** | **`2.550` / `7.105`** | Normal (`9` scan gaps, med `100.0 ms`, `317 ms` period) |
| `mirax_smoke_1967b8eda77242f68947af9956318d59` | `OcrClick`, visual `[✓]` in `cast_pane-after.png`, `rc=0` | `\\.\DISPLAY59` (`x=-1920,y=0`, `!Primary`), **`14/14` `msg=582`** | `358.760` / `120.675` / `794.702` (`15` samples) | `211.570` (`min 66.374`) | **`56.088`** / `606.826` | **`2.056` / `8.597`** | Win 1Hz burst (`27` gaps, med `557.0 ms`, `998 ms` period) |
| `mirax_smoke_145195a5a72d3b169de9ea00f669a082` | `OcrClick`, `Off->On`, accent `0 -> 360`, `rc=0` | `\\.\DISPLAY60` (`x=-1920,y=0`, `!Primary`), **`14/14` `msg=582`** | `275.151` / `113.571` / `644.953` (`14` samples) | `160.877` (`min 50.759`) | **`55.659`** / `594.193` | **`1.911` / `5.011`** | Win 1Hz burst (`30` gaps, med `552.2 ms`, `999 ms` period) |

## Key Findings

1. **UIBC works reliably across both Extend sides (`x=+1920` and `x=-1920`)**: Every tap on TCL `PictureActivity` hit the fullscreen non-primary Miracast display (`14/14` `WM_POINTERDOWN`, `msg=582`), with zero coordinate offset mismatch.
2. **Clean single-clock `uibc_rtt` baseline established (`71f547f3`)**: **p50 `134.038 ms`** (`min 121.376 ms`), decomposing cleanly into **`76.935 ms`** uplink+Win+encode+Wi-Fi (`input -> first_rtp`) + **`56.880 ms`** Android receiver `0→6` (`present_dwell` p50 only **`1.91–2.55 ms`** after `#80` P1!).
3. **1 Hz High-latency burst impact quantified**: When Windows enters 1 Hz burst pacing (`552–557 ms` RTP gaps every `~998 ms`), `uibc_rtt` p50 jumps from `134 ms` to `275–359 ms` while Android `0→6` stays `55.7–56.1 ms`.
4. **Limits**: `displayed_pixels_verified=false` (physical panel photon `N/A`); accent-pixel idempotency assumes default colored Windows accent theme (greyscale/monochrome custom theme would need UIA fallback).
