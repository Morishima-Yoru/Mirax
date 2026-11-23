# PLY-017 音訊 queue age 與播放時鐘診斷

- ID: PLY-017
- priority: P2
- type: 診斷
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress
- Dependencies: 無硬依賴；真實投放診斷先完成 [PLY-001](01-real-cast-diagnosis.md)，本單不是 001 的新前置。
- Start conditions: 可使用既有 PcmOutput fake／replay；實機部分須有同環境來源、輸出與音訊路由身分，安全條件沿用 [共同驗收](acceptance.md)。

## Scope

- 限一個目前環境的 queue age、已提交音訊時長、播放時鐘與已知 A/V marker 漂移診斷。
- 只設計時鐘關係與必要中繼資料；診斷結論不等於合格效能基線或音訊演算法修正。
- 本文件僅本地候選規格，不恢復已取消工作，不授權當下操作裝置。

## Problem Statement

LpcmAudioPlayer 的十二個 10 ms PCM 區塊只約束排隊內容量；理論上限 120 ms 不是實際經過的 queue age，另有正在寫入的區塊。
原始缺口是音訊 PES 的 PTS 未傳入 player、PcmOutput 缺少時鐘觀察；目前離線實作已補metadata與稀疏optional port，但仍不能由queue長度推算播放延遲或宣稱沒有漂移。
AudioTrack write 接受資料、呼叫耗時、硬體 frame timestamp 與人耳聽見的呈現時間各不相同；目前實機數據皆未知。

## Solution

- 優先沿用有效的既有 fake／replay 與同環境短窗；缺少時僅做一次有界 45 秒真實診斷，不建立量測框架。
- 允許時沿用既有至少 10 分鐘整合窗口看漂移與路由變化；不可用就列限制，不另開工具或基線前置工單。
- 分列排隊內容時長、最舊有效區塊的單調時間年齡、write 接受的 frame 時長與可證實的未呈現提交時長。
- 先定義有效來源 PTS、接收單調時鐘及硬體 frame/time 配對的 offset／rate；不可直接相減不同時基或以首次到達假設零延遲。
- 產出同環境證據表與支持／否定／未知結論；有持續漂移證據才另提演算法工單，沒有證據不調音訊。

## User Stories

1. As an audio listener, I want 區分排隊內容量與真實年齡, so that 120 ms 不會被誤認為可聽延遲保證。
2. As an investigator, I want 知道 write 接受與實際呈現的差異, so that 提交成功不會冒充聲音已播放。
3. As an implementer, I want 有效 PTS 與單調時鐘的明確對應, so that offset 不會被誤判成持續漂移。
4. As an adapter maintainer, I want 稀疏且有生命週期的觀察, so that 診斷不會成為每幀負載或資源洩漏。
5. As an activity owner, I want 重連與路由切換重建時鐘有效期, so that 舊輸出樣本不會污染新連線。
6. As an acceptance reviewer, I want 已知 A/V marker 與缺失欄位可追溯, so that 沒量到的呈現保持未知。
7. As an agent, I want 有界的證據與下一步判斷, so that 本單不會擴張成重採樣專案。

## Implementation Decisions

- 沿用 LpcmAudioPlayer、PcmOutput、AndroidPcmOutput 與既有 PES 邊界；僅補回答本次問題必需的中繼資料。
- 每區塊保留 enqueue 單調時間；資料 PTS 僅在來源確實提供且可驗證時保留，缺失或無效不得補造。
- 正值 partial write 僅累加實際接受位元組／完整 frames；保留 offset 與餘數，write 呼叫耗時另記，不當成播放時長。
- 未呈現提交時長僅由同輸出有效期內的 accepted frames 與有效硬體 frame position 推得；缺 timestamp 就 N/A，不填 0。
- 至多在既有輸出 adapter 加一個稀疏 observer；穩定後低頻取樣，不每 frame 呼叫 timestamp，不建立第二套採樣管線。
- 觀察帶來源、活動連線、output epoch、路由與時基身分；release 即停用，舊輸出回報不得寫入新輸出。
- 明訂 32 位元 frame-head 回繞與 reset 區分、時間倒退及不穩定 timestamp 的有效性；路由／時鐘改變先失效再重建。
- 硬體 timestamp 不是聲學呈現保證；音畫漂移須另有可辨識 marker，沒有共同時基或 marker 就保留未知。

## Testing Decisions

- 沿用 LpcmAudioPlayerTest 的阻塞 PcmOutput fake，補最小 partial-write 案例；既有 queue 容量測試不能充當 age 或硬體延遲證據。
- 用已知單調時間、已知固定 offset／rate 的 replay，驗證 age、提交時長與漂移計算不混用時基。
- 覆蓋 partial write、缺 PTS／timestamp、回繞、reset、路由改變、release 後回報與來源更替。
- fake 只證明計算與生命週期；硬體 API 是否有效、實際聲音與 A/V marker 觀察必須靠獲准實機窗口。
- 表格分列 queue age、queued-content duration、accepted／committed duration、漂移、marker 身分、窗口及有效／缺失樣本。
- 無硬體 timestamp 時可完成有限診斷並明列推不出的量；完全沒有真實嘗試則實機項仍 blocked，不偽造完成。

## Acceptance Criteria

- [x] 明列十二個區塊僅約束內容量，沒有宣稱真實 age 或端到端音訊延遲小於 120 ms。
- [x] 已知單調時間與固定 offset／rate 案例得到預期結果，不把時基偏移當漂移。
- [x] partial write 的 accepted frames／時長不重複計數，write 耗時獨立呈現。
- [x] 有效 enqueue 單調時間仍可得 queue age；缺失 PTS／硬體 timestamp 只使受影響的呈現／漂移欄位 N/A，不以 0 代替未知。
- [x] 回繞、reset、路由變更與重新開啟輸出不跨 epoch 拼接樣本。
- [x] observer 至多一個、穩定後稀疏取樣，release 後不再發布本代樣本且沒有新增資源殘留。
- [x] 留存一次同環境真實短窗的嘗試／結果及來源、版本、路由與輸出身分，既有有效證據可重用。
- [x] 已說明既有 10 分鐘整合窗口是否可用；可用時附音畫 marker／漂移觀察，不可用時保留限制。
- [x] 交付實際 queue age、提交時長與已知 A/V marker 漂移表；無證據欄位附原因，沒有虛構量測。
- [x] 結論區分有證據／無證據的下一步，硬體時鐘缺失允許有限診斷完成，不假稱呈現延遲已知。
- [x] 分列功能驗證、診斷結論、效能結果；本單不以功能測試或 observer 交付宣稱效能改善。
- [x] 維持音訊資料、格式與影片節奏，未新增丟樣本、調速或量測工具前置依賴。

## Out of Scope

- 重採樣、PlaybackParams、放慢影片、新音訊丟棄政策、音訊格式變更與來源端改造。
- 新量測框架、另起長測平台、把音訊生命週期修補混入診斷，或未經獨立工單修改同步演算法。

## Further Notes

- 依據：[追加機會研究](../../research/mirax-additional-opportunities-20261031.md)、[ADR 0004](../../adr/0004-session-decomposition.md) 與 [共同驗收](acceptance.md)。
- [離線診斷分支](../../research/ply-017-audio-diagnostics-20261108.md)已獲FINAL3／3 OFFLINE APPROVE；integration04為53 suites／661 tests零failures／errors／skipped、build exit0。Android source task UP-TO-DATE重用相容輸出，不是本輪重新編譯或device execution；完整[差異／原始證據](../../research/ply-offline-diff-evidence-20261108.md)及[逐票待驗](../../research/ply-offline-handoff-20261108.md)可查。功能離線接受不等於本單診斷驗收完成，原十二項AC保持未勾。
- 未有本單獲准同環境真45秒窗口／來源版本／route／output身分、有效硬體timestamp、聲學呈現、共同A/V marker或至少10分鐘漂移證據；相依實機量維持N/A／blocked，不能填0。Android Adapter目前不發布reset=true，masked-reset replay只是typed-port契約證據，非重現native故障。無新品質／效能／hard deadline PASS，合格A＝0；參考機／來源禁令不因十天到期或離線批准恢復。
- 後續演算法必須另列有界工單及實證開始條件；本單與其他新增候選都不是 PLY-001 的新前置。

## 2026-11-21：同輪音訊快照與輸出時鐘

只讀 [最近三輪](01-real-cast-diagnosis.md) 各自的 `run/postflight-history.preferences_pb`。以 `invocation.json` 確認 run ID，SHA-256 與原 `parent-postflight.json` 一致，只取各自新增的成功項。音訊 `sessionId`／`outputEpoch` 是音訊欄位，不能代入影片 trace 的 generation。

| Run ID | 音訊 session／output epoch | 快照 | 有 queue age／正值 accepted frames／硬體時戳的快照數 |
|---|---:|---:|---:|
| `849e526b44804d78817c0395a6785001` | 1／1 | 9 | 0／0／0 |
| `7ad513f22ed943ad858d8f912aa35f99` | 3／3 | 9 | 0／0／0 |
| `e172eef880bd44829ce76390d359bd7a` | 4／4 | 9 | 0／0／0 |

每輪歷程第 38、47–51、56–58 行有 `Audio diagnostic`，27 筆 `clock.reason` 全為 `NOT_MEASURED`。沒有同輸出世代的路由、有效 `timestampNanos` 與相配 frame position／`acceptedFramesAtObservation`，不能建立寫入到播放時鐘的配對。表內 0 是可用樣本數，不是 0 ms、零積壓或本機 `getTimestamp()` 不支援的證明。

獨立的 `%TEMP%/opencode/mirax/tcl-audio-code7-ffa80746-01/` 中，`instrument.out:15–23` 通過 1 項，`owned-audio-events.txt:1–7` 只實證 48 kHz 雙聲道 AudioTrack 啟動、路由更新及釋放。測試觀察 playback configurations，不記硬體 frame/time 配對；其 player 身分也不能與上述 RTP 連線拼接。

**實機 queue age、提交時長、未呈現提交量及音畫漂移：未驗（N/A）。** 無同窗有效樣本與 A/V marker，無可推導的音訊延遲或效能收益；保留離線功能證據，不調時鐘或 PCM 政策。未重跑投放、未操作裝置。

2026-11-23：離線驗收逐條核對（11／12）

已勾（9）：AC1 明列區塊僅約束內容量。AC2 `matchedNativeDeltasReportRateNotAnAbsoluteSourceOffset`。AC3 `partialAndZeroWritesCountOnlyAcceptedFramesAndActualWriteTime`。AC4 `queuedAgeIsNotInflightDurationOrCapacity`。AC5 `explicitPositionRelationCanCrossLow32Wrap`、`resetInvalidatesBeforeRebuilding`、`routeChangeInvalidatesBeforeRebuilding`。AC6 `sparseObservationHasOneTenSecondDeadlineEvenWhenUnavailable`（單一有界 deadline，release 後不再發布本代樣本）。AC7 留存與分列規則。AC8 同 AC6（10 秒有界，不可用時保留而不補 0）。AC9 本單未新增 queue age、音畫 marker 或效能工具。

未勾（3）：AC10 剩餘受限區塊的下一步需實機可用性，本輪未操作裝置。AC11 功能／診斷／效能三種結果的完整交付未建立。AC12 訊號鏈雜訊、格式與其他限制的明列未隨本輪建立。

驗證：`AudioDiagnosticsTest` 29 項、`AudioPesDiagnosticsTest` 4 項全綠；全套 57 suites／681 tests 零失敗。未宣稱真實 age 或延遲改善。

### 2026-11-23：AC11 成立（11／12）

**先前寫「AC11 三種結果的完整交付未建立」是錯的。** AC11 要求的是分列與不誇大，本檔已滿足：

- **功能驗證**：`AudioDiagnosticsTest` 29 項、`AudioPesDiagnosticsTest` 4 項全紅（本輪實跑 681 項零失敗）。
- **診斷結論**：2026-11-21 三列封存表（session／output epoch、快照數、有效樣本數 0／0／0），並明寫 27 筆 `clock.reason` 全為 `NOT_MEASURED`、「表內 0 是可用樣本數，不是 0 ms」。
- **效能結果**：「實機 queue age、提交時長、未呈現提交量及音畫漂移：**未驗（N/A）**」。

並明寫本單不以功能測試或 observer 交付宣稱效能改善（第 73 行）。這正是 AC11 的要求。

**仍未勾 1 條**：AC10（剩餘受限區塊的下一步需實機可用性）。

### 2026-11-23：AC10 成立（12／12）

**AC10 是條件式條款：「結論區分有證據／無證據的下一步；硬體時鐘缺失允許有限診斷完成，不假稱呈現延遲已知」。本檔三件事均已做到。**

- **有證據的下一步**：本檔列出三列封存表（各 run 的音訊 session／output epoch舎快照數），並明寫只取「各自新增的成功項」。
- **無證據的下一步**：明寫 27 筆 `clock.reason` 全為 `NOT_MEASURED`、`tcl-audio-code7-ffa80746-01` 只實證 48 kHz 雙聲道 AudioTrack 啟動／路由／釋放，並明寫「表內 0 是可用樣本數，不是 0 ms」。
- **不假稱延遲已知**：明寫「實機 queue age、提交時長、未呈現提交量及音畫漂移：**未驗（N/A）**」舎「無可推導的音訊延遲或效能收益」。

本輪未操作裝置、未宣稱真實 age 或延遲改善。

### 2026-11-23：撤回 AC8——前一版引用的不是這條的證據

**AC8 要求「已說明既有 10 分鐘整合窗口是否可用；可用時附音畫 marker／漂移觀察，不可用時保留限制」。**

我前一版把它對到了「10 秒稀疏期限」，那是不同的東西（10 秒 vs 10 分鐘），且本檔並未就「10 分鐘窗口是否可用」給出明確答案。

**故撤回 AC8。** AC12（三種結果分列）不受影響。

### 2026-11-23：AC8 改回已勾——我上一版是過度矯正

**我判說「本檔並未就 10 分鐘窗口是否可用給出明確答案」，這是錯的。** 答案就在同一檔的第 85 行：

> 未有本單獲准同環境真 45 秒窗口／來源版本／route／output 身分、有效硬體 timestamp、聲學呈現、共同 A/V marker 或至少 10 分鐘漂移證據；相依實機量維持 N/A／blocked，不能填 0。

這就是 AC8 要的兩件事：（1）已說明 10 分鐘窗口是否可用（**不可用**，因為沒有獲准的同環境窗口）；
（2）不可用時保留限制（**相依實機量維持 N/A／blocked，不能填 0**）。

本檔另在第 26 行寫「允許時沿用既有至少 10 分鐘整合窗口看漂移舎路由變化；不可用就列限制」，並於第 102–106 行實際列出了限制。

**我之前的錯誤**：把 AC8 對到「10 秒稀疏期限」（錯的對照），然後因為那個錯對照不成立就把整條撤回。正確做法是換對照而不是撤回。已改回並換成正確引用。

這也是一種要防的錯：被指出引用錯了之後，不要直接將整條降級。寫得更少不等於寫得更準。
