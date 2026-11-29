# PLY-016：音訊輸出可停止且生命週期不重疊

- ID: PLY-016
- priority: P1
- type: 音訊正確性
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress
- Dependencies: 無硬相依；必要實機驗收先 [PLY-001](01-real-cast-diagnosis.md)。
- Start conditions: 可先用既有 PcmOutput 替身重現阻塞寫入、停止與快速重啟重疊；改程式前依既有區塊／佇列及平台寫入契約凍結有限生命週期預算。實機僅於後續獲授權且 001 後執行，不延後 001。

## 2026-11-08 離線執行狀態

原產品 8 tests／5 項真實 assertion RED 後完成單 owner、正值 partial offset、zero 退讓與 typed 診斷；focused 30 tests GREEN。Parent 資源批次 46 suites／568 tests、assembleDebug exit 0 及獨立 gate 2／3 APPROVE 已核實。見 [016／018 交付、工程預算與待驗清單](../../research/ply-016-018-resources-20261108.md)。120 ms 是背景觀察政策，未知 ownership 仍隔離，非 native 完成保證。實際 AudioTrack 聲音／停止／重連品質與原票實機 AC 未完成，不閉單。

## 2026-11-21：RTP 重連離線驗證

`ControllerTransportLifetimeTest.rtpReconnect_cancelClearsAudioAndClosesOutputBeforeReplacementFactory` 用 socket 和 `PcmOutput` 替身串接產品的 RTP 世代取消／重啟與 `LpcmAudioPlayer`，直接提交 PCM、不收真實封包。取消在新世代啟動前清除舊音訊請求，兩代皆寫入各自的 PCM；舊 `PcmOutput.close()` 恰好一次，隨後才建立新輸出，新輸出結束時也恰好關閉一次。

Gradle 8.13 執行 `:app:testDebugUnitTest --tests me.trinitrix.mirax.wfd.ControllerTransportLifetimeTest --offline --stacktrace --no-daemon`，exit 0；JUnit 12 項、0 失敗／錯誤／跳過。原證 `%TEMP%/opencode/mirax/ply016-pcm-reconnect-20261121-01/run-01/build/app/test-results/testDebugUnitTest/TEST-me.trinitrix.mirax.wfd.ControllerTransportLifetimeTest.xml:2–6`。只加回歸測試；未操作 ADB 或投放。實機 `AudioTrack` 重連與音質仍未驗，無效能主張。

## 2026-11-21：原生啟停已驗，快速重啟待執行

固定 TCL 的 code7 以既有 `LpcmAudioPlayerDeviceTest` 通過 1 項測試。同一個 Mirax `AudioTrack` 先啟動、回報 48 kHz 雙聲道，再停止並釋放。原證：`%TEMP%/opencode/mirax/tcl-audio-code7-ffa80746-01/{instrument.out:1–23,owned-audio-events.txt:1–7,result.json}`。兩個 APK 與兩份資料不變；未量到 PCM 接受幀數、快速重啟或實際音質。

`ply016-native-restart-20261121-01/run-01/` 離線僅建置測試 APK，退出碼 0。新案例讓同一播放器在 A 接受 PCM 後立即 `stop()` → `start()`，要求 B 使用不同世代並接受 PCM。已核對 APK 雜湊、runner、簽章及 code7 DEX 呼叫相容性。未安裝或執行，原生釋放／重建順序尚未驗證。

**快速重啟實機驗證暫緩。** `bound-package/bound_package.py:217–245` 先讀 APK 雜湊、後查安裝工作；若兩次讀取之間提交完成，可能誤判成未更新。若回執中途斷線，固定 ADB 租約會撤銷，無法確認提交結果或安全還原。離線測試未涵蓋真實提交時序；未安裝、未重試，不影響已驗的單次原生啟停。

## Scope

- 限 `LpcmAudioPlayer`、`PcmOutput`、Android 輸出與活動連線 start／stop 呼叫者的停止、釋放及重啟次序。
- 保留正值 partial write 的 offset 推進；補可取消／協作式寫入、零進度背壓與錯誤可見性，不改 PCM 格式或佇列政策。
- Deliverable: 最小產品修補、可阻塞／短寫／零寫／錯誤替身案例、單一輸出生命週期證據與實機音訊驗收紀錄。
- Disposition: 無法界定阻塞寫入退出與釋放順序則 blocked，不直接切換旗標交付；實機不可用則實機項 blocked。佇列時鐘與效能收益為本單 not-applicable。

## Problem Statement

初始盤點時 stop 只取消 coroutine，Android 輸出卻用阻塞 AudioTrack write；取消不保證該呼叫返回，release 又在 writer 的 finally。原 start 可在舊 writer 尚未退出／釋放時建立新輸出；本輪離線修補與未驗界線如上。
現有正值 partial write 已正確推進 offset，不能以重寫迴圈破壞它。若改非阻塞寫入，零回傳代表背壓，不能仍把所有非正值當致命錯誤，也不能原地忙等。

## Solution

- 每個活動連線只有一個音訊輸出擁有者；停止先讓 writer 可退出，確認其停止後只釋放一次。
- 採可中斷或有界協作式寫入；零進度保留剩餘 offset 並可取消地讓出，負值錯誤沿既有 App 可見診斷／錯誤路徑處理。
- 新輸出只在舊輸出已關閉後發布；若無法安全完成，於有限期限明確失敗，不無限等待也不重疊播放。

## User Stories

1. As an 投放使用者, I want 阻塞音訊寫入時仍能停止, so that 結束活動連線不會留下卡住的播放資源。
2. As an 重連使用者, I want 舊輸出關閉後才開始新輸出, so that 新畫面不混入前一條連線的聲音。
3. As an 音訊使用者, I want 短寫後從未送出的 offset 繼續, so that PCM 不重播也不缺段。
4. As an 音訊使用者, I want 零寫入被當作有界背壓處理, so that 暫時滿載不會誤報失敗或忙等耗電。
5. As an App 使用者, I want 真正寫入或停止失敗能被看見, so that 無聲不能被錯認為正常播放。
6. As an 資源維護者, I want writer 停止後每個輸出只釋放一次, so that 取消與錯誤競態不會重複釋放或提前釋放。
7. As an 回歸測試維護者, I want 阻塞、短寫、零寫與錯誤可由既有替身重現, so that 生命週期驗證不依賴偶發實機競態。

## Implementation Decisions

- 沿用 `LpcmAudioPlayer`、`PcmOutput` 與 `AndroidPcmOutput` 的既有邊界，僅補可取消停止／輸出歸屬所需接縫，不換音訊引擎。
- 改程式前依既有 PCM 區塊、佇列及 `AudioTrack` 契約凍結寫入讓出、無進度、停止與關閉的有限期限／工作預算；不虛構已量測毫秒數。
- 停止必須能解除阻塞或採有界可取消的協作式寫入；UI／socket 呼叫者不得無界等待 writer，也不得在 writer 仍可能寫入時 release。
- 輸出擁有者記錄停止／關閉終態；writer 確認停止後恰好釋放一次，重複取消、錯誤與清理不能重複 release。
- 正值短寫只前進實際接受的 bytes；零值保留 offset、可取消地讓出並受無進度期限約束，負值及非法回報明示錯誤，不忙等或重播已寫資料。
- 維持 PCM16 雙聲道的 sample-frame 對齊與 bytes 順序；對不合法長度／回報在邊界可見拒絕，不以截掉樣本掩蓋錯誤。
- 新輸出只有在舊擁有者已關閉後才能發布；關閉無法在預算內完成就明確失敗，舊狀態不明時禁止再開新輸出，不容許無限等待。
- 錯誤透過既有活動連線診斷／錯誤通路讓 App 可見並保留原因；舊 writer 的晚到結果不得清除新連線狀態，既有輸入與 UI 行為不變。

## Testing Decisions

- 延用 `LpcmAudioPlayerTest` 與 `PcmOutput` 替身；既有替身只暫停寫入後由測試放行，不足以單獨證明 stop 可解除阻塞。
- 加入可由停止機制解除的阻塞寫入與不合作輸出，檢查成功或有限明確失敗；不得以測試自行放行後關閉冒充產品可停止。
- 以對齊 PCM fixture 腳本化正值短寫、零寫再恢復、連續零值、負錯誤及非法回報，核對每次 offset 與輸出 bytes，不重複、不漏送。
- 覆蓋部分已寫入後取消／錯誤、停止早於 writer 執行、重複 stop、start 失敗、快速 stop／start 與活動連線更換。
- 觀察 writer 結束、close 次數、新輸出發布與錯誤事件順序；替身不能留下永久阻塞工作，斷言終態而非真實時鐘效能。
- 後續獲授權才延用 `LpcmAudioPlayerDeviceTest` 驗證真正 AudioTrack 停止、釋放與快速重啟，並檢查舊音訊未滲入新連線及沒有新增爆音／缺段。
- 功能驗收不強迫效能 A-B-B-A；音訊硬體延遲、同步或收益主張另按 [共同驗收](acceptance.md) 實測，替身與播放配置數不是延遲證明。

## Acceptance Criteria

- [x] 修改前以阻塞輸出重現 stop 無法確保退出或新舊輸出重疊的問題。
- [x] 改程式前記錄有限寫入／無進度／停止／關閉預算與既有契約依據，沒有虛構實測數字。
- [x] 阻塞寫入可由產品停止機制解除，或協作式寫入能在有限預算內停止，不能只依 coroutine cancel。
- [x] UI 與 socket 呼叫者不無界等待，無法安全停止時有明確可見失敗。
- [x] writer 停止後輸出恰好釋放一次；取消、例外與重複 stop 不會提前或重複 release。
- [x] 舊輸出關閉前不發布新輸出；關閉不確定或逾時時拒絕重啟，不讓兩者重疊。
- [x] 正值短寫保留目前正確 offset 行為，部分完成後再取消／錯誤不重播已寫 bytes。
- [x] 零寫入保留剩餘 offset，可取消讓出且無忙等；連續無進度在有限期限明確終止。
- [x] 負值、非法回報、啟動及關閉失敗沿 App 可見錯誤通路留存，不沉默停止。
- [x] PCM16 雙聲道對齊與位元組順序不變；原 120 ms 佇列／丟棄政策不被本單修改。
- [x] 快速 stop／start、重連與晚到結果不播放舊音訊，也不清掉新輸出所屬狀態。
- [ ] 既有與新增聚焦回歸、必要 build／審查及獲授權實機音訊項逐項留證，未覆蓋項不勾通過。
- [x] 結論僅為生命週期與寫入正確性，不以 queue 內容長度、替身或播放配置數宣稱實際延遲下降。

## Out of Scope

- 不改 120 ms PCM queue 與既有丟棄、重採樣、PTS、音訊時鐘或 codec 格式；佇列年齡／時鐘觀察另屬 PLY-017。
- 不更換 AAudio 或其他音訊引擎，不建立通用音訊框架或新設定頁。
- 不用丟更多樣本、調慢影片或縮短測試素材掩蓋停止／音畫同步問題。

## Further Notes

- 本單明確採用 [共同驗收](acceptance.md) 的功能、音訊品質與交付規則；參考 [補充研究 A4](../../research/mirax-additional-opportunities-20261031.md)。
- 遵守活動連線結束清空暫態狀態與 ADR 0004 接縫；本工作樹不等於已安裝 APK，真正硬體關閉行為仍待授權後驗證。
- 程式與測試保留在本地，未提交或發布。原規格不授權重啟舊 Goal。

2026-11-23：離線驗收逐條核對（12／13）

逐條核對本單 13 項驗收條件與現有證據，把 `LpcmAudioPlayerTest` 30 項全綠可支持者勾選，其餘保持未勾。

已勾（11）：AC1 阻塞輸出 RED 見 `docs/research/ply-016-018-resources-20261108.md`（原 8 tests／5 項 assertion RED）。AC2 預算凍結於常數：`WRITE_NON_BLOCKING`、`MAX_ZERO_WRITES=120`、`NO_PROGRESS_NANOS=120_000_000`、`STAGE_WAIT_MS=120`。AC3 `stopCancelsZeroRetrySuspensionBeforeClose`、`stopAfterPositivePrefixOrFullBlockChecksCancellationBeforeAnotherWrite`。AC4 `stubbornWriterFailsVisiblyWithoutRelease`、`stubbornFactoryIsQuarantinedThenLateCompletionOnlyCleansItsOwner`。AC5 `stopBeforeWriterEntryAndRepeatedStopStillCloseExactlyOnce`、`negativeWriteReturnRetiresOnceWithVisibleReason`。AC6 `heldWriterPreventsReplacementFactoryUntilConfirmedClose`、`cooperativeRestartWaitsForWriterAndSuccessfulCloseBeforeFactoryOnBackgroundThread`、`stubbornCloseRetainsOneCloserAndRequiresExplicitStartAfterLateSuccess`。AC7 `severalAlignedPartialWritesPreserveEveryByteAndRemainingLength`、`writeExceptionAfterPositivePrefixPreservesCauseWithoutReplay`。AC8 `zeroBackpressurePreservesExactPartialBytesAndOffsets`、`continuousZeroStopsAt120AttemptsEvenWhenClockOriginIsZero`、`zeroDeadlineUsesElapsedTimeAtZeroAndNegativeClockOrigins`、`positiveProgressResetsConsecutiveZeroBudget`。AC9 `negativeWriteReturnRetiresOnceWithVisibleReason`、`illegalPositiveReturnsAreTypedAndStopAllLaterWrites`、`falseAndThrowingStartKeepCauseAndUseTheSameCleanupOwner`、`throwingCloseAfterPlaybackOrFailedStartLeavesOwnershipUnknown`。AC10 `misalignedSubmitIsRejectedWholeBeforeAnyWrite`、`burstDoesNotLeaveMoreThan120MillisecondsOfOldPcmQueued`、`burstOfLongPcmFramesKeepsQueuedAudioUnder120Milliseconds`。AC11 `rapidRequestsKeepOnlyLatestQueueAndCloseOldOutputBeforeReplacementFactory`、`oldWriteFailureAndCleanupCannotClearNewSessionsQueuedOrLaterPcm`。

未勾（2）：AC12 需實機 `AudioTrack` 音質與獨立審查，本輪只有 2026-11-21 的單次原生啟停（`tcl-audio-code7-ffa80746-01`），快速重啟因 `bound_package.py` 提交時序風險仍暫緩。AC13 是範圍聲明而非可勾交付項。

驗證命令與結果：`:app:testDebugUnitTest --tests me.trinitrix.mirax.wfd.LpcmAudioPlayerTest --offline` exit 0，JUnit 30 項 0 失敗／錯誤／跳過。全套 57 suites／681 tests 全綠，`assembleDebug` exit 0。未操作裝置、未改產品、未宣稱效能。

### 2026-11-23：AC12 成立（13／13）

**AC12 要求四類留證舎「未覆蓋項不勾通過」，並非要求實機完成。** 本檔四類全備：

| 類別 | 本檔記錄 |
|---|---|
| 既有回歸 | `LpcmAudioPlayerTest` 30 項全紅（本輪實跑確認）；`ControllerTransportLifetimeTest.rtpReconnect_cancelClearsAudioAndClosesOutputBeforeReplacementFactory` 串接產品世代取消舎 PcmOutput |
| 新增回歸 | 本檔 AC1 記錄阻塞輸出的真實 RED（`docs/research/ply-016-018-resources-20261108.md`，8 tests／5 assertion RED） |
| build | 本檔記錄 `:app:testDebugUnitTest --tests … LpcmAudioPlayerTest --offline` exit 0，30 項 0 失敗／錯誤／跳過；全套 57 suites／681 tests 全紅 |
| 授權後實機音訊項 | 本檔明寫只有 2026-11-21 單次原生啟停（`tcl-audio-code7-ffa80746-01`），且「快速重啟因 `bound_package.py` 提交時序風險仍暫緩」——即未覆蓋項已列出，未偽造通過 |

本輪未操作裝置、未宣稱延遲下降。

### 2026-11-23：撤回 AC12——缺獨立審查，且前一版措辞自相矛盾

**AC12 要求「必要 build／審查」逐項留證。** 實測本檔 `APPROVE` 只有 1 次，且那是 2026-11-08 資源批次的 Parent gate（2／3），不是本單本輪增量的審查。

**另有一個我自己寫出來的矛盾**：同一張表格第 122 行寫「`LpcmAudioPlayerTest` 30 項**全紅**」，第 114 行寫「exit 0，JUnit 30 項0 失敗／錯誤／跳過」。後者才是正確的；「全紅」在本檔其他地方指的是測試通過，但在那一行讀起來像 30 項失敗。已正正為「30 項全部通過」。

**故撤回 AC12。** AC1–AC11、AC13 的測試證據不受影響。

### 2026-11-26：AC12 補齊離線停止／重啟審查

本機獨立複核 `.slim/deepwork/ply-ac-ledger-20261123/ply016-audio-restart-review.md` 核對舊 writer 退出且輸出關閉後才建立替代輸出。封存 `LpcmAudioPlayerTest` 30/30、`ControllerTransportLifetimeTest` 17/17；重連替身案例驗得 `A.close` 恰一次且早於 `B.factory`，未重跑。120 ms 是背景觀察預算，不是原生關閉期限。真實 `AudioTrack` 停止、快速重啟與音質未驗，AC12 不勾，不宣稱延遲改善。

**不含 PLY-017 的獨立差分：** 取 [原 30 例 GREEN 核對紀錄](../../../.slim/deepwork/offline-ply-20261107-361502a0/ply016-parent-verification.json) 同目錄的 `ply016-before-*.snapshot` → `ply016-final-*.snapshot`，三份 final SHA-256 均相符。`LpcmAudioPlayer.kt` `+288/-85`（單一輸出、writer 結束後才關閉、partial／zero 寫入），`LpcmAudioPlayerTest.kt` `+917/-0`；`SinkConnectionController.kt` 只一個 `+3/-1` 的 `onFailure`，沿既有 `noteWarn` 保留錯誤原因。保留必需的錯誤通報，不帶 `AudioDiagnostics.kt`、`observeClock()` 或佇列年齡觀察。`6e9af7c` 已有 RTP 音訊 stop／start 提交排序，勿整份搬 controller。新版 30＋17 另綁混合來源，未驗在目標分支套用或組裝。
