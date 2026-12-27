package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.store.StoredDestination
import io.github.thatsfguy.reticulum.store.StoredMessage
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The slow route a send would take: the on-air bitrate of the
 * interface that reaches the destination, and how many times the
 * payload crosses the air to get there.
 *
 * [hops] is the larger of the Reticulum hop count and the ALN mesh hop
 * count, never below 1. On a single-frequency mesh every relay
 * re-transmits the whole payload on the same channel, so the hops
 * serialize: airtime scales with them.
 */
data class SendPipe(val bitrate: Double, val hops: Int)

/**
 * How long an attachment of a given size takes to cross a [SendPipe],
 * and which image tiers stay sensible on it. Pure functions: the
 * engine works out the pipe ([ReticulumEngine.sendPipe]), the UI asks
 * this object what to offer.
 *
 * The estimate is airtime, not a promise: it ignores contention,
 * retransmits and propagation delay, so a real send is never faster.
 */
object SendTimeEstimate {
    /** Over this, a tier is greyed out and a picked file gets a warning. */
    const val SLOW_LIMIT_S = 60.0

    /** An interface at or above this bitrate is not "slow": no limits
     *  apply (TCP reports 10 Mbit/s). Upstream's slowest TCP-ish guess
     *  is far above it; LoRa tops out around 22 kbit/s at SF7/500 kHz. */
    const val FAST_BITRATE = 100_000.0

    /** A Resource part carries 464 bytes of payload in a 500-byte
     *  packet (SPEC §10: SDU = MTU − HEADER_MAXSIZE − IFAC_MIN_SIZE),
     *  plus the hashmap and the receiver's part requests. */
    private const val RESOURCE_OVERHEAD = 1.15

    /** Bytes that cross the air once per hop whatever the payload size:
     *  link request + proof, the Resource advertisement and request, the
     *  delivery proof, and the LXMF envelope (hashes, signature, msgpack). */
    private const val FIXED_BYTES = 600

    /** Seconds of airtime to deliver [bytes] over [pipe]. */
    fun seconds(bytes: Int, pipe: SendPipe): Double {
        if (pipe.bitrate <= 0) return 0.0
        val perHopBits = (bytes * RESOURCE_OVERHEAD + FIXED_BYTES) * 8
        return perHopBits / pipe.bitrate * max(1, pipe.hops)
    }

    /** True when sending [bytes] over [pipe] would take longer than
     *  [SLOW_LIMIT_S]. A null pipe (fast or unknown route) is never slow. */
    fun isSlow(bytes: Int, pipe: SendPipe?): Boolean =
        pipe != null && seconds(bytes, pipe) > SLOW_LIMIT_S

    /**
     * Whether [tier] is offered on [pipe]. On a fast route everything
     * is; on a slow one a tier whose budget would blow [SLOW_LIMIT_S]
     * is greyed out, except the smallest tier, which is always offered
     * so an image can still go however slow the route is.
     */
    fun tierAllowed(tier: ImageResolutionTier, pipe: SendPipe?): Boolean =
        tier == ImageResolutionTier.entries.minBy { it.byteBudget } ||
            !isSlow(tier.byteBudget, pipe)

    /** "~40 s", "~4 min", "~2 h". */
    fun label(seconds: Double): String {
        val s = seconds.roundToInt()
        return when {
            s < 60 -> "~${max(1, s)} s"
            s < 3600 -> "~${(seconds / 60).roundToInt()} min"
            else -> "~${(seconds / 3600).roundToInt()} h"
        }
    }

    /** The pipe a send to [dest] would take. ALN mesh hops aren't in
     *  announces, so they come from the newest message in the
     *  conversation that carried them. */
    fun pipeFor(engine: ReticulumEngine, dest: StoredDestination, messages: List<StoredMessage>): SendPipe? =
        engine.sendPipe(
            dest.hash,
            dest.hopCount,
            messages.filter { it.meshHops != null }.maxByOrNull { it.timestamp }?.meshHops,
        )

    // ---- UI text, shared so Android and iOS say the same thing ----

    fun hopsLabel(hops: Int): String = if (hops == 1) "1 hop" else "$hops hops"

    /** The image-tier chooser's explanation line. */
    fun chooserMessage(pipe: SendPipe?): String =
        if (pipe == null) "Larger sizes look better but take longer to send."
        else "Over radio, ${hopsLabel(pipe.hops)}: sizes that would take more than a minute " +
            "are greyed out. Times are airtime only."

    /** "up to 20 KB", plus " · ~2 min" on a slow route. */
    fun tierCaption(tier: ImageResolutionTier, pipe: SendPipe?): String {
        val b = tier.byteBudget
        val size = if (b >= 1024 * 1024) "${b / (1024 * 1024)} MB" else "${b / 1024} KB"
        return "up to $size" + (pipe?.let { " · " + label(seconds(b, it)) } ?: "")
    }

    /** "~4 min over radio, 3 hops" when [bytes] would be slow on [pipe],
     *  else null. Shown under a picked attachment; never a refusal. */
    fun slowWarning(bytes: Int, pipe: SendPipe?): String? =
        pipe?.takeIf { isSlow(bytes, it) }
            ?.let { "${label(seconds(bytes, it))} over radio, ${hopsLabel(it.hops)}" }
}
