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
- [ ] 對照 [共同驗收](acceptance.md)：本單可宣稱模式行為，效能欄為 not-applicable。現版必要實機互通未驗，效能 N/A 不代替功能驗收。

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

**owner-only 逾時覆蓋（2026-11-26）：既有測試未覆蓋。** `ControllerTransportLifetimeTest.kt:372–434,512–520` 直接將 `fallbackPreferred` 傳入 `serve()`，只驗 M3 回包，未經 `sync()`／`watchGroup()` 的 owner 交接。封存 B 此類別 17/17，不能補上這段。原碼 `SinkConnectionController.kt:327–335,394–401` 在名稱／模式相同時可保留舊工作，但讀偏好要完整命令相等；`WfdAdvertiseCommand` 的相等包含 owner（`SessionTypes.kt:394–398`）。因此舊工作讀到新 owner 的命令時不取其明示偏好；這是靜態判讀，非交接實測。不重跑、不新增 harness。

**owner-only 非逾時分支（2026-11-26）：未綁舊接收工作的 owner。** `SinkConnectionController.kt:1281–1294,1301–1312` 回傳 `SessionHost.freezeConnectionOffer(ctx, reading)` 產生的快照，沒有傳入接收工作的命令或 owner。`SessionHost.kt:155–161` 使用目前的 session；`MiraxSession.kt:524–546` 確認目前有 owner、廣播與 Wi-Fi 開啟後，用當前設定凍結偏好，未比對舊 owner。因此舊工作若仍能進入此分支並成功凍結，可採當前偏好；僅是原碼條件判讀，不代表實際發生交接、產品缺陷或實機驗收通過。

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

### 2026-11-26：AC11 封存證據複核（未勾）

- **功能證據：** 封存 B 的 `MiraxSessionTest` 122/122、`WfdProtocolTest` 26/26。具名案例驗證 touch＋wm 保留 1920×1200@60、RTSP preferred 保留 60Hz、實選缺席時不以偏好代替，以及 mismatch 時保留偏好與實選。code7 診斷 `e172eef880bd44829ce76390d359bd7a` 談妥的是 1920×1200@60，原偏好卻是 1440×2200@60；`tcl-d3d12-end-only-20261121-01/run/parent-postflight.json:6–12` 的 RTSP／結束模式相符，封存歷程 SHA-256 回驗 `OK`。這只重用該輪的 mode／mismatch 證據。
- **未驗實機：** 歷史 code5／code7 資料不當作現版證據。兩次現版冷 A 都沒有投放；現版互動連線的 1920×1200@60 實選、S Pen 與共同品質護欄未驗。AC11 維持未勾。
- **效能 N/A：** PLY-002 驗收模式契約，不驗實際顯示 FPS 或延遲；沒有把該協商或離線測試算成收益。未重跑冷 A，合格 A 仍 0／2。

### 2026-11-26：M3 逾時保留明設偏好（離線）

同名、同模式集合換 owner 時，worker 原本不重啟，但新連線若逾時會因整份指令不等而漏用明設偏好。`SinkConnectionController.kt:327–338,394–401,587–588` 改用同一名稱／模式集合判準，仍一次讀取同一份指令與偏好；異名或異模式集合不採用，正常 freeze、prewarm、PLAY 與無可用偏好時的退回不變。

`ControllerTransportLifetimeTest.kt:371–434` 用既有 RTSP 接縫送成對快照。RED 的偏好為 `2176×1812` 而非 `1920×1200`（60 Hz 模式仍在能力表），exit `1`；GREEN 在 `wfd_video_formats`／`wfdx_video_formats` 保留 `1920×1200@60`，控制器 18/18、協定 26/26，`assembleDebug` exit `0`。原件 `%TEMP%/opencode/mirax/ply002-m3-owner-fallback-20261126-01/`；獨立複核 `.slim/deepwork/ply-ac-ledger-20261123/ply002-m3-fallback-review.md`。未驗真實 owner 切換或來源 M4 選定；AC11 未勾，效能 N/A。

**獨立整合候選（未套用）：** 以同一原件目錄的 `candidate.diff` 為範圍，`git apply --stat` 只列兩檔（`+50/-36`）。`:5–28` 共用名稱／模式集合判準；`:29–69` 把同一份指令＋偏好快照傳入 `serve()`，依同一判準決定 M3 逾時偏好；`:70–169` 只含 `ControllerTransportLifetimeTest` 的三例和送入快照的輔助碼。預熱行只是上下文，沒有 RTCP／預熱改碼。此差分左側是封存 baseline 路徑，不是目標分支已套用證據；整合前先核對目標 `serve()` 簽名與既有 fallback，不能帶入整份混合的 controller。沿用原版 RED／GREEN、組裝與複核，未重跑、未改 APK 或凍結 A/B；AC11 未勾。

**整合基線核對（`omos/offline-ply-20261107@6e9af7c`）：** `git apply --cached --check` exit `1`，兩個封存路徑不在 index。即使改路徑，基線 `serve()`（`:534–539`）只收四參數、無預熱，且未追蹤 `ControllerTransportLifetimeTest.kt`。可獨立移植行為：讓 worker（`:383–384`）與 `sync()` 共用名稱／模式集合判準，保留 `serve()` 簽名與 fallback 的偏好集合檢查（`:1156–1157`）。不搬混合 controller 或整份測試；尚未套用或驗證移植版。

**測試接縫核對（`6e9af7c`）：** `ControlDispatchFairnessTest.kt:218–252` 的假 socket、M3 請求與 wire 讀取可重用。`:179` 傳 `null` 且繞過 worker 的偏好比對；即使直接傳入偏好，也只驗 fallback 編碼，不驗換 owner 的修補。`git grep` 在該提交找不到 `BindingTcpFixture`／`BindingPlatformFixture` 或 controller 所用的 `P2pBindingResult` 定義；`P2pBindingFixtures.kt`、`P2pBindingResult.kt` 均為工作樹未追蹤檔。未對不完整基線組裝或執行；既有 18＋26 例不綁此提交。

**單檔移植候選：** [來源差分](../../../.slim/deepwork/ply-ac-ledger-20261123/ply002-source-only-6e9af7c.patch) 只改 `SinkConnectionController.kt`（`+8/-6`）。`sync()` 與 worker 共用名稱／模式集合判準，從單次快照取偏好；四參數 `serve()` 與 `fallback.modes` 檢查不變。`6e9af7c` 的 controller blob 與 index 相符，嚴格 `git apply --cached --check --whitespace=error` exit `0`；未套用，index／工作樹 controller 雜湊不變。`4aa117c` 的 `serve()` 只有三參數、無偏好 fallback，不能直接套用。

既有 M3 原例同驗 `wfd_video_formats`／`wfdx_video_formats` 尾欄 `11 0780 04B0`，另驗異名／異模式不借偏好（`ControllerTransportLifetimeTest.kt:371–434`）。證據仍只綁原候選；本差分通過套用預檢，未編譯、未重跑 M3，也非獨立 APK。AC11 維持未勾。

**原 GREEN 基線不可由現有歸檔確認重建：** `ply002-m3-owner-fallback-20261126-01/green/inputs.sha256` 與 `assemble/inputs.sha256` 都只鎖 controller、測試與 Gradle init 三項；`baseline/` 也只留兩個來源檔。原命令直接在工作樹建置，未釘選完整來源樹。對現工作樹驗 `green/inputs.sha256`，controller 不符、另兩項相符，exit `1`。保留歷史 18＋26 例與單檔差分，不拼補基線、不重跑、不改 AC11。

### 2026-11-30 Round 2 項 2 實機模式核對（`@84412ea`, `1440x900@60`）

- **程式與離線回歸**：`MiraxSession.kt:524-546` 與 `SinkConnectionController.kt:348-349,603-615` 已具備完整 60Hz 契約與 M3 owner-agnostic fallback，無需改碼；全套離線單測 **58 suites / 734 tests / 0 failures**（`:app:assembleDebug` 成功，APK SHA `7c2b925a229ba81debbceef02ab682ac37270db08caa4008078c5f19c727c707`，實機安裝回驗 byte-exact 相符）。
- **實機 45s 互通收據**：`C:/Users/User/AppData/Local/Temp/opencode/mirax/mirax_smoke_9e1b2c2e0fb2b313fe7ec2bc597d1171`（`status=complete`, `errors=[]`, `rc=0`, FIN, 5 檔齊全, `prefs_unchanged=true`, `touch_enabled=true`, `workload_v1.mp4` SHA `aef846da…`, source `2699/0/0`）。
  - `logcat.txt:7,16-17`：`interactive offer ... preferred=1440×2200@60 modes=4`、`M3 reply preferred 1440x2200@60`（互動模式保留 60Hz 偏好與模式集，未靜默改寫為 30Hz）。
  - `logcat.txt:22,38,66`：`source selected 1440x900@60 (mismatch: preferred 1440x2200@60)`、`decoder started c2.mtk.avc.decoder 1440x900@60`、`stream sps profile_idc=100 level_idc=51`（60Hz 實選且明示 mismatch）。
  - 品質對照 B（`35f1`/`a4c6`）無退步：`first_pes_to_first_codec_input=173.155 ms`、`pes_assembly_to_codec_input` `3.865/8.383/19.023 ms`、`decode p50=15.572 ms`、`present_dwell p50=4.837 ms`、`burst_suppressed=3`、RTP `36,569` 封包 0 漏 0 亂序。
- **AC11 裁定 `[ ]`（PARTIAL / BLOCKED）**：現版於主機 `1440x900@60` 通過互動 60Hz 協商與明示 mismatch 實機核對；但本主機 `1920x1200` 僅供 `@23–30 Hz`（30Hz 禁作基線、顯示拓樸唯讀鎖定 `1440x900@60`）且零人工環境無實體 S Pen 輸入，兩項指定實機前提仍缺，故 AC11 誠實維持未勾；效能欄為 `not-applicable`（不宣稱延遲收益）。

### 2026-11-30 Round 2 項 5 畫質基線重記（`@7c2b925a`，僅記錄，不調優）

- **功能**：兩窗 A2 `3e3b07946d3b9acd45ec99b4e66209c4` + A3 `1af6d56f95f6c1ae21b88ee197d0bbc4`（APK `7c2b925a229ba81debbceef02ab682ac37270db08caa4008078c5f19c727c707`，握手完整）：`logcat.txt:7,16,22` 均為 `preferred=1440×2200@60 modes=4`、`M3 reply preferred 1440x2200@60`、`source selected 1440x900@60 (mismatch: preferred 1440x2200@60)`；`decoder started c2.mtk.avc.decoder 1440x900@60`（`:38`）、SPS `profile_idc=100 level_idc=51`（`:66-67`）。`1440x900@60` 記錄偏離：`1920x1200@60` 缺席、30Hz 禁作基線（`acceptance.md:41`）。
- **效能**：`not-applicable`（本項不宣稱延遲/FPS 收益；`acceptance.md:62` 分列）。
- **品質 blocked**：`displayed_pixels_verified=false` 全窗（A2/A3/35f1 `report.json:53`）；photon `N/A`；UIBC RTT `N/A`；無 S Pen；凍結素材影片層（文字/細線/彩色文字/快速動態/凍結，`acceptance.md:54`）無觀察 → `UNKNOWN`；音訊/觸控 `UNKNOWN`。`35f1` 10min PASS 僅綁舊 `5636ff35`，不適用現行 `7c2b925a`。
- **AC11 維持 `[ ]` PARTIAL/BLOCKED**：無證不 tick。詳見 [畫質基線](../../research/ply-quality-baseline-20261130.md)。
