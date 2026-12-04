package me.trinitrix.mirax.wfd

/**
 * One contact inside a UIBC touch report.
 *
 * [id] is the stable contact identifier, from 0 up to the contact maximum minus
 * one. It follows the contact and is independent of the entry's position in the
 * packed report.
 * [x] and [y] are picture pixels, origin at the top left.
 */
data class UibcContact(
    val id: Int,
    val x: Int,
    val y: Int,
    val tip: Boolean,
)

/**
 * One contact inside a UIBC pen / stylus report.
 *
 * [x] and [y] are picture pixels, origin at the top left.
 * [tip] indicates contact with the screen surface.
 * [inRange] indicates whether the pen is detectable (hovering or touching).
 * [barrel] indicates the side button is depressed.
 * [eraser] indicates eraser mode or eraser button is active.
 * [pressure] is the tip pressure, normalized to 0..4095.
 */
data class UibcPenContact(
    val x: Int,
    val y: Int,
    val tip: Boolean,
    val inRange: Boolean,
    val barrel: Boolean = false,
    val eraser: Boolean = false,
    val pressure: Int = 0,
)

/** Held USB mouse button bits and relative X/Y and scroll steps. */
internal data class UibcMouseInput(val buttons: Int, val dx: Int = 0, val dy: Int = 0, val wheel: Int = 0, val pan: Int = 0)

/**
 * Wi-Fi Display UIBC HIDC packets for touch, pen, keyboard and mouse.
 *
 * The 4-byte header is version 0, no timestamp, input category HIDC, and the
 * length of the whole TCP payload. The HIDC body is USB path, HID type,
 * usage (0 input report, 1 report descriptor), a big-endian length, then the
 * HID bytes. Type 2 uses independent single-contact touch collections and a pen
 * collection on the same socket; each logical range is the negotiated picture size.
 * The packed type-3 descriptor is retained only for isolated diagnostics.
 */
object UibcPackets {
    const val HID_KEYBOARD: Int = 0
    const val HID_MOUSE: Int = 1
    const val HID_SINGLE_TOUCH: Int = 2
    const val HID_MULTI_TOUCH: Int = 3
    const val KEYBOARD_MODIFIER_MIN: Int = 0xE0
    const val KEYBOARD_MODIFIER_MAX: Int = 0xE7
    const val MOUSE_BUTTON_MASK: Int = 0x07
    private const val KEYBOARD_KEY_SLOTS: Int = 6
    const val USAGE_INPUT_REPORT: Int = 0
    const val USAGE_REPORT_DESCRIPTOR: Int = 1
    const val MAX_CONTACTS: Int = 10
    const val MAX_PEN_PRESSURE: Int = 4095

    /** @return the digitizer slot count, or zero for a non-digitizer type. */
    fun maxContacts(hidType: Int?): Int = when (hidType) {
        HID_SINGLE_TOUCH, HID_MULTI_TOUCH -> MAX_CONTACTS
        else -> 0
    }

    /** Standard eight-byte keyboard input: modifiers, reserved byte, six key usages. */
    fun keyboardDescriptor(): ByteArray = byteArrayOf(
        0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01, // Keyboard Application
        0x05, 0x07, 0x19, 0xE0.toByte(), 0x29, 0xE7.toByte(), // Left Ctrl through Right Meta
        0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
        0x75, 0x08, 0x95.toByte(), 0x01, 0x81.toByte(), 0x01, // Reserved byte
        0x19, 0x00, 0x29, 0x65, 0x15, 0x00, 0x25, 0x65, // Keyboard Usage array
        0x95.toByte(), KEYBOARD_KEY_SLOTS.toByte(), 0x81.toByte(), 0x00, 0xC0.toByte(),
    )

    /** Encode held USB keyboard usages, including the standard ErrorRollOver array. */
    fun keyboardReport(pressed: Set<Int>): ByteArray {
        val report = ByteArray(2 + KEYBOARD_KEY_SLOTS)
        var modifiers = 0
        var index = 2
        for (usage in pressed) {
            when (usage) {
                in KEYBOARD_MODIFIER_MIN..KEYBOARD_MODIFIER_MAX ->
                    modifiers = modifiers or (1 shl (usage - KEYBOARD_MODIFIER_MIN))
                in 0x04..0x65 -> {
                    if (index < report.size) report[index] = usage.toByte()
                    index++
                }
            }
        }
        report[0] = modifiers.toByte()
        if (index > report.size) report.fill(0x01, 2)
        return report
    }

    /** Relative X/Y, three buttons, vertical Wheel and horizontal Consumer AC Pan. */
    fun mouseDescriptor(): ByteArray = byteArrayOf(
        0x05, 0x01, 0x09, 0x02, 0xA1.toByte(), 0x01, // Mouse Application
        0x09, 0x01, 0xA1.toByte(), 0x00, // Pointer Physical collection
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
        0x75, 0x01, 0x95.toByte(), 0x03, 0x81.toByte(), 0x02,
        0x75, 0x05, 0x95.toByte(), 0x01, 0x81.toByte(), 0x01,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x16, 0x01, 0x80.toByte(), 0x26, 0xFF.toByte(), 0x7F,
        0x75, 0x10, 0x95.toByte(), 0x02, 0x81.toByte(), 0x06,
        0x09, 0x38, 0x15, 0x81.toByte(), 0x25, 0x7F, 0x75, 0x08, 0x95.toByte(), 0x01, 0x81.toByte(), 0x06,
        0x05, 0x0C, 0x0A, 0x38, 0x02, 0x81.toByte(), 0x06, 0xC0.toByte(), 0xC0.toByte(),
    )

    /** Encode left/right/middle button bits and signed motion and wheel deltas. */
    fun mouseReport(buttons: Int = 0, dx: Int = 0, dy: Int = 0, wheel: Int = 0, pan: Int = 0): ByteArray {
        val report = ByteArray(7)
        report[0] = (buttons and MOUSE_BUTTON_MASK).toByte()
        putLe16(report, 1, dx.coerceIn(-32767, 32767))
        putLe16(report, 3, dy.coerceIn(-32767, 32767))
        report[5] = wheel.coerceIn(-127, 127).toByte()
        report[6] = pan.coerceIn(-127, 127).toByte()
        return report
    }

    /**
     * How the touch collection declares the contact count maximum.
     *
     * Windows treats a device without usage 0x55 as single-touch. A feature
     * report needs a GetFeature answer that UIBC cannot deliver, so the input
     * form is the experimental one.
     */
    enum class ContactMaximumMode {
        /** The usage is not declared at all. */
        NONE,

        /** The usage is a feature report, which needs a GetFeature answer. */
        FEATURE_REPORT,

        /** The usage is an input report, which needs no GetFeature answer. */
        INPUT_REPORT,
    }

    /**
     * Builds the input layout selected by the negotiated HIDC type.
     *
     * @param pictureWidth negotiated horizontal logical range
     * @param pictureHeight negotiated vertical logical range
     * @param hidType type 2 uses independent single-contact TLCs; type 3 packs all contacts
     * @param maximumMode contact maximum encoding for the packed type-3 descriptor
     * @param physicalSize measured panel axes aligned to the logical ranges
     * @return touch and pen descriptor with distinct input report IDs
     */
    fun digitizerDescriptor(
        pictureWidth: Int,
        pictureHeight: Int,
        hidType: Int,
        maximumMode: ContactMaximumMode = ContactMaximumMode.FEATURE_REPORT,
        physicalSize: WfdDisplaySize = WfdDisplaySize.UNKNOWN,
    ): ByteArray {
        if (hidType != HID_SINGLE_TOUCH) {
            return touchDescriptor(pictureWidth, pictureHeight, maxContacts(hidType), maximumMode, physicalSize)
        }
        // Separate TLCs avoid a Contact Count Maximum feature exchange that UIBC cannot carry.
        val touch = touchDescriptor(pictureWidth, pictureHeight, 1, physicalSize = physicalSize)
        val pen = penDescriptor(pictureWidth, pictureHeight, physicalSize).apply { this[7] = (MAX_CONTACTS + 1).toByte() }
        val descriptor = ByteArray(touch.size * MAX_CONTACTS + pen.size)
        repeat(MAX_CONTACTS) { slot ->
            val offset = touch.size * slot
            touch.copyInto(descriptor, offset)
            descriptor[offset + 7] = (slot + 1).toByte()
        }
        pen.copyInto(descriptor, touch.size * MAX_CONTACTS)
        return descriptor
    }

    /**
     * Encodes a complete finger frame, including empty reports for inactive type-2 slots.
     *
     * @param contacts current contacts and terminal tip-up contacts
     * @param hidType negotiated HIDC type
     * @param scanTimeUs100 common scan timestamp for all reports in this frame
     * @return reports in stable slot order, with local contact ID zero in each type-2 TLC
     */
    fun touchReports(
        contacts: List<UibcContact>,
        hidType: Int,
        scanTimeUs100: Int = currentScanTime(),
    ): List<ByteArray> {
        if (hidType != HID_SINGLE_TOUCH) {
            return listOf(touchReport(contacts, maxContacts(hidType), scanTimeUs100))
        }
        return List(MAX_CONTACTS) { slot ->
            touchReport(contacts.filter { it.id == slot }.map { it.copy(id = 0) }, 1, scanTimeUs100)
                .apply { this[0] = (slot + 1).toByte() }
        }
    }

    /**
     * Touch-screen report descriptor for [pictureWidth] by [pictureHeight].
     *
     * The single-touch descriptor has one touch collection with Report ID 1.
     * The packed multi-touch layout declares the contact count maximum
     * and a separate pen collection with Report ID 2. Type 2 combines
     * the unchanged single-touch collection using [digitizerDescriptor].
     */
    fun touchDescriptor(
        pictureWidth: Int,
        pictureHeight: Int,
        maxContacts: Int,
        maximumMode: ContactMaximumMode = ContactMaximumMode.FEATURE_REPORT,
        physicalSize: WfdDisplaySize = WfdDisplaySize.UNKNOWN,
    ): ByteArray {
        val contacts = maxContacts.coerceIn(1, MAX_CONTACTS)
        val width = pictureWidth.coerceAtLeast(1)
        val height = pictureHeight.coerceAtLeast(1)
        val out = ArrayList<Int>()
        out.addAll(listOf(0x05, 0x0D, 0x09, 0x04, 0xA1, 0x01, 0x85, 0x01))
        repeat(contacts) {
            // X/Y switch the page to Generic Desktop. Each finger has to
            // select Digitizer again or later contacts are not fingers.
            out.addAll(listOf(0x05, 0x0D, 0x09, 0x22, 0xA1, 0x02))
            out.addAll(listOf(0x09, 0x42, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x01, 0x81, 0x02))
            // In Range and Confidence share the flag byte with Tip. Windows drops
            // a contact that never sets In Range, and ignores tip-down without Confidence.
            out.addAll(listOf(0x09, 0x32, 0x81, 0x02))
            out.addAll(listOf(0x09, 0x47, 0x81, 0x02))
            out.addAll(listOf(0x95, 0x05, 0x81, 0x03))
            out.addAll(listOf(0x09, 0x51, 0x15, 0x00, 0x25, contacts - 1, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02))
            // Restore the globals after Y so coordinate units do not apply to the next finger's flags.
            out.addAll(listOf(0xA4, 0x05, 0x01, 0x09, 0x30, 0x15, 0x00, 0x26, width and 0xFF, (width shr 8) and 0xFF))
            out.addAll(physicalXAxis(physicalSize))
            out.addAll(listOf(0x75, 0x10, 0x95, 0x01, 0x81, 0x02))
            out.addAll(listOf(0x09, 0x31, 0x15, 0x00, 0x26, height and 0xFF, (height shr 8) and 0xFF))
            out.addAll(listOf(0x46, physicalSize.heightMm and 0xFF, physicalSize.heightMm shr 8))
            out.addAll(listOf(0x81, 0x02, 0xB4, 0xC0))
        }
        // Scan Time: Usage 0x56, 16-bit, in 100-microsecond units (mandatory for Windows touch driver)
        out.addAll(listOf(
            0x05, 0x0D,        // USAGE_PAGE (Digitizers)
            0x55, 0x0C,        // UNIT_EXPONENT (-4)
            0x66, 0x01, 0x10,  // UNIT (Seconds)
            0x47, 0xFF, 0xFF, 0x00, 0x00, // PHYSICAL_MAXIMUM (65535)
            0x27, 0xFF, 0xFF, 0x00, 0x00, // LOGICAL_MAXIMUM (65535)
            0x75, 0x10,        // REPORT_SIZE (16)
            0x95, 0x01,        // REPORT_COUNT (1)
            0x09, 0x56,        // USAGE (Scan Time)
            0x81, 0x02,        // INPUT (Data, Var, Abs)
            0x55, 0x00,
            0x65, 0x00,
            0x35, 0x00,
            0x45, 0x00,
            0x09, 0x54,        // USAGE (Contact count)
            0x15, 0x00,        // LOGICAL_MINIMUM (0)
            0x25, contacts,    // LOGICAL_MAXIMUM (contacts)
            0x75, 0x08,        // REPORT_SIZE (8)
            0x95, 0x01,        // REPORT_COUNT (1)
            0x81, 0x02,        // INPUT (Data, Var, Abs)
        ))
        if (contacts > 1 && maximumMode != ContactMaximumMode.NONE) {
            out.addAll(listOf(
                0x85, 0x03,        // REPORT_ID (Contact Count Maximum)
                0x09, 0x55,        // USAGE (Contact Count Maximum)
                0x15, 0x00,        // LOGICAL_MINIMUM (0)
                0x25, contacts,    // LOGICAL_MAXIMUM (contacts)
                0x75, 0x08,        // REPORT_SIZE (8)
                0x95, 0x01,        // REPORT_COUNT (1)
                // UIBC has no channel to answer a HID GetFeature request, so the
                // count maximum can be declared as an input item instead.
                if (maximumMode == ContactMaximumMode.FEATURE_REPORT) 0xB1 else 0x81, 0x02,
            ))
        }
        out.add(0xC0) // END_COLLECTION (Touch Screen Application)
        if (contacts > 1) {
            out.addAll(penCollection(width, height, physicalSize))
        }
        return out.map { it.toByte() }.toByteArray()
    }

    /**
     * Pen-only HID report descriptor for a diagnostic over the existing UIBC channel.
     *
     * @param pictureWidth logical X maximum in picture pixels
     * @param pictureHeight logical Y maximum in picture pixels
     * @param physicalSize measured panel axes aligned to the logical ranges
     * @return a Pen top-level collection with Report ID 2, without touch or feature items
     */
    fun penDescriptor(
        pictureWidth: Int,
        pictureHeight: Int,
        physicalSize: WfdDisplaySize = WfdDisplaySize.UNKNOWN,
    ): ByteArray = penCollection(pictureWidth.coerceAtLeast(1), pictureHeight.coerceAtLeast(1), physicalSize)
        .map { it.toByte() }.toByteArray()

    /** Omit physical units when the display has no usable DPI. */
    private fun physicalXAxis(size: WfdDisplaySize): List<Int> = listOf(
        0x35, 0x00, 0x46, size.widthMm and 0xFF, size.widthMm shr 8,
        0x55, if (size.widthMm != 0) 0x0F else 0, 0x65, if (size.widthMm != 0) 0x11 else 0,
    )

    /** Assemble the pen HID collection with the negotiated picture bounds. */
    private fun penCollection(width: Int, height: Int, size: WfdDisplaySize): List<Int> = listOf(
        0x05, 0x0D, 0x09, 0x02, 0xA1, 0x01, 0x85, 0x02, // Pen Application, Report ID 2
        0x09, 0x20, 0xA1, 0x00, // Stylus Physical collection
        0x09, 0x42, 0x09, 0x44, 0x09, 0x3C, 0x09, 0x45, // Tip, Barrel, Invert, Eraser
        0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x04, 0x81, 0x02,
        0x95, 0x01, 0x81, 0x03, // Bit 4 padding
        0x09, 0x32, 0x81, 0x02, // Bit 5 In Range
        0x95, 0x02, 0x81, 0x03, // Bits 6-7 padding
        0x05, 0x01, 0x09, 0x30, 0x15, 0x00,
        0x26, width and 0xFF, (width shr 8) and 0xFF,
    ) + physicalXAxis(size) + listOf(
        0x75, 0x10, 0x95, 0x01, 0x81, 0x02,
        0x09, 0x31, 0x26, height and 0xFF, (height shr 8) and 0xFF,
        0x46, size.heightMm and 0xFF, size.heightMm shr 8, 0x81, 0x02,
        0x05, 0x0D, 0x09, 0x30, 0x15, 0x00, 0x26, 0xFF, 0x0F, // Tip Pressure
        0x35, 0x00, 0x46, 0xFF, 0x0F, 0x55, 0x00, 0x65, 0x00,
        0x75, 0x10, 0x95, 0x01, 0x81, 0x02,
        0xC0, 0xC0, // End Stylus and Pen collections
    )

    fun currentScanTime(): Int {
        return ((System.nanoTime() / 100_000) and 0xFFFF).toInt()
    }

    /**
     * Contact count maximum report (Report ID 3).
     *
     * Only needed when the descriptor declares usage 0x55 as an input item,
     * because UIBC has no channel to answer a HID GetFeature request.
     */
    fun contactMaximumReport(maxContacts: Int): ByteArray {
        val count = maxContacts.coerceIn(1, MAX_CONTACTS)
        return byteArrayOf(0x03, count.toByte())
    }

    /**
     * One input report. [contacts] may include a lift (tip clear). Valid
     * contacts are packed into the first Contact Count finger entries in
     * ascending [UibcContact.id] order; entries past the reported count stay
     * zero.
     */
    fun touchReport(
        contacts: List<UibcContact>,
        maxContacts: Int,
        scanTimeUs100: Int = currentScanTime(),
    ): ByteArray {
        val count = maxContacts.coerceIn(1, MAX_CONTACTS)
        val byId = HashMap<Int, UibcContact>()
        for (contact in contacts) {
            if (contact.id in 0 until count) {
                byId[contact.id] = contact
            }
        }
        val out = ByteArray(1 + count * 6 + 2 + 1)
        out[0] = 1
        var reported = 0
        for (id in 0 until count) {
            val contact = byId[id] ?: continue
            val offset = 1 + reported * 6
            out[offset] = if (contact.tip) 0x07 else 0x06
            out[offset + 1] = contact.id.toByte()
            putLe16(out, offset + 2, contact.x)
            putLe16(out, offset + 4, contact.y)
            reported++
        }
        val scanOffset = 1 + count * 6
        putLe16(out, scanOffset, scanTimeUs100 and 0xFFFF)
        out[scanOffset + 2] = reported.toByte()
        return out
    }

    /**
     * One pen / stylus input report for the negotiated layout.
     *
     * @param pen current pen state
     * @param hidType type 2 reserves IDs 1 through [MAX_CONTACTS] for fingers
     * @return pen bytes with the descriptor's matching report ID
     */
    fun penReport(pen: UibcPenContact, hidType: Int = HID_MULTI_TOUCH): ByteArray {
        val out = ByteArray(8)
        out[0] = if (hidType == HID_SINGLE_TOUCH) (MAX_CONTACTS + 1).toByte() else 2
        var flags = 0
        if (pen.tip) flags = flags or 0x01
        if (pen.barrel) flags = flags or 0x02
        if (pen.eraser) flags = flags or 0x0C // bits 2 (Invert) and 3 (Eraser)
        if (pen.inRange) flags = flags or 0x20 // bit 5 is In Range in Windows Pen TLC
        out[1] = flags.toByte()
        putLe16(out, 2, pen.x)
        putLe16(out, 4, pen.y)
        putLe16(out, 6, pen.pressure.coerceIn(0, MAX_PEN_PRESSURE))
        return out
    }

    /**
     * Wrap a HID payload as one UIBC HIDC TCP message.
     */
    fun hidcPacket(hidType: Int, usage: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(hidcPacketSize(payload.size))
        hidcPacketInto(out, 0, hidType, usage, payload)
        return out
    }

    /** Total framed bytes for one HID payload, including header and even padding. */
    internal fun hidcPacketSize(payloadSize: Int): Int {
        val bodyLen = 5 + payloadSize
        val pad = if (bodyLen % 2 != 0) 1 else 0
        return 4 + bodyLen + pad
    }

    /** Single shared framing encoder; writes one HIDC message at [offset]. */
    private fun hidcPacketInto(out: ByteArray, offset: Int, hidType: Int, usage: Int, payload: ByteArray) {
        val total = hidcPacketSize(payload.size)
        out[offset] = 0
        out[offset + 1] = 1
        out[offset + 2] = ((total shr 8) and 0xFF).toByte()
        out[offset + 3] = (total and 0xFF).toByte()
        out[offset + 4] = 1
        out[offset + 5] = hidType.toByte()
        out[offset + 6] = usage.toByte()
        out[offset + 7] = ((payload.size shr 8) and 0xFF).toByte()
        out[offset + 8] = (payload.size and 0xFF).toByte()
        payload.copyInto(out, offset + 9)
    }

    /** Frames the group's staged reports into the single owned 200-byte write. */
    internal fun hidcContactGroup(reports: List<ByteArray>, hidType: Int): ByteArray {
        var total = 0
        for (report in reports) {
            total += hidcPacketSize(report.size)
        }
        val out = ByteArray(total)
        var offset = 0
        for (report in reports) {
            hidcPacketInto(out, offset, hidType, USAGE_INPUT_REPORT, report)
            offset += hidcPacketSize(report.size)
        }
        return out
    }

    private fun putLe16(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }
}
