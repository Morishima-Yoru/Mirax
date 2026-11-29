"""Offline self-tests for the developer-only host pattern lane.

No GUI/Win+K/adb/device/capture. Pattern output stays in RAM; the
only file writes are numeric CSV stats under TEMP_ROOT.
"""

from __future__ import annotations

import hashlib
import json
import sys
import tempfile
from io import StringIO
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

import host_pattern as host

sys.path.insert(0, str(Path(__file__).resolve().parent))

from host_pattern import (  # noqa: E402
    APP_SIDE_ONLY,
    FRAME_MASK,
    GRID_SIDE,
    MARKER_PX,
    MIN_CELL_PX,
    MODE_IDS,
    MOTION_MODES,
    SYNC_BITS,
    SYNC_BYTE,
    TEMP_ROOT,
    TOTAL_BITS,
    build_config,
    build_parser,
    build_photo_string,
    cell_rect,
    decode_displayed_frame,
    decode_marker_cells,
    decode_replicas,
    encode_marker_cells,
    find_missing_ids,
    main,
    marker_origins,
    motion_value,
    next_frame_id,
    render_display_frame,
    render_frame,
    sample_displayed_cells,
    stamp_event,
    render_raster,
    resolve_stats_export_path,
    window_is_moving,
    write_stats_csv,
)


def _check(name: str, ok: bool) -> None:
    """Print one result and fail fast on error.

    Args:
        name: Case name.
        ok: Whether the case passed.

    Raises:
        AssertionError: When the case failed.
    """
    print(("PASS" if ok else "FAIL") + f" {name}")
    if not ok:
        raise AssertionError(name)


def test_zero_max_wrap() -> None:
    """Zero, max, and wrap counters round-trip."""
    for frame in (0, FRAME_MASK, 0):
        cells = encode_marker_cells(7, frame)
        got = decode_marker_cells(cells, 7)
        if not (got.ok and got.frame_id == frame):
            raise AssertionError(f"zero_max_wrap:{frame}")
    wrapped = next_frame_id(FRAME_MASK)
    if wrapped != 0:
        raise AssertionError("wrap")
    print("PASS zero_max_wrap")


def test_wrong_run_rejected() -> None:
    """Wrong run ID is rejected, never accepted."""
    cells = encode_marker_cells(11, 5)
    got = decode_marker_cells(cells, 12)
    _check("wrong_run_rejected",
           (not got.ok) and got.reason == "RUN_MISMATCH")


def test_one_bit_flip() -> None:
    """Any single-bit flip in 64 cells fails closed."""
    base = encode_marker_cells(3, 42)
    bad_payload = 0
    bad_crc = 0
    for idx in range(TOTAL_BITS):
        flipped = list(base)
        flipped[idx] ^= 1
        got = decode_marker_cells(flipped, 3)
        if got.ok:
            raise AssertionError(f"one_bit_flip accepted:{idx}")
        if idx < SYNC_BITS and got.reason != "SYNC_MISMATCH":
            raise AssertionError(f"sync reason:{idx}:{got.reason}")
        if idx >= 48 and got.reason == "CRC_MISMATCH":
            bad_crc += 1
        if 8 <= idx < 48 and got.reason == "CRC_MISMATCH":
            bad_payload += 1
    if bad_crc == 0 or bad_payload == 0:
        raise AssertionError("one_bit_flip coverage")
    print(f"PASS one_bit_flip payload={bad_payload} crc={bad_crc}")


def test_replica_disagree() -> None:
    """Replica disagreement is ambiguous, never interpolated."""
    primary = encode_marker_cells(9, 100)
    secondary = encode_marker_cells(9, 101)
    verdict = decode_replicas(primary, secondary, 9)
    _check("replica_disagree", verdict.status == "AMBIGUOUS"
           and verdict.frame_id is None)


def test_both_bad_unreadable() -> None:
    """Two unreadable blocks stay unreadable."""
    bad = [0] * TOTAL_BITS
    verdict = decode_replicas(bad, bad, 9)
    _check("both_bad_unreadable", verdict.status == "UNREADABLE")


def test_gaps_reported_not_filled() -> None:
    """Numeric gaps are listed, never synthesized as decodes."""
    missing = find_missing_ids([10, 13, 14, 20])
    _check("gaps_listed", missing == [11, 12, 15, 16, 17, 18, 19])
    wrapped = find_missing_ids([FRAME_MASK - 1, FRAME_MASK, 0, 1])
    _check("wrap_no_false_gap", wrapped == [])


def test_encoding_geometry() -> None:
    """Geometry fits 960px window with >=12px cells and sync check."""
    if TOTAL_BITS != 64 or GRID_SIDE != 8:
        raise AssertionError("geometry bits")
    first = encode_marker_cells(1, 1)
    sync = 0
    for bit in first[:8]:
        sync = (sync << 1) | bit
    if sync != SYNC_BYTE:
        raise AssertionError("sync bits")
    primary, secondary = marker_origins(960, 540)
    if primary != (16, 16):
        raise AssertionError("primary origin")
    if secondary[0] + MARKER_PX + 16 != 960:
        raise AssertionError("secondary x")
    if secondary[1] + MARKER_PX + 16 != 540:
        raise AssertionError("secondary y")
    if MARKER_PX // GRID_SIDE < MIN_CELL_PX:
        raise AssertionError("cell px")
    print("PASS encoding_geometry")


def test_shared_renderer_moves_all_modes() -> None:
    """SAME render_frame preview uses emits x/y moving pixels."""
    width, height, step = 320, 180, 4
    for name in MOTION_MODES:
        mode_id = MODE_IDS[name]
        buf_a, cols, rows = render_frame(
            width, height, 7, mode_id, 5, 9, MIN_CELL_PX, step)
        buf_b, _, _ = render_frame(
            width, height, 8, mode_id, 5, 9, MIN_CELL_PX, step)
        if len(buf_a) != cols * rows or len(buf_b) != cols * rows:
            raise AssertionError(f"raster size:{name}")
        diff = sum(1 for a, b in zip(buf_a, buf_b) if a != b)
        total = cols * rows
        # Full-window motion: majority of sampled pixels must change.
        if diff < total // 2:
            raise AssertionError(f"shared renderer stuck:{name}:{diff}")
        # x/y dependence: distinct display positions must differ.
        if motion_value(3, 4, 7, mode_id, 5) == motion_value(
                30, 40, 7, mode_id, 5) and motion_value(
                3, 4, 7, mode_id, 5) == motion_value(
                100, 90, 7, mode_id, 5):
            raise AssertionError(f"no spatial detail:{name}")
        if not window_is_moving(
                width, height, 7, 8, mode_id, 5):
            raise AssertionError(f"window stuck:{name}")
    print("PASS shared_renderer_moves_all_modes")


def test_displayed_markers_decode_in_ram() -> None:
    """Markers painted over raster decode with right colors in RAM.

    Uses the exact full-display buffer submitted to the GUI.
    """
    width, height, step = 320, 180, 1
    run, fid = 21, 12345
    buffer, disp_w, disp_h = render_display_frame(
        width, height, fid, MODE_IDS["mixed"], 5, run, MIN_CELL_PX, step)
    if (disp_w, disp_h) != (width, height):
        raise AssertionError("display size mismatch")
    if len(buffer) != width * height:
        raise AssertionError("display buffer length")
    origins = marker_origins(width, height)
    for ox, oy in origins:
        sampled = sample_displayed_cells(
            buffer, disp_w, disp_h, 1, ox, oy, MIN_CELL_PX)
        expected = encode_marker_cells(run, fid)
        if sampled != expected:
            raise AssertionError("displayed colors mismatch")
    verdict = decode_displayed_frame(
        buffer, disp_w, disp_h, 1, width, height, MIN_CELL_PX,
        expected_run_id=run)
    _check("displayed_markers_decode",
           verdict.status == "VALID" and verdict.frame_id == fid)


def test_display_geometry_full_size() -> None:
    """GUI submission buffer is exactly config size, cells full size.

    Covers the default 480x270 step2 case plus a non-divisible
    allowed config; markers stay readable at logical cell size.
    """
    cases = (
        (480, 270, 2, 12),
        (321, 181, 2, 12),
    )
    for width, height, step, cell in cases:
        for name in MOTION_MODES:
            mode_id = MODE_IDS[name]
            run, fid = 33, 777
            buffer, disp_w, disp_h = render_display_frame(
                width, height, fid, mode_id, 5, run, cell, step)
            if (disp_w, disp_h) != (width, height):
                raise AssertionError(f"canvas size:{width}x{height}")
            if len(buffer) != width * height:
                raise AssertionError("canvas buffer length")
            origins = marker_origins(width, height, GRID_SIDE * cell)
            for ox, oy in origins:
                for idx in range(TOTAL_BITS):
                    x0, y0, x1, y1 = cell_rect(ox, oy, idx, cell)
                    if x1 - x0 != cell or y1 - y0 != cell:
                        raise AssertionError("physical cell shrunk")
                    if x1 > width or y1 > height:
                        raise AssertionError("marker overflows canvas")
            verdict = decode_displayed_frame(
                buffer, disp_w, disp_h, 1, width, height, cell,
                expected_run_id=run)
            if verdict.status != "VALID" or verdict.frame_id != fid:
                raise AssertionError(f"canvas decode:{width}:{name}")
            photo_str = build_photo_string(buffer, disp_w, disp_h)
            rows = photo_str.split("} {")
            if len(rows) != height:
                raise AssertionError("photo rows mismatch")
    print("PASS display_geometry_full_size")


def test_invalid_inputs_fail_closed() -> None:
    """Bad geometry and mode IDs fail closed, never render."""
    for bad in (lambda: render_raster(0, 100, 1, 0, 1),
                lambda: render_raster(100, 100, 1, 99, 1),
                lambda: render_raster(2000, 2000, 1, 0, 1),
                lambda: stamp_event(1, 1, 99, 0, 1, 2, 3),
                lambda: stamp_event(1, 1, 0, 5, 4, 6, 7),
                lambda: stamp_event(1, 1, 0, -1, 0, 1, 2)):
        try:
            bad()
        except ValueError:
            continue
        raise AssertionError("invalid accepted")
    short = decode_marker_cells([0] * 10, None)
    _check("invalid_inputs_fail_closed",
           short.reason == "INVALID_LENGTH" and not short.ok)


def test_real_event_stamping_injectable() -> None:
    """Injected real stamps kept; non-monotonic rejected, no fake."""
    event = stamp_event(55, 9, MODE_IDS["detail"],
                        1000, 2000, 3000, 4000)
    ok = (event.session_id == 55
          and event.frame_id == 9
          and event.mode_id == MODE_IDS["detail"]
          and event.compose_begin_ns == 1000
          and event.compose_complete_ns == 2000
          and event.submit_call_ns == 3000
          and event.submit_return_ns == 4000)
    _check("real_event_stamping_injectable", ok)


def test_export_numeric_only() -> None:
    """CSV data rows pure numbers; label lives in header only.

    All paths live in a unique TemporaryDirectory under TEMP_ROOT;
    nothing preexisting is deleted and nothing is created outside
    the approved root.
    """
    TEMP_ROOT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(
            dir=str(TEMP_ROOT), prefix="host-pattern-test-") as tmpdir:
        sandbox = Path(tmpdir)
        good = sandbox / "host-pattern-stats.csv"
        rows = [stamp_event(1, idx, MODE_IDS["mixed"],
                            100 * idx, 100 * idx + 10,
                            100 * idx + 20, 100 * idx + 30)
                for idx in range(3)]
        written = write_stats_csv(good, rows)
        text = written.read_text(encoding="utf-8")
        lines = text.strip().splitlines()
        if not lines[0].startswith("#") or APP_SIDE_ONLY not in lines[0]:
            raise AssertionError("label not in header")
        if not lines[1].startswith("session_id,frame_id,mode_id,"):
            raise AssertionError("header columns")
        for line in lines[2:]:
            fields = line.split(",")
            if len(fields) != 7:
                raise AssertionError(f"row fields:{line}")
            for field in fields:
                int(field)  # every data field numeric; raises otherwise
            if fields[2] != str(MODE_IDS["mixed"]):
                raise AssertionError("mode not numeric id")
        # Overwrite guard: an existing CSV or symlink must be refused
        # AND its content must stay byte-identical (no TOCTOU clobber).
        before = good.read_bytes()
        for taken in (good, sandbox / "link.csv"):
            if taken == good:
                pass
            else:
                taken.symlink_to(good)
            try:
                write_stats_csv(taken, rows)
            except ValueError:
                pass
            else:
                raise AssertionError(f"overwrite allowed:{taken}")
            if good.read_bytes() != before:
                raise AssertionError(f"existing content changed:{taken}")
        for bad in ("C:/Windows/Temp/x.csv",
                    "C:/Users/User/Desktop/x.csv",
                    "C:/repo/x.png",
                    str(sandbox / "x.png")):
            try:
                resolve_stats_export_path(bad)
            except ValueError:
                continue
            raise AssertionError(f"export allowed:{bad}")
        # Sibling-prefix escape: .../opencode-leak/ shares a string
        # prefix with TEMP_ROOT but is NOT inside it; must be rejected
        # without creating anything there.
        sibling = TEMP_ROOT.parent / "opencode-leak" / "x.csv"
        try:
            resolve_stats_export_path(sibling)
        except ValueError:
            pass
        else:
            raise AssertionError("sibling prefix escape allowed")
        nested = sandbox / "nested" / "ok.csv"
        if resolve_stats_export_path(nested) != nested.resolve():
            raise AssertionError("nested temp path rejected")
        # Symlink escape: a link inside the sandbox pointing at an
        # already-existing outside-of-root path (TEMP_ROOT.parent)
        # must resolve outside root and be rejected; nothing outside
        # TEMP_ROOT is created or deleted.
        link = sandbox / "escape-link"
        try:
            link.symlink_to(TEMP_ROOT.parent, target_is_directory=True)
        except OSError:
            print("SKIP symlink_escape "
                  "(platform forbids symlink creation)")
        else:
            escaped = link / "x.csv"
            try:
                resolve_stats_export_path(escaped)
            except ValueError:
                pass
            else:
                raise AssertionError("symlink escape allowed")
    print("PASS export_numeric_only")


def test_controlled_gate_and_deadline() -> None:
    """Absolute deadlines never burst; late rows remain and fail the gate."""
    parser = build_parser()
    normal = build_config(parser.parse_args([]))
    assert not normal.controlled and normal.frames == 600
    controlled = build_config(parser.parse_args(["--controlled"]))
    assert controlled.controlled and controlled.frames == 150
    assert host.next_delay_ms(200_000_000, 250_000_000,
                              100_000_000) == 1
    assert host.next_delay_ms(400_000_000, 250_000_000,
                              200_000_000) == 150
    assert host.next_delay_ms(400_000_000, 450_000_000,
                              440_000_000) == 90
    events = [stamp_event(1, i, 0, i * 2 + 1, i * 2 + 2,
                          1_000_000_000 + i * 200_000_000,
                          1_010_000_000 + i * 200_000_000)
              for i in range(150)]
    assert host.workload_gate(events)["accepted"]
    late = events.copy()
    late[1] = stamp_event(1, 1, 0, 3, 4, 1_400_000_000,
                          1_410_000_000)
    rejected = host.workload_gate(late)
    assert not rejected["accepted"] and rejected["count"] == 150
    assert not host.workload_gate(events[:-1])["accepted"]
    assert not host.workload_gate(list(reversed(events)))["accepted"]


def test_controlled_synthetic_tk() -> None:
    """Precompute precedes clock start; every queued ID is submitted once."""
    class FakeClock:
        """Deterministic monotonic nanosecond clock."""

        now = 1_000_000_000

        def read(self) -> int:
            """Return strictly increasing monotonic value."""
            self.now += 1
            return self.now

    for extra_delay, accepted in ((0, True), (1_000_000, True),
                                  (150_000_000, False),
                                  (250_000_000, False)):
        clock = FakeClock()
        root = MagicMock()
        root.winfo_rootx.return_value = 500
        root.winfo_rooty.return_value = 250
        root.winfo_width.return_value = 480
        root.winfo_height.return_value = 270
        queued: list[tuple[int, object]] = []
        root.after.side_effect = lambda delay, callback: queued.append(
            (delay, callback))

        def run_queue() -> None:
            """Drive fake Tk callbacks without a real window."""
            while queued:
                delay, callback = queued.pop(0)
                clock.now += delay * 1_000_000
                if extra_delay and root.after.call_count == 4:
                    clock.now += extra_delay
                callback()

        root.mainloop.side_effect = run_queue
        root.update_idletasks.side_effect = lambda: setattr(
            clock, "now", clock.now + 10_000_000)
        tk = SimpleNamespace(Tk=lambda: root,
                             PhotoImage=lambda **kwargs: MagicMock(),
                             Label=lambda *args, **kwargs: MagicMock())
        calls: list[int] = []

        def render(width: int, height: int, frame: int,
                   *args: object) -> tuple[bytes, int, int]:
            """Return unique tiny RAM raster; mark composition ordering."""
            calls.append(frame)
            clock.now += 1_000_000
            return bytes([frame]), 1, 1

        with tempfile.TemporaryDirectory(dir=TEMP_ROOT) as directory:
            export = Path(directory) / "pattern.csv"
            argv = ["--preview", "--controlled", "--origin-x", "500",
                    "--origin-y", "250", "--export", str(export)]
            with patch.dict(sys.modules, {"tkinter": tk}), patch.object(
                    host.time, "perf_counter_ns", clock.read), patch.object(
                    host, "render_display_frame", side_effect=render), patch(
                    "sys.stdout", new_callable=StringIO), patch(
                    "sys.stderr", new_callable=StringIO) as errors:
                result = main(argv)
            assert export.with_name("pattern.workload.json").exists(), (
                result, errors.getvalue())
            meta = json.loads(export.with_name(
                "pattern.workload.json").read_text(encoding="utf-8"))
            digest = hashlib.sha256()
            for frame in range(150):
                ppm = host.buffer_to_ppm(bytes([frame]), 1, 1)
                digest.update(frame.to_bytes(4, "big"))
                digest.update(len(ppm).to_bytes(8, "big"))
                digest.update(ppm)
            assert meta["content_sha256"] == digest.hexdigest()
            assert meta["source_sha256"] == hashlib.sha256(
                Path(host.__file__).read_bytes()).hexdigest()
            assert (result == 0) is accepted
            assert meta["gate"]["accepted"] is accepted
            count = 4 if extra_delay == 250_000_000 else 150
            assert meta["gate"]["count"] == count
            assert meta["preparation_ns"] >= 150_000_000
            assert calls == list(range(150))
            assert root.after.call_count == count
            if extra_delay == 250_000_000:
                assert meta["missed_deadline_ns"] >= 200_000_000
            if extra_delay == 150_000_000:
                assert meta["gate"]["min_interval_ns"] >= 100_000_000
            assert root.after.call_args_list[-1].args[0] >= 1
            lines = export.read_text(encoding="utf-8").splitlines()
            assert len(lines) == count + 2


def test_cli_safe_args_no_gui() -> None:
    """--help/arg parsing never opens GUI; bounds validated."""
    parser = build_parser()
    args = parser.parse_args([])
    _check("cli_no_gui_default", main([]) == 0 and not args.preview)
    cfg = build_config(parser.parse_args(
        ["--mode", "detail", "--seed", "5", "--run", "9",
         "--cell", "12", "--width", "320", "--height", "180",
         "--step", "2", "--frames", "10"]))
    if cfg.mode_id != MODE_IDS["detail"] or cfg.mode_name != "detail":
        raise AssertionError("cli mode mapping")
    for extra in (["--width", "64"], ["--height", "40"],
                  ["--cell", "2"], ["--step", "9"],
                  ["--frames", "0"], ["--seed", "-1"],
                  ["--run", "70000"], ["--mode", "detail",
                                       "--width", "160",
                                       "--height", "90",
                                       "--cell", "24"],
                  ["--width", "160", "--height", "160",
                   "--cell", "12"]):
        try:
            build_config(parser.parse_args(extra))
        except ValueError:
            continue
        raise AssertionError(f"bounds accepted:{extra}")
    build_config(parser.parse_args(
        ["--width", "224", "--height", "160", "--cell", "12"]))
    for extra in (["--origin-x", "2"], ["--origin-y", "4"],
                  ["--origin-x", "-32769", "--origin-y", "0"]):
        try:
            build_config(parser.parse_args(extra))
        except ValueError:
            continue
        raise AssertionError(f"invalid placement accepted:{extra}")
    placed = build_config(parser.parse_args(
        ["--origin-x", "500", "--origin-y", "250"]))
    negative = build_config(parser.parse_args(
        ["--origin-x", "-1680", "--origin-y", "165"]))
    _check("cli_position_pair", (placed.origin_x, placed.origin_y)
           == (500, 250) and (negative.origin_x, negative.origin_y)
           == (-1680, 165) and main(["--origin-x", "1"]) == 2)
    print("PASS cli_safe_args_no_gui")


def test_position_verified_before_submit() -> None:
    """Synthetic Tk must prove mapping before the first image submit."""
    config = build_config(build_parser().parse_args(
        ["--origin-x", "500", "--origin-y", "250", "--frames", "1"]))
    root = MagicMock()
    root.winfo_rootx.return_value = 500
    root.winfo_rooty.return_value = 250
    root.winfo_width.return_value = 480
    root.winfo_height.return_value = 270
    tk = SimpleNamespace(Tk=lambda: root,
                         PhotoImage=lambda **kwargs: MagicMock(),
                         Label=lambda *args, **kwargs: MagicMock())
    with patch.dict(sys.modules, {"tkinter": tk}), patch.object(
            host, "render_display_frame") as renderer, patch(
                "sys.stdout", new_callable=StringIO) as output:
        renderer.return_value = (bytes([0]), 1, 1)
        events = host.run_preview(config)
        _check("mapping_verified", len(events) == 1 and
               output.getvalue().startswith("PLACED 500 250 480 270\n"))
        root.geometry.assert_called_once_with("480x270+500+250")
        renderer.assert_called_once()
    root.winfo_rootx.return_value = 501
    with patch.dict(sys.modules, {"tkinter": tk}), patch.object(
            host, "render_display_frame") as renderer:
        try:
            host.run_preview(config)
        except RuntimeError:
            pass
        else:
            raise AssertionError("incorrect placement accepted")
        renderer.assert_not_called()
        root.destroy.assert_called()


def test_negative_position_verified_before_submit() -> None:
    """Move the native wrapper before mapping a negative virtual origin."""
    config = build_config(build_parser().parse_args(
        ["--origin-x", "-1680", "--origin-y", "165", "--frames", "1"]))
    root = MagicMock()
    root.wm_frame.return_value = "0x1200"
    root.winfo_rootx.return_value = -1680
    root.winfo_rooty.return_value = 165
    root.winfo_width.return_value = 480
    root.winfo_height.return_value = 270
    tk = SimpleNamespace(Tk=lambda: root,
                         PhotoImage=lambda **kwargs: MagicMock(),
                         Label=lambda *args, **kwargs: MagicMock())
    user32 = MagicMock()
    user32.SetWindowPos.return_value = 1
    with patch.dict(sys.modules, {"tkinter": tk}), patch(
            "ctypes.WinDLL", return_value=user32), patch.object(
            host, "render_display_frame") as renderer, patch(
            "sys.stdout", new_callable=StringIO) as output:
        renderer.return_value = (bytes([0]), 1, 1)
        events = host.run_preview(config)
        _check("negative_mapping_verified", len(events) == 1 and
               output.getvalue().startswith("PLACED -1680 165 480 270\n"))
        root.withdraw.assert_called_once()
        root.geometry.assert_called_once_with("480x270+0+0")
        root.deiconify.assert_called_once()
        user32.SetWindowPos.assert_called_once_with(
            0x1200, None, -1680, 165, 480, 270, 0x0214)
        renderer.assert_called_once()
    root.winfo_rootx.return_value = -1679
    with patch.dict(sys.modules, {"tkinter": tk}), patch(
            "ctypes.WinDLL", return_value=user32), patch.object(
            host, "render_display_frame") as renderer:
        try:
            host.run_preview(config)
        except RuntimeError:
            pass
        else:
            raise AssertionError("incorrect negative placement accepted")
        renderer.assert_not_called()
        root.destroy.assert_called()


def test_ppm_bytes_match_grayscale_reference() -> None:
    """Keep preview raster pixels identical while avoiding Python loops."""
    sample = bytes([0, 64, 128, 255, 23, 249])
    reference = b"P6\n3 2\n255\n" + b"".join(
        bytes((value, value, value)) for value in sample)
    _check("ppm_bytes_identical", host.buffer_to_ppm(sample, 3, 2)
           == reference)


def test_upsample_matches_nearest_neighbor() -> None:
    """Match the original per-pixel algorithm on odd and edge dimensions."""
    for width, height, step in ((480, 270, 2), (7, 5, 3), (1, 1, 5),
                                (6, 8, 1)):
        cols = (width + step - 1) // step
        rows = (height + step - 1) // step
        base = bytes(i % 256 for i in range(cols * rows))
        reference = bytes(base[(y // step) * cols + x // step]
                          for y in range(height) for x in range(width))
        assert host.upsample_nearest(base, cols, rows, step, width, height) \
            == reference
    try:
        host.upsample_nearest(b"\x00", 1, 1, 1, 2, 1)
    except ValueError:
        pass
    else:
        raise AssertionError("invalid raster geometry accepted")
    _check("upsample_bytes_identical", True)


def main_suite() -> None:
    """Run all offline self-tests."""
    test_zero_max_wrap()
    test_wrong_run_rejected()
    test_one_bit_flip()
    test_replica_disagree()
    test_both_bad_unreadable()
    test_gaps_reported_not_filled()
    test_encoding_geometry()
    test_shared_renderer_moves_all_modes()
    test_displayed_markers_decode_in_ram()
    test_display_geometry_full_size()
    test_invalid_inputs_fail_closed()
    test_real_event_stamping_injectable()
    test_export_numeric_only()
    test_cli_safe_args_no_gui()
    test_position_verified_before_submit()
    test_negative_position_verified_before_submit()
    test_ppm_bytes_match_grayscale_reference()
    test_upsample_matches_nearest_neighbor()
    test_controlled_gate_and_deadline()
    test_controlled_synthetic_tk()
    print("ALL host-pattern selftests PASS (OFFLINE, RAM + Temp CSV only)")


if __name__ == "__main__":
    main_suite()
