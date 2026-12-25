package com.example.speedcam

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.speedcam.data.CameraRepository
import com.example.speedcam.service.TrackingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { SpeedCamScreen() } }
    }
}

@Composable
fun SpeedCamScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ui by TrackingState.state.collectAsState()
    val repo = CameraRepository(context)
    val prefs = remember { Prefs(context) }
    var speedVoiceOn by remember { mutableStateOf(prefs.speedVoiceOn) }
    // The road being corrected, remembered at the tap, because you keep driving.
    var fixingRoad by remember { mutableStateOf<String?>(null) }

    fixingRoad?.let { key ->
        WrongLimitDialog(
            onPick = { kmh ->
                prefs.setCorrection(key, kmh)
                fixingRoad = null
                Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
            },
            onCancel = { fixingRoad = null }
        )
    }

    fun startService() {
        val intent = Intent(context, TrackingService::class.java)
        context.startForegroundService(intent)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) startService()
        else Toast.makeText(context, "Location permission is required", Toast.LENGTH_LONG).show()
    }

    fun requestAndStart() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        permissionLauncher.launch(perms.toTypedArray())
    }

    val warning = ui.nearestCameraM
    val bg = when {
        warning == null -> Color(0xFF121212)
        warning <= 500 -> Color(0xFFB71C1C)
        else -> Color(0xFFE65100)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Feature 1: speed
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(32.dp))
            val limit = ui.speedLimitKmh
            val over = limit != null && ui.speedKmh > limit
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "${ui.speedKmh}",
                        color = if (over) Color(0xFFFF5252) else Color.White,
                        fontSize = 96.sp, fontWeight = FontWeight.Bold
                    )
                    Text("km/h", color = Color.White, fontSize = 24.sp)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    SpeedLimitSign(limit)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        when {
                            !ui.tracking -> "Speed limit"
                            ui.speedLimitFileMissing -> "No limit file"
                            limit == null -> "No limit mapped"
                            else -> "Posted limit"
                        },
                        color = Color(0xFFBBBBBB), fontSize = 14.sp
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (ui.accuracyM != null) "GPS accuracy: ${ui.accuracyM!!.toInt()} m" else "Waiting for GPS...",
                color = Color(0xFFBBBBBB), fontSize = 14.sp
            )
            if (ui.speedLimitFileMissing) {
                Text("Speed-limit file not on phone yet", color = Color(0xFFFFB74D), fontSize = 14.sp)
            }
        }

        // Feature 2: camera alert banner
        if (warning != null) {
            Text(
                "CAMERA AHEAD  ${warning} m",
                color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold
            )
        }

        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Feature 3: one-tap add camera at current position
            Button(
                onClick = {
                    val lat = ui.lat
                    val lon = ui.lon
                    if (lat == null || lon == null) {
                        Toast.makeText(context, "No GPS fix yet", Toast.LENGTH_SHORT).show()
                    } else {
                        scope.launch {
                            val added = withContext(Dispatchers.IO) { repo.addCameraAt(lat, lon) }
                            Toast.makeText(
                                context,
                                if (added) "Camera saved here" else "A camera is already saved here",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                },
                enabled = ui.lat != null,
                modifier = Modifier.fillMaxWidth().height(96.dp),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32))
            ) {
                Text("+ ADD CAMERA HERE", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = { fixingRoad = ui.roadKey },
                    enabled = ui.roadKey != null,
                    modifier = Modifier.weight(1f).height(56.dp)
                ) {
                    Text("Wrong limit", color = Color.White, fontSize = 16.sp)
                }
                OutlinedButton(
                    onClick = {
                        speedVoiceOn = !speedVoiceOn
                        prefs.speedVoiceOn = speedVoiceOn
                    },
                    modifier = Modifier.weight(1f).height(56.dp)
                ) {
                    Text(
                        if (speedVoiceOn) "Speed voice: ON" else "Speed voice: OFF",
                        color = Color.White, fontSize = 16.sp
                    )
                }
            }

            OutlinedButton(
                onClick = {
                    if (ui.tracking) context.stopService(Intent(context, TrackingService::class.java))
                    else requestAndStart()
                },
                modifier = Modifier.fillMaxWidth().height(56.dp)
            ) {
                Text(if (ui.tracking) "Stop" else "Start", color = Color.White, fontSize = 18.sp)
            }
        }
    }
}

/** Big buttons to pick what the real sign says. */
@Composable
fun WrongLimitDialog(onPick: (Int?) -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("What does the sign say?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(listOf(40, 50, 60), listOf(70, 80, 90), listOf(100, 120)).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { kmh ->
                            Button(onClick = { onPick(kmh) }, modifier = Modifier.weight(1f).height(56.dp)) {
                                Text("$kmh", fontSize = 20.sp)
                            }
                        }
                    }
                }
                TextButton(onClick = { onPick(0) }) { Text("There is no sign here") }
                TextButton(onClick = { onPick(null) }) { Text("Use the map again") }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } }
    )
}

/** Round white sign with a red ring, like a Vietnamese speed limit sign.
 *  "--" means no limit is mapped here. */
@Composable
fun SpeedLimitSign(kmh: Int?) {
    Box(
        modifier = Modifier
            .size(112.dp)
            .background(if (kmh == null) Color(0xFF9E9E9E) else Color.White, CircleShape)
            .border(11.dp, if (kmh == null) Color(0xFF616161) else Color(0xFFD32F2F), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            kmh?.toString() ?: "--",
            color = Color.Black, fontSize = 38.sp, fontWeight = FontWeight.Bold
        )
    }
}
