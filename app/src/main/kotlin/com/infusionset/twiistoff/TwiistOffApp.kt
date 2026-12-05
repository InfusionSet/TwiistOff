package com.infusionset.twiistoff

import android.app.Application
import android.content.Context
import android.os.Build
import com.infusionset.twiistoff.pump.AutoReconnect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.infusionset.twiistoff.ble.BlePermissions
import com.infusionset.twiistoff.ble.PumpBleManager
import com.infusionset.twiistoff.bridge.RestBridge
import com.infusionset.twiistoff.pump.PumpHistoryStore
import com.infusionset.twiistoff.pump.PumpLink
import com.infusionset.twiistoff.log.BufferTree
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
    lateinit var pumpSettings: com.infusionset.twiistoff.pump.SettingsStore
    lateinit var pumpLink: PumpLink
        private set

    /**
     * Shared executor for the pairing/setup stages. Both drivers (Setup screen and REST bridge) call
     * the same methods so their semantics cannot drift; the bridge serialises [setupProgress] in
     * `GET /setup`, and the UI shows which driver last acted.
     */
    lateinit var setupRunner: com.infusionset.twiistoff.pump.SetupRunner
        private set
    val setupProgress: com.infusionset.twiistoff.pump.SetupProgress
        get() = setupRunner.progress

    /** Permissions, the default data folder (logs, exports) and the optional chosen folder. */
    lateinit var system: com.infusionset.twiistoff.system.AppSystem
        private set

    override fun onCreate() {
        super.onCreate()
        system = com.infusionset.twiistoff.system.AppSystem(this)
        if (BuildConfig.DEBUG) Timber.plant(Timber.DebugTree())
        Timber.plant(BufferTree())
        // The app log, one file a day in the data folder's logs/ (kept 14 days).
        Timber.plant(system.fileLog)
        com.infusionset.twiistoff.system.PhoneChecks.ensureChannels(this)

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
        pumpSettings = com.infusionset.twiistoff.pump.SettingsStore(this)
        pumpLink = PumpLink(bleManager, pumpHistory)
        setupRunner = com.infusionset.twiistoff.pump.SetupRunner(bleManager, pumpLink, pumpSettings)
        autoReconnect = AutoReconnect(
            setupRunner.reconnectSteps { hasBlePermissions(this) },
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        if (BuildConfig.DEBUG) {
            restBridge = RestBridge(bleManager, pumpLink, pumpHistory, setupRunner, autoReconnect, system = system).also { it.start() }
        }
        Timber.i("TwiistOff ${BuildConfig.VERSION_NAME} started; bench use only, never connect to a person")
        Timber.i("data folder: ${system.files.root.absolutePath}")
        com.infusionset.twiistoff.system.AppPermissions.missing(system.permissions()).takeIf { it.isNotEmpty() }?.let { m ->
            Timber.w("permissions missing: ${m.joinToString { it.id.name }}")
        }
        // A previous session (a remembered pump and its stored key): reconnect and re-arm by itself.
        // Link set-up only; nothing that changes delivery or settings is sent.
        // A key stored by a build that did not yet remember pumps: adopt the one bonded pump. Checked at
        // the first start only, so a pump forgotten later is not adopted again.
        val adoptionPending = !bleManager.prefs.pumpAdoptionChecked
        bleManager.prefs.pumpAdoptionChecked = true
        if (adoptionPending && bleManager.prefs.lastPumpAddress.isBlank()) {
            AutoReconnect.adoptBonded(
                com.infusionset.twiistoff.pump.PairingFlow.ltssHexValid(bleManager.prefs.ltss),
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
        /**
         * The runtime permissions the reconnect needs on this API level: a direct connect to the bonded
         * pump, so no location permission before Android 12 ([BlePermissions.forConnect]).
         */
        fun hasBlePermissions(ctx: Context): Boolean =
            BlePermissions.granted(ctx, BlePermissions.forConnect(Build.VERSION.SDK_INT))
    }
}


