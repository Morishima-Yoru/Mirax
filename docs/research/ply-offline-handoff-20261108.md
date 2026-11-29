# PLY-001–024 離線交付與後續機器檢查

**OFFLINE交付清單，FINAL3／3已批准。** 017的FG017-01及masked confirmed-reset路徑經公開RED→最小修補→GREEN，integration04與最後限定獨立審查已完成。原FINAL1／3、2／3 REJECT及失敗handle／授權successor歷史保留。本表不是新實機操作許可，不修改原票狀態或AC，也不代替Parent最終goal審計。

## 交付界線

- 目標是完成可預先完成的實作，不是宣稱全 24 票、原全票 goal 或效能驗收完成。
- 本次post017分類：8項已接受OFFLINE分支（003／006／007／016／017／018／021／023）、3項繼承成果（001／002／013）、2項可行性結論（010／011）、11項具體前提未滿足（004／005／008／009／012／014／015／019／020／022／024），共24個唯一ID，不是24項PASS。原審計7＋3＋2＋11＋017 gap保持當時歷史，不回填。
- 最新 `integration04` 只有一次實際全量：53 suites／661 tests、零failures／errors／skipped，`:app:testDebugUnitTest :app:assembleDebug :app:compileDebugAndroidTestKotlin` exit0／2m13s。Android source task UP-TO-DATE，重用相容輸出，不是fresh compilation或device execution。177 bound hashes／7 proof bindings／3 public bindings／獨立index draft在該run前後相同；本次docs-only對帳發生於批准後，不把舊manifest改寫成新文件身分。
- 最新未安裝APK `5408175288D9AD9E1372DB794ACF52FA9E2371F5064D2045DB4BA0B42F1394C1`，16,689,255 bytes，封存`C:/Users/User/AppData/Local/Temp/opencode/mirax/offline-ply-20261107-361502a0/offline-delivery-03/app-debug.apk`。歷史655／`45EDA65B…`在offline-delivery-01、659／`8C32765B…`在offline-delivery-02保留，皆非最新候選；APK未安裝。
- 保留 003 廠商平等資格、平台列舉順序及原 fallback。維持 1920×1200@60、codec、完整動態、音訊及全部輸入採樣要求；沒有新實機證據證明這些品質已通過。
- 合格 A＝0。若要宣稱效能收益，仍須兩個合格 A，凍結 `delta=max(A-to-A差值,r)`，同源單修補 `A1-B1-B2-A2` 各 45 秒及最終至少 10 分鐘投放；本表未執行這些步驟。
- 參考機／來源授權仍收回。禁止device/source/ADB/Vanilla/UiAutomator/install/Cast/Windows UI/live hardware/service/NIC/LAN/DNS探測，包含唯讀與清理；十天到期不自動恢復授權。

## 逐票剩餘條件

下列「後續檢查」**全部只在重新取得明確授權、確認當下安全與適用條件後進行**。列出檢查不代表可立即執行；無關掃描、來源安裝與既有失敗窗口重跑不在授權內。

| 原票 | 目前可接受範圍 | 尚缺前提或離線限制 | 後續另授權後檢查 |
|---|---|---|---|
| [PLY-001](../spec/playback-improvement-20261030/01-real-cast-diagnosis.md) | 繼承診斷成果 | 各歷史 run 分列，瓶頸歸屬 unknown；診斷不是合格 A | 只有需要新因果證據時才安排安全短窗，不重跑已完成診斷充數 |
| [PLY-002](../spec/playback-improvement-20261030/02-60hz-contract.md) | 繼承 60Hz 契約修補 | 真一般觸控／S Pen／品質 AC 未齊；保留替代 mode 不等於改 preferred | offer→M3/M4、缺模式／mismatch、完整輸入；協商 60Hz 不當成持續 60fps |
| [PLY-003](../spec/playback-improvement-20261030/03-hardware-avc-selection.md) | 離線廠商中立選型已接受 | 新候選實際 component 未觀察；不改無硬解後備政策 | 實際 component、OS hardware／size-rate／SPS；不得給 MTK 優先資格 |
| [PLY-004](../spec/playback-improvement-20261030/04-receive-decode-isolation.md) | 前提未滿足 | 缺可歸屬 codec-wait、合格 A 的 AU bytes／age／count 包絡及滿載處置 | 先證因果、凍結三上限與 overflow 政策，再准隔離實作及單修補比較 |
| [PLY-005](../spec/playback-improvement-20261030/05-pts-presentation-queue.md) | 前提未滿足 | 缺可配對來源 PTS／burst、重複 output PTS 歧義處理、三上限與 overflow 決策 | 先取得配對與包絡，再作呈現／有效幀保存及影片層品質驗證 |
| [PLY-006](../spec/playback-improvement-20261030/06-uibc-lossless-batching.md) | 離線無損分組已接受 | 單 write 不等於單 TCP packet；未強制 prefix-partial failure，早期fixture曾走可能列舉NIC的host-platform-path，後續no-op binder／loopback更正不倒填歷史；無限 TCP 堵塞不在本票 | 十指／第十一指拒絕、CANCEL／關開、筆壓／hover／UP；latency 另走獨立比較 |
| [PLY-007](../spec/playback-improvement-20261030/07-rtcp-report-accuracy.md) | 離線 RTCP 統計已接受 | 單 pending SR、endpoint／source 非原子等已揭露限制保留；不新增重排 | 真協商 port、RR 收送與來源反應；RR 正確不當作 ABR／GOP／速度收益 |
| [PLY-008](../spec/playback-improvement-20261030/08-rtp-loss-recovery.md) | 前提未滿足；007 到達統計可沿用 | 缺真 loss／亂序因果及 frozen packet／bytes 包絡；loss-only 不啟動重排等待 | 先分辨 loss-only 與亂序、校準包絡，再核參考鏈恢復與 IDR 節流 |
| [PLY-009](../spec/playback-improvement-20261030/09-format-capability-contract.md) | 前提未滿足；真缺口仍 open | 缺實際 decoder↔廣告模式對照、格式世代／退回資格；改成 none 的範圍縮減未批准 | 合法 AVC 格式切換、新尺寸／placement／UIBC／接觸結束與品質，不只看 RTSP 200 |
| [PLY-010](../spec/playback-improvement-20261030/10-hevc-feasibility.md) | 既有 Conditional-go／互通不確定結論 | OS build、HEVC decoder／size-rate／吞吐、原生路徑未知；不是 HEVC 功能交付 | 最多一個另授權的已知 HEVC 樣本硬解提案；PID／AVC offer 不能證實或否定 HEVC 互通 |
| [PLY-011](../spec/playback-improvement-20261030/11-gpu-color-feasibility.md) | 特定永久 ImageReader 候選 No-go | 缺不改呈現策略的動態 owner／次幀 fallback；保色度與實際成本未知 | 只限未來另案的隔離接縫／靜態向量／CPU 參考，不宣稱平台全面不支援或畫質成功 |
| [PLY-012](../spec/playback-improvement-20261030/12-infrastructure-feasibility.md) | 前提未滿足 | 缺可歸屬鏈路限制與已提供、已授權 LAN 資訊；不能硬判 N/A／No-go | 前提成立後才核發現／7250／認證／憑證／同意／RTSP 綁定，不掃無關 LAN 或開未認證 listener |
| [PLY-013](../spec/playback-improvement-20261030/13-avc-parameter-set-lifetime.md) | 繼承參數集與 R1 已批准成果 | 真來源封裝、硬解與品質未知；原 native01 當次 unsupported 保留，不重試 | 僅新授權及新適用條件後另議 native 驗收，不重開未變 R1 |
| [PLY-014](../spec/playback-improvement-20261030/14-rtsp-transaction-ownership.md) | 前提未滿足；所有權／PAUSE 缺陷仍 open | 缺 decisive WFD trigger duplicate／excess／未送工作 expiry／cancel 合法政策；一個 URL 404 不證明規範無處可得 | 政策、離線實作及 wire 回歸完成後，才驗交錯控制／late reply／TEARDOWN 互通 |
| [PLY-015](../spec/playback-improvement-20261030/15-control-dispatch-fairness.md) | 前提未滿足 | 014 尚未整合；真 Binder／LocalSocket request 的有界退出與晚到隔離未界定；outer timeout 不是終止 | 真 helper 不回／部分回覆／取消／重連、單 writer 與控制互通；不把 READ_TIMEOUT 當硬期限 |
| [PLY-016](../spec/playback-improvement-20261030/16-audio-output-lifecycle.md) | 離線 audio owner 已接受，不含017 | 120ms 為 no-progress／觀察政策，不是 queue age 或 native deadline；unknown cleanup 可永久 quarantine | 真 AudioTrack 停止／close／快速重啟、舊音／爆音／缺段；fake 可解除不代表 native 可解除 |
| [PLY-017](../spec/playback-improvement-20261030/17-audio-age-clock-diagnosis.md) | 音訊診斷離線分支FINAL3／3已接受；原票in-progress | 103／2真值RED→相同103 GREEN；confirmed reset不受route／timebase主要reason遮蔽，rate恢復不恢復未知backlog。Android Adapter不發布reset=true，typed-port replay不是native故障證據；缺marker／clock只使依賴欄位N/A，真實診斷仍blocked | 另授權後才驗45秒同環境診斷、來源／版本／output身分、硬體timestamp／route／聲學與A/V marker／10分鐘漂移；無證據不調速或重採樣 |
| [PLY-018](../spec/playback-improvement-20261030/18-cursor-resource-lifecycle.md) | 離線游標資源／世代／RG-01 已接受 | PNG／heap／硬退休與來源互通未知；本地 cap 不是協定上限，250ms 觀察可 quarantine | 真 PNG／渲染／封包／FD／清理；沒有硬體游標流量時只該項 N/A，不假定來源一定採用 |
| [PLY-019](../spec/playback-improvement-20261030/19-cursor-position-cost.md) | 前提未滿足 | 缺真位置流量、layout／main self-time 與合格 A；018 通過不補成本證據 | 先證成本，再核逐位置／四縮放／hotspot／crop／epoch 等值與獨立成本比較，不節流採樣 |
| [PLY-020](../spec/playback-improvement-20261030/20-snapshot-projection-cache.md) | 前提未滿足 | 缺空／500 history 同輸入 allocation／main self-time／observer 成本與合格 A | 有成本才凍結 cache 指標／失效矩陣；清除歷程／輸入資格／epoch 即時性與資料保全 |
| [PLY-021](../spec/playback-improvement-20261030/21-log-only-effects.md) | 離線 exact log-only／真保存重載已接受 | 13→1 是方法呼叫數，不是 disk／速度量測；雙 scopes 重載不是程序重啟或 concurrency 證明 | native 顯示／錯誤／重連；成本收益另單修補比較，不改原 AC |
| [PLY-022](../spec/playback-improvement-20261030/22-debug-overlay-layout.md) | 前提未滿足；same-geometry 缺口仍 open | 缺真公開 View 行為 RED runtime；不新增框架／Unsafe／stubs 假造 | 真 measure/layout 後同結構換值、文字可見更新；幾何／可及性／遮擋／500ms 回歸 |
| [PLY-023](../spec/playback-improvement-20261030/23-p2p-socket-binding.md) | 離線 LOCAL／五通道 owner／APP-01 已接受 | 公開 Network 分支未准入；LOCAL success 不等於 kernel route／native FD；舊 budget SHA 觀察缺口不回填 | 只觀察另授權既有連線的 Network／五通道／FD／路由／跨端收送，不新建 AP、scan 或假 Network |
| [PLY-024](../spec/playback-improvement-20261030/24-platform-hints-feasibility.md) | 前提未滿足 | 缺 runnable 等待、同負載熱序列、來源／解碼／實際呈現 cadence 歸屬；API／權限適用未知 | 前提成立才決策；總計最多一個另授權單 knob 計畫，包含冷卻／停止／至少10分鐘熱功耗品質 |

## 可追溯入口

- [共同驗收](../spec/playback-improvement-20261030/acceptance.md)與[首輪決策](../spec/playback-improvement-20261030/kickoff-decisions.md)：原品質、准入及量測準則不因本表縮減。
- 已接受的公開離線報告：[003](ply-003-vendor-neutral-20261107.md)、[006](ply-006-uibc-batching-20261108.md)、[007](ply-007-rtcp-report-20261108.md)、[016／018](ply-016-018-resources-20261108.md)、[017](ply-017-audio-diagnostics-20261108.md)、[021／023](ply-021-023-app-contracts-20261108.md)。
- [原24票審計](../../.slim/deepwork/offline-ply-20261107-361502a0/deferred-ticket-audit.md)與同名 JSON 保持歷史，不把原017 gap 倒填成當時已完成。
- [FINAL1／3退稿](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate.md)、[FINAL2／3退稿](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate-rereview02.md)、[FINAL3／3 OFFLINE APPROVE](../../.slim/deepwork/offline-ply-20261107-361502a0/final-gate-rereview03.md)各自綁定其候選；最新為[integration04驗證／53份XML索引](../../.slim/deepwork/offline-ply-20261107-361502a0/integration04-verification.json)。manifest SHA `9986637600BDCCC5E92CD04DE75BF51D0C7BEFAC8C5216BA690C2CD7B521026B`、log SHA `FB149735BB185CADF1CA72765692CEC32E5E2181C53FA0644430F0CFE5446280`，詳見[差異／命令／證據索引](ply-offline-diff-evidence-20261108.md)。內部`.slim/deepwork/`原物未追蹤，單獨匯出Markdown不攜帶raw evidence。

本次只對帳文件，未改production／test或原AC；FINAL3／3不等於原24票閉單或goal關閉。Parent仍負責最終文件、原準則與繼承保全審計；native品質／完整輸入／持續60fps／hard deadline／效能未驗，qualified A＝0。
