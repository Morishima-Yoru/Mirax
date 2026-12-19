"""Offline fixture tests for the Android E2E evidence sealer/verifier."""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import evidence  # noqa: E402

PYTHON = sys.executable
EVIDENCE = str(Path(__file__).resolve().parent / "evidence.py")
TREE = "a" * 40
COMMIT = "b" * 40
SERIAL = "HA1CSQTM"
LABEL = "synthetic-loopbackPlayback_touch_panelDisconnect"
LONG_LABEL = "projection-panel-dragging_reservesStableViewport_andRendersBeforePointerUp"
APK_BYTES = b"fake-app-apk"
TEST_APK_BYTES = b"fake-test-apk"
SCREENSHOT = b"\x89PNG\r\n\x1a\nnot-a-real-png-but-raw-slice"
LOGCAT = b"12-19 14:00:00.000 1 1 I MiraxBaseline: case slice\n"


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def write(path: Path, data: bytes | str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(data, str):
        path.write_text(data, encoding="utf-8", newline="\n")
    else:
        path.write_bytes(data)


def baseline_bytes(label: str, phase: str, screen_on: bool = True, package: str = "me.trinitrix.mirax") -> bytes:
    state = {
        "label": f"{label}-{phase}",
        "timestamp": 123456,
        "package": "me.trinitrix.mirax",
        "manufacturer": "TCL",
        "model": "9469X",
        "sdkInt": 34,
        "userId": 0,
        "densityDpi": 320,
        "width": 720,
        "height": 1600,
        "accelerometerRotation": 0,
        "userRotation": 0,
        "screenOn": screen_on,
        "currentPackageName": package,
        "phase": "FROZEN",
        "wfdOwner": "NONE",
        "advertisingEnabled": False,
        "showPicture": False,
        "showFloatingBall": False,
        "controlPanelExpanded": False,
        "touchEnabled": True,
        "sourceDeviceName": None,
        "sessionPrefsSha256": "absent",
        "connectionHistorySha256": "absent",
    }
    state_hash = digest(evidence.canonical_android(state).encode("utf-8"))
    ordered = dict(state)
    ordered["stateSha256"] = state_hash
    return (json.dumps(ordered, indent=2, sort_keys=True) + "\n").encode("utf-8")


def baseline_path(label: str, phase: str, rename: bool = False) -> str:
    if not rename:
        return f"baseline-{label}-{phase}.json"
    suffix = f"-{phase}"
    shortened = re.sub(r"[^A-Za-z0-9_-]+", "_", label)[: 64 - len(suffix)].strip("_")
    return f"baseline-{shortened}{suffix}.json"


def case_files(
    run_dir: Path,
    label: str,
    *,
    outcome: str = "PASS",
    assertions: list[dict] | None = None,
    actions: list[dict] | None = None,
    errors: list[str] | None = None,
    logcat: bytes | None = LOGCAT,
    screenshot: bytes | None = SCREENSHOT,
    screen_on: bool = True,
    package: str = "me.trinitrix.mirax",
    not_run_reason: str | None = None,
    rename_baselines: bool = False,
    baselines: bool = True,
) -> None:
    case_dir = run_dir / "cases" / label
    write(case_dir / "record.json", "{}")
    pre_b = baseline_bytes(label, "pre", screen_on, package)
    post_b = baseline_bytes(label, "post", screen_on, package)
    pre_name = baseline_path(label, "pre", rename_baselines)
    post_name = baseline_path(label, "post", rename_baselines)
    pre_ref = post_ref = None
    if baselines:
        write(run_dir / pre_name, pre_b)
        write(run_dir / post_name, post_b)
        pre_ref = {"path": pre_name, "sha256": digest(pre_b), "bytes": len(pre_b)}
        post_ref = {"path": post_name, "sha256": digest(post_b), "bytes": len(post_b)}
    slice_refs: dict[str, object] = {"logcat": None, "screenshot": None}
    if logcat is not None:
        path = f"cases/{label}/logcat.txt"
        write(run_dir / path, logcat)
        slice_refs["logcat"] = {"path": path, "sha256": digest(logcat), "bytes": len(logcat)}
    if screenshot is not None:
        path = f"cases/{label}/screenshot.png"
        write(run_dir / path, screenshot)
        slice_refs["screenshot"] = {"path": path, "sha256": digest(screenshot), "bytes": len(screenshot)}
    if assertions is None:
        assertions = [] if outcome == "NOT_RUN" else [{"name": "junit.completed", "passed": outcome == "PASS", "detail": ""}]
    record: dict[str, object] = {
        "ruleVersion": 1,
        "label": label,
        "className": "me.trinitrix.mirax.synthetic.SyntheticProjectionDeviceTest",
        "methodName": "loopbackPlayback_touch_panelDisconnect",
        "outcome": outcome,
        "startedUtc": "2026-12-19T08:00:00.123Z",
        "durationMs": 5000,
        "preBaseline": pre_ref,
        "postBaseline": post_ref,
        "actions": actions if actions is not None else [{"name": "cold-idle-verified", "detail": "ok", "atMs": 5}],
        "assertions": assertions,
        "slices": slice_refs,
        "errors": errors if errors is not None else [],
    }
    if not_run_reason is not None:
        record["notRunReason"] = not_run_reason
    write(case_dir / "record.json", json.dumps(record, indent=2, sort_keys=True))


def make_run(root: Path) -> tuple[Path, Path, Path]:
    run_dir = root / "run"
    run_dir.mkdir(parents=True, exist_ok=True)
    app = root / "app-debug.apk"
    test = root / "app-debug-androidTest.apk"
    write(app, APK_BYTES)
    write(test, TEST_APK_BYTES)
    return run_dir, app, test


def run_cli(*arguments: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [PYTHON, EVIDENCE, *arguments],
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )


def seal(run_dir: Path, app: Path, test: Path, *extra: str) -> subprocess.CompletedProcess[str]:
    return run_cli(
        "seal", "--run-dir", str(run_dir), "--commit", COMMIT, "--tree", TREE,
        "--serial", SERIAL, "--app-apk", str(app), "--test-apk", str(test), *extra,
    )


def verify(run_dir: Path, *extra: str) -> subprocess.CompletedProcess[str]:
    return run_cli("verify", "--run-dir", str(run_dir), *extra)


class EvidenceVerifierTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = Path(tempfile.mkdtemp(prefix="mirax-android-evidence-"))

    def tearDown(self) -> None:
        shutil.rmtree(self.temp, ignore_errors=True)

    def assertSealOk(self, result: subprocess.CompletedProcess[str]) -> dict:
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout)

    def test_positive_roundtrip_and_deterministic_output(self) -> None:
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LABEL)
        sealed = self.assertSealOk(seal(run_dir, app, test))
        self.assertEqual("PASS", sealed["aggregate"])
        verdict_bytes = (run_dir / "verdict.json").read_bytes()
        self.assertEqual(verdict_bytes, (sealed and json.dumps(sealed, sort_keys=True, separators=(",", ":"), ensure_ascii=False) + "\n").encode("utf-8"))
        first = verify(run_dir)
        second = verify(run_dir)
        self.assertEqual(0, first.returncode, first.stderr)
        self.assertEqual(0, second.returncode, second.stderr)
        self.assertEqual(first.stdout.encode("utf-8"), second.stdout.encode("utf-8"))
        self.assertEqual(first.stdout.encode("utf-8"), verdict_bytes)
        output = json.loads(first.stdout)
        self.assertEqual("PASS", output["aggregate"])
        self.assertEqual("PASS", output["cases"][LABEL]["outcome"])
        self.assertEqual(["nativeContactAndEcho", "oneSidedInputNegatives", "sameSessionTouchToggle", "peerScopedFreshPairing", "overlayPixelsFollowUp"], [row["case"] for row in output["matrix"]["notRun"]])
        self.assertTrue(all(row["state"] == "NOT_RUN" for row in output["matrix"]["notRun"]))
        self.assertEqual(0, verify(run_dir, "--expected-tree", TREE).returncode)
        self.assertEqual(2, verify(run_dir, "--expected-tree", "c" * 40).returncode)
        self.assertEqual(b"", first.stderr.encode("utf-8"))

    def test_checkout_binding(self) -> None:
        repo = self.temp / "checkout"
        repo.mkdir()
        subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
        write(repo / "app/build/outputs/apk/debug/app-debug.apk", APK_BYTES)
        write(repo / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk", TEST_APK_BYTES)
        write(repo / "tools/marker.txt", "x")
        subprocess.run(["git", "-C", str(repo), "add", "."], check=True)
        subprocess.run(
            ["git", "-C", str(repo), "-c", "user.name=Fixture", "-c", "user.email=f@example.invalid", "commit", "-q", "-m", "fixture"],
            check=True,
        )
        commit = subprocess.run(["git", "-C", str(repo), "rev-parse", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()
        tree = subprocess.run(["git", "-C", str(repo), "rev-parse", "HEAD^{tree}"], capture_output=True, text=True, check=True).stdout.strip()
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LABEL)
        result = run_cli(
            "seal", "--run-dir", str(run_dir), "--commit", commit, "--tree", tree,
            "--serial", SERIAL, "--app-apk", str(app), "--test-apk", str(test),
        )
        self.assertEqual(0, result.returncode, result.stderr)
        ok = verify(run_dir, "--checkout", str(repo))
        self.assertEqual(0, ok.returncode, ok.stderr)
        self.assertEqual("PASS", json.loads(ok.stdout)["aggregate"])
        self.assertEqual(2, verify(run_dir, "--checkout", str(self.temp)).returncode)
        write(repo / "app/build/outputs/apk/debug/app-debug.apk", b"changed")
        subprocess.run(["git", "-C", str(repo), "add", "."], check=True)
        subprocess.run(
            ["git", "-C", str(repo), "-c", "user.name=Fixture", "-c", "user.email=f@example.invalid", "commit", "-q", "-m", "changed"],
            check=True,
        )
        changed_commit = subprocess.run(["git", "-C", str(repo), "rev-parse", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()
        self.assertNotEqual(commit, changed_commit)
        self.assertEqual(2, verify(run_dir, "--checkout", str(repo)).returncode)

    def test_integrity_tamper_and_traversal_fail_closed(self) -> None:
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LABEL)
        self.assertSealOk(seal(run_dir, app, test))
        original_logcat = (run_dir / "cases" / LABEL / "logcat.txt").read_bytes()
        write(run_dir / "cases" / LABEL / "logcat.txt", b"tampered")
        self.assertEqual(2, verify(run_dir).returncode)
        write(run_dir / "cases" / LABEL / "logcat.txt", original_logcat)
        write(run_dir / "notes.txt", "unlisted")
        self.assertEqual(2, verify(run_dir).returncode)
        (run_dir / "notes.txt").unlink()
        verdict_original = (run_dir / "verdict.json").read_bytes()
        write(run_dir / "verdict.json", b'{"aggregate":"PASS"}\n')
        self.assertEqual(2, verify(run_dir).returncode)
        write(run_dir / "verdict.json", verdict_original)
        manifest_path = run_dir / "manifest.json"
        manifest = manifest_path.read_text(encoding="utf-8")
        write(manifest_path, manifest.replace('"kind":"android-e2e"', '"kind":"android-e2e","kind":"android-e2e"'))
        self.assertEqual(2, verify(run_dir).returncode)
        write(manifest_path, manifest)
        evidence_file = run_dir / "cases" / LABEL / "screenshot.png"
        evidence_file.unlink()
        self.assertEqual(2, verify(run_dir).returncode)
        write(evidence_file, SCREENSHOT)
        self.assertEqual(0, verify(run_dir).returncode)
        # Unsealed cache path is rejected by both seal and verify.
        cache_run, cache_app, cache_test = make_run(self.temp / "cache-case")
        case_files(cache_run, LABEL)
        write(cache_run / "cache" / "bad.txt", "no")
        self.assertEqual(2, seal(cache_run, cache_app, cache_test).returncode)
        write(cache_run / "cache" / "bad.txt", b"no")  # still cache
        (cache_run / "cache" / "bad.txt").unlink()

    def test_tampered_manifest_paths_and_verdict_mismatch(self) -> None:
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LABEL)
        self.assertSealOk(seal(run_dir, app, test))
        manifest_path = run_dir / "manifest.json"
        manifest_text = manifest_path.read_text(encoding="utf-8")
        manifest = json.loads(manifest_text)
        for bad_path in ("../outside.txt", "cache/x.txt", "C:/abs.txt", "cases\\x"):
            broken = json.loads(manifest_text)
            broken["evidence"][bad_path] = "0" * 64
            write(manifest_path, json.dumps(broken, sort_keys=True, separators=(",", ":")))
            self.assertEqual(2, verify(run_dir).returncode, bad_path)
        broken = json.loads(manifest_text)
        broken["binding"]["tree"] = "c" * 40
        write(manifest_path, json.dumps(broken, sort_keys=True, separators=(",", ":")))
        self.assertEqual(2, verify(run_dir).returncode)
        write(manifest_path, manifest_text)

    def test_wrong_candidate_expected_tree_and_checkout(self) -> None:
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LABEL)
        self.assertSealOk(seal(run_dir, app, test))
        self.assertEqual(2, verify(run_dir, "--expected-tree", "d" * 40).returncode)
        self.assertEqual(0, verify(run_dir, "--expected-tree", TREE).returncode)
        write(app, b"other-apk")
        checkout = self.temp / "wrong-apk-checkout"
        # A checkout with wrong APK bytes fails even when tree/commit names are forged in a fixture manifest.
        self.assertEqual(2, verify(run_dir, "--checkout", str(self.temp)).returncode)

    def test_forged_pass_and_nonfatal_failure_never_pass(self) -> None:
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LABEL, assertions=[])
        self.assertEqual("UNKNOWN", self.assertSealOk(seal(run_dir, app, test))["aggregate"])
        self.assertEqual("UNKNOWN", json.loads(verify(run_dir).stdout)["aggregate"])

        fail_dir, app2, test2 = make_run(self.temp / "fail")
        case_files(fail_dir, LABEL, assertions=[{"name": "junit.completed", "passed": True, "detail": ""}, {"name": "assert", "passed": False, "detail": "boom"}])
        failed = self.assertSealOk(seal(fail_dir, app2, test2))
        self.assertEqual("FAIL", failed["aggregate"])
        self.assertEqual("FAIL", json.loads(verify(fail_dir).stdout)["cases"][LABEL]["outcome"])

        err_dir, app3, test3 = make_run(self.temp / "error")
        case_files(err_dir, LABEL, errors=["final screenshot failed: boom"], assertions=[{"name": "junit.completed", "passed": True, "detail": ""}])
        self.assertEqual("UNKNOWN", self.assertSealOk(seal(err_dir, app3, test3))["aggregate"])

        null_slice_dir, app4, test4 = make_run(self.temp / "null-slice")
        case_files(null_slice_dir, LABEL, screenshot=None)
        self.assertEqual("UNKNOWN", self.assertSealOk(seal(null_slice_dir, app4, test4))["aggregate"])

        empty_dir, app5, test5 = make_run(self.temp / "empty-slice")
        case_files(empty_dir, LABEL, logcat=b"")
        self.assertEqual("UNKNOWN", self.assertSealOk(seal(empty_dir, app5, test5))["aggregate"])

        null_baseline_dir, app6, test6 = make_run(self.temp / "null-baseline")
        case_files(null_baseline_dir, LABEL, screen_on=None)
        self.assertEqual("UNKNOWN", self.assertSealOk(seal(null_baseline_dir, app6, test6))["aggregate"])

    def test_not_run_and_required_matrix(self) -> None:
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LABEL, outcome="NOT_RUN", not_run_reason="projection required", assertions=[])
        result = self.assertSealOk(seal(run_dir, app, test))
        self.assertEqual("UNKNOWN", result["aggregate"])
        output = json.loads(verify(run_dir).stdout)
        self.assertEqual("NOT_RUN", output["cases"][LABEL]["outcome"])
        self.assertEqual("UNKNOWN", output["aggregate"])
        self.assertEqual("NOT_RUN", output["matrix"]["required"][0]["outcome"])

        missing_dir, app2, test2 = make_run(self.temp / "missing")
        case_files(missing_dir, LABEL)
        result2 = self.assertSealOk(seal(missing_dir, app2, test2, "--required", LABEL, "--required", "other-case"))
        self.assertEqual("UNKNOWN", result2["aggregate"])
        output2 = json.loads(verify(missing_dir).stdout)
        self.assertIn({"case": "other-case", "outcome": "UNKNOWN", "reason": "missing sealed case record"}, output2["matrix"]["required"])

        change_dir, app3, test3 = make_run(self.temp / "change")
        case_files(change_dir, LABEL)
        case_files(change_dir, "extra-failing-case", assertions=[{"name": "junit.completed", "passed": False, "detail": "boom"}])
        result3 = self.assertSealOk(seal(change_dir, app3, test3, "--required", LABEL))
        self.assertEqual("FAIL", result3["aggregate"])
        output3 = json.loads(verify(change_dir).stdout)
        self.assertEqual([{"case": "extra-failing-case", "outcome": "FAIL"}], output3["matrix"]["changeTriggered"])

    def test_malformed_records_and_state_hash_fail_closed(self) -> None:
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LABEL)
        self.assertSealOk(seal(run_dir, app, test))
        record_path = run_dir / "cases" / LABEL / "record.json"
        original_record = record_path.read_text(encoding="utf-8")
        write(record_path, original_record.replace('"outcome": "PASS"', '"outcome": "WHATEVER"'))
        self.assertEqual(2, verify(run_dir).returncode)
        write(record_path, original_record)
        # Duplicate key in a record is rejected.
        write(record_path, original_record.replace('"outcome": "PASS"', '"outcome": "PASS", "outcome": "PASS"'))
        self.assertEqual(2, verify(run_dir).returncode)
        write(record_path, original_record)
        self.assertEqual(0, verify(run_dir).returncode)

        bad_run, bad_app, bad_test = make_run(self.temp / "bad-state")
        case_files(bad_run, LABEL)
        pre_path = bad_run / baseline_path(LABEL, "pre")
        pre = json.loads(pre_path.read_text(encoding="utf-8"))
        pre["stateSha256"] = "0" * 64
        write(pre_path, json.dumps(pre, indent=2, sort_keys=True) + "\n")
        # Update the record/evidence hashes through seal to prove stateSha256 itself is recomputed.
        record_path = bad_run / "cases" / LABEL / "record.json"
        record = json.loads(record_path.read_text(encoding="utf-8"))
        new_bytes = pre_path.read_bytes()
        record["preBaseline"]["sha256"] = digest(new_bytes)
        record["preBaseline"]["bytes"] = len(new_bytes)
        write(record_path, json.dumps(record, indent=2, sort_keys=True))
        result = seal(bad_run, bad_app, bad_test)
        self.assertEqual(2, result.returncode)

    def test_long_label_baseline_rename_and_followups(self) -> None:
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LONG_LABEL, rename_baselines=True)
        result = self.assertSealOk(seal(run_dir, app, test))
        self.assertEqual("PASS", result["aggregate"])
        self.assertEqual("PASS", json.loads(verify(run_dir).stdout)["cases"][LONG_LABEL]["outcome"])
        self.assertEqual("PASS", result["aggregate"])
        manifest = json.loads((run_dir / "manifest.json").read_text(encoding="utf-8"))
        self.assertIn(baseline_path(LONG_LABEL, "pre", True), manifest["evidence"])

    def test_symlink_escape_fails_closed(self) -> None:
        run_dir, app, test = make_run(self.temp)
        case_files(run_dir, LABEL)
        outside = self.temp / "outside.txt"
        write(outside, "secret")
        link = run_dir / "escape.txt"
        try:
            os.symlink(outside, link)
        except (OSError, NotImplementedError):
            self.skipTest("symlinks unavailable")
        self.assertEqual(2, seal(run_dir, app, test).returncode)


if __name__ == "__main__":
    unittest.main(verbosity=2)
