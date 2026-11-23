# 投放改善：本地工單索引

**最新離線執行（2026-11-08）**：使用者已將目標明確替換為完成可預先實作項；參考機及來源權限仍收回，十天到期不自動恢復。[003 廠商中立選型](../../research/ply-003-vendor-neutral-20261107.md)、[007 RTCP 報告](../../research/ply-007-rtcp-report-20261108.md)、[006 無損分組](../../research/ply-006-uibc-batching-20261108.md)、[016／018 資源生命週期](../../research/ply-016-018-resources-20261108.md)、[017 音訊診斷](../../research/ply-017-audio-diagnostics-20261108.md)及[021／023 App 本地契約](../../research/ply-021-023-app-contracts-20261108.md)離線分支已接受。最新integration04為 **53 suites／661 tests**，零failures／errors／skipped，unit＋assembleDebug＋Android source task exit0／2m13s；Android source task **UP-TO-DATE**重用相容輸出，非fresh compilation或device execution。FINAL3／3 **OFFLINE ONLY APPROVE**，原兩份REJECT保留；合格A＝0，原票／goal／實機品質／效能不因批准完成。見[24票逐票待驗](../../research/ply-offline-handoff-20261108.md)與[差異／命令／原始證據](../../research/ply-offline-diff-evidence-20261108.md)；Parent最終交付審計另行負責。

**歷史App／資源批次與最新APK**：App初審APP-01 REJECT／617-test input、真取消／替換RED後限定2／3 APPROVE保留；App628／APK `64D992955FF02035D7B7D6EA2616616D16253D69041A4C95A88428ED832A8CB9`與資源RG-01／568／`E022F3981BFC9C273137C872AC1069E8143AE470B2C0D3C45A4078A185393F14`均為歷史。最新661候選未安裝APK為 `5408175288D9AD9E1372DB794ACF52FA9E2371F5064D2045DB4BA0B42F1394C1`（16,689,255 bytes），封存offline-delivery-03；舊655／659兩退稿候選另存offline-delivery-01／02。公開Network、native UI／route／reset／音質／完整輸入／60fps／效能／hard deadline未驗，原票不閉單；既有001／002／013與R1/native01歷史不重跑。

**歷史執行（2026-11-01）**：全24票新Goal執行中。PLY-001維持診斷結案；本輪已證實真正native Connect、45秒素材自然播放、可見影片層及M3/M4的1920×1200@60。002／003碼審、364項回歸及build通過，但必要輸入／品質與個別AC未齊，尚未結案；013開始離線有界設計。合格A仍0，沒有播放效能收益。見 [002／003執行證據](../../research/ply-002-003-execution-20261101.md)。這不是目前候選或來源可用性的重新驗證。

建立：2026-10-30；整理完成：2026-10-31。狀態：規格已拆單，按使用者明確離線授權執行。僅本地，不建立 GitHub issue；本索引本身不構成建立／恢復 Goal 或操作實機的授權。
依據：目前工作樹（HEAD 4aa117c，包含既有未提交修改）、本次程式／官方規格研究與既有領域文件；不是手機現況或實測收益證明。

## 開工決策

[首輪決策與偏離門檻](kickoff-decisions.md)：使用者已確認先交付一項實測播放改善及共同驗收證據界線。queue 滿載、軟解後備、動態格式縮減僅於對應修補要採用時再確認，均不阻擋首次真實投放；本確認不恢復舊 Goal。

## 工作原則

- 共 24 張工單，包含 12 張原工單與 12 張追加工單。每張的 ready-for-agent 是**本地規格分流標記**，不是已發布標籤、已驗收或立即操作裝置的授權。
- 全部遵守 [共同驗收契約](acceptance.md)。實作前先解決依賴與該單的開始條件；條件不成立則記 blocked 或 not-applicable，不憑假說修改產品。
- 第一項執行工作是 PLY-001 的真實投放，不是 Host19。產品實作優先 002，再由證據選 004 或 005；006 可獨立準備，不與影片改動混入同一 A/B。
- 001 的診斷完成不等於合格基線；010–012／024 的可行性結論不等於功能交付。沒有跨端量測就不宣稱跨端延遲下降。
- 來源裝置仍使用原生 Windows 投放；不安裝來源 encoder／驅動／服務，不改顯示拓樸。目標保持 1920×1200@60、完整動態與畫質。

## 工單

| ID | 優先序／類型 | 工作 | 依賴 |
|---|---|---|---|
| PLY-001 | P0 診斷 | [首次真實投放與瓶頸歸屬](01-real-cast-diagnosis.md) | 無 |
| PLY-002 | P0 功能 | [互動投放尊重 60Hz 偏好](02-60hz-contract.md) | 無；實機驗收先做 001 |
| PLY-003 | P1 功能 | [AVC 能力與硬解選型一致](03-hardware-avc-selection.md) | 001 |
| PLY-004 | P1 效能 | [RTP 接收與 codec 等待分離](04-receive-decode-isolation.md) | 001、002；需本地阻塞證據 |
| PLY-005 | P1 效能／正確性 | [PTS、呈現佇列與有效幀保存](05-pts-presentation-queue.md) | 001、002；需時間戳或 burst 證據 |
| PLY-006 | P1 功能／成本 | [一般觸控與 S Pen 無損批次傳送](06-uibc-lossless-batching.md) | 無；實機驗收先做 001 |
| PLY-007 | P1 協定正確性 | [真實 RTCP jitter 與收包統計](07-rtcp-report-accuracy.md) | 無；實機驗收先做 001 |
| PLY-008 | P2 恢復 | [有界 RTP 重排與參考鏈恢復](08-rtp-loss-recovery.md) | 001、007；需亂序／遺失證據 |
| PLY-009 | P2 互通 | [格式變更與能力廣告一致](09-format-capability-contract.md) | 001、002、003 |
| PLY-010 | P3 可行性 | [HEVC 原生投放互通決策](10-hevc-feasibility.md) | 001、003 |
| PLY-011 | P3 可行性 | [GPU 靜態高保真色度重建決策](11-gpu-color-feasibility.md) | 001 |
| PLY-012 | P3 可行性 | [MS-MICE 基礎網路投放決策](12-infrastructure-feasibility.md) | 001；需無線鏈路限制證據 |


## 追加工單：其餘改善候選

以下涵蓋 [追加研究 A1–A10](../../research/mirax-additional-opportunities-20261031.md)。游標資源／生命週期與位置成本分單；純日誌效果與疊層排版分單，避免把不同因果混進同一修補。

| ID | 優先序／類型 | 工作 | 硬依賴／開始條件 |
|---|---|---|---|
| PLY-013 | P1 功能／恢復 | [AVC 參數集生命週期](13-avc-parameter-set-lifetime.md) | 無硬依賴；分送設定／重建 fixture |
| PLY-014 | P1 協定正確性 | [RTSP 交易所有權](14-rtsp-transaction-ownership.md) | 無硬依賴；CSeq／PAUSE 回歸 |
| PLY-015 | P2 可靠性 | [控制派送公平性與 owner 等待](15-control-dispatch-fairness.md) | 014；連續資料／owner 停住案例 |
| PLY-016 | P1 音訊正確性 | [可取消音訊輸出生命週期](16-audio-output-lifecycle.md) | 無硬依賴；阻塞／短寫／重啟 fixture |
| PLY-017 | P2 診斷 | [音訊資料年齡與播放時鐘](17-audio-age-clock-diagnosis.md) | 無硬依賴；實機先 001 |
| PLY-018 | P1 安全／正確性 | [游標資源邊界與世代](18-cursor-resource-lifecycle.md) | 無硬依賴；封包／舊回呼案例 |
| PLY-019 | P2 效能 | [游標純位置排版成本](19-cursor-position-cost.md) | 001、018；有效游標流量與成本證據 |
| PLY-020 | P2 效能 | [snapshot 穩定子投影快取](20-snapshot-projection-cache.md) | 無硬依賴；配置／主緒成本證據 |
| PLY-021 | P2 功能／成本 | [純日誌避開完整產品效果](21-log-only-effects.md) | 無硬依賴；確認 log-only 語義 |
| PLY-022 | P2 功能／成本 | [除錯疊層幾何不變時減少排版](22-debug-overlay-layout.md) | 無硬依賴；同幾何排版重現 |
| PLY-023 | P2 網路正確性 | [P2P TCP／UDP 綁定契約](23-p2p-socket-binding.md) | 無硬依賴；公開 Network 分支需適用性 |
| PLY-024 | P3 可行性 | [電源／CPU／顯示提示決策](24-platform-hints-feasibility.md) | 001；排程／熱／cadence 限制證據 |

- 追加單一律不是 PLY-001 的前置。013／014／018 是優先準備的正確性工作；016 視音訊停止症狀排入，仍不取代首次真實投放。
- 無硬依賴只表示可先做離線重現，不免除該單的開始條件與共同實機驗收。功能單不以兩個合格 A 為修正語義缺陷的前提；效能宣稱仍遵守 A-B-B-A。
- A1→013、A2→014、A3→015、A4→016、A5→017、A6→018／019、A7→020、A8→021／022、A9→023、A10→024。017 為有界診斷，024 為決策；兩者都不是重新建立量測框架。
- 整合順序：013 與 003／004／005／009 共用 AVC 生命週期；014／015 與 009 共用控制面；016／017 共用音訊邊界；018／019 與 006／009 共用畫面／輸入呼叫者；020／021／022 共用 UI 狀態邊界。可能碰到同檔或同呼叫者的實作串行整合，每個 A/B 只比較一單，不要求全部先完成。

依賴為無循環圖。004、005、009 都會碰解碼／活動連線，不同時改同一工作樹；003 與 002 的能力廣告變動同樣串行整合。004、005、008 的上限校準屬各單內的資料步驟，由執行者用既有合格 A 完成並在改程式前凍結，不要求使用者猜常數、不再建立工具工單；資料不足則明列 blocked，不做無上限實作。研究可以獨立，但不能阻塞首輪投放。裝置只有 parent 操作；相依 build、實測、審查前景等待終態。

## 暫不另外擴單

- PES buffer pool／native 改寫：只有配置、GC 或複製成本實測顯著才另拆，004 不順手重寫 demux。
- snapshot 快取已拆為 020；MotionEvent 歷史採樣仍不擴入 006／020，須另有筆跡品質與成本證據。
- UIBC 過載政策：006 不聲稱解決無限期 TCP 阻塞；不得以丟 MOVE／壓力採樣當作本單收益。
- 音訊時鐘診斷為 017，熱／顯示提示可行性為 024；重取樣、調速、平台 hint 實作尚未開單。長時間整合品質要求保留，不無限擴大 005。
- Latency management、硬體游標、IDR、max bitrate 已有部分實作。009 定義誠實廣告；未證實來源行為前不啟動另一輪參數試投。

## 領域與依據

遵守 [領域詞彙](../../CONTEXT.md) 及 [ADR 0001](../../adr/0001-standalone-sink.md)、[0002](../../adr/0002-visible-picture-axes.md)、[0003](../../adr/0003-picture-scale.md)、[0004](../../adr/0004-session-decomposition.md)、[0005](../../adr/0005-projection-orientation-lock.md)。1920×1200 是本改善工作的測試目標，不取代使用者其他尺寸或 ADR 的原始尺寸需求。
研究來源：[本次程式／協定分析](../../../.slim/research/mirax-protocol-opportunities-20261030.md)。另見 [追加研究](../../research/mirax-additional-opportunities-20261031.md)。研究中的收益皆為候選，不是已實測結論。

## 完成與交付

每單留存：變更摘要、驗收逐條結果、測試命令／實機 run 指標、失敗、未覆蓋風險。需要提交時只做聚焦本地 Conventional Commit，不夾帶繼承修改，不 push。僅改善量測工具不算任何產品效能工單完成。
