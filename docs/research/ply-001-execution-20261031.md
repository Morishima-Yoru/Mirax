# PLY-001 執行紀錄：安全前景條件阻擋

日期：2026-10-31。狀態：BLOCKED，未完成診斷。從 15:23:44Z 開始，於 15:50:12Z 停止自動嘗試並確認清理；首個檢查點在 30 分鐘內。

## 結果

- 真實 Windows Cast 連線操作：0。Win+K 實際送出：0；裝置列 Connect：0；45 秒來源播放：0；合格 A：0。
- Android 的 Mirax Start broadcast 已實際啟動，截圖確認 Broadcasting。這只是接收端廣告，不算 Windows 投放連線。
- 沒有產品修補、build、安裝／卸載／清資料、Host19 或 runtime promotion；舊 Goal 仍 cancelled。

## 具體阻擋

最後一個直接原生來源視窗已確認 PID 16288、HWND 918422、原始啟動時間與本 run 指令列。AppActivate 回 true，但真實 foreground HWND 仍是 10355946，對應既有 OpenCode Chrome 視窗，不是實驗來源。
安全檢查因此在任何 Win+K／Connect 輸入之前拒絕。這證明前景交接未成立；不證明 Windows 投放、手機、Mirax 或網路本身故障，也不指認焦點拒絕的 OS 根因。沒有再換 activation 方法或擴建框架。

## 已確認身分與保全

- 只操作 HA1CSQTM；實際 vendor model Lenovo TB-8505F、Android 14/API34、目前 physical 800×1280／240dpi。不是依舊文件假定 Fold／舊 override。
- 套件 me.trinitrix.mirax 0.0.6/code5；installed APK SHA256 0c63875dc5ad5094127e5fe77dc7035f16f797ee4c2cf1f6a12ce377744141d8，已 pull 保全。同已知 Android debug signer：47d8a7bfbd70bcb4a85a086ab2be85a7386672868247375fd57ce23d2d2f0de1。
- 現裝 APK 不同於舊 A／工作樹 app-debug 101a86b0…；精確對應 source commit 未證明，未冒稱工作樹版本。此差異也是後續基線的限制。
- CE 的 files/shared_prefs 已 tar 保存。DE 目前列出 cache/code_cache；未修改 DE。沒有清除資料或還原舊設定。
- 現有 prefs preferred=800×1280@60、auto_wm_size_on_connect=true、touch=true、名稱 Mirax-HA1-Only。Windows 現有主螢幕 2560×1080；沒有更動拓樸或解析度。未到 M3/M4，實際串流 mode、codec component、SPS 皆 not-reached。
- 凍結完整素材為 1920×1200@60、45 秒、137606957 bytes，SHA256 aef846dadb9166147b75e4ad66206c98b23f61cd7789bc111ecc53c47649c9ee；已核對，未替換或簡化，沒有實際播放。

## 全部準備失敗保留

1. 新 one-shot 原生操作腳本建檔的換行／跳脫 SyntaxError，沒有啟動 Cast；原檔與輸出保留。
2. Chrome launcher exit0 後交接到 own private-profile PID4104，初版錯把 launcher 結束當 browser 結束。後續具體核對 parent／指令列／視窗後接手同一自有來源，媒體 ready gate 未過；沒有 Cast，結果檔 exclusive-create 拒絕也保留。此為工具失敗，不是產品 RED。
3. native-window01：WPF 自有視窗就緒，但前景檢查拒絕；chordSent=false／connectInvoked=false。其 result.attempt=true 只表示呼叫 helper，不能拿來計真實投放次數。
4. native-window02：改在來源 UI process 內做原生操作，並核對真實 foreground，不再只看 AppActivate 回傳；仍是 OpenCode 前景，沒有送鍵。直接原生退路同樣拒絕，停止自動重試。

## 歸屬表

| 階段 | 事實／界線 |
|---|---|
| source | 凍結素材存在且 hash 正確；來源準備曾建立自有視窗，45 秒未播放 |
| wire | not-reached；沒有投放連線或 RTP 證據 |
| receiver | 廣告開始／停止有 UI 證據；未進 PictureActivity 接收串流 |
| feed | not-reached |
| output | not-reached |
| render | not-reached；截圖僅 UI，沒有影片層畫質通過 |
| unknown | 播放瓶頸與效能仍未知；明確阻擋位於原生投放前的前景所有權檢查 |

## 清理與下一步

來源 PowerShell 都 exit0／reaped；本 run exact Chrome profile remaining=0。廣告恢復 OFF；reverse 前後相同，沒有建立 sentinel／reverse。只刪本次兩個 uia dump；原 APK、設定與歷程保留。未對 OpenCode 或其他視窗送輸入。

需要人工前景交接：請使用者從 Windows 原生投放選取 Mirax-HA1-Only，或明確完成自有來源視窗的前景交接後，再進行有界診斷。不把人工前提改成另一輪工具修補；目前本單保持 blocked，不宣稱完成。

完整原始證據：C:/Users/User/AppData/Local/Temp/opencode/mirax/ply-001-20261031T1524-eb5e4557。關鍵檔案 native-window02/native-cast.json、native-window02/result.json、owned-source-cleanup.json、installed-signature.txt、prefs-before.xml／prefs-after.xml、device-before.png／device-broadcast.png／device-after.png。

## 後續診斷（2026-11-01）

本頁前次 blocked 與原始失敗保留。新授權下 parent 已自行完成原生連線及來源完整45秒診斷；影片層仍未驗證、A0，並記錄工具時限偏離。見 [後續診斷結案](ply-001-diagnosis-20261101.md)。
