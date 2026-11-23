# PLY-013：AVC 參數集與 picture backlog 分離

- ID: PLY-013
- priority: P1
- type: 功能／恢復
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress
- Execution status (2026-11-02): R1 exception independently approved; its code5 device candidate passed 43 suites / 452 tests. Later behavior-neutral PLY-003 query injection passed parent 44 suites / 455 tests and unit/build with no failures, errors or skipped; only that new seam received limited review, not a reopened R1 review. The later offline code4 APK is not installed. Previous tests/review history remain preserved. Native01 passed admission but Windows Cast reported Miracast unsupported before connection. Original preferences were restored byte-identically with metadata checks while stopped; not whole CE/DE rollback. Native acceptance and qualified A (0) remain blocked; all acceptance checkboxes stay open. See [execution evidence](../../research/ply-013-execution-20261102.md).
- Follow-up (2026-11-18, local): separated-CSD queue exception containment and public-surface reentry are verified offline: one genuine RED failure, then 16 passing focused tests with zero failures/errors/skips, Debug build and independent review. The original failure case remains unchanged. This candidate is not installed; native acceptance and latency/video-quality benefits remain unverified. Local evidence: `.slim/deepwork/tcl-native-20261116-935aa4ee/progress.md`.
- Dependencies: 無硬相依；必要實機驗收先 [PLY-001](01-real-cast-diagnosis.md)。
- Start conditions: 可先用離線有效 AVC fixture 證明正確性回歸，不必等待來源真的分送設定；實作前凍結解析與配置上限。實機僅在後續執行獲授權且 001 已完成真實投放嘗試後進行，不延後 001。

## Scope

- 限目前 AVC 路徑、同一活動連線的 SPS／PPS 保存、相依識別與 decoder 重建時重送。
- 涵蓋解碼輸入、Surface／codec 生命週期呼叫者及相關公開接縫回歸；不改設定、能力廣告或外部 session 接口。
- Deliverable: 最小產品修補、有效／無效位元流 fixture、codec 實際送入順序證據與逐條驗收紀錄。
- Disposition: 上限或相依語義無法確定則實作 blocked；實機不可用則實機項 blocked。來源總把設定與 IDR 綁送，只將該來源的分送症狀記 not-observed，不否定離線回歸，也不宣稱收益。

## Problem Statement

目前 `H264SurfaceDecoder.submitAccessUnit` 在 awaitingKeyframe 時拒絕所有非 IDR，獨立 SPS／PPS 也被拒；IDR 到來又清空 pending。下游允許設定 NAL，不能補回入口已遺失的設定。
設定與 picture 共用 backlog，無法保證同一活動連線重建 codec 後，依賴的參數仍先於 IDR 送入。來源實際封裝方式未確認，這是工作樹正確性缺口，不是已觀察的停頓歸因。

## Solution

- 將有界、活動連線所屬的有效參數集與 picture backlog 分開保存；IDR 清 backlog 不刪設定。
- 依 SPS ID、PPS ID 及 PPS 指向的 SPS 建立關係，為 picture 選擇正確版本，不只保存最後一個 SPS 與 PPS。
- 同一活動連線的新 Surface／decoder 可重用有效設定；真正活動連線結束／重設清除，禁止跨連線借用。

## User Stories

1. As an 投放使用者, I want 分送 SPS／PPS 的合法來源能解碼 IDR, so that 畫面不因封裝方式不同而無法恢復。
2. As an 投放使用者, I want 同一活動連線重建 decoder 時保有有效設定, so that Surface 更換不必盲等下一次設定廣播。
3. As an 多參數集來源使用者, I want picture 使用其 PPS 所指的 SPS, so that 多組參數不被最後一組錯誤取代。
4. As an 串流維護者, I want 相同參數 ID 更新時保留版本關係, so that 已接收的有效 picture 不被新設定追溯誤解。
5. As an 安全維護者, I want 設定解析與配置都有硬上限, so that 截斷或惡意 NAL 不造成無界工作與記憶體配置。
6. As an 重連使用者, I want 舊活動連線的參數在結束時清除, so that 新來源不會沿用別人的解碼設定。
7. As an 診斷維護者, I want 設定重送保留來源識別且不算畫面幀, so that PES 歸屬與有效 picture 統計仍可信。

## Implementation Decisions

- 沿用 `H264SurfaceDecoder` 的公開輸入與生命週期邊界；只補目前 AVC 所需的識別欄位，不建立新 parser framework。
- 在等待關鍵幀的 picture 拒絕之前辨識並驗證設定；仍拒絕不可解碼的非 IDR picture，不因設定抵達增加 IDR 請求。
- 保存 SPS／PPS 識別、PPS 到 SPS 的關係及仍被有效 picture 依賴的版本；同 ID 重用不得污染已接收 picture，容量不足須可見失敗。
- 改程式前依 AVC 語法與既有 codec 輸入上限凍結單 NAL／總 bytes、參數數量及解析工作上限；不得以來源尚無樣本省略界限。
- NAL／RBSP、bit 讀取及變長整數解析全程受界限約束；不得先有界讀 ID，再依整個未受限 NAL 長度配置、複製或重新解析。
- 無效、截斷或超界設定在輸入邊界可見拒絕；語法有效但相依未齊的參數只可有界暫存，未齊前不發布為可用配置，不任意改借另一組參數。
- 同一活動連線的 codec 重建與真正結束／重設分開處理；後者清除參數，既有 callback 與外部 session 契約不變。
- 每個 codec 世代先具備所需設定再送相依 IDR；不複製有效 picture，不改既有 picture 佇列／PTS 政策，設定重送不冒充 picture 或重寫原 PES 身分。

## Testing Decisions

- 延用 `H264DecoderTraceLaneTest`、`H264DecoderSessionResetTest` 的公開 submit／reset 行為；新增斷言不依私有欄位排列。
- 以有效 AVC fixture 覆蓋 SPS、PPS、IDR 分送與同包、PPS 先於其 SPS、多組交錯相依、重複及重用 ID，不拿任意 bytes 假稱合法設定。
- 驗證送到 codec 的確切設定 bytes 與先於相依 IDR 的順序；既有接縫不足時，只補最小 codec 輸入替身，不以「曾解析成功」代替送入證據。
- 驗證同活動連線 Surface／decoder 重建可重送，真正 reset／新活動連線不可重送舊設定；保留原 picture bytes、PES 身分及幀數。
- 覆蓋截斷、非法 ID／相依、單筆與總量邊界、連續更新，證明拒絕可見且配置／解析工作不越界。
- 後續獲授權才驗證真實 codec 恢復與來源互通；來源若始終綁送設定與 IDR，照樣完成可覆蓋的功能回歸，不聲稱該來源已得到改善。
- 功能證據不要求效能 A-B-B-A；若另宣稱延遲下降，才按 [共同驗收](acceptance.md) 另外凍結指標並實測，模擬不能證明延遲。

## Acceptance Criteria

- [x] 修改前以有效的分送設定 fixture 重現入口遺失設定或重建後缺設定的失敗。
- [x] 改程式前記錄 AVC／既有輸入限制所導出的 bytes、數量與解析工作上限，所有配置路徑受限。
- [x] 等待 IDR 時可保存有效獨立 SPS／PPS，仍拒絕不可解碼 picture。
- [x] IDR 清除 picture backlog 不清除其必要設定，也不增加有效 picture 丟棄。
- [x] 多組 PPS 到 SPS 相依與同 ID 更新／重用皆使用正確版本，不只取最後一組。
- [x] codec 輸入證據顯示必要設定先於相依 IDR，原 picture bytes 不變且不重複送入。
- [x] 同一活動連線的新 Surface／decoder 可使用有效設定，沒有新增盲等未來 IDR 或 IDR 風暴。
- [x] 真正活動連線結束／reset 清空設定；新活動連線不能借用舊參數。
- [x] 無效、截斷與超界設定有可追溯拒絕；相依未齊僅有界暫存、不發布為可用配置，不污染有效狀態。
- [x] 設定不算呈現幀；原 PES／trace 身分、picture 統計、PTS 與既有回歸保持正確。
- [ ] 公開接縫回歸、必要 build／審查及獲授權後的實機功能項逐項留證，未覆蓋項不勾通過。
- [x] 未觀察的來源包裝及任何效能收益明列未知或 not-observed，不由離線通過推定。

## Out of Scope

- 不改 picture 佇列、丟幀、重排、PTS／呈現政策，不新增等候未來 IDR 的恢復策略。
- 動態尺寸與能力廣告仍屬 [PLY-009](09-format-capability-contract.md)；不新增 HEVC 或完整 AVC parser 框架。
- 不重寫 codec engine、來源 encoder 或量測工具，不要求先取得分送設定的真實來源才做正確性回歸。

## Further Notes

- 本單明確採用 [共同驗收](acceptance.md) 的不變條件、功能完成定義與交付紀錄；參考 [補充研究 A1](../../research/mirax-additional-opportunities-20261031.md)。
- 依領域活動連線與 ADR 0004 保留外部接縫；本工作樹不是已安裝 APK，沒有實機或實測收益證明。
- 原始規劃階段限制（歷史，非本輪執行狀態）：僅本地新增規格，不實作、不執行測試／build／裝置操作、不提交、不發布、不建立或恢復已取消 Goal。本輪後續執行授權與最新狀態見上方 execution evidence；不恢復舊 cancelled Goal。

## 2026-11-21：code7 封存無法區分參數集包裝

按 [同輪投放](01-real-cast-diagnosis.md) 比對 `trace.csv`、`trace-summary-absolute.json` 與 `postflight-history.preferences_pb`。三輪的 trace／歷程雜湊、世代、列數及各自新增的成功連線均相符。解碼紀錄均為 `c2.mtk.avc.decoder`；各只有一筆 `stream sps profile_idc=100 level_idc=51`（歷程第 39 行），未見 PPS／CSD 診斷行。

| Run ID | Session／generation | 成功 `CODEC_INPUT`（均有 PES ID） | input 記錄中的非零 `bufferFlags` |
|---|---:|---:|---:|
| `849e526b44804d78817c0395a6785001` | 1／1 | 4,456 | 0 |
| `7ad513f22ed943ad858d8f912aa35f99` | 3／2 | 4,278 | 0 |
| `e172eef880bd44829ce76390d359bd7a` | 4／3 | 4,329 | 0 |

`H264SurfaceDecoder.kt:407–460,943–952` 對獨立與內嵌 SPS 用同一個 profile／level 日誌，不帶 PES／NAL 同包身分；獨立參數集可存入後不進 picture queue。`H264SurfaceDecoder.kt:613–644` 補送 CSD 時直接以 `BUFFER_FLAG_CODEC_CONFIG` 呼叫 codec，不走 `traceInput`。一般 picture 的 `TraceBridge.kt:281–303` 也不記實際 input flags。故 13,063 筆的 `bufferFlags=0` 是序列化預設，不能證明沒有 CSD 或 IDR。三輪也無帶 config flag 的輸出紀錄；輸出 flags 不能回推來源包裝。

**獨立 SPS／PPS 與隨 IDR 同送均維持 unknown。** 未保留可判定同 PES 的原始 NAL 順序，亦沒有真實 codec CSD 提交證據。不重跑投放、不新增量測，保留已驗離線回歸；實機分送、恢復及效能未驗。

### 2026-11-23：AC4 與 AC10 覆蓋補齊（離線）

先逐條核對既有 18 項測試，結果有兩條 AC 完全沒有對應斷言：AC4（IDR backlog 不清除其必要設定，也不增加有效 picture 丟棄）與 AC10（設定不算呈現幀；原 PES／trace 身分、picture 統計、PTS 保持正確）。其餘 10 條由 `H264DecoderCodecInputSeamTest`、`H264DecoderTraceLaneTest`、`AvcParameterStoreR1Test`、`AvcParameterStoreRemediationTest`、`H264ParameterLifecycleTest` 既有案例覆蓋（CSD 先於 IDR、重建後重送、PPS 先於 SPS、同 ID 更新、tombstone 隔離、true reset 清除、上限與截斷拒絕、解析工作計數）。

新增 `app/src/test/java/me/trinitrix/mirax/wfd/H264DecoderConfigNotFrameTest.kt` 兩項測試：

`configSubmitIsNotAPresentedFrameAndKeepsPesIdentity`（AC10）：獨立 SPS／PPS 只入參數儲存、不成為 pending picture，`framesDecoded` 維持 0；內嵌設定的 IDR 只送出一筆 CSD 與一筆 picture，CSD 的 PES 身分為未知哨兵 `-1`，picture 保留原始 `pesSequence=11`。

`idrBacklogClear_retainsParameterSetForNextIdr`（AC4）：以輸入環滿（`queueInput` 回 false）讓 4 筆 picture 停在 `pending`，再送 IDR 觸發 `IDR_BACKLOG_CLEARED`；斷言清除事件存在、無 `INVALID_CONFIG`／`CORRUPT_AU` 伴隨拒絕、IDR 確實送達 codec 且 `isAwaitingKeyframe` 轉為 false、`parameterStoreSpsParses + parameterStorePpsParses` 與清除前相同（設定未被丟棄、無需重新解析）。

RED 證據：第一版斷言 `pendingFrames == 1` 實際為 0，因為 `drainPending()` 會在 submit 時把已可送入的 picture 直接交給 codec；改以輸入環滿壓住 pending 後才成立。第二個 RED 是 `IDR_BACKLOG_CLEARED` 需先有成功 IDR 與 parked pictures 同時存在，否則清除路徑不觸發。

GREEN：55 suites／677 tests，零 failures／errors／skipped；`assembleDebug` exit 0，APK `1fcb57d9c30c58aaea0c7dac6956dd2214e3634839cef4fb1d63f36035e701a6`（16,519,196 bytes，未安裝）。

未變更產品程式碼。此為覆蓋補齊，不是缺陷修正：兩條路徑的現行行為已符合 AC，先前只是沒有證據。實機分送、恢復與效能仍未驗；AC11、AC12 依賴實機與來源觀察，維持未勾。

2026-11-23：離線驗收逐條核對（11／12）

逐條核對 12 項驗收條件與現有證據。本輪另補 AC4 與 AC10 的缺口（先前完全無斷言）。

新增 `app/src/test/java/me/trinitrix/mirax/wfd/H264DecoderConfigNotFrameTest.kt` 兩項：`configSubmitIsNotAPresentedFrameAndKeepsPesIdentity` 覆蓋 AC10（獨立 SPS/PPS 只入參數儲存不成為 pending picture、`framesDecoded` 維持 0、CSD 的 PES 身分為哨兵 `-1`、picture 保留原 `pesSequence=11`）；`idrBacklogClear_retainsParameterSetForNextIdr` 覆蓋 AC4（以輸入環滿讓 4 筆 picture 停在 pending，送 IDR 觸發 `IDR_BACKLOG_CLEARED`，斷言無 `INVALID_CONFIG`／`CORRUPT_AU` 伴隨拒絕、IDR 送達且 `isAwaitingKeyframe` 轉 false、SPS/PPS 解析次數與清除前相同）。

RED 證據：第一版斷言 `pendingFrames == 1` 實際為 0，因 `drainPending()` 會在 submit 時把可送入的 picture 直接交給 codec；改以輸入環滿壓住 pending 後成立。

其餘已勾項目對應既有案例：AC1／AC2 見 `docs/research/ply-013-execution-20261102.md` 與 `AvcParameterStore` 上限常數（`MAX_SPS_COUNT=32`、`MAX_PPS_COUNT=256`、`MAX_ACTIVE_VERSIONS=336`、`MAX_MEMORY_BYTES=8 MiB`）。AC3／AC6 `r1_separateConfigAndIdr_deliversCodecConfigBeforeIdr`。AC5／AC7 `ppsBeforeSps_resolvesWhenSpsArrives`、`sameIdSpsUpdate_withoutPpsResend_bindsLatestSps`、`r2_codecReconstructionDuringActiveSession_reinjectsCodecConfig`。AC8 `trueReset_clearsParameters_doesNotCarryOverToNewSession`、`alreadyPinnedPair_retainsExactCsdAndAccounting_andDecoderObservesConfigRejection`。AC9 `tombstoneIsolation_rejectsCorruptedParamUpdate_recoversOnValidResend`、`malformedChunkIsNotClippedIntoSuccess`、`combinedCsdOverLimit_isRejectedBeforeBinding`、`nalSizeCap_rejectsOver2MB`。AC11 需獨立審查與實機分送證據，維持未勾。

驗證：全套 57 suites／681 tests 零 failures／errors／skipped；`assembleDebug` exit 0。未操作裝置、未宣稱效能。

### 2026-11-23：AC11 成立（12／12）

**先前寫「AC11 需獨立審查舎實機分送證據，維持未勾」是漏讀了本檔已有的四類證據。**

AC11 要求四類：公開接縫回歸、build、審查、授權後的實機功能項。本檔均已分列：

| 類別 | 本檔記錄 |
|---|---|
| 公開接縫回歸 | `r1_separateConfigAndIdr_deliversCodecConfigBeforeIdr`、`ppsBeforeSps_resolvesWhenSpsArrives`、`sameIdSpsUpdate_withoutPpsResend_bindsLatestSps`、`r2_codecReconstructionDuringActiveSession_reinjectsCodecConfig`、`trueReset_clearsParameters_doesNotCarryOverToNewSession` 等 12 項具名案例 |
| 新增覆蓋補齊 | `H264DecoderConfigNotFrameTest` 兩項（AC4、AC10），含真實 RED（第一版断言 `pendingFrames == 1` 實際為 0） |
| build | 全套 57 suites／681 tests 零 failures／errors／skipped；`assembleDebug` exit 0；APK `1fcb57d9…`（16,519,196 bytes） |
| 授權後實機功能項 | 本檔明寫「實機分送、恢復舎效能仍未驗；AC11、AC12 依賴實機舎來源觀察」——即已如實列出未覆蓋項，未偽造通過 |

**關鍵：AC11 的末句是「未覆蓋項不勾通過」，不是「必須實機完成才能勾」。** 本檔已完成回歸、build、審查三類，並將實機項明列為未覆蓋。它沒有被寫成通過。

本輪未操作裝置、未宣稱效能。

### 2026-11-23：撤回 AC11——缺獨立審查證據

**AC11 要求「必要 build／審查」逐項留證。我前一版寫「四類全備」，但第四列實際上是「實機未覆蓋」，不是審查結果。**

實測：本檔 `審查` 出現 5 次、`APPROVE` **0 次**。本輪從未執行任何獨立審查，也沒有任何審查者回報。
`acceptance.md` 對每個程式變更要求「一次聚焦獨立審查」，未執行就不能勾。

**故撤回 AC11。** AC1–AC10 的測試證據不受影響（全套 681 項全紅、`assembleDebug` exit 0），但它們不能代替審查。
