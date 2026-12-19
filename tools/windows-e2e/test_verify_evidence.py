"""Offline tests for the standalone Windows E2E evidence verifier."""

from __future__ import annotations

import hashlib
import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent
VERIFIER = ROOT / "verify_evidence.py"
LEGS = ("panel", "windows", "readiness")
CORE_OBSERVERS = (
    "tools/windows-e2e/WindowsCast.ps1",
    "tools/windows-e2e/Invoke-Retained.ps1",
    "tools/windows-e2e/Invoke-Leg.ps1",
    "tools/windows-e2e/sink_ui.py",
)
ARTIFACT_PATHS = (
    ("app/build/outputs/apk/debug/app-debug.apk", "appSha256"),
    ("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk", "testSha256"),
    ("wfd-helper/build/outputs/helper/mirax-helper.jar", "helperJarSha256"),
)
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
MODES = {
    "standard": {"width": 1280, "height": 720, "refreshHz": 30},
    "custom": {"width": 1536, "height": 960, "refreshHz": 30},
}


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def jbytes(obj: object) -> bytes:
    return json.dumps(obj, ensure_ascii=False).encode("utf-8")


def run_verify(run_dir: Path, *args: str, cwd: Path | None = None):
    env = os.environ.copy()
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    completed = subprocess.run(
        [sys.executable, str(VERIFIER), str(run_dir), *args],
        capture_output=True,
        env=env,
        cwd=str(cwd) if cwd else None,
        timeout=120,
    )
    return completed.returncode, completed.stdout, completed.stderr.decode("utf-8", "replace")


def write_file(run_dir: Path, rel: str, data: bytes) -> None:
    target = run_dir.joinpath(*rel.split("/"))
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(data)


def mode_tuple(value: object):
    if value is None:
        return None
    if not isinstance(value, dict):
        raise AssertionError(f"invalid mode in fixture: {value!r}")
    return (value["width"], value["height"], value["refreshHz"])


def fixture_results(run: dict) -> dict[str, str]:
    preferred = mode_tuple(run["preferredMode"])
    offer = {mode_tuple(item) for item in run["offer"]}
    selected = mode_tuple(run.get("m4Selection"))
    stream = mode_tuple(run.get("streamMode"))
    results: dict[str, str] = {}
    if selected is None or stream is None:
        results["negotiation"] = "UNKNOWN"
    elif preferred not in offer or selected != preferred or stream != selected:
        results["negotiation"] = "FAIL"
    else:
        results["negotiation"] = "PASS"
    custom_requested = mode_tuple(run.get("customRequested"))
    query = run.get("m3Query")
    offered = run.get("customOffered")
    if custom_requested is None:
        results["customMode"] = "NOT_RUN"
    elif query is None or offered is None:
        results["customMode"] = "UNKNOWN"
    elif "microsoft_custom_video_formats" not in query or not offered:
        results["customMode"] = "WAIVED"
    elif selected is None or stream is None:
        results["customMode"] = "UNKNOWN"
    elif selected != custom_requested or stream != selected:
        results["customMode"] = "FAIL"
    else:
        results["customMode"] = "PASS"
    marker = run.get("markerAdvanced")
    results["pictureProgress"] = "UNKNOWN" if marker is None else ("PASS" if marker else "FAIL")
    corners = run.get("cornersIntact")
    results["pictureGeometry"] = "UNKNOWN" if corners is None else ("PASS" if corners else "FAIL")

    def path_result(path: object) -> str:
        if path is None:
            return "NOT_RUN"
        values = [path.get("projectionStopped"), path.get("inputStopped"), path.get("sinkReady")]
        if any(value is None for value in values):
            return "UNKNOWN"
        return "PASS" if all(values) else "FAIL"

    results["windowsEnd"] = path_result(run.get("windowsEnd"))
    results["panelEnd"] = path_result(run.get("panelEnd"))
    if not run.get("dropObserved", False):
        results["dropWatch"] = "UNKNOWN"
    else:
        results["dropWatch"] = "FAIL" if run.get("unexpectedDrop", False) else "PASS"
    stimulus = run.get("touchStimulus")
    contacts = run.get("nativeContacts")
    if stimulus is None:
        results["inputDelivery"] = "NOT_RUN"
    elif contacts is None:
        results["inputDelivery"] = "UNKNOWN"
    elif any(c["kind"] == stimulus["kind"] and c["region"] == stimulus["region"] for c in contacts):
        results["inputDelivery"] = "PASS"
    else:
        results["inputDelivery"] = "FAIL"
    if stimulus is None:
        results["inputEcho"] = "NOT_RUN"
    elif results["inputDelivery"] != "PASS":
        results["inputEcho"] = "NOT_RUN"
    else:
        echo = run.get("echoAdvanced")
        results["inputEcho"] = "UNKNOWN" if echo is None else ("PASS" if echo else "FAIL")
    if not run.get("lpcmNegotiated", False):
        results["audioSequence"] = "NOT_RUN"
    else:
        audio = run.get("audioSequence")
        results["audioSequence"] = "UNKNOWN" if audio is None else ("PASS" if audio else "FAIL")
    return results


def base_run(profile: str, options: dict[str, bool]) -> dict:
    preferred = MODES["custom" if profile == "custom" else "standard"]
    run: dict[str, object] = {
        "m3Query": (
            ["wfd2_video_formats", "microsoft_custom_video_formats"]
            if profile == "custom"
            else ["wfd2_video_formats"]
        ),
        "offer": [dict(preferred)],
        "preferredMode": dict(preferred),
        "m4Selection": dict(preferred),
        "streamMode": dict(preferred),
        "markerAdvanced": True,
        "cornersIntact": True,
        "windowsEnd": {"projectionStopped": True, "inputStopped": True, "sinkReady": True},
        "panelEnd": {"projectionStopped": True, "inputStopped": True, "sinkReady": True},
        "dropObserved": True,
        "unexpectedDrop": False,
        "lpcmNegotiated": bool(options.get("audioProbe")),
        "audioSequence": True if options.get("audioProbe") else None,
    }
    if profile == "custom":
        run["customRequested"] = dict(preferred)
        run["customOffered"] = True
    return run


def host_artifacts(serial: str, app_pid: int, observer: dict[str, str], profile: str) -> dict[str, bytes]:
    cleanup = {
        "receiverPid": app_pid,
        "helperAttempted": True,
        "helperStarted": True,
        "helperStopped": True,
        "advertiseStopExit": 0,
        "receiverStopped": True,
        "packagesRemoved": ["me.trinitrix.mirax", "me.trinitrix.mirax.test"],
        "hostReset": True,
        "utc": "2026-12-19T00:00:00+00:00",
    }
    seed = "tools/windows-e2e/custom.xml" if profile == "custom" else "tools/windows-e2e/standard.xml"
    run_actions = {
        "utc": "2026-12-19T00:00:00+00:00",
        "failure": None,
        "freshInstall": {"uninstalled": ["me.trinitrix.mirax", "me.trinitrix.mirax.test"]},
        "prefsSeed": {"relative": seed, "sha256": observer[seed]},
        "receiver": {"pid": app_pid, "serial": serial},
        "helper": {
            "attempted": True,
            "started": True,
            "startExit": 0,
            "stopExit": 0,
            "stopped": True,
        },
        "advertise": {"attempted": True, "startExit": 0, "stopExit": 0},
        "retained": {"exit": 0},
    }
    reset_rows = [
        {"utc": "2026-12-19T00:00:00Z", "action": "FinalState", "target": None, "outcome": "Clean", "detail": ""},
        {"utc": "2026-12-19T00:01:00Z", "action": "FinalState", "target": None, "outcome": "Clean", "detail": ""},
    ]
    return {
        "run-actions.json": jbytes(run_actions),
        "preflight.json": jbytes({"utc": "2026-12-19T00:00:00Z", "state": {}, "result": {"Ok": True, "Errors": []}}),
        "phone-preflight.json": jbytes({"utc": "2026-12-19T00:00:00Z", "state": {"Serial": serial}, "ok": True}),
        "host-reset.jsonl": ("\n".join(json.dumps(row) for row in reset_rows) + "\n").encode("utf-8"),
        "receiver.json": jbytes({"pid": app_pid, "serial": serial, "utc": "2026-12-19T00:00:00Z"}),
        "cleanup.json": jbytes(cleanup),
        "adb-helper/start.log": b"helper output owner=HELPER ready\n",
        "adb-helper/stop.log": b"Helper stopped; wake listener closed\n",
        "adb-helper/helper-logcat.log": b"logcat line\n",
        "adb-helper/helper-stdout.log": b"stdout line\n",
        "adb-helper/helper-stderr.log": b"",
        "advertise-start.log": b'{"utc":"2026-12-19T00:00:00Z","verified": "start"}\n',
        "advertise-stop.log": b'{"utc":"2026-12-19T00:01:00Z","verified":"stop"}\n',
    }


def build_run(
    base: Path,
    *,
    kind: str = "windows-host-retained",
    options: dict[str, bool] | None = None,
    profile: str = "standard",
    legs: tuple[str, ...] = LEGS,
    discovery_legs: tuple[str, ...] = (),
    discovery_outcomes: dict[str, str] | None = None,
    binding_overrides: dict[str, object] | None = None,
    candidate_overrides: dict[str, object] | None = None,
    leg_run_overrides: dict[str, dict] | None = None,
    leg_binding_extra: dict[str, dict] | None = None,
    sealed_result_overrides: dict[str, dict] | None = None,
    extra_evidence: dict[str, bytes] | None = None,
    omit_files: set[str] | None = None,
) -> Path:
    run_dir = base / "run"
    run_dir.mkdir(parents=True)
    options = dict(options or {
        "customMode": False,
        "audioProbe": False,
        "inspectInput": False,
        "observeGroup": False,
        "observeOverlay": False,
    })
    omit = set(omit_files or ())
    discovery_legs = tuple(discovery_legs)
    discovery_outcomes = dict(discovery_outcomes or {})
    app_pid = 4242
    serial = "ABC123"
    observer: dict[str, str] = {
        "tools/windows-e2e/WindowsCast.ps1": "1" * 64,
        "tools/windows-e2e/Invoke-Retained.ps1": "2" * 64,
        "tools/windows-e2e/Invoke-Leg.ps1": "3" * 64,
        "tools/windows-e2e/sink_ui.py": "4" * 64,
        "tools/windows-e2e/standard.xml": "5" * 64,
        "tools/windows-e2e/custom.xml": "6" * 64,
    }
    if binding_overrides and "observerSha256" in binding_overrides:
        observer = dict(binding_overrides["observerSha256"])  # type: ignore[arg-type]
    binding: dict[str, object] = {
        "commit": "a" * 40,
        "tree": "b" * 40,
        "host": "TEST-HOST",
        "serial": serial,
        "sinkName": "Mirax Test Sink",
        "profile": profile,
        "appPid": app_pid,
        "appSha256": sha(b"app-apk"),
        "testSha256": sha(b"test-apk"),
        "helperJarSha256": sha(b"helper-jar"),
        "artifactManifestSha256": "",
        "observerSha256": observer,
    }
    if binding_overrides:
        for key, value in binding_overrides.items():
            if key != "artifactManifestSha256":
                binding[key] = value
    artifacts_text = "".join(
        f"{binding[key]} *{path}\n" for path, key in ARTIFACT_PATHS
    ).encode("utf-8")
    binding["artifactManifestSha256"] = sha(artifacts_text)
    evidence_bytes: dict[str, bytes] = {"artifacts.sha256": artifacts_text}
    candidate = {
        "serial": binding["serial"],
        "appPid": binding["appPid"],
        "tree": binding["tree"],
        "host": binding["host"],
        "sinkName": binding["sinkName"],
        "profile": binding["profile"],
        "appSha256": binding["appSha256"],
        "testSha256": binding["testSha256"],
        "helperJarSha256": binding["helperJarSha256"],
        "observerSha256": binding["observerSha256"],
    }
    if candidate_overrides:
        candidate.update(candidate_overrides)
    evidence_bytes["candidate.json"] = jbytes(candidate)
    if kind == "windows-host-retained":
        host_files = host_artifacts(
            str(binding["serial"]),
            int(binding["appPid"]),
            binding["observerSha256"],  # type: ignore[arg-type]
            profile,
        )
        for rel, data in host_files.items():
            if rel not in omit:
                evidence_bytes[rel] = data
    if extra_evidence:
        for rel, data in extra_evidence.items():
            if rel not in omit:
                evidence_bytes[rel] = data
    for rel, data in evidence_bytes.items():
        write_file(run_dir, rel, data)
    evidence = {rel: sha(data) for rel, data in evidence_bytes.items()}

    records: dict[str, str] = {}
    verdicts: dict[str, str] = {}
    verdict_errors: dict[str, str] = {}
    for index, leg in enumerate(legs, 1):
        nonce = f"{index:032x}"
        session = f"01234567-89ab-4cde-8f01-23456789abc{index:x}"
        record_binding = {
            "serial": binding["serial"],
            "appPid": binding["appPid"],
            "tree": binding["tree"],
            "host": binding["host"],
            "sinkName": binding["sinkName"],
            "profile": binding["profile"],
            "appSha256": binding["appSha256"],
            "testSha256": binding["testSha256"],
            "helperJarSha256": binding["helperJarSha256"],
            "observerSha256": binding["observerSha256"],
            "nonce": nonce,
        }
        if leg in discovery_legs:
            record_binding["scenario"] = f"discovery-{leg}"
            record_binding["driverExit"] = 1
            if leg_binding_extra and leg in leg_binding_extra:
                record_binding.update(leg_binding_extra[leg])
            record = {"ruleVersion": 1, "binding": record_binding, "evidence": evidence}
            outcome = discovery_outcomes.get(leg, "FAIL")
            results = {"discovery": outcome, "negotiation": "NOT_RUN"}
            if sealed_result_overrides and leg in sealed_result_overrides:
                results.update(sealed_result_overrides[leg])
        else:
            record_binding["scenario"] = f"retained-{leg}"
            record_binding["sessionId"] = session
            record_binding["driverExit"] = 0
            if options["observeGroup"] and leg == "panel":
                record_binding["observeGroup"] = True
            if options["observeOverlay"] and leg == "readiness":
                record_binding["observeOverlay"] = True
            if leg_binding_extra and leg in leg_binding_extra:
                record_binding.update(leg_binding_extra[leg])
            run = base_run(profile, options)
            if leg_run_overrides and leg in leg_run_overrides:
                for key, value in leg_run_overrides[leg].items():
                    if value is _DELETE:
                        run.pop(key, None)
                    else:
                        run[key] = value
            results = fixture_results(run)
            if options["observeGroup"] and leg == "panel":
                results["savedGroupWithEmptyHistory"] = "PASS"
            if options["observeOverlay"] and leg == "readiness":
                results["overlayPixels"] = "PASS"
            if sealed_result_overrides and leg in sealed_result_overrides:
                results.update(sealed_result_overrides[leg])
            record = {
                "ruleVersion": 1,
                "binding": record_binding,
                "evidence": evidence,
                "run": run,
            }
        record_rel = f"{leg}.v1.json"
        verdict_rel = f"{leg}.verdict.json"
        err_rel = f"{leg}.verdict.err"
        record_bytes = jbytes(record)
        verdict_bytes = jbytes({
            "binding": record_binding,
            "ruleVersion": 1,
            "evidence": evidence,
            "results": results,
        })
        write_file(run_dir, record_rel, record_bytes)
        write_file(run_dir, verdict_rel, verdict_bytes)
        write_file(run_dir, err_rel, b"")
        records[record_rel] = sha(record_bytes)
        verdicts[verdict_rel] = sha(verdict_bytes)
        verdict_errors[err_rel] = sha(b"")

    manifest = {
        "ruleVersion": 1,
        "kind": kind,
        "binding": binding,
        "options": options,
        "evidence": evidence,
        "records": records,
        "verdicts": verdicts,
        "verdictErrors": verdict_errors,
    }
    write_file(run_dir, "manifest.json", jbytes(manifest))
    return run_dir


class _Delete:
    pass


_DELETE = _Delete()


def load_manifest(run_dir: Path) -> dict:
    return json.loads((run_dir / "manifest.json").read_text(encoding="utf-8"))


def save_manifest(run_dir: Path, manifest: dict) -> None:
    write_file(run_dir, "manifest.json", jbytes(manifest))


def rewrite_evidence_file(run_dir: Path, rel: str, data: bytes, update_binding_artifact: bool = False) -> None:
    manifest = load_manifest(run_dir)
    write_file(run_dir, rel, data)
    manifest["evidence"][rel] = sha(data)
    for key in list(manifest["records"]):
        record = json.loads((run_dir / key).read_text(encoding="utf-8"))
        record["evidence"] = dict(manifest["evidence"])
        new = jbytes(record)
        write_file(run_dir, key, new)
        manifest["records"][key] = sha(new)
    for key in list(manifest["verdicts"]):
        verdict = json.loads((run_dir / key).read_text(encoding="utf-8"))
        verdict["evidence"] = dict(manifest["evidence"])
        new = jbytes(verdict)
        write_file(run_dir, key, new)
        manifest["verdicts"][key] = sha(new)
    if update_binding_artifact:
        manifest["binding"]["artifactManifestSha256"] = sha(data)
    save_manifest(run_dir, manifest)


def remove_evidence_file(run_dir: Path, rel: str) -> None:
    manifest = load_manifest(run_dir)
    (run_dir / rel).unlink()
    del manifest["evidence"][rel]
    for key in list(manifest["records"]):
        record = json.loads((run_dir / key).read_text(encoding="utf-8"))
        record["evidence"] = dict(manifest["evidence"])
        new = jbytes(record)
        write_file(run_dir, key, new)
        manifest["records"][key] = sha(new)
    for key in list(manifest["verdicts"]):
        verdict = json.loads((run_dir / key).read_text(encoding="utf-8"))
        verdict["evidence"] = dict(manifest["evidence"])
        new = jbytes(verdict)
        write_file(run_dir, key, new)
        manifest["verdicts"][key] = sha(new)
    save_manifest(run_dir, manifest)


def patch_listed_file(run_dir: Path, rel: str, group: str, transform) -> None:
    manifest = load_manifest(run_dir)
    old = (run_dir / rel).read_bytes()
    new = transform(old)
    write_file(run_dir, rel, new)
    manifest[group][rel] = sha(new)
    save_manifest(run_dir, manifest)


def git(repo: Path, *args: str) -> str:
    env = os.environ.copy()
    env["GIT_CONFIG_NOSYSTEM"] = "1"
    completed = subprocess.run(
        ["git", "-C", str(repo), *args],
        capture_output=True,
        text=True,
        env=env,
        timeout=60,
    )
    if completed.returncode != 0:
        raise AssertionError(f"git {args} failed: {completed.stderr}")
    return completed.stdout.strip()


def make_candidate_repo(repo: Path) -> dict[str, str]:
    files = {
        "tools/windows-e2e/WindowsCast.ps1": b"windows cast\n",
        "tools/windows-e2e/Invoke-Retained.ps1": b"invoke retained\n",
        "tools/windows-e2e/Invoke-Leg.ps1": b"invoke leg\n",
        "tools/windows-e2e/sink_ui.py": b"print('sink')\n",
        "tools/windows-e2e/standard.xml": b"<map><string name='mode'>1280x720@30</string></map>\n",
        "tools/windows-e2e/custom.xml": b"<map><string name='mode'>1536x960@30</string></map>\n",
        "tools/windows-e2e/WindowsCast.Tests.ps1": b"test helper excluded\n",
        "tools/windows-e2e/notes.txt": b"not an observer extension\n",
        "tools/windows-e2e/nested/extra.py": b"nested = True\n",
        "app/build/outputs/apk/debug/app-debug.apk": b"candidate-app-apk",
        "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk": b"candidate-test-apk",
        "wfd-helper/build/outputs/helper/mirax-helper.jar": b"candidate-helper-jar",
    }
    for rel, data in files.items():
        target = repo.joinpath(*rel.split("/"))
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    git(repo, "init", "-q")
    git(repo, "config", "user.name", "Mirax Test")
    git(repo, "config", "user.email", "mirax@example.invalid")
    git(repo, "add", ".")
    git(repo, "commit", "-q", "-m", "fixture candidate")
    commit = git(repo, "rev-parse", "HEAD")
    tree = git(repo, "rev-parse", "HEAD^{tree}")
    observer: dict[str, str] = {}
    for directory, _, filenames in os.walk(repo / "tools" / "windows-e2e"):
        for filename in filenames:
            path = Path(directory) / filename
            if path.suffix.lower() not in (".ps1", ".py", ".xml"):
                continue
            if path.name.lower().endswith(".tests.ps1"):
                continue
            rel = path.relative_to(repo).as_posix()
            observer[rel] = sha(path.read_bytes())
    return {
        "commit": commit,
        "tree": tree,
        "observerSha256": observer,
        "appSha256": sha(files["app/build/outputs/apk/debug/app-debug.apk"]),
        "testSha256": sha(files["app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"]),
        "helperJarSha256": sha(files["wfd-helper/build/outputs/helper/mirax-helper.jar"]),
    }


class VerifierTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self._temp = tempfile.TemporaryDirectory()
        self.base = Path(self._temp.name)

    def tearDown(self) -> None:
        self._temp.cleanup()

    def assertIntegrityError(self, run_dir: Path, *args: str) -> None:
        code, stdout, stderr = run_verify(run_dir, *args)
        self.assertEqual(code, 2, f"expected exit 2, got {code}; stderr={stderr}")
        self.assertEqual(stdout, b"", "integrity failure must not print JSON to stdout")
        self.assertTrue(stderr.strip(), "integrity failure must explain itself on stderr")

    def verify_ok(self, run_dir: Path, *args: str) -> dict:
        code, stdout, stderr = run_verify(run_dir, *args)
        self.assertEqual(code, 0, f"expected exit 0, got {code}; stderr={stderr}")
        self.assertTrue(stdout.endswith(b"\n"))
        parsed = json.loads(stdout.decode("utf-8"))
        self.assertEqual(parsed["schema"], "mirax-windows-evidence-verdict-v1")
        return parsed


class PositiveTests(VerifierTestCase):
    def test_host_positive_aggregate_pass_and_deterministic_output(self) -> None:
        run_dir = build_run(self.base)
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "PASS")
        self.assertEqual(list(parsed["caseResults"]), ["panel", "readiness", "windows"])
        for leg in LEGS:
            self.assertEqual(parsed["caseResults"][leg]["kind"], "retained")
            self.assertEqual(parsed["caseResults"][leg]["scenario"], f"retained-{leg}")
            self.assertEqual(parsed["caseResults"][leg]["outcome"], "PASS")
            self.assertIsNone(parsed["caseResults"][leg]["optional"])
        self.assertEqual(parsed["matrix"]["controlFailures"], [])
        self.assertEqual(len(parsed["matrix"]["notRun"]), 5)
        for item in parsed["matrix"]["notRun"]:
            self.assertEqual(item["state"], "NOT_RUN")
            self.assertEqual(item["reason"], "#138/#189 follow-up: descoped, never claimed complete")
        self.assertEqual([i["case"] for i in parsed["matrix"]["notRun"]], [
            "nativeContactAndEcho",
            "oneSidedInputNegatives",
            "sameSessionTouchToggle",
            "peerScopedFreshPairing",
            "overlayPixelsFollowUp",
        ])
        first = run_verify(run_dir)
        second = run_verify(run_dir)
        self.assertEqual(first[0], 0)
        self.assertEqual(first[1], second[1])
        manifest = load_manifest(run_dir)
        expected = ("--expected-tree", str(manifest["binding"]["tree"]))
        with_tree = run_verify(run_dir, *expected)
        self.assertEqual(with_tree[0], 0)
        self.assertEqual(with_tree[1], first[1])
        self.assertEqual(sha(with_tree[1]), sha(first[1]))

    def test_existing_verdict_must_match_recomputed_bytes(self) -> None:
        run_dir = build_run(self.base)
        code, stdout, _ = run_verify(run_dir)
        self.assertEqual(code, 0)
        write_file(run_dir, "verdict.json", stdout)
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "PASS")
        write_file(run_dir, "verdict.json", stdout.replace(b'"aggregate":"PASS"', b'"aggregate":"FAIL"'))
        self.assertIntegrityError(run_dir)
        write_file(run_dir, "verdict.json", json.dumps(json.loads(stdout), indent=2).encode("utf-8"))
        self.assertIntegrityError(run_dir)
        write_file(run_dir, "verdict.json", stdout)
        again = run_verify(run_dir)
        self.assertEqual(again[0], 0)
        self.assertEqual(again[1], stdout)

    def test_expected_tree_mismatch_rejected(self) -> None:
        run_dir = build_run(self.base)
        self.assertIntegrityError(run_dir, "--expected-tree", "c" * 40)
        self.assertIntegrityError(run_dir, "--expected-tree", "not-hex")


class CheckoutTests(VerifierTestCase):
    def make_checkout_run(self, repo: Path) -> tuple[Path, dict[str, str]]:
        info = make_candidate_repo(repo)
        run_dir = build_run(self.base / "fixture", binding_overrides=dict(info))
        return run_dir, info

    def test_checkout_matching_candidate_passes(self) -> None:
        repo = self.base / "repo"
        repo.mkdir()
        run_dir, info = self.make_checkout_run(repo)
        parsed = self.verify_ok(run_dir, "--checkout", str(repo))
        self.assertEqual(parsed["aggregate"], "PASS")
        manifest = load_manifest(run_dir)
        self.assertEqual(manifest["binding"]["commit"], info["commit"])
        self.assertEqual(manifest["binding"]["tree"], info["tree"])
        self.assertNotIn("tools/windows-e2e/WindowsCast.Tests.ps1", info["observerSha256"])
        self.assertNotIn("tools/windows-e2e/notes.txt", info["observerSha256"])
        self.assertIn("tools/windows-e2e/nested/extra.py", info["observerSha256"])

    def test_checkout_wrong_commit_tree_and_observed_files_fail(self) -> None:
        repo = self.base / "repo"
        repo.mkdir()
        run_dir, info = self.make_checkout_run(repo)
        wrong_commit = build_run(
            self.base / "wrong-commit",
            binding_overrides={**info, "commit": "d" * 40},
        )
        self.assertIntegrityError(wrong_commit, "--checkout", str(repo))
        wrong_tree = build_run(
            self.base / "wrong-tree",
            binding_overrides={**info, "tree": "e" * 40},
        )
        self.assertIntegrityError(wrong_tree, "--checkout", str(repo))
        observer_file = repo / "tools" / "windows-e2e" / "Invoke-Leg.ps1"
        original = observer_file.read_bytes()
        observer_file.write_bytes(original + b"# changed\n")
        self.assertIntegrityError(run_dir, "--checkout", str(repo))
        observer_file.write_bytes(original)
        extra = repo / "tools" / "windows-e2e" / "extra_observer.ps1"
        extra.write_bytes(b"extra\n")
        self.assertIntegrityError(run_dir, "--checkout", str(repo))
        extra.unlink()
        app_apk = repo / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
        original_apk = app_apk.read_bytes()
        app_apk.write_bytes(b"different")
        self.assertIntegrityError(run_dir, "--checkout", str(repo))
        app_apk.unlink()
        self.assertIntegrityError(run_dir, "--checkout", str(repo))
        app_apk.write_bytes(original_apk)
        self.verify_ok(run_dir, "--checkout", str(repo))


class IntegrityTests(VerifierTestCase):
    def test_tampered_bytes_and_missing_or_extra_files_fail(self) -> None:
        run_dir = build_run(self.base / "tamper")
        write_file(run_dir, "candidate.json", (run_dir / "candidate.json").read_bytes() + b" ")
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "record")
        record_path = run_dir / "panel.v1.json"
        record_path.write_bytes(record_path.read_bytes() + b"\n")
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "verdict")
        verdict_path = run_dir / "panel.verdict.json"
        verdict_path.write_bytes(verdict_path.read_bytes() + b"\n")
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "missing")
        (run_dir / "cleanup.json").unlink()
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "extra")
        write_file(run_dir, "unlisted.txt", b"extra")
        self.assertIntegrityError(run_dir)

    def test_invalid_hash_format_and_rule_version_fail(self) -> None:
        run_dir = build_run(self.base / "hash")
        manifest = load_manifest(run_dir)
        manifest["evidence"]["candidate.json"] = "g" * 64
        save_manifest(run_dir, manifest)
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "version")
        manifest = load_manifest(run_dir)
        manifest["ruleVersion"] = 2
        save_manifest(run_dir, manifest)
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "record-version")
        def bump(raw: bytes) -> bytes:
            obj = json.loads(raw.decode("utf-8"))
            obj["ruleVersion"] = 2
            return jbytes(obj)
        patch_listed_file(run_dir, "panel.v1.json", "records", bump)
        self.assertIntegrityError(run_dir)

    def test_duplicate_json_keys_fail_everywhere(self) -> None:
        run_dir = build_run(self.base / "dup-manifest")
        raw = (run_dir / "manifest.json").read_bytes()
        text = raw.decode("utf-8")
        self.assertIn('"ruleVersion": 1', text)
        text = text.replace('"ruleVersion": 1', '"ruleVersion": 1,"ruleVersion": 1', 1)
        write_file(run_dir, "manifest.json", text.encode("utf-8"))
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "dup-host")
        rewrite_evidence_file(
            run_dir,
            "preflight.json",
            b'{"result":{"Ok":true,"Ok":true}}',
        )
        self.assertIntegrityError(run_dir)

    def test_path_traversal_backslash_absolute_and_symlink_escape_fail(self) -> None:
        outside = self.base / "outside.log"
        outside.write_bytes(b"outside")
        for index, bad in enumerate(("../escape.log", "C:/escape.log", "/escape.log", "panel\\raw.log")):
            run_dir = build_run(self.base / f"path-{index}")
            manifest = load_manifest(run_dir)
            manifest["evidence"][bad] = sha(b"outside")
            save_manifest(run_dir, manifest)
            self.assertIntegrityError(run_dir)
        run_dir = build_run(self.base / "symlink")
        link = run_dir / "escape.log"
        try:
            os.symlink(outside, link)
        except (OSError, NotImplementedError) as error:
            self.skipTest(f"symlink unavailable: {error}")
        manifest = load_manifest(run_dir)
        manifest["evidence"]["escape.log"] = sha(b"outside")
        save_manifest(run_dir, manifest)
        self.assertIntegrityError(run_dir)

    def test_candidate_and_artifact_manifest_mismatch_fail(self) -> None:
        run_dir = build_run(self.base / "candidate")
        candidate = json.loads((run_dir / "candidate.json").read_text(encoding="utf-8"))
        candidate["serial"] = "OTHER123"
        rewrite_evidence_file(run_dir, "candidate.json", jbytes(candidate))
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "artifacts")
        lines = (run_dir / "artifacts.sha256").read_text(encoding="utf-8").splitlines()
        first_hash, first_path = lines[0].split(" *", 1)
        lines[0] = f"{'f' * 64} *{first_path}"
        rewrite_evidence_file(
            run_dir,
            "artifacts.sha256",
            ("\n".join(lines) + "\n").encode("utf-8"),
            update_binding_artifact=True,
        )
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "missing-host")
        manifest = load_manifest(run_dir)
        # Keep file on disk but drop it from evidence and seal maps so it is an extra file.
        write_file(run_dir, "artifacts.sha256", (run_dir / "artifacts.sha256").read_bytes())
        (run_dir / "receiver.json").unlink()
        del manifest["evidence"]["receiver.json"]
        for key in manifest["records"]:
            record = json.loads((run_dir / key).read_text(encoding="utf-8"))
            record["evidence"] = dict(manifest["evidence"])
            write_file(run_dir, key, jbytes(record))
            manifest["records"][key] = sha(jbytes(record))
        for key in manifest["verdicts"]:
            verdict = json.loads((run_dir / key).read_text(encoding="utf-8"))
            verdict["evidence"] = dict(manifest["evidence"])
            write_file(run_dir, key, jbytes(verdict))
            manifest["verdicts"][key] = sha(jbytes(verdict))
        save_manifest(run_dir, manifest)
        self.assertIntegrityError(run_dir)

        build_run(self.base / "mandatory", omit_files={"receiver.json"})
        self.assertIntegrityError(self.base / "mandatory" / "run")

    def test_malformed_host_json_and_duplicate_host_json_fail(self) -> None:
        run_dir = build_run(self.base / "malformed")
        rewrite_evidence_file(run_dir, "preflight.json", b"{")
        self.assertIntegrityError(run_dir)
        run_dir = build_run(self.base / "malformed-reset")
        rewrite_evidence_file(run_dir, "host-reset.jsonl", b'{"action":\n')
        self.assertIntegrityError(run_dir)


class OutcomeTests(VerifierTestCase):
    def test_discovery_failed_and_unknown_never_pass(self) -> None:
        run_dir = build_run(
            self.base / "discovery-fail",
            legs=("panel",),
            discovery_legs=("panel",),
            discovery_outcomes={"panel": "FAIL"},
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "FAIL")
        self.assertEqual(parsed["caseResults"]["panel"]["kind"], "discovery")
        self.assertEqual(parsed["caseResults"]["panel"]["scenario"], "discovery-panel")
        self.assertEqual(parsed["caseResults"]["panel"]["results"],
                         {"discovery": "FAIL", "negotiation": "NOT_RUN"})
        self.assertEqual(parsed["caseResults"]["panel"]["outcome"], "FAIL")
        required = {entry["case"]: entry for entry in parsed["matrix"]["required"]}
        self.assertEqual(required["panel.discovery"]["outcome"], "FAIL")
        self.assertEqual(required["panel.negotiation"]["outcome"], "NOT_RUN")
        self.assertEqual(required["panel.negotiation"]["reason"], "pre-dispatch discovery stop")
        self.assertEqual(required["windows.negotiation"]["reason"], "missing sealed leg record")

        run_dir = build_run(
            self.base / "discovery-unknown",
            legs=("panel",),
            discovery_legs=("panel",),
            discovery_outcomes={"panel": "UNKNOWN"},
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "UNKNOWN")
        self.assertEqual(parsed["caseResults"]["panel"]["outcome"], "UNKNOWN")

        run_dir = build_run(
            self.base / "discovery-pass-forged",
            legs=("panel",),
            discovery_legs=("panel",),
            discovery_outcomes={"panel": "PASS"},
        )
        self.assertIntegrityError(run_dir)

    def test_missing_legs_and_all_missing_are_unknown(self) -> None:
        run_dir = build_run(self.base / "missing-readiness", legs=("panel", "windows"))
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "UNKNOWN")
        self.assertNotIn("readiness", parsed["caseResults"])
        required = {entry["case"]: entry for entry in parsed["matrix"]["required"]}
        self.assertEqual(required["readiness.negotiation"]["outcome"], "NOT_RUN")
        self.assertEqual(required["readiness.negotiation"]["reason"], "missing sealed leg record")

        run_dir = build_run(self.base / "no-legs", legs=())
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "UNKNOWN")
        self.assertEqual(parsed["caseResults"], {})
        self.assertTrue(all(entry["outcome"] == "NOT_RUN"
                            for entry in parsed["matrix"]["required"]))

    def test_failing_cases_aggregate_fail(self) -> None:
        run_dir = build_run(
            self.base / "negotiation-fail",
            leg_run_overrides={"panel": {"streamMode": {"width": 640, "height": 480, "refreshHz": 30}}},
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "FAIL")
        self.assertEqual(parsed["caseResults"]["panel"]["results"]["negotiation"], "FAIL")

        run_dir = build_run(
            self.base / "drop-fail",
            leg_run_overrides={"readiness": {"dropObserved": True, "unexpectedDrop": True}},
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "FAIL")
        self.assertEqual(parsed["caseResults"]["readiness"]["results"]["dropWatch"], "FAIL")

        run_dir = build_run(
            self.base / "custom-fail",
            profile="custom",
            options={"customMode": True, "audioProbe": False, "inspectInput": False,
                     "observeGroup": False, "observeOverlay": False},
            leg_run_overrides={"panel": {
                "m4Selection": dict(MODES["standard"]),
                "streamMode": dict(MODES["standard"]),
            }},
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "FAIL")
        required = {entry["case"]: entry for entry in parsed["matrix"]["required"]}
        self.assertEqual(required["panel.customMode"]["outcome"], "FAIL")

    def test_custom_mode_waiver_is_explicit_and_pass_rest(self) -> None:
        waived_runs = {
            leg: {"m3Query": ["wfd2_video_formats"]} for leg in LEGS
        }
        run_dir = build_run(
            self.base / "custom-waived",
            profile="custom",
            options={"customMode": True, "audioProbe": False, "inspectInput": False,
                     "observeGroup": False, "observeOverlay": False},
            leg_run_overrides=waived_runs,
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "PASS")
        waived = parsed["matrix"]["waived"]
        self.assertEqual(
            waived,
            [{"case": f"{leg}.customMode", "outcome": "WAIVED"} for leg in LEGS],
        )
        required = {entry["case"]: entry for entry in parsed["matrix"]["required"]}
        for leg in LEGS:
            self.assertEqual(required[f"{leg}.customMode"]["outcome"], "WAIVED")

    def test_host_control_failures_aggregate_fail_without_exit_2(self) -> None:
        run_dir = build_run(self.base / "cleanup-fail")
        cleanup = json.loads((run_dir / "cleanup.json").read_text(encoding="utf-8"))
        cleanup["helperStopped"] = False
        rewrite_evidence_file(run_dir, "cleanup.json", jbytes(cleanup))
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "FAIL")
        self.assertTrue(any("helperStopped" in item for item in parsed["matrix"]["controlFailures"]))

        run_dir = build_run(self.base / "preflight-fail")
        rewrite_evidence_file(
            run_dir, "preflight.json",
            jbytes({"utc": "2026-12-19T00:00:00Z", "state": {}, "result": {"Ok": False}}),
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "FAIL")
        self.assertTrue(any("result.Ok" in item for item in parsed["matrix"]["controlFailures"]))

        run_dir = build_run(self.base / "retained-exit")
        actions = json.loads((run_dir / "run-actions.json").read_text(encoding="utf-8"))
        actions["retained"]["exit"] = 1
        rewrite_evidence_file(run_dir, "run-actions.json", jbytes(actions))
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "FAIL")
        self.assertIn("retained exit 1", parsed["matrix"]["controlFailures"])

        run_dir = build_run(self.base / "reset-residual")
        reset = (run_dir / "host-reset.jsonl").read_text(encoding="utf-8")
        rows = [json.loads(line) for line in reset.splitlines() if line.strip()]
        rows[1]["outcome"] = "Residual"
        rewrite_evidence_file(
            run_dir, "host-reset.jsonl",
            ("\n".join(json.dumps(row) for row in rows) + "\n").encode("utf-8"),
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "FAIL")
        self.assertTrue(any("Residual" in item for item in parsed["matrix"]["controlFailures"]))

    def test_standalone_windows_retained_kind_skips_host_artifacts(self) -> None:
        run_dir = build_run(self.base / "standalone", kind="windows-retained")
        manifest = load_manifest(run_dir)
        self.assertNotIn("cleanup.json", manifest["evidence"])
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "PASS")
        self.assertEqual(parsed["matrix"]["controlFailures"], [])
        # Host-only artifact added to evidence is not mandatory; missing host files are fine.
        self.assertNotIn("preflight.json", (run_dir / "manifest.json").read_text(encoding="utf-8"))


class VerdictAndOptionalTests(VerifierTestCase):
    def test_sealed_verdict_must_match_recomputed_results(self) -> None:
        run_dir = build_run(self.base / "contradict")
        def tamper(raw: bytes) -> bytes:
            obj = json.loads(raw.decode("utf-8"))
            obj["results"]["negotiation"] = "FAIL"
            return jbytes(obj)
        patch_listed_file(run_dir, "panel.verdict.json", "verdicts", tamper)
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "missing-key")
        def drop(raw: bytes) -> bytes:
            obj = json.loads(raw.decode("utf-8"))
            del obj["results"]["dropWatch"]
            return jbytes(obj)
        patch_listed_file(run_dir, "windows.verdict.json", "verdicts", drop)
        self.assertIntegrityError(run_dir)

        run_dir = build_run(self.base / "binding-mismatch")
        def rebind(raw: bytes) -> bytes:
            obj = json.loads(raw.decode("utf-8"))
            obj["binding"]["appPid"] = 999
            return jbytes(obj)
        patch_listed_file(run_dir, "readiness.verdict.json", "verdicts", rebind)
        self.assertIntegrityError(run_dir)

    def test_optional_keys_rejected_when_not_requested(self) -> None:
        run_dir = build_run(
            self.base / "unexpected-optional",
            sealed_result_overrides={"readiness": {"overlayPixels": "PASS"}},
        )
        self.assertIntegrityError(run_dir)

    def test_requested_overlay_states(self) -> None:
        options = {"customMode": False, "audioProbe": False, "inspectInput": False,
                   "observeGroup": False, "observeOverlay": True}
        run_dir = build_run(
            self.base / "overlay-pass",
            options=options,
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "PASS")
        self.assertEqual(parsed["caseResults"]["readiness"]["optional"],
                         {"overlayPixels": "PASS"})
        self.assertIsNone(parsed["caseResults"]["panel"]["optional"])
        self.assertIsNone(parsed["caseResults"]["windows"]["optional"])
        change = {entry["case"]: entry for entry in parsed["matrix"]["changeTriggered"]}
        self.assertEqual(change["observeOverlay"]["state"], "PASS")
        self.assertEqual(change["observeOverlay"]["reason"], "ObserveOverlay requested")
        self.assertEqual(change["observeGroup"]["state"], "NOT_RUN")
        self.assertEqual(change["observeGroup"]["reason"], "ObserveGroup not requested")

        run_dir = build_run(
            self.base / "overlay-unknown",
            options=options,
            sealed_result_overrides={"readiness": {"overlayPixels": "UNKNOWN"}},
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "UNKNOWN")
        self.assertEqual(parsed["caseResults"]["readiness"]["optional"],
                         {"overlayPixels": "UNKNOWN"})
        change = {entry["case"]: entry for entry in parsed["matrix"]["changeTriggered"]}
        self.assertEqual(change["observeOverlay"]["state"], "UNKNOWN")

        run_dir = build_run(
            self.base / "overlay-forged-error-log",
            options=options,
            extra_evidence={"readiness/overlay-error.log": b"incomplete"},
        )
        self.assertIntegrityError(run_dir)

        run_dir = build_run(
            self.base / "overlay-forged-failing",
            options=options,
            leg_run_overrides={"readiness": {
                "windowsEnd": {"projectionStopped": False, "inputStopped": True, "sinkReady": True},
            }},
        )
        self.assertIntegrityError(run_dir)

    def test_requested_group_states(self) -> None:
        options = {"customMode": False, "audioProbe": False, "inspectInput": False,
                   "observeGroup": True, "observeOverlay": False}
        run_dir = build_run(self.base / "group-pass", options=options)
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "PASS")
        self.assertEqual(parsed["caseResults"]["panel"]["optional"],
                         {"savedGroupWithEmptyHistory": "PASS"})
        self.assertIsNone(parsed["caseResults"]["windows"]["optional"])
        self.assertIsNone(parsed["caseResults"]["readiness"]["optional"])
        change = {entry["case"]: entry for entry in parsed["matrix"]["changeTriggered"]}
        self.assertEqual(change["observeGroup"]["state"], "PASS")
        self.assertEqual(change["observeGroup"]["reason"], "ObserveGroup requested")

        run_dir = build_run(
            self.base / "group-unknown",
            options=options,
            sealed_result_overrides={"panel": {"savedGroupWithEmptyHistory": "UNKNOWN"}},
        )
        parsed = self.verify_ok(run_dir)
        self.assertEqual(parsed["aggregate"], "UNKNOWN")

        run_dir = build_run(
            self.base / "group-forged",
            options=options,
            leg_run_overrides={"panel": {
                "panelEnd": {"projectionStopped": False, "inputStopped": True, "sinkReady": True},
            }},
        )
        self.assertIntegrityError(run_dir)

        run_dir = build_run(
            self.base / "group-wrong-leg",
            options=options,
            leg_binding_extra={"windows": {"observeGroup": True}},
        )
        self.assertIntegrityError(run_dir)

    def test_discovery_leg_cannot_satisfy_requested_optional(self) -> None:
        options = {"customMode": False, "audioProbe": False, "inspectInput": False,
                   "observeGroup": True, "observeOverlay": False}
        run_dir = build_run(
            self.base / "group-discovery",
            options=options,
            legs=("panel",),
            discovery_legs=("panel",),
        )
        self.assertIntegrityError(run_dir)


if __name__ == "__main__":
    unittest.main()
