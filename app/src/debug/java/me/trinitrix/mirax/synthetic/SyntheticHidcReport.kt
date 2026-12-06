package me.trinitrix.mirax.synthetic

import java.io.DataInputStream

/** One HIDC report read from the synthetic source's UIBC TCP connection. */
internal data class SyntheticHidcReport(val hidType: Int, val usage: Int, val payload: ByteArray) {
    companion object {
        /** @return one complete frame from [input], or null at a frame-boundary EOF. */
        fun read(input: DataInputStream): SyntheticHidcReport? {
            val version = input.read()
            if (version == -1) return null
            check(version == 0 && input.readUnsignedByte() == 1) { "Expected UIBC HIDC header" }
            val totalLength = input.readUnsignedShort()
            check(totalLength >= 9 && input.readUnsignedByte() == 1) { "Expected a USB HIDC body" }
            val hidType = input.readUnsignedByte()
            val usage = input.readUnsignedByte()
            val length = input.readUnsignedShort()
            val pad = totalLength - 9 - length
            check(pad in 0..1) { "Invalid HIDC length: total=$totalLength payload=$length" }
            val payload = ByteArray(length).also(input::readFully)
            check(pad == 0 || input.readUnsignedByte() == 0) { "Nonzero HIDC padding" }
            return SyntheticHidcReport(hidType, usage, payload)
        }
    }
}
