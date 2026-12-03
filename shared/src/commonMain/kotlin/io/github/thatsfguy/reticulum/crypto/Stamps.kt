package io.github.thatsfguy.reticulum.crypto

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.floor

/**
 * RNS 1.6 proof-of-work stamps: the fractional-cost target and a fast
 * search. SPEC §5.7.2 (fixed-point target), §4.7 (announce stamps),
 * §7.1 (path-request stamps), §6.1.1 (link-request stamped keys).
 * Upstream: `RNS/Stamps.py` at rns 1.6.2.
 *
 * A stamp for `material` at cost `c` is any byte string `s` with
 *
 *     int.from_bytes(SHA-256(material || s), "big") <= target(c)
 *
 * where `target` is the fixed-point target of [targetFromFp]. For a whole
 * cost the target is exactly `1 << (256 - c)`, so integer-cost stamps are
 * bit-compatible with the old leading-zero rule. Fractional costs
 * (23.5, 15.8, 12.5, 3.25) need upstream's mantissa table, which is
 * copied below verbatim. Do NOT replace it with floating-point `2^x`:
 * a target that is one unit off accepts or rejects stamps that upstream
 * treats the other way (SPEC §5.7.2).
 *
 * The message-stamp code in `lxmf/LxmfStamp.kt` predates this and still
 * uses integer costs; LXMF costs are announced rounded up, so that stays
 * correct for generation.
 */
object Stamps {
    const val COST_FP_BITS = 8
    const val COST_FP = 1 shl COST_FP_BITS
    private const val MANTISSA_BITS = 33

    /** `RNS.Transport.STAMP_COST_CAP`. */
    const val STAMP_COST_CAP = 100

    /** `RNS.Identity.EXTPAYLOADMARKER` — the one byte msgpack never emits. */
    const val EXT_PAYLOAD_MARKER: Byte = 0xC1.toByte()

    /** `RNS.Identity.STAMPLENGTH`: announce and path-request stamps are 14 bytes. */
    const val STAMP_LENGTH = 14

    /** Announce trailer: marker(1) + flags(1) + stamp(14) + lr_cost(2). SPEC §4.7. */
    const val ANNOUNCE_EXT_LENGTH = 2 + STAMP_LENGTH + 2

    // ---- RNS/Transport.py:198-204 at rns 1.6.2 ----
    /** Cost an RNS 1.6.2 receiver requires on an announce by default. */
    const val DESTINATION_COST = 23.5
    /** Value upstream generates announce stamps to. */
    const val DESTINATION_VALUE = 25.0
    /** Cost an RNS 1.6.2 receiver requires on a path request, and the value upstream generates to. */
    const val PR_VALUE = 15.8
    /** Link-request cost when a destination announced none. */
    const val LR_COST = 12.5
    /** `RNS.Transport.LINK_COST_CAP`. */
    const val LINK_COST_CAP = 40.0

    /** `LXMRouter.DELIVERY_LINK_COST` (LXMF 1.3.2): what upstream LXMF announces on `lxmf.delivery`. */
    const val LXMF_DELIVERY_LINK_COST = 3.25

    /**
     * `TAB[f] = floor(2^33 * 2^(f/256))`, f = 0..255. Copied from
     * `RNS/Stamps.py` (rns 1.6.2), whose import-time digest
     * `TAB_DIGEST = 55ba3ce1...4f48` the unit test re-checks.
     */
    internal val TAB = longArrayOf(
        0x200000000L, 0x201635f4bL, 0x202c7b53fL, 0x2042d0287L, 0x2059347ceL, 0x206fa85c2L,
        0x20862bd0dL, 0x209cbee5eL, 0x20b361a62L, 0x20ca141c7L, 0x20e0d653bL, 0x20f7a856eL,
        0x210e8a30eL, 0x21257beccL, 0x213c7d958L, 0x21538f363L, 0x216ab0d9fL, 0x2181e28bcL,
        0x21992456eL, 0x21b076467L, 0x21c7d865aL, 0x21df4abfbL, 0x21f6cd5ffL, 0x220e6051aL,
        0x222603a02L, 0x223db756bL, 0x22557b80dL, 0x226d5029eL, 0x2285355d5L, 0x229d2b269L,
        0x22b531914L, 0x22cd48a8eL, 0x22e57078fL, 0x22fda90d2L, 0x2315f2711L, 0x232e4cb06L,
        0x2346b7d6dL, 0x235f33f02L, 0x2377c1080L, 0x23905f2a5L, 0x23a90e62dL, 0x23c1cebd6L,
        0x23daa045fL, 0x23f383087L, 0x240c7710cL, 0x24257c6afL, 0x243e9322fL, 0x2457bb44fL,
        0x2470f4dceL, 0x248a3ff70L, 0x24a39c9f6L, 0x24bd0ae23L, 0x24d68acbcL, 0x24f01c683L,
        0x2509bfc3eL, 0x252374eb2L, 0x253d3bea3L, 0x255714cdaL, 0x2570ffa1bL, 0x258afc72eL,
        0x25a50b4dcL, 0x25bf2c3ecL, 0x25d95f527L, 0x25f3a4957L, 0x260dfc146L, 0x262865dbdL,
        0x2642e1f89L, 0x265d70775L, 0x26781164cL, 0x2692c4cdcL, 0x26ad8abf2L, 0x26c86345bL,
        0x26e34e6e7L, 0x26fe4c463L, 0x27195cda0L, 0x27348036eL, 0x274fb669cL, 0x276aff7fdL,
        0x27865b862L, 0x27a1ca89dL, 0x27bd4c982L, 0x27d8e1be3L, 0x27f48a095L, 0x28104586cL,
        0x282c1443eL, 0x2847f64e1L, 0x2863ebb2aL, 0x287ff47f0L, 0x289c10c0cL, 0x28b840854L,
        0x28d483da3L, 0x28f0dacd1L, 0x290d456b8L, 0x2929c3c32L, 0x294655e1aL, 0x2962fbd4dL,
        0x297fb5aa6L, 0x299c83702L, 0x29b96533fL, 0x29d65b03bL, 0x29f364ed3L, 0x2a1082fe8L,
        0x2a2db5459L, 0x2a4afbd07L, 0x2a6856ad3L, 0x2a85c5e9eL, 0x2aa34994bL, 0x2ac0e1bbdL,
        0x2ade8e6d6L, 0x2afc4fb7cL, 0x2b1a25a92L, 0x2b38104ffL, 0x2b560fba9L, 0x2b7423f75L,
        0x2b924d14bL, 0x2bb08b213L, 0x2bcede2b5L, 0x2bed4641bL, 0x2c0bc372eL, 0x2c2a55cd9L,
        0x2c48fd607L, 0x2c67ba3a3L, 0x2c868c699L, 0x2ca573fd7L, 0x2cc47104aL, 0x2ce3838e1L,
        0x2d02aba89L, 0x2d21e9633L, 0x2d413cccfL, 0x2d60a5f4eL, 0x2d8024ea1L, 0x2d9fb9bbaL,
        0x2dbf6478cL, 0x2ddf2530bL, 0x2dfefbf2aL, 0x2e1ee8cdeL, 0x2e3eebd1dL, 0x2e5f050ddL,
        0x2e7f34914L, 0x2e9f7a6baL, 0x2ebfd6ac8L, 0x2ee049635L, 0x2f00d29fbL, 0x2f2172715L,
        0x2f4228e7dL, 0x2f62f612eL, 0x2f83da026L, 0x2fa4d4c5fL, 0x2fc5e66d9L, 0x2fe70f092L,
        0x30084ea87L, 0x3029a55baL, 0x304b13329L, 0x306c983d7L, 0x308e348c4L, 0x30afe82f3L,
        0x30d1b3368L, 0x30f395b26L, 0x31158fb31L, 0x3137a148fL, 0x3159ca845L, 0x317c0b75aL,
        0x319e642d6L, 0x31c0d4bc1L, 0x31e35d322L, 0x3205fda05L, 0x3228b6172L, 0x324b86a75L,
        0x326e6f619L, 0x32917056bL, 0x32b489979L, 0x32d7bb34eL, 0x32fb053fbL, 0x331e67c8fL,
        0x3341e2e19L, 0x3365769aaL, 0x338923054L, 0x33ace8329L, 0x33d0c633cL, 0x33f4bd1a0L,
        0x3418ccf6bL, 0x343cf5db1L, 0x346137d89L, 0x348593008L, 0x34aa07647L, 0x34ce9515eL,
        0x34f33c266L, 0x3517fca78L, 0x353cd6aafL, 0x3561ca426L, 0x3586d77faL, 0x35abfe747L,
        0x35d13f32bL, 0x35f699cc4L, 0x361c0e531L, 0x36419cd93L, 0x366745709L, 0x368d082b6L,
        0x36b2e51bcL, 0x36d8dc53eL, 0x36feede5fL, 0x372519e44L, 0x374b60614L, 0x3771c16f3L,
        0x37983d209L, 0x37bed387eL, 0x37e584b7aL, 0x380c50c28L, 0x383337bb0L, 0x385a39b3fL,
        0x388156bffL, 0x38a88ef1fL, 0x38cfe25caL, 0x38f751131L, 0x391edb280L, 0x394680aeaL,
        0x396e41b9dL, 0x39961e5cdL, 0x39be16aabL, 0x39e62ab6bL, 0x3a0e5a940L, 0x3a36a6561L,
        0x3a5f0e101L, 0x3a8791d59L, 0x3ab031b9fL, 0x3ad8edd0cL, 0x3b01c62d9L, 0x3b2abae3fL,
        0x3b53cc07bL, 0x3b7cf9ac7L, 0x3ba643e60L, 0x3bcfaac83L, 0x3bf92e66fL, 0x3c22ced63L,
        0x3c4c8c29eL, 0x3c7666762L, 0x3ca05dcf1L, 0x3cca7248cL, 0x3cf4a3f78L, 0x3d1ef2ef9L,
        0x3d495f454L, 0x3d73e90cfL, 0x3d9e905b1L, 0x3dc955443L, 0x3df437dccL, 0x3e1f38396L,
        0x3e4a566edL, 0x3e759291bL, 0x3ea0ecb6dL, 0x3ecc64f31L, 0x3ef7fb5b3L, 0x3f23b0044L,
        0x3f4f83033L, 0x3f7b746d2L, 0x3fa784571L, 0x3fd3b2d65L,
    )

    /** `cost_to_fp`: round to 1/256 steps, clamp to 0..cap. */
    fun costToFp(cost: Double): Int =
        floor(cost * COST_FP + 0.5).toInt().coerceIn(0, STAMP_COST_CAP * COST_FP)

    /**
     * `target_from_fp` as a 32-byte big-endian integer. Null means the
     * target is 2^256, which every digest meets (cost 0).
     */
    fun targetFromFp(fp: Int): ByteArray? {
        require(fp in 0..STAMP_COST_CAP * COST_FP) { "cost fp $fp out of range" }
        val rem = 256 * COST_FP - fp
        val i = rem / COST_FP
        val f = rem % COST_FP
        if (i >= 256) return null
        // (TAB[f] << i) >> 33. i >= 156 inside the cap, so no low bits drop.
        val shift = i - MANTISSA_BITS
        val out = ByteArray(32)
        val m = TAB[f]
        for (bit in 0 until 40) {
            if ((m ushr bit) and 1L == 0L) continue
            val pos = bit + shift
            out[31 - pos / 8] = (out[31 - pos / 8].toInt() or (1 shl (pos % 8))).toByte()
        }
        return out
    }

    fun targetFromCost(cost: Double): ByteArray? = targetFromFp(costToFp(cost))

    /** `int(digest) <= target`, both big-endian. */
    fun meetsTarget(digest: ByteArray, target: ByteArray?): Boolean {
        if (target == null) return true
        for (k in 0 until 32) {
            val d = digest[k].toInt() and 0xff
            val t = target[k].toInt() and 0xff
            if (d != t) return d < t
        }
        return true
    }

    /** `stamp_valid` over a non-expanded workblock (= `material` itself). */
    fun isValid(material: ByteArray, stamp: ByteArray, cost: Double): Boolean =
        meetsTarget(Sha256.hash(material + stamp), targetFromCost(cost))

    /**
     * Search for a [size]-byte stamp over the non-expanded workblock
     * [material] that meets [cost]. Runs [parallelism] workers on
     * [dispatcher] (keep it off the UI thread) and returns the first hit.
     * Cancellable.
     *
     * Expected work is about 2^cost hashes: 2^25 for an announce stamp
     * (computed once per identity and persisted), 2^15.8 for a path
     * request.
     */
    suspend fun generate(
        material: ByteArray,
        cost: Double,
        size: Int = STAMP_LENGTH,
        crypto: CryptoProvider,
        parallelism: Int = 4,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): ByteArray {
        require(size >= 8) { "stamp size $size too small for the counter" }
        val target = targetFromCost(cost)
        val mid = Sha256.midstate(material)
        return coroutineScope {
            val found = CompletableDeferred<ByteArray>()
            repeat(parallelism.coerceAtLeast(1)) {
                // Each worker starts from its own random candidate and
                // counts up in the last 8 bytes, so workers never overlap.
                val candidate = crypto.randomBytes(size)
                launch(dispatcher) {
                    val searcher = Sha256.Searcher(mid, size)
                    var n = 0
                    while (!found.isCompleted) {
                        if (meetsTarget(searcher.digest(candidate), target)) {
                            found.complete(candidate.copyOf())
                            break
                        }
                        // increment the trailing 8 bytes as a big-endian counter
                        var k = size - 1
                        while (k >= size - 8) {
                            val v = (candidate[k].toInt() and 0xff) + 1
                            candidate[k] = v.toByte()
                            if (v <= 0xff) break
                            k--
                        }
                        if (++n and 0xfff == 0 && !isActive) break
                    }
                }
            }
            val stamp = found.await()
            coroutineContext.cancelChildren()
            stamp
        }
    }

    /**
     * SPEC §6.1.1 stamped key: draw X25519 keypairs until
     * `SHA-256(material || x25519_pub) <= target(cost)`, where `material`
     * is `dest_hash || initiator_ed25519_pub` (`RNS/Stamps.py::_loop_key`,
     * `RNS/Link.py:367-372`). Returns `(private, public)`. Each try costs
     * one X25519 key generation, so 12.5 is ~5800 keygens and the
     * LXMF-announced 3.25 is ~10.
     */
    suspend fun generateStampedX25519(
        material: ByteArray,
        cost: Double,
        crypto: CryptoProvider,
        parallelism: Int = 4,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): Pair<ByteArray, ByteArray> {
        val target = targetFromCost(cost)
        if (target == null) {
            val priv = crypto.generateX25519PrivateKey()
            return priv to crypto.x25519PublicKey(priv)
        }
        val mid = Sha256.midstate(material)
        return coroutineScope {
            val found = CompletableDeferred<Pair<ByteArray, ByteArray>>()
            repeat(parallelism.coerceAtLeast(1)) {
                launch(dispatcher) {
                    val searcher = Sha256.Searcher(mid, 32)
                    while (!found.isCompleted && isActive) {
                        val priv = crypto.generateX25519PrivateKey()
                        val pub = crypto.x25519PublicKey(priv)
                        if (meetsTarget(searcher.digest(pub), target)) {
                            found.complete(priv to pub)
                            break
                        }
                    }
                }
            }
            val key = found.await()
            coroutineContext.cancelChildren()
            key
        }
    }

    /** Is [x25519Pub] a stamped key for [material] at [cost]? */
    fun isStampedKey(material: ByteArray, x25519Pub: ByteArray, cost: Double): Boolean =
        isValid(material, x25519Pub, cost)

    // ---- Announce trailer, SPEC §4.7 ----

    /**
     * `0xC1 || ext_flags(0x00) || stamp(14) || lr_cost_frac || lr_cost_int`.
     * Fraction byte FIRST — the reverse of `cost_to_bytes`. 3.25 ends `40 03`,
     * 12.5 ends `80 0c`.
     */
    fun announceTrailer(stamp: ByteArray, linkCost: Double): ByteArray {
        require(stamp.size == STAMP_LENGTH)
        val fp = costToFp(linkCost.coerceIn(0.0, STAMP_COST_CAP.toDouble()))
        return byteArrayOf(EXT_PAYLOAD_MARKER, 0x00) + stamp +
            byteArrayOf((fp and 0xff).toByte(), ((fp ushr 8) and 0xff).toByte())
    }

    /** A trailer in a known format. Whether its stamp is valid is a separate check. */
    class AnnounceTrailer(val stamp: ByteArray, val linkCostFp: Int) {
        val linkCost: Double get() = linkCostFp.toDouble() / COST_FP
    }

    /**
     * Read the last 18 bytes of [appData] the way `Identity.validate_announce`
     * does (`RNS/Identity.py:857-877`). Null when there is no trailer in a
     * known format: wrong marker, reserved bit 7 of the last byte set, or a
     * link cost over the cap.
     */
    fun readAnnounceTrailer(appData: ByteArray): AnnounceTrailer? {
        if (appData.size < ANNOUNCE_EXT_LENGTH) return null
        val t = appData.size - ANNOUNCE_EXT_LENGTH
        if (appData[t] != EXT_PAYLOAD_MARKER) return null
        val anchor = appData[appData.size - 1].toInt() and 0xff
        if (anchor and 0x80 != 0) return null
        val fp = ((anchor and 0x7f) shl 8) or (appData[appData.size - 2].toInt() and 0xff)
        if (fp > STAMP_COST_CAP * COST_FP) return null
        return AnnounceTrailer(appData.copyOfRange(t + 2, t + 2 + STAMP_LENGTH), fp)
    }

    /** Announce stamp material: `dest_hash || public_key(64) || name_hash(10)`. */
    fun announceMaterial(destHash: ByteArray, publicKey: ByteArray, nameHash: ByteArray): ByteArray =
        destHash + publicKey + nameHash
}
