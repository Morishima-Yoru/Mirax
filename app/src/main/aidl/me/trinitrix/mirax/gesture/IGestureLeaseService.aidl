package me.trinitrix.mirax.gesture;

import me.trinitrix.mirax.gesture.IWindowRoute;

/**
 * Private capability for one activation in a dedicated, non-daemon shell Shizuku UserService.
 * No input, window, or protection state is created by this interface.
 * Security violations throw SecurityException. Retirement can race any IPC reply;
 * Binder death is terminal too. Unbinding alone is not a recovery guarantee.
 */
interface IGestureLeaseService {
    /** Terminal/expired deadline sentinel; valid deadlines use server elapsedRealtime milliseconds. */
    const long NO_DEADLINE_MS = -1;

    /**
     * Issues an opaque Binder token once, pinning the actual caller UID/PID and owner-death Binder.
     * Returns null if this helper already armed or retired; it cannot re-arm.
     */
    IBinder arm(IBinder ownerDeath) = 1;

    /**
     * Renews only H to server now + 3000 and returns the actual effective min(H, tracked G-main).
     * Returns NO_DEADLINE_MS if either member expired or closed; never resurrects the activation.
     */
    long renew(IBinder lease) = 2;

    /** Returns the current authoritative deadline, or NO_DEADLINE_MS after expiry/closure. */
    long deadline(IBinder lease) = 3;

    /** Closes idempotently and returns NO_DEADLINE_MS, including when already expired/closed. */
    long release(IBinder lease) = 4;

    /**
     * Called synchronously by G, not H. Claims one actual remote G PID under the active exact lease,
     * links its exact lifetime death, initializes G-main tracking once to server now + 3000 without
     * renewing H, then returns W-owned android.view.IWindowSessionCallback C1.
     * Returns null on unsupported SDK or terminal/link failure; never rearms. Bad/duplicate claims reject.
     * No caller-supplied PID authenticates G. Binder descriptors do not prove native ownership;
     * same-App-UID trusted code must supply G's own lifetime Binder.
     */
    IBinder registerManagedOwner(IBinder lease, IBinder managedLifetime) = 5;

    /**
     * Called synchronously only by the recorded G PID with the exact lease/lifetime. Pairs its single
     * genuine remote android.view.IWindowSession S1 once, with no substitution or privileged add.
     * Returns false if terminal; invalid/duplicate handles reject. Death/expiry may race any reply.
     */
    boolean pairManagedSession(IBinder lease, IBinder managedLifetime, IBinder session) = 6;

    /**
     * Registers the exact H client window A1 under the active lease after G/S1 pairing,
     * links A1 death, establishes canonical R1 and the fixed-S1 add gate, and returns the route handle.
     * The gate cannot claim add until the registered G directly acknowledges this exact R1 as READY.
     * Only the original H caller UID and PID may invoke this. Bad/duplicate registration rejects.
     * Pins H's own genuine WindowContext/applyTokens identities once (windowToken may be null).
     * These are trusted H metadata, not native ownership proof; user/display/shape are not configurable.
     */
    IWindowRoute registerWindowRoute(IBinder lease, IBinder clientWindow,
            IBinder windowToken, IBinder windowContextToken) = 7;

    /**
     * Called synchronously by the actual registered G UID/PID, never H, with exact lease/lifetime/R1.
     * Requires current paired S1 and registered R1, then transitions REGISTERED to READY once.
     * False is terminal; close/death/expiry wins. No renewal or native-input success is granted.
     */
    boolean noteManagedRootReady(IBinder lease, IBinder managedLifetime, IBinder canonicalR1) = 8;

    /**
     * Registered G only, including before S1 pairing: renews only G-main and returns effective min(H,G).
     * Requires actual registered G UID/PID and exact lease/lifetime; no PID or timestamp argument.
     * G's trusted main-Looper sender proves the source path, not Binder thread identity.
     * NO_DEADLINE_MS is terminal; pulses never arm missing tracking or renew H.
     */
    long noteManagedMainPulse(IBinder lease, IBinder managedLifetime) = 9;

    /**
     * Reserved stock Shizuku destroy: fixed shell UID 2000 and oneway, with no descriptor prerequisite.
     * Oneway has no reliable sender PID; another shell process holding this Binder is indistinguishable.
     * App owners must release their exact token instead. Generated transaction must be 16777115.
     */
    oneway void destroy() = 16777114;
}
