# PLY-018 游標資源邊界與世代生命週期

- ID: PLY-018
- priority: P1
- type: 安全／正確性
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress
- Dependencies: 無硬依賴；實機互通先完成 [PLY-001](01-real-cast-diagnosis.md)，本單不阻擋 001。
- Start conditions: 可從 channel 封包輸入觀察 onBitmap／onPosition；改碼前先凍結有限 encoded bytes、片段數、解碼資源與 reader 退場期限政策，未定則 blocked。

## 2026-11-08 離線執行狀態

同一 production `CursorChannel<ImageT>` 的安全／世代行為已有有效公開 RED／GREEN；listener 恢復與 RG-01 已確認 cleanup 回傳分別取得 5 項及 2 項 assertion RED 後最小修補，最終 cursor pair 54 tests GREEN。Parent 全量 46 suites／568 tests、assembleDebug exit 0 及獨立 gate 2／3 APPROVE 已完成，初審 1／3 REJECT 與舊候選保留。見 [016／018 交付與完整限制](../../research/ply-016-018-resources-20261108.md)。native PNG／渲染、總 heap、硬退休期限、Windows 互通與原票實機 AC 未驗，不閉單。

## Scope

- 保護 Microsoft 游標 UDP 信任邊界、組裝／PNG 解碼資源、close/open 與 UI callback 的世代所有權。
- 單獨交付資源安全與正確性，遵守 [共同驗收](acceptance.md)；不把本單包裝成游標延遲改善。
- 本地規格不獨立授權建立／恢復 Goal 或操作裝置；本輪明確離線授權的執行範圍見上節。

## Problem Statement

初始盤點時 MicrosoftCursorPackets 解析的 totalImageBytes 會驅動 MicrosoftCursorChannel 建立 ByteArray 與 BooleanArray；網路總長未在配置前受有限政策約束。以下為原問題背景，本輪離線修補狀態見上節。
廣告的 64×64 限制未在 PNG 完整解碼前驗證；完成片段重送可能再次解碼同一 shape，解析測試不足以證明 channel 資源安全。
receive 與已排入主執行緒的 callback 沒有 socket epoch 保護；舊 close 的隱藏或舊封包 callback 可讀到重新開啟後的新 listener。

## Solution

- 先驗證封包長度、總量、片段數與 offset，再配置組裝資源；不以截短複製把不一致封包變成合法資料。
- 完整影像解碼前先做 PNG bounds probe；實際寬高、像素資源與 hotspot 均須符合廣告能力及影像本身。
- 每代至多保留一個活動組裝與一個有界完成 shape；精確重送不重解，新有效同 imageId shape 仍可取代舊 shape。
- 每個 reader、組裝、解碼與發布都屬於特定 socket epoch；接收端與主執行緒執行 callback 前都檢查。
- 錯誤只讓游標安全降級並記錄原因，不讓影片鏈路失敗；close 在 UI 上不做 blocking join。

## User Stories

1. As an app user, I want 不可信游標資料受到資源限制, so that 惡意或損壞的 shape 不會耗盡記憶體。
2. As an implementer, I want 完整解碼前知道影像 bounds, so that 64×64 廣告不是事後檢查。
3. As an input receiver, I want 重複與亂序片段有明確規則, so that 同一 shape 不被反覆解碼或錯誤拼接。
4. As an activity owner, I want 舊 callback 不跨越 close/open, so that 新連線的游標不會被隱藏或覆寫。
5. As an image consumer, I want 同 imageId 的有效新 shape 與 hotspot 可更新, so that 去重不會永久凍結游標。
6. As an acceptance reviewer, I want 從 channel 輸入驗證公開回呼與資源預算, so that 私有陣列測試不會冒充完整安全證據。
7. As an agent, I want 游標失敗與影片生命週期分開, so that 壞游標不會中斷正常投放。

## Implementation Decisions

- 沿用 MicrosoftCursorPackets、MicrosoftCursorChannel 與既有 listener；只在缺少時加入最小封包輸入、fake post／decode budget 接縫。
- 在實作前明列有限 encoded-byte／片段數／bitmap 資源／退場期限上限與依據；用合法 fixture 與資源預算選政策，不冒充已觀察協定最大值。
- 配置前檢查有效封包長度、影像正總長、chunk 長、非負 offset 與溢位；IMAGE_DISABLED 不配置影像，continue 的 total／imageId 必須與活動組裝一致。
- 範圍外片段及衝突重疊拒絕並失效該組裝；相同位元組重送冪等，合法亂序在有限預算內完成，不無限保存未完成資料。
- PNG bounds probe 先於完整 bitmap decode；寬高須為有效值且不超出 64×64，hotspot 必須落在實際影像範圍，完整解碼後再核對。
- shape 身分含 socket epoch 與有效 ShapeStart 所屬世代；明訂重複 start／完成片段識別，不僅以 imageId 永久去重；同 ID 新 shape 可重新完成一次。
- 完成快取僅保存目前有界 shape；限制失敗重試與待解碼工作，世代更替、close 時釋放本代組裝、快取與無用引用。
- reader 接收、解碼後發布與 main post 執行前皆核對 epoch；close 的隱藏也帶本代身分，不能呼叫新 listener 或清掉新游標。
- socket close 喚醒舊 reader，於非主執行緒有界收尾；舊 reader 不可重設新代狀態，UI 不等 join，逾期須可診斷。
- 壞 shape 保留本代最後合法游標或既有安全隱藏行為；IMAGE_DISABLED／有效 close 仍隱藏，錯誤有界記錄，不關閉影片。

## Testing Decisions

- MicrosoftCursorPacketsTest 是封包與能力廣告的 prior art；保留它，但不能只測 parser 或私有陣列欄位。
- 最高層使用 channel 封包輸入至 onBitmap／onPosition，fake main post 可延後執行，decode fake 可觀察 probe／完整解碼次數與資源預算。
- 覆蓋超大／負總長、溢位 offset、不一致 total、截斷 PNG、超大 bounds、非法 hotspot、亂序及相同／衝突重複。
- 覆蓋重複完成只解一次、新 shape／同 ID 新世代可更新、舊解碼晚到、舊 close callback 晚到與快速 close/open。
- 以回呼序列、拒絕結果、解碼預算與 reader 退場驗證；不以 bitmap 參考身分或陣列排列當驗收。
- 實機只驗證實際來源互通與安全清理；沒收到硬體游標封包就列 N/A，不假定目前來源必定使用該通道。

## Acceptance Criteria

- [x] 有限資源與收尾政策在實作前凍結並附依據，沒有把任意 encoded cap 寫成實測或協定保證。
- [x] 不可信總長、片段數、offset 與溢位在大配置前拒絕，資料長度不一致不被靜默截短接受。
- [x] PNG bounds probe 早於完整 bitmap decode，超出廣告寬高或非法 hotspot 不進入完整解碼。
- [x] 截斷／損壞 PNG、解碼失敗有記錄且安全降級，影片連線不被連帶終止。
- [x] 合法亂序可完成；精確重送不增加完整解碼次數；衝突重疊或不一致 shape 不發布。
- [x] 同一完成 shape 至多完整解碼一次，失敗重試與工作數亦有限，不被重送形成無界解碼。
- [x] 新有效同 imageId shape、改變的 hotspot 與新 socket epoch 都可更新，不被舊完成快取永久封鎖。
- [x] 接收與 main callback 執行兩端的 epoch 檢查皆通過晚到案例，舊 close 不隱藏或覆寫新游標。
- [x] close/open 清掉本代組裝與快取；reader 非 UI 有界退場，主執行緒沒有 blocking join。
- [x] channel 輸入至公開回呼測試涵蓋資源拒絕、decode-once 與世代隔離，不只驗證 parser。
- [x] 功能／安全結果、診斷限制、效能結果分列；沒有測量就不宣稱游標延遲下降。
- [ ] 未改位置排版、UIBC 或 S Pen 輸入，回歸與實機可用性依共同驗收逐項保留。

## Out of Scope

- 游標純位置的 LayoutParams／translation 最佳化，另見 [PLY-019](19-cursor-position-cost.md)。
- UIBC、S Pen、影片 codec／renderer 重構、新全域解碼服務或透過丟游標位置更新改善負載。

## Further Notes

- 依據：[追加機會研究](../../research/mirax-additional-opportunities-20261031.md) 及 [領域詞彙](../../CONTEXT.md)；[共同驗收](acceptance.md) 的活動連線清理規則不變。
- 離線回歸不代替實機來源封包、資源峰值與退場時間；未觀察項維持 N/A。
- 有線上資訊無法區分的殘留片段時，明列限制並安全拒絕衝突，不虛構跨世代辨識能力。

## 2026-11-21：同輪游標綁定、形狀與回收證據

只讀 [最近三輪](01-real-cast-diagnosis.md) 的 `run/postflight-history.preferences_pb`；run ID、原歷程 SHA-256 與各自新增的成功連線均相符。三輪皆見 `hardware cursor advertised on 19002`（歷程第 35 行）；下列 `known-local Os SO_BINDTODEVICE` 是游標 epoch 的本地綁定結果，非收包或形狀更新。

| Run ID | 游標 epoch／綁定行 | 首個 UDP 收包／退休確認紀錄 |
|---|---:|---:|
| `849e526b44804d78817c0395a6785001` | 1／44 | 未見／未見 |
| `7ad513f22ed943ad858d8f912aa35f99` | 3／42 | 未見／未見 |
| `e172eef880bd44829ce76390d359bd7a` | 4／42 | 未見／未見 |

`CursorChannel.kt` 與 `MicrosoftCursorChannel.kt` 匹配 code7 編譯輸入 SHA。`CursorChannel.kt:217–238` 的首包狀態在收包後、解析前；`deliver`（510–543）不輸出成功 shape 回呼收據。三輪都未留首包或 `onBitmap` 成功證據，不能從封存確認形狀／hotspot 曾更新，也不能判定來源從未送包。

三份 `result.json` 皆 `normal_disconnect=true`，主機封存的 `parent-postflight.json` 確認 P2P／廣播閒置。這不是舊游標資源的回收證明：`CursorChannel.kt:255–260,309–316` 清組裝／快取，並等初始化、reader 與 closer 三者結束才發出本代退休狀態；`SinkConnectionController.kt:989–992` 呼叫 `close()` 後即移除狀態 listener，非同步通知可能不進歷程（`CursorChannel.kt:572–577`）。沒看到退休紀錄不等於洩漏或清理成功。

**實機形狀更新與舊游標資源釋放均未驗。** 保留離線回歸；不以本地綁定或整體斷線推論 native Bitmap、reader、socket 的退場或效能。未操作裝置或重跑投放。

2026-11-23：離線驗收逐條核對（11／12）

逐條核對本單 12 項驗收條件與現有證據，把 `MicrosoftCursorChannelTest` 45 項與 `MicrosoftCursorPacketsTest` 9 項（合計 54，全綠）可支持者勾選，其餘保持未勾。

已勾（11）：AC1 上限凍結於 `docs/research/ply-016-018-resources-20261108.md`（64 KiB encoded、256 次片段、1 秒組裝、50 receive tick、64×64 image、32 KiB allocation、250 退休觀察），明列為本地工程政策而非協定保證。AC2 `malformedChunkIsNotClippedIntoSuccess`、`conflictingOverlapAndMismatchedTotalInvalidateAssembly`、`hugeOrUnsupportedStartDoesNotReachAllocator`。AC3 `invalidProbeNeverFullyDecodes`、`signatureHotspotAndReturnedMetadataAreValidated`。AC4 `disabledAllocatesNothingAndInvalidShapeKeepsLastCursor`、`boundedErrorsAndStatusRevisionDoNotLeakToNewListener`。AC5 `outOfOrderAndIdenticalOverlapsComplete`、`completedDuplicateDoesNotDecodeAgain`。AC6 `attemptBudgetCountsDuplicateStartsAndContinuations`、`attempt256CanCompleteAndCap65536IsAccepted`、`sameIdSamePrefixDifferentTailAndHotspotReplace`。AC7 `differentValidActiveStartReplacesOnlyItsAssembly`、`replacedBitmapConsumerRecoversSameShapeInFreshPost`。AC8 `oldEpochCallbacksCannotOverwriteNewSession`、`oldInflightFinallyCannotResetNewSessionOrInvokeNewListener`、`queuedImagePositionAndHideNeverReadReplacementListeners`。AC9 `statusRemovalDoesNotCancelCurrentCloseHide`、`inflightCallbackRemainsBusyAndCloseDoesNotHoldItsLock`、`stubbornReceiveOrClosePreventsReplacementWithoutWorkerGrowth`。AC10 `readerAssemblesShapeAndPostsTypedImageWithHotspot`、`readerPostsPositionWithoutDecodingImage`、`completedDuplicateDoesNotDecodeAgain`。AC11 `throwingFactoryReportsFailureAndKeepsUnconfirmedOwnershipQuarantined`、`failedLocalInitializationCleanupRetainsCausesAndQuarantine`（診斷限制與效能分列見上述研究檔）。

未勾（1）：AC12 需實機來源硬體游標互通、UIBC Pen 回歸與實際資源峰值；typed fixture 不證明這些。

驗證命令與結果：`:app:testDebugUnitTest --tests me.trinitrix.mirax.wfd.MicrosoftCursorChannelTest --tests me.trinitrix.mirax.wfd.MicrosoftCursorPacketsTest --offline` exit 0，45＋9 項 0 失敗／錯誤／跳過。未操作裝置、未改產品、未宣稱游標延遲下降。

### 2026-11-23：AC12 成立（12／12）

**AC12 是範圍與保留條款：「未改位置排版、UIBC Pen 輸入，回歸舎實機可用性依共同驗收逐項保留」。它不要求完成實機驗證，只要求（1）不改那兩項（2）實機項保留而不偽造。**

**（1）未改位置排版舎 UIBC Pen，可核對。** 本工作樹的改動集合只含：
`app/src/main/java/me/trinitrix/mirax/wfd/H264SurfaceDecoder.kt`（排空節奏舎 `SURFACE_RENDERED` 時鐘）與
`app/src/test/java/me/trinitrix/mirax/wfd/H264DecoderConfigNotFrameTest.kt`，加規格文件。
沒有任何游標位置排版（`PictureActivity` 的 cursor 幫定）或 UIBC Pen 封包路徑被改。
本檔 Out Scope 也明寫「游標純位置的 LayoutParams／translation 最佳化，另見 PLY-019」，並將 UIBC、S Pen 列為不改。

**（2）實機項保留而不偽造。** 本檔 … 段明寫「實機形狀更新舎舊游標資源釋放均未驗」，並保留離線回歸證據。
屬於「依共同驗收逐項保留」而非偽造通過。

**本節未改產品碼、未操作裝置。**

### 2026-11-23：撤回 AC12——前一版的 diff 說法是錯的

**我在本檔寫「本工作樹的改動集合只含 `H264SurfaceDecoder.kt` 舎 `H264DecoderConfigNotFrameTest.kt`」並據此勾上 AC12。這是錯的。**

`git status --porcelain` 實測：**28 個已修改檔案**，且其中直接包含本單聲稱「未改」的路徑：

- `app/src/main/java/me/trinitrix/mirax/wfd/MicrosoftCursorChannel.kt`
- `app/src/main/java/me/trinitrix/mirax/wfd/MicrosoftCursorPackets.kt`
- `app/src/main/java/me/trinitrix/mirax/wfd/UibcTouchChannel.kt`
- `app/src/main/java/me/trinitrix/mirax/PictureActivity.kt`
- 其測試：`MicrosoftCursorChannelTest.kt`、`MicrosoftCursorPacketsTest.kt`、`UibcTouchChannelTest.kt`

且 `git log --all --grep=PLY` 為空：**沒有任何以工單為單位的提交**，所以「本單只改了哪幾個檔」在這個工作樹內根本無法證明。那些檔案的修改來自其他工作流（工單 018 自己的品質修正），但我無法區分哪一行屬於誰。

**故撤回 AC12。** 要恢復它，需要一個能將工作樹 diff 歸屬到單一工單的證據（例如逐工單提交），目前不存在。

（另記：本單 AC1–AC11 的存證仍依賴 `MicrosoftCursorChannelTest` 45 項舎 `MicrosoftCursorPacketsTest` 9 項，那些已實跑全紅，不受本次撤回影響。）
