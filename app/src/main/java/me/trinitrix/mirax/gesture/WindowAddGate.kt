package me.trinitrix.mirax.gesture

import android.graphics.Rect
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import android.view.WindowManager

/**
 * W-owned addToDisplayAsUser-only gate for one retained H activation and fixed private S1.
 *
 * H supplies its own genuine applyTokens identities under actual H UID/PID and opaque lease.
 * Pinning those identities is not a claim that W can prove native WindowContext ownership.
 * The platform CREATOR consumes all LayoutParams; the complete pinned suffix must match too.
 * No state lock spans Binder work. Only the add clears W identity, forwarding the original
 * reply (including InputChannel FDs); lease expiry remains independent of a blocked S1 call.
 */
internal class WindowAddGate(
    private val session: IBinder,
    private val canonicalRelay: IBinder,
    private val routeState: WindowRouteState<IBinder>,
    private val trustedUid: Int,
    private val hostPid: Int,
    private val activation: WindowAddGatePolicy.Activation<IBinder>,
    private val platform: GesturePlatformContract,
    private val isLive: () -> Boolean,
    private val onBeforeAdd: () -> Boolean = { true },
    private val onAddAborted: () -> Unit = {},
) : Binder() {
    private val protocol = platform.session.addWire
    private val defaultVisibleTypes = platform.layout.defaultVisibleTypes

    init {
        require(activation.layout == platform.layout.expected)
        attachInterface(null, WindowAddGatePolicy.DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            reply?.writeString(WindowAddGatePolicy.DESCRIPTOR)
            return true
        }
        val callerUid = Binder.getCallingUid()
        val callerPid = Binder.getCallingPid()
        if (!WindowAddGatePolicy.permitsCaller(callerUid, callerPid, trustedUid, hostPid, flags, reply != null)) {
            reject("unauthorized caller or asynchronous call: uid=$callerUid pid=$callerPid flags=$flags")
        }
        if (!WindowAddGatePolicy.isAddCode(protocol, code)) reject("non-feature add transaction: $code")
        if (!isLive()) reject("lease or route is terminal")

        val startPosition = data.dataPosition()
        try {
            data.enforceInterface(WindowAddGatePolicy.DESCRIPTOR)
            if (data.readStrongBinder() != canonicalRelay) reject("foreign or unmapped IWindow")
            val attrs = data.readTypedObject(WindowManager.LayoutParams.CREATOR)
                ?: reject("missing LayoutParams")
            val shapeMismatch = WindowAddGatePolicy.windowShapeMismatch(activation, readShape(attrs))
            if (shapeMismatch != null) {
                reject("attributes differ from the retained feature window: $shapeMismatch")
            }
            val suffix = WindowAddGatePolicy.readSuffix(protocol, data.dataAvail(), data::readInt)
            if (!WindowAddGatePolicy.validateSuffix(activation, protocol, suffix, defaultVisibleTypes)) {
                reject("invalid display/user/visibility/compat-scale suffix")
            }
            data.enforceNoDataAvail()
        } catch (error: SecurityException) {
            throw error
        } catch (error: RuntimeException) {
            Log.w(TAG, "Malformed add payload", error)
            throw SecurityException("Malformed add payload", error)
        } finally {
            data.setDataPosition(startPosition)
        }

        val claimResult = routeState.claimAdd(callerPid, canonicalRelay)
        if (claimResult != WindowRouteState.Result.ACCEPTED) reject("invalid single add claim: $claimResult")
        if (!onBeforeAdd()) reject("status-bar disable unavailable")
        val success = try {
            withServiceIdentity { session.transact(code, data, reply, flags) }
        } catch (error: Throwable) {
            onAddAborted()
            throw error
        }
        val completeResult = routeState.completeAdd(callerPid, canonicalRelay)
        if (completeResult != WindowRouteState.Result.ACCEPTED) {
            Log.w(TAG, "add completed after route closure/expiry: $completeResult")
            onAddAborted()
        } else if (!success) {
            onAddAborted()
        }
        return success
    }

    /** @return Typed admission snapshot from the actual platform-decoded LayoutParams. */
    private fun readShape(attrs: WindowManager.LayoutParams): WindowAddGatePolicy.WindowShape<IBinder> {
        fun intField(name: String): Int =
            platform.layout.fields.getValue(name).apply { isAccessible = true }.getInt(attrs)
        fun longField(name: String): Long =
            platform.layout.fields.getValue(name).apply { isAccessible = true }.getLong(attrs)
        fun floatField(name: String): Float =
            platform.layout.fields.getValue(name).apply { isAccessible = true }.getFloat(attrs)
        fun booleanField(name: String): Boolean =
            platform.layout.fields.getValue(name).apply { isAccessible = true }.getBoolean(attrs)
        val surfaceInsets = platform.layout.fields.getValue("surfaceInsets")
            .apply { isAccessible = true }.get(attrs) as Rect
        val insetsFlags = requireNotNull(platform.layout.fields.getValue("insetsFlags")
            .apply { isAccessible = true }.get(attrs))
        val providedInsets = platform.layout.fields.getValue("providedInsets")
            .apply { isAccessible = true }.get(attrs) as Array<*>?
        val rotationParams = platform.layout.fields.getValue("paramsForRotation")
            .apply { isAccessible = true }.get(attrs) as Array<WindowManager.LayoutParams>?
        return WindowAddGatePolicy.WindowShape(
            windowToken = attrs.token,
            windowContextToken = platform.layout.fields.getValue("mWindowContextToken")
                .apply { isAccessible = true }.get(attrs) as? IBinder,
            packageName = attrs.packageName,
            title = attrs.title?.toString(),
            type = attrs.type,
            flags = attrs.flags,
            privateFlags = intField("privateFlags"),
            width = attrs.width,
            height = attrs.height,
            x = attrs.x,
            y = attrs.y,
            gravity = attrs.gravity,
            horizontalMargin = attrs.horizontalMargin,
            verticalMargin = attrs.verticalMargin,
            format = attrs.format,
            cutoutMode = attrs.layoutInDisplayCutoutMode,
            inputFeatures = intField("inputFeatures"),
            screenOrientation = attrs.screenOrientation,
            preferredRefreshRate = attrs.preferredRefreshRate,
            preferredDisplayModeId = attrs.preferredDisplayModeId,
            minRefreshRate = floatField("preferredMinDisplayRefreshRate"),
            maxRefreshRate = floatField("preferredMaxDisplayRefreshRate"),
            systemUiVisibility = intField("systemUiVisibility"),
            subtreeSystemUiVisibility = intField("subtreeSystemUiVisibility"),
            hasSystemUiListeners = booleanField("hasSystemUiListeners"),
            userActivityTimeout = longField("userActivityTimeout"),
            surfaceLeft = surfaceInsets.left,
            surfaceTop = surfaceInsets.top,
            surfaceRight = surfaceInsets.right,
            surfaceBottom = surfaceInsets.bottom,
            hasManualSurfaceInsets = booleanField("hasManualSurfaceInsets"),
            receiveInsetsIgnoringZOrder = booleanField("receiveInsetsIgnoringZOrder"),
            preservePreviousSurfaceInsets = booleanField("preservePreviousSurfaceInsets"),
            accessibilityId = longField("accessibilityIdOfAnchor"),
            accessibilityTitle = platform.layout.fields.getValue("accessibilityTitle")
                .apply { isAccessible = true }.get(attrs) as? CharSequence,
            colorMode = intField("mColorMode"),
            hideTimeout = longField("hideTimeoutMilliseconds"),
            insetsAppearance = insetsFlags.javaClass.getDeclaredField("appearance")
                .apply { isAccessible = true }.getInt(insetsFlags),
            insetsBehavior = insetsFlags.javaClass.getDeclaredField("behavior")
                .apply { isAccessible = true }.getInt(insetsFlags),
            fitInsetsTypes = attrs.fitInsetsTypes,
            fitInsetsSides = attrs.fitInsetsSides,
            fitInsetsIgnoringVisibility = attrs.isFitInsetsIgnoringVisibility,
            preferMinimalPostProcessing = booleanField("preferMinimalPostProcessing"),
            blurBehindRadius = intField("mBlurBehindRadius"),
            // Null only when the trusted platform schema provably declares no such field.
            insetsRoundedCornerFrame = platform.layout.fields["insetsRoundedCornerFrame"]
                ?.apply { isAccessible = true }?.getBoolean(attrs),
            wallpaperTouchEnabled = booleanField("mWallpaperTouchEventsEnabled"),
            providedInsetsLength = providedInsets?.size ?: 0,
            rotationParamsLength = rotationParams?.size ?: 0,
            forciblyShownTypes = if (platform.layout.expected.hasForciblyShownTypes) intField("forciblyShownTypes") else null,
            softInputMode = attrs.softInputMode,
            windowAnimations = attrs.windowAnimations,
            rotationAnimation = intField("rotationAnimation"),
            alpha = attrs.alpha,
            dimAmount = attrs.dimAmount,
            screenBrightness = attrs.screenBrightness,
            buttonBrightness = attrs.buttonBrightness,
            displayFlags = if (platform.layout.expected.hasDisplayFlags) intField("mDisplayFlags") else null,
        )
    }

    /** @return Add result under W identity, always restoring the original Binder identity. */
    private inline fun <T> withServiceIdentity(action: () -> T): T {
        val identity = Binder.clearCallingIdentity()
        return try {
            action()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    /** Logs and rejects outside route/lease state locks. */
    private fun reject(reason: String): Nothing {
        Log.w(TAG, "rejected uid=${Binder.getCallingUid()} pid=${Binder.getCallingPid()}: $reason")
        throw SecurityException(reason)
    }

    companion object {
        private const val TAG = "WindowAddGate"
    }
}