package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.codec.MessagePack
import io.github.thatsfguy.reticulum.crypto.CryptoProvider
import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.link.Link
import io.github.thatsfguy.reticulum.link.LinkState
import io.github.thatsfguy.reticulum.lxmf.SignatureVariant
import io.github.thatsfguy.reticulum.lxmf.unpackLinkMessage
import io.github.thatsfguy.reticulum.lxmf.verifyMessageSignature
import io.github.thatsfguy.reticulum.protocol.CTX_KEEPALIVE
import io.github.thatsfguy.reticulum.protocol.CTX_LINKCLOSE
import io.github.thatsfguy.reticulum.protocol.CTX_LINKIDENTIFY
import io.github.thatsfguy.reticulum.protocol.CTX_LRRTT
import io.github.thatsfguy.reticulum.protocol.CTX_NONE
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ADV
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_HMU
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ICL
import io.github.thatsfguy.reticulum.crypto.computeDestinationHash
import io.github.thatsfguy.reticulum.protocol.KEYSIZE
import io.github.thatsfguy.reticulum.protocol.SIGLENGTH
import io.github.thatsfguy.reticulum.protocol.TRUNCATED_HASHLENGTH
import io.github.thatsfguy.reticulum.protocol.DEST_LINK
import io.github.thatsfguy.reticulum.protocol.HEADER_1
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.PACKET_PROOF
import io.github.thatsfguy.reticulum.protocol.Packet
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.link.computePacketFullHash
import io.github.thatsfguy.reticulum.transport.toHex
// Multiplatform @Volatile (since Kotlin 1.9). `kotlin.jvm.Volatile`
// is JVM-only and breaks the Native compile; this one is a no-op on
// JS but writes through to the JMM volatile on JVM and to the
// Kotlin/Native memory model's atomic field on iOS.
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope


/** Silence after which an inbound session is dropped: upstream's
 *  KEEPALIVE_MAX (360s) × STALE_FACTOR (2), SPEC §6.7.1. A live peer
 *  sends a keepalive well inside this. */
const val RESPONDER_STALE_MS: Long = 720_000L

/** Inbound sessions held at once. Far above what a phone sees from real
 *  peers, and small enough to bound what a request flood can allocate. */
const val MAX_RESPONDER_SESSIONS: Int = 32

/**
 * Responder-side driver for a Reticulum Link that someone else opened to
 * us. Created in [ReticulumEngine.handleIncoming] when an inbound
 * PACKET_LINKREQ addressed to our destination passes [Link.validateRequest].
 *
 * Responsibilities:
 *  - Decrypt incoming DATA packets on the link with the pre-derived
 *    session key and parse them as link-delivered LXMF.
 *  - Hand each decrypted message to [onLxmfReceived] so the engine can
 *    persist it via the same path as opportunistic messages (notification
 *    fires from there).
 *  - Emit a per-packet PROOF receipt for every CONTEXT_NONE DATA packet
 *    immediately on decrypt success — without this, peers' delivery
 *    receipt timeouts fire and the same message is retransmitted on a
 *    fresh link every ~15 seconds (CLAUDE.md gotcha #6).
 *  - Echo KEEPALIVE pings (initiator: 0xFF → responder: 0xFE), drop the
 *    session on LINKCLOSE.
 *
 * The proof wire format follows the explicit form documented in
 * `reference/PROTOCOL_NOTES.md` §13:
 *   packet_hash = SHA256(hashable_part)            # full 32 bytes
 *   signature   = ed25519_sign(longTermSig, hash)  # 64 bytes
 *   proof_data  = packet_hash || signature         # 96 bytes
 * sent as a PACKET_PROOF with flags 0x0F
 * (HEADER_1 | DEST_LINK | PACKET_PROOF), context 0x00, dest = link_id.
 *
 * The MVP only handles single-packet messages on the link; multi-packet
 * Resource flows (large LXMF, NomadNet form posts, propagation round 2)
 * still need separate scaffolding.
 */
class ResponderLinkSession internal constructor(
    val link: Link,
    private val identity: Identity,
    private val crypto: CryptoProvider,
    private val sender: suspend (ByteArray) -> Unit,
    private val nowMs: () -> Long,
    private val onLxmfReceived: suspend (
        plaintextLxmf: ByteArray,
        senderDestHashHex: String,
        rssi: Int?,
        meshHops: Int?,
        hopCount: Int?,
        linkPeerDestHashHex: String?,
    ) -> Unit,
    private val onClose: suspend (linkIdHex: String, reason: String) -> Unit,
    private val logger: (String) -> Unit = {},
    /** Optional inbound Resource transfer-progress sink for the UX
     *  (receiving-image indicator). `peerDestHashHex` is the LINKIDENTIFY-
     *  verified peer at emission time — null when the peer never
     *  identified, in which case the transfer can't be attributed to a
     *  conversation until the assembled LXMF lands. Percent/bytes
     *  semantics per [LinkResourceReceiver]'s `onProgress`. */
    private val onInboundResourceProgress: (
        (peerDestHashHex: String?, percent: Int, bytesReceived: Long, totalBytes: Long) -> Unit
    )? = null,
) : LinkPump {
    private val tokenCrypto = TokenCrypto(crypto)

    /** Inbound-Resource state machine. Added 2026-05-10 — the previous
     *  `else -> ignore` catch-all silently dropped every CTX_RESOURCE_ADV
     *  / CTX_RESOURCE that arrived on a peer-initiated link, which broke
     *  the standard LXMF reply pattern: an LXMF server (Sideband, fwdsvc,
     *  others) often replies to a request by opening a NEW outbound link
     *  to the client and Resource-transferring the reply over it. From
     *  the mobile app's perspective that reply lands on a responder-side
     *  link as a Resource, so without this wiring those replies were
     *  invisible.
     *
     *  When the resource is fully reassembled, [onAssembled] unpacks
     *  the plaintext as a link-delivered LXMF body and routes through
     *  [onLxmfReceived] — same path single-packet CTX_NONE DATA uses,
     *  so propagation into the inbox + notification fires identically. */
    private val resourceReceiver: LinkResourceReceiver = LinkResourceReceiver(
        link = link,
        tokenCrypto = tokenCrypto,
        crypto = crypto,
        sender = sender,
        logger = logger,
        nowMs = nowMs,
        // Responder side doesn't currently exercise file responses
        // (those are server→client; we're a client) but the callback
        // signature now includes metadata + requestId for parity with
        // the initiator's LinkResourceReceiver. Both are unused on
        // this path — inbound responder Resources are LXMF bodies.
        onAssembled = { plain, _, _ ->
            // Diagnostic prefix dump so we can tell from a tester's
            // log exactly what shape the assembled bytes have.
            // fwdsvc / Sideband Resource replies might be link-LXMF
            // (dest_hash(16) + source_hash(16) + sig + msgpack) or
            // LXMF DIRECT (source_hash(16) + sig + msgpack).
            // unpackLinkMessage only matches the former; if the
            // bytes are direct, that throws and the message gets
            // dropped silently. The prefix dump + dual-format
            // attempt below makes the failure visible and recovers
            // the direct-format case.
            val prefix = plain.take(32).joinToString("") {
                (it.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
            logger("Resource assembled ${plain.size}B; prefix=$prefix")

            // Try link-LXMF format first (matches CTX_NONE DATA on
            // responder-side links — same code path as inbound
            // single-packet LXMF that's already known to work).
            val linkMsg = runCatching { unpackLinkMessage(plain, crypto) }.getOrNull()
            if (linkMsg != null) {
                logger("Resource decoded as link-LXMF, sender=${linkMsg.sourceHash.toHex()}")
                onLxmfReceived(plain, linkMsg.sourceHash.toHex(), null, null, null, peerDestHashHex)
                return@LinkResourceReceiver
            }

            // Fall back to direct (opportunistic) LXMF — the format
            // most upstream servers use for replies. unpackMessage
            // verifies the recipient dest_hash matches ours; we
            // derive ours via computeDestinationHash on the bound
            // identity (lxmf.delivery + identity.hash[:16]).
            val ourDestHashBytes = identity.hash?.let {
                io.github.thatsfguy.reticulum.crypto.computeDestinationHash(
                    crypto, "lxmf.delivery", it,
                )
            }
            val directMsg = ourDestHashBytes?.let { ours ->
                runCatching {
                    io.github.thatsfguy.reticulum.lxmf.unpackMessage(plain, ours, crypto)
                }.getOrNull()
            }
            if (directMsg != null) {
                logger("Resource decoded as direct LXMF, sender=${directMsg.sourceHash.toHex()}")
                onLxmfReceived(plain, directMsg.sourceHash.toHex(), null, null, null, peerDestHashHex)
                return@LinkResourceReceiver
            }

            logger("Resource decode failed: neither link-LXMF nor direct LXMF — dropping ${plain.size}B")
        },
        onProgress = { pct, bytes, total ->
            onInboundResourceProgress?.invoke(peerDestHashHex, pct, bytes, total)
        },
    )

    /** When the session began, right after our LRPROOF went out: upstream's
     *  `request_time`, the start of the responder's RTT measurement. */
    private val requestTimeMs: Long = nowMs()

    /** True once a valid LRRTT has arrived (SPEC §6.4.2). */
    val isEstablished: Boolean get() = link.state == LinkState.ACTIVE

    /** Wall-clock millis of last activity — used by the engine to expire
     *  silent links past [RESPONDER_STALE_MS]. */
    @Volatile var lastActivityMs: Long = nowMs()
        private set

    /** Wire the §10 inbound-Resource retransmit watchdog onto the engine
     *  scope. Called by the engine right after this session is created —
     *  the responder side has no keepalive loop of its own, so without
     *  this a lost RESOURCE part/HMU on a peer-initiated link (the Fwd
     *  service / Sideband reply pattern) would stall the transfer forever. */
    fun attachResourceScope(scope: CoroutineScope) {
        resourceReceiver.attachScope(scope)
    }

    /** Initiator's long-term lxmf.delivery destination hash (16 B hex),
     *  set after a SPEC §6.6 LINKIDENTIFY (context 0xFB) passes Ed25519
     *  validation. Stays null on links from peers who never identify
     *  (upstream Python only sends LINKIDENTIFY when the app calls
     *  `link.identify(identity)`, typically before an ALLOW_LIST REQUEST
     *  or — for fwdsvc — right after the link reaches ACTIVE so the
     *  service knows which recipient queue to bind the link to).
     *
     *  We surface this through [onLxmfReceived]'s `linkPeerDestHashHex`
     *  parameter so the engine can tag inbound LXMFs with `arrivedViaDest`
     *  when the carrying link's peer differs from the LXMF's `source_hash`.
     *  That's the fwdsvc relay case: link from fwdsvc → us, LXMF body
     *  source = the original sender. Without this signal, react/reply
     *  routes direct to source_hash and bypasses fwdsvc fanout. */
    @Volatile var peerDestHashHex: String? = null
        private set

    override suspend fun handlePacket(pkt: Packet, rssi: Int?, meshHops: Int?) {
        lastActivityMs = nowMs()
        val ctx = pkt.context
        logger("rx ctx=0x${ctx.toString(16).padStart(2, '0')} payload=${pkt.payload.size}B")

        when (ctx) {
            CTX_NONE -> handleData(pkt, rssi, meshHops)
            CTX_KEEPALIVE -> handleKeepAlive(pkt)
            CTX_LINKCLOSE -> {
                // Per spec §6.7.3 the LINKCLOSE body is the link_id
                // Token-encrypted with the link's session key. Receivers
                // MUST decrypt and verify plaintext == link_id before
                // accepting the close — otherwise a stray packet (or a
                // peer who learned our link_id) can prematurely tear the
                // link down.
                val plain = runCatching {
                    tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
                }.onFailure { logger("LINKCLOSE decrypt failed: ${it.message}") }.getOrNull() ?: return
                if (!plain.contentEquals(link.linkId!!)) {
                    logger("LINKCLOSE body != link_id — ignoring (got ${plain.size}B)")
                    return
                }
                onClose(link.linkId!!.toHex(), "peer closed link")
            }
            CTX_LRRTT -> handleRtt(pkt)
            CTX_RESOURCE_ADV -> {
                // Accepted in HANDSHAKE too, without promoting the link
                // (SPEC §6.4.2: only a valid LRRTT does). Upstream's link
                // layer decrypts DATA in either state; it is LXMF's
                // ACCEPT_NONE default that drops an ADV before LRRTT. We
                // stay lenient so a lost LRRTT on LoRa costs no message.
                resourceReceiver.handleAdvertisement(pkt)
            }
            CTX_RESOURCE -> {
                resourceReceiver.handleChunk(pkt)
            }
            CTX_RESOURCE_HMU -> {
                resourceReceiver.handleHmu(pkt)
            }
            CTX_RESOURCE_ICL -> {
                // §10.9: the peer (initiator on this link) cancelled the
                // Resource it was sending us — abandon our half instead of
                // stalling to the retransmit-watchdog timeout. We never
                // send Resources on responder links, so inbound RCL stays
                // in the log-and-ignore catch-all below.
                resourceReceiver.handleCancel(pkt)
            }
            CTX_LINKIDENTIFY -> {
                // SPEC §6.6: initiator-side identify proof. Cache the
                // initiator's lxmf.delivery destHash on this session so
                // subsequent inbound LXMFs can be tagged with the
                // carrying link's peer (the engine uses that to route
                // reactions / replies back through a relay like fwdsvc
                // when the LXMF body's source_hash differs from the
                // link peer's destHash).
                handleLinkIdentify(pkt)
            }
            // CTX_REQUEST / CTX_RESPONSE on a peer-initiated link
            // remain out of scope (we don't yet do propagation /get
            // over a responder link). Other link contexts likewise.
            // Log + ignore so the link stays open for the contexts we
            // DO handle.
            else -> {
                logger("ignoring ctx 0x${ctx.toString(16).padStart(2, '0')} on responder link")
            }
        }
    }

    /**
     * SPEC §6.4.2 LRRTT, `RNS/Link.py:628-650` (`rtt_packet`). The only
     * thing that moves the responder from HANDSHAKE to ACTIVE. The body
     * must decrypt with the link keys and hold a msgpack number, the
     * initiator's RTT in seconds; RTT becomes max(ours, theirs).
     *
     * An undecryptable body is ignored, as upstream's `decrypt` returning
     * None is. A body that decrypts but is not a number tears the link
     * down, as upstream's exception path does.
     */
    private suspend fun handleRtt(pkt: Packet) {
        val plain = runCatching {
            tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
        }.onFailure { logger("LRRTT decrypt failed: ${it.message}") }.getOrNull() ?: return
        val reported = (runCatching { MessagePack.decode(plain) }.getOrNull() as? Number)?.toDouble()
        if (reported == null || reported.isNaN()) {
            logger("LRRTT body is not an RTT — closing link")
            onClose(link.linkId!!.toHex(), "malformed LRRTT")
            return
        }
        val measured = (nowMs() - requestTimeMs) / 1000.0
        link.rttSeconds = maxOf(measured, reported)
        if (link.state == LinkState.HANDSHAKE) {
            link.state = LinkState.ACTIVE
            link.establishedAtMs = nowMs()
            logger("link active (LRRTT, rtt=${link.rttSeconds}s)")
        }
    }

    private suspend fun handleData(pkt: Packet, rssi: Int?, meshHops: Int?) {
        // HANDSHAKE as well as ACTIVE: upstream's Link.receive decrypts and
        // proves CONTEXT_NONE DATA in either state. The link stays in
        // HANDSHAKE until a valid LRRTT (SPEC §6.4.2); accepting the data
        // anyway means a lost LRRTT does not lose the message.
        if (link.state != LinkState.HANDSHAKE && link.state != LinkState.ACTIVE) {
            logger("data on non-active link (state=${link.state}) — dropping")
            return
        }

        val plaintext = runCatching {
            tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
        }.onFailure { logger("decrypt failed: ${it.message}") }.getOrNull() ?: return

        // Send the packet receipt ASAP, before any potentially-failing
        // higher-layer parsing — what the proof attests to is "we received
        // and decrypted these bytes," not "we successfully unpacked LXMF."
        runCatching { sendPacketProof(pkt) }
            .onFailure { logger("packet proof send failed: ${it.message}") }

        // The LXMF link wire format prefixes our own dest_hash, then the
        // sender's, then signature, then msgpack payload. We pass the
        // whole plaintext through the dual-variant verifier.
        val msg = runCatching { unpackLinkMessage(plaintext, crypto) }
            .onFailure { logger("link LXMF unpack failed: ${it.message}") }
            .getOrNull() ?: return
        val senderHashHex = msg.sourceHash.toHex()

        onLxmfReceived(plaintext, senderHashHex, rssi, meshHops, pkt.hops, peerDestHashHex)
    }

    /**
     * SPEC §6.6 LINKIDENTIFY (context 0xFB). Wire shape, from
     * `RNS/Link.py:459-475` (sender) and `:1010-1026` (receiver):
     *
     *   ciphertext = Token-encrypt(plaintext, link.derivedKey)
     *   plaintext  = public_key(64) || signature(64)        # 128 B
     *   signature  = Ed25519_sign(sigPriv, link_id(16) || public_key(64))
     *
     * Validation steps mirror upstream:
     *  1) Decrypt with the established link's session key.
     *  2) Length must be exactly KEYSIZE + SIGLENGTH (64 + 64).
     *  3) Ed25519-verify the signature against `link_id || public_key`
     *     using the Ed25519 pub embedded in `public_key[32..64]`.
     *  4) On success, derive the peer's lxmf.delivery destHash and cache
     *     it on this session for downstream LXMF tagging.
     *
     * A bad LINKIDENTIFY is dropped silently (logged at info level) —
     * leaving `peerDestHashHex = null` means downstream reactions/replies
     * fall back to routing-by-source_hash, which is the legacy behavior.
     * A valid identify only proves who the peer is, so the engine trusts
     * it for routing only on messages whose signature verified.
     */
    private suspend fun handleLinkIdentify(pkt: Packet) {
        val plaintext = runCatching {
            tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
        }.onFailure { logger("LINKIDENTIFY decrypt failed: ${it.message}") }.getOrNull() ?: return

        if (plaintext.size != KEYSIZE + SIGLENGTH) {
            logger("LINKIDENTIFY wrong size: ${plaintext.size}B (need ${KEYSIZE + SIGLENGTH})")
            return
        }
        val publicKey = plaintext.copyOfRange(0, KEYSIZE)
        val signature = plaintext.copyOfRange(KEYSIZE, KEYSIZE + SIGLENGTH)
        val signedData = link.linkId!! + publicKey
        val sigPub = publicKey.copyOfRange(32, 64)
        if (!crypto.ed25519Verify(signature, signedData, sigPub)) {
            logger("LINKIDENTIFY signature invalid — dropping")
            return
        }

        val peerIdentityHash = crypto.truncatedHash(publicKey, TRUNCATED_HASHLENGTH)
        val peerDest = computeDestinationHash(crypto, "lxmf.delivery", peerIdentityHash)
        peerDestHashHex = peerDest.toHex()
        logger("✓ LINKIDENTIFY ok, peer=lxmf.delivery@${peerDestHashHex!!.take(8)}…")
    }

    private suspend fun handleKeepAlive(pkt: Packet) {
        // Per spec §6.7.1 the KEEPALIVE body is NOT Token-encrypted — it's
        // the single bare sentinel byte in the clear (RNS pack() puts
        // KEEPALIVE in its not-encrypted branch). Ping = 0xFF (initiator →
        // responder); we echo the pong = 0xFE, also bare. Token-encrypting
        // these (as we did pre-2026-06-24) makes upstream RNS peers ignore
        // them — they match on `data == bytes([0xFF])` — so they never pong
        // and the link goes stale. Masked mobile↔mobile because both ends
        // en/decrypted identically (RULE #1, live-found vs Sideband).
        val body = pkt.payload
        if (body.size != 1 || body[0] != 0xFF.toByte()) {
            logger("KEEPALIVE body != 0xFF (got ${body.size}B) — ignoring")
            return
        }
        val pong = buildPacket(
            headerType = HEADER_1,
            destType = DEST_LINK,
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = CTX_KEEPALIVE,
            payload = byteArrayOf(0xFE.toByte()),
        )
        sender(pong)
    }

    private suspend fun sendPacketProof(originalDataPacket: Packet) {
        val fullHash = computePacketFullHash(originalDataPacket, crypto)  // 32 bytes
        val signature = identity.sign(fullHash)                            // 64 bytes
        val proofData = ByteArray(fullHash.size + signature.size).also {
            fullHash.copyInto(it, 0)
            signature.copyInto(it, fullHash.size)
        }
        val proofPacket = buildPacket(
            headerType = HEADER_1,
            destType = DEST_LINK,
            packetType = PACKET_PROOF,
            destHash = link.linkId!!,
            context = CTX_NONE,
            payload = proofData,
        )
        sender(proofPacket)
    }

    /**
     * Verify a freshly-received link-delivered LXMF against a sender's
     * cached identity. Returns the matched [SignatureVariant] or null if
     * neither variant validates. Public so the engine can re-run
     * verification once an unknown sender's announce later arrives.
     */
    suspend fun tryVerify(plaintext: ByteArray, senderIdentity: Identity): SignatureVariant? {
        val msg = unpackLinkMessage(plaintext, crypto)
        return verifyMessageSignature(msg, senderIdentity, crypto)
    }
}
