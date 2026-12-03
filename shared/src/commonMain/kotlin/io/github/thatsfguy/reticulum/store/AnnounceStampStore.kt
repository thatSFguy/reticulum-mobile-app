package io.github.thatsfguy.reticulum.store

/**
 * Where the engine keeps our SPEC §4.7 announce stamp between runs.
 *
 * The stamp is ~2^25 hashes of work over `dest_hash || public_key ||
 * name_hash`, fixed for the identity, so upstream computes it once and
 * persists it (`{storagepath}/stamps/<hash>.dstamp`). It is not secret (every
 * announce carries it), so a plain key-value preference is enough. The
 * engine re-validates whatever [load] returns against the current
 * identity, so a stale value after an identity reset or import is simply
 * regenerated.
 */
interface AnnounceStampStore {
    fun load(): ByteArray?
    fun save(stamp: ByteArray)
}

/** Keeps the stamp for the life of the process only. Tests, and the default. */
class InMemoryAnnounceStampStore : AnnounceStampStore {
    private var stamp: ByteArray? = null
    override fun load(): ByteArray? = stamp?.copyOf()
    override fun save(stamp: ByteArray) { this.stamp = stamp.copyOf() }
}
