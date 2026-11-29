package me.trinitrix.mirax.gesture;

import me.trinitrix.mirax.gesture.IGestureLeaseService;

/**
 * Private synchronous App-UID boundary to one AMS-managed G process and one private S1.
 * No root, InputChannel, protection state, global Session, or generic forwarding is provided.
 * Only the sole expected App UID and a positive remote caller PID are admitted. The first open
 * pins that real H PID for all subsequent calls; no UID/PID arguments authorize the caller.
 * Security violations may throw SecurityException. Null means unavailable/terminal, never success.
 * Death may precede any reply and is terminal. Reconnect requires a new G PID and binding epoch;
 * a later H controller must unbind/reconcile auto-rebind instead of silently rearming a generation.
 */
interface IManagedSessionBroker {
    /**
     * G-owned opaque capability and lifetime Binder; null after close.
     * The open protocol registers/links this exact lifetime with W before obtaining W-owned C1.
     */
    IBinder lifetime() = 1;

    /** Actual G PID; not a client-supplied owner identity. */
    int processId() = 2;

    /** Actual H PID pinned by first open/close, or zero before activation. */
    int ownerProcessId() = 3;

    /**
     * H supplies the exact G lifetime, H's remote owner-death Binder, W interface and H's opaque lease.
     * G watches W before registering its own lifetime directly with W, obtains W-owned C1, opens
     * genuine private S1, then pairs that exact Session with W before returning it to H.
     * Returns null on unsupported SDK, unavailable/terminal/duplicate open or failed pairing.
     * No H-supplied raw C1 or PID is accepted. Same-App-UID trusted H must supply the real W interface;
     * descriptors alone cannot attest a Binder's native owner. No replacement S1 in the same G PID.
     */
    IBinder openSession(IBinder lifetime, IBinder ownerDeath, IGestureLeaseService watchdog, IBinder lease) = 4;

    /** Terminal even before open; requires the exact lifetime and, once pinned, the same H PID. */
    void close(IBinder lifetime) = 5;

    /**
     * Called only by pinned H after S1 pairing and W root registration. Pins one remote live R1,
     * checks control-observer ownership on G main, then directly acknowledges readiness to W.
     * False means terminal/unavailable; a failed acknowledgement retires this G activation.
     * This enables the future single add, not native-input success or protection Active.
     */
    boolean prepareWindowRoute(IBinder lifetime, IBinder canonicalR1) = 6;
}
