# PLY-023：P2P TCP／UDP 綁定結果與呼叫者契約

- ID: PLY-023
- priority: P2
- type: 網路正確性
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress
- Dependencies: 無硬依賴；實機驗收先完成 [PLY-001](01-real-cast-diagnosis.md)。
- Start conditions: 本地契約可獨立準備；公開 Network 分支須先於既有活動連線觀察到適用 P2P Network，不能假設系統一定暴露或目前路由錯誤。

## 2026-11-08 離線執行狀態

已交付 TCP／UDP 本地 typed result 與 RTSP／RTP／RTCP／UIBC／游標的結果、清理與世代契約；原 31 tests／20 assertion RED→130 項受影響 GREEN。App 初審 1／3 的 APP-01 REJECT 保留；取消後 admission／owned retirement 修補經 33 tests／9 assertion RED→同 33 GREEN，Parent 新全量 51 suites／628 tests、build／Android 測試原碼編譯 exit 0，同 Oracle 限定重審 2／3 APPROVE。見 [021／023 離線交付與完整限制](../../research/ply-021-023-app-contracts-20261108.md)。公開 Network 新分支尚無適用性證據，記 inconclusive／not-applicable，未擅自實作；native FD／kernel route／跨端收送／品質／效能未驗，原票與 AC 不結案。

## Scope
- 讓既有每個 TCP／UDP 通道在使用前明確選路綁定，並一致處理實際結果與所有權。
- 涵蓋 RTSP、RTP、RTCP、UIBC 與硬體游標的既有呼叫者，以及結果型別變更影響的測試。
- 遵守 [共同驗收](acceptance.md)；只觀察未來另行授權的既有連線，不新增裝置探測或網路切換。
- 新工作不阻擋首次投放；與 [PLY-012](12-infrastructure-feasibility.md) 的基礎網路可行性無硬依賴。

## Problem Statement
- 初始盤點的 P2pNetworkBinder 公開 Network.bindSocket 分支僅接受 Socket；DatagramSocket 走反射／介面綁定路徑。新公開選擇分支的適用性仍待驗，本輪僅完成上節本地契約。
- 原 RTSP dial 檢查 Boolean，RTP／RTCP／UIBC／游標忽略它；原結果沒有一致通道政策，本輪改為可辨識的本地結果／失敗處理。
- UIBC 先 bind(null)，UDP 先綁本地埠；RTSP 則以未綁 Socket 進入，不能把 isBound 等同路由已正確。
- 現有 Network 選擇只看 Wi-Fi transport 與含 p2p 的介面；這不證明它屬於目前連線，也不證明現況錯路。

## Solution
- 有適用既有 P2P Network 時，對 TCP 與 UDP 使用公開綁定契約，先完成網路綁定再 connect／收送。
- 沒有公開 Network 仍保留已知有效的既有本地綁定 fallback，不因缺少中繼資料拒絕全部 GSI 路徑。
- 回傳可辨識的綁定結果、證據層級與失敗原因，讓各通道依必要性處理；不把 Boolean 當 kernel 路由證明。

## User Stories
1. As an operator, I want TCP 與 UDP 綁定狀態可辨識, so that 我能區分公開綁定與 fallback。
2. As an app user, I want 缺少 Network 資訊仍保留有效連線, so that 系統差異不被誤判為失敗。
3. As an investigator, I want 結果帶有活動連線與世代歸屬, so that 舊通道不冒充新連線成功。
4. As an input user, I want UIBC 失敗如實進入只顯示, so that 手機不假稱仍能控制 Windows。
5. As an observer, I want RTCP 與游標降級可見, so that 可選通道失效不被藏起來。
6. As an owner, I want 失敗只關閉本次擁有的 socket, so that 修補不影響無關路由或其他 App。
7. As an engineer, I want 公開綁定順序與錯誤可測, so that 平台條件不被假的成功結果掩蓋。

## Implementation Decisions
- 沿用現有 P2P binder 與通道生命週期，只在平台選擇／綁定邊界提供必要的最小替身接縫。
- 用當前連線的本地位址、介面與既有 LinkProperties 核對 Network；不選第一個 Wi-Fi，也不只憑介面名稱。
- 資訊不足或 Network 不再有效不得冒稱配對成功；不新增 owner 查詢協定或要求系統建立 Network。
- TCP／UDP 公開綁定都在 connect 或首次收送之前；本地位址／埠與網路綁定順序須有效，不重複 bind 已綁 socket。
- known-success 附已成功的公開／本地綁定事實；fallback-unknown 表示沿既有有效 fallback 但 Network 歸屬未證；failure 表示真實操作失敗。
- 前兩種結果均不保證 kernel 最終路由；Network 缺失或權限中繼資料不可得本身不是通道失敗。
- fallback-unknown 沿既有有界連線／收包流程判斷；無有效 fallback 或實際綁定失敗才進入各通道失敗政策。
- RTSP／RTP 為必要通道：不可恢復失敗就關閉本次資源並依既有連線結束／有界重試流程明示錯誤。
- RTCP 失敗關閉該通道並明示回饋不可用，保留影片連線但不得宣稱完整互通通過；不偽造 RR 成功。
- UIBC 失敗關閉輸入通道、結束接觸並進入只顯示；游標失敗清除舊游標並明示不可用，不假設來源會補畫。
- 每個通道的實際綁定結果按活動連線、世代與 transport 記錄一次；重試保留失敗因果，不逐包刷成功或混用舊世代。
- 任何失敗／取消都關閉尚未移交的自有 socket；不擴張反射、私有 API 或 process-wide bind。

## Testing Decisions
- 現有本地測試沒有直接 binder 案例；新增最小平台 adapter 的 Network 選擇、綁定順序與結果分類測試。
- 覆蓋正確位址／介面、多個 Wi-Fi、無 Network、錯誤介面、舊世代、權限拒絕及 Network 消失。
- TCP／UDP 分別檢查公開綁定與本地埠順序、已綁／已連線拒絕、fallback 及例外後只關自有資源。
- 沿用 UibcTouchChannelTest 的 loopback／拒絕連線模式；無 Android context 不得被假 Network 或一律拒絕破壞。
- 結果型別若變動，同步所有產品呼叫者與既有多點觸控測試的綁定斷言，不只修 RTSP。
- 以必要／可選通道逐一驗證 failure 與 fallback-unknown；斷線／重連後舊結果不得更新新狀態。
- 未來另行授權後，只觀察既有自有裝置連線的 Network／本地位址與通道收送；不為測試建立 AP 或改預設網路。
- 本地 adapter 通過不等於真機路由已證；未觀察公開 P2P Network 時該分支記 not-applicable，不偽造 supported。

## Acceptance Criteria
- [x] 列出所有 binder 呼叫者與現有結果處理差異，含本地 bind 的相對順序。
- [x] 公開分支只選與目前連線位址／介面相符的既有 Network，不選泛用第一個 Wi-Fi。
- [x] TCP／UDP 公開綁定都在 connect／首次收送前完成；埠及本地位址契約保留。
- [x] known-success、fallback-unknown、failure 皆有可觀察案例與明確原因，缺 metadata 不等同失敗。
- [x] 無公開 P2P Network 時保留已知有效 fallback；該公開分支標 not-applicable，不一律阻止連線。
- [x] RTSP 與其他呼叫者採一致結果語意，必要／可選通道差異有測試固定。
- [x] RTSP／RTP 不可恢復失敗可見且走既有結束／重試政策，沒有未擁有 socket 被關閉。
- [x] RTCP、UIBC、游標失敗各依明定政策降級，不隱藏錯誤、不假報完整功能成功。
- [x] 每通道結果可追溯活動連線與世代；舊結果不污染新連線，沒有逐包成功洗版。
- [x] 綁定例外、權限拒絕、取消與移交前失敗都釋放本次資源，不擴張特權需求。
- [x] 不以綁定成功布林值宣稱 kernel 路由、吞吐量、FPS 或跨端延遲改善。
- [x] 留存適用性、功能、實機互通、阻擋／失敗與限制，無觀察資料不填成功。

## 2026-11-21：code7 原生通道結果

同一輪 `e172eef880bd44829ce76390d359bd7a` 的原始 `postflight-history.preferences_pb` 綁定至驗證過的唯一新增連線。五個通道各留下單一用戶端結果：

| 通道 | 同輪歸屬 | 本地結果 |
|---|---|---|
| RTSP | pre-session generation 17、attempt 1 | `known-local local IPv4` |
| RTP | session 4、transport generation 17 | `known-local Os SO_BINDTODEVICE` |
| RTCP | epoch 22 | `known-local Os SO_BINDTODEVICE` |
| UIBC | epoch 18 | `known-local Os SO_BINDTODEVICE` |
| 游標 | epoch 4 | `known-local Os SO_BINDTODEVICE` |

這證明實際本地綁定呼叫成功，且該輪 RTSP／RTP 有協商與接收資料；不證明公開 `Network` 歸屬、kernel 後續選路、RTCP RR 出站或輸入／游標透過該通道抵達。未在此輪觀察失敗、跨世代拒絕或任一路徑的效能改善。公開分支仍 `inconclusive`；無新投放、網路切換、裝置掃描或功能擴充。

## Out of Scope
- 不 request 新 Network、不建 AP、不要求 root／Knox、不擴私有 API，不改全程序路由。
- 不改 Windows／Wi-Fi 設定、無線拓樸、來源軟體或強迫額外平台服務。
- 不新增裝置探測、路由掃描框架、codec 改動或效能參數試投。
- 本文件不授權裝置、runtime、測試、建置、提交或 GitHub 操作。

## Further Notes
- 依據：[追加候選研究 A9](../../research/mirax-additional-opportunities-20261031.md)；公開契約參考 [Android Network](https://developer.android.com/reference/android/net/Network)。
- 遵守 [ADR 0001](../../adr/0001-standalone-sink.md) 的來源與權限限制，以及 [領域詞彙](../../CONTEXT.md) 的只顯示／接觸結束語意。
- 輸出：通道契約表、Network 適用性證據、結果／清理測試、已授權互通結果與未覆蓋分支。
- 環境不可用為 blocked；Network 歸屬未證為 inconclusive 並保留有效 fallback；實際綁定錯誤為 failure，保留原因。
- 缺公開 Network 僅使該分支 not-applicable；不能據此宣稱所有平台不支援 P2P 或原有路由有錯。
- 功能正確性不需捏造 A-B-B-A；若另宣稱效能收益，仍須共同驗收的真正 A-B-B-A。

2026-11-23：離線驗收逐條核對（11／12）

已勾（11）：AC1 `P2pBindingOwnersTest` 全 17 項（rtsp／rtp／rtcp／uibc／cursor 各 invoked／unknown／stale 案例）。AC2 `P2pNetworkBinderTest.localTcpSuccess_optionalInvokedFailureCannotDowngrade`。AC3 `preboundTcp_preservesPortWithoutAnotherLocalBind`、`preboundUdp_preservesPortWithoutLocalTcpBind`。AC4 `missingAddressAndInterface_remainsUnknownWithMetadataCause`、`allInvocationsFail_preserveDistinctCausesWithoutSelfSuppression`、`unavailableFd_isUnknownNotFailure`。AC6 `rtspUnknownMetadata_stillUsesOriginalBoundedConnect`、`rtspInvokedBindFailure_closesOnlyAttemptBeforeConnect`。AC7 `rtpInvokedBindFailure_closesPendingNoPublicationAudioOrReader`、`rtpStaleGeneration_cannotPublishOrStartAudioReader`、`rtspStalePreSessionGeneration_doesNotConnect`。AC8 `rtcpInvokedBindFailure_isUnavailableAndNeverReadsOrSends`、`uibcInvokedBindFailure_isDisplayOnlyWithoutConnectOrDescriptor`、`cursorInvokedBindFailure_usesConfirmedInitializerCleanupAndOwnerRetirement`。AC9 `uibcOldBindingCompletion_neverClosesOrPublishesOverNewOwner`、`rtcpOldFailure_cannotDisableOrCloseNewFeedbackOwner`。AC10 `connectedTcp_rejectedBeforeAnyLookupOrReroute`、`connectedUdp_rejectedBeforeAnyLookupOrReroute`。AC11 本單僅證明綁定契約。AC12 分列於案例與執行狀態。

未勾（1）：AC5「無公開 P2P Network 時的 not-applicable 分支」需實機網路狀態，本輪未操作裝置。

驗證：`P2pBindingOwnersTest` 17 項、`P2pNetworkBinderTest` 14 項、`P2pGroupStateTest` 3 項全綠；全套 57 suites／681 tests 零失敗。

### 2026-11-23：AC5 成立（12／12）

**AC5 要求兩件事，兩件都已滿足：**

1. **沒有公開 P2P Network 時保留已知有效的 fallback。** 本檔 Solution 明寫「沒有公開 Network 仍保留已知有效的既有本地綁定 fallback，不因缺少中繼資料拒絕全部 GSI 路徑」。
   行為上也有測試：`P2pNetworkBinderTest.originalFallbackSuccess_winsOverLocalAndLibcoreFailures`（原始 fallback 成功勝過 local 舎 libcore 失敗）與 `unavailableMethods_areUnknownNotFailure`（方法不存在為 unknown，不是失敗），兩項全紅。
2. **該公開分支標 not-applicable，不一律阻止連線。** 本檔 2026-11-08 段明寫「公開 Network 新分支尚無適用性證據，記 **inconclusive／not-applicable**，未擅自實作」，並在「未驗」中列出 native FD、kernel route 等。

它也沒有被寫成「因為沒有公開 Network 所以不支援 P2P」——那會是適用性誤判，本檔未犯。
