package app.axzora.chat

import app.axzora.chat.noise.NoiseSession
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for NoiseSession's 1024-nonce sliding-window replay protection (B3).
 */
class NoiseReplayWindowTest {

    private val windowBytes = 1024 / 8

    private fun receive(nonce: Long, state: Pair<Long, ByteArray>): Pair<Boolean, Pair<Long, ByteArray>> {
        val (highest, window) = state
        if (!NoiseSession.isValidNonce(nonce, highest, window)) {
            return false to state
        }
        return true to NoiseSession.markNonceAsSeen(nonce, highest, window)
    }

    @Test
    fun receiveZeroThenOne_replayZero_isRejected() {
        var state = 0L to ByteArray(windowBytes)

        val (ok0, stateAfter0) = receive(0L, state)
        assertTrue("Nonce 0 must be accepted initially", ok0)
        state = stateAfter0

        val (ok1, stateAfter1) = receive(1L, state)
        assertTrue("Nonce 1 must be accepted", ok1)
        state = stateAfter1

        // Regression test for inverted bit-shift bug: previously ushr shifted bit 0 out of the byte
        val (replay0, _) = receive(0L, state)
        assertFalse("Replayed nonce 0 after receiving nonce 1 MUST be rejected", replay0)

        val (replay1, _) = receive(1L, state)
        assertFalse("Replayed nonce 1 MUST be rejected", replay1)
    }

    @Test
    fun crossByteBoundaryShifts_preserveSeenBitsAndAllowUnseenNonces() {
        var state = 0L to ByteArray(windowBytes)
        val seen = listOf(0L, 7L, 8L, 9L, 15L, 16L, 63L, 64L, 127L, 128L)

        for (n in seen) {
            val (ok, next) = receive(n, state)
            assertTrue("Nonce $n must be accepted on first delivery", ok)
            state = next
        }

        // Every previously seen nonce must now be rejected
        for (n in seen) {
            val (replayed, _) = receive(n, state)
            assertFalse("Seen nonce $n MUST be rejected on replay", replayed)
        }

        // Unseen intermediate nonces within window must be accepted once, then rejected
        for (n in listOf(1L, 6L, 10L, 14L, 62L, 65L, 126L)) {
            val (first, next) = receive(n, state)
            assertTrue("Unseen out-of-order nonce $n must be accepted", first)
            state = next

            val (second, _) = receive(n, state)
            assertFalse("Out-of-order nonce $n MUST be rejected on second delivery", second)
        }
    }

    @Test
    fun exactByteShift_andNonMultipleByteShift_preserveHistory() {
        var state = 0L to ByteArray(windowBytes)
        state = receive(0L, state).second
        state = receive(8L, state).second // shift == 8 (bitShift == 0)
        assertFalse("Nonce 0 must remain rejected after exact 8-bit shift", receive(0L, state).first)
        assertTrue("Nonce 1 must still be accepted", receive(1L, state).first)

        state = receive(17L, state).second // shift == 9 (byteShift == 1, bitShift == 1)
        assertFalse("Nonce 0 must remain rejected after 9-bit shift", receive(0L, state).first)
        assertFalse("Nonce 8 must remain rejected after 9-bit shift", receive(8L, state).first)
        assertTrue("Nonce 9 must still be accepted", receive(9L, state).first)
    }

    @Test
    fun nonceAtAndOutsideWindowBoundary_andNegativeNonce_areRejected() {
        var state = 0L to ByteArray(windowBytes)
        state = receive(0L, state).second
        state = receive(1024L, state).second // shift == 1024 -> clears window

        assertFalse("Nonce 0 is outside 1024-entry window at highest=1024", receive(0L, state).first)
        assertFalse("Negative nonce must be rejected", receive(-1L, state).first)

        val (ok1, stateAfter1) = receive(1L, state)
        assertTrue("Nonce 1 is inside 1024-entry window at highest=1024", ok1)
        assertFalse("Nonce 1 must be rejected on replay", receive(1L, stateAfter1).first)
    }

    @Test
    fun largeNonceJump_exceedingSignedIntMax_clearsWindowWithoutOverflow() {
        // Regression test: previously (receivedNonce - highestReceivedNonce).toInt() overflowed to
        // negative Int for jumps >= 2^31 (e.g., 0x80000001L from 0L), bypassing window clear and
        // causing ArrayIndexOutOfBoundsException.
        val initialWindow = ByteArray(windowBytes) { 0xFF.toByte() }
        val (newHighest, newWindow) = NoiseSession.markNonceAsSeen(0x80000001L, 0L, initialWindow)

        assertTrue("Highest nonce must advance to 0x80000001L", newHighest == 0x80000001L)
        assertTrue("Only bit 0 of byte 0 should be set after full window clear", newWindow[0].toInt() == 1)
        for (i in 1 until newWindow.size) {
            assertTrue("Byte $i must be cleared to 0", newWindow[i].toInt() == 0)
        }
        assertFalse(
            "Replayed 0x80000001L must be rejected",
            NoiseSession.isValidNonce(0x80000001L, newHighest, newWindow)
        )
        assertTrue(
            "Unseen 0x80000000L within new window must be accepted",
            NoiseSession.isValidNonce(0x80000000L, newHighest, newWindow)
        )
        assertFalse(
            "Old nonce 0L must be rejected after jump",
            NoiseSession.isValidNonce(0L, newHighest, newWindow)
        )
    }
}
