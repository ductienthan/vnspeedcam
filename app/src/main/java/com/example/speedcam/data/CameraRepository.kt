package com.example.speedcam.data

import android.content.Context
import com.example.speedcam.Geo

class CameraRepository(context: Context) {
    private val dao = AppDb.get(context).cameraDao()

    /** Saves a camera at the given position. Returns false if one already exists within 30 m. */
    suspend fun addCameraAt(lat: Double, lon: Double): Boolean {
        val box = Geo.boundingBox(lat, lon, 30.0)
        val duplicate = dao.inBox(box.minLat, box.maxLat, box.minLon, box.maxLon)
            .any { Geo.distanceMeters(lat, lon, it.lat, it.lon) < 30.0 }
        if (duplicate) return false
        dao.insert(Camera(lat = lat, lon = lon))
        return true
    }

    suspend fun camerasNear(lat: Double, lon: Double, radiusM: Double): List<Camera> {
        val box = Geo.boundingBox(lat, lon, radiusM)
        return dao.inBox(box.minLat, box.maxLat, box.minLon, box.maxLon)
    }
}
