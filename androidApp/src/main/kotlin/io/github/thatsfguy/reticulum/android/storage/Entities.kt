package io.github.thatsfguy.reticulum.android.storage

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "identity")
internal data class IdentityEntity(
    @PrimaryKey val id: Int = 0,
    // ---- Pre-1.1.27 plaintext columns ----
    // Kept non-null in the entity to preserve Room compile-time
    // schema parity with older DBs being migrated up. Post-1.1.27,
    // an in-place migration overwrites these with empty arrays (the
    // sentinel for "key now lives in the encrypted columns") and
    // the engine reads exclusively from the *Enc columns below.
    // Drop these columns in a future schema version once we're
    // confident no v1.1.26-or-earlier installs roll back. Audit
    // reference: 2026-05-13 HIGH-1 follow-up.
    val encPrivKey: ByteArray,
    val sigPrivKey: ByteArray,
    val ratchetPrivKey: ByteArray?,
    // ---- v1.1.27 vault-sealed columns ----
    // AES-256-GCM sealed BLOB produced by AndroidKeystoreIdentityVault.
    // Null on pre-1.1.27 rows; populated by the engine's identity-
    // load path on first run after upgrade (see ensureIdentity in
    // ReticulumEngine).
    val encPrivKeyEnc: ByteArray? = null,
    val sigPrivKeyEnc: ByteArray? = null,
    val ratchetPrivKeyEnc: ByteArray? = null,
    // ---- v18 ratchet-continuity columns ----
    // RETIRED in v24: the single rotated-out ratchet privkey moved into
    // the ratchetRing columns below (MIGRATION_23_24 copies it there and
    // NULLs these). Kept only for Room schema parity; always written
    // null. lastRatchetRotationMs is still live: the wall-clock ms of
    // the last rotation, which must survive process death. SPEC §7.4.
    val previousRatchetPrivKey: ByteArray? = null,
    val previousRatchetPrivKeyEnc: ByteArray? = null,
    val lastRatchetRotationMs: Long = 0L,
    // ---- v24 ratchet-ring columns ----
    // Every retained rotated-out ratchet privkey, newest first, as
    // Identity.packRatchetRing (32-byte keys concatenated, up to
    // Identity.RATCHET_RING_SIZE). Plaintext/sealed pair with the same
    // vault treatment as the current ratchet; the sealed form is ONE
    // vault blob over the whole ring. Peers encrypt to whichever ratchet
    // they last saw from us until a fresh announce reaches them, across
    // any number of our rotations and restarts. SPEC §7.4.
    val ratchetRing: ByteArray? = null,
    val ratchetRingEnc: ByteArray? = null,
)

/**
 * Unified destinations table. Replaces the prior split of contacts vs. nodes.
 * UI partitioning is now query-based: Nodes tab shows everything (filtered);
 * Messages tab shows favorited + messagable.
 */
@Entity(tableName = "destinations")
internal data class DestinationEntity(
    @PrimaryKey val hash: String,
    val identityHash: String,
    val publicKey: ByteArray,
    val destHash: ByteArray,
    val nameHash: ByteArray,
    val ratchetPub: ByteArray?,
    val displayName: String,
    val appName: String?,
    val appLabel: String?,
    val telemetryJson: String?,
    val lat: Double?,
    val lon: Double?,
    val appDataHex: String,
    val lastSeen: Long,
    val rssi: Int?,
    val favorite: Boolean,
    val source: String,                 // "announce" | "manual" | "qr"
    val hidden: Boolean = false,        // soft-delete flag; cleared on next announce
    val hopCount: Int = 0,              // hops on the most recent announce (lower = closer)
    val nextHop: ByteArray? = null,     // 16-byte transport_id from the most recent HEADER_2 announce; required for §2.3 originator HEADER_1→HEADER_2 conversion when sending DATA via a transit transport
    val userLabel: String? = null,      // local-only nickname; preserved across announce overwrites
)

/**
 * Cached NomadNet page bytes, keyed by destination + path. v0.1.48:
 * the Nomad screen reads this on tap so the user sees the previous
 * version instantly while we re-fetch in the background, similar to
 * how Sideband caches pages.
 */
@Entity(
    tableName = "nomad_page_cache",
    primaryKeys = ["destHash", "path"],
)
internal data class NomadPageCacheEntity(
    val destHash: String,
    val path: String,
    val source: String,      // micron source decoded UTF-8
    val fetchedAt: Long,
    val byteSize: Int,
)

@Entity(
    tableName = "messages",
    // Indices must be declared on the @Entity so Room's strict
    // migration validator matches the DB's actual state against
    // what the entity expects. v1.1.33's MIGRATION_10_11 created
    // these indices via raw `CREATE INDEX` SQL but didn't declare
    // them on the entity, so on next launch Room found indices on
    // disk that the entity didn't claim and aborted with
    // `Migration didn't properly handle: messages`. The fix is to
    // surface the indices to Room — no actual schema change, just
    // metadata-matching. Audit reference: 2026-05-13 hotfix in
    // v1.1.34.
    indices = [
        Index(value = ["messageId"], name = "idx_messages_messageId"),
        Index(value = ["replyToMessageId"], name = "idx_messages_replyToMessageId"),
    ],
)
internal data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val contactHash: String,
    val direction: String,
    val content: String,
    val title: String,
    val timestamp: Long,
    val state: String?,
    val attempts: Int,
    val lastAttempt: Long,
    val lastError: String?,
    val rawPacket: ByteArray?,
    val packetHash: String?,
    val rssi: Int?,
    val hopCount: Int? = null,
    val imageBytes: ByteArray? = null,
    // ---- v1.1.33 reactions + replies ----
    // See StoredMessage kdoc in commonMain/store/Models.kt for the
    // semantics. messageId is the canonical LXMF message_id hash
    // (64-char hex). replyToMessageId targets another row's
    // messageId when this row is a reply. reactionsJson is the
    // aggregated reaction map encoded by store/ReactionsJson.kt.
    val messageId: String? = null,
    val replyToMessageId: String? = null,
    val reactionsJson: String? = null,
    // ---- v1.1.38 relay-aware routing ----
    // lxmf.delivery destHash hex of the carrying link's peer, when
    // it differs from this row's source_hash (the fwdsvc fanout
    // case). Set by [ReticulumEngine.handleLinkLxmf] when the
    // [ResponderLinkSession] has a validated SPEC §6.6 LINKIDENTIFY.
    // Used by sendReaction / sendExistingMessage to route through
    // the relay so reactions / replies reach the whole group.
    val arrivedViaDest: String? = null,
    // ---- v1.1.57 LXMF file attachments (FIELD_FILE_ATTACHMENTS, key 5) ----
    // See StoredMessage kdoc in commonMain/store/Models.kt. attachmentName
    // is the sanitised file name; attachmentBytes the raw file content
    // (≤256 KB receive cap). Both null when no file was attached.
    val attachmentName: String? = null,
    val attachmentBytes: ByteArray? = null,
    // ---- v1.2.4 attachment-store token references ----
    // See StoredMessage kdoc in commonMain/store/Models.kt and
    // docs/ATTACHMENT-STORE.md §3.2. Attachment bytes move off-row
    // into AttachmentStore; the row keeps only an opaque token + a
    // size. The legacy *Bytes BLOB columns above are kept for
    // dual-read of pre-store rows. Added in Room schema v16.
    val imageToken: String? = null,
    val imageSize: Int? = null,
    val attachmentToken: String? = null,
    val attachmentSize: Int? = null,
    // ---- v17 audio clip (FIELD_AUDIO, key 7) ----
    // Mode byte (AudioMode.*) when this row is a playable audio clip; the
    // bytes reuse the attachment-store columns above. Null otherwise.
    val audioMode: Int? = null,
    // ---- v25 ALN mesh hops (KISS 0xE1) — see StoredMessage.meshHops ----
    val meshHops: Int? = null,
)

// ---- Reticulum Relay Chat (RRC) — experimental, gated by the
//      experimentalRrc preference. Three tables mirroring the
//      commonMain store/RrcModels.kt models. Kept separate from the
//      LXMF messages/destinations tables so the feature stays fully
//      isolated behind the flag. Added in Room schema v14.

@Entity(tableName = "rrc_hub")
internal data class RrcHubEntity(
    @PrimaryKey val destHash: String,
    val displayName: String,
    val nick: String?,
    val lastConnectedAt: Long,
    val addedAt: Long,
)

@Entity(
    tableName = "rrc_room",
    primaryKeys = ["hubHash", "name"],
)
internal data class RrcRoomEntity(
    val hubHash: String,
    val name: String,
    val joined: Boolean,
    val lastActivityAt: Long,
    /** Highest rrc_message.id the user has seen here (schema v19). */
    val lastReadMessageId: Long = 0,
    /** "all" | "mentions" | "none" (schema v19). */
    val notifyMode: String = "all",
)

@Entity(
    tableName = "rrc_message",
    // (hubHash, room) covers the room-history read + the per-room
    // delete; (hubHash, msgId) covers the echo-dedup existence check.
    indices = [
        Index(value = ["hubHash", "room"], name = "idx_rrc_message_hub_room"),
        Index(value = ["hubHash", "msgId"], name = "idx_rrc_message_hub_msgId"),
    ],
)
internal data class RrcMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val hubHash: String,
    val room: String,
    val direction: String,
    val senderIdHash: String,
    val nick: String?,
    val text: String,
    val timestamp: Long,
    val msgId: String?,
    /** This line names us — `@nick` / `@hashprefix` (schema v19). */
    val mention: Boolean = false,
    /** K_ID (hex) this message replies to (schema v21). */
    val replyToMsgId: String? = null,
    /** Aggregated reactions as ReactionsJson (schema v21). */
    val reactionsJson: String? = null,
)
