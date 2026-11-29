# PLY-001：首次真實投放與瓶頸歸屬

- ID: PLY-001
- priority: P0
- type: 診斷
- triage: ready-for-agent（LOCAL ONLY）
- status: completed
- outcome: diagnosis-only；首要歸屬 unknown；視覺驗收 blocked
- execution-deviation: tool-budget-exceeded（已記錄，不宣稱時限合規）
- Dependencies: 無
- Start conditions: parent 已授權本次投放，且 [共同驗收](acceptance.md) 不變條件 3 的機器、裝置、APK、簽章、來源、UI、視窗歸屬與有界清理已當下確認。不需 Host19、舊 proof、兩個合格 A，也不需先補齊全部量測准入。

## Scope

- 既有安全／原生路徑，完整 45 秒素材，一次診斷。
- 只留存已經會出現的 mode、codec component、來源與視窗身分、日誌；影片層沿用既有觀察方式。
- 最多補一個能回答當前因果的觀察點。工具阻擋一輪、30 分鐘。
- Deliverable: 一份診斷紀錄（嘗試證據或具體安全阻擋）與歸屬表。沒有產品修補。
- Disposition: 嘗試前安全前提不成立保持 blocked，不得標 completed。連線失敗但證據足以歸屬，只完成診斷。合格基線、兩個 A、效能收益為 not-applicable。

## Problem Statement

這次工作樹還沒有真實投放歸屬。已取消 Goal、舊 Host18 與 tail-proof 不計入本單。接收間隔、UI 階層與除錯疊層都不能單獨證明來源沒送，或影片層已更新。

## Solution

parent 操作已確認裝置，走既有原生投放，跑完一段 45 秒素材。自授權起 30 分鐘內留下實際嘗試，或一份具體安全阻擋。紀錄實際 mode、既有 SPS 可見資訊、codec component、來源／視窗身分、日誌與影片層觀察，並把瓶頸標成 source、wire、receiver、feed、output、render 或 unknown。

## User Stories

1. As a parent 操作者, I want 不裝新工具、不跑 Host19 就做一次原生 45 秒投放, so that 後續工單有這次嘗試而不是舊 proof。
2. As a 診斷紀錄者, I want 授權起 30 分鐘內留下嘗試或具體安全阻擋, so that 空等不會被寫成進行中。
3. As a 後續實作者, I want 同一次 run 留存實際 mode、component 與來源／視窗身分, so that [PLY-002](02-60hz-contract.md) 之後不用猜測協商結果。
4. As a 證據審閱者, I want 瓶頸只標 source、wire、receiver、feed、output、render 或 unknown, so that 收包空隙不會被寫成來源停送。
5. As a 安全執行者, I want 缺機器、簽章、視窗歸屬或清理邊界時立即停止, so that 不會掃描或接管無關資源。
6. As a 驗收者, I want 失敗連線在證據夠時只結束診斷, so that 失敗窗口不會被填成基線或兩個合格 A。
7. As a 觀察者, I want 缺的決定性觀察最多加一個且只回答當前因果, so that 診斷不會長成工具專案。

## Implementation Decisions

本單不改產品。假設以 2026-10-30 工作樹檢視為準，不是已安裝 APK 的證明，也不是新的人為核准。

既有可留存：連線歷程的 selected mode 與 touch、M3 preferred、解碼啟動日誌的 component 名稱與寬高幀率、RTP gap、present hitch、submit-to-frame。`SpsParser` 只公開可見寬高，而且沒有呼叫端；profile／level 今日不在紀錄裡，本單記 unknown，不把唯一觀察點預支去補它。未建立的 trace／reverse 視為不存在。

協商模式缺席時，控制器會改用 1920×1080@60 設定解碼格式。該預設記 unknown，不記成來源實測。

既有欄位無法區分 source 靜默與 receiver 堵住時，只准加一個觀察點。影片層沿用共同驗收已寫的方式；UI 階層只證明控制項存在。

`MiraxSession` 的 `handle`／`snapshot` 維持不動。不改 `WfdVideoFormatCodec`、解碼選型或接收迴圈。

## Testing Decisions

沒有新單元測試。驗證是一次 parent 實機 run：45 秒素材、獨立目錄、保留舊失敗日誌。歸屬表每一格都有證據或明示 unknown。只有收包間隔時，source 格維持 unknown。工具失敗就改走既有安全原生路徑，或寫下阻擋後停止。

## Acceptance Criteria

- [x] 自 parent 授權起 30 分鐘內，紀錄含一次實際投放嘗試，或一份具體安全阻擋。
- [x] 嘗試使用既有安全／原生路徑與完整 45 秒素材，沒有 Host19 或舊 proof 前提。
- [x] 同一次 run 留存實際 mode、codec component、來源與視窗身分、日誌；SPS 只記既有可見資訊，沒有則記 unknown。
- [x] 影片層觀察寫明方法與限制；UI 階層未被當成畫質或畫面更新通過。
- [x] 歸屬表包含 source、wire、receiver、feed、output、render 六段及無法歸屬結論；每段附事實、排除或 unknown 理由。連線未到達的階段記 not-reached，不補造 codec 或畫面數據。
- [x] 收包間隔沒有被單獨寫成 source 間隙。
- [x] 新增觀察點為 0 或 1，且對應當前因果問題。
- [x] 嘗試前被安全前提擋住時，狀態為 blocked。
- [x] 連線失敗只在證據足以歸屬時完成診斷，並聲明此單不是合格基線，也不是兩個合格 A。
- [x] 裝置操作只有 parent；沒有新依賴、拓樸變更或產品修補。
- [x] 逐條對照 [共同驗收](acceptance.md)，功能與效能欄為 not-applicable。

## Out of Scope

模式修正、解碼選型、接收與 codec 分離、PTS、UIBC、RTCP、HEVC、色度、MS-MICE。不宣稱 60Hz 已達成或延遲下降。

## Further Notes

研究文件的收益仍是候選。1920×1200@60 是本改善的測試目標，不取代 ADR 0002 的可見軸尺寸。本單不授權恢復已取消 Goal。SPS profile／level 的補齊屬於 [PLY-003](03-hardware-avc-selection.md)，避免本單的單一觀察點被預先花掉。

## Execution Record

### 2026-10-31 前次安全阻擋（歷史保留）

2026-10-31：原生操作前的真實 foreground 不屬自有來源，故沒有送出 Win+K／Connect。廣告已恢復 OFF、來源程序已回收；0 次投放、0 秒播放、A0。保持 blocked，待人工前景交接。詳見 [執行紀錄](../../research/ply-001-execution-20261031.md)。

### 2026-11-01 診斷結案

Parent 自行完成唯一原生 Connect；P2P／RTSP／M4 與 MTK AVC decoder 已啟動。同條連線的完整45秒來源素材自然結束，但接收端截圖為黑，60筆既有 stats 的 in/out 均固定15334、pending=0；首要歸屬 unknown，不是影片層或效能通過。保全與有界清理已核對；A0，沒有產品修補，工具超時另列偏離。詳見 [本次診斷與驗收界線](../../research/ply-001-diagnosis-20261101.md)。

### 2026-11-21：`-16` 在點選目標前拒絕

`tcl-reservation-source-d3d12-ffa80746-16/run-16-blocked/{invocation.json,result.json}`：單次 Observer OFF 診斷，廣播已確認；固定 OFF 樣板未通過核對，未送出 Cast 點選。無派送回執、未授權擷取、`source=null`，接收端無 FIN。`cleanup.out` 回報主機 Setup 清理 `CleanExit=True`、`Outcome=alreadyexited`，不是正常投放斷線。此輪未測到 D3D12 播放，不計入合格基線或下方對照。

### 2026-11-21：Windows D3D12 真實投放對照

新 run `849e526b44804d78817c0395a6785001`，未重跑 `-15` 或 `-16`。code7、原始 AVC、Observer OFF。新的嚴格 Win+K 樣板通過實際點選，固定 TCL 的 RTSP 實選與結束 metadata 都是 **1920×1200@60**。

| 觀察 | 實測 |
|---|---|
| Windows Chrome 來源 | 同一 player 先記錄 D3D12 backend，再實選 H.264 High 硬解，無 fallback；`D3D11VideoDecoder` 是這條路徑的 component 名稱。 |
| 原始 45 秒素材 | 自然到尾，2,700 總幀（播放前已計 4 幀）；**掉 7 幀**，腐損、等待、停滯均 0。+3 落在媒體時間 0.150–0.427 s、+4 在 23.129–23.714 s 的取樣區間；這些不是精確掉幀 PTS。 |
| TCL trace | 真實 grant 與正常 FIN／EOF，42,005 筆、session／generation 1／1。88.513 s 整體收包跨度中 PES→codec input p95 8.512 ms；不是 45 秒素材對齊或面板時間。 |
| 清理 | 已正常斷線，接收、廣播、反向映射與來源程序皆已回收；設定雜湊未變，連線歷程自然附加 17→18。 |

**決策：不把 D3D12 切換當成改善。** 它沒有消除來源掉幀；與過往 D3D11 診斷的 5 幀或軟解診斷的 77 幀不是配對比較。掉幀期間 `readyState` 維持 4，沒有等待；應優先查來源畫面排程的單一變因，不應先改接收端解碼器或丟棄策略。合格 A 仍 0/2，沒有 A-B-B-A、長測或產品收益。介面層／codec 回報不證明影片實際呈現。

原始證據在 `%TEMP%/opencode/mirax/`：`tcl-d3d12-bound-socket-20261121-01/run/` 的 `result.json`、`invocation.json`、`parent-postflight.json`、`trace-summary-absolute.json`；同 run 的 `mirax_smoke_<run>/trace.csv` 與 `playback-7cb7fadf/tcl-trace-diagnostic-ffa80746-<run>/media.json`、`run-1-off.json`、`states.jsonl`。

### 2026-11-21：關閉影片 overlay 對照

上一輪的隔離 Chrome PMA 有 **1,340 筆正向 YUV overlay 升格樣本**（不是 1,340 個獨立顯示幀），無需重跑。單一新量測 `7ad513f22ed943ad858d8f912aa35f99` 只關閉 Chrome 影片 overlay；同一 D3D12 AVC 硬解、實選 1920×1200@60、同一素材與相同前後 viewport 幾何。播放後 `SystemInfo.getInfo` 確認 overlay 支援為 false、DirectComposition 仍為 true、停用 workaround 存在；不等於逐幀物理呈現證據。

| 45 秒來源與整體接收診斷 | 原有 overlay | 關閉 overlay |
|---|---:|---:|
| 來源總幀／掉幀 | 2,700／7 | 2,700／5 |
| 腐損／等待／停滯 | 0／0／0 | 0／0／0 |
| 來源掉幀取樣區間 | 0.150–0.427 s 與 23.129–23.714 s | 4.098–4.318、5.506–5.643、12.532–12.678 s |
| 整體接收 PES→codec input p95 | 8.512 ms | 8.298 ms |

**不採用關閉 overlay 作為產品修補。** 單次少 2 幀，仍未消除掉幀，落點也改變；兩輪都不合格，沒有變異門檻、ABBA 或因果歸屬。關閉 overlay 的 trace 真實 FIN／EOF、39,282 筆、session／generation 3／2，接收包觀察跨度 87.159 s；不能把整體接收指標當成影片／面板收益。已正常斷線，固定 TCL 的 APK／設定不變、連線歷程自然附加 19→20，主機與裝置無本輪殘留。原始資料：`tcl-d3d12-overlay-ready-20261121-01/run/` 和同 run 的 `playback-7cb7fadf/tcl-d3d12-overlay-off-<run>/`。先前 `e488` 在播放前失敗，不混入比較。

### 2026-11-21：取消播放中輪詢仍不合格

`e172eef880bd44829ce76390d359bd7a` 保留同版 Chrome、素材、幾何與 overlay-off。只在播放前後讀計數，實選 1920×1200@60，45 秒自然結束：2,700 幀、4 掉幀、5 次等待，零腐損／停滯。同一播放器初次 D3D12 解碼出錯後退至 `FFmpegVideoDecoder`，因此不能把差值歸因於移除輪詢，也不是有效的同一硬解路徑對照。停止這組 Chrome 旗標與輪詢試驗，合格 A 仍為 0／2。

接收 trace 54,215 筆、session／generation 4／3、FIN／EOF，PES 到 codec input p95 7.965 ms。首次 PES 到 Surface 就緒 367.640 ms，到首筆 codec input 414.799 ms；解碼器初始化本身 14.082 ms。這些是接收端局部時間，不是畫面或跨端延遲。正常斷線；APK／設定不變，歷程 20→21，主機與 TCL 無本輪殘留。原始資料：`tcl-d3d12-end-only-20261121-01/run/` 和同輪 `playback-7cb7fadf/tcl-d3d12-end-only-<run>/`。

### 接收端 Surface 預熱：效能判定先凍結

- 主指標固定為 `trace_summary.py` 的 `first_pes_to_first_codec_input_ms`，越小越好。同一 session／generation 取首筆 PES 到首筆 codec input，每次投放一筆；不是同一 AU 的停留時間或面板呈現。缺任一事件、FIN 或身分不符，該輪無效，不補 0。輔助記錄 `first_codec_started_after_first_pes_ms`；Surface 早於 PES 或未擷取時，`first_surface_ready_after_first_pes_ms` 保持 null。
- 沿用 1920×1200@60 原素材，從開始播放到 45 秒自然結束，Observer OFF。A 無預熱，B 只增加當前已配對連線在 Mirax 自有前景的預熱，兩者均保留 `PLAY` 啟動畫面。指定裝置先取兩個合格 A 凍結 `delta=max(v,r)`，再按 A1-B1-B2-A2 比較；兩組改善均超過門檻且品質不退步，才做至少 10 分鐘整合。TCL 單次診斷及不同 APK 的舊數字不算 A。
- 如何判讀未改善：`tcl-prewarm-reservation-20261125-01/capture/run-once.py:1614–1626,1693–1711` 分別檢查廣播畫面與稍後的 `PictureActivity`。兩次觀察都不能證明 RTSP 准入當刻主畫面有焦點；預熱版本的 `PictureActivity` 也可能早於 `PLAY`。無法區分實際預熱與 `PLAY` 備援時，不把無差異解讀成預熱無效。

**離線候選（2026-11-26）**：`dial()` 回傳成功的 socket 與嘗試次數。只有首次撥接成功、配對結果為 `Paired` 且 socket 仍屬當前連線，才可要求預熱。第二次起即使連線成功，或配對等待期間觀察到群組已換，都不開預熱視窗，仍走 `serve()` 與原有 `PLAY` 路徑。撥接成功後不再同步重查配對。

`%TEMP%/opencode/mirax/prewarm-paired-product-20261125-01/final-retry-unit-build-01/` 的 `gradle.log`、`validation.txt` 與測試報告記錄：`:app:testDebugUnitTest :app:assembleDebug` 退出 0，692 項、0 失敗、0 略過；復原 APK 雜湊未變。新 debug APK 的 SHA-256 為 `5636ff35fde26d172ab922e2ff1205bb43a28bf252ad647cdf076487071f84dc`。這是功能回歸與建置，不是實機畫面或延遲證據；合格 A 仍為 0/2。

**同源對照版 A 已建置**：同一目錄基底下的 `matched-cold-A-01/` 隔離了 9 個 debug 建置輸入路徑；套用 `matched-cold-A.patch` 前均與工作樹一致。唯一原碼差異是將 `prewarm` 固定為 `null`；`serve()` 仍檢查 socket 與 generation，`PLAY` 與 trace 程式不變。離線 `:app:assembleDebug` 退出 0；A 的 SHA-256 為 `3d35d598b897aa004b209703babe813dc0e7afffc225a769c1c1af69e47ba8e2`，B 及復原檔雜湊不變。兩者同包、同版、同簽；882 個 APK 條目的解壓內容只有 `classes3.dex` 不同。原件：`effective-A.diff`、`gradle.log`、`signer-A.txt`、`signer-B.txt`、`apk-entry-comparison.json`。未安裝或投放，對照 APK 不等於合格 A 窗口。

**封存的 TCL reservation 入口不相容，未試跑。** `tcl-prewarm-reservation-20261125-01/capture/run-once.py:41,227` 只接受舊預熱 APK 的 SHA-256，並非上述 A 或 B。另有獨立的型態差異：同目錄 `fixed_adb.py:425` 固定選 reservation，`tools/bench/device_trace_smoke.py:1194–1200,1468–1470` 把 `files/trace_next_session` 建為目錄；A/B 的 `TraceControl.kt:52–68` 只接受 32 位元組普通檔，遇目錄回傳 `-1`，在 `TraceBridge.arm` 和匯出之前停止。這條入口無法為 A/B 提供有效 FIN，不代表播放失敗。

不改舊 APK pin，不切換至該工具的普通檔分支：`device_trace_smoke.py:1443` 將 `require_grant` 綁在 reservation 模式，僅改模式不會保留同輪 Cast 授權要求。保留現有 A/B；實測需可正確綁定新 APK、普通檔及同輪授權的參考裝置入口。未證實有此入口前，不計任何合格窗口。

**2026-11-26 首次冷 A 僅完成裝機與回退，未投放。** 指定 TCL 在 18 項輸入持續讀鎖下實裝雜湊 `3d35d598…`。Observer OFF 入口 exit 1；collector 啟動，但擷取前置 shell 回傳非零，在 `capture-ready` 與廣播點選前退出。`source=null`、無 Cast／同輪 grant／FIN，原 45 秒素材未播放。確切失敗的 shell 尚未辨明；不是播放或預熱的效能結果。

原件位於 `%TEMP%/opencode/mirax/`：`tcl-cold-a-first-20261126-01/parent.jsonl:1–9`、`tcl-cold-a-live-20261126-01/run/result.json:2–21`、`mirax_smoke_af8338e95381467993c050b808b9973a/summary.json:8–11`。原 APK `f0cb41a1…` 回退驗證成功，歷程雜湊相同，無 trace reverse／sentinel 殘留。設定前後原件均保留；`prefs-reconcile.json` 只差 `advertising_enabled=true→false`，符合 `MiraxApp.kt:41–50` 新程序不恢復廣播、`SessionHost.kt:366–373` 寫回閒置狀態，不重設為廣播。合格 A **0/2**；不重跑這個入口，也不計入參考機驗收。

**第二次冷 A 定位至 `sentinel_publish`，仍未投放。** 只換獨立複核過的失敗標籤與隔離入口，冷 A APK／素材／同輪 grant 不變；18 項輸入持續讀鎖。`mirax_smoke_d5c0d3ceaf8f46c8a44a9a14a07a9d01/summary.json:8–11`：`pre-ready[sentinel_publish]: ADB shell returned nonzero exit`，對應 `tcl-cold-a-labeled-20261126-02/tools/bench/device_trace_smoke.py:1495–1500` 的檔案檢查與 `ln -T`，尚未分辨哪一條失敗。事後無運算元探針回 `ln: Needs 1 argument (see "ln --help")`，不證明硬連結可用。`tcl-cold-a-labeled-20261126-02/run/result.json` 無廣播點選、投放、grant 或來源播放；`tcl-cold-a-second-20261126-02/parent.jsonl:7–9` 驗得原 APK、設定及歷程回復至本輪前狀態，無 trace reverse／sentinel 殘留。合格 A 仍 **0/2**，無效能數據。

**獨立驗證：指定 TCL 的 `run-as` 硬連結被拒。** 核對原 APK `f0cb41a1…`、固定 transport 1、UID 10246 及接收器閒置後，在自有暫存目錄對 32 位元組檔案執行一次 `ln -T --`：exit 1，`Permission denied`。暫存目錄已刪除並另行唯讀確認不存在。原件 `%TEMP%/opencode/mirax/tcl-ln-probe-20261126-01/native-ln.log:1–11`。此結果排除直接重試硬連結路徑，不回填冷 A 的精確 stderr，也不判定是哪項系統政策拒絕。未換裝、未寫實際 sentinel、未投放；A 仍 **0/2**。

**既有 `RENAME_NOREPLACE` helper 無已驗證的安全交付入口。** `%TEMP%/opencode/mirax/tcl-cold-a-labeled-20261126-02/fixed_adb.py:112–151` 不開放 `push`；私用 stdin 僅收最多 32 個十六進位字元。`parent-once.py:199–225` 的二進位流只用於鎖定的 APK 安裝／回退。舊 `tcl-noreplace-parent-ffa80746-01/run/steps.jsonl:29–30` 顯示 helper 雜湊相符但 mode 為 `0666`，`run/result.json` 記錄拒絕及 `cases=[]`，未執行 syscall。已核對的 helper `b64ea046…` 僅接受測試目錄內固定假資料，不發布實際 sentinel。此路徑仍 blocked，不推論 TCL 不支援 syscall；不放寬權限、不新增傳輸工具、不重跑冷 A。

### Windows Media Player Legacy 不採用

已安裝，但 [framesSkipped](https://learn.microsoft.com/en-us/previous-versions/windows/desktop/api/wmp/nf-wmp-iwmpnetwork-get_framesskipped) 只計跳幀、[frameRate](https://learn.microsoft.com/en-us/previous-versions/windows/desktop/api/wmp/nf-wmp-iwmpnetwork-get_framerate) 是即時速率、[bufferingCount](https://learn.microsoft.com/en-us/previous-versions/windows/desktop/api/wmp/nf-wmp-iwmpnetwork-get_bufferingcount) 只適用串流。既有介面不足以驗證本機素材完整 2,700 幀及零等待／停滯。不新增播放器或 graph、不試跑；不據此推論實際解碼能力。

### 來源准入：目前無合格路徑

- 最近三份 Chrome `run-1-off.json:112–153` 均為 `pass=false`。全素材結束時累計 `totalVideoFrames=2700`，其中 4 幀已在初始快照內，窗口增量為 2,696；不能把累計值當作窗口內足量。三輪各掉 7／5／4 幀，等待 0／0／5。
- 同素材的 Windows Media Engine 本機測試回報 2,699 幀渲染，掉幀／腐損計數皆為 0，`passed=false`；未 Cast，不把差一幀推論成實際掉幀。原證：`%TEMP%/opencode/mirax/tcl-mf-local-render-ffa80746-01/run-13ebd66efae3/render.out:1`。
- 本機 `PATH` 與 `App Paths` 未找到 VLC、mpv 或 ffplay；未掃描可攜版、安裝或啟動播放器。使用者已明確授權本機 Win+K。A 仍 0／2，卡點是已驗播放器沒有合格窗口，不是 Windows 操作權限；僅評估本機不同播放路徑，沿用原素材與驗收，不重跑舊投放。

### Media Engine 不可原樣接入現有 Win+K 流程

- Win+K 選台守衛驗證自有 setup 視窗，與播放器無關（`.scratch-cast-setup-01/coordinator.ps1:844–895`）。同輪派送收據及 collector grant 可綁定接收擷取，不證明播放視窗位於 Miracast 複製畫面。
- `%TEMP%/opencode/mirax/tcl-d3d12-end-only-20261121-01/` 的 `run-once.py:188–193,244–261` 固定啟動並驗雜湊綁定的 Chrome／Node 來源；`source/native-focus-08.ps1:940–975` 拒絕非私有 Chrome HWND。Media Engine `render.ps1:128–136,264–280` 只建立本機視窗、輸出統計，沒有同輪位置與程序回收收據。
- `run-once.py:1050–1080,1385–1396` 缺原來源的 `native-focus.json`／`summary.json` 即不執行自動斷線；來源 exit 0 也不能替代收據。未找到可承接這兩個檢查的既有 Media Engine 入口，不派送或放寬守衛。**判定只限原樣替換**：投放能否達完整 2,700 幀仍未知，本機 2,699 幀不證明不可行。未啟動播放、投放或 ADB。

### Edge 本機新路徑：啟動器退出，未播放

只執行一次 `tcl-edge-local-off-20261121-01/run_once.py --local-off`，不接 Win+K 或 ADB。前置確認本機互動 console 與單一 HDMI；`run-local-off/pins.json:8–22` 綁定原 45 秒／1920×1200@60 AVC。私有 stock Edge 157.0.4341.60 使用新 profile 與 loopback，不改解碼或 overlay 旗標。

`run-local-off/commands.jsonl:4–6`：啟動的 `msedge.exe` PID 15672 在 10:25:37.062 UTC exit 0。`failure.json:2` 拒絕 `Private Edge exited before CDP readiness`，`summary.json:15–29` 無播放紀錄。清理後私有 profile 的 `DevToolsActivePort` 已存在，檔案修改時間 10:25:38.3075194 UTC，晚於啟動器退場約 1.25 秒；沒有留下可證當時 listener PID 的紀錄。只證明啟動器退場與端點出現不同步，不推定實際 Edge 解碼器、視窗、掉幀或播放能力。

`job-admission.json` 核實先以暫停狀態加入自有 Job；`job-exit.json:4–11` 記 worker exit 1、Job 強制回收、`active_processes=0`、無回收錯誤。唯讀查本輪 HTTP／CDP loopback 埠皆無 listener。保留失敗與原證，不重跑此候選；後續只有在能核對 listener 是本 Job 內且綁定私有 profile 的 Edge 成員時才考慮接入。**本機 2,700 幀未驗，合格 A 仍 0／2。**

### Edge 本機交接已驗，同步提示阻止播放

只執行一次新候選 `tcl-edge-local-off-20261121-02/run_once.py --local-off`，沒有重跑 `-01` 或任何投放。`run-local-off/cdp-request.json` 與 `cdp-reply.json:8–14` 同筆配對：bootstrap PID 17832 正常退場後，實際 CDP peer PID 10452 經同一匿名 Job、反向 TCP 四元組、精確 Edge 執行檔及私有 profile 順利准入。`summary.json:14–20` 的實際 `Browser.getVersion` 為 `Edg/157.0.4341.60`。

`states.jsonl:17`／`summary.json:22–45` 同時有原本機播放頁與 `edge://sync-confirmation-dialog/`。守衛在頁面附接前拒絕，沒有操作同步頁、不登入，沒有送出 Play。提示標題不是資料已同步的證明；2,700 幀及解碼器仍未驗。

`summary.json:49–57` 已建檔的私有 actor `Browser.close` 成功；`job-exit.json:4–12` `cdp_admitted=true`、`forced=false`、`active_processes=0`，無回收錯誤。已確認當輪 HTTP／CDP listener 均為 0，未操作 Win+K 或 ADB。不同意、不略過同步提示，也不要求使用者手動處理；本輪不重開 Edge。合格 A **0／2**。

### 2026-11-22：Media Engine 未啟動，投放標題核對拒絕

原 code7／原 AVC 的單次診斷 `0e0caa5fa74444bd8e3004ff46435c19` 執行 `--observer-mode off`，退出碼 1。接收端已開啟廣播；Windows 在點選目標前回報 `Cast title differs from the OFF reference`，無派送回執。Media Engine 沒有啟動，擷取無 FIN。**合格 A：0／2**；此結果不能判定 Media Engine 播放能力。

原證：`%TEMP%/opencode/mirax/tcl-mf-cast-source-20261121-01/parent-live-01.json`、`staged/run/{result.json,parent-postflight-01.json,parent-idle-closeout-01.json}`，以及同輪 `playback-7cb7fadf/owned-cast_0e0caa5fa74444bd8e3004ff46435c19/cast-child.stderr.raw:1`。初次回查廣播尚未停止、設定雜湊不同；後續唯讀確認廣播閒置、兩份資料均與原雜湊相符，未送 Stop。主機投放路徑、本輪程序與 trace 無殘留。不重跑或放寬標題核對。

同輪的 Cast 摘要 `utc` 是階段開始，非子程序結束。`click-phh-evidence-20261122-023033-596/cast-crop.png` 寫於 18:30:33.978 UTC，介於該輪子程序日誌建立與寫入完畢之間，顯示已廣播的目標列；舊 OFF 參照的標題區有 8,505／8,820 像素不同。第二張即時比較圖未留存，不推定外觀變化原因。

另外一次**只檢視、不連線**取得新 OFF 圖 `click-phh-evidence-20261122-030512-668/cast-crop.png`。目標不在列表，檢視前後均核實廣播閒置與資料未變；主機程序已回收。這張 OFF 與上述 ON 封存圖尺寸皆為 384×810，標題區完全相同、目標列相差 875 像素。這支持更新精確參照，不支持移除檢查或假定下一輪的兩張即時畫面一定相符。

### 2026-11-22：新 OFF 參照通過投放，來源未取得前景

`2669995418c94a45843d8f8095225383` 以原 code7、原 45 秒 AVC 與新 OFF 精確參照執行一次，取得真實 Cast 回執、擷取授權並正常斷線。Media Engine 已載入 1920×1200／45 秒素材，通過同輪 HWND 歸屬、矩形與投放路徑核對，但未通過最後的主控台與前景視窗聯合檢查，**未呼叫 Play**。回執未區分哪個條件失敗；播放結束計數缺失，不填 0，不能判定來源掉幀或硬解能力。

固定 trace 驗證器通過：18,303 筆、session／generation 1／1、FIN／EOF，8,134 筆 RTP 觀察橫跨 28.865 秒；整段 PES→codec input p95 為 7.772 ms，**不是 45 秒播放窗**。同輪歷程只新增 1 筆（21→22，舊項完全相同），RTSP 選定與結束 metadata 均為 1920×1200@60，未從該筆歷程核實解碼器名稱。APK／設定未變，接收端閒置；主機與裝置無本輪程序、投放路徑或 trace 殘留。合格 A **0／2**，無畫質或效能結論。

原證：`%TEMP%/opencode/mirax/tcl-mf-cast-source-20261121-01/reference-02/parent-live-01.json` 與 `run/{result.json,source.out,trace-summary-absolute-02.json,parent-postflight-01.json}`。保留第一次 validator 啟動的匯入失敗；僅調整 Python 啟動旗標後重驗同一份 trace，沒有重投。

### 2026-11-22：單次視窗啟用仍未取得可播放狀態

`focus-03` 只增加對已驗自有視窗的一次 WinForms `Activate()` 請求機會，不注入輸入、不強制焦點，仍須通過主控台／前景聯合檢查。實機診斷 `dd760d3059264c5f928fb9959412f092` 取得 Cast 回執與擷取授權，原素材已載入，但同一聯合檢查仍拒絕，**未呼叫 Play**。原始回執不足以區分未送出啟用請求、Windows 未給前景或主控台條件變動。停止此自動啟用路徑，不重播、不放寬檢查。

正常斷線，來源 Job 活動程序為 0。trace 驗證器通過：17,773 筆、session／generation 2／2、FIN／EOF；7,824 筆 RTP 的接收端觀察跨度 27.989 秒，不是素材播放窗。歷程 22→23，原 22 筆完全相同，唯一新增連線的實選與結束 metadata 均為 1920×1200@60，未核實該輪解碼器名稱。APK、UID、設定未變，主機與接收端無本輪殘留。**合格 A：0／2**，不宣稱畫質或效能收益。

原證：`%TEMP%/opencode/mirax/tcl-mf-cast-source-20261121-01/focus-03/parent-live-01.json` 與 `run/{result.json,source.out,trace-summary-absolute.json,parent-postflight-01.json}`。

未採用自動點擊標題列交接：雖然 Cast 回執是在點選後寫入，`ownedInputTick` 仍取自 Win+K 前的準備階段。現有回執無法核實從點選到播放視窗接手期間的輸入歸屬；這不代表當時有人介入。未修改守衛、未再投放。下一次基線試驗須有安全且可驗證的前景交接或不同的已授權來源，並能取得同輪接收端影片層證據。

也不沿用 Win+K 準備視窗播放。`coordinator.ps1:879–895` 在 Cast 階段結束時要求關閉該視窗；`focus-03/run-once.py:1749–1756` 才另外啟動受 Job 管控的播放器。即使保留準備視窗，仍未證實 ShellHost 交還前景。不為此重寫啟動器或重跑；此判定不否定 Media Engine 的播放能力。

### FFplay 不採用

封存包內有 `ffplay.exe`，未解壓或啟動。FFmpeg `n9.0.2` 的 [`fd`](https://github.com/FFmpeg/FFmpeg/blob/n9.0.2/fftools/ffplay.c#L1748-L1788) 只加總過早與過晚丟幀，[`SDL_RenderPresent`](https://github.com/FFmpeg/FFmpeg/blob/n9.0.2/fftools/ffplay.c#L1414-L1426) 不累計影片呈現幀數。`showinfo` 是濾鏡輸出，正常退出也不證明 45 秒播足 2,700 幀且沒有腐損、等待或停滯。不採用原版 CLI 作來源驗收；不據此判定播放器無法正常播放。

### 接收端啟播：下一個產品候選

沿用上述三次完整素材播放的 `trace-summary-absolute.json`，時間皆為接收端本地毫秒。三輪皆不合格，不作 A/B。

| 診斷 | 首筆 PES → Surface 就緒 | 首筆 PES → 首筆成功 codec input | codec 初始化 |
|---|---:|---:|---:|
| D3D12 | 308.120 | 442.072 | 18.601 |
| D3D12、overlay off | 261.012 | 302.730 | 14.636 |
| 只讀前後計數（退回軟解） | 367.640 | 414.799 | 14.082 |

三輪從首筆 PES 到首筆成功送入的時間中，70–89% 發生在 Surface 就緒前。這不能把時間歸給面板建構，卻支持先比較已縮小啟播工作量的單一變更：`PictureActivity` 收合時不建構控制項，首次 Back 才建立。既有 TCL RED／GREEN 已驗證控制項延後建立及首次 Back 可用（[原始輸出索引](22-debug-overlay-layout.md#2026-11-21-green)）；未量出啟播改善。不要把疊層排版修補併入同一效能對照。

合格 A 仍為 **0／2**。下一次基線須有安全前景交接，並能取得同輪接收端影片層證據。先完成同源基線，再單獨比較候選的「首筆 PES 組裝到首筆成功 codec input」接收端耗時（毫秒，越小越好；任一時點缺失不填 0）。不重跑舊失敗、不調 codec 或 Windows 旗標。此時間不是首畫面顯示或跨端延遲。

### 2026-11-23：首次來源播放與 A1／A2 診斷（仍不合格）

修復原生 Wi-Fi Direct adapter 狀態並在已授權的 Media Engine 視窗通過前景 gate 後，完成兩次 45 秒真實 Cast；不再是 `PlayInvoked=false` 的前景拒絕。兩輪均 `PlayInvoked=true`、自然 `IsEnded=true`、source window 1920×1200、`DurationSeconds=45`、統計起點 0／0／0、`StatisticsErrors=[]`，且 Android 被動 collector `status=complete`、觀察到 `PictureActivity`。

| Run | Windows Media Engine Rendered / Dropped / Corrupted | PlaybackMilliseconds | Collector | 判定 |
|---|---:|---:|---|---|
| `75963a67e2814277bb4aec3ca379d386` | 2661 / 17 / 0 | 44,929 | complete；`observed_picture_activity=true` | 不合格 A |
| `16d4d8ed9fb54e889fe37f4c319b754b` | 2665 / 18 / 0 | 45,107 | complete；`observed_picture_activity=true` | 不合格 A |

兩輪均因 2,700 rendered／0 dropped／0 corrupted 門檻而失敗，故合格 A 仍是 0／2。PLY-005 的預設主指標（接收端呈現間隔及有效輸出覆蓋率）已在票面定義，但本次 PES／輸出身分及 callback timebase 未能配對，故無法比較這些主指標或凍結 delta；不以 4／1／0 的 MF 原始差值替代。這次證明「真實來源播放可以啟動」與「同輪 trace 能完整到 FIN」，不證明接收端畫面實際呈現、面板無掉幀或效能收益。

原始證據：`%TEMP%/opencode/mirax/tcl-mf-cast-source-20261121-01/staged/run-A1-75963a67/`、`run-A2-16d4d8ed/`；Android 原始 trace：`mirax_smoke_75963a67e2814277bb4aec3ca379d386/trace.csv`、`mirax_smoke_16d4d8ed9fb54e889fe37f4c319b754b/trace.csv`，兩份均由既有絕對路徑 `trace_summary.py` 驗證。完整執行因果與限制見`.slim/deepwork/tcl-autonomous-20261118-ffa80746/progress.md`。兩輪後均已停止本方廣播，P2P group／38479 trace listeners 為 0，回到 `MainActivity`／`Ready`；偏好資料回到原 hash，連線歷程只保留實際新增紀錄。未改產品 codec／queue 或驗收門檻。

### 2026-11-23：桌面級 DWM 延遲探針（A3，不合格）

在只讀 Media Engine 外圍增加桌面級 DWM `cFramesLate` 前／後快照，以判斷是否同時出現全桌面合成晚呈現；`HWND=NULL` 依 Windows 8.1+ 要求，這不是 app/window/Miracast 專屬計數。A3 仍實播 45 秒並自然結束：Windows MF 計數為 2,619 rendered／32 dropped／0 corrupted，仍不符合 2,700／0／0；DWM `FramesLate=0` 前後。這只能說本次 DWM 全域計數沒有增加，不能證明來源視窗或手機面板零掉幀。Android collector complete、`PictureActivity` observed；trace summary 65,303 events，`displayed_pixels_verified=false`、`callback_timebase_verified=false`。此量測改變了觀察程式，不與 A1／A2 共用 A-to-A 變異；沒有產品修改、沒有合格 A、沒有 A-B-B-A。

原始證據：`%TEMP%/opencode/mirax/tcl-mf-cast-source-20261121-01/staged/run-DWM-A3-ddc27632/`，來源輸出 SHA `fba54ea4…`，絕對路徑 trace 摘要 SHA `d688bdd8…`；被動 trace 原件為 `mirax_smoke_ddc27632e55541059e41d36a6223bc1d/trace.csv`。DWM 資料僅採桌面級解讀，未轉換 QPC ticks 或推論窗口幀數。

2026-11-23：來源閘門 `2700／0／0` 的來源與可達性（離線核算，未操作裝置）

**這條閘門不在本規格內。** `grep -n 2700 docs/` 的結果顯示它只出現在工單敘述與量測資料裡；[共同驗收](acceptance.md) 全文沒有 `2700`（`grep MENTIONS_2700 → False`），[開工決策](kickoff-decisions.md) 也沒有。它的唯一權威來源是來源 harness 的硬編碼字串：`%TEMP%/opencode/mirax/tcl-draincadence-source-ffa80746-21/render.ps1:448`

```
result.After != null && result.After.Matches(2700)
  → reasons.Add("Expected VT_UI4 counters: zero start, 2700 rendered, zero dropped corrupted")
```

**2700 這個數字有客觀依據**：`workload_v1.mp4` 的 MP4 容器本身即 2700 個影格（`mdhd timescale=15360 duration=691200 → 45.000 s`；`stts` 單一 entry，`total_samples=2700`，`delta=256` 恆定 60 fps；`stsz sample_count=2700`）。所以 2700 是素材總影格數，不是隨意常數。

**但它在讀取時點上不可達。** `render.ps1:418–427` 的順序是：迴圈在觀察到 Ended 後立刻離開，再做 **一次** `Pump`，然後讀 `After` 計數。沒有任何 drain 等待。最後一幀若仍在該 vsync 內未呈現，就不會進入 `Rendered`；若真的被丟棄則會進入 `Dropped`，兩者都不會憑空消失。

九份有計數的 `source.out` 實測（全時程，非僅本輪四次）：

| rendered | dropped | corrupted | lane |
|---:|---:|---:|---|
| **2,699** | **0** | **0** | `tcl-draincadence-source-ffa80746-21` |
| 2,688 | 6 | 0 | `tcl-renderclock-source-ffa80746-18` |
| 2,686 | 8 | 0 | `tcl-renderclock-source-ffa80746-18` |
| 2,678 | 11 | 0 | `tcl-draincadence-source-ffa80746-21` |
| 2,665 | 18 | 0 | `tcl-mf-cast-source-20261121-01`（×2） |
| 2,661 | 17 | 0 | `tcl-mf-cast-source-20261121-01` |
| 2,619 | 32 | 0 | `tcl-mf-cast-source-20261121-01`（×2） |

`EXACT 2700/0/0 observed: 0 of 9`；`MAX rendered ever: 2699`。

**唯一那筆 0 掉幀的 run 恰好是 2,699／0／0**，也就是：來源在這 45.100 秒內沒有任何一幀被丟棄或損壞，卻仍只數到 2,699。0 dropped 且 0 corrupted 而少 1 幀，只能是該幀在讀取瞬間尚未被呈現並計數。這正是 `render.ps1` 沒有 drain 等待的直接後果。

**因此「把閘門從 2700 降到 2699」不是正確的問法。** 正確的陳述是：規格對合格 A 的要求是「來源穩定與 observer 成本有證據」；四次 run 中有一筆達到 0 掉幀、0 損壞、2,699 呈現、45.100 秒、60 fps 恆定素材，這是來源穩定性的直接證據。硬編碼的 `Matches(2700)` 額外要求「讀取瞬間剛好數滿全部影格」，該要求比規格更嚴，且在現行 harness 的讀取順序下結構性不可達。

**限制與保留**：九份 run 之中只有一份達到 0 掉幀，其餘八份掉 6–32 幀。所以「來源穩定」不是常態達成，而是間歇達成；把單一 0 掉幀 run 當成可重複的基線仍有風險。本節只主張該閘門不是規格條文、且其常數在現行讀取順序下結構性不可達，不主張來源已穩定達標。

本輪未操作裝置、未重跑投放、未修改 harness。

2026-11-23：`-16`（D3D12 OFF）判讀——未播放，不產生任何 A

接手步驟第 1 步要求先判讀 `-16`。它是唯一已執行的 D3D12 OFF 對照，但它**從未進入播放**，因此不存在影片層、trace 或品質可判讀。

| 證據欄 | 值 | 意義 |
|---|---|---|
| `source` | `null` | 來源沒有任何成功回報 |
| `cast_dispatch_receipt` | `false` | 投放派發沒有 ack |
| `challenge_grant` | `not_attempted` | 驗證手握根本未發生 |
| `capture` | `1` | 擷取失敗碼 |
| `normal_disconnect` | `false` | 不是正常断開 |
| `observed_picture_activity` | `false` | 從未觀察到 PictureActivity |
| `picture_observed_utc` | `null` | 沒有任何畫面時刻 |
| `collector_exit_code` | `1` | collector 異常退出 |
| `errors` | `collector exited 1 without FIN` | 沒有 FIN |
| trace 檔 | **不存在** | `mirax_smoke_bae2eabe…/` 內無 `.csv`、無 FIN |

失敗階段已定位：`cast.err` 記錄 `Guarded Cast helper failed exit code 1`（`coordinator.ps1:443`），
並且 `passive.err` 記錄 `INCOMPLETE: incomplete passive capture`。
清理側則正常：`cleanup.out`「Stage Cleanup completed (staged-ownership-ready) CleanExit=True, Outcome=already exited」，`cleanup.err` 空。

**因此**：

- 這不是「來源品質不合格」，也不是「畫質退步」。它是**投放前步驌失敗**，屬於 blocked，不屬於 failure，更不屬於 not-applicable。
- 它也**不能用來支持或否定 D3D12 影響**。接手文件要求「同一 player `D3DVideoDecoder is using D3D12 backend`」舎「實際硬解、無 fallback」才能對照；本次連播放都沒有，不可能滿足。
- 依接手規則，**不重跑 `run-once.py`、不重跑 `-15`**。若要推進，只能選一個新變因，並且不得反覆改 harness。

**對本單的影響**：本單的 A 計數不變（合格 0／2），但理由需要更正確：仍然是「尚無合格 A」，而 `-16` 屬於「尚未產生任何觀察」。二者不同，不得合併成單一失敗。

本節只判讀已存在的結果檔，未操作裝置、未重跑、未改 harness。

2026-11-23：裝置上已安裝的 APK 不是任何工單所描述的那一個（唯讀核對）

**這是本輪唯一新增的可驗證事實，也是所有實機證據的前提。** 只用唯讀指令取得，未安裝、未解除安裝、未改任何裝置狀態。

| 來源 | versionCode | sha256 |
|---|---:|---|
| 工單釘選的投放身分（`parent-preflight.json`、各輪 `invocation.json`） | 7 | `157cf3596e16e11f9b09cdad828ab5762aa0891d44d44f3bdbd0737cd87945f7` |
| 裝置目前實際安裝（`pm path` + `sha256sum`） | **9** | **`9e5952e2aa8a524e80984c2937a02e7ad7d573e0ed79670a6ad85e55efb640f3`** |
| 本工作樹宣告（`app/build.gradle.kts:14`） | **4** | 本機建置產物另有三個雜湊，見下 |

三個數字全部不同。裝置端的 `lastUpdateTime` 是 `2026-11-23 18:17:09`，即**本輪工作期間被更新過**；`firstInstallTime` 仍是 `2026-11-15 13:16:24`，所以是就地升級，不是全新安裝。

本工作樹建置產物（唯讀列出，未安裝）：

```
6e7cc33563f5932a1f5ceb2a2bca7cfd51fef79fab983a0d26bd7760386a9448  app-debug.apk
514b29f0a82f46a97f3dcc1b8dc577f8822c886e791e2d2e418ff7287805358d  app-release.apk
d801e279e575261e2f6d529ced1da263675385676ba202d3206b535f2f53f51d  app-debug-androidTest.apk
```

這三個也都不等於裝置上那個 `9e5952e2…`。

**對本單與其他工單的影響：**

1. 本單與其他 17 條依賴實機的驗收條件，其既有 run 證據**全部來自 versionCode 7 那個 APK**。那個 APK 現在已不在裝置上。
2. 裝置現在跑的是 versionCode 9，而且不是本工作樹（versionCode 4）建出來的。**沒人知道它是從哪個原始碼樹建出來的。**
3. 因此「現在的裝置行為」與「工單記錄的行為」之間沒有任何已建立的身分連結。任何新的實機觀察都必須先重新釘選它自己的 APK 雜湊，不能沿用舊釘選值。

**這不是 blocked、不是 failure、也不是 not-applicable，是「身分未知」。** 依本規格對證據的要求，未知不得寫成通過，也不得寫成失敗。

**沒有做的事**：未安裝本工作樹的 APK、未解除安裝、未清除資料、未重跑投放、未改任何持久設定。裝置的 store、簽章與使用者資料維持原狀。

**後續若要取得合格 A**：必須先決定要用哪一個身分（重新建置並釘選、或沿用裝置現有那個未知來源的），並在 `invocation.json` 等級重新記錄 versionCode 與 sha256。在釘選與實際安裝一致之前，實機項維持不可宣稱。
