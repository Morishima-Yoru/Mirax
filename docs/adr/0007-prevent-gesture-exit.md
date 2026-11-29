# ADR 0007: 選擇性防止系統手勢退出投放

狀態：提議（Vanilla `HA1CSQTM` 核心驗收已 GREEN）。保護窗、`Active`、3500 ms 故障回收、Mock 四邊（6 組全守住）及真實 Miracast 四邊＋面板收合首觸（`verify05`：Android 7/7 守住、Windows VHF HID `12 DOWN / 306 MOVE / 12 UP` 1:1 零漏送）均已在實機 Vanilla 通過。

## 背景

全螢幕操作 Windows 時，邊緣滑動易觸發 Android 系統手勢而中斷或退出。[ADR 0006](0006-projection-control-entry.md) 預設不攔截逃生路徑。本 ADR 是使用者明確啟用時唯一的例外機制。

## 決定

- **範圍**：僅現行 Vanilla `HA1CSQTM`（Android 14；專案 `minSdk = 34`）。四邊同批驗收，只通過一邊不算交付。本 ADR 不對其他平台宣稱支援。
- **開關**：沿用 Advanced 的持久偏好、Session、snapshot、export 與 reload，預設關閉，與 Windows 觸控開關獨立。偏好開啟不等於保護生效；介面區分 `Starting`、`Active`、`Paused` 與附原因的 `Unavailable`。只有本次保護的輸入與使用者選定的入口皆已就緒，才能顯示 `Active`。不可用時維持 ADR 0006 的行為，不自行更換入口。
- **保護窗**：由使用者授權的 Shizuku（shell UID 2000）協助建立獨立高層保護窗，跟隨 Mirax 的前景投放畫面；Mirax 維持一般 App UID。不以普通投放窗或螢幕釘選替代：[Vanilla 釘選實驗](../research/screen-pinning-feasibility.md)即使保持前景，仍漏了第二次頂邊 `DOWN`。上、下邊由保護窗處理，左、右邊沿用 ADR 0006 的返回手勢排除。
- **四邊驗收**：在影像貼齊實體邊緣、可觸控的真實投放中，四邊各驗首次滑動與快速重複滑動（兩次間隔 ≤1800 ms），底邊另驗 ≥1500 ms 的長拖。角落起手的斜滑併入既有四邊案例，不另設四角測試。每一筆都核對整片手機畫面及 Windows 端事件：系統狀態列、通知欄、導覽列或側邊返回提示在任何邊都不得閃現，也不得觸發 Home、多工或返回；Windows 必須收到對應的完整 `DOWN → MOVE → UP`。任一筆不符，整組不通過。
- **等比留白**：整片實體面板仍受保護。從 Windows 畫面外的留白按下，整筆不送往 Windows，即使滑入畫面也不補送；按在 Mirax 控制項仍歸本機。畫面內的觸控沿用 `PictureContactState`、既有座標映射與 `UibcTouchChannel`。不設人工死區、不縮小顯示區、不吞 `ACTION_CANCEL`，不偽造或重播接觸。
- **控制與退出**：保留選定的把手或長按音量鍵，以及無障礙與鍵盤入口。返回只關閉面板或離開二級頁；結束連線必須確認。開啟面板或對話框前，先結束 Windows 接觸，並確認本次保護已釋放輸入；無法確認則不開啟。收合時可以顯示等待畫面；本次保護輸入與選定入口就緒後，才顯示可操作的 Windows 畫面。從畫面恢復的第一筆新觸控起就受保護，不復活仍按著的舊接觸。失去前景、鎖屏或結束 Activity 時釋放保護。
- **收合快速恢復（雙槽未武裝待機預暖）**：在維持每次啟動各自使用一次性行程 PID、退場必終止自毀及 3500 ms 故障釋放的前提下，當保護進入 `Active` 且另一槽前次受管代理行程死亡已證實後，允許於背景預先綁定一組完全未武裝（unarmed）的次世代待機行程（受管代理以兩個固定專屬行程槽交替，監看服務以獨立 tag 與行程後綴交替）。未武裝待機期間不得呼叫 `arm()` 或 `openSession()`，不得持有喚醒鎖、不得設監看逾時、不得套用狀態列停用、不得建立視窗或 `IWindowSession`。展開投放控制面板仍徹底釋放並終止現行世代行程（狀態列停用歸零）；收合時優先接手待機組，目標在 Vanilla `HA1CSQTM` 將收合 `Starting → Active` 壓縮至 `≤ 500 ms`（正常停留與短時間秒關皆適用；預暖未就緒時無縫銜接進行中綁定或自動退回冷啟）。待機組閒置異常不得中斷現行 `Active` 保護；離開前景、鎖屏、關閉偏好或結束活動連線時須立即解除並終止待機行程，不得於背景常駐。首次進入投放畫面的冷啟時間不列入本次壓縮目標。
- **故障釋放**：Mirax 主執行緒卡住時，實際持有者須在 3500 ms 內釋放本次保護資源，讓使用者恢復 PGE 關閉時的操作。若能實測證明 Android 已按時釋放，即可通過，不要求 Mirax 另建備援。等待逾時或視窗消失，單獨都不能證明資源已回收。
- **邊界**：不使用 root、OEM 私有控制介面、原始輸入擷取或 UiAutomation；不停止 SystemUI、不修改永久系統政策、不向 App UID 委派特權。建窗前辨認 Android 內部控制資料的發送方不列為功能或驗收條件，也不指定私有 `session` 或反射數量。實際授權、輸入與資源歸屬仍須核對。

## 後果與現況

- Vanilla 通過四邊、面板收合恢復、確認退出與故障回收，本 ADR 驗收即可結案。AC01–AC12 屬於另一張 API34 虛擬機身分驗證工單，全程關閉 PGE，不是 Vanilla 的完成條件。既有失敗紀錄及測試時限不變，一次性授權不延展。
- 實機 Vanilla（`0.0.8-pge.1`，versionCode 7，APK `1cae5582…ec7bb7`）：離線 JVM 655/655（含 `StatusBarDisableLeaseTest` 6/6）與開窗前停用獨立源審通過；實機 16/16 測試通過（含 `Capability` 5/5、3500 ms 主執行緒卡住回收 `inodeCount=0`/`terminal_bound met=true`/`releasedEarly=false`、`ActiveProduct` 3/3 重准入與確認退出、`CloseActivity` 6/6、`Settings` 2/2）。真實 Miracast 隔離驗證 `verify05`（橫向 `1280×800@60`，Windows 11 Cast 勾選允許輸入，`MultiTouchProbe --edge-capture` SHA-256 `DB523041…`）7/7 通過：四邊重複滑動（間隔 `353–362 ms`）、底邊長拖（Android `1712 ms` / Windows `1716 ms`）、兩對角斜滑與面板開關（`0x0/0x0` → `starting→active` `2496 ms`、`epoch 11→12`）後首觸皆零 `ACTION_CANCEL`、零系統列／導覽條／返回箭頭閃現，Windows 真實 VHF 裝置（`HID_DEVICE_SYSTEM_VHF&Col01..Col0A`）透過 `WM_INPUT` 1:1 收齊全部 `12 DOWN / 306 MOVE / 12 UP`（頂邊 3 筆併獲 `WM_POINTER` `up-confirmed`；底／左／右／角邊框像素之 `WM_POINTERDOWN` 依 Windows 11 Shell 規格由系統保留，probe 在 `DisableTouchWhenFullscreen` 下全程 `fgHeld=True` 並收到對應 OS pointer ID）。誠實限制：採 `adb input` 非實體手指、橫向 `1280×800` 單螢幕同步模式、單機單次連線；直向 `PROPORTIONAL` 留白起手零送發於 `run03` 驗證於 Android 端（`writeContacts=0`），未在 Cast 輸入開啟下於直向重測 Windows 端。
- 本次保護已終止後，排隊的觸控或懸停事件仍可能誤送；這項應用內修正已通過來源審查，JVM 測試 642/642 通過。這不證明 Vanilla 保護窗已生效或 Windows 收到了觸控。
