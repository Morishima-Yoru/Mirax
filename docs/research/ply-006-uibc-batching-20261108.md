# PLY-006：UIBC 無損分組候選

日期：2026-11-08。候選實作、有效行為 RED／GREEN、Parent 受影響回歸及資源批次 **46 suites／568 tests、assembleDebug、獨立 resource gate 2／3 APPROVE** 已通過。不是原工單或實機驗收完成；同批 016／018 與退稿歷史見 [資源生命週期交付](ply-016-018-resources-20261108.md)。

## 實際差異

- `UibcTouchChannel.writeContacts` 沿用 `touchReports`／`hidcPacket`，完整串接同一接觸群的 HIDC frames，再呼叫共同 `write` 一次。
- 類型 2 十個含空槽報告由十個 `writeRunner` task 變一個；共同 `write` 未改，該 task 內只有一次顯式 `OutputStream.write`。這不是一個 TCP 封包的保證。
- 不跨事件、MOVE、筆壓或 hover 合併。描述元、筆、UP、disable／re-enable、close／epoch 仍是原有屏障；PictureContactState、Activity、packet builders 與原失敗政策未改。
- 僅另加中性 `bindSocket` 測試接縫：正式預設仍委派原 binder；JVM fixture 以 no-op 取代並還原，listener 僅綁明確 `127.0.0.1` 的自有 ephemeral port。

## 可追溯證據

1. 最終 **RED03：21 tests／4 個真正 comparison assertion failures**，產品只有中性 routing seam，仍執行原逐報告 grouping；不把此 source hash 冒充最原始 source。
2. 只套分組修補後 **GREEN02：21／21**；RED03／GREEN02 測試 hash 完全相同。
3. Parent 真跑三個受影響 suite：channel **21**、packets **26**、contact state **16**，共 **63 tests，零 failures／errors／skipped，exit 0**；完整 XML 在下一輪 build 前保留。
4. Parent 實讀產品／測試 delta 與共用 caller，並核對兩個 owned source 加九個 frozen hash：007、003、decoder／AVC／R1 全不變。

四項 RED 入口：`formedContactGroupsUseOneTaskEachAndPreserveOrderedSamples`、`descriptorClearAndDisableKeepSeparateGroupAndPenTasks`、`rapidCloseReopenDiscardsOldQueuedContactGroups`、`groupedWriteFailureEndsInputAndInvalidatesQueuedSamples`。

完整 wire bytes 以實際首幀 scan time 重建原 builder 預期，再比對全部 frame／槽序／空槽／HIDC header；相鄰 MOVE、重複 pen／hover、UP 與 empty 都各自保留。peer reset 測試觀察 input unavailable、generation 前進與本地接觸結束，不使用私有欄位。

## 身分與保全

- Channel SHA256：`40d30b01638992afc403cafd6521064337741703401aae7e8574f83312801c28`。
- Test SHA256：`95023965a6b68420b6fc3570469803dd3c4fa4aeb3c7e7f783f18c74cf69fde8`。
- Proof root：`.slim/deepwork/offline-ply-20261107-361502a0/`；Parent 依據為 `ply006-parent-verification.json`、`ply006-parent-input-regression.log` 及三份 Parent full-suite XML，writer 歷史見 `ply006-implementation.md`。
- 最初 source／seam-only／修正版、所有初次 fixture timeout／錯誤 callback 假設、被拒驗證及最終 RED03／GREEN02 均保留，不將失敗改寫成 clean RED。
- 原 bytes／CRLF 保留；Git index 的 LF 與現有檔案 CRLF 造成 raw diff EOL churn，未修改 Git config。尚未 stage／commit／push；沒有把繼承修改夾入提交。
- 本階段最新未安裝 APK SHA256：`E022F3981BFC9C273137C872AC1069E8143AE470B2C0D3C45A4078A185393F14`；完整整合與審查證據在 `resource-parent-rg01-verification.json`、`resource-gate-rereview02.md`、`resource-gate-parent-final.json`。初審 1／3 因同批 018 的 RG-01 拒絕，原 565 tests／APK 與退稿保留；006 source／test 身分未變，不把 007 的舊 486 tests 當本候選驗收。

## 誠實限制與待驗

- 最初 17-test baseline 早於 binder 安全澄清，曾走既有 binder 呼叫路徑，可能列舉 host NetworkInterface；沒有蒐集其 NIC 結果或另執行探測命令。後續隔離 fixture 的證據與該歷史明確分開，不宣稱所有歷史執行完全沒有 host platform calls。
- 未強制造出同一個 write 已送部分前綴才失敗；不承諾來源回滾。錯誤仍走原 Log／epoch／input generation／socket close 路徑。
- 可選 contact-maximum INPUT_REPORT 分支未由公開 API 觸發；只核實未改的程式與順序，不冒稱已執行。
- 不解決既有無限期 TCP 阻塞。未測真實一般觸控／S Pen、Windows 接收、畫面外／控制項遮擋的實機互動，沒有觸控延遲或效能收益；未觀察 AC 不勾選。

離線交付條件已完成；實機／效能項仍須未來明確重新授權，依原 AC 與共同驗收執行，不以本次 build／gate 閉原票。
