package me.trinitrix.mirax.broadcast

/**
 * Debug default for idle broadcast auto-stop.
 *
 * Debug defaults to Off so long lab sessions never expire mid-run.
 * The release source set provides the five-minute value with the same
 * fully qualified name; each build type compiles exactly one of the two.
 */
internal object AutoStopDefaults {
    /** Minutes until an active broadcast turns itself off. 0 disables. */
    const val DEFAULT_MINUTES: Int = 0
}
