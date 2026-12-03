package io.github.thatsfguy.reticulum.lxmf

import io.github.thatsfguy.reticulum.codec.MessagePack
import io.github.thatsfguy.reticulum.crypto.CryptoProvider
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive

/**
 * LXMF stamp proof-of-work per SPEC §5.7.2. Modern Sideband (≥ 1.x)
 * treats stamp-less inbound messages as low-trust and may drop them
 * at the application layer (`LXMRouter.py:1768-1770`). Senders compute
 * a 32-byte stamp value such that
 *
 *   SHA256(workblock || stamp)  has at least  target_cost  leading zero bits
 *
 * where `workblock` is an expensive 768 KiB derivation of the message
 * id, and `target_cost` is the value the recipient advertised in their
 * announce's `app_data[1]` (see `extractStampCost` in Announce.kt).
 *
 * Mirrors `LXMF/LXStamper.py::stamp_workblock` /
 * `generate_stamp` / `stamp_valid`. Verified bytewise against upstream
 * by running [findStamp] then checking the result against a Python
 * `stamp_valid` reference.
 *
 * The workblock construction is intentionally cache-unfriendly: 3000
 * rounds of 256-byte HKDF blocks, each salted with `SHA256(material
 * || msgpack(n))`. Total memory = 768 KiB, designed to resist GPU /
 * ASIC speedup. The stamp search is the SHA256-of-768KB-loop that
 * scales as 2^target_cost on average.
 */
object LxmfStamp {

    /** SPEC §5.7.2: `WORKBLOCK_EXPAND_ROUNDS_LEGACY = 3000`, the
     *  expansion LXMF ≤ 1.3.1 generated message stamps over. Since LXMF
     *  1.3.2 it is used only to validate; see [generateOutboundStamp]. */
    const val WORKBLOCK_EXPAND_ROUNDS: Int = 3000

    /** SPEC §5.7.1: `LXMessage.STAMP_SIZE = HASHLENGTH//8 = 32 bytes`. */
    const val STAMP_SIZE: Int = 32

    /** Defensive upper bound on the attacker-controlled `target_cost`
     *  we'll even attempt. `target_cost` comes straight from the
     *  recipient's announce app_data, and PoW cost grows as 2^cost, so
     *  an unbounded value is a CPU/battery-exhaustion vector the moment
     *  the user messages a hostile peer. At ~100 μs/try on a mid-range
     *  phone, cost 18 ≈ 2^18 tries ≈ ~26 s — near the "refuse rather
     *  than block indefinitely" line and comfortably above Sideband's
     *  real-world configs (8-12 personal, up to ~16 spam-sensitive).
     *  Costs above this are refused upfront (send unstamped). A hard
     *  wall-clock backstop for anything under the cap that still runs
     *  long on a slow device lives at the call site
     *  ([STAMP_COMPUTE_BUDGET_MS]). Audit reference: 2026-07-28 M6
     *  (was 24 ≈ ~28 min, contradicting its own rationale). */
    const val MAX_TARGET_COST: Int = 18

    /** Hard wall-clock budget for a single stamp search, enforced by the
     *  caller with withTimeout. Independent of device speed: even a
     *  within-cap cost that happens to run long on a slow CPU is bounded,
     *  after which we send the message unstamped rather than hang the
     *  send. Audit reference: 2026-07-28 M6. */
    const val STAMP_COMPUTE_BUDGET_MS: Long = 60_000L

    /** Wall-clock budget for VALIDATING one inbound stamp (SPEC §5.7.4
     *  receive side). Verification is a single 768 KiB workblock build
     *  plus one SHA256 — far cheaper than generation, which searches
     *  2^cost times over the same workblock — but it is still ~1-3 s of
     *  CPU on a slow phone and the trigger is attacker-supplied (any
     *  peer can attach 32 garbage bytes and make us derive the
     *  workblock). Bounded here so a flood can't peg the CPU; a
     *  timed-out validation counts as "not valid". Paired with the
     *  caller's per-message_id verdict cache so a replayed message is
     *  never re-derived. */
    const val STAMP_VERIFY_BUDGET_MS: Long = 10_000L

    /** Advertised-cost ceiling we allow the local user to select for
     *  their OWN destination (announce `app_data[1]`, SPEC §5.7.4).
     *  Capped at [MAX_TARGET_COST] because a cost above what our own
     *  sender would attempt is self-isolating: peers running this same
     *  client would refuse the PoW and send unstamped, which we would
     *  then drop when enforcing. */
    const val MAX_ADVERTISED_COST: Int = MAX_TARGET_COST

    /**
     * Compute the `message_id` per upstream
     * `LXMessage.py::__update_message_id` — the input material for
     * the stamp workblock.
     *
     * `message_id = SHA256(dest_hash || src_hash || packed_payload_4_elements)`
     *
     * Note: the `packed_payload` here is the 4-element form
     * (`[timestamp, title, content, fields]`), NOT the 5-element form
     * that ALSO includes the stamp — chicken-and-egg avoidance, since
     * the stamp is what we're computing.
     */
    suspend fun computeMessageId(
        destHash: ByteArray,
        sourceHash: ByteArray,
        packedPayload4: ByteArray,
        crypto: CryptoProvider,
    ): ByteArray {
        val input = ByteArray(destHash.size + sourceHash.size + packedPayload4.size)
        destHash.copyInto(input, 0)
        sourceHash.copyInto(input, destHash.size)
        packedPayload4.copyInto(input, destHash.size + sourceHash.size)
        return crypto.sha256(input)
    }

    /**
     * Build the 768 KiB workblock per SPEC §5.7.2 step 1. Pure CPU /
     * memory work — call from `Dispatchers.Default` or equivalent
     * since on slow phones this can take a few seconds.
     *
     * Verified bytewise against upstream `LXMF/LXStamper.py:18-30`
     * via the `LxmfStampInteropTest` against a Python reference run.
     */
    suspend fun buildWorkblock(
        material: ByteArray,
        crypto: CryptoProvider,
        rounds: Int = WORKBLOCK_EXPAND_ROUNDS,
    ): ByteArray = coroutineScope {
        val chunkLen = 256
        val out = ByteArray(rounds * chunkLen)
        for (n in 0 until rounds) {
            ensureActive()  // honor cancellation between rounds
            val packedN = MessagePack.encode(n)
            // salt = SHA256(material || msgpack(n))
            val saltInput = ByteArray(material.size + packedN.size)
            material.copyInto(saltInput, 0)
            packedN.copyInto(saltInput, material.size)
            val salt = crypto.sha256(saltInput)
            // chunk = HKDF(length=256, ikm=material, salt=salt, info=∅)
            val chunk = crypto.hkdfDerive(material, salt, ByteArray(0), chunkLen)
            chunk.copyInto(out, n * chunkLen)
        }
        out
    }

    /**
     * SPEC §5.7.2 step 2: does this 32-byte `stamp` satisfy the
     * `target_cost` over `workblock`?
     *
     *   target  = 1 << (256 - target_cost)
     *   valid   = int.from_bytes(SHA256(workblock || stamp), "big") <= target
     *
     * Equivalent (and faster than constructing a 256-bit big-int):
     * the SHA256 result has ≥ `target_cost` leading zero BITS.
     */
    suspend fun stampValid(
        stamp: ByteArray,
        workblock: ByteArray,
        targetCost: Int,
        crypto: CryptoProvider,
    ): Boolean {
        require(stamp.size == STAMP_SIZE) {
            "stamp must be ${STAMP_SIZE}B (got ${stamp.size})"
        }
        val input = ByteArray(workblock.size + stamp.size)
        workblock.copyInto(input, 0)
        stamp.copyInto(input, workblock.size)
        val digest = crypto.sha256(input)
        return leadingZeroBits(digest) >= targetCost
    }

    /**
     * SPEC §5.7.2 step 2: brute-force search for a 32-byte `stamp`
     * value that satisfies [stampValid]. Counter-based — increments a
     * 64-bit big-endian counter in the trailing 8 bytes of the stamp,
     * keeping the leading 24 bytes zero. Matches upstream's "iterate
     * and test" approach (`LXStamper.py::generate_stamp`) without
     * specifying exact byte layout; receivers don't care HOW the
     * stamp was found, only that it validates.
     *
     * Expected iterations ≈ 2^target_cost. CPU work is dominated by
     * the inner SHA256 over `workblock(768 KiB) || stamp(32B)`. On a
     * mid-range Android device that's ~100 μs per try, so:
     *
     *   target_cost=8  ≈ 256 tries × 100 μs   ≈ 25 ms
     *   target_cost=12 ≈ 4096 tries × 100 μs  ≈ 0.4 s
     *   target_cost=16 ≈ 65k tries × 100 μs   ≈ 7 s
     *   target_cost=20 ≈ 1M tries × 100 μs    ≈ 100 s
     *
     * Defensive cap at [MAX_TARGET_COST]; rejects with
     * IllegalArgumentException before starting so the UI can degrade
     * gracefully (caller catches and surfaces "stamp too expensive,
     * not sending"). The caller additionally enforces a
     * [STAMP_COMPUTE_BUDGET_MS] wall-clock timeout around the search.
     *
     * Cancellable: checks the coroutine scope every 1024 iterations
     * so the user can abort an in-progress send before the search
     * completes.
     */
    /**
     * The stamp we attach to an outbound message: SPEC §5.7.2 callout,
     * "Sender: emit the non-expanded form to match upstream". LXMF 1.3.2
     * generates over the bare 32-byte message_id
     * (`LXMF/LXMessage.py:335`, `WORKBLOCK_EXPAND_ROUNDS = 0`), and LXMF
     * 1.3 labels its expanded-form fallback transitory. An LXMF ≤ 1.2
     * recipient validates only the expanded form, so if it enforces
     * stamps it drops these; one that doesn't enforce only flags them.
     */
    suspend fun generateOutboundStamp(
        messageId: ByteArray,
        targetCost: Int,
        crypto: CryptoProvider,
    ): ByteArray = findStamp(messageId, targetCost, crypto)

    suspend fun findStamp(
        workblock: ByteArray,
        targetCost: Int,
        crypto: CryptoProvider,
    ): ByteArray = coroutineScope {
        require(targetCost in 1..MAX_TARGET_COST) {
            "targetCost $targetCost outside [1, $MAX_TARGET_COST]"
        }
        val stamp = ByteArray(STAMP_SIZE)
        val combined = ByteArray(workblock.size + STAMP_SIZE)
        workblock.copyInto(combined, 0)

        var counter = 0L
        while (true) {
            if (counter and 0x3FFL == 0L) ensureActive()  // every 1024 tries
            // Write the counter as big-endian uint64 in stamp[24..32].
            stamp[24] = (counter ushr 56).toByte()
            stamp[25] = (counter ushr 48).toByte()
            stamp[26] = (counter ushr 40).toByte()
            stamp[27] = (counter ushr 32).toByte()
            stamp[28] = (counter ushr 24).toByte()
            stamp[29] = (counter ushr 16).toByte()
            stamp[30] = (counter ushr 8).toByte()
            stamp[31] = counter.toByte()
            stamp.copyInto(combined, workblock.size)
            val digest = crypto.sha256(combined)
            if (leadingZeroBits(digest) >= targetCost) {
                return@coroutineScope stamp.copyOf()
            }
            counter++
        }
        @Suppress("UNREACHABLE_CODE")  // KT compiler may not see the early return
        stamp
    }

    /**
     * SPEC §5.7.2 step 3: the actual "value" of a stamp — the number
     * of leading zero bits in `SHA256(workblock || stamp)`. A valid
     * stamp's value is ≥ the recipient's required `target_cost`;
     * anything above that is effort the sender spent voluntarily and
     * is exposed to the application for prioritisation (upstream
     * `LXStamper.py::stamp_value`).
     *
     * Returns 0 for a wrong-length stamp rather than throwing —
     * inbound stamps are attacker-controlled and a malformed one is
     * simply worthless, not exceptional.
     */
    suspend fun stampValue(
        stamp: ByteArray,
        workblock: ByteArray,
        crypto: CryptoProvider,
    ): Int {
        if (stamp.size != STAMP_SIZE) return 0
        val input = ByteArray(workblock.size + stamp.size)
        workblock.copyInto(input, 0)
        stamp.copyInto(input, workblock.size)
        return leadingZeroBits(crypto.sha256(input))
    }

    /**
     * Receive-side convenience: return the inbound `stamp`'s
     * [stampValue] over the better of the two workblock forms. Returns 0 when
     * the stamp is absent or the wrong length — i.e. "no proof of
     * work was done" — so the caller's `value >= requiredCost` test is
     * the single decision point.
     *
     * NOT ticket-aware. SPEC §5.7.3 tickets (a pre-shared 16-byte
     * secret that turns the stamp into the 16-byte
     * `truncated_hash(ticket || message_id)`)
     * are unimplemented here: we never issue tickets via
     * `FIELD_TICKET`, so no peer can hold one for us, and a
     * ticket-shaped stamp from a peer would simply fail the PoW test
     * like any other invalid value.
     */
    suspend fun validateInboundStamp(
        stamp: ByteArray?,
        messageId: ByteArray,
        crypto: CryptoProvider,
        requiredCost: Int = Int.MAX_VALUE,
    ): Int {
        if (stamp == null || stamp.size != STAMP_SIZE) return 0
        // SPEC §5.7.2 callout: LXMF 1.3.2 generates over the NON-expanded
        // workblock (the 32-byte message_id itself) and LXMF ≤ 1.3.1 over
        // the 3000-round expansion. Upstream's validate_stamp tries the
        // non-expanded form first, then the expanded one. The first check
        // is one SHA-256, so skip the 768 KiB expansion when it already
        // meets [requiredCost].
        val nonExpanded = stampValue(stamp, messageId, crypto)
        if (nonExpanded >= requiredCost) return nonExpanded
        val workblock = buildWorkblock(messageId, crypto)
        return maxOf(nonExpanded, stampValue(stamp, workblock, crypto))
    }

    /**
     * Count leading zero bits across the byte array, MSB-first. Used
     * by [stampValid] and [findStamp] to test the target_cost without
     * constructing a 256-bit BigInteger comparison.
     */
    internal fun leadingZeroBits(bytes: ByteArray): Int {
        var count = 0
        for (b in bytes) {
            val unsigned = b.toInt() and 0xFF
            if (unsigned == 0) {
                count += 8
                continue
            }
            // count leading zeros in the byte: 0..7
            var bit = 7
            while (bit >= 0) {
                if ((unsigned ushr bit) and 1 == 1) return count
                count++
                bit--
            }
            return count  // unreachable; loop above would have returned
        }
        return count
    }
}
