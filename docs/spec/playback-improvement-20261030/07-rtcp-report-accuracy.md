# PLY-007 真實 RTCP jitter 與收包統計

- ID: PLY-007
- priority: P1
- type: 協定正確性
- triage: ready-for-agent
- status: in-progress
- Dependencies: 無硬依賴。實機驗收先完成 PLY-001。統計必須在 PLY-008 重排之前看線上到達。
- Start conditions: 能在 `RtcpReporter` 的公開封包邊界餵入 RTP 與 SR，並讀回 RR 位元組。沒有 001 的實機窗口仍可完成協定測試。不得把乾淨 RR 寫成來源位元率、GOP 或延遲已改善。

## Problem Statement

初始盤點時，`RtcpReporter` 故意把 jitter 寫成 0。舊註解說明曾把 `elapsedRealtime` 與 RTP 時間戳混算，jitter 大到把這台 sink 的 Win11 位元率調變壓在低位元率。那是舊時基的回避，不是 RFC 3550 的到達抖動。本單不重述或新造該位元率數字；目前離線修補見下方執行狀態。

序號已有 16 位元回繞與 SSRC 重置，避免把新串流當成巨大遺失。累積遺失與區間遺失在負值時被夾成 0，重複與晚到因此會看起來像沒有遺失。LSR 取最近 SR 的 NTP 中間 32 位元，DLSR 已用到達後的延遲；目的埠必須維持已協商的 `rtcpServerPort`，由 `RtcpChannel` 送出。沒有 server port 配對時目前不送，這點應保留。

範圍只有接收報告。初始盤點沒有 `RtcpReporterTest`；本次新增公開封包邊界測試，不將記錄 socket 當成真實來源或實機互通。

## Solution

jitter 用 RFC 3550：相鄰封包的到達差換成該 RTP 時鐘的單位，再減去 RTP 時間戳差，然後做指數平滑。MPEG-TS 負載的時鐘是 90 kHz；這是協定時鐘，不是量測到的網路事實。到達用單一單調時鐘。不得把毫秒壁鐘直接減 32 位元 RTP 時間戳。32 位元時間戳回繞用模差。

16 位元序號繼續延伸最高序號。SSRC 改變就重置 RR，不記成大量遺失。重複封包計入 RFC 接收數，不計成遺失，也不得為了讓 loss 變 0 而丟棄到達樣本。統計路徑不得把同一封包再提交成第二個 AU。既有 demux 若仍把重複負載送出，留給 PLY-008；本單不重寫解析器。

重排尚未存在時，統計使用 socket 到達順序。008 之後仍使用重排前的到達時刻，不用放出到解析器的時刻。過短 RTP、版本不對、截斷的複合 RTCP 不更新計數。LSR、DLSR 與目的埠維持已協商的 SR 與 server port。

已知歷史：健康 RR 並未讓這條鏈路的 ABR 上升。真實 jitter 可能改變來源行為；本單仍報告真實值，但不把該變化當驗收，也不主動改 Windows ABR、GOP、最大位元率或 IDR 迴圈。

## User Stories

1. As a 協定實作者, I want RR 的 jitter 來自 RTP 時鐘與單調到達, so that 固定 0 不再被當成真實抖動。
2. As a 協定實作者, I want 32 位元時間戳回繞與 16 位元序號回繞有定義, so that 回繞不會變成巨大 jitter 或遺失。
3. As a 協定實作者, I want SSRC 重置分開計數, so that 新串流不會被報告成大量丟包。
4. As a 協定實作者, I want 重複與亂序不計成遺失, so that loss 欄位不會靠夾成 0 來假裝健康。
5. As a 接收端, I want 重複封包的統計不產生第二個 AU, so that 報告正確不會加倍解碼。
6. As a 接收端, I want RR 送到已協商的 server port，且 LSR 與 DLSR 來自實際 SR, so that 報告不會送往猜到的埠。
7. As a 驗收者, I want 乾淨 RR 只證明報告位元組, so that 它不會被寫成 Windows 位元率已經提高。

## Implementation Decisions

統計留在 `RtcpReporter` 與 `RtcpChannel`。到達樣本在進入 `MpegTsDepacketizer` 之前記帳；008 不得事後改寫這些時刻。不新增通用測試框架。不改 `H264SurfaceDecoder` 的 IDR 政策，不改最大位元率廣告。

無效封包維持忽略。沒有有效協商目的埠則不送；已有 RTP 與目的埠但尚未收到 SR 時，仍可送 RR，LSR／DLSR 為 0，不把 SR 當成 RR 發送前提。本單不把 jitter 改回固定 0 來保護舊的位元率現象。

## Testing Decisions

以外部 RTP 與 SR 序列產生 RR 位元組，預期 jitter 與 loss 由 RFC 公式事先算好。案例包含順序、亂序、重複、序號回繞、時間戳回繞、SSRC 重置、過短與無效封包。位元組斷言方式對齊 `WfdProtocolTest` 這類既有外部封包測試。這些測試證明報告，不證明遠端編碼器改變。

實機只在 001 之後核對實際送往協商埠。遵守 [共同驗收](acceptance.md)。來源位元率沒有獨立窗口就維持 N/A。預期位元組在看實作結果之前就寫在測試裡。順序樣本的 jitter 必須非零且等於公式值；只有遺失為零的樣本才允許 loss 為零。

007 完成不代表 008 可以改寫到達時刻。兩單若先後落地，RR 測試仍餵原始到達序，而不是重排後的放出序。

## Acceptance Criteria

- [x] jitter 由 RTP 時鐘與單調到達計算，含 32 位元回繞；均勻到達可為 0，非零參考向量須得到對應非零值，不能硬填數字。
- [x] 16 位元序號回繞、SSRC 重置、重複與亂序的 loss 符合 RFC 接收語義，不靠夾成 0。
- [x] 統計不把同一封包提交成第二個 AU。重複負載若仍由既有 demux 送出，不在本單宣稱已消除，並交給 PLY-008。
- [x] LSR／DLSR 來自實際 SR，目的埠來自已協商 server port；已有 RTP 和目的埠但無 SR 時送出的 RR 兩欄為 0，沒有有效目的埠則不送。
- [x] 無效封包不污染計數。已知預期位元組的測試通過。
- [x] 不宣稱 Windows ABR、GOP、最大位元率或 IDR 改善。乾淨 RR 單獨通過不算效能。
- [x] 失敗、blocked、not-applicable 與交付分開。只做本地聚焦提交，不 push。

## Out of Scope

強制來源提高位元率、改 GOP、改最大位元率、IDR 迴圈、RTP 重排、FEC、重傳，以及任何無線或 Windows 設定變更。

## Further Notes

`docs/research/ha1csqtm-critical-evidence.md` 已記錄健康 RR 不足以讓 ABR 上升；本單不新增量測，也不推翻該歷史。已取消的 Goal 不恢復。共同規則見 [共同驗收](acceptance.md)。

區間 fraction 在負遺失時依 RFC 為 0。累積遺失是 24 位元有號值；重複使它為負時不得再夾成 0。

## 2026-11-08 離線執行狀態

實作、有效行為 RED→GREEN、Parent 全量 45 suites／486 tests、assembleDebug 與獨立 gate／限定重審已通過。見 [RTCP 離線交付與原 AC 對照](../../research/ply-007-rtcp-report-20261108.md)。單一 pending SR、繼承 endpoint/source 非原子性及 start-stop 限制均明列；未宣稱完整 RFC session、實機路由、來源 ABR 或延遲改善。實機項未觀察，不勾選混合驗收條件，本票未結案。

## 2026-11-21：code7 協商目的埠已驗，原生收送待驗

`e172eef880bd44829ce76390d359bd7a` 的同輪 `postflight-history.preferences_pb`：送出 `SETUP` CSeq `2`，相符 `200` 回覆 `Transport` 的 `server_port=59513-7492`。RTP 是 59513；RTCP 使用第二個值 7492，不以 RTP+1 推算。啟動紀錄 `RTCP RR → source :7492 (local 19001)` 只證明通道以該埠啟動，並非送出封包的紀錄。

同輪封存未取得 `RTCP SR #…`／`RTCP RR #…`。固定 TCL 上只讀回查 `MiraxRtcp`／UID 10246 的保留 logcat，也未取得標籤紀錄；這不證明當時沒有封包。查核結果在 `%TEMP%/opencode/mirax/tcl-d3d12-end-only-20261121-01/run/rtcp-retained-readback.json`。2026-10-09 的 [歷史紀錄](../../research/ha1csqtm-critical-evidence.md) 雖也記過 RR 至 7492，但不同連線，不能補成本輪證據。SR 收到、RR 實送、LSR／DLSR 實機值與來源反應仍待驗；未重跑投放或改設定。

2026-11-23：離線驗收逐條核對（7／7）

全部 7 項由 `RtcpReporterTest` 28 項支持：AC1 `jitter_exact_iir_uniform_spacing_wrap_and_clock_offset`、`rfc_jitter_is_not_hardcoded_zero`、`jitter_field_is_unsigned_and_saturates_without_wrapping`。AC2 `sequence_wrap_late_and_duplicate_keep_extended_highest`、`source_changes_reset_sr_jitter_and_interval_including_zero_ssrc`、`duplicate_reception_produces_signed_negative_cumulative_loss`、`cumulative_loss_saturates_at_signed_24_bit_limits`、`fraction_uses_successful_report_intervals_and_nonpositive_loss_is_zero`。AC3 `valid_rtp_csrc_extension_padding_are_accepted_without_payload_forwarding`（統計不回送 payload；重複負載仍交 PLY-008）。AC4 `valid_destination_and_rtp_send_without_sr_but_missing_peer_port_or_rtp_cannot`、`valid_compound_and_final_padding_keep_exact_ntp_middle_bits`、`sr_at_clock_zero_and_zero_lsr_are_valid_not_sentinels`、`matching_sr_before_first_rtp_retains_lsr_and_actual_arrival`。AC5 `malformed_rtp_never_changes_source_reception_jitter_or_sr`、`malformed_compound_is_atomic_for_all_framing_and_sr_count_failures`、`truncated_compound_does_not_commit_valid_sr_prefix`。AC6 本單全為離線封包邊界測試，未宣稱 ABR／GOP／最大位元率／IDR 改善。AC7 失敗與 blocked 分列於上方執行狀態。

**範圍說明**：勾選代表協定報告位元組正確，不代表實機路由或來源位元率已改善。實機 `RTCP SR`／`RR` 實送值仍待驗（見 2026-11-21 段），該項不屬本單 7 條 AC 之一。

驗證：`RtcpReporterTest` 28 項全綠；全套 57 suites／681 tests 零失敗。

### 2026-11-28：保存 RTP 到達時間不再裝箱

`RtcpReporter.kt:40,54–118` 用基本型別保存上一個有效到達時間。`-1` 只表示未設定，零仍有效；jitter、SSRC 重設與報告位元組不變。舊／新編譯路徑每個有效 RTP 少一次到達時間的 `Long.valueOf`；SR 路徑不變。

`%TEMP%/opencode/mirax/ply007-rtp-arrival-unboxed-20261128-01/`：28/28、組裝 exit `0`，六項 pins 含 APK `4cc96631…` 回驗。[獨立複核](../../../.slim/deepwork/ply-ac-ledger-20261123/ply007-rtp-arrival-unboxed-review.md)通過離線範圍。獨立 JVM 對照未找到可直接沿用的相符 Android 替身 runtime，四輪均未執行，無 GC／耗時結果；未量實機，AC 不變。

**讀取 RTCP 時鐘不再經過泛型裝箱：** `RtcpReporter.kt:19,48,296` 改用 `LongSupplier`；位元碼直接呼叫 `getAsLong:()J`。仍讀 `SystemClock.elapsedRealtimeNanos()`，換 owner 傳入同一供應者，採樣順序與報告位元組不變。`%TEMP%/opencode/mirax/ply007-primitive-clock-20261128-01/` 保存舊／新位元碼、71/71、組裝 exit `0` 與 APK `85baf6d2…`。[獨立複核](../../../.slim/deepwork/ply-ac-ledger-20261123/ply007-primitive-clock-review.md)通過離線範圍；不代表實機配置量下降或播放加速，AC 不變。
