"""Offline loopback and failure-path checks for the numeric trace collector."""

from __future__ import annotations

import hmac
import os
import re
import secrets
import socket
import struct
import threading
import time
import unittest
import zlib
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import MagicMock, patch

import trace_collector as collector

from trace_collector import (IncompleteTrace, MAX_STAGE_ORDINAL,
                             TAG_IDLE_TIMEOUT_SECONDS,
                             TEMP_ROOT, approved_path, collect, main)
from trace_summary import STAGES


def frame(body: bytes) -> bytes:
    """Encode one big-endian CRC32-guarded frame."""
    return body + struct.pack(">I", zlib.crc32(body))


def exercise(*, ordinals: tuple[int, ...] = (0,),
             generation: int = 7, dropped: int = 0,
             fin: bool = True, corrupt: bool = False,
             version: int = 2, health: int = 0,
             health_for: dict[int, int] | None = None,
             stage_for: dict[int, int] | None = None,
             ) -> tuple[bool, Path]:
    """Drive a real local socket with numeric data; never invoke adb."""
    TEMP_ROOT.mkdir(parents=True, exist_ok=True)
    output = TEMP_ROOT / f"trace_test_{secrets.token_hex(16)}.csv"
    token = secrets.token_bytes(16)
    failures: list[Exception] = []
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        server.listen(1)

        def receive() -> None:
            """Accept exactly one fake device."""
            try:
                peer, _ = server.accept()
                with peer:
                    collect(peer, token, output)
            except (IncompleteTrace, OSError) as error:
                failures.append(error)

        worker = threading.Thread(target=receive)
        worker.start()
        try:
            address = server.getsockname()
            with socket.create_connection(address, timeout=2) as device:
                device.settimeout(2)
                try:
                    challenge = secrets.token_bytes(16)
                    device.sendall(challenge)
                    digest = device.recv(32)
                    assert digest == hmac.digest(token, challenge, "sha256")
                    header = struct.pack(">4sIqq", b"MXTR", version, 5, 7)
                    device.sendall(frame(header))
                    for ordinal in ordinals:
                        if health_for:
                            mask = health_for.get(ordinal, health)
                        else:
                            mask = health
                        stage = (stage_for.get(ordinal, 0)
                                 if stage_for else 0)
                        fields = [ordinal, 5, generation, stage, 0]
                        fields += [0] * 16 + [mask]
                        data = frame(b"" + struct.pack(">22q", *fields))
                        if corrupt:
                            data = data[:-1] + bytes([data[-1] ^ 1])
                        device.sendall(data)
                    if fin:
                        fin_body = struct.pack(
                            ">Bqq", 2, len(ordinals), dropped
                        )
                        device.sendall(frame(fin_body))
                    device.shutdown(socket.SHUT_WR)
                except OSError:
                    pass
        finally:
            worker.join(timeout=4)
            assert not worker.is_alive()
    return not failures, output


def test_complete() -> None:
    """A clean, contiguous FIN promotes numeric-only CSV."""
    ok, path = exercise(ordinals=(0, 1, 2))
    try:
        assert ok and path.is_file()
        rows = path.read_text(encoding="ascii").splitlines()
        got = [int(row.split(",")[0]) for row in rows]
        assert len(rows) == 3 and got == [0, 1, 2]
        assert all(len(row.split(",")) == 22 for row in rows)
    finally:
        path.unlink(missing_ok=True)


def test_stage_ordinals_auth_crc_fin() -> None:
    """All current wire stages promote only with authenticated CRC and FIN."""
    stages = tuple(range(10))
    ok, path = exercise(ordinals=stages,
                        stage_for={ordinal: ordinal for ordinal in stages})
    try:
        assert ok and path.is_file()
        rows = [row.split(",") for row in path.read_text(
            encoding="ascii").splitlines()]
        assert len(rows) == len(stages)
        assert [int(row[3]) for row in rows] == list(stages)
    finally:
        path.unlink(missing_ok=True)
        path.with_name(path.stem + ".incomplete.csv").unlink(
            missing_ok=True)
    for invalid in (-1, 10, 11):
        ok, path = exercise(stage_for={0: invalid})
        try:
            assert not ok and not path.exists()
            assert path.with_name(path.stem + ".incomplete.csv").exists()
        finally:
            path.with_name(path.stem + ".incomplete.csv").unlink(
                missing_ok=True)


def test_stage_contract() -> None:
    """The Kotlin ordinal wire order, collector bound and summary agree."""
    source = (Path(__file__).resolve().parents[2] / "app" / "src" /
              "main" / "java" / "me" / "trinitrix" / "mirax" / "wfd" /
              "trace" / "TraceStage.kt").read_text(encoding="utf-8")
    names = re.findall(r"^    ([A-Z][A-Z_]+),$", source, re.MULTILINE)
    assert names and tuple(name.lower() for name in names) == STAGES
    assert MAX_STAGE_ORDINAL == len(names) - 1


def test_health_survives_and_never_drops() -> None:
    """Health mask survives bytes and never counts as a decoder drop."""
    health_for = {0: 0, 1: 1 | 2 | 4 | 8, 2: 8}
    ok, path = exercise(ordinals=(0, 1, 2), health_for=health_for)
    try:
        assert ok and path.is_file()
        rows = path.read_text(encoding="ascii").splitlines()
        masks = [int(row.split(",")[21]) for row in rows]
        reasons = [int(row.split(",")[4]) for row in rows]
        assert masks == [0, 15, 8]
        assert reasons == [0, 0, 0]
    finally:
        path.unlink(missing_ok=True)


def test_incomplete() -> None:
    """Gaps, duplicates, wrong generation, overflow, CRC, no FIN fail."""
    cases = ({"ordinals": (0, 2)}, {"ordinals": (0, 0)},
             {"generation": 8}, {"dropped": 1},
             {"fin": False}, {"corrupt": True},
             {"version": 1}, {"health": 16})
    for case in cases:
        ok, path = exercise(**case)
        try:
            assert not ok and not path.exists()
            pending = path.with_name(path.stem + ".incomplete.csv")
            # Version rejection happens before pending creation; other
            # failures must leave an incomplete behind, never a final.
            if case.get("version", 2) != 2:
                assert not pending.exists()
            else:
                assert pending.exists()
        finally:
            pending = path.with_name(path.stem + ".incomplete.csv")
            pending.unlink(missing_ok=True)


def test_path_and_default() -> None:
    """Reject escaping paths; default invocation never listens or opens GUI."""
    assert main([]) == 0
    assert approved_path(TEMP_ROOT / "safe.csv").name == "safe.csv"
    for path in (TEMP_ROOT / "nested" / "x.csv", Path("C:/outside.csv")):
        try:
            approved_path(path)
        except (ValueError, FileNotFoundError):
            continue
        raise AssertionError("path escape accepted")


def test_preexisting_final_never_overwritten() -> None:
    """A concurrent final CSV survives; incomplete never promotes over it."""
    TEMP_ROOT.mkdir(parents=True, exist_ok=True)
    output = TEMP_ROOT / f"trace_test_{secrets.token_hex(16)}.csv"
    sentinel = b"sentinel"
    output.write_bytes(sentinel)
    token = secrets.token_bytes(16)
    failures: list[Exception] = []
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        server.listen(1)

        def receive() -> None:
            """Collect against a path whose final already exists."""
            try:
                peer, _ = server.accept()
                with peer:
                    collect(peer, token, output)
            except (IncompleteTrace, OSError) as error:
                failures.append(error)

        worker = threading.Thread(target=receive)
        worker.start()
        try:
            address = server.getsockname()
            with socket.create_connection(address, timeout=2) as device:
                device.settimeout(2)
                try:
                    challenge = secrets.token_bytes(16)
                    device.sendall(challenge)
                    digest = device.recv(32)
                    assert digest == hmac.digest(token, challenge, "sha256")
                    fields = [0, 5, 7, 0, 0] + [0] * 16 + [0]
                    header = struct.pack(">4sIqq", b"MXTR", 2, 5, 7)
                    device.sendall(frame(header))
                    device.sendall(frame(b"" + struct.pack(">22q", *fields)))
                    device.sendall(frame(struct.pack(">Bqq", 2, 1, 0)))
                    device.shutdown(socket.SHUT_WR)
                except OSError:
                    pass
        finally:
            worker.join(timeout=4)
            assert not worker.is_alive()
    try:
        assert failures and output.read_bytes() == sentinel
    finally:
        output.unlink(missing_ok=True)
        pending = output.with_name(output.stem + ".incomplete.csv")
        pending.unlink(missing_ok=True)


class TimedTraceSocket(socket.socket):
    """Simulate elapsed recv time without waiting or opening a connection."""

    def __init__(self, chunks: list[tuple[float, bytes]]) -> None:
        super().__init__()
        self.chunks = chunks
        self.responses: list[bytes] = []

    def recv(self, size: int, flags: int = 0) -> bytes:
        """Raise the socket timeout when a scripted chunk arrives too late."""
        if not self.chunks:
            return b""
        delay, data = self.chunks[0]
        timeout = self.gettimeout()
        assert timeout is not None
        if delay > timeout:
            raise socket.timeout("timed out")
        self.chunks.pop(0)
        if len(data) > size:
            self.chunks.insert(0, (0, data[size:]))
        return data[:size]

    def sendall(self, data: bytes, flags: int = 0) -> None:
        """Capture the server challenge response for authentication checks."""
        self.responses.append(data)


def test_quiet_stream_and_bounded_timeouts() -> None:
    """Long tag silence succeeds; stalls in auth, body or tag never promote."""
    TEMP_ROOT.mkdir(parents=True, exist_ok=True)
    token = secrets.token_bytes(16)
    challenge = secrets.token_bytes(16)
    header = frame(struct.pack(">4sIqq", b"MXTR", 2, 5, 7))
    fields = [0, 5, 7, 0, 0] + [0] * 17
    record = frame(b"\x01" + struct.pack(">22q", *fields))
    fin = frame(struct.pack(">Bqq", 2, 1, 0))
    cases = (
        ([(0, challenge), (0, header), (3, record), (0, fin)], True),
        ([(0, challenge), (0, header), (0, record), (5, fin)], True),
        ([(3, challenge), (0, header)], False),
        ([(0, challenge), (3, header)], False),
        ([(0, challenge), (0, header), (0, record[:1]),
          (3, record[1:])], False),
        ([(0, challenge), (0, header),
          (TAG_IDLE_TIMEOUT_SECONDS + 1, record)], False),
    )
    for chunks, complete in cases:
        expect_pending = (not complete and chunks[0][0] == 0
                          and chunks[1][0] == 0)
        expected_responses = ([hmac.digest(token, challenge, "sha256")]
                              if chunks[0][0] == 0 else [])
        output = TEMP_ROOT / f"trace_test_{secrets.token_hex(16)}.csv"
        pending = output.with_name(output.stem + ".incomplete.csv")
        try:
            with TimedTraceSocket(chunks) as peer:
                try:
                    assert collect(peer, token, output) == output
                    assert complete
                except socket.timeout:
                    assert not complete
                assert peer.responses == expected_responses
            assert output.exists() == complete
            if complete:
                rows = output.read_text(encoding="ascii").splitlines()
                assert len(rows) == 1
            assert pending.exists() == expect_pending
        finally:
            output.unlink(missing_ok=True)
            pending.unlink(missing_ok=True)


class ChallengeGrantTests(unittest.TestCase):
    """Run the real handshake without any socket or device."""

    def peer(self, challenge: bytes = b"c" * 16) -> MagicMock:
        """Return one valid record and FIN after the fake challenge."""
        peer = MagicMock(spec=socket.socket)
        header = frame(struct.pack(">4sIqq", b"MXTR", 2, 5, 7))
        record = frame(b"\x01" + struct.pack(">22q", 0, 5, 7, *([0] * 19)))
        fin = frame(struct.pack(">Bqq", 2, 1, 0))
        chunks = [header, record[:1], record[1:], fin[:1], fin[1:], b""]
        peer.recv.side_effect = ([challenge, *chunks] if len(challenge) == 16
                                 else [challenge, b""])
        return peer

    def check_grant(self, case: str, failure: str = "") -> None:
        """Inject one Parent response, or none, from the fake clock edge."""
        challenge = b"c" * (8 if case == "short challenge" else 16)
        peer = self.peer(challenge)
        key = b"k" * 16
        with TemporaryDirectory() as directory:
            root = Path(directory)
            output = root / "trace.csv"
            request = root / collector.CHALLENGE_REQUEST
            grant = root / collector.CHALLENGE_GRANT
            clock = 1_000_000_000
            expected_body: bytes | None = None
            if case in ("prior request", "prior grant"):
                old = request if case == "prior request" else grant
                old.write_bytes(b"foreign data")

            def sleep(seconds: float) -> None:
                nonlocal clock, expected_body
                peer.sendall.assert_not_called()
                self.assertEqual(peer.recv.call_count, 1)
                clock += round(seconds * 1_000_000_000)
                if expected_body is not None:
                    return
                expected_body = request.read_bytes()
                self.assertRegex(expected_body, rb"[0-9a-f]{32} \d+ \d+\n")
                _, created, deadline = expected_body.split()
                self.assertLessEqual(int(created), clock)
                self.assertEqual(int(deadline), 3_000_000_000)
                if case in ("matching", "late"):
                    with grant.open("xb") as file:
                        file.write(expected_body)
                    if case == "late":
                        clock = int(deadline)
                elif case == "stale":
                    grant.write_bytes(b"0" * 32 + expected_body[32:])
                elif case == "alias":
                    os.link(request, grant)
                elif case == "directory":
                    grant.mkdir()

            with patch.object(collector, "TEMP_ROOT", root), patch.object(
                    time, "monotonic_ns", side_effect=lambda: clock), \
                    patch.object(time, "sleep", side_effect=sleep):
                if failure:
                    with self.assertRaisesRegex(IncompleteTrace, failure):
                        collect(peer, key, output, require_grant=True)
                    peer.sendall.assert_not_called()
                    self.assertFalse(output.exists())
                else:
                    self.assertEqual(collect(peer, key, output,
                                             require_grant=True), output)
                    peer.sendall.assert_called_once_with(hmac.digest(
                        key, challenge, "sha256"))
                    self.assertEqual(grant.read_bytes(), expected_body)
                    self.assertEqual(len(output.read_text().split(",")), 22)
                    replay = self.peer()
                    with self.assertRaisesRegex(IncompleteTrace,
                                                "already exists"):
                        collect(replay, key, root / "second.csv",
                                require_grant=True)
                    replay.sendall.assert_not_called()
            if case == "short challenge":
                self.assertFalse(request.exists())
            if case in ("prior request", "prior grant"):
                self.assertEqual(old.read_bytes(), b"foreign data")

    def test_missing_grant_never_answers_challenge(self) -> None:
        """Without Parent, a full challenge alone must not get HMAC."""
        self.check_grant("missing", "deadline expired")

    def test_matching_grant_allows_original_fin_once(self) -> None:
        self.check_grant("matching")

    def test_invalid_grants_and_short_challenges_never_answer(self) -> None:
        for case, error in (("late", "deadline expired"),
                            ("stale", "did not match"),
                            ("alias", "invalid challenge grant file"),
                            ("directory", "invalid challenge grant file"),
                            ("prior request", "already exists"),
                            ("prior grant", "already exists"),
                            ("short challenge", "EOF before FIN")):
            with self.subTest(case=case):
                self.check_grant(case, error)


class StageProtocolTests(unittest.TestCase):
    """Expose stage regressions to unittest discovery as well as direct run."""

    def test_stage_ordinals_auth_crc_fin(self) -> None:
        """Exercise all wire stages through authenticated local sockets."""
        test_stage_ordinals_auth_crc_fin()

    def test_stage_contract(self) -> None:
        """Check the Kotlin, collector and summary ordinal contract."""
        test_stage_contract()


if __name__ == "__main__":
    test_quiet_stream_and_bounded_timeouts()
    test_complete()
    test_stage_ordinals_auth_crc_fin()
    test_stage_contract()
    test_health_survives_and_never_drops()
    test_incomplete()
    test_path_and_default()
    test_preexisting_final_never_overwritten()
    print("PASS trace collector offline loopback")
