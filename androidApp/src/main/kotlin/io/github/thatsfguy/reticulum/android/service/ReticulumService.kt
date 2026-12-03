package io.github.thatsfguy.reticulum.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import io.github.thatsfguy.reticulum.android.BuildConfig
import androidx.core.app.NotificationCompat
import io.github.thatsfguy.reticulum.android.MainActivity
import io.github.thatsfguy.reticulum.android.R
import io.github.thatsfguy.reticulum.android.platform.BlePermissions
import io.github.thatsfguy.reticulum.android.platform.BtReconnectSignals
import io.github.thatsfguy.reticulum.android.storage.Preferences
import io.github.thatsfguy.reticulum.android.storage.ReticulumDatabase
import io.github.thatsfguy.reticulum.android.storage.Repositories
import io.github.thatsfguy.reticulum.android.storage.rrcRoomKey
import io.github.thatsfguy.reticulum.engine.IdentityCard
import io.github.thatsfguy.reticulum.engine.ReticulumEngine
import io.github.thatsfguy.reticulum.engine.RrcEvent
import io.github.thatsfguy.reticulum.platform.AgnosticLoraBleTransport
import io.github.thatsfguy.reticulum.platform.AndroidCryptoProvider
import io.github.thatsfguy.reticulum.platform.BleTransport
import io.github.thatsfguy.reticulum.platform.BtClassicTransport
import io.github.thatsfguy.reticulum.platform.UsbSerialTransport
import io.github.thatsfguy.reticulum.store.StoredDestination
import io.github.thatsfguy.reticulum.store.StoredRrcRoom
import io.github.thatsfguy.reticulum.transport.ConnectionMemory
import io.github.thatsfguy.reticulum.transport.TcpFraming
import io.github.thatsfguy.reticulum.transport.TcpInterface
import io.github.thatsfguy.reticulum.transport.Transport
import io.github.thatsfguy.reticulum.transport.hexToBytes
import io.github.thatsfguy.reticulum.transport.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers

/**
 * Long-running foreground service that owns the [ReticulumEngine] and the
 * active [Transport]. The Activity binds to this for state observation; the
 * service keeps running across configuration changes and Activity destroy.
 *
 * Started with one of four actions in the Intent:
 *   - [ACTION_CONNECT_BLE] + [EXTRA_BLE_ADDRESS]
 *   - [ACTION_CONNECT_BTCLASSIC] + [EXTRA_BT_CLASSIC_ADDRESS] + [EXTRA_BT_CLASSIC_NAME]
 *   - [ACTION_CONNECT_TCP] + [EXTRA_TCP_HOST] + [EXTRA_TCP_PORT]
 *   - [ACTION_CONNECT_KISS_TCP] + [EXTRA_TCP_HOST] + [EXTRA_TCP_PORT]
 *   - [ACTION_DISCONNECT]
 *
 * Sends two kinds of notifications:
 *   - "reticulum_service_quiet" channel (low priority, no badge): persistent foreground note
 *   - "reticulum_messages" channel (high priority): incoming message alerts
 */
class ReticulumService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var engine: ReticulumEngine
    private lateinit var repositories: Repositories
    private lateinit var preferences: Preferences

    /** Active transports, keyed by kind. Each entry is owned by a
     *  matching supervisor coroutine in [connectJobs] that runs the
     *  exponential-backoff reconnect loop. Modifying these is only safe
     *  from the service's main scope. */
    private val currentTransports: MutableMap<ReticulumEngine.TransportKind, Transport> = mutableMapOf()
    private val connectJobs: MutableMap<ReticulumEngine.TransportKind, Job> = mutableMapOf()
    private var eventCollectorJob: Job? = null
    private var notificationUpdateJob: Job? = null

    /** Kinds that have a live supervisor coroutine but haven't yet
     *  successfully attached a transport to [engine]. While the
     *  supervisor is in its first connect attempt or in the post-failure
     *  backoff, [engine.connections] does not contain this kind — but
     *  the user still needs a way to abort. UI watches this alongside
     *  [engine.connections] so a "Cancel" button is reachable for a
     *  Connecting-but-unreachable RNode. */
    private val _pendingKindsState = MutableStateFlow<Set<ReticulumEngine.TransportKind>>(emptySet())
    val pendingKinds: StateFlow<Set<ReticulumEngine.TransportKind>> = _pendingKindsState.asStateFlow()

    /** Handles USB-serial RNode permission grants + device-detach (issue
     *  #41). Registered NOT_EXPORTED in [onCreate], unregistered in
     *  [onDestroy]. */
    private val usbReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val deviceName = intent.getStringExtra(EXTRA_USB_DEVICE_NAME)
                    if (granted && !deviceName.isNullOrEmpty()) {
                        engine.logExternal("USB: permission granted, connecting")
                        startUsb(deviceName)
                    } else {
                        engine.logExternal("USB: permission denied")
                        unmarkPending(ReticulumEngine.TransportKind.Usb)
                        refreshNotification()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (currentTransports.containsKey(ReticulumEngine.TransportKind.Usb)) {
                        engine.logExternal("USB: device detached")
                        disconnectKind(ReticulumEngine.TransportKind.Usb)
                        if (currentTransports.isEmpty()) stopSelf()
                    }
                }
            }
        }
    }

    /** The agnostic-LoRa node the app is currently attached to (32-hex),
     *  learned from the register-ack/heartbeat after connect; null when not
     *  attached. Display-only (Settings) — routing is via the directory. */
    private val _agnosticLoraNodeId = MutableStateFlow<String?>(null)
    val agnosticLoraNodeId: StateFlow<String?> = _agnosticLoraNodeId.asStateFlow()

    val connection: StateFlow<ReticulumEngine.ConnectionState> get() = engine.connection
    val connections: StateFlow<List<ReticulumEngine.ConnectionState>> get() = engine.connections
    val events: Flow<ReticulumEngine.EngineEvent> get() = engine.events
    val repos: Repositories get() = repositories
    val prefs: Preferences get() = preferences

    /** Per-endpoint IFAC keys for TCP (SPEC §2.1). */
    lateinit var ifacStore: io.github.thatsfguy.reticulum.android.storage.IfacStore
        private set

    /** Off-row attachment store (docs/ATTACHMENT-STORE.md). Owned by
     *  the service, shared with [engine]; the UI reads it to load an
     *  image / file payload from its on-row token. */
    private lateinit var attachmentStoreField: io.github.thatsfguy.reticulum.store.AttachmentStore
    val attachmentStore: io.github.thatsfguy.reticulum.store.AttachmentStore get() = attachmentStoreField

    /** Outstanding message-notification IDs keyed by contact hash, so
     *  opening a conversation can dismiss everything piled up for that
     *  contact in one go. Android's auto-grouping is OEM-dependent: on
     *  some devices a single swipe clears every notification from this
     *  app; on others the user has to swipe each one individually. We
     *  bypass that by tracking IDs and cancelling them ourselves when
     *  the conversation is opened or deleted. Access only under the
     *  object's own monitor — read from the event-collector coroutine,
     *  written from binder calls on the main thread. */
    private val messageNotificationIds: MutableMap<String, MutableSet<Int>> = mutableMapOf()

    /** The RRC room the user is looking at right now (`hub to room`),
     *  or null. Set by the ViewModel as the Rooms screen navigates, and
     *  read on the event-collector coroutine — a message in the room on
     *  screen must not also ring in the shade. */
    @Volatile
    private var openRrcRoom: Pair<String, String>? = null

    /** Posted RRC notification id per `hubHash/room`, so a second
     *  message in the same room replaces the first instead of stacking,
     *  and opening the room can clear it. Same monitor discipline as
     *  [messageNotificationIds]. */
    private val rrcNotificationIds: MutableMap<String, Int> = mutableMapOf()

    inner class LocalBinder : Binder() { val service: ReticulumService = this@ReticulumService }
    private val binder = LocalBinder()
    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
        repositories = Repositories.create(applicationContext)
        preferences = Preferences(applicationContext)
        ifacStore = io.github.thatsfguy.reticulum.android.storage.IfacStore(applicationContext, AndroidCryptoProvider())
        attachmentStoreField = io.github.thatsfguy.reticulum.store.AttachmentStore(
            java.io.File(applicationContext.filesDir, "attachments").absolutePath,
        )
        engine = ReticulumEngine(
            crypto = AndroidCryptoProvider(),
            identityRepo = repositories.identity,
            destinationRepo = repositories.destinations,
            messageRepo = repositories.messages,
            scope = scope,
            nowMs = { System.currentTimeMillis() },
            displayNameProvider = { preferences.getDisplayName() },
            dropUnverifiedProvider = { preferences.dropUnverified.value },
            stampCostProvider = { preferences.stampCost.value },
            enforceStampsProvider = { preferences.enforceStamps.value },
            nomadPageCache = repositories.nomadPageCache,
            announceStampStore = preferences.announceStampStore,
            radioConfigProvider = { preferences.radioConfig.value },
            // RRC storage is always wired; the experimental Rooms UI
            // and openRrcSession stay unreachable behind the
            // experimentalRrc preference until the feature ships.
            rrcRepo = repositories.rrc,
            attachmentStore = attachmentStoreField,
        )

        // Eagerly trim a bloated destinations table before the UI's
        // Flow observer subscribes. Pre-1.1.26 installs accumulated
        // rows without bound; combined with the BLOB columns
        // (publicKey, nextHop, appDataHex) a >1000-row table overflows
        // the 2 MB Android CursorWindow default and the
        // observeDestinations Flow crashes with IllegalStateException
        // at the first read. The cap is 2500 as of 2026-08-30 — the list
        // query stopped selecting appDataHex and telemetry is bounded at
        // ingest, so the row is small enough to hold more announces in
        // the same window — but the eager trim still matters, because an
        // install that grew past the cap on an older build is exactly
        // the table that would crash. Eviction is idempotent (no-op when under
        // the cap), so the cost on a small table is negligible. Audit
        // reference: 2026-05-13 MED-2 follow-up.
        scope.launch { engine.evictDestinationsOnStartup() }

        // Orphan-GC the attachment store: delete any image / file
        // payload no message row still references — backstops a crash
        // between a conversation-delete and its file cleanup.
        // docs/ATTACHMENT-STORE.md §3.7.
        scope.launch { engine.sweepAttachmentsOnStartup() }

        // Surface incoming message events as notifications, and — in DEBUG
        // builds only — mirror the engine's diagnostic stream to logcat so
        // `adb logcat -s ReticulumEngine` shows what the in-app Diagnostics
        // view shows.
        //
        // SECURITY (audit 2026-07-28 M7): this mirror is gated behind
        // BuildConfig.DEBUG. The engine's EngineEvent.Log stream and the
        // per-event lines below carry privacy-sensitive metadata — sender
        // dest hashes, contact/node hashes AND display names, TCP host:port
        // on reconnect, BLE/BT-Classic MAC addresses, LoRa RF params, own
        // dest hash + announce timing. Release builds have isMinifyEnabled =
        // false (no R8 log stripping), so before this gate every line shipped
        // to the logcat ring buffer, readable via adb, a preinstalled OEM app
        // holding READ_LOGS, or a shared bugreport/ANR zip — leaking the
        // user's social graph and transport-node relationships. The in-app
        // Diagnostics view is unaffected: it reads engine.events (the flow),
        // not logcat, so on-device debugging still works in release.
        eventCollectorJob = scope.launch {
            engine.events.collect { event ->
                // The ONLY user-facing side effect (the notification) must
                // fire in every build; only the logcat mirror is gated.
                if (event is ReticulumEngine.EngineEvent.MessageReceived) {
                    showIncomingMessageNotification(event)
                }
                if (event is ReticulumEngine.EngineEvent.RrcActivity) {
                    runCatching { showRrcNotification(event) }
                }
                if (!BuildConfig.DEBUG) return@collect
                when (event) {
                    is ReticulumEngine.EngineEvent.Log ->
                        Log.i(LOGCAT_TAG, event.line)
                    is ReticulumEngine.EngineEvent.MessageReceived ->
                        Log.i(LOGCAT_TAG, "msg from ${event.contactHash} verified=${event.verified}")
                    is ReticulumEngine.EngineEvent.MessagableSeen ->
                        Log.v(LOGCAT_TAG, "lxmf ${event.hash} [${event.appName ?: "?"}] ${event.displayName}")
                    is ReticulumEngine.EngineEvent.NodeSeen ->
                        Log.v(LOGCAT_TAG, "node ${event.hash} [${event.appName ?: "?"}] ${event.displayName}")
                    is ReticulumEngine.EngineEvent.RrcActivity ->
                        Log.v(LOGCAT_TAG, "rrc ${event.hubDestHash} ${event.event::class.simpleName}")
                    is ReticulumEngine.EngineEvent.ResourceProgress -> Unit
                    is ReticulumEngine.EngineEvent.InboundResourceProgress -> Unit
                }
            }
        }

        // Mirror engine.connections into the foreground notification.
        // Fires when any kind transitions Connected/Disconnected so the
        // user sees "BLE + TCP" appear/disappear without us having to
        // call updateServiceNotification at every supervisor branch.
        // The supervisors still call refreshNotification(prefix=...) for
        // transient "reconnecting" text; this collector keeps the steady
        // state honest.
        notificationUpdateJob = scope.launch {
            engine.connections.collect { refreshNotification() }
        }

        // USB-serial RNode support (issue #41, EXPERIMENTAL). One receiver
        // handles the per-device permission-grant result AND device-detach
        // (the bulk read can't tell idle from unplug). NOT_EXPORTED — the
        // permission broadcast comes from our own PendingIntent, and detach
        // is a system broadcast (exempt from the export restriction).
        val usbFilter = android.content.IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        androidx.core.content.ContextCompat.registerReceiver(
            this, usbReceiver, usbFilter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }


    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // FGS type must match our permission posture (issue #35): a
        // `connectedDevice` foreground service on Android 14+ requires a
        // granted Bluetooth runtime permission. A TCP-only user who denied
        // BLE doesn't have it, so starting connectedDevice for a TCP connect
        // threw SecurityException → "Unable to start service" crash. Pick
        // the type from the action; ServiceCompat handles the <API-29
        // fallback (type ignored there).
        androidx.core.app.ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID_SERVICE,
            buildServiceNotification("Reticulum — listening for messages"),
            foregroundServiceTypeFor(intent?.action),
        )
        when (intent?.action) {
            ACTION_CONNECT_BLE -> {
                val address = intent.getStringExtra(EXTRA_BLE_ADDRESS)
                val name    = intent.getStringExtra(EXTRA_BLE_NAME)
                if (address.isNullOrEmpty()) stopSelf() else startBle(address, name)
            }
            ACTION_CONNECT_BTCLASSIC -> {
                val address = intent.getStringExtra(EXTRA_BT_CLASSIC_ADDRESS)
                val name    = intent.getStringExtra(EXTRA_BT_CLASSIC_NAME)
                if (address.isNullOrEmpty()) stopSelf() else startBtClassic(address, name)
            }
            ACTION_CONNECT_TCP -> {
                val host = intent.getStringExtra(EXTRA_TCP_HOST)
                val port = intent.getIntExtra(EXTRA_TCP_PORT, 0)
                if (host.isNullOrEmpty() || port <= 0) stopSelf() else startTcp(host, port)
            }
            ACTION_CONNECT_KISS_TCP -> {
                val host = intent.getStringExtra(EXTRA_TCP_HOST)
                val port = intent.getIntExtra(EXTRA_TCP_PORT, 0)
                if (host.isNullOrEmpty() || port <= 0) stopSelf() else startKissTcp(host, port)
            }
            ACTION_CONNECT_AGNOSTIC_LORA -> {
                val address = intent.getStringExtra(EXTRA_AGNOSTIC_LORA_ADDRESS)
                val name    = intent.getStringExtra(EXTRA_AGNOSTIC_LORA_NAME)
                // Optional fallback pin — identity addressing via the mesh
                // directory is the normal mode, so a missing uplink is fine.
                val uplink  = intent.getStringExtra(EXTRA_AGNOSTIC_LORA_UPLINK)
                if (address.isNullOrEmpty()) stopSelf()
                else startAgnosticLora(address, name, uplink)
            }
            ACTION_CONNECT_USB -> {
                val deviceName = intent.getStringExtra(EXTRA_USB_DEVICE_NAME)
                if (deviceName.isNullOrEmpty()) stopSelf() else startUsb(deviceName)
            }
            ACTION_DISCONNECT -> {
                disconnectAll()
                stopSelf()
            }
            ACTION_DISCONNECT_KIND -> {
                val kindName = intent.getStringExtra(EXTRA_DISCONNECT_KIND)
                val kind = kindName?.let {
                    runCatching { ReticulumEngine.TransportKind.valueOf(it) }.getOrNull()
                }
                if (kind != null) {
                    disconnectKind(kind)
                    // Don't stopSelf — other transports may still be live.
                    if (currentTransports.isEmpty()) stopSelf()
                }
            }
            ACTION_RESTORE -> restoreLastConnection()
        }
        return START_STICKY
    }

    /** Choose the foreground-service type so we never start a
     *  `connectedDevice` FGS without a Bluetooth permission (issue #35).
     *  connectedDevice only for device-transport connects when we actually
     *  hold a BLE permission; TCP / disconnect / unknown → dataSync, which
     *  needs no runtime permission. (`FOREGROUND_SERVICE_TYPE_*` are
     *  compile-time int constants, so referencing them is safe on minSdk
     *  26 — the value is inlined and ServiceCompat ignores it pre-API-29.) */
    private fun foregroundServiceTypeFor(action: String?): Int {
        val preferConnectedDevice = when (action) {
            ACTION_CONNECT_BLE,
            ACTION_CONNECT_BTCLASSIC,
            ACTION_CONNECT_AGNOSTIC_LORA,
            ACTION_RESTORE -> true
            else -> false
        }
        return if (preferConnectedDevice && BlePermissions.allGranted(this)) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
    }

    private fun startBle(address: String, name: String? = null) {
        val kind = ReticulumEngine.TransportKind.Ble
        if (!transportEnabled(kind)) {
            engine.logExternal("BLE: transport disabled in Settings — not connecting")
            return
        }
        if (!BlePermissions.allGranted(this)) {
            updateServiceNotification("Reticulum — BLE permissions missing")
            return
        }
        cancelConnect(kind)
        markPending(kind)
        // Persist the MAC eagerly so it survives a restart even if the
        // first connect attempt fails — same rationale as TCP / BT
        // Classic below. The name (when the picker supplies it) is a
        // display hint for the "Last:" row; the reconnect keys on the MAC.
        preferences.setLastBle(address, name)
        connectJobs[kind] = scope.launch {
            // Simple exponential backoff supervisor: keeps re-connecting on failure.
            var delayMs = 1_000L
            while (true) {
                // Declared outside the try so the catch block can close
                // the underlying transport even when cancellation arrives
                // between connect() and the currentTransports assignment
                // — without this the OS socket / GATT leaks until GC
                // finalizes the wrapper.
                var transport: BleTransport? = null
                try {
                    engine.logExternal("BLE: connecting to $address")
                    val device = BleTransport.deviceByAddress(this@ReticulumService, address)
                    transport = BleTransport(this@ReticulumService, device, scope)
                    transport.connect()
                    engine.logExternal("BLE: connected, GATT ready")

                    // Push the saved radio config (frequency, bandwidth, SF,
                    // CR, TX power) and turn the radio on. Without this the
                    // RNode sits idle and announces won't even hit the air.
                    val cfg = preferences.radioConfig.value
                    runCatching { transport.applyRadioConfig(cfg) }
                        .onSuccess {
                            engine.logExternal("RNode: radio on at ${cfg.frequencyHz / 1_000_000.0} MHz, BW ${cfg.bandwidthHz / 1000.0} kHz, SF ${cfg.spreadingFactor}, CR ${cfg.codingRate}, ${cfg.txPowerDbm} dBm")
                        }
                        .onFailure {
                            engine.logExternal("RNode: radio config failed: ${it.message}")
                        }

                    currentTransports[kind] = transport
                    engine.attach(transport, kind)
                    engine.ensureIdentity()
                    // Reached Connected — remember BLE as the
                    // auto-reconnect target for the next cold start.
                    preferences.addLastTransportKind(ConnectionMemory.KIND_BLE)
                    refreshNotification()
                    delayMs = 1_000L
                    // Wait for transport to disconnect, then loop.
                    transport.state.collect { st ->
                        if (st == io.github.thatsfguy.reticulum.transport.TransportState.Disconnected ||
                            st == io.github.thatsfguy.reticulum.transport.TransportState.Error) {
                            throw IllegalStateException("BLE transport ended: $st")
                        }
                    }
                } catch (t: Throwable) {
                    engine.logExternal("transport error (BLE): ${t::class.simpleName}: ${t.message}")
                    // Identity guard: only detach/remove if the
                    // registered transport is still THIS supervisor's
                    // — without this, a cancelled supervisor whose
                    // cleanup runs after a fresh supervisor has
                    // already taken over would yank the new transport
                    // out of the engine.
                    if (currentTransports[kind] === transport) {
                        engine.detach(kind)
                        currentTransports.remove(kind)
                    }
                    runCatching { transport?.disconnect() }
                    // Event-driven reconnect: park until the RNode is seen
                    // advertising again (fast path) or the widened fallback
                    // timer elapses — whichever first. The OS signal lets us
                    // cap the timer high without polling the radio.
                    refreshNotification(prefix = "Reticulum — BLE reconnecting (waiting for RNode)")
                    val bleWoke = BtReconnectSignals.awaitBleAdvertisement(
                        this@ReticulumService, address, timeoutMs = delayMs,
                    )
                    engine.logExternal(
                        if (bleWoke) "BLE: saw advertisement, reconnecting"
                        else "BLE: backoff elapsed, retrying",
                    )
                    delayMs = (delayMs * 2).coerceAtMost(RECONNECT_WIDE_CAP_MS)
                }
            }
        }
    }

    private fun startAgnosticLora(address: String, name: String?, uplink: String?) {
        val kind = ReticulumEngine.TransportKind.AgnosticLora
        if (!transportEnabled(kind)) {
            engine.logExternal("AgnLoRa: transport disabled in Settings — not connecting")
            return
        }
        if (!BlePermissions.allGranted(this)) {
            updateServiceNotification("Reticulum — BLE permissions missing")
            return
        }
        cancelConnect(kind)
        markPending(kind)
        _agnosticLoraNodeId.value = null // cleared until the new session learns it
        // Persist eagerly so the node survives a restart even if the first
        // connect fails — same as the other supervisors. Reconnect keys on
        // the MAC; the name is a "Last:" display hint, the uplink an
        // optional fallback pin.
        preferences.setLastAgnosticLora(address, name, uplink)
        connectJobs[kind] = scope.launch {
            // Same exponential-backoff + event-driven reconnect as the RNode
            // BLE supervisor. No radio-config push — the agnostic-LoRa node
            // drives its own SX1262; we just attach to its tunnel.
            var delayMs = 1_000L
            // Our directory id: the 16-byte lxmf.delivery destination hash.
            // Identity addressing (`register`/`resolve`/`dirdump`) replaces
            // the static uplink pin — see AgnosticLoraRouter.
            val selfDestHex = engine.ourDestHash().toHex()
            while (true) {
                // Declared outside the try so cleanup hits the local
                // reference even if cancellation lands before the
                // currentTransports assignment (see the BLE supervisor note).
                var transport: AgnosticLoraBleTransport? = null
                try {
                    engine.logExternal(
                        "AgnLoRa: connecting to $address " +
                            (if (uplink.isNullOrBlank()) "(directory addressing)" else "(fallback uplink $uplink)"),
                    )
                    val device = AgnosticLoraBleTransport.deviceByAddress(this@ReticulumService, address)
                    transport = AgnosticLoraBleTransport(
                        context = this@ReticulumService,
                        device = device,
                        scope = scope,
                        selfDestHashHex = selfDestHex,
                        uplinkNodeId = uplink,
                        crypto = AndroidCryptoProvider(),
                        logger = { line -> engine.logExternal(line) },
                        onAttachedNode = { node -> _agnosticLoraNodeId.value = node },
                    )
                    transport.connect()

                    currentTransports[kind] = transport
                    engine.attach(transport, kind)
                    engine.ensureIdentity()
                    preferences.addLastTransportKind(ConnectionMemory.KIND_AGNOSTIC_LORA)
                    refreshNotification()
                    delayMs = 1_000L
                    transport.state.collect { st ->
                        if (st == io.github.thatsfguy.reticulum.transport.TransportState.Disconnected ||
                            st == io.github.thatsfguy.reticulum.transport.TransportState.Error) {
                            throw IllegalStateException("AgnLoRa transport ended: $st")
                        }
                    }
                } catch (t: Throwable) {
                    engine.logExternal("transport error (AgnLoRa): ${t::class.simpleName}: ${t.message}")
                    if (currentTransports[kind] === transport) {
                        engine.detach(kind)
                        currentTransports.remove(kind)
                    }
                    runCatching { transport?.disconnect() }
                    // A bad node id / dest hash is a config error, not a
                    // transient — don't spin reconnecting against it.
                    if (t is IllegalArgumentException) {
                        engine.logExternal("AgnLoRa: ${t.message} — stopping (check the fallback node id in Settings)")
                        if (currentTransports[kind] === transport) currentTransports.remove(kind)
                        unmarkPending(kind)
                        refreshNotification()
                        return@launch
                    }
                    refreshNotification(prefix = "Reticulum — AgnLoRa reconnecting (waiting for node)")
                    val bleWoke = BtReconnectSignals.awaitBleAdvertisement(
                        this@ReticulumService, address, timeoutMs = delayMs,
                    )
                    engine.logExternal(
                        if (bleWoke) "AgnLoRa: saw advertisement, reconnecting"
                        else "AgnLoRa: backoff elapsed, retrying",
                    )
                    delayMs = (delayMs * 2).coerceAtMost(RECONNECT_WIDE_CAP_MS)
                }
            }
        }
    }

    private fun startBtClassic(address: String, name: String?) {
        // BLUETOOTH_CONNECT is the same runtime gate BLE uses; reuse the
        // same permissions helper rather than splitting concerns. The
        // legacy BLUETOOTH permission for pre-Android-12 is normal-protection,
        // granted at install, so it doesn't appear in the runtime list.
        if (!BlePermissions.allGranted(this)) {
            updateServiceNotification("Reticulum — Bluetooth permissions missing")
            return
        }
        val kind = ReticulumEngine.TransportKind.BtClassic
        if (!transportEnabled(kind)) {
            engine.logExternal("BT Classic: transport disabled in Settings — not connecting")
            return
        }
        cancelConnect(kind)
        markPending(kind)
        preferences.setLastBtClassic(address, name)
        connectJobs[kind] = scope.launch {
            // Same exponential-backoff supervisor as BLE: keeps reconnecting
            // on failure. Pairing must already be done in system Settings —
            // we don't trigger it from here.
            var delayMs = 1_000L
            while (true) {
                // See the matching BLE comment — transport is declared
                // outside the try so cleanup hits the local reference
                // even before currentTransports gets assigned.
                var transport: BtClassicTransport? = null
                try {
                    engine.logExternal("BT Classic: connecting to $address")
                    val device = BtClassicTransport.deviceByAddress(this@ReticulumService, address)
                    transport = BtClassicTransport(this@ReticulumService, device, scope)
                    transport.connect()
                    engine.logExternal("BT Classic: RFCOMM ready")

                    // Push saved radio config and turn the radio on, just like BLE.
                    val cfg = preferences.radioConfig.value
                    runCatching { transport.applyRadioConfig(cfg) }
                        .onSuccess {
                            engine.logExternal("RNode: radio on at ${cfg.frequencyHz / 1_000_000.0} MHz, BW ${cfg.bandwidthHz / 1000.0} kHz, SF ${cfg.spreadingFactor}, CR ${cfg.codingRate}, ${cfg.txPowerDbm} dBm")
                        }
                        .onFailure {
                            engine.logExternal("RNode: radio config failed: ${it.message}")
                        }

                    currentTransports[kind] = transport
                    engine.attach(transport, kind)
                    engine.ensureIdentity()
                    // Reached Connected — remember BT Classic as the
                    // auto-reconnect target for the next cold start.
                    preferences.addLastTransportKind(ConnectionMemory.KIND_BT_CLASSIC)
                    refreshNotification()
                    delayMs = 1_000L
                    transport.state.collect { st ->
                        if (st == io.github.thatsfguy.reticulum.transport.TransportState.Disconnected ||
                            st == io.github.thatsfguy.reticulum.transport.TransportState.Error) {
                            throw IllegalStateException("BT Classic transport ended: $st")
                        }
                    }
                } catch (t: Throwable) {
                    engine.logExternal("transport error (BTClassic): ${t::class.simpleName}: ${t.message}")
                    if (currentTransports[kind] === transport) {
                        engine.detach(kind)
                        currentTransports.remove(kind)
                    }
                    runCatching { transport?.disconnect() }
                    // Event-driven reconnect: park until an ACL/bond
                    // broadcast says the device is back, or the widened
                    // fallback timer elapses.
                    refreshNotification(prefix = "Reticulum — BT Classic reconnecting (waiting for RNode)")
                    val btWoke = BtReconnectSignals.awaitBtClassicAvailable(
                        this@ReticulumService, address, timeoutMs = delayMs,
                    )
                    engine.logExternal(
                        if (btWoke) "BT Classic: device available, reconnecting"
                        else "BT Classic: backoff elapsed, retrying",
                    )
                    delayMs = (delayMs * 2).coerceAtMost(RECONNECT_WIDE_CAP_MS)
                }
            }
        }
    }


    private fun startTcp(host: String, port: Int) =
        startTcpSupervisor(ReticulumEngine.TransportKind.Tcp, TcpFraming.Hdlc, host, port)

    /** KISS TNC over TCP — e.g. the modem73 software modem on this phone
     *  (`127.0.0.1:8001`) driving a radio through an AIOC cable. Same
     *  socket + reconnect supervisor as rnsd TCP, KISS framing instead of
     *  HDLC, and no RNode radio-config commands (a generic TNC reads KISS
     *  commands 0x01–0x05 as TXDELAY/persistence/slottime/TXtail/duplex).
     *  EXPERIMENTAL — gated behind the `kissTcpEnabled` toggle, and not
     *  auto-restored on a cold start yet. */
    private fun startKissTcp(host: String, port: Int) =
        startTcpSupervisor(ReticulumEngine.TransportKind.KissTcp, TcpFraming.Kiss, host, port)

    private fun startTcpSupervisor(
        kind: ReticulumEngine.TransportKind,
        framing: TcpFraming,
        host: String,
        port: Int,
    ) {
        val label = transportKindLabel(kind)
        if (!transportEnabled(kind)) {
            engine.logExternal("$label: transport disabled in Settings — not connecting")
            return
        }
        cancelConnect(kind)
        markPending(kind)
        // Persist immediately so the host survives restart even if the
        // first connect attempt fails — otherwise the user has to retype
        // it every time they bounce the app.
        when (framing) {
            TcpFraming.Hdlc -> preferences.setLastTcp(host, port)
            TcpFraming.Kiss -> preferences.setKissTcp(host, port)
        }
        connectJobs[kind] = scope.launch {
            // Two distinct backoffs per upstream RNS guidance:
            //   readFailBackoff — stable connect, then read loop died
            //     (NAT idle, server close, parser issue). Floor 5s,
            //     shorter ceiling, behaves like upstream's 5s linear.
            //   connectFailBackoff — couldn't even establish the socket
            //     (DNS, refused, ECONNABORTED). Slower ramp, longer
            //     ceiling. Aggressive ramps look like SYN-flood probing
            //     to MichMesh's network and trigger the abort storm.
            var readFailBackoffMs = TcpRetryPolicy.READ_FAIL_FLOOR_MS
            var connectFailBackoffMs = TcpRetryPolicy.CONNECT_FAIL_FLOOR_MS
            var connectedAtMs = 0L

            while (true) {
                // Declared outside the try so cleanup hits the local
                // reference. Without this a cancellation that lands
                // between transport.connect() and the
                // currentTransports[kind] assignment leaks an
                // ESTABLISHED TCP socket — the supervisor relaunched a
                // new attempt, currentTransports[kind]?.disconnect()
                // saw null, and the OS kept the orphan socket open
                // until GC finalized the wrapper. We observed 2
                // simultaneous ESTABLISHED sockets to MichMesh while
                // Settings claimed "Disconnected" —
                // this is the cleanup path that prevents the leak.
                var transport: io.github.thatsfguy.reticulum.transport.Transport? = null
                try {
                    engine.logExternal("$label: connecting to $host:$port (TCP handshake — DNS + 3-way ACK can take 30s+ on a slow path)")
                    val tcp = TcpInterface(
                        host = host,
                        port = port,
                        scope = scope,
                        txLogger = { line -> engine.logExternal(line) },
                        framing = framing,
                    )
                    // SPEC §2.1 IFAC: when this endpoint has an access code,
                    // every frame is sealed/verified below the engine. Read
                    // per attempt so a code saved in Settings applies on the
                    // next reconnect. rnsd TCP only (not the KISS TNC path).
                    val ifac = if (framing == TcpFraming.Hdlc) ifacStore.keyFor(host, port) else null
                    transport = if (ifac == null) tcp else {
                        var violations = 0
                        io.github.thatsfguy.reticulum.transport.IfacTransport(tcp, ifac) { why ->
                            // A wrong code shows up as every inbound frame
                            // failing; log the first few, not thousands.
                            if (++violations <= 3) {
                                engine.logExternal("$label: dropped frame — $why (check the network name / passphrase)")
                            }
                        }
                    }
                    transport.connect()
                    engine.logExternal(
                        "$label: socket ready (keepalive on, NoDelay on)" +
                            if (ifac != null) ", IFAC on (${ifac.size * 8}-bit)" else "",
                    )
                    currentTransports[kind] = transport
                    engine.attach(transport, kind)
                    engine.ensureIdentity()
                    // Reached Connected — remember it as an
                    // auto-reconnect target for the next cold start
                    // (rnsd TCP only; KISS TNC isn't restored yet).
                    kind.memoryKind()?.let { preferences.addLastTransportKind(it) }
                    refreshNotification()
                    connectedAtMs = System.currentTimeMillis()

                    transport.state.collect { st ->
                        if (st == io.github.thatsfguy.reticulum.transport.TransportState.Disconnected ||
                            st == io.github.thatsfguy.reticulum.transport.TransportState.Error) {
                            throw IllegalStateException("$label transport ended: $st")
                        }
                    }
                } catch (t: Throwable) {
                    engine.logExternal("transport error ($label): ${t::class.simpleName}: ${t.message}")
                    if (currentTransports[kind] === transport) {
                        engine.detach(kind)
                        currentTransports.remove(kind)
                    }
                    runCatching { transport?.disconnect() }

                    // Classify on whether the attachment was ever USABLE, not
                    // on whether a socket was established: a node that has
                    // denied our address still completes the handshake and
                    // only then closes. See TcpRetryPolicy for what that
                    // mis-classification cost.
                    val survivedMs =
                        if (connectedAtMs != 0L) System.currentTimeMillis() - connectedAtMs else null
                    connectedAtMs = 0L

                    val plan = TcpRetryPolicy.decide(
                        survivedMs = survivedMs,
                        readFailBackoffMs = readFailBackoffMs,
                        connectFailBackoffMs = connectFailBackoffMs,
                    )
                    if (survivedMs != null && !plan.wasReadFailure) {
                        engine.logExternal(
                            "$label: $host:$port accepted then closed us after ${survivedMs}ms — " +
                                "treating as a refusal, backing off",
                        )
                    }
                    // ±25% jitter so multiple clients don't synchronize after
                    // a network blip and DDoS the rnsd on recovery.
                    val jitterMs = (plan.delayBaseMs * (0.75 + Math.random() * 0.5)).toLong()
                    refreshNotification(prefix = "Reticulum — $label reconnecting in ${jitterMs / 1000}s")
                    delay(jitterMs)

                    readFailBackoffMs = plan.nextReadFailBackoffMs
                    connectFailBackoffMs = plan.nextConnectFailBackoffMs
                }
            }
        }
    }

    /**
     * USB-serial RNode connect (issue #41, EXPERIMENTAL). Unlike the other
     * transports there's no reconnect supervisor and no auto-restore: a USB
     * device re-enumerates with a new name on replug and needs a fresh
     * permission grant + device pick, so a detach simply ends the job (the
     * [usbReceiver] fires on detach). If USB permission isn't granted yet we
     * request it and return; the grant broadcast re-enters here.
     */
    private fun startUsb(deviceName: String) {
        val kind = ReticulumEngine.TransportKind.Usb
        if (!transportEnabled(kind)) {
            engine.logExternal("USB: transport disabled in Settings — not connecting")
            return
        }
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val device: UsbDevice? = UsbSerialTransport.deviceByName(this, deviceName)
        if (device == null) {
            engine.logExternal("USB: device $deviceName not attached")
            unmarkPending(kind)
            return
        }
        if (!usbManager.hasPermission(device)) {
            engine.logExternal("USB: requesting permission for $deviceName")
            markPending(kind)
            val pi = PendingIntent.getBroadcast(
                this, 0,
                Intent(ACTION_USB_PERMISSION)
                    .putExtra(EXTRA_USB_DEVICE_NAME, deviceName)
                    .setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            usbManager.requestPermission(device, pi)
            return
        }
        cancelConnect(kind)
        markPending(kind)
        connectJobs[kind] = scope.launch {
            var transport: UsbSerialTransport? = null
            try {
                engine.logExternal("USB: connecting to $deviceName")
                transport = UsbSerialTransport(this@ReticulumService, device, scope)
                transport.connect()
                engine.logExternal("USB: serial ready")

                val cfg = preferences.radioConfig.value
                runCatching { transport.applyRadioConfig(cfg) }
                    .onSuccess {
                        engine.logExternal("RNode: radio on at ${cfg.frequencyHz / 1_000_000.0} MHz, BW ${cfg.bandwidthHz / 1000.0} kHz, SF ${cfg.spreadingFactor}, CR ${cfg.codingRate}, ${cfg.txPowerDbm} dBm")
                    }
                    .onFailure {
                        engine.logExternal("RNode: radio config failed: ${it.message}")
                    }

                currentTransports[kind] = transport
                engine.attach(transport, kind)
                engine.ensureIdentity()
                refreshNotification()
                transport.state.collect { st ->
                    if (st == io.github.thatsfguy.reticulum.transport.TransportState.Disconnected ||
                        st == io.github.thatsfguy.reticulum.transport.TransportState.Error) {
                        throw IllegalStateException("USB transport ended: $st")
                    }
                }
            } catch (t: Throwable) {
                engine.logExternal("transport error (USB): ${t::class.simpleName}: ${t.message}")
                if (currentTransports[kind] === transport) {
                    engine.detach(kind)
                    currentTransports.remove(kind)
                }
                runCatching { transport?.disconnect() }
                unmarkPending(kind)
                refreshNotification()
            }
        }
    }

    /** Tear down every attached transport. Maps to the global Disconnect
     *  action — used when the user wants the service entirely down. */
    private fun disconnectAll() {
        connectJobs.values.forEach { it.cancel() }
        connectJobs.clear()
        _pendingKindsState.value = emptySet()
        _agnosticLoraNodeId.value = null
        engine.detach(null)
        // Explicit global Disconnect — forget the auto-reconnect target
        // so a relaunch honours the user deliberately going offline.
        preferences.clearLastTransportKind()
        val toClose = currentTransports.values.toList()
        currentTransports.clear()
        scope.launch { toClose.forEach { runCatching { it.disconnect() } } }
        refreshNotification()
    }

    /** Tear down only [kind]; leave other transports alone. */
    private fun disconnectKind(kind: ReticulumEngine.TransportKind) {
        cancelConnect(kind)
        unmarkPending(kind)
        if (kind == ReticulumEngine.TransportKind.AgnosticLora) _agnosticLoraNodeId.value = null
        engine.detach(kind)
        val transport = currentTransports.remove(kind)
        if (transport != null) {
            scope.launch { runCatching { transport.disconnect() } }
        }
        // The user explicitly disconnected this transport — forget just
        // it so a relaunch doesn't bring it back, while leaving any other
        // still-connected transports to auto-reconnect as before.
        kind.memoryKind()?.let { preferences.removeLastTransportKind(it) }
        refreshNotification()
    }

    /**
     * Cold-start auto-reconnect — re-establish *every* transport the app
     * was connected to when last shut down. Triggered by the
     * [ACTION_RESTORE] intent from [restoreLastConnection] (MainActivity,
     * on launch).
     *
     * Restores all remembered kinds (e.g. TCP + agnostic-LoRa-Net at
     * once), not just the last one connected — each `start*` spins up its
     * own independent reconnect supervisor. A no-op on a warm start (a
     * transport is already live or connecting). When auto-reconnect is
     * off or nothing was saved, the just-started foreground service stops
     * itself rather than lingering for no reason.
     */
    private fun restoreLastConnection() {
        if (currentTransports.isNotEmpty() || connectJobs.isNotEmpty()) return
        val memories = preferences.resolveConnectionMemories()
        if (memories.isEmpty()) {
            engine.logExternal("restore: nothing to reconnect (auto-reconnect off or no saved transport)")
            stopSelf()
            return
        }
        for (mem in memories) {
            when (mem) {
                is ConnectionMemory.Ble -> {
                    engine.logExternal("restore: reconnecting last BLE RNode ${mem.address}")
                    startBle(mem.address, mem.name)
                }
                is ConnectionMemory.BtClassic -> {
                    engine.logExternal("restore: reconnecting last BT Classic RNode ${mem.address}")
                    startBtClassic(mem.address, mem.name)
                }
                is ConnectionMemory.Tcp -> {
                    engine.logExternal("restore: reconnecting last TCP node ${mem.host}:${mem.port}")
                    startTcp(mem.host, mem.port)
                }
                is ConnectionMemory.AgnosticLora -> {
                    engine.logExternal(
                        "restore: reconnecting last AgnLoRa node ${mem.address}" +
                            (mem.uplinkNodeId?.let { " (fallback uplink $it)" } ?: " (directory addressing)"),
                    )
                    startAgnosticLora(mem.address, mem.name, mem.uplinkNodeId)
                }
            }
        }
    }

    /** The [ConnectionMemory] kind tag for a transport kind, or null
     *  for kinds not eligible for silent auto-reconnect (USB needs a
     *  freshly-granted device permission). */
    private fun ReticulumEngine.TransportKind.memoryKind(): String? = when (this) {
        ReticulumEngine.TransportKind.Ble -> ConnectionMemory.KIND_BLE
        ReticulumEngine.TransportKind.BtClassic -> ConnectionMemory.KIND_BT_CLASSIC
        ReticulumEngine.TransportKind.Tcp -> ConnectionMemory.KIND_TCP
        ReticulumEngine.TransportKind.AgnosticLora -> ConnectionMemory.KIND_AGNOSTIC_LORA
        else -> null
    }

    private fun cancelConnect(kind: ReticulumEngine.TransportKind) {
        connectJobs.remove(kind)?.cancel()
    }

    private fun markPending(kind: ReticulumEngine.TransportKind) {
        _pendingKindsState.value = _pendingKindsState.value + kind
    }

    private fun unmarkPending(kind: ReticulumEngine.TransportKind) {
        _pendingKindsState.value = _pendingKindsState.value - kind
    }

    /** Whether a transport kind is allowed to start. A disabled kind never
     *  opens a socket / GATT / scan, so its wire parser never runs — the
     *  runtime attack surface is only the transports this install actually
     *  uses. This gates EVERY start path: user-initiated connects and the
     *  cold-start auto-restore both funnel through the same start* methods,
     *  so one check per method covers both. Toggles live in
     *  Settings → Connection → Transports (see [Preferences.bleEnabled] etc.). */
    private fun transportEnabled(kind: ReticulumEngine.TransportKind): Boolean = when (kind) {
        ReticulumEngine.TransportKind.Ble -> preferences.bleEnabled.value
        ReticulumEngine.TransportKind.BtClassic -> preferences.btClassicEnabled.value
        ReticulumEngine.TransportKind.Tcp -> preferences.tcpEnabled.value
        ReticulumEngine.TransportKind.Usb -> preferences.usbEnabled.value
        ReticulumEngine.TransportKind.KissTcp -> preferences.kissTcpEnabled.value
        // ALN is a BLE-NUS tunnel, so it rides on Bluetooth LE — the BLE
        // toggle gates it too. Turning BLE off stops every Bluetooth-LE path,
        // ALN included; it also needs its own agnosticLoraEnabled opt-in.
        ReticulumEngine.TransportKind.AgnosticLora ->
            preferences.agnosticLoraEnabled.value && preferences.bleEnabled.value
    }

    suspend fun sendMessage(
        destinationHash: String,
        content: String,
        imageBytes: ByteArray? = null,
        fileBytes: ByteArray? = null,
        fileName: String? = null,
        replyToMessageId: String? = null,
    ) = engine.sendMessage(
        destinationHash = destinationHash,
        content = content,
        imageBytes = imageBytes,
        fileBytes = fileBytes,
        fileName = fileName,
        replyToMessageId = replyToMessageId,
    )

    /** Send a recorded voice clip as an LXMF FIELD_AUDIO message
     *  (Opus/OGG). Empty text body — the clip is the payload. */
    suspend fun sendVoiceClip(destinationHash: String, bytes: ByteArray) =
        engine.sendAudioMessage(
            destinationHash = destinationHash,
            audioBytes = bytes,
            audioMode = io.github.thatsfguy.reticulum.engine.AudioMode.OPUS_OGG,
        )

    suspend fun sendReaction(
        destinationHash: String,
        targetMessageId: String,
        emoji: String,
    ) = engine.sendReaction(destinationHash, targetMessageId, emoji)

    suspend fun sendAnnounce() = engine.sendAnnounce()

    suspend fun ourDestHash(): ByteArray = engine.ourDestHash()

    suspend fun ourIdentityHash(): ByteArray = engine.ourIdentityHash()

    suspend fun myIdentityCard(): IdentityCard.Payload = engine.myIdentityCard()

    suspend fun applyIdentityCardJson(json: String): StoredDestination =
        engine.applyIdentityCard(IdentityCard.decode(json))

    suspend fun fetchNomadPage(
        destinationHash: String,
        path: String = "/page/index.mu",
        data: Any? = null,
        identify: Boolean = false,
    ): Result<String> = engine.fetchNomadPage(destinationHash, path, data = data, identify = identify)

    suspend fun fetchNomadFile(
        destinationHash: String,
        path: String,
        identify: Boolean = false,
    ): Result<ReticulumEngine.DownloadedFile> =
        engine.fetchNomadFile(destinationHash, path, identify = identify)

    suspend fun addManualDestination(hashHex: String, label: String): StoredDestination =
        engine.addManualDestination(hashHex, label)

    /** Link-discovered destination: the hint names the row provisionally
     *  and an announce replaces it. Unlike [addManualDestination] it does
     *  NOT touch `userLabel`, which would mask the announced name for
     *  good. */
    suspend fun addLinkedDestination(hashHex: String, nameHint: String): StoredDestination =
        engine.addLinkedDestination(hashHex, nameHint)

    /** Tear down the cached NomadNet link to [hashHex]. Called when the
     *  browser tab holding it is closed. */
    suspend fun closeNomadLink(hashHex: String) = engine.closeNomadLink(hashHex)

    /** Send a path request for [hashHex] so transit nodes refresh their
     *  forward path. Used by the Nomad browser when the user follows a
     *  cross-node link to a destination we haven't seen an announce for —
     *  no-op on success/failure (path arrival is observed via repo flow). */
    suspend fun requestPath(hashHex: String) {
        engine.requestPath(hashHex.hexToBytes())
    }

    suspend fun setFavorite(hashHex: String, favorite: Boolean) =
        engine.setFavorite(hashHex, favorite)

    suspend fun setUserLabel(hashHex: String, label: String?) =
        engine.setUserLabel(hashHex, label)

    /**
     * Delete a contact and its history, then rewrite the last-known-good
     * backup.
     *
     * Without the refresh the deleted messages live on in
     * `reticulum.db.bak` — a full file copy taken at app launch that
     * nothing else touches all session — so "delete conversation" would
     * leave them on disk until the next cold start. Audit reference:
     * 2026-08-31 F3.
     */
    suspend fun deleteDestinationAndMessages(hashHex: String) =
        engine.deleteDestinationAndMessages(hashHex)
            .also { ReticulumDatabase.refreshBackup(this) }

    /** Same treatment as [deleteDestinationAndMessages] — see its note
     *  on the backup copy. */
    suspend fun deleteMessagesForDestination(hashHex: String) =
        engine.deleteMessagesForDestination(hashHex)
            .also { ReticulumDatabase.refreshBackup(this) }

    suspend fun syncPropagation(hashHex: String): ReticulumEngine.PropagationSyncResult =
        engine.syncPropagation(hashHex)

    suspend fun syncPropagationAuto(): ReticulumEngine.PropagationSyncResult =
        engine.syncPropagationAuto()

    // ---- RRC (experimental) ---------------------------------------------
    // Thin pass-throughs to the engine's RRC session API. The repo
    // (`repos.rrc`) is reached directly by the ViewModel for hub CRUD;
    // these methods cover the parts that need a live link.

    suspend fun openRrcSession(hubDestHash: String, nick: String?): Result<Unit> =
        engine.openRrcSession(hubDestHash, nick)

    suspend fun closeRrcSession(hubDestHash: String) =
        engine.closeRrcSession(hubDestHash)

    suspend fun joinRrcRoom(hubDestHash: String, room: String, key: String?) =
        engine.joinRrcRoom(hubDestHash, room, key)

    suspend fun partRrcRoom(hubDestHash: String, room: String) =
        engine.partRrcRoom(hubDestHash, room)

    suspend fun deleteRrcRoom(hubDestHash: String, room: String) =
        engine.deleteRrcRoom(hubDestHash, room)

    suspend fun browseRrcRooms(hubDestHash: String) =
        engine.browseRrcRooms(hubDestHash)

    suspend fun setRrcHubNick(hubDestHash: String, nick: String?) =
        engine.setRrcHubNick(hubDestHash, nick)

    suspend fun sendRrcMessage(
        hubDestHash: String,
        room: String,
        text: String,
        replyToMsgId: String? = null,
    ) = engine.sendRrcMessage(hubDestHash, room, text, replyToMsgId)

    suspend fun sendRrcReaction(
        hubDestHash: String,
        room: String,
        targetMsgId: String,
        emoji: String,
        retract: Boolean,
    ) = engine.sendRrcReaction(hubDestHash, room, targetMsgId, emoji, retract)

    /**
     * Generate a new identity, then rewrite the last-known-good backup
     * over the old one.
     *
     * The reset replaces the identity row in the live DB, but the
     * backup is a copy taken at app launch: without this the previous
     * identity's private keys — sealed, but sealed to this device —
     * would sit in `reticulum.db.bak` for the rest of the session, and
     * the UI promises the user a new keypair. Audit reference:
     * 2026-08-31 F3.
     */
    suspend fun resetIdentity() {
        engine.resetIdentity()
        ReticulumDatabase.refreshBackup(this)
    }

    suspend fun exportIdentity(passphrase: String): ByteArray =
        engine.exportIdentity(passphrase)

    /** Export the identity in the raw (unencrypted) RNS `to_file()` format
     *  — the 64-byte blob rnsd / Sideband / NomadNet consume (#33). Gated
     *  behind a warning in the UI; `.rmid` stays the safe default. */
    suspend fun exportRnsIdentity(): ByteArray = engine.exportRnsIdentity()

    suspend fun importIdentity(archive: ByteArray, passphrase: String) {
        val payload = engine.importIdentity(archive, passphrase)
        // v0x02 archives carry the user's display name; restore it to
        // local Preferences so the next announce uses the imported
        // label instead of forcing the user to retype on the new
        // device. v0x01 (legacy) archives have payload.displayName == null
        // — leave the existing local name in place. Empty string is a
        // valid "user never set a name" value and we accept it as-is.
        payload.displayName?.let { name ->
            if (name != preferences.getDisplayName()) {
                preferences.setDisplayName(name)
            }
        }
    }

    /** Import a raw RNS-format identity (64-byte X25519||Ed25519 private
     *  blob from rnsd / Sideband / NomadNet — issue #33). No passphrase,
     *  no display name in the blob; the local name is left as-is. */
    suspend fun importRnsIdentity(privateKeyBlob: ByteArray) {
        engine.importRnsIdentity(privateKeyBlob)
    }

    fun setDisplayName(name: String) {
        preferences.setDisplayName(name)
        scope.launch { runCatching { engine.sendAnnounce() } }
    }

    /** Set the advertised LXMF `stamp_cost` (SPEC §5.7.4) and
     *  re-announce immediately — the cost lives in our announce
     *  app_data, so until a fresh announce reaches them, senders keep
     *  using the previous value (and, if enforcement is on, keep being
     *  dropped for it). Same shape as [setDisplayName]. */
    fun setStampCost(cost: Int) {
        preferences.setStampCost(cost)
        scope.launch { runCatching { engine.sendAnnounce() } }
    }

    /** Push the saved RadioConfig to every attached RNode. With multi-
     *  transport, the user could have BLE+BtClassic both up — applying
     *  to all keeps them in sync. TCP transports have no radio knob and
     *  are skipped. */
    suspend fun reapplyRadioConfig() {
        val cfg = preferences.radioConfig.value
        for (t in currentTransports.values) {
            runCatching {
                when (t) {
                    is BleTransport        -> t.applyRadioConfig(cfg)
                    is BtClassicTransport  -> t.applyRadioConfig(cfg)
                    is UsbSerialTransport  -> t.applyRadioConfig(cfg)
                    else                   -> Unit
                }
            }
        }
    }

    override fun onDestroy() {
        eventCollectorJob?.cancel()
        notificationUpdateJob?.cancel()
        runCatching { unregisterReceiver(usbReceiver) }
        scope.cancel()
        super.onDestroy()
    }

    // ---- Notifications --------------------------------------------------

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        // The service notification is ongoing for as long as the service
        // runs, so a launcher badge on it never clears and says nothing.
        // A NEW channel id, because a channel's badge setting is frozen at
        // creation (createNotificationChannel on an existing id only
        // updates name/description/lower importance); the old badged
        // channel is deleted so it doesn't linger in system settings.
        // Messages and Rooms keep their badges: those mean "unread".
        nm.deleteNotificationChannel(LEGACY_CHANNEL_SERVICE)
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_SERVICE, "Reticulum service", NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Persistent indicator while the BLE/TCP connection is live."
            setShowBadge(false)
        })
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_MESSAGES, "Incoming messages", NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "An LXMF message addressed to you was received."
            // Default lockscreen behavior for new installs: hide the
            // decrypted preview; show only the public-version "new
            // message" placeholder. Users can override per-channel in
            // System Settings → Notifications. Per-notification
            // visibility is also set in showIncomingMessageNotification
            // so existing installs get the same protection even though
            // the channel's lockscreen-visibility can't be modified
            // post-creation. Audit reference: 2026-05-13 HIGH-2.
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_ROOMS, "Relay Chat rooms", NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "A message in a Relay Chat room you have joined."
            // Same lockscreen posture as incoming LXMF: a room message
            // is somebody else's words about you, on a device that may
            // be lying face-up on a table.
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
    }

    private fun buildServiceNotification(text: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle("Reticulum")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateServiceNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID_SERVICE, buildServiceNotification(text))
    }

    /** Compose the foreground-service notification text from the current
     *  set of attached transports. Multi-transport renders as e.g.
     *  "Reticulum — connected (BLE + TCP)". [prefix] overrides the
     *  composed text — used for transient "BLE reconnecting in 4s"
     *  messages from the per-kind supervisor catch blocks. */
    private fun refreshNotification(prefix: String? = null) {
        if (prefix != null) {
            updateServiceNotification(prefix)
            return
        }
        val active = engine.connections.value
            .filter { it.transport == io.github.thatsfguy.reticulum.transport.TransportState.Connected }
        val text = if (active.isEmpty()) {
            "Reticulum — listening for messages"
        } else {
            val labels = active.mapNotNull { it.kind?.let(::transportKindLabel) }
            "Reticulum — connected (${labels.joinToString(" + ")})"
        }
        updateServiceNotification(text)
    }

    private fun transportKindLabel(kind: ReticulumEngine.TransportKind): String = when (kind) {
        ReticulumEngine.TransportKind.Ble       -> "BLE"
        ReticulumEngine.TransportKind.BtClassic -> "BT Classic"
        ReticulumEngine.TransportKind.Tcp       -> "TCP"
        ReticulumEngine.TransportKind.Usb       -> "USB"
        ReticulumEngine.TransportKind.AgnosticLora -> "AgnLoRa"
        ReticulumEngine.TransportKind.KissTcp -> "KISS TNC"
    }

    private fun showIncomingMessageNotification(event: ReticulumEngine.EngineEvent.MessageReceived) {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_CONTACT, event.contactHash)
        }
        val pi = PendingIntent.getActivity(
            this, event.messageId.toInt(), launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = if (event.verified) "New message" else "Unverified message"
        // VISIBILITY_PRIVATE keeps the full message content off the
        // lockscreen by default — the system substitutes the
        // setPublicVersion notification when the device is locked. The
        // public version reveals only that an LXMF message arrived; the
        // sender display name and content stay behind authentication.
        // Audit reference: 2026-05-13 HIGH-2.
        val publicVersion = NotificationCompat.Builder(this, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle("Reticulum")
            .setContentText(title)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        val n = NotificationCompat.Builder(this, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle(title)
            .setContentText(event.content.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(event.content))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()
        val notificationId = NOTIFICATION_ID_MESSAGE_BASE + event.messageId.toInt()
        synchronized(messageNotificationIds) {
            messageNotificationIds.getOrPut(event.contactHash) { mutableSetOf() }.add(notificationId)
        }
        getSystemService(NotificationManager::class.java).notify(notificationId, n)
    }

    /**
     * Tell the service which RRC room is on screen — `hub to room`, or
     * null when none is. A message in that room is already in front of
     * the user, so it must not also raise a notification; opening a
     * room also clears whatever it had posted.
     */
    fun setOpenRrcRoom(target: Pair<String, String>?) {
        openRrcRoom = target
        if (target != null) cancelRrcNotificationsFor(target.first, target.second)
    }

    /** Cancel the notification posted for one RRC room, if any. */
    fun cancelRrcNotificationsFor(hubHash: String, room: String) {
        val id = synchronized(rrcNotificationIds) { rrcNotificationIds.remove(rrcRoomKey(hubHash, room)) }
            ?: return
        getSystemService(NotificationManager::class.java).cancel(id)
    }

    /**
     * Raise a notification for RRC room activity, subject to the room's
     * own notification mode.
     *
     * What is deliberately silent:
     *  - anything in the room currently on screen;
     *  - our own words coming back off the hub's fan-out;
     *  - a history replay (`client-parity.md` §7) — those are messages
     *    the user has either already seen or was not there for, and a
     *    reconnect that replays twenty of them must not fire twenty
     *    notifications;
     *  - a room set to `mentions` unless the line names us, or one set
     *    to `none` at all.
     *
     * A hub mention alert (`RoomSystemMessage` with `isMention`) always
     * rings unless the room is muted: it exists precisely because the
     * user was not in the room to see the message.
     */
    private suspend fun showRrcNotification(ev: ReticulumEngine.EngineEvent.RrcActivity) {
        val hub = ev.hubDestHash
        val (room, body, mention) = when (val e = ev.event) {
            is RrcEvent.RoomMessage -> {
                if (e.isHistory || e.isOwn) return
                val who = e.nick?.takeIf { it.isNotBlank() } ?: e.senderIdHash.toHex().take(8)
                // Render an action the way the room does: "* alice waves".
                val line =
                    if (e.text.startsWith("/me ")) "* $who ${e.text.removePrefix("/me ")}"
                    else "$who: ${e.text}"
                Triple(e.room, line, e.isMention)
            }
            is RrcEvent.RoomSystemMessage -> {
                if (!e.isMention) return
                Triple(e.room, e.text, true)
            }
            else -> return
        }
        if (openRrcRoom == hub to room) return

        val stored = repositories.getRrcRoom(hub, room)
        when (stored?.notifyMode ?: StoredRrcRoom.NOTIFY_ALL) {
            StoredRrcRoom.NOTIFY_NONE -> return
            StoredRrcRoom.NOTIFY_MENTIONS -> if (!mention) return
        }

        // Both halves of the title are hub-supplied. The room name is
        // bounded at the envelope now (audit 2026-08-31 F7), and a hub
        // display name comes from an announce, but a notification title
        // is a place where "bounded" should not mean "512 characters".
        val hubName = repositories.rrc.getHub(hub)?.displayName
            ?.takeIf { it.isNotBlank() }?.take(48)
        val shownRoom = room.take(64)
        val title = if (mention) "Mentioned in #$shownRoom" else "#$shownRoom"
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_RRC_HUB, hub)
            putExtra(EXTRA_OPEN_RRC_ROOM, room)
        }
        val key = rrcRoomKey(hub, room)
        val notificationId = NOTIFICATION_ID_RRC_BASE + (key.hashCode().mod(10_000))
        val pi = PendingIntent.getActivity(
            this, notificationId, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // The public (lockscreen) version names neither the room nor the
        // sender: on a locked phone, who is talking to you in which room
        // is exactly the metadata this app exists to keep off the glass.
        val publicVersion = NotificationCompat.Builder(this, CHANNEL_ROOMS)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle("Reticulum")
            .setContentText("New room message")
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        val n = NotificationCompat.Builder(this, CHANNEL_ROOMS)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle(if (hubName != null) "$title · $hubName" else title)
            .setContentText(body.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(body.take(1_000)))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()
        synchronized(rrcNotificationIds) { rrcNotificationIds[key] = notificationId }
        getSystemService(NotificationManager::class.java).notify(notificationId, n)
    }

    /** Cancel every message notification currently posted for
     *  [contactHash]. Called from the UI when the user opens the
     *  conversation or deletes it — `setAutoCancel(true)` already
     *  dismisses a tapped notification, but any sibling notifications
     *  from the same contact stay on the shade until something cancels
     *  them. */
    fun cancelMessageNotificationsFor(contactHash: String) {
        val ids = synchronized(messageNotificationIds) {
            messageNotificationIds.remove(contactHash)
        } ?: return
        val nm = getSystemService(NotificationManager::class.java)
        ids.forEach { nm.cancel(it) }
    }

    companion object {
        const val ACTION_CONNECT_BLE        = "io.github.thatsfguy.reticulum.CONNECT_BLE"
        const val ACTION_CONNECT_BTCLASSIC  = "io.github.thatsfguy.reticulum.CONNECT_BTCLASSIC"
        const val ACTION_CONNECT_TCP        = "io.github.thatsfguy.reticulum.CONNECT_TCP"
        const val ACTION_CONNECT_AGNOSTIC_LORA = "io.github.thatsfguy.reticulum.CONNECT_AGNOSTIC_LORA"
        const val ACTION_CONNECT_USB        = "io.github.thatsfguy.reticulum.CONNECT_USB"
        const val ACTION_CONNECT_KISS_TCP   = "io.github.thatsfguy.reticulum.CONNECT_KISS_TCP"
        const val ACTION_USB_PERMISSION     = "io.github.thatsfguy.reticulum.USB_PERMISSION"
        const val ACTION_DISCONNECT         = "io.github.thatsfguy.reticulum.DISCONNECT"
        const val ACTION_DISCONNECT_KIND    = "io.github.thatsfguy.reticulum.DISCONNECT_KIND"
        const val ACTION_RESTORE            = "io.github.thatsfguy.reticulum.RESTORE"
        const val EXTRA_BLE_ADDRESS         = "ble_address"
        const val EXTRA_BLE_NAME            = "ble_name"
        const val EXTRA_BT_CLASSIC_ADDRESS  = "bt_classic_address"
        const val EXTRA_BT_CLASSIC_NAME     = "bt_classic_name"
        const val EXTRA_TCP_HOST            = "tcp_host"
        const val EXTRA_TCP_PORT            = "tcp_port"
        const val EXTRA_AGNOSTIC_LORA_ADDRESS = "agnostic_lora_address"
        const val EXTRA_AGNOSTIC_LORA_NAME    = "agnostic_lora_name"
        const val EXTRA_AGNOSTIC_LORA_UPLINK  = "agnostic_lora_uplink"
        const val EXTRA_USB_DEVICE_NAME       = "usb_device_name"
        const val EXTRA_DISCONNECT_KIND     = "disconnect_kind"
        const val EXTRA_OPEN_CONTACT        = "open_contact"
        const val EXTRA_OPEN_RRC_HUB        = "open_rrc_hub"
        const val EXTRA_OPEN_RRC_ROOM       = "open_rrc_room"

        private const val LOGCAT_TAG = "ReticulumEngine"
        // Fallback cap for event-driven BLE/BtClassic reconnect. Wider
        // than the old 60 s blind-retry cap because the OS advertisement /
        // ACL signal short-circuits the wait — so a long timer just bounds
        // the "device never came back" case without costing responsiveness.
        private const val RECONNECT_WIDE_CAP_MS = 300_000L
        private const val CHANNEL_SERVICE  = "reticulum_service_quiet"
        // The original service channel, created with badges on (the default);
        // only ever referenced to delete it. See ensureChannels().
        private const val LEGACY_CHANNEL_SERVICE = "reticulum_service"
        private const val CHANNEL_MESSAGES = "reticulum_messages"
        private const val CHANNEL_ROOMS    = "reticulum_rooms"
        private const val NOTIFICATION_ID_SERVICE       = 1
        private const val NOTIFICATION_ID_MESSAGE_BASE  = 1000

        /**
         * Base for RRC room notification ids, which are
         * `base + hash.mod(10_000)`.
         *
         * A DM's id is `NOTIFICATION_ID_MESSAGE_BASE + messages.id`, an
         * unbounded row counter — so a base of 20_000 collided with it
         * the moment the table passed row 19_000 (audit 2026-08-31 F5).
         * A collision means a room notification silently replaces an
         * unread DM's, and `cancelRrcNotificationsFor` cancels the DM
         * instead of the room. One billion rows is not a table this app
         * can reach, so the two ranges can no longer meet.
         */
        private const val NOTIFICATION_ID_RRC_BASE      = 1_000_000_000

        fun connectBle(context: Context, address: String, name: String? = null) {
            val i = Intent(context, ReticulumService::class.java).apply {
                action = ACTION_CONNECT_BLE
                putExtra(EXTRA_BLE_ADDRESS, address)
                if (!name.isNullOrEmpty()) putExtra(EXTRA_BLE_NAME, name)
            }
            context.startForegroundService(i)
        }

        fun connectBtClassic(context: Context, address: String, name: String? = null) {
            val i = Intent(context, ReticulumService::class.java).apply {
                action = ACTION_CONNECT_BTCLASSIC
                putExtra(EXTRA_BT_CLASSIC_ADDRESS, address)
                if (!name.isNullOrEmpty()) putExtra(EXTRA_BT_CLASSIC_NAME, name)
            }
            context.startForegroundService(i)
        }

        fun connectTcp(context: Context, host: String, port: Int) {
            val i = Intent(context, ReticulumService::class.java).apply {
                action = ACTION_CONNECT_TCP
                putExtra(EXTRA_TCP_HOST, host)
                putExtra(EXTRA_TCP_PORT, port)
            }
            context.startForegroundService(i)
        }

        /** KISS TNC over TCP (e.g. modem73 at 127.0.0.1:8001).
         *  EXPERIMENTAL — gated behind the `kissTcpEnabled` toggle. */
        fun connectKissTcp(context: Context, host: String, port: Int) {
            val i = Intent(context, ReticulumService::class.java).apply {
                action = ACTION_CONNECT_KISS_TCP
                putExtra(EXTRA_TCP_HOST, host)
                putExtra(EXTRA_TCP_PORT, port)
            }
            context.startForegroundService(i)
        }

        fun connectAgnosticLora(context: Context, address: String, name: String?, uplink: String?) {
            val i = Intent(context, ReticulumService::class.java).apply {
                action = ACTION_CONNECT_AGNOSTIC_LORA
                putExtra(EXTRA_AGNOSTIC_LORA_ADDRESS, address)
                if (!uplink.isNullOrBlank()) putExtra(EXTRA_AGNOSTIC_LORA_UPLINK, uplink)
                if (!name.isNullOrEmpty()) putExtra(EXTRA_AGNOSTIC_LORA_NAME, name)
            }
            context.startForegroundService(i)
        }

        /** Connect a USB-attached RNode by its system device name. USB
         *  permission is requested by the service if not already granted.
         *  EXPERIMENTAL (issue #41) — gated behind the `usbEnabled` toggle. */
        fun connectUsb(context: Context, deviceName: String) {
            val i = Intent(context, ReticulumService::class.java).apply {
                action = ACTION_CONNECT_USB
                putExtra(EXTRA_USB_DEVICE_NAME, deviceName)
            }
            context.startForegroundService(i)
        }

        fun disconnect(context: Context) {
            val i = Intent(context, ReticulumService::class.java).apply { action = ACTION_DISCONNECT }
            context.startService(i)
        }

        /** Ask the service to re-establish the transport the app was
         *  last connected to. Called by MainActivity on launch. Safe to
         *  call unconditionally — the service no-ops on a warm start and
         *  stops itself when there's nothing saved to reconnect. */
        fun restoreLastConnection(context: Context) {
            val i = Intent(context, ReticulumService::class.java).apply { action = ACTION_RESTORE }
            context.startForegroundService(i)
        }

        /** Disconnect a single transport kind, leaving any other attached
         *  transports running. UI hooks this for the per-section
         *  "Disconnect BLE / BT / TCP" buttons. */
        fun disconnectKind(context: Context, kind: ReticulumEngine.TransportKind) {
            val i = Intent(context, ReticulumService::class.java).apply {
                action = ACTION_DISCONNECT_KIND
                putExtra(EXTRA_DISCONNECT_KIND, kind.name)
            }
            context.startService(i)
        }
    }
}
