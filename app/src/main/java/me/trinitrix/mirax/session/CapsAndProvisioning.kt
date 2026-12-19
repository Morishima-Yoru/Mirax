package me.trinitrix.mirax.session

/**
 * Stateless video-mode catalog, validation and one-time provisioning helpers.
 * Persisted values live in the settings module; this object only derives rules.
 */
internal object CapsAndProvisioning {
    fun commitPreferredModeText(settings: SessionSettings, text: String): SessionSettings {
        val fallbackRefresh = settings.preferredMode?.refreshHz ?: 60
        return when (val result = PreferredModeCorrection.parse(text, fallbackRefresh)) {
            PreferredModeCorrection.ParseResult.Cleared -> {
                if (settings.preferredMode == null) {
                    settings
                } else {
                    settings.copy(preferredMode = null, provisioningConsumed = true)
                }
            }
            PreferredModeCorrection.ParseResult.Unparseable -> settings
            is PreferredModeCorrection.ParseResult.Accepted -> {
                settings.copy(preferredMode = result.mode, provisioningConsumed = true)
            }
        }
    }

    fun setStandardModeChecked(settings: SessionSettings, mode: VideoMode, checked: Boolean): SessionSettings {
        if (mode !in selectableModes(settings)) return settings
        val next = if (checked) settings.checkedStandardModes + mode else settings.checkedStandardModes - mode
        return settings.copy(checkedStandardModes = next)
    }

    fun setStandardModesChecked(
        settings: SessionSettings,
        modes: Collection<VideoMode>,
        checked: Boolean,
    ): SessionSettings {
        val catalog = selectableModes(settings)
        val known = modes.filter { it in catalog }.toSet()
        if (known.isEmpty()) return settings
        val next = if (checked) settings.checkedStandardModes + known else settings.checkedStandardModes - known
        return settings.copy(checkedStandardModes = next)
    }

    fun setMaxVideoBitrateBps(settings: SessionSettings, bps: Long): SessionSettings =
        settings.copy(maxVideoBitrateBps = StandardVideoModes.clampMaxBitrateBps(bps))

    fun addCustomMode(settings: SessionSettings, width: Int, height: Int, refreshHz: Int): SessionSettings {
        val mode = PreferredModeCorrection.correct(width, height, refreshHz) ?: return settings
        if (mode in settings.customModes) return settings
        return settings.copy(customModes = settings.customModes + mode)
    }

    fun removeCustomMode(settings: SessionSettings, mode: VideoMode): SessionSettings {
        val next = settings.customModes.filter { it != mode }
        val preferred = if (settings.preferredMode == mode) null else settings.preferredMode
        return settings.copy(customModes = next, preferredMode = preferred)
    }

    fun moveCustomMode(settings: SessionSettings, from: Int, to: Int): SessionSettings {
        if (from !in settings.customModes.indices || to !in settings.customModes.indices || from == to) return settings
        val next = settings.customModes.toMutableList()
        val moved = next.removeAt(from)
        next.add(to, moved)
        return settings.copy(customModes = next)
    }

    fun useThisScreen(
        settings: SessionSettings,
        reading: WmSizeReading,
        pictureRotationDegrees: Int,
    ): SessionSettings {
        val refresh = settings.preferredMode?.refreshHz ?: 60
        val (width, height) = visiblePictureAxes(reading.chosenWidth, reading.chosenHeight, pictureRotationDegrees)
        val corrected = PreferredModeCorrection.correct(width, height, refresh)
        return settings.copy(
            preferredMode = corrected ?: settings.preferredMode,
            provisioningConsumed = true,
        )
    }

    fun applyProvisioningWmSize(
        settings: SessionSettings,
        reading: WmSizeReading,
        pictureRotationDegrees: Int,
    ): Pair<SessionSettings, Boolean> {
        if (settings.provisioningConsumed || settings.preferredMode != null) {
            return settings.copy(provisioningConsumed = true) to false
        }
        val (width, height) = visiblePictureAxes(reading.chosenWidth, reading.chosenHeight, pictureRotationDegrees)
        val mode = PreferredModeCorrection.correct(width, height, 60)
            ?.takeIf { !MicrosoftVideoModes.contains(it) || it in resolveNextAdvertisementModes(settings) }
        return settings.copy(
            preferredMode = mode ?: settings.preferredMode,
            provisioningConsumed = true,
        ) to true
    }

    fun consumeProvisioning(settings: SessionSettings): SessionSettings =
        settings.copy(provisioningConsumed = true)

    fun resolveNextAdvertisementModes(settings: SessionSettings): Set<VideoMode> {
        val checked = settings.checkedStandardModes.intersect(selectableModes(settings).toSet())
        return (checked + settings.customModes.toSet() + listOfNotNull(settings.preferredMode).toSet())
            .filter { !MicrosoftVideoModes.contains(it) || it in MicrosoftVideoModes.catalog() }
            .toSet()
    }

    private fun selectableModes(settings: SessionSettings): List<VideoMode> =
        StandardVideoModes.catalog(settings.maxVideoBitrateBps) + MicrosoftVideoModes.catalog()

    fun visiblePictureAxes(baseWidth: Int, baseHeight: Int, rotationDegrees: Int): Pair<Int, Int> {
        return when (rotationDegrees) {
            90, 270 -> baseHeight to baseWidth
            else -> baseWidth to baseHeight
        }
    }

    fun distinctModes(modes: List<VideoMode>): List<VideoMode> {
        val seen = LinkedHashSet<VideoMode>()
        val ordered = ArrayList<VideoMode>(modes.size)
        for (mode in modes) {
            if (seen.add(mode)) {
                ordered.add(mode)
            }
        }
        return ordered
    }
}
