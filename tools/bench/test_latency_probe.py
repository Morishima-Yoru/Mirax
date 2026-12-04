"""Offline unit tests for latency_probe; no adb, GUI, or live cast."""

from __future__ import annotations

import ctypes
import hashlib
import json
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from ctypes import wintypes
from pathlib import Path
from subprocess import CompletedProcess, TimeoutExpired
from typing import Final
from unittest.mock import ANY, Mock, call, patch

sys.path.insert(0, str(Path(__file__).resolve().parent))

from latency_probe import (  # noqa: E402
    FORBIDDEN,
    GUARD_VERSION,
    MODEL,
    PACKAGE,
    PORT,
    MIXED_TAIL_SECONDS,
    SENTINEL,
    SERIAL,
    TAP_COUNT,
    TAP_DISPATCH_TIMEOUT_SECONDS,
    TAP_PACE_SECONDS,
    TAP_WINDOW_SECONDS,
    UI_DUMP,
    LiveError,
    PesFrame,
    QpcPing,
    UibcWriteEvent,
    WinPresentEvent,
    _dispatch_mixed_uibc,
    _extend_miracast,
    _merged_logcat,
    _recover_connection,
    _require_dispatch_ownership,
    _require_picture_focus,
    _run_stimulus,
    _save_extend_json,
    _wait_stimulus_ready,
    adb_base,
    analyze_run_dir,
    calibrate_qpc_to_trace_clock,
    check_powercfg,
    compute_clock_anchor,
    detect_visual_spikes,
    device_identity,
    dump_ui,
    extract_pes_frames,
    main,
    match_uibc_rtt,
    match_win_calibrated_oneway,
    parse_monotonic_logcat,
    parse_target_mode,
    surface_center,
)


def _row(stage: int, clock: int, **fields: int) -> list[int]:
    """Build one 22-column trace row with defaults."""
    row = [0] * 22
    row[3] = stage
    row[5] = clock
    row[6] = fields.get("pes", -1)
    row[7] = fields.get("rtp", -1)
    row[8] = fields.get("out_pts", -1)
    row[11] = fields.get("bytes", 0)
    row[12] = fields.get("src_pts", -1)
    row[13] = fields.get("first", -1)
    row[14] = fields.get("last", -1)
    row[16] = fields.get("in_pts", -1)
    row[17] = fields.get("gen", 1)
    return row


def _write_csv(path: Path, rows: list[list[int]]) -> None:
    """Write rows with ordinals and fixed session identity."""
    lines: list[str] = []
    for ordinal, row in enumerate(rows):
        row[0] = ordinal
        row[1] = 5
        row[2] = 7
        lines.append(",".join(map(str, row)))
    path.write_text("\n".join(lines) + "\n", encoding="ascii")


class LogcatTests(unittest.TestCase):
    """Monotonic logcat anchors parse without device access."""

    def test_anchors_writes_and_sync_marks(self) -> None:
        text = "\n".join([
            "  12.400   111   222 I MiraxSink : first RTP packet seen",
            "  12.500   111   222 I MiraxUibc : writeContacts: 0 contacts",
            "  12.500   111   333 I MiraxUibc : wrote 1462 bytes (usage=1)",
            "  12.500   111   333 I MiraxUibc : wrote 200 bytes (usage=0)",
            "  12.999   111   222 I MIRAX_STIM : TAP_START",
            "  13.001   111   222 I MIRAX_SYNC : B_00",
            "  13.002   111   222 I MiraxUibc : writeContacts: 1 contacts",
            "  13.002   111   333 I MiraxUibc : wrote 18 bytes (usage=0)",
            "  13.003   111   333 I MiraxUibc : wrote 200 bytes (usage=0)",
            "  13.123   111   333 I MiraxUibc : wrote 200 bytes (usage=0)",
            "  13.999   111   222 I MIRAX_STIM : TAP_END",
            "  14.000   111   222 I MIRAX_SYNC : A_00",
            "not a logcat line",
        ])
        events = parse_monotonic_logcat(text)
        self.assertEqual(events.first_rtp_mono_ns, 12_400_000_000)
        self.assertEqual(events.tap_window_ns,
                         (12_999_000_000, 13_999_000_000))
        self.assertEqual(len(events.uibc_writes), 5)
        self.assertEqual([event for event in events.uibc_writes
                          if event.active_touch],
                         [UibcWriteEvent(13_003_000_000, 200, True)])
        self.assertEqual(events.sync_marks["B_00"], 13_001_000_000)
        self.assertEqual(events.sync_marks["A_00"], 14_000_000_000)

    def test_merge_dedupes_across_snapshots_only(self) -> None:
        tap = "  5.100   111   333 I MiraxUibc : wrote 74 bytes (usage=0)"
        later = "  5.600   111   333 I MiraxUibc : wrote 8 bytes (usage=1)"
        end = "  5.500   111   222 I MIRAX_STIM : TAP_END"
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory)
            (run / "logcat_tap.txt").write_text(
                f"{tap}\n{tap}\n{end}\n", encoding="utf-8")
            (run / "logcat_monotonic.txt").write_text(
                f"{tap}\n{end}\n{later}\n{later}\n", encoding="utf-8")
            self.assertEqual(_merged_logcat(run).splitlines(),
                             [tap, tap, end, later, later])

    def test_merge_keeps_surplus_occurrences_in_snapshot_order(self) -> None:
        contact = "  5.100   111   222 I MiraxUibc : writeContacts: 1 contacts"
        write = "  5.100   111   333 I MiraxUibc : wrote 74 bytes (usage=0)"
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory)
            (run / "logcat_tap.txt").write_text(
                f"{contact}\n", encoding="utf-8")
            (run / "logcat_monotonic.txt").write_text(
                f"{contact}\n{write}\n{contact}\n", encoding="utf-8")
            self.assertEqual(_merged_logcat(run).splitlines(),
                             [contact, write, contact])


class ExtractTests(unittest.TestCase):
    """Stage joins, wrap, and dwell use exact column indices."""

    def test_wrap_join_and_dwell(self) -> None:
        base = 1_000_000_000
        rows = [
            _row(0, base, rtp=65534, bytes=1000),
            _row(0, base + 1_000, rtp=65535, bytes=1000),
            _row(0, base + 2_000, rtp=0, bytes=1000),
            _row(0, base + 3_000, rtp=1, bytes=1000),
            _row(1, base + 4_000, pes=9, first=65534, last=1),
            _row(3, base + 5_000, pes=9, in_pts=5000, gen=1),
            _row(4, base + 8_000, out_pts=5000, gen=1),
            _row(5, base + 9_000, out_pts=5000, gen=1),
            _row(6, base + 12_000, out_pts=5000, gen=1),
            # Second calm frame, small bytes.
            _row(0, base + 20_000, rtp=2, bytes=100),
            _row(1, base + 21_000, pes=10, first=2, last=2),
            _row(3, base + 22_000, pes=10, in_pts=6000, gen=1),
            _row(4, base + 23_000, out_pts=6000, gen=1),
            _row(5, base + 24_000, out_pts=6000, gen=1),
            _row(6, base + 25_000, out_pts=6000, gen=1),
        ]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "trace.csv"
            _write_csv(path, rows)
            frames = extract_pes_frames(path)
        self.assertEqual(len(frames), 2)
        self.assertEqual(frames[0].pes_seq, 9)
        self.assertEqual(frames[0].wire_bytes, 4000)
        self.assertEqual(frames[0].first_rtp_ns, base)
        self.assertEqual(frames[0].codec_input_ns, base + 5_000)
        dwell = int(frames[0].surface_rendered_ns or 0)
        dwell -= int(frames[0].codec_output_ns or 0)
        self.assertEqual(dwell, 4_000)
        self.assertEqual(frames[1].wire_bytes, 100)

    def test_reused_pts_uses_kth_occurrence(self) -> None:
        base = 2_000_000_000
        rows = [
            _row(0, base, rtp=10, bytes=500),
            _row(1, base + 1_000, pes=1, first=10, last=10),
            _row(3, base + 2_000, pes=1, in_pts=777, gen=1),
            _row(0, base + 3_000, rtp=11, bytes=500),
            _row(1, base + 4_000, pes=2, first=11, last=11),
            _row(3, base + 5_000, pes=2, in_pts=777, gen=2),
            _row(4, base + 6_000, out_pts=777, gen=1),
            _row(4, base + 7_000, out_pts=777, gen=2),
            _row(6, base + 8_000, out_pts=777, gen=1),
            _row(6, base + 9_000, out_pts=777, gen=2),
        ]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "trace.csv"
            _write_csv(path, rows)
            frames = extract_pes_frames(path)
        self.assertEqual(frames[0].surface_rendered_ns, base + 8_000)
        self.assertEqual(frames[1].surface_rendered_ns, base + 9_000)


class SpikeTests(unittest.TestCase):
    """Rising-edge spikes ignore plateaus and close repeats."""

    def test_rising_edge_and_refractory(self) -> None:
        base = 3_000_000_000
        frames: list[PesFrame] = []
        sizes = [1000, 1000, 1000, 1000, 1000, 30000, 31000,
                 1000, 1000, 30000]
        gaps = [0, 100, 200, 300, 400, 1200, 1300, 2000, 2100, 3000]
        for idx, (size, gap) in enumerate(zip(sizes, gaps)):
            frames.append(PesFrame(
                pes_seq=idx, first_rtp_ns=base + gap * 1_000_000,
                wire_bytes=size, pes_ns=base + gap * 1_000_000,
                codec_input_ns=None, codec_output_ns=None,
                output_released_ns=None,
                surface_rendered_ns=base + gap * 1_000_000 + 50_000_000))
        spikes = detect_visual_spikes(
            frames, min_wire_bytes=12000, ratio_over_baseline=3.0,
            refractory_ms=600.0)
        self.assertEqual([s.pes_seq for s in spikes], [5, 9])

    def test_floor_blocks_tiny_baseline(self) -> None:
        frames = [PesFrame(
            pes_seq=i, first_rtp_ns=4_000_000_000 + i * 1_000_000_000,
            wire_bytes=2000, pes_ns=4_000_000_000 + i * 1_000_000_000,
            codec_input_ns=None, codec_output_ns=None,
            output_released_ns=None, surface_rendered_ns=None)
            for i in range(5)]
        self.assertEqual(detect_visual_spikes(frames), [])


class MatchTests(unittest.TestCase):
    """RTT matching stays on a single Android clock."""

    def test_rtt_grouping_and_stats(self) -> None:
        anchor = compute_clock_anchor(50_000_000_000, 10_000_000_000)
        self.assertEqual(anchor, 40_000_000_000)
        assert anchor is not None
        writes = [UibcWriteEvent(10_000_000_000, 200, True),
                  UibcWriteEvent(10_050_000_000, 200, True),
                  UibcWriteEvent(10_400_000_000, 18, False),
                  UibcWriteEvent(10_700_000_000, 18, False),
                  UibcWriteEvent(11_000_000_000, 74, True)]
        base0 = 50_000_000_000
        base1 = 51_000_000_000
        spikes = [
            PesFrame(pes_seq=1, first_rtp_ns=base0 + 100_000_000,
                     wire_bytes=30000, pes_ns=base0 + 110_000_000,
                     codec_input_ns=base0 + 120_000_000,
                     codec_output_ns=base0 + 150_000_000,
                     output_released_ns=base0 + 160_000_000,
                     surface_rendered_ns=base0 + 200_000_000),
            PesFrame(pes_seq=2, first_rtp_ns=base1 + 300_000_000,
                     wire_bytes=30000, pes_ns=base1 + 310_000_000,
                     codec_input_ns=base1 + 320_000_000,
                     codec_output_ns=base1 + 350_000_000,
                     output_released_ns=base1 + 360_000_000,
                     surface_rendered_ns=base1 + 400_000_000),
        ]
        report = match_uibc_rtt(writes, spikes, anchor)
        self.assertEqual(report["samples"], 2)
        self.assertEqual(report["gestures"], 2)
        rtp = report["input_to_first_rtp_ms"]
        assert isinstance(rtp, dict)
        self.assertEqual(rtp["min"], 100.0)
        self.assertEqual(rtp["max"], 300.0)
        self.assertEqual(rtp["p50"], 200.0)
        surf = report["input_to_surface_rendered_ms"]
        assert isinstance(surf, dict)
        self.assertEqual(surf["max"], 400.0)
        dwell = report["present_dwell_ms"]
        assert isinstance(dwell, dict)
        self.assertEqual(dwell["p50"], 50.0)
        self.assertEqual(report["metric_name"], "input-to-surface_rendered")
        self.assertFalse(report["displayed_pixels_verified"])
        self.assertIsNone(report["panel_photon_ms"])

    def test_only_tap_window_can_supply_writes_and_visual_spikes(self) -> None:
        writes = [UibcWriteEvent(50_000_000, 200, True),
                  UibcWriteEvent(250_000_000, 200, True),
                  UibcWriteEvent(550_000_000, 200, True)]
        spikes = [PesFrame(1, 1_150_000_000, 30000, None, None, None,
                           None, 1_170_000_000),
                  PesFrame(2, 1_550_000_000, 30000, None, None, None,
                           None, 1_570_000_000)]
        report = match_uibc_rtt(writes, spikes, 1_000_000_000,
                                tap_window_ns=(100_000_000, 500_000_000))
        self.assertEqual(report["gestures"], 1)
        self.assertEqual(report["samples"], 0)
        self.assertEqual(report["status"], "no_samples")

    def test_unanchored_refuses_match(self) -> None:
        report = match_uibc_rtt([UibcWriteEvent(1, 200, True)], [], None)
        self.assertEqual(report["status"], "unanchored")
        self.assertEqual(report["samples"], 0)


TAP_LOG: Final[str] = (
    "  5.000   111   222 I MiraxSink : first RTP packet seen\n"
    "  5.050   111   222 I MIRAX_STIM : TAP_START\n"
    "  5.100   111   222 I MiraxUibc : writeContacts: 1 contacts\n"
    "  5.100   111   333 I MiraxUibc : wrote 74 bytes (usage=0)\n"
)
TAP_END: Final[str] = "  5.500   111   222 I MIRAX_STIM : TAP_END\n"


class AnalyzeRunDirTests(unittest.TestCase):
    """Derive reports offline without mutating canonical receipts."""

    def _trace_rows(self, base: int) -> list[list[int]]:
        """Build a calm median baseline and one rendered spike."""
        rows = [
            _row(0, base, rtp=1, bytes=500),
            _row(1, base + 1_000, pes=1, first=1, last=1),
            _row(3, base + 2_000, pes=1, in_pts=100, gen=1),
            _row(4, base + 3_000, out_pts=100, gen=1),
            _row(5, base + 4_000, out_pts=100, gen=1),
            _row(6, base + 5_000, out_pts=100, gen=1),
            _row(0, base + 10_000, rtp=2, bytes=500),
            _row(1, base + 11_000, pes=3, first=2, last=2),
        ]
        spike = base + 150_000_000
        for idx in range(30):
            rows.append(_row(0, spike + idx * 100,
                             rtp=100 + idx, bytes=1000))
        rows += [
            _row(1, spike + 10_000, pes=2, first=100, last=129),
            _row(3, spike + 11_000, pes=2, in_pts=200, gen=1),
            _row(4, spike + 12_000, out_pts=200, gen=1),
            _row(5, spike + 13_000, out_pts=200, gen=1),
            _row(6, spike + 14_000, out_pts=200, gen=1),
        ]
        return rows

    def _guarded_taps(self, run: Path) -> tuple[
            dict[str, int], list[dict[str, object]]]:
        """Write dispatch timestamps and return matching pointer receipts."""
        times = [1000 * (idx + 1) for idx in range(TAP_COUNT)]
        dispatch = [{"index": idx, "qpc_ns": ns}
                    for idx, ns in enumerate(times)]
        (run / "tap_dispatch.json").write_text(json.dumps(dispatch),
                                               encoding="utf-8")
        bounds = {"x": -1920, "y": 0, "width": 1920, "height": 1200}
        taps = [{"phase": "A", "msg": 0x0246, "pointer_type": 2,
                 "rx_qpc_ns": ns + 100,
                 "pointer_screen": {"x": -960, "y": 600}} for ns in times]
        return bounds, taps

    def test_handshake_anchor_fallback(self) -> None:
        base = 7_000_000_000
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory) / "mirax_smoke_latencytest"
            run.mkdir()
            _write_csv(run / "trace.csv", self._trace_rows(base))
            (run / "logcat_handshake.txt").write_text(
                "  5.000   111   222 I MiraxSink :"
                " first RTP packet seen\n", encoding="utf-8")
            (run / "logcat_monotonic.txt").write_text(
                "  5.100   111   222 I MiraxUibc : writeContacts: 1 contacts\n"
                "  5.100   111   333 I MiraxUibc :"
                " wrote 200 bytes (usage=0)\n",
                encoding="utf-8")
            stimulus = run / "stimulus.json"
            raw = json.dumps({"qpc_frequency": 10_000_000, "uibc_events": [
                {"index": 0, "msg": 0x0246, "rx_qpc_ns": 100,
                 "present_qpc_ns": 200},
                {"index": 1, "msg": 0x0201, "rx_qpc_ns": 300,
                 "present_qpc_ns": 400},
            ]}).encode("utf-8")
            stimulus.write_bytes(raw)
            canonical = run / "latency_report.json"
            original = b'{"win_uibc_events":2}\n'
            canonical.write_bytes(original)
            (run / "summary.json").write_text(
                '{"status":"complete","errors":[]}', encoding="utf-8")
            with patch("builtins.print"), patch(
                    "latency_probe.trace_summary.TEMP_ROOT", run.parent):
                self.assertEqual(main(["--analyze-only", str(run)]), 0)
            report = json.loads((run / "latency_report.reanalysis.json")
                                .read_text(encoding="utf-8"))
            self.assertNotIn("error", report["trace_summary"])
            self.assertEqual(canonical.read_bytes(), original)
            self.assertEqual(stimulus.read_bytes(), raw)
        self.assertEqual(report["anchor_offset_ns"],
                         base - 5_000_000_000)
        uibc = report["uibc_rtt"]
        assert isinstance(uibc, dict)
        self.assertEqual(uibc["status"], "ok")
        self.assertEqual(uibc["samples"], 1)
        self.assertEqual(uibc["win_uibc_event_counts"]["touch"], 2)
        self.assertEqual(uibc["tap_coordinates"]["status"], "not_recorded")
        self.assertIs(report["run_mode"]["mixed"], False)

    def test_analyze_only_requires_clean_completion_with_rtt(self) -> None:
        for issue in ("cleanup", "canonical"):
            with (
                self.subTest(issue=issue),
                tempfile.TemporaryDirectory() as directory,
                patch("builtins.print"),
                patch("latency_probe.trace_summary.TEMP_ROOT",
                      Path(directory)),
            ):
                run = Path(directory) / "mirax_smoke_latencytest"
                run.mkdir()
                trace = run / "trace.csv"
                _write_csv(trace, self._trace_rows(7_000_000_000))
                raw_trace = trace.read_bytes()
                (run / "logcat_monotonic.txt").write_text(
                    TAP_LOG + TAP_END, encoding="utf-8")
                (run / "run_mode.json").write_text(json.dumps({
                    "mixed": False, "guard_version": GUARD_VERSION,
                }), encoding="utf-8")
                bounds, taps = self._guarded_taps(run)
                (run / "stimulus.json").write_text(json.dumps({
                    "mixed_input_required": False, "target_window_verified":
                    True, "target_bounds": bounds, "uibc_events": taps,
                }), encoding="utf-8")
                failure = run / "run_failure.json"
                raw_failure = b'{"cleanup_errors":["restore failed"]}'
                if issue == "cleanup":
                    # Even a valid completion receipt cannot override failure.
                    (run / "summary.json").write_text(
                        '{"status":"complete","errors":[]}', encoding="utf-8")
                    failure.write_bytes(raw_failure)
                self.assertEqual(main(["--analyze-only", str(run)]), 1)
                report = json.loads((run / "latency_report.reanalysis.json")
                                    .read_text(encoding="utf-8"))
                self.assertEqual(report["uibc_rtt"]["status"], "ok")
                self.assertEqual("error" in report["trace_summary"],
                                 issue == "canonical")
                self.assertEqual(trace.read_bytes(), raw_trace)
                if issue == "cleanup":
                    self.assertEqual(failure.read_bytes(), raw_failure)

    def test_typed_stimulus_requires_current_run_metadata(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory)
            _write_csv(run / "trace.csv", self._trace_rows(7_000_000_000))
            (run / "logcat_monotonic.txt").write_text(
                TAP_LOG + TAP_END, encoding="utf-8")
            typed = {"mixed_input_required": False,
                     "target_window_verified": True}
            receipt = {"qpc_frequency": 10_000_000, "uibc_events": [
                {"phase": "A", "msg": 0x0246, "pointer_type": 2}]}
            mode_file = run / "run_mode.json"
            invalid_modes = (
                None, "{",
                json.dumps({"mixed": False,
                            "guard_version": GUARD_VERSION - 1}),
                json.dumps({"mixed": 0, "guard_version": GUARD_VERSION}),
            )
            for metadata in invalid_modes:
                if metadata is not None:
                    mode_file.write_text(metadata, encoding="utf-8")
                for fields in ({}, typed, *({k: v} for k, v in typed.items())):
                    with self.subTest(fields=fields, metadata=metadata):
                        (run / "stimulus.json").write_text(
                            json.dumps({**receipt, **fields}),
                            encoding="utf-8")
                        report = analyze_run_dir(run)
                        self.assertIsNone(report["run_mode"])
                        self.assertEqual(report["uibc_rtt"]["status"],
                                         "run_mode_not_recorded")
                        self.assertEqual(report["uibc_rtt"]["samples"], 0)

    def test_missing_mixed_stimulus_cannot_be_reanalyzed_as_tap(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory)
            _write_csv(run / "trace.csv", self._trace_rows(7_000_000_000))
            (run / "logcat_monotonic.txt").write_text(
                TAP_LOG + TAP_END, encoding="utf-8")
            mode = {"mixed": True, "guard_version": GUARD_VERSION}
            (run / "run_mode.json").write_text(json.dumps(mode),
                                               encoding="utf-8")
            canonical = run / "latency_report.json"
            canonical.write_bytes(b'{"status":"original failure"}\n')
            with patch("builtins.print"):
                self.assertEqual(main(["--analyze-only", str(run)]), 1)
            report = json.loads((run / "latency_report.reanalysis.json")
                                .read_text(encoding="utf-8"))
            self.assertEqual(report["run_mode"], mode)
            self.assertEqual(report["uibc_rtt"]["status"],
                             "win_stimulus_missing")
            self.assertEqual(report["uibc_rtt"]["samples"], 0)
            self.assertEqual(report["uibc_rtt"]["missing_input_classes"],
                             ["touch", "right", "wheel", "key"])
            self.assertEqual(canonical.read_bytes(),
                             b'{"status":"original failure"}\n')
            self.assertFalse((run / "stimulus.json").exists())

    def test_guarded_taps_require_one_bounded_pointer(self) -> None:
        mode = {"mixed": False, "guard_version": GUARD_VERSION}
        center = {"x": -960, "y": 600}
        at_limit = {"x": -900, "y": 680}
        outside = {"x": -900, "y": 681}
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory)
            _write_csv(run / "trace.csv", self._trace_rows(7_000_000_000))
            (run / "logcat_monotonic.txt").write_text(
                TAP_LOG + TAP_END, encoding="utf-8")
            (run / "run_mode.json").write_text(json.dumps(mode),
                                               encoding="utf-8")
            bounds, receipts = self._guarded_taps(run)
            for issue in (None, "outside", "missing", "wrong interval",
                          "mode mismatch", "dispatch aborted"):
                with self.subTest(issue=issue):
                    taps = [dict(event) for event in receipts]
                    if issue == "missing":
                        del taps[0]["pointer_screen"]
                    else:
                        taps[0]["pointer_screen"] = (
                            outside if issue == "outside" else at_limit)
                    if issue == "wrong interval":
                        taps[0]["rx_qpc_ns"] = taps[1]["rx_qpc_ns"]
                    stim = {
                        "mixed_input_required": issue == "mode mismatch",
                        "target_window_verified": True,
                        "target_bounds": bounds,
                        "uibc_events": taps,
                    }
                    (run / "stimulus.json").write_text(
                        json.dumps(stim), encoding="utf-8")
                    if issue == "dispatch aborted":
                        error = {"error": "PictureActivity not focused"}
                        (run / "stimulus_error.json").write_text(
                            json.dumps(error), encoding="utf-8")
                    report = analyze_run_dir(run)
                    uibc = report["uibc_rtt"]
                    self.assertEqual(report["run_mode"], mode)
                    expected = {None: "ok",
                                "mode mismatch": "stimulus_mode_mismatch",
                                "dispatch aborted": "stimulus_dispatch_failed"}
                    self.assertEqual(uibc["status"], expected.get(
                        issue, "win_tap_coordinates_not_verified"))
                    self.assertEqual(uibc["samples"], int(issue is None))
                    first = uibc["tap_coordinates"]["taps"][0]
                    self.assertEqual(first["expected_center"], center)
                    if issue is None:
                        self.assertEqual(first["error_px"], 100.0)
                        self.assertEqual(first["reported_position"], at_limit)
                    elif issue == "outside":
                        self.assertGreater(first["error_px"], 100.0)
                    elif issue in ("missing", "wrong interval"):
                        self.assertIsNone(first["error_px"])

    def test_mixed_receipt_requires_every_class_and_tap_window(self) -> None:
        valid = {
            "right": {"phase": "Mixed", "msg": 0x0204},
            "wheel": {"phase": "Mixed", "msg": 0x020A, "wheel_delta": 120},
            "key": {"phase": "Mixed", "msg": 0x0100, "virtual_key": 0x4A},
        }
        decoys = [
            {"phase": "A", "msg": 0x0201},  # Promoted left click.
            {"phase": "A", "msg": 0x0246, "pointer_type": 3},  # Pen.
            {"phase": "Mixed", "msg": 0x0246, "pointer_type": 2},
            {"phase": "A", "msg": 0x0204},
            {"phase": "Mixed", "msg": 0x020A, "wheel_delta": -120},
            {"phase": "Mixed", "msg": 0x020A, "wheel_delta": 0},
            {"phase": "Mixed", "msg": 0x0100, "virtual_key": 0x76},
        ]
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory)
            _write_csv(run / "trace.csv", self._trace_rows(7_000_000_000))
            mode = {"mixed": True, "guard_version": GUARD_VERSION}
            (run / "run_mode.json").write_text(json.dumps(mode),
                                               encoding="utf-8")
            bounds, taps = self._guarded_taps(run)
            for omitted in (None, "touch", *valid, "target", "window",
                            "samples"):
                with self.subTest(omitted=omitted):
                    mixed_events = [event for kind, event in valid.items()
                                    if kind != omitted]
                    touch_events = [] if omitted == "touch" else taps
                    stim = {
                        "mixed_input_required": True,
                        "target_is_primary": False,
                        "target_window_verified": omitted != "target",
                        "target_bounds": bounds,
                        "uibc_events": [*decoys, *touch_events, *mixed_events],
                    }
                    (run / "stimulus.json").write_text(json.dumps(stim),
                                                       encoding="utf-8")
                    text = TAP_LOG
                    if omitted == "samples":
                        text = text.replace("1 contacts", "0 contacts")
                    (run / "logcat_monotonic.txt").write_text(
                        text + (TAP_END if omitted != "window" else ""),
                        encoding="utf-8")
                    report = analyze_run_dir(run)
                    uibc = report["uibc_rtt"]
                    assert isinstance(uibc, dict)
                    self.assertEqual(report["android_mouse_hit_target"],
                                     "unverified")
                    missing = [omitted] if omitted in ("touch", *valid) else []
                    self.assertEqual(uibc["missing_input_classes"], missing)
                    self.assertEqual(uibc["win_uibc_event_counts"], {
                        "touch": 0 if omitted == "touch" else TAP_COUNT,
                        **{kind: int(kind != omitted) for kind in valid},
                    })
                    expected = ("win_uibc_input_not_received" if missing else
                                {"target": "win_target_not_verified",
                                 "window": "tap_window_not_observed",
                                 "samples": "no_samples"}.get(omitted, "ok"))
                    self.assertEqual(uibc["status"], expected)
                    self.assertEqual(uibc["samples"], int(omitted is None))

    def test_monotonic_anchor_wins_over_handshake(self) -> None:
        base = 8_000_000_000
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory) / "mirax_smoke_latencytest"
            run.mkdir()
            _write_csv(run / "trace.csv", self._trace_rows(base))
            (run / "logcat_handshake.txt").write_text(
                "  4.000   111   222 I MiraxSink :"
                " first RTP packet seen\n", encoding="utf-8")
            (run / "logcat_monotonic.txt").write_text(
                "  6.000   111   222 I MiraxSink :"
                " first RTP packet seen\n", encoding="utf-8")
            report = analyze_run_dir(run)
        self.assertEqual(report["anchor_offset_ns"],
                         base - 6_000_000_000)


class CalibrationTests(unittest.TestCase):
    """QPC calibration interpolates and refuses raw subtraction."""

    def test_min_rtt_and_interp(self) -> None:
        anchor = 1_000_000_000
        marks = {"B_00": 9_000_000_000, "B_01": 9_500_000_000,
                 "A_00": 19_000_000_000}
        pings = [QpcPing("B_00", 8_000_000_000, 8_010_000_000),
                 QpcPing("B_01", 8_500_000_000, 8_520_000_000)]
        before = calibrate_qpc_to_trace_clock(pings, marks, anchor)
        assert before is not None
        self.assertEqual(before.tag, "B_00")
        self.assertEqual(before.min_rtt_ms, 10.0)
        self.assertEqual(before.uncertainty_ms, 5.0)
        after = calibrate_qpc_to_trace_clock(
            [QpcPing("A_00", 18_000_000_000, 18_004_000_000)],
            marks, anchor)
        assert after is not None
        mid = (8_000_000_000 + 8_010_000_000) // 2
        want = (9_000_000_000 + anchor) - mid
        self.assertEqual(before.offset_ns, want)
        present = WinPresentEvent(0, 8_005_000_000)
        # Calibrated present maps into trace domain; spike lands after.
        mapped = present.present_qpc_ns + before.offset_ns
        spike = PesFrame(
            pes_seq=1, first_rtp_ns=mapped + 50_000_000,
            wire_bytes=30000, pes_ns=mapped + 60_000_000,
            codec_input_ns=mapped + 70_000_000,
            codec_output_ns=mapped + 90_000_000,
            output_released_ns=mapped + 95_000_000,
            surface_rendered_ns=mapped + 100_000_000)
        report = match_win_calibrated_oneway([present], [spike],
                                             before, after)
        self.assertEqual(report["status"], "ok")
        self.assertEqual(report["samples"], 1)
        oneway = report["win_present_to_surface_rendered_ms"]
        assert isinstance(oneway, dict)
        self.assertGreater(oneway["p50"], 0)
        self.assertIn("clock_uncertainty_ms", report)
        self.assertIn("clock_drift_ms", report)

    def test_uncalibrated_refusal(self) -> None:
        report = match_win_calibrated_oneway([], [], None, None)
        self.assertEqual(report["status"], "uncalibrated")
        self.assertEqual(report["samples"], 0)

    def test_report_contract_json(self) -> None:
        report = match_win_calibrated_oneway([], [], None, None)
        payload = json.loads(json.dumps(report))
        self.assertEqual(payload["metric_name"], "input-to-surface_rendered")
        self.assertFalse(payload["displayed_pixels_verified"])
        self.assertIsNone(payload["panel_photon_ms"])
        self.assertEqual(payload["panel_photon_status"],
                         "N/A (software timestamps only; no camera)")


class TargetModeTests(unittest.TestCase):
    """Target mode parsing rejects malformed specs."""

    def test_valid_spec(self) -> None:
        self.assertEqual(parse_target_mode("1920x1200@60"),
                         (1920, 1200, 60))

    def test_invalid_specs_raise(self) -> None:
        for spec in ["1920x1080", "1920x@60", "axbxc", ""]:
            with self.assertRaises(ValueError, msg=spec):
                parse_target_mode(spec)


PICTURE_WINDOW: Final[str] = (
    "Window{123 u0 me.trinitrix.mirax/.PictureActivity}")
PICTURE_FOCUS: Final[str] = f"mCurrentFocus={PICTURE_WINDOW}"
MAIN_FOCUS: Final[str] = PICTURE_FOCUS.replace(
    "PictureActivity", "MainActivity")
STOPPED_PREFS: Final[str] = (
    '<map><boolean name="advertising_enabled" value="false"/></map>')
STOPPED_PREFS_SHA: Final[str] = hashlib.sha256(
    STOPPED_PREFS.encode("utf-8")).hexdigest()
MIRAX_SURFACE: Final[str] = (
    '<node package="me.trinitrix.mirax" class="android.view.View" '
    'resource-id="me.trinitrix.mirax:id/picture_surface" '
    'clickable="true" enabled="true" bounds="[0,32][2200,1407]"/>')
PICTURE_DUMP: Final[bytes] = (
    f'<hierarchy rotation="1">{MIRAX_SURFACE}</hierarchy>'.encode())
DASHBOARD_DUMP: Final[bytes] = (
    b'<?xml version="1.0" encoding="UTF-8"?>\r\n'
    b'<hierarchy><node package="me.trinitrix.mirax" '
    b'class="android.widget.Button" text="Stop broadcast"/></hierarchy>\r\n')


class ExtendHelperTests(unittest.TestCase):
    """Extend target, focus, and Android commands are verified offline."""

    def test_tap_window_exceeds_worst_case_dispatch_and_pacing(self) -> None:
        self.assertGreater(TAP_WINDOW_SECONDS, TAP_COUNT * (
            TAP_DISPATCH_TIMEOUT_SECONDS + TAP_PACE_SECONDS))

    def test_adb_refuses_transport_overrides_except_the_pinned_serial(
            self) -> None:
        with patch.dict("latency_probe.os.environ", clear=True) as environ:
            self.assertEqual(adb_base(), ["adb", "-s", SERIAL])
            environ["MIRAX_TRANSPORT"] = SERIAL
            self.assertEqual(adb_base(), ["adb", "-s", SERIAL])
            for override in (FORBIDDEN, "1", "other:5555", f" {SERIAL}", ""):
                with self.subTest(override=override):
                    environ["MIRAX_TRANSPORT"] = override
                    with self.assertRaises(LiveError):
                        adb_base()

    def test_device_identity_refuses_wrong_serial_or_model(self) -> None:
        for serial, model, message in (
            (FORBIDDEN, MODEL, "forbidden device"),
            ("another-serial", MODEL, "unexpected serial"),
            ("", MODEL, "unexpected serial"),
            (SERIAL, "other-model", "unexpected model"),
        ):
            with self.subTest(serial=serial, model=model), patch(
                    "latency_probe.adb", side_effect=[serial, model]) as adb:
                with self.assertRaisesRegex(LiveError, message):
                    device_identity("a" * 64)
                expected = [call("get-serialno")]
                if serial == SERIAL:
                    expected.append(call("shell", "getprop",
                                         "ro.product.model"))
                self.assertEqual(adb.call_args_list, expected)

    def test_device_identity_records_observed_device_and_apk(self) -> None:
        apk_path = "/data/app/mirax/base.apk"
        sha = "a" * 64
        with patch("latency_probe.adb", side_effect=[
            f"{SERIAL}\n", f"{MODEL}\n", "35\n", f"package:{apk_path}\n",
            f"{sha}  {apk_path}\n", "prefs",
        ]) as adb:
            identity = device_identity(sha)
        self.assertEqual(identity["serial"], SERIAL)
        self.assertEqual(identity["model"], MODEL)
        self.assertEqual(identity["apk_sha256"], sha)
        self.assertEqual(adb.call_args_list[:2], [
            call("get-serialno"), call("shell", "getprop", "ro.product.model"),
        ])

    def test_failed_dump_never_reads_a_previous_hierarchy(self) -> None:
        with (
            patch("latency_probe.adb", side_effect=LiveError("dump failed"))
            as adb,
            patch("latency_probe.subprocess.run") as read,
        ):
            with self.assertRaisesRegex(LiveError, "dump failed"):
                dump_ui()
        adb.assert_called_once_with(
            "shell", f"rm -f {UI_DUMP} && uiautomator dump {UI_DUMP}",
            timeout=15)
        read.assert_not_called()

    def test_surface_center_allows_foreign_non_dialog_nodes(self) -> None:
        xml = PICTURE_DUMP.replace(b"<node ",
                                   b'<node package="android"/><node ', 1)
        root = ET.fromstring(xml)
        with (
            tempfile.TemporaryDirectory() as directory,
            patch("latency_probe.dump_ui", return_value=(root, xml)) as dump,
            patch("latency_probe.adb", return_value=PICTURE_FOCUS),
        ):
            self.assertEqual(surface_center(Path(directory), PICTURE_WINDOW),
                             (1100, 719))
        dump.assert_called_once_with(deadline=None)

    def test_surface_center_retries_dashboard_in_pinned_window(self) -> None:
        xml = PICTURE_DUMP.replace(b"android.view.View",
                                   b"android.view.SurfaceView")
        with (
            tempfile.TemporaryDirectory() as directory,
            patch("latency_probe.adb", return_value=PICTURE_FOCUS) as adb,
            patch("latency_probe.subprocess.run", side_effect=[
                CompletedProcess([], 0, DASHBOARD_DUMP),
                CompletedProcess([], 0, xml),
            ]) as read,
            patch("latency_probe.time.sleep") as sleep,
        ):
            run = Path(directory)
            self.assertEqual(surface_center(run, PICTURE_WINDOW), (1100, 719))
            self.assertFalse((run / "surface_lookup_focus.txt").exists())
        sleep.assert_called_once_with(1.0)
        focus = call("shell", "dumpsys", "window", timeout=5)
        fresh = call("shell", f"rm -f {UI_DUMP} && uiautomator dump {UI_DUMP}",
                     timeout=15)
        self.assertEqual(adb.call_args_list,
                         [fresh, focus, focus, fresh, focus])
        self.assertEqual(read.call_args_list, [call(
            ["adb", "-s", SERIAL, "exec-out", "cat", UI_DUMP],
            capture_output=True, timeout=10, check=False)] * 2)

    def test_stimulus_persistent_zero_match_saves_both_dumps(self) -> None:
        other = MIRAX_SURFACE.replace('package="me.trinitrix.mirax"',
                                      'package="other"')
        untagged = MIRAX_SURFACE.replace(
            'resource-id="me.trinitrix.mirax:id/picture_surface"',
            'resource-id=""')
        legacy = untagged.replace("android.view.View",
                                  "android.view.SurfaceView")
        first = f"<hierarchy>{untagged}</hierarchy>".encode()
        second = f"<hierarchy>{other}{legacy}</hierarchy>\r\n".encode()
        with (
            tempfile.TemporaryDirectory() as directory,
            patch("latency_probe.adb", return_value=PICTURE_FOCUS) as adb,
            patch("latency_probe.subprocess.run", side_effect=[
                CompletedProcess([], 0, first),
                CompletedProcess([], 0, second),
            ]),
            patch("latency_probe.time.sleep"),
            patch("latency_probe.subprocess.Popen") as popen,
        ):
            run = Path(directory)
            with self.assertRaisesRegex(LiveError, "SurfaceView not verified"):
                _run_stimulus(run, "", False)
            for index, xml in enumerate((first, second), 1):
                file = run / f"surface_lookup_fail.{index}.xml"
                self.assertEqual(file.read_bytes(), xml)
            lines = (run / "surface_lookup_focus.txt").read_text(
                encoding="utf-8").splitlines()
            self.assertEqual(lines[:-1], [
                "[before dump 1]", PICTURE_FOCUS,
                "[after dump 1]", PICTURE_FOCUS,
                "[before dump 2]", PICTURE_FOCUS,
                "[after dump 2]", PICTURE_FOCUS,
            ])
        focus = call("shell", "dumpsys", "window", timeout=5)
        fresh = call("shell", f"rm -f {UI_DUMP} && uiautomator dump {UI_DUMP}",
                     timeout=15)
        self.assertEqual(adb.call_args_list, [focus, fresh, focus] * 2)
        popen.assert_not_called()

    def test_stimulus_refuses_changed_window_before_retry(self) -> None:
        changed = PICTURE_FOCUS.replace("Window{123", "Window{456")
        dump = CompletedProcess([], 0, DASHBOARD_DUMP)
        with (
            tempfile.TemporaryDirectory() as directory,
            patch("latency_probe.adb", side_effect=[
                PICTURE_FOCUS, "", PICTURE_FOCUS, changed,
            ]) as adb,
            patch("latency_probe.subprocess.run", return_value=dump) as read,
            patch("latency_probe.time.sleep"),
            patch("latency_probe.subprocess.Popen") as popen,
        ):
            run = Path(directory)
            with self.assertRaisesRegex(LiveError, "input window changed"):
                _run_stimulus(run, "", False)
            self.assertEqual((run / "surface_lookup_fail.xml").read_bytes(),
                             DASHBOARD_DUMP)
            log = run / "surface_lookup_focus.txt"
            self.assertIn(f"[before dump 2]\n{changed}\n",
                          log.read_text(encoding="utf-8"))
        focus = call("shell", "dumpsys", "window", timeout=5)
        self.assertEqual(adb.call_args_list, [focus, call(
            "shell", f"rm -f {UI_DUMP} && uiautomator dump {UI_DUMP}",
            timeout=15), focus, focus])
        read.assert_called_once()
        popen.assert_not_called()

    def test_stimulus_refuses_unverified_surface_before_dispatch(self) -> None:
        focus = call("shell", "dumpsys", "window", timeout=5)
        fresh = call("shell", f"rm -f {UI_DUMP} && uiautomator dump {UI_DUMP}",
                     timeout=15)
        disabled = MIRAX_SURFACE.replace('enabled="true"', 'enabled="false"')
        for nodes in (
            None,
            MIRAX_SURFACE.replace("[2200,1407]", "[0,1407]"),
            MIRAX_SURFACE.replace("android.view.View",
                                  "android.widget.TextView"),
            MIRAX_SURFACE.replace('clickable="true"', 'clickable="false"'),
            disabled,
            MIRAX_SURFACE * 2,
            MIRAX_SURFACE + disabled,
            MIRAX_SURFACE + '<node package="me.trinitrix.mirax" '
            'class="android.app.AlertDialog"/>',
            MIRAX_SURFACE + '<node package="android" '
            'resource-id="android:id/parentPanel"/>',
            MIRAX_SURFACE + '<node package="android" '
            'resource-id="android:id/alertTitle"/>',
        ):
            xml = (f"<hierarchy>{nodes}</hierarchy>".encode()
                   if nodes is not None else b"<hierarchy>\xff</hierarchy>")
            result = CompletedProcess([], 0, xml)
            with (
                self.subTest(nodes=nodes),
                tempfile.TemporaryDirectory() as directory,
                patch("latency_probe.adb", return_value=PICTURE_FOCUS) as adb,
                patch("latency_probe.subprocess.run", return_value=result)
                as read,
                patch("latency_probe.time.sleep") as sleep,
                patch("latency_probe.subprocess.Popen") as popen,
            ):
                run = Path(directory)
                with self.assertRaises(LiveError):
                    _run_stimulus(run, "", False)
                failed = run / "surface_lookup_fail.xml"
                self.assertEqual(failed.read_bytes(), xml)
                log = run / "surface_lookup_focus.txt"
                self.assertIn(f"[after dump 1]\n{PICTURE_FOCUS}\n[refused] ",
                              log.read_text(encoding="utf-8"))
                self.assertEqual(adb.call_args_list, [focus, fresh, focus])
                read.assert_called_once()
                sleep.assert_not_called()
                popen.assert_not_called()

    def test_extend_requires_non_primary_miracast(self) -> None:
        target = {"deviceName": r"\\.\DISPLAY46", "primary": False,
                  "baseTechnology": 15}
        with tempfile.TemporaryDirectory() as directory, patch(
                "latency_probe.time.sleep"), patch(
                "latency_probe._run_extend") as command:
            run = Path(directory)
            command.return_value = (0, json.dumps({"setStatus": 0,
                                                   "miracast": target}))
            self.assertEqual(_extend_miracast(run, None), target["deviceName"])
            for fields in ({"primary": True}, {"primary": None},
                           {"baseTechnology": 5}, {"deviceName": ""}):
                with self.subTest(fields=fields):
                    command.return_value = (0, json.dumps({
                        "setStatus": 0, "miracast": {**target, **fields},
                    }))
                    with self.assertRaisesRegex(LiveError, "Miracast"):
                        _extend_miracast(run, None)

    def test_extend_access_denied_never_retries_or_changes_mode(self) -> None:
        target = {"deviceName": r"\\.\DISPLAY46", "primary": False,
                  "baseTechnology": 15}
        result = {"setStatus": 5, "miracast": target}
        with (
            tempfile.TemporaryDirectory() as directory,
            patch("latency_probe.time.sleep"),
            patch("latency_probe._run_extend", return_value=(
                5, json.dumps(result))) as command,
        ):
            run = Path(directory)
            with self.assertRaisesRegex(LiveError, "ERROR_ACCESS_DENIED"):
                _extend_miracast(run, (1920, 1200, 60))
            self.assertEqual(json.loads((run / "extend_result.json").read_text(
                encoding="utf-8")), result)
            command.assert_called_once_with(
                ["-Action", "Extend", "-WaitSeconds", "8"], timeout=60)

    def test_picture_focus_is_not_an_unfocused_activity_mention(self) -> None:
        with patch("latency_probe.adb") as adb:
            for activity in (".PictureActivity",
                             "me.trinitrix.mirax.PictureActivity"):
                adb.return_value = ("mCurrentFocus=Window{0 u0 "
                                    f"me.trinitrix.mirax/{activity}}}")
                _require_picture_focus()
            for focused in ("other/.Activity", "other.me.trinitrix.mirax/"
                            ".PictureActivity"):
                adb.return_value = (
                    f"mCurrentFocus=Window{{0 u0 {focused}}}\n"
                    "other=me.trinitrix.mirax/.PictureActivity")
                with self.assertRaisesRegex(LiveError, "not focused"):
                    _require_picture_focus()

    def test_mixed_dispatch_rechecks_before_every_report_and_key(self) -> None:
        for lose_focus in (False, True):
            with self.subTest(lose_focus=lose_focus), patch(
                    "latency_probe.adb") as adb, patch(
                    "latency_probe.subprocess.Popen") as popen, patch(
                    "latency_probe.time.sleep"), patch(
                    "latency_probe.adb_base",
                    return_value=["adb", "-s", SERIAL]):
                mouse = popen.return_value.__enter__.return_value
                pipe = mouse.stdin.__enter__.return_value
                mouse.wait.return_value = 0
                dispatch = Mock()
                dispatch.attach_mock(pipe.write, "send")
                dispatch.attach_mock(adb, "key")
                focus = dispatch.guard
                if lose_focus:
                    focus.side_effect = [None, None, LiveError("focus lost")]
                    with self.assertRaisesRegex(LiveError, "focus lost"):
                        _dispatch_mixed_uibc(focus)
                else:
                    _dispatch_mixed_uibc(focus)
                events = [json.loads(item.args[0])
                          for item in pipe.write.call_args_list]
                self.assertEqual(events[0]["command"], "register")
                reports = [[2, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 1]]
                self.assertEqual([event["report"] for event in events[1:]],
                                 reports[:2] if lose_focus else reports)
                order = [step[0] for step in dispatch.mock_calls]
                expected = ["send", "guard", "send", "guard", "send", "guard"]
                self.assertEqual(order, expected if lose_focus else
                                 expected + ["send", "guard", "key"])
                mouse.stdin.__exit__.assert_called_once()
                mouse.wait.assert_called_once_with(timeout=8)
                if lose_focus:
                    adb.assert_not_called()
                else:
                    adb.assert_called_once_with(
                        "shell", "input", "keyboard", "keyevent", "KEYCODE_J",
                        timeout=5)

    def test_same_activity_window_change_aborts_taps_and_back(self) -> None:
        worker = Mock()
        errors: list[str] = []
        root = ET.fromstring(PICTURE_DUMP)
        window = f"mCurrentFocus={PICTURE_WINDOW}"
        dialog = window.replace("Window{123", "Window{456")
        with (
            tempfile.TemporaryDirectory() as directory,
            patch("latency_probe.subprocess.Popen") as popen,
            patch("latency_probe._wait_stimulus_ready",
                  return_value=(123, -960, 600)),
            patch("latency_probe.ctypes.windll", create=True) as windll,
            patch("latency_probe.qpc_frequency", return_value=10_000_000),
            patch("latency_probe.qpc_ticks", return_value=100),
            patch("latency_probe.time.sleep"),
            patch("latency_probe.dump_ui", return_value=(root, PICTURE_DUMP)),
            patch("latency_probe.adb", side_effect=[
                window, window, "", window, window, "", dialog, dialog,
                MAIN_FOCUS,
            ]) as adb,
            patch("latency_probe.adb_quiet") as recovery,
            patch("latency_probe.find_and_tap", return_value=None) as find,
            patch("latency_probe._session_prefs",
                  return_value=(STOPPED_PREFS, STOPPED_PREFS_SHA)),
        ):
            run = Path(directory)
            proc = popen.return_value
            proc.poll.return_value = None
            windll.user32.WindowFromPhysicalPoint.return_value = 123
            with self.assertRaisesRegex(LiveError, "input window changed"):
                _run_stimulus(run, "", True)
            focus = call("shell", "dumpsys", "window", timeout=5)
            pinned = call("shell", "dumpsys", "window", timeout=ANY)
            self.assertEqual(adb.call_args_list, [
                focus, focus,
                call("shell", "log", "-t", "MIRAX_STIM", "TAP_START"),
                pinned, pinned,
                call("shell", "input", "touchscreen", "tap", "1100", "719",
                     timeout=ANY),
                pinned,
            ])
            self.assertFalse((run / "tap_dispatch.json").exists())
            proc.terminate.assert_called_once_with()
            # Recovery may start MainActivity, but must not send Back.
            for picture_window in (None, PICTURE_WINDOW, PICTURE_WINDOW):
                _recover_connection(worker, errors,
                                    picture_window=picture_window,
                                    baseline_prefs_sha=STOPPED_PREFS_SHA)
            self.assertEqual(recovery.call_args_list, [
                call("shell", "am", "start", "-W", "-n",
                     f"{PACKAGE}/{PACKAGE}.MainActivity", timeout=5),
            ] * 3)
            self.assertEqual(find.call_args_list, [
                call("Stop broadcast", "MainActivity")] * 3)
            self.assertEqual(worker.join.call_args_list, [
                call(timeout=12), call(timeout=8)] * 3)
            self.assertEqual(errors, [
                "picture cleanup: PictureActivity input window changed",
                "picture cleanup: PictureActivity not focused for input",
            ])

    def test_recovery_sends_back_after_verified_picture_focus(self) -> None:
        errors: list[str] = []
        with (
            patch("latency_probe.adb", return_value=PICTURE_FOCUS) as adb,
            patch("latency_probe.find_and_tap", return_value=None) as find,
            patch("latency_probe._session_prefs",
                  return_value=(STOPPED_PREFS, STOPPED_PREFS_SHA)),
            patch("latency_probe.time.sleep"),
        ):
            _recover_connection(Mock(), errors, picture_window=PICTURE_WINDOW,
                                baseline_prefs_sha=STOPPED_PREFS_SHA)
        self.assertEqual(adb.call_args_list, [
            call("shell", "dumpsys", "window", timeout=5),
            call("shell", "input", "keyevent", "KEYCODE_BACK",
                 timeout=15, check=False),
            call("shell", "am", "start", "-W", "-n",
                 f"{PACKAGE}/{PACKAGE}.MainActivity", timeout=5, check=False),
        ])
        self.assertEqual(find.call_args_list, [
            call("End connection", "PictureActivity"),
            call("Stop broadcast", "MainActivity"),
        ])
        self.assertEqual(errors, [])

    def test_recovery_retries_main_focus_and_verifies_prefs(self) -> None:
        enabled = STOPPED_PREFS.replace('value="false"', 'value="true"')
        enabled_sha = hashlib.sha256(enabled.encode("utf-8")).hexdigest()
        stop = DASHBOARD_DUMP.replace(b'text="Stop broadcast"',
                                      b'text="Stop broadcast" '
                                      b'bounds="[0,0][20,40]"')
        for prefs, baseline_sha, expected_errors in (
            (STOPPED_PREFS, STOPPED_PREFS_SHA, []),
            (enabled, STOPPED_PREFS_SHA, [
                "broadcast prefs verification: prefs hash differs from "
                "baseline"
            ]),
            (enabled, enabled_sha, [
                "broadcast prefs verification: advertising_enabled not "
                "verified false"
            ]),
        ):
            worker = Mock()
            errors: list[str] = []
            with (
                self.subTest(expected=expected_errors),
                patch("latency_probe.time.sleep"),
                patch("latency_probe.dump_ui",
                      return_value=(ET.fromstring(stop), stop)) as dump,
                patch("latency_probe.adb", side_effect=[
                    "", PICTURE_FOCUS, "", MAIN_FOCUS, MAIN_FOCUS, "", prefs,
                ]) as adb,
            ):
                _recover_connection(worker, errors, picture_window=None,
                                    baseline_prefs_sha=baseline_sha)
            start = call("shell", "am", "start", "-W", "-n",
                         f"{PACKAGE}/{PACKAGE}.MainActivity", timeout=5,
                         check=False)
            focus = call("shell", "dumpsys", "window", timeout=5)
            self.assertEqual(adb.call_args_list, [
                start, focus, start, focus, focus,
                call("shell", "input", "tap", "10", "20"),
                call("shell", f"run-as {PACKAGE} cat "
                     "shared_prefs/mirax_session.xml"),
            ])
            dump.assert_called_once_with()
            self.assertEqual(errors, expected_errors)

    def test_stimulus_refuses_tap_when_dump_times_out(self) -> None:
        with (
            tempfile.TemporaryDirectory() as directory,
            patch("latency_probe.adb", return_value=PICTURE_FOCUS) as adb,
            patch("latency_probe.subprocess.run", side_effect=[
                CompletedProcess([], 0, PICTURE_DUMP),
                TimeoutExpired("adb", 4),
            ]) as read,
            patch("latency_probe.subprocess.Popen") as popen,
            patch("latency_probe._wait_stimulus_ready",
                  return_value=(123, -960, 600)),
            patch("latency_probe._require_dispatch_ownership") as ownership,
            patch("latency_probe.qpc_frequency", return_value=10_000_000),
            patch("latency_probe.time.monotonic", side_effect=[
                100.0, 100.0, 100.5, 102.0,
            ]),
        ):
            run = Path(directory)
            proc = popen.return_value
            proc.poll.return_value = None
            with self.assertRaisesRegex(LiveError, "command unavailable: adb"):
                _run_stimulus(run, "", False)
            self.assertFalse((run / "tap_dispatch.json").exists())
        self.assertEqual(read.call_count, 2)
        self.assertEqual(read.call_args.kwargs["timeout"],
                         TAP_DISPATCH_TIMEOUT_SECONDS - 2.0)
        self.assertFalse(any(step.args[:2] == ("shell", "input")
                             for step in adb.call_args_list))
        ownership.assert_not_called()
        proc.terminate.assert_called_once_with()

    def test_stimulus_refuses_next_input_on_same_window_target_change(
            self) -> None:
        tagged_panel = MIRAX_SURFACE + (
            '<node resource-id="me.trinitrix.mirax:id/controlPanelRoot"/>')
        scrim = MIRAX_SURFACE + (
            '<node package="me.trinitrix.mirax" '
            'clickable="true" bounds="[0,0][2200,1440]"/>')
        shifted = MIRAX_SURFACE.replace("[2200,1407]", "[2220,1407]")
        for mixed, nodes, reason in (
            (False, tagged_panel, "control panel"),
            (False, scrim, "covers surface"),
            (False, shifted, "bounds changed"),
            (True, tagged_panel, "control panel"),
        ):
            changed = f"<hierarchy>{nodes}</hierarchy>".encode()
            with (
                self.subTest(mixed=mixed, reason=reason),
                tempfile.TemporaryDirectory() as directory,
                patch("latency_probe.adb", return_value=PICTURE_FOCUS) as adb,
                patch("latency_probe.subprocess.run", side_effect=[
                    CompletedProcess([], 0, xml) for xml in
                    (PICTURE_DUMP, PICTURE_DUMP, changed)
                ]) as read,
                patch("latency_probe.subprocess.Popen") as popen,
                patch("latency_probe._wait_stimulus_ready",
                      return_value=(123, -960, 600)),
                patch("latency_probe.ctypes.windll", create=True) as windll,
                patch("latency_probe.qpc_frequency", return_value=10_000_000),
                patch("latency_probe.qpc_ticks", return_value=100),
                patch("latency_probe.time.sleep"),
                patch("latency_probe.TAP_COUNT", 1 if mixed else 2),
                patch("latency_probe._dispatch_mixed_uibc") as dispatch,
            ):
                run = Path(directory)
                proc = popen.return_value
                proc.poll.return_value = None
                windll.user32.WindowFromPhysicalPoint.return_value = 123
                windll.user32.GetForegroundWindow.return_value = 123
                with self.assertRaisesRegex(LiveError, reason):
                    _run_stimulus(run, "", mixed)
                inputs = [step for step in adb.call_args_list
                          if step.args[:2] == ("shell", "input")]
                self.assertEqual(inputs, [call(
                    "shell", "input", "touchscreen", "tap", "1100", "719",
                    timeout=ANY)])
                self.assertEqual(read.call_count, 3)
                failed = run / "surface_lookup_fail.xml"
                self.assertEqual(failed.read_bytes(), changed)
                log = (run / "surface_lookup_focus.txt").read_text(
                    encoding="utf-8")
                self.assertIn(f"[after dump 1]\n{PICTURE_FOCUS}\n[refused] ",
                              log)
                dispatch.assert_not_called()
                proc.terminate.assert_called_once_with()

    def test_windows_ownership_checks_center_and_mixed_focus(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch(
                "latency_probe.ctypes.windll", create=True) as windll:
            proc = Mock(poll=Mock(return_value=None))
            ready = Path(directory) / "stimulus.ready"
            ready.write_text("123 -960 600\n", encoding="utf-8")
            target = _wait_stimulus_ready(proc, ready)
            user32 = windll.user32
            owner = user32.WindowFromPhysicalPoint
            owner.return_value = 123
            user32.GetForegroundWindow.return_value = 456
            _require_dispatch_ownership(proc, target)
            point = owner.call_args.args[0]
            self.assertEqual((point.x, point.y), (-960, 600))
            user32.GetForegroundWindow.assert_not_called()
            with self.assertRaisesRegex(LiveError, "lost foreground"):
                _require_dispatch_ownership(proc, target,
                                            mixed=True, check_cursor=False)
            user32.GetForegroundWindow.return_value = 123
            _require_dispatch_ownership(proc, target,
                                        mixed=True, check_cursor=False)
            user32.GetPhysicalCursorPos.assert_not_called()
            owner.side_effect = [123, 456]
            with self.assertRaisesRegex(LiveError, "cursor ownership"):
                _require_dispatch_ownership(proc, target,
                                            mixed=True)
            owner.side_effect = None
            owner.return_value = 456
            with self.assertRaisesRegex(LiveError, "owns its target center"):
                _require_dispatch_ownership(proc, target)

    def test_mixed_timeout_restores_cursor_after_termination(self) -> None:
        root = ET.fromstring(PICTURE_DUMP)
        with (
            tempfile.TemporaryDirectory() as directory,
            patch("latency_probe.subprocess.Popen") as popen,
            patch("latency_probe._wait_stimulus_ready",
                  return_value=(123, -960, 600)) as wait_ready,
            patch("latency_probe.ctypes.windll", create=True) as windll,
            patch("latency_probe.qpc_frequency", return_value=10_000_000),
            patch("latency_probe.qpc_ticks", return_value=100),
            patch("latency_probe.time.sleep"),
            patch("latency_probe.TAP_COUNT", 1),
            patch("latency_probe.dump_ui", return_value=(root, PICTURE_DUMP)),
            patch("latency_probe.adb",
                  return_value=f"mCurrentFocus={PICTURE_WINDOW}"),
            patch("latency_probe._dispatch_mixed_uibc") as dispatch,
        ):
            proc = popen.return_value
            proc.poll.return_value = None
            proc.wait.side_effect = [TimeoutExpired("stimulus", 20), 0]
            user32 = windll.user32
            user32.WindowFromPhysicalPoint.return_value = 123
            user32.GetForegroundWindow.return_value = 123
            original = wintypes.POINT(-400, 40)
            user32.GetPhysicalCursorPos.side_effect = (
                lambda dst: ctypes.memmove(
                    dst, ctypes.byref(original), ctypes.sizeof(original)))
            user32.SetPhysicalCursorPos.return_value = 1
            order = Mock()
            order.attach_mock(user32.SetPhysicalCursorPos, "set_cursor")
            order.attach_mock(proc.wait, "wait")
            order.attach_mock(proc.terminate, "terminate")
            with self.assertRaisesRegex(LiveError, "stimulus timeout"):
                _run_stimulus(Path(directory), "", True)
            args = popen.call_args.args[0]
            self.assertEqual(args[args.index("-UibcWindowSeconds") + 1],
                             str(TAP_WINDOW_SECONDS))
            self.assertEqual(wait_ready.call_args.kwargs["timeout"],
                             TAP_WINDOW_SECONDS + 30)
            dispatch.assert_called_once()
            self.assertEqual(order.mock_calls, [
                call.set_cursor(-960, 600),
                call.wait(timeout=MIXED_TAIL_SECONDS + 10),
                call.terminate(), call.wait(timeout=5),
                call.set_cursor(-400, 40),
            ])

    def test_save_roundtrip(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            run = Path(directory)
            got = _save_extend_json(
                run, "extend_result.json",
                '{"miracast": {"deviceName": "X"}}')
            self.assertEqual(got["miracast"],
                             {"deviceName": "X"})
            back = json.loads(
                (run / "extend_result.json").read_text(
                    encoding="utf-8"))
            self.assertEqual(back, got)

    def test_non_json_raises(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaises(LiveError):
                _save_extend_json(Path(directory), "x.json",
                                  "not json")
            with self.assertRaises(LiveError):
                _save_extend_json(Path(directory), "y.json",
                                  "[1, 2]")


class LiveCleanupTests(unittest.TestCase):
    """Exercise the live CLI with a fake device, collector, and display."""

    def setUp(self) -> None:
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.run = self.root / "run"
        self.run.mkdir()
        self.token = b"t" * 16
        self.restore_rc = 0
        self.restored = {"status": 0, "activePaths": 1}
        self.monitor = "HDP-V104"
        self.reverse = ""
        self.sentinel_present = False
        self.logcat_original = {"main": 256, "system": 1024, "crash": 64}
        self.logcat_kib = self.logcat_original.copy()
        self.p2p = ("curState=InactiveState\n"
                    "  mWifiP2pInfo groupFormed: false\n  mGroup null\n")
        for name, value in {
            "device_identity": {"prefs_sha256": "original"},
            "check_display_readonly": None,
            "check_powercfg": None,
            "make_run_dir": self.run,
            "secrets.token_bytes": self.token,
            "time.sleep": None,
            "_require_activity_focus": None,
            "ui_contains_text": True,
            "get_p2p_state": {"group_formed": True},
            "sync_pings": [],
            "_extend_miracast": "display",
            "_run_stimulus": PICTURE_WINDOW,
            "_recover_connection": None,
            "analyze_run_dir": {"uibc_rtt": {"status": "ok"},
                                "trace_summary": {"numeric_events": 1}},
        }.items():
            self.enterContext(patch(f"latency_probe.{name}",
                                    return_value=value))
        self.enterContext(patch("builtins.print"))
        self.enterContext(patch("latency_probe.TEMP_ROOT", self.root))
        self.display = self.enterContext(patch("latency_probe._run_extend",
                                               side_effect=self._display))
        self.adb = self.enterContext(patch("latency_probe.adb",
                                           side_effect=self._adb))
        socket_mock = self.enterContext(patch("latency_probe.socket.socket"))
        self.server = socket_mock.return_value
        peer = Mock(__enter__=Mock(), __exit__=Mock())
        self.server.accept.return_value = (peer, ("127.0.0.1", 1))
        self.thread = self.enterContext(
            patch("latency_probe.threading.Thread"))
        self.thread.return_value.is_alive.return_value = False
        self.cast = self.enterContext(patch("latency_probe.run_cmd",
                                            side_effect=self._connect))
        self.collect = self.enterContext(patch("latency_probe.collect",
                                               side_effect=self._collect))

    def _adb(self, *args: str, **kwargs: object) -> str:
        """Return setup and recovery receipts without using the device."""
        if args == ("shell", "-T", f"run-as {PACKAGE} cat {SENTINEL}"):
            return self.token.hex()
        if args == ("shell", "dumpsys", "window"):
            return PICTURE_FOCUS
        if args == ("shell", "dumpsys", "wifip2p"):
            return self.p2p
        if args == ("reverse", "--list"):
            return self.reverse
        if args == ("logcat", "-g"):
            return "\n".join(
                f"{name}: ring buffer is "
                + (f"{size // 1024} MiB" if size % 1024 == 0
                   else f"{size} KiB")
                + " (0 B consumed, 0 B readable), max entry is 5120 B"
                for name, size in self.logcat_kib.items())
        if args == ("logcat", "-G", "16M"):
            self.logcat_kib = dict.fromkeys(self.logcat_kib, 16 * 1024)
        if args[:2] == ("logcat", "-b") and args[3] == "-G":
            self.logcat_kib[args[2]] = int(args[4]) // 1024
        if self.sentinel_present and f"test ! -e {SENTINEL}" in args[-1]:
            raise LiveError("sentinel still present")
        return ""

    def _display(self, args: list[str], *, timeout: float) -> tuple[int, str]:
        """Return the active display independently of Restore status."""
        action = args[1]
        if action == "Snapshot":
            Path(args[3]).write_text("{}", encoding="utf-8")
            return 0, "{}"
        if action == "Restore":
            self.assertFalse((self.run / "summary.json").exists())
            self.assertFalse((self.run / "latency_report.json").exists())
            return self.restore_rc, json.dumps(self.restored)
        self.assertEqual(action, "InspectMiracast")
        return 0, json.dumps({"activePaths": 1, "miracast": None, "paths": [
            {"friendlyName": self.monitor, "active": True, "primary": True},
        ]})

    def _connect(self, *args: object, **kwargs: object) -> str:
        """Run the accepted collector peer synchronously."""
        self.thread.call_args.kwargs["target"]()
        return ""

    def _collect(self, peer: object, token: bytes, output: Path, *,
                 require_grant: bool) -> None:
        """Write the fixture trace to the real per-run spool path."""
        output.write_bytes(b"trace\n")

    def _invoke(self) -> int:
        """Run the CLI with every external operation mocked."""
        return main(["--label", "test", "--expected-apk-sha", "a" * 64,
                     "--extend-mode"])

    def _assert_cleanup(self) -> None:
        """Assert checked removal and verification of all remote artifacts."""
        self.adb.assert_any_call("reverse", "--remove-all")
        self.adb.assert_any_call("shell", "-T",
                                 f"run-as {PACKAGE} rm -f {SENTINEL}")
        self.adb.assert_any_call("shell", f"rm -f {UI_DUMP}")
        self.adb.assert_any_call("reverse", "--list")
        self.adb.assert_any_call("shell", "-T", f"run-as {PACKAGE} sh -c "
                                 f"'test ! -e {SENTINEL} && "
                                 f"test ! -L {SENTINEL}'")
        self.server.close.assert_called_once()

    def test_canonical_error_refuses_success_after_cleanup(self) -> None:
        def reject_trace(run_dir: Path) -> dict[str, object]:
            self._assert_cleanup()
            self.assertEqual(self.logcat_kib, self.logcat_original)
            self.assertTrue((run_dir / "topology_post.json").is_file())
            self.assertTrue((run_dir / "p2p_post.txt").is_file())
            # trace_summary requires this receipt during analysis.
            self.assertTrue((run_dir / "summary.json").is_file())
            return {"uibc_rtt": {"status": "ok"},
                    "trace_summary": {"error": "ValueError"}}

        with patch("latency_probe.analyze_run_dir",
                   side_effect=reject_trace) as analyze:
            self.assertEqual(self._invoke(), 1)
        analyze.assert_called_once_with(self.run)
        self.assertFalse((self.run / "summary.json").exists())
        report = json.loads((self.run / "latency_report.json").read_text(
            encoding="utf-8"))
        self.assertEqual(report["trace_summary"], {"error": "ValueError"})
        failure = json.loads((self.run / "run_failure.json").read_text(
            encoding="utf-8"))
        self.assertIn("trace_summary failed: ValueError", failure["error"])
        self.assertEqual(failure["cleanup_errors"], [])

    def test_existing_failure_receipt_blocks_live_success(self) -> None:
        marker = self.run / "run_failure.json"
        raw = b'{"cleanup_errors":["failed"]}'
        marker.write_bytes(raw)
        self.assertEqual(self._invoke(), 1)
        self.assertFalse((self.run / "summary.json").exists())
        self.assertEqual(marker.read_bytes(), raw)

    def test_logcat_resize_mismatch_is_recorded_and_restored(self) -> None:
        def partial_resize(*args: str, **kwargs: object) -> str:
            if args == ("logcat", "-G", "16M"):
                self.logcat_kib["main"] = 16 * 1024
                return ""
            return self._adb(*args, **kwargs)

        self.adb.side_effect = partial_resize
        self.assertEqual(self._invoke(), 1)
        self.adb.assert_any_call("logcat", "-G", "16M")
        self.assertNotIn(call("logcat", "-c", timeout=15, check=False),
                         self.adb.call_args_list)
        self.assertEqual(self.logcat_kib, self.logcat_original)
        self._assert_cleanup()
        failure = json.loads((self.run / "run_failure.json").read_text(
            encoding="utf-8"))
        self.assertEqual(len(failure["cleanup_errors"]), 1)
        self.assertIn("logcat buffer resize: expected",
                      failure["cleanup_errors"][0])

    def test_logcat_restore_mismatch_blocks_success_and_is_recorded(
            self) -> None:
        def partial_restore(*args: str, **kwargs: object) -> str:
            if args[:3] == ("logcat", "-b", "main"):
                return ""
            return self._adb(*args, **kwargs)

        self.adb.side_effect = partial_restore
        self.assertEqual(self._invoke(), 1)
        self._assert_cleanup()
        self.assertEqual(self.logcat_kib,
                         {**self.logcat_original, "main": 16 * 1024})
        self.assertFalse((self.run / "summary.json").exists())
        self.assertFalse((self.run / "latency_report.json").exists())
        self.assertEqual((self.run / "trace.csv").read_bytes(), b"trace\n")
        failure = json.loads((self.run / "run_failure.json").read_text(
            encoding="utf-8"))
        self.assertIsNone(failure["error"])
        self.assertEqual(len(failure["cleanup_errors"]), 1)
        self.assertIn("logcat buffer restore verification: expected",
                      failure["cleanup_errors"][0])

    def test_exception_after_arming_still_cleans_up_and_records_failure(
            self) -> None:
        def collect_partial(peer: object, token: bytes, output: Path, *,
                            require_grant: bool) -> None:
            output.with_suffix(".incomplete.csv").write_bytes(b"partial\n")
            raise ValueError("fixture collector failure")

        def cast_timeout(*args: object, **kwargs: object) -> str:
            self._connect()
            (self.run / "stimulus.ready").touch()
            (self.run / "stimulus.mixed.ready").touch()
            raise TimeoutExpired("cast", 35)

        self.collect.side_effect = collect_partial
        self.cast.side_effect = cast_timeout
        self.assertEqual(self._invoke(), 1)
        armed = [step for step in self.adb.call_args_list
                 if step.kwargs.get("input_text") == self.token.hex()]
        self.assertEqual(len(armed), 1)
        self.adb.assert_any_call("reverse", f"tcp:{PORT}", f"tcp:{PORT}")
        self.adb.assert_any_call("shell", "am", "force-stop", PACKAGE)
        self._assert_cleanup()
        self.assertFalse((self.run / "stimulus.ready").exists())
        self.assertFalse((self.run / "stimulus.mixed.ready").exists())
        self.assertFalse((self.run / "summary.json").exists())
        self.assertFalse(list(self.root.glob("trace_*.csv")))
        self.assertEqual((self.run / "trace.incomplete.csv").read_bytes(),
                         b"partial\n")
        failure = json.loads((self.run / "run_failure.json").read_text(
            encoding="utf-8"))
        self.assertIn("TimeoutExpired", failure["error"])
        self.assertEqual(failure["cleanup_errors"], [])

    def test_failure_before_arming_still_removes_owned_device_artifacts(
            self) -> None:
        self.display.side_effect = None
        self.display.return_value = (1, "{}")
        self.assertEqual(self._invoke(), 1)
        self._assert_cleanup()
        self.assertEqual(self.display.call_count, 1)
        self.thread.return_value.start.assert_not_called()
        self.assertNotIn(call("reverse", f"tcp:{PORT}", f"tcp:{PORT}"),
                         self.adb.call_args_list)

    def test_post_run_prefs_mismatch_refuses_success(self) -> None:
        with patch("latency_probe.device_identity", side_effect=[
            {"prefs_sha256": "original"}, {"prefs_sha256": "changed"},
        ]):
            self.assertEqual(self._invoke(), 1)
        self.assertFalse((self.run / "summary.json").exists())
        failure = json.loads((self.run / "run_failure.json").read_text(
            encoding="utf-8"))
        self.assertIn("post-run prefs hash differs from baseline",
                      failure["error"])

    def test_verified_recovery_required_for_success(self) -> None:
        for issue in (None, "rc", "status", "count", "display", "reverse",
                      "sentinel", "p2p"):
            with self.subTest(issue=issue):
                self.run = self.root / str(issue)
                self.run.mkdir()
                self.enterContext(patch("latency_probe.make_run_dir",
                                        return_value=self.run))
                self.restore_rc = int(issue == "rc")
                self.restored = {"status": int(issue == "status"),
                                 "activePaths": 2 if issue == "count" else 1}
                self.monitor = "other" if issue == "display" else "HDP-V104"
                self.reverse = "tcp:38479" if issue == "reverse" else ""
                self.sentinel_present = issue == "sentinel"
                self.p2p = ("history: InactiveState\n"
                            "curState=GroupCreatedState\n"
                            "groupFormed=true\nmGroup not null\n"
                            if issue == "p2p" else
                            "curState=InactiveState\ngroupFormed=false\n"
                            "mGroup null\n")
                self.assertEqual(self._invoke(), int(issue is not None))
                self.assertTrue((self.run / "topology_restore.json").is_file())
                self.assertTrue((self.run / "trace.csv").is_file())
                self.assertEqual(self.logcat_kib, self.logcat_original)
                for name in ("summary.json", "latency_report.json"):
                    self.assertEqual((self.run / name).is_file(),
                                     issue is None)
                if issue is not None:
                    failure = json.loads((self.run / "run_failure.json"
                                          ).read_text(encoding="utf-8"))
                    self.assertIsNone(failure["error"])
                    self.assertEqual(len(failure["cleanup_errors"]), 1)


class StimulusGuardTests(unittest.TestCase):
    """Check the PowerShell artifact contract without opening a window."""

    def test_window_guard_precedes_ready_and_writes_diag(self) -> None:
        script = Path(__file__).with_name("latency_stimulus.ps1").read_text(
            encoding="utf-8")
        startup = script.split("$script:form.Show()", 1)[1]
        mixed = script.split("$tailTimer.Add_Tick({", 1)[1].split(
            "$selfTimer =", 1)[0]
        self.assertNotIn("Cursor]::Position =", script)
        for body, guard_call, ready in (
            (startup, "Assert-TargetWindow", "ReadyFile"),
            (mixed, "Assert-TargetWindow -RequireForeground",
             "MixedReadyFile"),
        ):
            self.assertLess(body.index(f"{guard_call}\n"), body.index(
                f"WriteAllText(${ready}, $script:targetWindowProof)"))
        guard = script.split(
            "function Assert-TargetWindow([switch]$RequireForeground) {", 1
        )[1].split("function Write-LatencyJson {", 1)[0]
        retry, failure = guard.split("} while ($true)", 1)
        start, mixed_activation = retry.split("if ($RequireForeground) {", 1)
        activation, checks = mixed_activation.split("\n        }\n", 1)
        for api in ("AttachThreadInput", "BringWindowToTop",
                    "SetForegroundWindow"):
            self.assertNotIn(f"::{api}(", start + checks)
        steps = (
            "::GetCurrentThreadId()", "::GetWindowThreadProcessId(",
            "::AttachThreadInput($currentThread, $foregroundThread, $true)",
            "::BringWindowToTop(", "::SetForegroundWindow(", "} finally {",
            "::AttachThreadInput($currentThread, $foregroundThread, $false)",
        )
        positions = [activation.index(step) for step in steps]
        self.assertEqual(positions, sorted(positions))
        self.assertIn("::GetForegroundWindow()", checks)
        for condition in ("DeviceName", "Primary", "Bounds", "OwnsPoint"):
            self.assertIn(f"{{ '{condition}' }}", checks)
        self.assertIn("if ($RequireForeground -and -not $isForeground) "
                      "{ 'IsForeground' }", checks)
        self.assertIn("ChangeExtension($OutJson, 'window_diag.json')", failure)
        foreground = failure.split("foreground = @{", 1)[1]
        for field in ("handle", "class_name", "title",
                      "last_set_foreground_window_result", "attach_result"):
            self.assertIn(f"{field} =", foreground)
        self.assertLess(failure.index("WriteAllText($diagPath,"),
                        failure.index("throw $failure"))

    def test_only_key_receipt_requires_foreground(self) -> None:
        script = Path(__file__).with_name("latency_stimulus.ps1").read_text(
            encoding="utf-8")
        wnd_proc = script.split("protected override void WndProc(", 1)[1]
        non_key, key = wnd_proc.split("case 0x0100:", 1)
        self.assertNotIn("GetForegroundWindow(", non_key)
        touch, mouse = non_key.split("case 0x0204:", 1)
        self.assertIn("case 0x0246:", touch)
        self.assertIn("GetPointerType(", touch)
        self.assertIn("type == 2", touch)
        self.assertIn("long packed = m.LParam.ToInt64();", touch)
        self.assertIn("unchecked((short)packed)", touch)
        self.assertIn("unchecked((short)(packed >> 16))", touch)
        self.assertIn("$ev['pointer_screen'] = "
                      "@{ x = $point.X; y = $point.Y }", script)
        right, wheel = mouse.split("case 0x020A:", 1)
        for body in (right, wheel):
            self.assertIn("OwnsPoint(System.Windows.Forms.Cursor.Position)",
                          body)
        self.assertIn("m.HWnd == GetForegroundWindow()", key)
        self.assertIn("m.WParam.ToInt64() == 0x4A", key)
        self.assertIn("(m.LParam.ToInt64() & (1L << 30)) == 0", key)


class PowercfgTests(unittest.TestCase):
    """Check the read-only power guard without invoking pwsh."""

    def setUp(self) -> None:
        kernel32 = self.enterContext(
            patch("latency_probe.ctypes.windll", create=True)).kernel32
        kernel32.GetConsoleOutputCP.return_value = 950

    def test_accepts_zero_ac_in_english_and_traditional_chinese(self) -> None:
        english = ("    Current AC Power Setting Index: 0x00000000\r\n"
                   "    Current DC Power Setting Index: 0x0000012c\r\n")
        zh_tw = ("    目前的 AC 電源設定索引: 0x00000000\r\n"
                 "    目前的 DC 電源設定索引: 0x00000078\r\n")
        with patch("latency_probe.subprocess.run", side_effect=[
            CompletedProcess([], 0, output.encode("cp950"))
            for output in (english, zh_tw, english)
        ]) as run:
            check_powercfg()
        self.assertEqual([call.args[0] for call in run.call_args_list], [
            ["pwsh", "-NoProfile", "-Command",
             "powercfg /query SCHEME_CURRENT SUB_VIDEO VIDEOIDLE"],
            ["pwsh", "-NoProfile", "-Command",
             "powercfg /query SCHEME_CURRENT SUB_SLEEP STANDBYIDLE"],
            ["pwsh", "-NoProfile", "-Command",
             "powercfg /query SCHEME_CURRENT SUB_SLEEP HIBERNATEIDLE"],
        ])
        self.assertEqual([call.kwargs for call in run.call_args_list],
                         [{"capture_output": True, "timeout": 15,
                           "check": False}] * 3)

    def test_rejects_unsafe_or_failed_query_without_repair(self) -> None:
        ac = b"    Current AC Power Setting Index:"
        zero = ac + b" 0x00000000\n"
        dc_zero = b"    Current DC Power Setting Index: 0x00000000\n"
        other_zeros = b"    Minimum Possible Setting: 0x00000000\n" + dc_zero
        for case, code, output in (
            ("nonzero", 0, ac + b" 0x00000078\n" + dc_zero),
            ("missing", 0, other_zeros),
            ("ambiguous", 0, zero + zero + other_zeros),
            ("malformed duplicate", 0, zero + ac + b"\n" + other_zeros),
            ("split line", 0, ac + b"\n0x00000000\n" + other_zeros),
            ("trailing text", 0, ac + b" 0x00000000 junk\n" + other_zeros),
            ("unknown label", 0,
             b"    Minimum AC: 0x00000000\n" + other_zeros),
            ("invalid CP950", 0, zero + b"\xa5"),
            ("failed", 1, zero),
        ):
            with self.subTest(case=case), patch(
                "latency_probe.subprocess.run",
                return_value=CompletedProcess([], code, output),
            ) as run:
                with self.assertRaisesRegex(LiveError, r"\bVIDEOIDLE\b"):
                    check_powercfg()
                self.assertEqual([call.args[0] for call in run.call_args_list],
                                 [["pwsh", "-NoProfile", "-Command",
                                   "powercfg /query SCHEME_CURRENT "
                                   "SUB_VIDEO VIDEOIDLE"]])


if __name__ == "__main__":
    unittest.main()
