package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.InMemoryDestRepo
import io.github.thatsfguy.reticulum.InMemoryIdentityRepo
import io.github.thatsfguy.reticulum.InMemoryMsgRepo
import io.github.thatsfguy.reticulum.TestVectors
import io.github.thatsfguy.reticulum.announce.buildAnnounce
import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.protocol.DEST_SINGLE
import io.github.thatsfguy.reticulum.protocol.HEADER_2
import io.github.thatsfguy.reticulum.protocol.PACKET_ANNOUNCE
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.DEST_PLAIN
import io.github.thatsfguy.reticulum.protocol.PACKET_LINKREQ
import io.github.thatsfguy.reticulum.protocol.Packet
import io.github.thatsfguy.reticulum.protocol.TRANSPORT_TRANSPORT
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.protocol.parsePacket
import io.github.thatsfguy.reticulum.transport.IncomingPacket
import io.github.thatsfguy.reticulum.transport.Transport
import io.github.thatsfguy.reticulum.transport.TransportState
import io.github.thatsfguy.reticulum.transport.toHex
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A Nomad fetch asks for a fresh path and then builds its LINKREQUEST.
 * The wait between the two must end when the reply arrives, including a
 * reply replay dedup then discards, and must not outlast its cap.
 */
class PathReplyWaitTest {
    private val staleHop = ByteArray(16) { 0x11 }
    private val freshHop = ByteArray(16) { 0x22 }

    private suspend fun newIdentity() = Identity(TestVectors.crypto).also { it.generate() }

    private inner class Fixture(
        scope: TestScope,
        val peer: Identity,
        /** Let the engine clock follow virtual time (path-request debounce). */
        clockFollowsScheduler: Boolean = false,
    ) {
        val destRepo = InMemoryDestRepo()
        val msgRepo = InMemoryMsgRepo()
        val transport = RecordingTransport()
        val engine = ReticulumEngine(
            crypto = TestVectors.crypto,
            identityRepo = InMemoryIdentityRepo(),
            destinationRepo = destRepo,
            messageRepo = msgRepo,
            scope = scope,
            nowMs = if (clockFollowsScheduler) {
                { 1_700_000_000_000L + scope.testScheduler.currentTime }
            } else {
                { 1_700_000_000_000L }
            },
            displayNameProvider = { "Test" },
            // stamp work on the virtual clock, not wall time (SPEC §6.1.1 / §7.1)
            computeDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(scope.testScheduler),
        )

        /** A signed announce from [identity], relayed via [nextHop]. */
        suspend fun announce(identity: Identity, hops: Int, nextHop: ByteArray): Pair<String, ByteArray> {
            val (destHash, payload, hasRatchet) = buildAnnounce(
                identity = identity, crypto = TestVectors.crypto,
                ratchetPub = identity.ratchetPubKey, nowSeconds = 1_700_000_000L,
            )
            return destHash.toHex() to buildPacket(
                headerType = HEADER_2, transportType = TRANSPORT_TRANSPORT,
                contextFlag = if (hasRatchet) 1 else 0,
                destType = DEST_SINGLE, packetType = PACKET_ANNOUNCE, hops = hops,
                destHash = destHash, transportId = nextHop, payload = payload,
            )
        }

        fun linkRequests(): List<Packet> = transport.sent.mapNotNull { parsePacket(it) }
            .filter { it.packetType == PACKET_LINKREQ }

        /** Stamped path requests (SPEC §7.1: PLAIN DATA, 64-byte body). */
        fun pathRequests(): List<Packet> = transport.sent.mapNotNull { parsePacket(it) }
            .filter { it.packetType == PACKET_DATA && it.destType == DEST_PLAIN }
    }

    private suspend fun TestScope.finish(f: Fixture) {
        f.transport.disconnect()
        f.engine.detach()
        coroutineContext.cancelChildren()
        testScheduler.advanceUntilIdle()
    }

    @Test fun `link request leaves as soon as a new route arrives and uses it`() = runTest {
        val f = Fixture(this, newIdentity())
        f.engine.attach(f.transport, ReticulumEngine.TransportKind.Tcp)
        val (hash, stale) = f.announce(f.peer, hops = 4, nextHop = staleHop)
        f.transport.inject(stale)
        testScheduler.runCurrent()

        async { f.engine.fetchNomadPage(hash, proofTimeoutMs = 60_000L, responseTimeoutMs = 60_000L) }
        testScheduler.advanceTimeBy(800L)
        testScheduler.runCurrent()
        assertEquals(0, f.linkRequests().size, "must wait while no reply has arrived")

        val (_, fresh) = f.announce(f.peer, hops = 2, nextHop = freshHop)
        f.transport.inject(fresh)
        testScheduler.runCurrent()

        assertEquals(1, f.linkRequests().size, "must not sit out the rest of the wait")
        assertContentEquals(freshHop, f.linkRequests().single().transportId)
        finish(f)
    }

    @Test fun `a repeated announce still ends the wait`() = runTest {
        val f = Fixture(this, newIdentity())
        f.engine.attach(f.transport, ReticulumEngine.TransportKind.Tcp)
        val (hash, known) = f.announce(f.peer, hops = 2, nextHop = freshHop)
        f.transport.inject(known)
        testScheduler.runCurrent()

        async { f.engine.fetchNomadPage(hash, proofTimeoutMs = 60_000L, responseTimeoutMs = 60_000L) }
        testScheduler.advanceTimeBy(800L)
        testScheduler.runCurrent()
        assertEquals(0, f.linkRequests().size)

        // Same random_hash, so replay dedup drops it as a repeat.
        f.transport.inject(known)
        testScheduler.runCurrent()

        assertEquals(1, f.linkRequests().size, "a deduped reply is still a reply")
        finish(f)
    }

    @Test fun `with no reply the link request leaves at the cap`() = runTest {
        val f = Fixture(this, newIdentity())
        f.engine.attach(f.transport, ReticulumEngine.TransportKind.Tcp)
        val (hash, known) = f.announce(f.peer, hops = 2, nextHop = staleHop)
        f.transport.inject(known)
        testScheduler.runCurrent()

        async { f.engine.fetchNomadPage(hash, proofTimeoutMs = 60_000L, responseTimeoutMs = 60_000L) }
        testScheduler.advanceTimeBy(PATH_REPLY_WAIT_TCP_MS - 100L)
        testScheduler.runCurrent()
        assertEquals(0, f.linkRequests().size, "left before the cap")

        testScheduler.advanceTimeBy(200L)
        testScheduler.runCurrent()
        assertEquals(1, f.linkRequests().size, "must go out at the cap regardless")
        finish(f)
    }

    @Test fun `another node's announce does not end the wait`() = runTest {
        val f = Fixture(this, newIdentity())
        f.engine.attach(f.transport, ReticulumEngine.TransportKind.Tcp)
        val (hash, known) = f.announce(f.peer, hops = 2, nextHop = staleHop)
        f.transport.inject(known)
        testScheduler.runCurrent()

        async { f.engine.fetchNomadPage(hash, proofTimeoutMs = 60_000L, responseTimeoutMs = 60_000L) }
        testScheduler.advanceTimeBy(800L)
        testScheduler.runCurrent()

        val other = newIdentity()
        f.transport.inject(f.announce(other, hops = 2, nextHop = freshHop).second)
        testScheduler.runCurrent()

        assertTrue(f.linkRequests().isEmpty(), "an unrelated announce is not the reply")
        finish(f)
    }

    @Test fun `a failed fetch leaves no session behind`() = runTest {
        val f = Fixture(this, newIdentity())
        f.engine.attach(f.transport, ReticulumEngine.TransportKind.Tcp)
        val (hash, known) = f.announce(f.peer, hops = 2, nextHop = freshHop)
        f.transport.inject(known)
        testScheduler.runCurrent()

        val fetch = async { f.engine.fetchNomadPage(hash, proofTimeoutMs = 1_000L, responseTimeoutMs = 1_000L) }
        testScheduler.advanceTimeBy(PATH_REPLY_WAIT_TCP_MS + 2_000L)
        testScheduler.runCurrent()

        assertTrue(fetch.await().isFailure)
        assertEquals(0, f.engine.activeSessionCount())
        finish(f)
    }

    @Test fun `a failed file fetch leaves no session behind`() = runTest {
        val f = Fixture(this, newIdentity())
        f.engine.attach(f.transport, ReticulumEngine.TransportKind.Tcp)
        val (hash, known) = f.announce(f.peer, hops = 2, nextHop = freshHop)
        f.transport.inject(known)
        testScheduler.runCurrent()

        val fetch = async { f.engine.fetchNomadFile(hash, "/file/a", proofTimeoutMs = 1_000L, responseTimeoutMs = 1_000L) }
        testScheduler.advanceTimeBy(PATH_REPLY_WAIT_TCP_MS + 2_000L)
        testScheduler.runCurrent()

        assertTrue(fetch.await().isFailure)
        assertEquals(0, f.engine.activeSessionCount())
        finish(f)
    }

    private suspend fun TestScope.messageFixture(clockFollowsScheduler: Boolean = false): Pair<Fixture, String> {
        val f = Fixture(this, newIdentity(), clockFollowsScheduler)
        f.engine.attach(f.transport, ReticulumEngine.TransportKind.Tcp)
        val (hash, stale) = f.announce(f.peer, hops = 4, nextHop = staleHop)
        f.transport.inject(stale)
        testScheduler.runCurrent()
        return f to hash
    }

    @Test fun `a message link request waits for the path reply and uses it`() = runTest {
        val (f, hash) = messageFixture()

        async { f.engine.sendMessage(hash, "hello") }
        testScheduler.advanceTimeBy(800L)
        testScheduler.runCurrent()
        assertEquals(0, f.linkRequests().size, "must wait while no reply has arrived")

        f.transport.inject(f.announce(f.peer, hops = 2, nextHop = freshHop).second)
        testScheduler.runCurrent()

        assertEquals(1, f.linkRequests().size)
        assertContentEquals(freshHop, f.linkRequests().single().transportId)
        finish(f)
    }

    @Test fun `each message link retry uses the newest route`() = runTest {
        val (f, hash) = messageFixture()

        async { f.engine.sendMessage(hash, "hello") }
        // An LXMF send waits LXMRouter.PATH_REQUEST_WAIT for the path
        // (SPEC §7.1); no jitter on TCP, where one MTU takes 0.4 ms.
        testScheduler.advanceTimeBy((LxmfRetrySchedule.PATH_REQUEST_WAIT_S * 1000).toLong() + 100L)
        testScheduler.runCurrent()
        assertContentEquals(staleHop, f.linkRequests().single().transportId)

        // Learned while the first attempt is still waiting for its proof.
        f.transport.inject(f.announce(f.peer, hops = 2, nextHop = freshHop).second)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(5L * 60_000L)
        testScheduler.runCurrent()

        assertTrue(f.linkRequests().size >= 2, "expected a retry")
        assertContentEquals(freshHop, f.linkRequests()[1].transportId)
        finish(f)
    }

    @Test fun `the opportunistic fallback uses the newest route`() = runTest {
        val (f, hash) = messageFixture()

        async { f.engine.sendMessage(hash, "hello") }
        // Run the link attempts out, then learn a route just before the
        // fallback packs its packet.
        var guard = 0
        while (f.linkRequests().size < (LxmfRetrySchedule.MAX_DELIVERY_ATTEMPTS - 1) && guard++ < 2_000) {
            testScheduler.advanceTimeBy(1_000L)
            testScheduler.runCurrent()
        }
        assertEquals((LxmfRetrySchedule.MAX_DELIVERY_ATTEMPTS - 1), f.linkRequests().size)
        f.transport.inject(f.announce(f.peer, hops = 2, nextHop = freshHop).second)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(3L * 60_000L)
        testScheduler.runCurrent()

        val data = f.transport.sent.mapNotNull { parsePacket(it) }
            .filter { it.packetType == PACKET_DATA && it.destHash.toHex() == hash }
        assertTrue(data.isNotEmpty(), "expected the opportunistic send")
        assertContentEquals(freshHop, data.first().transportId)
        finish(f)
    }

    @Test fun `opportunistic retries follow the LXMF schedule`() = runTest {
        // SPEC §7.1 / flows/lxmf-outbound-retry.md OPPORTUNISTIC, fast
        // path (TCP, rtt ≈ 6 s, limit 5, wait 10 s, no jitter): send,
        // send, rediscover (path?, wait up to 7 s), send, send, send,
        // then FAILED one wait after the last send. Six actions, five
        // sends, one path request.
        val (f, hash) = messageFixture(clockFollowsScheduler = true)
        val msgId = async { f.engine.sendMessage(hash, "hello") }
        fun dataSent() = f.transport.sent.mapNotNull { parsePacket(it) }
            .count { it.packetType == PACKET_DATA && it.destHash.toHex() == hash }

        var guard = 0
        while (dataSent() == 0 && guard++ < 2_000) {
            testScheduler.advanceTimeBy(500L); testScheduler.runCurrent()
        }
        assertEquals(1, dataSent())
        val t0 = testScheduler.currentTime
        val pathRequestsAtT0 = f.pathRequests().size
        val sendTimes = mutableListOf(0L)
        while (testScheduler.currentTime - t0 < 120_000L) {
            testScheduler.advanceTimeBy(100L); testScheduler.runCurrent()
            if (dataSent() > sendTimes.size) sendTimes += testScheduler.currentTime - t0
        }
        // ±100 ms sampling.
        val expected = listOf(0L, 10_000L, 27_000L, 37_000L, 47_000L)
        assertEquals(expected.size, sendTimes.size, "sends at $sendTimes")
        expected.zip(sendTimes).forEach { (e, a) -> assertTrue(a in e..e + 100L, "sends at $sendTimes") }
        assertEquals(pathRequestsAtT0 + 1, f.pathRequests().size, "one rediscovery path request")
        assertEquals("failed", f.msgRepo.getById(msgId.await())?.state)
        finish(f)
    }

    @Test fun `LXMF path requests are debounced per destination`() = runTest {
        // LXMRouter.request_path: TCP-only, so the window is
        // max(PATH_REQUEST_WAIT, medium_path_timeout) = 7 s. Two sends a
        // second apart ask for the path once.
        val (f, hash) = messageFixture(clockFollowsScheduler = true)
        async { f.engine.sendMessage(hash, "one") }
        testScheduler.advanceTimeBy(1_000L); testScheduler.runCurrent()
        async { f.engine.sendMessage(hash, "two") }
        testScheduler.advanceTimeBy(1_000L); testScheduler.runCurrent()
        assertEquals(1, f.pathRequests().size)
        finish(f)
    }

    /** One signed announce that can be relayed with different headers. */
    private suspend fun Fixture.replayable(): Pair<String, (Int, ByteArray) -> ByteArray> {
        val (destHash, payload, hasRatchet) = buildAnnounce(
            identity = peer, crypto = TestVectors.crypto,
            ratchetPub = peer.ratchetPubKey, nowSeconds = 1_700_000_000L,
        )
        return destHash.toHex() to { hops, nextHop ->
            buildPacket(
                headerType = HEADER_2, transportType = TRANSPORT_TRANSPORT,
                contextFlag = if (hasRatchet) 1 else 0,
                destType = DEST_SINGLE, packetType = PACKET_ANNOUNCE, hops = hops,
                destHash = destHash, transportId = nextHop, payload = payload,
            )
        }
    }

    private suspend fun TestScope.routeAfterReattach(firstHub: String?, secondHub: String?): ByteArray? {
        val f = Fixture(this, newIdentity())
        val first = RecordingTransport(firstHub)
        f.engine.attach(first, ReticulumEngine.TransportKind.Tcp)
        val (hash, relay) = f.replayable()
        first.inject(relay(2, staleHop))
        testScheduler.runCurrent()
        assertContentEquals(staleHop, f.destRepo.get(hash)!!.nextHop)

        val second = RecordingTransport(secondHub)
        f.engine.attach(second, ReticulumEngine.TransportKind.Tcp)
        testScheduler.runCurrent()
        // Same signed announce, more hops: what the next hub relays back.
        second.inject(relay(4, freshHop))
        testScheduler.runCurrent()

        val route = f.destRepo.get(hash)!!.nextHop
        second.disconnect()
        f.engine.detach()
        coroutineContext.cancelChildren()
        testScheduler.advanceUntilIdle()
        return route
    }

    @Test fun `moving to another hub accepts the new hub's repeat of an announce`() = runTest {
        assertContentEquals(freshHop, routeAfterReattach("a.example:1", "b.example:1"))
    }

    @Test fun `reconnecting to the same hub keeps replay protection`() = runTest {
        assertContentEquals(staleHop, routeAfterReattach("a.example:1", "A.example:1"))
    }

    @Test fun `a transport with no hub name never counts as moving`() = runTest {
        assertContentEquals(staleHop, routeAfterReattach(NO_HUB, NO_HUB))
    }

    /** Learn a route through [firstNode], switch the BLE RNode to
     *  [secondNode], then fetch with no path reply arriving: returns the
     *  transport_id the link request was addressed to (null = HEADER_1). */
    private suspend fun TestScope.linkRequestAfterRNodeSwitch(firstNode: String, secondNode: String): ByteArray? {
        val f = Fixture(this, newIdentity(), clockFollowsScheduler = true)
        val first = RecordingTransport(firstNode)
        f.engine.attach(first, ReticulumEngine.TransportKind.Ble)
        val (hash, relayed) = f.announce(f.peer, hops = 3, nextHop = staleHop)
        first.inject(relayed)
        testScheduler.runCurrent()
        assertContentEquals(staleHop, f.destRepo.get(hash)!!.nextHop)
        testScheduler.advanceTimeBy(60_000L)

        val second = RecordingTransport(secondNode)
        f.engine.attach(second, ReticulumEngine.TransportKind.Ble)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(1_000L)

        async { f.engine.fetchNomadPage(hash, proofTimeoutMs = 60_000L, responseTimeoutMs = 60_000L) }
        testScheduler.advanceTimeBy(PATH_SETTLE_RF_MS + 1_000L)
        testScheduler.runCurrent()
        val lr = second.sent.mapNotNull { parsePacket(it) }.single { it.packetType == PACKET_LINKREQ }

        second.disconnect()
        f.engine.detach()
        coroutineContext.cancelChildren()
        testScheduler.advanceUntilIdle()
        return lr.transportId
    }

    @Test fun `switching to another RNode forgets next hops learned through the old one`() = runTest {
        assertEquals(null, linkRequestAfterRNodeSwitch("ble:AA:AA:AA:AA:AA:AA", "ble:BB:BB:BB:BB:BB:BB"))
    }

    @Test fun `reconnecting the same RNode keeps its next hops`() = runTest {
        assertContentEquals(staleHop, linkRequestAfterRNodeSwitch("ble:AA:AA:AA:AA:AA:AA", "ble:aa:aa:aa:aa:aa:aa"))
    }

    @Test fun `RF keeps the longer cap`() {
        assertEquals(PATH_SETTLE_RF_MS, pathReplyWaitMsFor(anyRfAttached = true))
        assertEquals(PATH_REPLY_WAIT_TCP_MS, pathReplyWaitMsFor(anyRfAttached = false))
    }
}

/** Channel-backed so injected packets are delivered under runTest. */
private val NO_HUB: String? = null

private class RecordingTransport(override val endpoint: String? = null) : Transport {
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
