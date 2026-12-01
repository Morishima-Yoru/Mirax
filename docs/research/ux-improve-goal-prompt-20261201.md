# Goal Prompt: Mirax Autonomous Extend Baseline & UX Improvement Sequence (2026-12-01)

Spec: `Morishima-Yoru/Mirax#77` | Tickets (in strict sequence): `#78 → #79 → #80 → #81 → #87 → #88`
Branch baseline: `ply/checkpoint-20261129` @ `c8d4921` (product code `@b27f4dc`, 750/0/0 unit tests green).

---

目標：依 Spec `#77` 與依賴鏈 `#78 → #79 → #80 → #81 → #87 → #88` 循序（In Sequence）執行 Mirax 實質體驗改進，每一步獨立實作、實機量測、有效才留，將延遲、60Hz 滿幀、延伸解析度清晰度、UIBC 觸控與高更新率邊界全面落地驗證。

## 已授權操作（全程無人值守，使用者不在現場）
1. **允許主機延伸模式切換與 Miracast 單螢幕模式設定**：透過 Win32 CCD API（`QueryDisplayConfig` 快照 → `SetDisplayConfig(..., SDC_TOPOLOGY_EXTEND | SDC_APPLY)` → `DisplayConfigGetDeviceInfo(GET_TARGET_BASE_TYPE) == 15` 鎖定 Miracast → `GET_SOURCE_NAME` 取 `\\.\DISPLAYx` → `EnumDisplaySettingsExW` / `ChangeDisplaySettingsExW(..., 0)` 單改 Miracast 顯示器 → `finally` 以 `SDC_USE_SUPPLIED_DISPLAY_CONFIG | SDC_APPLY` 還原快照）。**禁止** `SDC_SAVE_TO_DATABASE`、禁止改動主實體螢幕、禁止安裝 VDD。
2. **允許編譯與安裝候選 APK 至 TCL 9469X**：嚴格限 `adb -s FILFVGGQGAF6WSSW`（先備份現行 `base.apk` `7c2b925a…707`），安裝後必讀回 `ro.product.model == 9469X` 與 `pm path` / `sha256sum`。**嚴禁碰觸 `HA1CSQTM`**。
3. **允許無人值守啟用 Windows 11 Cast 輸入授權**：連線後以 UIA（`System.Windows.Automation`，必要時輔以 OCR）對 Cast 面板（`ms-settings-connectabledevices:devicediscovery` / `ControlCenterWindow`）勾選「Allow mouse, keyboard, and other input from this device」。
4. **允許本地聚焦 commit（Conventional Commits）**，**禁止 `git push`**。

## 固定硬門檻（每輪實機）
1. **電源前置**：開跑前用 `powercfg /query` 確認 AC `VIDEOIDLE / STANDBYIDLE / HIBERNATEIDLE = 0x0`，否則立即停止（hard block）。
2. **跑者與輸出**：只使用 `C:/Users/User/AppData/Local/Temp/opencode/mirax/live-bench-20261129/run_live_trial.py` 與 `tools/bench/latency_probe.py`，Observer OFF，每輪新輸出目錄，驗收必達 `status=complete`、`errors=[]`、`rc=0`、`FIN` 與 5 檔齊全。
3. **指標紀律**：主指標一律由 `tools/bench/trace_summary.py`／`latency_probe.py` 產出，禁止手算；`UNKNOWN ≠ PASS`、`N/A ≠ PASS`；未證明者不勾 AC。
4. **單變因 A-B-B-A**：任何效能改進皆採嚴格 `A1-B1-B2-A2`，兩組配對皆須大於 `delta = max(v, r)` 且無畫質／Active-window FPS／穩定度退步才保留；未達標即 `git revert` 並誠實記錄 `performance-not-accepted`。
5. **結尾清理**：每次 run 後確認主機拓樸已還原、TCL `mGroup null` / P2P idle、`adb reverse --list` 清空、sentinel 移除。

## 執行順序（嚴格依序，前一單結案並更新 GitHub Issue 後才開下一單）
1. **`#78`（ux-improve 01 — 無人值守延伸模式基線）**：實作 CCD 延伸＋Miracast 單螢幕模式腳本（含 `-SelfTest`）、核對 `play_workload.ps1`/`latency_stimulus.ps1` 精準投放在 Miracast `!Primary` 螢幕、備份舊 APK 並部署 `@b27f4dc` 至 TCL，建立延伸模式 `1920x1200@60`（同步驗證 #66）與 `2200x1440@60` 雙基線（含 `latency_probe`）。
2. **`#79`（ux-improve 02 — 60Hz 推不滿深度歸因）**：在 `tools/bench/trace_summary.py` 增量加入 Active-window FPS 與四桶歸因（靜態稀釋／來源 PTS 跳幀／80–108ms RTP gap 含 Wi-Fi MCC 查證／接收端壓制與抖動），對照 Duplicate 舊基線 vs `#78` Extend 新基線，輸出診斷報告至 `docs/research/`。
3. **`#80`（ux-improve 03 — P1 解碼與輸出低延遲）**：消除 `H264SurfaceDecoder.kt:419,1071,1315,1334` 2ms 輪詢與單鎖競爭（保留 750+ 離線單元測試與既有契約），於 `#78` 延伸基線跑嚴格 `A1-B1-B2-A2` 驗 `1→3`／`4→6`／`0→6` 與 Active-window FPS（若另評 TCL 120Hz 面板鎖定，須獨立為另一組 A-B-B-A）。
4. **`#81`（ux-improve 04 — P2 無界 PES 提前出幀）**：先探後改——先於延伸實流確認 `pesLen == 0`、AUD、RTP Marker 與 `last_rtp → next_pusi` 延遲；若無跨幀等待即零產品碼結案 `not-applicable`；若證實有等待則實作最小安全 flush＋單元測試＋嚴格 `A1-B1-B2-A2`。
5. **`#87`（ux-improve 05 — P3 UIBC 無人值守啟用＋單一時鐘 RTT）**：以 UIA/OCR 無人值守勾選 Cast 輸入授權、驗證延伸螢幕觸控命中（`WM_POINTERDOWN`/`WM_LBUTTONDOWN > 0`），並首次產出單一時鐘 `uibc_rtt`（`input_to_surface_rendered_ms`）。
6. **`#88`（ux-improve 06 — 高更新率與 120Hz 能力探頂）**：先測符合 H.264 Level 5.1 與 TCL `c2.mtk.avc.decoder` `864,000 MB/s` 雙上限之模式（`1280x720@120`、`1440x900@120`、`1680x1050@120`、`1920x1200@90`，動態放寬 `WfdEdid.kt` 範圍）；僅在 Win11 24H2＋Intel HD 620 確實支援 >60Hz 時再隔離探測 `1440x2200@120`／`2200x1440@120`（`1,490,400 MB/s`）邊界。有效則 A-B-B-A 評估是否落地，否則回退並輸出上限報告。

## 停止與回報規則
- 僅在遭遇真正硬阻擋（`powercfg` 非 0、`ERROR_ACCESS_DENIED` 無法切延伸、UIA 被 UIPI 擋死且無備援、或硬體異常需現場介入）時才暫停並精確回報錯誤碼與證據；一般跨單推進不反覆停下來請示。
- 每完成一單即於對應 GitHub Issue 留證結案（含 commit SHA、APK SHA、run 目錄、實測數值表、風險／未覆蓋項），並更新 `.slim/deepwork/ses_e0470081fffe3JukoMoxaMocwq.md`。
- 全部 6 單完成後，於 `#77` 彙整前後對比總表（延遲、Active FPS、解析度、UIBC RTT、高更新率邊界）作為最終交付。
