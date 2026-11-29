"""Developer-only Windows motion pattern with redundant visible frame ID.

Offline model only. Self-tests never show GUI and perform no Win+K,
adb, device, capture, or display change.

All compose/submit timestamps in this module are APP_SIDE_ONLY:
they record app callback timing and never represent Win+K encode,
transmit, or panel timing. An independent render callback or timer
does not prove encoded FPS.

Preview renders real per-pixel x/y-dependent motion through the
shared pure renderer (:func:`render_frame`) that offline tests use.
No image files are written; raster stays in RAM (PhotoImage input
is built in memory). Use ``--preview`` to open the window manually;
``--help`` never opens GUI.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import sys
import time
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import Final


RUN_BITS: Final[int] = 16
FRAME_BITS: Final[int] = 24
CRC_BITS: Final[int] = 16
SYNC_BITS: Final[int] = 8
TOTAL_BITS: Final[int] = 64
GRID_SIDE: Final[int] = 8
MIN_CELL_PX: Final[int] = 12
MARKER_PX: Final[int] = GRID_SIDE * MIN_CELL_PX
FRAME_MASK: Final[int] = 0xFFFFFF
RUN_MASK: Final[int] = 0xFFFF
SYNC_BYTE: Final[int] = 0xAA
MARGIN_PX: Final[int] = 16

MOTION_MIXED: Final[str] = "mixed"
MOTION_DETAIL: Final[str] = "detail"
MOTION_STRESS: Final[str] = "stress"
MOTION_MODES: Final[tuple[str, ...]] = (
    MOTION_MIXED,
    MOTION_DETAIL,
    MOTION_STRESS,
)
MODE_IDS: Final[dict[str, int]] = {
    MOTION_MIXED: 0,
    MOTION_DETAIL: 1,
    MOTION_STRESS: 2,
}

TEMP_ROOT: Final[Path] = Path(
    "C:/Users/User/AppData/Local/Temp/opencode")
CONTROLLED_FRAMES: Final[int] = 150
CONTROLLED_PACE_NS: Final[int] = 200_000_000

APP_SIDE_ONLY: Final[str] = (
    "APP_SIDE_ONLY: app callback timing only; "
    "not Win+K encode/transmit/panel")

MAX_RASTER_PIXELS: Final[int] = 129600
MAX_PREVIEW_WIDTH: Final[int] = 960
MAX_PREVIEW_HEIGHT: Final[int] = 540
MAX_PREVIEW_FRAMES: Final[int] = 3600


def crc16_ccitt(data: bytes) -> int:
    """Compute CRC16-CCITT (poly 0x1021, init 0xFFFF).

    Args:
        data: Input bytes.

    Returns:
        16-bit CRC value.
    """
    crc = 0xFFFF
    for byte in data:
        crc ^= byte << 8
        for _ in range(8):
            if crc & 0x8000:
                crc = ((crc << 1) ^ 0x1021) & 0xFFFF
            else:
                crc = (crc << 1) & 0xFFFF
    return crc


def payload_bytes(run_id: int, frame_id: int) -> bytes:
    """Pack run and frame IDs into the 5 CRC-covered bytes.

    Args:
        run_id: 16-bit run/session ID.
        frame_id: 24-bit frame counter.

    Returns:
        Five-byte big-endian payload.
    """
    masked_run = run_id & RUN_MASK
    masked_frame = frame_id & FRAME_MASK
    return bytes((
        (masked_run >> 8) & 0xFF,
        masked_run & 0xFF,
        (masked_frame >> 16) & 0xFF,
        (masked_frame >> 8) & 0xFF,
        masked_frame & 0xFF,
    ))


def encode_marker_cells(run_id: int, frame_id: int) -> list[int]:
    """Encode sync + run + frame + CRC into 64 high-contrast cells.

    Bit order is MSB first. A cell value of 1 means white, 0 black.

    Args:
        run_id: 16-bit run/session ID.
        frame_id: 24-bit frame counter.

    Returns:
        List of 64 cell bits.
    """
    payload = payload_bytes(run_id, frame_id)
    crc = crc16_ccitt(payload)
    words = (SYNC_BYTE, run_id & RUN_MASK,
             frame_id & FRAME_MASK, crc)
    widths = (SYNC_BITS, RUN_BITS, FRAME_BITS, CRC_BITS)
    cells: list[int] = []
    for word, width in zip(words, widths):
        for shift in range(width - 1, -1, -1):
            cells.append((word >> shift) & 1)
    return cells


@dataclass(frozen=True)
class DecodeResult:
    """Outcome of decoding one marker block."""

    ok: bool
    run_id: int
    frame_id: int
    reason: str


def decode_marker_cells(
    cells: Sequence[int],
    expected_run_id: int | None = None,
) -> DecodeResult:
    """Decode 64 cells back to run and frame IDs.

    Never interpolates. Any sync, length, CRC, or run mismatch is a
    failure with an explicit reason.

    Args:
        cells: 64 cell bits.
        expected_run_id: Optional 16-bit run ID to enforce.

    Returns:
        Decode result with explicit reason.
    """
    if len(cells) != TOTAL_BITS:
        return DecodeResult(False, 0, 0, "INVALID_LENGTH")
    sync = 0
    for bit in cells[:SYNC_BITS]:
        sync = (sync << 1) | (bit & 1)
    if sync != SYNC_BYTE:
        return DecodeResult(False, 0, 0, "SYNC_MISMATCH")
    run_id = 0
    for bit in cells[8:24]:
        run_id = (run_id << 1) | (bit & 1)
    frame_id = 0
    for bit in cells[24:48]:
        frame_id = (frame_id << 1) | (bit & 1)
    crc_seen = 0
    for bit in cells[48:64]:
        crc_seen = (crc_seen << 1) | (bit & 1)
    crc_want = crc16_ccitt(payload_bytes(run_id, frame_id))
    if crc_seen != crc_want:
        return DecodeResult(False, run_id, frame_id, "CRC_MISMATCH")
    if expected_run_id is not None and run_id != (expected_run_id & RUN_MASK):
        return DecodeResult(False, run_id, frame_id, "RUN_MISMATCH")
    return DecodeResult(True, run_id, frame_id, "OK")


@dataclass(frozen=True)
class ReplicaVerdict:
    """Combined verdict of the two redundant marker blocks."""

    status: str
    frame_id: int | None


def decode_replicas(
    primary: Sequence[int],
    secondary: Sequence[int],
    expected_run_id: int | None = None,
) -> ReplicaVerdict:
    """Combine two redundant marker decodes without interpolation.

    Args:
        primary: First block cells.
        secondary: Second block cells.
        expected_run_id: Optional run ID to enforce.

    Returns:
        VALID with frame ID only when both agree; otherwise
        AMBIGUOUS (disagree) or UNREADABLE (both fail).
    """
    first = decode_marker_cells(primary, expected_run_id)
    second = decode_marker_cells(secondary, expected_run_id)
    if first.ok and second.ok:
        if first.frame_id == second.frame_id:
            return ReplicaVerdict("VALID", first.frame_id)
        return ReplicaVerdict("AMBIGUOUS", None)
    if first.ok != second.ok:
        return ReplicaVerdict("AMBIGUOUS", None)
    return ReplicaVerdict("UNREADABLE", None)


def next_frame_id(frame_id: int) -> int:
    """Advance the 24-bit frame counter with wrap.

    Args:
        frame_id: Current counter value.

    Returns:
        Next counter value masked to 24 bits.
    """
    return (frame_id + 1) & FRAME_MASK


def find_missing_ids(frame_ids: Sequence[int]) -> list[int]:
    """List missing IDs between ordered decodes, wrap aware.

    Never interpolates decodes; only names the numeric gap so a
    caller can report drops separately from unreadable pixels.

    Args:
        frame_ids: Ordered valid frame IDs.

    Returns:
        Missing frame IDs in order; empty when sequential.
    """
    missing: list[int] = []
    ids = [fid & FRAME_MASK for fid in frame_ids]
    for first, second in zip(ids, ids[1:]):
        gap = (second - first - 1) & FRAME_MASK
        if gap == 0 or gap > 4096:
            continue
        for step in range(1, gap + 1):
            missing.append((first + step) & FRAME_MASK)
    return missing


def marker_origins(
    image_width: int,
    image_height: int,
    marker_px: int = MARKER_PX,
    margin_px: int = MARGIN_PX,
) -> tuple[tuple[int, int], tuple[int, int]]:
    """Place two replicas at opposite corners with a fixed margin.

    Args:
        image_width: Image width in pixels.
        image_height: Image height in pixels.
        marker_px: Square marker size in pixels.
        margin_px: Margin from image edges.

    Returns:
        Primary (top-left) and secondary (bottom-right) origins.
    """
    primary = (margin_px, margin_px)
    secondary = (image_width - margin_px - marker_px,
                 image_height - margin_px - marker_px)
    return primary, secondary


def cell_rect(
    origin_x: int,
    origin_y: int,
    bit_index: int,
    cell_px: int = MIN_CELL_PX,
) -> tuple[int, int, int, int]:
    """Map a bit index to its pixel rectangle.

    Args:
        origin_x: Marker origin x.
        origin_y: Marker origin y.
        bit_index: Bit position in row-major order.
        cell_px: Cell size in pixels.

    Returns:
        Inclusive-exclusive (x0, y0, x1, y1) rectangle.
    """
    row = bit_index // GRID_SIDE
    col = bit_index % GRID_SIDE
    x0 = origin_x + col * cell_px
    y0 = origin_y + row * cell_px
    return (x0, y0, x0 + cell_px, y0 + cell_px)


def motion_value(
    x: int,
    y: int,
    frame_id: int,
    mode_id: int,
    seed: int,
) -> int:
    """Deterministic full-window moving detail for one pixel.

    Every mode shifts with frame_id so the whole window keeps moving.
    Mode is a numeric ID (0=mixed, 1=detail, 2=stress).

    Args:
        x: Pixel x.
        y: Pixel y.
        frame_id: 24-bit frame counter.
        mode_id: Numeric motion mode ID.
        seed: Deterministic session seed.

    Returns:
        Grayscale intensity 0..255.
    """
    frame = frame_id & FRAME_MASK
    if mode_id == MODE_IDS[MOTION_DETAIL]:
        return ((x ^ y) * 37 + frame * 29 + seed * 17) % 256
    if mode_id == MODE_IDS[MOTION_STRESS]:
        base = (x * 13 + y * 17 + frame * 23 + seed * 31) % 256
        return 255 - base if ((x + y + frame) % 2 == 0) else base
    return (x * 5 + y * 3 + frame * 11 + seed * 7 +
            ((x // 4 + y // 4 + frame) % 2) * 64) % 256


def window_is_moving(
    width: int,
    height: int,
    frame_a: int,
    frame_b: int,
    mode_id: int,
    seed: int,
) -> bool:
    """Check sampled window points change between two frames.

    Sampled check only; the preview renders every pixel through
    :func:`render_frame`, which self-tests cover directly.

    Args:
        width: Logical window width.
        height: Logical window height.
        frame_a: First frame counter.
        frame_b: Second frame counter.
        mode_id: Numeric motion mode ID.
        seed: Deterministic seed.

    Returns:
        True when all sampled points differ.
    """
    points = (
        (0, 0),
        (width // 2, 0),
        (width - 1, 0),
        (0, height // 2),
        (width // 2, height // 2),
        (width - 1, height // 2),
        (0, height - 1),
        (width // 2, height - 1),
        (width - 1, height - 1),
    )
    for x, y in points:
        if motion_value(x, y, frame_a, mode_id, seed) == motion_value(
            x, y, frame_b, mode_id, seed
        ):
            return False
    return True


def render_raster(
    width: int,
    height: int,
    frame_id: int,
    mode_id: int,
    seed: int,
    step: int = 1,
) -> tuple[bytes, int, int]:
    """Render motion-only grayscale raster in RAM (no files).

    Each buffer pixel samples :func:`motion_value` at its display
    position, so the whole window carries x/y-dependent detail.
    ``step`` subsamples for CPU bounding: one buffer pixel covers a
    step-by-step display block.

    Args:
        width: Display width in pixels.
        height: Display height in pixels.
        frame_id: 24-bit frame counter.
        mode_id: Numeric motion mode ID.
        seed: Deterministic session seed.
        step: Subsample stride (>= 1).

    Returns:
        Tuple of (grayscale bytes, columns, rows).

    Raises:
        ValueError: On bad geometry or oversized raster.
    """
    if width <= 0 or height <= 0:
        raise ValueError("width/height must be positive")
    if step < 1:
        raise ValueError("step must be >= 1")
    if mode_id not in MODE_IDS.values():
        raise ValueError("unknown mode_id")
    cols = (width + step - 1) // step
    rows = (height + step - 1) // step
    if cols * rows > MAX_RASTER_PIXELS:
        raise ValueError("raster exceeds CPU/memory bound")
    buf = bytearray(cols * rows)
    for by in range(rows):
        y = by * step
        if y >= height:
            y = height - 1
        for bx in range(cols):
            x = bx * step
            if x >= width:
                x = width - 1
            buf[by * cols + bx] = motion_value(
                x, y, frame_id, mode_id, seed)
    return (bytes(buf), cols, rows)


def overlay_markers(
    base: bytes,
    cols: int,
    rows: int,
    step: int,
    width: int,
    height: int,
    run_id: int,
    frame_id: int,
    cell_px: int,
    margin_px: int = MARGIN_PX,
) -> bytes:
    """Paint both marker replicas above the motion raster.

    Args:
        base: Motion raster bytes from :func:`render_raster`.
        cols: Raster columns.
        rows: Raster rows.
        step: Subsample stride used for the raster.
        width: Display width in pixels.
        height: Display height in pixels.
        run_id: 16-bit run/session ID.
        frame_id: 24-bit frame counter.
        cell_px: Marker cell size in display pixels.
        margin_px: Margin from display edges.

    Returns:
        New raster bytes with markers painted above motion.
    """
    buf = bytearray(base)
    marker_px = GRID_SIDE * cell_px
    origins = marker_origins(width, height, marker_px, margin_px)
    cells = encode_marker_cells(run_id, frame_id)
    for origin_x, origin_y in origins:
        for idx, bit in enumerate(cells):
            x0, y0, x1, y1 = cell_rect(origin_x, origin_y, idx, cell_px)
            value = 255 if bit else 0
            bx0 = max(0, x0 // step)
            bx1 = min(cols, (x1 + step - 1) // step)
            by0 = max(0, y0 // step)
            by1 = min(rows, (y1 + step - 1) // step)
            for by in range(by0, by1):
                row = by * cols
                for bx in range(bx0, bx1):
                    buf[row + bx] = value
    return bytes(buf)


def render_frame(
    width: int,
    height: int,
    frame_id: int,
    mode_id: int,
    seed: int,
    run_id: int,
    cell_px: int = MIN_CELL_PX,
    step: int = 1,
    margin_px: int = MARGIN_PX,
) -> tuple[bytes, int, int]:
    """Render one motion-only frame buffer (internal, subsampled).

    Internal helper used by motion tests. The GUI preview submits
    :func:`render_display_frame` (full display size) instead.

    Args:
        width: Display width in pixels.
        height: Display height in pixels.
        frame_id: 24-bit frame counter.
        mode_id: Numeric motion mode ID.
        seed: Deterministic session seed.
        run_id: 16-bit run/session ID.
        cell_px: Marker cell size in display pixels.
        step: Subsample stride (>= 1).
        margin_px: Margin from display edges.

    Returns:
        Tuple of (grayscale bytes, columns, rows).
    """
    raster, cols, rows = render_raster(
        width, height, frame_id, mode_id, seed, step)
    framed = overlay_markers(
        raster, cols, rows, step, width, height,
        run_id, frame_id, cell_px, margin_px)
    return (framed, cols, rows)


def upsample_nearest(
    base: bytes,
    cols: int,
    rows: int,
    step: int,
    width: int,
    height: int,
) -> bytes:
    """Nearest-neighbor upsample of a subsampled raster to display size.

    Each subsampled pixel replicates into a step-by-step display
    block, cropped to exactly width-by-height for non-divisible
    geometry. Pure function; output stays in RAM.

    Args:
        base: Subsampled raster bytes (cols by rows).
        cols: Subsampled columns.
        rows: Subsampled rows.
        step: Subsample stride used for the raster.
        width: Display width in pixels.
        height: Display height in pixels.

    Returns:
        Full-display grayscale bytes of length width * height.
    """
    if (step < 1 or width < 1 or height < 1
            or cols != (width + step - 1) // step
            or rows != (height + step - 1) // step
            or len(base) != cols * rows):
        raise ValueError("invalid subsampled raster")
    out = bytearray(width * height)
    pixel_span = min(step, width)
    for by in range(rows):
        y = by * step
        if y >= height:
            break
        row = b"".join(bytes((value,)) * pixel_span
                       for value in base[by * cols:(by + 1) * cols])[:width]
        span = min(step, height - y) * width
        out[y * width:y * width + span] = row * (span // width)
    return bytes(out)


def render_display_frame(
    width: int,
    height: int,
    frame_id: int,
    mode_id: int,
    seed: int,
    run_id: int,
    cell_px: int = MIN_CELL_PX,
    step: int = 1,
    margin_px: int = MARGIN_PX,
) -> tuple[bytes, int, int]:
    """Render the exact full-size buffer submitted to the GUI.

    Motion is composed subsampled then nearest-neighbor upsampled to
    exactly width-by-height; markers are painted AFTER upsampling at
    full display resolution so a logical cell_px stays cell_px
    physical pixels. This same buffer feeds PhotoImage and offline
    decode tests; no image files are written.

    Args:
        width: Display width in pixels.
        height: Display height in pixels.
        frame_id: 24-bit frame counter.
        mode_id: Numeric motion mode ID.
        seed: Deterministic session seed.
        run_id: 16-bit run/session ID.
        cell_px: Marker cell size in display pixels.
        step: Subsample stride (>= 1) for motion only.
        margin_px: Margin from display edges.

    Returns:
        Tuple of (display bytes, width, height).
    """
    raster, cols, rows = render_raster(
        width, height, frame_id, mode_id, seed, step)
    full = upsample_nearest(raster, cols, rows, step, width, height)
    framed = overlay_markers(
        full, width, height, 1, width, height,
        run_id, frame_id, cell_px, margin_px)
    return (framed, width, height)


def build_photo_string(
    buffer: bytes,
    width: int,
    height: int,
) -> str:
    """Build the Tcl pixel string submitted to PhotoImage.put.

    Pure function shared by preview and offline tests. Output stays
    in RAM; no image files are written.

    Args:
        buffer: Full-display grayscale bytes (width * height).
        width: Display width in pixels.
        height: Display height in pixels.

    Returns:
        Tcl brace-per-row pixel string for PhotoImage.put.

    Raises:
        ValueError: When buffer size mismatches dimensions.
    """
    if len(buffer) != width * height:
        raise ValueError("buffer size mismatches display geometry")
    lines: list[str] = []
    for by in range(height):
        base = by * width
        pixels = " ".join(
            f"#{buffer[base + bx]:02x}{buffer[base + bx]:02x}"
            f"{buffer[base + bx]:02x}"
            for bx in range(width))
        lines.append("{" + pixels + "}")
    return " ".join(lines)


def sample_displayed_cells(
    buffer: bytes,
    cols: int,
    rows: int,
    step: int,
    origin_x: int,
    origin_y: int,
    cell_px: int,
) -> list[int]:
    """Sample marker bits from a rendered frame buffer in RAM.

    Reads the display center of each cell, matching the decoder
    center-sampling rule.

    Args:
        buffer: Rendered frame bytes.
        cols: Buffer columns.
        rows: Buffer rows.
        step: Subsample stride used for the buffer.
        origin_x: Marker origin x in display pixels.
        origin_y: Marker origin y in display pixels.
        cell_px: Cell size in display pixels.

    Returns:
        List of 64 sampled bits.
    """
    bits: list[int] = []
    for idx in range(TOTAL_BITS):
        x0, y0, x1, y1 = cell_rect(origin_x, origin_y, idx, cell_px)
        cx = (x0 + x1) // 2
        cy = (y0 + y1) // 2
        bx = min(max(cx // step, 0), cols - 1)
        by = min(max(cy // step, 0), rows - 1)
        bits.append(1 if buffer[by * cols + bx] >= 128 else 0)
    return bits


def decode_displayed_frame(
    buffer: bytes,
    cols: int,
    rows: int,
    step: int,
    width: int,
    height: int,
    cell_px: int,
    margin_px: int = MARGIN_PX,
    expected_run_id: int | None = None,
) -> ReplicaVerdict:
    """Decode both displayed replicas from a rendered buffer.

    Args:
        buffer: Rendered frame bytes.
        cols: Buffer columns.
        rows: Buffer rows.
        step: Subsample stride used for the buffer.
        width: Display width in pixels.
        height: Display height in pixels.
        cell_px: Cell size in display pixels.
        margin_px: Margin from display edges.
        expected_run_id: Optional run ID to enforce.

    Returns:
        Replica verdict from :func:`decode_replicas`.
    """
    origins = marker_origins(width, height, GRID_SIDE * cell_px, margin_px)
    blocks = [sample_displayed_cells(
        buffer, cols, rows, step, ox, oy, cell_px)
        for ox, oy in origins]
    return decode_replicas(blocks[0], blocks[1], expected_run_id)


def buffer_to_ppm(buffer: bytes, cols: int, rows: int) -> bytes:
    """Encode a grayscale buffer as in-memory P6 PPM (no writes).

    Args:
        buffer: Grayscale bytes, one per pixel.
        cols: Image columns.
        rows: Image rows.

    Returns:
        P6 PPM bytes held in RAM only.
    """
    header = f"P6\n{cols} {rows}\n255\n".encode("ascii")
    rgb = bytearray(len(buffer) * 3)
    rgb[0::3] = buffer
    rgb[1::3] = buffer
    rgb[2::3] = buffer
    return header + bytes(rgb)


@dataclass(frozen=True)
class AppFrameEvent:
    """One app-side compose/submit record (never encoder timing)."""

    session_id: int
    frame_id: int
    mode_id: int
    compose_begin_ns: int
    compose_complete_ns: int
    submit_call_ns: int
    submit_return_ns: int


def stamp_event(
    session_id: int,
    frame_id: int,
    mode_id: int,
    compose_begin_ns: int,
    compose_complete_ns: int,
    submit_call_ns: int,
    submit_return_ns: int,
) -> AppFrameEvent:
    """Stamp an app-side event from explicit timestamps.

    Timestamps are injected by the caller: the preview passes real
    measured values, offline tests pass fixed values. Rejects
    non-monotonic stamps instead of fabricating timing.

    Args:
        session_id: Developer session ID.
        frame_id: Frame counter value.
        mode_id: Numeric motion mode ID.
        compose_begin_ns: Compose start (monotonic ns).
        compose_complete_ns: Raster ready (monotonic ns).
        submit_call_ns: GUI submit call (monotonic ns).
        submit_return_ns: GUI submit return (monotonic ns).

    Returns:
        App-side frame event.

    Raises:
        ValueError: When stamps are not monotonic or IDs invalid.
    """
    if mode_id not in MODE_IDS.values():
        raise ValueError("unknown mode_id")
    stamps = (compose_begin_ns, compose_complete_ns,
              submit_call_ns, submit_return_ns)
    if any(s < 0 for s in stamps):
        raise ValueError("timestamps must be >= 0")
    if not (compose_begin_ns <= compose_complete_ns
            <= submit_call_ns <= submit_return_ns):
        raise ValueError("timestamps must be monotonic")
    return AppFrameEvent(
        session_id=session_id,
        frame_id=frame_id & FRAME_MASK,
        mode_id=mode_id,
        compose_begin_ns=compose_begin_ns,
        compose_complete_ns=compose_complete_ns,
        submit_call_ns=submit_call_ns,
        submit_return_ns=submit_return_ns,
    )


def resolve_stats_export_path(requested: str | Path) -> Path:
    """Allow only CSV stats files under the approved temp directory.

    Pattern pixels stay in RAM; this is the single numeric export path.

    Args:
        requested: Requested export path.

    Returns:
        Resolved path under TEMP_ROOT.

    Raises:
        ValueError: When the path is outside TEMP_ROOT or has a
            non-CSV suffix.
    """
    candidate = Path(requested).resolve()
    root = TEMP_ROOT.resolve()
    if candidate.suffix.lower() != ".csv":
        raise ValueError("only .csv numeric stats may be exported")
    if not candidate.is_relative_to(root):
        raise ValueError("export path must stay under temp opencode dir")
    return candidate


def write_stats_csv(
    path: str | Path,
    rows: Sequence[AppFrameEvent],
) -> Path:
    """Write numeric app-side stats rows to the approved temp CSV.

    The human-readable APP_SIDE_ONLY label lives in a ``#`` header
    line only; data rows are pure numbers (mode as numeric ID).
    Never overwrites: an existing file or symlink at the target is
    rejected so manual preview exports cannot silently destroy data.

    Args:
        path: Requested CSV path (must be under TEMP_ROOT).
        rows: App-side frame events.

    Returns:
        Resolved path that was written.

    Raises:
        ValueError: When the target already exists.
    """
    target = resolve_stats_export_path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    lines = [f"# {APP_SIDE_ONLY}\n",
             "session_id,frame_id,mode_id,compose_begin_ns,"
             "compose_complete_ns,submit_call_ns,submit_return_ns\n"]
    for row in rows:
        lines.append(f"{row.session_id},{row.frame_id},{row.mode_id},"
                     f"{row.compose_begin_ns},{row.compose_complete_ns},"
                     f"{row.submit_call_ns},{row.submit_return_ns}\n")
    try:
        with target.open("x", encoding="utf-8") as handle:
            handle.write("".join(lines))
    except FileExistsError as exc:
        raise ValueError(
            "refuse to overwrite existing export") from exc
    return target


def next_delay_ms(deadline_ns: int, now_ns: int,
                  last_submit_call_ns: int) -> int:
    """Wait for an absolute target without bursting after a late submit."""
    earliest_ns = max(deadline_ns, last_submit_call_ns + 100_000_000)
    return max(1, (earliest_ns - now_ns + 999_999) // 1_000_000)


def workload_gate(events: Sequence[AppFrameEvent]) -> dict[str, int | bool]:
    """Evaluate all 150 app-side submits without dropping late frames."""
    calls = [event.submit_call_ns for event in events]
    durations = [event.submit_return_ns - event.submit_call_ns
                 for event in events]
    intervals = [right - left for left, right in zip(calls, calls[1:])]
    deviations = sorted(abs(interval - CONTROLLED_PACE_NS)
                        for interval in intervals)
    ranked = sorted(durations)
    span = calls[-1] - calls[0] if calls else 0
    valid_stamps = all(
        0 < event.compose_begin_ns < event.compose_complete_ns <
        event.submit_call_ns < event.submit_return_ns
        for event in events) and all(
            left.compose_complete_ns < right.compose_begin_ns
            for left, right in zip(events, events[1:]))
    result: dict[str, int | bool] = {
        "count": len(events), "interval_count": len(intervals),
        "min_interval_ns": min(intervals, default=0),
        "max_interval_ns": max(intervals, default=0),
        "p95_deviation_ns": deviations[math.ceil(len(deviations) * .95) - 1]
        if deviations else 0,
        "span_ns": span,
        "p95_submit_ns": ranked[math.ceil(len(ranked) * .95) - 1]
        if ranked else 0,
        "max_submit_ns": max(durations, default=0),
    }
    result["accepted"] = bool(
        len(events) == CONTROLLED_FRAMES and
        [event.frame_id for event in events] == list(range(CONTROLLED_FRAMES))
        and len(intervals) == CONTROLLED_FRAMES - 1 and valid_stamps
        and all(100_000_000 <= interval <= 300_000_000
                for interval in intervals)
        and result["p95_deviation_ns"] <= 40_000_000
        and 29_300_000_000 <= span <= 30_300_000_000
        and result["p95_submit_ns"] <= 100_000_000
        and result["max_submit_ns"] <= 200_000_000)
    return result


@dataclass(frozen=True)
class PreviewConfig:
    """Validated manual preview configuration."""

    width: int
    height: int
    mode_name: str
    mode_id: int
    seed: int
    run_id: int
    cell_px: int
    step: int
    frames: int
    export: Path | None
    origin_x: int | None
    origin_y: int | None
    controlled: bool = False


def build_parser() -> argparse.ArgumentParser:
    """Build the CLI parser (never opens GUI).

    Returns:
        Argument parser for this module.
    """
    parser = argparse.ArgumentParser(
        prog="host_pattern",
        description="Developer-only Mirax motion pattern "
                    "(offline; --preview opens GUI manually).")
    parser.add_argument("--preview", action="store_true",
                        help="open the manual preview window")
    parser.add_argument("--controlled", action="store_true",
                        help="fixed 150-frame 5 Hz smoke source only")
    parser.add_argument("--mode", default=MOTION_MIXED,
                        choices=list(MOTION_MODES),
                        help="motion mode name")
    parser.add_argument("--seed", type=int, default=1,
                        help="deterministic seed 0..2147483647")
    parser.add_argument("--run", type=int, default=1,
                        help="16-bit run/session ID")
    parser.add_argument("--cell", type=int, default=MIN_CELL_PX,
                        help="marker cell size in pixels")
    parser.add_argument("--width", type=int, default=480,
                        help="preview width 160..960")
    parser.add_argument("--height", type=int, default=270,
                        help="preview height 90..540")
    parser.add_argument("--step", type=int, default=2,
                        help="raster subsample stride 1..8")
    parser.add_argument("--frames", type=int, default=600,
                        help="bounded preview frames 1..3600")
    parser.add_argument("--origin-x", type=int,
                        help="explicit nonnegative virtual-desktop x")
    parser.add_argument("--origin-y", type=int,
                        help="explicit nonnegative virtual-desktop y")
    parser.add_argument("--export", type=str, default=None,
                        help="optional temp CSV stats path")
    return parser


def build_config(args: argparse.Namespace) -> PreviewConfig:
    """Validate CLI args into a bounded preview configuration.

    Args:
        args: Parsed CLI namespace.

    Returns:
        Validated preview configuration.

    Raises:
        ValueError: When any argument is out of bounds.
    """
    if args.controlled and (args.mode != MOTION_MIXED or args.seed != 1
                            or args.run != 1 or args.width != 480
                            or args.height != 270 or args.step != 2
                            or args.cell != MIN_CELL_PX
                            or args.frames not in (600, CONTROLLED_FRAMES)):
        raise ValueError("controlled workload config mismatch")
    if (args.origin_x is None) != (args.origin_y is None):
        raise ValueError("origin-x and origin-y must be supplied together")
    if (args.origin_x is not None and
            (not -32768 <= args.origin_x <= 32767 or
             not -32768 <= args.origin_y <= 32767)):
        raise ValueError("virtual origin out of bounds")
    if args.mode not in MODE_IDS:
        raise ValueError("unknown mode")
    if not 160 <= args.width <= MAX_PREVIEW_WIDTH:
        raise ValueError("width out of bounds")
    if not 90 <= args.height <= MAX_PREVIEW_HEIGHT:
        raise ValueError("height out of bounds")
    if not 4 <= args.cell <= 24:
        raise ValueError("cell out of bounds")
    if not 1 <= args.step <= 8:
        raise ValueError("step out of bounds")
    if not 1 <= args.frames <= MAX_PREVIEW_FRAMES:
        raise ValueError("frames out of bounds")
    if not 0 <= args.seed <= 2147483647:
        raise ValueError("seed out of bounds")
    if not 0 <= args.run <= RUN_MASK:
        raise ValueError("run out of bounds")
    marker_px = GRID_SIDE * args.cell
    if marker_px + 2 * MARGIN_PX > args.width:
        raise ValueError("marker wider than window")
    if marker_px + 2 * MARGIN_PX > args.height:
        raise ValueError("marker taller than window")
    if (args.width < 2 * (marker_px + MARGIN_PX)
            and args.height < 2 * (marker_px + MARGIN_PX)):
        raise ValueError("marker replicas overlap")
    cols = (args.width + args.step - 1) // args.step
    rows = (args.height + args.step - 1) // args.step
    if cols * rows > MAX_RASTER_PIXELS:
        raise ValueError("raster exceeds CPU/memory bound")
    export: Path | None = None
    if args.export is not None:
        export = resolve_stats_export_path(args.export)
    return PreviewConfig(
        width=args.width,
        height=args.height,
        mode_name=args.mode,
        mode_id=MODE_IDS[args.mode],
        seed=args.seed,
        run_id=args.run,
        cell_px=args.cell,
        step=args.step,
        frames=CONTROLLED_FRAMES if args.controlled else args.frames,
        export=export,
        origin_x=args.origin_x,
        origin_y=args.origin_y,
        controlled=args.controlled,
    )


def run_preview(
    config: PreviewConfig, workload: dict[str, object] | None = None
) -> list[AppFrameEvent]:
    """Show the developer-only moving pattern window (manual use).

    Renders every frame through :func:`render_display_frame` at
    exactly config.width by config.height and submits that buffer to
    tkinter as in-memory PPM. Reports the honest measured app-side
    submit rate in the title; never claims encoded or 60 fps.

    Args:
        config: Validated preview configuration.

    Returns:
        App-side frame events with real measured timestamps.

    Raises:
        RuntimeError: When tkinter is unavailable.
    """
    try:
        import tkinter as tk
    except ImportError as exc:
        raise RuntimeError("tkinter unavailable; preview skipped") from exc
    session_id = (config.run_id * 1000003 + config.seed) & 0x7FFFFFFF
    root = tk.Tk()
    if config.origin_x is not None and config.origin_y is not None:
        root.withdraw()
        root.overrideredirect(True)
        if config.origin_x < 0 or config.origin_y < 0:
            import ctypes
            from ctypes import wintypes

            root.geometry(f"{config.width}x{config.height}+0+0")
            root.update_idletasks()
            user32 = ctypes.WinDLL("user32", use_last_error=True)
            move = user32.SetWindowPos
            move.argtypes = [wintypes.HWND, wintypes.HWND, ctypes.c_int,
                             ctypes.c_int, ctypes.c_int, ctypes.c_int,
                             wintypes.UINT]
            move.restype = wintypes.BOOL
            # Move the native wrapper, not Tk's clipped child HWND.
            if not move(int(root.wm_frame(), 0), None, config.origin_x,
                        config.origin_y, config.width, config.height, 0x0214):
                root.destroy()
                raise RuntimeError("native preview placement failed")
        else:
            root.geometry(f"{config.width}x{config.height}"
                          f"+{config.origin_x}+{config.origin_y}")
        root.deiconify()
        root.update()
        actual = (root.winfo_rootx(), root.winfo_rooty(),
                  root.winfo_width(), root.winfo_height())
        if actual != (config.origin_x, config.origin_y,
                      config.width, config.height):
            root.destroy()
            raise RuntimeError("preview placement mismatch")
        print("PLACED " + " ".join(str(value) for value in actual),
              flush=True)
    else:
        root.geometry(f"{config.width}x{config.height}")
    photo = tk.PhotoImage(width=config.width, height=config.height)
    label = tk.Label(root, image=photo)
    label.pack()
    events: list[AppFrameEvent] = []
    prepared: list[tuple[bytes, int, int]] = []
    if config.controlled:
        digest = hashlib.sha256()
        prepare_begin_ns = time.perf_counter_ns()
        for fid in range(CONTROLLED_FRAMES):
            compose_begin_ns = time.perf_counter_ns()
            buffer, disp_w, disp_h = render_display_frame(
                config.width, config.height, fid, config.mode_id,
                config.seed, config.run_id, config.cell_px, config.step)
            ppm = buffer_to_ppm(buffer, disp_w, disp_h)
            compose_complete_ns = time.perf_counter_ns()
            digest.update(fid.to_bytes(4, "big"))
            digest.update(len(ppm).to_bytes(8, "big"))
            digest.update(ppm)
            prepared.append((ppm, compose_begin_ns, compose_complete_ns))
        if workload is not None:
            workload["preparation_ns"] = (time.perf_counter_ns() -
                                          prepare_begin_ns)
            workload["content_sha256"] = digest.hexdigest()
    state = {"frame": 0, "start_ns": time.perf_counter_ns()}

    def tick() -> None:
        """Render, submit, stamp, and schedule the next frame."""
        if state["frame"] >= config.frames:
            root.destroy()
            return
        if config.controlled:
            deadline_ns = (state["start_ns"] +
                           state["frame"] * CONTROLLED_PACE_NS)
            late_ns = time.perf_counter_ns() - deadline_ns
            if late_ns >= CONTROLLED_PACE_NS:
                if workload is not None:
                    workload["missed_deadline_ns"] = late_ns
                root.destroy()
                return
        fid = state["frame"] & FRAME_MASK
        if config.controlled:
            ppm, compose_begin_ns, compose_complete_ns = prepared[fid]
        else:
            compose_begin_ns = time.perf_counter_ns()
            buffer, disp_w, disp_h = render_display_frame(
                config.width, config.height, fid, config.mode_id,
                config.seed, config.run_id, config.cell_px, config.step)
            ppm = buffer_to_ppm(buffer, disp_w, disp_h)
            compose_complete_ns = time.perf_counter_ns()
        submit_call_ns = time.perf_counter_ns()
        photo.configure(data=ppm, format="PPM")
        label.configure(image=photo)
        root.update_idletasks()
        submit_return_ns = time.perf_counter_ns()
        events.append(stamp_event(
            session_id, fid, config.mode_id, compose_begin_ns,
            compose_complete_ns, submit_call_ns, submit_return_ns))
        state["frame"] += 1
        elapsed_s = (submit_return_ns - state["start_ns"]) / 1e9
        rate = state["frame"] / elapsed_s if elapsed_s > 0 else 0.0
        root.title(f"run={config.run_id} mode={config.mode_name} "
                   f"frame={fid} app-submit~{rate:.1f}/s (NOT encode)")
        if config.controlled:
            deadline_ns = (state["start_ns"] +
                           state["frame"] * CONTROLLED_PACE_NS)
            now_ns = time.perf_counter_ns()
            if now_ns - deadline_ns >= CONTROLLED_PACE_NS:
                if workload is not None:
                    workload["missed_deadline_ns"] = now_ns - deadline_ns
                root.destroy()
                return
            root.after(next_delay_ms(deadline_ns, now_ns,
                                     submit_call_ns), tick)
        else:
            root.after(1, tick)

    tick()
    root.mainloop()
    return events


def main(argv: Sequence[str] | None = None) -> int:
    """CLI entry point; only ``--preview`` opens the GUI window.

    Args:
        argv: Argument list (defaults to process args).

    Returns:
        Process exit code.
    """
    parser = build_parser()
    args = parser.parse_args(argv)
    if not args.preview:
        if args.controlled:
            print("error: --controlled requires --preview", file=sys.stderr)
            return 2
        if args.origin_x is not None or args.origin_y is not None:
            print("error: origin requires --preview", file=sys.stderr)
            return 2
        if args.export is not None:
            print("error: --export requires --preview",
                  file=sys.stderr)
            return 2
        print("host_pattern offline config: "
              f"mode={args.mode} {args.width}x{args.height} "
              f"step={args.step} (use --preview to open GUI)")
        return 0
    try:
        config = build_config(args)
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    if config.controlled and (config.export is None or
                              config.origin_x is None):
        print("error: controlled workload requires placement and export",
              file=sys.stderr)
        return 2
    workload: dict[str, object] = {}
    try:
        events = run_preview(config, workload if config.controlled else None)
    except RuntimeError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    if (not config.controlled and config.origin_x is not None
            and len(events) != config.frames):
        print("error: positioned preview ended early", file=sys.stderr)
        return 2
    if config.export is not None:
        try:
            write_stats_csv(config.export, events)
        except ValueError as exc:
            print(f"error: {exc}", file=sys.stderr)
            return 2
        print(f"wrote {len(events)} numeric rows to {config.export}")
        if config.controlled:
            workload.update({
                "schema": 1,
                "source_sha256": hashlib.sha256(
                    Path(__file__).read_bytes()).hexdigest(),
                "config": {"width": config.width, "height": config.height,
                           "step": config.step, "cell": config.cell_px,
                           "mode": config.mode_name, "seed": config.seed,
                           "run": config.run_id, "frames": config.frames,
                           "pace_ns": CONTROLLED_PACE_NS},
                "gate": workload_gate(events),
            })
            sidecar = config.export.with_name(
                config.export.stem + ".workload.json")
            try:
                with sidecar.open("x", encoding="utf-8") as handle:
                    json.dump(workload, handle, indent=2)
            except FileExistsError:
                print("error: refuse to overwrite workload metadata",
                      file=sys.stderr)
                return 2
            if not workload["gate"]["accepted"]:
                print("error: controlled workload rejected", file=sys.stderr)
                return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
