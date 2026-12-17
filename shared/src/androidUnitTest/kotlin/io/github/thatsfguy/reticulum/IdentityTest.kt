package io.github.thatsfguy.reticulum

import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.crypto.computeDestinationHash
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IdentityTest {

    @Test fun aliceIdentityHashAndDestHash() = runTest {
        val crypto = TestVectors.crypto
        val id = Identity(crypto)
        id.loadFromPrivateKeys(
            encPriv = TestVectors.Alice.encPriv,
            sigPriv = TestVectors.Alice.sigPriv,
            ratchetPriv = TestVectors.Alice.ratchetPriv,
        )
        assertContentEquals(TestVectors.Alice.publicKey, id.publicKey)
        assertContentEquals(TestVectors.Alice.identityHash, id.hash!!)

        val dest = computeDestinationHash(crypto, "lxmf.delivery", id.hash!!)
        assertContentEquals(TestVectors.Alice.destHash, dest)
    }

    @Test fun rotateRatchetChangesRatchetButNotIdentity() = runTest {
        // Outbound-delivery bug 2026-05-03: every announce after the
        // first one in a session reuses the same ratchet pubkey, so
        // transit nodes dedupe (destHash, ratchet) and our subsequent
        // announces never propagate to siblings on the same TCP rnsd.
        // Identity.rotateRatchet() exists to swap in a fresh ratchet
        // without touching the long-term encryption / signing keys (so
        // our destHash and identity stay stable across rotations).
        val crypto = TestVectors.crypto
        val id = Identity(crypto)
        id.generate()

        val origEncPriv  = id.encPrivKey!!.copyOf()
        val origEncPub   = id.encPubKey!!.copyOf()
        val origSigPriv  = id.sigPrivKey!!.copyOf()
        val origSigPub   = id.sigPubKey!!.copyOf()
        val origHash     = id.hash!!.copyOf()
        val origRatchetPriv = id.ratchetPrivKey!!.copyOf()
        val origRatchetPub  = id.ratchetPubKey!!.copyOf()

        id.rotateRatchet()

        // Ratchet must change.
        assertNotNull(id.ratchetPrivKey)
        assertNotNull(id.ratchetPubKey)
        assertFalse(
            id.ratchetPrivKey!!.contentEquals(origRatchetPriv),
            "rotateRatchet must generate a new ratchet privkey",
        )
        assertFalse(
            id.ratchetPubKey!!.contentEquals(origRatchetPub),
            "rotateRatchet must generate a new ratchet pubkey",
        )

        // Long-term keys + identity hash must NOT change. If they did,
        // every announce would change destHash and break every cached
        // path on the network.
        assertContentEquals(origEncPriv, id.encPrivKey)
        assertContentEquals(origEncPub,  id.encPubKey)
        assertContentEquals(origSigPriv, id.sigPrivKey)
        assertContentEquals(origSigPub,  id.sigPubKey)
        assertContentEquals(origHash,    id.hash)
    }

    @Test fun rotateRatchetTwiceProducesThreeDistinctRatchets() = runTest {
        val crypto = TestVectors.crypto
        val id = Identity(crypto)
        id.generate()
        val r0 = id.ratchetPubKey!!.copyOf()
        id.rotateRatchet()
        val r1 = id.ratchetPubKey!!.copyOf()
        id.rotateRatchet()
        val r2 = id.ratchetPubKey!!.copyOf()
        assertFalse(r0.contentEquals(r1), "1st rotation must change ratchet")
        assertFalse(r1.contentEquals(r2), "2nd rotation must change ratchet again")
        assertFalse(r0.contentEquals(r2), "3 ratchets must all be distinct")
    }

    // Regression for the v0.1.36 mobile-to-mobile ratchet-race bug.
    // The receiver of an in-flight DATA encrypted to our prior ratchet
    // pub must still be able to decrypt — so rotation MUST stash the
    // outgoing privkey (at the head of the ring).
    @Test fun rotateRatchetPreservesPreviousPrivkey() = runTest {
        val crypto = TestVectors.crypto
        val id = Identity(crypto)
        id.generate()
        val priv0 = id.ratchetPrivKey!!.copyOf()

        id.rotateRatchet()

        assertNotNull(id.previousRatchetPrivKey)
        assertContentEquals(
            priv0, id.previousRatchetPrivKey,
            "after first rotation, the ring head must equal the pre-rotation privkey",
        )
        assertFalse(
            id.ratchetPrivKey!!.contentEquals(priv0),
            "current ratchet privkey must have rotated to a fresh value",
        )
    }

    // Cold-start half of the ratchet-continuity fix (2026-07-28
    // divergence audit), extended to the whole ring: every rotated-out
    // privkey is persisted and handed back on load, so a relaunched
    // process can still decrypt DATA encrypted to any retained ratchet.
    @Test fun loadFromPrivateKeysRestoresRatchetRing() = runTest {
        val crypto = TestVectors.crypto
        val first = Identity(crypto)
        first.generate()
        repeat(3) { first.rotateRatchet() }
        val currentPriv = first.ratchetPrivKey!!.copyOf()
        val ring = first.ratchetRing.map { it.copyOf() }
        assertEquals(3, ring.size)

        // Simulate process death + reload through the storage codec.
        val packed = Identity.packRatchetRing(ring)
        val reloaded = Identity(crypto)
        reloaded.loadFromPrivateKeys(
            encPriv = first.encPrivKey!!,
            sigPriv = first.sigPrivKey!!,
            ratchetPriv = currentPriv,
            ratchetRing = Identity.unpackRatchetRing(packed),
        )

        assertContentEquals(currentPriv, reloaded.ratchetPrivKey)
        assertEquals(ring.size, reloaded.ratchetRing.size)
        ring.zip(reloaded.ratchetRing).forEach { (a, b) -> assertContentEquals(a, b) }
        assertContentEquals(first.hash!!, reloaded.hash!!)
    }

    @Test fun rotationPushesOntoRingNewestFirst() = runTest {
        val crypto = TestVectors.crypto
        val id = Identity(crypto)
        id.generate()
        assertTrue(id.ratchetRing.isEmpty(), "fresh identity has no rotated-out ratchets")
        val priv0 = id.ratchetPrivKey!!.copyOf()
        id.rotateRatchet()
        val priv1 = id.ratchetPrivKey!!.copyOf()
        id.rotateRatchet()
        val priv2 = id.ratchetPrivKey!!.copyOf()
        id.rotateRatchet()
        // Three rotations: the ring holds all three outgoing keys, the
        // most recently rotated-out first. Nothing is dropped — this is
        // what the old single "previous" slot got wrong for priv0/priv1.
        assertEquals(3, id.ratchetRing.size)
        assertContentEquals(priv2, id.ratchetRing[0])
        assertContentEquals(priv1, id.ratchetRing[1])
        assertContentEquals(priv0, id.ratchetRing[2])
        assertContentEquals(priv2, id.previousRatchetPrivKey)
        assertFalse(id.ratchetRing.any { it.contentEquals(id.ratchetPrivKey!!) })
    }

    @Test fun ringCapEvictsOldest() = runTest {
        val crypto = TestVectors.crypto
        val id = Identity(crypto)
        id.generate()
        val first = id.ratchetPrivKey!!.copyOf()
        id.rotateRatchet()
        val second = id.ratchetPrivKey!!.copyOf()
        repeat(Identity.RATCHET_RING_SIZE - 1) { id.rotateRatchet() }
        // Exactly full: the very first ratchet is the oldest entry.
        assertEquals(Identity.RATCHET_RING_SIZE, id.ratchetRing.size)
        assertContentEquals(first, id.ratchetRing.last())

        id.rotateRatchet()
        assertEquals(Identity.RATCHET_RING_SIZE, id.ratchetRing.size, "ring must stay capped")
        assertFalse(id.ratchetRing.any { it.contentEquals(first) }, "oldest key must be evicted")
        assertContentEquals(second, id.ratchetRing.last(), "next-oldest becomes the tail")
    }

    @Test fun loadEnforcesRingCapAndDropsMalformedKeys() = runTest {
        val crypto = TestVectors.crypto
        val oversized = List(Identity.RATCHET_RING_SIZE + 5) { i -> ByteArray(32) { i.toByte() } }
        val id = Identity(crypto)
        id.loadFromPrivateKeys(
            encPriv = TestVectors.Alice.encPriv,
            sigPriv = TestVectors.Alice.sigPriv,
            ratchetPriv = TestVectors.Alice.ratchetPriv,
            ratchetRing = listOf(ByteArray(31)) + oversized,
        )
        assertEquals(Identity.RATCHET_RING_SIZE, id.ratchetRing.size)
        assertContentEquals(oversized[0], id.ratchetRing[0], "newest kept, malformed key skipped")
    }

    @Test fun ratchetRingCodecRoundTripAndLegacyOneKeyForm() {
        val keys = List(4) { i -> ByteArray(32) { (i * 7 + it).toByte() } }
        val packed = Identity.packRatchetRing(keys)!!
        assertEquals(4 * 32, packed.size)
        val unpacked = Identity.unpackRatchetRing(packed)
        keys.zip(unpacked).forEach { (a, b) -> assertContentEquals(a, b) }

        // The schema migrations copy the pre-ring single previous-key
        // column straight into the ring column: a bare 32-byte key MUST
        // read back as a one-key ring.
        val legacy = ByteArray(32) { 0x5a }
        val one = Identity.unpackRatchetRing(legacy)
        assertEquals(1, one.size)
        assertContentEquals(legacy, one[0])
        assertContentEquals(legacy, Identity.packRatchetRing(listOf(legacy)))

        assertEquals(null, Identity.packRatchetRing(emptyList()))
        assertTrue(Identity.unpackRatchetRing(null).isEmpty())
        assertTrue(Identity.unpackRatchetRing(ByteArray(0)).isEmpty())
        // Not a whole number of keys (e.g. a sealed blob that slipped
        // through): lenient empty ring, never an exception.
        assertTrue(Identity.unpackRatchetRing(ByteArray(97)).isEmpty())
    }

    @Test fun decryptCandidatesOrderCurrentThenRingThenLongTerm() = runTest {
        val crypto = TestVectors.crypto
        val id = Identity(crypto)
        id.generate()
        repeat(2) { id.rotateRatchet() }
        val c = id.decryptCandidates()
        assertEquals(4, c.size)
        assertContentEquals(id.ratchetPrivKey!!, c[0])
        assertContentEquals(id.ratchetRing[0], c[1])
        assertContentEquals(id.ratchetRing[1], c[2])
        assertContentEquals(id.encPrivKey!!, c[3])
    }

    // The point of the ring: a peer that cached a ratchet pub several
    // rotations ago (missed our announces, or parked the message on a
    // propagation node) must still be decryptable — the old one-slot
    // design dropped this silently. SPEC §7.4.
    @Test fun decryptsMessageEncryptedToRatchetSeveralRotationsOld() = runTest {
        val crypto = TestVectors.crypto
        val tc = TokenCrypto(crypto)
        val id = Identity(crypto)
        id.generate()
        val stalePub = id.ratchetPubKey!!.copyOf()
        val plaintext = "sent to a ratchet we rotated away from".encodeToByteArray()
        val token = tc.encrypt(plaintext, stalePub, id.hash!!)

        repeat(10) { id.rotateRatchet() }

        assertContentEquals(plaintext, tc.decrypt(token, id.decryptCandidates(), id.hash!!))
        // And after a restart through the storage codec.
        val reloaded = Identity(crypto)
        reloaded.loadFromPrivateKeys(
            encPriv = id.encPrivKey!!,
            sigPriv = id.sigPrivKey!!,
            ratchetPriv = id.ratchetPrivKey,
            ratchetRing = Identity.unpackRatchetRing(Identity.packRatchetRing(id.ratchetRing)),
        )
        assertContentEquals(plaintext, tc.decrypt(token, reloaded.decryptCandidates(), reloaded.hash!!))
        // Long-term-key traffic still decrypts behind the whole ring.
        val longTerm = tc.encrypt(plaintext, id.encPubKey!!, id.hash!!)
        assertContentEquals(plaintext, tc.decrypt(longTerm, reloaded.decryptCandidates(), reloaded.hash!!))
    }

    @Test fun messageToEvictedRatchetNoLongerDecrypts() = runTest {
        val crypto = TestVectors.crypto
        val tc = TokenCrypto(crypto)
        val id = Identity(crypto)
        id.generate()
        val token = tc.encrypt("gone".encodeToByteArray(), id.ratchetPubKey!!, id.hash!!)
        repeat(Identity.RATCHET_RING_SIZE + 1) { id.rotateRatchet() }
        assertTrue(runCatching { tc.decrypt(token, id.decryptCandidates(), id.hash!!) }.isFailure)
    }

    @Test fun bobIdentityHashAndDestHash() = runTest {
        val crypto = TestVectors.crypto
        val id = Identity(crypto)
        id.loadFromPrivateKeys(
            encPriv = TestVectors.Bob.encPriv,
            sigPriv = TestVectors.Bob.sigPriv,
            ratchetPriv = TestVectors.Bob.ratchetPriv,
        )
        assertContentEquals(TestVectors.Bob.publicKey, id.publicKey)
        assertContentEquals(TestVectors.Bob.identityHash, id.hash!!)

        val dest = computeDestinationHash(crypto, "lxmf.delivery", id.hash!!)
        assertContentEquals(TestVectors.Bob.destHash, dest)
    }
}
