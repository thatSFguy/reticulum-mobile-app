package io.github.thatsfguy.reticulum

import io.github.thatsfguy.reticulum.announce.buildAnnounce
import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.crypto.computeDestinationHash
import io.github.thatsfguy.reticulum.engine.ReticulumEngine
import io.github.thatsfguy.reticulum.protocol.CTX_NONE
import io.github.thatsfguy.reticulum.protocol.DEST_SINGLE
import io.github.thatsfguy.reticulum.protocol.HEADER_1
import io.github.thatsfguy.reticulum.protocol.PACKET_ANNOUNCE
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.transport.toHex
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull

/**
 * SPEC §4.5 step 6.2: `known_ratchets` is written only when an announce
 * carries a ratchet (context_flag == 1). A later ratchet-less announce
 * must leave the stored ratchet alone; it used to overwrite it with null,
 * silently dropping us back to the long-term key for that peer.
 */
class AnnounceRatchetCacheTest {

    @Test fun `a ratchet-less announce keeps the stored ratchet`() = runTest {
        val engine = newEngine()
        val bob = Identity(TestVectors.crypto).also { it.generate() }
        val bobDest = computeDestinationHash(TestVectors.crypto, "lxmf.delivery", bob.hash!!)

        engine.forTest_handleIncoming(announce(bob, bobDest, withRatchet = true, now = 1_700_000_000L),
            ReticulumEngine.TransportKind.Tcp)
        val first = assertNotNull(destRepo.get(bobDest.toHex())?.ratchetPub, "ratchet stored")
        assertContentEquals(bob.ratchetPubKey, first)

        engine.forTest_handleIncoming(announce(bob, bobDest, withRatchet = false, now = 1_700_000_100L),
            ReticulumEngine.TransportKind.Tcp)
        assertContentEquals(bob.ratchetPubKey, destRepo.get(bobDest.toHex())?.ratchetPub,
            "a ratchet-less announce must not erase the known ratchet")

        engine.detach()
        coroutineContext.cancelChildren()
        testScheduler.advanceUntilIdle()
    }

    private val destRepo = InMemoryDestRepo()

    private fun TestScope.newEngine() = ReticulumEngine(
        crypto = TestVectors.crypto,
        identityRepo = SeededIdentityRepo(),
        destinationRepo = destRepo,
        messageRepo = InMemoryMsgRepo(),
        scope = this,
        nowMs = { 1_700_000_000_000L },
        displayNameProvider = { "Test" },
    )

    private suspend fun announce(
        id: Identity, dest: ByteArray, withRatchet: Boolean, now: Long, name: String = "Bob",
    ): ByteArray {
        val crypto = TestVectors.crypto
        val stamps = io.github.thatsfguy.reticulum.crypto.Stamps
        val trailer = stamps.announceTrailer(
            stamps.generate(
                stamps.announceMaterial(dest, id.publicKey,
                    io.github.thatsfguy.reticulum.crypto.computeNameHash(crypto, "lxmf.delivery")),
                stamps.DESTINATION_VALUE, crypto = crypto,
            ),
            stamps.LXMF_DELIVERY_LINK_COST,
        )
        val (destHash, payload, _) = buildAnnounce(
            identity = id,
            crypto = crypto,
            appName = "lxmf.delivery",
            appData = io.github.thatsfguy.reticulum.codec.MessagePack.encode(listOf(name.encodeToByteArray(), 0)),
            ratchetPub = if (withRatchet) id.ratchetPubKey else null,
            nowSeconds = now,
            stampTrailer = trailer,
        )
        return buildPacket(
            headerType = HEADER_1,
            contextFlag = if (withRatchet) 1 else 0,
            destType = DEST_SINGLE,
            packetType = PACKET_ANNOUNCE,
            destHash = destHash,
            context = CTX_NONE,
            payload = payload,
        )
    }
}
