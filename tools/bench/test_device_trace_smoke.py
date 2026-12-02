"""Offline fail-closed tests; no ADB, GUI, or collector process is started."""

from __future__ import annotations

import json
import hashlib
from collections.abc import Callable
from contextlib import closing
from datetime import UTC, datetime
from io import StringIO
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from typing import BinaryIO, Final
from unittest.mock import MagicMock, patch

import device_trace_smoke as smoke
import host_pattern as host


def write_pattern_fixture(run_dir: Path, source: Path | None = None) -> None:
    """Write a valid synthetic numeric workload without real pixels."""
    rows = [host.stamp_event(1000004, i, 0, i * 2 + 1, i * 2 + 2,
                             1_000_000_000 + i * 200_000_000,
                             1_010_000_000 + i * 200_000_000)
            for i in range(150)]
    path = source if source is not None else run_dir / "pattern.csv"
    path.write_text("# APP_SIDE_ONLY\n"
                    "session_id,frame_id,mode_id,compose_begin_ns,"
                    "compose_complete_ns,submit_call_ns,submit_return_ns\n"
                    + "".join(
                        ",".join(str(value) for value in vars(row).values())
                        + "\n" for row in rows), encoding="ascii")
    meta = {"schema": 1, "source_sha256": hashlib.sha256(
        Path(host.__file__).read_bytes()).hexdigest(),
        "content_sha256": "a" * 64, "preparation_ns": 1,
        "config": {"width": 480, "height": 270, "step": 2,
                   "cell": 12, "mode": "mixed", "seed": 1, "run": 1,
                   "frames": 150, "pace_ns": 200_000_000},
        "gate": host.workload_gate(rows)}
    sidecar = (path.with_name(path.stem + ".workload.json")
               if source is not None else run_dir / "workload.json")
    sidecar.write_text(json.dumps(meta), encoding="utf-8")


class PatternTests(unittest.TestCase):
    """Check sanitized topology and owned child cleanup offline."""

    @staticmethod
    def screens(x: int = 1920) -> str:
        """Supply exactly one primary and one numeric secondary."""
        return json.dumps([
            {"primary": True, "x": 0, "y": 0,
             "width": 1920, "height": 1080},
            {"primary": False, "x": x, "y": 0,
             "width": 1280, "height": 720}])

    def test_pattern_requires_explicit_live_opt_in(self) -> None:
        """A pattern-only invocation must not touch ADB or the GUI."""
        with patch.object(smoke, "run") as live:
            with self.assertRaises(SystemExit) as error:
                smoke.main(["--pattern"])
            self.assertEqual(error.exception.code, 2)
            live.assert_not_called()

    def test_probe_and_fail_closed_topology(self) -> None:
        """Probe twice, reject malformed, ambiguous and changing bounds."""
        primary, secondary = smoke.parse_screens(self.screens())
        self.assertTrue(primary.primary)
        self.assertEqual(smoke.pattern_origin(secondary), (2320, 225))
        for invalid in ("{}", "[]", self.screens().replace(
                '"primary": false', '"primary": true'),
                self.screens().replace('"width": 1280', '"width": true'),
                self.screens().replace('"width": 1280', '"width": 0')):
            with self.subTest(invalid=invalid):
                with self.assertRaises(smoke.SmokeError):
                    smoke.parse_screens(invalid)
        with self.assertRaisesRegex(smoke.SmokeError, "observed 1"):
            smoke.parse_screens(json.dumps([{
                "primary": True, "x": 0, "y": 0,
                "width": 1920, "height": 1080}]))
        extra = json.loads(self.screens())
        extra.append({"primary": False, "x": -1920, "y": 0,
                      "width": 960, "height": 600})
        with self.assertRaisesRegex(smoke.SmokeError,
                                    r"observed 3; numeric bounds .* -1920"):
            smoke.parse_screens(json.dumps(extra))
        with patch.object(smoke, "probe_screens", side_effect=[
                smoke.parse_screens(self.screens()),
                smoke.parse_screens(self.screens(2560))] * 10), \
                patch.object(smoke.time, "sleep"):
            with self.assertRaisesRegex(smoke.SmokeError,
                                        "bounds changed between probes"):
                smoke.stable_screens()
        with patch.object(smoke, "probe_screens", side_effect=[
                smoke.SmokeError("expected two screens, observed 1")] * 10), \
                patch.object(smoke.time, "sleep"):
            with self.assertRaisesRegex(smoke.SmokeError, "observed 1"):
                smoke.stable_screens()
        stable = smoke.parse_screens(self.screens())
        changed = smoke.parse_screens(self.screens(2560))
        with patch.object(smoke, "probe_screens", side_effect=[
                smoke.SmokeError("transient"), changed, stable,
                stable, stable]), \
                patch.object(smoke.time, "sleep"):
            self.assertEqual(smoke.stable_screens(), stable)
        self.assertEqual(smoke.pattern_origin(smoke.ScreenBounds(
            False, -1920, 0, 960, 600)), (-1680, 165))
        with self.assertRaises(smoke.SmokeError):
            smoke.pattern_origin(smoke.ScreenBounds(
                False, -1000, 0, 479, 300))
        with patch.object(smoke.subprocess, "run", return_value=(
                subprocess.CompletedProcess([], 0,
                                            self.screens().encode(), b""))
                          ) as runner:
            self.assertEqual(smoke.probe_screens()[1], secondary)
            self.assertIn("System.Windows.Forms.Screen",
                          runner.call_args.args[0][-1])

    def test_collector_token_requires_expected_run_root(self) -> None:
        """Never read a collector token outside the selected run root."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            run_dir = root / "mirax" / "mirax_smoke_offline"
            run_dir.mkdir(parents=True)
            token = run_dir / "trace_fake.token"
            process = MagicMock(spec=subprocess.Popen)
            process.stdout = StringIO(
                f"token file: {token}\n"
                f"adb reverse tcp:{smoke.PORT} tcp:{smoke.PORT}\n")
            self.assertEqual(smoke.collector_ready(process, run_dir), token)
            process.stdout = StringIO(
                f"token file: {token}\n"
                f"adb reverse tcp:{smoke.PORT} tcp:{smoke.PORT}\n")
            with self.assertRaisesRegex(smoke.SmokeError,
                                        "collector token outside"):
                smoke.collector_ready(process, root)

    def test_pattern_topology_change_marks_trace_incomplete(self) -> None:
        """Keep FIN cleanup but never report a changed display as complete."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            reference = root / "reference.txt"
            reference.write_text("reference", encoding="ascii")
            device = MagicMock(spec=smoke.Device)
            device.foreground.return_value = "PictureActivity"
            device.private_shell.side_effect = (
                "", "ab" * 16, "ab" * 16, "")
            process = MagicMock(spec=subprocess.Popen)
            process.stdout = None
            process.stderr = None
            process.poll.return_value = 0
            process.returncode = 0
            screens = smoke.parse_screens(self.screens())
            changed = smoke.parse_screens(self.screens(2560))

            def ready(process: subprocess.Popen[str], run_root: Path) -> Path:
                """Model a token placed inside the unique run directory."""
                run_dir = next((root / "mirax").glob("mirax_smoke_*"))
                self.assertEqual(run_root, run_dir)
                token = run_dir / "trace_fake.token"
                token.write_text("ab" * 16 + "\n", encoding="ascii")
                return token

            def finish(*, timeout: float) -> int:
                """Model a collector that cleanly wrote numeric FIN."""
                run_dir = next((root / "mirax").glob("mirax_smoke_*"))
                (run_dir / "trace_fake.csv").write_text(
                    "0,1,2\n", encoding="ascii")
                return 0

            def pattern(screen: smoke.ScreenBounds, run_dir: Path) -> None:
                """Model a pattern with an owned numeric submit file."""
                self.assertEqual(screen, screens[1])
                write_pattern_fixture(run_dir)

            process.wait.side_effect = finish
            with patch.object(smoke, "TEMP_ROOT", root), patch.object(
                    smoke, "Device", return_value=device), patch.object(
                    smoke, "ensure_device"), patch.object(
                    smoke, "ensure_expected_name"), patch.object(
                    smoke, "ensure_reverse_free"), patch.object(
                    smoke, "collector_ready", side_effect=ready), \
                    patch.object(smoke.subprocess, "Popen",
                                 return_value=process) as collector, \
                    patch.object(smoke, "cleanup_ui"), \
                    patch.object(smoke, "command"), \
                    patch.object(smoke, "wait_for_picture",
                                 return_value=True), patch.object(
                    smoke, "stable_screens", side_effect=[screens, changed]), \
                    patch.object(smoke, "run_pattern", side_effect=pattern), \
                    patch.object(smoke.subprocess, "run") as topology_probe:
                with self.assertRaises(smoke.SmokeError):
                    smoke.run("serial", "Name", reference, pattern=True)
                topology_probe.assert_not_called()
            run_dir = next((root / "mirax").glob("mirax_smoke_*"))
            self.assertEqual({file.name for file in run_dir.iterdir()},
                             {"trace.csv", "pattern.csv", "workload.json",
                              "summary.json"})
            self.assertFalse(list(root.glob("mirax_smoke_*")))
            child_args = collector.call_args.args[0]
            self.assertEqual(child_args[1], "-c")
            compile(child_args[2], "<isolated collector>", "exec")
            self.assertEqual(child_args[4], str(run_dir))
            report = json.loads((run_dir / "summary.json").read_text(
                encoding="utf-8"))
            self.assertEqual(report["status"], "incomplete")
            self.assertEqual(report["screens_before"][1]["x"], 1920)
            self.assertEqual(report["screens_after"][1]["x"], 2560)
            self.assertIn("screen topology changed during pattern",
                          report["errors"])
            device.adb.assert_any_call("reverse", "--remove",
                                       f"tcp:{smoke.PORT}")

    def test_initial_topology_failure_observes_once_without_baseline(
            self) -> None:
        """Preserve the exact guard error and all owned cleanup on failure."""
        guard = smoke.SmokeError(
            "screen topology not stable: expected two screens, observed 3")
        for outcome in ("sample", "nonzero", "timeout", "start",
                        "helper_failure"):
            with self.subTest(outcome=outcome):
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    reference = root / "reference.txt"
                    reference.write_text("reference", encoding="ascii")
                    device = MagicMock(spec=smoke.Device)
                    device.private_shell.side_effect = (
                        "", "ab" * 16, "ab" * 16, "")
                    process = MagicMock(spec=subprocess.Popen)
                    process.stdout = None
                    process.stderr = None
                    process.poll.return_value = 0
                    process.returncode = 0

                    def ready(proc: subprocess.Popen[str],
                              run_dir: Path) -> Path:
                        """Create only the synthetic owned token."""
                        token = run_dir / "trace_fake.token"
                        token.write_text("ab" * 16 + "\n", encoding="ascii")
                        return token

                    def observe(args: list[str], **kwargs: object
                                ) -> subprocess.CompletedProcess[bytes]:
                        """Assert the original exception is still active."""
                        self.assertIs(sys.exception(), guard)
                        if outcome == "timeout":
                            raise subprocess.TimeoutExpired(args, 12)
                        if outcome == "start":
                            raise OSError("private details")
                        status = 1 if outcome == "nonzero" else 0
                        return subprocess.CompletedProcess(
                            args, status, b'{"utc":"synthetic"}\n',
                            b"synthetic diagnostic\n")

                    observer_behavior = (
                        RuntimeError("private") if outcome == "helper_failure"
                        else smoke.observe_failed_topology)
                    with patch.object(smoke, "TEMP_ROOT", root), \
                            patch.object(smoke, "Device",
                                         return_value=device), \
                            patch.object(smoke, "ensure_device"), \
                            patch.object(smoke, "ensure_expected_name"), \
                            patch.object(smoke, "ensure_reverse_free"), \
                            patch.object(smoke, "collector_ready",
                                         side_effect=ready), \
                            patch.object(smoke.subprocess, "Popen",
                                         return_value=process), \
                            patch.object(smoke, "cleanup_ui") as cleanup, \
                            patch.object(smoke, "command"), \
                            patch.object(smoke, "wait_for_picture",
                                         return_value=True), \
                            patch.object(smoke, "stable_screens",
                                         side_effect=guard) as screens, \
                            patch.object(smoke, "run_pattern") as pattern, \
                            patch.object(smoke.subprocess, "run",
                                         side_effect=observe) as probe, \
                            patch.object(smoke, "observe_failed_topology",
                                         side_effect=observer_behavior
                                         ) as observer:
                        with self.assertRaises(smoke.SmokeError):
                            smoke.run("serial", "Name", reference,
                                      pattern=True)
                    run_dir = next((root / "mirax").glob("mirax_smoke_*"))
                    self.assertEqual(screens.call_count, 1)
                    observer.assert_called_once_with(run_dir)
                    self.assertFalse((run_dir / "pattern.csv").exists())
                    self.assertFalse((run_dir / "trace.csv").exists())
                    pattern.assert_not_called()
                    cleanup.assert_called_once_with(device, True)
                    device.private_shell.assert_any_call(
                        "rm -- files/trace_next_session")
                    device.adb.assert_any_call("reverse", "--remove",
                                               f"tcp:{smoke.PORT}")
                    process.wait.assert_called()
                    self.assertFalse(list(run_dir.glob("*.token")))
                    report = json.loads((run_dir / "summary.json").read_text(
                        encoding="utf-8"))
                    self.assertEqual(report["status"], "incomplete")
                    self.assertEqual(report["errors"], [str(guard)])
                    self.assertIsNone(report["screens_before"])
                    if outcome == "helper_failure":
                        probe.assert_not_called()
                        self.assertFalse((run_dir / "topology.jsonl").exists())
                        continue
                    self.assertEqual(probe.call_count, 1)
                    self.assertEqual(probe.call_args.args[0], [
                        "powershell.exe", "-NoProfile", "-NonInteractive",
                        "-ExecutionPolicy", "Bypass", "-File",
                        str(Path(smoke.__file__).resolve().with_name(
                            "windows_topology.ps1")), "-Samples", "3",
                        "-IntervalMilliseconds", "1000"])
                    self.assertEqual(probe.call_args.kwargs,
                                     {"capture_output": True, "timeout": 12,
                                      "check": False})
                    self.assertEqual((run_dir / "topology.jsonl").read_bytes(),
                                     (b"" if outcome in ("timeout", "start")
                                      else b'{"utc":"synthetic"}\n'))
                    diagnostic = (run_dir / "topology.stderr.txt").read_text(
                        encoding="utf-8")
                    if outcome == "timeout":
                        self.assertIn("timed out", diagnostic)
                    elif outcome == "nonzero":
                        self.assertIn("exit 1", diagnostic)
                    elif outcome == "start":
                        self.assertIn("failed: OSError", diagnostic)
                        self.assertNotIn("private details", diagnostic)
                    else:
                        self.assertEqual(diagnostic,
                                         "synthetic diagnostic\n")

    def test_topology_diagnostic_write_failure_is_secondary(self) -> None:
        """File errors are visible but cannot replace the original guard."""
        with tempfile.TemporaryDirectory() as directory:
            with patch.object(smoke.subprocess, "run", return_value=(
                    subprocess.CompletedProcess([], 0, b"sample\n", b""))):
                with patch.object(Path, "write_bytes",
                                  side_effect=OSError("private details")), \
                        patch.object(smoke.sys, "stderr", new_callable=StringIO
                                     ) as errors:
                    smoke.observe_failed_topology(Path(directory))
            self.assertIn("topology diagnostic failed", errors.getvalue())
            self.assertNotIn("private details", errors.getvalue())

    def test_readiness_failure_removes_owned_token(self) -> None:
        """A failed collector handshake cannot retain a secret in run dir."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            reference = root / "reference.txt"
            reference.write_text("reference", encoding="ascii")
            process = MagicMock(spec=subprocess.Popen)
            process.poll.return_value = 0
            process.stdout = None
            process.stderr = None

            def not_ready(proc: subprocess.Popen[str], run_dir: Path) -> Path:
                """Model collector crash after writing an owned token."""
                (run_dir / "trace_orphan.token").write_text(
                    "ab" * 16, encoding="ascii")
                raise smoke.SmokeError("collector readiness timeout")

            with patch.object(smoke, "TEMP_ROOT", root), patch.object(
                    smoke, "ensure_device"), patch.object(
                    smoke, "ensure_expected_name"), patch.object(
                    smoke, "ensure_reverse_free"), patch.object(
                    smoke, "collector_ready", side_effect=not_ready), \
                    patch.object(smoke, "cleanup_ui"), patch.object(
                    smoke.subprocess, "Popen", return_value=process):
                with self.assertRaises(smoke.SmokeError):
                    smoke.run("serial", "Name", reference, pattern=True)
            run_dir = next((root / "mirax").glob("mirax_smoke_*"))
            self.assertFalse(list(run_dir.glob("*.token")))
            self.assertEqual(json.loads((run_dir / "summary.json").read_text(
                encoding="utf-8"))["status"], "incomplete")

    def test_reparse_root_rejected_before_collector(self) -> None:
        """Fail before starting owned processes if run root is redirected."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            reference = root / "reference.txt"
            reference.write_text("reference", encoding="ascii")
            with patch.object(smoke, "TEMP_ROOT", root), patch.object(
                    smoke, "ensure_device"), patch.object(
                    smoke, "ensure_expected_name"), patch.object(
                    smoke, "ensure_reverse_free"), patch.object(
                    Path, "is_junction",
                    lambda path: path == root / "mirax"), patch.object(
                    smoke.subprocess, "Popen") as collector:
                with self.assertRaisesRegex(
                        smoke.SmokeError, "run root is not approved"):
                    smoke.run("serial", "Name", reference, pattern=True)
            collector.assert_not_called()

    def test_owned_pattern_process_mapping_and_timeout(self) -> None:
        """Run only our child; require reported actual numeric placement."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            secondary = smoke.parse_screens(self.screens())[1]
            process = MagicMock(spec=subprocess.Popen)
            process.returncode = 0
            process.poll.return_value = 0
            process.communicate.return_value = ("PLACED 2320 225 480 270\n",
                                                "")
            with patch.object(smoke, "TEMP_ROOT", root), patch.object(
                    smoke.subprocess, "Popen", return_value=process):
                # Missing output cannot be reported as a successful run.
                with self.assertRaises(smoke.SmokeError):
                    smoke.run_pattern(secondary, root)
                process.communicate.return_value = (
                    "PLACED 2321 225 480 270\n", "")
                with self.assertRaises(smoke.SmokeError):
                    smoke.run_pattern(secondary, root)
                process.communicate.side_effect = subprocess.TimeoutExpired(
                    "host_pattern.py", 120)
                process.poll.return_value = None
                with self.assertRaises(smoke.SmokeError):
                    smoke.run_pattern(secondary, root)
                process.communicate.assert_called_with(timeout=120)
                process.terminate.assert_called_once()
                process.wait.assert_called_once_with(timeout=5)
            self.assertFalse(list(root.glob("pattern_*.csv")))
            process.poll.return_value = 0
            process.communicate.side_effect = None

            def start(args: list[str], **kwargs: object) -> MagicMock:
                """Model an owned process with verified numeric output."""
                source = Path(args[-1])
                write_pattern_fixture(root, source)
                process.communicate.return_value = (
                    f"PLACED 2320 225 480 270\n"
                    f"wrote 150 numeric rows to {source}\n", "")
                return process

            with patch.object(smoke, "TEMP_ROOT", root), patch.object(
                    smoke.subprocess, "Popen", side_effect=start):
                smoke.run_pattern(secondary, root)
            self.assertTrue((root / "pattern.csv").is_file())
            self.assertFalse(list(root.glob("pattern_*.csv")))


class RejectedPatternTests(unittest.TestCase):
    """Preserve child-owned partial numeric evidence after rejection."""

    def test_partial_child_is_rejected_without_erasing_rows(self) -> None:
        """A failed process retains rows/sidecar but never passes placement."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            secondary = smoke.parse_screens(PatternTests.screens())[1]
            process = MagicMock(spec=subprocess.Popen)
            process.returncode = 2
            process.poll.return_value = 2

            def start(args: list[str], **kwargs: object) -> MagicMock:
                """Produce a bounded failed child with an incomplete CSV."""
                source = Path(args[-1])
                write_pattern_fixture(root, source)
                rows = source.read_text(encoding="utf-8").splitlines()
                source.write_text("\n".join(rows[:6]) + "\n",
                                  encoding="utf-8")
                process.communicate.return_value = (
                    "PLACED 2320 225 480 270\n"
                    f"wrote 4 numeric rows to {source}\n", "")
                return process

            with patch.object(smoke.subprocess, "Popen", side_effect=start):
                with self.assertRaises(smoke.SmokeError):
                    smoke.run_pattern(secondary, root)
            self.assertEqual(len((root / "pattern.csv").read_text(
                encoding="utf-8").splitlines()), 6)
            self.assertTrue((root / "workload.json").is_file())
            self.assertFalse(list(root.glob("pattern_*.csv")))


class WorkloadTests(unittest.TestCase):
    """Reject incomplete or forged metadata even with a success flag."""

    def test_valid_missing_and_tampered_metadata(self) -> None:
        """Recompute cadence from all numeric rows and compare identities."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            write_pattern_fixture(root)
            meta = smoke.validate_workload(root)
            self.assertTrue(smoke.same_workload(meta, meta))
            self.assertFalse(smoke.same_workload({}, {}))
            other = dict(meta, content_sha256="b" * 64)
            self.assertFalse(smoke.same_workload(meta, other))
            path = root / "workload.json"
            path.unlink()
            with self.assertRaises(smoke.SmokeError):
                smoke.validate_workload(root)
            path.write_text("{broken", encoding="utf-8")
            with self.assertRaises(smoke.SmokeError):
                smoke.validate_workload(root)
            for changed in (dict(meta, content_sha256="bad"),
                            dict(meta, source_sha256="0" * 64),
                            dict(meta, schema=True),
                            dict(meta, config={**meta["config"],
                                               "seed": True}),
                            dict(meta, config={"frames": 150}),
                            dict(meta, gate={"accepted": True}),
                            dict(meta, gate={**meta["gate"],
                                             "count": 150.0}),
                            dict(meta, missed_deadline_ns=200_000_000)):
                path.write_text(json.dumps(changed), encoding="utf-8")
                with self.assertRaises(smoke.SmokeError):
                    smoke.validate_workload(root)
            path.write_text(json.dumps(meta), encoding="utf-8")
            csv_path = root / "pattern.csv"
            csv_path.write_text(csv_path.read_text(encoding="utf-8")
                                .replace("1000004,1,", "1000004,2,", 1),
                                encoding="utf-8")
            with self.assertRaises(smoke.SmokeError):
                smoke.validate_workload(root)
            write_pattern_fixture(root)
            csv_path.write_text(
                csv_path.read_text(encoding="utf-8") +
                csv_path.read_text(encoding="utf-8").splitlines()[-1] +
                "\n", encoding="utf-8")
            with self.assertRaises(smoke.SmokeError):
                smoke.validate_workload(root)


class ControlTests(unittest.TestCase):
    """Assert exact foreground controls and private token constraints."""

    @staticmethod
    def xml(*nodes: str) -> str:
        """Build an app screen within a synthetic UiAutomator hierarchy."""
        package = smoke.PACKAGE
        return (f'<hierarchy><node package="{package}" '
                'bounds="[0,0][200,100]" enabled="true">' +
                "".join(nodes) + "</node></hierarchy>")

    @staticmethod
    def node(text: str, bounds: str = "[0,2][120,40]",
             clickable: str = "true", enabled: str = "true",
             package: str = smoke.PACKAGE) -> str:
        """Build one synthetic accessible control."""
        return (f'<node text="{text}" bounds="{bounds}" package="{package}" '
                f'clickable="{clickable}" enabled="{enabled}"/>')

    def test_token_must_be_exact_lowercase_128_bit_hex(self) -> None:
        """Reject truncated, extended, uppercase, and nonhex credentials."""
        self.assertEqual(smoke.validate_token("ab" * 16 + "\n"), "ab" * 16)
        for invalid in ("ab" * 15, "ab" * 17, "AB" * 16, "zz" * 16):
            with self.subTest(invalid=invalid):
                with self.assertRaises(smoke.SmokeError):
                    smoke.validate_token(invalid)

    def test_only_unique_clickable_enabled_exact_control(self) -> None:
        """Select one target without prefix or duplicate matches."""
        xml = self.xml(self.node("Start broadcast"),
                       self.node("Start broadcast below"))
        self.assertEqual(smoke.select_control(
            xml, "Start broadcast"), (60, 21))
        cases = (self.xml(),
                 self.xml(self.node("End connection"),
                          self.node("End connection")),
                 self.xml(self.node("End connection", "bad")),
                 self.xml(self.node("End connection", "[5,5][5,8]")),
                 self.xml(self.node("End connection", "[0,0][201,40]")),
                 self.xml(self.node("End connection", enabled="false")),
                 self.xml(self.node("End connection", package="other.app")),
                 self.xml(self.node("End connection", clickable="false")))
        for xml in cases:
            with self.subTest(xml=xml), self.assertRaises(smoke.SmokeError):
                smoke.select_control(xml, "End connection")

    def test_child_text_uses_unique_enabled_clickable_parent(self) -> None:
        """Resolve text nodes only through a valid clickable parent."""
        xml = self.xml(f'<node text="" clickable="true" enabled="true" '
                       f'package="{smoke.PACKAGE}" '
                       'bounds="[10,10][30,30]">' +
                       self.node("End connection", clickable="false") +
                       '</node>')
        self.assertEqual(smoke.select_control(xml, "End connection"), (20, 20))

    def test_cross_package_parent_is_refused(self) -> None:
        """Never traverse a foreign clickable parent for app text."""
        xml = self.xml('<node package="other.app" clickable="true" '
                       'enabled="true" bounds="[0,0][150,60]">' +
                       self.node("Start broadcast", clickable="false") +
                       '</node>')
        with self.assertRaises(smoke.SmokeError):
            smoke.select_control(xml, "Start broadcast")

    @patch.object(smoke, "command")
    def test_foreground_accepts_short_and_full_app_components(
            self, command: object) -> None:
        """Recognize actual dumpsys components without accepting other apps."""
        device = smoke.Device("device-123")
        for component in (".MainActivity", "MainActivity",
                          "me.trinitrix.mirax.MainActivity"):
            command.return_value = (
                "  mCurrentFocus=Window{4621bab u0 "
                f"{smoke.PACKAGE}/{component}}}\n")
            self.assertEqual(device.foreground(), "MainActivity")
        command.return_value = (
            "mCurrentFocus=Window{123 u0 other.app/.MainActivity}\n")
        with self.assertRaises(smoke.SmokeError):
            device.foreground()

    @patch.object(smoke, "command")
    def test_adb_targets_only_requested_serial(self, command: object) -> None:
        """Ensure all device calls carry an explicit -s serial."""
        device = smoke.Device("device-123")
        device.adb("reverse", "--list")
        command.assert_called_once_with(
            ["adb", "-s", "device-123", "reverse", "--list"],
            timeout=15, input_text=None)

    @patch.object(smoke, "command")
    def test_private_shell_is_one_quoted_non_pty_command(
            self, command: object) -> None:
        """Preserve redirects and semicolons inside run-as sh -c."""
        smoke.Device("device-123").private_shell(
            "umask 077; cat > files/trace_next_session", input_text="ab" * 16)
        args = command.call_args.args[0]
        self.assertEqual(args[:5], ["adb", "-s", "device-123", "shell", "-T"])
        self.assertEqual(len(args), 6)
        self.assertEqual(args[5],
                         "run-as me.trinitrix.mirax sh -c "
                         "'umask 077; cat > files/trace_next_session'")
        self.assertEqual(command.call_args.kwargs["input_text"], "ab" * 16)

    @patch.object(smoke, "command")
    def test_other_authorized_devices_are_refused(
            self, command: object) -> None:
        """A selected serial does not authorize a second online device."""
        command.return_value = ("List of devices attached\n"
                                "device-123\tdevice\nother\tdevice\n")
        with self.assertRaises(smoke.SmokeError):
            smoke.ensure_device(smoke.Device("device-123"))
        command.assert_called_once_with(["adb", "devices"])

    @patch.object(smoke, "command")
    def test_wrong_settings_name_is_refused(self, command: object) -> None:
        """Reject a requested target different from device settings."""
        command.return_value = "Actual name\n"
        with self.assertRaises(smoke.SmokeError):
            smoke.ensure_expected_name(smoke.Device("device-123"), "Other")

    @patch.object(smoke, "command")
    def test_reverse_conflict_is_refused(self, command: object) -> None:
        """Never replace a pre-existing mapping on the selected device."""
        mapping = f"device-123 tcp:{smoke.PORT} tcp:{smoke.PORT}\n"
        command.return_value = mapping
        with self.assertRaises(smoke.SmokeError):
            smoke.ensure_reverse_free(smoke.Device("device-123"))

    @patch.object(smoke, "command")
    def test_cleanup_targets_only_active_picture_and_home(
            self, command: object) -> None:
        """Do not touch an unrelated foreground app during UI cleanup."""
        device = smoke.Device("device-123")
        with patch.object(device, "foreground", return_value="OtherActivity"):
            with self.assertRaises(smoke.SmokeError):
                smoke.cleanup_ui(device, True)
        command.assert_not_called()

    def test_transient_foreign_focus_does_not_abort_observation(self) -> None:
        """A system overlay may temporarily cover the app during PLAY."""
        device = MagicMock(spec=smoke.Device)
        device.foreground.side_effect = [
            smoke.SmokeError("other app foreground"), "PictureActivity"]
        with patch.object(smoke.time, "sleep") as sleep:
            self.assertTrue(smoke.wait_for_picture(device, seconds=5))
        sleep.assert_called_once_with(2)
        device.adb.assert_not_called()

    def test_unrecognized_focus_failure_remains_fatal(self) -> None:
        """Only the known transient-other-app focus is retryable."""
        device = MagicMock(spec=smoke.Device)
        device.foreground.side_effect = smoke.SmokeError(
            "ambiguous foreground")
        with self.assertRaisesRegex(smoke.SmokeError,
                                    "ambiguous foreground"):
            smoke.wait_for_picture(device, seconds=5)
        device.adb.assert_not_called()

    def test_failed_control_removes_only_its_remote_dump(self) -> None:
        """A failed UI match still removes the just-created remote XML."""
        device = smoke.Device("device-123")
        calls: list[tuple[str, ...]] = []

        def adb(*args: str, timeout: float = 15,
                input_text: str | None = None) -> str:
            """Return a hierarchy without the requested button."""
            calls.append(args)
            if args[:2] == ("exec-out", "cat"):
                return "<hierarchy/>"
            return ""

        with patch.object(device, "foreground", return_value="MainActivity"):
            with patch.object(device, "adb", side_effect=adb):
                with self.assertRaises(smoke.SmokeError):
                    device.control("Start broadcast", ("MainActivity",))
        self.assertEqual(calls[0][:3], ("shell", "uiautomator", "dump"))
        self.assertEqual(calls[-1][:3], ("shell", "rm", "-f"))
        self.assertEqual(calls[0][3], calls[-1][3])
        self.assertFalse(any(args[:3] == ("shell", "input", "tap")
                             for args in calls))

    @patch.object(smoke.subprocess, "run")
    def test_command_never_uses_shell(self, run: object) -> None:
        """Pass argument vectors, including the guard script, unchanged."""
        run.return_value = subprocess.CompletedProcess([], 0, b"ok", b"")
        self.assertEqual(smoke.command(["powershell.exe", "-File", "a b.ps1"]),
                         "")
        self.assertEqual(run.call_args.args[0],
                         ["powershell.exe", "-File", "a b.ps1"])
        self.assertNotIn("shell", run.call_args.kwargs)
        smoke.command(["adb", "shell", "cat"], input_text="✕")
        self.assertEqual(run.call_args.kwargs["input"], "✕".encode("utf-8"))
        self.assertFalse(run.call_args.kwargs.get("text", False))

    def test_command_decodes_utf8_xml_and_invalid_bytes(self) -> None:
        """Decode real subprocess bytes without locale-dependent cp950."""
        xml = self.xml(self.node("End connection"), self.node("✕"))
        args = [sys.executable, "-c",
                "import sys; sys.stdout.buffer.write("
                "bytes.fromhex(sys.argv[1]))"]
        decoded = smoke.command([*args, xml.encode("utf-8").hex()])
        self.assertEqual(smoke.select_control(decoded, "End connection"),
                         (60, 21))
        with self.assertRaisesRegex(smoke.SmokeError,
                                    "invalid UTF-8 command output"):
            smoke.command([*args, "ff"])

    @patch.object(smoke.subprocess, "run")
    def test_cast_reason_is_static_and_only_from_powershell_stderr(
            self, run: MagicMock) -> None:
        """Expose exact approved guard lines, never arbitrary output."""
        token = "ab" * 16
        reason = "Recent workstation input; aborting"
        for approved in (reason, "Display topology is inconsistent",
                         "Idle or topology changed before input",
                         "No unique exact OCR match; no connection attempted"):
            with self.subTest(approved=approved):
                run.return_value = subprocess.CompletedProcess(
                    [], 1, f"private stdout {token}".encode(),
                    f"{approved}\r\nAt private {token}".encode() + b"\xff")
                with self.assertRaises(smoke.SmokeError) as caught:
                    smoke.command(["powershell.exe", "-File", "guard.ps1"])
                self.assertEqual(str(caught.exception),
                                 f"Cast guard: {approved}")
                self.assertNotIn(token, str(caught.exception))
        for args, stderr in (
                (["powershell.exe"], f"unknown error {token}"),
                (["powershell.exe"], f"{reason} {token}"),
                (["adb"], reason)):
            with self.subTest(args=args, stderr=stderr):
                run.return_value = subprocess.CompletedProcess(
                    [], 1, f"{reason} {token}".encode(), stderr.encode())
                with self.assertRaises(smoke.SmokeError) as caught:
                    smoke.command(args)
                self.assertEqual(str(caught.exception),
                                 f"command failed: {args[0]} (exit 1)")

    def test_fin_precedes_reverse_removal_and_needs_final_csv(self) -> None:
        """Only verified FIN promotes; a failed exit records a safe reason."""
        for artifact in ("missing", "incomplete", "nonzero", "complete"):
            with self.subTest(artifact=artifact):
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    token_file = root / "trace_fake.token"
                    token_file.write_text("ab" * 16 + "\n", encoding="ascii")
                    events: list[str] = []
                    device = MagicMock(spec=smoke.Device)
                    device.foreground.return_value = "PictureActivity"
                    device.private_shell.side_effect = (
                        "", "ab" * 16, "ab" * 16, "")

                    def adb(*args: str) -> str:
                        """Track ownership-sensitive reverse operations."""
                        if args[:2] == ("reverse", "--remove"):
                            events.append("reverse removed")
                        return ""

                    device.adb.side_effect = adb
                    process = MagicMock(spec=subprocess.Popen)
                    process.stdout = None
                    process.stderr = None
                    process.poll.return_value = 0
                    process.returncode = 2 if artifact == "nonzero" else 0

                    def wait(*, timeout: float) -> int:
                        """Simulate exit with an optional FIN artifact."""
                        events.append("collector waited")
                        if artifact != "missing":
                            suffix = (".csv" if artifact == "complete"
                                      else ".incomplete.csv")
                            (root / ("trace_fake" + suffix)).write_text(
                                "0,1,2\n", encoding="ascii")
                        return 0

                    process.wait.side_effect = wait
                    with patch.object(smoke, "TEMP_ROOT", root), \
                            patch.object(smoke, "Device",
                                         return_value=device), \
                            patch.object(smoke, "ensure_device"), \
                            patch.object(smoke, "ensure_expected_name"), \
                            patch.object(smoke, "ensure_reverse_free"), \
                            patch.object(smoke, "collector_ready",
                                         return_value=token_file), \
                            patch.object(smoke.subprocess, "Popen",
                                         return_value=process), \
                            patch.object(smoke, "cleanup_ui",
                                         side_effect=lambda *args:
                                         events.append("UI ended")), \
                            patch.object(smoke, "command") as commands, \
                            patch.object(smoke.time, "sleep"):
                        if artifact == "complete":
                            summary = smoke.run("device-123", "Name",
                                                token_file)
                        else:
                            with self.assertRaises(smoke.SmokeError):
                                smoke.run("device-123", "Name", token_file)
                            summary = next(
                                root.glob("mirax_smoke_*/summary.json"))
                    script = device.private_shell.call_args_list[0].args[0]
                    self.assertIn("umask 077; mkdir -p files; set -C", script)
                    self.assertIn("wc -c < files/trace_next_session", script)
                    self.assertEqual(
                        device.private_shell.call_args_list[0].kwargs,
                        {"input_text": "ab" * 16})
                    self.assertEqual(commands.call_args.args[0][1:5],
                                     ["-NoProfile", "-ExecutionPolicy",
                                      "Bypass", "-File"])
                    status = json.loads(summary.read_text(encoding="utf-8"))
                    expected = ("complete" if artifact == "complete"
                                else "incomplete")
                    self.assertEqual(status["status"], expected)
                    if artifact == "nonzero":
                        self.assertIn(
                            "collector exited 2 without verified FIN",
                            status["errors"])
                    self.assertTrue(status["observed_picture_activity"])
                    self.assertLess(events.index("UI ended"),
                                    events.index("collector waited"))
                    self.assertLess(events.index("collector waited"),
                                    events.index("reverse removed"))

    def test_unexpected_ui_cleanup_releases_resources(self) -> None:
        """UI failure cannot skip sentinel, collector, or reverse cleanup."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            token_file = root / "trace_fake.token"
            token_file.write_text("ab" * 16 + "\n", encoding="ascii")
            events: list[str] = []
            device = MagicMock(spec=smoke.Device)
            device.private_shell.side_effect = (
                "", "ab" * 16, "ab" * 16, "")
            device.foreground.return_value = "PictureActivity"

            def adb(*args: str) -> str:
                """Track reverse release after failed UI cleanup."""
                if args[:2] == ("reverse", "--remove"):
                    events.append("reverse removed")
                return ""

            device.adb.side_effect = adb
            process = MagicMock(spec=subprocess.Popen)
            process.poll.return_value = None
            process.stdout = None
            process.stderr = None
            process.wait.side_effect = lambda *, timeout: events.append(
                "collector reaped")
            with patch.object(smoke, "TEMP_ROOT", root), \
                    patch.object(smoke, "Device", return_value=device), \
                    patch.object(smoke, "ensure_device"), \
                    patch.object(smoke, "ensure_expected_name"), \
                    patch.object(smoke, "ensure_reverse_free"), \
                    patch.object(smoke, "collector_ready",
                                 return_value=token_file), \
                    patch.object(smoke.subprocess, "Popen",
                                 return_value=process), \
                    patch.object(smoke, "cleanup_ui",
                                 side_effect=TypeError("private token")), \
                    patch.object(smoke, "command"), \
                    patch.object(smoke.time, "sleep"):
                with self.assertRaises(smoke.SmokeError):
                    smoke.run("device-123", "Name", token_file)
            self.assertEqual(device.private_shell.call_args_list[-1].args[0],
                             "rm -- files/trace_next_session")
            self.assertIn("collector reaped", events)
            self.assertIn("reverse removed", events)
            self.assertFalse(token_file.exists())
            summary = next(root.glob("mirax_smoke_*/summary.json"))
            errors = json.loads(summary.read_text(encoding="utf-8"))["errors"]
            self.assertIn("UI cleanup failed: TypeError", errors)
            self.assertNotIn("private token", str(errors))

    def test_failed_cast_cancels_collector_before_reverse(self) -> None:
        """A pre-connection guard failure is not a FIN timeout."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            token_file = root / "trace_fake.token"
            token_file.write_text("ab" * 16 + "\n", encoding="ascii")
            events: list[str] = []
            device = MagicMock(spec=smoke.Device)
            device.private_shell.side_effect = ("", "ab" * 16,
                                                "ab" * 16, "")

            def adb(*args: str) -> str:
                """Track reverse removal after collector cancellation."""
                if args[:2] == ("reverse", "--remove"):
                    events.append("reverse removed")
                return ""

            device.adb.side_effect = adb
            process = MagicMock(spec=subprocess.Popen)
            process.stdout = None
            process.stderr = None
            process.poll.return_value = None

            def wait(*, timeout: float) -> int:
                """Reject a FIN wait and record owned-process reaping."""
                self.assertEqual(timeout, 5)
                events.append("collector reaped")
                return 0

            process.wait.side_effect = wait
            process.terminate.side_effect = lambda: events.append(
                "collector terminated")
            with patch.object(smoke, "TEMP_ROOT", root), \
                    patch.object(smoke, "Device", return_value=device), \
                    patch.object(smoke, "ensure_device"), \
                    patch.object(smoke, "ensure_expected_name"), \
                    patch.object(smoke, "ensure_reverse_free"), \
                    patch.object(smoke, "collector_ready",
                                 return_value=token_file), \
                    patch.object(smoke.subprocess, "Popen",
                                 return_value=process), \
                    patch.object(smoke, "cleanup_ui",
                                 side_effect=lambda *args:
                                 events.append("UI ended")), \
                    patch.object(smoke, "command",
                                 side_effect=smoke.SmokeError(
                                     "Cast guard: Recent workstation input; "
                                     "aborting")), \
                    patch.object(smoke.subprocess, "run") as topology_probe:
                with self.assertRaises(smoke.SmokeError):
                    smoke.run("device-123", "Name", token_file)
                topology_probe.assert_not_called()
            status = json.loads(next(root.glob("mirax_smoke_*/summary.json"))
                                .read_text(encoding="utf-8"))
            self.assertEqual(status["status"], "incomplete")
            self.assertEqual(status["errors"],
                             ["Cast guard: Recent workstation input; "
                              "aborting"])
            self.assertFalse(status["observed_picture_activity"])
            self.assertEqual(events, ["UI ended", "collector terminated",
                                      "collector reaped", "reverse removed"])

    @patch.object(smoke, "run")
    def test_default_dry_run_never_calls_device(self, run: object) -> None:
        """Default CLI is entirely offline."""
        self.assertEqual(smoke.main([]), 0)
        run.assert_not_called()


class PassiveTests(unittest.TestCase):
    """Exercise the real CLI with an isolated fake receiver and child."""

    SERIAL: Final[str] = "private-mock-serial"
    FIXED: Final[str] = "23"
    REPLACEMENT: Final[str] = "29"
    APK: Final[str] = "ad" * 32
    TOKEN: Final[str] = "ae" * 16
    BASE: Final[str] = f"/data/app/~~abc==/{smoke.PACKAGE}-def==/base.apk"
    PORT: Final[str] = f"tcp:{smoke.PORT}"
    PAIR: Final[str] = f"UsbFfs {PORT} {PORT}\n"
    STAGING: Final[re.Pattern[str]] = re.compile(
        r"files/\.trace_arm_[0-9a-f]{32}")

    def setUp(self) -> None:
        """Mock subprocesses and elapsed time, not the capture entry point."""
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (root / "mirax").mkdir()
        self.run_dir = root / "mirax" / "mirax_smoke_test"
        self.ready = self.run_dir / "capture-ready.json"
        self.token_file = self.run_dir / ("trace_" + "0" * 32 + ".token")
        self.argv = ["--run", "--passive", "--serial", self.SERIAL,
                     "--expected-apk-sha256", self.APK,
                     "--run-dir", str(self.run_dir)]
        self.clock = 100.0
        self.path = f"package:{self.BASE}\n"
        self.digest = self.APK
        self.package = (f"Packages:\n  Package [{smoke.PACKAGE}] (abc):\n"
                        "    appId=10246\n    versionName=0.0.6-diag\n"
                        "    User 0: ceDataInode=7 installed=true\n")
        self.run_as = "10246\n"
        self.active = "MainActivity"
        self.advertising = False
        self.services_dump: str | None = None
        self.reverse = ""
        self.current_id = self.FIXED
        self.replace_on_launch = False
        self.replace_after: str | None = None
        self.recover_after_listing = False
        self.listing: str | None = None
        self.serial_reply: str | None = None
        self.revoke_on_probe: tuple[smoke.TransportLease, str] | None = None
        self.observation_peer: smoke.TransportLease | None = None
        self.ready_at_fault: bytes | None = None
        self.expire_cleanup = False
        self.disarmed_at_cleanup = False
        self.live_at_cleanup = False
        self.addressed: list[str] = []
        self.sent: list[tuple[str, ...]] = []
        self.sentinel: str | None = None
        self.sentinel_linked = False
        self.reservation_case: str | None = None
        self.reservation_root: str | None = None
        self.reservation_body: bytes | None = None
        self.reservation_marker = False
        self.exit_code: int | None = None
        self.artifact = "complete"
        self.picture = True
        self.observed = False
        self.conflict_on_create = False
        self.lost_reverse_ack = False
        self.reverse_remove_stuck = False
        self.reverse_lists_after_create = 0
        self.stage_dir: str | None = None
        self.stage_body: str | None = None
        self.interrupt_stage_write = False
        self.foreign_sentinel_on_publish: str | None = None
        self.withhold_ready = False
        self.extra_token = False
        self.changed_after_ready = False
        self.stall = False
        self.events: list[str] = []
        self.timeouts: list[tuple[float, float]] = []
        self.child = MagicMock(spec=subprocess.Popen)
        self.child.pid = 12345
        self.child.poll.side_effect = self.poll
        self.child.wait.side_effect = self.wait
        self.child.kill.side_effect = self.kill
        self.enterContext(patch.object(smoke, "TEMP_ROOT", root))
        self.enterContext(patch.object(smoke.time, "monotonic",
                                       side_effect=self.monotonic))
        self.enterContext(patch.object(smoke.time, "sleep",
                                       side_effect=self.sleep))
        self.command = self.enterContext(patch.object(
            smoke.subprocess, "run", side_effect=self.adb))
        self.collector = self.enterContext(patch.object(
            smoke.subprocess, "Popen", side_effect=self.launch))
        self.legacy = self.enterContext(patch.object(smoke, "run"))
        self.control = self.enterContext(patch.object(smoke.Device, "control"))
        self.cleanup = self.enterContext(patch.object(smoke, "cleanup_ui"))
        self.stderr = self.enterContext(patch.object(
            smoke.sys, "stderr", new_callable=StringIO))
        self.stdout = self.enterContext(patch.object(
            smoke.sys, "stdout", new_callable=StringIO))

    def monotonic(self) -> float:
        """Model a lost cleanup window after the injected probe failure."""
        now = self.clock
        if self.expire_cleanup and self.ready_at_fault is not None:
            self.clock += smoke.PASSIVE_CLEANUP_SECONDS + 1
            self.expire_cleanup = False
        return now

    def sleep(self, duration: float) -> None:
        """Advance the fake monotonic clock only."""
        self.clock += duration

    def revoke_at(self, probe: str) -> None:
        """Simulate the other actor revoking during a blocking probe."""
        if self.revoke_on_probe is not None:
            lease, expected_probe = self.revoke_on_probe
            if probe == expected_probe:
                lease.revoke()

    def replace_at(self, phase: str) -> None:
        """Expose one observation of a same-serial replacement."""
        if self.replace_after == phase:
            self.current_id = self.REPLACEMENT

    def adb(self, args: list[str], *, timeout: float, input: bytes | None,
            **kwargs: object) -> subprocess.CompletedProcess[bytes]:
        """Allowlist simulated transport queries and capture operations."""
        self.timeouts.append((self.clock, timeout))
        if args == ["adb", "devices", "-l"]:
            self.clock += min(timeout, 0.1)
            listing = self.listing if self.listing is not None else (
                f"List of devices attached\n{self.SERIAL} device "
                f"transport_id:{self.current_id}\n"
                "foreign-mock-serial device transport_id:99\n")
            if self.recover_after_listing:
                self.current_id = self.FIXED
            self.revoke_at("devices")
            return subprocess.CompletedProcess(args, 0, listing.encode(), b"")
        self.assertEqual(args[:2], ["adb", "-t"])
        self.addressed.append(args[2])
        request = tuple(args[3:])
        self.sent.append(request)
        if request == ("get-serialno",):
            self.clock += min(timeout, 0.1)
            code = int(args[2] != self.current_id)
            serial = (self.SERIAL + "\n" if self.serial_reply is None
                      else self.serial_reply)
            self.revoke_at("get-serialno")
            return subprocess.CompletedProcess(args, code,
                                               serial.encode(), b"")
        self.assertEqual(args[2], self.current_id)
        self.clock += min(timeout, 1)
        code = 0
        result = ""
        if request == ("shell", "pm", "path", "--user", "0", smoke.PACKAGE):
            result = self.path
        elif request == ("shell", "sha256sum", self.BASE):
            result = f"{self.digest}  {self.BASE}\n"
        elif request == ("shell", "dumpsys", "package", smoke.PACKAGE):
            result = self.package
        elif request == ("shell", "run-as", smoke.PACKAGE, "id", "-u"):
            result = self.run_as
        elif request == ("shell", "dumpsys", "activity", "services",
                         f"{smoke.PACKAGE}/.AdvertisingKeepAliveService"):
            result = "ACTIVITY MANAGER SERVICES (dumpsys activity services)\n"
            result += (f"* ServiceRecord{{01 u0 {smoke.PACKAGE}/"
                       ".AdvertisingKeepAliveService}\n" if self.advertising
                       else "  (nothing)\n")
            if self.services_dump is not None:
                result = self.services_dump
        elif request == ("shell", "dumpsys", "window"):
            activity = self.active
            if self.ready.is_file() and self.reservation_case is not None:
                self.assertEqual(self.reverse, self.PAIR)
                self.assertTrue(self.reservation_marker)
                self.assertEqual(self.reservation_body, self.TOKEN.encode())
                if self.reservation_case == "abort":
                    return subprocess.CompletedProcess(args, 0, b"", b"")
                self.observed = True
                activity = "PictureActivity"
                self.reservation_root = self.reservation_body = None
                self.reservation_marker = False
            elif self.ready.is_file():
                self.assertEqual(self.reverse, self.PAIR)
                self.assertEqual(self.sentinel, self.TOKEN)
                if self.observation_peer is not None:
                    peer = self.observation_peer
                    if hasattr(peer, "require_capture_ready"):
                        with peer.admission(self.clock + 15):
                            peer.require_capture_ready()
                    self.ready_at_fault = self.ready.read_bytes()
                    return subprocess.CompletedProcess(args, 0, b"", b"")
                self.observed = True
                self.events.append("observed")
                activity = "PictureActivity" if self.picture else activity
                if not self.stall:
                    # Only the fake app consumes it.
                    self.sentinel, self.sentinel_linked = None, False
            result = (f"  mCurrentFocus=Window{{1 u0 "
                      f"{smoke.PACKAGE}/.{activity}}}")
        elif request == ("reverse", "--list"):
            if "reverse create" in self.events:
                self.reverse_lists_after_create += 1
            elif "collector launched" not in self.events:
                self.replace_at("before collector")
            result = self.reverse
        elif request == ("reverse", "--no-rebind", self.PORT, self.PORT):
            self.assertFalse(self.ready.exists())
            self.events.append("reverse create")
            self.reverse = self.PAIR
            if self.reservation_case == "late sentinel":
                self.sentinel = "foreign"
            self.replace_at("after reverse")
            if self.lost_reverse_ack:
                raise subprocess.TimeoutExpired(args, timeout)
            code = int(self.conflict_on_create)
        elif request == ("reverse", "--remove", self.PORT):
            self.assertEqual(self.reverse, self.PAIR)
            self.events.append("reverse remove")
            if not self.reverse_remove_stuck:
                self.reverse = ""
        elif request[:2] == ("shell", "-T") and len(request) == 3:
            script = request[2]
            sentinel = smoke.SENTINEL
            self.assertIn(f"run-as {smoke.PACKAGE} sh -c ", script)
            self.assertNotIn(f"> {sentinel}", script)
            if self.reservation_case is not None:
                return self.reservation_shell(args, script, input, timeout)
            stage = self.STAGING.search(script)
            if stage and "mkdir --" in script:
                self.assertIsNone(self.stage_dir)
                self.stage_dir = stage[0]
                self.replace_at("after staging mkdir")
            elif stage and "rmdir --" in script:
                self.assertEqual(self.stage_dir, stage[0])
                self.stage_dir = self.stage_body = None
            elif stage and "ln -T --" in script:
                staged = f"{stage[0]}/token"
                self.assertTrue(script.endswith(f"ln -T -- {staged} "
                                                f"{sentinel}'"), script)
                self.assertIn(f"test ! -L {staged}; test -f {staged};", script)
                self.assertEqual(self.stage_dir, stage[0])
                self.assertEqual(self.stage_body, self.TOKEN)
                if self.foreign_sentinel_on_publish is not None:
                    self.sentinel = self.foreign_sentinel_on_publish
                    self.sentinel_linked = False
                    code = 1
                else:
                    self.assertIsNone(self.sentinel)
                    self.sentinel, self.sentinel_linked = self.stage_body, True
                    self.events.append("sentinel create")
            elif stage and "set -C" in script:
                self.assertFalse(self.ready.exists())
                self.assertEqual(self.reverse, self.PAIR)
                self.assertIsNone(self.sentinel)
                self.assertEqual(input, self.TOKEN.encode())
                self.assertEqual(self.stage_dir, stage[0])
                self.assertIn(f"cat > {stage[0]}/token", script)
                self.stage_body = result = (self.TOKEN[:5]
                                            if self.interrupt_stage_write
                                            else self.TOKEN)
                if self.interrupt_stage_write:
                    raise subprocess.TimeoutExpired(args, timeout)
            elif stage and f"rm -- {sentinel}" in script:
                self.assertIn(f"test ! -L {sentinel}; test -f {sentinel};",
                              script)
                self.assertIn(f"test {sentinel} -ef {stage[0]}/token;", script)
                self.assertIn(f'test "$(wc -c < {sentinel})" -eq 32;', script)
                self.assertIn(f'test "$(cat {sentinel})" = "$expected"; '
                              f"rm -- {sentinel}", script)
                self.assertEqual(input, self.TOKEN.encode())
                self.events.append("sentinel cleanup check")
                if self.observation_peer is not None:
                    peer = self.observation_peer
                    self.live_at_cleanup = self.child.poll() is None
                    with peer.admission(self.clock + 15):
                        if hasattr(peer, "require_capture_ready"):
                            try:
                                peer.require_capture_ready()
                            except smoke.SmokeError as error:
                                self.disarmed_at_cleanup = (
                                    str(error) == "passive capture not armed")
                if self.sentinel_linked and self.sentinel == self.TOKEN:
                    self.sentinel, self.sentinel_linked = None, False
                else:
                    code = int(self.sentinel is not None)
            elif stage and f"cat {sentinel}" in script:
                self.assertIn(f"test ! -L {sentinel} && test -f {sentinel} && "
                              f"test {sentinel} -ef {stage[0]}/token", script)
                self.assertIn(f'test "$(wc -c < {sentinel})" -eq 32', script)
                self.assertFalse(self.ready.exists())
                self.events.append("sentinel verified")
                self.replace_at("before ready")
                code = int(not self.sentinel_linked)
                result = self.sentinel or ""
            else:
                path = stage[0] if stage else sentinel
                self.assertTrue(script.endswith(f"test ! -e {path} && "
                                                f"test ! -L {path}'"), script)
                code = int((self.stage_dir if stage else self.sentinel)
                           is not None)
        else:
            self.fail(f"Unexpected subprocess command: {request!r}")
        return subprocess.CompletedProcess(args, code, result.encode(),
                                           b"private ADB failure")

    def reservation_shell(self, args: list[str], script: str,
                          data: bytes | None, timeout: float
                          ) -> subprocess.CompletedProcess[bytes]:
        """Model receipts and conflicts at the existing ADB subprocess edge."""
        root, token, marker = (smoke.RESERVATION_DIR, smoke.RESERVATION_TOKEN,
                               smoke.RESERVATION_READY)
        root_stamp, ready_stamp = "7:101:10246:700", "7:103:10246:700"
        case = self.reservation_case
        rc, output = 0, b""
        if f"mkdir -- {marker}" in script:
            self.assertIn(root_stamp, script)
            self.assertIn("7:102:10246:600:1:32", script)
            self.assertIn(f"cmp -s {token} -", script)
            self.assertEqual(data, self.reservation_body)
            self.assertFalse(self.ready.exists())
            self.reservation_marker = True
            self.events.append("reservation publish")
            if case == "lost ready":
                raise subprocess.TimeoutExpired(args, timeout)
            output = (ready_stamp + "\n").encode()
        elif f"mkdir -- {root}" in script:
            self.events.append("reservation mkdir")
            self.assertIn("umask 077", script)
            self.assertIn(f"mkdir -- {root} && test ! -L {root} && "
                          f"test -d {root} && stat -c", script)
            if case is not None and case.startswith("race "):
                self.reservation_root = case
                rc = 1
            else:
                self.reservation_root = root_stamp
                output = (root_stamp + "\n").encode()
        elif f"cat > {token}" in script:
            self.assertIn("set -C", script)
            self.assertIn(root_stamp, script)
            self.assertEqual(data, self.TOKEN.encode())
            self.reservation_body = (self.TOKEN[:5]
                                     if case in ("short", "lost token")
                                     else self.TOKEN).encode()
            if case == "lost token":
                raise subprocess.TimeoutExpired(args, timeout)
            size = len(self.reservation_body)
            newline = "\r\n" if case == "crlf" else "\n"
            output = f"7:102:10246:600:1:{size}{newline}".encode()
            output += self.reservation_body
        elif "for item in" in script:
            self.assertIn(root_stamp, script)
            self.assertIn(ready_stamp, script)
            self.assertIn(f"test ! -L {token}", script)
            self.assertIn("7:102:10246:600:1:32", script)
            self.assertIn(f"cmp -s {token} -", script)
            self.assertTrue(self.reservation_marker)
            self.assertFalse(self.ready.exists())
            if case == "replaced":
                self.reservation_root = "foreign directory"
                rc = 1
            else:
                self.events.append("reservation verified")
        elif f"rmdir -- {root}" in script:
            self.assertIn(root_stamp, script)
            self.assertIn(f"cmp -s {token} -", script)
            self.assertNotIn("rm -rf", script)
            self.events.append("reservation cleanup")
            if (peer := self.observation_peer) is not None:
                self.assertIsNone(self.child.poll())
                with peer.admission(self.clock + 15):
                    with self.assertRaisesRegex(smoke.SmokeError, "not armed"):
                        peer.require_capture_ready()
            if self.reservation_root is not None:
                if self.reservation_root != root_stamp:
                    rc = 1
                else:
                    self.assertEqual(data, self.reservation_body)
                    self.reservation_root = self.reservation_body = None
                    self.reservation_marker = False
        else:
            sentinel = smoke.SENTINEL
            self.assertTrue(script.endswith(
                f"test ! -L files && test ! -e {sentinel} && "
                f"test ! -L {sentinel} && test ! -e {root} && "
                f"test ! -L {root}'"), script)
            rc = int(self.reservation_root is not None or
                     self.sentinel is not None)
        return subprocess.CompletedProcess(args, rc, output, b"")

    def launch(self, args: list[str], *, stdin: int, stdout: BinaryIO,
               stderr: BinaryIO) -> MagicMock:
        """Supply raw child artifacts, not a real listener."""
        self.assertEqual(args[-3:], ["--listen", "--port", str(smoke.PORT)])
        script = args[args.index("-c") + 1]
        self.assertIn("collector.TEMP_ROOT", script)
        self.assertEqual("require_grant=True" in script,
                         self.reservation_case is not None)
        self.assertIn(str(self.run_dir), args)
        self.assertEqual(stdin, subprocess.DEVNULL)
        self.assertFalse(self.ready.exists())
        if self.exit_code is None:
            self.token_file.write_text(self.TOKEN + "\n", encoding="ascii")
            if self.extra_token:
                (self.token_file.parent / ("trace_" + "1" * 32 + ".token")
                 ).write_bytes(b"foreign token")
            if not self.withhold_ready:
                stdout.write(f"token file: {self.token_file}\n"
                             f"adb reverse {self.PORT} {self.PORT}\n".encode())
        stderr.write(b"collector raw diagnostic\xff\n")
        self.events.append("collector launched")
        if self.replace_on_launch:
            self.current_id = self.REPLACEMENT
        return self.child

    def poll(self) -> int | None:
        """Model exit only after observation; CSV is separate evidence."""
        if self.observed and self.exit_code is None and not self.stall:
            self.exit_code = 3 if self.artifact == "nonzero" else 0
            self.events.append("collector exited")
            self.replace_at("before cleanup")
            if self.changed_after_ready:
                self.reverse = f"UsbFfs {self.PORT} tcp:36999\n"
                self.sentinel, self.sentinel_linked = "af" * 16, False
                self.token_file.write_text(self.sentinel, encoding="ascii")
            path = self.token_file.with_suffix(".csv")
            if self.artifact != "missing":
                output = (path.with_suffix(".incomplete.csv")
                          if self.artifact == "incomplete" else path)
                output.write_bytes(b"" if self.artifact == "empty"
                                   else b",".join([b"0"] * 22) + b"\n")
            if self.artifact not in ("no receipt", "nonzero", "incomplete"):
                with (self.run_dir / "collector.stdout.txt").open("ab") as log:
                    log.write(f"complete: {path}\n".encode())
        return self.exit_code

    def wait(self, *, timeout: float) -> int:
        """Keep TERM and KILL waits bounded, without any real waits."""
        self.timeouts.append((self.clock, timeout))
        if self.exit_code is None:
            self.clock += timeout
            raise subprocess.TimeoutExpired("mocked collector", timeout)
        return self.exit_code

    def kill(self) -> None:
        """Model only the owned child's forcible exit."""
        self.exit_code = -9

    def report(self) -> dict[str, object]:
        """Read the sanitized terminal artifact."""
        return json.loads((self.run_dir / "summary.json").read_text(
            encoding="utf-8"))

    def test_passive_cli_arms_before_parent_and_never_runs_controls(
            self) -> None:
        """Require actual CLI routing, ordered readiness and real evidence."""
        self.assertEqual(smoke.main(self.argv), 0)
        ready = json.loads(self.ready.read_text(encoding="utf-8"))
        self.assertEqual((ready["apk_sha256"], ready["uid"],
                          ready["collector_pid"]), (self.APK, 10246, 12345))
        report = self.report()
        self.assertEqual(report["status"], "complete")
        self.assertLess(ready["ready_utc"], ready["deadline_utc"])
        self.assertLessEqual(ready["ready_utc"],
                             report["picture_observed_utc"])
        self.assertLessEqual(report["picture_observed_utc"],
                             report["collector_exit_utc"])
        self.assertLess(self.events.index("sentinel verified"),
                        self.events.index("observed"))
        self.assertLess(self.events.index("collector exited"),
                        self.events.index("reverse remove"))
        self.assertTrue((self.run_dir / "trace.csv").is_file())
        self.assertFalse(self.token_file.exists())
        for content in (str(ready), str(report), self.stdout.getvalue(),
                        self.stderr.getvalue()):
            self.assertNotIn(self.TOKEN, content)
            self.assertNotIn(self.SERIAL, content)
        for forbidden in (self.legacy, self.control, self.cleanup,
                          self.child.terminate, self.child.kill):
            forbidden.assert_not_called()

    def reservation_fixture(
        self, case: str
    ) -> tuple[Callable[[], Path], smoke.TransportLease]:
        """Exercise the directory protocol below the public entry guards."""
        self.reservation_case = case
        parent = self.parent_lease()

        def capture() -> Path:
            """Run the internal seam with an independent child lease."""
            deadline = self.clock + smoke.PASSIVE_SECONDS
            started_utc = datetime.now(UTC)
            with closing(smoke.TransportLease.attach(self.run_dir)) as child:
                fixed = child.verify(self.SERIAL, self.FIXED, deadline)
                device = smoke.PassiveDevice(
                    self.SERIAL, deadline, lease=child, transport_id=fixed)
                return smoke._capture_passive(
                    device, child, fixed, self.APK, self.run_dir, started_utc,
                    reservation=True)

        return capture, parent

    def test_reservation_seam_publishes_only_directory(self) -> None:
        """Exercise directory publication without claiming APK support."""
        capture, parent = self.reservation_fixture("complete")
        self.assertEqual(capture(), self.run_dir / "summary.json")
        self.assertTrue(json.loads(self.ready.read_text())["reservation"])
        scripts = "\n".join(row[-1] for row in self.sent
                            if row[:2] == ("shell", "-T"))
        self.assertIn(f"mkdir -- {smoke.RESERVATION_READY}", scripts)
        self.assertNotIn("ln -T", scripts)
        self.assertIn("reservation verified", self.events)
        self.assertIsNone(self.reservation_root)  # Consumed by the fake app.
        parent.check()
        with self.assertRaisesRegex(smoke.SmokeError, "not armed"):
            parent.require_capture_ready()

    def test_reservation_accepts_crlf_stat_with_exact_token(self) -> None:
        """Parse the metadata separator without normalizing the token."""
        capture, _ = self.reservation_fixture("crlf")
        self.assertEqual(capture(), self.run_dir / "summary.json")
        self.assertTrue(self.ready.is_file())
        self.assertIn("reservation verified", self.events)

    def test_reservation_refuses_short_write_and_cleans_owned_entries(
            self) -> None:
        capture, parent = self.reservation_fixture("short")
        with self.assertRaises(smoke.SmokeError):
            capture()
        self.assertFalse(self.ready.exists())
        self.assertNotIn("reservation publish", self.events)
        self.assertIn("short reservation token write", self.report()["errors"])
        self.assertIsNone(self.reservation_root)
        self.assertIsNone(self.reservation_body)
        with self.assertRaisesRegex(smoke.SmokeError, "not armed"):
            parent.require_capture_ready()

    def test_reservation_preserves_prior_root_entries(self) -> None:
        for kind in ("file", "dir", "link"):
            with self.subTest(kind=kind):
                self.set_next_directory(kind)
                capture, _ = self.reservation_fixture(kind)
                self.reservation_root = kind
                with self.assertRaisesRegex(smoke.SmokeError,
                                            "command failed: adb"):
                    capture()
                self.assertEqual(self.reservation_root, kind)
                self.assertFalse(self.ready.exists())
        self.collector.assert_not_called()
        self.assertFalse(self.events)

    def test_reservation_rechecks_sentinel_before_mkdir(self) -> None:
        """Refuse a sentinel that appeared after the first preflight."""
        capture, parent = self.reservation_fixture("late sentinel")
        with self.assertRaises(smoke.SmokeError):
            capture()
        self.assertEqual(self.sentinel, "foreign")
        self.assertIsNone(self.reservation_root)
        self.assertFalse(self.ready.exists())
        self.assertEqual(self.events, ["collector launched", "reverse create",
                                       "reverse remove"])
        parent.check()
        with self.assertRaisesRegex(smoke.SmokeError, "not armed"):
            parent.require_capture_ready()

    def test_reservation_preserves_conflicts_and_unknowns(self) -> None:
        cases = (("race file", "root creation unacknowledged"),
                 ("race dir", "root creation unacknowledged"),
                 ("race link", "root creation unacknowledged"),
                 ("lost token", "token write unacknowledged"),
                 ("lost ready", "publication unacknowledged"),
                 ("replaced", "cleanup unverified"))
        for case, failure in cases:
            with self.subTest(case=case):
                self.set_next_directory(case.replace(" ", "-"))
                self.events.clear()
                self.reservation_root = self.reservation_body = None
                self.reservation_marker = False
                capture, parent = self.reservation_fixture(case)
                with self.assertRaises(smoke.SmokeError):
                    capture()
                self.assertFalse(self.ready.exists())
                self.assertIsNotNone(self.reservation_root)
                self.assertIn(failure, str(self.report()["errors"]))
                self.assertEqual(self.events.count("reservation mkdir"), 1)
                if case.startswith("race "):
                    self.assertEqual(self.reservation_root, case)
                    self.assertIsNone(self.reservation_body)
                elif case == "lost token":
                    self.assertEqual(self.reservation_body,
                                     self.TOKEN[:5].encode())
                    self.assertNotIn("reservation publish", self.events)
                else:
                    self.assertEqual(self.reservation_body,
                                     self.TOKEN.encode())
                    self.assertTrue(self.reservation_marker)
                    self.assertEqual(
                        self.events.count("reservation publish"), 1)
                parent.check()
                with self.assertRaisesRegex(smoke.SmokeError, "not armed"):
                    parent.require_capture_ready()

    def test_reservation_abort_releases_owned_root(self) -> None:
        capture, parent = self.reservation_fixture("abort")
        self.observation_peer = parent
        with self.assertRaises(smoke.SmokeError):
            capture()
        self.assertTrue(self.ready.is_file())
        self.assertIsNone(self.reservation_root)
        self.assertIsNone(self.reservation_body)
        self.assertFalse(self.reservation_marker)
        self.assertIn("ambiguous foreground", self.report()["errors"])
        parent.check()
        with self.assertRaisesRegex(smoke.SmokeError, "not armed"):
            parent.require_capture_ready()

    def test_same_serial_replacement_never_receives_passive_commands(
            self) -> None:
        """A replacement at child startup must not inherit this capture."""
        self.replace_on_launch = True
        result = smoke.main(self.argv)
        self.assertTrue(self.addressed)
        self.assertNotIn(self.REPLACEMENT, self.addressed,
                         "serial routing selected a replacement transport")
        self.assertEqual(result, 1)
        self.assertFalse(self.ready.exists())
        self.assertFalse(self.token_file.exists())
        self.assertNotIn("reverse create", self.events)
        self.child.kill.assert_called_once()

    def parent_lease(self) -> smoke.TransportLease:
        """Bind a real host lease through the fake two-row ADB server."""
        lease = smoke.TransportLease.create(self.run_dir)
        self.addCleanup(lease.close)
        self.assertEqual(lease.verify(self.SERIAL, None, self.clock + 60),
                         self.FIXED)
        return lease

    def test_attached_cli_leaves_parent_lease_valid(self) -> None:
        """The child closes its handle, not the owner's postflight lease."""
        parent = self.parent_lease()
        argv = self.argv + ["--transport-id", self.FIXED]
        self.assertEqual(smoke.main(argv), 0)
        self.assertEqual(parent.verify(self.SERIAL, self.FIXED,
                                       self.clock + 60), self.FIXED)
        self.assertEqual(set(self.addressed), {self.FIXED})
        self.assertEqual(self.report()["status"], "complete")

    def test_observation_error_disarms_before_live_collector_cleanup(
            self) -> None:
        """A post-ready probe error disarms, not revokes, before teardown."""
        parent = self.observation_peer = self.parent_lease()
        argv = self.argv + ["--transport-id", self.FIXED]
        self.assertEqual(smoke.main(argv), 1)
        self.assertTrue(self.live_at_cleanup)
        self.assertTrue(self.disarmed_at_cleanup,
                        "capture still dispatchable at sentinel cleanup")
        self.assertEqual(self.report()["errors"][0], "ambiguous foreground")
        self.assertEqual(self.ready.read_bytes(), self.ready_at_fault)
        with parent.admission(self.clock + 15):
            with self.assertRaisesRegex(smoke.SmokeError, "cannot re-arm"):
                parent.arm_capture()
        self.assertEqual(parent.verify(self.SERIAL, self.FIXED,
                                       self.clock + 60), self.FIXED)
        self.assertIsNone(self.sentinel)
        self.assertIsNone(self.stage_dir)
        self.assertEqual(self.reverse, "")
        self.assertFalse(self.token_file.exists())
        self.child.kill.assert_called_once()

    def test_unconfirmed_disarm_keeps_capture_resources(self) -> None:
        """An expired cleanup deadline must not dismantle an armed run."""
        self.observation_peer = self.parent_lease()
        self.expire_cleanup = True
        argv = self.argv + ["--transport-id", self.FIXED]
        self.assertEqual(smoke.main(argv), 1)
        errors = self.report()["errors"]
        self.assertEqual(errors[0], "ambiguous foreground")
        self.assertIn("capture disarm unconfirmed", errors[1])
        self.assertNotIn("sentinel cleanup check", self.events)
        self.assertEqual(self.sentinel, self.TOKEN)
        self.assertIsNotNone(self.stage_dir)
        self.assertEqual(self.reverse, self.PAIR)
        self.assertTrue(self.token_file.is_file())
        self.child.terminate.assert_not_called()

    def test_attach_rejects_missing_wrong_or_revoked_lease(self) -> None:
        """An explicit ID never creates or reselects a transport lease."""
        for condition in ("missing", "wrong", "revoked"):
            with self.subTest(condition=condition):
                self.set_next_directory(condition)
                if condition != "missing":
                    parent = self.parent_lease()
                    if condition == "revoked":
                        parent.revoke()
                    else:
                        # The new transport matches argv, not the parent pin.
                        self.current_id = self.REPLACEMENT
                requested = (self.REPLACEMENT if condition == "wrong"
                             else self.FIXED)
                before = self.command.call_count
                self.assertEqual(smoke.main(self.argv + ["--transport-id",
                                                         requested]), 1)
                self.assertEqual(self.command.call_count, before)
                self.assertFalse(self.run_dir.exists())
                if condition == "wrong":
                    with self.assertRaises(smoke.SmokeError):
                        parent.check()
                self.current_id = self.FIXED
        self.collector.assert_not_called()

    def test_transport_revocation_visible_in_both_directions(self) -> None:
        """Independent real handles share a sticky flag, not process state."""
        for child_revokes in (False, True):
            with self.subTest(child_revokes=child_revokes):
                self.set_next_directory(f"peer_{child_revokes}")
                parent = self.parent_lease()
                peer = smoke.TransportLease.attach(self.run_dir)
                self.addCleanup(peer.close)
                with self.assertRaises(smoke.SmokeError):
                    smoke.TransportLease.create(self.run_dir)
                revoker, other = ((peer, parent) if child_revokes else
                                  (parent, peer))
                revoker.revoke()
                before = self.command.call_count
                for lease in (other, revoker):
                    with self.assertRaisesRegex(smoke.SmokeError,
                                                "lease invalidated"):
                        lease.verify(self.SERIAL, self.FIXED, self.clock + 60)
                self.assertEqual(self.command.call_count, before)
                with self.assertRaises(smoke.SmokeError):
                    smoke.TransportLease.attach(self.run_dir)
                peer.close()
                parent.close()
                with self.assertRaises(smoke.SmokeError):
                    smoke.TransportLease.attach(self.run_dir)

    def test_transport_selector_refuses_ambiguous_or_noncanonical_list(
            self) -> None:
        """Reject invalid binding even with plausible unrelated online rows."""
        row = f"{self.SERIAL} device transport_id:{self.FIXED}\n"
        foreign = "foreign-mock-serial device transport_id:99\n"
        for index, rows in enumerate((
                row + row.replace("device", "offline"),
                row.replace("device", "offline"),
                row.replace(f"transport_id:{self.FIXED}", ""),
                row.replace(self.FIXED, "0"), row.replace(self.FIXED, "023"),
                row.replace(self.FIXED, str(2**64)),
                row.rstrip() + f" transport_id:{self.FIXED}\n",
                row + foreign.replace("99", self.FIXED),
                row + foreign.replace("99", "not-an-id"), row + "bad-row\n")):
            with self.subTest(index=index):
                self.set_next_directory(f"bad_{index}")
                self.listing = "List of devices attached\n" + rows + foreign
                before = len(self.addressed)
                self.assertEqual(smoke.main(self.argv), 1)
                self.assertEqual(len(self.addressed), before)
        self.collector.assert_not_called()

    def test_revocation_during_probes_blocks_next_dispatch(self) -> None:
        """Honor a peer's flag after both kinds of blocking host command."""
        for probe in ("devices", "get-serialno"):
            with self.subTest(probe=probe):
                self.set_next_directory(probe)
                parent = self.parent_lease()
                self.revoke_on_probe = parent, probe
                before = len(self.sent)
                self.assertEqual(smoke.main(self.argv + ["--transport-id",
                                                         self.FIXED]), 1)
                expected = [] if probe == "devices" else [("get-serialno",)]
                self.assertEqual(self.sent[before:], expected)
                self.revoke_on_probe = None
        self.collector.assert_not_called()

    def test_get_serialno_mismatch_revokes_parent_and_child(self) -> None:
        """A valid listing cannot substitute for the addressed identity."""
        parent = self.parent_lease()
        self.serial_reply = self.SERIAL + "\nprivate-other\n"
        before = len(self.sent)
        argv = self.argv + ["--transport-id", self.FIXED]
        self.assertEqual(smoke.main(argv), 1)
        self.assertEqual(self.sent[before:], [("get-serialno",)])
        self.assertNotIn(self.SERIAL, self.stderr.getvalue())
        self.assertNotIn("private-other", self.stderr.getvalue())
        self.serial_reply = None
        with self.assertRaises(smoke.SmokeError):
            parent.verify(self.SERIAL, self.FIXED, self.clock + 60)
        self.collector.assert_not_called()

    def test_identity_loss_stops_remote_cleanup_even_after_recovery(
            self) -> None:
        """No alternative dispatch before launch, during arm, or in finally."""
        for phase in ("before collector", "after reverse",
                      "after staging mkdir", "before ready", "before cleanup"):
            with self.subTest(phase=phase):
                self.set_next_directory(phase.replace(" ", "_"))
                self.events.clear()
                self.reverse = ""
                self.sentinel = self.stage_dir = self.stage_body = None
                self.replace_after = phase
                self.recover_after_listing = True
                parent = self.parent_lease()
                self.assertEqual(smoke.main(self.argv + ["--transport-id",
                                                         self.FIXED]), 1)
                self.assertNotIn("reverse remove", self.events)
                self.assertFalse(self.token_file.exists())
                self.assertEqual(self.current_id, self.FIXED)
                report = self.report()
                self.assertIn("transport", str(report["errors"]))
                self.assertEqual(set(self.addressed), {self.FIXED})
                self.assertIn("incomplete", report["status"])
                if phase == "before collector":
                    self.assertNotIn("collector launched", self.events)
                    self.assertEqual(self.reverse, "")
                else:
                    self.assertEqual(self.reverse, self.PAIR)
                    self.assertIn("absence not verified",
                                  str(report["errors"]))
                    self.assertIsNotNone(report["collector_exit_code"])
                    if phase != "after reverse":
                        self.assertIsNotNone(self.stage_dir)
                    if phase == "before ready":
                        self.assertEqual(self.sentinel, self.TOKEN)
                        self.assertFalse(self.ready.exists())
                before = self.command.call_count
                with self.assertRaises(smoke.SmokeError):
                    parent.verify(self.SERIAL, self.FIXED, self.clock + 60)
                self.assertEqual(self.command.call_count, before)

    def test_passive_opt_in_and_ambiguous_flags(self) -> None:
        """No device or filesystem effects for dry-run or malformed CLI."""
        self.assertEqual(smoke.main([]), 0)
        for argv in (self.argv[1:], self.argv[:2], self.argv[:-2],
                     self.argv[:2] + self.argv[4:],
                     self.argv[:4] + self.argv[-2:],
                     self.argv[:-3] + ["a" * 63, *self.argv[-2:]],
                     self.argv + ["--pattern"],
                     self.argv + ["--expected-name", "wrong"],
                     self.argv + ["--cast-reference", "wrong"],
                     self.argv + ["--transport-id", "023"],
                     ["--transport-id", self.FIXED],
                     ["--run", "--serial", self.SERIAL, "--expected-name", "x",
                      "--cast-reference", "x", "--transport-id", self.FIXED],
                     self.argv[4:]):
            with self.subTest(argv=argv), self.assertRaises(SystemExit) as err:
                smoke.main(argv)
            self.assertEqual(err.exception.code, 2)
        self.command.assert_not_called()
        self.collector.assert_not_called()
        self.legacy.assert_not_called()
        self.assertFalse(self.run_dir.exists())

    def test_reservation_is_unavailable_before_side_effects(self) -> None:
        """Reject CLI and direct requests without falling back to passive."""
        reason = "--reservation unavailable"
        with (patch.object(smoke.TransportLease, "create") as create,
              patch.object(smoke.TransportLease, "attach") as attach):
            with self.assertRaises(SystemExit) as help_exit:
                smoke.main(["--help"])
            self.assertEqual(help_exit.exception.code, 0)
            self.assertIn("(unavailable with the current debug APK)",
                          " ".join(self.stdout.getvalue().split()))
            for transport_id in (None, self.FIXED):
                with self.subTest(transport_id=transport_id):
                    argv = self.argv + ["--reservation"]
                    if transport_id is not None:
                        argv += ["--transport-id", transport_id]
                    before = self.stderr.tell()
                    with self.assertRaises(SystemExit) as error:
                        smoke.main(argv)
                    self.assertEqual(error.exception.code, 2)
                    self.assertIn(reason, self.stderr.getvalue()[before:])
                    with self.assertRaisesRegex(smoke.SmokeError, reason):
                        smoke.run_passive(self.SERIAL, self.APK, self.run_dir,
                                          transport_id, reservation=True)
            create.assert_not_called()
            attach.assert_not_called()
        self.command.assert_not_called()
        self.collector.assert_not_called()
        self.legacy.assert_not_called()
        self.assertFalse(self.run_dir.exists())

    def test_idle_guard_accepts_only_known_empty_service_dumps(self) -> None:
        """Exercise the guard directly with the recorded TCL idle output."""
        empty = ("ACTIVITY MANAGER SERVICES (dumpsys activity services)\n"
                 "  (nothing)\n")
        tcl = "dumpKillWhiteList:\n[com.tencent.qqmusic]\n"
        active = (f"  * ServiceRecord{{01 u0 {smoke.PACKAGE}/"
                  ".AdvertisingKeepAliveService}\n")
        device = smoke.PassiveDevice(self.SERIAL, self.clock + 60,
                                     lease=self.parent_lease(),
                                     transport_id=self.FIXED)
        for name, dump in (("AOSP", empty), ("TCL", tcl + empty),
                           ("TCL CRLF", (tcl + empty).replace("\n", "\r\n"))):
            with self.subTest(name=name):
                self.services_dump = dump
                device.require_idle()
        for name, dump in (
                ("foreign prefix", "unrecognized:\n" + empty),
                ("foreign allowlist", tcl.replace("qqmusic", "other") + empty),
                ("duplicate prefix", tcl + tcl + empty),
                ("duplicate section", tcl + empty + empty),
                ("active plus nothing", tcl + empty + active),
                ("extra tokens", tcl + empty + "unexpected\n"),
                ("malformed lines", " ".join(empty.split()))):
            with self.subTest(name=name):
                self.services_dump = dump
                with self.assertRaisesRegex(smoke.SmokeError,
                                            "advertising or idle state"):
                    device.require_idle()

    def test_identity_idle_and_conflicts_refused_prewrite(self) -> None:
        """Reject split/foreign APKs, unmatched UIDs and pre-owned state."""
        for key, value in (("path", self.path + self.path),
                           ("path", self.path.replace(smoke.PACKAGE, "other")),
                           ("digest", "ff" * 32),
                           ("package", self.package + self.package),
                           ("package", self.package.replace(
                               "User 0", "User 1")),
                           ("package", self.package.replace(
                               "    appId=10246", "      userId=10246")),
                           ("run_as", "110246\n"),
                           ("active", "PictureActivity"),
                           ("advertising", True), ("reverse", self.PAIR),
                           ("sentinel", "foreign")):
            with self.subTest(key=key, value=value), patch.object(self, key,
                                                                  value):
                self.assertEqual(smoke.main(self.argv), 1)
                self.assertFalse(self.run_dir.exists())
                self.assertEqual(getattr(self, key), value)
        self.collector.assert_not_called()
        self.assertEqual(self.events, [])

    def test_passive_run_dir_rejects_reuse_escape_and_reparse(self) -> None:
        """Never write evidence outside the requested exclusive child."""
        self.run_dir.mkdir()
        old = self.run_dir / "summary.json"
        old.write_bytes(b"previous run")
        for directory in (self.run_dir, self.run_dir.parent.parent / "outside",
                          self.run_dir.parent / "wrong_prefix"):
            with self.subTest(directory=directory):
                self.assertEqual(smoke.main(self.argv[:-1] + [str(directory)]),
                                 1)
        with patch.object(Path, "is_junction",
                          lambda path: path == self.run_dir.parent):
            new = self.run_dir.with_name("mirax_smoke_other")
            self.assertEqual(smoke.main(self.argv[:-1] + [str(new)]), 1)
            self.assertFalse(new.exists())
        self.assertEqual(old.read_bytes(), b"previous run")
        self.command.assert_not_called()
        self.collector.assert_not_called()

    def test_collector_bind_failure_does_not_arm(self) -> None:
        """An occupied listener fails without claiming a device resource."""
        self.exit_code = 1
        self.assertEqual(smoke.main(self.argv), 1)
        self.assertFalse(self.ready.exists())
        self.assertEqual(self.report()["collector_exit_code"], 1)
        self.assertIn("exited 1 before readiness", self.report()["errors"][0])
        self.assertEqual(self.events, ["collector launched"])
        self.child.terminate.assert_not_called()

    def test_passive_concurrent_reverse_create_refusal(self) -> None:
        """A racing --no-rebind conflict is never cleanup-owned."""
        self.conflict_on_create = True
        self.assertEqual(smoke.main(self.argv), 1)
        self.assertFalse(self.ready.exists())
        self.assertEqual(self.reverse, self.PAIR)
        self.assertEqual(self.events, ["collector launched", "reverse create"])
        self.child.terminate.assert_called_once()

    def test_lost_reverse_ack_reconciles_without_adopting_row(self) -> None:
        """A remote timeout need not invalidate a corroborated transport."""
        self.lost_reverse_ack = True
        parent = self.parent_lease()
        argv = self.argv + ["--transport-id", self.FIXED]
        self.assertEqual(smoke.main(argv), 1)
        parent.check()
        self.assertFalse(self.ready.exists())
        self.assertEqual(self.reverse, self.PAIR)
        self.assertNotIn("reverse remove", self.events)
        self.assertEqual(self.reverse_lists_after_create, 1)
        self.assertIn("timed out", self.report()["errors"][0])
        self.assertIn("mapping remains", str(self.report()["errors"][1:]))

    def test_reverse_remove_ack_requires_verified_absence(self) -> None:
        """A successful remove return does not prove that the row cleared."""
        self.reverse_remove_stuck = True
        self.assertEqual(smoke.main(self.argv), 1)
        self.assertIn("reverse remove", self.events)
        self.assertEqual(self.reverse_lists_after_create, 4)
        self.assertIn("mapping remains", str(self.report()["errors"]))

    def test_interrupted_sentinel_write_leaves_no_short_sentinel(self) -> None:
        """Partial bytes may reach staging, never the one-shot pathname."""
        self.interrupt_stage_write = True
        self.assertEqual(smoke.main(self.argv), 1)
        self.assertFalse(self.ready.exists())
        self.assertIsNone(self.sentinel)
        self.assertIsNone(self.stage_dir)
        self.assertIsNone(self.stage_body)
        self.assertEqual(self.reverse, "")
        self.assertIn("timed out", self.report()["errors"][0])

    def test_foreign_sentinel_at_publish_is_not_replaced(self) -> None:
        """A foreign entry blocks the atomic link and survives cleanup."""
        for name, body in (("different bytes", "foreign"),
                           ("same bytes", self.TOKEN)):
            with self.subTest(name=name):
                self.set_next_directory(name.replace(" ", "_"))
                self.events.clear()
                self.sentinel = None
                self.foreign_sentinel_on_publish = body
                self.assertEqual(smoke.main(self.argv), 1)
                self.assertFalse(self.ready.exists())
                self.assertEqual(self.sentinel, body)
                self.assertIn("sentinel cleanup check", self.events)
                self.assertIsNone(self.stage_dir)
                self.assertEqual(self.reverse, "")

    def test_reaped_child_token_before_readiness_is_removed(self) -> None:
        """An exclusive child can create its token before the handshake."""
        self.withhold_ready = True
        self.assertEqual(smoke.main(self.argv), 1)
        self.child.kill.assert_called_once()
        self.assertEqual(self.report()["collector_exit_code"], -9)
        self.assertFalse(self.token_file.exists())
        self.assertFalse(self.ready.exists())

    def test_ambiguous_pre_ready_tokens_are_preserved(self) -> None:
        """A namespace with two candidates proves ownership of neither."""
        self.withhold_ready = self.extra_token = True
        self.assertEqual(smoke.main(self.argv), 1)
        self.child.kill.assert_called_once()
        self.assertEqual(len(list(self.run_dir.glob("trace_*.token"))), 2)
        self.assertIn("token ownership", str(self.report()["errors"][1:]))

    def test_checked_fin_cannot_disappear_or_be_replaced(self) -> None:
        """Commit only the same checked data and reject late incompletes."""
        verify = smoke.passive_fin
        for fault in ("lost", "replaced", "incomplete"):
            with self.subTest(fault=fault):
                self.set_next_directory(fault)

                def after_check(stdout: Path, path: Path) -> os.stat_result:
                    """Simulate loss between FIN validation and publication."""
                    checked = verify(stdout, path)
                    if fault == "lost":
                        path.unlink()
                    elif fault == "replaced":
                        other = path.with_suffix(".changed")
                        other.write_bytes(path.read_bytes())
                        os.replace(other, path)
                    else:
                        path.with_suffix(".incomplete.csv").touch()
                    return checked

                with patch.object(smoke, "passive_fin",
                                  side_effect=after_check):
                    self.assertEqual(smoke.main(self.argv), 1)
                self.assertEqual(self.report()["status"], "incomplete")

    def test_no_fallible_staging_unlink_after_receipt_commit(self) -> None:
        """A published ready or summary cannot report staging failure."""
        unlink = Path.unlink

        def unlink_denied(path: Path, *, missing_ok: bool = False) -> None:
            """Only deny cleanup of already-published receipt staging."""
            if (path.name in ("capture-ready.tmp", "summary.tmp")
                    and path.with_suffix(".json").exists()):
                raise PermissionError("staging delete denied")
            unlink(path, missing_ok=missing_ok)

        with patch.object(Path, "unlink", unlink_denied):
            self.assertEqual(smoke.main(self.argv), 0, self.stderr.getvalue())
        self.assertTrue(self.ready.is_file())
        self.assertEqual(self.report()["status"], "complete")

    def test_missing_empty_and_unverified_fin_are_incomplete(self) -> None:
        """Even a clean child exit cannot substitute for a nonempty FIN."""
        for artifact in ("missing", "empty", "no receipt", "incomplete",
                         "no picture"):
            with self.subTest(artifact=artifact):
                self.artifact = artifact
                self.picture = artifact != "no picture"
                self.assertEqual(smoke.main(self.argv), 1)
                self.assertEqual(self.report()["status"], "incomplete")
                if artifact == "incomplete":
                    self.assertTrue((self.run_dir / "trace.incomplete.csv")
                                    .is_file())
                # Keep each fake attempt in a distinct exclusive directory.
                self.set_next_directory(artifact.replace(" ", "_"))

    def set_next_directory(self, suffix: str) -> None:
        """Reset only fake run state for another isolated CLI case."""
        self.run_dir = self.run_dir.parent / ("mirax_smoke_" + suffix)
        self.ready = self.run_dir / self.ready.name
        self.token_file = self.run_dir / self.token_file.name
        self.argv[-1] = str(self.run_dir)
        self.exit_code = None
        self.observed = False

    def test_passive_raw_failure_precedes_changed_owner_cleanup_failures(
            self) -> None:
        """Retain the original child exit and refuse foreign cleanup."""
        self.artifact = "nonzero"
        self.changed_after_ready = True
        self.assertEqual(smoke.main(self.argv), 1)
        report = self.report()
        self.assertEqual(report["status"], "incomplete")
        self.assertEqual(report["collector_exit_code"], 3)
        self.assertIn("exited 3", report["errors"][0])
        self.assertTrue(any("sentinel cleanup" in error
                            for error in report["errors"][1:]))
        self.assertTrue(any("reverse cleanup" in error
                            for error in report["errors"][1:]))
        self.assertNotIn("reverse remove", self.events)
        self.assertEqual(self.sentinel, "af" * 16)
        self.assertEqual(self.token_file.read_text(encoding="ascii"),
                         self.sentinel)
        self.assertEqual((self.run_dir / "collector.stderr.txt").read_bytes(),
                         b"collector raw diagnostic\xff\n")
        self.assertNotIn(self.TOKEN, str(report))
        self.assertNotIn(self.sentinel, str(report))
        self.assertNotIn(self.SERIAL, str(report))

    def test_passive_deadline_caps_wait_and_only_cleans_capture(self) -> None:
        """The 240s budget includes preflight; cleanup gets <=45s more."""
        self.stall = True
        self.assertEqual(smoke.main(self.argv), 1)
        self.assertIn("deadline", self.report()["errors"][0])
        # Five cleanup operations each include two 0.1s identity probes.
        self.assertAlmostEqual(self.clock, 351.0)
        for start, timeout in self.timeouts:
            deadline = 340.0 if start < 340.0 else 385.0
            self.assertGreater(timeout, 0)
            self.assertLessEqual(start + timeout, deadline)
        self.child.terminate.assert_called_once()
        self.child.kill.assert_called_once()
        self.cleanup.assert_not_called()
        self.control.assert_not_called()
        self.assertEqual(self.reverse, "")
        self.assertIsNone(self.sentinel)


if __name__ == "__main__":
    unittest.main()
