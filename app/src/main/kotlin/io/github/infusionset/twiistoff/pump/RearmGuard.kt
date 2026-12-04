package io.github.infusionset.twiistoff.pump

/**
 * Single-flight bookkeeping for re-arming on the existing link. Pure; [PumpLink] runs the arms.
 *
 * After a pump restart the status stream keeps decrypting under the old session, but commands are not
 * answered until the session is re-armed on the same link. Re-arming more than once for one restart can
 * itself leave a session that answers nothing while status still decodes (seen on the bench: three arms
 * after one restart, then no command answered). So:
 *
 * - **One re-arm per restart.** A trigger while a re-arm is running is dropped; a restart trigger for a
 *   restart already re-armed (same `resetCount`) is dropped; a re-key notification after the restart was
 *   re-armed is dropped. Every drop is logged by the caller.
 * - **Prove the path.** After a re-arm one read-only command must be answered. A command left unanswered
 *   means the path is not proven: **one extra re-arm**, by itself. If commands still go unanswered (or the
 *   arm itself fails twice), [Decision.GiveUp]: the app says so and stops re-arming on its own.
 * - An answered command restores the extra re-arm; a manual re-arm or a reconnect starts afresh.
 */
class RearmGuard {

    enum class Trigger(val label: String, val automatic: Boolean = true) {
        REBOOT("pump restart seen in the status"),
        REKEY("the pump announced a new session"),
        NO_RESTART_SEEN("alarm reset sent, but no restart seen"),
        UNANSWERED("a command went unanswered"),
        MANUAL("manual re-arm", automatic = false),
        RECONNECT("reconnect", automatic = false),
    }

    sealed class Decision {
        object Run : Decision() {
            override fun toString() = "Run"
        }

        /** Not run: [reason] says why (log it). Nothing changes. */
        data class Drop(val reason: String) : Decision()

        /** No more automatic re-arms: the command path is failed until a manual re-arm or a reconnect. */
        data class GiveUp(val reason: String) : Decision()
    }

    private var running: Trigger? = null

    /** The `resetCount` the session was last (re-)armed under; a restart trigger for it is a duplicate. */
    private var armedResetCount: Int? = null

    /** Whether an automatic restart re-arm has happened since the last manual arm / reconnect. */
    private var restartRearmed = false

    private var extraArmsUsed = 0

    /** The trigger of the re-arm running now, or null. */
    @get:Synchronized
    val runningTrigger: Trigger? get() = running

    /**
     * Ask to re-arm for [trigger]. [resetCount] is the restart count the trigger belongs to: the new
     * count for [Trigger.REBOOT], the current status's count (or null when none since the arm) otherwise.
     * On [Decision.Run] the caller must call [finished] when the arm (and its probe) is over.
     */
    @Synchronized
    fun request(trigger: Trigger, resetCount: Int?): Decision {
        running?.let { return Decision.Drop("a re-arm is already running (${it.label})") }
        when (trigger) {
            Trigger.REBOOT -> {
                if (resetCount != null && resetCount == armedResetCount) {
                    return Decision.Drop("this restart (resetCount $resetCount) was already re-armed")
                }
                extraArmsUsed = 0
                restartRearmed = true
            }
            Trigger.NO_RESTART_SEEN -> {
                // An alarm reset was sent and no restart was seen: nothing re-armed for it yet.
                extraArmsUsed = 0
                restartRearmed = true
            }
            Trigger.REKEY -> {
                val known = armedResetCount
                if (restartRearmed && known != null && (resetCount == null || resetCount == known)) {
                    return Decision.Drop(
                        "the session was already re-armed for this restart (resetCount $known); " +
                            "if commands go unanswered the app re-arms once more",
                    )
                }
                extraArmsUsed = 0
                restartRearmed = true
            }
            Trigger.UNANSWERED -> {
                if (extraArmsUsed >= MAX_EXTRA_ARMS) {
                    return Decision.GiveUp(
                        "the pump still does not answer commands after an extra re-arm; " +
                            "the app stops re-arming by itself - Reconnect, or re-arm with the stored key",
                    )
                }
                extraArmsUsed++
            }
            Trigger.MANUAL, Trigger.RECONNECT -> {
                extraArmsUsed = 0
                restartRearmed = false
            }
        }
        running = trigger
        return Decision.Run
    }

    /** The arm for the running trigger is over; [resetCountNow] is the status's count after it (if any). */
    @Synchronized
    fun finished(resetCountNow: Int?) {
        running = null
        if (resetCountNow != null) armedResetCount = resetCountNow
    }

    /** A command was answered: the path works, so the next unanswered command gets its extra re-arm again. */
    @Synchronized
    fun onAnswered() {
        extraArmsUsed = 0
    }

    /** A plain arm outside the guard (a first arm on Connect): remember the session's restart count. */
    @Synchronized
    fun onArmed(resetCountNow: Int?) {
        if (resetCountNow != null) armedResetCount = resetCountNow
    }

    companion object {
        /** Extra automatic re-arms after an unanswered command (or a failed arm), before giving up. */
        const val MAX_EXTRA_ARMS = 1
    }
}

/**
 * What a command left unanswered means for the command path. Pure; [PumpLink] applies it.
 *
 * An unanswered command on an armed session means the path is **not proven**, whatever answered before:
 * hold therapy and re-arm once ([Action.REARM], through [RearmGuard]). Not while the pump is expected to
 * restart, a re-arm already runs, or the app has given up ([Action.IGNORE]): those own the path.
 */
object UnansweredRule {
    enum class Action { IGNORE, HOLD, REARM }

    fun decide(armed: Boolean, path: CommandPath, rearmRunning: Boolean, autoRearm: Boolean): Action = when {
        !armed -> Action.IGNORE
        rearmRunning -> Action.IGNORE
        path == CommandPath.AWAITING_REBOOT || path == CommandPath.REBOOTED || path == CommandPath.REARMING ||
            path == CommandPath.REARM_FAILED -> Action.IGNORE
        !autoRearm -> Action.HOLD
        else -> Action.REARM
    }
}

/**
 * `alarmReset` (0x0D00) is sent **once** per alarm. The first one restarts the pump; a second one can only
 * land in the restart window (on the bench it came back with no answer). Once one was accepted (or its
 * answer was lost), another is refused until the pump's `resetCount` moves (the restart was seen) or
 * [HOLD_MS] passes with no restart. Pure; [PumpLink] checks it under its command lock.
 */
class AlarmResetGuard(private val holdMs: Long = HOLD_MS) {
    private var sentAtMs: Long? = null
    private var sentAtResetCount: Int? = null

    /** Why another `alarmReset` must not be sent now, or null when it may. */
    @Synchronized
    fun refusal(nowMs: Long, resetCount: Int?): String? {
        val at = sentAtMs ?: return null
        val ageMs = nowMs - at
        if (ageMs >= holdMs || ageMs < 0) return null
        val before = sentAtResetCount
        if (before != null && resetCount != null && resetCount != before) return null
        return "an alarm reset was already sent ${ageMs / 1000} s ago and the pump has not finished restarting; " +
            "it is sent once per alarm (the first one restarts the pump) - wait for the restart"
    }

    /** An `alarmReset` was accepted, or sent with its answer lost. */
    @Synchronized
    fun sent(nowMs: Long, resetCount: Int?) {
        sentAtMs = nowMs
        sentAtResetCount = resetCount
    }

    @Synchronized
    fun clear() {
        sentAtMs = null
        sentAtResetCount = null
    }

    companion object {
        /** How long a sent `alarmReset` blocks another one when no restart is seen. */
        const val HOLD_MS = 60_000L
    }
}
