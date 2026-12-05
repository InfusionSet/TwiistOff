package com.infusionset.twiistoff.ble

/**
 * ATT MTU policy for the pump command channel.
 *
 * The pump needs **ATT MTU 247** before it will accept the arm write and start streaming sealed
 * frames: at the default MTU (23) or any smaller negotiated value the arm byte is ignored and no
 * status frames arrive. The app requests 247 inside `PumpLink.arm`, and the debug bridge exposes
 * `POST /mtu?value=247` for scripts (see docs/using/rest-api.md).
 *
 * This object holds the decision as pure code so it is unit-tested: a silent change from 247 would
 * otherwise surface only as "the pump does not answer".
 */
object MtuPolicy {

    /** The only MTU the pump command channel works with (verified bench value). */
    const val REQUIRED = 247

    /** ATT notification/write header overhead: payload = MTU - 3. */
    const val ATT_OVERHEAD = 3

    /**
     * Null when [granted] is usable for the command channel, else a clear operator-facing reason.
     * [granted] is null when the MTU request itself failed (e.g. not connected).
     */
    fun grantedErrorMessage(granted: Int?): String? = when {
        granted == null ->
            "MTU request failed: no granted value (is the link connected?). The pump command " +
                "channel requires MTU $REQUIRED; connect, then retry."
        granted != REQUIRED ->
            "granted MTU $granted, but the pump command channel requires MTU $REQUIRED. " +
                "At MTU $granted the arm write is ignored and the pump never streams. " +
                "Request MTU $REQUIRED first (POST /mtu?value=$REQUIRED or the Device tab button)."
        else -> null
    }

    /** One-line status, e.g. "MTU 247 (required: 247)". */
    fun describe(granted: Int?): String =
        if (granted == null) "MTU unknown (not connected or not requested)" else "MTU $granted (required: $REQUIRED)"

    /** Whether [granted] is enough for the command channel. */
    fun isUsable(granted: Int?): Boolean = granted == REQUIRED

    /**
     * The MTU to use when an MTU request on a link has **failed**, given the value an earlier request already
     * negotiated on the same link ([alreadyNegotiated], null if none). Returns that value when it equals
     * [requested], else null (the failure stands).
     *
     * Why: the ATT MTU exchange happens once per connection. Android 12+ answers a repeat request from its cache,
     * but Android 11 and older send it to the pump again, and the pump rejects it (GATT status 4,
     * `GATT_INVALID_PDU`). So on Android 11 the second request (e.g. the one inside arm, after the Device tab
     * already set 247) fails even though the link is at 247.
     *
     * The same refusal comes on a link this connection object never negotiated: after a disconnect Android can
     * keep the physical link (and its MTU) and hand it to the next connect, which then gets GATT status 4 on
     * its first request. A [gattStatus] of 4 therefore also keeps [requested]; the arm that follows proves
     * it (at a smaller MTU the pump ignores the arm, and the arm fails).
     */
    fun afterFailedRequest(requested: Int, alreadyNegotiated: Int?, gattStatus: Int? = null): Int? =
        alreadyNegotiated?.takeIf { it == requested } ?: requested.takeIf { gattStatus == GATT_INVALID_PDU }

    /** GATT status the pump answers a repeat MTU exchange on one link with. */
    const val GATT_INVALID_PDU = 4
}
