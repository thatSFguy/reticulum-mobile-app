package io.github.thatsfguy.reticulum.crypto

import io.github.thatsfguy.reticulum.protocol.KEYSIZE
import io.github.thatsfguy.reticulum.protocol.NAME_HASH_LENGTH
import io.github.thatsfguy.reticulum.protocol.TRUNCATED_HASHLENGTH

/**
 * A Reticulum identity: an Ed25519 signing keypair + an X25519
 * encryption keypair, plus an optional ratchet X25519 keypair for
 * forward-secrecy-capable announces.
 *
 * Port of reference/js-reference/identity.js Identity class.
 *
 * The public key is the 64-byte concatenation: X25519_pub(32) || Ed25519_pub(32).
 * identity_hash = SHA-256(publicKey)[:16]
 *
 * TODO: Implement generate(), loadFromPrivateKeys(), exportPrivateKeys(),
 *       sign(), computeDestinationHash(), computeNameHash().
 *       Use [CryptoProvider] for all platform-specific operations.
 */
class Identity(private val crypto: CryptoProvider) {

    // X25519 encryption keypair
    var encPrivKey: ByteArray? = null
        private set
    var encPubKey: ByteArray? = null
        private set

    // Ed25519 signing keypair
    var sigPrivKey: ByteArray? = null
        private set
    var sigPubKey: ByteArray? = null
        private set

    // X25519 ratchet keypair. Rotated by [rotateRatchet] on a slow
    // cadence (gated by the engine's 30-min interval per upstream RNS
    // RATCHET_INTERVAL) so transit nodes that dedupe on
    // (destHash, ratchet) keep propagating our re-announces, without
    // racing peers' in-flight DATA encrypted to the prior ratchet.
    var ratchetPrivKey: ByteArray? = null
        private set
    var ratchetPubKey: ByteArray? = null
        private set

    // Ring of rotated-out ratchet private keys, NEWEST FIRST, excluding
    // the current [ratchetPrivKey]. Peers keep encrypting to whichever
    // ratchet pub they last saw from us until a fresh announce reaches
    // them, so we keep the recent ones to decrypt messages that were
    // in flight (or parked on a propagation node) across one or more
    // of our rotations. SPEC §7.4. Capped at [RATCHET_RING_SIZE];
    // persisted across restarts via StoredIdentity.ratchetRing.
    var ratchetRing: List<ByteArray> = emptyList()
        private set

    /** The most recently rotated-out ratchet privkey (head of
     *  [ratchetRing]), or null before the first rotation. */
    val previousRatchetPrivKey: ByteArray?
        get() = ratchetRing.firstOrNull()

    /** 64-byte public key: X25519_pub || Ed25519_pub */
    val publicKey: ByteArray
        get() = (encPubKey ?: ByteArray(32)) + (sigPubKey ?: ByteArray(32))

    /** 16-byte truncated SHA-256 of publicKey. Null until generated/loaded. */
    var hash: ByteArray? = null
        private set

    /**
     * Generate a fresh identity with random keypairs + ratchet.
     */
    suspend fun generate() {
        encPrivKey = crypto.generateX25519PrivateKey()
        encPubKey  = crypto.x25519PublicKey(encPrivKey!!)
        sigPrivKey = crypto.generateEd25519PrivateKey()
        sigPubKey  = crypto.ed25519PublicKey(sigPrivKey!!)
        ratchetPrivKey = crypto.generateX25519PrivateKey()
        ratchetPubKey  = crypto.x25519PublicKey(ratchetPrivKey!!)
        hash = crypto.truncatedHash(publicKey, TRUNCATED_HASHLENGTH)
    }

    /**
     * Load from previously exported private keys.
     * Derives public keys and identity hash from the private material.
     */
    suspend fun loadFromPrivateKeys(
        encPriv: ByteArray,
        sigPriv: ByteArray,
        ratchetPriv: ByteArray? = null,
        ratchetRing: List<ByteArray> = emptyList(),
    ) {
        encPrivKey = encPriv
        encPubKey  = crypto.x25519PublicKey(encPriv)
        sigPrivKey = sigPriv
        sigPubKey  = crypto.ed25519PublicKey(sigPriv)
        if (ratchetPriv != null) {
            ratchetPrivKey = ratchetPriv
            ratchetPubKey  = crypto.x25519PublicKey(ratchetPriv)
        }
        // Defensive: drop anything that isn't a 32-byte X25519 privkey
        // and enforce the cap even if a larger ring was persisted.
        this.ratchetRing = ratchetRing
            .filter { it.size == RATCHET_PRIV_KEY_LEN }
            .take(RATCHET_RING_SIZE)
        hash = crypto.truncatedHash(publicKey, TRUNCATED_HASHLENGTH)
    }

    /**
     * Load from a 64-byte public key (no private material). Used for
     * contacts whose identity we learn from announces.
     */
    suspend fun loadFromPublicKey(pubKey: ByteArray) {
        require(pubKey.size == KEYSIZE) { "Public key must be $KEYSIZE bytes" }
        encPubKey = pubKey.copyOfRange(0, 32)
        sigPubKey = pubKey.copyOfRange(32, 64)
        hash = crypto.truncatedHash(pubKey, TRUNCATED_HASHLENGTH)
    }

    /**
     * Generate a fresh ratchet keypair, replacing the current one. The
     * long-term encryption / signing keys and identity hash are NOT
     * touched, so destHash stays stable across rotations. The outgoing
     * ratchet privkey is pushed onto the head of [ratchetRing]; once the
     * ring holds [RATCHET_RING_SIZE] keys the oldest is evicted (upstream
     * `_clean_ratchets` truncation). Caller is responsible for
     * persisting the result via the identity repository (the engine does
     * this in sendAnnounce).
     */
    suspend fun rotateRatchet() {
        ratchetPrivKey?.let { outgoing ->
            ratchetRing = (listOf(outgoing) + ratchetRing).take(RATCHET_RING_SIZE)
        }
        ratchetPrivKey = crypto.generateX25519PrivateKey()
        ratchetPubKey  = crypto.x25519PublicKey(ratchetPrivKey!!)
    }

    /**
     * Private keys to try, in order, when Token-decrypting a packet
     * addressed to our destination (SPEC §3.2 / §7.4):
     *   1. current ratchet — what every peer that has seen our latest
     *      announce encrypts to, so the common case costs one ECDH;
     *   2. the ring, newest → oldest — the more recently we rotated a
     *      key out, the more likely a straggler still holds it;
     *   3. the long-term X25519 key — peers that never learned (or don't
     *      use) our ratchet.
     * Each candidate costs one X25519 + HKDF + HMAC until one matches,
     * so the worst case (long-term-key or undecryptable packet) is
     * RATCHET_RING_SIZE + 2 attempts — see [RATCHET_RING_SIZE].
     */
    fun decryptCandidates(): List<ByteArray> =
        listOfNotNull(ratchetPrivKey) + ratchetRing + listOfNotNull(encPrivKey)

    /** Ed25519 sign [data] with this identity's signing key. */
    fun sign(data: ByteArray): ByteArray {
        requireNotNull(sigPrivKey) { "No signing key loaded" }
        return crypto.ed25519Sign(data, sigPrivKey!!)
    }

    /** Ed25519 verify [signature] over [data] using this identity's public key. */
    fun verify(signature: ByteArray, data: ByteArray): Boolean {
        val pub = sigPubKey ?: return false
        return crypto.ed25519Verify(signature, data, pub)
    }

    /** Export private keys for persistence. */
    fun exportPrivateKeys(): Map<String, ByteArray> = buildMap {
        encPrivKey?.let { put("encPrivKey", it) }
        sigPrivKey?.let { put("sigPrivKey", it) }
        ratchetPrivKey?.let { put("ratchetPrivKey", it) }
    }

    companion object {
        /**
         * How many rotated-out ratchet privkeys we keep for inbound
         * decrypt (SPEC §7.4). Upstream keeps `RATCHET_COUNT = 512`, which
         * the spec calls generous and not an interop requirement.
         *
         * 144 = 72 h of back-to-back rotation at the 30-min
         * `RATCHET_INTERVAL` gate (SPEC §7.3.1) — the rate we actually
         * rotate at whenever we announce at least every 30 min, and
         * longer when announces are sparser. Rotation is announce-driven,
         * so time spent offline consumes no slots: a message parked on a
         * propagation node while we were away was encrypted to a ratchet
         * that is still near the head of the ring when we sync. Three
         * days of continuous rotation comfortably covers a peer that
         * missed our announces for a long while before sending.
         *
         * The cap also bounds decrypt cost: an undecryptable (or
         * long-term-key) packet costs RATCHET_RING_SIZE + 2 X25519
         * operations — 146, a few tens of ms on a phone — whereas 512
         * would let any junk packet addressed to us cost ~4x that.
         * Persisted size is 144 * 32 = 4.5 KiB, sealed as one blob.
         */
        const val RATCHET_RING_SIZE = 144

        /** Length of one X25519 ratchet private key. */
        const val RATCHET_PRIV_KEY_LEN = 32

        /** Serialize a ring (newest first) as the concatenation of its
         *  32-byte keys. A one-key ring is byte-identical to the single
         *  key the pre-ring `previousRatchetPrivKey` column held, which is
         *  what lets the schema migrations copy that column straight in. */
        fun packRatchetRing(ring: List<ByteArray>): ByteArray? {
            if (ring.isEmpty()) return null
            val out = ByteArray(ring.size * RATCHET_PRIV_KEY_LEN)
            ring.forEachIndexed { i, key ->
                require(key.size == RATCHET_PRIV_KEY_LEN) { "ratchet key must be 32 bytes" }
                key.copyInto(out, i * RATCHET_PRIV_KEY_LEN)
            }
            return out
        }

        /** Inverse of [packRatchetRing]. Lenient by design: a blob that
         *  isn't a whole number of keys yields an empty ring rather than
         *  an exception, because losing the ring only costs decrypt
         *  tolerance while failing identity load would cost the identity. */
        fun unpackRatchetRing(blob: ByteArray?): List<ByteArray> {
            if (blob == null || blob.isEmpty() || blob.size % RATCHET_PRIV_KEY_LEN != 0) {
                return emptyList()
            }
            return (0 until blob.size / RATCHET_PRIV_KEY_LEN)
                .map { i -> blob.copyOfRange(i * RATCHET_PRIV_KEY_LEN, (i + 1) * RATCHET_PRIV_KEY_LEN) }
                .take(RATCHET_RING_SIZE)
        }
    }
}

/**
 * Compute destination_hash = SHA-256(name_hash || identity_hash)[:16]
 *
 * IMPORTANT: name_hash = SHA-256(fullName)[:10] where fullName is e.g.
 * "lxmf.delivery". The identity's hex hash is NOT part of the input.
 * See CLAUDE.md "Key bugs" §1.
 */
suspend fun computeDestinationHash(
    crypto: CryptoProvider,
    fullName: String,
    identityHash: ByteArray,
): ByteArray {
    val nameHash = computeNameHash(crypto, fullName)
    val material = nameHash + identityHash
    return crypto.truncatedHash(material, TRUNCATED_HASHLENGTH)
}

/** Compute name_hash = SHA-256(fullName.toByteArray(UTF-8))[:10] */
suspend fun computeNameHash(crypto: CryptoProvider, fullName: String): ByteArray {
    return crypto.truncatedHash(fullName.encodeToByteArray(), NAME_HASH_LENGTH)
}
