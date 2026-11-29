"""Explicit loopback-only numeric trace collector; no GUI or adb calls."""

from __future__ import annotations

import argparse
import csv
import hmac
import os
import secrets
import socket
import stat
import struct
import sys
import time
import zlib
from pathlib import Path
from typing import Final


TEMP_ROOT: Final[Path] = Path("C:/Users/User/AppData/Local/Temp/opencode")
PORT: Final[int] = 38479
RECORD_FIELDS: Final[int] = 22
RECORD_BYTES: Final[int] = RECORD_FIELDS * 8
MAX_STAGE_ORDINAL: Final[int] = 9
HEADER_BYTES: Final[int] = 24  # magic, version, session, generation
TAG_IDLE_TIMEOUT_SECONDS: Final[float] = 90.0
CHALLENGE_BUDGET_NS: Final[int] = 2_000_000_000
CHALLENGE_REQUEST: Final[str] = "challenge-request.txt"
CHALLENGE_GRANT: Final[str] = "challenge-grant.txt"


class IncompleteTrace(Exception):
    """The peer did not provide an intact, gap-free, cleanly ended run."""


def approved_path(path: Path) -> Path:
    """Require a direct, non-symlink child of the approved temporary root."""
    root = TEMP_ROOT.resolve(strict=True)
    if path.parent.resolve(strict=True) != root or path.is_symlink():
        raise ValueError("trace path must be under approved temp root")
    return path


def challenge_remaining(deadline_ns: int) -> float:
    """Share the short wire budget between reading and authorizing HMAC."""
    left = deadline_ns - time.monotonic_ns()
    if left <= 0:
        raise IncompleteTrace("challenge grant deadline expired")
    return left / 1_000_000_000


def read_exact(peer: socket.socket, size: int,
               *, deadline_ns: int | None = None) -> bytes:
    """Read exactly size bytes; short reads are incomplete, never clean FIN."""
    chunks = bytearray()
    while len(chunks) < size:
        if deadline_ns is not None:
            peer.settimeout(challenge_remaining(deadline_ns))
        piece = peer.recv(size - len(chunks))
        if not piece:
            raise IncompleteTrace("EOF before FIN")
        chunks.extend(piece)
    return bytes(chunks)


def checked_frame(
    peer: socket.socket, size: int, prefix: bytes = b""
) -> bytes:
    """Reject a frame whose CRC32 differs from its big-endian body."""
    frame = prefix + read_exact(peer, size - len(prefix) + 4)
    payload, checksum = frame[:-4], frame[-4:]
    if zlib.crc32(payload) != struct.unpack(">I", checksum)[0]:
        raise IncompleteTrace("CRC mismatch")
    return payload


def reparse(info: os.stat_result) -> bool:
    """Reject Windows reparse points even if their mode looks regular."""
    return bool(getattr(info, "st_file_attributes", 0)
                & stat.FILE_ATTRIBUTE_REPARSE_POINT)


def path_absent(path: Path) -> bool:
    """Treat only a missing entry, not another I/O failure, as absent."""
    try:
        path.lstat()
    except FileNotFoundError:
        return True
    return False


def require_challenge_grant(run_dir: Path, deadline_ns: int) -> None:
    """Publish one nonce and wait for its exact, separately written grant."""
    request = run_dir / CHALLENGE_REQUEST
    grant = run_dir / CHALLENGE_GRANT
    pending = request.with_suffix(".tmp")
    try:
        root = run_dir.lstat()
        if not stat.S_ISDIR(root.st_mode) or reparse(root):
            raise IncompleteTrace("challenge directory not plain")
        if any(not path_absent(path) for path in (request, grant, pending)):
            raise IncompleteTrace("challenge request or grant already exists")
        challenge_remaining(deadline_ns)
        body = (f"{secrets.token_hex(16)} {time.monotonic_ns()} "
                f"{deadline_ns}\n").encode("ascii")
        with pending.open("xb") as file:
            if file.write(body) != len(body):
                raise IncompleteTrace("short challenge request write")
            request_id = os.fstat(file.fileno())
        challenge_remaining(deadline_ns)
        if not path_absent(grant):
            raise IncompleteTrace("grant preceded challenge request")
        os.link(pending, request)
        # Keep the receipts so this run directory cannot authorize twice.
        while True:
            left = challenge_remaining(deadline_ns)
            try:
                info = grant.lstat()
            except FileNotFoundError:
                time.sleep(min(left, 0.02))
                continue
            if (not stat.S_ISREG(info.st_mode) or reparse(info)
                    or os.path.samestat(info, request_id)
                    or info.st_size != len(body)):
                raise IncompleteTrace("invalid challenge grant file")
            with grant.open("rb") as file:
                actual = os.fstat(file.fileno())
                if (not os.path.samestat(info, actual)
                        or actual.st_size != len(body)
                        or file.read(len(body) + 1) != body):
                    raise IncompleteTrace("challenge grant did not match")
            current = run_dir.lstat()
            published = grant.lstat()
            asked = request.lstat()
            if (reparse(current) or not os.path.samestat(root, current)
                    or reparse(asked)
                    or not os.path.samestat(request_id, asked)
                    or asked.st_size != len(body) or reparse(published)
                    or not os.path.samestat(info, published)):
                raise IncompleteTrace("challenge grant ownership changed")
            return
    except OSError as error:
        raise IncompleteTrace("challenge grant I/O failed") from error


def collect(peer: socket.socket, token: bytes, output: Path, *,
            require_grant: bool = False) -> Path:
    """Challenge peer, validate numeric stream, promote CSV only after FIN."""
    if len(token) != 16:
        raise ValueError("128-bit token required")
    output = approved_path(output)
    if output.suffix != ".csv" or output.name.endswith(".incomplete.csv"):
        raise ValueError("new final CSV path required")
    peer.settimeout(2.0)
    if require_grant:
        deadline = time.monotonic_ns() + CHALLENGE_BUDGET_NS
        challenge = read_exact(peer, 16, deadline_ns=deadline)
        require_challenge_grant(output.parent, deadline)
        peer.settimeout(challenge_remaining(deadline))
    else:
        challenge = read_exact(peer, 16)
    peer.sendall(hmac.digest(token, challenge, "sha256"))
    if require_grant:
        peer.settimeout(2.0)
    header = checked_frame(peer, HEADER_BYTES)
    magic, version, session, generation = struct.unpack(">4sIqq", header)
    if magic != b"MXTR" or version != 2 or session < 0 or generation < 0:
        raise IncompleteTrace("invalid trace header")
    pending_name = output.stem + ".incomplete.csv"
    pending = approved_path(output.with_name(pending_name))
    if output.exists():
        raise FileExistsError(output)
    ordinal = 0
    with pending.open("x", encoding="ascii", newline="") as file:
        writer = csv.writer(file)
        while True:
            peer.settimeout(TAG_IDLE_TIMEOUT_SECONDS)
            tag = read_exact(peer, 1)
            peer.settimeout(2.0)
            if tag == b"\x01":
                frame = checked_frame(peer, 1 + RECORD_BYTES, tag)
                values = struct.unpack(">22q", frame[1:])
                if (values[0] != ordinal
                        or values[1:3] != (session, generation)
                        or not 0 <= values[3] <= MAX_STAGE_ORDINAL
                        or not 0 <= values[4] <= 12
                        or values[20] not in (0, 1)
                        or not 0 <= values[21] <= 15):
                    raise IncompleteTrace("gap, duplicate, or wrong owner")
                writer.writerow(values)
                ordinal += 1
            elif tag == b"\x02":
                frame = checked_frame(peer, 17, tag)
                final_ordinal, dropped = struct.unpack(">qq", frame[1:])
                if final_ordinal != ordinal or dropped != 0:
                    raise IncompleteTrace("overflow or wrong FIN ordinal")
                if peer.recv(1):
                    raise IncompleteTrace("trailing data after FIN")
                file.flush()
                os.fsync(file.fileno())
                break
            else:
                raise IncompleteTrace("unknown frame tag")
    output = approved_path(output)
    try:
        os.link(pending, output)
    except FileExistsError:
        raise
    except OSError:
        raise IncompleteTrace("atomic promote unsupported; keeping incomplete")
    pending.unlink()
    return output


def main(argv: list[str] | None = None, *, require_grant: bool = False) -> int:
    """Listen explicitly; put secrets and numeric CSV under temp."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--listen", action="store_true")
    parser.add_argument("--port", type=int, default=PORT)
    args = parser.parse_args(argv)
    if not args.listen:
        return 0
    if args.port < 1024 or args.port > 65535:
        parser.error("port must be 1024..65535")
    TEMP_ROOT.mkdir(parents=True, exist_ok=True)
    run_id = secrets.token_hex(16)
    token_file = approved_path(TEMP_ROOT / f"trace_{run_id}.token")
    output = approved_path(TEMP_ROOT / f"trace_{run_id}.csv")
    token = secrets.token_bytes(16)
    fd = os.open(token_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="ascii") as file:
            file.write(token.hex() + "\n")
        with socket.socket() as server:
            server.bind(("127.0.0.1", args.port))
            server.listen(1)
            server.settimeout(120.0)
            print(f"token file: {token_file}", flush=True)
            print(f"adb reverse tcp:{PORT} tcp:{args.port}", flush=True)
            peer, _ = server.accept()
            with peer:
                completed = collect(peer, token, output,
                                    require_grant=require_grant)
                print(f"complete: {completed}", flush=True)
        return 0
    except (OSError, ValueError, IncompleteTrace) as error:
        print(f"INCOMPLETE: {error}", file=sys.stderr)
        return 1
    finally:
        token_file.unlink(missing_ok=True)


if __name__ == "__main__":
    raise SystemExit(main())
