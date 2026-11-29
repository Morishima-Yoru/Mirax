# Mirax 播放診斷報告：case08 准入阻擋

日期：2026-10-26。診斷目標：`fd0760b9-4308-4bf9-ba01-40295ccc3547`。

## 1. 結論與交付界線

**case08 Oracle attempt2：BLOCKED，禁止將目前候選發布為已准入的實機 runtime。**

已定位並以隔離假行程重現一個工具缺陷：來源首次逾時後，如果終止或回收也失敗，持久化摘要只留下次要清理錯誤，遺失首次來源逾時的原因。這是**診斷工具的錯誤保存缺陷，不是 Mirax 播放卡頓的根因**。[E2][E3]

本次交付採用使用者允許的「無法准入時提供明確阻擋原因及解除條件」分支。沒有修補 B1、沒有重試挑樣、沒有建立第三輪工具審查，也沒有操作裝置。不是缺使用者點擊、監督或重新確認可用性。

| 可驗收項目 | 結果 |
| --- | --- |
| 核對最新候選及已完成修補 | 13 個候選 SHA256 全符凍結清單；不是重新實作。[E1] |
| case08 Oracle attempt2 | 同一審查 session 完成；B1 阻擋已由 parent 獨立重現。[E2][E3] |
| 歷史研究與負載核對 | 21 份原始 artifact 綁定；新素材符合 `1920x1200@60` 的 manifest 與 PTS 契約。[E4] |
| 本目標實機診斷 | 0 次；工具安全 gate 未通過。不是測試通過。 |
| 合格 A 基線 | 仍為 0。 |
| Mirax 播放根因／效能增益 | 未建立／N/A。 |
| 獨立接收端畫質、物理呈現、跨端延遲 | 未驗證／N/A。 |

原產品目標 `7cb7fadf-5601-40fb-befb-e2d114f44668` 已取消。本診斷報告不恢復它，也不代表原完整效能目標、G1、A-B-B-A、產品回歸或產品提交已完成。

## 2. 從原始資料可支持的事實

### 2.1 SOURCE05／06：來源尚未准入

以下是歷史原始 JSON 的重新讀取，不是本輪重播。數字為瀏覽器 `quality_delta` 與事件計數，不是接收端或實體面板掉幀。[E4][E5][E6]

| 樣本 | 來源 droppedVideoFrames | waiting_count | source 准入 |
| --- | ---: | ---: | --- |
| SOURCE05 run 1 | 132 | 6 | 失敗 |
| SOURCE05 run 2 | 1 | 0 | 失敗 |
| SOURCE05 run 3 | 2 | 0 | 失敗 |
| SOURCE05 run 4 | 1 | 0 | 失敗 |
| SOURCE06 唯一 run | 4 | 2 | 失敗 |

- SOURCE06 保留一次 `DECODER_UNDERFLOW`、回報 decoder 為 `D3D11VideoDecoder`、platform property 為 true。這只識別當時回報的路徑與狀態，不識別內部致因。[E6]
- SOURCE06 初次 native cleanup 回報仍有 7 個自有 profile 行程；稍後獨立同 profile 查詢為 0。兩份結果都保留；後者不能抹去前者。[E6]
- SOURCE05 的 observer 資料可被分析，不代表 `source_pass`。OFF 樣本仍掉幀，只能說問題不只出現在記錄 rVFC 的樣本；不能宣稱 observer 零成本或排除間歇性競爭。[E5][E10]
- 完整 Blob、雜湊相符及零 reported corrupted frames，不足以證明編碼檔完全無缺陷，也不能排除 demux、decode、排程或合成延遲。[E10]
- 舊 SOURCE05／06 負載為 `1280x800@30`，不能拿來充當新的 `1920x1200@60` 相符負載基線。[E4][E5][E6]

### 2.2 capture07 與新的 60 fps 負載

- capture07 attempt07 曾進入 `PictureActivity`，但模式准入錯誤使流程在 moving source 前停止；summary 為 incomplete，`source` 為空，沒有合格 A。[E7]
- 該保留 log 含多個歷史 session 的模式，包括 `800x1280@60`、`1280x800@30`、`1920x1200@60`。不能把整份 log 的模式集合當作目前 session 證據。未來仍須當次唯一 marker 後的模式 gate；本輪沒有查詢當前裝置模式。[E4][E7]
- 新負載 manifest 為 `1920x1200@60`、45 秒、CRF14、GOP30；2,700 筆 ordinal／PTS 相符且 PTS 嚴格遞增。影片為 137,606,957 bytes。影片、字型、四張來源參考圖的 SHA256 均符合 manifest，manifest 亦符合 generation03 記錄。[E4][E8]
- 影片 SHA256：`aef846dadb9166147b75e4ad66206c98b23f61cd7789bc111ecc53c47649c9ee`。
- manifest SHA256：`3a6b1ac05f7a2b544913c7b45e0572411a35a96c785aa50df81f2c6ca0a205c1`。
- 四張參考圖是來源品質錨點，不是接收端品質驗證。filter 檔只有本輪 hash、缺少歷史 pin，不能宣稱其歷史連續性。[E4]

## 3. 本次審查確認的 pre-live blocker：B1

### 3.1 可達路徑與影響

實檔：[receiver_capture08.py](../../.scratch-receiver-diag-08/receiver_capture08.py)。

1. `source_phase():179` 的 `process.wait(timeout=420)` 拋出原始錯誤 E1，例如 `TimeoutExpired`。
2. `:181-185` 在 `poll() is None` 時嘗試自有 wrapper tree 的終止及回收。`subprocess.run(..., timeout=10, check=True)` 失敗，或第二次 `wait(timeout=10)` 逾時，產生 E2。
3. E2 在 `:186` 裸 `raise` 前逸出；`run():395-396` 只保存 `type(error).__name__` 與 `str(error)`。
4. `:439-448` 寫入摘要時未展開例外鏈，因此只有 E2，沒有 E1。終止失敗時後續 reap 根本未執行，不能聲稱 source tree 已退出。[E2][E3]

**界線：** Python 記憶體中的 `__context__` 仍保有 E1，缺陷是持久化輸出漏掉它；不是宣稱 Python 例外鏈本身消失。摘要仍是 incomplete，不是假成功。本輪沒有觀察到真實 orphan，也沒有真實 taskkill 失敗紀錄；以下是精確程式路徑的隔離重現。

### 3.2 Parent 的三情境重現

使用未修改實檔的 `source_phase`、`run` except handler、`complete` 判定及 `save_json` 呼叫 AST；所有 `Popen`、`poll`、`wait`、終止命令均替換為 fake。只寫入本次 TEMP 情境資料夾，沒有執行模組 live entry 或外層裝置 cleanup。[E3]

| 情境 | 原始 420s timeout 出現在持久化 errors | summary.status | 判定 |
| --- | --- | --- | --- |
| 原始逾時＋終止失敗 | 否；只剩 `CalledProcessError` | incomplete | 重現 B1 |
| 原始逾時＋reap 再逾時 | 否；只剩第二次 `TimeoutExpired` | incomplete | 重現 B1 |
| 原始逾時＋清理成功 | 是 | incomplete | 控制組，原錯誤保留 |

三情境 assertions 通過，程序 exit 0，flake8 exit 0；代表**反例被成功確認**，不代表工具已修好。前後候選 hash 相同。此檢查不證明外層 receiver／collector cleanup 的實機行為。[E3]

### 3.3 已完成的修補，不應重做

Oracle 實讀後確認 receipt schema／bool 排除、雙向 token 格式、owned surface graceful／forced cleanup、缺 staged receipt 時的 ready-proof 恢復、`Process.Handle` 先固定再驗 StartTime、Cast 共用 resolver、Connect 的 inputTick 0 驗證，以及 PowerShell primary／secondary error 保存均已有修補。[E2]

舊「fixture 沒 token」及「setup surface 必須存活至 moving source 結束」主張已撤回。Cast finally 關閉其自有 setup surface 符合既定契約；後續 Cleanup 是冪等回退，不是本次阻擋點。

既有 PS 5.1／7 各 30 項 GREEN、Python 22 項、lint 0 已核對，但沒有涵蓋 B1 的內層 timeout-cleanup 分支。不能拿總通過數代替分支覆蓋。[E1][E2]

## 4. 最小後續實作及解除條件

本報告只提出建議，本目標不實作以下修補。

1. **修正原邊界的錯誤輸出。** 在 `source_phase()`／`run()` 同時持久化 E1 與 termination／reap 的 E2；未確認退出時明列 cleanup 未證實，維持 incomplete。只加 exception chaining 或 `add_note()`，但仍只輸出既有 `str(error)`，不算完成。
2. **把三情境補入既有 fake 測試。** 驗證原始錯誤可見、次要錯誤另存、未確認清理不假成功；再沿用既有 run seam 驗證 receiver／collector 等後續清理仍被嘗試。不執行真實 taskkill，不新增通用框架或依賴。
3. **重新審查局部差異及完整 runtime pins。** 13 個審查輸入不等於正式 runtime 所需的 18-path inventory。B1 未解除前不 promotion。runtime 仍是 Windows PowerShell 5.1；PS7 的離線 GREEN 不證明 PS7 UTC-Z live recovery 支援，也不承諾任意長路徑。[E2]
4. **通過後才做 fresh parent-only preflight。** 僅 HA1CSQTM，重新核對精確 A APK、App override `Mirax-HA1-Only`、reverse／sentinel 所有權與自有前景狀態。Prepare 的完整 120 秒靜置在 collector 前完成，不延長 collector accept 120 秒期限。[E2][E9]
5. **通過 pre-media gates 才播一次。** 當次 PictureActivity、唯一 marker 後 `1920x1200@60`、captured-source clone／technology 15／same-DPI 完整容納及既有焦點輸入防護都必須成立；才允許一次 45 秒 receiver-local 診斷。任一失敗即保留證據並停止，不降低品質或挑綠樣本。[E2][E9]

不建議現在改 Mirax decoder、scheduler、觸控 FPS 政策或碼率來宣稱改善：尚無可歸因的接收端瓶頸證據。來源／observer 成本、內容對齊、獨立接收端畫質及合格基線仍是後續研究問題，不由 B1 修復自動解決。

## 5. 可重現步驟：只讀分析與隔離反例

工作目錄為此 repo root。下列命令不啟用 `--run`／`-Live`，不操作裝置。

### 5.1 重新讀取歷史來源計數

```bash
node --input-type=module - <<'JS'
import fs from 'node:fs';
const root = 'C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-7cb7fadf';
for (const name of ['source-validation-05', 'source-validation-06']) {
    const data = JSON.parse(fs.readFileSync(`${root}/${name}/summary.json`, 'utf8'));
    for (const run of data.runs) {
        console.log(name, run.index, run.mode, run.pass,
            run.final.state.quality_delta.droppedVideoFrames,
            run.final.state.events.waiting_count);
    }
}
JS
```

### 5.2 核對候選是否漂移

```bash
node --input-type=module - <<'JS'
import fs from 'node:fs';
import crypto from 'node:crypto';
import assert from 'node:assert/strict';
const root = 'C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-7cb7fadf';
const file = `${root}/capture08-parent-review/resume-reconcile-03/review-input-attempt2.json`;
const data = JSON.parse(fs.readFileSync(file, 'utf8'));
for (const input of data.inputs) {
    const actual = crypto.createHash('sha256').update(fs.readFileSync(input.path)).digest('hex');
    assert.equal(actual, input.sha256, input.path);
}
console.log(`PASS: ${data.inputs.length} frozen inputs`);
JS
```

### 5.3 重現 B1，不覆寫原始證據

下列步驟把已保存的反例腳本複製到新的 UUID 資料夾。腳本的輸出相對於自身位置；已存在的情境會拒絕覆寫。所有行程互動均為 fake，並固定檢查候選 SHA256。

```bash
root='C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-diagnostic-fd0760b9'
repro="$root/b1-repro-$(node -p 'crypto.randomUUID()')"
mkdir "$repro"
cp "$root/b1-proof-01/reproduce_b1.py" "$repro/reproduce_b1.py"
uv run --no-project --python 3.14 --with flake8 python "$repro/reproduce_b1.py"
uv run --no-project --python 3.14 --with flake8 flake8 "$repro/reproduce_b1.py"
```

預期：三情境的 assertions 成立；前兩筆 `primary_visible_in_persisted_errors=false`、控制組為 true，三筆 status 均 incomplete。這是缺陷反例成功，不是修復 GREEN。既有 B1 原始執行命令、stdout／stderr、exit 與 lint 產物已保留，不必為讀取本報告再跑一次。[E3]

## 6. 證據索引

路徑前綴：

- `OLD`：`C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-7cb7fadf`
- `NEW`：`C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-diagnostic-fd0760b9`

| 編號 | 主要證據 |
| --- | --- |
| E1 | `NEW/reconcile-01/reconciliation.json`、`readback-with-retained-errors.json`；`OLD/capture08-parent-review/resume-reconcile-03/review-input-attempt2.json`；`OLD/p36h/{red,green51,green7}/results.json`；`OLD/capture08-parent-review/resume-reconcile-03/parent-verification-01/python.stderr.txt`、`lint.exit.txt`。 |
| E2 | [case08 Oracle attempt2](../../.slim/deepwork/playback-diagnostic-fd0760b9/case08-oracle-attempt2.md)，含實檔行號、原主張 disposition、必要與非必要事項。 |
| E3 | `NEW/b1-proof-01/reproduce_b1.py`、`results.json`、`stdout.txt`、`stderr.txt`、`exit.txt`、`lint.exit.txt`；三個情境各自的 `summary.json`。 |
| E4 | `NEW/historical-evidence.json`：21 份原始 artifact 的 paths／SHA256、來源計數、清理時間差、素材／PTS 核對；明列未進行新播放。 |
| E5 | `OLD/source-validation-05/summary.json`、`states.jsonl`；`.scratch-source05-analysis/provenance.json`；`OLD/source05-parent-review/runtime-audit/audit.json`。 |
| E6 | `OLD/source-validation-06/{summary,media}.json`；`OLD/source06-parent-review/audit.json`、`fresh-owned-processes.json`；`OLD/source-native-focus-06/native-focus.json`。 |
| E7 | `OLD/capture07-parent-review/live-attempt07-run.json`；`C:/Users/User/AppData/Local/Temp/opencode/mirax_smoke_d0418575b90fe6e2f153e147f3462ae0/{summary.json,receiver-log.txt,trace.csv}`。 |
| E8 | `OLD/generation-1920x1200-60-03/summary.json`；`OLD/workload-1920x1200-60-01/playback_manifest.json` 與其列出的影片、字型、四張參考圖。 |
| E9 | [量測契約](mirax-playback-measurement-20261024.md)；[capture08 準備契約](../../.slim/deepwork/playback-7cb7fadf/receiver-capture08-preparation.md)。歷史文件的 lifecycle 狀態不取代目前 goal tools。 |
| E10 | [SOURCE05 parent reconciliation](../../.slim/deepwork/playback-7cb7fadf/source05-media-diagnosis.md#parent-reconciliation-authoritative-over-causal-assertions-below)：保留舊分析，但採用 reconciliation，拒絕未證實的因果排除。 |
| E11 | `NEW/delivery-audit.json`：交付時的來源／證據 hash 重驗、檔案清單、git 狀態及需求檢查。 |

歷史失敗完整保留，包括來源拒絕、capture07 incomplete、SOURCE06 清理時間差、PS5.1 深測試路徑失敗及後來同碼短路徑通過。本輪另保留盤點末端的 console 變數名錯誤與 router CRLF 比較錯誤；它們沒有改動候選，也沒有冒充測試結果。[E1]

報告首次寫入的 shell here-document 未完整傳入；未發布的截斷 `NEW/report-candidate.md` 保留，完整報告由已驗讀的前段及獨立尾段組成，不覆寫失敗草稿。這是文件傳遞失敗，不是候選或播放測試結果。[E11]

## 7. 需求至證據完成稽核

| 明確要求 | 本次履行與界線 |
| --- | --- |
| 沿用實檔、凍結素材、已完成修補；不重建工具 | E1／E4 的 hash 核對，E2 確認已修項；只有 TEMP 反例及本地報告新增。 |
| 完成 case08 Oracle attempt2 | E2 已完成，E3 獨立確認 B1；不是只採用子任務通知。 |
| 安全／量測准入後才使用 HA1CSQTM 有界診斷 | E2／E3 令准入失敗，本目標 device／GUI／live playback 為 0，未繞過 gate。 |
| 助理自行操作，不要求監督或點擊 | 分析、反例及文件由助理完成；未要求人工協助。 |
| 維持 1920x1200@60，不降 FPS、解析度、畫質 | E4／E8 確認固定素材；本目標沒有改動素材或播放設定，也未把來源圖當接收畫質保證。 |
| 不改 Windows 產品、不新增使用者必備依賴、不碰其他裝置／無關視窗 | 沒有 Windows／Android 產品實作、設定或桌面操作；反例僅標準庫及既有 uv／flake8 開發驗證。 |
| 保存 APK、App 資料、繼承修改、全部失敗；不發布 GitHub | 未安裝、清資料、刪除、commit、push 或發布；舊備份及失敗證據原地保留。E11 核對候選及既有證據未漂移。 |
| 本地 Markdown：事實、步驟、證據、來源／接收端區分、根因或缺證據、最小建議 | 本報告第 1 至 6 節；工具根因已證實，播放根因未知，未混稱。 |
| 無法准入時提供阻擋原因與解除條件 | 第 3、4 節及 E3；沒有繼續修工具、反覆實播或挑樣。 |
| 離線測試不冒充改善，未知實體呈現／跨端延遲為 N/A | 第 1、2、3 節明確限制，效能與品質結論未成立。 |
| 不要求產品修補、A-B-B-A、產品提交；不宣稱原目標完成 | 本目標只交付診斷及阻擋證據；原產品目標維持取消。 |

## 8. 未執行與剩餘風險

未進行本輪實機操作、runtime promotion、完整產品測試、Gradle build、產品修補、A-B-B-A、獨立接收畫質測試、物理呈現／跨端延遲量測或產品提交。既有 green 測試與來源圖都不能補上這些證據。

**下一個最小實作：只修 B1 的 primary／secondary 持久化與未確認 cleanup 表達，沿既有測試接縫補三情境。** 在它及後續准入條件成立前，不啟動新的實機播放。
