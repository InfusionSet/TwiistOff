package io.github.infusionset.twiistoff.pump

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Local store of decoded pump status samples.
 *
 * This is history we can always capture: every `pumpStatus` broadcast is decoded (state, alarms,
 * alerts, notices, battery, self-test, priming, therapy-event id) and persisted. It gives a durable
 * record of pump behaviour across connects/disconnects even while the pump's own event-log read
 * (0x0502) is unavailable. See docs/driver/index.md for the field map.
 */
class PumpHistoryStore(context: Context) : SQLiteOpenHelper(context, NAME, null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE pump_events (
                event_id INTEGER PRIMARY KEY,
                type INTEGER NOT NULL,
                timestamp INTEGER NOT NULL,
                time_offset INTEGER NOT NULL,
                reset_count INTEGER NOT NULL,
                size INTEGER NOT NULL,
                data BLOB NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE status_samples (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                time_ms INTEGER NOT NULL,
                pump_state INTEGER,
                alarm_bits INTEGER,
                alarm_code INTEGER,
                alert_bits INTEGER,
                notice_bits INTEGER,
                battery INTEGER,
                self_test INTEGER,
                priming INTEGER,
                therapy_event INTEGER,
                token INTEGER
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_status_time ON status_samples(time_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS status_samples")
        onCreate(db)
    }

    fun insert(s: Sample) {
        val v = ContentValues().apply {
            put("time_ms", s.timeMs)
            put("pump_state", s.pumpState)
            put("alarm_bits", s.alarmBits)
            put("alarm_code", s.alarmCode)
            put("alert_bits", s.alertBits)
            put("notice_bits", s.noticeBits)
            put("battery", s.battery)
            put("self_test", s.selfTest)
            put("priming", s.priming)
            put("therapy_event", s.therapyEvent)
            put("token", s.token)
        }
        writableDatabase.insert("status_samples", null, v)
    }

    /** Most recent [limit] samples, newest first. */
    fun recent(limit: Int = 200): List<Sample> {
        val out = mutableListOf<Sample>()
        readableDatabase.query(
            "status_samples", null, null, null, null, null, "time_ms DESC", limit.toString(),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Sample(
                        timeMs = c.getLong(c.getColumnIndexOrThrow("time_ms")),
                        pumpState = c.getInt(c.getColumnIndexOrThrow("pump_state")),
                        alarmBits = c.getInt(c.getColumnIndexOrThrow("alarm_bits")),
                        alarmCode = c.getInt(c.getColumnIndexOrThrow("alarm_code")),
                        alertBits = c.getInt(c.getColumnIndexOrThrow("alert_bits")),
                        noticeBits = c.getInt(c.getColumnIndexOrThrow("notice_bits")),
                        battery = c.getInt(c.getColumnIndexOrThrow("battery")),
                        selfTest = c.getInt(c.getColumnIndexOrThrow("self_test")),
                        priming = c.getInt(c.getColumnIndexOrThrow("priming")),
                        therapyEvent = c.getInt(c.getColumnIndexOrThrow("therapy_event")),
                        token = c.getInt(c.getColumnIndexOrThrow("token")),
                    ),
                )
            }
        }
        return out
    }

    /** Store pump log records (dedup by event id). */
    fun insertEvents(events: List<PumpEventRow>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            events.forEach { e ->
                val v = ContentValues().apply {
                    put("event_id", e.eventId)
                    put("type", e.type)
                    put("timestamp", e.timestamp)
                    put("time_offset", e.timeOffsetMinutes)
                    put("reset_count", e.resetCount)
                    put("size", e.data.size)
                    put("data", e.data)
                }
                db.insertWithOnConflict("pump_events", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Newest-first cached pump events. */
    fun recentEvents(limit: Int = 200): List<PumpEventRow> {
        val out = mutableListOf<PumpEventRow>()
        readableDatabase.query(
            "pump_events", null, null, null, null, null, "event_id DESC", limit.toString(),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    PumpEventRow(
                        eventId = c.getLong(c.getColumnIndexOrThrow("event_id")),
                        type = c.getInt(c.getColumnIndexOrThrow("type")),
                        timestamp = c.getLong(c.getColumnIndexOrThrow("timestamp")),
                        timeOffsetMinutes = c.getInt(c.getColumnIndexOrThrow("time_offset")),
                        resetCount = c.getInt(c.getColumnIndexOrThrow("reset_count")),
                        data = c.getBlob(c.getColumnIndexOrThrow("data")) ?: ByteArray(0),
                    ),
                )
            }
        }
        return out
    }

    data class PumpEventRow(
        val eventId: Long,
        val type: Int,
        val timestamp: Long,
        val timeOffsetMinutes: Int,
        val resetCount: Int,
        val data: ByteArray,
    )

    fun count(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM status_samples", null).use {
        if (it.moveToFirst()) it.getInt(0) else 0
    }

    data class Sample(
        val timeMs: Long,
        val pumpState: Int,
        val alarmBits: Int,
        val alarmCode: Int,
        val alertBits: Int,
        val noticeBits: Int,
        val battery: Int,
        val selfTest: Int,
        val priming: Int,
        val therapyEvent: Int,
        val token: Int,
    )

    companion object {
        const val NAME = "pump_history.db"
        const val VERSION = 2
    }
}
