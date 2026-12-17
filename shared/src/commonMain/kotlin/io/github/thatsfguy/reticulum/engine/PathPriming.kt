package io.github.thatsfguy.reticulum.engine

/**
 * Default settle window between issuing a path request and acting on
 * it. Empirically 1.5s is enough for the local rnsd to ingest the
 * path? we just sent and refresh its forward-table entry for the
 * target before we attempt the actual send. Same value upstream
 * fetchNomadPage / propagation flows used independently before this
 * helper consolidated them.
 *
 * This is the FAST-fabric (TCP-only) value. When any RF/LoRa
 * transport is attached, use [PATH_SETTLE_RF_MS] instead — a
 * multi-hop path? response over slow LoRa takes several seconds of
 * airtime each way, so a 1.5s window guarantees the send goes out
 * before the response can possibly arrive.
 */
const val DEFAULT_PATH_SETTLE_MS: Long = 1500L

/**
 * Settle window when any RF/LoRa transport is attached. Mirrors
 * upstream LXMF `LXMRouter.PATH_REQUEST_WAIT = 7` seconds — the delay
 * upstream applies between issuing the pre-send path? and the first
 * opportunistic delivery attempt (SPEC §7.1, retry-loop timing
 * constants table).
 */
const val PATH_SETTLE_RF_MS: Long = 7_000L

/**
 * Pure policy: how long to let a path? settle before the send,
 * given whether any attached transport is RF/LoRa-class.
 */
fun pathSettleMsFor(anyRfAttached: Boolean): Long =
    if (anyRfAttached) PATH_SETTLE_RF_MS else DEFAULT_PATH_SETTLE_MS

/**
 * Longest a Nomad fetch waits for the reply to its path request when
 * only TCP is attached. Replies were measured at 0.5–2 s on public hubs,
 * so the old fixed 1.5 s lost the race often enough to matter.
 */
const val PATH_REPLY_WAIT_TCP_MS: Long = 5_000L

/** Upper bound on waiting for a path reply; the wait ends on the reply. */
fun pathReplyWaitMsFor(anyRfAttached: Boolean): Long =
    if (anyRfAttached) PATH_SETTLE_RF_MS else PATH_REPLY_WAIT_TCP_MS

/**
 * Run [requestPath] for [destHash] then wait [settleMs] for the local
 * rnsd to refresh its forward path. Returns when the settle window has
 * elapsed, leaving the caller to do the actual send / link open / etc.
 * No block-style API because the three callers (sendMessage,
 * fetchNomadPage, syncPropagation) interleave state mutation around
 * the send and a closure form would force awkward variable hoisting.
 *
 * Why a helper at all: drift between the three sites — different
 * settle windows, missing failure handling, one variant forgetting to
 * await — was a real "sometimes works, sometimes doesn't" risk before
 * this consolidation.
 *
 * The lambdas are injected (not method references on the engine) so
 * tests can drive this directly with virtual time and recording
 * collaborators, without setting up a full engine + transport.
 */
suspend fun primePath(
    destHash: ByteArray,
    requestPath: suspend (ByteArray) -> Unit,
    delayMs: suspend (Long) -> Unit,
    settleMs: Long = DEFAULT_PATH_SETTLE_MS,
    onPathFailure: (Throwable) -> Unit = {},
) {
    runCatching { requestPath(destHash) }.onFailure(onPathFailure)
    delayMs(settleMs)
}

const val KEY_WAIT_POLL_MS: Long = 250L
/** SPEC §7.1 / §15.2: upstream rate-limits path requests for one
 *  destination to one per `PATH_REQUEST_MI = 20 s`; asking faster is
 *  dropped as a storm. Within the 30 s wait this still allows two. */
const val KEY_WAIT_REREQUEST_MS: Long = 20_000L
const val KEY_WAIT_TIMEOUT_MS: Long = 30_000L

/**
 * Wait for [load] to return a value, requesting a path while it doesn't.
 *
 * A node we only know from a link, such as a search result, has no
 * public key until its announce or path reply arrives, and a Link can't
 * be opened without one. That reply usually lands within a second or
 * two, so the first tap on such a link should wait for it rather than
 * fail. Returns null if nothing arrives within [timeoutMs].
 */
suspend fun <T : Any> awaitWithPathRequests(
    load: suspend () -> T?,
    requestPath: suspend () -> Unit,
    delayMs: suspend (Long) -> Unit,
    timeoutMs: Long = KEY_WAIT_TIMEOUT_MS,
    onPathFailure: (Throwable) -> Unit = {},
): T? {
    load()?.let { return it }
    runCatching { requestPath() }.onFailure(onPathFailure)
    var waited = 0L
    while (waited < timeoutMs) {
        delayMs(KEY_WAIT_POLL_MS)
        waited += KEY_WAIT_POLL_MS
        load()?.let { return it }
        if (waited % KEY_WAIT_REREQUEST_MS == 0L && waited < timeoutMs) {
            runCatching { requestPath() }.onFailure(onPathFailure)
        }
    }
    return null
}

/**
 * Default ratchet rotation interval. Mirrors upstream RNS
 * `Destination.RATCHET_INTERVAL = 30 * 60` seconds (verified via
 * reticulum-specifications/tools/regen_identities.py against RNS 1.2.0).
 *
 * Rotating more aggressively (e.g. on every announce) creates a race
 * with peers who encrypt to a recent ratchet pub right before we
 * rotate it out — their DATA arrives at us encrypted to a key we no
 * longer hold, and decrypt silently fails.
 */
const val DEFAULT_RATCHET_INTERVAL_MS: Long = 30L * 60L * 1000L

/**
 * Pure policy: should we rotate the ratchet on this announce?
 *
 * Returns true when [lastRotationMs] is 0 (we've never rotated, e.g.
 * fresh install) OR enough wall-clock time has elapsed since the last
 * rotation. Else returns false — re-use the existing ratchet.
 *
 * Decoupling rotation from per-announce events lets path-request
 * responses (which can fire many times per minute when peers spam)
 * announce without churning the ratchet pub.
 */
fun shouldRotateRatchet(
    nowMs: Long,
    lastRotationMs: Long,
    intervalMs: Long = DEFAULT_RATCHET_INTERVAL_MS,
): Boolean = lastRotationMs == 0L || (nowMs - lastRotationMs) >= intervalMs

/**
 * Extract the target destination hash from a Reticulum
 * `rnstransport.path.request` DATA packet's payload.
 *
 * Every accepted form (SPEC §7.2.1: 32-byte legacy `dest || tag`,
 * 48-byte `dest || transport_id || tag`, 64-byte stamped) starts with
 * the 16-byte target, so that is all we read. Returns null if the
 * payload is too short to be a valid request.
 *
 * We do not check the stamp on inbound requests. SPEC §7.2.4 rule 3
 * lets a leaf skip it (answering costs one announce), and RNS ≤ 1.5
 * peers, which send the unstamped forms, could not find us otherwise.
 *
 * Used by inbound DATA routing in the engine: when a path-request
 * arrives whose target is our own destHash, we must immediately
 * re-announce so the requester learns our path. Without this, peers
 * sending us LXMF after a `path?` round-trip just time out — exactly
 * the symptom that surfaced from the BLE inbound debug session
 * 2026-05-03 (we received many 51B path-request DATA packets and
 * silently dropped them all because handleData filtered on
 * pkt.destHash != ourDest).
 */
fun parsePathRequestTarget(payload: ByteArray): ByteArray? = parsePathRequest(payload)?.target

/** An inbound path request's target destination and its 16-byte tag. */
class PathRequest(val target: ByteArray, val tag: ByteArray) {
    /** §7.2.2 dedup key: `dest_hash || tag`. */
    val dedupKey: String get() = (target + tag).joinToString("") {
        (it.toInt() and 0xFF).toString(16).padStart(2, '0')
    }
}

/**
 * SPEC §7.2.1 / §7.2.6 step 2: only 32 (`dest || tag`), 48
 * (`dest || transport_id || tag`) and 64 bytes (the stamped form) are
 * accepted. Anything else, including a tagless 16-byte request, is a
 * protocol violation upstream and is dropped here too, since without a
 * tag the request can't be deduplicated.
 */
fun parsePathRequest(payload: ByteArray): PathRequest? = when (payload.size) {
    32 -> PathRequest(payload.copyOfRange(0, 16), payload.copyOfRange(16, 32))
    48, 64 -> PathRequest(payload.copyOfRange(0, 16), payload.copyOfRange(32, 48))
    else -> null
}

/**
 * Closure-style overload for callers (test code, future flows) that
 * prefer to keep the actual action visually grouped with the priming.
 * Behavior is identical to calling [primePath] then [block] in order.
 */
suspend fun withPathPrimed(
    destHash: ByteArray,
    requestPath: suspend (ByteArray) -> Unit,
    delayMs: suspend (Long) -> Unit,
    settleMs: Long = DEFAULT_PATH_SETTLE_MS,
    onPathFailure: (Throwable) -> Unit = {},
    block: suspend () -> Unit,
) {
    primePath(destHash, requestPath, delayMs, settleMs, onPathFailure)
    block()
}

/**
 * How long to wait for an LRPROOF / RESPONSE on a Reticulum Link, scaled by
 * the destination's announced hop count. The flat 45 s used pre-v0.1.47 was
 * tight for >2-hop destinations: ALAYA (4 hops) and Cryptid_Node (6 hops)
 * both timed out for us 2026-05-03 even though the path was known.
 *
 * Formula: `BASE + PER_HOP * hopCount`, capped at [MAX_LINK_TIMEOUT_MS].
 *  - 1 hop  →  30 s   (was 45 — directly attached, 30 is plenty)
 *  - 2 hops →  45 s
 *  - 3 hops →  60 s
 *  - 4 hops →  75 s
 *  - 5 hops →  90 s
 *  - 6 hops → 105 s
 *  - 7+     → 120 s   (capped)
 *
 * Caller passes the pre-normalised hopCount from `StoredDestination`
 * (which already includes the upstream `+1` for the originator's own
 * receive step — so `hopCount = wire_hops + 1`).
 */
fun proofTimeoutForHops(hopCount: Int): Long {
    val effective = hopCount.coerceAtLeast(1)
    val computed = LINK_TIMEOUT_BASE_MS + LINK_TIMEOUT_PER_HOP_MS * effective
    return computed.coerceAtMost(MAX_LINK_TIMEOUT_MS)
}

const val LINK_TIMEOUT_BASE_MS: Long = 15_000L
const val LINK_TIMEOUT_PER_HOP_MS: Long = 15_000L
const val MAX_LINK_TIMEOUT_MS: Long = 120_000L

/**
 * Pure helper used by [io.github.thatsfguy.reticulum.engine.ReticulumEngine.fetchNomadPage]
 * to give the user a more useful error than the generic "no LRPROOF within Ns".
 *
 * Three signals available without round-tripping further packets:
 *  1. `hopCount` — how many transport relays sit between us and the
 *     destination. Long paths fail more often even when the responder is
 *     up.
 *  2. `lastSeenMs` — when we last received an announce from this dest.
 *     Real upstream nodes re-announce every ~5–30 min; if we haven't
 *     heard from them in over an hour the announce is almost certainly
 *     stale and the responder is offline.
 *  3. `nowMs` — current wall clock so the caller can pin the diagnosis.
 *
 * Verified manually 2026-05-03 against `tools/test_nomadnet_client.py`:
 * Python RNS reference client fails identically when the responder is
 * offline (path established but LRPROOF never arrives), so this is the
 * best diagnosis possible without protocol-level NACKs that don't exist.
 */
fun classifyLinkFailure(hopCount: Int, lastSeenMs: Long, nowMs: Long): String {
    val ageMs = (nowMs - lastSeenMs).coerceAtLeast(0)
    return when {
        // Stale announce → responder almost certainly offline.
        ageMs > STALE_ANNOUNCE_THRESHOLD_MS ->
            "Node hasn't announced in ${ageMs / 60_000L}m — most likely offline. " +
                "The transport still caches its path, but the node itself isn't on the air."

        // Long path AND not stale → could be slow or refusing initiator
        // links. We can't tell those apart (RNS has no NACK packet).
        hopCount >= 4 ->
            "Node is $hopCount hops away — link may be too slow to establish. " +
                "Try Reload, or the node may be offline / refusing initiator-side links."

        // Short path, recent announce → responder accepted the path? but
        // dropped the LINKREQUEST or refuses links. Verified Python RNS
        // hits the same wall in this case.
        else ->
            "Transport knows the path but the node isn't responding to LINKREQUEST. " +
                "Likely offline or refusing initiator-side links."
    }
}

const val STALE_ANNOUNCE_THRESHOLD_MS: Long = 60L * 60L * 1000L  // 1 hour

/**
 * SPEC §7.1, RNS ≥ 1.6.0: build the 64-byte stamped path-request payload
 *
 *     target_dest_hash(16) || transport_id(16) || tag(16) || 0xC1 0x00 || stamp(14)
 *
 * `transport_id` is the requester's (ephemeral, for a leaf) transport
 * identity hash. It is used only for loop detection, never to identify us.
 * The stamp is proof-of-work over `target_dest_hash || tag` at
 * `PR_VALUE = 15.8` (RNS/Transport.py:3919-3939, :4224-4232). An RNS 1.6.2
 * node silently drops the unstamped 32- and 48-byte forms (§7.2.1).
 */
suspend fun buildStampedPathRequest(
    targetDestHash: ByteArray,
    transportId: ByteArray,
    crypto: io.github.thatsfguy.reticulum.crypto.CryptoProvider,
    tag: ByteArray = crypto.randomBytes(16),
    dispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default,
): ByteArray {
    require(targetDestHash.size == 16 && transportId.size == 16 && tag.size == 16)
    val stamps = io.github.thatsfguy.reticulum.crypto.Stamps
    val stamp = stamps.generate(targetDestHash + tag, stamps.PR_VALUE, stamps.STAMP_LENGTH, crypto, dispatcher = dispatcher)
    return targetDestHash + transportId + tag + byteArrayOf(stamps.EXT_PAYLOAD_MARKER, 0x00) + stamp
}
