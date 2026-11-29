# Goal prompt: Mirax playback round-1 closure (2026-11-29)

Status: D5 confirmed 2026-11-29 (local commit allowed, no push); D1-D4 still await user confirmation. Router head: `.slim/deepwork/ses_e0470081fffe3JukoMoxaMocwq.md`.

---

目標：依 `docs/spec/playback-improvement-20261030/kickoff-decisions.md` §已確認 1 完成首輪交付：PLY-001 真實投放＋接收端 Surface 預熱（B `5636ff35…`）效能修補驗收。A1-B1-B2-A2 已 PASS（`docs/research/ply-prewarm-abba-20261129.md`），剩下的首輪門檻只有至少 10 分鐘整合。首輪不要求 24 單／254 AC 全部完成；其餘工單照下方順序當 backlog 推進。

## 固定條件（每輪實機）
1. 只碰 TCL `9469X`（`adb -t 1`）和自有 Windows 主機；禁碰 `HA1CSQTM`。
2. 投放前把主機解析度設成 1920×1200@60，讀回確認；不支援就用最接近的 16:10 模式並記為偏離。結束後改回原設定並讀回。只改解析度，不改顯示拓樸。
3. 來源端螢幕休眠和待機已由使用者關閉；10 分鐘輪次前用 `powercfg /query` 讀回確認，不自行改電源設定。
4. 素材 `workload_v1.mp4` SHA `aef846da…`，Observer OFF，自然播完。量測只用凍結的 A `3d35d598…`／B `5636ff35…`，安裝後驗 SHA。
5. 每輪結束清理：`adb reverse` 清空、sentinel 刪除、P2P idle、focus `MainActivity`。失敗收據保留，不覆寫。

## 順序
0. 保全：把 `git diff` 存成 patch、未追蹤檔列成清單，放到 `%TEMP%/opencode/mirax/`；在本地新分支 commit 目前工作樹。不 push，也不用 reset／clean／checkout 丟棄任何東西。
1. PLY-015：被中斷的 fixer（`ses_dd9b56531ffeN468H4ckLFHDnv`）留下的 AC7/8/10 編輯，用 RED→GREEN 加上 controller 回歸驗證。不綠就只把這三個 AC 的改動還原到步驟 0 的快照。量測一律用凍結 APK，不重建 A/B。
2. 10 分鐘整合：B `5636ff35…` 在上述條件下連跑 ≥10 分鐘。必要條件：影片連續、沒有 `MiraxAudio queue overflow`、品質不退步。通過＝首輪效能交付成立，更新 `ply-prewarm-10min-20261129.md` 和 `ply-delivery-status-20261129.md`。若失敗形態和 300 秒停滯不同，先診斷，不擴大門檻。
3. DEVICE_ONLY 13 項（002 AC11、006 AC5、013/014/015/016/018 AC11-12、022 AC4-AC9）：依序操作，每項留 instrument／logcat／截圖收據。
4. Backlog（第二輪，以證據為準）：
   - 005：每筆輸入給唯一單調遞增的 `presentationTimeUs`，再對回 AU／來源 PTS（AC60 已允許「codec 相容時間戳」）。
   - 004/005 上限：先修 `pes_size_bytes` samples 為 0 的 trace 欄位，再從合格 A 推出上限，之後才能跑 B。
   - 019/020：各量一次實際流量／成本；無流量或成本不顯著，依 AC 本文記 not-applicable 並附證據，不實作。
   - 013：以 commit 後的工作樹當相容 AVC 基線。

## 規則
- 只有實際證據才勾 AC；N/A 只用在 AC 本文允許的情況，並附證據。不挑綠、不擴門檻，UNKNOWN 不等於 PASS。
- 偏離原文記錄到 head；不再向使用者確認已授權的操作。新權限、外部依賴、改變使用者可見行為時才停下來問。
- 每次階段轉換更新 head 的 `phase`／`next`／`blockers` 和計數。

## 完成條件
步驟 0-2 綠＝首輪結案。回報內容：交付內容、證據路徑、偏離、剩餘 backlog 計數。

## 決策（resume 前需使用者確認）
- D1 範圍：首輪結案優先（建議），或 254 AC 全清。
- D2 004 AC1／005 AC1：本輪沒有選中 004/005，依 kickoff-decisions §尚待條件觸發，這兩項的觸發條件未成立，記為 `not-triggered`，不改行為。
- D3 008 AC2：not-applicable（20261129 全輪 `reordered_count` 0）。
- D4 024 AC2：依 AC 本文「前提缺失時明列 blocked，不試參數」記 blocked＋證據，不算 No-go。
- D5 允許本地 commit（步驟 0），不 push。
