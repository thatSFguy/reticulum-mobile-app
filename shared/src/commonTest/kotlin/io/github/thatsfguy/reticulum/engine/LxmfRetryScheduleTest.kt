package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.platform.RadioConfig
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * SPEC §7.1 / flows/lxmf-outbound-retry.md worked values, LXMF 1.3.2.
 * Every expected number below was checked against LXMRouter's own
 * formulas (python -c with the pinned upstream).
 */
class LxmfRetryScheduleTest {
    private fun near(expected: Double, actual: Double, eps: Double = 1e-6) =
        assertTrue(abs(expected - actual) < eps, "expected $expected, got $actual")

    @Test fun tcpIsAFastPath() {
        val rt = LxmfRetrySchedule.roundTripS(LxmfRetrySchedule.TCP_BITRATE)
        near(6.0008, rt)
        assertFalse(LxmfRetrySchedule.isSlow(rt))
        assertEquals(5, LxmfRetrySchedule.attemptLimit(rt))
        // No jitter below AIRTIME_AWARE_MTU_TIME: always exactly 10 s.
        near(10.0, LxmfRetrySchedule.deliveryWaitS(rt, 0.999))
    }

    @Test fun noBitrateMeansRoundTripSix() {
        near(6.0, LxmfRetrySchedule.roundTripS(null))
        near(0.0, LxmfRetrySchedule.mediumPathTimeoutS(null))
        near(7.0, LxmfRetrySchedule.pathRequestDebounceS(null))
    }

    @Test fun attemptLimitsFromTheFlowDoc() {
        assertEquals(5, LxmfRetrySchedule.attemptLimit(6.0))
        assertEquals(5, LxmfRetrySchedule.attemptLimit(10.0))
        assertEquals(4, LxmfRetrySchedule.attemptLimit(14.0))
        assertEquals(3, LxmfRetrySchedule.attemptLimit(26.0))
        assertEquals(3, LxmfRetrySchedule.attemptLimit(600.0))
        // 50 / 12.5 = 4.0; 50 / 20 = 2.5 rounds half-to-even to 2, floored at 3.
        assertEquals(4, LxmfRetrySchedule.attemptLimit(12.5))
        assertEquals(3, LxmfRetrySchedule.attemptLimit(20.0))
        // 50 / 11.111 = 4.5 → Python round() gives 4, not 5.
        assertEquals(4, LxmfRetrySchedule.attemptLimit(50.0 / 4.5))
    }

    @Test fun defaultRadioIsJustBelowTheSlowLine() {
        val bps = LxmfRetrySchedule.loraBitrate(RadioConfig())
        near(1953.125, bps, 1e-3)
        assertEquals(60.0, LxmfRetrySchedule.pathRequestDebounceS(bps))
        val rt = LxmfRetrySchedule.roundTripS(bps)
        near(10.096, rt, 1e-3)
        assertTrue(LxmfRetrySchedule.isSlow(rt))
        assertEquals(5, LxmfRetrySchedule.attemptLimit(rt)) // round(4.95) = 5
        // mtu_time 2.048 > 0.5: jitter up to one MTU time on top of rtt.
        near(rt, LxmfRetrySchedule.deliveryWaitS(rt, 0.0))
        near(rt + 2.048, LxmfRetrySchedule.deliveryWaitS(rt, 1.0), 1e-3)
    }

    @Test fun kissTncIsSlow() {
        val rt = LxmfRetrySchedule.roundTripS(LxmfRetrySchedule.KISS_BITRATE)
        near(6 + 2 * 4000 / 1200.0, rt)
        assertEquals(4, LxmfRetrySchedule.attemptLimit(rt)) // 50 / 12.67 = 3.95
        assertEquals(60.0, LxmfRetrySchedule.pathRequestDebounceS(LxmfRetrySchedule.KISS_BITRATE))
        near(maxOf(7.0, rt), LxmfRetrySchedule.pathWaitS(LxmfRetrySchedule.mediumPathTimeoutS(1200.0), 0.0))
    }

    @Test fun fastLinkDebounceIsThePathWait() {
        near(7.0, LxmfRetrySchedule.pathRequestDebounceS(LxmfRetrySchedule.TCP_BITRATE))
        // 2000 bit/s exactly is not "slow".
        assertTrue(LxmfRetrySchedule.pathRequestDebounceS(2000.0) < 60.0)
    }

    @Test fun slowLoraScalesTheWait() {
        // SF12 / 125 kHz / 4:8 ≈ 183 bit/s: rtt ≈ 49.7 s.
        val bps = LxmfRetrySchedule.loraBitrate(RadioConfig(bandwidthHz = 125_000, spreadingFactor = 12, codingRate = 8))
        val rt = LxmfRetrySchedule.roundTripS(bps)
        assertTrue(rt > 40.0, "rt=$rt")
        assertEquals(3, LxmfRetrySchedule.attemptLimit(rt))
        near(rt, LxmfRetrySchedule.deliveryWaitS(rt, 0.0))
    }
}
