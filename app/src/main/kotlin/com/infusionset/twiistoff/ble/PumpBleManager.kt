package com.infusionset.twiistoff.ble

import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.os.ParcelUuid
import com.infusionset.twiistoff.AppPrefs
import com.infusionset.twiistoff.protocol.TwiistCodec
import com.infusionset.twiistoff.protocol.TwiistCommand
import com.infusionset.twiistoff.protocol.TwiistResponse
import com.infusionset.twiistoff.protocol.toHex
import com.polidea.rxandroidble3.RxBleClient
import com.polidea.rxandroidble3.RxBleConnection
import com.polidea.rxandroidble3.RxBleDevice
import com.polidea.rxandroidble3.exceptions.BleGattException
import com.polidea.rxandroidble3.scan.ScanSettings
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.disposables.Disposable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.rx3.await
import timber.log.Timber
import java.util.UUID

enum class LinkState { DISCONNECTED, CONNECTING, CONNECTED, DISCONNECTING }

data class ConnectionStatus(
    val state: LinkState = LinkState.DISCONNECTED,
    val address: String? = null,
    val name: String? = null,
    val mtu: Int? = null,
    val lastError: String? = null,
)

data class ScannedDevice(
    val address: String,
    val name: String?,
    val rssi: Int,
    val advertisedServices: List<UUID>,
    val lastSeenMs: Long,
    /** Payload (after the 2-byte company ID) of the 0x026B manufacturer-specific data, if advertised. */
    val twiistMfgData: ByteArray? = null,
) {
    /**
     * Name looks like a Twiist serial, e.g. `00000000M` (observed on one pump: eight digits + a letter).
     * Observed from a capture of ONE pump; not a verified signature of all units.
     */
    val isTwiistSerial: Boolean get() = name?.let { TWIIST_SERIAL_RE.matches(it) } == true

    /** Advertises manufacturer-specific data under company ID 0x026B (observed on a pump; unverified as universal). */
    val hasTwiistMfg: Boolean get() = twiistMfgData != null

    /** Strongest signal first: serial-shaped name and/or the 0x026B manufacturer data. Falls back to a loose name hint. */
    val isPumpCandidate: Boolean
        get() {
            if (isTwiistSerial || hasTwiistMfg) return true
            val n = name?.lowercase() ?: return false
            return "twiist" in n || "sequel" in n || "deka" in n
        }

    companion object {
        const val TWIIST_COMPANY_ID = 0x026B
        val TWIIST_SERIAL_RE = Regex("^\\d{8}[A-Za-z]$")
    }
}

data class NotificationEvent(
    val characteristicKey: String,
    val characteristicUuid: UUID,
    val value: ByteArray,
    val decoded: TwiistResponse,
    val timeMs: Long = System.currentTimeMillis(),
)

sealed interface WriteResult {
    data class Sent(val echoed: ByteArray) : WriteResult
    data class Failed(val error: String) : WriteResult
}

/**
 * Thin wrapper around RxAndroidBle (com.polidea.rxandroidble3): scan, connect, discover, read/write/notify,
 * and a connection state flow. It knows nothing about the pump protocol; [TwiistCodec] does.
 *
 * Callers must hold the BLUETOOTH_SCAN / BLUETOOTH_CONNECT permissions (API 31+), or location on API 28-30.
 *
 * Every write goes through [write], which logs the payload before it is sent.
 */
class PumpBleManager(context: Context) {

    val prefs = AppPrefs(context)
    val bond = BondManager(context, prefs)

    private val client: RxBleClient = RxBleClient.create(context.applicationContext)

    private val scanDisposable = CompositeDisposable()
    private var connectionDisposable: Disposable? = null
    private val stateDisposable = CompositeDisposable()
    // Written from the main thread (notify error handlers) and from REST/coroutine threads (disconnect).
    private val notifyDisposables = java.util.concurrent.ConcurrentHashMap<String, Disposable>()

    private var connection: RxBleConnection? = null
    private var gattCharacteristics: Map<String, android.bluetooth.BluetoothGattCharacteristic> = emptyMap()

    /** Characteristics whose CCCD write failed for lack of authentication; retried once after bonding. */
    private val authRetry = LinkedHashSet<String>()
    private val lastScanLogMs = HashMap<String, Long>()

    init {
        bond.onBonded = { address ->
            if (address == _status.value.address && connection != null) retryAfterBond()
        }
    }

    private val _devices = MutableStateFlow<Map<String, ScannedDevice>>(emptyMap())
    val devices: StateFlow<Map<String, ScannedDevice>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _status = MutableStateFlow(ConnectionStatus())
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _gatt = MutableStateFlow<List<GattServiceModel>>(emptyList())
    val gatt: StateFlow<List<GattServiceModel>> = _gatt.asStateFlow()

    private val _subscribed = MutableStateFlow<Set<String>>(emptySet())
    val subscribed: StateFlow<Set<String>> = _subscribed.asStateFlow()

    private val _notifications = MutableSharedFlow<NotificationEvent>(extraBufferCapacity = 64)
    val notifications: SharedFlow<NotificationEvent> = _notifications.asSharedFlow()

    // ---- Scan ---------------------------------------------------------------------------------

    fun startScan() {
        if (_scanning.value) return
        Timber.tag(TAG).i("scan: start")
        _devices.value = emptyMap()
        lastScanLogMs.clear()
        _scanning.value = true
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanDisposable.add(
            client.scanBleDevices(settings)
                .observeOn(AndroidSchedulers.mainThread())
                .doFinally {
                    _scanning.value = false
                    val all = _devices.value.values
                    Timber.tag("Scan").i("scan ended: ${all.size} device(s), ${all.count { it.isPumpCandidate }} pump candidate(s)")
                }
                .subscribe(
                    { r ->
                        val addr = r.bleDevice.macAddress
                        val now = System.currentTimeMillis()
                        val item = ScannedDevice(
                            address = addr,
                            name = r.scanRecord.deviceName ?: r.bleDevice.name,
                            rssi = r.rssi,
                            advertisedServices = r.scanRecord.serviceUuids?.map(ParcelUuid::getUuid).orEmpty(),
                            lastSeenMs = now,
                            twiistMfgData = r.scanRecord.getManufacturerSpecificData(ScannedDevice.TWIIST_COMPANY_ID),
                        )
                        // The pump's address is a rotating resolvable private address, so one pump shows up under
                        // many addresses. Keep a single row per serial-shaped name (the newest address).
                        _devices.update { map ->
                            val base = if (item.isTwiistSerial) map.filterValues { it.name != item.name || it.address == addr } else map
                            base + (addr to item)
                        }
                        if (item.isPumpCandidate && now - (lastScanLogMs[addr] ?: 0L) > 5_000) {
                            lastScanLogMs[addr] = now
                            Timber.tag("Scan").i(
                                "candidate ${item.name ?: "(unnamed)"} $addr rssi=${item.rssi} " +
                                    "serialName=${item.isTwiistSerial} mfg0x026B=${item.twiistMfgData?.toHex() ?: "-"} " +
                                    "services=${item.advertisedServices}",
                            )
                        }
                    },
                    { e -> Timber.tag(TAG).e(e, "scan: error") },
                ),
        )
    }

    fun stopScan() {
        if (!_scanning.value) return
        Timber.tag(TAG).i("scan: stop")
        scanDisposable.clear()
        _scanning.value = false
    }

    // ---- Connection ---------------------------------------------------------------------------

    fun connect(address: String) {
        stopScan()
        disconnect()
        val device: RxBleDevice = client.getBleDevice(address)
        Timber.tag(TAG).i("connect: $address (${device.name})")
        _status.value = ConnectionStatus(LinkState.CONNECTING, address, _devices.value[address]?.name ?: device.name)
        bond.setTarget(address)

        stateDisposable.add(
            device.observeConnectionStateChanges()
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(
                    { s ->
                        Timber.tag(TAG).i("link state: $s")
                        val mapped = when (s) {
                            RxBleConnection.RxBleConnectionState.CONNECTING -> LinkState.CONNECTING
                            RxBleConnection.RxBleConnectionState.CONNECTED -> LinkState.CONNECTED
                            RxBleConnection.RxBleConnectionState.DISCONNECTING -> LinkState.DISCONNECTING
                            RxBleConnection.RxBleConnectionState.DISCONNECTED -> LinkState.DISCONNECTED
                        }
                        _status.update { it.copy(state = mapped) }
                        if (mapped == LinkState.DISCONNECTED) clearSession()
                    },
                    { e -> Timber.tag(TAG).e(e, "link state: error") },
                ),
        )

        connectionDisposable = device.establishConnection(false)
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe(
                { conn ->
                    connection = conn
                    Timber.tag(TAG).i("connected; discovering services")
                    discover(conn)
                },
                { e ->
                    Timber.tag(TAG).e(e, "connect: failed: ${describe(e)}")
                    clearSession()
                    _status.update { it.copy(state = LinkState.DISCONNECTED, lastError = describe(e)) }
                },
            )
    }

    /**
     * True once this process has established its own BLE link generation.
     *
     * The first connection after the app process starts cannot be trusted. An `adb install -r`
     * update restarts the process while the pump link is still up, and the new process can attach
     * to the previous process's still-alive BLE link. The pump never sees a new connection then, so
     * it keeps serving its OLD protocol session (the same `e5332024` salt) - and when the orphaned
     * link finally goes away that session collapses (`armed:false`, commands get no response).
     * [connectAndAwait] recycles the inherited link for that first connection so the pump issues
     * fresh session material for the arming handshake that follows.
     */
    @Volatile
    private var linkGenerationValidated = false

    /**
     * Connect and wait until the BLE link is CONNECTED. Never arms or sends anything - callers keep
     * their own connect -> arm sequence after this returns.
     *
     * For the first connection of the process the inherited link generation is recycled first: a
     * client is established, then torn down again (which closes the inherited link), then the real
     * connection is made. Every later connection inside this process already starts from a link the
     * app itself tore down, so it needs no recycle.
     *
     * @return true when the link reached CONNECTED.
     */
    suspend fun connectAndAwait(address: String, timeoutMs: Long = 15_000, preferName: String? = null): Boolean {
        if (!linkGenerationValidated) {
            Timber.tag(TAG).i("first connect after process start: recycling any inherited BLE link")
            connect(address)
            if (awaitConnected(timeoutMs)) {
                disconnect()
                awaitDisconnected(5_000)
            }
            linkGenerationValidated = true
        }
        connect(address)
        if (awaitConnected(timeoutMs)) return true
        // A link drop can rotate the pump's resolvable private address. Resolve it by scanning once
        // and try the address it advertises now, instead of failing on the stale one.
        val resolved = findPumpAddress(8_000, preferName)
        if (resolved != null && resolved != address) {
            Timber.tag(TAG).i("reconnect: pump re-advertised at $resolved")
            connect(resolved)
            return awaitConnected(timeoutMs)
        }
        return false
    }

    /**
     * Scan briefly for an advertising pump candidate; returns its current address, or null. With
     * [preferName], only a candidate advertising that name is taken (the remembered pump, not another one).
     */
    suspend fun findPumpAddress(timeoutMs: Long = 8_000, preferName: String? = null): String? {
        fun pick() = _devices.value.values.firstOrNull {
            it.isPumpCandidate && (preferName.isNullOrBlank() || it.name == preferName)
        }?.address
        startScan()
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                pick()?.let { return it }
                kotlinx.coroutines.delay(200)
            }
            return pick()
        } finally {
            stopScan()
        }
    }

    /**
     * Wait until the connected link's GATT services are discovered (discovery runs just after CONNECTED).
     * Arming reads characteristics by UUID, so it needs this; true when discovered within [timeoutMs].
     */
    suspend fun awaitDiscovered(timeoutMs: Long = 5_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (_status.value.state != LinkState.CONNECTED) return false
            if (_gatt.value.isNotEmpty()) return true
            kotlinx.coroutines.delay(50)
        }
        return _gatt.value.isNotEmpty()
    }

    private suspend fun awaitConnected(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val st = _status.value
            if (st.state == LinkState.CONNECTED) return true
            // connect() resets lastError when a new attempt starts; a non-null one means it failed.
            if (st.state == LinkState.DISCONNECTED && st.lastError != null) return false
            kotlinx.coroutines.delay(100)
        }
        return _status.value.state == LinkState.CONNECTED
    }

    private suspend fun awaitDisconnected(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (_status.value.state == LinkState.DISCONNECTED) return true
            kotlinx.coroutines.delay(100)
        }
        return _status.value.state == LinkState.DISCONNECTED
    }

    fun disconnect() {
        if (connectionDisposable == null && connection == null) return
        Timber.tag(TAG).i("disconnect")
        connectionDisposable?.dispose()
        connectionDisposable = null
        stateDisposable.clear()
        try {
            clearSession()
        } finally {
            // The link is gone either way: never leave the app reporting CONNECTED.
            _status.update { it.copy(state = LinkState.DISCONNECTED) }
        }
    }

    /** Disconnect and connect again to the same address (the bonded identity resolves the rotating address). */
    fun reconnect() {
        val addr = _status.value.address ?: return
        Timber.tag(TAG).i("reconnect $addr")
        connect(addr)
    }

    private fun clearSession() {
        disposeAll(notifyDisposables)
        _subscribed.value = emptySet()
        authRetry.clear()
        connection = null
        gattCharacteristics = emptyMap()
        _gatt.value = emptyList()
    }

    private fun discover(conn: RxBleConnection) {
        stateDisposable.add(
            conn.discoverServices()
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(
                    { services ->
                        val list = services.bluetoothGattServices
                        gattCharacteristics = list.flatMap { s ->
                            s.characteristics.map { c ->
                                "${s.uuid}/${s.instanceId}/${c.uuid}/${c.instanceId}" to c
                            }
                        }.toMap()
                        _gatt.value = list.map { it.toModel() }
                        Timber.tag(TAG).i("discovered ${list.size} services, ${gattCharacteristics.size} characteristics")
                        list.forEach { s ->
                            Timber.tag(TAG).i("service ${s.uuid}${WellKnownUuids.nameOf(s.uuid)?.let { " ($it)" } ?: ""}")
                            s.characteristics.forEach { c ->
                                Timber.tag(TAG).i(
                                    "  char ${c.uuid} props=0x%02X %s".format(
                                        c.properties,
                                        c.toModelProps(),
                                    ),
                                )
                            }
                        }
                    },
                    { e -> Timber.tag(TAG).e(e, "discover: failed: ${describe(e)}") },
                ),
        )
    }

    /**
     * Requests [mtu] on the current link. If the request fails but an earlier request already negotiated
     * exactly [mtu] on this link, that value is returned instead: on Android 11 and older a repeat MTU request
     * reaches the pump, which rejects it (GATT status 4), although the link is still at [mtu]
     * ([MtuPolicy.afterFailedRequest]). `status.mtu` is reset on every new connection, so it always belongs
     * to the current link.
     */
    suspend fun requestMtu(mtu: Int = 247): Result<Int> {
        val c = connection ?: return Result.failure<Int>(IllegalStateException("not connected"))
            .also { Timber.tag(TAG).e("mtu: failed: not connected") }
        val alreadyNegotiated = _status.value.mtu
        return runCatching {
            val granted = c.requestMtu(mtu).await()
            _status.update { it.copy(mtu = granted) }
            Timber.tag(TAG).i("MTU requested=$mtu granted=$granted")
            granted
        }.recoverCatching { e ->
            val kept = MtuPolicy.afterFailedRequest(mtu, alreadyNegotiated, (e as? BleGattException)?.status) ?: throw e
            Timber.tag(TAG).w("MTU repeat request rejected (${describe(e)}); link already at $kept, keeping it")
            kept
        }.onFailure { Timber.tag(TAG).e(it, "mtu: failed: ${describe(it)}") }
    }

    // ---- Read / write / notify ----------------------------------------------------------------

    suspend fun read(key: String): Result<ByteArray> = runCatching {
        val c = connection ?: error("not connected")
        val ch = gattCharacteristics[key] ?: error("unknown characteristic")
        val v = c.readCharacteristic(ch).await()
        Timber.tag(TAG).i("READ  ${ch.uuid}: ${v.toHex()}")
        v
    }.onFailure { Timber.tag(TAG).e(it, "read: failed: ${describe(it)}") }

    /** The only write path. Logs the payload, then writes. [description] is for the log only. */
    suspend fun write(
        key: String,
        payload: ByteArray,
        description: String,
        withResponse: Boolean = true,
    ): WriteResult {
        return try {
            val c = connection ?: return WriteResult.Failed("not connected")
            val ch = gattCharacteristics[key] ?: return WriteResult.Failed("unknown characteristic")
            ch.writeType = if (withResponse) {
                android.bluetooth.BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                android.bluetooth.BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
            Timber.tag(TAG).i("WRITE ${ch.uuid} [$description]: ${payload.toHex()}")
            val echoed = c.writeCharacteristic(ch, payload).await()
            Timber.tag(TAG).i("WRITE ok ${ch.uuid}: echoed ${echoed.toHex()}")
            WriteResult.Sent(echoed)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "write: failed: ${describe(e)}")
            WriteResult.Failed(describe(e))
        }
    }

    /** Encode a [TwiistCommand] with the placeholder codec and send it through [write]. */
    suspend fun send(key: String, command: TwiistCommand, withResponse: Boolean = true): WriteResult =
        write(key, TwiistCodec.encode(command), command.label, withResponse)

    /** Enable notifications (or indications) on a characteristic.  */
    fun subscribe(key: String) {
        val c = connection ?: return Timber.tag(TAG).w("subscribe: not connected")
        val ch = gattCharacteristics[key] ?: return Timber.tag(TAG).w("subscribe: unknown characteristic")
        if (notifyDisposables.containsKey(key)) return
        val setup = if (ch.properties and android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
            c.setupNotification(ch)
        } else {
            c.setupIndication(ch)
        }
        notifyDisposables[key] = setup
            .doOnNext { Timber.tag(TAG).i("CCCD enabled on ${ch.uuid}") }
            .flatMap { it }
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe(
                { bytes ->
                    Timber.tag(TAG).i("NOTIFY ${ch.uuid}: ${bytes.toHex()}")
                    _notifications.tryEmit(NotificationEvent(key, ch.uuid, bytes, TwiistCodec.decode(bytes)))
                },
                { e ->
                    Timber.tag(TAG).e(e, "notify: error on ${ch.uuid}: ${describe(e)}")
                    notifyDisposables.remove(key)
                    _subscribed.update { it - key }
                    if (needsAuth(e)) {
                        authRetry += key
                        Timber.tag(TAG).w("${ch.uuid} needs authentication; will retry once after bonding (enter the pump PIN when asked)")
                    }
                },
            )
        _subscribed.update { it + key }
        Timber.tag(TAG).i("subscribing ${ch.uuid} (writing CCCD)")
    }

    /** Convenience for RE sessions: enable notify/indicate on every characteristic that supports it. */
    fun subscribeAll() {
        val keys = gattCharacteristics.filterValues {
            it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
        }.keys
        Timber.tag(TAG).i("subscribe all: ${keys.size} characteristic(s)")
        keys.forEach(::subscribe)
    }

    private fun retryAfterBond() {
        Timber.tag(TAG).i("bonded; retrying ${authRetry.size} subscription(s) that needed authentication")
        val keys = authRetry.toList()
        authRetry.clear()
        keys.forEach(::subscribe)
    }

    fun unsubscribe(key: String) {
        notifyDisposables.remove(key)?.dispose()
        _subscribed.update { it - key }
        Timber.tag(TAG).i("unsubscribed $key")
    }

    fun release() {
        stopScan()
        disconnect()
        scanDisposable.dispose()
        stateDisposable.dispose()
    }

    /** Snapshot of everything scanned so far, for the export. */
    fun scanSnapshot(): List<ScannedDevice> = _devices.value.values.sortedByDescending { it.rssi }

    private fun needsAuth(e: Throwable): Boolean =
        (e as? BleGattException)?.status in setOf(GATT_INSUFFICIENT_AUTHENTICATION, GATT_INSUFFICIENT_ENCRYPTION)

    /** Human-readable error including the raw GATT status code, which matters when diagnosing bonding. */
    private fun describe(e: Throwable): String {
        val g = e as? BleGattException ?: return e.message ?: e.toString()
        val hint = when (g.status) {
            GATT_INSUFFICIENT_AUTHENTICATION -> " (insufficient authentication: bonding required)"
            GATT_INSUFFICIENT_ENCRYPTION -> " (insufficient encryption: bonding required)"
            133 -> " (generic GATT error 0x85)"
            else -> ""
        }
        return "GATT status ${g.status} (0x%02X)$hint during ${g.bleGattOperationType}".format(g.status)
    }

    private fun BluetoothGattCharacteristic.toModelProps(): String =
        GattCharacteristicModel(
            serviceUuid = service.uuid, serviceInstanceId = service.instanceId, uuid = uuid,
            instanceId = instanceId, name = null, properties = properties, descriptorUuids = emptyList(),
        ).propertyLabels()

    private companion object {
        const val TAG = "PumpBle"
        const val GATT_INSUFFICIENT_AUTHENTICATION = 5
        const val GATT_INSUFFICIENT_ENCRYPTION = 15
    }
}
