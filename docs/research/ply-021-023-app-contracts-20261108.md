# PLY-021／023：App 本地契約離線交付

日期：2026-11-08。[021 純日誌分流](../spec/playback-improvement-20261030/21-log-only-effects.md)與[023 本地綁定契約](../spec/playback-improvement-20261030/23-p2p-socket-binding.md)已通過有效行為 RED／GREEN、Parent 新全量 **51 suites／628 tests**、`assembleDebug`、Android 測試原碼編譯及同一 Oracle 的 App gate **2／3 APPROVE**。這是離線候選交付，不是原票／實機／效能驗收；原 AC 保持未勾選。

## 021：只略過已證明不必要的同步

- `SessionHost` 仍先執行真實 `MiraxSession.handle`。只有 exact `AppendConnectionLog` 且 handle 後 pending effects 為空，才不呼叫完整 commit；正常 snapshot、主畫面 refresh 與診斷／歷程追加保留。
- 所有非 log action、任何非空 effects，包括保留中的 provisioning，都走原完整 commit。沒有依文字／嚴重程度分類，沒有清掉或延後必要效果，也沒有加入 020 投影快取或 022 排版修改。
- 原本的偏好、Wi-Fi、auto-stop、keep-alive、widget、tile、floating ball、owner、advertise、receiver 及一次性效果順序保留。Begin 的非空 host 檢查、commit／refresh 後的 resolver generation、廣告失敗及原 captured receiver command 次序不改。
- 公開 Context 入口與測試共用同一 production `SessionHostImplementation`；internal native Adapter 直接委派原 Android 操作。Recorder 逐次記錄各個實際 native-operation 呼叫，不用假的 commit 一次展開預設計數。
- 一個受控 effect-free log 的原呼叫序列為 13 次，修補後只有一次 refresh。這是方法呼叫數，不是實際寫盤、服務重啟、耗時、FPS 或觸控延遲量測。
- 真實、未修改的 `ConnectionHistoryImpl` 配合檔案型 DataStore，驗完成流程／保存／雙 scopes 關閉後重載、隱藏 debug 文字／警告／失敗與重連 payload。503 次完成流程後保留 500 筆及原順序；診斷 32 筆與單次 200 行界限不變。這不是 App 程序重啟或任意並發寫入證明。

## 023：本地結果與五通道所有權

Binder 回傳 `KnownLocalSuccess`、`FallbackUnknown` 或 `Failure`。前者只表示本地 bind 操作正常返回；metadata／能力不可得且沒有未恢復的實際 bind 失敗，才可沿原流程記 unknown；實際操作失敗且原 fallback 未成功則保留 failure／原因。較早或 optional 操作失敗不覆蓋後來的成功；沒有結果能單獨證明 kernel 路由。

| 通道 | 本地契約 |
|---|---|
| RTSP | 未連線 socket 先綁定；unknown 仍可進原有界 dial。真失敗只清本次 attempt 並沿原可見重試／結束政策。建立 session 前如實標記 generation／attempt，不虛構 trace session。 |
| RTP | 保留本地埠／options 順序；失敗不移交 socket、不啟動 audio／reader，清理 pending 自有資源。 |
| RTCP | 失敗清理尚未移交的 endpoint、明示回饋不可用；保留影片，但不假報 RR ready／完整互通。 |
| UIBC | 保留原 wildcard bind 與 connect 次序；真失敗不 connect／送 descriptor，結束本代輸入並進入只顯示；舊失敗不關新 owner。 |
| 硬體游標 | 真失敗走既有初始化／cleanup helper 與 epoch status／hide；只有 owned close 正常返回才確認清理，未知／卡住清理不獲得重開許可。 |

既有已綁 TCP／UDP 不重複改本地埠；已連線 endpoint 拒絕事後改路由。保留原本地／Libcore／Os fallback 足跡及 optional legacy TCP Network 選擇，沒有擴張反射、process-wide bind 或平台權限。

**公開 Network 分支尚未准入。** 沒有觀察到屬於目前連線的適用 P2P Network；新 TCP／UDP 公開選擇分支記 inconclusive／not-applicable，不假造 supported，也不據此宣稱所有平台不支援或既有路由錯誤。native FD、kernel route 與實際跨端收送仍未驗。

### APP-01 初審退稿與修補

初審 **1／3 REJECT** 發現 Controller 在 binding diagnostic 前算出 stale，取消／替換後仍沿舊值 connect 或移交 RTP，可能覆寫新 owner。真實 production-used 取消接縫取得 9 項 assertion RED 後，最小修補讓 generation begin／cancel、endpoint admission／detachment 共用同一 gate；RTSP 在 connect 前登記實際 endpoint，return／serve handoff 與清理檢查 generation／identity。

RTP 先 claim／detach 再在鎖外 close；原音訊 start／stop、reader launch 只用 inline FIFO 排序非阻塞提交，處理 reentrant 取消／替換，沒有新增 worker、frame／sample queue 或丟棄政策。鎖不跨 native I/O、close、callback 或等待。已准入的 native submission 仍可能在取消後才完成；不宣稱 cancel 返回表示 native I/O 已停止，也不把 11 個受控時序案例說成跨執行緒 stress。

## 證據與身分

| 階段 | 實際證據 |
|---|---|
| 023 原本地契約 | 31 tests／20 項真 assertion RED → focused 31 GREEN；其後 7 suites／130 項受影響回歸 GREEN。原始 before／affordance 與所有失敗保留。 |
| 021 | 6 項真 category assertion RED → 4 suites／146 GREEN；真實 DataStore 保存／關閉／重載與 503→500 界限通過。 |
| APP-01 | 未修 admission 的 production-used affordance 上，4 suites／33 tests 有 9 項真 assertion RED → 同 tests／fixtures 33 GREEN；GREEN 後零 source edit。 |
| 新整合 | Parent 真跑 51 suites／628 tests，零 failures／errors／skipped；`assembleDebug`、`:app:compileDebugAndroidTestKotlin` exit 0。Android tests 未執行、APK 未安裝。 |
| 獨立審查 | 同 Oracle App gate 2／3 限定 APPROVE；Parent 實讀報告與 fresh inputs／raw XML／archives 後承接 OFFLINE 判決。初審 REJECT 與被拒 617-test input 不改判。 |

Parent 核實 171 個 source／route／文件 inputs、4927 個舊 proof、1355 個 APP-01 proof 與全部 51 份完整 XML；舊 APK 亦保留。最新離線 APK SHA256：`64D992955FF02035D7B7D6EA2616616D16253D69041A4C95A88428ED832A8CB9`，17,018,843 bytes，未安裝。Controller SHA256：`A42C390506A9482FE1C1F8B23A952BD0DB59EBD50F1BF622BCE01BEEF8821FE1`；Host SHA256：`0E71934089E161D4BF2AF7853EFE2B20AA7E51404B2000D0ADDC67B59D968571`。

本地 proof root：`.slim/deepwork/offline-ply-20261107-361502a0/`。入口：`ply023-parent-audit01-verification.json`、`ply021-parent-audit02-verification.json`、`ply023-app01-parent-audit01-verification.json`、`app-parent-app01-verification.json`、`app-gate.md`、`app-gate-rereview02.md`、`app-gate-parent-final.json`；原始新 XML 在 `app-parent-app01-full-xml/`。這些是本地封存，不是已發布附件。

## 保留限制與後續機器清單

1. 未來明確重新授權後，驗真 UI refresh／狀態與隱藏診斷、完成／失敗／重連歷程；目前 native Adapter 僅靜態核對。pending-but-canRead=false 無法由現有公開接縫構造，已測 null-read 保留／ack／重試，不偽造私有狀態。
2. 既有 `ShowPressBackAgain` 未處理、廣告失敗 captured receiver 次序，以及歷程 sequential joined lifetimes 非 production startup／concurrent-write 證明等限制不改寫為完成。
3. 023 child 曾漏記最早 budget SHA；Parent 從原授權 payload 重建，與現行 bytes 相同。缺失的歷史觀察未倒填；APP-01 另有真正 pre-edit budget／Parent seals。所有 compile、daemon、fixture、validator 失敗均保留，不算有效功能 RED。
4. 本地端點／取消／移交案例不證明 native bind／connect／close 的硬完成時限。pending bind 可不返回；其他未改 serve cleanup 不構成整個 Controller 任意並發保證。原 startup host probe 已改 native bind-error fixture，不保留 Windows rebind 已測的假象。
5. 實機需另驗適用 Network／位址／介面／路由、RTSP／RTP、協商 RTCP 埠、UIBC 一般觸控／S Pen、硬體游標、縮放／轉向、音訊／畫質／持續 60 Hz 及至少十分鐘最終投放。不新增來源服務／驅動或裝置探測。
6. 合格 A 仍 0；效能未量測／未接受。仍需兩個合格 A、凍結 `delta=max(A-to-A差值,r)`、同源單修補 `A1-B1-B2-A2` 各 45 秒，不能以本批混合功能 build 宣稱效能收益。

本次沒有新的實機／來源／服務／NIC 探測或操作，沒有 commit／push／GitHub 發布；006 早期 fixture 可能經舊 binder 列舉 host NIC 的歷史仍保留於[其獨立報告](ply-006-uibc-batching-20261108.md)，不倒寫全程歷史。參考機／來源授權仍收回，十天到期或本批准均不自動恢復。後續仍須完成 24 票剩餘條件與最終交付審計，不以本頁結束整體 goal。
