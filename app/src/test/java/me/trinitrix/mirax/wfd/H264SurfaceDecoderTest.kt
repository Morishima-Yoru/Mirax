package me.trinitrix.mirax.wfd

import android.media.MediaCodec
import com.google.common.truth.Truth.assertThat
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import me.trinitrix.mirax.wfd.H264LowLatencyConfigurePolicy.Phase
import org.junit.Test

class H264SurfaceDecoderTest {
    @Test
    fun selectsVerifiedHardwareInOrderAndKeepsHintRetriesOnTheSelectedName() {
        val codecs = FakeCodecs().apply {
            available = listOf(
                AvcCandidate("software", false) { _, _, _ -> true },
                AvcCandidate("size-only", true) { _, _, fps -> fps == 60 },
                AvcCandidate("A", true) { _, _, _ -> true },
                AvcCandidate("B", true) { w, h, fps -> w == 1920 && h == 1080 && fps == 120 },
                AvcCandidate("C", true) { w, _, _ -> w == 1920 },
            )
            createFailures = setOf("A")
            rejectConfigure = { name, phase -> name != "B" || phase != Phase.WITHOUT_LOW_LATENCY }
        }
        val decoder = decoder(codecs)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(1920, 1080, 120)
        assertThat(decoder.decoderName).isEqualTo("B")
        assertThat(decoder.inputFps).isEqualTo(120)

        // With no other matching name, the fallback is not a verified hardware selection.
        decoder.setFormat(1280, 720, 120)
        assertThat(decoder.decoderName).isEqualTo("none")
        decoder.reset()
        assertThat(codecs.selection).containsExactly(
            "create:A", "create:B", "B:WITH_VENDOR_LOW_LATENCY", "release:B",
            "create:B", "B:WITH_LOW_LATENCY", "release:B",
            "create:B", "B:WITHOUT_LOW_LATENCY", "release:B",
            "create:A", "create:MIME", "default:WITH_VENDOR_LOW_LATENCY", "release:default",
            "create:default", "default:WITH_LOW_LATENCY", "release:default",
            "create:default", "default:WITHOUT_LOW_LATENCY", "release:default",
        ).inOrder()
    }

    @Test
    fun needsTheSliceBoundPairAndDoesNotInjectItTwiceWhenInline() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        decoder.submitAccessUnit(PPS_3_TO_1)
        decoder.submitAccessUnit(SPS_0)
        decoder.submitAccessUnit(IDR_3)
        assertThat(codec.input).isEmpty()
        assertThat(decoder.isAwaitingKeyframe).isTrue()

        // Same ID as the expected SPS, but truncated before the SPS body.
        decoder.submitAccessUnit(nal(0x67, 0x42, 0xc0, 0x1f, 0x50))
        decoder.submitAccessUnit(IDR_3)
        assertThat(codec.input).isEmpty()
        assertThat(decoder.isAwaitingKeyframe).isTrue()

        decoder.submitAccessUnit(SPS_1)
        decoder.submitAccessUnit(IDR_3)
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        assertThat(codec.input.map { it.flags to it.bytes }).containsExactly(
            CONFIG to (SPS_1 + PPS_3_TO_1).toList(),
            KEY_FRAME to IDR_3.toList(),
        ).inOrder()

        decoder.submitAccessUnit(SPS_1_UPDATE)
        decoder.submitAccessUnit(PPS_3_TO_1)
        val inline = SPS_1_UPDATE + PPS_3_TO_1 + IDR_3
        decoder.submitAccessUnit(inline)
        assertThat(codec.input.drop(2).map { it.flags to it.bytes }).containsExactly(KEY_FRAME to inline.toList())
        decoder.reset()
    }

    @Test
    fun starvationKeepsBoundPicturesInOrderAndCapacityFailureRebuilds() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        val surface = FakeSurface()
        decoder.attachSurface(surface)
        decoder.setFormat(16, 16, 60)
        val first = codecs.opened.single()
        first.freeInputSlots = 0
        decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
        decoder.submitAccessUnit(IDR_3)
        decoder.submitAccessUnit(SPS_0 + PPS_3_TO_0)
        decoder.submitAccessUnit(NEXT_IDR_3)
        assertThat(first.input).isEmpty()
        assertThat(decoder.isAwaitingKeyframe).isTrue()

        first.inputCapacity = 10 // Fits an IDR but not the bound SPS/PPS.
        first.freeInputSlots = 1
        decoder.attachSurface(surface)
        assertThat(codecs.opened).hasSize(2)
        val second = codecs.opened.last()
        assertThat(first.input).isEmpty()
        assertThat(second.input.map { it.flags to it.bytes }).containsExactly(
            CONFIG to (SPS_1 + PPS_3_TO_1).toList(),
            KEY_FRAME to IDR_3.toList(),
            CONFIG to (SPS_0 + PPS_3_TO_0).toList(),
            KEY_FRAME to NEXT_IDR_3.toList(),
        ).inOrder()
        assertThat(decoder.isAwaitingKeyframe).isFalse()

        second.inputCapacity = 4
        decoder.submitAccessUnit(P_3)
        assertThat(codecs.opened).hasSize(3)
        val third = codecs.opened.last()
        assertThat(decoder.pendingFrames).isEqualTo(0)
        assertThat(decoder.isAwaitingKeyframe).isTrue()
        decoder.submitAccessUnit(P_3)
        assertThat(third.input).isEmpty()
        decoder.submitAccessUnit(IDR_3)
        assertThat(third.input.map { it.flags to it.bytes }).containsExactly(
            CONFIG to (SPS_0 + PPS_3_TO_0).toList(),
            KEY_FRAME to IDR_3.toList(),
        ).inOrder()

        decoder.reset()
        decoder.setFormat(16, 16, 60)
        decoder.submitAccessUnit(IDR_3)
        assertThat(codecs.opened.last().input).isEmpty()
        assertThat(decoder.isAwaitingKeyframe).isTrue()
        decoder.reset()
        assertThat(codecs.selection.count { it == "release:hardware" }).isEqualTo(4)
    }

    @Test
    fun parkedOutputDoesNotBlockSubmissionAndIdleDrainRetriesInput() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val decoder = decoder(codecs, workers::add, now::get)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            val first = output.awaitDequeue()
            assertThat(first.holdsDecoder).isFalse()
            assertThat(first.timeoutUs).isIn(1L..20_000L)

            codec.freeInputSlots = 2
            runOffThread {
                decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
                decoder.submitAccessUnit(IDR_3)
                decoder.submitAccessUnit(P_3)
                assertThat(decoder.pendingFrames).isEqualTo(1)
            }.get(5, SECONDS) // Deadlock guard; the dequeue is still parked.

            now.set(10_050L)
            codec.freeInputSlots = 1
            output.resume.release()
            output.awaitDequeue()
            assertThat(decoder.pendingFrames).isEqualTo(0)
            now.set(10_100L)
            codec.freeInputSlots = 1
            decoder.submitAccessUnit(P_3)
            val pictures = codec.input.filter { it.flags != CONFIG }
            assertThat(pictures.map { it.ptsUs }.toSet()).hasSize(3)

            // Output may reorder pictures. A config tail must not replace the last picture.
            output.ready.addAll(listOf(
                Output(21, pictures[2].ptsUs), Output(22, pictures[0].ptsUs),
                Output(23, pictures[2].ptsUs, CONFIG), Output(24, 0),
            ))
            now.set(10_200L)
            output.resume.release()
            output.awaitDequeue()
            assertThat(codec.outputReleases).containsExactly(21 to false, 23 to false, 24 to false, 22 to true).inOrder()
            val stats = decoder.getDebugStats()
            assertThat(stats.framesDecoded).isEqualTo(2)
            assertThat(stats.submitToFrameMs).isEqualTo(200)
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun surfaceSwapKeepsIdrWaitAndFailedLeasesDisposeEverySlotOnce() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val decoder = decoder(codecs, workers::add)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val first = codecs.opened.single()
        first.freeInputSlots = 0
        decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
        decoder.submitAccessUnit(IDR_3)
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        first.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            val swapBegan = CountDownLatch(1)
            val swap = runOffThread { decoder.attachSurface(FakeSurface("B", swapBegan::countDown)) }
            check(swapBegan.await(5, SECONDS)) { "swap did not enter attachSurface" }
            output.ready.add(Output(31, 0, CONFIG))
            output.resume.release()
            swap.get(5, SECONDS)
            assertThat(decoder.isAwaitingKeyframe).isTrue()
            output.awaitDequeue()
            assertThat(first.lifetime).containsExactly("output:31:false", "swap:B").inOrder()

            first.freeInputSlots = 3
            decoder.submitAccessUnit(NEXT_IDR_3)
            val picturePts = first.input.filter { it.flags != CONFIG }.map { it.ptsUs }
            assertThat(picturePts).hasSize(2)
            first.failOutputIndex = 32
            first.failClose = true
            output.ready.addAll(listOf(Output(32, picturePts[0]), Output(33, picturePts[1]), Output(34, 0, CONFIG)))
            output.resume.release()
            worker.join(5_000)
            assertThat(worker.isAlive).isFalse()
            assertThat(first.lifetime).containsExactly(
                "output:31:false", "swap:B", "output:32:false", "output:34:false", "output:33:false", "stop", "release",
            ).inOrder()
            assertThat(decoder.decoderName).isEqualTo("none")
            assertThat(decoder.isAwaitingKeyframe).isTrue()

            decoder.submitAccessUnit(IDR_3)
            val replacement = codecs.opened.last()
            assertThat(replacement.input.map { it.flags }).containsExactly(CONFIG, KEY_FRAME).inOrder()
            replacement.failSwap = true
            decoder.attachSurface(FakeSurface("C"))
            assertThat(replacement.lifetime).containsExactly("swap:C", "stop", "release").inOrder()
            assertThat(decoder.isAwaitingKeyframe).isTrue()

            // A delayed start of either retired worker cannot dequeue from its replacement.
            val newest = codecs.opened.last()
            decoder.reset()
            for (oldWorker in workers.drop(1)) {
                oldWorker.start()
                oldWorker.join(5_000)
                assertThat(oldWorker.isAlive).isFalse()
            }
            assertThat(replacement.outputReads).isEqualTo(0)
            assertThat(newest.outputReads).isEqualTo(0)
            assertThat(newest.lifetime).containsExactly("stop", "release").inOrder()
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun malformedParameterSyntaxAndOutOfRangeSliceIdsCannotOpenTheIdrGate() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        decoder.submitAccessUnit(PPS_3_TO_0)
        // The stop bit takes the place of the mandatory vui_parameters_present_flag.
        decoder.submitAccessUnit(nal(0x67, 0x42, 0xc0, 0x1f, 0xf4, 0xf4))
        decoder.submitAccessUnit(IDR_3)
        assertThat(codec.input).isEmpty()
        assertThat(decoder.isAwaitingKeyframe).isTrue()

        decoder.reset()
        decoder.setFormat(16, 16, 60)
        val next = codecs.opened.last()
        decoder.submitAccessUnit(SPS_0)
        decoder.submitAccessUnit(nal(0x68, 0x26)) // PPS 3 references SPS 0 but has no body.
        decoder.submitAccessUnit(IDR_3)
        assertThat(next.input).isEmpty()
        decoder.submitAccessUnit(PPS_3_TO_0)
        decoder.submitAccessUnit(nal(0x65, 0xb0, 0x08, 0x08, 0x80)) // PPS id 256.
        assertThat(next.input).isEmpty()
        decoder.submitAccessUnit(byteArrayOf(0, 0, 1) + IDR_3.copyOfRange(4, IDR_3.size))
        assertThat(next.input.map { it.flags }).containsExactly(CONFIG, KEY_FRAME).inOrder()
        decoder.reset()
    }

    @Test
    fun truncatedIdrCannotUseTheStopBitToPassThePictureGate() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        decoder.submitAccessUnit(SPS_0)
        decoder.submitAccessUnit(PPS_0_TO_0)

        // The stop bit cannot stand in for a PPS reference, frame_num, or idr_pic_id.
        for (truncated in listOf(nal(0x65, 0xb8), nal(0x65, 0xbc), nal(0x65, 0xb8, 0x40))) {
            decoder.submitAccessUnit(truncated)
            assertThat(codec.input).isEmpty()
            assertThat(decoder.isAwaitingKeyframe).isTrue()
        }

        // SPS 0 now requires twelve frame_num bits instead of four.
        val wideFrameSps = nal(0x67, 0x42, 0xc0, 0x1f, 0x89, 0xd3, 0xc8)
        decoder.submitAccessUnit(wideFrameSps)
        decoder.submitAccessUnit(nal(0x65, 0xb8, 0x40, 0x80))
        assertThat(codec.input).isEmpty()
        assertThat(decoder.isAwaitingKeyframe).isTrue()

        val complete = nal(0x65, 0xb8, 0x00, 0x40, 0x80)
        decoder.submitAccessUnit(complete)
        assertThat(codec.input.map { it.flags to it.bytes }).containsExactly(
            CONFIG to (wideFrameSps + PPS_0_TO_0).toList(), KEY_FRAME to complete.toList(),
        ).inOrder()
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        decoder.reset()
    }

    @Test
    fun malformedInlineParametersCannotFallBackToAnOlderCachedBinding() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        decoder.submitAccessUnit(SPS_0)
        decoder.submitAccessUnit(PPS_3_TO_0)

        decoder.submitAccessUnit(nal(0x68, 0x26) + IDR_3) // Truncated PPS 3 with cached PPS 3 available.
        assertThat(codec.input).isEmpty()
        assertThat(decoder.isAwaitingKeyframe).isTrue()

        val updatedSps = nal(0x67, 0x42, 0xc0, 0x20, 0xf4, 0xf2)
        decoder.submitAccessUnit(updatedSps)
        decoder.submitAccessUnit(IDR_3 + nal(0x67, 0x42, 0xc0, 0x20, 0xf4, 0xf4))
        assertThat(codec.input).isEmpty()
        assertThat(decoder.isAwaitingKeyframe).isTrue()

        decoder.submitAccessUnit(IDR_3)
        assertThat(codec.input.map { it.flags to it.bytes }).containsExactly(
            CONFIG to (updatedSps + PPS_3_TO_0).toList(), KEY_FRAME to IDR_3.toList(),
        ).inOrder()
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        decoder.reset()
    }

    @Test
    fun reversedInlinePairQueuesCanonicalConfigBeforeTheBareIdr() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val shortPps = PPS_3_TO_0.copyOfRange(1, PPS_3_TO_0.size)
        val shortIdr = IDR_3.copyOfRange(1, IDR_3.size)

        decoder.submitAccessUnit(shortPps + SPS_0 + shortIdr)
        assertThat(codec.input.map { it.flags to it.bytes }).containsExactly(
            CONFIG to (SPS_0 + PPS_3_TO_0).toList(), KEY_FRAME to shortIdr.toList(),
        ).inOrder()
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        decoder.reset()
    }

    @Test
    fun negotiatedRoleControlsConfigureQueueAndIdleWaitWithoutRestart() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val decoder = decoder(codecs, workers::add)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60, PlaybackLatencyRole.HIGH)
        assertThat(codecs.selection).containsExactly("create:hardware", "hardware:WITHOUT_LOW_LATENCY").inOrder()
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            assertThat(output.awaitDequeue().timeoutUs).isEqualTo(4_000)
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1 + IDR_3)
            codec.freeInputSlots = 0
            repeat(13) { decoder.submitAccessUnit(P_3) }
            assertThat(decoder.pendingFrames).isEqualTo(13)

            decoder.updateLatencyRole(PlaybackLatencyRole.LOW)
            assertThat(decoder.pendingFrames).isEqualTo(0)
            assertThat(decoder.isAwaitingKeyframe).isTrue()
            assertThat(codecs.opened).hasSize(1)
            output.resume.release()
            assertThat(output.awaitDequeue().timeoutUs).isEqualTo(1_000)
            decoder.submitAccessUnit(IDR_3)
            repeat(11) { decoder.submitAccessUnit(P_3) }
            assertThat(decoder.pendingFrames).isEqualTo(12)
            decoder.submitAccessUnit(P_3)
            assertThat(decoder.pendingFrames).isEqualTo(0)
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }

        decoder.setFormat(16, 16, 60)
        assertThat(codecs.selection.last()).isEqualTo("hardware:WITH_VENDOR_LOW_LATENCY")
        val normal = codecs.opened.last()
        decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1 + IDR_3)
        normal.freeInputSlots = 0
        repeat(13) { decoder.submitAccessUnit(P_3) }
        assertThat(decoder.pendingFrames).isEqualTo(13)
        decoder.reset()
    }

    @Test
    fun confirmedVideoDiscontinuityDropsTheBacklogButKeepsBoundParameters() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val decoder = decoder(codecs, workers::add, now::get)
        var requests = 0
        decoder.onNeedKeyframe = { requests++ }
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
        decoder.submitAccessUnit(IDR_3)
        assertThat(requests).isEqualTo(1)

        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            output.ready.add(Output(40, codec.input.last().ptsUs))
            output.resume.release()
            output.awaitDequeue()
            now.set(30_000)
            output.resume.release()
            output.awaitDequeue()
            assertThat(requests).isEqualTo(1)
            assertThat(decoder.isAwaitingKeyframe).isFalse()

            codec.freeInputSlots = 1
            decoder.submitAccessUnit(P_3)
            val stalePts = codec.input.last().ptsUs
            decoder.submitAccessUnit(P_3)
            assertThat(decoder.pendingFrames).isEqualTo(1)
            decoder.onVideoDiscontinuity()
            assertThat(decoder.pendingFrames).isEqualTo(0)
            assertThat(decoder.isAwaitingKeyframe).isTrue()
            decoder.onVideoDiscontinuity() // New loss before the ordinary request cooldown.
            assertThat(requests).isEqualTo(3)

            output.ready.add(Output(41, stalePts))
            output.resume.release()
            output.awaitDequeue()
            assertThat(codec.outputReleases).containsExactly(40 to true, 41 to false).inOrder()

            codec.freeInputSlots = 2
            decoder.submitAccessUnit(P_3)
            assertThat(codec.input).hasSize(3)
            decoder.submitAccessUnit(NEXT_IDR_3)
            assertThat(codec.input.map { it.bytes }).containsExactly(
                (SPS_1 + PPS_3_TO_1).toList(), IDR_3.toList(), P_3.toList(), NEXT_IDR_3.toList(),
            ).inOrder()
            assertThat(decoder.isAwaitingKeyframe).isFalse()
            assertThat(codecs.opened).hasSize(1)
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun onlyTheMatchingFlushedAttemptConsumesTheRecoveryRequest() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        val surface = FakeSurface()
        decoder.attachSurface(surface)
        decoder.setFormat(16, 16, 60, PlaybackLatencyRole.LOW)
        val codec = codecs.opened.single()
        decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1 + IDR_3)

        decoder.onVideoDiscontinuity()
        val early = checkNotNull(decoder.pendingRecoveryRequest())
        codec.freeInputSlots = 0
        decoder.submitAccessUnit(NEXT_IDR_3)
        assertThat(decoder.pendingRecoveryRequest()).isSameInstanceAs(early)
        codec.freeInputSlots = 2
        decoder.attachSurface(surface)
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        assertThat(decoder.pendingRecoveryRequest()).isNull()

        decoder.onVideoDiscontinuity()
        val current = checkNotNull(decoder.pendingRecoveryRequest())
        decoder.markIdrRequested(early)
        decoder.markIdrRequested() // Untagged flush, such as a touch nudge.
        assertThat(decoder.pendingRecoveryRequest()).isSameInstanceAs(current)
        decoder.markIdrRequested(current)
        assertThat(decoder.pendingRecoveryRequest()).isNull()
        assertThat(decoder.isAwaitingKeyframe).isTrue()

        decoder.submitAccessUnit(IDR_3)
        codec.freeInputSlots = 0
        repeat(13) { decoder.submitAccessUnit(P_3) }
        val overflow = checkNotNull(decoder.pendingRecoveryRequest())
        assertThat(overflow).isNotSameInstanceAs(current)
        assertThat(decoder.pendingFrames).isEqualTo(0)
        decoder.reset()
        decoder.markIdrRequested(overflow)
        assertThat(decoder.pendingRecoveryRequest()).isNull()
    }

    @Test
    fun flushThenAcceptedIdrThenRenderedCallbackCompletesOrdinaryRecoveryOnce() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val decoder = decoder(codecs, workers::add)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            val rendered = checkNotNull(codec.renderedListener) { "decoder did not register a render callback" }
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1 + IDR_3)
            val idrPts = codec.input.last().ptsUs
            decoder.onVideoDiscontinuity()
            val request = checkNotNull(decoder.pendingRecoveryRequest())
            decoder.markIdrRequested(request)
            decoder.submitAccessUnit(IDR_3)

            // None of these is proof that the accepted IDR reached the current picture.
            rendered(idrPts)
            rendered(idrPts)
            rendered(7_000)
            assertThat(decoder.getDebugStats().ordinaryRecoveryCompleted).isFalse()

            decoder.submitAccessUnit(P_3)
            val laterPts = codec.input.last().ptsUs
            assertThat(laterPts).isGreaterThan(idrPts)
            output.ready.addAll(listOf(Output(50, idrPts), Output(51, laterPts)))
            output.resume.release()
            output.awaitDequeue()
            assertThat(codec.outputReleases).containsExactly(50 to false, 51 to true).inOrder()
            assertThat(decoder.getDebugStats().ordinaryRecoveryCompleted).isFalse()
            rendered(laterPts)
            assertThat(decoder.getDebugStats().ordinaryRecoveryCompleted).isTrue()
            assertThat(decoder.getDebugStats().renderedCallbackFrames).isEqualTo(1)
            rendered(laterPts)
            assertThat(decoder.getDebugStats().renderedCallbackFrames).isEqualTo(1)
            decoder.markIdrRequested(request)
            assertThat(decoder.getDebugStats().ordinaryRecoveryCompleted).isTrue()
            decoder.reset()
            assertThat(decoder.getDebugStats().ordinaryRecoveryCompleted).isFalse()
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun preFlushReleaseCannotSatisfyTheAcceptedIdrGate() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val decoder = decoder(codecs, workers::add)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            val rendered = checkNotNull(codec.renderedListener) { "decoder did not register a render callback" }
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1 + IDR_3)
            val preFlushPts = codec.input.last().ptsUs
            output.ready.add(Output(60, preFlushPts))
            output.resume.release()
            output.awaitDequeue()
            assertThat(codec.outputReleases).containsExactly(60 to true)

            decoder.onVideoDiscontinuity()
            val request = checkNotNull(decoder.pendingRecoveryRequest())
            decoder.markIdrRequested(request)

            // The pre-flush release is stale once flushed; its late callback is inert.
            rendered(preFlushPts)
            assertThat(decoder.getDebugStats().renderedCallbackFrames).isEqualTo(0)
            assertThat(decoder.lastFrameElapsedRealtimeMs).isEqualTo(0L)
            assertThat(decoder.getDebugStats().ordinaryRecoveryCompleted).isFalse()

            decoder.submitAccessUnit(IDR_3)
            val acceptedPts = codec.input.last().ptsUs
            assertThat(acceptedPts).isGreaterThan(preFlushPts)
            output.ready.add(Output(61, acceptedPts))
            output.resume.release()
            output.awaitDequeue()
            assertThat(codec.outputReleases).containsExactly(60 to true, 61 to true).inOrder()
            // A stale request from another attempt cannot flush; only the sampled identity counts.
            decoder.markIdrRequested(H264SurfaceDecoder.RecoveryRequest())
            rendered(acceptedPts)
            assertThat(decoder.getDebugStats().ordinaryRecoveryCompleted).isTrue()
            assertThat(decoder.getDebugStats().renderedCallbackFrames).isEqualTo(1)
            decoder.reset()
            assertThat(decoder.getDebugStats().ordinaryRecoveryCompleted).isFalse()
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    private fun decoder(
        codecs: FakeCodecs,
        startOutput: (Thread) -> Unit = {},
        elapsedRealtime: () -> Long = { 10_000L },
    ) = H264SurfaceDecoder(codecs, startOutput, elapsedRealtime, uptimeMillis = elapsedRealtime)

    private fun <T> runOffThread(task: () -> T): FutureTask<T> = FutureTask(task).also {
        Thread(it).apply { isDaemon = true; start() }
    }

    private data class Output(val index: Int, val ptsUs: Long, val flags: Int = 0)

    private data class DequeueCall(val timeoutUs: Long, val holdsDecoder: Boolean)

    private class ParkedOutput(private val decoder: H264SurfaceDecoder, private val worker: Thread) {
        val ready = LinkedBlockingQueue<Output>()
        val resume = Semaphore(0)
        private val calls = LinkedBlockingQueue<DequeueCall>()
        private val closed = AtomicBoolean(false)

        fun dequeue(info: AvcOutputInfo, timeoutUs: Long): Int {
            val holdsDecoder = Thread.holdsLock(decoder)
            if (!closed.get() && Thread.currentThread() === worker && (timeoutUs > 0 || holdsDecoder)) {
                calls.add(DequeueCall(timeoutUs, holdsDecoder))
                if (!resume.tryAcquire(5, SECONDS)) throw IllegalStateException("output resume timed out")
            }
            val output = ready.poll() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
            info.presentationTimeUs = output.ptsUs
            info.flags = output.flags
            return output.index
        }

        fun awaitDequeue(): DequeueCall = checkNotNull(calls.poll(5, SECONDS)) { "output worker did not dequeue" }

        /** Release the worker on both sides of reset: reset blocks until the parked dequeue returns. */
        fun releaseAll() {
            closed.set(true)
            resume.release(16)
        }
    }

    private class FakeSurface(val label: String = "A", private val beforeCheck: () -> Unit = {}) : AvcSurface {
        override val isValid: Boolean
            get() {
                beforeCheck()
                return true
            }
    }

    private class FakeCodecs : AvcCodecFactory {
        var available = listOf(AvcCandidate("hardware", true) { _, _, _ -> true })
        var createFailures = emptySet<String>()
        var rejectConfigure: (String, Phase) -> Boolean = { _, _ -> false }
        val selection = mutableListOf<String>()
        val opened = mutableListOf<FakeCodec>()

        override fun candidates() = available.asSequence()

        override fun createByName(name: String): AvcCodec {
            selection += "create:$name"
            check(name !in createFailures) { "cannot create $name" }
            return FakeCodec(name, this).also(opened::add)
        }

        override fun createByMime(): AvcCodec {
            selection += "create:MIME"
            return FakeCodec("default", this).also(opened::add)
        }
    }

    private data class Input(val bytes: List<Byte>, val ptsUs: Long, val flags: Int)

    private class FakeCodec(override val name: String, private val factory: FakeCodecs) : AvcCodec {
        val input = mutableListOf<Input>()
        val outputReleases = mutableListOf<Pair<Int, Boolean>>()
        val lifetime = mutableListOf<String>()
        var failOutputIndex: Int? = null
        var failClose = false
        var failSwap = false
        var outputReads = 0
        var readOutput: (AvcOutputInfo, Long) -> Int = { _, _ -> MediaCodec.INFO_TRY_AGAIN_LATER }
        var renderedListener: ((Long) -> Unit)? = null
        var freeInputSlots = Int.MAX_VALUE
        var inputCapacity = 4096
        private var inputBuffer = ByteBuffer.allocate(inputCapacity)

        override fun configure(surface: AvcSurface, width: Int, height: Int, fps: Int, phase: Phase) {
            factory.selection += "$name:$phase"
            check(!factory.rejectConfigure(name, phase)) { "configure rejected" }
        }

        override fun start() = Unit

        override fun stop() {
            lifetime += "stop"
            check(!failClose) { "stop rejected" }
        }

        override fun release() {
            lifetime += "release"
            factory.selection += "release:$name"
            check(!failClose) { "release rejected" }
        }

        override fun setOutputSurface(surface: AvcSurface) {
            lifetime += "swap:${(surface as FakeSurface).label}"
            check(!failSwap) { "swap rejected" }
        }
        override fun dequeueInputBuffer(timeoutUs: Long): Int {
            if (freeInputSlots == 0) return MediaCodec.INFO_TRY_AGAIN_LATER
            freeInputSlots--
            return 0
        }

        override fun getInputBuffer(index: Int): ByteBuffer {
            if (inputBuffer.capacity() != inputCapacity) inputBuffer = ByteBuffer.allocate(inputCapacity)
            return inputBuffer
        }

        override fun queueInputBuffer(index: Int, size: Int, presentationTimeUs: Long, flags: Int) {
            val bytes = ByteArray(size)
            inputBuffer.get(0, bytes)
            input += Input(bytes.toList(), presentationTimeUs, flags)
        }

        override fun dequeueOutputBuffer(info: AvcOutputInfo, timeoutUs: Long): Int {
            outputReads++
            return readOutput(info, timeoutUs)
        }

        override fun releaseOutputBuffer(index: Int, render: Boolean) {
            outputReleases += index to render
            lifetime += "output:$index:$render"
            check(index != failOutputIndex) { "output release rejected" }
        }

        override fun setFrameRenderedListener(listener: ((presentationTimeUs: Long) -> Unit)?) {
            renderedListener = listener
        }
    }

    private companion object {
        const val CONFIG = MediaCodec.BUFFER_FLAG_CODEC_CONFIG
        const val KEY_FRAME = MediaCodec.BUFFER_FLAG_KEY_FRAME

        // 16x16 baseline SPSes with IDs 0 and 1; the update raises level_idc on ID 1.
        val SPS_0 = nal(0x67, 0x42, 0xc0, 0x1f, 0xf4, 0xf2)
        val SPS_1 = nal(0x67, 0x42, 0xc0, 0x1f, 0x5d, 0x3c, 0x80)
        val SPS_1_UPDATE = nal(0x67, 0x42, 0xc0, 0x20, 0x5d, 0x3c, 0x80)
        val PPS_0_TO_0 = nal(0x68, 0xce, 0x3c, 0x80)
        val PPS_3_TO_1 = nal(0x68, 0x22, 0x38, 0xf2)
        val PPS_3_TO_0 = nal(0x68, 0x24, 0xe3, 0xc8)
        val IDR_3 = nal(0x65, 0xb2, 0x04, 0x20)
        val NEXT_IDR_3 = nal(0x65, 0xb2, 0x02, 0x10)
        val P_3 = nal(0x41, 0xc8, 0x10, 0x80)

        fun nal(vararg payload: Int) = byteArrayOf(0, 0, 0, 1) + payload.map(Int::toByte).toByteArray()
    }
}
