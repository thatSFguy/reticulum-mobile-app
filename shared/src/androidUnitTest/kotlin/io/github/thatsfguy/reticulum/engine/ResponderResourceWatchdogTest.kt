package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.TestVectors
import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.link.Link
import io.github.thatsfguy.reticulum.link.LinkState
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ADV
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_REQ
import io.github.thatsfguy.reticulum.protocol.DEST_LINK
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.protocol.parsePacket
import io.github.thatsfguy.reticulum.resource.Resource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #71: an inbound Resource on a peer-initiated (responder) link, over a
 * slow multi-hop LoRa route. The parts of the last request never arrive;
 * the receiver must notice and ask again rather than sit silent until
 * the sender gives up.
 */
class ResponderResourceWatchdogTest {
    private val tc = TokenCrypto(TestVectors.crypto)

    @Test fun `receiver re-requests after the answer to its last request is lost`() = runTest {
        val logs = mutableListOf<String>()
        val (session, link, sent) = newRig(logs)
        session.attachResourceScope(backgroundScope)
        attemptThenLoseAnswer(session, link, sent, logs, seed = 31)
    }

    /** The field run: attempt 1 is cancelled by the sender (ICL) part way,
     *  a few of its parts straggle in afterwards, then attempt 2 starts on
     *  the same link. */
    @Test fun `receiver re-requests on a second attempt after the first was cancelled`() = runTest {
        val logs = mutableListOf<String>()
        val (session, link, sent) = newRig(logs)
        session.attachResourceScope(backgroundScope)

        val first = Resource.buildOutbound(
            plain = ByteArray(18_464) { (it * 17 % 251).toByte() },
            link = tc, linkKey = link.derivedKey!!, linkId = link.linkId!!, crypto = TestVectors.crypto,
        ).single()
        session.handlePacket(linkPacket(link, CTX_RESOURCE_ADV, first.advBodyCipher))
        testScheduler.runCurrent()
        for (i in 0 until 4) {
            testScheduler.advanceTimeBy(11_000)
            session.handlePacket(linkPacket(link, CTX_RESOURCE, first.chunks[i]))
            testScheduler.runCurrent()
        }
        testScheduler.advanceTimeBy(4_000)
        session.handlePacket(linkPacket(link, io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ICL, first.advertisement.hash))
        testScheduler.runCurrent()
        for (i in 4 until 7) {   // stragglers already in flight
            testScheduler.advanceTimeBy(11_000)
            session.handlePacket(linkPacket(link, CTX_RESOURCE, first.chunks[i]))
            testScheduler.runCurrent()
        }
        testScheduler.advanceTimeBy(9_000)
        sent.clear()
        attemptThenLoseAnswer(session, link, sent, logs, seed = 31)
    }

    /** The receiver keeps the CPU awake (TransferKeepAwake) exactly while
     *  a transfer is pending, so its watchdog's timer keeps running with
     *  the screen off, and lets go once the sender cancels. */
    @Test fun `an inbound transfer holds keep-awake until it ends`() = runTest {
        val (session, link, _) = newRig(mutableListOf())
        session.attachResourceScope(backgroundScope)
        val base = TransferKeepAwake.active.value
        val out = Resource.buildOutbound(
            plain = ByteArray(5_000) { (it % 251).toByte() },
            link = tc, linkKey = link.derivedKey!!, linkId = link.linkId!!, crypto = TestVectors.crypto,
        ).single()
        session.handlePacket(linkPacket(link, CTX_RESOURCE_ADV, out.advBodyCipher))
        testScheduler.runCurrent()
        assertEquals(base + 1, TransferKeepAwake.active.value, "held while the transfer is pending")
        session.handlePacket(linkPacket(link, io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ICL, out.advertisement.hash))
        testScheduler.runCurrent()
        assertEquals(base, TransferKeepAwake.active.value, "released when the sender cancels")
    }

    private suspend fun TestScope.attemptThenLoseAnswer(
        session: ResponderLinkSession,
        link: Link,
        sent: MutableList<ByteArray>,
        logs: MutableList<String>,
        seed: Int,
    ) {
        val out = Resource.buildOutbound(
            plain = ByteArray(18_464) { (it * seed % 251).toByte() },
            link = tc, linkKey = link.derivedKey!!, linkId = link.linkId!!, crypto = TestVectors.crypto,
        ).single()
        val hashmap = out.advertisement.hashmap
        session.handlePacket(linkPacket(link, CTX_RESOURCE_ADV, out.advBodyCipher))
        testScheduler.runCurrent()

        // Play the sender: answer each REQ by sending its parts one every
        // 11 s (the measured pace over 3 hops), until 15 parts are in.
        var answered = 0
        var delivered = 0
        while (delivered < 15) {
            val reqs = sent.map { parsePacket(it)!! }.filter { it.context == CTX_RESOURCE_REQ }
            val req = reqs.getOrNull(answered) ?: error("receiver sent no REQ #$answered; logs=$logs")
            answered++
            val body = tc.decryptWithDerivedKey(req.payload, link.derivedKey!!)
            val wanted = body.copyOfRange(1 + 32, body.size).toList().chunked(4).map { it.toByteArray() }
            for (h in wanted) {
                val idx = hashmap.indexOfFirst { it.contentEquals(h) }
                testScheduler.advanceTimeBy(11_000)
                session.handlePacket(linkPacket(link, CTX_RESOURCE, out.chunks[idx]))
                testScheduler.runCurrent()
                delivered++
            }
        }

        // The next request's parts are lost. Within upstream's retry
        // timing the receiver must ask again — the field log showed 171 s
        // of silence here.
        val reqsBefore = sent.count { parsePacket(it)!!.context == CTX_RESOURCE_REQ }
        testScheduler.advanceTimeBy(150_000)
        testScheduler.runCurrent()
        val reqsAfter = sent.count { parsePacket(it)!!.context == CTX_RESOURCE_REQ }
        assertTrue(
            reqsAfter > reqsBefore,
            "no re-request in 150 s after the last parts stopped; logs:\n" + logs.takeLast(12).joinToString("\n"),
        )
    }

    private suspend fun linkPacket(link: Link, ctx: Int, body: ByteArray) = parsePacket(buildPacket(
        destType = DEST_LINK, packetType = PACKET_DATA, destHash = link.linkId!!, context = ctx,
        payload = if (ctx == CTX_RESOURCE_ADV || ctx == CTX_RESOURCE) body else tc.encryptWithDerivedKey(body, link.derivedKey!!),
    ))!!

    private data class Rig(val session: ResponderLinkSession, val link: Link, val sent: MutableList<ByteArray>)

    private fun TestScope.newRig(logs: MutableList<String>): Rig {
        val crypto = TestVectors.crypto
        val link = Link(crypto)
        link.linkId = ByteArray(16) { (it + 0xa0).toByte() }
        link.derivedKey = runBlocking {
            crypto.hkdfDerive(ByteArray(32) { (it + 0xc0).toByte() }, link.linkId!!, ByteArray(0), 64)
        }
        link.state = LinkState.ACTIVE
        link.rttSeconds = 7.391
        val identity = Identity(crypto)
        runBlocking { identity.loadFromPublicKey(TestVectors.Bob.publicKey) }
        val sent = mutableListOf<ByteArray>()
        val session = ResponderLinkSession(
            link = link,
            identity = identity,
            crypto = crypto,
            sender = { sent.add(it) },
            nowMs = { 1_700_000_000_000L + testScheduler.currentTime },
            onLxmfReceived = { _, _, _, _, _, _ -> },
            onClose = { _, _ -> },
            logger = { logs.add("${testScheduler.currentTime / 1000}s $it") },
        )
        return Rig(session, link, sent)
    }
}
