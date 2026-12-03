package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.platform.RadioConfig
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.round

/**
 * LXMF outbound retry timing, as upstream LXMF ≥ 1.2 schedules it.
 * SPEC §7.1 and `flows/lxmf-outbound-retry.md` (erratum 2026-12-03:
 * the old fixed 10 s × 5 schedule "retries LoRa paths too often, gives
 * up too soon on slow links, and floods `path?` requests").
 *
 * Every formula mirrors `LXMF/LXMRouter.py` 1.3.2 and
 * `RNS/Transport.py` 1.6.2; citations inline. Pure functions, all in
 * seconds, so the schedule is unit-testable without an engine.
 *
 * What we deliberately do NOT copy: upstream's 4-second outbound tick.
 * It only quantises the waits (a 10 s wait becomes 12 s); we sleep
 * exactly.
 */
object LxmfRetrySchedule {
    /** `LXMRouter.MAX_DELIVERY_ATTEMPTS`. */
    const val MAX_DELIVERY_ATTEMPTS = 5
    /** `LXMRouter.DELIVERY_RETRY_WAIT`. */
    const val DELIVERY_RETRY_WAIT_S = 10.0
    /** `LXMRouter.PATH_REQUEST_WAIT`. */
    const val PATH_REQUEST_WAIT_S = 7.0
    /** `LXMRouter.PATH_REQUEST_DEBOUNCE`. */
    const val PATH_REQUEST_DEBOUNCE_S = 60.0
    /** `LXMRouter.SLOW_INTERFACE_BITRATE`, bit/s. */
    const val SLOW_INTERFACE_BITRATE = 2000.0
    /** `LXMRouter.AIRTIME_AWARE_MTU_TIME`. */
    const val AIRTIME_AWARE_MTU_TIME_S = 0.5
    /** `RNS.Reticulum.DEFAULT_PER_HOP_TIMEOUT`. */
    const val DEFAULT_PER_HOP_TIMEOUT_S = 6.0
    /** `RNS.Reticulum.MINIMUM_BITRATE`. */
    const val MINIMUM_BITRATE = 5.0
    private const val MTU_BITS = 500 * 8.0

    // ---- interface bitrates, as upstream's interfaces report them ----

    /** `TCPClientInterface.BITRATE_GUESS`. */
    const val TCP_BITRATE = 10_000_000.0
    /** `KISSInterface.BITRATE_GUESS` / `AX25KISSInterface.BITRATE_GUESS`. */
    const val KISS_BITRATE = 1200.0

    /**
     * `RNodeInterface.updateBitrate` (RNS/Interfaces/RNodeInterface.py:699-701):
     * `sf * ((4/cr) / (2^sf / (bw/1000))) * 1000`. SF10 / 250 kHz / 4:5,
     * our default, is ~1953 bit/s: just under the slow-interface line.
     */
    fun loraBitrate(config: RadioConfig): Double {
        val sf = config.spreadingFactor.toDouble()
        val cr = config.codingRate.toDouble()
        val bwKhz = config.bandwidthHz / 1000.0
        if (sf <= 0 || cr <= 0 || bwKhz <= 0) return 0.0
        return sf * ((4.0 / cr) / (2.0.pow(sf) / bwKhz)) * 1000.0
    }

    // ---- round trip ----

    /**
     * `LXMRouter.destination_round_trip` for a destination whose next hop
     * runs at [nextHopBitrate] bit/s: `2 * mtu_time + 6`, where `mtu_time`
     * is one MTU over that interface (`Transport.first_hop_timeout − 6`).
     * A null or zero bitrate means no latency estimate (round trip 6).
     */
    fun roundTripS(nextHopBitrate: Double?): Double {
        val mtuTime = if (nextHopBitrate != null && nextHopBitrate > 0) MTU_BITS / nextHopBitrate else 0.0
        return 2 * max(mtuTime, 0.0) + DEFAULT_PER_HOP_TIMEOUT_S
    }

    /**
     * `Transport.medium_path_timeout`: a full MTU round trip on the slowest
     * online interface plus 6 s, or 0 when no interface reports a bitrate.
     * The round trip used when there is no path.
     */
    fun mediumPathTimeoutS(lowestBitrate: Double?): Double {
        if (lowestBitrate == null || lowestBitrate <= 0) return 0.0
        return 2 * (MTU_BITS / max(lowestBitrate, MINIMUM_BITRATE)) + DEFAULT_PER_HOP_TIMEOUT_S
    }

    /** One-way MTU time implied by a round trip. */
    fun mtuTimeS(roundTrip: Double): Double = (roundTrip - DEFAULT_PER_HOP_TIMEOUT_S) / 2

    /** `LXMRouter.slow_path`: round trip over `DELIVERY_RETRY_WAIT`. */
    fun isSlow(roundTrip: Double): Boolean = roundTrip > DELIVERY_RETRY_WAIT_S

    // ---- schedule_attempt (LXMF/LXMRouter.py:2020-2038) ----

    /**
     * Attempt cap: 5, or `max(3, round(50 / round_trip))` once the round
     * trip exceeds 10 s. Python's `round` is half-to-even, and so is
     * [kotlin.math.round].
     */
    fun attemptLimit(roundTrip: Double): Int =
        if (roundTrip > DELIVERY_RETRY_WAIT_S)
            max(3, round(MAX_DELIVERY_ATTEMPTS * DELIVERY_RETRY_WAIT_S / roundTrip).toInt())
        else MAX_DELIVERY_ATTEMPTS

    /** Jitter added to a wait: `uniform(0, mtu_time)` once the one-way
     *  MTU time exceeds 0.5 s, else none. [unit] is a uniform [0, 1). */
    private fun jitterS(roundTrip: Double, unit: Double): Double {
        val mtuTime = mtuTimeS(roundTrip)
        return if (mtuTime > AIRTIME_AWARE_MTU_TIME_S) unit * mtuTime else 0.0
    }

    /** Wait after a send or link attempt: `max(10, round_trip)` + jitter. */
    fun deliveryWaitS(roundTrip: Double, unit: Double): Double =
        max(DELIVERY_RETRY_WAIT_S, roundTrip) + jitterS(roundTrip, unit)

    /**
     * Wait after a path request: `max(7, medium_path_timeout)` + jitter.
     * Upstream ends it early when the path arrives; callers do the same.
     */
    fun pathWaitS(mediumPathTimeout: Double, unit: Double): Double =
        max(PATH_REQUEST_WAIT_S, mediumPathTimeout) + jitterS(mediumPathTimeout, unit)

    /**
     * `LXMRouter.request_path` debounce window for one destination: 60 s
     * while any online interface is slower than 2000 bit/s, otherwise
     * `max(PATH_REQUEST_WAIT, medium_path_timeout)`.
     */
    fun pathRequestDebounceS(lowestBitrate: Double?): Double =
        if (lowestBitrate != null && lowestBitrate > 0 && lowestBitrate < SLOW_INTERFACE_BITRATE) PATH_REQUEST_DEBOUNCE_S
        else max(PATH_REQUEST_WAIT_S, mediumPathTimeoutS(lowestBitrate))
}
