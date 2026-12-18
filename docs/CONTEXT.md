# 第二螢幕

手機作為 Windows 的 Miracast 第二螢幕。這份詞彙只記這個情境裡的說法。

## Language

**畫面**:
使用者看見的那幅 Windows 桌面矩形。位置以它的左上為原點，向右、向下沿着使用者看見的邊；寬沿着看見的橫邊，高沿着豎邊。畫面在面板上轉向時，軸跟着畫面。
_Avoid_: 面板, 黑邊, 控制項

**控制項**:
疊在畫面上、屬於手機的操作區。在其上按下的接觸歸手機。蓋住畫面上某個接觸的瞬間，該接觸結束。
_Avoid_: 畫面

**投放控制面板**:
播放中以 Advanced 選取的入口叫出的暫時控制項：預設點擊可拖移、吸附左右邊緣的半透明把手，也可改為長按任一音量鍵；兩者只啟用所選的一種，與離開投放後的懸浮球設定分開。把手只是收合入口，點擊後仍展開完整面板。面板包含目前連線的摘要與投放中可調整的操作，不屬於 Android 狀態列或通知。返回只關閉面板或離開二級頁，不開啟面板或結束連線。詳見 [ADR 0006](adr/0006-projection-control-entry.md)。
_Avoid_: 狀態欄, 底部把手

**連線摘要**:
投放控制面板上供使用者辨識目前來源與畫面狀態的簡短資訊；串流效能數值屬於除錯疊層，不屬於連線摘要。
_Avoid_: 除錯資訊, 串流統計

**來源裝置**:
將 Windows 畫面投放到這台手機的電腦，與接收畫面的手機不同。連線摘要顯示其裝置名稱；名稱取不到時顯示「來源名稱未知」，不以 IP 位址假稱裝置名稱。
_Avoid_: 接收端, Mirax 裝置, 來源 IP

**鎖定轉向**:
投放期間固定接收端當下的橫向或直向；同一方向內可由感測器轉動 180 度。解除後接收端重新跟隨裝置轉向，非投放期間不影響 App 的系統轉向行為。
_Avoid_: 鎖定來源畫面, 鎖定 Windows 方向

**一般觸控**:
在可觸控的畫面裡按下、歸 Windows 的接觸。面板報上來的指尖、指節與手掌都可成為接觸，不另做手掌排除；每一個只有按下、移動、放開，正式輸入最多同時十個。第十一個及其後的按下不轉給 Windows；即使稍後有槽位空出，也必須先放開、重新按下才可進入。捏合與捲動不是另外的輸入。畫面內接觸不作為手機面板入口；投放時申請返回手勢排除；未啟用或未生效防止手勢退出時，系統仍保留 Home／多工等必要操作。
_Avoid_: 基本觸摸, 觸控回傳, 手勢, 手掌排除, 觸控筆

**接觸結束**:
滑出畫面、滑上控制項或控制項蓋住該點，使該接觸不再是一般觸控；畫面矩形改變或進入只顯示，則尚未結束的全部結束。結束後仍按着也不恢復，必須先放開，再在可觸控的畫面裡按下。
_Avoid_: 暫停, 追溯

**可觸控**:
觸控通道開着、且使用者允許輸入的狀態。此狀態下，在畫面裡的新按下成為 Windows 的輸入。
_Avoid_: 只顯示

**觸控開關**:
使用者是否允許手機把手指與觸控筆輸入送往 Windows 的持久偏好，可在投放中切換。接收端宣告支援輸入，不代表手機開關已開啟，也不取代 Windows 的輸入許可。
_Avoid_: UIBC 通道狀態, 可觸控

**防止手勢退出**:
使用者希望在投放中阻擋系統手勢（如 Home、多工、邊緣返回）接管畫面的持久偏好，預設關閉。偏好開啟不等於保護生效；只有在投放處於前景、環境具備受驗證特權能力且所選控制項入口均可達時，保護才實際生效。狀態須區分偏好開啟、啟動中、生效、暫停與附原因的不可用，不能由偏好開啟或保護根已附加直接推定生效。未具備能力或入口不可達時不進入保護；展開控制面板、離開前景、鎖屏或發生異常故障時自動暫停或釋放保護並恢復系統手勢。在保護實際生效期間，退出投放透過投放控制面板。此偏好獨立於觸控開關。詳見 [ADR 0007](adr/0007-prevent-gesture-exit.md)。

面板或確認對話框只能在 Windows 接觸已結束、且同一保護世代的根輸入已證實結束後開啟。無法證實、取消或等待逾時時，清除本次等待但不開啟控制項；不能用另一世代的狀態或單純終止通知替代證明。這個控制項可開啟的證明不等於客戶端 FD 與渲染器均已回收。
_Avoid_: 鎖定手勢, 系統鎖定, Kiosk模式

**只顯示**:
沒有觸控通道、使用者未允許輸入、或通道在連線中途關掉。畫面仍在；進入此狀態時尚未結束的一般觸控全部結束，手機也不拿這些接觸操作自己。
_Avoid_: 斷線, 黑屏, 可觸控

**觸控筆**:
與手指分開識別的筆輸入。專案中文一律稱「觸控筆」，英文敘述用 stylus；平台與協定識別碼保留原名。
_Avoid_: 品牌筆名

**背景取景**:
自訂待機背景媒體（圖片、影片或 GIF）在面板上呈現的可見區域、位置平移與放大倍率。僅決定背景媒體當下顯示的視窗範圍，不同於影片時間軸的起訖剪輯（Trimming），亦不屬於投放畫面的縮放。
_Avoid_: 裁切, 影片剪輯, 畫面縮放

**連線建立失敗 (FAILED)**:
投放開始播放前，連線建立或協商因錯誤或逾時而未能完成。不同於使用者主動取消、正常結束、接收不可用及 Wi-Fi 關閉；不包含已開始投放後的串流或解碼錯誤。
_Avoid_: 播放失敗, 解碼異常, 接收不可用, 供給凍結

## 縮放

**縮放**:
畫面在面板上的擺法。四種：等比、鋪滿、拉伸、原寸。
_Avoid_: Full, Scratch, scale mode

**等比**:
畫面整個看得見，比例不變，置中。面板上畫面以外的區域不屬於畫面。
_Avoid_: 適應, 黑邊, fit, contain

**鋪滿**:
畫面蓋滿面板，比例不變，中心對齊；超出面板的部分不顯示。
_Avoid_: Full, 裁切, 裁滿, fill, cover

**拉伸**:
畫面四邊貼齊面板，比例不保留。
_Avoid_: Scratch, stretch

**原寸**:
畫面的一個像素對面板的一個像素，不縮放，置中對齊。畫面大於面板時，超出部分從兩側裁切。
_Avoid_: 1:1, 原始大小, 點對點

## 架構與連線

**微軟擴充視訊格式**:
[MS-WFDPE §2.7.1.2] 定義的 21 組 3:2 畫面解析度點陣圖。在 Mirax 中作為次級高解析度相容備援格式，由獨立領域物件管理；目前靜態界線內有 15 組，使用者可於影像設定選配，預設不勾選。同一協商請求中有效選擇的解讀順位次於自訂格式；實際傳送模式仍由 Windows 選定。
_Avoid_: 自訂格式, 4K擴充, wfdx

**視口**:
面板中實際呈現畫面的有效可見矩形區域，依當前縮放決定邊界。落在視口之外或被控制項覆蓋的面板區域均不屬畫面。
_Avoid_: 畫布, 顯示層, ViewportContainer

**活動連線**:
從 Wi-Fi Direct 群組建立（P2P group-up）直到播放結束或中斷期間的暫態實例。其所屬狀態（協商模式、日誌暫存、控制面板展開狀態）在連線結束時徹底歸零。
_Avoid_: Session實例, 永久連線

**活動連線階段**:
活動連線內部的生命週期階段。五種：無、協商中、供給凍結、播放中、已結束。
_Avoid_: SessionPhase, 階段狀態
英文代碼術語：`ConnectionPhase { NONE, NEGOTIATING, OFFER_FROZEN, PLAYING, ENDED }`

**廣告階段**:
WFD 廣告與信標監聽的內部生命週期階段。四種：閒置、廣告中、信標監聽中、被拒絕。
_Avoid_: AdvertisingState, 廣告狀態
英文代碼術語：`AdvertisingPhase { IDLE, ADVERTISING, BEACON_LISTENING, DENIED }`

**連線歷程**:
一次完整連線嘗試的固定快照紀錄，包含來源主機、連線起訖時間、成功與否、協商參數與診斷日誌，最多保留 500 筆，持久化儲存（DataStore），重啟不遺失。內部支援 `ClearConnectionHistory`，目前進階設定沒有清除入口。
_Avoid_: 歷史記錄, LogBuffer

## E2E 測試與驗證

**端到端測試 (E2E Test)**:
Mirax 的自動化測試分兩層：Synthetic E2E 以可控制的合成來源驗證接收端，Windows E2E 以真實 Windows 11 來源驗證跨裝置投放。某一層通過，不能推定另一層通過。
_Avoid_: 單元測試, 局部測試

**UI 階層傾印 (UiAutomator Dump)**:
透過 `adb shell "uiautomator dump /sdcard/dump.xml"` 取得手機當前畫面節點樹 XML，作為視圖節點（如 `DebugOverlayView`）是否存在與可見的客觀真實依據（Ground Truth）。
_Avoid_: 純日誌推定, 盲測

**合成投射源 (Synthetic E2E Source)**:
提供可重現的協商與串流輸入，驗證 Android 端的工作階段、解碼與投射畫面；不驗證真實 Windows 或 Wi-Fi Direct 互通。
_Avoid_: 真實 Win+K 投射, 桌面點擊自動化

**真實來源端到端測試 (Windows E2E)**:
由測試設施從真實 Windows 11 來源裝置向指定的 Mirax 發起投放，核對 Miracast 協商與手機上實際呈現的延伸桌面圖樣，並保留可離線重判功能結果的原始觀測。
_Avoid_: 合成來源, 人工操作清單

**投放觸控測試**:
由 ADB 在接收端模擬手指或觸控筆輸入。真實來源案例分別核對 Windows 收到的原生事件，以及手機上與該事件對應的圖樣回應。
_Avoid_: 直接在 Windows 端產生受測輸入

**接收端除錯配置 (Debug Test Configuration)**:
僅供測試設施設定接收端前置條件，release 不開放。#138 要求保留 Windows 端的紀錄，只讓接收端無法沿用指定來源的配對；目前尚無這項單一來源控制，不能以清除所有配對代替。設定前置條件不代表已驗證配對、重連或投放成功。
_Avoid_: 使用者偏好, 清除 Windows 配對

**PR 前 APK 試玩 (HITL)**:
單元測試與自動端到端測試結束後、向 `main` 開 PR 前，從同一候選版本編出 APK 交由維護者按日常情境自由使用，找出既有案例沒涵蓋的使用問題。試玩不代跑或簽核自動測項。
_Avoid_: Windows E2E, 人工逐項驗收

**除錯疊層 (Debug Overlay)**:
位於 `PictureActivity` 右上角半透明疊層（`DebugOverlayView`），經由節點可見性與非空 bounds 驗證。由 500ms 週期性 Handler 定時觸發 `updateDebugOverlay()`，繪製串流數據（Decoder/Input/Output/Frames/Bitrate）與即時折線圖（FPS, Latency, Bandwidth）。
_Avoid_: 浮動按鈕, 吐司訊息

**視覺真值核對 (Visual Ground Truth)**:
用 Android 裝置的螢幕擷圖與人工檢視或 OCR，核對實際繪出的除錯疊層及文字（如 `DEBUG OVERLAY`、`REAL-TIME PLOTS`）。日誌與 UI 節點不能證明畫面像素正確，不以單一裝置的固定座標做斷言。
_Avoid_: 無視覺驗證


## Product Homes & State Vocabulary (Added 2026-10-31)

**Big Standby**:
The animated, full-window ambient standby homepage for Mirax, designed for always-on second-screen presence. Features slow ambient motion, clock, status, and formal theme visuals (山霧 · 流動地景 / Landscape, 微粒 · 黑白場域 / Matter, 硬線 · MIRAX 形構 / Hardline).
_Avoid_: Simple view, static standby, legacy dashboard, 主題 A, 主題 C, 主題 D

**山霧 · 流動地景 (Landscape)**:
Full-window ambient theme featuring layered mountain silhouettes, drifting mist, dynamic celestial illumination (sun and moon), and daytime-responsive atmospheric brightness.
_Avoid_: 主題 A, Theme A, 山霧主題

**微粒 · 黑白場域 (Matter)**:
Full-window ambient theme featuring monochrome particle dispersion and aggregation fields, dynamic typographic status presentation, and subtle spatial coordinate depth.
_Avoid_: 主題 C, Theme C, 微粒主題

**硬線 · MIRAX 形構 (Hardline)**:
Full-window ambient theme pairing angular MIRAX geometry with moving linework and a horizontal status band.
_Avoid_: 主題 D, Theme D, 硬線主題, 硬線 · 斜切指令流

**Legacy Dashboard**:
The original native dashboard view of Mirax, preserved and maintained alongside Big Standby. The browser prototype's "simple view" is a minimal web illustration for comparison, not an implemented reproduction of this native dashboard.
_Avoid_: Deprecated home, web simple-view, abandoned dashboard

**Receiver Unavailability**:
When disconnected and no privileged WFD owner is available, the dashboard shows `ScreenPhase.FROZEN`. Broadcast cannot start, but Big Standby keeps rendering. A beacon failure (`AdvertisingPhase.DENIED`) with an eligible owner returns the idle dashboard to `READY`. Neither state means listen startup (`ARMING`) or a frozen connection offer (`ConnectionPhase.OFFER_FROZEN`).
_Avoid_: Connection offer frozen, OFFER_FROZEN, frozen screen, frozen animation

**Connection Offer Frozen**:
Internal state during active RTSP connection negotiation where a session offer parameter set is temporarily held unchanged (ConnectionPhase.OFFER_FROZEN).
_Avoid_: Receiver unavailable, FROZEN, service disabled
