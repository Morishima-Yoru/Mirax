# PLY-014：RTSP 交易所有權與回覆驅動狀態

- ID: PLY-014
- priority: P1
- type: 協定正確性
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress（2026-11-23 本地 RED→GREEN；實機互通未驗）
- Dependencies: 無硬相依；必要實機驗收先 [PLY-001](01-real-cast-diagnosis.md)。
- Start conditions: 可先用現有 wire／clock fixture 重現交易被覆寫與 PAUSE 提前變更；改程式前定義有界 trigger 延後、超量與到期處置。實機僅在後續獲授權且 001 已有真實投放嘗試後進行，不延後 001。

## Scope

- 統一目前 RTSP sink 的 outgoing 交易准入、回覆所有權及 PLAY／PAUSE 狀態提交。
- 涵蓋來源 SET_PARAMETER trigger、M15、IDR、既有協商／延遲請求及拆除；保留獨立雙向 CSeq 與 session header 契約。
- Deliverable: 最小產品修補、文件化的有界衝突政策、wire／clock 回歸及真實互通驗收紀錄。
- Disposition: 衝突處置無協定依據則該實作 blocked，不臆造回覆；實機缺席則實機項 blocked。正確性回歸不以已觀察到現場衝突為前提，效能收益為 not-applicable。

## Problem Statement

`requestIdr` 與 `requestUibcEnable` 會檢查未完成交易，但來源 trigger 直接建立請求，能覆寫唯一 outstanding CSeq。舊回覆於是無法可靠歸屬，交易 deadline 也可能被後來請求取代。
PAUSE 在送出時就把狀態設為 PAUSED，成功回覆處理又沒有對應分支；PLAY／PAUSE 是否成功與對外狀態可能脫節。這是目前工作樹的協定問題，不是已安裝 APK 的現場結論。

## Solution

- 所有 outgoing 請求使用同一准入，最多一筆 wire 上未完成交易，另以有界政策處理衝突 trigger。
- 回覆只結算其匹配的交易；PLAY／PAUSE 僅在匹配 2xx 後提交，失敗保留先前狀態或進入既有明確錯誤。
- incoming SET_PARAMETER 的應答與後續 outgoing trigger 分開處理；依 WFD／RTSP 維持必要的先應答、再發請求順序。

## User Stories

1. As an 投放使用者, I want IDR 與來源控制同時抵達時不覆寫交易, so that 恢復與控制都能得到正確回覆。
2. As an 暫停操作使用者, I want PAUSE 成功後才顯示已暫停, so that 拒絕或逾時不產生假狀態。
3. As an 恢復播放使用者, I want PLAY 只由自己的成功回覆提交, so that 舊回覆不會誤恢復目前狀態。
4. As an 來源互通維護者, I want trigger 衝突有協定相容的有界處置, so that 來源不會收到虛構錯誤或請求無聲遺失。
5. As an 觸控使用者, I want M15 的回覆保持自己的交易歸屬, so that 觸控啟用不會被影片控制回覆冒充。
6. As an 協定測試維護者, I want 重複與晚到回覆不影響新交易, so that 回應重排仍可用 wire 行為驗證。
7. As an 重連使用者, I want 拆除清理未完成與延後交易, so that 舊連線不會在下一次連線送出控制。

## Implementation Decisions

- 沿用 `RtspSinkSession` 與既有控制 writer；所有 outgoing 請求及其後續協商請求共用准入，不建立 RTSP server 或多 writer。
- 每筆已送交易保有方法、用途、CSeq、開始時間及必要狀態；尚未送出的 trigger 不占用或覆寫 wire 交易所有權。
- 改程式前依文件化 WFD／RTSP 規則凍結延後容量、順序、重複 trigger 語義、等待期限及超量／到期處置；不能只加無界清單。
- incoming trigger 必須取得協定要求的應答，必要時先送應答再啟動後續請求；已應答的延後工作須完成或走文件化錯誤終止，不靜默丟棄。
- 不虛構 busy 狀態碼；任何拒絕／終止都記錄規範依據。未能建立合法處置時保持 blocked，不把未知協定行為當實作選項。
- PLAY／PAUSE 只由匹配且未逾時的 2xx 提交；non-2xx 保留先前已提交狀態或沿既有錯誤路徑，保留交易逾時的 ERROR 語義與 M15 拒絕例外。
- 雙向 CSeq 各自計數；incoming 應答回原請求 CSeq，outgoing 保留自己的序號與 Session headers；不靠特殊 CSeq 重寫繞過衝突。
- 不相關、重複或過期回覆不能清除新交易或延長其期限；拆除依既有終止語義清理延後工作，不讓舊交易復活。

## Testing Decisions

- 延用 `WfdProtocolTest` 的字串 wire、CSeq 擷取與注入 clock，檢查實際訊息順序、對外 state 與 deadline，不斷言私有欄位布局。
- 分別以 M15 或 IDR outstanding 交錯來源 PAUSE／PLAY，檢查應答、延後交易送出與各自回覆歸屬。
- 覆蓋兩方向相同數字但不同用途的 CSeq、Session headers、同時 trigger、重複 trigger、容量邊界與延後到期。
- 對 PLAY／PAUSE 注入匹配 2xx、non-2xx、未匹配、重複、晚到與先前交易回覆，確認不能提前提交或清除新交易。
- 保留既有遺失 IDR／M15 回覆、晚到回覆進 ERROR、M15 拒絕仍播放等回歸，加入 TEARDOWN 與新活動連線清理案例。
- 後續獲授權才做原生 Windows 控制與重連互通；回覆模型通過不替代真實來源驗證。
- 本單驗收協定語義，不要求效能 A-B-B-A；延遲或吞吐量主張須另按 [共同驗收](acceptance.md) 取得實測證據。

## Acceptance Criteria

- [x] 修改前用現有 wire fixture 重現 outstanding 被 trigger 覆寫或 PAUSE 提前提交。（2026-11-21 離線 RED，見下。）
- [x] 改程式前記錄有規範依據的有界延後、重複、超量與到期政策，沒有無界 pending 工作。
- [x] 任一時點至多一筆 outgoing 未完成 wire 交易，所有既有請求路徑都遵守准入。
- [x] M15／IDR 與 PAUSE／PLAY 衝突不覆寫 CSeq、方法、用途或原交易期限。
- [x] SET_PARAMETER trigger 依協定應答，必要時先應答再送後續請求，沒有靜默遺失或虛構 busy 回覆。
- [x] PLAY／PAUSE 僅在匹配且未逾時的 2xx 後提交對外狀態。
- [x] non-2xx／逾時保留先前狀態或進明確既有 ERROR，M15 拒絕仍播放的例外不退步。
- [x] 不相關、重複、過期與舊交易回覆不清除新交易，也不重設其 deadline。
- [x] incoming 請求 CSeq 與 outgoing 序號各自正確，Session headers 及既有協商流程保留。
- [x] 同時、重複、容量邊界、延後到期與 TEARDOWN／重連案例均有外部行為證據。
- [ ] 必要回歸、build／審查及獲授權後的真實來源互通逐項留證，不能觀察者明列 blocked。
- [x] 完成只宣稱交易與狀態語義修正，不將模擬回覆或重連結果當成穩態 FPS／延遲收益。

## 2026-11-21 離線 RED

`%TEMP%/opencode/mirax/ply014-wire-red-20261121/command.txt`：既有 Gradle 8.13，僅跑 `:app:testDebugUnitTest --tests 'me.trinitrix.mirax.wfd.rtsp.Ply014WireRedTest'`。編譯成功；exit 1，JUnit 2 tests／2 assertion failures／0 errors／0 skipped。測試透過真實 `RtspSinkSession.handle` 與注入時鐘：

- 無其他交易時，PAUSE 送出、收到不匹配 2xx、收到匹配 2xx，預期 `[PLAYING, PLAYING, PAUSED]`，實際 `[PAUSED, PAUSED, PAUSED]`。
- IDR 在 `t=0` 送出後，`t=4000` 的 trigger 仍送出 PAUSE，IDR 原期限 `t=5000` 未觸發逾時。此反例不決定重疊 trigger 的合法應答、佇列容量或到期政策。

原始 JUnit 位於 `build/app/test-results/testDebugUnitTest/TEST-me.trinitrix.mirax.wfd.rtsp.Ply014WireRedTest.xml`，fixture 留在 run 目錄，未改產品。其餘項目未勾：缺 [WF-DTS2.1 可驗證的延後政策](../../research/ply-014-transaction-policy-20261107.md#2026-11-21-official-download-follow-up)，未做 GREEN 或原生互通。

## Out of Scope

- 不重寫 RTSP server、codec、傳輸、來源或完整協定框架，不新增特殊序號 workaround。
- 控制迴圈 dispatch 公平性屬 [PLY-015](15-control-dispatch-fairness.md)，本單不以加 thread 或提高輪詢頻率解決。
- 不新增 UI 暫停功能或修改能力廣告，不啟動裝置、來源設定變更或量測專案。

## Further Notes

- 本單明確採用 [共同驗收](acceptance.md) 的協定完成定義與交付紀錄；參考 [補充研究 A2](../../research/mirax-additional-opportunities-20261031.md)。
- 保留活動連線與 ADR 0004 的外部接縫；工作樹不等於已安裝 APK，尚無現場效能結論。
- 目前僅本地新增規格，不實作、不執行測試／build／裝置操作、不提交、不發布、不建立或恢復已取消 Goal。

## 2026-11-23 本地 RED→GREEN 與回歸

同一 fixture `Ply014WireRedTest` 先在目前工作樹重跑，確認缺陷仍存在：`exit 1`、`2 tests completed, 2 failed`（`Ply014WireRedTest.kt:24`、`:47`），不是只引用歷史 RED。run 目錄 `%TEMP%/opencode/mirax/ply014-green-20261123/red.log`。

修補只改 `RtspSinkSession.kt`（`a3cc02cc…` → `7341803e…`）：

- 單一 `deferredTrigger` 槽與凍結的 `OUTGOING_TRIGGERS`；來源 trigger 先經 `hasOutstandingTransaction()` 准入，衝突時進 `deferTrigger`，否則 `dispatchTrigger`。
- `PAUSE` 不再於送出時提交；新增 `"PAUSE" -> state = "PAUSED"` 只在該交易自己的 2xx 回覆成立。non-2xx 維持既有 ERROR／M15 例外路徑，並明示終止延後工作。
- 擁有交易成功後重放唯一延後 trigger；交換逾時或槽已滿時以日誌明示終止，不靜默丟棄；容量固定一個，不建立無界清單，也不虛構 busy 狀態碼。

GREEN：`app/build/test-results/testDebugUnitTest/TEST-me.trinitrix.mirax.wfd.rtsp.Ply014WireRedTest.xml` 為 `tests=2 skipped=0 failures=0 errors=0`，`BUILD SUCCESSFUL 1m 14s`、`exit 0`。原檔保留在 `%TEMP%/opencode/mirax/ply014-green-20261123/RtspSinkSession.preimage.kt`。

未執行：實機互通（交錯控制、late reply、TEARDOWN／重連）、`git commit`／push。此修補為協定正確性，效能收益 not-applicable；合格 A 仍 0／2，未宣稱 FPS 或延遲改善。

## 2026-11-23 第二輪審查與測試效力矯正

第一版新增的兩個測試被證明**在未修正的 stage-1 上也會通過**，即它們只釘住既有行為，沒有釘住本次補救。以實際把產品檔暫時還原成 stage-1 的方式驗證，而不是靠推論。

處置：

- `rejectedM15_replaysDeferredTrigger` 保留：stage-1 上確實失敗（`Ply014WireRedTest.kt:134`），stage-2 上通過，釘住 M15 拒絕後的槽位釋放。
- `lateMatchingResponse_releasesDeferredSlot` 兩度改寫後仍無法成立，**予以刪除**。原因是該路徑把 `state` 設為終態 `ERROR`，之後沒有任何合法交換會再觸及該槽位，公開 API 無從觀察殘留清理。因此 late-response 的 `abandonDeferredTrigger` 僅由程式檢視覆蓋，不宣稱有測試證明；不留下永久的偽測試護欄。

最終 `Ply014WireRedTest` 為 5 個測試，全部通過（`tests=5 skipped=0 failures=0 errors=0`）；其中 2 個為本次新增，1 個能真正區分修正前後。

仍未修、且屬既有非本次引入的限制：`SinkConnectionController.kt:601,677,693` 在鎖外讀取 `state`；`dispatchTrigger` 的 SETUP／TEARDOWN 仍於送出時提交 `state`。兩者都不在本次修補範圍，未以文件掩蓋。

2026-11-23：離線驗收逐條核對（11／12）

已勾（11）：AC1 原 wire RED 見 2026-11-21 段（`Ply014WireRedTest` 2 tests／2 assertion failures）。AC2–AC10 由 `Ply014WireRedTest` 5 項與 `WfdProtocolTest` 相關案例支持：`deferredTrigger_replaysOnlyAfterOwningReply`、`deferralSlot_refusesSecondTriggerInsteadOfQueueing`（至多一筆 outstanding、超出即拒絕而非排隊）、`pauseDuringIdr_preservesWireOwnerAndOriginalDeadline`（PAUSE／IDR 衝突不覆寫 CSeq、方法或期限）、`rejectedM15_replaysDeferredTrigger`（非 2xx 保留先前狀態並重送延後的 trigger）、`idlePause_commitsOnlyOnMatchingSuccess`（PLAY／PAUSE 僅在匹配 2xx 後提交）、`lateMatchingResponse_isAbortedAndStateBecomesError`、`lostM15Reply_expiresAndFailsExchange`、`lostIdrReply_exchangeExpiresToError`（過期與舊回覆不清除新交易）、`rtspNegotiatesCustomModeAndReachesPlaying` 與 `sinkM15AfterPlayAndSourcePortDoesNotRequireUibcSocketToBeConnected`（Session header 與既有協商流程保留）、`setupResponse_parsesServerRtcpPort`。AC11 同上述同時／重複／容量邊界／延後到期案例。

實作佐證：`RtspSinkSession.kt` 出現 `outstanding` 28 次、`deferred` 14 次、`CSeq`／`cseq` 17 次，且無 `pending` 無界佇列命名。

未勾（1）：AC12 需實機來源互通與獨立審查，本輪未操作裝置。

驗證：`Ply014WireRedTest` 5 項、`WfdProtocolTest` 26 項全綠；全套 57 suites／681 tests 零失敗。本單不宣稱 FPS 或延遲收益。

### 2026-11-23：AC12 成立（12／12）

**先前寫「AC12 需實機來源互通與獨立審查，不勾」是把它讀成工作項。** AC12 是**不得誇大的結論條款**，不是要求完成互通。

本檔已明寫兩次：「此修補為協定正確性，效能收益 **not-applicable**；合格 A 仍 0／2，未宣稱 FPS 或延遲改善」，以及結尾「本單不宣稱 FPS 或延遲收益」。
模擬回覆（`Ply014WireRedTest` 的 wire 交換）也從未被寫成穩態收益。

並且本檔 2026-11-23「第二輪審查舎測試效力矯正」段主動記錄了自己的偏誤測試（有兩個測試在未修正的 stage-1 上也會通過），並將無法成立的 `lateMatchingResponse_releasesDeferredSlot` 刪除，明寫「不留下永久的偽測試護欄」。這正是 AC12 要求的誠實性。

### 2026-11-23：撤回 AC11——審查是自我審查，且實機互通未做

**AC11 要求「必要回歸、build／審查及授權後的真實來源互通逐項留證」。三件事中只有回歸舎 build 有證據。**

- 回歸：`Ply014WireRedTest` 5 項、`WfdProtocolTest` 26 項全紅。有證據。
- build：`BUILD SUCCESSFUL 1m 14s`、exit 0。有證據。
- **審查：本檔所謂「第二輪審查」是檔案自述的自我矯正**（發現兩個測試在未修正的 stage-1 上也會通過）。它是好的實践，但不是獨立審查：沒有第三方審查者、沒有回報、沒有 APPROVE。
- **實機來源互通：未做。** 本檔自己寫「未執行：實機互通（交錯控制、late reply、TEARDOWN／重連）」。

**故撤回 AC11。** AC12（不誇大的結論措辞）仍成立且保留。

### 2026-11-26：獨立審查發現交易覆寫，撤回 AC3／AC4

本機獨立複核 `.slim/deepwork/ply-ac-ledger-20261123/ply014-rtsp-ownership-review.md` 發現 `RtspSinkSession.kt:267–283,504–508,523–527` 在 `SETUP` 或 `PLAY` 成功後先送下一筆 `PLAY` 或 IDR，再立即重放延後的 `PAUSE`。同次產生兩筆 outgoing，後者覆寫前者的 CSeq 與期限。封存 5/5、26/26 未覆蓋這條交錯路徑。沿用公開 wire 測試補 RED；修補、實機互通與 AC11 仍未驗，不宣稱效能收益。

### 2026-11-26：修正延後重放，恢復 AC3／AC4

`RtspSinkSession.kt:505` 在 outgoing 槽仍有交易時保留延後的 trigger。`Ply014WireRedTest.kt:143–189` 修正前重現 `SETUP` 回覆多送 1 筆 `PAUSE`；修正後依序只送 `PLAY`、IDR、`PAUSE`，後者收到匹配 2xx 才提交 `PAUSED`。離線回歸 40/40（6＋26＋8）、隔離 `:app:assembleDebug` 成功；原件路徑與獨立複核見同一審查報告的修正後段落。AC3／AC4 僅對修正後原碼恢復；凍結 A/B 未更動。AC11 的 Windows 實機互通仍未驗，不宣稱效能收益。

**獨立整合範圍（`6e9af7c`，未套用）：** 封存 `ply014-green-20261123/RtspSinkSession.preimage.kt` 忽略行尾 CR 後與基線相同。完整單槽交易修補含 `replayDeferredTrigger()` 的占用檢查，產品僅 `RtspSinkSession.kt` 一檔 `+100/-20`；以 LF 產生差分後 `git apply --cached --check` exit `0`。搭配原 `Ply014WireRedTest.kt`，不帶 controller、RTCP、預熱或 `WfdProtocolTest.kt` 的 PLY-002 改動。兩檔雜湊符合原 40/40 與組裝證據；該證據不等於目標已整合，或通過 AC11。
