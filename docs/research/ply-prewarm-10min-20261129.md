# Prewarm 10-min verdict (2026-11-29)

A = `3d35d598…`, B = `5636ff35…`. Workload `workload_v1.mp4` x14, TCL `9469X`.

## Stall comparison (trace.csv, stage 6 = surface_rendered)

| Run | APK | video first/last s | pkt last s | gap | src last-loop | rtp missing |
|-----|-----|-------------------|-----------|-----|---------------|-------------|
| B1 `ad87e4ae…` | B | 0.2 / 295.4 | 641.2 | none, video stops, 9pps audio-only continues | 2652/27/0 | 36 |
| A `0b18cab9…` | A | 0.6 / 338.2 | 338.2 | none, all stops | 1007/23/0 | 0 |
| B2 `667d7e1b…` | B | 0.3 / 529.8 | 529.8 | 177.1s gap at 300.7s, then recovered | 2699/0/0 | 0 |

B2 30s buckets: full video to 270s, 300s bucket 5 PES only, 330-420s packet-only ~275/30s, 450s 134 PES resumes, 480s full.
B2 logcat `mirax_smoke_667d7e1b63d4fe348678817f1e0d34f2/logcat.txt:179+`: `RTP gap_ms au_since=0` + `fps=0` from 15:30:26. `Audio queue overflow` 0, `RTP gap` 795.
B1 logcat: `MiraxAudio queue overflow` from 15:02:31, `au_since=0` from 15:02:25. A: 0 overflow, 29 `present hitch`.

## Source stat caveat

`play_workload.ps1` reads MF `Rendered/Dropped/Corrupted` Before once + After once; each loop does `SetCurrentTime(0)` which resets MF stats. After = last loop only, not 14-loop total. Proof: all three 10-min runs After Rendered 1007-2699, far below 14x2700. So B2 2699/0/0 = last loop perfect, first 0-dropped last-loop; not full-run total.

## Quality during video-active windows

B2: `first_pes_to_first_codec_input_ms` 176.148, `over_100_ms` 0, `max_queue_depth` 1, `invalid_config` 10, `burst_suppressed` 64, decode p50 19.562, `callback_timebase_verified` true, `displayed_pixels_verified` false. Render fps 37.123 skewed by 177s gap (max interval 177069.189ms).

## Verdict

10-min FAILED: 0/3 continuous video. Not B-specific: A + B both stall ~5min (295s/338s/300s), B2 recovers without reset → source/host/link stall, receiver survives. Per `acceptance.md`, long-run failure blocks final integration only; A-B-B-A startup gain stands. No new B regression.

Update (user, 2026-11-29 PM): stall cause = source host display sleep/standby at ~5 min; user disabled it on the source. All three runs also used the host native resolution instead of tablet-fit 1920x1200@60 (deviation). Verdict above is environmental; 10-min must be rerun with sleep off and host at 1920x1200@60.

## c0b4 abort (2026-11-29 19:32, not counted)

Run `c0b4a4957cebeba3eb867d7391ff1e50` label `prewarm-B-10min-1440x900`, cancelled mid-play. Runner `sh_22713bc2b001332hwGXSKRfK5H.out:1-15` ends at FIN promoted, no play rc/metrics. Run dir 8 files only (logcat/ui/window/wifip2p post-abort+cleanup, prefs), no source.json/report.json/trace.csv/summary.json. Raw trace `%TEMP%/opencode/trace_c0b4a4957cebeba3eb867d7391ff1e50.csv` 40611298 B sha `355de38b…`, rows 485028, pkt span 553.887 s, stage6 video 0.325-553.908 s n=30697, render p50 15.738 p99 49.743 max 1606.073 ms (gap @485.755-487.361 s), over100 85 over1000 1, RTP 300340 wrap-aware missing/dup/reorder 0. Logcat-post-abort 2926 lines 20:02:25-20:11:05: `size=1440x900@60` x520, `2560x1080` x0, M3 GET_PARAMETER x10 (CSeq26-35 ~50 s), M1/M2/M4-M7/SET/wfd/ANNOUNCE/PLAY/TEARDOWN 0, RTP gap 2295, overflow 0, hitch 9 (~60 s), FATAL 0. Window mismatch: trace 19:32-19:42 session (1,1) vs logcat 20:02-20:11 connection=2/gen=4, cannot mix. Q1 host@start disputed (pre-run CURRENT 1440x900@60 vs 19:37 SCREEN1 2560x1080 + a.png 2560x1080). Q2 code fullscreen stands (borderless TopMost Bounds) but runtime not proven (designer `ses_dd89b2649ffee8hYBQ1D5OXkvp`: a looks fullscreen not exclusive, b taskbar visible FG not player, c idle). Q3 prefs checked {1440x900@60,@30} + decoder 1440x900@60 consistent, initial handshake not captured (M3 keepalive only). Abort, no verdict.

## Rerun 35f1 PASS (2026-11-29 21:21, qualifying run)

Run `35f1952fea5bde56c14bab8b92515769` label `prewarm-B-10min-1440x900`. Host 1440x900@60 (pre-run PrimaryScreen `1440x900 at 0,0`, `TargetBounds 0,0,1440x900`, decoder `size=1440x900@60` x94). Negotiated WFD: decoder-reported 1440x900@60; prefs checked {1440x900@60,@30}, preferred 1440x2200@60 not selected; logcat 307 lines 21:30:32-21:32:06 (last 94 s only) has M3 keepalive x2 (CSeq15-16) + 200 OK `microsoft_max_bitrate:20000000`, M1/M2/M4/SET/wfd/ANNOUNCE/PLAY/TEARDOWN 0, initial negotiation not captured.

| Check | Value |
|---|---|
| status/errors/play_rc/loops | complete / [] / 0 / 14/14, IsEnded true, PlaybackMilliseconds 630832 |
| source After (last loop) | 2699/0/0 |
| trace sha | `6daee0580d2dd4cf609e58b8eb64f49d1d91dd427b3546c6b73b8668a09b655d`, 62363095 B, 740454 events |
| packet observation | 639.465 s; render 35535 frames span 630.943 s fps 56.319, interval p50 16.724 p95 31.065 p99 38.477 max 165.796 ms |
| PES->codec | joined 35596 unmatched 0, first 370.001 ms, median 3.726 p95 8.569 max 23.902 over100 0 |
| drops | invalid_config 19 (PES 0-18 startup), burst_suppressed 61, max_queue_depth 1 |
| decode/present dwell | decode p50 15.472 p95 19.539 max 60.25; present p50 4.548 p95 9.381 |
| RTP | 526901 packets missing/dup/reorder 0 |
| logcat | hitch 2 (115/155 ms), RTP gap 6, overflow 0, FATAL/AndroidRuntime 0, crash 0, codec reset 0 |
| timebase | callback_timebase_verified true, displayed_pixels_verified false |
| startup_milestones | null x3 (prewarm completed first, same as A-B-B-A B runs) |
| prefs/p2p | prefs_unchanged true, p2p_post group_formed false mgroup_null true |

Deviations: host 1440x900@60 not 1920x1200@60 (host lacks 1920x1200@60, 30 Hz forbidden, user waived restore, agent did not change topology); runner `-t 1` dead (TCL now transport_id 5) -> `-s FILFVGGQGAF6WSSW` with `MIRAX_TRANSPORT` override, backup `run_live_trial.py.bak-20261129-transport`, sha `c1863f72…` -> `1317a7cc…`; P2P curState `P2pDisabledState` (20:37 IDLE_SHUTDOWN) but groupFormed false/mGroup null holds; source After = last loop only per caveat; c0b4 abort not counted toward run-once.

Verdict: PASS. complete+FIN, continuous video 631 s, no stall, no codec reset, no crash. Round-1 closed, B stays in product.

Evidence: `mirax_smoke_35f1952fea5bde56c14bab8b92515769/{summary.json,report.json,source.json,logcat.txt,trace.csv}`, runner `sh_227774825001EL7j0pGoiBhNcI.out`, workload `playback-7cb7fadf/tcl-source-hwnd-ffa80746-01/web/workload_v1.mp4` sha `aef846da…`, APK `5636ff35…84dc`, powercfg AC 0x0 x3.
