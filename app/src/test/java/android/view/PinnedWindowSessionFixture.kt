@file:Suppress("unused")

package android.view

import android.graphics.Rect
import android.graphics.Region
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.util.MergedConfiguration
import android.view.inputmethod.ImeTracker
import android.window.ClientWindowFrames
import android.window.OnBackInvokedCallbackInfo

/** Declaration-only SDK 34/36 fixture; does not emulate Parcel, Binder, or native resource behavior. */
interface IWindow : IInterface

/** Declaration-only hidden return interface. */
interface IWindowId : IInterface

/** Declaration-only native out parameter; deliberately does not model FDs. */
class InputChannel

/** Declaration-only hidden out parameter. */
class InsetsState

/** Typed control payload fixture with counters only; it does not model native handles or FDs. */
class InsetsSourceControl {
    open class Array {
        var releaseCount = 0
            private set
        var releaseFailure: RuntimeException? = null

        /** Counts only synthetic releases; optional failures retain their original cause. */
        fun release() {
            releaseFailure?.let { throw it }
            releaseCount++
        }
    }
}

/** Nullable payload declaration only; this is not a model of any platform constructor/producer. */
class WindowRelayoutResult {
    @JvmField
    var activeControls: InsetsSourceControl.Array? = null
}

/** Deliberately foreign declaration for a same-name overload denial. */
interface ForeignIWindow : IInterface

/** Single per-operation dispatch fixture: baseline add/relayout and the captured six-argument insets codec. */
interface IWindowSession : IInterface {
    /** Declaration-only generated metadata; no Binder transport or native behavior is emulated. */
    class Stub {
        companion object {
            const val TRANSACTION_addToDisplayAsUser = 2
            @JvmStatic
            fun getDefaultTransactionName(code: Int): String? = if (code == 2) "addToDisplayAsUser" else null
        }
    }
    fun addToDisplayAsUser(window: IWindow, attrs: WindowManager.LayoutParams?, visibility: Int,
        displayId: Int, userId: Int, requestedVisibleTypes: Int, channel: InputChannel?,
        insets: InsetsState?, controls: InsetsSourceControl.Array?, frame: Rect?, scale: FloatArray?): Int
    fun relayout(window: IWindow, attrs: WindowManager.LayoutParams?, width: Int, height: Int,
        visibility: Int, flags: Int, seq: Int, lastSyncSeq: Int, result: WindowRelayoutResult?): Int
    fun relayoutAsync(window: IWindow, attrs: WindowManager.LayoutParams?, width: Int, height: Int,
        visibility: Int, flags: Int, seq: Int, lastSyncSeq: Int)
    fun remove(clientToken: IBinder)
    fun outOfMemory(window: IWindow): Boolean
    fun setInsets(window: IWindow, touchableInsets: Int, content: Rect?, visible: Rect?, region: Region?, minimized: Rect?)
    fun finishDrawing(window: IWindow, transaction: SurfaceControl.Transaction?, seqId: Int)
    fun clearTouchableRegion(window: IWindow)
    fun cancelDraw(window: IWindow): Boolean
    fun reportSystemGestureExclusionChanged(window: IWindow, rects: List<Rect>?)
    fun reportKeepClearAreasChanged(window: IWindow, restricted: List<Rect>?, unrestricted: List<Rect>?)
    fun dragRecipientEntered(window: IWindow)
    fun dragRecipientExited(window: IWindow)
    fun reportDropResult(window: IWindow, consumed: Boolean)
    fun cancelDragAndDrop(dragToken: IBinder, skipAnimation: Boolean)
    fun pokeDrawLock(window: IBinder)
    fun onRectangleOnScreenRequested(token: IBinder, rectangle: Rect?)
    fun wallpaperOffsetsComplete(window: IBinder)
    fun wallpaperCommandComplete(window: IBinder, bundle: Bundle?)
    fun getWindowId(window: IBinder): IWindowId?
    fun setOnBackInvokedCallbackInfo(window: IWindow, callback: OnBackInvokedCallbackInfo?)
    fun updateTapExcludeRegion(window: IWindow, region: Region?)
    fun updateRequestedVisibleTypes(window: IWindow, types: Int, statsToken: ImeTracker.Token?)
    fun updateAnimatingTypes(window: IWindow, types: Int, statsToken: ImeTracker.Token?)
    fun reportDecorViewGestureInterceptionChanged(window: IWindow, intercepted: Boolean)
    fun moveFocusToAdjacentWindow(window: IWindow, direction: Int): Boolean
    fun notifyImeWindowVisibilityChangedFromClient(window: IWindow, visible: Boolean, token: ImeTracker.Token?)
    fun setWallpaperPosition(windowToken: IBinder, x: Float, y: Float, xStep: Float, yStep: Float)
}

/** Captured matching framework codec; final Rect is minimized-IME INPUT geometry, not a capability. */
interface CapturedInsetsDeclarations {
    fun setInsets(window: IWindow, touchableInsets: Int, content: Rect?, visible: Rect?, region: Region?, minimized: Rect?)
}

/** Unchanged supported declarations read independently from the pinned A14/A15/A16 AIDL sources. */
interface StandardWindowSessionDeclarations {
    fun addToDisplayAsUser(window: IWindow, attrs: WindowManager.LayoutParams?, visibility: Int,
        layerStackId: Int, userId: Int, requestedVisibleTypes: Int, channel: InputChannel?,
        insets: InsetsState?, controls: InsetsSourceControl.Array?, frame: Rect?, scale: FloatArray?): Int
    fun relayoutAsync(window: IWindow, attrs: WindowManager.LayoutParams?, width: Int, height: Int,
        visibility: Int, flags: Int, seq: Int, lastSyncSeq: Int)
    fun outOfMemory(window: IWindow): Boolean
    fun setInsets(window: IWindow, touchableInsets: Int, content: Rect?, visible: Rect?, region: Region?)
    fun finishDrawing(window: IWindow, transaction: SurfaceControl.Transaction?, seqId: Int)
    fun clearTouchableRegion(window: IWindow)
    fun cancelDraw(window: IWindow): Boolean
    fun reportSystemGestureExclusionChanged(window: IWindow, rects: List<Rect>?)
    fun reportKeepClearAreasChanged(window: IWindow, restricted: List<Rect>?, unrestricted: List<Rect>?)
    fun dragRecipientEntered(window: IWindow)
    fun dragRecipientExited(window: IWindow)
    fun reportDropResult(window: IWindow, consumed: Boolean)
    fun cancelDragAndDrop(dragToken: IBinder, skipAnimation: Boolean)
    fun pokeDrawLock(window: IBinder)
    fun onRectangleOnScreenRequested(token: IBinder, rectangle: Rect?)
    fun wallpaperOffsetsComplete(window: IBinder)
    fun wallpaperCommandComplete(window: IBinder, bundle: Bundle?)
    fun getWindowId(window: IBinder): IWindowId?
    fun setOnBackInvokedCallbackInfo(window: IWindow, callback: OnBackInvokedCallbackInfo?)
    fun updateTapExcludeRegion(window: IWindow, region: Region?)
}

/** A15 4e43ad12 retains BOTH relayout paths and adds fromIme to both haptic calls. */
interface Api35WindowSessionDeclarations : StandardWindowSessionDeclarations {
    fun remove(clientToken: IBinder)
    fun relayout(window: IWindow, attrs: WindowManager.LayoutParams?, width: Int, height: Int,
        visibility: Int, flags: Int, seq: Int, lastSyncSeq: Int, result: WindowRelayoutResult?): Int
    fun relayoutLegacy(window: IWindow, attrs: WindowManager.LayoutParams?, width: Int, height: Int,
        visibility: Int, flags: Int, seq: Int, lastSyncSeq: Int, frames: ClientWindowFrames?,
        config: MergedConfiguration?, surface: SurfaceControl?, insets: InsetsState?,
        controls: InsetsSourceControl.Array?, bundle: Bundle?): Int
    fun performHapticFeedback(effectId: Int, always: Boolean, fromIme: Boolean): Boolean
    fun performHapticFeedbackAsync(effectId: Int, always: Boolean, fromIme: Boolean)
    fun updateRequestedVisibleTypes(window: IWindow, types: Int)
    fun reportDecorViewGestureInterceptionChanged(window: IWindow, intercepted: Boolean)
    fun moveFocusToAdjacentWindow(window: IWindow, direction: Int): Boolean
}

/** A14 root-facing declarations; not a baseline fixture with a production-generated patch. */
interface Sdk34WindowSessionDeclarations : StandardWindowSessionDeclarations {
    fun remove(window: IWindow)
    fun relayout(window: IWindow, attrs: WindowManager.LayoutParams?, width: Int, height: Int,
        visibility: Int, flags: Int, seq: Int, lastSyncSeq: Int, frames: ClientWindowFrames?,
        config: MergedConfiguration?, surface: SurfaceControl?, insets: InsetsState?,
        controls: InsetsSourceControl.Array?, bundle: Bundle?): Int
    fun performHapticFeedback(effectId: Int, always: Boolean): Boolean
    fun performHapticFeedbackAsync(effectId: Int, always: Boolean)
    fun updateRequestedVisibleTypes(window: IWindow, types: Int)
    fun updatePointerIcon(window: IWindow)
}

/** A16 baseline declarations, independently pinned separately from compact-add QPR declarations. */
interface Aosp36WindowSessionDeclarations : StandardWindowSessionDeclarations {
    fun remove(clientToken: IBinder)
    fun relayout(window: IWindow, attrs: WindowManager.LayoutParams?, width: Int, height: Int,
        visibility: Int, flags: Int, seq: Int, lastSyncSeq: Int, result: WindowRelayoutResult?): Int
    fun updateRequestedVisibleTypes(window: IWindow, types: Int, statsToken: ImeTracker.Token?)
    fun updateAnimatingTypes(window: IWindow, types: Int, statsToken: ImeTracker.Token?)
    fun reportDecorViewGestureInterceptionChanged(window: IWindow, intercepted: Boolean)
    fun moveFocusToAdjacentWindow(window: IWindow, direction: Int): Boolean
    fun notifyImeWindowVisibilityChangedFromClient(window: IWindow, visible: Boolean, token: ImeTracker.Token?)
}

/** Shared pinned declarations read from QPR1 33b96ce8 and QPR2 45034f06, not baseline replacements. */
interface QprWindowSessionDeclarations {
    fun addToDisplayAsUser(window: IWindow, attrs: WindowManager.LayoutParams?, visibility: Int,
        layerStackId: Int, userId: Int, requestedVisibleTypes: Int, channel: InputChannel?,
        result: WindowRelayoutResult?): Int
    fun relayout(window: IWindow, attrs: WindowManager.LayoutParams?, width: Int, height: Int,
        visibility: Int, flags: Int, seq: Int, lastSyncSeq: Int, result: WindowRelayoutResult?,
        surface: SurfaceControl?): Int
    fun relayoutAsync(window: IWindow, attrs: WindowManager.LayoutParams?, width: Int, height: Int,
        visibility: Int, flags: Int, seq: Int, lastSyncSeq: Int)
    fun remove(clientToken: IBinder)
    fun outOfMemory(window: IWindow): Boolean
    fun setInsets(window: IWindow, touchableInsets: Int, content: Rect?, visible: Rect?, region: Region?)
    fun finishDrawing(window: IWindow, transaction: SurfaceControl.Transaction?, seqId: Int)
    fun clearTouchableRegion(window: IWindow)
    fun cancelDraw(window: IWindow, seqId: Int): Boolean
    fun reportSystemGestureExclusionChanged(window: IWindow, rects: List<Rect>?)
    fun reportKeepClearAreasChanged(window: IWindow, restricted: List<Rect>?, unrestricted: List<Rect>?)
    fun dragRecipientEntered(window: IWindow)
    fun dragRecipientExited(window: IWindow)
    fun reportDropResult(window: IWindow, consumed: Boolean)
    fun cancelDragAndDrop(dragToken: IBinder, skipAnimation: Boolean)
    fun pokeDrawLock(window: IBinder)
    fun onRectangleOnScreenRequested(token: IBinder, rectangle: Rect?, source: Int)
    fun getWindowId(window: IBinder): IWindowId?
    fun setOnBackInvokedCallbackInfo(window: IWindow, callback: OnBackInvokedCallbackInfo?)
    fun updateTapExcludeRegion(window: IWindow, region: Region?)
    fun updateRequestedVisibleTypes(window: IWindow, types: Int, statsToken: ImeTracker.Token?)
    fun updateAnimatingTypes(window: IWindow, types: Int, statsToken: ImeTracker.Token?)
    fun reportDecorViewGestureInterceptionChanged(window: IWindow, intercepted: Boolean)
    fun moveFocusToAdjacentWindow(window: IWindow, direction: Int): Boolean
    fun notifyImeWindowVisibilityChangedFromClient(window: IWindow, visible: Boolean, token: ImeTracker.Token?)
}

/** QPR1 retains both wallpaper completion declarations in the pinned method set. */
interface Qpr1WindowSessionDeclarations : QprWindowSessionDeclarations {
    fun wallpaperOffsetsComplete(window: IBinder)
    fun wallpaperCommandComplete(window: IBinder, bundle: Bundle?)
}

/** QPR2 explicitly has neither wallpaper completion declaration. */
interface Qpr2WindowSessionDeclarations : QprWindowSessionDeclarations
