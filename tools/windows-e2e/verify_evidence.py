"""Standalone offline verifier for sealed Windows E2E run evidence."""

from __future__ import annotations

import hashlib
import json
import os
import re
import stat
import subprocess
import sys
from pathlib import Path

SCHEMA = "mirax-windows-evidence-verdict-v1"
LEGS = ("panel", "windows", "readiness")
OUTCOMES = {"PASS", "FAIL", "UNKNOWN", "WAIVED", "NOT_RUN"}
REQUIRED_CASES = (
    "negotiation",
    "customMode",
    "pictureProgress",
    "pictureGeometry",
    "inputDelivery",
    "inputEcho",
    "audioSequence",
    "windowsEnd",
    "panelEnd",
    "dropWatch",
)
BASE_CASES = ("negotiation", "pictureProgress", "pictureGeometry", "dropWatch")
OPTIONAL_CASES = {
    "observeGroup": ("panel", "savedGroupWithEmptyHistory"),
    "observeOverlay": ("readiness", "overlayPixels"),
}
HOST_REQUIRED = (
    "artifacts.sha256",
    "candidate.json",
    "run-actions.json",
    "preflight.json",
    "phone-preflight.json",
    "host-reset.jsonl",
    "receiver.json",
    "cleanup.json",
    "adb-helper/start.log",
    "adb-helper/stop.log",
    "adb-helper/helper-logcat.log",
    "adb-helper/helper-stdout.log",
    "adb-helper/helper-stderr.log",
    "advertise-start.log",
    "advertise-stop.log",
)
ARTIFACT_PATHS = {
    "app/build/outputs/apk/debug/app-debug.apk": "appSha256",
    "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk": "testSha256",
    "wfd-helper/build/outputs/helper/mirax-helper.jar": "helperJarSha256",
}
CORE_OBSERVERS = (
    "tools/windows-e2e/WindowsCast.ps1",
    "tools/windows-e2e/Invoke-Retained.ps1",
    "tools/windows-e2e/Invoke-Leg.ps1",
    "tools/windows-e2e/sink_ui.py",
)
RESERVED_NAMES = {"manifest.json", "verdict.json"}
VALID_KINDS = {"windows-host-retained", "windows-retained"}
MAX_SAFE_INT = 2**31 - 1
HEX40 = re.compile(r"[0-9a-f]{40}")
HEX64 = re.compile(r"[0-9a-f]{64}")
NONCE = re.compile(r"[0-9a-f]{32}")
SESSION = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
SERIAL = re.compile(r"[A-Za-z0-9]+")
ARTIFACT_LINE = re.compile(r"([0-9a-f]{64}) \*(\S+)")
RECORD_KEY = re.compile(r"(panel|windows|readiness)\.v1\.json")
VERDICT_KEY = re.compile(r"(panel|windows|readiness)\.verdict\.json")
ERR_KEY = re.compile(r"(panel|windows|readiness)\.verdict\.err")


class VerifyError(Exception):
    """Any manifest or evidence integrity failure that must exit 2."""


def fail(message: str) -> None:
    raise VerifyError(message)


def is_int(value: object) -> bool:
    return type(value) is int


def is_pos_int(value: object) -> bool:
    return is_int(value) and 0 < value <= MAX_SAFE_INT


def is_str(value: object) -> bool:
    return type(value) is str


def is_bool(value: object) -> bool:
    return type(value) is bool


def canonical(value: object) -> str:
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def same_json(left: object, right: object) -> bool:
    return canonical(left) == canonical(right)


def no_duplicates(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate JSON object key: {key}")
        result[key] = value
    return result


def reject_constant(value: str) -> None:
    raise ValueError(f"invalid JSON constant: {value}")


def parse_json_bytes(raw: bytes, label: str) -> object:
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as error:
        fail(f"{label}: invalid UTF-8 ({error})")
    if text.startswith("\ufeff"):
        text = text[1:]
    try:
        return json.loads(
            text,
            object_pairs_hook=no_duplicates,
            parse_constant=reject_constant,
        )
    except ValueError as error:
        fail(f"{label}: invalid JSON ({error})")


def parse_json_file(path: Path, label: str) -> object:
    try:
        raw = path.read_bytes()
    except OSError as error:
        fail(f"{label}: unreadable ({error})")
    return parse_json_bytes(raw, label)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    try:
        with path.open("rb") as handle:
            for chunk in iter(lambda: handle.read(1024 * 1024), b""):
                digest.update(chunk)
    except OSError as error:
        fail(f"unable to read {path.name}: {error}")
    return digest.hexdigest()


def check_relpath(path: object, label: str) -> str:
    if not is_str(path) or not path:
        fail(f"{label}: invalid path")
    if "\x00" in path or any(ord(ch) < 32 or ord(ch) == 127 for ch in path):
        fail(f"{label}: control character in path")
    if "\\" in path or ":" in path or path.startswith("/"):
        fail(f"{label}: invalid path {path!r}")
    parts = path.split("/")
    if any(part in ("", ".", "..") for part in parts):
        fail(f"{label}: invalid path {path!r}")
    return path


def check_sha(value: object, label: str) -> str:
    if not is_str(value) or not HEX64.fullmatch(value):
        fail(f"{label}: invalid sha256")
    return value


def is_link_entry(entry: os.DirEntry[str]) -> bool:
    try:
        if entry.is_symlink():
            return True
        is_junction = getattr(entry, "is_junction", None)
        return bool(is_junction()) if is_junction else False
    except OSError as error:
        fail(f"unable to inspect {entry.name}: {error}")


def inventory_run_tree(run_dir: Path) -> set[str]:
    try:
        root_stat = run_dir.lstat()
    except OSError as error:
        fail(f"run directory unavailable: {error}")
    if stat.S_ISLNK(root_stat.st_mode):
        fail("run directory must not be a link")
    if not stat.S_ISDIR(root_stat.st_mode):
        fail("run directory is not a directory")
    files: set[str] = set()

    def walk(directory: Path, prefix: str) -> None:
        try:
            entries = list(os.scandir(directory))
        except OSError as error:
            fail(f"unable to list {prefix or '.'}: {error}")
        for entry in entries:
            rel = f"{prefix}/{entry.name}" if prefix else entry.name
            if is_link_entry(entry):
                fail(f"link not allowed in run directory: {rel}")
            try:
                mode = entry.stat(follow_symlinks=False).st_mode
            except OSError as error:
                fail(f"unable to stat {rel}: {error}")
            if stat.S_ISDIR(mode):
                walk(Path(entry.path), rel)
            elif stat.S_ISREG(mode):
                files.add(rel)
            else:
                fail(f"non-regular file in run directory: {rel}")

    walk(run_dir, "")
    return files


def ensure_inside(run_dir: Path, rel: str, label: str) -> Path:
    check_relpath(rel, label)
    target = run_dir.joinpath(*rel.split("/"))
    current = run_dir
    for part in rel.split("/"):
        current = current / part
        try:
            st = current.lstat()
        except OSError as error:
            fail(f"{label}: missing file {rel} ({error})")
        if stat.S_ISLNK(st.st_mode):
            fail(f"{label}: link not allowed: {rel}")
    try:
        resolved_root = run_dir.resolve(strict=True)
        resolved = target.resolve(strict=True)
    except OSError as error:
        fail(f"{label}: missing file {rel} ({error})")
    if not resolved.is_relative_to(resolved_root):
        fail(f"{label}: path escapes run directory: {rel}")
    try:
        st = target.stat()
    except OSError as error:
        fail(f"{label}: missing file {rel} ({error})")
    if not stat.S_ISREG(st.st_mode):
        fail(f"{label}: not a regular file: {rel}")
    if rel in RESERVED_NAMES:
        fail(f"{label}: reserved file cannot be listed: {rel}")
    return target


def validate_hash_map(
    value: object,
    label: str,
    *,
    allow_empty: bool = False,
) -> dict[str, str]:
    if type(value) is not dict:
        fail(f"{label}: expected JSON object")
    if not allow_empty and not value:
        fail(f"{label}: must not be empty")
    result: dict[str, str] = {}
    for key, digest in value.items():
        if not is_str(key):
            fail(f"{label}: invalid key")
        check_relpath(key, f"{label} key")
        result[key] = check_sha(digest, f"{label}[{key}]")
    return result


def validate_manifest_binding(value: object) -> dict[str, object]:
    if type(value) is not dict:
        fail("manifest binding: expected JSON object")
    required = (
        "commit",
        "tree",
        "host",
        "serial",
        "sinkName",
        "profile",
        "appPid",
        "appSha256",
        "testSha256",
        "helperJarSha256",
        "artifactManifestSha256",
        "observerSha256",
    )
    for key in required:
        if key not in value:
            fail(f"manifest binding: missing {key}")
    if not is_str(value["commit"]) or not HEX40.fullmatch(value["commit"]):
        fail("manifest binding.commit: invalid")
    if not is_str(value["tree"]) or not HEX40.fullmatch(value["tree"]):
        fail("manifest binding.tree: invalid")
    host = value["host"]
    if not is_str(host) or not host.strip() or any(ord(ch) < 32 for ch in host):
        fail("manifest binding.host: invalid")
    serial = value["serial"]
    if not is_str(serial) or not SERIAL.fullmatch(serial):
        fail("manifest binding.serial: invalid")
    sink = value["sinkName"]
    if not is_str(sink) or not sink.strip() or any(ord(ch) < 32 for ch in sink):
        fail("manifest binding.sinkName: invalid")
    if value["profile"] not in ("standard", "custom"):
        fail("manifest binding.profile: invalid")
    if not is_pos_int(value["appPid"]):
        fail("manifest binding.appPid: invalid")
    for key in ("appSha256", "testSha256", "helperJarSha256", "artifactManifestSha256"):
        check_sha(value[key], f"manifest binding.{key}")
    observers = value["observerSha256"]
    if type(observers) is not dict or not observers:
        fail("manifest binding.observerSha256: expected non-empty object")
    for key, digest in observers.items():
        if not is_str(key):
            fail("manifest binding.observerSha256: invalid key")
        check_relpath(key, "manifest binding.observerSha256 key")
        if not key.startswith("tools/windows-e2e/") and \
                key != "tools/pointer-probe/MultiTouchProbe.cs":
            fail(f"manifest binding.observerSha256: invalid key {key!r}")
        check_sha(digest, f"manifest binding.observerSha256[{key}]")
    for core in CORE_OBSERVERS:
        if core not in observers:
            fail(f"manifest binding.observerSha256: missing {core}")
    return value


def load_manifest(run_dir: Path) -> dict[str, object]:
    manifest_path = run_dir / "manifest.json"
    try:
        st = manifest_path.lstat()
    except OSError as error:
        fail(f"manifest.json missing ({error})")
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        fail("manifest.json must be a regular file")
    manifest = parse_json_file(manifest_path, "manifest.json")
    if type(manifest) is not dict:
        fail("manifest.json: expected JSON object")
    expected_keys = {
        "ruleVersion",
        "kind",
        "binding",
        "options",
        "evidence",
        "records",
        "verdicts",
        "verdictErrors",
    }
    if set(manifest) != expected_keys:
        fail("manifest.json: unexpected or missing top-level keys")
    if not is_int(manifest["ruleVersion"]) or manifest["ruleVersion"] != 1:
        fail("manifest.json: unsupported ruleVersion")
    if not is_str(manifest["kind"]) or manifest["kind"] not in VALID_KINDS:
        fail("manifest.json: unsupported kind")
    validate_manifest_binding(manifest["binding"])
    options = manifest["options"]
    if type(options) is not dict:
        fail("manifest.options: expected JSON object")
    option_keys = {"customMode", "audioProbe", "inspectInput", "observeGroup", "observeOverlay"}
    if set(options) != option_keys:
        fail("manifest.options: unexpected or missing keys")
    for key in option_keys:
        if not is_bool(options[key]):
            fail(f"manifest.options.{key}: expected boolean")
    return manifest


def load_leg_maps(manifest: dict[str, object]) -> set[str]:
    records = validate_hash_map(manifest["records"], "manifest.records", allow_empty=True)
    verdicts = validate_hash_map(manifest["verdicts"], "manifest.verdicts", allow_empty=True)
    errors = validate_hash_map(manifest["verdictErrors"], "manifest.verdictErrors", allow_empty=True)
    legs_for: dict[str, set[str]] = {}
    for label, mapping, pattern in (
        ("records", records, RECORD_KEY),
        ("verdicts", verdicts, VERDICT_KEY),
        ("verdictErrors", errors, ERR_KEY),
    ):
        legs: set[str] = set()
        for key in mapping:
            match = pattern.fullmatch(key)
            if not match:
                fail(f"manifest.{label}: invalid leg key {key}")
            legs.add(match.group(1))
        legs_for[label] = legs
    if not (legs_for["records"] == legs_for["verdicts"] == legs_for["verdictErrors"]):
        fail("manifest records/verdicts/verdictErrors: leg sets differ")
    if not legs_for["records"] <= set(LEGS):
        fail("manifest: unexpected leg name")
    return legs_for["records"]


def check_accounting(
    run_dir: Path,
    files: set[str],
    manifest: dict[str, object],
    expected_legs: set[str],
) -> dict[str, str]:
    evidence = validate_hash_map(manifest["evidence"], "manifest.evidence")
    records = validate_hash_map(manifest["records"], "manifest.records", allow_empty=True)
    verdicts = validate_hash_map(manifest["verdicts"], "manifest.verdicts", allow_empty=True)
    errors = validate_hash_map(manifest["verdictErrors"], "manifest.verdictErrors", allow_empty=True)
    if {key for key in records} != {f"{leg}.v1.json" for leg in expected_legs}:
        fail("manifest.records: inconsistent leg keys")
    if {key for key in verdicts} != {f"{leg}.verdict.json" for leg in expected_legs}:
        fail("manifest.verdicts: inconsistent leg keys")
    if {key for key in errors} != {f"{leg}.verdict.err" for leg in expected_legs}:
        fail("manifest.verdictErrors: inconsistent leg keys")
    for key in evidence:
        if (
            key in RESERVED_NAMES
            or RECORD_KEY.fullmatch(key)
            or VERDICT_KEY.fullmatch(key)
            or ERR_KEY.fullmatch(key)
        ):
            fail(f"manifest.evidence: forbidden path {key}")
    seen: dict[str, str] = {}
    for label, mapping in (
        ("evidence", evidence),
        ("records", records),
        ("verdicts", verdicts),
        ("verdictErrors", errors),
    ):
        for key in mapping:
            if key in seen:
                fail(f"file listed in multiple manifest maps: {key}")
            seen[key] = label
            if key not in files:
                fail(f"listed file missing from run directory: {key}")
    for rel in sorted(files):
        if rel in RESERVED_NAMES:
            continue
        if rel not in seen:
            fail(f"unlisted extra file in run directory: {rel}")
    for rel in sorted(seen):
        if rel not in files:
            fail(f"listed file is missing: {rel}")
        target = ensure_inside(run_dir, rel, "manifest")
        if sha256_file(target) != (
            evidence.get(rel) or records.get(rel) or verdicts.get(rel) or errors.get(rel)
        ):
            fail(f"sha256 mismatch for {rel}")
    return evidence


def read_bytes(run_dir: Path, rel: str) -> bytes:
    target = ensure_inside(run_dir, rel, "evidence")
    try:
        return target.read_bytes()
    except OSError as error:
        fail(f"unable to read {rel}: {error}")


def check_artifacts_and_candidate(
    run_dir: Path, manifest: dict[str, object], evidence: dict[str, str]
) -> None:
    binding = manifest["binding"]
    if "artifacts.sha256" not in evidence:
        fail("artifacts.sha256 must be listed in manifest.evidence")
    if "candidate.json" not in evidence:
        fail("candidate.json must be listed in manifest.evidence")
    raw = read_bytes(run_dir, "artifacts.sha256")
    if hashlib.sha256(raw).hexdigest() != binding["artifactManifestSha256"]:
        fail("artifacts.sha256 does not match binding.artifactManifestSha256")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as error:
        fail(f"artifacts.sha256: invalid UTF-8 ({error})")
    entries: dict[str, str] = {}
    for line in text.splitlines():
        match = ARTIFACT_LINE.fullmatch(line)
        if not match:
            fail("artifacts.sha256: malformed or duplicate entry")
        path, digest = match.group(2), match.group(1)
        if path in entries:
            fail("artifacts.sha256: malformed or duplicate entry")
        entries[path] = digest
    for path, key in ARTIFACT_PATHS.items():
        if entries.get(path) != binding[key]:
            fail(f"artifacts.sha256: mismatch for {path}")

    candidate = parse_json_file(run_dir / "candidate.json", "candidate.json")
    if type(candidate) is not dict:
        fail("candidate.json: expected JSON object")
    for key in (
        "serial",
        "tree",
        "appSha256",
        "testSha256",
        "helperJarSha256",
        "sinkName",
        "observerSha256",
        "host",
    ):
        if key not in candidate or not same_json(candidate[key], binding[key]):
            fail(f"candidate.json: binding mismatch for {key}")
    if "profile" in candidate and candidate["profile"] != binding["profile"]:
        fail("candidate.json: binding mismatch for profile")
    pid = candidate.get("appPid")
    if is_str(pid) and re.fullmatch(r"[0-9]+", pid):
        candidate_pid = int(pid)
    elif is_pos_int(pid):
        candidate_pid = pid
    else:
        fail("candidate.json: invalid appPid")
    if candidate_pid != binding["appPid"]:
        fail("candidate.json: binding mismatch for appPid")


def check_packages(value: object) -> bool:
    return (
        type(value) is list
        and "me.trinitrix.mirax" in value
        and "me.trinitrix.mirax.test" in value
    )


def check_cleanup_fields(label: str, value: object, failures: list[str]) -> None:
    if type(value) is not dict:
        failures.append(f"{label}: cleanup summary missing")
        return
    checks = (
        (value.get("helperAttempted") is True, "helperAttempted is not true"),
        (value.get("helperStarted") is True, "helperStarted is not true"),
        (value.get("helperStopped") is True, "helperStopped is not true"),
        (is_int(value.get("advertiseStopExit")) and value.get("advertiseStopExit") == 0,
         "advertiseStopExit is not 0"),
        (value.get("receiverStopped") is True, "receiverStopped is not true"),
        (value.get("hostReset") is True, "hostReset is not true"),
        (check_packages(value.get("packagesRemoved")), "packagesRemoved is incomplete"),
    )
    for ok, message in checks:
        if not ok:
            failures.append(f"{label}: {message}")


def host_content_checks(
    run_dir: Path, manifest: dict[str, object], evidence: dict[str, str]
) -> list[str]:
    failures: list[str] = []
    binding = manifest["binding"]

    preflight = parse_json_file(run_dir / "preflight.json", "preflight.json")
    if type(preflight) is not dict:
        failures.append("preflight.json: expected object")
    else:
        result = preflight.get("result")
        if type(result) is not dict or result.get("Ok") is not True:
            failures.append("preflight.json: result.Ok is not true")

    phone = parse_json_file(run_dir / "phone-preflight.json", "phone-preflight.json")
    if type(phone) is not dict or phone.get("ok") is not True:
        failures.append("phone-preflight.json: ok is not true")

    reset_rows: list[object] = []
    try:
        reset_text = read_bytes(run_dir, "host-reset.jsonl").decode("utf-8")
    except UnicodeDecodeError as error:
        fail(f"host-reset.jsonl: invalid UTF-8 ({error})")
    for number, line in enumerate(reset_text.splitlines(), 1):
        if not line.strip():
            continue
        try:
            row = json.loads(
                line,
                object_pairs_hook=no_duplicates,
                parse_constant=reject_constant,
            )
        except ValueError as error:
            fail(f"host-reset.jsonl:{number}: invalid JSON ({error})")
        reset_rows.append(row)
    clean_rows = 0
    for row in reset_rows:
        if type(row) is not dict:
            failures.append("host-reset.jsonl: row is not an object")
            continue
        outcome = row.get("outcome")
        if outcome in ("Residual", "Unverified", "Failed", "Refused"):
            failures.append(f"host-reset.jsonl: outcome {outcome}")
        if row.get("action") == "FinalState" and outcome == "Clean":
            clean_rows += 1
    if clean_rows < 2:
        failures.append("host-reset.jsonl: fewer than two FinalState Clean rows")

    cleanup = parse_json_file(run_dir / "cleanup.json", "cleanup.json")
    check_cleanup_fields("cleanup.json", cleanup, failures)

    actions = parse_json_file(run_dir / "run-actions.json", "run-actions.json")
    if type(actions) is not dict:
        failures.append("run-actions.json: expected object")
    else:
        if actions.get("failure") is not None:
            failures.append("run-actions.json: failure is set")
        fresh = actions.get("freshInstall")
        if type(fresh) is not dict or type(fresh.get("uninstalled")) is not list:
            failures.append("run-actions.json: freshInstall.uninstalled is not a list")
        seed = actions.get("prefsSeed")
        observers = binding["observerSha256"]
        if type(seed) is not dict or not is_str(seed.get("relative")):
            failures.append("run-actions.json: prefsSeed.relative is missing")
        elif seed.get("relative") not in observers:
            failures.append("run-actions.json: prefsSeed.relative is not an observer")
        elif seed.get("sha256") != observers[seed.get("relative")]:
            failures.append("run-actions.json: prefsSeed.sha256 mismatch")
        receiver = actions.get("receiver")
        if type(receiver) is not dict or not is_int(receiver.get("pid")) or \
                receiver.get("pid") != binding["appPid"]:
            failures.append("run-actions.json: receiver.pid mismatch")
        elif "serial" in receiver and receiver.get("serial") != binding["serial"]:
            failures.append("run-actions.json: receiver.serial mismatch")
        helper = actions.get("helper")
        helper_ok = type(helper) is dict
        if not helper_ok or not is_int(helper.get("startExit")) or helper.get("startExit") != 0 or \
                not is_int(helper.get("stopExit")) or helper.get("stopExit") != 0:
            failures.append("run-actions.json: helper exit status is not 0")
        advertise = actions.get("advertise")
        advertise_ok = type(advertise) is dict
        if not advertise_ok or not is_int(advertise.get("startExit")) or \
                advertise.get("startExit") != 0 or not is_int(advertise.get("stopExit")) or \
                advertise.get("stopExit") != 0:
            failures.append("run-actions.json: advertise exit status is not 0")
        retained = actions.get("retained")
        if type(retained) is not dict or not is_int(retained.get("exit")):
            failures.append("run-actions.json: retained.exit is missing")
        elif retained.get("exit") != 0:
            failures.append(f"retained exit {retained.get('exit')}")
        if "cleanup" in actions:
            action_cleanup = actions.get("cleanup")
            check_cleanup_fields("run-actions.json cleanup", action_cleanup, failures)
            if type(action_cleanup) is dict and type(cleanup) is dict:
                for key in (
                    "helperAttempted",
                    "helperStarted",
                    "helperStopped",
                    "advertiseStopExit",
                    "receiverStopped",
                    "packagesRemoved",
                    "hostReset",
                    "receiverPid",
                ):
                    if key in action_cleanup and key in cleanup and not same_json(
                        action_cleanup[key], cleanup[key]
                    ):
                        failures.append(
                            f"run-actions.json: cleanup.{key} differs from cleanup.json"
                        )
        if type(cleanup) is dict:
            def consistent(section: object, key: str, cleanup_key: str) -> None:
                if type(section) is dict and key in section and cleanup_key in cleanup:
                    if not same_json(section[key], cleanup[cleanup_key]):
                        failures.append(
                            f"run-actions.json: {key} differs from cleanup.{cleanup_key}"
                        )

            consistent(helper, "attempted", "helperAttempted")
            consistent(helper, "started", "helperStarted")
            consistent(helper, "stopped", "helperStopped")
            consistent(receiver, "pid", "receiverPid")
            consistent(advertise, "stopExit", "advertiseStopExit")

    receiver_file = parse_json_file(run_dir / "receiver.json", "receiver.json")
    if type(receiver_file) is not dict or not is_int(receiver_file.get("pid")) or \
            receiver_file.get("pid") != binding["appPid"]:
        failures.append("receiver.json: pid mismatch")
    if type(receiver_file) is not dict or receiver_file.get("serial") != binding["serial"]:
        failures.append("receiver.json: serial mismatch")

    log_checks = (
        ("adb-helper/start.log", lambda text: "owner=HELPER" in text, "owner=HELPER"),
        ("adb-helper/stop.log", lambda text: "Helper stopped" in text, "Helper stopped"),
        (
            "advertise-start.log",
            lambda text: re.search(r'"verified"\s*:\s*"start"', text) is not None,
            '"verified": "start"',
        ),
        (
            "advertise-stop.log",
            lambda text: re.search(r'"verified"\s*:\s*"stop"', text) is not None,
            '"verified": "stop"',
        ),
    )
    for rel, predicate, marker in log_checks:
        try:
            text = read_bytes(run_dir, rel).decode("utf-8")
        except UnicodeDecodeError:
            failures.append(f"{rel}: invalid UTF-8")
            continue
        if not predicate(text):
            failures.append(f"{rel}: missing {marker}")
    # helper-stderr.log may be empty; existence and hash were already sealed.
    _ = evidence
    return failures


def opt_bool(run: dict[str, object], key: str, label: str) -> bool | None:
    value = run.get(key)
    if value is None:
        return None
    if not is_bool(value):
        fail(f"record {label}.{key}: expected boolean or null")
    return value


def default_bool(run: dict[str, object], key: str, label: str) -> bool:
    value = run.get(key)
    if value is None:
        return False
    if not is_bool(value):
        fail(f"record {label}.{key}: expected boolean")
    return value


def parse_mode(value: object, label: str, *, optional: bool) -> tuple[int, int, int] | None:
    if value is None:
        if optional:
            return None
        fail(f"record {label}: expected mode object")
    if type(value) is not dict:
        fail(f"record {label}: expected mode object")
    fields: list[int] = []
    for key in ("width", "height", "refreshHz"):
        item = value.get(key)
        if not is_int(item):
            fail(f"record {label}.{key}: expected integer")
        fields.append(item)
    return (fields[0], fields[1], fields[2])


def parse_disconnect(
    run: dict[str, object], key: str
) -> tuple[bool | None, bool | None, bool | None] | None:
    if key not in run or run[key] is None:
        return None
    value = run[key]
    if type(value) is not dict:
        fail(f"record run.{key}: expected object or null")
    fields: list[bool | None] = []
    for field in ("projectionStopped", "inputStopped", "sinkReady"):
        item = value.get(field)
        if item is None:
            fields.append(None)
        elif is_bool(item):
            fields.append(item)
        else:
            fail(f"record run.{key}.{field}: expected boolean or null")
    return (fields[0], fields[1], fields[2])


def compute_results(run: object) -> dict[str, str]:
    if type(run) is not dict:
        fail("record run: expected JSON object")
    label = "run"
    preferred = parse_mode(run.get("preferredMode"), f"{label}.preferredMode", optional=False)
    offer_raw = run.get("offer")
    if type(offer_raw) is not list:
        fail("record run.offer: expected array")
    offer = set()
    for index, item in enumerate(offer_raw):
        mode = parse_mode(item, f"{label}.offer[{index}]", optional=False)
        offer.add(mode)
    selected = parse_mode(run.get("m4Selection"), f"{label}.m4Selection", optional=True)
    stream = parse_mode(run.get("streamMode"), f"{label}.streamMode", optional=True)
    query_raw = run.get("m3Query")
    if query_raw is None:
        query: set[str] | None = None
    elif type(query_raw) is list and all(is_str(item) for item in query_raw):
        query = set(query_raw)
    else:
        fail("record run.m3Query: expected array of strings or null")
    custom_requested = parse_mode(
        run.get("customRequested"), f"{label}.customRequested", optional=True
    )
    custom_offered = opt_bool(run, "customOffered", label)
    marker = opt_bool(run, "markerAdvanced", label)
    corners = opt_bool(run, "cornersIntact", label)
    windows_end = parse_disconnect(run, "windowsEnd")
    panel_end = parse_disconnect(run, "panelEnd")
    drop_observed = default_bool(run, "dropObserved", label)
    unexpected_drop = default_bool(run, "unexpectedDrop", label)
    echo = opt_bool(run, "echoAdvanced", label)
    lpcm = default_bool(run, "lpcmNegotiated", label)
    audio = opt_bool(run, "audioSequence", label)

    contacts_raw = run.get("nativeContacts")
    if contacts_raw is None:
        contacts: list[tuple[str, str]] | None = None
    elif type(contacts_raw) is list:
        contacts = []
        for index, contact in enumerate(contacts_raw):
            if type(contact) is not dict or not is_str(contact.get("kind")) or \
                    not is_str(contact.get("region")):
                fail(f"record run.nativeContacts[{index}]: invalid contact")
            contacts.append((contact["kind"], contact["region"]))
    else:
        fail("record run.nativeContacts: expected array or null")

    stimulus_raw = run.get("touchStimulus")
    if stimulus_raw is None:
        stimulus: tuple[str, str] | None = None
    elif type(stimulus_raw) is dict and is_str(stimulus_raw.get("kind")) and \
            is_str(stimulus_raw.get("region")):
        stimulus = (stimulus_raw["kind"], stimulus_raw["region"])
    else:
        fail("record run.touchStimulus: expected object or null")

    def negotiation() -> str:
        if selected is None or stream is None:
            return "UNKNOWN"
        if preferred not in offer:
            return "FAIL"
        if selected != preferred:
            return "FAIL"
        if stream != selected:
            return "FAIL"
        return "PASS"

    def custom_mode() -> str:
        if custom_requested is None:
            return "NOT_RUN"
        if query is None or custom_offered is None:
            return "UNKNOWN"
        if "microsoft_custom_video_formats" not in query or not custom_offered:
            return "WAIVED"
        if selected is None or stream is None:
            return "UNKNOWN"
        if selected != custom_requested:
            return "FAIL"
        if stream != selected:
            return "FAIL"
        return "PASS"

    def progress() -> str:
        if marker is None:
            return "UNKNOWN"
        return "PASS" if marker else "FAIL"

    def geometry() -> str:
        if corners is None:
            return "UNKNOWN"
        return "PASS" if corners else "FAIL"

    def disconnect(path: tuple[bool | None, bool | None, bool | None] | None) -> str:
        if path is None:
            return "NOT_RUN"
        if any(item is None for item in path):
            return "UNKNOWN"
        return "PASS" if all(path) else "FAIL"

    def drop_watch() -> str:
        if not drop_observed:
            return "UNKNOWN"
        return "FAIL" if unexpected_drop else "PASS"

    def input_delivery() -> str:
        if stimulus is None:
            return "NOT_RUN"
        if contacts is None:
            return "UNKNOWN"
        if any(kind == stimulus[0] and region == stimulus[1] for kind, region in contacts):
            return "PASS"
        return "FAIL"

    delivery = input_delivery()

    def input_echo() -> str:
        if stimulus is None:
            return "NOT_RUN"
        if delivery != "PASS":
            return "NOT_RUN"
        if echo is None:
            return "UNKNOWN"
        return "PASS" if echo else "FAIL"

    def audio_sequence() -> str:
        if not lpcm:
            return "NOT_RUN"
        if audio is None:
            return "UNKNOWN"
        return "PASS" if audio else "FAIL"

    return {
        "negotiation": negotiation(),
        "customMode": custom_mode(),
        "pictureProgress": progress(),
        "pictureGeometry": geometry(),
        "inputDelivery": delivery,
        "inputEcho": input_echo(),
        "audioSequence": audio_sequence(),
        "windowsEnd": disconnect(windows_end),
        "panelEnd": disconnect(panel_end),
        "dropWatch": drop_watch(),
    }


def validate_record_binding(
    binding: dict[str, object],
    leg: str,
    kind: str,
    manifest: dict[str, object],
) -> None:
    manifest_binding = manifest["binding"]
    options = manifest["options"]
    nonce = binding.get("nonce")
    if not is_str(nonce) or not NONCE.fullmatch(nonce):
        fail(f"{leg}: invalid record nonce")
    tree = binding.get("tree")
    if not is_str(tree) or not HEX40.fullmatch(tree) or tree != manifest_binding["tree"]:
        fail(f"{leg}: record tree mismatch")
    if not is_pos_int(binding.get("appPid")) or binding["appPid"] != manifest_binding["appPid"]:
        fail(f"{leg}: record appPid mismatch")
    for key in ("serial", "sinkName", "host", "profile"):
        if not is_str(binding.get(key)) or binding[key] != manifest_binding[key]:
            fail(f"{leg}: record {key} mismatch")
    for key in ("appSha256", "testSha256", "helperJarSha256"):
        check_sha(binding.get(key), f"{leg}: record {key}")
        if binding[key] != manifest_binding[key]:
            fail(f"{leg}: record {key} mismatch")
    if not same_json(binding.get("observerSha256"), manifest_binding["observerSha256"]):
        fail(f"{leg}: record observerSha256 mismatch")
    if "inspectInput" in binding:
        if not is_bool(binding["inspectInput"]) or binding["inspectInput"] != options["inspectInput"]:
            fail(f"{leg}: record inspectInput mismatch")
    for flag in ("observeGroup", "observeOverlay"):
        if flag not in binding:
            continue
        value = binding[flag]
        if not is_bool(value):
            fail(f"{leg}: record {flag} must be boolean")
        if value and not (
            options[flag] and kind == "retained" and OPTIONAL_CASES[flag][0] == leg
        ):
            fail(f"{leg}: record binding requests unexpected {flag}")
    if kind == "discovery":
        if "sessionId" in binding:
            fail(f"{leg}: discovery binding must not have sessionId")
        exit_code = binding.get("driverExit")
        if not is_int(exit_code) or exit_code <= 0:
            fail(f"{leg}: discovery driverExit must be positive")
    else:
        session = binding.get("sessionId")
        if not is_str(session) or not SESSION.fullmatch(session):
            fail(f"{leg}: invalid retained sessionId")
        if not is_int(binding.get("driverExit")):
            fail(f"{leg}: retained driverExit must be an integer")


def load_leg(
    run_dir: Path,
    manifest: dict[str, object],
    evidence: dict[str, str],
    leg: str,
) -> dict[str, object]:
    record_rel = f"{leg}.v1.json"
    verdict_rel = f"{leg}.verdict.json"
    record = parse_json_bytes(read_bytes(run_dir, record_rel), record_rel)
    if type(record) is not dict:
        fail(f"{record_rel}: expected JSON object")
    if not is_int(record.get("ruleVersion")) or record["ruleVersion"] != 1:
        fail(f"{record_rel}: unsupported ruleVersion")
    binding = record.get("binding")
    if type(binding) is not dict:
        fail(f"{record_rel}: missing binding")
    if not same_json(record.get("evidence"), evidence):
        fail(f"{record_rel}: evidence map differs from manifest")
    scenario = binding.get("scenario")
    discovery_scenario = f"discovery-{leg}"
    retained_scenario = f"retained-{leg}"
    if scenario == discovery_scenario:
        kind = "discovery"
    elif scenario == retained_scenario:
        kind = "retained"
    else:
        fail(f"{record_rel}: scenario does not match leg {leg}")
    validate_record_binding(binding, leg, kind, manifest)
    if kind == "discovery":
        if set(record) != {"ruleVersion", "binding", "evidence"}:
            fail(f"{record_rel}: unexpected discovery record keys")
        run = None
        recomputed = None
    else:
        if set(record) != {"ruleVersion", "binding", "evidence", "run"}:
            fail(f"{record_rel}: unexpected retained record keys")
        run = record["run"]
        recomputed = compute_results(run)

    sealed = parse_json_bytes(read_bytes(run_dir, verdict_rel), verdict_rel)
    if type(sealed) is not dict:
        fail(f"{verdict_rel}: expected JSON object")
    if set(sealed) != {"binding", "ruleVersion", "evidence", "results"}:
        fail(f"{verdict_rel}: unexpected verdict keys")
    if not is_int(sealed.get("ruleVersion")) or sealed["ruleVersion"] != 1:
        fail(f"{verdict_rel}: unsupported ruleVersion")
    if not same_json(sealed.get("binding"), binding):
        fail(f"{verdict_rel}: binding differs from record")
    if not same_json(sealed.get("evidence"), evidence):
        fail(f"{verdict_rel}: evidence differs from manifest")
    sealed_results = sealed.get("results")
    if type(sealed_results) is not dict:
        fail(f"{verdict_rel}: results must be an object")
    if kind == "discovery":
        if set(sealed_results) != {"discovery", "negotiation"}:
            fail(f"{verdict_rel}: unexpected discovery result keys")
        discovery = sealed_results.get("discovery")
        if discovery not in ("FAIL", "UNKNOWN"):
            fail(f"{verdict_rel}: invalid discovery outcome")
        if sealed_results.get("negotiation") != "NOT_RUN":
            fail(f"{verdict_rel}: discovery negotiation must be NOT_RUN")
        results = {"discovery": discovery, "negotiation": "NOT_RUN"}
    else:
        results = recomputed
        assert results is not None
        for key in REQUIRED_CASES:
            if key not in sealed_results:
                fail(f"{verdict_rel}: sealed verdict contradicts recomputed verdict (missing {key})")
            if sealed_results[key] != results[key]:
                fail(f"{verdict_rel}: sealed verdict contradicts recomputed verdict")
        allowed_optional = {
            optional_key
            for flag, (target_leg, optional_key) in OPTIONAL_CASES.items()
            if manifest["options"][flag] and target_leg == leg
        }
        for key, value in sealed_results.items():
            if key in REQUIRED_CASES:
                continue
            if key not in allowed_optional:
                fail(f"{verdict_rel}: unexpected result key {key}")
            if value not in ("PASS", "UNKNOWN"):
                fail(f"{verdict_rel}: invalid optional result {key}")
    return {
        "leg": leg,
        "kind": kind,
        "scenario": scenario,
        "binding": binding,
        "run": run,
        "results": results,
        "sealed_results": sealed_results,
    }


def validate_optional_checks(
    legs: dict[str, dict[str, object]],
    manifest: dict[str, object],
    evidence: dict[str, str],
) -> dict[str, str]:
    optional_states: dict[str, str] = {}
    options = manifest["options"]
    profile = manifest["binding"]["profile"]
    for flag, (target_leg, optional_key) in OPTIONAL_CASES.items():
        requested = options[flag]
        if not requested:
            for leg, info in legs.items():
                binding = info["binding"]
                if binding.get(flag) is True:
                    fail(f"{leg}: unexpected {flag} binding")
                if optional_key in info["sealed_results"]:
                    fail(f"{leg}: unexpected optional result {optional_key}")
            continue
        leg_info = legs.get(target_leg)
        if leg_info is None or leg_info["kind"] != "retained":
            fail(f"{flag} requested without retained {target_leg} leg")
        binding = leg_info["binding"]
        if binding.get(flag) is not True:
            fail(f"{flag} requested but {target_leg} binding does not request it")
        sealed = leg_info["sealed_results"]
        if optional_key not in sealed or sealed[optional_key] not in ("PASS", "UNKNOWN"):
            fail(f"{flag} requested but sealed {optional_key} is missing or invalid")
        value = sealed[optional_key]
        results = leg_info["results"]
        if value == "PASS":
            driver_exit = binding.get("driverExit")
            if not is_int(driver_exit) or driver_exit != 0:
                fail(f"{optional_key}: forged PASS with driver exit")
            if flag == "observeOverlay":
                if any(outcome == "FAIL" for outcome in results.values()):
                    fail(f"{optional_key}: forged PASS with a failing result")
                run = leg_info["run"]
                assert type(run) is dict
                windows_end = run.get("windowsEnd")
                projection_stopped = (
                    type(windows_end) is dict and windows_end.get("projectionStopped") is True
                )
                if not (
                    leg_info["scenario"] == "retained-readiness"
                    and profile == "standard"
                    and projection_stopped
                    and results["pictureProgress"] == "PASS"
                    and results["pictureGeometry"] == "PASS"
                    and results["dropWatch"] == "PASS"
                    and "readiness/overlay-error.log" not in evidence
                ):
                    fail("overlayPixels: forged PASS without required readiness conditions")
            else:
                run = leg_info["run"]
                assert type(run) is dict
                panel_end = run.get("panelEnd")
                projection_stopped = (
                    type(panel_end) is dict and panel_end.get("projectionStopped") is True
                )
                if not (
                    leg_info["scenario"] == "retained-panel"
                    and projection_stopped
                    and results["pictureProgress"] == "PASS"
                    and results["dropWatch"] == "PASS"
                ):
                    fail("savedGroupWithEmptyHistory: forged PASS without required conditions")
        optional_states[flag] = value
    return optional_states


def validate_checkout(root: Path, binding: dict[str, object]) -> None:
    def git(*arguments: str) -> str:
        command = ["git", "--no-optional-locks", "-C", str(root), *arguments]
        try:
            completed = subprocess.run(
                command,
                capture_output=True,
                text=True,
                encoding="utf-8",
                timeout=60,
            )
        except (OSError, subprocess.TimeoutExpired) as error:
            fail(f"Wrong candidate checkout: {error}")
        if completed.returncode != 0:
            fail("Wrong candidate checkout: git query failed")
        return completed.stdout.strip()

    if git("rev-parse", "HEAD") != binding["commit"]:
        fail("Wrong candidate checkout: commit mismatch")
    if git("rev-parse", "HEAD^{tree}") != binding["tree"]:
        fail("Wrong candidate checkout: tree mismatch")
    observer_dir = root / "tools" / "windows-e2e"
    if not observer_dir.is_dir():
        fail("Wrong candidate checkout: missing observer directory")
    inventory: dict[str, str] = {}
    for directory, _, filenames in os.walk(observer_dir):
        for filename in filenames:
            path = Path(directory) / filename
            suffix = path.suffix.lower()
            if suffix not in (".ps1", ".py", ".xml"):
                continue
            if path.name.lower().endswith(".tests.ps1"):
                continue
            rel = path.relative_to(root).as_posix()
            inventory[rel] = sha256_file(path)
    pointer_probe = "tools/pointer-probe/MultiTouchProbe.cs"
    observer_binding = binding["observerSha256"]
    assert type(observer_binding) is dict
    if pointer_probe in observer_binding:
        probe_path = root.joinpath(*pointer_probe.split("/"))
        if probe_path.is_file():
            inventory[pointer_probe] = sha256_file(probe_path)
    if not same_json(inventory, observer_binding):
        fail("Wrong candidate checkout: observer inventory mismatch")
    for rel, key in ARTIFACT_PATHS.items():
        artifact = root.joinpath(*rel.split("/"))
        if not artifact.is_file():
            fail(f"Wrong candidate checkout: missing artifact {rel}")
        if sha256_file(artifact) != binding[key]:
            fail(f"Wrong candidate checkout: artifact mismatch {rel}")


def build_output(
    manifest: dict[str, object],
    legs: dict[str, dict[str, object]],
    optional_states: dict[str, str],
    control_failures: list[str],
) -> dict[str, object]:
    options = manifest["options"]
    profile = manifest["binding"]["profile"]
    custom_required = bool(options["customMode"]) or profile == "custom"
    case_results: dict[str, object] = {}
    for leg in LEGS:
        if leg not in legs:
            continue
        info = legs[leg]
        results = info["results"]
        assert type(results) is dict
        sealed_results = info["sealed_results"]
        assert type(sealed_results) is dict
        if info["kind"] == "discovery":
            outcome = results["discovery"]
            optional_obj = None
        else:
            outcomes = [
                results["negotiation"],
                results["pictureProgress"],
                results["pictureGeometry"],
                results["panelEnd" if leg == "panel" else "windowsEnd"],
                results["dropWatch"],
            ]
            if custom_required:
                outcomes.append(results["customMode"])
            if options["audioProbe"]:
                outcomes.append(results["audioSequence"])
            if "FAIL" in outcomes:
                outcome = "FAIL"
            elif any(value in ("UNKNOWN", "NOT_RUN") for value in outcomes):
                outcome = "UNKNOWN"
            elif "PASS" in outcomes:
                outcome = "PASS"
            else:
                outcome = "UNKNOWN"
            found: dict[str, str] = {}
            for flag, (target_leg, optional_key) in OPTIONAL_CASES.items():
                if target_leg == leg and optional_key in sealed_results:
                    found[optional_key] = sealed_results[optional_key]
            optional_obj = found or None
        case_results[leg] = {
            "kind": info["kind"],
            "scenario": info["scenario"],
            "results": results,
            "optional": optional_obj,
            "outcome": outcome,
        }

    required: list[dict[str, object]] = []
    waived: list[dict[str, object]] = []
    change_triggered: list[dict[str, object]] = []
    for leg in LEGS:
        info = legs.get(leg)
        end_case = "panelEnd" if leg == "panel" else "windowsEnd"
        base = [
            ("negotiation", "negotiation"),
            ("pictureProgress", "pictureProgress"),
            ("pictureGeometry", "pictureGeometry"),
            (end_case, end_case),
            ("dropWatch", "dropWatch"),
        ]
        if info is None:
            for _, name in base:
                required.append({
                    "case": f"{leg}.{name}",
                    "outcome": "NOT_RUN",
                    "reason": "missing sealed leg record",
                })
            continue
        results = info["results"]
        assert type(results) is dict
        if info["kind"] == "discovery":
            for _, name in base:
                required.append({
                    "case": f"{leg}.{name}",
                    "outcome": "NOT_RUN",
                    "reason": "pre-dispatch discovery stop",
                })
            required.append({
                "case": f"{leg}.discovery",
                "outcome": results["discovery"],
            })
        else:
            for key, name in base:
                required.append({"case": f"{leg}.{name}", "outcome": results[key]})

    if custom_required:
        for leg in LEGS:
            info = legs.get(leg)
            if info is None or info["kind"] != "retained":
                continue
            results = info["results"]
            assert type(results) is dict
            value = results["customMode"]
            required.append({"case": f"{leg}.customMode", "outcome": value})
            if value == "WAIVED":
                waived.append({"case": f"{leg}.customMode", "outcome": "WAIVED"})
    else:
        change_triggered.append({
            "case": "customMode",
            "state": "NOT_RUN",
            "reason": "CustomMode not requested",
        })

    if options["audioProbe"]:
        for leg in LEGS:
            info = legs.get(leg)
            if info is None or info["kind"] != "retained":
                continue
            results = info["results"]
            assert type(results) is dict
            required.append({
                "case": f"{leg}.audioSequence",
                "outcome": results["audioSequence"],
            })
    else:
        change_triggered.append({
            "case": "audioSequence",
            "state": "NOT_RUN",
            "reason": "AudioProbe not requested",
        })

    for flag, display in (("observeGroup", "ObserveGroup"), ("observeOverlay", "ObserveOverlay")):
        if options[flag]:
            change_triggered.append({
                "case": flag,
                "state": optional_states[flag],
                "reason": f"{display} requested",
            })
        else:
            change_triggered.append({
                "case": flag,
                "state": "NOT_RUN",
                "reason": f"{display} not requested",
            })

    follow_up_reason = "#138/#189 follow-up: descoped, never claimed complete"
    not_run = [
        {"case": case, "state": "NOT_RUN", "reason": follow_up_reason}
        for case in (
            "nativeContactAndEcho",
            "oneSidedInputNegatives",
            "sameSessionTouchToggle",
            "peerScopedFreshPairing",
            "overlayPixelsFollowUp",
        )
    ]

    aggregate = "PASS"
    leg_fail = any(
        outcome == "FAIL"
        for info in legs.values()
        for outcome in info["results"].values()  # type: ignore[union-attr]
    )
    required_outcomes = [entry["outcome"] for entry in required]
    if control_failures or any(o == "FAIL" for o in required_outcomes) or leg_fail:
        aggregate = "FAIL"
    elif (
        any(o in ("UNKNOWN", "NOT_RUN") for o in required_outcomes)
        or any(
            optional_states[flag] == "UNKNOWN"
            for flag in ("observeGroup", "observeOverlay")
            if options[flag]
        )
        or not legs
        or not any(o == "PASS" for o in required_outcomes)
    ):
        aggregate = "UNKNOWN"

    return {
        "schema": SCHEMA,
        "ruleVersion": 1,
        "binding": manifest["binding"],
        "caseResults": case_results,
        "matrix": {
            "required": required,
            "changeTriggered": change_triggered,
            "waived": waived,
            "notRun": not_run,
            "controlFailures": list(control_failures),
        },
        "aggregate": aggregate,
    }


def verify(run_dir: Path, expected_tree: str | None, checkout: str | None) -> bytes:
    manifest = load_manifest(run_dir)
    expected_legs = load_leg_maps(manifest)
    files = inventory_run_tree(run_dir)
    evidence = check_accounting(run_dir, files, manifest, expected_legs)
    binding = manifest["binding"]
    if expected_tree is not None:
        if not HEX40.fullmatch(expected_tree):
            fail("--expected-tree must be 40 lowercase hex characters")
        if expected_tree != binding["tree"]:
            fail("--expected-tree does not match manifest binding.tree")
    if checkout is not None:
        validate_checkout(Path(checkout), binding)
    kind = manifest["kind"]
    if kind == "windows-host-retained":
        for rel in HOST_REQUIRED:
            if rel not in evidence:
                fail(f"missing mandatory host artifact: {rel}")
    check_artifacts_and_candidate(run_dir, manifest, evidence)
    control_failures = (
        host_content_checks(run_dir, manifest, evidence)
        if kind == "windows-host-retained"
        else []
    )
    legs: dict[str, dict[str, object]] = {}
    for leg in LEGS:
        if leg in expected_legs:
            legs[leg] = load_leg(run_dir, manifest, evidence, leg)
    optional_states = validate_optional_checks(legs, manifest, evidence)
    payload = build_output(manifest, legs, optional_states, control_failures)
    text = json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    out_bytes = (text + "\n").encode("utf-8")
    verdict_path = run_dir / "verdict.json"
    try:
        verdict_lstat = verdict_path.lstat()
    except FileNotFoundError:
        verdict_lstat = None
    except OSError as error:
        fail(f"verdict.json: unable to inspect ({error})")
    if verdict_lstat is not None:
        if stat.S_ISLNK(verdict_lstat.st_mode) or not stat.S_ISREG(verdict_lstat.st_mode):
            fail("verdict.json must be a regular file when present")
        try:
            existing = verdict_path.read_bytes()
        except OSError as error:
            fail(f"verdict.json: unreadable ({error})")
        if existing != out_bytes:
            fail("verdict.json does not match recomputed canonical output")
    return out_bytes


def main(argv: list[str] | None = None) -> int:
    if argv is None:
        argv = sys.argv[1:]
    if len(argv) < 1:
        print("usage: verify_evidence.py <run-dir> [--expected-tree <40hex>] [--checkout <root>]",
              file=sys.stderr)
        return 2
    run_dir_arg: str | None = None
    expected_tree: str | None = None
    checkout: str | None = None
    index = 0
    while index < len(argv):
        arg = argv[index]
        if arg == "--expected-tree" or arg.startswith("--expected-tree="):
            if expected_tree is not None:
                print("verify_evidence: invalid --expected-tree", file=sys.stderr)
                return 2
            if arg.startswith("--expected-tree="):
                expected_tree = arg.split("=", 1)[1]
                index += 1
            elif index + 1 < len(argv):
                expected_tree = argv[index + 1]
                index += 2
            else:
                print("verify_evidence: invalid --expected-tree", file=sys.stderr)
                return 2
        elif arg == "--checkout" or arg.startswith("--checkout="):
            if checkout is not None:
                print("verify_evidence: invalid --checkout", file=sys.stderr)
                return 2
            if arg.startswith("--checkout="):
                checkout = arg.split("=", 1)[1]
                index += 1
            elif index + 1 < len(argv):
                checkout = argv[index + 1]
                index += 2
            else:
                print("verify_evidence: invalid --checkout", file=sys.stderr)
                return 2
        elif arg == "--run-dir" or arg.startswith("--run-dir="):
            if run_dir_arg is not None:
                print("verify_evidence: unexpected argument", file=sys.stderr)
                return 2
            if arg.startswith("--run-dir="):
                run_dir_arg = arg.split("=", 1)[1]
                index += 1
            elif index + 1 < len(argv):
                run_dir_arg = argv[index + 1]
                index += 2
            else:
                print("verify_evidence: invalid --run-dir", file=sys.stderr)
                return 2
        elif arg.startswith("-"):
            print(f"verify_evidence: unknown option {arg}", file=sys.stderr)
            return 2
        elif run_dir_arg is None:
            run_dir_arg = arg
            index += 1
        else:
            print("verify_evidence: unexpected argument", file=sys.stderr)
            return 2
    if run_dir_arg is None:
        print("usage: verify_evidence.py <run-dir> [--expected-tree <40hex>] [--checkout <root>]",
              file=sys.stderr)
        return 2
    try:
        out_bytes = verify(Path(run_dir_arg), expected_tree, checkout)
    except VerifyError as error:
        print(f"verify_evidence: {error}", file=sys.stderr)
        return 2
    except Exception as error:  # fail closed on any malformed input
        print(f"verify_evidence: integrity failure ({type(error).__name__}): {error}",
              file=sys.stderr)
        return 2
    sys.stdout.buffer.write(out_bytes)
    sys.stdout.buffer.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
