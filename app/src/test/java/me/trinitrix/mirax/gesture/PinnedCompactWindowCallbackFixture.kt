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
