# Case08 B1 離線修補與實機前交接

日期：2026-10-26。目標：`d60b6dd8-c129-4d44-9988-2947018e3e8c`。

## 1. 結論

**B1 的離線修補、回歸及獨立差異審查完成；停在實機操作前。**

原始 source 錯誤與次要清理錯誤現在可共同持久化；未確認清理明確記為 unconfirmed，摘要維持 incomplete。這不證明真實 taskkill、Mirax 播放、接收畫質或延遲行為。

本輪沒有 ADB、裝置預檢／安裝／投放／播放／輸入、桌面操作或真實來源終止命令。未建立正式 runtime；18 個 asset pins 是候選，不是 live 准入。

[原診斷報告](mirax-playback-diagnosis-20261026.md)與舊 Oracle attempt2 原件不改寫。它們描述修補前版本；舊候選已逐 byte 保存。先前診斷目標仍完成、原產品目標仍取消，沒有藉本修補宣稱原產品目標完成。

## 2. 最小改動

只改兩個既有、被 Git 忽略的候選檔，不動產品或 Windows 程式：

| 檔案 | 改動 |
| --- | --- |
| `.scratch-receiver-diag-08/receiver_capture08.py` | `source_phase()` 保存原錯誤，以 notes 保留 poll／termination／reap 的清理錯誤；termination 失敗仍嘗試有界 reap。`run()` 將 notes 一同寫入既有 errors 陣列；原始非 Exception 中斷經 finally 後原樣傳播。 |
| `.scratch-receiver-diag-08/test_receiver_capture08.py` | 在既有實際 run→source_phase→summary 接縫新增一個六情境測試。來源、終止、裝置、coordinator 互動全部 fake；另令 setup Cleanup 失敗，驗證後續清理仍被嘗試。 |

未變更 schema、API 簽名、420／10／10 秒步驟期限、模式／品質、原15個防護或 native 程式。沒有新增 exception framework、logger、通用 fixture 架構或使用者必備依賴。

修補後 SHA256：

- `receiver_capture08.py`：`7d0ec80a496407fffb1253c51222e10123e368625e6e6cecf38b706c6426f769`
- `test_receiver_capture08.py`：`30a5862ea3faee65dac3e45d9ac94bd4f1357537e2c95ea7d5632ed458879061`

## 3. 驗證與範圍

| 驗證 | 結果與界線 |
| --- | --- |
| RED | 六情境中五項失敗，證明舊 summary 會漏掉 primary；清理成功控制組通過。先前四項失敗的較早 RED 同樣保留。 |
| GREEN | 完整受影響單檔 suite **23 個測試方法通過**，含新增一方法／六情境；不是整個產品測試套件。 |
| 六情境 | termination 失敗、reap 逾時、兩者皆失敗、清理成功、原始 KeyboardInterrupt、poll 故障。 |
| 清理斷言 | setup Cleanup 被嘗試；即使它也失敗，UI、sentinel、collector FIN／stop、reverse、token 清理仍被嘗試；所有錯誤摘要 incomplete、不准入基線。 |
| 工具檢查 | CPython 3.14、flake8 exit 0、py_compile exit 0。未配置 Python 靜態型別檢查；語法檢查不等於型別檢查。 |
| 保留失敗 | lint01／02 換行失敗及 inventory 首輪 lint 失敗保留。修正格式後通過，不覆寫歷史紀錄。 |

23 項 suite 包括既有的純 PowerShell producer／JSON roundtrip，沒有 GUI 或 native 輸入。未重跑未修改的 PS 30 項套件、Gradle 或實機測試。

## Standards

[獨立 Standards 報告](../../.slim/deepwork/playback-b1-d60b6dd8/standards-review.md)：PASS；硬性違規 0、阻擋 0。

兩項非阻擋觀察保留：三處 error notes 格式有局部重複；測試以 failure 分支連接注入與斷言。審查認為目前可讀，不要求抽象或 fixture 重構。新增型別及英文 docstrings 經人工檢視，沒有宣稱靜態型別 checker 已通過。

## Spec

[同一 Oracle 的 Spec 報告](../../.slim/deepwork/playback-b1-d60b6dd8/spec-review.md)：PASS；缺漏／部分完成 0、scope creep 0、錯誤實作 0。

原始／複合清理錯誤持久化、中斷傳播、外層清理及未放寬 gates 符合原診斷報告第3、4節。這是 B1 離線分支的通過，不是 runtime 或實機准入。

審查統計：Standards 0 違規＋2 非阻擋觀察，最嚴重亦僅可讀性建議；Spec 0 findings。兩軸不合併排名。

## 4. 18 項離線資產

從實際 `verify_assets()` 的 path-construction AST 列舉，不 import／執行 live entry：

- 6 個 runtime 候選檔的來源對應。
- 4 個既有 shared bench helpers。
- 7 個 `1920x1200@60` 負載資產：影片、manifest、字型、四張參考圖。
- 1 張既有 Cast OFF 參考圖。

全部18個來源檔存在、非 symlink／redirect，SHA256 已記錄。影片、manifest、字型與四圖符合凍結契約；OFF 圖符合原 pin `0341e130bb56942525c1103ae247b28da41360d6e563877643fe0e5a240e1acf`。

`runtime-pins.candidate.json` 保存預期目標路徑與候選 hash；`runtime-inventory.json` 區分來源與目標。**runtime 資料夾仍不存在，未 promotion，也未聲稱完整 live verifier 已通過。** 一次性 inventory 腳本只做檔案處理；格式修正前後執行 AST 等價，未重跑或覆寫產物。

## 5. 實機停止邊界

本輪至此停止，不執行以下工作：

1. 對 HA1CSQTM 作 fresh 序號、online、MainActivity、精確 pinned A APK、App override `Mirax-HA1-Only` 核對。
2. 觀察實際 Windows 自有前景、無其他輸入、captured-source clone／technology 15／same-DPI 完整容納與 OFF／目標選取條件。
3. 受控 runtime 發布及最後檔案 verifier；候選來源／目標／hash 已備，不能以候選清單代替正式 runtime 身分檢查。
4. 若後續另外授權且各 gate 通過，才維持原順序：Prepare 完整120秒靜置 → collector／reverse／sentinel／broadcast → strict Cast → PictureActivity／當次唯一 marker 後 `1920x1200@60` → 一次45秒 receiver-local 診斷 → finally cleanup。collector accept 的120秒期限不延長。

列項是尚未執行的 gates，不授予執行權。第一個需要實機的動作是第1項；沒有要求使用者中途監督或點擊。任何 gate 不通過仍須保留失敗，不挑樣或降品質。

## 6. 可追溯證據

交付 audit 首次 shell 命令因字串解析失敗，未執行任何 JavaScript；紀錄保留於 `E/handoff-shell-01-error.txt`。第二次 audit heredoc 遭截斷，未執行；原稿保留為 `E/handoff-audit.mjs`，分段建立完成版後再核對。

本輪根目錄 `E`：`C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-b1-d60b6dd8`。

| 證據 | 內容 |
| --- | --- |
| `E/preimage.json`、`E/preimage/` | 13候選及2原報告的精確副本、hash、允許修改清單；其餘11候選及2報告保持原樣。 |
| `E/review-input.json`、`E/postimage/`、兩個 `*.review.diff` | 精確非空 preimage→postimage 差異。兩檔是 ignored/uncommitted，不能用空的 HEAD...HEAD 或其他繼承變更冒充審查。 |
| `E/red*.stderr.txt`、`E/final-python.stderr.txt` | RED／GREEN 原始輸出及各自 exit 檔。 |
| `E/lint03.exit.txt`、`E/syntax-final.exit.txt` | 候選檢查；先前失敗原樣保留。 |
| `E/runtime-inventory.json`、`E/runtime-pins.candidate.json` | 18項未發布資產清單。 |
| `E/inventory-format-equivalence.txt`、`E/inventory-lint02.exit.txt` | 一次性腳本格式修正等價性及 lint；執行前像保留為 `offline_inventory.executed.py`。 |
| `E/handoff-audit.json` | 交付時 hash、Git、審查、文件連結及需求核對。 |

純離線重現測試（使用暫存檔與 fake IO，不加入 `--run`）：

```bash
uv run --no-project --python 3.14 --with flake8 python -m unittest discover -s .scratch-receiver-diag-08 -p test_receiver_capture08.py -v
uv run --no-project --python 3.14 --with flake8 flake8 .scratch-receiver-diag-08/receiver_capture08.py .scratch-receiver-diag-08/test_receiver_capture08.py
```

## 7. 需求及剩餘風險

| 要求 | 證據／結果 |
| --- | --- |
| 最小修補並保留 primary／secondary／未確認 cleanup | 兩檔 diff、六情境、23項 GREEN；未改既有准入或產品策略。 |
| 一次獨立差異審查與離線 pins | Standards／Spec 各一份報告；18項來源/hash清單。 |
| 在實機前停止 | ADB／裝置／GUI／實際來源播放／真實終止命令均0；第5節列出界線。 |
| 保留資料、修改、失敗與既有目標 | 原報告及preimage保留；未安裝／清資料／刪除／commit／push／發布；既有Git變更不清理。 |
| 不降規格、不改Windows產品、不新增必備依賴 | `1920x1200@60`素材與原guards不變；只使用既有開發工具與標準庫。 |
| 不冒稱效能或畫質改善 | 合格A仍0，Mirax根因未建立；實際終止、接收畫質、物理呈現及跨端延遲未驗證或N/A。 |

**已完成的是離線修補交接，不是實機安全性、效能收益或原完整產品目標。下一步需要實機前置核對，本輪不執行。**
