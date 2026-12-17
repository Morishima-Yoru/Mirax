# Mirax 0.1.0 playback: implementation and evidence

> 0.0.13 integration note (2026-12-17): this document started as the research/evidence ledger on `ply/0.1.0-playback`; the commits and receipts below remain the historical source record. The work was integrated into `release/0.0.13` from `origin/main` (`24f17a2`, 0.0.12): A-H merged with authorship preserved in `2dd4a5f` (parents `24f17a2`, `a1cc87e`) and reconciled in `c1617c0`; the unfinished I slice was wired in `68fe4b4` (per-PLAY `PresentationClock` bound to decoder, `Sample.pts90kHz`, `submitAudioSample(sessionId, source, clock)`, `setMuted(session.audioMuted)`, `WfdRtpReader` `PlayoutDepthPacer`, RTSP mute parsing/test); Phase 4 dual-review blockers were fixed in `a969940`; post-merge UIBC endpoint authorization/in-flight reuse, diagnostics synchronization and the synthetic Tier 1 24 Hz fixture were fixed in `a054baa`. On `a054baa`, offline `:app:testDebugUnitTest` passed 1815 tests / 0 failures / 0 errors / 0 skipped (`E/playback-013/T1-jvm-full-4.txt`), clean debug/androidTest/helper builds matched, and Tier 1 synthetic loopback + LPCM audio passed 3/3 on HA1CSQTM (Android 14) and FILFVGGQGAF6WSSW (Android 15) with clean installs, SHA MATCH, logcat capture and idle cleanup (`E/playback-013/device/SUMMARY.md`). Windows Tier 2 could not start because a pre-existing hung `SystemSettings.exe` occupied the interactive session and the retained harness guard forbids terminating it; real-host projection remains UNKNOWN. Visual Vsync/tearing, black-screen/display continuity, runtime mode switches, real-source latency/bitrate adaptation, controller-level audio mute on device and hardware render/presentation callbacks also remain UNKNOWN (HA1 OMX did not fire the render callback). Known limits below still apply. Final `0.0.13` build at `97f982d` (tree `4f134c55591b0a198d6ee3c75d7301e6d93a2d49`): release APK `40138d5f903080401df98fe9ed709666965f7fa1e4c3512a140236d1746f3531` (versionCode 13, versionName 0.0.13, no debuggable), debug APK `875f1578843030df548514a72b4b1671feb2e653c7e59408bd2b48f03609bfb9`, full `:app:testDebugUnitTest` 1815 tests / 0F/0E/0S (`E/playback-013/T1-jvm-full-5.txt`), and final Tier 1 PASS 3/3 on both devices (`HA1CSQTM-20261217T051211Z`, `FILFVGGQGAF6WSSW-20261217T051456Z`, SHA MATCH, idle cleanup).

The [playback map](https://github.com/Morishima-Yoru/Mirax/issues/146#issuecomment-7754958841) closed on a specification. It does not certify playback, interoperability or a release.

- Feature branch: `ply/0.1.0-playback`. Review base: `7027573602374ecba57bf864dd0b1e2647585e2e` (`origin/refactor/0.1.0-shape`, 0.1.0/12). Release integration: `release/0.0.13` (see the 0.0.13 integration note above).
- Behavior reference: `ply/wave3-121-125` at `ca1e764633bc04dba35d372674011c4e5ceb56a6` (0.0.6/10), not the release tag. The branch is not an ancestor of the feature work.
- Keep the 0.1.0 session facade, owner revision and guarded END, `:wfd-helper`, history, projection controllers, gesture protection, Microsoft mode selection and EDID checks. This work is separate from the [shape refactor](https://github.com/Morishima-Yoru/Mirax/issues/89) and [release checks](https://github.com/Morishima-Yoru/Mirax/issues/96).

## Behavior crosswalk

The PLY numbers refer to the source revision's `docs/spec/playback-improvement-20261030/README.md`. The table describes required behavior, not implementation status. Each decision links to the authoritative examples and limits.

| Source behavior | Decision | Observable boundary |
|---|---|---|
| PLY-007, Wave 3 [bitrate](https://github.com/Morishima-Yoru/Mirax/issues/119) | [RTP and reports](https://github.com/Morishima-Yoru/Mirax/issues/149#issuecomment-7754698442) | Raw arrivals determine RR bytes. Only a successful same-source send advances the interval. A request cap is not source throughput. |
| PLY-014/015/021/023, retained owner deadlines, [resilient control](https://github.com/Morishima-Yoru/Mirax/issues/105) | [Active connection and RTSP](https://github.com/Morishima-Yoru/Mirax/issues/148#issuecomment-7754487962) | One pump and transaction slot, genuine terminal evidence, bind before PLAY admission. History can outlive media permission. |
| PLY-002/009, [mode and bitrate offer](https://github.com/Morishima-Yoru/Mirax/issues/102), Long-improve admission | [AVC mode changes](https://github.com/Morishima-Yoru/Mirax/issues/150#issuecomment-7754734978) | Frozen wire offer, explicit preference with legal fallbacks, WFD2 AVC, no invented selection. High-refresh startup is distinct from a runtime switch. |
| PLY-004/008, [marker](https://github.com/Morishima-Yoru/Mirax/issues/118), [reorder](https://github.com/Morishima-Yoru/Mirax/issues/120), [playout depth](https://github.com/Morishima-Yoru/Mirax/issues/124) | [RTP and reports](https://github.com/Morishima-Yoru/Mirax/issues/149#issuecomment-7754698442) | Bounded reorder and idle expiry, complete PES once, original PTS, common bounded depth. M alone cannot prove a zero-length PES ended. |
| PLY-003/013, [independent drain](https://github.com/Morishima-Yoru/Mirax/issues/80), [latency roles](https://github.com/Morishima-Yoru/Mirax/issues/117) | [AVC output](https://github.com/Morishima-Yoru/Mirax/issues/151#issuecomment-7754739508) and [role policy](https://github.com/Morishima-Yoru/Mirax/issues/149#issuecomment-7754698442) | Select by hardware capability, preserve picture-bound configuration, bound the backlog and keep input independent of output wait. |
| [Runtime mode](https://github.com/Morishima-Yoru/Mirax/issues/121), [recovery](https://github.com/Morishima-Yoru/Mirax/issues/123), [Vsync](https://github.com/Morishima-Yoru/Mirax/issues/125) | [Picture evidence](https://github.com/Morishima-Yoru/Mirax/issues/150#issuecomment-7754734978) and [presentation](https://github.com/Morishima-Yoru/Mirax/issues/151#issuecomment-7754739508) | Referenced PPS/SPS and verified timing drive changes. Distinguish codec progress, release and the matching presentation callback. |
| PLY-006/018/019/022, [cursor, power and placement](https://github.com/Morishima-Yoru/Mirax/issues/107), [HIDC](https://github.com/Morishima-Yoru/Mirax/issues/108) | [Product precedence](https://github.com/Morishima-Yoru/Mirax/issues/147#issuecomment-7754451513) and [input ownership](https://github.com/Morishima-Yoru/Mirax/issues/153#issuecomment-7754924979) | Center native pixels. Apply the measured crop before forwarding input. Keep local controls first, immediate trash disconnect and panel confirmation. Retire old writers and cursor callbacks. |
| PLY-016/017, [audio lifecycle](https://github.com/Morishima-Yoru/Mirax/issues/106), [shared clock](https://github.com/Morishima-Yoru/Mirax/issues/122) | [A/V pairing and expiry](https://github.com/Morishima-Yoru/Mirax/issues/152#issuecomment-7754947221) | Map only accepted PCM and eligible video callbacks. Consume a bounded correction once or invalidate it before use. No invented media timestamps. |

### Existing routes retained at `95c2ff8`

Paths in these tables are relative to `app/src/{main,test}/java/me/trinitrix/mirax/`. These rows distinguish unchanged contracts from new TDD cases. Test locations identify the covered boundary, not a result for the platform code.

| Behavior | Production caller and implementation | Existing JVM checks and limit |
|---|---|---|
| Bounded observation and guarded END (Long-improve `202737e`, PLY-015/023) | `wfd/SinkConnectionController.kt:208-213,805-822,1242,1329`, `wfd/SinkDeadlineGroupReader.kt:14-67,81-111`, `wfd/WfdOwnerBridge.kt:270-279`, `wfd/OwnerGroupSnapshot.kt:84-94,121-160,174-199`. The V2 route has a 1 s snapshot budget and one worker. Timeout does not free a blocked Binder slot. Dispatch rechecks the captured owner revision and sends the original epoch. | `wfd/SinkDeadlineGroupReaderTest.kt:13,51,87`, `wfd/OwnerGroupProtocolTest.kt:113,153,284`, `wfd/SinkGroupObservationTest.kt:52,124,476,570`. A queued removal is not proof that the group was removed. |
| Nonrecursive run history (PLY-021) | `wfd/SinkConnectionController.kt:118-129,1447,1457`, `SessionHost.kt:350-365` and `session/MiraxSession.kt:190-194`. Append/finish bypass the normal host commit. | `wfd/SinkEventArbiterTest.kt:143-179,768,800`, `session/MiraxSessionTest.kt:2034,2081`. In-memory histories do not establish persistence after process death. |
| Immediate trash drop and confirmed panel exit (#147 supersedes that part of #105) | `FloatingBallService.kt:173-189` calls `SessionHost.kt:470-475` only for a moved release over trash; `ui/projection/ProjectionControlPanelHost.kt:732-734` calls `SessionHost.kt:461-465`. Separate actions in `session/MiraxSession.kt:233-237,522-542`. | `session/MiraxSessionTest.kt:1629,1666-1680,1944-1968` checks Back, confirmation, end state and advertising. The floating-ball test dispatches a request first. The immediate drag route is a static check, not a simulated drag. |
| Opt-in Microsoft modes, EDID 1.3 and high-refresh startup (ADR 0008) | `session/MicrosoftVideoModes.kt:21-54`, `wfd/rtsp/WfdEdid.kt:46-49,106-110,175-190` via `wfd/rtsp/WfdCapabilityTable.kt:23-71`. | `wfd/rtsp/WfdProtocolTest.kt:25,47,86,109,128,150,192,227,272,294,330,341`. These are advertised bytes and selections, not decoder throughput. |

The source ledger separates retained behavior from measurements. PLY-001/005/010/011/012/020/024, the rejected parts of Long-improve #64-73 and UX #77-88, the reverted #101 and rejected #103/#104 experiments are not product patches. Neither test-only loss injection nor the HEVC work (#116/#129/#130) belongs in this branch. The crosswalk includes all nine Wave 3 issues (#117-125). Closing #121, #122 and #125 as superseded did not change their historical results.

## Implementation receipts

Production and JVM line references are relative to `app/src/{main,test}/java/me/trinitrix/mirax/` at the named commit. Each receipt under the local `Temp/opencode/mirax/` contains `input.txt`, `exit.txt`, `gradle.log` and the JUnit XML. The command prefix for every row is:

```sh
./gradlew --offline :app:testDebugUnitTest --no-daemon --max-workers=1 -Pkotlin.compiler.execution.strategy=in-process --stacktrace
```

### A. Receiver reports (`958d34b`)

`wfd/SinkConnectionController.kt:999-1017,1074-1078` checks optional RTCP admission and stamps the original receive event. `wfd/rtsp/RtcpReporter.kt:26-48,137-207,210-240,249-327,370-447` validates framing, tracks the active source and commits statistics after a successful send. Network binding and retirement of the platform socket are static checks only.

For each row append `--tests me.trinitrix.mirax.wfd.rtsp.RtcpReporterTest.<method>`. Each `ply010-` receipt suffix identifies a separate run. RED: exit 1, one assertion failure. GREEN: exit 0, one pass. No skips or errors. The joined class filter `--tests me.trinitrix.mirax.wfd.rtsp.RtcpReporterTest` passed 10/10, exit 0, in `ply010-a-joined-JwRnYW` after the controller change.

| `wfd/rtsp/RtcpReporterTest.kt` method | RED receipt and failure | GREEN receipt |
|---|---|---|
| `reportsJitterAcrossRtpTimestampWrap`:20 | `a1-red-znk0Oh` 0 instead of 53 | `a1-green-REydtg` |
| `reportsSignedLossIncludingDuplicatesAndLatePackets`:37 | `a2-red-94pFHo` 0 instead of signed −1 | `a2-green-Wti4uI` |
| `failedSendDoesNotConsumeReportInterval`:62 | `a3-red-5Hcgta` 0 instead of 170 | `a3-green-WhbFjp` |
| `sendsOneSnapshotAtATimeAndPacesTheNextReport`:80 | `a4-red-WEHj1F` overlapping send | `a4-green-nEOzQ5` |
| `onlyValidMp2tRtpContributesToReport`:104 | `a5-red-Ee7tHq` 99 instead of 10 | `a5-green-e7k68g` |
| `sourceReplacementCannotCommitAnOldInFlightReport`:145 | `a6-red-u29RTw` old send paced new SSRC | `a6-green-D7jjmf` |
| `publishesOnlyCommittedFeedbackAndMarksCompleteIntervals`:171 | `a7-red-ckQeTs` missing committed feedback | `a7-green-79Vt2w` |
| `senderReportsFollowRtpSourceAndMeasureDelayFromZero`:210 | `a8-red-e27jbY` 0 instead of 32768 | `a8-green-fY1epp` |
| `malformedRtcpCompoundCannotReplaceTheLastSenderReport`:242 | `a9-red-7jQ80M` replaced LSR | `a9-green-LhLSAN` |
| `deactivationClearsFeedbackAndRejectsInFlightCommit`:281 | `a10-red-hyzgSp` retired feedback published | `a10-green-ehctIq` |

### B. Connection ownership (`495d264`, `5fec8a7`)

At `495d264`, `wfd/rtsp/RtspSinkSession.kt:134-221,235-254,304-391` owns one outbound CSeq, defers a peer trigger and expires exchanges during traffic. `wfd/SinkConnectionController.kt:842-969,977-1042` services the slot on the original pump, including idle/partial reads. The local end path revokes normal access and schedules closure of the captured socket independently of read timeout. Only the pump may send an eligible TEARDOWN; it does not wait for a reply.

Use `--tests me.trinitrix.mirax.wfd.rtsp.RtspTransactionTest.<method>` per row. The receipt suffix convention and single-case RED/GREEN counts above apply. Joined receipt `ply010-b1-joined-3AbzB0` used a separate `--tests` for each class in `me.trinitrix.mirax.wfd.rtsp`: `RtspTransactionTest` (9), `RtspTerminalFailureTest` (14), `RtspTerminalPropagationTest` (4), `WfdProtocolTest` (41). Exit 0, 68 passed, no errors, failures or skips.

| `wfd/rtsp/RtspTransactionTest.kt` method | RED receipt and failure | GREEN receipt |
|---|---|---|
| `peerOptionsDoesNotReplacePendingOptions`:10 | `b1-1-red-fMXTqR` extra OPTIONS | `b1-1-green-E2cuBR` |
| `busyOptionsRetainsOnlyFirstDeferredTrigger`:25 | `b1-2-red-xtpNbg` premature SETUP | `b1-2-green-vZuuHW` |
| `pauseWaitsThroughStartupIdrForTimelyMatchingSuccess`:43 | `b1-3-red-dJjcxW` premature PAUSED | `b1-3-green-q6muXw` |
| `rejectedM15ReleasesDeferredPauseWithoutEnablingTouch`:68 | `b1-4-red-iA41Kc` lost PAUSE | `b1-4-green-xiSt1h` |
| `sourceTeardownAcknowledgesAndCancelsEvenAtDeadline`:97 | `b1-5-red-IRtDOF` spurious timeout | `b1-5-green-0AdZuO` |
| `unmatchedTrafficCannotExtendDeadlineOrReviveSession`:119 | `b1-6-red-FOIfia` stuck in WAIT_M2 | `b1-6-green-gYohlW` |
| `localTeardownWritesOnceOnlyWhenPlayingAndIdle`:160 | `b1-7-red-ppa6L8` missing TEARDOWN | `b1-7-green-SSNPHt` |
| `initialOptionsPokeOwnsSlotAndSharesPeerOptionsHandshake`:188 | `b1-8-red-FPE2gf` missing OPTIONS | `b1-8-green-V2LgqY` |
| `emptyFramedMessageStillChecksDeadline`:144 | `b1-9-red-jftDZv` stuck in WAIT_M2 | `b1-9-green-jQJXdJ` |

At `5fec8a7`, `wfd/SinkConnectionController.kt:936-944,1062-1179` binds the required RTP route before admission, requests 4 MiB and records the effective size. `wfd/SinkEventArbiter.kt:407-417` distinguishes continued media ownership from terminal delivery. `wfd/SinkConnectionController.kt:124-137` retains the target's separate history path. `--tests me.trinitrix.mirax.wfd.SinkEventArbiterTest` passed 60/60, exit 0 (`ply010-b2-joined-Jxyzqe`). The JVM tests use a binding result, not an OS socket. They do not prove OS binding, controller scheduling, the write deadline or remote group removal.

| `wfd/SinkEventArbiterTest.kt` method | RED receipt and failure | GREEN receipt |
|---|---|---|
| `failedMediaBindingDoesNotEnterPlayOrRecordSuccess`:110 | `b2-1-red-6IubqH` PLAY and successful history despite failure | `b2-1-green-zCuZvE` |
| `finishingDuringPlayDispatchRevokesMediaButRetainsDropIdentity`:125 | `b2-2-red-tN2snC` finished token still admitted | `b2-2-green-f9BHfI` |

### C. Frozen AVC offer (`95c2ff8`)

`session/MiraxSession.kt:544-560`, `session/ActiveConnectionState.kt:88-124` and `session/FrozenAvcOffer.kt:19-45` prepare one set and keep the preference separate from the selected mode. The controller uses that set and the configured bitrate (`wfd/SinkConnectionController.kt:785-795,1382-1392`); `wfd/rtsp/WfdCapabilityTable.kt:23-71` owns the 12–40 Mbps interactive clamp. `wfd/rtsp/WfdVideoFormatCodec.kt:185-270` handles the AVC tuples and M4 selection. `wfd/rtsp/RtspSinkSession.kt:350-354,469-520` treats late RTSP formats as advisory. The preference store has no origin flag: an already persisted preferred mode is treated as explicit after restart.

Append `--tests me.trinitrix.mirax.<class>.<method>` using `wfd.rtsp.AvcOfferTest` for C1–C4 and `session.MiraxSessionTest` for C5–C6. Each row is a one-case assertion failure followed by one pass, exit 1 then 0. An earlier `c2-red-vGX4JM` (exit 1) omitted the legal CEA 30 Hz fallback bit in the expected mask. It is preserved but not counted as RED.

| Method and test line | RED receipt and failure | GREEN receipt |
|---|---|---|
| `m3Explicit60LeadsBothLiteralListAndEdid`:11 | `c1-red-PD6do3` 30 Hz listed first | `c1-green-Uk37Vv` |
| `m3InteractiveRepliesWithAvcOnlyWfd2AndBoundedBitrate`:28 | `c2-wire-red-iXfugr` WFDx instead of WFD2 | `c2-green-euzp0U` |
| `m4ValidatesOfferedGeometryAndAvcPerRequest`:51 | `c3-red-kJVa1y` accepted unoffered literal | `c3-green-0NWtCY` |
| `confirmedPlayKeepsItsModeWhenRtspAnnouncesAnOfferedAlternate`:101 | `c4-red-mRnXuu` changed 60 to 30 on wire notice | `c4-green-pbe3qX` |
| `frozenConnectionOfferMatchesM3AndCannotBeWidenedByM4OrSettings`:955 | `c5-red-pp2uP2` injected size displaced preference | `c5-green-mFK5yD` |
| `provisioningDoesNotOverrideInteractiveWmPreferenceUntilExplicitCommit`:2116 | `c6-red-qyQna2` provisioning mistaken for explicit selection | `c6-green-ucgg13` |

`ply010-c-focused-4rLcZ9` filtered `wfd.rtsp.AvcOfferTest`, `wfd.rtsp.WfdProtocolTest`, `session.MiraxSessionTest` and `session.ActiveConnectionStateTest` (4+41+150+15). `ply010-c-joined-Qxx2jh` filtered `wfd.rtsp.AvcOfferTest`, `wfd.rtsp.RtspTransactionTest` and the C5 method (4+9+1). Both exit 0, no failures, errors or skips. These selections overlap and are not cumulative.

### D. RTP, PES and timed delivery (`7b111b3`)

`wfd/SinkConnectionController.kt:1042-1072,1101-1209` creates a reader per admitted socket, timestamps arrivals before dispatch, feeds the same RTCP channel, and drives idle expiry from the next monotonic deadline. The 80 ms silence diagnostic is not a loss trigger. `wfd/rtsp/WfdRtpReader.kt:65-145,148-188,190-230` fences retired address/SSRC pairs, copies held packets, skips holes at 32 packets/span or 20 ms, and paces 24 video and 12 audio samples at a shared depth of 0-80 ms. At 32 retirements the current source remains usable; additional new identities are ignored. TS framing is not sender authentication.

`wfd/rtsp/MpegTsDepacketizer.java:89-123,144-240,243-296,299-369` validates continuity and PES lengths, carries the nullable 33-bit PTS and original receive identity, and invalidates only affected tracks when known. A finite PES completes once at its declared length. M is retained but cannot complete a zero-length PES before a valid next start. Assembly is capped at 1 MiB. The PSI section and PES start header must each fit in one TS; PSI CRC bytes are bounded, not verified. The socket, actual decoder/PCM scheduling and source interoperation are unverified. At this commit the controller forwards bytes, not clock markers.

Method filters below are `--tests me.trinitrix.mirax.wfd.rtsp.<class>.<method>`, where M = `MpegTsDepacketizerTest` and R = `WfdRtpReaderTest`. Each pair has one failing assertion (exit 1) and one passing case (exit 0). `ply010-d-focus-oRQkNY` passed 13/13 (exit 0): M, R, and `WfdProtocolTest` methods `rtpReassemblesPesAcrossPackets`, `rtpDeliversLpcmAlongsideVideo`, `missingAudioPacketsDoNotTurnFragmentsFromDifferentPesIntoSound`.

| Class, method and test line | RED receipt and failure | GREEN receipt |
|---|---|---|
| M `nextStartDoesNotDeliverATruncatedFinitePes`:8 | `d1-red-1WzIec` truncated payload delivered | `d1-green-fU43tt` |
| M `onlyContinuityProvenPicturesAreDeliveredOnce`:21 | `d2-red-eJF4xs` invalid boundary or duplicate delivery | `d2-green-PRxY4z` |
| M `invalidDatagramOrProgramMapCannotRouteMedia`:81 | `d3-red-8aPPu8` malformed routes, stale PID | `d3-green-XydDNb` |
| R `wrappedGapPreservesRawArrivalAndNativeSampleIdentity`:9 | `d4-red-eJm3sO` early sound, missing video and PTS | `d4-green-VHg06j` |
| R `confirmedGapExpiresOnIdleOrSpanWithoutTreatingSilenceAsLoss`:52 | `d5-red-4GaSup` no expiry | `d5-green-mAygRP` |
| R `replacementFencesBothRetiredAddressesAndRetiredSsrcsBeforeArrivalReporting`:95 | `d6-red-qF2zDQ` old sender counted | `d6-green-vL0ONC` |
| R `onlyFreshDistinctCommittedIntervalsMoveBothStreamsTogether`:216 | `d7-red-IYNniN` early playout | `d7-green-ypGVIv` |
| R `burstEvictsTheOldestSamplesAndWakesEachStreamAtItsCadence`:291 | `d8-red-VwQjfX` unbounded burst | `d8-green-Wmdi9f` |
| R `roundedIdleWakeDoesNotAccumulateCadenceDrift`:349 | `d9-red-rpnEgJ` cumulative rounding | `d9-green-mokMcs` |
| M `lengthContradictionsCannotProveAZeroLengthBoundary`:131 | `d10-red-QKOpO6` inconsistent optional lengths | `d10-green-xKqcFN` |
| R `onlyFramedCandidatesCanReplaceTheSourceAndRetirementNeverEvictsAnIdentity`:126 | `d11-red-oxxupX` invalid or excess senders displaced the active source | `d11-green-R8kLCJ` |
| R `damageInvalidatesOnlyTheAffectedQueuedStreams`:155 | `d12-red-7PBQVo` healthy track lost | `d12-green-2yRorH` |
| R `pidMapChangesRetireQueuedMediaWithoutDisturbingUnchangedPids`:186 | `d13-red-heqzlE` retired media delivered | `d13-green-Mju7qK` |
| R `refreshAdmittedByVideoDeliverySetsTheNextDeadline`:368 | `d14-red-ZgUhwy` next deadline 80 instead of 60 ms | `d14-green-L4TCpy` |

`ply010-d14-focus-w1ME6K` used the same filters as `d-focus` after the four extra reader cases (4+10+3). The controller integration selection `ply010-d-joined-RJLq36` used M, R, `wfd.rtsp.RtcpReporterTest` and the two B2 methods in `wfd.SinkEventArbiterTest` (4+10+10+2). Both exited 0 with no failures, errors or skips. The reader callbacks use in-memory sinks and the controller was compiled, not run.

### E. AVC selection, picture admission and independent output (`3a07faf`)

`wfd/SinkConnectionController.kt:70,1066,1140,1242` and `ui/projection/ProjectionViewportController.kt:149-165` use the real decoder with `wfd/AvcCodecIo.kt:48-109`. `wfd/H264SurfaceDecoder.kt:414-491` creates a hardware candidate only after a size/rate check. Failure to create any verified candidate permits MIME fallback. Configure retries keep the selected name and release failed instances. `wfd/AvcParameters.kt:20-113,146-169` and `wfd/rtsp/SpsParser.java:78-204` bind picture prefixes to SPS/PPS versions, not just a NAL type. `wfd/H264SurfaceDecoder.kt:297-410,495-526` queues ordered configuration and pictures, retains starved input and distinguishes configuration replay from dropping an oversized picture. `:222-274,530-577,647-675,772-795` serializes output, swap and retirement per codec without holding the decoder monitor across blocking dequeue. Codec-local PTS is an identity, not source time. This stage does not validate full slice contents, native codec compatibility or presentation.

Use `--tests me.trinitrix.mirax.wfd.H264SurfaceDecoderTest.<method>`. Each row records one assertion failure (exit 1) then one pass (exit 0) without skips or errors. The first class selection `ply010-e-final-GwLmLO` ran `wfd.H264SurfaceDecoderTest` (6) and `wfd.H264LowLatencyConfigurePolicyTest` (9), exit 0, with 15 passing and no failures, errors or skips.

| Method and test line | RED receipt and failure | GREEN receipt |
|---|---|---|
| `selectsVerifiedHardwareInOrderAndKeepsHintRetriesOnTheSelectedName`:18 | `e1-red-PJ0GBz` no decoder instead of B | `e1-green-JN26A1` |
| `needsTheSliceBoundPairAndDoesNotInjectItTwiceWhenInline`:51 | `e2-red-AFW04o` unmatched IDR queued | `e2-green-7t0uxi` |
| `starvationKeepsBoundPicturesInOrderAndCapacityFailureRebuilds`:86 | `e3-red-sLrXxV` no replacement on CSD failure | `e3-green-TJLGg1` |
| `parkedOutputDoesNotBlockSubmissionAndIdleDrainRetriesInput`:139 | `e4-red-LBUbJo` codec dequeue held the decoder monitor | `e4-green-Qv0Nq8` |
| `surfaceSwapKeepsIdrWaitAndFailedLeasesDisposeEverySlotOnce`:195 | `e5-red-dgwe6N` swap bypassed IDR wait | `e5-green-cFi0kT` |
| `malformedParameterSyntaxAndOutOfRangeSliceIdsCannotOpenTheIdrGate`:264 | `e6-red-74yftq` truncated SPS allowed IDR | `e6-green-DWmG9m` |
| `truncatedIdrCannotUseTheStopBitToPassThePictureGate`:293 | `e7-red-ubKg9k` `65 b8` passed as a valid slice | `e7-green-LiLysW` |
| `malformedInlineParametersCannotFallBackToAnOlderCachedBinding`:326 | `e8-red-YQhSae` invalid inline PPS bypassed by cache | `e8-green-NyIsBe` |
| `reversedInlinePairQueuesCanonicalConfigBeforeTheBareIdr`:354 | `e9-red-WMGTeD` uncorrected PPS before SPS | `e9-green-A8P8VX` |

Integration review prompted E7-E9. The same two class filters then passed 9+9 with no failures, errors or skips, exit 0 (`ply010-e-review-final-KpN3iC`). E4 keeps output parked until a separate thread actually returns from submitting the picture; its time limit guards deadlock rather than measuring performance.

### F1. Receiver role and adaptive requests (`d628311`)

`wfd/rtsp/WfdCapabilityTable.kt:38-41,67-71` advertises Normal and supplies the floor. `wfd/PlaybackLatencyRole.kt:6-23` names the three policies. `wfd/rtsp/RtspSinkSession.kt:118-125,241-266,285-359,385-430,520-524,592-598,820-827` distinguishes an explicit query from unsolicited M3 hints. It holds the proposal in the one transaction slot. A newer source role wins over a local proposal. A 500 ms timeout or rejection disables only bitrate control. `wfd/SinkConnectionController.kt:90-104,953-1001,1076-1089,1242-1254` binds the RTP socket and reporter to one pump, services deferred triggers and tries Low once for an enabled interactive High session. It rechecks the committed feedback immediately before writing and latches a separate refresh only for a flushed decrease. The requested maximum is not a measurement.

For each method append `--tests me.trinitrix.mirax.wfd.rtsp.<class>.<method>`. L = `RtspPlaybackRoleTest`, B = `RtspAdaptiveBitrateTest`. Each RED has one failed assertion (exit 1) and each GREEN one pass (exit 0). No errors or skips.

| Class, method and test line | RED receipt and failure | GREEN receipt |
|---|---|---|
| L `m3AdvertisesNormalWithOrWithoutTouch`:10 | `f1-1-red-IP4zQl` returned supported | `f1-1-green-eBS3AK` |
| L `sourceSelectionOnlyAppliesRecognizedRoles`:22 | `f1-2-red-LEGGRo` accepted combined roles | `f1-2-green-lIiDGI` |
| L `localRoleNeedsTimelyMatchingStrictSuccess`:41 | `f1-3-red-l3dFPG` matching 2xx ignored | `f1-3-green-h1IdzO` |
| L `newerSourceRoleWinsOverInFlightProposal`:68 | `f1-4-red-bGqIJz` stale Low displaced High | `f1-4-green-Gvsckm` |
| L `rejectedRoleKeepsPlayingAndReleasesDeferredPause`:80 | `f1-5-red-KBg2Kv` PAUSE lost | `f1-5-green-JqN8ds` |
| B `decreaseRequiresExplicitPrePlayQueryAndNegotiatedRtcp`:10 | `f1-6-red-XPVxkd` no eligible decrease | `f1-6-green-ShgK8W` |
| B `busyOrUnflushedDecreaseCanRetryOnlyFromNewFeedback`:48 | `f1-7-red-2Zqyhy` reused a busy interval | `f1-7-green-E7IV9P` |
| B `poorFeedbackDecreasesAtMostOncePerTwoSecondsAndStopsAtItsFloor`:80 | `f1-8-red-kLJfBM` decrease during cooldown | `f1-8-green-JAzgkM` |
| B `recoveryNeedsSixFreshConsecutiveCleanIntervalsAndCannotExceedM3`:109 | `f1-9-red-RQLn4A` sixth clean interval ignored | `f1-9-green-0HQNSr` |
| B `bitrateRejectionDisablesOnlyBitrateAndReleasesDeferredPause`:162 | `f1-10-red-iiTfpN` declined cap lost PAUSE | `f1-10-green-XeU16V` |
| B `bitrateDeadlineReleasesDeferredPauseOnIdleAndUnrelatedTraffic`:189 | `f1-11-red-T1Opgy` expiry lost PAUSE | `f1-11-green-bwmu5o` |

`ply010-f1-focused-JREuGR` used the L, B, `RtspTransactionTest` and `WfdProtocolTest` class filters (5+6+9+41). `ply010-f1-joined-SVarWh` used L, B, `RtspTerminalFailureTest`, `RtspTerminalPropagationTest` and `RtcpReporterTest` (5+6+14+4+10). All classes are in `me.trinitrix.mirax.wfd.rtsp`. Both selections exited 0 with no failures, errors or skips.

### F2. Decoder roles and confirmed recovery (`cf245b1`)

`wfd/H264SurfaceDecoder.kt:122-144,335-363,384-402,663-681` applies the negotiated role to queue bounds, idle wait and configure hints without forcing a restart. Confirmed same-source video loss clears stale backlog and waits for a bound IDR. Only a flushed `RecoveryRequest`, an accepted IDR and a current-lease render callback at or after that picture confirm recovery once. Pre-flush releases cannot satisfy the gate (`:135,471-475`). Pre-flush render callbacks count once consumed; silence and audio-only damage do not trigger. `wfd/SinkConnectionController.kt:884,975-980,1094,1179,1189` samples the attempt before the M13 write, records only a flushed attempt, applies initial and changed roles, and routes video-side events to the decoder. Codec PTS and render callbacks are decoder-local evidence, not panel proof.

Use `--tests me.trinitrix.mirax.wfd.H264SurfaceDecoderTest.<method>`. Each row records one assertion failure (exit 1) then one pass (exit 0). No errors or skips.

| Method and test line | RED receipt and failure | GREEN receipt |
|---|---|---|
| `negotiatedRoleControlsConfigureQueueAndIdleWaitWithoutRestart`:372 | `f2-1-red-oljzLd` HIGH still used vendor hints | `f2-1-green-sjo6Iq` |
| `confirmedVideoDiscontinuityDropsTheBacklogButKeepsBoundParameters`:419 | `f2-2-red-w65joX` nonvideo path no recovery | `f2-2-green-EleNgd` |
| `onlyTheMatchingFlushedAttemptConsumesTheRecoveryRequest`:481 | `f2-3-red-J00gMz` stale attempt credited | `f2-3-green-Wm1kqH` |
| `flushThenAcceptedIdrThenRenderedCallbackCompletesOrdinaryRecoveryOnce`:521 | `f2-4-red-GJB6Tv` no registered render listener | `f2-4-greenb` via `f2-rerun-777YCy` |
| `preFlushReleaseCannotSatisfyTheAcceptedIdrGate`:573 | `f2-5-reda-btx0fN` pre-flush callback counted | `f2-5-greenb-CLF7cj` |

`f2-4-green-tBebvm/8jr5qE/98MNcH` (exit 1) are superseded intermediate attempts at f2-4 GREEN; `f2-5-red-uYBTEa`, `f2-4-green-XIOvCO` and `f2-5-green-g1Otk3` have no XML and are infrastructure hangs, not behavioral results. Final focused rerun `ply010-f2-rerun-777YCy` ran `wfd.H264SurfaceDecoderTest` (14) and `wfd.H264LowLatencyConfigurePolicyTest` (9), exit 0. Controller integration selection `ply010-f2-joined-Kjligk` ran those plus `wfd.rtsp.RtspPlaybackRoleTest` (5), 28/28, exit 0, no compiler warnings.

### G. Applied viewport, endpoints and cursor (`c564a54`, `5b5b75e`)

`session/PicturePlacement.kt:76-81` centers native 1:1 pixels (`1812x2176` in `2176x1812` gives `left=182, top=-182`), and `session/PictureTouchMap.kt:47-150` maps through the full applied rectangle while `PictureTouchMap.AppliedFrameState` publishes and commits measured viewport bounds and cutout clip (including A-B-A stale generations). `docs/adr/0003-picture-scale.md`, `docs/CONTEXT.md:87-89` and `SessionTypes.kt:122` record the centered rule.

`wfd/UibcPackets.kt` encodes type-2/type-3 ten-contact digitizers, eight-byte keyboard reports with ErrorRollOver, relative mouse reports, staged contact groups, and frozen panel millimeters from `wfd/WfdDisplaySize.kt` (omitted when DPI is unknown). `wfd/UibcTouchChannel.kt` implements endpoint admission/withdrawal, direct port/type swaps with endpoint epochs, enable parking with terminal lifts, neutral clears on disable/device change, and queue invalidation that keeps terminal-only portions of mixed reports. `wfd/MicrosoftCursorChannel.kt` advertises extended `none` without XOR, copies only zero-mask cursor pixels, bounds decoded 64-edge/32 KiB shapes and fences position/bitmap/hide callbacks by session epoch. `wfd/MicrosoftCursorPackets.kt` strictly validates lengths/offsets/shape envelopes, rejects oversized declarations and trailing payload on disabled shapes, and does not fall back to the heuristic after malformed shape envelopes.

Parent wiring in `5b5b75e`: `wfd/rtsp/RtspSinkSession.kt` freezes USB HIDC capability, honors source enable/disable and endpoint generations for M15; `wfd/SinkConnectionController.kt` admits endpoints from frozen capability/source enable/local snapshot plus captured physical size, withdraws on capability withdrawal, and binds a `PlaybackThermalAction`/low-latency Wi-Fi owner only to admitted PLAY with idempotent close; `ProjectionViewportController.kt`, `ProjectionInputRouter.kt`, `PictureActivity.kt` and `session/PictureHidInput.kt` gate touch/pen/hover/key/mouse by the committed applied layout, map cursor and input through it, forward hardware keys only after local controls, and release desktop input on focus/panel/geometry loss. These UI/controller paths are statically reviewed only; no device/UI JVM fixture exists for MotionEvent/View/Choreographer or real Wi-Fi/thermal services.

JVM receipts (all offline allowlisted classes, runner `ply010-jvm.sh`, exit 0, no failures/errors/skips): `ply010-g4-verify-placement-foHg6x` 8/8; `ply010-g4-verify-uibcp-47mtmW` 29/29; `ply010-g4-verify-cursor-X5Iqo2` 9/9; `ply010-g4-verify-endpoint2-Sn0qSA` 8/8; `ply010-g-rtsp-test2-sBQtPE` RtspTransactionTest 12/12; `ply010-g-wfdproto-RReuuH` WfdProtocolTest 41/41; `ply010-g-ui-test3-lCVCtS` AppliedViewportTest 4/4. Individual TDD receipts: `g1-green`, `g2-green`, `g3-green`, `g4-green`, `g5-green`, `g6-green`, `g9-green2`, `g11-green2`, `g12-green`, all with valid corresponding REDs except first-green cases g4b/g7/g8/g10/g13/g14; follow-up RED/GREEN pairs `fix1-red-yv8bs9`/`fix1-green-Cw39us` (failed dial reopens), `fix2-red-qNGZXe`/`fix2-green-H83Z4r` (direct device swap epoch; plus regression `g4-queued-green-dHDIRh` after writer fence fix), `fix3-red-glrl4C`/`fix3-green-Pq80c0` (disabled shape trailing payload), and `g-rtsp-red2-gPMrgH`/`g-rtsp-test2-sBQtPE` (frozen UIBC capability). `g-rtsp-red-rrXOgI` and `g4-verify-endpoint-oo4Iht` are preserved as compile/regression failures, not counted as behavioral REDs.

### H. Runtime picture modes, Vsync pacing and watchdog (`a1cc87e`)

`wfd/rtsp/SpsParser.java` now exposes profile/level and verified progressive VUI timing (`vuiNumUnitsInTick`, `vuiTimeScale`, `vuiFixedFrameRate`) while rejecting ambiguous `pic_struct` timing and deriving integer or exact `1000/1001` nominal fps. `wfd/AvcParameters.kt` carries the referenced bound SPS metadata with each picture. `wfd/H264SurfaceDecoder.kt` accepts a controller-supplied frozen-offer validator through `setFormat`; only a referenced, intact bound picture with a changed geometry/Hz, verified VUI and Level 5.1/1-60 Hz limits can switch the runtime mode, retiring the codec/backlog once and waiting for a matching clean IDR unless the bound picture itself is an IDR. Absent timing preserves unchanged geometry; cold startup may borrow the negotiated Hz only while no frames have been consumed. Unoffered/61 Hz/damaged/unreferenced/missing-timing changes and mode-driven IDRs are rejected. `RtspSinkSession.acceptsAvcPictureMode` checks PLAY state/frozen offer/Hz/Level, and the controller passes the ownership/media-fenced validator at initial PLAY and after source identity replacement. `ProjectionViewportController` now fences `onFormat` callbacks by a format revision, updates the applied mode through `SessionAction.SourceSelectedMode`, and clears applied frames on surface loss.

`wfd/VsyncPoster.kt` supplies the Choreographer-backed production poster and an immediate JVM fake. The decoder stages one newest picture per lease until a Vsync tick, releases it on the tick, re-arms on scheduling failure, releases remaining candidates once even when a release throws, discards held buffers before swap/reset/retire, fences ticks/render callbacks by codec/surface epochs including A-B-A, and measures 1500 ms watchdog progress from real picture staging outputs only.

JVM receipts (all `H264SurfaceDecoderTest` or `SpsParserTest` filters; exit 0, no skips/errors unless noted): Vsync RED `ply010-h-vsync-red-KZ01Fv` 1 test/1 failure, GREEN `ply010-h-vsync-green-5-tU9II7` 1/0; runtime mode RED `ply010-h-mode-red-THQfPR` 4 tests/4 failures, GREEN `ply010-h-mode-green-2-2XNTfn` 4/0 (intermediate `h-mode-green-Ec8SN1` failure was a fixture expectation error); watchdog RED `ply010-h-watchdog-red2-QseFOr` 1/1 failure, GREEN `ply010-h-watchdog-green-thG7mP` 1/0; parser tests GREEN `ply010-h-sps-green-2-7cHpq0` 3/0 (no separate parser RED); intermediate Vsync/extra failures retained (`green-1-xaouo8` compile, `green-2/3/4`, `h-vsync-extra`); full decoder class `ply010-h-decoder-full-1-BguSLc` 23/0; final class reruns `ply010-h-final-OkC0Lf` (`H264SurfaceDecoderTest` 24/0, `SpsParserTest` 3/0). Parent wiring RED `ply010-h-mode-rtsp-red-tC3uMM` (RtspTransactionTest 1 test/1 assertion failure), GREEN/regression `ply010-h-rtsp-joined-wOOTHD` 13/13.

Unverified: actual Choreographer cadence, codec/hardware presentation, same-PLAY visual continuity, blackout, tearing, and platform runtime switch behavior. `H264SurfaceDecoderTest` uses fake codecs/vsync poster; `ChoreographerVsyncPoster` is statically reviewed only.

## Limits and historical record

PLY-001/020 were evidence or cost studies. Excluded: the rolled-back PLY-005 experiment, PLY-010/011/012/024 feasibility work, the withdrawn scan pause, rejected submit and timed-release changes, HEVC, source tooling and product fault injection.

The source's full JVM run failed one history-reopen case (933/934); its isolated success did not turn that run green. The old target baseline included a synthetic source and is excluded. Historical native marker evidence and shared-clock evidence each remain 1/2. Superseding the old mode, clock and Vsync tickets did not resolve missing hardware evidence.

Independent follow-up would need new authorization and a separately identified candidate. JVM results cannot establish real routing, host adoption of media settings, same-PLAY visual continuity, panel cadence, tearing, blackout, sound, physical HID behavior, cursor composition, thermal effects or power use. No hardware sign-off is part of this report.
