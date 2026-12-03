package com.applehat.twiistoff.pump

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * App-tracked progress for the post-pairing setup stages, shared by the Setup screen and the REST
 * bridge so both drivers see and update the same state. Pure Kotlin (no Android imports).
 *
 * These flags exist because several stages are not directly observable in `pumpStatus`:
 * the pump does not say "a fill was declared by this app", "prime was started", or "stop prime was
 * sent". The observable counterparts (self-test %, priming status, basal rate, cassette volume) live
 * in `PumpLink.State` and are combined into [PairingFlow.Input] by [SetupRunner].
 */
class SetupProgress {

    data class Progress(
        /** Detected registration state from the stored-blob probe (read-only). */
        val registrationState: PairingFlow.RegistrationState = PairingFlow.RegistrationState.UNKNOWN,
        /** The operator explicitly decided the registration step (skip when registered / confirm official app). */
        val registrationAcknowledged: Boolean = false,
        /** 0x8003 fill volume declared this session, 0.01 U; null until sent. */
        val fillDeclaredUe2: Int? = null,
        /** 0x8900 startCassettePrime was accepted this session. */
        val primingStarted: Boolean = false,
        /** 0x8901 stopPrime was accepted this session. */
        val primingStopped: Boolean = false,
        /** 0x8902 primeComplete was sent (operator confirmed drops formed). */
        val primeCompleted: Boolean = false,
        /** 0x8100 startBasal was accepted this session. */
        val basalStartSent: Boolean = false,
        /** Optional cannula fill started/stopped/skipped this session. */
        val cannulaFillHandled: Boolean = false,
        /** Last verifyTherapySettings attempt answered 00 (settings-mismatch detour shown by the wizard). */
        val therapyVerifyMismatch: Boolean = false,
        /** Last stage action executed, e.g. "FILL" or "BASAL". */
        val lastAction: String? = null,
        /** Which driver executed it: "ui" or "rest" (so the operator can see what is in effect). */
        val lastSource: String? = null,
        /** Last result text (or failure reason). */
        val lastResult: String? = null,
        val lastAtMs: Long = 0L,
    )

    private val _state = MutableStateFlow(Progress())
    val state: StateFlow<Progress> = _state.asStateFlow()

    /** Apply a stage result and record which driver/source caused it. */
    fun record(
        source: String,
        action: String,
        result: String,
        mutate: (Progress) -> Progress = { it },
    ) {
        _state.value = mutate(_state.value).copy(
            lastAction = action,
            lastSource = source,
            lastResult = result,
            lastAtMs = System.currentTimeMillis(),
        )
    }

    /** Clear every app-tracked flag (a new link: connect or disconnect resets the whole story). */
    fun reset(reason: String = "session reset") {
        _state.value = Progress(lastAction = "RESET", lastSource = "system", lastResult = reason, lastAtMs = System.currentTimeMillis())
    }

    /**
     * Clear only the post-arm stage flags (fill / prime / basal / cannula / verify), keeping the
     * pre-arm decisions — the detected registration state and the operator's registration
     * acknowledgement — that ARM itself requires.
     *
     * Arming must not call [reset]: that wipes `registrationAcknowledged`, and every stage after a
     * successful arm would report "blocked by earlier stage REGISTRATION".
     */
    fun resetAfterArm(reason: String = "armed") {
        val keep = _state.value
        _state.value = Progress(
            registrationState = keep.registrationState,
            registrationAcknowledged = keep.registrationAcknowledged,
            lastAction = "RESET",
            lastSource = "system",
            lastResult = reason,
            lastAtMs = System.currentTimeMillis(),
        )
    }
}
