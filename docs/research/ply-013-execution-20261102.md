# PLY-013 execution evidence (2026-11-02)

Status: **in-progress**, local only. R1 exception independently approved; code5 APK normally updated and startup smoke verified. The current native run was admitted but blocked before connection by the Windows Cast surface reporting Miracast unsupported. Original preferences have been restored while stopped. No performance acceptance, ticket closure, commit or publication.

## Verified evidence and limits

- Three self-generated AVC Annex B fixtures were independently decoded with the already-present FFmpeg 9.0.2 binary. Their commands, bytes, IDs and hashes are in `app/src/test/resources/avc/README.md`; syntax-only bitwriter cases are not hardware playback evidence.
- Parent reproduced the original split-configuration and codec-reconstruction bugs through the public decoder input path: 3 tests, 2 assertion failures, no errors/skips. The seam-only source and raw XML are preserved in `ply013/parent-red-20261101-r6.tar`.
- Subsequent invalid-input, resource and version counterexamples have separate original-source/XML snapshots. Failed designs, inaccurate reports, compile/test fixture errors and superseded candidates remain historical evidence, not accepted results.
- History: 42 suites, 448 tests, 0 failures, 0 errors, 0 skipped (`:app:testDebugUnitTest :app:assembleDebug` exit 0); final material/R1 review allowances exhausted at that point.
- R1 device candidate before the later PLY-003 seam: 43 suites, 452 tests, 0 failures, 0 errors, 0 skipped; `:app:testDebugUnitTest :app:assembleDebug` exit 0. This is the preserved code5 `71e577...` APK's evidence, not the latest working-tree total.
- User exception: post-42/448 review, R1-only corrupt-PPS isolation fix independently approved; R1 code change plus 4 counterexamples verified RED then GREEN; production R1 product approved, unchanged afterwards.
- Later PLY-003 change only injects the existing candidate query with its unchanged default. Parent independently verified original-platform request-order RED, 44 suites / 455 tests / zero failures, errors or skipped, and unit/build exit 0; the new seam's independent limited review approved. R1 parameter behavior was not reopened or changed. The resulting offline APK is versionCode 4 and remains uninstalled; see [PLY-003 supplemental evidence](ply-002-003-execution-20261101.md).
- Device deployment evidence (parent terminal, install-receipt.json): recovery `backup_stopped.py` exit 0 / PRESERVED (CE 8 valid members, DE 4 valid members, all payload hashes); normal code5 update exit 0 / Success; installed hash `71e577...` equals candidate. Immediately after update, before launch, prefs `0fe3d941...` were byte-identical and the process was stopped. No uninstall/clear/downgrade/restore.
- Parent startup smoke `updated-startup-20261102T031802Z`: exit 0, exact MainActivity focus, 23 Mirax-package UI nodes, installed hash `71e577...`, audited runtime prefs `2c8fe194...` stable, run-owned XML cleanup exit 0. Cold launch materialized only the existing preferred mode into `custom_modes`; at that point the original XML/CE/DE were preserved, not restored. Startup evidence does not establish native codec, quality, audio, touch, S Pen or performance acceptance.
- The resource contract is 2,000,000-byte AU/NAL, 16,000,000 parsed bits per complete parameter NAL, 32 SPS IDs, 256 PPS IDs, 336 retained versions, and 8 MiB owned parameter payload. Metadata is separately bounded by object/ID counts, not claimed as exact cross-VM heap bytes.

## Native01 and bounded cleanup

- `ply013/native01/prereq-admission.json`: exact installed `71e577...` APK, identity, MainActivity, expected ad=true preferences `7324e4f3...`, physical WM state, no trace sentinel/reverse/active peer/Miracast path; passed.
- `cast-visual-0.png` shows Windows reporting no Miracast support and requiring a cable. The exact-target guard rejected it before receiver invocation; `result.json` records `connectInvoked=false`, `played45=false`, and owned source/logger reaped. This establishes the current UI report, not a driver root cause. No OS setting, driver, product, topology or target-guard change was attempted.
- `original-restore.stdout.raw` and `cleanup-parent-final.txt` establish the original `0fe3d941...` preferences restored byte-identically while the own app is stopped, retaining UID/GID/mode/SELinux context. The installed candidate remains unchanged; staged run-owned remote files are absent, reverse empty, trace absent, physical size/density unchanged. This is preferences restoration only, not whole CE/DE rollback; all original backups and failed-run evidence remain retained.
- `windows-cast-cleanup-final.json`: the recorded owned Cast HWND is not visible; no input was sent to the subsequent foreign foreground. Do not rerun this consumed single-use folder. Native interop, qualified A (still 0), full quality, audio, real touch/S Pen and phase gate 1 remain unaccepted.

## Final review blocker (history)

The final independent review at 42/448 was **changes-required**. Most earlier memory, pinning, dependent-version, CSD, input-buffer and parser findings were resolved, but PPS isolation was incomplete at that time:

1. Establish valid SPS0/PPS0 and an accepted picture binding.
2. Submit corrupt PPS bytes `08 C0` or truncated PPS bytes `68 00`.
3. The strict ID parser fails. Its fallback repeats that same parser and fails again, without isolating subsequent bindings.
4. A later picture still binds the old PPS0 instead of producing `ConfigMissing` and a visible invalid-configuration rejection.

This violated the invalid-update isolation requirement at that time. The 448 passing tests did not cover this counterexample and could not override the review verdict at that time.

Prior review plus the two permitted material re-reviews were exhausted at 42/448. This paragraph is retained as history; the later user-approved R1-only fix and 452-test GREEN supersede the old block for code approval only. Runtime acceptance checkboxes remain open; no smoke, casting, codec, quality, FPS/60Hz pass is claimed.

## Evidence index

Root: `C:/Users/User/AppData/Local/Temp/opencode/mirax/all-ply-20261101-664f283e/`.

- `ply013/before/`: 137 preserved source inputs, including inherited trace and approved PLY-002/003 code.
- `ply013/remediation02/final-abc/`: 42-test source, tests, 42 raw XML files and `full02.log` (history).
- `ply013/device01/xml/`: 43 suites / 452 tests raw XML files and `build-code5.log` (current).
- `ply013/device01/app-debug-code5.apk`: code5 candidate (SHA256 `71e577...`, signer `47d8a7...`).
- `ply013/device01/preserve-recovery-20261101T235516Z/`: PRESERVED recovery manifest, CE 8 / DE 4 valid member payloads.
- `ply013/device01/install-receipt.json`: normal update receipt (parent terminal source, unknown timestamp not fabricated).
- `ply013/device01/updated-startup-20261102T031802Z/`: successful parent startup smoke, raw UI/logs/manifest and exact installed path; earlier receipt path had a transcription error, corrected by this raw log.
- `.slim/deepwork/all-ply-20261101-664f283e/ply013-review.md`: initial review.
- `.slim/deepwork/all-ply-20261101-664f283e/ply013-material-review01.md`: first material re-review.
- `.slim/deepwork/all-ply-20261101-664f283e/ply013-material-review02.md`: final material re-review and then-superseded R1 counterexample.
- `.slim/deepwork/all-ply-20261101-664f283e/ply013-device-preparation.md`: admission, recovery, and install record.

Device state: code5 APK installed via normal update; pre/post prefs byte-identical (`0fe3d941...`); app stopped, not launched or cast. Qualified performance A windows remain zero; physical frame rate and cross-endpoint latency remain N/A. Audio, cast touch, S Pen, full-picture quality, scaling, rotation and long-run acceptance are not supplied by these JVM tests.

The initial document update ended early with a heredoc EOF warning; its truncated evidence-index line was detected by re-read and repaired. No product source or build evidence was changed by this documentation repair.
