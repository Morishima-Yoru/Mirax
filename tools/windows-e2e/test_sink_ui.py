"""Exercise the phone action and pipe guards without a device or network."""

import io
import json
import os
import re
import runpy
import subprocess
import unittest
from collections.abc import Callable
from contextlib import ExitStack, redirect_stderr, redirect_stdout
from types import SimpleNamespace
from typing import Final
from unittest.mock import patch
from xml.etree.ElementTree import Element, SubElement, fromstring, tostring

import sink_ui

SERIAL: Final[str] = 'FAKESERIAL'
PID: Final[int] = 42
NOW: Final[int] = 1_800_000_000_000
PKG: Final[str] = 'me.trinitrix.mirax'
WINDOW: Final[str] = (
    f'mCurrentFocus=Window{{abc42 u0 {PKG}/.ui.projection.PictureActivity}}'
)
HOME_WINDOW: Final[str] = (
    f'mCurrentFocus=Window{{abc42 u0 {PKG}/.MainActivity}}'
)
DASHBOARD_DEADLINE_MS: Final[str] = '100999'
DASHBOARD_TAP: Final[str] = (
    'read -r up rest < /proc/uptime || exit 1; '
    'case "$up" in *.[0123456789][0123456789]) ;; *) exit 1;; esac; '
    'sec=${up%.*}; '
    'case "$sec" in ""|0?*|??????????*|*[!0123456789]*) exit 1;; esac; '
    'test "$sec" -lt 100 && exec input -d 0 tap 20 20'
)
BROADCAST_OFF: Final[str] = 'Broadcast off. Activate to start broadcast.'
BROADCAST_ON: Final[str] = 'Broadcast on. Activate to stop broadcast.'
IDLE: Final[str] = (
    'curState=InactiveState\nmWifiP2pInfo groupFormed: false '
    'isGroupOwner: false groupOwnerIpAddress: none\nmGroup null'
)
MATTER_WAITING: Final[str] = 'Matter status: Waiting for Connection'
INVITE: Final[str] = 'Windows · Press Win + K'
STEPS: Final[tuple[str, ...]] = ('open', 'settings', 'enable', 'collapse')
SELECTORS: Final[dict[str, tuple[str, str, str]]] = {
    'open': ('contentDescription', 'Open projection controls', 'ImageButton'),
    'settings': ('text', 'Other settings', 'Button'),
    'enable': ('contentDescription', 'Show debug info', 'Switch'),
    'collapse': ('contentDescription', 'Close control panel', 'Button'),
    'end': ('text', 'End connection', 'Button'),
    'ask': ('text', 'End this Miracast connection?', 'TextView'),
    'heading': ('text', 'Other settings', 'TextView'),
    'cover': ('text', 'Preparing gesture protection…', 'TextView'),
    'toggle': ('contentDescription', BROADCAST_ON, 'Switch'),
    'sink': ('text', 'Fake Mirax', 'TextView'),
    'matter': ('contentDescription', MATTER_WAITING, 'TextView'),
    'invite': ('text', INVITE, 'TextView'),
}


class FakeTarget:
    """Expose the exact matching, counting and info used by UiObject."""

    def __init__(self, phone: FakePhone, selector: dict[str, object]) -> None:
        self.phone = phone
        self.selector = {
            'contentDescription' if key == 'description' else key: value
            for key, value in selector.items()
        }

    @property
    def matches(self) -> list[dict[str, object]]:
        """Query the current fake nodes, not a cached page."""
        if (MATTER_WAITING in self.selector.values() or
                INVITE in self.selector.values()):
            if self.phone.observe_error is not None:
                raise self.phone.observe_error()
            if self.phone.lose_owner_on_optional:
                self.phone.window = WINDOW
        return [node for node in self.phone.nodes() if all(
            node.get(key) == value for key, value in self.selector.items()
        )]

    @property
    def count(self) -> int:
        """Return the current match count."""
        return len(self.matches)

    @property
    def info(self) -> dict[str, object]:
        """Return the first node just as a target info call does."""
        return self.matches[0]

    def wait(self, *, timeout: float) -> bool:
        """Resolve deterministically when already visible."""
        return bool(self.count)


class FakePhone:
    """Model only the intended controls and possible obstructions."""

    def __init__(self) -> None:
        self.page = 'closed'
        self.checked = False
        self.window = WINDOW
        self.user = '0'
        self.serial = SERIAL
        self.pid = str(PID)
        self.display = 0
        self.second_focus = 'null'
        self.power = 'mWakefulness=Awake'
        self.policy = ('showing=false\ninputRestricted=false\n'
                       'occluded=false\nscreenState=SCREEN_STATE_ON')
        self.group = IDLE
        self.uptime: str | None = '99.99'
        self.broadcast = True
        self.after_tap: Callable[[], None] = lambda: None
        self.alter: dict[str, dict[str, object]] = {}
        self.duplicate = ''
        self.obscured = False
        self.dialog = False
        self.waiting = False
        self.ignore_tap = ''
        self.fail_tap = False
        self.taps: list[tuple[int, int]] = []
        self.tap_timeouts: list[float] = []
        self.explicit_display_taps = 0
        self.lose_owner_on_optional = False
        self.observe_error: type[BaseException] | None = None

    def __call__(self, **selector: object) -> FakeTarget:
        return FakeTarget(self, selector)

    def nodes(self) -> list[dict[str, object]]:
        """Expose only the nodes for the current page."""
        names = {
            'closed': ['open'],
            'panel': ['collapse', 'end', 'settings'],
            'settings': ['collapse', 'end', 'enable', 'heading'],
            'home': ['toggle', 'sink', 'matter', 'invite'],
        }[self.page]
        if self.dialog:
            names.append('ask')
        if self.waiting:
            names.append('cover')
        if self.duplicate in names:
            names.append(self.duplicate)
        result: list[dict[str, object]] = []
        for name in names:
            key, value, cls = SELECTORS[name]
            if name == 'toggle' and not self.broadcast:
                value = BROADCAST_OFF
            slot = list(SELECTORS).index(name) % 8
            x = 10 + 40 * slot
            bounds = dict(left=x, top=10, right=x + 20, bottom=30)
            node: dict[str, object] = {
                'packageName': PKG, 'className': f'android.widget.{cls}',
                'text': 'private UI text', 'contentDescription': '',
                'resourceId': '', 'clickable': name in (*STEPS, 'end',
                                                        'toggle'),
                'enabled': True, 'checkable': name in ('enable', 'toggle'),
                'checked': ((name == 'enable' and self.checked) or
                            (name == 'toggle' and self.broadcast)),
                'bounds': bounds, 'visibleBounds': bounds.copy(), key: value,
            }
            node.update(self.alter.get(name, {}))
            result.append(node)
        return result

    def dump_hierarchy(self, *, root_in_active: bool = False) -> str:
        """Give hierarchy checks an independently visible overlay window."""
        hierarchy = Element('hierarchy')
        root = SubElement(hierarchy, 'node', package=PKG,
                          bounds='[0,0][400,200]')
        for node in self.nodes():
            bounds = node['visibleBounds']
            assert isinstance(bounds, dict)
            SubElement(root, 'node', {
                'package': str(node['packageName']),
                'class': str(node['className']), 'text': str(node['text']),
                'content-desc': str(node['contentDescription']),
                'clickable': str(node['clickable']).lower(),
                'visible-to-user': str(
                    node.get('visibleToUser', True),
                ).lower(),
                'bounds': '[{left},{top}][{right},{bottom}]'.format_map(
                    bounds,
                ),
            })
        if self.obscured and not root_in_active:
            SubElement(hierarchy, 'node', package='other.app',
                       bounds='[8,8][32,32]', clickable='true')
        return tostring(hierarchy, encoding='unicode')

    @staticmethod
    def window_size() -> tuple[int, int]:
        """Provide the fake default display's size."""
        return (400, 200)

    def adb(self, cmd: list[str], **options: object) -> (
        subprocess.CompletedProcess[str]
    ):
        """Capture only assigned-device reads and the exact midpoint taps."""
        assert cmd[:3] == ['adb', '-s', SERIAL], cmd
        assert options['stdin'] == subprocess.DEVNULL
        args = cmd[3:]
        if args == ['get-serialno']:
            out = self.serial
        elif args == ['shell', 'am', 'get-current-user']:
            out = self.user
        elif args == ['shell', 'pidof', PKG]:
            out = self.pid
        elif args[0] == 'shell' and 'dumpsys window displays' in args[1]:
            if 'mDisplayId=' in args[1]:
                out = (f'Display: mDisplayId={self.display} (organized)\n'
                       f'  {self.window}\nDisplay: mDisplayId=2 (organized)\n'
                       f'  mCurrentFocus={self.second_focus}')
            else:
                out = self.window
        elif args[0] == 'shell' and 'dumpsys power |' in args[1]:
            out = self.power
        elif args[0] == 'shell' and 'dumpsys window policy |' in args[1]:
            out = self.policy
        elif args[0] == 'shell' and 'dumpsys wifip2p |' in args[1]:
            out = self.group
        else:
            if args == ['shell', DASHBOARD_TAP]:
                uptime = re.fullmatch(
                    r'(0|[1-9][0-9]{0,8})\.[0-9]{2}', self.uptime or '',
                )
                if uptime is None or int(uptime[1]) >= 100:
                    raise subprocess.CalledProcessError(1, cmd)
                args = ['shell', 'input', '-d', '0', 'tap', '20', '20']
            if args[:5] == ['shell', 'input', '-d', '0', 'tap']:
                self.explicit_display_taps += 1
                args = args[:2] + args[4:]
            assert args[:3] == ['shell', 'input', 'tap'], args
            xy = int(args[3]), int(args[4])
            self.taps.append(xy)
            timeout = options['timeout']
            assert isinstance(timeout, (int, float))
            self.tap_timeouts.append(timeout)
            if self.fail_tap:
                raise subprocess.TimeoutExpired(cmd, timeout)
            step = ('toggle' if self.page == 'home' else
                    STEPS[(xy[0] - 20) // 40])
            if step != self.ignore_tap:
                if step == 'toggle':
                    self.broadcast = not self.broadcast
                elif step == 'open':
                    self.page = 'panel'
                elif step == 'settings':
                    self.page = 'settings'
                elif step == 'enable':
                    self.checked = not self.checked
                else:
                    self.page = 'closed'
            self.after_tap()
            out = ''
        return subprocess.CompletedProcess(cmd, 0, out + '\n', '')


class FakeParent(io.StringIO):
    """Answer only flushed ready messages via a fake inherited pipe."""

    def __init__(self, fd: int) -> None:
        super().__init__()
        self.fd = fd
        self.buffer = SimpleNamespace(readline=self.read_go)
        self.tty = False
        self.clock = NOW
        self.reply: bytes | None = None
        self.before_go: Callable[[str], None] = lambda step: None
        self.receipts: list[dict[str, object]] = []
        self.replies: list[str] = []

    def fileno(self) -> int:
        return self.fd

    def isatty(self) -> bool:
        return self.tty

    def flush(self) -> None:
        self.receipts = [json.loads(row)
                         for row in self.getvalue().splitlines()]

    def read_go(self, size: int = -1) -> bytes:
        """Return a reply only after the child flushes its ready line."""
        row = self.receipts[-1]
        step = row['ready'] if 'ready' in row else row['step']
        assert isinstance(step, str)
        self.replies.append(step)
        self.before_go(step)
        reply = self.reply
        if reply is None:
            reply = f'GO {step} {self.clock + 5000}\n'.encode('ascii')
        return reply if size < 0 else reply[:size]


class OverlayTests(unittest.TestCase):
    """Assert action admission, step receipts and legacy isolation."""

    def setUp(self) -> None:
        stack = ExitStack()
        self.addCleanup(stack.close)
        reader, writer = os.pipe()
        stack.callback(os.close, writer)
        stack.callback(os.close, reader)
        self.phone = FakePhone()
        self.parent = FakeParent(reader)
        self.connect = stack.enter_context(patch.object(
            sink_ui.u2, 'connect', return_value=self.phone,
        ))
        stack.enter_context(patch.object(subprocess, 'run', self.phone.adb))
        stack.enter_context(patch('sys.stdin', self.parent))
        stack.enter_context(patch('time.time_ns', self.time_ns))
        stack.enter_context(redirect_stdout(self.parent))

    def time_ns(self) -> int:
        """Supply fake UTC milliseconds to the deadline guard."""
        return self.parent.clock * 1_000_000

    def run_overlay(self) -> None:
        """Drive only the new code path."""
        sink_ui.act(SERIAL, PID, 'Fake Mirax', 'observe-overlay')

    def test_four_authorized_taps_and_exact_receipts(self) -> None:
        self.run_overlay()
        self.connect.assert_called_once_with(SERIAL)
        self.assertEqual(self.parent.replies, list(STEPS))
        self.assertEqual(
            self.phone.taps, [(20, 20), (60, 20), (100, 20), (140, 20)],
        )
        self.assertTrue(all(0 < t <= 5 for t in self.phone.tap_timeouts))
        self.assertTrue(self.phone.checked)
        self.assertEqual(self.phone.page, 'closed')
        self.assertNotIn('private UI text', self.parent.getvalue())
        self.assertEqual(len(self.parent.receipts), 8)
        for step, ready, verified in zip(
            STEPS, self.parent.receipts[::2], self.parent.receipts[1::2],
            strict=True,
        ):
            self.assertEqual(set(ready), {'ready', 'window', 'pid', 'node',
                                          'utc'})
            fields = {'verified', 'window', 'pid', 'utc'}
            if step == 'enable':
                fields.add('checked')
            self.assertEqual(set(verified), fields)
            self.assertEqual(ready['ready'], step)
            self.assertEqual(verified['verified'], step)
            for receipt in (ready, verified):
                self.assertEqual(receipt['window'], WINDOW)
                self.assertEqual(receipt['pid'], PID)
        self.assertIs(self.parent.receipts[5]['checked'], True)
        for line in self.parent.getvalue().splitlines():
            self.assertEqual(line, json.dumps(json.loads(line),
                                              separators=(',', ':')))

    def test_rejects_wrong_switch_without_touching_it(self) -> None:
        for override in ({'checked': True}, {'checkable': False},
                         {'packageName': 'other.app'},
                         {'className': 'android.widget.CheckBox'}):
            with self.subTest(override=override):
                self.phone.page = 'closed'
                self.phone.taps.clear()
                self.phone.alter['enable'] = override
                with self.assertRaises(RuntimeError):
                    self.run_overlay()
                self.assertEqual(self.phone.taps, [(20, 20), (60, 20)])

    def test_rechecks_owner_after_go(self) -> None:
        for key, value in (
            ('serial', 'OTHER'), ('user', '10'), ('pid', '43'),
            ('window', WINDOW.replace('abc42', 'bbb33')),
            ('window', WINDOW.replace('u0 ', 'u10 ')),
            ('display', 1), ('second_focus', 'Window{a u0 other/.Home}'),
        ):
            with self.subTest(key=key, value=value):
                original = getattr(self.phone, key)
                self.parent.replies.clear()
                self.parent.before_go = lambda step: setattr(
                    self.phone, key, value,
                )
                with self.assertRaises((RuntimeError, ValueError)):
                    self.run_overlay()
                self.assertEqual(self.parent.replies, ['open'])
                self.assertEqual(self.phone.taps, [])
                setattr(self.phone, key, original)

    def test_rejects_moved_or_ambiguous_target_after_go(self) -> None:
        moved = dict(left=11, top=10, right=31, bottom=30)
        for key, value in (
            ('alter', {'open': {'bounds': moved, 'visibleBounds': moved}}),
            ('duplicate', 'open'), ('obscured', True), ('dialog', True),
            ('waiting', True),
        ):
            with self.subTest(key=key):
                original = getattr(self.phone, key)
                self.parent.replies.clear()
                self.parent.before_go = lambda step: setattr(
                    self.phone, key, value,
                )
                with self.assertRaises(RuntimeError):
                    self.run_overlay()
                self.assertEqual(self.parent.replies, ['open'])
                self.assertEqual(self.phone.taps, [])
                setattr(self.phone, key, original)

    def test_wrong_go_is_not_retried(self) -> None:
        for reply in (
            b'', f'GO wrong {NOW + 1000}\n'.encode(),
            f'GO settings {NOW + 1000}\n'.encode(),
            f'RETRY open {NOW + 1000}\n'.encode(),
            f'GO open {NOW}\n'.encode(),
            f'GO open {NOW + 5001}\n'.encode(),
            f'GO open {NOW + 1000}\r\n'.encode(),
            f'GO open {NOW + 1000}'.encode(),
        ):
            with self.subTest(reply=reply):
                self.parent.reply = reply
                self.parent.replies.clear()
                with self.assertRaises((ValueError, RuntimeError)):
                    self.run_overlay()
                self.assertEqual(self.parent.replies, ['open'])
                self.assertEqual(self.phone.taps, [])

    def test_go_expiring_during_recheck_cannot_tap(self) -> None:
        def expire_on_fresh_read(cmd: list[str], **kwargs: object) -> (
            subprocess.CompletedProcess[str]
        ):
            if self.parent.replies:
                self.parent.clock = NOW + 5000
            return self.phone.adb(cmd, **kwargs)

        with patch.object(subprocess, 'run', expire_on_fresh_read):
            with self.assertRaises((ValueError, RuntimeError)):
                self.run_overlay()
        self.assertEqual(self.parent.replies, ['open'])
        self.assertEqual(self.phone.taps, [])

    def test_tty_and_non_pipe_refused_before_connecting(self) -> None:
        self.parent.tty = True
        with self.assertRaises((ValueError, RuntimeError)):
            self.run_overlay()
        self.parent.tty = False
        with open(os.devnull, 'rb') as non_pipe:
            self.parent.fd = non_pipe.fileno()
            with self.assertRaises((ValueError, RuntimeError)):
                self.run_overlay()
        self.connect.assert_not_called()
        self.assertEqual(self.parent.getvalue(), '')
        self.assertEqual(self.phone.taps, [])

    def test_initial_panel_or_clipped_handle_is_not_admitted(self) -> None:
        self.phone.page = 'panel'
        with self.assertRaises(RuntimeError):
            self.run_overlay()
        self.phone.page = 'closed'
        self.phone.alter['open'] = {
            'visibleBounds': dict(left=15, top=10, right=30, bottom=30),
        }
        with self.assertRaises((RuntimeError, ValueError)):
            self.run_overlay()
        self.assertEqual(self.parent.getvalue(), '')
        self.assertEqual(self.phone.taps, [])

    def test_unverified_enable_never_proceeds_to_collapse(self) -> None:
        self.phone.ignore_tap = 'enable'
        with self.assertRaises(RuntimeError):
            self.run_overlay()
        self.assertEqual(self.parent.replies, list(STEPS[:3]))
        self.assertEqual(self.phone.taps, [(20, 20), (60, 20), (100, 20)])
        self.assertNotIn('"verified":"enable"', self.parent.getvalue())

    def test_collapse_requires_debug_still_checked_after_go(self) -> None:
        def uncheck_before_collapse(step: str) -> None:
            if step == 'collapse':
                self.phone.checked = False

        self.parent.before_go = uncheck_before_collapse
        with self.assertRaises(RuntimeError):
            self.run_overlay()
        self.assertEqual(self.parent.replies, list(STEPS))
        self.assertEqual(self.phone.taps, [(20, 20), (60, 20), (100, 20)])
        self.assertNotIn('"verified":"collapse"', self.parent.getvalue())

    def test_failed_dispatch_is_never_retried(self) -> None:
        self.phone.fail_tap = True
        with self.assertRaises(subprocess.TimeoutExpired):
            self.run_overlay()
        self.assertEqual(self.phone.taps, [(20, 20)])
        self.assertEqual(self.parent.replies, ['open'])
        self.assertEqual(len(self.parent.receipts), 1)

    def test_legacy_open_has_the_same_receipts_and_needs_no_go(self) -> None:
        self.parent.tty = True
        sink_ui.act(SERIAL, PID, 'Fake Mirax', 'open')
        first, dispatched, verified = map(json.loads,
                                          self.parent.getvalue().splitlines())
        self.assertEqual(set(first), {'utc', 'window', 'pid', 'step', 'node'})
        self.assertEqual(first['step'], 'open')
        self.assertEqual(set(dispatched), {'utc', 'dispatched'})
        self.assertEqual(dispatched['dispatched'], 'open')
        self.assertEqual(set(verified), {'utc', 'verified', 'window'})
        self.assertEqual(verified['verified'], 'open')
        self.assertEqual(self.phone.taps, [(20, 20)])
        self.assertEqual(self.parent.replies, [])


class DashboardTests(unittest.TestCase):
    """Exercise guarded dashboard actions and read-only readiness."""

    def setUp(self) -> None:
        stack = ExitStack()
        self.addCleanup(stack.close)
        reader, writer = os.pipe()
        stack.callback(os.close, writer)
        stack.callback(os.close, reader)
        self.phone = FakePhone()
        self.phone.page = 'home'
        self.phone.window = HOME_WINDOW
        self.parent = FakeParent(reader)
        self.parent.tty = True
        self.errors = io.StringIO()
        stack.enter_context(patch.object(
            sink_ui.u2, 'connect', return_value=self.phone,
        ))
        stack.enter_context(patch.object(subprocess, 'run', self.phone.adb))
        stack.enter_context(patch('sys.stdin', self.parent))
        stack.enter_context(patch(
            'time.time_ns', lambda: self.parent.clock * 1_000_000,
        ))
        stack.enter_context(redirect_stdout(self.parent))
        stack.enter_context(redirect_stderr(self.errors))

    def run_dashboard(self, step: str = 'start') -> None:
        """Run one guarded step with the original window and deadline."""
        sink_ui.act(SERIAL, PID, 'Fake Mirax', step, dashboard_window='abc42',
                    dashboard_deadline_ms=DASHBOARD_DEADLINE_MS)

    def before_tap(self) -> None:
        """Set up a guarded action with broadcast off and a pipe."""
        self.phone.broadcast = False
        self.parent.tty = False

    def assert_not_tapped(self, *, ready: bool = False) -> None:
        """Check that the action did not escape the requested boundary."""
        self.assertEqual(self.phone.taps, [])
        self.assertEqual(self.parent.replies, ['start'] if ready else [])
        self.assertEqual(len(self.parent.getvalue().splitlines()), int(ready))

    def test_guarded_start_and_stop_verify_checked(self) -> None:
        self.before_tap()
        self.phone.group = IDLE.replace('InactiveState', 'P2pDisabledState')
        self.phone.window = (
            f'mCurrentFocus=Window{{abc42 u0 {PKG}/{PKG}.MainActivity}}'
        )
        for step, checked, label in (
            ('start', False, BROADCAST_OFF), ('stop', True, BROADCAST_ON),
        ):
            with self.subTest(step=step):
                def before_go(action: str) -> None:
                    self.assertEqual(action, step)
                    self.assertEqual(self.phone.taps, [])
                    self.assertEqual(len(self.parent.receipts), 1)

                self.parent.before_go = before_go
                self.run_dashboard(step)
                first, sent, verified = map(
                    json.loads, self.parent.getvalue().splitlines(),
                )
                fields = {'utc', 'window', 'pid', 'step', 'node'}
                if step == 'stop':
                    fields.update({'serial', 'sinkName', 'waiting', 'winK',
                                   'listening'})
                self.assertEqual(set(first), fields)
                self.assertEqual(first['step'], step)
                self.assertEqual(first['pid'], PID)
                self.assertEqual(first['window'], self.phone.window)
                self.assertEqual(first['node']['className'],
                                 'android.widget.Switch')
                self.assertEqual(first['node']['contentDescription'], label)
                self.assertIs(first['node']['checked'], checked)
                self.assertEqual(set(sent), {'utc', 'dispatched'})
                self.assertEqual(sent['dispatched'], step)
                self.assertEqual(set(verified), {
                    'utc', 'verified', 'window', 'checked',
                })
                self.assertEqual(verified['verified'], step)
                self.assertEqual(verified['window'], first['window'])
                self.assertIs(verified['checked'], not checked)
                self.assertIs(self.phone.broadcast, not checked)
                self.assertEqual(self.phone.taps, [(20, 20)])
                self.assertEqual(self.parent.replies, [step])
                self.parent.seek(0)
                self.parent.truncate(0)
                self.parent.replies.clear()
                self.phone.taps.clear()
                self.phone.group = IDLE
        self.assertEqual(self.phone.explicit_display_taps, 2)
        self.assertEqual(len(self.phone.tap_timeouts), 2)
        self.assertTrue(all(0 < t <= 5 for t in self.phone.tap_timeouts))

    def test_guarded_start_rejects_missing_or_invalid_go(self) -> None:
        self.before_tap()
        for reply in (b'', f'GO stop {NOW + 1}\n'.encode(),
                      f'GO start {NOW}\n'.encode(),
                      f'GO start {NOW + 5001}\n'.encode(),
                      f'GO start {NOW + 1}'.encode()):
            with self.subTest(reply=reply):
                self.parent.reply = reply
                with self.assertRaises(RuntimeError):
                    self.run_dashboard()
                self.assert_not_tapped(ready=True)
                self.parent.seek(0)
                self.parent.truncate(0)
                self.parent.replies.clear()

    def test_guarded_start_rejects_tty(self) -> None:
        self.phone.broadcast = False
        with self.assertRaises(RuntimeError):
            self.run_dashboard()
        self.assert_not_tapped()

    def test_guarded_admission_rejects_ambiguous_owner_or_target(self) -> None:
        self.before_tap()
        for key, value in (
            ('serial', 'OTHER'), ('pid', '42 43'), ('user', '10'),
            ('window', HOME_WINDOW.replace('abc42', 'bbb33')),
            ('window', HOME_WINDOW.replace('.MainActivity', '.OtherActivity')),
            ('window', HOME_WINDOW.replace('u0 ', 'u10 ')),
            ('display', 2), ('second_focus', 'Window{a u0 other/.Home}'),
            ('group', IDLE + '\nmGroup network: DIRECT-other'),
            ('group', IDLE.replace('groupFormed: false', 'groupFormed: true')),
            ('group', IDLE.replace('InactiveState', 'GroupCreatedState')),
            ('policy', 'showing=true\ninputRestricted=false'),
            ('power', 'mWakefulness=Awake\nmWakefulness=Dozing'),
            ('duplicate', 'sink'), ('duplicate', 'toggle'),
            ('alter', {'toggle': {'checked': True}}),
            ('alter', {'toggle': {'checkable': False}}),
            ('alter', {'toggle': {'enabled': False}}),
            ('alter', {'toggle': {'visibleBounds': dict(
                left=15, top=10, right=30, bottom=30)}}),
            ('obscured', True),
        ):
            with self.subTest(key=key, value=value):
                original = getattr(self.phone, key)
                setattr(self.phone, key, value)
                try:
                    with self.assertRaises(RuntimeError):
                        self.run_dashboard()
                    self.assert_not_tapped()
                finally:
                    setattr(self.phone, key, original)

    def test_guarded_stop_uses_fresh_probe_without_waiting(self) -> None:
        """Use one fresh On count instead of a preliminary wait."""
        self.parent.tty = False
        self.parent.reply = f'GO stop {NOW + 4000}\n'.encode('ascii')
        wait = FakeTarget.wait
        count = FakeTarget.count.fget
        assert count is not None
        initial_counts = 0

        def initial_on(target: FakeTarget) -> bool:
            return (not self.parent.receipts and
                    target.selector.get('contentDescription') == BROADCAST_ON)

        def wait_without_initial_on(target: FakeTarget, *,
                                    timeout: float) -> bool:
            return not initial_on(target) and wait(target, timeout=timeout)

        def count_target(target: FakeTarget) -> int:
            nonlocal initial_counts
            if initial_on(target):
                initial_counts += 1
            return count(target)

        def before_go(step: str) -> None:
            self.assertEqual(step, 'stop')
            self.assertEqual(len(self.parent.receipts), 1)
            self.assertEqual(self.phone.taps, [])

        self.parent.before_go = before_go
        with (
            patch.object(FakeTarget, 'wait', wait_without_initial_on),
            patch.object(FakeTarget, 'count', property(count_target)),
        ):
            self.run_dashboard('stop')

        row, sent, verified = self.parent.receipts
        self.assertEqual(initial_counts, 1)
        self.assertEqual(row['window'], HOME_WINDOW)
        self.assertEqual(row['pid'], PID)
        self.assertEqual(row['serial'], SERIAL)
        self.assertEqual(row['sinkName'], 'Fake Mirax')
        self.assertIs(row['listening'], True)
        self.assertEqual(sent['dispatched'], 'stop')
        self.assertEqual(verified['verified'], 'stop')
        self.assertIs(verified['checked'], False)
        self.assertEqual(self.phone.taps, [(20, 20)])
        self.assertEqual(self.parent.replies, ['stop'])

    def test_guarded_stop_rechecks_owner_before_go(self) -> None:
        self.parent.tty = False
        for key, value in (
            ('window', HOME_WINDOW.replace('abc42', 'bbb33')),
            ('pid', '43'),
        ):
            with self.subTest(key=key, value=value):
                original = getattr(self.phone, key)
                calls = 0

                def drift_after_owner2(
                    cmd: list[str], **kwargs: object,
                ) -> subprocess.CompletedProcess[str]:
                    nonlocal calls
                    calls += 1
                    # owner1 (1-7) and owner2 (8-10) run first; drift only
                    # once the pre-GO recheck starts, so the first row is
                    # already flushed.
                    if calls > 10:
                        setattr(self.phone, key, value)
                    return self.phone.adb(cmd, **kwargs)

                with patch.object(subprocess, 'run', drift_after_owner2):
                    with self.assertRaises(RuntimeError):
                        self.run_dashboard('stop')
                setattr(self.phone, key, original)
                self.assertEqual(self.phone.taps, [])
                self.assertEqual(self.parent.replies, [])
                self.assertEqual(len(self.parent.getvalue().splitlines()), 1)
                self.parent.seek(0)
                self.parent.truncate(0)
                self.parent.replies.clear()

    def test_guarded_rechecks_target_before_go(self) -> None:
        self.before_tap()
        moved = dict(left=11, top=10, right=31, bottom=30)
        for key, value in (
            ('alter', {'sink': {'text': 'Fake Mirax extra'}}),
            ('alter', {'toggle': {'bounds': moved, 'visibleBounds': moved}}),
            ('alter', {'toggle': {'checked': True}}), ('obscured', True),
        ):
            with self.subTest(key=key, value=value):
                original = getattr(self.phone, key)
                reads = 0
                armed = self.phone.nodes

                def drift_on_prego_probe() -> list[dict[str, object]]:
                    # The first probe reads nodes 8 times before owner2;
                    # drift only when the pre-GO probe re-reads them.
                    nonlocal reads
                    reads += 1
                    if reads > 8:
                        setattr(self.phone, key, value)
                    return armed()

                self.phone.nodes = (  # type: ignore[method-assign]
                    drift_on_prego_probe
                )
                try:
                    with self.assertRaises(RuntimeError):
                        self.run_dashboard()
                finally:
                    del self.phone.nodes
                setattr(self.phone, key, original)
                self.assertEqual(self.phone.taps, [])
                self.assertEqual(self.parent.replies, [])
                self.assertEqual(len(self.parent.getvalue().splitlines()), 1)
                self.parent.seek(0)
                self.parent.truncate(0)
                self.parent.replies.clear()

    def test_guarded_stop_rejects_expiry_before_tap(self) -> None:
        self.parent.tty = False
        self.parent.reply = f'GO stop {NOW}\n'.encode('ascii')
        with self.assertRaises(RuntimeError):
            self.run_dashboard('stop')
        self.assertEqual(self.phone.taps, [])
        self.assertEqual(self.parent.replies, ['stop'])
        self.assertEqual(len(self.parent.getvalue().splitlines()), 1)

    def test_guarded_stop_rejects_expired_or_invalid_uptime(self) -> None:
        """Reject an expired or invalid device clock despite a valid GO."""
        self.parent.tty = False
        self.parent.reply = f'GO stop {NOW + 4000}\n'.encode('ascii')
        for uptime in ('100.00', None, '', '99', '99.9', '9.9.99'):
            with self.subTest(uptime=uptime):
                self.phone.uptime = uptime
                self.phone.broadcast = True
                self.phone.taps.clear()
                self.parent.seek(0)
                self.parent.truncate(0)
                self.parent.replies.clear()
                with self.assertRaises(subprocess.CalledProcessError):
                    self.run_dashboard('stop')
                self.assertEqual(self.parent.replies, ['stop'])
                self.assertEqual(len(self.parent.receipts), 1)
                self.assertEqual(self.phone.taps, [])

    def test_guarded_start_requires_state_and_name_after_tap(self) -> None:
        self.before_tap()
        for key, value in (
            ('alter', {'toggle': {'checked': False}}), ('duplicate', 'sink'),
            ('window', HOME_WINDOW.replace('abc42', 'bbb33')),
        ):
            with self.subTest(key=key):
                original = getattr(self.phone, key)
                self.phone.after_tap = lambda: setattr(self.phone, key, value)
                try:
                    with self.assertRaises(RuntimeError):
                        self.run_dashboard()
                    self.assertEqual(self.phone.taps, [(20, 20)])
                    first, sent = self.parent.receipts
                    self.assertEqual(first['step'], 'start')
                    self.assertEqual(sent['dispatched'], 'start')
                    self.assertEqual(
                        len(self.parent.getvalue().splitlines()), 2,
                    )
                finally:
                    setattr(self.phone, key, original)
                    self.phone.broadcast = False
                    self.phone.taps.clear()
                    self.parent.seek(0)
                    self.parent.truncate(0)
                    self.parent.replies.clear()

    def test_guarded_cli_stop_reads_bound_cues_without_extra_queries(
        self,
    ) -> None:
        """Check the CLI receipts and the single deadline-gated tap."""
        self.parent.tty = False
        self.parent.reply = f'GO stop {NOW + 4000}\n'.encode('ascii')
        self.phone.window = HOME_WINDOW.replace('.MainActivity',
                                                '.ui.home.MainActivity')
        self.phone.observe_error = AssertionError
        with (
            patch.object(subprocess, 'run', wraps=self.phone.adb) as adb,
            patch.object(self.phone, 'dump_hierarchy',
                         wraps=self.phone.dump_hierarchy) as dump,
            patch.object(self.phone, 'window_size',
                         wraps=self.phone.window_size) as size,
            patch('sys.argv', [
                'sink_ui.py', SERIAL, str(PID), 'Fake Mirax', 'stop',
                '--dashboard-window', 'abc42',
                '--dashboard-deadline-ms', DASHBOARD_DEADLINE_MS,
            ]),
        ):
            runpy.run_path(sink_ui.__file__, run_name='__main__')
        row, _, verified = self.parent.receipts
        self.assertEqual(row['window'], self.phone.window)
        self.assertEqual(row['pid'], PID)
        self.assertEqual(row.get('serial'), SERIAL)
        self.assertEqual(row.get('sinkName'), 'Fake Mirax')
        for field in ('waiting', 'winK', 'listening'):
            self.assertIs(row.get(field), True, field)
        self.assertIs(verified['checked'], False)
        self.assertEqual(self.phone.taps, [(20, 20)])
        self.assertEqual(self.parent.replies, ['stop'])
        self.assertEqual(dump.call_count, 3)
        self.assertEqual(size.call_count, 6)
        commands = [call.args[0] for call in adb.call_args_list]
        self.assertEqual([cmd for cmd in commands if 'tap' in ' '.join(cmd)],
                         [['adb', '-s', SERIAL, 'shell', DASHBOARD_TAP]])
        timeout, = self.phone.tap_timeouts
        self.assertTrue(0 < timeout <= 4)

    def test_guarded_stop_rejects_bad_cues_without_blocking_stop(self) -> None:
        self.parent.tty = False
        dump = self.phone.dump_hierarchy
        for field, attr, label in (
            ('waiting', 'content-desc', MATTER_WAITING),
            ('winK', 'text', INVITE),
        ):
            for fault in ('absent', 'duplicate', 'hidden', 'unknown', 'empty',
                          'clipped', 'malformed', 'foreign', 'other-window',
                          'obscured'):
                with self.subTest(field=field, fault=fault):
                    self.phone.broadcast = True
                    self.phone.taps.clear()
                    self.parent.replies.clear()
                    self.parent.seek(0)
                    self.parent.truncate(0)
                    reads = 0

                    def alter_dump(*, root_in_active: bool) -> str:
                        nonlocal reads
                        reads += 1
                        xml = dump(root_in_active=root_in_active)
                        if reads != 1:
                            return xml
                        hierarchy = fromstring(xml)
                        root, = hierarchy
                        cue = next(n for n in root if n.get(attr) == label)
                        match fault:
                            case 'absent':
                                root.remove(cue)
                            case 'duplicate':
                                root.append(cue)
                            case 'hidden':
                                cue.set('visible-to-user', 'false')
                            case 'unknown':
                                del cue.attrib['visible-to-user']
                            case 'empty':
                                cue.set('bounds', '[92,8][92,30]')
                            case 'clipped':
                                cue.set('bounds', '[90,-1][110,30]')
                            case 'malformed':
                                cue.set('bounds', 'unknown')
                            case 'foreign':
                                cue.set('package', 'other.app')
                            case 'other-window' | 'obscured':
                                other = SubElement(hierarchy, 'node',
                                                   bounds=cue.attrib['bounds'])
                                if fault == 'other-window':
                                    root.remove(cue)
                                    other.append(cue)
                        return tostring(hierarchy, encoding='unicode')

                    with patch.object(
                        self.phone, 'dump_hierarchy', alter_dump,
                    ):
                        self.run_dashboard('stop')
                    row, _, verified = self.parent.receipts
                    self.assertIs(row.get(field), False)
                    other = 'winK' if field == 'waiting' else 'waiting'
                    self.assertIs(row.get(other), True)
                    self.assertIs(row.get('listening'), False)
                    self.assertIs(verified['checked'], False)
                    self.assertEqual(self.phone.taps, [(20, 20)])
                    self.assertEqual(self.parent.replies, ['stop'])

    def test_guarded_first_row_recheck_rejects_pid_or_focus(self) -> None:
        self.before_tap()
        for key, value in (
            ('pid', '43'),
            ('window', HOME_WINDOW.replace('abc42', 'bbb33')),
            ('second_focus', 'Window{a u0 other/.Home}'),
        ):
            with self.subTest(key=key, value=value):
                original = getattr(self.phone, key)
                calls = 0

                def drift_on_probe(
                    cmd: list[str], **kwargs: object,
                ) -> subprocess.CompletedProcess[str]:
                    nonlocal calls
                    calls += 1
                    # owner1 runs first; drift only when the probe reads nodes.
                    if calls > 7:
                        setattr(self.phone, key, value)
                    return self.phone.adb(cmd, **kwargs)

                with patch.object(subprocess, 'run', drift_on_probe):
                    with self.assertRaises(RuntimeError):
                        self.run_dashboard()
                setattr(self.phone, key, original)
                self.assert_not_tapped()
                self.parent.seek(0)
                self.parent.truncate(0)
                self.parent.replies.clear()

    def test_guarded_dashboard_argument_validates_before_action(self) -> None:
        for serial, step, window in (
            ('', 'start', 'abc42'), ('-d', 'stop', 'abc42'),
            (SERIAL, 'start', 'ABC42'), (SERIAL, 'stop', ''),
            (SERIAL, 'ready', 'abc42'),
            (SERIAL, 'open', 'abc42'), (SERIAL, 'observe-overlay', 'abc42'),
        ):
            with self.subTest(serial=serial, step=step, window=window):
                with self.assertRaises(ValueError):
                    sink_ui.act(serial, PID, 'Fake Mirax', step,
                                dashboard_window=window,
                                dashboard_deadline_ms=DASHBOARD_DEADLINE_MS)
        self.assert_not_tapped()

    def test_guarded_deadline_arguments_rejected_without_io(self) -> None:
        """Reject missing or malformed lease bindings before any I/O."""
        with (
            patch.object(
                sink_ui, 'authorization_pipe',
                side_effect=AssertionError('Opened pipe before validation'),
            ),
            patch.object(subprocess, 'run') as adb,
            patch.object(sink_ui.u2, 'connect') as connect,
        ):
            with self.assertRaises(ValueError):
                sink_ui.act(SERIAL, PID, 'Fake Mirax', 'stop',
                            dashboard_window='abc42')
            with self.assertRaises(ValueError):
                sink_ui.act(SERIAL, PID, 'Fake Mirax', 'stop',
                            dashboard_deadline_ms=DASHBOARD_DEADLINE_MS)
            for deadline in ('', '0', '01', '+1', '1\n', '\u0661',
                             '1;exit 0', '1234567890123'):
                with self.subTest(deadline=deadline):
                    with self.assertRaises(ValueError):
                        sink_ui.act(SERIAL, PID, 'Fake Mirax', 'stop',
                                    dashboard_window='abc42',
                                    dashboard_deadline_ms=deadline)
        adb.assert_not_called()
        connect.assert_not_called()
        self.assert_not_tapped()

    def run_ready(self) -> dict[str, object]:
        """Read the owned home once and return its receipt."""
        sink_ui.act(SERIAL, PID, 'Fake Mirax', 'ready')
        rows = self.parent.getvalue().splitlines()
        self.assertEqual(len(rows), 1)
        self.assertEqual(self.phone.taps, [])
        receipt = json.loads(rows[0])
        self.assertEqual(receipt['window'], HOME_WINDOW)
        self.assertEqual(receipt['pid'], PID)
        self.assertEqual(receipt['step'], 'ready')
        node = receipt['node']
        assert isinstance(node, dict)
        self.assertEqual(node['packageName'], PKG)
        self.assertTrue(node['enabled'])
        self.assertTrue(node['clickable'])
        self.assertIs(node['checked'], True)
        return receipt

    def test_ready_observes_unique_visible_waiting(self) -> None:
        receipt = self.run_ready()
        self.assertEqual(receipt['serial'], SERIAL)
        self.assertEqual(receipt['sinkName'], 'Fake Mirax')
        self.assertIs(receipt['listening'], True)

    def test_ready_without_waiting_is_not_listening(self) -> None:
        for key, value in (
            ('duplicate', 'matter'), ('duplicate', 'invite'),
            ('alter', {'matter': {'visibleBounds': dict(
                left=15, top=10, right=30, bottom=30)}}),
            ('alter', {'invite': {'visibleBounds': dict(
                left=15, top=10, right=30, bottom=30)}}),
            ('alter', {'matter': {'packageName': 'other.app'}}),
            ('alter', {'invite': {'packageName': 'other.app'}}),
        ):
            with self.subTest(key=key, value=value):
                original = getattr(self.phone, key)
                setattr(self.phone, key, value)
                try:
                    receipt = self.run_ready()
                finally:
                    self.parent.seek(0)
                    self.parent.truncate(0)
                    self.errors.seek(0)
                    self.errors.truncate(0)
                    setattr(self.phone, key, original)
                self.assertEqual(receipt['serial'], SERIAL)
                self.assertEqual(receipt['sinkName'], 'Fake Mirax')
                self.assertIs(receipt['listening'], False)

    def test_ready_rejects_lost_owner_during_optional_query(self) -> None:
        self.phone.lose_owner_on_optional = True
        with self.assertRaises(RuntimeError):
            sink_ui.act(SERIAL, PID, 'Fake Mirax', 'ready')
        self.assertEqual(self.parent.getvalue(), '')
        self.assertEqual(self.phone.taps, [])

    def test_ready_reports_optional_failure_without_ui_contents(self) -> None:
        self.phone.observe_error = ConnectionError
        receipt = self.run_ready()
        self.assertEqual(receipt['serial'], SERIAL)
        self.assertEqual(receipt['sinkName'], 'Fake Mirax')
        self.assertIs(receipt['listening'], False)
        diagnostic = self.errors.getvalue()
        self.assertIn('ConnectionError', diagnostic)
        self.assertNotIn(MATTER_WAITING, diagnostic)
        self.assertNotIn(INVITE, diagnostic)
        self.assertNotIn('private UI text', diagnostic)
