# 研究紀錄

現行有效的研究結論。目前的 Android 接收端程式在 `app/`，shell helper 在 `wfd-helper/`。

指筆正式路徑及現況驗證界線另見 [HIDC 現況規格](../spec/miracast-hid-input-as-built.md)。

| 文件 | 保留的判斷 |
|------|------------|
| [custom-format.md](custom-format.md) | `2176×1812` 怎麼寫進 Microsoft 自訂格式，Windows 要先查詢才選得到 |
| [daemon-privilege.md](daemon-privilege.md) | `setWfdInfo()` 要求特權呼叫端；Mirax 可經具備該權限的 shell 或 UID 0 執行，一般 APK 不會因側載而取得權限 |
| [0.1.0-function-retention.md](0.1.0-function-retention.md) | 三機驗收共用的 40 項原始行為、來源與逐項取證規則 |
| [device-owner-wifi-display.md](device-owner-wifi-display.md) | Device Owner 不能取得或轉授 `CONFIGURE_WIFI_DISPLAY` |
| [uibc-finger-checkpoint.md](uibc-finger-checkpoint.md) | 2026-10-18 單指檢查點：Vanilla 機上的 Windows 原生指事件，未涵蓋多指或筆 |
| [uibc-multitouch-investigation.md](uibc-multitouch-investigation.md) | 正式 type2 同 socket：run87 確認 Windows 十指，run86 確認筆及 UI 指筆共存；run82 找到 Cast 視窗遮擋。歷史負面保留，不保證每次重連或穩定 pointer ID |
| [uibc-pen-release-conclusion.md](uibc-pen-release-conclusion.md) | 最終筆分支整合、清理範圍、證據保留與使用者實體觸控筆體驗的驗收界線 |
| [uibc-current-apk-live-20261021.md](uibc-current-apk-live-20261021.md) | 修復後 APK 重新配對；Windows 原生 live 指筆共存與十指同時接觸，附原始證據及未驗範圍 |
| [hidc-handshake-audit.md](hidc-handshake-audit.md) | UIBC/HIDC 握手部分稽核；Report ID 3 觀察紀錄，非完整協定認證 |
| [ha1csqtm-critical-evidence.md](ha1csqtm-critical-evidence.md) | 2026-10-09 關鍵證據：~550 ms 突發 pacing 在來源端，RTCP 健康仍不升 ABR |
| [win11-source-burst-pacing.md](win11-source-burst-pacing.md) | Win11 來源約每秒 30 AU 突發後靜默 ~550 ms；與 High latency ~500 ms 對齊；sink pacing 只能換成穩定延遲 |
| [screen-pinning-feasibility.md](screen-pinning-feasibility.md) | 投放畫面釘選只改善部分系統干擾，頂部仍漏接觸，非完整解法 |
| [android-standby-rendering-feasibility.md](android-standby-rendering-feasibility.md) | 大待機 Android 渲染可行性：Canvas 優先、WebView 備選；感測器與全版驗收待定 |
| [playback-010.md](playback-010.md) | 播放改善 A–H 與 I 切片整合進 `0.0.13` 的來源、行為對照、JVM 收據與實機 UNKNOWN 界線 |
| [playback-bottleneck-20261218.md](playback-bottleneck-20261218.md) | 2026-12-18 FILF/HA1 投放瓶頸審計、M1–M7 交握與 buffer 證據；§7 記錄後續 sink 端 RTSP/啟動合規修正 |

更早的 Fold 5 / Samsung PoC 與已取代的探索見 [archive/README.md](../archive/README.md)。

現行設計以 [design.md](../design.md) 為準。研究裡若出現「下一步去改 Samsung 播放器」的句子，以 ADR 為準。
