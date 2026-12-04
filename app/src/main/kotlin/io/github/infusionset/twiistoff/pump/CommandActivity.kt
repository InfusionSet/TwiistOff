package io.github.infusionset.twiistoff.pump

import io.github.infusionset.twiistoff.protocol.ProtocolStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the app is sending to the pump right now, what the last command did, and why the last one failed.
 *
 * Every pump command goes through [PumpLink], whether the phone or REST asked for it, so this one tracker
 * feeds the activity line under the bottom buttons, the failure alert, and `GET /pump/activity`.
 * Pure Kotlin (clock injectable), unit-tested.
 */
class CommandActivity(private val clock: () -> Long = System::currentTimeMillis) {

    enum class Result(val label: String, val failure: Boolean) {
        RUNNING("sent, waiting for the pump", false),
        ACCEPTED("accepted", false),
        ANSWERED("answered", false),
        REFUSED("refused", true),
        NO_ANSWER("no answer", true),
        NOT_SENT("not sent", true),
        DONE("done", false),
        FAILED("failed", true),
    }

    /** One command (or a re-arm) on the activity line. */
    data class Entry(
        val id: Long,
        /** e.g. "startBasal"; "re-arm" for a same-link re-arm. */
        val name: String,
        val opcode: Int?,
        val result: Result,
        /** Plain words: what happened, or why it failed. */
        val detail: String = "",
        val startedAtMs: Long,
        val finishedAtMs: Long? = null,
    ) {
        /** "startBasal 0x8100: sent, waiting for the pump" / "startBasal 0x8100: refused: …". */
        val text: String
            get() = buildString {
                append(name)
                opcode?.let { append(" 0x%04X".format(it)) }
                append(": ").append(result.label)
                if (detail.isNotBlank() && result != Result.RUNNING) append(": ").append(detail)
            }
    }

    enum class AlertKind { NACK, NO_ANSWER, NOT_SENT, APP, REARM }

    /** A failure shown as an alert, in plain words. */
    data class Alert(
        val id: Long,
        val kind: AlertKind,
        /** Short title, e.g. "Pump refused startBasal". */
        val title: String,
        /** Why, in plain words, and what to do next. */
        val plain: String,
        /** For a refusal: "Pump rejected the command. (5101)" (the decimal code, for support calls). */
        val pumpMessage: String? = null,
        /** The technical line (NACK description, outcome summary, gate text). */
        val technical: String = "",
        /** The app action it belongs to (e.g. "basal"), when known. */
        val action: String? = null,
        val atMs: Long,
    )

    data class Snapshot(
        val running: List<Entry>,
        val last: Entry?,
        val recent: List<Entry>,
        val alert: Alert?,
    )

    private var nextId = 1L
    private val lock = Any()
    private val _running = MutableStateFlow<List<Entry>>(emptyList())
    private val _recent = MutableStateFlow<List<Entry>>(emptyList())
    private val _alert = MutableStateFlow<Alert?>(null)

    val running: StateFlow<List<Entry>> = _running.asStateFlow()

    /** Finished entries, newest last (at most [RECENT_MAX]). */
    val recent: StateFlow<List<Entry>> = _recent.asStateFlow()

    /** The failure to show now; null when none (or dismissed). */
    val alert: StateFlow<Alert?> = _alert.asStateFlow()

    fun snapshot(): Snapshot = Snapshot(_running.value, _recent.value.lastOrNull(), _recent.value, _alert.value)

    /** A command (or re-arm) starts; returns its id for [end]. */
    fun begin(name: String, opcode: Int?, detail: String = ""): Long = synchronized(lock) {
        val id = nextId++
        _running.value = _running.value + Entry(id, name, opcode, Result.RUNNING, detail, clock())
        id
    }

    /** The entry [id] finished with [result]. */
    fun end(id: Long, result: Result, detail: String = "") = synchronized(lock) {
        val e = _running.value.firstOrNull { it.id == id } ?: return@synchronized
        _running.value = _running.value.filterNot { it.id == id }
        _recent.value = (_recent.value + e.copy(result = result, detail = detail, finishedAtMs = clock())).takeLast(RECENT_MAX)
    }

    /** A finished event with no running phase (an app-side refusal, a dropped re-arm trigger). */
    fun note(name: String, opcode: Int?, result: Result, detail: String) {
        end(begin(name, opcode), result, detail)
    }

    /** A failure the pump side saw (refusal, no answer, held): raise the alert. */
    fun raise(kind: AlertKind, title: String, plain: String, technical: String, pumpMessage: String? = null) = synchronized(lock) {
        _alert.value = Alert(nextId++, kind, title, plain, pumpMessage, technical, null, clock())
    }

    /**
     * An app action failed ([action], [message] as the action reports it). When a pump-side alert was
     * raised for it moments ago (a refusal, no answer, a held path), that alert takes the action's name
     * instead of a second alert. Otherwise this is an app-side refusal (a gate, a missing value): its own alert.
     */
    fun actionFailed(action: String, message: String) = synchronized(lock) {
        val cur = _alert.value
        val now = clock()
        if (cur != null && cur.action == null && cur.kind != AlertKind.APP && now - cur.atMs in 0..CLAIM_WINDOW_MS) {
            _alert.value = cur.copy(action = action)
            return@synchronized
        }
        _alert.value = Alert(
            nextId++, AlertKind.APP, "${actionTitle(action)} was not done", FailureText.appRefusal(message),
            technical = message, action = action, atMs = now,
        )
        note(action, null, Result.NOT_SENT, message)
    }

    /** The operator closed the alert [id] (a newer alert stays). */
    fun dismiss(id: Long) = synchronized(lock) {
        if (_alert.value?.id == id) _alert.value = null
    }

    /** The one line under the bottom buttons. */
    fun line(nowMs: Long = clock()): String = lineFor(_running.value, _recent.value.lastOrNull(), nowMs)

    companion object {
        const val RECENT_MAX = 30

        /** A pump-side alert this recent is the one an app action's failure belongs to. */
        const val CLAIM_WINDOW_MS = 3_000L

        /** How long the last result stays on the line before it shows as "idle". */
        const val LAST_SHOWN_MS = 8_000L

        fun lineFor(running: List<Entry>, last: Entry?, nowMs: Long): String = when {
            running.isNotEmpty() -> running.joinToString(" · ") { it.text }
            last == null -> "No command running"
            nowMs - (last.finishedAtMs ?: last.startedAtMs) < LAST_SHOWN_MS -> last.text
            else -> "No command running · last: " + last.text + " (" + ago(nowMs - (last.finishedAtMs ?: last.startedAtMs)) + ")"
        }

        private fun ago(ms: Long): String = when {
            ms < 60_000 -> "${ms / 1000} s ago"
            ms < 3_600_000 -> "${ms / 60_000} min ago"
            else -> "${ms / 3_600_000} h ago"
        }

        /** "basal" -> "Basal"; "alarm-reset" -> "Alarm reset". */
        fun actionTitle(action: String): String =
            action.replace('-', ' ').replaceFirstChar { it.uppercase() }

        /** Display name of an opcode ("startBasal"), or "0x8100" when it has none. */
        fun opcodeName(opcode: Int): String = ProtocolStatus.opcodeName(opcode)
    }
}

/**
 * Failure reasons in plain words. The pump's own refusal message ("Pump rejected the command. (5101)")
 * goes alongside, with the code in decimal, so a user can read it out to support as it is.
 */
object FailureText {

    /** The pump's own wording for a refusal, code in decimal. */
    fun pumpMessage(code: Int): String = "Pump rejected the command. ($code)"

    /** What a NACK code means, in plain words, with what to do next. */
    fun nackPlain(code: Int?, payload: ByteArray? = null): String = when (code) {
        null -> "The pump refused the command (no reason given)."
        0x13ED -> "The pump does not allow this command in its current state (for example delivery limits while " +
            "basal runs, or a fill outside a cassette change). Change the pump's state first; sending it again " +
            "as it is will not help."
        0x13EE -> "A value is outside the pump's limits." + rangeDetail(payload) + " Correct the value."
        0x1403 -> "The command had the wrong length for this pump (an app problem). Nothing was changed."
        0x13F4 -> "The therapy number did not match the pump's (the app's count was out of step). The app has " +
            "taken the pump's next number; nothing was resent."
        0x13F5 -> "The therapy number was already used. Nothing was resent; check the pump before sending again."
        0x13F7 -> "The pump is in fail-safe mode. Clear the alarm first (alarm reset or a battery change)."
        0x13F2 -> "The pump is busy. Wait a moment, then try again."
        0x13F3 -> "The pump had already acknowledged this."
        0x13EC -> "The pump timed out on this command."
        0x13FB -> "This command is not valid for the pump's current mode or firmware."
        0x13FC -> "The pump log record asked for is outside the pump's log."
        0x1408 -> "The pump's battery is too low for this."
        else -> "The pump refused the command: " + (ProtocolStatus.NACK_CODES_BY_RAW[code] ?: "unknown reason") + "."
    }

    /** For `0x13EE`: debugValue1 is the value sent, debugValue3 the limit (when the payload carries them). */
    private fun rangeDetail(payload: ByteArray?): String {
        if (payload == null || payload.size < 18) return ""
        fun u32(i: Int) = (payload[i].toLong() and 0xFF) or ((payload[i + 1].toLong() and 0xFF) shl 8) or
            ((payload[i + 2].toLong() and 0xFF) shl 16) or ((payload[i + 3].toLong() and 0xFF) shl 24)
        return " (value sent ${u32(6)}, limit ${u32(14)})"
    }

    /** A command with no answer: it may or may not have run, and it was not resent. */
    fun noAnswer(name: String, therapy: Boolean): String =
        if (therapy) {
            "No answer from the pump to $name. It may or may not have run this; it was not resent. " +
                "Check the pump's status and log before sending it again."
        } else {
            "No answer from the pump to $name."
        }

    /** An app-side refusal (a gate, a held path, a missing value), as the app states it. */
    fun appRefusal(message: String): String {
        val m = message.removePrefix("not sent: ").trim()
        return m.replaceFirstChar { it.uppercase() } + if (m.endsWith(".")) "" else "."
    }
}
