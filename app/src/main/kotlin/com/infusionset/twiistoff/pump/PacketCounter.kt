package com.infusionset.twiistoff.pump

import java.util.concurrent.atomic.AtomicLong

/**
 * The packet counter of one encrypted session: the next packet number this app seals a frame with.
 *
 * Both directions share the counter space, so every frame the pump sends raises it past that frame's packet,
 * and every frame this app sends raises it past its own. Two frames sealed with the same packet number make
 * the pump drop the link.
 *
 * It lives here, not in [PumpLink.State], because the receive path and the send path run on different
 * threads: the status-push answers go out from their own coroutine while a command waits to be sent. When
 * the counter lived in the state flow, a receive handler that copied the whole state wrote back a stale
 * value after an answer had moved the counter on, and the next command reused the answer's packet number.
 * [raise] only ever moves the counter up, atomically, so no writer can take it back.
 */
class PacketCounter {
    private val next = AtomicLong(0)

    /** The packet number the next sealed frame uses. */
    fun current(): Long = next.get()

    /** Move the counter to at least [atLeast]; never down. Returns the counter after the call. */
    fun raise(atLeast: Long): Long = next.accumulateAndGet(atLeast) { cur, x -> maxOf(cur, x) }

    /** A new session starts from zero (the first frames of the session set it). */
    fun reset() = next.set(0)
}
