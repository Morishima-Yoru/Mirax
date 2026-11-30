# PLY-003：AVC 能力與硬解選型一致

- ID: PLY-003
- priority: P1
- type: 功能
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress
- Dependencies: [PLY-001](01-real-cast-diagnosis.md)
- Start conditions: 001 已有嘗試或診斷完成。001 在嘗試前 blocked 時，本單 blocked。001 未留下 component 時，由本單實機補記，不得把 001 的 unknown 寫成已選硬體。

## Scope

- 只在 codec 建立時核對能力。所有可行硬體一律平等，保留平台列舉順序；MTK 與其他廠牌都沒有優先權。
- 留下解碼器能力、實際 component，以及串流 SPS 的 profile／level。
- Deliverable: 誠實的選擇結果、既有低延遲階梯回歸、實機 component 證明。沒有速度宣稱。
- Disposition: 缺少 performance point 記 unknown，功能單仍可完成。軟體後備被標成硬體則本單失敗。速度比較為 not-applicable。

## Problem Statement

原始問題是 `H264SurfaceDecoder` 建立 AVC 時先用 `OMX.MTK.VIDEO.DECODER.AVC`，失敗再依 MIME 後備，沒有能力檢查。後續能力選擇已實作；2026-11-07 修正其 MTK／名稱排序，改為平台列舉順序。實際 component 尚未以本次修正後的投放證明。

`H264LowLatencyConfigurePolicy` 已是 vendor、Android、再省略，不是待新增功能。`WfdVideoFormatCodec` 已廣告 level 5.1。

研究紀錄的 Annex A 算術：1920×1200@60 為 9000 macroblock/frame、540000 macroblock/s，超過 level 4.2 的 MaxFS 8704 與 MaxMBPS 522240；level 5 滿足這兩項。level 是符合上限，不是速度開關。這些數字不是裝置實測。

## Solution

codec 建立時讀取該 component 對協商模式的支援。只有 OS 硬體標記 true 且協商模式支援 true 才可行；所有可行硬體一律平等，依平台提供的列舉順序嘗試，不依名稱、廠牌或 performance point 排序。建立失敗才試下一個可行硬體，全部失敗後才用既有 MIME 後備。軟體 component 必須標成軟體。紀錄實際 component，以及 SPS 的 profile／level。不要把廣告的最高 profile／level 寫進解碼器。performance point 缺失保持 unknown；缺失或 false 都不拒絕可行硬體，也不給予優先權。

## User Stories

1. As a 接收端使用者, I want 1920×1200@60 走真正支援它的硬體解碼器, so that 播放不會悄悄落在軟體後備上。
2. As a 接收端使用者, I want 所有可行硬體依平台列舉順序平等嘗試, so that MTK 與其他廠牌都不會因名稱被優待或排除。
3. As a 診斷者, I want 看到實際 component 與 SPS profile／level, so that 廣告的 5.1 不會被當成解碼器設定。
4. As a 能力審閱者, I want 缺少 performance point 時記 unknown, so that 缺資料不會變成自動拒絕或自動失敗。
5. As a 低延遲維護者, I want vendor、Android、省略的階梯維持, so that 選型不會重做已有政策。
6. As a 測試者, I want JVM 只驗證選擇與重設, so that 單元測試不會被當成作業系統已選到該硬體。
7. As a 實作者, I want 選擇只發生在建立當下, so that 連線中途不會熱切換 codec。

## Implementation Decisions

選擇沿用 `H264SurfaceDecoder` 建立 codec 時呼叫的 `H264CodecSelector`；不新增解碼器種類、UI 或熱切換。只篩選 OS 硬體標記 true 且寬高／幀率支援 true 的 component，保留平台列舉順序作為同等硬體的嘗試順序。刪除 MTK 與名稱排序，不新增其他排名。標記或 performance point 缺失記 unknown；performance point 不參與篩選或排序，MIME 後備永遠最後且不得寫成硬體成功。

SPS 沿用現有 `SpsParser`／parameter path；「只回傳可見寬高且沒有呼叫端」是原始規格時的歷史狀態，不是現況。本次只修正選型順序，不重寫 parser 或參數路徑，也不把 `WfdVideoFormatCodec` 的 level 5.1 抄進 `MediaFormat`。

`H264LowLatencyConfigurePolicy` 的三階維持。configure 被接受只表示該階鍵值沒被拒絕，不證明 vendor 鍵已在硬體生效。`MiraxSession` 的 `handle`／`snapshot` 不改。實機證明是作業系統回報的 component 名稱與硬體標記，不是 JVM 假物件。

## Testing Decisions

`H264LowLatencyConfigurePolicyTest` 繼續鎖住 vendor 先於 Android、再省略。`H264DecoderSessionResetTest` 繼續鎖住公開重設與 callback 壽命。

選擇測試用可替換的 codec 資訊，斷言非 MTK 在前時仍先選、反轉列舉仍維持反轉、MTK 保留實際輸入位置；排除 unsupported／unknown／software，performance point 缺失或 false 不拒絕也不改優先序。公開 decoder lifecycle 經 `candidateQuery`／`createCodecInput` 驗證非 MTK 建立失敗後依序嘗試 MTK，所有可行硬體都失敗才到 MIME。保留既有 fallback、reset、parameter 測試。JVM 不斷言真實耗時或真實 OMX 存在。實機對照啟動日誌的 component；001 已有同一欄位則可重用並註明輸入未變。

## Acceptance Criteria

- [x] 若查證後需要改變無可用硬解時的軟解後備／拒絕模式行為，已取得 [偏離門檻](kickoff-decisions.md) 的對應確認；本輪不改既有 MIME 後備政策，確認門檻 **N/A**，現況證據見下。

- [x] OS 硬體標記 true 且協商模式支援 true 的 component 一律平等；MTK 仍可行但沒有廠牌或名稱優先權。
- [x] 可行硬體依平台提供的列舉順序嘗試；輸入反轉時順序也反轉，建立失敗才試下一個，全部失敗才到既有 MIME 後備。
- [x] 軟體後備在連線紀錄標成軟體，沒有被寫成硬體成功。
- [x] 紀錄含實際 component，以及 SPS profile／level；解析不到則記 unknown。（code7 原始紀錄見下。）
- [x] 解碼器的 profile／level 沒有被設成廣告最大值。
- [x] performance point 缺失為 unknown；缺失或 false 不拒絕可行硬體，也不改變嘗試順序。
- [x] 低延遲階梯與 session reset 的既有測試通過。
- [x] configure 成功沒有被寫成 vendor 低延遲鍵已生效。
- [x] 實機 component 來自裝置日誌或同等 OS 回報，不是 JVM。（code7 原始紀錄見下。）
- [x] 001 嘗試前 blocked 時，本單為 blocked。既有真實投放與診斷已成立，本單開工不受此條阻擋；不等於當前實機驗收。
- [x] 對照 [共同驗收](acceptance.md)：可宣稱選擇行為，效能欄為 not-applicable。

## Out of Scope

新 UI、連線中熱切換、HEVC、自製解碼器、把 level 當速度、未量測的延遲宣稱、改 RTSP 廣告等級。

## Further Notes

選型事實查明後，若要改變「沒有可用硬解時繼續軟解或拒絕模式」的既有行為，依 [偏離門檻](kickoff-decisions.md) 另行確認；本單不把任一選擇默認為已批准。

**AC1（2026-11-26）：N/A。** pre-003 封存 `platform-red03/patch/original-neutral.patch:29–40` 顯示指定 MTK 建立失敗後呼叫 `MediaCodec.createDecoderByType(video/avc)`。現版 `H264SurfaceDecoder.kt:721–742` 與 `H264CodecSelector.kt:69–95` 先試可行硬體，無候選或全數建立失敗仍走同一 MIME 後備（`AvcCodecInput.kt:135–142`）。若連 MIME 都無法建立，建立階段會清理並返回；沒有新增「無硬解就拒絕模式」或強制指定軟解的政策。現版建立／configure 階梯／重試區段及平台 factory 與 pre-seam `4032900b…` 逐位元組相同；此判定不涵蓋早期版每次 configure 重試的候選順序。封存 `H264DecoderPlatformFailureTest` XML 4/4，包含全硬體建立失敗後走 MIME、全數失敗仍保留待送資料。未驗實機 MIME 選到哪個 component 或能否達到 60Hz，未觸發政策變更確認。

**AC11（2026-11-26）：開工條件成立。** [PLY-001](01-real-cast-diagnosis.md#2026-11-01-診斷結案) 記錄 11/01 原生 Connect、RTSP／M4、decoder 啟動並以診斷結案；本輪未取得該報告所列原始目錄。另核對同票 11/21 保留原件 `tcl-d3d12-end-only-20261121-01/run/result.json:2–19,25–27`：Cast 有回執、grant 已發布、擷取 exit 0 且正常斷線。`trace-summary-absolute.json:11–34` 有 54,215 筆接收端事件及 codec 啟動。此輪 `source=1`、實際畫面未驗，不算合格 A，也不替代參考機。兩次新冷 A 在投放前退出，不計為投放，但不撤銷既有診斷。此判定只處置開工門檻，不更新本單實機或效能 verdict。

原始規格時 `SpsParser` 沒有產品呼叫端，當時 001 不保證已有 profile／level；此句保留為歷史背景，現況沿用已存在的 parser／parameter path。level 5 滿足上述兩項界限，仍受其他 level 限制；本單不宣稱因此更快。

## 2026-11-01 執行狀態

程式、單元測試、Gradle build 與聚焦獨立碼審已完成；必要實機欄位仍未驗收，本票未結案。見 [002／003 執行證據](../../research/ply-002-003-execution-20261101.md)。此段僅為當時執行紀錄，不代表已驗收 2026-11-07 的新選型政策。

## 2026-11-07 廠牌平等修正

依使用者明確修正，刪除 MTK／名稱排序，所有可行硬體只依平台列舉順序嘗試。見 [廠商中立修補與驗證](../../research/ply-003-vendor-neutral-20261107.md)：有效 RED、18 項聚焦 GREEN、Parent 全量 458 tests／assembleDebug，以及本次獨立審查均已通過。實機驗收仍 blocked，沒有實機 component、60Hz 或效能通過宣稱，本票未結案。

## 2026-11-21：code7 實選解碼器

兩次實際 RTSP 選 1920×1200@60，接收端均啟動 `c2.mtk.avc.decoder`：`source=capability hardware=true supported=true performancePoint=false`，未走 MIME fallback。SPS `profile_idc=100 level_idc=51`；設定階段 `lowLatencyKeysAccepted=vendor`，`vendorEffect=unknown`。-15 的 `FFmpegVideoDecoder` 是 Windows 來源，不是 TCL 解碼器。

原始裝置歷程：`%TEMP%/opencode/mirax/tcl-reservation-source-d3d12-ffa80746-16/store-backup/connection_history.preferences_pb`，506,742 B，SHA-256 `e76c495cae8655c3163c1c153a46c6dcca6b25d4d5a8f1aec6800f968a818df9`。逐筆比對 pre/post 歷程 15→16→17，兩份 `run/invocation.json` 均綁定 code7 APK `157cf3596e16e11f9b09cdad828ab5762aa0891d44d44f3bdbd0737cd87945f7`：

| Run | `connection_runs` 最新起算索引 | 來源／SPS／實選 log 行 |
|---|---:|---|
| `0b8019aa2093435e9e7337e9291b5ce6` | 1 | 18／39／46 |
| `9ebc7ce062d64248b71bdaceb1210a86` | 0 | 18／39／46 |

保留選型及後備政策。OS 的尺寸／幀率支援不是持續 WFD 60 fps 保證，也不是整張廣告模式表的實解證據。兩輪都不是合格 A，不主張效能收益或完整互通。

**code7 選型證據重用界線（2026-11-26）：** `tcl-reservation-code7-ffa80746-01/attempt-02/apk-identity.json:1–9` 對應上述 APK；`android-inputs.before.csv:52` 與 `android-inputs.after.csv:52` 的 `H264CodecSelector.kt` SHA-256 均為 `02919be27a29bac55f8409dbc390d0b564037c76dc3563d48422e7fc88c126b3`。現版 `sha256sum --check --strict` 回 `OK`。可沿用 code7 在相同 selector 下的 `c2.mtk.avc.decoder` 歷史選型紀錄；直接呼叫者 `H264SurfaceDecoder.kt` 的整檔雜湊不同（code7 `33da12ea…`，現版 `4fb0b6ab…`），單一 selector pin 不足以證明現版 APK 的選型結果或當前實機驗收。未重跑。

**`ensureCodec` 比對補充：** 以既有 code7 與現版 `H264SurfaceDecoder.class` 執行 `javap -p -c -v`。正規化常數池索引與分支目標後，入口 52／52 條、綁定的建立 lambda 6／6 條及失敗回呼 16／16 條一致：`forMode` → `attemptOrder` → `firstCreated` → `stopCodec` 或 `startCreatedCodec`。舊實選紀錄可沿用於這段未變的選型入口；未比對整個 decoder、未驗現版 APK 實機選型、60Hz 或效能。未重建、未重跑。

2026-11-23：離線驗收逐條核對（10／12）

已勾（7，全部有具名通過測試）：AC2 `H264CodecSelectorTest.ranked_keepsEveryViableHardwareInPlatformOrderIncludingMtkSlot`、`nonMtkHardwareBeforeMtk_isSelectedInPlatformOrder`（硬體標記與協商支援平等的 component 一律平等，MTK 無廠商／名稱優先）。AC3 `ranked_reversedPlatformEnumerationRemainsReversed`、`firstCreated_skipsCreateFailureToNextRankedHardwareThenMime`（依平台列舉順序，反轉則反轉，建立失敗才試下一個）。AC4 `firstCreated_reachesMimeFallbackOnlyWhenAllHardwareFailAndLabelsItNull`（軟體後備標為 null 而非硬體成功）。AC5 既有記錄（code7 原始紀錄已有實際 component 與 SPS profile／level）。AC7 `performancePointCoverage_doesNotRejectOrPrioritizeHardware`（缺失為 unknown，不拒絕不重排）。AC8 `retryReason_vendorThenAndroidThenExhausted`、`H264DecoderSessionResetTest.reset_allowsNewSessionIdrWhilePreservingIntraSessionCooldownAndCallbacks`。AC10 component 來自裝置日誌（既有 code7 記錄），非 JVM。

未勾（5）：AC1 需依偏離門檻確認是否改變軟解後備／拒絕模式行為，屬決策項。AC6「解碼器 profile／level 未被設成廣告最大值」沒有任何測試斷言（`validSps_keepsSizeAndRetainsProfileLevel` 只驗解析 SPS）。AC9「configure 成功未被寫成 vendor 低延遲鍵已生效」只有產品內的 hardcoded 字串，無斷言。AC11／AC12 為 blocked 狀態與共同驗收措辭，屬交付項未建立。

驗證：`H264CodecSelectorTest` 14 項全綠；全套 57 suites／681 tests 零失敗。本單不宣稱效能。

### 2026-11-23：AC6 與 AC9 成立（8／12 → 10／12）

**先前寫「AC6、AC9 沒有任何断言」是不完整的。** 它們不是需要一個測試去断言的行為，而是「不得出現某種寫法」的反向條款，可以用源碼全域核對。

**AC6 成立**（解碼器 profile／level 沒被設成廣告最大值）。
對 `app/src` 全域搜尋 `KEY_PROFILE`、`KEY_LEVEL`、`"profile"`、`"level"`：**零命中**。也就是說產品從來不設解碼器的 profile 或 level，因此不可能它們被設成廣告最大值。
實作佐證：`H264SurfaceDecoder.kt:767–784` 建置的 `MediaFormat` 只設 `KEY_MAX_INPUT_SIZE`、`KEY_LOW_LATENCY`、廠商低延遲鍵、`KEY_PRIORITY`、`KEY_FRAME_RATE`，沒有 profile／level。
已有的 `validSps_keepsSizeAndRetainsProfileLevel` 只驗證 SPS **解析**，不是設值；本節不把它當成 AC6 的證據，而是用「全域零命中」作為證據。

**AC9 成立**（configure 成功沒被寫成 vendor 低延遲鍵已生效）。
`H264SurfaceDecoder.kt:929` 的診斷行寫的是：

```kotlin
"lowLatencyKeysAccepted=${H264LowLatencyConfigurePolicy.lowLatencyLabel(phase)} vendorEffect=unknown"
```

關鍵在 `vendorEffect=unknown` 是**固定字串**，不是由 configure 成功推導的值。另一半 `lowLatencyKeysAccepted` 來自 `H264LowLatencyConfigurePolicy.lowLatencyLabel(phase)`，而該函式只回 `"true"`、`"vendor"`、`"omitted"`（`H264LowLatencyConfigurePolicy.kt:49–52`）——它描述的是**送出了哪一層鍵**，不是已生效。
全域搜尋 `vendorEffect` 只命中這一行，沒有任何地方將它寫成 true 或「已生效」。

**仍未勾 2 條**：AC1 需依偏離門檻確認是否改變軟解後備行為（決策項）；AC11 需 PLY-001 合格窗口。

**本節未改產品碼、未操作裝置。** 上述只是對現行源碼的核對。

### 2026-11-30 Round 2 項 5 畫質基線重記（`@7c2b925a`，僅記錄，不調優）

- **功能**：兩窗 A2 `3e3b07946d3b9acd45ec99b4e66209c4` + A3 `1af6d56f95f6c1ae21b88ee197d0bbc4`（APK `7c2b925a…707`，握手完整）：`decoder selected actual=c2.mtk.avc.decoder source=capability hardware=true mode=1440x900@60 supported=true performancePoint=true lowLatencyKeysAccepted=vendor vendorEffect=unknown`（`logcat.txt:38-40`）；SPS `profile_idc=100 level_idc=51`（`:66-67`）；offer cap `bitrate=20000kbps microsoft_max_bitrate=20000000`（`:7`）。現行 APK 重記補於既有 code7 紀錄之後。
- **效能**：`not-applicable`（本單不宣稱延遲/FPS 收益；`acceptance.md:62` 分列）。
- **品質 blocked**：`displayed_pixels_verified=false` 全窗；photon `N/A`；UIBC RTT `N/A`；無 S Pen；影片層/音訊/觸控 `UNKNOWN`。`35f1` 10min PASS 僅綁舊 `5636ff35`（且其 logcat 僅 tail，M4/decoder/SPS 缺席），不適用現行 `7c2b925a`。
- **AC5/AC10 維持 `[x]`**：僅補現行 APK 重記，不新增宣稱；其餘 AC 勾選不動。詳見 [畫質基線](../../research/ply-quality-baseline-20261130.md)。
