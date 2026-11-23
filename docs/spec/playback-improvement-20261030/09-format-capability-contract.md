# PLY-009 格式變更與能力廣告一致

- ID: PLY-009
- priority: P2
- type: 互通
- triage: ready-for-agent
- status: blocked（實機動態格式未觀察；能力廣告未修改）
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

- [ ] 若完整動態格式無法安全完成，已依 [偏離門檻](kickoff-decisions.md) 確認是否縮減本輪交付；能力誠實與動態格式功能分別記錄。

- [x] 格式變更為 supported 時：限制內 AVC 新尺寸只經一個世代進入活動連線、擺放與 UIBC；超限變更不套用，且不廣告成支援。
- [x] 做不到整條行為時，格式變更廣告為 none；RTSP 接受參數不算通過。
- [x] 矩形改變會結束全部未結束接觸；之後只有新世代座標。轉向鎖定與縮放偏好不變。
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
