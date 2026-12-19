package me.trinitrix.mirax.session

/**
 * Debug fixture modes offered on the next connection only.
 *
 * Tests inject modes here without persisting them into session settings.
 * The release source set provides an empty read-only set with the same
 * fully qualified name.
 */
internal object ProjectionFixtureDefaults {
    @Volatile
    var offeredModes: Set<VideoMode> = emptySet()
}
