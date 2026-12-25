package com.example.speedcam.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.speedcam.Geo
import com.example.speedcam.Prefs
import com.example.speedcam.R
import com.example.speedcam.TrackingState
import com.example.speedcam.data.CameraRepository
import com.example.speedcam.speedlimit.CorrectionCarrier
import com.example.speedcam.speedlimit.LimitStabilizer
import com.example.speedcam.speedlimit.RoadLimits
import com.example.speedcam.speedlimit.SpeedLimit
import com.example.speedcam.speedlimit.SpeedCamera
import com.example.speedcam.speedlimit.SpeedLimitProvider
import com.example.speedcam.voice.Callout
import com.example.speedcam.voice.SpeedCallouts
import com.example.speedcam.voice.VoiceAnnouncer
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

class TrackingService : Service() {

    companion object {
        const val ALERT_RANGE_M = 1000.0   // first warning
        const val CLOSE_RANGE_M = 500.0    // second, stronger warning
        private const val CHANNEL_ID = "tracking"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var repo: CameraRepository
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var tone: ToneGenerator? = null
    private lateinit var voice: VoiceAnnouncer
    private lateinit var speedLimits: SpeedLimitProvider
    private val callouts = SpeedCallouts()
    private val stabilizer = LimitStabilizer()
    private val carrier = CorrectionCarrier()
    private var correctionEdits = -1
    private var lastFix: Location? = null
    private var lastBearing: Double? = null // kept while stopped, so the direction stays known
    private lateinit var prefs: Prefs

    // Fixes are handled one at a time, in order. If one is still being handled when the
    // next arrives, the older waiting one is dropped (CONFLATED), so we never fall behind.
    private val fixes = Channel<Location>(Channel.CONFLATED)

    // cameraId -> highest alert stage already played (1 = 1 km, 2 = 500 m)
    private val alertedStage = mutableMapOf<Long, Int>()

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { fixes.trySend(it) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        repo = CameraRepository(this)
        prefs = Prefs(this)
        tone = ToneGenerator(AudioManager.STREAM_ALARM, 100)
        voice = VoiceAnnouncer(this)
        speedLimits = SpeedLimitProvider(this)
        scope.launch { for (loc in fixes) handleLocation(loc) }
        startAsForeground()
        startLocationUpdates()
        TrackingState.state.value = TrackingState.state.value.copy(tracking = true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        fused.removeLocationUpdates(callback)
        scope.cancel()
        tone?.release()
        voice.shutdown()
        speedLimits.close()
        TrackingState.state.value = TrackingState.state.value.copy(
            tracking = false, speedKmh = 0, nearestCameraM = null,
            speedLimitKmh = null, roadKey = null
        )
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Tracking", NotificationManager.IMPORTANCE_LOW)
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SpeedCam is running")
            .setContentText("Reading speed and watching for cameras")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this, 1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        )
    }

    @SuppressLint("MissingPermission") // permission is requested in MainActivity before starting
    private fun startLocationUpdates() {
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L)
            .build()
        fused.requestLocationUpdates(request, callback, mainLooper)
    }

    private suspend fun handleLocation(loc: Location) {
        val now = System.currentTimeMillis()
        // Feature 1: current speed. Location.speed is in m/s.
        val kmh = if (loc.hasSpeed()) (loc.speed * 3.6f).toInt() else 0
        val moving = loc.hasBearing() && loc.speed > 2f // ~7 km/h

        // Feature 4: speed limit of the road we are on, from the offline file.
        // Mapped limits only. A guessed default could tell the driver to brake from 90 to 50.
        if (moving) lastBearing = loc.bearing.toDouble()
        val road = speedLimits.roadAt(
            loc.latitude, loc.longitude, if (moving) loc.bearing.toDouble() else null
        )
        val roadKey = road?.let { RoadLimits.roadKey(it, lastBearing) }
        val seen = road?.limit?.takeUnless { it.estimated }
        // Ignore GPS drift while stopped, so it does not count as driven distance.
        val movedM = if (moving) lastFix?.distanceTo(loc)?.toDouble() ?: 0.0 else 0.0
        lastFix = loc
        // A new or removed correction restarts the carry from the piece it was made on.
        val edits = prefs.correctionEdits
        if (edits != correctionEdits) {
            correctionEdits = edits
            carrier.reset()
        }
        // The driver's correction for this piece, or carried on from the previous piece of the same street.
        val correction = carrier.update(
            road, road?.let { RoadLimits.isForward(it, lastBearing) } ?: true,
            roadKey?.let { prefs.correction(it) }, movedM
        )
        // The driver's correction wins over the map and applies at once.
        val limit = if (correction == null) stabilizer.update(seen, movedM)
        else stabilizer.set(if (correction > 0) SpeedLimit(correction, estimated = false) else null)
        val postedKmh = limit?.kmh

        TrackingState.state.value = TrackingState.state.value.copy(
            speedKmh = kmh,
            lat = loc.latitude,
            lon = loc.longitude,
            accuracyM = loc.accuracy,
            speedLimitKmh = limit?.kmh,
            roadKey = roadKey,
            speedLimitFileMissing = !speedLimits.hasData
        )

        // Feature 5: say the speed when over the limit (or above 60 with no limit), say new limits.
        val next = callouts.onFix(kmh, postedKmh, now)
        when (val callout = next.takeIf { prefs.speedVoiceOn }) {
            is Callout.Speed -> voice.speak(callout, VoiceAnnouncer.Priority.LOW)
            is Callout.LimitChanged -> voice.speak(callout, VoiceAnnouncer.Priority.NORMAL)
            is Callout.OverLimit -> voice.speak(callout, VoiceAnnouncer.Priority.NORMAL)
            null -> {}
        }

        // Feature 2: camera alert within 500 m - 1 km.
        val fileCameras = speedLimits.camerasNear(loc.latitude, loc.longitude, ALERT_RANGE_M + 200)
        // A camera the user saved on top of one from the file would be announced twice.
        val savedCameras = repo.camerasNear(loc.latitude, loc.longitude, ALERT_RANGE_M + 200)
            .filter { saved -> fileCameras.none { Geo.distanceMeters(saved.lat, saved.lon, it.lat, it.lon) < 30.0 } }
            .map { SpeedCamera(it.id, it.lat, it.lon) }
        val cameras = fileCameras + savedCameras
        var nearest: Double? = null

        for (cam in cameras) {
            val d = Geo.distanceMeters(loc.latitude, loc.longitude, cam.lat, cam.lon)

            if (d > ALERT_RANGE_M + 200) {
                alertedStage.remove(cam.id) // left the area, re-arm
                continue
            }
            // Only cameras in front of us (within 90 degrees of heading) when moving.
            if (moving) {
                val bearingToCam = Geo.bearingDegrees(loc.latitude, loc.longitude, cam.lat, cam.lon)
                if (Geo.angleDiff(bearingToCam, loc.bearing.toDouble()) > 90.0) continue
            }
            if (d > ALERT_RANGE_M) continue

            if (nearest == null || d < nearest) nearest = d

            val stage = if (d <= CLOSE_RANGE_M) 2 else 1
            if (stage > (alertedStage[cam.id] ?: 0)) {
                alertedStage[cam.id] = stage
                // Speak it; beep only if the voice engine is not ready.
                if (!voice.speakCamera(stage, cam.limitKmh ?: postedKmh)) beep(stage)
            }
        }

        TrackingState.state.value = TrackingState.state.value.copy(
            nearestCameraM = nearest?.toInt()
        )
    }

    private fun beep(stage: Int) {
        if (stage == 1) {
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 400)
        } else {
            tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200)
        }
    }
}
