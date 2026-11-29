package me.trinitrix.mirax.gesture

/** Exact ordinary-broker identity and min eligibility; ABI admission belongs to the local contract. */
internal object GestureSessionProcess {
    const val APP_PACKAGE = "me.trinitrix.mirax"
    const val PROCESS_NAME = "$APP_PACKAGE:gesture_session"

    /** @return Whether only the dedicated broker must skip normal Mirax application initialization. */
    fun isBrokerProcess(processName: String?): Boolean = processName == PROCESS_NAME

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
