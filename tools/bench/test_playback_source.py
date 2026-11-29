"""Tests for developer-only playback source generator and observer affordance.

Validates CLI input constraints, deterministic recipe generation, PTS manifest
parsing, approved temp output isolation, and observer HTML/JS contract.
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import subprocess
import sys

import pytest

# Ensure bench tools can be imported.
sys.path.insert(0, str(Path(__file__).resolve().parent))

import playback_source as ps  # noqa: E402


def test_parse_rational_fps_preserves_exact() -> None:
    """Rational FPS strings must parse into exact integer tuple."""
    assert ps.parse_rational_fps("60/1") == (60, 1)
    assert ps.parse_rational_fps("30") == (30, 1)
    assert ps.parse_rational_fps("60000/1001") == (60000, 1001)
    assert ps.parse_rational_fps("29.97") == (2997, 100)
    # Exact large denominator must be preserved, not approximated
    assert ps.parse_rational_fps("12345/6789") == (4115, 2263)

    with pytest.raises(ValueError, match="positive"):
        ps.parse_rational_fps("0")
    with pytest.raises(ValueError, match="positive"):
        ps.parse_rational_fps("-30/1")
    with pytest.raises(ValueError, match="invalid"):
        ps.parse_rational_fps("abc")


def test_calculate_total_frames() -> None:
    """Frame count must strictly follow floor(45s * rational fps)."""
    assert ps.calculate_total_frames(60, 1) == 2700
    assert ps.calculate_total_frames(30, 1) == 1350
    assert ps.calculate_total_frames(60000, 1001) == 2697


def test_resolve_and_validate_run_dir_rejects_escape() -> None:
    """Output directory must resolve under TEMP_ROOT and not pre-exist."""
    outside = ps.TEMP_ROOT.resolve().parent / "unapproved_outside"
    with pytest.raises(ValueError, match="approved temp root"):
        ps.resolve_and_validate_run_dir(outside)

    target = ps.TEMP_ROOT / "test_collision_prevented_dir"
    target.mkdir(parents=True, exist_ok=True)
    try:
        with pytest.raises(FileExistsError, match="already exists"):
            ps.resolve_and_validate_run_dir(target)
    finally:
        target.rmdir()


def test_build_generation_plan_recipe() -> None:
    """Deterministic ffmpeg recipe must freeze testsrc2, font, crf, flags."""
    ffmpeg = Path("C:/dummy/ffmpeg.exe")
    ffprobe = Path("C:/dummy/ffprobe.exe")
    font = Path("C:/dummy/font.ttf")
    run_dir = ps.TEMP_ROOT / "test_plan_dir"

    plan = ps.build_generation_plan(
        width=1920,
        height=1080,
        fps_num=60,
        fps_den=1,
        ffmpeg_path=ffmpeg,
        ffprobe_path=ffprobe,
        font_path=font,
        run_dir=run_dir,
    )

    assert plan.target_frames == 2700
    assert plan.duration_sec == ps.WORKLOAD_DURATION_SEC
    filter_arg = plan.ffmpeg_args[5]
    assert "testsrc2=size=1920x1080:rate=60/1" in filter_arg
    assert "drawbox=" in filter_arg
    assert "drawtext=" in filter_arg
    assert "fontfile='font.ttf'" in filter_arg
    assert "MIRAX FRM %{n}" in filter_arg
    assert "expansion=normal" in filter_arg
    # Static rows must use expansion=none and matching fontsizes
    assert "expansion=none" in filter_arg
    assert "fontsize=24" in filter_arg
    assert "fontsize=16" in filter_arg
    assert "fontsize=12" in filter_arg

    # Inventory and encoding flags
    assert "-fps_mode" in plan.ffmpeg_args
    assert "passthrough" in plan.ffmpeg_args
    assert "-c:v" in plan.ffmpeg_args
    assert "libx264" in plan.ffmpeg_args
    assert "-crf" in plan.ffmpeg_args
    assert "14" in plan.ffmpeg_args
    assert "-bf" in plan.ffmpeg_args
    assert "0" in plan.ffmpeg_args
    assert "+faststart" in plan.ffmpeg_args

    assert plan.ffprobe_args[0] == str(ffprobe)
    assert "-show_entries" in plan.ffprobe_args
    assert len(plan.still_commands) == 4


def test_parse_pts_inventory_fail_closed() -> None:
    """Inventory parser must fail closed on bad PTS data."""
    sample_json = {
        "frames": [
            {"pts_time": "0.000000"},
            {"pts_time": "0.016667"},
            {"pts_time": "0.033333"},
        ]
    }
    inventory = ps.parse_pts_inventory(json.dumps(sample_json))
    assert len(inventory) == 3
    assert inventory[0] == {"ordinal": 0, "pts_time": 0.0}

    # 1. Empty inventory must be rejected
    with pytest.raises(ValueError, match="empty PTS inventory"):
        ps.parse_pts_inventory(json.dumps({"frames": []}))

    # 2. Duplicate PTS must be rejected (must be strictly increasing)
    dup_json = {
        "frames": [
            {"pts_time": "0.016667"},
            {"pts_time": "0.016667"},
        ]
    }
    with pytest.raises(
        ValueError, match="non-strictly-monotonic or duplicate"
    ):
        ps.parse_pts_inventory(json.dumps(dup_json))

    # 3. Non-finite PTS (NaN or Inf) must be rejected
    nan_json = {"frames": [{"pts_time": "NaN"}]}
    with pytest.raises(ValueError, match="non-finite PTS"):
        ps.parse_pts_inventory(json.dumps(nan_json))

    inf_json = {"frames": [{"pts_time": "Infinity"}]}
    with pytest.raises(ValueError, match="non-finite PTS"):
        ps.parse_pts_inventory(json.dumps(inf_json))

    # 4. Backwards PTS must be rejected
    bad_json = {
        "frames": [
            {"pts_time": "0.050000"},
            {"pts_time": "0.010000"},
        ]
    }
    with pytest.raises(
        ValueError, match="non-strictly-monotonic or duplicate"
    ):
        ps.parse_pts_inventory(json.dumps(bad_json))


def test_manifest_structure_and_frame_count_validation() -> None:
    """Manifest builder must enforce exact frame match and verification."""
    # Successful match: 45s * 30fps = 1350 frames
    mock_1350 = [
        {"ordinal": i, "pts_time": i * 0.033333} for i in range(1350)
    ]
    manifest = ps.build_manifest(
        width=1280,
        height=720,
        fps_num=30,
        fps_den=1,
        ffmpeg_path="ffmpeg",
        ffprobe_path="ffprobe",
        font_path="C:/Windows/Fonts/arial.ttf",
        font_sha256="abc123font",
        video_sha256="def456video",
        video_bytes=1048576,
        pts_inventory=mock_1350,
        reference_stills=[{
            "time_sec": 10.0,
            "filename": "ref_10s.png",
            "sha256": "789",
        }],
    )

    assert "DEVELOPER_ONLY" in manifest["boundary_label"]
    assert "submitted-to-compositor" in manifest["boundary_label"]
    assert "panel scanout" in manifest["boundary_label"]
    assert manifest["parameters"]["target_frames"] == 1350
    assert manifest["verification"]["actual_frame_count"] == 1350
    assert manifest["verification"]["frame_count_matches"] is True

    # Frame count mismatch must fail closed (raise ValueError)
    with pytest.raises(ValueError, match="frame count mismatch"):
        ps.build_manifest(
            width=1280,
            height=720,
            fps_num=30,
            fps_den=1,
            ffmpeg_path="ffmpeg",
            ffprobe_path="ffprobe",
            font_path="C:/Windows/Fonts/arial.ttf",
            font_sha256="abc123font",
            video_sha256="def456video",
            video_bytes=1048576,
            pts_inventory=[{"ordinal": 0, "pts_time": 0.0}],
            reference_stills=[],
        )


def test_cli_parser_validation(tmp_path: Path) -> None:
    """CLI parser must enforce valid geometry, positive fps, and paths."""
    font_file = tmp_path / "testfont.ttf"
    font_file.write_bytes(b"dummy font content")

    ffmpeg_file = tmp_path / "ffmpeg.exe"
    ffmpeg_file.write_bytes(b"dummy exe")

    ffprobe_file = tmp_path / "ffprobe.exe"
    ffprobe_file.write_bytes(b"dummy exe")

    parser = ps.build_parser()
    args = parser.parse_args([
        "--width", "1280",
        "--height", "720",
        "--fps", "60/1",
        "--font", str(font_file),
        "--ffmpeg", str(ffmpeg_file),
        "--ffprobe", str(ffprobe_file),
        "--plan-only",
    ])
    assert args.width == 1280
    assert args.height == 720
    assert args.plan_only is True

    with pytest.raises(ValueError, match="width"):
        ps.validate_cli_args(
            width=0,
            height=720,
            fps_str="60",
            font_path=font_file,
            ffmpeg_path=ffmpeg_file,
            ffprobe_path=ffprobe_file,
        )


def test_observer_html_no_dynamic_hud() -> None:
    """Observer HTML must not have per-frame dynamic HUD elements."""
    html_path = Path(__file__).resolve().parent / "playback_observer.html"
    content = html_path.read_text(encoding="utf-8")
    assert "hud-status" not in content, "Per-frame HUD status DOM removed"
    assert "updateHud" not in content, "Per-frame updateHud function removed"
    assert "boundary-notice" in content, "Static boundary notice preserved"


def test_observer_admissibility_and_no_invented_zero() -> None:
    """Observer must expose complete/admissible and reject missing quality."""
    html_path = Path(__file__).resolve().parent / "playback_observer.html"
    node_test_script = """
    const fs = require('fs');
    const html = fs.readFileSync(process.argv[1], 'utf8');
    const js = html.match(/<script>([\\s\\S]*?)<\\/script>/i)[1];

    let rVFC_cb = null;
    let visibility = 'visible';
    let qualityEnabled = true;

    const mockVideo = {
      videoWidth: 1920,
      videoHeight: 1080,
      clientWidth: 960,
      clientHeight: 540,
      ended: false,
      paused: true,
      error: null,
      play: async function() {
        this.paused = false;
        return Promise.resolve();
      },
      requestVideoFrameCallback: function(cb) { rVFC_cb = cb; return 1; },
      getVideoPlaybackQuality: function() {
        if (!qualityEnabled) return null;
        return {
          totalVideoFrames: 10,
          droppedVideoFrames: 0,
          corruptedVideoFrames: 0
        };
      },
      addEventListener: function(event, handler) {}
    };

    const window = {
      location: { search: '?src=test.mp4' },
      addEventListener: function() {}
    };
    const document = {
      getElementById: function(id) { return mockVideo; },
      addEventListener: function() {},
      get visibilityState() { return visibility; },
      hidden: false
    };
    const performance = { now: function() { return 1000.0; } };

    const fn = new Function('window', 'document', 'performance', js);
    fn(window, document, performance);

    const observer = window.__playbackObserver;

    // 1. In-progress check: complete=false, admissible=false, status="running"
    observer.start();
    const inProgress = observer.snapshot();
    if (inProgress.complete !== false) {
      console.error('Expected complete=false during playback');
      process.exit(1);
    }
    if (inProgress.admissible !== false) {
      console.error('Expected admissible=false during in-progress run');
      process.exit(2);
    }
    if (inProgress.status !== 'running') {
      console.error('Expected status=running during in-progress run');
      process.exit(3);
    }

    // 2. Simulate 1 callback and ended -> complete=true, admissible=true
    if (rVFC_cb) {
      rVFC_cb(1016.6, {
        presentationTime: 1016.6,
        expectedDisplayTime: 1033.3,
        presentedFrames: 1,
        mediaTime: 0.01666,
        width: 1920,
        height: 1080
      });
    }
    mockVideo.ended = true;
    const completed = observer.snapshot();
    if (completed.complete !== true) {
      console.error('Expected complete=true after ended');
      process.exit(4);
    }
    if (completed.admissible !== true) {
      console.error('Expected admissible=true for clean run');
      process.exit(5);
    }
    if (completed.status !== 'completed') {
      console.error('Expected status=completed, got: ' + completed.status);
      process.exit(6);
    }

    // 3. Unavailable quality check: quality_initial must be null
    qualityEnabled = false;
    delete mockVideo.getVideoPlaybackQuality;
    observer.start();
    const noQualitySnap = observer.snapshot();
    if (noQualitySnap.quality_initial !== null) {
      console.error('Unavailable quality must be null, not invented zeros');
      process.exit(7);
    }

    // Mark ended without quality -> admission must reject
    mockVideo.ended = true;
    const admittedWithoutQuality = observer.snapshot();
    if (admittedWithoutQuality.admissible !== false) {
      console.error('Expected admission rejection when quality unavailable');
      process.exit(8);
    }
    if (!admittedWithoutQuality.rejection_reasons.includes(
          'quality_metrics_unavailable')) {
      console.error('Expected quality_metrics_unavailable rejection reason');
      process.exit(9);
    }

    console.log('Admissibility and quality contracts passed');
    """

    res = subprocess.run(
        ["node", "-e", node_test_script, str(html_path)],
        capture_output=True,
        text=True,
    )
    assert res.returncode == 0, (
        f"Node contract test failed: {res.stderr}\n{res.stdout}"
    )
    assert "Admissibility and quality contracts passed" in res.stdout


def test_cli_main_plan_only(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    """CLI with --plan-only must output formatted plan json and exit 0."""
    font = tmp_path / "font.ttf"
    font.write_bytes(b"dummy font data")
    ffmpeg = tmp_path / "ffmpeg.exe"
    ffmpeg.write_bytes(b"dummy ffmpeg")
    ffprobe = tmp_path / "ffprobe.exe"
    ffprobe.write_bytes(b"dummy ffprobe")

    exit_code = ps.main([
        "--width", "1920",
        "--height", "1080",
        "--fps", "60/1",
        "--font", str(font),
        "--ffmpeg", str(ffmpeg),
        "--ffprobe", str(ffprobe),
        "--plan-only",
    ])
    assert exit_code == 0
    captured = capsys.readouterr()
    plan_out = json.loads(captured.out)
    assert plan_out["status"] == "planned"
    assert plan_out["target_frames"] == 2700
    assert "testsrc2=size=1920x1080" in plan_out["ffmpeg_command"]
    assert "MIRAX FRM %{n}" in plan_out["ffmpeg_command"]


def test_compute_sha256(tmp_path: Path) -> None:
    """File SHA-256 calculation must match standard hashlib digest."""
    test_file = tmp_path / "sample.bin"
    test_file.write_bytes(b"Mirax Deterministic Benchmark Workload 2026")
    expected = hashlib.sha256(
        b"Mirax Deterministic Benchmark Workload 2026"
    ).hexdigest()
    assert ps.compute_sha256(test_file) == expected
