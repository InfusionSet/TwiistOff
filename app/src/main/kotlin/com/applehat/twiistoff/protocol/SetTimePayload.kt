package com.applehat.twiistoff.protocol

import java.time.Instant
import java.util.TimeZone

/**
 * `setTime` (0x800B) payload: a **Therapy** command whose value is
 * `u32 LE seconds since 2008-01-01 UTC || i16 LE timezone offset minutes`, i.e. a **6-byte value**
 * (8-byte payload once the send path prepends the 2-byte therapy number).
 *
 * Verified against observed frames:
 *
 * ```
 * 1c000000 03000000 800b 0a0e 320b9223 98fe f71b9ca6 25846980 ff31
 *                                ^^^^^^^^^^ time   ^^^^ offset = -360
 *                       ^^^^ therapy number
 * ```
 *
 * The audit's `tools/scratch/settime.py` helper only built the 4-byte time field; sending that (or a
 * 4-byte Simple payload) is refused by the pump with NACK `0x1403 invalid message length` — measured
 * live on 2026-11-30. A wrong pump clock skews every logged history timestamp, reminder and
 * scheduling decision, so `PumpLink.setTime` verifies the result against the next `pumpStatus`
 * (payload bytes 8-11) instead of trusting the acknowledgement alone.
 */
object SetTimePayload {

    /** Opcode of `setTime` (Therapy family: the therapy number is prepended by the send path). */
    const val OPCODE = 0x800B

    /** 2008-01-01T00:00:00Z as Unix seconds: 38 years including 9 leap days. */
    const val EPOCH_2008_SECONDS: Long = 1_199_145_600L

    /** Value bytes written after the therapy-number prefix: u32 UTC + i16 offset. */
    const val VALUE_BYTES = 6

    /** The pump's UTC time in seconds since 2008-01-01 for a host wall clock in milliseconds. */
    fun hostMillisToPumpSeconds(nowMs: Long): Long = (nowMs / 1000L) - EPOCH_2008_SECONDS

    /** The host's current timezone offset in minutes (e.g. -360 for US Central in winter). */
    fun hostOffsetMinutes(nowMs: Long = System.currentTimeMillis()): Int =
        TimeZone.getDefault().getOffset(nowMs) / 60_000

    /** 6-byte value: `u32 LE pump seconds || i16 LE timezone offset minutes`. */
    fun buildValue(pumpSeconds: Long, timeZoneOffsetMinutes: Int): ByteArray {
        val v = pumpSeconds and 0xFFFFFFFFL
        val off = timeZoneOffsetMinutes and 0xFFFF
        return byteArrayOf(
            (v and 0xFF).toByte(),
            ((v shr 8) and 0xFF).toByte(),
            ((v shr 16) and 0xFF).toByte(),
            ((v shr 24) and 0xFF).toByte(),
            (off and 0xFF).toByte(),
            ((off shr 8) and 0xFF).toByte(),
        )
    }

    /** 6-byte value for [nowMs] (host wall clock, UTC) and the host's current zone offset. */
    fun build(
        nowMs: Long = System.currentTimeMillis(),
        timeZoneOffsetMinutes: Int = hostOffsetMinutes(nowMs),
    ): ByteArray = buildValue(hostMillisToPumpSeconds(nowMs), timeZoneOffsetMinutes)

    /** Decode the pump-epoch u32 from the first 4 value bytes; null when short. */
    fun decode(payload: ByteArray): Long? {
        if (payload.size < 4) return null
        return (payload[0].toLong() and 0xFF) or ((payload[1].toLong() and 0xFF) shl 8) or
            ((payload[2].toLong() and 0xFF) shl 16) or ((payload[3].toLong() and 0xFF) shl 24)
    }

    /** Decode the signed timezone offset minutes from value bytes 4..5; null when short. */
    fun decodeOffsetMinutes(payload: ByteArray): Int? {
        if (payload.size < VALUE_BYTES) return null
        val u = (payload[4].toInt() and 0xFF) or ((payload[5].toInt() and 0xFF) shl 8)
        return u.toShort().toInt()
    }

    /** Decode the pump-epoch u32 out of a `pumpStatus` payload: bytes 8-11 (`currentTimeDate_UTC`). */
    fun fromPumpStatus(statusPayload: ByteArray): Long? {
        if (statusPayload.size < 12) return null
        return decode(statusPayload.copyOfRange(8, 12))
    }

    /** Decode the pump's timezone offset (i16 LE) out of a `pumpStatus` payload: bytes 84-85. */
    fun offsetFromPumpStatus(statusPayload: ByteArray): Int? {
        if (statusPayload.size < 86) return null
        val u = (statusPayload[84].toInt() and 0xFF) or ((statusPayload[85].toInt() and 0xFF) shl 8)
        return u.toShort().toInt()
    }

    /** Human-readable UTC ISO-8601 for a pump-epoch value, e.g. `2026-11-30T22:42:22Z`. */
    fun utcIso(pumpSeconds: Long): String =
        Instant.ofEpochSecond(pumpSeconds + EPOCH_2008_SECONDS).toString()
}
