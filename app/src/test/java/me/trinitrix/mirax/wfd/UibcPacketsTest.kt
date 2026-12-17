package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.PictureTouchMap
import org.junit.Test

class UibcPacketsTest {
    @Test
    fun touchDescriptor_inputMaximum_declaresCountMaximumAsInputWithoutFeature() {
        val contacts = 2
        val descriptor = UibcPackets.touchDescriptor(
            1920,
            1080,
            contacts,
            maximumMode = UibcPackets.ContactMaximumMode.INPUT_REPORT,
        )
        assertThat(indexOf(
            descriptor,
            byteArrayOf(
                0x85.toByte(), 0x03, 0x09, 0x55, 0x15, 0x00, 0x25, contacts.toByte(),
                0x75, 0x08, 0x95.toByte(), 0x01, 0x81.toByte(), 0x02,
            ),
        )).isGreaterThan(0)
        assertThat(reportBits(descriptor, reportId = 3, feature = false)).isEqualTo(8)
        assertThat(reportBits(descriptor, reportId = 3, feature = true)).isEqualTo(0)
    }

    @Test
    fun contactMaximumReport_carriesTheMaximumContactCount() {
        assertThat(UibcPackets.contactMaximumReport(UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH)))
            .isEqualTo(byteArrayOf(0x03, 0x0A))
    }

    @Test
    fun hidTypeContactLimit_coversAllCallerSlotsOnEitherDigitizer() {
        assertThat(UibcPackets.maxContactsOrZero(UibcPackets.HID_SINGLE_TOUCH)).isEqualTo(UibcPackets.MAX_CONTACTS)
        assertThat(UibcPackets.maxContactsOrZero(UibcPackets.HID_MULTI_TOUCH)).isEqualTo(UibcPackets.MAX_CONTACTS)
        assertThat(UibcPackets.maxContactsOrZero(null)).isEqualTo(0)
        assertThat(UibcPackets.maxContactsOrZero(UibcPackets.HID_KEYBOARD)).isEqualTo(0)
    }

    @Test
    fun typeTwoDescriptor_preservesEverySingleTouchCollectionAndSeparatesPen() {
        val descriptor = UibcPackets.digitizerDescriptor(1920, 1080, UibcPackets.HID_SINGLE_TOUCH)
        val single = UibcPackets.touchDescriptor(1920, 1080, 1)
        assertThat(single.size).isEqualTo(135)
        assertThat(descriptor.size).isEqualTo(1452)
        repeat(UibcPackets.MAX_CONTACTS) { slot ->
            val reportId = slot + 1
            val expected = single.copyOf().apply { this[7] = reportId.toByte() }
            assertThat(descriptor.copyOfRange(slot * single.size, (slot + 1) * single.size)).isEqualTo(expected)
            assertThat(reportBits(descriptor, reportId, feature = false)).isEqualTo(72)
            assertThat(reportBits(descriptor, reportId, feature = true)).isEqualTo(0)
        }
        val penId = UibcPackets.MAX_CONTACTS + 1
        val expectedPen = UibcPackets.penDescriptor(1920, 1080).apply { this[7] = penId.toByte() }
        assertThat(descriptor.copyOfRange(single.size * UibcPackets.MAX_CONTACTS, descriptor.size)).isEqualTo(expectedPen)
        assertThat(reportBits(descriptor, penId, feature = false)).isEqualTo(56)
        assertThat(reportBits(descriptor, penId, feature = true)).isEqualTo(0)
        assertThat(UibcPackets.digitizerDescriptor(
            1920, 1080, UibcPackets.HID_SINGLE_TOUCH, UibcPackets.ContactMaximumMode.INPUT_REPORT,
        )).isEqualTo(descriptor)
    }

    @Test
    fun typeTwoReports_preserveHighSlotsTerminalContactsAndOneFrameTimestamp() {
        val reports = UibcPackets.touchReports(
            listOf(UibcContact(9, 300, 400, true), UibcContact(0, 100, 200, false)),
            UibcPackets.HID_SINGLE_TOUCH,
            scanTimeUs100 = 0x1234,
        )
        assertThat(reports).hasSize(UibcPackets.MAX_CONTACTS)
        repeat(UibcPackets.MAX_CONTACTS) { slot ->
            assertThat(reports[slot][0].toInt()).isEqualTo(slot + 1)
            assertThat(reports[slot][2].toInt()).isEqualTo(0)
            assertThat(reports[slot][7].toInt()).isEqualTo(0x34)
            assertThat(reports[slot][8].toInt()).isEqualTo(0x12)
        }
        assertThat(reports[0][1].toInt()).isEqualTo(0x06)
        assertThat(reports[0].last().toInt()).isEqualTo(1)
        assertThat(reports[9][1].toInt()).isEqualTo(0x07)
        assertThat(reports[9].last().toInt()).isEqualTo(1)
        for (slot in 1..8) {
            assertThat(reports[slot][1].toInt()).isEqualTo(0)
            assertThat(reports[slot].last().toInt()).isEqualTo(0)
        }
        val pen = UibcPenContact(30, 40, true, true, pressure = 100)
        val expectedPen = UibcPackets.penReport(pen).apply { this[0] = 11 }
        assertThat(UibcPackets.penReport(pen, UibcPackets.HID_SINGLE_TOUCH)).isEqualTo(expectedPen)
    }

    @Test
    fun typeThreeDescriptorAndPackedReportCoverTenContacts() {
        val type = UibcPackets.HID_MULTI_TOUCH
        val descriptor = UibcPackets.digitizerDescriptor(1920, 1080, type)
        assertThat(descriptor).isEqualTo(UibcPackets.touchDescriptor(1920, 1080, 10))
        assertThat(reportBits(descriptor, reportId = 1, feature = false)).isEqualTo(63 * 8)
        val contacts = List(10) { UibcContact(it, 100 + it, 200, it != 9) }.reversed()
        val report = UibcPackets.touchReports(contacts, type, scanTimeUs100 = 0x1234).single()
        assertThat(report).hasLength(64)
        assertThat(report.copyOfRange(55, 64)).isEqualTo(byteArrayOf(6, 9, 109, 0, 200.toByte(), 0, 0x34, 0x12, 10))
    }

    @Test
    fun keyboardDescriptorAndReportsAgreeOnModifiersKeySlotsAndRollover() {
        val descriptor = UibcPackets.keyboardDescriptor()
        assertThat(reportBits(descriptor, reportId = 0, feature = false)).isEqualTo(64)
        assertThat(indexOf(descriptor, byteArrayOf(0x05, 7, 0x19, 0xE0.toByte(), 0x29, 0xE7.toByte())))
            .isGreaterThan(0)
        val pressed = linkedSetOf(0xE0, 0xE1, 0xE6, 0xE7, 4, 0x52)
        assertThat(UibcPackets.keyboardReport(pressed)).isEqualTo(byteArrayOf(0xC3.toByte(), 0, 4, 0x52, 0, 0, 0, 0))
        assertThat(UibcPackets.keyboardReport((4..10).toSet() + 0xE2)).isEqualTo(byteArrayOf(4, 0, 1, 1, 1, 1, 1, 1))
        assertThat(UibcPackets.keyboardReport(emptySet())).isEqualTo(ByteArray(8))
    }

    @Test
    fun mouseDescriptorAndReportAgreeOnButtonsSignedMotionAndBothScrollAxes() {
        val descriptor = UibcPackets.mouseDescriptor()
        assertThat(reportBits(descriptor, reportId = 0, feature = false)).isEqualTo(56)
        assertThat(indexOf(descriptor, byteArrayOf(0x05, 0x0C, 0x0A, 0x38, 0x02, 0x81.toByte(), 0x06)))
            .isGreaterThan(0)
        assertThat(UibcPackets.mouseReport(0x0F, -300, 640, -2, 3))
            .isEqualTo(byteArrayOf(0x07, 0xD4.toByte(), 0xFE.toByte(), 0x80.toByte(), 0x02, -2, 3))
        assertThat(UibcPackets.mouseReport(0, -40000, 40000, -200, 200))
            .isEqualTo(byteArrayOf(0, 1, 0x80.toByte(), 0xFF.toByte(), 0x7F, -127, 127))
    }

    @Test
    fun touchReport_twoFingersDown_emitsDistinctIdsAndContactCount() {
        val report = UibcPackets.touchReport(
            listOf(
                UibcContact(id = 0, x = 100, y = 200, tip = true),
                UibcContact(id = 1, x = 300, y = 400, tip = true),
            ),
            maxContacts = UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH),
        )
        assertThat(report.size).isEqualTo(64)
        assertThat(report[1].toInt()).isEqualTo(0x07)
        assertThat(report[2].toInt()).isEqualTo(0)
        assertThat(report[7].toInt()).isEqualTo(0x07)
        assertThat(report[8].toInt()).isEqualTo(1)
        assertThat(report.last().toInt()).isEqualTo(2)
    }

    @Test
    fun hidcPacket_isVersionZeroHidc_withLengthOfTheWholeMessage() {
        val packet = UibcPackets.hidcPacket(
            hidType = UibcPackets.HID_MULTI_TOUCH,
            usage = UibcPackets.USAGE_INPUT_REPORT,
            payload = byteArrayOf(0x0A),
        )
        assertThat(packet).isEqualTo(
            byteArrayOf(
                0x00, 0x01, 0x00, 0x0A,
                0x01, 0x03, 0x00, 0x00, 0x01,
                0x0A,
            ),
        )
    }

    @Test
    fun hidcPacket_padsToEvenLength_whenBodyLengthIsOdd() {
        val payload = ByteArray(64)
        val packet = UibcPackets.hidcPacket(
            hidType = UibcPackets.HID_MULTI_TOUCH,
            usage = UibcPackets.USAGE_INPUT_REPORT,
            payload = payload,
        )
        assertThat(packet.size % 2).isEqualTo(0)
        assertThat(packet.size).isEqualTo(74)
        assertThat(packet[2].toInt()).isEqualTo(0)
        assertThat(packet[3].toInt()).isEqualTo(74)
        assertThat(packet[7].toInt()).isEqualTo(0)
        assertThat(packet[8].toInt()).isEqualTo(64)
        assertThat(packet[73].toInt()).isEqualTo(0)
    }

    @Test
    fun touchDescriptor_for1080pOneContact_matchesTheDigitizerCollection() {
        val size = WfdDisplaySize.fromPixels(1460, 1220, 254f, 254f)
        val descriptor = UibcPackets.touchDescriptor(1920, 1080, maxContacts = 1, physicalSize = size)
        assertThat(descriptor).isEqualTo(
            byteArrayOf(
                // Touch Screen (Report ID 1)
                0x05, 0x0D,
                0x09, 0x04,
                0xA1.toByte(), 0x01,
                0x85.toByte(), 0x01,
                0x05, 0x0D,
                0x09, 0x22,
                0xA1.toByte(), 0x02,
                0x09, 0x42,
                0x15, 0x00,
                0x25, 0x01,
                0x75, 0x01,
                0x95.toByte(), 0x01,
                0x81.toByte(), 0x02,
                0x09, 0x32,
                0x81.toByte(), 0x02,
                0x09, 0x47,
                0x81.toByte(), 0x02,
                0x95.toByte(), 0x05,
                0x81.toByte(), 0x03,
                0x09, 0x51,
                0x15, 0x00,
                0x25, 0x00,
                0x75, 0x08,
                0x95.toByte(), 0x01,
                0x81.toByte(), 0x02,
                0xA4.toByte(),
                0x05, 0x01,
                0x09, 0x30,
                0x15, 0x00,
                0x26, 0x80.toByte(), 0x07,
                0x35, 0x00,
                0x46, 0x92.toByte(), 0x00,
                0x55, 0x0F,
                0x65, 0x11,
                0x75, 0x10,
                0x95.toByte(), 0x01,
                0x81.toByte(), 0x02,
                0x09, 0x31,
                0x15, 0x00,
                0x26, 0x38, 0x04,
                0x46, 0x7A, 0x00,
                0x81.toByte(), 0x02,
                0xB4.toByte(),
                0xC0.toByte(),
                // Scan Time (16-bit LE)
                0x05, 0x0D,
                0x55, 0x0C,
                0x66, 0x01, 0x10,
                0x47, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00,
                0x27, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00,
                0x75, 0x10,
                0x95.toByte(), 0x01,
                0x09, 0x56,
                0x81.toByte(), 0x02,
                0x55, 0x00,
                0x65, 0x00,
                0x35, 0x00,
                0x45, 0x00,
                // Contact Count
                0x09, 0x54,
                0x15, 0x00,
                0x25, 0x01,
                0x75, 0x08,
                0x95.toByte(), 0x01,
                0x81.toByte(), 0x02,
                0xC0.toByte(),
            ),
        )
    }

    @Test
    fun touchDescriptor_laterFingerAndContactCountStayOnTheDigitizerPage() {
        val descriptor = UibcPackets.touchDescriptor(100, 100, maxContacts = 2)
        assertThat(indexOf(descriptor, byteArrayOf(0xC0.toByte(), 0x05, 0x0D, 0x09, 0x22))).isAtLeast(0)
        assertThat(indexOf(descriptor, byteArrayOf(0xC0.toByte(), 0x05, 0x0D, 0x55.toByte(), 0x0C))).isAtLeast(0)
        assertThat(indexOf(descriptor, byteArrayOf(0x09, 0x54, 0x15, 0x00))).isAtLeast(0)
        assertThat(indexOf(descriptor, byteArrayOf(0x05, 0x0D, 0x09, 0x02, 0xA1.toByte(), 0x01))).isGreaterThan(0)
    }

    @Test
    fun touchDescriptor_multiContactHasCountMaximumFeatureAndMatchingInputBits() {
        val contacts = 10
        val descriptor = UibcPackets.touchDescriptor(1812, 2176, contacts)
        assertThat(indexOf(descriptor, byteArrayOf(0x05, 0x0D, 0x09, 0x02, 0xA1.toByte(), 0x01))).isGreaterThan(0)
        val touchBits = reportBits(descriptor, reportId = 1, feature = false)
        assertThat(touchBits % 8).isEqualTo(0)
        assertThat(indexOf(
            descriptor,
            byteArrayOf(
                0x85.toByte(), 0x03, 0x09, 0x55, 0x15, 0x00, 0x25, contacts.toByte(),
                0x75, 0x08, 0x95.toByte(), 0x01, 0xB1.toByte(), 0x02, 0xC0.toByte(),
            ),
        )).isGreaterThan(0)
        assertThat(reportBits(descriptor, reportId = 3, feature = true)).isEqualTo(8)
        val report = UibcPackets.touchReport(emptyList(), contacts, scanTimeUs100 = 0)
        assertThat(report.size).isEqualTo(1 + touchBits / 8)
    }

    @Test
    fun touchDescriptor_multiContactPenReportMatchesSecondTopLevelCollection() {
        val descriptor = UibcPackets.touchDescriptor(1920, 1080, maxContacts = 2)
        assertThat(indexOf(descriptor, byteArrayOf(
            0x05, 0x0D, 0x09, 0x02, 0xA1.toByte(), 0x01,
            0x85.toByte(), 0x02, 0x09, 0x20, 0xA1.toByte(), 0x00,
        ))).isGreaterThan(0)
        assertThat(reportBits(descriptor, reportId = 2, feature = false)).isEqualTo(
            (UibcPackets.penReport(UibcPenContact(10, 20, tip = true, inRange = true)).size - 1) * 8,
        )
        assertThat(descriptor.takeLast(2)).containsExactly(0xC0.toByte(), 0xC0.toByte()).inOrder()
    }

    @Test
    fun penDescriptor_hasOnlyPenTopLevelCollectionAndMatchesPenReport() {
        val descriptor = UibcPackets.penDescriptor(1920, 1080)
        assertThat(descriptor.take(11)).containsExactly(
            0x05.toByte(), 0x0D.toByte(), 0x09.toByte(), 0x02.toByte(),
            0xA1.toByte(), 0x01.toByte(), 0x85.toByte(), 0x02.toByte(),
            0x09.toByte(), 0x20.toByte(), 0xA1.toByte(),
        ).inOrder()
        assertThat(indexOf(descriptor, byteArrayOf(
            0x05, 0x0D, 0x09, 0x04, 0xA1.toByte(), 0x01,
        ))).isEqualTo(-1)
        assertThat(reportBits(descriptor, reportId = 2, feature = false)).isEqualTo(
            (UibcPackets.penReport(UibcPenContact(10, 20, tip = true, inRange = true)).size - 1) * 8,
        )
        assertThat(descriptor.takeLast(2)).containsExactly(0xC0.toByte(), 0xC0.toByte()).inOrder()
    }

    @Test
    fun hidUsesSelectedAxesSeparatelyFromEdidInBothOrientations() {
        val portrait = WfdDisplaySize.fromPixels(2000, 2800, 254f, 254f)
        val descriptor = UibcPackets.digitizerDescriptor(
            1920, 1200, UibcPackets.HID_MULTI_TOUCH,
            physicalSize = portrait.forPicture(1920, 1200),
        )
        var index = 0
        var page = 0
        var usage = 0
        var physicalMinimum: Int? = null
        var physicalMaximum: Int? = null
        var unitExponent: Int? = null
        var unit: Int? = null
        var coordinates = 0
        while (index < descriptor.size) {
            val prefix = descriptor[index++].toInt() and 0xFF
            val size = if (prefix and 0x03 == 3) 4 else prefix and 0x03
            var value = 0
            for (shift in 0 until size) {
                value = value or ((descriptor[index++].toInt() and 0xFF) shl (8 * shift))
            }
            when (prefix and 0xFC) {
                0x04 -> page = value
                0x08 -> usage = value
                0x34 -> physicalMinimum = value
                0x44 -> physicalMaximum = value
                0x54 -> unitExponent = (value and 0x0F).let { if (it >= 8) it - 16 else it }
                0x64 -> unit = value
                0x80 -> if (page == 1 && (usage == 0x30 || usage == 0x31)) {
                    assertThat(physicalMinimum).isEqualTo(0)
                    assertThat(physicalMaximum).isEqualTo(if (usage == 0x30) 280 else 200)
                    assertThat(unitExponent).isEqualTo(-1)
                    assertThat(unit).isEqualTo(0x11)
                    coordinates++
                }
            }
        }
        assertThat(coordinates).isEqualTo(22)
    }

    @Test
    fun touchReport_packsContactsFirst_andLeavesUnusedEntriesZero() {
        val report = UibcPackets.touchReport(
            listOf(UibcContact(id = 0, x = 100, y = 200, tip = true)),
            maxContacts = 10,
            scanTimeUs100 = 0x1234,
        )
        assertThat(report[2].toInt()).isEqualTo(0)
        for (slot in 1 until 10) {
            val offset = 1 + slot * 6
            assertThat(report.copyOfRange(offset, offset + 6)).isEqualTo(ByteArray(6))
        }
    }

    @Test
    fun touchReport_downAndLift_keepTheLastPixelWithTipClear() {
        val down = UibcPackets.touchReport(
            listOf(UibcContact(id = 0, x = 100, y = 200, tip = true)),
            maxContacts = 1,
            scanTimeUs100 = 0x1234,
        )
        assertThat(down).isEqualTo(
            byteArrayOf(0x01, 0x07, 0x00, 0x64, 0x00, 0xC8.toByte(), 0x00, 0x34, 0x12, 0x01),
        )
        val lift = UibcPackets.touchReport(
            listOf(UibcContact(id = 0, x = 100, y = 200, tip = false)),
            maxContacts = 1,
            scanTimeUs100 = 0x1234,
        )
        assertThat(lift).isEqualTo(
            byteArrayOf(0x01, 0x06, 0x00, 0x64, 0x00, 0xC8.toByte(), 0x00, 0x34, 0x12, 0x01),
        )
    }

    @Test
    fun touchReport_mixedDownAndLift_countsAllIncludedContacts() {
        val report = UibcPackets.touchReport(
            listOf(
                UibcContact(id = 0, x = 100, y = 200, tip = true),
                UibcContact(id = 1, x = 300, y = 400, tip = false),
            ),
            maxContacts = 2,
            scanTimeUs100 = 0x1234,
        )
        assertThat(report[report.size - 1].toInt()).isEqualTo(2)
    }

    @Test
    fun touchReport_onlyRemainingContactIsPackedIntoTheFirstEntry() {
        // Regression: id 1 must be packed even though id 0 is absent.
        val report = UibcPackets.touchReport(
            listOf(UibcContact(id = 1, x = 300, y = 400, tip = true)),
            maxContacts = 2,
            scanTimeUs100 = 0x1234,
        )
        assertThat(report).isEqualTo(
            byteArrayOf(
                0x01, 0x07, 0x01, 0x2C, 0x01, 0x90.toByte(), 0x01,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x34, 0x12, 0x01,
            ),
        )
    }

    @Test
    fun touchReport_sparseIdsPackedInOrder_andLiftKeepsItsId() {
        val report = UibcPackets.touchReport(
            listOf(
                UibcContact(id = 1, x = 10, y = 20, tip = true),
                UibcContact(id = 7, x = 30, y = 40, tip = false),
            ),
            maxContacts = 10,
            scanTimeUs100 = 0x1234,
        )
        assertThat(report.copyOfRange(1, 13)).isEqualTo(
            byteArrayOf(
                0x07, 0x01, 0x0A, 0x00, 0x14, 0x00,
                0x06, 0x07, 0x1E, 0x00, 0x28, 0x00,
            ),
        )
        assertThat(report.copyOfRange(13, 61)).isEqualTo(ByteArray(48))
        assertThat(report[report.size - 1].toInt()).isEqualTo(2)
    }

    @Test
    fun touchReport_firstLiftedSecondRemains_keepsIdsStableAcrossEntries() {
        val report = UibcPackets.touchReport(
            listOf(
                UibcContact(id = 0, x = 100, y = 200, tip = false),
                UibcContact(id = 1, x = 300, y = 400, tip = true),
            ),
            maxContacts = 2,
            scanTimeUs100 = 0x1234,
        )
        assertThat(report).isEqualTo(
            byteArrayOf(
                0x01, 0x06, 0x00, 0x64, 0x00, 0xC8.toByte(), 0x00,
                0x07, 0x01, 0x2C, 0x01, 0x90.toByte(), 0x01,
                0x34, 0x12, 0x02,
            ),
        )
    }

    @Test
    fun penReport_hover_setsInRangeOnly() {
        val hover = UibcPackets.penReport(
            UibcPenContact(x = 100, y = 200, tip = false, inRange = true, pressure = 0),
        )
        assertThat(hover).isEqualTo(
            byteArrayOf(0x02, 0x20, 0x64, 0x00, 0xC8.toByte(), 0x00, 0x00, 0x00),
        )
    }

    @Test
    fun penReport_down_setsTipInRangeAndPressure() {
        val down = UibcPackets.penReport(
            UibcPenContact(x = 100, y = 200, tip = true, inRange = true, pressure = 2048),
        )
        assertThat(down).isEqualTo(
            byteArrayOf(0x02, 0x21, 0x64, 0x00, 0xC8.toByte(), 0x00, 0x00, 0x08),
        )
    }

    @Test
    fun penReport_barrelAndEraser_setsProperFlags() {
        val report = UibcPackets.penReport(
            UibcPenContact(
                x = 10,
                y = 20,
                tip = true,
                inRange = true,
                barrel = true,
                eraser = true,
                pressure = 1000,
            ),
        )
        assertThat(report).isEqualTo(
            byteArrayOf(0x02, 0x2F, 0x0A, 0x00, 0x14, 0x00, 0xE8.toByte(), 0x03),
        )
    }

    @Test
    fun penReport_outOfRange_clearsFlags() {
        val outOfRange = UibcPackets.penReport(
            UibcPenContact(x = 100, y = 200, tip = false, inRange = false, pressure = 0),
        )
        assertThat(outOfRange).isEqualTo(
            byteArrayOf(0x02, 0x00, 0x64, 0x00, 0xC8.toByte(), 0x00, 0x00, 0x00),
        )
    }

    @Test
    fun hidcContactGroup_framesEveryReportWithOneHeaderEach() {
        val reports = UibcPackets.touchReports(
            listOf(UibcContact(0, 100, 200, true)),
            UibcPackets.HID_SINGLE_TOUCH,
            scanTimeUs100 = 0x1234,
        )
        val group = UibcPackets.hidcContactGroup(reports, UibcPackets.HID_SINGLE_TOUCH)
        var offset = 0
        for (report in reports) {
            val expected = UibcPackets.hidcPacket(UibcPackets.HID_SINGLE_TOUCH, UibcPackets.USAGE_INPUT_REPORT, report)
            assertThat(group.copyOfRange(offset, offset + expected.size)).isEqualTo(expected)
            offset += expected.size
        }
        assertThat(offset).isEqualTo(group.size)
    }

    @Test
    fun pictureTouch_mapsTheViewOntoPicturePixels_andRejectsOutside() {
        assertThat(PictureTouchMap.pixel(50f, 100, 200)).isEqualTo(100)
        assertThat(PictureTouchMap.pixel(0f, 100, 1920)).isEqualTo(0)
        assertThat(PictureTouchMap.pixel(100f, 100, 1920)).isEqualTo(1920)
        assertThat(PictureTouchMap.pixel(-1f, 100, 200)).isNull()
        assertThat(PictureTouchMap.pixel(101f, 100, 200)).isNull()
    }

    private fun reportBits(descriptor: ByteArray, reportId: Int, feature: Boolean): Int {
        var index = 0
        var reportSize = 0
        var reportCount = 0
        var currentId = 0
        var bits = 0
        while (index < descriptor.size) {
            val prefix = descriptor[index].toInt() and 0xFF
            index++
            val size = when (prefix and 0x03) {
                0 -> 0
                1 -> 1
                2 -> 2
                else -> 4
            }
            var value = 0
            for (shift in 0 until size) {
                value = value or ((descriptor[index].toInt() and 0xFF) shl (8 * shift))
                index++
            }
            val type = (prefix shr 2) and 0x03
            val tag = (prefix shr 4) and 0x0F
            if (type == 1 && tag == 7) {
                reportSize = value
            } else if (type == 1 && tag == 8) {
                currentId = value
            } else if (type == 1 && tag == 9) {
                reportCount = value
            } else if (type == 0 && tag == 8 && !feature && currentId == reportId) {
                bits += reportSize * reportCount
            } else if (type == 0 && tag == 11 && feature && currentId == reportId) {
                bits += reportSize * reportCount
            }
        }
        return bits
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || needle.size > haystack.size) {
            return -1
        }
        for (start in 0..haystack.size - needle.size) {
            var matched = true
            for (offset in needle.indices) {
                if (haystack[start + offset] != needle[offset]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                return start
            }
        }
        return -1
    }
}
