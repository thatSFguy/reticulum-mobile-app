package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.TestVectors
import io.github.thatsfguy.reticulum.codec.MessagePack
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.link.Link
import io.github.thatsfguy.reticulum.link.LinkState
import io.github.thatsfguy.reticulum.protocol.CTX_REQUEST
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ADV
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ICL
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_PRF
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_RCL
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_REQ
import io.github.thatsfguy.reticulum.protocol.CTX_RESPONSE
import io.github.thatsfguy.reticulum.protocol.DEST_LINK
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.PACKET_PROOF
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.protocol.parsePacket
import io.github.thatsfguy.reticulum.resource.Resource
import io.github.thatsfguy.reticulum.resource.ResourceAdvertisement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Coverage for [LinkSession]'s REQUEST/RESPONSE flow — the layer
 * NomadNet page fetch and propagation /get sit on. Without these
 * tests, a regression that broke msgpack envelope shape or response
 * routing would manifest as "fetchNomadPage hangs forever" — exactly
 * the silent-loss class of bug Tier 2 is targeting.
 */
class LinkSessionTest {

    @Test fun `request packet has correct flags + dest + context + msgpack envelope`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val pathHash = ByteArray(16) { (it + 1).toByte() }  // 16 bytes per spec §11.1
        val body = "hello".encodeToByteArray()

        // Fire request in background so we can inspect the sent packet
        // without waiting for a (never-arriving) response.
        val req = async { session.request(pathHash, body, timeoutMs = 100) }
        testScheduler.advanceUntilIdle()

        assertEquals(1, sentPackets.size, "request should have written exactly one packet")
        val raw = sentPackets.first()
        val parsed = parsePacket(raw)
        assertNotNull(parsed)
        assertEquals(PACKET_DATA, parsed.packetType, "request must be DATA, not LINKREQ")
        assertContentEquals(link.linkId, parsed.destHash, "request must target the link_id")
        assertEquals(CTX_REQUEST, parsed.context, "request must use CTX_REQUEST (0x09)")
        assertEquals(
            DEST_LINK, parsed.destType,
            "spec §12.5.2: a packet addressed to a link_id must have dest_type=LINK, " +
            "otherwise the relay's link_table lookup never fires and the packet is silently dropped"
        )

        // Decrypt the encrypted payload and inspect the msgpack envelope.
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val plain = tokenCrypto.decryptWithDerivedKey(parsed.payload, link.derivedKey!!)
        val decoded = MessagePack.decode(plain)
        assertTrue(decoded is List<*>, "request payload must decode to a list")
        val list = decoded as List<*>
        assertEquals(3, list.size, "request envelope must be [timestamp, pathHash, body]")
        assertContentEquals(pathHash, list[1] as ByteArray, "envelope[1] must be the path hash")
        assertEquals(16, (list[1] as ByteArray).size, "spec §11.1: path_hash on the wire must be 16 bytes")
        assertContentEquals(body, list[2] as ByteArray, "envelope[2] must be the request body")

        // Let the in-flight request time out cleanly.
        req.await()
    }

    @Test fun `request returns response bytes when matching CTX_RESPONSE arrives`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val pathHash = ByteArray(16) { (it + 7).toByte() }
        val tokenCrypto = TokenCrypto(TestVectors.crypto)

        // Background: send the request and suspend on the responseDeferred.
        // We must NOT call advanceUntilIdle() here — that would advance
        // virtual time past the 30s timeout, fire withTimeout, and complete
        // the request with null before our hand-crafted response arrives.
        // runCurrent() runs the request's path up to its first suspension
        // (at responseDeferred.await()) without advancing the clock.
        val req = async { session.request(pathHash, null, timeoutMs = 30_000) }
        testScheduler.runCurrent()

        // Spec §11.2: response element [0] carries the 16-byte request_id =
        // SHA-256(packed_request)[:16]. Pre-v0.1.54 the session ignored this
        // and resolved the in-flight deferred on any RESPONSE; now it must
        // match. Derive the expected id from the captured outbound packet.
        val requestId = expectedRequestIdOf(sentPackets.first(), link)
        val responsePayload = MessagePack.encode(listOf<Any?>(
            requestId,
            "the page body".encodeToByteArray(),
        ))
        val ciphertext = tokenCrypto.encryptWithDerivedKey(responsePayload, link.derivedKey!!)
        val responsePacket = buildPacket(
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = CTX_RESPONSE,
            payload = ciphertext,
        )
        session.handlePacket(parsePacket(responsePacket)!!)
        testScheduler.runCurrent()

        val result = req.await()
        assertNotNull(result, "request should have returned non-null bytes")
        assertEquals("the page body", result.decodeToString())
    }

    // v0.1.54 — request_id verification (security):
    //
    // Spec §11.2 mandates RESPONSE element [0] = SHA-256(packed_request)[:16].
    // Pre-v0.1.54 the session resolved the in-flight deferred on ANY
    // RESPONSE that landed on the link_id. Latent bug today (we only run
    // one in-flight request per link), but a real footgun the moment we
    // add link reuse / partials. Worse: a misbehaving or compromised
    // transit relay can replay a stale RESPONSE from an earlier request
    // and we'd accept it as the answer to whatever's currently pending.
    // This is exactly the kind of confused-deputy bug the spec field was
    // designed to prevent — Mark Qvist makes the same point at SPEC.md:2120.
    @Test fun `RESPONSE with mismatched request_id is rejected then matching one resolves`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val pathHash = ByteArray(16) { (it + 7).toByte() }
        val tokenCrypto = TokenCrypto(TestVectors.crypto)

        val req = async { session.request(pathHash, null, timeoutMs = 30_000) }
        testScheduler.runCurrent()

        // First: deliver a RESPONSE with a wrong request_id (all 0xFFs).
        // Must NOT resolve the deferred — that's the security property.
        val wrongId = ByteArray(16) { 0xFF.toByte() }
        val wrongPayload = MessagePack.encode(listOf<Any?>(
            wrongId, "from a previous request".encodeToByteArray(),
        ))
        val wrongPacket = buildPacket(
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = CTX_RESPONSE,
            payload = tokenCrypto.encryptWithDerivedKey(wrongPayload, link.derivedKey!!),
        )
        session.handlePacket(parsePacket(wrongPacket)!!)
        testScheduler.runCurrent()
        assertTrue(req.isActive, "deferred must still be pending after a wrong-id RESPONSE")
        // Issue #67: the "no body" error must say which check failed.
        assertTrue(
            "dropped: RESPONSE request_id mismatch" in session.diagnosticSummary(),
            "diagnostic must name the drop reason, got: ${session.diagnosticSummary()}",
        )

        // Now deliver the RESPONSE with the correct id. Must resolve.
        val correctId = expectedRequestIdOf(sentPackets.first(), link)
        val goodPayload = MessagePack.encode(listOf<Any?>(
            correctId, "the right response".encodeToByteArray(),
        ))
        val goodPacket = buildPacket(
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = CTX_RESPONSE,
            payload = tokenCrypto.encryptWithDerivedKey(goodPayload, link.derivedKey!!),
        )
        session.handlePacket(parsePacket(goodPacket)!!)
        testScheduler.runCurrent()

        assertEquals("the right response", req.await()?.decodeToString())
    }

    @Test fun `RESPONSE with malformed envelope (element 0 not 16-byte bytes) is rejected`() = runTest {
        // Defense-in-depth: even a well-encoded msgpack list whose [0] is
        // not a 16-byte ByteArray (a string, a short blob, null) must not
        // be accepted as a matching response. The check runs BEFORE we
        // hand the body up to the caller.
        val (session, link, _) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)

        val req = async { session.request(ByteArray(16), null, timeoutMs = 200) }
        testScheduler.runCurrent()

        val malformed = MessagePack.encode(listOf<Any?>(
            "not-a-16-byte-bytes",  // string, not ByteArray
            "body".encodeToByteArray(),
        ))
        val pkt = buildPacket(
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = CTX_RESPONSE,
            payload = tokenCrypto.encryptWithDerivedKey(malformed, link.derivedKey!!),
        )
        session.handlePacket(parsePacket(pkt)!!)
        testScheduler.runCurrent()
        assertTrue(req.isActive, "malformed RESPONSE must not complete the deferred")
        // Let it time out cleanly.
        assertNull(req.await())
    }

    // v0.1.53 — REQUEST envelope shape (security/compat):
    //
    // Spec §11.1 + upstream NomadNet Node.py:109-111 + LXMRouter.py /get:
    // element [2] of the outer msgpack envelope `[time, path_hash, data]`
    // is the request data ITSELF, not a pre-msgpack-encoded byte blob.
    // For NomadNet form posts that's a `dict` of `{ "field_<k>": "<v>", ... }`;
    // for propagation /get rounds it's a 2- or 3-element list; for plain
    // page GETs it's `None` / nil. Pre-v0.1.53 callers msgpack-encoded
    // these structures themselves and passed the bytes — which the engine
    // then wrapped as msgpack `bin` in element [2]. Server-side handlers
    // do `isinstance(data, dict)` / `isinstance(data, list)` and silently
    // fall through on bytes — every form submission no-op'd, every
    // propagation /get round delivered an empty payload.
    //
    // Failing pre-fix: element [2] decodes as ByteArray. After fix: as
    // Map / List / null per the structured input.
    @Test fun `request encodes form-data Map directly as msgpack map (no double-encode)`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val pathHash = ByteArray(16) { (it + 1).toByte() }
        val formData = mapOf("field_message" to "hello", "field_user" to "alice")

        val req = async { session.request(pathHash, formData, timeoutMs = 100) }
        testScheduler.advanceUntilIdle()

        val raw = sentPackets.first()
        val parsed = parsePacket(raw)!!
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val plain = tokenCrypto.decryptWithDerivedKey(parsed.payload, link.derivedKey!!)
        val decoded = MessagePack.decode(plain) as List<*>

        val data = decoded[2]
        assertTrue(
            data is Map<*, *>,
            "envelope[2] must decode to a msgpack map for form posts " +
                "(upstream Node.py:109 does `isinstance(data, dict)` and silently " +
                "falls through if it sees `bytes`); got ${data?.let { it::class.simpleName }}",
        )
        assertEquals("hello", data["field_message"])
        assertEquals("alice", data["field_user"])

        req.await()
    }

    @Test fun `request encodes null as msgpack nil for plain GET`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val pathHash = ByteArray(16) { (it + 1).toByte() }

        val req = async { session.request(pathHash, data = null, timeoutMs = 100) }
        testScheduler.advanceUntilIdle()

        val raw = sentPackets.first()
        val parsed = parsePacket(raw)!!
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val plain = tokenCrypto.decryptWithDerivedKey(parsed.payload, link.derivedKey!!)
        val decoded = MessagePack.decode(plain) as List<*>

        assertNull(
            decoded[2],
            "envelope[2] must be msgpack nil for a plain GET (matches upstream " +
                "Browser.py:1227 where request_data defaults to None), not an empty bin",
        )

        req.await()
    }

    @Test fun `request encodes List directly for propagation get rounds`() = runTest {
        // Propagation /get round 2 envelope element [2] is the list
        // `[wants, haves, transferLimitKb]` (per LXMF/LXMRouter.py).
        val (session, link, sentPackets) = newActiveLinkSession()
        val pathHash = ByteArray(16) { (it + 1).toByte() }
        val r2 = listOf(listOf(ByteArray(16) { 0x42 }), emptyList<ByteArray>(), 256)

        val req = async { session.request(pathHash, r2, timeoutMs = 100) }
        testScheduler.advanceUntilIdle()

        val raw = sentPackets.first()
        val parsed = parsePacket(raw)!!
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val plain = tokenCrypto.decryptWithDerivedKey(parsed.payload, link.derivedKey!!)
        val decoded = MessagePack.decode(plain) as List<*>

        val data = decoded[2]
        assertTrue(
            data is List<*>,
            "envelope[2] must decode to a msgpack list for propagation /get, " +
                "not a bin-wrapped pre-encoded blob",
        )
        assertEquals(3, data.size, "round 2 envelope has 3 elements: [wants, haves, limitKb]")
        assertTrue(data[0] is List<*>, "wants[0] must be the wants-list, not bytes")
    }

    @Test fun `request still accepts ByteArray data and emits msgpack bin`() = runTest {
        // Backwards-compat: a caller that genuinely wants element [2] to be
        // raw bytes (e.g. an opaque application-layer blob) can still pass
        // a ByteArray. The encoder produces msgpack bin, decoder returns
        // ByteArray. Existing test `request packet has correct flags…`
        // exercises this; this test pins the contract explicitly.
        val (session, link, sentPackets) = newActiveLinkSession()
        val pathHash = ByteArray(16)
        val rawBytes = "raw".encodeToByteArray()

        val req = async { session.request(pathHash, rawBytes, timeoutMs = 100) }
        testScheduler.advanceUntilIdle()

        val raw = sentPackets.first()
        val parsed = parsePacket(raw)!!
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val plain = tokenCrypto.decryptWithDerivedKey(parsed.payload, link.derivedKey!!)
        val decoded = MessagePack.decode(plain) as List<*>
        assertContentEquals(rawBytes, decoded[2] as ByteArray)

        req.await()
    }

    @Test fun `request returns null on timeout`() = runTest {
        val (session, _, _) = newActiveLinkSession()
        val pathHash = ByteArray(16)

        val result = session.request(pathHash, ByteArray(0), timeoutMs = 50)
        assertNull(result, "request must return null when no response arrives within timeout")
    }

    @Test fun `request rejects non-16-byte pathHash`() = runTest {
        val (session, _, _) = newActiveLinkSession()
        // Pre-spec-fix code accepted 32 bytes; spec §11.1 mandates 16. Also
        // exercises 8 (too short) for symmetric coverage.
        val tooLong = ByteArray(32)
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            session.request(tooLong, ByteArray(0), timeoutMs = 100)
        }
        val tooShort = ByteArray(8)
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            session.request(tooShort, ByteArray(0), timeoutMs = 100)
        }
    }

    @Test fun `request fails if link is not ACTIVE`() = runTest {
        val (session, link, _) = newActiveLinkSession()
        link.state = LinkState.CLOSED
        kotlin.test.assertFailsWith<IllegalStateException> {
            session.request(ByteArray(16), ByteArray(0), timeoutMs = 100)
        }
    }

    // v0.1.49 diagnostic surface — turn "no LRPROOF received" into something
    // useful. The session counts inbound packets per context and surfaces
    // a one-line summary the engine can fold into its timeout message.

    @Test fun `diagnosticSummary is empty when no packets arrived`() = runTest {
        val (session, _, _) = newActiveLinkSession()
        assertEquals("", session.diagnosticSummary(),
            "no rx → empty string lets caller substitute 'no inbound packets' message")
    }

    @Test fun `diagnosticSummary surfaces context histogram and parts received`() = runTest {
        val (session, link, _) = newActiveLinkSession()
        // Use CTX_LRRTT and CTX_REQUEST — both fall through `else -> Unit`
        // in handlePacket so we exercise the histogram bumping without
        // tripping validateProof / decrypt paths that need ECDH-real
        // payloads. The histogram is bumped BEFORE the `when` branch so
        // unhandled contexts still contribute.
        val rttPkt = buildPacket(
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = io.github.thatsfguy.reticulum.protocol.CTX_LRRTT,
            payload = ByteArray(8),
        )
        session.handlePacket(parsePacket(rttPkt)!!)

        val reqPkt = buildPacket(
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = CTX_REQUEST,
            payload = ByteArray(8),
        )
        session.handlePacket(parsePacket(reqPkt)!!)

        val summary = session.diagnosticSummary()
        assertTrue("LRRTT×1" in summary, "expected named LRRTT entry; got: $summary")
        assertTrue("REQUEST×1" in summary, "expected named REQUEST entry; got: $summary")
        assertTrue("rx [" in summary && summary.startsWith("rx ["),
            "summary should lead with 'rx [...]' shape; got: $summary")
    }


    // ---- Helpers -----------------------------------------------------------

    /**
     * Server-side per upstream RNS `Link.handle_request:1286` —
     * `request_id = packet.getTruncatedHash()`, computed from the
     * packet's hashable_part (low nibble of flags || everything after
     * dest_hash slot for HEADER_2 / after flags+hops for HEADER_1).
     * NOT a hash of the inner plaintext. Re-derive it the same way
     * from a captured outbound packet so tests construct matching
     * RESPONSEs without coupling to internal session state.
     */
    // ---------------------------------------------------------------------
    // sendResource() — outbound Resource sender for LXMF image attachments.
    // Spec §10.2 step 1-3 (ADV + chunk stream) + §10.5 PRF wait.
    // ---------------------------------------------------------------------

    @Test fun `sendResource emits only the ADV before any RESOURCE_REQ — pull-style`() = runTest {
        // v1.1.18 protocol change: per SPEC §10.5, the sender emits the
        // ADV and WAITS for the receiver's RESOURCE_REQ before sending
        // chunks. Pre-v1.1.18 was push-style — we blasted all chunks
        // immediately after ADV — which broke Sideband interop because
        // upstream RNS drops unsolicited chunks that arrive before its
        // own REQ goes out.
        val (session, link, sentPackets) = newActiveLinkSession()
        val payload = ByteArray(2_000) { (it % 251).toByte() }

        val send = async { session.sendResource(payload, idleTimeoutMs = 5_000) }
        testScheduler.runCurrent()

        assertEquals(1, sentPackets.size,
            "sendResource must emit exactly one packet (the ADV) before a REQ arrives — " +
                "if chunks were sent here, we'd be back to the push-style behavior that broke Sideband")
        val advParsed = parsePacket(sentPackets.first())!!
        assertEquals(PACKET_DATA, advParsed.packetType, "ADV is DATA")
        assertEquals(CTX_RESOURCE_ADV, advParsed.context, "first packet must be CTX_RESOURCE_ADV")
        assertEquals(DEST_LINK, advParsed.destType, "spec §12.5.2: link-addressed → DEST_LINK")
        assertContentEquals(link.linkId, advParsed.destHash, "ADV must target link_id")

        // Let the send time out (we never deliver a REQ or PRF here).
        assertEquals(false, send.await(), "no REQ + no PRF delivered → sendResource returns false")
    }

    /** #71: a slow transfer that keeps asking for parts must not be
     *  cancelled for its total duration. Each RESOURCE_REQ restarts the
     *  idle window; only a whole window with no REQ ends the send. */
    @Test fun `sendResource waits as long as the receiver keeps requesting parts`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val payload = ByteArray(3_000) { (it * 7).toByte() }

        val send = async { session.sendResource(payload, idleTimeoutMs = 10_000) }
        testScheduler.runCurrent()
        val advParsed = parsePacket(sentPackets.first())!!
        val adv = ResourceAdvertisement.parse(
            tokenCrypto.decryptWithDerivedKey(advParsed.payload, link.derivedKey!!), link.linkId!!,
        )
        assertTrue(adv.hashmap.size >= 5, "test needs ≥5 parts; got ${adv.hashmap.size}")

        suspend fun reqFor(slot: Int) {
            val body = ByteArray(1 + 32 + 4).also {
                it[0] = 0x00
                adv.hash.copyInto(it, 1)
                adv.hashmap[slot].copyInto(it, 33)
            }
            val pkt = buildPacket(
                destType = DEST_LINK, packetType = PACKET_DATA, destHash = link.linkId!!,
                context = CTX_RESOURCE_REQ,
                payload = tokenCrypto.encryptWithDerivedKey(body, link.derivedKey!!),
            )
            session.handlePacket(parsePacket(pkt)!!)
            testScheduler.runCurrent()
        }

        // One part every 8 s for 5 parts: 40 s in all, four times the
        // idle window, but never 10 s without a request.
        for (slot in 0 until 5) {
            reqFor(slot)
            testScheduler.advanceTimeBy(8_000)
            testScheduler.runCurrent()
            assertFalse(send.isCompleted, "cancelled at slot $slot while parts were still being requested")
        }

        // The receiver goes quiet. The last request was 8 s ago, so the
        // send ends once 10 s have passed since it, not a whole further
        // window on top of the one it arrived in.
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertFalse(send.isCompleted, "9 s after the last request is still inside the idle window")
        testScheduler.advanceTimeBy(3_000)
        testScheduler.runCurrent()
        assertTrue(send.isCompleted, "the send must end 10 s after the last request")
        assertEquals(false, send.await())
    }

    @Test fun `an outbound transfer holds keep-awake until it ends`() = runTest {
        val (session, _, _) = newActiveLinkSession()
        val base = TransferKeepAwake.active.value
        val send = async { session.sendResource(ByteArray(3_000), idleTimeoutMs = 10_000) }
        testScheduler.runCurrent()
        assertEquals(base + 1, TransferKeepAwake.active.value, "held while waiting on the receiver")
        assertEquals(false, send.await())
        assertEquals(base, TransferKeepAwake.active.value, "released when the send gives up")
    }

    @Test fun `sender idle timeout follows upstream's formula`() {
        // rtt × 6 × 16 + 10 s grace + Σ(1..16) × 0.5 s = 68 s.
        assertEquals(78_000L, Resource.senderIdleTimeoutMs(0.0))
        // A #71-like link (RTT ~7.5 s): ~13 min of silence before giving up.
        assertEquals(720_000L + 78_000L, Resource.senderIdleTimeoutMs(7.5))
    }

    // ---------------------------------------------------------------------
    // §10.9 RESOURCE_ICL / RESOURCE_RCL — cancellation. Both directions:
    // inbound RCL fails our in-flight sendResource fast; our own timeout
    // puts an ICL on the wire; inbound ICL abandons an in-progress
    // inbound resource. Wire form: link DATA, body = resource_hash(32)
    // Token-encrypted with the link's derived key.
    // ---------------------------------------------------------------------

    @Test fun `inbound RESOURCE_RCL with matching hash fails sendResource without waiting for timeout`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val payload = ByteArray(2_000) { (it % 251).toByte() }

        val send = async { session.sendResource(payload, idleTimeoutMs = 600_000) }
        testScheduler.runCurrent()

        val advParsed = parsePacket(sentPackets.first())!!
        val advPlain = tokenCrypto.decryptWithDerivedKey(advParsed.payload, link.derivedKey!!)
        val adv = ResourceAdvertisement.parse(advPlain, link.linkId!!)

        suspend fun rclFor(hash: ByteArray) = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_DATA,
            destHash   = link.linkId!!,
            context    = CTX_RESOURCE_RCL,
            payload    = tokenCrypto.encryptWithDerivedKey(hash, link.derivedKey!!),
        )

        // A stale RCL for some other resource must NOT kill the transfer.
        session.handlePacket(parsePacket(rclFor(ByteArray(32) { 0x42 }))!!)
        testScheduler.runCurrent()
        assertEquals(false, send.isCompleted, "hash-mismatched RCL must be ignored")

        // The matching RCL fails the awaiter immediately — no timeout burn.
        session.handlePacket(parsePacket(rclFor(adv.hash))!!)
        testScheduler.runCurrent()
        assertTrue(send.isCompleted, "matching RCL must fail sendResource immediately")
        assertEquals(false, send.await())
    }

    @Test fun `sendResource timeout emits RESOURCE_ICL so the receiver can abandon its half`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val payload = ByteArray(2_000) { (it % 251).toByte() }

        val send = async { session.sendResource(payload, idleTimeoutMs = 5_000) }
        testScheduler.runCurrent()
        val advParsed = parsePacket(sentPackets.first())!!
        val advPlain = tokenCrypto.decryptWithDerivedKey(advParsed.payload, link.derivedKey!!)
        val adv = ResourceAdvertisement.parse(advPlain, link.linkId!!)

        // No REQ / PRF ever arrives → virtual clock runs to the timeout.
        assertEquals(false, send.await())

        val icl = parsePacket(sentPackets.last())!!
        assertEquals(PACKET_DATA, icl.packetType)
        assertEquals(CTX_RESOURCE_ICL, icl.context, "giving up must put a RESOURCE_ICL on the wire")
        assertEquals(DEST_LINK, icl.destType)
        assertContentEquals(link.linkId, icl.destHash)
        assertContentEquals(
            adv.hash,
            tokenCrypto.decryptWithDerivedKey(icl.payload, link.derivedKey!!),
            "ICL body must be the cancelled resource's hash",
        )
    }

    @Test fun `inbound RESOURCE_ICL abandons the in-progress inbound resource — no PRF after cancel`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        // Peer-side outbound resource on the same link key/id — its ADV +
        // chunks are what our receive side would see from a real sender.
        val payload = ByteArray(2_000) { (it % 251).toByte() }
        val outbound = Resource.buildOutbound(
            plain   = payload,
            link    = tokenCrypto,
            linkKey = link.derivedKey!!,
            linkId  = link.linkId!!,
            crypto  = TestVectors.crypto,
        ).single()

        session.handlePacket(parsePacket(buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_DATA,
            destHash   = link.linkId!!,
            context    = CTX_RESOURCE_ADV,
            payload    = outbound.advBodyCipher,
        ))!!)
        testScheduler.runCurrent()
        assertTrue(
            sentPackets.any { parsePacket(it)!!.context == CTX_RESOURCE_REQ },
            "ADV must trigger a RESOURCE_REQ before the cancel",
        )

        // Sender cancels (§10.9).
        session.handlePacket(parsePacket(buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_DATA,
            destHash   = link.linkId!!,
            context    = CTX_RESOURCE_ICL,
            payload    = tokenCrypto.encryptWithDerivedKey(outbound.advertisement.hash, link.derivedKey!!),
        ))!!)
        testScheduler.runCurrent()

        // Chunks straggling in after the cancel must not assemble → no PRF.
        for (chunk in outbound.chunks) {
            session.handlePacket(parsePacket(buildPacket(
                destType   = DEST_LINK,
                packetType = PACKET_DATA,
                destHash   = link.linkId!!,
                context    = CTX_RESOURCE,
                payload    = chunk,
            ))!!)
        }
        testScheduler.runCurrent()
        assertTrue(
            sentPackets.none {
                val p = parsePacket(it)!!
                p.packetType == PACKET_PROOF && p.context == CTX_RESOURCE_PRF
            },
            "a cancelled resource must never assemble or emit RESOURCE_PRF",
        )
    }

    @Test fun `sendResource onProgress combines REQ floor with distinct-parts-served, never regresses`() = runTest {
        // Progress semantics (webclient v0.33.7 parity, 2026-07-28):
        //   percent = max(REQ-inferred peer consecutive height,
        //                 distinct parts served * 100 / totalParts)
        //   bytesSent = ciphertext bytes of FIRST-TIME-served parts only
        // The REQ floor pins the v1.2.24 regression (progress derived
        // from the REQ *burst size* jumped to 80% before any chunk was
        // delivered — correct math is the LOWEST slot index in the REQ,
        // per RNS/Resource.py:865 nextRequestBatch starting from
        // consecutive_completed_height). The served signal makes the
        // bar tick per part between REQ rounds (5-12+ s apart on
        // slow LoRa). Re-served parts must NOT advance either signal —
        // stall recovery re-serves aggressively on lossy links, and
        // counting raw emissions overshoots the bar and inflates the
        // rate readout. A frozen bar during re-requests is honest.
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val payload = ByteArray(3_000) { (it * 7).toByte() }
        data class Prog(val pct: Int, val bytes: Long, val total: Long)
        val progressEvents = mutableListOf<Prog>()

        val send = async {
            session.sendResource(payload, idleTimeoutMs = 60_000, onProgress = { pct, bytes, total ->
                progressEvents += Prog(pct, bytes, total)
            })
        }
        testScheduler.runCurrent()

        val advParsed = parsePacket(sentPackets.first())!!
        val advPlain = tokenCrypto.decryptWithDerivedKey(advParsed.payload, link.derivedKey!!)
        val adv = ResourceAdvertisement.parse(advPlain, link.linkId!!)
        val advHash = adv.hash
        val nParts = adv.hashmap.size
        assertTrue(nParts >= 5, "test needs ≥5 parts; got $nParts")

        // Initial emit at send-start: 0% with the advertised total so
        // the UI can render "0% of N KB" before any peer round-trip.
        assertEquals(Prog(0, 0L, adv.transferSize), progressEvents.first(),
            "sendResource must emit (0, 0, transferSize) up front. Got: ${progressEvents.firstOrNull()}")
        progressEvents.clear()

        suspend fun deliverReqForSlots(slots: List<Int>) {
            val hashmapBytes = ByteArray(slots.size * 4)
            for ((i, slot) in slots.withIndex()) {
                adv.hashmap[slot].copyInto(hashmapBytes, i * 4)
            }
            val reqBody = ByteArray(1 + advHash.size + hashmapBytes.size).also {
                it[0] = 0x00
                advHash.copyInto(it, 1)
                hashmapBytes.copyInto(it, 1 + advHash.size)
            }
            val reqCipher = tokenCrypto.encryptWithDerivedKey(reqBody, link.derivedKey!!)
            val reqPacket = buildPacket(
                destType = DEST_LINK,
                packetType = PACKET_DATA,
                destHash = link.linkId!!,
                context = CTX_RESOURCE_REQ,
                payload = reqCipher,
            )
            session.handlePacket(parsePacket(reqPacket)!!)
            testScheduler.runCurrent()
        }

        // First REQ: peer asks for slots [0..3] — they have NOTHING, so
        // no REQ-floor emission fires (v1.2.24 burst-size regression
        // stays pinned: 4-of-N burst must not read as (N-4)/N done).
        // Serving those 4 parts ticks the served signal to 4/N.
        deliverReqForSlots(listOf(0, 1, 2, 3))
        assertEquals(4, progressEvents.size,
            "4 first-time-served parts → exactly 4 emissions. Got: $progressEvents")
        assertEquals(4 * 100 / nParts, progressEvents.last().pct,
            "after serving 4 of $nParts parts the bar sits at served-based ${4 * 100 / nParts}%")
        val bytesAfter4 = progressEvents.last().bytes
        assertTrue(bytesAfter4 > 0, "first-time serves must advance bytesSent")
        assertTrue(progressEvents.map { it.pct } == progressEvents.map { it.pct }.sorted(),
            "per-part emissions must be non-decreasing. Got: $progressEvents")

        // Re-REQ of already-served slots (loss recovery): chunks go
        // back on the wire, but NEITHER percent nor bytesSent may
        // advance — no emission at all.
        progressEvents.clear()
        val chunksBefore = sentPackets.size
        deliverReqForSlots(listOf(0, 1, 2, 3))
        assertTrue(sentPackets.size > chunksBefore,
            "re-REQ'd chunks must still be re-served on the wire")
        assertTrue(progressEvents.isEmpty(),
            "re-served parts must NOT advance progress or bytes. Got: $progressEvents")

        // REQ starting at slot 4: REQ floor = 4/N (peer confirmed
        // [0..4)), served signal reaches 6/N after the two new parts —
        // max() lands on the served value.
        progressEvents.clear()
        deliverReqForSlots(listOf(4, 5))
        assertEquals(6 * 100 / nParts, progressEvents.last().pct,
            "6 of $nParts distinct parts served → ${6 * 100 / nParts}%. Got: $progressEvents")
        assertTrue(progressEvents.last().bytes > bytesAfter4,
            "new first-time serves must advance bytesSent")

        // Stale REQ for earlier slots must not regress the bar.
        progressEvents.clear()
        deliverReqForSlots(listOf(2, 3))
        assertTrue(progressEvents.isEmpty(),
            "lower-slot REQ + already-served parts must NOT regress monotonic progress. Got: $progressEvents")

        send.cancel()
    }

    @Test fun `sendResource REQ floor reports peer's consecutive height when parts were never served this attempt`() = runTest {
        // The REQ-inferred floor earns its keep across delivery
        // attempts: a fresh sendResource (served-set empty) can get a
        // first REQ starting at slot 4 because the peer kept parts
        // from a PRIOR attempt. The floor must report those confirmed
        // slots before any serving-loop emission — pinning the
        // lowest-slot formula independently of the served signal.
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val payload = ByteArray(3_000) { (it * 7).toByte() }
        data class Prog(val pct: Int, val bytes: Long)
        val progressEvents = mutableListOf<Prog>()

        val send = async {
            session.sendResource(payload, idleTimeoutMs = 60_000, onProgress = { pct, bytes, _ ->
                progressEvents += Prog(pct, bytes)
            })
        }
        testScheduler.runCurrent()

        val advParsed = parsePacket(sentPackets.first())!!
        val advPlain = tokenCrypto.decryptWithDerivedKey(advParsed.payload, link.derivedKey!!)
        val adv = ResourceAdvertisement.parse(advPlain, link.linkId!!)
        val nParts = adv.hashmap.size
        assertTrue(nParts >= 5, "test needs ≥5 parts; got $nParts")
        progressEvents.clear()

        val slots = listOf(4, 5)
        val hashmapBytes = ByteArray(slots.size * 4)
        for ((i, slot) in slots.withIndex()) adv.hashmap[slot].copyInto(hashmapBytes, i * 4)
        val reqBody = ByteArray(1 + adv.hash.size + hashmapBytes.size).also {
            it[0] = 0x00
            adv.hash.copyInto(it, 1)
            hashmapBytes.copyInto(it, 1 + adv.hash.size)
        }
        val reqPacket = buildPacket(
            destType = DEST_LINK,
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = CTX_RESOURCE_REQ,
            payload = tokenCrypto.encryptWithDerivedKey(reqBody, link.derivedKey!!),
        )
        session.handlePacket(parsePacket(reqPacket)!!)
        testScheduler.runCurrent()

        assertEquals(4 * 100 / nParts, progressEvents.first().pct,
            "first emission must be the REQ floor (peer has [0..4) = ${4 * 100 / nParts}%), " +
                "fired before any serving-loop tick. Got: $progressEvents")
        assertEquals(0L, progressEvents.first().bytes,
            "the floor emission precedes any serving — bytesSent must still be 0")

        send.cancel()
    }

    @Test fun `sendResource emits requested chunks in response to a CTX_RESOURCE_REQ — v1_1_18 pull-style`() = runTest {
        // The actual interop fix: a Sideband-style REQ comes in listing
        // all chunk hashes; our sender must look them up and emit the
        // matching CTX_RESOURCE packets. Without this the chunks would
        // never reach Sideband and the Resource never assembles.
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        // 2 KB payload → splits into multiple chunks at DEFAULT_SDU=464.
        val payload = ByteArray(2_000) { (it * 13).toByte() }

        val send = async { session.sendResource(payload, idleTimeoutMs = 30_000) }
        testScheduler.runCurrent()

        val advParsed = parsePacket(sentPackets.first())!!
        val advPlain = tokenCrypto.decryptWithDerivedKey(advParsed.payload, link.derivedKey!!)
        val adv = ResourceAdvertisement.parse(advPlain, link.linkId!!)
        val advHash = adv.hash
        // hashmap[i] = 4-byte hash of chunk i. Build a REQ asking for
        // every chunk — same shape our own LinkResourceReceiver emits
        // on advertisement receipt.
        val hashmapBytes = ByteArray(adv.hashmap.sumOf { it.size })
        var off = 0
        for (entry in adv.hashmap) {
            entry.copyInto(hashmapBytes, off)
            off += entry.size
        }
        val reqBody = ByteArray(1 + advHash.size + hashmapBytes.size).also {
            it[0] = 0x00  // HASHMAP_IS_NOT_EXHAUSTED
            advHash.copyInto(it, 1)
            hashmapBytes.copyInto(it, 1 + advHash.size)
        }
        val reqCipher = tokenCrypto.encryptWithDerivedKey(reqBody, link.derivedKey!!)
        val reqPacket = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_DATA,
            destHash   = link.linkId!!,
            context    = CTX_RESOURCE_REQ,
            payload    = reqCipher,
        )

        // Snapshot the count BEFORE delivering the REQ so we can isolate
        // what the REQ caused.
        val beforeReq = sentPackets.size
        session.handlePacket(parsePacket(reqPacket)!!)
        testScheduler.runCurrent()

        val emittedInResponse = sentPackets.size - beforeReq
        assertEquals(adv.hashmap.size, emittedInResponse,
            "REQ for all ${adv.hashmap.size} parts must produce exactly ${adv.hashmap.size} chunks back, " +
                "got $emittedInResponse")

        // Every emitted chunk must be CTX_RESOURCE / DEST_LINK / link_id.
        for (raw in sentPackets.drop(beforeReq)) {
            val p = parsePacket(raw)!!
            assertEquals(CTX_RESOURCE, p.context, "chunk emitted in response to REQ must be CTX_RESOURCE")
            assertEquals(DEST_LINK, p.destType, "chunk dest_type must be LINK")
            assertContentEquals(link.linkId, p.destHash, "chunk must target link_id")
        }

        // Now deliver the PRF so the test exits cleanly without
        // exercising the timeout path.
        val prfPayload = ByteArray(64).also {
            advHash.copyInto(it, 0)
            val proofInput = ByteArray(payload.size + advHash.size).also { buf ->
                payload.copyInto(buf, 0)
                advHash.copyInto(buf, payload.size)
            }
            kotlinx.coroutines.runBlocking { TestVectors.crypto.sha256(proofInput) }.copyInto(it, 32)
        }
        val prfPacket = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_PROOF,
            destHash   = link.linkId!!,
            context    = CTX_RESOURCE_PRF,
            payload    = prfPayload,
        )
        session.handlePacket(parsePacket(prfPacket)!!)
        testScheduler.runCurrent()

        assertEquals(true, send.await(),
            "PRF after REQ-driven chunk emit must resolve sendResource → true")
    }

    @Test fun `handleResourceReq resets emit cap on decreasing requestedCount — forward-progress signal`() = runTest {
        // Observed 2026-05-24: image send over RNode/LoRa fails and
        // drops to opportunistic (text-only). Root cause in the logs:
        //
        //   ← RESOURCE_REQ for 39 parts → 39 chunks sent     (chunksSent=39)
        //   ← RESOURCE_REQ for 39 parts → 39 chunks sent     (chunksSent=78)
        //   ← RESOURCE_REQ for 39 parts → 39 chunks sent     (chunksSent=117 = cap)
        //   ← RESOURCE_REQ for 27 parts → "emit cap reached"  ← peer was converging!
        //   ← RESOURCE_REQ for 15 parts → "emit cap reached"
        //   msg #N: ✗ link DATA proof timeout — falling back to opportunistic
        //
        // The peer was making forward progress (39 → 27 → 15 missing
        // parts as our re-sends got through), but the 3× cap fires at
        // 117 and refuses the last two rounds. Link times out, image
        // is stripped on the opportunistic fallback. The cap exists
        // to stop a malicious receiver REPLAYING the same REQ — a
        // converging receiver (strictly decreasing requestedCount)
        // is the opposite signal.
        //
        // Fix: when requestedCount < lastRequestedCount, the peer is
        // making progress — reset the per-segment emission counter.
        // Identical-or-increasing REQ counts still accumulate toward
        // the cap (the replay-attack defense).
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val payload = ByteArray(2_000) { (it * 17).toByte() }

        val send = async { session.sendResource(payload, idleTimeoutMs = 60_000) }
        testScheduler.runCurrent()

        val advParsed = parsePacket(sentPackets.first())!!
        val advPlain = tokenCrypto.decryptWithDerivedKey(advParsed.payload, link.derivedKey!!)
        val adv = ResourceAdvertisement.parse(advPlain, link.linkId!!)
        val advHash = adv.hash
        val nParts = adv.hashmap.size
        assertTrue(nParts >= 2, "test needs ≥2 parts; got $nParts")

        suspend fun buildReq(parts: List<ByteArray>): ByteArray {
            val hashmapBytes = ByteArray(parts.sumOf { it.size })
            var off = 0
            for (entry in parts) { entry.copyInto(hashmapBytes, off); off += entry.size }
            val reqBody = ByteArray(1 + advHash.size + hashmapBytes.size).also {
                it[0] = 0x00
                advHash.copyInto(it, 1)
                hashmapBytes.copyInto(it, 1 + advHash.size)
            }
            val reqCipher = tokenCrypto.encryptWithDerivedKey(reqBody, link.derivedKey!!)
            return buildPacket(
                destType   = DEST_LINK,
                packetType = PACKET_DATA,
                destHash   = link.linkId!!,
                context    = CTX_RESOURCE_REQ,
                payload    = reqCipher,
            )
        }

        // Phase 1 — 3 full-count REQs each for all N parts. After this
        // chunksSentThisSegment = 3N, which equals the 3× cap exactly.
        repeat(3) {
            session.handlePacket(parsePacket(buildReq(adv.hashmap))!!)
            testScheduler.runCurrent()
        }

        // Phase 2 — receiver has now got SOMETHING through and asks
        // for only 1 missing part. Pre-fix: cap exhausted, 0 chunks
        // emitted, link timeout. Post-fix: cap resets on decrease, 1
        // chunk emitted.
        val beforeConverge = sentPackets.size
        val converged = adv.hashmap.take(1)
        session.handlePacket(parsePacket(buildReq(converged))!!)
        testScheduler.runCurrent()

        val emittedAfterConverge = sentPackets.size - beforeConverge
        assertEquals(converged.size, emittedAfterConverge,
            "after 3 cap-exhausting REQs, a smaller REQ (peer converging) must still be served — " +
                "expected ${converged.size} chunk(s), got $emittedAfterConverge. " +
                "Without the reset, the link send times out and the image drops to opportunistic.")

        // Sanity: every chunk emitted in Phase 2 is properly framed.
        for (raw in sentPackets.drop(beforeConverge)) {
            val p = parsePacket(raw)!!
            assertEquals(CTX_RESOURCE, p.context)
            assertEquals(DEST_LINK, p.destType)
            assertContentEquals(link.linkId, p.destHash)
        }

        // Deliver a PRF so the sendResource coroutine exits cleanly
        // (otherwise runTest reports an undispatched coroutine).
        val prfPayload = ByteArray(64).also {
            advHash.copyInto(it, 0)
            val proofInput = ByteArray(payload.size + advHash.size).also { buf ->
                payload.copyInto(buf, 0)
                advHash.copyInto(buf, payload.size)
            }
            kotlinx.coroutines.runBlocking { TestVectors.crypto.sha256(proofInput) }.copyInto(it, 32)
        }
        val prfPacket = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_PROOF,
            destHash   = link.linkId!!,
            context    = CTX_RESOURCE_PRF,
            payload    = prfPayload,
        )
        session.handlePacket(parsePacket(prfPacket)!!)
        testScheduler.runCurrent()
        assertEquals(true, send.await())
    }

    @Test fun `handleResourceReq enforces cap when requestedCount does NOT decrease — replay defense`() = runTest {
        // Twin of the previous test: confirms the cap is still
        // enforced when the receiver replays the SAME REQ over and
        // over (the original audit-M2 concern — a peer abusing the
        // link to drain our retransmission bandwidth indefinitely).
        // After 3 identical full-count REQs the next identical REQ
        // gets 0 chunks back.
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val payload = ByteArray(2_000) { (it * 19).toByte() }

        val send = async { session.sendResource(payload, idleTimeoutMs = 60_000) }
        testScheduler.runCurrent()

        val advParsed = parsePacket(sentPackets.first())!!
        val advPlain = tokenCrypto.decryptWithDerivedKey(advParsed.payload, link.derivedKey!!)
        val adv = ResourceAdvertisement.parse(advPlain, link.linkId!!)
        val advHash = adv.hash
        val nParts = adv.hashmap.size

        val hashmapBytes = ByteArray(adv.hashmap.sumOf { it.size })
        var off = 0
        for (entry in adv.hashmap) { entry.copyInto(hashmapBytes, off); off += entry.size }
        val reqBody = ByteArray(1 + advHash.size + hashmapBytes.size).also {
            it[0] = 0x00
            advHash.copyInto(it, 1)
            hashmapBytes.copyInto(it, 1 + advHash.size)
        }
        val reqCipher = tokenCrypto.encryptWithDerivedKey(reqBody, link.derivedKey!!)
        val reqPacket = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_DATA,
            destHash   = link.linkId!!,
            context    = CTX_RESOURCE_REQ,
            payload    = reqCipher,
        )

        // 3 identical REQs → 3N emissions (cap = 3N exactly).
        repeat(3) {
            session.handlePacket(parsePacket(reqPacket)!!)
            testScheduler.runCurrent()
        }

        val beforeReplay = sentPackets.size
        session.handlePacket(parsePacket(reqPacket)!!)
        testScheduler.runCurrent()
        val emitted = sentPackets.size - beforeReplay
        assertEquals(0, emitted,
            "4th identical REQ (no decrease in requestedCount) must hit the cap — " +
                "expected 0 chunks, got $emitted. " +
                "Without this defense a malicious receiver could pin us to unbounded retransmission.")

        // Wind down. The cap-exhausted resource will time out on its
        // own virtual deadline; advance past it.
        testScheduler.advanceTimeBy(61_000L)
        testScheduler.runCurrent()
        assertEquals(false, send.await(),
            "cap-exhausted resource with no PRF → sendResource returns false on timeout")
    }

    @Test fun `sendResource returns true when matching CTX_RESOURCE_PRF arrives`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val payload = "an image-shaped payload that crosses chunk boundaries".encodeToByteArray() +
                       ByteArray(1500) { (it % 251).toByte() }

        val send = async { session.sendResource(payload, idleTimeoutMs = 30_000) }
        testScheduler.runCurrent()

        // Decrypt the emitted ADV to recover the integrity hash we need
        // to echo back in the PRF.
        val advParsed = parsePacket(sentPackets.first())!!
        val advPlain = tokenCrypto.decryptWithDerivedKey(advParsed.payload, link.derivedKey!!)
        val adv = ResourceAdvertisement.parse(advPlain, link.linkId!!)

        // §10.5 PRF payload: adv.h(32) || sha256(plain || adv.h)(32).
        // The sender doesn't verify the second 32 bytes (it doesn't keep
        // the plaintext around after send), so we can supply any 32 bytes
        // there. Construct minimally.
        val prfPayload = ByteArray(64).also {
            adv.hash.copyInto(it, 0)
            // second half = sha256(payload || adv.h) is what a real
            // receiver computes; supply it for completeness.
            val proofInput = ByteArray(payload.size + adv.hash.size).also { buf ->
                payload.copyInto(buf, 0)
                adv.hash.copyInto(buf, payload.size)
            }
            kotlinx.coroutines.runBlocking { TestVectors.crypto.sha256(proofInput) }.copyInto(it, 32)
        }
        val prfPacket = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_PROOF,
            destHash   = link.linkId!!,
            context    = CTX_RESOURCE_PRF,
            payload    = prfPayload,
        )
        session.handlePacket(parsePacket(prfPacket)!!)
        testScheduler.runCurrent()

        assertEquals(true, send.await(), "matching PRF must resolve sendResource → true")
    }

    /**
     * v1.1.16 regression pin. Phase 1 (commit 92e937b) added a
     * PACKET_PROOF dispatch in [LinkSession.handlePacket] that
     * early-returned for any context not in {CTX_NONE, CTX_RESOURCE_PRF}
     * — including CTX_LRPROOF (the link-establishment proof). The
     * `when (pkt.context) { CTX_LRPROOF -> link.validateProof ... }`
     * block below it never ran, so initiator-side awaitProof never
     * completed, so every link send in v1.1.15 burned its full retry
     * budget (~4m30s for text, ~90s for image post-budget-cut). The
     * fix lets CTX_LRPROOF fall through to the existing handler. This
     * test pins the dispatch so a future refactor of the PACKET_PROOF
     * routing can't quietly re-introduce the same bug.
     *
     * Symptom in the wild: `→ LRPROOF for ... (responder, on Tcp)`
     * (we sent one as responder) paired with our own initiator-side
     * `✗ no LRPROOF within 45s` — same code path on both endpoints,
     * working in one direction (responder emit) and broken in the
     * other (initiator validate).
     */
    @Test fun `handlePacket routes CTX_LRPROOF to validateProof (v1_1_16 regression pin)`() = runTest {
        val crypto = TestVectors.crypto

        // Build an initiator-side Link via the real createInitiator
        // flow. The synthetic newActiveLinkSession() factory can't be
        // reused here because it skips the LRPROOF handshake — we
        // need a Link in PENDING state with isInitiator=true so
        // validateProof actually runs.
        val (initiator, requestData) = io.github.thatsfguy.reticulum.link.Link.createInitiator(
            peerLongTermSigPub = TestVectors.Bob.sigPub,
            peerDestHash       = TestVectors.Bob.destHash,
            crypto             = crypto,
            nowMs              = 1_700_000_000_000L,
            linkCost           = 0.0,
        )
        val reqPkt = parsePacket(buildPacket(
            packetType = io.github.thatsfguy.reticulum.protocol.PACKET_LINKREQ,
            destHash   = TestVectors.Bob.destHash,
            payload    = requestData,
        ))!!
        initiator.setLinkIdFromPacket(reqPkt)
        val linkId = initiator.linkId!!

        // Build a valid 96-byte LRPROOF using Bob's long-term sig key,
        // mirroring LinkTest.validateProof_acceptsNoSignallingLrProof_96B
        // — that's the wire format the responder emits when it has no
        // signalling in the LRREQ body.
        val responderXPriv = crypto.generateX25519PrivateKey()
        val responderXPub  = crypto.x25519PublicKey(responderXPriv)
        val signedData = ByteArray(linkId.size + responderXPub.size + TestVectors.Bob.sigPub.size).also {
            linkId.copyInto(it, 0)
            responderXPub.copyInto(it, linkId.size)
            TestVectors.Bob.sigPub.copyInto(it, linkId.size + responderXPub.size)
        }
        val signature = crypto.ed25519Sign(signedData, TestVectors.Bob.sigPriv)
        val proofBody = ByteArray(signature.size + responderXPub.size).also {
            signature.copyInto(it, 0)
            responderXPub.copyInto(it, signature.size)
        }

        val session = LinkSession(
            link = initiator,
            crypto = crypto,
            sender = {},
            nowMs = { 1_700_000_001_000L },
            logger = {},
        )

        // Start awaiting the proof; runCurrent runs the deferred-setup
        // path up to its first suspension without advancing past the
        // timeout.
        val awaitJob = async { session.awaitProof(timeoutMs = 5_000L) }
        testScheduler.runCurrent()

        val lrproofPkt = parsePacket(buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_PROOF,
            destHash   = linkId,
            context    = io.github.thatsfguy.reticulum.protocol.CTX_LRPROOF,
            payload    = proofBody,
        ))!!
        session.handlePacket(lrproofPkt)
        testScheduler.runCurrent()

        val result = awaitJob.await()
        // The critical assertion: the deferred resolved with a real
        // ProofResult (Validated or Invalid) — NOT a Timeout. A Timeout
        // means the dispatch swallowed the LRPROOF before validateProof
        // ran, which is exactly the bug this test is pinning against.
        assertTrue(result !is LinkSession.ProofResult.Timeout,
            "CTX_LRPROOF was routed to the unhandled-PROOF branch (got Timeout) — " +
                "the PACKET_PROOF dispatch must let CTX_LRPROOF fall through to validateProof. " +
                "Same bug as v1.1.15 → v1.1.16 fix.")
        // Validated is the expected happy-path outcome since we built a
        // real LRPROOF; if validateProof drifts, Invalid is at least
        // ROUTED-TO and acceptable for this test's narrow purpose.
        assertTrue(result is LinkSession.ProofResult.Validated,
            "Expected Validated since the LRPROOF was constructed correctly; got $result")
    }

    @Test fun `sendResource ignores CTX_RESOURCE_PRF whose adv hash doesn't match`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val payload = "short".encodeToByteArray()

        val send = async { session.sendResource(payload, idleTimeoutMs = 100) }
        testScheduler.runCurrent()

        // Deliver a PRF carrying a completely unrelated 32-byte hash —
        // the sender must NOT treat it as proof.
        val wrongPrfPayload = ByteArray(64).also {
            for (i in 0 until 32) it[i] = 0xFF.toByte()
            for (i in 32 until 64) it[i] = 0xEE.toByte()
        }
        val wrongPrf = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_PROOF,
            destHash   = link.linkId!!,
            context    = CTX_RESOURCE_PRF,
            payload    = wrongPrfPayload,
        )
        session.handlePacket(parsePacket(wrongPrf)!!)
        testScheduler.runCurrent()

        // Should still time out — wrong PRF didn't satisfy the sender.
        assertEquals(false, send.await(), "PRF with mismatched adv hash must not resolve sendResource")
        // Sanity: at least one packet was emitted before the wait.
        assertTrue(sentPackets.isNotEmpty(), "sendResource emitted at least the ADV before awaiting")
    }

    // ---- §6.7 KEEPALIVE -----------------------------------------------
    //
    // v1.1.21 added initiator-side KEEPALIVE so outbound links don't
    // tear down at the responder's 360 s stale threshold. The tests
    // here pin the wire-format details (single 0xFF body byte, CLEARTEXT
    // per §6.7.1 — NOT Token-encrypted — context = CTX_KEEPALIVE,
    // DEST_LINK / link_id dest) and the lifecycle (lastRxAt refresh
    // suppresses ping; dispose cancels the loop).

    @Test fun `startKeepalive emits a cleartext 0xFF ping after the keepalive window`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()

        session.startKeepalive(this)
        // No inbound traffic ever, so lastRxAt stays at its sentinel
        // (-1). The loop's `if (lastRxAt > 0)` guard returns the full
        // keepaliveMs (= 360 s default since rtt is 0), so the first
        // ping won't fire until 360 s of virtual time elapses. Advance
        // enough to get past the first emission window.
        testScheduler.advanceTimeBy(361_000L)
        testScheduler.runCurrent()

        // Stop the loop so the test exits cleanly under runTest's
        // structured-concurrency check.
        session.stopKeepalive()

        assertTrue(sentPackets.isNotEmpty(), "no KEEPALIVE ping emitted")
        val pingParsed = parsePacket(sentPackets.first())!!
        assertEquals(PACKET_DATA, pingParsed.packetType, "ping is DATA")
        assertEquals(
            io.github.thatsfguy.reticulum.protocol.CTX_KEEPALIVE, pingParsed.context,
            "ping context must be CTX_KEEPALIVE (0xFA)",
        )
        assertEquals(DEST_LINK, pingParsed.destType,
            "§12.5.2: link-addressed → DEST_LINK so the relay routes via link_table")
        assertContentEquals(link.linkId, pingParsed.destHash, "ping must target link_id")

        // §6.7.1: KEEPALIVE is NOT Token-encrypted — the body is the bare
        // single 0xFF sentinel byte in the clear. (Token-encrypting it made
        // upstream RNS peers ignore the ping — they match on
        // `data == bytes([0xFF])` — so they never ponged; live-found vs
        // Sideband 2026-06-24, masked mobile↔mobile by symmetric crypto.)
        assertContentEquals(byteArrayOf(0xFF.toByte()), pingParsed.payload,
            "ping body must be a bare cleartext 0xFF")
    }

    @Test fun `startKeepalive is idempotent`() = runTest {
        val (session, _, _) = newActiveLinkSession()
        session.startKeepalive(this)
        // Second call must not spawn a second loop.
        session.startKeepalive(this)
        session.stopKeepalive()
        // No assertion beyond "doesn't throw or hang" — if the second
        // start spawned a duplicate, the test would either see double
        // pings post-advance OR the stop wouldn't fully cancel.
    }

    @Test fun `keepalive throttles by self-emit time when no pong arrives — v1_1_22 fix`() = runTest {
        // Observed on-device 2026-05-13: outbound link to a Sideband
        // peer behind a transit relay that dropped pongs spawned a
        // ping every ~30s instead of ~360s. Root cause was throttling
        // by lastRxAt alone — pure-inbound clock never advanced, so
        // every post-ping loop iteration saw "stale enough, ping
        // again" and the inner 30s grace delay set the cadence. Fix
        // (this test pins it): throttle by max(lastRxAt,
        // lastKeepaliveSentAt) so our own emit also counts as a
        // cadence anchor.
        //
        // The test rig's `nowMs` is a fixed constant (the existing
        // newActiveLinkSession factory doesn't track virtual time), so
        // we can't observe a second-ping firing on the far side of
        // another keepalive window. What we CAN observe — and what
        // the on-device bug actually surfaced — is that no second
        // ping fires soon after the first. Pre-fix this would be
        // ~30s; post-fix lastKeepaliveSentAt suppresses every short-
        // window re-ping.
        val (session, _, sentPackets) = newActiveLinkSession()
        session.startKeepalive(this)

        // Advance past the first keepalive window — one ping fires.
        testScheduler.advanceTimeBy(361_000L)
        testScheduler.runCurrent()
        val countAfterFirst = sentPackets.size
        assertTrue(countAfterFirst >= 1,
            "first ping should fire after ~360s (idle from sentinel-init)")

        // Advance ANOTHER 60s without any inbound. Pre-v1.1.22 would
        // re-ping at ~30s after the first one (2x within this
        // window). The fix throttles to ~one per 360s so no NEW ping
        // fires here.
        testScheduler.advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertEquals(countAfterFirst, sentPackets.size,
            "with no pong arriving, a second ping must NOT fire 60s after the first — " +
                "throttle by lastKeepaliveSentAt prevents the 30s ping spam observed in v1.1.21")

        session.stopKeepalive()
    }

    @Test fun `dispose cancels the keepalive loop`() = runTest {
        val (session, _, sentPackets) = newActiveLinkSession()
        session.startKeepalive(this)
        // Dispose before the first window completes — should cancel
        // cleanly. Advance time past the would-be first ping and
        // assert no packet was emitted.
        session.dispose()
        testScheduler.advanceTimeBy(400_000L)
        testScheduler.runCurrent()
        assertEquals(0, sentPackets.size,
            "dispose() must cancel the keepalive loop — got ${sentPackets.size} packets")
    }

    // ---- §6.7.2 staleness on the wall clock (issue #69) ---------------
    //
    // After the phone slept, a cached LXMF link that had been silent
    // for 1294 s (stale limit 720 s) was still ACTIVE and was reused,
    // costing four proof timeouts. The wall clock (nowMs) runs during
    // sleep; the coroutine clock does not. These tests move the two
    // apart on purpose.

    @Test fun `keepaliveIntervalMs follows the SPEC clamp`() = runTest {
        val (session, link, _) = newActiveLinkSession()
        assertEquals(360_000L, session.keepaliveIntervalMs(), "no RTT yet → KEEPALIVE_MAX")
        link.rttSeconds = 6.0
        assertEquals(360_000L, session.keepaliveIntervalMs(), "6 s × 205.7 clamps to 360 s")
        link.rttSeconds = 1.0
        assertEquals(205_700L, session.keepaliveIntervalMs())
        link.rttSeconds = 0.01
        assertEquals(5_000L, session.keepaliveIntervalMs(), "clamped up to KEEPALIVE_MIN")
    }

    @Test fun `closeIfStale closes a link silent past 2x keepalive on the wall clock`() = runTest {
        var now = 1_700_000_000_000L
        val (session, link, _) = newActiveLinkSession(clock = { now })
        link.establishedAtMs = now
        link.rttSeconds = 6.0  // keepalive 360 s, stale limit 720 s

        now += 700_000L
        assertEquals(false, session.closeIfStale(), "inside the stale limit")
        assertEquals(LinkState.ACTIVE, link.state)

        now += 594_000L  // 1294 s idle, as in the issue's log
        assertEquals(true, session.closeIfStale(), "past the stale limit")
        assertEquals(LinkState.CLOSED, link.state, "a stale link must not stay ACTIVE for reuse")
        assertEquals(false, session.closeIfStale(), "second call is a no-op")
    }

    @Test fun `inbound traffic resets the staleness anchor`() = runTest {
        var now = 1_700_000_000_000L
        val (session, link, _) = newActiveLinkSession(clock = { now })
        link.establishedAtMs = now
        now += 600_000L
        // A pong (or any link packet) arrives.
        val pong = buildPacket(
            destType = DEST_LINK,
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = io.github.thatsfguy.reticulum.protocol.CTX_KEEPALIVE,
            payload = byteArrayOf(0xFE.toByte()),
        )
        session.handlePacket(parsePacket(pong)!!)
        assertEquals(0L, session.inboundIdleMs())
        now += 600_000L
        assertEquals(false, session.closeIfStale(), "600 s since the pong is inside 720 s")
        assertEquals(LinkState.ACTIVE, link.state)
    }

    @Test fun `keepalive loop notices a wall-clock jump within 30 s, not a full window`() = runTest {
        var now = 1_700_000_000_000L
        val (session, link, _) = newActiveLinkSession(clock = { now })
        link.establishedAtMs = now
        link.rttSeconds = 6.0
        session.startKeepalive(this)
        testScheduler.runCurrent()

        // The phone sleeps: 1294 s pass on the wall clock while the
        // coroutine clock stands still.
        now += 1_294_000L
        // Once awake, the loop's current slice ends within 30 s, then the
        // §6.7.2 5 s grace runs before teardown.
        testScheduler.advanceTimeBy(36_000L)
        testScheduler.runCurrent()
        assertEquals(LinkState.CLOSED, link.state,
            "loop must re-read the wall clock within 30 s of waking, not finish a 360 s delay first")
        session.stopKeepalive()
    }

    @Test fun `inbound packet during the stale grace keeps the link ACTIVE`() = runTest {
        var now = 1_700_000_000_000L
        val (session, link, _) = newActiveLinkSession(clock = { now })
        link.establishedAtMs = now
        link.rttSeconds = 6.0
        session.startKeepalive(this)
        testScheduler.runCurrent()

        now += 800_000L                       // past the 720 s stale limit
        testScheduler.advanceTimeBy(30_500L)  // loop wakes, enters the grace
        testScheduler.runCurrent()
        assertEquals(LinkState.ACTIVE, link.state, "grace must not tear down at once")

        session.handlePacket(parsePacket(keepalivePong(link))!!)
        testScheduler.advanceTimeBy(6_000L)
        testScheduler.runCurrent()
        assertEquals(LinkState.ACTIVE, link.state, "traffic inside the grace returns the link to ACTIVE")
        session.stopKeepalive()
    }

    @Test fun `markDead sends a LINKCLOSE carrying the encrypted link_id, once`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        session.markDead("test")
        assertEquals(LinkState.CLOSED, link.state)
        assertEquals(1, sentPackets.size, "one LINKCLOSE")
        val close = parsePacket(sentPackets[0])!!
        assertEquals(PACKET_DATA, close.packetType)
        assertEquals(io.github.thatsfguy.reticulum.protocol.CTX_LINKCLOSE, close.context)
        assertEquals(DEST_LINK, close.destType)
        assertContentEquals(link.linkId, close.destHash)
        assertContentEquals(
            link.linkId,
            TokenCrypto(TestVectors.crypto).decryptWithDerivedKey(close.payload, link.derivedKey!!),
            "§6.7.3 body is the link_id, Token-encrypted",
        )
        session.markDead("again")
        assertEquals(1, sentPackets.size, "a closed link sends no second LINKCLOSE")
    }

    @Test fun `inbound LINKCLOSE with our link_id closes the link and fails waiters`() = runTest {
        val (session, link, _) = newActiveLinkSession()
        val pending = async { session.request(ByteArray(16), null, 60_000L) }
        testScheduler.runCurrent()
        session.handlePacket(parsePacket(linkClose(link, link.linkId!!))!!)
        assertEquals(LinkState.CLOSED, link.state)
        assertNull(pending.await(), "an in-flight request returns at once, not at its timeout")
        assertTrue(testScheduler.currentTime < 60_000L)
    }

    @Test fun `inbound LINKCLOSE with a different body is ignored`() = runTest {
        val (session, link, _) = newActiveLinkSession()
        session.handlePacket(parsePacket(linkClose(link, ByteArray(16) { 0x11 }))!!)
        assertEquals(LinkState.ACTIVE, link.state, "§6.7.3 auth check: body must equal link_id")
    }

    private fun keepalivePong(link: Link): ByteArray = buildPacket(
        destType = DEST_LINK,
        packetType = PACKET_DATA,
        destHash = link.linkId!!,
        context = io.github.thatsfguy.reticulum.protocol.CTX_KEEPALIVE,
        payload = byteArrayOf(0xFE.toByte()),
    )

    private suspend fun linkClose(link: Link, body: ByteArray): ByteArray = buildPacket(
        destType = DEST_LINK,
        packetType = PACKET_DATA,
        destHash = link.linkId!!,
        context = io.github.thatsfguy.reticulum.protocol.CTX_LINKCLOSE,
        payload = TokenCrypto(TestVectors.crypto).encryptWithDerivedKey(body, link.derivedKey!!),
    )
    // ---------------------------------------------------------------------
    // 2026-12 spec-conformance fixes: §10.4 ADV retries, §10.5 0xFE,
    // §10.8 full proof, §10.2 step 6 per-link sdu, §11.1 Resource-form
    // REQUEST, §11.5 RECEIVING, §10.9 RCL on rejected ADV.
    // ---------------------------------------------------------------------

    private val tc = TokenCrypto(TestVectors.crypto)

    private suspend fun linkPacket(link: Link, ctx: Int, body: ByteArray, encrypt: Boolean = true) =
        parsePacket(buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_DATA,
            destHash   = link.linkId!!,
            context    = ctx,
            payload    = if (encrypt) tc.encryptWithDerivedKey(body, link.derivedKey!!) else body,
        ))!!

    private fun prfPacket(link: Link, hash: ByteArray, proof: ByteArray) = parsePacket(buildPacket(
        destType   = DEST_LINK,
        packetType = PACKET_PROOF,
        destHash   = link.linkId!!,
        context    = CTX_RESOURCE_PRF,
        payload    = hash + proof,
    ))!!

    private suspend fun decodeAdv(link: Link, raw: ByteArray): Map<*, *> =
        MessagePack.decode(tc.decryptWithDerivedKey(parsePacket(raw)!!.payload, link.derivedKey!!)) as Map<*, *>

    private fun ctxOf(raw: ByteArray) = parsePacket(raw)!!.context

    @Test fun `PRF with the right hash but a wrong proof is ignored - section 10_8`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        val payload = ByteArray(1_500) { (it % 251).toByte() }
        val send = async { session.sendResource(payload, idleTimeoutMs = 30_000) }
        testScheduler.runCurrent()
        val h = decodeAdv(link, sent.first())["h"] as ByteArray

        session.handlePacket(prfPacket(link, h, ByteArray(32) { 0x5A }))
        testScheduler.runCurrent()
        assertTrue(!send.isCompleted, "§10.8: proof[32:] must equal expected_proof, not just the hash prefix")

        // expected_proof = SHA256(plaintext || hash), computed independently.
        session.handlePacket(prfPacket(link, h, TestVectors.crypto.sha256(payload + h)))
        testScheduler.runCurrent()
        assertEquals(true, send.await())
    }

    @Test fun `ADV is retransmitted MAX_ADV_RETRIES times then the resource is cancelled - section 10_4`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        link.rttSeconds = 0.5   // ADV timeout = 0.5·6 + 1 = 4 s
        val send = async { session.sendResource(ByteArray(1_500), idleTimeoutMs = 600_000) }
        testScheduler.runCurrent()
        assertEquals(1, sent.size)
        testScheduler.advanceTimeBy(3_900); testScheduler.runCurrent()
        assertEquals(1, sent.size, "no retry before rtt·6 + PROCESSING_GRACE")
        testScheduler.advanceTimeBy(200); testScheduler.runCurrent()
        assertEquals(2, sent.size, "first retry after 4 s")
        assertEquals(CTX_RESOURCE_ADV, ctxOf(sent[1]))
        assertTrue(!parsePacket(sent[0])!!.payload.contentEquals(parsePacket(sent[1])!!.payload),
            "a retry is freshly encrypted, so relays don't dedup it away")
        assertContentEquals(decodeAdv(link, sent[0])["h"] as ByteArray, decodeAdv(link, sent[1])["h"] as ByteArray)

        assertEquals(false, send.await(), "no REQ after all retries → cancelled")
        val advs = sent.count { ctxOf(it) == CTX_RESOURCE_ADV }
        assertEquals(1 + Resource.MAX_ADV_RETRIES, advs)
        assertEquals(CTX_RESOURCE_ICL, ctxOf(sent.last()), "§10.9: initiator cancel puts ICL on the wire")
        assertEquals(1, sent.count { ctxOf(it) == CTX_RESOURCE_ICL })
    }

    @Test fun `a RESOURCE_REQ stops ADV retransmits`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        val send = async { session.sendResource(ByteArray(1_500), idleTimeoutMs = 600_000) }
        testScheduler.runCurrent()
        val h = decodeAdv(link, sent.first())["h"] as ByteArray
        // Part-less REQ (flag 0x00, hash, no map hashes) still means "accepted".
        session.handlePacket(linkPacket(link, CTX_RESOURCE_REQ, byteArrayOf(0) + h))
        testScheduler.advanceTimeBy(60_000); testScheduler.runCurrent()
        assertEquals(1, sent.count { ctxOf(it) == CTX_RESOURCE_ADV }, "no ADV retry once a REQ arrived")
        send.cancel()
    }

    @Test fun `HASHMAP_IS_EMPTY REQ is answered with HMU segment 0 - section 10_5`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        val payload = ByteArray(60_000) { (it % 251).toByte() }
        val send = async { session.sendResource(payload, idleTimeoutMs = 600_000) }
        testScheduler.runCurrent()
        val adv = decodeAdv(link, sent.first())
        val h = adv["h"] as ByteArray
        val m = adv["m"] as ByteArray
        // 0xFE || resource_hash — no last_map_hash, no parts.
        val before = sent.size
        session.handlePacket(linkPacket(link, CTX_RESOURCE_REQ, byteArrayOf(0xFE.toByte()) + h))
        testScheduler.runCurrent()
        val emitted = sent.drop(before)
        assertEquals(1, emitted.size, "only the HMU — a 0xFE REQ requests no parts")
        val hmu = parsePacket(emitted.single())!!
        assertEquals(io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_HMU, hmu.context)
        val body = tc.decryptWithDerivedKey(hmu.payload, link.derivedKey!!)
        assertContentEquals(h, body.copyOfRange(0, 32))
        val pair = MessagePack.decode(body.copyOfRange(32, body.size)) as List<*>
        assertEquals(0, (pair[0] as Number).toInt(), "segment 0")
        assertContentEquals(m, pair[1] as ByteArray, "segment 0 is the first HASHMAP_MAX_LEN map hashes")
        send.cancel()
    }

    @Test fun `sendResource sizes parts from the link MTU - section 10_2 step 6`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        link.mtu = 1064
        val payload = ByteArray(5_000) { (it % 251).toByte() }
        val send = async { session.sendResource(payload, idleTimeoutMs = 600_000) }
        testScheduler.runCurrent()
        val adv = decodeAdv(link, sent.first())
        val h = adv["h"] as ByteArray
        val before = sent.size
        session.handlePacket(linkPacket(link, CTX_RESOURCE_REQ, byteArrayOf(0) + h + (adv["m"] as ByteArray)))
        testScheduler.runCurrent()
        val parts = sent.drop(before).map { parsePacket(it)!!.payload }
        assertEquals((adv["n"] as Number).toInt(), parts.size)
        assertTrue(parts.dropLast(1).all { it.size == 1028 }, "sdu = 1064 − 35 − 1 = 1028")
        send.cancel()
    }

    @Test fun `request larger than link mdu is sent as a Resource with u flag and q = SHA-256 of packed request`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        val pathHash = ByteArray(16) { (it + 3).toByte() }
        // Propagation /get round 2 shape: 20 wanted ids → well over 431 B.
        val wants = List(20) { i -> ByteArray(32) { (i + it).toByte() } }
        val req = async { session.request(pathHash, listOf(wants, emptyList<ByteArray>(), 1000), timeoutMs = 30_000) }
        testScheduler.runCurrent()

        assertEquals(1, sent.size)
        assertEquals(CTX_RESOURCE_ADV, ctxOf(sent[0]), "§11.1: > link.mdu → Resource, not one REQUEST packet")
        assertTrue(sent.none { ctxOf(it) == CTX_REQUEST })
        val adv = decodeAdv(link, sent[0])
        val flags = (adv["f"] as Number).toInt()
        assertEquals(0x08, flags and 0x18, "§10.4: u set, p clear on a request body")
        val q = adv["q"] as ByteArray
        val h = adv["h"] as ByteArray

        // Pull every part, reassemble with the plain receiver, and check q
        // against SHA-256 of the reassembled packed request (§11.1).
        val before = sent.size
        session.handlePacket(linkPacket(link, CTX_RESOURCE_REQ, byteArrayOf(0) + h + (adv["m"] as ByteArray)))
        testScheduler.runCurrent()
        val parsedAdv = ResourceAdvertisement.parse(
            tc.decryptWithDerivedKey(parsePacket(sent[0])!!.payload, link.derivedKey!!), link.linkId!!,
        )
        val r = Resource(parsedAdv, tc, link.derivedKey!!)
        for (raw in sent.drop(before)) assertTrue(r.receivePart(parsePacket(raw)!!.payload, TestVectors.crypto))
        val packed = r.assemble(TestVectors.crypto)
        assertContentEquals(TestVectors.crypto.sha256(packed).copyOfRange(0, 16), q)
        val env = MessagePack.decode(packed) as List<*>
        assertContentEquals(pathHash, env[1] as ByteArray)
        assertEquals(3, (env[2] as List<*>).size, "data encoded once, as a list")

        // Proof → request delivered; RESPONSE keyed on q resolves it.
        session.handlePacket(prfPacket(link, h, TestVectors.crypto.sha256(packed + h)))
        testScheduler.runCurrent()
        session.handlePacket(linkPacket(link, CTX_RESPONSE,
            MessagePack.encode(listOf<Any?>(q, "ok".encodeToByteArray()))))
        testScheduler.runCurrent()
        assertEquals("ok", req.await()?.decodeToString())
    }

    @Test fun `request that fits link mdu stays a single REQUEST packet`() = runTest {
        val (session, _, sent) = newActiveLinkSession()
        val req = async { session.request(ByteArray(16), ByteArray(300), timeoutMs = 1_000) }
        testScheduler.runCurrent()
        assertEquals(CTX_REQUEST, ctxOf(sent.single()))
        req.await()
    }

    @Test fun `response timeout stops once a response Resource is arriving - section 11_5`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        val req = async { session.request(ByteArray(16) { 1 }, null, timeoutMs = 1_000) }
        testScheduler.runCurrent()
        val rid = expectedRequestIdOf(sent.first(), link)
        val body = ByteArray(2_500) { (it % 251).toByte() }
        val out = Resource.buildOutbound(
            plain = MessagePack.encode(listOf<Any?>(rid, body)),
            link = tc, linkKey = link.derivedKey!!, linkId = link.linkId!!, crypto = TestVectors.crypto,
            requestId = rid, isResponse = true,
        ).single()
        assertTrue(out.chunks.size >= 4)
        testScheduler.advanceTimeBy(800)
        session.handlePacket(linkPacket(link, CTX_RESOURCE_ADV, out.advBodyCipher, encrypt = false))
        // Drip parts slower than the 1 s request timeout overall, but
        // with progress inside every window.
        for (chunk in out.chunks) {
            testScheduler.advanceTimeBy(700)
            assertTrue(!req.isCompleted, "must not time out while parts keep arriving")
            session.handlePacket(linkPacket(link, CTX_RESOURCE, chunk, encrypt = false))
        }
        testScheduler.runCurrent()
        assertContentEquals(body, req.await(), "response delivered well past timeoutMs")
    }

    @Test fun `stalled response Resource is bounded by the receiver stall watchdog not the request timeout`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        session.startKeepalive(backgroundScope)   // attaches the inbound-resource watchdog scope
        val req = async { session.request(ByteArray(16) { 2 }, null, timeoutMs = 1_000) }
        testScheduler.runCurrent()
        val rid = expectedRequestIdOf(sent.first(), link)
        val out = Resource.buildOutbound(
            plain = MessagePack.encode(listOf<Any?>(rid, ByteArray(3_000))),
            link = tc, linkKey = link.derivedKey!!, linkId = link.linkId!!, crypto = TestVectors.crypto,
            requestId = rid, isResponse = true,
        ).single()
        session.handlePacket(linkPacket(link, CTX_RESOURCE_ADV, out.advBodyCipher, encrypt = false))
        // No parts ever arrive. Well past the 1 s request timeout the
        // receive is still governed by the stall watchdog (§11.5 RECEIVING)…
        testScheduler.advanceTimeBy(10_000); testScheduler.runCurrent()
        assertTrue(!req.isCompleted, "RECEIVING: the request timeout no longer applies")
        // …which eventually abandons it and releases the caller.
        testScheduler.advanceTimeBy(20 * 60_000L); testScheduler.runCurrent()
        assertTrue(req.isCompleted, "the stall watchdog bounds the wait")
        assertTrue(sent.any { parsePacket(it)!!.context == CTX_RESOURCE_RCL }, "abandon sends RCL (§10.9)")
        session.dispose()
    }

    @Test fun `response wait still times out when nothing arrives`() = runTest {
        val (session, _, _) = newActiveLinkSession()
        val req = async { session.request(ByteArray(16) { 1 }, null, timeoutMs = 1_000) }
        testScheduler.advanceTimeBy(1_100); testScheduler.runCurrent()
        assertTrue(req.isCompleted)
        assertNull(req.await())
    }

    @Test fun `rejected ADV is answered with RESOURCE_RCL carrying its hash - section 10_9`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        val h = ByteArray(32) { (it * 3).toByte() }
        // transferSize over our cap → parse rejects.
        val advBody = MessagePack.encode(mapOf<Any?, Any?>(
            "t" to 100L * 1024 * 1024, "d" to 1024L, "n" to 8, "h" to h,
            "r" to ByteArray(4), "o" to h, "i" to 1, "l" to 1, "f" to 0x01, "q" to null,
            "m" to ByteArray(8 * 4),
        ))
        session.handlePacket(linkPacket(link, CTX_RESOURCE_ADV, advBody))
        testScheduler.runCurrent()
        val rcl = parsePacket(sent.single())!!
        assertEquals(CTX_RESOURCE_RCL, rcl.context)
        assertContentEquals(h, tc.decryptWithDerivedKey(rcl.payload, link.derivedKey!!))
    }

    @Test fun `empty-m ADV makes the receiver send a 0xFE REQ with no last hash and no parts`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        val out = Resource.buildOutbound(
            plain = ByteArray(40_000) { (it % 251).toByte() },
            link = tc, linkKey = link.derivedKey!!, linkId = link.linkId!!, crypto = TestVectors.crypto,
            linkMdu = 200,   // force the §10.4 empty-m fallback
        ).single()
        session.handlePacket(linkPacket(link, CTX_RESOURCE_ADV, out.advBodyCipher, encrypt = false))
        testScheduler.runCurrent()
        val req = parsePacket(sent.single())!!
        assertEquals(CTX_RESOURCE_REQ, req.context)
        val body = tc.decryptWithDerivedKey(req.payload, link.derivedKey!!)
        assertEquals(1 + 32, body.size, "flag + resource_hash only")
        assertEquals(0xFE, body[0].toInt() and 0xFF)
        assertContentEquals(out.advertisement.hash, body.copyOfRange(1, 33))
    }

    @Test fun `ADV retransmit for the resource in progress does not restart it`() = runTest {
        val (session, link, sent) = newActiveLinkSession()
        val out = Resource.buildOutbound(
            plain = ByteArray(3_000) { (it % 251).toByte() },
            link = tc, linkKey = link.derivedKey!!, linkId = link.linkId!!, crypto = TestVectors.crypto,
        ).single()
        session.handlePacket(linkPacket(link, CTX_RESOURCE_ADV, out.advBodyPlain))
        testScheduler.runCurrent()
        val reqs = sent.size
        testScheduler.advanceTimeBy(2_000)
        session.handlePacket(linkPacket(link, CTX_RESOURCE_ADV, out.advBodyPlain))
        testScheduler.runCurrent()
        assertEquals(reqs, sent.size, "duplicate ADV ignored, no fresh REQ burst")
        for (c in out.chunks) session.handlePacket(linkPacket(link, CTX_RESOURCE, c, encrypt = false))
        testScheduler.runCurrent()
        assertTrue(sent.any { parsePacket(it)!!.context == CTX_RESOURCE_PRF }, "transfer still completes")
    }

    private fun expectedRequestIdOf(sentPacket: ByteArray, @Suppress("UNUSED_PARAMETER") link: Link): ByteArray {
        val parsed = parsePacket(sentPacket)!!
        return kotlinx.coroutines.runBlocking {
            io.github.thatsfguy.reticulum.link.computePacketFullHash(parsed, TestVectors.crypto)
                .copyOfRange(0, 16)
        }
    }

    private data class TestRig(
        val session: LinkSession,
        val link: Link,
        val sentPackets: MutableList<ByteArray>,
    )

    /**
     * Build a LinkSession with a synthetic active link. The link skips the
     * full LRPROOF handshake by setting linkId + derivedKey + state directly
     * (these fields are `internal set` so the test from inside the same
     * module can reach them). The derived key is HKDF over a fixed
     * known input so encryption is deterministic across runs.
     */
    // ---- generic CTX_NONE link DATA (the RRC path) --------------------

    @Test fun `inbound CTX_NONE link DATA is decrypted, delivered to onLinkData, and proofed`() = runTest {
        val received = CompletableDeferred<ByteArray>()
        val (session, link, sentPackets) = newActiveLinkSession(
            onLinkData = { received.complete(it) },
        )
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        val plaintext = "rrc hub frame".encodeToByteArray()
        val packet = buildPacket(
            destType = DEST_LINK,
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = io.github.thatsfguy.reticulum.protocol.CTX_NONE,
            payload = tokenCrypto.encryptWithDerivedKey(plaintext, link.derivedKey!!),
        )
        session.handlePacket(parsePacket(packet)!!)

        assertContentEquals(plaintext, received.await(), "onLinkData must get the decrypted plaintext")
        // Exactly one §6.5 receipt: PACKET_PROOF, CTX_NONE, 96-byte payload.
        assertEquals(1, sentPackets.size, "one PROOF receipt expected")
        val proof = parsePacket(sentPackets[0])!!
        assertEquals(PACKET_PROOF, proof.packetType)
        assertEquals(96, proof.payload.size, "explicit §6.5.1 proof is hash(32)+sig(64)")
        assertContentEquals(link.linkId, proof.destHash)
        // §6.5.1: signed with the LINK's key (the responder checks it
        // against the Ed25519 pub from the LINKREQUEST), issue #68.
        val hash = proof.payload.copyOfRange(0, 32)
        val sig = proof.payload.copyOfRange(32, 96)
        assertTrue(
            TestVectors.crypto.ed25519Verify(sig, hash, link.ourSigPub!!),
            "link DATA proof must verify against the link's own signing key",
        )
    }

    @Test fun `sendData emits encrypted CTX_NONE link DATA addressed to the link_id`() = runTest {
        val (session, link, sentPackets) = newActiveLinkSession()
        val plaintext = "outbound rrc frame".encodeToByteArray()
        session.sendData(plaintext)

        assertEquals(1, sentPackets.size)
        val parsed = parsePacket(sentPackets[0])!!
        assertEquals(PACKET_DATA, parsed.packetType)
        assertEquals(io.github.thatsfguy.reticulum.protocol.CTX_NONE, parsed.context)
        assertContentEquals(link.linkId, parsed.destHash)
        val tokenCrypto = TokenCrypto(TestVectors.crypto)
        assertContentEquals(
            plaintext,
            tokenCrypto.decryptWithDerivedKey(parsed.payload, link.derivedKey!!),
        )
    }

    private fun TestScope.newActiveLinkSession(
        onLinkData: (suspend (ByteArray) -> Unit)? = null,
        clock: () -> Long = { 1_700_000_000_000L },
    ): TestRig {
        val sentPackets = mutableListOf<ByteArray>()
        val crypto = TestVectors.crypto

        val link = Link(crypto)
        link.linkId = ByteArray(16) { (it + 0xa0).toByte() }
        // Use a fixed pseudo-shared-secret so the test is reproducible.
        // Real link uses ECDH(ourEph, peerEph). For tests we just need a
        // consistent 32 input to HKDF.
        val pseudoShared = ByteArray(32) { (it + 0xc0).toByte() }
        // Compute HKDF synchronously via runBlocking — wraps the suspend
        // call so the test setup isn't itself a coroutine.
        link.derivedKey = kotlinx.coroutines.runBlocking {
            crypto.hkdfDerive(pseudoShared, link.linkId!!, ByteArray(0), 64)
        }
        link.state = LinkState.ACTIVE
        // Initiator-style ephemeral signing key, as Link.createInitiator makes.
        link.ourSigPriv = crypto.generateEd25519PrivateKey()
        link.ourSigPub = crypto.ed25519PublicKey(link.ourSigPriv!!)

        val session = LinkSession(
            link = link,
            crypto = crypto,
            sender = { packet -> sentPackets.add(packet) },
            nowMs = clock,
            logger = { },
            onLinkData = onLinkData,
        )
        return TestRig(session, link, sentPackets)
    }
}
