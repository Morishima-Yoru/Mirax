# C4c 歷史紀錄：Windows 11 互通觀測項目與 Synthetic E2E 收據

**Windows E2E：UNKNOWN，C4c 沒有執行真實 Windows 投放。** 以下保留 [#128](https://github.com/Morishima-Yoru/Mirax/issues/128) 當時提出的步驟與 [#73](https://github.com/Morishima-Yoru/Mirax/issues/73) 原始證據參考，供追溯；它們不是現行執行指示，也不要求維護者按清單操作或簽核。現行定義見[端到端測試與 PR 前試玩](../CONTEXT.md#e2e-測試與驗證)。

**Probe：** [`tools/pointer-probe/MultiTouchProbe.cs`](../../tools/pointer-probe/MultiTouchProbe.cs)，SHA-256 `1FBE529B6C2288E0B1F105E8063DACDBF641B1F86C9FD6DE78D25111D00DA5F5`。用於收集 Win32 原生指筆證據，不是投放所需的 Windows 服務或驅動。

## 當時提出的清單（未執行；非現行規格）

1. **綁定版本。** 使用 `HA1CSQTM` 與 Win11 原生 Miracast。記錄 Windows build、Android build、裝置名稱、Git commit、APK 與 probe 的 SHA-256。共享裝置先卸載 `me.trinitrix.mirax`、`me.trinitrix.mirax.test`，再安裝核准的 APK；用 `adb -s HA1CSQTM shell pm path` 與裝置端 SHA-256 核對 `base.apk`。核對 probe 原始碼雜湊，在本機用既有 C# 編譯器編譯至本次證據目錄，記錄編譯結果、EXE SHA-256 與 `MultiTouchProbe.exe --selfcheck` 結果。不裝新投放驅動，不自動點擊 Windows UI，不下 Helper IPC 指令。
2. **實際連線。** 在 Mirax 啟動廣播，在 Win11 按 `Win+K`，手動選擇名稱完全相符的 sink。無法辨認時停止，不點其他裝置。確認 Wi-Fi Direct 群組、RTSP PLAY、手機上持續更新的桌面畫面；用 `Win+P` 選「延伸」，移動視窗至投放畫面。記錄實際顯示模式、解析度、更新率與連線時間。不是同機 loopback，也不使用 `adb reverse`。
3. **正反輸入對照。** Mirax 觸控保持開啟。Probe 的第三個引數 `input-off`／`input-on` **只命名日誌**，不變更 Windows 輸入權限。兩輪皆在證據目錄執行，等 `WINDOW-READY`、前景與 `hitSamples=9/9` 後，在有效影片區測單指、兩指及實體筆。
   - **先取反例。** 在 `Win+K` 保持「允許從此裝置使用滑鼠、鍵盤、觸控和手寫筆輸入」未勾選，截 `cast-input-off.png`，關閉 Cast 避免遮擋。執行 `MultiTouchProbe.exe 45 -2 input-off`；畫面應持續播放，手機操作不應形成 Windows pointer 接觸。等 probe 完整結束並保留 `touch-events-input-off.log`，才可勾選允許輸入。
   - **再取正例。** 由 `Win+K` 手動勾選、截 `cast-input-on.png`、關閉 Cast，再執行 `MultiTouchProbe.exe 45 -2 input-on`。須見 `PT_TOUCH`、`PT_PEN` 與各自原生 ID 的 `DOWN → MOVE → UP`，雙指看 `confirmedMaxConcurrent >= 2`；若測指筆並行，看 `confirmedTouchPenConcurrent`。Android UIBC 寫入不等於 Windows 收到。探針未就緒、實體筆不可用或缺少原始紀錄時，對應項標 UNKNOWN。
4. **遮罩與疊層。** 開啟 Mirax Debug Overlay；以整機截圖確認影片與疊層同時可見、數值持續更新、控制把手可觸及，不以 View bounds 或 logcat 代替像素。若本輪啟用「防止系統手勢退出」，依 [ADR 0007](../adr/0007-prevent-gesture-exit.md) 取 `adb -s HA1CSQTM shell dumpsys statusbar`：Mirax 本輪 `Active` 的 `mDisabled1/mDisabled2` 預期 `0x3b70000/0x17`；面板展開或對話框顯示、PGE 關閉／已釋放時預期 `0x0/0x0`。面板開啟時舊接觸結束，收合等重新 `Active` 後預期恢復 `0x3b70000/0x17`、首筆新接觸正常。確認沒有狀態列、導覽列或返回提示閃現；手勢保護未啟用時，不宣稱已驗 `Active`。本步是人工 smoke，不跑 PGE 17/17。
5. **結束與簽核。** 由手機面板確認結束連線，核對 Win+K 斷線、投放與輸入停止、Mirax 遮罩已釋放。停止 probe 與廣播，依共享裝置規範卸載兩個目標套件、查套件及 PID。以 `adb -s HA1CSQTM logcat -d` 保留原始日誌，勿清除。`Morishima-Yoru` 在 `SUMMARY.md` 記下 UTC、逐項 PASS／FAIL／UNKNOWN、例外與證據檔。若另宣稱 #73 類型的直播效能，須有 10 分鐘連續記錄、A1–B1–B2–A2 對照（取顯示與讀值差值的較大者）、PLY-004／PLY-005 重觀察；未取證不冒充該關卡通過。

## 歷史清單預期的產物（不是實測收據）

將原始資料置於 `C:/Users/User/AppData/Local/Temp/opencode/mirax/c4c-windows-e2e-<UTC>/`，不寫入工作樹：

| 類別 | 檔案 |
| --- | --- |
| 版本及簽核 | `SUMMARY.md`、`artifacts.sha256`、`apk-binding.txt`、`timing.txt` |
| Windows | `probe-build.log`、`probe-selfcheck.log`、`touch-events-input-off.log`、`touch-events-input-on.log`、`cast-input-off.png`、`cast-input-on.png` |
| Android | `projection.png`、`panel-open.png`、`panel-collapsed.png`、`statusbar-{active,panel,rearmed,disconnect}.txt`、`adb-logcat.log`、`cleanup.log` |

## C4c Synthetic E2E 證據（非 Windows E2E 簽核）

以下目錄位於 `C:/Users/User/AppData/Local/Temp/opencode/mirax/`；`c4c-isolated1` 與 `c4c-isolated2` 的 HEAD 均為 `fee3c354730e5d803211aa352961b2cbba0cb402`，後者含 run2 的 Synthetic E2E 測試修正。

- `c4c-gate-isolated1/`：原始 `gradle.exit=1`，107 suites／1557 tests／1F/0E/0S，`SyntheticSourceTest` 2/2。未執行完的 lint／APK 任務另存 `remaining-tasks.log`（exit 0，lint 0E/245W），三個 SHA-256 在 `host-apks.sha256`。
- `c4c-flake-standby1/`：僅重跑 `StandbyThemeMigrationTest`，5 tests／1F/0E/0S，exit 1；兩次皆為 Windows JUnit 暫存檔 atomic move 的 `AccessDeniedException`。
- `c4c-gate-isolated2/`：原始 `gradle.exit=1`，107 suites／1557 tests／2F/0E/0S。`StandbyThemeMigrationTest` 回報 `AccessDeniedException`；`HelperWmSizeTest` 的子程序輸出混入 `JAVA_TOOL_OPTIONS` 訊息。未到達 lint／APK 任務；`retained-outputs.txt` 記錄保留的舊產物。
- `c4c-gate-isolated3/`：`gradle.exit=0`，107 suites／1557 tests／0F/0E/0S，lint 0E/245W；`SyntheticSourceTest` 2/2、`StandbyThemeMigrationTest` 5/5、`HelperWmSizeTest` 4/4。暫存環境見 `env.txt`，APK SHA-256 見 `host-apks.sha256`。
- `c4c-synthetic-run1/`：乾淨安裝且 debug／AndroidTest 裝置 SHA-256 與主機一致。`instrumentation.log` 顯示 1 test／1 failure：RTSP listener `accept` 逾時，未到 PLAY。`run-cases.exit=0` 是 adb 退出碼，不代表測試通過。原始 `logcat.log`、`run.timing`、`final-cleanup.txt`、`pid-reconciliation.log` 均保留；兩個目標套件已卸載、PID 30051 已消失。本輪未驗證實機 loopback 播放或輸入。
- `c4c-synthetic-run2/`：debug／AndroidTest APK SHA-256 與裝置一致；`instrumentation.log` 為 `OK (1 test)`、`run-cases.exit=0`、PID 30909。實測 `127.0.0.1` RTP 播放、指觸和面板開啟／中斷；RTCP 未協商，游標只有廣告、未收包；筆、面板收合未斷言。兩個目標套件已卸載、PID 消失、Wi-Fi 恢復，見 `final-packages.log`、`final-ps.log`、`wifi-restored.txt`。
- `c4c-gate-isolated4/`：`gradle.exit=1`，`c4c-isolated3` 的 `:app:compileDebugKotlin` 遇到游標封包 `ByteBuffer.position` 回傳型別問題；`gradle.log:206–207,427` 保留原錯誤。未取得本輪 JVM／Lint／APK 結果。
- `c4c-gate-isolated5/`：`c4c-isolated4` 修正後 `gradle.exit=0`，107 suites／1557 tests／0F/0E/0S，lint 0E/245W。隔離樹只套用四個 synthetic 測試檔的差異；`source.patch`、JUnit XML、APK SHA-256 皆保留。
- `c4c-synthetic-run3/`：兩個 APK 雜湊吻合。主機 Bash 在 instrumentation 命令前遇到 EOF（`launch-driver-error.txt`），測試未啟動；兩包均卸載、Wi-Fi 恢復，無實測 PID 可核對。
- `c4c-synthetic-run4/`：沿用 gate5 APK，兩個裝置 `base.apk` 雜湊吻合；`instrumentation.log` 為 `OK (1 test)`、`run-cases.exit=0`。`HA1CSQTM` Wi-Fi 關閉、無 P2P 群組、`127.0.0.1` 五路；RTCP RR 回傳 SR 的 LSR、游標收到並解析、UIBC 指觸與筆 `DOWN → MOVE → UP`、面板收合仍 CONNECTED 且解碼繼續。PID 32237 已消失，兩包均卸載、Wi-Fi radio 已重啟（未驗證 AP 重連）。見 `key-logcat-lines.log`、`apk-binding.txt`、`run.timing`、`pid-reconciliation.log`、`final-cleanup.txt`。
- `c4c-gate-isolated1/release-audit/`：兩個 DEX 共 11,398 descriptors；`BuildConfig.DEBUG` 原始碼 0 命中。原始名稱掃描 3 命中、`audit.exit=1`，全部為兩個編譯器產生的 throw helper 與一個 Kotlin 註記，分類後 0 個 harness class。
- `c4c-gate-isolated5/release-audit/`：本輪 release APK 兩個 DEX 共 11,398 descriptors；工具執行成功，`BuildConfig.DEBUG` 0 命中。保留原始名稱掃描 `audit.exit=1`；3 個命中仍是兩個 throw helper 與一個 Kotlin 註記，分類後 0 個 harness class。原始輸出與逐行分類見 `audit-summary.log`、`descriptor-triage.txt`；最終裁決由 parent 與 oracle 負責。
