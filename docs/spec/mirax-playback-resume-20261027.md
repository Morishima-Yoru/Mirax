# Mirax 播放改善續作：實機准入阻擋

日期：2026-10-27。目標：`98a174f2-5671-440b-8bf1-f28a678a686b`。本文時間均為 UTC。

## 結論

**原播放改善目標未達成。G1 未通過；不是產品效能或畫質驗收成功。**

修復兩個已重現的診斷工具缺陷後，第三次不同版本實機嘗試通過 Prepare 與 ownership receipt，卻在 guarded Cast 子程序 exit1 停止。現有輸出只保存 coordinator 的 wrapper exception，沒有子程序內層原因；不能據此判定手機、Windows、Mirax 或網路的根因。

G1 最後一次條件式審查要求完整實際投放、來源、trace/FIN 與清理證據。本次缺項，故停止 live；不繼續盲試、不新增 G1 審查迴圈，也不改安全 guards 或降低規格。這是本輪受限執行的具體阻擋，不是宣稱永遠無法修復。

| 原驗收項目 | 本輪證據 |
| --- | --- |
| 合格 A 基線／A-to-A 變異 | 0／未建立 |
| App 播放根因／產品修補 | 未建立／沒有新增產品修補 |
| A-B-B-A／改善收益 | 未執行／N/A |
| observer 成本／獨立有界對齊 | 未建立 |
| 影片層畫質／面板掉幀／跨端延遲 | 未驗證／N/A |
| 完整 45 秒來源／trace FIN | 尚未到來源階段／未驗證 |

## 證據位置

- E：`C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-resume-98a174f2`。
- D：`.slim/deepwork/playback-resume-98a174f2`，只存本地調度與分析；完整原始證據在 E 及其連結的 run 目錄。
- U：`C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-7cb7fadf/receiver08-runtime`。
- 原契約：[量測規格](mirax-playback-measurement-20261024.md)。前次報告：[診斷](mirax-playback-diagnosis-20261026.md)、[B1 離線交接](mirax-playback-b1-offline-20261026.md)。舊報告與失敗未覆寫。

## 保全與安全

使用者已授權 parent 操作 HA1CSQTM。其他 Mirax 搜尋結果僅主套件、peerprobe、test；沒有盲目刪除輔助套件。現裝漂移 APK 曾先保存，與 A 同簽章；新 CE/DE archives 的45／4成員驗證後，僅 install -r 回 pinned A，沒有 uninstall 或 clear。封存驗證不等於已實測資料還原。

- A APK SHA256：`101a86b04196302c5d5a3e650c781e22c7ff99e789ba70c799312828247481e5`。
- 同簽章與保全：E/`signatures-02/summary.json`、`a-restore-01/restore-summary.json`、`a-restore-01/archive-validation.json`。
- 所有 live 保持原 `1920x1200@60`、素材、45秒目標窗、120秒靜置與原程序期限；Windows ownership/input/profile guards 未放寬。
- 使用者要求前後相依操作前景等待後，後續修補、審查、live02/live03 及收尾均前景完成。未發布 GitHub、未 push、未 commit。

## 三次實機嘗試，全部保留

| 嘗試 | 結果與界線 | 原始證據 |
| --- | --- | --- |
| live01 | Prepare 摘要成功，但 Python 等待 coordinator 逾時；未到 collector/Cast/source。後續 console-only seam 重現 inherited PIPE EOF 等待。不能把重現當作當次 OS parent exit 的直接量測。 | E/`live01-evidence.json`；`mirax_smoke_67ceffd76bd48a38517172efb941f194` |
| live02 | 已發布 file-backed transport；Prepare 返回，真實 receipt 的 EFBBBF 觸發 JSONDecodeError。owned surface graceful/exit0，未到 collector/Cast/source。 | E/`live02-evidence.json`；`mirax_smoke_85a98ebfab89098e22c61c2665dffcf4` |
| live03 | 已發布 BOM decoder 修補；Prepare、receipt 通過，guarded Cast 子程序 exit1。沒有 PictureActivity 驗證或來源窗。owned surface graceful/exit0，外層 Cleanup alreadyexited。 | E/`live03-evidence.json`；`mirax_smoke_4f99e55d3e125d0fbe7857510998cb69` |

三個 smoke 目錄均位於 `C:/Users/User/AppData/Local/Temp/opencode/`。各 run、owned RunDir、token/receipt 均不重用；舊失敗、前置拒絕及測試錯誤保留。

## 完成的最小工具修補

1. `coordinator_command()` 改為每 stage exclusive-create 的 stdout/stderr 檔案，等待直接 coordinator，不等待存活子程序持有的 PIPE EOF。完整 argv、期限、錯誤鏈、guard reason 與 Cleanup 保留。真實 bounded console RED：OS parent 已退出但 transport 延後；GREEN：transport 返回時 child 仍活著，最後自有程序與 handle/thread 全數回收。受影響單檔29 methods／47 subtests、lint/syntax 通過。首次證據 runner 失敗及修正保留。見 D/`transport-proof.md`、`transport-fix.md`，E/`transport-fix-01/final-audit.json`。
2. `verify_staged_ownership()` 唯一 decoder literal 改為 `utf-8-sig`。同 test bytes RED→GREEN：8 methods／68 subtests；涵蓋 BOM/plain、非法編碼/JSON、ownership 拒絕與外層清理。真實 receipt 九欄與原始 SHA 不變；lint/syntax 通過。未重跑不受影響的 transport/B1 套件。見 D/`receipt-fix.md`、E/`receipt-fix-01/{red-result,green-result,final-audit}.json`。

最終 source SHA256：`4ea1dd01bbd09db372bdf917e7ca13c82a513adc95f9e8dd9533909d71c0d462`；tests：`bde4254053c7cafee0fa9fc97e27412a333fed090d6b26e311b9533663322af3`。E/`promotion-02`、`promotion-03` 分別保存被替換 runtime 六檔及 pins；每次僅變更 Python 與其 pin，其他17輸入不變，原 `verify_assets()` 通過。這些都不是播放效能修補。

## 最後阻擋的精確界線

- live03 的 `owned-cast_9fe5e6416e816c6750a68dbbce793023/coordinator-Cast-summary.json`：`castInvoked=true`、`castExitCode=1`；stderr 僅 `Guarded Cast helper failed with exit code 1` 及 wrapper 位置。內層 helper 沒有獨立保存 stdout/stderr 或 summary，根因仍未知。
- 從既有控制流可推論 collector readiness、reverse/sentinel 設置、Start broadcast 曾返回；沒有保存 readiness receipt。不是 collector readiness 失敗的證明。
- collector 直接使用 temp 根目錄，隨機 token basename 未寫入本次 summary；run 最後只有 summary。FIN 分支未驗證，沒有可歸屬的完整 trace，實際 records/frames 未知，不能填0冒充量測。
- 詳細靜態路徑、輸出缺口及清理界線：D/`live03-reconciliation.md`。G1 三次審查原件：D/`gate1-attempt1.md`、`gate1-attempt2.md`、`gate1-attempt3.md`；後兩次 PASS 只是不同工具修補的條件式允許，不是完整 G1 完成。

## 收尾實證與未檢查範圍

E/`postflight-01/summary.json` 與 `cleanup-state.json` 於 2026-10-26 17:17:04Z 完成：HA1CSQTM online、pinned A/override 正確、MainActivity、Start broadcast 控制項存在、trace sentinel（含 symlink）不存在、38479 reverse 空閒；沒有 tap、開播、投放或安裝。UiAutomator 僅建立並刪除其自有暫存 dump。

owned surface 有當次 graceful exit0 證據；沒有檢查全桌面 orphan、目前 Cast pane 或未知程序，不用舊 PID 作清理。接收端影片、音訊、觸控/S Pen、實際效能皆未驗收。手機保留 pinned A 與既有資料，不退回漂移 APK。

E/`pre-report-audit.json` 核對18 pins、三次終止 exit1、fresh 收尾；HEAD 仍為 `4aa117ca91bda29ee240f45147a7a82fdd381427`。本輪寫報告前的 tracked diff 與最初快照完全一致（忽略行尾），繼承修改未被覆寫；本報告為額外文件。最終連結、hash 與 Git 範圍見 E/`closure-audit.json`。

## 必要解除條件

先在既有 guarded Cast 子程序邊界保存內層 stdout/stderr、exit 與所有權/清理證據，用有界離線案例確認不改 guards 或期限；取得新的明確准入範圍後，才考慮一次有根據的新實機診斷。不得由 wrapper exit1 推定播放瓶頸、直接改產品、擴充無界工具鏈或重試挑綠。
