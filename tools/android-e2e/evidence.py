"""Seal and verify Android E2E structured case evidence offline.

Standard library only. No Gradle, device or network access is required.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import stat
import subprocess
import sys
from datetime import datetime
from pathlib import Path
from typing import Any

SCHEMA = "mirax-android-evidence-verdict-v1"
RULE_VERSION = 1
KIND = "android-e2e"
HEX40 = re.compile(r"[0-9a-f]{40}")
HEX32 = re.compile(r"[0-9a-f]{32}")
HEX64 = re.compile(r"[0-9a-f]{64}")
SERIAL = re.compile(r"[A-Za-z0-9]+")
LABEL = re.compile(r"[A-Za-z0-9_-]+")
RECORD_PATH = re.compile(r"cases/([A-Za-z0-9_-]+)/record\.json")
FOLLOW_UPS = (
    "nativeContactAndEcho",
    "oneSidedInputNegatives",
    "sameSessionTouchToggle",
    "peerScopedFreshPairing",
    "overlayPixelsFollowUp",
)
FOLLOW_UP_REASON = "#138/#189 follow-up: descoped, never claimed complete"


class IntegrityError(Exception):
    """Evidence cannot be sealed or verified without failing closed."""


def _reject_duplicate_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise IntegrityError(f"Duplicate JSON key: {key}")
        result[key] = value
    return result


def _reject_constant(value: str) -> Any:
    raise IntegrityError(f"Invalid JSON constant: {value}")


def load_json(text: str, what: str) -> Any:
    try:
        return json.loads(
            text,
            object_pairs_hook=_reject_duplicate_keys,
            parse_constant=_reject_constant,
        )
    except IntegrityError:
        raise
    except (ValueError, TypeError) as error:
        raise IntegrityError(f"Invalid JSON for {what}: {error}") from error


def canonical_json(value: Any) -> str:
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while True:
            block = stream.read(65536)
            if not block:
                break
            digest.update(block)
    return digest.hexdigest()


def require(condition: bool, message: str) -> None:
    if not condition:
        raise IntegrityError(message)


def is_int(value: Any) -> bool:
    return type(value) is int


def require_hex(value: Any, pattern: re.Pattern[str], what: str) -> str:
    require(type(value) is str and pattern.fullmatch(value) is not None, f"Invalid {what}")
    return value


def require_text(value: Any, what: str, *, allow_space: bool = False) -> str:
    require(
        type(value) is str and value.strip() != "" and not any(ord(c) < 0x20 for c in value),
        f"Invalid {what}",
    )
    if not allow_space:
        require("\n" not in value and "\r" not in value, f"Invalid {what}")
    return value


def safe_relative(path: Any, what: str) -> str:
    require(type(path) is str and path != "", f"Invalid path for {what}")
    require("\\" not in path and "\x00" not in path, f"Invalid path for {what}")
    require(not path.startswith("/") and not re.match(r"^[A-Za-z]:", path), f"Absolute path for {what}")
    parts = path.split("/")
    require(all(part not in ("", ".", "..") for part in parts), f"Unsafe path for {what}")
    require(all(part.lower() != "cache" for part in parts), f"Cache path forbidden for {what}")
    require(not any(ord(c) < 0x20 for c in path), f"Invalid path for {what}")
    return path


def resolve_inside(run_dir: Path, relative: str, what: str) -> Path:
    safe_relative(relative, what)
    candidate = run_dir.joinpath(*relative.split("/"))
    resolved = candidate.resolve(strict=False)
    require(
        resolved == run_dir or run_dir in resolved.parents,
        f"Path escapes evidence directory for {what}: {relative}",
    )
    current = run_dir
    for part in relative.split("/"):
        current = current / part
        require(not current.is_symlink(), f"Symlink forbidden in evidence path: {relative}")
    return candidate


def enumerate_files(run_dir: Path) -> list[str]:
    found: list[str] = []
    for current, dirs, files in os.walk(run_dir, followlinks=False):
        dirs.sort()
        files.sort()
        current_path = Path(current)
        for name in dirs + files:
            entry = current_path / name
            info = os.lstat(entry)
            require(not stat.S_ISLNK(info.st_mode), f"Symlink forbidden in evidence directory: {entry}")
            if name in dirs:
                require(stat.S_ISDIR(info.st_mode), f"Invalid directory entry: {entry}")
            else:
                require(stat.S_ISREG(info.st_mode), f"Invalid file entry: {entry}")
        for name in files:
            rel = (current_path / name).relative_to(run_dir).as_posix()
            safe_relative(rel, "evidence")
            found.append(rel)
    found.sort()
    return found


def read_file_bytes(run_dir: Path, relative: str, what: str) -> bytes:
    path = resolve_inside(run_dir, relative, what)
    info = os.lstat(path)
    require(stat.S_ISREG(info.st_mode), f"Missing regular file for {what}: {relative}")
    return path.read_bytes()


def parse_json_file(run_dir: Path, relative: str, what: str) -> tuple[Any, bytes]:
    data = read_file_bytes(run_dir, relative, what)
    return load_json(data.decode("utf-8", errors="strict"), what), data


def android_quote(value: str) -> str:
    out = ['"']
    for char in value:
        code = ord(char)
        if char == '"':
            out.append('\\"')
        elif char == "\\":
            out.append("\\\\")
        elif char == "\b":
            out.append("\\b")
        elif char == "\f":
            out.append("\\f")
        elif char == "\n":
            out.append("\\n")
        elif char == "\r":
            out.append("\\r")
        elif char == "\t":
            out.append("\\t")
        elif code <= 0x1F or 0x7F <= code <= 0x9F:
            out.append(f"\\u{code:04x}")
        else:
            out.append(char)
    out.append('"')
    return "".join(out)


def canonical_android(value: Any) -> str:
    if value is None:
        return "null"
    if value is True:
        return "true"
    if value is False:
        return "false"
    if type(value) is str:
        return android_quote(value)
    if type(value) is int:
        return str(value)
    if type(value) is list:
        return "[" + ",".join(canonical_android(item) for item in value) + "]"
    if type(value) is dict:
        keys = sorted(value.keys())
        return "{" + ",".join(android_quote(key) + ":" + canonical_android(value[key]) for key in keys) + "}"
    raise IntegrityError("Unsupported JSON value in baseline snapshot")


def validate_binding(binding: Any, where: str) -> dict[str, str]:
    require(type(binding) is dict, f"Invalid binding in {where}")
    require(
        set(binding.keys()) == {"commit", "tree", "serial", "appSha256", "testSha256"},
        f"Invalid binding shape in {where}",
    )
    require_hex(binding["commit"], HEX40, f"commit in {where}")
    require_hex(binding["tree"], HEX40, f"tree in {where}")
    require_hex(binding["appSha256"], HEX64, f"appSha256 in {where}")
    require_hex(binding["testSha256"], HEX64, f"testSha256 in {where}")
    serial = binding["serial"]
    require(type(serial) is str and SERIAL.fullmatch(serial) is not None, f"Invalid serial in {where}")
    return binding


def parse_baseline(run_dir: Path, entry: Any, label: str, phase: str, what: str) -> dict[str, Any] | None:
    if entry is None:
        return None
    require(type(entry) is dict, f"Invalid {what} reference")
    require(set(entry.keys()) == {"path", "sha256", "bytes"}, f"Invalid {what} reference shape")
    path = safe_relative(entry["path"], what)
    require(
        "/" not in path and path.startswith("baseline-") and path.endswith(f"-{phase}.json"),
        f"Unexpected {what} path",
    )
    require_hex(entry["sha256"], HEX64, f"{what} sha256")
    require(is_int(entry["bytes"]) and entry["bytes"] > 0, f"Invalid {what} byte size")
    data = read_file_bytes(run_dir, path, what)
    require(len(data) == entry["bytes"], f"{what} byte size mismatch")
    require(sha256_bytes(data) == entry["sha256"], f"{what} hash mismatch")
    record = load_json(data.decode("utf-8", errors="strict"), what)
    require(type(record) is dict, f"Invalid {what} JSON")
    require(record.get("label") == f"{label}-{phase}", f"Unexpected {what} label")
    require(record.get("package") == "me.trinitrix.mirax", f"Unexpected {what} package")
    state_hash = record.get("stateSha256")
    require_hex(state_hash, HEX64, f"{what} stateSha256")
    without_hash = {key: value for key, value in record.items() if key != "stateSha256"}
    recomputed = sha256_bytes(canonical_android(without_hash).encode("utf-8"))
    require(recomputed == state_hash, f"{what} stateSha256 mismatch")
    return record


def parse_slice(run_dir: Path, entry: Any, expected_path: str, what: str) -> dict[str, Any] | None:
    if entry is None:
        return None
    require(type(entry) is dict, f"Invalid {what} slice reference")
    require(set(entry.keys()) == {"path", "sha256", "bytes"}, f"Invalid {what} slice shape")
    require(entry["path"] == expected_path, f"Unexpected {what} slice path")
    require_hex(entry["sha256"], HEX64, f"{what} slice sha256")
    require(is_int(entry["bytes"]) and entry["bytes"] >= 0, f"Invalid {what} slice byte size")
    data = read_file_bytes(run_dir, expected_path, what)
    require(len(data) == entry["bytes"], f"{what} slice byte size mismatch")
    require(sha256_bytes(data) == entry["sha256"], f"{what} slice hash mismatch")
    return entry


def record_relative_path(label: str) -> str:
    return f"cases/{label}/record.json"


def validate_record_shape(record: Any, label: str) -> None:
    require(type(record) is dict, f"Invalid record JSON for {label}")
    required = {
        "ruleVersion", "label", "className", "methodName", "outcome", "startedUtc",
        "durationMs", "preBaseline", "postBaseline", "actions", "assertions", "slices", "errors",
    }
    optional = {"notRunReason"}
    keys = set(record.keys())
    require(required <= keys and keys <= required | optional, f"Invalid record shape for {label}")
    require(is_int(record["ruleVersion"]) and record["ruleVersion"] == 1, f"Invalid record ruleVersion for {label}")
    require(record["label"] == label, f"Record label mismatch for {label}")
    require(LABEL.fullmatch(label) is not None, f"Invalid record label: {label}")
    require_text(record["className"], f"className for {label}")
    require_text(record["methodName"], f"methodName for {label}")
    require(record["outcome"] in {"PASS", "FAIL", "NOT_RUN", "UNKNOWN"}, f"Invalid outcome for {label}")
    started = require_text(record["startedUtc"], f"startedUtc for {label}")
    try:
        parsed = datetime.fromisoformat(started.replace("Z", "+00:00"))
        require(parsed.tzinfo is not None, f"Missing timezone for {label}")
    except ValueError as error:
        raise IntegrityError(f"Invalid startedUtc for {label}") from error
    require(is_int(record["durationMs"]) and record["durationMs"] >= 0, f"Invalid durationMs for {label}")
    require(type(record["actions"]) is list, f"Invalid actions for {label}")
    for action in record["actions"]:
        require(type(action) is dict and set(action.keys()) == {"name", "detail", "atMs"}, f"Invalid action for {label}")
        require_text(action["name"], f"action name for {label}")
        require(type(action["detail"]) is str, f"action detail for {label}")
        require(is_int(action["atMs"]) and action["atMs"] >= 0, f"action atMs for {label}")
    require(type(record["assertions"]) is list, f"Invalid assertions for {label}")
    for assertion in record["assertions"]:
        require(
            type(assertion) is dict and set(assertion.keys()) == {"name", "passed", "detail"},
            f"Invalid assertion for {label}",
        )
        require_text(assertion["name"], f"assertion name for {label}")
        require(type(assertion["passed"]) is bool, f"assertion passed for {label}")
        require(type(assertion["detail"]) is str, f"assertion detail for {label}")
    slices = record["slices"]
    require(type(slices) is dict and set(slices.keys()) == {"logcat", "screenshot"}, f"Invalid slices for {label}")
    require(type(record["errors"]) is list and all(type(item) is str for item in record["errors"]), f"Invalid errors for {label}")
    if "notRunReason" in record:
        require(record["notRunReason"] is None or type(record["notRunReason"]) is str, f"Invalid notRunReason for {label}")


def load_case(run_dir: Path, label: str, evidence: dict[str, str]) -> tuple[dict[str, Any], dict[str, Any]]:
    record_path = record_relative_path(label)
    record, _ = parse_json_file(run_dir, record_path, f"record {label}")
    validate_record_shape(record, label)
    pre = parse_baseline(run_dir, record["preBaseline"], label, "pre", f"{label} pre baseline")
    post = parse_baseline(run_dir, record["postBaseline"], label, "post", f"{label} post baseline")
    slices = record["slices"]
    logcat = parse_slice(run_dir, slices["logcat"], f"cases/{label}/logcat.txt", f"{label} logcat")
    screenshot = parse_slice(run_dir, slices["screenshot"], f"cases/{label}/screenshot.png", f"{label} screenshot")
    for entry, field in ((pre, "preBaseline"), (post, "postBaseline")):
        if entry is not None:
            path = record[field]["path"]
            require(path in evidence, f"Referenced baseline not sealed in evidence: {path}")
            require(evidence[path] == record[field]["sha256"], f"Manifest evidence hash mismatch for {path}")
    for key in ("logcat", "screenshot"):
        if slices[key] is not None:
            path = slices[key]["path"]
            require(path in evidence, f"Referenced slice not sealed in evidence: {path}")
            require(evidence[path] == slices[key]["sha256"], f"Manifest evidence hash mismatch for {path}")
    return record, {
        "pre": pre,
        "post": post,
        "logcat": logcat,
        "screenshot": screenshot,
    }


def baseline_complete(record: dict[str, Any] | None) -> bool:
    if record is None:
        return False
    screen = record.get("screenOn")
    current = record.get("currentPackageName")
    return type(screen) is bool and type(current) is str and current != ""


def recompute_case(record: dict[str, Any], loaded: dict[str, Any]) -> str:
    assertions = record["assertions"]
    assertion_failed = record["outcome"] == "FAIL" or any(item["passed"] is not True for item in assertions)
    if assertion_failed:
        return "FAIL"
    not_run_reason = record.get("notRunReason")
    if record["outcome"] == "NOT_RUN" and type(not_run_reason) is str and not_run_reason.strip() != "":
        return "NOT_RUN"
    completed = [item for item in assertions if item["name"] == "junit.completed"]
    slices_ok = (
        loaded["logcat"] is not None
        and loaded["logcat"]["bytes"] > 0
        and loaded["screenshot"] is not None
        and loaded["screenshot"]["bytes"] > 0
    )
    baselines_ok = (
        baseline_complete(loaded["pre"])
        and baseline_complete(loaded["post"])
        and record["preBaseline"] is not None
        and record["postBaseline"] is not None
    )
    if (
        record["outcome"] == "PASS"
        and not record["errors"]
        and baselines_ok
        and slices_ok
        and len(completed) == 1
        and completed[0]["passed"] is True
        and all(item["passed"] is True for item in assertions)
    ):
        return "PASS"
    return "UNKNOWN"


def seal(args: argparse.Namespace) -> str:
    run_dir = Path(args.run_dir)
    require(run_dir.is_absolute(), "Run directory must be absolute")
    require(run_dir.is_dir(), f"Run directory is missing: {run_dir}")
    run_dir = run_dir.resolve(strict=True)
    commit = require_hex(args.commit, HEX40, "commit")
    tree = require_hex(args.tree, HEX40, "tree")
    serial = require_text(args.serial, "serial")
    require(SERIAL.fullmatch(serial) is not None, "Invalid serial")
    app_apk = Path(args.app_apk)
    test_apk = Path(args.test_apk)
    require(app_apk.is_file(), f"Missing app APK: {app_apk}")
    require(test_apk.is_file(), f"Missing test APK: {test_apk}")
    binding = {
        "commit": commit,
        "tree": tree,
        "serial": serial,
        "appSha256": sha256_file(app_apk),
        "testSha256": sha256_file(test_apk),
    }
    files = enumerate_files(run_dir)
    records: dict[str, str] = {}
    evidence: dict[str, str] = {}
    labels: list[str] = []
    for rel in files:
        if rel in ("manifest.json", "verdict.json"):
            continue
        path = run_dir / Path(rel)
        if RECORD_PATH.fullmatch(rel):
            label = RECORD_PATH.fullmatch(rel).group(1)
            labels.append(label)
            records[rel] = sha256_file(path)
        else:
            evidence[rel] = sha256_file(path)
    for label in labels:
        record, _ = parse_json_file(run_dir, record_relative_path(label), f"record {label}")
        validate_record_shape(record, label)
        _, loaded = load_case(run_dir, label, evidence)
        if loaded["logcat"] is not None:
            require(record["slices"]["logcat"]["path"] in evidence, f"Unsealed logcat for {label}")
        if loaded["screenshot"] is not None:
            require(record["slices"]["screenshot"]["path"] in evidence, f"Unsealed screenshot for {label}")
    required = list(args.required) if args.required else sorted(labels)
    require(all(type(item) is str and LABEL.fullmatch(item) for item in required), "Invalid required label")
    require(len(set(required)) == len(required), "Duplicate required label")
    required = sorted(required)
    manifest = {
        "ruleVersion": RULE_VERSION,
        "kind": KIND,
        "binding": binding,
        "required": required,
        "evidence": {key: evidence[key] for key in sorted(evidence)},
        "records": {key: records[key] for key in sorted(records)},
    }
    (run_dir / "manifest.json").write_text(canonical_json(manifest) + "\n", encoding="utf-8", newline="\n")
    verdict = verify_run(run_dir, checkout=None, expected_tree=None)
    (run_dir / "verdict.json").write_text(verdict, encoding="utf-8", newline="\n")
    return verdict


def verify_manifest(run_dir: Path) -> tuple[dict[str, Any], dict[str, str], dict[str, str]]:
    manifest_path = run_dir / "manifest.json"
    require(not manifest_path.is_symlink() and manifest_path.is_file(), "Missing manifest.json")
    manifest = load_json(manifest_path.read_text(encoding="utf-8"), "manifest")
    require(type(manifest) is dict, "Invalid manifest JSON")
    require(
        set(manifest.keys()) == {"ruleVersion", "kind", "binding", "required", "evidence", "records"},
        "Invalid manifest shape",
    )
    require(is_int(manifest["ruleVersion"]) and manifest["ruleVersion"] == RULE_VERSION, "Unsupported ruleVersion")
    require(manifest["kind"] == KIND, "Unsupported evidence kind")
    validate_binding(manifest["binding"], "manifest")
    required = manifest["required"]
    require(type(required) is list, "Invalid required matrix")
    require(
        all(type(item) is str and LABEL.fullmatch(item) is not None for item in required),
        "Invalid required label",
    )
    require(len(set(required)) == len(required), "Duplicate required label")
    evidence = manifest["evidence"]
    records = manifest["records"]
    require(type(evidence) is dict and type(records) is dict, "Invalid manifest maps")
    for path, digest in evidence.items():
        safe_relative(path, "manifest evidence")
        require(not RECORD_PATH.fullmatch(path), f"Record path listed as evidence: {path}")
        require(path not in ("manifest.json", "verdict.json"), f"Reserved output listed as evidence: {path}")
        require_hex(digest, HEX64, f"evidence hash for {path}")
    for path, digest in records.items():
        safe_relative(path, "manifest records")
        match = RECORD_PATH.fullmatch(path)
        require(match is not None, f"Invalid record path: {path}")
        require_hex(digest, HEX64, f"record hash for {path}")
    require(set(evidence.keys()).isdisjoint(records.keys()), "Evidence and records overlap")
    return manifest, evidence, records


def verify_evidence_files(run_dir: Path, evidence: dict[str, str], records: dict[str, str]) -> None:
    files = enumerate_files(run_dir)
    accounted: set[str] = {entry for entry in files if entry not in ("manifest.json", "verdict.json")}
    listed = set(evidence.keys()) | set(records.keys())
    missing_on_disk = listed - accounted
    require(not missing_on_disk, f"Missing listed evidence files: {sorted(missing_on_disk)}")
    extra = accounted - listed
    require(not extra, f"Unlisted evidence files: {sorted(extra)}")
    for path, digest in evidence.items():
        data = read_file_bytes(run_dir, path, "evidence")
        require(sha256_bytes(data) == digest, f"Evidence hash mismatch: {path}")
    for path, digest in records.items():
        data = read_file_bytes(run_dir, path, "record")
        require(sha256_bytes(data) == digest, f"Record hash mismatch: {path}")


def validate_checkout(binding: dict[str, str], checkout: str) -> None:
    root = Path(checkout)
    require(root.is_absolute() and root.is_dir(), "Checkout directory is missing")
    root = root.resolve(strict=True)
    def git(*arguments: str) -> str:
        try:
            result = subprocess.run(
                ["git", "-C", str(root), *arguments],
                capture_output=True, text=True, encoding="utf-8", timeout=30, check=False,
            )
        except (OSError, subprocess.SubprocessError) as error:
            raise IntegrityError(f"Git checkout query failed: {error}") from error
        require(result.returncode == 0, f"Git checkout query failed: {' '.join(arguments)}")
        return result.stdout.strip()
    require(git("rev-parse", "--verify", "HEAD") == binding["commit"], "Wrong candidate commit checkout")
    require(git("rev-parse", "--verify", "HEAD^{tree}") == binding["tree"], "Wrong candidate tree checkout")
    for relative, key in (
        ("app/build/outputs/apk/debug/app-debug.apk", "appSha256"),
        ("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk", "testSha256"),
    ):
        artifact = root.joinpath(*relative.split("/"))
        require(artifact.is_file(), f"Missing candidate artifact in checkout: {relative}")
        require(sha256_file(artifact) == binding[key], f"Wrong candidate artifact in checkout: {relative}")


def verify_run(run_dir: Path, *, checkout: str | None, expected_tree: str | None) -> str:
    require(run_dir.is_absolute() and run_dir.is_dir(), "Run directory is missing")
    run_dir = run_dir.resolve(strict=True)
    manifest, evidence, records = verify_manifest(run_dir)
    if expected_tree is not None:
        expected = require_hex(expected_tree, HEX40, "expected tree")
        require(manifest["binding"]["tree"] == expected, "Wrong candidate tree")
    verify_evidence_files(run_dir, evidence, records)
    if checkout is not None:
        validate_checkout(manifest["binding"], checkout)
    cases: dict[str, dict[str, Any]] = {}
    for path in sorted(records):
        label = RECORD_PATH.fullmatch(path).group(1)
        record, loaded = load_case(run_dir, label, evidence)
        outcome = recompute_case(record, loaded)
        cases[label] = {
            "className": record["className"],
            "methodName": record["methodName"],
            "claim": record["outcome"],
            "outcome": outcome,
            "actions": len(record["actions"]),
            "assertions": len(record["assertions"]),
            "errors": list(record["errors"]),
            "notRunReason": record.get("notRunReason"),
        }
    required = sorted(manifest["required"])
    required_matrix: list[dict[str, Any]] = []
    for label in required:
        if label in cases:
            required_matrix.append({"case": label, "outcome": cases[label]["outcome"]})
        else:
            required_matrix.append({
                "case": label,
                "outcome": "UNKNOWN",
                "reason": "missing sealed case record",
            })
    change_triggered = [
        {"case": label, "outcome": cases[label]["outcome"]}
        for label in sorted(cases)
        if label not in required
    ]
    not_run = [
        {"case": case, "state": "NOT_RUN", "reason": FOLLOW_UP_REASON}
        for case in FOLLOW_UPS
    ]
    if any(cases[label]["outcome"] == "FAIL" for label in cases):
        aggregate = "FAIL"
    elif not required or any(cases.get(label, {}).get("outcome") != "PASS" for label in required):
        aggregate = "UNKNOWN"
    else:
        aggregate = "PASS"
    output = {
        "schema": SCHEMA,
        "ruleVersion": RULE_VERSION,
        "binding": manifest["binding"],
        "cases": cases,
        "matrix": {
            "required": required_matrix,
            "changeTriggered": change_triggered,
            "notRun": not_run,
        },
        "aggregate": aggregate,
    }
    rendered = canonical_json(output) + "\n"
    verdict_path = run_dir / "verdict.json"
    if verdict_path.exists():
        require(not verdict_path.is_symlink(), "verdict.json must not be a symlink")
        require(verdict_path.is_file(), "verdict.json is not a regular file")
        require(verdict_path.read_bytes() == rendered.encode("utf-8"), "Existing verdict.json contradicts recomputed verdict")
    return rendered


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Seal and verify Android E2E structured evidence offline.")
    sub = parser.add_subparsers(dest="command", required=True)
    seal_parser = sub.add_parser("seal", help="Seal a run directory and emit verdict.json")
    seal_parser.add_argument("--run-dir", required=True)
    seal_parser.add_argument("--commit", required=True)
    seal_parser.add_argument("--tree", required=True)
    seal_parser.add_argument("--serial", required=True)
    seal_parser.add_argument("--app-apk", required=True)
    seal_parser.add_argument("--test-apk", required=True)
    seal_parser.add_argument("--required", action="append", default=[])
    verify_parser = sub.add_parser("verify", help="Verify a sealed run directory and recompute the verdict")
    verify_parser.add_argument("--run-dir", required=True)
    verify_parser.add_argument("--checkout", default=None)
    verify_parser.add_argument("--expected-tree", default=None)
    args = parser.parse_args(argv)
    try:
        if args.command == "seal":
            rendered = seal(args)
            sys.stdout.write(rendered)
            return 0
        rendered = verify_run(Path(args.run_dir), checkout=args.checkout, expected_tree=args.expected_tree)
        sys.stdout.write(rendered)
        return 0
    except IntegrityError as error:
        sys.stderr.write(f"error: {error}\n")
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
