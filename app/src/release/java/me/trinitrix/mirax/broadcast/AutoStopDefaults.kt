package me.trinitrix.mirax.broadcast

/**
 * Release default for idle broadcast auto-stop.
 *
 * Release keeps the five-minute default so a phone is never left
 * discoverable by default. The debug source set provides the Off value
 * with the same fully qualified name.
 */
internal object AutoStopDefaults {
    /** Minutes until an active broadcast turns itself off. 0 disables. */
    const val DEFAULT_MINUTES: Int = 5
}
