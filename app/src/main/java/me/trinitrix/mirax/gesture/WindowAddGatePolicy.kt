package me.trinitrix.mirax.gesture

import android.os.IBinder

/** Exact feature-window admission; no caller-selected display, user, flags, or geometry. */
internal object WindowAddGatePolicy {
    const val DESCRIPTOR = "android.view.IWindowSession"
    const val PANEL_TYPE = 2024
    const val FEATURE_FLAGS = 0x000001A8
    const val EXPECTED_PACKAGE_NAME = "me.trinitrix.mirax"
    const val FEATURE_TITLE = "MiraxEdgeProbe"

    // Undefined accessibility nodes combine two Integer.MAX_VALUE IDs, not the timeout sentinel -1.
    private const val UNDEFINED_ACCESSIBILITY_ANCHOR = 0x7fffffff7fffffffL

    /** H-attested own applyTokens identities, retained once under actual H identity and opaque lease. */
    internal data class Activation<HandleT>(
        val layout: GesturePlatformContract.LayoutContract,
        val userId: Int,
        val windowToken: HandleT?,
        val windowContextToken: HandleT,
    )

    /** Actual CREATOR-decoded attributes relevant to this fixed feature window. */
    internal data class WindowShape<HandleT>(
        val windowToken: HandleT?,
        val windowContextToken: HandleT?,
        val packageName: String?,
        val title: String?,
        val type: Int,
        val flags: Int,
        val privateFlags: Int,
        val width: Int,
        val height: Int,
        val x: Int,
        val y: Int,
        val gravity: Int,
        val horizontalMargin: Float,
        val verticalMargin: Float,
        val format: Int,
        val cutoutMode: Int,
        val inputFeatures: Int,
        val screenOrientation: Int,
        val preferredRefreshRate: Float,
        val preferredDisplayModeId: Int,
        val minRefreshRate: Float,
        val maxRefreshRate: Float,
        val systemUiVisibility: Int,
        val subtreeSystemUiVisibility: Int,
        val hasSystemUiListeners: Boolean,
        val userActivityTimeout: Long,
        val surfaceLeft: Int,
        val surfaceTop: Int,
        val surfaceRight: Int,
        val surfaceBottom: Int,
        val hasManualSurfaceInsets: Boolean,
        val receiveInsetsIgnoringZOrder: Boolean,
        val preservePreviousSurfaceInsets: Boolean,
        val accessibilityId: Long,
        val accessibilityTitle: CharSequence?,
        val colorMode: Int,
        val hideTimeout: Long,
        val insetsAppearance: Int,
        val insetsBehavior: Int,
        val fitInsetsTypes: Int,
        val fitInsetsSides: Int,
        val fitInsetsIgnoringVisibility: Boolean,
        val preferMinimalPostProcessing: Boolean,
        val blurBehindRadius: Int,
        // Null only when the trusted platform schema provably declares no such field.
        val insetsRoundedCornerFrame: Boolean?,
        val wallpaperTouchEnabled: Boolean,
        val providedInsetsLength: Int,
        val rotationParamsLength: Int,
        val forciblyShownTypes: Int?,
        val softInputMode: Int,
        val windowAnimations: Int,
        val rotationAnimation: Int,
        val alpha: Float,
        val dimAmount: Float,
        val screenBrightness: Float,
        val buttonBrightness: Float,
        val displayFlags: Int?,
    )

    /** Four input ints plus the legacy OUT float-array allocation length; QPR has no array. */
    internal data class AddSuffix(
        val viewVisibility: Int,
        // QPR names this layerStackId; the retained feature permits only the default target (0).
        val displayId: Int,
        val userId: Int,
        val requestedVisibleTypes: Int,
        val sizeCompatScaleLength: Int?,
    )

    /**
     * Decode only the suffix fixed by the already validated platform operation.
     *
     * @param protocol Trusted declaration-selected codec, never inferred from payload length.
     * @param bytesAvailable Remaining request bytes before any read.
     * @param readInt Sequential int reader.
     * @return Decoded suffix in wire order; the compact result has no OUT-array allocation length.
     */
    fun readSuffix(protocol: GesturePlatformContract.AddWireContract, bytesAvailable: Int, readInt: () -> Int): AddSuffix {
        require(bytesAvailable == protocol.suffixWireBytes) {
            "Add suffix must be exactly ${protocol.suffixWireBytes} bytes, was $bytesAvailable"
        }
        return AddSuffix(
            viewVisibility = readInt(),
            displayId = readInt(),
            userId = readInt(),
            requestedVisibleTypes = readInt(),
            sizeCompatScaleLength = if (protocol.hasCompactAddResult) null else readInt(),
        )
    }

    /** @return Whether the only normal ViewRootImpl add transaction is requested. */
    fun isAddCode(wire: GesturePlatformContract.AddWireContract, code: Int): Boolean = code == wire.transactionCode

    /** @return Whether actual synchronous Binder identity equals the recorded H process. */
    fun permitsCaller(
        callerUid: Int,
        callerPid: Int,
        trustedUid: Int,
        hostPid: Int,
        flags: Int,
        hasReply: Boolean,
    ): Boolean = (flags and IBinder.FLAG_ONEWAY) == 0 && hasReply && trustedUid > 0 && callerUid == trustedUid &&
        callerPid > 0 && callerPid == hostPid

    /** @return Whether decoded attributes equal the retained feature shape, not merely a panel-like window. */
    fun <HandleT> validateWindowShape(activation: Activation<HandleT>, shape: WindowShape<HandleT>): Boolean =
        windowShapeMismatch(activation, shape) == null

    /**
     * First failed comparison used by [validateWindowShape], in that same order.
     *
     * @param activation Retained feature identity and layout contract.
     * @param shape Actual decoded attributes.
     * @return Null when admitted; otherwise one field label with actual and expected.
     */
    fun <HandleT> windowShapeMismatch(activation: Activation<HandleT>, shape: WindowShape<HandleT>): String? {
        if (shape.windowToken != activation.windowToken) {
            return retainedHandle("windowToken", shape.windowToken, activation.windowToken)
        }
        if (shape.windowContextToken != activation.windowContextToken) {
            return retainedHandle("windowContextToken", shape.windowContextToken, activation.windowContextToken)
        }
        if (shape.packageName != EXPECTED_PACKAGE_NAME) {
            return "packageName actual=${redactedText(shape.packageName)} expected=$EXPECTED_PACKAGE_NAME"
        }
        val title = shape.title?.toString()
        if (title != FEATURE_TITLE) return "title actual=${redactedText(title)} expected=$FEATURE_TITLE"
        if (shape.type != PANEL_TYPE) return "type actual=${shape.type} expected=$PANEL_TYPE"
        if (shape.flags != FEATURE_FLAGS) return hexPair("flags", shape.flags, FEATURE_FLAGS)
        if (shape.privateFlags != activation.layout.privateFlags) {
            return hexPair("privateFlags", shape.privateFlags, activation.layout.privateFlags)
        }
        if (shape.width != -1) return "width actual=${shape.width} expected=-1"
        if (shape.height != -1) return "height actual=${shape.height} expected=-1"
        if (shape.x != 0) return "x actual=${shape.x} expected=0"
        if (shape.y != 0) return "y actual=${shape.y} expected=0"
        if (shape.gravity != 119) return "gravity actual=${shape.gravity} expected=119"
        if (shape.horizontalMargin != 0f) return "horizontalMargin actual=${shape.horizontalMargin} expected=0.0"
        if (shape.verticalMargin != 0f) return "verticalMargin actual=${shape.verticalMargin} expected=0.0"
        if (shape.format != -3) return "format actual=${shape.format} expected=-3"
        if (shape.cutoutMode != 3) return "cutoutMode actual=${shape.cutoutMode} expected=3"
        if (shape.inputFeatures != 0) return "inputFeatures actual=${shape.inputFeatures} expected=0"
        if (shape.screenOrientation != -1) return "screenOrientation actual=${shape.screenOrientation} expected=-1"
        if (shape.preferredRefreshRate != 0f) {
            return "preferredRefreshRate actual=${shape.preferredRefreshRate} expected=0.0"
        }
        if (shape.preferredDisplayModeId != 0) {
            return "preferredDisplayModeId actual=${shape.preferredDisplayModeId} expected=0"
        }
        if (shape.minRefreshRate != 0f) return "minRefreshRate actual=${shape.minRefreshRate} expected=0.0"
        if (shape.maxRefreshRate != 0f) return "maxRefreshRate actual=${shape.maxRefreshRate} expected=0.0"
        if (shape.systemUiVisibility != 0) return "systemUiVisibility actual=${shape.systemUiVisibility} expected=0"
        if (shape.subtreeSystemUiVisibility != 0) {
            return "subtreeSystemUiVisibility actual=${shape.subtreeSystemUiVisibility} expected=0"
        }
        if (shape.hasSystemUiListeners) return "hasSystemUiListeners actual=true expected=false"
        if (shape.userActivityTimeout != -1L) return "userActivityTimeout actual=${shape.userActivityTimeout} expected=-1"
        if (shape.surfaceLeft != 0) return "surfaceLeft actual=${shape.surfaceLeft} expected=0"
        if (shape.surfaceTop != 0) return "surfaceTop actual=${shape.surfaceTop} expected=0"
        if (shape.surfaceRight != 0) return "surfaceRight actual=${shape.surfaceRight} expected=0"
        if (shape.surfaceBottom != 0) return "surfaceBottom actual=${shape.surfaceBottom} expected=0"
        if (shape.hasManualSurfaceInsets) return "hasManualSurfaceInsets actual=true expected=false"
        if (shape.receiveInsetsIgnoringZOrder) return "receiveInsetsIgnoringZOrder actual=true expected=false"
        if (!shape.preservePreviousSurfaceInsets) return "preservePreviousSurfaceInsets actual=false expected=true"
        if (shape.accessibilityId != UNDEFINED_ACCESSIBILITY_ANCHOR) {
            return "accessibilityId actual=${shape.accessibilityId} expected=$UNDEFINED_ACCESSIBILITY_ANCHOR"
        }
        if (shape.accessibilityTitle != null) return "accessibilityTitle actual=present expected=null"
        if (shape.colorMode != 0) return "colorMode actual=${shape.colorMode} expected=0"
        if (shape.hideTimeout != -1L) return "hideTimeout actual=${shape.hideTimeout} expected=-1"
        if (shape.insetsAppearance != 0) return "insetsAppearance actual=${shape.insetsAppearance} expected=0"
        // Source-pinned normal non-Decor add retains BEHAVIOR_DEFAULT (1), including A15.
        if (shape.insetsBehavior != 1) return "insetsBehavior actual=${shape.insetsBehavior} expected=1"
        if (shape.fitInsetsTypes != 0) return "fitInsetsTypes actual=${shape.fitInsetsTypes} expected=0"
        if (shape.fitInsetsSides != 15) return "fitInsetsSides actual=${shape.fitInsetsSides} expected=15"
        if (shape.fitInsetsIgnoringVisibility) return "fitInsetsIgnoringVisibility actual=true expected=false"
        if (shape.preferMinimalPostProcessing) return "preferMinimalPostProcessing actual=true expected=false"
        if (shape.blurBehindRadius != 0) return "blurBehindRadius actual=${shape.blurBehindRadius} expected=0"
        // Absent or false is the normal shape; only an explicit true requests the removed hint.
        if (shape.insetsRoundedCornerFrame == true) return "insetsRoundedCornerFrame actual=true expected=absent-or-false"
        if (!shape.wallpaperTouchEnabled) return "wallpaperTouchEnabled actual=false expected=true"
        if (shape.providedInsetsLength != 0) return "providedInsetsLength actual=${shape.providedInsetsLength} expected=0"
        if (shape.rotationParamsLength != 0) return "rotationParamsLength actual=${shape.rotationParamsLength} expected=0"
        if (shape.softInputMode != 0) return "softInputMode actual=${shape.softInputMode} expected=0"
        if (shape.windowAnimations != 0) return "windowAnimations actual=${shape.windowAnimations} expected=0"
        if (shape.rotationAnimation != 0) return "rotationAnimation actual=${shape.rotationAnimation} expected=0"
        if (shape.alpha != 1f) return "alpha actual=${shape.alpha} expected=1.0"
        if (shape.dimAmount != 1f) return "dimAmount actual=${shape.dimAmount} expected=1.0"
        if (shape.screenBrightness != -1f) return "screenBrightness actual=${shape.screenBrightness} expected=-1.0"
        if (shape.buttonBrightness != -1f) return "buttonBrightness actual=${shape.buttonBrightness} expected=-1.0"
        val expectedForciblyShownTypes = if (activation.layout.hasForciblyShownTypes) 0 else null
        if (shape.forciblyShownTypes != expectedForciblyShownTypes) {
            return "forciblyShownTypes actual=${shape.forciblyShownTypes} expected=$expectedForciblyShownTypes"
        }
        val expectedDisplayFlags = if (activation.layout.hasDisplayFlags) 0 else null
        if (shape.displayFlags != expectedDisplayFlags) {
            return "displayFlags actual=${shape.displayFlags} expected=$expectedDisplayFlags"
        }
        return null
    }

    /** @return Whether the complete native suffix is the default-display, actual-user normal add. */
    fun <HandleT> validateSuffix(
        activation: Activation<HandleT>,
        protocol: GesturePlatformContract.AddWireContract,
        suffix: AddSuffix,
        defaultVisibleTypes: Int,
    ): Boolean = activation.userId >= 0 && suffix == AddSuffix(
        viewVisibility = 0,
        displayId = 0,
        userId = activation.userId,
        requestedVisibleTypes = defaultVisibleTypes,
        sizeCompatScaleLength = if (protocol.hasCompactAddResult) null else 1,
    )

    /**
     * @param field Admission field name.
     * @param actual Decoded handle. Its text is never read.
     * @param expected Retained handle. Its text is never read.
     * @return Presence-only mismatch label.
     */
    private fun <HandleT> retainedHandle(field: String, actual: HandleT?, expected: HandleT?): String {
        val actualState = if (actual == null) "nonretained" else "retained"
        val expectedState = if (expected == null) "nonretained" else "retained"
        return "$field actual=$actualState expected=$expectedState matches=false"
    }

    /**
     * @param value Untrusted package or title.
     * @return Length-only label.
     */
    private fun redactedText(value: String?): String {
        // shortcut: actual characters omitted, show a bounded prefix only if a title cannot carry a nonce
        return if (value == null) "null" else "redacted len=${value.length}"
    }

    /**
     * @param field Flag field name.
     * @param actual Decoded bits.
     * @param expected Required bits.
     * @return Hex mismatch label.
     */
    private fun hexPair(field: String, actual: Int, expected: Int): String =
        "$field actual=0x${actual.toUInt().toString(16)} expected=0x${expected.toUInt().toString(16)}"
}
