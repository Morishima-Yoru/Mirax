"""Summarize a completed numeric device run without inventing pixel timing."""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import math
import re
from collections import Counter
from pathlib import Path
from statistics import median

from trace_collector import TEMP_ROOT


STAGES = (
    "packet_received", "pes_assembled", "decoder_queued", "codec_input",
    "codec_output", "output_released", "surface_rendered",
    "surface_ready", "codec_starting", "codec_started",
)
REASONS = (
    "none", "incomplete_au", "corrupt_au", "backlog_cleared",
    "input_starved", "codec_error", "suppressed", "await_idr",
    "idr_backlog_cleared", "hard_backlog_cleared", "burst_suppressed",
    "surface_invalid", "invalid_config",
)


def _elapsed_ms(start: int | None, end: int | None) -> float | None:
    """Return a valid local-clock interval, or None when unobservable."""
    if start is None or end is None or end < start:
        return None
    return round((end - start) / 1e6, 3)


def _gap_summary(timestamps_ns: list[int]) -> dict[str, int | float | None]:
    """Summarize local inter-event gaps without PES identity joins."""
    if any(curr < prev
           for prev, curr in zip(timestamps_ns, timestamps_ns[1:])):
        raise ValueError("nonmonotonic local stage clock")
    gaps = sorted(curr - prev
                  for prev, curr in zip(timestamps_ns, timestamps_ns[1:]))
    return {
        "samples": len(gaps),
        "median_ms": round(median(gaps) / 1e6, 3) if gaps else None,
        "p95_ms": (round(gaps[math.ceil(len(gaps) * 0.95) - 1] / 1e6, 3)
                   if gaps else None),
        "max_ms": round(gaps[-1] / 1e6, 3) if gaps else None,
    }


def _span_fps(n: int, first: int | None,
              last: int | None) -> tuple[float, float]:
    """Return rounded span seconds and fps from frame bounds."""
    if n < 2 or first is None or last is None or last <= first:
        return 0.0, 0.0
    span = round((last - first) / 1e9, 3)
    if span <= 0:
        return 0.0, 0.0
    return span, round((n - 1) / span, 3)


def _pct(vals: list[float], pct: float) -> float | None:
    """Return percentile from sorted values, None when empty."""
    if not vals:
        return None
    return vals[math.ceil(len(vals) * pct) - 1]


def _detect_active(pes: list[int], renders: list[int]
                   ) -> tuple[bool, int | None, int | None]:
    """Find longest >=40 PES/s run, refine to render bounds."""
    if not renders:
        return False, None, None
    whole_first = min(renders)
    whole_last = max(renders)
    if not pes:
        return False, whole_first, whole_last
    origin = min(pes)
    counts: dict[int, int] = {}
    for clk in pes:
        idx = (clk - origin) // 1_000_000_000
        if idx >= 0:
            counts[idx] = counts.get(idx, 0) + 1
    if not counts:
        return False, whole_first, whole_last
    best_start = -1
    best_len = 0
    cur_start = -1
    cur_len = 0
    for idx in range(max(counts) + 1):
        if counts.get(idx, 0) >= 40:
            if cur_start < 0:
                cur_start = idx
                cur_len = 1
            else:
                cur_len += 1
            if cur_len > best_len:
                best_len = cur_len
                best_start = cur_start
        else:
            cur_start = -1
            cur_len = 0
    if best_len == 0:
        return False, whole_first, whole_last
    b_start = origin + best_start * 1_000_000_000
    b_end = origin + (best_start + best_len) * 1_000_000_000
    inside = [r for r in renders if b_start <= r < b_end]
    if not inside:
        return False, whole_first, whole_last
    return True, min(inside), max(inside)


def _source_skips(pes_pts: list[tuple[int, int]], start: int | None,
                  end: int | None, span: float) -> dict[str, object]:
    """Summarize 33-bit wrapped source PTS jumps inside window."""
    empty: dict[str, object] = {
        "samples": 0, "p50_ms": None, "p95_ms": None,
        "max_ms": None, "over_25ms_count": 0,
        "estimated_skipped_frames": 0, "estimated_fps_loss": 0.0,
    }
    if start is None or end is None:
        return empty
    seq = [pts for clk, pts in pes_pts if start <= clk <= end]
    mask = (1 << 33) - 1
    deltas: list[float] = []
    for prev, cur in zip(seq, seq[1:]):
        dist = (cur - prev) & mask
        if 0 < dist < 90000:
            deltas.append(dist / 90.0)
    if not deltas:
        return empty
    ordered = sorted(deltas)
    over = [x for x in ordered if x > 25.0]
    skipped = sum(max(0, round(x / (1000.0 / 60.0)) - 1)
                  for x in over)
    p95 = _pct(ordered, 0.95)
    return {
        "samples": len(ordered),
        "p50_ms": round(median(ordered), 3),
        "p95_ms": round(p95, 3) if p95 is not None else None,
        "max_ms": round(ordered[-1], 3),
        "over_25ms_count": len(over),
        "estimated_skipped_frames": skipped,
        "estimated_fps_loss": (round(skipped / span, 3)
                               if span > 0 else 0.0),
    }


def _seq_stats(seqs: list[int]) -> tuple[int, int, int]:
    """Count missing/reordered/duplicate with 16-bit rolling high-water."""
    known = [s & 0xFFFF for s in seqs if s >= 0]
    if not known:
        return 0, 0, 0
    high = known[0]
    missing = 0
    reorder = 0
    dup = 0
    for seq in known[1:]:
        diff = (seq - high) & 0xFFFF
        if diff == 0:
            dup += 1
        elif diff < 0x8000:
            if diff > 1:
                missing += diff - 1
            high = seq
        else:
            reorder += 1
    return missing, reorder, dup


def _wire_gaps(packets: list[tuple[int, int]], start: int | None,
               end: int | None) -> dict[str, object]:
    """Summarize >=80ms arrival gaps and 16-bit seq stats."""
    if start is None or end is None:
        return {"packets": 0, "missing_seq_count": 0,
                "reordered_count": 0, "duplicate_count": 0,
                "count_ge_80ms": 0, "total_gap_ms": 0.0,
                "max_gap_ms": None, "median_gap_ms": None,
                "onset_period_median_ms": None}
    filt = [(clk, seq) for clk, seq in packets
            if start <= clk <= end]
    miss, reord, dup = _seq_stats([seq for _, seq in filt])
    gaps: list[float] = []
    onsets: list[int] = []
    for (prev, _), (cur, _) in zip(filt, filt[1:]):
        gap = (cur - prev) / 1e6
        if gap >= 80.0:
            gaps.append(gap)
            onsets.append(cur)
    if not gaps:
        return {"packets": len(filt), "missing_seq_count": miss,
                "reordered_count": reord, "duplicate_count": dup,
                "count_ge_80ms": 0, "total_gap_ms": 0.0,
                "max_gap_ms": None, "median_gap_ms": None,
                "onset_period_median_ms": None}
    ordered = sorted(gaps)
    if len(onsets) < 2:
        onset_med = None
    else:
        diffs = sorted((cur - prev) / 1e6
                       for prev, cur in zip(onsets, onsets[1:]))
        onset_med = round(median(diffs), 3)
    return {"packets": len(filt), "missing_seq_count": miss,
            "reordered_count": reord, "duplicate_count": dup,
            "count_ge_80ms": len(gaps),
            "total_gap_ms": round(sum(gaps), 3),
            "max_gap_ms": round(ordered[-1], 3),
            "median_gap_ms": round(median(ordered), 3),
            "onset_period_median_ms": onset_med}


def _fifo_dwell(ins: list[tuple[int, int, int]],
                outs: list[tuple[int, int, int]],
                start: int | None, end: int | None) -> list[float]:
    """Match inputs to window outputs once, return dwell ms."""
    if start is None or end is None:
        return []
    outs_in = [o for o in outs if start <= o[0] <= end]
    if not outs_in or not ins:
        return []
    gen_map: dict[tuple[int, int], list[int]] = {}
    pts_map: dict[int, list[int]] = {}
    for idx, (_, gen, pts) in enumerate(outs_in):
        gen_map.setdefault((gen, pts), []).append(idx)
        pts_map.setdefault(pts, []).append(idx)
    gen_ptr: dict[tuple[int, int], int] = {}
    pts_ptr: dict[int, int] = {}
    used: set[int] = set()
    dwells: list[float] = []
    for in_clk, in_gen, in_pts in ins:
        picked: int | None = None
        key = (in_gen, in_pts)
        lst = gen_map.get(key, [])
        ptr = gen_ptr.get(key, 0)
        while ptr < len(lst):
            cand = lst[ptr]
            ptr += 1
            if cand not in used:
                picked = cand
                break
        gen_ptr[key] = ptr
        if picked is None:
            lst2 = pts_map.get(in_pts, [])
            ptr2 = pts_ptr.get(in_pts, 0)
            while ptr2 < len(lst2):
                cand2 = lst2[ptr2]
                ptr2 += 1
                if cand2 not in used:
                    picked = cand2
                    break
            pts_ptr[in_pts] = ptr2
        if picked is None:
            continue
        used.add(picked)
        dwell = (outs_in[picked][0] - in_clk) / 1e6
        if dwell >= 0:
            dwells.append(dwell)
    return dwells


def _dwell_stats(vals: list[float]) -> dict[str, object]:
    """Summarize dwell ms with samples/p50/p95/max."""
    if not vals:
        return {"samples": 0, "p50": None, "p95": None,
                "max": None}
    ordered = sorted(vals)
    p95 = _pct(ordered, 0.95)
    return {"samples": len(ordered),
            "p50": round(median(ordered), 3),
            "p95": round(p95, 3) if p95 is not None else None,
            "max": round(ordered[-1], 3)}


def _receiver_stats(
        renders: list[int], burst: list[int], invalid: list[int],
        starved: list[int], in3: list[tuple[int, int, int]],
        out4: list[tuple[int, int, int]],
        rend6: list[tuple[int, int, int]],
        start: int | None, end: int | None) -> dict[str, object]:
    """Summarize render jitter, drops and decode/present dwell."""
    filt_r = sorted(r for r in renders
                    if start is not None and end is not None
                    and start <= r <= end)
    diffs = sorted((cur - prev) / 1e6
                   for prev, cur in zip(filt_r, filt_r[1:]))
    if diffs:
        p95 = _pct(diffs, 0.95)
        p99 = _pct(diffs, 0.99)
        intervals: dict[str, object] = {
            "p50": round(median(diffs), 3),
            "p95": round(p95, 3) if p95 is not None else None,
            "p99": round(p99, 3) if p99 is not None else None,
            "max": round(diffs[-1], 3),
            "over_16_67ms": sum(x > 16.67 for x in diffs),
            "over_26ms": sum(x > 26.0 for x in diffs),
        }
    else:
        intervals = {"p50": None, "p95": None, "p99": None,
                     "max": None, "over_16_67ms": 0,
                     "over_26ms": 0}

    def _inside(vals: list[int]) -> int:
        """Count clocks inside the active window."""
        if start is None or end is None:
            return 0
        return sum(start <= c <= end for c in vals)

    decode = _dwell_stats(_fifo_dwell(in3, out4, start, end))
    present = _dwell_stats(_fifo_dwell(out4, rend6, start, end))
    return {"render_interval_ms": intervals,
            "burst_suppressed_count": _inside(burst),
            "invalid_config_count": _inside(invalid),
            "input_starved_count": _inside(starved),
            "decode_dwell_ms": decode,
            "present_dwell_ms": present}


def _fps_awareness(
        renders: list[int], pes: list[int],
        pes_pts: list[tuple[int, int]],
        packets: list[tuple[int, int]], burst: list[int],
        invalid: list[int], starved: list[int],
        in3: list[tuple[int, int, int]],
        out4: list[tuple[int, int, int]],
        rend6: list[tuple[int, int, int]]) -> dict[str, object]:
    """Build additive 60Hz awareness from trace.csv alone."""
    whole_first = min(renders) if renders else None
    whole_last = max(renders) if renders else None
    whole_span, whole_fps = _span_fps(len(renders), whole_first,
                                      whole_last)
    whole = {"render_frames": len(renders), "span_s": whole_span,
             "render_fps": whole_fps}
    detected, a_start, a_end = _detect_active(pes, renders)
    if a_start is None or a_end is None:
        a_span, a_fps = 0.0, 0.0
        a_frames = 0
        pes_count = 0
        pes_fps = 0.0
    else:
        a_inside = [r for r in renders if a_start <= r <= a_end]
        a_frames = len(a_inside)
        a_span, a_fps = _span_fps(a_frames, a_start, a_end)
        pes_count = sum(a_start <= c <= a_end for c in pes)
        pes_fps = round(pes_count / a_span, 3) if a_span > 0 else 0.0
    active = {"detected": detected, "start_ns": a_start,
              "end_ns": a_end, "span_s": a_span,
              "render_frames": a_frames, "render_fps": a_fps,
              "pes_count": pes_count, "pes_fps": pes_fps}
    if detected and a_span > 0:
        delta: float | None = round(a_fps - whole_fps, 3)
    else:
        delta = None
    if (detected and a_start is not None and a_end is not None
            and whole_first is not None and whole_last is not None):
        head = round((a_start - whole_first) / 1e9, 3)
        tail = round((whole_last - a_end) / 1e9, 3)
    else:
        head = 0.0
        tail = 0.0
    dilution = {"whole_vs_active_fps_delta": delta,
                "excluded_head_s": head, "excluded_tail_s": tail}
    return {"whole_trace": whole, "active_window": active,
            "static_dilution": dilution,
            "source_pts_skips": _source_skips(pes_pts, a_start,
                                              a_end, a_span),
            "wire_rtp_gaps": _wire_gaps(packets, a_start, a_end),
            "receiver_jitter_drops": _receiver_stats(
                renders, burst, invalid, starved, in3, out4,
                rend6, a_start, a_end)}


def summarize(
    run_dir: Path,
    *,
    window_start_ns: int | None = None,
    window_end_ns: int | None = None,
) -> dict[str, object]:
    """Require a complete local run and report numeric counts only.

    Args:
        run_dir: One direct, non-symlink smoke directory under approved temp.
        window_start_ns: Optional inclusive receiver-monotonic window start.
        window_end_ns: Optional exclusive receiver-monotonic window end.

    Returns:
        Numeric stage, local PES-to-input, span and callback diagnostics.

    Raises:
        ValueError: If ownership, completion or CSV integrity is uncertain.
    """
    has_window = window_start_ns is not None or window_end_ns is not None
    if has_window and (
            not isinstance(window_start_ns, int)
            or isinstance(window_start_ns, bool)
            or not isinstance(window_end_ns, int)
            or isinstance(window_end_ns, bool)
            or window_end_ns <= window_start_ns):
        raise ValueError("window bounds require start < end integers")
    parent = run_dir.parent
    root = TEMP_ROOT.resolve()
    direct = parent == TEMP_ROOT and parent.resolve() == root
    nested = (parent == TEMP_ROOT / "mirax"
              and not parent.is_symlink() and not parent.is_junction()
              and parent.resolve() == root / "mirax")
    if (run_dir.is_symlink() or run_dir.is_junction()
            or not run_dir.name.startswith("mirax_smoke_")
            or not (direct or nested) or not run_dir.is_dir()):
        raise ValueError("run directory outside approved temp root")
    trace = run_dir / "trace.csv"
    status = run_dir / "summary.json"
    if (trace.is_symlink() or status.is_symlink() or not trace.is_file()
            or not status.is_file()
            or (run_dir / "trace.incomplete.csv").exists()):
        raise ValueError("missing or incomplete trace")
    state = json.loads(status.read_text(encoding="utf-8"))
    if (state.get("status") != "complete" or state.get("errors") != []):
        raise ValueError("collector did not report clean completion")

    stages: Counter[str] = Counter()
    drops: Counter[str] = Counter()
    session: tuple[int, int] | None = None
    first_packet: int | None = None
    last_packet: int | None = None
    last_codec_output: int | None = None
    last_output_released: int | None = None
    first_pes: int | None = None
    first_codec_input: int | None = None
    first_surface_ready: int | None = None
    first_codec_starting: int | None = None
    first_codec_started: int | None = None
    callbacks_with_zero_clock = 0
    callbacks_echoing_pts = 0
    render_requests = 0
    assembled_at: dict[tuple[int, int, int], int] = {}
    input_seen: set[tuple[int, int, int]] = set()
    input_clock_at: dict[tuple[int, int, int], int] = {}
    input_delays_ns: list[int] = []
    unmatched_inputs = 0
    win_stages: Counter[str] = Counter()
    win_drops: Counter[str] = Counter()
    win_pes_keys: list[tuple[int, int, int]] = []
    win_delays_ns: list[int] = []
    win_left_censored_inputs = 0
    win_unmatched_inputs = 0
    win_successful_inputs = 0
    win_failed_inputs = 0
    win_render_requests = 0
    win_max_queue_depth: int | None = None
    win_outputs_ns: list[int] = []
    win_releases_ns: list[int] = []
    fps_renders: list[int] = []
    fps_pes: list[int] = []
    fps_pes_pts: list[tuple[int, int]] = []
    fps_packets: list[tuple[int, int]] = []
    fps_burst: list[int] = []
    fps_invalid: list[int] = []
    fps_starved: list[int] = []
    fps_in3: list[tuple[int, int, int]] = []
    fps_out4: list[tuple[int, int, int]] = []
    fps_rend6: list[tuple[int, int, int]] = []
    count = 0
    with trace.open(newline="", encoding="ascii") as source:
        for row in csv.reader(source):
            if len(row) != 22 or any(re.fullmatch(r"-?[0-9]+", cell)
                                     is None for cell in row):
                raise ValueError("invalid numeric trace row")
            values = tuple(map(int, row))
            ordinal, owner, generation, stage, reason, clock = values[:6]
            if (ordinal != count or owner < 0 or generation < 0
                    or not 0 <= stage < len(STAGES)
                    or not 0 <= reason < len(REASONS)
                    or values[9] < 0
                    or values[20] not in (0, 1)
                    or not 0 <= values[21] <= 15):
                raise ValueError("trace identity or event invalid")
            if session is None:
                session = owner, generation
            elif session != (owner, generation):
                raise ValueError("mixed trace sessions")
            stages[STAGES[stage]] += 1
            if reason:
                drops[f"{STAGES[stage]}/{REASONS[reason]}"] += 1
            in_win = (stage != 6 and window_start_ns is not None
                      and window_end_ns is not None
                      and window_start_ns <= clock < window_end_ns)
            if in_win:
                win_stages[STAGES[stage]] += 1
                if reason:
                    win_drops[f"{STAGES[stage]}/{REASONS[reason]}"] += 1
                if stage in (2, 3) and (win_max_queue_depth is None
                                        or values[9] > win_max_queue_depth):
                    win_max_queue_depth = values[9]
            if stage == 0:
                if last_packet is not None and clock < last_packet:
                    raise ValueError("nonmonotonic packet observation clock")
                first_packet = clock if first_packet is None else first_packet
                last_packet = clock
                fps_packets.append((clock, values[7]))
            if stage == 1 and reason == 0 and values[6] >= 0:
                if first_pes is None:
                    first_pes = clock
                key = owner, generation, values[6]
                if key in assembled_at:
                    raise ValueError("ambiguous PES assembly sequence")
                assembled_at[key] = clock
                if in_win:
                    win_pes_keys.append(key)
            if stage == 1 and reason == 0:
                fps_pes.append(clock)
                if values[12] >= 0:
                    fps_pes_pts.append((clock, values[12]))
            if stage == 3 and reason != 0 and in_win:
                win_failed_inputs += 1
            if stage == 2 and reason == 12:
                fps_invalid.append(clock)
            if stage == 3 and reason == 4:
                fps_starved.append(clock)
            if stage == 3 and reason == 0:
                if first_codec_input is None:
                    first_codec_input = clock
                if in_win:
                    win_successful_inputs += 1
                if values[16] >= 0:
                    fps_in3.append((clock, values[17], values[16]))
                if values[6] < 0:
                    unmatched_inputs += 1
                    if in_win:
                        win_unmatched_inputs += 1
                else:
                    key = owner, generation, values[6]
                    if key in input_seen:
                        raise ValueError("ambiguous codec input sequence")
                    input_seen.add(key)
                    input_clock_at[key] = clock
                    assembled_clock = assembled_at.get(key)
                    if assembled_clock is None:
                        unmatched_inputs += 1
                        if in_win:
                            win_unmatched_inputs += 1
                    elif clock < assembled_clock:
                        raise ValueError("nonmonotonic PES-to-input clock")
                    else:
                        input_delays_ns.append(clock - assembled_clock)
                        if in_win and window_start_ns is not None:
                            if assembled_clock < window_start_ns:
                                win_left_censored_inputs += 1
                            else:
                                win_delays_ns.append(clock - assembled_clock)
            if stage in (7, 8, 9):
                if reason != 0 or values[6] != -1:
                    raise ValueError("invalid decoder startup milestone")
                if stage == 7 and first_surface_ready is None:
                    first_surface_ready = clock
                if stage == 8 and first_codec_starting is None:
                    first_codec_starting = clock
                if stage == 9 and first_codec_started is None:
                    first_codec_started = clock
            if stage == 4 and reason == 0:
                if last_codec_output is not None and clock < last_codec_output:
                    raise ValueError("nonmonotonic local stage clock")
                last_codec_output = clock
                if in_win:
                    win_outputs_ns.append(clock)
                if values[8] >= 0:
                    fps_out4.append((clock, values[17], values[8]))
            if stage == 5:
                if (last_output_released is not None
                        and clock < last_output_released):
                    raise ValueError("nonmonotonic local stage clock")
                last_output_released = clock
                render_requests += values[20]
                if in_win:
                    win_render_requests += values[20]
                    win_releases_ns.append(clock)
                if reason == 10:
                    fps_burst.append(clock)
            if stage == 6:
                callbacks_with_zero_clock += clock == 0
                callbacks_echoing_pts += (values[8] >= 0
                                          and clock == values[8] * 1000)
                if clock > 0:
                    fps_renders.append(clock)
                if reason == 0 and values[8] >= 0:
                    fps_rend6.append((clock, values[17], values[8]))
            count += 1
    if count == 0 or (first_packet is not None and last_packet < first_packet):
        raise ValueError("empty or nonmonotonic packet trace")
    if window_start_ns is not None and window_end_ns is not None and (
            first_packet is None or last_packet is None
            or window_start_ns < first_packet or window_end_ns > last_packet):
        raise ValueError("window outside receiver packet observation span")
    with trace.open("rb") as source:
        digest = hashlib.file_digest(source, "sha256").hexdigest()
    input_delays_ns.sort()
    win_delays_ns.sort()
    surface_rendered_callbacks = stages.get("surface_rendered", 0)
    callback_timebase_verified = (
        surface_rendered_callbacks > 0
        and callbacks_echoing_pts == 0
        and callbacks_with_zero_clock == 0
    )

    report: dict[str, object] = {
        "sha256": digest,
        "numeric_events": count,
        "stages": dict(sorted(stages.items())),
        "drop_reasons": dict(sorted(drops.items())),
        "render_requests": render_requests,
        "callback_zero_timestamps": callbacks_with_zero_clock,
        "callback_clock_equals_pts_scaled_count": callbacks_echoing_pts,
        "receiver_packet_observation_seconds": (
            round((last_packet - first_packet) / 1e9, 3)
            if first_packet is not None and last_packet is not None else None
        ),
        "first_pes_to_first_codec_input_ms": _elapsed_ms(
            first_pes, first_codec_input),
        "startup_milestones": {
            "first_surface_ready_after_first_pes_ms": (
                _elapsed_ms(first_pes, first_surface_ready)
                if (first_codec_started is None or first_surface_ready is None
                    or first_surface_ready <= first_codec_started) else None
            ),
            "first_codec_started_after_first_pes_ms": _elapsed_ms(
                first_pes, first_codec_started),
            "codec_init_attempt_to_start_ms": _elapsed_ms(
                first_codec_starting, first_codec_started),
        },
        "pes_assembly_to_codec_input": {
            "joined_samples": len(input_delays_ns),
            "unmatched_inputs": unmatched_inputs,
            "median_ms": (round(median(input_delays_ns) / 1e6, 3)
                          if input_delays_ns else None),
            "p95_ms": (round(input_delays_ns[
                math.ceil(len(input_delays_ns) * 0.95) - 1] / 1e6, 3)
                if input_delays_ns else None),
            "max_ms": (round(input_delays_ns[-1] / 1e6, 3)
                       if input_delays_ns else None),
            "over_100_ms": sum(delay > 100_000_000
                               for delay in input_delays_ns),
        },
        "displayed_pixels_verified": False,
        "callback_timebase_verified": callback_timebase_verified,
        "fps_60hz_awareness": _fps_awareness(
            fps_renders, fps_pes, fps_pes_pts, fps_packets,
            fps_burst, fps_invalid, fps_starved, fps_in3,
            fps_out4, fps_rend6),
    }
    if window_start_ns is not None and window_end_ns is not None:
        report["playback_window"] = {
            "window_start_ns": window_start_ns,
            "window_end_ns": window_end_ns,
            "duration_seconds": round(
                (window_end_ns - window_start_ns) / 1e9, 3),
            "stages": dict(sorted(win_stages.items())),
            "drop_reasons": dict(sorted(win_drops.items())),
            "successful_codec_inputs": win_successful_inputs,
            "failed_codec_inputs": win_failed_inputs,
            "render_requests": win_render_requests,
            "max_queue_depth": win_max_queue_depth,
            "pes_assembly_to_codec_input": {
                "joined_samples": len(win_delays_ns),
                "left_censored_inputs": win_left_censored_inputs,
                "unmatched_inputs": win_unmatched_inputs,
                "right_censored_pes": sum(
                    key in input_clock_at
                    and input_clock_at[key] >= window_end_ns
                    for key in win_pes_keys),
                "pes_without_successful_input": sum(
                    key not in input_clock_at for key in win_pes_keys),
                "median_ms": (round(median(win_delays_ns) / 1e6, 3)
                              if win_delays_ns else None),
                "p95_ms": (round(win_delays_ns[
                    math.ceil(len(win_delays_ns) * 0.95) - 1] / 1e6, 3)
                    if win_delays_ns else None),
                "max_ms": (round(win_delays_ns[-1] / 1e6, 3)
                           if win_delays_ns else None),
                "over_100_ms": sum(delay > 100_000_000
                                   for delay in win_delays_ns),
            },
            "codec_output_gaps_ms": _gap_summary(win_outputs_ns),
            "output_released_gaps_ms": _gap_summary(win_releases_ns),
            "excluded_surface_rendered_callbacks_whole_trace": stages[
                "surface_rendered"],
            # Panel pixels still need device-side evidence, so this
            # stays false. The callback timebase is trace-wide: it
            # holds only when renders carry the receiver clock, not
            # an echo of the output PTS.
            "displayed_pixels_verified": False,
            "callback_timebase_verified": callback_timebase_verified,
        }
    return report


def main() -> int:
    """Print only approved numeric diagnostics, never the trace's raw rows."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_dir", type=Path)
    parser.add_argument("--window-start-ns", type=int, default=None)
    parser.add_argument("--window-end-ns", type=int, default=None)
    args = parser.parse_args()
    try:
        report = summarize(
            args.run_dir,
            window_start_ns=args.window_start_ns,
            window_end_ns=args.window_end_ns,
        )
    except (OSError, ValueError, json.JSONDecodeError) as error:
        parser.exit(2, f"incomplete or invalid numeric run: "
                    f"{type(error).__name__}\n")
    print(json.dumps(report, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
