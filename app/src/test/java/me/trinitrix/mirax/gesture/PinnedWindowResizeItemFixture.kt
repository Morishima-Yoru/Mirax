@file:Suppress("unused")

package android.app.servertransaction

import android.view.IWindow
import android.view.WindowRelayoutResult

/** Exact private-final root field from QPR2 45034f06 WindowStateTransactionItem:50; no dispatch emulation. */
abstract class WindowStateTransactionItem(private val mWindow: IWindow)

/**
 * Exact private-final layout field from QPR2 ResizeItem:45-46; payloads are supplied explicitly by tests.
 * No standard sender or constructor is claimed to produce a nonnull controls array.
 */
open class WindowStateResizeItem(window: IWindow, private val mLayout: WindowRelayoutResult?) :
    WindowStateTransactionItem(window)
