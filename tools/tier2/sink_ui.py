"""Guard Mirax actions using the assigned phone's current UI."""

import argparse
import json
import os
import re
import stat
import subprocess
import sys
import time
from datetime import UTC, datetime
from typing import Final
from xml.etree.ElementTree import fromstring

import uiautomator2 as u2

PKG: Final[str] = 'me.trinitrix.mirax'
HOME: Final[str] = 'MainActivity'
PICTURE: Final[str] = 'PictureActivity'
START: Final[str] = 'Broadcast off. Activate to start broadcast.'
STOP: Final[str] = 'Broadcast on. Activate to stop broadcast.'
END: Final[str] = 'End connection'
ASK: Final[str] = 'End this Miracast connection?'
HANDLE: Final[str] = 'Open projection controls'
SETTINGS: Final[str] = 'Other settings'
DEBUG: Final[str] = 'Show debug info'
CLOSE: Final[str] = 'Close control panel'
WAITING: Final[str] = 'Preparing gesture protection…'
MATTER_WAITING: Final[str] = 'Matter status: Waiting for Connection'
INVITE: Final[str] = 'Windows · Press Win + K'
BUTTON: Final[str] = 'android.widget.Button'
SWITCH: Final[str] = 'android.widget.Switch'
OVERLAY_ACTIONS: Final[tuple[str, ...]] = (
    'open', 'settings', 'enable', 'collapse',
)


class OverlayGuardError(RuntimeError):
    """Reject an unproven action without logging observed UI contents."""


def utc() -> str:
    """Return the current host clock reading."""
    return datetime.now(UTC).isoformat()


def tap_point(rect: dict[str, int], size: tuple[int, int]) -> tuple[int, int]:
    """Reject empty or off-screen nodes instead of guessing a tap point."""
    x, y, r, b = (rect[k] for k in ('left', 'top', 'right', 'bottom'))
    if not (0 <= x < r <= size[0] and 0 <= y < b <= size[1]):
        raise ValueError('Invalid visible bounds')
    return ((x + r) // 2, (y + b) // 2)


def run_adb(serial: str, *args: str, timeout: float = 8) -> str:
    """Run an assigned-device command without inheriting the control pipe."""
    return subprocess.run(
        ['adb', '-s', serial, *args], stdin=subprocess.DEVNULL,
        capture_output=True, text=True, encoding='utf-8', check=True,
        timeout=timeout,
    ).stdout.strip()


def overlay_owner(serial: str, pid: int) -> str:
    """Require a sole user-0 PictureActivity focus on display zero."""
    if (pid <= 0 or run_adb(serial, 'get-serialno') != serial or
            run_adb(serial, 'shell', 'am', 'get-current-user') != '0' or
            run_adb(serial, 'shell', 'pidof', PKG) != str(pid)):
        raise OverlayGuardError('Overlay owner identity changed')
    raw = run_adb(serial, 'shell', 'dumpsys window displays | '
                  'grep -E "Display: mDisplayId=|mCurrentFocus="')
    display: str | None = None
    focused: list[tuple[str | None, str]] = []
    for line in raw.splitlines():
        line = line.strip()
        match = re.fullmatch(r'Display: mDisplayId=([0-9]+)(?: .*)?', line)
        if match:
            display = match[1]
        elif (line.startswith('mCurrentFocus=') and
              line != 'mCurrentFocus=null'):
            focused.append((display, line))
    if len(focused) != 1 or focused[0][0] != '0':
        raise OverlayGuardError('No unique default display focus')
    window = focused[0][1]
    pkg = re.escape(PKG)
    if not re.fullmatch(
        rf'mCurrentFocus=Window\{{[0-9a-f]+ u0 {pkg}/(?:{pkg})?'
        r'\.ui\.projection\.PictureActivity\}', window,
    ):
        raise OverlayGuardError('No owned PictureActivity')
    return window


def require_unobscured(
    device: u2.Device, attr: str, label: str, cls: str, bounds: dict[str, int],
) -> None:
    """Cross-check the target and reject intersecting accessibility windows."""
    roots = list(fromstring(device.dump_hierarchy(root_in_active=False)))
    x, y, r, b = (bounds[k] for k in ('left', 'top', 'right', 'bottom'))
    rect = f'[{x},{y}][{r},{b}]'
    matches = [root for root in roots for node in root.iter('node') if (
        node.get('package') == PKG and node.get(attr) == label and
        node.get('class') == cls and node.get('clickable') == 'true' and
        node.get('bounds') == rect
    )]
    if len(matches) != 1:
        raise OverlayGuardError('Target not visible in one window')
    for root in roots:
        if root is matches[0]:
            continue
        box = re.fullmatch(r'\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]',
                           root.get('bounds', ''))
        if not box:
            raise OverlayGuardError('Unknown window bounds')
        l2, t2, r2, b2 = map(int, box.groups())
        if max(x, l2) < min(r, r2) and max(y, t2) < min(b, b2):
            raise OverlayGuardError('Another window overlaps the target')


def overlay_target(
    device: u2.Device, target: u2.UiObject, label: str, *, text: bool = False,
    checked: bool | None = None,
) -> tuple[dict[str, object], tuple[int, int]]:
    """Read a unique, fully visible target and whitelist its receipt fields."""
    if target.count != 1:
        raise OverlayGuardError('No unique overlay target')
    info: dict[str, object] = target.info
    field = 'text' if text else 'contentDescription'
    cls = info.get('className')
    if not (info.get('packageName') == PKG and info.get(field) == label and
            info.get('clickable') is True and info.get('enabled') is True and
            isinstance(cls, str) and re.fullmatch(r'[\w.$]+', cls, re.ASCII)):
        raise OverlayGuardError('Overlay target not usable')
    if checked is not None and not (
        cls == SWITCH and info.get('checkable') is True and
        info.get('checked') is checked
    ):
        raise OverlayGuardError('Unexpected debug switch state')
    visible = info.get('visibleBounds')
    if (not isinstance(visible, dict) or info.get('bounds') != visible or
            info.get('visibleToUser') is False):
        raise OverlayGuardError('Overlay target is clipped or hidden')
    bounds: dict[str, int] = {}
    for key in ('left', 'top', 'right', 'bottom'):
        coord: object = visible.get(key)
        if type(coord) is not int:
            raise OverlayGuardError('Invalid overlay bounds')
        bounds[key] = coord
    point = tap_point(bounds, device.window_size())
    require_unobscured(
        device, 'text' if text else 'content-desc', label, cls, bounds,
    )
    node: dict[str, object] = {
        'packageName': PKG, 'className': cls, field: label,
        'clickable': True, 'enabled': True,
        'bounds': bounds, 'visibleBounds': bounds,
    }
    if checked is not None:
        node.update(checkable=True, checked=checked)
    return node, point


def observe_overlay(serial: str, pid: int) -> None:
    """Run four separately authorized actions over the inherited pipe."""
    stdin = sys.stdin
    if stdin.isatty() or not stat.S_ISFIFO(os.fstat(stdin.fileno()).st_mode):
        raise OverlayGuardError('Overlay authorization requires a pipe')
    window = overlay_owner(serial, pid)
    device = u2.connect(serial)
    handle = device(packageName=PKG, description=HANDLE)
    settings = device(packageName=PKG, text=SETTINGS, clickable=True)
    debug = device(packageName=PKG, description=DEBUG)
    close = device(packageName=PKG, description=CLOSE)
    end = device(packageName=PKG, text=END, className=BUTTON)
    ask = device(packageName=PKG, text=ASK)
    confirm = device(
        packageName=PKG, text=END, resourceId='android:id/button1',
    )
    waiting = device(packageName=PKG, text=WAITING)

    def panel(opened: bool) -> None:
        if (ask.count or confirm.count or waiting.count or
                end.count != int(opened) or close.count != int(opened) or
                handle.count != int(not opened) or
                (not opened and (debug.count or settings.count))):
            raise OverlayGuardError('Unexpected panel or confirmation state')

    def owner_unchanged() -> None:
        if overlay_owner(serial, pid) != window:
            raise OverlayGuardError('Overlay window changed')

    def emit(**fields: object) -> None:
        print(json.dumps(dict(**fields, window=window, pid=pid, utc=utc()),
                         separators=(',', ':')), flush=True)

    for step, target, label in zip(
        OVERLAY_ACTIONS, (handle, settings, debug, close),
        (HANDLE, SETTINGS, DEBUG, CLOSE), strict=True,
    ):
        def probe() -> tuple[dict[str, object], tuple[int, int]]:
            panel(step != 'open')
            if step == 'settings' and debug.count:
                raise OverlayGuardError('Settings is already open')
            if step == 'collapse':
                overlay_target(device, debug, DEBUG, checked=True)
            return overlay_target(
                device, target, label, text=step == 'settings',
                checked=False if step == 'enable' else None,
            )

        before = probe()
        owner_unchanged()
        emit(ready=step, node=before[0])
        go = re.fullmatch(fr'GO {step} ([0-9]+)\n'.encode('ascii'),
                          stdin.buffer.readline(64))
        if not go:
            raise OverlayGuardError('Invalid overlay authorization')
        deadline = int(go[1]) * 1_000_000
        remaining = deadline - time.time_ns()
        if not 0 < remaining <= 5_000_000_000:
            raise OverlayGuardError('Overlay authorization out of time')
        cutoff = time.monotonic_ns() + remaining
        if probe() != before:
            raise OverlayGuardError('Overlay target changed')
        owner_unchanged()
        remaining = min(deadline - time.time_ns(),
                        cutoff - time.monotonic_ns())
        if remaining <= 0:
            raise OverlayGuardError('Overlay authorization expired')
        run_adb(serial, 'shell', 'input', 'tap', *map(str, before[1]),
                timeout=remaining / 1_000_000_000)

        # Opening may wait for the Activity's gesture release callback.
        if step == 'open' and not end.wait(timeout=6):
            raise OverlayGuardError('Open did not reveal the panel')
        panel(step != 'collapse')
        if step == 'open' and debug.count:
            raise OverlayGuardError('Open did not show the primary panel')
        if step in ('settings', 'enable'):
            overlay_target(device, debug, DEBUG, checked=step == 'enable')
        elif step == 'collapse':
            overlay_target(device, handle, HANDLE)
        owner_unchanged()
        if step == 'enable':
            emit(verified=step, checked=True)
        else:
            emit(verified=step)


def bounds_inside(rect: object, size: tuple[int, int]) -> bool:
    """Check on-screen bounds without raising on optional observation."""
    if not isinstance(rect, dict):
        return False
    try:
        coords = [rect[key] for key in ('left', 'top', 'right', 'bottom')]
    except KeyError:
        return False
    if any(type(coord) is not int for coord in coords):
        return False
    x, y, r, b = coords
    return 0 <= x < r <= size[0] and 0 <= y < b <= size[1]


def visible_unique(device: u2.Device, target: u2.UiObject) -> bool:
    """Accept one fully visible node owned by this package."""
    if target.count != 1:
        return False
    info = target.info
    return (
        info.get('packageName') == PKG and
        info.get('bounds') == info.get('visibleBounds') and
        bounds_inside(info.get('visibleBounds'), device.window_size()) and
        info.get('visibleToUser') is not False
    )


def act(serial: str, pid: int, name: str, step: str) -> None:
    """Only operate one live, named application process and verified window."""
    if step == 'observe-overlay':
        observe_overlay(serial, pid)
        return

    def adb(*args: str) -> str:
        return run_adb(serial, *args)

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
    if step == 'ready':
        try:
            matter = device(packageName=PKG, description=MATTER_WAITING)
            invite = device(packageName=PKG, text=INVITE)
            listening = bool(visible_unique(device, matter) and
                             visible_unique(device, invite))
        except Exception as error:
            listening = False
            print(f'Optional ready observation failed '
                  f'({type(error).__name__})', file=sys.stderr, flush=True)
        if owner() != original:
            raise RuntimeError('Window changed')
        print(json.dumps(dict(utc=utc(), window=original, pid=pid, step=step,
                              serial=serial, sinkName=name,
                              listening=listening, node=info)), flush=True)
        return
    print(json.dumps(dict(utc=utc(), window=original, pid=pid, step=step,
                          node=info)), flush=True)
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
        'observe-overlay',
    ))
    args = parser.parse_args()
    if not re.fullmatch('[A-Za-z0-9]+', args.serial):
        raise ValueError('Explicit device serial required')
    try:
        act(args.serial, args.pid, args.name, args.step)
    except OverlayGuardError as error:
        raise SystemExit(str(error)) from None
    except Exception as error:
        if args.step != 'observe-overlay':
            raise
        raise SystemExit(
            f'Overlay observation failed ({type(error).__name__})',
        ) from None
