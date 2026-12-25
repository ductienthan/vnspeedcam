package com.example.speedcam.speedlimit

import com.example.speedcam.voice.Callout
import com.example.speedcam.voice.SpeedCallouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Day-2 bug: after "Wrong limit" -> 60, the old map limit (50) came back and was spoken again.
 * These tests drive the same steps as TrackingService.handleLocation along a street that
 * OpenStreetMap splits into 200 m pieces.
 */
class CorrectionCarrierTest {

    // About 0.0018 degrees of latitude = 200 m. The street runs north.
    private val step = 0.0018
    private fun piece(id: Long, i: Int, maxspeed: String?) = Road(
        buildMap { put("highway", "primary"); maxspeed?.let { put("maxspeed", it) } },
        listOf(12.0 + i * step to 109.0, 12.0 + (i + 1) * step to 109.0),
        id,
    )

    /** One trip north along [roads], a fix every 20 m. Returns what was said. */
    private fun drive(
        roads: List<Road>, corrections: Map<Long, Int>, useCarrier: Boolean, kmh: Int = 55,
    ): Pair<List<Callout>, List<Int?>> {
        val carrier = CorrectionCarrier()
        val stabilizer = LimitStabilizer()
        val callouts = SpeedCallouts()
        val said = mutableListOf<Callout>()
        val shown = mutableListOf<Int?>()
        var t = 0L
        for (road in roads) repeat(10) {
            val saved = corrections[road.id]
            val correction = if (useCarrier) carrier.update(road, true, saved, 20.0) else saved
            val seen = road.limit?.takeUnless { it.estimated }
            val limit = if (correction == null) stabilizer.update(seen, 20.0)
            else stabilizer.set(if (correction > 0) SpeedLimit(correction, false) else null)
            shown += limit?.kmh
            callouts.onFix(kmh, limit?.kmh, t)?.let { said += it }
            t += 1_000
        }
        return said to shown
    }

    private val street = listOf(piece(1, 0, "50"), piece(2, 1, "50"), piece(3, 2, "50"))

    @Test
    fun oldBehaviourSpeaksTheWrongLimitAgain() {
        val (said, _) = drive(street, mapOf(1L to 60), useCarrier = false)
        // Reproduces the report: 60 is said, then the map's 50 comes back on the next piece.
        assertEquals(Callout.LimitChanged(60), said.first())
        assert(said.any { it is Callout.OverLimit && it.limitKmh == 50 }) { "old bug not reproduced: $said" }
    }

    @Test
    fun correctionCarriesAlongTheSameStreet() {
        val (said, shown) = drive(street, mapOf(1L to 60), useCarrier = true)
        assertEquals(listOf<Callout>(Callout.LimitChanged(60)), said)
        assert(shown.all { it == 60 }) { "limit changed along the street: $shown" }
    }

    @Test
    fun newSignOnTheMapEndsTheCorrection() {
        val roads = listOf(piece(1, 0, "50"), piece(2, 1, "50"), piece(3, 2, "80"))
        val (_, shown) = drive(roads, mapOf(1L to 60), useCarrier = true)
        assertEquals(80, shown.last())
    }

    @Test
    fun turningOntoAnotherStreetEndsTheCorrection() {
        val first = piece(1, 0, "50")
        val corner = first.points.last()
        // Side street heading east from the end of the corrected piece.
        val side = Road(mapOf("highway" to "primary", "maxspeed" to "50"),
            listOf(corner, corner.first to corner.second + step), 9)
        assertFalse(RoadLimits.continues(first, true, side, true))

        val carrier = CorrectionCarrier()
        assertEquals(60, carrier.update(first, true, 60, 20.0))
        repeat(2) { assertNull(carrier.update(side, true, null, 20.0)) }
        assertNull(carrier.update(side, true, null, 20.0)) // 60 m off the street: dropped
        assertNull(carrier.update(piece(2, 1, "50"), true, null, 20.0))
    }

    @Test
    fun briefMismatchAtAJunctionDoesNotDropTheCorrection() {
        val first = piece(1, 0, "50")
        val corner = first.points.last()
        val crossStreet = Road(mapOf("highway" to "residential"),
            listOf(corner.first to corner.second - step, corner.first to corner.second + step), 9)
        val carrier = CorrectionCarrier()
        carrier.update(first, true, 60, 20.0)
        assertNull(carrier.update(crossStreet, true, null, 20.0))
        assertEquals(60, carrier.update(piece(2, 1, "50"), true, null, 20.0))
    }

    @Test
    fun resetStopsTheCarry() {
        val carrier = CorrectionCarrier()
        carrier.update(street[0], true, 60, 20.0)
        carrier.reset() // driver picked "Use the map again"
        assertNull(carrier.update(street[1], true, null, 20.0))
    }
}
