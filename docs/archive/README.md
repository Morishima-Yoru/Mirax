# Archive: historical Fold 5 / Samsung PoC and superseded explorations

These records are historical only. They document the Fold 5 / Samsung proof-of-concept period or superseded explorations, not the current Android 14+ positioning.

Current design: [design.md](../design.md). Active research index: [research/README.md](../research/README.md).

| Record | What it preserves |
| --- | --- |
| [samsung-receiver.md](samsung-receiver.md) | Fold 5 SmartMirroring split of beacon vs RTSP; one M4 at `2560x1440@60` |
| [native-second-screen.md](native-second-screen.md) | Samsung public Second Screen support is Tab; the Fold experiment was not an official flow |
| [app-entrypoints.md](app-entrypoints.md) | No proven ADB-free Sink entry for ordinary apps on that firmware; `pm enable` tile refused |
| [privileged-entrypoints.md](privileged-entrypoints.md) | Knox could only attempt Samsung-owned components; untested, changes device-management prerequisites |
| [miracast-connectivity.md](miracast-connectivity.md) | One first-pairing path to RTSP/PLAY/RTP; WPS completion and firewall causality still unverified |
| [touch.md](touch.md) | Early generic-touch research; S Pen was out of scope then, not a current limitation |
| [large-screen-split.md](large-screen-split.md) | Parallel-view official mapping is activity embedding; Google limits it to legacy multi-Activity apps |
