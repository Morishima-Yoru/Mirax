package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.data.history.TestConnectionHistory
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import org.junit.Test

/** Verifies the frozen AVC offer value and its typed crossing through session and capability seams. */
class FrozenAvcOfferTest {
    private val custom60 = VideoMode(1600, 1000, 60)
    private val custom30 = VideoMode(1600, 1000, 30)
    private val alternate = VideoMode(1600, 1000, 24)

    @Test
    fun prepare_ordersPreferredFirstAndAddsInteractiveFallbackOnce() {
        val offer = FrozenAvcOffer.prepare(linkedSetOf(alternate, custom60), custom60, touchEnabled = true)

        assertThat(offer.preferredMode).isEqualTo(custom60)
        assertThat(offer.modes).containsExactly(custom60, alternate, custom30).inOrder()
        assertThat(offer.size).isEqualTo(3)
        assertThat(custom60 in offer).isTrue()
        assertThat(VideoMode(640, 480, 60) in offer).isFalse()
        assertThat(offer).isEqualTo(FrozenAvcOffer.prepare(setOf(alternate, custom60), custom60, touchEnabled = true))
        assertThat(offer.hashCode())
            .isEqualTo(FrozenAvcOffer.prepare(setOf(alternate, custom60), custom60, touchEnabled = true).hashCode())
    }

    @Test
    fun prepare_withoutTouchDropsFallbackAndUnpreferredHintIsNull() {
        val offer = FrozenAvcOffer.prepare(linkedSetOf(custom60), alternate, touchEnabled = false)

        assertThat(offer.preferredMode).isNull()
        assertThat(offer.modes).containsExactly(custom60)
    }

    @Test
    fun prepare_filtersUnofferableWireAndLevel51Modes() {
        val tooWide = VideoMode(70_000, 720, 60)
        val overLevel51 = VideoMode(7680, 4320, 60)
        assertThat(FrozenAvcOffer.isOfferable(tooWide)).isFalse()
        assertThat(FrozenAvcOffer.isOfferable(overLevel51)).isFalse()

        val offer = FrozenAvcOffer.prepare(setOf(custom60, tooWide, overLevel51), tooWide, touchEnabled = true)

        assertThat(offer.preferredMode).isNull()
        assertThat(offer.modes).containsExactly(custom60, custom30).inOrder()
    }

    @Test
    fun capabilityTableFromFrozenOffer_doesNotPrepareAgain() {
        val frozen = FrozenAvcOffer.prepare(setOf(custom60), custom60, touchEnabled = false)
        val table = WfdCapabilityTable(frozen, "Mirax", touchEnabled = true, maxBitrateBps = 12_000_000L)

        assertThat(table.interactiveHints).isTrue()
        assertThat(table.valueFor("microsoft_custom_video_formats")).isEqualTo("0640 03E8 003C")
    }

    @Test
    fun sessionSnapshot_exposesSameTypedOfferUntilConnectionEnds() {
        val session = MiraxSession(
            SessionSettings(
                advertisingEnabled = true,
                preferredMode = custom60,
                customModes = listOf(custom60),
                touchEnabled = true,
            ),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.BeaconListening)
        session.handle(SessionAction.BeginConnectionRun("192.0.2.1"))
        session.handle(SessionAction.FreezeConnectionOffer(null))

        val frozen = requireNotNull(session.snapshot().connectionOffer)
        assertThat(frozen.preferredMode).isEqualTo(custom60)
        assertThat(frozen.modes).containsAtLeast(custom60, custom30)
        assertThat(session.snapshot().connectionOffer).isSameInstanceAs(frozen)

        session.handle(SessionAction.ConnectionEnded)
        assertThat(session.snapshot().connectionOffer).isNull()
    }
}
