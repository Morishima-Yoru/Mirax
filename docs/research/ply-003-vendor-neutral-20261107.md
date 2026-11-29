# PLY-003：廠商中立硬體解碼選型

日期：2026-11-07。離線修補、回歸與獨立審查已通過；實機驗收仍 blocked，原工單未結案。

## 新契約與最小修改

- 依使用者新要求，所有 `hardware == true && modeSupported == true` 的 AVC decoder 同等資格，不因 MTK、其他廠商、component 名稱或 performance point 被優待。
- `H264CodecSelector.ranked` 只做篩選，保留平台提供的候選列舉順序。刪除 MTK 常數與排序，沒有新增排名、隨機、輪替、設定或依賴。
- 第一個候選建立失敗才試下一個可行硬體；全部建立失敗後仍走既有 MIME fallback。未知硬體標記、未知模式與軟體候選仍不算已證實可行硬解。
- performance point 缺失保持 unknown；缺失或 false 不改變資格與順序。低延遲 vendor／Android／省略階梯、codec 重設及 AVC 參數集／R1 不變。
- 平台清單改變時，可能選到不同 component；這是列舉順序的結果，不是跨系統版本固定選同一顆的承諾。

## 實際驗證

| 項目 | 已核實證據 |
|---|---|
| 有效行為 RED | 原 selector SHA256 `81f8040c0a001f4b5218b0c9cd20460839891611fbecdedf0e9620661c34bea6`；18 tests 中 8 項斷言失敗，沒有編譯／基礎設施 error。包含非 MTK 在前仍被舊政策跳過，以及公開 decoder lifecycle 的硬體嘗試順序。 |
| 聚焦 GREEN | `H264CodecSelectorTest` 14 項、`H264DecoderPlatformFailureTest` 4 項，全數通過；覆蓋反轉列舉、MTK 原位置、能力篩選、performance points、不成功硬體與 MIME 次序。 |
| Parent 全量回歸／build | 實際執行 `:app:testDebugUnitTest :app:assembleDebug`，exit 0；解析 44 suites／458 tests，failures／errors／skipped 全 0。 |
| 獨立審查 | Oracle inventory gate 第 1／3 次通過：無重大缺陷；只核准本次廠商平等修補與有限離線准入，不核准實機、原票結案或後續未實作程式。 |
| 繼承變更保全 | 13 項不在本輪修改範圍內的原檔 hash 不變；原 11 個 tracked dirty 檔的完整 diff 與開始時相同。另兩項 baseline 檔是本次明確授權的 selector／platform test。 |
| 新 selector | SHA256 `02919be27a29bac55f8409dbc390d0b564037c76dc3563d48422e7fc88c126b3`。 |
| 離線 APK | SHA256 `20a8199db285d346679a691b84f9d8875b687095694ebfb361ff27d90f1db754`；未安裝。 |

凍結檔案：`H264SurfaceDecoder.kt` 仍 `4e468f85608b5e308039ad5a9497a720f72bdea8422edd9342caaf28d9554539`，`AvcParameterStore.kt` 仍 `a1eedd1167b1f4466eb15b54f73eafafa49130d0e6d41e4ba4d4e6aad0fbf741`，`AvcCodecInput.kt` 仍 `6877c577d5f1defa2325c5a475699db4739d34346cdf44388b232e236f335ecd`。

原始 logs、exit、完整 RED／GREEN testsuite XML、Parent 驗證 JSON 與前後 patch 保留於 `.slim/deepwork/offline-ply-20261107-361502a0/ply003-*`。報表位置額外 init 未生效的失敗亦有記錄；XML 是在 GREEN 前完整解析保全，不宣稱原始檔案逐位元複製。

獨立審查發現的非阻擋整理項只有 spec 補述後的文件快照：`ply003-parent-verification.json` 與較早 after-spec patch 保留建置時狀態；最後文件 hash／patch 另記於 `ply003-final-verification.json`／`ply003-final-spec.patch`。後續只更新證據連結與驗收狀態，程式與測試未再改動，不需重跑或追加重大重審。

## 驗收界線

- 2026-11-01 的 MTK 優先選型證據仍是當時有效的歷史，不當成本次新契約的驗收；既有 R1 審查未重開。
- 沒有裝置查詢、安裝、投放或來源操作；未證明任何實際 component、持續 60Hz、畫質、音訊、真實觸控／S Pen 或效能收益，原工單不閉單。
- 工作分支為 `omos/offline-ply-20261107`。本次產品／測試／原規格檔原先未追蹤，暫未提交，避免將繼承碼整檔夾帶；本輪差異與原文已保全。
