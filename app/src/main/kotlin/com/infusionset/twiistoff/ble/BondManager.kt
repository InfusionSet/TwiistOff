package com.infusionset.twiistoff.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.infusionset.twiistoff.AppPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/** A pending request from Android's Bluetooth stack for the operator to supply a passkey/PIN. */
data class PasskeyRequest(
    val address: String,
    val name: String?,
    val variant: Int,
    val variantLabel: String,
)

/**
 * Owns Android-side bonding for the pump: observes bond state, answers the LE Secure Connections
 * "Passkey Entry" request (the 6-digit PIN printed on the pump label), and can start or forget a bond.
 *
 * How the passkey path works on Android: when the pump demands authentication (for example when
 * the notify CCCD on a protected characteristic is written), the stack runs SMP and broadcasts
 * [BluetoothDevice.ACTION_PAIRING_REQUEST]. For Passkey Entry the variant is
 * [BluetoothDevice.PAIRING_VARIANT_PIN]; the app answers with [BluetoothDevice.setPin] (the passkey as
 * ASCII digits). We catch that broadcast, show our own dialog, and abort the broadcast so the system
 * dialog does not also appear. If the in-app path is switched off (or the variant is something else), the
 * broadcast is left alone and Android's own dialog is used.
 *
 * Verified live on an off-body bench: the bridge path (`POST /pin` + in-app passkey) bonded the pump
 * unattended and bond-state transitions were observed end to end. The complete pairing/re-pairing
 * procedure is docs/using/pairing-and-setup.md.
 *
 * Note: the long-term key (LTK) lives inside Android's Bluetooth stack and is not readable by apps.
 */
class BondManager(context: Context, private val prefs: AppPrefs) {

    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val _request = MutableStateFlow<PasskeyRequest?>(null)
    val request: StateFlow<PasskeyRequest?> = _request.asStateFlow()

    /** Raw [BluetoothDevice] bond state of the current target (BOND_NONE/BONDING/BONDED), or null if none. */
    private val _state = MutableStateFlow<Int?>(null)
    val state: StateFlow<Int?> = _state.asStateFlow()

    /** Last reason code reported with a bond-state change (hidden Android extra), or null. */
    @Volatile var lastReason: Int? = null
        private set

    /** Set by the owner; invoked on the main thread when the target reaches BOND_BONDED. */
    var onBonded: ((String) -> Unit)? = null

    @Volatile private var target: String? = null
    private var registered = false

    /** When this session started a bond, and when the BONDED broadcast arrived (0 = never). */
    @Volatile private var bondStartedAtMs = 0L
    @Volatile private var bondConfirmedAtMs = 0L

    var inAppPasskey: Boolean
        get() = prefs.inAppPasskey
        set(v) { prefs.inAppPasskey = v; Timber.tag(TAG).i("in-app passkey dialog: $v") }

    val lastPin: String get() = prefs.lastPin

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                ?: return
            when (intent.action) {
                BluetoothDevice.ACTION_PAIRING_REQUEST ->
                    onPairingRequest(intent, device) { if (isOrderedBroadcast) abortBroadcast() }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> onBondChanged(intent, device)
            }
        }
    }

    init {
        register()
    }

    private fun register() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1
        }
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        registered = true
    }

    /** Point bonding at the connected device and publish its current bond state. */
    fun setTarget(address: String?) {
        if (address != target) {
            bondStartedAtMs = 0L
            bondConfirmedAtMs = 0L
        }
        target = address
        _request.value = null
        _state.value = address?.let { bondStateOf(it) }
        Timber.tag(TAG).i("target=${address ?: "none"} bondState=${_state.value?.let(::stateName) ?: "-"}")
    }

    /**
     * Whether the bond is really settled for the current target.
     *
     * Android's raw `getBondState()` can report BONDED before the stack has finished: on 2026-12-04 `/bond`
     * said state 12 while the `BONDING -> BONDED` broadcast only arrived 2.2 s later — and the pump's
     * registration sequence must not start on a half-finished bond. So, if this session started the bond,
     * require the BONDED broadcast; otherwise accept an existing BONDED state.
     */
    @Suppress("MissingPermission")
    fun bondConfirmed(): Boolean {
        val t = target ?: return false
        if (bondStateOf(t) != BluetoothDevice.BOND_BONDED) return false
        return bondStartedAtMs == 0L || bondConfirmedAtMs >= bondStartedAtMs
    }

    /** Wait for [bondConfirmed] (see the note there). Call it before any sequence that needs a settled bond. */
    suspend fun awaitBonded(timeoutMs: Long = 20_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (bondConfirmed()) return true
            kotlinx.coroutines.delay(100)
        }
        return false
    }

    @SuppressLint("MissingPermission")
    fun bondStateOf(address: String): Int? = runCatching { adapter?.getRemoteDevice(address)?.bondState }.getOrNull()

    /**
     * Whether Android holds a bond with [address]: true / false, or null when it cannot tell (Bluetooth
     * off, no adapter, a bond in progress). Bluetooth off reports every device unbonded, hence the guard.
     */
    @SuppressLint("MissingPermission")
    fun bondedOrUnknown(address: String): Boolean? {
        if (runCatching { adapter?.isEnabled }.getOrNull() != true) return null
        return when (bondStateOf(address)) {
            BluetoothDevice.BOND_BONDED -> true
            BluetoothDevice.BOND_NONE -> false
            else -> null
        }
    }

    // ---- Broadcast handling ------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun onPairingRequest(intent: Intent, device: BluetoothDevice, abort: () -> Unit) {
        val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)
        val key = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, Int.MIN_VALUE)
        val name = runCatching { device.name }.getOrNull()
        Timber.tag(TAG).i(
            "PAIRING_REQUEST ${device.address} ($name) variant=$variant(${variantName(variant)}) " +
                "key=${if (key == Int.MIN_VALUE) "-" else "%06d".format(key)}",
        )
        if (device.address != target) {
            Timber.tag(TAG).w("pairing request for ${device.address} is not the connected target; leaving it to the system")
            return
        }
        val askForPin = variant == BluetoothDevice.PAIRING_VARIANT_PIN || variant == PAIRING_VARIANT_PIN_16_DIGITS
        if (!askForPin) {
            Timber.tag(TAG).w("variant ${variantName(variant)} is not a passkey-entry request; leaving it to the system dialog")
            return
        }
        if (!prefs.inAppPasskey) {
            Timber.tag(TAG).i("in-app passkey dialog is off; system dialog will handle it")
            return
        }
        _request.value = PasskeyRequest(device.address, name, variant, variantName(variant))
        abort()
        Timber.tag(TAG).i("waiting for operator to enter the pump PIN")
    }

    private fun onBondChanged(intent: Intent, device: BluetoothDevice) {
        val now = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
        val prev = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
        val reason = intent.getIntExtra(EXTRA_REASON, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
        Timber.tag(TAG).i(
            "BOND_STATE ${device.address}: ${stateName(prev)} -> ${stateName(now)}" +
                (reason?.let { " reason=$it" } ?: ""),
        )
        if (device.address != target) return
        lastReason = reason
        _state.value = now
        if (now != BluetoothDevice.BOND_BONDING) _request.value = null
        if (now == BluetoothDevice.BOND_BONDED) {
            bondConfirmedAtMs = System.currentTimeMillis()
            onBonded?.invoke(device.address)
        }
    }

    // ---- Actions ----------------------------------------------------------------------------

    /** Operator entered the PIN. Returns true if Android accepted it for delivery to the stack. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun submitPin(pin: String): Boolean {
        val req = _request.value ?: return false
        _request.value = null
        if (!PIN_RE.matches(pin)) {
            Timber.tag(TAG).w("PIN rejected locally: must be exactly 6 digits")
            return false
        }
        prefs.lastPin = pin
        return runCatching {
            val ok = adapter!!.getRemoteDevice(req.address).setPin(pin.toByteArray(Charsets.US_ASCII))
            // The PIN itself is a bench-label value; log only its length so shared logs do not carry it.
            Timber.tag(TAG).i("setPin(${pin.length} digits) -> $ok")
            ok
        }.getOrElse {
            Timber.tag(TAG).e(it, "setPin failed; turn off the in-app passkey dialog and retry to use the system dialog")
            false
        }
    }

    /** Operator dismissed the dialog. Feeding a deliberately invalid passkey makes the stack fail fast. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun cancelPin() {
        val req = _request.value ?: return
        _request.value = null
        Timber.tag(TAG).i("passkey entry cancelled by operator")
        val dev = adapter?.getRemoteDevice(req.address) ?: return
        val cancelled = runCatching {
            BluetoothDevice::class.java.getMethod("cancelBondProcess").invoke(dev) as? Boolean
        }.getOrNull()
        if (cancelled != true) runCatching { dev.setPin(ByteArray(0)) }
    }

    /** Start bonding with the connected device (the pump normally starts it itself on a protected CCCD). */
    @SuppressLint("MissingPermission")
    fun startBond(address: String): Boolean {
        val dev = adapter?.getRemoteDevice(address) ?: return false
        bondStartedAtMs = System.currentTimeMillis()
        Timber.tag(TAG).i("createBond($address) from ${stateName(dev.bondState)}")
        return runCatching { dev.createBond() }.getOrElse {
            Timber.tag(TAG).e(it, "createBond failed"); false
        }
    }

    /**
     * Forget the bond. Uses the hidden removeBond() via reflection (no public API). If that fails on
     * this phone, remove the pump in Android Settings > Connected devices.
     */
    @SuppressLint("MissingPermission")
    fun forgetBond(address: String): Boolean {
        val dev = adapter?.getRemoteDevice(address) ?: return false
        val r = runCatching { BluetoothDevice::class.java.getMethod("removeBond").invoke(dev) as? Boolean }
        Timber.tag(TAG).i("removeBond($address) -> ${r.getOrNull() ?: "failed: ${r.exceptionOrNull()}"}")
        return r.getOrNull() == true
    }

    /** Bonded devices as (address, name) pairs; empty when unavailable. */
    @SuppressLint("MissingPermission")
    fun bondedAddresses(): List<Pair<String, String?>> = runCatching {
        adapter?.bondedDevices.orEmpty().map { it.address to it.name }
    }.getOrElse { emptyList() }

    /** Bonded devices as Android reports them (name, address, type), for the export. */
    @SuppressLint("MissingPermission")
    fun bondedDevicesSummary(): List<String> = runCatching {
        adapter?.bondedDevices.orEmpty().map { d ->
            val type = when (d.type) {
                BluetoothDevice.DEVICE_TYPE_LE -> "LE"
                BluetoothDevice.DEVICE_TYPE_CLASSIC -> "Classic"
                BluetoothDevice.DEVICE_TYPE_DUAL -> "Dual"
                else -> "Unknown"
            }
            "${d.name ?: "(unnamed)"}  ${d.address}  type=$type" + (addressType(d)?.let { "  addressType=$it" } ?: "")
        }
    }.getOrElse { listOf("unavailable: $it") }

    /** Address type (public/random) where the platform exposes it (API 35+). */
    fun addressType(d: BluetoothDevice): String? {
        if (Build.VERSION.SDK_INT < 35) return null
        return when (runCatching { d.addressType }.getOrNull()) {
            BluetoothDevice.ADDRESS_TYPE_PUBLIC -> "public"
            BluetoothDevice.ADDRESS_TYPE_RANDOM -> "random"
            BluetoothDevice.ADDRESS_TYPE_UNKNOWN -> "unknown"
            else -> null
        }
    }

    fun addressTypeOf(address: String): String? =
        runCatching { adapter?.getRemoteDevice(address) }.getOrNull()?.let(::addressType)

    companion object {
        private const val TAG = "Bond"
        private val PIN_RE = Regex("^\\d{6}$")

        /** Hidden BluetoothDevice constants, mirrored here so no reflection is needed to read them. */
        const val PAIRING_VARIANT_PIN_16_DIGITS = 7
        private const val EXTRA_REASON = "android.bluetooth.device.extra.REASON"

        fun stateName(s: Int): String = when (s) {
            BluetoothDevice.BOND_NONE -> "NONE"
            BluetoothDevice.BOND_BONDING -> "BONDING"
            BluetoothDevice.BOND_BONDED -> "BONDED"
            else -> "UNKNOWN($s)"
        }

        fun variantName(v: Int): String = when (v) {
            BluetoothDevice.PAIRING_VARIANT_PIN -> "PIN/passkey entry"
            2 -> "passkey confirmation"
            3 -> "consent"
            4 -> "display passkey"
            5 -> "display PIN"
            6 -> "OOB consent"
            7 -> "PIN (16 digits)"
            else -> "unknown"
        }
    }
}
