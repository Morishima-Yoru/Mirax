package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Field
import me.trinitrix.mirax.gesture.GesturePlatformContract.LayoutContract
import org.junit.Assert.assertThrows
import org.junit.Test

/** Source-derived metadata regressions against the production selector, without Android/native objects. */
class GesturePlatformLayoutContractTest {
    /**
     * @param fitInsetsControlled Independent source constant or a deliberate mutation.
     * @param blast Independent source constant or absence.
     * @param consumeIme Independent source constant or absence.
     * @param forcibly Exact fixture field metadata or absence.
     * @param display Exact fixture field metadata or absence.
     * @param roundedCornerFrame Exact fixture field metadata, or a proven schema absence.
     * @return The same family decision called by production resolveLayout after its fixed-owner readers.
     */
    private fun selectLayout(
        fitInsetsControlled: Int? = PinnedLegacyLayoutFields.PRIVATE_FLAG_FIT_INSETS_CONTROLLED,
        blast: Int? = PinnedLegacyLayoutFields.PRIVATE_FLAG_USE_BLAST,
        consumeIme: Int? = null,
        forcibly: Field? = null,
        display: Field? = PinnedLegacyLayoutFields::class.java.getDeclaredField("mDisplayFlags"),
        roundedCornerFrame: Field? = PinnedLegacyLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
    ): LayoutContract = GesturePlatformContract.selectLayoutContract(
        fitInsetsControlled, blast, consumeIme, forcibly, display, roundedCornerFrame,
    )

    /** The A14 private display field is present and defaults to zero, not an absent optional. */
    @Test
    fun legacySourceFieldPresentAndZeroUsesProductionSelection() {
        val field = PinnedLegacyLayoutFields::class.java.getDeclaredField("mDisplayFlags").apply { isAccessible = true }
        assertThat(field.getInt(PinnedLegacyLayoutFields())).isEqualTo(0)
        assertThat(selectLayout(display = field)).isEqualTo(LayoutContract(0x12000000, false, true))
    }

    /** The existing modern field pair and bit25 meaning remain unchanged. */
    @Test
    fun modernSourceFamilyKeepsConsumeImeSeparateFromBlast() {
        val owner = PinnedModernLayoutFields::class.java
        assertThat(selectLayout(
            fitInsetsControlled = PinnedModernLayoutFields.PRIVATE_FLAG_FIT_INSETS_CONTROLLED,
            blast = null,
            consumeIme = PinnedModernLayoutFields.PRIVATE_FLAG_CONSUME_IME_INSETS,
            forcibly = owner.getDeclaredField("forciblyShownTypes"),
            display = owner.getDeclaredField("mDisplayFlags"),
            roundedCornerFrame = null,
        )).isEqualTo(LayoutContract(0x10000000, true, true))
    }

    /** Missing, public, static, final and wrong-width display fields cannot select a known family. */
    @Test
    fun legacyMissingWrongTypedOrModifiedDisplayFieldsFailClosed() {
        val fields = listOf(
            MissingDisplayLayoutFields::class.java.declaredFields.singleOrNull { it.name == "mDisplayFlags" },
            WrongTypeDisplayLayoutFields::class.java.getDeclaredField("mDisplayFlags"),
            PublicDisplayLayoutFields::class.java.getDeclaredField("mDisplayFlags"),
            StaticDisplayLayoutFields::class.java.getDeclaredField("mDisplayFlags"),
            FinalDisplayLayoutFields::class.java.getDeclaredField("mDisplayFlags"),
        )
        fields.forEach { field ->
            val error = assertThrows(IllegalArgumentException::class.java) { selectLayout(display = field) }
            assertThat(error).hasMessageThat().contains("mDisplayFlags")
        }
    }

    /** Legacy BLAST cannot coexist with either modern core declaration. */
    @Test
    fun legacyRejectsConsumeImeAliasAndUnexpectedForciblyShownTypes() {
        assertThrows(IllegalArgumentException::class.java) {
            selectLayout(consumeIme = PinnedModernLayoutFields.PRIVATE_FLAG_CONSUME_IME_INSETS)
        }
        assertThrows(IllegalArgumentException::class.java) {
            selectLayout(forcibly = PinnedModernLayoutFields::class.java.getDeclaredField("forciblyShownTypes"))
        }
    }

    /** Constant absence or another bit pattern must not become a permissive family. */
    @Test
    fun onlyKnownFitAndBlastConstantsAreAccepted() {
        listOf<Int?>(null, 0, 0x02000000).forEach { fit ->
            assertThrows(IllegalArgumentException::class.java) { selectLayout(fitInsetsControlled = fit) }
        }
        listOf<Int?>(null, 0, 0x01000000, 0x10000000).forEach { blast ->
            assertThrows(IllegalArgumentException::class.java) { selectLayout(blast = blast) }
        }
    }

    /** A modern family still needs its exact consume-IME constant and complete mutable field pair. */
    @Test
    fun modernMissingOrMalformedCoreFieldsFailClosed() {
        val owner = PinnedModernLayoutFields::class.java
        val shown = owner.getDeclaredField("forciblyShownTypes")
        val display = owner.getDeclaredField("mDisplayFlags")
        listOf<Int?>(null, 0, 0x10000000).forEach { consume ->
            assertThrows(IllegalArgumentException::class.java) {
                selectLayout(blast = null, consumeIme = consume, forcibly = shown, display = display, roundedCornerFrame = null)
            }
        }
        listOf(null, WrongTypeShownLayoutFields::class.java.getDeclaredField("forciblyShownTypes")).forEach { field ->
            assertThrows(IllegalArgumentException::class.java) {
                selectLayout(blast = null, consumeIme = 0x02000000, forcibly = field, display = display, roundedCornerFrame = null)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            selectLayout(blast = null, consumeIme = 0x02000000, forcibly = shown, display = null, roundedCornerFrame = null)
        }
    }

    /** The API 34 hint is mandatory and must be exactly a public mutable instance boolean. */
    @Test
    fun legacyRoundedCornerFrameFieldIsMandatoryAndStrictlyTyped() {
        val absent = assertThrows(IllegalArgumentException::class.java) { selectLayout(roundedCornerFrame = null) }
        assertThat(absent).hasMessageThat().contains("insetsRoundedCornerFrame")
        listOf(
            WrongTypeRoundedLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
            PrivateRoundedLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
            StaticRoundedLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
            FinalRoundedLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
        ).forEach { field ->
            val error = assertThrows(IllegalArgumentException::class.java) { selectLayout(roundedCornerFrame = field) }
            assertThat(error).hasMessageThat().contains("insetsRoundedCornerFrame")
        }
    }

    /** API 35 removed the field, so any surviving declaration is an unrecognized family. */
    @Test
    fun modernRequiresProvenAbsenceOfRoundedCornerFrame() {
        val owner = PinnedModernLayoutFields::class.java
        listOf(
            PinnedLegacyLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
            WrongTypeRoundedLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
            PrivateRoundedLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
            StaticRoundedLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
            FinalRoundedLayoutFields::class.java.getDeclaredField("insetsRoundedCornerFrame"),
        ).forEach { field ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                selectLayout(
                    fitInsetsControlled = PinnedModernLayoutFields.PRIVATE_FLAG_FIT_INSETS_CONTROLLED,
                    blast = null,
                    consumeIme = PinnedModernLayoutFields.PRIVATE_FLAG_CONSUME_IME_INSETS,
                    forcibly = owner.getDeclaredField("forciblyShownTypes"),
                    display = owner.getDeclaredField("mDisplayFlags"),
                    roundedCornerFrame = field,
                )
            }
            assertThat(error).hasMessageThat().contains("insetsRoundedCornerFrame")
        }
    }
}
