package io.github.thatsfguy.reticulum.android.ui.screens

import io.github.thatsfguy.reticulum.store.StoredMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiptTextTest {
    private fun out(state: String, sentMs: Long = 1_000_000L, lastMs: Long = sentMs) = StoredMessage(
        contactHash = "00", direction = "outgoing", content = "hi",
        timestamp = sentMs, state = state, lastAttempt = lastMs,
    )

    @Test fun `mesh hops replace a zero Reticulum hop count`() {
        assertEquals("-71 dBm · 3 mesh hops", linkQuality(out("delivered").copy(rssi = -71, hopCount = 0, meshHops = 3)))
    }

    @Test fun `Reticulum hops beyond the mesh still show`() {
        assertEquals("1 mesh hop · 2 hops", linkQuality(out("delivered").copy(hopCount = 2, meshHops = 1)))
    }

    @Test fun `nothing known gives no text`() {
        assertNull(linkQuality(out("delivered")))
    }

    @Test fun `round trip is send to receipt`() {
        assertEquals("4.2 s", roundTripText(out("delivered", lastMs = 1_004_200L)))
        assertEquals("42 s", roundTripText(out("delivered", lastMs = 1_042_000L)))
        assertEquals("2 min 5 s", roundTripText(out("delivered", lastMs = 1_125_000L)))
    }

    @Test fun `no round trip until delivered`() {
        assertNull(roundTripText(out("pending", lastMs = 1_004_200L)))
        assertNull(roundTripText(out("failed", lastMs = 1_004_200L)))
    }
}
