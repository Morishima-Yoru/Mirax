"""Offline snapshot empty vs 500 cost probe, same load, no device.

Models MiraxSession.snapshot hot path shape: rebuild mode rows and
shallow-copy up to 500 history runs. CPython bytes only, not ART.
"""
from __future__ import annotations

import argparse
import gc
import json
import time
import tracemalloc
from dataclasses import dataclass
from pathlib import Path
from typing import Final

BITRATE_CAP_BPS: Final[int] = 40_000_000
MAX_FRAME_MB: Final[int] = 36864
MAX_MBPS: Final[int] = 983040
GROUPS: Final[int] = 12
CALLS_PER_GROUP: Final[int] = 300
HISTORY_FULL: Final[int] = 500
MOCK_W: Final[int] = 1920
MOCK_H: Final[int] = 1080
MOCK_HZ: Final[int] = 60

CEA: Final[tuple[tuple[int, int, int], ...]] = (
    (640, 480, 60), (720, 480, 60), (720, 576, 50),
    (1280, 720, 30), (1280, 720, 60),
    (1920, 1080, 30), (1920, 1080, 60),
    (1280, 720, 25), (1280, 720, 50),
    (1920, 1080, 25), (1920, 1080, 50),
    (1280, 720, 24), (1920, 1080, 24),
)
VESA: Final[tuple[tuple[int, int, int], ...]] = (
    (800, 600, 30), (800, 600, 60),
    (1024, 768, 30), (1024, 768, 60),
    (1152, 864, 30), (1152, 864, 60),
    (1280, 768, 30), (1280, 768, 60),
    (1280, 800, 30), (1280, 800, 60),
    (1360, 768, 30), (1360, 768, 60),
    (1366, 768, 30), (1366, 768, 60),
    (1280, 1024, 30), (1280, 1024, 60),
    (1400, 1050, 30), (1400, 1050, 60),
    (1440, 900, 30), (1440, 900, 60),
    (1600, 900, 30), (1600, 900, 60),
    (1600, 1200, 30), (1600, 1200, 60),
    (1680, 1024, 30), (1680, 1024, 60),
    (1680, 1050, 30), (1680, 1050, 60),
    (1920, 1200, 30), (1920, 1200, 60),
)
HH: Final[tuple[tuple[int, int, int], ...]] = (
    (800, 480, 30), (800, 480, 60),
    (854, 480, 30), (854, 480, 60),
    (864, 480, 30), (864, 480, 60),
    (640, 360, 30), (640, 360, 60),
    (960, 540, 30), (960, 540, 60),
    (848, 480, 30), (848, 480, 60),
)


@dataclass(frozen=True)
class VideoMode:
    """Width, height, refresh triple."""

    width: int
    height: int
    refresh_hz: int


@dataclass(frozen=True)
class RunFact:
    """Label and value pair."""

    label: str
    value: str


@dataclass(frozen=True)
class ConnRun:
    """Finished run record, same field count as product."""

    succeeded: bool
    started_ms: int
    ended_ms: int
    remote_host: str
    metadata: tuple[RunFact, ...]
    configuration: tuple[RunFact, ...]
    log: str


@dataclass(frozen=True)
class ModeRow:
    """Mode plus checked flag."""

    mode: VideoMode
    checked: bool


def frame_mb(width: int, height: int) -> int:
    """Count 16x16 macroblocks covering the frame."""
    return ((width + 15) // 16) * ((height + 15) // 16)


def fits_level51(mode: VideoMode) -> bool:
    """Check level 5.1 frame and rate limits."""
    count = frame_mb(mode.width, mode.height)
    if count > MAX_FRAME_MB:
        return False
    return count * mode.refresh_hz <= MAX_MBPS


def estimated_bps(mode: VideoMode) -> int:
    """Estimate peak bps at 1/4 bit per pixel per frame."""
    return mode.width * mode.height * mode.refresh_hz // 4


def build_catalog() -> list[VideoMode]:
    """Rebuild filtered catalog in table order."""
    seen: set[VideoMode] = set()
    ordered: list[VideoMode] = []
    for raw in CEA + VESA + HH:
        mode = VideoMode(raw[0], raw[1], raw[2])
        if mode not in seen:
            seen.add(mode)
            ordered.append(mode)
    return [m for m in ordered
            if fits_level51(m) and estimated_bps(m) <= BITRATE_CAP_BPS]


def make_run(idx: int) -> ConnRun:
    """Build one deterministic finished run."""
    facts = (RunFact("broadcast name", "Mock Device"),
             RunFact("touch", "on"))
    meta = (RunFact("outcome", "ok"),)
    return ConnRun(False, 1700000000000 + idx, 1700000060000 + idx,
                   "192.0.2.1", meta, facts, f"line {idx}\nok")


@dataclass
class SnapshotOut:
    """Minimal snapshot projection consumed by the probe."""

    rows: list[ModeRow]
    runs: list[ConnRun]
    resolution: str


def snapshot(history: list[ConnRun], checked: set[VideoMode]) -> SnapshotOut:
    """Rebuild rows and shallow-copy runs, then format resolution."""
    rows = [ModeRow(m, m in checked) for m in build_catalog()]
    copied = list(history)
    mode = VideoMode(MOCK_W, MOCK_H, MOCK_HZ)
    text = f"{mode.width}x{mode.height}@{mode.refresh_hz}"
    return SnapshotOut(rows, copied, text)


def consume(out: SnapshotOut) -> int:
    """Touch the same fields each call to fix the load."""
    total = len(out.rows) + len(out.runs) + len(out.resolution)
    for row in out.rows:
        total += row.mode.width + row.mode.refresh_hz
    for run in out.runs:
        total += len(run.remote_host) + len(run.log)
    return total


def measure_alloc(history: list[ConnRun], checked: set[VideoMode],
                  calls: int) -> tuple[float, float]:
    """Measure mean traced bytes and mean ns per snapshot call."""
    gc.collect()
    tracemalloc.start()
    alloc_total = 0
    begin = time.perf_counter_ns()
    for _ in range(calls):
        before, _ = tracemalloc.get_traced_memory()
        out = snapshot(history, checked)
        _ = consume(out)
        after, _ = tracemalloc.get_traced_memory()
        alloc_total += after - before
        del out
    end = time.perf_counter_ns()
    tracemalloc.stop()
    gc.collect()
    return alloc_total / calls, (end - begin) / calls


def measure_overhead(calls: int) -> float:
    """Measure counting-loop bytes without any snapshot call."""
    gc.collect()
    tracemalloc.start()
    before, _ = tracemalloc.get_traced_memory()
    acc = 0
    for idx in range(calls):
        acc += idx
    after, _ = tracemalloc.get_traced_memory()
    tracemalloc.stop()
    _ = acc
    return float(after - before)


def run_probe(groups: int, calls: int) -> dict[str, object]:
    """Interleave empty and full history, return group means."""
    checked = {m for m in build_catalog()
               if (m.width, m.height) in {(1920, 1080), (1920, 1200),
                                          (1600, 1200)}}
    empty: list[ConnRun] = []
    full = [make_run(i) for i in range(HISTORY_FULL)]
    empty_bytes: list[float] = []
    full_bytes: list[float] = []
    empty_ns: list[float] = []
    full_ns: list[float] = []
    for _ in range(groups):
        eb, en = measure_alloc(empty, checked, calls)
        fb, fn = measure_alloc(full, checked, calls)
        empty_bytes.append(eb)
        full_bytes.append(fb)
        empty_ns.append(en)
        full_ns.append(fn)
    overhead = measure_overhead(calls)
    mean = lambda xs: sum(xs) / len(xs)  # noqa: E731
    return {
        "groups": groups,
        "calls_per_group": calls,
        "catalog_rows": len(build_catalog()),
        "checked_rows": len(checked),
        "empty_mean_bytes_per_call": round(mean(empty_bytes), 1),
        "full500_mean_bytes_per_call": round(mean(full_bytes), 1),
        "delta_mean_bytes_per_call": round(mean(full_bytes)
                                           - mean(empty_bytes), 1),
        "empty_mean_ns_per_call": round(mean(empty_ns), 1),
        "full500_mean_ns_per_call": round(mean(full_ns), 1),
        "count_overhead_bytes_per_group": overhead,
        "runtime": "cpython-tracemalloc-not-art",
    }


def main(argv: list[str] | None = None) -> int:
    """CLI entry, prints JSON and writes it when --out is set."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--groups", type=int, default=GROUPS)
    parser.add_argument("--calls", type=int, default=CALLS_PER_GROUP)
    parser.add_argument("--out", type=Path, default=None)
    args = parser.parse_args(argv)
    report = run_probe(int(args.groups), int(args.calls))
    text = json.dumps(report, indent=2, sort_keys=True)
    print(text)
    if args.out is not None:
        args.out.write_text(text, encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
