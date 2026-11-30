package me.trinitrix.mirax.gesture;

/**
 * Capability handle for one registered H window route (A1 -> R1).
 * Held by H; exposes the W-owned canonical IWindow R1 and the fixed-S1 add-only gate.
 */
interface IWindowRoute {
    /** Returns the W-owned canonical android.view.IWindow R1. */
    IBinder getCanonicalWindow();

    /** Returns the W-owned add-only android.view.IWindowSession gate. */
    IBinder getAddGate();
}
