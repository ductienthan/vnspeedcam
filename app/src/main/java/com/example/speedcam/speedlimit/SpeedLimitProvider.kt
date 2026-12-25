package com.example.speedcam.speedlimit

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.example.speedcam.Geo
import java.io.File

/** A fixed speed camera. [id] is negative for cameras from the offline file, so it never
 *  clashes with the ids of cameras the user saved. */
data class SpeedCamera(val id: Long, val lat: Double, val lon: Double, val limitKmh: Int? = null)

/**
 * Finds the speed limit of the road you are on from an offline file on the phone.
 * No network while driving.
 *
 * The file is built on a computer by tools/build_speedlimits.py and copied to
 * Android/data/com.example.speedcam/files/speedlimits.db (see README).
 * It holds every drivable road in Vietnam, indexed by map squares about 2.4 km wide.
 * The roads of the current square are read once (a few ms) and kept in memory until you
 * drive into the next square.
 *
 * Call from one thread only (TrackingService handles GPS fixes one at a time).
 */
class SpeedLimitProvider(context: Context) {
    companion object {
        const val FILE_NAME = "speedlimits.db"
    }

    val file = File(context.getExternalFilesDir(null), FILE_NAME)
    private var db: SQLiteDatabase? = null
    private var cachedTile: Long? = null
    private var cachedRoads: List<Road> = emptyList()

    /** True once the offline file has been found and opened. */
    val hasData: Boolean get() = open() != null

    fun roadAt(lat: Double, lon: Double, bearing: Double?): Road? {
        val tile = RoadLimits.tileKey(lat, lon)
        if (tile != cachedTile) {
            cachedRoads = loadTile(tile) ?: return null
            cachedTile = tile
        }
        return RoadLimits.match(cachedRoads, lat, lon, bearing)
    }

    /** Cameras from the offline file inside a box of [radiusM] around the point. */
    fun camerasNear(lat: Double, lon: Double, radiusM: Double): List<SpeedCamera> {
        val database = open() ?: return emptyList()
        val box = Geo.boundingBox(lat, lon, radiusM)
        return try {
            database.rawQuery(
                "SELECT id, lat, lon, maxspeed FROM cameras WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
                arrayOf(box.minLat, box.maxLat, box.minLon, box.maxLon).map { it.toString() }.toTypedArray()
            ).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        add(SpeedCamera(-c.getLong(0), c.getDouble(1), c.getDouble(2),
                            if (c.isNull(3)) null else c.getInt(3)))
                    }
                }
            }
        } catch (e: SQLiteException) {
            emptyList() // file built before cameras were added
        }
    }

    fun close() {
        db?.close()
        db = null
    }

    /** Null when the file is not on the phone yet; checked again on the next fix. */
    private fun open(): SQLiteDatabase? {
        db?.let { return it }
        if (!file.exists()) return null
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            .also { db = it }
    }

    private fun loadTile(tile: Long): List<Road>? {
        val database = open() ?: return null
        val roads = ArrayList<Road>()
        database.rawQuery(
            """SELECT r.highway, r.maxspeed, r.maxspeed_motorcar, r.oneway, r.lanes,
                      r.dual_carriageway, r.points, r.id
               FROM road_tiles t JOIN roads r ON r.id = t.road
               WHERE t.tile = ?""",
            arrayOf(tile.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val tags = buildMap {
                    put("highway", c.getString(0))
                    c.getString(1)?.let { put("maxspeed", it) }
                    c.getString(2)?.let { put("maxspeed:motorcar", it) }
                    c.getString(3)?.let { put("oneway", it) }
                    c.getString(4)?.let { put("lanes", it) }
                    c.getString(5)?.let { put("dual_carriageway", it) }
                }
                roads += Road(tags, RoadLimits.decodePoints(c.getBlob(6)), c.getLong(7))
            }
        }
        return roads
    }
}
