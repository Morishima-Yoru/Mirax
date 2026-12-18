package me.trinitrix.mirax.session

/**
 * Build-type policy for Shizuku permission requests (ADR 0012).
 *
 * [DEBUG] never requests Shizuku permission from any path so device suites and
 * the adb-shell Helper debug workflow stay dialog-free; an already authorized
 * Shizuku service still resolves as WFD owner.
 *
 * [RELEASE] asks once per process after app initialization when Shizuku runs
 * unauthorized and no WFD owner resolves; explicit fallback actions (Quick
 * Settings tile and the broadcast-unavailable dialog) keep asking when
 * offerable.
 */
enum class ShizukuRequestPolicy {
    DEBUG,
    RELEASE,
    ;

    /** Whether any path may open the Shizuku authorization dialog. */
    val requestsPermission: Boolean
        get() = this == RELEASE
}
