package io.github.thatsfguy.reticulum.resource

import io.github.thatsfguy.reticulum.codec.MessagePack
import io.github.thatsfguy.reticulum.codec.bz2Decompress
import io.github.thatsfguy.reticulum.crypto.CryptoProvider
import io.github.thatsfguy.reticulum.crypto.TokenCrypto

/**
 * Receive-only port of `RNS.Resource` from upstream Reticulum.
 *
 * Wire summary (verified against `markqvist/Reticulum@master` `RNS/Resource.py`):
 *
 *  1. Sender emits a `CONTEXT_RESOURCE_ADV` packet whose Token-decrypted body
 *     is a msgpack dict carrying transfer metadata + the chunk hashmap.
 *  2. Sender then emits `n` (or `total_parts = ceil(t/SDU)`) `CONTEXT_RESOURCE`
 *     packets. Each chunk is independently link-encrypted; the decrypted
 *     bytes are arbitrary slices of an OUTER Token blob that wraps the
 *     full payload.
 *  3. Receiver matches each chunk to a slot via `sha256(chunk || randomHash)[:4]`
 *     against the ADV's hashmap, fills the slot.
 *  4. Once all parts are present, receiver concatenates them, runs
 *     `link.decrypt()` on the concatenation (the OUTER decrypt), strips the
 *     leading 4-byte `randomHash`, optionally bz2-decompresses, and verifies
 *     `sha256(plain || randomHash) == adv.h`.
 *  5. Receiver emits `CONTEXT_RESOURCE_PRF` (`PACKET_PROOF` to link_id) with
 *     payload `adv.h(32) || sha256(plain || adv.h)(32)` so the sender stops
 *     retransmitting.
 *  6. Reassembled bytes are delivered via the same callback shape as a
 *     single-packet RESPONSE — for `/get` round 2 that means a msgpack
 *     `[request_id(16), response_data]` envelope to the request handler.
 *
 * HMU + multi-segment scope:
 *  - One [Resource] models a single transfer segment. The hashmap may be
 *    larger than one ADV can carry (`n > HASHMAP_MAX_LEN`): the ADV's `m`
 *    fragment seeds the first window and [hashmapUpdate] applies later
 *    RESOURCE_HMU windows (§10.7).
 *  - Multi-segment transfers (`l > 1`, §10.11) are sequenced one [Resource]
 *    per segment by [LinkResourceReceiver], which concatenates the segment
 *    payloads in order.
 *  - The receiver requests parts in bounded batches ([nextRequestBatch]); it
 *    does not implement retransmit — a permanently lost part stalls the
 *    transfer until the sender's advertisement watchdog cancels it.
 */
class Resource internal constructor(
    val advertisement: ResourceAdvertisement,
    private val link: TokenCrypto,
    private val linkKey: ByteArray,
    /** Monotonic clock for [lastActivityMs] / RTT measurement. Defaults
     *  to nowhere (0) so legacy receive-only paths that don't need the
     *  EIFR-scaled watchdog (e.g. unit tests) still compile. The live
     *  receiver in [LinkResourceReceiver] wires it to the engine's
     *  clock. */
    private val nowMs: () -> Long = { 0L },
) {
    /** Receive slot per chunk index. null = not yet seen. */
    private val parts: Array<ByteArray?> = arrayOfNulls(advertisement.totalParts)

    /** Number of parts received (slot filled at least once). Exposed
     *  read-only so the link-layer receiver can derive a 0..100 UX
     *  progress percent (`partsReceived * 100 / totalParts`). */
    var partsReceived: Int = 0
        private set

    /** Running total of accepted chunk-plaintext bytes. Capped against
     *  the advertised (and parse-capped) transferSize so [assemble]'s
     *  reassembly buffer can never be driven past it by a hostile peer
     *  sending oversized chunks. */
    /** Ciphertext bytes accepted so far. Read by the inbound-progress
     *  UX (rate = receivedBytes / elapsed); mutated only by [receivePart]. */
    var receivedBytes = 0L
        private set

    /**
     * Sparse map-hash table, one 4-byte entry per part. Indices
     * `[0, hashmapHeight)` are known; the rest fill in as RESOURCE_HMU
     * packets arrive (§10.7). The advertisement's `m` fragment seeds the
     * first window.
     */
    private val hashmap: Array<ByteArray?> = arrayOfNulls(advertisement.totalParts)
    private var hashmapHeight = 0

    /** Highest index h such that every part in `[0, h)` has been received. */
    private var consecutiveHeight = 0

    /** True once a RESOURCE_REQ has been issued for this part index. */
    private val requested = BooleanArray(advertisement.totalParts)

    /** Part requests issued but not yet filled (`requested[i] && parts[i]==null`).
     *  Drives [needsRequestRefill] so the request window slides forward in
     *  bursts rather than one map_hash per inbound chunk. Exposed (read-only)
     *  so [LinkResourceReceiver] can detect a "clean round" (this hitting
     *  zero with the resource still incomplete) and invoke [onCleanRound]
     *  to grow the dynamic [window]. */
    var outstanding: Int = 0
        private set

    /**
     * True once a part-less exhausted RESOURCE_REQ has been emitted for the
     * current hashmap boundary, and not yet answered. Cleared by
     * [hashmapUpdate] when the RESOURCE_HMU that answers it extends
     * [hashmapHeight]. Guards [nextRequestBatch] against re-emitting the
     * HMU pull on every call while we wait for the continuation window.
     */
    private var awaitingHmu = false

    /** Receiver-side request window — how many parts we ask for in one
     *  RESOURCE_REQ. Per-resource dynamic state (not a global constant)
     *  so a slow LoRa link converges to a small window while a fast TCP
     *  link can ramp up. Starts at [WINDOW_INITIAL], grows by 1 on a
     *  clean round via [onCleanRound], shrinks by 1 on a stall via
     *  [onStallRetransmit]. Bounded by [windowMin]/[windowMax]. Mirrors
     *  `RNS/Resource.py:191` initialisation + `:617/:900` mutation. */
    var window: Int = WINDOW_INITIAL
        private set

    /** Soft floor for [window]. Raised by 1 each time growth crosses the
     *  [WINDOW_FLEXIBILITY] gap above the current floor — keeps the
     *  long-running average above the starting min once the link has
     *  proved itself, so a single hiccup can't collapse us back to 4. */
    var windowMin: Int = WINDOW_MIN
        private set

    /** Ceiling for [window]. Starts at [WINDOW_MAX_SLOW] (default cap
     *  for unknown / LoRa-class links). Would grow to [WINDOW_MAX_FAST]
     *  on observed-fast RTT throughput — not yet ported (no RTT
     *  measurement on the receiver path). LoRa links would stay at
     *  SLOW regardless, so SLOW-only matches both upstream behaviour
     *  on slow links AND fixes the original RNode-burst bug. Shrinks
     *  by 1-2 on stall via [onStallRetransmit]. */
    var windowMax: Int = WINDOW_MAX_SLOW
        private set

    // ---- EIFR-scaled retransmit watchdog state ----
    //
    // Mirrors upstream `RNS/Resource.py:343-358` per-resource
    // throughput-tracking fields. Used by [watchdogSleepMs] to compute
    // a sleep interval that scales with the link's actual bitrate +
    // the number of outstanding parts, rather than a fixed wall-clock
    // tick. Pre-port we used a fixed 3 s, which fires before a single
    // LoRa chunk's airtime on slow SFs — see the 2026-05-24 dup-chunk
    // postmortem (commit f486222 follow-up).

    /** Wall-clock millis of the most recently accepted chunk OR HMU
     *  extension. The stall watchdog measures `now - lastActivityMs`
     *  against the EIFR-derived expected time-of-flight; resets on
     *  every progress event. Initialised to construction-time [nowMs]
     *  so the first watchdog tick has a sane baseline. */
    var lastActivityMs: Long = nowMs()
        private set

    /** Stall-interval factor on [expectedTofRemainingSeconds]. Starts
     *  at [PART_TIMEOUT_FACTOR] (4); drops to [PART_TIMEOUT_FACTOR_AFTER_RTT]
     *  (2) once we've observed a real REQ→chunk round-trip. Mirrors
     *  `RNS/Resource.py:344-345`. */
    var partTimeoutFactor: Long = PART_TIMEOUT_FACTOR
        private set

    /** Per-resource RTT (seconds) measured from the moment we send a
     *  RESOURCE_REQ to the moment its first chunk arrives. Null until
     *  the first REQ→chunk round-trip completes; then [partTimeoutFactor]
     *  drops to [PART_TIMEOUT_FACTOR_AFTER_RTT]. */
    var rttSeconds: Double? = null
        private set

    /** Bytes received since the last clean-round snapshot — used to
     *  compute [reqDataRttRateBps] = bytes/sec. Updated in [receivePart]
     *  on every accepted chunk. */
    private var rttRxdBytes: Long = 0L

    /** Snapshot of [rttRxdBytes] at the last clean-round point. The
     *  next clean-round's delta divided by elapsed time gives the
     *  observed throughput, which feeds [eifrBps]. */
    private var rttRxdBytesAtPartReq: Long = 0L

    /** Wall-clock millis when the most recent batched RESOURCE_REQ was
     *  sent. Used to (1) measure first-RTT on the first chunk arrival,
     *  and (2) anchor the elapsed-time denominator in the clean-round
     *  throughput calc. Zero before the first REQ goes out. */
    var lastReqSentMs: Long = 0L
        private set

    /** Observed receive throughput (bytes/second) from the last clean
     *  round. Zero until the first clean round completes — until then
     *  EIFR bootstraps from `previous_eifr` or `establishment_cost`
     *  (per `RNS/Resource.py:543-558`). */
    var reqDataRttRateBps: Double = 0.0
        private set

    /** Expected Inflight Rate (bits per second). Set by [updateEifr]
     *  each watchdog tick. Read by [expectedTofRemainingSeconds] to
     *  derive how long the outstanding-parts queue should take to
     *  drain at the current link speed. */
    var eifrBps: Double = 0.0
        private set

    /**
     * Per-segment hashmap window length — how many map_hashes the sender
     * packs per ADV/HMU window. When the advertised part count exceeds the
     * ADV fragment (`partsInAd < totalParts`) the fragment length IS the
     * sender's `HASHMAP_MAX_LEN`, so we adopt it rather than hardcoding a
     * value that might disagree with the peer. When the whole hashmap fit
     * in the ADV there is no HMU and this is unused. Coerced to ≥1 so the
     * `segment * segLen` arithmetic in [hashmapUpdate] never divides by 0.
     */
    private val segLen: Int = when {
        advertisement.partsInAd in 1 until advertisement.totalParts -> advertisement.partsInAd
        // Empty-`m` ADV (§10.4, RNS ≥ 1.6): no fragment to adopt the
        // window length from, so use the fixed class-level value every
        // conformant sender windows HMUs by (§10.4 MTU callout).
        advertisement.partsInAd == 0 -> HASHMAP_MAX_LEN
        else -> advertisement.totalParts.coerceAtLeast(1)
    }

    init {
        val frag = advertisement.hashmap
        for (i in frag.indices) hashmap[i] = frag[i]
        hashmapHeight = frag.size
    }

    val isComplete: Boolean get() = partsReceived == advertisement.totalParts
    val linkId: ByteArray get() = advertisement.linkId

    /** True once every map_hash is known — no further RESOURCE_HMU needed. */
    val hashmapComplete: Boolean get() = hashmapHeight >= advertisement.totalParts

    /**
     * Populated by [assemble] when [ResourceAdvertisement.hasMetadata]
     * is true (§10.2 step 1). Holds the msgpack-decoded metadata map
     * that preceded the actual payload. The canonical key for
     * NomadNet `/file/` responses (upstream `Node.py:128-141`) is
     *
     *   `metadata["name"] = filename_bytes`
     *
     * but the dict is open-ended; future spec or app-defined fields
     * (mime type, size, etc.) ride alongside. Null when the flag is
     * not set or `assemble` hasn't run yet.
     */
    var parsedMetadata: Map<Any?, Any?>? = null
        private set

    /**
     * The body the RESOURCE_PRF proof is hashed over — captured by
     * [assemble] AFTER the integrity check and BEFORE the §10.2 step 1
     * metadata strip, so it is the metadata-inclusive plaintext the
     * sender hashed for its `expected_proof` (§10.2 step 5 / §10.8).
     *
     * Deliberately not the value [assemble] returns: those differ
     * exactly when the ADV's `x` flag is set. Null until a successful
     * [assemble]. See [buildProofPayload].
     */
    private var proofPlaintext: ByteArray? = null

    /**
     * Feed a CONTEXT_RESOURCE chunk's plaintext into the receive buffer.
     * The chunk body is matched against the hashmap to figure out which
     * slot it fills — the wire has no per-chunk index or sequence number.
     *
     * Returns true if the chunk was new (caller should expect more), false
     * if it was a duplicate or didn't match any known slot.
     */
    suspend fun receivePart(chunkPlaintext: ByteArray, crypto: CryptoProvider): Boolean {
        val hash = chunkHash(chunkPlaintext, advertisement.randomHash, crypto)
        // §10.6 interop trap: 4-byte map_hashes are only unique within
        // COLLISION_GUARD_SIZE of a sliding-window position. Searching the
        // whole hashmap risks mis-placing a part on a distant collision, so
        // bound the search to a guard window above the consecutive height,
        // and never past hashmapHeight (the rest isn't known yet).
        val end = minOf(hashmapHeight, consecutiveHeight + COLLISION_GUARD_SIZE)
        for (i in consecutiveHeight until end) {
            if (parts[i] != null) continue
            if (hash.contentEquals(hashmap[i])) {
                // The chunks are slices of a transferSize-byte blob, so the
                // sum of accepted chunk bytes can never legitimately exceed
                // the advertised (parse-capped) transferSize. Refuse a chunk
                // that would — keeps assemble()'s buffer bounded against a
                // peer streaming oversized chunks.
                if (receivedBytes + chunkPlaintext.size > advertisement.transferSize) {
                    return false
                }
                parts[i] = chunkPlaintext
                receivedBytes += chunkPlaintext.size
                partsReceived++
                rttRxdBytes += chunkPlaintext.size
                // First chunk arrival after the most recent REQ — measure
                // the per-resource RTT and drop the timeout factor to the
                // post-RTT setting (mirrors `RNS/Resource.py:839-846` +
                // `:344-345`). Without this the watchdog stays at the
                // conservative 4× factor forever, even after we know the
                // real round-trip time.
                if (rttSeconds == null && lastReqSentMs > 0L) {
                    val now = nowMs()
                    val rttMs = (now - lastReqSentMs).coerceAtLeast(0L)
                    if (rttMs > 0L) {
                        rttSeconds = rttMs / 1000.0
                        partTimeoutFactor = PART_TIMEOUT_FACTOR_AFTER_RTT
                    }
                }
                lastActivityMs = nowMs()
                if (requested[i]) outstanding--
                while (consecutiveHeight < parts.size && parts[consecutiveHeight] != null) {
                    consecutiveHeight++
                }
                return true
            }
        }
        return false
    }

    // ---- EIFR-scaled retransmit watchdog (RNS/Resource.py:543-636) ----

    /** Caller (LinkResourceReceiver.sendResourceReq) invokes this each
     *  time a fresh part-request batch is sent over the wire. Snapshots
     *  the send time so [receivePart] can measure the first-RTT and so
     *  [onCleanRound] can compute observed throughput on the next
     *  clean round. Mirrors upstream's `self.req_sent = time.time()`
     *  set in `request_next` (`Resource.py:982-985`). */
    fun onPartReqSent() {
        lastReqSentMs = nowMs()
    }

    /** Recompute [eifrBps] using the priority order from
     *  `RNS/Resource.py:543-558`:
     *
     *    1. If we have an observed [reqDataRttRateBps] from a prior
     *       clean round, use it (in bits/sec).
     *    2. Else, if a prior resource on this link reported its eifr
     *       ([previousEifrBpsHint]), inherit it.
     *    3. Else, bootstrap from `establishment_cost * 8 / rtt` —
     *       conservative initial estimate based on the bytes spent on
     *       link setup over the LRPROOF RTT. [linkRttSeconds] is the
     *       link's measured handshake RTT.
     *
     * The hint parameters come from the calling [LinkResourceReceiver];
     * Link state (last-resource EIFR, establishment cost) lives there
     * rather than on this Resource so per-resource state stays
     * isolated for testing.
     */
    fun updateEifr(
        linkRttSeconds: Double,
        linkEstablishmentBytes: Long,
        previousEifrBpsHint: Double?,
    ) {
        val rttSec = rttSeconds ?: linkRttSeconds
        eifrBps = when {
            reqDataRttRateBps != 0.0 -> reqDataRttRateBps * 8.0
            previousEifrBpsHint != null -> previousEifrBpsHint
            rttSec > 0.0 -> (linkEstablishmentBytes * 8.0) / rttSec
            // No RTT yet AND no inherited EIFR AND zero bootstrap rtt
            // (the link's handshake didn't measure one). Return a
            // sentinel so the watchdog math doesn't divide by zero;
            // the caller's [watchdogSleepMs] clamps the result.
            else -> 1.0  // 1 bps — drives expectedTof toward the MAX clamp
        }
    }

    /** Expected time-of-flight (seconds) for the parts still in
     *  flight, at the current [eifrBps]. Mirrors `RNS/Resource.py:601`:
     *    `expected_tof_remaining = outstanding_parts × sdu × 8 / eifr`
     *
     *  [sduBytes] is the wire chunk size — the SDU the sender split
     *  with, NOT our own DEFAULT_SDU constant (sender may have chosen
     *  a different SDU based on its link MTU). For our receivers we
     *  approximate it from the resource's [advertisement.transferSize]
     *  divided by [advertisement.totalParts] in [watchdogSleepMs];
     *  the caller doesn't need to know.
     */
    fun expectedTofRemainingSeconds(sduBytes: Int): Double {
        if (eifrBps <= 0.0 || outstanding <= 0) return 0.0
        return (outstanding * sduBytes * 8.0) / eifrBps
    }

    /** Compute the next stall-watchdog sleep interval (ms), mirroring
     *  `RNS/Resource.py:594-606`:
     *
     *    sleep = last_activity + part_timeout_factor × expected_tof
     *          + retry_grace + extra_wait - now
     *
     *  Where:
     *  - `part_timeout_factor` is [partTimeoutFactor] (4 initially, 2 after RTT)
     *  - `expected_tof` is [expectedTofRemainingSeconds]
     *  - `extra_wait` is `retriesUsed × PER_RETRY_DELAY` (0.5 s) —
     *    so each successive retry gets a bigger grace before the next
     *    abandon-tick fires
     *
     *  Returns a non-negative ms duration the caller should `delay()`
     *  before checking for progress. Negative or zero deltas (already
     *  past deadline) clamp to a 1 ms tick so the caller loops promptly.
     *  Clamped to [floorMs, ceilingMs] to keep fast-TCP wakes reasonable
     *  and slow-LoRa wakes from running unbounded.
     */
    fun watchdogSleepMs(
        linkRttSeconds: Double,
        linkEstablishmentBytes: Long,
        previousEifrBpsHint: Double?,
        retriesUsed: Int,
        floorMs: Long,
        ceilingMs: Long,
    ): Long {
        updateEifr(linkRttSeconds, linkEstablishmentBytes, previousEifrBpsHint)
        val sduBytes = if (advertisement.totalParts > 0) {
            (advertisement.transferSize / advertisement.totalParts).toInt().coerceAtLeast(1)
        } else DEFAULT_SDU
        val expectedTof = expectedTofRemainingSeconds(sduBytes)
        val extraWaitSec = retriesUsed * PER_RETRY_DELAY_SEC
        val deadlineMs = lastActivityMs +
            (partTimeoutFactor * expectedTof * 1000.0).toLong() +
            (extraWaitSec * 1000.0).toLong() +
            (RETRY_GRACE_SEC * 1000.0).toLong()
        val sleepMs = (deadlineMs - nowMs()).coerceAtLeast(1L)
        return sleepMs.coerceIn(floorMs, ceilingMs)
    }

    /** Snapshot for the clean-round throughput calc. Called by
     *  [onCleanRound] before the window-growth bookkeeping so the
     *  next round can compute `(rttRxdBytes - rttRxdBytesAtPartReq) /
     *  elapsed`. Mirrors `RNS/Resource.py:912`. */
    private fun snapshotForRateCalc() {
        rttRxdBytesAtPartReq = rttRxdBytes
    }

    /** Inherit the prior Resource's terminal window value so this
     *  Resource doesn't have to re-grow from [WINDOW_INITIAL].
     *  Mirrors `RNS/Resource.py:216-219`. Caller (LinkResourceReceiver)
     *  invokes this immediately after construction, before the first
     *  [nextRequestBatch], from `link.lastResourceWindow`. Bounded by
     *  [windowMax] so a stale inheritance never overshoots the cap.
     *  Inheriting [windowMin] alongside keeps the flexibility-gap
     *  invariant intact. */
    fun seedFromPriorWindow(priorWindow: Int) {
        val clamped = priorWindow.coerceIn(WINDOW_MIN, windowMax)
        window = clamped
        windowMin = (clamped - WINDOW_FLEXIBILITY + 1).coerceAtLeast(WINDOW_MIN)
    }

    /**
     * Diagnostic for a chunk that [receivePart] just rejected. Walks the
     * ENTIRE known hashmap (not just the search window) and returns a
     * one-line classification of why the chunk didn't match. Used by the
     * link-layer receiver to log actionable detail instead of the generic
     * "chunk did not match" — distinguishing wire corruption (no slot
     * anywhere) from duplicate (slot already filled) from out-of-window
     * (slot would match but is below `consecutiveHeight`).
     */
    suspend fun classifyFailedChunk(chunkPlaintext: ByteArray, crypto: CryptoProvider): String {
        val hash = chunkHash(chunkPlaintext, advertisement.randomHash, crypto)
        val hashHex = hash.toHexLower()
        var matchedSlot = -1
        for (i in 0 until hashmapHeight) {
            if (hash.contentEquals(hashmap[i])) { matchedSlot = i; break }
        }
        val sizeInfo = "size=${chunkPlaintext.size}B"
        val stateInfo = "consecutive=$consecutiveHeight/$hashmapHeight totalParts=${advertisement.totalParts} " +
            "received=$partsReceived bytes=$receivedBytes/${advertisement.transferSize}"
        if (matchedSlot < 0) {
            return "WIRE-CORRUPT (no slot anywhere matches hash=$hashHex) — $sizeInfo $stateInfo"
        }
        val filled = parts[matchedSlot] != null
        val inWindow = matchedSlot >= consecutiveHeight &&
            matchedSlot < minOf(hashmapHeight, consecutiveHeight + COLLISION_GUARD_SIZE)
        return when {
            filled -> "DUPLICATE (slot $matchedSlot already filled, hash=$hashHex) — $sizeInfo $stateInfo"
            !inWindow -> "OUT-OF-WINDOW (slot $matchedSlot below consecutive=$consecutiveHeight, hash=$hashHex) — $sizeInfo $stateInfo"
            else -> "UNKNOWN (slot $matchedSlot in window, parts[$matchedSlot] null, hash=$hashHex — should have matched!) — $sizeInfo $stateInfo"
        }
    }

    /** Hex of the first/last few bytes of a chunk for forensic logging. */
    private fun ByteArray.toHexLower(): String =
        joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    /**
     * Apply a RESOURCE_HMU continuation (§10.7). [segment] is the hashmap
     * window index (`part_index // HASHMAP_MAX_LEN` on the sender) and
     * [hashmapBytes] is `hashes × 4` raw map_hashes for that window.
     * Throws [ResourceError] if the window doesn't continue contiguously
     * from the current height — a sequencing error per §10.7.
     */
    fun hashmapUpdate(segment: Int, hashmapBytes: ByteArray) {
        if (hashmapBytes.size % MAPHASH_LEN != 0) {
            throw ResourceError("HMU hashmap length ${hashmapBytes.size} not 4-aligned")
        }
        val base = segment.toLong() * segLen
        if (base != hashmapHeight.toLong()) {
            throw ResourceError(
                "HMU segment $segment (base $base) does not continue height $hashmapHeight"
            )
        }
        val hashes = hashmapBytes.size / MAPHASH_LEN
        // SECURITY (audit): a single HMU window can never legitimately
        // carry more map_hashes than the whole segment has parts.
        if (hashes > advertisement.totalParts) {
            throw ResourceError(
                "HMU window of $hashes hashes exceeds total part count ${advertisement.totalParts}",
            )
        }
        for (i in 0 until hashes) {
            val idx = base.toInt() + i
            if (idx >= hashmap.size) break
            if (hashmap[idx] == null) hashmapHeight++
            hashmap[idx] = hashmapBytes.copyOfRange(i * MAPHASH_LEN, (i + 1) * MAPHASH_LEN)
        }
        // This window answers the pending HMU pull (§10.7) — clear the
        // guard so nextRequestBatch can request the freshly-revealed parts
        // and, when they are all in flight, pull the window after this one.
        awaitingHmu = false
    }

    /**
     * Build the next RESOURCE_REQ (§10.5) for this resource, or null when
     * nothing can be requested right now (transfer complete, or every
     * known part is in flight and we are waiting on chunks / an HMU).
     *
     * A batch is one of two distinct shapes — **never both**:
     *
     *  - **Part request** — up to [maxHashes] not-yet-requested map_hashes
     *    from the known hashmap, `exhausted = false`.
     *  - **HMU pull** — an empty part list with `exhausted = true`, emitted
     *    once the known hashmap has no unrequested parts left and more
     *    hashmap remains.
     *
     * Keeping these separate is load-bearing for interop, not a style
     * choice: upstream RNS and the fwdsvc Go port answer an exhausted
     * RESOURCE_REQ with ONLY a RESOURCE_HMU and **discard the request's
     * map_hash list entirely** (`resource_sender.go`:
     * `if req.Exhausted { serveHmu(req); continue }`, SPEC §10.7). A batch
     * that bundled parts with `exhausted = true` would have every one of
     * those parts silently dropped — which stalled every >74-part inbound
     * image relayed through the Fwd service (2026-05-19). Mobile↔mobile
     * self-roundtrip masked it: our own sender leniently honoured the
     * bundled parts, so only a spec-strict peer exposed the divergence.
     */
    fun nextRequestBatch(maxHashes: Int = REQ_MAX_HASHES): RequestBatch? {
        // Sliding request window (§10.6): never request a part more than
        // [window] indices ahead of the consecutive-received height. A
        // sender only serves a requested part within COLLISION_GUARD_SIZE
        // of that height — request too far ahead and those parts are
        // silently skipped, never delivered, and (flagged `requested`)
        // never re-asked, stalling the transfer. The window slides as
        // consecutiveHeight advances; LinkResourceReceiver.handleChunk
        // pumps a refill once enough parts are in (see [needsRequestRefill]).
        //
        // [window] is a per-resource dynamic value (4 → 10 on slow
        // links, mirrors upstream RNS) — NOT a global constant. Keeps
        // the in-flight count small on lossy/slow paths (RNode TX queue
        // protection) while letting fast paths burst.
        // §10.5 HASHMAP_IS_EMPTY (RNS ≥ 1.6): the ADV carried no map
        // hashes at all, so nothing can be requested — ask for hashmap
        // segment 0 instead, exactly once until an HMU answers.
        if (hashmapHeight == 0 && advertisement.totalParts > 0) {
            if (awaitingHmu) return null
            awaitingHmu = true
            return RequestBatch(emptyList(), exhausted = false, lastMapHash = null, hashmapEmpty = true)
        }
        val effectiveBatch = minOf(maxHashes, window)
        val windowEnd = consecutiveHeight + window
        val collectLimit = minOf(hashmapHeight, windowEnd)
        val out = ArrayList<ByteArray>(effectiveBatch)
        var i = 0
        while (i < collectLimit && out.size < effectiveBatch) {
            if (parts[i] == null && !requested[i]) {
                requested[i] = true
                outstanding++
                out.add(hashmap[i]!!)
            }
            i++
        }
        // A batch carrying parts is always non-exhausted (see kdoc).
        if (out.isNotEmpty()) {
            return RequestBatch(out, exhausted = false, lastMapHash = null)
        }
        // No part is requestable right now. Pull the next hashmap window
        // with a part-less exhausted REQ only when the window has reached
        // the end of the *known* hashmap (windowEnd >= hashmapHeight) and
        // more hashmap remains — exactly one such REQ, until the answering
        // HMU extends hashmapHeight and clears [awaitingHmu]. When the
        // window (not the hashmap) is the limiter, just wait for inbound
        // parts to advance consecutiveHeight and slide the window.
        if (windowEnd >= hashmapHeight &&
            hashmapHeight < advertisement.totalParts &&
            !awaitingHmu
        ) {
            awaitingHmu = true
            // hashmapHeight > 0 is guaranteed here (windowEnd >= hashmapHeight
            // and windowEnd advances from parts we hold; the ADV parser also
            // rejects an empty hashmap for n>0 — M5). Guard the index anyway
            // so a future path can never underflow to hashmap[-1].
            return RequestBatch(
                emptyList(),
                exhausted = true,
                lastMapHash = if (hashmapHeight > 0) hashmap[hashmapHeight - 1] else null,
            )
        }
        return null
    }

    /**
     * True when few enough part requests are still outstanding that the
     * caller should pump another [nextRequestBatch] burst. [LinkResourceReceiver]
     * checks this on every accepted chunk so the request window slides
     * forward in half-window bursts — keeping the pipeline full without
     * emitting a fresh RESOURCE_REQ for every single inbound chunk.
     */
    val needsRequestRefill: Boolean get() = outstanding * 2 < window

    /**
     * Mark a clean request round — all outstanding parts arrived. Grows
     * the receive window by 1 (toward [windowMax]) and, once the window
     * has pulled [WINDOW_FLEXIBILITY] above [windowMin], drags the floor
     * up too so a single later stall can't collapse us all the way back
     * to [WINDOW_INITIAL]. Mirrors `RNS/Resource.py:900-903`.
     *
     * Caller (LinkResourceReceiver.pumpRequests) invokes this when
     * [outstanding] hits zero with the resource still incomplete —
     * exactly the moment upstream RNS detects a clean round.
     */
    fun onCleanRound() {
        // Throughput measurement — mirrors `RNS/Resource.py:905-918`.
        // Compute observed bytes/sec since the last clean round so
        // [updateEifr] can use the actual measured rate (`req_data_rtt_rate`)
        // instead of the bootstrap estimate on the next watchdog tick.
        // Skipped on the very first round (lastReqSentMs == 0) — no
        // baseline to diff against.
        if (lastReqSentMs > 0L) {
            val rttSec = (nowMs() - lastReqSentMs) / 1000.0
            val transferred = rttRxdBytes - rttRxdBytesAtPartReq
            if (rttSec > 0.0 && transferred > 0) {
                reqDataRttRateBps = transferred.toDouble() / rttSec
            }
            snapshotForRateCalc()
        }
        if (window < windowMax) {
            window++
            if ((window - windowMin) > (WINDOW_FLEXIBILITY - 1)) {
                windowMin++
            }
        }
    }

    /**
     * Mark a stall retransmit — the watchdog fired because no part /
     * hashmap progress was seen for a full interval, and we are
     * re-asking. Shrinks the receive window by 1 (toward [windowMin]),
     * and drags the ceiling down too so a recurringly-lossy link
     * eventually settles at a smaller, more reliable burst size.
     * Mirrors `RNS/Resource.py:616-621`.
     *
     * Caller (LinkResourceReceiver.startWatchdog stall branch) invokes
     * this when [progressMark] hasn't advanced over a stall interval
     * and a retransmit REQ is about to fire.
     */
    fun onStallRetransmit() {
        if (window > windowMin) {
            window--
            if (windowMax > windowMin) {
                windowMax--
                if ((windowMax - window) > (WINDOW_FLEXIBILITY - 1)) {
                    windowMax--
                }
            }
        }
    }

    /**
     * Monotonic transfer-progress signal: rises whenever a part is
     * accepted or the hashmap is extended. The retransmit watchdog
     * samples this to tell a stalled transfer from a slow one. Read-only.
     */
    val progressMark: Int get() = partsReceived + hashmapHeight

    /**
     * Build a REQ to re-drive a stalled transfer (loss recovery). RNS is a
     * datagram mesh; a dropped RESOURCE_REQ, part, or HMU otherwise stalls
     * the transfer forever — [nextRequestBatch] will not re-offer a part
     * already flagged `requested`. Unlike it, this re-asks for every
     * still-missing part inside the current window regardless of that flag
     * (the sender re-serves duplicates happily; [receivePart] drops them).
     * When no in-window part is missing the stall is a lost HMU pull, so
     * it re-sends the part-less exhausted REQ. Returns null when nothing is
     * outstanding. Read-only — never mutates resource state, so the
     * watchdog may call it off the packet-handling path.
     */
    fun retransmitBatch(): RequestBatch? {
        // Still no hashmap at all (the HASHMAP_IS_EMPTY request or its HMU
        // was lost): re-ask for segment 0.
        if (hashmapHeight == 0 && advertisement.totalParts > 0) {
            return RequestBatch(emptyList(), exhausted = false, lastMapHash = null, hashmapEmpty = true)
        }
        // Re-ask within the CURRENT (possibly shrunken) window, never
        // beyond it — same constraint as [nextRequestBatch].
        val limit = minOf(hashmapHeight, consecutiveHeight + window)
        val out = ArrayList<ByteArray>(REQ_MAX_HASHES)
        var i = consecutiveHeight
        while (i < limit && out.size < REQ_MAX_HASHES) {
            if (parts[i] == null) out.add(hashmap[i]!!)
            i++
        }
        if (out.isNotEmpty()) {
            return RequestBatch(out, exhausted = false, lastMapHash = null)
        }
        if (hashmapHeight < advertisement.totalParts) {
            // See the twin guard in nextRequestBatch — hashmapHeight > 0 here,
            // but never index hashmap[-1] even if a future path breaks that. M5.
            return RequestBatch(
                emptyList(),
                exhausted = true,
                lastMapHash = if (hashmapHeight > 0) hashmap[hashmapHeight - 1] else null,
            )
        }
        return null
    }

    /**
     * After all parts are present, reassemble + verify. Returns the inner
     * payload bytes (post-decompress, post-randomHash-strip, integrity-
     * verified). Throws [ResourceError] on any failure.
     */
    suspend fun assemble(crypto: CryptoProvider): ByteArray {
        if (!isComplete) {
            throw ResourceError("incomplete resource: $partsReceived/${advertisement.totalParts} parts")
        }
        // Single-pass concat: pre-size + copy, instead of repeated +-allocation
        // (O(n²) on big resources).
        val totalSize = parts.sumOf {
            requireNotNull(it) { "internal: null part after isComplete" }.size.toLong()
        }
        // Defense in depth — receivePart already caps the running total,
        // but never allocate a buffer larger than the advertised transfer.
        if (totalSize > advertisement.transferSize) {
            throw ResourceError(
                "reassembled size $totalSize exceeds advertised transferSize " +
                    "${advertisement.transferSize}",
            )
        }
        val concatenated = ByteArray(totalSize.toInt())
        var off = 0
        for (p in parts) {
            val pp = p!!
            pp.copyInto(concatenated, off)
            off += pp.size
        }
        val outerPlaintext = if (advertisement.encrypted) {
            runCatching { link.decryptWithDerivedKey(concatenated, linkKey) }
                .getOrElse { throw ResourceError("outer decrypt failed: ${it.message}") }
        } else {
            concatenated
        }
        if (outerPlaintext.size < RANDOM_HASH_SIZE) {
            throw ResourceError("outer plaintext too short: ${outerPlaintext.size} bytes")
        }
        // v0.1.75: per upstream Resource.py:931-933, the leading 4-byte
        // random_hash prefix is just STRIPPED — not compared to
        // advertisement.r. Sender-side `RNS.Identity.get_random_hash()[:4]`
        // (line 567) is a fresh random call, distinct from `self.random_hash`
        // which the advertisement's `r` field carries. Integrity is
        // proven by the SHA256(data || random_hash) == adv.h check
        // below; the prefix bytes don't need to match anything.
        val maybeCompressed = outerPlaintext.copyOfRange(RANDOM_HASH_SIZE, outerPlaintext.size)
        val data = if (advertisement.compressed) {
            // Cap decompressed output at the advertised dataSize plus a
            // small tolerance for the leading randomHash slice — the
            // caller verifies the integrity hash on the raw inner bytes
            // afterward, so any genuine decompression that fits the cap
            // by ≤256 B is safe to accept. A bz2 bomb that lies about
            // dataSize is already rejected at parse time (S2 cap on
            // dataSize); this is defense in depth.
            val cap = (advertisement.dataSize + 256).coerceAtMost(MAX_RESOURCE_BYTES).toInt()
            runCatching { bz2Decompress(maybeCompressed, maxBytes = cap) }
                .getOrElse { throw ResourceError("bz2 decompress failed: ${it.message}") }
        } else {
            maybeCompressed
        }
        // Verify integrity: sha256(data || randomHash) == adv.h. Per
        // §10.2 step 5 the hash input is the post-decompression body
        // (INCLUDING the metadata prefix, if any) — so we verify
        // BEFORE stripping the metadata. Otherwise a peer could mint
        // a fake metadata prefix without invalidating the integrity
        // check.
        val verifyInput = ByteArray(data.size + advertisement.randomHash.size).also {
            data.copyInto(it, 0)
            advertisement.randomHash.copyInto(it, data.size)
        }
        val computed = crypto.sha256(verifyInput)
        if (!computed.contentEquals(advertisement.hash)) {
            throw ResourceError("integrity hash mismatch")
        }

        // §10.8: the RESOURCE_PRF is hashed over THIS body — the
        // integrity-verified, metadata-INCLUSIVE plaintext — not over
        // what this function returns. Captured here, before the strip
        // below, so `buildProofPayload` cannot be handed the stripped
        // form. See its KDoc for what went wrong when it could.
        proofPlaintext = data

        // §10.2 step 1 metadata prefix strip. When the ADV's
        // has_metadata flag (bit 5 of f) is set, the body starts with
        //   length(3, big-endian uint24) || msgpack(metadata_dict)
        // followed by the actual payload. Used by upstream NomadNet
        // `/file/` responses (Node.py:128-141) to deliver the file's
        // filename + size to the client. v1.1.24 adds the receive-
        // side strip; pre-fix `assemble` returned the bytes verbatim
        // including the prefix, which made the file response
        // indistinguishable from a malformed page response.
        if (!advertisement.hasMetadata) {
            return data
        }
        if (data.size < METADATA_LENGTH_PREFIX_SIZE) {
            throw ResourceError(
                "has_metadata but body too small for length prefix: ${data.size}B"
            )
        }
        val declaredLen =
            ((data[0].toInt() and 0xFF) shl 16) or
            ((data[1].toInt() and 0xFF) shl 8) or
             (data[2].toInt() and 0xFF)
        val prefixEnd = METADATA_LENGTH_PREFIX_SIZE + declaredLen
        if (declaredLen < 0 || prefixEnd > data.size) {
            throw ResourceError(
                "has_metadata declared length $declaredLen exceeds body (${data.size}B)"
            )
        }
        val metadataBytes = data.copyOfRange(METADATA_LENGTH_PREFIX_SIZE, prefixEnd)
        parsedMetadata = runCatching {
            val decoded = MessagePack.decode(metadataBytes)
            decoded as? Map<*, *>
        }.getOrNull()?.let { rawMap ->
            // msgpack maps decode as Map<Any?, Any?>; coerce the
            // public-facing type for caller convenience.
            @Suppress("UNCHECKED_CAST")
            rawMap as Map<Any?, Any?>
        } ?: throw ResourceError("metadata msgpack decode failed or not a map")

        return data.copyOfRange(prefixEnd, data.size)
    }

    /**
     * Build the CONTEXT_RESOURCE_PRF payload to stop the sender's retry
     * loop. Caller wraps in a PACKET_PROOF flags=0x0F, dest=link_id,
     * context=0x05 packet and sends.
     *
     * Layout: adv.h(32) || sha256(plain || adv.h)(32) = 64 bytes.
     *
     * MUST be called after a successful [assemble], and takes its input
     * from that call rather than from an argument. The distinction is
     * the whole point:
     *
     * §10.2 step 5 computes the sender's `expected_proof` over "the
     * original uncompressed plaintext — the caller's input, INCLUDING
     * any metadata prefix from step 1". §10.8 orders the receiver the
     * same way: step 5 hashes the body, and step 6 peels the metadata
     * off *afterwards*, purely as a delivery concern. So the proof
     * input is the metadata-inclusive body, which is NOT what [assemble]
     * returns when the ADV's `x` flag is set.
     *
     * This used to take the body as a parameter, and the one caller
     * passed `assemble()`'s return value. With no metadata that is the
     * same array and the proof was correct, which is why it went
     * unnoticed; with metadata — exactly what upstream NomadNet `/file/`
     * responses carry (`Node.py:128-141`) — it hashed the stripped body,
     * producing a proof the sender rejects. The sender then retransmits
     * the whole resource until its watchdog cancels, which looks like a
     * flaky link rather than a wrong hash.
     */
    suspend fun buildProofPayload(crypto: CryptoProvider): ByteArray {
        val plain = proofPlaintext
            ?: throw ResourceError("buildProofPayload before a successful assemble()")
        val proofInput = ByteArray(plain.size + advertisement.hash.size).also {
            plain.copyInto(it, 0)
            advertisement.hash.copyInto(it, plain.size)
        }
        val proofHash = crypto.sha256(proofInput)
        return ByteArray(advertisement.hash.size + proofHash.size).also {
            advertisement.hash.copyInto(it, 0)
            proofHash.copyInto(it, advertisement.hash.size)
        }
    }

    /**
     * Sender-side bundle for ONE transfer segment, produced by
     * [buildOutbound] (which returns one per segment — a single-segment
     * transfer is a list of one). All fields are ready-to-wire:
     *
     *   - [advBodyCipher] goes into a CTX_RESOURCE_ADV DATA packet body.
     *   - Each [chunks] entry goes into a CTX_RESOURCE DATA packet body.
     *
     * [advertisement] is exposed for inspection / sanity assertions and
     * mirrors what the receiver parses out of [advBodyCipher]; its
     * `hashmap` field is only the first ADV window (§10.4).
     *
     * [fullHashmap] is every 4-byte map_hash for the segment — the sender
     * needs the whole map (not just the ADV window) to look up requested
     * chunks and to build RESOURCE_HMU continuation windows (§10.7).
     */
    data class OutboundResource(
        val advertisement: ResourceAdvertisement,
        val advBodyCipher: ByteArray,
        val chunks: List<ByteArray>,
        val fullHashmap: List<ByteArray>,
        /** Packed ADV dict before link encryption. A §10.4 ADV
         *  retransmit re-encrypts this (fresh IV → fresh packet hash, so
         *  a relay's dedup hashlist doesn't swallow the retry), exactly
         *  as upstream rebuilds the advertisement packet. */
        val advBodyPlain: ByteArray,
        /** §10.2 step 5 `expected_proof = SHA-256(plaintext || hash)` —
         *  what a RESOURCE_PRF must carry in bytes [32:64] (§10.8). */
        val expectedProof: ByteArray,
    )

    companion object {
        const val RANDOM_HASH_SIZE = 4
        const val MAPHASH_LEN = 4
        /** §10.2 step 1 — the metadata prefix length is a 3-byte
         *  big-endian uint24. Caps the metadata at 16 MiB which is
         *  more than enough for `{"name": filename}` (typical ~30 B)
         *  but generous for future metadata extensions. */
        const val METADATA_LENGTH_PREFIX_SIZE = 3
        /** §10.4 — `⌊(RNS.Link.MDU − 134) / 4⌋`. With the default
         *  MTU=500, `Link.MDU = ⌊(500−1−19−48)/16⌋·16 − 1 = 431`, so this
         *  is `⌊(431 − 134) / 4⌋ = 74` (verified against upstream
         *  `RNS/Resource.py` + `RNS/Link.py` and the fwdsvc Go port).
         *  This MUST equal upstream RNS's value: an upstream receiver
         *  places RESOURCE_HMU windows at `segment_index · HASHMAP_MAX_LEN`
         *  using ITS constant, so the sender's window length has to match
         *  bytewise. (The receive side does NOT hardcode it — it adopts
         *  the sender's window length from the ADV fragment; see
         *  [Resource]'s `segLen`.) */
        const val HASHMAP_MAX_LEN = 74

        /** §10.11 — payloads larger than this are split into multiple
         *  segments (`1 MiB − 1`, upstream `Resource.MAX_EFFICIENT_SIZE`). */
        const val MAX_EFFICIENT_SIZE = 1 * 1024 * 1024 - 1

        /** Hard cap on a segment's advertised part count `n`. `parts` and
         *  `hashmap` are pre-sized from `n`, so an unbounded `n` is an
         *  allocation-DoS vector independent of the transferSize cap.
         *  16384 parts comfortably covers a full ~1 MiB segment (~2260
         *  parts at SDU 464) with headroom. */
        const val MAX_RESOURCE_PARTS = 16384

        /** §10.11 — cap on total segments `l`. Bounds the multi-segment
         *  reassembly accumulator; 8 segments ≈ 8 MiB at MAX_EFFICIENT_SIZE. */
        const val MAX_RESOURCE_SEGMENTS = 8

        /** Cap on the running total of a multi-segment transfer's
         *  reassembled bytes — defends the [LinkResourceReceiver]
         *  accumulator the way [MAX_RESOURCE_BYTES] defends one segment. */
        const val MAX_MULTISEGMENT_BYTES = 8L * 1024 * 1024

        /** §10.6 / §10.10 — receiver-side part-match search window. Map
         *  hashes are only unique within `2·WINDOW_MAX + HASHMAP_MAX_LEN`
         *  of a sliding-window position; bounding the [Resource.receivePart]
         *  search to this guard avoids mis-placing a part on a distant
         *  4-byte collision. `2·75 + 74 = 224` (upstream value). */
        const val COLLISION_GUARD_SIZE = 224

        /**
         * §10.2 step 7 — cap on random-hash regenerations when the
         * hashmap collides inside [COLLISION_GUARD_SIZE].
         *
         * A 4-byte map_hash collision inside the guard window has odds
         * around 1e-4 even on a full ~1 MiB segment, and each retry is
         * independent, so exhausting eight is not something that happens
         * to a real payload. The cap exists so a pathological body fails
         * loudly at construction instead of looping forever — and so the
         * failure names the reason, rather than surfacing later as a
         * transfer that silently never completes.
         */
        const val MAX_COLLISION_RETRIES = 8

        /**
         * §10.2 step 7 — true when any two map_hashes within
         * [COLLISION_GUARD_SIZE] indices of each other are equal.
         *
         * The receiver disambiguates an inbound part only within that
         * window (§10.6), so a collision inside it makes a part
         * un-placeable: the transfer stalls with no error on either
         * side, because a part that cannot be placed is simply dropped.
         * Outside the window a repeat is harmless, which is why this is
         * a sliding check and not a global uniqueness test.
         *
         * O(n) via a last-seen map keyed on the 4 bytes packed into an
         * Int, rather than the O(n · 224) pairwise scan — a full
         * MAX_RESOURCE_PARTS segment would otherwise cost ~3.6M
         * comparisons on every send.
         */
        internal fun hashmapHasGuardCollision(hashmap: List<ByteArray>): Boolean {
            val lastSeen = HashMap<Int, Int>(hashmap.size * 2)
            for ((index, h) in hashmap.withIndex()) {
                val key = ((h[0].toInt() and 0xFF) shl 24) or
                    ((h[1].toInt() and 0xFF) shl 16) or
                    ((h[2].toInt() and 0xFF) shl 8) or
                    (h[3].toInt() and 0xFF)
                val prev = lastSeen.put(key, index)
                if (prev != null && index - prev < COLLISION_GUARD_SIZE) return true
            }
            return false
        }

        /** Receiver-side request window: the most parts the receiver keeps
         *  requested ahead of its consecutive-received height. A sender
         *  only serves a requested part within [COLLISION_GUARD_SIZE] of
         *  that height (§10.6) — request further ahead and the sender
         *  silently skips those parts, the transfer stalls, and (the slots
         *  being flagged `requested`) they are never re-asked. Keeping the
         *  window well under the guard, with margin for the sender's
         *  lagging view of our height, guarantees every requested part is
         *  servable. Upstream RNS grows a window 4→48 dynamically; we use a
         *  fixed 96 — larger than one HMU hashmap segment (74) for
         *  throughput, comfortably under the 224 guard. */
        /** Per-resource initial request window (parts per RESOURCE_REQ).
         *  Mirrors upstream RNS `Resource.WINDOW = 4` (`RNS/Resource.py:58`).
         *  Each resource starts asking for 4 parts at a time; the window
         *  grows on clean rounds (see [WINDOW_MAX_SLOW] / [WINDOW_MAX_FAST])
         *  and shrinks on stall retransmits. Replaces the previous fixed
         *  REQUEST_WINDOW = 96 which over-drove RNode's TX queue and
         *  caused 0-of-N delivery on LoRa (observed 2026-05-24). */
        const val WINDOW_INITIAL = 4

        /** Per-resource floor for [WINDOW_INITIAL] growth/shrink (parts).
         *  Mirrors upstream `Resource.WINDOW_MIN = 2`. */
        const val WINDOW_MIN = 2

        /** Ceiling for the request window on slow links (parts). Default
         *  cap until the link is observed to sustain `RATE_FAST`. LoRa
         *  links (~12 kbps) stay at this ceiling indefinitely — exactly
         *  what we want for RNode-mediated transfers. Mirrors upstream
         *  `Resource.WINDOW_MAX_SLOW = 10`. */
        const val WINDOW_MAX_SLOW = 10

        /** Ceiling for the request window on fast links (parts). Only
         *  used after the link is measured at > [RATE_FAST] for
         *  [FAST_RATE_THRESHOLD] consecutive request rounds. Mirrors
         *  upstream `Resource.WINDOW_MAX_FAST = 75`. */
        const val WINDOW_MAX_FAST = 75

        /** Global ceiling used when sizing receiver-side state arrays
         *  ([COLLISION_GUARD_SIZE]); the actual window cap is
         *  [WINDOW_MAX_SLOW] or [WINDOW_MAX_FAST] per-link. Mirrors
         *  upstream `Resource.WINDOW_MAX = WINDOW_MAX_FAST`. */
        const val WINDOW_MAX = WINDOW_MAX_FAST

        /** Minimum spread between `window_min` and `window_max` per
         *  resource — protects against the window collapsing onto a
         *  single value after repeated growth/shrink cycles. Mirrors
         *  upstream `Resource.WINDOW_FLEXIBILITY = 4`. */
        const val WINDOW_FLEXIBILITY = 4

        /** Watchdog stall-interval factor on [expectedTofRemainingSeconds]
         *  before any per-resource RTT has been observed. Mirrors
         *  upstream `RNS/Resource.py:126 PART_TIMEOUT_FACTOR = 4`. */
        const val PART_TIMEOUT_FACTOR: Long = 4L

        /** Watchdog stall-interval factor once a real REQ→chunk round-
         *  trip has been observed. Tighter than [PART_TIMEOUT_FACTOR]
         *  because we have a real measurement to anchor on. Mirrors
         *  upstream `RNS/Resource.py:127 PART_TIMEOUT_FACTOR_AFTER_RTT = 2`. */
        const val PART_TIMEOUT_FACTOR_AFTER_RTT: Long = 2L

        /** Extra grace per retry attempt (seconds). Each successive
         *  watchdog retry adds this to the next sleep so a pathologically
         *  slow link gets progressively more patience before abandoning.
         *  Mirrors upstream `RNS/Resource.py:135 PER_RETRY_DELAY = 0.5`. */
        const val PER_RETRY_DELAY_SEC: Double = 0.5

        /** Slack added on top of the EIFR-derived expected time-of-flight
         *  to absorb single-packet jitter without firing a stall.
         *  Mirrors upstream `RNS/Resource.py:134 RETRY_GRACE_TIME = 0.25`. */
        const val RETRY_GRACE_SEC: Double = 0.25

        /** Max map_hashes the receiver packs into one RESOURCE_REQ so the
         *  request body stays inside a single link packet (§10.5). */
        const val REQ_MAX_HASHES = 80
        /** Hard cap on advertised transferSize / dataSize (security S2,
         *  v0.1.55). 2 MiB covers any real NomadNet page (typical 5-50 KB)
         *  plus headroom for `/file/` downloads, but well under
         *  small-device OOM thresholds. A misbehaving / hostile node can
         *  advertise gigabyte-scale resources and our pre-allocated
         *  buffers in [assemble] would happily try to satisfy them.
         *  Pre-v0.1.55 the only effective bound was HASHMAP_MAX_LEN
         *  (~33 KB raw), but post-decompression had no cap at all — a
         *  small bz2 bomb bypassed the chunk-count limit entirely. */
        const val MAX_RESOURCE_BYTES = 2 * 1024 * 1024L
        /** Per-chunk SDU (matches Link.MDU on the sender side: MTU minus
         *  header (~19) minus Token overhead (~48). Used to compute
         *  total_parts when ADV doesn't pin it explicitly. */
        /**
         * Per SPEC §10.2 step 6 + upstream `RNS/Resource.py:338`:
         *   SDU = link.mtu - HEADER_MAXSIZE - IFAC_MIN_SIZE
         *       = 500 - 35 - 1
         *       = 464
         *
         * Pre-v1.1.20 used 433 which was a guess based on conservative
         * payload sizing. The mismatch broke Sideband interop: upstream
         * RNS receiver allocates `parts = [None] * ceil(t / 464)` slots,
         * but our hashmap_raw carried `ceil(t / 433)` entries — MORE
         * than the receiver's allocated array. Upstream
         * `hashmap_update` would IndexError on the extra entries, the
         * `accept()` try/except silently dropped the Resource, and the
         * receiver never sent a CTX_RESOURCE_REQ in response.
         *
         * Mobile↔mobile worked because OUR receiver derives total_parts
         * from `n` (our advertised count) rather than `t / sdu`, so our
         * own sender's chunk count matched our own receiver's slot
         * allocation. The bug only surfaced cross-implementation.
         *
         * Discovered 2026-05-13 by diff'ing upstream Resource.py:338
         * after the q-key fix (v1.1.19) didn't move the needle on
         * mobile→Sideband image sends.
         */
        const val DEFAULT_SDU = 464

        /** Upstream `Reticulum.HEADER_MAXSIZE` — HEADER_2 header length
         *  (flags + hops + transport_id(16) + dest(16) + context = 35). */
        const val HEADER_MAXSIZE = 35
        /** Upstream `Reticulum.HEADER_MINSIZE` — HEADER_1 header length. */
        const val HEADER_MINSIZE = 19
        /** Upstream `Reticulum.IFAC_MIN_SIZE`. */
        const val IFAC_MIN_SIZE = 1
        /** Upstream `Identity.TOKEN_OVERHEAD` (IV 16 + HMAC 32). */
        const val TOKEN_OVERHEAD = 48
        /** Upstream `Identity.AES256_BLOCKSIZE`. */
        const val AES_BLOCKSIZE = 16

        /**
         * §10.2 step 6 — outbound part size for a link whose negotiated
         * MTU (§6.6) is [mtu]: `link.mtu − HEADER_MAXSIZE − IFAC_MIN_SIZE`
         * (`RNS/Resource.py:346-347`). 464 at the base MTU of 500, 1028
         * on a link that settled 1064. NOT the fixed `Resource.SDU`.
         */
        fun sduForMtu(mtu: Int): Int = mtu - HEADER_MAXSIZE - IFAC_MIN_SIZE

        /**
         * Instance `link.mdu` for a link MTU of [mtu] — upstream
         * `Link.update_mdu`: `⌊(mtu − IFAC_MIN − HEADER_MIN − TOKEN_OVERHEAD)
         * / 16⌋ · 16 − 1`. 431 at MTU 500. Governs the §11.1 single-packet
         * vs Resource REQUEST split and the §10.4 advertisement fit.
         */
        fun linkMduForMtu(mtu: Int): Int =
            ((mtu - IFAC_MIN_SIZE - HEADER_MINSIZE - TOKEN_OVERHEAD) / AES_BLOCKSIZE) * AES_BLOCKSIZE - 1

        /** §10.4 — advertisement retransmits before the sender cancels
         *  (upstream `Resource.MAX_ADV_RETRIES = 4`). */
        const val MAX_ADV_RETRIES = 4
        /** Upstream `Resource.PROCESSING_GRACE = 1.0` s, added to the ADV
         *  watchdog timeout. */
        const val PROCESSING_GRACE_MS = 1_000L
        /** Upstream `Link.TRAFFIC_TIMEOUT_FACTOR = 6` — the default
         *  resource timeout is `link.rtt × 6`. */
        const val TRAFFIC_TIMEOUT_FACTOR = 6

        /** §10.4 / upstream `Resource.__watchdog_job` ADVERTISED branch:
         *  wait `timeout + PROCESSING_GRACE` after each ADV send, where
         *  `timeout = link.rtt × TRAFFIC_TIMEOUT_FACTOR`. */
        fun advRetryIntervalMs(linkRttSeconds: Double): Long =
            (linkRttSeconds * TRAFFIC_TIMEOUT_FACTOR * 1000.0).toLong().coerceAtLeast(0L) +
                PROCESSING_GRACE_MS

        /** Upstream `Resource.MAX_RETRIES = 16`. */
        const val SENDER_MAX_RETRIES = 16
        /** Upstream `Resource.SENDER_GRACE_TIME = 10.0` s. */
        const val SENDER_GRACE_MS = 10_000L
        /** Upstream `Resource.PER_RETRY_DELAY = 0.5` s. */
        const val SENDER_PER_RETRY_DELAY_MS = 500L

        /**
         * How long a sender waits with no RESOURCE_REQ before it gives up
         * on a transfer. Upstream `Resource.__watchdog_job`, TRANSFERRING
         * branch on the initiator (`RNS/Resource.py` →
         * `max_wait = self.rtt * self.timeout_factor * self.max_retries
         * + self.sender_grace_time + max_extra_wait`):
         * `rtt × TRAFFIC_TIMEOUT_FACTOR × MAX_RETRIES + SENDER_GRACE_TIME
         * + Σ(r+1)·PER_RETRY_DELAY` for r in 0 until MAX_RETRIES.
         *
         * Idle-based, measured from the last request, never a total for
         * the whole transfer: SPEC §10 ("Do not measure the deadline from
         * the first segment") — a total is unmeetable on a slow multi-hop
         * link and kills a transfer that is still moving (#71).
         */
        fun senderIdleTimeoutMs(linkRttSeconds: Double): Long {
            val extraWait = (1..SENDER_MAX_RETRIES).sumOf { it * SENDER_PER_RETRY_DELAY_MS }
            val rttPart = (linkRttSeconds.coerceAtLeast(0.0) * TRAFFIC_TIMEOUT_FACTOR *
                SENDER_MAX_RETRIES * 1000.0).toLong()
            return rttPart + SENDER_GRACE_MS + extraWait
        }

        /** §10.5 RESOURCE_REQ first-byte values. */
        const val HASHMAP_IS_NOT_EXHAUSTED = 0x00
        const val HASHMAP_IS_EXHAUSTED = 0xFF
        /** RNS ≥ 1.6: the ADV carried an empty `m`; requests HMU segment 0,
         *  no last_map_hash, no parts. */
        const val HASHMAP_IS_EMPTY = 0xFE

        /**
         * Compute the 4-byte chunk identity hash that the sender's hashmap
         * stores: SHA-256(chunkPlaintext || randomHash) truncated to 4 bytes.
         */
        suspend fun chunkHash(chunk: ByteArray, randomHash: ByteArray, crypto: CryptoProvider): ByteArray {
            val input = ByteArray(chunk.size + randomHash.size).also {
                chunk.copyInto(it, 0)
                randomHash.copyInto(it, chunk.size)
            }
            return crypto.sha256(input).copyOfRange(0, MAPHASH_LEN)
        }

        /**
         * Build the outbound wire bytes for a Resource carrying [plain]
         * over the active link. Returns one [OutboundResource] per
         * transfer segment (§10.11) — a payload that fits one segment is
         * a list of one. Mirror of upstream `RNS.Resource.advertise()` /
         * the wire algorithm in §10.2 + §10.4 + §10.11:
         *
         *  1. Split [plain] into ≤[MAX_EFFICIENT_SIZE] segment bodies.
         *  2. Per segment: prepend a 4-byte random_hash and Token-encrypt
         *     the whole (`random_hash || body`) blob — the OUTER encrypt;
         *     chunks are slices of that ciphertext, not encrypted per part.
         *  3. Split the outer ciphertext into ≤[sdu]-byte chunks.
         *  4. Compute the per-chunk hashmap `SHA-256(chunk || random_hash)[:4]`.
         *  5. Compute integrity `SHA-256(body || random_hash)`.
         *  6. Pack the advertisement msgpack dict. The ADV's `m` carries
         *     only the first [HASHMAP_MAX_LEN] map_hashes (§10.4); the rest
         *     ride RESOURCE_HMU. `o` carries segment 1's integrity hash on
         *     every segment so the receiver can correlate them.
         *
         * Payloads beyond [HASHMAP_MAX_LEN] chunks are no longer rejected —
         * the receiver pulls the remaining hashmap via RESOURCE_HMU. The
         * total is bounded by [MAX_MULTISEGMENT_BYTES].
         */
        suspend fun buildOutbound(
            plain: ByteArray,
            link: TokenCrypto,
            linkKey: ByteArray,
            linkId: ByteArray,
            crypto: CryptoProvider,
            requestId: ByteArray? = null,
            /** §10.2 step 6 part size — pass [sduForMtu] of the link's
             *  negotiated MTU. Defaults to the base-MTU value (464). */
            sdu: Int = DEFAULT_SDU,
            /** §10.4 / §11.1: with [requestId] set, true marks this the
             *  body of a RESPONSE (`p` flag), false the body of a REQUEST
             *  sent as a Resource (`u` flag). Ignored without a requestId. */
            isResponse: Boolean = true,
            /** The link's instance `mdu` ([linkMduForMtu]). An ADV whose
             *  packed dict exceeds it is sent with an empty `m` (§10.4,
             *  RNS ≥ 1.6) and the receiver pulls hashmap segment 0 with
             *  HASHMAP_IS_EMPTY. */
            linkMdu: Int = linkMduForMtu(LINK_BASE_MTU),
        ): List<OutboundResource> {
            require(plain.size.toLong() <= MAX_MULTISEGMENT_BYTES) {
                "payload ${plain.size}B exceeds MAX_MULTISEGMENT_BYTES=$MAX_MULTISEGMENT_BYTES"
            }
            require(sdu > 0) { "sdu must be positive, got $sdu" }
            if (requestId != null) {
                require(requestId.size == 16) { "requestId must be 16 bytes, got ${requestId.size}" }
            }

            // §10.11 step 1: split into ≤MAX_EFFICIENT_SIZE segment bodies.
            val segmentBodies = mutableListOf<ByteArray>()
            var p = 0
            while (p < plain.size) {
                val e = (p + MAX_EFFICIENT_SIZE).coerceAtMost(plain.size)
                segmentBodies.add(plain.copyOfRange(p, e))
                p = e
            }
            if (segmentBodies.isEmpty()) segmentBodies.add(ByteArray(0))
            val totalSegments = segmentBodies.size
            check(totalSegments <= MAX_RESOURCE_SEGMENTS) {
                "payload needs $totalSegments segments > MAX_RESOURCE_SEGMENTS=$MAX_RESOURCE_SEGMENTS"
            }

            // Per-segment core wire bytes. Built for every segment up front
            // so the `o` (original hash) field can carry segment 1's
            // integrity hash on every ADV (§10.11).
            class SegCore(
                val randomHash: ByteArray,
                val chunks: List<ByteArray>,
                val fullHashmap: List<ByteArray>,
                val integrityHash: ByteArray,
                val expectedProof: ByteArray,
                val transferSize: Long,
            )
            val cores = segmentBodies.map { body ->
                // §10.2 step 7: a 4-byte map_hash collision within
                // COLLISION_GUARD_SIZE makes the colliding part
                // un-placeable at the receiver, which disambiguates an
                // inbound part only within that window (§10.6). Upstream
                // detects this at construction time and regenerates the
                // random hash, recomputing the whole hashmap — so the
                // retry has to redo the segment, not just the map: the
                // random hash salts the chunk hashes, the integrity hash
                // and the outer prefix alike.
                var core: SegCore? = null
                var collisionRetries = 0
                while (core == null) {
                val randomHash = crypto.randomBytes(RANDOM_HASH_SIZE)
                // §10.2 step 1-2: prepend random_hash, outer-encrypt the blob.
                // The receiver strips these 4 bytes after the outer-decrypt
                // without comparing them to anything (§10.8) — reusing
                // `randomHash` as the prefix is wire-correct.
                val outerPlain = ByteArray(randomHash.size + body.size).also {
                    randomHash.copyInto(it, 0)
                    body.copyInto(it, randomHash.size)
                }
                val outerCipher = link.encryptWithDerivedKey(outerPlain, linkKey)
                // §10.2 step 6: slice into sdu-sized chunks.
                val chunks = mutableListOf<ByteArray>()
                var offset = 0
                while (offset < outerCipher.size) {
                    val end = (offset + sdu).coerceAtMost(outerCipher.size)
                    chunks.add(outerCipher.copyOfRange(offset, end))
                    offset = end
                }
                if (chunks.isEmpty()) chunks.add(ByteArray(0))
                check(chunks.size <= MAX_RESOURCE_PARTS) {
                    "segment too large (${chunks.size} chunks > MAX_RESOURCE_PARTS=$MAX_RESOURCE_PARTS)"
                }
                // §10.2 step 7: hashmap[i] = SHA-256(chunk_i || random_hash)[:4]
                val fullHashmap = chunks.map { chunkHash(it, randomHash, crypto) }
                if (hashmapHasGuardCollision(fullHashmap)) {
                    collisionRetries++
                    check(collisionRetries < MAX_COLLISION_RETRIES) {
                        "hashmap still collides after $MAX_COLLISION_RETRIES random-hash " +
                            "regenerations (${chunks.size} parts) — refusing to send a " +
                            "resource the receiver cannot reassemble"
                    }
                    continue
                }
                // §10.2 step 5: hash = SHA-256(plaintext || random_hash) and
                // expected_proof = SHA-256(plaintext || hash), both over the
                // uncompressed segment body (we never send metadata).
                val integrityHash = crypto.sha256(body + randomHash)
                core = SegCore(
                    randomHash = randomHash,
                    chunks = chunks,
                    fullHashmap = fullHashmap,
                    integrityHash = integrityHash,
                    expectedProof = crypto.sha256(body + integrityHash),
                    transferSize = outerCipher.size.toLong(),
                )
                }
                core
            }
            // §10.11 — `o` is the first segment's integrity hash everywhere.
            val originalHash = cores[0].integrityHash
            // §10.4 `d` — total uncompressed size of the WHOLE resource
            // (all segments, incl. metadata — we send none), carried
            // unchanged on every segment's ADV (`Resource.py:1317`
            // `self.d = resource.total_size`). Not the segment size.
            val totalDataSize = plain.size.toLong()
            val isReq = requestId != null && !isResponse
            val isResp = requestId != null && isResponse

            return cores.mapIndexed { idx, core ->
                // §10.4: the ADV's `m` carries only the first HASHMAP_MAX_LEN
                // map_hashes; the rest are pulled via RESOURCE_HMU (§10.7).
                var advWindow = core.fullHashmap.take(HASHMAP_MAX_LEN)
                // Flags (§10.4): 0x01 e, 0x04 s, 0x08 u (request body),
                // 0x10 p (response body).
                val flags = 0x01 or
                    (if (totalSegments > 1) 0x04 else 0) or
                    (if (isReq) 0x08 else 0) or
                    (if (isResp) 0x10 else 0)

                // All 11 keys on every ADV — upstream RNS Resource.py:1373
                // unpacks `q` (and the rest) with no KeyError guard, so a
                // missing key breaks mobile→Sideband. `q` encodes null as
                // msgpack nil (0xC0), matching upstream's `self.q = None`.
                fun packAdv(window: List<ByteArray>): ByteArray {
                    val hashmapBytes = ByteArray(window.sumOf { it.size }).also {
                        var off = 0
                        for (h in window) {
                            h.copyInto(it, off)
                            off += h.size
                        }
                    }
                    val advDict = LinkedHashMap<Any?, Any?>().apply {
                        put("f", flags)
                        put("m", hashmapBytes)
                        put("n", core.chunks.size)
                        put("t", core.transferSize)
                        put("d", totalDataSize)
                        put("h", core.integrityHash)
                        put("r", core.randomHash)
                        put("o", originalHash)
                        put("i", idx + 1)            // 1-based segment index
                        put("l", totalSegments)
                        put("q", requestId)
                    }
                    return MessagePack.encode(advDict)
                }
                var advPlain = packAdv(advWindow)
                // §10.4 (RNS ≥ 1.6 `ResourceAdvertisement.pack`): an ADV that
                // doesn't fit the link's mdu goes out with `m = b""`, every
                // other key unchanged; the receiver asks for hashmap segment
                // 0 with HASHMAP_IS_EMPTY (§10.5).
                if (advPlain.size > linkMdu) {
                    advWindow = emptyList()
                    advPlain = packAdv(advWindow)
                }
                val advBodyCipher = link.encryptWithDerivedKey(advPlain, linkKey)

                val advertisement = ResourceAdvertisement(
                    linkId        = linkId,
                    transferSize  = core.transferSize,
                    dataSize      = totalDataSize,
                    partsInAd     = advWindow.size,
                    totalParts    = core.chunks.size,
                    hash          = core.integrityHash,
                    randomHash    = core.randomHash,
                    originalHash  = originalHash,
                    segmentIndex  = idx + 1,
                    totalSegments = totalSegments,
                    requestId     = requestId,
                    encrypted     = true,
                    compressed    = false,
                    split         = totalSegments > 1,
                    isRequest     = isReq,
                    isResponse    = isResp,
                    hasMetadata   = false,
                    hashmap       = advWindow,
                )
                OutboundResource(
                    advertisement = advertisement,
                    advBodyCipher = advBodyCipher,
                    chunks = core.chunks,
                    fullHashmap = core.fullHashmap,
                    advBodyPlain = advPlain,
                    expectedProof = core.expectedProof,
                )
            }
        }

        /** Base `Reticulum.MTU` — default for [buildOutbound]'s `linkMdu`. */
        private const val LINK_BASE_MTU = 500
    }
}

class ResourceError(message: String) : RuntimeException(message)

/**
 * One windowed RESOURCE_REQ payload (§10.5) the receiver should send,
 * produced by [Resource.nextRequestBatch].
 *
 *  - [mapHashes]   — the 4-byte map_hashes whose parts are being requested.
 *                    Always empty when [exhausted] is set: a sender
 *                    discards the part list of an exhausted REQ (§10.7).
 *  - [exhausted]   — true for a part-less HMU pull: the known hashmap has
 *                    no unrequested parts left and more hashmap remains.
 *                    Sets the `0xFF` flag so the sender answers with a
 *                    RESOURCE_HMU. Never set on a batch carrying parts.
 *  - [lastMapHash] — non-null iff [exhausted]; the last map_hash the
 *                    receiver knows, which the sender uses to locate the
 *                    next hashmap window.
 */
class RequestBatch(
    val mapHashes: List<ByteArray>,
    val exhausted: Boolean,
    val lastMapHash: ByteArray?,
    /** §10.5 `HASHMAP_IS_EMPTY (0xFE)` — the ADV had an empty `m`; this
     *  REQ carries no last_map_hash and no parts, and asks the sender for
     *  hashmap segment 0. Mutually exclusive with [exhausted]. */
    val hashmapEmpty: Boolean = false,
)

/**
 * Decoded form of a CONTEXT_RESOURCE_ADV packet body. The wire body is
 * a msgpack dict with single-letter keys (see `Resource.py
 * ResourceAdvertisement.pack`).
 */
data class ResourceAdvertisement(
    /** link_id this resource is being delivered on. */
    val linkId: ByteArray,
    /** transfer size — total bytes that go on the wire across all chunks. */
    val transferSize: Long,
    /** decompressed data size, before the leading randomHash is stripped. */
    val dataSize: Long,
    /** count of chunks in THIS ad's hashmap (==total_parts when ≤ HASHMAP_MAX_LEN). */
    val partsInAd: Int,
    /** total number of chunks the receiver expects in the stream. */
    val totalParts: Int,
    /** 32-byte SHA-256 over `data || randomHash` — integrity tag. */
    val hash: ByteArray,
    /** 4-byte salt mixed into chunk identity hashes and integrity tag. */
    val randomHash: ByteArray,
    /** 32-byte SHA-256 — same as `hash` for single-segment, distinct for split. */
    val originalHash: ByteArray,
    /** 1-based segment index. */
    val segmentIndex: Int,
    /** total number of segments (1 for typical /get response). */
    val totalSegments: Int,
    /** 16-byte request_id when this resource is a request/response (matches the
     *  request_id our LinkSession sent with the original REQUEST). null otherwise. */
    val requestId: ByteArray?,
    val encrypted: Boolean,
    val compressed: Boolean,
    val split: Boolean,
    val isRequest: Boolean,
    val isResponse: Boolean,
    val hasMetadata: Boolean,
    /** List of 4-byte chunk hashes in chunk-index order. */
    val hashmap: List<ByteArray>,
) {
    companion object {
        /**
         * Parse a Token-decrypted CONTEXT_RESOURCE_ADV payload.
         *
         * @param plaintext the link.decrypt()'d body of the ADV packet
         * @param linkId the link this ADV arrived on (for the returned object)
         */
        fun parse(plaintext: ByteArray, linkId: ByteArray): ResourceAdvertisement {
            val dict = MessagePack.decode(plaintext)
            require(dict is Map<*, *>) { "ADV body is not a map: ${dict?.let { it::class.simpleName }}" }
            fun reqLong(key: String): Long {
                val v = dict[key] ?: error("ADV missing key '$key'")
                return when (v) {
                    is Number -> v.toLong()
                    else -> error("ADV key '$key' is ${v::class.simpleName}, expected Number")
                }
            }
            fun reqInt(key: String): Int = reqLong(key).toInt()
            fun reqBytes(key: String): ByteArray {
                val v = dict[key] ?: error("ADV missing key '$key'")
                return when (v) {
                    is ByteArray -> v
                    is String -> v.encodeToByteArray()
                    else -> error("ADV key '$key' is ${v::class.simpleName}, expected ByteArray")
                }
            }
            val flags = reqInt("f")
            val encrypted   = (flags and 0x01) != 0
            val compressed  = (flags and 0x02) != 0
            val split       = (flags and 0x04) != 0
            val isRequest   = (flags and 0x08) != 0
            val isResponse  = (flags and 0x10) != 0
            val hasMetadata = (flags and 0x20) != 0

            val hashmapBytes = reqBytes("m")
            require(hashmapBytes.size % Resource.MAPHASH_LEN == 0) {
                "ADV hashmap length ${hashmapBytes.size} not divisible by ${Resource.MAPHASH_LEN}"
            }
            val hashmap = List(hashmapBytes.size / Resource.MAPHASH_LEN) { i ->
                hashmapBytes.copyOfRange(i * Resource.MAPHASH_LEN, (i + 1) * Resource.MAPHASH_LEN)
            }

            val totalParts = reqInt("n")
            val transferSize = reqLong("t")
            val dataSize = reqLong("d")
            // Security S2 (v0.1.55): refuse advertisements that claim to
            // ship more bytes than we'll ever willingly allocate. Both
            // transferSize (wire bytes incl. compression) AND dataSize
            // (post-decompress bytes) must be under the cap — the latter
            // is the actual buffer-allocation driver in assemble(), and
            // the former blocks the chunk-receive loop from running for
            // an unwinnable transfer.
            check(transferSize in 0..Resource.MAX_RESOURCE_BYTES) {
                "resource ad transferSize=${transferSize}B exceeds MAX_RESOURCE_BYTES=${Resource.MAX_RESOURCE_BYTES}B"
            }
            // §10.4: `d` is the total across ALL segments of a split
            // resource, so a multi-segment ADV is bounded by the
            // multi-segment cap, a single-segment one by the per-segment
            // cap. (`l` is range-checked below; read it raw here.)
            val dataSizeCap = if (reqInt("l") > 1) Resource.MAX_MULTISEGMENT_BYTES
                              else Resource.MAX_RESOURCE_BYTES
            check(dataSize in 0..dataSizeCap) {
                "resource ad dataSize=${dataSize}B exceeds cap ${dataSizeCap}B"
            }
            // §10.4 `n` is the part count for THIS segment. The hashmap `m`
            // fragment may be shorter — the rest arrives via RESOURCE_HMU
            // (§10.7). Cap `n` independently of transferSize: a hostile peer
            // could advertise a small transfer but a huge `n`, and the
            // `parts` / `hashmap` arrays are pre-sized from `n`.
            check(totalParts in 0..Resource.MAX_RESOURCE_PARTS) {
                "resource ad part count n=$totalParts outside 0..${Resource.MAX_RESOURCE_PARTS}"
            }
            val partsInAd = hashmap.size
            check(partsInAd <= totalParts) {
                "resource ad hashmap fragment ($partsInAd entries) exceeds part count ($totalParts)"
            }
            // An empty `m` with n>0 is legal since RNS 1.6 (§10.4): the
            // sender's packed ADV didn't fit its link mdu, so it deferred
            // the whole hashmap to RESOURCE_HMU. The receiver asks for
            // segment 0 with HASHMAP_IS_EMPTY (§10.5) — see
            // [Resource.nextRequestBatch]. (Audit 2026-07-28 M5 rejected
            // this shape because it drove hashmap[-1]; the request
            // builders now branch on hashmapHeight == 0 instead.)
            // §10.11 multi-segment. `i` / `l` are authoritative; cap `l` so
            // the multi-segment accumulator can't be driven unboundedly.
            val segmentIndex = reqInt("i")
            val totalSegments = reqInt("l")
            check(totalSegments in 1..Resource.MAX_RESOURCE_SEGMENTS) {
                "resource ad total segments l=$totalSegments outside 1..${Resource.MAX_RESOURCE_SEGMENTS}"
            }
            check(segmentIndex in 1..totalSegments) {
                "resource ad segment index i=$segmentIndex outside 1..$totalSegments"
            }

            val requestId = (dict["q"] as? ByteArray)?.takeIf { it.size == 16 }

            return ResourceAdvertisement(
                linkId = linkId,
                transferSize = transferSize,
                dataSize = dataSize,
                partsInAd = partsInAd,
                totalParts = totalParts,
                hash = reqBytes("h"),
                randomHash = reqBytes("r"),
                originalHash = reqBytes("o"),
                segmentIndex = segmentIndex,
                totalSegments = totalSegments,
                requestId = requestId,
                encrypted = encrypted,
                compressed = compressed,
                split = split,
                isRequest = isRequest,
                isResponse = isResponse,
                hasMetadata = hasMetadata,
                hashmap = hashmap,
            )
        }
    }
}
