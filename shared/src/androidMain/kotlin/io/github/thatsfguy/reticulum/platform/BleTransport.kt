package io.github.thatsfguy.reticulum.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import io.github.thatsfguy.reticulum.transport.CMD_DATA
import io.github.thatsfguy.reticulum.transport.RadioSidecar
import io.github.thatsfguy.reticulum.transport.IncomingPacket
import io.github.thatsfguy.reticulum.transport.KissParser
import io.github.thatsfguy.reticulum.transport.Transport
import io.github.thatsfguy.reticulum.transport.TransportState
import io.github.thatsfguy.reticulum.transport.buildKissFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Nordic UART Service (NUS) BLE transport. Talks to an RNode (or any
 * NUS-speaking device) by:
 *
 *   - opening a GATT connection to a previously-discovered [BluetoothDevice]
 *   - discovering the NUS service + TX/RX characteristics
 *   - requesting a 247-byte MTU (KISS frames may need multiple notifications)
 *   - enabling notifications on the RX characteristic
 *   - feeding inbound bytes into a [KissParser] and emitting CMD_DATA frames
 *     as [IncomingPacket]s, attaching the most recent RSSI/SNR values
 *   - on send, KISS-framing the outbound packet (CMD_DATA) and writing to
 *     the TX characteristic in MTU-sized chunks (no-response writes)
 *
 * Permissions are not requested here — Activity/Service layer must hold
 * BLUETOOTH_CONNECT (and BLUETOOTH_SCAN if scanning was used to find the
 * device) before constructing this transport.
 */
@SuppressLint("MissingPermission")
class BleTransport(
    private val context: Context,
    private val device: BluetoothDevice,
    private val scope: CoroutineScope,
) : Transport {

    private val _state = MutableStateFlow(TransportState.Disconnected)
    override val state: StateFlow<TransportState> = _state
    override val endpoint: String get() = "ble:${device.address}"

    private val _incoming = MutableSharedFlow<IncomingPacket>(replay = 0, extraBufferCapacity = 64)
    override val incoming: Flow<IncomingPacket> = _incoming.asSharedFlow()

    private var gatt: BluetoothGatt? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var negotiatedMtu: Int = 23 // ATT minimum

    /** The `status` Android gave for the last disconnect, or null when
     *  none was reported (never disconnected, or closed from our side
     *  without a callback). See `bleDisconnectMeaning` for the codes. */
    @Volatile
    var lastDisconnectStatus: Int? = null
        private set

    private val writeLock = Mutex()

    /** RSSI / SNR / ALN mesh hops sent just before each CMD_DATA frame. */
    private val sidecar = RadioSidecar()

    private val parser = KissParser { cmd, payload ->
        sidecar.accept(cmd, payload)?.let { _incoming.tryEmit(it) }
    }

    // Each callback completion resumes the corresponding suspending operation.
    private var servicesContinuation: kotlinx.coroutines.CancellableContinuation<Unit>? = null
    private var mtuContinuation: kotlinx.coroutines.CancellableContinuation<Int>? = null
    private var descWriteContinuation: kotlinx.coroutines.CancellableContinuation<Unit>? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    _state.value = TransportState.Connecting
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    // Before _state changes, so whoever is collecting
                    // the state reads the reason for this very drop.
                    lastDisconnectStatus = status
                    _state.value = TransportState.Disconnected
                    // Fail whatever step of connect() is waiting. Before,
                    // this resumed a continuation nothing ever set, so a
                    // connection that failed outright (status 133: the
                    // device never answered) left connect() waiting on
                    // service discovery forever, stuck at "Connecting…".
                    val err = IllegalStateException(
                        if (status != BluetoothGatt.GATT_SUCCESS) "BLE connection failed, status=$status"
                        else "BLE disconnected before ready",
                    )
                    servicesContinuation?.resumeWithException(err)
                    servicesContinuation = null
                    mtuContinuation?.resumeWithException(err)
                    mtuContinuation = null
                    descWriteContinuation?.resumeWithException(err)
                    descWriteContinuation = null
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                servicesContinuation?.resumeWithException(IllegalStateException("Service discovery failed: $status"))
            } else {
                servicesContinuation?.resume(Unit)
            }
            servicesContinuation = null
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu
                mtuContinuation?.resume(mtu)
            } else {
                mtuContinuation?.resume(negotiatedMtu) // proceed with default
            }
            mtuContinuation = null
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                descWriteContinuation?.resume(Unit)
            } else {
                descWriteContinuation?.resumeWithException(IllegalStateException("CCCD write failed: $status"))
            }
            descWriteContinuation = null
        }

        // API 33+ (Android 13+) delivers notification bytes via this 3-arg
        // callback; the deprecated 2-arg below sees a null characteristic.value
        // on those versions, so inbound dies if only the 2-arg is overridden
        // (confirmed on a Galaxy A42 / API 33). Keep both: 3-arg fires on 33+,
        // 2-arg on older.
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            parser.feed(value)
        }

        @Deprecated("Pre-API-33 callback, kept for compatibility with minSdk 26.")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val data = characteristic.value ?: return
            parser.feed(data)
        }
    }

    override suspend fun connect() {
        if (_state.value == TransportState.Connected) return
        _state.value = TransportState.Connecting
        try {
            // Backstop: a stack that never reports the connection at all
            // must not leave the caller waiting forever.
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connectAndDiscover() }
                ?: throw IllegalStateException("BLE connection timed out after ${CONNECT_TIMEOUT_MS / 1000} s")
            requestMtu(247)
            findNusCharacteristics()
            enableRxNotifications()
            parser.reset()
            _state.value = TransportState.Connected
        } catch (t: Throwable) {
            _state.value = TransportState.Error
            disconnectInternal()
            throw t
        }
    }

    private suspend fun connectAndDiscover() {
        // GATT auto-disconnect/reconnect is the caller's responsibility; we use auto=false.
        // TRANSPORT_LE, never the AUTO default: with a dual-mode device that
        // is also bonded over Classic (a Pi RNode, for one), AUTO can run
        // GATT over BR/EDR. Discovery still works there, but MTU exchange
        // is LE-only, so the connect then stalled in requestMtu.
        val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        gatt = g

        // Wait for ServicesDiscovered (which we trigger from STATE_CONNECTED).
        // The connect callback may chain into the services callback before we
        // suspend, so we suspend on services rather than the raw connection.
        suspendCancellableCoroutine<Unit> { cont ->
            servicesContinuation = cont
            cont.invokeOnCancellation { disconnectInternal() }
        }
    }

    /** Ask for [target] and wait up to [MTU_TIMEOUT_MS] for the answer.
     *  A stack that accepts the request but never calls onMtuChanged (GATT
     *  over Classic, or a peer that ignores the exchange) must not stall
     *  the connect: carry on at the MTU we already have (23 by default).
     *  A late answer still updates [negotiatedMtu] for later writes. */
    private suspend fun requestMtu(target: Int): Int =
        withTimeoutOrNull(MTU_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                mtuContinuation = cont
                cont.invokeOnCancellation { mtuContinuation = null }
                val ok = gatt?.requestMtu(target) ?: false
                if (!ok) {
                    mtuContinuation = null
                    cont.resume(negotiatedMtu)
                }
            }
        } ?: negotiatedMtu

    private fun findNusCharacteristics() {
        val service = gatt?.getService(NUS_SERVICE_UUID)
            ?: throw IllegalStateException("NUS service ${NUS_SERVICE_UUID} not found on device")
        txChar = service.getCharacteristic(NUS_TX_UUID)
            ?: throw IllegalStateException("NUS TX characteristic not found")
        rxChar = service.getCharacteristic(NUS_RX_UUID)
            ?: throw IllegalStateException("NUS RX characteristic not found")
    }

    private suspend fun enableRxNotifications() {
        val rx = rxChar ?: error("RX char missing")
        val g = gatt ?: error("GATT missing")
        if (!g.setCharacteristicNotification(rx, true)) {
            throw IllegalStateException("setCharacteristicNotification(true) returned false")
        }
        val cccd = rx.getDescriptor(CCCD_UUID)
            ?: throw IllegalStateException("RX has no CCCD")
        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        suspendCancellableCoroutine<Unit> { cont ->
            descWriteContinuation = cont
            if (!g.writeDescriptor(cccd)) {
                descWriteContinuation = null
                cont.resumeWithException(IllegalStateException("writeDescriptor returned false"))
            }
        }
    }

    override suspend fun disconnect() {
        disconnectInternal()
    }

    private fun disconnectInternal() {
        try { gatt?.disconnect() } catch (_: Throwable) {}
        try { gatt?.close() } catch (_: Throwable) {}
        gatt = null
        txChar = null
        rxChar = null
        _state.value = TransportState.Disconnected
    }

    override suspend fun send(packet: ByteArray) {
        sendKissCommand(CMD_DATA, packet)
    }

    /** Send any KISS command (radio config, blink, etc.) to the attached
     *  RNode. Caller specifies the command byte; payload encoding is
     *  command-specific (uint32 BE for frequency/bandwidth, single byte
     *  for SF/CR/TX/state, raw packet bytes for CMD_DATA). */
    suspend fun sendKissCommand(cmd: Int, payload: ByteArray) {
        val frame = buildKissFrame(cmd, payload)
        val tx = txChar ?: error("BleTransport not connected")
        val g  = gatt   ?: error("BleTransport not connected")
        // ATT MTU - 3 bytes of overhead = max useful payload per write
        val chunkSize = (negotiatedMtu - 3).coerceAtLeast(20)

        writeLock.withLock {
            var offset = 0
            while (offset < frame.size) {
                val end = minOf(frame.size, offset + chunkSize)
                val chunk = frame.copyOfRange(offset, end)
                tx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                tx.value = chunk
                // Android's BLE stack has a small internal queue for
                // no-response writes; consecutive writes during radio
                // config can return false if the queue is briefly busy.
                // Retry with a short backoff before giving up — much
                // more reliable than failing the whole config sequence
                // on a transient busy.
                var attempts = 0
                while (!g.writeCharacteristic(tx)) {
                    attempts++
                    if (attempts >= 5) {
                        throw IllegalStateException(
                            "writeCharacteristic returned false after $attempts attempts " +
                                "(cmd=0x${cmd.toString(16)} offset=$offset chunkSize=${chunk.size})"
                        )
                    }
                    kotlinx.coroutines.delay(50)
                }
                offset = end
            }
        }
    }

    /**
     * Push the LoRa radio config to the RNode and turn the radio on.
     *
     * Mirrors RNS `RNodeInterface.initRadio()` — the exact sequence
     * Sideband uses (issue #18): detect → freq → bw → txpower → sf → cr
     * → radio_state(on), followed by a settle before the link is used.
     * Two deliberate alignments with upstream vs. our older sequence:
     *
     *  - We send CMD_DETECT first. RNS gates radio config on a DETECT_RESP;
     *    we send it best-effort (no hard gate) so a slow/older firmware
     *    that works today can't regress into a failed connect. The reply
     *    is a non-DATA frame the KissParser already ignores.
     *  - TX power is set before SF/CR (RNS order), and we pause ~2s after
     *    radio_state on — RNS does `if use_ble: sleep(2)` after initRadio
     *    to let the SX1262 leave the config transient and settle into RX
     *    before any traffic. Attaching + announcing immediately (our old
     *    behavior) races that transition on some firmware/hardware.
     *
     * Each command is fire-and-forget with a small inter-command pause so
     * the firmware can apply each setting before the next one lands.
     */
    suspend fun applyRadioConfig(config: RadioConfig) {
        val cmds = io.github.thatsfguy.reticulum.transport.rnodeRadioInitCommands(config)
        cmds.forEachIndexed { i, (cmd, payload) ->
            sendKissCommand(cmd, payload)
            if (i < cmds.lastIndex) {
                kotlinx.coroutines.delay(io.github.thatsfguy.reticulum.transport.RNODE_INIT_INTERCMD_DELAY_MS)
            }
        }
        // Settle before the engine attaches and starts sending — see above.
        kotlinx.coroutines.delay(io.github.thatsfguy.reticulum.transport.RNODE_INIT_SETTLE_MS)
    }

    companion object {
        /** How long [requestMtu] waits for onMtuChanged before going on
         *  at the current MTU. An LE peer answers in well under a second. */
        const val MTU_TIMEOUT_MS = 5_000L
        /** Longest wait for connect + service discovery. Android's own LE
         *  direct-connect attempt gives up at about 30 s. */
        const val CONNECT_TIMEOUT_MS = 35_000L
        val NUS_SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val NUS_TX_UUID:      UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val NUS_RX_UUID:      UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD_UUID:        UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** Resolve a BLE [BluetoothDevice] by MAC address. Caller holds BLUETOOTH_CONNECT. */
        @SuppressLint("MissingPermission")
        fun deviceByAddress(context: Context, address: String): BluetoothDevice {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            return mgr.adapter.getRemoteDevice(address)
        }
    }
}
