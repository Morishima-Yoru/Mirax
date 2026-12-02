"""Offline unit tests for latency_probe; no adb, GUI, or live cast."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path
from subprocess import CompletedProcess
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))

from latency_probe import (  # noqa: E402
    LiveError,
    PesFrame,
    QpcPing,
    UibcWriteEvent,
    WinPresentEvent,
    _save_extend_json,
    analyze_run_dir,
    calibrate_qpc_to_trace_clock,
    check_powercfg,
    compute_clock_anchor,
    detect_visual_spikes,
    extract_pes_frames,
    match_uibc_rtt,
    match_win_calibrated_oneway,
    parse_monotonic_logcat,
    parse_target_mode,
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
            "  12.345   111   222 I MiraxUibc : wrote 20 bytes",
            "  12.400   111   222 I MiraxSink : first RTP packet seen",
            "  13.001   111   222 I MIRAX_SYNC : B_00",
            "  13.002   111   222 I MiraxUibc : wrote 30 bytes",
            "  14.000   111   222 I MIRAX_SYNC : A_00",
            "not a logcat line",
        ])
        events = parse_monotonic_logcat(text)
        self.assertEqual(events.first_rtp_mono_ns, 12_400_000_000)
        self.assertEqual(len(events.uibc_writes), 2)
        self.assertEqual(events.uibc_writes[0].mono_ns, 12_345_000_000)
        self.assertEqual(events.uibc_writes[0].num_bytes, 20)
        self.assertEqual(events.sync_marks["B_00"], 13_001_000_000)
        self.assertEqual(events.sync_marks["A_00"], 14_000_000_000)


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
        writes = [UibcWriteEvent(10_000_000_000, 20),
                  UibcWriteEvent(10_050_000_000, 24),
                  UibcWriteEvent(11_000_000_000, 20)]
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

    def test_unanchored_refuses_match(self) -> None:
        report = match_uibc_rtt([UibcWriteEvent(1, 1)], [], None)
        self.assertEqual(report["status"], "unanchored")
        self.assertEqual(report["samples"], 0)


class AnalyzeRunDirTests(unittest.TestCase):
    """Handshake anchor fallback and smoke dir naming stay offline."""

    def _trace_rows(self, base: int) -> list[list[int]]:
        """Build one calm plus one spiking frame."""
        rows = [
            _row(0, base, rtp=1, bytes=500),
            _row(1, base + 1_000, pes=1, first=1, last=1),
            _row(3, base + 2_000, pes=1, in_pts=100, gen=1),
            _row(4, base + 3_000, out_pts=100, gen=1),
            _row(5, base + 4_000, out_pts=100, gen=1),
            _row(6, base + 5_000, out_pts=100, gen=1),
        ]
        for idx in range(30):
            rows.append(_row(0, base + 10_000 + idx * 100,
                             rtp=100 + idx, bytes=1000))
        rows += [
            _row(1, base + 20_000, pes=2, first=100, last=129),
            _row(3, base + 21_000, pes=2, in_pts=200, gen=1),
            _row(4, base + 22_000, out_pts=200, gen=1),
            _row(5, base + 23_000, out_pts=200, gen=1),
            _row(6, base + 24_000, out_pts=200, gen=1),
        ]
        return rows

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
                "  5.100   111   222 I MiraxUibc : wrote 20 bytes\n",
                encoding="utf-8")
            report = analyze_run_dir(run)
        self.assertEqual(report["anchor_offset_ns"],
                         base - 5_000_000_000)
        uibc = report["uibc_rtt"]
        assert isinstance(uibc, dict)
        self.assertEqual(uibc["status"], "ok")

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


class ExtendHelperTests(unittest.TestCase):
    """Extend JSON helper saves and validates stdout."""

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
