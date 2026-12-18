package me.trinitrix.mirax.session

/**
 * Debug default for Shizuku permission requests.
 *
 * Debug never asks for Shizuku authorization so UI suites and the adb-shell
 * Helper debug workflow avoid the permission dialog. The release source set
 * provides [ShizukuRequestPolicy.RELEASE] with the same fully qualified name.
 */
internal object ShizukuRequestDefaults {
    val POLICY: ShizukuRequestPolicy = ShizukuRequestPolicy.DEBUG
}
