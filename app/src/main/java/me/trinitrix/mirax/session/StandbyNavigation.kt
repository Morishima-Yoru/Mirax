package me.trinitrix.mirax.session

/**
 * Single source-of-truth destination for dual-home and nested section navigation.
 */
enum class StandbyDestination {
    STANDBY,
    DASHBOARD,
    HISTORY,
    HISTORY_LOG,
    BROADCAST,
    PICTURE,
    CUSTOM,
    MODES,
    RATES,
    CONTROL,
    APP,
    LANGUAGE,
    APPEARANCE,
    ABOUT,
}

/**
 * Visible pages for the current window. A reserved end pane may be empty.
 *
 * @property start Page shown at the start of the window.
 * @property end Immediate child, if visible beside its parent.
 * @property reserveEnd Whether the start pane occupies only half the window.
 */
internal data class StandbyPanes(
    val start: StandbyDestination,
    val end: StandbyDestination? = null,
    val reserveEnd: Boolean = end != null,
)

/**
 * Pure typed navigation state integrating homes, origins, and hierarchy.
 *
 * @property current Currently active screen.
 * @property homeOrigin Origin home used when nested screens return.
 */
data class StandbyNavigationState(
    val current: StandbyDestination = StandbyDestination.STANDBY,
    val homeOrigin: StandbyDestination = StandbyDestination.STANDBY,
) {
    companion object {
        /**
         * @param page Destination saved by the last activity, possibly from a previous version.
         * @param home Saved origin for Back.
         * @return A valid route without reopening transient dialogs.
         */
        fun restore(page: String?, home: String?): StandbyNavigationState {
            val target = when (page) {
                "SCALE" -> StandbyDestination.PICTURE
                "GENERAL" -> StandbyDestination.BROADCAST
                "ADVANCED" -> StandbyDestination.CONTROL
                else -> StandbyDestination.entries.firstOrNull { it.name == page } ?: StandbyDestination.STANDBY
            }
            val origin = if (home == StandbyDestination.DASHBOARD.name) {
                StandbyDestination.DASHBOARD
            } else {
                StandbyDestination.STANDBY
            }
            return StandbyNavigationState(homeOrigin = origin).navigateTo(target)
        }
    }

    /**
     * Switch to another home root. Replaces both current and root origin.
     *
     * @param home Target home root (must be STANDBY or DASHBOARD).
     * @return State with [current] and [homeOrigin] replaced.
     */
    fun openHome(home: StandbyDestination): StandbyNavigationState {
        val root = if (home == StandbyDestination.DASHBOARD) {
            StandbyDestination.DASHBOARD
        } else {
            StandbyDestination.STANDBY
        }
        return copy(current = root, homeOrigin = root)
    }

    /**
     * Open a destination. If [destination] is a home, it replaces the root.
     *
     * @param destination Target screen.
     * @return Updated navigation state.
     */
    fun navigateTo(destination: StandbyDestination): StandbyNavigationState {
        return if (destination == StandbyDestination.STANDBY || destination == StandbyDestination.DASHBOARD) {
            openHome(destination)
        } else {
            copy(current = destination)
        }
    }

    /**
     * Resolve the logical parent destination for backward navigation.
     *
     * @return Parent destination, or null if already at a home root.
     */
    fun parent(): StandbyDestination? {
        return when (current) {
            StandbyDestination.STANDBY, StandbyDestination.DASHBOARD -> null
            StandbyDestination.HISTORY, StandbyDestination.ABOUT -> StandbyDestination.STANDBY
            StandbyDestination.BROADCAST, StandbyDestination.PICTURE,
            StandbyDestination.CONTROL, StandbyDestination.APP -> homeOrigin
            StandbyDestination.LANGUAGE, StandbyDestination.APPEARANCE -> StandbyDestination.APP
            StandbyDestination.RATES -> StandbyDestination.MODES
            StandbyDestination.HISTORY_LOG -> StandbyDestination.HISTORY
            StandbyDestination.CUSTOM, StandbyDestination.MODES -> StandbyDestination.PICTURE
        }
    }

    /** @return Whether the leading control opens the drawer instead of navigating Back. */
    internal fun showsMenu(): Boolean = current != StandbyDestination.ABOUT && when (parent()) {
        null, StandbyDestination.STANDBY, StandbyDestination.DASHBOARD -> true
        else -> false
    }

    /**
     * @param widthDp Usable window width after system insets.
     * @return Only the current page and, on a wide screen, its direct section parent.
     */
    internal fun panes(widthDp: Int): StandbyPanes {
        if (widthDp < 600 || current == StandbyDestination.ABOUT) return StandbyPanes(current)
        return when (val section = parent()) {
            null -> StandbyPanes(current)
            StandbyDestination.STANDBY, StandbyDestination.DASHBOARD -> StandbyPanes(current, reserveEnd = true)
            else -> StandbyPanes(section, current)
        }
    }

    /**
     * Step back to the parent. Reaching either home makes it the new origin.
     *
     * @return State navigated to parent, or null if already at a root.
     */
    fun stepUp(): StandbyNavigationState? {
        val parentDest = parent() ?: return null
        return navigateTo(parentDest)
    }
}

/**
 * Pure 2-second confirmation tracker for root Back exit.
 *
 * @param timeoutMs Timeout window in milliseconds.
 * @param clock Function providing current time in milliseconds.
 */
class RootExitConfirmation(
    private val timeoutMs: Long = 2_000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private var pendingSince: Long? = null

    /**
     * Whether a confirmation request is currently active within the timeout window.
     */
    val isPending: Boolean
        get() {
            val since = pendingSince ?: return false
            val now = clock()
            return now - since in 0..timeoutMs
        }

    /**
     * Arm or consume confirmation on Back press.
     *
     * @return True if this is the second press within timeout (caller should exit);
     *         False if this is the first press (caller should show toast).
     */
    fun onPress(): Boolean {
        if (isPending) {
            reset()
            return true
        }
        pendingSince = clock()
        return false
    }

    /**
     * Cancel pending exit on navigation, backgrounding, or overlay events.
     */
    fun reset() {
        pendingSince = null
    }
}
