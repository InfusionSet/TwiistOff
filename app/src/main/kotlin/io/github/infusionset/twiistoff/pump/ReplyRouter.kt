package io.github.infusionset.twiistoff.pump

import io.github.infusionset.twiistoff.protocol.TwiistChannel
import io.github.infusionset.twiistoff.pump.observe.FrameClassifier
import io.github.infusionset.twiistoff.pump.observe.FrameKind
import io.github.infusionset.twiistoff.pump.observe.InFlightRequest
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout

/**
 * Hands each command exactly its own reply.
 *
 * Every non-push frame the pump sends is queued here. A command takes from the queue only a frame that
 * [FrameClassifier] calls a reply to it: `opcode == request | 0x80` with the request `seq` echoed, or a
 * `0xFF80` NACK that names the request opcode and echoes the request `seq`. Anything else (a late answer
 * to an earlier command, a stray NACK, a frame from another session) is dropped and reported through
 * [onDropped]; it can never be returned as the reply to a later command.
 *
 * Callers serialise commands (PumpLink's command mutex), so at most one request is waiting at a time.
 */
internal class ReplyRouter(private val onDropped: (TwiistChannel.Frame, String) -> Unit) {

    private val queue = Channel<TwiistChannel.Frame>(Channel.UNLIMITED)

    /** Queue a decrypted non-push frame (called from the notification handler). */
    fun offer(frame: TwiistChannel.Frame) {
        queue.trySend(frame)
    }

    /**
     * Drop everything queued before a new request is sent: none of it can answer a request that has
     * not been sent yet. Returns how many frames were dropped.
     */
    fun dropStale(next: InFlightRequest): Int {
        var n = 0
        while (true) {
            val f = queue.tryReceive().getOrNull() ?: break
            n++
            onDropped(f, "queued before 0x%04X seq %d was sent (not its reply)".format(next.opcode, next.seq))
        }
        return n
    }

    /** Wait up to [timeoutMs] for the reply to [request]; non-matching frames are dropped meanwhile. */
    suspend fun awaitReply(request: InFlightRequest, timeoutMs: Long): TwiistChannel.Frame =
        withTimeout(timeoutMs) {
            var f = queue.receive()
            while (!isReplyTo(f, request)) {
                onDropped(f, mismatch(f, request))
                f = queue.receive()
            }
            f
        }

    /**
     * Non-blocking: the reply to [request] if one is queued now (a late answer after a timeout), else
     * null. Non-matching frames taken off the queue on the way are dropped.
     */
    fun pollReply(request: InFlightRequest): TwiistChannel.Frame? {
        while (true) {
            val f = queue.tryReceive().getOrNull() ?: return null
            if (isReplyTo(f, request)) return f
            onDropped(f, mismatch(f, request))
        }
    }

    /** Session boundary: discard everything queued. Returns how many frames were discarded. */
    fun clear(): Int {
        var n = 0
        while (queue.tryReceive().isSuccess) n++
        return n
    }

    companion object {
        fun isReplyTo(f: TwiistChannel.Frame, request: InFlightRequest): Boolean =
            when (FrameClassifier.classify(f.opcode, f.seq, f.payload, request)) {
                FrameKind.RESPONSE, FrameKind.NACK -> true
                else -> false
            }

        fun mismatch(f: TwiistChannel.Frame, request: InFlightRequest): String {
            val what = if (f.opcode == FrameClassifier.NACK_OPCODE) {
                "NACK naming 0x%04X".format(FrameClassifier.nackRequestOpcode(f.payload) ?: 0)
            } else {
                "0x%04X".format(f.opcode)
            }
            return "%s seq %d is not the reply to 0x%04X seq %d (expected 0x%04X or a NACK naming it, seq %d)".format(
                what, f.seq, request.opcode, request.seq,
                FrameClassifier.expectedResponseOpcode(request.opcode), request.seq,
            )
        }
    }
}
