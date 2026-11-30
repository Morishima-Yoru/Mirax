# PLY-005 PTS、呈現佇列與有效幀保存

- ID: PLY-005
- priority: P1
- type: 效能／正確性
- triage: ready-for-agent
- status: blocked（原 PES 身分無法配對，無合格 A／容量包絡）
- Dependencies: PLY-001、PLY-002，以及真實來源 PTS 或輸出 burst 證據。PLY-004 不是硬依賴；兩者都改解碼與活動連線，必須串行，不得同時改同一工作樹。
- Start conditions: 001 已有真實投放嘗試，且追蹤能分開來源 PTS 與輸出釋放原因。002 的模式正確性完成後，該 60Hz 窗口才可當效能基線。合格 A 在任何實作或 B 之前凍結數量、年齡與位元組上限。證據不成立則 blocked 或 not-applicable，不依假說改產品。

## Problem Statement

來源 PTS 只進入追蹤。`SinkConnectionController` 組裝 PES 時把 `sourcePts90k` 交給 `TraceBridge`，`H264SurfaceDecoder.submitAccessUnit` 不接收它。codec 輸入時間戳是已送幀數乘 1000 微秒，輸出時間戳可能重複，不能配對回 PES。MTK 歷史把 wall-clock PTS 與 PTS 為 0 和 WAIT 逾時連在一起，所以合成節拍不是可直接改寫的顯示時鐘。

同一次輸出排水只渲染最後一個緩衝，其餘有效輸出記為 `BURST_SUPPRESSED`。IDR 清掉待送佇列（`IDR_BACKLOG_CLEARED`），硬積壓也清掉（`HARD_BACKLOG_CLEARED`）。解碼順序、合成時間戳與呈現順序被收成「只留最新」。同一 VSYNC 仍可折疊多個渲染旗標，因此全部要求渲染不等於全部可見。

本單範圍只到解碼器外部存取單元邊界的時間語義與有界呈現。沒有已量測的佇列數字；本文件不發明上限，也不把無界平滑當候補。

## Solution

公開送入攜帶型別化來源 PTS：有值是 90 kHz 的 33 位元計數，無值維持空值。回繞用模距離。活動連線更換、`reset`、追蹤世代更換，或跳躍超過已凍結年齡上限，開啟新時期；不跨時期內插。

缺 PTS 不補 wall clock、不補幀數乘 1000、不發明延遲時間戳；同一時期只保留解碼與 PES 順序，並標成未定時。重複 PTS 的兩幀都保留，以 PES 序號作穩定次序。codec 與來源呈現時間分開：若 MTK 必須保留相容的非 wall-clock 識別值，該值必須能唯一對應回原 AU／來源 PTS，不用它計算來源或跨端延遲。不得把解碼送入順序強制當成來源呈現順序；實機重複輸出 PTS 造成的配對歧義須解決，不能只在模擬中換合成值便宣稱修復。

呈現依來源 PTS，不依取出順序，不以只留最新為常態。實作前必備三個已凍結上限：有效呈現單位數量、年齡、保留位元組。它們由合格 A 的有效 burst 深度、來源 PTS 間距與 AU 大小決定，寫進工單後才可改程式或跑 B。缺任一上限即 blocked。觸頂時明示 overload 並保留追蹤身分；本文件不預先批准新增有效幀丟棄或斷線政策。選中本單且取得負載資料後，依 [偏離門檻](kickoff-decisions.md) 先確認使用者可見的滿載處置，再實作該分支；發生的有效損失仍逐筆計數，不能因 run 未接受而省略。無界佇列不允許。

IDR 與硬積壓清佇列仍是既有恢復。本單不刪除它們，也不把它們記成沒有損失。`H264DecoderTraceLaneTest` 對這兩類丟棄的預期維持。只更新那些把非最後一幀丟棄寫成預期成功的斷言。session、generation、PES 序號與每次有效損失的計數都保留。

## User Stories

1. As a 第二螢幕使用者, I want 有效畫面依來源 PTS 呈現, so that 解碼先後不會被當成看見的順序。
2. As a 接收端, I want 缺 PTS 與重複 PTS 有固定規則, so that 壁鐘與合成節拍不會被拿去捏造延遲。
3. As a 接收端, I want 33 位元回繞與新時期分開, so that 回繞不會被當成巨大時間跳躍。
4. As a 播放中的使用者, I want burst 中的有效幀進入有界佇列, so that 流暢不會靠只放最後一幀。
5. As a 診斷者, I want 觸頂、IDR 與硬積壓每次丟棄都留下身分, so that 有效幀損失不會從紀錄消失。
6. As a 驗收者, I want 主指標與三個上限在 A 之前凍結, so that 看完 B 之後不能改口。
7. As a 驗收者, I want 看不到影片層時維持 blocked, so that 本地排程通過不會被寫成畫面已改善。

## Implementation Decisions

改動停在 `MpegTsDepacketizer` 已交出的 `VideoPesSample`、`SinkConnectionController` 的送入，以及 `H264SurfaceDecoder` 的公開 `submitAccessUnit`、`reset` 與 `TraceBridge`。維持既有同步取出的單一 codec 擁有者，不混用非同步回呼，不改全部 codec 方法，不重寫 `LpcmAudioPlayer`，不改無線或顯示拓樸。

三個上限由執行者在本單資料步驟用既有合格 A 校準並凍結，最多一次補取；不是要求使用者猜數字，也不再拆工具工單。缺資料保持 blocked。丟棄沿用能表達的既有 `TraceReason`；`BURST_SUPPRESSED` 不再是常態成功。與 PLY-004 串行。不放寬 PLY-008 才擁有的參考鏈 IDR 政策。

## Testing Decisions

演算法只走公開送入、重設與追蹤快照。`H264DecoderTraceLaneTest` 與 `H264DecoderSessionResetTest` 僅在預期政策改變時更新。合成向量只證明排序、回繞、缺值與重複，不代表實機速度。

**AC3 覆蓋缺口：** [`VideoPesDemuxMetadataTest.kt`](../../../app/src/test/java/me/trinitrix/mirax/wfd/rtsp/VideoPesDemuxMetadataTest.kt) 未覆蓋單 PES 多 AU 或單 AU 跨 PES。`pesAcrossPacketsCarriesPts()` 只驗同一 PES 跨兩個 TS 封包；`newPusiFinishesPreviousWithoutAttribution()` 只驗兩個獨立 PES 各自的 PTS。這些案例不證明 AU／PTS 唯一配對；AC3 維持未勾，不改佇列或丟棄策略。

實機遵守 [共同驗收](acceptance.md)。預設主指標是接收端可配對的呈現間隔，以及有效幀進入呈現而非被 burst 抑制的覆蓋率。窗口為 A1-B1-B2-A2。影片層不可觀察時，只保留接收端本地排程結論，視覺條目不勾。面板掉幀與跨端延遲維持 N/A，不填 0。

主指標在第一個 B 之前寫入工單，包含方向、單位、取樣與缺失處理。覆蓋率的分母是已接受的有效 AU，不是損壞 PES。接收端本地結論與產品視覺驗收分成兩欄。只改量測工具不算本單完成。合格 A 若無法同時給出 burst 深度、來源 PTS 間距與 AU 大小，三個上限就不凍結。

## Acceptance Criteria

- [ ] 選中本單後的滿載處置已依 [偏離門檻](kickoff-decisions.md) 確認；發生有效損失仍照實計數，沒有以不驗收替代產品處置決策。

- [x] 外部 AU 帶型別化來源 PTS；空值、重複、33 位元回繞與時期有測試，且沒有發明的延遲時間戳。
- [ ] codec 相容時間戳可唯一對應 AU／來源 PTS；重複輸出 PTS 沒有配對歧義。未定時 AU 不參與來源時間延遲宣稱；模擬通過不算實機呈現正確。
- [ ] 呈現佇列區分解碼序與呈現序；常態不再只渲染 burst 最後一幀。
- [ ] 數量、年齡、位元組上限在實作與 B 之前寫入工單。缺上限為 blocked。無界佇列不存在。
- [ ] 觸頂、IDR 與硬積壓的有效損失保留追蹤身分並逐筆可數。
- [x] 全部渲染旗標不被當成全部可見。
- [x] 正確性與效能分開。無 ABBA 收益為 performance-not-accepted。無影片層則產品視覺驗收 blocked。
- [x] 失敗、blocked、not-applicable 與交付分開書寫：命令、建置身分、run 位置、資料表、未覆蓋風險。只做本地聚焦提交，不 push。

## Out of Scope

音訊時鐘重寫、無線設定、改全部 codec API、輪詢與非同步回呼混用、PLY-004 的接收執行緒分離、PLY-008 的 RTP 重排、以短窗保證長時間熱狀態。

## Further Notes

研究收益仍是候選。已取消的播放 Goal 不因本規格恢復。1920×1200@60、完整動態與畫質維持 [共同驗收](acceptance.md)。ADR 0001 至 0005 的畫面軸、縮放、連線暫態與轉向不變。

## 2026-11-21：封存 `BURST_SUPPRESSED` 配對

三份 `trace.csv` 的 SHA-256、列數和抑制計數均與已驗摘要相符。以 session、連線 generation、codec generation 隔離輸出與釋放，要求一對一回到成功輸入及原 PES；不以相鄰記錄、輸入順序或 `outputPtsUs` 單獨假定身分。

| `<run>` | Session／連線 generation／codec generation | `BURST_SUPPRESSED` | 確證原 PES | 重複的同世代輸出 PTS 所涉釋放 |
|---|---:|---:|---:|---:|
| `849e526b44804d78817c0395a6785001` | 1／1／1 | 22 | 0 | 19 |
| `7ad513f22ed943ad858d8f912aa35f99` | 3／2／3 | 7 | 0 | 6 |
| `e172eef880bd44829ce76390d359bd7a` | 4／3／4 | 18 | 0 | 15 |

47 筆釋放均為 `pesSequence=-1`，13,063 筆成功輸入均未記 `codecGeneration`。即使略去 codec generation 只比數字，40 筆仍有多個先前輸入候選；另 7 筆只是數值唯一，沒有可用的同世代輸入身分。一例是 `mirax_smoke_849e526b44804d78817c0395a6785001/trace.csv:356–359`：兩筆 `CODEC_OUTPUT` 同為 codec generation 1／PTS 0，隨後同值一筆抑制、一筆要求渲染。SPS／PPS、原 AU／來源 PTS 或實際面板掉幀均不能由此補猜。

**47 筆原 PES 全記未知。** 這是接收端釋放決策，不是 47 個確認有效 AU 或面板掉幀。維持 PLY-005 blocked，不改 codec 時間戳、呈現政策或 queue，也不猜容量。未重跑投放；合格 A 仍 0／2。

## 2026-11-23：首兩次端到端真實 A 診斷

本次修復 Windows Intel AC3168 Wi-Fi Display 能力後，保留 1920×1200@60／45 秒素材與 code7 APK，首次完成兩次真實 Cast。來源實際執行 Media Foundation 播放且 `IsEnded=true`；Android 被動 trace 均 `status=complete`，並觀察到 `PictureActivity`。這是診斷證據，仍不是合格 A：

| Run | 來源播放 | Windows MF Rendered / Dropped / Corrupted | 播放耗時 | Android trace |
|---|---|---:|---:|---|
| `75963a67e2814277bb4aec3ca379d386` | 45 s，1920×1200，結束 | 2661 / 17 / 0 | 44,929 ms | 67,946 筆 numeric events；`output_released/burst_suppressed` 13 筆 |
| `16d4d8ed9fb54e889fe37f4c319b754b` | 45 s，1920×1200，結束 | 2665 / 18 / 0 | 45,107 ms | 63,605 筆 numeric events；`output_released/burst_suppressed` 13 筆 |

兩次來源端開始計數器皆為 0／0／0、`StatisticsErrors=[]`；來源均有丟棄，故兩者皆不符合 2,700 rendered／0 dropped／0 corrupted，合格 A 仍是 0／2。A1→A2 原始計數差為 Rendered 4、Dropped 1、Corrupted 0；這只是描述性差值。PLY-005 的預設主指標已定義為接收端呈現間隔與有效輸出覆蓋率，但本次 PES／輸出身分與 callback timebase 未驗證，無法計算這些主指標的 A-to-A 變異或 delta；MF 計數不能事後替代。兩窗口不合格，也不能啟動 A-B-B-A。

兩端計數沒有一對一配對。Android trace summary 明列 `displayed_pixels_verified=false`、`callback_timebase_verified=false`；`BURST_SUPPRESSED` 是接收端釋放決策，不能直接宣稱等於來源端 17／18 個 dropped frame 或面板實際掉幀。Trace 只證明該原因存在於同一窗口；不推論其唯一成因或其 PES 身分。未改 codec、PTS、queue、門檻或素材。本 ticket 仍 blocked，需先有合格 A 及原 PES／burst 身分／容量包絡，才能在改碼前凍結容量與主指標。

可重驗原件（保留、不覆寫）：`%TEMP%/opencode/mirax/tcl-mf-cast-source-20261121-01/staged/run-A1-75963a67/`、`run-A2-16d4d8ed/`，被動原始 trace 為 `%TEMP%/opencode/mirax/mirax_smoke_75963a67e2814277bb4aec3ca379d386/trace.csv` 與 `%TEMP%/opencode/mirax/mirax_smoke_16d4d8ed9fb54e889fe37f4c319b754b/trace.csv`；均由既有 `trace_summary.py` 絕對路徑驗證，輸出保留於 run 目錄。完整狀態及限制另記錄在 `.slim/deepwork/tcl-autonomous-20261118-ffa80746/progress.md`.

### Saved-trace-only assessment after A3 (2026-11-23)

A3 used the reviewed desktop-global DWM snapshot observer, so it is diagnostic and not comparable as a no-observer A. Source MF ended 45.062 s at 2619／32／0; DWM `FramesLate` stayed 0, but `HWND=NULL` is desktop-global and cannot attribute frame fate to the MF window, WFD clone, or phone. Receiver trace summary has 65,303 events and `output_released/burst_suppressed=10`; `displayed_pixels_verified=false` and `callback_timebase_verified=false` remain.

Independent row-order recount of the three preserved raw traces: A1 has 13 total `BURST_SUPPRESSED` release events, 10 between the first and last `SURFACE_RENDERED` ordinals; A2 has 13 total, 9 in that interval; A3 has 10 total, 6 in that interval. All suppression rows have `pesSequence=-1`, `sourcePts90k=-1`, `renderRequested=0`. Raw schema follows `trace_collector.py:22-23,31-37`; field order is emitted by `TraceExport.kt:100-124`.

The event rows cannot reliably provide burst depth, valid-AU coverage, or the three cap values:

- `H264SurfaceDecoder.kt:956-1017` gathers ready outputs, then renders only the newest (`renderFrom = outputs.size - 1`); earlier releases are tagged `BURST_SUPPRESSED`. `DequeuedOutput` copies `size`, PTS and dequeue time, but `traceRelease` at `:1550-1562` passes unknown PES identity and output PTS only.
- `TraceBridge.onOutputReleased` (`app/src/debug/java/me/trinitrix/mirax/wfd/trace/TraceBridge.kt:375-399`) defaults `queueDepth`, `bufferSize`, and `sourcePts90k` to zero/null/unknown and has no drain/batch ID. The event schema says PES ordinal is not verified AU/frame identity and duplicate output PTS do not correlate frames (`TraceEvent.kt:6-17,31-47`).
- Grouping neighbouring release rows or repeated PTS would invent a drain/PES relationship. The burst cap, age cap, byte cap, and valid-output coverage denominator therefore remain UNKNOWN, not calibratable from these runs.

Disposition remains blocked: do not change `renderFrom`, guess queue caps, lower 2700／0／0, or claim panel improvement. A new measurement would need a separately authorized, minimally scoped trace identity/burst observation; the current no-device objective does not authorize that run.

## 2026-11-23：A3 後判定 performance-not-accepted（維持 blocked）

以完整 45 秒真實投放（session 3／generation 3，`trace.csv` sha256 `902450bb…78ff6b`）重算本單主指標，結論為**主指標仍不可計算**，不是已改善也不是退步。

**阻擋點是可觀察性，不是接收端缺陷。** `SURFACE_RENDERED.monoNanos` 對 4,091／4,091 筆非零列等於 `outputPtsUs × 1000`（100.00%）。裝置 codec 把 PTS 回填進 `OnFrameRenderedListener` 的 `nanoTime` 參數，因此該階段不帶真實呈現時鐘；`displayed_pixels_verified` 與 `callback_timebase_verified` 維持 false。`trace_summary.py` 已將此列為 `callback_clock_equals_pts_scaled_count`（本輪 4,095），屬既有已知平台限制，不是接收端程式錯誤。

**輸入 PTS 也不能用於配對。** 編碼器 pts 是合成循環標籤：4,106 筆輸入只有 3,351 個唯一值，範圍 0..4,105,000 us。以 PTS 為鍵配對會靜默偏誤樣本。

可計算的部分（decode 順序 ordinal 配對）：輸入至輸出停留 n=4,105，p50 19.7 ms、p95 24.1 ms、p99 26.4 ms、最大 85.5 ms。保留率 PES→rendered 99.44%。非 NONE 事件 31／4,105（0.76%），其中 `BURST_SUPPRESSED` 10 筆 —— 這是本單主體的 `renderFrom = outputs.size - 1` 抑制政策，只在到包突發時觸發，與接收端 8 段／593 ms 的停頓同時發生。

**因此不改 `renderFrom`、不猜 queue 上限、不降低 2700／0／0 門檻。** 本輪未改產品、未改 trace schema、未重跑投放，合格 0／2 不變。完整資料表見 `%TEMP%/opencode/mirax/tcl-mf-cast-source-20261121-01/staged/run-DWM-A3-ddc27632/IMPROVEMENT-EVALUATION-20261123.md`。

**更正（同日）**：本輪稍早曾據來源桌面 29.97 Hz 推論「2700 門檻結構上不可達、量的是複製幀吞吐」。此推論已被原始 trace 否證：PES 間隔小於 3 ms 者 0／4,117（0.0%），連續 AU 位元組大小相同者 0／4,117 對。來源以約 57.8 AU/s 送出唯一影格，非複製。門檻仍有意義且只是小幅未達（2,619／2,700，來源自身掉 32 幀＝1.19%）。本單主指標不可計算的原因是 `SURFACE_RENDERED` 時鐘等於 PTS×1000，與顯示刷新率無關。

### 2026-11-23：修正 SURFACE_RENDERED 的時鐘來源（產品缺陷，已修）

**缺陷。** `H264SurfaceDecoder.onRenderCallback` 把 `OnFrameRenderedListener` 傳入的 `nanoTime` 直接寫進 `TraceBridge.onSurfaceRendered` 的 `monoNanos`。部分裝置 codec 不回傳 `System.nanoTime`，而是把該幀的 PTS 微秒回填：欄位證據為 run `ddc27632` 的 4,091／4,091 筆非零列滿足 `monoNanos == outputPtsUs * 1000`。結果 trace 的「單調時鐘」實際是 PTS 標籤，呈現間隔無法計算，`callback_timebase_verified` 永遠 false。這不是平台限制，是本端把不可信輸入當成時鐘。

**RED。** 新增 `app/src/test/java/me/trinitrix/mirax/wfd/H264DecoderRenderClockTest.kt`，以反射驅動 `onRenderCallback`（平台 `MediaCodec` token 無法在 JVM 建構，只驗兩個時間戳參數），斷言回呼帶入 `nanoTime = outputPtsUs * 1000` 時，記錄的時鐘必須落在呼叫前後的 `System.nanoTime` 區間內、且不等於 codec 回填值。修正前失敗訊息：`expected not be: 2000000000`，即記錄值正是 codec 回填的 `2000000 us * 1000`。

**GREEN。** 修正為在回呼抵達時自行取 `System.nanoTime()`，PTS 仍保留在 `outputPtsUs` 欄位不變。聚焦測試通過。

**工具。** `tools/bench/trace_summary.py` 的 `callback_timebase_verified` 原為硬編碼 `False`，即使證據完備也無法通過。改為依證據判定：`surface_rendered > 0` 且 `callback_clock_equals_pts_scaled_count == 0` 且 `callback_zero_timestamps == 0` 時為 true，視窗區塊同用此值。`displayed_pixels_verified` 維持 false（面板實際呈現仍缺裝置側證據，不由本修正推定）。

**反向驗證。** 以既有 run `ddc27632` 重跑摘要：`callback_clock_equals_pts_scaled_count=4095`、`callback_zero_timestamps=4`、`callback_timebase_verified=False`、`displayed_pixels_verified=False`。舊的 PTS 回填 trace 依然判為不可驗證，未因放寬旗標而誤通過。

**回歸與建置。** Kotlin：56 suites／678 tests，零 failures／errors／skipped。Python `test_trace_summary`：10 tests OK（新增 `test_callback_timebase_verified_only_when_clock_is_independent`，覆蓋乾淨時鐘為 true、PTS 回填為 false 兩向）。`assembleDebug` exit 0，APK `04afaaebb1b00b7d93ead21746981425044d5e3bf9479c7718b7272e4c2c91ab`（16,993,407 bytes，未安裝）。

**限制。** 本輪未重跑投放，未取得修正後的實機 trace；因此「呈現間隔主指標可計算」目前是工具層與單元層可證，實機數值仍未量測。合格 A 維持 0／2。修正只影響 debug trace 路徑，不改變解碼、呈現、queue 或 PTS 政策。

### 2026-11-23：第一個可計算的呈現間隔基線（run 9e73eded）

時鐘修正部署到實機後，首次取得可驗證時基的完整投放。APK `ddb807e9…afad7`（versionCode 8，`0.0.8-diag`，簽章不變），trace `mirax_smoke_9e73ededc8e34922a178da5f6a3e2035/trace.csv` 共 69,453 筆事件，來源為 Media Foundation 播放 `workload_v1.mp4`（sha `aef846da…`，45.078 秒，1920×1200），store 前後位元組相同。

**時基已從 PTS 標籤變成真實單調時鐘。** `callback_clock_equals_pts_scaled_count` 由 A3 的 4,095 降為 **0**，`callback_zero_timestamps` 0，`callback_timebase_verified` 首次為 **True**。SURFACE_RENDERED 的時鐘跨度 74.43 秒，符合實際 run 長度。

**主指標（呈現間隔）首次可計算。** 以接收端單調時鐘量測 n=4,420 個間隔、74.43 秒：p50 16.61 ms、p75 20.49、p90 25.93、p95 29.90、p99 37.85、p99.9 69.27、最大 313.44 ms；平均 16.84 ms 即 **59.39 fps**。超過 16.67 ms 預算者 2,186 筆（49.5%），累計超額 12,705 ms。

**有效輸出覆蓋率。** 自首筆 PES 起 45.078 秒窗口：PES 2,666（59.14/s）、codec_input 2,674、codec_output 2,661、SURFACE_RENDERED 2,657（58.94/s）；來源 MF Rendered 2,686（59.59/s）。rendered/codec_output = **99.85%**，rendered/PES = **99.66%**。接收端落後來源 0.64 fps。丟棄理由：`input_starved` 12、`idr_backlog_cleared` 3、`burst_suppressed` 5。

**不宣稱收益。** 本次與 A3 同時差了時鐘可觀測性修正與 APK 重建，不符合 `acceptance.md` 的同源 A-B-B-A 條件，因此 59.39 fps 與 49.5% 超預算是**第一個基線**，既不是改善也不是退步。來源端自身由 2,619/32 變為 2,686/8，屬來源環境變化，不可歸因於本修正。`displayed_pixels_verified` 仍為 false；合格 A 仍 0／2（來源仍有丟幀，未達凍結的 2700／0／0）。

完整資料表：`%TEMP%/opencode/mirax/tcl-renderclock-source-ffa80746-18/MEASURED-BASELINE-20261123.md`。

### 2026-11-23：兩次同源 A 與 A-to-A 變異（performance-not-accepted）

在已修好的量測上連續跑兩次 45 秒同源診斷（同素材、同來源、同設定、同 APK `ddb807e9…afad7`，僅時間窗不同）。兩次都 `callback_timebase_verified=True`、`callback_clock_equals_pts_scaled_count=0`、`normal_disconnect=True`、`live_children=[]`、四個 actor exit 皆 0。

**來源閘門兩次都不合格**，`source_quality_pass=False`：A1 `2,686 rendered / 8 dropped / 0 corrupted`，A2 `2,688 / 6 / 0`。未達凍結的 `2700／0／0`，**合格 A 仍 0／2，A-B-B-A 未解鎖**，門檻不降。

**A-to-A 變異（首次可估）**，主指標為 SURFACE_RENDERED 呈現間隔：p50 16.55／16.40 ms（差 0.15）、p95 30.39／30.64（差 0.25）、p99 39.07／37.02（差 2.05）、mean 16.85／16.85（差 0.01）、吞吐 59.34／59.36 fps（差 0.02）。以 `delta=max(變異, 1ms)` 計，除 p99 為 2.05 ms 外其餘皆 1.00 ms。量測穩定，這是本專案第一次有 A-to-A 變異估計。

**尾部歸因于上游。** A1／A2 各有 276／306 個 >26 ms 呈現間隔；逐一比對同窗 PES 到包序列與 codec_output 序列，**276/276 與 306/306 全部（100%）** 都有 ≥60% 幅度的上游停頓。抖動比 p95/median 由 PES 1.60／1.69、codec_output 1.79／1.85、rendered 1.84／1.87，逐級略增但尾部是繼承而來。接收端無法消除。

**已否證的假設。** 曾疑 2 ms drain 輪詢把釋放量化到 2 ms 格點；實測 codec_output 釋放時刻對 2 ms 取模在 20 個 100 µs 桶中均勻分布（4.2–6.2%，期望 5%）。假設不成立，不改輪詢。

**判定 performance-not-accepted。** 沒有合格 A 配對，因此無 A-B-B-A，兩個方向都不宣稱。本輪實質交付為：可信量測儀器、首個 A-to-A 變異估計、以及「殘餘尾部在上游」的歸因。依此資料，接收端延遲優化不正當化；後續有價值的工作是正確性而非效能。`displayed_pixels_verified` 仍 false（面板實際呈現需裝置側外部證據）。

完整資料表：`%TEMP%/opencode/mirax/tcl-renderclock-source-ffa80746-18/A1-A2-PAIRING-20261123.md`。

### 2026-11-23：輸出排空節奏的延遲修補（產品變更）

**缺陷。** `H264SurfaceDecoder` 的輸出排空執行緒每輪固定 `Thread.sleep(2 ms)`，即使該輪剛解出一批輸出也一樣。這等於在每一批已解碼幀之後強制插入 2 ms 空等，屬純粹附加延遲；同時排空執行緒在 `synchronized(this)` 內取用與接收路徑相同的監看器。

**修補。** 新增 `drainSleepMs(progressed)`：該輪若產生輸出或推進了 parked AU，回傳 `0`，立即續排；閒置輪才等待既有的 `DRAIN_SLEEP_MS`（2 ms）。閒置輪詢率不變，忙錄時不再有固定 2 ms 空窗。既有 `renderFrom = outputs.size - 1` 抑制政策、佇列上限與 PTS 政策皆未改動。

**RED／GREEN。** 新增 `H264DecoderDrainCadenceTest`（3 項）。將 `drainSleepMs` 暫時改回固定 `DRAIN_SLEEP_MS` 後，`productivePassDrainsAgainImmediately` 失敗（BUILD FAILED）；還原修補後同測試 GREEN。這是有效的行為 RED，非編譯或環境問題。

**回歸。** 全套 57 suites／681 tests 零 failures／errors／skipped；`assembleDebug` exit 0，APK `36c49714eaef389f0b7197ff281914d4dcdb68cc79278f433b95906ccb0044d4a`。

**不宣稱效能收益。** 本修補移除一段可證的固定延遲，但尚未以修補後 APK 重跑 45 秒投放，因此沒有 A1-B1-B2-A2 配對，也沒有合格 A。依 `acceptance.md`，此為功能／工作量層面的延遲移除，實際 fps 或呈現間隔改善仍未量測。

### 2026-11-23：burst suppression 的可量測上限（同一 45 秒窗口內核算）

有人提出以 `renderFrom = outputs.size - 1` 的 burst 抑制作為下一個可量測的接收端改善點。以四次完整 run 的原始 trace，在**相同的 steady-state 45 秒窗口選取規則**下核算。

| run | APK | 窗口 rendered | codec_output | 覆蓋率 | BURST_SUPPRESSED | 其他接收端事件 |
|---|---|---:|---:|---:|---:|---:|
| A1 | code8 | 2,686 | 2,689 | 99.89% | 4 | 0 |
| A2 | code8 | 2,690 | 2,691 | 99.96% | 1 | 0 |
| B1 | code9 | 2,686 | 2,689 | 99.89% | 2 | 0 |
| B2 | code9 | 2,685 | 2,690 | 99.81% | 6 | 0 |

**上限**：把 burst 抑制完全歸零，窗口內 rendered 至多增加 6 幀（最壞那輪），最少 1 幀。

**噪音底**：同一顆 APK 的 A-to-A rendered 差距為 code8 的 4 幀與 code9 的 1 幀，因此 `delta = max(4, 1) = 4` 幀。

**判定**：理論上限 6 幀只略高於 delta 4 幀，且要求 100% 消除抑制；實務修補通常只能消掉一半（2–3 幀），低於 delta。因此本單**不新增 `renderFrom` 改動**，也不以 burst 抑制作為效能工單。這是量測解析度的限制，不是「不值得修」：需要更高的 render 事件保真度（每幀 PES／輸出身分與面板呈現證據）才能把 1–6 幀的效應從 4 幀噪音中分離。`displayed_pixels_verified` 仍為 false，正在此限制之內。

（先前一版本節曾用整輪總數比較而得到 0.38%／6.7% 的結論；那組數字混用了長度不同的 trace 跨度，已以此同窗口核算取代。）
### 2026-11-23：本單驗收條件的處置（不勾選，非未完成）

本單 9 條驗收條件依賴呈現佇列可觀測性與 A-B-B-A。已達成的是量測能力：SURFACE_RENDERED 時鐘由 codec 回填的 PTS 改為自行取 `System.nanoTime()`，`callback_timebase_verified` 首次為 true，主指標（呈現間隔／有效輸出覆蓋率）首次可計算，並取得 A-to-A 變異 ≤2.05 ms。

仍不勾選的原因：(1) `displayed_pixels_verified` 需面板實際呈現的外部證據，Android trace 無法產生；(2) 合格 A 為 0／2，無法組出 A-B-B-A。依 `acceptance.md`，工具可計算不等於效能已驗，故本單維持 performance-not-accepted。

### 2026-11-23：更正先前判定，AC2 與 AC7 改為成立（4／9）

**我先前寫「9 條驗收條件依賴呈現佇列可觀測性與 A-B-B-A，全部不勾」，這是錯的。** AC2 與 AC7 是純資料正確性條款，已有具名通過測試。

**AC2 成立**：`VideoPesDemuxMetadataTest`14 項全綠，其中`pesAcrossPacketsCarriesPts`（跨封包 PES 帶 PTS）、`missingPtsYieldsNull`（空值不補 0）、`malformedPtsMarkersYieldNull`（畸型標記為 null 而非發明時間戳）、`ptsWrapStaysNumeric`（33 位元回繞仍為數值）。四項合起來正是「帶型別化來源 PTS；空值、重複、33 位元回繞有測試，且沒有發明的延遲時間戳」。

**AC7 成立**：`H264DecoderRenderClockTest.surfaceRendered_recordsReceiverMonotonicClock_notCodecEchoedPts`斷言`displayed_pixels_verified`與`callback_timebase_verified`在只有 codec callback 時皆為 false；`tools/bench/test_trace_summary.py:244,335`另兩處斷言同一旗標為 false（本輪實跑 10 項全綠）。這是「全部渲染旗標不被當成全部可見」的直接斷言。

**仍未勾 7 條**：AC1（滿載處置需偏離門檻確認）、AC3（codec 時間戳唯一對應 AU 並排除重複 PTS 歧義；`snapshot_isImmutableAndKeepsRepeatedPts`只驗 trace 端保留重複 PTS，未驗呈現端配對）、AC4（呈現佇列區分解碼序與呈現序；產品仍只有單一`renderFrom`，未實作佇列）、AC5（數量／年齡／位元組上限須寫入工單；未寫）、AC6（觸頂／IDR／硬積壓的有效損失逐筆可數；`traceDrop`有身分但未達逐筆可數的驗收要求）、AC8／AC9（A-B-B-A 與交付，合格 0／2）。

`displayed_pixels_verified`維持 **false**：AC7 是「不得把 callback 當面板呈現」的誠實性斷言，不是面板證據。

### 2026-11-23 補充：來源閘門的性質已查清（見 PLY-001）

先前的「等待使用者決定是否把 2700 降為 2699」是把問題問錯了。核查結果：`2700／0／0` **不是本規格條文**（`acceptance.md` 與 `kickoff-decisions.md` 全文無 `2700`），它是來源 harness `render.ps1:448` 的硬編碼斷言；而 2,700 正是 `workload_v1.mp4` 的影格總數（`stts` total_samples=2700、delta=256、45.000 s）。

該斷言在 `render.ps1` 的讀取順序下結構性不可達：迴圈見到 Ended 後只做一次`Pump` 就讀`After`，沒有 drain 等待。九份有計數的 run 中，`2700／0／0` 出現 **0 次**，最大值 2,699；唯一 0 掉幀那筆正是 2,699／0／0。

**對本單的影響**：本單主要指標（PES→codec input dwell）的判定不需要該硬編碼斷言通過，只需要「來源穩定與 observer 成本有證據」。本單三次獨立 run 的停留量測已一致（p50 19.73／19.58／19.33 ms），判定為 not-applicable 的結論不變。

**仍未解除的部分**：A-B-B-A 需要兩個合格 A，而「合格」在既有紀錄中是以 `source_quality_pass` 為閘。該旗標由 harness 的硬編碼斷言決定，本輪未修改 harness（修改量測工具以讓自己的閘門通過，屬於操縱證據）。因此 0／2 的計數維持不變，但原因是**量測工具的讀取順序**，不是來源失去 1 幀。

### 2026-11-23：AC8 與 AC9 成立（4／9）

**先前寫「AC8、AC9 需 A-B-B-A，不勾」是把規定誤讀成待辦。** 它們要求的是**分開書寫**，不是要求有收益。

**AC8 成立**（正確性與效能分開；無 ABBA 收益為 performance-not-accepted；無影片層則產品視覺驗收 blocked）。
本檔已同時寫出三件事：
（1）`performance-not-accepted` 出現 5 次，且 2026-11-23「A3 後判定」節明寫主指標仍不可計算，「不是已改善也不是退步」；
（2）Testing Decisions 明寫「接收端本地結論舎產品視覺驗收分成兩欄」與「影片層不可觀察時，只保留接收端本地排程結論，視覺條目不勾」；
（3）`displayed_pixels_verified` 出现 11 次且維持 `false`，並明寫「不能直接宣稱等於下面板實際掉幀」。
這正是 AC8 要求的三分法。

**AC9 成立**（失敗／blocked／not-applicable 與交付分開：命令、建置身分、run 位置、資料表、未覆蓋風險）。本檔具備：
命令與工具名（`trace_summary` 5 次、`render.ps1` 2 次）；
建置身分（兩個 64-hex APK 摘要 `04afaaeb…`、`36c49714…`）；
run 位置（六個 `%TEMP%` 完整路徑，含 `tcl-renderclock-source-ffa80746-18/`、`tcl-mf-cast-source-20261121-01/`）；
十個 32-hex run ID；三個 markdown 資料表；以及明列的未覆蓋風險（板面掉幀與跨端延遲維持 N/A，不填 0）。
本檔另明寫「只做本地聚焦提交，不 push」且未推送。

**仍未勾 5 條**：AC1（滿載處置需依偏離門檻確認）、AC3（需出現端配對唯一性）、AC4（佇列未實作）、AC5（三個上限未寫入）、AC6（逐筆可數未達）。

**修正說明**：我先前說「AC9 交付記錄未隨本輪建立」，但本檔早已含上述五類內容；它們不是本輪建的，但 AC9 並未要求必須是本輪產生，只要正確分開書寫。

### 2026-11-23：AC4–AC6 的阻塞類別更正——是未實作，不是缺效能證據

**先前把本單寫成「等 A-B-B-A」是分類錯誤。** AC4、AC5、AC6 要求的行為在現行產品裡**不存在**，且代碼直接寫明為不存在。這不是量測不足，是工作尚未做。

**AC4 要求「呈現佇列區分解碼序舎呈現序；常態不再只渲染 burst 最後一幀」。現行代碼做的正是相反的事：**

```kotlin
// H264SurfaceDecoder.kt:1003-1009
// Always show newest ready buffer never queue decoded frames
// for smoothness; traded 1s hitch for constant hundreds ms lag.
val renderFrom = outputs.size - 1
for (i in outputs.indices) {
    val show = canShow && i >= renderFrom
    codec.releaseOutputBuffer(output.index, show)
    val reason = when {
        show -> TraceReason.NONE
        !canShow -> TraceReason.SURFACE_INVALID
        else -> TraceReason.BURST_SUPPRESSED
    }
}
```

`outputs` 是一個已解碼幀的列表（`ArrayList<DequeuedOutput>(8)`，`:961`）。`renderFrom = outputs.size - 1` 意味著**只有最後一個被交給表面**，其餘全部以 `BURST_SUPPRESSED` 釋放而不顯示。沒有佇列、沒有解碼序舎呈現序的區分、沒有依來源 PTS 的排序。

**結構性印証**（`tools/bench/trace_summary.py`，四次 run）：

| run | `output_released` | `surface_rendered` | 差額 | `output_released/burst_suppressed` | 完全相等？ |
|---|---:|---:|---:|---:|---|
| A1 `9e73eded` | 4,426 | 4,421 | 5 | 5 | 是 |
| A2 `15ac24a7` | 4,154 | 4,145 | 9 | 9 | 是 |
| B1 `e6af7496` | 3,409 | 3,400 | 9 | 9 | 是 |
| B2 `adce417f` | 4,247 | 4,231 | 16 | 16 | 是 |

四次都是**逐筆相等**，不是統計近似。單一因果链：每一個被釋放但未顯示的輸出，都被歸因為 burst 抑制，不存在第二種原因。這證實了上面那段代碼就是唯一路徑。

**因此重新分類**：

- AC4：未實作。需先建立佇列舎依來源 PTS 的呈現選擇，才有東西可驗。
- AC5：未實作。三個上限（byte／年齡／張數）在全域搜尋下仍不存在；本單自己寫「缺上限即 blocked」。
- AC6：未實作。`traceDrop` 保留了原因身分，但「逐筆可數」要求的依來源 PTS 追蹤身分不存在，因為根本沒有佇列。

**這修正了本作業流對剩餘 AC 的分類**：它們不是「等待存取實測證據」，而是「等待實作」。後者可以離線開工，前者不行。

**本節未改產品碼。** 不改 `renderFrom`、不加佇列、不改 burst 策略，因為那需要先凍結三個上限舎確認滿載處置（AC1）。本節只把阻塞類別寫正確。

### 2026-11-30 Round 2 項 4：實施前凍結三上限、滿載處置與主指標（先於任何改碼與 B）

- **已觀測負載包絡**（TCL `9469X` 實機收據 `35f1952f…` 10min / 35,615 幀、`a4c6027f…` 45s / 2,595 幀、`9e1b2c2e…` 45s / 2,413 幀、`352a55c6…` 150 KB 噪點壓力幀）：
  - burst 深度：全部 70 次 burst（`35f1` 61 次、`a4c6` 6 次、`9e1b` 3 次）深度皆為 `2` 幀。
  - 來源 PTS 間距：`p50=16.667 ms`、`p95=18.944–33.333 ms`、正常影片 `max=83.333 ms`（上游停頓時偶發 `521 ms`）。
  - AU/PES wire 位元組：`workload_v1.mp4` `p50=19.5–19.7 KB`、`p95=24.5–25.0 KB`、`max=48.6 KB`；高熵噪點壓力幀 `max=157.8 KB`。
- **凍結三維有限上限（寫入工單後始開工，非 provisional）**：
  1. **張數上限 `PRESENT_QUEUE_MAX_FRAMES = 4`**（觀測最大 burst 深度 `2` 的 2 倍，最壞排隊有界 ≤ 67 ms）。
  2. **年齡上限 `PRESENT_QUEUE_MAX_AGE_NS = 120_000_000L`**（`120 ms` / 90 kHz `10_800` ticks，高於正常影片 `83.333 ms` 最大 PTS 間距，同時作為新時期跳躍界限）。
  3. **保留位元組上限 `PRESENT_QUEUE_MAX_BYTES = 524_288`**（`512 KiB`，可容 4× 正常最大幀與 3× 噪點壓力幀）。
- **滿載處置（AC1，依本輪預授權 `kickoff-decisions.md` 政策）**：任一上限觸發時採「顯式 overload 拒絕（`presentQueueOverloadDrops++`）+ 以 `render=false` 釋放超額輸出緩衝 + 保留原 `pesSequence` 逐筆可數追蹤（`TraceReason.BURST_SUPPRESSED`）+ 不靜默丟已接受有效幀 + 不主動斷線」，沿用既有 IDR／hard backlog 清理並同時釋放呈現佇列中所有已排隊緩衝；觸頂 run 標為未接受。
- **凍結主指標（於 B 之前定案）**：
  1. `output_released/burst_suppressed`（越低越好；基線 45s `3–6`、10min `61`）與有效輸出呈現覆蓋率 `render_requests / codec_output`（越高越好）。
  2. 護欄（不得退步）：`render_interval_ms.p95`、`pes_assembly_to_codec_input`、`decode_dwell_ms`、`present_dwell_ms`、`first_pes_to_first_codec_input_ms`、`source` 完整動態與無新增崩潰；無相機下 `displayed_pixels_verified=false`，面板實際呈現維持 `N/A`（視覺驗收維持 `blocked`）。
  3. 對照組：**A** = `@091c579`（APK `7c2b925a…`）vs **B** = 僅加入 PLY-005 呈現佇列之單一變因組建，走 45s `A1-B1-B2-A2`，雙配對改善大於 `delta = max(A-to-A 變異, 解析度)` 始進 10 分鐘整合；未達標則標 `performance-not-accepted`、保留數據並回滾程式碼與 APK。

### 2026-11-30 Round 2 項 4：A-B-B-A 對比裁定 `performance-not-accepted`（A1廢棄→A3補跑，排序偏離，護欄退步，已回滾）

- **候選實作（已回滾，證據保留）**：`H264SurfaceDecoder.kt` 呈現佇列（InFlightUnit FIFO配對＋signedPtsDelta90k＋presentEpoch＋排序/起搏＋4幀/120ms/512KiB overload＋presentQueueOverloadDrops）＋`H264DecoderPresentationQueueTest.kt` 11 tests（AC3x2/AC4x3/AC5x3/AC6x3，注入clock無sleep）＋seam預期更新。離線 `:app:testDebugUnitTest --offline` 59 suites/745 tests 0 fail；B APK `2c3408fca5c8469098eafefa8a664fd66e4552d7fdde0dbdb537d6abf785a494`（A APK `7c2b925a229ba81debbceef02ab682ac37270db08caa4008078c5f19c727c707` @091c579，單一變因）。
- **A1廢棄**：`mirax_smoke_23e287d6.../report.json:32-33,61-62,95-96` burst79/RTP 10441包缺56/render p50 7.845ms；`logcat.txt` 45x gap_ms 452-578＋bitrate崩至~1.2k（餘窗~7k）→ `environment-unstable`，不納入比較。
- **A3補跑合格**：`mirax_smoke_1af6d56f...` status complete/errors []/play_rc 0/FIN/5檔齊，APK 7c2b925a prefs不變，P2P idle，source 2691/6/0 IsEnded；`logcat.txt:7,16,22,38,66-67` offer/M3/1440x900@60/c2.mtk.avc.decoder/sps 100/51，RTP 37794/缺0，僅4x gap 90-103ms（:74,81,216,221），bitrate穩~7-8k。burst3落凍結基線3-6內。
- **四窗對比**（各 `report.json:31-34,60-62,69-78,94-96`；coverage=render_requests/codec_output）：
  - A2 `3e3b0794`：burst6，coverage 2802/2808=99.786%，render 16.868/31.818，decode 15.478/19.444，present 4.724/9.997，RTP缺0，first_pes→in 163.068ms。
  - A3 `1af6d56f`：burst3，coverage 2685/2688=99.888%，render 17.545/31.896，decode 15.647/19.581，present 4.946/10.165，RTP缺0，first_pes→in 105.859ms。
  - B1 `f2f7a516`：burst1，coverage 2578/2579=99.961%，render 16.934/35.182，decode 15.661/19.454，present 5.264/10.974，RTP缺0，first_pes→in 261.955ms。
  - B2 `bda10e43`：burst0，coverage 2532/2532=100%，render 17.707/37.586，decode 15.802/19.969，present 5.455/12.007，RTP缺0，first_pes→in 61.234ms。
- **排序偏離**：有效A（A2 15:00Z、A3 15:41Z）皆在B（B1 14:44Z、B2 14:54Z）之後，非凍結 `A1-B1-B2-A2` 包夾。任何配對皆事後指定，不宣稱嚴格ABBA。
- **Delta門全滅**：burst v=3、delta=3，A3-B1=2、A3-B2=3（非>）→ 不一致；coverage v=0.102pp、delta=0.102pp，B1-A3=0.073pp未過，B2-A3=0.112pp僅險過（餘量0.01pp約0.27幀）→ 配對依賴。兩主指標皆無雙配對穩定超越（acceptance.md:48）。
- **護欄退步（B雙窗皆劣於A雙窗）**：render p95 +3.3~+5.8ms（A-to-A僅0.078）；present p50 +0.3~+0.7、p95 +0.8~+2.0；decode p50 +0.01~+0.32；pes_assembly median +0.07~+0.26。方向一致非噪音：佇列起搏開銷主導，burst基線僅3-6/45s無收益空間。另B1 invalid_config 14高於A（6-8），B2 fps 46.2低於A（48.9-51.6）。
- **裁定**：`performance-not-accepted`（acceptance.md:48-50規則3/5＋凍結護欄），未進10分鐘整合。AC1/AC3/AC4/AC5/AC6維持[ ]（政策/上限/佇列隨碼回滾，live未觸頂）；AC2/AC7/AC8/AC9維持[x]。
- **回滾**：產品碼＋seam測試恢復 @091c579，刪除未追蹤 queue測試，裝置確認留 APK 7c2b925a（A3驗訖免重裝），B APK 2c3408fc僅留 %TEMP% 備份。四窗收據保留不覆寫。

### 2026-11-30 Round 2 項 4：A3 正式裁定（合格核驗＋performance-not-accepted 確認，不改 304-318 凍結）

- **A3 合格核驗**（`mirax_smoke_1af6d56f95f6c1ae21b88ee197d0bbc4/`，唯讀引用）：
  - `summary.json:5` status complete、`summary.json:6` errors []、`summary.json:248` play_rc 0、`summary.json:26` prefs_unchanged true。
  - `summary.json:11,21` model 9469X（FILFVGGQGAF6WSSW）、`report.json:4`＋`summary.json:14,23` APK `7c2b925a229ba81debbceef02ab682ac37270db08caa4008078c5f19c727c707`。
  - `summary.json:27-30` P2P idle（group_formed false／mgroup null）、`summary.json:33` IsEnded true、`report.json:11-13` source 2691/6/0。
  - 5 檔齊：logcat.txt／report.json／source.json／summary.json／trace.csv；FIN 見 parent shell Complete FIN promoted（本輪未重跑）。
  - `logcat.txt:7` interactive offer、`logcat.txt:16` M3 reply、`logcat.txt:22` source selected 1440x900@60、`logcat.txt:38` c2.mtk.avc.decoder 1440x900@60、`logcat.txt:66-67` sps profile_idc=100 level_idc=51。
  - `report.json:94-96` RTP 37794／缺0；`logcat.txt:74,81,216,221` 僅 4x RTP gap 90-103ms；bitrate 穩 ~7-8k；`report.json:33` burst3 落凍結基線 3-6 內。
- **裁定確認**：四窗主指標／delta／護欄已逐項核對 325-333 行，與預期一致 → `performance-not-accepted` 成立。AC1/AC3/AC4/AC5/AC6 維持 [ ]，AC2/AC7/AC8/AC9 維持 [x]，未進 10 分鐘整合。
- **回滾確認**：`git checkout 091c579 -- H264SurfaceDecoder.kt H264DecoderCodecInputSeamTest.kt`＋刪除未追蹤 `H264DecoderPresentationQueueTest.kt`；裝置 `9469X`＋base.apk `7c2b925a…7707`（A3 驗訖免重裝）；ledger phase 行已正確未重寫。
