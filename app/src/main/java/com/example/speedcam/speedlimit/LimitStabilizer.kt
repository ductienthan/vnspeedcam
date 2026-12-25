package com.example.speedcam.speedlimit

/**
 * Stops the limit jumping when the map changes it for a few dozen metres, for example
 * a posted 90, then an untagged piece guessed as 50, then 90 again.
 * Pure logic, no Android.
 *
 * - A different posted limit is accepted after it has been seen for [postedConfirmM].
 * - A guess or "unknown" replaces a posted limit only after [dropPostedAfterM],
 *   so short gaps in the map keep the last sign.
 */
class LimitStabilizer(
    private val postedConfirmM: Double = 60.0,
    private val dropPostedAfterM: Double = 300.0,
    private val guessConfirmM: Double = 100.0,
) {
    private var current: SpeedLimit? = null
    private var pending: SpeedLimit? = null
    private var pendingM = 0.0

    /** Shows [limit] at once, for a limit the driver set. */
    fun set(limit: SpeedLimit?): SpeedLimit? {
        current = limit
        pending = null
        pendingM = 0.0
        return limit
    }

    /** [movedM] is the distance driven since the previous call. */
    fun update(seen: SpeedLimit?, movedM: Double): SpeedLimit? {
        val now = current
        if (seen == now) {
            pending = null
            pendingM = 0.0
            return now
        }
        // First limit of the trip: show it at once.
        if (now == null) {
            current = seen
            pending = null
            pendingM = 0.0
            return seen
        }
        val holdingSign = !now.estimated && (seen == null || seen.estimated)
        // A gap may mix guesses and unknowns; count its whole length.
        val sameRun = pendingM > 0.0 &&
            (seen == pending || (holdingSign && (pending == null || pending?.estimated == true)))
        pendingM = if (sameRun) pendingM + movedM else movedM
        pending = seen
        val needed = when {
            holdingSign -> dropPostedAfterM
            seen != null && !seen.estimated -> postedConfirmM
            else -> guessConfirmM
        }
        if (pendingM >= needed) {
            current = seen
            pending = null
            pendingM = 0.0
        }
        return current
    }
}
