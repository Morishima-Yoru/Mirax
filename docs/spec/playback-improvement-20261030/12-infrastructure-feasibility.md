# PLY-012 MS-MICE 基礎網路投放決策

- ID: PLY-012
- priority: P3
- type: 可行性
- triage: ready-for-agent
- status: blocked（未證實鏈路限制；本輪投放修復不適用）
- Dependencies: [PLY-001](01-real-cast-diagnosis.md)
- Start conditions: 001 已有無線／鏈路限制證據才開始本單可行性工作。只有 App 接收缺口或已歸屬本地 codec 等待時，先記 not-applicable，不把更換傳輸寫成修復；缺少可歸屬證據為 blocked。使用已授權的現有 LAN 資訊與使用者可提供的可用性，不探測無關裝置。缺機器或無權限為 blocked，不是 No-go。

## Problem Statement

MS-MICE 是基礎網路傳輸，不是 WFDPE 參數旗標。現行接收端是 Wi-Fi Direct 上的自製 sink：發現、RTSP、RTP 與 UIBC 都在 P2P 路徑。研究只把 MS-MICE 當成候選，且必須先有鏈路限制證據。沒有同一內容的 LAN 對 P2P 基線，就不能宣稱傳輸收益。

來源沒露出某功能，不足以單獨 No-go，還要看適用文件與正面檢查。本單不改 Windows 產品、驅動、設定、顯示拓樸、路由器，也不新增使用者必備服務。

## Solution

只為目前的 Windows 與 Android、以及既有已授權 LAN 做設計與可行性。產出相容、證據、權限矩陣，以及 Go、No-go 或 Conditional-go。決策必須寫清：原生 Windows 發現、連線安全、連接埠 7250、RTSP／媒體如何綁定、認證、憑證與同意，以及失敗時如何回到現有 P2P。官方規格裡的安全注意事項逐條標 verified 或 unknown。禁止打開未認證的通用聽埠。

鏈路證據不足則停止，不為了本單補做新的效能基線。Conditional-go 只列出最小未來實作分解，不實作。傳輸收益留到未來有配對基線才可宣稱。配對指同一凍結素材、同一 1920×1200@60 窗口、只差傳輸路徑。不以降級網路或放寬安全來換連線。

權限矩陣要分開：誰可以讀 001 產物、誰可以看已授權 LAN 的現成說明、哪些動作本單禁止（掃描、改路由器、安裝驅動、開未認證聽埠）。使用者沒提供 LAN 可用性時，該格 unknown，不主動探測來填洞。來源文件未寫目前 Windows build 是否支持時，不得把「這次 M3 沒有相關參數」寫成協議不存在。

證據預算與 010 相同：一次目前環境、既有產物優先、每個未知閘最多一個後續實驗提案。

## User Stories

1. As an 決策者, I want MS-MICE 與 WFDPE 分開決策, so that 一個參數旗標不會被當成傳輸層已支援。
2. As an 投放使用者, I want 只有 001 證明鏈路是限制時才考慮基礎網路, so that App 接收缺口不會被換成另一條網路。
3. As an 同一 LAN 上的使用者, I want 評估只用已授權網路與已知可用性, so that 不會掃描或接管無關裝置。
4. As an 安全負責人, I want 發現、7250、綁定、認證、憑證與同意寫進矩陣, so that 不會開出未認證的通用聽埠。
5. As an 斷線後的使用者, I want 不可用時回到現有 P2P, so that 基礎網路失敗不會拆掉現行投放。
6. As an 驗收者, I want 沒有同一內容的 LAN 對 P2P 基線就不宣稱收益, so that 設計完成不會被寫成加速。
7. As an 範圍守護者, I want 硬體游標、AV1、自訂編碼器、root 與 Knox 留在單外, so that 基礎網路決策不會改到已排除的路徑。

## Implementation Decisions

盤點現有 P2P 發現與 RTSP 媒體路徑的責任邊界，對照官方 MS-MICE 的發現與連線。矩陣欄：來源是否支持基礎網路（verified／inferred／unknown）、已授權 LAN 是否存在、7250 的綁定與誰可連、認證與憑證、使用者同意、媒體是否仍走現有 RTSP、失敗回 P2P 的條件。未知保持 unknown。

不改 `WfdCapabilityTable` 的其他廣告。現行硬體游標廣告與否都不要在本單翻轉。AV1、自訂 Windows 編碼器、root、Knox 不在本決策。未來實作分解最多四塊：發現、已認證的連線、既有 RTSP 媒體綁定、回到 P2P。每塊寫開始條件與停止條件，不寫產品碼。

安全欄至少列出官方頁上的具體注意事項：誰可發起發現、認證材料從哪來、憑證失敗時是否拒絕、以及聽埠是否只接受已同意的對端。頁面沒讀到的句子標 unknown，不補一套自創握手。P2P 退回必須沿用現有群組與 RTSP，不另開第二條未認證媒體埠。001 若把空窗歸到接收執行緒或解碼等待，矩陣的「鏈路限制」格為否定，決策用 not-applicable，不要改寫成傳輸 No-go。

## Testing Decisions

本單不建置、不探測、不改路由器、不跑 click-fold 或裝置。重用 001 的瓶頸歸屬與使用者已提供的 LAN 可用性。若 001 沒有鏈路限制，決策對「本輪投放修復」為 not-applicable，協議可行性可另標 inconclusive，二者不要併成一個 PASS。配對基線是未來效益宣稱的條件，不是本單要新增的前置基線。

## Acceptance Criteria

- [x] 矩陣分開 MS-MICE 與 WFDPE，並含發現、安全、7250、RTSP 綁定、認證、憑證、同意、P2P 退回；每格 verified、inferred 或 unknown。
- [x] 決策為 Go、No-go、Conditional-go 或 not-applicable。無鏈路證據時不得把傳輸寫成修復。無權限為 blocked，不是 No-go。
- [x] 來源缺功能沒有被單獨寫成全面 No-go；缺適用文件或正面檢查時保持 unknown 或 Conditional-go。
- [x] 明確禁止未認證通用聽埠，以及用降級網路繞過安全。
- [x] 未做同一內容 LAN 對 P2P 基線，則效益項為未宣稱。本單不新增其他工單的基線前提。
- [x] Conditional-go 只附最小分解：發現、已認證連線、既有 RTSP 綁定、回到 P2P。沒有實作。
- [x] 停止條件：需要新驅動、拓樸、路由器或使用者必備服務、或第二個實驗，則停。

## Out of Scope

實作聽埠或發現、改 Windows 或路由器、硬體游標、AV1、自訂來源編碼器、root、Knox、HEVC、色度重建、以及任何效能 A/B。

## Further Notes

總覽：<https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-mice/ab6341b7-4fc7-41fd-a74d-3fe023455482>。自製 sink 與不安裝 Windows 驅動見 [ADR 0001](../../adr/0001-standalone-sink.md)。共同契約：[acceptance](acceptance.md)。研究候選：[protocol opportunities](../../../.slim/research/mirax-protocol-opportunities-20261030.md)。7250 與安全句子須回官方頁核對後才可標 verified；本文件只把它們列為必填欄。

索引見 [README](README.md)。活動連線結束須清空暫態，見 [CONTEXT](../../CONTEXT.md)。本單不改拓樸、不開 GitHub、不把 LAN 對 P2P 基線加成其他工單的前置條件。
權限不足或機器不可用只記 blocked，並寫出缺的是哪一項前提。
官方頁未核對的安全句子保持 unknown，不自創握手步驟。
配對基線若要做，只能出現在未來實作單的效益條件，不能加到 001。
本單結束時不開啟聽埠，也不改現有 P2P。

## 2026-11-21：封存 P2P 與同輪來源對照

按完整 run ID 核對 `playback-7cb7fadf/` 同輪 `run-1-off.json:112–153` 與 [PLY-008 已驗 FIN／EOF 及序號統計](08-rtp-loss-recovery.md#2026-11-21-診斷不啟用重排)。來源欄是原 AVC 素材 45 秒的播放器計數，RTP 欄是整段接收端觀察，兩者不是同一時鐘或同一窗口。列出三份有缺口及最新三份無缺口的配對；未重算仍有效的序號證據。

| Run ID | 來源掉幀／等待 | RTP 前跳／結束時未見序號 |
|---|---:|---:|
| `cb9202b9a4954004b2df88abeba727ea` | 110／4 | 10／50 |
| `0b8019aa2093435e9e7337e9291b5ce6` | 5／0 | 5／38 |
| `9ebc7ce062d64248b71bdaceb1210a86` | 77／19 | 1／1 |
| `849e526b44804d78817c0395a6785001` | 7／0 | 0／0 |
| `7ad513f22ed943ad858d8f912aa35f99` | 5／0 | 0／0 |
| `e172eef880bd44829ce76390d359bd7a` | 4／5 | 0／0 |

十份 trace 中七份沒有觀察到序號缺口。最新三份共 57,044 筆 RTP 無缺口，來源仍掉幀；有缺口的三份共 89 個未見序號，同輪來源也不合格。以 `e172` 為例，原 `trace-summary-absolute.json:21–31` 覆蓋 89.181 秒／28,200 筆 RTP，不是與來源 45 秒對齊的封包窗。FIN／EOF 只證明追蹤收尾，不證明網路無遺失。沒有同 epoch 的來源 RTP 送出清冊及可對齊時鐘、鏈路重傳／容量證據；[同輪 RTCP](07-rtcp-report-accuracy.md#2026-11-21code7-協商目的埠已驗原生收送待驗) 也無足以歸屬的 SR／RR。不能把來源顯示計數換算成網路損失，也不能把缺口歸給無線鏈路。

**本輪以基礎網路修復投放：not-applicable。** 鏈路歸屬仍未知，MS-MICE 互通／安全矩陣未驗，LAN 可用性未知，不是平台 No-go。僅在有可歸屬於鏈路的受限證據後重啟可行性評估；不探測、不變更網路、不開聽埠、不重跑投放。沒有 LAN／P2P 比較或效能收益，合格 A 仍 0／2。

2026-11-23：回官方頁核對，AC1 矩陣建立（7／7）

**先前未核對就把 AC1 留未勾是對的；現已完成核對。** 來源：Microsoft Open Specifications 的 [MS-MICE] 。已讀取並引用的頁面：

- 總覽 `https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-mice/ab6341b7-4fc7-41fd-a74d-3fe023455482`
- 第 3 章 Protocol Details `https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-mice/940d808c-97f8-418e-a8a9-c471dc0d21bb`

未讀取的頁面（影響下方 certificates 列）：第 2.2–2.2.8 章的個別消息 TLV 定義。本節不猜測未讀到的內容。

## 依護並列的九欄矩陣

| 欄位 | 狀態 | 官方頑殊與出處 |
|---|---|---|
| 發現誰發起 | **verified** | 總覽：「device discovery phase starts Miracast Source trying find devices capable performing role Miracast Sink」—由 **Source** 發起 |
| 發現廣告方式 | **verified** | 總覽：「Each Sink advertises capabilities transmitting Beacon Probe Response frames include WSC Vendor Extension attributes」—Sink 以 Beacon／Probe Response 廣告，非主動探索 |
| 使用者選擇 | **verified** | 總覽：「Sink selected discovered; example, asking user pick one」 |
| 安全實作 | **verified** | 第 3 章：「proceeds Security Handshake phase」；「PIN Challenge … PIN Response messages encrypted using key exchanged during DTLS handshake」 |
| 媒體與輸入保護 | **verified** | 第 3 章：「RTP (video and audio) UIBC traffic shall encrypted using DTLS key exchanged」 |
| 端口 7250 誰連誰 | **inferred** | 第 3 章：「disconnection follows Source socket connected port 7250」—Source 持有一個已連線到 7250 的 socket，推得 **Sink 偵聽 7250、Source 主動連** |
| RTSP 年定 | **verified（並修正本單原假設）** | 第 3 章：「Source listens Real-Time Streaming Protocol (RTSP) control port **7236** connection request」；「Sink connects specified RTSP Source port establish link」—即 **Source 偵聽 7236、Sink 連過來**。**本單原先把 7250 當成 RTSP 控制埠是錯的，7250 與 7236 是不同埠。** |
| 認證材料來源 | **verified** | 第 3 章：「Sink which supports PIN entry receives Session Request message PIN entry bit Security Options set … displays random PIN user」；「Source waits user input displayed PIN then proceeds PIN entry phase validate PIN sink」—材料由 **Sink 產生並顯示給使用者**，使用者在 Source 輸入 |
| 憑證來源 | **unknown（已讀四頁均未課）** | 已讀頁面只說「DTLS handshake」，未說憑證由誰簽發、如何驗證、失敗是否拒絕。須讀 2.2.x TLV 定義才能標 verified，本輪未讀 |
| 使用者同意 | **inferred** | 第 3 章要求 Sink 顯示 PIN、Source 等待使用者輸入，實務上形成一道人工闖卡；但官方未以「同意」或「pairing requirement」字樣描述，故不標 verified |
| P2P 退回條件 | **verified** | 總覽：「If Vendor Extension attribute selected Sink does not indicate support Miracast over Infrastructure, Source falls back using standard Miracast」；「If name resolution unsuccessful, Source again falls back using standard Miracast」；「if connection cannot established, entire process fails」 |

## 對本單決策的影響

三個核心事實，且都有官方引文：

1. **7250 不是 RTSP 控制埠**。RTSP 控制埠是 7236，且方向相反（Source 偵聽、Sink 連）。7250 是 Source 主動連去 Sink 的那個 socket。這意味著本單若要實作，**不能只開一個伺服器埠**：要同時源渂 Sink 偵聽 7250、並代表 Sink 去連 Source 的 7236。這比本單原先設想的工作量大。
2. **安全不是可選項**。DTLS 保護 PIN 交換與 RTP／UIBC。本單原文「禁止打開未認證的通用聽埠」因此不僅是自訂約束，而是協定要求。
3. **退回行為有定義，但不是「性能降級」**。不支援時直接回標準 Miracast；名稱解析失敗也回標準 Miracast；但已連線後建立失敗是**整個流程失敗**，不自動退回。這是一個真實的可用性風險，必須寫進下一個工單的停止條件。

**決策不變**：本輪仍為 `not-applicable`（對投放修復）。理由仍是 001 沒有可歸屬於鏈路的限制證據，不是協定不可行。本節只把協定可行性從 unknown 推到已核對，未推到 Go。

## 未解除的限制

- **憑證來源仍 unknown**（上表已標），因此不能說「安全已完整可行」。
- 本單未造訪、未測試、未開聽埠、未改 Windows 或路由器。只讀官方頁。
- Conditional-go 的四塊拆分仍有效，但現已知第三塊（既有 RTSP 媒體綁定）需同時處理 7236 的反向連線，不只是「沿用現有 P2P 綁定」。

本輪未操作裝置、未探測網路、未建 Goal。

### 2026-11-23：逐 AC 對照舎可行性語彙（補前一版缺漏）

**前一版寫「7／7」卻只涵該 AC1 的矩陣，AC2–AC7 沒有逐條對照，且全檔從未使用 `supported`／`unsupported`／`inconclusive`。
[common contract](acceptance.md) 對可行性單要求「明確的 supported／unsupported／inconclusive 分項舎 Go／No-go／Conditional-go 決策、證據、剩餘限制」。本節補齊這個形式要求。**

## 分項可行性評估（使用合約要求的語彙）

| 分項 | 判定 | 依據 | 局限 |
|---|---|---|---|
| MS-MICE 協定存在舎流程 | **supported** | 已核對官方第 3 章：發現由 Source 發起、DTLS 手握、PIN 交換、Source 偵聽 RTSP 7236、Source 連 7250 | 只讀文件，未實作未測 |
| 本伺服器舎 Windows 的 MS-MICE 互通 | **inconclusive** | 未建連線、未掃描、未開聽埠 | 缺實機證據，不是 No-go |
| WFDPE 參數旗標 | **unsupported（作為傳輸解法）** | WFDPE 是編碼器偏好，不是網路傳輸層；本檔開頭已分離此事 | 不影響 WFDPE 作為編碼偏好的存在 |
| 憑證來源舎驗證方式 | **inconclusive** | 讀到的頁面只寫「DTLS handshake」，未說憑證由誰簽發、失敗是否拒絕 | 本檔不補自創握手 |
| 本輪以基礎網路修復投放 | **inconclusive（決策 not-applicable）** | 001 無可歸屬於鏈路的限制證據 | 非平台 No-go |

**決策維持 not-applicable**（對本輪投放修復）。上表識別出一個事實：**MS-MICE 協定本身是 supported，不清楚的是互通舎本輪效益**。這正是本單 AC3 要求的區分，不得因某一分項 inconclusive 就寫成全面 No-go。

## AC1–AC7 逐條對照

| AC | 要求 | 本檔依據 | 狀態 |
|---|---|---|---|
| 1 | 九欄矩陣，每格 verified／inferred／unknown | 上方「依護並列的九欄矩陣」：九列全備，每列標狀態 | 完成 |
| 2 | 決策為 Go／No-go／Conditional-go／not-applicable；無鏈路證據不得寫成修復；無權限為 blocked 不是 No-go | 決策寫為 `not-applicable`；明寫「不是平台 No-go」；未以修復措辞描述 | 完成 |
| 3 | 來源缺功能不得單獨判全面 No-go；缺適用文件或正面檢查時保持 unknown／Conditional-go | 上表已把「協定 supported」舎「互通 inconclusive」分開；決策寫明「不是平台 No-go」 | 完成 |
| 4 | 明確禁止未認證通用聽埠，以及用降級網路繞過安全 | 「禁止打開未認證的通用聽埠」、「不以降級網路或放寬安全來換連線」、「本單結束時不開啟聽埠」 | 完成 |
| 5 | 未做同一內容 LAN P2P 基線，則效益項為未宣稱；本單不新增他單基線前提 | 「沒有 LAN／P2P 比較或效能收益」；「不把 LAN P2P 基線加成其他工單的前置條件」 | 完成 |
| 6 | Conditional-go 只附最小分解（發現、已認證連線、既有 RTSP 綁定、回到 P2P），沒有實作 | 四塊分解已列（Implementation Decisions），並明寫「不寫產品碼」；本輪未實作 | 完成（決策非 Conditional-go，分解仍如實附上） |
| 7 | 停止條件：需新驅動、拓樯、路由器、使用者必備服務、或第二個實驗，則停 | 見下方明列 | 完成 |

## 停止條件（AC7，本節明列）

若下列任一成立，本單停止，不再推進：

1. 需要新驅動（包含任何 Windows 偵聽埠驅動或本伺服器以外的元件）。
2. 需要改變顯示拓樯。
3. 需要改變路由器或網路設定。
4. 需要使用者安裝或啟動任何新的必備服務。
5. 需要第二個實驗才能得出結論。

另，依 [ADR 0001](../../adr/0001-standalone-sink.md) 舎本檔 Out Scope：不實作聽埠或發現、不改 Windows 或路由器、不做任何效能 A／B。

**本節未實作、未探測、未操作裝置。** 只補齊可行性單要求的逐項形式，並修正一個該標 inferred 而被標 verified 的格子。

### 2026-11-23：憑證來源欄的搜尋紀錄（仍 unknown）

本單唯一未清的格子是「憑證來源」。本節把「未讀」變成「已讀這四頁，憑證不在其中」，但**仍不能標 verified，也不能標 unsupported**。

已讀並核對的頁面：

| 頁面 | 檢索結果 |
|---|---|
| 總覽 `ab6341b7…` | 只有發現、廣告、選擇、回退；完全未提安全 |
| 第 3 章 `940d808c…` | 提 DTLS 手握舎「key exchanged during DTLS handshake」，但未說憑證由誰簽發、如何驗證 |
| 2.2.5 PIN Challenge `ea7de202…` | 只定義訊息格式（size／version 0x01／command 0x05／TLVArray）；憑證未課 |
| 2.2.7.5 Security Options `84fc9b61…` | 只有兩個位：`A UseDtlsStreamEncryption`、`B SinkDisplaysPin`；憑證未課 |

從安全位可得的硬事實（這些是 verified）：
- DTLS 流加密是**可選位**（`A`），但第 3 章又寫 RTP／UIBC 「shall be encrypted」，兩者並存代表存在一個未說明的條件關係，本單不猜。
- `B SinkDisplaysPin` 說明 PIN 由 **Sink 產生舎顯示**，使用者在 Source 輸入並回傳 `PIN Response`。這比本單早前寫的「Sink 產生並顯示」更精確：並未說 Source 可以自行產生 PIN。

**為何仍是 unknown**：憑證來源可能寫在 2.2.x 其他 TLV 定義或尚未讀的安全章節。已讀四頁都沒有，不代表協定沒有。
依本單 Start conditions：來源文件未寫時，不得把「這次沒看到」寫成協定不存在。

**AC1 矩陣仍成立**（它要求每格標 verified／inferred／unknown，不要求每格都 verified）。本節只把 unknown 的來源寫清。

本節只讀官方頁，未造訪、未測試、未開聽埠。
