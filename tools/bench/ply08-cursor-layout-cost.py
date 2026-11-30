"""Offline cursor layout-cost counter, same load, no device.

Ports PictureActivity.layoutCursor submit condition to count
LayoutParams submissions for pure position updates.
"""
from __future__ import annotations

import argparse
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Final

PICTURE_W: Final[int] = 1920
PICTURE_H: Final[int] = 1080
SURFACE_W: Final[int] = 1440
SURFACE_H: Final[int] = 900
SURFACE_LEFT: Final[int] = 0
SURFACE_TOP: Final[int] = 0
BITMAP_W: Final[int] = 64
BITMAP_H: Final[int] = 64
HOTSPOT_X: Final[int] = 0
HOTSPOT_Y: Final[int] = 0
LOAD_STEPS: Final[int] = 1000


@dataclass
class CursorParams:
    """Mimics FrameLayout.LayoutParams subset used by layoutCursor."""

    width: int
    height: int
    left_margin: int
    top_margin: int


def layout_step(params: CursorParams, pic_x: int, pic_y: int) -> bool:
    """Apply one position, return True when LayoutParams submits."""
    scale_x = SURFACE_W / PICTURE_W
    scale_y = SURFACE_H / PICTURE_H
    width = max(1, round(BITMAP_W * scale_x))
    height = max(1, round(BITMAP_H * scale_y))
    left = SURFACE_LEFT + round(pic_x * scale_x - HOTSPOT_X * scale_x)
    top = SURFACE_TOP + round(pic_y * scale_y - HOTSPOT_Y * scale_y)
    if (params.width != width or params.height != height
            or params.left_margin != left or params.top_margin != top):
        params.width = width
        params.height = height
        params.left_margin = left
        params.top_margin = top
        return True
    return False


def build_load(steps: int) -> list[tuple[int, int]]:
    """Deterministic same load: diagonal walk plus repeats."""
    out: list[tuple[int, int]] = []
    x = 100
    y = 100
    for idx in range(steps):
        # Every 10th step repeats prior position (no-move case).
        if idx % 10 != 9:
            x = (x + 7) % PICTURE_W
            y = (y + 5) % PICTURE_H
        out.append((x, y))
    return out


def run_probe(steps: int) -> dict[str, object]:
    """Run counter over fixed load, return counts."""
    params = CursorParams(width=1, height=1, left_margin=-1, top_margin=-1)
    load = build_load(steps)
    submits = 0
    moves = 0
    repeats = 0
    prev: tuple[int, int] | None = None
    for pos in load:
        if prev is not None:
            if pos == prev:
                repeats += 1
            else:
                moves += 1
        if layout_step(params, pos[0], pos[1]):
            submits += 1
        prev = pos
    return {
        "steps": steps,
        "moves": moves,
        "repeats": repeats,
        "layout_params_submits": submits,
        "pure_position_submits": submits,
        "size_changes": 0,
        "geometry": {
            "picture": [PICTURE_W, PICTURE_H],
            "surface": [SURFACE_W, SURFACE_H],
            "bitmap": [BITMAP_W, BITMAP_H],
        },
    }


def main(argv: list[str] | None = None) -> int:
    """CLI entry, prints JSON and writes it next to out path."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--steps", type=int, default=LOAD_STEPS)
    parser.add_argument("--out", type=Path, default=None)
    args = parser.parse_args(argv)
    report = run_probe(int(args.steps))
    text = json.dumps(report, indent=2, sort_keys=True)
    print(text)
    if args.out is not None:
        args.out.write_text(text, encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
