# PLY-007：RTCP 接收報告離線交付

日期：2026-11-08。離線協定實作、回歸、debug build 與獨立審查通過；實機目的地／互通及效能未驗收，原工單未結案。

## 實際變更

- `RtcpReporter.kt`／同檔 `RtcpChannel`：原始 RTP 到達使用同一單調奈秒時鐘，換成 MPEG-TS 的 90 kHz 後依 RFC 3550 計算 jitter；保留 32-bit timestamp 模差與既有 16-bit sequence half-range 延伸。
- 重複／晚到計入 reception；累積 loss 使用有號 24-bit 飽和，非正 interval loss 的 fraction 為 0。SSRC 0 是有效來源，不是未初始化值。
- SR 的 NTP middle bits 與實際 arrival 決定 LSR／DLSR，clock 0／LSR 0 仍有效。最後一份非當前 SR 可暫存，在 matching RTP source 初始化／切換時採用；無 SR 仍可送 RR，兩欄為 0。
- RTP 長度／版本／CSRC／extension／padding，以及整份 RTCP compound framing／SR-RR minimum lengths，均先驗證再提交；錯誤尾段不會讓有效 SR prefix 部分生效。
- socket send 不持統計鎖；single-inflight admission 不等待另一筆 send。成功後只提交同 source epoch 的 captured counters；失敗不消耗 interval／pacing。
- `SinkConnectionController.kt` 僅兩個 hunk：receive 後立即捕捉 reporter clock，並在 logging／demux 之前傳給 RTCP。原 TraceBridge／demux 的 `System.nanoTime()` 時基與 payload 路徑未改。

## 需求與證據對照

| 原 AC | 離線可證內容／剩餘界線 |
|---|---|
| 1 jitter | 實際 RR bytes 的 562、1089、281 等固定向量、均勻 0、32-bit wrap、clock-offset invariance 與 unsigned saturation。 |
| 2 loss | 序號 wrap、late／duplicate、SSRC 含 0 reset、signed-24 saturation、fraction 85／0。 |
| 3 AU 保存 | reporter 沒有 AU 出口；controller 仍只有既有一次 demux 呼叫。沒有修復或宣稱消除 demux 的重複 payload，留給 008。 |
| 4 SR／目的埠 | 公開 SR→RR 驗證 NTP middle、clock 0、SR 早於 RTP／來源切換、DLSR 98304、無 SR、非法 port 不送；實機送往協商埠仍未知。 |
| 5 無效輸入 | malformed RTP 與 compound prefix/tail、count／padding／boundary 的原子拒絕；channel 保留 captured arrival，而非延後 handoff 時鐘。 |
| 6 效能界線 | 不改 ABR／GOP／最大位元率／IDR／重排；沒有來源位元率、端到端延遲或播放收益宣稱。 |
| 7 交付 | raw RED／GREEN、Parent XML／build／hash、兩輪獨立審查與失敗歷史保留；本輪未提交或 push，原因如下。 |

原始碼 `4D1DA1…` 有 **4 項真斷言 RED**。被拒的 `B7D595…` 候選另有 **6 項 RED**，修正 pre-RTP SR 與 send-lock 缺口；其後 `C1B5D663…` 仍在來源切換前收到 matching SR 的 **2 項 RED**。三段均保留原碼／測試 hash、完整 XML、log／exit；getter 編譯衝突與未完成 timeout 不算 RED。

最終 `RtcpReporterTest` **28／28 GREEN**；Parent 實跑 `:app:testDebugUnitTest :app:assembleDebug`，解析 **45 suites／486 tests，零 failures／errors／skipped，exit 0**。Oracle 初審 1／3 與限定重審 2／3 均有獨立 artifact；最終 E617 input 已通過，未重開不變的 003／R1。

## 身分與原始產物

- Reporter SHA256：`e61726ff44a1296932b71b8adf53a7b3a498640e95442bb7192f3d699fca6b2e`。
- Controller SHA256：`d8fb2e4eeda71dbe9e1500cd061ca49664dce42e3c0222d8998ce556d7dbadc8`；除兩處 clock handoff，繼承 bytes／CRLF 不變。
- Test SHA256：`117158df4d6781abcbc84702aa742a6bfac50587ee8cdd6dc5c12032550e296b`。
- 離線 APK SHA256：`c27f30ea1ca739189cb4176c6527e34250f3fca3a44a7da3248421228b224da0`；未安裝。
- Proof root：`.slim/deepwork/offline-ply-20261107-361502a0/`。最終依據是 `ply007-parent-r2-verification.json`、`ply007-parent-r2-full-test-build.log`、`protocol-gate-r2.md`；C1 的 484 tests／initial gate 是歷史，不取代本次新 input。
- 003 selector、其兩項測試、H264SurfaceDecoder、AvcParameterStore、AvcCodecInput 六個 frozen hashes 均不變。Controller 有繼承修改，未將整檔納入本輪 commit；精確 before／delta／hash 已保存。

## 已知限制

- 只保留最後一份 noncurrent SR；不是多 participant history、完整 restart／probation 或通用 RFC session 管理。RTCP 驗證也不是完整 SDES／BYE／CNAME compliance 認證。
- **peer/source snapshot 非原子，既有 endpoint／start-stop 生命週期限制仍在。** 端點切換時存在送往舊 peer 的靜態 interleaving；原碼已有相同反例，本次未修復或承諾 migration 正確，亦未觀察實際網路故障。
- 既有 inline UDP send 仍可能等待；本次只移除跨執行緒共用統計鎖造成的新增耦合，不宣稱整條 RTP 路徑無阻塞。
- 未操作參考機、來源或權限對話；音訊、一般觸控／S Pen、畫質、持續 60Hz、來源 ABR 與實機 RR 路由均未測。合格 A 仍為 0，沒有原票實機或效能 PASS。

主來源：[RFC 3550 §6.4.1／A.8](https://www.rfc-editor.org/rfc/rfc3550.txt)、[RFC 2250 §2](https://www.rfc-editor.org/rfc/rfc2250.txt)。Parent 與獨立 reviewer 均定位官方原文；不以不完整 HTML 抽取／目錄命中當作規範內容。
