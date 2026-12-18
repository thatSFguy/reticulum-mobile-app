package io.github.thatsfguy.reticulum.android.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
internal interface IdentityDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: IdentityEntity)

    @Query("SELECT * FROM identity WHERE id = 0 LIMIT 1")
    suspend fun load(): IdentityEntity?

    /** True iff the identity's private keys currently live in the legacy
     *  plaintext columns (populated `encPrivKey`, empty/null `encPrivKeyEnc`)
     *  rather than the Keystore-sealed columns — i.e. this device degraded
     *  to unencrypted key storage because its Keystore refused the vault.
     *  Reactive so the warning banner clears automatically the moment a
     *  later save migrates the row into the sealed columns. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM identity WHERE id = 0 " +
            "AND LENGTH(encPrivKey) > 0 " +
            "AND (encPrivKeyEnc IS NULL OR LENGTH(encPrivKeyEnc) = 0))"
    )
    fun observeKeysStoredPlaintext(): Flow<Boolean>
}

@Dao
internal interface DestinationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: DestinationEntity)

    @Query("SELECT * FROM destinations WHERE hash = :hash LIMIT 1")
    suspend fun get(hash: String): DestinationEntity?

    @Query("SELECT * FROM destinations WHERE hidden = 0 ORDER BY lastSeen DESC")
    suspend fun getAll(): List<DestinationEntity>

    // Hard LIMIT 1500 to keep the Flow's result set inside Android's
    // 2 MB default CursorWindow even if eviction hasn't run yet.
    // Empirically, a tester crashed at row 1123 on a verbose mesh:
    //
    //   FATAL EXCEPTION: java.lang.IllegalStateException:
    //   Couldn't read row 1123, col 0 from CursorWindow
    //
    // per-row size WAS ~1.5-2 KB on a destination with a verbose
    // announce app_data + telemetryJson, so the 2 MB window
    // exhausted somewhere between row 1000-1200. Both of those
    // columns are handled now — appDataHex is not selected at all
    // (see below) and telemetry is bounded at ingest — which took
    // the row to ~200-250 B and let the MED-2 cap rise to 2500.
    // Favorites sort first so they are always in the result. Pre-1.1.26 builds let this
    // table grow unbounded, so any user upgrading from those
    // versions would otherwise crash here at the first Flow read
    // on launch — see ReticulumEngine.evictDestinationsOnStartup
    // for the eager startup trim. Audit reference: 2026-05-13
    // MED-2 follow-up.
    // `'' AS appDataHex` is the point of spelling the columns out.
    // The 2 MB CursorWindow is a BYTE budget, not a row budget, and
    // appDataHex is by far the widest column — capped at 4 KB of
    // bytes, so up to 8 KB of hex on a single row, against ~200 B for
    // everything else combined. Nothing reading this Flow uses it:
    // the two stamp-cost call sites re-read the full row through
    // `get(hash)`. Dropping it is what buys the row count; the entity
    // shape is unchanged, so the mappers stay as they are.
    @Query(
        "SELECT hash, identityHash, publicKey, destHash, nameHash, ratchetPub, " +
            "displayName, appName, appLabel, telemetryJson, lat, lon, " +
            "'' AS appDataHex, " +
            "lastSeen, rssi, favorite, source, hidden, hopCount, nextHop, userLabel " +
            "FROM destinations WHERE hidden = 0 " +
            "ORDER BY favorite DESC, lastSeen DESC LIMIT 2500",
    )
    fun observeAll(): Flow<List<DestinationEntity>>

    /**
     * Every destination announcing a given service aspect, uncapped.
     *
     * [observeAll] is a recency window, not the table: it returns the
     * 2500 most recently seen rows, which on a busy mesh is a window of
     * TIME. Measured on a live TCP attachment 2026-08-30, that table
     * gained ~44 rows a minute, so the old 1000-row form covered only
     * the last **22 minutes** — and anything announcing less often than
     * that was absent from every list built by filtering it.
     *
     * RRC hub discovery was built that way, and this is the bug it
     * produced: hubs announce on the order of an hour (correctly — see
     * the announce-rate guidance in CLAUDE.md), so a hub appeared for a
     * few minutes after each announce and then vanished, which is
     * exactly how two users described it ("it popped in ~2 hours
     * later"). Eight of 29 known hubs were outside the window at the
     * moment this was measured.
     *
     * A service aspect is a small set — 40 `rrc.hub` rows against 2677
     * destinations — so filter in SQL rather than downstream of a capped
     * Flow: a LIMIT applied before a filter silently answers a different
     * question than the one asked.
     *
     * [limit] is nonetheless a real bound, and it is load-bearing
     * (audit 2026-08-31 F1). This query shipped uncapped on the
     * reasoning that the set is small — but `appName` comes from the
     * announce's `name_hash`, a public constant, so how small the set is
     * is up to whoever is announcing. Uncapped, a flood of self-signed
     * `rrc.hub` announces put every row into one CursorWindow and
     * crashed the Rooms tab. Pass
     * [io.github.thatsfguy.reticulum.engine.MAX_DESTINATIONS_PER_EXEMPT_ASPECT],
     * which is also what bounds the rows in the first place.
     */
    @Query(
        "SELECT hash, identityHash, publicKey, destHash, nameHash, ratchetPub, " +
            "displayName, appName, appLabel, telemetryJson, lat, lon, " +
            "'' AS appDataHex, " +
            "lastSeen, rssi, favorite, source, hidden, hopCount, nextHop, userLabel " +
            "FROM destinations WHERE hidden = 0 AND appName = :appName " +
            "ORDER BY lastSeen DESC LIMIT :limit",
    )
    fun observeByAppName(appName: String, limit: Int): Flow<List<DestinationEntity>>

    /** Destinations we've received an incoming message from — regardless of
     *  where they rank in [observeAll]'s recency window. On a busy mesh a
     *  conversation partner's announce drops below the top-1000 lastSeen cut,
     *  so [observeAll] stops returning their row and the inbox would show
     *  "(unknown sender)" even though the row is still in the table (eviction
     *  excludes message-senders). This resolves their name from the preserved
     *  row. Bounded by the number of actual conversations, so it's safe for
     *  the CursorWindow. Set 2026-07-28. */
    @Query(
        "SELECT * FROM destinations WHERE hidden = 0 AND hash IN " +
            "(SELECT DISTINCT contactHash FROM messages WHERE direction = 'incoming')",
    )
    fun observeIncomingSenderDestinations(): Flow<List<DestinationEntity>>

    @Query("UPDATE destinations SET favorite = :favorite, hidden = 0 WHERE hash = :hash")
    suspend fun setFavorite(hash: String, favorite: Boolean)

    @Query("UPDATE destinations SET userLabel = :label WHERE hash = :hash")
    suspend fun setUserLabel(hash: String, label: String?)

    @Query("UPDATE destinations SET hidden = 1 WHERE hash = :hash")
    suspend fun hide(hash: String)

    @Query("DELETE FROM destinations WHERE hash = :hash")
    suspend fun hardDelete(hash: String)

    @Query("DELETE FROM destinations")
    suspend fun deleteAll()

    /**
     * MED-2 announce-flood eviction. Count non-favorited, non-
     * user-labeled, non-hidden rows; if it exceeds [keepCount],
     * hard-delete the oldest (lowest lastSeen) overflow. Favorites
     * and user-renamed entries are preserved regardless of count
     * — those represent intentional user state. Hidden (soft-
     * deleted) rows already don't count toward the visible list
     * but are excluded here too so the eviction doesn't churn
     * them. Audit reference: 2026-05-13 MED-2.
     *
     * Contacts with message history are also exempt
     * (`hash NOT IN (SELECT contactHash FROM messages)`): on a busy
     * TCP/transport attachment the table churns fast, and a contact
     * you're actively conversing with — but haven't favorited — was
     * being evicted out from under an open conversation, dropping its
     * public key so the chat reverted to "(unknown sender)" and
     * couldn't send until the peer re-announced. Like favorites, these
     * are real user state. They don't count toward [keepCount], so the
     * effective table size is (favorites + labeled + message-history) +
     * up to [keepCount] announce-only rows; message-history contacts
     * are bounded by actual conversations, so this stays well under the
     * CursorWindow limit the cap was lowered to protect. Set 2026-06-24.
     *
     * Propagation nodes (appName = 'lxmf.propagation') are ALSO exempt
     * (2026-07-29): you sync FROM a prop node, but its delivered messages
     * are stored under the ORIGINAL sender's hash, so the message-history
     * exemption above never covers the prop node itself. On a busy mesh it
     * was being evicted, dropping its public key, so a later sync failed with
     * "Unknown propagation node" until it re-announced. Prop nodes are
     * infrastructure and few in number, so exempting them costs ~nothing
     * against the CursorWindow budget.
     *
     * **RRC hubs are exempt for the same reason (2026-08-30).** A hub is
     * infrastructure you join, not churn: 29 of them against 2677
     * destinations on a live mesh. They announce about hourly, which is
     * the *correct* cadence, and that is precisely what made them lose a
     * recency race against propagation and delivery announces arriving
     * ~44 a minute — the row was evicted between announces, so a hub the
     * user was looking for existed only for a few minutes each hour.
     * Two users independently reported the symptom as a hub that
     * "popped in" hours later. Being few and deliberately slow to
     * announce is exactly why the count-based cap is the wrong
     * instrument for them.
     *
     * **Eviction order is tiered, not purely by recency (2026-08-30).**
     * Recency alone means whoever announces most often wins, and on a
     * TCP/transport attachment that is the entire connected mesh: a
     * flood of anonymous strangers three hops away pushes out the
     * handful of nodes the user actually cares about, which is exactly
     * backwards for an off-grid app. The cap cannot simply be raised to
     * absorb it — a listed row measures ~304 B typical but ~1042 B with
     * every bound maxed, so 2500 rows is already at the 2 MB
     * CursorWindow edge (see DestinationRowSizeTest). So spend the rows
     * on the right destinations instead:
     *
     *  0. **Directly radio-heard** — `rssi` present AND `hopCount <= 1`.
     *     RSSI alone is not "nearby": our RNode measures it on anything
     *     that arrives over the air, relayed announces included. Paired
     *     with hop 1 (`pkt.hops + 1`, so 1 = heard first-hand) it means
     *     a node in actual radio earshot — the off-grid neighbourhood,
     *     bounded by physics rather than by mesh size.
     *  1. **Radio-heard at all** — `rssi` present, however many hops
     *     back. Weaker than tier 0, but it is still OUR radio that
     *     measured it, so no amount of announcing from across a TCP
     *     mesh can earn it (`rssi` is null on every non-RF transport,
     *     and sticky once set).
     *  2. **Self-named** — a display name the operator chose. An
     *     unnamed peer still gets `displayName = appLabel` from the
     *     known-services table ("LXMF"), so the generic label does not
     *     count as a name.
     *  3. Everything else — anonymous, relayed churn. Evicted first.
     *
     * **Tier 1 exists because tier 2 is attacker-assignable (audit
     * 2026-08-31 F4).** A display name is whatever the announcer put in
     * its own app_data, so a flood of *named* strangers used to land in
     * the same tier as the user's real named nodes and win it on
     * recency — defeating the tiering with a one-line change on the
     * flooder's side. A locally-measured signal cannot be claimed that
     * way, so anything our own radio actually heard now outranks
     * anything that merely calls itself something.
     *
     * Recency still orders within a tier, so this changes *which* rows
     * lose, never how many are kept: no extra CursorWindow cost.
     */
    @Query("""
        DELETE FROM destinations
        WHERE hash IN (
            SELECT hash FROM destinations
            WHERE favorite = 0
              AND hidden = 0
              AND (userLabel IS NULL OR userLabel = '')
              AND hash NOT IN (SELECT contactHash FROM messages)
              AND (appName IS NULL OR appName NOT IN ('lxmf.propagation', 'rrc.hub'))
            ORDER BY
              CASE
                WHEN rssi IS NOT NULL AND hopCount <= 1 THEN 0
                WHEN rssi IS NOT NULL THEN 1
                WHEN displayName != ''
                     AND (appLabel IS NULL OR displayName != appLabel) THEN 2
                ELSE 3
              END ASC,
              lastSeen DESC
            LIMIT -1 OFFSET :keepCount
        )
    """)
    suspend fun evictUnfavoritedOldest(keepCount: Int): Int

    /**
     * The same eviction, scoped to ONE service aspect — the trim that
     * bounds the rows [evictUnfavoritedOldest] deliberately skips.
     *
     * The `lxmf.propagation` / `rrc.hub` exemption above is there
     * because those announce slowly and lose a recency race they should
     * not be in. It was written as an absolute exemption, which made
     * the two aspects the one place in the table where rows accumulate
     * forever — and `appName` is attacker-selectable, since it is
     * resolved from the announce's public `name_hash`. A peer on the
     * same transport path can therefore announce as `rrc.hub` from
     * unlimited fresh identities and grow the table without bound; with
     * the uncapped `observeByAppName` reading it, that crashed the
     * Rooms tab on a CursorWindow overflow that startup eviction could
     * not clear. Audit reference: 2026-08-31 F1.
     *
     * So exempt rows get their own, much larger allowance instead of no
     * allowance: same tiered order, same favorite / user-labeled /
     * message-history protections, `keepCount` of
     * [io.github.thatsfguy.reticulum.engine.MAX_DESTINATIONS_PER_EXEMPT_ASPECT]
     * per aspect rather than the shared [MAX_DESTINATIONS] budget.
     */
    @Query("""
        DELETE FROM destinations
        WHERE hash IN (
            SELECT hash FROM destinations
            WHERE favorite = 0
              AND hidden = 0
              AND (userLabel IS NULL OR userLabel = '')
              AND hash NOT IN (SELECT contactHash FROM messages)
              AND appName = :appName
            ORDER BY
              CASE
                WHEN rssi IS NOT NULL AND hopCount <= 1 THEN 0
                WHEN rssi IS NOT NULL THEN 1
                WHEN displayName != ''
                     AND (appLabel IS NULL OR displayName != appLabel) THEN 2
                ELSE 3
              END ASC,
              lastSeen DESC
            LIMIT -1 OFFSET :keepCount
        )
    """)
    suspend fun evictByAppNameOldest(appName: String, keepCount: Int): Int
}

@Dao
internal interface NomadPageCacheDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: NomadPageCacheEntity)

    @Query("SELECT * FROM nomad_page_cache WHERE destHash = :destHash AND path = :path LIMIT 1")
    suspend fun get(destHash: String, path: String): NomadPageCacheEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM nomad_page_cache WHERE destHash = :destHash LIMIT 1)")
    suspend fun anyForDest(destHash: String): Boolean

    /** Set of destHashes that have at least one cached page — drives the Nomad
     *  list "cached" indicator and the Cached filter chip. */
    @Query("SELECT DISTINCT destHash FROM nomad_page_cache")
    fun observeCachedDestHashes(): Flow<List<String>>

    @Query("DELETE FROM nomad_page_cache WHERE destHash = :destHash AND path = :path")
    suspend fun delete(destHash: String, path: String)

    @Query("DELETE FROM nomad_page_cache WHERE destHash = :destHash")
    suspend fun deleteAllForDest(destHash: String)

    @Query("DELETE FROM nomad_page_cache")
    suspend fun deleteAll()

    /**
     * Straight LRU trim: keep the [keepCount] most recently fetched
     * rows, delete the rest. Returns the number deleted.
     *
     * `rowid` is the tiebreak so a batch of rows sharing one `fetchedAt`
     * millisecond still gives SQLite a total order — without it the
     * LIMIT/OFFSET subquery can pick a different set on each run and
     * churn rows it already decided to keep.
     */
    @Query("""
        DELETE FROM nomad_page_cache
        WHERE rowid NOT IN (
            SELECT rowid FROM nomad_page_cache
            ORDER BY fetchedAt DESC, rowid DESC
            LIMIT :keepCount
        )
    """)
    suspend fun evictOldest(keepCount: Int): Int
}

/** Projection for [MessageDao.observeLastMessageTimes]. */
internal data class ConversationLastTime(val contactHash: String, val lastTs: Long)

/**
 * Projection for [MessageDao.observeIncomingUnreadRows] — one row per
 * incoming message, keyed by sender, for the unread-count badge.
 *
 * Carries BOTH the row [id] and the [timestamp] because the two are
 * used for different generations of the read marker: the current one
 * compares row ids (a local, monotonic sequence), while a conversation
 * whose marker predates that still falls back to comparing timestamps.
 * See ReticulumViewModel.unreadCounts.
 */
internal data class IncomingUnreadRow(
    val contactHash: String,
    val id: Long,
    val timestamp: Long,
)

@Dao
internal interface MessageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: MessageEntity): Long

    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): MessageEntity?

    // id ASC tie-break is load-bearing: two messages saved within the same
    // millisecond would otherwise flip order between consecutive observe*
    // emissions, surfacing as "the bubbles reorder themselves" on rapid
    // bursts (e.g. /users reply landing alongside an outgoing drain after
    // a transport reconnect).
    @Query("SELECT * FROM messages WHERE contactHash = :contactHash ORDER BY timestamp ASC, id ASC")
    suspend fun getForContact(contactHash: String): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE contactHash = :contactHash ORDER BY timestamp ASC, id ASC")
    fun observeForContact(contactHash: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages ORDER BY timestamp ASC, id ASC")
    suspend fun getAll(): List<MessageEntity>

    /** Last-message timestamp per conversation — drives the recency
     *  sort on the Messages tab. */
    @Query("SELECT contactHash, MAX(timestamp) AS lastTs FROM messages GROUP BY contactHash")
    fun observeLastMessageTimes(): Flow<List<ConversationLastTime>>

    /** Distinct contactHash values that have at least one incoming
     *  message. Used to build the Messages-tab Inbox section so
     *  senders we haven't favorited yet are still reachable. */
    @Query("SELECT DISTINCT contactHash FROM messages WHERE direction = 'incoming'")
    fun observeIncomingContactHashes(): Flow<List<String>>

    /** Every incoming message's id + timestamp, per contact — joined
     *  with the per-contact read markers in [Preferences] to derive the
     *  unread-count badge on the Messages list. Returns only the three
     *  columns the count math needs so the flow stays cheap even with
     *  thousands of rows. */
    @Query("SELECT contactHash, id, timestamp FROM messages WHERE direction = 'incoming'")
    fun observeIncomingUnreadRows(): Flow<List<IncomingUnreadRow>>

    /** Newest incoming row id for one contact — the value stamped as
     *  read when the user is looking at that conversation. Null when
     *  they have never received anything from them. */
    @Query("SELECT MAX(id) FROM messages WHERE contactHash = :contactHash AND direction = 'incoming'")
    suspend fun maxIncomingId(contactHash: String): Long?

    @Query("""
        UPDATE messages
        SET state       = COALESCE(:state,       state),
            attempts    = COALESCE(:attempts,    attempts),
            lastAttempt = COALESCE(:lastAttempt, lastAttempt),
            lastError   = COALESCE(:lastError,   lastError),
            packetHash  = COALESCE(:packetHash,  packetHash)
        WHERE id = :id
    """)
    suspend fun updateState(
        id: Long,
        state: String?,
        attempts: Int?,
        lastAttempt: Long?,
        lastError: String?,
        packetHash: String?,
    )

    @Query("UPDATE messages SET hopCount = :hopCount, rssi = :rssi, meshHops = :meshHops WHERE id = :id")
    suspend fun setReceipt(id: Long, hopCount: Int?, rssi: Int?, meshHops: Int?)

    @Query("DELETE FROM messages WHERE contactHash = :contactHash")
    suspend fun deleteForContact(contactHash: String)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** Find an outgoing message by its packet-hash hex prefix.
     *  Used to match incoming PROOF packets to the message they
     *  acknowledge. v1.1.22+ stores the FULL 32-byte hash (64 hex
     *  chars) so PROOF Ed25519 sig verification (SPEC §6.5.5) can run
     *  against the recipient's long-term pub. Pre-v1.1.22 rows stored
     *  the 16-byte truncated form (32 hex chars). The PROOF's
     *  dest_hash is always the 16-byte truncated form, so prefix LIKE
     *  matches both shapes without a schema migration. */
    @Query("SELECT * FROM messages WHERE packetHash LIKE :hash || '%' AND direction = 'outgoing' LIMIT 1")
    suspend fun getOutgoingByPacketHash(hash: String): MessageEntity?

    /** Lookup by LXMF [messageId]. Used by the reaction-dispatch
     *  path to find the target of an inbound reaction, and by the
     *  reply-preview render to find the quoted message. */
    @Query("SELECT * FROM messages WHERE messageId = :messageId LIMIT 1")
    suspend fun getByMessageId(messageId: String): MessageEntity?

    @Query("SELECT timestamp FROM messages WHERE contactHash = :contactHash AND direction = 'outgoing' ORDER BY timestamp DESC LIMIT 1")
    suspend fun latestOutgoingTimestamp(contactHash: String): Long?

    /** Write back the canonical LXMF message_id once the engine has
     *  computed it (post-pack on outbound, post-unpack on inbound).
     *  Separate UPDATE so we don't re-write all columns when only
     *  the id needs setting. */
    @Query("UPDATE messages SET messageId = :messageId WHERE id = :rowId")
    suspend fun setMessageId(rowId: Long, messageId: String)

    /** Overwrite the aggregated reactions JSON on the target row.
     *  Caller (Repository) reads → merges → writes back as a single
     *  high-level operation. Idempotency is enforced at the JSON
     *  layer (ReactionsJson.applyReaction returns false when the
     *  sender is already present). */
    @Query("UPDATE messages SET reactionsJson = :json WHERE id = :rowId")
    suspend fun setReactionsJson(rowId: Long, json: String?)
}

/**
 * Reticulum Relay Chat storage — hubs, rooms, and room message
 * history. One DAO spans the three `rrc_*` tables since they form a
 * single feature; cascade deletes are issued explicitly by the
 * repository (no Room foreign keys, matching the rest of this schema).
 */
/** One row of [RrcDao.observeUnreadCounts]. */
internal data class RrcUnreadRow(
    val hubHash: String,
    val room: String,
    val unread: Int,
    /** How many of [unread] name us — the room's badge goes red for
     *  these and stays muted for everything else. */
    val mentions: Int,
)

@Dao
internal interface RrcDao {

    // ---- hubs ---------------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHub(row: RrcHubEntity)

    @Query("SELECT * FROM rrc_hub WHERE destHash = :destHash LIMIT 1")
    suspend fun getHub(destHash: String): RrcHubEntity?

    @Query("SELECT * FROM rrc_hub ORDER BY lastConnectedAt DESC, addedAt DESC")
    suspend fun getAllHubs(): List<RrcHubEntity>

    @Query("SELECT * FROM rrc_hub ORDER BY lastConnectedAt DESC, addedAt DESC")
    fun observeHubs(): Flow<List<RrcHubEntity>>

    @Query("UPDATE rrc_hub SET lastConnectedAt = :whenMs WHERE destHash = :destHash")
    suspend fun setHubLastConnected(destHash: String, whenMs: Long)

    @Query("DELETE FROM rrc_hub WHERE destHash = :destHash")
    suspend fun deleteHub(destHash: String)

    // ---- rooms --------------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRoom(row: RrcRoomEntity)

    @Query("SELECT * FROM rrc_room WHERE hubHash = :hubHash ORDER BY lastActivityAt DESC, name ASC")
    suspend fun getRoomsForHub(hubHash: String): List<RrcRoomEntity>

    @Query("SELECT * FROM rrc_room WHERE hubHash = :hubHash ORDER BY lastActivityAt DESC, name ASC")
    fun observeRoomsForHub(hubHash: String): Flow<List<RrcRoomEntity>>

    @Query("SELECT * FROM rrc_room WHERE hubHash = :hubHash AND name = :name LIMIT 1")
    suspend fun getRoom(hubHash: String, name: String): RrcRoomEntity?

    /** Mark everything up to [messageId] read in one room. Never moves
     *  the marker backwards — a stale UI event can't resurrect unreads. */
    @Query(
        """
        UPDATE rrc_room SET lastReadMessageId = :messageId
        WHERE hubHash = :hubHash AND name = :name AND lastReadMessageId < :messageId
        """,
    )
    suspend fun setRoomLastRead(hubHash: String, name: String, messageId: Long)

    @Query("UPDATE rrc_room SET notifyMode = :mode WHERE hubHash = :hubHash AND name = :name")
    suspend fun setRoomNotifyMode(hubHash: String, name: String, mode: String)

    /**
     * Unread count per room across every hub: incoming lines newer than
     * the room's read marker, and how many of them name us.
     * `system` / `error` lines are excluded — a topic change or a
     * command reply is not something to catch up on — and so are our
     * own messages.
     */
    @Query(
        """
        SELECT m.hubHash AS hubHash, m.room AS room, COUNT(*) AS unread,
               SUM(CASE WHEN m.mention THEN 1 ELSE 0 END) AS mentions
        FROM rrc_message m JOIN rrc_room r
          ON r.hubHash = m.hubHash AND r.name = m.room
        WHERE m.direction = 'incoming' AND m.id > r.lastReadMessageId
        GROUP BY m.hubHash, m.room
        """,
    )
    fun observeUnreadCounts(): Flow<List<RrcUnreadRow>>

    /** Highest row id in a room — the value to stamp as read when the
     *  user has the room open. */
    @Query("SELECT MAX(id) FROM rrc_message WHERE hubHash = :hubHash AND room = :room")
    suspend fun maxMessageId(hubHash: String, room: String): Long?

    @Query("UPDATE rrc_room SET joined = :joined WHERE hubHash = :hubHash AND name = :name")
    suspend fun setRoomJoined(hubHash: String, name: String, joined: Boolean)

    /** Forward-only clock bump — an out-of-order older timestamp is
     *  rejected by the `lastActivityAt < :activityMs` guard. */
    @Query("""
        UPDATE rrc_room SET lastActivityAt = :activityMs
        WHERE hubHash = :hubHash AND name = :name AND lastActivityAt < :activityMs
    """)
    suspend fun touchRoom(hubHash: String, name: String, activityMs: Long)

    @Query("DELETE FROM rrc_room WHERE hubHash = :hubHash AND name = :name")
    suspend fun deleteRoom(hubHash: String, name: String)

    @Query("DELETE FROM rrc_room WHERE hubHash = :hubHash")
    suspend fun deleteRoomsForHub(hubHash: String)

    // ---- messages -----------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(row: RrcMessageEntity): Long

    // ORDER BY id ASC — arrival order, NOT timestamp. Unlike LXMF, an
    // RRC room is multi-party and the hub forwards each sender's own
    // K_TS unchanged (rrcd session.go handleMsg rewrites K_SRC/K_NICK
    // only). Sorting by those mutually-skewed clocks scrambles the
    // room; the autoincrement id is the hub's single fan-out order.
    @Query("SELECT * FROM rrc_message WHERE hubHash = :hubHash AND room = :room ORDER BY id ASC")
    suspend fun getMessages(hubHash: String, room: String): List<RrcMessageEntity>

    @Query("SELECT * FROM rrc_message WHERE hubHash = :hubHash AND room = :room ORDER BY id ASC")
    fun observeMessages(hubHash: String, room: String): Flow<List<RrcMessageEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM rrc_message WHERE hubHash = :hubHash AND msgId = :msgId LIMIT 1)")
    suspend fun hasMessageId(hubHash: String, msgId: String): Boolean

    /** One room's message by envelope id. Scoped to the room on
     *  purpose: a K_ID is 8 sender-chosen random bytes that no hub
     *  enforces uniqueness on, so a cross-room lookup would let a
     *  reaction be steered onto an unrelated message. */
    @Query(
        "SELECT * FROM rrc_message WHERE hubHash = :hubHash AND room = :room " +
            "AND msgId = :msgId LIMIT 1",
    )
    suspend fun getMessageByMsgId(hubHash: String, room: String, msgId: String): RrcMessageEntity?

    @Query("UPDATE rrc_message SET reactionsJson = :json WHERE id = :id")
    suspend fun setReactionsJson(id: Long, json: String)

    @Query("DELETE FROM rrc_message WHERE hubHash = :hubHash AND room = :room")
    suspend fun deleteMessagesForRoom(hubHash: String, room: String)

    @Query("DELETE FROM rrc_message WHERE hubHash = :hubHash")
    suspend fun deleteMessagesForHub(hubHash: String)
}
