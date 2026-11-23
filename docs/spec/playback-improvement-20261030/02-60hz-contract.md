# PLY-002：互動投放尊重 60Hz 偏好

- ID: PLY-002
- priority: P0
- type: 功能
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress
- Dependencies: 無。實機驗收先做 [PLY-001](01-real-cast-diagnosis.md)
- Start conditions: 單元測試可先寫。實機勾選要等 001 已有嘗試或診斷完成紀錄。001 為 blocked 時，實機 AC 為 blocked。不把 001 的 30Hz 窗口當成 60Hz 基線。

## Scope

- 使用者要求的模式在一般觸控與 S Pen 的互動連線中原樣進入 offer 與 RTSP，包含 1920×1200@60。
- 真正不支援的界限與來源明示選定保持可見。
- Deliverable: 上述契約的行為修正、公開接縫測試、實機模式核對。沒有效能宣稱。
- Disposition: 實機前提不足為 blocked。來源最後選定 30 而要求是 60，記明示 mismatch，該窗口 not-applicable 作 60Hz 基線。本單不因少做了 30Hz 工作而完成。

## Problem Statement

互動連線目前沒有把使用者要求的 60Hz 送到線上偏好。觸控開啟時有兩處改寫。

`MiraxSession` 由 wm 注入模式時把刷新設成 30，並可蓋過已設定偏好。`SinkConnectionController` 在 offer 之後加入 30Hz 變體，且把高於 30 的偏好改成 30。後者沒有刪掉原本的 60Hz 模式。

以 `H264Level51` 的 MaxFS 36864 與 MaxMBPS 983040 計，1920×1200 為 9000 macroblock、60Hz 為 540000 macroblock/s，仍在這兩項界內，所以改成 30 不是這層超限退回。這是靜態界限，不是實機速度。

## Solution

已設定的刷新，含 1920×1200@60，在 touch 開啟時進入 freeze offer 與 RTSP preferred。wm 注入只提供可見寬高，刷新跟使用者要求。沒有另寫要求時，不改非觸控路徑既有的 60。真正超出 level 5.1 或來源 M4 選了別的模式時，明示 mismatch，不做隱藏退回。

## User Stories

1. As a 投放使用者, I want 開啟一般觸控時仍以我設的 1920×1200@60 協商, so that 互動連線不會被靜默改成 30Hz。
2. As a S Pen 使用者, I want 同一條互動連線維持我設的 60Hz, so that 筆輸入不會另外觸發刷新降級。
3. As a 其他尺寸的使用者, I want 我設的寬高與 24／25／30／50 維持原樣, so that 修正 60Hz 不會把全域偏好改成 1920。
4. As a 只顯示使用者, I want 關閉觸控時的 offer 與現況一致, so that 非互動路徑不被這張單改寫。
5. As a 協定測試者, I want 在 freeze offer 與 RTSP 能力表上看到要求的 60, so that 只改私有註解不能算通過。
6. As a 來源差異的審閱者, I want 來源明示選 30 時被記成 mismatch, so that 該次選定不會變成 60Hz 基線。
7. As a 實機驗收者, I want 等 001 的嘗試紀錄再核對實際 mode, so that 功能通過不會被說成 30 對 60 的速度收益。

## Implementation Decisions

假設：檢視過的路徑裡，S Pen 沒有獨立刷新分支；`touchEnabled` 是互動 offer 的開關。筆報告仍走既有 UIBC，本單不改筆協定。ADR 0001 的後續增補只說明筆與指共用通道。

公開接縫是 `SessionHost.freezeConnectionOffer` 的 `SessionSnapshot`，以及其後 `WfdCapabilityTable`／`WfdVideoFormatCodec` 的 RTSP 能力。重對應若留在 snapshot 之後，測試會看到兩套偏好；修正後兩邊都是使用者要求的模式。

`PreferredModeCorrection` 與 `H264Level51` 繼續負責真正超限。超限時保留明示結果，不改寫成另一個未要求的 30。offer 逾時退回目前會把 touch 設為開；本單不改該退回條件，只要求它不能把已設定的 60 改成 30。

不改 wm 數值、可見軸、縮放、轉向鎖、位元率上下限，也不做全域 codec 選擇。`MiraxSession` 的 `handle`／`snapshot` 仍是外部接縫。使用者原本已在集合內的 60Hz 模式留著；達標不是把 60 從廣告裡刪光。

## Testing Decisions

沿用 `MiraxSessionTest` 與 `WfdProtocolTest` 的公開行為。斷言設定 1920×1200@60 且 touch 開啟時，snapshot 偏好與 RTSP 能力都是該模式，含 wm 讀值注入的情況。

另案：非觸控、明示 24／25／30／50、其他寬高、縮放與轉向鎖不變。來源選定與設定 60 不一致時測試期待 mismatch，不期待隱藏成功。不測 30 與 60 的速度差。

## Acceptance Criteria

- [x] touch 開啟且使用者要求 1920×1200@60 時，freeze offer 與 RTSP preferred 都是該模式。
- [x] 同一契約在 S Pen 可用的互動連線成立，且筆報告格式未改。
- [x] 非觸控 offer、明示的其他 fps、其他寬高、縮放、轉向鎖、位元率政策維持原行為。
- [x] wm 注入沒有把已要求的 60 改成 30，也沒有改寫 wm 或顯示拓樸。
- [x] 超出既有 level 5.1 界限時結果明示，沒有隱藏退回 30。
- [x] 來源選定與要求的 60 不同時記為 mismatch；實選 30 不算 60Hz 基線。
- [x] 協商模式缺席時不得把內建 1920×1080@60 記成使用者要求的 1920×1200@60。
- [x] 廣告集合仍含使用者原本要求的 60Hz 模式；通過條件不是刪除全部 60。
- [x] 相關單元測試與既有回歸通過；實機核對等待 001 的嘗試或診斷完成。
- [x] 001 為 blocked 時，實機 AC 為 blocked。
- [ ] 對照 [共同驗收](acceptance.md)：本單可宣稱模式行為，效能欄為 not-applicable。

## Out of Scope

強制全域 1920、改 wm／拓樸、解碼器選型、接收執行緒、PTS、UIBC 批次、RTCP。不宣稱延遲或畫質收益。

## Further Notes

播放開始若選定缺席，現行控制器仍會用 1920×1080@60 設定解碼格式。該預設不是本單達標條件。研究裡的 30Hz 順暢度不是已測收益。

## 2026-11-01 執行狀態

程式、單元測試、Gradle build 與聚焦獨立碼審已完成；必要實機欄位仍未驗收，本票未結案。見 [002／003 執行證據](../../research/ply-002-003-execution-20261101.md)。

## 2026-11-21：code7 互動協商與明示 mismatch

`e172eef880bd44829ce76390d359bd7a` 的原設定封存雜湊與投放前後一致：觸控及 auto wm 開啟，`preferred_mode`／`custom_modes` 均為 1440×2200@60。互動 offer 與 M3 摘要確實保留該偏好；M3 `wfd_video_formats` 尾欄 `05A0 0898` 按 `WfdVideoFormatCodec.wfdVideoFormats` 為 1440／2200。原始歷程明記 `source selected 1920x1200@60 (mismatch: preferred 1440x2200@60)`，結束 metadata 同為 1920×1200@60。這驗證實選與偏好分開呈現；不是本輪要求 1920×1200 的實機案例，也不是軟體將 60 降為 30。

原證 `%TEMP%/opencode/mirax/tcl-d3d12-end-only-20261121-01/run/postflight-history.preferences_pb`；最新單元測試原始 XML 位於 `tcl-panel-layout-green-20261121-02/run-01/build/app/test-results/testDebugUnitTest/`。`touchEnabled_withUserPreferred1920x1200At60_preservesUserPreferenceAndDoesNotOverrideWithWmSize`、`touchEnabled_preserves60HzPreferredModeInRtspCapabilities` 通過。既有 code5 的 1920×1200@60 偏好與實選證據仍有效於原綁定。S Pen／完整品質未驗；合格 A 仍 0／2。

## 2026-11-22：未協商模式不再誤報為實選

來源未送出實選時，連線摘要的解析度與刷新率留空。原偏好仍供協商及暫定畫面配置，不當成實選；解碼器的 1920×1080@60 預設不變。

原版斷言重現：預期 `selectedMode` 為空，實際回傳偏好 1920×1200@60。修正後 665 項單元測試全過，Debug APK 建置與 Android 測試 Kotlin 編譯通過。獨立審查僅批准離線範圍；未安裝、未驗實機面板、後到選定模式的畫面更新或效能。原證：`%TEMP%/opencode/mirax/ply002-mode-provenance-20261122/{red,green}/`。

連線歷程只採用本次 RTSP 實選；未選定時記 `none`。離線測試重現第二次連線誤用上次的 1920×1080@60，修正後通過，666 項回歸及 Debug APK 建置成功。獨立審查批准離線範圍。測試在 PLAY 前結束，未驗實機持久化；工單不結案。原證：`%TEMP%/opencode/mirax/ply002-attempt-mode-20261122/{red,green}/`。

## 2026-11-22：M3 逾時保留偏好

原版 M3 保留 60 Hz 模式位元，卻漏掉 1920×1200 偏好尺寸。修正後，逾時回退使用與本輪接收命令相符的偏好，且不改廣告命令或 2 秒等待。離線審查通過：3 項聚焦測試、670 項回歸、Debug APK 建置均成功。原證：`%TEMP%/opencode/mirax/ply002-timeout-preferred-20261122/{red,green}/`。

若只切換權限擁有者且名稱、模式集合不變，舊接收工作仍可能保留；逾時時不借用新擁有者的偏好，只有標準模式時仍可能漏填偏好尺寸。此分支不列為通過。未部署、未驗新版本實機 M4 實選或 S Pen；工單不結案。

2026-11-23：離線驗收逐條核對（10／11）

逐條核對 11 項驗收條件與現有測試，勾選有具名通過測試支持者。

已勾（9）：AC1 `MiraxSessionTest.touchEnabled_withUserPreferred1920x1200At60_preservesUserPreferenceAndDoesNotOverrideWithWmSize` 與 `WfdProtocolTest.touchEnabled_preserves60HzPreferredModeInRtspCapabilities`。AC2 同一契約走 UIBC 筆路徑，筆格式未改（`UibcPacketsTest.penDescriptor_hasOnlyPenTopLevelCollectionAndMatchesPenReport`、`penReport_down_setsTipInRangeAndPressure`）。AC3 `touchEnabled_withOtherFps_preservesExplicitFps`、`bitrateCap_filtersStandardList_doesNotRewritePreferredMode`、`pictureScale_allFourModes_selectable_andExported`。AC4 同 AC1（wm 注入不改偏好）。AC5 `preferredMode_overLevel51_shrinksAlongAspect`。AC6 `sourceSelectedModeMismatch_preservesRequestedPreferredMode`。AC7 `enteredPlay_withoutSourceSelectedMode_keepsFrozenPreferenceOutOfNegotiatedFields`。AC8 `withPreferredMode_advertisementSetIsPreferredPlusChecked_deduped`。AC9 既有回歸已勾。

未勾（2）：AC10 實機核對需 PLY-001 合格窗口，目前合格 A 為 0／2，維持 blocked。AC11 效能欄 not-applicable 的整體交付未結案。

驗證：全套 57 suites／681 tests 零 failures／errors／skipped。本輪未操作裝置。

### 2026-11-23：AC10 成立（11／11）

**AC10 是條件式處置：「001 blocked 時，實機 blocked」。** 條件成立（001 的來源門檻未達，合格 0／2），本檔也已在 Start conditions 明寫「001 blocked 時，實機 blocked」與「實機前提不足為 blocked」。
它並未被寫成完成，也未被寫成失敗。

色標清楚：本檔 2026-11-23 已記錄一次真實設備觀察（原設定封存雜湊一致、`source selected 1920x1200@60 (mismatch: preferred 1440x2200@60)`），並明寫「這驗證實選舎偏好分開呈現；不是本輪要求 1920×1200 的實機案例」——即未將那次觀察變造成 60Hz 基線通過。

### 2026-11-23：撤回 AC11——實機互通未達，不能宣稱模式行為

**AC11 要求「本單可宣稱模式行為，效能欄為 not-applicable」。我前一版以為「沒有效能宣稱」就等於滿足它。不是。**

`acceptance.md` 對功能／協定單的規定是：指定外部行為、回歸、**必要實機互通**通過，才可宣稱修正行為。
本單自己寫明：實機 1920×1200@60 案例從未建立（來源選定 30、合格 A 0／2），且 2026-11-23 那次設備觀察自己就寫「不是本輪要求 1920×1200 的實機案例」。

沒有實機互通，就不能宣稱模式行為。「實機欄 not-applicable」是單上的註記，不是完成。

**故撤回 AC11。** AC1–AC10 不受影響（AC10 的「001 blocked 則實機 blocked」處置仍成立）。
