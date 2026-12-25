package com.example.speedcam.speedlimit

/**
 * Keeps the driver's "Wrong limit" correction going along the same street.
 *
 * A correction is saved for one OpenStreetMap road piece, but the map splits a street into
 * many short pieces (half are under 300 m). Without this, the next piece brings the old,
 * wrong limit back a few hundred metres later and the voice says it again.
 *
 * The correction carries on to the next piece while:
 * - the piece continues straight on from the last one (no turn onto another street), and
 * - the map shows the same limit there as where it was corrected, or none.
 * It stops when the map shows a different posted limit (a new sign), on a turn, or after
 * [loseAfterM] off the street. Carried pieces are not saved: "Use the map again" on the
 * first piece undoes the whole street.
 *
 * Pure logic, no Android.
 */
class CorrectionCarrier(private val loseAfterM: Double = 60.0) {

    private class Carried(val kmh: Int, val mapKmh: Int?, var road: Road, var forward: Boolean) {
        var offStreetM = 0.0
    }

    private var carried: Carried? = null

    /** Forget the street being carried, for example after the driver changes a correction. */
    fun reset() {
        carried = null
    }

    /**
     * [saved] is the driver's correction for [road] in this direction, if any.
     * Returns the limit to use (0 = "no sign here"), or null to follow the map.
     */
    fun update(road: Road?, forward: Boolean, saved: Int?, movedM: Double): Int? {
        if (road != null && saved != null) {
            carried = Carried(saved, postedKmh(road), road, forward)
            return saved
        }
        val c = carried ?: return null
        if (road != null) {
            if (road.id == c.road.id && forward == c.forward) {
                c.offStreetM = 0.0
                return c.kmh
            }
            if (RoadLimits.continues(c.road, c.forward, road, forward)) {
                val map = postedKmh(road)
                if (map != null && map != c.mapKmh) {
                    carried = null // the map has a new sign here
                    return null
                }
                c.road = road
                c.forward = forward
                c.offStreetM = 0.0
                return c.kmh
            }
        }
        // Not on the street: a brief mismatch at a junction, or we turned off.
        c.offStreetM += movedM
        if (c.offStreetM >= loseAfterM) carried = null
        return null
    }

    private fun postedKmh(road: Road): Int? = road.limit?.takeUnless { it.estimated }?.kmh
}
