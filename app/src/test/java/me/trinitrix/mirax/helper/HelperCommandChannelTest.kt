package me.trinitrix.mirax.helper

import android.os.IBinder
import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class HelperCommandChannelTest {
    @Test
    fun caller_requires_full_mirax_uid_and_synchronous_transaction() {
        val installed = 110_340
        assertThat(HelperCommandChannel.isCommandCaller(installed, installed, 123, 0x10)).isTrue()
        listOf(0, 2000, 10_340, 110_341).forEach { uid ->
            assertThat(HelperCommandChannel.isCommandCaller(installed, uid, 123, 0)).isFalse()
        }
        assertThat(HelperCommandChannel.isCommandCaller(2000, 2000, 123, 0)).isFalse()
        assertThat(HelperCommandChannel.isCommandCaller(installed, installed, 0, 0)).isFalse()
        assertThat(HelperCommandChannel.isCommandCaller(installed, installed, 123, IBinder.FLAG_ONEWAY)).isFalse()
    }

    @Test
    fun binder_accepts_one_complete_frame_with_a_4k_raw_byte_limit() {
        val max = "a".repeat(Helper.MAX_COMMAND_BYTES)
        assertThat(HelperCommandChannel.readFrame("$max\n".toByteArray())).isEqualTo(max)
        assertThat(HelperCommandChannel.readFrame("UID\r\n".toByteArray())).isEqualTo("UID")
        listOf("$max!\n", "UID\nSTOP\n", "UID\n ", "UI", "\n").forEach { frame ->
            assertThrows(IOException::class.java) { HelperCommandChannel.readFrame(frame.toByteArray()) }
        }
    }
}
