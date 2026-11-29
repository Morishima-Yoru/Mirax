"""Developer-only deterministic 45s playback source generator and manifest.

Produces a calibrated 45s full-motion testsrc2 clip with high-contrast
ordinal/PTS overlays, thin font rows, and quality reference elements for
browser source observation.

All measurements and metadata produced by this module are
SUBMITTED-TO-COMPOSITOR media pipeline diagnostics only: they represent
browser/media source timings and NEVER actual screen display, panel scanout,
Miracast WFD virtual display capture, H.264 encode, or network transmission.
"""

from __future__ import annotations

import argparse
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime, timezone
from fractions import Fraction
import hashlib
import json
import math
from pathlib import Path
import shutil
import subprocess
import sys
from typing import Final


TEMP_ROOT: Final[Path] = Path("C:/Users/User/AppData/Local/Temp/opencode")
WORKLOAD_DURATION_SEC: Final[int] = 45
DEFAULT_CRF: Final[int] = 14
DEFAULT_GOP: Final[int] = 30
STILL_TIMESTAMPS: Final[tuple[float, ...]] = (0.0, 10.0, 25.0, 40.0)

BOUNDARY_LABEL: Final[str] = (
    "DEVELOPER_ONLY submitted-to-compositor playback source workload; "
    "NOT actual screen, panel scanout, WFD encode, or Wi-Fi scanout truth"
)
DISCLAIMER: Final[str] = (
    "All frame timestamps and counts record browser/compositor submission. "
    "Missing callback gaps are not video frame drops unless "
    "droppedVideoFrames increments. Frame progression and callback cadence "
    "are reported separately. Does NOT claim or represent physical panel "
    "refresh, panel scanout, or display timing."
)


@dataclass(frozen=True)
class GenerationPlan:
    """Immutable plan for generating deterministic playback source assets."""

    width: int
    height: int
    fps_num: int
    fps_den: int
    duration_sec: int
    target_frames: int
    ffmpeg_args: list[str]
    ffprobe_args: list[str]
    still_commands: list[tuple[float, list[str]]]
    run_dir: Path
    font_copy_path: Path
    video_output_path: Path
    manifest_output_path: Path


def parse_rational_fps(fps_str: str) -> tuple[int, int]:
    """Parse a rational or decimal FPS string into exact numerator/denominator.

    Args:
        fps_str: FPS string, e.g. '60/1', '60000/1001', '30', '29.97'.

    Returns:
        Tuple of (numerator, denominator) as exact positive integers.

    Raises:
        ValueError: If fps_str is not a valid positive rational number.
    """
    try:
        frac = Fraction(fps_str)
    except Exception as exc:
        raise ValueError(f"invalid rational FPS '{fps_str}': {exc}") from exc

    if frac.numerator <= 0 or frac.denominator <= 0:
        raise ValueError(f"rational FPS must be positive, got {frac}")

    return (frac.numerator, frac.denominator)


def calculate_total_frames(fps_num: int, fps_den: int) -> int:
    """Calculate exact total frame count as floor(45 * rational fps).

    Args:
        fps_num: Rational FPS numerator.
        fps_den: Rational FPS denominator.

    Returns:
        Exact floor integer frame count.
    """
    return (WORKLOAD_DURATION_SEC * fps_num) // fps_den


def resolve_and_validate_run_dir(candidate: Path | None = None) -> Path:
    """Validate or create an output directory strictly under TEMP_ROOT.

    Args:
        candidate: Optional explicit target directory path.

    Returns:
        Resolved Path under TEMP_ROOT.

    Raises:
        ValueError: If candidate is outside TEMP_ROOT.
        FileExistsError: If candidate already exists (prevents overwrite).
    """
    root = TEMP_ROOT.resolve()
    if candidate is None:
        now_str = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
        candidate = root / f"playback_source_{now_str}"

    resolved = candidate.resolve()
    if not resolved.is_relative_to(root):
        raise ValueError(
            f"output run dir '{resolved}' must resolve under approved temp "
            f"root '{root}'"
        )
    if resolved.exists():
        raise FileExistsError(
            f"output run dir '{resolved}' already exists; will not overwrite "
            "existing evidence"
        )

    return resolved


def build_filter_graph(
    width: int,
    height: int,
    fps_num: int,
    fps_den: int,
    font_filename: str = "font.ttf",
) -> str:
    """Construct FFmpeg filtergraph with motion, ordinals, and text rows.

    Uses expansion=normal only on the dynamic ordinal/PTS row. Static rows
    use expansion=none and exact matching pixel fontsizes (24, 16, 12) to
    prevent stray character expansion warnings (e.g. bare '%').

    Args:
        width: Video frame width in pixels.
        height: Video frame height in pixels.
        fps_num: Rational FPS numerator.
        fps_den: Rational FPS denominator.
        font_filename: Relative font filename in run directory.

    Returns:
        Complete FFmpeg -vf filtergraph string.
    """
    box_w = min(width, 760)
    box_h = 135

    fs_title = 28
    y_title = 14
    y_sub = y_title + fs_title + 8
    y_row1 = y_sub + 24 + 8
    y_row2 = y_row1 + 16 + 8

    filters = [
        f"testsrc2=size={width}x{height}:rate={fps_num}/{fps_den}:"
        f"duration={WORKLOAD_DURATION_SEC}",
        f"drawbox=x=0:y=0:w={box_w}:h={box_h}:color=black@0.85:t=fill",
        (
            f"drawtext=fontfile='{font_filename}':"
            "text='MIRAX FRM %{n} PTS %{pts\\:hms}':"
            f"x=16:y={y_title}:fontsize={fs_title}:fontcolor=white:"
            "expansion=normal"
        ),
        (
            f"drawtext=fontfile='{font_filename}':"
            "text='REF 24PX CONTRAST CHECK 0123456789':"
            f"x=16:y={y_sub}:fontsize=24:fontcolor=yellow:expansion=none"
        ),
        (
            f"drawtext=fontfile='{font_filename}':"
            "text='REF 16PX Thin/Quality Reference "
            "abcdefghijklmnopqrstuvwxyz':"
            f"x=16:y={y_row1}:fontsize=16:fontcolor=cyan:expansion=none"
        ),
        (
            f"drawtext=fontfile='{font_filename}':"
            "text='REF 12PX Visual Font Line 1234567890 !@#$%^&*()_+':"
            f"x=16:y={y_row2}:fontsize=12:fontcolor=white:expansion=none"
        ),
    ]
    return ",".join(filters)


def build_generation_plan(
    width: int,
    height: int,
    fps_num: int,
    fps_den: int,
    ffmpeg_path: Path,
    ffprobe_path: Path,
    font_path: Path,
    run_dir: Path,
) -> GenerationPlan:
    """Build complete deterministic execution plan and command argument lists.

    Args:
        width: Video frame width.
        height: Video frame height.
        fps_num: Rational FPS numerator.
        fps_den: Rational FPS denominator.
        ffmpeg_path: Path to FFmpeg executable.
        ffprobe_path: Path to FFprobe executable.
        font_path: Path to source TrueType font.
        run_dir: Target output directory.

    Returns:
        GenerationPlan instance containing all argument vectors and paths.
    """
    total_frames = calculate_total_frames(fps_num, fps_den)
    filter_graph = build_filter_graph(
        width, height, fps_num, fps_den, "font.ttf"
    )

    video_name = "workload_v1.mp4"
    ffmpeg_args = [
        str(ffmpeg_path),
        "-y",
        "-f",
        "lavfi",
        "-i",
        filter_graph,
        "-fps_mode",
        "passthrough",
        "-frames:v",
        str(total_frames),
        "-c:v",
        "libx264",
        "-pix_fmt",
        "yuv420p",
        "-crf",
        str(DEFAULT_CRF),
        "-g",
        str(DEFAULT_GOP),
        "-bf",
        "0",
        "-movflags",
        "+faststart",
        video_name,
    ]

    ffprobe_args = [
        str(ffprobe_path),
        "-v",
        "error",
        "-select_streams",
        "v:0",
        "-show_frames",
        "-show_entries",
        "frame=pts_time",
        "-of",
        "json",
        video_name,
    ]

    still_commands: list[tuple[float, list[str]]] = []
    for ts in STILL_TIMESTAMPS:
        still_filename = f"ref_still_{int(ts):02d}s.png"
        cmd = [
            str(ffmpeg_path),
            "-y",
            "-ss",
            f"{ts:.2f}",
            "-i",
            video_name,
            "-frames:v",
            "1",
            still_filename,
        ]
        still_commands.append((ts, cmd))

    return GenerationPlan(
        width=width,
        height=height,
        fps_num=fps_num,
        fps_den=fps_den,
        duration_sec=WORKLOAD_DURATION_SEC,
        target_frames=total_frames,
        ffmpeg_args=ffmpeg_args,
        ffprobe_args=ffprobe_args,
        still_commands=still_commands,
        run_dir=run_dir,
        font_copy_path=run_dir / "font.ttf",
        video_output_path=run_dir / video_name,
        manifest_output_path=run_dir / "playback_manifest.json",
    )


def parse_pts_inventory(raw_json: str) -> list[dict[str, int | float]]:
    """Parse ffprobe frame PTS json output and enforce strict monotonicity.

    Fails closed on empty, non-finite (NaN/inf), duplicate, or non-monotonic
    timestamps.

    Args:
        raw_json: Raw stdout string from ffprobe JSON query.

    Returns:
        List of dictionaries with ordinal and pts_time.

    Raises:
        ValueError: If inventory is empty, non-finite, or non-strict.
    """
    try:
        data = json.loads(raw_json)
    except json.JSONDecodeError as exc:
        raise ValueError(f"failed to parse ffprobe json: {exc}") from exc

    frames = data.get("frames", [])
    if not frames:
        raise ValueError("empty PTS inventory: no frames found")

    inventory: list[dict[str, int | float]] = []
    prev_pts: float | None = None

    for idx, frame in enumerate(frames):
        pts_str = frame.get("pts_time")
        if pts_str is None:
            raise ValueError(f"frame {idx} missing pts_time")
        try:
            pts = float(pts_str)
        except ValueError as exc:
            raise ValueError(
                f"frame {idx} invalid pts_time '{pts_str}': {exc}"
            ) from exc

        if not math.isfinite(pts):
            raise ValueError(f"frame {idx} has non-finite PTS: {pts}")

        if prev_pts is not None and pts <= prev_pts:
            raise ValueError(
                f"non-strictly-monotonic or duplicate PTS at ordinal {idx}: "
                f"{pts} <= prev {prev_pts}"
            )
        prev_pts = pts
        inventory.append({"ordinal": idx, "pts_time": pts})

    return inventory


def compute_sha256(path: Path) -> str:
    """Compute hex SHA-256 digest of a local file.

    Args:
        path: Path to the target file.

    Returns:
        Hex-encoded SHA-256 digest.
    """
    hasher = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(65536):
            hasher.update(chunk)
    return hasher.hexdigest()


def build_manifest(
    width: int,
    height: int,
    fps_num: int,
    fps_den: int,
    ffmpeg_path: str,
    ffprobe_path: str,
    font_path: str,
    font_sha256: str,
    video_sha256: str,
    video_bytes: int,
    pts_inventory: list[dict[str, int | float]],
    reference_stills: list[dict[str, float | str]],
) -> dict[str, object]:
    """Construct complete manifest dictionary conforming to bench standards.

    Fails closed on frame count mismatch between expected and actual frames.

    Args:
        width: Video width.
        height: Video height.
        fps_num: FPS numerator.
        fps_den: FPS denominator.
        ffmpeg_path: FFmpeg binary path.
        ffprobe_path: FFprobe binary path.
        font_path: Pinned source font path.
        font_sha256: Hash of copied font.
        video_sha256: Hash of generated MP4.
        video_bytes: File size of generated MP4 in bytes.
        pts_inventory: Frame PTS inventory list.
        reference_stills: Extracted reference still images metadata.

    Returns:
        Structured manifest dictionary.

    Raises:
        ValueError: If actual_frame_count != target_frames.
    """
    target_frames = calculate_total_frames(fps_num, fps_den)
    actual_frames = len(pts_inventory)
    if actual_frames != target_frames:
        raise ValueError(
            f"frame count mismatch: expected exactly {target_frames} frames "
            f"for {WORKLOAD_DURATION_SEC}s, got {actual_frames}"
        )

    return {
        "schema_version": 1,
        "boundary_label": BOUNDARY_LABEL,
        "disclaimer": DISCLAIMER,
        "generator": "playback_source.py",
        "created_utc": datetime.now(timezone.utc).isoformat(),
        "parameters": {
            "width": width,
            "height": height,
            "fps_num": fps_num,
            "fps_den": fps_den,
            "fps_rational": f"{fps_num}/{fps_den}",
            "duration_sec": WORKLOAD_DURATION_SEC,
            "target_frames": target_frames,
            "crf": DEFAULT_CRF,
            "gop": DEFAULT_GOP,
            "ffmpeg_path": ffmpeg_path,
            "ffprobe_path": ffprobe_path,
            "pinned_font_path": font_path,
        },
        "artifacts": {
            "video_filename": "workload_v1.mp4",
            "video_sha256": video_sha256,
            "video_bytes": video_bytes,
            "font_filename": "font.ttf",
            "font_sha256": font_sha256,
            "reference_stills": reference_stills,
        },
        "pts_inventory": pts_inventory,
        "verification": {
            "actual_frame_count": actual_frames,
            "frame_count_matches": True,
            "strict_monotonic_pts": True,
        },
    }


def validate_cli_args(
    width: int,
    height: int,
    fps_str: str,
    font_path: Path,
    ffmpeg_path: Path,
    ffprobe_path: Path,
) -> tuple[int, int]:
    """Validate all CLI arguments before execution.

    Args:
        width: Video width.
        height: Video height.
        fps_str: FPS string representation.
        font_path: Path to pinned font file.
        ffmpeg_path: Path to FFmpeg executable.
        ffprobe_path: Path to FFprobe executable.

    Returns:
        Validated (fps_num, fps_den).

    Raises:
        ValueError: If any parameter is invalid.
        FileNotFoundError: If any required binary or font file is missing.
    """
    if width <= 0 or height <= 0:
        raise ValueError(
            f"width and height must be positive, got {width}x{height}"
        )
    if not (160 <= width <= 3840 and 90 <= height <= 2160):
        raise ValueError(
            f"dimensions out of supported range: {width}x{height}"
        )

    fps_num, fps_den = parse_rational_fps(fps_str)

    if not font_path.is_file():
        raise FileNotFoundError(f"pinned font file not found: {font_path}")
    if not ffmpeg_path.is_file():
        raise FileNotFoundError(f"ffmpeg executable not found: {ffmpeg_path}")
    if not ffprobe_path.is_file():
        raise FileNotFoundError(
            f"ffprobe executable not found: {ffprobe_path}"
        )

    return (fps_num, fps_den)


def execute_generation(
    plan: GenerationPlan,
    font_src: Path,
) -> dict[str, object]:
    """Execute asset generation on target hardware.

    Args:
        plan: Prepared GenerationPlan.
        font_src: Original pinned source font file.

    Returns:
        Structured manifest dictionary.

    Raises:
        RuntimeError: If FFmpeg or FFprobe execution fails.
        ValueError: If frame count or PTS inventory validation fails.
    """
    plan.run_dir.mkdir(parents=True, exist_ok=False)

    # 1. Copy font to avoid Windows filter colon escaping
    shutil.copy2(font_src, plan.font_copy_path)
    font_hash = compute_sha256(plan.font_copy_path)

    # Save relative filter script for inspection and provenance
    (plan.run_dir / "filter_graph.txt").write_text(
        plan.ffmpeg_args[5], encoding="utf-8"
    )

    # 2. Render MP4
    res_ffmpeg = subprocess.run(
        plan.ffmpeg_args,
        cwd=plan.run_dir,
        capture_output=True,
        text=True,
    )
    if res_ffmpeg.returncode != 0:
        raise RuntimeError(
            f"FFmpeg render failed (exit {res_ffmpeg.returncode}):\n"
            f"{res_ffmpeg.stderr}"
        )

    video_hash = compute_sha256(plan.video_output_path)
    video_bytes = plan.video_output_path.stat().st_size

    # 3. Probe PTS inventory (fails closed on non-strict or empty PTS)
    res_ffprobe = subprocess.run(
        plan.ffprobe_args,
        cwd=plan.run_dir,
        capture_output=True,
        text=True,
    )
    if res_ffprobe.returncode != 0:
        raise RuntimeError(
            f"FFprobe inspection failed (exit {res_ffprobe.returncode}):\n"
            f"{res_ffprobe.stderr}"
        )
    pts_inventory = parse_pts_inventory(res_ffprobe.stdout)

    # 4. Extract reference stills
    reference_stills: list[dict[str, float | str]] = []
    for ts, cmd in plan.still_commands:
        res_still = subprocess.run(
            cmd,
            cwd=plan.run_dir,
            capture_output=True,
            text=True,
        )
        if res_still.returncode != 0:
            raise RuntimeError(
                f"Reference still extraction at {ts}s failed:\n"
                f"{res_still.stderr}"
            )
        still_filename = cmd[-1]
        still_path = plan.run_dir / still_filename
        still_hash = compute_sha256(still_path)
        reference_stills.append({
            "time_sec": ts,
            "filename": still_filename,
            "sha256": still_hash,
        })

    # 5. Build and write manifest (fails closed if frame count != target)
    manifest = build_manifest(
        width=plan.width,
        height=plan.height,
        fps_num=plan.fps_num,
        fps_den=plan.fps_den,
        ffmpeg_path=plan.ffmpeg_args[0],
        ffprobe_path=plan.ffprobe_args[0],
        font_path=str(font_src),
        font_sha256=font_hash,
        video_sha256=video_hash,
        video_bytes=video_bytes,
        pts_inventory=pts_inventory,
        reference_stills=reference_stills,
    )

    plan.manifest_output_path.write_text(
        json.dumps(manifest, indent=2),
        encoding="utf-8",
    )
    return manifest


def build_parser() -> argparse.ArgumentParser:
    """Build CLI argument parser for playback source generation."""
    parser = argparse.ArgumentParser(
        description="Generate deterministic 45s playback source workload."
    )
    parser.add_argument(
        "--width",
        type=int,
        required=True,
        help="Negotiated display width in pixels (e.g. 1920)",
    )
    parser.add_argument(
        "--height",
        type=int,
        required=True,
        help="Negotiated display height in pixels (e.g. 1080)",
    )
    parser.add_argument(
        "--fps",
        type=str,
        required=True,
        help="Negotiated rational FPS (e.g. '60/1', '60000/1001', '30')",
    )
    parser.add_argument(
        "--font",
        type=Path,
        required=True,
        help="Pinned TrueType font file path (e.g. font.ttf)",
    )
    parser.add_argument(
        "--ffmpeg",
        type=Path,
        required=True,
        help="Path to ffmpeg executable",
    )
    parser.add_argument(
        "--ffprobe",
        type=Path,
        required=True,
        help="Path to ffprobe executable",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=None,
        help="Explicit new output dir under approved temp root",
    )
    parser.add_argument(
        "--plan-only",
        action="store_true",
        help="Validate parameters and output generation plan without FFmpeg",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    """CLI entry point.

    Args:
        argv: Command line arguments.

    Returns:
        Integer exit code (0 for success).
    """
    parser = build_parser()
    args = parser.parse_args(argv)

    try:
        fps_num, fps_den = validate_cli_args(
            width=args.width,
            height=args.height,
            fps_str=args.fps,
            font_path=args.font,
            ffmpeg_path=args.ffmpeg,
            ffprobe_path=args.ffprobe,
        )
        run_dir = resolve_and_validate_run_dir(args.out_dir)
        plan = build_generation_plan(
            width=args.width,
            height=args.height,
            fps_num=fps_num,
            fps_den=fps_den,
            ffmpeg_path=args.ffmpeg,
            ffprobe_path=args.ffprobe,
            font_path=args.font,
            run_dir=run_dir,
        )
    except Exception as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    if args.plan_only:
        plan_summary = {
            "boundary_label": BOUNDARY_LABEL,
            "status": "planned",
            "run_dir": str(plan.run_dir),
            "target_frames": plan.target_frames,
            "duration_sec": plan.duration_sec,
            "ffmpeg_command": " ".join(plan.ffmpeg_args),
            "ffprobe_command": " ".join(plan.ffprobe_args),
            "still_count": len(plan.still_commands),
        }
        print(json.dumps(plan_summary, indent=2))
        return 0

    try:
        manifest = execute_generation(plan, args.font)
        print(f"Generated workload manifest in {plan.run_dir}:")
        print(json.dumps(manifest["verification"], indent=2))
        return 0
    except Exception as exc:
        print(f"execution error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
