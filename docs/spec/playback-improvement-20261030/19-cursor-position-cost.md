# PLY-019 游標純位置更新的排版成本

- ID: PLY-019
- priority: P2
- type: 效能
- triage: ready-for-agent（LOCAL ONLY）
- status: blocked（缺實機位置排版成本與合格 A；本輪不開工）
- Dependencies: [PLY-018](18-cursor-resource-lifecycle.md)、[PLY-001](01-real-cast-diagnosis.md)；本單不是 001 的前置。
- Start conditions: 018 世代與資源邊界已驗證，001 後有合格 A；實際收到游標位置封包並觀察到位置路徑的 layout／主執行緒成本才改碼，否則 not-applicable。

## Scope

- 只減少純游標位置變動造成的排版工作，保持每個有效位置、形狀、hotspot 與可見品質。
- 依 [共同驗收](acceptance.md) 分開功能正確性與實測效能；量測缺失不轉成零延遲或已改善。
- 僅本地候選規格，不啟動已取消工作，不為 001 新增工具或量測前置。

## Problem Statement

MicrosoftCursorChannel 已有獨立 UDP reader，bitmap 只在 shape 完成時解碼；本單不是重新建立游標接收執行緒或逐幀 bitmap 快取。
位置 callback 在主執行緒呼叫 PictureActivity 的 layoutCursor；位置改變會改 margins 並重新提交 LayoutParams，可能帶來不必要排版成本。
目前沒有實際位置流量、layout 成本或可見延遲量測；靜態呼叫關係只是假說，不足以接受效能修補。

## Solution

- 先在同一真實來源與負載確認純位置更新觸發的 LayoutParams／requestLayout 次數及主執行緒 self-time。
- 最小改動使用既有 cursor View 的 translation 移動；shape 尺寸、縮放或方向真的改變時才更新必要幾何。
- 仍逐一處理每個有效位置，不新增 coalescing、節流或丟更新；以減少排版而非降低更新品質取得收益。
- 座標依可見畫面軸、實際縮放與 crop，再套用 hotspot；幾何變化後重算，不沿用舊 translation 偏移。
- 只對有合格 A-B-B-A 與品質證據的成本指標宣稱收益；實際游標呈現延遲須另有影片層觀察。

## User Stories

1. As an app user, I want 游標持續跟上每個有效位置, so that 最佳化不會讓快速移動缺段。
2. As an implementer, I want 純位置使用 View translation, so that 不必為移動重新提交排版參數。
3. As an image consumer, I want hotspot 與可見畫面軸一致, so that 游標指向仍與 Windows 畫面吻合。
4. As an orientation user, I want 轉向與縮放後重算位置, so that 舊幾何不會累積成偏移。
5. As an activity owner, I want 保留 018 的世代隔離, so that 舊連線位置不會套到新游標。
6. As an acceptance reviewer, I want 功能位置與排版工作數可重現, so that 少一次 layout 不會冒充可見延遲收益。
7. As an investigator, I want 實際游標延遲由高時間解析度畫面證明, so that callback 時間戳不會冒充面板呈現。

## Implementation Decisions

- 沿用 MicrosoftCursorChannel、PictureActivity 與既有 cursor ImageView，不新增 renderer、接收 worker 或輸入管線。
- 純位置只更新 translationX／translationY；明確固定 layout 基準，避免 margin 與 translation 重複累加。
- LayoutParams 的寬高只在 shape 或有效幾何改變時提交；同尺寸 shape 換圖不製造額外尺寸排版。
- 座標保留現有取整語義，依實際畫面矩形計算 scale、hotspot 與裁切，等比、鋪滿、拉伸、原寸皆適用。
- layoutPicture、轉向、容器 resize、縮放與 shape／hotspot 更新後，以最新畫面與最近有效位置重算幾何。
- visibility、控制項遮蔽與游標層級維持既有語義；不可讓游標跑到畫面外或越過本來遮住它的手機控制項。
- 接收與 UI 更新沿用 018 的 epoch 檢查；close 隱藏、重連及新 shape 不帶入舊代座標或舊 translation。
- 不更動 Surface、decoder、來源模式、一般觸控或 S Pen；不為此快取整份 session snapshot。

## Testing Decisions

- 使用既有位置回呼與畫面幾何接縫，必要時僅加入最小 View 更新觀察；不建立通用排版測試框架。
- 對同一有效位置序列驗證每個目標座標、hotspot 取整與更新數；結果與既有正確映射相等，不只檢查最後位置。
- 純位置且尺寸／幾何不變時，該路徑 LayoutParams 提交及主動 requestLayout 次數應為 0；形狀／幾何變更另計。
- 覆蓋四種縮放、crop 邊界、非零 hotspot、轉向／resize 後首個位置、隱藏再顯示、控制項遮蔽與舊代晚到。
- 修改前凍結主要成本指標、單位、窗口與 delta；同源 A1-B1-B2-A2 各完整 45 秒，依共同驗收比較 self-time 與排版工作。
- 真正呈現延遲的主張必須有自有高時間解析度影片層觀察與可辨識起點／游標結果，不以 callback timestamp 代替。

## Acceptance Criteria

- [ ] 有實際游標位置封包與 layout 成本證據；沒流量或成本不顯著就保留 not-applicable，不硬加最佳化。
- [ ] 018 與 001 的依賴證據可追溯，合格 A 不僅是 001 診斷完成或協商成功。
- [ ] 每個有效位置都到達精確預期座標，未新增 coalescing、節流、丟更新或僅保留最後位置。
- [ ] 純位置路徑不提交 LayoutParams、不主動 requestLayout，附對應工作數而非僅推測較便宜。
- [ ] shape 尺寸／有效幾何變更才更新尺寸，hotspot 改變與同尺寸換圖的位置仍正確。
- [ ] 四種縮放、可見軸、crop、轉向與 resize 的目標座標通過，沒有舊 margin／translation 偏移。
- [ ] 控制項遮蔽、游標顯隱與畫面外邊界維持正確，不改一般觸控／S Pen 接觸語義。
- [x] 舊 epoch callback、close/open 與 shape 更替不讓舊位置覆寫當前游標。
- [ ] 合格 A-B-B-A 的主要成本兩配對收益皆大於 delta，A 漂移未超門檻，沒有只靠功能計數宣稱效能通過。
- [ ] 完整動態、游標可見品質、影片、音訊與互動未退步；無收益標 performance-not-accepted 並保留證據。
- [ ] 宣稱真實游標延遲改善時附同源 A-B-B-A 高時間解析度畫面證據；缺失則該項 N/A、不宣稱下降。
- [ ] 交付分列功能位置／工作數、診斷適用性及效能結果；相關整合與清理依共同驗收記錄。

## Out of Scope

- 018 的資源／解碼／世代修補、[PLY-020](20-snapshot-projection-cache.md) 的 snapshot 快取、游標更新合併或新增硬體游標協定。
- UIBC／S Pen、MotionEvent 歷史採樣、Surface 或 decoder 重建、影片降質與降低游標更新品質。

## Further Notes

- 遵守 [ADR 0002](../../adr/0002-visible-picture-axes.md)、[0003](../../adr/0003-picture-scale.md)、[0005](../../adr/0005-projection-orientation-lock.md)。
- [追加機會研究](../../research/mirax-additional-opportunities-20261031.md) 提供靜態線索，不代表目前來源會送游標封包或實機已量到收益。
- 本單沒有 runtime 或實測結果；不可觀察的實體呈現延遲維持 N/A，不新增獨立量測工具前置。

## 2026-11-21：本輪不開工

[PLY-018 封存](18-cursor-resource-lifecycle.md#L93-L107) 只核實三輪游標 epoch 1／3／4 的本地綁定與整體斷線；未留首包、成功形狀更新或退休確認。這不是位置封包、回呼頻率或回收成本證據，也不能推論游標從未移動或收到零封包。

沒有可歸因於純位置更新的 `LayoutParams`、`requestLayout` 次數或主執行緒 self-time，合格 A 仍 0／2。**不改排版**；成本未知，不記為不顯著或已改善。不重新採樣、不重跑投放、不重開 Edge。

2026-11-23：離線驗收逐條核對（1／12）

已勾（1）：AC8 `MicrosoftCursorChannelTest.oldEpochCallbacksCannotOverwriteNewSession`（epoch callback 與 close／open 更替不讓舊位置覆寫當前游標）。注意此為 channel 層，非 PictureActivity View 斷言。

未勾（11）：AC1–AC2 需實際游標位置流量與 layout 成本證據，以及 018／001 的合格 A 依賴；成本不顯著時保留 not-applicable。AC3–AC7 需 `PictureActivity` 的座標、`LayoutParams`／`requestLayout` 工作數、四種縮放與 crop、遮蔽與顯隱邊界驗證；測試源中無 `layoutCursor`／`translationX`／`requestLayout` 相關斷言。AC9–AC12 為 A-B-B-A 成本、品質不退步與交付措辭。

**結論：本單目前為 not-applicable**，因為缺少游標流量與 layout 成本證據；在取得該證據前不實作、也不勾選。

驗證：`MicrosoftCursorChannelTest` 45 項全綠；全套 57 suites／681 tests 零失敗。不宣稱游標延遲下降。

### 2026-11-23：AC1 仍不成立，AC2 依賴條件已列（維持 1／12）

- **AC1 仍不成立**（我先前一度把它勾上，已撤回）：它的跳路條件是「沒流量或成本不顯著」，而本檔記的是「成本未知，不記為不顯著或已改善」。後者明確排除了前者。：本檔 2026-11-21 段明寫「沒有可歸因於純位置更新的 `LayoutParams`、`requestLayout` 次數或主執行緒 self-time，合格 0／2」舎「不改排版；成本未知，不記為不顯著或已改善」。
  AC1 自己寫「沒流量或成本不顯著就保留 not-applicable，不硬加最佳化」——本檔正是這麼做的。
- **AC2 依賴證據已列出**：PLY-018 封存只核實三輪游標 epoch 1／3／4 的本地綁定舎整體斷線，本檔明寫「這不是位置封包、回呼頻率或回收成本證據」——即依賴條件不成立被如實記錄，而非被假設成立。

本輪未操作裝置、未宣稱游標延遲下降。
