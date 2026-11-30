package me.trinitrix.mirax.gesture

import java.security.SecureRandom

/**
 * Single-use 32-char lowercase hex nonce for one [GestureLeaseRendezvous] registration.
 *
 * Pure nonce factory and validator; delivery, slot matching, and UID checks stay in
 * [GestureLeaseRendezvous] and [GestureLeaseRendezvousProvider].
 */
internal object GestureLeaseNonce {
    internal const val HEX_LENGTH = 32

    /**
     * @param random Entropy source, injected for tests.
     * @return Exactly 32 lowercase hex chars from 16 random bytes.
     */
    internal fun generate(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(HEX_LENGTH / 2)
        random.nextBytes(bytes)
        return buildString(HEX_LENGTH) {
            for (byte in bytes) append("%02x".format(byte))
        }
    }

    /**
     * @param nonce Candidate registration key.
     * @return Whether it passes [GestureLeaseRendezvous.isValidNonce].
     */
    internal fun isValid(nonce: String): Boolean = GestureLeaseRendezvous.isValidNonce(nonce)
}
