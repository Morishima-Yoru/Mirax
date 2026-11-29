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
