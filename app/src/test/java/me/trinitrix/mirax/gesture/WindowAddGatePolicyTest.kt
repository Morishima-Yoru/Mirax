package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.gesture.GesturePlatformContract.AddWireContract
import me.trinitrix.mirax.gesture.GesturePlatformContract.LayoutContract
import org.junit.Assert.assertThrows
import org.junit.Test

/** Production admission regressions; no JVM claim about platform CREATOR, Binder, or FD transport. */
class WindowAddGatePolicyTest {
    private data class Token(val name: String)
    private val ownWindow = Token("own-window")
    private val ownContext = Token("own-window-context")
    private val legacyLayout = LayoutContract(0x12000000, false, true)
    private val modernLayout = LayoutContract(0x10000000, true, true)
    private val activation = WindowAddGatePolicy.Activation(legacyLayout, 10, ownWindow, ownContext)
    private val protocol = AddWireContract(2, false)
    private val compact = AddWireContract(2, true)
    private val suffix = WindowAddGatePolicy.AddSuffix(0, 0, 10, -9, 1)
    private fun shape(): WindowAddGatePolicy.WindowShape<Token> = WindowAddGatePolicy.WindowShape(
        windowToken = ownWindow,
        windowContextToken = ownContext,
        packageName = "me.trinitrix.mirax",
        title = "MiraxEdgeProbe",
        type = 2024,
        flags = 0x1A8,
        privateFlags = 0x12000000,
        width = -1,
        height = -1,
        x = 0,
        y = 0,
        gravity = 119,
        horizontalMargin = 0f,
        verticalMargin = 0f,
        format = -3,
        cutoutMode = 3,
        inputFeatures = 0,
        screenOrientation = -1,
        preferredRefreshRate = 0f,
        preferredDisplayModeId = 0,
        minRefreshRate = 0f,
        maxRefreshRate = 0f,
        systemUiVisibility = 0,
        subtreeSystemUiVisibility = 0,
        hasSystemUiListeners = false,
        userActivityTimeout = -1L,
        surfaceLeft = 0,
        surfaceTop = 0,
        surfaceRight = 0,
        surfaceBottom = 0,
        hasManualSurfaceInsets = false,
        receiveInsetsIgnoringZOrder = false,
        preservePreviousSurfaceInsets = true,
        accessibilityId = 0x7fffffff7fffffffL,
        accessibilityTitle = null,
        colorMode = 0,
        hideTimeout = -1L,
        insetsAppearance = 0,
        insetsBehavior = 1,
        fitInsetsTypes = 0,
        fitInsetsSides = 15,
        fitInsetsIgnoringVisibility = false,
        preferMinimalPostProcessing = false,
        blurBehindRadius = 0,
        insetsRoundedCornerFrame = false,
        wallpaperTouchEnabled = true,
        providedInsetsLength = 0,
        rotationParamsLength = 0,
        forciblyShownTypes = null,
        softInputMode = 0,
        windowAnimations = 0,
        rotationAnimation = 0,
        alpha = 1f,
        dimAmount = 1f,
        screenBrightness = -1f,
        buttonBrightness = -1f,
        displayFlags = 0,
    )

    @Test
    fun onlyActualViewRootAddAsUserCodeIsAdmitted() {
        assertThat(WindowAddGatePolicy.isAddCode(protocol, 2)).isTrue()
        listOf(0, 1, 3, 4, 5, 100).forEach { assertThat(WindowAddGatePolicy.isAddCode(protocol, it)).isFalse() }
        val relocated = protocol.copy(transactionCode = 37)
        assertThat(WindowAddGatePolicy.isAddCode(relocated, 37)).isTrue()
        assertThat(WindowAddGatePolicy.isAddCode(relocated, 2)).isFalse()
    }

    /** Non-oneway transport metadata must retain the exact H identity and reply requirements. */
    @Test
    fun callerMustBeActualPositiveHostIdentityWithSynchronousReply() {
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 100, 10123, 100, 0, true)).isTrue()
        assertThat(WindowAddGatePolicy.permitsCaller(2000, 100, 10123, 100, 0, true)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 101, 10123, 100, 0, true)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 0, 10123, 0, 0, true)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(0, 100, 0, 100, 0, true)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 100, 10123, 100, 1, true)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 100, 10123, 100, 0, false)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 100, 10123, 100, 0x12, true)).isTrue()
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 100, 10123, 100, 0x13, true)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 100, 10123, 100, 0x12, false)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(2000, 100, 10123, 100, 0x12, true)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 101, 10123, 100, 0x12, true)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(10123, 0, 10123, 0, 0x12, true)).isFalse()
        assertThat(WindowAddGatePolicy.permitsCaller(0, 100, 0, 100, 0x12, true)).isFalse()
    }

    @Test
    fun sourceFencedLegacyAndApi35ModernShapesRetainAllSecurityDefaults() {
        val shape = shape()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape)).isTrue()
        val modern = activation.copy(layout = modernLayout)
        val expected = shape.copy(privateFlags = 0x10000000, forciblyShownTypes = 0, displayFlags = 0,
            insetsRoundedCornerFrame = null)
        assertThat(WindowAddGatePolicy.validateWindowShape(modern, expected)).isTrue()
        listOf(expected.copy(privateFlags = 0x12000000), expected.copy(forciblyShownTypes = 1),
            expected.copy(forciblyShownTypes = null), expected.copy(displayFlags = 1), expected.copy(displayFlags = null)).forEach {
            assertThat(WindowAddGatePolicy.validateWindowShape(modern, it)).isFalse()
        }
    }

    @Test
    fun legacyDisplayFlagsMustBePresentAndCannotDisableHdrOrRequestOtherDisplayOptions() {
        val shape = shape()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(displayFlags = 0))).isTrue()
        listOf<Int?>(null, 1, 2, -1, Int.MAX_VALUE).forEach { displayFlags ->
            assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(displayFlags = displayFlags))).isFalse()
        }
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(forciblyShownTypes = 0))).isFalse()
    }

    @Test
    fun onlySourceFencedPostViewRootDefaultInsetsBehaviorIsAdmitted() {
        for (layout in listOf(legacyLayout, modernLayout)) {
            val sdkActivation = activation.copy(layout = layout)
            val sdkShape = if (layout == legacyLayout) shape() else shape().copy(
                privateFlags = 0x10000000, forciblyShownTypes = 0, displayFlags = 0,
                insetsRoundedCornerFrame = null,
            )
            assertThat(WindowAddGatePolicy.validateWindowShape(sdkActivation, sdkShape.copy(insetsBehavior = 1))).isTrue()
            listOf(0, 7).forEach {
                assertThat(WindowAddGatePolicy.validateWindowShape(sdkActivation, sdkShape.copy(insetsBehavior = it))).isFalse()
            }
        }
    }

    @Test
    /** The framework no-anchor ID must not be confused with timeout sentinels. */
    fun undefinedAccessibilityAnchorUsesFrameworkNodeId() {
        val frameworkShape = shape().copy(accessibilityId = 0x7fffffff7fffffffL)
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, frameworkShape)).isTrue()
        assertThat(WindowAddGatePolicy.windowShapeMismatch(activation, frameworkShape)).isNull()
        for (anchorId in listOf(-1L, 0L, 1L)) {
            assertThat(WindowAddGatePolicy.validateWindowShape(
                activation,
                frameworkShape.copy(accessibilityId = anchorId),
            )).isFalse()
        }
        assertThat(WindowAddGatePolicy.windowShapeMismatch(
            activation,
            frameworkShape.copy(accessibilityId = -1L),
        )).isEqualTo("accessibilityId actual=-1 expected=9223372034707292159")
    }

    /** Diagnostics and admission must share the same comparison semantics. */
    @Test
    fun shapeMismatchNamesTheSingleChangedFieldAndRedactsTokens() {
        val shape = shape()
        assertThat(WindowAddGatePolicy.windowShapeMismatch(activation, shape)).isNull()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape)).isTrue()
        val changed = shape.copy(insetsBehavior = 0)
        assertThat(WindowAddGatePolicy.windowShapeMismatch(activation, changed))
            .isEqualTo("insetsBehavior actual=0 expected=1")
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, changed)).isFalse()
        assertThat(WindowAddGatePolicy.windowShapeMismatch(activation, shape.copy(horizontalMargin = -0f))).isNull()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(horizontalMargin = -0f))).isTrue()
        val nanMismatch = WindowAddGatePolicy.windowShapeMismatch(
            activation,
            shape.copy(horizontalMargin = Float.NaN),
        )
        assertThat(nanMismatch).contains("horizontalMargin")
        assertThat(nanMismatch).contains("NaN")
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(horizontalMargin = Float.NaN))).isFalse()
        val tokenMismatch = WindowAddGatePolicy.windowShapeMismatch(
            activation,
            shape.copy(windowToken = Token("foreign")),
        )
        assertThat(tokenMismatch).contains("windowToken")
        assertThat(tokenMismatch).contains("matches=false")
        assertThat(tokenMismatch).doesNotContain("foreign")
        assertThat(tokenMismatch).doesNotContain("own-window")
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(windowToken = Token("foreign")))).isFalse()
    }

    @Test
    fun retainedWindowTokenMustMatchIncludingAppliedNull() {
        val shape = shape()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(windowToken = Token("foreign")))).isFalse()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(windowToken = null))).isFalse()
        val nullWindowActivation = activation.copy(windowToken = null)
        assertThat(WindowAddGatePolicy.validateWindowShape(nullWindowActivation, shape.copy(windowToken = null))).isTrue()
        assertThat(WindowAddGatePolicy.validateWindowShape(nullWindowActivation, shape)).isFalse()
    }

    @Test
    fun wrongOrMissingWindowContextTokenIsRejected() {
        val shape = shape()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation,
            shape.copy(windowContextToken = Token("foreign-context")))).isFalse()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(windowContextToken = null))).isFalse()
    }

    @Test
    fun extraOrMissingFlagsCannotDisableTouchOrStealFocus() {
        val shape = shape()
        listOf(shape.flags or 0x10, shape.flags or 0x400, shape.flags and 0x8.inv(),
            shape.flags and 0x20.inv(), shape.flags and 0x80.inv()).forEach {
            assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(flags = it))).isFalse()
        }
    }

    @Test
    fun privateFlagsCannotRequestTrustedOverlayOrOtherPrivileges() {
        val shape = shape()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation,
            shape.copy(privateFlags = shape.privateFlags or 0x20000000))).isFalse()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation,
            shape.copy(privateFlags = shape.privateFlags or 0x1))).isFalse()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation,
            shape.copy(privateFlags = 0x10000000))).isFalse()
    }

    @Test
    fun displayAndUserSuffixMustMatchDefaultDisplayAndActualActivationUser() {
        assertThat(WindowAddGatePolicy.validateSuffix(activation, protocol, suffix, -9)).isTrue()
        assertThat(WindowAddGatePolicy.validateSuffix(activation, protocol, suffix.copy(displayId = 1), -9)).isFalse()
        assertThat(WindowAddGatePolicy.validateSuffix(activation, protocol, suffix.copy(userId = 0), -9)).isFalse()
        assertThat(WindowAddGatePolicy.validateSuffix(activation.copy(userId = -1), protocol, suffix, -9)).isFalse()
    }

    @Test
    fun baselineDecoderReadsFourInputsAndOneOutArrayLengthInWireOrder() {
        listOf(protocol).forEach { baseline ->
            val reads = ArrayDeque(listOf(0, 0, 10, -9, 1))
            val decoded = WindowAddGatePolicy.readSuffix(baseline, 20) { reads.removeFirst() }
            assertThat(decoded).isEqualTo(suffix)
            assertThat(reads).isEmpty()
            assertThat(WindowAddGatePolicy.validateSuffix(activation, baseline, decoded, -9))
                .isTrue()
        }
    }

    @Test
    fun bothQprDecodersReadExactlyFourInputsWithoutAnOutArrayLength() {
        listOf(compact).forEach { qpr ->
            val reads = ArrayDeque(listOf(0, 0, 10, -9))
            val decoded = WindowAddGatePolicy.readSuffix(qpr, 16) { reads.removeFirst() }
            assertThat(decoded).isEqualTo(suffix.copy(sizeCompatScaleLength = null))
            assertThat(reads).isEmpty()
            val qprActivation = activation.copy(layout = modernLayout)
            assertThat(WindowAddGatePolicy.validateSuffix(qprActivation, qpr, decoded, -9)).isTrue()
            assertThat(WindowAddGatePolicy.validateSuffix(activation, qpr, decoded, -9)).isTrue()
            assertThat(WindowAddGatePolicy.validateSuffix(qprActivation, protocol, decoded, -9)).isFalse()
            assertThat(WindowAddGatePolicy.validateSuffix(qprActivation, qpr, suffix, -9)).isFalse()
            listOf(
                decoded.copy(viewVisibility = 8), decoded.copy(displayId = 1), decoded.copy(userId = 0),
                decoded.copy(requestedVisibleTypes = 0),
            ).forEach { invalid ->
                assertThat(WindowAddGatePolicy.validateSuffix(qprActivation, qpr, invalid, -9)).isFalse()
            }
        }
    }

    @Test
    fun decoderRejectsShortExtraForeignVariantAndUnalignedLengthsBeforeAnyRead() {
        listOf(protocol, compact).forEach { selected ->
            listOf(-4, 0, 12, 15, 16, 19, 20, 21, 24, 44).filterNot { it == selected.suffixWireBytes }.forEach { bytes ->
                var reads = 0
                val error = assertThrows(IllegalArgumentException::class.java) {
                    WindowAddGatePolicy.readSuffix(selected, bytes) { reads++; 0 }
                }
                assertThat(error).hasMessageThat().contains("exactly ${selected.suffixWireBytes} bytes")
                assertThat(reads).isEqualTo(0)
            }
        }
    }

    @Test
    fun fullNativeSuffixRejectsWrongVisibilityTypesAndOutArrayLength() {
        assertThat(WindowAddGatePolicy.validateSuffix(activation, protocol, suffix.copy(viewVisibility = 8), -9)).isFalse()
        assertThat(WindowAddGatePolicy.validateSuffix(activation, protocol, suffix.copy(requestedVisibleTypes = 0), -9)).isFalse()
        assertThat(WindowAddGatePolicy.validateSuffix(activation, protocol, suffix.copy(sizeCompatScaleLength = -1), -9)).isFalse()
        assertThat(WindowAddGatePolicy.validateSuffix(activation, protocol, suffix.copy(sizeCompatScaleLength = 2), -9)).isFalse()
    }

    @Test
    fun geometryPackageTypeFormatAndCutoutAreNotConfigurable() {
        val shape = shape()
        listOf(shape.copy(width = 100), shape.copy(height = -2), shape.copy(x = 1), shape.copy(y = 1),
            shape.copy(gravity = 0), shape.copy(horizontalMargin = 0.5f), shape.copy(verticalMargin = 0.5f),
            shape.copy(packageName = "foreign"), shape.copy(type = 2038), shape.copy(format = 1),
            shape.copy(cutoutMode = 0)).forEach {
            assertThat(WindowAddGatePolicy.validateWindowShape(activation, it)).isFalse()
        }
    }

    @Test
    fun normalInputChannelCannotBeDisabledViaLayoutParams() {
        val shape = shape()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(inputFeatures = 2))).isFalse()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape.copy(inputFeatures = 1))).isFalse()
    }

    @Test
    fun extraLayoutOptionsAndNonFiniteGeometryFailClosed() {
        val shape = shape()
        listOf(shape.copy(softInputMode = 16), shape.copy(windowAnimations = 1), shape.copy(alpha = 0f),
            shape.copy(screenBrightness = 1f), shape.copy(systemUiVisibility = 4),
            shape.copy(subtreeSystemUiVisibility = 4), shape.copy(fitInsetsTypes = 1),
            shape.copy(fitInsetsSides = 0), shape.copy(fitInsetsIgnoringVisibility = true),
            shape.copy(hasManualSurfaceInsets = true), shape.copy(preferredDisplayModeId = 1),
            shape.copy(preferredRefreshRate = 120f), shape.copy(horizontalMargin = Float.NaN)).forEach {
            assertThat(WindowAddGatePolicy.validateWindowShape(activation, it)).isFalse()
        }
    }

    /** The newer schema has no rounded-corner hint; only an explicit true is ever refused. */
    @Test
    fun roundedCornerFrameAbsenceOrFalseIsNeutral() {
        val modern = activation.copy(layout = modernLayout)
        val absent = shape().copy(privateFlags = 0x10000000, forciblyShownTypes = 0, displayFlags = 0,
            insetsRoundedCornerFrame = null)
        assertThat(WindowAddGatePolicy.validateWindowShape(modern, absent)).isTrue()
        assertThat(WindowAddGatePolicy.validateWindowShape(
            modern, absent.copy(insetsRoundedCornerFrame = false))).isTrue()
        assertThat(WindowAddGatePolicy.windowShapeMismatch(modern, absent.copy(insetsRoundedCornerFrame = true)))
            .isEqualTo("insetsRoundedCornerFrame actual=true expected=absent-or-false")
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape().copy(insetsRoundedCornerFrame = true))).isFalse()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape().copy(insetsRoundedCornerFrame = false))).isTrue()
        assertThat(WindowAddGatePolicy.validateWindowShape(activation, shape().copy(providedInsetsLength = 1))).isFalse()
    }
}