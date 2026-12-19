package me.trinitrix.mirax.session

/**
 * Release default for debug fixture modes.
 *
 * Release never offers fixture modes. The debug source set supplies mutable
 * test fixture modes with the same fully qualified name.
 */
internal object ProjectionFixtureDefaults {
    val offeredModes: Set<VideoMode> get() = emptySet()
}
