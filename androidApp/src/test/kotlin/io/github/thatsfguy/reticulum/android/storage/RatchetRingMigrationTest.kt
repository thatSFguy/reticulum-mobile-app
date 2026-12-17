package io.github.thatsfguy.reticulum.android.storage

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.thatsfguy.reticulum.crypto.IdentityVault
import io.github.thatsfguy.reticulum.store.StoredIdentity
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Room v23 → v24: the single v18 previous-ratchet column pair moves into
 * the ratchet-ring pair (SPEC §7.4).
 *
 * This runs on every existing install and touches the identity row —
 * the one table whose loss is unrecoverable (the 2026-07-28 incident).
 * So the test builds a REAL v23 database from the exported
 * `schemas/.../23.json`, fills the identity row with distinct bytes in
 * every key column, then opens it with the shipping
 * [ReticulumDatabase.MIGRATION_23_24] through Room. Room validates the
 * migrated schema against the v24 entities (a mismatch throws), and the
 * assertions pin that no key other than the moved one changed.
 */
@RunWith(RobolectricTestRunner::class)
class RatchetRingMigrationTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var dbFile: File
    private var room: ReticulumDatabase? = null

    @Before fun setup() {
        dbFile = File(ctx.cacheDir, "migration-23-24.db").also { it.delete() }
    }

    @After fun teardown() {
        room?.close()
        dbFile.delete()
    }

    private class PassThroughVault : IdentityVault {
        override suspend fun seal(plaintext: ByteArray) = plaintext.copyOf()
        override suspend fun unseal(sealed: ByteArray) = sealed.copyOf()
    }

    private fun schemaJson(version: Int): JSONObject {
        val rel = "schemas/io.github.thatsfguy.reticulum.android.storage.ReticulumDatabase/$version.json"
        val f = listOf(File(rel), File("androidApp/$rel")).first { it.exists() }
        return JSONObject(f.readText()).getJSONObject("database")
    }

    /** Create [dbFile] exactly as Room v23 would have left it. */
    private fun createV23(identityRow: Map<String, ByteArray?>, rotationMs: Long) {
        val schema = schemaJson(23)
        assertEquals(23, schema.getInt("version"))
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val table = e.getString("tableName")
                db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = e.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) {
                    db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            val cols = identityRow.keys.toList()
            db.execSQL(
                "INSERT INTO identity (id, ${cols.joinToString()}, lastRatchetRotationMs) " +
                    "VALUES (0, ${cols.joinToString { "?" }}, ?)",
                (cols.map { identityRow[it] } + rotationMs).toTypedArray(),
            )
            db.version = 23
        } finally {
            db.close()
        }
    }

    private fun openMigrated(): ReticulumDatabase =
        Room.databaseBuilder(ctx, ReticulumDatabase::class.java, dbFile.absolutePath)
            .addMigrations(ReticulumDatabase.MIGRATION_23_24, ReticulumDatabase.MIGRATION_24_25)
            .allowMainThreadQueries()
            .build()
            .also { room = it }

    private fun key(b: Int) = ByteArray(32) { b.toByte() }

    @Test fun sealedPreviousKeyMovesIntoRingAndNothingElseChanges() = runTest {
        // A sealed row as v18-v23 wrote it: empty plaintext sentinels,
        // every key in the *Enc columns.
        val sealedPrev = byteArrayOf(12) + key(0x44) + ByteArray(16) { 0x7f }  // opaque vault blob
        createV23(
            mapOf(
                "encPrivKey" to ByteArray(0),
                "sigPrivKey" to ByteArray(0),
                "ratchetPrivKey" to null,
                "encPrivKeyEnc" to key(0x11),
                "sigPrivKeyEnc" to key(0x22),
                "ratchetPrivKeyEnc" to key(0x33),
                "previousRatchetPrivKey" to null,
                "previousRatchetPrivKeyEnc" to sealedPrev,
            ),
            rotationMs = 1_765_000_000_000L,
        )

        val row = assertNotNull(openMigrated().identityDao().load(), "identity row must survive")
        assertContentEquals(key(0x11), row.encPrivKeyEnc)
        assertContentEquals(key(0x22), row.sigPrivKeyEnc)
        assertContentEquals(key(0x33), row.ratchetPrivKeyEnc)
        assertEquals(0, row.encPrivKey.size)
        assertEquals(0, row.sigPrivKey.size)
        assertEquals(1_765_000_000_000L, row.lastRatchetRotationMs)
        // Moved byte-for-byte: a vault blob sealed over one key IS a
        // sealed one-key ring.
        assertContentEquals(sealedPrev, row.ratchetRingEnc)
        assertNull(row.ratchetRing)
        // And cleared from the retired columns.
        assertNull(row.previousRatchetPrivKey)
        assertNull(row.previousRatchetPrivKeyEnc)
    }

    @Test fun migratedRowLoadsThroughTheRepositoryAsAOneKeyRing() = runTest {
        // PassThroughVault: "sealed" == raw, so the moved 32-byte key
        // must unseal and unpack into a one-key ring.
        createV23(
            mapOf(
                "encPrivKey" to ByteArray(0),
                "sigPrivKey" to ByteArray(0),
                "ratchetPrivKey" to null,
                "encPrivKeyEnc" to key(0x11),
                "sigPrivKeyEnc" to key(0x22),
                "ratchetPrivKeyEnc" to key(0x33),
                "previousRatchetPrivKey" to null,
                "previousRatchetPrivKeyEnc" to key(0x44),
            ),
            rotationMs = 42L,
        )
        val loaded = assertNotNull(IdentityRepoImpl(openMigrated().identityDao(), PassThroughVault()).load())
        assertContentEquals(key(0x11), loaded.encPrivKey)
        assertContentEquals(key(0x22), loaded.sigPrivKey)
        assertContentEquals(key(0x33), loaded.ratchetPrivKey)
        assertEquals(1, loaded.ratchetRing.size)
        assertContentEquals(key(0x44), loaded.ratchetRing[0])
        assertEquals(42L, loaded.lastRatchetRotationMs)
    }

    @Test fun plaintextFallbackRowMovesItsPreviousKeyToo() = runTest {
        // The KeystoreUnavailable fallback: keys in the plaintext columns.
        createV23(
            mapOf(
                "encPrivKey" to key(0x11),
                "sigPrivKey" to key(0x22),
                "ratchetPrivKey" to key(0x33),
                "encPrivKeyEnc" to null,
                "sigPrivKeyEnc" to null,
                "ratchetPrivKeyEnc" to null,
                "previousRatchetPrivKey" to key(0x44),
                "previousRatchetPrivKeyEnc" to null,
            ),
            rotationMs = 7L,
        )
        val loaded = assertNotNull(IdentityRepoImpl(openMigrated().identityDao(), PassThroughVault()).load())
        assertContentEquals(key(0x11), loaded.encPrivKey)
        assertContentEquals(key(0x22), loaded.sigPrivKey)
        assertContentEquals(key(0x33), loaded.ratchetPrivKey)
        assertEquals(1, loaded.ratchetRing.size)
        assertContentEquals(key(0x44), loaded.ratchetRing[0])
    }

    @Test fun rowWithNoPreviousKeyMigratesToAnEmptyRing() = runTest {
        createV23(
            mapOf(
                "encPrivKey" to ByteArray(0),
                "sigPrivKey" to ByteArray(0),
                "ratchetPrivKey" to null,
                "encPrivKeyEnc" to key(0x11),
                "sigPrivKeyEnc" to key(0x22),
                "ratchetPrivKeyEnc" to key(0x33),
                "previousRatchetPrivKey" to null,
                "previousRatchetPrivKeyEnc" to null,
            ),
            rotationMs = 0L,
        )
        val loaded = assertNotNull(IdentityRepoImpl(openMigrated().identityDao(), PassThroughVault()).load())
        assertContentEquals(key(0x11), loaded.encPrivKey)
        assertTrue(loaded.ratchetRing.isEmpty())
    }

    @Test fun fullRingRoundTripsThroughTheRepository() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ctx, ReticulumDatabase::class.java)
            .allowMainThreadQueries().build().also { room = it }
        val repo = IdentityRepoImpl(db.identityDao(), PassThroughVault())
        val ring = List(io.github.thatsfguy.reticulum.crypto.Identity.RATCHET_RING_SIZE) { i -> key(i) }
        repo.save(
            StoredIdentity(
                encPrivKey = key(0x11),
                sigPrivKey = key(0x22),
                ratchetPrivKey = key(0x33),
                ratchetRing = ring,
                lastRatchetRotationMs = 99L,
            ),
        )
        val row = db.identityDao().load()!!
        assertNull(row.ratchetRing, "sealed save must not write the ring in plaintext")
        assertNull(row.previousRatchetPrivKeyEnc, "retired column stays empty")
        val loaded = repo.load()!!
        assertEquals(ring.size, loaded.ratchetRing.size)
        ring.zip(loaded.ratchetRing).forEach { (a, b) -> assertContentEquals(a, b) }
        assertEquals(99L, loaded.lastRatchetRotationMs)
    }
}
