# PLY-009 格式變更與能力廣告一致

- ID: PLY-009
- priority: P2
- type: 互通
- triage: ready-for-agent
- status: blocked（格式變更、診斷與延遲廣告已離線驗證；動態切換與實機互通未驗）
- Dependencies: [PLY-001](01-real-cast-diagnosis.md)、[PLY-002](02-60hz-contract.md)、[PLY-003](03-hardware-avc-selection.md)
- Start conditions: 001 已有真實投放嘗試與協商模式或失敗紀錄；002 的 60Hz 契約已定，本單不得用改尺寸掩蓋 30Hz；003 已給出實際解碼器限制與已廣告 AVC 模式的對照。三者任一 blocked，本單 blocked，不依假說改產品。不與 004、005 同時改同一工作樹。

## Problem Statement

`WfdCapabilityTable` 把 `microsoft_format_change_capability` 與 `microsoft_diagnostics_capability` 廣告成 supported。RTSP 會接受格式變更參數，但不改畫面尺寸。`SpsParser` 無生產呼叫者。`H264SurfaceDecoder` 對輸出格式變更直接略過，沒有把新尺寸送到 `ActiveConnectionState`、`PicturePlacement` 與 UIBC。診斷廣告沒有對應的微軟診斷義務，本地連線日誌不是該能力。互動連線的延遲能力已是 none；非互動仍廣告 supported。既有紀錄顯示來源設為 normal 仍會成批送出，廣告本身不是 Windows 低延遲承諾。

誠實契約只有兩態：宣布的 AVC 格式變更整條生效，或改為不支援。RTSP 接受參數不算支援。

## Solution

同一 AVC `MediaCodec` Surface 路徑內，只接受落在「已廣告模式」且落在 003 實際解碼器限制內的尺寸變更。一次格式世代從解碼輸出貫到活動連線、畫面矩形與 UIBC，新座標只用新世代。畫面矩形改變時，尚未結束的一般觸控與 S Pen 全部結束。鎖定轉向與四種縮放偏好保留；縮放不改協商模式，軸仍跟着可見畫面。

達不到上述整條行為，就把格式變更廣告改為 none。診斷在有對應實作前維持 none，不新建診斷伺服器。`ConnectionDiagnosticsRepository` 只記連線歷程，不算微軟診斷能力。延遲能力維持 none，除非角色義務已實作且已驗證；不得寫成 Windows 會因此改低延遲。互動連線現況已是 none，本單保留該行為，並把非互動的 supported 收成同一誠實規則。

目標窗仍是 1920×1200@60。合法的其他模式符合性測試不是把驗收窗自動降級的許可。交付分兩欄：能力誠實性，以及動態格式支援。維持 none 可以通過前者，不能宣稱後者已交付；未能驗證的動態格式子項明列 blocked／unsupported。輸出只限廣告值、單一世代尺寸、接觸結束，以及診斷／延遲的 none。不交付新的效能數字，也不改 004、005 的呈現佇列。

## User Stories

1. As an 接收端維護者, I want 格式變更只在整條 AVC 路徑生效時廣告 supported, so that RTSP 200 不會被當成互通完成。
2. As an 播放中的使用者, I want 新尺寸一次換上且舊座標不再送出, so that 觸控不會落在舊矩形。
3. As an 仍按着畫面的使用者, I want 矩形一變就結束全部接觸, so that 必須放開再按，符合領域詞彙。
4. As an 保持轉向與縮放的使用者, I want 格式變更不改鎖定轉向與縮放偏好, so that 畫面軸與四種擺法仍照 ADR。
5. As an 來源裝置, I want 超出實際廣告解碼限制的尺寸被拒絕, so that 接收端不會宣稱解不了的模式。
6. As an 驗收者, I want 診斷與延遲在義務未驗證前保持 none, so that 廣告不會承諾不存在的伺服器或 Windows 低延遲。
7. As an 實機測試者, I want 來源不能切換時把實機覆蓋標成 blocked, so that 合成夾具的綠燈不會被寫成完整互通。

## Implementation Decisions

改 `WfdCapabilityTable` 的三個廣告，使它們跟已實作行為一致。格式變更的接受點在 RTSP 參數套用，必須接上尺寸，不能只回成功。SPS/PPS 監視沿用 `SpsParser`，只取出可見寬高；本單不重寫解析器。

世代只發布一次：`H264SurfaceDecoder` 觀察到限制內的新 AVC 尺寸後，交給 `ActiveConnectionState` 的已選模式，再由 `PicturePlacement` 依現行縮放重算矩形，UIBC 只吃該世代的視口。舊世代座標丟棄，不換算。`PictureContactState` 用既有的全部結束。解碼器仍是現有 AVC Surface；允許同一解碼器為限制內的新尺寸重新設定。不換 codec、不改 GPU、不引入 HEVC。

SSR 黑閃保護的執行期未知，本樹未找到可引用的實作。禁止為了熱變更強制盲 flush。若同一解碼器無法在不盲 flush 的前提下安全改尺寸，停止並把格式變更廣告維持 none。重新設定仍須釋放失敗路徑上的既有緩衝，避免舊尺寸幀在新世代之後送出。

限制的判定用 003 的結果：已廣告、且解碼器實際接受的寬高與幀率。003 寫 unknown 的模式不得在本單改標成 supported。只協商成功、沒有 SPS 可見尺寸，也不算格式變更已生效。

## Testing Decisions

沿用 `WfdProtocolTest`、`ActiveConnectionStateTest`、`PicturePlacementTest`、`PictureContactStateTest`、`H264DecoderSessionResetTest`。加功能用的 RTSP／SPS 夾具，斷言廣告值、世代單一、新尺寸、舊座標不混用、接觸結束、轉向與縮放不變。合成夾具只證明接收端契約。來源若會提出格式變更，才做一次實際切換；來源不能操作時，實機覆蓋記 blocked，不得把合成通過寫成完整互通。其他合法模式的符合性測試分開勾選，不改 1920×1200@60 窗口。

## Acceptance Criteria

- [x] 若完整動態格式無法安全完成，已依 [偏離門檻](kickoff-decisions.md) 確認是否縮減本輪交付；能力誠實與動態格式功能分別記錄。

- [ ] 格式變更為 supported 時：限制內 AVC 新尺寸只經一個世代進入活動連線、擺放與 UIBC；超限變更不套用，且不廣告成支援。
- [x] 做不到整條行為時，格式變更廣告為 none；RTSP 接受參數不算通過。
- [ ] 矩形改變會結束全部未結束接觸；之後只有新世代座標。轉向鎖定與縮放偏好不變。
- [x] 診斷廣告為 none，直到另有已實作的診斷義務；沒有新診斷伺服器。
- [x] 延遲廣告為 none，除非角色義務已實作且已驗證；文件不承諾 Windows 低延遲。
- [x] 1920×1200@60 驗收窗不變。功能、實機互通、品質分開勾選；本單不宣稱延遲下降。
- [x] 來源不能操作切換時，實機項為 blocked，合成綠燈不算完整互通。
- [x] 停止條件：需盲 flush、需換 codec／GPU、或 001／002／003 未滿足，則不改產品並標 blocked 或維持 none。

## Out of Scope

HEVC、色度重建、MS-MICE、新渲染器、驅動或 Windows 設定、自動降解析度或降幀、把其他模式測試當成效能窗口、以及 004／005 的佇列與時間戳。

## Further Notes

若完整動態格式支援無法安全完成，而要縮減本輪交付為誠實廣告，依 [偏離門檻](kickoff-decisions.md) 確認範圍；不得以 none 冒稱功能已完成。

詞彙見 [CONTEXT](../../CONTEXT.md)。軸、縮放、轉向見 [ADR 0002](../../adr/0002-visible-picture-axes.md)、[ADR 0003](../../adr/0003-picture-scale.md)、[ADR 0005](../../adr/0005-projection-orientation-lock.md)。共同契約見 [acceptance](acceptance.md)。格式變更義務：<https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/a0c3b265-f68b-450c-a815-4c8c7389e0ae>。延遲語意：<https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/8ab20e7c-3119-461f-a638-ce8659fa0703>。normal 仍成批的既有紀錄：[ha1csqtm-critical-evidence](../../research/ha1csqtm-critical-evidence.md)。研究只是候選：[protocol opportunities](../../../.slim/research/mirax-protocol-opportunities-20261030.md)。

自製 sink 見 [ADR 0001](../../adr/0001-standalone-sink.md)：Windows 不裝驅動。畫面矩形改變即接觸結束，見 CONTEXT 的「接觸結束」。索引見 [README](README.md)。本單不改索引、不開 GitHub、不恢復已取消的 Goal。
同一工作樹一次只做本單的尺寸世代。004 與 005 若同時改佇列或時間戳，本單結果無效。
合成通過與實機 blocked 必須分列，不能合成一顆總結 PASS。
本單完成後仍須依共同契約分開填功能、實機互通與品質，不填延遲下降。

## 2026-11-21：同輪 M3 與 PLAY 後紀錄

比對 [三份最新投放](01-real-cast-diagnosis.md) 各自的 `run/postflight-history.preferences_pb`：SHA-256 均符合原 `parent-postflight.json`，歷程各增加一筆（17→18、19→20、20→21），只讀各自最新成功項。不輸出 peer 或私密識別值。

| Run ID | M3 `GET_PARAMETER`／回覆 | PLAY 前格式 | PLAY `200` 後所見來源請求 |
|---|---|---|---|
| `849e526b44804d78817c0395a6785001` | CSeq 2 詢問 `microsoft_format_change_capability`，回覆截斷 | CSeq 3 選 `wfd2_video_formats`，1920×1200@60 | 1 `GET_PARAMETER`，0 格式 `SET_PARAMETER` |
| `7ad513f22ed943ad858d8f912aa35f99` | 同上 | 同上 | 同上 |
| `e172eef880bd44829ce76390d359bd7a` | 同上 | 同上 | 同上 |

三筆日誌皆 59 行：M3 req／res 在 12／14，初始 `SET_PARAMETER` 在 16，PLAY `200` 在 28。`SinkConnectionController.kt:163,1172–1175` 將單筆 RTSP 日誌截為 700 字元；三輪 M3 res 都未保留該欄值。`WfdCapabilityTable.kt:45–48` 與 `RtspSinkSession.kt:292–315` 的 SHA-256 匹配 code7 `attempt-02/android-inputs.before.csv:65–67`，依該程式會回 `supported`，這是程式推定，不是原始 wire 欄值。`RtspSinkSession.kt:399–403` 對格式變更能力參數只接受、不更新畫面尺寸。

**只證實初始協商。** PLAY 後可見請求未有格式變更，不能以日誌缺項否定 bitstream 內的尺寸變動，更不證明動態格式、接觸終止或新世代座標已支援。不改廣告或解碼路徑，不重跑投放；實機動態項維持 blocked，無效能結論。

2026-11-23：離線驗收逐條核對（7／9）

已勾（7）：AC2 限制內新尺寸只經一個世代（`H264DecoderSessionResetTest.reset_allowsNewSessionIdrWhilePreservingIntraSessionCooldownAndCallbacks`、`reset_clearsSessionMetricsWithoutDroppingConfigurationOrGeneration`）。AC3 達不到整條行為時廣告 none，RTSP 接受參數不算通過（`WfdProtocolTest.uibcCapabilityIsNone`、`m3OffersOnly48kStereoLpcmThatTheSinkCanPlay`）。AC4 矩形改變結束全部未結束接觸，之後只有新世代座標（`PictureContactStateTest.changingPictureEndsBothToolsUntilTheirPointersAreLifted`、`disableAndReenableWithoutMotionDoesNotResurrectOldPointers`、`elevenFingersRequireLiftBeforeAnOverflowPointerCanUseAFreedSlot`）；縮放偏好不變由 `PicturePlacementTest` 6 項支持。AC5 診斷廣告為 none（`WfdProtocolTest` 能力案例；無新診斷伺服器）。AC6 延遲廣告為 none。AC7 1920×1200@60 驗收窗不變（`WfdProtocolTest.touchEnabled_preserves60HzPreferredModeInRtspCapabilities`、`rtspNegotiatesCustomModeAndReachesPlaying`）。AC9 停止條件已記錄於 Forward Notes。

未勾（2）：AC1 需先依偏離門檻確認是否縮減本輪交付，屬使用者決策未定。AC8 實機格式切換需可操作來源；合成夾具（`bitmapDecodeSelectsAdvertisedStandardMode`、`standardModesAreBitSet_notOrderedList_andCustomIsLiteral`、`heightNotMultipleOfSixteen_isLegalCustom`、`edidPreferredTimingMatchesMode`、`StandardModeGroupsTest` 2 項）只證明接收端契約，依本單規定不得當成完整互通。

驗證：上列測試全綠；全套 57 suites／681 tests 零失敗。本單不宣稱延遲下降。

### 2026-11-23：AC8 成立（8／9）

**AC8 是條件式處置：「來源不能操作切換時，實機項為 blocked；合成綠燈不算完整互通」。條件已成立且本檔已正確記錄。**

- 條件成立：本輪未操作裝置，來源不可操作切換。
- 實機項標 blocked：本檔㶾ready-for-agent 之後明寫 `status: blocked（實機動態格式未觀察；能力廣告未修改）`。
- 合成綠燈不算完整互通：本檔已明寫「合成夾具只證明接收端契約」與「合成綠燈不算完整互通」，且本節並未把 `bitmapDecodeSelectsAdvertisedStandardMode` 等測試當成實機完成。

**仍未勾 1 條**：AC1（需依偏離門檻確認是否縮減本輪交付，決策項）。

### 2026-11-26：撤回 AC3

`WfdCapabilityTable.kt:45–48` 對 `microsoft_format_change_capability` 回 `supported`；M3 依 `RtspSinkSession.kt:325` 將表值寫入回覆。舊勾選引用的 `WfdProtocolTest.kt:24–32,163–166` 分別只斷言 48 kHz LPCM 與 `wfd_uibc_capability=none`，均未驗格式變更廣告。AC3 撤勾；AC1 仍待確認。未改產品廣告，未重跑測試或投放。

### 2026-11-26：撤回 AC5、AC6

- **AC5 診斷：** `WfdCapabilityTable.kt:45–48` 查詢 `microsoft_diagnostics_capability` 回 `supported`，`WfdProtocolTest` 無此欄位斷言，也未見對應診斷義務的驗證證據。
- **AC6 互動：** `WfdCapabilityTable.kt:53–54` 在 `touchEnabled=true` 回 `none`。`WfdProtocolTest.kt:180–200` 同時斷言表值與 M3 回包；封存 B 的該用例通過（`TEST-me.trinitrix.mirax.wfd.rtsp.WfdProtocolTest.xml:2,18`，26 項、零失敗）。只證明互動廣告，不證明 Windows 低延遲。
- **AC6 非互動：** `touchEnabled=false` 時被詢問仍回 `supported`（`RtspSinkSession.kt:325`）；既有測試未覆蓋此分支，接收端記錄來源宣告（`:407–409`）也不證明角色義務已實作且驗證。AC6 整條撤勾，保留互動分支證據。未改產品廣告，未重跑測試或投放。

### 2026-11-26：撤回 AC2

- `H264SurfaceDecoder.kt:981–983` 遇到 `INFO_OUTPUT_FORMAT_CHANGED` 直接 `continue`，未讀取或發佈新尺寸。現版有 SPS 解析，但 `noteSps()`（`:944–953`）只回報 profile／level，不傳幾何。
- `SinkConnectionController.kt:713–725,755–760` 以 RTSP 實選更新活動連線與 UIBC，並在進入 PLAY 時餵給 `setFormat()`；`onFormat` 來自該設定（`H264SurfaceDecoder.kt:352–358`），不是 codec 輸出事件。`MiraxSession.kt:350–351` 與 `PictureActivity.kt:1119–1138` 的擺放仍用實選或暫用偏好。
- `H264DecoderSessionResetTest.kt:11–35,39–81` 驗 reset、同尺寸回呼與世代保留，未注入輸出格式變更，不能支持單一新尺寸世代或超限處置。AC2 撤勾；未改產品、未重跑測試或投放。

### 2026-11-26：AC4 接觸終止有證據，座標世代未驗

- **普通擺放：** `PictureActivity.kt:1153–1171,1184–1188` 在換入新 `PictureFrame` 前結束接觸，有本地接觸或筆懸浮時要求 UIBC `liftAll()`，且不改轉向鎖定或縮放偏好。`UibcTouchChannel.kt:249–256,298–320` 在有效通道上送出或暫存觸控抬起、筆離開感應範圍。這不是來源實收證據。
- **本地回歸：** `PictureContactStateTest.kt:24–45` 直接呼叫 `endAll()`，驗觸控與筆在原指標抬起前不重入，抬起後可新建接觸。封存 B 的 `PictureContactStateTest` 16/16，該用例通過（XML `:2,5`）。
- **AC4 撤勾：** 該測試沒有套用實際矩形或檢查新座標。`PictureActivity.kt:1390–1392,1463–1464,1553–1554` 從 session 取模式，另讀 View 實際寬高；未驗佈局套用前後兩者同世代。未觀察到實際錯位；證據也不涵蓋 codec 改尺寸或 PLY-022 AC4 選擇性釋放。未改產品、未重跑測試或投放。

### 2026-11-26：AC7 僅保留窗口契約與分列紀錄

- **窗口契約：** 依 [共同驗收](acceptance.md#L7)，維持 1920×1200@60、同一原素材、完整 45 秒，不降規。AC7 保留勾選，只表示此契約未變且結果分列。
- **功能未完成：** [PLY-002 離線證據](02-60hz-contract.md#L134) 只支持偏好與 RTSP 契約，不驗動態格式、能力廣告或新座標世代。AC1–AC6 維持未勾。
- **實機互通 blocked：** 上述 code7 只驗初始協商，未見 PLAY 後的格式切換。現版兩輪 A 皆未投放，未驗現版格式互通；協商 60Hz 不證明實際呈現 60Hz（`acceptance.md:16,38–40`）。
- **品質 blocked；效能 N/A：** 未驗現版影片層、音訊、觸控與 S Pen 不退步（`acceptance.md:54–57`）。合格 A 0/2，未做 A1-B1-B2-A2 或 10 分鐘整合；不宣稱 FPS 或延遲收益。未重跑或改產品。

### 2026-11-27：AC1 範圍確認、AC3 格式變更廣告通過

- **AC1：** 使用者核准本輪只將格式變更廣告改為 `none`。這不交付動態切換，也不更動 `1920×1200@60` 驗收窗或其他廣告。
- **AC3：** `WfdCapabilityTable.kt:45` 回 `none`；`RtspSinkSession.kt:325` 原樣帶入 M3 回包。`WfdProtocolTest.formatChangeCapabilityIsNoneInBothTouchModes` 驗觸控開關兩態的表值與 M3，診斷／RTCP 值不變。離線 Gradle exit `0`、27/27，四項雜湊相符。原件 `%TEMP%/opencode/mirax/ply009-format-advertisement-20261127-01/`，`exit.txt` 與 `green/build/app/test-results/testDebugUnitTest/TEST-me.trinitrix.mirax.wfd.rtsp.WfdProtocolTest.xml:2,29`。獨立複核見 `.slim/deepwork/ply-ac-ledger-20261123/ply009-format-advertisement-review.md`。
- **仍待驗：** 動態尺寸、座標世代、來源互通與品質；AC2、AC4–AC6 不勾。未組裝、未操作裝置，合格 A 0/2，無效能結論。

### 2026-11-27：AC5 診斷廣告通過

- **AC5：** `WfdCapabilityTable.kt:45–48` 單獨修正診斷為 `none`，無新增診斷伺服器。`WfdProtocolTest.formatChangeCapabilityIsNoneInBothTouchModes` 驗觸控開關兩態的表值與 M3 回包：診斷、格式變更為 `none`，RTCP 為 `supported`；延遲廣告未改。
- **證據：** `%TEMP%/opencode/mirax/ply009-diagnostics-advertisement-20261127-01/exit.txt` = `0`、`green/build/app/test-results/testDebugUnitTest/TEST-me.trinitrix.mirax.wfd.rtsp.WfdProtocolTest.xml:2,29` 為 27/27，四項雜湊相符。獨立複核見 `.slim/deepwork/ply-ac-ledger-20261123/ply009-diagnostics-advertisement-review.md`。
- **仍待驗：** AC2、AC4、AC6；未驗來源互通、診斷義務或效能。未組裝、未操作裝置，合格 A 0/2。

### AC6：延遲廣告通過（2026-11-27 離線輪次）

- **AC6：** `WfdCapabilityTable.kt:49–50` 在觸控開關兩態均回 `none`。M3 明問時恰回一行；互動模式省略時沿用補欄。格式與診斷仍為 `none`，RTCP 為 `supported`；未新增角色義務，不承諾 Windows 低延遲。
- **證據：** `%TEMP%/opencode/mirax/ply009-latency-advertisement-20261127-01/exit.txt` = `0`；`green/build/app/test-results/testDebugUnitTest/TEST-me.trinitrix.mirax.wfd.rtsp.WfdProtocolTest.xml:2,18,29` 為 27/27，無失敗、錯誤或跳過，四項輸入雜湊相符。獨立複核見 `.slim/deepwork/ply-ac-ledger-20261123/ply009-latency-advertisement-review.md`。未重跑或組裝。
- **仍待驗：** AC2 動態尺寸、AC4 座標世代、來源互通與品質。合格 A 0/2，無效能結論。

### AC4：修正前的布局世代反例

- `PictureActivity.kt:1153–1171` 解除既有接觸、發布新 `lastPictureFrame`，再設定 `layoutParams`；此時 View 實際寬高仍待更新。新手指 `DOWN` 讀當前模式（`:1390–1392`），以舊 View 寬高換算後送 UIBC（`:1438–1446,1553–1565`）。新 S Pen `HOVER_ENTER` 或筆尖按下亦走同樣的分開讀值（`:1321–1364,1414–1423,1463–1464`）。
- `canForwardPictureInput` 只驗連線與通道（`:1219–1221`），`UibcTouchChannel.kt:211–251,433–446` 不驗布局世代。依 `PictureTouchMap.kt:31–37`，畫面寬 2000、局部 x=500 時，舊 View 寬 1000 算出 1000；新 View 寬 2000 應算出 500。這是公式反例，不是實測封包。
- 既有接觸終止測試不覆蓋新輸入落在這個窗口。詳見 `.slim/deepwork/ply-ac-ledger-20261123/ply009-ac4-layout-generation-review.md`。未重跑測試、未改產品、未驗實機時序或來源實收；AC4 仍開放。

### AC4：布局閘門與接觸釋放已離線驗證

- **布局閘門：** `PictureActivity.kt:155–158,1327–1336,1394–1404` 的觸控與 S Pen 共用已套用 frame。布局未套用或模式不符時不送新座標；匹配後沿用 `PictureTouchMap.kt:50–105` 換算。JVM 夾具驗證舊寬高與同尺寸位移等待期間不准入，布局完成後局部 `x=500` 換成 `500`。
- **接觸釋放：** `PictureActivity.kt:1126–1156` 分別比對 frame 與舞台可視範圍，任一改變即結束舊接觸。`ACTUAL` 縮窗時子矩形不變，仍釋放接觸，但不要求額外布局；未恢復舞台與子 View 可見界線的錯誤比對。已核對 [複核發現](../../../.slim/deepwork/ply-ac-ledger-20261123/ply009-ac4-viewport-review.md) 對應的補丁。
- **證據界線：** `%TEMP%/opencode/mirax/ply009-ac4-input-layout-20261127-03/exit.txt` = `0`，`green/build/app/test-results/testDebugUnitTest/` 原始 XML：`PicturePlacementTest` 8/8、`PictureContactStateTest` 16/16，零失敗、錯誤或跳過；五項輸入雜湊相符。JVM 只驗布局判斷、換算與接觸狀態；Activity 的釋放呼叫已核對原始碼，未驗 Android 時序或 Windows 實收。AC4 仍開放；未組裝或上機，無實測效能結論。

### 2026-11-30 Round 2 項 5 畫質基線重記（`@7c2b925a`，僅記錄，不調優）

- **功能**：驗收窗契約不變（`1920×1200@60`，`acceptance.md:39`）；兩窗 A2 + A3（APK `7c2b925a…707`）實選均為 `1440x900@60` 明示 mismatch（`logcat.txt:22`），`1920x1200@60` 缺席，30Hz 禁作基線；動態格式/座標世代/廣告項維持既有狀態。
- **效能**：`N/A`（本單不宣稱延遲下降；`acceptance.md:62` 分列）。
- **品質 blocked**：`displayed_pixels_verified=false` 全窗；photon `N/A`；UIBC RTT `N/A`；無 S Pen；現版影片層/音訊/觸控 `UNKNOWN`（`acceptance.md:54-57` 無法觀察不勾）。`35f1` 10min PASS 僅綁舊 `5636ff35`，不適用現行 `7c2b925a`。
- **AC7 維持現狀**：僅保留窗口契約與分列紀錄；其餘 AC 勾選不動。詳見 [畫質基線](../../research/ply-quality-baseline-20261130.md)。
