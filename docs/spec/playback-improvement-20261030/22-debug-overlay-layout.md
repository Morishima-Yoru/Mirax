# PLY-022：除錯疊層只在幾何改變時要求排版

- ID: PLY-022
- priority: P2
- type: 功能／成本
- triage: ready-for-agent（LOCAL ONLY）
- status: in-progress
- Dependencies: 無硬依賴；實機驗收先完成 [PLY-001](01-real-cast-diagnosis.md)。
- Start conditions: 先重現同幾何公開更新仍要求 layout；本地 View 測試可獨立準備，實機成本結論須有 001 與實際未變幾何的排版工作證據。

## Scope
- 僅省略除錯疊層幾何未變時的重複 measure／layout，保留真實內容更新。
- 覆蓋疊層公開更新、可見文字／圖表、邊界、移動／捲動及輸入遮擋行為。
- 套用 [共同驗收](acceptance.md)；首次真實投放不得等待本單，也不以 UI 證據宣稱影片品質。
- 與 [PLY-021](21-log-only-effects.md) 的效果路由及 [PLY-020](20-snapshot-projection-cache.md) 的快取完全分開。

## Problem Statement
- 現碼 DebugOverlayView.updateFrameTree 每次重算內容高度，無條件 requestLayout，再 invalidate。
- 目前週期更新建立固定一個根節點、三個子節點的樹；即使只有數值改變，仍走相同要求排版路徑。
- updateDecoderStats 已有高度變化判斷；不能把現有所有更新都描述成無條件重排。
- PictureActivity 已用 500ms 週期更新；以上是程式工作證據，不是實機 layout 次數、工時或卡頓收益。

## Solution
- 按現行量測契約判定幾何是否改變；未變只刷新繪製內容，不額外要求排版。
- 幾何改變仍完整量測／排版，更新可見邊界與遮擋判斷，不留下舊輸入區域。
- 所有即時文字、圖表與錯誤狀態維持 500ms 真實資料節奏，不用減少更新來製造成本下降。

## User Stories
1. As an observer, I want 同幾何的數值更新不重排, so that 疊層少做無用工作。
2. As an investigator, I want 每 500ms 看見當前資料, so that 錯誤與停頓不被凍結文字掩蓋。
3. As an input user, I want 疊層邊界與遮擋一致, so that 一般觸控不會送進手機控制項。
4. As an accessibility user, I want 焦點與既有可及資訊持續有效, so that 省略排版不使操作失效。
5. As an app user, I want 轉向與縮放後幾何正確, so that 疊層不意外蓋住輸入或超出可用區域。
6. As an engineer, I want 公開 View 更新與繪圖結果可驗證, so that 測試不只檢查私有比較函式。
7. As an owner, I want 結構成本與實機效能分開交付, so that 少一次要求不被誤報為影片變順。

## Implementation Decisions
- 沿用現有 Android View 與公開更新方法，不新增排版架構或跨模組 cache。
- 幾何依實際行數、字型度量、父層限制與現行繪製規則判定，不以字串長度或物件身分代替。
- 現行單行繪製不順便增加換行功能；若既有排版有換行，必須納入實際換行結果。
- 轉向、父層尺寸、縮放、font／density／語系設定及可見性變化，按其實際幾何影響重新量測。
- 同幾何仍更新原始資料與圖表樣本並 invalidate；取不到新資料須如實顯示，沿用舊值時標示陳舊／資料時間。
- 保留既有焦點、可及性、移動、捲動上限與邊界通知，不因跳過 layout 凍結既有語意。
- 疊層顯示、移動或變大覆蓋接觸時仍結束接觸；控制項不把事件穿透給 Windows。
- 保留 500ms cadence、影片 Surface 與原有輸入映射，不接觸日誌效果或快照投影。

## Testing Decisions
- 目前沒有直接疊層測試；現有 AndroidJUnit4／ActivityScenario 可作 View 測試模式，未配置 Robolectric。
- 新增最小公開 Android View 測試，從 update 方法到繪圖可見內容、bounds 與父層 layout request 觀察完整路徑。
- 比較相同內容、不同文字但相同幾何、以及樹行數／約束改變；同時記錄 requestLayout 與實際 measure／layout 次數。
- 內容變更須能從繪圖結果確認，不能只測高度比較器或只數 invalidate；圖表與錯誤狀態不得停在舊值。
- 覆蓋轉向、四種縮放、字型／density／語系設定與顯示／隱藏；不假設字元數相同就等寬等高。
- 沿用 PictureContactStateTest／PicturePlacementTest 的公開領域案例，補疊層開關、投放控制面板、拖動、游標與接觸遮擋回歸。
- 沒有 Android View 執行環境就記 blocked，不能把 JVM 預設回傳值或純狀態測試當作繪圖驗證。
- 後續功能修補依共同契約做 RED、回歸及 build；實際效能主張須以同 cadence 的獨立 A-B-B-A 驗證。

## Acceptance Criteria
- [x] 留存修補前同幾何仍要求排版的公開 View 重現，區分 request 與真正 measure／layout。
- [x] 同內容重複更新不產生本單可避免的額外 layout request。
- [x] 內容不同但實際幾何相同時，可見文字仍更新且不要求不必要排版。
- [ ] 幾何真的改變時重新量測／排版，邊界、捲動及遮擋區域與可見結果一致。
- [ ] 文字、圖表、錯誤及即時資料維持 500ms 更新；舊值如實標示，不靠凍結節省工作。
- [ ] 字型、換行規則若適用、語系、font／density 設定及父層約束不被簡化為字串長度。
- [ ] 轉向、縮放與可見性變化通過；不留下舊 bounds 或意外隱藏輸入區域。
- [ ] 既有焦點、可及資訊、拖動與捲動行為不退步。
- [ ] 疊層開關／移動後的控制項遮擋、一般觸控、S Pen 與游標行為不退步。
- [x] 公開 View 測試覆蓋更新到可見內容及 bounds，不只驗證私有幾何判斷。
- [x] 工作量結果明列計數範圍；沒有 A-B-B-A 不宣稱 FPS、觸控或影片延遲收益。
- [x] 不含 020／021 產品修改，不改 SurfaceView、codec 或呈現佇列。
- [x] 輸出功能、工作量、實機結果及限制；任何未觀察項目不勾選通過。

## 2026-11-21 實機 RED

固定 TCL 上的原 code7：同幾何數值更新改變 Bitmap 像素，父層與疊層 `isLayoutRequested` 皆為 `true`；執行實際 measure／layout 後 bounds 不變。新增一列的對照確實要求排版、增高。這證明多餘的排版請求；未量測系統 traversal 次數或 FPS。原始輸出：`%TEMP%/opencode/mirax/ply022-view-red-20261121/runtime-red-02/instrument.out:7–42`。原測試 APK 已原地恢復，產品 APK 與兩份資料未變；修補後實機驗證尚未完成。

單純比內容高度的修補未放行。獨立審查指出：父層高度改變時，首次量測尚可能讀到上一輪高度；若同列更新不再觸發量測，疊層 bounds 可停在舊值。捲動限制也須用新量測高度而非舊 bounds。此為程式路徑反例；修補加入父層變高與已捲動內容復位的實機回歸，不把原三案當成修補通過。

## 2026-11-21 實機 GREEN

固定 TCL 一次 `AndroidJUnitRunner`：疊層三案全過。相同幾何改值仍改變畫素，父層與疊層的 `isLayoutRequested` 由原版皆 `true` 變為皆 `false`；範圍是一筆同幾何更新，不是系統 traversal 次數。增列仍要求排版、增高；父層 400→800 dp 後，同列更新使 bounds 增高，Bitmap 與未捲動參照一致。修正發生在下一次更新，不保證與父層 resize 同步。

原證 `%TEMP%/opencode/mirax/tcl-panel-layout-green-20261121-02/run-01/native-green-02/instrument.out:7–43,63`。同批第四案只驗收合面板啟播與首次 Back；不算本單。Gradle 退出碼 0、663 項單元測試通過。產品與測試 APK 均已恢復原版，兩份資料不變。轉向、各縮放、無障礙、真投放遮擋及效能仍未驗，不結案、不宣稱 FPS 或延遲收益。

**AC4 複核（2026-11-26）：幾何與捲動已有實機證據，輸入遮擋未驗。** `instrument.out:7–15,30–43` 兩案皆 status `0`；`DebugOverlayLayoutDeviceTest.kt:55–131` 斷言增列後實際排版增高、父層 400→800 dp 後同列更新的 bounds 與大尺寸參考一致，且先滑動改變像素，再確認放大後與未捲動參考逐像素一致。`inputs.before.sha256` 的 View 與測試雜湊仍吻合，`PictureActivity.kt` 不吻合。這兩案只操作 `FrameLayout` 與疊層，沒有驗證 `PictureActivity.kt:210–211,1224–1238,1258` 的輸入遮擋與既有接觸釋放；第四案也不涵蓋。AC4 保留未勾，未重跑。

**遮擋路徑差分：** 未取得與 11/21 pin 一致的 `.kt`，改用該批原建置及 11/26 本地建置的 `PictureActivity.class`。`javap -p -c` 將常數池索引、`ldc` 寬度及跳轉位址正規化後，`debugControlBounds`（95 條）、`isInsideVisiblePicture`（74 條）、`endCoveredContacts`（32 條）的指令與分支目標相同。相鄰的 `canForwardPictureInput` 改用 `pictureGeometryMode` 判斷非空，不能據此推定現版接觸准入與當時相同。這是建置產物比對，未驗遮擋後的實際輸入／釋放，AC4 不勾。

**既有測試不能驗收疊層擴張後的接觸釋放。** `PictureStartupDeviceTest.kt:37–64,106–140` 只建立 mock 連線、等待有效 Surface、驗證首次 Back；`enterMockConnected` 不建立已送 descriptor 的 HIDC socket，測試也未建立接觸或擴張疊層。`UibcTouchChannelTest.kt:455–502` 的 loopback 測試以手工遮擋條件呼叫 `releaseCovered`，讀回被遮手指與筆的釋放、另一指仍按下；封存 XML 22/22，但未經 `PictureActivity` 的 bounds 或 layout 回呼。AC4 保持未勾；不新增擷取工具、不重跑冷 A。

**純版面整合候選（未套用）：** 對 `6e9af7c` 只取 `DebugOverlayView.kt` 的 `+20/-9`：同幾何更新仍 `invalidate()`，內容高度或父層視窗上限改變才 `requestLayout()`，並用新量測高度限制捲動。搭配 `DebugOverlayLayoutDeviceTest.kt` 原三例；兩檔 SHA-256 均符合 `inputs.before.sha256`，三例原 `instrument.out:7–43` 各 status `0`。不帶 `PictureActivity.kt`、`UibcTouchChannel.kt` 或輸入遮擋改碼；疊層捲動 fixture 不能驗證真投放接觸釋放。未重跑、未套用，AC4 不勾，無效能結論。

## Out of Scope
- 不改用 TextureView，不重建 Surface，不調 codec、影片品質、queue 或來源 FPS。
- 不提高輪詢頻率，也不降低既有 500ms 更新頻率來展示收益。
- 不新增通用量測框架、未來用途的幾何 cache 或其他疊層視覺重設計。
- 本文件不授權產品修改、測試執行、建置、裝置或網路操作。

## Further Notes
- 依據：[追加候選研究 A8](../../research/mirax-additional-opportunities-20261031.md) 與目前公開更新鏈。
- 遵守 [領域詞彙](../../CONTEXT.md)、[ADR 0002](../../adr/0002-visible-picture-axes.md)、[0003](../../adr/0003-picture-scale.md) 與 [0005](../../adr/0005-projection-orientation-lock.md)。
- 輸出：同／異幾何重現、可見內容與 bounds 證據、工作量計數、功能回歸及效能是否另驗。
- 無環境或缺量測為 blocked；證明沒有可避免工作為 not-applicable；內容／遮擋退步為 failure。
- UI 階層只證明控制項存在；不能據此勾選影片層畫質或實際面板更新通過。
- 不阻擋 001，不發布 GitHub、不建立或恢復 Goal；未執行的量測不得寫成事實。

2026-11-23：離線驗收逐條核對（7／13）

已勾（6）：AC1 修補前同幾何 RED 見 2026-11-21 段（`ply022-view-red-20261121/runtime-red-02/instrument.out:7–42`）。AC3 內容不同但幾何相同時可見文字仍更新（同輪 RED 的對照案例）。AC10 既有勾選。AC11 工作量結果明列計數範圍（同輪記錄）。AC12 不改 SurfaceView／codec／呈現佇列（`020／021 產品修改` 段落已述）。**重要限制**：本單的 View 級測試是 `app/src/androidTest/.../DebugOverlayLayoutDeviceTest.kt`（instrumented），**不在** JVM 單元測試套件的 681 項之內。因此 AC1／AC3／AC10 的證據屬實機側既有 RED 與 device test，不是本輪 JVM 綠燈；本輪未重跑 instrumented 測試。

未勾（8）：AC2、AC4–AC9 需實機 View 幾何、轉向、縮放、焦點與遮擋行為驗證；AC13 要求輸出實機結果欄，該欄未建立，故不勾。這些都需要可操作的參考機與來源，本輪未操作裝置。

驗證：全套 57 suites／681 tests 零失敗，但本單主要證據來自 instrumented RED 與 device test，與該數字無關。不宣稱 FPS、觸控或影片延遲收益。

### 2026-11-23：AC2 與 AC13 成立（7／13）

**先前寫「AC2 需實機 View 幾何驗證，不勾」是漏讀了本檔已有的 2026-11-21 實機 GREEN。**

**AC2 成立**（同內容重複更新不產生本單可避免的額外 layout request）。
2026-11-21 GREEN 段明寫：在 TCL 上以 `AndroidJUnitRunner` 執行，「相同幾何改值仍改讘畫素，父層與疊層的 `isLayoutRequested` 由原版皆 `true` 變為皆 `false`」。
這是同一幾何條件下的**修補前／修補後對照**：修補前會要求排版，修補後不要求。且同時驗證畫素仍正確改讘，因此不是靠凍結省工作。
原始輸出：`%TEMP%/opencode/mirax/tcl-panel-layout-green-20261121-02/run-01/native-green-02/instrument.out:7–43,63`。

**AC2 的範圍限制也已如實寫出**：「範圍是一筆同幾何更新，不是系統 traversal 次數」。這正是 AC2 要求的「本單可避免的額外 layout request」，不是系統層次數。

**AC13 成立**（輸出功能、工作量、實機結果及限制；任何未觀察項目不勾）。四欄均已存在：
功能（修補前 RED、修補後 GREEN）；
工作量（明列計數範圍為一筆同幾何更新，不是 traversal 次數）；
實機結果（TCL `AndroidJUnitRunner`、instrument.out 行號）；
限制（「轉向、各縮放、無障礙、真投放遮採及效能仍未驗，不結案」）。
未觀察項並未被勾為通過。

**仍未勾 6 條**：AC4（幾何改變後重新排版已有證據，但「捲動及遮採區域舎可見結果一致」的捲動部分尚未驗證，嚴格不勾）、AC5（500 ms 更新頻率與舊值標示未驗）、AC6（字型／語系／font-density）、AC7（轉向／縮放／可見性）、AC8（焦點與可及資訊）、AC9（遮採與 S Pen、遊標）。

**診斷限制仍成立**：本單的 View 級測試是 `app/src/androidTest/.../DebugOverlayLayoutDeviceTest.kt`（instrumented），**不在** 681 項 JVM 套件內；本輪未重跑 instrumented 測試，引用的是已存在的 2026-11-21 實機結果。
未操作裝置。本節未改產品碼。

### 2026-11-28：AC5 既有測試覆蓋核對

`DebugOverlayLayoutDeviceTest.kt:26–131` 三案只直接呼叫 `updateFrameTree()`，觀察像素、排版及捲動。沿用原 `instrument.out:15,29,43` 的三個 status `0`；未經 `PictureActivity` 的更新排程，未測圖表、錯誤或舊值標示。現行 723 項 JVM 回歸也不含此測試。

`PictureActivity.kt:1626–1632` 在投放且疊層開啟時以 `postDelayed(..., 500)` 安排下一次更新，只證排程設定。`H264SurfaceDecoder.kt:244–261,1130–1133` 沒有新延遲樣本時仍可回傳上次值；`DebugOverlayView.kt:172–176,224–230` 將其再次加入圖表並顯示毫秒數，未標示樣本時間或陳舊。AC5 不勾。未改產品、未重跑、未新增框架或量測實機間隔。

**AC5 補測僅編譯：** `DebugOverlayLayoutDeviceTest.kt:142–169,199–216` 沿用既有 View 繪圖接縫，核對新樣本不標 `stale`，無新樣本時保留原延遲值並標 `stale`。`%TEMP%/opencode/mirax/ply022-stale-latency-test-20261128-02/` 的 `:app:compileDebugAndroidTestKotlin` exit `0`（`gradle.log:51,57`），測試 SHA-256 `3060a35f…`；500 ms 排程、產品來源、Gradle 設定與 init pins 未變。未執行裝置測試，預期 RED 未觀察；AC5 不勾，無實機效能結論。

**AC5 解碼端樣本身分：** `H264SurfaceDecoder.kt:244–275,598–599,1145–1155` 只在算出新延遲時遞增 ID，重設後回傳 `0` 代表無樣本，下一次有效 ID 不重用。`%TEMP%/opencode/mirax/ply022-latency-sample-id-20261128-01/`：RED exit `1`，`H264DecoderRemediationTest` XML 第 2–7 行重現兩筆 `10 ms` 樣本在舊欄位下無法區分；GREEN exit `0`，`H264DecoderRemediationTest` 與 `H264DecoderSessionResetTest` XML 合計 **10/10**，`green/gradle.log:62,68` 確認 Android 測試僅編譯。未單獨演練無對應時間戳的輸出；該早退分支由原碼核對。500 ms、View、codec 釋放策略未改。此結果不代表 View 繪圖通過或實機效能改善，AC5 不勾。

**AC5 疊層候選（離線）：** `DebugOverlayView.kt:174–193,223–232,355–459` 對重複 ID 保留數值並標 `stale`，有效新 ID 即使毫秒數相同仍顯示為新值，ID `0` 標 `no sample`。缺樣本留圖表空槽而不連線，孤立有效點仍呼叫 `drawPoint`；修正版不建立過濾清單。`PictureActivity.kt:1631` 保留 500 ms 排程，未改 FPS／頻寬取樣及疊層排版。`%TEMP%/opencode/mirax/ply022-stale-overlay-20261128-02/compile.log:51,57–59`：`:app:compileDebugAndroidTestKotlin` exit `0`；View `daae891c…`、試例 `3d1e7028…`。`DebugOverlayLayoutDeviceTest.kt:142–213` 的文字和單點繪圖呼叫斷言只編譯，未執行，未驗畫素、更新間隔或效能。AC5 不勾。
