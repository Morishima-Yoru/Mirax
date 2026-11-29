決策：No-go（此特定架構路線；僅限設計層，不影響產品亦非產品驗收）；`microsoft_color_space_conversion` 維持 none，不宣稱畫質與 60fps。

# PLY-011：GPU 靜態高保真色度重建第一手來源審查與路徑決策（修正版）

- 日期：2026-11-02（檢索日同）
- 依據工單：`docs/spec/playback-improvement-20261030/11-gpu-color-feasibility.md`
- 目的：依據第一手官方規範與 Android / Khronos API 修正過度宣稱，盤點目前本機 `SurfaceView` 路徑與候選 `ImageReader` 接縫之生命週期、擁有權與退回邊界。

## 0. 審查修正與先前駁回歷史記錄（Rejection History）
- 先前報告將本機接收路徑誤植為「既有 SurfaceTexture」，實體代碼已由 parent 證實為 `PictureActivity` 之 `SurfaceView`（`holder.surface` -> `H264SurfaceDecoder.attachSurface`）。
- 修正「ImageReader 零拷貝匯入保留原始 YUV」之過度斷言：API 存在不等於 vendor 解碼相容性，且 Kotlin `HardwareBuffer` 需透過 NDK `AHardwareBuffer_fromHardwareBuffer` 橋接，EGL 匯入不保證 raw YUV 取樣。
- 修正「強制需要 4 個常駐 native Images」為依架構設計決策（單一 native Image 可拷貝至 GPU 累積器後立即 `close()`），但 acquireNext vs acquireLatest 之丟幀/計時影響仍為 unknown。
- 修正「CPU 讀回直接摧毀 16.67ms」之未量測斷言為客觀記憶體乘法算術；缺乏實測耗時故屬「時間未知導致 not-Go」，非「已證明預算爆表」。
- 移除「需改建整套全域渲染管線」之過廣處方；規格第 70 行明確要求：特定路線若需新渲染框架即停在 No-go，不擴展新框架承諾。
- Parent 補正：先前英文引號並非逐字引用；counter 是遞增超過 3 才歸零，官方已明稱 PES header，只是 ISO 欄位／位移未讀。另修正 LaTeX 跳脫造成的 tab 與 MB／MiB 標示；不把這些歷史錯誤當驗證。

## 1. 第一手來源審查（Verified vs Inference vs Unknown）

| 領域 / 主張 | 狀態 | 第一手來源依據（檢索日：2026-11-02） |
|---|---|---|
| M3 交換參數宣告 | verified | MS-WFDPE 2.9.1.1: `microsoft_color_space_conversion: supported` / `none`。<https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/efea2e38-5ca5-49c9-abf7-61b85df54dfd> |
| 適用幀類型 | verified | MS-WFDPE 2.9: "encode additional color information in repeat frames." <https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/2619d549-a4e3-4607-a180-f1964c61860f> |
| 四幀 2×2 色度相位 | verified | 官方參數頁：counter 0..3 依序取樣 2×2 之左上、右上、左下、右下；每個已轉換 repeat frame 後遞增。原文："resets back to 0 when it increments past 3." |
| PES stuffing 計數編碼 | verified | MS-WFDPE 2.9: Source PES 置入 counter + 1 個 stuffing bytes；Sink 依 stuffing 數量判斷 counter (1..4 -> counter 0..3)。 |
| 完整保真序列要求 | verified | 官方參數頁：counter 0 建立緩衝並複製至四個輸出像素，1..3 分別更新右上／左下／右下。原文："After the video frame with a frame counter of 3 is received, the output frame has full color fidelity." 這是完整序列的結尾，不把缺了中間相位而單獨收到 3 當成完整證據。 |
| 本地作廢與退回規則 | inference | 官方協議僅規範 counter 3 完成；運動偵測、掉幀、時間戳不連續（gap）時作廢並退回既有 Surface 屬本地安全設計，非 Source 協議信令。 |
| PES stuffing 標頭位置 | header verified／精確欄位 unknown | Parent 重讀官方原文："adds \"frame counter + 1\" stuffing bytes to the PES packet header"。位於 PES header 已知；ISO/IEC 13818-1 的確切欄位／位移仍未讀，不據名稱實作 parser。 |
| MediaCodec Surface 輸出存取 | verified | Android MediaCodec: Surface 模式下 `getOutputBuffer()` 與 `getOutputImage()` 皆回傳 `null`。<https://developer.android.com/reference/android/media/MediaCodec#using-an-output-surface> |
| ExternalOES / RGBA 取樣語意 | verified | Khronos `GL_OES_EGL_image_external`: 取樣器回傳 RGBA 向量，內部自動轉色；未保證保留原始獨立 YUV 色度取樣。<https://registry.khronos.org/OpenGL/extensions/OES/OES_EGL_image_external.txt> |
| ImageReader 格式相容性 | documented candidate vs unknown | Android MediaCodec 提及 ImageReader 可存取 raw 影像，但各晶片廠商硬體解碼器是否全相容 `YUV_420_888` 於特定解析度未經驗證。 |
| Image.getHardwareBuffer 限制 | verified | Parent 重讀 API 28+ 方法：可為 null；不支援案例包括直接透過 MediaCodec 取得的 Image。原文："The returned HardwareBuffer shall not be used after Image.close() has been called." 不把 ImageReader 間接輸出與直接 codec Image 混同。<https://developer.android.com/reference/android/media/Image#getHardwareBuffer()> |
| NDK 緩衝與 EGLImage 橋接 | API 文件引用／本機路徑 unknown | 候選 API 為 `AHardwareBuffer_fromHardwareBuffer(env, obj)`、`eglGetNativeClientBufferANDROID`；不是已存在的 Kotlin 零拷貝接縫。引用不證明本機 vendor format、raw YUV 取樣或 GPU 內部拷貝數。<https://developer.android.com/ndk/reference/group/a-hardware-buffer#ahardwarebuffer_fromhardwarebuffer> |
| setOutputSurface 相容性限制 | verified | Android MediaCodec: "The new output surface should have a compatible usage type to the original output surface. E.g. codecs may not support switching from a SurfaceTexture (GPU readable) output to ImageReader (software readable) output." <https://developer.android.com/reference/android/media/MediaCodec#setOutputSurface(android.view.Surface)> |

## 2. 本機路徑（SurfaceView）與候選接縫評估

1. **現行本機 SurfaceView 路徑：**
   - `PictureActivity.kt:140,339-350` 的 `SurfaceView`（`holder.surface`）直接接收輸出；`getOutputBuffer()`／`getOutputImage()` 在此模式回 null。現行程式沒有 raw YUV 或 GPU Image 接縫；不把這個現況推成所有可能 GPU 路徑都不成立。
2. **候選 ImageReader 接縫之擁有權與退回阻斷：**
   - **單一輸出擁有權：** 目前解碼器僅能綁定單一輸出 Surface（`SurfaceView.holder.surface`）。若切換至 `ImageReader`，一般運動畫面與靜態畫面均需經由該接縫處理。
   - **動態切換相容性未明：** 官方 `setOutputSurface()` 明確警告跨用途 Surface（例如 GPU readable vs software readable / ImageReader）可能不相容拋出異常；從 ImageReader 即時退回既有 SurfaceView 之零延遲與無縫性缺乏官方保證。
   - **緩衝生命週期約束：** 候選設計按序 acquire，不能以 `acquireLatestImage()` 丟棄相位換收益；持有達 `maxImages` 而不釋放會使生產／取得無法繼續。相位可逐次複製至 owned accumulator，不必推定同持四個 native Images。若 GPU 非同步讀取 Image／HardwareBuffer，須待不再讀取的完成同步點後才可 close，不能將「已提交 GPU 命令」當成拷貝已完成。
   - **候選所有權契約（未實作）：** codec 擁有解碼輸出；候選單一消費者持有 acquired Image／匯入 handle 至讀取完成，累積器與合成結果由同一候選 owner 持有至完整 0..3 或作廢。運動、phase 缺口、PES health 錯誤、連線／codec／格式世代改變均清有效遮罩，不借舊序列補洞；結束時待 GPU 使用完成再釋放 Image、匯入 handle、累積器與可能存在的 CPU 參考。只顯示只關輸入，不能為此停止影片。
   - **退回責任與不成立處：** 候選 owner 必須在下一幀讓原解碼器／SurfaceView owner 接手，不能讓舊合成繼續顯示。但現況 `releaseOutputBuffer(..., false)` 可能已略過相位；固定改送 ImageReader 又需要新增一般動態幀的顯示路徑。這些不是已存在的隔離接縫；本單禁止更改呈現策略或另建 renderer，因此本候選在此停止，未聲稱所有架構皆不可能。

## 3. 60Hz 定性算術預算（非實測數據）

- **幀時間預算：** 16.67 ms (60Hz)。
- **未壓縮 YUV 4:2:0 資料大小：**
  - 1920 × 1200 × 1.5 = **3,456,000 bytes**：僅假設 8-bit 4:2:0 緊密排列；實際 stride／pixel stride／alignment 與配置大小未知。
  - 若另保留四份完整相位：3,456,000 × 4 = **13,824,000 bytes**；條件性算術，不是必須同持四個 Images，也不是實測 VRAM。
  - 若採 RGBA8 合成目標：1920 × 1200 × 4 = **9,216,000 bytes**；實際格式與緩衝張數未知。
- **必列三項：** 每幀額外拷貝是否超過一輪 unknown；跨幀保留相位累積器是候選需求，但張數／配置未知；退回是否增加一幀延遲 unknown。GPU copy／合成 pass 數與同步耗時也未量測，不填 0 或固定 1 次。
- **預算結論：** CPU 讀回、記憶體拷貝、GPU 重新上傳與同步之耗時在無實測硬體數據下屬未知（unknown）；依規格「時間預算未知即不得 Go」，因此不是 Go。

## 4. 決策與邊界

- **決策：No-go**（僅針對「在現有單一解碼輸出架構下，試圖引進 ImageReader 並要求於次幀安全退回既有 SurfaceView」之特定設計路線）。
- **停步依據：** 規格第 70 行的新 renderer 停止條件，加上現行沒有 ImageReader 至一般動態顯示的既有 owner／路徑；永久改送此候選會改變呈現策略。切換相容性、缺相位與耗時未知只支持「不得 Go」，不單獨證明平台不可能，也不以缺機器假造 No-go。
- **產品狀態：** `microsoft_color_space_conversion` 保持 `none`。無產品程式碼變更、無原型、無畫質指標宣稱。
- **驗收界線：** 無接收端實拍，畫質／色差／PSNR 未驗；沒有 FPS／延遲改善宣稱。這是離線設計準備，不是 PLY-011 閉單、phase gate 或下一個實作授權。

## 5. 原始 AC 對照（僅準備證據，未勾選工單）

| 原 AC | 證據位置與界線 |
|---|---|
| 1 決策／廣告 | §4 限定候選 No-go；`WfdCapabilityTable.kt:69-77` 仍為 none，未改產品。 |
| 2 四幀／PES／結束 | §1 官方參數頁與 Parent 原文核對；ISO 精確欄位仍 unknown。 |
| 3 色度取用點 | §1–2：Surface 模式不暴露 raw buffer；未證明 vendor raw YUV 保存，不能 Go。 |
| 4 copy／記憶體／60Hz | §3 明列條件性 bytes、跨幀累積及三項 unknown；沒有 GPU 時間或固定 copy 次數。 |
| 5 退回／所有權／釋放 | §2 定義候選 Image、GPU 完成點、累積器與失效世代；現況不能以既有隔離接縫保證次幀退回，因此停步。 |
| 6 CPU 讀回 | §3：讀回／再上傳／同步與 16.67ms 競爭，成本未知，不宣稱必然超時。 |
| 7 畫質／品質不降 | §4 未拍攝、未驗畫質；沒有變更 FPS、解析度、codec 或丟幀政策。 |
| 8 停止條件 | §4 不啟動原型、不開第二實驗、不建 renderer，不把研究當額外基線。 |

原 24 票、source gate、後續聚焦審查／本地交付仍依原計畫；此表不是已完成的 phase 或可推送內容。
