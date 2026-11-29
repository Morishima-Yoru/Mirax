# PLY-021：純日誌更新避開完整產品同步

- ID: PLY-021
- priority: P2
- type: 功能／成本
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress（離線功能與呼叫數已驗；實機／效能未驗）
- Dependencies: 無硬依賴；PLY-020 不是前置條件；實機驗收先完成 [PLY-001](01-real-cast-diagnosis.md)。
- Start conditions: 先確認事件只改診斷／歷程，且未承擔必要狀態效果；本地重現可獨立準備，實機成本觀察須有 001 的真實投放紀錄。

## 2026-11-08 離線執行狀態

exact `AppendConnectionLog` 且 handle 後 pending effects 為空時，才略過完整 commit；snapshot／refresh／診斷／歷程保留，其餘 action／pending work 維持完整原序。有效 6 項 assertion RED→146 項受影響 GREEN；真 DataStore 保存／雙 scopes 關閉後重載與 503→500 界限通過。最新 Parent 全量 51 suites／628 tests、build／Android 測試原碼編譯 exit 0，獨立 App gate 2／3 APPROVE。見 [021／023 離線交付與限制](../../research/ply-021-023-app-contracts-20261108.md)。方法呼叫減少不是實際寫盤／服務重啟或效能量測；native UI／實機未驗，原票不閉單、AC 不勾。

## 2026-11-21：已驗結果與適用界線

| 項目 | 已驗結果 | 未驗界線 |
|---|---|---|
| 日誌分流 | 只對 `AppendConnectionLog` 且 pending effects 為空省略完整 commit，保留診斷、歷程、snapshot 與 refresh。有 pending effects 及非日誌 action 保留完整路由與順序。`TEST-me.trinitrix.mirax.SessionHostDispatchTest.xml:2,4–19` 為 16 項通過。 | 回歸觀察公開狀態與效果呼叫，不是實機 UI 刷新或顯示驗收。 |
| 歷程保存 | `TEST-me.trinitrix.mirax.SessionHostHistoryPersistenceTest.xml:2,4–9` 兩項通過。檔案型 DataStore 在 503 筆完成／寫入後保留最新 500 筆，關閉原工作後重開仍有原順序與內容；隱藏除錯文字時，警告、失敗及重連紀錄亦逐項重載比對。 | 不等於 Android App 程序重啟、任意並行寫入或真機斷線互通已驗。 |
| 工作量 | [原 RED／GREEN 交付](../../research/ply-021-023-app-contracts-20261108.md#021只略過已證明不必要的同步) 同一受控日誌事件的效果呼叫 **13→1**；`TEST-me.trinitrix.mirax.SessionHostDispatchTest.xml:20–23` 仍為 `REFRESH=1`。 | 呼叫數不換算磁碟寫入、服務重啟、CPU 時間、FPS 或觸控延遲。 |
| 實測效能 | **未驗（N/A）**。 | 合格 A 0／2，沒有本單 A-B-B-A 或可接受收益。 |

兩份 JUnit 原證均在 `%TEMP%/opencode/mirax/tcl-panel-layout-green-20261121-02/run-01/build/app/test-results/testDebugUnitTest/`。只引用既有結果；未重跑測試、投放、建置或重開 Edge，未改產品。

## Scope
- 僅精簡已證明 log-only 的連線事件路由，保留既有公開 SessionHost 與 MiraxSession 接縫。
- 涵蓋診斷文字、UI 刷新、連線歷程保存，以及被省略或仍須執行的效果。
- 套用 [共同驗收](acceptance.md) 的資料保全、功能及效能分流規則；新工作不得延後首次真實投放。
- 與 [PLY-020](20-snapshot-projection-cache.md) 的快照投影、[PLY-022](22-debug-overlay-layout.md) 的排版工作分開交付。

## Problem Statement
- 初始盤點時 SessionHost.dispatchConnectionEvent 對 AppendConnectionLog 呼叫 commit，再刷新顯示中的主畫面；本輪離線分流如上。
- commit 實際呼叫偏好保存、服務、widget、tile、廣告與接收器同步；這不是每行都寫磁碟或重啟服務的證據。
- MiraxSession 目前把此事件送到診斷與 ConnectionHistory.log；必須核對完整 dispatch 邊界才可認定無其他必要效果。
- 歷程在完成嘗試時持久化，最多 500 筆；診斷暫存與每次日誌各有既有界限，不能藉精簡路由損失錯誤。

## Solution
- 純觀察性追加仍完整更新診斷、歷程與可見 UI，但不重複無關產品同步。
- 真正連線轉換、錯誤動作、使用者操作及必要待處理效果維持原來的執行與順序。
- 交付外部行為等價及效果呼叫減少的證據；沒有實測 A-B-B-A 就不宣稱 FPS 或觸控延遲改善。

## User Stories
1. As an operator, I want 連線日誌持續更新, so that 我能看見目前交握進度。
2. As an investigator, I want 錯誤文字完整保留, so that 我能追查失敗與重連原因。
3. As an app user, I want 純日誌不重複無關同步, so that 診斷不額外消耗產品工作量。
4. As an input user, I want 真正連線效果維持原序, so that 操作與可觸控狀態不會失準。
5. As an owner, I want 完成歷程重啟後仍存在, so that 排錯不依賴當次記憶體。
6. As an engineer, I want 公開狀態與效果輸出可比較, so that 測試不綁私有物件排列。
7. As an observer, I want 成本證據與效能結論分開, so that 呼叫減少不被誤報為實機加速。

## Implementation Decisions
- 沿用既有事件入口、診斷保存與 UI 刷新方式，不另建事件匯流排或狀態框架。
- 只對已核實的 log-only 分支省略完整同步，不以訊息字串含有 log 或錯誤等關鍵字分類。
- 若此事件同時需要既有狀態效果，必須保留該效果；不能跳過後寄望下一事件補做。
- 必要待處理效果不得因捷徑被清掉、延後或重排；未能證明安全就維持原路由。
- 保留開始／完成嘗試、進入播放、斷線、廣告失敗與使用者動作的既有語意。
- 保留歷程 500 筆持久化、診斷 32 筆暫存及單次 200 行界限，不額外靜默丟日誌。
- 關閉交握文字顯示仍保存既有歷程內容；不改偏好格式、儲存 schema 或公開 handle／snapshot 契約。
- 需要替身時只在 dispatch 效果邊界放最小 adapter，不將 Android 主機拆成新的架構層。

## Testing Decisions
- 沿用 MiraxSessionTest 的公開 handle／snapshot 案例，核對交握日誌、播放後隱藏及失敗歷程。
- SessionPreferencesTest 現有內容主要驗證設定／鍵值，不把它當作磁碟保存或主機效果測試。
- TestConnectionHistory 是記憶體替身；500 筆界限、完成時保存及重載須由真實歷程契約的測試另證。
- dispatch 邊界若尚無可替換效果接縫，新增最小計數替身，觀察外部效果呼叫與順序，不比私有物件參考身分。
- 相同起始狀態送入一行、連續多行及混合真實動作，逐項比公開狀態、日誌、完成歷程與效果序列。
- 涵蓋警告、失敗完成、重連、未開始嘗試、空白行及超過既有保留上限，不新增丟棄政策。
- 分別記錄偏好／服務／widget／tile／廣告同步呼叫數；呼叫次數不能推論磁碟寫入、服務重啟或耗時。
- 後續程式變更依共同契約做 RED、相關回歸及 build；實機延遲主張另做本單獨立 A-B-B-A。

## Acceptance Criteria
- [x] 記錄 log-only 分類證據，列出完整 dispatch 邊界及所有會受影響的既有呼叫者。
- [x] 已證明純日誌的案例不再執行無關完整同步，附修補前後效果呼叫計數。
- [x] 該事件仍透過公開輸出呈現相同診斷文字、順序及既有 UI 可見性。
- [x] 純日誌前後除診斷／歷程外的公開狀態等價，連線、輸入資格與廣告狀態沒有新增變動。
- [x] 關閉除錯文字不導致完成歷程遺失日誌；沒有新增靜默丟棄。
- [x] 開始、完成、播放、斷線、錯誤動作與使用者操作的效果及順序不變。
- [x] 必要待處理效果不被捷徑清除、延後或重排；不能保留時維持完整路由。
- [x] 500 筆完成歷程上限、持久化與重載行為通過，既有暫存／單次行數界限不變。
- [x] 警告、失敗及重連後的歷程界線與錯誤可見性不退步。
- [x] 測試以公開狀態、歷程與效果輸出判斷，不依賴私有欄位排列或參考身分。
- [x] 不含 020 快取或 022 排版修改，也不等待兩單完成才可交付。
- [x] 交付功能、工作量及實機效能三種結果；未量測效能明列 N/A，不填虛構收益。
- [x] 阻擋、not-applicable 或驗收失敗附原因與保留證據，不以單一 PASS 掩蓋。

## Out of Scope
- 不替每次觸控快照加快取，不修改輸入資格或接觸結束規則。
- 不改疊層更新頻率、影片／音訊佇列、codec 或 Surface。
- 不新增一般事件框架、批次日誌、延後持久化策略或未來用途的 cache。
- 本文件不授權產品修改、執行測試、建置、裝置操作或建立 Goal。

## Further Notes
- 依據：[追加候選研究 A8](../../research/mirax-additional-opportunities-20261031.md)；靜態呼叫鏈不是實測效能。
- 遵守 [領域詞彙](../../CONTEXT.md) 與 [ADR 0004](../../adr/0004-session-decomposition.md) 的外部接縫。
- 輸出：分類／效果對照表、公開行為回歸結果、歷程保存證據及未覆蓋限制。
- 無法確認必要效果歸屬時為 blocked；證明不存在安全可省的 log-only 路徑時為 not-applicable。
- 功能退步為 failure；只有效能收益未成立時記 performance-not-accepted，不抹除功能證據。
- 所有工作保持本地；不發布 GitHub、不恢復已取消 Goal、不混入其他代理的文件。

2026-11-23：離線驗收逐條核對（13／13）

逐條核對 13 項驗收條件與現有證據，把可支持者勾選，其餘保持未勾。

已勾（12）：AC1–AC2 分類與 13→1 效果呼叫減少見 `docs/research/ply-021-023-app-contracts-20261108.md`（原 6 assertion RED→146 項受影響 GREEN）。AC3–AC7、AC9–AC11 由 `SessionHostDispatchTest` 17 項與 `SessionHostHistoryPersistenceTest` 2 項支持：純日誌分支仍更新診斷／歷程／snapshot refresh、混合真實動作保序、必要 pending effects 不被清除。AC8 為 `SessionHostHistoryPersistenceTest` 兩項：檔案型 DataStore 於 503 筆時保留最新 500 筆，關閉原工作後重開順序與內容不變。AC13 為本節報告本身（功能／工作量／效能三種結果分列，效能明列 N/A）。

未勾（1）：AC12 需本單獨立 A-B-B-A 實機效能，目前 N/A；呼叫數不換算為磁碟寫入、服務重啟或耗時。

驗證命令：`:app:testDebugUnitTest --tests me.trinitrix.mirax.SessionHostDispatchTest --tests me.trinitrix.mirax.SessionHostHistoryPersistenceTest --offline` exit 0，17＋2 項 0 失敗／錯誤／跳過。

### 2026-11-28：純日誌少做一次投影

`SessionHost.kt:351–363` 用同一份 `snapshot()` 檢查效果並回傳，不重新投影；有待處理效果及非日誌事件仍走原 `commit()`，刷新仍一次。可重現工作量：dispatch 內 **2→1 次**。`SessionHostDispatchTest.kt:65–97` 計入替身 refresh 的一次投影後，RED 預期兩次歷程讀取、觀察三次；GREEN 兩次，公開日誌與刷新值相同。

原件 `%TEMP%/opencode/mirax/ply021-log-single-snapshot-20261128-01/`：`red/`、`green/` JUnit XML、退出碼 1／0，GREEN 18＋2＋122 項零失敗／錯誤／跳過；組裝指令成功，封裝 UP-TO-DATE。[獨立複核](../../../.slim/deepwork/ply-ac-ledger-20261123/ply021-log-single-snapshot-review.md)通過。未改 AC、未裝機；本單實機耗時與效能仍 N/A，呼叫數不換算成播放速度。
