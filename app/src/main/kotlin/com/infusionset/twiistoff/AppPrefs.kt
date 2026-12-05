package com.infusionset.twiistoff

import android.content.Context

/** Small typed wrapper over the app's SharedPreferences. */
class AppPrefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var disclaimerAccepted: Boolean
        get() = sp.getBoolean(KEY_ACCEPTED, false)
        set(v) = sp.edit().putBoolean(KEY_ACCEPTED, v).apply()

    /** Last pump PIN (passkey) the operator entered. Bench-device label PIN, stored locally only. */
    var lastPin: String
        get() = sp.getString(KEY_PIN, "") ?: ""
        set(v) = sp.edit().putString(KEY_PIN, v).apply()

    /** LTSS (hex) for the bench pump; stored locally only, never transmitted. */
    var ltss: String
        get() = sp.getString(KEY_LTSS, "") ?: ""
        set(v) = sp.edit().putString(KEY_LTSS, v).apply()

    /**
     * Cloud-issued replacement / provisioning blob (uppercase hex, 608-610 bytes) imported by the
     * operator from their own registration. Stored locally only, never transmitted, never logged.
     * Saving it does NOT write it to the pump; the write is a separate two-step confirm.
     */
    var replacementBlobHex: String
        get() = sp.getString(KEY_BLOB, "") ?: ""
        set(v) = sp.edit().putString(KEY_BLOB, v).apply()

    /** When true, TwiistOff answers Android's passkey request itself; when false, the system dialog is used. */
    var inAppPasskey: Boolean
        get() = sp.getBoolean(KEY_INAPP_PASSKEY, true)
        set(v) = sp.edit().putBoolean(KEY_INAPP_PASSKEY, v).apply()

    /**
     * The pump this app last armed: its Bluetooth address (the bonded identity address) and advertised
     * name. Stored locally next to the key, set on every successful arm; the start-up reconnect uses it.
     * Blank when no pump is remembered ("Forget this pump" clears it).
     */
    var lastPumpAddress: String
        get() = sp.getString(KEY_PUMP_ADDRESS, "") ?: ""
        set(v) = sp.edit().putString(KEY_PUMP_ADDRESS, v).apply()

    var lastPumpName: String
        get() = sp.getString(KEY_PUMP_NAME, "") ?: ""
        set(v) = sp.edit().putString(KEY_PUMP_NAME, v).apply()

    /** Remember the pump that was just armed (blank values are ignored). */
    fun rememberPump(address: String?, name: String?) {
        val a = address?.trim().orEmpty()
        if (a.isEmpty()) return
        sp.edit().putString(KEY_PUMP_ADDRESS, a).putString(KEY_PUMP_NAME, name?.trim().orEmpty()).apply()
    }

    /** Forget the remembered pump (the key and the Android bond stay). */
    fun forgetPump() {
        sp.edit().remove(KEY_PUMP_ADDRESS).remove(KEY_PUMP_NAME).apply()
    }

    /**
     * True once the app has checked, at a start-up, for a bonded pump to adopt as remembered (a key
     * stored before pumps were remembered). Checked once only, so "Forget this pump" stays forgotten.
     */
    var pumpAdoptionChecked: Boolean
        get() = sp.getBoolean(KEY_PUMP_ADOPTION, false)
        set(v) = sp.edit().putBoolean(KEY_PUMP_ADOPTION, v).apply()

    /**
     * Reconnect and re-arm the remembered pump when the app starts (on by default). Setting it (either way)
     * clears [autoReconnectOffReason]; [turnOffAutoReconnect] sets both.
     */
    var autoReconnect: Boolean
        get() = sp.getBoolean(KEY_AUTO_RECONNECT, true)
        set(v) = sp.edit().putBoolean(KEY_AUTO_RECONNECT, v).remove(KEY_AUTO_RECONNECT_OFF_REASON).apply()

    /** Why the start-up reconnect turned itself off (the pump did not match the stored session); blank otherwise. */
    val autoReconnectOffReason: String
        get() = sp.getString(KEY_AUTO_RECONNECT_OFF_REASON, "") ?: ""

    /** The app turns the start-up reconnect off by itself, keeping the reason for the banner. */
    fun turnOffAutoReconnect(reason: String) {
        sp.edit().putBoolean(KEY_AUTO_RECONNECT, false).putString(KEY_AUTO_RECONNECT_OFF_REASON, reason).apply()
    }

    /** True once the first-run permissions prompt was shown; the Connect page keeps a card while any is missing. */
    var permissionsPromptShown: Boolean
        get() = sp.getBoolean(KEY_PERMISSIONS_PROMPT, false)
        set(v) = sp.edit().putBoolean(KEY_PERMISSIONS_PROMPT, v).apply()

    companion object {
        const val NAME = "twiistoff"
        private const val KEY_PERMISSIONS_PROMPT = "permissions_prompt_shown_v1"
        private const val KEY_PUMP_ADDRESS = "last_pump_address"
        private const val KEY_PUMP_NAME = "last_pump_name"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_PUMP_ADOPTION = "pump_adoption_checked"
        private const val KEY_AUTO_RECONNECT_OFF_REASON = "auto_reconnect_off_reason"
        private const val KEY_ACCEPTED = "disclaimer_accepted_v1"
        private const val KEY_PIN = "last_pin"
        private const val KEY_INAPP_PASSKEY = "inapp_passkey"
        private const val KEY_LTSS = "ltss"
        private const val KEY_BLOB = "replacement_blob_hex"
    }
}
