package io.github.thatsfguy.reticulum.crypto

import io.github.thatsfguy.reticulum.announce.splitAnnounceStamp
import io.github.thatsfguy.reticulum.transport.hexToBytes
import io.github.thatsfguy.reticulum.transport.toHex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RNS 1.6 stamps (SPEC §4.7 / §5.7.2 / §7.1). Every expected value below
 * was produced by upstream `RNS/Stamps.py` at rns 1.6.2, or comes from
 * the spec repo's regenerated `test-vectors/announces.json` (1.6.2).
 */
class StampsTest {

    @Test fun `pure SHA-256 matches the platform hasher at every block boundary`() = runTest {
        val crypto = testCryptoProvider()
        for (len in listOf(0, 1, 55, 56, 63, 64, 65, 90, 104, 119, 120, 128, 200)) {
            val data = ByteArray(len) { (it * 7 + len).toByte() }
            assertContentEquals(crypto.sha256(data), Sha256.hash(data), "len $len")
        }
    }

    @Test fun `midstate search digest equals a one-shot hash of prefix plus suffix`() = runTest {
        val crypto = testCryptoProvider()
        for (prefixLen in listOf(16, 32, 64, 90, 130)) {
            val prefix = ByteArray(prefixLen) { (it + 3).toByte() }
            val suffix = ByteArray(14) { (it * 11).toByte() }
            val searcher = Sha256.Searcher(Sha256.midstate(prefix), suffix.size)
            assertContentEquals(crypto.sha256(prefix + suffix), searcher.digest(suffix).copyOf(), "prefix $prefixLen")
        }
    }

    @Test fun `TAB is upstream's table`() = runTest {
        // RNS/Stamps.py: TAB_DIGEST = sha256(",".join(str(v) for v in TAB))
        val joined = Stamps.TAB.joinToString(",") { it.toString() }.encodeToByteArray()
        assertEquals(
            "55ba3ce1df224895b0dfdc102eb4359fc2f5a7efefee68df0cc90c8a8ac24f48",
            Sha256.hash(joined).toHex(),
        )
    }

    @Test fun `fractional targets match upstream target_from_fp`() {
        val expected = mapOf(
            0.5 to "b504f333c0000000000000000000000000000000000000000000000000000000",
            3.25 to "1ae89f9958000000000000000000000000000000000000000000000000000000",
            12.5 to "000b504f333c0000000000000000000000000000000000000000000000000000",
            15.8 to "000125e857118000000000000000000000000000000000000000000000000000",
            23.5 to "0000016a09e66780000000000000000000000000000000000000000000000000",
            24.0 to "0000010000000000000000000000000000000000000000000000000000000000",
            25.0 to "0000008000000000000000000000000000000000000000000000000000000000",
            99.99 to "0000000000000000000000001021681438000000000000000000000000000000",
            100.0 to "0000000000000000000000001000000000000000000000000000000000000000",
        )
        for ((cost, hex) in expected) assertEquals(hex, Stamps.targetFromCost(cost)!!.toHex(), "cost $cost")
        assertNull(Stamps.targetFromCost(0.0))
        assertEquals(4045, Stamps.costToFp(15.8))
    }

    @Test fun `upstream path-request stamp validates at 15_8`() {
        val material = "d9587f0be518490591c181755404d851".hexToBytes() + ByteArray(16) { it.toByte() }
        val stamp = "a66770ec08b371fb047decf69a16".hexToBytes()
        assertTrue(Stamps.isValid(material, stamp, Stamps.PR_VALUE))
        assertFalse(Stamps.isValid(material, ByteArray(14), Stamps.PR_VALUE))
    }

    @Test fun `generated stamp validates`() = runTest {
        val material = ByteArray(32) { (it * 5).toByte() }
        val stamp = Stamps.generate(material, cost = 12.5, crypto = testCryptoProvider(), parallelism = 2)
        assertEquals(14, stamp.size)
        assertTrue(Stamps.isValid(material, stamp, 12.5))
    }

    @Test fun `announce trailer encodes link cost fraction byte first`() {
        val stamp = ByteArray(14) { 1 }
        val t = Stamps.announceTrailer(stamp, 12.5)
        assertEquals("c100" + stamp.toHex() + "800c", t.toHex())
        assertEquals("4003", Stamps.announceTrailer(stamp, 3.25).copyOfRange(16, 18).toHex())
        assertEquals(3.25, Stamps.readAnnounceTrailer(Stamps.announceTrailer(stamp, 3.25))!!.linkCost)
    }

    // test-vectors/announces.json "alice_lxmf_no_ratchet", rns 1.6.2.
    private val vDest = "d9587f0be518490591c181755404d851".hexToBytes()
    private val vPub = ("76fce269b2356a51b6a832a1a25099155acb20733b453f9538aaa8069e854d5a" +
        "780708b44424373474ee1607c3f2b4a1cd5643de508e106e6b8cf4a10f00ec7c").hexToBytes()
    private val vName = "8b5739ff0fe7afaf7157".hexToBytes()
    private val vApp = "92c409416c6963655465737400".hexToBytes()
    private val vWire = (vApp.toHex() + "c10032e1213a71282249808106cbda75800c").hexToBytes()

    @Test fun `upstream stamped announce trailer is validated and stripped`() {
        val split = splitAnnounceStamp(vDest, vPub, vName, vWire)
        assertContentEquals(vApp, split.appData)
        assertEquals(12.5, split.linkCost)
    }

    @Test fun `trailer with a bad stamp is left in place`() {
        val bad = vWire.copyOf().also { it[it.size - 5] = (it[it.size - 5] + 1).toByte() }
        val split = splitAnnounceStamp(vDest, vPub, vName, bad)
        assertContentEquals(bad, split.appData)
        assertNull(split.linkCost)
    }

    @Test fun `unstamped app_data and unknown trailer formats pass through`() {
        assertNull(splitAnnounceStamp(vDest, vPub, vName, vApp).linkCost)
        // reserved bit 7 of the last byte set -> not a known format
        val reserved = vWire.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() or 0x80).toByte() }
        assertNull(Stamps.readAnnounceTrailer(reserved))
    }
}
