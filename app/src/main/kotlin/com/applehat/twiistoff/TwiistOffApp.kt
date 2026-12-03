package com.applehat.twiistoff

import android.app.Application
import com.applehat.twiistoff.ble.PumpBleManager
import com.applehat.twiistoff.bridge.RestBridge
import com.applehat.twiistoff.pump.PumpHistoryStore
import com.applehat.twiistoff.pump.PumpLink
import com.applehat.twiistoff.log.BufferTree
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
    lateinit var pumpSettings: com.applehat.twiistoff.pump.SettingsStore
    lateinit var pumpLink: PumpLink
        private set

    /**
     * Shared executor for the pairing/setup stages. Both drivers (Setup screen and REST bridge) call
     * the same methods so their semantics cannot drift; the bridge serialises [setupProgress] in
     * `GET /setup`, and the UI shows which driver last acted.
     */
    lateinit var setupRunner: com.applehat.twiistoff.pump.SetupRunner
        private set
    val setupProgress: com.applehat.twiistoff.pump.SetupProgress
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
        pumpSettings = com.applehat.twiistoff.pump.SettingsStore(this)
        pumpLink = PumpLink(bleManager, pumpHistory)
        setupRunner = com.applehat.twiistoff.pump.SetupRunner(bleManager, pumpLink, pumpSettings)
        if (BuildConfig.DEBUG) {
            restBridge = RestBridge(bleManager, pumpLink, pumpHistory, setupRunner).also { it.start() }
        }
        Timber.i("TwiistOff ${BuildConfig.VERSION_NAME} started; bench use only, never connect to a person")
    }
}


