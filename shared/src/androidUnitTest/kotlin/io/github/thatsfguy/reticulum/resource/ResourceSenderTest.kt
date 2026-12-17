package io.github.thatsfguy.reticulum.resource

import io.github.thatsfguy.reticulum.TestVectors
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Outbound Resource sender coverage (§10.2 + §10.4 + §10.11). Validates
 * that the bytes [Resource.buildOutbound] emits are accepted by the
 * receive-side [Resource] state machine + [ResourceAdvertisement.parse].
 *
 * Strategy: black-box round-trip. The sender produces ADV body cipher +
 * already-Token-encrypted chunks. We decrypt the ADV body, parse it, feed
 * chunks back through the receiver, and assert the assembled bytes
 * byte-equal the original payload. This is the same "external oracle"
 * shape the rest of the wire-format tests follow — see
 * `feedback_self_roundtrip_insufficient_wire.md` for why self-roundtrip
 * alone isn't enough; the single-segment path is also exercised against
 * upstream fixtures + live fwdsvc interop.
 */
class ResourceSenderTest {

    private val crypto = TestVectors.crypto
    private val tokenCrypto = TokenCrypto(crypto)
    private val linkKey = ByteArray(64) { (it + 0xa0).toByte() }
    private val linkId = ByteArray(16) { (it + 0x10).toByte() }

    private fun hex(b: ByteArray): String =
        b.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    @Test fun `buildOutbound singleChunk smallPayload roundTrip via receiver`() = runTest {
        val payload = "small payload that fits in one chunk".encodeToByteArray()
        val segments = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
        )
        assertEquals(1, segments.size, "a small payload is one segment")
        val outbound = segments.single()
        assertEquals(1, outbound.advertisement.totalParts)
        assertContentEquals(linkId, outbound.advertisement.linkId)
        assertEquals(1, outbound.chunks.size)

        val advPlain = tokenCrypto.decryptWithDerivedKey(outbound.advBodyCipher, linkKey)
        val adv = ResourceAdvertisement.parse(advPlain, linkId)
        assertEquals(outbound.advertisement.totalParts, adv.totalParts)
        assertContentEquals(outbound.advertisement.hash, adv.hash)
        assertContentEquals(outbound.advertisement.randomHash, adv.randomHash)
        assertEquals(true, adv.encrypted)
        assertEquals(false, adv.compressed)

        val resource = Resource(adv, tokenCrypto, linkKey)
        for (chunk in outbound.chunks) {
            assertTrue(resource.receivePart(chunk, crypto), "chunk must match a hashmap slot")
        }
        assertTrue(resource.isComplete)
        assertContentEquals(payload, resource.assemble(crypto))
    }

    @Test fun `buildOutbound multiChunk 10kB roundTrip via receiver`() = runTest {
        // 10 KB payload — covers the realistic image-attachment use case.
        // ~22 chunks at 464-byte SDU, under the HASHMAP_MAX_LEN=74 cap so
        // the whole hashmap still fits one ADV (no HMU needed).
        val payload = ByteArray(10_000) { (it % 251).toByte() }
        val outbound = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
        ).single()
        assertTrue(
            outbound.advertisement.totalParts in 20..24,
            "10 KB / 464-byte SDU ≈ 22 chunks; got ${outbound.advertisement.totalParts}",
        )
        val advPlain = tokenCrypto.decryptWithDerivedKey(outbound.advBodyCipher, linkKey)
        val adv = ResourceAdvertisement.parse(advPlain, linkId)
        val resource = Resource(adv, tokenCrypto, linkKey)
        for (chunk in outbound.chunks) {
            assertTrue(resource.receivePart(chunk, crypto), "chunk must match a hashmap slot")
        }
        assertTrue(resource.isComplete)
        assertContentEquals(payload, resource.assemble(crypto))
    }

    @Test fun `buildOutbound outOfOrder delivery still assembles via receiver`() = runTest {
        val payload = ByteArray(5_000) { (it % 251).toByte() }
        val outbound = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
        ).single()
        assertTrue(outbound.advertisement.totalParts > 1, "test setup: need multi-chunk")

        val advPlain = tokenCrypto.decryptWithDerivedKey(outbound.advBodyCipher, linkKey)
        val adv = ResourceAdvertisement.parse(advPlain, linkId)
        val resource = Resource(adv, tokenCrypto, linkKey)
        // Reverse-order delivery — exercises hashmap-based slot matching.
        for (chunk in outbound.chunks.reversed()) {
            assertTrue(resource.receivePart(chunk, crypto), "out-of-order chunk should still slot-match")
        }
        assertContentEquals(payload, resource.assemble(crypto))
    }

    @Test fun `buildOutbound carries requestId in q field when provided`() = runTest {
        val payload = "tiny".encodeToByteArray()
        val requestId = ByteArray(16) { (it + 0x55).toByte() }
        val outbound = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
            requestId = requestId,
        ).single()
        assertNotNull(outbound.advertisement.requestId, "requestId must round-trip into advertisement")
        assertContentEquals(requestId, outbound.advertisement.requestId)

        val advPlain = tokenCrypto.decryptWithDerivedKey(outbound.advBodyCipher, linkKey)
        val adv = ResourceAdvertisement.parse(advPlain, linkId)
        assertContentEquals(requestId, adv.requestId, "parsed ADV must carry the same q field")
    }

    @Test fun `buildOutbound omitsRequestId by default`() = runTest {
        val payload = "tiny".encodeToByteArray()
        val outbound = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
        ).single()
        assertEquals(null, outbound.advertisement.requestId, "no requestId → no q field")
    }

    @Test fun `buildOutbound windows the ADV hashmap for large single-segment payloads`() = runTest {
        // §10.4 — a payload past HASHMAP_MAX_LEN×SDU no longer throws. The
        // ADV carries only the first window; the rest rides RESOURCE_HMU.
        val payload = ByteArray(80_000) { (it % 251).toByte() }
        val segments = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
        )
        assertEquals(1, segments.size, "80 KB stays one segment")
        val outbound = segments.single()
        assertTrue(
            outbound.advertisement.totalParts > Resource.HASHMAP_MAX_LEN,
            "test setup — need n > HASHMAP_MAX_LEN (got ${outbound.advertisement.totalParts})",
        )
        assertEquals(
            Resource.HASHMAP_MAX_LEN, outbound.advertisement.partsInAd,
            "ADV must carry exactly the first HASHMAP_MAX_LEN window",
        )
        assertEquals(Resource.HASHMAP_MAX_LEN, outbound.advertisement.hashmap.size)
        assertEquals(
            outbound.advertisement.totalParts, outbound.fullHashmap.size,
            "fullHashmap must hold every map_hash",
        )
    }

    @Test fun `buildOutbound splits payloads past MAX_EFFICIENT_SIZE into segments`() = runTest {
        // §10.11 — just over one segment exercises the split.
        val payload = ByteArray(Resource.MAX_EFFICIENT_SIZE + 5_000) { (it % 251).toByte() }
        val segments = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
        )
        assertEquals(2, segments.size)
        assertEquals(1, segments[0].advertisement.segmentIndex)
        assertEquals(2, segments[1].advertisement.segmentIndex)
        assertEquals(2, segments[0].advertisement.totalSegments)
        assertTrue(segments[0].advertisement.split, "split flag must be set on a multi-segment ADV")
        // `o` (originalHash) ties every segment to segment 1's integrity hash.
        assertContentEquals(segments[0].advertisement.hash, segments[0].advertisement.originalHash)
        assertContentEquals(segments[0].advertisement.hash, segments[1].advertisement.originalHash)
    }

    @Test fun `HMU - buildOutbound large payload round-trips through the receiver`() = runTest {
        // End-to-end: a >HASHMAP_MAX_LEN payload from buildOutbound, driven
        // through the receiver simulating the RESOURCE_REQ / RESOURCE_HMU
        // pull loop the LinkSession / LinkResourceReceiver run on the wire.
        val payload = ByteArray(120_000) { (it * 13 % 251).toByte() }
        val outbound = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
        ).single()
        assertTrue(
            outbound.advertisement.totalParts > Resource.HASHMAP_MAX_LEN,
            "test setup — need an HMU-requiring payload",
        )

        val advPlain = tokenCrypto.decryptWithDerivedKey(outbound.advBodyCipher, linkKey)
        val adv = ResourceAdvertisement.parse(advPlain, linkId)
        val res = Resource(adv, tokenCrypto, linkKey)

        val chunkByHash = HashMap<String, ByteArray>(outbound.chunks.size)
        outbound.fullHashmap.forEachIndexed { i, h -> chunkByHash[hex(h)] = outbound.chunks[i] }
        val full = outbound.fullHashmap
        val windowLen = Resource.HASHMAP_MAX_LEN

        var guard = 0
        while (!res.isComplete && guard++ < 10_000) {
            val batch = res.nextRequestBatch() ?: break
            for (mh in batch.mapHashes) {
                val chunk = chunkByHash[hex(mh)] ?: error("sender has no chunk for a requested hash")
                res.receivePart(chunk, crypto)
            }
            if (batch.exhausted) {
                // The sender locates last_map_hash at a window boundary and
                // emits the next RESOURCE_HMU window.
                val lh = hex(batch.lastMapHash!!)
                var boundary = windowLen - 1
                while (boundary < full.size && hex(full[boundary]) != lh) boundary += windowLen
                val nextStart = boundary + 1
                if (nextStart < full.size) {
                    val end = (nextStart + windowLen).coerceAtMost(full.size)
                    val window = full.subList(nextStart, end).fold(ByteArray(0)) { a, h -> a + h }
                    res.hashmapUpdate(nextStart / windowLen, window)
                }
            }
        }
        assertTrue(res.isComplete, "all parts received after the HMU windows")
        assertContentEquals(payload, res.assemble(crypto))
    }

    @Test fun `buildOutbound advertisement transferSize matches sum of chunk sizes`() = runTest {
        val payload = ByteArray(3_000) { (it % 251).toByte() }
        val outbound = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
        ).single()
        val sumOfChunks = outbound.chunks.sumOf { it.size.toLong() }
        assertEquals(
            sumOfChunks,
            outbound.advertisement.transferSize,
            "transferSize must equal total wire bytes across chunks",
        )
    }

    /**
     * v1.1.19 regression pin. Upstream RNS `Resource.py:1373` unpacks
     * every ADV field with bare `dictionary["q"]` (no KeyError guard) —
     * so OUR ADV must include all 11 keys (t, d, n, h, r, o, m, f, i, l,
     * q) on every emit. Pre-v1.1.19 we omitted "q" when requestId was
     * null, which broke mobile→Sideband image attachments.
     */
    @Test fun `buildOutbound ADV body carries all 11 upstream-RNS keys with null q for no-request case`() = runTest {
        val payload = "hello world".encodeToByteArray()
        val outbound = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
            requestId = null,
        ).single()
        val advPlain = tokenCrypto.decryptWithDerivedKey(outbound.advBodyCipher, linkKey)
        val decoded = io.github.thatsfguy.reticulum.codec.MessagePack.decode(advPlain)
        assertTrue(decoded is Map<*, *>, "ADV body must decode to a msgpack map")
        val map = decoded as Map<*, *>

        val required = listOf("t", "d", "n", "h", "r", "o", "m", "f", "i", "l", "q")
        for (key in required) {
            assertTrue(map.containsKey(key),
                "ADV missing required key \"$key\" — upstream RNS unpack would KeyError here " +
                    "(see Resource.py:1363-1373). All 11 keys present in map: ${map.keys}")
        }
        assertEquals(null, map["q"],
            "no-request case: q must encode as msgpack nil (decoded as null), " +
                "matching upstream's `self.q = None` (Resource.py:1294)")
    }

    /**
     * Companion to the no-request pin above — when requestId IS set the
     * "q" key must carry the 16-byte hash. Round-trip via our own parse.
     */
    @Test fun `buildOutbound ADV carries 16-byte requestId in q when provided`() = runTest {
        val payload = "request body".encodeToByteArray()
        val requestId = ByteArray(16) { (it * 11 + 3).toByte() }
        val outbound = Resource.buildOutbound(
            plain = payload,
            link = tokenCrypto,
            linkKey = linkKey,
            linkId = linkId,
            crypto = crypto,
            requestId = requestId,
        ).single()
        val advPlain = tokenCrypto.decryptWithDerivedKey(outbound.advBodyCipher, linkKey)
        val map = io.github.thatsfguy.reticulum.codec.MessagePack.decode(advPlain) as Map<*, *>
        val qBytes = map["q"] as? ByteArray
        assertNotNull(qBytes, "q must be present and ByteArray-typed when requestId provided")
        assertContentEquals(requestId, qBytes, "q must echo the supplied requestId byte-for-byte")
    }

    // ---- 2026-12 spec-conformance fixes (§10.2 / §10.4 / §10.8) -------

    private fun advDict(o: Resource.OutboundResource): Map<*, *> =
        io.github.thatsfguy.reticulum.codec.MessagePack.decode(
            kotlinx.coroutines.runBlocking { tokenCrypto.decryptWithDerivedKey(o.advBodyCipher, linkKey) },
        ) as Map<*, *>

    @Test fun `sdu and link mdu follow the spec formulas for a link MTU`() {
        // §10.2 step 6: sdu = link.mtu − HEADER_MAXSIZE(35) − IFAC_MIN_SIZE(1);
        // values quoted by the spec: 464 at MTU 500, 1028 at MTU 1064.
        assertEquals(464, Resource.sduForMtu(500))
        assertEquals(1028, Resource.sduForMtu(1064))
        // §10.4 MTU callout: link.mdu = 431 at the base MTU.
        assertEquals(431, Resource.linkMduForMtu(500))
        // Upstream Link.update_mdu: ⌊(1064−1−19−48)/16⌋·16 − 1.
        assertEquals((996 / 16) * 16 - 1, Resource.linkMduForMtu(1064))
    }

    @Test fun `buildOutbound slices parts at the sdu it is given - negotiated MTU 1064`() = runTest {
        val payload = ByteArray(5_000) { (it % 251).toByte() }
        val o = Resource.buildOutbound(
            plain = payload, link = tokenCrypto, linkKey = linkKey, linkId = linkId, crypto = crypto,
            sdu = Resource.sduForMtu(1064),
        ).single()
        assertTrue(o.chunks.dropLast(1).all { it.size == 1028 }, "every full part is exactly sdu=1028")
        assertTrue(o.chunks.last().size in 1..1028)
        // §10.2: total_parts = ⌈size / sdu⌉ — what an upstream receiver
        // computes from `t` with its own (same-MTU) sdu.
        val t = o.advertisement.transferSize
        assertEquals(((t + 1027) / 1028).toInt(), o.chunks.size)
    }

    @Test fun `expectedProof is SHA-256 of plaintext concat resource hash`() = runTest {
        // §10.2 step 5 / §10.8: expected_proof = SHA256(plaintext || hash),
        // computed here independently from the ADV's `h`.
        val payload = ByteArray(3_000) { (it * 7 % 251).toByte() }
        val o = Resource.buildOutbound(
            plain = payload, link = tokenCrypto, linkKey = linkKey, linkId = linkId, crypto = crypto,
        ).single()
        val h = advDict(o)["h"] as ByteArray
        assertContentEquals(crypto.sha256(payload + h), o.expectedProof)
        // h itself is SHA256(plaintext || r).
        assertContentEquals(crypto.sha256(payload + (advDict(o)["r"] as ByteArray)), h)
    }

    @Test fun `multi-segment ADV d carries the whole resource size on every segment`() = runTest {
        // §10.4: `d` is the total across ALL segments (Resource.py:1317
        // `self.d = resource.total_size`), identical on every segment's ADV.
        val payload = ByteArray(Resource.MAX_EFFICIENT_SIZE + 5_000) { (it % 251).toByte() }
        val segments = Resource.buildOutbound(
            plain = payload, link = tokenCrypto, linkKey = linkKey, linkId = linkId, crypto = crypto,
        )
        assertEquals(2, segments.size)
        for (seg in segments) {
            assertEquals(payload.size.toLong(), (advDict(seg)["d"] as Number).toLong())
            assertEquals(payload.size.toLong(), seg.advertisement.dataSize)
        }
        // And our own receiver accepts that `d` on a split ADV.
        ResourceAdvertisement.parse(
            tokenCrypto.decryptWithDerivedKey(segments[1].advBodyCipher, linkKey), linkId,
        )
    }

    @Test fun `request-body resource sets the u flag and a response sets p`() = runTest {
        // §10.4 flags: bit 3 u = is_request, bit 4 p = is_response; e = bit 0.
        val rid = ByteArray(16) { (it + 1).toByte() }
        val req = Resource.buildOutbound(
            plain = ByteArray(800), link = tokenCrypto, linkKey = linkKey, linkId = linkId, crypto = crypto,
            requestId = rid, isResponse = false,
        ).single()
        assertEquals(0x01 or 0x08, (advDict(req)["f"] as Number).toInt())
        val resp = Resource.buildOutbound(
            plain = ByteArray(800), link = tokenCrypto, linkKey = linkKey, linkId = linkId, crypto = crypto,
            requestId = rid, isResponse = true,
        ).single()
        assertEquals(0x01 or 0x10, (advDict(resp)["f"] as Number).toInt())
        val plain = Resource.buildOutbound(
            plain = ByteArray(800), link = tokenCrypto, linkKey = linkKey, linkId = linkId, crypto = crypto,
        ).single()
        assertEquals(0x01, (advDict(plain)["f"] as Number).toInt(), "no request id → neither u nor p")
    }

    @Test fun `a full 74-hash ADV with q fits the base link mdu`() = runTest {
        // HASHMAP_MAX_LEN = ⌊(431 − 134)/4⌋ is sized so a full window plus
        // every other key (q included) fits link.mdu at MTU 500.
        val o = Resource.buildOutbound(
            plain = ByteArray(80_000), link = tokenCrypto, linkKey = linkKey, linkId = linkId, crypto = crypto,
            requestId = ByteArray(16) { 9 },
        ).single()
        assertTrue(o.advBodyPlain.size <= 431, "packed ADV ${o.advBodyPlain.size}B must fit mdu 431")
        assertEquals(Resource.HASHMAP_MAX_LEN, (advDict(o)["m"] as ByteArray).size / 4)
    }

    @Test fun `ADV that exceeds the link mdu is sent with an empty m and n unchanged`() = runTest {
        // §10.4 (RNS ≥ 1.6 ResourceAdvertisement.pack): too big for the
        // link's mdu → `m = b""`, every other key unchanged.
        val o = Resource.buildOutbound(
            plain = ByteArray(80_000), link = tokenCrypto, linkKey = linkKey, linkId = linkId, crypto = crypto,
            linkMdu = 200,
        ).single()
        val dict = advDict(o)
        assertEquals(0, (dict["m"] as ByteArray).size)
        assertEquals(o.chunks.size, (dict["n"] as Number).toInt())
        assertEquals(0, o.advertisement.partsInAd)
        assertEquals(o.chunks.size, o.fullHashmap.size, "the sender still holds the full hashmap")
    }
}
