package com.example.speedcam.speedlimit

import com.example.speedcam.Geo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.math.tan

/** A speed limit. [estimated] is true when OpenStreetMap had no posted limit and we used the legal default. */
data class SpeedLimit(val kmh: Int, val estimated: Boolean)

/** One road from OpenStreetMap: its tags and its shape as (lat, lon) points. */
class Road(val tags: Map<String, String>, val points: List<Pair<Double, Double>>, val id: Long = 0) {
    val limit: SpeedLimit? = RoadLimits.limitFor(tags)
}

/** Pure logic for turning OpenStreetMap roads into a speed limit. No Android, so it is easy to test. */
object RoadLimits {
    /** Map-square size used by the offline file; must match ZOOM in tools/build_speedlimits.py. */
    const val TILE_ZOOM = 14
    private const val MATCH_RADIUS_M = 30.0
    private const val WRONG_DIRECTION_PENALTY_M = 20.0

    fun limitFor(tags: Map<String, String>): SpeedLimit? {
        val posted = (tags["maxspeed:motorcar"] ?: tags["maxspeed"])?.let(::parseMaxspeed)
        if (posted != null) return SpeedLimit(posted, estimated = false)
        return defaultFor(tags)?.let { SpeedLimit(it, estimated = true) }
    }

    /** "60" -> 60, "40 mph" -> 64, "VN:urban" -> 50. Null for "none", "signals", or junk. */
    fun parseMaxspeed(value: String): Int? {
        val v = value.trim()
        when (v) {
            "VN:urban" -> return 50
            "VN:rural" -> return 80
            "VN:motorway" -> return 120
        }
        val number = Regex("""^(\d+)""").find(v)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return if (v.endsWith("mph")) (number * 1.609).toInt() else number
    }

    /**
     * Legal maximum for cars in Vietnam when a road has no posted limit
     * (Circular 38/2024/TT-BGTVT): in built-up areas 60 on divided roads, 50 otherwise;
     * outside them 90 on divided roads, 80 otherwise; expressways as posted, up to 120.
     * OSM does not say if a road is in a built-up area, so this guesses from the road type:
     * trunk roads count as outside towns, the rest as inside.
     */
    fun defaultFor(tags: Map<String, String>): Int? {
        val divided = tags["dual_carriageway"] == "yes" ||
            (tags["oneway"] == "yes" && (tags["lanes"]?.toIntOrNull() ?: 1) >= 2)
        return when (tags["highway"]) {
            "motorway" -> 100
            "trunk" -> if (divided) 90 else 80
            "primary", "secondary" -> if (divided) 60 else 50
            "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link",
            "tertiary", "unclassified", "residential", "living_street" -> 50
            else -> null
        }
    }

    /**
     * Picks the road you are on: the nearest one within 30 m. When you are moving,
     * roads that run across your heading lose 20 m, so a flyover or a side street
     * does not win over the road you are driving along.
     */
    fun match(roads: List<Road>, lat: Double, lon: Double, bearing: Double?): Road? {
        var best: Road? = null
        var bestScore = Double.MAX_VALUE
        for (road in roads) {
            if (road.limit == null) continue
            for (i in 0 until road.points.size - 1) {
                val (aLat, aLon) = road.points[i]
                val (bLat, bLon) = road.points[i + 1]
                val d = distanceToSegmentM(lat, lon, aLat, aLon, bLat, bLon)
                if (d > MATCH_RADIUS_M) continue
                var score = d
                if (bearing != null) {
                    val roadBearing = Geo.bearingDegrees(aLat, aLon, bLat, bLon)
                    val diff = Geo.angleDiff(roadBearing, bearing)
                    val alongRoad = diff < 45.0 || diff > 135.0 // either direction of travel
                    if (!alongRoad) score += WRONG_DIRECTION_PENALTY_M
                }
                if (score < bestScore) {
                    bestScore = score
                    best = road
                }
            }
        }
        return best
    }

    /** Names one road piece in one direction of travel, so a correction applies only that way. */
    fun roadKey(road: Road, bearing: Double?): String =
        "road_${road.id}_${if (isForward(road, bearing)) "f" else "b"}"

    /** True when you travel the road from its first point towards its last (or the heading is unknown). */
    fun isForward(road: Road, bearing: Double?): Boolean {
        if (bearing == null) return true
        val (aLat, aLon) = road.points.first()
        val (bLat, bLon) = road.points.last()
        return Geo.angleDiff(Geo.bearingDegrees(aLat, aLon, bLat, bLon), bearing) <= 90.0
    }

    /**
     * True when [next] carries on from where [prev] ends in your direction of travel, without a
     * turn sharper than [maxTurnDeg]. OpenStreetMap splits one street into many pieces
     * (at junctions, bridges, name changes); this tells "same street, next piece" from "turned off".
     */
    fun continues(prev: Road, prevForward: Boolean, next: Road, nextForward: Boolean, maxTurnDeg: Double = 45.0): Boolean {
        if (prev.points.size < 2 || next.points.size < 2) return false
        val p = if (prevForward) prev.points else prev.points.asReversed()
        val n = if (nextForward) next.points else next.points.asReversed()
        val exit = p.last()
        val entry = n.first()
        if (Geo.distanceMeters(exit.first, exit.second, entry.first, entry.second) > 1.0) return false
        val outHeading = Geo.bearingDegrees(p[p.size - 2].first, p[p.size - 2].second, exit.first, exit.second)
        val inHeading = Geo.bearingDegrees(entry.first, entry.second, n[1].first, n[1].second)
        return Geo.angleDiff(outHeading, inHeading) <= maxTurnDeg
    }

    /** Number of the zoom-14 map square holding this point; same formula as tile_key() in the build script. */
    fun tileKey(lat: Double, lon: Double): Long {
        val n = 1 shl TILE_ZOOM
        val latR = Math.toRadians(lat)
        val x = floor((lon + 180.0) / 360.0 * n).toLong()
        val y = floor((1.0 - ln(tan(latR) + 1.0 / cos(latR)) / PI) / 2.0 * n).toLong()
        return x * n + y
    }

    /** Road shape from the offline file: little-endian int32 pairs, lat and lon in millionths of a degree. */
    fun decodePoints(blob: ByteArray): List<Pair<Double, Double>> {
        val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        return List(buf.remaining() / 2) { i -> buf.get(2 * i) / 1e6 to buf.get(2 * i + 1) / 1e6 }
    }

    /** Distance from point P to segment AB in metres, on a flat local projection (fine for < 1 km). */
    fun distanceToSegmentM(
        pLat: Double, pLon: Double, aLat: Double, aLon: Double, bLat: Double, bLon: Double,
    ): Double {
        val mPerDegLat = 110_540.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(pLat))
        val ax = (aLon - pLon) * mPerDegLon
        val ay = (aLat - pLat) * mPerDegLat
        val bx = (bLon - pLon) * mPerDegLon
        val by = (bLat - pLat) * mPerDegLat
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        val t = if (lenSq == 0.0) 0.0 else (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
        val cx = ax + t * dx
        val cy = ay + t * dy
        return sqrt(cx * cx + cy * cy)
    }
}
