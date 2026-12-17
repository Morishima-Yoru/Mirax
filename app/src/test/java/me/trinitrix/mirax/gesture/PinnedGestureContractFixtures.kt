@file:Suppress("unused")

package me.trinitrix.mirax.gesture

import android.os.Bundle
import android.os.IInterface
import android.view.WindowRelayoutResult
import android.view.inputmethod.ImeTracker

/**
 * Compact signatures from QPR2 45034f06 IWindow.aidl:60-99, with matching-capture Stub codes.
 * The extra focus notification is a captured opaque inbound declaration, not a feature invocation.
 */
internal interface PinnedCompactWindowCallbacks : IInterface {
    fun resized(layout: WindowRelayoutResult?, reportDraw: Boolean, forceLayout: Boolean,
        displayId: Int, syncWithBuffers: Boolean, dragResizing: Boolean)
    fun dispatchAppVisibility(visible: Boolean, seq: Int)
    fun showInsets(types: Int, token: ImeTracker.Token?)
    fun hideInsets(types: Int, token: ImeTracker.Token?)
    fun dispatchWallpaperOffsets(x: Float, y: Float, xStep: Float, yStep: Float, zoom: Float)
    fun dispatchWallpaperCommand(action: String?, x: Int, y: Int, z: Int, extras: Bundle?)
    fun windowFocusInTaskChanged(focused: Boolean)

    /** Captured generated metadata only; no Binder/Parcel or oneway execution is emulated. */
    class Stub {
        companion object {
            const val TRANSACTION_resized = 9
            const val TRANSACTION_dispatchAppVisibility = 14
            const val TRANSACTION_showInsets = 11
            const val TRANSACTION_hideInsets = 12
            const val TRANSACTION_dispatchWallpaperOffsets = 17
            const val TRANSACTION_dispatchWallpaperCommand = 18
            const val TRANSACTION_windowFocusInTaskChanged = 8

            /** @return Matching captured generated name, or no mapping for an unknown code. */
            @JvmStatic
            fun getDefaultTransactionName(code: Int): String? = when (code) {
                9 -> "resized"
                14 -> "dispatchAppVisibility"
                11 -> "showInsets"
                12 -> "hideInsets"
                17 -> "dispatchWallpaperOffsets"
                18 -> "dispatchWallpaperCommand"
                8 -> "windowFocusInTaskChanged"
                else -> null
            }
        }
    }
}

/** Deliberately invalid generated metadata for source-only validation regressions. */
internal interface InvalidCallbackMetadata {
    class Stub {
        companion object {
            const val TRANSACTION_resized = 9
            const val TRANSACTION_invalidRange = 0

            /** @return An intentionally wrong generated name, never a platform contract. */
            @JvmStatic
            fun getDefaultTransactionName(code: Int): String? = if (code == 9) "insetsControlChanged" else null
        }
    }
}

/**
 * Independent A14 299fe6f5d6fc6f1af7c3411dcf4e5efdf7217368 WindowManager.java fields.
 * Lines 3149/3170 pin the constants; 3832 and 4497-4537 imply a private mutable zero display field.
 * Lines 4768/4839 preserve it through Parcel; this fixture does not emulate that codec.
 */
internal class PinnedLegacyLayoutFields {
    private var mDisplayFlags: Int = 0
    /** Public mutable instance boolean, as the API 34 source declares it. */
    @JvmField var insetsRoundedCornerFrame: Boolean = false

    companion object {
        const val PRIVATE_FLAG_USE_BLAST = 1 shl 25
        const val PRIVATE_FLAG_FIT_INSETS_CONTROLLED = 1 shl 28
    }
}

/** Independent field shapes of the existing trusted A15/A16 family; bit25 is consume-IME, not BLAST. */
internal class PinnedModernLayoutFields {
    private var mDisplayFlags: Int = 0
    @JvmField var forciblyShownTypes: Int = 0

    companion object {
        const val PRIVATE_FLAG_CONSUME_IME_INSETS = 1 shl 25
        const val PRIVATE_FLAG_FIT_INSETS_CONTROLLED = 1 shl 28
    }
}

/** Deliberately missing the mandatory source field. */
internal class MissingDisplayLayoutFields

/** Deliberately wrong primitive width, despite otherwise private mutable metadata. */
internal class WrongTypeDisplayLayoutFields {
    private var mDisplayFlags: Long = 0L
}

/** Deliberately public rather than private. */
internal class PublicDisplayLayoutFields {
    @JvmField var mDisplayFlags: Int = 0
}

/** Deliberately static rather than an instance field. */
internal class StaticDisplayLayoutFields {
    companion object {
        private var mDisplayFlags: Int = 0
    }
}

/** Deliberately final rather than mutable. */
internal class FinalDisplayLayoutFields {
    private val mDisplayFlags: Int = 0
}

/** Deliberately wrong modern core field type. */
internal class WrongTypeShownLayoutFields {
    @JvmField var forciblyShownTypes: Long = 0L
}

/** Deliberately wrong primitive width for the API 34 rounded-corner hint. */
internal class WrongTypeRoundedLayoutFields {
    @JvmField var insetsRoundedCornerFrame: Int = 0
}

/** Deliberately private rather than public. */
internal class PrivateRoundedLayoutFields {
    private var insetsRoundedCornerFrame: Boolean = false
}

/** Deliberately static rather than an instance field. */
internal class StaticRoundedLayoutFields {
    companion object {
        @JvmField var insetsRoundedCornerFrame: Boolean = false
    }
}

/** Deliberately final rather than mutable. */
internal class FinalRoundedLayoutFields {
    @JvmField val insetsRoundedCornerFrame: Boolean = false
}
