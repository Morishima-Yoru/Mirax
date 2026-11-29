# PLY-001：原生投放診斷結案，影片層仍未驗證

日期：2026-11-01（UTC+08:00）。精確時間以下均用 2026-10-31 UTC；Android 原始日誌保留 11-01 的本地時間。

## 結論

**本單以診斷結案，不是播放驗收成功。** Parent 已自行完成唯一 HA1CSQTM 的真正原生 Connect；P2P、RTSP、M4、PictureActivity 與 decoder 啟動都有同次證據，沒有要求使用者手動接管。

同一條原生連線上，完整凍結 45 秒素材已在自有來源視窗播放到自然 MediaEnded。但接收端 15／30／45 秒截圖皆為黑色，該份日誌的 decoder in/out 計數沒有增加。**不能宣稱影片已在投放輸出可見、面板黑屏已被證實，或畫質／動態通過。** 來源視窗是否位於真正投放輸出、擷取限制及 source／wire／receiver ingress 尚未分開；首要歸屬為 **unknown（decoder 可觀察進度之前）**。

合格 A=0，沒有產品修補或播放效能收益。影片層驗收仍 blocked；診斷完成不會讓它自動通過。

## 證據與身分

E = `C:/Users/User/AppData/Local/Temp/opencode/mirax/ply-001-autonomous-2026-10-31T160125055Z-68f467`。

| 證據 | 相對 E 的檔案 |
|---|---|
| 當次裝置／APK／簽章／資料 | `device-identity-before.txt`、`installed-before.apk`、`signature-before.txt`、`ce-before.tar`、`de-before.tar` |
| 唯一實際 Connect | `native-contrast01/native-cast.json`、同子目錄的 `source-ready.json`、`app-logcat.stdout.raw` |
| 真正協商與 codec | `app-post-logcat.txt`、`mode-evidence.txt` |
| 同一連線的完整素材生命週期 | `play-existing45/continuation-reason.json`、`foreground.json`、`media-opened.txt`、`play-started.txt`、`media-ended.txt`（均在同子目錄） |
| 播放階段日誌／截圖 | `play-existing45/app-logcat.stdout.raw`、`device-0.png`／`device-15000.png`／`device-30000.png`／`device-45000.png`（均在同子目錄） |
| 歸納與清理 assert | `diagnosis-summary.json`、`windows-cleanup-final.json`、`native-terminal.json`、`final-audit.json` |

- 只操作 HA1CSQTM；vendor model Lenovo TB-8505F、Android 14/API34。
- 安裝 APK 前後 SHA256 均為 `0c63875dc5ad5094127e5fe77dc7035f16f797ee4c2cf1f6a12ce377744141d8`；signer SHA256 `47d8a7bfbd70bcb4a85a086ab2be85a7386672868247375fd57ce23d2d2f0de1`。精確 source commit 仍 unknown，沒有冒稱等同工作樹。
- 素材為 1920×1200@60、完整 45 秒、137606957 bytes，SHA256 `aef846dadb9166147b75e4ad66206c98b23f61cd7789bc111ecc53c47649c9ee`。沒有替換、降低品質或簡化素材。
- 素材階段來源 PID `16484`、HWND `2229620`；已核對 actual foreground 相等。沒有獨立確認 projected-display placement 或實際來源 pacing。

## 實際操作與旗標校正

1. 原生視窗啟用曾被拒絕。後來沿用 repo 既有的有限 AttachThreadInput 啟用方式，只啟用已核對的自有 HWND；任何鍵盤輸入前先解除 attachment 並核對真實 foreground。原先「舊 WPF HWND 不等於 MainWindowHandle」的假說已被保存證據否定，沒有把它當根因。
2. Cast 的 UIA 子樹為空，不等於裝置不存在。Parent 在原生截圖確認唯一 `Mirax-HA1-Only`，並以兩份新截圖核對同一名稱字形、沒有額外字形及 owner／foreground／矩形後點選。全 run 共 Win+K 4 次、實際 Connect 1 次；素材階段沒有再次 Connect，也沒有對 OpenCode 或其他裝置送輸入。
3. `16:30:26.612` P2P group up；`16:30:26.697` RTSP connected，來源 `192.168.137.1:7236`。`16:30:35.271` 收到 M4；`16:30:37.253` decoder started。
4. 最初 watcher 在啟動附近提前結束，留下 `connected=false`；後續同 run 的 activity dump 與原生日誌確認 PictureActivity 已到達。這不是連線失敗，也沒有因此再發起 Connect。
5. `16:36:15.9260772` Play 請求；`16:36:18.6298518` MediaOpened，1920×1200、duration=45；`16:37:02.5507557` 自然 MediaEnded，沒有 MediaFailed。
6. 原 `played45=false` 是在自然結束前取值，原結果保留。自然結束檔與其後 `16:37:05.995` 的 host-side teardown XML receipt 證明完整來源素材已結束，沒有只憑 exit0 冒稱播放完成。

**執行偏離：** 30 分鐘內已有具體安全阻擋與真正原生 Cast 入口，但工具處理超過原先一輪／30 分鐘預算，並有多次建檔、等待及擷取失敗。這一項不記為遵守預算，沒有事後延長契約來掩蓋。已保存的 raw 輸出、失敗腳本及本對話工具錯誤保留；前次 [安全阻擋紀錄](ply-001-execution-20261031.md) 仍為歷史，不改寫為成功。

## Mode、component 與影片層

| 項目 | 證據與限制 |
|---|---|
| M4 wire | `wfd2_video_formats: 00 01 04 0040 000000000000 000020000000 000000000000 00 0000 0000 00 00` |
| 接收端設定 | 日誌為 `1920x1200@60`；這是模式／設定標籤，不是有效影片或面板每秒 60 幀的量測 |
| component | `OMX.MTK.VIDEO.DECODER.AVC`；另記 `lowLatency=vendor priority=realtime`。沒有另查硬體加速 API 屬性，也沒有改選型 |
| 早期 offer | 曾列 interactive preferred `800×1280@30`；不能由此或工作樹靜態候選直接斷言本次實選 30Hz |
| SPS／VUI | 無獨立保全的解析證據，unknown；不補造 frame rate 或 level |
| 影片層觀察 | ADB screencap 15／30／45 秒皆為黑色，只證明這些擷取沒有可見影片。不能排除擷取限制，亦未證明來源視窗位於被投放的 display |

## 六段歸屬

| 階段 | 同次事實與結論界線 |
|---|---|
| source | 凍結素材在已確認自有 HWND／foreground 自然播完；projected-display placement／實際 pacing 未驗證。不能宣稱素材已出現在投放輸出，也不能斷言 source 沒送 |
| wire | P2P／RTSP／M4 成立；播放階段仍有來源位址相符的 RTP gap 日誌及 `au_since=0`。沒有完整 packet trace，不能由接收間隔分離 source 與 wire |
| receiver | 接收活動及 codec 真正啟動；有效 video AU 到 decoder 之前沒有獨立拆開。不能將黑色截圖直接歸咎手機、網路或 TS/PES |
| feed | 整份有界日誌 60 筆 stats，`in=15334` 不變、`pending=0`、`awaitIdr=false`；沒有看到 decoder input 計數推進或 pending backlog，不支持直接選 queue 滿載修補 |
| output | 同 60 筆的 `out=15334` 不變，`fps=0`、`bitrate_kbps=0`。這些不是物理掉幀或面板 FPS，也沒有證明 decoder 太慢 |
| render | 截圖為黑，未驗證移動的真實影片層；視覺驗收 blocked，物理呈現／面板掉幀／跨端延遲 N/A |
| unknown | source placement／capture／wire／receiver ingress 未分開；首要歸屬 unknown，不能選定 App 效能修補或宣稱收益 |

stats 原始裝置時間為 `11-01 00:36:03.897` 至 `00:37:02.933`。60 筆是整份日誌樣本數，不是宣稱 45 秒內有 60 個獨立試驗；沒有精密跨端對齊或統計顯著性主張。

## 保全與清理

- CE／DE 已保存；沒有安裝、卸載或清資料。UI End connection 控制未找到後，以有界的「只停止自有 Mirax 程序」結束連線，再啟動 MainActivity；沒有將它包裝為正常 TEARDOWN 通過。
- 恢復本輪 fresh 開始時的 advertising=true；重要設定全部相同，Android physical 800×1280／240dpi，無新增 override。reverse 不變，沒有建立 trace sentinel。
- 自有 Windows 來源程序 remaining=0，已確認手機 peer 的 established RTSP=0。Windows screen 幾何前後均為原本單一 2560×1080 primary；沒有手動修改拓樸、設定或驅動。
- 對本次 Cast HWND 的 close 已送出，後續 foreground 不再是 Cast。持續存在的 ShellHost HWND／WS_VISIBLE 不當成仍投放的證明；冗餘 foreground cleanup 被拒絕後沒有把 Escape 送入 OpenCode，也沒有終止系統 host。
- 只刪本次自有暫存 UI dump。舊 APK、原始失敗、繼承修改保留；沒有 GitHub 發布、push、產品 commit 或新必備依賴。

## 驗收與下一步界線

PLY-001 的真正原生嘗試、完整來源素材生命週期、mode／component／unknown SPS、影片層觀察限制、六段歸屬、安全保全與清理已有記錄。最初安全前提不足的舊 run 仍保留 blocked；這次不是把舊 blocked 或 watcher 假陰性改稱產品成功。

合格基線／兩個 A／A-B-B-A／收益／畫質不退步／音訊／觸控／S Pen／長測：本診斷單 not-applicable 或 not-verified，沒有冒領完成。工具時限偏離已另列，不宣稱所有執行約束通過。

**下一個最小動作（本單不再執行）：** 只讀確認 Windows 現有 projected display 與來源 HWND bounds；必要時只移動自有來源視窗，不改拓樸。先證明素材與接收端真實影片層對得上，再以最小觀察分離 source／wire／receiver ingress。尚不能據本單選定 PLY-004／005，也不因設定標籤為 60 就跳過實際模式及影片層准入。
