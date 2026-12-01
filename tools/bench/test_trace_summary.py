"""Offline summary checks; no GUI, device or collector process."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import trace_summary


def _write_trace(
        run: Path, rows: list[tuple[int, int, int, int, int, int]]) -> None:
    """Write 22-column numeric rows from (stage, reason, clock, pes, q, r)."""
    lines: list[str] = []
    for ordinal, (stage, reason, clock, pes, queue, render) in enumerate(rows):
        record = [0] * 22
        record[0:7] = [ordinal, 1, 2, stage, reason, clock, pes]
        record[9] = queue
        record[20] = render
        lines.append(",".join(map(str, record)))
    (run / "trace.csv").write_text("\n".join(lines) + "\n", encoding="ascii")


class TraceSummaryTests(unittest.TestCase):
    """Only complete, consistent numeric traces are suitable for reporting."""

    def test_pes_to_codec_input_uses_matching_local_clock_only(self) -> None:
        """Join PES ordinals, never source PTS or unpaired codec input."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            run = root / "mirax_smoke_local"
            run.mkdir()
            (run / "summary.json").write_text(
                json.dumps({"status": "complete", "errors": []}),
                encoding="utf-8")
            events = [
                (0, 0, 1_000_000_000, -1),
                (1, 0, 1_010_000_000, 12),
                (1, 0, 1_020_000_000, 13),
                (3, 0, 1_012_000_000, 12),
                (3, 0, 1_026_000_000, 13),
                (3, 0, 1_028_000_000, 14),
                (3, 0, 1_029_000_000, -1),
            ]

            def write_events(
                    rows: list[tuple[int, int, int, int]]) -> None:
                """Write numeric trace events with stable session identity."""
                lines = []
                for ordinal, event in enumerate(rows):
                    stage, reason, clock, sequence = event
                    record = [0] * 22
                    record[0:7] = [ordinal, 1, 2, stage, reason, clock,
                                   sequence]
                    lines.append(",".join(map(str, record)))
                (run / "trace.csv").write_text(
                    "\n".join(lines) + "\n", encoding="ascii")

            with patch.object(trace_summary, "TEMP_ROOT", root):
                write_events(events)
                report = trace_summary.summarize(run)
                result = report["pes_assembly_to_codec_input"]
                self.assertEqual(report["first_pes_to_first_codec_input_ms"],
                                 2.0)
                self.assertEqual(result, {
                    "joined_samples": 2, "unmatched_inputs": 2,
                    "median_ms": 4.0, "p95_ms": 6.0,
                    "max_ms": 6.0, "over_100_ms": 0,
                })
                startup = [
                    (0, 0, 1_000_000_000, -1),
                    (1, 0, 1_010_000_000, 12),
                    (7, 0, 1_011_000_000, -1),
                    (8, 0, 1_012_000_000, -1),
                    (9, 0, 1_015_000_000, -1),
                    (3, 0, 1_018_000_000, 12),
                ]
                write_events(startup)
                self.assertEqual(trace_summary.summarize(run)[
                    "startup_milestones"], {
                    "first_surface_ready_after_first_pes_ms": 1.0,
                    "first_codec_started_after_first_pes_ms": 5.0,
                    "codec_init_attempt_to_start_ms": 3.0,
                })
                write_events(startup[:2] + [startup[3], startup[4],
                                            (7, 0, 1_016_000_000, -1),
                                            startup[5]])
                self.assertIsNone(trace_summary.summarize(run)[
                    "startup_milestones"][
                    "first_surface_ready_after_first_pes_ms"])
                write_events(startup[:2] + [(7, 1, 1_011_000_000, -1)] +
                             startup[3:])
                with self.assertRaisesRegex(ValueError, "invalid.*milestone"):
                    trace_summary.summarize(run)
                write_events(events[:3] + events[4:])
                self.assertEqual(trace_summary.summarize(run)[
                    "first_pes_to_first_codec_input_ms"], 16.0)
                write_events(events + [(3, 0, 1_030_000_000, 12)])
                with self.assertRaisesRegex(ValueError,
                                            "ambiguous codec input"):
                    trace_summary.summarize(run)
                write_events(events[:3] + [(3, 0, 1_009_000_000, 12)])
                with self.assertRaisesRegex(ValueError,
                                            "nonmonotonic PES-to-input"):
                    trace_summary.summarize(run)

    def test_zero_callback_clock_is_not_a_latency_measurement(self) -> None:
        """Mixed callback timebases must not create a gigantic run span."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            run = root / "mirax_smoke_test"
            run.mkdir()
            (run / "summary.json").write_text(json.dumps({
                "status": "complete", "errors": [],
            }), encoding="utf-8")
            rows: list[list[int]] = []
            for ordinal, stage, clock, reason, render in (
                    (0, 0, 1000000000, 0, 0),
                    (1, 0, 2000000000, 0, 0),
                    (2, 5, 2100000000, 10, 1),
                    (3, 6, 0, 0, 0)):
                row = [0] * 22
                row[0:6] = [ordinal, 1, 2, stage, reason, clock]
                row[20] = render
                rows.append(row)
            (run / "trace.csv").write_text(
                "".join(",".join(map(str, row)) + "\n" for row in rows),
                encoding="ascii")
            with patch.object(trace_summary, "TEMP_ROOT", root):
                report = trace_summary.summarize(run)
                self.assertEqual(report["numeric_events"], 4)
                self.assertEqual(report["receiver_packet_observation_seconds"],
                                 1.0)
                self.assertIsNone(report["first_pes_to_first_codec_input_ms"])
                self.assertEqual(report["startup_milestones"], {
                    "first_surface_ready_after_first_pes_ms": None,
                    "first_codec_started_after_first_pes_ms": None,
                    "codec_init_attempt_to_start_ms": None,
                })
                self.assertEqual(report["callback_zero_timestamps"], 1)
                self.assertEqual(report[
                    "callback_clock_equals_pts_scaled_count"], 1)
                self.assertFalse(report["callback_timebase_verified"])
                self.assertEqual(report["render_requests"], 1)
                self.assertEqual(report["drop_reasons"], {
                    "output_released/burst_suppressed": 1,
                })
                with self.subTest("incomplete"):
                    (run / "trace.incomplete.csv").touch()
                    with self.assertRaises(ValueError):
                        trace_summary.summarize(run)
                    (run / "trace.incomplete.csv").unlink()
                with self.subTest("wrong ordinal"):
                    bad = (run / "trace.csv").read_text(encoding="ascii")
                    (run / "trace.csv").write_text(
                        bad.replace("3,1,2,6", "7,1,2,6"), encoding="ascii")
                    with self.assertRaises(ValueError):
                        trace_summary.summarize(run)
                with self.subTest("backward packet time"):
                    (run / "trace.csv").write_text(
                        bad.replace("1,1,2,0,0,2000000000",
                                    "1,1,2,0,0,500000000"),
                        encoding="ascii")
                    with self.assertRaisesRegex(ValueError, "nonmonotonic"):
                        trace_summary.summarize(run)

    def test_callback_clock_echoes_pts(self) -> None:
        """A nonzero callback clock may just be copied codec PTS."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            run = root / "mirax_smoke_pts_echo"
            run.mkdir()
            (run / "summary.json").write_text(
                json.dumps({"status": "complete", "errors": []}),
                encoding="utf-8")
            rows = []
            for ordinal, pts, clock in ((0, 1234, 1234000),
                                        (1, 1234, 1234001),
                                        (2, -1, 0)):
                row = [0] * 22
                row[0:6] = [ordinal, 1, 2, 6, 0, clock]
                row[8] = pts
                rows.append(row)
            (run / "trace.csv").write_text(
                "".join(",".join(map(str, row)) + "\n" for row in rows),
                encoding="ascii")
            with patch.object(trace_summary, "TEMP_ROOT", root):
                report = trace_summary.summarize(run)
                self.assertEqual(report[
                    "callback_clock_equals_pts_scaled_count"], 1)
                self.assertEqual(report["callback_zero_timestamps"], 1)
                self.assertFalse(report["callback_timebase_verified"])

    def test_callback_timebase_verified_only_when_clock_is_independent(
            self) -> None:
        """A clean receiver clock is verifiable; a PTS echo never is.

        After the decoder patch the render callback records its
        own System.nanoTime reading, so monoNanos no longer equals
        outputPtsUs * 1000 and PLY-005's presentation-interval
        metric becomes computable. Field run ddc27632 had
        4,091/4,091 echoing rows, which must stay unverifiable.
        """
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            run = root / "mirax_smoke_clean_clock"
            run.mkdir()
            (run / "summary.json").write_text(
                json.dumps({"status": "complete", "errors": []}),
                encoding="utf-8")
            rows = [
                (0, 0, 1_000_000_000, -1, 0, 0),
                (1, 0, 1_100_000_000, -1, 0, 0),
                (3, 0, 1_200_000_000, 1, 0, 0),
                (4, 0, 1_300_000_000, -1, 0, 0),
                (5, 0, 1_300_000_000, -1, 0, 1),
            ]
            lines = []
            for ordinal, evt in enumerate(rows):
                stage, reason, clock, pes, queue, render = evt
                record = [0] * 22
                record[0:7] = [ordinal, 1, 2, stage, reason, clock, pes]
                record[9] = queue
                record[20] = render
                lines.append(",".join(map(str, record)))
            # Two render callbacks whose clock is NOT scaled PTS.
            for ordinal, clock in enumerate((1_310_000_000, 1_326_000_000)):
                record = [0] * 22
                record[0] = len(rows) + ordinal
                record[1:6] = [1, 2, 6, 0, clock]
                record[7] = 1
                record[8] = 7_777_000
                lines.append(",".join(map(str, record)))
            (run / "trace.csv").write_text(
                "".join(line + "\n" for line in lines), encoding="ascii")

            with patch.object(trace_summary, "TEMP_ROOT", root):
                report = trace_summary.summarize(run)
            self.assertEqual(
                report["callback_clock_equals_pts_scaled_count"], 0)
            self.assertEqual(report["callback_zero_timestamps"], 0)
            self.assertTrue(report["callback_timebase_verified"])
            # Panel pixels still need device-side evidence.
            self.assertFalse(report["displayed_pixels_verified"])

    def test_external_directory_and_symlink_are_rejected(self) -> None:
        """Do not turn an arbitrary CSV or link into a complete device run."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            external = root / "mirax_smoke_external"
            external.mkdir()
            approved = root / "approved"
            approved.mkdir()
            with patch.object(trace_summary, "TEMP_ROOT", approved):
                with self.assertRaises(ValueError):
                    trace_summary.summarize(external)
                try:
                    (approved / "mirax_smoke_link").symlink_to(
                        external, target_is_directory=True)
                except OSError:
                    return
                with self.assertRaises(ValueError):
                    trace_summary.summarize(approved / "mirax_smoke_link")

    def test_nested_controlled_run_and_legacy_run_are_accepted(self) -> None:
        """Read both approved layouts without weakening symlink checks."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            nested = root / "mirax"
            nested.mkdir()
            for parent in (root, nested):
                run = parent / "mirax_smoke_valid"
                run.mkdir()
                (run / "summary.json").write_text(
                    json.dumps({"status": "complete", "errors": []}),
                    encoding="utf-8")
                row = [0] * 22
                row[1:3] = [1, 2]
                row[5] = 1000000000
                (run / "trace.csv").write_text(
                    ",".join(map(str, row)) + "\n", encoding="ascii")
                with patch.object(trace_summary, "TEMP_ROOT", root):
                    self.assertEqual(trace_summary.summarize(run)[
                        "numeric_events"], 1)

    def test_playback_window_excludes_startup_and_accounts_censored_pes(
            self) -> None:
        """Window [start, end) excludes startup, callbacks, and crosses."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            run = root / "mirax_smoke_window"
            run.mkdir()
            (run / "summary.json").write_text(
                json.dumps({"status": "complete", "errors": []}),
                encoding="utf-8")
            events = [
                (0, 0, 1_000_000_000, -1, 0, 0),
                (1, 0, 1_100_000_000, 10, 0, 0),
                (7, 0, 1_150_000_000, -1, 0, 0),
                (8, 0, 1_200_000_000, -1, 0, 0),
                (9, 0, 1_300_000_000, -1, 0, 0),
                (3, 0, 1_400_000_000, 10, 0, 0),
                (1, 0, 1_900_000_000, 11, 0, 0),
                (0, 0, 2_000_000_000, -1, 0, 0),
                (3, 0, 2_000_000_000, 11, 1, 0),
                (1, 0, 2_100_000_000, 12, 0, 0),
                (3, 4, 2_101_000_000, 12, 3, 0),
                (3, 0, 2_105_000_000, 12, 2, 0),
                (1, 0, 2_200_000_000, 13, 0, 0),
                (3, 0, 2_220_000_000, 13, 1, 0),
                (3, 0, 2_250_000_000, -1, 0, 0),
                (3, 0, 2_260_000_000, 99, 0, 0),
                (1, 0, 2_300_000_000, 14, 0, 0),
                (1, 0, 2_400_000_000, 15, 0, 0),
                (2, 7, 2_410_000_000, 15, 4, 0),
                (4, 0, 2_500_000_000, -1, 0, 0),
                (4, 0, 2_516_000_000, -1, 0, 0),
                (5, 0, 2_501_000_000, -1, 0, 1),
                (5, 10, 2_517_000_000, -1, 0, 0),
                (6, 0, 0, -1, 0, 0),
                (6, 0, 2_600_000_000, -1, 0, 0),
                (6, 0, 999_000_000_000, -1, 0, 0),
                (1, 0, 3_000_000_000, 16, 0, 0),
                (3, 0, 3_010_000_000, 14, 0, 0),
                (3, 0, 3_020_000_000, 16, 0, 0),
                (0, 0, 3_500_000_000, -1, 0, 0),
            ]
            _write_trace(run, events)
            with patch.object(trace_summary, "TEMP_ROOT", root):
                default_report = trace_summary.summarize(run)
                self.assertNotIn("playback_window", default_report)
                report = trace_summary.summarize(
                    run, window_start_ns=2_000_000_000,
                    window_end_ns=3_000_000_000)
                self.assertFalse(report["displayed_pixels_verified"])
                self.assertFalse(report["callback_timebase_verified"])
                window = report["playback_window"]
                self.assertEqual(window, {
                    "window_start_ns": 2_000_000_000,
                    "window_end_ns": 3_000_000_000,
                    "duration_seconds": 1.0,
                    "stages": {
                        "codec_input": 6,
                        "codec_output": 2,
                        "decoder_queued": 1,
                        "output_released": 2,
                        "packet_received": 1,
                        "pes_assembled": 4,
                    },
                    "drop_reasons": {
                        "codec_input/input_starved": 1,
                        "decoder_queued/await_idr": 1,
                        "output_released/burst_suppressed": 1,
                    },
                    "successful_codec_inputs": 5,
                    "failed_codec_inputs": 1,
                    "render_requests": 1,
                    "max_queue_depth": 4,
                    "pes_assembly_to_codec_input": {
                        "joined_samples": 2,
                        "left_censored_inputs": 1,
                        "unmatched_inputs": 2,
                        "right_censored_pes": 1,
                        "pes_without_successful_input": 1,
                        "median_ms": 12.5,
                        "p95_ms": 20.0,
                        "max_ms": 20.0,
                        "over_100_ms": 0,
                    },
                    "codec_output_gaps_ms": {
                        "samples": 1,
                        "median_ms": 16.0,
                        "p95_ms": 16.0,
                        "max_ms": 16.0,
                    },
                    "output_released_gaps_ms": {
                        "samples": 1,
                        "median_ms": 16.0,
                        "p95_ms": 16.0,
                        "max_ms": 16.0,
                    },
                    "excluded_surface_rendered_callbacks_whole_trace": 3,
                    "displayed_pixels_verified": False,
                    "callback_timebase_verified": False,
                })

    def test_playback_window_rejects_bad_bounds_and_outside_corruption(
            self) -> None:
        """Fail closed on bad window bounds or invalid rows outside window."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            run = root / "mirax_smoke_bounds"
            run.mkdir()
            (run / "summary.json").write_text(
                json.dumps({"status": "complete", "errors": []}),
                encoding="utf-8")
            base = [
                (0, 0, 1_000_000_000, -1, 0, 0),
                (1, 0, 1_500_000_000, 1, 0, 0),
                (3, 0, 1_510_000_000, 1, 0, 0),
                (0, 0, 3_000_000_000, -1, 0, 0),
            ]
            _write_trace(run, base)
            with patch.object(trace_summary, "TEMP_ROOT", root):
                for start, end in (
                        (True, 2_000_000_000),
                        (1_200_000_000, False),
                        (1_200_000_000.5, 2_000_000_000),
                        (1_200_000_000, None),
                        (None, 2_000_000_000),
                        (2_000_000_000, 2_000_000_000),
                        (2_500_000_000, 2_000_000_000),
                        (999_999_999, 2_000_000_000),
                        (1_200_000_000, 3_000_000_001)):
                    with self.assertRaises(ValueError):
                        trace_summary.summarize(
                            run, window_start_ns=start, window_end_ns=end)
                with patch("sys.argv", [
                    "trace_summary.py", str(run),
                    "--window-start-ns", "1200000000",
                ]):
                    with self.assertRaises(SystemExit) as exited:
                        trace_summary.main()
                    self.assertEqual(exited.exception.code, 2)
                _write_trace(run, base + [(1, 0, 3_100_000_000, 1, 0, 0)])
                with self.assertRaisesRegex(ValueError, "ambiguous PES"):
                    trace_summary.summarize(
                        run, window_start_ns=1_200_000_000,
                        window_end_ns=2_000_000_000)
                _write_trace(run, base)
                (run / "trace.csv").write_text(
                    (run / "trace.csv").read_text(encoding="ascii")
                    + "9,1,2,0,0,3100000000,-1," + ",".join(["0"] * 15) + "\n",
                    encoding="ascii")
                with self.assertRaisesRegex(ValueError, "trace identity"):
                    trace_summary.summarize(
                        run, window_start_ns=1_200_000_000,
                        window_end_ns=2_000_000_000)
                _write_trace(run, base)
                (run / "trace.csv").write_text(
                    (run / "trace.csv").read_text(encoding="ascii")
                    + "4,9,2,0,0,3100000000,-1," + ",".join(["0"] * 15) + "\n",
                    encoding="ascii")
                with self.assertRaisesRegex(ValueError, "mixed trace"):
                    trace_summary.summarize(
                        run, window_start_ns=1_200_000_000,
                        window_end_ns=2_000_000_000)
                _write_trace(run, base)
                (run / "trace.incomplete.csv").touch()
                with self.assertRaisesRegex(ValueError, "incomplete"):
                    trace_summary.summarize(
                        run, window_start_ns=1_200_000_000,
                        window_end_ns=2_000_000_000)
                (run / "trace.incomplete.csv").unlink()
                with self.assertRaisesRegex(ValueError, "approved temp"):
                    trace_summary.summarize(
                        root.parent / "mirax_smoke_outside",
                        window_start_ns=1_200_000_000,
                        window_end_ns=2_000_000_000)
                _write_trace(run, [(1, 0, 1_500_000_000, 1, 0, 0)])
                with self.assertRaisesRegex(ValueError, "packet observation"):
                    trace_summary.summarize(
                        run, window_start_ns=1_200_000_000,
                        window_end_ns=2_000_000_000)

    def test_gap_summary_rejects_reordered_local_timestamps(self) -> None:
        """Never sort corrupt event times into an apparently smooth cadence."""
        with self.assertRaisesRegex(ValueError, "nonmonotonic local stage"):
            trace_summary._gap_summary([2_000_000_000, 1_999_000_000])
        self.assertEqual(trace_summary._gap_summary([2_000_000_000]), {
            "samples": 0, "median_ms": None, "p95_ms": None, "max_ms": None,
        })

    def test_queue_depth_null_vs_zero_and_full_trace_output_monotonicity(
            self) -> None:
        """Distinguish absent queue from 0 and reject outside reversals."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            run = root / "mirax_smoke_remediation"
            run.mkdir()
            (run / "summary.json").write_text(
                json.dumps({"status": "complete", "errors": []}),
                encoding="utf-8")
            with patch.object(trace_summary, "TEMP_ROOT", root):
                _write_trace(run, [
                    (0, 0, 1_000_000_000, -1, 0, 0),
                    (2, 0, 1_500_000_000, 1, 5, 0),
                    (4, 0, 2_200_000_000, -1, 0, 0),
                    (5, 0, 2_210_000_000, -1, 0, 1),
                    (6, 0, 0, -1, 0, 0),
                    (0, 0, 3_500_000_000, -1, 0, 0),
                ])
                no_queue = trace_summary.summarize(
                    run, window_start_ns=2_000_000_000,
                    window_end_ns=2_500_000_000)["playback_window"]
                self.assertIsNone(no_queue["max_queue_depth"])
                self.assertEqual(
                    no_queue[
                        "excluded_surface_rendered_callbacks_whole_trace"], 1)

                _write_trace(run, [
                    (0, 0, 1_000_000_000, -1, 0, 0),
                    (1, 0, 2_100_000_000, 1, 0, 0),
                    (3, 0, 2_200_000_000, 1, 0, 0),
                    (0, 0, 3_500_000_000, -1, 0, 0),
                ])
                zero_queue = trace_summary.summarize(
                    run, window_start_ns=2_000_000_000,
                    window_end_ns=2_500_000_000)["playback_window"]
                self.assertEqual(zero_queue["max_queue_depth"], 0)

                _write_trace(run, [
                    (0, 0, 1_000_000_000, -1, 0, 0),
                    (2, 0, 1_500_000_000, 1, -1, 0),
                    (0, 0, 3_500_000_000, -1, 0, 0),
                ])
                with self.assertRaisesRegex(ValueError, "trace identity"):
                    trace_summary.summarize(
                        run, window_start_ns=2_000_000_000,
                        window_end_ns=2_500_000_000)

                for stage in (4, 5):
                    _write_trace(run, [
                        (0, 0, 1_000_000_000, -1, 0, 0),
                        (stage, 0, 2_200_000_000, -1, 0, 0),
                        (stage, 0, 3_000_000_000, -1, 0, 0),
                        (stage, 0, 2_300_000_000, -1, 0, 0),
                        (0, 0, 3_500_000_000, -1, 0, 0),
                    ])
                    with self.assertRaisesRegex(
                            ValueError, "nonmonotonic local stage"):
                        trace_summary.summarize(
                            run, window_start_ns=2_000_000_000,
                            window_end_ns=2_500_000_000)


def _mk_run(root: Path, name: str) -> Path:
    """Create a completed run dir under root."""
    run = root / name
    run.mkdir()
    (run / "summary.json").write_text(
        json.dumps({"status": "complete", "errors": []}),
        encoding="utf-8")
    return run


def _write_full(run: Path,
                rows: list[dict[int, int]]) -> None:
    """Write 22-col rows from col-index dicts; ordinal/session fixed."""
    lines: list[str] = []
    for ordinal, cols in enumerate(rows):
        rec = [0] * 22
        rec[0:3] = [ordinal, 1, 2]
        rec[6] = -1
        rec[8] = -1
        rec[12] = -1
        rec[16] = -1
        rec[17] = -1
        for idx, val in cols.items():
            rec[idx] = val
        lines.append(",".join(map(str, rec)))
    (run / "trace.csv").write_text(
        "\n".join(lines) + "\n", encoding="ascii")


def _row(stage: int, clock: int, reason: int = 0,
         cols: dict[int, int] | None = None) -> dict[int, int]:
    """Build a col-dict row with stage/clock/reason preset."""
    out: dict[int, int] = {3: stage, 4: reason, 5: clock}
    out.update(cols or {})
    return out


class Fps60HzAwarenessTests(unittest.TestCase):
    """Additive fps_60hz_awareness keeps old keys untouched."""

    def test_active_trim_removes_sparse_tails(self) -> None:
        """5fps head/tail cut around 60fps core; delta > 0."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run = _mk_run(root, "mirax_smoke_fps_trim")
            rows: list[dict[int, int]] = []
            rows.append(_row(0, 0))
            pes_seq = 0
            base = 0
            # Sparse head: 5 PES/s for 2 s.
            for sec in range(2):
                for k in range(5):
                    t = base + sec * 1_000_000_000 + k * 200_000_000
                    rows.append(_row(1, t, cols={6: pes_seq}))
                    pes_seq += 1
            # Dense core: 60 PES/s for 2 s.
            core0 = base + 2_000_000_000
            for k in range(120):
                t = core0 + k * 16_666_666
                rows.append(_row(1, t, cols={6: pes_seq}))
                pes_seq += 1
            # Sparse tail: 5 PES/s for 2 s.
            tail0 = base + 4_000_000_000
            for sec in range(2):
                for k in range(5):
                    t = tail0 + sec * 1_000_000_000 + k * 200_000_000
                    rows.append(_row(1, t, cols={6: pes_seq}))
                    pes_seq += 1
            # Renders: 5fps head/tail, 60fps core.
            renders: list[int] = []
            for sec in range(2):
                for k in range(5):
                    renders.append(
                        base + sec * 1_000_000_000 + k * 200_000_000)
            for k in range(120):
                renders.append(core0 + k * 16_666_666)
            for sec in range(2):
                for k in range(5):
                    renders.append(
                        tail0 + sec * 1_000_000_000 + k * 200_000_000)
            for t in sorted(renders):
                rows.append(_row(6, t, cols={6: -1}))
            rows.append(_row(0, 6_000_000_000))
            _write_full(run, rows)
            with patch.object(trace_summary, "TEMP_ROOT", root):
                rep = trace_summary.summarize(run)
            fps = rep["fps_60hz_awareness"]
            self.assertTrue(fps["active_window"]["detected"])
            self.assertGreater(
                fps["static_dilution"][
                    "whole_vs_active_fps_delta"], 0)
            self.assertGreater(
                fps["static_dilution"]["excluded_head_s"], 0)
            self.assertGreater(
                fps["static_dilution"]["excluded_tail_s"], 0)
            # Old keys intact.
            self.assertIn("sha256", rep)
            self.assertIn("pes_assembly_to_codec_input", rep)

    def test_source_pts_skips_counted(self) -> None:
        """33.333ms PTS jumps land in over_25ms and skipped."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run = _mk_run(root, "mirax_smoke_fps_pts")
            rows: list[dict[int, int]] = []
            rows.append(_row(0, 0))
            pts = 0
            # 50 dense PES in one bucket forces detection.
            for k in range(50):
                t = 100_000_000 + k * 16_666_666
                if 10 <= k < 14:
                    pts += 3000  # 33.333 ms skip x4
                else:
                    pts += 1500  # 16.667 ms nominal
                rows.append(_row(1, t, cols={6: k, 12: pts}))
                rows.append(_row(6, t + 5_000_000, cols={6: -1}))
            rows.append(_row(0, 2_000_000_000))
            _write_full(run, rows)
            with patch.object(trace_summary, "TEMP_ROOT", root):
                rep = trace_summary.summarize(run)
            skips = rep["fps_60hz_awareness"][
                "source_pts_skips"]
            self.assertEqual(skips["over_25ms_count"], 4)
            self.assertEqual(
                skips["estimated_skipped_frames"], 4)
            self.assertGreater(skips["estimated_fps_loss"], 0)

    def test_wire_rtp_gaps_periodic(self) -> None:
        """Periodic ~307ms >=80ms gaps; onset median ~307."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run = _mk_run(root, "mirax_smoke_fps_wire")
            rows: list[dict[int, int]] = []
            rows.append(_row(0, 0))
            seq = 0
            # 60 dense PES to force detection.
            for k in range(60):
                t = 100_000_000 + k * 16_666_666
                rows.append(_row(1, t, cols={6: k}))
                rows.append(_row(6, t + 5_000_000, cols={6: -1}))
            # Wire packets: clusters every ~307ms with gaps.
            base = 100_000_000
            t = base
            for burst in range(4):
                for k in range(3):
                    t += 5_000_000
                    rows.append(_row(0, t, cols={7: seq}))
                    seq += 1
                if burst < 3:
                    t += 292_000_000  # ~307ms onset gap
            rows.append(_row(0, 3_000_000_000))
            _write_full(run, rows)
            with patch.object(trace_summary, "TEMP_ROOT", root):
                rep = trace_summary.summarize(run)
            wire = rep["fps_60hz_awareness"]["wire_rtp_gaps"]
            self.assertGreaterEqual(wire["count_ge_80ms"], 3)
            self.assertGreater(wire["total_gap_ms"], 0)
            med = wire["onset_period_median_ms"]
            self.assertIsNotNone(med)
            assert med is not None
            self.assertAlmostEqual(med, 307.0, delta=30.0)
            self.assertEqual(wire["missing_seq_count"], 0)
            self.assertEqual(wire["reordered_count"], 0)
            self.assertEqual(wire["duplicate_count"], 0)

    def test_receiver_jitter_and_drops(self) -> None:
        """Burst/starved/dwell metrics counted in window."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run = _mk_run(root, "mirax_smoke_fps_rx")
            rows: list[dict[int, int]] = []
            base = 100_000_000
            rows.append(_row(0, 0))
            for k in range(50):
                t = base + k * 16_666_666
                rows.append(_row(1, t, cols={6: k}))
            # Renders with one big jitter gap (no dwell renders
            # interleaved before the gap).
            rt = base + 5_000_000
            rows.append(_row(6, rt, cols={6: -1}))
            rt += 16_666_666
            rows.append(_row(6, rt, cols={6: -1}))
            rt += 50_000_000  # over 26ms
            rows.append(_row(6, rt, cols={6: -1}))
            rt += 100_000_000
            rows.append(_row(6, rt, cols={6: -1}))
            # Decode dwell: input -> output matched on pts.
            for k in range(4):
                it = rt + 50_000_000 + k * 16_666_666
                rows.append(_row(
                    3, it, cols={6: 100 + k, 16: 5000, 17: 1}))
                rows.append(_row(4, it + 8_000_000,
                                 cols={8: 5000, 17: 1}))
                rows.append(_row(6, it + 20_000_000,
                                 cols={8: 5000, 17: 1}))
            # Drops inside window.
            rows.append(_row(5, base + 10_000_000, 10))
            rows.append(_row(2, base + 11_000_000, 12))
            rows.append(_row(3, base + 12_000_000, 4,
                             cols={6: -1}))
            rows.append(_row(0, 3_000_000_000))
            _write_full(run, rows)
            with patch.object(trace_summary, "TEMP_ROOT", root):
                rep = trace_summary.summarize(run)
            rx = rep["fps_60hz_awareness"][
                "receiver_jitter_drops"]
            self.assertEqual(rx["burst_suppressed_count"], 1)
            self.assertEqual(rx["invalid_config_count"], 1)
            self.assertEqual(rx["input_starved_count"], 1)
            self.assertGreaterEqual(
                rx["render_interval_ms"]["over_26ms"], 1)
            self.assertGreater(
                rx["decode_dwell_ms"]["samples"], 0)
            self.assertGreater(
                rx["present_dwell_ms"]["samples"], 0)

    def test_seq_stats_handles_16bit_rollover(self) -> None:
        """More than 65,536 contiguous packets report 0 duplicates."""
        seqs = [i & 0xFFFF for i in range(70_000)]
        self.assertEqual(trace_summary._seq_stats(seqs), (0, 0, 0))


if __name__ == "__main__":
    unittest.main()
