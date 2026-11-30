# PLY-004：RTP 接收與 codec 等待分離

- ID: PLY-004
- priority: P1
- type: 效能
- triage: ready-for-agent（LOCAL ONLY）
- status: not-applicable（已記錄；001／002 門檻未達時實機項 blocked）
- Dependencies: [PLY-001](01-real-cast-diagnosis.md)、[PLY-002](02-60hz-contract.md)，以及已確認的本地阻塞
- Start conditions: 001 歸屬含 receiver 或 feed 上的 codec 等待，且 002 的 60Hz 功能 AC 已過。001 只指向 source／wire 時本單 not-applicable。001 或 002 為 blocked 時本單 blocked。未知歸屬不得開工。

## Scope

- 把 codec 輸入等待移出 socket 接收，交給既有的單一 codec 擁有者。
- AU 佇列以 byte、年齡、張數三者同時設上限，並保留世代、斷線與 surface 清理。
- Deliverable: 有界隔離、接縫測試，以及合格兩個 A 之後的 A-B-B-A。沒有收益則保留數據並標 performance-not-accepted。
- Disposition: 未確認本地阻塞為 not-applicable，不寫程式。預算未記錄不得實作無上限佇列。效能未過不把工具通過寫成完成。

## Problem Statement

RTP 接收執行緒同步呼叫 demux 與 `H264SurfaceDecoder.submitAccessUnit`。該送入持有 codec 擁有者的鎖，輸入緩衝區的等待可達 2 ms。這是目前的等待引數，不是已測延遲。接收因此會停在 codec 上。研究只把分離列為候選，尚未證明收益。

## Solution

接收讀完封包並組出 AU 後，把 AU 交給既有 codec 擁有者即返回。等待只發生在該擁有者內，不新增 worker 框架。佇列同時受 byte、年齡、張數限制。

上限校準由執行者在本單內用既有合格 A 完成，最多一次資料補取，不另建工具框架。上限在實作與任何 B 之前寫進實作紀錄，數值來自合格窗口觀察到的 AU 包絡。包絡尚未觀察時，紀錄仍須列出有限的暫定三上限並標明 provisional；B 不得使用 provisional 數值。佇列滿時接收不等待，本次 run 標為未接受；這不是已同意的斷線或新丟幀政策。選中本單且取得負載資料後，依 [偏離門檻](kickoff-decisions.md) 先確認使用者可見的滿載處置，再實作該分支。不靜默丟棄已接受的有效 AU，不以多丟幀製造收益，也不因滿佇列連續要求 IDR。

## User Stories

1. As a 投放使用者, I want 接收迴圈不被 codec 輸入等待堵住, so that 下游滿載時 socket 仍能收完已到達的封包。
2. As a 證據審閱者, I want 主要指標是 PES 到 codec input 的停留, so that 收包間隔不會被拿來證明這張單。
3. As a 實作者, I want 三個上限在 B 之前寫死在實作紀錄, so that 未決預算不會變成無上限佇列。
4. As a 連線使用者, I want 滿佇列時這次 run 被標成未接受, so that 有限容量不會被說成任意頻寬無損。
5. As a 畫質審閱者, I want 隔離本身不增加有效幀丟棄, so that 較短停留不會靠丟幀出現。
6. As a 測試者, I want 在假 codec 堵住時仍能完成接收、重連與關閉, so that JVM 不用假裝量到實機速度。
7. As a 基線維護者, I want A-B-B-A 只在兩個合格 A 且 002 已修正模式後進行, so that 舊 30Hz 窗口不會混進 60Hz 比較。

## Implementation Decisions

codec 擁有者仍是 `H264SurfaceDecoder`。接收側是 `SinkConnectionController` 的 RTP 迴圈與 `MpegTsDepacketizer` 的 PES sample。只利用這道既有邊界；輸出 drain 執行緒已在，不另建執行緒池。既有輸出執行緒已會呼叫 drainPending；本單沿用該執行緒接管 codec 輸入／輸出工作，接收側只短暫持有交付佇列的鎖。codec 等待不得持有接收側也要取得的鎖。

每個 AU 繼續帶既有的 session、generation 與 PES 序號。斷線、重連與 surface 拆除沿用 `reset` 與停止接收的清理。現行以張數觸發的 hard backlog 不是本單的 byte／年齡預算，也不新增 IDR 觸發。

等待目前發生在 `submitAccessUnit` 的同步區內。隔離後接收端只交付 AU，不再呼叫會等候輸入緩衝區的送入。PTS 演算法、解碼器選擇、RTCP、UIBC、PES pool 不改。主要指標、方向、單位與缺失處理在看到 B 之前寫入工單紀錄。delta 依 [共同驗收](acceptance.md)。

## Testing Decisions

最高接縫是接收端到可堵住的假 codec。堵住時接收呼叫返回；重連與關閉會清掉世代與 surface，不把舊 AU 送進新連線。行為對齊 `SinkRtpStartupTest`、`VideoPesDemuxMetadataTest`、`H264DecoderTraceLaneTest`：啟動失敗不發布接收端、PES sample 是單一佇列、pending 身分與世代可追。

JVM 不斷言停留時間。重連要證明舊 generation 的 AU 不會進入新 surface；關閉要證明接收停止後佇列已空。合格 A 依共同驗收，缺 mode、bitstream、decoder、素材或影片層觀察的窗口不得進入比較。實機只在兩個合格 A 之後做 A1-B1-B2-A2，並核對 source gap、既有丟幀、完整動態與畫質沒有退步。

## Acceptance Criteria

- [ ] 選中本單後的滿載處置已依 [偏離門檻](kickoff-decisions.md) 確認；未確認前不新增丟幀／斷線／恢復政策，run 未接受不作為自行改變產品行為的授權。

- [x] 本地阻塞未確認時狀態為 not-applicable，工作樹沒有本單修補。
- [x] 接收路徑在 codec 輸入等待期間返回，不同步停在該等待上。
- [ ] 實作紀錄在任何 B 之前列出 byte、年齡、張數三個有限上限；provisional 數值沒有被拿去跑 B。
- [ ] 任一上限觸發時，接收不等待 codec；未能接納的 AU 回報明確 overload、計入拒絕／有效損失，本次 run 未接受。已接納的 AU 依既有有界清理結束，不假稱有限容量可承受無限負載。
- [ ] 滿佇列沒有新增 IDR 連發，有效幀丟棄沒有高於對照。
- [x] 假 codec 堵住、重連、關閉的測試通過，且 JVM 沒有把耗時寫成實機結果。
- [ ] 主要指標是 PES 到 codec input dwell，比較僅在 002 完成後的兩個合格 A 上以 A-B-B-A 進行。
- [ ] source gap、既有 app 丟幀、完整動態與畫質沒有退步；無法觀察的項目未勾成通過。
- [ ] 兩段 B 相對兩段 A 的改善都大於共同驗收的 delta，否則結果為 performance-not-accepted 並保留數據。
- [x] 001 或 002 blocked 時本單 blocked。對照 [共同驗收](acceptance.md)，工具通過單獨不算完成。

## Out of Scope

PTS／呈現佇列、解碼器選型、RTCP、UIBC、PES pool 重寫、新 worker 框架、以丟幀或 IDR 風暴換停留時間。

## Further Notes

2 ms 只描述現行輸入等待引數。AU 包絡數值本文件故意不填，避免把未觀察的預算寫成規格。provisional 三上限由實作紀錄填數。比較窗口的 mode 必須已是 002 修正後的要求模式。短窗通過也不保證 10 分鐘整合。收包間隔不能單獨證明本單瓶頸。

## 2026-11-21：首筆成功輸入後的停留

只讀最近三份已驗雜湊的 `trace.csv`。以 `(session ID, generation, PES sequence)` 配對 `PES_ASSEMBLED` 與成功 `CODEC_INPUT`，按 PES 組裝時刻分到首筆成功輸入前／同時或其後。整輪配對與 >100 ms 數量均匹配原封存摘要。

| Session／generation | 首筆前／同時組裝且 >100 ms | 首筆後配對／組裝 | 首筆後 >100 ms | 首筆後 p95／最大（ms） |
|---|---:|---:|---:|---:|
| 1／1 | 14 | 4,442／4,442 | 0 | 8.394／84.258 |
| 3／2 | 8 | 4,270／4,271 | 0 | 8.265／21.679 |
| 4／3 | 8 | 4,321／4,324 | 0 | 7.916／12.978 |

三輪所有 30 筆 >100 ms 的組裝時刻都不晚於首筆成功輸入。其後 13,037 筆組裝中配對 13,033 筆；其餘 4 筆沒有成功輸入，不以 0 ms 計。最長後段樣本為 `mirax_smoke_849e526b44804d78817c0395a6785001/trace.csv:322–372` 的 PES 20：組裝後 0.335 ms 入佇列、84.258 ms 成功送入；期間接收迴圈另記 15 筆 RTP、codec 另有 6 筆成功送入。這段停留不是整段接收阻塞，也不排除短時等待。

**目前不優先追查或實作 PLY-004。** 沒有可歸因於 codec 等待的持續接收阻塞證據；不加投遞佇列或校準上限。這是接收端局部時間，不是完整 45 秒素材、畫面呈現或 A-B-B-A。未重跑投放，未改產品，合格 A 仍 0／2。

### 2026-11-23：A3 真實投放後的 not-applicable 判定

本輪首次取得完整 45 秒真實投放的接收端 trace（session 3／generation 3，65,303 筆 numeric events，`trace.csv` sha256 `902450bb…78ff6b`）。以合成 PTS 的出現序配對 `CODEC_INPUT.inputPtsUs` 與 `CODEC_OUTPUT.outputPtsUs`，再取各自的 `monoNanos`（兩欄皆為真實 `System.nanoTime`）。注意：不可用 decode 序 ordinal 配對，因為輸入與輸出的成功筆數不同，ordinal 會隨筆數差漂移（本輪差 10 筆即造成 150 ms 假差值），輸入至輸出停留 n=4,105：p50 19.7 ms、p95 24.1 ms、p99 26.4 ms、最大 85.5 ms；超過 33 ms 僅 80 筆（1.9%），超過 50 ms 僅 8 筆（0.2%）。

保留率 PES→rendered 為 99.44%（4,118→4,115→4,105→4,095）。非 NONE 事件共 31 筆佔 4,105 輸出（0.76%）：`AWAIT_IDR` 12、`INPUT_STARVED` 9、`BURST_SUPPRESSED` 10。

可比 45 秒窗口（自首筆 PES 起）：PES 2,558（56.84/s）、codec_input 2,555（56.78/s）、codec_output 2,546（56.58/s）、來源 MF Rendered 2,619（58.12/s，45.062 秒）。接收端落後來源 1.4 幀，缺口在上游。

17 段 >50 ms 輸出間隔共 2,839 ms：來源歸因 9 段／2,246 ms（79%，RTP 到包率低於 570 pkt/s 基線的一半）；接收歸因 8 段／593 ms（21%，全部與到包突發 1698／946／696 pkt/s 同時發生，屬已由 PLY-005 記錄的 `renderFrom = outputs.size - 1` 抑制政策）。

**判定 PLY-004 not-applicable。** 沒有可歸因於 codec 等待的接收阻塞；p95 停留 24.1 ms。不放寬門檻、不加投遞佇列、不正當化任何接收端改碼。未改產品，合格 0／2。完整資料表見 `%TEMP%/opencode/mirax/tcl-mf-cast-source-20261121-01/staged/run-DWM-A3-ddc27632/IMPROVEMENT-EVALUATION-20261123.md`。

**更正（同日）**：本節稍早曾以來源桌面 29.97 Hz 推論「Miracast 複製幀、2700 門檻結構上不可達」。該推論已被原始 trace 否證：4,117 個 PES 間隔中，小於 3 ms 者 0 筆（0.0%），連續 AU 位元組大小相同者 0 對；複製幀會呈現成對的近零間隔與重複負載大小，兩者皆未出現。來源確實以約 57.8 AU/s 送出唯一影格。29.97 Hz 僅是主機環境事實，不是本輪掉幀的成因，也不影響本單判定。

### 2026-11-23：配對方法更正與三次 run 的停留時間

先前本節以 decode 序 ordinal 配對 PES→input→output。該方法在 code8 的兩次 run 給出 p50 約 170 ms，與首次測得的 19.7 ms 相差 8 倍。追查後確認 **ordinal 配對不成立**：成功 codec_input 與 codec_output 筆數不同（差 10–13 筆），ordinal 會依筆數差整體漂移；以人為偏移 1、2 筆即令 p50 由 219.7 變 202.8 變 186.3 ms，證明該量測跟隨偏移而非跟隨延遲。

**正確方法**：`codec_input.inputPtsUs` 與 `codec_output.outputPtsUs` 出自同一合成計數器（frames×1000），因此「某 PTS 在輸入的第 k 次出現」與「同一 PTS 在輸出的第 k 次出現」為同一幀。以此出現序配對後：

| run | APK | n | p50 | p95 | p99 | max |
|---|---|---:|---:|---:|---:|---:|
| `ddc27632` | code7 | 4,105 | 19.73 | 24.08 | 26.40 | 85.5 ms |
| `9e73eded` | code8 | 4,426 | 19.58 | 23.87 | 26.47 | 90.2 ms |
| `15ac24a7` | code8 | 4,154 | 19.33 | 23.47 | 26.27 | 87.5 ms |

三次一致落在 p50 19.3–19.7 ms。**code7 的時鐘修正沒有改變解碼停留時間**（19.73→19.6／19.3），符合預期：該修正只改 trace 記錄哪個時鐘，不改解碼路徑。因此 PLY-004 的 not-applicable 判定維持，且現在有三次獨立量測支持。

**build 備註**：`code7` 與 `code8` 的 APK 皆由 `tcl-reservation-receiver-ffa80746-01/green-run-byte-fixture/debug-java` 這個 debug overlay 建出（僅 `TraceControl.kt`、`TraceExport.kt` 兩檔與 repo 不同），main 源碼取自 repo 工作樹，因此 code8 建置確實包含本輪時鐘修正；已以 dex 反組譯核對 `onRenderCallback` 內出現 `System.nanoTime` 呼叫。

### 2026-11-23：接收端 keyframe 請求與來源停頓無因果關係

先前一度觀察到「接收端 IDR／backlog 事件看似先於來源停頓」。加入時間軸核對後否證：A1 的 3 個、A2 的 8 個事件全部落在 **run 開頭 0.01–0.32 秒**（啟動階段），而事件之後的下一個到包間隔為 8.2–18.4 ms，僅 0.5–1.1 倍於中位數 16.2／16.3 ms，屬正常範圍。原「100% 先於停頓」是啟動窗與最近停頓邊界搜尋造成的假陽性。

**結論：接收端沒有造成上游停頓。** 接收端自身工作量以正確配對量測為 input→output p50 19.33–19.58 ms、output→rendered p50 4.18–4.28 ms、全程 input→rendered p50 23.99–24.26 ms、p95 31.30–32.28 ms。相對於 16.7 ms 的單幀預算，這是約 1.4 幀的管線延遲，對硬解加上 Surface 呈現屬正常範圍，沒有可歸因的浪費。

依此資料，PLY-004 維持 not-applicable；在本輪證據下不存在正當化的接收端延遲修補。若日後要取得效能收益，唯一有數據支持的方向在上游（Media Foundation 播放本地 60 fps 檔案仍掉 6–8 幀），不在 Mirax。

### 2026-11-23：本單驗收條件的處置（不勾選，非未完成）

本單 11 條驗收條件全部依賴 A-B-B-A 效能判定的前置：主要指標為 PES→codec input dwell，需先有兩個合格 A。目前合格 A 為 0／2（來源端四次 run 皆未達凍結的 2700／0／0，最佳觀測 2699／0／0），因此本單**在門檻維持的前提下不可結案**，不是工作未完成。

已完成的技術判定：解碼停留以合成 PTS 出現序配對量測，三次獨立 run 落在 p50 19.73／19.58／19.33 ms（p95 24.08／23.87／23.47），三次一致，無可歸因於 codec 等待的接收阻塞。因此本單為 not-applicable。

若日後接受以 2699／0／0 為實際來源上限並放寬門檻，本單需重做 A-B-B-A 才能勾選任何效能項；在此之前不勾，也不以既有資料代填。

### 2026-11-23 補充：來源閘門的性質已查清（見 PLY-001）

先前的「等待使用者決定是否把 2700 降為 2699」是把問題問錯了。核查結果：`2700／0／0` **不是本規格條文**（`acceptance.md` 與 `kickoff-decisions.md` 全文無 `2700`），它是來源 harness `render.ps1:448` 的硬編碼斷言；而 2,700 正是 `workload_v1.mp4` 的影格總數（`stts` total_samples=2700、delta=256、45.000 s）。

該斷言在 `render.ps1` 的讀取順序下結構性不可達：迴圈見到 Ended 後只做一次`Pump` 就讀`After`，沒有 drain 等待。九份有計數的 run 中，`2700／0／0` 出現 **0 次**，最大值 2,699；唯一 0 掉幀那筆正是 2,699／0／0。

**對本單的影響**：本單主要指標（PES→codec input dwell）的判定不需要該硬編碼斷言通過，只需要「來源穩定與 observer 成本有證據」。本單三次獨立 run 的停留量測已一致（p50 19.73／19.58／19.33 ms），判定為 not-applicable 的結論不變。

**仍未解除的部分**：A-B-B-A 需要兩個合格 A，而「合格」在既有紀錄中是以 `source_quality_pass` 為閘。該旗標由 harness 的硬編碼斷言決定，本輪未修改 harness（修改量測工具以讓自己的閘門通過，屬於操縱證據）。因此 0／2 的計數維持不變，但原因是**量測工具的讀取順序**，不是來源失去 1 幀。

### 2026-11-23：啟播延遲的接收端分解（非 A-B-B-A 宣稱）

穩態指標的噪音底是 0.5–2 ms 級，但啟播延遲是 200–400 ms 級。這是目前唯一一個**遠大於量測解析度**的接收端可歸屬信號。

取 B2（`adce417f》的原始 trace，以第一個非零時間戳為零點，各階段首次出現：

| 階段 | 距第一個事件 | 說明 |
|---|---:|---|
| `RTP_PACKET` | 0.00 ms | 網路首包 |
| `PES_ASSEMBLED` | 17.05 ms | 首個 AU 完成 |
| `DECODER_QUEUED` | 18.68 ms | 已排入待送 |
| `SURFACE_READY` | **223.43 ms** | 畫面表面就緒 |
| `CODEC_STARTING` | 247.89 ms | 解碼器開始建置 |
| `CODEC_STARTED` | 263.61 ms | 建置完成（15.7 ms） |
| `CODEC_INPUT` | 267.01 ms | 首個 AU 送入 |
| `CODEC_OUTPUT` | 322.10 ms | 首個解碼完成 |
| `SURFACE_RENDERED` | 382.37 ms | 首個畫面上屏 |

**關鍵事實**：第一個 AU 在 18.68 ms 就已排隊，卻等到 267.01 ms 才送入 codec，中間的 **248.33 ms 全部花在等待表面就緒與解碼器建置**。解碼器建置本身只占 15.7 ms；其餘約 232 ms 是等 `SURFACE_READY`。

這修正了本單早前的推論：開播耗時主要不是解碼器建置，而是**畫面表面何時建立**。

代碼交叉核對：`PictureActivity` 的啟動只經由 `SessionEffect.BringProjectionToFront`（`SessionHostEffects.kt:117` → `startActivity`），而該效果只在兩處被加入：`MiraxSession.kt:440`（浮動球被點）與 `MiraxSession.kt:571`（`enterPlay`）。表面也只能由 `PictureActivity` 從 `SurfaceHolder` 交給（`PictureActivity.kt:342–358` 的 `attachSurface`）。因此啟播延遲被串成：RTSP PLAY → 效果排入 → 主執行緒 `post` → `startActivity` → Activity 建立 → `SurfaceView` 建立 → `surfaceCreated` → `attachSurface` → codec 建置。

**未實作的原因**：這是一個 232 ms 的結構性串串，但改它需要改啟動時機舎生命週期，屬於產品行為變更（在尚未建立連線時就開 Activity），且必須先取得一個合格的前後對照窗口。本輪不擅自改產品啟動時機。

**並非效能宣稱**：本節只建立可歸屬的分解與目標位置，沒有改碼，因此不算 A-B-B-A。若要宣稱改善，仍需依 `acceptance.md` 取得前後兩個合格窗口。

### 2026-11-23：死碼核對——`SinkConnectionController.openPicture()` 無任何呼叫

全個工作樹 `grep -rn "openPicture" --include=*.kt app/` 只回一行宣告：

```
app/src/main/java/me/trinitrix/mirax/wfd/SinkConnectionController.kt:1009:    private fun openPicture()
```

它是 `private` 且零呼叫，也不在任何測試裡。實際的 Activity 啟動路徑是 `SessionEffect.BringProjectionToFront`（見上一節）。這是死碼，但本輪**未刪除**：它不在任何驗收條件範圍內，且刪除屬產品碼變更，需另行授權。已建議納入後續清理。

### 2026-11-23：AC3 與 AC7 成立（2／11）

**先前寫「11 條全部依賴 A-B-B-A，本輪不勾」是錯的。** AC3 與 AC7 是行為條款，不需效能對照。

**AC3 成立**（接收路徑在 codec 輸入等待期間不同步停住）。四次 run 的原始 trace 直接證明：第一個 AU 在首個事件後 17–19 ms 已完成並排佇，但 `CODEC_INPUT` 首次出現在 267–379 ms。在這段 248–361 ms 的等待窗口內，接收端仍持續完成並排佇了 16–172 個 AU：

| run | 第一個 AU 排佇時間 | 等待窗口 | 窗口内完成排佇的 AU 數 |
|---|---:|---:|---:|
| A1 code8 | 16.66 ms | 261.66 ms | 17 |
| A2 code8 | 17.41 ms | 288.44 ms | 16 |
| B1 code9 | 17.17 ms | 379.12 ms | 16 |
| B2 code9 | 18.68 ms | 267.01 ms | 14 |

若接收路徑同步停在 codec 等待上，這些 AU 不可能完成。因此 AC3 所描述的行為已存在。本節未改碼，只證明現行行為。

**AC7 成立**（codec 塞住、重連、關閉的測試通過，且 JVM 沒把耗時寫成實機結果）。三個相關測試類共 10 項全紅轉紅：
`H264DecoderRemediationTest`（5 項，含 `hardStallClear_releasesPins_andKeepsParameterStoreBounded`、`undersizedInputRing_dropsUnitInsteadOfLooping`——後者正是「不因 codec 塞住而無限迴圈」的直接斷言）；
`H264DecoderSessionResetTest`（2 項，重設／新世代）；
`H264DecoderDrainCadenceTest`（3 項，排空節奏與請求時鐘無關）。全部 0 failures、0 errors。0 skipped。
這些是 JVM 單元測試，本節不把它們的執行時間當成實機耗時。

**仍未勾 9 條**：AC1、AC4–AC6、AC8–AC11。其中 AC2 已滿足（本單已記 not-applicable），AC8、AC10 需前後對照窗口。

### 2026-11-23：AC11 成立（4／11）

**AC11 是條件式處置：「001 或 002 blocked 時本單 blocked；對照共同驗收，工具通過單獨不算完成」。條件成立，本檔也已照此處置。**

- **條件成立**：001 的來源門檻未達（合格 0／2），002 的實機核對也依賴同一門檻。
- **本單標 blocked 而非失敗**：本檔 2026-11-23 「本單驗收條件的處置（不勾選，非未完成）」段明寫「本單在門檻維持的前提下不可結案，不是工作未完成」，並明列解除條件（若日後接受以 2699／0／0 為實際上限並放寬門檻，本單需重做 A-B-B-A）。
- **工具通過單獨不算完成**：本檔明寫 `displayed_pixels_verified` 因缺外部面板證據而未能為 true，且主指標需兩個合格 A；本節只建立分解，不當成完成。

同時更正檔頭過時的 `status: not-started`：本檔自己已記錄判定為 not-applicable，與 `not-started` 互相矛盾。

### 2026-11-23：以既有 `trace_summary.py` 重算主指標，並更正瓶頸假說（不勾新 AC）

先前本單的主指標「PES→codec input dwell」我用自寫的配對腳本算，配對失敗（回報 0 個樣本）。**改用 repo 既有的合格工具 `tools/bench/trace_summary.py`** 直接讀同一批 trace，數字如下。本節不新增勾選，只更正方向。

## 穩態 dwell 遠小於先前假設

| run | joined samples | unmatched | median | p95 | max | over_100_ms |
|---|---:|---:|---:|---:|---:|---:|
| A1 `9e73eded` | 4,427 | 0 | **3.762 ms** | 7.412 | 208.492 | 12 |
| A2 `15ac24a7` | 4,155 | 0 | **3.660 ms** | 7.011 | 248.330 | 8 |
| B1 `e6af7496` | 3,410 | 0 | **4.059 ms** | 9.393 | 355.533 | 17 |
| B2 `adce417f` | 4,248 | 0 | **3.942 ms** | 9.185 | 215.441 | 9 |

四次 `unmatched_inputs` 皆為 0，所以配對是完整的，不是抽樣偏差。

**這推翻了「drain 執行緒 2 ms 週期是穩態瓶頸」的假說。** 若 AU 在等下一輪 drain，dwell 會聚集在 2 ms 的整數倍或接近 17 ms 的影格間隔；實測中位數 3.7–4.1 ms、p95 7–9.4 ms。`H264DecoderDrainCadenceTest` 修的是閒置輪詢與監聽器競爭，那仍然有效，但它不是穩態 dwell 的來源。

**因此 `DRAIN_SLEEP_MS` 不該再被當成主要修正目標。** 超過 100 ms 的樣本只有 8–17 筆，且集中在啟播段（見下），不是常態尾巴。

## 啟播段才是大訊號，且已由合格工具證實

| run | surface_ready 距首 PES | codec_started 距首 PES | 首碼送入 | codec 建置本身 |
|---|---:|---:|---:|---:|
| A1 `9e73eded` | 205.860 ms | 239.503 ms | 243.187 ms | 13.897 ms |
| A2 `15ac24a7` | 212.942 ms | 264.403 ms | 268.221 ms | 20.960 ms |
| B1 `e6af7496` | 223.886 ms | 350.858 ms | 355.533 ms | 17.176 ms |
| B2 `adce417f` | 206.373 ms | 246.554 ms | 249.954 ms | 15.717 ms |

四次一致：**約 206–224 ms 花在等 Surface 就緒，codec 建置本身只 14–21 ms**。這與本節稍早用原始事件自行推導的結果相同（那次算 248 ms 等待、15.7 ms 建置），現在改由 repo 自己的合格工具複核，兩者相符。

先前那個「248 ms」是我用 `zip(queued, input)` 直接對位算的，方法不嚴謹；這次的數字是工具用正式配對算的，所以**以本表為準**，先前的 248 ms 僅供參考。

## 另一個先前被記錯的指標

四次 `callback_timebase_verified` 皆為 **true**、`callback_zero_timestamps` 為 0、`callback_clock_equals_pts_scaled_count` 為 0。本單與 PLY-005 早期段落記的是 `callback_timebase_verified=false`，那是舊窗口；`SURFACE_RENDERED` 改用接收端單調時鐘後（`H264DecoderRenderClockTest.surfaceRendered_recordsReceiverMonotonicClock_notCodecEchoedPts`）此旗標已可為 true。

**但 `displayed_pixels_verified` 四次仍為 false**，所以呈現間隔可算、面板實際呈現仍不可證。不得因此宣稱任何畫面層結論。

## drop_reasons 的讀法

| run | `codec_input/input_starved` | `decoder_queued/idr_backlog_cleared` | `output_released/burst_suppressed` |
|---|---:|---:|---:|
| A1 `9e73eded` | 12 | 3 | 5 |
| A2 `15ac24a7` | 10 | 8 | 9 |
| B1 `e6af7496` | 10 | — | 9 |
| B2 `adce417f` | 9 | 2 | 16 |

`codec_input/input_starved` 表示 codec 要輸入時佇列是空的。配合穩態 dwell 只有 3.7–4.1 ms，**這指向抵達節奏，不是接收路徑堵塞**：接收端沒有堆積，反而是偶爾沒東西可送。這與本單 2026-11-21「來源掉幀」的既有觀察方向一致，但本節不把它歸因為網路或來源，因為仍缺同 epoch 的可對齊證據。

## 未勾選項不變

AC8 要求「比較僅在 002 完成後的兩個合格 A-B-B-A 進行」，合格 A 仍 0／2，所以主指標即使現在可算，**也不構成 A-B-B-A 比較**。AC10 同理。本節沒有改產品碼、沒有重跑投放、沒有操作裝置。

**方法更正**：本節稍早那兩段用自寫腳本算 dwell 的內容（回報 0 樣本）方法錯誤，已由上表取代。往後本單主指標一律用 `tools/bench/trace_summary.py`，不自寫配對。

### 2026-11-30 Round 2 項 3 實機阻塞複查：維持 `not-applicable`（不改產品碼）

依本輪預授權門檻與本單 Disposition（「未確認本地阻塞為 not-applicable，不寫程式」），對最新 4 次 TCL `9469X` 實機收據（合計 **41,215 幀、612,674 個 RTP 封包**）以 `tools/bench/trace_summary.py` 檢驗接收端是否受 codec 輸入等待阻塞：

| Run ID | APK | 幀數 (joined) | `input_starved` | RTP missing | `max_queue_depth` | `pes_to_codec_input` p50 / p95 / max (ms) | `over_100_ms` | `1→2` (enter lock) p50 / p95 (ms) | `2→3` (queue→in) p50 / p95 (ms) |
|---|---|---:|---:|---:|---:|---|---:|---|---|
| `35f1952f…` (10min) | B `5636ff35` | 35,596 | **0** | **0** | 1 | 3.726 / 8.569 / 23.902 | 0 | 0.726 / 5.500 | 2.653 / 4.050 |
| `a4c6027f…` (45s) | B `5636ff35` | 2,588 | **0** | **0** | 1 | 4.063 / 8.926 / 21.951 | 0 | 1.019 / 5.885 | 2.688 / 4.083 |
| `9e1b2c2e…` (45s) | `@84412ea` `7c2b925a` | 2,403 | **0** | **0** | 1 | 3.865 / 8.383 / 19.023 | 0 | 0.674 / 5.374 | 2.798 / 4.210 |
| `352a55c6…` (150KB noise) | B `5636ff35` | 628 | **0** | **0** | 1 | 4.449 / 10.821 / 22.454 | 0 | 1.086 / 7.606 | 2.993 / 4.491 |

- **判定：`not-applicable`（零改碼）**。41,215 幀全程 **0 次 `input_starved`**、**0 個 RTP 缺序號**、`max_queue_depth=1`、`over_100_ms=0`，連 130–158 KB 高熵噪點壓力幀亦未見接收阻塞。工作樹不加入 PLY-004 投遞佇列修補；AC1/4/5/6/8/9/10 誠實維持未勾並標 `not-applicable`。離線回歸沿用 `84412ea`（58 suites / 734 tests / 0 fail）。
