決策：No-go（僅限本次永久改送 ImageReader／GPU 合成的候選路徑）；現況缺少不改呈現策略的動態顯示與次幀退回接縫。廣告仍為 none；離線設計準備，不是工單／phase gate 通過或畫質證明。

# PLY-011：GPU 靜態高保真色度重建可行性（供 parent 審查草案）

狀態補記（2026-11-02）：原 Conditional-go 未接受，原先未設計的退回 owner 不能直接推給下一單。Parent 已重讀現況路徑、官方 PES／MediaCodec／Image 文件並整合限定候選 No-go；前版過度宣稱與錯誤保留於[第一手來源修正紀錄](ply-011-primary-source-audit-20261102.md)。研究不改產品、不建置、不跑測試、不操作裝置，不構成原型授權。

- 日期：2026-11-01 初稿；2026-11-02 Parent 重讀與整合。初稿查閱限制保留為歷史。
- 工單：[PLY-011](../spec/playback-improvement-20261030/11-gpu-color-feasibility.md)
- 性質：可行性單。僅讀檔與公開官方文件；無裝置、無原型、無產品修改。
- 第一手來源與修正紀錄：[primary-source audit](ply-011-primary-source-audit-20261102.md)；原先指向不存在的 agent topic 不作證據。

## 決策

**No-go，限此候選。** 常態改送 ImageReader 之後，現行沒有把一般運動幀送回既有 SurfaceView 的呈現 owner；另建路徑或修改 decoder 呈現策略會碰到本單停止條件。既有 burst 亦不保證把四個 phase 全數送到該消費者。這不是宣稱 Android 色度重建普遍不可能。

- 非 Go：規格要求「色度仍在的取用點」與「拷貝／記憶體／時間」任一未知即不得 Go；兩者目前未知。
- No-go 依據是此候選超出隔離接縫／呈現策略界線，不是缺機器、CPU 已超時或 API 不存在；vendor 相容性與實際成本仍為 unknown。
- 廣告維持 none。研究完成不是產品驗收。

## 協議模型

來源（2026-11-01 擷取）：
- <https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/efea2e38-5ca5-49c9-abf7-61b85df54dfd>
- <https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/2619d549-a4e3-4607-a180-f1964c61860f>
- <https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/6b66a34f-8b8b-461d-8261-6f285248c3b7>

| 項目 | 狀態 | 內容 |
|---|---|---|
| 參數 | verified | `microsoft_color_space_conversion: supported` / `none`，M3 交換 |
| 適用幀 | verified | repeat frame 可與上一幀相同或僅有小變動，例如游標閃爍；不把它誤寫成每個像素完全不變 |
| 四幀 | verified | counter 0..3；下取樣取 2×2 方塊的左上／右上／左下／右下；counter 在每個轉換幀後遞增，過 3 歸 0 |
| PES 標記 | verified | Source 加「counter + 1」個 stuffing bytes；Sink：0 或大於 4 個 → 無 counter，1..4 個 → counter = 數量 − 1 |
| Sink 重建 | verified | counter 0 新建緩衝並複製 4 像素；1/2/3 只寫右上／左下／右下；counter=3 後為完整保真 |
| 序列結束（頁面文字） | verified | 僅「收到 counter=3 的幀後完整」 |
| 運動／缺幀時的 Sink 作廢規則 | unknown（本單設計要求，非官方文字） | 頁面未寫 |
| stuffing 在 PES 標頭內位置 | 部分 verified | 官方明稱 PES packet header；精確 ISO 欄位／位移未讀，不推測 parser |
| Windows 版本 | 部分 | Appendix A 僅列 v1507/v1511/v1607 與 Server 2016 不支援；未正向列出首個支援版本 |
| 本機 Windows 實際送出此序列、節奏是否 60Hz | unknown | 無實拍 |

## 現況接縫（唯讀，工作樹有未提交修改）

- `app/src/main/java/me/trinitrix/mirax/PictureActivity.kt:140,339-350`：現行是 **SurfaceView**，其 `SurfaceHolder.surface` 交給解碼器；不是已存在的 SurfaceTexture／OES 路徑。`onDestroy():321-336` 及 `surfaceDestroyed()` 解除附掛。
- `app/src/main/java/me/trinitrix/mirax/wfd/rtsp/WfdCapabilityTable.kt:69-77`：`microsoft_color_space_conversion` 仍落到 `"none"`。
- `app/src/main/java/me/trinitrix/mirax/wfd/rtsp/MpegTsDepacketizer.java:15-107,257-281`：PES payload 與 PTS／RTP／gap 診斷分開；以 `headerLen` 跳過 PES 選用標頭。完整 `VideoPesSample` 沒有 stuffing 計數或色度 phase 欄位，不能把 PTS 或 RTP 序號冒充 phase。
- `app/src/main/java/me/trinitrix/mirax/wfd/SinkConnectionController.kt:719-740`：診斷可收到 PES health／PTS；解碼入口僅收到 `sample.bytes` 和 trace 身分，沒有已保留的色度 counter。PES sample 本身也不保證對應一個顯示幀。
- `app/src/main/java/me/trinitrix/mirax/wfd/AvcCodecInput.kt:61-70,119-120`：既有 wrapper 委託 `MediaCodec.configure(..., surface, ...)`、`setOutputSurface()` 及 output release；未提供 GPU Image／HardwareBuffer 取用介面。
- `app/src/main/java/me/trinitrix/mirax/wfd/H264SurfaceDecoder.kt:311-346,994-1007,1264-1282`：Surface 替換失敗時停止 codec；既有 burst 只 render 最後一個 ready output，其餘 release(false)。所以即使日後得到 ImageReader，也不能假設四個相位都會到消費端。本單不改這個呈現策略、不增加丟幀。
- 現況釋放 owner：PictureActivity 管 holder Surface 的附掛，解碼器管 codec 的 stop／release；沒有既存的色度 GPU 暫存或合成 owner。`app/src/main/java` 對 ImageReader／HardwareBuffer／SurfaceTexture／GLES 的唯讀搜尋未找到已實作路徑，不能把 Android 提供 API 當成專案已有接縫。
- 歷史更正：原 `H264SurfaceDecoder:504,661` 行號屬舊工作樹，不能用來指認最新 wrapper；任何「既有 SurfaceTexture」描述不適用此現況。原推論與未接受的 Conditional-go 保留為歷史，不作產品驗收。

## Android 取用點（官方文件）

來源：
- <https://developer.android.com/reference/android/media/MediaCodec>
- <https://developer.android.com/reference/android/media/ImageReader>
- <https://developer.android.com/reference/android/graphics/SurfaceTexture>
- <https://registry.khronos.org/OpenGL/extensions/OES/OES_EGL_image_external.txt>

| 取用點 | 狀態 |
|---|---|
| 既有 Surface | 不可：官方文件稱通常無法存取 raw 資料；Surface 模式 `getOutputBuffer/Image` 回 null。RGB 已丟失的色度，shader 不能還原 |
| SurfaceTexture + `GL_TEXTURE_EXTERNAL_OES` | GPU 可讀、無 CPU 讀回。**但** Khronos 擴充：取樣回傳已轉為 RGB 的值，YUV→RGB 與取樣時機由實作決定。能否取回原始色度樣本 = unknown（推論，非實測） |
| ImageReader（`YUV_420_888` 候選） | 文件允許以 ImageReader 取 unsecured decoded frames，不保證本機 vendor 格式與成本。Parent 已讀 `Image.getHardwareBuffer()`：可為 null，不能在 Image.close() 後使用；直接 codec Image 亦有不支援限制。GPU 匯入、raw 色度保存與內部拷貝數仍 unknown |
| ByteBuffer + `getOutputImage` | 會改變 `H264SurfaceDecoder` 呈現策略，本單不採 |
| 熱切換 | `setOutputSurface` 文件稱 SurfaceTexture 與 ImageReader 間可能不能切換；路徑一旦選定要固定 |

## 60Hz 定性預算

預算 1000/60 ≈ 16.67 ms（算術）。

| 項目 | 結論 |
|---|---|
| 每幀額外拷貝是否超過一輪 | unknown |
| 額外緩衝是否跨幀保留 | 是（Sink 規則要求其餘像素保持不變） |
| 單張 1920×1200 RGBA8 大小 | 9,216,000 bytes（算術）；需幾張／何格式 unknown |
| 落回 Surface 是否多一幀延遲 | unknown |
| GPU shader 耗時 | unknown，不填數字 |
| CPU 讀回 | unknown，不填毫秒；若為必要路徑，依規格為 Conditional-go/No-go 邊界，並須說明其與 60Hz 的競爭 |

任一未知 → 不得 Go。

## 運動／缺幀／所有權（設計，非實作）

- 落回：無 1..4 stuffing、counter 非連續、或 demux 的 `boundaryGap`／`continuityAnomalies`／`truncated` → 合成作廢，下一幀走既有 Surface，不用上一輪補洞。
- 所有權：解碼輸出屬 MediaCodec；GPU 影像與重建結果屬未來接縫；落回責任在接縫入口。
- 釋放：連線結束或 codec／格式世代更換 → 釋放 GPU 暫存與 CPU 參考；「只顯示」僅關輸入，不停影片、不拆色度路徑。
- 退回責任必須由同一候選消費 owner 明確交回 decoder／SurfaceView，不能讓舊合成滯留。現況沒有這個接縫，故本候選 No-go，不把問題轉成已授權下一單。若使用 GPU，native Image 只能在 GPU 不再讀取後 close；提交命令不等於完成。

## 離線準備對照（不是閉單）

1. 協議盤點（已核對與 unknown 分開）。
2. 現況：廣告 none，PES 層無幀計數，Surface 不暴露原始資料。
3. Surface/shader 不能還原已丟色度。
4. 候選取用點與各自未知。
5. 決策限此候選 No-go；copy／時間／fallback 成本仍 unknown，無產品、工單或 gate 通過宣稱。

## 不能宣稱

- GPU 無損恢復 4:2:0 已丟資訊（不能）。
- 已實作、已改善畫質、任何 PSNR／色差、任何 GPU 耗時或讀回毫秒。
- 本機 Windows 真的送出該序列。
- 與全動態吞吐、延遲、壅塞有關（歸 004／005）。
- `microsoft_color_space_conversion` 可改 supported，或可新增使用者來源依賴。

## 歷史後續提案（未接受，不構成授權）

1. 另案授權的靜態彩色文字／細線向量與 CPU 參考。
2. 前版以「OES 或 ImageReader」同時留下兩條實驗，未接受；本輪不啟動任一原型，也不提出第二條路徑或新 renderer。
3. 先讀 ISO/IEC 13818-1，再於 `MpegTsDepacketizer` 補 stuffing 計數。
4. 實機量測拷貝、記憶體、落回延遲；不填 0。
5. 停止：第二條實驗、需新渲染框架、或把本單當 001 額外基線。

## 研究限制

- 前版 Context7 曾回 Monthly quota exceeded，屬歷史。本輪 Parent 成功解析 Android Developers Reference library 並查詢文件；API 的精確限制仍由官方方法段落重讀核對，不把檢索結果當本機相容性證據。
- DuckDuckGo 兩次查詢為空；規格頁以工單 Further Notes 的官方 URL 直取。
- 未讀：ISO/IEC 13818-1 的確切 PES 欄位；`Image.getHardwareBuffer` 已重讀，但 EGL／native API 引用仍不構成完整本機 GPU 路徑證明。
- 未探測裝置、GPU、vendor decoder 色彩格式。
- 程式行號對應當前未提交工作樹，不代表已安裝 APK。
