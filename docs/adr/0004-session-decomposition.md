# ADR 0004: Session God Module Decomposition

狀態：接受。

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

## 後果

- `MiraxSession` 變得很淺，但它隱藏的內部模組變得很深且高度聚焦，提升了程式碼的局部性。
- 新增功能時，若不屬於現有分類，可能需要建立新的內部領域模組。
- `SessionSnapshot` 變成了由外觀層向各子模組查詢後組裝而成的投影 (projection)。
