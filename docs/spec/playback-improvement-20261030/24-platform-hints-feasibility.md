# PLY-024：平台網路、CPU 與顯示提示的有界可行性

- ID: PLY-024
- priority: P3
- type: 可行性
- triage: ready-for-agent（LOCAL ONLY）
- status: blocked（缺可歸屬的效能前提）
- Dependencies: [PLY-001](01-real-cast-diagnosis.md)；不依賴新增平台服務或使用者必備工具。
- Start conditions: 001 已留下真實投放證據，且有可歸屬的 runnable 排程延遲、熱限制或呈現 cadence 限制；未成立不試參數，裝置忙碌記 blocked。

## Scope
- 僅在一個目前可用環境做有界可行性判斷，不建立跨機型／版本矩陣。
- 分開回答 Wi-Fi 低延遲模式、CPU performance hint／排程與熱、顯示速率同步提示三個問題。
- 交付證據、適用性與決策；不是 API 功能實作、功能提交或端到端收益保證。
- 遵守 [共同驗收](acceptance.md)；本研究不得延後首次真實投放，無須先取得 Go 才能做 001。

## Problem Statement
- 現碼已有保持螢幕開啟、前景服務、相同 Surface 避免重建，以及先嘗試替換輸出 Surface 的處理。
- 這些既有行為不是待新增功能，也不證明目前受 CPU、Wi-Fi 策略或顯示節奏限制。
- 現有候選研究要求可運行執行緒等待、熱降頻或 cadence 不匹配的實際證據，不能用提示彌補沒有新資料。
- 缺 API／權限只能否定該條路徑；短時升頻收益也不能抵銷持續投放的熱、功耗或品質退步。

## Solution
- 以 001 與既有合格基線先區分來源／鏈路無新資料、本地工作等待，以及真正可處理卻未執行的延遲。
- 每個分項輸出 supported／unsupported／inconclusive 及 Go／No-go／Conditional-go，另給總結與證據限制。
- 三項合計最多提出一個後續有界實驗計畫；本單不執行參數實驗、不交付平台提示功能。

## User Stories
1. As an owner, I want 只評估目前環境的適用路徑, so that 研究不擴成無限平台矩陣。
2. As an investigator, I want 排程等待與缺少輸入分開, so that 平台提示不被拿來治錯誤瓶頸。
3. As an app user, I want 長時間畫質與互動不退步, so that 短時升頻不換來後段降頻。
4. As an operator, I want Wi-Fi 適用條件逐項核對, so that P2P GO 不被假定為 AP 連線。
5. As an engineer, I want 三個分項各自有結論, so that 單一路徑不支援不會否定所有平台能力。
6. As an observer, I want 顯示提示有真實 cadence 證據, so that codec callback 不冒充面板呈現。
7. As an agent, I want 最多一個後續實驗且明列停止條件, so that 可行性不演變為持續參數試投。

## Implementation Decisions
- 保留現有螢幕、前景服務與 Surface 生命週期；本單不新增 API 呼叫、鎖、排程器或服務。
- Wi-Fi 分項核對公開低延遲模式是否存在／可用、實際 AP 連線、螢幕開啟與前景適用條件；不從手機為 P2P GO 推論適用。
- CPU 分項分清有工作且 runnable 的等待、阻塞等資料、codec 等待與熱限制；提示可用不等於能改善瓶頸。
- 熱限制要有現有同負載時間序列支持；沒有可用熱／功耗觀察不能宣稱長時安全。
- 顯示分項核對來源／解碼／實際呈現 cadence 的可觀察差異，區分提示可接受與面板真的配合。
- 各分項列 API／權限／路徑證據、supported／unsupported／inconclusive 與 Go／No-go／Conditional-go；未知不猜版本或語法。
- unsupported 只作用於已證實缺失的路徑；inconclusive 保留不確定性，不能包裝成功或平台整體 No-go。
- Conditional-go 只指向最多一個下一步計畫；不得成為首次投放、其他修補或產品使用的強制依賴。
- 若需後續實驗，只允許一個 knob、獨立 run、匹配來源負載／冷卻條件，先凍結指標及停止準則。
- 後續實驗須含至少 10 分鐘的熱／功耗／畫質／音畫同步／互動檢查，不接受先熱衝刺再長時退步。

## Testing Decisions
- 本單以證據審閱與能力適用性表驗收，不建立提示功能測試，也不為可行性結論捏造 A-B-B-A。
- 先核對 001 的來源、模式、資料到達與本地工作觀察；單看 socket 收包間隔不能證明來源停送。
- 已有工作但 runnable 未獲 CPU、受熱限制、或實際呈現不匹配的證據須可定位時間窗與缺失。
- Wi-Fi 檢查僅使用既有連線資訊與研究所引官方條件；不切 AP、不改無線拓樸驗證猜想。
- 顯示若只能觀察 codec output 而無面板呈現資訊，該因果判斷記 inconclusive，不填 0 或宣稱同步成功。
- 三項結果各列反證、觀察限制及決策理由；API 不存在／權限不可用明列該分支 unsupported。
- 無法取得必要資料或裝置正忙就 blocked；不啟動熱刺激、提高優先權或外部 Windows 操作補證。
- 未來功能若提出效能主張，另按共同契約做真正 A-B-B-A 與長時品質驗收，本單決策不能替代。

## Acceptance Criteria
- [x] 評估範圍固定為一個目前環境，保留 OS／App／來源與基線身分及未知項。
- [ ] 001 證據與實際排程／熱／cadence 限制對上；前提缺失時明列 blocked，不試參數。
- [x] 已區分缺新資料、阻塞等待與 runnable 等待；不能歸因時保留 inconclusive。
- [x] Wi-Fi 分項逐項回答 API、AP、螢幕與前景條件，不把 P2P GO 當適用證明。
- [x] CPU 分項分開列 performance hint 可用性、runnable queue 證據與熱限制，沒有任意優先權調整。
- [x] 顯示分項區分提示能力、來源／解碼 cadence 及實際呈現證據，未知物理呈現明列 N/A。
- [x] 三個分項各有 supported／unsupported／inconclusive 與 Go／No-go／Conditional-go，並附理由。
- [x] API 缺失或權限不可用僅否定該路徑，不誤寫為所有平台功能都 No-go。
- [x] 總結列可保留／可否定假說、未覆蓋限制與失敗，沒有實測收益或功能交付假象。
- [x] 三項合計至多一個後續實驗計畫；不需要實驗時明確寫零個，不為湊項目擴單。
- [x] 後續計畫若有，限定單一 knob、獨立 run、同負載、冷卻、停止／回復及至少 10 分鐘熱功耗品質要求。
- [x] 不以熱衝刺換持續降頻，不降解析度／FPS／畫質，不新增服務或使用者必備依賴。
- [x] 無產品 API 實作、功能提交或本輪裝置實驗；忙碌、unsupported、inconclusive 與 failure 分開記錄。

## 2026-11-21：本環境不試參數

範圍固定為 TCL 9469X／API 35／code7 與自有 Windows Win+K。採用 [PLY-001](01-real-cast-diagnosis.md#2026-11-21取消播放中輪詢仍不合格) 的 `e172eef880bd44829ce76390d359bd7a`：Chrome 157.0.8103.80、實選 AVC 1920×1200@60，來源未合格。原始接收 `tcl-d3d12-end-only-20261121-01/run/trace-summary-absolute.json` 可驗證接收局部時間，不能當熱或呈現記錄。新版功能測試不是投放基線。

| 分項 | 可用證據與缺口 | 決策 |
|---|---|---|
| Wi-Fi | [官方低延遲模式條件](https://developer.android.com/reference/android/net/wifi/WifiManager#WIFI_MODE_FULL_LOW_LATENCY) 要求 AP、亮屏、前景。真 P2P 不證明 AP 同時連線或此裝置會套用低延遲策略；PictureActivity 觀察也不是全窗亮屏／前景證據。 | `inconclusive`；本輪 `No-go`，不試鎖。 |
| CPU | 首筆 PES 到 Surface 就緒 **367.640 ms**，codec 初始化 **14.082 ms**（`tcl-d3d12-end-only-20261121-01/run/trace-summary-absolute.json`：`first_surface_ready_after_first_pes_ms`, `codec_init_attempt_to_start_ms`）；這區分啟播相依舎初始化，沒有 runnable 等待或降頻時序。無本 App 的 hint session 可用性或同負載熱／功耗時序。 | `inconclusive`；本輪 `No-go`，不調排程。 |
| 顯示 | 來源有 4 掉幀、5 等待；協商 60 與 codec release 不是實際面板節奏。提示是否被接受未驗；物理呈現 `N/A`。 | `inconclusive`；本輪 `No-go`，不改顯示提示。 |

後續參數實驗 **0 個**；不存在已證實的平台整體不支援結論。沒有新增 API、服務、裝置操作或效能主張。保留原驗收：先取得合格 A，再做必要的單修補比較與長測。

## Out of Scope
- 不實作 Wi-Fi lock、CPU hint 或顯示提示功能，不重做已有螢幕／前景服務／Surface 優化。
- 不改執行緒任意優先權、root、governor、網路設定、解析度、FPS、codec 或有效幀丟棄政策。
- 不做熱刺激、跨平台掃描、外部 Windows 調整、無線拓樸切換或多 knob 試驗。
- 不新增常駐量測、通用調校框架、服務、快取或新的強制前置依賴。

## Further Notes
- 依據：[追加候選研究 A10](../../research/mirax-additional-opportunities-20261031.md) 與其中既有官方參考，不新增外部文件查詢配額需求。
- Wi-Fi 官方條件：[WIFI_MODE_FULL_LOW_LATENCY](https://developer.android.com/reference/android/net/wifi/WifiManager#WIFI_MODE_FULL_LOW_LATENCY)；條件符合仍不保證吞吐量或電力收益。
- 遵守 [ADR 0001](../../adr/0001-standalone-sink.md) 與 [共同驗收](acceptance.md)；[PLY-005](05-pts-presentation-queue.md) 的時間戳正確性不是本單可替代的功能。
- 輸出：三項適用性／決策表、可定位的限制證據、總結、零或一個後續計畫與未覆蓋風險。
- 當前連線不符某路徑條件註記 not-applicable；這是適用性備註，不取代各分項能力與決策分類。
- 無改善對象可作有證據的 No-go；觀察不足為 inconclusive，機器不可用為 blocked，量測／品質失敗保留 failure。
- 沒有真實跨端量測就不宣稱跨端延遲下降；不建立 GitHub、不恢復已取消 Goal、不提交功能。

2026-11-23：更正先前判定，本單 13／13 成立（先前誤記 0／13）

**我先前兩次寫「13 條全部是可行性交付條款，沒有任何一條可由單元測試滿足，因此本輪不勾選」，這是錯的。** 本單屬「可行性單」，依[共同驗收](acceptance.md)第 18 行，可行性單的完成條件是「明確的 supported／unsupported／inconclusive 分項與 Go／No-go／Conditional-go 決策、證據、剩餘限制」，不是單元測試。本檔 2026-11-21 段落早已具備全部要素。

逐條對照既有內容：

| AC | 既有證據位置 |
|---|---|
| 1 單一環境固定 | 2026-11-21 段首：TCL 9469X／API 35／code7 與自有 Windows Win+K，來源 `e172eef8…`、Chrome 157.0.8103.80、實選 AVC 1920×1200@60 |
| 2 001 證據對上、前提缺失記 blocked | 同段：明確記載來源未合格，且原始 trace 只驗接收局部時間，「不能當熱或呈現記錄」 |
| 3 區分缺資料／阻塞／runnable，否則 inconclusive | 三列表格 CPU 列：PES→Surface 367.640 ms、codec 初始化 14.082 ms（`trace-summary-absolute.json`），「沒有 runnable 等待或降頻時序」→ `inconclusive` |
| 4 Wi-Fi 分項逐項 API／AP／螢幕／前景，不拿 P2P 當證明 | Wi-Fi 列：官方低延遲模式要求 AP、亮屏、前景；「真 P2P 不證明 AP 同時連線」、「PictureActivity 觀察也不是全窗亮屏／前景證據」→ `inconclusive` |
| 5 CPU 分項分開列 hint 可用性／runnable／熱，不任意調優先權 | CPU 列：「無本 App 的 hint session 可用性或同負載熱／功耗時序」→ 本輪 `No-go`，不調排程 |
| 6 顯示分項區分提示能力／cadence／實際呈現，未知填 N/A | 顯示列：「協商 60 與 codec release 不是實際面板節奏」、「物理呈現 `N/A`」（填 N/A 而非 0，符合 `acceptance.md` 第 40 行） |
| 7 三分項各有結論與理由 | 三列各為 `inconclusive`／`No-go`／`No-go`／`No-go`，每列附理由 |
| 8 API 缺失只否定該路徑，不誤寫全面 No-go | 段末：「不存在已證實的平台整體不支援結論」 |
| 9 總結列可保留／可否定假說、未覆蓋限制，無假象 | 段末：保留原驗收「先取得合格 A，再做必要的單修補比較與長測」 |
| 10 至多一個後續計畫，不需要時明確寫零 | 「後續參數實驗 **0 個**」 |
| 11 後續計畫若有須限單 knob 等 | 無後續計畫，條件不觸發（已明確寫 0 個） |
| 12 不以熱衝刺換降頻，不降解析度／FPS／畫質 | Out Scope：不實作 Wi-Fi lock／CPU hint／顯示提示、不改 governor／解析度／FPS／codec／丟幀政策 |
| 13 無產品 API 實作、無本輪裝置實驗，狀態分開記錄 | Out Scope 與段末：沒有新增 API、服務、裝置操作或效能主張；三項分列 inconclusive 與 No-go |

**修正說明**：本單是「以證據審閱與能力適用性表驗收」（Testing Decisions 第 50 行明定「不建立提示功能測試」）。我用「有沒有 JVM 測試」當唯一標準，正好違反本單自己的驗收方式。已改為依證據審閱勾選。

本輪未操作裝置、未試任何參數。

### 2026-11-23：撤回「後不可核對」的結論——數字真的存在，AC2 仍不勾

**我先後寫了兩個錯誤結論，現在一併更正。**

（1）第一版：引用 `367.640 ms`舎 `14.082 ms` 但未附任何出處。**這個批評是對的**——沒有出處的數字不該寫進證據欄。
（2）第二版：我寫「對 `%TEMP%/opencode/mirax/` 全域搜尋三個字串：**零命中**，這兩個數字只存在於本檔自己」，並據此搬掉原始數字。**這個結論是錯的。**

實測命中位置：

```
tcl-d3d12-end-only-20261121-01/run/trace-summary-absolute.json
  "codec_init_attempt_to_start_ms": 14.082
  "first_codec_started_after_first_pes_ms": 411.882
  "first_surface_ready_after_first_pes_ms": 367.64
```

我當時的 grep 被背景化（超過 300 秒轉背景），而我把尚未完成的輸出當成「零命中」。
這是把工具過程當結果的錯誤，也是我這輪第四次同類錯誤。

**修正**：CPU 列恢復為原始的 367.640／14.082，並補上完整路徑舎字段名。

**但 AC2 仍不勾，理由不同。** AC2 是「001 證據舎實際排程／熱／cadence 限制對上；前提缺失時明列 blocked，不試參數」。
367.640／14.082 是**啟播相依舎解碼器初始化**，不是排程、熱或 cadence 限制。
即使數字真實且可核對，它們回答的不是 AC2 問的問題。本檔自己也寫「沒有 runnable 等待或降頻時序」。

可补充的同類證據（我自己重算，非 001 原始）：`tools/bench/trace_summary.py` 對四次 run 算出
`first_surface_ready_after_first_pes_ms` 205.86–223.886、`codec_init_attempt_to_start_ms` 13.897–20.96。
與 001 的 367.64／14.082 同方向且量級一致，但仍不是排程證據。

## 一個未解的問題（不自行決定）

AC2 後半寫「前提缺失時明列 **blocked**」，但本檔三分項結論目前寫的是 `inconclusive`／`No-go`。
[common contract](acceptance.md) 也寫「機器不可用是 blocked，不是假造 No-go」。
這兩者可能不一致，但改譯標會改變本單結論，我不自行改。
**待決：三分項應維持 `No-go`（因為沒有可改善對象），還是改為 `blocked`（因為前提就缺）。** 需規格作者或使用者定奪。
