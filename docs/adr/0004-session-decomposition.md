# ADR 0004: Session God Module Decomposition

狀態：部分實現（2026-12-18 校正：原「接受」的完整拆解未達成）。

> **現況校正（2026-12-18）**：`MiraxSession` 仍是大型 facade，直接持有與路由多數 session 狀態；`SessionSnapshot` 與 `SessionAction` 仍是寬介面；`DisplayPreferences` 仍是欄位級 getter/setter，且同一設定仍有多份表示。`AdvertisingState`、`CapsAndProvisioning`、`ConnectionDiagnosticsRepository` 已存在，但未把 facade 縮到本 ADR 的目標。此 ADR 保留為歷史決定；後續拆分需另立決策／修訂，不得再以本 ADR 宣稱已完成。

> **後續修訂（2026-12-19）**：偏好 schema、持久化與 commit 已由 [ADR 0013](0013-single-settings-module.md) 的單一 settings module 接管；`DisplayPreferences` 欄位袋與重複 `save*` 路徑已刪除。本 ADR 維持部分實現／歷史狀態。

> **介面修訂（2026-12-19）**：`SinkConnectionController` 的 per-PLAY runtime 已由 [ADR 0014](0014-playback-run-module.md) 的 `PlaybackRun` deep module 與平台 adapters 接管；controller 外殼保留 group patrol、offer freeze、dial 與 history routing。`RtspSinkSession` 的欄位袋與 pump 欄位比對已由 [ADR 0015](0015-rtsp-session-ordered-effects.md) 的有序 domain effects 介面取代；連線供給由 [ADR 0016](0016-frozen-avc-offer-typed-value.md) 的 `FrozenAvcOffer` 真型別跨過 snapshot／controller／capability 接縫。設定頁面與共用 widget kit 已由 [ADR 0017](0017-settings-pages-and-style-kit.md) 拆分為頁面模組、`SettingsStyle` 與只做路由的 navigation；投影呈現與輸入互鎖決策已集中到 [ADR 0018](0018-projection-presentation-interlock.md) 的 `ProjectionPresentation` deep module。ADR 0004 仍維持部分實現／歷史狀態。

## 背景

`MiraxSession` 是一個超過 1,000 行的 "God Module"，處理了過多無關的職責：從 Wi-Fi Direct 的生命週期、畫面縮放 (Picture Scale) 的 UI 偏好、一直到 RTSP 交握過程的診斷日誌字串連接。

這種淺層 (shallow) 架構導致其介面 (`SessionAction` 和 `SessionSnapshot`) 幾乎和實作一樣複雜，使得測試範圍過大，並且在進行微小 UI 修改時需要重建整個龐大的 Snapshot。這個模組缺乏局部性 (locality)。

## 決定

我們選擇將 `MiraxSession` 拆解並深化，將其轉變為一個 Facade (外觀模式) 路由器：

1. **保留外部測試接縫 (Seam)**：`MiraxSession` 保留 `handle(SessionAction)` 與 `snapshot()`；宿主與測試也可透過 `report(...)` 輸入權限等環境狀態。
2. **拆解為深層模組 (Deep Modules)**：
   - `AdvertisingState`：專注於 WFD 擁有權與啟動邏輯。
   - `CapsAndProvisioning`：專注於解析度模式檢查與一次性 `wm size` 的寫入。
   - `DisplayPreferences`：管理懸浮球、畫面縮放及投放面板入口等 UI 偏好。依 [ADR 0006](0006-projection-control-entry.md)，面板入口為邊緣把手或長按音量鍵，取代底部操作區。
3. **萃取連線診斷**：由 `ConnectionDiagnosticsRepository` 具體類別管理連線診斷日誌與暫存紀錄，將日誌拼接移出核心連線狀態。

## 後果（原預期；實際完成度見現況校正）

- 原預期 `MiraxSession` 變得很淺，內部模組很深且高度聚焦，提升程式碼局部性；實際上 facade 與寬介面仍存在。
- 新增功能時，若不屬於現有分類，可能需要建立新的內部領域模組。
- 原預期 `SessionSnapshot` 是由外觀層向各子模組查詢後組裝的投影；實際上 snapshot 仍由 facade 直接組裝寬欄位。
