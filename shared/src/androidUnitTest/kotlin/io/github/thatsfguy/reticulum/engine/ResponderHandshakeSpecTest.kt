package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.TestVectors
import io.github.thatsfguy.reticulum.codec.MessagePack
import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.link.LINK_DEFAULT_MTU
import io.github.thatsfguy.reticulum.link.Link
import io.github.thatsfguy.reticulum.link.LinkState
import io.github.thatsfguy.reticulum.protocol.CTX_LRRTT
import io.github.thatsfguy.reticulum.protocol.CTX_NONE
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ADV
import io.github.thatsfguy.reticulum.protocol.DEST_LINK
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.PACKET_PROOF
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.protocol.parsePacket
import io.github.thatsfguy.reticulum.transport.hexToBytes
import io.github.thatsfguy.reticulum.transport.toHex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Responder side of the link handshake against the spec repo's
 * `test-vectors/links.json` (`alice_to_bob_aes256cbc`, RNS 1.6.2) and
 * `identities.json` (`bob`). Upstream generated these bytes, so a mistake
 * we make on both ends of a self-round-trip cannot hide here.
 *
 *  - SPEC §6.1.1: the request's key is a stamped key, enforced at our cost.
 *  - SPEC §6.6.3: the echoed MTU is clamped to what our transport carries.
 *  - SPEC §6.4.2: only a valid LRRTT moves the link to ACTIVE.
 */
class ResponderHandshakeSpecTest {

    private val crypto = TestVectors.crypto

    // links.json alice_to_bob_aes256cbc
    private val linkRequestRaw = ("02008c670c64308e0325ea0fd7c72787449d00" +
        "7b4e909bbe7ffe44c465a220037d608ee35897d31ef972f07f74892cb0f73f13" +
        "a09aa5f47a6759802ff955f8dc2d2a14a5c99d23be97f864127ff9383455a4f0" +
        "2001f4").hexToBytes()
    private val linkIdHex = "7ee5fe3e4952c9ac4519b537f6278474"
    private val derivedKey = ("d4c8238d23a1810c3dbe4caec15253d5a86d7fe6afa8dfa76f915579723fd88c" +
        "bcd2ab3a0cd96f5b6ffd8abec8307f05cd791dc9c4fca900f706b0313a51ab65").hexToBytes()
    private val lrrttRaw = ("0c007ee5fe3e4952c9ac4519b537f6278474fe" +
        "44444444444444444444444444444444" +
        "08eed3f995972368190afe8851fcc6850767824d5c8980840a16d4e5c873a597" +
        "7669bb9c488d68ecf0da3ff6111cf630").hexToBytes()

    // identities.json bob
    private val bobX25519Priv = "0f453e75d564532f2fa671aea79e9a714e4564e1ff833d1df19986fe8a36aa21".hexToBytes()
    private val bobEd25519Priv = "9a6acdad966af7d006cfd393ca8278c608978bcaefa5b5f24db867179f83a863".hexToBytes()
    private val bobEd25519Pub = "274e3172cbb18bdb14ccc1178fd66a8a811be97690d30985c75649a2b07dc76a".hexToBytes()

    private suspend fun bob() = Identity(crypto).also {
        it.loadFromPrivateKeys(encPriv = bobX25519Priv, sigPriv = bobEd25519Priv)
    }

    /** The vector's request with its 3 signalling bytes replaced. */
    private fun requestWithSignalling(signallingHex: String) =
        parsePacket(linkRequestRaw.copyOfRange(0, linkRequestRaw.size - 3) + signallingHex.hexToBytes())!!

    /** Checks the LRPROOF body the way the initiator does (§6.2) and returns its signalling. */
    private suspend fun verifiedProofSignalling(link: Link, proof: ByteArray): String {
        assertEquals(99, proof.size)
        val signedData = link.linkId!! + proof.copyOfRange(64, 96) + bobEd25519Pub + proof.copyOfRange(96, 99)
        assertTrue(crypto.ed25519Verify(proof.copyOfRange(0, 64), signedData, bobEd25519Pub),
            "LRPROOF must sign the signalling it carries")
        return proof.copyOfRange(96, 99).toHex()
    }

    // ---- §6.1.1 link-request stamps ----------------------------------------

    @Test fun `vector request key has the stamp value links_json records`() {
        // links.json: "its link-request stamp value is 0.2265625" = 58/256.
        // Pins the material order dest_hash then Ed25519 pub, and the X25519
        // pub as the stamp: any other arrangement lands on another value.
        val pkt = parsePacket(linkRequestRaw)!!
        assertTrue(Link.requestStampValid(pkt.destHash, pkt.payload, 0.2265625))
        assertFalse(Link.requestStampValid(pkt.destHash, pkt.payload, 59.0 / 256))
        assertTrue(Link.requestStampValid(pkt.destHash, pkt.payload, 0.0))
    }

    @Test fun `request missing our announced link cost is refused`() = runTest {
        // The vector notes an RNS 1.6.2 responder refuses this request.
        val pkt = parsePacket(linkRequestRaw)!!
        assertFailsWith<IllegalArgumentException> {
            Link.validateRequest(pkt, bob(), crypto,
                requiredLinkCost = io.github.thatsfguy.reticulum.crypto.Stamps.LXMF_DELIVERY_LINK_COST,
                maxMtu = LINK_DEFAULT_MTU)
        }
    }

    @Test fun `request meeting the cost is accepted with the vector link_id and 500 signalling`() = runTest {
        val pkt = parsePacket(linkRequestRaw)!!
        val (link, proof) = Link.validateRequest(pkt, bob(), crypto,
            requiredLinkCost = 0.2265625, maxMtu = LINK_DEFAULT_MTU)
        assertEquals(linkIdHex, link.linkId!!.toHex())
        assertEquals(LinkState.HANDSHAKE, link.state)
        assertEquals("2001f4", verifiedProofSignalling(link, proof))
    }

    // ---- §6.6.3 MTU clamp ---------------------------------------------------

    @Test fun `oversized requested MTU is clamped to the transport ceiling in the signed proof`() = runTest {
        // 0x240000 = mode 1, mtu 262144 (upstream TCP HW_MTU).
        val pkt = requestWithSignalling("240000")
        val (link, proof) = Link.validateRequest(pkt, bob(), crypto,
            requiredLinkCost = 0.0, maxMtu = LINK_DEFAULT_MTU)
        assertEquals(LINK_DEFAULT_MTU, link.mtu)
        assertEquals("2001f4", verifiedProofSignalling(link, proof))
        // link_id ignores signalling (§6.3), so the clamp does not move it
        assertEquals(linkIdHex, link.linkId!!.toHex())
    }

    @Test fun `clamp uses a larger ceiling when the transport has one`() = runTest {
        val (link, proof) = Link.validateRequest(requestWithSignalling("240000"), bob(), crypto,
            requiredLinkCost = 0.0, maxMtu = 8192)
        assertEquals(8192, link.mtu)
        assertEquals("202000", verifiedProofSignalling(link, proof))
    }

    @Test fun `requested MTU under the ceiling is echoed unchanged`() = runTest {
        // 0x20012c = mode 1, mtu 300. The clamp only lowers.
        val (link, proof) = Link.validateRequest(requestWithSignalling("20012c"), bob(), crypto,
            requiredLinkCost = 0.0, maxMtu = LINK_DEFAULT_MTU)
        assertEquals(300, link.mtu)
        assertEquals("20012c", verifiedProofSignalling(link, proof))
    }

    @Test fun `zero MTU in signalling falls back to 500`() = runTest {
        val (_, proof) = Link.validateRequest(requestWithSignalling("200000"), bob(), crypto,
            requiredLinkCost = 0.0, maxMtu = LINK_DEFAULT_MTU)
        assertEquals("2001f4", proof.copyOfRange(96, 99).toHex())
    }

    // ---- §6.4.2 LRRTT -------------------------------------------------------

    private class Rig(val session: ResponderLinkSession, val link: Link, val sent: MutableList<ByteArray>) {
        var closedReason: String? = null
    }

    private fun handshakeRig(): Rig {
        val link = Link(crypto)
        link.linkId = linkIdHex.hexToBytes()
        link.derivedKey = derivedKey
        link.state = LinkState.HANDSHAKE
        val identity = Identity(crypto)
        kotlinx.coroutines.runBlocking { identity.loadFromPrivateKeys(bobX25519Priv, bobEd25519Priv) }
        val sent = mutableListOf<ByteArray>()
        lateinit var rig: Rig
        val session = ResponderLinkSession(
            link = link,
            identity = identity,
            crypto = crypto,
            sender = { sent += it },
            nowMs = { 1_700_000_000_000L },
            onLxmfReceived = { _, _, _, _, _, _ -> },
            onClose = { _, reason -> rig.closedReason = reason },
        )
        rig = Rig(session, link, sent)
        return rig
    }

    private suspend fun linkPacket(context: Int, plaintext: ByteArray) = parsePacket(buildPacket(
        destType = DEST_LINK, packetType = PACKET_DATA, destHash = linkIdHex.hexToBytes(),
        context = context, payload = TokenCrypto(crypto).encryptWithDerivedKey(plaintext, derivedKey),
    ))!!

    @Test fun `upstream LRRTT activates the link and carries its RTT`() = runTest {
        val rig = handshakeRig()
        rig.session.handlePacket(parsePacket(lrrttRaw)!!)
        assertEquals(LinkState.ACTIVE, rig.link.state)
        assertTrue(rig.session.isEstablished)
        // msgpack float64 0.05; our own measurement here is 0
        assertEquals(0.05, rig.link.rttSeconds)
        assertNull(rig.closedReason)
    }

    @Test fun `link DATA before LRRTT is still delivered and proved but does not activate`() = runTest {
        val rig = handshakeRig()
        rig.session.handlePacket(linkPacket(CTX_NONE, "not lxmf".encodeToByteArray()))
        assertEquals(LinkState.HANDSHAKE, rig.link.state)
        val proof = parsePacket(rig.sent.single())!!
        assertEquals(PACKET_PROOF, proof.packetType)
    }

    @Test fun `RESOURCE_ADV before LRRTT does not activate`() = runTest {
        val rig = handshakeRig()
        rig.session.handlePacket(linkPacket(CTX_RESOURCE_ADV, ByteArray(40) { 1 }))
        assertEquals(LinkState.HANDSHAKE, rig.link.state)
    }

    @Test fun `LRRTT that fails to decrypt is ignored`() = runTest {
        val rig = handshakeRig()
        val forged = lrrttRaw.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        rig.session.handlePacket(parsePacket(forged)!!)
        assertEquals(LinkState.HANDSHAKE, rig.link.state)
        assertNull(rig.closedReason)
    }

    @Test fun `LRRTT that decrypts to a non-number closes the link`() = runTest {
        val rig = handshakeRig()
        rig.session.handlePacket(linkPacket(CTX_LRRTT, MessagePack.encode("rtt")))
        assertEquals(LinkState.HANDSHAKE, rig.link.state)
        assertNotNull(rig.closedReason)
    }

    @Test fun `integer LRRTT is accepted`() = runTest {
        val rig = handshakeRig()
        rig.session.handlePacket(linkPacket(CTX_LRRTT, MessagePack.encode(2L)))
        assertEquals(LinkState.ACTIVE, rig.link.state)
        assertEquals(2.0, rig.link.rttSeconds)
    }

    @Test fun `vector LRRTT body is msgpack float64 of 0_05`() = runTest {
        // Pins our decode of the body against the vector's plaintext.
        val body = lrrttRaw.copyOfRange(19, lrrttRaw.size)
        val plain = TokenCrypto(crypto).decryptWithDerivedKey(body, derivedKey)
        assertContentEquals("cb3fa999999999999a".hexToBytes(), plain)
    }
}
