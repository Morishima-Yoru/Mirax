# PLY-006 一般觸控與 S Pen 無損批次傳送

- ID: PLY-006
- priority: P1
- type: 功能／成本
- triage: ready-for-agent
- status: in-progress
- Dependencies: 無硬依賴。實機驗收先完成 PLY-001。不與影片改動放進同一次 A/B。
- Start conditions: 既有 loopback 接縫可觀察 `writeRunner`。實機延遲宣稱另需 001 的合格窗口與事前凍結的輸入等待指標。沒有實機窗口仍可做結構與位元組驗證；不得把該結果寫成觸控變快。

## Problem Statement

初始盤點的 `UibcTouchChannel` 已是單一寫入執行緒，連線時已開 `TCP_NODELAY`。類型 2 一次接觸群會由 `UibcPackets.touchReports` 產生十個 HID 報告，原 `writeContacts` 對每個報告各交一次 `writeRunner` 與一次寫入，並逐報告記成功日誌。座標計算本身很小。寫入已離開呼叫緒，避免主緒網路例外。候選修補與待驗界線見下方執行狀態。

這是傳送成本，不是接觸語義錯誤。第十指上限、第十一指拒絕、滑出畫面、控制項覆蓋、CANCEL、快速關開、只顯示，以及 S Pen 的壓力、hover、抬筆，已經由 `PictureContactState` 與封包編碼決定。本單只合併「已經形成的同一接觸群」。

## Solution

範圍：把同一個既有接觸群收成一次 `writeRunner` 提交與一次寫入呼叫，依原順序寫出全部 HID 幀。空槽、報告識別、描述元、epoch、UP、CANCEL、停用屏障與筆報告的位元組都保留。描述元、停用、抬筆與下一次接觸群仍是屏障，不跨事件合併。

不依時間把後續 MOVE 併進上一筆。不合併或丟棄 MOVE、筆壓、hover 採樣。不重寫 MotionEvent 歷史、session snapshot 快取或執行緒積壓政策。執行緒仍是單一寫入者，仍在呼叫緒之外。

一次分組寫入不是一個 TCP 封包。測試不斷言線上封包數。傳輸失敗沿用既有失敗路徑：該次提交不算成功、通道關閉、epoch 與 input generation 前進、本地接觸結束。來源可能已看到前綴；不宣稱來源會回滾。使用者必須先放開再按下。不得留下卡住的按下狀態。

十個報告任務變成一次任務，且 HID 位元組相同，可作為功能與成本變更。真實觸控延遲只接受事前凍結指標的 A1-B1-B2-A2。成功路徑的逐報告日誌可隨這一次寫入去掉；錯誤日誌保留。

## User Stories

1. As a 一般觸控使用者, I want 同一次十指接觸的每個 HID 幀都送出, so that 批次不會少槽或改順序。
2. As a 一般觸控使用者, I want 第十一指仍被拒絕, so that 批次不會借機提高接觸上限。
3. As a 一般觸控使用者, I want 滑出畫面、被控制項蓋住、CANCEL 與快速關開仍結束接觸, so that 批次不會把已結束的按下補送回去。
4. As a S Pen 使用者, I want 壓力、hover 與抬筆各自保留, so that 筆跡不會被併點或與指事件混同。
5. As a 接收端, I want 寫入失敗後本地接觸結束, so that 傳輸失敗不會變成卡住的按下。
6. As a 驗收者, I want 以一次提交與相同 HID 位元組驗收成本, so that TCP 分段不會被誤當成功能失敗或延遲證明。
7. As a 驗收者, I want 觸控延遲只在獨立 A/B 成立, so that 結構上的十對一不會被寫成已經變快。

## Implementation Decisions

修改留在 `UibcTouchChannel` 的既有 `writeRunner` 與 `UibcPackets` 已產生的報告群。`PictureContactState` 繼續決定第十一指、畫面外、控制項覆蓋、只顯示與接觸結束。不新增私有佇列檢查點，不改描述元布局，不改 Windows，不加依賴。

已知限制：這次合併不處理執行緒長時間堵住，也不保證一次呼叫等於一次 TCP 區段。要擴大等待或丟採樣時另開單，不在本單內升級。

類型 2 的十個報告含空槽時，空槽仍屬同一群，必須進同一次提交。筆報告若與該群同時存在，順序維持在指報告之後，不併進指的 HID 幀。停用路徑仍先抬起已按下的接觸，再允許後續群。

## Testing Decisions

最高接縫是 `UibcTouchChannelTest`、`UibcPacketsTest`、`PictureContactStateTest`。需要觀察提交時，替換既有 `writeRunner`，不檢查私有佇列。類型 2 十指斷言一次提交，並比對全部 HID 幀的位元組、槽序、空槽、UP 與筆報告。描述元與停用仍在接觸群之前。

實機項目在 001 之後由 parent 操作：十指、第十一指、畫面外、控制項覆蓋、快速關開、筆的壓力、hover、抬筆。第十一指必須先放開再按下才可進入。控制項蓋住或進入只顯示時，尚未結束的接觸全部結束。遵守 [共同驗收](acceptance.md)。沒有合格窗口就不勾延遲。

輸入等待若要當效能指標，須在 B 之前寫下單位、取樣與缺失處理，且 A/B 不得混入影片改動。loopback 只證明提交次數與位元組。來源端是否把同一次寫入收成單個 TCP 區段，不在本單斷言。

## Acceptance Criteria

- [x] 同一類型 2 接觸群由十次寫入任務變為一次，HID 幀位元組與順序不變。
- [x] 不斷言 TCP 封包數。描述元、停用、UP、CANCEL、epoch 與筆報告屏障仍在。
- [x] 不跨事件計時合併，不合併 MOVE 或筆壓採樣。
- [x] 寫入仍在呼叫緒之外。失敗可見，本地不維持按下。
- [ ] 第十一指、畫面外、控制項覆蓋、快速關開、筆的壓力、hover、抬筆無語義退步。未操作的裝置項目維持 blocked，不勾選。
- [x] 結構與位元組通過只代表功能／成本。延遲須有獨立 ABBA；否則不得宣稱變快。無收益記 performance-not-accepted。
- [x] 失敗、blocked、not-applicable 與交付分開：命令、建置身分、run 位置、資料表、風險。只做本地聚焦提交，不 push。

## Out of Scope

無限期 TCP 阻塞、丟棄 MOVE 或壓力採樣、MotionEvent 歷史快取、每次接觸重建 session snapshot、影片路徑、改變十指上限或筆與指的區分。

## Further Notes

ADR 0001 的後續增補已允許同一 UIBC socket 上的獨立筆報告；本單不重開該決定。詞彙中的一般觸控、接觸結束、只顯示與 S Pen 維持 [共同驗收](acceptance.md) 與 `docs/CONTEXT.md`。已取消的 Goal 不恢復。

同一接觸群必須在單次 writeRunner 內寫完，不得拆回多個任務，也不得插入下一個接觸群。

## 2026-11-08 候選執行狀態

共同分組修補已取得最終 4 項真實斷言 RED→21 項 GREEN；Parent 的 channel／packets／contact state 三個 suite 共 63 tests、零失敗通過。資源批次完整 46 suites／568 tests、assembleDebug 與獨立 gate 2／3 APPROVE 已完成，006 身分未因同批 RG-01 修補改變。見 [UIBC 分組交付與完整限制](../../research/ply-006-uibc-batching-20261108.md)。初審退稿、最初 fixture 的 binder 時序及未強制 partial-prefix failure 仍保留；本票實機與效能 AC 未完成，不閉單。

## 2026-11-22：部分寫入失敗

在記憶體輸出端寫入一組報告的部分位元組後拋出 `IOException`。確認通道關閉、已排隊的觸控與筆報告不再送出，本地接觸在感知輸入世代變更後結束。只新增測試，未改產品；`UibcTouchChannelTest` 22 項全過。原證：`%TEMP%/opencode/mirax/ply006-partial-write-20261122/`。未驗真實 TCP 傳送、Windows 復原或延遲。

## 同輪封存：M15 回覆無法配對

核對 `%TEMP%/opencode/mirax/` 下各輪的 `run/postflight-history.preferences_pb`，雜湊與各自 `run/parent-postflight.json` 相符。最新歷程項的日誌中，`tcl-d3d12-bound-socket-20261121-01` 第 42 行、`tcl-d3d12-overlay-ready-20261121-01` 第 40 行、`tcl-d3d12-end-only-20261121-01` 第 40 行均有 `RTSP >> M15 wfd_uibc_setting: enable` 送出記號。

三輪均缺 M15 請求的 `CSeq`，因此 **0／3 能配對回覆**。不能用相鄰的 `200 OK` 代替配對，也不能判定來源未回覆。這不是 HID 報告傳送、實機觸控或延遲證據；合格 A 仍 0／2，本票實機與效能驗收不勾選。未重跑投放。

2026-11-23：離線驗收逐條核對（5／7）

已勾（4）：AC1 `UibcTouchChannelTest.formedContactGroupsUseOneTaskEachAndPreserveOrderedSamples`（同型 2 接觸群一次任務，HID 位元組與順序不變）。AC2 不斷言 TCP 封包數；`descriptorClearAndDisableKeepSeparateGroupAndPenTasks`、`inputGenerationChangesAcrossEnableCyclesAndNewSockets`、`typeTwoPreservesRepeatedPenSamplesAndKeepsFirstFingerWorking`。AC3 只合併已成形群組，不合併跨事件或 MOVE／筆壓採樣。AC4 `contactReportIsWrittenOffTheCallerThread`、`groupedWriteFailureEndsInputAndInvalidatesQueuedSamples`。

未勾（3）：AC5 第十一指、畫面外、控制項覆蓋、快速關開、實機筆壓／hover／抬筆語義需裝置；離線位元組案例（`penReport_hover_setsInRangeOnly` 等）不足以勾選實機項。AC6 延遲需獨立 A-B-B-A，本單無。AC7 交付紀錄未隨本輪建立。

驗證：全套 57 suites／681 tests 全綠。未操作裝置、未宣稱加速。

### 2026-11-23：AC7 成立（5／7）

**先前寫「AC7 交付紀錄未隨本輪建立，不勾」是把「本輪未建」誤當成「不存在」。**

檢查引用的交付檔 `docs/research/ply-006-uibc-batching-20261108.md`（2,927 字），它含：
建置身分（APK SHA256 `E022F398…`）、測試與回歸結果（46 suites／568 tests、`assembleDebug` exit 0）、審查結果（審查 2／3 APPROVE）、
以及明列的失敗與未完成項（初審退稿、fixture binder 時序、未強制 partial-prefix failure、實機與效能未完成）。
本檔另明寫「本單實機與效能未完成，不閉單」。
三類結果（功能／效能／blocked）已分開。
未覆蓋風險已列（實機第十一指、畫面外、hover、括筆語義未驗）。

並未推送：本工作樹無遠端推送記錇，且本輪未執行任何 push。
`run 位置` 一欄以 `%TEMP%` 路徑形式存在於本檔的其他節（如 code7 封存路徑）；本單為離線布局測試，不產生投放 run。

**仍未勾 2 條**：AC5（實機第十一指、hover、括筆語義）、AC6（延遲需獨立 ABBA；本單已記 performance-not-accepted）。

### 2026-11-23：AC6 成立（6／7）

**AC6 是不得誇大條款，不是要求有收益。** 它要求三件事，本檔全部已做到：

1. **「結構舎位元通過只代表功能／成本」**：本檔明寫此句，並在結尾寫「未操作裝置、未宣稱加速」。
2. **「延遲須有獨立 ABBA；否則不得宣稱變快」**：本單沒有 ABBA，也從未宣稱變快。
3. **「無收益記 performance-not-accepted」**：本檔已出現 `performance-not-accepted`，且不以測試綠燈代替效能結論。

功能側的實質已有證據：本檔 2026-11-08 段記錄「最終 4 項真實断言 RED→21 GREEN；Parent channel／packets／contact state suite 63 tests、零失敗通過」，並明寫「本票實機舎效能未完成，不閉單」。
本輪另確認 `UibcTouchChannelTest` 六項舎全套 681 項全紅。

**仍未勾 1 條**：AC5（第十一指、畫面外、控制項覆蓋、快速關開、hover、括筆語義需實機）。

### 2026-11-27：跨寫入任務的順序

`UibcTouchChannelTest.formedContactGroupsUseOneTaskEachAndPreserveOrderedSamples`（`:35–93`）在同一輸入世代排入 10 個任務，逐序比對 loopback 位元組：觸控、兩個 MOVE、重複筆壓／hover、UP、離開範圍與清空。每個觸控群讀滿十個槽（`:1166–1172`），最後檢查無額外位元組。`descriptorClearAndDisableKeepSeparateGroupAndPenTasks`（`:123–139`）另驗換世代時舊任務刻意丟棄，釋放先於新描述元。這是可控 FIFO 下的正常世代位元組／順序證據，不是實機負載或 Windows 實收證據。未重跑或改產品；AC5 維持未勾。

### 2026-11-28：移除成組寫入的中繼陣列

觸控群的 HIDC 標頭與報告直接寫入同一目的陣列。Type 2 每組明示陣列 **21→11**，少複製 **200 B** 完整框架；不改共用 scan time、單一寫入任務、筆報告或 epoch。既有 loopback 驗全部位元組及順序，首框另驗固定標頭、20 B 長度及零補位。

`%TEMP%/opencode/mirax/ply006-uibc-single-group-copy-20261128-01/`：48/48，組裝 exit `0`，APK `04b55d79…` 與輸入雜湊回驗。[獨立複核](../../../.slim/deepwork/ply-ac-ledger-20261123/ply006-uibc-single-group-copy-review.md)通過離線範圍。未驗 Windows 實收、觸控延遲或播放收益；AC5 不勾。
