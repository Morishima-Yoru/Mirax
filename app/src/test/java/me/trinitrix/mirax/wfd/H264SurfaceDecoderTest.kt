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
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.H264LowLatencyConfigurePolicy.Phase
import org.junit.Test

class H264SurfaceDecoderTest {
    @Test
    fun initialSurfaceAttachDoesNotRequestRedundantKeyframe() {
        val codecs = FakeCodecs()
        var requests = 0
        val decoder = decoder(codecs)
        decoder.onNeedKeyframe = { requests++ }
        decoder.setFormat(16, 16, 60)
        assertThat(codecs.opened).isEmpty()

        decoder.attachSurface(FakeSurface())
        assertThat(requests).isEqualTo(0)
        val codec = codecs.opened.single()
        decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1 + IDR_3)
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        assertThat(requests).isEqualTo(0)
        assertThat(codec.input.map { it.flags }).containsExactly(KEY_FRAME)
        decoder.reset()
    }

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
        vsyncPoster: VsyncPoster = ImmediateVsyncPoster,
        deadlineSource: VsyncDeadlineSource? = null,
        nanoTime: () -> Long = { 0L },
        telemetry: PlaybackTelemetry = PlaybackTelemetry(),
        infoLogger: ((String) -> Unit)? = null,
    ) = H264SurfaceDecoder(
        codecs,
        startOutput,
        elapsedRealtime,
        uptimeMillis = elapsedRealtime,
        vsyncPoster = vsyncPoster,
        deadlineSource = deadlineSource,
        nanoTime = nanoTime,
        telemetry = telemetry,
        infoLogger = infoLogger,
    )

    @Test
    fun immediatePathReleasesNewestInOnePassAndCountsDroppedFrames() {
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
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            decoder.submitAccessUnit(P_3)
            val pictures = codec.input.filter { it.flags != CONFIG }
            output.block = false
            output.ready.addAll(listOf(Output(21, pictures[0].ptsUs), Output(22, pictures[1].ptsUs)))
            now.set(10_050L)
            output.resume.release()
            output.waitUntil { decoder.getDebugStats().framesDecoded == 2L }
            assertThat(codec.outputReleases).containsExactly(21 to false, 22 to true).inOrder()
            assertThat(codec.outputReleases.count { it.second }).isEqualTo(1)
            val stats = decoder.getDebugStats()
            assertThat(stats.framesDropped).isEqualTo(1)
            assertThat(stats.submitToFrameMs).isEqualTo(50)
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun timestampedVsyncSchedulesIncreasingDeadlinesAndCountsCallbacksAsRendered() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val nowNanos = AtomicLong(1_000_000_000L)
        val deadlines = FakeDeadlineSource(1_010_000_000L, 1_010_000_000L, 1_030_000_000L)
        val decoder = decoder(
            codecs,
            workers::add,
            now::get,
            deadlineSource = deadlines,
            nanoTime = nowNanos::get,
        )
        decoder.setTimestampedVsyncEnabled(true)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val rendered = checkNotNull(codec.renderedListener)
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            val firstPts = codec.input.last().ptsUs
            output.block = false
            output.ready.add(Output(31, firstPts))
            output.resume.release()
            output.waitUntil { decoder.getDebugStats().framesDecoded == 1L }
            assertThat(codec.timedReleases).containsExactly(31 to 1_010_000_000L)
            assertThat(codec.outputReleases).isEmpty()
            // Scheduled is not rendered until the frame-rendered callback arrives.
            assertThat(decoder.lastFrameElapsedRealtimeMs).isEqualTo(0L)
            assertThat(decoder.getDebugStats().renderedCallbackFrames).isEqualTo(0)
            rendered(firstPts)
            assertThat(decoder.getDebugStats().renderedCallbackFrames).isEqualTo(1)
            assertThat(decoder.lastFrameElapsedRealtimeMs).isEqualTo(10_000L)

            // A duplicate deadline cannot schedule two pictures; it falls back to immediate release.
            decoder.submitAccessUnit(P_3)
            val secondPts = codec.input.last().ptsUs
            output.ready.add(Output(32, secondPts))
            output.waitUntil { decoder.getDebugStats().framesDecoded == 2L }
            assertThat(codec.outputReleases).containsExactly(32 to true)
            assertThat(codec.timedReleases).hasSize(1)

            // A strictly later deadline schedules again.
            decoder.submitAccessUnit(P_3)
            val thirdPts = codec.input.last().ptsUs
            output.ready.add(Output(33, thirdPts))
            output.waitUntil { decoder.getDebugStats().framesDecoded == 3L }
            assertThat(codec.timedReleases.last()).isEqualTo(33 to 1_030_000_000L)
            rendered(thirdPts)
            assertThat(decoder.getDebugStats().renderedCallbackFrames).isEqualTo(2)
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun timestampedVsyncFallsBackToImmediateWhenDeadlineIsUnavailableOrTooClose() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val deadlines = FakeDeadlineSource(null, 1_000_500_000L)
        val decoder = decoder(
            codecs,
            workers::add,
            now::get,
            deadlineSource = deadlines,
            nanoTime = { 1_000_000_000L },
        )
        decoder.setTimestampedVsyncEnabled(true)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            output.block = false
            output.ready.add(Output(41, codec.input.last().ptsUs))
            output.resume.release()
            output.waitUntil { decoder.getDebugStats().framesDecoded == 1L }
            assertThat(codec.outputReleases).containsExactly(41 to true)
            decoder.submitAccessUnit(P_3)
            output.ready.add(Output(42, codec.input.last().ptsUs))
            output.waitUntil { decoder.getDebugStats().framesDecoded == 2L }
            assertThat(codec.outputReleases).containsExactly(41 to true, 42 to true).inOrder()
            assertThat(codec.timedReleases).isEmpty()
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun statsLineKeepsLegacyPrefixAndAppendsTelemetryFields() {
        val codecs = FakeCodecs()
        val logs = mutableListOf<String>()
        val now = AtomicLong(10_000)
        val telemetry = PlaybackTelemetry()
        val decoder = decoder(codecs, elapsedRealtime = now::get, telemetry = telemetry, infoLogger = logs::add)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
        decoder.submitAccessUnit(IDR_3)
        telemetry.recordEviction(audio = false)
        telemetry.recordEviction(audio = true)
        telemetry.recordPlayoutDepthMs(42L)
        telemetry.recordPesCompletion(unbounded = true, completionMs = 33L)
        telemetry.recordPesCompletion(unbounded = false, completionMs = 5L)
        telemetry.recordBitrateCap(16_000_000L, "poor_loss")
        telemetry.recordIdrReason("soft_stall")
        telemetry.recordIdrToKeyframeMs(77L)
        now.set(12_000L)
        decoder.submitAccessUnit(P_3)

        val stats = logs.filter { it.startsWith("[DEBUG-a4f2] stats ") }.last()
        val legacyPrefix = Regex(
            "^\\[DEBUG-a4f2] stats where=\\w+ out=\\d+ in=\\d+ pending=\\d+ awaitIdr=(?:true|false) " +
                "fps=\\d+ bitrate_kbps=\\d+ submit_to_frame_ms=\\d+ size=\\d+x\\d+@\\d+ ",
        )
        assertThat(legacyPrefix.containsMatchIn(stats)).isTrue()
        assertThat(stats).contains(
            "video_evictions=1 audio_evictions=1 playout_depth_ms=42 pes_unbounded=1 " +
                "pes_complete_ms=33 cap_target_bps=16000000 cap_reason=poor_loss " +
                "idr_reason=soft_stall idr_to_keyframe_ms=77 timestamped_vsync=false " +
                "submit_to_frame_basis=release",
        )
    }

    @Test
    fun timestampedScheduleMarksSubmitToFrameBasisAsSchedule() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val logs = mutableListOf<String>()
        val deadlines = FakeDeadlineSource(1_010_000_000L)
        val decoder = decoder(
            codecs,
            workers::add,
            now::get,
            deadlineSource = deadlines,
            nanoTime = { 1_000_000_000L },
            infoLogger = logs::add,
        )
        decoder.setTimestampedVsyncEnabled(true)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            output.block = false
            output.ready.add(Output(71, codec.input.last().ptsUs))
            output.resume.release()
            output.waitUntil { decoder.getDebugStats().framesDecoded == 1L }
            now.set(12_000L)
            decoder.submitAccessUnit(P_3)
            val stats = logs.filter { it.startsWith("[DEBUG-a4f2] stats ") }.last()
            assertThat(stats).contains("timestamped_vsync=true submit_to_frame_basis=schedule")
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun decoderStartLogIncludesSelectionAndLowLatencyDiagnostics() {
        val codecs = FakeCodecs().apply {
            available = listOf(
                AvcCandidate("rejected", true) { _, _, _ -> false },
                AvcCandidate("chosen", true) { _, _, _ -> true },
            )
        }
        val logs = mutableListOf<String>()
        val decoder = decoder(codecs, infoLogger = logs::add)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        assertThat(logs).containsExactly(
            "decoder started chosen 16x16@60 lowLatency=vendor priority=realtime source=hardware " +
                "low_latency_phase=WITH_VENDOR_LOW_LATENCY low_latency_keys=vdec-lowlatency=1 " +
                "rejected=rejected:unsupported_size_rate",
        )

        val fallbackCodecs = FakeCodecs().apply {
            available = listOf(AvcCandidate("rejected", true) { _, _, _ -> false })
        }
        val fallbackLogs = mutableListOf<String>()
        val fallback = decoder(fallbackCodecs, infoLogger = fallbackLogs::add)
        fallback.attachSurface(FakeSurface())
        fallback.setFormat(16, 16, 60)
        assertThat(fallbackLogs).contains(
            "no verified hardware decoder created; using MIME fallback " +
                "hardware_candidates=1 rejected=rejected:unsupported_size_rate",
        )
        assertThat(fallbackLogs).contains(
            "decoder started default 16x16@60 lowLatency=vendor priority=realtime source=mime_fallback " +
                "low_latency_phase=WITH_VENDOR_LOW_LATENCY low_latency_keys=vdec-lowlatency=1 " +
                "rejected=rejected:unsupported_size_rate",
        )
    }

    @Test
    fun touchToFrameLogsOnlyForFreshRenderedFramesAndKeepsThrottle() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val logs = mutableListOf<String>()
        val decoder = decoder(codecs, workers::add, now::get, infoLogger = logs::add)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            output.block = false
            output.ready.add(Output(51, codec.input.last().ptsUs))
            output.resume.release()
            output.waitUntil { decoder.getDebugStats().framesDecoded == 1L }

            // A stale timestamp beyond the 250 ms freshness bound is ignored.
            decoder.lastTouchElapsedRealtimeMs = 9_700L
            decoder.submitAccessUnit(P_3)
            output.ready.add(Output(52, codec.input.last().ptsUs))
            output.waitUntil { decoder.getDebugStats().framesDecoded == 2L }
            assertThat(logs.none { it.startsWith("touch_to_frame_ms=") }).isTrue()

            decoder.lastTouchElapsedRealtimeMs = 10_000L
            decoder.submitAccessUnit(P_3)
            output.ready.add(Output(53, codec.input.last().ptsUs))
            output.waitUntil { decoder.getDebugStats().framesDecoded == 3L }
            assertThat(logs.filter { it.startsWith("touch_to_frame_ms=") })
                .containsExactly("touch_to_frame_ms=0")

            now.set(10_100L)
            decoder.lastTouchElapsedRealtimeMs = 10_100L
            decoder.submitAccessUnit(P_3)
            output.ready.add(Output(54, codec.input.last().ptsUs))
            output.waitUntil { decoder.getDebugStats().framesDecoded == 4L }
            assertThat(logs.filter { it.startsWith("touch_to_frame_ms=") }).hasSize(1)

            now.set(10_200L)
            decoder.submitAccessUnit(P_3)
            output.ready.add(Output(55, codec.input.last().ptsUs))
            output.waitUntil { decoder.getDebugStats().framesDecoded == 5L }
            assertThat(logs.filter { it.startsWith("touch_to_frame_ms=") })
                .containsExactly("touch_to_frame_ms=0", "touch_to_frame_ms=100").inOrder()
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun droppedPictureDoesNotConsumeTouchTimestamp() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val logs = mutableListOf<String>()
        val decoder = decoder(codecs, workers::add, now::get, infoLogger = logs::add)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            decoder.submitAccessUnit(P_3)
            val pictures = codec.input.filter { it.flags != CONFIG }
            decoder.lastTouchElapsedRealtimeMs = 10_000L
            output.block = false
            output.ready.addAll(listOf(Output(61, pictures[0].ptsUs), Output(62, pictures[1].ptsUs)))
            output.resume.release()
            output.waitUntil { decoder.getDebugStats().framesDecoded == 2L }
            assertThat(codec.outputReleases).containsExactly(61 to false, 62 to true).inOrder()
            assertThat(decoder.getDebugStats().framesDropped).isEqualTo(1)
            assertThat(logs.filter { it.startsWith("touch_to_frame_ms=") })
                .containsExactly("touch_to_frame_ms=0")
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun withheldVsyncHoldsNewestUntilTickAndIgnoresEmptyDuplicateTicks() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val vsync = FakeVsync()
        val decoder = decoder(codecs, workers::add, now::get, vsync)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            decoder.submitAccessUnit(P_3)
            val pictures = codec.input.filter { it.flags != CONFIG }
            assertThat(pictures).hasSize(2)
            now.set(10_200L)
            output.ready.addAll(listOf(
                Output(21, pictures[0].ptsUs), Output(22, pictures[1].ptsUs),
                Output(23, pictures[1].ptsUs, CONFIG), Output(24, 0),
            ))
            output.block = false
            output.resume.release()
            output.waitUntil { codec.outputReleases.size == 3 && vsync.posts == 1 }
            assertThat(codec.outputReleases).containsExactly(21 to false, 23 to false, 24 to false).inOrder()
            vsync.fire()
            assertThat(codec.outputReleases).containsExactly(
                21 to false, 23 to false, 24 to false, 22 to true,
            ).inOrder()
            vsync.fire()
            assertThat(codec.outputReleases).hasSize(4)
            assertThat(decoder.getDebugStats().framesDecoded).isEqualTo(2)
            assertThat(decoder.getDebugStats().submitToFrameMs).isEqualTo(200)
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun repeatedAttachOfSameSurfaceStillReleasesHeldFrameForRender() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val vsync = FakeVsync()
        val decoder = decoder(codecs, workers::add, now::get, vsync)
        val surface = FakeSurface()
        decoder.attachSurface(surface)
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            decoder.submitAccessUnit(P_3)
            val pictures = codec.input.filter { it.flags != CONFIG }
            output.block = false
            output.ready.add(Output(31, pictures[0].ptsUs))
            output.resume.release()
            output.waitUntil { vsync.posts == 1 }
            decoder.attachSurface(surface)
            vsync.fireFrame()
            assertThat(codec.outputReleases).containsExactly(31 to true).inOrder()
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun vsyncUnavailableDropsHeldFrameOnceAndNextOutputRearms() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val vsync = FakeVsync()
        val decoder = decoder(codecs, workers::add, now::get, vsync)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            decoder.submitAccessUnit(P_3)
            val pictures = codec.input.filter { it.flags != CONFIG }
            output.block = false
            output.ready.add(Output(41, pictures[0].ptsUs))
            output.resume.release()
            output.waitUntil { vsync.posts == 1 }
            assertThat(codec.outputReleases).isEmpty()
            vsync.fireUnavailable()
            assertThat(codec.outputReleases).containsExactly(41 to false).inOrder()

            output.ready.add(Output(42, pictures[1].ptsUs))
            output.waitUntil { vsync.posts == 2 }
            vsync.fireFrame()
            assertThat(codec.outputReleases).containsExactly(41 to false, 42 to true).inOrder()
            assertThat(decoder.getDebugStats().framesDecoded).isEqualTo(2)
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun resetAndSwapDiscardHeldVsyncOnceBeforeStopOrSwapAndStaleTicksStayInert() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val vsync = FakeVsync()
        val decoder = decoder(codecs, workers::add, now::get, vsync)
        val first = FakeSurface("A")
        decoder.attachSurface(first)
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            decoder.submitAccessUnit(P_3)
            val pictures = codec.input.filter { it.flags != CONFIG }
            output.block = false
            output.ready.add(Output(51, pictures[0].ptsUs))
            output.resume.release()
            output.waitUntil { vsync.posts == 1 }
            assertThat(codec.outputReleases).isEmpty()
            codec.lifetime.clear()
            decoder.attachSurface(FakeSurface("B"))
            assertThat(codec.outputReleases).containsExactly(51 to false).inOrder()
            assertThat(codec.lifetime).containsExactly("output:51:false", "swap:B").inOrder()
            val oldTick = vsync.frames.removeFirst()
            oldTick()
            assertThat(codec.outputReleases).hasSize(1)

            output.ready.add(Output(52, pictures[1].ptsUs))
            output.waitUntil { vsync.posts == 2 }
            assertThat(codec.outputReleases).containsExactly(51 to false).inOrder()
            decoder.reset()
            assertThat(codec.outputReleases).containsExactly(51 to false, 52 to false).inOrder()
            assertThat(codec.lifetime).containsExactly(
                "output:51:false", "swap:B", "output:52:false", "stop", "release",
            ).inOrder()
            vsync.frames.toList().forEach { it() }
            assertThat(codec.outputReleases).hasSize(2)
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun vsyncReleaseThrowIsAttemptedOnceAndOldSurfaceCallbackStaysFencedAcrossSurfaceEpochs() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val decoder = decoder(codecs, workers::add, now::get)
        var requests = 0
        decoder.onNeedKeyframe = { requests++ }
        val surfaceA = FakeSurface("A")
        decoder.attachSurface(surfaceA)
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val rendered = checkNotNull(codec.renderedListener)
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            val idrPts = codec.input.last().ptsUs
            output.block = false
            output.ready.add(Output(61, idrPts))
            output.resume.release()
            output.waitUntil { codec.outputReleases.isNotEmpty() }
            assertThat(codec.outputReleases).containsExactly(61 to true).inOrder()
            // A -> B -> A surface switches invalidate old panel callback evidence.
            decoder.attachSurface(FakeSurface("B"))
            decoder.attachSurface(surfaceA)
            rendered(idrPts)
            assertThat(decoder.getDebugStats().renderedCallbackFrames).isEqualTo(0)
            assertThat(decoder.lastFrameElapsedRealtimeMs).isEqualTo(0L)

            decoder.submitAccessUnit(P_3)
            val pPts = codec.input.last().ptsUs
            output.ready.add(Output(62, pPts))
            output.waitUntil { decoder.getDebugStats().framesDecoded == 2L }
            rendered(pPts)
            assertThat(decoder.getDebugStats().renderedCallbackFrames).isEqualTo(1)

            // A throwing tick release retires the lease once and never repeats the slot.
            decoder.submitAccessUnit(P_3)
            val badPts = codec.input.last().ptsUs
            codec.failOutputIndex = 63
            output.ready.add(Output(63, badPts))
            output.waitUntil { codec.outputReleases.contains(63 to true) }
            // decoderName already hides an outputFailed lease; wait for the drain
            // thread to stop the codec and set the keyframe gate before asserting.
            output.waitUntil { decoder.decoderName == "none" && decoder.isAwaitingKeyframe }
            assertThat(codec.outputReleases.count { it.first == 63 }).isEqualTo(1)
            assertThat(decoder.isAwaitingKeyframe).isTrue()
            assertThat(codec.lifetime.count { it == "stop" }).isEqualTo(1)
            assertThat(codec.lifetime.count { it == "release" }).isEqualTo(1)
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun withheldTickHardRecoveryAt1500msWithoutNewerPictureProgress() {
        val codecs = FakeCodecs()
        val workers = mutableListOf<Thread>()
        val now = AtomicLong(10_000)
        val vsync = FakeVsync()
        var requests = 0
        val decoder = decoder(codecs, workers::add, now::get, vsync)
        decoder.onNeedKeyframe = { requests++ }
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(16, 16, 60)
        val codec = codecs.opened.single()
        val worker = workers.single()
        val output = ParkedOutput(decoder, worker)
        codec.readOutput = output::dequeue
        worker.start()
        try {
            output.awaitDequeue()
            decoder.submitAccessUnit(SPS_1 + PPS_3_TO_1)
            decoder.submitAccessUnit(IDR_3)
            val idrPts = codec.input.last().ptsUs
            output.ready.add(Output(30, idrPts))
            output.block = false
            output.resume.release()
            output.waitUntil { vsync.posts == 1 }
            assertThat(codec.outputReleases).isEmpty()
            synchronized(decoder) { requests = 0 }

            repeat(6) { decoder.submitAccessUnit(P_3) }
            now.set(11_499L)
            Thread.sleep(60)
            assertThat(requests).isEqualTo(0)
            assertThat(decoder.isAwaitingKeyframe).isFalse()
            now.set(11_500L)
            assertThat(output.waitFor { requests == 1 }).isTrue()
            assertThat(requests).isEqualTo(1)
            assertThat(decoder.isAwaitingKeyframe).isTrue()
            // A late tick against the recovered pipeline does not reset the IDR gate.
            vsync.fire()
            assertThat(decoder.isAwaitingKeyframe).isTrue()
        } finally {
            output.releaseAll()
            decoder.reset()
            output.releaseAll()
            worker.join(5_000)
        }
    }

    @Test
    fun runtimeModeTransitionRetiresCodecOnceAndRequiresMatchingCleanIdr() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        val formats = mutableListOf<Triple<Int, Int, Int>>()
        decoder.onFormat = { w, h, f -> formats.add(Triple(w, h, f)) }
        var requests = 0
        decoder.onNeedKeyframe = { requests++ }
        val offered = setOf(VideoMode(192, 144, 60), VideoMode(48, 32, 60), VideoMode(192, 144, 30))
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(192, 144, 60, null) { it in offered }
        val first = codecs.opened.single()
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(0, 12, 9, 1, 120) + AvcModeFixtures.pps(0, 0) +
                AvcModeFixtures.slice(0, true),
        )
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        first.freeInputSlots = 0
        decoder.submitAccessUnit(AvcModeFixtures.slice(0, false))
        assertThat(decoder.pendingFrames).isEqualTo(1)
        first.freeInputSlots = Int.MAX_VALUE
        formats.clear()
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(1, 3, 2, 1, 120) + AvcModeFixtures.pps(1, 1) +
                AvcModeFixtures.slice(1, false),
        )
        assertThat(decoder.inputWidth).isEqualTo(48)
        assertThat(decoder.inputHeight).isEqualTo(32)
        assertThat(decoder.isAwaitingKeyframe).isTrue()
        assertThat(decoder.pendingFrames).isEqualTo(0)
        assertThat(requests).isEqualTo(1)
        assertThat(first.lifetime).containsExactly("stop", "release").inOrder()
        assertThat(formats).containsExactly(Triple(48, 32, 60)).inOrder()
        assertThat(codecs.opened).hasSize(1)

        // An old-mode IDR cannot bounce the mode or open the gate while the new mode awaits its IDR.
        decoder.submitAccessUnit(AvcModeFixtures.slice(0, true))
        assertThat(decoder.inputFps).isEqualTo(60)
        assertThat(decoder.isAwaitingKeyframe).isTrue()
        assertThat(codecs.opened).hasSize(1)
        assertThat(requests).isEqualTo(1)

        decoder.submitAccessUnit(
            AvcModeFixtures.sps(1, 3, 2, 1, 120) + AvcModeFixtures.pps(1, 1) +
                AvcModeFixtures.slice(1, true),
        )
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        assertThat(codecs.opened).hasSize(2)
        val second = codecs.opened.last()
        assertThat(second.input.map { it.flags }).containsExactly(KEY_FRAME).inOrder()
        assertThat(second.configured).containsExactly(Triple(48, 32, 60)).inOrder()
    }

    @Test
    fun sameSizeHzChangeSwitchesOnVerifiedBoundNonIdrAndWaitsForMatchingIdr() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        val formats = mutableListOf<Triple<Int, Int, Int>>()
        decoder.onFormat = { w, h, f -> formats.add(Triple(w, h, f)) }
        var requests = 0
        decoder.onNeedKeyframe = { requests++ }
        val offered = setOf(VideoMode(192, 144, 60), VideoMode(192, 144, 30))
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(192, 144, 60, null) { it in offered }
        val first = codecs.opened.single()
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(0, 12, 9, 1000, 120_000) + AvcModeFixtures.pps(0, 0) +
                AvcModeFixtures.slice(0, true),
        )
        formats.clear()
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(1, 12, 9, 1000, 60_000) + AvcModeFixtures.pps(1, 1) +
                AvcModeFixtures.slice(1, false),
        )
        assertThat(decoder.inputWidth).isEqualTo(192)
        assertThat(decoder.inputHeight).isEqualTo(144)
        assertThat(decoder.inputFps).isEqualTo(30)
        assertThat(decoder.isAwaitingKeyframe).isTrue()
        assertThat(requests).isEqualTo(1)
        assertThat(formats).containsExactly(Triple(192, 144, 30)).inOrder()
        assertThat(first.lifetime).containsExactly("stop", "release").inOrder()

        // New-mode IDR continues into a fresh codec configured for the new mode.
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(1, 12, 9, 1000, 60_000) + AvcModeFixtures.pps(1, 1) +
                AvcModeFixtures.slice(1, true),
        )
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        val second = codecs.opened.last()
        assertThat(second.input.map { it.flags }).containsExactly(KEY_FRAME).inOrder()
        assertThat(second.configured).containsExactly(Triple(192, 144, 30)).inOrder()
    }

    @Test
    fun rejectedTimingUnofferedTargetDistanceAndUnreferencedSpsLeaveModeWithoutModeIdr() {
        // 60.4 fps: timing present but unverifiable, same geometry.
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        var requests = 0
        decoder.onNeedKeyframe = { requests++ }
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(192, 144, 60, null) { true }
        val codec = codecs.opened.single()
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(0, 12, 9, 1000, 120_000) + AvcModeFixtures.pps(0, 0) +
                AvcModeFixtures.slice(0, true),
        )
        requests = 0
        val queuedBefore = codec.input.size
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(1, 12, 9, 5, 604) + AvcModeFixtures.pps(1, 1) +
                AvcModeFixtures.slice(1, false),
        )
        assertThat(decoder.inputFps).isEqualTo(60)
        assertThat(requests).isEqualTo(0)
        assertThat(codec.lifetime).isEmpty()
        assertThat(codec.input.size).isEqualTo(queuedBefore)

        // Unoffered changed geometry with verified timing.
        decoder.setFormat(192, 144, 60, null) { it == VideoMode(192, 144, 60) }
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(2, 3, 2, 1, 120) + AvcModeFixtures.pps(2, 2) +
                AvcModeFixtures.slice(2, false),
        )
        assertThat(decoder.inputWidth).isEqualTo(192)
        assertThat(decoder.inputHeight).isEqualTo(144)
        assertThat(requests).isEqualTo(0)
        assertThat(codec.lifetime).isEmpty()

        // Level 5.1 macroblock-rate overflow at verified 60 Hz.
        decoder.setFormat(192, 144, 60, null) { true }
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(3, 128, 144, 1, 120) + AvcModeFixtures.pps(3, 3) +
                AvcModeFixtures.slice(3, false),
        )
        assertThat(decoder.inputWidth).isEqualTo(192)
        assertThat(requests).isEqualTo(0)

        // Damaged bound picture with changed SPS: no switch, no mode-driven IDR.
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(4, 3, 2, 1, 120) + AvcModeFixtures.pps(4, 4) +
                byteArrayOf(0, 0, 0, 1, 0x65),
        )
        assertThat(decoder.inputWidth).isEqualTo(192)
        assertThat(requests).isEqualTo(0)

        // Unreferenced standalone changed SPS is not a picture.
        decoder.submitAccessUnit(AvcModeFixtures.sps(5, 3, 2, 1, 120))
        assertThat(decoder.inputWidth).isEqualTo(192)
        assertThat(requests).isEqualTo(0)
        assertThat(codec.lifetime).isEmpty()

        // Same geometry without timing preserves the unchanged mode and queues the picture.
        decoder.setFormat(192, 144, 60, null) { true }
        val beforeNoTiming = codec.input.size
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(6, 12, 9) + AvcModeFixtures.pps(6, 6) +
                AvcModeFixtures.slice(6, false),
        )
        assertThat(decoder.inputFps).isEqualTo(60)
        assertThat(decoder.inputWidth).isEqualTo(192)
        assertThat(requests).isEqualTo(0)
        assertThat(codec.input.size).isGreaterThan(beforeNoTiming)
    }

    @Test
    fun withoutOfferValidatorAndOver60HzChangedTriplesNeverSwitchOrRequestModeIdr() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        var requests = 0
        decoder.onNeedKeyframe = { requests++ }
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(192, 144, 60)
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(0, 12, 9, 1000, 120_000) + AvcModeFixtures.pps(0, 0) +
                AvcModeFixtures.slice(0, true),
        )
        requests = 0
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(1, 3, 2, 1, 120) + AvcModeFixtures.pps(1, 1) +
                AvcModeFixtures.slice(1, false),
        )
        assertThat(decoder.inputWidth).isEqualTo(192)
        assertThat(decoder.inputFps).isEqualTo(60)
        assertThat(requests).isEqualTo(0)

        decoder.setFormat(192, 144, 60, null) { true }
        // 120 Hz verified VUI exceeds the same-PLAY runtime limit of 60.
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(2, 12, 9, 1, 240) + AvcModeFixtures.pps(2, 2) +
                AvcModeFixtures.slice(2, false),
        )
        assertThat(decoder.inputWidth).isEqualTo(192)
        assertThat(decoder.inputFps).isEqualTo(60)
        assertThat(requests).isEqualTo(0)
    }

    @Test
    fun runtimeGeometryChangeWithoutVuiAdoptsM4SelectedModeAndRecoversOnIdr() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        val formats = mutableListOf<Triple<Int, Int, Int>>()
        decoder.onFormat = { w, h, f -> formats.add(Triple(w, h, f)) }
        var requests = 0
        decoder.onNeedKeyframe = { requests++ }
        val offered = setOf(VideoMode(192, 144, 60), VideoMode(48, 32, 30))
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(
            192, 144, 60, null,
            resolveRuntimeMode = { w, h -> if (w == 48 && h == 32) VideoMode(48, 32, 30) else null },
        ) { it in offered }
        val first = codecs.opened.single()
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(0, 12, 9, 1000, 120_000) + AvcModeFixtures.pps(0, 0) +
                AvcModeFixtures.slice(0, true),
        )
        formats.clear()
        // Windows omits VUI timing; the SPS changes geometry without an IDR flag.
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(1, 3, 2) + AvcModeFixtures.pps(1, 1) +
                AvcModeFixtures.slice(1, false),
        )
        assertThat(decoder.inputWidth).isEqualTo(48)
        assertThat(decoder.inputHeight).isEqualTo(32)
        assertThat(decoder.inputFps).isEqualTo(30)
        assertThat(decoder.isAwaitingKeyframe).isTrue()
        assertThat(requests).isEqualTo(1)
        assertThat(formats).containsExactly(Triple(48, 32, 30)).inOrder()
        assertThat(first.lifetime).containsExactly("stop", "release").inOrder()

        decoder.submitAccessUnit(
            AvcModeFixtures.sps(1, 3, 2) + AvcModeFixtures.pps(1, 1) +
                AvcModeFixtures.slice(1, true),
        )
        assertThat(decoder.isAwaitingKeyframe).isFalse()
        val second = codecs.opened.last()
        assertThat(second.input.map { it.flags }).containsExactly(KEY_FRAME).inOrder()
        assertThat(second.configured).containsExactly(Triple(48, 32, 30)).inOrder()
        decoder.reset()
    }

    @Test
    fun runtimeGeometryChangeWithoutVuiAndWithoutM4SelectionStaysDropped() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(192, 144, 60, null) { true }
        val first = codecs.opened.single()
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(0, 12, 9, 1000, 120_000) + AvcModeFixtures.pps(0, 0) +
                AvcModeFixtures.slice(0, true),
        )
        val queuedBefore = first.input.size
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(1, 3, 2) + AvcModeFixtures.pps(1, 1) +
                AvcModeFixtures.slice(1, false),
        )
        assertThat(decoder.inputWidth).isEqualTo(192)
        assertThat(decoder.inputHeight).isEqualTo(144)
        assertThat(first.input.size).isEqualTo(queuedBefore)
        assertThat(first.lifetime).isEmpty()
        decoder.reset()
    }

    @Test
    fun coldStartupAbsentTimingBorrowsNegotiatedHzForAllowedOfferedGeometry() {
        val codecs = FakeCodecs()
        val decoder = decoder(codecs)
        decoder.attachSurface(FakeSurface())
        decoder.setFormat(192, 144, 60, null) { it == VideoMode(48, 32, 60) }
        decoder.submitAccessUnit(
            AvcModeFixtures.sps(0, 3, 2) + AvcModeFixtures.pps(0, 0) + AvcModeFixtures.slice(0, true),
        )
        assertThat(decoder.inputWidth).isEqualTo(48)
        assertThat(decoder.inputHeight).isEqualTo(32)
        assertThat(decoder.inputFps).isEqualTo(60)
        assertThat(codecs.opened).hasSize(2)
        assertThat(codecs.opened.last().input.map { it.flags }).containsExactly(KEY_FRAME).inOrder()
        assertThat(codecs.opened.last().configured).containsExactly(Triple(48, 32, 60)).inOrder()
    }

    private class FakeDeadlineSource(vararg deadlines: Long?) : VsyncDeadlineSource {
        private val values = ArrayDeque(deadlines.toList())

        override fun nextDeadlineNanos(): Long? = if (values.isEmpty()) null else values.removeFirst()
    }

    private class FakeVsync : VsyncPoster {
        val frames = ArrayDeque<() -> Unit>()
        val unavailable = ArrayDeque<() -> Unit>()
        var posts = 0
        override fun postOnce(onFrame: () -> Unit, onUnavailable: () -> Unit) {
            posts++
            frames.addLast(onFrame)
            unavailable.addLast(onUnavailable)
        }

        fun fire() {
            val next = frames.removeFirstOrNull()
            if (next != null) next() else unavailable.removeFirstOrNull()?.invoke()
        }

        fun fireFrame() {
            unavailable.removeFirstOrNull()
            val next = requireNotNull(frames.removeFirstOrNull()) { "no frame tick" }
            next()
        }

        fun fireUnavailable() {
            frames.removeFirstOrNull()
            val next = requireNotNull(unavailable.removeFirstOrNull()) { "no unavailable tick" }
            next()
        }
    }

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
        @Volatile var block = true

        fun dequeue(info: AvcOutputInfo, timeoutUs: Long): Int {
            val holdsDecoder = Thread.holdsLock(decoder)
            if (block && !closed.get() && Thread.currentThread() === worker && (timeoutUs > 0 || holdsDecoder)) {
                calls.add(DequeueCall(timeoutUs, holdsDecoder))
                if (!resume.tryAcquire(5, SECONDS)) throw IllegalStateException("output resume timed out")
            }
            val output = ready.poll() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
            info.presentationTimeUs = output.ptsUs
            info.flags = output.flags
            return output.index
        }

        fun awaitDequeue(): DequeueCall = checkNotNull(calls.poll(5, SECONDS)) { "output worker did not dequeue" }

        fun waitUntil(condition: () -> Boolean) {
            check(waitFor(condition)) { "condition timed out" }
        }

        fun waitFor(condition: () -> Boolean): Boolean {
            val deadline = System.nanoTime() + SECONDS.toNanos(5)
            while (!condition()) {
                if (System.nanoTime() >= deadline) return false
                Thread.sleep(1)
            }
            return true
        }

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
        val timedReleases = mutableListOf<Pair<Int, Long>>()
        val configured = mutableListOf<Triple<Int, Int, Int>>()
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
            configured += Triple(width, height, fps)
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

        override fun releaseOutputBufferAt(index: Int, renderTimestampNanos: Long) {
            timedReleases += index to renderTimestampNanos
            lifetime += "timed:$index:$renderTimestampNanos"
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
