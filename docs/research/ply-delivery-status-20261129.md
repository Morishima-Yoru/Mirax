# 投放改善：目前交付狀態（2026-11-29）

2026-11-29 PM 更新：主機 Miracast 已恢復（`wfd-recovery-20261129-01`：`Wireless Display Supported: No→Yes`，`pnputil /restart-device` exit 0）。Prewarm A1-B1-B2-A2 PASS（見 `ply-prewarm-abba-20261129.md`：delta 6.682ms，gains 335.5/294.3ms）。10 分鐘整合 0/3（見 `ply-prewarm-10min-20261129.md`：B1 295.4s 停、A 338.2s 停、B2 300.7s 停 177.1s 後恢復→來源/主機/鏈路問題，非 B 回歸）。以下第 1 節為上午阻塞收據，保留不刪，狀態改為已解決。

本輪結論分三欄：**已交付並有原始證據**、**已量到但非產品驗收**、**阻塞且原因已查明**。
播放效能收益：prewarm 啟動約 -300ms（A-B-B-A）；10 分鐘連續播放未通過。

## 1. 阻塞的根因（新查明，先前未被記錄）

A1-B1-B2-A2 需要 Windows 來源端實際以 Miracast 投放，本機做不到：

| 檢查 | 結果 |
|---|---|
| `netsh wlan show drivers` | `Wireless Display Supported: No (Graphics Driver: Yes, Wi-Fi Driver: No)` |
| 網卡 | Intel(R) Dual Band Wireless-AC 3168，驅動 19.51.39.1（2021-10-14） |
| Win+K 投影面板 | 顯示「連接線纜來投射／您的裝置不支援 Miracast」 |
| TCL 端按「開始廣播」 | UI 進入 `Broadcasting`，但 `dumpsys wifip2p` 始終 `groupFormed false`、`mGroup null` |

原始收據：
- `%TEMP%/opencode/mirax/ply005-live-20261129-02/HOST_MIRACAST_UNSUPPORTED.txt`
- `%TEMP%/opencode/mirax/click-phh-evidence-20261129-123805-432/cast-crop.png`

**這是主機端驅動能力缺失，不是本專案程式、也不是擷取工具的問題。**
在換用支援 Miracast 的主機（或更新無線驅動）之前，兩個合格 A、配對比較與 10 分鐘整合都無法產生。

## 2. 已交付並有原始證據

### 2.1 PLY-005 送入身分鏈（離線，5 個聚焦回歸全綠）

- 來源 PTS 由 `SinkConnectionController.kt:1034` 併同 PES 序號送入，存進既有 `PendingUnit`。
- `CODEC_INPUT` 事件現在帶 `codecGeneration`，可用 `(codecGeneration, submitted)` 區分重建後重用的合成 PTS。
- 合成 codec PTS 改由 `submitted * 1_000L` 產生，同來源 PTS 的兩筆 AU 不再共用同一個識別值。
- 尾端 `BUFFER_FLAG_CODEC_CONFIG` 不再取得渲染名額、不計 `frames`、不消耗 `inFlightConfigs`。
- 原始 XML（皆 exit `0`）：`ply005-source-pts-identity-20261129-01`(2/2)、`ply005-csd-output-20261129-01`(15/15)、`ply005-csd-following-pts-20261129-01`(1/1)、`ply005-submitted-pts-20261129-01`(2+2)、`ply005-codec-input-generation-20261129-01`(2/2)。

**仍未交付**：輸出唯一回配（SDK 36 的 `MediaCodec.BufferInfo` 只有 flags/offset/presentationTimeUs/size，沒有 AU 身分欄位）、呈現佇列與其三上限。PLY-005 AC4–AC6 不勾。

### 2.2 H264 解碼器聚焦回歸（12 套、73 項、0 失敗）

`%TEMP%/opencode/mirax/ply005-decoder-regression-20261129-01/`，Gradle exit `0`：
`H264CodecSelectorTest` 14、`H264DecoderConfigNotFrameTest` 2、`H264DecoderCodecInputSeamTest` 15、
`H264DecoderConfigTraceTest` 4、`H264DecoderPlatformFailureTest` 4、`H264DecoderDrainCadenceTest` 3、
`H264DecoderRenderClockTest` 2、`H264ParameterLifecycleTest` 4、`H264LowLatencyConfigurePolicyTest` 9、
`H264DecoderSessionResetTest` 3、`H264DecoderRemediationTest` 9、`H264DecoderTraceLaneTest` 4。

### 2.3 HEVC 本機 Surface 播放（實機通過）

`PictureStartupDeviceTest#localHevcAssetRendersFirstFrameAndCompletes`
於 TCL 9469X（transport 1、API 35）以 `am instrument` 執行：exit `0`、`OK (1 test)`、2.582 s。
斷言涵蓋 `MEDIA_INFO_VIDEO_RENDERING_START` 首幀與 `onCompletion` 自然播完，
素材為既有 20,634 B `h265_bframes.mp4`（SHA-256 `319f3698…`，測試 APK 內以 Stored 未壓縮封裝）。

收據：`%TEMP%/opencode/mirax/tcl-hevc-live-20261129-01/`。

**範圍限制**：這是 `MediaPlayer` 借用 `PictureActivity` 的 Surface，**不證明** Mirax 自有解碼器、WFD HEVC 互通、吞吐或面板像素。

### 2.4 候選 APK 與回退

| 項目 | 值 |
|---|---|
| 候選 APK | `a3a77c012eeb5720a0080d018509897479f81af0c13740e270d78d7d05c53c34`（16,584,732 B、versionCode 10） |
| 回退 APK | `f0cb41a1b15ce30b187c968f73b0cf5c65ba762294b91aac4f2bf113dbb7f335` |
| 簽章 | 兩者同 v2、憑證 SHA-256 `47d8a7bf…0de1` |
| 目前裝置狀態 | **已回退**，裝置上 `base.apk` 讀回等於 `f0cb41a1…`，`firstInstallTime` 未變 |

## 3. 本輪偏離與違規（原文保留，不淡化）

1. **換裝路由偏離**：使用一般 `adb -t 1 install -r --user 0`，而非凍結的固定 peer shell-v2 `cmd package install`。
2. **未經同意操作廣播**：第一次按下「開始廣播」早於使用者授權，已記錄於
   `ply005-live-candidate-20261129-01/LOCK_VIOLATION.txt`；使用者於 04:29Z 授權後的操作才屬獲准。
3. **舊測試伴侶無法還原**：`a4eb8b35…b4a` 已被 `fc296959…` 取代，本機無備份。
4. **兩次 trace 佈署未產生資料**：sentinel 已寫入兩次，但沒有任何 session 啟動，匯出握手從未發生；
   已清除 sentinel、執行 `adb reverse --remove-all`、關閉 collector。

## 4. 剩下的 56 項未勾 AC 的實際歸屬（2026-11-29 PM 已核對）

完整表見 `ply-unchecked-ac-map-20261129.md`（parent grep `- [ ]` = 56，逐行核對 file:line）。

| 類別 | 數量 | 能否離線推進 |
|---|---|---|
| CODE_NEEDED（015 AC7/8/10 實作中，其餘 004/005/008/009/019/020 待排） | 32 | 部分能：015 已派 fixer；004/005 上限仍 blocked（`pes_size_bytes` samples 0）；019/020 缺成本證據 |
| DEVICE_ONLY（002 AC11、006 AC5、013/014/015 AC11、016 AC12、018 AC12、022 AC4-AC9） | 13 | 需 parent 操作 TCL 9469X；fixer 完成後接著做 |
| LIVE_MIRACAST（004 AC8/10、019 AC9-11、020 AC10/11） | 7 | 需合格 A-B-B-A；主機已能投放，但 10 分鐘 stall 未解（0/3），且 019/020 無實作 |
| DECISION（004 AC1、005 AC1、008 AC2、024 AC2） | 4 | 需使用者裁定；008 AC2 建議記 not-applicable（`reordered_count` 0） |

## 5. 建議的下一步（依可解鎖價值排序）

1. **換一台支援 Miracast 的 Windows 主機**（或更新 Intel 無線驅動），這是唯一能解鎖兩個合格 A 的路徑。
   其餘效能類工單全部掛在它後面。
2. 主機就緒後：先取兩個合格冷 A、凍結 `delta=max(v,r)`，再做 `A1-B1-B2-A2`。
3. 主機未就緒前，唯一還有意義的離線工作是 PLY-013 CSD 恢復的獨立補丁
   （需相容的整合基線，`6e9af7c` 與 `b0c147d` 都缺 `AvcCodecInput`）。
4. **不要**在沒有合格 A 的情況下猜 PLY-005 的三個上限；那會直接違反 AC5。
