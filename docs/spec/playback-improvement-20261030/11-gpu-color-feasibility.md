# PLY-011 GPU 靜態高保真色度重建決策

- ID: PLY-011
- priority: P3
- type: 可行性
- triage: ready-for-agent
- status: completed（現有 Surface 路徑可行性 No-go；未做產品或畫質驗收）
- Dependencies: [PLY-001](01-real-cast-diagnosis.md)
- Start conditions: 重用 001 的接收路徑觀察。本單是設計與證據盤點，不做原型、不改廣告、不操作裝置。`microsoft_color_space_conversion` 維持 none。

## Problem Statement

色度轉換目前廣告 none，這與「沒有實作」一致，必須保持。微軟高保真色度重建是四幀序列，目標是靜態彩色文字與細線的色度，不是全動態吞吐或壅塞的修法。現行影像進 `MediaCodec` Surface。Surface 上的 RGB 可能已經丟掉 YUV 色度；不能假設之後的 shader 還原得了已丟的資料。

沒有接收端實拍，就不能寫畫質數字。未知必須保持未知。

## Solution

盤點協議模型與一條能保住色度資訊的 GPU 取用路徑，然後停在 Go、No-go 或 Conditional-go。協議模型只寫四幀、PES 標記、以及序列結束後如何停止，並註明哪些句子是官方頁要求核對、哪些仍 unknown。不在本單抄一份未重讀的位元表。

GPU 路徑必須回答：色度在進入 Surface 之前還在不在、誰擁有緩衝、存活到哪一幀、拷貝次數、記憶體與時間相對 60Hz 的預算。偵測到運動或序列缺口時必須落回既有 Surface，不能留着過期合成。若沒有 CPU 讀回就做不到，標 Conditional-go 或 No-go，並寫出讀回會碰到 60Hz 的原因。不降幀、不降 codec 品質。

未來若另案獲准，原型只能是一個隔離接縫，不是新渲染框架。本單不建該接縫，也不把能力改成 supported。品質宣稱要等未來實拍。靜態向量若被寫進下一張單，只限彩色文字與細線，並對 CPU 參考；沒有另案授權就停在設計，不把「可以比對」寫成已比對。

運動偵測失敗或序列缺幀時，合成結果必須作廢，下一幀回到既有 Surface，不能用上一輪四幀補洞。連線結束或解碼／格式世代更換時，GPU 暫存與 CPU 參考緩衝都要釋放；進入「只顯示」只關閉輸入，不停止影片或無故拆除色度路徑。預算寫不出來時，決策不是 Go。全動態吞吐仍歸 004／005，本單不借用它們的延遲指標當色度成功。

## User Stories

1. As an 接收端維護者, I want 在未來功能被接受前保持色度能力為 none, so that 廣告不會超前於路徑。
2. As an 決策者, I want 四幀、PES 標記與序列結束的模型分開標已核對或 unknown, so that 缺口不會被寫成已實作。
3. As an 畫質負責人, I want GPU 路徑證明色度仍在, so that 沒人假設 shader 能救回已丟的 YUV。
4. As an 播放中的使用者, I want 運動或序列缺口時落回既有 Surface, so that 畫面不會停在舊的四幀合成。
5. As an 驗收者, I want 拷貝、記憶體與時間對上 60Hz 預算, so that 靜態色度方案不會被說成全動態加速。
6. As an 後續實作者, I want 原型被限制成一個隔離接縫, so that 本決策不會生成第二套渲染器。
7. As an 畫質驗收者, I want 沒有接收端實拍就不填像素指標, so that 文件推論不會被當成已量測的色差。

## Implementation Decisions

盤點對象限於既有 Surface 輸出與 `WfdCapabilityTable` 的 none。標出 PES 組裝是否已保留官方色度序列需要的幀計數或標記；沒有就寫 unknown，不假造欄位。所有權要寫清：解碼輸出、GPU 影像、合成結果、以及落回 Surface 的責任在連線結束時如何釋放。活動連線結束仍清空暫態。

不新增渲染模組、不改 `H264SurfaceDecoder` 的呈現策略、不把色度路徑接上 UIBC。若決策是 Conditional-go，下一張單只允許那個隔離接縫，且必須先有另案授權的靜態彩色文字／細線向量與 CPU 參考比對。本單不產生像素。接縫的輸入必須是仍帶色度的影像；若盤點發現唯一來源已是 Surface RGB，就寫 No-go 或 Conditional-go，並禁止提案「先讀回再猜色度」。

60Hz 預算至少定性列出：每幀額外拷貝是否超過一輪、額外緩衝是否跨幀保留、落回 Surface 是否多一幀延遲。這三項任一未知，就不得 Go。讀回成本若只在靜態序列出現、運動時為零，仍要寫出誰負責切換，避免靜態合成粘在動態畫面上。

## Testing Decisions

本單不建置、不跑測試、不採樣畫面。既有解碼與 PES 接縫只用來確認「現況沒有色度重建」。未來原型才使用另行授權的靜態向量對 CPU 參考；動態素材不拿來宣稱本功能成功。沒有接收端影像就不能勾選畫質。合成或文件推論不填 PSNR、色差或任何像素指標。

## Acceptance Criteria

- [x] 決策為 Go、No-go 或 Conditional-go，且廣告維持 none。研究完成不是產品驗收。
- [x] 協議盤點含四幀、PES 標記、序列結束；未從官方頁核對的句子標 unknown。
- [x] 寫明現行 Surface 可能已丟色度，以及 shader 不能還原已丟資料。色度仍在的取用點若未知，不得 Go。
- [x] 拷貝、記憶體、時間相對 60Hz 有定性預算；數字缺失就寫未知，不填 0。
- [x] 運動與序列缺口的落回、以及緩衝所有權與連線結束釋放，都有明確句子。做不到則不是 Go。
- [x] 需要 CPU 讀回才能成立時，為 Conditional-go 或 No-go，並說明對 60Hz 的影響。
- [x] 無接收端實拍則畫質項為未驗，不造像素指標。不降幀、不降 codec 品質。
- [x] 停止條件：第二條實驗、新渲染框架、或把本單當成 001 的額外基線，則停。

## Out of Scope

原型、改廣告、全動態吞吐、壅塞控制、HEVC、MS-MICE、新的使用者依賴、以及任何幀率或 codec 品質下降。

## Further Notes

官方色度重建見下節已核對條款。`MediaCodec` 輸出限制：<https://developer.android.com/reference/android/media/MediaCodec>。共同契約：[acceptance](acceptance.md)。研究候選：[protocol opportunities](../../../.slim/research/mirax-protocol-opportunities-20261030.md)。

索引見 [README](README.md)。縮放不改協商模式，見 [ADR 0003](../../adr/0003-picture-scale.md)。本單不改廣告、不開 GitHub、不把靜態色度加成 60Hz 契約的修復。
四幀模型未核對的標記保持 unknown，不從名稱推測 PES 欄位位置。
隔離接縫若需要新的渲染框架才能表達，決策改為 No-go。
本單結束時廣告仍是 none，不留下原型碼。

## 2026-11-21：現有解碼路徑的色度取用點

- **輸入與輸出是不同證據。** `MpegTsDepacketizer.java:27–62` 的 `VideoPesSample` 保留 H.264 payload、PTS、RTP 與健康資訊，不提供解碼後色度平面或四幀序列標記欄。本次無原始 PES 標記可核對，序列覆蓋仍 unknown。
- **code7 直接輸出到 Surface。** `AvcCodecInput.kt`、`H264SurfaceDecoder.kt` SHA-256 匹配 code7 `attempt-02/android-inputs.before.csv:48,54`。`AvcCodecInput.kt:61–63,116–125` 將 Surface 交給 `MediaCodec`，應用僅取 `BufferInfo`、釋放索引與 render callback；`H264SurfaceDecoder.kt:981–1017` 略過輸出格式通知，不取 YUV `Image`／GPU handle。現有 codec 由 `stopCodec()` 停止與釋放（1272–1289）；沒有重建緩衝可保留或回退。本碼不證明 HAL 把色度丟掉，也不提供 App 可取用的 pre-Surface 平面。
- **封存無接收端色度證據。** `849e…/media.json:157–161,201–205` 的 NV12 屬 Windows Chrome，不能代入 TCL。code7 `TraceExport.kt:161–182` 無平面、pixel format 或 GPU buffer 所有權欄；`e172` 原 `trace-summary-absolute.json:3–5,30–34` 有 4,310 筆 `surface_rendered`，`displayed_pixels_verified=false`。沒有面板像素或序列重建證據。

**現有 Surface 路徑直接做重建：No-go。** GPU 取用點、owner／跨幀壽命、額外拷貝、記憶體與回退時序皆未證，不能說滿足每幀 16.667 ms；Android 平台其他路徑仍 unknown。不從 Surface RGB 猜回已失色度；`microsoft_color_space_conversion` 仍為 `none`。未建置、未採樣、未操作裝置或重跑投放；畫質與效能皆未驗。

## 2026-11-21: MS-WFDPE high-fidelity chroma protocol

**Verified.** [§2.9 High-Fidelity Color Space Conversion](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/2619d549-a4e3-4607-a180-f1964c61860f) describes recovering chroma from four repeat frames. [§2.9.1.1 microsoft_color_space_conversion](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/efea2e38-5ca5-49c9-abf7-61b85df54dfd) defines the signaling and processing; [§3 Structure Examples](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/859c6386-96d4-41ef-bf34-cf60c3f9458f) shows the M3 exchange.

- **Start.** The Source requests `microsoft_color_space_conversion` in RTSP M3; the Sink responds with `supported` or `none`. On `supported`, the Source applies the scheme only to repeat frames with no motion relative to the previous frame. The repeat-frame definition allows small changes such as a blinking cursor. The Source increments its frame counter once per converted repeat frame and wraps from `3` to `0`.
- **PES marker.** The wire marker is the count of stuffing bytes in the MPEG-2 video PES packet header. The Source writes `frame counter + 1` stuffing bytes. The Sink maps `1`–`4` bytes to counters `0`–`3` by subtracting one; `0` or more than `4` bytes means no counter. MS-WFDPE specifies neither a separate counter field nor a fixed byte offset.
- **Four phases.** For each 2×2 chroma block, the Source selects one sample during 4:4:4 → 4:2:0 conversion. The Sink writes the decoded H.264 4:2:0 sample into its 4:4:4 output buffer:

  | Counter | Source selects | Sink writes |
  | --- | --- | --- |
  | `0` | Top left | Create a new buffer and fill all four positions |
  | `1` | Top right | Replace top right only |
  | `2` | Bottom left | Replace bottom left only |
  | `3` | Bottom right | Replace bottom right only |

**Completion vs. interruption.** Phase `3` completes an intact four-phase group; it does not end the stream or disable the extension. Motion makes a frame ineligible, but §2.9.1.1 specifies no abort marker, counter reset on interruption, or restart rule. A no-counter frame is not a defined stop or motion signal. Source motion detection, missing/duplicate/reordered phase handling, timeouts, and Sink display fallback are unspecified in these clauses.

**Mirax policy, not an MS-WFDPE requirement.** If a future implementation detects motion or a broken sequence, discard the composite and return to the existing Surface path on the next frame. Never fill gaps from a previous group. A future composite would be owned by its decode generation and released on replacement or connection end. The composite must span phases `0`–`3`; its actual format, residency, copy count and fallback delay are unknown. A copy-based CPU readback would require synchronization and a transfer within the 16.667 ms frame budget, and cannot recover chroma already lost at the Surface boundary. There is no evidence that a pre-Surface CPU readback is necessary or sufficient.

**Coverage.** Protocol text only; no on-wire behavior, runtime support, or image quality verified. `MpegTsDepacketizer.java:276–294` retains PTS and skips the PES header before assembling AVC bytes, so the current path does not propagate the stuffing count. The existing Surface-path No-go and `microsoft_color_space_conversion: none` are unchanged. [Appendix A notes 15–16](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/6b66a34f-8b8b-461d-8261-6f285248c3b7#Appendix_A_15) list older Windows exceptions, not a runtime observation of the paired Windows host. No prototype or second experiment.

2026-11-23：本單已結案（8／8），無新增動作

本單 8 條驗收條件在先前輪次已全部勾選。本輪僅核對計數與既有結論一致：GPU 靜態高保真色度重建維持原決策，未新增實作或量測。

本輪未重跑該單的任何實驗，也未操作裝置。
