# Goal Prompt: Mirax Wave 2 全量體驗改進（Tier S/A/B：路線 1＋路線 3，2026-12-02）

Spec: `Morishima-Yoru/Mirax#100` | Tickets (in strict sequence): `#101 → #102 → #103 → #104 → #105 → #106 → #107 → #108`
Branch baseline: `ply/checkpoint-20261129` @ `01d28d4`（已驗收 P1 APK `6a588cae`，753/0/0 離線單測全綠，Extend `1920x1200@60` 與自主 UIBC RTT 皆已就緒）。

---

目標：在將成果移植回 `origin/main` 之前，依 Spec `#100` 與依賴鏈 `#101 → #102 → #103 → #104 → #105 → #106 → #107 → #108` 嚴格循序（In Sequence）一次完成 Mirax 剩餘全部高價值改進（Tier S + Tier A + Tier B，路線 1＋路線 3）；每一步獨立實作、實機驗證、有效才留、無效即回退，最終產出前後對比總表與 `origin/main` 移植清單（Porting Manifest）。本波不涉入 Wayfinder `0.1.0`（`#89`）或待機頁重做（`#40–#45`）。

## 已授權操作（全程無人值守，使用者不在現場）
1. **主機延伸模式與 Miracast 單螢幕設定**：沿用 `tools/bench/miracast_extend.ps1`（CCD `QueryDisplayConfig` 快照 → `SetDisplayConfig(SDC_TOPOLOGY_EXTEND | SDC_APPLY)` → `GET_TARGET_BASE_TYPE==15` → `GET_SOURCE_NAME` → `EnumDisplaySettingsExW` / `ChangeDisplaySettingsExW(..., 0)` → `finally` 還原）。**禁止** `SDC_SAVE_TO_DATABASE`、禁止改動主實體螢幕、禁止安裝 VDD。
2. **自主編譯與安裝候選 APK 至 TCL 9469X**：嚴格鎖定 `adb -s FILFVGGQGAF6WSSW`（每次安裝後必驗證 `ro.product.model == 9469X` 與 `pm path` / `sha256sum`；`backups/ux03-p1-B-6a588cae.apk` 為本波回退基線）。**嚴禁碰觸 `HA1CSQTM`**。
3. **自主啟用 Win11 Cast 輸入授權**：沿用 `tools/bench/cast_enable_input.ps1`（`latency_probe.py --extend-mode --enable-cast-input`）於連線後自動勾選輸入權限。
4. **僅本地聚焦 commit（Conventional Commits，按子系統邊界切乾淨方便日後移植 `origin/main`）**，**禁止 `git push`**。

## 固定硬門檻（每輪實機）
1. **電源前置**：開跑前以 `pwsh` 查 `powercfg /query` 確認 AC `VIDEOIDLE / STANDBYIDLE / HIBERNATEIDLE == 0x00000000`，否則立即硬停。
2. **跑者與收據**：僅使用 `C:/Users/User/AppData/Local/Temp/opencode/mirax/live-bench-20261129/run_live_trial.py` 與 `tools/bench/latency_probe.py`，Observer OFF，每輪新輸出目錄，驗收必達 `status=complete`、`errors=[]`、`rc=0`、`FIN` 與 5 檔齊全。
3. **指標與誠實紀律**：主指標僅由 `tools/bench/trace_summary.py`／`latency_probe.py` 產出，禁止手算；`UNKNOWN ≠ PASS`、`N/A ≠ PASS`；未證實不勾 AC。
4. **嚴格單變因 A-B-B-A（效能單）**：`#101`、`#103`、`#104`（及 `#102` 效能項）須跑 `A1-B1-B2-A2`，兩組配對皆須大於 `delta = max(v, r)` 且無穩定度／畫質退步才保留；未達標即 `git revert` 並誠實記錄 `performance-not-accepted`。
5. **離線與結尾清理**：每次編譯前必過 `./gradlew :app:testDebugUnitTest --offline --no-daemon`（維持 ≥753 全綠）與 `tools/bench` `unittest` + `flake8`；每次 run 後必確認主機拓樸還原 `activePaths=1`、TCL `mGroup null` / P2P idle、`adb reverse --list` 清空、sentinel 移除。

## 執行順序（嚴格依序，前一單結案並更新 GitHub Issue 後才開下一單）
1. **`#101`（`S1` `p2p-scan-blackout`）**：修改 `PrimarySinkBeacon.java` 於 `groupFormed=true` 停止 `stopListening()` 與 1s `requestPeers()`、斷線恢復監聽、修 `announce=false` 失敗狀態；在 Extend `1920x1200@60` 跑嚴格 `A1-B1-B2-A2` 驗證 `307.3 ms / 123 ms` RTP 黑洞是否消除（或歸因至 Win11 `WLAN AutoConfig`），寫 `docs/research/uxv2-01-p2p-scan-blackout-20261202.md`。
2. **`#102`（`S2+S3` `wfd-hi-res-bitrate`）**：啟用 `microsoft_video_formats` 實測 `2160x1440@60`（MS-WFDPE §2.7.1.2 bit 4，`729k MB/s`）、修正 `wfd2_video_formats` 12-hex R2.1，並解除互動模式 20 Mbps 硬鎖與無條件 `@30` 注入；實機驗證 `2160x1440@60` 枚舉／穩態與 `1920x1200@60` 無退步，寫 `docs/research/uxv2-02-hires-bitrate-20261202.md`。
3. **`#103`（`A1` `rtp-submit-hotpath`）**：移除 RTP 執行緒內 `dequeueInputBuffer(2_000)` 阻塞重試與 `submitAccessUnit` inline `releaseOutput()`、安全快取 GOP 切頭驗證（守住 PLY-013）、複用 PES 緩衝減少複製；Extend `1920x1200@60` 跑嚴格 `A1-B1-B2-A2`（45 s + `latency_probe --enable-cast-input`），未過門檻即回退，寫 `docs/research/uxv2-03-rtp-submit-abba-20261202.md`。
4. **`#104`（`A2` `decoder-dwell-probe`）**：兩階段攻克 `3→4` `18 ms` `decode_dwell`——先階段 4a 逐項 `try/catch` 探測 `KEY_OPERATING_RATE`／低延遲 key 與 timed `releaseOutputBuffer(index, ns)` 並跑 `A1-B1-B2-A2`；僅具顯著空間時再執行階段 4b `MediaCodec.Callback` 非同步重構並跑 `A1-B1-B2-A2`；若 MTK 韌體硬鎖 1 幀即誠實回退，寫 `docs/research/uxv2-04-decoder-dwell-probe-20261202.md`。
5. **`#105`（`A3+B2` `rtp-resilience-teardown`）**：本地結束先送有界超時 RTSP `TEARDOWN` 消除 Win11 幽靈螢幕、RTP `SO_RCVBUF` 提至 `4 MB` 並讀回、`requestIdr()` 防靜默丟棄並可靠重試、`OUTPUT_HARD_STALL_MS` 安全收緊、`ConnectionEnded` 斷線原因與浮動球拖 X 防誤觸；補單測＋Extend 實測，寫 `docs/research/uxv2-05-resilience-teardown-20261202.md`。
6. **`#106`（`B1` `audio-reliability-mute`）**：接通 `microsoft_audio_mute` 至 `AudioTrack` 真靜音、修正 `audioPlayer` 重啟 sessionId 靜默丟音、緩衝調為 `2x minBufferSize`＋`getUnderrunCount()`＋`AudioFocus`＋`NO_PROGRESS` 防誤殺；補單測＋Extend 實測，寫 `docs/research/uxv2-06-audio-reliability-20261202.md`。
7. **`#107`（`B3+B5` `cursor-power-thermal-ux`）**：實作游標純座標快路徑（`PLY-019`）＋首圖前座標緩存＋`0x02` XOR/masked 游標支援；連線期加 `WifiLock`（`WIFI_MODE_FULL_LOW_LATENCY`）與 `PowerManager` 溫控監聽（斷線嚴格釋放）；`DebugOverlayView` 補齊 RTP gap／burst／starved／underrun 指標、`ACTUAL` 縮放置中；補單測＋Extend 實測，寫 `docs/research/uxv2-07-cursor-power-ux-20261202.md`。
8. **`#108`（`B4` `uibc-hidc-keyboard-mouse`）**：於 `wfd_uibc_capability` 宣告並實作完整 HIDC `Keyboard/USB` 與 `Mouse/USB`（含左／右／中鍵、懸停、滾輪、修飾鍵）、修 Type-3 MultiTouch `maxContacts=10`、改動態實體毫米尺寸；擴充 `latency_probe.py` 實機驗證 Extend 螢幕真實收到觸控＋滑鼠右鍵／滾輪＋鍵盤按鍵與最終 `uibc_rtt`；寫 `docs/research/uxv2-08-uibc-kbd-mouse-20261202.md` 與跨分支移植清單 `docs/research/ux-v2-porting-manifest-20261202.md`。

## 停止與收尾規則
- 僅遇真正硬阻擋（`powercfg` 非 0、`ERROR_ACCESS_DENIED`、裝置離線或硬體異常需人工介入）才暫停回報；一般跨單推進不反覆停下來請示。
- 每完成一單即於對應 GitHub Issue 留證結案（commit SHA、APK SHA、run 目錄、實測數值表、風險／未覆蓋項）並勾選 `#100` 對應項。
- 全部 8 單結案後，於 `#100` 彙整最終前後對比總表與 `origin/main` 移植清單（逐 commit SHA、影響檔案、保留／回退結論、潛在衝突與 cherry-pick 順序），並確認 TCL 安裝最終驗收 APK、主機單螢幕還原、`git status -sb` 乾淨。
