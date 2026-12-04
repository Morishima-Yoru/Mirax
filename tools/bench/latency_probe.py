"""Software-timestamp input-to-surface_rendered latency probe.

Pure offline analyzer plus guarded live runner. Single-clock only:
never subtracts Windows QPC from the Android monotonic clock.
"""

from __future__ import annotations

import argparse
import csv
import ctypes
import hashlib
import json
import math
import os
import re
import secrets
import socket
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
from collections import Counter, deque
from collections.abc import Callable
from ctypes import wintypes
from dataclasses import dataclass
from pathlib import Path
from statistics import median
from typing import Final

from trace_collector import PORT, TEMP_ROOT, IncompleteTrace, collect
import trace_summary


PACKAGE: Final[str] = "me.trinitrix.mirax"
SERIAL: Final[str] = "FILFVGGQGAF6WSSW"
MODEL: Final[str] = "9469X"
FORBIDDEN: Final[str] = "HA1CSQTM"
SENTINEL: Final[str] = "files/trace_next_session"
MIRAX_ROOT: Final[Path] = Path(
    "C:/Users/User/AppData/Local/Temp/opencode/mirax")
LIVE_BENCH: Final[Path] = Path(
    "C:/Users/User/AppData/Local/Temp/opencode/mirax/"
    "live-bench-20261129")
CAST_SCRIPT: Final[Path] = LIVE_BENCH / "cast_connect.ps1"
EXTEND_SCRIPT: Final[Path] = (
    Path(__file__).resolve().parent / "miracast_extend.ps1")
CAST_INPUT_SCRIPT: Final[Path] = (
    Path(__file__).resolve().parent / "cast_enable_input.ps1")
PS_WIN: Final[str] = (
    "C:/Windows/System32/WindowsPowerShell/v1.0/powershell.exe")
UI_DUMP: Final[str] = "/sdcard/mirax_ui.xml"
BOUNDS_RE: Final[re.Pattern[str]] = re.compile(
    r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")

METRIC_NAME: Final[str] = "input-to-surface_rendered"
PANEL_STATUS: Final[str] = "N/A (software timestamps only; no camera)"

LOGCAT_RE: Final[re.Pattern[str]] = re.compile(
    r"^\s*(\d+)\.(\d{3})\s+\d+\s+\d+\s+[VDIWEFA]\s+"
    r"([^:\s]+)\s*:\s*(.*)$")
UIBC_RE: Final[re.Pattern[str]] = re.compile(
    r"wrote (\d+) bytes \(usage=(\d+)\)")
CONTACTS_RE: Final[re.Pattern[str]] = re.compile(
    r"writeContacts: (\d+) contacts")
# Ten type-2 TLCs, or a packed type-3 report (2 through 10 contacts).
TOUCH_WRITE_LENGTHS: Final[frozenset[int]] = frozenset({
    200, *range(26, 75, 6)})
UIBC_CLASSES: Final[tuple[str, ...]] = ("touch", "right", "wheel", "key")
GUARD_VERSION: Final[int] = 6
TAP_COUNT: Final[int] = 14
TAP_DISPATCH_TIMEOUT_SECONDS: Final[int] = 6
TAP_PACE_SECONDS: Final[float] = 1.5
# Leave time for the ready handoff, log markers, and dispatch receipt.
TAP_WINDOW_SECONDS: Final[int] = math.ceil(
    TAP_COUNT * (TAP_DISPATCH_TIMEOUT_SECONDS + TAP_PACE_SECONDS)) + 60
SURFACE_CENTER_MAX_DRIFT_PX: Final[int] = 2
# One guarded HID report plus the trailing Android key receipt, each bounded.
MIXED_DISPATCH_STEPS: Final[int] = 4
MIXED_TAIL_SECONDS: Final[int] = math.ceil(
    MIXED_DISPATCH_STEPS * (TAP_DISPATCH_TIMEOUT_SECONDS + 1)) + 20
# Maximum Euclidean distance from the target center in physical screen pixels.
TAP_COORD_MAX_ERROR_PX: Final[int] = 100
SYNC_RE: Final[re.Pattern[str]] = re.compile(r"\b([BA]_\d{2})\b")
HAND_NAME: Final[str] = "logcat_handshake.txt"
MONO_NAME: Final[str] = "logcat_monotonic.txt"
TAP_LOG_NAME: Final[str] = "logcat_tap.txt"
# Phase A (~165 s) plus the Mixed tail (~48 s) must fit in the ring buffer.
LOGCAT_BUFFER_MIB: Final[int] = 16


def _merged_logcat(run_dir: Path) -> str:
    """Merge logcat dumps, skipping only overlapping occurrences."""
    lines = _read_text(run_dir / TAP_LOG_NAME).splitlines()
    overlap = Counter(lines)
    for line in _read_text(run_dir / MONO_NAME).splitlines():
        if overlap[line]:
            overlap[line] -= 1
        else:
            lines.append(line)
    return "\n".join(lines)


def _read_text(path: Path) -> str:
    """Read optional UTF-8 text, returning empty when missing."""
    if not path.is_file():
        return ""
    return path.read_text(encoding="utf-8", errors="replace")


@dataclass(frozen=True)
class UibcWriteEvent:
    """One MiraxUibc write with monotonic ns clock."""

    mono_ns: int
    num_bytes: int
    active_touch: bool


@dataclass(frozen=True)
class LogcatEvents:
    """Parsed monotonic logcat anchors and marks."""

    first_rtp_mono_ns: int | None
    uibc_writes: list[UibcWriteEvent]
    sync_marks: dict[str, int]
    tap_window_ns: tuple[int, int] | None


@dataclass(frozen=True)
class PesFrame:
    """One PES frame joined across trace stages."""

    pes_seq: int
    first_rtp_ns: int | None
    wire_bytes: int
    pes_ns: int | None
    codec_input_ns: int | None
    codec_output_ns: int | None
    output_released_ns: int | None
    surface_rendered_ns: int | None


@dataclass(frozen=True)
class QpcPing:
    """One host QPC sync ping around an adb shell log."""

    tag: str
    t0_qpc_ns: int
    t1_qpc_ns: int


@dataclass(frozen=True)
class ClockCalibration:
    """QPC-to-trace offset from the minimum-RTT ping."""

    offset_ns: int
    min_rtt_ms: float
    uncertainty_ms: float
    tag: str
    qpc_mid_ns: int


@dataclass(frozen=True)
class WinPresentEvent:
    """One stimulus present timestamp in Windows QPC ns."""

    index: int
    present_qpc_ns: int


def parse_monotonic_logcat(text: str) -> LogcatEvents:
    """Parse logcat -v monotonic lines into anchors.

    Args:
        text: Full logcat output.

    Returns:
        First RTP anchor, UIBC writes, sync marks, and the tap-only window.
    """
    first_rtp: int | None = None
    writes: list[UibcWriteEvent] = []
    contacts: deque[int] = deque()
    marks: dict[str, int] = {}
    tap_marks: dict[str, int] = {}
    for line in text.splitlines():
        match = LOGCAT_RE.match(line)
        if match is None:
            continue
        mono = int(match.group(1)) * 1_000_000_000
        mono += int(match.group(2)) * 1_000_000
        tag, msg = match.group(3), match.group(4).strip()
        if tag == "MiraxSink" and "first RTP packet" in msg:
            if first_rtp is None:
                first_rtp = mono
        elif tag == "MiraxUibc":
            queued = CONTACTS_RE.fullmatch(msg)
            found = UIBC_RE.fullmatch(msg)
            if queued is not None:
                contacts.append(int(queued.group(1)))
            if found is not None:
                size, usage = map(int, found.groups())
                active_touch = (usage == 0 and size in TOUCH_WRITE_LENGTHS
                                and bool(contacts) and contacts.popleft() > 0)
                writes.append(UibcWriteEvent(mono, size, active_touch))
        elif tag == "MIRAX_STIM" and msg in ("TAP_START", "TAP_END"):
            tap_marks.setdefault(msg, mono)
            if msg == "TAP_START":
                contacts.clear()
        elif tag == "MIRAX_SYNC":
            sync = SYNC_RE.search(msg)
            if sync is not None and sync.group(1) not in marks:
                marks[sync.group(1)] = mono
    start, end = tap_marks.get("TAP_START"), tap_marks.get("TAP_END")
    tap_window = ((start, end) if start is not None and end is not None
                  and start < end else None)
    return LogcatEvents(first_rtp, writes, marks, tap_window)


def _read_rows(trace_csv: Path) -> list[list[int]]:
    """Read and validate 22-column numeric trace rows.

    Args:
        trace_csv: Path to trace.csv.

    Returns:
        Parsed integer rows.
    """
    rows: list[list[int]] = []
    with trace_csv.open(newline="", encoding="ascii") as handle:
        for row in csv.reader(handle):
            if len(row) != 22:
                raise ValueError("invalid trace row width")
            rows.append([int(cell) for cell in row])
    return rows


def first_rtp_trace_ns(trace_csv: Path) -> int | None:
    """Return the first stage-0 clock, or None.

    Args:
        trace_csv: Path to trace.csv.

    Returns:
        First packet_received monoNanos or None.
    """
    for row in _read_rows(trace_csv):
        if row[3] == 0:
            return row[5]
    return None


def _expand_seq(first: int, last: int) -> list[int]:
    """Expand 16-bit RTP range with mod wrap.

    Args:
        first: First sequence.
        last: Last sequence.

    Returns:
        Sequence list inclusive.
    """
    if first < 0 or last < 0:
        return []
    out: list[int] = []
    seq = first % 65536
    end = last % 65536
    for _ in range(65537):
        out.append(seq)
        if seq == end:
            return out
        seq = (seq + 1) % 65536
    return out


def extract_pes_frames(trace_csv: Path) -> list[PesFrame]:
    """Join stage 0..6 rows into per-PES frames.

    Args:
        trace_csv: Path to trace.csv.

    Returns:
        Frames sorted by PES assembly clock.
    """
    rows = _read_rows(trace_csv)
    arrivals: dict[int, list[tuple[int, int]]] = {}
    for row in rows:
        if row[3] == 0:
            key = row[7] % 65536
            arrivals.setdefault(key, []).append((row[5], row[11]))
    pes_rows: dict[int, tuple[int, int, int]] = {}
    for row in rows:
        if row[3] == 1 and row[4] == 0 and row[6] >= 0:
            pes_rows.setdefault(row[6], (row[5], row[13], row[14]))
    input_rows: dict[int, tuple[int, int, int]] = {}
    for row in rows:
        if row[3] == 3 and row[4] == 0 and row[6] >= 0:
            input_rows.setdefault(row[6], (row[5], row[16], row[17]))
    out_maps: dict[int, dict[tuple[int, int], list[int]]] = {
        4: {}, 5: {}, 6: {}}
    out_pts: dict[int, dict[int, list[int]]] = {4: {}, 5: {}, 6: {}}
    for row in rows:
        if row[3] in out_maps and row[4] == 0 and row[8] >= 0:
            key = (row[17], row[8])
            out_maps[row[3]].setdefault(key, []).append(row[5])
            out_pts[row[3]].setdefault(row[8], []).append(row[5])
    used_gen: dict[int, dict[tuple[int, int], int]] = {
        4: {}, 5: {}, 6: {}}
    used_pts: dict[int, dict[int, int]] = {4: {}, 5: {}, 6: {}}

    def pick(stage: int, gen: int, pts: int) -> int | None:
        """Pick k-th output by (gen, pts) with pts fallback."""
        if pts < 0:
            return None
        key = (gen, pts)
        idx = used_gen[stage].get(key, 0)
        pool = out_maps[stage].get(key, [])
        if idx < len(pool):
            used_gen[stage][key] = idx + 1
            return pool[idx]
        pidx = used_pts[stage].get(pts, 0)
        ppool = out_pts[stage].get(pts, [])
        if pidx < len(ppool):
            used_pts[stage][pts] = pidx + 1
            return ppool[pidx]
        return None

    frames: list[PesFrame] = []
    for pes_seq in sorted(pes_rows, key=lambda s: pes_rows[s][0]):
        pes_ns, first_sq, last_sq = pes_rows[pes_seq]
        wire = 0
        first_ns: int | None = None
        for seq in _expand_seq(first_sq, last_sq):
            best: tuple[int, int] | None = None
            for clock, size in arrivals.get(seq, []):
                if clock <= pes_ns and (best is None or clock > best[0]):
                    best = (clock, size)
            if best is not None:
                wire += best[1]
                if first_ns is None or best[0] < first_ns:
                    first_ns = best[0]
        info = input_rows.get(pes_seq)
        cin: int | None = None
        gen = -1
        pts = -1
        if info is not None:
            cin, pts, gen = info
        frames.append(PesFrame(
            pes_seq=pes_seq, first_rtp_ns=first_ns, wire_bytes=wire,
            pes_ns=pes_ns, codec_input_ns=cin,
            codec_output_ns=pick(4, gen, pts),
            output_released_ns=pick(5, gen, pts),
            surface_rendered_ns=pick(6, gen, pts)))
    return frames


def detect_visual_spikes(
    frames: list[PesFrame], *, min_wire_bytes: int = 12000,
    ratio_over_baseline: float = 3.0,
    refractory_ms: float = 600.0,
) -> list[PesFrame]:
    """Select rising-edge large-frame spikes.

    Args:
        frames: Chronological PES frames.
        min_wire_bytes: Absolute floor threshold.
        ratio_over_baseline: Multiple of p50 baseline.
        refractory_ms: Minimum separation between spikes.

    Returns:
        Spike frames in chronological order.
    """
    sizes = sorted(frame.wire_bytes for frame in frames
                   if frame.wire_bytes > 0)
    base = float(median(sizes)) if sizes else 0.0
    thresh = max(min_wire_bytes, int(base * ratio_over_baseline))

    def stamp(frame: PesFrame) -> int | None:
        """Return frame time for refractory checks."""
        return (frame.first_rtp_ns if frame.first_rtp_ns is not None
                else frame.pes_ns)

    spikes: list[PesFrame] = []
    seen_calm = True
    first = True
    last_ns: int | None = None
    for frame in frames:
        if frame.wire_bytes < thresh:
            seen_calm = True
            continue
        now = stamp(frame)
        if last_ns is not None and now is not None:
            if now - last_ns < int(refractory_ms * 1e6):
                continue
        if first or seen_calm:
            spikes.append(frame)
            first = False
            seen_calm = False
            last_ns = now
    return spikes


def compute_clock_anchor(
    first_rtp_trace_ns: int | None,
    first_rtp_logcat_ns: int | None,
) -> int | None:
    """Convert logcat monotonic into trace System.nanoTime domain.

    Args:
        first_rtp_trace_ns: First stage-0 trace clock.
        first_rtp_logcat_ns: First RTP logcat monotonic clock.

    Returns:
        Offset to add to logcat timestamps, or None.
    """
    if first_rtp_trace_ns is None or first_rtp_logcat_ns is None:
        return None
    return first_rtp_trace_ns - first_rtp_logcat_ns


def _summarize_ms(values: list[float]) -> dict[str, object]:
    """Summarize millisecond samples with p50/p95/max/min/mean.

    Args:
        values: Millisecond samples.

    Returns:
        Summary dict with samples count and stats.
    """
    if not values:
        return {"samples": 0, "p50": None, "p95": None,
                "max": None, "min": None, "mean": None}
    ordered = sorted(values)
    idx = math.ceil(len(ordered) * 0.95) - 1
    return {"samples": len(ordered),
            "p50": round(float(median(ordered)), 3),
            "p95": round(ordered[idx], 3),
            "max": round(ordered[-1], 3),
            "min": round(ordered[0], 3),
            "mean": round(sum(ordered) / len(ordered), 3)}


def _report_base() -> dict[str, object]:
    """Return mandatory software-timestamp report fields."""
    return {"metric_name": METRIC_NAME,
            "displayed_pixels_verified": False,
            "panel_photon_ms": None,
            "panel_photon_status": PANEL_STATUS}


def match_uibc_rtt(
    uibc_writes: list[UibcWriteEvent], spikes: list[PesFrame],
    anchor_offset_ns: int | None, *, group_gap_ms: float = 400.0,
    max_rtt_ms: float = 1000.0, tap_window_ns: tuple[int, int] | None = None,
) -> dict[str, object]:
    """Match UIBC gestures to visual spikes on one Android clock.

    Args:
        uibc_writes: Raw UIBC write events.
        spikes: Visual spike frames.
        anchor_offset_ns: Logcat-to-trace offset.
        group_gap_ms: Gap splitting tap gestures.
        max_rtt_ms: Maximum round-trip window.
        tap_window_ns: Android logcat time range reserved for taps.

    Returns:
        RTT report with per-stage summaries.
    """
    report = _report_base()
    if anchor_offset_ns is None:
        report.update({"status": "unanchored", "samples": 0})
        return report
    ordered = sorted(w.mono_ns for w in uibc_writes if w.active_touch
                     and (tap_window_ns is None
                          or tap_window_ns[0] <= w.mono_ns < tap_window_ns[1]))
    # Group down+move+up writes, not unrelated reports that can bridge taps.
    grouped = [mono + anchor_offset_ns for idx, mono in enumerate(ordered)
               if idx == 0 or mono - ordered[idx - 1] > group_gap_ms * 1e6]
    tap_end = (tap_window_ns[1] + anchor_offset_ns
               if tap_window_ns is not None else None)
    ranked = sorted(
        (s for s in spikes if s.first_rtp_ns is not None
         and s.surface_rendered_ns is not None
         and (tap_end is None or s.first_rtp_ns < tap_end)),
        key=lambda s: int(s.first_rtp_ns or 0))
    to_rtp: list[float] = []
    to_pes: list[float] = []
    to_cin: list[float] = []
    to_surf: list[float] = []
    pipe: list[float] = []
    dwell: list[float] = []
    matched = 0
    window_ns = int(max_rtt_ms * 1e6)
    for idx, base in enumerate(grouped):
        next_tap = (grouped[idx + 1] if idx + 1 < len(grouped) else None)
        hit: PesFrame | None = None
        for spike in ranked:
            first = int(spike.first_rtp_ns or 0)
            if next_tap is not None and first >= next_tap:
                break
            gap = first - base
            if 0 < gap <= window_ns:
                hit = spike
                break
        if hit is None:
            continue
        matched += 1
        first_ns = int(hit.first_rtp_ns or 0)
        surf_ns = int(hit.surface_rendered_ns or 0)
        to_rtp.append((first_ns - base) / 1e6)
        if hit.pes_ns is not None:
            to_pes.append((hit.pes_ns - base) / 1e6)
        if hit.codec_input_ns is not None:
            to_cin.append((hit.codec_input_ns - base) / 1e6)
        to_surf.append((surf_ns - base) / 1e6)
        pipe.append((surf_ns - first_ns) / 1e6)
        if hit.codec_output_ns is not None:
            gap2 = surf_ns - hit.codec_output_ns
            if gap2 >= 0:
                dwell.append(gap2 / 1e6)
    report.update({
        "status": "ok" if matched else "no_samples", "samples": matched,
        "gestures": len(grouped), "spikes": len(spikes),
        "anchor_offset_ns": anchor_offset_ns,
        "input_to_first_rtp_ms": _summarize_ms(to_rtp),
        "input_to_pes_ms": _summarize_ms(to_pes),
        "input_to_codec_input_ms": _summarize_ms(to_cin),
        "input_to_surface_rendered_ms": _summarize_ms(to_surf),
        "rx_pipeline_stage0_to_6_ms": _summarize_ms(pipe),
        "present_dwell_ms": _summarize_ms(dwell)})
    return report


def calibrate_qpc_to_trace_clock(
    pings: list[QpcPing], sync_marks: dict[str, int],
    anchor_offset_ns: int | None,
) -> ClockCalibration | None:
    """Pick minimum-RTT QPC offset into trace clock.

    Args:
        pings: Host QPC pings.
        sync_marks: Logcat sync tags to mono ns.
        anchor_offset_ns: Logcat-to-trace offset.

    Returns:
        Best calibration or None when unobservable.
    """
    if anchor_offset_ns is None:
        return None
    best: ClockCalibration | None = None
    for ping in pings:
        mono = sync_marks.get(ping.tag)
        if mono is None:
            continue
        rtt = ping.t1_qpc_ns - ping.t0_qpc_ns
        if rtt < 0:
            continue
        mid = (ping.t0_qpc_ns + ping.t1_qpc_ns) // 2
        offset = (mono + anchor_offset_ns) - mid
        cand = ClockCalibration(
            offset_ns=offset, min_rtt_ms=rtt / 1e6,
            uncertainty_ms=rtt / 1e6 / 2.0, tag=ping.tag,
            qpc_mid_ns=mid)
        if best is None or cand.min_rtt_ms < best.min_rtt_ms:
            best = cand
    return best


def match_win_calibrated_oneway(
    self_events: list[WinPresentEvent], spikes: list[PesFrame],
    calib_before: ClockCalibration | None,
    calib_after: ClockCalibration | None, *,
    max_oneway_ms: float = 1000.0,
) -> dict[str, object]:
    """Match calibrated Win presents to surface_rendered spikes.

    Args:
        self_events: Stimulus present events.
        spikes: Visual spike frames.
        calib_before: Calibration before stimulus.
        calib_after: Calibration after stimulus.
        max_oneway_ms: Maximum one-way window.

    Returns:
        One-way latency report.
    """
    report = _report_base()
    if calib_before is None and calib_after is None:
        report.update({"status": "uncalibrated", "samples": 0})
        return report

    def offset_at(qpc_ns: int) -> int:
        """Interpolate offset at a QPC timestamp."""
        if calib_before is not None and calib_after is not None:
            span = calib_after.qpc_mid_ns - calib_before.qpc_mid_ns
            if span != 0:
                num = qpc_ns - calib_before.qpc_mid_ns
                delta = calib_after.offset_ns - calib_before.offset_ns
                return calib_before.offset_ns + (delta * num) // span
            return calib_before.offset_ns
        avail = calib_before if calib_before is not None else calib_after
        assert avail is not None
        return avail.offset_ns

    ranked = sorted(
        (s for s in spikes if s.surface_rendered_ns is not None),
        key=lambda s: int(s.surface_rendered_ns or 0))
    oneway: list[float] = []
    pipe: list[float] = []
    dwell: list[float] = []
    window_ns = int(max_oneway_ms * 1e6)
    for event in sorted(self_events, key=lambda e: e.present_qpc_ns):
        base = event.present_qpc_ns + offset_at(event.present_qpc_ns)
        hit: PesFrame | None = None
        for spike in ranked:
            surf = int(spike.surface_rendered_ns or 0)
            gap = surf - base
            if 0 < gap <= window_ns:
                hit = spike
                break
        if hit is None:
            continue
        surf_ns = int(hit.surface_rendered_ns or 0)
        oneway.append((surf_ns - base) / 1e6)
        if hit.first_rtp_ns is not None:
            pipe.append((surf_ns - hit.first_rtp_ns) / 1e6)
        if hit.codec_output_ns is not None:
            gap2 = surf_ns - hit.codec_output_ns
            if gap2 >= 0:
                dwell.append(gap2 / 1e6)
    unc = max([c.uncertainty_ms for c in (calib_before, calib_after)
               if c is not None], default=0.0)
    drift = 0.0
    if calib_before is not None and calib_after is not None:
        drift = abs(calib_after.offset_ns - calib_before.offset_ns) / 1e6
    report.update({
        "status": "ok", "samples": len(oneway),
        "clock_uncertainty_ms": round(unc, 3),
        "clock_drift_ms": round(drift, 3),
        "win_present_to_surface_rendered_ms": _summarize_ms(oneway),
        "rx_pipeline_stage0_to_6_ms": _summarize_ms(pipe),
        "present_dwell_ms": _summarize_ms(dwell)})
    return report


def _calib_json(calib: ClockCalibration | None) -> dict[str, object] | None:
    """Serialize a calibration for JSON output."""
    if calib is None:
        return None
    return {"offset_ns": calib.offset_ns,
            "min_rtt_ms": round(calib.min_rtt_ms, 3),
            "uncertainty_ms": round(calib.uncertainty_ms, 3),
            "tag": calib.tag, "qpc_mid_ns": calib.qpc_mid_ns}


def _is_win_touch(event: dict[str, object]) -> bool:
    """Identify the typed Phase A receipt emitted by the guarded stimulus."""
    return (event.get("phase") == "A" and event.get("msg") == 0x0246
            and event.get("pointer_type") == 2)


def _win_uibc_counts(events: list[dict[str, object]], *,
                     legacy: bool) -> dict[str, int]:
    """Count Win32 receipts with the recorded stimulus contract."""
    counts = dict.fromkeys(UIBC_CLASSES, 0)
    for event in events:
        msg = event.get("msg")
        if legacy:
            # #107 flashed on pointer down or a promoted left click.
            if msg in (0x0246, 0x0201):
                counts["touch"] += 1
        elif _is_win_touch(event):
            counts["touch"] += 1
        elif event.get("phase") == "Mixed":
            if msg == 0x0204:
                counts["right"] += 1
            elif msg == 0x020A:
                delta = event.get("wheel_delta")
                if type(delta) is int and delta > 0:
                    counts["wheel"] += 1
            elif msg == 0x0100 and event.get("virtual_key") == 0x4A:
                counts["key"] += 1
    return counts


def _recorded_run_mode(run_dir: Path, stimulus: dict[str, object],
                       ) -> dict[str, object] | None:
    """Read explicit run metadata or recognize a pre-metadata receipt."""
    try:
        mode = json.loads((run_dir / "run_mode.json").read_text(
            encoding="utf-8"))
    except FileNotFoundError:
        events = stimulus.get("uibc_events")
        if ("mixed_input_required" not in stimulus
                and "target_window_verified" not in stimulus
                and type(stimulus.get("qpc_frequency")) is int
                and isinstance(events, list)
                and not any(isinstance(event, dict) and (
                    "phase" in event or "pointer_type" in event)
                    for event in events)):
            return {"mixed": False, "guard_version": None}
        return None
    except (OSError, ValueError):
        return None
    if (not isinstance(mode, dict) or type(mode.get("mixed")) is not bool
            or type(mode.get("guard_version")) is not int
            or mode["guard_version"] != GUARD_VERSION):
        return None
    return mode


def _check_tap_coordinates(run_dir: Path, bounds: object,
                           events: list[dict[str, object]],
                           ) -> dict[str, object]:
    """Check physical Win32 pointer coordinates, separate from Android RTT."""
    taps: list[dict[str, object]] = []
    result: dict[str, object] = {
        "status": "failed", "taps": taps,
        "max_error_px": TAP_COORD_MAX_ERROR_PX,
    }
    dispatch = json.loads(_read_text(run_dir / "tap_dispatch.json") or "null")
    if not isinstance(dispatch, list) or len(dispatch) != TAP_COUNT:
        return result
    times: list[int] = []
    for index, tap in enumerate(dispatch):
        if (not isinstance(tap, dict) or tap.get("index") != index
                or type(tap.get("qpc_ns")) is not int
                or (times and times[-1] >= tap["qpc_ns"])):
            return result
        times.append(tap["qpc_ns"])
    if (not isinstance(bounds, dict)
            or any(type(bounds.get(key)) is not int
                   for key in ("x", "y", "width", "height"))
            or bounds["width"] <= 0 or bounds["height"] <= 0):
        return result
    cx = bounds["x"] + bounds["width"] // 2
    cy = bounds["y"] + bounds["height"] // 2
    touch = [event for event in events if _is_win_touch(event)]
    valid = len(touch) == TAP_COUNT
    for index, (start, stop) in enumerate(zip(times, [*times[1:], None])):
        # Join on Windows QPC only; require exactly one receipt per tap window.
        matches = [event for event in touch
                   if type(event.get("rx_qpc_ns")) is int
                   and start <= event["rx_qpc_ns"]
                   and (stop is None or event["rx_qpc_ns"] < stop)]
        point = matches[0].get("pointer_screen") if len(matches) == 1 else None
        error_px = None
        if (isinstance(point, dict) and type(point.get("x")) is int
                and type(point.get("y")) is int):
            error_px = math.hypot(point["x"] - cx, point["y"] - cy)
        else:
            point = None
        taps.append({"index": index, "expected_center": {"x": cx, "y": cy},
                     "reported_position": point, "error_px": error_px})
        valid = valid and error_px is not None and (
            error_px <= TAP_COORD_MAX_ERROR_PX)
    if valid:
        result["status"] = "ok"
    return result


def analyze_run_dir(run_dir: Path) -> dict[str, object]:
    """Derive a latency report from recorded artifacts without writing files.

    Args:
        run_dir: Directory with trace.csv, logcat, and stimulus artifacts.

    Returns:
        Latency report dict.
    """
    trace_csv = run_dir / "trace.csv"
    events = parse_monotonic_logcat(_merged_logcat(run_dir))
    first_rtp = events.first_rtp_mono_ns
    if first_rtp is None:
        first_rtp = parse_monotonic_logcat(
            _read_text(run_dir / HAND_NAME)).first_rtp_mono_ns
    frames = extract_pes_frames(trace_csv)
    spikes = detect_visual_spikes(frames)
    anchor = compute_clock_anchor(first_rtp_trace_ns(trace_csv), first_rtp)

    def load_pings(name: str) -> list[QpcPing]:
        """Load QPC pings from a JSON file."""
        path = run_dir / name
        if not path.is_file():
            return []
        raw = json.loads(path.read_text(encoding="utf-8"))
        out: list[QpcPing] = []
        for item in raw:
            out.append(QpcPing(str(item["tag"]),
                               int(item["t0_qpc_ns"]),
                               int(item["t1_qpc_ns"])))
        return out

    before = calibrate_qpc_to_trace_clock(
        load_pings("qpc_before.json"), events.sync_marks, anchor)
    after = calibrate_qpc_to_trace_clock(
        load_pings("qpc_after.json"), events.sync_marks, anchor)
    presents: list[WinPresentEvent] = []
    stim_path = run_dir / "stimulus.json"
    has_stimulus = stim_path.is_file()
    stim = (json.loads(stim_path.read_text(encoding="utf-8-sig"))
            if has_stimulus else {})
    if not isinstance(stim, dict):
        raise ValueError("invalid stimulus.json")
    for item in stim.get("self_events", []):
        presents.append(WinPresentEvent(int(item["index"]),
                                        int(item["present_qpc_ns"])))
    mode = _recorded_run_mode(run_dir, stim)
    mixed = mode["mixed"] if mode is not None else None
    guarded = mode is not None and mode["guard_version"] == GUARD_VERSION
    legacy = mode is not None and not guarded
    raw_events = stim.get("uibc_events")
    win_events = ([event for event in raw_events if isinstance(event, dict)]
                  if isinstance(raw_events, list) else [])
    counts = _win_uibc_counts(win_events, legacy=legacy)
    coordinates = (_check_tap_coordinates(run_dir, stim.get("target_bounds"),
                                          win_events) if guarded else
                   {"status": "not_recorded"})
    error_path = run_dir / "stimulus_error.json"
    stimulus_error = (json.loads(error_path.read_text(encoding="utf-8"))
                      if error_path.is_file() else None)
    required = UIBC_CLASSES if mixed else ("touch",) if mixed is False else ()
    missing = [kind for kind in required if counts[kind] == 0]
    failure = None
    if mode is None:
        failure = "run_mode_not_recorded"
    elif error_path.is_file():
        failure = "stimulus_dispatch_failed"
    elif not has_stimulus:
        failure = "win_stimulus_missing"
    elif guarded and stim.get("mixed_input_required") is not mixed:
        failure = "stimulus_mode_mismatch"
    elif ((mixed or guarded) and stim.get("target_window_verified") is not True
          or mixed and stim.get("target_is_primary") is not False):
        failure = "win_target_not_verified"
    elif missing:
        failure = "win_uibc_input_not_received"
    elif (mixed or guarded) and events.tap_window_ns is None:
        failure = "tap_window_not_observed"
    elif guarded and coordinates["status"] != "ok":
        failure = "win_tap_coordinates_not_verified"
    if failure is not None:
        uibc = _report_base()
        uibc.update({"status": failure, "samples": 0,
                     "anchor_offset_ns": anchor})
    else:
        uibc = match_uibc_rtt(events.uibc_writes, spikes, anchor,
                              tap_window_ns=events.tap_window_ns)
    uibc.update({"win_uibc_events": sum(counts.values()),
                 "win_uibc_event_counts": counts,
                 "missing_input_classes": missing,
                 "uibc_writes_observed": len(events.uibc_writes),
                 "tap_coordinates": coordinates})
    oneway = match_win_calibrated_oneway(presents, spikes, before, after)
    try:
        traced = trace_summary.summarize(run_dir)
    except (OSError, ValueError) as error:
        traced = {"error": f"{type(error).__name__}"}
    report: dict[str, object] = _report_base()
    report.update({"frames": len(frames), "spikes": len(spikes),
                   "anchor_offset_ns": anchor,
                   "uibc_rtt": uibc, "win_oneway": oneway,
                   "calibration_before": _calib_json(before),
                   "calibration_after": _calib_json(after),
                   "run_mode": mode, "stimulus_error": stimulus_error,
                   "trace_summary": traced})
    if mixed:
        # Relative HID reports and host receipts do not locate the cursor
        # on Android.
        report["android_mouse_hit_target"] = "unverified"
    return report


def _completion_error(run_dir: Path, report: dict[str, object]) -> str | None:
    """Refuse acceptance without canonical trace and clean run evidence."""
    if (run_dir / "run_failure.json").exists():
        return "run_failure.json is present"
    traced = report.get("trace_summary")
    if not isinstance(traced, dict):
        return "trace_summary missing"
    if "error" in traced:
        return f"trace_summary failed: {traced['error']}"
    return None


class LiveError(Exception):
    """A live guard or device operation failed."""


def adb_base() -> list[str]:
    """Return the only approved ADB serial selector."""
    override = os.environ.get("MIRAX_TRANSPORT", SERIAL)
    if FORBIDDEN in override:
        raise LiveError("forbidden device override")
    if override != SERIAL:
        raise LiveError("MIRAX_TRANSPORT must match the approved serial")
    return ["adb", "-s", SERIAL]


def run_cmd(
    args: list[str], timeout: float, input_text: str | None = None,
    check: bool = True,
) -> str:
    """Run a bounded command and return stdout text."""
    try:
        done = subprocess.run(
            args, input=input_text, capture_output=True, text=True,
            encoding="utf-8", errors="replace", timeout=timeout,
            check=False)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise LiveError(f"command unavailable: {args[0]}") from error
    if check and done.returncode != 0:
        raise LiveError(f"command failed: {args[0]}")
    return done.stdout


def adb(
    *args: str, timeout: float = 15, input_text: str | None = None,
    check: bool = True,
) -> str:
    """Run a serial-scoped ADB command."""
    return run_cmd([*adb_base(), *args], timeout,
                   input_text=input_text, check=check)


def adb_quiet(*args: str, timeout: float = 15) -> str:
    """Run ADB ignoring non-zero exit for tolerant cleanup."""
    return adb(*args, timeout=timeout, check=False)


def _logcat_buffer_sizes() -> dict[str, int]:
    """Read the default logcat buffer sizes in bytes."""
    sizes: dict[str, int] = {}
    units = {"B": 1, "KiB": 1024, "MiB": 1024**2, "GiB": 1024**3}
    for line in adb("logcat", "-g").splitlines():
        if not line.strip():
            continue
        match = re.match(r"\s*([a-z][a-z0-9_]*): ring buffer is "
                         r"([0-9]+)\s+(B|KiB|MiB|GiB)\b", line)
        if match is None or match[1] in sizes or int(match[2]) == 0:
            raise LiveError("invalid or ambiguous logcat buffer sizes")
        sizes[match[1]] = int(match[2]) * units[match[3]]
    if not sizes:
        raise LiveError("logcat buffer sizes missing")
    return sizes


def _restore_logcat_buffers(sizes: dict[str, int], errors: list[str]) -> None:
    """Restore every captured buffer and confirm the sizes by readback."""
    for name, size in sizes.items():
        try:
            adb("logcat", "-b", name, "-G", str(size))
        except LiveError as error:
            errors.append(f"logcat buffer restore ({name}): {error}")
    try:
        restored = _logcat_buffer_sizes()
        if restored != sizes:
            raise LiveError(f"expected {sizes}, found {restored}")
    except LiveError as error:
        errors.append(f"logcat buffer restore verification: {error}")


def _tap_timeout(timeout: float, deadline: float | None) -> float:
    """Clamp a command timeout to the remaining tap dispatch budget."""
    if deadline is None:
        return timeout
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise LiveError("tap dispatch deadline expired")
    return min(timeout, remaining)


def dump_ui(
    *, deadline: float | None = None,
) -> tuple[ET.Element | None, bytes]:
    """Return a fresh parsed hierarchy and its unmodified bytes."""
    adb("shell", f"rm -f {UI_DUMP} && uiautomator dump {UI_DUMP}",
        timeout=_tap_timeout(15, deadline))
    try:
        result = subprocess.run(
            [*adb_base(), "exec-out", "cat", UI_DUMP], capture_output=True,
            timeout=_tap_timeout(10, deadline), check=False)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise LiveError("command unavailable: adb") from error
    xml = result.stdout
    if result.returncode != 0:
        return None, xml
    try:
        return ET.fromstring(xml), xml
    except (ET.ParseError, LookupError, ValueError):
        return None, xml


def _parse_bounds(bounds: str) -> tuple[int, int, int, int] | None:
    """Read a non-empty [l,t][r,b] bounds rectangle."""
    match = BOUNDS_RE.fullmatch(bounds)
    if match is None:
        return None
    left, top, right, bottom = (int(group) for group in match.groups())
    if left >= right or top >= bottom:
        return None
    return left, top, right, bottom


def _bounds_center(bounds: str) -> tuple[int, int] | None:
    """Return the midpoint of a [l,t][r,b] bounds string."""
    rect = _parse_bounds(bounds)
    if rect is None:
        return None
    left, top, right, bottom = rect
    return ((left + right) // 2, (top + bottom) // 2)


def find_and_tap(text: str, activity: str) -> tuple[int, int] | None:
    """Tap an exact Mirax UI node only while its window stays focused."""
    window = _require_activity_focus(activity)
    root, _ = dump_ui()
    if root is None:
        return None
    for node in root.iter("node"):
        if (node.attrib.get("package") == PACKAGE
                and node.attrib.get("text") == text):
            center = _bounds_center(node.attrib.get("bounds", ""))
            if center is not None:
                _require_activity_focus(activity, window)
                adb("shell", "input", "tap",
                    str(center[0]), str(center[1]))
                return center
    return None


def ui_contains_text(text: str) -> bool:
    """Check whether any UI node contains the text."""
    root, _ = dump_ui()
    if root is None:
        return False
    for node in root.iter("node"):
        if text.lower() in node.attrib.get("text", "").lower():
            return True
    return False


def surface_center(run_dir: Path, picture_window: str, *,
                   expected_center: tuple[int, int] | None = None,
                   deadline: float | None = None) -> tuple[int, int]:
    """Verify the tagged surface, with no late retry once input is pinned."""
    focus_log: list[str] = []
    dumps: list[bytes] = []
    try:
        for attempt in (1, 2) if expected_center is None else (1,):
            if attempt == 2:
                time.sleep(1.0)
            focus_log.append(f"[before dump {attempt}]")
            if attempt == 1 and expected_center is None:
                focus_log.append(f"mCurrentFocus={picture_window}")
            else:
                _require_activity_focus("PictureActivity", picture_window,
                                        focus_log=focus_log, deadline=deadline)
            try:
                root, xml = dump_ui(deadline=deadline)
            except LiveError as error:
                focus_log.append(f"[dump {attempt} no XML] {error}")
                raise
            dumps.append(xml)
            focus_log.append(f"[after dump {attempt}]")
            _require_activity_focus("PictureActivity", picture_window,
                                    focus_log=focus_log, deadline=deadline)
            if root is None or root.tag != "hierarchy":
                break
            nodes = list(root.iter("node"))
            surfaces: list[ET.Element] = []
            for node in nodes:
                cls = node.get("class", "")
                resource_id = node.get("resource-id", "")
                if ("dialog" in cls.lower() or resource_id in (
                        "android:id/parentPanel", "android:id/alertTitle")):
                    raise LiveError("dialog present in Mirax input hierarchy")
                if resource_id.startswith(f"{PACKAGE}:id/"):
                    name = resource_id.split("/", 1)[1].lower()
                    name = name.replace("_", "")
                    if "controlpanel" in name or "overlay" in name:
                        raise LiveError("Mirax control panel/overlay present")
                if (node.get("package") == PACKAGE
                        and resource_id == f"{PACKAGE}:id/picture_surface"):
                    surfaces.append(node)
            if not surfaces:
                continue
            if len(surfaces) != 1:
                break
            surface = surfaces[0]
            bounds = _parse_bounds(surface.get("bounds", ""))
            if (surface.get("class") not in (
                    "android.view.View", "android.view.SurfaceView")
                    or surface.get("enabled") != "true"
                    or surface.get("clickable") != "true" or bounds is None):
                break
            left, top, right, bottom = bounds
            center = ((left + right) // 2, (top + bottom) // 2)
            x, y = expected_center or center
            if (math.dist(center, (x, y)) > SURFACE_CENTER_MAX_DRIFT_PX
                    or not (left <= x < right and top <= y < bottom)):
                raise LiveError("Mirax surface bounds changed during dispatch")
            # The panel has an untagged clickable scrim above the surface.
            for node in nodes:
                if (node.get("package") == PACKAGE
                        and node.get("clickable") == "true"
                        and surface not in node.iter("node")):
                    cover = _parse_bounds(node.get("bounds", ""))
                    if (cover is None
                            or (cover[0] <= x < cover[2]
                                and cover[1] <= y < cover[3])):
                        raise LiveError("Mirax control covers surface input")
            return center
        raise LiveError("Mirax SurfaceView not verified for input")
    except LiveError as error:
        for index, xml in enumerate(dumps, 1):
            suffix = f".{index}" if len(dumps) == 2 else ""
            (run_dir / f"surface_lookup_fail{suffix}.xml").write_bytes(xml)
        focus_log.append(f"[refused] {error}")
        (run_dir / "surface_lookup_focus.txt").write_text(
            "\n".join(focus_log) + "\n", encoding="utf-8")
        raise


def get_p2p_state() -> dict[str, bool]:
    """Return P2P group state from dumpsys wifip2p."""
    out = adb_quiet("shell", "dumpsys", "wifip2p")
    formed = ("groupFormed: true" in out or "groupFormed=true" in out)
    return {"group_formed": formed, "mgroup_null": "mGroup null" in out}


def _session_prefs() -> tuple[str, str]:
    """Return the session prefs text and its SHA-256 from one read."""
    prefs = adb("shell",
                f"run-as {PACKAGE} cat shared_prefs/mirax_session.xml")
    return prefs, hashlib.sha256(prefs.encode("utf-8")).hexdigest()


def device_identity(expected_sha: str) -> dict[str, str]:
    """Verify device and return observed identity with prefs hash."""
    serial, model = check_device_identity()
    sdk = adb("shell", "getprop", "ro.build.version.sdk").strip()
    out = adb("shell", "pm", "path", "--user", "0", PACKAGE).strip()
    match = re.fullmatch(r"package:(/data/app/.*base\.apk)", out)
    if match is None:
        raise LiveError("base APK path ambiguous")
    row = adb("shell", "sha256sum", match.group(1)).split()
    if len(row) != 2 or row[1] != match.group(1):
        raise LiveError("APK hash output invalid")
    sha = row[0].lower()
    if re.fullmatch(r"[0-9a-fA-F]{64}", expected_sha) is None:
        raise LiveError("expected APK SHA required")
    if sha != expected_sha.lower():
        raise LiveError("installed base APK SHA mismatch")
    _, prefs_sha = _session_prefs()
    return {"serial": serial, "model": model, "sdk": sdk,
            "apk_path": match.group(1), "apk_sha256": sha,
            "prefs_sha256": prefs_sha}


def check_device_identity() -> tuple[str, str]:
    """Return the observed serial and model only if both are approved."""
    serial = adb("get-serialno").strip()
    if FORBIDDEN in serial:
        raise LiveError("forbidden device attached")
    if serial != SERIAL:
        raise LiveError(f"unexpected serial: {serial!r}")
    model = adb("shell", "getprop", "ro.product.model").strip()
    if model != MODEL:
        raise LiveError(f"unexpected model: {model}")
    return serial, model


def check_display_readonly() -> None:
    """Run the read-only host display check script."""
    first = MIRAX_ROOT / "check_display_20261129.py"
    live = LIVE_BENCH / "check_display_20261129.py"
    script = first if first.is_file() else live
    if not script.is_file():
        raise LiveError("display check script missing")
    try:
        done = subprocess.run([sys.executable, str(script)],
                              capture_output=True, timeout=30,
                              check=False)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise LiveError("display check unavailable") from error
    if done.returncode != 0:
        raise LiveError("display check failed")


POWERCFG_KEYS: Final[tuple[tuple[str, str, str], ...]] = (
    ("SUB_VIDEO", "VIDEOIDLE", "video"),
    ("SUB_SLEEP", "STANDBYIDLE", "standby"),
    ("SUB_SLEEP", "HIBERNATEIDLE", "hibernate"),
)
POWERCFG_AC_ZERO_RE: Final[re.Pattern[str]] = re.compile(
    r"\s*(?:Current AC Power Setting Index|目前(?:的)?\s*AC\s*電源設定索引)"
    r"\s*[:：]\s*0x00000000\s*", re.IGNORECASE)


def _powercfg_ac_zero(sub: str, key: str) -> bool:
    """Require one unambiguous current AC index of zero from a query."""
    try:
        done = subprocess.run(
            ["pwsh", "-NoProfile", "-Command",
             f"powercfg /query SCHEME_CURRENT {sub} {key}"],
            capture_output=True, timeout=15, check=False)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise LiveError(f"powercfg {key} query unavailable") from error
    if done.returncode != 0:
        raise LiveError(f"powercfg {key} query exit code {done.returncode}")
    # Native powercfg output follows the console code page, not pwsh UTF-8.
    kernel32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
    code_page = kernel32.GetConsoleOutputCP() or kernel32.GetOEMCP()
    try:
        out = done.stdout.decode(f"cp{code_page}")
    except (LookupError, UnicodeDecodeError) as error:
        raise LiveError(
            f"powercfg {key}: invalid CP{code_page} output") from error
    # Count malformed AC lines too, so a valid row cannot mask ambiguity.
    ac_lines = [line for line in out.splitlines()
                if re.search(r"\bAC\b", line, re.ASCII | re.IGNORECASE)]
    return (len(ac_lines) == 1
            and POWERCFG_AC_ZERO_RE.fullmatch(ac_lines[0]) is not None)


def check_powercfg() -> None:
    """Require AC VIDEO/STANDBY/HIBERNATE idle == 0 without repairs."""
    for sub, key, _ in POWERCFG_KEYS:
        if not _powercfg_ac_zero(sub, key):
            raise LiveError(
                f"powercfg {key}: expected one current AC index of 0x00000000")


def make_run_dir() -> Path:
    """Create a fresh mirax_smoke run directory."""
    MIRAX_ROOT.mkdir(parents=True, exist_ok=True)
    for _ in range(8):
        path = MIRAX_ROOT / f"mirax_smoke_{secrets.token_hex(16)}"
        try:
            path.mkdir(mode=0o700, exist_ok=False)
            return path
        except FileExistsError:
            continue
    raise LiveError("run directory collision")


def qpc_frequency() -> int:
    """Return the Windows QPC frequency."""
    freq = ctypes.c_int64()
    kernel = ctypes.windll.kernel32  # type: ignore[attr-defined]
    ok = kernel.QueryPerformanceFrequency(ctypes.byref(freq))
    if not ok or freq.value <= 0:
        raise LiveError("QPC frequency unavailable")
    return int(freq.value)


def qpc_ticks() -> int:
    """Return the current Windows QPC counter."""
    now = ctypes.c_int64()
    kernel = ctypes.windll.kernel32  # type: ignore[attr-defined]
    ok = kernel.QueryPerformanceCounter(ctypes.byref(now))
    if not ok:
        raise LiveError("QPC counter unavailable")
    return int(now.value)


def qpc_to_ns(ticks: int, freq: int) -> int:
    """Convert QPC ticks to integer nanoseconds."""
    return (ticks * 1_000_000_000) // freq


def sync_pings(prefix: str, count: int = 10) -> list[QpcPing]:
    """Send sync pings over one persistent adb shell.

    Args:
        prefix: Tag prefix (B or A).
        count: Number of pings.

    Returns:
        Host QPC ping records.
    """
    freq = qpc_frequency()
    proc = subprocess.Popen(
        [*adb_base(), "shell"], stdin=subprocess.PIPE,
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        text=True, bufsize=1)
    out: list[QpcPing] = []
    try:
        if proc.stdin is None or proc.stdout is None:
            raise LiveError("adb shell pipes missing")
        for idx in range(count):
            tag = f"{prefix}_{idx:02d}"
            t0 = qpc_ticks()
            try:
                proc.stdin.write(f"log -t MIRAX_SYNC {tag}; echo OK\n")
                proc.stdin.flush()
            except (OSError, ValueError) as error:
                raise LiveError("adb shell write failed") from error
            line = ""
            while "OK" not in line:
                try:
                    line = proc.stdout.readline()
                except (OSError, ValueError) as error:
                    raise LiveError("adb shell read failed") from error
                if not line:
                    raise LiveError("adb shell lost during sync")
            t1 = qpc_ticks()
            out.append(QpcPing(tag, qpc_to_ns(t0, freq),
                               qpc_to_ns(t1, freq)))
        return out
    finally:
        try:
            proc.terminate()
            proc.wait(timeout=5)
        except (OSError, subprocess.TimeoutExpired):
            proc.kill()


def _write_json(path: Path, payload: object) -> None:
    """Write UTF-8 JSON without overwriting."""
    text = json.dumps(payload, indent=2, sort_keys=True)
    try:
        with path.open("x", encoding="utf-8") as handle:
            handle.write(text)
    except FileExistsError as error:
        raise LiveError(f"refuse to overwrite: {path.name}") from error


MODE_RE: Final[re.Pattern[str]] = re.compile(
    r"^(\d+)x(\d+)@(\d+)$")


def parse_target_mode(spec: str) -> tuple[int, int, int]:
    """Parse WxH@Hz into a width/height/refresh triple.

    Args:
        spec: Mode string like 1920x1200@60.

    Returns:
        Width, height, and refresh tuple.
    """
    match = MODE_RE.match(spec.strip())
    if match is None:
        raise ValueError(f"invalid mode: {spec}")
    return (int(match.group(1)), int(match.group(2)),
            int(match.group(3)))


def _run_extend(args: list[str], timeout: float) -> tuple[int, str]:
    """Run miracast_extend.ps1 capturing stdout.

    Args:
        args: Extra script arguments after -File.
        timeout: Command timeout in seconds.

    Returns:
        Return code and stdout text.
    """
    done = subprocess.run(
        [PS_WIN, "-NoProfile", "-ExecutionPolicy", "Bypass",
         "-File", str(EXTEND_SCRIPT), *args],
        capture_output=True, text=True, encoding="utf-8",
        errors="replace", timeout=timeout, check=False)
    return done.returncode, done.stdout


def _save_extend_json(run_dir: Path, name: str,
                      text: str) -> dict[str, object]:
    """Save extend stdout as JSON file, returning parsed dict.

    Args:
        run_dir: Run directory receiving the file.
        name: JSON file name.
        text: Raw stdout text.

    Returns:
        Parsed JSON dict.

    Raises:
        LiveError: When stdout is not a JSON object.
    """
    try:
        payload = json.loads(text)
    except json.JSONDecodeError as error:
        raise LiveError("extend output not JSON") from error
    if not isinstance(payload, dict):
        raise LiveError("extend output not JSON")
    (run_dir / name).write_text(
        json.dumps(payload, indent=2, sort_keys=True),
        encoding="utf-8")
    return payload


def _extend_miracast(
    run_dir: Path, target_mode: tuple[int, int, int] | None,
) -> str:
    """Extend to Miracast, apply mode, return device name.

    Args:
        run_dir: Run directory receiving result files.
        target_mode: Optional (w, h, hz) to apply.

    Returns:
        Miracast GDI device name.
    """
    time.sleep(1.5)
    rc, out = _run_extend(["-Action", "Extend", "-WaitSeconds", "8"],
                          timeout=60)
    payload = _save_extend_json(run_dir, "extend_result.json", out)
    status = payload.get("setStatus")
    if rc == 5 or status == 5:
        raise LiveError("extend failed: ERROR_ACCESS_DENIED")
    if rc != 0 or type(status) is not int or status != 0:
        raise LiveError(f"extend failed: rc={rc}, setStatus={status}")
    miracast = payload.get("miracast")
    if not isinstance(miracast, dict):
        raise LiveError("extend failed: no Miracast target")
    if (miracast.get("primary") is not False
            or miracast.get("baseTechnology") != 15):
        raise LiveError("extend failed: non-primary Miracast not verified")
    dev = miracast.get("deviceName")
    if not isinstance(dev, str) or not dev:
        raise LiveError("extend failed: no Miracast target")
    if target_mode is not None:
        cur = miracast.get("currentMode")
        want = (target_mode[0], target_mode[1], target_mode[2])
        have: tuple[int, int, int] | None = None
        if isinstance(cur, dict):
            try:
                have = (int(cur["width"]), int(cur["height"]),
                        int(cur["refresh"]))
            except (KeyError, TypeError, ValueError):
                have = None
        if have != want:
            w, h, hz = want
            rc2, out2 = _run_extend(
                ["-Action", "SetMode", "-Width", str(w),
                 "-Height", str(h), "-RefreshHz", str(hz)],
                timeout=60)
            _save_extend_json(run_dir, "setmode_result.json",
                              out2)
            time.sleep(2.0)
            if rc2 != 0:
                raise LiveError("setmode failed")
    return dev


def _enable_cast_input(run_dir: Path) -> dict[str, object]:
    """Toggle Cast input permission checkbox via UIA/OCR and save receipt."""
    png = run_dir / "cast_pane.png"
    done = subprocess.run(
        [PS_WIN, "-NoProfile", "-STA", "-ExecutionPolicy", "Bypass",
         "-File", str(CAST_INPUT_SCRIPT), "-TimeoutSeconds", "12",
         "-DebugPngPath", str(png)],
        capture_output=True, text=True, encoding="utf-8",
        errors="replace", timeout=35, check=False)
    raw = done.stdout.strip()
    try:
        payload = json.loads(raw) if raw else {}
    except json.JSONDecodeError:
        payload = {"raw": raw, "stderr": done.stderr.strip()}
    if not isinstance(payload, dict):
        payload = {"raw": raw}
    payload["returncode"] = done.returncode
    (run_dir / "cast_input_result.json").write_text(
        json.dumps(payload, indent=2, sort_keys=True),
        encoding="utf-8")
    return payload


def _require_activity_focus(activity: str, window: str | None = None, *,
                            focus_log: list[str] | None = None,
                            deadline: float | None = None) -> str:
    """Verify an exact focused Mirax window, optionally pinning its token."""
    output = adb("shell", "dumpsys", "window",
                 timeout=_tap_timeout(5, deadline))
    focus = re.findall(r"^\s*mCurrentFocus=([^\r\n]+)", output, re.M)
    if focus_log is not None:
        focus_log.extend([f"mCurrentFocus={value}" for value in focus]
                         or ["(no mCurrentFocus line)"])
    package = re.escape(PACKAGE)
    component = rf"{package}/(?:{package})?\.{re.escape(activity)}"
    pattern = rf"Window\{{[0-9a-fA-F]+ u0 {component}\}}"
    if len(focus) != 1 or re.fullmatch(pattern, focus[0].strip()) is None:
        raise LiveError(f"{activity} not focused for input")
    current = focus[0].strip()
    if window is not None and current != window:
        raise LiveError(f"{activity} input window changed")
    return current


def _require_picture_focus(window: str | None = None) -> str:
    """Refuse to inject UIBC stimuli into any other Android window."""
    return _require_activity_focus("PictureActivity", window)


def _dispatch_mixed_uibc(require_ownership: Callable[[], None]) -> None:
    """Stream one guarded HID report at a time, then one Android J key."""
    descriptor = bytes.fromhex(
        "05 01 09 02 A1 01 09 01 A1 00 05 09 19 01 29 03 15 00 25 01 "
        "95 03 75 01 81 02 95 01 75 05 81 03 05 01 09 30 09 31 09 38 "
        "15 81 25 7F 75 08 95 03 81 06 C0 C0")
    events = [
        ({"command": "register", "name": "Mirax bench mouse", "bus": "usb",
          "vid": 0x1209, "pid": 1, "descriptor": list(descriptor)}, 1.0),
        ({"command": "report", "report": [2, 0, 0, 0]}, 0.1),
        ({"command": "report", "report": [0, 0, 0, 0]}, 0.65),
        ({"command": "report", "report": [0, 0, 0, 1]}, 0.65),
    ]
    with subprocess.Popen(
        [*adb_base(), "shell", "-T", "hid", "-"], stdin=subprocess.PIPE,
        stdout=subprocess.DEVNULL, text=True, encoding="ascii",
    ) as mouse:
        rc = None
        try:
            if mouse.stdin is None:
                raise LiveError("HID stdin missing")
            with mouse.stdin as pipe:
                for event, delay in events:
                    if event["command"] == "report":
                        require_ownership()
                    pipe.write(json.dumps({"id": 1, **event}) + "\n")
                    pipe.flush()
                    time.sleep(delay)
        finally:
            # EOF unregisters the mouse without submitting later reports.
            try:
                rc = mouse.wait(timeout=8)
            except subprocess.TimeoutExpired:
                mouse.kill()
        if rc is None:
            raise LiveError("HID dispatch timed out")
        if rc != 0:
            raise LiveError("HID dispatch failed")
    require_ownership()
    adb("shell", "input", "keyboard", "keyevent", "KEYCODE_J", timeout=5)


def _wait_stimulus_ready(proc: subprocess.Popen[bytes], ready: Path, *,
                         timeout: float = 30) -> tuple[int, int, int]:
    """Wait for the verified HWND and physical center, or fail on exit."""
    deadline = time.monotonic() + timeout
    while proc.poll() is None:
        match = re.fullmatch(r"([1-9]\d*) (-?\d+) (-?\d+)\n",
                             _read_text(ready))
        if match is not None:
            return int(match[1]), int(match[2]), int(match[3])
        if time.monotonic() >= deadline:
            raise LiveError(f"stimulus not ready: {ready.name}")
        time.sleep(0.2)
    raise LiveError(f"stimulus exited before {ready.name}")


def _require_dispatch_ownership(proc: subprocess.Popen[bytes],
                                target: tuple[int, int, int], *,
                                mixed: bool = False,
                                check_cursor: bool = True) -> None:
    """Check the original Windows target before input."""
    if proc.poll() is not None:
        raise LiveError("stimulus exited during dispatch")
    hwnd, x, y = target
    user32 = ctypes.windll.user32  # type: ignore[attr-defined]
    owner = user32.WindowFromPhysicalPoint
    owner.argtypes = (wintypes.POINT,)
    owner.restype = wintypes.HWND
    if owner(wintypes.POINT(x, y)) != hwnd:
        raise LiveError("stimulus no longer owns its target center")
    if mixed:
        user32.GetForegroundWindow.restype = wintypes.HWND
        if user32.GetForegroundWindow() != hwnd:
            raise LiveError("stimulus lost foreground")
        cursor = wintypes.POINT()
        if check_cursor and (
                not user32.GetPhysicalCursorPos(ctypes.byref(cursor))
                or owner(cursor) != hwnd):
            raise LiveError("stimulus lost cursor ownership")


def _run_stimulus(run_dir: Path, miracast_dev: str, mixed: bool) -> str:
    """Run stimulus stages and return the verified Android window token."""
    picture_window = _require_picture_focus()
    center = surface_center(run_dir, picture_window)
    cx, cy = center
    stim = run_dir / "stimulus.json"
    ready = run_dir / "stimulus.ready"
    mixed_ready = run_dir / "stimulus.mixed.ready"
    script = Path(__file__).resolve().parent / "latency_stimulus.ps1"
    # Keep the tap pacing and leave Phase A time for fresh UI dumps.
    args = [PS_WIN, "-NoProfile", "-STA", "-ExecutionPolicy", "Bypass",
            "-File", str(script), "-OutJson", str(stim), "-ReadyFile",
            str(ready), "-UibcWindowSeconds", str(TAP_WINDOW_SECONDS),
            "-SelfPulses", "15"]
    if miracast_dev:
        args += ["-RequireSecondary", "-ExpectedDeviceName", miracast_dev]
    if mixed:
        args += ["-MixedReadyFile", str(mixed_ready),
                 "-MixedTailSeconds", str(MIXED_TAIL_SECONDS)]
    with (run_dir / "stimulus.stderr.txt").open("xb") as error_log:
        proc = subprocess.Popen(args, stdout=subprocess.DEVNULL,
                                stderr=error_log)
    original_cursor: wintypes.POINT | None = None
    try:
        target = _wait_stimulus_ready(proc, ready)
        adb("shell", "log", "-t", "MIRAX_STIM", "TAP_START")
        freq = qpc_frequency()
        taps: list[dict[str, object]] = []
        for idx in range(TAP_COUNT):
            deadline = time.monotonic() + TAP_DISPATCH_TIMEOUT_SECONDS
            surface_center(run_dir, picture_window, expected_center=center,
                           deadline=deadline)
            _require_dispatch_ownership(proc, target)
            tick = qpc_ticks()
            adb("shell", "input", "touchscreen", "tap", str(cx), str(cy),
                timeout=_tap_timeout(TAP_DISPATCH_TIMEOUT_SECONDS, deadline))
            taps.append({"index": idx, "qpc_ns": qpc_to_ns(tick, freq)})
            time.sleep(TAP_PACE_SECONDS)
        adb("shell", "log", "-t", "MIRAX_STIM", "TAP_END")
        # Snapshot before the Mixed phase can evict Phase A marks.
        (run_dir / TAP_LOG_NAME).write_text(
            adb("logcat", "-d", "-v", "monotonic", "MiraxUibc:V",
                "MIRAX_SYNC:I", "MIRAX_STIM:I", "*:S", timeout=30),
            encoding="utf-8")
        _write_json(run_dir / "tap_dispatch.json", taps)
        if mixed:
            rc = None
            try:
                target = _wait_stimulus_ready(
                    proc, mixed_ready, timeout=TAP_WINDOW_SECONDS + 30)
                _require_picture_focus(picture_window)
                _require_dispatch_ownership(proc, target, mixed=True,
                                            check_cursor=False)
                # Own the move and recovery outside the killable stimulus.
                user32 = ctypes.windll.user32  # type: ignore[attr-defined]
                cursor = wintypes.POINT()
                if not user32.GetPhysicalCursorPos(ctypes.byref(cursor)):
                    raise LiveError("stimulus cursor position unavailable")
                original_cursor = cursor
                if not user32.SetPhysicalCursorPos(target[1], target[2]):
                    raise LiveError("stimulus cursor positioning failed")

                def require_mixed_ownership() -> None:
                    """Check Android surface and Windows cursor ownership."""
                    surface_center(run_dir, picture_window,
                                   expected_center=center)
                    _require_dispatch_ownership(proc, target, mixed=True)

                require_mixed_ownership()
                _dispatch_mixed_uibc(require_mixed_ownership)
            finally:
                # Give PowerShell time for the full Mixed tail after refusal.
                try:
                    rc = proc.wait(timeout=MIXED_TAIL_SECONDS + 10)
                except subprocess.TimeoutExpired:
                    pass
            if rc is None:
                raise LiveError("stimulus timeout")
        else:
            rc = proc.wait(timeout=TAP_WINDOW_SECONDS + 30)
        if rc != 0 or not stim.is_file():
            raise LiveError("stimulus failed; see stimulus.stderr.txt")
        return picture_window
    except subprocess.TimeoutExpired as error:
        raise LiveError("stimulus timeout") from error
    finally:
        try:
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=5)
        finally:
            if original_cursor is not None and not user32.SetPhysicalCursorPos(
                    original_cursor.x, original_cursor.y):
                message = "stimulus cursor restoration failed"
                if sys.exception() is None:
                    raise LiveError(message)
                print(message, file=sys.stderr)


def _recover_connection(worker: threading.Thread, errors: list[str], *,
                        picture_window: str | None,
                        baseline_prefs_sha: str) -> None:
    """Collect FIN via guarded UI and verify broadcast prefs were restored."""
    if picture_window is not None:
        try:
            _require_picture_focus(picture_window)
            adb_quiet("shell", "input", "keyevent", "KEYCODE_BACK")
            time.sleep(0.9)
            if find_and_tap("End connection", "PictureActivity") is not None:
                time.sleep(0.8)
                find_and_tap("End connection", "PictureActivity")
        except LiveError as error:
            errors.append(f"picture cleanup: {error}")
    worker.join(timeout=12)
    for attempt in range(1, 6):
        try:
            adb_quiet("shell", "am", "start", "-W", "-n",
                      f"{PACKAGE}/{PACKAGE}.MainActivity", timeout=5)
            time.sleep(1.5)
            if find_and_tap("Stop broadcast", "MainActivity") is not None:
                time.sleep(1.5)
            break
        except LiveError as error:
            if attempt == 5:
                errors.append(f"broadcast cleanup: {error}")
    worker.join(timeout=8)
    try:
        prefs, prefs_sha = _session_prefs()
        if prefs_sha != baseline_prefs_sha:
            raise LiveError("prefs hash differs from baseline")
        root = ET.fromstring(prefs)
        flags = root.findall("*[@name='advertising_enabled']")
        if (root.tag != "map" or len(flags) != 1 or flags[0].tag != "boolean"
                or flags[0].get("value") != "false"):
            raise LiveError("advertising_enabled not verified false")
    except (LiveError, ET.ParseError) as error:
        errors.append(f"broadcast prefs verification: {error}")


def _restore_topology(run_dir: Path) -> None:
    """Restore the snapshot and verify the sole physical display."""
    rc, out = _run_extend(["-Action", "Restore", "-SnapshotPath",
                           str(run_dir / "topology_pre.json")], timeout=60)
    restored = _save_extend_json(run_dir, "topology_restore.json", out)
    status = restored.get("status")
    active_paths = restored.get("activePaths")
    if (rc != 0 or type(status) is not int or status != 0
            or type(active_paths) is not int or active_paths != 1):
        raise LiveError(f"topology restore not verified: rc={rc}, "
                        f"status={status}, activePaths={active_paths}")
    rc, out = _run_extend(["-Action", "InspectMiracast"], timeout=60)
    post = _save_extend_json(run_dir, "topology_post.json", out)
    paths = post.get("paths")
    if (rc != 0 or post.get("activePaths") != 1
            or post.get("miracast", True) is not None
            or not isinstance(paths, list) or len(paths) != 1
            or not isinstance(paths[0], dict)
            or paths[0].get("friendlyName") != "HDP-V104"
            or paths[0].get("active") is not True
            or paths[0].get("primary") is not True):
        raise LiveError("topology restore did not leave sole primary HDP-V104")


def _cleanup_live_device(run_dir: Path, errors: list[str], *,
                         force_stop: bool, restore: bool) -> None:
    """Attempt every owned cleanup step and retain failures independently."""
    steps = [
        ("reverse removal", ("reverse", "--remove-all")),
        ("sentinel removal", ("shell", "-T",
                              f"run-as {PACKAGE} rm -f {SENTINEL}")),
        ("UI dump removal", ("shell", f"rm -f {UI_DUMP}")),
        ("reverse verification", ("reverse", "--list")),
        ("sentinel verification", ("shell", "-T", f"run-as {PACKAGE} sh -c "
                                   f"'test ! -e {SENTINEL} && "
                                   f"test ! -L {SENTINEL}'")),
    ]
    if force_stop:
        steps.insert(0, ("app stop", ("shell", "am", "force-stop", PACKAGE)))
    for step, args in steps:
        try:
            out = adb(*args)
            if args == ("reverse", "--list") and out.strip():
                raise LiveError("adb reverse list is not empty")
        except LiveError as error:
            errors.append(f"{step}: {error}")
    if restore:
        try:
            _restore_topology(run_dir)
        except (LiveError, OSError, subprocess.SubprocessError) as error:
            errors.append(f"topology recovery: {error}")
    try:
        p2p = adb("shell", "dumpsys", "wifip2p")
        (run_dir / "p2p_post.txt").write_text(p2p, encoding="utf-8")
        states = re.findall(r"(?m)^\s*curState\s*=\s*(\w+)\s*$", p2p)
        groups = re.findall(r"(?m)^\s*mGroup[ \t]+([^\r\n]+)", p2p)
        formed = re.findall(r"\bgroupFormed\s*[:=]\s*(true|false)\b", p2p)
        if (set(states) != {"InactiveState"} or set(formed) != {"false"}
                or {group.strip() for group in groups} != {"null"}):
            raise LiveError("P2P inactivity not verified")
    except (LiveError, OSError) as error:
        errors.append(f"P2P recovery: {error}")


def live_run(label: str, expected_sha: str, *,
             extend_mode: bool = False,
             target_mode: tuple[int, int, int] | None = None,
             enable_cast_input: bool = False,
             ) -> Path:
    """Run one guarded latency trial and return latency_report.json.

    Args:
        label: Human label recorded in outputs.
        expected_sha: Required base APK SHA-256.
        extend_mode: Enable Extend topology control.
        target_mode: Optional (w, h, hz) Miracast mode.
        enable_cast_input: Enable Cast permission and test all input classes
            when running in Extend mode.

    Returns:
        Path to latency_report.json.
    """
    dev_pre = device_identity(expected_sha)
    check_display_readonly()
    check_powercfg()
    run_dir = make_run_dir()
    mixed = extend_mode and enable_cast_input
    token = secrets.token_bytes(16)
    trace_tmp = TEMP_ROOT / f"trace_{secrets.token_hex(16)}.csv"
    trace_partial = trace_tmp.with_suffix(".incomplete.csv")
    server: socket.socket | None = None
    peer: socket.socket | None = None
    stopping = threading.Event()
    trace_ready = False
    errors: list[str] = []
    cleanup_errors: list[str] = []
    logcat_sizes: dict[str, int] | None = None

    def accept() -> None:
        """Accept one collector peer and promote its CSV."""
        nonlocal peer, trace_ready
        assert server is not None
        deadline = time.monotonic() + 120
        try:
            while not stopping.is_set():
                try:
                    conn, _ = server.accept()
                except TimeoutError:
                    if time.monotonic() >= deadline:
                        raise
                    continue
                with conn:
                    peer = conn
                    if not stopping.is_set():
                        collect(conn, token, trace_tmp, require_grant=False)
                        trace_ready = True
                return
        except (IncompleteTrace, OSError, ValueError) as error:
            if not stopping.is_set():
                errors.append(f"collector: {type(error).__name__}: {error}")

    owns_device_cleanup = False
    session_started = False
    recovered = False
    worker_started = False
    snap_saved = False
    failure: BaseException | None = None
    miracast_dev = ""
    try:
        _write_json(run_dir / "run_mode.json",
                    {"mixed": mixed, "guard_version": GUARD_VERSION})
        (run_dir / "label.txt").write_text(label, encoding="utf-8")
        server = socket.socket()
        if sys.platform == "win32":
            server.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        server.bind(("127.0.0.1", PORT))
        server.listen(1)
        owns_device_cleanup = True
        server.settimeout(1.0)
        worker = threading.Thread(target=accept, daemon=True)
        if trace_tmp.exists() or trace_partial.exists():
            raise LiveError("collector path already exists")
        pre = run_dir / "topology_pre.json"
        src, _ = _run_extend(["-Action", "Snapshot", "-SnapshotPath",
                              str(pre)], timeout=60)
        if src != 0 or not pre.is_file():
            raise LiveError("topology snapshot failed")
        snap_saved = True
        session_started = True
        adb_quiet("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        adb_quiet("shell", "wm", "dismiss-keyguard")
        adb_quiet("shell", "am", "force-stop", PACKAGE)
        adb_quiet("reverse", "--remove-all")
        adb_quiet("shell", "-T", f"run-as {PACKAGE} rm -f {SENTINEL}")
        adb_quiet("shell", f"rm -f {UI_DUMP}")
        # Enlarge before clearing or the Mixed tail can evict Phase A marks.
        try:
            logcat_sizes = _logcat_buffer_sizes()
            adb("logcat", "-G", f"{LOGCAT_BUFFER_MIB}M")
            resized = _logcat_buffer_sizes()
            expected = dict.fromkeys(logcat_sizes, LOGCAT_BUFFER_MIB * 1024**2)
            if resized != expected:
                raise LiveError(f"expected {expected}, found {resized}")
        except LiveError as error:
            message = f"logcat buffer resize: {error}"
            cleanup_errors.append(message)
            raise LiveError(f"{message}; artifacts: {run_dir}") from error
        adb_quiet("logcat", "-c")
        worker.start()
        worker_started = True
        adb("reverse", f"tcp:{PORT}", f"tcp:{PORT}")
        hexed = token.hex()
        if re.fullmatch(r"[0-9a-f]{32}", hexed) is None:
            raise LiveError("collector token invalid")
        adb("shell", "-T", f"run-as {PACKAGE} sh -c 'set -e; umask 077;"
            f" mkdir -p files; set -C; cat > {SENTINEL};"
            f" test $(wc -c < {SENTINEL}) -eq 32'",
            input_text=hexed)
        if adb("shell", "-T",
               f"run-as {PACKAGE} cat {SENTINEL}") != hexed:
            raise LiveError("sentinel verification failed")
        adb("shell", "am", "start", "-n",
            f"{PACKAGE}/{PACKAGE}.MainActivity")
        time.sleep(2.0)
        _require_activity_focus("MainActivity")
        if not ui_contains_text("Stop broadcast"):
            tapped = find_and_tap("Start broadcast", "MainActivity")
            if tapped is None:
                raise LiveError("Start broadcast control missing")
            for _ in range(15):
                time.sleep(0.5)
                if (ui_contains_text("Stop broadcast")
                        or ui_contains_text("Broadcasting")):
                    break
            else:
                raise LiveError("UI did not transition to Broadcasting")
        time.sleep(2.5)
        run_cmd([PS_WIN, "-NoProfile", "-STA", "-ExecutionPolicy",
                 "Bypass", "-File", str(CAST_SCRIPT), "-TargetName",
                 MODEL, "-TimeoutSeconds", "35"], timeout=120)
        deadline = time.monotonic() + 90
        formed = False
        peer_at: float | None = None
        while time.monotonic() < deadline:
            focus = adb("shell", "dumpsys", "window")
            if get_p2p_state()["group_formed"]:
                formed = True
            picture = "PictureActivity" in focus
            if peer is not None and peer_at is None:
                peer_at = time.monotonic()
            if picture and formed and peer is not None:
                break
            # P2P may lag; cast-ok + peer 15s still proceeds.
            if (picture and peer_at is not None
                    and time.monotonic() - peer_at > 15):
                break
            time.sleep(2)
        else:
            raise LiveError("PictureActivity/P2P/collector not ready")
        p2p_group_formed = formed
        hand = adb("logcat", "-d", "-v", "monotonic",
                   "MiraxSink:V", "MiraxH264:V", "MiraxUibc:V",
                   "MiraxTraceControl:V", "MiraxTraceExport:V", "*:S",
                   timeout=30)
        (run_dir / "logcat_handshake.txt").write_text(hand,
                                                      encoding="utf-8")
        if extend_mode:
            miracast_dev = _extend_miracast(run_dir, target_mode)
        stimulus_error: str | None = None
        if enable_cast_input:
            cast = _enable_cast_input(run_dir)
            if mixed and (cast.get("returncode") != 0
                          or cast.get("enabled") is not True
                          or cast.get("finalState") != "On"):
                stimulus_error = "Cast input not verified"
            time.sleep(0.8)
        before = sync_pings("B", 10)
        _write_json(run_dir / "qpc_before.json",
                    [{"tag": p.tag, "t0_qpc_ns": p.t0_qpc_ns,
                      "t1_qpc_ns": p.t1_qpc_ns} for p in before])
        picture_window = None
        if stimulus_error is None:
            try:
                picture_window = _run_stimulus(run_dir, miracast_dev, mixed)
            except (LiveError, OSError) as error:
                stimulus_error = f"stimulus: {error}"
        if stimulus_error is not None:
            errors.append(stimulus_error)
            _write_json(run_dir / "stimulus_error.json",
                        {"error": stimulus_error})
        after = sync_pings("A", 10)
        _write_json(run_dir / "qpc_after.json",
                    [{"tag": p.tag, "t0_qpc_ns": p.t0_qpc_ns,
                      "t1_qpc_ns": p.t1_qpc_ns} for p in after])
        full = adb("logcat", "-d", "-v", "monotonic", "MiraxSink:V",
                   "MiraxH264:V", "MiraxUibc:V", "MiraxTouch:V",
                   "MIRAX_SYNC:I", "MIRAX_STIM:I", "*:S", timeout=30)
        (run_dir / "logcat_monotonic.txt").write_text(full,
                                                      encoding="utf-8")
        _recover_connection(worker, errors, picture_window=picture_window,
                            baseline_prefs_sha=dev_pre["prefs_sha256"])
        recovered = True
        if not trace_ready or not trace_tmp.is_file():
            raise LiveError("trace CSV missing after FIN")
        trace_tmp.replace(run_dir / "trace.csv")
        dev_post = device_identity(expected_sha)
        prefs_unchanged = dev_pre["prefs_sha256"] == dev_post["prefs_sha256"]
        summary = {"status": "complete", "errors": errors,
                   "label": label, "device_pre": dev_pre,
                   "device_post": dev_post,
                   "prefs_unchanged": prefs_unchanged,
                   "p2p_group_formed": p2p_group_formed}
        if extend_mode:
            summary["extend_mode"] = True
            if target_mode is not None:
                summary["target_mode"] = list(target_mode)
    except BaseException as error:
        failure = error
    finally:
        stopping.set()
        if peer is not None:
            try:
                peer.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass  # The peer may already have closed; check the worker.
        if logcat_sizes is not None:
            _restore_logcat_buffers(logcat_sizes, cleanup_errors)
        if owns_device_cleanup:
            _cleanup_live_device(run_dir, cleanup_errors, restore=snap_saved,
                                 force_stop=session_started and not recovered)
        if server is not None:
            try:
                server.close()
            except OSError as error:
                cleanup_errors.append(f"collector listener cleanup: {error}")
        if worker_started:
            worker.join(timeout=5)
            if worker.is_alive():
                cleanup_errors.append("collector worker did not stop")
            else:
                # Keep raw failed traces without promoting them as complete.
                for source, name in ((trace_tmp, "trace.csv"),
                                     (trace_partial, "trace.incomplete.csv")):
                    try:
                        if source.is_file():
                            source.replace(run_dir / name)
                    except OSError as error:
                        cleanup_errors.append(f"collector spool: {error}")
        for name in ("stimulus.ready", "stimulus.mixed.ready"):
            try:
                (run_dir / name).unlink(missing_ok=True)
            except OSError as error:
                cleanup_errors.append(f"{name} cleanup: {error}")
    report_path = run_dir / "latency_report.json"
    if failure is None and not cleanup_errors:
        try:
            # Canonical analysis requires this receipt. Publish it only after
            # cleanup, and withdraw it if analysis or another gate fails.
            _write_json(run_dir / "summary.json", summary)
            report = analyze_run_dir(run_dir)
            _write_json(report_path, report)
            uibc = report["uibc_rtt"]
            assert isinstance(uibc, dict)
            if stimulus_error is not None:
                raise LiveError(f"{stimulus_error}; artifacts: {run_dir}")
            if errors or uibc["status"] != "ok":
                raise LiveError(f"UIBC verification failed: {uibc['status']}, "
                                f"missing={uibc['missing_input_classes']}; "
                                f"artifacts: {run_dir}")
            if not prefs_unchanged:
                raise LiveError("post-run prefs hash differs from baseline; "
                                f"artifacts: {run_dir}")
            completion_error = _completion_error(run_dir, report)
            if completion_error is not None:
                raise LiveError(f"{completion_error}; artifacts: {run_dir}")
        except BaseException as error:
            failure = error
    if failure is not None or cleanup_errors:
        original = (None if failure is None else
                    f"{type(failure).__name__}: {failure}")
        try:
            (run_dir / "summary.json").unlink(missing_ok=True)
        except OSError as error:
            cleanup_errors.append(f"summary.json withdrawal: {error}")
        failure_path = run_dir / "run_failure.json"
        if not failure_path.exists():
            _write_json(failure_path, {"error": original, "errors": errors,
                                       "cleanup_errors": cleanup_errors})
        if failure is not None:
            raise failure
        details = "; ".join(cleanup_errors)
        raise LiveError(f"cleanup failed: {details}; artifacts: {run_dir}")
    return report_path


def main(argv: list[str] | None = None) -> int:
    """CLI entry for analyze-only or guarded live mode."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--analyze-only", type=Path, default=None)
    parser.add_argument("--label", type=str, default=None)
    parser.add_argument("--expected-apk-sha", type=str, default=None)
    parser.add_argument("--extend-mode", action="store_true")
    parser.add_argument("--target-mode", type=str, default=None)
    parser.add_argument("--enable-cast-input", action="store_true")
    args = parser.parse_args(argv)
    if args.analyze_only is not None:
        try:
            report = analyze_run_dir(args.analyze_only)
            _write_json(args.analyze_only / "latency_report.reanalysis.json",
                        report)
            completion_error = _completion_error(args.analyze_only, report)
        except (LiveError, OSError, ValueError) as error:
            print(f"analysis failed: {error}", file=sys.stderr)
            return 1
        uibc = report["uibc_rtt"]
        assert isinstance(uibc, dict)
        print(json.dumps({"frames": report["frames"],
                          "spikes": report["spikes"],
                          "uibc_status": uibc["status"]}))
        if completion_error is not None:
            print(f"analysis not accepted: {completion_error}",
                  file=sys.stderr)
        return int(completion_error is not None or uibc["status"] != "ok")
    if not args.label or not args.expected_apk_sha:
        parser.error("live mode requires --label and --expected-apk-sha")
    mode: tuple[int, int, int] | None = None
    if args.target_mode is not None:
        try:
            mode = parse_target_mode(args.target_mode)
        except ValueError:
            parser.error(f"invalid --target-mode: {args.target_mode}")
    try:
        out = live_run(args.label, args.expected_apk_sha,
                       extend_mode=args.extend_mode,
                       target_mode=mode,
                       enable_cast_input=args.enable_cast_input)
    except (LiveError, OSError, subprocess.SubprocessError) as error:
        print(f"live failed: {error}", file=sys.stderr)
        return 1
    print(str(out))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
