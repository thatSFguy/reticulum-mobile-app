package io.github.thatsfguy.reticulum.announce

import io.github.thatsfguy.reticulum.codec.Cbor
import io.github.thatsfguy.reticulum.codec.MessagePack
import io.github.thatsfguy.reticulum.crypto.CryptoProvider
import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.crypto.computeDestinationHash
import io.github.thatsfguy.reticulum.crypto.computeNameHash
import io.github.thatsfguy.reticulum.protocol.*

/**
 * Parsed announce payload. Port of reference/js-reference/announce.js.
 *
 * Layout: public_key(64) + name_hash(10) + random_hash(10) +
 *         [ratchet(32) if context_flag] + signature(64) + app_data
 */
data class ParsedAnnounce(
    val publicKey: ByteArray,    // 64 bytes
    val nameHash: ByteArray,     // 10 bytes
    val randomHash: ByteArray,   // 10 bytes
    val ratchet: ByteArray?,     // 32 bytes or null
    val signature: ByteArray,    // 64 bytes
    val appData: ByteArray,
    val identityHash: ByteArray, // 16 bytes, derived from publicKey
    val destHash: ByteArray,     // 16 bytes, from the packet header
)

/**
 * Parse an announce's payload (after Reticulum header).
 *
 * Returns null if the payload is too short to be a valid announce.
 */
suspend fun parseAnnounce(
    payload: ByteArray,
    contextFlag: Int,
    destHashFromHeader: ByteArray,
    crypto: CryptoProvider,
): ParsedAnnounce? {
    val minSize = KEYSIZE + NAME_HASH_LENGTH + NAME_HASH_LENGTH + SIGLENGTH
    if (payload.size < minSize) return null

    var offset = 0
    val publicKey  = payload.copyOfRange(offset, offset + KEYSIZE);          offset += KEYSIZE
    val nameHash   = payload.copyOfRange(offset, offset + NAME_HASH_LENGTH); offset += NAME_HASH_LENGTH
    val randomHash = payload.copyOfRange(offset, offset + NAME_HASH_LENGTH); offset += NAME_HASH_LENGTH

    var ratchet: ByteArray? = null
    if (contextFlag != 0) {
        if (payload.size < offset + 32 + SIGLENGTH) return null
        ratchet = payload.copyOfRange(offset, offset + 32); offset += 32
    }

    if (payload.size < offset + SIGLENGTH) return null
    val signature = payload.copyOfRange(offset, offset + SIGLENGTH); offset += SIGLENGTH
    val appData   = payload.copyOfRange(offset, payload.size)

    val identityHash = crypto.truncatedHash(publicKey, TRUNCATED_HASHLENGTH)

    return ParsedAnnounce(
        publicKey = publicKey,
        nameHash = nameHash,
        randomHash = randomHash,
        ratchet = ratchet,
        signature = signature,
        appData = appData,
        identityHash = identityHash,
        destHash = destHashFromHeader,
    )
}

/**
 * Validate an announce's Ed25519 signature AND its destination-hash
 * consistency.
 *
 * Two distinct checks, both required:
 *  1. Ed25519 signature over signed_data verifies under the announced
 *     public key. signed_data = dest_hash + public_key + name_hash +
 *     random_hash + [ratchet] + app_data. Signing key = publicKey[32..64]
 *     (Ed25519 half).
 *  2. The on-wire dest_hash equals SHA-256(name_hash || identity_hash)[:16]
 *     where identity_hash = SHA-256(public_key)[:16]. Without this an
 *     attacker can craft an announce that claims any victim's dest_hash
 *     paired with the attacker's own keypair, sign it correctly under the
 *     attacker's key (so check #1 passes), and have us upsert the
 *     attacker's public key over the victim's row. Subsequent
 *     opportunistic LXMF we send to that dest_hash would then be
 *     encrypted to the attacker, not the legitimate owner. Upstream
 *     RNS Identity.validate_announce performs this consistency check;
 *     we missed it pre-v0.1.82.
 */
suspend fun validateAnnounce(announce: ParsedAnnounce, crypto: CryptoProvider): Boolean {
    // Cheap consistency check first — no signature verification needed
    // to reject a forged dest_hash, so we can short-circuit on a forged
    // announce without spending the Ed25519 verify cycles.
    val expectedDestHash = crypto.truncatedHash(
        announce.nameHash + announce.identityHash,
        TRUNCATED_HASHLENGTH,
    )
    if (!expectedDestHash.contentEquals(announce.destHash)) return false

    val parts = ArrayList<ByteArray>(6)
    parts.add(announce.destHash)
    parts.add(announce.publicKey)
    parts.add(announce.nameHash)
    parts.add(announce.randomHash)
    announce.ratchet?.let { parts.add(it) }
    parts.add(announce.appData)
    val signedData = concatBytes(parts)
    val sigPub = announce.publicKey.copyOfRange(32, 64)
    return crypto.ed25519Verify(announce.signature, signedData, sigPub)
}

/**
 * An announce's app_data with its SPEC §4.7 stamp trailer checked.
 *
 * @property appData the application app_data: the trailer is cut off only
 *   when its stamp validates, as upstream does. Otherwise the bytes are
 *   left verbatim (RNS ≤ 1.5 peers, and any non-stamping implementation,
 *   send no trailer at all).
 * @property linkCost the link-request cost the destination announced, or
 *   null when there was no valid trailer. An initiator stamps its
 *   LINKREQUEST at this cost (SPEC §6.1.1).
 */
class AnnounceAppData(val appData: ByteArray, val linkCost: Double?)

/**
 * Split the SPEC §4.7 stamp trailer off [appData] when it is present and
 * its stamp meets [requiredCost] (upstream's default `DESTINATION_COST`).
 * One SHA-256; cheap enough to run on every announce.
 *
 * We do NOT drop unstamped announces the way RNS 1.6.2 does by default:
 * older RNS, microReticulum and every pre-1.6 client send none, and they
 * would vanish from the contact list.
 */
fun splitAnnounceStamp(
    destHash: ByteArray,
    publicKey: ByteArray,
    nameHash: ByteArray,
    appData: ByteArray,
    requiredCost: Double = io.github.thatsfguy.reticulum.crypto.Stamps.DESTINATION_COST,
): AnnounceAppData {
    val stamps = io.github.thatsfguy.reticulum.crypto.Stamps
    val trailer = stamps.readAnnounceTrailer(appData) ?: return AnnounceAppData(appData, null)
    val material = stamps.announceMaterial(destHash, publicKey, nameHash)
    if (!stamps.isValid(material, trailer.stamp, requiredCost)) return AnnounceAppData(appData, null)
    return AnnounceAppData(
        appData.copyOfRange(0, appData.size - stamps.ANNOUNCE_EXT_LENGTH),
        trailer.linkCost,
    )
}

/**
 * Build an announce for our identity.
 *
 * Returns (destHash, payload, hasRatchet). The caller wraps `payload` in a
 * Reticulum PACKET_ANNOUNCE addressed to `destHash`. If `hasRatchet` is true,
 * the caller MUST set the packet header's contextFlag bit so receivers know
 * to parse the extra 32 bytes.
 */
suspend fun buildAnnounce(
    identity: Identity,
    crypto: CryptoProvider,
    appName: String = "lxmf.delivery",
    appData: ByteArray = ByteArray(0),
    ratchetPub: ByteArray? = null,
    nowSeconds: Long,
    stampTrailer: ByteArray? = null,
): Triple<ByteArray, ByteArray, Boolean> {
    val identityHash = identity.hash ?: error("Identity not initialised")
    val nameHash = computeNameHash(crypto, appName)
    val destHash = computeDestinationHash(crypto, appName, identityHash)

    // 5 random bytes + 5-byte big-endian Unix-seconds timestamp.
    // RNS uses the timestamp portion as the path-merge tiebreaker —
    // emitting fully-random bytes here causes upstream's path table to
    // churn unpredictably (see buildRandomHash docs).
    val randomHash = buildRandomHash(crypto.randomBytes(5), nowSeconds)

    // SPEC §4.7: the stamp trailer is part of app_data and goes on BEFORE
    // signing, so the signature covers it (RNS/Destination.py:372-375).
    val appData = if (stampTrailer != null) appData + stampTrailer else appData

    val signedParts = ArrayList<ByteArray>(6)
    signedParts.add(destHash)
    signedParts.add(identity.publicKey)
    signedParts.add(nameHash)
    signedParts.add(randomHash)
    if (ratchetPub != null) signedParts.add(ratchetPub)
    signedParts.add(appData)
    val signedData = concatBytes(signedParts)
    val signature = identity.sign(signedData)

    val payloadParts = ArrayList<ByteArray>(6)
    payloadParts.add(identity.publicKey)
    payloadParts.add(nameHash)
    payloadParts.add(randomHash)
    if (ratchetPub != null) payloadParts.add(ratchetPub)
    payloadParts.add(signature)
    payloadParts.add(appData)
    val payload = concatBytes(payloadParts)

    return Triple(destHash, payload, ratchetPub != null)
}

/**
 * Extract display name from announce app_data.
 *
 * LXMF/Sideband announces pack app_data as msgpack `[display_name_bytes,
 * stamp_cost]` or sometimes as a raw UTF-8 string. Try msgpack first, fall
 * back to UTF-8.
 */
fun extractDisplayName(appData: ByteArray): String? {
    if (appData.isEmpty()) return null

    val raw: String? = runCatching {
        when (val decoded = MessagePack.decode(appData)) {
            is List<*> -> when (val first = decoded.firstOrNull()) {
                is ByteArray -> first.decodeToString()
                is String    -> first
                else         -> null
            }
            is String    -> decoded
            is ByteArray -> decoded.decodeToString()
            else         -> null
        }
    }.getOrNull()
        ?: runCatching { appData.decodeToString(throwOnInvalidSequence = true) }.getOrNull()

    return raw?.let { sanitizeDisplayName(it) }
}

/**
 * Bound + sanitize an attacker-controlled display name before it
 * reaches the contact list / notifications: strip control characters
 * (newlines, etc. — a spoofing / log-injection vector) and cap the
 * length. The announce is signed, but the announcer can be anyone, so
 * the string itself is untrusted. SECURITY: audit M-2.
 *
 * `internal` rather than `private` since 2026-09-02: the announce is not
 * the only source of an untrusted name any more. A micron link's visible
 * label is authored by whoever wrote the page and lands in the same
 * `displayName` slot via [io.github.thatsfguy.reticulum.engine.ReticulumEngine.addLinkedDestination],
 * which bounded the length but did NOT strip control characters — so a
 * page could put newlines and bidi overrides into the Nodes list, the
 * Nomad directory and a browser tab label. Every path that writes an
 * untrusted string to `displayName` goes through here now (audit
 * 2026-09-02 L1).
 */
internal fun sanitizeDisplayName(name: String): String? {
    val cleaned = name.filter { it == ' ' || (!it.isISOControl() && !isBidiControl(it)) }.trim()
    if (cleaned.isEmpty()) return null
    return if (cleaned.length > 64) cleaned.take(64) else cleaned
}

/**
 * Is [c] a Unicode bidirectional formatting character?
 *
 * `Char.isISOControl` covers U+0000–U+001F and U+007F–U+009F and stops
 * there, so newlines were caught and these were not — found 2026-09-02
 * by the test for the L1 fix, which means the announce path had the same
 * hole since the M-2 fix was written. They are the ones that matter for
 * a name rendered into a list: an override reverses the display order of
 * everything after it, so `"nodeXY" + RLO + "gnp.live"` renders as
 * `nodeXYevil.png`, and the row lies about what it is.
 *
 * Deliberately NOT "every character in category Cf". U+200D ZERO WIDTH
 * JOINER is a format character and is load-bearing in emoji — a family
 * or a profession sequence falls apart without it — and people put emoji
 * in display names. Only the directional set is stripped:
 *
 *   U+200E/U+200F  LRM / RLM             directional marks
 *   U+202A–U+202E  LRE RLE PDF LRO RLO   the legacy embedding set
 *   U+2066–U+2069  LRI RLI FSI PDI       the isolate set
 */
fun isBidiControl(c: Char): Boolean =
    c == '\u200E' || c == '\u200F' ||
        c in '\u202A'..'\u202E' ||
        c in '\u2066'..'\u2069'

/**
 * What an `lxmf.propagation` announce says about its node (SPEC §5.8.5).
 *
 * @property name operator-supplied node name (`PN_META_NAME`), sanitized;
 *   null when the node is unnamed.
 * @property accepting element [2] `node_state` — false means the node is
 *   announcing but not currently accepting/serving messages.
 * @property perTransferLimitKb element [3], the per-transfer cap in KB.
 */
data class PropagationNodeInfo(
    val name: String?,
    val accepting: Boolean,
    val perTransferLimitKb: Long?,
)

/**
 * Parse `lxmf.propagation` announce app_data — the 7-element msgpack array
 * of SPEC §5.8.5, NOT the `[display_name, stamp_cost]` shape of
 * `lxmf.delivery` that [extractDisplayName] reads (element [0] here is the
 * legacy `False` flag, so that parser finds no name at all).
 *
 * Mirrors upstream's `pn_announce_data_is_valid` shape gate: anything that
 * is not an array of at least 7 elements with a bool at [2] and a map at
 * [6] returns null.
 * The name is metadata key `0x01` (`PN_META_NAME`, §5.9.5) and is **bytes**
 * on the wire; LXMF 1.2 puts **str** values beside it under other keys, so
 * accept either type rather than assuming one for the whole map.
 */
fun parsePropagationNodeAppData(appData: ByteArray): PropagationNodeInfo? {
    if (appData.isEmpty()) return null
    val decoded = runCatching { MessagePack.decode(appData) }.getOrNull() as? List<*> ?: return null
    // SPEC §5.8.5: upstream's pn_announce_data_is_valid requires AT LEAST
    // 7 elements. LXMF 1.3 emits 8 (element [7] carries fractional costs);
    // an exact-7 check rejected every current upstream propagation node.
    if (decoded.size < 7) return null
    val accepting = decoded[2] as? Boolean ?: return null
    val metadata = decoded[6] as? Map<*, *> ?: return null
    val rawName = metadata.entries.firstOrNull { (k, _) -> (k as? Number)?.toLong() == PN_META_NAME }?.value
    val name = when (rawName) {
        is ByteArray -> runCatching { rawName.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
        is String    -> rawName
        else         -> null
    }?.let { sanitizeDisplayName(it) }
    return PropagationNodeInfo(
        name = name,
        accepting = accepting,
        perTransferLimitKb = (decoded[3] as? Number)?.toLong(),
    )
}

/** SPEC §5.9.5 `PN_META_NAME`. */
private const val PN_META_NAME = 0x01L

/**
 * Extract the hub name from a Reticulum Relay Chat `rrc.hub` announce
 * (SPEC §4.6). The `rrcd` reference hub encodes app_data as a **CBOR**
 * map `{"proto","v","hub"}` — the human name is the `"hub"` value; the
 * `reticulum-relay-chat` Go hub instead sends the name as bare UTF-8,
 * handled by the fallback. Returns null when nothing usable is found.
 *
 * Separate from [extractDisplayName] (msgpack, for LXMF) on purpose: a
 * CBOR map begins `0xA3`, which msgpack misreads as a 3-byte string —
 * an `rrc.hub` announce run through [extractDisplayName] yields the
 * bogus `"epr"`. Callers dispatch here on the `rrc.hub` name_hash.
 *
 * The CBOR attempt uses [Cbor.decodeComplete], not `decode`, and that
 * distinction is the whole correctness of the fallback. `decode` stops
 * after the first item and ignores the rest, so a bare-UTF-8 name whose
 * first byte happens to be a plausible CBOR head decodes "successfully"
 * into garbage instead of failing over. Observed on a live mesh
 * 2026-08-31: "Michmesh RRC Hub" starts with `M` = 0x4d = major type 2
 * (byte string) length 13, so the name's own first letter was eaten as
 * a header and the app listed the hub as "ichmesh RRC H" — unfindable
 * by the user looking for MichMesh. "Nederlandse Kanalen" (`N` = 0x4e,
 * length 14) became "ederlandse Kan" the same way. Any bare-UTF-8 name
 * starting `@`-`W` or `` ` ``-`w` is a candidate; it bites only when the
 * implied length also fits the remaining bytes, which is why
 * "thatSFguy" (`t` = text length 20, overruns 9 bytes) escaped and
 * looked like proof the parser was fine.
 */
fun extractRrcHubName(appData: ByteArray): String? {
    if (appData.isEmpty()) return null

    val raw: String? = runCatching {
        when (val decoded = Cbor.decodeComplete(appData)) {
            is Map<*, *> -> {
                val hub = decoded.entries.firstOrNull { (k, _) ->
                    when (k) {
                        is String    -> k == "hub"
                        is ByteArray -> k.decodeToString() == "hub"
                        else         -> false
                    }
                }?.value
                when (hub) {
                    is String    -> hub
                    is ByteArray -> hub.decodeToString()
                    else         -> null
                }
            }
            is String    -> decoded
            is ByteArray -> decoded.decodeToString()
            else         -> null
        }
    }.getOrNull()
        ?: runCatching { appData.decodeToString(throwOnInvalidSequence = true) }.getOrNull()

    return raw?.let { sanitizeDisplayName(it) }
}

/**
 * Extract the recipient's `stamp_cost` from announce app_data per
 * SPEC §5.7.4. LXMF announces pack app_data as msgpack
 * `[display_name_bytes, stamp_cost]`; `stamp_cost` is an integer
 * in [1, 254] when the recipient requires a stamp, or null /
 * absent / 0 when no stamp is required.
 *
 * Returns null when:
 *   - app_data isn't valid msgpack
 *   - the decoded value isn't a list of length ≥ 2
 *   - element [1] is null / nil / 0 (= "no stamp required")
 *   - element [1] is outside the 1..254 valid range
 *
 * Returns the cost otherwise. msgpack decoders surface integer
 * values as `Int`, `Long`, or `Short` depending on encode width;
 * accept any `Number` and coerce.
 */
fun extractStampCost(appData: ByteArray): Int? {
    if (appData.isEmpty()) return null

    val decoded = runCatching { MessagePack.decode(appData) }.getOrNull() ?: return null
    val list = decoded as? List<*> ?: return null
    if (list.size < 2) return null
    // SPEC §4.3 "Reading the cost": prefer a numeric [3] (the exact,
    // possibly fractional cost, LXMF 1.3+), else [1] as int OR float —
    // upstream plans to move the fractional value into [1]. Our stamp
    // generator works in whole bits, so round UP: a stamp that clears
    // ceil(c) also clears c. Truncating (8.5 -> 8) would fall short.
    val raw = (list.getOrNull(3) as? Number) ?: (list[1] as? Number) ?: return null
    val cost = kotlin.math.ceil(raw.toDouble()).toInt()
    // Upstream treats < 1 / null as "no requirement". Since LXMF 1.3 the
    // valid range is 1 <= c < STAMP_COST_CAP (100), and upstream refuses to
    // generate above it (SPEC §5.7.4).
    return if (cost in 1 until io.github.thatsfguy.reticulum.crypto.Stamps.STAMP_COST_CAP) cost else null
}

/**
 * Build the 10-byte `random_hash` field of an announce.
 *
 * The name "random_hash" is misleading: only the first 5 bytes are
 * random. The trailing 5 bytes carry the emission **Unix timestamp in
 * seconds** as a big-endian unsigned 40-bit integer. Upstream RNS uses
 * those 5 trailing bytes to decide which of two announces from the
 * same destination is "newer" — see `RNS/Destination.py:282` and the
 * path-table merge logic at `RNS/Transport.py:1700-1745`.
 *
 * Implementations that emit 10 fully-random bytes appear to upstream
 * RNS as having an essentially random emission timestamp — sometimes
 * a far-future time (causing a fresh announce to "lose" against later
 * legitimate announces because RNS thinks our latest is older), and
 * sometimes a far-past time. Either way the path table churns
 * unpredictably and peers' attempts to message back race against
 * mis-ordered cache decisions.
 *
 * Verified against RNS 1.2.0 by `reticulum-specifications/SPEC.md` §4
 * which cites the exact upstream construction.
 *
 * @param random5Bytes 5 bytes of cryptographic randomness
 * @param unixSeconds emission time as Unix seconds; will be encoded big-endian uint40
 * @return 10 bytes: random5Bytes(5) || timestamp_be(5)
 */
fun buildRandomHash(random5Bytes: ByteArray, unixSeconds: Long): ByteArray {
    require(random5Bytes.size == 5) { "random5Bytes must be 5 bytes, got ${random5Bytes.size}" }
    require(unixSeconds in 0..0xFF_FF_FF_FF_FFL) {
        "unixSeconds must fit in unsigned 40 bits, got $unixSeconds"
    }
    val out = ByteArray(10)
    random5Bytes.copyInto(out, destinationOffset = 0)
    out[5] = ((unixSeconds shr 32) and 0xFF).toByte()
    out[6] = ((unixSeconds shr 24) and 0xFF).toByte()
    out[7] = ((unixSeconds shr 16) and 0xFF).toByte()
    out[8] = ((unixSeconds shr 8)  and 0xFF).toByte()
    out[9] = ( unixSeconds         and 0xFF).toByte()
    return out
}

/**
 * Pick the right display name when an announce arrives for a destination
 * we may already know. The priority is:
 *
 *   1. A real name extracted from THIS announce's app_data
 *   2. The display name we already had on the existing row (don't clobber
 *      a "ratdeck1" that came in with full app_data the first time, just
 *      because a later announce arrived from a relay that stripped or
 *      truncated app_data)
 *   3. The KnownDestinations label for this name_hash (e.g. "LXMF delivery")
 *      — the lowest-quality fallback, only used when we know nothing else
 *   4. Empty string
 *
 * Bug pre-2026-05: the engine wrote
 *   `extractDisplayName(...) ?: knownLabel ?: ""`
 * which jumped to the KnownDestinations label whenever the new announce
 * had no extractable name, OVERWRITING a perfectly good existing name.
 * Symptom: Ratdeck contact briefly shows as "LXMF delivery" after a
 * minimal re-announce, then flips back when a full app_data announce
 * arrives.
 */
fun resolveDisplayName(
    extracted: String?,
    existing: String?,
    knownLabel: String?,
): String {
    if (!extracted.isNullOrBlank()) return extracted
    if (!existing.isNullOrBlank())  return existing
    if (!knownLabel.isNullOrBlank()) return knownLabel
    return ""
}

internal fun concatBytes(arrays: List<ByteArray>): ByteArray {
    val total = arrays.sumOf { it.size }
    val out = ByteArray(total)
    var pos = 0
    for (a in arrays) { a.copyInto(out, pos); pos += a.size }
    return out
}
