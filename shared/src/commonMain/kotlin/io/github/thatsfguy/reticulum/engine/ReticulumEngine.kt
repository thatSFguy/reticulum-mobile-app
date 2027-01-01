package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.announce.KnownDestinations
import io.github.thatsfguy.reticulum.announce.extractCoordinates
import io.github.thatsfguy.reticulum.announce.extractDisplayName
import io.github.thatsfguy.reticulum.announce.parseAnnounce
import io.github.thatsfguy.reticulum.announce.parseTelemetryBytes
import io.github.thatsfguy.reticulum.announce.sanitizeDisplayName
import io.github.thatsfguy.reticulum.announce.validateAnnounce
import io.github.thatsfguy.reticulum.crypto.CryptoProvider
import io.github.thatsfguy.reticulum.crypto.Identity
import io.github.thatsfguy.reticulum.crypto.TokenCrypto
import io.github.thatsfguy.reticulum.crypto.computeDestinationHash
import io.github.thatsfguy.reticulum.link.Link
import io.github.thatsfguy.reticulum.link.computePacketFullHash
import io.github.thatsfguy.reticulum.lxmf.SignatureVariant
import io.github.thatsfguy.reticulum.lxmf.packMessage
import io.github.thatsfguy.reticulum.lxmf.unpackMessage
import io.github.thatsfguy.reticulum.lxmf.verifyMessageSignature
import io.github.thatsfguy.reticulum.protocol.CTX_NONE
import io.github.thatsfguy.reticulum.protocol.DEST_SINGLE
import io.github.thatsfguy.reticulum.protocol.HEADER_1
import io.github.thatsfguy.reticulum.protocol.PATH_STALE_MS
import io.github.thatsfguy.reticulum.protocol.MTU
import io.github.thatsfguy.reticulum.protocol.PACKET_ANNOUNCE
import io.github.thatsfguy.reticulum.protocol.PACKET_DATA
import io.github.thatsfguy.reticulum.protocol.PACKET_LINKREQ
import io.github.thatsfguy.reticulum.protocol.PACKET_PROOF
import io.github.thatsfguy.reticulum.protocol.HEADER_2
import io.github.thatsfguy.reticulum.protocol.TRANSPORT_BROADCAST
import io.github.thatsfguy.reticulum.protocol.TRANSPORT_TRANSPORT
import io.github.thatsfguy.reticulum.protocol.buildPacket
import io.github.thatsfguy.reticulum.protocol.parsePacket
import io.github.thatsfguy.reticulum.rrc.RrcCommands
import io.github.thatsfguy.reticulum.rrc.RrcInput
import io.github.thatsfguy.reticulum.store.DestinationRepository
import io.github.thatsfguy.reticulum.store.IdentityRepository
import io.github.thatsfguy.reticulum.store.MessageRepository
import io.github.thatsfguy.reticulum.store.StoredDestination
import io.github.thatsfguy.reticulum.store.StoredIdentity
import io.github.thatsfguy.reticulum.store.StoredMessage
import io.github.thatsfguy.reticulum.transport.Transport
import io.github.thatsfguy.reticulum.transport.hexToBytes
import io.github.thatsfguy.reticulum.transport.TransportState
import io.github.thatsfguy.reticulum.transport.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Defensive ceiling on a single inbound (or outbound) LXMF attachment
 * payload — `FIELD_IMAGE` (key 6) or one `FIELD_FILE_ATTACHMENTS`
 * (key 5) entry — **4 MB**.
 *
 * Pre-attachment-store, the ceiling was sized to Android's 2 MB Room
 * `CursorWindow` per-row limit (512 KB for images, 256 KB for files):
 * a multi-MB blob on a `messages` row crashed the whole conversation
 * query. With the attachment store moving payloads off-row into
 * app-private files (docs/ATTACHMENT-STORE.md), that limit no longer
 * applies — the row carries only a token. The limiter is now transport
 * + decode: a full-res phone JPEG is ~2–5 MB and the Reticulum
 * Resource layer's hard ceiling is 8 MB, so 4 MB clears realistic
 * Sideband / Columba output while still bounding what a hostile peer
 * can push into storage in one message. A payload past this is logged
 * + dropped (the rest of the message still saves).
 *
 * Note: multi-MB transfers are infeasible over a LoRa link (minutes
 * per image, likely timeout) — in practice full-res is a TCP-path
 * feature. See docs/ATTACHMENT-STORE.md §3.8.
 */
internal const val INBOUND_ATTACHMENT_MAX_BYTES = 4 * 1024 * 1024

/**
 * Audit 2026-07-28 L1: bounds on the attacker-controlled text fields that
 * go straight into the `messages` table. Attachments are already capped
 * ([INBOUND_ATTACHMENT_MAX_BYTES]) and moved off-row, but `content`, `title`
 * and `rawPacket` were uncapped — and an announce-less sender is always
 * "unverified", so the full multi-MB Resource plaintext could land in the
 * row's BLOB column. That overflows Android's 2 MB CursorWindow (read
 * failures) and the `messages` table has no eviction. Real LXMF text is
 * tiny; only a hostile peer sends multi-MB. rawPacket only exists to
 * re-verify a normal message later, so an oversized one is simply dropped
 * (the message stays unverified, which it already was).
 */
internal const val MAX_STORED_TEXT_CHARS = 128 * 1024
internal const val MAX_STORED_RAWPACKET_BYTES = 64 * 1024

/**
 * Audit 2026-07-28 L2: cap the announce app_data we hex-persist into a
 * destination row. A validly-signed announce can carry a large app_data
 * (it's inside signed_data), and the destinations table — though evicted at
 * MAX_DESTINATIONS — would otherwise store ~2× that as hex per row. Real
 * LXMF app_data is `[display_name, stamp_cost]` (tiny); telemetry app_data
 * is small too. The display name / telemetry are already extracted at ingest
 * into their own columns, and the re-parse reader (destAppDataBytes) treats
 * an empty value as "no stamp / no name", so oversized app_data is stored as
 * "" rather than truncated to invalid hex.
 */
internal const val MAX_STORED_APPDATA_BYTES = 4 * 1024

/** Upstream `PR_STAMP_TIMEOUT` (RNS 1.6.2): give up on a path-request stamp
 *  after 15 s and send nothing. The link-request twin lives in link/Link.kt. */
internal const val PR_STAMP_TIMEOUT_MS = 15_000L

/**
 * Caps on the telemetry a destination row keeps.
 *
 * Same reasoning as [MAX_STORED_APPDATA_BYTES], and it matters more now
 * that the table holds [MAX_DESTINATIONS] rows: with `appDataHex` out of
 * the list query, `telemetryJson` is the only column left on a listed
 * row whose size a *peer* decides, and the whole cap rests on that row
 * staying small.
 *
 * A pair count alone does not bound it. `stringifyValue` passes a
 * string value through unchanged and renders nested lists and maps
 * recursively, so one pair is enough to carry an arbitrarily wide
 * value. All three limits are therefore applied: how many pairs, how
 * long any one value may be, and the total across the map.
 *
 * The numbers come from what the row is FOR — the Nodes list renders
 * the whole map as a single `key=value  key=value` line, so anything
 * past a couple of hundred characters is already unreadable on a phone
 * before it is a size problem. Real telemetry is a handful of short
 * scalars and fits with room to spare.
 */
const val MAX_STORED_TELEMETRY_PAIRS = 32

/** Longest single telemetry value kept, in characters. */
const val MAX_STORED_TELEMETRY_VALUE_CHARS = 64

/**
 * Ceiling on the whole map's `key=value` weight, in characters.
 *
 * Sized from the measurement in `DestinationRowSizeTest`, not by feel:
 * this is the term that decides whether [MAX_DESTINATIONS] listed rows
 * fit the 2 MB CursorWindow. Real telemetry from an RNode or a
 * transport node runs ~70-90 characters, and the Nodes list renders the
 * whole map as one line, so this is already past what a phone can show.
 */
const val MAX_STORED_TELEMETRY_TOTAL_CHARS = 128

/**
 * Bound a parsed telemetry map to what a row may keep.
 *
 * Returns the input unchanged when it is already within every limit, so
 * the overwhelmingly common case allocates nothing.
 */
internal fun boundStoredTelemetry(t: Map<String, String>?): Map<String, String>? {
    if (t == null) return null
    val within = t.size <= MAX_STORED_TELEMETRY_PAIRS &&
        t.entries.all { it.value.length <= MAX_STORED_TELEMETRY_VALUE_CHARS } &&
        t.entries.sumOf { it.key.length + it.value.length + 2 } <= MAX_STORED_TELEMETRY_TOTAL_CHARS
    if (within) return t

    val out = LinkedHashMap<String, String>()
    var total = 0
    for ((k, v) in t) {
        if (out.size >= MAX_STORED_TELEMETRY_PAIRS) break
        // A key long enough to matter is not a telemetry key; drop the
        // pair rather than store a row keyed on junk.
        if (k.length > MAX_STORED_TELEMETRY_VALUE_CHARS) continue
        val value = if (v.length <= MAX_STORED_TELEMETRY_VALUE_CHARS) v
        else v.substring(0, MAX_STORED_TELEMETRY_VALUE_CHARS - 1) + "\u2026"
        val cost = k.length + value.length + 2
        if (total + cost > MAX_STORED_TELEMETRY_TOTAL_CHARS) break
        out[k] = value
        total += cost
    }
    return out
}

/**
 * How many announce-only destination rows the app keeps (MED-2).
 *
 * **This is a byte budget wearing a row count.** Android hands a Room
 * `Flow` its whole result through one CursorWindow, which defaults to
 * 2 MB, so what actually matters is `rows × bytes-per-listed-row`. That
 * is why the cap has moved twice:
 *
 *  - **5000 → 1000 (v1.1.26, 2026-05-13)** after a tester on a busy
 *    mesh crashed at ~1100 rows: `IllegalStateException: Couldn't read
 *    row 1123, col 0 from CursorWindow`. The rows were ~1.8 KB each,
 *    dominated by `appDataHex`.
 *  - **1000 → 2500 (2026-08-30)** after making the row cheap rather
 *    than guessing: `appDataHex` left the list query entirely (a full
 *    row measures 9234 B, a listed one 304 B) and telemetry gained a
 *    byte bound. `DestinationRowSizeTest` measures both the typical and
 *    the every-bound-maxed row and asserts this cap still fits inside
 *    [CURSOR_WINDOW_BUDGET_BYTES]; if a future column pushes the row
 *    wider, that test fails rather than a user's phone.
 *
 * Raising it further needs the same evidence, not optimism — the
 * measured worst-case row is what sets the ceiling. The way to make
 * destinations survive longer WITHOUT more rows is the tiered eviction
 * order in `evictUnfavoritedOldest`, which spends the rows it has on
 * radio-heard and operator-named nodes instead of anonymous churn.
 */
const val MAX_DESTINATIONS = 2_500

/**
 * Service aspects whose rows are exempt from the [MAX_DESTINATIONS]
 * count cap — infrastructure the user deliberately reaches for, which
 * announces slowly (correctly) and so loses a pure recency race against
 * delivery announces arriving tens per minute.
 *
 * **This list MUST match the `appName NOT IN (...)` literal in both
 * eviction queries** — `DestinationDao.evictUnfavoritedOldest` and the
 * iOS `.sq` `evictUnfavoritedOldest`. It exists so the per-aspect trim
 * below covers exactly what the main trim skips; a value in one and not
 * the other is a row nothing ever deletes.
 */
val EVICTION_EXEMPT_ASPECTS = listOf("lxmf.propagation", "rrc.hub")

/** Cap on a link-supplied name hint. A micron link's label is authored
 *  by whoever wrote the page, so it is untrusted text that lands in a
 *  list row; bound it the way an announce-extracted name is bounded. */
const val MAX_LINK_NAME_HINT = 64

/**
 * Largest NomadNet page that will be written to the cache, in bytes.
 *
 * The cache had no size limit of any kind until 2026-09-02 (audit M2).
 * That left it the last attacker-influenced table with no bound after
 * [MAX_DESTINATIONS] capped the destinations one, and by BYTES it was
 * the more dangerous of the two: destination rows were deliberately
 * shrunk to fit the CursorWindow budget, page rows hold whole documents
 * and were capped only by the Resource ceiling — 2 MB per segment,
 * 8 MB multi-segment.
 *
 * Two things went wrong past that line, and the cap fixes both:
 *
 *  - **Unbounded growth.** A large or hostile node serves as many
 *    distinct paths as it likes and every one was kept forever. On this
 *    app a bloated DB is not cosmetic — Room's `onCorruption` DELETES
 *    the database, which is how the 2026-07-28 incident cost a user
 *    their identity and messages.
 *  - **Silently poisoned rows.** A row over Android's 2 MB CursorWindow
 *    throws on read-back. It is swallowed by the caller's `runCatching`,
 *    so the page simply never renders from cache again while still
 *    occupying the table, and only a manual per-page clear removes it.
 *
 * 256 KB is far above any real `.mu` page (the largest observed on a
 * live mesh is single-digit KB) and an order of magnitude inside the
 * CursorWindow, so nothing legitimate is refused. A page over the cap
 * still LOADS and renders — it just isn't kept.
 */
const val MAX_CACHED_PAGE_BYTES = 256 * 1024

/**
 * How many cached pages to keep. Straight LRU on `fetchedAt`.
 *
 * With [MAX_CACHED_PAGE_BYTES] above, the table's worst case is bounded
 * at roughly 128 MB, and its realistic case at a few MB. A cached page
 * is a convenience copy of something re-fetchable, so unlike the
 * destinations table there is no protected tier: nothing here is worth
 * keeping at the cost of an unbounded table.
 */
const val MAX_CACHED_PAGES = 500

/**
 * Per-aspect ceiling for the [EVICTION_EXEMPT_ASPECTS] rows.
 *
 * **The exemption used to be absolute, and that was a denial of service
 * (audit 2026-08-31 F1).** `appName` is not a trust signal: it is
 * resolved from the announce's 10-byte `name_hash`, and
 * `SHA256("rrc.hub")[:10]` is a public constant, so any peer sharing a
 * transport path with us — the normal case on a TCP attachment to a
 * public transport node — can announce as `rrc.hub` from unlimited
 * freshly-generated identities for the cost of a self-signature. With
 * the rows exempt from eviction, nothing ever reclaimed them: the
 * table grew without bound and `observeByAppName("rrc.hub")` fed every
 * one of them into Android's 2 MB CursorWindow, which is the exact
 * `IllegalStateException` the MED-2 cap exists to prevent — and
 * permanent, because startup eviction could not touch exempt rows
 * either.
 *
 * So the exemption is now a bigger allowance, not an infinite one.
 * These sets are genuinely small in the wild (40 `rrc.hub` rows against
 * 2677 destinations, measured on a live mesh 2026-08-30), the same
 * tiered order and the same favorite / user-labeled / message-history
 * protections apply inside the aspect, and 256 is an order of magnitude
 * above the observed population — a real hub does not fall out, while a
 * flood is bounded at `aspects × 256` rows instead of unbounded.
 */
const val MAX_DESTINATIONS_PER_EXEMPT_ASPECT = 256

/**
 * The share of Android's 2 MB CursorWindow the destinations list may
 * occupy at its measured worst case.
 *
 * 80%, leaving headroom for the window's own per-row and per-field
 * bookkeeping, which is real but not directly measurable from a test.
 */
const val CURSOR_WINDOW_BUDGET_BYTES = (2 * 1024 * 1024 * 8L) / 10

internal fun boundStoredText(s: String): String =
    if (s.length <= MAX_STORED_TEXT_CHARS) s else s.substring(0, MAX_STORED_TEXT_CHARS)

internal fun boundStoredRawPacket(b: ByteArray?): ByteArray? =
    if (b == null || b.size <= MAX_STORED_RAWPACKET_BYTES) b else null

/**
 * Sentinel prefix written to [io.github.thatsfguy.reticulum.store.StoredMessage.lastError]
 * when an image-bearing send had to drop to the opportunistic
 * fallback (which can't carry images — single-packet MTU). The
 * subsequent PROOF flips the row's `state` to "delivered" but
 * leaves `lastError` untouched (partial-update semantics), so the
 * bubble renderer keys on this prefix to draw the ⚠ partial-
 * delivery indicator alongside the ✓.
 *
 * Stable prefix so the UI can match without binding to the exact
 * wording, and so future log telemetry can grep for it.
 */
internal const val IMAGE_DROPPED_MARKER: String = "image dropped — "

/**
 * [IMAGE_DROPPED_MARKER] sibling for a file attachment that couldn't
 * ride the opportunistic fallback. Same semantics — the bubble
 * renderer matches this prefix on `lastError` to draw the ⚠
 * partial-delivery indicator.
 */
internal const val FILE_DROPPED_MARKER: String = "file dropped — "

/**
 * [IMAGE_DROPPED_MARKER] sibling for a voice clip (`FIELD_AUDIO`) that
 * couldn't ride the opportunistic / relay fallback — same as a Resource
 * is point-to-point and can't fan out through the forwarding service, so
 * a group/relay send carries only the text. The bubble renderer matches
 * this prefix to draw the ⚠ partial-delivery indicator.
 */
internal const val AUDIO_DROPPED_MARKER: String = "voice clip dropped — "

/**
 * Link-establishment attempt budget for image-bearing sends.
 * Opportunistic fallback can't carry images (single-packet MTU),
 * so cycling through the full 4-link budget (SPEC §7.1) at
 * ~45 s/attempt just makes the user wait ~4 min before discovering
 * the image won't go. 2 attempts ≈ 100 s (45 s + 10 s gap + 45 s)
 * gives a single retry to absorb a transient LoRa collision while
 * still failing fast on a genuinely unreachable destination.
 */
internal const val IMAGE_LINK_MAX_ATTEMPTS: Int = 2

/**
 * Pull the optional LXMF `FIELD_IMAGE` payload out of a decoded
 * message's `fields` map. Returns `(bytes, size)` where `bytes` is the
 * extracted payload (or null when missing / wrong type / oversize) and
 * `size` is the raw bytecount of whatever was found (0 when the field
 * isn't present at all, > [INBOUND_ATTACHMENT_MAX_BYTES] when the value
 * was a ByteArray but exceeded the cap). Callers use the size to emit a
 * dropped-oversize diagnostic and to disambiguate "no image" from
 * "image too large".
 *
 * Key matching is `(Number).toInt() == 6` because msgpack decoders
 * surface the integer key as `Int`, `Long`, or `Short` depending on
 * encoded width — equality against a literal `6: Int` would miss
 * messages packed by `Long`-emitting encoders (Sideband's
 * `lxmf-python` is one of them on some `msgpack` releases).
 *
 * `internal` rather than `private` so the test source set can pin the
 * key-matching + cap behavior without standing up a full engine
 * harness.
 */
internal fun extractImageField(
    fields: Map<Any?, Any?>,
): Pair<ByteArray?, Int> {
    val entry = fields.entries.firstOrNull { (k, _) ->
        (k as? Number)?.toInt() == 6
    } ?: return null to 0

    // Wire format is `[extension_string, bytes]` (Sideband + Columba
    // canonical — see send-side comment in tryDeliverOverLink). Accept
    // bare ByteArray too for back-compat with our own v1.1.15-16
    // devices that shipped the wrong format before this fix. Receiver
    // doesn't actually use the extension — JPEG / PNG / WebP all
    // decode automatically from the file-magic header in the bytes —
    // but we tolerate any non-empty string at index [0] for forward-
    // compat with future codec ladder changes.
    val bytes: ByteArray = when (val v = entry.value) {
        is List<*> -> v.getOrNull(1) as? ByteArray
        is ByteArray -> v
        else -> null
    } ?: return null to 0
    return if (bytes.size <= INBOUND_ATTACHMENT_MAX_BYTES) {
        bytes to bytes.size
    } else {
        null to bytes.size
    }
}

/** One decoded LXMF audio clip (`FIELD_AUDIO`, key 7, SPEC §5.9.3).
 *  [mode] is the `AM_*` codec byte; [bytes] the raw encoded audio. */
internal class LxmfAudio(val mode: Int, val bytes: ByteArray)

/**
 * LXMF `FIELD_AUDIO` (`0x07`) `AM_*` mode bytes (SPEC §5.9.3). The mode
 * byte selects the codec the [LxmfAudio.bytes] are encoded with: the
 * Codec2 family (`0x01..0x09`, low-bitrate, LoRa-friendly), the Opus
 * family (`0x10..0x19`), or `0xFF` "custom" (inspect the bytes). The full
 * enumeration is kept so the UI can label a clip and decide playability
 * even before a decoder for that codec is wired.
 */
object AudioMode {
    const val CODEC2_450PWB = 0x01
    const val CODEC2_450 = 0x02
    const val CODEC2_700C = 0x03
    const val CODEC2_1200 = 0x04
    const val CODEC2_1300 = 0x05
    const val CODEC2_1400 = 0x06
    const val CODEC2_1600 = 0x07
    const val CODEC2_2400 = 0x08
    const val CODEC2_3200 = 0x09
    const val OPUS_OGG = 0x10
    const val OPUS_LBW = 0x11
    const val OPUS_MBW = 0x12
    const val OPUS_PTT = 0x13
    const val OPUS_RT_HDX = 0x14
    const val OPUS_RT_FDX = 0x15
    const val OPUS_STANDARD = 0x16
    const val OPUS_HQ = 0x17
    const val OPUS_BROADCAST = 0x18
    const val OPUS_LOSSLESS = 0x19
    const val CUSTOM = 0xFF

    /** Opus family — `0x10..0x19`. Android can decode these natively
     *  (OGG-contained at least) via MediaPlayer / MediaCodec. */
    fun isOpus(mode: Int): Boolean = mode in OPUS_OGG..OPUS_LOSSLESS

    /** Codec2 family — `0x01..0x09`. Needs a bundled Codec2 decoder;
     *  no native Android support. */
    fun isCodec2(mode: Int): Boolean = mode in CODEC2_450PWB..CODEC2_3200
}

/**
 * Pull the optional LXMF `FIELD_AUDIO` (integer key 7) clip out of a
 * decoded message's `fields` map. Wire shape is `[mode_byte(int),
 * audio_bytes(bytes)]` (SPEC §5.9.3) — structurally the image field's
 * `[ext, bytes]` with an int codec selector in slot 0. Returns null when
 * the field is absent, malformed, or the bytes exceed
 * [INBOUND_ATTACHMENT_MAX_BYTES].
 *
 * Key matching is `(Number).toInt() == 7` for the same msgpack
 * integer-width reason [extractImageField] documents. `internal` so the
 * test source set can pin the decode without a full engine harness.
 */
internal fun extractAudioField(fields: Map<Any?, Any?>): LxmfAudio? {
    val entry = fields.entries.firstOrNull { (k, _) ->
        (k as? Number)?.toInt() == 7
    } ?: return null
    val list = entry.value as? List<*> ?: return null
    val mode = (list.getOrNull(0) as? Number)?.toInt() ?: return null
    val bytes = list.getOrNull(1) as? ByteArray ?: return null
    if (bytes.size > INBOUND_ATTACHMENT_MAX_BYTES) return null
    return LxmfAudio(mode, bytes)
}

/**
 * Build the outbound LXMF `FIELD_AUDIO` (key 7) map entry for [audio].
 * Wire shape (SPEC §5.9.3) is the flat `[mode_byte(int), audio_bytes]` —
 * NOT a list of pairs (that's `FIELD_FILE_ATTACHMENTS` key 5). The mode is
 * emitted as a Kotlin `Int` so msgpack encodes it as an integer, the form
 * [extractAudioField] (and Sideband) expects. `internal` so the test
 * source set can pin the round-trip against [extractAudioField].
 */
internal fun audioField(audio: LxmfAudio): Map<Any?, Any?> =
    mapOf<Any?, Any?>(7 to listOf(audio.mode, audio.bytes))

/** File-name extension for an audio clip of the given [AudioMode] byte —
 *  used for the "save clip" suggested name. */
fun audioExtension(mode: Int): String = when {
    AudioMode.isOpus(mode) -> ".opus"
    AudioMode.isCodec2(mode) -> ".c2"
    else -> ".bin"
}

/** One decoded LXMF file attachment (`FIELD_FILE_ATTACHMENTS`, §5.9.7). */
internal class LxmfFileAttachment(val name: String, val bytes: ByteArray)

/**
 * Sanitise a sender-controlled attachment file name (SPEC §5.9.7): the
 * name is untrusted and must never influence a write path. Reduce to a
 * bare base name (drop any `/` or `\` path the sender baked in), strip
 * control characters, and fall back to a fixed name when nothing safe
 * is left (empty, or a pure `.` / `..`).
 */
internal fun sanitizeAttachmentName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
    val cleaned = base.filter { it.code >= 0x20 && it.code != 0x7F }.trim()
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "attachment" else cleaned
}

/**
 * Pull LXMF `FIELD_FILE_ATTACHMENTS` (integer key 5) out of a decoded
 * message's `fields` map. The wire value is a list of `[filename,
 * file_bytes]` pairs (SPEC §5.9.7). Returns the decoded attachments;
 * each name is run through [sanitizeAttachmentName], an oversize
 * attachment (> [INBOUND_ATTACHMENT_MAX_BYTES]) or a malformed entry
 * is skipped rather than failing the whole message.
 *
 * Key matching is `(Number).toInt() == 5` for the same reason
 * [extractImageField] uses it — msgpack decoders surface the integer
 * key as `Int` / `Long` / `Short` depending on encoded width.
 *
 * `internal` so the test source set can pin the decode + sanitisation
 * without standing up a full engine harness.
 */
internal fun extractFileAttachments(
    fields: Map<Any?, Any?>,
): List<LxmfFileAttachment> {
    val entry = fields.entries.firstOrNull { (k, _) ->
        (k as? Number)?.toInt() == 5
    } ?: return emptyList()
    val list = entry.value as? List<*> ?: return emptyList()
    val out = ArrayList<LxmfFileAttachment>()
    for (item in list) {
        val pair = item as? List<*> ?: continue
        val bytes = pair.getOrNull(1) as? ByteArray ?: continue
        if (bytes.size > INBOUND_ATTACHMENT_MAX_BYTES) continue
        // The file name may arrive as msgpack `str` or `bin` (§5.9.7 / §9.3).
        val name = when (val n = pair.getOrNull(0)) {
            is String -> n
            is ByteArray -> n.decodeToString()
            else -> ""
        }
        out.add(LxmfFileAttachment(sanitizeAttachmentName(name), bytes))
    }
    return out
}

/**
 * True when an inbound LXMF is telemetry-only: it carries
 * `FIELD_TELEMETRY` (0x02) and/or `FIELD_TELEMETRY_STREAM` (0x03,
 * SPEC §5.9.1) but nothing a human would see — no content, no title,
 * no image (6) / file attachments (5) / audio (7). Sideband, Columba,
 * and the signalk-reticulum plugin share location + sensor snapshots
 * as exactly such content-less messages on the normal `lxmf.delivery`
 * destination. This app doesn't consume LXMF telemetry, and storing
 * these rows produced phantom notifications + unread ticks against a
 * conversation that renders nothing (issue #49) — the bubble list
 * filters non-renderable rows, so the user saw an empty-message
 * notification with no message behind it.
 *
 * A telemetry field riding on a REAL message (text/attachment present)
 * does not match — the message stores normally and the telemetry value
 * is simply unused, as before. Key matching is `(Number).toInt()` for
 * the msgpack integer-width reason [extractImageField] documents.
 * `internal` for direct test coverage.
 */
internal fun isTelemetryOnlyLxmf(
    content: String,
    title: String,
    fields: Map<Any?, Any?>,
): Boolean {
    val keys = fields.keys.mapNotNull { (it as? Number)?.toInt() }.toSet()
    if (0x02 !in keys && 0x03 !in keys) return false
    val renderable = 0x05 in keys || 0x06 in keys || 0x07 in keys
    return !renderable && content.isBlank() && title.isBlank()
}

/**
 * Build the outbound LXMF `FIELD_FILE_ATTACHMENTS` (key 5) map entry
 * for [file]. Wire shape (SPEC §5.9.7) is a **list of `[filename,
 * file_bytes]` pairs** — `[[name, bytes]]` for our single attachment,
 * NOT a flat `[name, bytes]` (that flat shape is `FIELD_IMAGE` key 6).
 * The filename is emitted as a Kotlin `String` so msgpack encodes it
 * as `str`, the form Sideband expects.
 *
 * `internal` so the test source set can pin the shape against
 * [extractFileAttachments] without a full engine harness.
 */
internal fun fileAttachmentField(file: LxmfFileAttachment): Map<Any?, Any?> =
    mapOf<Any?, Any?>(5 to listOf(listOf(file.name, file.bytes)))

/**
 * FIELD_CUSTOM_TYPE value (SPEC §5.9.1, key `0xFB`) marking the
 * app↔fwdsvc "originator stamp". The accompanying FIELD_CUSTOM_DATA
 * (`0xFC`) carries the original reactor's **`source_hash`** — its
 * 16-byte `lxmf.delivery` destination hash, NOT its identity hash (the
 * cross-client convention settled on `source_hash`; fwdsvc v1.10.2,
 * Columba, and `docs/reaction-attribution.md` all agree). The receiver
 * resolves it to an identity hash (dest↔identity is bijective for
 * `lxmf.delivery`) — see [ReticulumEngine.resolveReactor]. This is an
 * application convention (NOT in SPEC.md — a custom field is built for
 * exactly this), so the app and fwdsvc MUST use this exact type string.
 * See `docs/reaction-attribution.md` and [extractReactionOrReply].
 */
internal const val ORIGINATOR_STAMP_TYPE = "originator-identity"

/**
 * What the inbound LXMF aux fields say about this message — either a
 * tap-back [Reaction] or a [Reply] pointer. We emit AND parse only the
 * official upstream LXMF 1.0.0 forms; the spec is the authority and we
 * don't track other clients' pre-1.0.0 app-extension shapes (the
 * `fields[16]` legacy forms were removed from SPEC §5.9 on 2026-06-19).
 *
 *  - **Reaction** — `FIELD_REACTION` (`0x40`), SPEC §5.9.8. An
 *    empty-body LXMF whose `fields[0x40]` is an int-keyed dict
 *    `{0x00: <raw 32-byte target message_id>, 0x01: <UTF-8 emoji>}`.
 *    The wire form carries NO reactor identity — attribution is the
 *    carrying LXMF's own source identity, resolved at the inbound call
 *    site (see [reactorIdentity]). Exception: a re-originating relay
 *    (the Go fwdsvc) re-signs the fanout as itself, so source_hash is
 *    the relay, not the reactor; such a relay MAY stamp the original
 *    reactor's `source_hash` in a FIELD_CUSTOM_DATA convention,
 *    surfaced here as [Reaction.reactorOverride] and honored only via
 *    the trust gate in [ReticulumEngine.resolveReactor]. See the
 *    originator-stamp block below and `docs/reaction-attribution.md`.
 *  - **Reply** — `FIELD_REPLY_TO` (`0x30`) + optional
 *    `FIELD_REPLY_QUOTE` (`0x31`), SPEC §5.9.9. `0x30` is the raw
 *    32-byte target message_id; `0x31` optionally carries the quoted
 *    text (UTF-8) for offline-receiver fallback.
 *
 * Both `message_id` carriers are the canonical id from §5.5 — the raw
 * wire bytes, hex-encoded here so the rest of the codebase
 * (StoredMessage.messageId, getByMessageId, etc.) sees consistent hex.
 *
 * **Bytes/str tolerance.** msgpack string/hash values may arrive as
 * `str` or `bin` depending on encoder; accept both (SPEC §5.6 / §5.9.8
 * / §5.9.9 precedent). **Inner-map decode tolerance:** the `0x40` value
 * is a msgpack map that may surface as `Map<Long, Any>` /
 * `Map<Any?, Any?>` depending on the runtime — match keys via a numeric
 * cast that doesn't depend on the map's static key type (SPEC §5.9.8).
 *
 * `internal` so the test source set can verify the branches without a
 * full engine harness.
 */
internal sealed class ReactionOrReply {
    data class Reaction(
        val reactionTo: String,
        val emoji: String,
        /** Original reactor's `source_hash` (lxmf.delivery destination
         *  hash, hex), recovered from the app↔fwdsvc FIELD_CUSTOM_DATA
         *  originator stamp when the carrying LXMF was re-originated by a
         *  relay (its `source_hash` is the relay, not the reactor). This
         *  is a DESTINATION hash — [ReticulumEngine.resolveReactor]
         *  resolves it to an identity hash and only honors it behind a
         *  trust gate (the stamp is unauthenticated). Null for direct or
         *  unstamped reactions. */
        val reactorOverride: String? = null,
    ) : ReactionOrReply()
    data class Reply(
        val replyTo: String,
        /** Optional quoted content from `FIELD_REPLY_QUOTE` (`0x31`).
         *  Null when the sender omitted it (the common case — the
         *  receiver resolves the target locally by hash). When present,
         *  the receiver can fall back to displaying this if the target
         *  row isn't found locally (out-of-order delivery, a row
         *  without messageId, etc.). */
        val quotedContent: String? = null,
    ) : ReactionOrReply()
}

internal fun extractReactionOrReply(fields: Map<Any?, Any?>): ReactionOrReply? {
    // String values may arrive as msgpack `str` (Kotlin String) or
    // `bin` (Kotlin ByteArray, decoded as UTF-8). Different encoders
    // pick differently — accept both per SPEC §5.6 / §5.9.8 / §5.9.9.
    fun stringValue(any: Any?): String? = when (any) {
        is String -> any
        is ByteArray -> runCatching { any.decodeToString() }.getOrNull()
        else -> null
    }
    // A raw 32-byte message_id (the spec'd carrier) hex-encoded; also
    // tolerate a hex String in case an encoder ships it hex-encoded.
    fun hashHex(any: Any?): String? = when (any) {
        is ByteArray -> if (any.isNotEmpty()) any.toHex() else null
        is String -> any.takeIf { it.isNotEmpty() }
        else -> null
    }
    // Look up an integer field key regardless of whether the msgpack
    // decoder surfaced it as Int or Long (umsgpack emits Long on some
    // releases). Works for both the top-level fields map and the inner
    // 0x40 dict (SPEC §5.9.8 inner-map decode tolerance).
    fun byIntKey(map: Map<Any?, Any?>, key: Int): Any? =
        map.entries.firstOrNull { (k, _) -> (k as? Number)?.toInt() == key }?.value

    // Originator stamp (app↔fwdsvc convention, NOT in SPEC — see
    // docs/reaction-attribution.md). A re-originating relay
    // re-signs the fanout as itself, so §5.9.8 source-based attribution
    // would credit the relay, not the reactor. Cooperating relays stamp
    // the original reactor's source_hash in LXMF FIELD_CUSTOM_TYPE/DATA:
    //   fields[0xFB] (FIELD_CUSTOM_TYPE) = "originator-identity"  (UTF-8)
    //   fields[0xFC] (FIELD_CUSTOM_DATA) = <reactor source_hash, 16 raw bytes>
    // Returns the source_hash hex when present, correctly typed, AND
    // well-formed (exactly 16 bytes / 32 hex chars) — a malformed value
    // is rejected here so it can never seed a garbage reactor key. The
    // value is a DESTINATION hash; the caller resolves + trust-gates it
    // (resolveReactor). Null → caller falls back to the carrying source.
    fun originatorStamp(): String? {
        if (stringValue(byIntKey(fields, 0xFB)) != ORIGINATOR_STAMP_TYPE) return null
        return when (val v = byIntKey(fields, 0xFC)) {
            is ByteArray -> if (v.size == 16) v.toHex() else null
            is String -> v.lowercase().takeIf { s ->
                s.length == 32 && s.all { it in "0123456789abcdef" }
            }
            else -> null
        }
    }

    // ---- FIELD_REACTION (0x40), SPEC §5.9.8 --------------------
    // int-keyed dict; no sender on the wire. Reactor identity is
    // resolved at the call site from source, or from the originator
    // stamp (above) when a relay re-originated the carrying message.
    @Suppress("UNCHECKED_CAST")
    val reactionMap = byIntKey(fields, 0x40) as? Map<Any?, Any?>
    if (reactionMap != null) {
        val reactionTo = hashHex(byIntKey(reactionMap, 0x00))   // REACTION_TO
        val emoji = stringValue(byIntKey(reactionMap, 0x01))    // REACTION_CONTENT
        if (reactionTo != null && emoji != null) {
            return ReactionOrReply.Reaction(reactionTo, emoji, originatorStamp())
        }
    }

    // ---- FIELD_REPLY_TO (0x30) + optional FIELD_REPLY_QUOTE (0x31),
    //      SPEC §5.9.9 ------------------------------------------------
    val replyTo = hashHex(byIntKey(fields, 0x30))
    if (replyTo != null) {
        val quoted = stringValue(byIntKey(fields, 0x31))
        return ReactionOrReply.Reply(replyTo, quoted)
    }
    return null
}

/**
 * Glue between the protocol stack, the active [Transport], and the
 * persistent repositories. One instance per app lifetime; held by the
 * Android foreground service.
 */
class ReticulumEngine(
    private val crypto: CryptoProvider,
    private val identityRepo: IdentityRepository,
    private val destinationRepo: DestinationRepository,
    private val messageRepo: MessageRepository,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = { 0L },
    private val displayNameProvider: () -> String = { "Reticulum Mobile" },
    /** When true, inbound LXMF whose signature cannot be verified
     *  against a known announce is dropped instead of being saved
     *  as `state="unverified"`. Default is `false` (preserve the
     *  legacy "show as unverified, retroactively flip to verified
     *  when the sender's announce arrives" UX). Wired to a
     *  per-user setting via a provider callback so the user can
     *  toggle without restarting the service. Audit reference:
     *  2026-05-13 MED-6. */
    private val dropUnverifiedProvider: () -> Boolean = { false },
    /** The `stamp_cost` this destination advertises in its announce
     *  `app_data[1]` (SPEC §5.7.4) — "senders must burn this many
     *  leading zero bits of proof-of-work to message me". `0` (the
     *  default) means no requirement and is emitted as the upstream
     *  "no stamp needed" sentinel. Values are clamped to
     *  `1..LxmfStamp.MAX_ADVERTISED_COST`; a cost we ourselves would
     *  refuse to compute would only isolate us from our own peers.
     *  Read through a provider so the user can change it without
     *  restarting the service — but note it only reaches senders on
     *  the NEXT announce. */
    private val stampCostProvider: () -> Int = { 0 },
    /** SPEC §5.7.4 `_enforce_stamps`. When false (upstream's default,
     *  and ours) an inbound message that is missing a stamp or whose
     *  stamp doesn't meet [stampCostProvider] is still accepted and
     *  the outcome is only logged. When true it is dropped on the
     *  floor. Meaningless while [stampCostProvider] returns 0 — with
     *  no advertised cost, senders are correct not to stamp. */
    private val enforceStampsProvider: () -> Boolean = { false },
    /** Optional NomadNet page cache. When provided, [fetchNomadPage]
     *  writes successful fetches here so the UI can render the previous
     *  version on next visit while a fresh fetch runs in the background.
     *  Null in tests or when the caller doesn't want caching. */
    private val nomadPageCache: io.github.thatsfguy.reticulum.store.NomadPageCacheRepository? = null,
    /** Persists our SPEC §4.7 announce stamp across restarts. The in-memory
     *  default is correct but re-does ~2^25 hashes of work every cold start;
     *  both apps pass a real store. */
    private val announceStampStore: io.github.thatsfguy.reticulum.store.AnnounceStampStore =
        io.github.thatsfguy.reticulum.store.InMemoryAnnounceStampStore(),
    /** Where path-request and link-request proof-of-work runs (SPEC §7.1,
     *  §6.1.1). Off the UI thread in production; virtual-time tests pass
     *  their test dispatcher so the work and its 15 s timeout share a clock. */
    private val computeDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
    /** The RNode radio settings, for the LoRa on-air bitrate that scales
     *  LXMF retry timing (SPEC §7.1, [LxmfRetrySchedule]). Null means the
     *  [io.github.thatsfguy.reticulum.platform.RadioConfig] defaults. */
    private val radioConfigProvider: () -> io.github.thatsfguy.reticulum.platform.RadioConfig? = { null },
    /** Uniform [0, 1) source for retry jitter. Injectable for tests. */
    private val jitterUnit: () -> Double = { kotlin.random.Random.nextDouble() },
    /** Optional Reticulum Relay Chat storage. When provided, the
     *  experimental [openRrcSession] path is available and RRC room
     *  history / hub state are persisted via [RrcPersistence]. Null in
     *  tests and on builds where the experimental flag is off — every
     *  RRC engine method then fails fast with "RRC storage not
     *  configured". */
    private val rrcRepo: io.github.thatsfguy.reticulum.store.RrcRepository? = null,
    /** Optional off-row attachment store. When provided, inbound and
     *  outbound LXMF attachment payloads (`FIELD_IMAGE` /
     *  `FIELD_FILE_ATTACHMENTS`) are written to app-private files and
     *  the `StoredMessage` row carries only an opaque token + byte
     *  count, instead of a multi-MB BLOB that would bust Android's
     *  2 MB `CursorWindow` per-row limit. Null in engine unit tests
     *  and any caller that hasn't wired a store — the receive/send
     *  paths then fall back to the legacy in-row blob columns. See
     *  docs/ATTACHMENT-STORE.md §3.4-3.5. */
    private val attachmentStore: io.github.thatsfguy.reticulum.store.AttachmentStore? = null,
) {
    private val tokenCrypto = TokenCrypto(crypto)

    /**
     * Move an inbound/outbound image payload off the DB row. With an
     * [attachmentStore] configured (production), [bytes] are written
     * to a file and the returned row carries only `imageToken` +
     * `imageSize`; without one (engine unit tests) — or if the store
     * write fails — the bytes fall back to the legacy `imageBytes`
     * blob column so the message is never lost. No-op when [bytes] is
     * null. docs/ATTACHMENT-STORE.md §3.4-3.5.
     */
    private suspend fun StoredMessage.withImage(bytes: ByteArray?): StoredMessage {
        if (bytes == null) return this
        val token = attachmentStore?.let { store ->
            runCatching { store.put(bytes) }
                .onFailure {
                    _events.tryEmit(EngineEvent.Log(
                        "attachment store: image put failed (${it::class.simpleName}) — keeping bytes on-row"
                    ))
                }
                .getOrNull()
        }
        return if (token != null) copy(imageToken = token, imageSize = bytes.size)
        else copy(imageBytes = bytes)
    }

    /**
     * Off-row twin of [withImage] for a decoded `FIELD_FILE_ATTACHMENTS`
     * entry. The sanitised [LxmfFileAttachment.name] always lands on
     * the row; the bytes go to the store as `attachmentToken` /
     * `attachmentSize`, or to the legacy `attachmentBytes` blob when no
     * store is wired / the write fails. No-op when [file] is null.
     */
    private suspend fun StoredMessage.withFile(file: LxmfFileAttachment?): StoredMessage {
        if (file == null) return this
        val token = attachmentStore?.let { store ->
            runCatching { store.put(file.bytes) }
                .onFailure {
                    _events.tryEmit(EngineEvent.Log(
                        "attachment store: file put failed (${it::class.simpleName}) — keeping bytes on-row"
                    ))
                }
                .getOrNull()
        }
        return if (token != null)
            copy(attachmentName = file.name, attachmentToken = token, attachmentSize = file.bytes.size)
        else
            copy(attachmentName = file.name, attachmentBytes = file.bytes)
    }

    /**
     * Off-row twin of [withFile] for a decoded `FIELD_AUDIO` clip (SPEC
     * §5.9.3). The bytes reuse the attachment-store columns; [audioMode]
     * marks the row as a playable clip and records the codec. A synthetic
     * "clip.<ext>" name gives the save-as path something sensible. No-op
     * when [audio] is null.
     */
    private suspend fun StoredMessage.withAudio(audio: LxmfAudio?): StoredMessage {
        if (audio == null) return this
        val name = "clip" + audioExtension(audio.mode)
        val token = attachmentStore?.let { store ->
            runCatching { store.put(audio.bytes) }
                .onFailure {
                    _events.tryEmit(EngineEvent.Log(
                        "attachment store: audio put failed (${it::class.simpleName}) — keeping bytes on-row"
                    ))
                }
                .getOrNull()
        }
        return if (token != null)
            copy(attachmentName = name, attachmentToken = token, attachmentSize = audio.bytes.size, audioMode = audio.mode)
        else
            copy(attachmentName = name, attachmentBytes = audio.bytes, audioMode = audio.mode)
    }

    /**
     * Delete the attachment-store files referenced by [messages] —
     * called from the message-delete paths so a cleared conversation
     * doesn't leak its image / file payloads on disk. No-op when no
     * store is wired or a row carries no token (legacy in-row blobs
     * go away with the row). docs/ATTACHMENT-STORE.md §3.7.
     */
    private suspend fun deleteAttachmentsFor(messages: List<StoredMessage>) {
        val store = attachmentStore ?: return
        for (m in messages) {
            m.imageToken?.let { runCatching { store.delete(it) } }
            m.attachmentToken?.let { runCatching { store.delete(it) } }
        }
    }

    private var identity: Identity? = null

    private val _connections = MutableStateFlow<List<ConnectionState>>(emptyList())
    /** All currently-attached transports, one entry per [TransportKind]. UI
     *  iterates this for "Connected: BLE (up 5m), TCP (up 12m)" status lines. */
    val connections: StateFlow<List<ConnectionState>> = _connections

    /** "Primary" view of the connection set used by widget code that just
     *  wants one number — picks the first Connected entry, else the first
     *  Connecting, else Disconnected. Kept for back-compat with the
     *  pre-multi-transport UI surfaces; new code should consume [connections]. */
    private val _connection = MutableStateFlow(ConnectionState(TransportState.Disconnected, kind = null, changedAtMs = nowMs()))
    val connection: StateFlow<ConnectionState> = _connection

    private fun emitConnection(state: TransportState, kind: TransportKind) {
        val now = nowMs()
        val current = _connections.value
        val existing = current.firstOrNull { it.kind == kind }
        val updated = if (existing == null) {
            current + ConnectionState(state, kind, now)
        } else if (existing.transport == state) {
            current  // no-op: same state, don't reset the timer
        } else {
            current.map { if (it.kind == kind) ConnectionState(state, kind, now) else it }
        }
        if (updated !== current) _connections.value = updated
        recomputePrimary()
    }

    private fun removeConnection(kind: TransportKind) {
        val pruned = _connections.value.filterNot { it.kind == kind }
        if (pruned.size != _connections.value.size) {
            _connections.value = pruned
            recomputePrimary()
        }
    }

    private fun recomputePrimary() {
        val list = _connections.value
        val pick = list.firstOrNull { it.transport == TransportState.Connected }
            ?: list.firstOrNull { it.transport == TransportState.Connecting }
            ?: list.firstOrNull()
            ?: ConnectionState(TransportState.Disconnected, kind = null, changedAtMs = nowMs())
        if (_connection.value.transport != pick.transport ||
            _connection.value.kind != pick.kind ||
            _connection.value.changedAtMs != pick.changedAtMs) {
            _connection.value = pick
        }
    }

    private val _events = MutableSharedFlow<EngineEvent>(replay = 0, extraBufferCapacity = 64)

    /** Hash of each destination an announce just arrived for. Ends the
     *  wait in [refreshRouteBeforeLink]. */
    private val announceHeard = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val events: Flow<EngineEvent> = _events.asSharedFlow()

    /** Per-kind attached transport plus its pump/state-mirror jobs. */
    private data class Attached(
        val transport: Transport,
        val pumpJob: Job,
        val stateMirrorJob: Job,
    )
    private val transports: MutableMap<TransportKind, Attached> = mutableMapOf()
    /** One re-announce timer per attached [TransportKind], each running on
     *  that kind's [announceIntervalMsFor] cadence. */
    private val reannounceJobs: MutableMap<TransportKind, Job> = mutableMapOf()

    /** Per-Link transport pinning. After an LRPROOF arrives (or a
     *  LINKREQUEST is accepted as responder), every subsequent packet on
     *  that link follows the same kind it was first heard on. Outbound
     *  packets via [sendForLink] read from this map. */
    private val linkKinds: MutableMap<String, TransportKind> = mutableMapOf()

    /** Active outbound Link sessions, keyed by link_id hex. The pump routes
     *  inbound packets to a session when destHash matches a key here. */
    private val activeSessions: MutableMap<String, LinkPump> = mutableMapOf()

    /** Only touched from the inbound pump, which is serialized. */
    private val linkRequestBuckets = mutableMapOf<TransportKind, TokenBucket>()
    private val throttledLinkRequestKinds = mutableSetOf<TransportKind>()
    private val sessionsLock = kotlinx.coroutines.sync.Mutex()

    /** Serializes [handleIncoming] across all attached transports.
     *  Simultaneous BLE + TCP each run their own pump coroutine
     *  ([attach]); without this they race the non-thread-safe dedup sets
     *  ([seenIncomingDataHashes] / [seenAnnounceHashes] — the LRU
     *  `iterator().remove()` can throw ConcurrentModificationException)
     *  and the durable replay check-then-insert (getByMessageId → save
     *  spans one handleIncoming call), letting the same packet replayed
     *  on a second transport slip past dedup. handleIncoming never awaits
     *  a future inbound packet, so this can't deadlock; lock order is
     *  always inboundMutex → sessionsLock. */
    private val inboundMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * v0.1.66 NomadNet link reuse cache. Keyed by destHash hex, holds
     * the [LinkSession] established for the most recent fetchNomadPage
     * to that destination plus whether we already sent LINKIDENTIFY on
     * it. A subsequent fetch reuses the session if it's still ACTIVE
     * AND the identify state matches — saves the LRPROOF round-trip
     * (~1.5-6s per hop) and is a prerequisite for partials.
     *
     * Mismatched identify state (cached anonymous → request identified
     * or vice versa) drops the cached session and re-establishes;
     * upstream Browser.py:1245-1250 makes the identify decision once
     * per Link, and we keep the same invariant.
     *
     * Locked under [sessionsLock] alongside activeSessions because
     * removals are coordinated when a link closes.
     */
    private data class NomadLink(val session: LinkSession, val identified: Boolean, val linkIdHex: String)
    private val nomadLinks: MutableMap<String, NomadLink> = mutableMapOf()

    /**
     * v0.1.89 LXMF link cache. Same shape as [nomadLinks] but for the
     * Sideband-style "send a message over a Reticulum Link" path
     * primary-delivery flow uses. Reused for follow-up sends to the
     * same destination so each message after the first only pays the
     * encrypt + send + per-packet PROOF round-trip, not a fresh
     * LRPROOF handshake.
     *
     * Locked under [sessionsLock] alongside [activeSessions] and
     * [nomadLinks] because removals are coordinated when a link closes
     * or the engine detaches a transport.
     */
    private data class LxmfLink(val session: LinkSession, val linkIdHex: String)
    private val lxmfLinks: MutableMap<String, LxmfLink> = mutableMapOf()

    /** Hashes we've already issued a path request for in this session,
     *  to keep the "unverified message → request identity" loop from
     *  spamming the mesh if the same unknown sender keeps writing. */
    private val pathRequestsSent = mutableSetOf<String>()

    /**
     * Our path-request `transport_id` (SPEC §7.1). A leaf has no
     * persistent transport identity, so upstream uses an ephemeral one
     * generated at start-up; this is ours. Only used by relays for loop
     * detection — it identifies nothing.
     */
    private val pathRequestTransportId: ByteArray by lazy { crypto.randomBytes(16) }

    /** Truncated packet hashes (16 bytes, hex) of opportunistic DATA
     *  packets we've already accepted in this session. Senders like
     *  Sideband retransmit until a proof arrives, so until our proof
     *  propagates back we may see the same packet multiple times.
     *  We always reply with a fresh proof but only store the message
     *  once. Bounded LRU; resets on engine restart. */
    private val seenIncomingDataHashes = LinkedHashSet<String>()
    private val seenIncomingDataCap = 256

    /** message_id hex → stamp value (leading zero bits) for inbound
     *  messages we've already validated. Validating a stamp means
     *  deriving a 768 KiB workblock (SPEC §5.7.2), which is the one
     *  expensive thing an unauthenticated peer can make us do — this
     *  caps it at once per distinct message_id so a replay flood
     *  costs the attacker bandwidth and us a map lookup. Insertion-
     *  ordered with the same roll-the-oldest eviction as
     *  [seenIncomingDataHashes]. */
    private val stampVerdicts = LinkedHashMap<String, Int>()
    private val stampVerdictCap = 128

    /** Truncated full packet hashes (16 bytes hex) of announces we've
     *  already ingested in this session. The same announce typically
     *  arrives via several redundant relay paths through a single rnsd
     *  attachment — without dedup, every announce shows up 5-6× in the
     *  log and the destination row gets pointlessly upserted each time. */
    private val seenAnnounceHashes = LinkedHashSet<String>()
    private val seenAnnounceCap = 512

    /** The hub each transport kind last attached to. Kept across
     *  detach, so disconnecting and then picking another hub still
     *  counts as moving. */
    private val lastEndpointByKind = mutableMapOf<TransportKind, String>()

    /**
     * MED-2 announce-flood eviction. We let `destinationRepo` grow
     * up to [MAX_DESTINATIONS] non-favorited rows; past that
     * threshold each subsequent announce evicts the excess. Which rows
     * lose is tiered rather than purely oldest-first — radio-heard and
     * operator-named destinations outrank anonymous mesh churn, with
     * `lastSeen` deciding inside a tier. See the query's own docs on
     * `evictUnfavoritedOldest`. Favorited contacts, user-renamed entries,
     * and **any contact with message history** are exempt — those are
     * deliberate state the user shouldn't lose to flood pressure. (The
     * message-history exemption was added 2026-06-24: an un-favorited
     * contact you were actively chatting with on a busy TCP mesh could
     * be evicted mid-conversation, dropping its public key so the chat
     * reverted to "(unknown sender)" and couldn't send until the peer
     * re-announced.) Eviction is throttled to every
     * [EVICTION_INTERVAL_ANNOUNCES] new announces so a busy mesh
     * doesn't run the DELETE on every packet (Room/SQLDelight handle
     * the DELETE cheaply, but skipping it most of the time is
     * cheaper still). Audit reference: 2026-05-13 MED-2.
     *
     * **Cap lowered 2026-05-13 v1.1.26 from 5000 → 1000.** A
     * tester running on a busy mesh accumulated 1100+ destination
     * rows (each carrying a 64-byte publicKey BLOB + 16-byte
     * nextHop + appDataHex). The Flow-based `observeDestinations`
     * query in Room loaded the whole result into one CursorWindow,
     * which has a 2 MB Android default. 1100 × ~500 B overflowed:
     *
     *   FATAL EXCEPTION: java.lang.IllegalStateException: Couldn't
     *   read row 1123, col 0 from CursorWindow ...
     *
     * 1000 × ~500 B = ~500 KB, comfortably under the limit with
     * headroom for future column additions. Eviction also fires
     * EAGERLY at engine startup (see [evictDestinationsOnStartup])
     * so users whose tables grew past the cap on pre-1.1.26 builds
     * get cleaned up on next launch instead of waiting for 10
     * announces.
     *
     * **Cap raised 2026-08-30 from 1000 → 2500** — see
     * [MAX_DESTINATIONS], which is where the number and its budget now
     * live.
     */
    private var announcesSinceEviction = 0
    private val EVICTION_INTERVAL_ANNOUNCES = 10

    private suspend fun maybeEvictDestinations() {
        announcesSinceEviction++
        if (announcesSinceEviction < EVICTION_INTERVAL_ANNOUNCES) return
        announcesSinceEviction = 0
        runCatching {
            val deleted = destinationRepo.evictUnfavoritedOldest(MAX_DESTINATIONS)
            if (deleted > 0) {
                _events.tryEmit(EngineEvent.Log(
                    "evicted $deleted unfavorited destination rows past $MAX_DESTINATIONS cap"
                ))
            }
            evictExemptAspects()
        }.onFailure {
            _events.tryEmit(EngineEvent.Log("destination eviction failed: ${it.message}"))
        }
    }

    /**
     * Trim each [EVICTION_EXEMPT_ASPECTS] aspect to
     * [MAX_DESTINATIONS_PER_EXEMPT_ASPECT] rows.
     *
     * The main eviction skips these aspects on purpose, so without this
     * pass they are the one part of the table nothing ever reclaims —
     * and `appName` is claimed by the announcer, not granted by us, so
     * "few in number" is not a property we get to assume. Runs on the
     * same cadence and from the same two entry points as the main
     * eviction. Audit reference: 2026-08-31 F1.
     */
    private suspend fun evictExemptAspects() {
        for (aspect in EVICTION_EXEMPT_ASPECTS) {
            val n = destinationRepo.evictByAppNameOldest(
                aspect, MAX_DESTINATIONS_PER_EXEMPT_ASPECT,
            )
            if (n > 0) {
                _events.tryEmit(EngineEvent.Log(
                    "evicted $n '$aspect' rows past the " +
                        "$MAX_DESTINATIONS_PER_EXEMPT_ASPECT per-aspect cap"
                ))
            }
        }
    }

    /**
     * Run the eviction immediately on engine init so any
     * pre-1.1.26 install whose table grew past 1000 rows gets
     * trimmed before the UI subscribes to the destinations Flow.
     * Without this, the first `observeDestinations()` query
     * after launch loads all rows into a CursorWindow and crashes
     * with IllegalStateException at the 2 MB Android default. We
     * also reset `announcesSinceEviction` so the normal cadence
     * counter doesn't run an immediate second eviction. Audit
     * reference: 2026-05-13 MED-2 follow-up.
     */
    suspend fun evictDestinationsOnStartup() {
        runCatching {
            val deleted = destinationRepo.evictUnfavoritedOldest(MAX_DESTINATIONS)
            if (deleted > 0) {
                _events.tryEmit(EngineEvent.Log(
                    "startup eviction: $deleted unfavorited destination rows past $MAX_DESTINATIONS cap"
                ))
            }
            // An install that grew an unbounded exempt aspect on an
            // older build is exactly the table that crashed the Rooms
            // tab, and it can only be cleared here — the UI subscribes
            // to the per-aspect Flow before any announce arrives.
            evictExemptAspects()
            announcesSinceEviction = 0
        }.onFailure {
            _events.tryEmit(EngineEvent.Log("startup destination eviction failed: ${it.message}"))
        }
        // The page cache had no bound at all before 2026-09-02, so an
        // install that already grew one can only be reclaimed here —
        // same reason the exempt-aspect trim above runs at startup
        // rather than waiting for the next announce (audit M2).
        runCatching {
            val dropped = nomadPageCache?.evictOldest(MAX_CACHED_PAGES) ?: 0
            if (dropped > 0) {
                _events.tryEmit(EngineEvent.Log(
                    "startup eviction: $dropped cached page(s) past the $MAX_CACHED_PAGES cap"
                ))
            }
        }.onFailure {
            _events.tryEmit(EngineEvent.Log("startup page-cache eviction failed: ${it.message}"))
        }
    }

    /**
     * Startup orphan GC for the attachment store: collect every token
     * still referenced by a message row and delete any stored file
     * that isn't in that set. Backstops the rare crash between a
     * row-delete and the matching [deleteAttachmentsFor] in the
     * delete paths — without this, those files would leak forever.
     * No-op when no attachment store is wired.
     *
     * Run once at engine startup (Android `ReticulumService.onCreate`,
     * iOS `ReticulumStore.init`) alongside [evictDestinationsOnStartup].
     * docs/ATTACHMENT-STORE.md §3.7.
     */
    suspend fun sweepAttachmentsOnStartup() {
        val store = attachmentStore ?: return
        runCatching {
            val live = HashSet<String>()
            for (m in messageRepo.getAll()) {
                m.imageToken?.let { live.add(it) }
                m.attachmentToken?.let { live.add(it) }
            }
            store.sweep(live)
        }.onFailure {
            _events.tryEmit(EngineEvent.Log("startup attachment sweep failed: ${it.message}"))
        }
    }

    /** Wall-clock millis of our most recent announce, per network type.
     *  Each [TransportKind] throttles independently so the internet
     *  fabric (TCP) and direct RF/LoRa re-announce on their own cadences
     *  (see [announceIntervalMsFor]). Used by [sendAnnounceIfDue] to
     *  coalesce burst announces — without this, reconnect storms +
     *  per-link announces could trip a hub's announce_rate_target
     *  throttle and leave our destination silently held /
     *  down-prioritised on the server. */
    private val lastAnnounceByKind: MutableMap<TransportKind, Long> = mutableMapOf()

    /** Wall-clock ms of the last ratchet rotation. 0 = never rotated.
     *  Time-gated by [DEFAULT_RATCHET_INTERVAL_MS] so peers don't race
     *  in-flight DATA against rotation. Persisted in the identity row
     *  and restored by [ensureIdentity] — an unpersisted clock reads 0
     *  on every cold start and rotates on the first announce, churning
     *  through ratchets peers still encrypt to (SPEC §7.4). */
    private var lastRatchetRotationMs: Long = 0L

    /** Periodic re-announce interval per network type. Reticulum
     *  penalizes frequent announcers — transport nodes apply
     *  announce_rate_target / _grace / _penalty and push spammy
     *  destinations to the back of the propagation queue (upstream
     *  manual, "Announce Rate Control"). Guidance is "no more than once
     *  an hour", so:
     *   - [TransportKind.Tcp] internet hub: 60 min — at/above any hub's
     *     rate-limit (e.g. rns.michmesh.net = 15 min) so we stay clear of
     *     the grace/penalty edge on stricter hubs too.
     *   - RF/LoRa (Ble/BtClassic/Usb): 10 min — no transport node
     *     enforces limits here. SPEC §9.7 recommends 5–10 min for LoRa
     *     and mobile clients, and since RNS 1.6 a leaf forgets a path
     *     unused for 12 min (UNUSED_PATH_LINGER_LEAF), so an hourly
     *     announce left peers re-learning our path with a `path?` before
     *     most first messages. One ~400 B announce per 10 min is a small
     *     share of LoRa airtime.
     *   - [TransportKind.KissTcp] software-modem TNC (modem73 etc.): RF —
     *     the TCP hop is only localhost; the bytes go out over a ham radio
     *     at hundreds of bps to a few kbps, so airtime is scarcer still.
     *  Kept per-kind so the two can diverge later without a refactor. */
    private fun announceIntervalMsFor(kind: TransportKind): Long = when (kind) {
        TransportKind.Tcp -> 60 * 60_000L
        TransportKind.Ble,
        TransportKind.BtClassic,
        TransportKind.Usb,
        TransportKind.KissTcp -> 10 * 60_000L
    }

    /** True for direct RF/LoRa transports (everything except the TCP
     *  internet hub — a KISS-over-TCP TNC is RF, the socket is just the
     *  local link to the modem). RF has no transport node enforcing
     *  announce rate limits, so the before-send re-announce burst is
     *  RF-only. */
    private fun isRfKind(kind: TransportKind): Boolean = kind != TransportKind.Tcp

    /** True when any attached transport is RF/LoRa-class. Broadcast
     *  sends go out on every attached transport, so retry backoff and
     *  path? settle windows must pace for the slowest PHY in the mix —
     *  a retry below the real RF round trip is a guaranteed redundant
     *  transmission (the proof is still in flight when it fires). */
    private fun anyRfAttached(): Boolean = transports.keys.any { isRfKind(it) }

    /** Path? settle window for the current transport mix — 7 s
     *  (upstream LXMF PATH_REQUEST_WAIT) when RF is attached, 1.5 s
     *  TCP-only. See [pathSettleMsFor]. */
    private fun pathSettleMs(): Long = pathSettleMsFor(anyRfAttached())

    /** Minimum age of our last RF announce before [sendMessage] tops up
     *  our return path up front (RF-only). Keeps the recipient's
     *  delivery-side cache (`known` map / reverse_path) warm so its
     *  `ActiveTo` / `Recall(ourHash)` returns current values when it
     *  sends the reply / delivery proof. RF-only because TCP hubs
     *  rate-limit announces — on the internet fabric we rely on the
     *  periodic hourly announce instead of bursting one per message.
     *  10 min matches [AFFINITY_STALE_MS]: short enough that a fresh
     *  conversation has a current return path, long enough that an
     *  active back-and-forth doesn't re-announce per message. */
    private val REANNOUNCE_BEFORE_SEND_RF_MS: Long = 10 * 60_000L

    /** Load existing identity from storage, or generate a fresh one. */
    // @Throws on every suspend function called directly from Swift —
    // use Exception::class on new ones, since an unlisted type still aborts —
    // see the import/export sister fix above for the SIGABRT story
    // K/N inflicts when an unannotated suspend throws. ensureIdentity
    // can throw on crypto-layer keygen failure or identityRepo I/O.
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun ensureIdentity(): Identity {
        identity?.let { return it }
        val id = Identity(crypto)
        val stored = identityRepo.load()
        if (stored != null) {
            id.loadFromPrivateKeys(
                stored.encPrivKey,
                stored.sigPrivKey,
                stored.ratchetPrivKey,
                stored.ratchetRing,
            )
            // Restore the rotation clock. Before this was persisted,
            // every cold start saw 0 → shouldRotateRatchet fired on the
            // first announce, and two restarts inside the 30-min window
            // discarded a ratchet peers were still encrypting to
            // (silent inbound drop; self-heals in seconds on TCP but
            // not over slow RF). SPEC §7.4.
            lastRatchetRotationMs = stored.lastRatchetRotationMs
            // HIGH-1 follow-up: if this load came from the legacy
            // plaintext columns (the repo returns them as-is when the
            // *Enc columns are null/empty), re-save through the repo
            // so the keys land in the vault-sealed columns and the
            // plaintext columns get cleared. Cheap (one row upsert)
            // and idempotent — once the row is migrated, subsequent
            // loads come from the encrypted columns and this re-save
            // becomes a no-op pass through the vault. Audit reference:
            // 2026-05-13 HIGH-1 follow-up.
            runCatching {
                identityRepo.save(stored)
            }.onFailure {
                _events.tryEmit(EngineEvent.Log(
                    "identity vault-seal migration failed: ${it::class.simpleName}: ${it.message}"
                ))
            }
        } else {
            id.generate()
            // The freshly-generated ratchet counts as a rotation —
            // start the 30-min clock now instead of leaving it at 0
            // (which would trigger a pointless immediate rotation on
            // the first announce).
            lastRatchetRotationMs = nowMs()
            identityRepo.save(StoredIdentity(
                encPrivKey = id.encPrivKey!!,
                sigPrivKey = id.sigPrivKey!!,
                ratchetPrivKey = id.ratchetPrivKey,
                ratchetRing = id.ratchetRing,
                lastRatchetRotationMs = lastRatchetRotationMs,
            ))
        }
        identity = id
        // One-time cleanup: hide any self-row left behind by a prior
        // session that ingested our own looped-back announce. The
        // ingest filter prevents this happening again going forward.
        runCatching {
            val selfHex = id.hash!!.toHex()
            val existing = destinationRepo.get(selfHex)
            if (existing != null && !existing.hidden) {
                destinationRepo.delete(selfHex)
                _events.tryEmit(EngineEvent.Log("hid stale self-row $selfHex"))
            }
        }
        return id
    }

    /** Compute our `lxmf.delivery` destination hash. */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    /** Our RNS **identity** hash (16 bytes) — the `K_SRC` an RRC hub
     *  stamps on our messages, and so the value reaction attribution is
     *  keyed on. Distinct from [ourDestHash]; see CLAUDE.md "Key bugs" §3. */
    suspend fun ourIdentityHash(): ByteArray = ensureIdentity().hash ?: ByteArray(0)

    @Throws(Exception::class)
    suspend fun ourDestHash(): ByteArray {
        val id = ensureIdentity()
        return computeDestinationHash(crypto, "lxmf.delivery", id.hash!!)
    }

    /** Build the JSON payload that another app's QR scanner consumes. */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun myIdentityCard(): IdentityCard.Payload {
        val id = ensureIdentity()
        val dest = ourDestHash()
        return IdentityCard.Payload(
            destHash = dest.toHex(),
            publicKey = id.publicKey.toHex(),
            ratchetPub = id.ratchetPubKey?.toHex(),
            displayName = displayNameProvider().ifBlank { "Reticulum Mobile" },
        )
    }

    /**
     * Apply an [IdentityCard] payload (manually pasted hex hash, scanned QR,
     * etc.) as a destination in the local store, marking it favorite by
     * default so it surfaces in the Messages tab. Re-uses any existing row
     * (preserving lastSeen / rssi / telemetry from prior announces).
     */
    // @Throws — hexBytesOrThrow raises IllegalArgumentException on
    // malformed cards; without the annotation a bad QR would SIGABRT
    // the app instead of surfacing as a Swift catch.
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun applyIdentityCard(card: IdentityCard.Payload): StoredDestination {
        val publicKey = card.publicKey.hexBytesOrThrow("publicKey", expectedLen = 64)
        val destBytes = card.destHash.hexBytesOrThrow("destHash", expectedLen = 16)
        val ratchet = card.ratchetPub?.hexBytesOrThrow("ratchetPub", expectedLen = 32)
        val identityHash = crypto.truncatedHash(publicKey, 16)

        // Service-type inference doubles as a SPEC §4.5 binding check:
        // inferServiceType recomputes SHA-256(name_hash || identity_hash)[:16]
        // for every known service and returns non-null only when one of
        // them equals destBytes. A null return therefore means the QR's
        // (destHash, publicKey) pair is mathematically inconsistent with
        // any known service — either a forged card (attacker claims a
        // victim's destHash but supplies their own pubkey, hoping the
        // app will overwrite the victim's verified row) or a card for a
        // service we don't know about. Both reject.
        val known = io.github.thatsfguy.reticulum.announce.inferServiceType(
            destHash = destBytes, publicKey = publicKey, crypto = crypto,
        ) ?: error(
            "QR rejected: destHash ${card.destHash} does not match " +
                "SHA-256(name_hash || identity_hash) for any known service — " +
                "the card's publicKey is not bound to its destHash (§4.5)"
        )
        val resolvedAppName = known.name
        val resolvedAppLabel = known.label

        val existing = destinationRepo.get(card.destHash)
        // SPEC §4.5 rule 4 — first-announcer-wins, mirrored from
        // handleAnnounce. A QR that re-binds an already-known destHash
        // to a different 64-byte publicKey can only be a collision
        // attempt or impersonation; refuse it here too so the QR-import
        // surface isn't a side door around the announce-path check.
        if (existing != null && existing.publicKey.size == 64 &&
            !existing.publicKey.contentEquals(publicKey)
        ) {
            error(
                "QR rejected: ${card.destHash} already known with a different " +
                    "public key (§4.5#4) — delete the existing contact first if " +
                    "this is a legitimate re-key"
            )
        }
        val merged = existing?.copy(
            identityHash = identityHash.toHex(),
            publicKey = publicKey,
            destHash = destBytes,
            ratchetPub = ratchet,
            displayName = card.displayName.ifBlank { existing.displayName },
            appName = resolvedAppName,
            appLabel = resolvedAppLabel,
            favorite = true,
            source = if (existing.source == "announce") existing.source else "qr",
        ) ?: StoredDestination(
            hash = card.destHash,
            identityHash = identityHash.toHex(),
            publicKey = publicKey,
            destHash = destBytes,
            nameHash = ByteArray(0),  // filled in when an announce arrives
            ratchetPub = ratchet,
            displayName = card.displayName.ifBlank { "(QR import)" },
            appName = resolvedAppName,
            appLabel = resolvedAppLabel,
            telemetry = null,
            lat = null,
            lon = null,
            appDataHex = "",
            lastSeen = nowMs(),
            rssi = null,
            favorite = true,
            source = "qr",
        )
        destinationRepo.upsertFromAnnounce(merged)

        // When the scan resolves to an RRC hub, also seed the
        // StoredRrcHub row so the destination appears in the Rooms tab
        // immediately — without this the user has to navigate to
        // Nodes, find the new entry, and tap a separate "promote to
        // Rooms" action. Idempotent: upsertHub merges with any
        // existing row keyed by destHash.
        if (resolvedAppName == "rrc.hub") {
            rrcRepo?.upsertHub(
                io.github.thatsfguy.reticulum.store.StoredRrcHub(
                    destHash = card.destHash,
                    displayName = merged.effectiveDisplayName.ifBlank { "RRC hub" },
                    nick = null,
                    lastConnectedAt = 0L,
                    addedAt = nowMs(),
                ),
            )
            _events.tryEmit(EngineEvent.Log("RRC hub from QR: ${card.destHash} — added to Rooms"))
        } else {
            _events.tryEmit(EngineEvent.Log("destination from QR: ${card.destHash} (type=$resolvedAppName)"))
        }
        return merged
    }

    /**
     * Add a destination from a manually-typed hash. We don't have the public
     * key yet, so the row is a stub: visible in Nodes but not messagable
     * until an announce arrives and fills in the missing fields.
     */
    // @Throws — require() raises IllegalArgumentException on bad hex
    // input. Manual-contact-add was the v1.0.22 iOS-crash precedent
    // (Swift bridge couldn't deliver the throw without the annotation;
    // see comment block on sendLxmfMessage further down).
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun addManualDestination(hashHex: String, label: String): StoredDestination {
        val normalized = hashHex.lowercase().filter { it != ':' && it != ' ' && it != '-' }
        require(normalized.length == 32 && normalized.all { it.isHexDigit() }) {
            "destination hash must be 32 hex chars (got ${normalized.length})"
        }
        val destBytes = normalized.hexBytesOrThrow("destHash", expectedLen = 16)
        val existing = destinationRepo.get(normalized)
        // The user-supplied label semantically belongs in userLabel, not
        // displayName: displayName is the announce-derived public name,
        // userLabel is the user's private nickname. Keeping these split
        // means a later announce can fill in displayName without
        // clobbering the user's intent. effectiveDisplayName prefers
        // userLabel anyway, so the UI renders the user's label as soon
        // as the row is created.
        val merged = existing?.copy(
            userLabel = label.takeIf { it.isNotBlank() } ?: existing.userLabel,
            favorite = true,
        ) ?: StoredDestination(
            hash = normalized,
            identityHash = "",
            publicKey = ByteArray(0),
            destHash = destBytes,
            nameHash = ByteArray(0),
            ratchetPub = null,
            displayName = "",  // empty until an announce arrives
            appName = null,
            appLabel = null,
            telemetry = null,
            lat = null,
            lon = null,
            appDataHex = "",
            lastSeen = nowMs(),
            rssi = null,
            favorite = true,
            source = "manual",
            userLabel = label.takeIf { it.isNotBlank() },
        )
        destinationRepo.upsertManualStub(merged)
        _events.tryEmit(EngineEvent.Log("manual destination: $normalized"))
        return merged
    }

    /**
     * Add a destination discovered by FOLLOWING A LINK, naming it with
     * [nameHint] — the link's own visible label ("Amber Pages") when the
     * caller has one, or `""` when it does not.
     *
     * Distinct from [addManualDestination] because of where the name
     * lands, and that distinction is the whole point:
     *
     * `addManualDestination` writes its label to `userLabel`, the
     * user's PRIVATE nickname, which `effectiveDisplayName` prefers over
     * everything. That is right for a name the user typed and wrong for
     * one we made up. Passing a provenance string like
     * "(via cross-node link)" through it pinned that string as the row's
     * name FOREVER: the node's announce arrived, `displayName` was
     * filled in correctly, and the UI kept showing our placeholder
     * because `userLabel` outranks it. Every node reached by tapping a
     * link read "(via cross-node link)" in the Nomad list for the rest
     * of the install's life. Reported 2026-09-02: "many pages are listed
     * as (via cross-node link) … how can we get the real page name".
     *
     * So this puts the hint in `displayName` — the announce-derived
     * slot — and never writes `userLabel` at all. The hint is
     * provisional by construction: `resolveDisplayName` prefers a name
     * extracted from an announce over the stored one, so the first real
     * announce replaces it, and a node that never announces a name keeps
     * the link label instead of reading "(unnamed)".
     *
     * The hint applies **only to a row this call creates**, which is the
     * case that matters — following a link to a node you have never seen
     * is what makes the row. On an existing row `upsertManualStub`
     * updates `favorite` / `hidden` / `userLabel` and nothing else, so
     * a name already there (announced, or from an earlier link) stands.
     */
    @Throws(Exception::class)
    suspend fun addLinkedDestination(hashHex: String, nameHint: String): StoredDestination {
        val normalized = hashHex.lowercase().filter { it != ':' && it != ' ' && it != '-' }
        require(normalized.length == 32 && normalized.all { it.isHexDigit() }) {
            "destination hash must be 32 hex chars (got ${normalized.length})"
        }
        val destBytes = normalized.hexBytesOrThrow("destHash", expectedLen = 16)
        // Same sanitizer the announce path uses, and for the same reason:
        // this string is authored by whoever wrote the page the link sits
        // on. Bounding the length was never enough — a label carrying
        // newlines or bidi overrides renders into the Nodes list, the
        // Nomad directory and a tab label (audit 2026-09-02 L1).
        val hint = sanitizeDisplayName(nameHint)?.take(MAX_LINK_NAME_HINT) ?: ""
        val stub = StoredDestination(
            hash = normalized,
            identityHash = "",
            publicKey = ByteArray(0),
            destHash = destBytes,
            nameHash = ByteArray(0),
            ratchetPub = null,
            displayName = hint,
            appName = null,
            appLabel = null,
            telemetry = null,
            lat = null,
            lon = null,
            appDataHex = "",
            lastSeen = nowMs(),
            rssi = null,
            // NOT favorited. Adding a destination by hand is an act of
            // intent worth pinning; passing through one on the way to a
            // page is not, and pinning those filled the user's lists
            // with nodes they had merely walked past.
            favorite = false,
            source = "manual",
            // Never a user label: that field outranks the announced
            // name, and this name is ours, not the user's.
            userLabel = null,
        )
        destinationRepo.upsertLinkedStub(stub)
        _events.tryEmit(EngineEvent.Log("linked destination: $normalized"))
        return destinationRepo.get(normalized) ?: stub
    }

    @Throws(Exception::class)
    suspend fun setFavorite(hashHex: String, favorite: Boolean) {
        // The Messages-tab Inbox can synthesize a stub for a sender we
        // received an LXMF from before the announce arrived (no row in
        // `destinations` yet). Plain UPDATE on a missing row is a
        // silent no-op, so favoriting from such a row would do nothing.
        // Insert a manual stub first so the favorite flag has a row to
        // attach to. Idempotent: existing rows are left untouched by
        // upsertManualStub.
        val normalized = hashHex.lowercase()
        if (favorite && destinationRepo.get(normalized) == null) {
            val destBytes = runCatching { normalized.hexBytesOrThrow("destHash", expectedLen = 16) }.getOrNull()
            if (destBytes != null) {
                destinationRepo.upsertManualStub(StoredDestination(
                    hash = normalized,
                    identityHash = "",
                    publicKey = ByteArray(0),
                    destHash = destBytes,
                    nameHash = ByteArray(0),
                    ratchetPub = null,
                    displayName = "",
                    appName = null,
                    appLabel = null,
                    telemetry = null,
                    lat = null,
                    lon = null,
                    appDataHex = "",
                    lastSeen = nowMs(),
                    rssi = null,
                    favorite = false,
                    source = "inbox",
                ))
            }
        }
        destinationRepo.setFavorite(normalized, favorite)
    }

    /** Set or clear a local nickname for a contact. Pass null/blank to
     *  clear. Local-only — never transmitted on the wire. Wins over
     *  the announce-derived display name in [StoredDestination.effectiveDisplayName]. */
    @Throws(Exception::class)
    suspend fun setUserLabel(hashHex: String, label: String?) {
        destinationRepo.setUserLabel(hashHex, label)
    }

    /**
     * Pack the current identity into a passphrase-encrypted archive
     * blob suitable for off-device backup. Format documented in
     * [io.github.thatsfguy.reticulum.crypto.IdentityArchive]. The user
     * supplies the passphrase; we never store it.
     *
     * Calls [ensureIdentity] first so a brand-new install can export
     * its freshly-generated identity without an explicit "create"
     * step.
     */
    // @Throws lets the require() / error() / crypto-layer throws cross
    // the Swift bridge as NSError instead of K/N's default
    // terminateWithUnhandledException → SIGABRT. Same fix as the
    // sendLxmfMessage path at 2342; the v1.0.69 tester crash on
    // importIdentity (`iosApp-2026-05-19-200924.ips` — wrong passphrase
    // / corrupt archive bubbling up from IdentityArchive.unpack's
    // require()) was this exact bridge gap, and exportIdentity has
    // the same shape so it gets the same treatment.
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun exportIdentity(passphrase: String): ByteArray {
        require(passphrase.isNotEmpty()) { "passphrase must be non-empty" }
        ensureIdentity()  // make sure there's something to export
        val stored = identityRepo.load()
            ?: error("identity not loaded after ensureIdentity — internal error")
        // Snapshot the current display name through the provider so a
        // restoration on a clean install carries the user's chosen label
        // without forcing them to re-type it. Provider returns the empty
        // string when the user never set one — IdentityArchive encodes
        // that as name_len=0 in v0x02 so the round-trip stays clean.
        val name = runCatching { displayNameProvider() }.getOrNull()
        return io.github.thatsfguy.reticulum.crypto.IdentityArchive.pack(
            identity = stored,
            passphrase = passphrase,
            crypto = crypto,
            displayName = name,
        )
    }

    /**
     * Export the current identity in the raw RNS `to_file()` format — the
     * 64-byte `X25519_priv(32) || Ed25519_priv(32)` blob (SPEC §1.3), so
     * it can be loaded by rnsd / Sideband / NomadNet (the other half of
     * issue #33). **Unencrypted by design** — this is the reference
     * format; callers MUST gate it behind a clear warning (the encrypted
     * `.rmid` via [exportIdentity] is the safe default). The ratchet is
     * intentionally omitted — it's rotating forward-secrecy state, not
     * part of the identity, and the RNS format carries none.
     */
    @Throws(IllegalStateException::class)
    suspend fun exportRnsIdentity(): ByteArray {
        val id = ensureIdentity()
        val enc = id.encPrivKey ?: error("identity has no X25519 private key")
        val sig = id.sigPrivKey ?: error("identity has no Ed25519 private key")
        check(enc.size == 32 && sig.size == 32) {
            "unexpected private-key size (enc=${enc.size}, sig=${sig.size})"
        }
        return enc + sig
    }

    /**
     * Unpack [archive] using [passphrase] and replace the device's
     * current identity with it. Existing destinations / messages are
     * left in place (they're per-contact-hash, not per-our-identity)
     * but every active link session is torn down — they were keyed to
     * the OLD identity's signing key, and reusing them would emit
     * LRPROOFs/proofs signed with the new key, which the peer can't
     * verify.
     *
     * Caller MUST have already confirmed user intent (this overwrites
     * the current identity unrecoverably unless the previous one was
     * also exported).
     *
     * Returns the imported [StoredIdentity] on success. On failure
     * (wrong passphrase, malformed archive, tampering) the engine's
     * state is unchanged and the caller gets the underlying exception
     * as `NSError` on the Swift side (see @Throws below).
     */
    // @Throws is load-bearing here, NOT just documentation. Without it,
    // K/N translates a wrong-passphrase / bad-archive failure (the
    // require() / HMAC-mismatch path in IdentityArchive.unpack) into
    // terminateWithUnhandledException → abort() instead of delivering
    // the failure to the Swift `try await`. Tester crash on v1.0.69
    // `iosApp-2026-05-19-200924.ips` is this exact path — the SIGABRT
    // backtrace ends in `closure #1 in ReticulumStore.importIdentityArchive`
    // with `Kotlin_ObjCExport_resumeContinuationFailure` immediately
    // above. With @Throws the Swift catch block surfaces a user-
    // facing error instead.
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun importIdentity(
        archive: ByteArray,
        passphrase: String,
    ): io.github.thatsfguy.reticulum.crypto.IdentityArchivePayload {
        require(passphrase.isNotEmpty()) { "passphrase must be non-empty" }
        val payload = io.github.thatsfguy.reticulum.crypto.IdentityArchive
            .unpack(archive, passphrase, crypto)
            .getOrThrow()
        applyReplacementIdentity(payload.identity, payload.displayName)
        return payload
    }

    /**
     * Import a raw RNS-format identity: the 64-byte private blob
     * `X25519_priv(32) || Ed25519_priv(32)` that upstream RNS's
     * `Identity.to_file()` writes (SPEC §1.3 — plaintext, no header /
     * version / encryption). Lets users bring an identity from rnsd /
     * Sideband / NomadNet into the app (issue #33). A fresh ratchet is
     * generated — the RNS blob carries none (it's rotating forward-
     * secrecy state, not part of the identity). Replaces the current
     * identity with the same teardown + re-announce as [importIdentity].
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun importRnsIdentity(privateKeyBlob: ByteArray) {
        require(privateKeyBlob.size == 64) {
            "RNS identity must be exactly 64 bytes (got ${privateKeyBlob.size})"
        }
        val encPriv = privateKeyBlob.copyOfRange(0, 32)
        val sigPriv = privateKeyBlob.copyOfRange(32, 64)
        // Derive the public keys + hash first: validates the key material
        // and guarantees we never half-overwrite the current identity with
        // an unusable blob.
        Identity(crypto).loadFromPrivateKeys(encPriv, sigPriv)
        applyReplacementIdentity(
            StoredIdentity(
                encPrivKey = encPriv,
                sigPrivKey = sigPriv,
                ratchetPrivKey = crypto.generateX25519PrivateKey(),
                // Fresh ratchet = a rotation just happened; start the
                // 30-min clock so the first post-import announce doesn't
                // immediately rotate it again.
                lastRatchetRotationMs = nowMs(),
            ),
        )
    }

    /**
     * Persist [stored] as the new local identity and reset everything
     * tied to the old one. Shared by the encrypted (.rmid) and raw-RNS
     * import paths.
     */
    private suspend fun applyReplacementIdentity(
        stored: StoredIdentity,
        displayNameForLog: String? = null,
    ) {
        identityRepo.save(stored)
        identity = null  // force reload from disk on next ensureIdentity()

        // Tear down any in-flight link sessions — they were established
        // under the OLD identity. Future packets on those links would
        // be signed with the new key and the peer would reject them.
        val rrcDropped = sessionsLock.withLock {
            // §6.7 — dispose each session so its KEEPALIVE loop
            // cancels deterministically; the parent scope's cancellation
            // is asynchronous and we don't want bogus pings going out on
            // a link whose keys we're about to discard.
            activeSessions.values.forEach { it.dispose() }
            activeSessions.clear()
            nomadLinks.clear()
            lxmfLinks.clear()
            val rrc = rrcSessions.values.toList()
            rrcSessions.clear()
            linkKinds.clear()
            rrc
        }
        // Clearing the map is not telling anyone. The Rooms UI rebuilds
        // its per-hub state from the RRC event stream alone, so a bare
        // clear leaves every hub reading "connected" over a session that
        // no longer exists — the same phantom the transport-detach path
        // produced. Close each one so it emits CLOSED.
        rrcDropped.forEach { active ->
            onRrcEvent(
                active.hubDestHash,
                RrcEvent.HubError(null, "connection lost: identity reset"),
            )
            runCatching { active.rrcSession.close() }
        }

        // Re-derive our destination hash and re-announce the new identity
        // immediately on every attached fabric (don't wait up to an hour
        // for the per-kind timers). Clearing the per-kind timestamps also
        // makes any later-attaching kind announce on its first tick.
        lastAnnounceByKind.clear()
        runCatching { sendAnnounce() }.onFailure {
            _events.tryEmit(EngineEvent.Log("re-announce after import failed: ${it.message}"))
        }
        val nameSuffix = displayNameForLog?.takeIf { it.isNotEmpty() }
            ?.let { " (display name: $it)" } ?: ""
        _events.tryEmit(EngineEvent.Log("identity imported — re-announce will fire$nameSuffix"))
    }

    /**
     * Delete a destination and every message associated with it. Used
     * by the Messages tab's "Delete conversation" action. Idempotent —
     * fine to call when one or the other is already gone. Does NOT
     * affect the local identity, transports, or other destinations.
     *
     * If a future announce from the same destHash arrives, it will be
     * re-added (just without prior message history).
     */
    @Throws(Exception::class)
    suspend fun deleteDestinationAndMessages(hashHex: String) {
        // Snapshot the rows first so their attachment-store files can
        // be cleaned up after the rows go (docs/ATTACHMENT-STORE.md
        // §3.7) — a row delete alone would orphan the off-row files.
        val doomed = runCatching { messageRepo.getForContact(hashHex) }.getOrDefault(emptyList())
        doomed.forEach { cancelSend(it.id) }
        runCatching { messageRepo.deleteForContact(hashHex) }
            .onFailure { _events.tryEmit(EngineEvent.Log("delete messages failed: ${it.message}")) }
        deleteAttachmentsFor(doomed)
        runCatching { destinationRepo.delete(hashHex) }
            .onFailure { _events.tryEmit(EngineEvent.Log("delete destination failed: ${it.message}")) }
        _events.tryEmit(EngineEvent.Log("deleted destination + messages: $hashHex"))
    }

    /** Clear conversation history for a destination but keep the
     *  destination row (favorite, public key, last-seen). The user can
     *  trigger this from inside a conversation when they want to wipe
     *  history without losing the contact. */
    @Throws(Exception::class)
    suspend fun deleteMessagesForDestination(hashHex: String) {
        val doomed = runCatching { messageRepo.getForContact(hashHex) }.getOrDefault(emptyList())
        doomed.forEach { cancelSend(it.id) }
        runCatching { messageRepo.deleteForContact(hashHex) }
            .onFailure { _events.tryEmit(EngineEvent.Log("clear messages failed: ${it.message}")) }
        deleteAttachmentsFor(doomed)
        _events.tryEmit(EngineEvent.Log("cleared messages for: $hashHex"))
    }

    /**
     * Delete one message. Local only: nothing is sent to the peer, and a
     * message already on the air cannot be recalled. If the message is
     * still being sent, the send is cancelled first, so it stops using
     * the connection and stops holding back later messages (the
     * slow-path gates).
     */
    @Throws(Exception::class)
    suspend fun deleteMessage(id: Long) {
        val row = runCatching { messageRepo.getById(id) }.getOrNull()
        if (cancelSend(id)) _events.tryEmit(EngineEvent.Log("msg #$id: deleted while sending — send cancelled"))
        messageRepo.deleteById(id)
        row?.let { deleteAttachmentsFor(listOf(it)) }
        sendStatus(id, null)
    }

    /** Sends in progress, by message row id, so deleting a message can
     *  stop its send. See [cancellableSend]. */
    private val sendJobs = mutableMapOf<Long, Job>()
    private val sendJobsLock = Mutex()

    /** Cancel the send of message [msgId], if one is running. */
    private suspend fun cancelSend(msgId: Long): Boolean {
        val job = sendJobsLock.withLock { sendJobs.remove(msgId) } ?: return false
        job.cancel()
        return true
    }

    private suspend fun registerSend(msgId: Long, job: Job) =
        sendJobsLock.withLock { sendJobs[msgId] = job }

    private suspend fun unregisterSend(msgId: Long, job: Job) = withContext(NonCancellable) {
        sendJobsLock.withLock { if (sendJobs[msgId] === job) sendJobs.remove(msgId) }
    }

    /**
     * Run [block], the send of message [msgId], so that [cancelSend] can
     * stop it without cancelling the caller. Returns normally when the
     * send was cancelled that way; a cancelled caller still cancels.
     */
    private suspend fun cancellableSend(msgId: Long, block: suspend () -> Unit) = coroutineScope {
        // LAZY, so the job is registered before it can run.
        val job = async(start = CoroutineStart.LAZY) { block() }
        registerSend(msgId, job)
        try {
            job.await()
        } catch (e: CancellationException) {
            // The caller's own cancellation goes on up; ours ends here.
            currentCoroutineContext().ensureActive()
        } finally {
            job.cancel()
            unregisterSend(msgId, job)
        }
    }

    /** Public hook for transport-layer code to emit lines into the
     *  diagnostics log alongside engine-originated entries. */
    fun logExternal(line: String) {
        _events.tryEmit(EngineEvent.Log(line))
    }

    /**
     * Issue a Reticulum path request for [targetDestHash]. Mirrors
     * `RNS.Transport.request_path()` from Python RNS. Other peers on the
     * mesh that know the path respond by re-announcing the destination,
     * which refreshes our local transport node's routing table so a
     * subsequent LINKREQUEST has a definite forward path AND a return
     * path for the LRPROOF.
     *
     * Wire format (SPEC §7.1, RNS 1.6.2 Transport.request_path):
     *   - Packet: HEADER_1, DATA, PLAIN destination, BROADCAST transport, ctx=NONE
     *   - destHash: SHA-256(SHA-256("rnstransport.path.request")[:10])[:16]
     *   - payload:  the 64-byte stamped form, see [buildStampedPathRequest].
     *     RNS 1.6.2 drops the old 32-byte `dest || tag` form we used to send.
     */
    suspend fun requestPath(targetDestHash: ByteArray) {
        require(targetDestHash.size == 16) { "targetDestHash must be 16 bytes" }
        if (!hasAnyTransport()) return
        val pathReqDest = computeDestinationHash(crypto, "rnstransport.path.request", ByteArray(0))
        // ~2^15.8 hashes, well under a second. Upstream gives up after
        // PR_STAMP_TIMEOUT = 15 s and sends nothing; so do we.
        val payload = withContext(computeDispatcher) {
            withTimeoutOrNull(PR_STAMP_TIMEOUT_MS) {
                buildStampedPathRequest(targetDestHash, pathRequestTransportId, crypto, dispatcher = computeDispatcher)
            }
        } ?: run {
            _events.tryEmit(EngineEvent.Log("path? ${targetDestHash.toHex()} cancelled: stamp timed out"))
            return
        }
        val packet = buildPacket(
            headerType = HEADER_1,
            transportType = TRANSPORT_BROADCAST,
            destType = io.github.thatsfguy.reticulum.protocol.DEST_PLAIN,
            packetType = PACKET_DATA,
            destHash = pathReqDest,
            context = CTX_NONE,
            payload = payload,
        )
        // Path requests fan out on every attached transport — each fabric
        // has its own transit table to refresh.
        broadcast(packet)
        _events.tryEmit(EngineEvent.Log("path? ${targetDestHash.toHex()}"))
    }

    /**
     * The stored destination for [destinationHash], waiting for its
     * public key if we so far only know it from a link. See
     * [awaitWithPathRequests].
     */
    private suspend fun awaitDestinationWithKey(destinationHash: String): StoredDestination {
        val stub = destinationRepo.get(destinationHash) ?: error("Unknown destination $destinationHash")
        if (stub.publicKey.size == 64) return stub
        if (!hasAnyTransport()) error("No transport attached — connect on the Settings tab first")
        return awaitWithPathRequests(
            load = { destinationRepo.get(destinationHash)?.takeIf { it.publicKey.size == 64 } },
            requestPath = { requestPath(stub.destHash) },
            delayMs = { ms -> delay(ms) },
            onPathFailure = { _events.tryEmit(EngineEvent.Log("path? failed: ${it.message}")) },
        ) ?: error(
            "No reply from this node within ${KEY_WAIT_TIMEOUT_MS / 1000}s. " +
                "It may be offline, or the network may not have a path to it yet."
        )
    }

    /** Remove an outbound Nomad link that failed or went stale. Must
     *  finish even if the fetch that owned it was cancelled. */
    private suspend fun forgetNomadLink(destinationHash: String, linkIdHex: String) {
        withContext(NonCancellable) {
            sessionsLock.withLock {
                activeSessions.remove(linkIdHex)?.dispose()
                if (nomadLinks[destinationHash]?.linkIdHex == linkIdHex) {
                    nomadLinks.remove(destinationHash)
                }
            }
            linkKinds.remove(linkIdHex)
        }
    }

    /**
     * Ask for a fresh path to [dest], wait for the reply, and return the
     * record as it now stands. The wait ends as soon as any announce for
     * [dest] arrives, or after [pathReplyWaitMsFor] if none does.
     *
     * Must run BEFORE the LINKREQUEST is built. Upstream fills in the
     * §2.3 next hop from its path table at send time; building the
     * packet first froze whatever route we had stored, so a route left
     * over from another hub sent the request nowhere even though the
     * reply with the right route had just arrived. Only a Reload
     * recovered it. (We deliberately do NOT announce here — see the
     * throttle on sendAnnounceIfDue. Per-link announce bursts are what
     * trip rnsd's default-on ingress control and silently park our
     * destination on remote transports.)
     */
    private suspend fun refreshRouteBeforeLink(
        dest: StoredDestination,
        mode: PathRefresh = PathRefresh.NOMAD,
    ): StoredDestination {
        val send: Boolean
        val waitMs: Long
        when (mode) {
            PathRefresh.NOMAD -> {
                send = true
                waitMs = pathReplyWaitMsFor(anyRfAttached())
            }
            PathRefresh.LXMF -> {
                if (!claimLxmfPathRequest(dest.hash)) {
                    _events.tryEmit(EngineEvent.Log(
                        "path? ${dest.hash.take(16)}… not repeated within ${lxmfPathDebounceS().toLong()} s (LXMF debounce, §7.1)"
                    ))
                    return destinationRepo.get(dest.hash)?.takeIf { it.publicKey.size == 64 } ?: dest
                }
                send = true
                waitMs = lxmfPathWaitMs()
            }
            PathRefresh.REDISCOVER -> {
                // Upstream: unless a request is already pending, drop the
                // path and ask again, bypassing the debounce but recording
                // the time. Either way, wait for the path.
                send = !lxmfPathRequestPending(dest.hash)
                if (send) {
                    recordLxmfPathRequest(dest.hash)
                    dropPath(dest.hash)
                }
                waitMs = lxmfPathWaitMs()
            }
        }
        withTimeoutOrNull(waitMs) {
            announceHeard
                // Sent from onSubscription so a fast reply can't land
                // before we are listening for it.
                .onSubscription {
                    if (send) runCatching { requestPath(dest.destHash) }
                        .onFailure { _events.tryEmit(EngineEvent.Log("path? failed: ${it.message}")) }
                }
                .filter { it == dest.hash }
                .first()
        }
        return destinationRepo.get(dest.hash)?.takeIf { it.publicKey.size == 64 } ?: dest
    }

    /** How [refreshRouteBeforeLink] asks for a path. */
    private enum class PathRefresh {
        /** Nomad / propagation fetches: always ask, wait for the reply. */
        NOMAD,
        /** LXMF sends: LXMRouter.request_path's per-destination debounce. */
        LXMF,
        /** LXMF opportunistic rediscovery: drop the path and ask again. */
        REDISCOVER,
    }

    // ---- LXMF retry timing (SPEC §7.1, flows/lxmf-outbound-retry.md) ----

    /** On-air bitrate of a transport kind, as upstream's interface for
     *  the same medium reports it. */
    private fun bitrateOf(kind: TransportKind): Double = when (kind) {
        TransportKind.Tcp -> LxmfRetrySchedule.TCP_BITRATE
        TransportKind.KissTcp -> LxmfRetrySchedule.KISS_BITRATE
        TransportKind.Ble, TransportKind.BtClassic, TransportKind.Usb -> LxmfRetrySchedule.loraBitrate(
            radioConfigProvider() ?: io.github.thatsfguy.reticulum.platform.RadioConfig()
        )
    }

    /** `Transport.lowest_interface_bitrate` over what is attached now. */
    private fun lowestBitrate(): Double? =
        transports.keys.map { bitrateOf(it) }.filter { it > 0 }.minOrNull()

    /** `LXMRouter.destination_round_trip`: from the next-hop transport
     *  when we know which one reaches [destHashHex], else the medium
     *  path timeout (no path). */
    private fun roundTripFor(destHashHex: String): Double {
        val kind = destAffinity[destHashHex]?.kind?.takeIf { transports[it] != null }
            ?: return LxmfRetrySchedule.mediumPathTimeoutS(lowestBitrate())
        return LxmfRetrySchedule.roundTripS(bitrateOf(kind))
    }

    /**
     * The slow route a send to [destHashHex] would take, or null when it
     * would go over a fast interface (TCP) or no interface is attached.
     * Drives [SendTimeEstimate]: the image-tier chooser and the slow-file
     * warning.
     *
     * The interface is the one the destination's announces arrive on
     * ([destAffinity]); with no affinity it is the slowest attached one,
     * as upstream's `medium_path_timeout` assumes. Hops are the
     * affinity's hop count (else [storedHops], the destination row's
     * announce hops, which may have come over another interface), or
     * [meshHops] (ALN mesh hops the UI last saw from this peer) when
     * that is larger, and never below 1. Hops past the first are assumed to run
     * at our radio's bitrate: on a single-frequency mesh they do.
     *
     * Called from the UI thread: reads the engine's maps without the
     * engine's lock, which at worst returns a slightly stale answer.
     */
    fun sendPipe(destHashHex: String, storedHops: Int = 0, meshHops: Int? = null): SendPipe? = runCatching {
        if (transports.isEmpty()) return@runCatching null
        val affinity = destAffinity[destHashHex]?.takeIf { transports[it.kind] != null }
        val bitrate = affinity?.let { bitrateOf(it.kind) } ?: lowestBitrate() ?: return@runCatching null
        if (bitrate >= SendTimeEstimate.FAST_BITRATE) return@runCatching null
        val hops = maxOf(1, affinity?.hops ?: storedHops, meshHops ?: 0)
        SendPipe(bitrate, hops)
    }.getOrNull()

    private fun lxmfPathDebounceS(): Double = LxmfRetrySchedule.pathRequestDebounceS(lowestBitrate())

    /** `LXMRouter.path_request_wait` plus jitter, in ms. */
    private fun lxmfPathWaitMs(): Long =
        (LxmfRetrySchedule.pathWaitS(LxmfRetrySchedule.mediumPathTimeoutS(lowestBitrate()), jitterUnit()) * 1000).toLong()

    private fun lxmfDeliveryWaitMs(roundTrip: Double): Long =
        (LxmfRetrySchedule.deliveryWaitS(roundTrip, jitterUnit()) * 1000).toLong()

    /** When LXMF last asked for each destination's path. */
    private val lxmfPathRequestTimes = mutableMapOf<String, Long>()
    private val lxmfPathRequestLock = Mutex()

    /** `LXMRouter.request_path`'s gate: true (and recorded) unless a
     *  request for [destHashHex] went out inside the debounce window. */
    private suspend fun claimLxmfPathRequest(destHashHex: String): Boolean = lxmfPathRequestLock.withLock {
        val now = nowMs()
        val windowMs = (lxmfPathDebounceS() * 1000).toLong()
        val last = lxmfPathRequestTimes[destHashHex]
        if (last != null && now - last < windowMs) return@withLock false
        lxmfPathRequestTimes.entries.removeAll { now - it.value >= windowMs }
        lxmfPathRequestTimes[destHashHex] = now
        true
    }

    private suspend fun recordLxmfPathRequest(destHashHex: String) =
        lxmfPathRequestLock.withLock { lxmfPathRequestTimes[destHashHex] = nowMs() }

    /** `LXMRouter.path_request_pending`: asked within `path_request_wait`. */
    private suspend fun lxmfPathRequestPending(destHashHex: String): Boolean = lxmfPathRequestLock.withLock {
        val last = lxmfPathRequestTimes[destHashHex] ?: return@withLock false
        nowMs() - last < (LxmfRetrySchedule.pathWaitS(LxmfRetrySchedule.mediumPathTimeoutS(lowestBitrate()), 0.0) * 1000).toLong()
    }

    /**
     * Our `Reticulum.drop_path`: forget what pins the current route so
     * the path reply is adopted even if it repeats an announce we already
     * saw (replay dedup) or has more hops (sticky shortest path). Same
     * trade as [forgetRoutesLearnedBeforeHubMove], scoped to one
     * destination and only on a rediscovery we chose to make.
     */
    private suspend fun dropPath(destHashHex: String) = inboundMutex.withLock {
        bestPathSeenMs.remove(destHashHex)
        seenAnnounceHashes.removeAll { it.startsWith("$destHashHex:") }
    }

    /**
     * `LXMRouter.slow_path_held` (flows/lxmf-outbound-retry.md "Slow
     * paths"), round trip > 10 s. Two rules, two locks:
     *
     * - [slowPathGate]: one message *in flight* at a time across all
     *   slow destinations. Upstream counts a DIRECT message as in flight
     *   only while SENDING over an established link, so the gate is held
     *   around that transmission ([SlowPathTicket.inFlight]) and nowhere
     *   else: not while a link to an unreachable peer fails to come up,
     *   and not during the waits between attempts. Holding it for the
     *   whole send let one unreachable contact stall every other
     *   message for its entire retry schedule.
     * - [slowDestGates]: an earlier unfinished message to the same
     *   destination holds a later one, so a destination's messages keep
     *   their order. Held for the whole send.
     *
     * Both are fair, so held messages go out in submission order. Held
     * messages spend no attempts.
     */
    private val slowPathGate = Mutex()
    private val slowDestGates = mutableMapOf<String, Mutex>()
    private val slowDestGatesLock = Mutex()

    private suspend fun slowDestGate(destHashHex: String): Mutex =
        slowDestGatesLock.withLock { slowDestGates.getOrPut(destHashHex) { Mutex() } }

    /** A held per-destination slow-path slot. Released once: by
     *  [sendExistingMessage] when the send concludes inline, or by the
     *  opportunistic retry loop it was handed to. */
    private inner class SlowPathTicket(private val destGate: Mutex) {
        var handedOff = false
        private var released = false
        fun release() {
            if (!released) { released = true; destGate.unlock() }
        }

        /** Run [block] — a transmission on an established link — as the
         *  one slow-path message in flight. */
        suspend fun <T> inFlight(block: suspend () -> T): T = slowPathGate.withLock { block() }
    }

    /**
     * Open a Reticulum Link to [destinationHash] and fetch a NomadNet page
     * via REQUEST/RESPONSE.
     *
     * Limitation: only single-packet pages work right now. Pages whose
     * encrypted plaintext exceeds the link MTU (~383 bytes after Token
     * overhead) need Reticulum Resource fragmentation, which is on the
     * follow-up list. Errors surface in the returned [Result].
     */
    suspend fun fetchNomadPage(
        destinationHash: String,
        path: String = "/page/index.mu",
        proofTimeoutMs: Long? = null,
        responseTimeoutMs: Long? = null,
        /** Optional request data sent as the third element of the
         *  envelope `[time, path_hash, data]`. For NomadNet form posts
         *  this is the dict `{ "field_<name>": "<value>", ... }`
         *  upstream Node.py:109-111 expects. `null` = simple GET (msgpack
         *  nil). The engine msgpack-encodes the whole envelope once;
         *  callers must NOT pre-encode `data` themselves. */
        data: Any? = null,
        /** v0.1.64: when true, send a CTX_LINKIDENTIFY packet
         *  (`LINKIDENTIFY = 0xFB`) right after LRPROOF lands, BEFORE
         *  the REQUEST. Required for ALLOW_LIST pages — server-side
         *  Node.py:152-154 keys auth on `remote_identity.hash`, which
         *  is None unless the client identifies. Default off because
         *  identifying on every link reveals the user's long-term
         *  identity hash to the page operator (see SPEC.md §11.6.6
         *  privacy note). UI surfaces this as an opt-in toggle. */
        identify: Boolean = false,
    ): Result<String> = runCatching {
        var dest = awaitDestinationWithKey(destinationHash)
        if (!hasAnyTransport()) error("No transport attached — connect on the Settings tab first")
        // Adaptive timeout: scale with hop count. The flat 45 s used
        // pre-v0.1.47 timed out cleanly for 4-hop ALAYA and 6-hop
        // Cryptid_Node 2026-05-03 even when the path was known. Caller
        // can still pass an explicit override for tests / power users.
        var proofTimeout = proofTimeoutMs ?: proofTimeoutForHops(dest.hopCount)
        var responseTimeout = responseTimeoutMs ?: proofTimeoutForHops(dest.hopCount)

        // v0.1.66: try to reuse an existing ACTIVE link for this dest.
        // Saves LRPROOF round-trip on intra-node nav (index → about →
        // help). Mirrors Browser.py:1167-1213 — reuse if dest matches
        // and link is still ACTIVE; identify state must also match
        // because Browser fires identify once at link-up.
        // Wall-clock staleness first (§6.7.2): the keepalive loop can
        // lag after the phone sleeps (issue #69).
        sessionsLock.withLock { nomadLinks[destinationHash] }?.session?.closeIfStale()
        val reused = sessionsLock.withLock {
            nomadLinks[destinationHash]?.takeIf {
                it.session.link.state == io.github.thatsfguy.reticulum.link.LinkState.ACTIVE &&
                    it.identified == identify
            }
        }
        if (reused != null) {
            _events.tryEmit(EngineEvent.Log("[${reused.linkIdHex}] reusing active link for $destinationHash$path"))
            val pathHash = crypto.sha256(path.encodeToByteArray()).copyOfRange(0, 16)
            val responseBytes = reused.session.request(pathHash, data, responseTimeout)
            if (responseBytes != null) {
                _events.tryEmit(EngineEvent.Log("page received (reused link): ${responseBytes.size} bytes"))
                return@runCatching cachePageAndReturn(
                    decoded = responseBytes.decodeToString(),
                    destinationHash = destinationHash,
                    path = path,
                    sizeBytes = responseBytes.size,
                    isPost = data != null,
                )
            }
            // Reused link's request timed out — fall through to fresh
            // establishment. Drop the cached session first.
            sessionsLock.withLock { nomadLinks.remove(destinationHash) }
            _events.tryEmit(EngineEvent.Log("reused link timed out — reconnecting"))
        }

        dest = refreshRouteBeforeLink(dest)
        proofTimeout = proofTimeoutMs ?: proofTimeoutForHops(dest.hopCount)
        responseTimeout = responseTimeoutMs ?: proofTimeoutForHops(dest.hopCount)

        val targetSigPub = dest.publicKey.copyOfRange(32, 64)
        val (link, requestData) = Link.createInitiator(
            peerLongTermSigPub = targetSigPub,
            peerDestHash = dest.destHash,
            crypto = crypto,
            nowMs = nowMs(),
            linkCost = linkCostFor(dest),
            dispatcher = computeDispatcher,
        )
        // §2.3 LINKREQ conversion: same rule as DATA. Upstream RNS Transport
        // silently drops a HEADER_1 LINKREQ addressed to a destination that
        // isn't locally attached — without a transport_id the transport node
        // has nothing to forward against and the LINKREQ never reaches the
        // responder. Reproduced 2026-05-03 against tools/test_nomadnet_node.py
        // via local transport node — LRPROOF never came back.
        val useHeader2Lr = dest.hopCount > 1 && nextHopFor(dest) != null
        val linkReqPacket = buildPacket(
            headerType = if (useHeader2Lr) HEADER_2 else HEADER_1,
            transportType = if (useHeader2Lr) TRANSPORT_TRANSPORT else TRANSPORT_BROADCAST,
            destType = DEST_SINGLE,
            packetType = PACKET_LINKREQ,
            destHash = dest.destHash,
            transportId = if (useHeader2Lr) nextHopFor(dest) else null,
            payload = requestData,
        )
        // The link_id is computed from the LINKREQUEST as it was packed,
        // so we have to parse our own outbound packet to derive it.
        val parsed = parsePacket(linkReqPacket) ?: error("self-parse failed")
        link.setLinkIdFromPacket(parsed)

        val linkIdHex = link.linkId!!.toHex()
        val session = LinkSession(
            link = link,
            crypto = crypto,
            sender = { pkt -> sendForLink(linkIdHex, pkt) },
            nowMs = nowMs,
            logger = { line -> _events.tryEmit(EngineEvent.Log("[$linkIdHex] $line")) },
            onClosed = { scope.launch { forgetNomadLink(destinationHash, linkIdHex) } },
        )
        if (useHeader2Lr) {
            _events.tryEmit(EngineEvent.Log(
                "[$linkIdHex] LINKREQ → using HEADER_2 (hops=${dest.hopCount}, transport_id=${nextHopFor(dest)?.toHex()})"
            ))
        }
        sessionsLock.withLock { activeSessions[linkIdHex] = session }
        var keptForReuse = false
        try {
            // Route LINKREQUEST via affinity (transport that last heard
            // this destination's announce) — falls back to broadcast
            // for first-contact / unknown affinity. Pre-affinity
            // version always broadcast on every attached transport,
            // which amplified into the wider mesh on TCP+BLE setups
            // and slowed direct LoRa peers down.
            sendToDestination(destinationHash, linkReqPacket)
            _events.tryEmit(EngineEvent.Log("link → $destinationHash (link_id=$linkIdHex)"))

            // Snapshot transport-set size at fetch start so we can detect
            // a mid-fetch disconnect on timeout — diagnostic for "no
            // LRPROOF" failures.
            val transportsAtStart = transports.size

            when (val proof = session.awaitProof(proofTimeout)) {
                is LinkSession.ProofResult.Validated -> {
                    _events.tryEmit(EngineEvent.Log("link active, requesting $path"))
                    session.startKeepalive(scope)
                }
                is LinkSession.ProofResult.Invalid -> {
                    error("LRPROOF rejected: ${proof.reason}. ${session.diagnosticSummary()}")
                }
                LinkSession.ProofResult.Timeout -> {
                    val diag = classifyLinkFailure(dest.hopCount, dest.lastSeen, nowMs())
                    val rxDetail = session.diagnosticSummary().ifEmpty { "no inbound packets on link_id during wait" }
                    val transportNote = if (transports.isEmpty() && transportsAtStart > 0) {
                        " All transports disconnected during the wait."
                    } else if (transports.size != transportsAtStart) {
                        " Transport set changed mid-fetch (was $transportsAtStart, now ${transports.size})."
                    } else ""
                    error("No LRPROOF received within ${proofTimeout / 1000}s. $diag$transportNote\n  $rxDetail")
                }
            }

            // v0.1.64: optional LINKIDENTIFY before the REQUEST. Required
            // for ALLOW_LIST pages (server-side Node.py:152-154 reads
            // `remote_identity.hash` for the auth check). UI surfaces this
            // as an opt-in toggle so the user's long-term identity hash
            // isn't pinned to every public node they browse.
            if (identify) {
                val ourIdentity = ensureIdentity()
                val identifyCipher = link.buildIdentifyPayload(ourIdentity)
                val identifyPacket = buildPacket(
                    destType = io.github.thatsfguy.reticulum.protocol.DEST_LINK,
                    packetType = PACKET_DATA,
                    destHash = link.linkId!!,
                    context = io.github.thatsfguy.reticulum.protocol.CTX_LINKIDENTIFY,
                    payload = identifyCipher,
                )
                sendForLink(linkIdHex, identifyPacket)
                _events.tryEmit(EngineEvent.Log("[$linkIdHex] → LINKIDENTIFY (auth)"))
            }

            // Spec §11.1: request_path_hash is the 16-byte truncation of
            // SHA-256(path). Upstream Destination.register_request_handler
            // keys its handler dict on this 16-byte form, so a 32-byte
            // hash never matches a registered handler.
            val pathHash = crypto.sha256(path.encodeToByteArray()).copyOfRange(0, 16)
            val responseBytes = session.request(pathHash, data, responseTimeout) ?: run {
                // Link came up (we got the LRPROOF) but no body arrived.
                // The session diagnostic now distinguishes the cases:
                //  - silence after LRPROOF → server didn't run the handler
                //  - RESOURCE_ADV but partial RESOURCE → mid-stream drop
                //  - RESOURCE_ADV + complete but no PRF emit → handshake glitch
                val rxDetail = session.diagnosticSummary().ifEmpty { "no further packets after LRPROOF" }
                val pinnedKind = linkKinds[linkIdHex]
                val transportNote = if (pinnedKind != null && transports[pinnedKind] == null)
                    " Pinned transport ($pinnedKind) disconnected during fetch." else ""
                error("No RESPONSE within ${responseTimeout / 1000}s — link came up but no body.${transportNote}\n  $rxDetail")
            }

            _events.tryEmit(EngineEvent.Log("page received: ${responseBytes.size} bytes"))
            // v0.1.66: cache the just-established session in nomadLinks
            // so the next fetch to this destHash can reuse it. Keep it
            // in activeSessions too (the engine pump dispatches inbound
            // packets through that map).
            sessionsLock.withLock {
                nomadLinks[destinationHash] = NomadLink(session, identified = identify, linkIdHex = linkIdHex)
            }
            keptForReuse = true
            return@runCatching cachePageAndReturn(
                decoded = responseBytes.decodeToString(),
                destinationHash = destinationHash,
                path = path,
                sizeBytes = responseBytes.size,
                isPost = data != null,
            )
        } finally {
            // v0.1.66: a session cached in nomadLinks stays in
            // activeSessions, because it still receives inbound packets
            // through the engine pump. One that failed is never reused,
            // so nothing else would ever remove it.
            if (!keptForReuse) forgetNomadLink(destinationHash, linkIdHex)
        }
    }

    /**
     * Result of a successful `/file/` download from a NomadNet node.
     * `filename` comes from the server-supplied `metadata["name"]`
     * (Node.py:128-141 returns `os.path.basename(fdest)` UTF-8 encoded
     * as bytes); falls back to the trailing component of the request
     * `path` when the server didn't supply one. `bytes` is the raw
     * file content with the §10.2 step 1 metadata prefix already
     * stripped by [Resource.assemble].
     */
    data class DownloadedFile(
        val filename: String,
        val bytes: ByteArray,
    )

    /**
     * Fetch a `/file/<path>` resource from a NomadNet node. Mirrors
     * [fetchNomadPage]'s link establish + REQUEST + RESPONSE plumbing,
     * but the response is the raw file body (binary) with the filename
     * lifted from the §10.2 step 1 metadata prefix.
     *
     * Spec references:
     *   - SPEC §10.2 step 1 — metadata prefix wire format
     *   - SPEC §10.4 — ADV `has_metadata` flag (bit 5 of `f`)
     *   - Upstream `markqvist/NomadNet/nomadnet/Node.py:128-141`:
     *     ```
     *     return [open(fdest, "rb"), {"name": os.path.basename(fdest).encode("utf-8")}]
     *     ```
     *   - Upstream `markqvist/Reticulum/RNS/Link.py:895` wraps that
     *     into a Resource with `metadata={"name": ...}` and the file
     *     bytes as the body.
     *
     * Server-side path resolution (NomadNet `Node.py:115-127`): the
     * `/file/` path prefix is mapped to the node's `filespath`
     * directory. Symlinks are honored. ALLOW_LIST gating is the same
     * as for pages — pass `identify = true` to send a LINKIDENTIFY
     * before the REQUEST if the file is auth-gated.
     */
    suspend fun fetchNomadFile(
        destinationHash: String,
        path: String,
        proofTimeoutMs: Long? = null,
        responseTimeoutMs: Long? = null,
        identify: Boolean = false,
    ): Result<DownloadedFile> = runCatching {
        require(path.startsWith("/file/")) {
            "fetchNomadFile only handles `/file/` paths; got `$path` — use fetchNomadPage for `/page/`"
        }
        var dest = awaitDestinationWithKey(destinationHash)
        if (!hasAnyTransport()) error("No transport attached — connect on the Settings tab first")
        var proofTimeout = proofTimeoutMs ?: proofTimeoutForHops(dest.hopCount)
        var responseTimeout = responseTimeoutMs ?: proofTimeoutForHops(dest.hopCount)

        val pathHash = crypto.sha256(path.encodeToByteArray()).copyOfRange(0, 16)

        // Reuse an active link to the same node if one's parked in
        // nomadLinks — same logic as fetchNomadPage. Saves the LRPROOF
        // round-trip when the user just opened the page that linked
        // to this file.
        // Wall-clock staleness first (§6.7.2): the keepalive loop can
        // lag after the phone sleeps (issue #69).
        sessionsLock.withLock { nomadLinks[destinationHash] }?.session?.closeIfStale()
        val reused = sessionsLock.withLock {
            nomadLinks[destinationHash]?.takeIf {
                it.session.link.state == io.github.thatsfguy.reticulum.link.LinkState.ACTIVE &&
                    it.identified == identify
            }
        }
        if (reused != null) {
            _events.tryEmit(EngineEvent.Log("[${reused.linkIdHex}] reusing active link for $destinationHash$path"))
            val responseBytes = reused.session.request(pathHash, null, responseTimeout)
            if (responseBytes != null) {
                return@runCatching wrapDownloadedFile(responseBytes, reused.session.lastResponseMetadata, path)
            }
            sessionsLock.withLock { nomadLinks.remove(destinationHash) }
            _events.tryEmit(EngineEvent.Log("reused link timed out — reconnecting"))
        }

        // Fresh link establish — copy of the fetchNomadPage path with
        // the /file/-specific result handling at the end. Refactoring
        // the shared plumbing is on the follow-up list once a third
        // fetcher emerges (e.g. /stream/, /api/).
        dest = refreshRouteBeforeLink(dest)
        proofTimeout = proofTimeoutMs ?: proofTimeoutForHops(dest.hopCount)
        responseTimeout = responseTimeoutMs ?: proofTimeoutForHops(dest.hopCount)

        val targetSigPub = dest.publicKey.copyOfRange(32, 64)
        val (link, requestData) = Link.createInitiator(
            peerLongTermSigPub = targetSigPub,
            peerDestHash = dest.destHash,
            crypto = crypto,
            nowMs = nowMs(),
            linkCost = linkCostFor(dest),
            dispatcher = computeDispatcher,
        )
        val useHeader2Lr = dest.hopCount > 1 && nextHopFor(dest) != null
        val linkReqPacket = buildPacket(
            headerType = if (useHeader2Lr) HEADER_2 else HEADER_1,
            transportType = if (useHeader2Lr) TRANSPORT_TRANSPORT else TRANSPORT_BROADCAST,
            destType = DEST_SINGLE,
            packetType = PACKET_LINKREQ,
            destHash = dest.destHash,
            transportId = if (useHeader2Lr) nextHopFor(dest) else null,
            payload = requestData,
        )
        val parsed = parsePacket(linkReqPacket) ?: error("self-parse failed")
        link.setLinkIdFromPacket(parsed)
        val linkIdHex = link.linkId!!.toHex()
        val session = LinkSession(
            link = link,
            crypto = crypto,
            sender = { pkt -> sendForLink(linkIdHex, pkt) },
            nowMs = nowMs,
            logger = { line -> _events.tryEmit(EngineEvent.Log("[$linkIdHex] $line")) },
            onClosed = { scope.launch { forgetNomadLink(destinationHash, linkIdHex) } },
        )
        sessionsLock.withLock { activeSessions[linkIdHex] = session }
        var keptForReuse = false
        try {
            sendToDestination(destinationHash, linkReqPacket)
            _events.tryEmit(EngineEvent.Log("link → $destinationHash (link_id=$linkIdHex) for $path"))

            when (val proof = session.awaitProof(proofTimeout)) {
                is LinkSession.ProofResult.Validated -> {
                    _events.tryEmit(EngineEvent.Log("link active, requesting $path"))
                    session.startKeepalive(scope)
                }
                is LinkSession.ProofResult.Invalid ->
                    error("LRPROOF rejected: ${proof.reason}")
                LinkSession.ProofResult.Timeout ->
                    error("No LRPROOF received within ${proofTimeout / 1000}s")
            }

            if (identify) {
                val ourIdentity = ensureIdentity()
                val identifyCipher = link.buildIdentifyPayload(ourIdentity)
                val identifyPacket = buildPacket(
                    destType = io.github.thatsfguy.reticulum.protocol.DEST_LINK,
                    packetType = PACKET_DATA,
                    destHash = link.linkId!!,
                    context = io.github.thatsfguy.reticulum.protocol.CTX_LINKIDENTIFY,
                    payload = identifyCipher,
                )
                sendForLink(linkIdHex, identifyPacket)
            }

            val responseBytes = session.request(pathHash, null, responseTimeout)
                ?: error("No RESPONSE within ${responseTimeout / 1000}s — file fetch")
            sessionsLock.withLock {
                nomadLinks[destinationHash] = NomadLink(session, identified = identify, linkIdHex = linkIdHex)
            }
            keptForReuse = true
            wrapDownloadedFile(responseBytes, session.lastResponseMetadata, path)
        } finally {
            if (!keptForReuse) forgetNomadLink(destinationHash, linkIdHex)
        }
    }

    /**
     * Convert a raw [responseBytes] + optional metadata map into a
     * [DownloadedFile]. The filename comes from `metadata["name"]`
     * (msgpack bin UTF-8 per Node.py); falls back to the trailing
     * path component if the server didn't supply metadata (legacy
     * servers, sanitization, etc.).
     */
    private fun wrapDownloadedFile(
        responseBytes: ByteArray,
        metadata: Map<Any?, Any?>?,
        path: String,
    ): DownloadedFile {
        val fromMetadata = (metadata?.get("name") as? ByteArray)?.decodeToString()
        // The name is server-controlled (the NomadNet node we fetched from), so
        // sanitise it exactly like an LXMF attachment name (§5.9.7): drop any
        // path components and control chars before it reaches the SAF save
        // dialog or the log line. Prevents save-path influence, RTL/newline
        // dialog spoofing, and log injection. LXMF attachments already do this;
        // this download path was the one gap.
        val filename = sanitizeAttachmentName(
            fromMetadata?.takeIf { it.isNotBlank() }
                ?: path.substringAfterLast('/').ifBlank { "download" }
        )
        _events.tryEmit(EngineEvent.Log("file received: $filename (${responseBytes.size} B)"))
        return DownloadedFile(filename = filename, bytes = responseBytes)
    }

    /**
     * Apply per-page cache rules and return the decoded page source.
     * Used by both the fresh-link and reused-link branches of
     * fetchNomadPage so caching behavior stays identical.
     */
    private suspend fun cachePageAndReturn(
        decoded: String,
        destinationHash: String,
        path: String,
        sizeBytes: Int,
        isPost: Boolean,
    ): String {
        // v0.1.62: respect server's `#!c=N` cache-TTL hint per
        // Browser.py:1315-1335. 0 = "do not cache". Defensive
        // runCatching: a malformed response that breaks parseDocument
        // shouldn't take down the whole fetch — fall back to default
        // caching (treat ttl as null).
        val ttl = if (isPost) null else runCatching {
            io.github.thatsfguy.reticulum.nomad.Micron.parseDocument(decoded).cacheTtlSeconds
        }.getOrNull()
        when (val decision = pageCacheDecision(isPost, ttl, sizeBytes)) {
            // Form-post responses are body-dependent and would pollute
            // the cache for subsequent GETs — and they were never cached,
            // so there is nothing to drop either.
            PageCacheAction.Ignore -> Unit

            // The page opted out, or is too big to keep. Dropping any
            // EXISTING row is the part that took a bug report to find
            // (#52): leaving it meant the header kept advertising "Last
            // pulled 8h ago" next to freshly-fetched content, and kept
            // offering to clear a cache we were no longer writing. `#!c=0`
            // means "do not keep this page", which has to include the copy
            // we already kept.
            is PageCacheAction.Drop -> {
                _events.tryEmit(EngineEvent.Log("page cache: skipped — ${decision.why}"))
                nomadPageCache?.let { cache ->
                    runCatching { cache.clear(destinationHash, path) }
                        .onFailure { _events.tryEmit(EngineEvent.Log("page cache drop failed: ${it.message}")) }
                }
            }

            PageCacheAction.Store -> {
                nomadPageCache?.let { cache ->
                    runCatching {
                        cache.put(io.github.thatsfguy.reticulum.store.StoredNomadPage(
                            destHash  = destinationHash,
                            path      = path,
                            source    = decoded,
                            fetchedAt = nowMs(),
                            byteSize  = sizeBytes,
                        ))
                        val dropped = cache.evictOldest(MAX_CACHED_PAGES)
                        if (dropped > 0) {
                            _events.tryEmit(EngineEvent.Log(
                                "page cache: evicted $dropped row(s) past the $MAX_CACHED_PAGES cap"
                            ))
                        }
                    }.onFailure { _events.tryEmit(EngineEvent.Log("page cache write failed: ${it.message}")) }
                }
            }
        }
        return decoded
    }

    /**
     * What to do with the page cache for a just-fetched page.
     *
     * Split out from [cachePageAndReturn] because the rule is the whole
     * behaviour and the plumbing around it needs a live engine to
     * exercise. [Drop] carries its own reason string so the log line and
     * the decision cannot drift apart.
     */
    internal sealed class PageCacheAction {
        /** Not a cacheable response at all — leave the cache untouched. */
        object Ignore : PageCacheAction()
        /** Cacheable: write the row. */
        object Store : PageCacheAction()
        /** Not cacheable: remove any row we are holding for this page. */
        data class Drop(val why: String) : PageCacheAction()
    }

    internal companion object {
        internal fun pageCacheDecision(isPost: Boolean, ttl: Int?, sizeBytes: Int): PageCacheAction = when {
            isPost -> PageCacheAction.Ignore
            ttl == 0 -> PageCacheAction.Drop("server set #!c=0")
            // Refused, not truncated: half a page in the cache would
            // render as a corrupt document later with nothing to say why.
            // The page the user asked for is still returned and displayed
            // — it just isn't kept (audit 2026-09-02 M2).
            sizeBytes > MAX_CACHED_PAGE_BYTES ->
                PageCacheAction.Drop("${sizeBytes}B over the ${MAX_CACHED_PAGE_BYTES}B cap")
            else -> PageCacheAction.Store
        }
    }

    /**
     * Result of a propagation /get poll. [tidsAdvertised] = how many
     * messages the propagation node says it has queued for us.
     * [messagesStored] = how many we actually decoded and saved.
     * [resourceDeferred] = true when round 2 timed out, which usually
     * means the response went out as a multi-packet Resource that we
     * can't yet receive.
     */
    data class PropagationSyncResult(
        val tidsAdvertised: Int,
        val messagesStored: Int,
        val resourceDeferred: Boolean,
        val errorMessage: String? = null,
    )

    /**
     * Try [syncPropagation] against the best-ranked candidates from our
     * destinations table until one returns successfully or the candidate
     * list is exhausted. Ranking is `(hopCount asc, lastSeen desc)`:
     * closest first, freshest tie-break. We bail after [maxAttempts]
     * candidates so a network of 200+ propagation nodes doesn't pin the
     * UI for an hour.
     */
    // @Throws — inner syncPropagation already catches Throwable into
    // PropagationSyncResult, but destinationRepo.getAll() and other
    // setup paths could still raise. Defensive annotation matching the
    // engine-wide policy: anything called from Swift carries @Throws.
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun syncPropagationAuto(maxAttempts: Int = 5): PropagationSyncResult {
        val candidates = destinationRepo.getAll()
            .filter { it.appName == "lxmf.propagation" && it.publicKey.size == 64 && !it.hidden }
            // SPEC §5.8.5 [2] node_state: a node announcing "not accepting"
            // would only burn one of the cascade's attempts. Unparseable
            // app_data is kept — absence of evidence isn't a refusal.
            .filter { node ->
                destAppDataBytes(node)
                    ?.let { io.github.thatsfguy.reticulum.announce.parsePropagationNodeAppData(it) }
                    ?.accepting != false
            }
            .sortedWith(compareBy({ it.hopCount }, { -it.lastSeen }))
            .take(maxAttempts)

        if (candidates.isEmpty()) {
            val none = PropagationSyncResult(0, 0, false, "no propagation nodes seen yet")
            _events.tryEmit(EngineEvent.Log(propagationSummary(none)))
            return none
        }
        _events.tryEmit(EngineEvent.Log(
            "propagation: ${candidates.size} candidate(s) ranked by hops; best=${candidates.first().hash} (${candidates.first().hopCount} hops)"
        ))
        for ((i, node) in candidates.withIndex()) {
            _events.tryEmit(EngineEvent.Log(
                "propagation: trying ${node.hash} (${node.hopCount} hops, ${(nowMs() - node.lastSeen) / 60_000}m ago) [${i+1}/${candidates.size}]"
            ))
            // Short timeouts so a dead node doesn't block the cascade.
            // First-hit wins; the loop exits as soon as one node returns
            // a non-error sync result with at least the round-1 list.
            val result = syncPropagation(
                propagationNodeHash = node.hash,
                proofTimeoutMs = 20_000L,
                roundTimeoutMs = 15_000L,
            )
            if (result.errorMessage == null) {
                _events.tryEmit(EngineEvent.Log(propagationSummary(result)))
                return result
            }
            _events.tryEmit(EngineEvent.Log("propagation: ${node.hash} → ${result.errorMessage}"))
        }
        val failed = PropagationSyncResult(0, 0, false, "all ${candidates.size} candidate(s) failed")
        _events.tryEmit(EngineEvent.Log(propagationSummary(failed)))
        return failed
    }

    /** One-line propagation-sync result tally, worded identically on
     *  both platforms — emitted as an [EngineEvent.Log] so the Android
     *  and iOS diagnostics logs show the same summary after a sync. */
    private fun propagationSummary(r: PropagationSyncResult): String = buildString {
        append("propagation: ${r.tidsAdvertised} queued, ${r.messagesStored} stored")
        if (r.resourceDeferred) append(" — resource too large")
        r.errorMessage?.let { append(" — $it") }
    }

    /**
     * Open a Reticulum Link to a propagation node and run the 3-phase
     * /get fetch. Each delivered LXMF blob is unpacked + saved via the
     * same code path as opportunistic delivery, so notifications fire
     * exactly the same way. Caller (UI / service) is responsible for
     * the polling cadence.
     */
    // @Throws — the body's outer catch swallows everything into a
    // PropagationSyncResult.errorMessage today, but iOS now calls this
    // directly (from ReticulumStore.syncPropagationAuto when the user
    // picked a specific node) and the K/N→Swift bridge SIGABRTs any
    // unannotated suspend that ever throws. Match syncPropagationAuto's
    // contract so a future refactor that lets something escape doesn't
    // crash Swift callers.
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun syncPropagation(
        propagationNodeHash: String,
        proofTimeoutMs: Long = 45_000L,
        roundTimeoutMs: Long = 30_000L,
    ): PropagationSyncResult = try {
        val dest = destinationRepo.get(propagationNodeHash)
            ?: run {
                // Self-heal (2026-07-29): the node's destination row can be
                // transiently absent — evicted on a busy mesh, or its announce
                // simply not seen yet. Rather than fail outright, ask the mesh
                // for a path/announce to that hash and wait briefly for the row
                // to repopulate, then retry once. (The eviction exemption for
                // lxmf.propagation nodes makes this rare, but the node may be
                // one we've genuinely never seen announce.)
                if (!hasAnyTransport()) return@run null
                _events.tryEmit(EngineEvent.Log(
                    "propagation node $propagationNodeHash not in table — requesting a path and waiting"
                ))
                runCatching {
                    requestPath(propagationNodeHash.hexBytesOrThrow("propagationNodeHash", expectedLen = 16))
                }
                kotlinx.coroutines.withTimeoutOrNull(maxOf(pathSettleMs(), 5_000L)) {
                    var found = destinationRepo.get(propagationNodeHash)
                    while (found == null) {
                        delay(500)
                        found = destinationRepo.get(propagationNodeHash)
                    }
                    found
                }
            }
            ?: return PropagationSyncResult(
                0, 0, false,
                "Unknown propagation node $propagationNodeHash — requested a path but no " +
                    "announce has arrived yet; try again shortly",
            )
        require(dest.publicKey.size == 64) { "No public key for $propagationNodeHash yet — wait for its announce" }
        if (!hasAnyTransport()) error("No transport attached — connect on the Settings tab first")
        val id = ensureIdentity()

        val targetSigPub = dest.publicKey.copyOfRange(32, 64)
        val (link, requestData) = Link.createInitiator(
            peerLongTermSigPub = targetSigPub,
            peerDestHash = dest.destHash,
            crypto = crypto,
            nowMs = nowMs(),
            linkCost = linkCostFor(dest),
            dispatcher = computeDispatcher,
        )
        // §2.3 LINKREQ conversion — see fetchNomadPage for the full why.
        val useHeader2Lr = dest.hopCount > 1 && nextHopFor(dest) != null
        val linkReqPacket = buildPacket(
            headerType = if (useHeader2Lr) HEADER_2 else HEADER_1,
            transportType = if (useHeader2Lr) TRANSPORT_TRANSPORT else TRANSPORT_BROADCAST,
            destType = DEST_SINGLE,
            packetType = PACKET_LINKREQ,
            destHash = dest.destHash,
            transportId = if (useHeader2Lr) nextHopFor(dest) else null,
            payload = requestData,
        )
        val parsed = parsePacket(linkReqPacket) ?: error("self-parse failed")
        link.setLinkIdFromPacket(parsed)

        val linkIdHex = link.linkId!!.toHex()
        val session = LinkSession(
            link = link,
            crypto = crypto,
            sender = { pkt -> sendForLink(linkIdHex, pkt) },
            nowMs = nowMs,
            logger = { line -> _events.tryEmit(EngineEvent.Log("[prop $linkIdHex] $line")) },
        )
        if (useHeader2Lr) {
            _events.tryEmit(EngineEvent.Log(
                "[prop $linkIdHex] LINKREQ → using HEADER_2 (hops=${dest.hopCount}, transport_id=${nextHopFor(dest)?.toHex()})"
            ))
        }
        sessionsLock.withLock { activeSessions[linkIdHex] = session }
        try {
            primePath(
                destHash = dest.destHash,
                requestPath = { hash -> requestPath(hash) },
                delayMs = { ms -> delay(ms) },
                settleMs = pathSettleMs(),
                onPathFailure = { _events.tryEmit(EngineEvent.Log("[prop $linkIdHex] path? failed: ${it.message}")) },
            )
            // LRPROOF arrival pins the link's kind via linkKinds. Same
            // pattern as fetchNomadPage; affinity-routed so a propagation
            // node we last heard via TCP doesn't get a duplicate
            // LINKREQ on every attached transport.
            sendToDestination(propagationNodeHash, linkReqPacket)
            _events.tryEmit(EngineEvent.Log("propagation link → $propagationNodeHash"))

            when (val proof = session.awaitProof(proofTimeoutMs)) {
                is LinkSession.ProofResult.Validated -> session.startKeepalive(scope)
                is LinkSession.ProofResult.Invalid -> error("LRPROOF rejected: ${proof.reason}")
                LinkSession.ProofResult.Timeout ->
                    error("no LRPROOF within ${proofTimeoutMs / 1000}s — propagation node may be down")
            }

            val client = PropagationClient(
                session = session,
                identity = id,
                crypto = crypto,
                sender = { pkt -> sendForLink(linkIdHex, pkt) },
                logger = { line -> _events.tryEmit(EngineEvent.Log("[prop $linkIdHex] $line")) },
            )
            client.identify()
            // Tiny settle so the node processes our identify before /get.
            delay(250L)

            val result = client.pollAll(roundTimeoutMs = roundTimeoutMs)

            // SPEC §5.8.3: each /get body is the pre-stamp propagated form
            // `dest_hash(16) || token_ciphertext` — encrypted to us exactly
            // like an opportunistic packet (§5.5), NOT plaintext. Check the
            // address, Token-decrypt with the same candidate keys as the
            // opportunistic path, and only then unpack
            // `source_hash(16) + sig(64) + msgpack`.
            var stored = 0
            val ourDest = ourDestHash()
            val decryptKeys = id.decryptCandidates()
            for (blob in result.messagesReceived) {
                runCatching {
                    val plaintext = openPropagatedBody(blob, ourDest, decryptKeys, id.hash!!, tokenCrypto)
                    val msg = io.github.thatsfguy.reticulum.lxmf.unpackMessage(plaintext, ourDest, crypto)
                    val sourceHashHex = msg.sourceHash.toHex()
                    val senderRow = destinationRepo.get(sourceHashHex)
                    val senderKey = senderRow?.publicKey?.takeIf { it.size == 64 }
                    val variant = senderKey?.let {
                        val senderId = Identity(crypto)
                        senderId.loadFromPublicKey(it)
                        io.github.thatsfguy.reticulum.lxmf.verifyMessageSignature(msg, senderId, crypto)
                    }
                    // SECURITY (audit H2): a known sender key that fails to
                    // verify means the message is forged or the propagation
                    // node tampered with it — drop rather than surface it.
                    if (senderKey != null && variant == null) {
                        _events.tryEmit(EngineEvent.Log(
                            "dropped propagation LXMF with invalid signature from $sourceHashHex — forged",
                        ))
                        return@runCatching
                    }
                    val isUnverified = variant == null
                    // MED-6 opt-in (see opportunistic-path twin). Drop
                    // propagated-and-unverified messages on the floor
                    // when the user has opted out.
                    if (isUnverified && dropUnverifiedProvider()) {
                        _events.tryEmit(EngineEvent.Log(
                            "dropped unverified propagation msg from $sourceHashHex (user opted out)"
                        ))
                        return@runCatching
                    }
                    // SPEC §5.7.4 stamp gate (see [stampGateAllows]).
                    if (!stampGateAllows(msg, ourDest, sourceHashHex, "propagation")) {
                        return@runCatching
                    }
                    // Reaction/reply dispatch (see opportunistic-path twin).
                    val aux = extractReactionOrReply(msg.fields)
                    if (aux is ReactionOrReply.Reaction) {
                        // Resolve + trust-gate the reactor (relay stamp
                        // honored only via the delivering relay; else the
                        // source). Always an identity hash; skip if it
                        // can't be resolved (dest-vs-identity / spoof).
                        val reactor = resolveReactor(aux, sourceHashHex)
                        if (reactor == null) {
                            _events.tryEmit(EngineEvent.Log(
                                "reaction ${aux.emoji} from $sourceHashHex dropped — reactor identity unknown"
                            ))
                        } else {
                            val applied = messageRepo.applyReaction(
                                aux.reactionTo, aux.emoji, reactor,
                            )
                            _events.tryEmit(EngineEvent.Log(
                                if (applied) "reaction ${aux.emoji} from $sourceHashHex applied to ${aux.reactionTo.take(16)}…"
                                else "reaction ${aux.emoji} from $sourceHashHex dropped — target ${aux.reactionTo.take(16)}… not found locally"
                            ))
                        }
                        stored++
                        return@runCatching
                    }
                    // Telemetry-only LXMF (issue #49): nothing to render —
                    // don't store or notify. Intentionally NOT counted in
                    // `stored`: the sync result should report messages the
                    // user can actually see. See [isTelemetryOnlyLxmf].
                    if (isTelemetryOnlyLxmf(msg.content, msg.title, msg.fields)) {
                        _events.tryEmit(EngineEvent.Log(
                            "telemetry-only propagation LXMF from $sourceHashHex — ignored (no displayable content)"
                        ))
                        return@runCatching
                    }
                    val replyToMessageId = (aux as? ReactionOrReply.Reply)?.replyTo
                    val messageIdHex = io.github.thatsfguy.reticulum.lxmf.LxmfStamp
                        .computeMessageId(ourDest, msg.sourceHash, msg.msgpackForId, crypto).toHex()
                    // SECURITY (audit M4): durable replay dedup. The
                    // canonical message_id is deterministic per message,
                    // so an already-stored id means this is a replay —
                    // survives a restart, unlike the in-memory data set.
                    if (messageRepo.getByMessageId(messageIdHex) != null) {
                        _events.tryEmit(EngineEvent.Log(
                            "duplicate propagation LXMF $messageIdHex — already stored, dropping",
                        ))
                        return@runCatching
                    }
                    val (imageBytes, imageRawSize) = extractImageField(msg.fields)
                    if (imageBytes == null && imageRawSize > 0) {
                        _events.tryEmit(EngineEvent.Log(
                            "propagation msg from $sourceHashHex: image field ${imageRawSize} B > ${INBOUND_ATTACHMENT_MAX_BYTES} B — dropped"
                        ))
                    }
                    // LXMF FIELD_FILE_ATTACHMENTS (key 5, SPEC §5.9.7) —
                    // keep the first file (Sideband sends one per message).
                    val propFile = extractFileAttachments(msg.fields).firstOrNull()
                    val propAudio = extractAudioField(msg.fields)
                    val savedId = messageRepo.save(StoredMessage(
                        contactHash = sourceHashHex,
                        direction = "incoming",
                        content = boundStoredText(msg.content),
                        title = boundStoredText(msg.title),
                        timestamp = correctClocklessTimestamp(msg.timestamp, nowMs()),
                        state = if (!isUnverified) "verified" else "unverified",
                        rawPacket = boundStoredRawPacket(if (isUnverified) blob else null),
                        messageId = messageIdHex,
                        replyToMessageId = replyToMessageId,
                        // v1.1.39 — uniform routing rule. Propagation
                        // /get pulls already-rebroadcast LXMFs out of
                        // the propagation node's spool; source_hash IS
                        // the originator at this point (fwdsvc-prefix
                        // text + fwdsvc-signed if the rebroadcast came
                        // via fwdsvc). Same fallback the link path
                        // uses when LINKIDENTIFY is absent.
                        arrivedViaDest = sourceHashHex,
                    ).withImage(imageBytes).withFile(propFile).withAudio(propAudio))
                    _events.tryEmit(EngineEvent.MessageReceived(
                        messageId = savedId,
                        contactHash = sourceHashHex,
                        content = msg.content,
                        verified = !isUnverified,
                    ))
                    if (isUnverified && pathRequestsSent.addBounded(sourceHashHex)) {
                        runCatching { requestPath(msg.sourceHash) }
                    }
                    stored++
                }.onFailure {
                    _events.tryEmit(EngineEvent.Log("propagation msg unpack failed: ${it.message}"))
                }
            }

            PropagationSyncResult(
                tidsAdvertised = result.tidsAdvertised.size,
                messagesStored = stored,
                resourceDeferred = result.multiPacketDeferred,
            )
        } finally {
            sessionsLock.withLock { activeSessions.remove(linkIdHex)?.dispose() }
        }
    } catch (t: Throwable) {
        PropagationSyncResult(0, 0, false, t.message ?: t::class.simpleName)
    }

    /** Discard current identity, generate fresh keys, immediately re-announce. */
    // @Throws — keygen / repo I/O paths can raise. Without the
    // annotation a fresh-install crypto failure here would SIGABRT
    // the app instead of surfacing on the Swift caller's `try await`.
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun resetIdentity(): Identity {
        identity = null
        val id = Identity(crypto)
        id.generate()
        lastRatchetRotationMs = nowMs()
        identityRepo.save(StoredIdentity(
            encPrivKey = id.encPrivKey!!,
            sigPrivKey = id.sigPrivKey!!,
            ratchetPrivKey = id.ratchetPrivKey,
            ratchetRing = id.ratchetRing,
            lastRatchetRotationMs = lastRatchetRotationMs,
        ))
        identity = id
        _events.tryEmit(EngineEvent.Log("identity reset (dest=${id.hash!!.toHex()})"))
        runCatching { sendAnnounce() }.onFailure {
            _events.tryEmit(EngineEvent.Log("re-announce after reset failed: ${it.message}"))
        }
        return id
    }

    /** Send [packet] on every attached transport. Used for non-link
     *  outbound traffic — announces, path requests, opportunistic LXMF,
     *  initiator LINKREQUESTs. Receiver-side dedup handles double receipt. */
    private suspend fun broadcast(packet: ByteArray) {
        val snap = transports.values.toList()
        if (snap.isEmpty()) return
        snap.forEach { att ->
            runCatching { att.transport.send(packet) }.onFailure {
                _events.tryEmit(EngineEvent.Log("tx failed on ${att.transport::class.simpleName}: ${it.message}"))
            }
        }
    }

    /** Send [packet] on the transport pinned to [kind], if attached.
     *  Returns true if sent, false if no such transport. Used for link-
     *  context outbound traffic (proof receipts, link DATA, LRPROOF
     *  responder, etc.). */
    private suspend fun sendOn(kind: TransportKind, packet: ByteArray): Boolean {
        val t = transports[kind]?.transport ?: return false
        runCatching { t.send(packet) }.onFailure {
            _events.tryEmit(EngineEvent.Log("tx failed on $kind: ${it.message}"))
            return false
        }
        return true
    }

    /** Send [packet] over the transport this link is pinned to. Pre-pin
     *  (initiator before LRPROOF arrives), falls back to broadcast — the
     *  responder is reachable via at least one of our transports and
     *  whichever one delivers the LRPROOF will pin the link. */
    private suspend fun sendForLink(linkIdHex: String, packet: ByteArray) {
        val kind = linkKinds[linkIdHex]
        if (kind != null) {
            sendOn(kind, packet)
        } else {
            broadcast(packet)
        }
    }

    /**
     * Per-destination affinity: which transport last delivered an
     * announce from this peer. Drives the [sendToDestination]
     * routing decision for outbound LXMF + LINKREQ traffic so we
     * don't waste airtime broadcasting the same packet on every
     * attached transport (the post-Columba mesh-amplification issue:
     * with TCP+BLE both up, every outbound was hitting LoRa twice —
     * once direct via the user's RNode, once via the wider TCP-attached
     * mesh re-emitting it on its own LoRa interfaces).
     *
     * Key: destination_hash hex (16 bytes / 32 chars). Value: the
     * [TransportKind] that delivered the most recent announce from
     * that destination. In-memory only — re-derived from inbound
     * announces every session. Persisting would mean stale affinities
     * surviving across restarts when peer mobility has changed.
     *
     * Update sites: [handleAnnounce] only. We deliberately do NOT
     * update on inbound DATA — that creates flap when a peer's
     * announce arrives via TCP but a transport-relayed reply comes
     * back via LoRa (or vice versa). Announces are the canonical
     * "I'm reachable via this path" signal.
     *
     * Read sites: [sendToDestination], called by per-peer outbound
     * paths (opportunistic LXMF send + retry, LXMF LINKREQ, Nomad
     * LINKREQ, propagation LINKREQ).
     */
    internal data class AffinityEntry(
        val kind: TransportKind,
        val hops: Int,
        val lastSeenMs: Long,
    )

    /** A pinned affinity older than this is treated as "peer probably
     *  moved" and any inbound announce on a different kind can adopt
     *  it regardless of hop count. 2× the ~5 min announce cadence. */
    private val AFFINITY_STALE_MS: Long = 10 * 60_000L

    private val destAffinity: MutableMap<String, AffinityEntry> = mutableMapOf()

    /**
     * When did we last see an announce for this destination on the SAME
     * (or shorter) hop count as the one we currently store? Drives the
     * [mergePathFromAnnounce] sticky-shortest-path rule. In-memory only
     * — re-derived after restart.
     *
     * Distinct from `StoredDestination.lastSeen`, which updates on
     * EVERY announce regardless of path. We need a separate clock so
     * "the good path went silent for >5 min" is detectable even while
     * worse-path re-emits keep arriving.
     */
    private val bestPathSeenMs: MutableMap<String, Long> = mutableMapOf()

    /**
     * Per-destination announce becomes a candidate to update affinity.
     * Hop-count aware: the wider TCP-attached rnsd mesh re-emits a
     * peer's own LoRa announce back to us at 5+ hops, which used to
     * flip the affinity to TCP every time (most-recent wins). LINKREQ
     * then routed via the long TCP path, exceeded the LRPROOF timeout,
     * and fell back to opportunistic delivery — observed by the user
     * 2026-05-08 with two phones on local LoRa + one on TCP.
     *
     * Update semantics (apply in order, first match wins):
     *   1. No prior pin / pinned-kind detached / pin stale (>10 min) → adopt
     *   2. Same kind → refresh lastSeen + hops
     *   3. Strictly fewer hops on a different kind → adopt (better path)
     *   4. Otherwise (equal/more hops on a different kind) → keep current
     *
     * Sticky on ties so transient hop-count fluctuation doesn't flap.
     * The 10-minute stale window is 2× the announce re-broadcast cadence
     * (CLAUDE.md "Periodic re-announce is mandatory ~5 min"), so a peer
     * that's actually moved becomes adoptable on its first announce on
     * the new path while still-reachable peers stay sticky.
     */
    private fun updateAffinityFromAnnounce(destHashHex: String, kind: TransportKind, hops: Int) {
        val now = nowMs()
        val current = destAffinity[destHashHex]
        val newEntry = AffinityEntry(kind, hops, now)
        when {
            current == null -> destAffinity.putBounded(destHashHex, newEntry)
            current.kind == kind -> destAffinity.putBounded(destHashHex, newEntry)
            transports[current.kind] == null -> destAffinity.putBounded(destHashHex, newEntry)
            now - current.lastSeenMs > AFFINITY_STALE_MS -> destAffinity.putBounded(destHashHex, newEntry)
            hops < current.hops -> destAffinity.putBounded(destHashHex, newEntry)
            // Equal/more hops on a different kind → keep current (sticky)
        }
    }

    /**
     * Decide what hopCount + nextHop to write into [StoredDestination]
     * for an inbound announce. Sticky on shortest-path: the same trap
     * the affinity map had, but on the path-table side of the engine.
     *
     * Without this, every via-T re-emit of B's announce overwrites A's
     * direct-LoRa path entry with hopCount=2 + nextHop=T, and A's next
     * outbound to B undergoes §2.3 conversion to HEADER_2-via-T even
     * though the direct path is still live.
     *
     * Rules (apply in order, first match wins):
     *   1. No prior record → adopt
     *   2. New hops <= existing hops → adopt + refresh bestPathSeenMs
     *   3. bestPathSeenMs older than [PATH_STALE_MS] → adopt (peer
     *      moved or path went down — accept whatever new path we see)
     *   4. Otherwise (worse hops, recent good-path refresh) → keep
     *      existing path. lastSeen still updates on the StoredDestination
     *      because the announce IS valid evidence of liveness, just
     *      not better-route evidence.
     *
     * Returns (hopCount, nextHop) to write. The caller is expected to
     * preserve `existing.nextHop` when the new announce arrives via a
     * direct path (HEADER_1) but we keep the via-relay route — that's
     * encoded in rule 4 by returning existing.nextHop.
     */
    internal data class MergedPath(val hopCount: Int, val nextHop: ByteArray?)

    internal fun mergePathFromAnnounce(
        destHashHex: String,
        existingHopCount: Int?,
        existingNextHop: ByteArray?,
        newHopCount: Int,
        newNextHop: ByteArray?,
    ): MergedPath {
        val now = nowMs()
        if (existingHopCount == null) {
            bestPathSeenMs.putBounded(destHashHex, now)
            return MergedPath(newHopCount, newNextHop)
        }
        val pathLastSeen = bestPathSeenMs[destHashHex] ?: 0L
        val isStale = (now - pathLastSeen) > PATH_STALE_MS
        return when {
            isStale -> {
                bestPathSeenMs.putBounded(destHashHex, now)
                MergedPath(newHopCount, newNextHop)
            }
            newHopCount < existingHopCount -> {
                // Strictly better — fully replace, INCLUDING nextHop. A
                // shorter direct path makes any cached relay record
                // obsolete; preserving it would mean we keep routing
                // through a relay we no longer need.
                bestPathSeenMs.putBounded(destHashHex, now)
                MergedPath(newHopCount, newNextHop)
            }
            newHopCount == existingHopCount -> {
                // Tied. Refresh the staleness clock. Preserve nextHop
                // when the new announce arrived as HEADER_1 (null
                // transportId) — we don't have evidence the relay went
                // away, just evidence we heard the dest again on the
                // same path.
                bestPathSeenMs.putBounded(destHashHex, now)
                MergedPath(newHopCount, newNextHop ?: existingNextHop)
            }
            else -> {
                // Worse hops, recent good path → keep existing path.
                MergedPath(existingHopCount, existingNextHop)
            }
        }
    }

    /**
     * Send [packet] addressed to [destHashHex], routed to the transport
     * that last heard the destination's announce. Falls back to
     * [broadcast] when affinity is unknown or the affinity-kind is no
     * longer attached. Used by all per-peer outbound paths; for
     * advertise-everywhere traffic ([sendAnnounce]) and discovery
     * ([requestPath]) keep using [broadcast] directly.
     */
    private suspend fun sendToDestination(destHashHex: String, packet: ByteArray) {
        val pinned = destAffinity[destHashHex]?.kind
        if (pinned != null && transports[pinned] != null) {
            sendOn(pinned, packet)
            return
        }
        // Affinity-kind detached or never recorded — broadcast and let
        // dedup catch duplicates. Recording the affinity on the first
        // inbound announce after this send will narrow future sends.
        broadcast(packet)
    }

    /** True if at least one transport is attached. Used by the message
     *  send path in place of the old `transport != null` null-check. */
    fun hasAnyTransport(): Boolean = transports.isNotEmpty()

    /** Guards [drainQueuedOutgoing] against concurrent invocations — two
     *  attaches in quick succession (BLE coming up while TCP also recovers)
     *  would otherwise both pick up the same `"queued"` rows and double-
     *  send them. */
    private val drainMutex = Mutex()

    /**
     * Re-send every outgoing message that was parked in `"queued"` state
     * by [sendMessage] when no transport was attached. Called from [attach]
     * the moment a transport comes back online.
     *
     * Drain order is by timestamp ASC so the user's first queued tap goes
     * out first. Each row is flipped to `"pending"` before the actual send
     * so a parallel drain (or a follow-on attach for a different kind)
     * doesn't pick it up a second time. If a transport detaches mid-drain,
     * the loop breaks — the remaining rows stay `"queued"` for the next
     * reattach.
     */
    /** Reload an outbound row's image bytes for a re-send: from the
     *  [attachmentStore] when the row carries an `imageToken`, else the
     *  legacy in-row blob. Null when the row has no image. */
    private suspend fun loadOutboundImage(m: StoredMessage): ByteArray? =
        m.imageToken?.let { token -> attachmentStore?.load(token) } ?: m.imageBytes

    /** Reload an outbound row's file attachment for a re-send, mirroring
     *  [loadOutboundImage]. Returns null when the row carries no file (or
     *  its bytes are gone). The name was sanitised on first send; re-run
     *  it (idempotent) so a corrupt row can never escape the rule. */
    private suspend fun loadOutboundFile(m: StoredMessage): LxmfFileAttachment? {
        val bytes = m.attachmentToken?.let { token -> attachmentStore?.load(token) }
            ?: m.attachmentBytes ?: return null
        return LxmfFileAttachment(sanitizeAttachmentName(m.attachmentName ?: "attachment"), bytes)
    }

    /** Reload an outbound row's audio clip for a re-send, mirroring
     *  [loadOutboundFile]. Null when the row isn't an audio clip (or its
     *  bytes are gone). */
    private suspend fun loadOutboundAudio(m: StoredMessage): LxmfAudio? {
        val mode = m.audioMode ?: return null
        val bytes = m.attachmentToken?.let { token -> attachmentStore?.load(token) }
            ?: m.attachmentBytes ?: return null
        return LxmfAudio(mode, bytes)
    }

    private fun drainQueuedOutgoing() {
        scope.launch {
            drainMutex.withLock {
                val queued = messageRepo.getAll()
                    .filter { it.direction == "outgoing" && it.state == "queued" }
                    .sortedBy { it.timestamp }
                if (queued.isEmpty()) return@withLock
                _events.tryEmit(EngineEvent.Log("drain: ${queued.size} queued message(s) — re-sending"))
                val identity = runCatching { ensureIdentity() }.getOrNull() ?: return@withLock
                val ourDest = ourDestHash()
                for (msg in queued) {
                    if (!hasAnyTransport()) {
                        _events.tryEmit(EngineEvent.Log(
                            "drain: transport detached again mid-drain — ${queued.size - queued.indexOf(msg)} message(s) still queued"
                        ))
                        break
                    }
                    val dest = destinationRepo.get(msg.contactHash)
                    if (dest == null || dest.publicKey.size != 64) {
                        _events.tryEmit(EngineEvent.Log(
                            "drain: msg #${msg.id} dropped — destination ${msg.contactHash} no longer messagable"
                        ))
                        messageRepo.updateState(msg.id, state = "failed", lastError = "destination not messagable on drain")
                        continue
                    }
                    messageRepo.updateState(msg.id, state = "pending")
                    runCatching {
                        // Reconstruct the row's attachment so a drained send
                        // keeps its image / file — the live send passed these
                        // in, but on drain the persisted row is our only
                        // source. Omitting them silently shipped text-only
                        // (the "file upload doesn't work" bug — most sends to
                        // a not-yet-cached contact queue then drain).
                        val imageBytes = loadOutboundImage(msg)
                        val fileAttachment = loadOutboundFile(msg)
                        val audio = loadOutboundAudio(msg)
                        sendExistingMessage(
                            msg.id, dest, msg.content, msg.title, identity, ourDest,
                            imageBytes, fileAttachment, audio,
                        )
                    }.onFailure {
                        _events.tryEmit(EngineEvent.Log(
                            "drain msg #${msg.id} failed: ${it::class.simpleName}: ${it.message}"
                        ))
                        messageRepo.updateState(msg.id, state = "failed", lastError = it.message ?: "drain error")
                    }
                }
            }
        }
    }

    /**
     * Test seam: directly set / read the affinity map without driving
     * a real announce through [handleAnnounce]. Internal so production
     * code can't accidentally use it as a substitute for the announce
     * path; tests use it to keep the routing-decision check small.
     */
    internal fun forTest_setDestAffinity(
        destHashHex: String,
        kind: TransportKind?,
        hops: Int = 1,
        lastSeenMs: Long? = null,
    ) {
        if (kind == null) destAffinity.remove(destHashHex)
        else destAffinity.putBounded(destHashHex, AffinityEntry(kind, hops, lastSeenMs ?: nowMs()))
    }
    internal fun forTest_getDestAffinity(destHashHex: String): TransportKind? =
        destAffinity[destHashHex]?.kind
    internal fun forTest_getDestAffinityEntry(destHashHex: String): AffinityEntry? =
        destAffinity[destHashHex]
    internal fun forTest_updateAffinityFromAnnounce(destHashHex: String, kind: TransportKind, hops: Int) =
        updateAffinityFromAnnounce(destHashHex, kind, hops)
    internal fun forTest_mergePathFromAnnounce(
        destHashHex: String,
        existingHopCount: Int?,
        existingNextHop: ByteArray?,
        newHopCount: Int,
        newNextHop: ByteArray?,
    ): MergedPath = mergePathFromAnnounce(
        destHashHex, existingHopCount, existingNextHop, newHopCount, newNextHop,
    )
    internal fun forTest_setBestPathSeenMs(destHashHex: String, ms: Long) {
        bestPathSeenMs.putBounded(destHashHex, ms)
    }

    /** Test seam: drive the affinity-routing decision in isolation
     *  without standing up sendMessage's full retry-loop machinery
     *  (which generates uncompleted-coroutine noise under
     *  StandardTestDispatcher). Exercises [sendToDestination]
     *  directly. */
    /** Test seam: run one raw inbound packet through the normal router. */
    internal suspend fun forTest_handleIncoming(rawPacket: ByteArray, kind: TransportKind) =
        handleIncoming(rawPacket, null, null, kind)

    internal suspend fun forTest_sendToDestination(destHashHex: String, packet: ByteArray) {
        sendToDestination(destHashHex, packet)
    }

    fun attach(transport: Transport, kind: TransportKind) {
        // Replace just THIS kind's slot if already present; leave other
        // kinds running. This is what makes simultaneous BLE+TCP work.
        val previous = transports[kind]
        if (previous != null) detachOne(kind, alreadyHeld = previous)

        // Force an immediate announce on this kind when it's *new* (first
        // attach for it) so the fresh fabric learns a path back to us
        // right away. Don't reset on a same-kind reconnect — that would
        // let BLE flapping spam announces; the existing per-kind
        // timestamp already throttles it.
        if (previous == null) {
            lastAnnounceByKind[kind] = 0L
        }

        emitConnection(transport.state.value, kind)

        // A reconnect to the same hub must not count: only a deliberate
        // move does, so ordinary drops never reopen the replay window.
        val endpoint = transport.endpoint
        val movedHub = endpoint != null &&
            lastEndpointByKind[kind]?.equals(endpoint, ignoreCase = true) == false
        if (endpoint != null) lastEndpointByKind[kind] = endpoint

        // Lazy-start the pump and state-mirror so we can assign
        // `transports[kind]` BEFORE the pump can dispatch its first
        // packet. Without this there's a race: handleIncoming gets
        // called for a freshly arrived packet, hits sendOn(kind, ...)
        // for an LRPROOF responder reply, and finds no transport
        // registered for `kind` yet because the launch{} returned a Job
        // before the assignment ran.
        val stateMirror = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            transport.state.collect { st -> emitConnection(st, kind) }
        }
        val pump = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            if (movedHub) inboundMutex.withLock { forgetRoutesLearnedBeforeHubMove(kind) }
            transport.incoming.collect { incoming ->
                // Serialize inbound across transports so dedup + the
                // durable check-then-insert are atomic (see inboundMutex).
                runCatching {
                    inboundMutex.withLock { handleIncoming(incoming.packet, incoming.rssi, incoming.meshHops, kind) }
                }.onFailure { _events.tryEmit(EngineEvent.Log("rx error: ${it.message}")) }
            }
        }
        transports[kind] = Attached(transport, pump, stateMirror)
        stateMirror.start()
        pump.start()

        // Per-kind reannounce timer on this network type's cadence (see
        // announceIntervalMsFor). The loop announces on its first
        // iteration when due — immediately for a new kind (timestamp
        // reset above), throttled for a reconnect — then re-announces
        // only on THIS kind via sendAnnounceIfDue(kind).
        if (reannounceJobs[kind] == null) {
            reannounceJobs[kind] = scope.launch {
                while (true) {
                    runCatching { sendAnnounceIfDue(kind) }.onFailure {
                        _events.tryEmit(EngineEvent.Log("announce failed on $kind: ${it.message}"))
                    }
                    delay(announceIntervalMsFor(kind))
                }
            }
        }

        // Drain any messages parked in "queued" state while no transport
        // was attached — see sendMessage's hasAnyTransport() branch.
        drainQueuedOutgoing()
    }

    /**
     * After moving to another hub, stored next hops name a hub we have
     * left, and neither guard would let the new hub correct them: its
     * path reply usually repeats an announce we already saw, so replay
     * dedup (SPEC §4.5 step 6.3) drops it, and [mergePathFromAnnounce]
     * refuses a route with more hops while the old one looks recent.
     * Forgetting both puts the engine where a restart would, and a
     * replay gains nothing it couldn't get after any restart: only the
     * user changing hubs triggers this. Caller holds [inboundMutex].
     */
    private fun forgetRoutesLearnedBeforeHubMove(kind: TransportKind) {
        seenAnnounceHashes.clear()
        bestPathSeenMs.clear()
        routesMovedAtMs[kind] = nowMs()
        _events.tryEmit(EngineEvent.Log("$kind moved to another hub: accepting fresh routes, forgetting old next hops"))
    }

    /** When each transport kind last moved to a different hub or RNode. */
    private val routesMovedAtMs = mutableMapOf<TransportKind, Long>()

    /**
     * The stored next hop for [d], or null when it was learned through a
     * hub or RNode we have since moved away from. A relay evicts path
     * entries whose interface is gone (SPEC §7, path table); addressing a
     * packet to that old router would only get it dropped. A route heard
     * after the move (announce or path reply, both refresh `lastSeen`)
     * counts again. The kind is taken from [destAffinity] when known; a
     * destination with no affinity this session is judged by the most
     * recent move of any kind.
     */
    private fun nextHopFor(d: io.github.thatsfguy.reticulum.store.StoredDestination): ByteArray? {
        val nh = d.nextHop ?: return null
        val kind = destAffinity[d.hash]?.kind
        val movedAt = if (kind != null) routesMovedAtMs[kind] else routesMovedAtMs.values.maxOrNull()
        return if (movedAt != null && d.lastSeen < movedAt) null else nh
    }

    /** Detach a specific transport kind. When [kind] is null, detach
     *  every kind (the wholesale teardown the disconnect button used
     *  to do). */
    fun detach(kind: TransportKind? = null) {
        if (kind == null) {
            val keys = transports.keys.toList()
            for (k in keys) detachOne(k, alreadyHeld = null)
            return
        }
        detachOne(kind, alreadyHeld = null)
    }

    private fun detachOne(kind: TransportKind, alreadyHeld: Attached?) {
        val attached = alreadyHeld ?: transports.remove(kind) ?: run {
            // Wasn't present — emit Disconnected for tidiness so the UI
            // clears any "Connecting" entry that lingered.
            removeConnection(kind)
            return
        }
        if (alreadyHeld != null) transports.remove(kind)
        attached.pumpJob.cancel()
        attached.stateMirrorJob.cancel()
        // Stop this kind's re-announce timer. lastAnnounceByKind[kind] is
        // deliberately kept so a fast reconnect (attach replace, where
        // `previous != null`) stays throttled rather than re-announcing.
        reannounceJobs.remove(kind)?.cancel()

        // Drop links pinned to this kind. Their underlying Reticulum
        // session state can't survive a transport loss — the responder
        // won't have us in its routing tables anymore once the path
        // ages out, and we can't keep keepalives flowing. Force a fresh
        // handshake the next time the user opens that destination.
        val droppedLinkIds = linkKinds.filterValues { it == kind }.keys.toList()
        for (id in droppedLinkIds) linkKinds.remove(id)
        if (droppedLinkIds.isNotEmpty()) {
            scope.launch {
                sessionsLock.withLock {
                    droppedLinkIds.forEach { activeSessions.remove(it)?.dispose() }
                    val nomadKeys = nomadLinks.entries
                        .filter { it.value.linkIdHex in droppedLinkIds }
                        .map { it.key }
                    nomadKeys.forEach { nomadLinks.remove(it) }
                    // The LXMF link cache too — dispose() doesn't flip
                    // link.state, so a cached entry still reads ACTIVE
                    // and tryDeliverOverLink would "reuse" it after the
                    // transport comes back with fresh (empty) routing
                    // state. The stale link's DEST_LINK DATA is then
                    // unroutable and the send wedges.
                    val lxmfKeys = lxmfLinks.entries
                        .filter { it.value.linkIdHex in droppedLinkIds }
                        .map { it.key }
                    lxmfKeys.forEach { lxmfLinks.remove(it) }
                    // And the RRC sessions, for the same reason plus a
                    // worse consequence. Reported from the field: the
                    // Rooms UI said connected, `/who` got no answer, and
                    // only Disconnect + Connect fixed it.
                    //
                    // Dropping the pump entry here without dropping the
                    // session left a hub mapped to a link that nothing
                    // could route inbound to, whose keepalive `dispose()`
                    // had just stopped — so the staleness detector that
                    // would eventually have closed it was gone too. The
                    // session stayed WELCOMED and `link.state` stayed
                    // ACTIVE (dispose() flips neither), so the UI kept
                    // showing connected and `openRrcSession` kept
                    // "reusing" it. Commands still went out —
                    // `sendForLink` falls back to broadcast once
                    // linkKinds has forgotten the link — to a hub that
                    // had no such link. Silence, forever, with no state
                    // anywhere admitting it.
                    //
                    // `close()` is the one teardown path: it flips the
                    // session CLOSED, which emits StateChanged so the
                    // Rooms UI stops lying, and its RrcLink.close()
                    // unmaps the hub.
                    val rrcDead = rrcSessions.values
                        .filter { it.linkIdHex in droppedLinkIds }
                        .toList()
                    rrcDead.forEach { active ->
                        _events.tryEmit(EngineEvent.Log(
                            "[rrc ${active.linkIdHex}] transport $kind detached — closing session"
                        ))
                        onRrcEvent(
                            active.hubDestHash,
                            RrcEvent.HubError(null, "connection lost: transport detached"),
                        )
                        runCatching { active.rrcSession.close() }
                    }
                }
            }
        }

        removeConnection(kind)

        // No transports left — emit a Disconnected primary so widget
        // code that reads `connection` (not `connections`) sees it. The
        // per-kind reannounce timer was already cancelled above.
        if (transports.isEmpty()) {
            _connection.value = ConnectionState(TransportState.Disconnected, kind = null, nowMs())
        }
    }

    /** Build an announce packet for our LXMF destination, rotating the
     *  ratchet on its slow schedule first. Returns (destHash, packet).
     *  Shared by [sendAnnounce] (all transports) and [sendAnnounceOn]
     *  (a single network type). */
    private suspend fun buildAnnouncePacket(asPathResponse: Boolean): Pair<ByteArray, ByteArray> {
        val id = ensureIdentity()
        // Rotate the ratchet on a slow schedule (default 30 min, per
        // upstream RNS RATCHET_INTERVAL). Two competing requirements:
        //  - rotate often enough that transit nodes that dedupe on
        //    (destHash, ratchet) keep propagating our re-announces
        //    (the v0.1.33 fix that broke pre-fix invisible)
        //  - DON'T rotate so often that peers' in-flight DATA arrives
        //    encrypted to a ratchet pub we've already discarded
        //    (mobile-to-mobile silent failure observed 2026-05-03)
        //
        // The path-request handler in v0.1.35 calls sendAnnounce on
        // every inbound path?, which can fire many times per minute.
        // Time-gating rotation here decouples announce frequency from
        // ratchet rotation cadence — the same ratchet pub may appear
        // on many announces within a 30-min window.
        if (shouldRotateRatchet(nowMs(), lastRatchetRotationMs)) {
            id.rotateRatchet()
            // Persist the rotated-out privkey and the rotation clock
            // with the new current key: peers keep encrypting to the
            // old ratchet pub until our fresh announce reaches them,
            // which can span app restarts on slow RF. SPEC §7.4.
            lastRatchetRotationMs = nowMs()
            identityRepo.save(StoredIdentity(
                encPrivKey = id.encPrivKey!!,
                sigPrivKey = id.sigPrivKey!!,
                ratchetPrivKey = id.ratchetPrivKey,
                ratchetRing = id.ratchetRing,
                lastRatchetRotationMs = lastRatchetRotationMs,
            ))
            _events.tryEmit(EngineEvent.Log("ratchet rotated"))
        }
        // 64 UTF-16 units is at most 192 UTF-8 bytes, which keeps a stamped
        // ratchet announce under the 500-byte MTU (it has room for ~279
        // name bytes once the 18-byte §4.7 trailer is on). Receivers cut
        // names to 64 characters anyway (sanitizeDisplayName).
        val name = displayNameProvider().ifBlank { "Reticulum Mobile" }.take(64)
        val stamps = io.github.thatsfguy.reticulum.crypto.Stamps
        // SPEC §4.7: RNS 1.6.2 drops an unstamped announce at every hop.
        // Link cost: what LXMF 1.3.2 announces on lxmf.delivery
        // (DELIVERY_LINK_COST = 3.25), so initiators stamp exactly as they
        // would toward upstream. Inbound LINKREQUESTs are held to the
        // same cost (§6.1.1, see handleLinkRequest's validateRequest).
        val stampTrailer = stamps.announceTrailer(
            announceStamp(id, "lxmf.delivery"),
            stamps.LXMF_DELIVERY_LINK_COST,
        )
        val (destHash, payload, hasRatchet) = io.github.thatsfguy.reticulum.announce.buildAnnounce(
            identity = id,
            crypto = crypto,
            appName = "lxmf.delivery",
            appData = lxmfDeliveryAppData(name, advertisedStampCost()),
            ratchetPub = id.ratchetPubKey,
            nowSeconds = nowMs() / 1000L,
            stampTrailer = stampTrailer,
        )
        // PATH_RESPONSE context (0x0B) when this announce is a reply
        // to a path? request, NONE (0x00) otherwise. Receivers
        // (RNS/Transport.py:1632-1639) bypass ingress rate-limiting
        // for path-response context — without it, our re-announce in
        // response to a flood of path? requests gets rate-limited at
        // transit nodes and the requester never gets the path it
        // needs to advance from path? to actual DATA delivery.
        // See reticulum-specifications/flows/path-discovery.md §6.
        val ctx = if (asPathResponse) {
            io.github.thatsfguy.reticulum.protocol.CTX_PATH_RESPONSE
        } else CTX_NONE
        val packet = buildPacket(
            headerType = HEADER_1,
            contextFlag = if (hasRatchet) 1 else 0,
            transportType = TRANSPORT_BROADCAST,
            destType = DEST_SINGLE,
            packetType = PACKET_ANNOUNCE,
            destHash = destHash,
            context = ctx,
            payload = payload,
        )
        return destHash to packet
    }

    private val announceStampLock = Mutex()
    private var announceStampCache: ByteArray? = null

    /**
     * Our SPEC §4.7 announce stamp for [appName] under [id]: 14 bytes with
     * `SHA-256(dest_hash || public_key || name_hash || stamp)` at or below
     * the target for `DESTINATION_VALUE = 25.0` (upstream's generation
     * value; receivers require 23.5). Computed once, persisted in
     * [announceStampStore], and re-validated on every use, so a stamp that
     * belongs to an older identity is regenerated, never sent. The first
     * announce after install or upgrade waits for the search, as upstream's
     * does (`Destination._await_stamp`).
     */
    private suspend fun announceStamp(
        id: io.github.thatsfguy.reticulum.crypto.Identity,
        appName: String,
    ): ByteArray {
        val stamps = io.github.thatsfguy.reticulum.crypto.Stamps
        val identityHash = id.hash ?: error("Identity not initialised")
        val material = stamps.announceMaterial(
            computeDestinationHash(crypto, appName, identityHash),
            id.publicKey,
            io.github.thatsfguy.reticulum.crypto.computeNameHash(crypto, appName),
        )
        fun usable(s: ByteArray?) =
            s != null && s.size == stamps.STAMP_LENGTH && stamps.isValid(material, s, stamps.DESTINATION_VALUE)
        return announceStampLock.withLock {
            announceStampCache?.takeIf(::usable)
                ?: runCatching { announceStampStore.load() }.getOrNull()?.takeIf(::usable)?.also { announceStampCache = it }
                ?: run {
                    _events.tryEmit(EngineEvent.Log("generating announce stamp (one-time, RNS 1.6 §4.7)…"))
                    val t0 = nowMs()
                    val fresh = withContext(Dispatchers.Default) {
                        stamps.generate(material, stamps.DESTINATION_VALUE, crypto = crypto)
                    }
                    announceStampCache = fresh
                    runCatching { announceStampStore.save(fresh) }.onFailure {
                        _events.tryEmit(EngineEvent.Log("announce stamp not persisted: ${it.message}"))
                    }
                    _events.tryEmit(EngineEvent.Log("announce stamp ready in ${nowMs() - t0} ms"))
                    fresh
                }
        }
    }

    /** Build and broadcast an announce on ALL attached transports.
     *  Returns the [TransportKind]s it actually went out on (empty when
     *  no transport is attached) so callers — e.g. the Settings "Send
     *  announce" button (issue #31) — can give honest visual feedback
     *  instead of silently no-op'ing. Used by explicit user actions and
     *  path-response replies; the periodic per-kind timers use
     *  [sendAnnounceOn] so each network type keeps its own cadence. */
    @Throws(Exception::class)
    suspend fun sendAnnounce(asPathResponse: Boolean = false): List<TransportKind> {
        val (destHash, packet) = buildAnnouncePacket(asPathResponse)
        broadcast(packet)
        val sentKinds = transports.keys.toList()
        val now = nowMs()
        sentKinds.forEach { lastAnnounceByKind[it] = now }
        val tag = if (asPathResponse) " [path-response]" else ""
        val kindsTag = sentKinds.joinToString(",") { it.name }.ifEmpty { "no-transport" }
        _events.tryEmit(EngineEvent.Log("announce sent (${destHash.toHex()})$tag → [$kindsTag]"))
        return sentKinds
    }

    /** Build and send an announce on a SINGLE network type. Used by the
     *  per-kind periodic timer and the RF-only before-send top-up so
     *  each network keeps its own cadence (the TCP hub must not be
     *  announced as often as RF — see [announceIntervalMsFor]). */
    private suspend fun sendAnnounceOn(kind: TransportKind, asPathResponse: Boolean = false) {
        val (destHash, packet) = buildAnnouncePacket(asPathResponse)
        if (!sendOn(kind, packet)) return
        lastAnnounceByKind[kind] = nowMs()
        val tag = if (asPathResponse) " [path-response]" else ""
        _events.tryEmit(EngineEvent.Log("announce sent (${destHash.toHex()})$tag → [$kind]"))
    }

    /** Throttled per-kind re-announce. Skips the send if this kind's
     *  last announce went out less than its [announceIntervalMsFor] ago.
     *  Driven by the per-kind periodic timer; explicit user actions
     *  (Settings → Send announce, identity reset/import, display-name
     *  change) call [sendAnnounce] directly to hit every transport. */
    suspend fun sendAnnounceIfDue(kind: TransportKind) {
        val now = nowMs()
        val last = lastAnnounceByKind[kind] ?: 0L
        val interval = announceIntervalMsFor(kind)
        val sinceLast = now - last
        if (last != 0L && sinceLast < interval) {
            _events.tryEmit(EngineEvent.Log(
                "announce throttled on $kind (last sent ${sinceLast / 1000}s ago, gate ${interval / 1000}s)"
            ))
            return
        }
        sendAnnounceOn(kind)
    }

    /**
     * Send an LXMF message to a known messagable destination.
     *
     * v0.1.89: link-delivery primary, opportunistic fallback. We open
     * (or reuse) a Reticulum Link to the recipient, send the LXMF as
     * link-delivered DATA, and treat the responder's per-packet PROOF
     * (§6.5) as the delivery confirmation. If the link doesn't
     * establish (LRPROOF timeout / rejected) or the per-packet PROOF
     * doesn't arrive, we fall back to the opportunistic path the
     * pre-v0.1.89 code took: Token-encrypt to the recipient's pub key,
     * broadcast as CTX_NONE DATA, run the existing retry loop.
     *
     * Sideband + most modern clients deliver via Link. Strict-mode
     * receivers (and Sideband configurations that gate inbound on
     * "must arrive over a link") REQUIRE this path; the opportunistic
     * fallback is for older / minimal peers that don't run a link
     * responder.
     */
    /**
     * Send an LXMF text / image / file message to [destinationHash]. The
     * exported signature is kept STABLE for the iOS Swift app (Kotlin
     * default params don't export as Swift defaults, so adding a parameter
     * is a breaking change) — audio goes through [sendAudioMessage].
     * Delegates to [sendMessageImpl].
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun sendMessage(
        destinationHash: String,
        content: String,
        title: String = "",
        imageBytes: ByteArray? = null,
        fileBytes: ByteArray? = null,
        fileName: String? = null,
        replyToMessageId: String? = null,
    ): Long = sendMessageImpl(
        destinationHash, content, title, imageBytes, fileBytes, fileName,
        audioBytes = null, audioMode = null, replyToMessageId = replyToMessageId,
    )

    /** Send an LXMF voice clip (FIELD_AUDIO, §5.9.3) to [destinationHash].
     *  Separate entry point so [sendMessage]'s exported signature stays
     *  stable for iOS. */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun sendAudioMessage(
        destinationHash: String,
        audioBytes: ByteArray,
        audioMode: Int,
    ): Long = sendMessageImpl(
        destinationHash, content = "", title = "", imageBytes = null,
        fileBytes = null, fileName = null, audioBytes = audioBytes,
        audioMode = audioMode, replyToMessageId = null,
    )

    // @Throws makes IllegalStateException (from the dest-not-in-repo
    // error()) cross the Swift bridge as a catchable NSError. Without
    // this, Kotlin/Native treats it as an unhandled exception and
    // terminates the process — the iOS-only "send-to-manual-contact"
    // crash the v1.0.22 tester reported was this exact bridge gap.
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    /**
     * Send an LXMF message to [destinationHash].
     *
     * When [imageBytes] is non-null, the bytes ride alongside [content] as
     * LXMF `FIELD_IMAGE` (integer key 6) — the wire key Sideband and Columba
     * both use, confirmed against torlando-tech/columba's MessagingScreen.kt.
     * Delivery uses a Reticulum Resource (§10.2) over an established Link
     * since 10–20 KB JPEG bytes don't fit in a single packet's MDU.
     *
     * On Resource failure (link timeout / PRF timeout / link establish fail),
     * the existing opportunistic-fallback path kicks in but drops the image —
     * text content still reaches the receiver. Per the image-attachment
     * plan, "image silently dropped, content preserved" is the intended UX
     * for partial failure.
     *
     * [imageBytes] is also persisted on the sender's own
     * `StoredMessage` row so the sender's conversation bubble renders
     * the attachment without a round-trip — via the [attachmentStore]
     * when one is wired (the row carries an `imageToken`), or the
     * legacy in-row blob otherwise. See docs/ATTACHMENT-STORE.md §3.5.
     *
     * NOTE: the public [sendMessage] / [sendAudioMessage] entry points
     * delegate here. They keep stable exported signatures — Kotlin default
     * params are NOT exported as defaults to the Obj-C/Swift framework, so
     * adding a param to a public function the iOS app calls is a breaking
     * change. Audio is threaded through this private impl instead.
     */
    private suspend fun sendMessageImpl(
        destinationHash: String,
        content: String,
        title: String = "",
        imageBytes: ByteArray? = null,
        /** Optional outbound file attachment payload — LXMF
         *  `FIELD_FILE_ATTACHMENTS` (key 5). Delivered over a link
         *  Resource like [imageBytes]; v1 carries one attachment per
         *  message, so passing both [imageBytes] and [fileBytes] is
         *  rejected. The display name comes from [fileName]. */
        fileBytes: ByteArray? = null,
        /** Sender-supplied name for [fileBytes]; sanitised before it
         *  goes on the wire. Ignored when [fileBytes] is null. */
        fileName: String? = null,
        /** Optional outbound audio clip — LXMF `FIELD_AUDIO` (key 7),
         *  delivered over a link Resource like [fileBytes]. [audioMode]
         *  is the `AudioMode.*` codec byte (defaults to Opus/OGG). */
        audioBytes: ByteArray? = null,
        audioMode: Int? = null,
        /** When non-null, the message is a reply to the message
         *  whose canonical LXMF message_id is [replyToMessageId].
         *  The recipient's UI renders a small quote-preview at the
         *  top of this bubble by looking up that message in its
         *  local DB. Wire shape: upstream FIELD_REPLY_TO (0x30, raw
         *  32-byte message_id), SPEC §5.9.9. Audit reference:
         *  2026-05-13 reactions + replies feature. */
        replyToMessageId: String? = null,
    ): Long {
        val dest = destinationRepo.get(destinationHash) ?: error("Unknown destination $destinationHash")

        // v1 carries one attachment per message.
        require(imageBytes == null || fileBytes == null) {
            "a message may carry an image or a file, not both"
        }
        // Reject a file our own receiver would drop anyway — keeps the
        // outbound size honest (the UI also caps, this is the backstop).
        require(fileBytes == null || fileBytes.size <= INBOUND_ATTACHMENT_MAX_BYTES) {
            "file attachment ${fileBytes!!.size} B exceeds the $INBOUND_ATTACHMENT_MAX_BYTES B limit"
        }
        val fileAttachment = fileBytes?.let {
            LxmfFileAttachment(sanitizeAttachmentName(fileName ?: "attachment"), it)
        }
        require(audioBytes == null || audioBytes.size <= INBOUND_ATTACHMENT_MAX_BYTES) {
            "audio clip ${audioBytes!!.size} B exceeds the $INBOUND_ATTACHMENT_MAX_BYTES B limit"
        }
        val audio = audioBytes?.let { LxmfAudio(audioMode ?: AudioMode.OPUS_OGG, it) }

        val id = ensureIdentity()
        val ourDest = ourDestHash()

        // Save the message up front so it appears in the conversation
        // immediately — the user shouldn't wait for link establishment
        // (~1-30s depending on hops) to see what they typed. State is
        // updated in place by whichever delivery path completes. The
        // imageBytes are persisted here too so the sender's own bubble
        // can render the attached image without a round-trip — the
        // opportunistic fallback at the bottom of [sendExistingMessage]
        // is still text-only, but the local row keeps the bytes
        // regardless (the recipient just won't see them if Resource
        // delivery failed and the message degraded to opportunistic).
        val msgId = messageRepo.save(StoredMessage(
            contactHash = destinationHash,
            direction = "outgoing",
            content = content,
            title = title,
            timestamp = nowMs(),
            state = "pending",
            attempts = 0,
            lastAttempt = nowMs(),
            replyToMessageId = replyToMessageId,
        ).withImage(imageBytes).withFile(fileAttachment).withAudio(audio))

        // Manual-stub contacts (added via addManualDestination, before any
        // announce has filled in their keys) have publicKey.size == 0 and
        // identityHash == "". Two evolutions of this branch:
        //
        //   v1.0.23 (b40d99e era): converted from require()-throws — which
        //     crashed iOS via the @Throws-less suspend bridge — to a
        //     state="failed" soft-fail. No crash, but tester report
        //     2026-05-11 showed the message just got a red X and died.
        //   v1.0.25 (this): convert further from "failed" → "queued" AND
        //     fire an active path? request so the destination's announce
        //     gets pulled from the mesh rather than waited-for. When the
        //     announce arrives, handleAnnounce → drainQueuedOutgoing
        //     re-runs sendExistingMessage with the now-populated public
        //     key. The drain function already re-checks publicKey.size,
        //     so a still-unknown destination at drain time gets failed
        //     there — this branch is just the "hold + actively probe"
        //     half of the round-trip.
        //
        // UX consequence: the chat bubble now shows 🕒 (the existing
        // "queued" glyph from yesterday's no-transport drain work)
        // instead of ✗, and the message sends automatically once the
        // contact's announce echoes back through the mesh.
        if (dest.publicKey.size != 64 || dest.identityHash.isEmpty()) {
            val why = if (dest.publicKey.size != 64)
                "no public key yet — waiting for an announce"
            else
                "no identity hash yet — waiting for an announce"
            _events.tryEmit(EngineEvent.Log("msg #$msgId: 🕒 $why — requesting path"))
            sendStatus(msgId, "waiting for their announce")
            messageRepo.updateState(
                msgId,
                state = "queued",
                lastAttempt = nowMs(),
                lastError = why,
            )
            // Active pull: ask the mesh to echo the destination's
            // announce back through us. No-op when no transport is
            // attached (requestPath bails internally).
            runCatching { requestPath(dest.destHash) }
            return msgId
        }

        if (!hasAnyTransport()) {
            // Don't drop the message — the BLE / BT-Classic / TCP supervisor
            // (ReticulumService.startBle / startBtClassic / startTcp) is in
            // an exponential-backoff window (1s → 60s). Park the message
            // as "queued"; [drainQueuedOutgoing] picks it up the moment a
            // transport successfully re-attaches via [attach]. Previously
            // we marked these "failed" and the user had to retype the
            // content to retry, which felt broken when a brief RNode drop
            // ate their /users tap.
            _events.tryEmit(EngineEvent.Log("msg #$msgId: queued — no transport, will retry on reattach"))
            sendStatus(msgId, "waiting for a connection")
            messageRepo.updateState(msgId, state = "queued", lastAttempt = nowMs(), lastError = "no transport at send time")
            return msgId
        }

        return sendExistingMessage(msgId, dest, content, title, id, ourDest, imageBytes, fileAttachment, audio)
    }

    /**
     * Reactor identity hash hex for reaction aggregation keying, or
     * null when it can't be resolved. The upstream `FIELD_REACTION`
     * (`0x40`, SPEC §5.9.8) carries no sender — attribution is the
     * carrying LXMF's source identity — so resolve the source
     * destination's stored identity hash (`SHA256(public_key)[:16]`,
     * the same hex our own reactions key on, [Identity.hash]).
     *
     * Returns null (rather than falling back to the *destination* hash)
     * when the identity is unknown — e.g. a placeholder destination row
     * with no public key yet. Mixing identity and destination hashes in
     * one aggregation namespace mis-buckets the same reactor (the
     * dest-vs-identity gotcha that bit the fwdsvc); callers MUST skip
     * applying a reaction they can't attribute by identity rather than
     * key it by the wrong hash type.
     */
    internal suspend fun reactorIdentity(sourceDestHashHex: String): String? =
        destinationRepo.get(sourceDestHashHex)?.identityHash?.takeIf { it.isNotEmpty() }

    /**
     * Resolve the identity hash to attribute an inbound [reaction] to,
     * or null when it can't be safely attributed (caller then skips).
     *
     * Default attribution is the carrying LXMF's source identity
     * (§5.9.8). A re-originating relay (fwdsvc) re-signs the fanout as
     * itself and stamps the original reactor's `source_hash` in
     * FIELD_CUSTOM_DATA ([ReactionOrReply.Reaction.reactorOverride], per
     * `docs/reaction-attribution.md`).
     *
     * **Trust gate (security):** the stamp is UNAUTHENTICATED, so we
     * honor it ONLY when the reaction arrived via the same relay that
     * delivered the reacted-to message — i.e. the carrying
     * [carryingSourceHex] equals the target row's `arrivedViaDest` (the
     * symmetric check to `sendReaction`'s relay routing). Otherwise any
     * direct peer could stamp a victim's hash and forge a reaction, so
     * we ignore the stamp and attribute to the actual sender.
     *
     * The override is a `source_hash` (destination hash); like every
     * other path it's resolved through [reactorIdentity] to an IDENTITY
     * hash — we never key a reaction by a destination hash. A spoofed,
     * malformed, or unresolvable stamp falls back to the carrying
     * source's identity (which may itself be null → caller skips).
     */
    internal suspend fun resolveReactor(
        reaction: ReactionOrReply.Reaction,
        carryingSourceHex: String,
    ): String? {
        val override = reaction.reactorOverride
        if (override != null) {
            val deliveringRelay =
                messageRepo.getByMessageId(reaction.reactionTo)?.arrivedViaDest
            if (deliveringRelay != null && deliveringRelay == carryingSourceHex) {
                reactorIdentity(override)?.let { return it }
            }
            // Stamp not from the delivering relay (spoof attempt) or
            // unresolvable — ignore it; attribute to the actual source.
        }
        return reactorIdentity(carryingSourceHex)
    }

    /**
     * Send a tap-back reaction targeting [targetMessageId] (the
     * canonical LXMF message_id hex of the message being reacted to).
     *
     * Wire shape — upstream `FIELD_REACTION` (`0x40`, SPEC §5.9.8): a
     * separate empty-body LXMF whose `fields[0x40]` is an int-keyed dict
     * `{0x00: <raw 32-byte target message_id>, 0x01: <UTF-8 emoji>}`.
     * The reaction carries NO sender — attribution is THIS message's own
     * source identity, which the receiver resolves from our `source_hash`
     * (see [reactorIdentity]). Replaces the pre-1.0.0 legacy `fields[16]`
     * string-keyed `{reaction_to, emoji, sender}` shape, which we no
     * longer emit or parse (the legacy forms were removed from SPEC §5.9
     * on 2026-06-19 — the spec is the authority, we don't track other
     * clients). Receivers aggregate this into their copy of the target
     * row's `reactionsJson`
     * and do NOT render the reaction itself as a bubble. The sender does
     * the same merge locally for immediate visual feedback so the user
     * sees their own reaction without waiting for a round-trip.
     *
     * Returns the row id of the shadow StoredMessage row that
     * carries the reaction's delivery state. The conversation view
     * filters `direction = "outgoing-reaction"` rows out of the
     * bubble list — they exist only for the delivery state machine.
     * Audit reference: 2026-05-13 reactions + replies feature.
     */
    // @Throws — `error("Unknown destination ...")` raises
    // IllegalStateException when the user reacts to a message whose
    // contact row was deleted out from under them. Same K/N bridge
    // policy as sendLxmfMessage just below.
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    suspend fun sendReaction(
        destinationHash: String,
        targetMessageId: String,
        emoji: String,
    ): Long {
        val id = ensureIdentity()
        val ourDest = ourDestHash()

        // Apply locally first so the user's own reaction appears
        // immediately on their UI. Same dedup as the inbound path
        // (idempotent on repeated taps of the same emoji).
        messageRepo.applyReaction(targetMessageId, emoji, id.hash!!.toHex())

        // v1.1.38 — relay-aware routing. If the target message arrived
        // via a relay (fwdsvc fanout case, tagged with arrivedViaDest at
        // receive time by [handleLinkLxmf]), route the reaction through
        // the relay's destination so it reaches the whole group instead
        // of egressing direct to the original sender (who is one of
        // many group members, not the message router). Falls back to
        // the caller-supplied destinationHash when the target row has
        // no relay tag — that's the 1:1 chat case where the message's
        // source IS the conversation peer. Audit reference: 2026-05-14
        // routing fix (fwdsvc agent verified reactions never reached
        // the relay because the LXMF egressed direct to BlueP).
        val targetRow = messageRepo.getByMessageId(targetMessageId)
        val effectiveDestHash = targetRow?.arrivedViaDest ?: destinationHash
        val dest = destinationRepo.get(effectiveDestHash)
            ?: error("Unknown destination $effectiveDestHash")
        if (effectiveDestHash != destinationHash) {
            _events.tryEmit(EngineEvent.Log(
                "reaction → relay $effectiveDestHash (target row was tagged arrivedViaDest; original peer was $destinationHash)"
            ))
        }

        // Shadow row tracks delivery state for the reaction-send.
        // direction="outgoing-reaction" so the conversation list
        // filters it out of the bubble feed. content is empty.
        val msgId = messageRepo.save(StoredMessage(
            contactHash = destinationHash,
            direction = "outgoing-reaction",
            content = "",
            title = "",
            timestamp = nowMs(),
            state = "pending",
            attempts = 0,
            lastAttempt = nowMs(),
        ))

        if (dest.publicKey.size != 64 || dest.identityHash.isEmpty()) {
            messageRepo.updateState(msgId, state = "failed",
                lastError = "no public key yet — can't send reaction")
            return msgId
        }
        if (!hasAnyTransport()) {
            messageRepo.updateState(msgId, state = "queued",
                lastError = "no transport at reaction time")
            return msgId
        }

        // Wire the reaction body via the same delivery machinery as a
        // normal message: an empty-body LXMF carrying the upstream
        // FIELD_REACTION (0x40, SPEC §5.9.8) int-keyed dict
        // {0x00: <raw 32-byte target message_id>, 0x01: <UTF-8 emoji>}.
        // No sender — attribution is our own source identity, resolved
        // by the receiver. Integer keys encode as msgpack ints (same as
        // the 0x30 reply path). targetMessageId is the canonical §5.5
        // message_id hex; decode back to the raw 32 wire bytes.
        val targetIdBytes = runCatching {
            targetMessageId.hexBytesOrThrow("targetMessageId", expectedLen = 32)
        }.getOrElse {
            messageRepo.updateState(msgId, state = "failed",
                lastError = "reaction target id malformed: ${it.message}")
            return msgId
        }
        val reactionFields: Map<Any?, Any?> = mapOf(
            0x40 to mapOf<Any?, Any?>(
                0x00 to targetIdBytes,
                0x01 to emoji.encodeToByteArray(),
            ),
        )
        // Re-using sendExistingMessage requires we pass fields
        // through, which we don't today — content / title are
        // the only payload knobs. For reactions we ride the
        // link-delivery path directly via tryDeliverOverLink
        // since reactions are tiny (a few hundred bytes) and
        // never benefit from Resource framing.
        val ok = tryDeliverOverLink(
            msgId = msgId,
            dest = dest,
            content = "",
            title = "",
            id = id,
            ourDest = ourDest,
            imageBytes = null,
            extraFields = reactionFields,
        )
        if (!ok) {
            // Opportunistic fallback isn't ideal for reactions (no
            // Resource needed anyway, but no link means no delivery
            // proof either). Mark as sent locally; user's own
            // reaction is already applied to the target row.
            messageRepo.updateState(msgId, state = "failed",
                lastError = "link delivery failed — reaction not delivered")
        }
        return msgId
    }

    /**
     * Send body for [sendMessage] and [drainQueuedOutgoing] — operates on
     * an already-persisted [StoredMessage] row (no new save). Runs the
     * announce-refresh → link-delivery → opportunistic-fallback → retry
     * loop. Returns the same [msgId] for the caller's convenience.
     *
     * [imageBytes] is the optional 10–20 KB image payload to deliver as
     * LXMF FIELD_IMAGE via a Resource on the link path. The opportunistic
     * fallback ignores it (MTU doesn't fit) — see [sendMessage] kdoc.
     */
    private suspend fun sendExistingMessage(
        msgId: Long,
        dest: io.github.thatsfguy.reticulum.store.StoredDestination,
        content: String,
        title: String,
        id: Identity,
        ourDest: ByteArray,
        imageBytes: ByteArray? = null,
        fileAttachment: LxmfFileAttachment? = null,
        audio: LxmfAudio? = null,
    ): Long {
        val roundTrip = roundTripFor(dest.hash)
        if (!LxmfRetrySchedule.isSlow(roundTrip)) {
            cancellableSend(msgId) {
                sendExistingMessageNow(msgId, dest, content, title, id, ourDest, imageBytes, fileAttachment, audio, null)
            }
            return msgId
        }
        val destGate = slowDestGate(dest.hash)
        // Call with destGate held. The release sits outside the
        // cancellable part, so a cancelled send still frees the gate.
        suspend fun gated(): Long {
            val ticket = SlowPathTicket(destGate)
            try {
                cancellableSend(msgId) {
                    sendExistingMessageNow(msgId, dest, content, title, id, ourDest, imageBytes, fileAttachment, audio, ticket)
                }
                return msgId
            } finally {
                if (!ticket.handedOff) ticket.release()
            }
        }
        if (destGate.tryLock()) return gated()
        // SPEC §7.1 / flows/lxmf-outbound-retry.md "Slow paths": an
        // earlier message to this destination is unfinished. Hold this
        // one in the engine's scope (not the caller's, which may be a
        // screen) and return; the row stays pending until its turn.
        _events.tryEmit(EngineEvent.Log(
            "msg #$msgId: held — an earlier message to this destination is still in progress (round trip ${roundTrip.toInt()} s)"
        ))
        sendStatus(msgId, "waiting for the previous message")
        // Registered while it waits, so deleting a held message takes
        // it out of the line instead of sending it later.
        val held = scope.launch(start = CoroutineStart.LAZY) {
            destGate.lock()
            runCatching { gated() }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                _events.tryEmit(EngineEvent.Log("msg #$msgId: held send threw: ${it.message}"))
                messageRepo.updateState(msgId, state = "failed", lastAttempt = nowMs(), lastError = it.message ?: "send error")
            }
        }
        registerSend(msgId, held)
        held.invokeOnCompletion { scope.launch { unregisterSend(msgId, held) } }
        held.start()
        return msgId
    }

    private suspend fun sendExistingMessageNow(
        msgId: Long,
        dest: io.github.thatsfguy.reticulum.store.StoredDestination,
        content: String,
        title: String,
        id: Identity,
        ourDest: ByteArray,
        imageBytes: ByteArray? = null,
        /** Optional outbound file attachment — delivered over the link
         *  Resource path like [imageBytes], dropped on the opportunistic
         *  fallback. Mutually exclusive with [imageBytes] in v1. */
        fileAttachment: LxmfFileAttachment? = null,
        /** Optional outbound audio clip — delivered over the link Resource
         *  path like [fileAttachment], dropped on the opportunistic
         *  fallback. */
        audio: LxmfAudio? = null,
        /** Held slow-path slot, or null on a fast path. */
        slowPathTicket: SlowPathTicket?,
    ): Long {
        // v1.1.38 — relay-aware routing for replies. If this row is a
        // reply (replyToMessageId set) and the target arrived via a
        // relay (arrivedViaDest set at receive time), egress through
        // the relay's destination so the reply reaches the whole
        // group via fanout instead of going direct to the original
        // sender. Same logic as sendReaction. Falls back to the
        // passed-in `dest` for normal (non-reply) sends and for
        // replies whose target wasn't relayed (1:1 chats). Audit
        // reference: 2026-05-14 routing fix.
        val incomingRow = messageRepo.getById(msgId)
        val replyTargetRow = incomingRow?.replyToMessageId
            ?.let { messageRepo.getByMessageId(it) }
        val relayDestHash = replyTargetRow?.arrivedViaDest
        val effectiveDest = if (relayDestHash != null && relayDestHash != dest.hash) {
            val relayRow = destinationRepo.get(relayDestHash)
            if (relayRow != null) {
                _events.tryEmit(EngineEvent.Log(
                    "msg #$msgId: reply → relay $relayDestHash (target tagged arrivedViaDest; original peer was ${dest.hash})"
                ))
                relayRow
            } else {
                _events.tryEmit(EngineEvent.Log(
                    "msg #$msgId: reply target tagged arrivedViaDest=$relayDestHash but relay destination not in our table — falling back to direct ${dest.hash}"
                ))
                dest
            }
        } else dest
        // A var because the opportunistic fallback below swaps in the
        // route and key the path reply just delivered.
        @Suppress("NAME_SHADOWING")
        var dest = effectiveDest
        val destinationHash = dest.hash

        // Tap-Send timestamp from the row we saved up front in
        // sendMessage. Use this for the LXMF wire timestamp instead
        // of nowMs() at pack time so the recipient's conversation
        // view sorts messages by when the user actually TAPPED SEND,
        // not by how long link establishment + retry took. Without
        // this, two messages composed seconds apart can land out of
        // order on the recipient if the second had a faster link
        // (e.g. cached link reuse) than the first (link establishment
        // from scratch + retries). Falls back to nowMs() if the row
        // was deleted between save() and here — defensive only;
        // shouldn't happen in practice.
        val savedRow = messageRepo.getById(msgId)
        val tapSendMs = savedRow?.timestamp ?: nowMs()
        val tapSendSeconds = tapSendMs / 1000.0
        // Reply-to target, populated by sendMessage when the user
        // composed in "replying to" mode. Both the opportunistic and
        // link send paths emit the upstream FIELD_REPLY_TO (0x30, SPEC
        // §5.9.9) so a recipient renders the quote preview at the top of
        // the bubble. Audit reference: 2026-05-13 reactions + replies
        // feature.
        val replyToMessageId = savedRow?.replyToMessageId
        // Upstream wire shape — `fields[0x30] = <raw 32-byte
        // message_id>` (SPEC §5.9.9). We omit the optional
        // FIELD_REPLY_QUOTE (0x31) UTF-8 quote: §5.9.9 marks it optional
        // and SHOULD-omit on airtime-constrained links (this is a LoRa
        // app), and the receiver resolves the quote locally by hash. A
        // peer that doesn't recognise 0x30 simply renders the reply as a
        // normal message — the way unknown LXMF fields degrade.
        val replyFields: Map<Any?, Any?> = if (replyToMessageId != null) {
            runCatching {
                val hashBytes = replyToMessageId.hexBytesOrThrow(
                    "replyToMessageId", expectedLen = 32
                )
                mapOf<Any?, Any?>(0x30 to hashBytes)
            }.getOrElse {
                // Defensive: should never happen because the column
                // is populated by our own engine code with a known-
                // 32-byte hex, but a malformed manual row in the DB
                // shouldn't kill the send.
                _events.tryEmit(EngineEvent.Log(
                    "reply_to hex malformed, sending without reply field: ${it.message}"
                ))
                emptyMap()
            }
        } else emptyMap()

        // Refresh fwdsvc-shaped peers' view of our destination BEFORE we
        // try to deliver. The recipient may need to send its reply via a
        // fresh initiator-side link (its `ActiveTo(our_hash)` won't match
        // the responder-side link we established for the outbound), which
        // requires its `Recall(our_hash)` to return our current public key
        // and TransportID. Without a recent re-announce, an aging
        // delivery-side cache silently drops the outbound and our
        // initiator-side link delivery proof comes back without a reply
        // ever following.
        //
        // RF-ONLY: TCP hubs rate-limit announces (announce_rate_target)
        // and penalize frequent announcers, so bursting one before every
        // message would get us down-prioritised on the internet fabric —
        // there we rely on the periodic hourly announce instead. On RF
        // there's no transport node enforcing limits, so we top up the
        // return path here, throttled per-kind to one re-announce per
        // REANNOUNCE_BEFORE_SEND_RF_MS (10 min) to avoid airtime spam in
        // an active back-and-forth.
        val now = nowMs()
        for (kind in transports.keys.toList().filter { isRfKind(it) }) {
            val last = lastAnnounceByKind[kind] ?: 0L
            if (last == 0L || now - last > REANNOUNCE_BEFORE_SEND_RF_MS) {
                runCatching { sendAnnounceOn(kind) }.onFailure {
                    _events.tryEmit(EngineEvent.Log(
                        "msg #$msgId: pre-send re-announce on $kind failed: ${it.message} (continuing)"
                    ))
                }
            }
        }

        // Path 1 — Link delivery. Returns true if we got a per-packet
        // proof (or a CTX_RESOURCE_PRF when imageBytes != null), false if
        // establishment or the proof timed out.
        val deliveredViaLink = runCatching {
            // Pass replyFields through so the LXMF body carries
            // FIELD_REPLY_TO (0x30) when this row is a reply. Merged
            // with the image field inside tryDeliverOverLink's existing
            // fields-merge logic.
            tryDeliverOverLink(
                slowPathTicket = slowPathTicket,
                msgId = msgId,
                dest = dest,
                content = content,
                title = title,
                id = id,
                ourDest = ourDest,
                imageBytes = imageBytes,
                fileAttachment = fileAttachment,
                audio = audio,
                extraFields = replyFields,
            )
        }.onFailure {
            currentCoroutineContext().ensureActive()
            _events.tryEmit(EngineEvent.Log(
                "msg #$msgId: link delivery threw (${it::class.simpleName}: ${it.message}) — falling back to opportunistic"
            ))
        }.getOrDefault(false)

        if (deliveredViaLink) return msgId

        // Image attached but the link path failed → mark the row with
        // the IMAGE_DROPPED_MARKER prefix in lastError BEFORE the
        // opportunistic send fires. Opportunistic strips imageBytes
        // (no room in a single 360 B packet), so the recipient gets
        // text only. When the PROOF eventually lands and the state
        // flips to "delivered", lastError is preserved (partial-update
        // semantics — passing null leaves the column unchanged), so
        // the bubble renderer can spot the marker and surface a "⚠
        // image not delivered" indicator next to the ✓.
        //
        // Without this, the user sees ~90 s of spinner (post the
        // shorter image-mode retry budget in tryDeliverOverLink) and
        // then a clean ✓ — falsely implying the image arrived.
        if (imageBytes != null) {
            _events.tryEmit(EngineEvent.Log(
                "msg #$msgId: ⚠ image (${imageBytes.size} B) dropped — link failed, opportunistic fallback is text-only"
            ))
            messageRepo.updateState(
                msgId,
                lastError = IMAGE_DROPPED_MARKER + "link establishment failed; only the text content was delivered",
            )
        } else if (fileAttachment != null) {
            // Same partial-delivery marker for a file attachment — the
            // opportunistic fallback can't carry it either.
            _events.tryEmit(EngineEvent.Log(
                "msg #$msgId: ⚠ file (${fileAttachment.bytes.size} B) dropped — link failed, opportunistic fallback is text-only"
            ))
            messageRepo.updateState(
                msgId,
                lastError = FILE_DROPPED_MARKER + "link establishment failed; only the text content was delivered",
            )
        } else if (audio != null) {
            // Same for a voice clip. This is also the group/forwarding-
            // service case: a Resource is point-to-point and can't fan out
            // through the relay, so the clip silently fell off without this
            // marker — text-only got through.
            _events.tryEmit(EngineEvent.Log(
                "msg #$msgId: ⚠ voice clip (${audio.bytes.size} B) dropped — link failed, opportunistic/relay fallback is text-only"
            ))
            messageRepo.updateState(
                msgId,
                lastError = AUDIO_DROPPED_MARKER + "link establishment failed; only the text content was delivered",
            )
        }

        // Path 2 — Opportunistic fallback. Original pre-v0.1.89 flow:
        // pack + Token-encrypt to recipient's pub key, broadcast as
        // CTX_NONE DATA, run the §7.1 opportunistic retry loop.
        //
        // Refresh first, before anything is packed: the packet fixes its
        // next hop (SPEC §2.3) and the recipient's ratchet key, and the
        // link attempts above may have run for minutes. The path request
        // matters on its own too: without it, opportunistic DATA sent to
        // a destination whose path has aged out on the local rnsd
        // silently fails — the rnsd has nowhere to forward it.
        _events.tryEmit(EngineEvent.Log("msg #$msgId: requesting path to $destinationHash"))
        sendStatus(msgId, "finding a route")
        dest = refreshRouteBeforeLink(dest, PathRefresh.LXMF)

        // SPEC §5.7 stamp — compute PoW if the recipient's announce
        // advertised a stamp_cost. Sideband 1.x defaults to dropping
        // unstamped inbound at the application layer. extractStampCost
        // returns null when no stamp is required, or 1..254 when one
        // is. The PoW happens on the engine's own dispatcher (which is
        // already a coroutine context — sendMessage is a suspend fun);
        // for typical cost ≤ 12 this completes in well under a second,
        // higher costs degrade gracefully and refuse via
        // LxmfStamp.MAX_TARGET_COST.
        val stampCost = runCatching {
            destAppDataBytes(dest)?.let { io.github.thatsfguy.reticulum.announce.extractStampCost(it) }
        }.getOrNull()
        val plaintext = packLxmfWithOptionalStamp(
            sourceIdentity   = id,
            destHash         = dest.destHash,
            sourceHash       = ourDest,
            title            = title,
            content          = content,
            // Tap-Send timestamp from the local StoredMessage row so
            // the recipient's ORDER BY timestamp sort matches the
            // order the user actually pressed Send in. See the
            // top of sendExistingMessage for the full rationale.
            timestampSeconds = tapSendSeconds,
            // replyFields carries FIELD_REPLY_TO (0x30) when this is a
            // reply. Empty for non-reply opportunistic sends — keeps the
            // wire form identical to pre-1.1.34.
            fields           = replyFields,
            stampCost        = stampCost,
            msgId            = msgId,
        )
        // Persist the canonical LXMF message_id on this row so
        // future inbound reactions / replies that target it can
        // find it via getByMessageId. Same SHA-256 the receiver
        // will compute on its end (deterministic from the 4-element
        // packed payload), so reactions land on the right row.
        val packed4Opp = io.github.thatsfguy.reticulum.codec.MessagePack.encode(
            listOf(
                tapSendSeconds,
                title.encodeToByteArray(),
                content.encodeToByteArray(),
                replyFields,
            )
        )
        val messageIdHexOpp = io.github.thatsfguy.reticulum.lxmf.LxmfStamp
            .computeMessageId(dest.destHash, ourDest, packed4Opp, crypto).toHex()
        messageRepo.setMessageId(msgId, messageIdHexOpp)
        val recipientEncPub = dest.ratchetPub ?: dest.publicKey.copyOfRange(0, 32)
        val recipientIdHash = dest.identityHash.hexBytesOrThrow("identityHash", expectedLen = 16)
        val keyKind = if (dest.ratchetPub != null) "ratchet" else "long-term"
        val seenAgeMin = (nowMs() - dest.lastSeen) / 60_000
        _events.tryEmit(EngineEvent.Log(
            "→ encrypting to ${destinationHash.take(16)}… via $keyKind key (peer last seen ${seenAgeMin}m ago, ${dest.hopCount} hops)"
        ))
        val token = tokenCrypto.encrypt(plaintext, recipientEncPub, recipientIdHash)
        // §2.3 originator HEADER_1→HEADER_2 conversion. When the path
        // to the destination is via a transit relay (hopCount > 1) and
        // we know that relay's transport_id, we MUST emit HEADER_2 with
        // the relay as transport_id. Upstream RNS/Transport.py:1497
        // forwards inbound DATA only when transport_id != None; HEADER_1
        // DATA addressed to a non-locally-attached destination is added
        // to the dedup hashlist and silently dropped. Verified 2026-05-03
        // by reading RNS 1.2.0 source after offline replay-decrypt
        // confirmed our outbound crypto was correct end-to-end.
        // The header is rebuilt from the newest route on every send (a
        // rediscovery can move the next hop); the token, and so the
        // packet hash the proof is matched on, stays the same — HEADER_2's
        // transport_id is outside the hashable part (SPEC §2.3 / §6.5.3).
        fun buildOpportunistic(route: io.github.thatsfguy.reticulum.store.StoredDestination): ByteArray {
            val useHeader2 = route.hopCount > 1 && nextHopFor(route) != null
            if (useHeader2) {
                _events.tryEmit(EngineEvent.Log(
                    "  → using HEADER_2 (hops=${route.hopCount}, transport_id=${nextHopFor(route)?.toHex()})"
                ))
            }
            return buildPacket(
                headerType = if (useHeader2) HEADER_2 else HEADER_1,
                transportType = if (useHeader2) TRANSPORT_TRANSPORT else TRANSPORT_BROADCAST,
                destType = DEST_SINGLE,
                packetType = PACKET_DATA,
                destHash = route.destHash,
                transportId = if (useHeader2) nextHopFor(route) else null,
                context = CTX_NONE,
                payload = token,
            )
        }
        val packet = buildOpportunistic(dest)
        // SPEC §4.5 (Packet.pack): a packet over Reticulum.MTU is never
        // emitted. An RNode or any LoRa hop drops it, so retrying only
        // burns five waits for a proof that can't come. Upstream LXMF
        // sends a body this size over a link only, and fails the
        // message when the link fails; do the same.
        if (packet.size > MTU) {
            _events.tryEmit(EngineEvent.Log(
                "msg #$msgId: ✗ ${packet.size}B exceeds the ${MTU}B MTU — too long to send without a link"
            ))
            messageRepo.updateState(
                msgId, state = "failed", lastAttempt = nowMs(),
                lastError = "Too long to send without a link; the link to this contact failed",
            )
            return msgId
        }
        // Pre-compute the FULL packet hash and store it as 64 hex
        // chars so the PROOF handler can both (a) match the inbound
        // proof's truncated 16-byte dest_hash via prefix lookup, AND
        // (b) verify the Ed25519 signature in the proof body against
        // the full 32-byte hash (§6.5.5). Pre-v1.1.22 we stored only
        // the 32-char truncated form, which let the matching path
        // work but left the security verification impossible — the
        // full hash needed for Ed25519_verify wasn't reconstructible
        // from the stored truncation. Forged proofs from any on-path
        // observer could flip our state to "delivered" silently.
        //
        // The database queries `WHERE packetHash LIKE :hash || '%'`
        // so both 32-char (legacy pre-v1.1.22 rows) and 64-char (new)
        // forms continue to match. Legacy rows skip sig verification;
        // the row updates to a verified state organically as new
        // sends replace the old.
        val outgoingFullHashHex = runCatching {
            val self = parsePacket(packet) ?: error("self-parse failed")
            computePacketFullHash(self, crypto).toHex()
        }.getOrNull()

        outgoingFullHashHex?.let {
            messageRepo.updateState(msgId, packetHash = it)
        }
        val outgoingTruncHashHex = outgoingFullHashHex?.take(32)

        _events.tryEmit(EngineEvent.Log("msg #$msgId: sending opportunistic (${packet.size}B)"))
        sendStatus(msgId, "sending without a link")
        runCatching { sendToDestination(dest.hash, packet) }.onFailure {
            _events.tryEmit(EngineEvent.Log("msg #$msgId: ✗ send threw: ${it::class.simpleName}: ${it.message}"))
            messageRepo.updateState(msgId, state = "failed", lastAttempt = nowMs(), lastError = it.message ?: "send error")
            return msgId
        }
        messageRepo.updateState(msgId, state = "sent", attempts = 1, lastAttempt = nowMs())
        outgoingTruncHashHex?.let { _events.tryEmit(EngineEvent.Log("→ data $it (msg #$msgId)")) }

        // SPEC §7.1 / flows/lxmf-outbound-retry.md, OPPORTUNISTIC branch
        // (LXMF 1.3.2 process_outbound). Every "action" — a send or a
        // rediscovery — counts. The wait after a send is max(10, rtt) +
        // jitter; the attempt limit is 5, or max(3, round(50 / rtt)) on
        // a slow path, recomputed at each schedule. On the third action,
        // if the first two went out on a known path with no proof, drop
        // the path and rediscover it. After limit + 1 actions the message
        // fails once the last wait is over. A proof landing at any point,
        // even after "failed", still marks it delivered (handlePacket).
        slowPathTicket?.handedOff = true
        scope.launch {
            try {
                var actions = 1
                var roundTrip = roundTripFor(dest.hash)
                var limit = LxmfRetrySchedule.attemptLimit(roundTrip)
                var waitMs = lxmfDeliveryWaitMs(roundTrip)
                var route = dest
                _events.tryEmit(EngineEvent.Log(
                    "msg #$msgId: awaiting proof (rtt ${roundTrip.toInt()} s, up to $limit attempts)"
                ))
                sendStatus(msgId, "waiting for a receipt")
                while (true) {
                    // Wait out the schedule, ending early on delivery.
                    // Counted in delay() steps, not against nowMs(), so a
                    // wall-clock jump can't stretch or skip the wait.
                    var remainingMs = waitMs
                    while (remainingMs > 0) {
                        val st = messageRepo.getById(msgId)?.state ?: return@launch
                        if (st == "delivered") {
                            _events.tryEmit(EngineEvent.Log("msg #$msgId: ✓ delivered"))
                            return@launch
                        }
                        if (st == "failed") return@launch
                        val step = minOf(1_000L, remainingMs)
                        delay(step)
                        remainingMs -= step
                    }
                    val current = messageRepo.getById(msgId) ?: return@launch
                    if (current.state == "delivered") {
                        _events.tryEmit(EngineEvent.Log("msg #$msgId: ✓ delivered"))
                        return@launch
                    }
                    if (current.state == "failed") return@launch
                    if (actions > limit) {
                        messageRepo.updateState(msgId, state = "failed", lastError = "no proof after $actions attempts")
                        _events.tryEmit(EngineEvent.Log("msg #$msgId: ✗ failed — no proof after $actions attempts"))
                        return@launch
                    }
                    if (!hasAnyTransport()) {
                        // ALL transports detached since the last send.
                        // Without this the send is a silent no-op and the
                        // row would sit on "sent" forever.
                        _events.tryEmit(EngineEvent.Log("msg #$msgId: ✗ no transport at attempt ${actions + 1} (all transports detached)"))
                        messageRepo.updateState(
                            msgId,
                            state = "failed",
                            lastAttempt = nowMs(),
                            lastError = "no transport at attempt ${actions + 1}",
                        )
                        return@launch
                    }
                    actions++
                    if (actions == 3) {
                        _events.tryEmit(EngineEvent.Log("msg #$msgId: attempt $actions/${limit + 1} — no proof on this path, rediscovering it"))
                        sendStatus(msgId, "no receipt · finding a new route")
                        // Waits for the reply (cut short when it lands),
                        // like upstream's awaiting_path wait.
                        route = refreshRouteBeforeLink(route, PathRefresh.REDISCOVER)
                        roundTrip = LxmfRetrySchedule.mediumPathTimeoutS(lowestBitrate())
                        limit = LxmfRetrySchedule.attemptLimit(roundTrip)
                        // The refresh above already waited for the reply.
                        waitMs = 0L
                        continue
                    }
                    route = destinationRepo.get(dest.hash)?.takeIf { it.publicKey.size == 64 } ?: route
                    // limit + 1 sends in all (see the schedule above), so
                    // count out of that: the last is "6/6", not "6/5".
                    _events.tryEmit(EngineEvent.Log("msg #$msgId: retry $actions/${limit + 1} (no proof yet)"))
                    sendStatus(msgId, "no receipt · resending${trySuffix(actions, limit + 1)}")
                    // A new route can add a HEADER_2 transport_id (16 B);
                    // never emit past the MTU (§4.5).
                    runCatching {
                        val retryPacket = buildOpportunistic(route)
                        check(retryPacket.size <= MTU) { "${retryPacket.size}B exceeds the ${MTU}B MTU" }
                        sendToDestination(dest.hash, retryPacket)
                    }
                        .onSuccess { messageRepo.updateState(msgId, attempts = actions, lastAttempt = nowMs()) }
                        .onFailure {
                            _events.tryEmit(EngineEvent.Log("msg #$msgId: ✗ retry $actions threw: ${it::class.simpleName}: ${it.message}"))
                            messageRepo.updateState(msgId, lastError = it.message ?: "send error")
                        }
                    roundTrip = roundTripFor(dest.hash)
                    limit = LxmfRetrySchedule.attemptLimit(roundTrip)
                    waitMs = lxmfDeliveryWaitMs(roundTrip)
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
            } finally {
                slowPathTicket?.release()
            }
        }
        return msgId
    }

    /** The sort key for an incoming message from [contactHash]. */
    private suspend fun incomingSortTimestamp(contactHash: String, senderSeconds: Double): Long =
        keepAfterRecentSend(
            receivedMs = correctClocklessTimestamp(senderSeconds, nowMs()),
            latestSentMs = messageRepo.latestOutgoingTimestamp(contactHash),
        )

    /**
     * Attempt link-delivered LXMF send (Sideband parity). Returns true
     * if we got a per-packet PROOF back from the responder (= confirmed
     * delivered), false on any failure (timeout, link rejected, no
     * transport at the right moment, etc.) so [sendMessage] can fall
     * back to the opportunistic path.
     *
     * Implementation:
     *   1. Try to reuse a cached ACTIVE link from [lxmfLinks].
     *   2. Otherwise establish a fresh link: createInitiator →
     *      LINKREQUEST broadcast → awaitProof.
     *   3. Build link-LXMF body (dest_hash || source_hash || sig ||
     *      msgpack), send via [LinkSession.sendDataAndAwaitProof].
     *   4. On per-packet PROOF: mark message delivered, cache the
     *      link for the next message to this dest.
     *
     * Wire shape mirrors what we already accept on the responder side
     * in [ResponderLinkSession.handleData] / [unpackLinkMessage], so
     * any RNS receiver that handles inbound link-delivered LXMF will
     * decrypt + parse + verify-sig correctly.
     */
    private suspend fun tryDeliverOverLink(
        /** Held slow-path slot: the transmission runs inside its
         *  [SlowPathTicket.inFlight]. Null on a fast path. */
        slowPathTicket: SlowPathTicket? = null,
        msgId: Long,
        dest: io.github.thatsfguy.reticulum.store.StoredDestination,
        content: String,
        title: String,
        id: Identity,
        ourDest: ByteArray,
        imageBytes: ByteArray? = null,
        /** Optional outbound file attachment — LXMF
         *  `FIELD_FILE_ATTACHMENTS` (key 5). Mutually exclusive with
         *  [imageBytes] in v1 (the UI attaches one or the other). */
        fileAttachment: LxmfFileAttachment? = null,
        /** Optional outbound audio clip — LXMF `FIELD_AUDIO` (key 7). */
        audio: LxmfAudio? = null,
        /** Caller-supplied LXMF fields to merge on top of the
         *  image-field map. Used by `sendReaction` to inject
         *  FIELD_REACTION (0x40) and by the reply path to inject
         *  FIELD_REPLY_TO (0x30) alongside the normal envelope. Empty
         *  by default — no behavior change for text + image sends. */
        extraFields: Map<Any?, Any?> = emptyMap(),
    ): Boolean {
        // Tap-Send timestamp from the saved row — see the matching
        // comment at the top of sendExistingMessage. Without this,
        // link establishment latency (up to 50s in the 5× retry @
        // 10s loop) shifts the LXMF wire timestamp far enough later
        // than tap-Send time that two messages composed in order can
        // arrive out of order on the recipient if a later message
        // had a faster link than an earlier one.
        val tapSendMs = messageRepo.getById(msgId)?.timestamp ?: nowMs()
        val tapSendSeconds = tapSendMs / 1000.0

        val dataProofTimeout = proofTimeoutForHops(dest.hopCount)
        // Resource sends wait idle-based, not for a fixed total: the
        // window restarts on every RESOURCE_REQ (see the call site and
        // LinkSession.sendResource). The old total — max(proof timeout
        // × 8, parts × 5 s) — was unmeetable over 3 LoRa hops, where a
        // part takes ~11.5 s: an 18 KB image needs ~460 s and was
        // cancelled at 360 s while still moving (#71).

        val imageField: Map<Any?, Any?> = if (imageBytes != null) {
            // LXMF FIELD_IMAGE = integer key 6. The VALUE is a 2-element
            // msgpack list: `[extension_string, bytes]`, NOT bare bytes.
            //
            // Verified 2026-05-13 against Sideband sbapp/main.py:2192
            // (`image = ["webp", buf.getvalue()]` — sender) and
            // sbapp/ui/messages.py:814
            // (`CoreImage(io.BytesIO(image_field[1]), ext=image_field[0])`
            //  — receiver). Sideband indexes [0] for the file extension
            // and [1] for the bytes; sending bare bytes was the v1.1.15-16
            // bug that worked mobile-to-mobile (both ends agreed on the
            // wrong format) but failed mobile-to-Sideband.
            //
            // Phase 2 compresses to JPEG, so the extension is `"jpg"`. If
            // we ever ladder down to WebP for size, change the literal
            // here to match — the extension string is purely metadata
            // for the receiver's image-decoder lookup, never compared
            // byte-for-byte by the protocol layer.
            mapOf<Any?, Any?>(6 to listOf("jpg", imageBytes))
        } else emptyMap()
        // LXMF FIELD_FILE_ATTACHMENTS (key 5) — see fileAttachmentField.
        val fileField: Map<Any?, Any?> =
            if (fileAttachment != null) fileAttachmentField(fileAttachment) else emptyMap()
        // LXMF FIELD_AUDIO (key 7) — see audioField.
        val audioFieldMap: Map<Any?, Any?> =
            if (audio != null) audioField(audio) else emptyMap()
        // Merge the image / file fields, then caller-supplied extra
        // fields (reactions, replies) on top. Caller wins on key
        // collision — by design, a reaction message has empty content
        // and carries no attachment so there's no real collision.
        val fields: Map<Any?, Any?> = imageField + fileField + audioFieldMap + extraFields

        // SPEC §5.7 stamp — compute on link-delivered path too so
        // Sideband 1.x recipients don't drop the message for missing
        // PoW. Same workblock + search as the opportunistic path but
        // computed over the link-LXMF message_id (dest_hash || src ||
        // packed_4_element_payload). When dest has no stamp_cost
        // advertised (most non-Sideband peers), stampCost is null and
        // packMessage emits the 4-element form unchanged.
        val stampCost = runCatching {
            destAppDataBytes(dest)?.let { io.github.thatsfguy.reticulum.announce.extractStampCost(it) }
        }.getOrNull()
        val stamp = if (stampCost != null) {
            computeOutboundStamp(
                destHash    = dest.destHash,
                sourceHash  = ourDest,
                // Same tap-Send timestamp as packLinkMessage below
                // — the stamp's workblock is derived from the
                // message_id which is in turn derived from
                // timestamp + payload, so the stamp MUST be
                // computed over the same timestamp the wire
                // body carries or the recipient's stamp
                // verification fails.
                timestampS  = tapSendSeconds,
                title       = title,
                content     = content,
                fields      = fields,
                stampCost   = stampCost,
                msgId       = msgId,
            )
        } else null

        val linkBody = io.github.thatsfguy.reticulum.lxmf.packLinkMessage(
            sourceIdentity   = id,
            destHash         = dest.destHash,
            sourceHash       = ourDest,
            title            = title,
            content          = content,
            timestampSeconds = tapSendSeconds,
            fields           = fields,
            crypto           = crypto,
            stamp            = stamp,
        )
        // Same message_id persistence as the opportunistic-path
        // twin — needed so inbound reactions / replies from the
        // recipient can target this row by its canonical message_id.
        val packed4Link = io.github.thatsfguy.reticulum.codec.MessagePack.encode(
            listOf(
                tapSendSeconds,
                title.encodeToByteArray(),
                content.encodeToByteArray(),
                fields,
            )
        )
        val messageIdHexLink = io.github.thatsfguy.reticulum.lxmf.LxmfStamp
            .computeMessageId(dest.destHash, ourDest, packed4Link, crypto).toHex()
        messageRepo.setMessageId(msgId, messageIdHexLink)

        // Sideband-style retry loop. LXMF.LXMRouter retries the whole
        // link-establishment-plus-data-send cycle up to
        // MAX_DELIVERY_ATTEMPTS=5 with DELIVERY_RETRY_WAIT=10s between
        // attempts. The collision resilience comes from sheer repetition:
        // if a single LINKREQUEST or LRPROOF is lost to LoRa half-duplex
        // contention, the next attempt 10s later almost always gets
        // through. Pre-fix we attempted ONCE and dropped to opportunistic
        // on any failure, losing the link reuse + integrity-check + UX
        // signal that link delivery provides.
        //
        // Attachment-bearing sends (image OR file) use a tighter
        // [IMAGE_LINK_MAX_ATTEMPTS] budget (=2). Opportunistic fallback
        // can't carry an attachment — the single-packet MTU is ~360 B
        // — so burning the full 5 × 45s = 4m30s before discovering it
        // won't go was the dominant cause of the v1.1.15 "image sending
        // is slow" tester report. 2 attempts ≈ 100 s gives one retry
        // window for a transient LoRa collision and bails fast on a
        // genuinely unreachable destination. Text-only sends still get
        // the full 5-attempt budget because their opportunistic fallback
        // DOES deliver.
        val hasAttachment = imageBytes != null || fileAttachment != null || audio != null
        //
        // SPEC §7.1 / flows/lxmf-outbound-retry.md DIRECT branch: upstream
        // builds at most `limit − 1` links (4 on a fast path, 2 on a slow
        // one with limit 3), waiting max(10, rtt) + jitter between them.
        // It asks for the path before the first link, once more after a
        // link that never came up, and again whenever an active link
        // died, all through LXMRouter's debounce.
        val linkLimit = LxmfRetrySchedule.attemptLimit(roundTripFor(dest.hash)) - 1
        val maxAttempts = if (hasAttachment) minOf(IMAGE_LINK_MAX_ATTEMPTS, linkLimit) else linkLimit
        var pathRetried = false
        var linkDied = false
        for (attempt in 1..maxAttempts) {
            // ACTIVE is only as fresh as the keepalive loop's last pass,
            // and that loop lags the wall clock after the phone sleeps.
            // Check §6.7.2 staleness here so a link silent past its stale
            // limit is replaced instead of reused (issue #69).
            sessionsLock.withLock { lxmfLinks[dest.hash] }?.session?.closeIfStale()
            val reused = sessionsLock.withLock {
                lxmfLinks[dest.hash]?.takeIf {
                    // ACTIVE alone isn't liveness: nothing flips the state
                    // when a transport detaches. The link must also still
                    // be pinned to an attached transport — detachOne
                    // removes the pin, so a missing linkKinds entry means
                    // the link rode a transport that's gone.
                    it.session.link.state == io.github.thatsfguy.reticulum.link.LinkState.ACTIVE &&
                        linkKinds[it.linkIdHex]?.let { k -> transports[k] != null } == true
                }
            }
            val session: LinkSession? = if (reused != null) {
                _events.tryEmit(EngineEvent.Log("msg #$msgId: reusing active LXMF link ${reused.linkIdHex}"))
                reused.session
            } else {
                // Drop a stale (closed) cache entry so we don't keep
                // pointing at it after a fresh establish.
                sessionsLock.withLock { lxmfLinks.remove(dest.hash) }
                if (attempt > 1) {
                    _events.tryEmit(EngineEvent.Log("msg #$msgId: link establish retry $attempt/$maxAttempts"))
                }
                val refresh = attempt == 1 || linkDied || !pathRetried
                if (attempt > 1 && !linkDied) pathRetried = true
                linkDied = false
                sendStatus(msgId, "connecting${trySuffix(attempt, maxAttempts)}")
                establishLxmfLink(msgId, dest, refreshPath = refresh)
            }

            if (session == null) {
                // Establishment failed (LRPROOF timeout / rejected / no
                // path). Wait DELIVERY_RETRY_WAIT and try again unless
                // we've exhausted the budget.
                if (attempt < maxAttempts) {
                    sendStatus(msgId, "couldn't connect · trying again soon")
                    delay(lxmfDeliveryWaitMs(roundTripFor(dest.hash)))
                    continue
                }
                _events.tryEmit(EngineEvent.Log(
                    "msg #$msgId: ✗ link establish failed after $maxAttempts attempts — falling back to opportunistic"
                ))
                sendStatus(msgId, "couldn't connect · sending without a link")
                return false
            }

            // Cache the session as soon as it is up, so a follow-up
            // message can reuse it once this one is delivered.
            sessionsLock.withLock {
                lxmfLinks[dest.hash] = LxmfLink(session, session.link.linkId!!.toHex())
            }

            // SPEC §10.1 / `LXMF/LXMessage.py:432-439`: a DIRECT message goes
            // as one link packet only while its body fits `RNS.Link.MDU`
            // (the class constant, 431 B at the base MTU; equivalent to
            // content_size <= LINK_PACKET_MAX_CONTENT). Longer text goes
            // as a Resource too — it used to go as one oversized DATA
            // packet that no LoRa hop can carry.
            val asResource = hasAttachment || linkBody.size >
                io.github.thatsfguy.reticulum.resource.Resource.linkMduForMtu(
                    io.github.thatsfguy.reticulum.link.LINK_DEFAULT_MTU)
            val sendDesc = when {
                imageBytes != null -> "Resource (image ${imageBytes.size}B)"
                fileAttachment != null -> "Resource (file ${fileAttachment.bytes.size}B)"
                asResource -> "Resource (text ${linkBody.size}B)"
                else -> "DATA"
            }
            _events.tryEmit(EngineEvent.Log(
                "msg #$msgId: sending over link ${session.link.linkId!!.toHex()} as $sendDesc (${linkBody.size}B body, attempt $attempt/$maxAttempts)"
            ))
            sendStatus(msgId, "sending${trySuffix(attempt, maxAttempts)}")

            // RTT-adaptive data-proof window. The link just measured its
            // own round trip, which tracks the channel's actual rate —
            // LoRa spans ~2s (SF7) to ~25s (SF11) round trips, so a
            // fixed window can't fit both. 8×rtt+15s
            // covers multi-fragment data out + proof back + node queueing;
            // floored at 30s (a warm link can report an unrepresentative
            // sub-second rtt) and capped at the hop-scaled patience.
            // A miss costs the link: see the teardown after the send.
            // The transmission is the slow-path "in flight" window
            // (SENDING upstream): one message at a time across slow
            // destinations, and only for as long as it is on the air.
            if (slowPathTicket != null && slowPathGate.isLocked) {
                sendStatus(msgId, "waiting for another message to finish")
            }
            suspend fun transmit(): Boolean {
                sendStatus(msgId, "sending${trySuffix(attempt, maxAttempts)}")
                session.lastReceipt = null

                val effectiveDataTimeout = run {
                    val rttMs = (session.link.rttSeconds * 1000).toLong()
                    if (rttMs > 0) (rttMs * 8 + 15_000L).coerceIn(30_000L, dataProofTimeout)
                    else dataProofTimeout
                }

                return runCatching {
                    if (asResource) {
                        // Upstream's sender idle window (rtt × 6 × 16 + grace),
                        // floored at the old per-hop patience for a link
                        // whose RTT is still unmeasured.
                        val resourceIdleTimeout = maxOf(
                            dataProofTimeout * 8,
                            io.github.thatsfguy.reticulum.resource.Resource.senderIdleTimeoutMs(session.link.rttSeconds),
                        )
                        session.sendResource(linkBody, resourceIdleTimeout) { percent, bytesSent, totalBytes ->
                            // UX: surface chunk-by-chunk delivery progress.
                            // ViewModel keys this by msgId and renders
                            // `↑ 47% · 215 B/s` next to the bubble glyph so
                            // a long LoRa send doesn't look hung — see
                            // [LinkSession.sendResource] onProgress for the
                            // percent/bytes semantics.
                            _events.tryEmit(EngineEvent.ResourceProgress(msgId, percent, bytesSent, totalBytes))
                        }
                    } else {
                        session.sendDataAndAwaitProof(linkBody, effectiveDataTimeout)
                    }
                }.onFailure {
                    if (!currentCoroutineContext().isActive) {
                        // Cancelled mid-transfer (the message was
                        // deleted). A Resource is pulled by the peer, so
                        // close the link to stop serving it; a single
                        // DATA packet is already out and the link stays.
                        if (asResource) withContext(NonCancellable) {
                            session.markDead("msg #$msgId cancelled mid-transfer — closing the link")
                            sessionsLock.withLock {
                                if (lxmfLinks[dest.hash]?.session === session) lxmfLinks.remove(dest.hash)
                            }
                        }
                        throw it
                    }
                    _events.tryEmit(EngineEvent.Log("msg #$msgId: link $sendDesc send threw: ${it.message}"))
                }.getOrDefault(false)
            }
            val delivered = slowPathTicket?.inFlight { transmit() } ?: transmit()

            if (delivered) {
                session.lastReceipt?.let { messageRepo.setReceipt(msgId, it.hops, it.rssi, it.meshHops) }
                messageRepo.updateState(msgId, state = "delivered", attempts = attempt, lastAttempt = nowMs())
                _events.tryEmit(EngineEvent.Log("msg #$msgId: ✓ delivered via link (attempt $attempt)"))
                // Already cached above — the link stays warm for follow-ups.
                return true
            }

            // The transfer failed: no proof for the DATA packet, or a
            // Resource that did not complete. flows/lxmf-outbound-retry.md
            // "Per-message state machine" (`LXMF/LXMessage.py`
            // `__link_packet_timed_out` / `__resource_concluded`): upstream
            // tears the link down and the next attempt asks for the path
            // again and builds a new one. An ACTIVE state says nothing
            // about the peer: one that restarted has forgotten the link,
            // Reticulum has no "unknown link" reply, and every retry on it
            // goes unanswered (issue #75: four tries, three minutes late,
            // on a link that had carried a message minutes before).
            session.markDead("no receipt for msg #$msgId — closing the link")
            sessionsLock.withLock {
                if (lxmfLinks[dest.hash]?.session === session) lxmfLinks.remove(dest.hash)
            }
            linkDied = true
            if (attempt < maxAttempts) {
                val waitMs = lxmfDeliveryWaitMs(roundTripFor(dest.hash))
                _events.tryEmit(EngineEvent.Log(
                    "msg #$msgId: link DATA proof timeout (attempt $attempt/$maxAttempts) — " +
                        "opening a new link in ${waitMs / 1000}s"
                ))
                sendStatus(msgId, "no receipt · trying again soon")
                delay(waitMs)
            } else {
                _events.tryEmit(EngineEvent.Log(
                    "msg #$msgId: ✗ link DATA proof timeout after $maxAttempts attempts — falling back to opportunistic"
                ))
                sendStatus(msgId, "no receipt · sending without a link")
            }
        }
        return false
    }

    /** See [EngineEvent.SendStatus]. */
    private fun sendStatus(msgId: Long, label: String?) {
        _events.tryEmit(EngineEvent.SendStatus(msgId, label))
    }

    /** " · try 2/4" for a retry; nothing for a first attempt. */
    private fun trySuffix(attempt: Int, of: Int): String =
        if (attempt > 1) " · try $attempt/$of" else ""

    /**
     * Establish a fresh initiator-side Link to [dest]'s lxmf.delivery
     * destination. Mirrors the establishment block of [fetchNomadPage]
     * but stripped down — no LINKIDENTIFY, no path reuse logic.
     * Returns the active session on success, null on any failure
     * (so [tryDeliverOverLink] can return false and the caller can
     * fall back to opportunistic delivery).
     */
    private suspend fun establishLxmfLink(
        msgId: Long,
        knownDest: io.github.thatsfguy.reticulum.store.StoredDestination,
        /** Ask for the path first (through LXMRouter's debounce). */
        refreshPath: Boolean,
    ): LinkSession? = runCatching {
        // Every attempt builds its LINKREQUEST from the newest route.
        // [knownDest] was read when the send began, so its next hop can
        // belong to a hub we have since left; a request carrying that
        // transport_id (SPEC §2.3) is never forwarded.
        val dest = if (refreshPath) {
            refreshRouteBeforeLink(knownDest, PathRefresh.LXMF)
        } else {
            destinationRepo.get(knownDest.hash)?.takeIf { it.publicKey.size == 64 } ?: knownDest
        }
        val proofTimeout = proofTimeoutForHops(dest.hopCount)
        val targetSigPub = dest.publicKey.copyOfRange(32, 64)
        val (link, requestData) = io.github.thatsfguy.reticulum.link.Link.createInitiator(
            peerLongTermSigPub = targetSigPub,
            peerDestHash       = dest.destHash,
            crypto             = crypto,
            nowMs              = nowMs(),
            linkCost           = linkCostFor(dest),
            dispatcher         = computeDispatcher,
        )
        val useHeader2Lr = dest.hopCount > 1 && nextHopFor(dest) != null
        val linkReqPacket = buildPacket(
            headerType    = if (useHeader2Lr) HEADER_2 else HEADER_1,
            transportType = if (useHeader2Lr) TRANSPORT_TRANSPORT else TRANSPORT_BROADCAST,
            destType      = DEST_SINGLE,
            packetType    = io.github.thatsfguy.reticulum.protocol.PACKET_LINKREQ,
            destHash      = dest.destHash,
            transportId   = if (useHeader2Lr) nextHopFor(dest) else null,
            payload       = requestData,
        )
        val parsed = parsePacket(linkReqPacket) ?: error("self-parse of LINKREQUEST failed")
        link.setLinkIdFromPacket(parsed)

        val linkIdHex = link.linkId!!.toHex()
        val session = LinkSession(
            link    = link,
            crypto  = crypto,
            sender  = { pkt -> sendForLink(linkIdHex, pkt) },
            nowMs   = nowMs,
            logger  = { line -> _events.tryEmit(EngineEvent.Log("[$linkIdHex] $line")) },
        )
        sessionsLock.withLock { activeSessions[linkIdHex] = session }

        sendToDestination(dest.hash, linkReqPacket)
        _events.tryEmit(EngineEvent.Log(
            "msg #$msgId: link → ${dest.hash} (link_id=$linkIdHex, hops=${dest.hopCount})"
        ))

        when (val proof = session.awaitProof(proofTimeout)) {
            is LinkSession.ProofResult.Validated -> {
                _events.tryEmit(EngineEvent.Log(
                    "msg #$msgId: link active rtt=${(proof.rttSeconds * 1000).toLong()}ms"
                ))
                // §6.7.1 — start the initiator-side KEEPALIVE loop now
                // that the link is ACTIVE and RTT has been measured. The
                // loop is parented to the engine's scope so engine
                // detach + child-cancel propagates cancellation; it also
                // self-terminates when link.state != ACTIVE. The earlier
                // session.handleResourceReq + LRRTT path doesn't trigger
                // keepalive — it only fires here on confirmed
                // establishment.
                session.startKeepalive(scope)
                session
            }
            is LinkSession.ProofResult.Invalid -> {
                sessionsLock.withLock { activeSessions.remove(linkIdHex)?.dispose() }
                _events.tryEmit(EngineEvent.Log("msg #$msgId: ✗ LRPROOF rejected: ${proof.reason}"))
                null
            }
            LinkSession.ProofResult.Timeout -> {
                sessionsLock.withLock { activeSessions.remove(linkIdHex)?.dispose() }
                _events.tryEmit(EngineEvent.Log(
                    "msg #$msgId: ✗ no LRPROOF within ${proofTimeout / 1000}s"
                ))
                null
            }
        }
    }.onFailure {
        // A cancelled send (deleted message) stops here; a timeout does not.
        currentCoroutineContext().ensureActive()
        _events.tryEmit(EngineEvent.Log(
            "msg #$msgId: link establishment threw (${it::class.simpleName}: ${it.message})"
        ))
    }.getOrNull()

    /** [meshHops]: LoRa hops inside an ALN mesh, from the radio's
     *  KISS sidecar (issue #70); stored with the message, never mixed
     *  into Reticulum's own hop count. */
    private suspend fun handleIncoming(rawPacket: ByteArray, rssi: Int?, meshHops: Int?, kind: TransportKind) {
        val pkt = parsePacket(rawPacket) ?: run {
            // Symmetric to TcpInterface's tx-log: surface unparseable
            // bytes so we can wire-trace BLE/TCP issues. Truncate to
            // 32B so a single corrupt frame doesn't flood logcat.
            val n = minOf(rawPacket.size, 32)
            val hex = (0 until n).joinToString("") { (rawPacket[it].toInt() and 0xFF).toString(16).padStart(2, '0') }
            _events.tryEmit(EngineEvent.Log("rx ${rawPacket.size}B unparseable: $hex${if (rawPacket.size > n) "..." else ""}"))
            return
        }

        // One-line wire trace of every inbound packet, BEFORE any
        // filtering. Without this, packets dropped by a destHash mismatch
        // or a context-byte we don't handle disappear silently — the
        // BLE inbound-from-Ratdeck investigation got stuck for hours
        // because we couldn't tell whether replies were arriving at the
        // engine or being lost upstream.
        val ptName = when (pkt.packetType) {
            PACKET_DATA     -> "DATA"
            PACKET_ANNOUNCE -> "ANNC"
            PACKET_LINKREQ  -> "LREQ"
            io.github.thatsfguy.reticulum.protocol.PACKET_PROOF -> "PROOF"
            else            -> "PT${pkt.packetType}"
        }
        _events.tryEmit(EngineEvent.Log(
            "rx ${rawPacket.size}B H${pkt.headerType + 1} $ptName dest=${pkt.destHash.toHex()} ctx=0x${pkt.context.toString(16).padStart(2,'0')} hops=${pkt.hops}"
        ))

        // Active link routing: if destHash matches a session's link_id,
        // hand the packet to that session and stop. LRPROOF / RESPONSE
        // packets all flow through this path during a NomadNet fetch.
        val sessionKey = pkt.destHash.toHex()
        val session = sessionsLock.withLock { activeSessions[sessionKey] }
        if (session != null) {
            // Pin this link to the kind that delivered its first
            // packet — the LRPROOF for an initiator session, or the
            // first inbound DATA for a responder session whose kind
            // was already pre-pinned at construction. getOrPut is
            // idempotent: subsequent packets on the same link don't
            // override the pin even if the kind changes (e.g. a
            // duplicate arriving via a redundant path on the other
            // transport).
            linkKinds.getOrPut(sessionKey) { kind }
            session.handlePacket(pkt, rssi, meshHops)
            return
        }

        // PROOF packets that don't match an active link session are
        // (almost always) opportunistic-DATA delivery proofs from the
        // recipient of one of our outgoing messages. The dest_hash
        // field of an opportunistic proof IS the 16-byte truncated
        // full hash of the original DATA packet (SPEC §6.5.3); we
        // look up by prefix match against the row's stored full hash.
        //
        // SPEC §6.5.5 — verify the Ed25519 sig in the proof body
        // against the recipient's long-term Ed25519 pub before
        // accepting. The recipient is the destination of the original
        // DATA, i.e. `msg.contactHash`. The two wire forms per §6.5.1
        // are:
        //   explicit (96B): payload[0..32] = full hash, payload[32..96] = sig
        //   implicit (64B): payload[0..64] = sig (hash known to us only)
        // Both are verified against the FULL hash we stored on the
        // outgoing row. Mismatched explicit-form hash (someone
        // forwarded an unrelated proof with our truncated hash) → log
        // + drop. Sig verify failure → log + drop. Forged proofs are
        // silently dropped instead of completing — a legitimate proof
        // that races in afterwards can still resolve.
        //
        // Without this check, ANY on-path observer could mint a fake
        // 64-byte PROOF (all-zero sig works if we don't verify) with
        // dest_hash matching our outgoing message's truncated hash,
        // and flip our state to "delivered" while the real recipient
        // never sees the message. Security review 2026-05-07 flagged
        // this vector; v1.1.22 fixes it for new sends, with a
        // back-compat fallback (no sig verify) for legacy rows whose
        // stored packetHash is still the truncated form.
        if (pkt.packetType == io.github.thatsfguy.reticulum.protocol.PACKET_PROOF) {
            val msg = messageRepo.getOutgoingByPacketHash(sessionKey)
            if (msg == null) {
                val activeKeys = sessionsLock.withLock { activeSessions.keys.toList() }
                _events.tryEmit(EngineEvent.Log(
                    "rx PROOF dest=$sessionKey ctx=0x${pkt.context.toString(16).padStart(2,'0')} (no match; active=$activeKeys)"
                ))
                return
            }
            if (msg.state == "delivered") {
                // Already delivered; the duplicate PROOF doesn't hurt
                // anything but skipping the verify+update keeps the
                // logs quiet.
                return
            }

            val verified = verifyOpportunisticProof(pkt, msg)
            if (!verified) {
                // Reasons (each logged inside verifyOpportunisticProof):
                //   - stored packetHash is the truncated form, full
                //     hash unavailable for sig verification (legacy)
                //   - recipient's long-term Ed25519 pub unknown
                //     (manual stub, no announce yet)
                //   - wire length neither 64 nor 96 (malformed)
                //   - explicit form's embedded hash != our stored hash
                //   - Ed25519_verify returned false (forged or replay)
                //
                // For legacy rows where we genuinely can't verify,
                // verifyOpportunisticProof returns FALSE but logs the
                // "back-compat unverified" case — we accept the proof
                // anyway since the alternative is leaving every
                // pre-v1.1.22 outgoing message stuck on "sent" forever
                // even when delivery genuinely happened.
                if (msg.packetHash != null && msg.packetHash.length == 32) {
                    // Legacy row — accept without verification.
                    messageRepo.setReceipt(msg.id, pkt.hops, rssi, meshHops)
                    messageRepo.updateState(msg.id, state = "delivered", lastAttempt = nowMs())
                    _events.tryEmit(EngineEvent.Log(
                        "✓ delivered msg #${msg.id} (proof for $sessionKey, legacy row — sig not verified)"
                    ))
                }
                return
            }
            // The receipt's readings first: the UI redraws on the state change.
            messageRepo.setReceipt(msg.id, pkt.hops, rssi, meshHops)
            messageRepo.updateState(msg.id, state = "delivered", lastAttempt = nowMs())
            _events.tryEmit(EngineEvent.Log("✓ delivered msg #${msg.id} (proof for $sessionKey, sig verified)"))
            return
        }

        when (pkt.packetType) {
            PACKET_ANNOUNCE -> {
                handleAnnounce(pkt, rssi, kind)
                // After handling, so a waiter reads the updated record,
                // and whatever the outcome: a path reply is usually a
                // repeat of an announce replay dedup then discards, and
                // it still means the reply has arrived.
                announceHeard.tryEmit(pkt.destHash.toHex())
            }
            PACKET_DATA     -> handleData(pkt, rssi, meshHops, kind)
            PACKET_LINKREQ  -> handleLinkRequest(pkt, kind)
            else            -> _events.tryEmit(EngineEvent.Log("rx pkt type ${pkt.packetType} ctx=${pkt.context}"))
        }
    }

    /**
     * Inbound peer-initiated link. Validates the request, sends an
     * LRPROOF, and registers a [ResponderLinkSession] so subsequent DATA
     * packets to link_id route into our LXMF receiver.
     *
     * Wire layout of the LRPROOF (from upstream Link.prove):
     *   flags=0x0F (HEADER_1 | DEST_LINK | PACKET_PROOF), hops=0,
     *   destHash=link_id, context=0xFF (CTX_LRPROOF),
     *   payload = signature(64) || ourEphemeralX25519Pub(32) || signalling(3)
     */
    private suspend fun handleLinkRequest(pkt: io.github.thatsfguy.reticulum.protocol.Packet, kind: TransportKind) {
        val ourDest = ourDestHash()
        if (!pkt.destHash.contentEquals(ourDest)) {
            // Not for us — relay layer would normally forward; we don't
            // play that role yet.
            return
        }
        val id = ensureIdentity()
        if (transports[kind] == null) {
            _events.tryEmit(EngineEvent.Log("LINKREQUEST received on $kind but transport already detached"))
            return
        }

        // A link_id is derived from the request's bytes, so a replay maps
        // onto the live session. Accepting it would generate new keys and
        // replace that session, breaking the real peer's link. Checked
        // first so a replay costs no key generation or signing.
        val requestedLinkId = runCatching {
            io.github.thatsfguy.reticulum.link.computeLinkId(pkt, crypto).toHex()
        }.getOrNull() ?: return
        if (sessionsLock.withLock { activeSessions.containsKey(requestedLinkId) }) {
            _events.tryEmit(EngineEvent.Log("LINKREQUEST for existing link $requestedLinkId ignored (replay)"))
            return
        }

        // Each request costs a key generation, a signature and a proof on
        // the air, and needs no authentication. Limited per transport so a
        // flood from an internet hub can't starve or key up a LoRa radio.
        val bucket = linkRequestBuckets.getOrPut(kind) {
            TokenBucket(LINK_REQUEST_BURST, LINK_REQUEST_REFILL_MS, nowMs())
        }
        if (!bucket.tryAcquire(nowMs())) {
            if (throttledLinkRequestKinds.add(kind)) {
                _events.tryEmit(EngineEvent.Log("LINKREQUESTs on $kind arriving too fast; dropping"))
            }
            return
        }
        throttledLinkRequestKinds.remove(kind)

        val (link, proofPayload) = runCatching {
            io.github.thatsfguy.reticulum.link.Link.validateRequest(
                pkt, id, crypto,
                // SPEC §6.1.1: enforce the cost our announce advertises
                // (§4.7 trailer), as RNS 1.6.2 does by default. Must stay
                // the same value the announce builder passes.
                requiredLinkCost = io.github.thatsfguy.reticulum.crypto.Stamps.LXMF_DELIVERY_LINK_COST,
                maxMtu = linkMtuCeiling(kind),
            )
        }.onFailure { _events.tryEmit(EngineEvent.Log("LINKREQUEST rejected: ${it.message}")) }
            .getOrNull() ?: return

        makeRoomForResponderSession()
        val linkIdHex = link.linkId!!.toHex()
        // Pin link to the inbound kind BEFORE sending the LRPROOF —
        // that way every packet emitted on this link, including this
        // first proof, follows the same transport.
        linkKinds[linkIdHex] = kind
        val proofPacket = buildPacket(
            headerType = HEADER_1,
            destType = io.github.thatsfguy.reticulum.protocol.DEST_LINK,
            packetType = io.github.thatsfguy.reticulum.protocol.PACKET_PROOF,
            destHash = link.linkId!!,
            context = io.github.thatsfguy.reticulum.protocol.CTX_LRPROOF,
            payload = proofPayload,
        )
        sendOn(kind, proofPacket)
        _events.tryEmit(EngineEvent.Log("→ LRPROOF for $linkIdHex (responder, on $kind)"))

        val session = ResponderLinkSession(
            link = link,
            identity = id,
            crypto = crypto,
            sender = { pkt -> sendForLink(linkIdHex, pkt) },
            nowMs = nowMs,
            onLxmfReceived = { plaintext, senderHash, rssi, meshHops, hopCount, linkPeerHex ->
                handleLinkLxmf(plaintext, senderHash, rssi, meshHops, hopCount, linkPeerHex)
            },
            onClose = { closedHex, reason ->
                sessionsLock.withLock { activeSessions.remove(closedHex)?.dispose() }
                linkKinds.remove(closedHex)
                _events.tryEmit(EngineEvent.Log("link $closedHex closed: $reason"))
            },
            logger = { line -> _events.tryEmit(EngineEvent.Log("[$linkIdHex] $line")) },
            onInboundResourceProgress = { peerHex, percent, bytesReceived, totalBytes ->
                // UX: receiving-image indicator. On LoRa an inbound
                // attachment is minutes of dead air before the bubble
                // materializes — this lets the conversation show
                // "receiving… N%" while parts land.
                _events.tryEmit(EngineEvent.InboundResourceProgress(
                    peerHex, percent, bytesReceived, totalBytes,
                ))
            },
        )
        // Wire the §10 Resource retransmit watchdog onto the engine scope
        // so a lost part/HMU on this peer-initiated link recovers instead
        // of stalling the transfer permanently.
        session.attachResourceScope(scope)
        sessionsLock.withLock { activeSessions[linkIdHex] = session }
    }

    /**
     * Largest link MTU we confirm to a peer whose LINKREQUEST arrived on
     * [kind]. SPEC §6.6.3 / `RNS/Transport.py:2939-2966`: upstream clamps a
     * request to a local destination to the receiving interface's HW_MTU,
     * or to `Reticulum.MTU` (500) when that interface has neither
     * AUTOCONFIGURE_MTU nor FIXED_MTU.
     *
     * None of our transports autoconfigure an MTU, so each gets 500:
     *  - Ble / BtClassic / Usb: an RNode. Upstream's RNodeInterface (HW_MTU
     *    508, no autoconfigure) lands on 500 too.
     *  - KissTcp: a KISS TNC is a radio modem; a frame above its air MTU is
     *    fragmented or lost.
     *  - Tcp: upstream's TCP interfaces autoconfigure up to 256 KiB, but our
     *    HDLC parser drops frames over 64 KiB, and our own initiator links
     *    run at 500 on every transport, so 500 is what the Resource and
     *    link code is exercised at. A larger value is a throughput upgrade
     *    for later, not a correctness need.
     * Exhaustive on purpose: a new transport kind has to make this choice.
     */
    private fun linkMtuCeiling(kind: TransportKind): Int = when (kind) {
        TransportKind.Ble, TransportKind.BtClassic, TransportKind.Usb,
        TransportKind.KissTcp, TransportKind.Tcp ->
            io.github.thatsfguy.reticulum.link.LINK_DEFAULT_MTU
    }

    /**
     * Drop silent inbound sessions, and if still full, the least useful
     * one, so a new request always has a slot.
     *
     * Runs only when a request arrives, which is the only time the number
     * of sessions can grow. At the cap it evicts rather than refuses:
     * refusing would let a flood lock out every real peer until the
     * flood's sessions went stale. Handshake-only sessions go first, then
     * the longest idle. An evicted peer that is still there reconnects.
     */
    private suspend fun makeRoomForResponderSession() {
        val now = nowMs()
        val removed = sessionsLock.withLock {
            val responders = activeSessions.mapNotNull { (id, session) ->
                (session as? ResponderLinkSession)?.let { id to it }
            }
            val (stale, live) = responders.partition { (_, s) ->
                now - s.lastActivityMs > RESPONDER_STALE_MS
            }
            val excess = live
                .sortedWith(compareBy({ (_, s) -> s.isEstablished }, { (_, s) -> s.lastActivityMs }))
                .take((live.size - MAX_RESPONDER_SESSIONS + 1).coerceAtLeast(0))
            (stale + excess).map { (id, _) ->
                activeSessions.remove(id)?.dispose()
                id
            }
        }
        removed.forEach { linkKinds.remove(it) }
        if (removed.isNotEmpty()) {
            _events.tryEmit(EngineEvent.Log("dropped ${removed.size} inbound link session(s) to make room"))
        }
    }

    internal suspend fun activeSessionCount(): Int = sessionsLock.withLock { activeSessions.size }

    internal suspend fun responderSessionIds(): Set<String> = sessionsLock.withLock {
        activeSessions.filterValues { it is ResponderLinkSession }.keys.toSet()
    }

    internal suspend fun isResponderEstablished(linkIdHex: String): Boolean = sessionsLock.withLock {
        (activeSessions[linkIdHex] as? ResponderLinkSession)?.isEstablished == true
    }

    /**
     * Persist a link-delivered LXMF message. Mirrors [handleData]'s
     * opportunistic path: try to verify against the sender's cached
     * identity, save with state="verified" or "unverified", trigger a
     * path request if the sender is unknown so a future announce can
     * retroactively re-verify.
     */
    internal suspend fun handleLinkLxmf(
        linkPlaintext: ByteArray,
        senderDestHashHex: String,
        rssi: Int?,
        meshHops: Int?,
        hopCount: Int?,
        linkPeerDestHashHex: String?,
    ) {
        // Guard the decode (audit M6): malformed msgpack must fail
        // cleanly here, not throw out of the link handler.
        val msg = runCatching {
            io.github.thatsfguy.reticulum.lxmf.unpackLinkMessage(linkPlaintext, crypto)
        }.getOrElse {
            _events.tryEmit(EngineEvent.Log("link LXMF unpack failed: ${it.message}"))
            return
        }
        // SPEC §5.5: the signature covers the destination, but on a Link
        // that destination comes from the sender's own bytes. Without
        // this check, anyone holding a message signed for them could
        // re-send it to us and it would verify as genuine.
        if (!msg.destHash.contentEquals(ourDestHash())) {
            _events.tryEmit(EngineEvent.Log(
                "dropped link LXMF addressed to ${msg.destHash.toHex()}, not us"
            ))
            return
        }
        val dest = destinationRepo.get(senderDestHashHex)
        val senderKey = dest?.publicKey?.takeIf { it.size == 64 }
        val variant = senderKey?.let {
            val senderId = Identity(crypto)
            senderId.loadFromPublicKey(it)
            io.github.thatsfguy.reticulum.lxmf.verifyMessageSignature(msg, senderId, crypto)
        }
        // SECURITY (audit H2): a message from a sender whose identity key
        // we HAVE, whose signature does not verify, is forged or tampered
        // — the link decrypt already proved the bytes intact. Drop it;
        // surfacing it would display attacker-chosen content under the
        // claimed sender's identity. (A sender we have no key for stays
        // "unverified" and is re-checked when their announce arrives.)
        if (senderKey != null && variant == null) {
            _events.tryEmit(EngineEvent.Log(
                "dropped link LXMF with invalid signature from $senderDestHashHex — forged",
            ))
            return
        }
        val effectiveTimestamp = incomingSortTimestamp(senderDestHashHex, msg.timestamp)
        val isUnverified = variant == null
        // MED-6 opt-in (see opportunistic-path twin).
        if (isUnverified && dropUnverifiedProvider()) {
            _events.tryEmit(EngineEvent.Log(
                "dropped unverified link msg from $senderDestHashHex (user opted out)"
            ))
            return
        }
        // SPEC §5.7.4 stamp gate (see [stampGateAllows]).
        if (!stampGateAllows(msg, ourDestHash(), senderDestHashHex, "link")) return
        // Reaction/reply dispatch (see opportunistic-path twin for full
        // commentary). Reactions are aggregated onto the target row;
        // replies set replyToMessageId on the saved row.
        val aux = extractReactionOrReply(msg.fields)
        if (aux is ReactionOrReply.Reaction) {
            // Resolve + trust-gate the reactor (relay stamp honored only
            // via the delivering relay; else the source). Always an
            // identity hash; skip if it can't be resolved
            // (dest-vs-identity / spoof).
            val reactor = resolveReactor(aux, senderDestHashHex)
            if (reactor == null) {
                _events.tryEmit(EngineEvent.Log(
                    "reaction ${aux.emoji} from $senderDestHashHex dropped — reactor identity unknown"
                ))
            } else {
                val applied = messageRepo.applyReaction(
                    aux.reactionTo, aux.emoji, reactor,
                )
                _events.tryEmit(EngineEvent.Log(
                    if (applied) "reaction ${aux.emoji} from $senderDestHashHex applied to ${aux.reactionTo.take(16)}…"
                    else "reaction ${aux.emoji} from $senderDestHashHex dropped — target ${aux.reactionTo.take(16)}… not found locally"
                ))
            }
            return
        }
        // Telemetry-only LXMF (issue #49): nothing to render, so don't
        // store or notify — the link layer already receipted the packet,
        // so the sender won't retry. See [isTelemetryOnlyLxmf].
        if (isTelemetryOnlyLxmf(msg.content, msg.title, msg.fields)) {
            _events.tryEmit(EngineEvent.Log(
                "telemetry-only link LXMF from $senderDestHashHex — ignored (no displayable content)"
            ))
            return
        }
        val replyToMessageId = (aux as? ReactionOrReply.Reply)?.replyTo
        // Canonical LXMF message_id for this row (32-byte SHA-256 hex).
        val ourDestForMid = ourDestHash()
        val messageIdHex = io.github.thatsfguy.reticulum.lxmf.LxmfStamp
            .computeMessageId(ourDestForMid, msg.sourceHash, msg.msgpackForId, crypto).toHex()
        // SECURITY (audit M4): durable replay dedup — link-delivered LXMF
        // previously had no dedup at all, so a replayed message re-stored.
        if (messageRepo.getByMessageId(messageIdHex) != null) {
            _events.tryEmit(EngineEvent.Log(
                "duplicate link LXMF $messageIdHex — already stored, dropping",
            ))
            return
        }
        val (imageBytes, imageRawSize) = extractImageField(msg.fields)
        if (imageBytes == null && imageRawSize > 0) {
            _events.tryEmit(EngineEvent.Log(
                "link msg from $senderDestHashHex: image field present but ${imageRawSize} B > ${INBOUND_ATTACHMENT_MAX_BYTES} B — dropped"
            ))
        }
        // LXMF FIELD_FILE_ATTACHMENTS (key 5, SPEC §5.9.7) — keep the
        // first file (Sideband sends one per message).
        val linkFile = extractFileAttachments(msg.fields).firstOrNull()
        val linkAudio = extractAudioField(msg.fields)
        // v1.1.39 — uniform routing rule. arrivedViaDest = LINKIDENTIFY
        // peer when available, else the LXMF body's source_hash. Covers
        // two distinct relay models with one rule:
        //
        //   - fwdsvc rebroadcast (the case in the wild): fwdsvc unpacks
        //     each inbound LXMF, prepends "[OriginatorNick] " to the
        //     content, RE-SIGNS as fwdsvc, and re-emits with
        //     source_hash = fwdsvc. The LXMF body's source_hash IS the
        //     relay; LINKIDENTIFY (if it fires) just confirms it.
        //
        //   - passthrough relay (hypothetical): the relay forwards
        //     bytes verbatim, source_hash = original sender; the link
        //     peer's destHash (from LINKIDENTIFY) is the only signal
        //     identifying the relay. Captured by the LINKIDENTIFY
        //     branch when present.
        //
        // For direct 1:1 chats the source_hash IS the conversation peer,
        // so the fallback equals contactHash and the send-time routing
        // override is a no-op. How fwdsvc delivers each fanout copy
        // (opportunistic vs link, retry policy) is the relay's business
        // and has changed across its releases — don't encode assumptions
        // about it here; reticulum-group-chat internal/lxmf/delivery.go
        // and internal/service/outbound.go are the authority. This rule
        // only depends on the rebroadcast wire shape (re-signed,
        // source_hash = relay), which is a stable fwdsvc contract.
        //
        // The relay tag is honoured only on a verified message. LINKIDENTIFY
        // proves who the link peer is, not that it relays for source_hash,
        // and the tag redirects this thread's replies (SPEC §5.9.8/§5.9.9).
        // A verified message was signed by its author for us, which an
        // attacker can't produce; an unverified one could claim anyone.
        val arrivedViaDest =
            if (isUnverified) senderDestHashHex else linkPeerDestHashHex ?: senderDestHashHex
        val savedId = messageRepo.save(StoredMessage(
            contactHash = senderDestHashHex,
            direction = "incoming",
            content = boundStoredText(msg.content),
            title = boundStoredText(msg.title),
            timestamp = effectiveTimestamp,
            state = if (!isUnverified) "verified" else "unverified",
            attempts = 0,
            lastAttempt = 0,
            rawPacket = boundStoredRawPacket(if (isUnverified) linkPlaintext else null),
            rssi = rssi,
            hopCount = hopCount,
            meshHops = meshHops,
            messageId = messageIdHex,
            replyToMessageId = replyToMessageId,
            arrivedViaDest = arrivedViaDest,
        ).withImage(imageBytes).withFile(linkFile).withAudio(linkAudio))
        // Diagnostic only when the routing destination actually differs
        // from the conversation peer (i.e. a passthrough relay case via
        // LINKIDENTIFY). For fwdsvc rebroadcast and direct 1:1 chats
        // arrivedViaDest == senderDestHashHex, so logging there is just
        // noise.
        if (arrivedViaDest != senderDestHashHex) {
            _events.tryEmit(EngineEvent.Log(
                "msg #$savedId from $senderDestHashHex arrived via relay $arrivedViaDest — react/reply will route through relay"
            ))
        }
        _events.tryEmit(EngineEvent.MessageReceived(
            messageId = savedId,
            contactHash = senderDestHashHex,
            content = msg.content,
            verified = !isUnverified,
        ))

        if (isUnverified && pathRequestsSent.addBounded(senderDestHashHex)) {
            runCatching { requestPath(msg.sourceHash) }
                .onSuccess { _events.tryEmit(EngineEvent.Log("path? for unverified link sender $senderDestHashHex")) }
                .onFailure { _events.tryEmit(EngineEvent.Log("path? failed for $senderDestHashHex: ${it.message}")) }
        }
    }

    /**
     * Verify an inbound opportunistic-DATA PROOF (SPEC §6.5.1) against
     * the recipient's long-term Ed25519 pub. The expected full hash
     * comes from [msg]'s stored `packetHash` column (v1.1.22+ stores
     * the full 32-byte hex form there). Returns true on successful
     * verification, false on any failure path. Caller distinguishes
     * "legacy row, can't verify" from "real failure" by checking
     * `msg.packetHash.length == 32` after a false return.
     *
     * Both proof forms accepted per §6.5.5:
     *   explicit (96B): payload[0..32] = hash, payload[32..96] = sig
     *   implicit (64B): payload[0..64] = sig (hash must match ours)
     */
    private suspend fun verifyOpportunisticProof(
        pkt: io.github.thatsfguy.reticulum.protocol.Packet,
        msg: StoredMessage,
    ): Boolean {
        val storedHex = msg.packetHash
        if (storedHex == null || storedHex.length != 64) {
            // Legacy row (32-char truncated) — full hash unavailable
            // for sig verification.
            return false
        }
        val storedFullHash = runCatching { storedHex.hexBytesOrThrow("packetHash", expectedLen = 32) }
            .getOrElse {
                _events.tryEmit(EngineEvent.Log("PROOF: stored packetHash failed hex decode (${it.message})"))
                return false
            }

        // Find the recipient's long-term Ed25519 pub. Identity layout
        // is X25519_pub(32) || Ed25519_pub(32) per §1.2 — strip the
        // first 32 bytes.
        val dest = destinationRepo.get(msg.contactHash)
        if (dest == null || dest.publicKey.size != 64) {
            _events.tryEmit(EngineEvent.Log(
                "PROOF: recipient ${msg.contactHash.take(16)}… has no announced public key — can't verify"
            ))
            return false
        }
        val recipientSigPub = dest.publicKey.copyOfRange(32, 64)

        val payload = pkt.payload
        val sig: ByteArray = when (payload.size) {
            96 -> {
                // Explicit form. Cross-check the embedded hash against
                // our stored hash; mismatch means the PROOF is for a
                // different packet despite the truncated dest_hash
                // collision (1-in-2^128 random collision, more likely
                // a forwarded unrelated proof or a forge attempt).
                val embeddedHash = payload.copyOfRange(0, 32)
                if (!embeddedHash.contentEquals(storedFullHash)) {
                    _events.tryEmit(EngineEvent.Log(
                        "PROOF: explicit-form embedded hash != stored hash for msg #${msg.id} — dropping"
                    ))
                    return false
                }
                payload.copyOfRange(32, 96)
            }
            64 -> payload
            else -> {
                _events.tryEmit(EngineEvent.Log(
                    "PROOF: wrong size ${payload.size}B (need 64 or 96) — dropping"
                ))
                return false
            }
        }

        val ok = crypto.ed25519Verify(sig, storedFullHash, recipientSigPub)
        if (!ok) {
            _events.tryEmit(EngineEvent.Log(
                "PROOF: Ed25519 sig verify failed for msg #${msg.id} (forged or replay) — dropping"
            ))
        }
        return ok
    }

    /**
     * The link-request stamp cost to use toward [dest] (SPEC §6.1.1): the
     * cost it announced in its §4.7 trailer, else upstream's `LR_COST`
     * (12.5), which an RNS 1.6.2 responder requires when it announced
     * none. appDataHex holds the raw app_data, trailer included, so this
     * re-validates the stamp (one SHA-256) rather than trusting a
     * trailer whose stamp doesn't check out.
     */
    private fun linkCostFor(dest: io.github.thatsfguy.reticulum.store.StoredDestination): Double {
        val fallback = io.github.thatsfguy.reticulum.crypto.Stamps.LR_COST
        if (dest.publicKey.size != 64 || dest.nameHash.size != 10) return fallback
        val appData = destAppDataBytes(dest) ?: return fallback
        return io.github.thatsfguy.reticulum.announce.splitAnnounceStamp(
            dest.destHash, dest.publicKey, dest.nameHash, appData,
        ).linkCost ?: fallback
    }

    /**
     * Decode a [StoredDestination]'s appData hex back to bytes for
     * stamp_cost / display_name extraction. Returns null when the hex
     * is empty or malformed — caller treats null as "no stamp
     * required".
     */
    private fun destAppDataBytes(
        dest: io.github.thatsfguy.reticulum.store.StoredDestination,
    ): ByteArray? {
        val hex = dest.appDataHex
        if (hex.isEmpty()) return null
        return runCatching { hex.hexBytesOrThrow("appDataHex", expectedLen = hex.length / 2) }.getOrNull()
    }

    /**
     * The `stamp_cost` we advertise in our own announce app_data
     * (SPEC §5.7.4), clamped to the range we're willing to live with.
     * `0` = no requirement. Values above
     * [LxmfStamp.MAX_ADVERTISED_COST] are clamped rather than
     * rejected: the setting is local and a silently-capped cost is
     * strictly better than an announce nobody can satisfy.
     */
    /**
     * SPEC §4.3 `lxmf.delivery` app_data, the 4-element LXMF 1.3 form
     * a sender MUST emit: `[display_name, ceil(cost) or nil,
     * [SF_COMPRESSION], cost as float64 or nil]`. Cost 0 means no
     * requirement, so [1] and [3] are both nil. We advertise
     * SF_COMPRESSION because inbound bz2 Resources are decompressed.
     * Read fresh on every announce so a settings change goes out on the
     * next one.
     */
    internal fun lxmfDeliveryAppData(name: String, stampCost: Int): ByteArray {
        val cost = stampCost.takeIf { it > 0 }
        return io.github.thatsfguy.reticulum.codec.MessagePack.encode(
            listOf(name.encodeToByteArray(), cost, listOf(io.github.thatsfguy.reticulum.lxmf.SF_COMPRESSION), cost?.toDouble())
        )
    }

    private fun advertisedStampCost(): Int {
        val raw = runCatching { stampCostProvider() }.getOrDefault(0)
        return raw.coerceIn(0, io.github.thatsfguy.reticulum.lxmf.LxmfStamp.MAX_ADVERTISED_COST)
    }

    /**
     * SPEC §5.7.4 receive side. Validates the inbound message's stamp
     * against the cost we advertise, and returns whether the message
     * may proceed.
     *
     *   - advertised cost 0        → true, no validation performed
     *   - stamp value >= cost      → true  ("valid")
     *   - otherwise, enforce off   → true  (accepted; outcome logged)
     *   - otherwise, enforce on    → false (dropped)
     *
     * Ordering note: this runs AFTER the H2 forged-signature drop and
     * the MED-6 unverified drop, matching upstream's dispatch order
     * (`LXMRouter.py:1837-1910` validates the stamp during delivery,
     * once the message is otherwise acceptable) and keeping the
     * expensive workblock derivation behind the cheap checks.
     *
     * A missing or wrong-length stamp costs nothing to reject — the
     * workblock is only derived when 32 real bytes showed up.
     * Validation is bounded by [LxmfStamp.STAMP_VERIFY_BUDGET_MS] and
     * memoised per message_id in [stampVerdicts]; a timeout or a throw
     * counts as value 0 (not valid) rather than propagating.
     */
    private suspend fun stampGateAllows(
        msg: io.github.thatsfguy.reticulum.lxmf.LxmfMessage,
        ourDest: ByteArray,
        sourceHashHex: String,
        label: String,
    ): Boolean {
        val requiredCost = advertisedStampCost()
        if (requiredCost <= 0) return true

        val messageId = io.github.thatsfguy.reticulum.lxmf.LxmfStamp.computeMessageId(
            destHash = ourDest,
            sourceHash = msg.sourceHash,
            packedPayload4 = msg.msgpackForId,
            crypto = crypto,
        )
        val messageIdHex = messageId.toHex()
        // The wire form is a msgpack bin — anything else (a str, an
        // int, a nested list) is not a stamp and scores 0.
        val stampBytes = msg.stamp as? ByteArray

        val value = stampVerdicts[messageIdHex] ?: run {
            val computed = try {
                kotlinx.coroutines.withTimeout(
                    io.github.thatsfguy.reticulum.lxmf.LxmfStamp.STAMP_VERIFY_BUDGET_MS
                ) {
                    io.github.thatsfguy.reticulum.lxmf.LxmfStamp.validateInboundStamp(
                        stamp = stampBytes,
                        messageId = messageId,
                        crypto = crypto,
                        requiredCost = requiredCost,
                    )
                }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                _events.tryEmit(EngineEvent.Log(
                    "$label stamp validation from $sourceHashHex exceeded " +
                        "${io.github.thatsfguy.reticulum.lxmf.LxmfStamp.STAMP_VERIFY_BUDGET_MS}ms — treating as unstamped"
                ))
                0
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                _events.tryEmit(EngineEvent.Log(
                    "$label stamp validation from $sourceHashHex threw (${t::class.simpleName}: ${t.message}) — treating as unstamped"
                ))
                0
            }
            rememberStampVerdict(messageIdHex, computed)
            computed
        }

        if (value >= requiredCost) {
            _events.tryEmit(EngineEvent.Log(
                "$label msg from $sourceHashHex: ✓ stamp value $value ≥ required $requiredCost"
            ))
            return true
        }
        val what = if (stampBytes == null) "no stamp" else "stamp value $value"
        if (enforceStampsProvider()) {
            _events.tryEmit(EngineEvent.Log(
                "dropped $label msg from $sourceHashHex — $what < required stamp_cost $requiredCost (enforcing)"
            ))
            return false
        }
        _events.tryEmit(EngineEvent.Log(
            "$label msg from $sourceHashHex: $what < required stamp_cost $requiredCost — accepted (enforcement off)"
        ))
        return true
    }

    /** Insert a stamp verdict, rolling the oldest entry out at
     *  [stampVerdictCap]. Mirrors [rememberIncomingData]. */
    private fun rememberStampVerdict(messageIdHex: String, value: Int) {
        stampVerdicts[messageIdHex] = value
        if (stampVerdicts.size > stampVerdictCap) {
            val it = stampVerdicts.keys.iterator()
            it.next(); it.remove()
        }
    }

    /**
     * SPEC §5.7.2 stamp generation wrapper. Computes the workblock
     * from the deterministic message_id (`SHA256(destHash || sourceHash
     * || packed_4_element_payload)`) and brute-forces a 32-byte stamp
     * meeting the recipient's `stampCost`. Returns null + logs a
     * graceful-degradation message when the cost exceeds
     * [LxmfStamp.MAX_TARGET_COST] (the user's CPU isn't worth burning
     * minutes on PoW; receivers with extreme cost requirements are
     * effectively opting out of our send).
     */
    private suspend fun computeOutboundStamp(
        destHash: ByteArray,
        sourceHash: ByteArray,
        timestampS: Double,
        title: String,
        content: String,
        fields: Map<Any?, Any?>,
        stampCost: Int,
        msgId: Long,
    ): ByteArray? {
        if (stampCost > io.github.thatsfguy.reticulum.lxmf.LxmfStamp.MAX_TARGET_COST) {
            _events.tryEmit(EngineEvent.Log(
                "msg #$msgId: ⚠ recipient stamp_cost=$stampCost exceeds MAX_TARGET_COST=${io.github.thatsfguy.reticulum.lxmf.LxmfStamp.MAX_TARGET_COST} — sending unstamped (may be dropped)"
            ))
            return null
        }
        return try {
            // Hard wall-clock backstop (2026-07-28 M6): stampCost is
            // attacker-controlled (recipient's announce app_data) and PoW
            // grows as 2^cost. MAX_TARGET_COST already refuses absurd
            // costs upfront; this bounds anything under the cap that still
            // runs long on a slow device, so a hostile-but-in-range cost
            // can't peg the CPU indefinitely.
            kotlinx.coroutines.withTimeout(
                io.github.thatsfguy.reticulum.lxmf.LxmfStamp.STAMP_COMPUTE_BUDGET_MS
            ) {
                // The packed 4-element payload is the "stripped" variant
                // (no stamp); message_id is computed over this.
                val titleBytes = title.encodeToByteArray()
                val contentBytes = content.encodeToByteArray()
                val packed4 = io.github.thatsfguy.reticulum.codec.MessagePack.encode(
                    listOf(timestampS, titleBytes, contentBytes, fields)
                )
                val messageId = io.github.thatsfguy.reticulum.lxmf.LxmfStamp.computeMessageId(
                    destHash = destHash,
                    sourceHash = sourceHash,
                    packedPayload4 = packed4,
                    crypto = crypto,
                )
                _events.tryEmit(EngineEvent.Log(
                    "msg #$msgId: computing stamp (cost=$stampCost, expected ~${1 shl stampCost} tries)"
                ))
                sendStatus(msgId, "computing stamp")
                val started = nowMs()
                // Non-expanded workblock, as LXMF 1.3.2 emits (SPEC §5.7.2).
                val stamp = io.github.thatsfguy.reticulum.lxmf.LxmfStamp.generateOutboundStamp(messageId, stampCost, crypto)
                val elapsed = nowMs() - started
                _events.tryEmit(EngineEvent.Log("msg #$msgId: ✓ stamp computed in ${elapsed}ms"))
                stamp
            }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            _events.tryEmit(EngineEvent.Log(
                "msg #$msgId: stamp (cost=$stampCost) exceeded ${io.github.thatsfguy.reticulum.lxmf.LxmfStamp.STAMP_COMPUTE_BUDGET_MS}ms budget — sending unstamped (may be dropped)"
            ))
            null
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            // Genuine outer cancellation (user aborted the send) — do not
            // swallow it into an unstamped send.
            throw cancel
        } catch (t: Throwable) {
            _events.tryEmit(EngineEvent.Log(
                "msg #$msgId: stamp generation threw (${t::class.simpleName}: ${t.message}) — sending unstamped"
            ))
            null
        }
    }

    /**
     * Pack an opportunistic LXMF message with an optional stamp. Wraps
     * [computeOutboundStamp] + [packMessage] so the engine's
     * opportunistic-fallback path stays a single call.
     */
    private suspend fun packLxmfWithOptionalStamp(
        sourceIdentity: Identity,
        destHash: ByteArray,
        sourceHash: ByteArray,
        title: String,
        content: String,
        timestampSeconds: Double,
        fields: Map<Any?, Any?>,
        stampCost: Int?,
        msgId: Long,
    ): ByteArray {
        val stamp = stampCost?.let {
            computeOutboundStamp(
                destHash    = destHash,
                sourceHash  = sourceHash,
                timestampS  = timestampSeconds,
                title       = title,
                content     = content,
                fields      = fields,
                stampCost   = it,
                msgId       = msgId,
            )
        }
        return packMessage(
            sourceIdentity   = sourceIdentity,
            destHash         = destHash,
            sourceHash       = sourceHash,
            title            = title,
            content          = content,
            timestampSeconds = timestampSeconds,
            fields           = fields,
            crypto           = crypto,
            stamp            = stamp,
        )
    }

    private suspend fun handleAnnounce(
        pkt: io.github.thatsfguy.reticulum.protocol.Packet,
        rssi: Int?,
        kind: TransportKind,
    ) {
        // SPEC §4.5 ingress bound (RNS >= 1.5.2): an ANNOUNCE frame larger
        // than Reticulum.MTU is a protocol violation and is dropped BEFORE
        // validation, so an oversized announce can't buy an Ed25519 verify.
        // A conformant sender can't emit one (Packet.pack enforces MTU).
        if (pkt.raw.size > MTU) {
            _events.tryEmit(EngineEvent.Log("announce dropped: ${pkt.raw.size} B frame exceeds MTU $MTU"))
            return
        }
        // SPEC §4.5 (RNS 1.6): a HEADER_1 announce must leave 16 bytes for
        // the transport_id a relay inserts, and every announce must carry
        // at least public_key || name_hash || random_hash (84 B). Both are
        // refused upstream before validation.
        if (pkt.headerType == HEADER_1 && pkt.raw.size > MTU - 16) {
            _events.tryEmit(EngineEvent.Log("announce dropped: ${pkt.raw.size} B HEADER_1 frame leaves no transport_id headroom"))
            return
        }
        if (pkt.payload.size < 84) {
            _events.tryEmit(EngineEvent.Log("announce dropped: ${pkt.payload.size} B payload is too short"))
            return
        }
        // Drop announces that came back to us — typically our own
        // packet looped via a relay (RNode in repeater mode, or an
        // upstream rnsd retransmitting). Ingesting these would
        // populate the contact list with a row pointing at ourselves.
        val ours = runCatching { ourDestHash() }.getOrNull()
        if (ours != null && pkt.destHash.contentEquals(ours)) {
            _events.tryEmit(EngineEvent.Log("self-announce echo dropped (${pkt.destHash.toHex()})"))
            return
        }
        val parsed = parseAnnounce(pkt.payload, pkt.contextFlag, pkt.destHash, crypto) ?: return
        if (!validateAnnounce(parsed, crypto)) {
            // validateAnnounce now checks BOTH signature and
            // dest_hash↔(name_hash,identity_hash) consistency. The two
            // failure modes are indistinguishable at the call site
            // without re-running each step; the diagnostic split is in
            // the validator if we ever need it.
            _events.tryEmit(EngineEvent.Log("announce rejected ${pkt.destHash.toHex()} (sig or hash mismatch)"))
            return
        }
        val hashHex = pkt.destHash.toHex()
        // Replay dedup keyed on the announce's random_hash, per destination —
        // SPEC §4.5 step 6.3 / RNS/Transport.py:1710,1735,1748, where upstream
        // keys its random_blobs history on random_hash, NOT on the packet.
        // random_hash lives in the SIGNED body (§4.2), so a valid announce
        // can't carry an altered one. We USED to key on the full packet hash,
        // which let an attacker flip the UNSIGNED header bytes — hops,
        // transport_id — to mint a fresh packet hash and replay the same
        // signed announce past dedup: that re-adopted a rolled-back
        // ratchet_pub (forward-secrecy downgrade) and re-pointed our path's
        // next-hop at the attacker (audit 2026-07-28 M2/M3). Keying on
        // random_hash closes both, exactly as upstream does. We deliberately
        // do NOT gate on the random_hash TIMESTAMP half (random_hash[5:10]):
        // clockless senders (SPEC §9.6) and microReticulum nodes (§9.10 —
        // including our own reticulum-lora-repeater / Faketec, which emit a
        // fully-random random_hash) would be locked out by a newer-only check.
        // Dedup AFTER validation so a forged announce can't pre-empt the slot
        // a genuine one would use. NOTE: this set is in-session only (like
        // upstream's is bounded); a cross-restart replay window remains — see
        // notes/security-audit-2026-07-28.md M2.
        val dedupKey = hashHex + ":" + parsed.randomHash.toHex()
        if (!rememberAnnounce(dedupKey)) {
            // Silent — duplicate of an announce we already processed.
            return
        }
        val nameHashHex = parsed.nameHash.toHex()
        val knownService = KnownDestinations.byNameHashHex(nameHashHex)
        // SPEC §4.7: an RNS ≥ 1.6 announce ends in an 18-byte stamp trailer.
        // Application parsers see app_data with it cut off (only when the
        // stamp validates, as upstream does). The STORED appDataHex keeps
        // the raw bytes so the announced link cost can be re-derived when
        // we open a link (linkCostFor).
        val appData = io.github.thatsfguy.reticulum.announce.splitAnnounceStamp(
            parsed.destHash, parsed.publicKey, parsed.nameHash, parsed.appData,
        ).appData
        // RRC hubs announce app_data as CBOR (`{"proto","v","hub"}`,
        // SPEC §4.6) — not the msgpack LXMF shape extractDisplayName
        // parses. Feeding it to extractDisplayName misreads the CBOR
        // map header as a msgpack fixstr and yields the bogus "epr".
        // Propagation nodes carry the SPEC §5.8.5 7-element array; the
        // name is PN_META_NAME in its metadata map (§5.9.5). The LXMF
        // parser finds nothing there, which is why every node used to list
        // as the generic "LXMF propagation node".
        val extractedName = when (knownService?.name) {
            "rrc.hub" -> io.github.thatsfguy.reticulum.announce.extractRrcHubName(appData)
            "lxmf.propagation" ->
                io.github.thatsfguy.reticulum.announce.parsePropagationNodeAppData(appData)?.name
            else -> extractDisplayName(appData)
        }

        // Telemetry parse — only meaningful for non-LXMF announces.
        // parseTelemetryBytes tries both legacy `key=value;` text AND
        // msgpack-encoded `[int_key: value]` (used by `rnstransport.broadcasts`
        // BackboneInterface / RNodeInterface / TCPInterface gossip). v0.1.51.
        val telemetry = if (knownService?.name != "lxmf.delivery") {
            runCatching { parseTelemetryBytes(appData) }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
        } else null
        val coords = telemetry?.let { extractCoordinates(it) }

        val existing = destinationRepo.get(hashHex)
        // SPEC §4.5 rule 4 — first-announcer-wins. If this destination
        // is already known with a 64-byte public key and the announce
        // carries a DIFFERENT one, reject it: a destination_hash that
        // resolves to two distinct public keys can only arise from a
        // forced SHA-256 collision, never a legitimate re-announce.
        if (existing != null && existing.publicKey.size == 64 &&
            !existing.publicKey.contentEquals(parsed.publicKey)
        ) {
            _events.tryEmit(EngineEvent.Log(
                "announce rejected: $hashHex re-announced with a different public key (§4.5#4)"))
            return
        }
        // Compute the path update ONCE — mergePathFromAnnounce mutates
        // bestPathSeenMs as a side-effect of "we adopted this path."
        // Calling it twice would still be correct (idempotent), but the
        // single-call form keeps the side-effect explicit.
        val mergedPath = mergePathFromAnnounce(
            destHashHex = hashHex,
            existingHopCount = existing?.hopCount,
            existingNextHop = existing?.nextHop,
            newHopCount = pkt.hops + 1,
            newNextHop = pkt.transportId,
        )
        val merged = StoredDestination(
            hash = hashHex,
            identityHash = parsed.identityHash.toHex(),
            publicKey = parsed.publicKey,
            destHash = pkt.destHash,
            nameHash = parsed.nameHash,
            // SPEC §4.5 step 6.2: known_ratchets is written only when the
            // announce carries one (context_flag == 1). An announce
            // without a ratchet must not erase the one we hold, or we fall
            // back to the long-term key and lose forward secrecy.
            ratchetPub = parsed.ratchet ?: existing?.ratchetPub,
            displayName = io.github.thatsfguy.reticulum.announce.resolveDisplayName(
                extracted = extractedName,
                existing = existing?.displayName,
                knownLabel = knownService?.label,
            ),
            appName = knownService?.name,
            appLabel = knownService?.label,
            telemetry = boundStoredTelemetry(telemetry ?: existing?.telemetry),
            lat = coords?.first ?: existing?.lat,
            lon = coords?.second ?: existing?.lon,
            appDataHex = if (parsed.appData.size <= MAX_STORED_APPDATA_BYTES)
                parsed.appData.toHex() else "",  // audit L2
            lastSeen = nowMs(),
            rssi = rssi ?: existing?.rssi,
            favorite = existing?.favorite ?: false,
            source = existing?.source ?: "announce",
            // Sticky-shortest-path — see [mergePathFromAnnounce] for the
            // rule table. Within [PATH_STALE_MS] of the last good-path
            // refresh, worse-hop announces are ignored (the wider mesh
            // re-emits a peer's own announce at higher hop counts and
            // would otherwise flip our outbound through a needless relay).
            hopCount = mergedPath.hopCount,
            nextHop = mergedPath.nextHop,
            // Preserve the user's local nickname across announce
            // overwrites — without this an inbound re-announce would
            // null out the userLabel on every path-response.
            userLabel = existing?.userLabel,
        )
        destinationRepo.upsertFromAnnounce(merged)
        maybeEvictDestinations()

        // RRC hub mirror — when an `rrc.hub` announce has just
        // refreshed the destination's displayName, propagate the new
        // name to the StoredRrcHub row (if one exists). Pre-fix the
        // rrc_hubs.displayName was sticky-once-written: a row created
        // against a pre-CBOR-aware engine (android-v1.2.2 and
        // earlier) kept the bogus `"epr"` literal forever even after
        // newer builds correctly extracted "Reaper" into the
        // destinations row. The Welcomed branch in RrcPersistence
        // also patches this — that fixes the row after the user
        // connects — but this propagation fixes it the moment a
        // fresh announce lands, no connect required.
        if (knownService?.name == "rrc.hub" && !extractedName.isNullOrBlank()) {
            rrcRepo?.let { repo ->
                val hub = repo.getHub(hashHex)
                if (hub != null && hub.displayName != extractedName) {
                    repo.upsertHub(hub.copy(displayName = extractedName))
                }
            }
        }

        // Per-destination transport affinity: outbound traffic to this
        // peer prefers the [kind] that delivered the BEST announce
        // (fewest hops). See [updateAffinityFromAnnounce] kdoc for the
        // sticky / tie-break rules — they're the whole reason link
        // delivery survives BLE+TCP coexistence.
        updateAffinityFromAnnounce(hashHex, kind, pkt.hops + 1)

        // If this announce just FILLED IN a public key that was
        // previously empty (manual-stub contact pre-announce, or a
        // QR-stub without keys), drain any messages parked in
        // "queued" state waiting for that key. drainQueuedOutgoing
        // is cheap (a single getAll + filter) but we still gate on
        // this transition rather than firing on every announce so
        // a busy mesh doesn't burn cycles in the drain path. See
        // sendMessage's no-publicKey branch — that's the producer
        // side of this rendezvous.
        val wasPreviouslyUnkeyed = existing == null || existing.publicKey.size != 64
        if (wasPreviouslyUnkeyed && merged.publicKey.size == 64) {
            drainQueuedOutgoing()
        }

        if (knownService?.name == "lxmf.delivery") {
            _events.tryEmit(EngineEvent.MessagableSeen(hashHex, merged.displayName, rssi, knownService.name))
            // Retroactive re-verify: if this announce gives us the identity
            // of a sender whose previous messages we couldn't verify, walk
            // those rows and try again with the now-known sig pub. Each
            // row that succeeds flips "unverified" → "verified" and the
            // stored LXMF plaintext is no longer needed.
            scope.launch { reverifyMessagesFrom(hashHex, parsed.publicKey) }
        } else {
            _events.tryEmit(EngineEvent.NodeSeen(hashHex, merged.displayName, rssi, knownService?.name))
        }
    }

    internal suspend fun reverifyMessagesFrom(senderHashHex: String, publicKey: ByteArray) {
        val candidates = messageRepo.getForContact(senderHashHex)
            .filter { it.state == "unverified" && it.rawPacket != null }
        if (candidates.isEmpty()) return

        val senderId = Identity(crypto)
        senderId.loadFromPublicKey(publicKey)
        val ourDest = ourDestHash()
        var verifiedCount = 0
        for (row in candidates) {
            val plaintext = row.rawPacket ?: continue
            // The stored plaintext is either an opportunistic LXMF body
            // (source_hash + sig + msgpack) or a link-delivered
            // container (dest_hash + source_hash + sig + msgpack) — two
            // layouts, two unpackers, and the row doesn't record which.
            // Try both and verify against whichever unpacks: trying
            // only `unpackMessage` left every link-delivered unverified
            // row (large images ride a Resource over a Link) stuck on
            // "unverified" forever, even after the announce arrived.
            val candidatesMsg = listOfNotNull(
                runCatching { unpackMessage(plaintext, ourDest, crypto) }.getOrNull(),
                runCatching {
                    io.github.thatsfguy.reticulum.lxmf.unpackLinkMessage(plaintext, crypto)
                        // Same recipient rule as [handleLinkLxmf].
                        .takeIf { it.destHash.contentEquals(ourDest) }
                }.getOrNull(),
            )
            val verified = candidatesMsg.any {
                verifyMessageSignature(it, senderId, crypto) != null
            }
            if (!verified) continue
            messageRepo.updateState(row.id, state = "verified")
            verifiedCount++
        }
        if (verifiedCount > 0) {
            _events.tryEmit(EngineEvent.Log(
                "re-verified $verifiedCount prior message${if (verifiedCount == 1) "" else "s"} from $senderHashHex"
            ))
        }
    }

    /** §7.2.6 step 4 dedup table for path requests addressed to us:
     *  `dest || tag` keys, FIFO-capped at the leaf-appropriate 256. */
    private val seenPathRequests = LinkedHashSet<String>()
    private val seenPathRequestsLock = Mutex()

    /** Records [key]; false if it was already seen. */
    private suspend fun rememberPathRequest(key: String): Boolean = seenPathRequestsLock.withLock {
        if (!seenPathRequests.add(key)) return@withLock false
        if (seenPathRequests.size > 256) seenPathRequests.remove(seenPathRequests.first())
        true
    }

    private suspend fun handleData(pkt: io.github.thatsfguy.reticulum.protocol.Packet, rssi: Int?, meshHops: Int?, kind: TransportKind) {
        val ourDest = ourDestHash()

        // Path-request handling. Peers send a path? before sending us
        // LXMF DATA — without us responding (by re-announcing) the
        // sender's path? times out and the message never goes out.
        // Symptom that surfaced this: 13 inbound 51B DATA packets to
        // 6b9f66... (the rnstransport.path.request destination) on
        // BLE, all silently dropped by the destHash mismatch below.
        val pathReqDest = computeDestinationHash(crypto, "rnstransport.path.request", ByteArray(0))
        if (pkt.destHash.contentEquals(pathReqDest)) {
            val request = parsePathRequest(pkt.payload)
            if (request == null) {
                _events.tryEmit(EngineEvent.Log("path? rx invalid size (${pkt.payload.size}B) — dropped"))
                return
            }
            val target = request.target
            if (target.contentEquals(ourDest)) {
                // §7.2.6 step 4: answer each (dest, tag) once. Relay
                // re-forwards and the same request heard over several
                // transports otherwise each cost a full ~400 B announce,
                // about a second of LoRa airtime apiece.
                if (!rememberPathRequest(request.dedupKey)) {
                    _events.tryEmit(EngineEvent.Log("path? rx for us — duplicate tag, ignored"))
                    return
                }
                // §7.2.6 step 5: answer on the receiving interface only.
                _events.tryEmit(EngineEvent.Log("path? rx for us on $kind — re-announcing as PATH_RESPONSE"))
                runCatching { sendAnnounceOn(kind, asPathResponse = true) }.onFailure {
                    _events.tryEmit(EngineEvent.Log("re-announce on path? failed: ${it.message}"))
                }
            } else {
                // We're not a transport node, so we can't fulfill
                // path? for other destinations. Just trace it.
                _events.tryEmit(EngineEvent.Log("path? rx for ${target.toHex()} (not us; not transport)"))
            }
            return
        }

        if (!pkt.destHash.contentEquals(ourDest)) return

        val id = ensureIdentity()
        // Candidate decrypt keys, tried in order of likelihood:
        //   1. current ratchet  — most recent peer announces will use this
        //   2. ratchet ring, newest → oldest — in-flight messages encrypted
        //                         before one of our rotations (peers may not
        //                         have seen the new announce yet). SPEC §7.4
        //   3. long-term enc    — fallback for peers that don't track our
        //                         ratchet at all (Sideband sometimes does this)
        // See Identity.decryptCandidates / RATCHET_RING_SIZE.
        val candidates = id.decryptCandidates()
        val plaintext = runCatching { tokenCrypto.decrypt(pkt.payload, candidates, id.hash!!) }
            .onFailure { _events.tryEmit(EngineEvent.Log("decrypt fail: ${it.message}")) }
            .getOrNull() ?: return

        // Send a delivery proof on every successful decrypt — Sideband and
        // MeshChatX keep retransmitting opportunistic LXMF until they get
        // back a proof, even if we're already storing the message. We
        // always re-emit the proof on duplicates so a re-tx that crossed
        // our first proof in flight still gets acked.
        val fullHash = runCatching { computePacketFullHash(pkt, crypto) }.getOrNull()
        if (fullHash != null) {
            runCatching { sendDeliveryProof(fullHash, kind) }
                .onFailure { _events.tryEmit(EngineEvent.Log("proof send failed: ${it.message}")) }
        }

        // Dedup against the in-session set. Duplicates get re-acked above
        // but skip storage so the inbox doesn't fill with copies.
        val truncHashHex = fullHash?.let { io.github.thatsfguy.reticulum.protocol.TruncatedHash.of(it).hex }
        if (truncHashHex != null && !rememberIncomingData(truncHashHex)) {
            _events.tryEmit(EngineEvent.Log("dup data $truncHashHex (re-acked)"))
            return
        }

        // Guard the decode (audit M6): malformed msgpack inside an
        // otherwise-decryptable body must not throw out of here — the
        // codec now fails with a clean IllegalArgumentException.
        val msg = runCatching { unpackMessage(plaintext, ourDest, crypto) }
            .getOrElse {
                _events.tryEmit(EngineEvent.Log("opportunistic LXMF unpack failed: ${it.message}"))
                return
            }
        val sourceHashHex = msg.sourceHash.toHex()
        val dest = destinationRepo.get(sourceHashHex)

        val senderKey = dest?.publicKey?.takeIf { it.size == 64 }
        val variant = senderKey?.let {
            val senderId = Identity(crypto)
            senderId.loadFromPublicKey(it)
            verifyMessageSignature(msg, senderId, crypto)
        }
        // SECURITY (audit H2): the Token decrypt proved the bytes intact,
        // so a key we HAVE failing to verify the signature means the
        // message is forged/tampered — drop it rather than display
        // attacker content under the claimed sender's identity.
        if (senderKey != null && variant == null) {
            _events.tryEmit(EngineEvent.Log(
                "dropped opportunistic LXMF with invalid signature from $sourceHashHex — forged",
            ))
            return
        }

        val effectiveTimestamp = incomingSortTimestamp(sourceHashHex, msg.timestamp)
        val isUnverified = variant == null
        // MED-6 opt-in: when the user has chosen to reject unverified
        // messages entirely, drop on the floor instead of persisting +
        // notifying. This closes the first-contact phishing surface
        // where an attacker can craft an opportunistic LXMF from a
        // not-yet-known source_hash with attacker-chosen display name.
        // Default is false (preserve the legacy "show as unverified,
        // retroactively flip to verified once their announce arrives"
        // behaviour). Audit reference: 2026-05-13 MED-6.
        if (isUnverified && dropUnverifiedProvider()) {
            _events.tryEmit(EngineEvent.Log(
                "dropped unverified opportunistic msg from $sourceHashHex (user opted out)"
            ))
            return
        }
        // SPEC §5.7.4 stamp gate (see [stampGateAllows]). The delivery
        // proof already went out above, so a dropped message is not
        // retried by the sender — same as the telemetry-only path.
        if (!stampGateAllows(msg, ourDest, sourceHashHex, "opportunistic")) return
        // Reaction / reply dispatch (SPEC §5.9.8 / §5.9.9). A reaction
        // is an empty-body LXMF that applies to a previously-received
        // message; we merge it onto the target row's reactionsJson and
        // do NOT save a separate bubble. A reply rides on top of a
        // normal LXMF and just adds replyToMessageId to the saved row.
        // See extractReactionOrReply's kdoc.
        val aux = extractReactionOrReply(msg.fields)
        if (aux is ReactionOrReply.Reaction) {
            // Resolve + trust-gate the reactor (relay stamp honored only
            // via the delivering relay; else the source). Always an
            // identity hash; skip if it can't be resolved
            // (dest-vs-identity / spoof).
            val reactor = resolveReactor(aux, sourceHashHex)
            if (reactor == null) {
                _events.tryEmit(EngineEvent.Log(
                    "reaction ${aux.emoji} from $sourceHashHex dropped — reactor identity unknown"
                ))
            } else {
                val applied = messageRepo.applyReaction(
                    aux.reactionTo, aux.emoji, reactor,
                )
                _events.tryEmit(EngineEvent.Log(
                    if (applied) "reaction ${aux.emoji} from $sourceHashHex applied to ${aux.reactionTo.take(16)}…"
                    else "reaction ${aux.emoji} from $sourceHashHex dropped — target ${aux.reactionTo.take(16)}… not found locally"
                ))
            }
            return
        }
        // Telemetry-only LXMF (issue #49): nothing to render, so don't
        // store or notify — the delivery proof already went out above,
        // so the sender won't retry. See [isTelemetryOnlyLxmf].
        if (isTelemetryOnlyLxmf(msg.content, msg.title, msg.fields)) {
            _events.tryEmit(EngineEvent.Log(
                "telemetry-only LXMF from $sourceHashHex — ignored (no displayable content)"
            ))
            return
        }
        val replyToMessageId = (aux as? ReactionOrReply.Reply)?.replyTo
        // Compute the canonical LXMF message_id so future reactions /
        // replies that target this row can find it. Hex string, 64
        // chars (32-byte SHA-256).
        val messageIdHex = io.github.thatsfguy.reticulum.lxmf.LxmfStamp
            .computeMessageId(ourDest, msg.sourceHash, msg.msgpackForId, crypto).toHex()
        // SECURITY (audit M4): durable replay dedup. rememberIncomingData
        // above is an in-memory 256-entry set lost on restart and rolled
        // by volume; the canonical message_id check is restart-durable.
        if (messageRepo.getByMessageId(messageIdHex) != null) {
            _events.tryEmit(EngineEvent.Log(
                "duplicate opportunistic LXMF $messageIdHex — already stored, dropping",
            ))
            return
        }
        // Opportunistic single-packet LXMF in practice never carries an
        // image (the 360-byte MTU can't fit even a step-3 JPEG), but
        // extract anyway for symmetry with the link-delivered path —
        // a future tighter SDU or a non-standard peer could surprise
        // us. The 32 KB ceiling makes this safe regardless.
        val (imageBytes, imageRawSize) = extractImageField(msg.fields)
        if (imageBytes == null && imageRawSize > 0) {
            _events.tryEmit(EngineEvent.Log(
                "opportunistic msg from $sourceHashHex: image field ${imageRawSize} B > ${INBOUND_ATTACHMENT_MAX_BYTES} B — dropped"
            ))
        }
        // LXMF FIELD_FILE_ATTACHMENTS (key 5, SPEC §5.9.7) — keep the
        // first file (Sideband sends one per message).
        val oppFile = extractFileAttachments(msg.fields).firstOrNull()
        val oppAudio = extractAudioField(msg.fields)
        val savedId = messageRepo.save(StoredMessage(
            contactHash = sourceHashHex,
            direction = "incoming",
            content = boundStoredText(msg.content),
            title = boundStoredText(msg.title),
            timestamp = effectiveTimestamp,
            state = if (!isUnverified) "verified" else "unverified",
            attempts = 0,
            lastAttempt = 0,
            // Stash the LXMF plaintext on unverified rows so we can
            // re-run verifyMessageSignature once the sender's announce
            // (and identity) shows up, and flip "unverified" → "verified"
            // retroactively. The plaintext is already decrypted local
            // bytes — no extra secret storage. Bounded (audit L1): an
            // oversized plaintext is dropped rather than stored (the row
            // stays unverified, which it already is).
            rawPacket = boundStoredRawPacket(if (isUnverified) plaintext else null),
            rssi = rssi,
            hopCount = pkt.hops,
            meshHops = meshHops,
            messageId = messageIdHex,
            replyToMessageId = replyToMessageId,
            // v1.1.39 — opportunistic-path twin of the link path's
            // arrivedViaDest rule. On a fwdsvc rebroadcast the
            // source_hash IS the relay's destHash (fwdsvc re-signs
            // as itself — the stable part of its wire contract), so
            // storing source_hash here yields the right routing
            // destination at send time for fwdsvc relays AND for
            // direct 1:1 chats (where it equals the conversation
            // peer, making the override a harmless no-op). Which
            // path a fanout copy arrives by (opportunistic vs link)
            // is fwdsvc's delivery policy and changes across its
            // releases — the rule here works for both, so don't
            // encode that policy in this codebase.
            arrivedViaDest = sourceHashHex,
        ).withImage(imageBytes).withFile(oppFile).withAudio(oppAudio))
        _events.tryEmit(EngineEvent.MessageReceived(
            messageId = savedId,
            contactHash = sourceHashHex,
            content = msg.content,
            verified = !isUnverified,
        ))

        // Active credential fetch: ask the network for this sender's
        // identity so the next message verifies, and so the announce
        // also drives the retroactive re-verify path on this message.
        // Dedup per session — one path request per unknown sender.
        if (isUnverified && pathRequestsSent.addBounded(sourceHashHex)) {
            runCatching { requestPath(msg.sourceHash) }
                .onSuccess { _events.tryEmit(EngineEvent.Log("path? for unverified sender $sourceHashHex")) }
                .onFailure { _events.tryEmit(EngineEvent.Log("path? failed for $sourceHashHex: ${it.message}")) }
        }
    }

    /**
     * Emit a Reticulum delivery proof for an opportunistic DATA packet
     * we just decrypted. Wire format (implicit-proof default):
     *
     *   byte 0 : flags = 0x03 (HEADER_1 | DEST_SINGLE | PACKET_PROOF)
     *   byte 1 : hops = 0
     *   2..17  : truncHash[:16]   — the original DATA packet's full hash
     *   byte 18: context = 0x00 (NONE)
     *   19..82 : Ed25519 signature over the FULL 32-byte packet hash
     *
     * The dest_hash field is the original packet's truncated hash (NOT a
     * destination hash), which is how relays match the proof back to the
     * sender via Transport.reverse_table[truncHash]. Total: 83 bytes.
     */
    private suspend fun sendDeliveryProof(fullPacketHash: ByteArray, kind: TransportKind) {
        if (transports[kind] == null) return
        val id = ensureIdentity()
        val truncHash = fullPacketHash.copyOfRange(0, 16)
        val signature = id.sign(fullPacketHash)
        val proofPacket = buildPacket(
            headerType = HEADER_1,
            destType = DEST_SINGLE,
            packetType = PACKET_PROOF,
            destHash = truncHash,
            context = CTX_NONE,
            payload = signature,
        )
        sendOn(kind, proofPacket)
        _events.tryEmit(EngineEvent.Log("→ proof for ${truncHash.toHex()} on $kind"))
    }

    /** Returns true if [hashHex] was newly added (caller should treat
     *  the packet as fresh), false if we'd already seen it. Bounded
     *  LRU. */
    private fun rememberIncomingData(hashHex: String): Boolean {
        if (hashHex in seenIncomingDataHashes) return false
        seenIncomingDataHashes.add(hashHex)
        if (seenIncomingDataHashes.size > seenIncomingDataCap) {
            val it = seenIncomingDataHashes.iterator()
            it.next(); it.remove()
        }
        return true
    }

    /** Same shape as [rememberIncomingData] but for announce packets. */
    private fun rememberAnnounce(hashHex: String): Boolean {
        if (hashHex in seenAnnounceHashes) return false
        seenAnnounceHashes.add(hashHex)
        if (seenAnnounceHashes.size > seenAnnounceCap) {
            val it = seenAnnounceHashes.iterator()
            it.next(); it.remove()
        }
        return true
    }

    // ====================================================================
    //  Reticulum Relay Chat (RRC) — experimental, gated by the
    //  `experimentalRrc` preference. None of this is reachable from the UI
    //  until the Rooms screen lands; the methods fail fast when [rrcRepo]
    //  is null (the experimental flag off / tests).
    // ====================================================================

    /** A live RRC session: the protocol state machine plus the
     *  [LinkSession] it rides. Keyed in [rrcSessions] by hub destHash. */
    private class ActiveRrcSession(
        val hubDestHash: String,
        val linkIdHex: String,
        val linkSession: LinkSession,
        val rrcSession: RrcSession,
    )

    /** Open RRC sessions, keyed by hub destination hash. Guarded by
     *  [sessionsLock] alongside [activeSessions]. */
    private val rrcSessions: MutableMap<String, ActiveRrcSession> = mutableMapOf()

    /** RrcEvent → RrcRepository bridge, built once when RRC storage is
     *  configured. Null mirrors [rrcRepo] being null. */
    private val rrcPersistence: RrcPersistence? by lazy {
        rrcRepo?.let { repo ->
            RrcPersistence(repo, nowMs) { line -> _events.tryEmit(EngineEvent.Log(line)) }
        }
    }

    /** Persist + surface one RRC event. [RrcSession.onEvent] is a plain
     *  (non-suspend) callback, so persistence is launched on [scope]. */
    private fun onRrcEvent(hubDestHash: String, event: RrcEvent) {
        _events.tryEmit(EngineEvent.RrcActivity(hubDestHash, event))
        // On every WELCOME (initial connect, reconnect, or re-HELLO),
        // re-JOIN the rooms we have persisted as joined — a fresh session
        // leaves the hub with no memory of our membership.
        if (event is RrcEvent.Welcomed) {
            scope.launch {
                runCatching { autoRejoinRooms(hubDestHash) }
                    .onFailure { _events.tryEmit(EngineEvent.Log("rrc auto-rejoin failed: ${it.message}")) }
            }
        }
        val persistence = rrcPersistence ?: return
        scope.launch {
            runCatching { persistence.onEvent(hubDestHash, event) }
                .onFailure { _events.tryEmit(EngineEvent.Log("rrc persist failed: ${it.message}")) }
        }
    }

    /**
     * Re-JOIN every room persisted as joined for [hubDestHash]. Run on
     * each WELCOME: a freshly (re)established session's hub does not know
     * which rooms we were in, so a persisted `joined=true` room would
     * otherwise display as joined while the hub never fans its messages
     * to us — the "leave then join to make it work" gap.
     */
    private suspend fun autoRejoinRooms(hubDestHash: String) {
        val repo = rrcRepo ?: return
        val active = sessionsLock.withLock { rrcSessions[hubDestHash] } ?: return
        val joined = repo.getRoomsForHub(hubDestHash).filter { it.joined }
        if (joined.isEmpty()) return
        for (room in joined) {
            runCatching { active.rrcSession.join(room.name) }
                .onFailure {
                    _events.tryEmit(EngineEvent.Log("auto-rejoin ${room.name} failed: ${it.message}"))
                }
        }
        _events.tryEmit(EngineEvent.Log("auto-rejoined ${joined.size} room(s) on $hubDestHash"))
    }

    /**
     * Open (or reuse) an RRC session to the hub at [hubDestHash]: build a
     * Reticulum Link, identify on it, then drive the HELLO→WELCOME
     * handshake. Returns only once the hub has answered WELCOME, so a
     * success here means [joinRrcRoom] / [sendRrcMessage] are usable;
     * the session then sits in [rrcSessions] and the engine pump routes
     * inbound CTX_NONE link DATA into it.
     *
     * Every outcome is also reported on [EngineEvent.RrcActivity] —
     * [RrcEvent.Welcomed] for a fresh handshake, [RrcEvent.SessionResumed]
     * when the session was already up, [RrcState.CLOSED] on failure —
     * because the UI's per-hub state is rebuilt from that stream alone
     * and a silent return leaves it stuck mid-connect.
     *
     * Link establishment mirrors [syncPropagation] — §2.3 HEADER_2
     * conversion for multi-hop hubs, affinity-routed LINKREQUEST,
     * adaptive proof timeout. RRC chat requires the hub to know our
     * verified identity (it rewrites the envelope `K_SRC` from the link
     * identity), so we always send a §6.6 LINKIDENTIFY after LRPROOF —
     * unlike NomadNet browsing, where identifying is an opt-in.
     */
    suspend fun openRrcSession(hubDestHash: String, nick: String? = null): Result<Unit> = runCatching {
        val repo = rrcRepo ?: error("RRC storage not configured")
        val dest = destinationRepo.get(hubDestHash) ?: error("Unknown destination $hubDestHash")
        require(dest.publicKey.size == 64) {
            "No public key for $hubDestHash yet — wait for an announce"
        }
        if (!hasAnyTransport()) error("No transport attached — connect on the Settings tab first")

        val identity = ensureIdentity()
        val ourIdentityHash = identity.hash ?: error("identity has no hash")
        val proofTimeout = proofTimeoutForHops(dest.hopCount)

        // Reuse an already-ACTIVE session rather than stacking a second
        // link — but ALWAYS say so with an event.
        //
        // This used to `return` silently, which is what left the Rooms
        // UI spinning "Connecting…" with no way out. The volatile
        // per-hub state (connecting / welcomed / hub name) lives in the
        // UI layer and is rebuilt only from this event stream, so an
        // Android Activity recreated while the foreground service kept
        // its links would restore every live hub, get success with no
        // event back, and latch the spinner on all of them at once —
        // with the Disconnect button hidden behind `welcomed`, leaving
        // force-stop as the only recovery.
        val existing = sessionsLock.withLock { rrcSessions[hubDestHash] }
        if (existing != null) {
            // Live means BOTH: the link says ACTIVE, and the engine pump
            // still has a route to it. `LinkSession.dispose()` does not
            // flip `link.state`, so the first check alone will happily
            // call a session live that nothing can deliver inbound to —
            // the shape behind the "connected but /who never answers"
            // report. Either half missing means rebuild.
            val pumped = sessionsLock.withLock { activeSessions.containsKey(existing.linkIdHex) }
            val linkLive = pumped &&
                existing.linkSession.link.state == io.github.thatsfguy.reticulum.link.LinkState.ACTIVE
            when {
                linkLive && existing.rrcSession.state == RrcState.WELCOMED -> {
                    _events.tryEmit(EngineEvent.Log("[rrc] reusing welcomed session for $hubDestHash"))
                    onRrcEvent(
                        hubDestHash,
                        RrcEvent.SessionResumed(
                            existing.rrcSession.hubName,
                            existing.rrcSession.limits,
                        ),
                    )
                    return@runCatching
                }
                // A handshake is already in flight (HELLO sent, WELCOME
                // outstanding). Wait on it rather than racing a second
                // link at the same hub; the in-flight opener owns the
                // teardown if it never lands.
                linkLive && existing.rrcSession.state == RrcState.CONNECTING -> {
                    _events.tryEmit(EngineEvent.Log("[rrc] handshake already in flight for $hubDestHash"))
                    if (existing.rrcSession.awaitWelcome(proofTimeout)) {
                        onRrcEvent(
                            hubDestHash,
                            RrcEvent.SessionResumed(
                                existing.rrcSession.hubName,
                                existing.rrcSession.limits,
                            ),
                        )
                        return@runCatching
                    }
                    error("hub did not answer HELLO within ${proofTimeout / 1000}s")
                }
                // CLOSED, or a link that has already gone away: drop the
                // corpse and build a fresh one. Before this, a stale
                // entry here was reused forever and only a process kill
                // (force-stop) could clear it.
                else -> {
                    _events.tryEmit(EngineEvent.Log("[rrc] discarding dead session for $hubDestHash"))
                    runCatching { existing.rrcSession.close() }
                }
            }
        }

        // Make sure the hub has a persisted row so it shows in the
        // Rooms list even before WELCOME arrives. lastConnectedAt is
        // stamped later by RrcPersistence on the Welcomed event.
        if (repo.getHub(hubDestHash) == null) {
            repo.upsertHub(
                io.github.thatsfguy.reticulum.store.StoredRrcHub(
                    destHash = hubDestHash,
                    displayName = dest.effectiveDisplayName,
                    nick = nick,
                    addedAt = nowMs(),
                ),
            )
        }

        val targetSigPub = dest.publicKey.copyOfRange(32, 64)
        val (link, requestData) = Link.createInitiator(
            peerLongTermSigPub = targetSigPub,
            peerDestHash = dest.destHash,
            crypto = crypto,
            nowMs = nowMs(),
            linkCost = linkCostFor(dest),
            dispatcher = computeDispatcher,
        )
        // §2.3 LINKREQ conversion — see fetchNomadPage for the full why.
        val useHeader2Lr = dest.hopCount > 1 && nextHopFor(dest) != null
        val linkReqPacket = buildPacket(
            headerType = if (useHeader2Lr) HEADER_2 else HEADER_1,
            transportType = if (useHeader2Lr) TRANSPORT_TRANSPORT else TRANSPORT_BROADCAST,
            destType = DEST_SINGLE,
            packetType = PACKET_LINKREQ,
            destHash = dest.destHash,
            transportId = if (useHeader2Lr) nextHopFor(dest) else null,
            payload = requestData,
        )
        val parsed = parsePacket(linkReqPacket) ?: error("self-parse failed")
        link.setLinkIdFromPacket(parsed)
        val linkIdHex = link.linkId!!.toHex()

        // Circular wiring: the LinkSession needs an onLinkData sink (the
        // RrcSession), and the RrcSession needs an RrcLink that sends
        // over the LinkSession. Break it with a captured `var`.
        var rrcSession: RrcSession? = null
        val linkSession = LinkSession(
            link = link,
            crypto = crypto,
            sender = { pkt -> sendForLink(linkIdHex, pkt) },
            nowMs = nowMs,
            logger = { line -> _events.tryEmit(EngineEvent.Log("[rrc $linkIdHex] $line")) },
            onLinkData = { frame -> rrcSession?.onInbound(frame) },
            onResourceData = { bytes -> rrcSession?.onResourcePayload(bytes) },
            onClosed = { reason ->
                // Stale-link teardown — surface it and flip the session
                // CLOSED so the UI stops showing a dead link as connected.
                onRrcEvent(hubDestHash, RrcEvent.HubError(null, "connection lost: $reason"))
                rrcSession?.close()
            },
        )
        val rrcLink = object : RrcLink {
            override suspend fun send(frame: ByteArray) = linkSession.sendData(frame)
            override fun close() {
                // The single RRC teardown path — RrcSession.close()
                // routes here. Idempotent map removes.
                scope.launch {
                    sessionsLock.withLock {
                        activeSessions.remove(linkIdHex)
                        // Only unmap the hub if THIS link is still the
                        // one registered for it — a reconnect may have
                        // already put a newer session in the slot, and
                        // evicting that would strand a live link with
                        // no route back to the UI.
                        if (rrcSessions[hubDestHash]?.linkIdHex == linkIdHex) {
                            rrcSessions.remove(hubDestHash)
                        }
                    }
                    runCatching { linkSession.dispose() }
                    _events.tryEmit(EngineEvent.Log("[rrc $linkIdHex] session closed"))
                }
            }
        }
        rrcSession = RrcSession(
            ourIdentityHash = ourIdentityHash,
            link = rrcLink,
            nowMs = nowMs,
            nick = nick,
            onEvent = { event -> onRrcEvent(hubDestHash, event) },
            logger = { line -> _events.tryEmit(EngineEvent.Log("[rrc $linkIdHex] $line")) },
            sha256 = { data -> crypto.sha256(data) },
        )

        sessionsLock.withLock { activeSessions[linkIdHex] = linkSession }
        try {
            primePath(
                destHash = dest.destHash,
                requestPath = { hash -> requestPath(hash) },
                delayMs = { ms -> delay(ms) },
                settleMs = pathSettleMs(),
                onPathFailure = { _events.tryEmit(EngineEvent.Log("[rrc $linkIdHex] path? failed: ${it.message}")) },
            )
            sendToDestination(hubDestHash, linkReqPacket)
            _events.tryEmit(EngineEvent.Log("rrc link → $hubDestHash (link_id=$linkIdHex)"))

            when (val proof = linkSession.awaitProof(proofTimeout)) {
                is LinkSession.ProofResult.Validated -> linkSession.startKeepalive(scope)
                is LinkSession.ProofResult.Invalid ->
                    error("LRPROOF rejected: ${proof.reason}. ${linkSession.diagnosticSummary()}")
                LinkSession.ProofResult.Timeout ->
                    error("no LRPROOF within ${proofTimeout / 1000}s — RRC hub may be down")
            }

            // §6.6 LINKIDENTIFY — RRC needs our verified identity on the
            // link so the hub can rewrite the envelope K_SRC.
            val identifyCipher = link.buildIdentifyPayload(identity)
            val identifyPacket = buildPacket(
                destType = io.github.thatsfguy.reticulum.protocol.DEST_LINK,
                packetType = PACKET_DATA,
                destHash = link.linkId!!,
                context = io.github.thatsfguy.reticulum.protocol.CTX_LINKIDENTIFY,
                payload = identifyCipher,
            )
            sendForLink(linkIdHex, identifyPacket)
            _events.tryEmit(EngineEvent.Log("[rrc $linkIdHex] → LINKIDENTIFY"))
            // Small settle so the hub binds our identity before HELLO.
            delay(250L)

            val active = ActiveRrcSession(hubDestHash, linkIdHex, linkSession, rrcSession)
            sessionsLock.withLock { rrcSessions[hubDestHash] = active }
            rrcSession.start()  // sends HELLO; hub replies WELCOME

            // Success means welcomed, not "HELLO written to the link".
            // A hub that takes the link but never answers HELLO — one
            // that restarted behind a link we still think is ACTIVE, the
            // usual shape after a long backgrounding — otherwise gave
            // the caller a success with no WELCOME event behind it, and
            // nothing left to resolve its "Connecting…" state.
            if (!rrcSession.awaitWelcome(proofTimeout)) {
                error("no WELCOME within ${proofTimeout / 1000}s — hub took the link but did not answer HELLO")
            }
        } catch (e: Throwable) {
            // CLOSED tells the UI the attempt is over; without it a
            // caller that was cancelled mid-handshake has no event.
            runCatching { rrcSession.close() }
            // NonCancellable: this also runs when the caller cancelled
            // the connect (the Rooms UI's Cancel), and a cancelled
            // coroutine cannot take a Mutex — the cleanup would be
            // skipped and the half-built session leaked into the maps.
            withContext(NonCancellable) {
                sessionsLock.withLock {
                    activeSessions.remove(linkIdHex)
                    if (rrcSessions[hubDestHash]?.linkIdHex == linkIdHex) {
                        rrcSessions.remove(hubDestHash)
                    }
                }
            }
            runCatching { linkSession.dispose() }
            throw e
        }
    }

    /** Look up a live RRC session or fail with a clear message. */
    private suspend fun requireRrcSession(hubDestHash: String): ActiveRrcSession =
        sessionsLock.withLock { rrcSessions[hubDestHash] }
            ?: error("No open RRC session for $hubDestHash — call openRrcSession first")

    /**
     * JOIN [room] on an open RRC session. Membership is persisted
     * optimistically (joined = true) so an auto-rejoin after a
     * reconnect knows which rooms to re-enter; a hub ERROR would be
     * surfaced via [EngineEvent.RrcActivity] for the UI to react to.
     */
    @Throws(Exception::class)
    suspend fun joinRrcRoom(hubDestHash: String, room: String, key: String? = null) {
        // Lower-case the room name (see normalizeRrcRoom) so the wire
        // JOIN, the rrc_room storage row, and the hub's fan-out all
        // agree — the Python hub normalises, the Go hub does not.
        val r = normalizeRrcRoom(room)
        val active = requireRrcSession(hubDestHash)
        active.rrcSession.join(r, key)
        rrcRepo?.upsertRoom(
            io.github.thatsfguy.reticulum.store.StoredRrcRoom(
                hubHash = hubDestHash, name = r, joined = true, lastActivityAt = nowMs(),
            ),
        )
    }

    /**
     * PART [room]; the room's `joined` flag is cleared in storage.
     *
     * The storage key is [room] exactly as passed — i.e. the stored
     * row's own name. A room joined before room-name lowercasing
     * landed is still keyed by its original casing (`#General`), so
     * normalising here would miss its row and leave it stuck "joined".
     * `RrcSession.part` still lowercases the name for the wire.
     */
    @Throws(Exception::class)
    suspend fun partRrcRoom(hubDestHash: String, room: String) {
        val active = requireRrcSession(hubDestHash)
        active.rrcSession.part(room)
        rrcRepo?.setRoomJoined(hubDestHash, room, false)
    }

    /**
     * Remove [room] from local storage entirely — the room row and its
     * cached message history ([RrcRepository.deleteRoom] cascades).
     * Local housekeeping: unlike [partRrcRoom] it needs no open
     * session. When a live session does exist the room is PARTed on
     * the hub first so the user isn't left a silent member there —
     * best-effort, and never blocks the local delete.
     */
    @Throws(Exception::class)
    suspend fun deleteRrcRoom(hubDestHash: String, room: String) {
        val active = sessionsLock.withLock { rrcSessions[hubDestHash] }
        if (active != null) {
            runCatching { active.rrcSession.part(room) }
        }
        rrcRepo?.deleteRoom(hubDestHash, room)
    }

    /** Ask the hub for its registered public-room list (`/list`). The
     *  reply surfaces as [RrcEvent.RoomList] on [EngineEvent.RrcActivity]. */
    @Throws(Exception::class)
    suspend fun browseRrcRooms(hubDestHash: String) {
        val active = requireRrcSession(hubDestHash)
        active.rrcSession.requestRoomList()
    }

    /**
     * Set the RRC nick (username) for [hubDestHash] — the `/nick`
     * command, and the Rooms UI's nick editor. Applied to a live
     * session at once and persisted on the hub row so [openRrcSession]
     * reuses it next time. Storage is a no-op when the hub is unknown
     * or RRC storage isn't configured; a live session is still renamed.
     */
    @Throws(Exception::class)
    suspend fun setRrcHubNick(hubDestHash: String, nick: String?) {
        val clean = nick?.trim()?.ifBlank { null }
        // A live session takes it immediately: the nick rides K_NICK on
        // every envelope, so there is nothing to renegotiate and no
        // reason to make the user reconnect to be called by their name.
        val active = sessionsLock.withLock { rrcSessions[hubDestHash] }
        if (active != null) {
            active.rrcSession.setNick(clean)
            for (room in active.rrcSession.rooms) {
                onRrcEvent(
                    hubDestHash,
                    RrcEvent.RoomSystemMessage(
                        room,
                        "you are now known as " + (clean ?: "(unnamed)"),
                    ),
                )
            }
        }
        val repo = rrcRepo ?: return
        val hub = repo.getHub(hubDestHash) ?: return
        repo.upsertHub(hub.copy(nick = clean))
    }

    /**
     * Submit one composer line typed in [room] on [hubDestHash].
     *
     * The composer is a command line, not just a text field: RRC is
     * IRC-shaped and the hub consumes any MSG body starting with `/`
     * (`client-parity.md` §2). [RrcCommands.parse] decides what the
     * line means — chat, an action, a command the *client* owns
     * (`/join`, `/part`, `/nick`, `/clear`), or a command to forward —
     * and this dispatches it. Everything that is not chat renders as an
     * inline system line in [room] rather than a message.
     *
     * Kept under the old name because it is the one entry point both
     * platforms' UIs already call.
     */
    @Throws(Exception::class)
    suspend fun sendRrcMessage(
        hubDestHash: String,
        room: String,
        text: String,
        replyToMsgId: String? = null,
    ) {
        // Lower-case the room name so the wire MSG and the persisted
        // outgoing row agree with the hub's fan-out (see normalizeRrcRoom).
        val r = normalizeRrcRoom(room)
        val live = sessionsLock.withLock { rrcSessions[hubDestHash] }
        // Rooms we can name: what we have joined here, plus every room
        // stored for this hub. Only used to decide whether a command's
        // first argument is already a room name.
        val known = buildSet {
            live?.rrcSession?.rooms?.let { addAll(it) }
            rrcRepo?.getRoomsForHub(hubDestHash)?.forEach { add(it.name) }
        }
        // Which outcomes need a live session is decided per branch, not
        // up front: clearing this device's copy of a transcript, fixing
        // your nick, and being told a command's usage are all things the
        // user may reasonably do while the hub is unreachable.
        when (val input = RrcCommands.parse(text, currentRoom = r, knownRooms = known)) {
            is RrcInput.Chat ->
                sendRrcChat(
                    requireRrcSession(hubDestHash), hubDestHash, r, input.text,
                    action = false, replyToMsgId = replyToMsgId,
                )
            // An action carries no reply anchor: `reply()` builds a MSG,
            // and a `/me` is about the room rather than a response to
            // one line in it. Typing `/me …` into a reply composer
            // therefore sends the action and drops the anchor.
            is RrcInput.Action ->
                sendRrcChat(requireRrcSession(hubDestHash), hubDestHash, r, input.text, action = true)
            is RrcInput.Join -> joinRrcRoom(hubDestHash, input.room, input.key)
            is RrcInput.Part -> partRrcRoom(hubDestHash, input.room)
            is RrcInput.Nick -> setRrcHubNick(hubDestHash, input.nick)
            is RrcInput.ClearHistory -> {
                rrcRepo?.deleteMessagesForRoom(hubDestHash, input.room)
                onRrcEvent(
                    hubDestHash,
                    RrcEvent.RoomSystemMessage(input.room, "cleared this room's history on this device"),
                )
            }
            // Not chat: the hub command-dispatches it and answers with a
            // NOTICE / ERROR that RrcSession attributes back to this
            // room. Deliberately NOT recorded as an outgoing message —
            // sendCommand emits the system-line echo itself.
            is RrcInput.HubCommand ->
                requireRrcSession(hubDestHash).rrcSession.sendCommand(r, input.text)
            // A client-side refusal (a usage hint). Nothing goes to the
            // hub; the user still gets an answer, in the room, where
            // they typed the question.
            is RrcInput.Notice ->
                onRrcEvent(hubDestHash, RrcEvent.RoomSystemMessage(r, input.text))
            RrcInput.Empty -> Unit
        }
    }

    /** Send one chat line and persist the outgoing row — [RrcSession]
     *  emits no event for our own sends. */
    private suspend fun sendRrcChat(
        active: ActiveRrcSession,
        hubDestHash: String,
        room: String,
        text: String,
        action: Boolean,
        replyToMsgId: String? = null,
    ) {
        // sendMessage / sendAction / sendReply return the envelope K_ID;
        // the outgoing row is keyed on it so the hub's fan-out echo
        // dedups against it instead of showing the message a second time.
        val anchor = replyToMsgId?.let { runCatching { it.hexToBytes() }.getOrNull() }
        val msgId = when {
            action -> active.rrcSession.sendAction(room, text)
            anchor != null -> active.rrcSession.sendReply(room, text, anchor)
            else -> active.rrcSession.sendMessage(room, text)
        }
        val identity = ensureIdentity()
        rrcPersistence?.recordOutgoing(
            hubHash = hubDestHash,
            room = room,
            senderIdHash = identity.hash ?: ByteArray(0),
            nick = active.rrcSession.nick,
            text = text,
            timestamp = nowMs(),
            msgId = msgId,
            replyToMsgId = if (anchor != null) replyToMsgId else null,
        )
    }

    /**
     * React to the RRC message [targetMsgId] in [room], or remove that
     * reaction when [retract] is set (`rrc-extensions.md`).
     *
     * Applied locally as well as sent. The hub fans every message out to
     * all members including the sender, so our own reaction comes back
     * and is applied a second time — which is harmless precisely because
     * apply and retract are idempotent, and means the UI updates now
     * rather than after a round trip over a slow link.
     */
    @Throws(Exception::class)
    suspend fun sendRrcReaction(
        hubDestHash: String,
        room: String,
        targetMsgId: String,
        emoji: String,
        retract: Boolean = false,
    ) {
        val active = requireRrcSession(hubDestHash)
        val r = normalizeRrcRoom(room)
        val target = targetMsgId.hexToBytes()
        active.rrcSession.sendReaction(r, target, emoji, retract)
        val identity = ensureIdentity()
        rrcRepo?.applyReaction(
            hubHash = hubDestHash,
            room = r,
            msgId = targetMsgId,
            emoji = emoji,
            senderHex = (identity.hash ?: ByteArray(0)).toHex(),
            retract = retract,
        )
    }

    /** Close an RRC session and tear its link down. Idempotent. */
    /**
     * Tear down the cached NomadNet link to [destinationHash], if any.
     *
     * A link established for a page fetch is kept in [nomadLinks] and
     * reused, which is what makes intra-node navigation (index → about
     * → help) cost one LRPROOF instead of three. Nothing reaps it: it
     * lives until the peer or the transport drops it, sending keepalives
     * the whole time.
     *
     * That is the right trade while the user is reading that node. It
     * stops being the right trade when they close the tab, which is the
     * one moment we know for certain they are done — so the browser
     * calls this then. On LoRa a keepalive stream for a page nobody is
     * looking at is airtime spent on nothing.
     *
     * Deliberately NOT called when a tab merely loses focus: switching
     * between two open tabs is common, and a fresh handshake per switch
     * costs far more than the keepalive it would save.
     */
    suspend fun closeNomadLink(destinationHash: String) {
        val removed = sessionsLock.withLock { nomadLinks.remove(destinationHash) } ?: return
        sessionsLock.withLock { activeSessions.remove(removed.linkIdHex) }
        runCatching { removed.session.dispose() }
        _events.tryEmit(EngineEvent.Log("[${removed.linkIdHex}] nomad link closed (tab closed)"))
    }

    @Throws(Exception::class)
    suspend fun closeRrcSession(hubDestHash: String) {
        val active = sessionsLock.withLock { rrcSessions[hubDestHash] } ?: return
        // RrcSession.close() → RrcLink.close() does the map removal +
        // link dispose (the single teardown path).
        runCatching { active.rrcSession.close() }
    }

    sealed class EngineEvent {
        data class Log(val line: String) : EngineEvent()
        data class MessagableSeen(val hash: String, val displayName: String, val rssi: Int?, val appName: String?) : EngineEvent()
        data class NodeSeen(val hash: String, val displayName: String, val rssi: Int?, val appName: String?) : EngineEvent()
        data class MessageReceived(
            val messageId: Long,
            val contactHash: String,
            val content: String,
            val verified: Boolean,
        ) : EngineEvent()
        /** An [RrcEvent] from a live RRC session, tagged with the hub
         *  destination hash it came from. The experimental Rooms UI
         *  observes these to drive its hub / room / chat views. */
        data class RrcActivity(
            val hubDestHash: String,
            val event: RrcEvent,
        ) : EngineEvent()
        /** Sender-side delivery progress for an outbound Resource
         *  (LXMF image / file attachment). [percent] is a monotonic
         *  0..100 — max of the peer's REQ-inferred consecutive height
         *  and distinct-parts-served — see `LinkSession.sendResource`
         *  `onProgress`. [bytesSent] counts each part's ciphertext once
         *  (first serve only; re-serves during loss recovery don't
         *  advance it) and [totalBytes] is the advertised transfer
         *  size, so the UI can render rate + ETA. Emitted only for
         *  attachment-bearing sends; text-only DATA goes through
         *  `sendDataAndAwaitProof` and has no resource-level state to
         *  report. Hits 100 on confirmed delivery; on timeout the
         *  last partial value remains. UX consumer keys by msgId. */
        /** What an outgoing message is doing right now, as a short
         *  phrase for its chat bubble ("connecting · try 2/3"). Emitted
         *  at each stage of the send and retry schedule, so a user can
         *  see that a slow message is still being worked on. [label]
         *  null clears it. The row's state stays authoritative: a UI
         *  shows the label only while the message is not yet
         *  delivered or failed. */
        data class SendStatus(
            val messageId: Long,
            val label: String?,
        ) : EngineEvent()
        data class ResourceProgress(
            val messageId: Long,
            val percent: Int,
            val bytesSent: Long = 0L,
            val totalBytes: Long = 0L,
        ) : EngineEvent()
        /** Receiver-side transfer progress for an inbound Resource on a
         *  peer-initiated link (an incoming LXMF image / file). 0 fires
         *  on RESOURCE_ADV accept, then once per integer-percent change
         *  as parts land, 100 when the segment reassembles (the message
         *  row itself arrives via the normal inbox path moments later).
         *  [contactHash] is the LINKIDENTIFY-verified peer destination
         *  hex — null when the peer never identified, in which case the
         *  UI can't attribute the transfer to a conversation and should
         *  ignore it. Bytes are ciphertext-side (advertised
         *  transferSize) so rate readouts track the air. */
        data class InboundResourceProgress(
            val contactHash: String?,
            val percent: Int,
            val bytesReceived: Long,
            val totalBytes: Long,
        ) : EngineEvent()
    }

    /** [KissTcp] = a KISS TNC reached over TCP (typically a software
     *  modem like modem73 on `127.0.0.1:8001`) — radio, not internet. */
    enum class TransportKind { Ble, BtClassic, Tcp, Usb, KissTcp }

    /** Connection state plus the wall-clock millis when [transport]
     *  last changed. UI uses changedAtMs to show "Connecting (12s)…"
     *  so the user can tell a slow-but-working connection apart from
     *  a wedged one. */
    data class ConnectionState(
        val transport: TransportState,
        val kind: TransportKind?,
        val changedAtMs: Long = 0L,
    )
}

/**
 * Maps a sender-claimed LXMF timestamp onto a value safe to use as the
 * chat sort key.
 *
 * Two failure modes get rewritten to our local arrival time [nowMs]:
 *   1. Pre-2020 — sender is a clockless RNode emitting seconds-since-boot
 *      (CLAUDE.md gotcha #4). Tiny values would sort at the very top of
 *      the conversation.
 *   2. Future-from-our-perspective — sender's wall clock runs ahead of
 *      ours. Without clamping, their message gets sorted *after* the
 *      reply the user just typed (which uses our [nowMs]), so the reply
 *      appears above the message it's replying to. Happens "occasionally"
 *      across mesh peers with variably-synced clocks.
 *
 * Reasonable-past values pass through so a working sender clock still
 * drives the displayed timestamp; ordering is only nudged when the sender
 * clock would otherwise corrupt the conversation flow.
 */
internal fun correctClocklessTimestamp(senderSeconds: Double, nowMs: Long): Long {
    val senderMs = (senderSeconds * 1000.0).toLong()
    if (senderMs < 1_577_836_800_000L) return nowMs
    if (senderMs > nowMs) return nowMs
    return senderMs
}

/** How far behind our latest send an incoming message may be and still be
 *  moved after it. Wider than ordinary clock drift; narrow enough that a
 *  message written well before our send keeps its place. */
internal const val RECENT_SEND_ORDER_WINDOW_MS: Long = 120_000L

/**
 * Keeps a just-arrived message below the send it follows.
 *
 * A sent message is stamped by our clock and a received one by the
 * sender's, so a reply from a peer whose clock is slightly behind ours
 * sorts above the message it answers. The other direction is handled by
 * [correctClocklessTimestamp]. Anything further back than
 * [RECENT_SEND_ORDER_WINDOW_MS] is a genuinely older message, such as one
 * collected from a propagation node, and keeps its own time. A tie sorts
 * by row id, which puts the later arrival second.
 */
internal fun keepAfterRecentSend(receivedMs: Long, latestSentMs: Long?): Long = when {
    latestSentMs == null -> receivedMs
    receivedMs < latestSentMs && latestSentMs - receivedMs <= RECENT_SEND_ORDER_WINDOW_MS -> latestSentMs
    else -> receivedMs
}

private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private fun String.hexBytesOrThrow(label: String, expectedLen: Int): ByteArray {
    require(length == expectedLen * 2) { "$label must be $expectedLen bytes (${expectedLen * 2} hex chars), got $length" }
    val s = lowercase()
    return ByteArray(expectedLen) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** SPEC §16: per-destination in-memory state must be bounded. Above the
 *  2500-row destinations table so a live entry is never the one evicted
 *  in normal use; a write moves its key to the newest end. */
internal const val MAX_TRACKED_DESTINATIONS = 4096

internal fun <K, V> MutableMap<K, V>.putBounded(key: K, value: V) {
    remove(key)
    put(key, value)
    while (size > MAX_TRACKED_DESTINATIONS) remove(keys.first())
}

internal fun <T> MutableSet<T>.addBounded(element: T): Boolean {
    val added = add(element)
    while (size > MAX_TRACKED_DESTINATIONS) remove(first())
    return added
}
