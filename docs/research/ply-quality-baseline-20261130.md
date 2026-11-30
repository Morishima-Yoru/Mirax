# Round 2 Item 5: Picture-Quality Baseline, Record Only (2026-11-30)

## Scope & Method

- Record only. No tuning, no product change, no new observation point.
- Per run one table + limits row. res/fps/bitrate/profile from logcat only:
  `report.json` has no such fields, `pes_size_bytes samples=0` in all windows,
  runtime bitrate from logcat `stats` lines only.
- Numbers copied verbatim from `report.json`/logcat. No hand-derived main metric.
  `UNKNOWN` is not `PASS`.
- Frozen material video-layer observation (text, fine lines, color text, fast
  motion, freeze per `acceptance.md:54`): absent in these three windows.
- Panel photon: `N/A` (`displayed_pixels_verified=false` in all runs).
- UIBC RTT: `N/A` (no RTT leg measured in these windows).
- S Pen: none (zero-manual environment, no stylus input).
- Pre-auth boundary (`kickoff-decisions.md:26,27,29`): this item changes no
  fallback/advertisement behavior, so 003/009 confirmations are `N/A`, not triggered.

## Run A3 `1af6d56f95f6c1ae21b88ee197d0bbc4` (APK `7c2b925a…707`, 45 s)

- Receipt dir: `C:/Users/User/AppData/Local/Temp/opencode/mirax/mirax_smoke_1af6d56f95f6c1ae21b88ee197d0bbc4`
- Label `round2-ply005-A3-45s` (`report.json:2`), APK SHA-256
  `7c2b925a229ba81debbceef02ab682ac37270db08caa4008078c5f19c727c707` (`:4`)

| Field | Value | Source |
|---|---|---|
| preferred | `1440x2200@60` (`modes=4`) | `logcat.txt:7` |
| offer cap | `bitrate=20000kbps microsoft_max_bitrate=20000000` | `logcat.txt:7` |
| M3 | `GET_PARAMETER wfd_video_formats …` | `logcat.txt:14` |
| M3 reply | `preferred 1440x2200@60` | `logcat.txt:16` |
| M4-selected | `source selected 1440x900@60 (mismatch: preferred 1440x2200@60)` | `logcat.txt:22` |
| decoder-size | `size=1440x900@60` (all stats lines) | `logcat.txt:41,72–219` |
| SPS | `profile_idc=100 level_idc=51` | `logcat.txt:66-67` |
| decoder component | `c2.mtk.avc.decoder`, `hardware=true`, `source=capability`, `supported=true`, `performancePoint=true`, `lowLatencyKeysAccepted=vendor`, `vendorEffect=unknown` | `logcat.txt:38-40` |
| runtime bitrate_kbps series | 0 (awaitIdr, `:41`), then 1714, 2333, 3513, 4304, 5291, 6007, 6606, 7074, 7429, 7495, 7334, 7468, 7638, 7744, 7751, 7857, 7979, 7952, 7883, 8004, 8074, 7970, 7860, 7685, 7759, 7726, 7500, 7526, 7644, 7662, 7608, 7629, 7659, 7758, 7635, 7623, 7636, 7496, 7464, 7538, 7601, 7622, 7698, 7754, 7857, 7881, 7088 (last `:219`) | `logcat.txt:72–219` |
| source | `rendered=2691 dropped=6 corrupted=0 playback_ms=45085 is_ended=true target_bounds=0,0,1440x900` | `report.json:10-18` |
| render | `frames=2685 span_s=54.841 fps=48.941`; interval p50 `17.545` p95 `31.896` p99 `40.096` max `753.75` mean `20.433`, over_16_67 `1453`, over_26 `434` | `report.json:56-68` |
| decode dwell | samples `2688`, p50 `15.647` p95 `19.581` max `42.194` | `report.json:69-74` |
| present dwell | samples `2685`, p50 `4.946` p95 `10.165` | `report.json:75-79` |
| drops | `invalid_config=6`, `burst_suppressed=3` | `report.json:31-34,80` |
| queue | `max_queue_depth=1` | `report.json:81` |
| PES size | `samples=0`, p50/p95/max `null` (unmeasured) | `report.json:82-87` |
| PES pts delta | samples `2693`, p50 `16.667` p95 `31.678` max `750.0` | `report.json:88-93` |
| RTP | `packets=37794 missing=0 reordered=0 duplicate=0` | `report.json:94-99` |
| PES->codec | joined `2688` unmatched `0`, first `105.859 ms`, median `3.739` p95 `8.651` max `14.85` over100 `0` | `report.json:39,45-52` |
| callback+displayed | `callback_zero_timestamps=0`, `callback_clock_equals_pts_scaled=0`, `callback_timebase_verified=true`, `displayed_pixels_verified=false` | `report.json:36-37,53-54` |
| limits row | photon `N/A`; frozen-material video layer `UNKNOWN`; touch/audio `UNKNOWN`; `1920x1200@60` absent; 30 Hz forbidden as baseline; `pes_size` unmeasured; observation `54.981 s` | `report.json:38,53` |

- Hitch/gap (verbatim, no verdict): `present hitch gap_ms=154` (`:75`),
  `gap_ms=114` (`:82`), `gap_ms=105` (`:217`); `RTP gap_ms=101/91/90/103`
  (`:74,81,216,221`); overflow `0`, FATAL `0`.

## Run A2 `3e3b07946d3b9acd45ec99b4e66209c4` (APK `7c2b925a…707`, 45 s, second window)

- Receipt dir: `C:/Users/User/AppData/Local/Temp/opencode/mirax/mirax_smoke_3e3b07946d3b9acd45ec99b4e66209c4`
- Label `round2-ply005-A2-45s` (`report.json:2`), APK SHA-256 identical to A3 (`:4`)

| Field | Value | Source |
|---|---|---|
| preferred | `1440x2200@60` (`modes=4`) | `logcat.txt:7` |
| offer cap | `bitrate=20000kbps microsoft_max_bitrate=20000000` | `logcat.txt:7` |
| M3 | `GET_PARAMETER wfd_video_formats …` | `logcat.txt:14` |
| M3 reply | `preferred 1440x2200@60` | `logcat.txt:16` |
| M4-selected | `source selected 1440x900@60 (mismatch: preferred 1440x2200@60)` | `logcat.txt:22` |
| decoder-size | `size=1440x900@60` (all stats lines) | `logcat.txt:41,72–220` |
| SPS | `profile_idc=100 level_idc=51` | `logcat.txt:66-67` |
| decoder component | `c2.mtk.avc.decoder`, `hardware=true`, `source=capability`, `supported=true`, `performancePoint=true`, `lowLatencyKeysAccepted=vendor`, `vendorEffect=unknown` | `logcat.txt:38-40` |
| runtime bitrate_kbps series | 0 (awaitIdr, `:41`), then 2289, 3255, 4312, 5366, 6316, 6847, 7254, 7606, 7565, 7696, 7615, 7716, 7903, 7854, 7812, 7888, 8044, 8078, 8081, 7833, 7777, 7771, 7718, 7939, 8086, 7802, 7673, 7713, 7784, 7619, 7444, 7675, 8032, 8127, 8093, 8166, 8297, 8146, 7857, 7913, 7921, 7957, 8078, 8296, 8497, 8449, 7377 (last `:220`) | `logcat.txt:72–220` |
| source | `rendered=2699 dropped=0 corrupted=0 playback_ms=45021 is_ended=true target_bounds=0,0,1440x900` | `report.json:10-18` |
| render | `frames=2802 span_s=54.274 fps=51.609`; interval p50 `16.868` p95 `31.818` p99 `40.432` max `742.237` mean `19.377`, over_16_67 `1440`, over_26 `386` | `report.json:56-68` |
| decode dwell | samples `2808`, p50 `15.478` p95 `19.444` max `47.412` | `report.json:69-74` |
| present dwell | samples `2802`, p50 `4.724` p95 `9.997` | `report.json:75-79` |
| drops | `invalid_config=8`, `burst_suppressed=6` | `report.json:31-34,80` |
| queue | `max_queue_depth=1` | `report.json:81` |
| PES size | `samples=0`, p50/p95/max `null` (unmeasured) | `report.json:82-87` |
| PES pts delta | samples `2815`, p50 `16.667` p95 `31.289` max `733.333` | `report.json:88-93` |
| RTP | `packets=39594 missing=0 reordered=0 duplicate=0` | `report.json:94-99` |
| PES->codec | joined `2808` unmatched `0`, first `163.068 ms`, median `3.674` p95 `8.644` max `24.221` over100 `0` | `report.json:39,45-52` |
| callback+displayed | `callback_zero_timestamps=0`, `callback_clock_equals_pts_scaled=0`, `callback_timebase_verified=true`, `displayed_pixels_verified=false` | `report.json:36-37,53-54` |
| limits row | photon `N/A`; frozen-material video layer `UNKNOWN`; touch/audio `UNKNOWN`; `1920x1200@60` absent; 30 Hz forbidden as baseline; `pes_size` unmeasured; observation `54.916 s` | `report.json:38,53` |

- Hitch/gap (verbatim, no verdict): `present hitch gap_ms=104/97/82/486`
  (`:74,167,216,221`); `RTP gap_ms=80/86/108/108` (`:73,166,218,219`);
  overflow `0`, FATAL `0`.

## Run `35f1952fea5bde56c14bab8b92515769` (APK `5636ff35…84dc`, 10 min, old-APK long-stable only)

- Receipt dir: `C:/Users/User/AppData/Local/Temp/opencode/mirax/mirax_smoke_35f1952fea5bde56c14bab8b92515769`
- Label `prewarm-B-10min-1440x900` (`report.json:2`), APK SHA-256
  `5636ff35fde26d172ab922e2ff1205bb43a28bf252ad647cdf076487071f84dc` (`:4`)
- Handshake: logcat covers only the last 94 s (`logcat.txt` 307 lines,
  21:30:32-21:32:06); M1/M2/M4/selected/decoder/SPS absent (tail only).
  M3 keepalive `CSeq15-16` + `microsoft_max_bitrate:20000000`
  (`logcat.txt:56,58-59,215,217-218`). Preferred/M3-initial/M4/SPS/decoder
  component: `UNKNOWN` for this run, not reused from A2/A3.

| Field | Value | Source |
|---|---|---|
| preferred | `UNKNOWN` (initial handshake not captured) | `logcat.txt` tail only |
| offer cap | `microsoft_max_bitrate=20000000` (M3 keepalive) | `logcat.txt:58,217` |
| M4-selected | `UNKNOWN` (not captured) | — |
| decoder-size | `size=1440x900@60` x94 stats lines | `logcat.txt:4–307` |
| SPS | `UNKNOWN` (not captured) | — |
| decoder component | `UNKNOWN` (not captured) | — |
| runtime bitrate_kbps | first `:4` 8055; max 8942 (`:75`); last-1 `:302` 7733; last `:307` 6217 (fps=47, drain tail) | `logcat.txt:4–307` |
| source After (last loop only) | `rendered=2699 dropped=0 corrupted=0 playback_ms=630832 is_ended=true target_bounds=0,0,1440x900` | `report.json:10-18` |
| render | `frames=35535 span_s=630.943 fps=56.319`; interval p50 `16.724` p95 `31.065` p99 `38.477` max `165.796` mean `17.756`, over_16_67 `17877`, over_26 `4742` | `report.json:56-68` |
| decode dwell | samples `35596`, p50 `15.472` p95 `19.539` max `60.25` | `report.json:69-74` |
| present dwell | samples `35535`, p50 `4.548` p95 `9.381` | `report.json:75-79` |
| drops | `invalid_config=19`, `burst_suppressed=61` | `report.json:31-34,80` |
| queue | `max_queue_depth=1` | `report.json:81` |
| PES size | `samples=0`, p50/p95/max `null` (unmeasured) | `report.json:82-87` |
| PES pts delta | samples `35614`, p50 `16.667` p95 `28.978` max `83.333` | `report.json:88-93` |
| RTP | `packets=526901 missing=0 reordered=0 duplicate=0` | `report.json:94-99` |
| PES->codec | joined `35596` unmatched `0`, first `370.001 ms`, median `3.726` p95 `8.569` max `23.902` over100 `0` | `report.json:39,45-52` |
| callback+displayed | `callback_zero_timestamps=0`, `callback_clock_equals_pts_scaled=0`, `callback_timebase_verified=true`, `displayed_pixels_verified=false` | `report.json:36-37,53-54` |
| limits row | photon `N/A`; frozen-material video layer `UNKNOWN`; touch/audio `UNKNOWN`; 10-min PASS binds old `5636ff35` only, not current `7c2b925a`; `1920x1200@60` absent; source After = last loop only; observation `639.465 s` | `report.json:38,53` |

- Hitch/gap (verbatim, no verdict): `present hitch gap_ms=115/155`
  (`:36,300`); `RTP gap_ms=93/108/109/109/108/108` (`:35,299,303-306`);
  overflow `0`, FATAL `0`.

## Verdict

**Item 5: recorded, no tuning.** Negotiated res/bitrate/profile re-recorded on
current APK `7c2b925a` (two 45 s windows A2+A3, identical handshake values:
`1440x900@60` selected with explicit mismatch, SPS `100/51`,
`c2.mtk.avc.decoder` hw, offer cap `20000000`, runtime bitrate 1714→8074 A3 /
2289→8497 A2 kbps after ramp). `35f1` long-stable PASS stays bound to old
`5636ff35` and does not transfer to `7c2b925a`. Video-layer/touch/audio/S Pen
quality remains `UNKNOWN → blocked`; photon `N/A`; UIBC RTT `N/A`. No AC ticked.
