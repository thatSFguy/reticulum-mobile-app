package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.InMemoryDestRepo
import io.github.thatsfguy.reticulum.InMemoryIdentityRepo
import io.github.thatsfguy.reticulum.InMemoryMsgRepo
import io.github.thatsfguy.reticulum.TestVectors
import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.crypto.computeDestinationHash
import io.github.thatsfguy.reticulum.lxmf.packMessage
import io.github.thatsfguy.reticulum.protocol.CTX_NONE
import io.github.thatsfguy.reticulum.protocol.DEST_SINGLE
import io.github.thatsfguy.reticulum.protocol.HEADER_1
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.store.StoredDestination
import io.github.thatsfguy.reticulum.transport.IncomingPacket
import io.github.thatsfguy.reticulum.transport.Transport
import io.github.thatsfguy.reticulum.transport.TransportState
import io.github.thatsfguy.reticulum.transport.toHex
import kotlinx.coroutines.cancelChildren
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Issue #70: an ALN node reports the LoRa hops a packet took inside its
 * mesh (KISS 0xE1). The count must reach the stored message as
 * meshHops, and must NOT leak into hopCount, which is Reticulum's own
 * count and drives routing.
 */
class MeshHopsTest {

    @Test fun `mesh hops from the radio are stored with the message, apart from the Reticulum hop count`() = runTest {
        val crypto = TestVectors.crypto
        val rig = newRig()
        val us = rig.engine.ensureIdentity()
        val ourDest = computeDestinationHash(crypto, "lxmf.delivery", us.hash!!)
        val sender = Identity(crypto).also { it.generate() }
        val senderDest = computeDestinationHash(crypto, "lxmf.delivery", sender.hash!!)
        rig.repos.dest.upsertFromAnnounce(storedFor(sender, senderDest, "Across the mesh"))
        rig.engine.attach(rig.transport, ReticulumEngine.TransportKind.Ble)

        rig.transport.inject(IncomingPacket(
            buildOpportunisticLxmf(crypto, sender, senderDest, us, ourDest, content = "via two relays"),
            rssi = -63, snr = 7.25, meshHops = 3,
        ))
        rig.transport.inject(IncomingPacket(
            buildOpportunisticLxmf(crypto, sender, senderDest, us, ourDest, content = "from a stock RNode"),
            rssi = -80,
        ))
        testScheduler.runCurrent()

        val saved = rig.repos.msg.getAll().filter { it.direction == "incoming" }.associateBy { it.content }
        val viaMesh = assertNotNull(saved["via two relays"])
        assertEquals(3, viaMesh.meshHops)
        assertEquals(0, viaMesh.hopCount, "mesh hops must not be added to Reticulum's hop count")
        assertEquals(-63, viaMesh.rssi)
        val stock = assertNotNull(saved["from a stock RNode"])
        assertNull(stock.meshHops, "no 0xE1 frame means no mesh hop count")

        drain(rig)
    }

    // ---- harness (mirrors OpportunisticArrivedViaDestTest) --------------

    private data class Rig(
        val engine: ReticulumEngine,
        val repos: TestRepos,
        val transport: MeshHopsInjectTransport,
    )

    private data class TestRepos(
        val identity: InMemoryIdentityRepo,
        val dest: InMemoryDestRepo,
        val msg: InMemoryMsgRepo,
    )

    private fun TestScope.newRig(): Rig {
        val repos = TestRepos(InMemoryIdentityRepo(), InMemoryDestRepo(), InMemoryMsgRepo())
        val engine = ReticulumEngine(
            crypto = TestVectors.crypto,
            identityRepo = repos.identity,
            destinationRepo = repos.dest,
            messageRepo = repos.msg,
            scope = this,
            nowMs = { 1_700_000_000_000L },
            displayNameProvider = { "Test Receiver" },
        )
        return Rig(engine, repos, MeshHopsInjectTransport())
    }

    private suspend fun TestScope.drain(rig: Rig) {
        rig.transport.disconnect()
        rig.engine.detach()
        coroutineContext.cancelChildren()
        testScheduler.advanceUntilIdle()
    }

    private fun storedFor(id: Identity, dest: ByteArray, displayName: String) =
        StoredDestination(
            hash = dest.toHex(),
            identityHash = id.hash!!.toHex(),
            publicKey = id.publicKey,
            destHash = dest,
            nameHash = ByteArray(0),
            ratchetPub = id.ratchetPubKey,
            displayName = displayName,
            appName = "lxmf.delivery",
            appLabel = null,
            telemetry = null,
            lat = null, lon = null,
            appDataHex = "",
            lastSeen = 0,
            rssi = null,
            favorite = false,
            source = "test",
            hopCount = 1,
        )

    private suspend fun buildOpportunisticLxmf(
        crypto: io.github.thatsfguy.reticulum.crypto.CryptoProvider,
        sourceIdentity: Identity,
        sourceHash: ByteArray,
        recipient: Identity,
        recipientDest: ByteArray,
        content: String,
        fields: Map<Any?, Any?> = emptyMap(),
    ): ByteArray {
        val lxmfPlain = packMessage(
            sourceIdentity = sourceIdentity,
            destHash = recipientDest,
            sourceHash = sourceHash,
            title = "",
            content = content,
            timestampSeconds = 1_700_000_000.0,
            fields = fields,
            crypto = crypto,
        )
        val encrypted = TokenCrypto(crypto).encrypt(
            lxmfPlain,
            recipient.ratchetPubKey!!,
            recipient.hash!!,
        )
        return buildPacket(
            headerType = HEADER_1,
            destType = DEST_SINGLE,
            packetType = PACKET_DATA,
            destHash = recipientDest,
            context = CTX_NONE,
            payload = encrypted,
        )
    }
}

/** Channel-backed injectable transport — see the twin in
 *  OpportunisticArrivedViaDestTest for why Channel + receiveAsFlow is
 *  mandatory under runTest's structured-concurrency check. */
private class MeshHopsInjectTransport : Transport {
    private val _state = MutableStateFlow(TransportState.Connected)
    override val state: StateFlow<TransportState> = _state
    private val _incoming = Channel<IncomingPacket>(64)
    override val incoming: Flow<IncomingPacket> = _incoming.receiveAsFlow()
    override suspend fun connect() { _state.value = TransportState.Connected }
    override suspend fun disconnect() {
        _state.value = TransportState.Disconnected
        _incoming.close()
    }
    override suspend fun send(packet: ByteArray) = Unit
    suspend fun inject(packet: IncomingPacket) { _incoming.send(packet) }
}
