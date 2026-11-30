package me.trinitrix.mirax.gesture

/** Managed broker slot for alternating standby/prewarm activations. */
internal enum class BrokerSlot {
    A,
    B;

    /** @return The other fixed slot, used for the next generation's standby. */
    fun opposite(): BrokerSlot = if (this == A) B else A

    /** @return Watchdog process suffix isolating this slot's lease service. */
    fun watchdogProcessSuffix(): String =
        if (this == A) GestureSessionProcess.WATCHDOG_SLOT_A_SUFFIX else GestureSessionProcess.WATCHDOG_SLOT_B_SUFFIX

    companion object {
        /** @return Fixed slot for the epoch number, odd for A and even for B. */
        fun forEpoch(number: Long): BrokerSlot = if (number % 2L == 1L) A else B
    }
}

/** Exact ordinary-broker identity and min eligibility; ABI admission belongs to the local contract. */
internal object GestureSessionProcess {
    const val APP_PACKAGE = "me.trinitrix.mirax"
    const val SLOT_A_PROCESS_NAME = "$APP_PACKAGE:gesture_slot_a"
    const val SLOT_B_PROCESS_NAME = "$APP_PACKAGE:gesture_slot_b"
    const val WATCHDOG_SLOT_A_SUFFIX = "gesture_lease_a"
    const val WATCHDOG_SLOT_B_SUFFIX = "gesture_lease_b"

    /** @return Whether only the dedicated broker must skip normal Mirax application initialization. */
    fun isBrokerProcess(processName: String?): Boolean =
        processName == SLOT_A_PROCESS_NAME || processName == SLOT_B_PROCESS_NAME

    /**
     * @param processName Actual Application process name, never caller-provided IPC metadata.
     * @param processUid Actual local process UID.
     * @param expectedAppUid UID from this service's own application metadata.
     * @return Whether self-retirement is confined to this exact process and normal application UID.
     */
    fun permitsRetirement(processName: String?, processUid: Int, expectedAppUid: Int): Boolean =
        isBrokerProcess(processName) && processUid == expectedAppUid &&
            processUid % 100_000 in 10_000..19_999

    /** @return Min eligibility only; a complete local runtime contract is still mandatory. */
    fun supportsSdk(sdk: Int): Boolean = sdk >= 34
}
