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
            if stage == 1 and reason == 0 and values[6] >= 0:
                if first_pes is None:
                    first_pes = clock
                key = owner, generation, values[6]
                if key in assembled_at:
                    raise ValueError("ambiguous PES assembly sequence")
                assembled_at[key] = clock
                if in_win:
                    win_pes_keys.append(key)
            if stage == 3 and reason != 0 and in_win:
                win_failed_inputs += 1
            if stage == 3 and reason == 0:
                if first_codec_input is None:
                    first_codec_input = clock
                if in_win:
                    win_successful_inputs += 1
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
            if stage == 5:
                if (last_output_released is not None
                        and clock < last_output_released):
                    raise ValueError("nonmonotonic local stage clock")
                last_output_released = clock
                render_requests += values[20]
                if in_win:
                    win_render_requests += values[20]
                    win_releases_ns.append(clock)
            if stage == 6:
                callbacks_with_zero_clock += clock == 0
                callbacks_echoing_pts += (values[8] >= 0
                                          and clock == values[8] * 1000)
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
            # Panel-visible pixels still need device-side evidence, so this stays
            # false. The callback timebase, however, is a trace-wide property we can
            # now decide: it holds only when render callbacks carry the receiver's own
            # monotonic clock rather than an echo of the output PTS.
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
