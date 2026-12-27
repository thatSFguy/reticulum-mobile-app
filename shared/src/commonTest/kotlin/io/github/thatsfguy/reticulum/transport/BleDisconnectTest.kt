package io.github.thatsfguy.reticulum.transport

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BleDisconnectTest {

    @Test
    fun knownStatusesHaveAMeaning() {
        assertEquals("closed without an error", bleDisconnectMeaning(0))
        assertEquals("no answer from the node: out of range, or it lost power", bleDisconnectMeaning(8))
        assertEquals("the node ended the connection", bleDisconnectMeaning(19))
        assertEquals("this phone ended the connection", bleDisconnectMeaning(22))
        assertEquals("general Android Bluetooth failure", bleDisconnectMeaning(133))
    }

    @Test
    fun unknownStatusHasNoMeaning() {
        assertNull(bleDisconnectMeaning(62))
        assertNull(bleDisconnectMeaning(-1))
    }

    @Test
    fun lineShowsNumberMeaningAndDuration() {
        assertEquals(
            "BLE: connection lost after 42 s, status 8 (no answer from the node: out of range, or it lost power)",
            bleConnectionLostLine(8, 42_500),
        )
    }

    @Test
    fun unknownStatusStillShowsTheNumber() {
        assertEquals("BLE: connection lost after 5 s, status 62", bleConnectionLostLine(62, 5_000))
    }

    @Test
    fun missingStatusSaysSo() {
        assertEquals("BLE: connection lost after 0 s, no status reported", bleConnectionLostLine(null, 300))
    }

    @Test
    fun longDurationsUseLargerUnits() {
        assertTrue(bleConnectionLostLine(19, 10 * 60_000L).contains("after 10 min,"))
        assertTrue(bleConnectionLostLine(19, (3 * 3600 + 7 * 60) * 1000L).contains("after 3 h 7 min,"))
        assertTrue(bleConnectionLostLine(19, -5).contains("after 0 s,"))
    }

    @Test
    fun lineKeepsThePrefixTheLogFilterMatches() {
        assertTrue(bleConnectionLostLine(8, 1000).startsWith("BLE:"))
    }
}
