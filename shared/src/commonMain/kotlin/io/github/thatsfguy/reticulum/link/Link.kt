package io.github.thatsfguy.reticulum.link

import io.github.thatsfguy.reticulum.announce.concatBytes
import io.github.thatsfguy.reticulum.codec.MessagePack
import io.github.thatsfguy.reticulum.crypto.CryptoProvider
import io.github.thatsfguy.reticulum.crypto.x25519SharedSecretChecked
import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.protocol.HEADER_1
import io.github.thatsfguy.reticulum.protocol.Packet
import io.github.thatsfguy.reticulum.protocol.SIGLENGTH
import io.github.thatsfguy.reticulum.protocol.TRUNCATED_HASHLENGTH
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reticulum Link: an encrypted bidirectional channel between two
 * destinations. Port of reference/js-reference/link.js.
 *
 * Layout reference:
 *   LINKREQUEST payload = peer_x25519_pub(32) + peer_ed25519_pub(32) + signalling(3)
 *   LRPROOF payload     = signature(64) + responder_x25519_pub(32) + signalling(3)
 *   signed_data         = link_id + responder_x25519_pub + responder_long_term_sig_pub + signalling
 *
 * Both sides derive the session key:
 *   shared = X25519(our_ephemeral_priv, their_ephemeral_pub)
 *   key64  = HKDF(shared, salt=link_id, info=empty, len=64)
 *   first 32 bytes = HMAC signing key, last 32 = AES-256 encryption key
 */
const val ECPUBSIZE        = 64    // 32 X25519 + 32 Ed25519
const val LINK_MTU_SIZE    = 3
const val LINK_KEYSIZE     = 64
const val LINK_DEFAULT_MTU = 500
const val MODE_AES256_CBC  = 0x01

/** Upstream `Link.LINK_STAMP_TIMEOUT` (RNS 1.6.2), SPEC §6.1.1. */
internal const val LINK_STAMP_TIMEOUT_MS = 15_000L

/** Encode a 3-byte signalling field carrying mtu (low 21 bits) + mode (top 3 bits). */
fun encodeSignalling(mtu: Int, mode: Int): ByteArray {
    val v = (mtu and 0x1FFFFF) or ((mode and 0x07) shl 21)
    return byteArrayOf(((v ushr 16) and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
}

data class Signalling(val mtu: Int, val mode: Int)

fun decodeSignalling(bytes: ByteArray): Signalling {
    require(bytes.size >= 3) { "signalling field needs 3 bytes, got ${bytes.size}" }
    val v = ((bytes[0].toInt() and 0xFF) shl 16) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
             (bytes[2].toInt() and 0xFF)
    return Signalling(mtu = v and 0x1FFFFF, mode = (v ushr 21) and 0x07)
}

/**
 * Compute the link_id for a LINKREQUEST packet.
 *
 *   hashable_part = (flags & 0x0F) || raw[2:]            (HEADER_1)
 *   hashable_part = (flags & 0x0F) || raw[18:]           (HEADER_2)
 *   if payload.size > ECPUBSIZE:
 *       hashable_part = hashable_part[:-(payload.size - ECPUBSIZE)]
 *   link_id = SHA-256(hashable)[0..16]
 */
suspend fun computeLinkId(packet: Packet, crypto: CryptoProvider): ByteArray {
    val flagsLow = packet.flags and 0x0F
    val skipBytes = if (packet.headerType == HEADER_1) 2 else 2 + TRUNCATED_HASHLENGTH
    val tail = packet.raw.copyOfRange(skipBytes, packet.raw.size)
    var hp = ByteArray(1 + tail.size)
    hp[0] = flagsLow.toByte()
    tail.copyInto(hp, 1)
    if (packet.payload.size > ECPUBSIZE) {
        val diff = packet.payload.size - ECPUBSIZE
        hp = hp.copyOfRange(0, hp.size - diff)
    }
    return crypto.sha256(hp).copyOfRange(0, 16)
}

/**
 * Compute the full SHA-256 packet hash used for receipts (PROOF packets).
 *
 *   hashable_part = (flags & 0x0F) || raw[2:]            (HEADER_1)
 *   hashable_part = (flags & 0x0F) || raw[18:]           (HEADER_2)
 *   return SHA-256(hashable)   // full 32 bytes, no signalling stripping
 */
suspend fun computePacketFullHash(packet: Packet, crypto: CryptoProvider): ByteArray {
    val flagsLow = packet.flags and 0x0F
    val skipBytes = if (packet.headerType == HEADER_1) 2 else 2 + TRUNCATED_HASHLENGTH
    val tail = packet.raw.copyOfRange(skipBytes, packet.raw.size)
    val hp = ByteArray(1 + tail.size)
    hp[0] = flagsLow.toByte()
    tail.copyInto(hp, 1)
    return crypto.sha256(hp)
}

enum class LinkState { PENDING, HANDSHAKE, ACTIVE, CLOSED }

/**
 * One Reticulum Link session. Holds session keys, ephemeral keypairs, and
 * derived state. Use [validateRequest] (responder) or [createInitiator]
 * (initiator) to construct.
 */
class Link(private val crypto: CryptoProvider) {
    var linkId: ByteArray? = null; internal set
    var isInitiator: Boolean = false; internal set
    var state: LinkState = LinkState.PENDING; internal set

    var ourX25519Priv: ByteArray? = null; internal set
    var ourX25519Pub: ByteArray? = null; internal set
    var ourSigPriv: ByteArray? = null; internal set
    var ourSigPub: ByteArray? = null; internal set

    var peerX25519Pub: ByteArray? = null; internal set
    var peerEd25519Pub: ByteArray? = null; internal set
    var peerLongTermSigPub: ByteArray? = null; internal set

    var derivedKey: ByteArray? = null; internal set
    var mtu: Int = LINK_DEFAULT_MTU; internal set
    var mode: Int = MODE_AES256_CBC; internal set
    var signallingBytes: ByteArray? = null; internal set
    var ownerDestHash: ByteArray? = null; internal set
    var cachedProofData: ByteArray? = null; internal set

    var createdAtMs: Long = 0; internal set
    var establishedAtMs: Long = 0; internal set
    var rttSeconds: Double = 0.0; internal set

    /** Estimated byte cost of the link establishment handshake (LRREQ
     *  + LRPROOF wire bytes including headers + IFAC overhead). Used
     *  to seed the EIFR bootstrap on the very first inbound Resource
     *  on this link — `eifr = establishment_cost × 8 / rtt`. Mirrors
     *  `RNS/Resource.py:555` `self.link.establishment_cost`.
     *
     *  Default 200 bytes covers a typical no-signalling LRREQ (~85 B)
     *  + LRPROOF (~115 B). Updated by [io.github.thatsfguy.reticulum.engine.LinkSession]
     *  on handshake completion when more accurate per-link values are
     *  available. */
    var establishmentCostBytes: Long = 200L; internal set

    /** Last completed Resource's Expected Inflight Rate (bits/sec)
     *  on this link — inherited by the NEXT inbound Resource as its
     *  EIFR bootstrap (`previous_eifr` in upstream
     *  `RNS/Resource.py:217`). Null until the first Resource finishes;
     *  after that the bitrate estimate carries forward across
     *  Resources without each one having to re-bootstrap from the
     *  conservative establishment-cost figure. */
    var lastResourceEifrBps: Double? = null; internal set

    /** Last completed Resource's final window size, inherited by the
     *  NEXT inbound Resource as its starting window (`previous_window`
     *  in upstream `RNS/Resource.py:216-219`). Avoids the second
     *  Resource on a known-fast link having to re-grow from 4. */
    var lastResourceWindow: Int? = null; internal set

    private val tokenCrypto = TokenCrypto(crypto)

    suspend fun encrypt(plaintext: ByteArray): ByteArray =
        tokenCrypto.encryptWithDerivedKey(plaintext, requireNotNull(derivedKey) { "Link not established" })

    suspend fun decrypt(ciphertext: ByteArray): ByteArray =
        tokenCrypto.decryptWithDerivedKey(ciphertext, requireNotNull(derivedKey) { "Link not established" })

    /**
     * Build a LINKIDENTIFY packet payload (Token-encrypted, ready to wrap
     * in a CTX_LINKIDENTIFY DATA packet to link_id).
     *
     * Plaintext layout, matching upstream `RNS.Link.identify()`
     * (`proof_data = identity.get_public_key() + signature`):
     *
     *   public_key(64) || ed25519_signature(64)            # 128 bytes
     *
     * The signature signs `link_id || public_key` — link_id is part of
     * the SIGNED data only, never the wire payload (the responder
     * already knows the link_id locally). Upstream RNS's receiver
     * hard-rejects any plaintext that is not exactly 128 bytes, so the
     * link_id MUST NOT be prepended to the payload.
     *
     * Used by the propagation client and any other "tell the responder
     * who I am" flow on an active initiator link.
     */
    suspend fun buildIdentifyPayload(identity: Identity): ByteArray {
        check(state == LinkState.ACTIVE) { "identify on non-active link (state=$state)" }
        val pub64 = identity.publicKey ?: error("identity public key not available")
        require(pub64.size == 64) { "identity.publicKey must be 64 bytes (X25519||Ed25519), got ${pub64.size}" }
        val signedData = concatBytes(listOf(linkId!!, pub64))
        val signature = identity.sign(signedData)
        val plaintext = concatBytes(listOf(pub64, signature))
        return encrypt(plaintext)
    }

    /**
     * Initiator: validate an inbound LRPROOF and complete the handshake.
     *
     * The proof's signature is checked against the long-term Ed25519 pub
     * supplied at [createInitiator] (learned from the peer's announce).
     * On success, derives the session key and returns the LRRTT bytes the
     * caller should transmit (Token-encrypted msgpack of the RTT).
     */
    suspend fun validateProof(proofPayload: ByteArray, nowMs: Long): LrProofResult {
        check(isInitiator) { "validateProof called on responder link" }
        check(state == LinkState.PENDING) { "Link state is $state, expected PENDING" }
        val hasSignalling = proofPayload.size == SIGLENGTH + 32 + LINK_MTU_SIZE
        val noSignalling  = proofPayload.size == SIGLENGTH + 32
        if (!hasSignalling && !noSignalling) {
            return LrProofResult.Failure("LRPROOF payload size ${proofPayload.size} not 96 or 99")
        }

        val signature  = proofPayload.copyOfRange(0, SIGLENGTH)
        val peerXPub   = proofPayload.copyOfRange(SIGLENGTH, SIGLENGTH + 32)
        val signalling = if (hasSignalling)
            proofPayload.copyOfRange(SIGLENGTH + 32, SIGLENGTH + 32 + LINK_MTU_SIZE)
        else null

        // SPEC §6.2 / §6.6: signed_data conditionally includes signalling
        // based on its PRESENCE IN THE LRPROOF BODY (not whether the
        // initiator cached one in the LRREQ). Quoting the spec:
        //   "the signalling bytes (when present) MUST be included in
        //    signed_data exactly where shown above; an implementation
        //    that signs without them on a peer that emits them — or
        //    vice versa — fails signature validation and the link
        //    never establishes."
        // Confirmed against fwdsvc's BuildLRProof (link.go:336-346):
        // it appends signalling to signed_data iff sig != nil, mirroring
        // the wire body. Verifying with cached LRREQ signalling on a
        // 96-byte legacy LRPROOF — which we used to do unconditionally —
        // breaks every link handshake against a fwdsvc/legacy peer.
        val parts = mutableListOf(
            requireNotNull(linkId) { "linkId not set; call setLinkIdFromPacket first" },
            peerXPub,
            requireNotNull(peerLongTermSigPub) { "peerLongTermSigPub missing" },
        )
        if (signalling != null) parts += signalling
        val signedData = concatBytes(parts)
        if (!crypto.ed25519Verify(signature, signedData, peerLongTermSigPub!!)) {
            return LrProofResult.Failure("LRPROOF signature verification failed")
        }

        peerX25519Pub = peerXPub
        // Responder echoed signalling → adopt confirmed mtu/mode.
        // No signalling → keep the LRREQ's defaults (mode unchanged,
        // mtu stays at LINK_DEFAULT_MTU). signallingBytes is left at
        // its LRREQ value so any future signature path that needs it
        // (e.g. cached for diagnostics) still has the originally-proposed
        // bytes.
        if (signalling != null) {
            signallingBytes = signalling
            val sigDecoded = decodeSignalling(signalling)
            if (sigDecoded.mode != mode) {
                return LrProofResult.Failure("LRPROOF mode 0x${sigDecoded.mode.toString(16)} mismatch")
            }
            if (sigDecoded.mtu > 0) mtu = sigDecoded.mtu
        }

        val shared = crypto.x25519SharedSecretChecked(ourX25519Priv!!, peerXPub)
        derivedKey = crypto.hkdfDerive(shared, linkId!!, ByteArray(0), LINK_KEYSIZE)
        state = LinkState.ACTIVE
        establishedAtMs = nowMs
        rttSeconds = (establishedAtMs - createdAtMs) / 1000.0

        val rttMsgpack = MessagePack.encode(rttSeconds)
        val rttCipher = tokenCrypto.encryptWithDerivedKey(rttMsgpack, derivedKey!!)
        return LrProofResult.Success(rttData = rttCipher, rtt = rttSeconds)
    }

    /** Tell the initiator link what its link_id is, computed from the packed LINKREQUEST. */
    suspend fun setLinkIdFromPacket(packet: Packet) {
        linkId = computeLinkId(packet, crypto)
    }

    sealed class LrProofResult {
        data class Success(val rttData: ByteArray, val rtt: Double) : LrProofResult()
        data class Failure(val reason: String) : LrProofResult()
    }

    companion object {
        /**
         * SPEC §6.1.1: is the LINKREQUEST's initiator X25519 key a stamped
         * key at [cost]? Material is `dest_hash || initiator_Ed25519_pub`,
         * the stamp is the X25519 pub (`RNS/Link.py:194-198`). Cost 0 means
         * every key passes, which is how upstream accepts an unstamped
         * request to a destination that requires nothing.
         */
        fun requestStampValid(destHash: ByteArray, payload: ByteArray, cost: Double): Boolean {
            if (payload.size < ECPUBSIZE) return false
            val peerXPub = payload.copyOfRange(0, 32)
            val peerEdPub = payload.copyOfRange(32, ECPUBSIZE)
            return io.github.thatsfguy.reticulum.crypto.Stamps.isStampedKey(
                material = destHash + peerEdPub, x25519Pub = peerXPub, cost = cost,
            )
        }

        /**
         * Responder: validate an incoming LINKREQUEST and produce an LRPROOF payload.
         *
         * @param requiredLinkCost SPEC §6.1.1 cost the initiator's X25519 key
         *   must meet: the link cost we announce in our §4.7 trailer. RNS
         *   1.6.2 enforces this by default (`LR_STAMPS_ENFORCED = True`) and
         *   refuses a request that misses it with no LRPROOF. Required on
         *   purpose so a new call site has to decide.
         * @param maxMtu the largest MTU the transport the request arrived on
         *   can carry. A larger MTU in the request's signalling is clamped
         *   to it before we echo it in the LRPROOF, as upstream does for
         *   link requests to local destinations (`RNS/Transport.py:2939-2966`).
         *   Without the clamp a peer could negotiate an MTU our framer
         *   drops, stalling every big Resource part. Must be at least 500.
         * @return The new link (state=HANDSHAKE) and the LRPROOF payload to wrap in
         *   a PACKET_PROOF with context=CTX_LRPROOF addressed to the link_id.
         * @throws IllegalArgumentException on a malformed request, an
         *   unsupported mode, or a key that misses [requiredLinkCost].
         */
        suspend fun validateRequest(
            packet: Packet,
            ourIdentity: Identity,
            crypto: CryptoProvider,
            requiredLinkCost: Double,
            maxMtu: Int,
        ): Pair<Link, ByteArray> {
            require(maxMtu >= LINK_DEFAULT_MTU) { "maxMtu $maxMtu below the base MTU $LINK_DEFAULT_MTU" }
            val data = packet.payload
            require(data.size == ECPUBSIZE || data.size == ECPUBSIZE + LINK_MTU_SIZE) {
                "Invalid LINKREQUEST payload size ${data.size}"
            }
            // Before any key generation or signing: a refused request costs
            // one SHA-256.
            require(requestStampValid(packet.destHash, data, requiredLinkCost)) {
                "link request stamp misses cost $requiredLinkCost"
            }

            val peerXPub = data.copyOfRange(0, 32)
            val peerEdPub = data.copyOfRange(32, 64)

            var mtu = LINK_DEFAULT_MTU
            var mode = MODE_AES256_CBC
            if (data.size == ECPUBSIZE + LINK_MTU_SIZE) {
                val sig = decodeSignalling(data.copyOfRange(ECPUBSIZE, ECPUBSIZE + LINK_MTU_SIZE))
                // 0 falls back to the base MTU (`mtu_from_lr_packet(packet)
                // or RNS.Reticulum.MTU`). The clamp only lowers, like
                // upstream's `if nh_mtu < path_mtu`.
                if (sig.mtu > 0) mtu = minOf(sig.mtu, maxMtu)
                mode = sig.mode
            }
            require(mode == MODE_AES256_CBC) { "Unsupported link mode 0x${mode.toString(16)}" }

            val link = Link(crypto)
            link.linkId = computeLinkId(packet, crypto)
            link.ourX25519Priv = crypto.generateX25519PrivateKey()
            link.ourX25519Pub  = crypto.x25519PublicKey(link.ourX25519Priv!!)
            link.ourSigPriv    = ourIdentity.sigPrivKey
            link.ourSigPub     = ourIdentity.sigPubKey
            link.peerX25519Pub  = peerXPub
            link.peerEd25519Pub = peerEdPub
            link.mtu = mtu
            link.mode = mode
            link.ownerDestHash = packet.destHash

            val shared = crypto.x25519SharedSecretChecked(link.ourX25519Priv!!, peerXPub)
            link.derivedKey = crypto.hkdfDerive(shared, link.linkId!!, ByteArray(0), LINK_KEYSIZE)
            link.state = LinkState.HANDSHAKE

            link.signallingBytes = encodeSignalling(mtu, mode)
            val signedData = concatBytes(listOf(
                link.linkId!!,
                link.ourX25519Pub!!,
                link.ourSigPub!!,
                link.signallingBytes!!,
            ))
            val signature = ourIdentity.sign(signedData)
            val proofData = concatBytes(listOf(signature, link.ourX25519Pub!!, link.signallingBytes!!))
            link.cachedProofData = proofData

            return link to proofData
        }

        /**
         * Initiator: build a LINKREQUEST aimed at a known peer.
         *
         * @param peerLongTermSigPub responder's 32-byte Ed25519 pub from its announce.
         * @param peerDestHash responder's destination hash (16 bytes).
         * @param linkCost SPEC §6.1.1 link-request stamp cost: the cost the
         *   responder announced in its §4.7 trailer, else `Stamps.LR_COST`
         *   (12.5). An RNS 1.6.2 responder silently ignores a LINKREQUEST
         *   whose X25519 key misses its cost. Required on purpose: a default
         *   would let a new call site send unstamped requests unnoticed.
         *   Generation is bounded by the caller (upstream: 15 s).
         * @return The new link (state=PENDING; linkId not yet known) and the
         *   LINKREQUEST payload bytes. Caller wraps these in a PACKET_LINKREQ
         *   addressed to peerDestHash, then immediately calls [setLinkIdFromPacket].
         */
        suspend fun createInitiator(
            peerLongTermSigPub: ByteArray,
            peerDestHash: ByteArray,
            crypto: CryptoProvider,
            nowMs: Long,
            linkCost: Double,
            dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
        ): Pair<Link, ByteArray> {
            val link = Link(crypto)
            link.isInitiator = true
            link.peerLongTermSigPub = peerLongTermSigPub
            link.ownerDestHash = peerDestHash
            link.createdAtMs = nowMs

            // Ed25519 first: it fixes the stamp material. Then draw X25519
            // keys until one is a stamped key (RNS/Link.py:367-372).
            link.ourSigPriv    = crypto.generateEd25519PrivateKey()
            link.ourSigPub     = crypto.ed25519PublicKey(link.ourSigPriv!!)
            // Upstream gives up after LINK_STAMP_TIMEOUT = 15 s, closes the
            // link with STAMP_FAILURE and sends nothing. Throw a plain
            // exception, not a TimeoutCancellationException, so callers
            // see an ordinary failure rather than a cancellation.
            // On [dispatcher]: the key search is ~ms to ~1 s of CPU and must
            // stay off the UI thread. Tests pass their virtual-time dispatcher.
            val (xPriv, xPub) = withContext(dispatcher) { withTimeoutOrNull(LINK_STAMP_TIMEOUT_MS) {
                io.github.thatsfguy.reticulum.crypto.Stamps.generateStampedX25519(
                    material = peerDestHash + link.ourSigPub!!,
                    cost = linkCost,
                    crypto = crypto,
                    dispatcher = dispatcher,
                )
            } } ?: throw IllegalStateException(
                "link request stamp (cost $linkCost) not found within ${LINK_STAMP_TIMEOUT_MS / 1000} s"
            )
            link.ourX25519Priv = xPriv
            link.ourX25519Pub  = xPub

            link.signallingBytes = encodeSignalling(link.mtu, link.mode)
            val requestData = concatBytes(listOf(
                link.ourX25519Pub!!,
                link.ourSigPub!!,
                link.signallingBytes!!,
            ))
            return link to requestData
        }
    }
}
