# Mirax 投放瓶頸定位與解法（2026-12-18，基準 `aac8ab9`）

> 後續狀態：第 1–5 節與 §6.2/§6.4 的「未實作／不改 code」是基準 `aac8ab9` 當時的審計；sink 端可實現且不傷效能的合規與啟動修正已於 `9e5de31..642bed5`（#181）落地，見 §7。實機體驗 delta 仍未量測，proxy 以外的結論維持 UNKNOWN。

## 一針見血結論

- **B（延遲）瓶頸在 FILF vendor `c2.mtk.avc.decoder` 內部 pipeline（queue→release 24–25 ms，HA1 legacy OMX 同解析度僅 12 ms）**；Mirax 自己的 RTP/pending/playout 穩態全空，公開 MediaCodec key 已被證明移不動它。
- **C（hitch/drops）瓶頸在 Windows 來源端送幀節奏**：FILF 85–92 ms hitch 時 sink `pending=0`、`dropped=0`、無 TS 損壞、RTP 層無空窗（音訊仍持續）；HA1 開場 dropped 14–26 是來源 64 fps burst 追上 live 所必需的 stale-frame 丟棄。sink 端加任何緩衝只會把 hitch 換成延遲。

證據根目錄 `EV=C:/Users/User/AppData/Local/Temp/opencode/mirax/abba-playback-20261217`。

## 1. 延遲組成：量測 vs UNKNOWN

| 環節 | 判定 | 證據 |
|---|---|---|
| App pending / playout | 非瓶頸 | 穩態 `pending=0`、`playout_depth_ms=0`、`video_evictions=0`、`timestamped_vsync=false`、`submit_to_frame_basis=release`（`EV/report/metrics.json` FILF/HA1 `abba-r2` 各腿）。`pending_peak=11–12` 只在 decoder/surface 建立前計入（`H264SurfaceDecoder.kt:751-757`）。 |
| MediaCodec queue→release | FILF 瓶頸所在 | FILF `submit_to_frame_ms` p50 **25 ms**（B1 21–30、B2 17–38）；HA1 p50 **12 ms**（9–13 / 8–31）（`EV/report/metrics.json`）。此值止於 `releaseOutputBuffer`（`H264SurfaceDecoder.kt:828,898,1124-1135`），不是 glass-to-glass。 |
| FILF hitch | 上游來源空窗 | B1 86 ms、B2 92/85 ms（`EV/report/metrics.json`）；發生時 `pending=0`、`in≈out`、`dropped=0`、`submit_to_frame_ms` 正常；`EV/device/FILFVGGQGAF6WSSW/abba-r2/B2/logcat-workload.txt` 04:24:45.771。RTP 層只記錄整體（音+視）≥80 ms gap（`SinkConnectionController.kt:1385-1390`），workload 無 gap，代表音訊 RTP 仍流動、Windows 只是數幀未產出視訊 AU。 |
| HA1 startup dropped | 來源 burst catch-up | PLAY 40.647 → 首 RTP 40.812 → `hard backlog; wait for IDR` 41.111 → decoder start 41.370 → 新 IDR 41.397（`idr_to_keyframe_ms=238`）→ 首秒 `in 13→77`、`out 5→76`、rendered 50、dropped 26；之後 dropped 固定（`EV/device/HA1CSQTM/abba-r2/B1/logcat-session.txt:2063-2402`、`logcat-workload.txt:41`）。 |
| 來源端節奏/ABR | 有來源端證據 | workload 玩家本身 ~59.8 fps、drops 0–3（`workload.json` After），但 sink 初段 fps 37→59、bitrate 同步爬升（HA1 125–157 kbps→~12 Mbps；FILF 5→8.4 Mbps；`EV/device/HA1CSQTM/abba-r2/B1/logcat-workload.txt:41,471,1458`、`EV/device/FILFVGGQGAF6WSSW/abba-r2/B1/logcat-workload.txt:30,1038`）。 |
| Glass-to-glass、SurfaceFlinger/HWC、vendor C2 內部 | **UNKNOWN** | 無高速攝影機/perfetto；`touch_to_frame_ms` 只是 proxy。 |

## 2. FILF 比 HA1 多 13 ms 的機制

1. `KEY_LOW_LATENCY` 只是 hint：官方定義為 decoder 不持有超過 codec 標準所需的 input/output（[MediaFormat#KEY_LOW_LATENCY](https://developer.android.com/reference/android/media/MediaFormat#KEY_LOW_LATENCY)）；AOSP `CCodecConfig.cpp:1002-1008` 映射到 `C2_PARAMKEY_LOW_LATENCY_MODE`。FILF 實測 `KEY_LOW_LATENCY=1` vs vendor key 都 24–25 ms，代表 vendor pipeline 已達其標準緩衝或忽略 hint。
2. C2 output buffer/pipeline depth 由 vendor component 回報的 tuning 決定，app 無公開旋鈕：AOSP `CCodecBufferChannel.cpp:1695-1730` 查詢 `C2PortReorderBufferDepthTuning`/`C2PortActualDelayTuning`/`C2ActualPipelineDelayTuning`，並據此設 `maxDequeueBuffers = numOutputSlots + reorderDepth + mRenderingDepth`（`CCodecBufferChannel.cpp:1914-1922,2630-2642`）；`mRenderingDepth` 由 vendor API level/flag 控制（`CCodecBufferChannel.cpp:291,317-327`）。
3. `KEY_OUTPUT_REORDER_DEPTH` 雖有文件定義，但 AOSP 標為尚未使用（`CCodecConfig.cpp:1050-1054`）；`KEY_LATENCY` 只作用於 encoder（`CCodecConfig.cpp:997-998`）；`KEY_PRIORITY`/`KEY_OPERATING_RATE` 已映射（`CCodecConfig.cpp:616-621`）且實測無效。
4. sync/async 不改變 pipeline：async 只是 callback 取代 `dequeueOutputBuffer`（[MediaCodec#releaseOutputBuffer](https://developer.android.com/reference/android/media/MediaCodec#releaseOutputBuffer(int,%20boolean))）；C2 兩者都經 `onWorkDone→sendOutputBuffers→onOutputBufferAvailable`（`CCodecBufferChannel.cpp:2369-2822`）。
5. Surface release 路徑只是 `releaseBuffer`＋`queueBuffer`（`CCodecBufferChannel.cpp:1240-1262,1400-1411`）；Mirax drain thread 已常駐 2 ms poll 等 output（`H264SurfaceDecoder.kt:859`、`PlaybackLatencyRole.kt:12`），沒有 13 ms app dwell。
6. 無法靠 alias 繞過：`OMX.MTK.VIDEO.DECODER.AVC` 在 FILF 解析到同一 `c2.mtk.avc.decoder` entry（`/vendor/etc/media_codecs_c2.xml:141-158`；AOSP `MediaCodecList.cpp:338-353`）。跨 FILF/HA1 是不同裝置/Android 世代，剩餘 13 ms 是否全為 C2 wrapper 或硬體世代差異，**UNKNOWN**。

AOSP 路徑（frameworks/av）：`media/codec2/hal/client/CCodecConfig.cpp`、`media/codec2/hal/client/CCodecBufferChannel.cpp`、`media/libstagefright/MediaCodecList.cpp`（Android Code Search：https://cs.android.com/android/platform/superproject/main/+/main:frameworks/av/）。

## 3. `WfdRtpReader.Lane` cadence 不是主因

- `deadline = max(completedAt + depth, nextCadence)`；實測 depth=0；emit 後 `nextCadence = due + period`，period=`1e9/refreshHz`=16.67 ms@60（`WfdRtpReader.kt:48-60,72-75,191-196,208`）。
- 當來源 AU 間隔 ≥16.67 ms（前段 37–58 fps ramp）時 dwell≈0；只有早到/burst 會被延到 slot，單幀上限 16.67 ms；evictions=0 表示無持續累積。精確平均 dwell 無 per-AU arrival timestamp，**UNKNOWN**。
- 移除 cadence 最多省 ≤16.7 ms（多數時段近 0），但會把 Windows burst 直接灌進 codec，drain 每 pass 只 render 最新、同批其餘計 dropped（`H264SurfaceDecoder.kt:902-906,1088-1091`），換來更多 drops/抖動；不建議。

## 4. 解法排序（含風險）

1. **來源端（最高期望值）**：在 Windows host 用 WPR/ETW 追 Desktop Duplication/Media Foundation capture→WFD encoder 的 frame gap，並用封包擷取確認 45 s 內視訊 RTP AU 的 80–100 ms 空窗來源；同步檢查 Mirax 宣告的 `microsoft_latency_management_capability`（目前 M3 廣告 `normal`，`WfdCapabilityTable.kt:72`）與 host 是否真的在 `SET_PARAMETER` 回 `low`（目前只有 host 宣告才更新 role，`RtspSinkSession.kt:145,388-396,637-640`）。**風險/成功條件**：歷史 high-mode 紀錄顯示 Windows 會忽略 sink 的 low 請求（`docs/research/win11-source-burst-pacing.md:42-49,75`）；若 host 不跟隨，delta=0，需從 host 端 capture/encode 修正，且可能犧牲畫質/碼率。
2. **HA1 開場 pre-warm（唯一可寫的接收端小改）**：surface 可用、SPS/PPS 一到就配置 decoder，避免首個 IDR 落入 `hard backlog` 再二次請求 IDR（`H264SurfaceDecoder.kt:514-528,550-553`）。**預期**：HA1 time-to-first-frame 約省 0.2–0.3 s、可能少數 startup drops；無法消掉來源 64 fps burst 的其餘 drops，對 FILF 25 ms 穩態零效果。**風險**：提前持有 codec 與 surface lifecycle 邊界。
3. **不要做**：再試 codec key、async MediaCodec、TextureView/SurfaceView 更換、移除 Lane cadence、加 playout 或 pre-codec 緩衝——機制上無收益或已證有害（AOSP 源碼／`EV/report/NEGATIVE-20261218.md`）。

## 5. 限制

- 沒有 vendor C2/MTK source，也無 glass-to-glass/perfetto；FILF 13 ms 的真正歸屬（vendor buffer depth vs SoC/wrapper）仍 UNKNOWN。
- 所有代理指標只到 decoder release；panel/聲學音畫同步 UNKNOWN。

## 6. M1–M7 交握 live 核對與 sink 端 audit（2026-12-18 追加）

### 6.1 Live 流程（FILF/HA1 B1 logcat；HA1 另有 `tshark` 封包）

`EV/captures/handshake-ha1.pcapng`（SHA-256 `91466329fe7c1f7513254f8516895a51676ca5845d42c4ff0f98157c04d135a1`，對應 `EV/device/HA1CSQTM/capture-m/B1`，兩台/多腿 logcat 一致）：

1. M1 Source `OPTIONS *` CSeq=1 → sink 200 + `Public`；M2 sink `OPTIONS *` CSeq=1 → source 200。
2. M3 source `GET_PARAMETER` CSeq=2 → sink 200 `text/parameters`（1601/1611 bytes；含 video/audio/EDID/UIBC/idr/RTP ports、`microsoft_*`、`intel_*`）。
3. M4 source `SET_PARAMETER` CSeq=3（`wfd2_video_formats` 選 1920x1200@60、`wfd_presentation_URL`、`wfd_client_rtp_ports 19000`、`wfd_uibc_capability port=50000`）→ sink 200。
4. M5 source `SET_PARAMETER` CSeq=4 `wfd_trigger_method: SETUP` → sink 200 → M6 sink `SETUP` CSeq=2 `client_port=19000-19001`（無 Session，正確）→ source 200（`Session: …`、`server_port=…-7492`、`ssrc`、`rtcp-fb-ssrc`）。
5. M7 sink `PLAY` CSeq=3 + `Session` → source 200。其後：source `SET_PARAMETER` CSeq=5 `microsoft_latency_management_capability: normal`（source 宣告 normal）→ sink 200；sink M12 `wfd_idr_request` → source 200；sink M15 `wfd_uibc_setting: enable` → source 200；約 35s 後 source 再送 M16-like `GET_PARAMETER` CSeq=6（要求 bitrate/latency），sink 200/82B（`microsoft_max_bitrate: 40000000`、latency `normal`）。
6. Windows 全程以 source 身分提供 `Session: <id>`；sink 的 M12、M15、bitrate/latency SET_PARAMETER 與所有 RTSP 回應**不帶 Session**，Windows 仍全部 200 並正常串流/UIBC/IDR。無 source TEARDOWN、無 Mirax E/F/FATAL、無 4xx/5xx。

### 6.2 Sink 端不足（已核對原始碼；本次皆未造成可量測體驗 delta）

- 交易狀態機單槽＋deferred trigger；未知 method/小寫 method 一律 200；source request 缺 CSeq 變 `CSeq: -1` 仍 200；SETUP 回應缺 Session 仍送無 Session PLAY；M4 無效格式只 log 並照樣 200、M5 仍可觸發 SETUP（最後在 controller 才拒 PLAY）；M3 未知名稱回 `none`。
- M16 keepalive／Session timeout 未實作（Windows 未回 `timeout=`；本次 session >90s 無斷線）。mid-session GET_PARAMETER 空 body 因 interactive hints 回 bitrate/latency 兩欄。
- 硬體 cursor 能力 `none 0x0040 0x0040 4a3a`（port 19002）有廣告；`MiraxCursor` 在 PLAY 才 bind/UDP 開埠（工作負載期間無游標移動封包，未能量測 E2E 指標）。
- UIBC：M15 由 sink 在 PLAY 後主動送；`tcpNoDelay=true` 已在 `UibcTouchChannel.kt:226` 與 RTSP socket（`SinkConnectionController.kt:1011`）設定（符合 Microsoft UIBC 建議，不是缺口）。只缺 Session header 等合規細節。既有 abba-r2 B1/B2 `touch_to_frame_ms`：FILF [3,213,21,3]/[2,18,2]、HA1 [6,8,11]/[0,212,14,6] ms；兩個 ~212ms 為 idle desktop（探測在 workload 前）來源幀空窗，其餘 0–21ms，無 sink 端固定延遲證據。
- latency role：sink M3 廣告 `normal`，source 回 `normal`，sink 目前只在 source 宣告 HIGH 時且 touch/UIBC enabled 才提議 `low`；歷史 high 場次 Windows 忽略 sink 的 `low`。本次 source 為 normal、無 burst role 可談，無 handshake 可省延遲證據。
- 音訊：整份 host capture 的 PMT 宣告 LPCM ES PID 0x1100（stream_type 0x83），但實際 RTP TS 只有 video PID 0x1011、PAT/PMT、PCR-only PID 0x1000；**零個音訊 PES**。因此現有 harness 未傳音訊，A/V 同步、音訊延遲無法由本資料判定，也無從把 audio low-latency 當成可量測改善。

### 6.3 `tshark` 新證據：550ms 週期「來源 burst」有部分是擷取點之後的交付 batching

- HA1 `capture-m/B1` host capture（84s，13006 RTP video packets）：RTP sequence **連續**（僅結尾重複封包）、video TS continuity counter **無中斷**、3012 個 video PES 全為 bounded 且 `start→complete` p95 2.14ms / max 16.97ms（host 擷取點）。
- host RTP video PES inter-arrival ≥80ms：pre/idle 9–35s = **0**、workload 35–80s = 37、post = 8；最大 host gap 467ms。Markers 只在 1805/3012 完成封包上為 1，不能單靠 RTP marker 判 PES 結束（幸好目前以 PES length 完成）。
- 但 sink 同一場 log：session 就有 21 次 `RTP gap_ms≈540–594`、workload 56 次，且 `pes_complete_ms` 最大 **551ms**（host 上 PES 僅 17ms 內送完）；workload 有 57 次 `present hitch`（388–832ms）、6 次 `confirmed video discontinuity; wait for IDR`、9+4 次 `IDR refresh`、`video_evictions` 19→25、`dropped=11`、`playout_depth_max=80ms`、`idr_to_keyframe_ms` 350–408ms。
- 在 PLAY 後前 ~15s，host capture 的 RTP 是平滑的（max PES gap 49.5ms），sink 卻已每秒出現 ~550ms `RTP gap_ms` 與逾時/eviction。這證明至少部分「1Hz burst」不是 Windows source capture/encode 節奏，而是 host capture tap 之後（host Wi-Fi Direct driver/radio 或 receiver）的 batching；`docs/research/win11-source-burst-pacing.md` 的「來源 burst」解釋需據此保留（原 2026-10 觀測沒有 host pcap 對照）。
- Sink 端放大機制（源碼）：`WfdRtpReader` video `Lane(24)` 遇到一次 burst 溢位即 `VIDEO_EVICTED` → controller 對 `VIDEO_EVICTED/RTP_GAP/DAMAGE` 一律 `decoder.onVideoDiscontinuity()` → `beginVideoRecovery()` 丟 pending/等 IDR/要求關鍵幀；IDR 往返 350–408ms，形成 hitch→IDR→hitch。另 `REORDER_WAIT_NS=20ms` 對 Wi-Fi 抖動偏短，但 host seq/lost 證據未顯示本次是 reorder 丟包。
- 為何不改：要把 1Hz/550ms batching 抹平必須在 sink 端加 0.4–1s 延遲（B 優先於 C，且既有 win11 doc 已撤回固定緩衝）；正常 strict ABBA 腿不會重現 batching（abba-r2 HA1/FILF B1/B2 workload RTP gap 0、video_evictions 0、playout_depth 0），無可重現的前後對照；event 原因沒有個別 log（eviction 只是其中必要條件）。因此本輪不改 code、不宣稱改善。

### 6.4 本輪其餘 sink 端選項與結論

- 移除 PLAY 後無條件 M12 `wfd_idr_request`：live 兩機首個 IDR 在 request 前已由 source 自行送達，但額外 IDR 只影響 startup 1–2 幀；HA1 開場 26 dropped 是來源 64fps 追上 live 的既有機制（前輪 C1 已證增加 pending 無效），無 ≥4ms/減半門檻預期，未實作。
- 加 Session/嚴格 CSeq/M4 驗證/M4 錯誤碼：合規品質，但 Windows 目前全 200、無斷線、無延遲/流暢度路徑，不能宣稱體驗改善。
- `KEY_LOW_LATENCY`/`KEY_OPERATING_RATE`/優先序/pending 上限/再加 buffering 均已在 `report/NEGATIVE-20261218.md` 證實無效甚至更差。
- 最終：對 `aac8ab9` 的新可保留產品改善 **0**；HEAD 維持 `aac8ab9`，僅保留本 untracked 研究筆記與 EV raw capture。`M` 交握全流程功能通過（Windows 來源），但非認證級合規。

## 7. 後續修正（#181，2026-12-18）

本節記錄 §6 之後依使用者指示落地的 sink 端修正；不改 host 端、不額外加 playout/pre-codec 緩衝、不重做 decoder、Vsync（`timestampedVsyncEnabled`）維持預設關閉：

- RTSP 控制訊息 bounded framing（`RtspMessageBuffer`：header 64 KB、body 1 MB、pending 上限），超界或非法 framing 失敗並關閉控制連線。
- SETUP 後 sink request/response 自動帶協商後 `Session`；SETUP 缺 Session 時中止，不送 PLAY；M16 keepalive timeout 依 `Session: ...;timeout=N`（預設 60 s）執行並重置/逾期中止。
- 嚴格 request 驗證：缺/非法 CSeq → 400、未知/小寫 method → 501、無效/衝突/未提供 M4 video selection 或未知 trigger → 451；被拒或意外訊息不釋放 deferred trigger，ERROR 狀態不再派送 trigger。
- 首次 surface attach 不額外發 `surface_lost` keyframe request；真正 surface 替換仍保留請求。
- `timestamped-vsync` 實驗開關移至 Picture 設定最下方，標籤簡化為「啟用 Vsync（實驗性）」/「Enable Vsync (experimental)」，預設仍關閉。
- 驗證：focused RTSP/decoder/wire/session tests 與最終樹完整 `:app:testDebugUnitTest`（139 suites / 1855 tests / 0F/0E/0S）通過；Windows 來源 M16 間隔約 50 s（`device/RFCW91N2T2T/abba-r2/B1` 04:05:49.319→04:06:39.330）與 `capture-m` 首個 M16 約 PLAY 後 54.7 s，與 60 s 預設相容。未再跑 FILF/HA1 實機 ABBA，不宣稱可感 delta。
