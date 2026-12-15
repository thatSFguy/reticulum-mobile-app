package io.github.thatsfguy.reticulum.transport

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ConnectionMemory.resolve] — the pure decision the app/service runs
 * on a cold start to decide which transport (if any) to auto-reconnect.
 *
 * camelCase test names keep the iosTest Kotlin/Native compile happy.
 */
class ConnectionMemoryTest {

    private fun resolve(
        autoReconnect: Boolean = true,
        kind: String? = null,
        bleAddress: String? = null,
        bleName: String? = null,
        btClassicAddress: String? = null,
        btClassicName: String? = null,
        tcpHost: String? = null,
        tcpPort: Int? = null,
    ) = ConnectionMemory.resolve(
        autoReconnect = autoReconnect,
        kind = kind,
        bleAddress = bleAddress,
        bleName = bleName,
        btClassicAddress = btClassicAddress,
        btClassicName = btClassicName,
        tcpHost = tcpHost,
        tcpPort = tcpPort,
    )

    @Test
    fun autoReconnectOffYieldsNull() {
        // The opt-out toggle short-circuits everything else.
        assertNull(resolve(autoReconnect = false, kind = "tcp", tcpHost = "h", tcpPort = 7822))
    }

    @Test
    fun noRememberedKindYieldsNull() {
        assertNull(resolve(kind = null))
        assertNull(resolve(kind = ""))
        // A kind we don't auto-restore (e.g. USB needs a re-granted
        // device permission) must not resolve.
        assertNull(resolve(kind = "usb"))
    }

    @Test
    fun bleResolvesWithAddress() {
        assertEquals(
            ConnectionMemory.Ble("AA:BB:CC:DD:EE:FF", "RNode"),
            resolve(kind = "ble", bleAddress = "AA:BB:CC:DD:EE:FF", bleName = "RNode"),
        )
    }

    @Test
    fun bleWithBlankAddressYieldsNull() {
        assertNull(resolve(kind = "ble", bleAddress = ""))
        assertNull(resolve(kind = "ble", bleAddress = null))
    }

    @Test
    fun bleBlankNameNormalizesToNull() {
        val m = resolve(kind = "ble", bleAddress = "AA:BB", bleName = "") as ConnectionMemory.Ble
        assertNull(m.name)
    }

    @Test
    fun btClassicResolvesWithAddress() {
        assertEquals(
            ConnectionMemory.BtClassic("11:22:33:44:55:66", "RNode BT"),
            resolve(kind = "btclassic", btClassicAddress = "11:22:33:44:55:66", btClassicName = "RNode BT"),
        )
    }

    @Test
    fun btClassicWithBlankAddressYieldsNull() {
        assertNull(resolve(kind = "btclassic", btClassicAddress = ""))
        assertNull(resolve(kind = "btclassic", btClassicAddress = null))
    }

    @Test
    fun tcpResolvesWithHostAndPort() {
        assertEquals(
            ConnectionMemory.Tcp("rns.example.net", 7822),
            resolve(kind = "tcp", tcpHost = "rns.example.net", tcpPort = 7822),
        )
    }

    @Test
    fun tcpWithBlankHostYieldsNull() {
        assertNull(resolve(kind = "tcp", tcpHost = "", tcpPort = 7822))
        assertNull(resolve(kind = "tcp", tcpHost = null, tcpPort = 7822))
    }

    @Test
    fun tcpWithOutOfRangePortYieldsNull() {
        assertNull(resolve(kind = "tcp", tcpHost = "h", tcpPort = 0))
        assertNull(resolve(kind = "tcp", tcpHost = "h", tcpPort = 70_000))
        assertNull(resolve(kind = "tcp", tcpHost = "h", tcpPort = null))
    }

    // ---- resolveAll: the multi-transport cold-start restore -----------

    private fun resolveAll(
        autoReconnect: Boolean = true,
        kinds: Set<String> = emptySet(),
        bleAddress: String? = null,
        bleName: String? = null,
        btClassicAddress: String? = null,
        btClassicName: String? = null,
        tcpHost: String? = null,
        tcpPort: Int? = null,
    ) = ConnectionMemory.resolveAll(
        autoReconnect = autoReconnect,
        kinds = kinds,
        bleAddress = bleAddress,
        bleName = bleName,
        btClassicAddress = btClassicAddress,
        btClassicName = btClassicName,
        tcpHost = tcpHost,
        tcpPort = tcpPort,
    )

    @Test
    fun resolveAllRestoresEverySimultaneousTransport() {
        // The bug this fixes: TCP + a BLE RNode connected at once must
        // BOTH come back, not just the last one connected.
        val resolved = resolveAll(
            kinds = setOf(ConnectionMemory.KIND_TCP, ConnectionMemory.KIND_BLE),
            tcpHost = "rns.example.net",
            tcpPort = 7822,
            bleAddress = "AA:BB:CC:DD:EE:FF",
            bleName = "RNode 1234",
        )
        assertEquals(2, resolved.size)
        assertTrue(resolved.contains(ConnectionMemory.Tcp("rns.example.net", 7822)))
        assertTrue(resolved.contains(ConnectionMemory.Ble("AA:BB:CC:DD:EE:FF", "RNode 1234")))
    }

    @Test
    fun resolveAllDropsKindFromRemovedTransport() {
        // An upgraded install can still remember "agnosticlora", a
        // transport the app no longer has. It is skipped; TCP survives.
        val resolved = resolveAll(
            kinds = setOf("agnosticlora", ConnectionMemory.KIND_TCP),
            tcpHost = "h",
            tcpPort = 7822,
        )
        assertEquals(listOf(ConnectionMemory.Tcp("h", 7822)), resolved)
    }

    @Test
    fun resolveAllOffYieldsEmpty() {
        assertTrue(
            resolveAll(autoReconnect = false, kinds = setOf(ConnectionMemory.KIND_TCP), tcpHost = "h", tcpPort = 7822).isEmpty(),
        )
    }

    @Test
    fun resolveAllEmptyKindsYieldsEmpty() {
        assertTrue(resolveAll(kinds = emptySet()).isEmpty())
    }

    @Test
    fun resolveAllDropsKindsWithMalformedParams() {
        // A remembered kind whose params went missing/invalid is skipped,
        // but valid siblings still resolve.
        val resolved = resolveAll(
            kinds = setOf(ConnectionMemory.KIND_TCP, ConnectionMemory.KIND_BLE),
            tcpHost = "h",
            tcpPort = 7822,
            bleAddress = "", // blank → dropped
        )
        assertEquals(listOf(ConnectionMemory.Tcp("h", 7822)), resolved)
    }

    @Test
    fun kindPropertyRoundTripsTheConstants() {
        assertEquals(ConnectionMemory.KIND_BLE, ConnectionMemory.Ble("a", null).kind)
        assertEquals(ConnectionMemory.KIND_BT_CLASSIC, ConnectionMemory.BtClassic("a", null).kind)
        assertEquals(ConnectionMemory.KIND_TCP, ConnectionMemory.Tcp("h", 1).kind)
    }
}
