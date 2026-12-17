package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.InMemoryDestRepo
import io.github.thatsfguy.reticulum.InMemoryIdentityRepo
import io.github.thatsfguy.reticulum.InMemoryMsgRepo
import io.github.thatsfguy.reticulum.TestVectors
import io.github.thatsfguy.reticulum.crypto.Stamps
import io.github.thatsfguy.reticulum.crypto.computeDestinationHash
import io.github.thatsfguy.reticulum.link.Link
import io.github.thatsfguy.reticulum.link.computeLinkId
import io.github.thatsfguy.reticulum.protocol.CTX_LRPROOF
import io.github.thatsfguy.reticulum.protocol.CTX_LRRTT
import io.github.thatsfguy.reticulum.protocol.DEST_LINK
import io.github.thatsfguy.reticulum.protocol.DEST_SINGLE
import io.github.thatsfguy.reticulum.protocol.HEADER_1
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.PACKET_LINKREQ
import io.github.thatsfguy.reticulum.protocol.PACKET_PROOF
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.protocol.parsePacket
import io.github.thatsfguy.reticulum.transport.IncomingPacket
import io.github.thatsfguy.reticulum.transport.Transport
import io.github.thatsfguy.reticulum.transport.TransportState
import io.github.thatsfguy.reticulum.transport.toHex
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Inbound links need no authentication, so what a stranger's requests
 *  can replace or allocate has to be limited here. */
class ResponderSessionLimitsTest {

    private class Rig(val scope: TestScope) {
        var now = 1_700_000_000_000L
        val transport = LinkRequestTransport()
        val engine = ReticulumEngine(
            crypto = TestVectors.crypto,
            identityRepo = InMemoryIdentityRepo(),
            destinationRepo = InMemoryDestRepo(),
            messageRepo = InMemoryMsgRepo(),
            scope = scope.backgroundScope,
            nowMs = { now },
            displayNameProvider = { "Test" },
        )
        private var ourDest = ByteArray(0)

        suspend fun start() {
            ourDest = computeDestinationHash(
                TestVectors.crypto, "lxmf.delivery", engine.ensureIdentity().hash!!,
            )
            engine.attach(transport, ReticulumEngine.TransportKind.Tcp)
            scope.testScheduler.runCurrent()
        }

        /** Initiator halves of the requests we sent, by link id, so a
         *  handshake can be completed with a real LRRTT. */
        val initiators = mutableMapOf<String, Link>()

        /** A LINKREQUEST stamped at [cost] (SPEC §6.1.1). Defaults to the
         *  cost our announce advertises, which the engine enforces. */
        suspend fun linkRequest(
            cost: Double = Stamps.LXMF_DELIVERY_LINK_COST,
            signalling: ByteArray? = null,
        ): ByteArray {
            val (initiator, data) = Link.createInitiator(
                peerLongTermSigPub = engine.ensureIdentity().sigPubKey!!,
                peerDestHash = ourDest,
                crypto = TestVectors.crypto,
                nowMs = now,
                linkCost = cost,
            )
            val payload = if (signalling == null) data else data.copyOfRange(0, 64) + signalling
            val packet = buildPacket(
                headerType = HEADER_1, destType = DEST_SINGLE, packetType = PACKET_LINKREQ,
                destHash = ourDest, payload = payload,
            )
            initiator.setLinkIdFromPacket(parsePacket(packet)!!)
            initiators[initiator.linkId!!.toHex()] = initiator
            return packet
        }

        /** A request whose key misses our cost. */
        suspend fun unstampedRequest(): ByteArray {
            while (true) {
                val packet = linkRequest(cost = 0.0)
                val parsed = parsePacket(packet)!!
                if (!Link.requestStampValid(parsed.destHash, parsed.payload, Stamps.LXMF_DELIVERY_LINK_COST)) {
                    return packet
                }
            }
        }

        suspend fun receive(packet: ByteArray) {
            transport.inject(packet)
            scope.testScheduler.runCurrent()
        }

        /** Send a fresh request and return its link id. */
        suspend fun open(): String {
            val request = linkRequest()
            receive(request)
            return computeLinkId(parsePacket(request)!!, TestVectors.crypto).toHex()
        }

        fun lrProofs() = transport.sent.mapNotNull { parsePacket(it) }
            .filter { it.packetType == PACKET_PROOF && it.context == CTX_LRPROOF }

        /** Validate our LRPROOF as the initiator and send its LRRTT (SPEC §6.4.2). */
        suspend fun completeHandshake(linkId: ByteArray) {
            val initiator = initiators.getValue(linkId.toHex())
            val proof = lrProofs().single { it.destHash.contentEquals(linkId) }
            val result = initiator.validateProof(proof.payload, now) as Link.LrProofResult.Success
            receive(buildPacket(
                headerType = HEADER_1, destType = DEST_LINK, packetType = PACKET_DATA,
                destHash = linkId, context = CTX_LRRTT, payload = result.rttData,
            ))
        }

        fun proofsSent(): Int = lrProofs().size
    }

    private fun hexToId(hex: String) = ByteArray(hex.length / 2) {
        hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }

    @Test fun `replayed request is ignored and sends no second proof`() = runTest {
        val rig = Rig(this).also { it.start() }
        val request = rig.linkRequest()

        rig.receive(request)
        rig.receive(request)

        assertEquals(1, rig.proofsSent())
        assertEquals(1, rig.engine.responderSessionIds().size)
    }

    @Test fun `a burst beyond the limit gets no proof until the bucket refills`() = runTest {
        val rig = Rig(this).also { it.start() }

        repeat(LINK_REQUEST_BURST + 5) { rig.open() }
        assertEquals(LINK_REQUEST_BURST, rig.proofsSent())

        rig.now += LINK_REQUEST_REFILL_MS
        rig.open()
        assertEquals(LINK_REQUEST_BURST + 1, rig.proofsSent())
    }

    @Test fun `silent session is dropped once stale`() = runTest {
        val rig = Rig(this).also { it.start() }
        val old = rig.open()

        rig.now += RESPONDER_STALE_MS + 1
        val fresh = rig.open()

        assertEquals(setOf(fresh), rig.engine.responderSessionIds())
    }

    @Test fun `session within the stale window is kept`() = runTest {
        val rig = Rig(this).also { it.start() }
        val first = rig.open()

        rig.now += RESPONDER_STALE_MS
        rig.open()

        assertTrue(first in rig.engine.responderSessionIds())
    }

    @Test fun `sessions never exceed the cap and the oldest handshake goes first`() = runTest {
        val rig = Rig(this).also { it.start() }
        val first = rig.open()
        repeat(MAX_RESPONDER_SESSIONS - 1) { rig.now += LINK_REQUEST_REFILL_MS; rig.open() }
        assertEquals(MAX_RESPONDER_SESSIONS, rig.engine.responderSessionIds().size)

        rig.now += LINK_REQUEST_REFILL_MS
        val newest = rig.open()

        val ids = rig.engine.responderSessionIds()
        assertEquals(MAX_RESPONDER_SESSIONS, ids.size)
        assertFalse(first in ids)
        assertTrue(newest in ids)
    }

    @Test fun `a flood evicts handshakes before an established link`() = runTest {
        val rig = Rig(this).also { it.start() }
        val established = rig.open()
        rig.completeHandshake(hexToId(established))

        repeat(MAX_RESPONDER_SESSIONS * 2) { rig.now += LINK_REQUEST_REFILL_MS; rig.open() }

        assertTrue(established in rig.engine.responderSessionIds())
    }

    // SPEC §6.1.1: we enforce the link cost our announce advertises.
    @Test fun `request missing our link cost gets no proof and no session`() = runTest {
        val rig = Rig(this).also { it.start() }
        rig.receive(rig.unstampedRequest())
        assertEquals(0, rig.proofsSent())
        assertTrue(rig.engine.responderSessionIds().isEmpty())
    }

    // SPEC §6.4.2: only a valid LRRTT establishes the link.
    @Test fun `a real LRRTT establishes the session`() = runTest {
        val rig = Rig(this).also { it.start() }
        val id = rig.open()
        assertFalse(rig.engine.isResponderEstablished(id))
        rig.completeHandshake(hexToId(id))
        assertTrue(rig.engine.isResponderEstablished(id))
    }

    // SPEC §6.6.3: a TCP peer asking for upstream's 256 KiB TCP MTU gets
    // 500, which our HDLC framer and Resource code carry.
    @Test fun `tcp request for a huge MTU is confirmed at 500`() = runTest {
        val rig = Rig(this).also { it.start() }
        rig.receive(rig.linkRequest(signalling = byteArrayOf(0x24, 0x00, 0x00)))
        val proof = rig.lrProofs().single()
        assertEquals(99, proof.payload.size)
        assertEquals("2001f4", proof.payload.copyOfRange(96, 99).toHex())
    }
}

/** Channel-backed so injected packets are delivered under runTest. */
private class LinkRequestTransport : Transport {
    private val _state = MutableStateFlow(TransportState.Connected)
    override val state: StateFlow<TransportState> = _state
    private val _incoming = Channel<IncomingPacket>(64)
    override val incoming: Flow<IncomingPacket> = _incoming.receiveAsFlow()
    val sent = mutableListOf<ByteArray>()
    override suspend fun connect() { _state.value = TransportState.Connected }
    override suspend fun disconnect() {
        _state.value = TransportState.Disconnected
        _incoming.close()
    }
    override suspend fun send(packet: ByteArray) { sent += packet }
    suspend fun inject(packet: ByteArray) { _incoming.send(IncomingPacket(packet, null)) }
}
