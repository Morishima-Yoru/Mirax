# UX-V2 03 (#103): RTP submit experiment

**Open: host topology blocked the first measurement. Qualified arms: 0/4.** A1 workload completed, but the primary physical display changed during the session. The workload is diagnostic only. A1 input probe, B1, B2 and A2 did not run. No paired delta or performance verdict is available.

## Isolated candidates

| Arm | Android input | Debug APK SHA-256 |
|---|---|---|
| A | `d5530b6` (includes #102 and the #101 rollback) | `e6c2e936fb83579aa9b479d9d7d2422e27126d56ec7ebb918c113cd8dbc57f0f` |
| B | A plus reusable submit-side `MediaCodec.BufferInfo` | `acc0bbe210b2672e32b77d45fa22d52c8c7a8dce144854e363aa68ad785b795a` |

Both APKs passed 754 Android tests (zero failures, errors or skips), 105 bench unittest cases and full bench flake8 before assembly. The added assertion checks the same object across two distinct inline bursts. The inline output releases, worker scratch, input timeout, PES ownership and per-access-unit header checks are unchanged. The four-change APK `e2e8bbbb` is not B. No B APK was installed or accepted.

Local evidence root: `C:/Users/User/AppData/Local/Temp/opencode/mirax/uxv2-03-bufferinfo-20261202-01/`. A: `A/unit-02/`, `A/assembly-01/`, `bench-repair/20261202T000438Z-7954/`; B: `B/`, including `source.patch` (SHA-256 `76b789bace65fce44d8f8edc7b72043aac7f3d57424c8ba9e1cc16cd1c0b64c0`). Original mixed work and initial offline failures were retained separately.

## A1 workload: excluded

Run `12e49cf40ef707d35da69d6a04a6778c`, under `C:/Users/User/AppData/Local/Temp/opencode/mirax/mirax_smoke_12e49cf40ef707d35da69d6a04a6778c/`. Per-run checks and actual CLI output: `live-bufferinfo-01/02-A1-workload-01/` under the evidence root. The earlier CRLF preflight mismatch did not launch a runner.

| Check | Observation |
|---|---|
| Before | TCL `9469X`, serial `FILFVGGQGAF6WSSW`, A APK; three AC idle indices zero. One active path: `HDP-V104` (`DISPLAY1`), primary at `1440x900@60` (`pre/primary-display.stdout`). |
| During | `extend_result.json`: `setStatus=0`, `usedFallback=false`, **three active paths**. `LC133LF2L01` (`DISPLAY2`) was primary; `HDP-V104` was no longer primary. The TCL was a non-primary type-15 target (`DISPLAY68`) at `1920x1200@60`. |
| Capture | Workload ran one 45 s loop, CLI and playback exits 0, FIN promoted, `status=complete`, `errors=[]`. Trace SHA-256 `bc4085178c1b1fdbb99d20615042180822d557ddf4414f7b895ae6e38a105ffc`. These checks do not override the physical-display violation. |
| Diagnostic numbers only | Canonical `pes_assembly_to_codec_input` median/p95 `3.040 / 5.090 ms` (3,371 joined inputs); Active FPS `58.265`; one active wire gap ≥80 ms. No UIBC RTT or photon measurement. |
| After | Same-run restore `status=0`; independent inspection: one active path, `HDP-V104` primary at `1440x900@60`, no Miracast target (`post/InspectMiracast.stdout`, `post/primary-display.stdout`). TCL group not formed, `mGroup null`, reverse empty, sentinel absent, no remaining trace listener. A remained installed. Preference bytes differed; among the inspected fields only the order of `checked_standard_modes` changed. |

`run_live_trial.py` snapshots before Cast and obtains the next path list after asking for Extend. `latency_probe.py` also requests Extend after connection. `miracast_extend.ps1` calls `SetDisplayConfig` with `SdcTopologyExtend | SdcApply` and no explicit paths; the call does not pin `HDP-V104`. There is no intervening path list to distinguish a switch at connection from a switch at Extend. Neither a successful restore nor a check after Extend prevents a transient primary change.

**Resume condition:** obtain a verifiable source-host configuration that keeps `HDP-V104` primary at `1440x900@60` from before Cast through Extend, with TCL as secondary. A disconnected desktop snapshot alone is insufficient. Do not retry the current sequence to find out or change persistent settings. Once that condition holds, use the same pinned APKs and workload in fresh A1-B1-B2-A2 directories; assess both workload and input probe. Until then #103 stays open with performance `UNKNOWN`, not `performance-not-accepted`; #104 through #108 have not started.
