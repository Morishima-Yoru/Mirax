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
from dataclasses import dataclass
from pathlib import Path
from statistics import median
from typing import Final

from trace_collector import PORT, TEMP_ROOT, collect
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
UIBC_RE: Final[re.Pattern[str]] = re.compile(r"wrote (\d+) bytes")
SYNC_RE: Final[re.Pattern[str]] = re.compile(r"\b([BA]_\d{2})\b")
HAND_NAME: Final[str] = "logcat_handshake.txt"
MONO_NAME: Final[str] = "logcat_monotonic.txt"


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


@dataclass(frozen=True)
class LogcatEvents:
    """Parsed monotonic logcat anchors and marks."""

    first_rtp_mono_ns: int | None
    uibc_writes: list[UibcWriteEvent]
    sync_marks: dict[str, int]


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
        First RTP anchor, UIBC writes, and sync marks.
    """
    first_rtp: int | None = None
    writes: list[UibcWriteEvent] = []
    marks: dict[str, int] = {}
    for line in text.splitlines():
        match = LOGCAT_RE.match(line)
        if match is None:
            continue
        mono = int(match.group(1)) * 1_000_000_000
        mono += int(match.group(2)) * 1_000_000
        tag, msg = match.group(3), match.group(4)
        if tag == "MiraxSink" and "first RTP packet" in msg:
            if first_rtp is None:
                first_rtp = mono
        elif tag == "MiraxUibc":
            found = UIBC_RE.search(msg)
            if found is not None:
                writes.append(UibcWriteEvent(mono, int(found.group(1))))
        elif tag == "MIRAX_SYNC":
            sync = SYNC_RE.search(msg)
            if sync is not None and sync.group(1) not in marks:
                marks[sync.group(1)] = mono
    return LogcatEvents(first_rtp, writes, marks)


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
    max_rtt_ms: float = 1000.0,
) -> dict[str, object]:
    """Match UIBC gestures to visual spikes on one Android clock.

    Args:
        uibc_writes: Raw UIBC write events.
        spikes: Visual spike frames.
        anchor_offset_ns: Logcat-to-trace offset.
        group_gap_ms: Gap splitting tap gestures.
        max_rtt_ms: Maximum round-trip window.

    Returns:
        RTT report with per-stage summaries.
    """
    report = _report_base()
    if anchor_offset_ns is None:
        report.update({"status": "unanchored", "samples": 0})
        return report
    ordered = sorted(uibc_writes, key=lambda w: w.mono_ns)
    # Group chained writes (down+move+up) by gap; first write is gesture t0.
    grouped: list[int] = []
    prev: int | None = None
    for write in ordered:
        if prev is None or write.mono_ns - prev > group_gap_ms * 1e6:
            grouped.append(write.mono_ns)
        prev = write.mono_ns
    ranked = sorted(
        (s for s in spikes if s.first_rtp_ns is not None
         and s.surface_rendered_ns is not None),
        key=lambda s: int(s.first_rtp_ns or 0))
    to_rtp: list[float] = []
    to_pes: list[float] = []
    to_cin: list[float] = []
    to_surf: list[float] = []
    pipe: list[float] = []
    dwell: list[float] = []
    matched = 0
    window_ns = int(max_rtt_ms * 1e6)
    for mono in grouped:
        base = mono + anchor_offset_ns
        hit: PesFrame | None = None
        for spike in ranked:
            first = int(spike.first_rtp_ns or 0)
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
        "status": "ok", "samples": matched,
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


def analyze_run_dir(run_dir: Path) -> dict[str, object]:
    """Analyze an existing run directory offline.

    Args:
        run_dir: Directory with trace.csv and logcat files.

    Returns:
        Latency report dict; also writes latency_report.json.
    """
    trace_csv = run_dir / "trace.csv"
    events = parse_monotonic_logcat(_read_text(run_dir / MONO_NAME))
    if events.first_rtp_mono_ns is None:
        early = parse_monotonic_logcat(_read_text(run_dir / HAND_NAME))
        if early.first_rtp_mono_ns is not None:
            events = LogcatEvents(early.first_rtp_mono_ns,
                                  events.uibc_writes, events.sync_marks)
    frames = extract_pes_frames(trace_csv)
    spikes = detect_visual_spikes(frames)
    anchor = compute_clock_anchor(first_rtp_trace_ns(trace_csv),
                                  events.first_rtp_mono_ns)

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
    win_uibc_count: int | None = None
    stim_path = run_dir / "stimulus.json"
    if stim_path.is_file():
        stim = json.loads(stim_path.read_text(encoding="utf-8-sig"))
        win_uibc_count = len(stim.get("uibc_events", []))
        for item in stim.get("self_events", []):
            presents.append(WinPresentEvent(int(item["index"]),
                                            int(item["present_qpc_ns"])))
    if win_uibc_count == 0:
        uibc = _report_base()
        uibc.update({"status": "win_uibc_input_not_received", "samples": 0,
                     "uibc_writes_observed": len(events.uibc_writes),
                     "win_uibc_events": 0, "anchor_offset_ns": anchor})
    else:
        uibc = match_uibc_rtt(events.uibc_writes, spikes, anchor)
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
                   "trace_summary": traced})
    (run_dir / "latency_report.json").write_text(
        json.dumps(report, indent=2, sort_keys=True), encoding="utf-8")
    return report


class LiveError(Exception):
    """A live guard or device operation failed."""


def adb_base() -> list[str]:
    """Return the ADB selector honoring MIRAX_TRANSPORT override."""
    override = os.environ.get("MIRAX_TRANSPORT", "").strip()
    if override:
        if FORBIDDEN in override:
            raise LiveError("forbidden device override")
        if re.fullmatch(r"\d+", override) is not None:
            return ["adb", "-t", override]
        return ["adb", "-s", override]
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


def dump_ui() -> ET.Element | None:
    """Dump the device UI hierarchy via UIAutomator."""
    adb_quiet("shell", f"uiautomator dump {UI_DUMP}", timeout=15)
    xml_text = adb_quiet("shell", f"cat {UI_DUMP}", timeout=10)
    idx = xml_text.find("<?xml")
    if idx < 0:
        idx = xml_text.find("<hierarchy")
    if idx < 0:
        return None
    try:
        return ET.fromstring(xml_text[idx:])
    except ET.ParseError:
        return None


def _bounds_center(bounds: str) -> tuple[int, int] | None:
    """Return the midpoint of a [l,t][r,b] bounds string."""
    match = BOUNDS_RE.match(bounds)
    if match is None:
        return None
    left, top, right, bottom = (int(group) for group in match.groups())
    return ((left + right) // 2, (top + bottom) // 2)


def find_and_tap(text: str) -> tuple[int, int] | None:
    """Tap the UI node whose text exactly matches."""
    root = dump_ui()
    if root is None:
        return None
    for node in root.iter("node"):
        if node.attrib.get("text", "") == text:
            center = _bounds_center(node.attrib.get("bounds", ""))
            if center is not None:
                adb("shell", "input", "tap",
                    str(center[0]), str(center[1]))
                return center
    return None


def ui_contains_text(text: str) -> bool:
    """Check whether any UI node contains the text."""
    root = dump_ui()
    if root is None:
        return False
    for node in root.iter("node"):
        if text.lower() in node.attrib.get("text", "").lower():
            return True
    return False


def surface_center() -> tuple[int, int] | None:
    """Return the SurfaceView (or root) center from UI dump."""
    root = dump_ui()
    if root is None:
        return None
    fallback: tuple[int, int] | None = None
    for node in root.iter("node"):
        cls = node.attrib.get("class", "")
        center = _bounds_center(node.attrib.get("bounds", ""))
        if center is None:
            continue
        if fallback is None:
            fallback = center
        if "SurfaceView" in cls:
            return center
    return fallback


def get_p2p_state() -> dict[str, bool]:
    """Return P2P group state from dumpsys wifip2p."""
    out = adb_quiet("shell", "dumpsys", "wifip2p")
    formed = ("groupFormed: true" in out or "groupFormed=true" in out)
    return {"group_formed": formed, "mgroup_null": "mGroup null" in out}


def device_identity(expected_sha: str) -> dict[str, str]:
    """Verify device and return identity with prefs hash."""
    serial = adb("get-serialno").strip()
    if serial == FORBIDDEN or FORBIDDEN in serial:
        raise LiveError("forbidden device attached")
    model = adb("shell", "getprop", "ro.product.model").strip()
    sdk = adb("shell", "getprop", "ro.build.version.sdk").strip()
    if model != MODEL:
        raise LiveError(f"unexpected model: {model}")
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
    prefs = adb("shell",
                f"run-as {PACKAGE} cat shared_prefs/mirax_session.xml")
    prefs_sha = hashlib.sha256(prefs.encode("utf-8")).hexdigest()
    return {"serial": SERIAL, "model": model, "sdk": sdk,
            "apk_path": match.group(1), "apk_sha256": sha,
            "prefs_sha256": prefs_sha}


def check_device_identity() -> None:
    """Refuse forbidden serials and non-9469X models."""
    serial = adb("get-serialno").strip()
    if serial == FORBIDDEN or FORBIDDEN in serial:
        raise LiveError("forbidden device attached")
    model = adb("shell", "getprop",
                "ro.product.model").strip()
    if model != MODEL:
        raise LiveError(f"unexpected model: {model}")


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
    if path.exists():
        raise LiveError(f"refuse to overwrite: {path.name}")
    path.write_text(json.dumps(payload, indent=2, sort_keys=True),
                    encoding="utf-8")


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
    rc, out = _run_extend(
        ["-Action", "Extend", "-AllowDisplaySwitchFallback",
         "-WaitSeconds", "8"], timeout=60)
    payload = _save_extend_json(run_dir, "extend_result.json", out)
    miracast = payload.get("miracast")
    if rc != 0 or not isinstance(miracast, dict):
        raise LiveError("extend failed: no Miracast target")
    if bool(miracast.get("primary")) is True:
        raise LiveError("extend failed: Miracast is primary")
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

    Returns:
        Path to latency_report.json.
    """
    check_device_identity()
    dev_pre = device_identity(expected_sha)
    check_display_readonly()
    check_powercfg()
    run_dir = make_run_dir()
    (run_dir / "label.txt").write_text(label, encoding="utf-8")
    token = secrets.token_bytes(16)
    server = socket.socket()
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", PORT))
    server.listen(1)
    server.settimeout(120.0)
    accepted: dict[str, object] = {}
    errors: list[str] = []

    def accept() -> None:
        """Accept one collector peer and promote its CSV."""
        try:
            peer, _ = server.accept()
            with peer:
                peer.settimeout(120.0)
                accepted["peer"] = True
                tmp = TEMP_ROOT / f"trace_{secrets.token_hex(16)}.csv"
                collect(peer, token, tmp, require_grant=False)
                accepted["csv"] = str(tmp)
        except (OSError, ValueError) as error:
            errors.append(f"collector: {type(error).__name__}")

    worker = threading.Thread(target=accept, daemon=True)
    p2p_group_formed = False
    snap_saved = False
    miracast_dev = ""
    try:
        if extend_mode:
            pre = run_dir / "topology_pre.json"
            src, _ = _run_extend(["-Action", "Snapshot", "-SnapshotPath",
                                  str(pre)], timeout=60)
            if src != 0 or not pre.is_file():
                raise LiveError("topology snapshot failed")
            snap_saved = True
        adb_quiet("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        adb_quiet("shell", "wm", "dismiss-keyguard")
        adb_quiet("shell", "am", "force-stop", PACKAGE)
        adb_quiet("reverse", "--remove-all")
        adb_quiet("shell", "-T", f"run-as {PACKAGE} rm -f {SENTINEL}")
        adb_quiet("shell", f"rm -f {UI_DUMP}")
        adb_quiet("logcat", "-c")
        worker.start()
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
        focus = adb("shell", "dumpsys", "window")
        if "MainActivity" not in focus:
            raise LiveError("MainActivity not foreground")
        if not ui_contains_text("Stop broadcast"):
            tapped = find_and_tap("Start broadcast")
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
            peer = bool(accepted.get("peer"))
            if peer and peer_at is None:
                peer_at = time.monotonic()
            if picture and formed and peer:
                break
            # P2P may lag; cast-ok + peer 15s still proceeds.
            if (picture and peer and peer_at is not None
                    and time.monotonic() - peer_at > 15):
                break
            time.sleep(2)
        else:
            raise LiveError("PictureActivity/P2P/collector not ready")
        if not ("PictureActivity" in focus and accepted.get("peer")):
            raise LiveError("PictureActivity/collector not ready")
        p2p_group_formed = formed
        hand = adb("logcat", "-d", "-v", "monotonic",
                   "MiraxSink:V", "MiraxH264:V", "MiraxUibc:V",
                   "MiraxTraceControl:V", "MiraxTraceExport:V", "*:S",
                   timeout=30)
        (run_dir / "logcat_handshake.txt").write_text(hand,
                                                      encoding="utf-8")
        if extend_mode:
            miracast_dev = _extend_miracast(run_dir, target_mode)
        if enable_cast_input:
            _enable_cast_input(run_dir)
            time.sleep(0.8)
        center = surface_center()
        if center is not None:
            cx, cy = center
        else:
            size = adb("shell", "wm", "size")
            match = re.search(r"(\d+)x(\d+)", size)
            cx, cy = 700, 1100
            if match is not None:
                cx = int(match.group(1)) // 2
                cy = int(match.group(2)) // 2
        before = sync_pings("B", 10)
        _write_json(run_dir / "qpc_before.json",
                    [{"tag": p.tag, "t0_qpc_ns": p.t0_qpc_ns,
                      "t1_qpc_ns": p.t1_qpc_ns} for p in before])
        stim = run_dir / "stimulus.json"
        ready = run_dir / "stimulus.ready"
        script = Path(__file__).resolve().parent / "latency_stimulus.ps1"
        stim_args = [PS_WIN, "-NoProfile", "-STA", "-ExecutionPolicy",
                     "Bypass", "-File", str(script), "-OutJson",
                     str(stim), "-ReadyFile", str(ready),
                     "-UibcWindowSeconds", "24", "-SelfPulses", "15"]
        if extend_mode:
            stim_args += ["-RequireSecondary", "-ExpectedDeviceName",
                          miracast_dev]
        proc = subprocess.Popen(
            stim_args,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            start = time.monotonic()
            while not ready.is_file():
                if time.monotonic() - start > 30:
                    raise LiveError("stimulus not ready")
                time.sleep(0.2)
            freq = qpc_frequency()
            taps: list[dict[str, object]] = []
            for idx in range(14):
                tick = qpc_ticks()
                adb("shell", "input", "tap", str(cx), str(cy))
                taps.append({"index": idx, "qpc_ns": qpc_to_ns(tick, freq)})
                time.sleep(1.5)
            _write_json(run_dir / "tap_dispatch.json", taps)
            try:
                proc.wait(timeout=120)
            except subprocess.TimeoutExpired as error:
                raise LiveError("stimulus timeout") from error
        finally:
            if proc.poll() is None:
                proc.terminate()
        after = sync_pings("A", 10)
        _write_json(run_dir / "qpc_after.json",
                    [{"tag": p.tag, "t0_qpc_ns": p.t0_qpc_ns,
                      "t1_qpc_ns": p.t1_qpc_ns} for p in after])
        full = adb("logcat", "-d", "-v", "monotonic", "MiraxSink:V",
                   "MiraxH264:V", "MiraxUibc:V", "MiraxTouch:V",
                   "MIRAX_SYNC:I", "*:S", timeout=30)
        (run_dir / "logcat_monotonic.txt").write_text(full,
                                                      encoding="utf-8")
        adb_quiet("shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(0.9)
        if find_and_tap("End connection") is not None:
            time.sleep(0.8)
            find_and_tap("End connection")
        worker.join(timeout=12)
        adb_quiet("shell", "am", "start", "-n",
                  f"{PACKAGE}/{PACKAGE}.MainActivity")
        time.sleep(1.0)
        if ui_contains_text("Stop broadcast"):
            find_and_tap("Stop broadcast")
            time.sleep(1.5)
        worker.join(timeout=8)
        adb_quiet("reverse", "--remove-all")
        adb_quiet("shell", "-T", f"run-as {PACKAGE} rm -f {SENTINEL}")
        adb_quiet("shell", f"rm -f {UI_DUMP}")
        csv_src = accepted.get("csv")
        if not isinstance(csv_src, str) or not Path(csv_src).is_file():
            raise LiveError("trace CSV missing after FIN")
        Path(csv_src).replace(run_dir / "trace.csv")
        check_device_identity()
        dev_post = device_identity(expected_sha)
        summary = {"status": "complete", "errors": errors,
                   "label": label, "device_pre": dev_pre,
                   "device_post": dev_post,
                   "prefs_unchanged": (dev_pre["prefs_sha256"]
                                       == dev_post["prefs_sha256"]),
                   "p2p_group_formed": p2p_group_formed}
        if extend_mode:
            summary["extend_mode"] = True
            if target_mode is not None:
                summary["target_mode"] = list(target_mode)
        _write_json(run_dir / "summary.json", summary)
        try:
            traced = trace_summary.summarize(run_dir)
        except (OSError, ValueError) as error:
            traced = {"error": f"{type(error).__name__}"}
        report = analyze_run_dir(run_dir)
        report["trace_summary"] = traced
        (run_dir / "latency_report.json").write_text(
            json.dumps(report, indent=2, sort_keys=True),
            encoding="utf-8")
        return run_dir / "latency_report.json"
    finally:
        if snap_saved:
            try:
                _, rout = _run_extend(
                    ["-Action", "Restore", "-SnapshotPath",
                     str(run_dir / "topology_pre.json")],
                    timeout=60)
                _save_extend_json(run_dir, "topology_restore.json",
                                  rout)
            except (LiveError, OSError, subprocess.SubprocessError):
                pass
        server.close()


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
        report = analyze_run_dir(args.analyze_only)
        print(json.dumps({"frames": report.get("frames"),
                          "spikes": report.get("spikes")}))
        return 0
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
    except LiveError as error:
        print(f"live failed: {error}", file=sys.stderr)
        return 1
    print(str(out))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
