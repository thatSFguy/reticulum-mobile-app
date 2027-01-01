package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.codec.MessagePack
import io.github.thatsfguy.reticulum.crypto.CryptoProvider
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.link.Link
import io.github.thatsfguy.reticulum.link.LinkState
import io.github.thatsfguy.reticulum.link.computePacketFullHash
import io.github.thatsfguy.reticulum.protocol.parsePacket
import io.github.thatsfguy.reticulum.protocol.CTX_LINKCLOSE
import io.github.thatsfguy.reticulum.protocol.CTX_LRPROOF
import io.github.thatsfguy.reticulum.protocol.CTX_LRRTT
import io.github.thatsfguy.reticulum.protocol.CTX_NONE
import io.github.thatsfguy.reticulum.protocol.CTX_REQUEST
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ADV
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_HMU
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_ICL
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_PRF
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_RCL
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_REQ
import io.github.thatsfguy.reticulum.protocol.CTX_RESPONSE
import io.github.thatsfguy.reticulum.protocol.DEST_LINK
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.PACKET_PROOF
import io.github.thatsfguy.reticulum.protocol.Packet
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.resource.Resource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.math.max
import kotlin.math.min

/**
 * Common surface used by the engine pump to dispatch incoming packets to
 * either the initiator-side ([LinkSession]) or responder-side
 * ([io.github.thatsfguy.reticulum.engine.ResponderLinkSession]) driver
 * for an active link, keyed in the engine by link_id hex.
 */
interface LinkPump {
    /** Inbound packet plus the link-layer rssi sidecar from the
     *  transport that delivered it (BLE / BT Classic populate it from
     *  the RNode's CMD_STAT_RSSI frame; TCP is null). The responder
     *  session uses both [Packet.hops] and rssi to attach link-quality
     *  metadata to each saved incoming LXMF message. */
    suspend fun handlePacket(pkt: Packet, rssi: Int? = null, meshHops: Int? = null)

    /** Release any resources held by the session — e.g. cancel the
     *  initiator-side KEEPALIVE loop (§6.7). Idempotent. Default is
     *  no-op so existing implementations don't break, but the engine
     *  should call this at every removal site to guarantee resource
     *  cleanup even on paths where parent-scope cancellation hasn't
     *  fired yet (e.g. `activeSessions.clear()` on identity reset). */
    fun dispose() {}
}

/** SPEC §6.7.1 `KEEPALIVE_MIN` / `KEEPALIVE_MAX`, in ms. */
private const val KEEPALIVE_MIN_MS = 5_000L
private const val KEEPALIVE_MAX_MS = 360_000L

/** Longest single sleep in the keepalive loop, so a wall-clock jump
 *  (phone asleep) is noticed within this long of waking. */
private const val KEEPALIVE_RECHECK_MS = 30_000L

/** Fails a [LinkSession.request] wait when the link closes under it. */
internal class LinkClosedException(reason: String) : Exception(reason)

/** SPEC §6.7.2 STALE → CLOSED grace: any inbound link packet within
 *  this window returns a stale link to ACTIVE. */
private const val STALE_GRACE_MS = 5_000L
/** How often an idle wait looks for activity (see awaitWithIdleWindow). */
private const val IDLE_CHECK_STEP_MS = 1_000L

/**
 * Initiator-side driver for a single Reticulum Link, plus the simple
 * REQUEST/RESPONSE flow NomadNet uses to serve micron pages.
 *
 * The handshake bytes (LINKREQUEST → LRPROOF → LRRTT) are already covered
 * by the [Link] class. This wraps that with:
 *   - A coroutine-friendly `awaitProof()` that resolves when the engine
 *     pump routes an inbound LRPROOF packet to [handlePacket].
 *   - A `request(pathHash, body)` that wraps the request payload as
 *     msgpack `[timestamp, path_hash(32), params]`, Token-encrypts with
 *     the link's derived key, sends as a PACKET_DATA with context
 *     CTX_REQUEST addressed to link_id, and awaits the matching
 *     CTX_RESPONSE packet.
 *
 * The wire format is taken from microReticulum's Link.cpp + Type.h:
 * REQUEST/RESPONSE are msgpack-wrapped within encrypted Token payloads
 * on an established Link. Pages that fit inside one packet's encrypted
 * MDU (~383 bytes plaintext) round-trip fine; larger pages would need
 * Reticulum Resource fragmentation, which microReticulum stubs out and
 * we don't yet implement either.
 */
class LinkSession internal constructor(
    val link: Link,
    private val crypto: CryptoProvider,
    private val sender: suspend (ByteArray) -> Unit,
    private val nowMs: () -> Long,
    private val logger: (String) -> Unit = {},
    /** Callback for decrypted inbound CTX_NONE link DATA. Set by RRC,
     *  whose hub streams unsolicited DATA; null leaves [handleLinkData]
     *  a no-op so the request/response flows are byte-for-byte
     *  unaffected. */
    private val onLinkData: (suspend (ByteArray) -> Unit)? = null,
    /** Callback for a fully-assembled inbound RNS Resource that is NOT a
     *  REQUEST/RESPONSE reply — an unsolicited Resource pushed on the
     *  link (RRC's §6 large-payload transfer). Set by RRC; null for
     *  request/response-only sessions, where such a Resource falls
     *  through to the normal response-delivery path. */
    private val onResourceData: (suspend (ByteArray) -> Unit)? = null,
    /** Invoked once when the keepalive staleness detector (§6.7) tears
     *  the link down — no inbound traffic for two keepalive windows.
     *  RRC wires this to close its session so the UI stops showing a
     *  dead link as connected. */
    private val onClosed: (suspend (reason: String) -> Unit)? = null,
) : LinkPump {
    private val tokenCrypto = TokenCrypto(crypto)

    private var proofDeferred: CompletableDeferred<ProofResult>? = null

    /** How the most recent delivery proof (link DATA proof or resource
     *  PRF) arrived: Reticulum hops, RSSI and ALN mesh hops. The engine
     *  clears it before a send and saves it on the message once
     *  delivered. One message is in flight per link, so it is not
     *  mixed up between messages. */
    @kotlin.concurrent.Volatile
    var lastReceipt: Receipt? = null

    data class Receipt(val hops: Int, val rssi: Int?, val meshHops: Int?)
    private var responseDeferred: CompletableDeferred<ByteArray>? = null

    /** Outstanding per-packet proof awaiters keyed by the **hex of the
     *  32-byte full packet hash** of an outbound CTX_NONE link DATA we
     *  sent. The responder's PROOF (PACKET_PROOF / DEST_LINK / CTX_NONE,
     *  payload[:32] = full_hash) wakes the matching deferred. Used by
     *  link-delivered LXMF send to confirm delivery (the link analogue
     *  of the opportunistic dest_hash-as-truncated-hash PROOF lookup
     *  the engine pump does for non-link DATA). */
    private val pendingDataProofs = mutableMapOf<String, CompletableDeferred<Boolean>>()

    /** Deferred resolved when the receiver's CTX_RESOURCE_PRF for the
     *  current outbound Resource arrives, or on timeout. The advertised
     *  integrity hash (`adv.h`) is held alongside so the handler can
     *  reject PRFs whose payload[:32] doesn't match — defense against a
     *  PRF leaked from a prior in-flight Resource on the same link.
     *  Only one outbound Resource per session is in flight at a time
     *  for MVP. */
    private var resourcePrfDeferred: CompletableDeferred<Boolean>? = null
    private var pendingResourceHash: ByteArray? = null

    /** §10.2 step 5 `expected_proof` of the segment in flight — a
     *  RESOURCE_PRF is accepted only if its bytes [32:64] equal this
     *  (§10.8, upstream `validate_proof`). */
    private var pendingExpectedProof: ByteArray? = null

    /** Bumped on every [advertiseSegment] — lets the §10.4 ADV watchdog
     *  notice a new segment and reset its retry budget. */
    private var advGeneration = 0

    /** True once a valid RESOURCE_REQ for the current segment arrived
     *  (upstream status ADVERTISED → TRANSFERRING); stops ADV retries. */
    private var reqSeenThisSegment = false

    /** Count of valid RESOURCE_REQs for our outbound Resource — the
     *  progress signal the sender's idle wait watches ([sendResource]
     *  and the Resource-form REQUEST). */
    private var outboundActivity = 0L

    /** Cached chunks for the in-flight outbound Resource, indexed by
     *  the hex of their 4-byte hashmap entry. Used by
     *  [handleResourceReq] (§10.5 pull-style) to look up which payload
     *  bytes to resend when the receiver asks for specific parts.
     *
     *  Cleared in the same `finally` block as [resourcePrfDeferred] /
     *  [pendingResourceHash] so a Resource lifecycle never leaks state
     *  past timeout / PRF / throw. */
    private var pendingResourceChunks: Map<String, ByteArray> = emptyMap()

    /** Segments of the in-flight outbound Resource (§10.11) — one entry
     *  for a single-segment transfer. [sendResource] advertises segment
     *  0, then advances on each segment's CTX_RESOURCE_PRF; the final
     *  segment's PRF resolves [resourcePrfDeferred]. */
    private var outboundSegments: List<Resource.OutboundResource> = emptyList()
    private var outboundSegmentIndex: Int = 0

    /** Full hashmap of the segment currently being advertised — every
     *  4-byte map_hash, not just the ADV window. [handleResourceReq]
     *  uses it to build RESOURCE_HMU continuation windows (§10.7). */
    private var outboundFullHashmap: List<ByteArray> = emptyList()

    /** RESOURCE chunk packets emitted for the current outbound segment.
     *  Capped per segment (see [handleResourceReq]) so a malicious
     *  receiver replaying RESOURCE_REQs cannot drive unbounded chunk
     *  re-transmission. Reset by [advertiseSegment], and also reset
     *  by [handleResourceReq] when the receiver's requestedCount
     *  decreases (a "peer converging" signal — they got some parts
     *  through and now need fewer). */
    private var chunksSentThisSegment = 0

    /** Last RESOURCE_REQ's requestedCount for the current segment.
     *  Used to detect forward progress (strictly-decreasing count)
     *  so a lossy LoRa receiver isn't penalised for needing several
     *  retransmission rounds. Reset by [advertiseSegment] to
     *  `Int.MAX_VALUE` so the first REQ never triggers the reset. */
    private var lastResourceReqCount = Int.MAX_VALUE

    /** Caller-supplied progress callback for the current outbound
     *  Resource. Invoked from [handleResourceReq] with a monotonic
     *  0..100 percent that is the max of two signals:
     *   - the peer's inferred consecutive height from each REQ's
     *     lowest requested slot (delivery-confirmed floor), and
     *   - distinct parts served at least once (wire-upload progress,
     *     ticks per part so the bar moves between REQ rounds).
     *  Plus `bytesSent` (first-time-served ciphertext bytes — a
     *  re-served part does NOT advance, so rate readouts stay honest
     *  during loss recovery) and `totalBytes` (advertised transfer
     *  size across all segments). Highest-seen percent only; cleared
     *  when the Resource completes / fails / cancels. */
    private var pendingResourceProgress: ((percent: Int, bytesSent: Long, totalBytes: Long) -> Unit)? = null
    private var highestProgressPercent = 0

    /** Map-hash hexes served at least once for the CURRENT segment.
     *  Gate for both the served-parts progress signal and the
     *  [resourceBytesServed] accumulator: stall recovery re-serves
     *  parts aggressively on lossy links, and counting raw emissions
     *  would overshoot the bar / inflate the rate. A frozen bar during
     *  re-requests is honest signal. Reset per segment ([advertiseSegment]);
     *  same rule as the webclient's `_served` set (js/resource.js). */
    private var servedPartHexes = HashSet<String>()

    /** First-time-served ciphertext bytes for the whole transfer (across
     *  segments) and the advertised total. Drive the UX rate/ETA. */
    private var resourceBytesServed = 0L
    private var resourceTotalBytes = 0L

    /** Initiator-side KEEPALIVE loop job. Launched by [startKeepalive]
     *  once the link goes ACTIVE; cancelled by [stopKeepalive] (and
     *  implicitly by the parent scope when the engine detaches). Per
     *  SPEC §6.7.1 only the initiator originates KEEPALIVE pings —
     *  responder echoes the pong, which is already handled by
     *  [ResponderLinkSession.handleKeepAlive]. */
    private var keepaliveJob: Job? = null

    /** Inbound-Resource state machine — extracted 2026-05-10 from inline
     *  state+handlers so [ResponderLinkSession] can share it (the
     *  responder used to silently drop every Resource on a peer-initiated
     *  link, breaking the standard LXMF reply pattern of opening a new
     *  outbound link to the client). The lambdas wire this initiator-side
     *  consumer's "complete responseDeferred with the [request_id,
     *  response_data] envelope" semantics. */
    private val resourceReceiver: LinkResourceReceiver = LinkResourceReceiver(
        link = link,
        tokenCrypto = tokenCrypto,
        crypto = crypto,
        sender = sender,
        logger = logger,
        nowMs = nowMs,
        onAssembled = { plain, metadata, requestId ->
            deliverAssembledResourceAsResponse(plain, metadata, requestId)
        },
        onAdvParseFailure = { responseDeferred?.complete(ByteArray(0)) },
    )

    /** 16-byte request_id of the in-flight outbound REQUEST, per spec §11.1
     *  (`SHA-256(packed_request)[:16]`). Set when [request] sends, cleared
     *  when the matching RESPONSE resolves the deferred (or on timeout).
     *  Inbound RESPONSE packets whose msgpack envelope element [0] doesn't
     *  match this id are dropped with a log line — without that check a
     *  misbehaving / colluding transit relay could feed us a stale RESPONSE
     *  from a prior request and we'd accept it as the answer to whatever's
     *  pending now (confused-deputy). Latent today — only one in-flight
     *  request per session — but a real footgun the moment we add link
     *  reuse / partial async sub-fetches. SPEC.md:2120 makes the same
     *  point about Link.handle_response in upstream RNS. */
    private var expectedRequestId: ByteArray? = null

    // ---- Diagnostics (v0.1.49) -----------------------------------------
    // Track inbound activity so a timeout can tell the user WHAT happened
    // vs. just "no packet". The histogram + first/last lets us distinguish:
    //   - silence on link_id     → relay or responder offline
    //   - LRPROOF only, no LRRTT → responder accepted but didn't transition
    //   - resource started, didn't complete → mid-stream drop (TCP bounce)
    private val rxByContext = mutableMapOf<Int, Int>()
    // Why the last inbound RESPONSE was discarded, if one was. Shown in
    // [diagnosticSummary] so a "no body" error says which check failed
    // without needing the log (issue #67).
    private var lastResponseDrop: String? = null
    private var firstRxAt: Long = -1L
    private var lastRxAt: Long = -1L
    // Resource-progress counters now live on [resourceReceiver]; the
    // diagnosticSummary reader below reads them through that.

    /**
     * One-line summary of what happened on this link_id during the wait.
     * Empty string if no traffic at all (so the caller can short-circuit
     * with a tighter "complete silence" message).
     */
    fun diagnosticSummary(): String {
        if (rxByContext.isEmpty()) return ""
        val now = nowMs()
        val firstAge = if (firstRxAt > 0) (now - firstRxAt).coerceAtLeast(0) else 0L
        val lastAge = if (lastRxAt > 0) (now - lastRxAt).coerceAtLeast(0) else 0L
        val ctxParts = rxByContext.entries
            .sortedBy { it.key }
            .joinToString(", ") { (ctx, n) ->
                val name = ctxName(ctx)
                "${name ?: "ctx=0x${ctx.toString(16).padStart(2, '0')}"}×$n"
            }
        val resourceNote = if (resourceReceiver.advParts > 0) {
            ", resource: ${resourceReceiver.chunksReceived}/${resourceReceiver.advParts} parts (${resourceReceiver.advBytes}B advertised)"
        } else ""
        val dropNote = lastResponseDrop?.let { "; dropped: $it" } ?: ""
        return "rx [$ctxParts]; first ${firstAge / 1000}s ago, last ${lastAge / 1000}s ago$resourceNote$dropNote"
    }

    private fun dropResponse(reason: String) {
        logger(reason)
        lastResponseDrop = reason
    }

    private fun handleDataProof(pkt: Packet) {
        // Spec §6.5.1 explicit form: 32-byte packet hash || 64-byte
        // signature, where the signature is Ed25519(packet_hash) under
        // the responder's long-term signing key. RNS.Link.prove_packet
        // (RNS/Link.py:383-394) and our own ResponderLinkSession.send-
        // PacketProof both emit this 96-byte form for link DATA proofs;
        // the implicit (64-byte signature-only) form is for
        // opportunistic DATA on a separate path, not for us here.
        //
        // Without the signature check, ANY on-path observer of the
        // outbound DATA packet (transit relay, RF/BLE/TCP eavesdropper,
        // a malicious public rnsd from the Settings list) could
        // compute the matching hash from wire bytes and forge a PROOF
        // — letting them mark a message "delivered" while silently
        // dropping the original DATA. Security review 2026-05-07 found
        // this vector before any reported exploit; the fix is to
        // verify the signature before accepting.
        //
        // Forged proofs are dropped silently rather than completing
        // the awaiter to false, so the legitimate proof (if it ever
        // arrives) can still resolve the deferred. The 30s
        // sendDataAndAwaitProof timeout handles the "neither real nor
        // forged proof arrives" case.
        if (pkt.payload.size != 96) {
            logger("link DATA proof wrong size (${pkt.payload.size}B, need 96 — spec §6.5.1)")
            return
        }
        val peerSigPub = link.peerLongTermSigPub
        if (peerSigPub == null) {
            logger("link DATA proof rx but peerLongTermSigPub missing — dropping")
            return
        }
        val fullHash = pkt.payload.copyOfRange(0, 32)
        val signature = pkt.payload.copyOfRange(32, 96)
        if (!crypto.ed25519Verify(signature, fullHash, peerSigPub)) {
            logger("link DATA proof sig verify failed — dropping (forged or replay)")
            return
        }
        val hex = fullHash.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        val d = pendingDataProofs.remove(hex)
        if (d != null) {
            d.complete(true)
            logger("✓ link DATA proof for ${hex.take(8)}…")
        } else {
            logger("link DATA proof for ${hex.take(8)}… (no awaiter)")
        }
    }

    private fun ctxName(ctx: Int): String? = when (ctx) {
        CTX_LRPROOF -> "LRPROOF"
        CTX_LRRTT -> "LRRTT"
        CTX_REQUEST -> "REQUEST"
        CTX_RESPONSE -> "RESPONSE"
        CTX_RESOURCE_ADV -> "RESOURCE_ADV"
        CTX_RESOURCE -> "RESOURCE"
        CTX_RESOURCE_HMU -> "RESOURCE_HMU"
        CTX_RESOURCE_PRF -> "RESOURCE_PRF"
        CTX_RESOURCE_ICL -> "RESOURCE_ICL"
        CTX_RESOURCE_RCL -> "RESOURCE_RCL"
        else -> null
    }

    /**
     * Outcome of the initiator-side LRPROOF wait. Distinct from a plain
     * Boolean so callers can tell apart "no packet ever arrived" (Timeout)
     * vs. "a packet arrived but the signature/format was wrong" (Invalid).
     */
    sealed class ProofResult {
        object Timeout : ProofResult()
        data class Validated(val rttSeconds: Double) : ProofResult()
        data class Invalid(val reason: String) : ProofResult()
    }

    /** Suspend until LRPROOF lands on this link or the timeout fires. */
    suspend fun awaitProof(timeoutMs: Long): ProofResult {
        val d = CompletableDeferred<ProofResult>().also { proofDeferred = it }
        return try {
            withTimeout(timeoutMs) { d.await() }
        } catch (_: TimeoutCancellationException) {
            ProofResult.Timeout
        } finally {
            proofDeferred = null
        }
    }

    /**
     * Send a REQUEST packet for [pathHash] and suspend until the matching
     * RESPONSE arrives or [timeoutMs] elapses.
     *
     * Per spec §11.1, [pathHash] must be the **16-byte** truncation of
     * SHA-256 over the path string (e.g. `SHA256("/page/index.mu")[:16]`).
     * Servers key their `request_handlers` dict on this 16-byte hash; a
     * 32-byte hash never matches, and a too-short hash collides too easily.
     *
     * [data] is the request payload as the application sees it — passed
     * directly into envelope element `[2]` and msgpack-encoded ONCE as
     * part of the outer list. Pre-v0.1.53 this was `body: ByteArray`
     * which forced callers to msgpack-encode dicts/lists themselves and
     * pass the bytes; the engine then re-wrapped those bytes as a
     * msgpack `bin`, so server-side handlers (NomadNet `Node.py:109`
     * does `isinstance(data, dict)`, LXMRouter does `isinstance(data, list)`)
     * silently fell through and every form submission / propagation poll
     * lost its payload. Accepted types: `null` (msgpack nil — typical
     * GET), `Map<*,*>` (form posts), `List<*>` (propagation rounds),
     * `ByteArray` (raw application blob), plus any scalar the encoder
     * supports. See `MessagePack.write` for the full list.
     *
     * Returns the raw response body bytes (typically UTF-8 micron text)
     * or null on timeout.
     */
    suspend fun request(
        pathHash: ByteArray,
        data: Any? = null,
        timeoutMs: Long,
    ): ByteArray? {
        check(link.state == LinkState.ACTIVE) { "Link not active (state=${link.state})" }
        require(pathHash.size == 16) {
            "pathHash must be 16 bytes per spec §11.1 (SHA-256(path)[:16]), got ${pathHash.size}"
        }

        val plaintext = MessagePack.encode(listOf(nowMs() / 1000.0, pathHash, data))

        // §11.1: a packed request larger than the link's mdu cannot ride
        // one packet — it goes as a Resource whose ADV carries `u` and
        // `q = request_id`. Propagation `/get` round 2 hits this with as
        // few as ~11 wanted ids (34 B each); one oversized packet would be
        // dropped by every LoRa interface on the path.
        if (plaintext.size > Resource.linkMduForMtu(link.mtu)) {
            return requestAsResource(plaintext, timeoutMs)
        }

        val ciphertext = tokenCrypto.encryptWithDerivedKey(plaintext, link.derivedKey!!)
        // Spec §12.5.2: packets addressed to a link_id MUST set
        // dest_type = LINK so a transit relay's link_table lookup fires.
        // dest_type = SINGLE makes the relay try path_table (which has
        // no entry for the link_id) and silently drop the packet.
        val packet = buildPacket(
            destType = DEST_LINK,
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = CTX_REQUEST,
            payload = ciphertext,
        )

        // Spec §11.2 + upstream RNS Link.handle_request:1286 —
        // server-side `request_id = packet.getTruncatedHash()`, where
        // `getTruncatedHash` hashes the packet's hashable_part:
        //   (flags & 0x0F) || raw[2:]  (HEADER_1)
        //   (flags & 0x0F) || raw[18:] (HEADER_2)
        // truncated to 16 bytes. NOT a hash of the inner plaintext
        // (which is what v0.1.54 incorrectly computed — every page
        // load silently failed because the RESPONSE's request_id never
        // matched). Compute the same hash on our outbound packet so
        // the RESPONSE handler can match.
        val parsedSelf = parsePacket(packet) ?: error("self-parse failed building REQUEST")
        expectedRequestId = computePacketFullHash(parsedSelf, crypto).copyOfRange(0, 16)

        val d = CompletableDeferred<ByteArray>().also { responseDeferred = it }
        // Clear stale metadata from the previous request — only fresh
        // file-response handling should populate this.
        lastResponseMetadata = null
        val markAtSend = resourceReceiver.activityMark
        sender(packet)
        return try {
            awaitResponse(d, timeoutMs, markAtSend)
        } catch (_: LinkClosedException) {
            // §6.7.3: the link closed under the request; return at once.
            null
        } finally {
            responseDeferred = null
            expectedRequestId = null
        }
    }

    /**
     * §11.1 Resource-form REQUEST. `request_id` is the truncated hash of
     * the packed request itself — `SHA-256(packed_request)[:16]`
     * (`RNS/Link.py:616`), NOT a packet hash: there is no single packet to
     * hash. It rides the ADV's `q` with the `u` flag set, and the server
     * echoes it as RESPONSE element [0] (§11.2).
     *
     * Two phases, mirroring upstream `RequestReceipt`: the request
     * Resource must be proved (RESOURCE_PRF) first — that transfer's own
     * ADV retries / REQ progress govern it — and only then does the
     * response wait start, with the full [timeoutMs]
     * (`request_resource_concluded` → `__resource_response_timeout`).
     */
    private suspend fun requestAsResource(packedRequest: ByteArray, timeoutMs: Long): ByteArray? {
        if (resourcePrfDeferred != null) {
            logger("REQUEST needs a Resource but another outbound Resource is in flight — not sent")
            return null
        }
        val requestId = crypto.sha256(packedRequest).copyOfRange(0, 16)
        expectedRequestId = requestId
        // Arm before sending — a fast server can answer as soon as it has
        // assembled the request, possibly before its PRF reaches us.
        val d = CompletableDeferred<ByteArray>().also { responseDeferred = it }
        lastResponseMetadata = null
        val markAtSend = resourceReceiver.activityMark
        logger("REQUEST ${packedRequest.size}B exceeds link mdu — sending as Resource (§11.1)")
        return try {
            val delivered = sendResourceInternal(
                plain = packedRequest,
                requestId = requestId,
                isResponse = false,
                onProgress = null,
                // Upstream passes the request timeout to the request
                // Resource (`RNS/Link.py:617` `timeout = timeout`), so its
                // ADV watchdog waits `timeout + PROCESSING_GRACE`.
                advTimeoutMs = timeoutMs + Resource.PROCESSING_GRACE_MS,
            ) { prf ->
                // Idle-based: give up only when the receiver has gone quiet
                // (no RESOURCE_REQ) for a whole [timeoutMs]; the ADV
                // watchdog separately fails the no-REQ-at-all case.
                awaitWithIdleWindow(prf, timeoutMs, { outboundActivity }) { false }
            }
            if (!delivered) {
                logger("REQUEST resource was not delivered")
                if (d.isCompleted) d.await() else null
            } else {
                awaitResponse(d, timeoutMs, markAtSend)
            }
        } catch (_: LinkClosedException) {
            null
        } finally {
            responseDeferred = null
            expectedRequestId = null
        }
    }

    /**
     * §11.5 response wait. [timeoutMs] bounds the wait for the response
     * to START. Once a response Resource is arriving (upstream
     * `RequestReceipt.RECEIVING`, `RNS/Link.py:1539-1542`) the request
     * timeout no longer applies — the transfer's own progress governs: we
     * keep waiting while parts / hashmap windows keep landing, and while
     * the inbound stall watchdog is alive to abandon a stalled transfer
     * (it releases [d] via `onAdvParseFailure`). Without a watchdog (no
     * scope attached) a whole idle [timeoutMs] window ends the wait.
     */
    private suspend fun awaitResponse(
        d: CompletableDeferred<ByteArray>,
        timeoutMs: Long,
        markAtSend: Long,
    ): ByteArray? {
        var lastMark = markAtSend
        while (true) {
            val r = withTimeoutOrNull(timeoutMs) { d.await() }
            if (r != null) return r
            val mark = resourceReceiver.activityMark
            val progressed = mark != lastMark
            lastMark = mark
            if (progressed) continue
            // No progress this window. Still RECEIVING with a live stall
            // watchdog → it decides; otherwise the request has timed out.
            if (mark != markAtSend && resourceReceiver.isReceiving && resourceReceiver.hasWatchdog) continue
            return null
        }
    }

    /** Await [d], giving up once [windowMs] has passed since the last
     *  change in [activity] (and [keepWaiting] is false). Null on give-up.
     *
     *  The idle time is counted in short steps and restarts at each
     *  change. Checking only at the end of a whole window let a transfer
     *  that stopped early in one window wait out the rest of it plus
     *  another full one: close to twice the limit, about 46 minutes for a
     *  23-minute window on a 13.7 s link. */
    private suspend fun <T : Any> awaitWithIdleWindow(
        d: CompletableDeferred<T>,
        windowMs: Long,
        activity: () -> Long,
        keepWaiting: () -> Boolean,
    ): T? {
        var last = activity()
        var idleMs = 0L
        while (true) {
            val step = minOf(IDLE_CHECK_STEP_MS, windowMs - idleMs).coerceAtLeast(1L)
            val r = withTimeoutOrNull(step) { d.await() }
            if (r != null) return r
            val now = activity()
            if (now != last) {
                last = now
                idleMs = 0L
                continue
            }
            idleMs += step
            if (idleMs < windowMs) continue
            if (!keepWaiting()) return null
            idleMs = 0L
        }
    }

    /**
     * Send a single-segment Resource (§10.2) carrying [plain] over this
     * link and suspend until the receiver answers with CTX_RESOURCE_PRF,
     * or until [idleTimeoutMs] passes with no RESOURCE_REQ from it.
     *
     * The wait is idle-based, like upstream's sender watchdog: every
     * valid RESOURCE_REQ restarts it, so a slow transfer that is still
     * moving is never cancelled for being slow (#71, SPEC §10 "Do not
     * measure the deadline from the first segment"). A receiver that
     * gives up sends RESOURCE_RCL, which ends the wait at once.
     *
     * Used by the engine to deliver LXMF messages whose body exceeds a
     * single packet's MDU — typically image attachments via
     * `packLinkMessage(..., fields = mapOf(6 to imageBytes))`. The wire
     * format matches Sideband + Columba and Python RNS receivers.
     *
     * Pull-style per SPEC §10.5. We send the ADV and then WAIT for the
     * receiver's `CTX_RESOURCE_REQ` listing which 4-byte chunk hashes
     * to transmit. The chunks themselves stay cached in
     * [pendingResourceChunks]; [handleResourceReq] resolves the hash
     * list against that cache and emits the matching CTX_RESOURCE
     * packets back to the link.
     *
     * Pre-v1.1.18 was push-style — we blasted all chunks after the ADV
     * with only `yield()` between them and ignored any incoming REQ.
     * Mobile↔mobile worked because both ends tolerated unsolicited
     * chunks; mobile→Sideband silently failed because upstream RNS
     * drops chunks that arrive before its REQ goes out OR ignores
     * out-of-band chunks entirely. The receiver's REQ never got
     * answered, no chunks arrived in response, PRF never came back,
     * sendResource timed out at ~2 min and the caller dropped the
     * image. See diagnostics 2026-05-13.
     *
     * Mobile→mobile compat is preserved because
     * [LinkResourceReceiver.handleAdvertisement] always fires a single
     * REQ for ALL hashmap entries immediately on ADV receipt —
     * effectively requesting the same set of chunks the old push loop
     * would have sent.
     *
     * Returns true if PRF arrived, false on an idle timeout, a cancel,
     * or if any send threw. False does not necessarily mean the
     * receiver didn't get it — just that we have no confirmation.
     */
    suspend fun sendResource(
        plain: ByteArray,
        idleTimeoutMs: Long,
        /** Optional progress sink. Percent is monotonic 0..100 (see
         *  [pendingResourceProgress] for the two signals it combines);
         *  bytesSent counts each part's ciphertext once (first serve
         *  only), totalBytes is the advertised transfer size. Invoked
         *  per first-time-served part and per REQ round. */
        onProgress: ((percent: Int, bytesSent: Long, totalBytes: Long) -> Unit)? = null,
    ): Boolean = sendResourceInternal(
        plain = plain,
        requestId = null,
        isResponse = false,
        onProgress = onProgress,
    ) { d -> awaitWithIdleWindow(d, idleTimeoutMs, { outboundActivity }) { false } }

    /**
     * Shared body of [sendResource] and the §11.1 Resource-form REQUEST.
     * [await] decides how long to wait for the final RESOURCE_PRF (null =
     * gave up). Alongside it runs the §10.4 advertisement watchdog, which
     * re-sends a segment's ADV when no RESOURCE_REQ arrives and fails the
     * transfer after [Resource.MAX_ADV_RETRIES].
     */
    private suspend fun sendResourceInternal(
        plain: ByteArray,
        requestId: ByteArray?,
        isResponse: Boolean,
        onProgress: ((percent: Int, bytesSent: Long, totalBytes: Long) -> Unit)?,
        /** ADV watchdog interval; null = upstream default
         *  `link.rtt × TRAFFIC_TIMEOUT_FACTOR + PROCESSING_GRACE`. */
        advTimeoutMs: Long? = null,
        await: suspend (CompletableDeferred<Boolean>) -> Boolean?,
    ): Boolean {
        check(link.state == LinkState.ACTIVE) { "Link not active (state=${link.state})" }
        check(resourcePrfDeferred == null) {
            "another Resource is already in flight on this link"
        }

        // §10.2 step 6: part size from the link's negotiated MTU, and the
        // §10.4 ADV fit from its instance mdu — never the fixed 464/431.
        val segments = Resource.buildOutbound(
            plain      = plain,
            link       = tokenCrypto,
            linkKey    = link.derivedKey!!,
            linkId     = link.linkId!!,
            crypto     = crypto,
            requestId  = requestId,
            sdu        = Resource.sduForMtu(link.mtu),
            isResponse = isResponse,
            linkMdu    = Resource.linkMduForMtu(link.mtu),
        )

        // Arm the awaiter BEFORE the first send so a very fast PRF can't
        // arrive before the deferred exists. For a multi-segment transfer
        // it resolves only on the FINAL segment's PRF (§10.11).
        val d = CompletableDeferred<Boolean>()
        resourcePrfDeferred = d
        outboundSegments = segments
        pendingResourceProgress = onProgress
        highestProgressPercent = 0
        resourceBytesServed = 0L
        resourceTotalBytes = segments.sumOf { it.advertisement.transferSize }
        // Emit a 0% before the first REQ so the UI can show "0%"
        // immediately on send-start rather than wait for the first
        // peer round-trip. Sender knows total parts up front.
        onProgress?.invoke(0, 0L, resourceTotalBytes)

        var delivered = false
        // Keep the CPU awake while we wait: the ADV watchdog and the idle
        // wait are delay()s, which stop while the phone sleeps (#71).
        TransferKeepAwake.begin()
        try {
            advertiseSegment(0)
            val result = coroutineScope {
                val advWatchdog = launch { runAdvWatchdog(d, advTimeoutMs) }
                try { await(d) } finally { advWatchdog.cancel() }
            }
            if (result == null) {
                // §10.9: we're the initiator giving up — put a RESOURCE_ICL
                // on the wire so the receiver abandons its half immediately
                // instead of grinding through its own retransmit watchdog.
                sendResourceIcl()
                return false
            }
            delivered = result
            return delivered
        } finally {
            // On clean delivery report 100% so the UI snaps to the
            // final state immediately, not on whatever stale REQ
            // count happened to be last seen. Skip on failure paths
            // — leaving the last partial percent visible is honest.
            if (delivered) onProgress?.invoke(100, resourceTotalBytes, resourceTotalBytes)
            TransferKeepAwake.end()
            resourcePrfDeferred = null
            pendingResourceHash = null
            pendingExpectedProof = null
            pendingResourceChunks = emptyMap()
            outboundSegments = emptyList()
            outboundSegmentIndex = 0
            outboundFullHashmap = emptyList()
            pendingResourceProgress = null
            highestProgressPercent = 0
            servedPartHexes = HashSet()
            resourceBytesServed = 0L
            resourceTotalBytes = 0L
        }
    }

    /**
     * §10.4 advertisement watchdog — upstream `Resource.__watchdog_job`
     * ADVERTISED branch (`RNS/Resource.py:589-607`). After each ADV send,
     * wait `link.rtt × TRAFFIC_TIMEOUT_FACTOR + PROCESSING_GRACE`; if no
     * RESOURCE_REQ for the segment arrived, re-send the ADV (freshly
     * encrypted), up to [Resource.MAX_ADV_RETRIES] times, then cancel the
     * transfer with RESOURCE_ICL (§10.9). Each newly advertised segment
     * (§10.11) gets a fresh retry budget.
     */
    private suspend fun runAdvWatchdog(d: CompletableDeferred<Boolean>, advTimeoutMs: Long?) {
        var generation = advGeneration
        var retriesLeft = Resource.MAX_ADV_RETRIES
        while (!d.isCompleted) {
            delay(advTimeoutMs ?: Resource.advRetryIntervalMs(link.rttSeconds))
            if (d.isCompleted) return
            if (advGeneration != generation) {
                // A new segment was advertised meanwhile — new budget.
                generation = advGeneration
                retriesLeft = Resource.MAX_ADV_RETRIES
                continue
            }
            if (reqSeenThisSegment) continue  // TRANSFERRING: REQs drive it now
            if (retriesLeft <= 0) {
                logger("RESOURCE transfer timeout after sending advertisement — cancelling")
                sendResourceIcl()
                d.complete(false)
                return
            }
            retriesLeft--
            val seg = outboundSegments.getOrNull(outboundSegmentIndex) ?: return
            logger(
                "→ RESOURCE_ADV retry (${Resource.MAX_ADV_RETRIES - retriesLeft}/" +
                    "${Resource.MAX_ADV_RETRIES}) — no part requests received"
            )
            runCatching { sendAdvPacket(seg) }
                .onFailure { logger("RESOURCE_ADV retry send failed: ${it.message}") }
        }
    }

    /**
     * Advertise outbound segment [idx] (§10.4 / §10.11): wire up the
     * per-segment chunk lookup + full hashmap, then send its
     * CTX_RESOURCE_ADV. The ADV carries only the first HASHMAP_MAX_LEN
     * window of the hashmap; [handleResourceReq] streams the rest as
     * RESOURCE_HMU packets when the receiver exhausts each window.
     */
    private suspend fun advertiseSegment(idx: Int) {
        val seg = outboundSegments[idx]
        outboundSegmentIndex = idx
        chunksSentThisSegment = 0
        lastResourceReqCount = Int.MAX_VALUE
        // Map hashes are per-segment (4-byte, collision-prone across
        // segments) — the served-set must not bleed between segments.
        // [resourceBytesServed] intentionally carries across: it tracks
        // the whole transfer for the rate readout.
        servedPartHexes = HashSet()
        // hex-keyed because ByteArray has no value-based hashCode/equals.
        val lookup = HashMap<String, ByteArray>(seg.chunks.size)
        seg.fullHashmap.forEachIndexed { i, h -> lookup[h.toHexLower()] = seg.chunks[i] }
        pendingResourceChunks = lookup
        pendingResourceHash = seg.advertisement.hash
        pendingExpectedProof = seg.expectedProof
        outboundFullHashmap = seg.fullHashmap
        reqSeenThisSegment = false
        advGeneration++

        sendAdvPacket(seg)
        logger(
            "→ RESOURCE_ADV segment ${idx + 1}/${outboundSegments.size}, " +
                "${seg.chunks.size} parts, ${seg.advertisement.transferSize}B — awaiting REQ"
        )
    }

    /** Send [seg]'s advertisement. Encrypted per send (fresh IV), so an
     *  ADV retransmit is a distinct packet a relay won't dedup away. */
    private suspend fun sendAdvPacket(seg: Resource.OutboundResource) {
        sender(
            buildPacket(
                destType   = DEST_LINK,
                packetType = PACKET_DATA,
                destHash   = link.linkId!!,
                context    = CTX_RESOURCE_ADV,
                payload    = tokenCrypto.encryptWithDerivedKey(seg.advBodyPlain, link.derivedKey!!),
            )
        )
    }

    /**
     * Inbound CTX_RESOURCE_REQ for an outbound Resource we're sending.
     * §10.5 body layout (Token-encrypted with the link's derived key):
     *   exhausted_flag(1) || [last_map_hash(4) if exhausted]
     *     || resource_hash(32) || N × map_hash(4)
     *
     * For each 4-byte `map_hash` look up the matching chunk in
     * [pendingResourceChunks] and emit a CTX_RESOURCE packet. Unknown
     * hashes (stale REQ from a prior segment, etc.) are logged and
     * skipped — never crash, never resend the wrong bytes.
     *
     * `exhausted_flag = 0xFF` (HASHMAP_IS_EXHAUSTED) means the receiver
     * has consumed every map_hash it knows and needs the next hashmap
     * window — we answer with a RESOURCE_HMU (§10.7). `0x00` means the
     * current window still has parts to request.
     */
    private suspend fun handleResourceReq(pkt: Packet) {
        val lookup = pendingResourceChunks
        val expected = pendingResourceHash
        if (lookup.isEmpty() || expected == null) {
            logger("RESOURCE_REQ arrived with no in-flight outbound resource — ignoring")
            return
        }

        val plain = runCatching {
            tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
        }.onFailure { logger("RESOURCE_REQ decrypt failed: ${it.message}") }
            .getOrNull() ?: return

        if (plain.isEmpty()) {
            logger("RESOURCE_REQ body empty")
            return
        }
        val flag = plain[0].toInt() and 0xFF
        val exhausted = flag == Resource.HASHMAP_IS_EXHAUSTED
        // §10.5 RNS ≥ 1.6: 0xFE = our ADV went out with an empty `m`;
        // no last_map_hash, no parts — answer with hashmap segment 0.
        val hashmapEmpty = flag == Resource.HASHMAP_IS_EMPTY
        var off = 1
        var lastMapHash: ByteArray? = null
        if (exhausted) {
            if (plain.size < 1 + 4 + 32) {
                logger("RESOURCE_REQ exhausted body too small (${plain.size}B, need ≥37)")
                return
            }
            lastMapHash = plain.copyOfRange(1, 5)
            off = 5
        }
        if (plain.size < off + 32) {
            logger("RESOURCE_REQ body too small (${plain.size}B)")
            return
        }
        val advHash = plain.copyOfRange(off, off + 32)
        off += 32
        if (!advHash.contentEquals(expected)) {
            logger("RESOURCE_REQ adv hash mismatch — ignoring (likely stale REQ from prior segment)")
            return
        }
        reqSeenThisSegment = true
        outboundActivity++

        val hashmapBytes = plain.copyOfRange(off, plain.size)
        if (hashmapBytes.size % 4 != 0) {
            logger("RESOURCE_REQ hashmap size ${hashmapBytes.size} not multiple of 4 — malformed")
            return
        }
        val requestedCount = hashmapBytes.size / 4
        logger(
            "← RESOURCE_REQ for $requestedCount parts" +
                (if (exhausted) " (exhausted — HMU needed)" else "")
        )

        // UX: derive monotonic 0..100 progress by inferring the peer's
        // `consecutive_height` from the LOWEST slot index they REQ'd.
        // Per `RNS/Resource.py:865` (nextRequestBatch starts from
        // search_start = consecutive_completed_height), the lowest
        // map_hash in the REQ corresponds to peer's first missing
        // slot — so peer has slots [0, lowest_idx) filled.
        //
        // The old shortcut `(N - requestedCount) / N` looked simpler
        // but only works when the receiver REQs for ALL missing parts
        // at once (legacy fixed-window=96). With v1.2.23's windowed
        // REQ (4 → 10 max), the receiver asks for just `window`
        // parts at a time, so `requestedCount` is the BURST size, not
        // the missing-set size — that bug surfaced as the bubble
        // jumping straight to 80% on the first REQ.
        //
        // Skip exhausted REQs (HMU pulls don't carry slot info we can
        // map to progress).
        val seg = outboundSegments.getOrNull(outboundSegmentIndex)
        if (seg != null && !exhausted && requestedCount > 0) {
            val segParts = seg.chunks.size
            if (segParts > 0) {
                // Find the MINIMUM slot index across all REQ'd hashes — a
                // well-behaved peer sends ordered (lowest-first), but
                // defensively scan the whole REQ. Unknown hashes (stale,
                // off-segment) contribute nothing.
                val fullHashmap = seg.fullHashmap
                var lowestSlot = Int.MAX_VALUE
                for (i in 0 until requestedCount) {
                    val h = hashmapBytes.copyOfRange(i * 4, (i + 1) * 4)
                    val idx = fullHashmap.indexOfFirst { it.contentEquals(h) }
                    if (idx in 0 until lowestSlot) lowestSlot = idx
                }
                if (lowestSlot != Int.MAX_VALUE) {
                    val pct = (lowestSlot * 100 / segParts).coerceIn(0, 99)
                    if (pct > highestProgressPercent) {
                        highestProgressPercent = pct
                        pendingResourceProgress?.invoke(pct, resourceBytesServed, resourceTotalBytes)
                    }
                }
            }
        }

        // Forward-progress signal: when the receiver asks for FEWER
        // parts than the prior REQ, they got some of our previous
        // emissions through and the missing-set is shrinking. Reset
        // the per-segment emission counter so a converging receiver
        // isn't blocked by the 3× cap. On lossy LoRa with ~60% loss
        // it takes 4–6 retransmit rounds to converge — far more than
        // the cap allows. Observed 2026-05-24: 39-part image to
        // Sideband ran REQ 39 → 39 → ~39 → 27 → 15 and the 27/15
        // rounds were refused by the cap, link timed out, image was
        // stripped on opportunistic fallback. The cap remains as a
        // replay-attack defence — a malicious receiver replaying the
        // SAME REQ doesn't decrement the count and still hits the cap.
        if (requestedCount < lastResourceReqCount) {
            if (chunksSentThisSegment > 0) {
                logger(
                    "RESOURCE peer converging ($lastResourceReqCount → $requestedCount parts) " +
                        "— resetting per-segment emission counter"
                )
            }
            chunksSentThisSegment = 0
        }
        lastResourceReqCount = requestedCount

        // SECURITY (audit M2): cap chunk emissions per segment at 3× its
        // part count — covers a full send plus generous lost-part resends,
        // but stops a malicious receiver replaying RESOURCE_REQs from
        // draining our bandwidth with endless re-transmission. Gated by
        // the forward-progress reset above so a legitimate converging
        // receiver isn't penalised.
        val emitCap = (outboundSegments.getOrNull(outboundSegmentIndex)?.chunks?.size ?: 0) * 3
        var sent = 0
        var unknown = 0
        for (i in 0 until requestedCount) {
            if (chunksSentThisSegment >= emitCap) {
                logger("RESOURCE emit cap reached for this segment — ignoring further re-requests")
                break
            }
            val partHash = hashmapBytes.copyOfRange(i * 4, (i + 1) * 4)
            val partHex = partHash.toHexLower()
            val chunk = lookup[partHex]
            if (chunk == null) {
                unknown++
                continue
            }
            sender(
                buildPacket(
                    destType   = DEST_LINK,
                    packetType = PACKET_DATA,
                    destHash   = link.linkId!!,
                    context    = CTX_RESOURCE,
                    payload    = chunk,
                )
            )
            chunksSentThisSegment++
            // Progress UX per first-time-served part. On slow LoRa a
            // REQ round is 5-12+ s apart — without this the bar only
            // moves per round and looks hung in between. Re-serves
            // (loss recovery) intentionally don't tick: the bar and
            // byte counter freeze, which is honest signal that the
            // link is grinding, not progressing.
            if (servedPartHexes.add(partHex)) {
                resourceBytesServed += chunk.size
                val segPartCount = seg?.chunks?.size ?: 0
                if (segPartCount > 0) {
                    val servedPct = (servedPartHexes.size * 100 / segPartCount).coerceIn(0, 99)
                    if (servedPct > highestProgressPercent) highestProgressPercent = servedPct
                }
                pendingResourceProgress?.invoke(
                    highestProgressPercent, resourceBytesServed, resourceTotalBytes,
                )
            }
            yield()
            sent++
        }
        if (unknown > 0) {
            logger("RESOURCE_REQ: $unknown of $requestedCount requested hashes unknown — sent $sent")
        } else {
            logger("→ $sent RESOURCE chunks sent in response to REQ")
        }

        // §10.7: an exhausted REQ also asks for the next hashmap window.
        if (exhausted && lastMapHash != null) {
            runCatching { sendResourceHmuAfter(lastMapHash, advHash) }
                .onFailure { logger("RESOURCE_HMU send failed: ${it.message}") }
        }
        // §10.5 / §10.7: HASHMAP_IS_EMPTY asks for segment 0, no boundary check.
        if (hashmapEmpty) {
            runCatching { sendResourceHmuSegment(0, advHash) }
                .onFailure { logger("RESOURCE_HMU send failed: ${it.message}") }
        }
    }

    /**
     * §10.7 — answer an exhausted RESOURCE_REQ with the next hashmap
     * window. [lastMapHash] is the receiver's last known map_hash; it
     * sits at a HASHMAP_MAX_LEN window boundary. We locate it there,
     * advance to the next window, and emit a RESOURCE_HMU whose body is
     *   resource_hash(32) || msgpack([segment_index, window_bytes])
     */
    private suspend fun sendResourceHmuAfter(lastMapHash: ByteArray, resourceHash: ByteArray) {
        val full = outboundFullHashmap
        val windowLen = Resource.HASHMAP_MAX_LEN
        // last_map_hash is the receiver's last KNOWN map_hash, which lands
        // at index k·HASHMAP_MAX_LEN − 1. Search only those boundary
        // positions — avoids a mis-locate on a distant 4-byte collision.
        val wanted = lastMapHash.toHexLower()
        var boundaryIdx = -1
        var i = windowLen - 1
        while (i < full.size) {
            if (full[i].toHexLower() == wanted) {
                boundaryIdx = i
                break
            }
            i += windowLen
        }
        if (boundaryIdx < 0) {
            logger("RESOURCE_HMU: last_map_hash not at a window boundary — ignoring exhausted REQ")
            return
        }
        val nextStart = boundaryIdx + 1
        if (nextStart >= full.size) {
            logger("RESOURCE_HMU: no further hashmap windows")
            return
        }
        sendResourceHmuSegment(nextStart / windowLen, resourceHash)
    }

    /** Emit RESOURCE_HMU for hashmap window [segmentIndex] (§10.7):
     *  `resource_hash(32) || msgpack([segment_index, window_bytes])`. */
    private suspend fun sendResourceHmuSegment(segmentIndex: Int, resourceHash: ByteArray) {
        val full = outboundFullHashmap
        val windowLen = Resource.HASHMAP_MAX_LEN
        val nextStart = segmentIndex * windowLen
        if (nextStart >= full.size) {
            // Upstream cancels rather than emit an empty continuation.
            logger("RESOURCE_HMU: segment $segmentIndex is past the hashmap — not sent")
            return
        }
        val end = (nextStart + windowLen).coerceAtMost(full.size)
        val windowBytes = ByteArray((end - nextStart) * Resource.MAPHASH_LEN)
        for (j in nextStart until end) {
            full[j].copyInto(windowBytes, (j - nextStart) * Resource.MAPHASH_LEN)
        }
        val body = MessagePack.encode(listOf(segmentIndex, windowBytes))
        val payload = ByteArray(resourceHash.size + body.size).also {
            resourceHash.copyInto(it, 0)
            body.copyInto(it, resourceHash.size)
        }
        val cipher = tokenCrypto.encryptWithDerivedKey(payload, link.derivedKey!!)
        sender(
            buildPacket(
                destType   = DEST_LINK,
                packetType = PACKET_DATA,
                destHash   = link.linkId!!,
                context    = CTX_RESOURCE_HMU,
                payload    = cipher,
            )
        )
        logger("→ RESOURCE_HMU segment $segmentIndex (${end - nextStart} hashes)")
    }

    /** Lower-case hex without allocating a StringBuilder per byte. */
    private fun ByteArray.toHexLower(): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(size * 2)
        for (i in indices) {
            val b = this[i].toInt() and 0xFF
            out[i * 2] = hexChars[b ushr 4]
            out[i * 2 + 1] = hexChars[b and 0x0F]
        }
        return out.concatToString()
    }

    /**
     * Start the initiator-side KEEPALIVE loop per SPEC §6.7.1. Call
     * once after [awaitProof] returns Validated (i.e. the link is
     * ACTIVE). Idempotent — re-arming on an already-running session is
     * a no-op so engine reuse paths don't accidentally spawn duplicate
     * loops.
     *
     * Cadence per SPEC §6.7.1:
     *   keepalive = clamp(rtt × KEEPALIVE_MAX / KEEPALIVE_MAX_RTT,
     *                     [KEEPALIVE_MIN, KEEPALIVE_MAX])
     *             = clamp(rtt × 205.7, [5 s, 360 s])
     *
     * Before the first RTT is measured the link uses the upper bound
     * (360 s). Once `link.rttSeconds` is set by validateProof we
     * recompute and the loop shortens to ~RTT × 205.7 — for a 1 s
     * RTT that's ~205 s, well under the 360 s default.
     *
     * The loop only sends when no inbound traffic has arrived within
     * the keepalive window — every inbound packet that passes through
     * [handlePacket] refreshes [lastRxAt], suppressing the next ping.
     * That makes the loop genuinely idle when the link sees regular
     * traffic and only wakes on stale links, matching upstream's
     * `Link.__watchdog_job` semantics (RNS/Link.py:751-821).
     */
    fun startKeepalive(scope: CoroutineScope) {
        // Wire the inbound-Resource retransmit watchdog onto the same
        // scope (§10 loss recovery) — done before the early-return so it
        // is attached even if the keepalive loop is already running.
        resourceReceiver.attachScope(scope)
        if (keepaliveJob?.isActive == true) return
        keepaliveJob = scope.launch {
            // Self-ping cadence anchor. Upstream RNS Link.__watchdog_job
            // (RNS/Link.py:751-821) gates the next ping on BOTH
            // `last_inbound` AND `last_keepalive_sent` — if the
            // responder's pong is dropped on the return path, last_
            // inbound stays stale forever, and pure-last_inbound logic
            // would spam pings every loop iteration. The fix is to
            // also reset the cadence clock when WE send a ping so
            // there's at most one ping per keepalive interval
            // regardless of pong delivery. Observed on-device 2026-05-13
            // pre-v1.1.22: 30-second ping spam on a Sideband peer
            // whose pongs the transit relay dropped, despite the
            // link genuinely staying alive.
            var lastKeepaliveSentAt = -1L
            while (isActive && link.state == LinkState.ACTIVE) {
                val keepaliveMs = keepaliveIntervalMs()
                // Staleness (§6.7): a healthy link answers our keepalive
                // ping with a pong that refreshes lastRxAt. Two full
                // keepalive windows with NO inbound at all means the link
                // is dead — close it and notify, so a stale link stops
                // showing as connected.
                // §6.7.2: a stale link gets a 5 s grace in which any
                // inbound link packet returns it to ACTIVE; only then is
                // it torn down with a LINKCLOSE.
                if (isStale()) {
                    logger("link stale — no inbound for ${inboundIdleMs() / 1000}s; ${STALE_GRACE_MS / 1000}s grace")
                    delay(STALE_GRACE_MS)
                    if (closeIfStale()) break
                    continue
                }
                val now = nowMs()
                // The effective "last activity" anchor is the LATER of
                // (inbound traffic, our own ping). This lets a healthy
                // link with bidirectional pongs throttle on the pong
                // refresh (good for monitoring), and a lossy-return
                // link still throttle on our own emissions (good for
                // bandwidth).
                val anchorMs = max(lastRxAt, lastKeepaliveSentAt)
                val sinceAnchorMs = if (anchorMs > 0) now - anchorMs else keepaliveMs
                val sleepMs = if (sinceAnchorMs >= keepaliveMs) 0L else keepaliveMs - sinceAnchorMs
                if (sleepMs > 0) {
                    // Sleep in slices of at most 30 s, re-reading the wall
                    // clock each time. `delay` runs on the monotonic clock,
                    // which stops while the phone is asleep (we hold no
                    // wake lock), so one long delay finished its whole
                    // remaining window AFTER wake-up before noticing the
                    // link had gone stale meanwhile (issue #69).
                    delay(min(sleepMs, KEEPALIVE_RECHECK_MS))
                    continue  // re-check after sleep; lastRxAt may have advanced
                }

                // Idle long enough — emit ping. Per §6.7.1 the body is a
                // single bare 0xFF byte, NOT Token-encrypted: RNS pack()
                // puts KEEPALIVE in its not-encrypted branch, and the
                // responder only pongs when `data == bytes([0xFF])`. We
                // previously Token-encrypted it, so upstream RNS peers
                // (Sideband/NomadNet) ignored the ping, never ponged, and
                // our link went stale at 2× the window (live-found vs
                // Sideband 2026-06-24; masked mobile↔mobile because both
                // ends en/decrypted identically — RULE #1). DEST_LINK is
                // mandatory per §12.5.2 so transit relays route via
                // link_table.
                val idleSec = if (lastRxAt > 0) (now - lastRxAt) / 1000 else -1L
                runCatching {
                    val pingPacket = buildPacket(
                        destType   = DEST_LINK,
                        packetType = PACKET_DATA,
                        destHash   = link.linkId!!,
                        context    = io.github.thatsfguy.reticulum.protocol.CTX_KEEPALIVE,
                        payload    = byteArrayOf(0xFF.toByte()),
                    )
                    sender(pingPacket)
                    logger("→ KEEPALIVE ping (last inbound ${idleSec}s ago, cadence ${keepaliveMs / 1000}s)")
                    lastKeepaliveSentAt = nowMs()
                }.onFailure {
                    logger("KEEPALIVE send threw: ${it.message}")
                    // Don't update lastKeepaliveSentAt on failure so the
                    // next iteration retries soon (something's wrong;
                    // a fast retry is better than another full-window
                    // wait).
                }

                // The loop's anchor-based throttle keeps the next ping
                // bounded to at most one per `keepaliveMs` interval,
                // even if no pong arrives to refresh lastRxAt. Sleep a
                // short grace before re-checking so a fast pong (well
                // inside the next window) does observably refresh the
                // anchor before the next idle math runs.
                delay(min(keepaliveMs / 4, 30_000L))
            }
        }
    }

    /**
     * This link's keepalive interval in ms (SPEC §6.7.1,
     * `RNS/Link.py` `__update_keepalive`): `rtt × 205.7` clamped to
     * [5 s, 360 s], or 360 s before the first RTT is measured.
     */
    fun keepaliveIntervalMs(): Long {
        val rtt = link.rttSeconds
        if (rtt <= 0.0) return KEEPALIVE_MAX_MS
        // KEEPALIVE_MAX / KEEPALIVE_MAX_RTT = 360 s / 1.75 s = 205.71…
        val computed = (rtt * 205.7 * 1000.0).toLong()
        return min(max(computed, KEEPALIVE_MIN_MS), KEEPALIVE_MAX_MS)
    }

    /**
     * Wall-clock ms since anything was last heard on this link. The
     * anchor is §6.7.1's `max(last_inbound, last_proof, activated_at)`:
     * [lastRxAt] counts every inbound packet including proofs, and
     * [Link.establishedAtMs] stands in for `activated_at`. Zero when the
     * link has no anchor yet.
     */
    fun inboundIdleMs(now: Long = nowMs()): Long {
        val anchor = max(lastRxAt, link.establishedAtMs)
        return if (anchor > 0) (now - anchor).coerceAtLeast(0) else 0L
    }

    /** True when this ACTIVE link has heard nothing for longer than the
     *  §6.7.2 stale limit (`2 × keepalive`), by the wall clock. */
    fun isStale(): Boolean {
        if (link.state != LinkState.ACTIVE) return false
        if (lastRxAt <= 0 && link.establishedAtMs <= 0) return false
        return inboundIdleMs() > keepaliveIntervalMs() * 2
    }

    /**
     * SPEC §6.7.2 staleness check against the wall clock: with no
     * inbound for `2 × keepalive`, tear the link down (LINKCLOSE, then
     * CLOSED) and fire [onClosed]. Returns true when it closed the link.
     * The keepalive loop calls this after its grace period, and so do
     * the engine's link-reuse paths before trusting a cached ACTIVE
     * link, because the loop can lag behind the clock after the phone
     * sleeps (issue #69).
     */
    suspend fun closeIfStale(): Boolean {
        if (!isStale()) return false
        markDead("link stale — no inbound for ${inboundIdleMs() / 1000}s; closing")
        return true
    }

    /**
     * Tear this link down from our side (§6.7.3 `Link.teardown`): send a
     * LINKCLOSE so the peer drops its half now rather than at its own
     * stale limit, mark it CLOSED, fail anything waiting on it, and fire
     * [onClosed]. Used for stale links and for links the caller has
     * evidence are dead sooner, such as a quiet link that then failed to
     * prove a DATA packet. The keepalive loop sees the state change and
     * exits by itself.
     */
    suspend fun markDead(why: String) {
        if (link.state == LinkState.CLOSED) return
        logger(why)
        sendLinkClose()
        closeLocally("keepalive timeout")
    }

    /** §6.7.3 wire form: DATA, `context = LINKCLOSE (0xFC)`, addressed
     *  to the link_id, body = link_id Token-encrypted with the link key.
     *  Best effort: a failed send still closes our side. */
    private suspend fun sendLinkClose() {
        val linkId = link.linkId ?: return
        val key = link.derivedKey ?: return
        runCatching {
            val packet = buildPacket(
                destType = DEST_LINK,
                packetType = PACKET_DATA,
                destHash = linkId,
                context = CTX_LINKCLOSE,
                payload = tokenCrypto.encryptWithDerivedKey(linkId, key),
            )
            sender(packet)
            logger("→ LINKCLOSE")
        }.onFailure { logger("LINKCLOSE send threw: ${it.message}") }
    }

    /** Mark CLOSED, fail every in-flight wait at once instead of letting
     *  each run to its timeout, and notify [onClosed]. */
    private suspend fun closeLocally(reason: String) {
        link.state = LinkState.CLOSED
        pendingDataProofs.values.toList().forEach { it.complete(false) }
        pendingDataProofs.clear()
        resourcePrfDeferred?.complete(false)
        responseDeferred?.completeExceptionally(LinkClosedException(reason))
        runCatching { onClosed?.invoke(reason) }
    }

    /** Cancel the keepalive loop. Idempotent — safe to call from
     *  link-close cleanup paths even if `startKeepalive` was never
     *  invoked. */
    fun stopKeepalive() {
        keepaliveJob?.cancel()
        keepaliveJob = null
    }

    /** [LinkPump.dispose] override — engines call this at every
     *  removal site so the keepalive loop is cancelled deterministically.
     *  Without this, `activeSessions.clear()` on identity reset would
     *  drop the session reference but the keepalive coroutine would
     *  live on until the parent scope cancels (worst case: never
     *  cancels on app lifetime, sends bogus pings on a dropped link). */
    override fun dispose() {
        stopKeepalive()
    }

    /**
     * Inbound CTX_RESOURCE_PRF for an outbound Resource we sent.
     * §10.8 payload: adv.h(32) || SHA-256(plaintext || adv.h)(32) = 64 bytes.
     *
     * Both halves must match: adv.h against the in-flight segment's hash,
     * and the full proof against the `expected_proof` precomputed at build
     * time (§10.2 step 5). A mismatching PRF leaves the deferred pending
     * so a legitimate one (if it ever arrives) can still resolve it.
     */
    /**
     * §10.9 RESOURCE_RCL — the receiver rejected or aborted the Resource
     * WE are sending. Upstream emits this on advertisement reject, and —
     * since RNS 1.3.9 — on any receiver-side abort while the link is
     * still active. Body is `resource_hash(32)`, Token-encrypted with the
     * link's derived key. On a hash match with the in-flight outbound
     * segment, fail [sendResource]'s awaiter immediately so the caller
     * doesn't burn the full PRF timeout on a transfer the peer has
     * already walked away from.
     */
    private suspend fun handleResourceRcl(pkt: Packet) {
        val expected = pendingResourceHash ?: run {
            logger("RESOURCE_RCL arrived with no in-flight outbound resource — ignoring")
            return
        }
        val plain = runCatching {
            tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
        }.onFailure { logger("RESOURCE_RCL decrypt failed: ${it.message}") }.getOrNull()
            ?: return
        if (plain.size != 32) {
            logger("RESOURCE_RCL body wrong size (${plain.size}B, need 32) — ignoring")
            return
        }
        if (!plain.contentEquals(expected)) {
            logger("RESOURCE_RCL resource hash mismatch — ignoring (likely stale)")
            return
        }
        logger(
            "✗ RESOURCE_RCL — receiver cancelled segment " +
                "${outboundSegmentIndex + 1}/${outboundSegments.size}"
        )
        resourcePrfDeferred?.complete(false)
    }

    /** §10.9 RESOURCE_ICL — initiator cancel for the outbound segment
     *  currently in flight. Best-effort: a failed send only costs the
     *  receiver its own watchdog wait. */
    private suspend fun sendResourceIcl() {
        val hash = pendingResourceHash ?: return
        runCatching {
            val cipher = tokenCrypto.encryptWithDerivedKey(hash, link.derivedKey!!)
            sender(
                buildPacket(
                    destType   = DEST_LINK,
                    packetType = PACKET_DATA,
                    destHash   = link.linkId!!,
                    context    = CTX_RESOURCE_ICL,
                    payload    = cipher,
                )
            )
            logger("→ RESOURCE_ICL (giving up on outbound resource)")
        }.onFailure { logger("RESOURCE_ICL send failed: ${it.message}") }
    }

    private suspend fun handleResourcePrf(pkt: Packet) {
        if (pkt.payload.size != 64) {
            logger("RESOURCE_PRF wrong size (${pkt.payload.size}B, need 64)")
            return
        }
        val advHash = pkt.payload.copyOfRange(0, 32)
        val expected = pendingResourceHash
        if (expected == null) {
            logger("RESOURCE_PRF arrived with no awaiter")
            return
        }
        if (!expected.contentEquals(advHash)) {
            val got = advHash.copyOfRange(0, 4).joinToString("") {
                (it.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
            logger("RESOURCE_PRF adv hash mismatch (got $got…) — ignoring")
            return
        }
        // §10.8: upstream `validate_proof` accepts only
        // `proof_data[32:] == expected_proof` — the hash prefix alone is
        // public (it's in our ADV), so it proves nothing about receipt.
        // A wrong proof is ignored (not failed), as upstream does.
        val expectedProof = pendingExpectedProof
        if (expectedProof == null ||
            !expectedProof.contentEquals(pkt.payload.copyOfRange(32, 64))
        ) {
            logger("RESOURCE_PRF proof does not match expected_proof — ignoring")
            return
        }
        val hashHex = advHash.copyOfRange(0, 4).joinToString("") {
            (it.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
        // §10.11 — proof of segment N triggers segment N+1's advertisement;
        // only the FINAL segment's proof resolves the sendResource awaiter.
        val idx = outboundSegmentIndex
        if (idx + 1 < outboundSegments.size) {
            logger(
                "✓ RESOURCE_PRF segment ${idx + 1}/${outboundSegments.size} " +
                    "for $hashHex… — advertising next"
            )
            runCatching { advertiseSegment(idx + 1) }
                .onFailure { logger("next-segment advertise failed: ${it.message}") }
        } else {
            logger("✓ RESOURCE_PRF for $hashHex…")
            resourcePrfDeferred?.complete(true)
        }
    }

    /**
     * Send a CTX_NONE link DATA packet and suspend until the responder
     * answers with the per-packet PROOF (spec §6.5 implicit form,
     * payload[:32] = SHA-256(hashable_part) of the DATA we sent). Used
     * for link-delivered LXMF — the PROOF is the recipient's "I got it"
     * signal, equivalent in role to the opportunistic-DATA PROOF the
     * engine pump matches by truncated dest_hash.
     *
     * Returns true if the proof arrived within [timeoutMs], false on
     * timeout. False does NOT mean the recipient didn't get it —
     * just that we have no confirmation. Callers can fall back to
     * an opportunistic retransmit.
     */
    suspend fun sendDataAndAwaitProof(plaintext: ByteArray, timeoutMs: Long): Boolean {
        check(link.state == LinkState.ACTIVE) { "Link not active (state=${link.state})" }
        val ciphertext = tokenCrypto.encryptWithDerivedKey(plaintext, link.derivedKey!!)
        val packet = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_DATA,
            destHash   = link.linkId!!,
            context    = io.github.thatsfguy.reticulum.protocol.CTX_NONE,
            payload    = ciphertext,
        )
        val parsed = parsePacket(packet) ?: error("self-parse failed building link DATA")
        val fullHashHex = computePacketFullHash(parsed, crypto)
            .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

        val d = CompletableDeferred<Boolean>()
        pendingDataProofs[fullHashHex] = d
        sender(packet)
        logger("→ link DATA ${plaintext.size}B (fullhash=${fullHashHex.take(8)}…) — awaiting proof")
        return try {
            withTimeout(timeoutMs) { d.await() }
        } catch (_: TimeoutCancellationException) {
            pendingDataProofs.remove(fullHashHex)
            false
        }
    }

    /**
     * Send [plaintext] as encrypted CTX_NONE link DATA, fire-and-forget
     * — no proof await. RRC delivers chat traffic this way; the hub's
     * own §6.5 receipt is matched by [handleDataProof] (or harmlessly
     * logged as "no awaiter"). Use [sendDataAndAwaitProof] instead when
     * delivery confirmation is required.
     */
    suspend fun sendData(plaintext: ByteArray) {
        check(link.state == LinkState.ACTIVE) { "Link not active (state=${link.state})" }
        val ciphertext = tokenCrypto.encryptWithDerivedKey(plaintext, link.derivedKey!!)
        val packet = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_DATA,
            destHash   = link.linkId!!,
            context    = CTX_NONE,
            payload    = ciphertext,
        )
        sender(packet)
        logger("→ link DATA ${plaintext.size}B (CTX_NONE, fire-and-forget)")
    }

    /**
     * Inbound CTX_NONE link DATA — the generic encrypted-payload path
     * RRC depends on (an RRC hub pushes unsolicited MSG / NOTICE /
     * JOINED / ... DATA, unlike the request→response flows that only
     * ever see a single CTX_RESPONSE). Decrypt, emit the §6.5 receipt,
     * then hand the plaintext to [onLinkData]. No-op when [onLinkData]
     * is unset.
     */
    private suspend fun handleLinkData(pkt: Packet) {
        val cb = onLinkData ?: return
        val plaintext = runCatching {
            tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
        }.onFailure { logger("link DATA decrypt failed: ${it.message}") }.getOrNull() ?: return

        // Emit the §6.5 receipt BEFORE higher-layer parsing — the proof
        // attests "we received and decrypted these bytes", not "we
        // parsed them". Without it the sender's RNS retry queue refires
        // and the same DATA arrives repeatedly (CLAUDE.md "Key bugs" §6).
        runCatching { sendPacketProof(pkt) }
            .onFailure { logger("link DATA proof send failed: ${it.message}") }

        cb(plaintext)
    }

    /**
     * Emit a §6.5.1 explicit-form PROOF receipt for an inbound link
     * DATA packet: `proof_data = packet_hash(32) || Ed25519_sign(hash)(64)`,
     * sent as a PACKET_PROOF / DEST_LINK / CTX_NONE to the link_id.
     *
     * Signed with the LINK's Ed25519 key, not our long-term identity
     * (SPEC §6.5.1; upstream `Link.prove_packet` → `self.sign` →
     * `self.sig_prv`). On this initiator side that is the ephemeral key
     * whose public half rode in the LINKREQUEST, and the responder
     * verifies against it (`peer_sig_pub`). Signing with the identity
     * key made every receipt fail at a spec-conformant responder
     * ("link proof signature invalid", issue #68).
     */
    private suspend fun sendPacketProof(originalDataPacket: Packet) {
        val sigPriv = link.ourSigPriv ?: run {
            logger("inbound link DATA but link has no signing key for the §6.5 proof — peer will retransmit")
            return
        }
        val fullHash = computePacketFullHash(originalDataPacket, crypto)  // 32 bytes
        val signature = crypto.ed25519Sign(fullHash, sigPriv)            // 64 bytes
        val proofData = ByteArray(fullHash.size + signature.size).also {
            fullHash.copyInto(it, 0)
            signature.copyInto(it, fullHash.size)
        }
        val proofPacket = buildPacket(
            destType   = DEST_LINK,
            packetType = PACKET_PROOF,
            destHash   = link.linkId!!,
            context    = CTX_NONE,
            payload    = proofData,
        )
        sender(proofPacket)
    }

    /**
     * Engine pump → session entry point. Called whenever an inbound
     * packet's destHash matches this session's link_id.
     */
    override suspend fun handlePacket(pkt: Packet, rssi: Int?, meshHops: Int?) {
        logger("session rx pt=${pkt.packetType} ctx=0x${pkt.context.toString(16).padStart(2, '0')} payload=${pkt.payload.size}B")

        // Refresh the keepalive staleness clock + rx stats for EVERY
        // inbound packet, BEFORE the PROOF early-returns below. A link
        // DATA proof (CTX_NONE → handleDataProof) or RESOURCE_PRF is
        // genuine inbound activity; previously lastRxAt was set only
        // further down, AFTER those branches returned, so a link that was
        // actively delivering (and getting proofs) but seeing no DATA /
        // keepalive-pong was torn down by the §6.7 staleness detector at
        // 2× the keepalive window. Live-observed 2026-06-24 over ADB vs
        // Sideband: msg #361 delivered fine, its proof didn't refresh
        // lastRxAt, and the link closed at exactly 720s.
        // (Avoid Map.merge() here — JVM-only, doesn't compile for iOS/Native.)
        val now = nowMs()
        if (firstRxAt < 0) firstRxAt = now
        lastRxAt = now
        rxByContext[pkt.context] = (rxByContext[pkt.context] ?: 0) + 1

        // Per-packet PROOF for an outbound link DATA we sent — payload
        // begins with the 32-byte full hash of the original packet.
        // This is the link analogue of the opportunistic-DATA PROOF the
        // engine pump matches by truncated dest_hash; see spec §6.5.
        //
        // CRITICAL: CTX_LRPROOF (0xFF) — the link-establishment proof
        // the responder sends in reply to our LINKREQUEST — MUST fall
        // through to the lower `when (pkt.context) { CTX_LRPROOF -> ...
        // link.validateProof + proofDeferred.complete } block. An
        // earlier draft of this dispatch (92e937b, Phase 1 Resource
        // sender) early-returned on every PROOF including LRPROOF,
        // which killed every initiator-side link establishment in
        // v1.1.15 — the responder sent LRPROOFs, our pump routed them
        // here, and the early-return skipped validateProof. tryDeliver
        // OverLink burned its full 5 × 45s retry budget on each send.
        // Discovered 2026-05-13 from live `→ LRPROOF for ... (responder,
        // on Tcp)` logs paired with our own initiator-side `✗ no LRPROOF
        // within 45s` — same flag bit lit on both sides because both
        // run our code.
        if (pkt.packetType == PACKET_PROOF) {
            when (pkt.context) {
                io.github.thatsfguy.reticulum.protocol.CTX_NONE -> {
                    lastReceipt = Receipt(pkt.hops, rssi, meshHops)
                    handleDataProof(pkt)
                    return
                }
                CTX_RESOURCE_PRF -> {
                    lastReceipt = Receipt(pkt.hops, rssi, meshHops)
                    handleResourcePrf(pkt)
                    return
                }
                CTX_LRPROOF -> {
                    // Fall through — handled by the established-link
                    // dispatch below.
                }
                else -> {
                    logger("PROOF with unhandled ctx=0x${pkt.context.toString(16).padStart(2, '0')}")
                    return
                }
            }
        }

        when (pkt.context) {
            CTX_LRPROOF -> {
                val res = link.validateProof(pkt.payload, nowMs())
                when (res) {
                    is Link.LrProofResult.Success -> {
                        // LRRTT confirmation packet — caller doesn't await it.
                        // Spec §12.5.2: dest_type = LINK so transit relays
                        // route via link_table, not path_table. Without
                        // this the responder never sees our LRRTT and
                        // can't transition the link to ACTIVE → REQUEST
                        // packets that follow are dropped too.
                        val rttPkt = buildPacket(
                            destType = DEST_LINK,
                            packetType = PACKET_DATA,
                            destHash = link.linkId!!,
                            context = CTX_LRRTT,
                            payload = res.rttData,
                        )
                        sender(rttPkt)
                        logger("LRPROOF ok rtt=${(res.rtt * 1000).toLong()}ms")
                        proofDeferred?.complete(ProofResult.Validated(res.rtt))
                    }
                    is Link.LrProofResult.Failure -> {
                        logger("LRPROOF rejected: ${res.reason}")
                        proofDeferred?.complete(ProofResult.Invalid(res.reason))
                    }
                }
            }

            CTX_RESOURCE_ADV -> resourceReceiver.handleAdvertisement(pkt)
            CTX_RESOURCE     -> resourceReceiver.handleChunk(pkt)
            CTX_RESOURCE_HMU -> resourceReceiver.handleHmu(pkt)
            CTX_RESOURCE_REQ -> handleResourceReq(pkt)
            CTX_RESOURCE_ICL -> resourceReceiver.handleCancel(pkt)
            CTX_RESOURCE_RCL -> handleResourceRcl(pkt)

            CTX_RESPONSE -> {
                val plain = runCatching {
                    tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
                }.onFailure { dropResponse("RESPONSE decrypt failed: ${it.message}") }.getOrNull() ?: return
                val decoded = runCatching { MessagePack.decode(plain) }
                    .onFailure { dropResponse("RESPONSE msgpack decode failed: ${it.message}") }
                    .getOrNull()
                if (decoded !is List<*> || decoded.size < 2) {
                    dropResponse("RESPONSE shape unexpected: ${decoded?.let { it::class.simpleName }}")
                    return
                }
                if (!matchesExpectedRequestId(decoded[0])) return
                val body = decoded[1]
                // NomadNet pages: body is bytes/string (the page content).
                // Propagation /get rounds: body is a list (of transient_ids
                // or of LXMF blobs). Re-msgpack-encode complex types so
                // the caller always gets bytes and decides what to do.
                val bytes = when (body) {
                    is ByteArray -> body
                    is String    -> body.encodeToByteArray()
                    null         -> ByteArray(0)
                    else         -> MessagePack.encode(body)
                }
                responseDeferred?.complete(bytes)
            }

            // Generic CTX_NONE link DATA — the encrypted-payload path
            // RRC depends on. The request/response flows never reach
            // here (they see only CTX_RESPONSE); handleLinkData is a
            // no-op unless an onLinkData callback was wired in.
            CTX_NONE -> handleLinkData(pkt)

            // §6.7.3: the responder tore the link down. Accept it only
            // when the body decrypts to our link_id (the on-link auth
            // check). Before this the close was ignored and the link
            // stayed ACTIVE, so sends kept reusing a link the peer had
            // already dropped (issue #69).
            CTX_LINKCLOSE -> {
                val key = link.derivedKey ?: return
                val plain = runCatching { tokenCrypto.decryptWithDerivedKey(pkt.payload, key) }
                    .onFailure { logger("LINKCLOSE decrypt failed: ${it.message}") }
                    .getOrNull() ?: return
                if (!plain.contentEquals(link.linkId)) {
                    logger("LINKCLOSE body != link_id — ignoring (got ${plain.size}B)")
                    return
                }
                if (link.state == LinkState.CLOSED) return
                logger("← LINKCLOSE — peer closed the link")
                closeLocally("peer closed link")
            }

            // Other contexts (KEEPALIVE, etc.) are not yet
            // exercised by the page-fetch / propagation flow. Silently
            // ignore. RESOURCE_REQ is handled above (added v1.1.18 for
            // Sideband interop).
            else -> Unit
        }
    }

    /**
     * Initiator-side resolver for a fully-reassembled inbound resource.
     * Outer-decrypted plaintext for a request/response resource is a
     * msgpack `[request_id(16), response_data]` envelope — same shape
     * a single-packet RESPONSE produces. We re-msgpack-encode complex
     * response_data so the caller always gets bytes (matching the
     * single-packet path). Wired into [resourceReceiver] via the
     * `onAssembled` lambda at construction.
     *
     * The [LinkResourceReceiver] handles the §10.5 RESOURCE_REQ +
     * §10.2 chunk-collection + PRF emit before this fires; this method
     * is purely the request/response envelope decode for the consumer
     * that's awaiting `responseDeferred`.
     */
    /** Last assembled Resource's metadata, populated when the response
     *  was a file response (`has_metadata=true`, e.g. NomadNet
     *  `/file/`). Cleared at the start of each [request] so a stale
     *  value from a previous request doesn't leak into the next.
     *  Caller reads this AFTER `request()` returns to recover the
     *  filename / size / etc. from `metadata["name"]`. */
    var lastResponseMetadata: Map<Any?, Any?>? = null
        private set

    private suspend fun deliverAssembledResourceAsResponse(
        plain: ByteArray,
        metadata: Map<Any?, Any?>?,
        requestId: ByteArray?,
    ) {
        // An unsolicited Resource on a session with no in-flight REQUEST
        // is RRC's §6 large-payload transfer — hand it to that sink
        // instead of trying to decode a [request_id, data] response.
        val resourceSink = onResourceData
        if (resourceSink != null && responseDeferred == null && expectedRequestId == null) {
            resourceSink(plain)
            return
        }
        if (metadata != null) {
            // §10.2 step 1 file response: `plain` is the raw file
            // bytes (metadata prefix already stripped in Resource.
            // assemble). request_id comes from the ADV's `q` field
            // (not msgpack-wrapped in the body, unlike non-file
            // responses). Match against our expected id then surface
            // metadata to the caller via lastResponseMetadata.
            if (requestId != null && !matchesExpectedRequestId(requestId)) {
                logger("file response request_id mismatch — ignoring")
                return
            }
            lastResponseMetadata = metadata
            responseDeferred?.complete(plain)
            return
        }
        // Non-file response: msgpack-decode the [request_id, response_data]
        // envelope.
        val decoded = runCatching { MessagePack.decode(plain) }
            .onFailure { logger("resource msgpack decode failed: ${it.message}") }
            .getOrNull()
        if (decoded is List<*> && decoded.size >= 2) {
            if (!matchesExpectedRequestId(decoded[0])) return
            val body = decoded[1]
            val bytes = when (body) {
                is ByteArray -> body
                is String    -> body.encodeToByteArray()
                null         -> ByteArray(0)
                else         -> MessagePack.encode(body)
            }
            responseDeferred?.complete(bytes)
        } else {
            // Fall back to raw plaintext so the caller can still see something.
            responseDeferred?.complete(plain)
        }
    }

    /**
     * Compare an inbound RESPONSE envelope's element [0] against the
     * 16-byte request_id we're expecting (per spec §11.2). Returns true
     * if the response should be accepted. Logs and returns false for
     * any mismatch — wrong type, wrong length, wrong bytes, or no
     * in-flight request at all.
     *
     * Defense-in-depth: each rejection path logs a distinct reason so a
     * pattern of "mismatched id" rejections is visible to operators
     * (could indicate a misbehaving relay or replay activity, not just
     * the routine "stale RESPONSE arrived after timeout" case).
     */
    private fun matchesExpectedRequestId(envelopeId: Any?): Boolean {
        val expected = expectedRequestId ?: run {
            dropResponse("RESPONSE arrived with no in-flight request — dropping")
            return false
        }
        if (envelopeId !is ByteArray) {
            dropResponse("RESPONSE element [0] is not bytes (got ${envelopeId?.let { it::class.simpleName }}) — dropping")
            return false
        }
        if (envelopeId.size != 16) {
            dropResponse("RESPONSE request_id wrong size (${envelopeId.size}B, expected 16) — dropping")
            return false
        }
        if (!envelopeId.contentEquals(expected)) {
            dropResponse("RESPONSE request_id mismatch — dropping (expected ${expected.toLogHex()}, got ${envelopeId.toLogHex()})")
            return false
        }
        return true
    }
}

private fun ByteArray.toLogHex(): String =
    take(4).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } +
        if (size > 4) "…" else ""

