package io.github.thatsfguy.reticulum.engine

import io.github.thatsfguy.reticulum.platform.RadioConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SendTimeEstimateTest {
    private val sf10 = LxmfRetrySchedule.loraBitrate(RadioConfig())

    @Test fun hopsMultiplyTheAirtime() {
        val one = SendTimeEstimate.seconds(17 * 1024, SendPipe(sf10, 1))
        val three = SendTimeEstimate.seconds(17 * 1024, SendPipe(sf10, 3))
        assertEquals(one * 3, three, 1e-9)
        // The case that prompted this: a 17 KB file over 3 LoRa hops at
        // the default radio settings is minutes, not seconds.
        assertTrue(three in 180.0..300.0, "got $three s")
    }

    @Test fun aFastRouteOffersEveryTier() {
        ImageResolutionTier.entries.forEach { assertTrue(SendTimeEstimate.tierAllowed(it, null), "$it") }
    }

    @Test fun oneLoraHopGreysOutMicroAndUp() {
        val pipe = SendPipe(sf10, 1)
        val allowed = ImageResolutionTier.entries.filter { SendTimeEstimate.tierAllowed(it, pipe) }
        assertEquals(listOf(ImageResolutionTier.MINI, ImageResolutionTier.TINY), allowed)
    }

    @Test fun theSmallestTierIsAlwaysOffered() {
        val pipe = SendPipe(sf10, 8)
        assertTrue(SendTimeEstimate.isSlow(ImageResolutionTier.TINY.byteBudget, pipe))
        assertEquals(
            listOf(ImageResolutionTier.TINY),
            ImageResolutionTier.entries.filter { SendTimeEstimate.tierAllowed(it, pipe) },
        )
    }

    @Test fun aFastRadioLetsBiggerTiersThrough() {
        val sf7wide = LxmfRetrySchedule.loraBitrate(RadioConfig(spreadingFactor = 7, bandwidthHz = 500_000L))
        assertTrue(SendTimeEstimate.tierAllowed(ImageResolutionTier.SMALL, SendPipe(sf7wide, 1)))
        assertFalse(SendTimeEstimate.tierAllowed(ImageResolutionTier.MEDIUM, SendPipe(sf7wide, 1)))
    }

    @Test fun labels() {
        assertEquals("~1 s", SendTimeEstimate.label(0.2))
        assertEquals("~45 s", SendTimeEstimate.label(45.0))
        assertEquals("~4 min", SendTimeEstimate.label(253.0))
        assertEquals("~2 h", SendTimeEstimate.label(7000.0))
    }
}
