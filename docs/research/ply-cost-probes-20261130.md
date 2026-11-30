# PLY 成本探針 20261130（Ticket 08，#71）

只記錄。零實作，零裝置，零提交。快取／游標路徑 0 行產品碼。
數字逐字抄錄；無手算主指標。`UNKNOWN` 非 `PASS`；`N/A` 非 `PASS`。

## 範圍

- 本 lane 非 PLY-008 RTP 實作；只做離線成本探針＋裁決。
- 新增檔案僅 3 個：`tools/bench/ply08-*.py` ×2＋本檔。未改產品碼、
  未改既有測試、未碰 spec／ledger／runner／trace_summary。
- 全程無 adb、無 live、無 build／install／tune／push、無 host 變更。

## Pins

- Branch：`ply/checkpoint-20261129` @ `ea09ed23ecbbea47c0da3925f8132058848a6273`
  （短 `ea09ed2`）；開工前 `git log/status` 已驗 clean。
- Round-2 close：`4692b63`，200/254 checked，54 open（見下）。
- Python：CPython 3.14.2；`uv` 0.9.20；`flake8` exit 0（兩探針）。
- 探針：
  - `tools/bench/ply08-cursor-layout-cost.py`
  - `tools/bench/ply08-snapshot-cost.py`

## 唯讀輸入（file:line）

- `docs/spec/playback-improvement-20261030/19-cursor-position-cost.md:63-74`：
  AC1 要求實際游標位置封包與 layout 成本證據；沒流量或成本不顯著才留
  not-applicable。
- `docs/spec/playback-improvement-20261030/19-cursor-position-cost.md:87-108`：
  成本未知，不記不顯著或已改善；合格 A 0／2；AC1 跳路不成立。
- `docs/spec/playback-improvement-20261030/20-snapshot-projection-cache.md:63-74`：
  AC1 要求空／滿歷程同負載成本證據與實作決策；成本不值得才列
  not-applicable。
- `docs/spec/playback-improvement-20261030/20-snapshot-projection-cache.md:116-120`：
  既有離線探查差 2,038.1 B／次；缺真實事件率、主執行緒 self-time、合格 A；
  不足判 not-applicable。
- `docs/spec/playback-improvement-20261030/18-cursor-resource-lifecycle.md:97-101`：
  三輪首包／退休確認皆「未見」；本地綁定非收包證據。
- `docs/spec/playback-improvement-20261030/acceptance.md:38-62`：
  合格 A 定義、A1-B1-B2-A2、delta、品質不退步、交付紀錄。
- `docs/research/ply-round2-close-20261130.md:24-62`：
  54 open＝DEVICE_ONLY 13＋CODE 30＋LIVE 7＋DECISION 4；19 有 11 開、20 有 10 開。
- `docs/research/ply-infra-freeze-20261130.md:1-63`：
  infra pins、重用邊界、host／photon／UIBC 限制。

## 探針設計（同負載，離線）

游標探針移植 `PictureActivity.kt:1285-1321` 的提交條件：
同尺寸下僅位置變動仍比對 width／height／leftMargin／topMargin，
任一不同即計一次 `LayoutParams` 提交。固定幾何
picture 1920×1080、surface 1440×900、bitmap 64×64、hotspot 0,0。
固定負載 1000 步：對角線走位＋每 10 步一次重複（無移動）。

快照探針建模 `MiraxSession.kt:295-378` 的熱路徑形狀：
每次重建 `StandardVideoModes.kt:105-109` 過濾後的模式列
（含 `H264Level51.kt:17-23` 過濾）＋`ConnectionHistory.kt:152` 的
`runs.toList()` 淺拷貝＋解析度字串。空歷程 vs 500 筆同輸入交錯測，
每組每條件 300 次，共 12 組。`tracemalloc` 記配置量、
`perf_counter_ns` 記 CPython self-time。CPython 位元組非 ART。

執行命令（verbatim）：

- `uv run --no-project --python 3.14 tools/bench/ply08-cursor-layout-cost.py --steps 1000`
- `uv run --no-project --python 3.14 tools/bench/ply08-snapshot-cost.py --groups 12 --calls 300`
- `uv run --no-project --python 3.14 --with flake8 python -m flake8 tools/bench/ply08-cursor-layout-cost.py tools/bench/ply08-snapshot-cost.py`

## 數字（verbatim）

游標探針輸出：

```json
{
  "geometry": {
    "bitmap": [
      64,
      64
    ],
    "picture": [
      1920,
      1080
    ],
    "surface": [
      1440,
      900
    ]
  },
  "layout_params_submits": 900,
  "moves": 899,
  "pure_position_submits": 900,
  "repeats": 100,
  "size_changes": 0,
  "steps": 1000
}
```

快照探針輸出：

```json
{
  "calls_per_group": 300,
  "catalog_rows": 55,
  "checked_rows": 9,
  "count_overhead_bytes_per_group": 288.0,
  "delta_mean_bytes_per_call": 3998.2,
  "empty_mean_bytes_per_call": 10840.5,
  "empty_mean_ns_per_call": 2032566.6,
  "full500_mean_bytes_per_call": 14838.7,
  "full500_mean_ns_per_call": 2899073.7,
  "groups": 12,
  "runtime": "cpython-tracemalloc-not-art"
}
```

`flake8`：exit 0，無輸出。

## 裁決

### PLY-019 AC1：blocked，非 N/A

- AC 文本：有實際游標位置封包與 layout 成本證據；沒流量或成本不顯著
  才留 not-applicable。
- 本探針只證明合成負載下純位置提交會計數（900／1000 步、size 0 變），
  非真實流量、非主執行緒 self-time、非合格 A。
- 封存三輪零首包不能推論從未移動或零封包（`19:89` 明寫）；
  「成本未知」不等於「成本不顯著」（`19:105-106`）。
- 故 N/A 兩條逃生皆不成立。缺口：真實游標流量＋可歸因
  `LayoutParams`／`requestLayout`／main self-time＋合格 A。
  需裝置處標 UNKNOWN／blocked，本 lane 不跑裝置。

### PLY-020 AC1：blocked，非 N/A

- AC 文本：修改前已有空／滿歷程同負載成本證據與實作決策；
  成本不值得才列 not-applicable。
- 本探針差值 3998.2 B／次為 CPython `tracemalloc`，非 ART／GC／
  實機延遲／投放收益；self-time 為 CPython ns，非 main self-time。
  既有 2,038.1 B／次同樣不足判 N/A（`20:116-120`）。
- 「沒有成本證據」不等於「成本不值得」（`20:109`）。
- 故維持 blocked，不加快取。缺口：真實事件率＋main self-time＋
  合格 A。需裝置處標 UNKNOWN／blocked，本 lane 不跑裝置。

## 限制

- 合成負載非真實來源；游標 900 提交不能換算實機排版成本。
- CPython 配置／ns 不能代表 ART、GC、主執行緒、面板或跨端延遲。
- 無合格 A（仍 0／2）；無 A-B-B-A；無 FPS／延遲結論。
- 無觸控／S Pen／音訊／畫質觀察；皆 UNKNOWN。
- 本檔不勾任何 AC；不改任何 spec。

## 驗證交接

Parent 驗新增 3 檔＋探針輸出＋file:line 後再提交。
本 ticket 無後續動作。
