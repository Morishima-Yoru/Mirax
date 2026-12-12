"""Guard a single Mirax action using the assigned phone's current UI."""

import argparse
import json
import re
import subprocess
from datetime import UTC, datetime
from typing import Final

import uiautomator2 as u2

PKG: Final[str] = 'me.trinitrix.mirax'
HOME: Final[str] = 'MainActivity'
PICTURE: Final[str] = 'PictureActivity'
START: Final[str] = 'Broadcast off. Activate to start broadcast.'
STOP: Final[str] = 'Broadcast on. Activate to stop broadcast.'
END: Final[str] = 'End connection'
ASK: Final[str] = 'End this Miracast connection?'
HANDLE: Final[str] = 'Open projection controls'


def utc() -> str:
    """Return the current host clock reading."""
    return datetime.now(UTC).isoformat()


def tap_point(rect: dict[str, int], size: tuple[int, int]) -> tuple[int, int]:
    """Reject empty or off-screen nodes instead of guessing a tap point."""
    x, y, r, b = (rect[k] for k in ('left', 'top', 'right', 'bottom'))
    if not (0 <= x < r <= size[0] and 0 <= y < b <= size[1]):
        raise ValueError('Invalid visible bounds')
    return ((x + r) // 2, (y + b) // 2)


def act(serial: str, pid: int, name: str, step: str) -> None:
    """Only operate one live, named application process and verified window."""
    def adb(*args: str) -> str:
        return subprocess.run(
            ['adb', '-s', serial, *args], capture_output=True, text=True,
            encoding='utf-8', check=True, timeout=8,
        ).stdout.strip()

    if adb('get-serialno') != serial or pid <= 0:
        raise ValueError('Wrong identity')
    home = step in ('start', 'stop', 'ready')
    activity = HOME if home else PICTURE
    paths = ('MainActivity', 'ui.home.MainActivity') if home else (
        'ui.projection.PictureActivity',
    )

    def owner() -> str:
        window = adb('shell', 'dumpsys window displays | '
                     'grep mCurrentFocus=Window')
        if (not any(f'{PKG}/{PKG}.{p}}}' in window or
                    f'{PKG}/.{p}}}' in window for p in paths) or
                ' u0 ' not in window or '\n' in window or
                adb('shell', 'pidof', PKG) != str(pid)):
            raise RuntimeError(f'No owned {activity}')
        return window

    original = owner()
    device = u2.connect(serial)
    if home:
        target = device(packageName=PKG, description=(
            START if step == 'start' else STOP
        ), className='android.widget.Switch')
    elif step == 'open':
        target = device(packageName=PKG, description=HANDLE)
    elif step == 'confirm':
        target = device(
            packageName=PKG, text=END, resourceId='android:id/button1',
        )
    else:
        target = device(
            packageName=PKG, text=END, className='android.widget.Button',
        )
    if not target.wait(timeout=6) or target.count != 1:
        raise RuntimeError('No unique target')
    if home and device(packageName=PKG, text=name).count != 1:
        raise RuntimeError('Broadcast name not confirmed')
    if step in ('request', 'confirm'):
        if device(packageName=PKG, text=ASK).count != int(step == 'confirm'):
            raise RuntimeError('Unexpected dialog state')
    info = target.info
    if not (info['packageName'] == PKG and info['enabled'] and
            info['clickable']):
        raise RuntimeError('Target not usable')
    if home and info['checked'] != (step != 'start'):
        raise RuntimeError('Broadcast state changed')
    xy = tap_point(info['visibleBounds'], device.window_size())
    if (target.count != 1 or
            target.info['visibleBounds'] != info['visibleBounds']):
        raise RuntimeError('Unstable target')
    if owner() != original:
        raise RuntimeError('Window changed')
    print(json.dumps(dict(utc=utc(), window=original, pid=pid, step=step,
                          node=info)), flush=True)
    if step == 'ready':
        return
    adb('shell', 'input', 'tap', *map(str, xy))
    print(json.dumps(dict(utc=utc(), dispatched=step)), flush=True)
    if step == 'confirm':
        return
    if step == 'open':
        visible = device(packageName=PKG, text=END)
    elif step == 'request':
        visible = device(packageName=PKG, text=ASK)
    else:
        visible = device(packageName=PKG, description=(
            STOP if step == 'start' else START
        ))
    if not visible.wait(timeout=8) or visible.count != 1:
        raise RuntimeError('Expected next UI not confirmed')
    print(json.dumps(dict(utc=utc(), verified=step, window=owner())))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('serial')
    parser.add_argument('pid', type=int)
    parser.add_argument('name')
    parser.add_argument('step', choices=(
        'start', 'ready', 'open', 'request', 'confirm', 'stop',
    ))
    args = parser.parse_args()
    if not re.fullmatch('[A-Za-z0-9]+', args.serial):
        raise ValueError('Explicit device serial required')
    act(args.serial, args.pid, args.name, args.step)
