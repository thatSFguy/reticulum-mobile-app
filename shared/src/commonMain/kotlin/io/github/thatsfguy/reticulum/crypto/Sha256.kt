package io.github.thatsfguy.reticulum.crypto

/**
 * Pure-Kotlin SHA-256 (FIPS 180-4) with a resumable midstate, for
 * proof-of-work search only.
 *
 * Why not [CryptoProvider.sha256]: a stamp search hashes the same fixed
 * `material` prefix millions of times with only the trailing candidate
 * changing (announce stamps are ~2^25 tries, SPEC §4.7). The platform
 * hashers allocate a fresh digest object per call and re-hash the whole
 * prefix. Here the full 64-byte blocks of the prefix are compressed once
 * ([Midstate]) and each try compresses only the tail block(s), with no
 * allocation in the loop. Same code on Android and Kotlin/Native.
 *
 * Every result this produces is re-checkable with the platform hasher,
 * and the unit tests pin it against [CryptoProvider.sha256].
 */
internal object Sha256 {

    private val K = intArrayOf(
        0x428a2f98L.toInt(), 0x71374491L.toInt(), 0xb5c0fbcfL.toInt(), 0xe9b5dba5L.toInt(),
        0x3956c25bL.toInt(), 0x59f111f1L.toInt(), 0x923f82a4L.toInt(), 0xab1c5ed5L.toInt(),
        0xd807aa98L.toInt(), 0x12835b01L.toInt(), 0x243185beL.toInt(), 0x550c7dc3L.toInt(),
        0x72be5d74L.toInt(), 0x80deb1feL.toInt(), 0x9bdc06a7L.toInt(), 0xc19bf174L.toInt(),
        0xe49b69c1L.toInt(), 0xefbe4786L.toInt(), 0x0fc19dc6L.toInt(), 0x240ca1ccL.toInt(),
        0x2de92c6fL.toInt(), 0x4a7484aaL.toInt(), 0x5cb0a9dcL.toInt(), 0x76f988daL.toInt(),
        0x983e5152L.toInt(), 0xa831c66dL.toInt(), 0xb00327c8L.toInt(), 0xbf597fc7L.toInt(),
        0xc6e00bf3L.toInt(), 0xd5a79147L.toInt(), 0x06ca6351L.toInt(), 0x14292967L.toInt(),
        0x27b70a85L.toInt(), 0x2e1b2138L.toInt(), 0x4d2c6dfcL.toInt(), 0x53380d13L.toInt(),
        0x650a7354L.toInt(), 0x766a0abbL.toInt(), 0x81c2c92eL.toInt(), 0x92722c85L.toInt(),
        0xa2bfe8a1L.toInt(), 0xa81a664bL.toInt(), 0xc24b8b70L.toInt(), 0xc76c51a3L.toInt(),
        0xd192e819L.toInt(), 0xd6990624L.toInt(), 0xf40e3585L.toInt(), 0x106aa070L.toInt(),
        0x19a4c116L.toInt(), 0x1e376c08L.toInt(), 0x2748774cL.toInt(), 0x34b0bcb5L.toInt(),
        0x391c0cb3L.toInt(), 0x4ed8aa4aL.toInt(), 0x5b9cca4fL.toInt(), 0x682e6ff3L.toInt(),
        0x748f82eeL.toInt(), 0x78a5636fL.toInt(), 0x84c87814L.toInt(), 0x8cc70208L.toInt(),
        0x90befffaL.toInt(), 0xa4506cebL.toInt(), 0xbef9a3f7L.toInt(), 0xc67178f2L.toInt(),
    )

    private val H0 = intArrayOf(
        0x6a09e667L.toInt(), 0xbb67ae85L.toInt(), 0x3c6ef372L.toInt(), 0xa54ff53aL.toInt(),
        0x510e527fL.toInt(), 0x9b05688cL.toInt(), 0x1f83d9abL.toInt(), 0x5be0cd19L.toInt(),
    )

    /**
     * Hash state after the whole 64-byte blocks of a fixed prefix.
     * [tail] is the leftover prefix (< 64 bytes) still to be hashed
     * together with whatever suffix a try appends.
     */
    class Midstate internal constructor(
        internal val h: IntArray,
        internal val tail: ByteArray,
        internal val prefixLength: Int,
    )

    fun midstate(prefix: ByteArray): Midstate {
        val h = H0.copyOf()
        val w = IntArray(64)
        val full = prefix.size / 64
        for (b in 0 until full) compress(h, prefix, b * 64, w)
        return Midstate(h, prefix.copyOfRange(full * 64, prefix.size), prefix.size)
    }

    /**
     * Reusable per-worker scratch for [Searcher.digest]. Not thread-safe:
     * give each worker its own.
     */
    class Searcher(private val mid: Midstate, private val suffixLength: Int) {
        private val totalLength = mid.prefixLength + suffixLength
        private val tailLen = mid.tail.size + suffixLength
        // tail + suffix + 0x80 + zero pad + 8-byte length, rounded to blocks
        private val blocks = (tailLen + 1 + 8 + 63) / 64
        private val buf = ByteArray(blocks * 64)
        private val suffixOffset = mid.tail.size
        private val h = IntArray(8)
        private val w = IntArray(64)
        private val out = ByteArray(32)

        init {
            mid.tail.copyInto(buf, 0)
            buf[tailLen] = 0x80.toByte()
            val bits = totalLength.toLong() * 8
            for (i in 0 until 8) buf[buf.size - 1 - i] = (bits ushr (8 * i)).toByte()
        }

        /** Hash `prefix || suffix`. Returns a buffer reused on the next call. */
        fun digest(suffix: ByteArray): ByteArray {
            require(suffix.size == suffixLength)
            suffix.copyInto(buf, suffixOffset)
            mid.h.copyInto(h)
            for (b in 0 until blocks) compress(h, buf, b * 64, w)
            for (i in 0 until 8) {
                val v = h[i]
                out[i * 4] = (v ushr 24).toByte()
                out[i * 4 + 1] = (v ushr 16).toByte()
                out[i * 4 + 2] = (v ushr 8).toByte()
                out[i * 4 + 3] = v.toByte()
            }
            return out
        }
    }

    /** One-shot hash. Used by the tests to pin this against the platform. */
    fun hash(data: ByteArray): ByteArray {
        val mid = midstate(ByteArray(0))
        return Searcher(mid, data.size).digest(data).copyOf()
    }

    private fun compress(h: IntArray, block: ByteArray, off: Int, w: IntArray) {
        for (t in 0 until 16) {
            val i = off + t * 4
            w[t] = ((block[i].toInt() and 0xff) shl 24) or
                ((block[i + 1].toInt() and 0xff) shl 16) or
                ((block[i + 2].toInt() and 0xff) shl 8) or
                (block[i + 3].toInt() and 0xff)
        }
        for (t in 16 until 64) {
            val x = w[t - 15]
            val y = w[t - 2]
            val s0 = x.rotateRight(7) xor x.rotateRight(18) xor (x ushr 3)
            val s1 = y.rotateRight(17) xor y.rotateRight(19) xor (y ushr 10)
            w[t] = w[t - 16] + s0 + w[t - 7] + s1
        }
        var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]
        var e = h[4]; var f = h[5]; var g = h[6]; var hh = h[7]
        for (t in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val t1 = hh + s1 + ch + K[t] + w[t]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t2 = s0 + maj
            hh = g; g = f; f = e; e = d + t1
            d = c; c = b; b = a; a = t1 + t2
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh
    }
}
