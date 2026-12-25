package com.example.speedcam.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(tableName = "cameras")
data class Camera(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val lat: Double,
    val lon: Double,
    val createdAt: Long = System.currentTimeMillis()
)

@Dao
interface CameraDao {
    @Insert
    suspend fun insert(camera: Camera): Long

    @Query("SELECT * FROM cameras WHERE lat BETWEEN :minLat AND :maxLat AND lon BETWEEN :minLon AND :maxLon")
    suspend fun inBox(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double): List<Camera>
}
