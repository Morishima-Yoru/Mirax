# 本輪離線差異、命令與證據索引

**OFFLINE交付證據索引，FINAL3／3已批准。** 最新凍結候選為integration04的53 suites／661 tests零failures／errors／skipped，masked confirmed-reset路徑已修復。批准不含原票／goal關閉、native品質或效能驗收；Parent最終交付審計仍獨立負責。各歷史結果只綁定各自input，原兩份REJECT不覆寫。

## 基線與繼承修改

- 本 goal 是完成可預先完成的實作，不是恢復或完成舊全24票 goal；[舊進度與失敗](../../.slim/deepwork/all-ply-20261101-664f283e/progress.md)保留。
- 工作基線是使用者批准的 `omos/offline-ply-20261107`，HEAD `4aa117ca91bda29ee240f45147a7a82fdd381427` 加原本 dirty／untracked 內容，不是乾淨 HEAD。[基線報告](../../.slim/deepwork/offline-ply-20261107-361502a0/baseline.md)記錄原11個 tracked modifications、15個關鍵hash、44 suites／455 tests／build0及首次選錯離線cache的失敗。
- [原tracked patch](../../.slim/deepwork/offline-ply-20261107-361502a0/baseline-tracked.patch)、[原15個hash](../../.slim/deepwork/offline-ply-20261107-361502a0/baseline-hashes.json)、[原untracked路徑](../../.slim/deepwork/offline-ply-20261107-361502a0/baseline-untracked-paths.txt)是不同保全範圍；沒有聲稱原patch備份全部untracked檔案。
- 全checkout的 `git diff HEAD` 含繼承工作，不能當本goal的可獨立重套patch。沒有為此commit、push、merge、stash、reset或clean；需重現時必須沿該dirty基線與各階段原始before／input snapshots，不能假定clean HEAD可直接建置。
- Parent的[disjoint保全收據](../../.slim/deepwork/offline-ply-20261107-361502a0/delivery-preservation01.json)核15個baseline entries：11個byte-identical，4個已批准delta為Controller／demux／selector／platform-failure test（`3CB16106…`沿003報告與原final receipt）；107個原untracked paths全存在、branch／HEAD相同、index空。兩次metadata準備失敗（漏列已批准test、猜測changed count）保留，非產品RED，未改碼。Default `git diff --check`受既有CRLF影響回2；正確`cr-at-eol`窄檢查的[原log](../../.slim/deepwork/offline-ply-20261107-361502a0/delivery-diff-check02.log)／[exit2](../../.slim/deepwork/offline-ply-20261107-361502a0/delivery-diff-check02.exit.txt)只餘`MiraxSession.kt:701`繼承trailing whitespace，整檔`D3F34DF9…`與baseline相同，未修無關檔案，不宣稱全checkout diffcheck0。

## 新goal的實作邊界

下表是差異定位與已接受範圍，不把共享檔案整份視為未變。017的player／Controller後果及直接callers已由FINAL gate有界審查；不是只靠先前phase批准盲目承接。

| 工單 | 最小產品邊界／明確不含 | 已核證據與審查入口 |
|---|---|---|
| PLY-003 | `H264CodecSelector.kt`移除廠商優先排序，所有可行硬體decoder同等資格，保留平台列舉順序／fallback；不改R1 decoder／parameter store | [003報告](ply-003-vendor-neutral-20261107.md)：18項中8個assertion RED→18 GREEN、44／458全量；[inventory gate1/3](../../.slim/deepwork/offline-ply-20261107-361502a0/inventory-gate.md) |
| PLY-006 | `UibcTouchChannel.kt`同群無損concat／單runner提交及對應測試；不丟MOVE／筆壓／hover，不聲稱單TCP packet或解決永久堵塞 | [006報告](ply-006-uibc-batching-20261108.md)：4真assertion RED／21 GREEN／63 affected；[resource gate2/3](../../.slim/deepwork/offline-ply-20261107-361502a0/resource-gate-rereview02.md) |
| PLY-007 | `RtcpReporter.kt`統計／來源切換及Controller到達時鐘接線；不新增reorder、ABR或GOP調參 | [007報告](ply-007-rtcp-report-20261108.md)、[來源切換Parent證據](../../.slim/deepwork/offline-ply-20261107-361502a0/ply007-parent-r2-verification.json)：28 GREEN、45／486全量及限定protocol2/3 |
| PLY-016 | `LpcmAudioPlayer.kt`真PcmOutput單owner、partial／zero／錯誤、confirmed retirement／quarantine；不宣稱native硬截止或把120ms當queue age | [016／018報告](ply-016-018-resources-20261108.md)、[resource gate2/3](../../.slim/deepwork/offline-ply-20261107-361502a0/resource-gate-rereview02.md)：audio30測試及46／568整合 |
| PLY-018 | `CursorChannel.kt`與`MicrosoftCursorChannel.kt`真委派、資源邊界／epoch／listener／RG-01清理資訊；不假稱PNG上限是協定上限或watchdog可終止native | [資源報告](ply-016-018-resources-20261108.md)、[resource gate2/3](../../.slim/deepwork/offline-ply-20261107-361502a0/resource-gate-rereview02.md)；初審退稿與各次修補保留 |
| PLY-021 | `SessionHost.kt`及`SessionHostEffects.kt`的exact log-only／empty effects分流、真history保存重載；不以13→1方法呼叫數宣稱disk／速度收益 | [App報告](ply-021-023-app-contracts-20261108.md)：6真assertion RED／146 affected GREEN、503→500／雙scopes重載；[App gate2/3](../../.slim/deepwork/offline-ply-20261107-361502a0/app-gate-rereview02.md) |
| PLY-023 | `P2pNetworkBinder.kt`／`P2pBindingResult.kt`與Controller五通道LOCAL契約／APP-01 admission及retirement；不新增未准入public Network，不把LOCAL當kernel route | [App報告](ply-021-023-app-contracts-20261108.md)：31／20真RED、APP-01 33／9真RED、51／628整合；[App gate2/3](../../.slim/deepwork/offline-ply-20261107-361502a0/app-gate-rereview02.md) |
| PLY-017 | player／audio PES／Controller必要metadata，加`AudioDiagnostics.kt`及兩個JVM tests；只診斷，不調速／重採樣／新增queue政策；最後masked reset修補只改diag與既有test | [017報告](ply-017-audio-diagnostics-20261108.md)、[FINAL3／3 OFFLINE APPROVE](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate-rereview03.md)；最新103 focused GREEN、53／661整合，原票實機診斷仍blocked |

Post017分類為8個accepted OFFLINE分支（003／006／007／016／017／018／021／023）＋3個inherited（001／002／013）＋2個feasibility-only（010／011）＋11個specific prerequisite blocks（004／005／008／009／012／014／015／019／020／022／024）＝24 unique IDs，不是24 PASS。完整條件見[逐票待驗](ply-offline-handoff-20261108.md)；[原審計](../../.slim/deepwork/offline-ply-20261107-361502a0/deferred-ticket-audit.md)及同名JSON的7＋3＋2＋11＋017 gap保持歷史，不倒填。

## 可重現命令記錄

以下是已完成 `integration04` 的同一既有invocation記錄，該input僅一次實際全量；不是要求因文件更新或session restart重跑。工作目錄：`C:/Users/User/.local/share/opencode/worktree/c3519b/silent-comet`。

```bash
"C:/Users/User/AppData/Local/Temp/opencode/mirax/all-ply-20261101-664f283e/ply013/remediation02/gradle-isolated02/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle.bat" \
  -g "C:/Users/User/AppData/Local/Temp/opencode/mirax/all-ply-20261101-664f283e/ply013/remediation02/gradle-isolated02" \
  --project-cache-dir "C:/Users/User/.local/share/opencode/worktree/c3519b/silent-comet/.slim/deepwork/offline-ply-20261107-361502a0/project-cache" \
  -I "C:/Users/User/.local/share/opencode/worktree/c3519b/silent-comet/.slim/deepwork/offline-ply-20261107-361502a0/gradle.init.gradle" \
  --offline --no-daemon --max-workers=1 --stacktrace \
  :app:testDebugUnitTest :app:assembleDebug :app:compileDebugAndroidTestKotlin
```

- 同一既有offline Gradle8.13／cache／init／project-cache；init只改output目錄，沒有注入測試行為／來源。沒有下載依賴或換一套harness。
- Focused017使用既有`ply017-run.ps1 -Attempt <unique-attempt>`記錄command、完整input snapshots、log、exit與XML；既有runner／validator身份固定，輸出依attempt分離。這是既有介面的記錄，不是現在再執行的命令。
- `:app:compileDebugAndroidTestKotlin UP-TO-DATE`重用相容編譯輸出，不是本輪fresh compilation；沒有instrumentation／device execution或APK安裝。

## 凍結結果與原始輸出

- [integration04 manifest](../../.slim/deepwork/offline-ply-20261107-361502a0/integration04-inputs.json)：164 source＋4 routes＋9 docs＝177 bound hashes，另7個proof bindings、3個public bindings及獨立index draft，該run前後相同；SHA `9986637600BDCCC5E92CD04DE75BF51D0C7BEFAC8C5216BA690C2CD7B521026B`。本次批准後docs-only更新改變doc bindings，不改舊manifest，不聲稱目前177項仍全符合run時文件hash。
- [原build log](../../.slim/deepwork/offline-ply-20261107-361502a0/integration04-test-build.log)：exit0／2m13s；SHA `FB149735BB185CADF1CA72765692CEC32E5E2181C53FA0644430F0CFE5446280`。
- [完整驗證／53份XML索引](../../.slim/deepwork/offline-ply-20261107-361502a0/integration04-verification.json)：53 suites／661 tests、零failures／errors／skipped，包含六個mapping／reset／恢復案例及History／Controller／R1；單次真實full run，沒有因文件對帳另跑。
- 最新未安裝APK `5408175288D9AD9E1372DB794ACF52FA9E2371F5064D2045DB4BA0B42F1394C1`，16,689,255 bytes；封存`C:/Users/User/AppData/Local/Temp/opencode/mirax/offline-ply-20261107-361502a0/offline-delivery-03/app-debug.apk`。舊659／`8C32765B80DBD82610FA9AE59B8DA0568D2332B3708BE3D8AF108F95EC1E21DD`在offline-delivery-02；655／`45EDA65B35671650183236E962F3098BD46EC52014DF3B0F68B6E3AABE6DB7D0`在offline-delivery-01。兩個舊archive保留，不把覆寫的live output當舊原物。
- [FG017第一輪Parent核對](../../.slim/deepwork/offline-ply-20261107-361502a0/ply017-fg01701-parent-verification.json)與[來源／保全](../../.slim/deepwork/offline-ply-20261107-361502a0/ply017-fg01701-parent-identities.json)保存99／2真值RED→101 GREEN、原97 tests／helper、162 protected sources／6505舊proofs；第二輪[Parent核對](../../.slim/deepwork/offline-ply-20261107-361502a0/ply017-fg01702-parent-verification.json)及[來源／保全](../../.slim/deepwork/offline-ply-20261107-361502a0/ply017-fg01702-parent-identities.json)兩exit0，核103／2 Truth value RED→同103 GREEN、完整test檔相同、原101 tests／helper保留、164 live＝GREEN＝final、162 protected／6604舊proofs／10原始focused XML／18 runnable snapshots。
- 第二輪四點0/10/20/30s、positions1/0/1/2、accepted4／83333ns為JVM向量。共用reset-fact branch獨立保存`sample.reset`，主要ROUTE_UNKNOWN／TIMEBASE_UNSUPPORTED不變；local rate0.1fps可恢復，無可靠explicit relation／新output時position／backlog=null、positionReason=RESET。Android Adapter不發布reset=true，不是已重現native故障。
- [FINAL1／3 REJECT](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate.md)、[FINAL2／3 REJECT](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate-rereview02.md)及[FINAL3／3 OFFLINE APPROVE](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate-rereview03.md)保留；最後報告SHA `D8D6F04888D07892757A34543EAAA26141F7C634E4FFAF393E62B2FD1B482352`。使用者授權successor、原handle／model／role失敗、兩次reviewer-local路徑／XML解析失敗及較早resource RG-01、App APP-01、錯cache、compile／fixture／rendezvous／metadata-parser／Git與plan-edit失敗不抹除，也不充作有效產品RED。

## 原要求到證據的交付核對

這是原goal六項準則的定位，不新增驗收門檻，不以文件或綠色數字代替尚缺的實作／審查。

| 原要求 | 可查入口與目前限制 |
|---|---|
| 1：核24票前提、交付全部可行離線部分 | 原審計、上列8個accepted branches、逐票24 unique IDs及FINAL3／3；11個具體前提仍blocked、2個僅可行性，不倒填原審計或閉原票 |
| 2：真公開RED→最小修補→GREEN／回歸／build／獨立gate | 各階段report／raw indexes、最新103／2 RED→同103 GREEN、integration04的53／661與FINAL3／3 APPROVE；Android source UP-TO-DATE不是fresh compile／runtime |
| 3：保全繼承修改、失敗與R1，不夾帶／發布 | baseline snapshots／hashes／原paths及各gate；dirty checkout不包裝成standalone patch，未commit／push／merge |
| 4：機器與來源禁令 | 沒有本輪裝置／來源操作許可；006早期fixture host-platform-path風險與後續no-op binder／loopback更正保留，不倒填成從未存在 |
| 5：不降品質／丟採樣、不憑假說改queue／cache／reorder | 已界定產品scope與逐票開始條件；真1920×1200@60／聲學／輸入品質仍未驗，不把測試當品質量測 |
| 6：離線、native、效能與可行性分列，交付索引／待驗清單 | 本索引、017報告、逐票清單及FINAL3／3明列OFFLINE與未知；A＝0。Parent依原六項準則核文件、原AC、保全及實際證據後，才由goal工具決定本離線目標狀態；本索引不自行關閉goal或原票 |

內部`.slim/deepwork/`原始證據未追蹤，單獨匯出公開Markdown不會帶出raw XML／snapshots／log／APK。最終交付仍須保留這些本地原物位置與對應hash，不能只搬一份摘要。

未驗：聲學呈現、實際route／reset／硬體timestamp、A/V marker／漂移、完整輸入／品質／持續60fps、效能、hard deadlines、45秒機器窗口及至少10分鐘整合；合格A＝0。效能仍需兩個合格A、frozen `delta=max(A-to-A差值,r)`、同源單修補A1-B1-B2-A2各45秒及最終至少10分鐘。沒有重採樣、調速、新丟樣本或強制依賴；1920×1200@60／codec／完整動態／音訊／所有touch-S Pen samples要求保留。device/source/ADB/Vanilla/UiAutomator/install/Cast/Windows UI/live hardware/service/NIC/LAN/DNS探測即使唯讀／清理仍禁止，十天到期不恢復權限。
