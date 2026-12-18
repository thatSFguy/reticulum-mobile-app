package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.codec.MessagePack
import io.github.thatsfguy.reticulum.crypto.CryptoProvider
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.link.Link
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_HMU
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_PRF
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_RCL
import io.github.thatsfguy.reticulum.protocol.CTX_RESOURCE_REQ
import io.github.thatsfguy.reticulum.protocol.DEST_LINK
import io.github.thatsfguy.reticulum.protocol.HEADER_1
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.PACKET_PROOF
import io.github.thatsfguy.reticulum.protocol.Packet
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.resource.RequestBatch
import io.github.thatsfguy.reticulum.resource.Resource
import io.github.thatsfguy.reticulum.resource.ResourceAdvertisement
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shared inbound-Resource state machine for both [LinkSession] (initiator
 * side) and [ResponderLinkSession] (peer-initiated link). Handles the
 * spec §10 receive flow:
 *
 *   CTX_RESOURCE_ADV  → decrypt body, parse advertisement, issue the first
 *                       windowed CTX_RESOURCE_REQ (§10.5).
 *   CTX_RESOURCE      → match the slice into the hashmap; on the last part
 *                       of a segment, reassemble + send CTX_RESOURCE_PRF.
 *   CTX_RESOURCE_HMU  → apply a hashmap continuation window (§10.7) and
 *                       request the newly-revealed parts.
 *   CTX_RESOURCE_ICL  → sender cancelled (§10.9): abandon the active
 *                       resource and release the awaiting caller.
 *
 * Receiver-side aborts (stalled watchdog, corrupt reassembly, rejected
 * advertisement) put a CTX_RESOURCE_RCL on the wire per §10.9 so the
 * sender fails fast rather than retrying into the void.
 *
 * Long resources whose hashmap doesn't fit one ADV (`n > HASHMAP_MAX_LEN`)
 * are driven by RESOURCE_HMU: each exhausted RESOURCE_REQ pulls the next
 * hashmap window. Multi-segment transfers (`l > 1`, §10.11) are sequenced
 * one [Resource] per segment here — each segment's payload is concatenated
 * in order and delivered once the final segment's proof has been sent.
 *
 * Why this exists separately: pre-2026-05-10 the receive-side state +
 * dispatch lived inline inside [LinkSession] and the responder side had
 * an `else -> ignore` catch-all (the LXMF-receiver-MVP comment). When an
 * LXMF server replied to a request by opening a NEW outbound link to us
 * (the standard fwdsvc / Sideband pattern), the reply landed on a
 * peer-initiated link as a Resource — and our responder dropped every
 * RESOURCE_ADV silently. This class lets both sides delegate to the
 * same code path; consumers differ only in [onAssembled].
 *
 * Counters ([advParts] / [advBytes] / [chunksReceived]) stay readable
 * after construction so [LinkSession.diagnosticSummary] can include
 * resource-progress info in its timeout report.
 */
internal class LinkResourceReceiver(
    private val link: Link,
    private val tokenCrypto: TokenCrypto,
    private val crypto: CryptoProvider,
    private val sender: suspend (ByteArray) -> Unit,
    private val logger: (String) -> Unit,
    /** Wall clock for the §10.4 advertisement rate limit. */
    private val nowMs: () -> Long,
    /** Invoked with the fully-reassembled plaintext after PRF emit. For a
     *  multi-segment transfer this is the concatenation of every segment,
     *  fired once after the final segment's proof.
     *  `metadata` is non-null when the (first segment's) ADV `has_metadata`
     *  flag was set and the §10.2 step 1 prefix decoded successfully.
     *  `requestId` is the ADV's `q` field (16-byte truncated hash
     *  identifying which outbound request this Resource answers); null for
     *  non-response Resources. */
    private val onAssembled: suspend (plain: ByteArray, metadata: Map<Any?, Any?>?, requestId: ByteArray?) -> Unit,
    /** Hook for the initiator-side path that needs to release a pending
     *  request_id deferred when ADV decrypt/parse or assembly fails;
     *  responder side leaves this as the default no-op. */
    private val onAdvParseFailure: suspend () -> Unit = {},
    /** Optional inbound transfer-progress sink for the UX: 0 on ADV
     *  accept, then once per integer-percent change as parts land, 100
     *  from [finalize] once the segment reassembles. `bytesReceived` /
     *  `totalBytes` are ciphertext-side (the advertised transferSize) so
     *  a rate readout tracks what's actually on the air. Per-segment for
     *  a §10.11 multi-segment transfer — the bar restarts on each
     *  segment, which is honest (each segment is its own wire transfer).
     *  Null = no progress reporting (unit tests, RRC). */
    private val onProgress: ((percent: Int, bytesReceived: Long, totalBytes: Long) -> Unit)? = null,
) {
    /** Active inbound resource segment — set on RESOURCE_ADV, cleared when
     *  the segment's last chunk arrives. Volatile: the retransmit watchdog
     *  reads it from its own coroutine. */
    @Volatile private var pending: Resource? = null

    /** Coroutine scope the §10 retransmit watchdog runs on, wired by
     *  [attachScope] once the owning link is active. Null in unit tests —
     *  no scope means no watchdog (transfers still complete on a lossless
     *  path; loss recovery is simply absent). */
    private var watchdogScope: CoroutineScope? = null

    /** Per-resource retransmit watchdog job; cancelled on the next ADV and
     *  on [finalize]. */
    private var watchdogJob: Job? = null

    /** Wall-clock of the last accepted RESOURCE_ADV. Each ADV allocates
     *  the receive arrays and triggers a windowed REQ burst, so a flood
     *  of them is a GC-pressure + bandwidth-amplification vector — the
     *  rate limit in [handleAdvertisement] bounds it. */
    private var lastAdvAtMs: Long = 0L

    /** Cross-segment accumulator for a multi-segment transfer (`l > 1`).
     *  Null for single-segment transfers and between transfers. */
    private var multi: MultiSegment? = null

    /** Total parts the most recent advertisement promised. -1 before any ADV. */
    var advParts: Int = -1
        private set

    /** Total advertised transfer size in bytes. -1L before any ADV. */
    var advBytes: Long = -1L
        private set

    /** Chunks accepted into the current (or most recent) resource segment. */
    var chunksReceived: Int = 0
        private set

    /** Last integer percent handed to [onProgress] — emission throttle so
     *  a many-part transfer doesn't spam the sink once per chunk when the
     *  percent hasn't moved. Reset on each accepted ADV. */
    private var lastProgressPctEmitted = -1

    /** State for an in-progress multi-segment (§10.11) reassembly. */
    private class MultiSegment(val originalHash: ByteArray, val totalSegments: Int) {
        /** Segment index the next RESOURCE_ADV must carry. */
        var nextExpected: Int = 2
        /** Assembled payloads of completed segments, in segment order. */
        val segments = ArrayList<ByteArray>()
        var totalBytes: Int = 0
        /** Metadata + request_id are taken from the first segment. */
        var metadata: Map<Any?, Any?>? = null
        var requestId: ByteArray? = null
    }

    /** Monotonic count of inbound-resource progress events (ADV accepted,
     *  part accepted, hashmap window applied). [LinkSession.request] reads
     *  it to tell "a response Resource is arriving" (§11.5 RECEIVING) from
     *  silence, without needing a clock. */
    var activityMark: Long = 0L
        private set

    /** True while an inbound segment is being received — the state in
     *  which the stall watchdog (if [hasWatchdog]) is running for it.
     *  Deliberately false between the segments of a §10.11 transfer: no
     *  watchdog guards that gap, so a caller must apply its own bound. */
    val isReceiving: Boolean get() = pending != null

    /** True when the §10 stall watchdog is actually running for the
     *  current segment. It abandons a stalled transfer ([onAdvParseFailure]
     *  fires), so while it runs a caller may wait on it instead of a
     *  timeout of its own. False without an attached scope (unit tests). */
    val hasWatchdog: Boolean get() = watchdogJob?.isActive == true

    /** Wire the coroutine scope the §10 retransmit watchdog runs on.
     *  Called by the owning session once the link is active. */
    fun attachScope(scope: CoroutineScope) {
        watchdogScope = scope
    }

    /** Process a CTX_RESOURCE_ADV packet — decrypt + parse the
     *  advertisement, wire up multi-segment state, and issue the first
     *  windowed RESOURCE_REQ. */
    suspend fun handleAdvertisement(pkt: Packet) {
        val plain = runCatching {
            tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
        }.onFailure { logger("RESOURCE_ADV decrypt failed: ${it.message}") }.getOrNull()
            ?: return
        val adv = runCatching { ResourceAdvertisement.parse(plain, link.linkId!!) }
            .onFailure { logger("RESOURCE_ADV parse failed: ${it.message}") }
            .getOrNull() ?: run {
                // §10.9: an advertisement we refuse (over a size / part /
                // segment cap, or malformed) is rejected with RESOURCE_RCL
                // so the sender stops instead of re-advertising into the
                // void (upstream `Resource.reject`). The RCL body is the
                // advertised `h`, so it is only possible when the dict at
                // least decodes and carries a 32-byte `h`; a body too
                // broken for that is simply dropped, as upstream does.
                advertisedHashOf(plain)?.let { sendResourceCancel(it) }
                onAdvParseFailure()
                return
            }

        // §10.4 ADV retransmit of a resource already being received (our
        // REQ was lost, so the sender re-advertised): keep the transfer in
        // progress rather than restarting it — upstream `Resource.accept`
        // ignores an advertisement for a resource the link already has.
        // Our own retransmit watchdog re-sends the outstanding REQ.
        val current = pending
        if (current != null && current.advertisement.hash.contentEquals(adv.hash)) {
            logger("RESOURCE_ADV retransmit for the resource already in progress — ignoring")
            return
        }

        // Rate-limit ADV acceptance. Each ADV allocates the receive arrays
        // and fires a REQ burst; an honest sender (incl. the §10.4 ADV
        // watchdog retransmit and multi-segment §10.11) never re-ADVs
        // faster than this. A dropped legit ADV self-recovers on the
        // sender's next watchdog retransmit.
        val now = nowMs()
        if (lastAdvAtMs != 0L && now - lastAdvAtMs < MIN_ADV_INTERVAL_MS) {
            logger("RESOURCE_ADV rate-limited (${now - lastAdvAtMs}ms since last) — dropping")
            return
        }
        lastAdvAtMs = now

        // §10.11 multi-segment sequencing: segment 1 starts a fresh
        // accumulator; later segments must continue the same transfer
        // (same original_hash, same total, next expected index).
        if (adv.totalSegments > 1) {
            if (adv.segmentIndex == 1) {
                multi = MultiSegment(adv.originalHash, adv.totalSegments)
            } else {
                val ms = multi
                if (ms == null ||
                    !ms.originalHash.contentEquals(adv.originalHash) ||
                    adv.totalSegments != ms.totalSegments ||
                    adv.segmentIndex != ms.nextExpected
                ) {
                    logger(
                        "RESOURCE_ADV multi-segment out of sequence " +
                            "(i=${adv.segmentIndex}/${adv.totalSegments}) — rejecting"
                    )
                    multi = null
                    // §10.9 advertisement reject — tell the sender to stop
                    // instead of leaving it re-advertising into the void.
                    // This also covers the MAX_MULTISEGMENT_BYTES abort in
                    // [finalize]: that abort clears [multi], so the NEXT
                    // segment's ADV lands here and gets the RCL.
                    sendResourceCancel(adv.hash)
                    onAdvParseFailure()
                    return
                }
            }
        } else {
            multi = null
        }

        logger(
            "RESOURCE_ADV t=${adv.transferSize}B parts=${adv.totalParts} (ad=${adv.partsInAd}) " +
                "seg=${adv.segmentIndex}/${adv.totalSegments} compressed=${adv.compressed}"
        )
        advParts = adv.totalParts
        advBytes = adv.transferSize
        chunksReceived = 0
        val res = Resource(
            advertisement = adv,
            link = tokenCrypto,
            linkKey = link.derivedKey!!,
            nowMs = nowMs,
        )
        // Per-link inheritance: a Resource that completed previously on
        // this link left behind its measured EIFR + window. Carry both
        // forward so the next transfer doesn't have to re-bootstrap
        // from establishment-cost (`RNS/Resource.py:215-221`).
        link.lastResourceWindow?.let { res.seedFromPriorWindow(it) }
        pending = res
        // Progress UX: surface the transfer the moment it starts — on
        // LoRa the first part can be many seconds out and "nothing yet"
        // reads as "nothing coming" without this 0%.
        lastProgressPctEmitted = 0
        activityMark++
        onProgress?.invoke(0, 0L, adv.transferSize)
        // A zero-part segment can never produce a chunk to drive finalize();
        // resolve it immediately so the caller isn't left waiting.
        if (res.isComplete) {
            finalize(res)
        } else {
            pumpRequests(res)
            startWatchdog(res)
        }
    }

    /**
     * Loss-recovery watchdog (§10; mirrors RNS `Resource` retransmit).
     * Reticulum is a datagram mesh — a dropped RESOURCE_REQ, part, or HMU
     * otherwise stalls the transfer forever: the sender waits indefinitely
     * for a REQ it can act on, and our receiver never re-asks. On each
     * idle [RESOURCE_RETRANSMIT_MS] tick (no part/hashmap progress) the
     * watchdog re-issues the outstanding REQ; after [RESOURCE_MAX_STALLS]
     * consecutive idle ticks it abandons the transfer so the caller's
     * deferred is released rather than hanging.
     *
     * The watchdog only ever *reads* [Resource] state (via
     * [Resource.retransmitBatch] / [Resource.progressMark]) and re-sends a
     * REQ — it never mutates the part/hashmap state machine — so it is
     * safe alongside the packet-handler coroutine without locking.
     */
    private fun startWatchdog(res: Resource) {
        watchdogJob?.cancel()
        val scope = watchdogScope ?: return
        watchdogJob = scope.launch {
            // Keep the CPU awake for as long as this watchdog runs, or
            // its own delay() stops while the phone sleeps (#71).
            TransferKeepAwake.begin()
            try {
                runWatchdog(res)
            } finally {
                TransferKeepAwake.end()
            }
        }
    }

    private suspend fun runWatchdog(res: Resource) {
            var lastProgress = res.progressMark
            var stalls = 0
            while (pending === res && !res.isComplete) {
                // EIFR-scaled stall interval — ports
                // `RNS/Resource.py:594-606`. Computes:
                //
                //   eifr = req_data_rtt_rate × 8       (measured)
                //        | previous_eifr               (inherited from prior resource on link)
                //        | establishment_cost × 8 / rtt (bootstrap)
                //   expected_tof = outstanding × sdu × 8 / eifr
                //   sleep = last_activity + factor × expected_tof
                //         + extra_wait + grace
                //
                // factor is 4 before any per-resource RTT is seen, 2
                // after. extra_wait = retries_used × 0.5s. Clamped to
                // [min, max] so a fast TCP link doesn't poll every 50
                // ms and a pathologically slow link doesn't run away.
                //
                // Replaces the pre-2026-05-24 fixed 3 s tick, which
                // fired before a single LoRa chunk's airtime on slow
                // SFs, drove a retransmit storm, and surfaced as the
                // "RESOURCE chunk rejected: DUPLICATE" flood that
                // abandoned every image send.
                val intervalMs = res.watchdogSleepMs(
                    linkRttSeconds = link.rttSeconds,
                    linkEstablishmentBytes = link.establishmentCostBytes,
                    previousEifrBpsHint = link.lastResourceEifrBps,
                    retriesUsed = stalls,
                    floorMs = RESOURCE_RETRANSMIT_MS_MIN,
                    ceilingMs = RESOURCE_RETRANSMIT_MS_MAX,
                )
                delay(intervalMs)
                if (pending !== res || res.isComplete) break
                val now = res.progressMark
                if (now != lastProgress) {
                    lastProgress = now
                    stalls = 0
                    continue
                }
                if (++stalls > RESOURCE_MAX_STALLS) {
                    logger("RESOURCE transfer stalled — retransmits exhausted, abandoning")
                    pending = null
                    sendResourceCancel(res.advertisement.hash)
                    onAdvParseFailure()
                    break
                }
                // Shrink the window before building the retransmit
                // batch — mirrors `RNS/Resource.py:616-621`. The next
                // `retransmitBatch()` then asks within the smaller
                // window, the sender emits a smaller burst, and a
                // lossy link converges to its sustainable rate.
                res.onStallRetransmit()
                val batch = res.retransmitBatch() ?: run {
                    logger("RESOURCE watchdog: nothing left to re-request — stopping")
                    return
                }
                logger(
                    "→ RESOURCE_REQ retransmit (stall $stalls/$RESOURCE_MAX_STALLS, " +
                        (if (batch.exhausted) "HMU pull" else "${batch.mapHashes.size} parts") +
                        ", window=${res.window})"
                )
                runCatching { sendResourceReq(res, batch) }
                    .onFailure { logger("RESOURCE_REQ retransmit send failed: ${it.message}") }
            }
    }

    /** Process a CTX_RESOURCE chunk packet. On final-chunk arrival of the
     *  active segment, reassembles + sends CTX_RESOURCE_PRF. */
    suspend fun handleChunk(pkt: Packet) {
        val res = pending ?: run {
            logger("RESOURCE chunk arrived without prior ADV — dropping")
            return
        }
        // §10.2 step 4 + step 6 / §10.12: the full
        //   random_hash || (compressed?) data
        // blob is link-encrypted ONCE, then sliced into parts. Each chunk
        // on the wire is a slice of the already-encrypted whole — NOT
        // individually encrypted. The hashmap match is over the ciphertext
        // slice; the outer decrypt happens once over the full
        // concatenation in Resource.assemble() after all parts are in.
        val accepted = runCatching { res.receivePart(pkt.payload, crypto) }
            .onFailure { logger("receivePart threw: ${it.message}") }
            .getOrDefault(false)
        if (!accepted) {
            // Verbose forensic: distinguishes wire corruption from
            // duplicate from out-of-window. Cheap (one extra SHA-256 of
            // the chunk) — only runs on the failure path.
            val reason = runCatching { res.classifyFailedChunk(pkt.payload, crypto) }
                .getOrElse { "(classify threw: ${it.message})" }
            logger("RESOURCE chunk rejected: $reason")
            return
        }
        chunksReceived++
        activityMark++
        // Progress UX: emit on integer-percent change only (throttle).
        // Cap at 99 here — 100 is reserved for [finalize] so the UI can
        // treat it as "segment landed, banner can clear".
        val totalParts = res.advertisement.totalParts
        if (totalParts > 0) {
            val pct = (res.partsReceived * 100 / totalParts).coerceAtMost(99)
            if (pct != lastProgressPctEmitted) {
                lastProgressPctEmitted = pct
                onProgress?.invoke(pct, res.receivedBytes, res.advertisement.transferSize)
            }
        }
        if (res.isComplete) {
            finalize(res)
        } else {
            // A "clean round" — all outstanding parts arrived and the
            // resource isn't done yet — is the signal to grow the receive
            // window. Mirrors `RNS/Resource.py:897-903` (the
            // `elif self.outstanding_parts == 0` branch immediately
            // before `request_next()`). Without this, the window stays at
            // [Resource.WINDOW_INITIAL] forever and slow links can't
            // ramp up to their natural cap.
            if (res.outstanding == 0) res.onCleanRound()
            if (res.needsRequestRefill) {
                // Slide the §10.5 request window forward as parts arrive
                // — the window is bounded (§10.6), so without this pump
                // the transfer would stall once the initial window is
                // in flight.
                pumpRequests(res)
            }
        }
    }

    /** Process a CTX_RESOURCE_HMU packet (§10.7) — a hashmap continuation
     *  window for a resource whose full hashmap didn't fit one ADV. Applies
     *  the window, then requests the parts it just revealed. */
    suspend fun handleHmu(pkt: Packet) {
        val res = pending ?: run {
            logger("RESOURCE_HMU arrived without active resource — dropping")
            return
        }
        val plain = runCatching {
            tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
        }.onFailure { logger("RESOURCE_HMU decrypt failed: ${it.message}") }.getOrNull()
            ?: return
        // Body: resource_hash(32) || msgpack([segment_index, hashmap_bytes]).
        if (plain.size <= 32) {
            logger("RESOURCE_HMU body too short (${plain.size}B) — dropping")
            return
        }
        val resourceHash = plain.copyOfRange(0, 32)
        if (!resourceHash.contentEquals(res.advertisement.hash)) {
            logger("RESOURCE_HMU resource hash mismatch — dropping")
            return
        }
        val decoded = runCatching { MessagePack.decode(plain.copyOfRange(32, plain.size)) }
            .onFailure { logger("RESOURCE_HMU msgpack decode failed: ${it.message}") }
            .getOrNull()
        if (decoded !is List<*> || decoded.size < 2) {
            logger("RESOURCE_HMU body is not a [segment, hashmap] pair — dropping")
            return
        }
        val segment = (decoded[0] as? Number)?.toInt() ?: run {
            logger("RESOURCE_HMU segment index is not a number — dropping")
            return
        }
        val hashmapBytes = when (val h = decoded[1]) {
            is ByteArray -> h
            is String -> h.encodeToByteArray()
            else -> {
                logger("RESOURCE_HMU hashmap field is not bytes — dropping")
                return
            }
        }
        val applied = runCatching { res.hashmapUpdate(segment, hashmapBytes) }
            .onFailure { logger("RESOURCE_HMU apply failed: ${it.message}") }
            .isSuccess
        if (!applied) return
        activityMark++
        logger("RESOURCE_HMU segment $segment (+${hashmapBytes.size / Resource.MAPHASH_LEN} hashes)")
        pumpRequests(res)
    }

    /** Process a CTX_RESOURCE_ICL packet (§10.9) — the sender cancelled the
     *  transfer. Body is `resource_hash(32)`, Token-encrypted with the
     *  link's derived key. On a hash match, abandon the active resource and
     *  release the caller's deferred instead of stalling to watchdog
     *  timeout. */
    suspend fun handleCancel(pkt: Packet) {
        val res = pending ?: run {
            logger("RESOURCE_ICL arrived without active resource — dropping")
            return
        }
        val plain = runCatching {
            tokenCrypto.decryptWithDerivedKey(pkt.payload, link.derivedKey!!)
        }.onFailure { logger("RESOURCE_ICL decrypt failed: ${it.message}") }.getOrNull()
            ?: return
        if (plain.size != 32) {
            logger("RESOURCE_ICL body wrong size (${plain.size}B, need 32) — dropping")
            return
        }
        if (!plain.contentEquals(res.advertisement.hash)) {
            logger("RESOURCE_ICL resource hash mismatch — dropping")
            return
        }
        logger("RESOURCE_ICL — sender cancelled transfer, abandoning " +
            "($chunksReceived/${res.advertisement.totalParts} parts received)")
        pending = null
        watchdogJob?.cancel()
        multi = null
        onAdvParseFailure()
    }

    /** §10.9 RESOURCE_RCL — receiver-side reject/cancel. Body is the
     *  32-byte resource_hash, Token-encrypted, sent as link DATA. Emitted
     *  on advertisement reject and on any receiver-side abort while the
     *  link is still active (upstream behavior since RNS 1.3.9), so the
     *  sender's retry machinery fails fast instead of burning its full
     *  timeout budget. Best-effort: a send failure only costs the peer
     *  its own watchdog wait. */
    private suspend fun sendResourceCancel(resourceHash: ByteArray) {
        runCatching {
            val cipher = tokenCrypto.encryptWithDerivedKey(resourceHash, link.derivedKey!!)
            sender(
                buildPacket(
                    destType   = DEST_LINK,
                    packetType = PACKET_DATA,
                    destHash   = link.linkId!!,
                    context    = CTX_RESOURCE_RCL,
                    payload    = cipher,
                )
            )
            logger("→ RESOURCE_RCL (receiver cancel)")
        }.onFailure { logger("RESOURCE_RCL send failed: ${it.message}") }
    }

    /** The `h` of an advertisement body that failed [ResourceAdvertisement.parse],
     *  if the msgpack dict still carries a 32-byte one — the RCL body. */
    private fun advertisedHashOf(plain: ByteArray): ByteArray? = runCatching {
        val dict = MessagePack.decode(plain) as? Map<*, *>
        (dict?.get("h") as? ByteArray)?.takeIf { it.size == 32 }
    }.getOrNull()

    /** Issue every RESOURCE_REQ batch the resource can currently produce.
     *  Each batch is one windowed request; the loop drains the known
     *  hashmap and stops once [Resource.nextRequestBatch] has nothing
     *  more to ask for (an exhausted batch's HMU reply re-enters here). */
    private suspend fun pumpRequests(res: Resource) {
        while (true) {
            val batch = try {
                res.nextRequestBatch()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                // A malformed ADV can no longer reach here (the parser
                // rejects the empty-hashmap case — M5), but never let a
                // request-computation slip abort the whole link session:
                // stop pumping this one resource instead.
                logger("nextRequestBatch failed (${e::class.simpleName}: ${e.message}) — stopping pump")
                break
            } ?: break
            val ok = runCatching { sendResourceReq(res, batch) }
                .onFailure { logger("RESOURCE_REQ send failed: ${it.message}") }
                .isSuccess
            if (!ok) break
        }
    }

    /** §10.5 RESOURCE_REQ body layout:
     *    exhausted_flag(1) || [last_map_hash(4) if exhausted]
     *      || resource_hash(32) || N×map_hash(4)
     *  Token-encrypted with the link's derived key, sent as DATA with
     *  context = CTX_RESOURCE_REQ to the link_id (DEST_LINK per §12.5.2). */
    private suspend fun sendResourceReq(res: Resource, batch: RequestBatch) {
        val resourceHash = res.advertisement.hash
        val mh = Resource.MAPHASH_LEN
        val extra = if (batch.exhausted) mh else 0
        val body = ByteArray(1 + extra + resourceHash.size + batch.mapHashes.size * mh)
        var off = 0
        body[off++] = when {
            batch.hashmapEmpty -> Resource.HASHMAP_IS_EMPTY        // §10.5, no last_map_hash
            batch.exhausted    -> Resource.HASHMAP_IS_EXHAUSTED
            else               -> Resource.HASHMAP_IS_NOT_EXHAUSTED
        }.toByte()
        if (batch.exhausted) {
            // last_map_hash — non-null whenever exhausted is set, but guard
            // anyway so a logic slip can't slice past the array bounds.
            (batch.lastMapHash ?: ByteArray(mh)).copyInto(body, off)
            off += mh
        }
        resourceHash.copyInto(body, off)
        off += resourceHash.size
        for (entry in batch.mapHashes) {
            entry.copyInto(body, off)
            off += mh
        }
        val ciphertext = tokenCrypto.encryptWithDerivedKey(body, link.derivedKey!!)
        val packet = buildPacket(
            destType = DEST_LINK,
            packetType = PACKET_DATA,
            destHash = link.linkId!!,
            context = CTX_RESOURCE_REQ,
            payload = ciphertext,
        )
        sender(packet)
        // Per-resource bookkeeping the EIFR-scaled watchdog reads —
        // snapshots the send time so the next chunk arrival can
        // measure first-RTT (`RNS/Resource.py:837-841` /
        // `:982-985`). Skip on exhausted (HMU pull) REQs — they
        // don't correspond to part deliveries we want to time.
        if (!batch.exhausted && !batch.hashmapEmpty) res.onPartReqSent()
        logger(
            "→ RESOURCE_REQ (${batch.mapHashes.size} parts" +
                (if (batch.exhausted) ", exhausted — HMU requested" else "") +
                (if (batch.hashmapEmpty) ", hashmap empty — HMU segment 0 requested" else "") + ")"
        )
    }

    private suspend fun finalize(res: Resource) {
        pending = null
        watchdogJob?.cancel()
        // Progress UX: this segment is fully on disk — report 100 so the
        // receiving indicator clears even if [onAssembled] is still a
        // few segments away on a §10.11 multi-segment transfer (the next
        // segment's ADV restarts the bar at 0, which is honest).
        onProgress?.invoke(100, res.receivedBytes, res.advertisement.transferSize)
        // Per-link EIFR + window inheritance — the NEXT inbound
        // Resource on this link gets to bootstrap from what we just
        // measured rather than the conservative establishment-cost
        // estimate. Mirrors `RNS/Resource.py:557-558` (eifr →
        // link.expected_rate) + `:216-219` (consumed at next
        // resource creation). Only persist non-zero measurements;
        // a Resource that completed without any clean rounds (or
        // arrived in a single chunk) leaves eifr at the bootstrap
        // value and there's nothing useful to inherit.
        if (res.eifrBps > 0.0) link.lastResourceEifrBps = res.eifrBps
        link.lastResourceWindow = res.window
        val adv = res.advertisement
        val segmentPlain = runCatching { res.assemble(crypto) }
            .onFailure { logger("resource assemble failed: ${it.message}") }
            .getOrNull() ?: run {
                multi = null
                // §10.9: a corrupt reassembly is a receiver-side abort —
                // upstream (RNS ≥ 1.3.9) puts RESOURCE_RCL on the wire so
                // the sender fails fast instead of retrying to timeout.
                sendResourceCancel(adv.hash)
                onAdvParseFailure()
                return
            }

        // PRF emit (mandatory — without it the sender retransmits). For a
        // multi-segment transfer the proof of segment N is also what tells
        // the sender to advertise segment N+1 (§10.8 / §10.11).
        runCatching {
            val proofPayload = res.buildProofPayload(crypto)
            val proofPacket = buildPacket(
                headerType = HEADER_1,
                destType = DEST_LINK,
                packetType = PACKET_PROOF,
                destHash = link.linkId!!,
                context = CTX_RESOURCE_PRF,
                payload = proofPayload,
            )
            sender(proofPacket)
            logger(
                "→ RESOURCE_PRF (${segmentPlain.size}B, " +
                    "segment ${adv.segmentIndex}/${adv.totalSegments})"
            )
        }.onFailure { logger("resource PRF send failed: ${it.message}") }

        // Single-segment: deliver straight away.
        if (adv.totalSegments <= 1) {
            onAssembled(segmentPlain, res.parsedMetadata, adv.requestId)
            return
        }

        // §10.11 multi-segment: accumulate this segment's payload. Each
        // segment's assemble() peels its own metadata (only segment 1 has
        // any), so the concatenation is the original payload.
        val ms = multi ?: run {
            logger("multi-segment finalize without accumulator state — dropping")
            return
        }
        ms.segments.add(segmentPlain)
        ms.totalBytes += segmentPlain.size
        if (adv.segmentIndex == 1) {
            ms.metadata = res.parsedMetadata
            ms.requestId = adv.requestId
        }
        if (ms.totalBytes.toLong() > Resource.MAX_MULTISEGMENT_BYTES) {
            logger(
                "multi-segment transfer ${ms.totalBytes}B exceeded " +
                    "${Resource.MAX_MULTISEGMENT_BYTES}B cap — aborting"
            )
            multi = null
            onAdvParseFailure()
            return
        }
        if (adv.segmentIndex >= adv.totalSegments) {
            val whole = ByteArray(ms.totalBytes)
            var off = 0
            for (seg in ms.segments) {
                seg.copyInto(whole, off)
                off += seg.size
            }
            logger("multi-segment complete: ${adv.totalSegments} segments, ${whole.size}B")
            val metadata = ms.metadata
            val requestId = ms.requestId
            multi = null
            onAssembled(whole, metadata, requestId)
        } else {
            ms.nextExpected = adv.segmentIndex + 1
            logger("segment ${adv.segmentIndex}/${adv.totalSegments} done — awaiting next ADV")
        }
    }
}

/** Minimum interval between accepted RESOURCE_ADVs on one link — bounds
 *  the §10.4 advertisement rate. 250 ms (≤4/s) is well under any honest
 *  re-ADV cadence (the watchdog retransmit is seconds; multi-segment
 *  segments are spaced by a whole segment's transfer). */
private const val MIN_ADV_INTERVAL_MS = 250L

/** Minimum retransmit-watchdog interval (ms). Floor on the
 *  EIFR-scaled value so a fast TCP link (sub-millisecond expected
 *  time-of-flight) doesn't poll the watchdog dozens of times per
 *  second — the actual stall-progress measurement needs some real
 *  wall-clock to be meaningful. */
private const val RESOURCE_RETRANSMIT_MS_MIN = 3_000L

/** Maximum retransmit-watchdog interval (ms). Ceiling on the
 *  RTT-scaled value so a pathologically slow link (e.g. multi-minute
 *  RTT measurement on a transient outage) doesn't make the watchdog
 *  unresponsive for a quarter hour at a stretch. */
private const val RESOURCE_RETRANSMIT_MS_MAX = 60_000L

/** Consecutive idle watchdog ticks before the transfer is abandoned. */
private const val RESOURCE_MAX_STALLS = 10
