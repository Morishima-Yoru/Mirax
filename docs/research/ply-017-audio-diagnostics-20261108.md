# PLY-017：音訊年齡、接受量與時鐘診斷

**OFFLINE ONLY，FINAL 3／3 已批准。** integration04 為53 suites／661 tests，零 failures／errors／skipped；功能離線分支已接受，不表示原017整票、24票、goal、實機呈現或效能驗收完成。原 FINAL1／3、2／3 的 FG017-01 退稿、失敗handle與使用者授權 successor 的歷史保留；Parent最終交付審計另行負責。

## 產品範圍

- 真 `LpcmAudioPlayer` 保留一個有界音訊 queue，區塊帶 enqueue 單調時間、有效音訊 PTS 與來源；沒有第二份可消費 queue 或 PCM history。12 個1920-byte區塊只約束排隊內容量，不代表真 age／端到端延遲小於120ms。
- 維持48kHz stereo PCM16、4-byte frames、既有 overflow／partial／zero／錯誤與016 owner／retirement／quarantine 政策。不重採樣、調速、改格式、改影片節奏或增加丟樣本政策。
- `PcmOutput.observeClock()` 是既有 output 上的 optional port，預設 unavailable；同一 retained writer 在 locks 外稀疏觀察，snapshot 不呼叫 native I/O。10秒是已核官方穩定取樣建議的下緣，不是實測最優值或 native completion deadline。
- 實際 Controller 轉交 `pollAudioSample()` 的原始 PCM／PTS／session／source，並在自身10秒 envelope 以目前 connection／generation 與 player session guard 記錄完整 snapshot，包含 `clock.positionReason`。沒有每幀日誌或新 observer worker。
- 音訊 PTS 與 PCM 在同一 queue 配對；legacy `pollAudio()` 消費同一份資料。audio-only flags／prefix／header／marker 檢查失敗時只令 PTS absent，不丟有效 PCM，也不改共用 video parser。

## 量的有效性

| 欄位／關係 | 意義與失效界線 |
|---|---|
| `queuedContentNanos` | 真 queue 內完整4-byte frames的內容時長；不含已 dequeue 的 in-flight 區塊 |
| `oldestQueuedAgeNanos` | 目前仍排隊最舊區塊的單調時間差，不由 queue 容量推測；負 clock origin 本身有效 |
| `inFlightBytes` | 實際 writer 目前區塊的剩餘 bytes，與 queue 內容及 accepted frames 分開 |
| `acceptedFrames`／`acceptedDurationNanos` | 只累加已驗證的實際 write 接受結果；不代表聲音已播放，zero 不重複計數 |
| `lastWriteNanos`／`totalWriteNanos` | write 呼叫經過時間，不是 queued duration、已播放時長或端到端延遲 |
| `sourceReceiptRelation` | 可配對連續來源 PTS 與 write-return 邊界的 deltas；不直接相減90kHz PTS與接收單調時鐘的獨立 origins |
| `outputEpoch` | 僅實際初始化結果回到仍有效 owner 後才可知；pending request token 不是實體 output 存在證明 |
| `clock.outputFramesPerSecond` | 有效遞增 frame/time 配對的局部 rate；可重建 rate 不代表累計 accepted-position mapping 也已恢復 |
| `clock.estimatedPresentedOrCommittedFrames` | 僅有效位置對照內的估計 presented **或 committed** frames，不是人耳聲學呈現 |
| `clock.acceptedNotYetTimestampedFrames`／`clock.acceptedNotYetTimestampedNanos` | 僅同 output／有效 route／可比較累計位置下的 accepted-minus-position 差額，不稱實際未播放音訊延遲 |
| `clock.positionReason` | reset／ambiguous wrap 後保留累計位置對照未知；沒有可靠 explicit relation 或新實體 output，不因兩個遞增樣本恢復 backlog 數值 |
| `sourceOffsetReason`／`avDriftReason` | 沒有共同時基／A/V marker 時保持 unavailable。缺 PTS／硬體 timestamp 不令獨立 queue／accepted accounting 失效 |

硬體 route 只在實際觀察時取樣，不保證即時發現未觀察的切換。Android Adapter 不提供 independently known wrap count；無可靠關係的 low32 下降不猜成回繞。Observer 的錯誤／不可用與生命周期隔離不等於 native 呼叫可以硬取消，未知清理仍可能 quarantine。

## 原始證據與 FG017-01

- 初始觀察接縫與舊70項回歸先分列；原 `red01`／`red02` 的95／23與96／24失敗保留，其中兩個未到達目標 clock rendezvous 的案例明確不算 value RED。`repair01` 的95／96、`red03` 的97／2及初次97 GREEN也保留。
- `red03` 的實體 output epoch、malformed PTS 兩個真 assertion 之後才修補；tests／assertions不變。第一個全量候選為53 suites／655 tests；FINAL1/3仍因 FG017-01 退稿，不能以655通過當作批准。
- FG017-01 新公開案例走真 start→submit→write→observeClock→snapshot：0／10／20／30秒、positions1／0／1／2，每次真接受4 bytes。99 tests中2個 Truth assertion真 RED，expected null／actual2；production仍原E2847242…。
- 最小修補僅 `AudioDiagnostics.kt`，加入 sticky mapping validity與獨立 `positionReason`；原97 tests／assertions逐byte保留，兩個 RED案例及 helper不變，再加 explicit relation／新 output控制，得到5 suites／101 tests零 failures／errors／skipped。
- 四點 replay 的accepted4 frames／83,333ns、queue0、in-flight4 bytes、last write10秒、local rate0.1fps是 **JVM受控向量**，不是實機量值。reset／ambiguity後 cumulative position／backlog／duration保持null；可靠 explicit relation與新實體 output可恢復有效 mapping。
- 第一輪Parent核對保留99／2真RED→101 GREEN、原97 tests／helper、162 protected sources及6505舊proofs。當時 `integration03` 的53／659、exit0／1m42s是FINAL2／3退稿候選，不是目前結果。
- FINAL2／3發現 confirmed reset 被未知route／timebase的主要reason遮蔽。第二輪沿相同公開接縫：第二點分別 `route=null, reset=true`、`PcmTimebase.UNKNOWN, reset=true`，103 tests中兩個Truth真值RED於第四點expected null／actual2。共用invalidation獨立保存 `sample.reset`，主要ROUTE_UNKNOWN／TIMEBASE_UNSUPPORTED優先序不變；rate可恢復0.1fps，但無可靠explicit relation／新physical output時position／backlog保持null、`positionReason=RESET`。Android Adapter目前**不發布reset=true**；這是typed-port契約測試，不是重現native故障。
- 第二輪同一完整test檔103 GREEN；原101 tests／helpers／恢復controls逐byte保留。Parent identities／verification兩收據exit0，核164 live＝GREEN＝final、162 protected sources、6604舊proofs、10份原始focused XML及18份runnable snapshots；runner／validator／舊after guard不變。
- 最新 `integration04` 僅一次實際全量：**53 suites／661 tests，零 failures／errors／skipped**；`:app:testDebugUnitTest :app:assembleDebug :app:compileDebugAndroidTestKotlin` exit0／2m13s。Android source task為 **UP-TO-DATE**，重用相容編譯輸出，不是本輪fresh compilation或device execution。177 bound hashes、7 proof bindings、3 public bindings及獨立index draft在該run前後相同；本次批准後僅文件對帳改變doc bindings，未重寫舊manifest。
- 最新未安裝APK SHA256：`5408175288D9AD9E1372DB794ACF52FA9E2371F5064D2045DB4BA0B42F1394C1`，16,689,255 bytes，封存於 `C:/Users/User/AppData/Local/Temp/opencode/mirax/offline-ply-20261107-361502a0/offline-delivery-03/app-debug.apk`。舊659／`8C32765B…`在`offline-delivery-02`、655／`45EDA65B…`在`offline-delivery-01`保留，不是最新候選。

## 原 AC 覆蓋，不代勾原票

以下對照[原規格](../spec/playback-improvement-20261030/17-audio-age-clock-diagnosis.md)第63–74行。這是離線覆蓋與缺口說明，不勾選原checkbox或聲稱整票驗收。

| 原 AC | 已有候選證據／仍缺的量 |
|---|---|
| 12區塊不是age／延遲上限 | 真queue與age分列；本報告明確否定120ms端到端保證 |
| 已知offset／rate | production-used replay與matched deltas，不把獨立clock origins當零偏移或漂移 |
| partial accepted與write耗時 | 真partial／zero offsets和accepted逐次計數，write elapsed另列 |
| 缺PTS／timestamp | 有效enqueue仍可計age／accepted；只令依賴缺失資料的欄位N/A |
| wrap／reset／route／新output | 原replay、四個mapping／恢復controls加兩個masked-reset案例；實際硬體reset／route仍未驗 |
| 單observer／稀疏／release | 同retained writer與session／source revision guards的JVM證據；native資源殘留及硬退出未證 |
| 一次同環境真45秒嘗試 | **未執行／無授權**，沒有本輪來源／版本／route／output實機身分 |
| 至少10分鐘窗口／marker | **目前不可操作**；無本輪長測、共同marker或真漂移觀察，不另建長測平台 |
| 實際age／提交／marker表 | 上述JVM受控向量與字段定義可查；實機age、聲學、marker／drift皆N/A，不能填0 |
| 有證據／無證據的下一步 | 離線分支已獨立3／3批准；native缺量留待另授權，沒有根據就不調音訊 |
| 功能／診斷／效能分列 | 功能有JVM／build證據；native診斷未嘗試；效能未接受、合格A＝0 |
| 保留資料／格式／節奏 | 無新演算法或丟樣本政策；實際音質／完整動態／60Hz品質仍須獲准機器驗收 |

## 最終證據入口與交付界線

- 原始候選與修補報告：[017實作](../../.slim/deepwork/offline-ply-20261107-361502a0/ply017-implementation.md)、[FG017-01](../../.slim/deepwork/offline-ply-20261107-361502a0/ply017-fg01701-report.md)、[FINAL1/3完整退稿](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate.md)。
- 最新Parent原物核對：[來源／保全](../../.slim/deepwork/offline-ply-20261107-361502a0/ply017-fg01702-parent-identities.json)、[RED／GREEN／assertions](../../.slim/deepwork/offline-ply-20261107-361502a0/ply017-fg01702-parent-verification.json)、[661全量XML／APK索引](../../.slim/deepwork/offline-ply-20261107-361502a0/integration04-verification.json)、[FINAL2／3退稿](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate-rereview02.md)、[FINAL3／3 OFFLINE APPROVE](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate-rereview03.md)。
- 最新manifest SHA `9986637600BDCCC5E92CD04DE75BF51D0C7BEFAC8C5216BA690C2CD7B521026B`、log SHA `FB149735BB185CADF1CA72765692CEC32E5E2181C53FA0644430F0CFE5446280`；完整命令與原始索引見[差異／證據](ply-offline-diff-evidence-20261108.md)。
- [24票逐票待驗](ply-offline-handoff-20261108.md)與[共同驗收](../spec/playback-improvement-20261030/acceptance.md)仍適用。內部`.slim/deepwork/`未追蹤；單獨匯出此Markdown不會帶出原始證據。
- 參考機／來源禁令不因工具可用、十天到期或離線批准而恢復；包含唯讀／清理的device/source/ADB/Vanilla/UiAutomator/install/Cast/Windows UI/live hardware/service/NIC/LAN/DNS探測均未授權。未安裝或投放，沒有實機品質／完整輸入／60fps／hard deadline／效能PASS，合格A＝0。兩個合格A、frozen delta、同源單修補ABBA各45秒與至少10分鐘窗口仍按共同驗收，不因017功能完成而縮減。
