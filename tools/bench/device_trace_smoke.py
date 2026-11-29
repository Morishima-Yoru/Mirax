"""Opt-in foreground numeric diagnostic, not a performance benchmark.

Dry-run is the default. Optional controlled host pattern records app-side
submits, not pixels, encoded FPS, or latency. No display mode is changed.
"""

from __future__ import annotations

import argparse
import csv
from collections.abc import Iterator
from contextlib import contextmanager
import ctypes
from ctypes import wintypes
import hashlib
import json
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
import os
import queue
import re
import shlex
import secrets
import stat
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
from multiprocessing.shared_memory import SharedMemory
from pathlib import Path
from typing import Final

from trace_collector import CHALLENGE_GRANT, CHALLENGE_REQUEST, PORT, TEMP_ROOT
from host_pattern import AppFrameEvent, CONTROLLED_FRAMES, workload_gate

if sys.platform == "win32":
    import _winapi


PACKAGE: Final[str] = "me.trinitrix.mirax"
SCRIPT: Final[Path] = Path(__file__).resolve(
).parents[2] / "scripts" / "click-phh-evidence.ps1"
SENTINEL: Final[str] = "files/trace_next_session"
RESERVATION_DIR: Final[str] = "files/.trace_reservation"
BOUNDS: Final[re.Pattern[str]] = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
TOKEN: Final[re.Pattern[str]] = re.compile(r"[0-9a-f]{32}\n?")
CAST_GUARD_REASONS: Final[tuple[str, ...]] = tuple(dict.fromkeys(
    re.findall(r"\bthrow '([^'\r\n]{1,120})'",
               SCRIPT.read_text(encoding="utf-8-sig"))))


class SmokeError(Exception):
    """A guard, device operation, or cleanup failed."""


@dataclass(frozen=True)
class ScreenBounds:
    """Numeric screen bounds without device names or pixels."""

    primary: bool
    x: int
    y: int
    width: int
    height: int


def parse_screens(output: str) -> tuple[ScreenBounds, ScreenBounds]:
    """Reject ambiguous or malformed display topology."""
    try:
        screens = json.loads(output)
        if not isinstance(screens, list):
            raise ValueError("screens must be a list")
        parsed = []
        for screen in screens:
            if not isinstance(screen, dict) or set(screen) != {
                    "primary", "x", "y", "width", "height"}:
                raise ValueError("invalid screen fields")
            if type(screen["primary"]) is not bool or any(
                    type(screen[key]) is not int for key in (
                        "x", "y", "width", "height")):
                raise ValueError("invalid screen types")
            if screen["width"] <= 0 or screen["height"] <= 0:
                raise ValueError("invalid screen size")
            parsed.append(ScreenBounds(**screen))
        if sum(screen.primary for screen in parsed) != 1:
            raise ValueError("expected one primary screen")
        if len(parsed) != 2:
            bounds = tuple((s.primary, s.x, s.y, s.width, s.height)
                           for s in parsed[:3])
            raise SmokeError(f"expected two screens, observed {len(parsed)}; "
                             f"numeric bounds {bounds}")
        return tuple(sorted(parsed, key=lambda screen: not screen.primary))
    except (ValueError, TypeError) as error:
        raise SmokeError("ambiguous or invalid screen topology") from error


def probe_screens() -> tuple[ScreenBounds, ScreenBounds]:
    """Read WinForms bounds only; never request a display mode change."""
    script = (
        "Add-Type -AssemblyName System.Windows.Forms; "
        "$screens = @([System.Windows.Forms.Screen]::AllScreens | "
        "ForEach-Object { @{primary=$_.Primary; x=$_.Bounds.X; "
        "y=$_.Bounds.Y; width=$_.Bounds.Width; "
        "height=$_.Bounds.Height} }); "
        "ConvertTo-Json -InputObject $screens -Compress")
    try:
        result = subprocess.run(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
             script], capture_output=True, timeout=15, check=False)
        if result.returncode:
            raise SmokeError("screen probe failed")
        return parse_screens(result.stdout.decode("utf-8-sig"))
    except (OSError, UnicodeError, subprocess.TimeoutExpired) as error:
        raise SmokeError("screen probe unavailable") from error


def stable_screens() -> tuple[ScreenBounds, ScreenBounds]:
    """Wait briefly for a newly connected, stable Cast secondary display."""
    last_problem = "bounds changed between probes"
    for _ in range(10):
        try:
            first = probe_screens()
            time.sleep(0.4)
            if first == probe_screens():
                return first
        except SmokeError as error:
            last_problem = str(error)
        time.sleep(0.4)
    raise SmokeError(f"screen topology not stable: {last_problem}")


def observe_failed_topology(run_dir: Path) -> None:
    """Record one bounded read-only diagnostic after the first guard fails."""
    output = b""
    diagnostic = b""
    try:
        result = subprocess.run(
            ["powershell.exe", "-NoProfile", "-NonInteractive",
             "-ExecutionPolicy", "Bypass", "-File",
             str(Path(__file__).resolve().with_name("windows_topology.ps1")),
             "-Samples", "3", "-IntervalMilliseconds", "1000"],
            capture_output=True, timeout=12, check=False)
        output = result.stdout
        diagnostic = result.stderr
        if result.returncode:
            diagnostic += (
                f"\ntopology probe exit {result.returncode}\n".encode())
    except Exception as error:
        detail = ("timed out" if isinstance(error, subprocess.TimeoutExpired)
                  else f"failed: {type(error).__name__}")
        diagnostic = f"topology probe {detail}\n".encode()
    try:
        (run_dir / "topology.jsonl").write_bytes(output)
        (run_dir / "topology.stderr.txt").write_bytes(diagnostic)
    except Exception as error:
        print(f"topology diagnostic failed: {type(error).__name__}",
              file=sys.stderr)


def pattern_origin(screen: ScreenBounds) -> tuple[int, int]:
    """Choose a supported, centered 480x270 window on secondary."""
    if screen.primary or screen.width < 480 or screen.height < 270:
        raise SmokeError("secondary too small for preview")
    x = screen.x + (screen.width - 480) // 2
    y = screen.y + (screen.height - 270) // 2
    return x, y


def validate_workload(run_dir: Path) -> dict[str, object]:
    """Recheck numeric gate and fixed source metadata, never trust a flag."""
    path = run_dir / "workload.json"
    csv_path = run_dir / "pattern.csv"
    try:
        if path.is_symlink() or csv_path.is_symlink():
            raise ValueError("symlink")
        metadata = json.loads(path.read_text(encoding="utf-8"))
        with csv_path.open(newline="", encoding="utf-8") as handle:
            if not handle.readline().startswith("# APP_SIDE_ONLY"):
                raise ValueError("CSV header")
            reader = csv.DictReader(handle)
            fields = list(AppFrameEvent.__dataclass_fields__)
            if reader.fieldnames != fields:
                raise ValueError("CSV columns")
            rows = []
            for row in reader:
                if len(rows) >= CONTROLLED_FRAMES:
                    raise ValueError("CSV row count")
                if set(row) != set(fields) or any(
                        row[field] is None for field in fields):
                    raise ValueError("CSV row shape")
                rows.append(AppFrameEvent(*(
                    int(row[field]) for field in fields)))
        expected = {"width": 480, "height": 270, "step": 2,
                    "cell": 12, "mode": "mixed", "seed": 1, "run": 1,
                    "frames": CONTROLLED_FRAMES, "pace_ns": 200_000_000}
        digest = metadata["content_sha256"]
        source = hashlib.sha256(Path(__file__).with_name(
            "host_pattern.py").read_bytes()).hexdigest()
        gate = workload_gate(rows)
        actual_gate = metadata["gate"]
        if (type(metadata["schema"]) is not int or metadata["schema"] != 1
                or metadata["config"] != expected
                or any(type(metadata["config"][key]) is not type(value)
                       for key, value in expected.items())
                or metadata["source_sha256"] != source
                or not isinstance(digest, str) or len(digest) != 64
                or any(char not in "0123456789abcdef" for char in digest)
                or type(metadata["preparation_ns"]) is not int
                or metadata["preparation_ns"] <= 0
                or not isinstance(actual_gate, dict)
                or actual_gate.keys() != gate.keys()
                or any(type(actual_gate[key]) is not type(value)
                       or actual_gate[key] != value
                       for key, value in gate.items())
                or gate["accepted"] is not True
                or "missed_deadline_ns" in metadata
                or any(row.mode_id != 0 or row.session_id != 1000004
                       for row in rows)):
            raise ValueError("workload mismatch")
        return metadata
    except (OSError, ValueError, TypeError, KeyError, AttributeError) as error:
        raise SmokeError(
            "controlled workload metadata or cadence invalid") from error


def same_workload(first: dict[str, object], second: dict[str, object]) -> bool:
    """Require paired run source and content identity, not just cadence."""
    fields = ("schema", "config", "source_sha256", "content_sha256")
    return all(field in first and field in second and
               first[field] == second[field] for field in fields)


def run_pattern(screen: ScreenBounds, run_dir: Path) -> None:
    """Launch, validate, and reap only our bounded preview process."""
    x, y = pattern_origin(screen)
    source = (run_dir / f"pattern_{secrets.token_hex(16)}.csv").resolve()
    sidecar = source.with_name(source.stem + ".workload.json")
    args = [sys.executable, str(Path(__file__).with_name("host_pattern.py")),
            "--preview", "--mode", "mixed", "--seed", "1", "--run",
            "1", "--frames", "150", "--controlled", "--origin-x", str(x),
            "--origin-y", str(y), "--export", str(source)]
    process: subprocess.Popen[str] | None = None
    try:
        process = subprocess.Popen(
            args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            text=True, encoding="utf-8")
        try:
            output, _ = process.communicate(timeout=120)
        except subprocess.TimeoutExpired as error:
            raise SmokeError("pattern process timed out") from error
        placed = f"PLACED {x} {y} 480 270"
        expected = [placed, f"wrote 150 numeric rows to {source}"]
        if ((run_dir / "pattern.csv").exists() or
                (run_dir / "workload.json").exists()):
            raise SmokeError("pattern artifact already exists")
        if source.is_file() and not source.is_symlink():
            source.replace(run_dir / "pattern.csv")
        if sidecar.is_file() and not sidecar.is_symlink():
            sidecar.replace(run_dir / "workload.json")
        if process.returncode != 0 or output.splitlines() != expected:
            raise SmokeError("pattern placement or run failed")
        validate_workload(run_dir)
    except OSError as error:
        raise SmokeError("pattern process or numeric move failed") from error
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        source.unlink(missing_ok=True)
        sidecar.unlink(missing_ok=True)


def command(args: list[str], *, timeout: float = 15,
            input_text: str | None = None) -> str:
    """Run bounded subprocesses without shell expansion or raw logs."""
    try:
        result = subprocess.run(
            args, input=input_text.encode("utf-8") if input_text is not None
            else None, capture_output=True, timeout=timeout, check=False)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise SmokeError(
            f"command unavailable or timed out: {args[0]}") from error
    if result.returncode:
        if args[0] == "powershell.exe":
            lines = {line.strip() for line in result.stderr.decode(
                "utf-8", errors="replace").splitlines()}
            for reason in CAST_GUARD_REASONS:
                if reason in lines:
                    raise SmokeError(f"Cast guard: {reason}")
        raise SmokeError(
            f"command failed: {args[0]} (exit {result.returncode})")
    if args[0] == "powershell.exe":
        return ""
    try:
        return result.stdout.decode("utf-8")
    except UnicodeError as error:
        raise SmokeError(f"invalid UTF-8 command output: {args[0]}") from error


class Device:
    """All ADB operations target the one explicitly selected serial."""

    def __init__(self, serial: str) -> None:
        self.serial = serial

    def adb(self, *args: str, timeout: float = 15,
            input_text: str | None = None) -> str:
        """Run a bounded, serial-scoped ADB operation."""
        return command(["adb", "-s", self.serial, *args], timeout=timeout,
                       input_text=input_text)

    def foreground(self) -> str:
        """Require exactly one focused app activity."""
        output = self.adb("shell", "dumpsys", "window")
        matches = re.findall(r"^\s*mCurrentFocus=([^\r\n]+)", output, re.M)
        if len(matches) != 1:
            raise SmokeError("ambiguous foreground")
        match = re.search(r"\b" + re.escape(PACKAGE) + r"/(?:"
                          + re.escape(PACKAGE) + r"\.|\.?)(\w+Activity)\b",
                          matches[0])
        if match is None:
            raise SmokeError("other app foreground")
        return match.group(1)

    def private_shell(self, script: str, *,
                      input_text: str | None = None) -> str:
        """Send one quoted run-as command without an ADB shell PTY."""
        remote = f"run-as {PACKAGE} sh -c {shlex.quote(script)}"
        return self.adb("shell", "-T", remote, input_text=input_text)

    def control(self, label: str, activities: tuple[str, ...],
                *, tap: bool = True) -> None:
        """Find a fresh unique app control; optionally tap its bounds."""
        if self.foreground() not in activities:
            raise SmokeError("unexpected foreground before control")
        remote = f"/data/local/tmp/mirax_{secrets.token_hex(12)}.xml"
        try:
            self.adb("shell", "uiautomator", "dump", remote, timeout=20)
            xml = self.adb("exec-out", "cat", remote)
            x, y = select_control(xml, label)
            if self.foreground() not in activities:
                raise SmokeError("foreground changed before tap")
            if tap:
                self.adb("shell", "input", "tap", str(x), str(y))
        finally:
            self.adb("shell", "rm", "-f", remote)


def select_control(xml: str, label: str) -> tuple[int, int]:
    """Reject missing, duplicate, disabled, or malformed fresh controls."""
    try:
        root = ET.fromstring(xml)
    except ET.ParseError as error:
        raise SmokeError("invalid UI hierarchy") from error
    parents = {child: parent for parent in root.iter() for child in parent}
    matches = [node for node in root.iter() if node.get("text") == label]
    if len(matches) != 1:
        raise SmokeError("control text missing or duplicated")
    node = matches[0]
    if node.get("enabled") != "true" or node.get("package") != PACKAGE:
        raise SmokeError("control outside enabled app")
    ancestors = [node]
    while ancestors[-1] in parents:
        ancestors.append(parents[ancestors[-1]])
    if any(item.get("package") != PACKAGE for item in ancestors[:-1]):
        raise SmokeError("cross-package control ancestor")
    app_root = ancestors[-2] if len(ancestors) >= 2 else None
    if app_root is None or app_root.get("package") != PACKAGE:
        raise SmokeError("app screen root missing")
    while node.get("clickable") != "true":
        node = parents.get(node)
        if node is None or node.get("enabled") != "true":
            raise SmokeError("control not clickable")
        if node.get("package") != PACKAGE:
            raise SmokeError("cross-package clickable ancestor")
    root_bounds = parse_bounds(app_root.get("bounds", ""))
    left, top, right, bottom = parse_bounds(node.get("bounds", ""))
    root_left, root_top, root_right, root_bottom = root_bounds
    if not (root_left <= left < right <= root_right
            and root_top <= top < bottom <= root_bottom):
        raise SmokeError("control outside app screen bounds")
    return (left + right) // 2, (top + bottom) // 2


def parse_bounds(value: str) -> tuple[int, int, int, int]:
    """Reject missing, negative, or empty UiAutomator screen rectangles."""
    match = BOUNDS.fullmatch(value)
    if match is None:
        raise SmokeError("invalid bounds")
    left, top, right, bottom = map(int, match.groups())
    if not (0 <= left < right and 0 <= top < bottom):
        raise SmokeError("invalid bounds")
    return left, top, right, bottom


def validate_token(value: str) -> str:
    """Require exactly the collector's private 128-bit lowercase token."""
    if TOKEN.fullmatch(value) is None:
        raise SmokeError("invalid collector token")
    return value.strip()


def ensure_device(device: Device) -> None:
    """Check explicit device authorization, installed build, debug access."""
    lines = command(["adb", "devices"]).splitlines()[1:]
    authorized = [line.split() for line in lines if len(line.split()) >= 2
                  and line.split()[1] == "device"]
    if len(authorized) != 1 or authorized[0][0] != device.serial:
        raise SmokeError("exactly the requested authorized device is required")
    package = device.adb("shell", "dumpsys", "package", PACKAGE)
    versions = set(re.findall(r"\bversionName=([^\s]+)", package))
    if versions != {"0.0.5"}:
        raise SmokeError("installed app is not exactly 0.0.5")
    device.adb("shell", "run-as", PACKAGE, "id")
    if device.foreground() != "MainActivity":
        raise SmokeError("app home must be foreground")


def ensure_expected_name(device: Device, expected: str) -> None:
    """Require the target to equal the phone's current Settings device name."""
    actual = device.adb("shell", "settings", "get", "global",
                        "device_name").strip()
    if not actual or actual == "null" or actual != expected:
        raise SmokeError("Cast target differs from device settings name")


def ensure_reverse_free(device: Device) -> None:
    """Never overwrite another owner's adb reverse mapping."""
    lines = device.adb("reverse", "--list").splitlines()
    if any(re.search(rf"\btcp:{PORT}\b", line) for line in lines):
        raise SmokeError("trace reverse port already owned")


def collector_ready(process: subprocess.Popen[str],
                    run_root: Path) -> Path:
    """Read only bounded readiness lines; never print the collector token."""
    lines: queue.Queue[str] = queue.Queue(maxsize=4)

    def reader() -> None:
        """Drain the collector's short status stream."""
        if process.stdout is not None:
            for line in process.stdout:
                try:
                    lines.put_nowait(line.strip())
                except queue.Full:
                    return

    threading.Thread(target=reader, daemon=True).start()
    try:
        first = lines.get(timeout=10)
        second = lines.get(timeout=10)
    except queue.Empty as error:
        raise SmokeError("collector readiness timeout") from error
    prefix = "token file: "
    expected = f"adb reverse tcp:{PORT} tcp:{PORT}"
    if not first.startswith(prefix) or second != expected:
        raise SmokeError("unexpected collector readiness")
    token_file = Path(first[len(prefix):])
    if (token_file.parent.resolve() != run_root.resolve()
            or token_file.is_symlink()):
        raise SmokeError("collector token outside approved temp root")
    return token_file


def stop_collector(process: subprocess.Popen[str]) -> None:
    """Reap only the owned collector; never race its stdout reader."""
    if process.poll() is None:
        process.terminate()
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)
    if process.stdout is not None:
        process.stdout.close()
    if process.stderr is not None:
        process.stderr.close()


def observed_app_activity(device: Device) -> str | None:
    """Ignore transient foreign focus for observation, never for a tap."""
    try:
        return device.foreground()
    except SmokeError as error:
        if str(error) != "other app foreground":
            raise
        return None


def wait_for_picture(device: Device, seconds: float = 90) -> bool:
    """Bound observation without treating a transient overlay as failure."""
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if observed_app_activity(device) == "PictureActivity":
            return True
        time.sleep(2)
    return False


def cleanup_ui(device: Device, started: bool) -> None:
    """Close playback via app controls, then stop broadcast on home."""
    if not started:
        return
    deadline = time.monotonic() + 15
    activity = observed_app_activity(device)
    while activity is None and time.monotonic() < deadline:
        time.sleep(1)
        activity = observed_app_activity(device)
    if activity == "PictureActivity":
        device.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        device.control("End connection", ("PictureActivity",))
        device.control("End connection", ("PictureActivity",))
    elif activity != "MainActivity":
        raise SmokeError("cannot safely reach app controls for cleanup")
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        current = observed_app_activity(device)
        if current == "MainActivity":
            break
        if current not in ("PictureActivity", None):
            raise SmokeError("another app became foreground during cleanup")
        time.sleep(1)
    if device.foreground() != "MainActivity":
        raise SmokeError("cannot safely reach app home for Stop broadcast")
    device.control("Stop broadcast", ("MainActivity",))
    device.control("Start broadcast", ("MainActivity",), tap=False)


def isolated_collector_args(run_dir: Path, *,
                            require_grant: bool = False) -> list[str]:
    """Use the unchanged collector CLI with a private output root."""
    # shortcut: collector lacks an output-dir CLI; upgrade when added.
    isolated = (
        "import sys; from pathlib import Path; "
        "sys.path.insert(0, sys.argv[1]); "
        "import trace_collector as collector; "
        "collector.TEMP_ROOT = Path(sys.argv[2]); "
        "raise SystemExit(collector.main(sys.argv[3:]"
        + (", require_grant=True" if require_grant else "") + "))")
    return [sys.executable, "-c", isolated,
            str(Path(__file__).resolve().parent), str(run_dir),
            "--listen", "--port", str(PORT)]


def run(serial: str, expected_name: str, cast_reference: Path,
        pattern: bool = False) -> Path:
    """Run one guarded numeric trace and return its sanitized summary."""
    device = Device(serial)
    ensure_device(device)
    if not expected_name.strip() or not cast_reference.is_file():
        raise SmokeError("explicit name and Cast OFF reference file required")
    ensure_expected_name(device, expected_name)
    ensure_reverse_free(device)
    TEMP_ROOT.mkdir(parents=True, exist_ok=True)
    run_root = TEMP_ROOT
    if pattern:
        run_root = TEMP_ROOT / "mirax"
        run_root.mkdir(mode=0o700, exist_ok=True)
        if (run_root.is_symlink() or run_root.is_junction()
                or run_root.resolve() != TEMP_ROOT.resolve() / "mirax"):
            raise SmokeError("controlled run root is not approved")
    run_dir = run_root / f"mirax_smoke_{secrets.token_hex(16)}"
    run_dir.mkdir(mode=0o700)
    summary = run_dir / "summary.json"
    process: subprocess.Popen[str] | None = None
    token_file: Path | None = None
    reverse_owned = False
    sentinel_owned = False
    started = False
    state = "incomplete"
    observed_picture_activity = False
    cast_failed = False
    screen_before: tuple[ScreenBounds, ScreenBounds] | None = None
    screen_after: tuple[ScreenBounds, ScreenBounds] | None = None
    failures: list[str] = []
    try:
        collector_args = [sys.executable,
                          str(Path(__file__).with_name("trace_collector.py")),
                          "--listen", "--port", str(PORT)]
        if pattern:
            collector_args = isolated_collector_args(run_dir)
        process = subprocess.Popen(
            collector_args, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True, encoding="utf-8")
        collector_root = run_dir if pattern else TEMP_ROOT
        token_file = collector_ready(process, collector_root)
        with token_file.open("r", encoding="ascii") as secret:
            token = validate_token(secret.read(34))
        ensure_reverse_free(device)
        device.adb("reverse", f"tcp:{PORT}", f"tcp:{PORT}")
        reverse_owned = True
        sentinel_owned = True
        script = (f"set -e; umask 077; mkdir -p files; set -C; "
                  f"cat > {SENTINEL}; "
                  f"test $(wc -c < {SENTINEL}) -eq 32")
        device.private_shell(script, input_text=token)
        if device.private_shell(f"cat {SENTINEL}") != token:
            raise SmokeError("sentinel verification failed")
        device.control("Start broadcast", ("MainActivity",), tap=False)
        started = True
        device.control("Start broadcast", ("MainActivity",))
        try:
            command(["powershell.exe", "-NoProfile", "-ExecutionPolicy",
                     "Bypass", "-File", str(SCRIPT),
                     "-Connect", "-ExpectedName", expected_name,
                     "-CastReference", str(cast_reference)], timeout=120)
        except SmokeError:
            cast_failed = True
            raise
        observed_picture_activity = wait_for_picture(device)
        if not observed_picture_activity:
            raise SmokeError("PictureActivity not observed within 90s")
        if pattern:
            try:
                screen_before = stable_screens()
            except SmokeError:
                try:
                    observe_failed_topology(run_dir)
                except Exception as error:
                    try:
                        print("topology diagnostic failed: "
                              f"{type(error).__name__}", file=sys.stderr)
                    except Exception:
                        pass  # The original guard must survive broken stderr.
                raise
            pattern_origin(screen_before[1])
            run_pattern(screen_before[1], run_dir)
        else:
            time.sleep(30)
    except Exception as error:
        failures.append(str(error) if isinstance(error, SmokeError)
                        else f"unexpected {type(error).__name__}")
    finally:
        if screen_before is not None:
            try:
                screen_after = stable_screens()
                if screen_before != screen_after:
                    failures.append("screen topology changed during pattern")
            except SmokeError as error:
                failures.append(str(error))
        try:
            cleanup_ui(device, started)
        except Exception as error:
            detail = str(error) if isinstance(error, SmokeError) else (
                type(error).__name__)
            failures.append(f"UI cleanup failed: {detail}")
        if sentinel_owned:
            try:
                check = f"if test -f {SENTINEL}; then cat {SENTINEL}; fi"
                remaining = device.private_shell(check)
                if remaining == token:
                    device.private_shell(f"rm -- {SENTINEL}")
                elif remaining:
                    failures.append(
                        "sentinel cleanup refused: ownership changed")
            except Exception as error:
                detail = str(error) if isinstance(error, SmokeError) else (
                    type(error).__name__)
                failures.append(f"sentinel cleanup failed: {detail}")
        collector_finished = False
        if process is not None:
            if started and (observed_picture_activity or not cast_failed):
                try:
                    process.wait(timeout=10)
                    collector_finished = process.returncode == 0
                    if not collector_finished:
                        failures.append(
                            f"collector exited {process.returncode} "
                            "without verified FIN")
                except subprocess.TimeoutExpired:
                    failures.append("collector FIN/complete timeout")
                except Exception as error:
                    failures.append(f"collector FIN failed: "
                                    f"{type(error).__name__}")
            try:
                stop_collector(process)
            except Exception as error:
                failures.append(f"collector cleanup failed: "
                                f"{type(error).__name__}")
        if reverse_owned:
            try:
                device.adb("reverse", "--remove", f"tcp:{PORT}")
            except Exception as error:
                detail = str(error) if isinstance(error, SmokeError) else (
                    type(error).__name__)
                failures.append(f"reverse cleanup failed: {detail}")
        if pattern and token_file is None:
            for orphan in run_dir.glob("trace_*.token"):
                try:
                    orphan.unlink()
                except OSError:
                    failures.append("collector token cleanup failed")
        if token_file is not None:
            for suffix in (".csv", ".incomplete.csv"):
                source = token_file.with_name(token_file.stem + suffix)
                if source.is_file() and not source.is_symlink():
                    try:
                        source.replace(run_dir / ("trace" + suffix))
                    except OSError:
                        failures.append("numeric trace move failed")
            try:
                token_file.unlink(missing_ok=True)
            except OSError:
                failures.append("collector token cleanup failed")
        final_csv = run_dir / "trace.csv"
        incomplete_csv = run_dir / "trace.incomplete.csv"
        leftover_incomplete = (token_file is not None and token_file.with_name(
            token_file.stem + ".incomplete.csv").exists())
        pattern_ready = not pattern or (
            screen_before == screen_after
            and (run_dir / "pattern.csv").is_file()
            and (run_dir / "workload.json").is_file())
        if (collector_finished and observed_picture_activity and not failures
                and final_csv.is_file() and not incomplete_csv.exists()
                and not leftover_incomplete and pattern_ready):
            state = "complete"
        report = {"status": state,
                  "observed_picture_activity": observed_picture_activity,
                  "diagnostic": ("controlled pattern app-side submits and "
                                 "numeric trace only; no pixel, latency or "
                                 "FPS proof"
                                 if pattern else
                                 "uncontrolled-source numeric only"),
                  "errors": failures}
        if pattern:
            report["screens_before"] = (
                [vars(screen) for screen in screen_before]
                if screen_before is not None else None)
            report["screens_after"] = (
                [vars(screen) for screen in screen_after]
                if screen_after is not None else None)
        summary.write_text(json.dumps(report, indent=2), encoding="utf-8")
    if failures or state != "complete":
        raise SmokeError(
            f"incomplete trace or cleanup; sanitized summary: {summary}")
    return summary


PASSIVE_SECONDS: Final[int] = 240
PASSIVE_CLEANUP_SECONDS: Final[int] = 45
APK_SHA256: Final[re.Pattern[str]] = re.compile(r"[0-9a-fA-F]{64}")
TRACE_ENDPOINT: Final[str] = f"tcp:{PORT}"
COLLECTOR_TOKEN_NAME: Final[re.Pattern[str]] = re.compile(
    r"trace_[0-9a-f]{32}\.token")


def time_left(deadline: float, limit: float) -> float:
    """Cap blocking calls at the current phase's monotonic deadline."""
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise SmokeError("passive capture deadline expired")
    return min(remaining, limit)


def canonical_transport_id(value: str) -> bool:
    """Accept only the canonical decimal form of a positive uint64 ID."""
    return (re.fullmatch(r"[1-9][0-9]{0,19}", value) is not None
            and int(value) < 2**64)


class TransportLease:
    """Share one admission state byte and one fixed uint64 transport ID.

    The creator selects once before spawning the child and closes last.
    Both actors must use the same unchanged ADB server throughout the run.
    """

    _SIZE: Final[int] = 9
    _PENDING: Final[int] = 1
    _ARMED: Final[int] = 2
    _DISARMED: Final[int] = 3

    def __init__(self, memory: SharedMemory, mutex: int, owner: bool) -> None:
        self._memory = memory
        self._mutex = mutex
        self._owner = owner

    @staticmethod
    def _open_mutex(name: str, create: bool) -> int:
        """Reserve the named mutex exclusively or open the existing object."""
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        if create:
            api = kernel.CreateMutexW
            api.argtypes = (ctypes.c_void_p, wintypes.BOOL, wintypes.LPCWSTR)
            api.restype = wintypes.HANDLE
            ctypes.set_last_error(0)
            mutex = api(None, False, name)
            if (mutex and ctypes.get_last_error()
                    == _winapi.ERROR_ALREADY_EXISTS):
                _winapi.CloseHandle(mutex)
                raise SmokeError("transport admission already exists")
        else:
            api = kernel.OpenMutexW
            api.argtypes = (wintypes.DWORD, wintypes.BOOL, wintypes.LPCWSTR)
            api.restype = wintypes.HANDLE
            mutex = api(_winapi.SYNCHRONIZE | 0x0001, False, name)
        if not mutex:
            raise SmokeError("transport admission unavailable")
        return mutex

    @classmethod
    def _open(cls, trace_path: Path, *, create: bool) -> TransportLease:
        if sys.platform != "win32":
            raise SmokeError("passive transport admission requires Windows")
        try:
            passive_run_directory(trace_path)
            identity = os.path.normcase(str(trace_path)).encode("utf-8")
            name = "mirax_lease_" + hashlib.sha256(identity).hexdigest()[:32]
            memory = SharedMemory(name=name, create=create,
                                  size=cls._SIZE if create else 0, track=False)
        except (OSError, ValueError) as error:
            raise SmokeError("passive transport lease unavailable") from error
        try:
            mutex = cls._open_mutex(name + "_admission", create)
        except BaseException:
            memory.close()
            raise
        lease = cls(memory, mutex, create)
        if create:
            # Only the exclusive creator enables the lease.
            memory.buf[0] = cls._PENDING
        try:
            lease.check()
        except SmokeError:
            lease.close()
            raise
        return lease

    @classmethod
    def create(cls, trace_path: Path) -> TransportLease:
        """Exclusively create a lease keyed only by an approved fresh path."""
        return cls._open(trace_path, create=True)

    @classmethod
    def attach(cls, trace_path: Path) -> TransportLease:
        """Open an existing lease; never initialize an absent or lost one."""
        return cls._open(trace_path, create=False)

    def check(self) -> None:
        """Fail locally without I/O after revocation or handle closure."""
        if (self._memory.buf is None or self._memory.size < self._SIZE
                or self._memory.buf[0] not in (
                    self._PENDING, self._ARMED, self._DISARMED)):
            raise SmokeError("bound ADB transport lease invalidated")

    def arm_capture(self) -> None:
        """Publish live readiness once, inside the receipt's admission."""
        self.check()
        if self._memory.buf[0] != self._PENDING:
            raise SmokeError("passive capture cannot re-arm")
        self._memory.buf[0] = self._ARMED

    def require_capture_ready(self) -> None:
        """Check live readiness inside Start/Cast dispatch admission."""
        self.check()
        if self._memory.buf[0] != self._ARMED:
            raise SmokeError("passive capture not armed")

    def disarm_capture(self, deadline: float) -> None:
        """Close readiness without revoking the fixed transport."""
        with self._locked(deadline):
            if self._memory.buf[0] != 0:
                self.check()
                self._memory.buf[0] = self._DISARMED

    @contextmanager
    def _locked(self, deadline: float) -> Iterator[None]:
        """Enter one bounded, reentrant Windows admission region."""
        if self._memory.buf is None:
            raise SmokeError("bound ADB transport lease invalidated")
        wait_ms = int(time_left(deadline, 15) * 1000)
        try:
            result = _winapi.WaitForSingleObject(self._mutex, wait_ms)
        except OSError as error:
            raise SmokeError("transport admission wait failed") from error
        if result == _winapi.WAIT_TIMEOUT:
            raise SmokeError("transport admission timed out")
        if result not in (_winapi.WAIT_OBJECT_0, _winapi.WAIT_ABANDONED_0):
            raise SmokeError("unexpected transport admission status")
        try:
            if result == _winapi.WAIT_ABANDONED_0:
                self._memory.buf[0] = 0
                raise SmokeError("transport admission abandoned; revoked")
            time_left(deadline, 15)
            yield
        finally:
            try:
                _winapi.ReleaseMutex(self._mutex)
            except OSError as error:
                raise SmokeError("transport unlock failed") from error

    @contextmanager
    def admission(self, deadline: float) -> Iterator[None]:
        """Keep identity observations and any ensuing launch indivisible."""
        self.check()
        with self._locked(deadline):
            self.check()
            yield

    def revoke(self) -> None:
        """Invalidate all peers while holding the same admission mutex."""
        if self._memory.buf is not None and self._memory.buf[0] != 0:
            with self._locked(time.monotonic() + 15):
                self._memory.buf[0] = 0

    def close(self) -> None:
        """Release both handles, reporting if owner revocation failed."""
        if self._memory.buf is None:
            return
        try:
            if self._owner:
                self.revoke()
        finally:
            try:
                self._memory.close()  # Windows retires it on last close.
            finally:
                _winapi.CloseHandle(self._mutex)

    def verify(self, serial: str, expected_id: str | None,
               deadline: float) -> str:
        """Check the strict host list and an addressed serial confirmation."""
        with self.admission(deadline):
            return self._verify(serial, expected_id, deadline)

    def _verify(self, serial: str, expected_id: str | None,
                deadline: float) -> str:
        """Observe identity and latch uncertainty inside admission."""
        budget = min(deadline, time.monotonic() + 15)
        time_left(budget, 15)  # An expired phase alone is not identity loss.

        def host(*argv: str) -> str:
            """Bound both probes and honor peer revocation between them."""
            timeout = time_left(budget, 15)
            self.check()
            output = command(["adb", *argv], timeout=timeout)
            self.check()
            time_left(budget, 15)
            return output

        try:
            pinned = int.from_bytes(self._memory.buf[1:self._SIZE], "big")
            if expected_id is None:
                if pinned or not self._owner:
                    raise SmokeError("ADB transport selection is not initial")
            elif expected_id != str(pinned) or not pinned:
                raise SmokeError("expected ADB transport differs from lease")

            lines = host("devices", "-l").splitlines()
            if not lines or lines[0] != "List of devices attached":
                raise SmokeError("invalid ADB transport list header")
            rows = [line.split() for line in lines[1:] if line.strip()]
            if any(len(row) < 2 for row in rows):
                raise SmokeError("invalid ADB transport list row")
            bound = [i for i, row in enumerate(rows) if row[0] == serial]
            if len(bound) != 1 or rows[bound[0]][1] != "device":
                raise SmokeError("expected one online bound ADB transport")
            ids = [[field.partition(":")[2] for field in row[2:]
                    if field.partition(":")[0] == "transport_id"]
                   for row in rows]
            listed = [value for fields in ids for value in fields]
            if not all(canonical_transport_id(value) for value in listed):
                raise SmokeError("noncanonical ADB transport id")
            own = ids[bound[0]]
            if len(own) != 1 or listed.count(own[0]) != 1:
                raise SmokeError("no unique bound ADB transport id")
            selected = own[0]
            if expected_id is not None and selected != expected_id:
                raise SmokeError("bound ADB transport changed")
            if host("-t", selected, "get-serialno").splitlines() != [serial]:
                raise SmokeError("addressed ADB serial did not match")
            if expected_id is None:
                self._memory.buf[1:self._SIZE] = int(selected).to_bytes(8)
            self.check()
            return selected
        except (SmokeError, KeyboardInterrupt):
            self._memory.buf[0] = 0
            raise


class PassiveDevice(Device):
    """Keep passive preflight and cleanup on one verified transport."""

    def __init__(self, serial: str, deadline: float, *,
                 lease: TransportLease | None = None,
                 transport_id: str | None = None) -> None:
        super().__init__(serial)
        self.deadline = deadline
        self._lease = lease
        self._transport_id = transport_id

    def adb(self, *args: str, timeout: float = 15,
            input_text: str | None = None) -> str:
        """Never dispatch or reconcile by serial after selecting an ID."""
        if self._lease is None or self._transport_id is None:
            raise SmokeError("passive ADB requires a bound transport lease")
        with self._lease.admission(self.deadline):
            selected = self._lease.verify(self.serial, self._transport_id,
                                          self.deadline)
            limit = time_left(self.deadline, timeout)
            self._lease.check()
            try:
                output = command(["adb", "-t", selected, *args],
                                 timeout=limit, input_text=input_text)
            except SmokeError as error:
                # A remote error alone does not prove identity loss.
                if time.monotonic() < self.deadline:
                    try:
                        self._lease.verify(self.serial, selected,
                                           self.deadline)
                    except SmokeError as identity_error:
                        detail = f"{error}; {identity_error}"
                        raise SmokeError(detail) from error
                raise
            self._lease.check()
            return output

    def activity(self) -> str | None:
        """Observe only an exact user-0 app component; never a UI control."""
        output = self.adb("shell", "dumpsys", "window")
        focus = re.findall(r"^\s*mCurrentFocus=([^\r\n]+)", output, re.M)
        if len(focus) != 1:
            raise SmokeError("ambiguous foreground")
        name = re.escape(PACKAGE)
        match = re.fullmatch(rf"Window\{{\S+ u0 {name}/(?:{name}\.|\.?)"
                             r"(MainActivity|PictureActivity)\}", focus[0])
        return match[1] if match else None

    def require_idle(self) -> None:
        """Refuse playback or active advertising before arming."""
        if self.activity() != "MainActivity":
            raise SmokeError("passive capture requires idle MainActivity")
        services = self.adb("shell", "dumpsys", "activity", "services",
                            f"{PACKAGE}/.AdvertisingKeepAliveService")
        empty = ("ACTIVITY MANAGER SERVICES (dumpsys activity services)\n"
                 "  (nothing)")
        # TCL prepends this exact metadata block to the targeted service dump.
        tcl_preamble = "dumpKillWhiteList:\n[com.tencent.qqmusic]\n"
        if services.replace("\r\n", "\n").removesuffix("\n") not in (
                empty, tcl_preamble + empty):
            raise SmokeError("receiver advertising or idle state uncertain")


def passive_run_directory(run_dir: Path) -> None:
    """Accept only a fresh direct smoke child of unredirected Temp/mirax."""
    root = TEMP_ROOT / "mirax"
    if (not run_dir.is_absolute() or run_dir.parent != root
            or not re.fullmatch(r"mirax_smoke_[a-zA-Z0-9_-]+", run_dir.name)
            or not root.is_dir()
            or any(p.is_symlink() or p.is_junction()
                   for p in (root, *root.parents))
            or run_dir.exists(follow_symlinks=False)):
        raise SmokeError("passive run directory must be a new approved child")


def verify_passive_apk(device: PassiveDevice, expected: str) -> int:
    """Bind one installed user-0 base APK and its exact debug run-as UID."""
    if APK_SHA256.fullmatch(expected) is None:
        raise SmokeError("passive capture requires an exact APK SHA-256")
    path = device.adb("shell", "pm", "path", "--user", "0", PACKAGE)
    name = re.escape(PACKAGE)
    base = re.fullmatch(r"package:(/data/app/(?:~~[a-zA-Z0-9_+=-]+/)?"
                        rf"{name}-[a-zA-Z0-9_+=-]+/base\.apk)", path.strip())
    if not base:
        raise SmokeError("expected one package base APK without splits")
    digest = device.adb("shell", "sha256sum", base[1]).split()
    if (len(digest) != 2 or digest[0].lower() != expected.lower()
            or digest[1] != base[1]):
        raise SmokeError("installed base APK SHA-256 mismatch")
    package = device.adb("shell", "dumpsys", "package", PACKAGE)
    # Only direct properties in this exact Package block bind the UID.
    blocks = re.findall(rf"^  Package \[{name}\] \([0-9a-f]+\):[ \t]*\n"
                        r"((?:^ {4,}[^\n]*\n?)*)",
                        "\n".join(package.splitlines()), re.M)
    if len(blocks) != 1:
        raise SmokeError("expected one exact installed package block")
    values = re.findall(r"^ {4}(?:appId|userId)=([^\n]*)$", blocks[0], re.M)
    users = re.findall(r"^ {4}User 0:([^\n]*)$", blocks[0], re.M)
    if (len(values) != 1 or re.fullmatch(r"[1-9][0-9]{4}", values[0]) is None
            or len(users) != 1 or "installed=true" not in users[0].split()):
        raise SmokeError("installed package user-0 UID is ambiguous")
    uid = int(values[0])
    if device.adb("shell", "run-as", PACKAGE, "id", "-u").strip() != str(uid):
        raise SmokeError("run-as UID does not match installed package")
    return uid


def passive_reverse_rows(device: PassiveDevice) -> list[list[str]]:
    """Retain the transport marker and both endpoints of matching rows."""
    rows = [line.split() for line in device.adb("reverse", "--list")
            .splitlines() if line.strip()]
    if any(len(row) != 3 for row in rows):
        raise SmokeError("unexpected reverse list")
    return [row for row in rows if TRACE_ENDPOINT in row[1:]]


def require_free_sentinel(device: PassiveDevice) -> None:
    """Require an absent sentinel, not an empty file or a dangling link."""
    device.private_shell(f"test ! -L files && test ! -e {SENTINEL} "
                         f"&& test ! -L {SENTINEL}")


def cleanup_passive_sentinel(device: PassiveDevice, stage: str,
                             token: str) -> None:
    """Remove only the link to our staged token, with exact byte match."""
    staged = f"{stage}/token"
    device.private_shell(
        f"set -e; test ! -L files; "
        f"if test ! -e {SENTINEL} && test ! -L {SENTINEL}; then exit 0; fi; "
        f"expected=$(cat); test ! -L {SENTINEL}; test -f {SENTINEL}; "
        f"test ! -L {stage}; test ! -L {staged}; "
        f"test {SENTINEL} -ef {staged}; "
        f"test \"$(wc -c < {SENTINEL})\" -eq 32; "
        f"test \"$(cat {SENTINEL})\" = \"$expected\"; rm -- {SENTINEL}",
        input_text=token)


def cleanup_passive_stage(device: PassiveDevice, stage: str,
                          owned: bool) -> None:
    """Clean only an acknowledged private mkdir, even after a short write."""
    if not owned:
        device.private_shell(f"test ! -L files && test ! -e {stage} "
                             f"&& test ! -L {stage}")
        return
    staged = f"{stage}/token"
    device.private_shell(
        f"set -e; test ! -L files; test ! -L {stage}; test -d {stage}; "
        f"test ! -L {staged}; if test -e {staged}; then "
        f"test -f {staged}; rm -- {staged}; fi; rmdir -- {stage}")


RESERVATION_PARENT: Final[str] = "test ! -L files && test -d files"
RESERVATION_TOKEN: Final[str] = f"{RESERVATION_DIR}/token"
RESERVATION_READY: Final[str] = f"{RESERVATION_DIR}/ready"


def reservation_absent(path: str) -> str:
    """Refuse all prior entries, including dangling links."""
    return f"test ! -e {path} && test ! -L {path}"


def reservation_stat(path: str) -> str:
    """Return the fixed metadata command for a reservation entry."""
    fields = "%d:%i:%u:%a"
    if path == RESERVATION_TOKEN:
        fields += ":%h:%s"
    return f"stat -c '{fields}' -- {path}"


@dataclass
class PassiveReservation:
    """Track attempts and exact acknowledgments in a sole-writer sandbox."""

    uid: int
    root_attempted: bool = False
    root: str | None = None
    token_attempted: bool = False
    token_meta: str | None = None
    body: str = ""
    ready_attempted: bool = False
    ready: str | None = None

    def dir_stamp(self, output: str) -> str:
        """Check the owned directory receipt without printing remote data."""
        rows = output.splitlines()
        if len(rows) != 1 or not re.fullmatch(
                rf"[0-9]+:[1-9][0-9]*:{self.uid}:700", rows[0]):
            raise SmokeError("reservation directory identity not acknowledged")
        return rows[0]

    def guard(self, path: str, stamp: str, kind: str) -> str:
        """Compare type, identity and attributes immediately before use."""
        return (f"test ! -L {path} && test -{kind} {path} && "
                f'test "$({reservation_stat(path)})" = {shlex.quote(stamp)}')

    def root_guard(self) -> str:
        """Never operate through a changed fixed-name reservation."""
        if self.root is None:
            raise SmokeError("reservation root unacknowledged")
        return (f"{RESERVATION_PARENT} && "
                f"{self.guard(RESERVATION_DIR, self.root, 'd')}")

    def token_guard(self) -> str:
        """Match the single-link token and compare bytes directly to stdin."""
        if self.token_meta is None:
            raise SmokeError("reservation token unacknowledged")
        path = RESERVATION_TOKEN
        return (f"{self.guard(path, self.token_meta, 'f')} && "
                f"cmp -s {path} -")

    def arm(self, device: PassiveDevice, token: str) -> None:
        """Publish only an exclusive root, exact token, and empty ready."""
        self.root_attempted = True
        output = device.private_shell(
            f"umask 077 && {RESERVATION_PARENT} && mkdir {RESERVATION_DIR} && "
            f"test ! -L {SENTINEL} && test -d {SENTINEL} && "
            f"{reservation_stat(RESERVATION_DIR)}")
        self.root = self.dir_stamp(output)
        path = RESERVATION_TOKEN
        self.token_attempted = True
        output = device.private_shell(
            f"umask 077 && set -C && {self.root_guard()} && "
            f"{reservation_absent(path)} && cat > {path} && "
            f"{self.root_guard()} && test ! -L {path} && test -f {path} && "
            f"{reservation_stat(path)} && head -c 33 -- {path}",
            input_text=token)
        stamp, separator, body = output.partition("\n")
        stamp = stamp.removesuffix("\r")  # Only the stat line has a newline.
        # A short write is removable only when both its identity and bytes
        # were acknowledged inside our still-owned, unpublished directory.
        if (not separator or len(body) > 32 or not token.startswith(body)
                or not re.fullmatch(
                    rf"[0-9]+:[1-9][0-9]*:{self.uid}:600:1:{len(body)}",
                    stamp)):
            raise SmokeError("reservation token identity not acknowledged")
        self.token_meta, self.body = stamp, body
        if body != token:
            raise SmokeError("short reservation token write")
        path = RESERVATION_READY
        self.ready_attempted = True
        output = device.private_shell(
            f"umask 077 && {self.root_guard()} && {self.token_guard()} && "
            f"mkdir -- {path} && {self.root_guard()} && "
            f"test ! -L {path} && test -d {path} && {reservation_stat(path)}",
            input_text=token)
        self.ready = self.dir_stamp(output)

        # App contract: the sentinel is a REGULAR file of exactly 32
        # lowercase hex bytes, never a directory and never a symlink
        # (TraceControl.consumeNextSession rejects both silently).
        device.private_shell(
            f"umask 077; {self.root_guard()}; "
            f"if test -e {SENTINEL}; then exit 1; fi; "
            f"cat > {SENTINEL}; test -f {SENTINEL}; test ! -L {SENTINEL}; "
            f"test \"$(wc -c < {SENTINEL})\" -eq 32; cmp {SENTINEL} -",
            input_text=token)

    def verify_ready(self, device: PassiveDevice) -> None:
        """Check all three identities after the final mkdir acknowledgment."""
        if self.ready is None:
            raise SmokeError("reservation ready publication unacknowledged")
        path = RESERVATION_READY
        device.private_shell(
            f"{self.root_guard()} && {self.token_guard()} "
            f"&& {self.guard(path, self.ready, 'd')} || exit 1; "
            f"for item in {path}/* {path}/.[!.]* {path}/..?*; do "
            'test ! -e "$item" && test ! -L "$item" || exit 1; done',
            input_text=self.body)

    def cleanup(self, device: PassiveDevice) -> None:
        """Only remove exact acknowledgments or observe app consumption."""
        if not self.root_attempted:
            return
        if self.root is None:
            raise SmokeError("reservation root creation unacknowledged")
        if self.token_attempted and self.token_meta is None:
            raise SmokeError("reservation token write unacknowledged")
        if self.ready_attempted and self.ready is None:
            raise SmokeError("reservation ready publication unacknowledged")
        root_guard = self.root_guard()
        steps = ["set -e", f"{RESERVATION_PARENT} || exit 1",
                 f"if {reservation_absent(RESERVATION_DIR)}; then exit 0; fi"]
        for path, guard, remove in (
                (RESERVATION_READY,
                 self.guard(RESERVATION_READY, self.ready, "d")
                 if self.ready is not None else None, "rmdir"),
                (RESERVATION_TOKEN,
                 self.token_guard() if self.token_meta is not None else None,
                 "rm")):
            steps.append(f"{root_guard} || exit 1")
            absent = reservation_absent(path)
            if guard is None:
                steps.append(f"{absent} || exit 1")
            else:
                steps.append(f"if ! ({absent}); then "
                             f"{guard} || exit 1; {remove} -- {path}; fi")
        steps.extend((f"{root_guard} || exit 1", f"rmdir {RESERVATION_DIR}",
                      reservation_absent(RESERVATION_DIR)))
        device.private_shell("; ".join(steps), input_text=self.body)


def capture_file(path: Path) -> os.stat_result:
    """Snapshot a regular artifact without accepting any reparse entry."""
    info = path.lstat()
    attributes = getattr(info, "st_file_attributes", 0)
    if (not stat.S_ISREG(info.st_mode)
            or attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT):
        raise SmokeError("capture artifact is not a plain file")
    return info


def passive_ready_token(process: subprocess.Popen[bytes], stdout: Path,
                        deadline: float) -> Path:
    """Read the owned child handshake from bounded, nonblocking file output."""
    deadline = min(deadline, time.monotonic() + 10)
    while True:
        delay = time_left(deadline, 0.1)
        code = process.poll()
        if code is not None:
            raise SmokeError(f"collector exited {code} before readiness")
        with stdout.open("rb") as log:
            lines = log.read(4096).split(b"\n", 2)
        if len(lines) == 3:
            first, second = (line.rstrip(b"\r").decode("utf-8")
                             for line in lines[:2])
            prefix = "token file: "
            if (not first.startswith(prefix)
                    or second != f"adb reverse {TRACE_ENDPOINT} "
                                 f"{TRACE_ENDPOINT}"):
                raise SmokeError("unexpected collector readiness")
            token_file = Path(first[len(prefix):])
            if (token_file.parent != stdout.parent
                    or not COLLECTOR_TOKEN_NAME.fullmatch(token_file.name)):
                raise SmokeError("collector token outside owned file path")
            capture_file(token_file)
            return token_file
        time.sleep(delay)


def write_capture_json(path: Path, data: dict[str, object]) -> None:
    """Publish a complete receipt exclusively, without a partial ready file."""
    pending = path.with_suffix(".tmp")
    with pending.open("x", encoding="utf-8") as file:
        json.dump(data, file, indent=2)
    # Keep the staging alias so publication is the last fallible operation.
    os.link(pending, path)


def passive_fin(stdout: Path, final: Path) -> os.stat_result:
    """Bind the unchanged collector's FIN+EOF receipt to a nonempty file."""
    with stdout.open("rb") as log:
        receipt = f"complete: {final}".encode()
        # The stable child prints just its two readiness lines and completion.
        if receipt not in log.read(4096).splitlines():
            raise SmokeError("collector omitted FIN completion receipt")
    if (not final.exists(follow_symlinks=False)
            or final.with_suffix(".incomplete.csv").exists(
                follow_symlinks=False)):
        raise SmokeError("missing or incomplete collector trace")
    checked = capture_file(final)
    if not checked.st_size:
        raise SmokeError("empty collector trace")
    return checked


def require_checked_trace(path: Path, checked: os.stat_result) -> None:
    """Reject loss, substitution or an incomplete sibling before commit."""
    current = capture_file(path)
    if (not os.path.samestat(current, checked)
            or (current.st_size, current.st_mtime_ns)
            != (checked.st_size, checked.st_mtime_ns)
            or path.with_suffix(".incomplete.csv").exists(
                follow_symlinks=False)):
        raise SmokeError("checked trace changed or became incomplete")


def reap_passive_token(run_dir: Path, token_file: Path | None,
                       token_stat: os.stat_result | None,
                       token_bytes: bytes | None) -> None:
    """Remove only a bound token or the sole owned pre-ready candidate."""
    if token_file is None:
        # The reaped child was the sole producer in the empty run directory.
        candidates = list(run_dir.glob("trace_*.token"))
        if not candidates:
            return
        if (len(candidates) != 1
                or not COLLECTOR_TOKEN_NAME.fullmatch(candidates[0].name)
                or capture_file(candidates[0]).st_nlink != 1):
            raise SmokeError("pre-readiness token ownership uncertain")
        candidates[0].unlink()
    elif token_file.exists(follow_symlinks=False):
        info = capture_file(token_file)
        if (token_stat is None or info.st_nlink != 1
                or not os.path.samestat(token_stat, info)):
            raise SmokeError("token ownership changed")
        with token_file.open("rb") as secret:
            if secret.read(35) != token_bytes:
                raise SmokeError("token ownership changed")
        token_file.unlink()


def run_passive(serial: str, expected: str, run_dir: Path,
                transport_id: str | None = None, *,
                reservation: bool = False) -> Path:
    """Arm one next session on a fixed, operator-serialized transport."""
    if reservation and transport_id is None:
        raise SmokeError("reservation requires the Parent transport lease")
    deadline = time.monotonic() + PASSIVE_SECONDS
    started_utc = datetime.now(UTC)
    lease = (TransportLease.create(run_dir) if transport_id is None else
             TransportLease.attach(run_dir))
    try:
        # An attached child corroborates the parent's ID without selecting.
        fixed = lease.verify(serial, transport_id, deadline)
        device = PassiveDevice(serial, deadline, lease=lease,
                               transport_id=fixed)
        return capture_passive(device, lease, fixed, expected, run_dir,
                               started_utc, reservation=reservation)
    finally:
        lease.close()


def capture_passive(device: PassiveDevice, lease: TransportLease, fixed: str,
                    expected: str, run_dir: Path, started_utc: datetime, *,
                    reservation: bool = False) -> Path:
    """Keep capture resources exclusive; only the app consumes the sentinel."""
    deadline = device.deadline
    try:
        passive_run_directory(run_dir)
        uid = verify_passive_apk(device, expected)
        device.require_idle()
        require_free_sentinel(device)
        if passive_reverse_rows(device):
            raise SmokeError("trace reverse port already owned")
        time_left(deadline, PASSIVE_SECONDS)
        passive_run_directory(run_dir)
        run_dir.mkdir(mode=0o700)
        run_identity = run_dir.lstat()
    except OSError as error:
        raise SmokeError("passive run directory unavailable") from error

    ready: dict[str, object] = {}
    errors: list[str] = []
    reserved = PassiveReservation(uid) if reservation else None
    stdout = run_dir / "collector.stdout.txt"
    stderr = run_dir / "collector.stderr.txt"
    process: subprocess.Popen[bytes] | None = None
    token_file: Path | None = None
    token_bytes: bytes | None = None
    token_stat: os.stat_result | None = None
    token: str | None = None
    reverse_attempted = False
    reverse_acknowledged = False
    reverse: list[list[str]] | None = None
    stage: str | None = None
    stage_owned = False
    sentinel_attempted = False
    checked_fin: os.stat_result | None = None
    picture_utc: str | None = None
    exit_utc: str | None = None
    exit_code: int | None = None

    def record(error: BaseException, prefix: str = "") -> None:
        """Append secondary failures without exposing command args or data."""
        detail = str(error) if isinstance(error, SmokeError) else (
            type(error).__name__)
        errors.append(prefix + detail)

    try:
        args = isolated_collector_args(run_dir, require_grant=reservation)
        with (stdout.open("xb") as out, stderr.open("xb") as err,
              lease.admission(deadline)):
            lease.verify(device.serial, fixed, deadline)
            time_left(deadline, PASSIVE_SECONDS)
            lease.check()
            process = subprocess.Popen([args[0], "-B", *args[1:]],
                                       stdin=subprocess.DEVNULL, stdout=out,
                                       stderr=err)
        token_file = passive_ready_token(process, stdout, deadline)
        with token_file.open("rb") as secret:
            token_stat = os.fstat(secret.fileno())
            candidate = secret.read(35)
        token = validate_token(candidate.decode("ascii").replace("\r\n", "\n"))
        token_bytes = candidate
        device.require_idle()
        if passive_reverse_rows(device):
            raise SmokeError("trace reverse port already owned")
        reverse_attempted = True
        device.adb("reverse", "--no-rebind", TRACE_ENDPOINT, TRACE_ENDPOINT)
        reverse_acknowledged = True
        listed = passive_reverse_rows(device)
        if len(listed) != 1 or listed[0][1:] != [TRACE_ENDPOINT] * 2:
            raise SmokeError("created reverse mapping not verified")
        reverse = listed
        require_free_sentinel(device)
        if reserved is not None:
            reserved.arm(device, token)
        else:
            stage = f"files/.trace_arm_{secrets.token_hex(16)}"
            staged = f"{stage}/token"
            device.private_shell(f"set -e; umask 077; test ! -L files; "
                                 f"mkdir -p files; mkdir -- {stage}")
            stage_owned = True
            body = device.private_shell(
                f"set -e; umask 077; set -C; test ! -L files; "
                f"test ! -L {stage}; test -d {stage}; "
                f"test ! -e {staged}; test ! -L {staged}; cat > {staged}; "
                f"test \"$(wc -c < {staged})\" -eq 32; cat {staged}",
                input_text=token)
            if body != token:
                raise SmokeError("staged sentinel verification failed")
            sentinel_attempted = True
            device.private_shell(
                f"set -e; test ! -L files; test ! -L {stage}; "
                f"test ! -L {staged}; test -f {staged}; "
                f"set -C; cat {staged} > {SENTINEL}")
            readback = (
                f"test ! -L files && test ! -L {SENTINEL} && "
                f"test -f {SENTINEL} && test {SENTINEL} -ef {staged} && "
                f"test \"$(wc -c < {SENTINEL})\" -eq 32 && cat {SENTINEL}")
            if device.private_shell(readback) != token:
                raise SmokeError("sentinel verification failed")
        if passive_reverse_rows(device) != reverse:
            raise SmokeError("reverse mapping changed before ready")
        with lease.admission(deadline):
            if reserved is not None:
                reserved.verify_ready(device)
                if any(os.path.lexists(run_dir / name)
                       for name in (CHALLENGE_REQUEST, CHALLENGE_GRANT)):
                    raise SmokeError("challenge artifact before readiness")
                time_left(deadline, PASSIVE_SECONDS)
            if (code := process.poll()) is not None:
                raise SmokeError(f"collector exited {code} before arming")
            metadata = {"ready_utc": datetime.now(UTC).isoformat(),
                        "deadline_utc": (started_utc + timedelta(
                            seconds=PASSIVE_SECONDS)).isoformat(),
                        "apk_sha256": expected.lower(), "uid": uid,
                        "collector_pid": process.pid}
            if reserved is not None:
                metadata["reservation"] = True
            write_capture_json(run_dir / "capture-ready.json", metadata)
            ready = metadata
            lease.arm_capture()
        while True:
            time_left(deadline, PASSIVE_SECONDS)
            lease.check()
            exit_code = process.poll()
            if exit_code is not None:
                exit_utc = datetime.now(UTC).isoformat()
                break
            if picture_utc is None and device.activity() == "PictureActivity":
                picture_utc = datetime.now(UTC).isoformat()
            time.sleep(time_left(deadline, 1))
        if exit_code:
            raise SmokeError(f"collector exited {exit_code} without FIN")
        checked_fin = passive_fin(stdout, token_file.with_suffix(".csv"))
        if picture_utc is None:
            raise SmokeError("PictureActivity not observed")
        time_left(deadline, PASSIVE_SECONDS)
    except (Exception, KeyboardInterrupt) as error:
        record(error)
    finally:
        device.deadline = time.monotonic() + PASSIVE_CLEANUP_SECONDS
        cleanup_allowed = True
        if ready or reserved is not None:
            try:
                lease.disarm_capture(device.deadline)
            except (Exception, KeyboardInterrupt) as error:
                cleanup_allowed = False
                record(error, "capture disarm unconfirmed; resources kept: ")
        if cleanup_allowed and reserved is not None:
            try:
                reserved.cleanup(device)
            except (Exception, KeyboardInterrupt) as error:
                record(error, "reservation cleanup unverified; possible "
                       f"residue at {SENTINEL}: ")
        if cleanup_allowed and stage is not None:
            if sentinel_attempted and token is not None:
                try:
                    cleanup_passive_sentinel(device, stage, token)
                except (Exception, KeyboardInterrupt) as error:
                    record(error, "sentinel cleanup failed or changed: ")
            try:
                cleanup_passive_stage(device, stage, stage_owned)
            except (Exception, KeyboardInterrupt) as error:
                record(error, f"sentinel staging retained ({stage}): ")
        if cleanup_allowed and process is not None:
            try:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=time_left(device.deadline, 5))
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=time_left(device.deadline, 5))
                if exit_code is None:
                    exit_code = process.poll()
                    if exit_code is not None:
                        exit_utc = datetime.now(UTC).isoformat()
            except (Exception, KeyboardInterrupt) as error:
                record(error, "collector cleanup failed: ")
        if cleanup_allowed and reverse_attempted:
            label = ("reverse cleanup failed: " if reverse_acknowledged else
                     "reverse creation unacknowledged: ")
            try:
                rows = passive_reverse_rows(device)
                if not reverse_acknowledged:
                    observed = ("mapping remains; preserved" if rows else
                                "no matching row observed; verify postflight")
                    errors.append(label + observed)
                elif rows:
                    if rows != reverse:
                        raise SmokeError("unconfirmed mapping remains")
                    try:
                        device.adb("reverse", "--remove", TRACE_ENDPOINT)
                    except (Exception, KeyboardInterrupt) as error:
                        record(error, "reverse removal not acknowledged: ")
                    if passive_reverse_rows(device):
                        raise SmokeError("mapping remains after removal")
            except (Exception, KeyboardInterrupt) as error:
                record(error, label + "absence not verified: ")
        if process is not None and exit_code is None:
            errors.append("collector not reaped; token and traces retained")
        try:
            current = run_dir.lstat()
            if (not stat.S_ISDIR(current.st_mode)
                    or not os.path.samestat(current, run_identity)
                    or run_dir.is_junction()):
                raise SmokeError("run directory ownership changed")
        except (OSError, SmokeError) as error:
            record(error, "capture artifacts not touched: ")
            raise SmokeError("; ".join(errors)) from error
        if cleanup_allowed and exit_code is not None:
            try:
                reap_passive_token(run_dir, token_file, token_stat,
                                   token_bytes)
            except (OSError, SmokeError) as error:
                record(error, "collector token cleanup failed: ")
            if token_file is not None:
                for suffix in (".csv", ".incomplete.csv"):
                    source = token_file.with_suffix(suffix)
                    target = run_dir / ("trace" + suffix)
                    try:
                        if suffix == ".csv" and checked_fin is not None:
                            require_checked_trace(source, checked_fin)
                            os.link(source, target)
                        elif source.exists(follow_symlinks=False):
                            capture_file(source)
                            os.link(source, target)
                    except (OSError, SmokeError) as error:
                        record(error, "trace artifact publication failed: ")
    if not errors:
        try:
            lease.check()
            if checked_fin is None:
                raise SmokeError("missing checked FIN")
            require_checked_trace(run_dir / "trace.csv", checked_fin)
        except (OSError, SmokeError) as error:
            record(error, "canonical trace not verified: ")
    try:
        lease.close()
    except SmokeError as error:
        record(error)

    summary = run_dir / "summary.json"
    report = {**ready, "status": "incomplete" if errors else "complete",
              "diagnostic": "passive numeric trace only; source unverified",
              "observed_picture_activity": picture_utc is not None,
              "picture_observed_utc": picture_utc,
              "collector_exit_code": exit_code, "collector_exit_utc": exit_utc,
              "errors": errors}
    if reserved is not None:
        report["reservation"] = True
    try:
        write_capture_json(summary, report)
    except OSError as error:
        failures = "; ".join([*errors, "summary write failed"])
        raise SmokeError(failures) from error
    if errors:
        raise SmokeError(f"incomplete passive capture; sanitized summary: "
                         f"{summary}")
    return summary


def main(argv: list[str] | None = None) -> int:
    """Require an explicit live opt-in; default to a no-device dry run."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", action="store_true")
    parser.add_argument("--pattern", action="store_true",
                        help="opt-in controlled pattern on verified secondary")
    parser.add_argument("--serial")
    parser.add_argument("--expected-name")
    parser.add_argument("--cast-reference", type=Path)
    parser.add_argument("--passive", action="store_true",
                        help="observe the next operator-started session; "
                        "requires exclusive transport and capture resources")
    parser.add_argument("--expected-apk-sha256")
    parser.add_argument("--run-dir", type=Path)
    parser.add_argument("--transport-id", help="attach to the parent's lease")
    parser.add_argument("--reservation", action="store_true",
                        help="opt into directory arming and Parent HMAC grant")
    args = parser.parse_args(argv)
    if args.reservation and (not args.passive or args.transport_id is None):
        parser.error("--reservation requires --passive and --transport-id")
    if args.passive:
        if (not args.run or not args.serial or not args.serial.strip()
                or not args.expected_apk_sha256
                or APK_SHA256.fullmatch(args.expected_apk_sha256) is None
                or args.run_dir is None):
            parser.error("--passive requires --run, --serial, "
                         "--expected-apk-sha256 (64 hex), --run-dir")
        if (args.pattern or args.expected_name is not None
                or args.cast_reference is not None):
            parser.error("--passive cannot be combined with legacy Cast flags")
        if (args.transport_id is not None
                and not canonical_transport_id(args.transport_id)):
            parser.error("--transport-id requires a canonical positive uint64")
        try:
            path = run_passive(args.serial, args.expected_apk_sha256,
                               args.run_dir, args.transport_id,
                               reservation=args.reservation)
            print(f"summary: {path}")
        except SmokeError as error:
            print(f"INCOMPLETE: {error}", file=sys.stderr)
            return 1
        return 0
    if args.transport_id is not None:
        parser.error("--transport-id requires --passive")
    if args.expected_apk_sha256 is not None or args.run_dir is not None:
        parser.error("--expected-apk-sha256 and --run-dir require --passive")
    if not args.run:
        if args.pattern:
            parser.error("--pattern requires --run")
        print("DRY RUN: no device or GUI; uncontrolled-source diagnostic only")
        return 0
    if not all((args.serial, args.expected_name, args.cast_reference)):
        parser.error(
            "--run requires --serial, --expected-name, --cast-reference")
    try:
        path = run(args.serial, args.expected_name, args.cast_reference,
                   pattern=args.pattern)
        print(f"summary: {path}")
    except SmokeError as error:
        print(f"INCOMPLETE: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
