PLY-014 完整有界 trigger 政策仍 blocked：RFC 可證交易／狀態契約；官方 WFD v2.1 連結 404，未能證成重疊 trigger 的拒絕、到期與取消規則。

# PLY-014 transaction-policy primary-source audit

## Scope and provenance
- Date: 2026-11-07. Research only; no product/test edits, builds, tests, Git commands, goals or extra agents.
- No device, source-process, hardware, Windows UI, ADB, service or LAN probes. Public standards/documentation HTTPS retrieval only.
- Sole authored artifact: this file. No PDF/dependency installation or download persisted by this research.
- Read current router `.slim/deepwork/ses_e92a6c615ffeYyjUJuu18lu7hO.md`, current offline `progress.md`, original PLY-014 and PLY-015, and `eligibility-protocol.md` sections 014/015.
- Read relevant `RtspSinkSession.kt` paths. Existing implementation, ticket decisions and comments are house contracts, not normative WFD evidence.
- Parent retains implementation/integration ownership. This audit does not approve implementation, close either ticket or claim Windows interoperability.

## Primary sources and accessibility
| ID | Source | Retrieval / actual coverage |
|---|---|---|
| R | [RFC 2326](https://www.rfc-editor.org/rfc/rfc2326.html) | Official full text retrieved; examined §§1.1, 7.1.1, 9, 10.5-10.9, 11.3.5-11.3.6, 12.17, 12.37, 16, Appendix A. |
| M1 | [MS-WFDPE §1.2.1 Normative References](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/35e762cd-6f97-490e-a32a-c26c972703e0) | References RFC2326 and WF-DTS2.1, Wi-Fi Alliance, July 2017; provides official WFD URL. |
| M2 | [MS-WFDPE §1.4 Relationship](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/2b3d3ed3-bcec-49c2-b171-a50045acabc6) | Says MS-WFDPE extends WF-DTS2.1; it is not a replacement for the base specification. |
| M3 | [MS-WFDPE §2.2.1.2 microsoft_teardown_reason](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/52e72ced-d0c1-459d-8048-32623e0755b7) | Diagnostics body for M8, referencing WF-DTS2.1 §6.4.8; no deferred-trigger cancellation/overflow rule. |
| M4 | [MS-WFDPE §3 Structure Examples](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/859c6386-96d4-41ef-bf34-cf60c3f9458f) | Capability/extension examples and diagnostic TEARDOWN; no `wfd_trigger_method` overlap or response-before-trigger timing rule found in extracted page. Examples are not a base-WFD normative substitute. |
| M5 | [MS-WFDPE §2.6.1 Device Capabilities](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/74830899-18c8-4324-b8a3-b56dba1ca6fb) | Extends WF-DTS2.1 §6.1 with `wfd_idr_request_capability`; does not establish trigger admission semantics. |
| W | [Official WF-DTS2.1 URL](https://www.wi-fi.org/file/wi-fi-display-technical-specification-v21) | M1/M5 fwlink `https://go.microsoft.com/fwlink/?linkid=869602` returned 302 to this URL; direct fetch returned HTTP 404. Base text NOT read. No claim that it is member-gated or unavailable everywhere. |
- [MS-WFDPE publication index](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/9ac9b0a4-0a94-483d-a8bf-cd7bfea99be0) exposes revision 10.0, 2026-08-10. Index description still mentions v1.1; M1/M2 explicitly identify v2.1. Neither proves its contents.
- Index PDF link redirected to `https://winprotocoldoc.z19.web.core.windows.net/MS-WFDPE/%5bMS-WFDPE%5d.pdf`; HTTP 200 binary obtained, not saved or text-read. Conclusions rely on the HTML/Markdown sections above, not that PDF.
- Discovery bounded to three DuckDuckGo queries plus official links/TOC. No unofficial WFD mirror used; search snippets are not protocol evidence. Stop at the precise missing base-WFD text, not an endless search.

## 1. What is normative, and what is not yet established?
| Subject | Verified requirement | Boundary |
|---|---|---|
| Acknowledgement | R §9.2: requests are acknowledged except multicast. §12.17: CSeq MUST appear in requests/responses; corresponding response has the same number. | Does not define WFD trigger execution deadlines or cancellation. |
| Distinct requests | R §9.2: increment CSeq by one per distinct transmitted request. Reliable transport: requests MUST NOT be retransmitted by RTSP. | Same-method requests with distinct CSeq are not automatically retransmissions. Never share one outstanding owner merely because numbers/directions coincide. |
| Pipelining | R §9.1: client MAY pipeline; server MUST respond in received-request order. | RFC does NOT require one outgoing transaction maximum. That is the ticket's simpler local owner design. This response-order rule is not proof that a reverse-direction triggered request must follow its SET_PARAMETER response. |
| Trigger response first | Original PLY-014 and current `handle` put incoming response before outgoing trigger request. | Preserve as house behavior. WFD normative MUST, exact required status, and timing remain unverified without W. RFC alone has no `wfd_trigger_method` definition. |
| Acceptance | R §7.1.1: 2xx means action successfully received, understood and accepted. | A 200 response is not a documented permission to forget accepted follow-up work. No second final response to that already-answered CSeq is established as cancellation. |
| Repeated parameter | R §10.9: server MUST allow a parameter to be set repeatedly to the same value; MAY disallow changing values. Multiple parameters: act only if all can be set successfully. | This does not specify whether repeated WFD command-valued triggers require separate outgoing methods, are idempotent, or can coalesce. Do not use it to reject all duplicates or erase acknowledged commands. |
| Session | R §12.37: after receiving Session identifier, client MUST return it for requests related to that session. §11.3.5/§12.37: 454 concerns missing/invalid/expired session. | Session inactivity timeout, default 60s in R, is not an exchange deadline or deferred-work lifetime. Preserve existing session/header contracts; incoming response-header specifics need WFD coverage. |
| PLAY | R §10.5: MUST NOT issue PLAY before outstanding SETUP requests are acknowledged successful. Server queues actual PLAY requests for ordered execution. | That server-side media-range queue is not the sink's WFD trigger queue. Do not transfer its semantics blindly. |
| State commit | R Appendix A.1: client generally changes state on replies; next-state table applies after 2xx; 4xx leaves state unchanged. | Matching unexpired 2xx commit and existing ERROR/M15 exceptions are ticket/house policy consistent with reply ownership, not a full RFC error-handling equivalence. |
| State validity | R Appendix A.1: unlisted state-changing requests MUST NOT be issued. Ready permits PLAY, not PAUSE; Playing permits PAUSE and PLAY. | A FIFO containing PAUSE then PAUSE can become invalid after the first succeeds. WFD may further constrain behavior; no proof it relaxes this. |
| TEARDOWN | R §10.7: stops delivery, frees resources; presentation TEARDOWN invalidates session identifier. Appendix A.1 lists TEARDOWN in Init/Ready/Playing. | This is a real session-ending method, not proof of WFD trigger supersession, wire preemption or local queue-overflow policy. |

## 2. Finite FIFO: mechanically feasible, not yet a complete lawful policy
- A finite accepted backlog can be serviced serially after matching responses, without overwriting the single outgoing owner. Reserve capacity before sending acceptance; allocate outgoing CSeq/deadline only at dispatch. These are design choices, not WFD requirements proved here.
- Required preconditions: each dispatch is legal in the then-committed state, caller writes are serialized, pump continues servicing completions/deadlines, and every accepted item either completes or has a justified explicit terminal outcome.
- Under arbitrary arrival rate, finite capacity plus serial service cannot guarantee unconditional acceptance. A complete policy needs a documented admission failure/termination route; FIFO alone does not supply one.
- Do not merge duplicates, cancel opposite commands, replace with latest intent, or prioritize TEARDOWN by deleting acknowledged predecessors without a documented semantic rule.
- Preserve accepted order as a candidate local discipline; it cannot authorize an otherwise illegal method. Recheck at dispatch, but the outcome when no longer legal is precisely one unresolved WFD question, not permission to silently discard.

| Case | Documented route actually available | What remains blocked |
|---|---|---|
| Duplicate trigger | R §10.9 allows repeated same-value SET_PARAMETER. R Appendix A restricts subsequent outgoing method by state. | No WFD proof for one response/one outgoing mapping versus idempotent completion/coalescing; unconditional duplicate-PAUSE FIFO is unsafe. |
| Opposite PLAY/PAUSE | R Appendix A permits actual methods according to committed state, with reply-driven transitions. | No permission to acknowledge both then cancel earlier intent. Non-2xx of predecessor can change what remains legal; queue policy must account for that. |
| Queue full before 200 | R has real error statuses, but no WFD resource-admission mapping established here. | Do not invent `busy`, or map capacity to 455/503 by intuition. Do not send 200 then drop. |
| Deferred waiting expires after 200 | No retrieved WFD cancellation or queue-expiry clause. | Cannot send a retroactive 455/503, reuse incoming CSeq for another final reply, or treat unsent work as an expired sent exchange. |
| Sent request expires | Existing code has 5,000ms -> ERROR and ignores late matching response. Comment cites WFD v2.1 §6.5. | Preserve house regression, but the citation's exact duration/start/termination obligations were NOT independently verified. Does not legalize deferred expiry. |
| TEARDOWN received as trigger | R defines actual TEARDOWN termination; M3 defines optional negotiated diagnostics carried with M8. | No proof trigger may preempt current owner, suppress earlier accepted controls, or complete merely by returning 200 to SET_PARAMETER. |
| Actual successful presentation TEARDOWN | R §10.7 invalidates session. Do not issue queued old-session controls afterward; record explicit terminal cancellation locally. | Whether accepting TEARDOWN authorizes canceling earlier WFD trigger obligations is still unverified; local cancellation records alone do not prove wire compliance. |

### Status and termination guardrails
- 455 is real (R §11.3.6): request cannot be processed in current state; response SHOULD include Allow. A busy outgoing slot is not automatically the requested method's invalid RTSP state.
- 503 is real (R §7.1.1 status table, all methods); its existence is not evidence for WFD SET_PARAMETER queue-overflow rejection. This audit establishes no such mapping.
- 454 is not a queue-full code. 451/unknown-parameter responses cannot honestly describe a supported trigger merely lacking capacity.
- R §10.7 provides genuine orderly termination through TEARDOWN. Under this house single-owner invariant it cannot be injected while another outgoing request owns the slot; the handling of that interval still needs WFD timing/failure rules.
- Closing TCP alone is not RFC session termination: R §1.1 explicitly separates RTSP session lifetime from transport connections. No generic close-and-call-it-completed shortcut.
- R §16 permits server disconnection for local-security-policy violations. Ordinary valid overlap/resource pressure is not evidence of an attack; do not recast it as one to manufacture a termination route.
- M3's `MF_E_NET_TIMEOUT` means waiting for keep-alive or RTP data, not deferred-trigger expiry. A negotiated custom teardown diagnostic is not a new RTSP status or permission to cancel commands. Do not advertise diagnostics or add HRESULT machinery for this ticket.

## 3. Limits, waiting clocks and the smallest justified next policy
| Quantity | Classification / clock origin |
|---|---|
| One outgoing owner | Local ticket constraint, not an RFC maximum. Covers OPTIONS, SETUP->PLAY->IDR, M15, latency and trigger methods; all writer callers matter. |
| Deferred capacity | Local memory/work budget. No normative count found; do not select `1`, `8` or another constant and call it WFD. |
| Deferred order | Candidate local FIFO; no proved WFD duplicate/opposite/supersession rule. |
| Sent-exchange 5s | Existing local constant. `request()` actually records `clockMs()` when constructing the request string, before caller writes. Retain baseline semantics unless explicitly reviewed; do not quietly move or extend it. |
| Deferred waiting deadline | Separate proposed local budget. If adopted, record origin at accepted/enqueued incoming trigger, no later than 200 emission, not when it finally dispatches. This origin is a design choice; unknown WFD trigger timing may start earlier. No numeric lifetime justified by retrieved sources. |
| Sent deadline after dispatch | Applies to that outgoing exchange; enqueueing, unrelated incoming traffic, duplicate responses and subsequent admissions must not refresh another owner's clock. A wait budget does not replace this clock. |
| End-to-end trigger limit | Unknown without W. Serial waiting plus 5s sent exchange can exceed any WFD response-to-follow-up requirement. Do not claim a fresh 5s after arbitrary waiting is compliant. |
| Pump and owner budgets | PLY-015 dependencies: existing 50ms read timeout and 500ms owner polling are house values, not measured latency bounds or normative queue limits. Blocking owner work can defeat FIFO/deadline progress. |
- Smallest defensible recommendation now: keep full bounded-conflict implementation blocked; preserve the one-owner/reply-commit target, collect behavior RED evidence, and obtain the missing authoritative clauses before freezing capacity/expiry/failure handling.
- Conditional design only: finite FIFO, no coalescing, reserve-before-accept, one dispatch at a time, independent admission/send timestamps, visible terminal outcomes. Adopt only if WFD permits the wait and supplies a usable full/expiry/invalid-after-predecessor/TEARDOWN route. This is NOT an approved complete policy or a selected resource budget.
- Do not add a queue, timeout, custom error, diagnostic feature or second writer merely to make the current fixture green. Backpressure by withholding the trigger response is also not approved without WFD response deadlines.

## Precise blocker and bounded handoff
1. Obtain an authorized official WF-DTS2.1 text covering `wfd_trigger_method`, corresponding PLAY/PAUSE/TEARDOWN exchanges, response-before-follow-up ordering/status/Session requirements, overlap/repetition/state exceptions, and §6.5 timing/failure termination. M3 identifies TEARDOWN §6.4.8; other section numbers are deliberately not guessed.
2. Confirm whether accepted-but-unsent triggers have a mandated follow-up interval and whether abnormal termination/rejection applies to overflow or invalid-after-predecessor work. If the text is silent, record that explicitly and obtain protocol-policy approval; do not substitute an inaccessible citation or assumed Windows behavior.
3. Parent may independently add offline behavior-RED tests using actual `handle`/wire/clock seams: IDR or M15 outstanding then PAUSE/PLAY; verify old reply still owns completion and original expiry; PAUSE stays committed PLAYING until its own matching 2xx. This audit did not run them.
4. Also prepare old/unmatched/duplicate/late reply, same numeric opposite-direction CSeq, Session preservation, ordered response-before-request, and post-termination/new-session isolation cases. Mark house-policy assertions as such. Do not encode arbitrary capacity/expiry/status expectations as normative tests.
5. PLY-015 may document finite inbound starvation and actual blocking owner seams, but its product integration still depends on PLY-014 policy. No fake owner or idle read timeout proves bounded real owner work.

未檢查：實機／Windows 互通、任何 build 或測試；未修改產品、測試及其他研究檔。
下一步：parent 取得上述 WFD 原文或記錄規範缺口，先保留完整政策 blocked，再執行不依賴該政策的 behavior-RED。

## 2026-11-21: Official download follow-up

**Verdict: Bounded trigger implementation remains blocked. Policy-independent offline wire RED only.**

The Wi-Fi Alliance [Specifications catalog](https://www.wi-fi.org/specifications) links to the [Miracast Specification](https://www.wi-fi.org/file/miracast-specification). The catalog states that signed-in members bypass the contact form. The successor URL returned HTTP 200 for a web page, not an authenticated copy of WF-DTS2.1. No login, form submission, or agreement on the user's behalf was attempted.

The base clauses are unavailable, not known to be silent. The former URL had no archive snapshot in the bounded lookup. No third-party copy was used as authority. The existing RFC and Microsoft findings stand; none settles deferred, duplicate, excess, or expired WFD triggers. An offline fixture can isolate premature PAUSE commitment and loss of the original transaction deadline without choosing a capacity, rejection status, or cancellation policy.
