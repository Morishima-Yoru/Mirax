package me.trinitrix.mirax.session

/**
 * Release default for Shizuku permission requests.
 *
 * Release asks once per process after app initialization when Shizuku runs
 * unauthorized and no WFD owner resolves. The debug source set provides
 * [ShizukuRequestPolicy.DEBUG] with the same fully qualified name.
 */
internal object ShizukuRequestDefaults {
    val POLICY: ShizukuRequestPolicy = ShizukuRequestPolicy.RELEASE
}
