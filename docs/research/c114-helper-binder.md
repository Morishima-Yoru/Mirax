# #114 v3：Helper Binder 生產換線

## 邊界

- UID 2000 Helper（已安裝 APK classpath 或 standalone WFD JAR）只綁 `127.0.0.1:24638`。`24638` 大於 `1023`，低於 HA1CSQTM 的 `32768–60999` ephemeral 範圍，避開 `7236`／`19000`／`19002`。埠碰撞只會阻斷服務，不能授權。UID 0 Helper 只維持 `@mirax-helper` 原 Unix 命令路，App 檢查 kernel peer UID 0 才送命令。
- TCP 只送 `N\n`，不回任何 bytes。主行程的 `me.trinitrix.mirax.helper.rendezvous` 以 Binder UID 0／2000 限制發佈；pending 上限 8、絕對期限、原子單次交付。Helper 以 user 0 的 Mirax 完整安裝 UID 和 Binder caller UID 比對，綁定同一 nonce，並在既有 worker 上派送一次。命令與 gesture lease 使用不同 registry 和 wire。
- App 在單一 `timeoutMs` 內完成 Unix 嘗試、TCP wake、Binder rendezvous、命令及回覆。僅 Unix `ENOENT`／`ECONNREFUSED` 加 TCP `ECONNREFUSED` 才是 `HelperUnavailableException`。`WfdOwnerBridge` 只有確定缺席（或 trial 明確停用 Helper）才將 `STOP_ADVERTISE` 視為已停。其他錯誤不重試，不轉換為成功。
- TOCTOU：Helper 派送前重新查安裝 UID、檢查期限、TCP 無資料／EOF、host Binder 存活，但最後的活性檢查與命令副作用不是原子操作。若合法請求在派送後斷線，呼叫端仍可能得到不明結果。同步 framework Binder 卡死不能保證取消；App 等待與兩側 worker 數均有上限，不能保證抵抗本機阻斷。UID 0／2000 彼此不構成防冒名邊界，實測不外推其他 Android user 或 ROM。

## HA1CSQTM 實測

證據基目錄：`C:/Users/User/AppData/Local/Temp/opencode/mirax/c114-helper-binder/device-HA1CSQTM/`。`run-bR5Ees/` 保留完整 JVM／建置結果（109 suites、1565 tests，0 failures／errors／skips，含 5 項新 Binder/JVM 測試）；`run-vzsGQ4/` 保留裝置結果與凍結的 APK／JAR。`hash-binding.diff` 為空，三件產物與裝置端 SHA-256 相符。API 34、Enforcing、user 0；Mirax UID `10715`、OtherApp UID `10716`、Helper UID `2000`。

| 案例 | 結果 | 裝置流程耗時 |
|---|---|---:|
| `isolated` | 雙路拒絕才判缺席；非 root Unix listener 收零命令、未轉 TCP | 4 s |
| `squat` | 兩次只收到 N；假 UID 未證明就緒；兩次直呼均 `WRONG_CALLER`，`STOP_ADVERTISE` 結果不明不當缺席 | 6 s |
| `apk-classpath` | UID、WFD、部分 frame、Binder 拒絕與重放、OtherApp 拒絕、`STOP` 回覆及退出 | 18 s |
| `standalone-jar` | 同 APK classpath | 18 s |
| `binder-drop` | 真 Binder 已發佈，僅終止當次 shell Helper；App 觀測 Binder 死亡，後續交易得 `DeadObjectException`，TCP 零 bytes | 7 s |

兩種載入各 12 次 250 ms UID probe。整筆最小／中位／最大：APK `15/17/72 ms`，JAR `15/16/65 ms`；rendezvous handoff：APK `5/7/12 ms`（27 筆），JAR `5/6/16 ms`（26 筆）。squat 首次 `PrivilegeProbe` 壁鐘 `287 ms`，內部逾時設定仍為 250 ms，未證明硬即時上限。兩種載入都見 `startListening success`、750 ms／512-byte `GROUP_V2`、`readAll` 保留末尾換行、`STOP_ADVERTISE` barrier `OK` 後 `LISTENING=NO`。當次 `WM_SIZE` 只有一行，未實測裝置多行資料。

`apk-classpath/logcat.stdout:1245–1284`：同 N `ACCEPTED` → `MISSING`，派送 `1 → 0`，Binder 成功回覆 `[50, 48, 48, 48, 10]`，TCP 零回覆；`:1302–1303`：TCP drop 零派送。兩套 live log 保存雙向 kernel UID、逾時／錯 nonce／錯 frame 拒絕。未見 Binder／TCP wake 相關阻塞 AVC；其他 AVC 保留原文。`run-cases.exit=0`（69 s）；`pids-after-uninstall-verified.stdout`／`.exit=0` 確認兩 APK 卸載、15 個當次 PID 已退出。

保留失敗原始輸出：`run-XJFqnv/` 建置外部逾時；`run-bR5Ees/` 首次裝置前置檢查誤將其他套件前綴判成殘留；`run-OpVoPX/squat/` fixture 未處理未讀假 UID 導致的 TCP reset，第二次呼叫時 listener 已關。只修 exact 套件比對與測試 fixture；正式 APK／JAR 未重建。最終 runner 的集中 PID 檢查被 adb 的 stdin 提早截斷，已用原始 log 的 PID 名單獨立補驗，未重跑裝置案例。

未執行 root UID 0 Unix 裝置回歸（本次禁 root）、#115 真 lease 子行程或 17/17。Gate 0 證據未變；父 session 仍負責安全覆核及整合驗收。

## HA1CSQTM root UID 0 Unix 補驗

`run-root-52wgvl/`：#114 第 4 項 root-only **PASS**。`preflight.stdout:7–10`：`uid=0(root)`、`u:r:magisk:s0`、`Enforcing`、`SU_EXIT=0`；API 34，user 0。啟動前無既有 Helper PID。沿用 `run-vzsGQ4/artifacts/` 的兩個凍結 APK，未重建；clean-install 前已確認兩包不存在，裝置 SHA-256 與主機相符（`hash-binding.diff` 為空）。

`logcat.stdout:83,99`：PID `14568` 印出 `starting uid=0`、`listening on mirax-helper`；`helper-owner.stdout` 確認 UID 0，`unix-during.stdout` 將 `@mirax-helper` 歸屬同 PID。`tcp-wake-during.stdout` 為空（查詢成功），logcat 未見 Binder fallback。`client.stdout:14–20`：`rootUnix_reports_UID_zero` 通過，`PrivilegeProbe.helperUid(250) == 0`；正式 client 在送 UID 命令前必須以 Unix peer credentials 確認 UID 0。

`timing.log`：JUnit 67 ms（非單筆 UID 的獨立計時）、主機端 instrumentation 3,428 ms、裝置流程 22 s。只終止核對過的當次 Helper；`pids-after-cleanup.stdout` 確認 Helper `14568`、App `14696` 均已退出，`packages-after-cleanup.stdout` 確認兩包已卸載。`client.exit=0`、`run-cases.exit=0`。未重跑非 root 或擴充 root WFD 測試；父 session 安全覆核待定。
