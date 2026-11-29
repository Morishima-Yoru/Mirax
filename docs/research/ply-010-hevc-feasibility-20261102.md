# PLY-010：HEVC 原生投放可行性準備

日期：2026-11-02。設計決策 **Conditional-go，僅限未來有界候選**；目前互通為 **blocked／inconclusive**，不是 Go、No-go 或工單結案。使用者已收回實機權限，本輪只讀既有封存、原碼與官方文件；沒有新增測試、建置、裝置操作、原型或廣告修改。

## 1. 真實環境矩陣

E = `C:/Users/User/AppData/Local/Temp/opencode/mirax/all-ply-20261101-664f283e/mode-component01/`。以下 run 皆為歷史，不是最新候選或新合格 A；未重新探測裝置／來源。

| 欄位 | 狀態 | 實際證據與限制 |
|---|---|---|
| 來源自報產品版本 | verified，歷史 | E `app-logcat.stdout.raw:15`：RTSP Server 為 `MSMiracastSource/10.00.26100.6584`。這是 wire 產品版本，不直接冒充 OS kernel build 或現況來源能力。 |
| Windows OS build／文件適用性 | unknown | E `windows-admission.json` 只有來源工作階段／foreground 歸屬；此輪封存未取得可直接核對的 OS build。不能由版本前綴 `10.00` 判定 Windows 10，也不能將 v1511 註記直接推廣到此來源。 |
| M3 是否詢問 wfdx | 部分 verified／unknown | E raw:18 可見 `wfd2_video_formats`；該 RTSP 預覽本身以省略號截斷。literal `wfdx_video_formats` 是否也在未保留尾段 unknown，不把預覽未見當成未詢問。 |
| M3 offer／M4 選定 | verified，歷史 | raw:19 與 :29 為 `1920x1200@60`；:26 實際 M4 含 `wfd2_video_formats: 00 01 04 0040 000000000000 000020000000 000000000000 00 0000 0000 00 00`。接收端實際啟動 AVC 元件，未取得原生 HEVC 選定／解碼證據。 |
| 實際 PMT stream_type | unknown | 此輪未取得可供確認 PMT 型別的 wire 擷取。原碼認得 `0x1B`／`0x24` 只是分類能力，不能寫成已觀測任一型別，更不是 HEVC decoder 支援。 |
| Android AVC 參考事實 | verified，歷史 | raw:189–191：實際 `OMX.MTK.VIDEO.DECODER.AVC`，`source=mime-fallback hardware=true`；同列 `supported=false performancePoint=false`。AVC 曾啟動不證明此模式達 60Hz，更不證明 HEVC 能力。 |
| Android 是否列出 HEVC decoder | unknown | 未見本輪可接受的 HEVC 列表收據；沒有執行新 `MediaCodecList` 查詢。不能把 AVC 列表或一般 API 說明填成 HEVC 已列出。 |
| HEVC 的 1920×1200@60 size/rate | unknown | 未對具名 HEVC component 取得 `VideoCapabilities` 結果；API 範例不是真實呼叫。AVC 的 mode=false 也不能轉成 HEVC 的支援結論。 |
| HEVC 持續吞吐／畫質互通 | unknown | 沒有原生 HEVC 端到端時間序列、接收端畫質或有效幀保存證據。decoder in/out 增長與非黑截圖不足以證明持續 60Hz；物理 FPS／面板掉幀／跨端延遲 N/A。 |
| 實際 HEVC VPS／SPS／PPS | unknown | 未有已確認 HEVC bitstream／fixture；AVC 廣告 level 5.1 不是實際 HEVC 或 AVC SPS 的觀測。 |

AVC-only offer 配上 AVC 接收路徑，不能否定來源的 HEVC 能力。舊 native 成功紀錄也不能替代目前候選／來源的互通驗收。

## 2. 現有原碼與測試覆蓋（唯讀，未執行）

- `app/src/main/java/me/trinitrix/mirax/wfd/rtsp/WfdVideoFormatCodec.kt:159-169`：現行 wfdx helper 使用 `0003` profile 與 `H264_LEVEL_51`，未新增 HEVC offer。
- 同目錄 `MpegTsDepacketizer.java:494-503`：`0x1B`／`0x24` 都只指定 `videoPid`；不保留帶型別的 codec 選擇結果。
- `app/src/main/java/me/trinitrix/mirax/wfd/SinkConnectionController.kt:719-740` 將 PES bytes 送進現行 H264 decoder。`AvcCodecInput.kt:135-142` 的 MIME fallback 為 `MediaFormat.MIMETYPE_VIDEO_AVC`，`H264CodecSelector.kt:179-212` 查詢的也是 AVC。認出 HEVC PID 不會自動補出解碼鏈。
- `app/src/test/java/me/trinitrix/mirax/wfd/rtsp/WfdProtocolTest.kt:63-87` 的 `wireOrderIsNotFallbackPriority_noLatchAfterPrePlayDrop`／`bitmapDecodeSelectsAdvertisedStandardMode` 驗證模式集合與 bitmap；不是 HEVC NAL、VPS 或硬解夾具。本輪不新增測試或補假通過。

## 3. 官方文件與 API 語意

檢索日：2026-11-02。以下是文件事實，不是 HA1CSQTM 的新能力量測。

- [MS-WFDPE Tables](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/5806ab5b-10de-4aa7-90b2-72d5293c28a3) 定義 H.265 Main／Main 10 profile 位元；存在協議欄位不證明來源已實作或協商選定。
- [Appendix A](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/6b66a34f-8b8b-461d-8261-6f285248c3b7) 的 Section 2.7.1.1 註記逐字為：`The wfdx-video-formats parameter is supported only in Windows 10 v1511.` 這個文件適用性與歷史來源自報版本尚未建立對應，不擴大為所有 Windows 版本 HEVC 的全面 No-go，也不將 `wfd2` 自動等同該參數。
- [VideoCapabilities](https://developer.android.com/reference/android/media/MediaCodecInfo.VideoCapabilities) 的 `areSizeAndRateSupported(int, int, double)` 回傳 boolean，回答 size/rate 組合是否支援；不等於本輪互通或持續吞吐已通過。
- `getAchievableFrameRatesFor(int, int)` 回傳 **`Range<Double>`**，可在未公布量測資料時為 null；官方稱它是廠商基於取樣的效能估計，不是 PerformancePoint 清單，也不能代替實際此串流的驗證。
- `getSupportedPerformancePoints()` 回傳 **`List<MediaCodecInfo.VideoCapabilities.PerformancePoint>`**，可為 null／empty；官方將其描述為廠商對硬體 codec、**單一 active codec** 的效能保證。本輪沒有查詢此列表；這種保證也不等於整條原生投放、畫質與輸入鏈的驗收證據。
- Context7 本輪未命中這組 API 查詢；Parent 改重讀官方方法段落。首次以無空格 method id 擷取未匹配，隨後依實際 `data-text` 段落取得原文；這是文件抽取限制，不是 codec 執行失敗。

## 4. 決策與停止邊界

- **Conditional-go 只容許描述下方候選大綱**，不授權實作或實驗，不宣稱來源支持、HEVC 解碼或已達成 60Hz。本環境執行仍 blocked／inconclusive，尤其使用者已收回機器權限。
- Go 需要正面、適用的來源／協商、帶型別 HEVC 路徑與真實持續／品質互通證據；不能以列表、configure 成功、單一 FPS 計數或某個 API 結果替代。
- 不選定 Windows encoder MFT，不承諾播放中即時切 codec，不改廣告，不加軟轉碼，不新增使用者必備依賴。沒有把來源功能缺席當成全面 No-go。
- 需要新驅動、來源工具、依賴、第二個後續實驗或改變 1920×1200@60／codec 品質時停止。研究不是 001／002 的新基線前提。

## 5. 僅供另案授權的有界大綱（未實作）

| 邊界 | 輸入 | 停止條件／保持 AVC |
|---|---|---|
| VPS／SPS／PPS | 已確認 HEVC 串流的完整、同世代設定 | 缺 VPS 或其他必要設定，不送進 HEVC decoder。 |
| NAL | 明確 HEVC 型別與完整資料 | 不沿用 H264 NAL 假設；截斷或解析不成立即停止 HEVC。 |
| Typed codec | 實際協商與串流型別證據 | 只有 PMT `0x24` 或未知 M4，不建立 HEVC 路徑。 |
| Decoder | 具名硬體 HEVC component 與適用能力 | 建立／配置失敗或只能軟解，維持 AVC；不把降規當成功。 |
| Recovery | 錯誤、格式／連線世代變化 | 使舊設定失效並釋放自有 HEVC 資源；不捏造連續 N 幀門檻。 |
| AVC fallback | 已確認可用的既有 AVC 路徑 | 回到來源接受的 AVC 設定，不能保證在同一 RTSP session 熱切；不降低原窗口品質。 |

唯一可選未來實驗：另案授權後，以**實際存在且身分凍結的一則 HEVC 樣本**驗證具名硬解；樣本目前未提供，名稱／hash／profile／bit depth／結果皆未知。本輪不取得、轉碼或播放樣本，不裝 Windows encoder。這項局部硬解實驗即使成功，也不證明原生 Windows 送出 HEVC；不因此追加第二實驗。

## 6. 原始七項 AC 對照（只指認準備證據）

| 原 AC | 位置與未完成界線 |
|---|---|
| 1 分項矩陣 | §1：產品版本、OS build、M3/M4、PMT、HEVC 能力與吞吐逐項分類，不混合 API 假設與實測。 |
| 2 決策／無機器不當 No-go | §4：有界設計 Conditional-go；實際執行 blocked／inconclusive，未閉單。 |
| 3 AVC 缺席推論／PMT | §1–2：AVC-only 不能否定 HEVC，PID 分類不能證明解碼。 |
| 4 廣告／MFT／即時切換 | §2、§4：沒有相關產品變更或互通承諾。 |
| 5 有界實作大綱 | §5：必要參數、NAL、typed codec、decoder、recovery、AVC fallback 的輸入／停止條件。 |
| 6 size/rate 與吞吐分離 | §1、§3：真實 HEVC 能力與吞吐仍 unknown，沒有填 0。 |
| 7 停止條件 | §4–5：不增加依賴、品質下降或第二實驗；本單不操作裝置。 |

## 7. 歷史與下一個必要條件

- 完整初稿保留在 `.slim/deepwork/all-ply-20261101-664f283e/ply010-rejected-draft.md`，明標拒絕；原假設 PMT `0x1B`、實際 SPS level、HEVC 列表、Range/PerformancePoint 混淆與虛構 Big Buck Bunny 特定樣本均不作證據。
- 下一個需要補齊的實際來源／HEVC 能力／互通條件依賴機器。依使用者最新指示，**先 pause 同一 goal**，不查詢或安裝來填洞；必須明確重新授權才可恢復實機使用。全 24 票、既有失敗、未完成 gate 與完整品質標準保留。

## 8. 目前裝置的實驗結果（2026-11-20）

沿用唯一已授權的樣本實驗。原證位於 OpenCode Temp `mirax/tcl-hevc-androidtest-ffa80746-01/parent-run-code7-01/{result.json,instrument.stdout.txt,parent-restore.json}`；本次整理不重跑。

| 分項 | 結果 |
|---|---|
| 來源 | 已核實自有 Win+K 主機為 Windows 11 24H2，build `26100.6584`；不套用舊 v1511 的 HEVC 能力推論。 |
| M3／M4／PMT | 同輪連線歷史核實 WFD 實選 `1920×1200@60`（`-14`、`-15`）；這不是 HEVC offer 或選定證據。HEVC M3／M4、實際 PMT 型別及 WFD VPS／SPS／PPS 仍為 `UNKNOWN`。AVC-only 不能否定來源支援，PMT `0x24` 也不能證明解碼。 |
| 硬解實樣 | 具名硬體 `c2.mtk.hevc.decoder`，非 alias。`h265_bframes.mp4`（HEVC Main，854×480@30，SHA-256 `319f3698d9b9bf4dd1976b5df267d06a36f3f5a8d2e2fb505416eabf6aeac4dd`）：30 入／30 可讀 `YUV_420_888`，PTS 多重集合相同，雙 EOS，測試通過。原伴隨 APK 已還原。 |
| 目標效能 | API 宣告支援 `1920×1200@60`；三個廠商 performance points 均未涵蓋。持續吞吐、影片層品質與 WFD HEVC 互通仍為 `UNKNOWN`。小樣本耗時不可換算為目標吞吐。 |

**決策：樣本硬解 Go；後續有界候選 Conditional-go；目前不採用或廣告 HEVC。** 僅保留 §5 的帶型別設定、NAL、解碼、恢復與 AVC fallback 大綱；不選 Windows encoder MFT、不承諾同輪切換、不新增第二個樣本實驗。這完成可行性評估，不等於 HEVC 產品或效能驗收。
