package io.github.thatsfguy.reticulum.android.platform

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The "Add node" picker must not reorder rows as RSSI changes: it used to
 * sort by RSSI on every advertisement, so nearby nodes swapped places
 * several times a second.
 */
class NodeDiscoveryTest {

    private val classicB = BondedDevice("bravo-classic", "00:00:00:00:00:B2", 1)
    private val classicA = BondedDevice("Alpha-classic", "00:00:00:00:00:A1", 1)

    private fun merge(vararg ble: DiscoveredDevice) = NodeDiscovery.merge(
        ble.toList(),
        listOf(classicB, classicA),
        setOf(classicB.address, classicA.address),
    ).map { it.address }

    @Test
    fun bleDevicesKeepScanOrderWhateverTheirSignal() {
        val first = DiscoveredDevice("RNode A", "AA:AA:AA:AA:AA:01", rssi = -90)
        val second = DiscoveredDevice("RNode B", "AA:AA:AA:AA:AA:02", rssi = -40)
        assertEquals(
            listOf(first.address, second.address, classicA.address, classicB.address),
            merge(first, second),
        )
        // The first device's signal jumps above the second's: no reorder.
        assertEquals(
            merge(first, second),
            merge(first.copy(rssi = -30), second.copy(rssi = -95)),
        )
    }
}
