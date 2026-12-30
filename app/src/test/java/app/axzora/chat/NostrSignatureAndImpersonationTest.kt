package app.axzora.chat

import app.axzora.chat.nostr.NostrCrypto
import app.axzora.chat.nostr.NostrEvent
import app.axzora.chat.nostr.NostrIdentity
import app.axzora.chat.nostr.NostrKind
import app.axzora.chat.nostr.NostrProtocol
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Unit tests for NIP-17 seal/rumor sender impersonation defense and Nostr Schnorr verification (B2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class NostrSignatureAndImpersonationTest {

    private val gson = Gson()

    private fun wrapSealInGiftWrap(seal: NostrEvent, recipientPubkey: String): NostrEvent {
        val (wrapPriv, wrapPub) = NostrCrypto.generateKeyPair()
        val encrypted = NostrCrypto.encryptNIP44(
            plaintext = gson.toJson(seal),
            recipientPublicKeyHex = recipientPubkey,
            senderPrivateKeyHex = wrapPriv
        )
        return NostrEvent(
            pubkey = wrapPub,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = NostrKind.GIFT_WRAP,
            tags = listOf(listOf("p", recipientPubkey)),
            content = encrypted
        ).sign(wrapPriv)
    }

    @Test
    fun legitimateNip17Message_decryptsAndReturnsAuthenticSender() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()

        val giftWraps = NostrProtocol.createPrivateMessage(
            content = "hello bob",
            recipientPubkey = bob.publicKeyHex,
            senderIdentity = alice
        )
        assertEquals(1, giftWraps.size)

        val decrypted = NostrProtocol.decryptPrivateMessage(giftWraps.first(), bob)
        assertNotNull("Valid NIP-17 message must decrypt", decrypted)
        assertEquals("hello bob", decrypted!!.first)
        assertEquals(alice.publicKeyHex, decrypted.second)
    }

    @Test
    fun forgedRumorPubkeyImpersonatingVictim_isRejected() {
        val victim = NostrIdentity.generate()
        val mallory = NostrIdentity.generate()
        val bob = NostrIdentity.generate()

        // Mallory constructs an unsigned rumor claiming to be from Victim
        val spoofedRumor = NostrEvent(
            pubkey = victim.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(listOf("p", bob.publicKeyHex)),
            content = "impersonated message"
        ).let { it.copy(id = it.computeEventIdHex()) }

        // Mallory seals and signs with Mallory's own key
        val encryptedRumor = NostrCrypto.encryptNIP44(
            plaintext = gson.toJson(spoofedRumor),
            recipientPublicKeyHex = bob.publicKeyHex,
            senderPrivateKeyHex = mallory.privateKeyHex
        )
        val mallorySeal = NostrEvent(
            pubkey = mallory.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = NostrKind.SEAL,
            tags = emptyList(),
            content = encryptedRumor
        ).sign(mallory.privateKeyHex)

        val giftWrap = wrapSealInGiftWrap(mallorySeal, bob.publicKeyHex)

        val result = NostrProtocol.decryptPrivateMessage(giftWrap, bob)
        assertNull("NIP-17 rumor with pubkey != seal.pubkey MUST be rejected", result)
    }

    @Test
    fun tamperedSealSignature_isRejected() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()

        val rumor = NostrEvent(
            pubkey = alice.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(listOf("p", bob.publicKeyHex)),
            content = "authentic rumor"
        ).let { it.copy(id = it.computeEventIdHex()) }

        val encryptedRumor = NostrCrypto.encryptNIP44(
            plaintext = gson.toJson(rumor),
            recipientPublicKeyHex = bob.publicKeyHex,
            senderPrivateKeyHex = alice.privateKeyHex
        )
        val validSeal = NostrEvent(
            pubkey = alice.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = NostrKind.SEAL,
            tags = emptyList(),
            content = encryptedRumor
        ).sign(alice.privateKeyHex)

        // Corrupt the seal signature
        val forgedSig = "0".repeat(128)
        val tamperedSeal = validSeal.copy(sig = forgedSig)
        val giftWrap = wrapSealInGiftWrap(tamperedSeal, bob.publicKeyHex)

        val result = NostrProtocol.decryptPrivateMessage(giftWrap, bob)
        assertNull("Seal with invalid Schnorr signature MUST be rejected", result)
    }

    @Test
    fun wrongSealKind_isRejected() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()

        val rumor = NostrEvent(
            pubkey = alice.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(listOf("p", bob.publicKeyHex)),
            content = "wrong kind inner event"
        ).let { it.copy(id = it.computeEventIdHex()) }

        val encryptedRumor = NostrCrypto.encryptNIP44(
            plaintext = gson.toJson(rumor),
            recipientPublicKeyHex = bob.publicKeyHex,
            senderPrivateKeyHex = alice.privateKeyHex
        )
        val wrongKindSeal = NostrEvent(
            pubkey = alice.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = NostrKind.TEXT_NOTE, // Must be NostrKind.SEAL (13)
            tags = emptyList(),
            content = encryptedRumor
        ).sign(alice.privateKeyHex)

        val giftWrap = wrapSealInGiftWrap(wrongKindSeal, bob.publicKeyHex)

        val result = NostrProtocol.decryptPrivateMessage(giftWrap, bob)
        assertNull("Unwrapped seal with kind != SEAL MUST be rejected", result)
    }

    @Test
    fun forgedGiftWrapSignature_isRejected() {
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()

        val validWrap = NostrProtocol.createPrivateMessage("hi", bob.publicKeyHex, alice).first()
        val tamperedWrap = validWrap.copy(sig = "f".repeat(128))

        assertNull(
            "Gift wrap with invalid signature MUST be rejected",
            NostrProtocol.decryptPrivateMessage(tamperedWrap, bob)
        )
    }

    @Test
    fun geohashEventSignatureVerification_acceptsValidAndRejectsTampered() {
        val alice = NostrIdentity.generate()
        val event = NostrEvent(
            pubkey = alice.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = NostrKind.EPHEMERAL_EVENT,
            tags = listOf(listOf("g", "dr5reg")),
            content = "hello geohash"
        ).sign(alice.privateKeyHex)

        assertTrue("Valid signed geohash event must pass signature verification", event.isValidSignature())
        assertFalse(
            "Tampered content must fail signature verification",
            event.copy(content = "tampered").isValidSignature()
        )
        assertFalse(
            "Missing signature must fail signature verification",
            event.copy(sig = null).isValidSignature()
        )
    }
}
