# PLY-020 snapshot 穩定子投影快取

- ID: PLY-020
- priority: P2
- type: 效能
- triage: ready-for-agent（LOCAL ONLY）
- status: blocked（已知合成配置差值，缺實機主執行緒 self-time 與合格 A）
- Dependencies: 無硬依賴；實機效能驗收先完成 [PLY-001](01-real-cast-diagnosis.md)，本單不是 001 的前置。
- Start conditions: 先在空歷程／500 筆歷程及同一輸入負載量出 snapshot 配置與主執行緒 self-time 成本；資料不足則 blocked，成本不顯著則 not-applicable，不先加快取。

## Scope

- 限既有 snapshot 內穩定設定、模式列及歷程子投影的重用，不快取輸入資格或整份活動狀態。
- 保留 handle／snapshot 外觀接縫、公開值與所有輸入安全屏障；驗收沿用 [共同驗收](acceptance.md)。
- 僅本地候選規格，不啟動已取消工作；功能等值不等於效能接受。

## Problem Statement

PictureActivity 的 touch、hover 與游標位置路徑會要求完整 snapshot；MiraxSession.snapshot 每次重建模式列並取得最多 500 筆歷程的淺層 list copy。
這不是每次重建所有歷程字串；handshake log 只在 CONNECTING 且開啟 debug messages 時組裝，不可把未發生的字串工作當成本來源。
目前沒有該成本足以影響互動的實測；不當快取反而可能讓關閉輸入、socket epoch、接觸結束或清除歷程延遲生效。

## Solution

- 先比較空／滿歷程的配置量與 snapshot 主執行緒 self-time，固定輸入事件序列、條件與觀察成本，再決定是否值得實作。
- 僅在既有模組內快取不可變的穩定設定／模式及歷程子投影，snapshot 每次仍組合新鮮的活動與輸入相關值。
- 為所有影響子投影的 action 與載入／匯入建立失效矩陣；同值無效動作也不得破壞原有公開語義。
- 每類只保留目前版本一份，不按輸入事件、來源或 epoch 建立無限 memoization；歷程上限仍為 500。
- 只有功能等值與同源 A-B-B-A 的實測成本收益皆成立才接受效能；成本不顯著就不增加失效複雜度。

## User Stories

1. As an app user, I want 輸入事件不重建不變的模式與歷程投影, so that 主執行緒可少做已證實無益的工作。
2. As an input owner, I want 可觸控資格與 socket epoch 永遠即時, so that 快取不會復活已結束的接觸。
3. As an implementer, I want 沿用 handle／snapshot 外觀, so that 不必更換所有呼叫端或導入狀態框架。
4. As an activity owner, I want 活動連線結束不被快取保留, so that 新連線不會讀到舊暫態狀態。
5. As an app user, I want 清除歷程立即反映在後續 snapshot, so that 快取不會留下可重新顯示的私人歷程。
6. As an acceptance reviewer, I want 所有相關 action 的公開投影等值, so that 參考身分不會被錯當正確性。
7. As an investigator, I want 空／滿歷程的配置與 self-time 實測, so that 快取不是沒有收益的額外維護負擔。

## Implementation Decisions

- 沿用 MiraxSession、CapsAndProvisioning、DisplayPreferences、ConnectionHistory 與 SessionSnapshot，遵守 ADR 0004，不新增公開 state framework 或改 facade。
- 只重用既有穩定子投影；不快取完整 SessionSnapshot、Activity、View、listener 或活動連線物件，不把顯示偏好與即時輸入資格混為一體。
- 列出設定／模式失效來源：偏好載入／匯入、語言／顯示選項、preferred／standard／custom modes、bitrate 與所有衍生模式改變。
- 列出歷程／診斷失效來源：begin、append、finish、clear、500 筆淘汰及持久層載入；每項更新對應受影響子投影，不假定只有 finish 會改資料。
- active input eligibility、showPicture、selectedMode、socket epoch 與 PictureContactState 接觸屏障仍即時讀取；不能用快取繞過 canForwardInput 或 generation 檢查。
- 不改 CONNECTING／debug 的 handshake-log 顯示條件；本單不建立所有歷程字串快取，也不重寫診斷 effects。
- 投影與集合保持不可變公開值；後續更新不得回改已發出的 snapshot，不以同一物件參考作契約。
- 清除歷程及連線結束同步淘汰相關快取引用；只留目前版本、有界容量，不延長舊活動或私人歷程的生命週期。

## Testing Decisions

- 沿用 MiraxSessionTest、ActiveConnectionStateTest、PictureContactStateTest；從 handle／snapshot 與公開接觸結果驗證，不檢查私有 cache 欄位。
- 對所有相關 action、連續 snapshot、同值重複、設定載入／匯入與模式組合，驗證公開投影和修補前相等。
- 覆蓋 begin／append／finish／clear、空至滿歷程、501 筆後淘汰與持久層載入，保留最新排序及 500 上限。
- 覆蓋快關快開、socket epoch 變更、重連、只顯示、控制項遮蔽及畫面矩形改變；舊接觸不可因快取復活。
- 同一輸入流分別測空與 500 筆歷程，記錄 allocation／事件、snapshot main-thread self-time、樣本數與 observer 成本。
- 改碼前凍結主指標、另項護欄及 delta；真實收益採同源 A1-B1-B2-A2 各完整 45 秒，功能等值不代替效能判定。

## Acceptance Criteria

- [ ] 修改前已有空／滿歷程同負載的成本證據與實作決策，成本不值得時明列 not-applicable 而非仍加入快取。
- [x] handle／snapshot、SessionSnapshot 公開欄位與呼叫端契約不變，沒有新公開狀態框架或 facade 變更。
- [ ] 所有相關 action 與載入／匯入的公開投影等值；驗收不依賴物件參考身分或私有快取排列。
- [ ] 設定、模式、bitrate 與衍生投影有完整失效矩陣，重複 action 與同值更新不造成陳舊值。
- [ ] begin／append／finish／clear／淘汰／載入後立刻得到正確公開歷程與診斷值，排序與最多 500 筆不變。
- [ ] active input eligibility、socket epoch、當前畫面與接觸屏障始終新鮮，斷線或關閉輸入不復活舊接觸。
- [ ] 清除後新 snapshot 無舊歷程，cache 不保留舊活動／私人資料引用；先前已發出快照不被回改。
- [ ] 快取只保存各類目前版本，反覆輸入／偏好變更／重連不增加無界儲存，歷程上限不擴張。
- [x] CONNECTING／debug handshake-log 條件不變，沒有宣稱原本每次重建所有歷程字串。
- [ ] A-B-B-A 的 allocation／self-time 主指標兩配對收益皆大於 delta，另項護欄不退步，環境穩定與樣本可比。
- [ ] 一般觸控、S Pen、畫面品質及音訊未退步；無正收益標 performance-not-accepted，功能等值不冒充效能通過。
- [ ] 分列功能投影／接觸結果、診斷成本及效能結果；沒有跨端觀察就不宣稱真實輸入延遲下降。

## Out of Scope

- UIBC 批次、MotionEvent 歷史採樣、輸入 coalescing、queue overload 政策與輸入封包格式改變。
- 新增公用狀態框架、重寫 effects／持久層、全部字串快取、Activity 全域保留或更換 MiraxSession 外觀接縫。

## Further Notes

- 依據：[追加機會研究](../../research/mirax-additional-opportunities-20261031.md)、[ADR 0004](../../adr/0004-session-decomposition.md)、[領域詞彙](../../CONTEXT.md)。
- [PLY-006](06-uibc-lossless-batching.md) 不涵蓋本成本；本單不以新快取或工具作為 001、006 的前置。
- 原盤點只有靜態成本線索。下方另記離線配置探查；清除／接觸安全不能為收益讓步。

## 2026-11-21：封存資料不支持快取開工

- [最近三輪 code7](01-real-cast-diagnosis.md) 的 `trace-summary-absolute.json` 記錄 RTP、PES、codec 與 Surface 事件；例如 `tcl-d3d12-end-only-20261121-01/run/trace-summary-absolute.json:13–34` 的 7.965 ms 是 PES→codec input p95。不是 `MiraxSession.snapshot()` 主執行緒 self-time。trace 無投影呼叫、輸入事件或 JVM allocation 欄位，不能數出相同子投影重建次數。
- 三輪收尾的歷程筆數是 18／20／21；它們不是空／500 筆歷程的同輸入配對窗口。相同公開值或靜態 list copy 亦不能證明實機呼叫頻率或耗時。
- [PLY-021 的 13→1](../../research/ply-021-023-app-contracts-20261108.md#021只略過已證明不必要的同步) 是受控日誌事件的效果呼叫數，仍保留 snapshot／refresh。`tcl-panel-layout-green-20261121-02/run-01/build/app/test-results/testDebugUnitTest/TEST-me.trinitrix.mirax.SessionHostDispatchTest.xml:2,20–23` 為 16 項零失敗及 `REFRESH=1`，不量化投影成本；JUnit testcase 時間亦不是實機方法 self-time。

**封存沒有可歸因的重複投影成本，維持 blocked，不加快取。** 缺空／500 筆同輸入的 allocation／事件、main self-time、樣本及觀察者成本，不能判成本很小或已改善。只讀既有封存，未啟動量測、裝置或投放；合格 A 仍 0／2。

2026-11-23：離線驗收逐條核對（2／12）

已勾（2）：AC2 `MiraxSessionTest.setSourceDeviceName_updatesSnapshot`、`pictureScale_changeWhileConnected_isVisibleOnNextSnapshot`（handle／snapshot 與 SessionSnapshot 公開欄位、呼叫端契約不變；因無快取，此為行為刻畫）。AC9 `MiraxSessionTest.connecting_hidesHandshakeLogWhenDebugMessagesAreOff`（CONNECTING／debug handshake-log 條件不變）。

未勾（10）：AC1 需空／滿歷程同負載的成本證據與實作決策，本單已記錄 blocked（0／2）。AC3–AC8 全部依賴快取先存在（等值投影、失效矩陣、begin／append／finish／clear 正確性、新鮮度、清除後無舊引用、有界儲存）；既有 `SessionHostHistoryPersistenceTest.moreThan500FinishedRuns_trimNewestFirstAndSurviveActualStoreReopen` 與 `clearConnectionHistory_updatesSnapshotImmediately` 只驗快取前的行為。AC10–AC12 為 A-B-B-A 與交付措辭。

**結論：維持 blocked，不加快取。** 缺少可歸因的重複投影成本；依本單規定，成本不值得或無證據時明列 not-applicable 而非仍加入快取。

驗證：全套 57 suites／681 tests 零失敗。不宣稱輸入延遲下降。

### 2026-11-23：AC1 仍不成立，AC3–AC8 依賴快取（維持 2／12）

本單不勾的理由已在 2026-11-21 段寫清，不是「工作未做」：

- **AC1 仍不成立**（我先前一度把它勾上，已撤回）：它的跳路條件是「成本不值得」，而本檔記的是「沒有成本證據」。「成本未知」不等於「成本不值得」，因此不能套用該跳路。本檔自己也明寫「不能判成本很小或已改善」。：本檔明寫「封存沒有可歸因的重複投影成本，維持 blocked，不加快取」，並列出缺什麼（allocation／事件、main self-time、樣本、觀察者成本）。
  `acceptance.md` 對效能單要求「有適用症狀舎合格 A，否則不實作或標 performance-not-accepted」。專案未實作非因懶惰，而是過了門檻。
- **AC3–AC8 依賴快取存在**：等価投影、失效矩陣、begin／append／finish／clear 正確性、新鮮度、清除後無舊引用、有界儲存，這些都是快取存在後才能断言的行為。
  本單沒有快取，因此它們不存在可断言的函式。本節不偽造通過。

本輪未改產品碼、未操作裝置、未宣稱輸入延遲下降。

### 2026-11-28：離線配置探查，暫不加快取

- 同一 JDK 17.0.14 進程，以相同的 1920×1080@60 模擬連線與消費函式，交錯測 12 組，各組每條件呼叫 `MiraxSession.snapshot()` 300 次。空歷程平均 **8,246.1 B／次**、500 筆 **10,284.2 B／次**，差 **2,038.1 B／次**；無快照的計數開銷 72 B／組。使用 `TestConnectionHistory`，其 `runs.toList()` 與產品複製路徑同形，未執行 DataStore、觸控事件或裝置。
- 原件 `%TEMP%/opencode/mirax/ply020-snapshot-cost-20261128-01/`：`TEST-me.trinitrix.mirax.session.SnapshotCostProbeTest.xml:2–46`、`probe-copy.kt:16–38,40–77,79–136`、`command.txt:7`、`exit.txt` 為 `0`，五項 pin 相符。CPU 全為 `-1`；反射探查失敗也會回 `false`，不能據此判平台沒有 CPU 計時能力。
- **決定：不加快取，AC1 不勾。** 缺真實事件率、主執行緒 self-time 與合格 A。每次配置差值不是 ART、GC、實機延遲或投放收益，也不足以判成 not-applicable。未改產品，不重跑 probe。
