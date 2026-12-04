package io.github.infusionset.twiistoff

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.infusionset.twiistoff.pump.AutoReconnect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import io.github.infusionset.twiistoff.ble.PumpBleManager
import io.github.infusionset.twiistoff.bridge.RestBridge
import io.github.infusionset.twiistoff.pump.PumpHistoryStore
import io.github.infusionset.twiistoff.pump.PumpLink
import io.github.infusionset.twiistoff.log.BufferTree
import com.polidea.rxandroidble3.exceptions.BleException
import io.reactivex.rxjava3.exceptions.UndeliverableException
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import timber.log.Timber

class TwiistOffApp : Application() {

    lateinit var bleManager: PumpBleManager
        private set

    var restBridge: RestBridge? = null
        private set

    /** Live pump protocol session (crypto + transport), shared by the UI and the debug bridge. */
    lateinit var pumpHistory: PumpHistoryStore
    lateinit var pumpSettings: io.github.infusionset.twiistoff.pump.SettingsStore
    lateinit var pumpLink: PumpLink
        private set

    /**
     * Shared executor for the pairing/setup stages. Both drivers (Setup screen and REST bridge) call
     * the same methods so their semantics cannot drift; the bridge serialises [setupProgress] in
     * `GET /setup`, and the UI shows which driver last acted.
     */
    lateinit var setupRunner: io.github.infusionset.twiistoff.pump.SetupRunner
        private set
    val setupProgress: io.github.infusionset.twiistoff.pump.SetupProgress
        get() = setupRunner.progress

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) Timber.plant(Timber.DebugTree())
        Timber.plant(BufferTree())

        // RxAndroidBle can emit errors after a subscription is disposed (e.g. disconnect during a
        // pending operation). Route them to the log instead of crashing the app.
        RxJavaPlugins.setErrorHandler { e ->
            val cause = if (e is UndeliverableException) e.cause ?: e else e
            if (cause is BleException) {
                Timber.tag("Rx").w("undeliverable BLE error: $cause")
            } else {
                Timber.tag("Rx").e(cause, "undeliverable error")
            }
        }

        bleManager = PumpBleManager(this)
        pumpHistory = PumpHistoryStore(this)
        pumpSettings = io.github.infusionset.twiistoff.pump.SettingsStore(this)
        pumpLink = PumpLink(bleManager, pumpHistory)
        setupRunner = io.github.infusionset.twiistoff.pump.SetupRunner(bleManager, pumpLink, pumpSettings)
        autoReconnect = AutoReconnect(
            setupRunner.reconnectSteps { hasBlePermissions(this) },
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        if (BuildConfig.DEBUG) {
            restBridge = RestBridge(bleManager, pumpLink, pumpHistory, setupRunner, autoReconnect).also { it.start() }
        }
        Timber.i("TwiistOff ${BuildConfig.VERSION_NAME} started; bench use only, never connect to a person")
        // A previous session (a remembered pump and its stored key): reconnect and re-arm by itself.
        // Link set-up only; nothing that changes delivery or settings is sent.
        // A key stored by a build that did not yet remember pumps: adopt the one bonded pump. Checked at
        // the first start only, so a pump forgotten later is not adopted again.
        val adoptionPending = !bleManager.prefs.pumpAdoptionChecked
        bleManager.prefs.pumpAdoptionChecked = true
        if (adoptionPending && bleManager.prefs.lastPumpAddress.isBlank()) {
            AutoReconnect.adoptBonded(
                io.github.infusionset.twiistoff.pump.PairingFlow.ltssHexValid(bleManager.prefs.ltss),
                bleManager.bond.bondedAddresses(),
            )?.let { (address, name) ->
                bleManager.prefs.rememberPump(address, name)
                Timber.i("start-up reconnect: remembered the bonded pump (stored key, no pump remembered yet)")
            }
        }
        val d = autoReconnect.onStartup()
        Timber.i("start-up reconnect: ${if (d.run) "running" else "not run"} (${d.reason})")
    }

    /**
     * Reconnects and re-arms the remembered pump: at start-up, from the Reconnect button and from
     * `POST /setup/reconnect`. Shared by the UI and the REST bridge.
     */
    lateinit var autoReconnect: AutoReconnect
        private set

    companion object {
        /** The runtime permissions a connect needs on this API level. */
        fun hasBlePermissions(ctx: Context): Boolean {
            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            return perms.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
        }
    }
}


