# Architecture Decision Records

| ADR | Title | Status |
| --- | --- | --- |
| [0001](0001-standalone-sink.md) | 手機自製 Miracast Sink | 接受 |
| [0002](0002-visible-picture-axes.md) | 偏好尺寸跟着看見的畫面 | 接受 |
| [0003](0003-picture-scale.md) | 四種縮放，預設等比 | 接受 |
| [0004](0004-session-decomposition.md) | Session God Module Decomposition | 部分實現（未達完整拆解；見 ADR 現況校正） |
| [0005](0005-projection-orientation-lock.md) | 投放期間才套用接收端轉向鎖定 | 接受 |
| [0006](0006-projection-control-entry.md) | 投放控制面板使用明確入口 | 接受 |
| [0007](0007-prevent-gesture-exit.md) | 選擇性防止系統手勢退出投放 | 提議 |
| [0008](0008-microsoft-video-formats-support.md) | 支援微軟擴充視訊格式作為備援模式 | 接受 |
| [0009](0009-c-standby-gyroscope-parallax.md) | C 待機主題以前後景共同視差保留內容可讀性 | 接受（Prototype） |
| [0010](0010-standby-theme-names-and-localization.md) | Standby Formal Theme Names and Localization Policy | Accepted （native locale/layout acceptance pending） |
| [0011](0011-settings-native-material-style.md) | Keep Mirax's native Material style when reorganizing settings | Accepted |
| [0012](0012-shizuku-request-policy.md) | Shizuku request policy, debug adb commands, and the adb-shell Helper debug path | Accepted |
| [0013](0013-single-settings-module.md) | Single settings module owns schema, persistence and commit | Accepted |
| [0014](0014-playback-run-module.md) | Per-PLAY playback-run deep module behind platform adapters | Accepted |
| [0015](0015-rtsp-session-ordered-effects.md) | RTSP sink session returns ordered domain effects | Accepted |
| [0016](0016-frozen-avc-offer-typed-value.md) | Frozen AVC offer as a typed domain value | Accepted |
| [0017](0017-settings-pages-and-style-kit.md) | Settings page modules, shared style kit, routing-only navigation | Accepted |
| [0018](0018-projection-presentation-interlock.md) | Projection presentation interlock as one deep module | Accepted |
