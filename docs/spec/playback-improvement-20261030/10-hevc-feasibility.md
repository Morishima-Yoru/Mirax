# PLY-010 HEVC 原生投放互通決策

- ID: PLY-010
- priority: P3
- type: 可行性
- triage: ready-for-agent
- status: completed（可行性決策；未驗 HEVC 投放互通或效能）
- Dependencies: [PLY-001](01-real-cast-diagnosis.md)、[PLY-003](03-hardware-avc-selection.md)
- Start conditions: 先重用 001 已有的 M3／M4、來源 build、以及 003 的 AVC 硬解事實。缺權限或缺已確認機器時記 blocked，不記 No-go。本單不安裝 Windows 工具、驅動或軟轉碼，不新增使用者依賴。

## Problem Statement

官方 wfdx 能力含 H.265 profile 位元，但附錄 A 把 wfdx 範圍寫在 Windows 10 v1511，目前來源 build 未由本文件測定。現行 wfdx 廣告以 H.264 level 5.1 組成，本輪未看到非零 HEVC profile。`MpegTsDepacketizer` 把 PMT `0x24` 與 AVC `0x1B` 一併認成影像 PID，下游仍是 `H264SurfaceDecoder`。認出 PID 不是 HEVC 解碼。

只廣告 AVC、且 M4 選 AVC，不能證明 HEVC 不被此來源支援。沒有驗證過的解碼端到端路徑之前，不得廣告 HEVC。協商參數也不能用來指定某顆 Windows encoder MFT，或承諾播放中任意切換 codec。

## Solution

本單只做有界決策，不做 HEVC 功能。產出一份來源 build 與 Android 能力矩陣，每格標 verified、inferred 或 unknown，並給 Go、No-go 或 Conditional-go。Go 只在正面且適用的證據上成立。來源路徑明確未解時，可以有界 Conditional-go，但不得宣稱互通。研究做完不是產品驗收，也不新增其他工單的基線前提。

證據預算：一次目前環境、既有產物優先。不展開跨版本普查。每個未知閘最多一個後續實驗提案，然後停在誠實決策。可選的未來實驗是一則已授權的已知 HEVC 樣本硬解，本單不做。

下一張實作單只允許預告這些工作，不在本單實作：VPS／SPS／PPS、NAL、帶型別的 codec、解碼器、恢復、以及失敗時回到 AVC。大綱須寫每項的輸入與停止條件，例如沒有 VPS 就不送進 HEVC 解碼器、解碼失敗就留在 AVC，且不改 1920×1200@60 窗口。

附錄 A 的 v1511 範圍與現行來源 build 對不上時，該格維持 unknown。不得用「文件較舊」或「Android 裝置列得出 HEVC」單獨給 No-go 或 Go。可持續吞吐未知時，即使尺寸與速率被標為支援，決策最高只到 Conditional-go，且正文要寫明這不是已達成的 60Hz 吞吐。

## User Stories

1. As an 決策者, I want 來源 build 與 Android 能力分成 verified、inferred、unknown, so that 缺機器不會被寫成 No-go。
2. As an 接收端維護者, I want 沒有端到端硬解證據前維持不廣告 HEVC, so that PMT `0x24` 不會被當成支援。
3. As an 測試者, I want AVC-only 的 M3／M4 不被當成 HEVC 不支援的證明, so that 缺席不會直接關閉路徑。
4. As an 實作者, I want 下一張單只涵蓋 VPS／SPS／PPS、NAL、typed codec、decoder、recovery 與 AVC fallback, so that 本單不會膨脹成完整功能。
5. As an 來源使用者, I want 決策不承諾選定特定 encoder MFT 或即時切 codec, so that RTSP 參數不被誤當成編碼器遙控。
6. As an 驗收者, I want 尺寸速率支援與可持續吞吐分開, so that 能力表勾選不會被寫成 60Hz 吞吐已達成。
7. As an 後續實驗設計者, I want 最多一個已授權的已知 HEVC 樣本硬解提案, so that 可行性不會變成開放式跨版本普查。

## Implementation Decisions

只讀既有模組與 001／003 產物：`WfdVideoFormatCodec` 的 wfdx 位元、`MpegTsDepacketizer` 的 PID 型別、`H264SurfaceDecoder` 的 AVC Surface、以及 003 記錄的硬解元件。矩陣欄至少含：來源 build、M3 是否詢問 wfdx、M4 選定、PMT 型別、Android 解碼器是否列出 HEVC、尺寸／速率是否支援、可持續吞吐是否未知。沒有的格子寫 unknown，不補假數據。

不改廣告、不選 MFT、不加軟轉碼。Conditional-go 的下一張單必須仍走原生 Windows 投放，並在 HEVC 失敗時留在 AVC，不降 1920×1200@60 的現行驗收窗。

## Testing Decisions

本單不新增產品測試、不跑裝置、不建置。核對既有 `WfdProtocolTest` 是否只覆蓋 AVC 廣告；缺 HEVC 夾具記為尚未覆蓋，不補假通過。若要提案那個唯一後續實驗，寫清授權條件：一則已知 HEVC 樣本、既有硬解、不換來源編碼器、不安裝 Windows 工具。未授權則不做，並在矩陣把該格留 unknown。

尺寸／速率用 Android `VideoCapabilities` 的公開語意分開寫，不把 configure 成功當成持續吞吐。001 若只有 AVC 的 M3／M4，摘錄進矩陣時標明「不能否定 HEVC」，不要改寫成不支援。沒有 D3 或 SPS 時，基本串流欄位維持 unknown，不從 PMT 型別推斷 VPS。

## Acceptance Criteria

- [x] 產出矩陣：來源 build、M3／M4、PMT、Android HEVC 能力、尺寸速率、可持續吞吐；每格 verified、inferred 或 unknown。
- [x] 決策是 Go、No-go 或 Conditional-go 之一。Go 附正面適用證據。無機器或無權限為 blocked，不是 No-go。
- [x] 寫明 AVC-only offer 加 AVC M4 不能證明不支援。PMT `0x24` 不是解碼支援。
- [x] 決策不廣告 HEVC，不承諾特定 MFT 或即時 codec 切換，不宣告互通，除非已有端到端證據（本單預期沒有）。
- [x] Conditional-go 只附下一張有界實作大綱：VPS／SPS／PPS、NAL、typed codec、decoder、recovery、AVC fallback。
- [x] 尺寸速率與可持續吞吐分開；未知不填 0。研究完成不等於產品驗收。
- [x] 停止條件：需要新驅動、軟轉碼、新使用者依賴、或第二個後續實驗，則停並標剩餘 unknown。

## 可行性決策

沿用[分層矩陣與唯一裝置實驗](../../research/ply-010-hevc-feasibility-20261102.md#L79-L90)，不重跑。

- **已驗**：來源 Windows 11 24H2 `26100.6584`。TCL 的 `c2.mtk.hevc.decoder` 對原 HEVC Main `854×480@30` 樣本 30 入／30 可讀 YUV、雙 EOS、PTS 多重集合相同。`instrument.stdout.txt:10,14` 留有能力與解碼原證。
- **已核實 API 回報**：`1920×1200@60` 尺寸／速率支援為 true，但三個廠商 performance points 均不覆蓋。持續吞吐、HEVC M3／M4、實際 PMT、WFD 互通與影片層品質仍未知。
- **Conditional-go** 僅限[有界實作大綱](../../research/ply-010-hevc-feasibility-20261102.md#L49-L58)。保留 AVC、HEVC 不廣告；不把樣本硬解通過當成 60 Hz 效能或可投放證明。

## Out of Scope

實作 HEVC、改 wfdx 廣告、AV1、自訂 Windows 編碼器、GPU 色度、MS-MICE、強制安裝來源工具、以及把本決策加成 001 或 002 的前置條件。

## Further Notes

附錄 A 與產品資格：<https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/6b66a34f-8b8b-461d-8261-6f285248c3b7>。codec 表：<https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/5806ab5b-10de-4aa7-90b2-72d5293c28a3>。能力與持續效能：<https://developer.android.com/reference/android/media/MediaCodecInfo.VideoCapabilities>。H.264 level 不是速度旋鈕，見 [protocol opportunities](../../../.slim/research/mirax-protocol-opportunities-20261030.md)。共同契約：[acceptance](acceptance.md)。1511 範圍與現行來源 build 不一致時，維持 unknown，不以文件年代單獨 No-go。

不安裝來源軟體見 [ADR 0001](../../adr/0001-standalone-sink.md)。索引見 [README](README.md)。本單不改索引、不開 GitHub、不把決策寫成 002 的前置條件。沒有端到端樣本之前，Go 不適用。
矩陣裡的 inferred 必須寫出推論依據；沒有依據的句子改回 unknown。
唯一後續實驗未獲明確授權前，不得執行，也不得把提案本身寫成已測。
Go 的門檻是適用的端到端硬解證據。只有解碼器清單不算。
本單結束時留下決策與未知，不留下產品碼變更。

2026-11-23：本單已結案（7／7），無新增動作

本單 7 條驗收條件在先前輪次已全部勾選。本輪僅核對計數與既有結論一致：HEVC 硬體宣告與固定樣本實解的限制仍見 `docs/research/ply-010-hevc-feasibility-20261102.md` §8，WFD 互通與目標持續吞吐仍為 UNKNOWN，廣告未變更。

本輪未重跑該單的任何實驗，也未操作裝置。
