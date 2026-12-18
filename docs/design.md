# 自製 Sink

一般 Android 14+（`minSdk = 34`）裝置作為 Windows 11 的 Miracast 第二螢幕。Windows 保持原廠：Win+K、原生 Miracast、延伸桌面，零 Windows 驅動或軟體。裝置自己完成發現、協商、解碼、顯示與輸入回傳。

決定見 [ADR 0001](adr/0001-standalone-sink.md)。詞彙以 [CONTEXT.md](CONTEXT.md) 為準。歷史 Fold 5 / Samsung PoC 紀錄見 [docs/archive/README.md](archive/README.md)。

## 特權機制

- `WifiP2pManager.setWfdInfo()` 需要 `CONFIGURE_WIFI_DISPLAY`。
- Android 14 的 AOSP 將此權限定義為 `signature|knownSigner`；額外受信憑證清單預設為空。`com.android.shell` 宣告此權限且使用平台憑證簽署，因此 shell UID 2000 可使用。平台 XML 為 CTS Wi-Fi 測試列出這項權限，但該列不是簽章權限的授予條件。見[權限原始碼](research/daemon-privilege.md)。
- 一般 Play 或 sideload 安裝的 APK 無法直接呼叫；提權路徑經 shell UID 2000 或 UID 0，無 GMS 需求、無 `UiAutomation` 參與。
- 產品優先使用已授權的 Shizuku（依啟動方式為 UID 2000 或 UID 0），其次為 root helper（UID 0），最後是手動 ADB helper（UID 2000）。未 root 裝置的偵錯路徑需要韌體授予 shell 此權限；Mirax 不以側載 APK 自己的 UID 廣播。
- Shizuku 授權請求政策（release 初始化後請求一次；debug 永不請求，改走 adb-shell Helper）與 debug 驗證指令邊界見 [ADR 0012](adr/0012-shizuku-request-policy.md)。

## 已定

- 畫面在裝置全螢幕呈現；完整保留、不裁切、不拉伸、同時鋪滿，要求 Windows 實際送出同比例的畫面。只改裝置排版無法讓 Windows 改送其他比例。
- 更新率先以 60 Hz 為目標。30 Hz 要先確認可接受，才算支援行為。
- P2P beacon 只宣告裝置是 Primary Sink、session、控制埠與吞吐。寬高不在 `WifiP2pWfdInfo` 裡，解析度在後續 RTSP 協商。
- RTSP 協商順序：`microsoft_custom_video_formats`（寬、高、更新率三個十六進位欄位）優先；opt-in 的 3:2 微軟擴充視訊格式（`microsoft_video_formats`，見 [ADR 0008](adr/0008-microsoft-video-formats-support.md)）為次級備援；再後為標準 CEA / VESA / HH。實際傳送模式仍由 Windows 選定。
- 觸控筆與一般觸控是兩種輸入。現行 type-2 UIBC/HIDC 在同一條 TCP socket 廣告十個單指 TLC 和一個 Pen TLC；座標用畫面矩形換算到協商後的影片像素。見 [HIDC 現況規格](spec/miracast-hid-input-as-built.md)。
- 可觸控還要求使用者在 Win+K 允許來自該裝置的輸入。未允許時畫面可以在，狀態是只顯示。
- 投放控制面板的除錯疊層開關只影響本次 App 執行，不持久化；懸浮球拖到垃圾桶立即中斷投放，不再要求二次確認。
- 防止手勢退出為選配偏好，預設關閉；生效條件與世代證明見 [ADR 0007](adr/0007-prevent-gesture-exit.md)，目前僅 Vanilla `HA1CSQTM` 範圍。

## 裝置要自己做的鏈

1. WFD / P2P beacon：廣告階段管理 Primary Sink 發現與 group 生命週期。
2. RTSP M1–M7：能力協商與活動連線建立。
3. RTP / H.264 接收與拆包，經 Android `MediaCodec` 解碼，畫到 `PictureActivity` 的全螢幕 surface。
4. 拆除與重連；活動連線結束時暫態歸零。
5. 指筆輸入：M3 廣告 HIDC，連上 source 的同一條 UIBC TCP，先送觸點與筆的 report descriptor，再送各自的接觸報告。

## 模組架構地圖

- `app/src/main/java/me/trinitrix/mirax/ui/home/`：`MainActivity` 生命週期殼 + `MainNavigationController`（頁面棧/drawer/轉場/焦點/insets）+ `StandbyHomeHost`（Big Standby/主題/媒體/時鐘/dashboard/失敗橫幅/凍結對話框）+ `SettingsPagesHost`（設定頁/drawer 選單/共用 widget）+ `ConnectionHistoryPageHost`（連線歷史頁）。
- `app/src/main/java/me/trinitrix/mirax/ui/projection/`：`PictureActivity` + viewport/input/router/panel/debug 控制器。
- `app/src/main/java/me/trinitrix/mirax/ui/standby/`：Big Standby host/主題/foreground/media/framing/runtime。
- `app/src/main/java/me/trinitrix/mirax/data/history/`：連線歷史持久化；`data/standby/`：Standby 主題/媒體 store。
- `app/src/main/java/me/trinitrix/mirax/session/`：`MiraxSession.handle/snapshot` 真相；`host/`：平台綁定；`wfd/`：接收路徑。
- [`gesture/`](../app/src/main/java/me/trinitrix/mirax/gesture/)：`PictureGestureProtection` 是 App 唯一的手勢保護入口，提供生命週期、產品狀態與控制項釋放結果。快捷鍵、入口量測、指標取消、等待遮罩與文案由 UI 持有。
  - [`gesture/internal/`](../app/src/main/java/me/trinitrix/mirax/gesture/internal/)：`PictureGestureProtectionGate` 判定准入、輸入世代與退場證明；`ProtectionCloseRequest` 管理同世代的控制項釋放請求；`GestureProtectionController` 協調啟用，由 `GestureStandby` 持有雙槽待機預暖，`GestureActivationState` 持有世代與同一個觀測源，`GestureLeaseRecovery` 負責 H 端租約、建窗與獨立清理派發。具名行程入口保持原位。
  - 傳輸層只有一份 `Bindings`：`AndroidGestureActivationBindings` 獨有 H 身分、preflight、排程與 root looper；Shizuku 缺席時它只向 `HelperGestureConnections` 取單一世代的 `Connection`（W 端 nonce/spawn/kill）。G 端共用單一 `ManagedSessionBinding`，但每個 Connection 仍各自持有 `ServiceConnection` 與 `Events`，unbind 精確對應。
- `wfd-helper/`：特權 WFD beacon / helper 入口（Shizuku user-service、root `app_process`、手動 ADB 三路共用）。
- `tools/pointer-probe/`：觀測 Windows 收到的 Win32 觸控與觸控筆事件，不負責發起投放。舊 `scripts/*.ps1` 已於 C4a 退役。
- `docs/spec/`：現行協定與行為規格；`docs/research/`：現行研究；`docs/archive/`：歷史紀錄。

> 套件層級對照表的精確更新由 `#93`（C2）在各步內同步擁有。
