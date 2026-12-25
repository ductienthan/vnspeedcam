package com.example.speedcam

import kotlinx.coroutines.flow.MutableStateFlow

data class UiState(
    val tracking: Boolean = false,
    val speedKmh: Int = 0,
    val lat: Double? = null,
    val lon: Double? = null,
    val accuracyM: Float? = null,
    /** Distance in meters to the nearest camera ahead within alert range, or null. */
    val nearestCameraM: Int? = null,
    /** Speed limit of the road we are on, or null when unknown. */
    val speedLimitKmh: Int? = null,
    /** The road piece and direction you are on, for "Wrong limit". Null when unknown. */
    val roadKey: String? = null,
    /** True when speedlimits.db has not been copied to the phone yet. */
    val speedLimitFileMissing: Boolean = false
)

/** Shared between the tracking service (writer) and the UI (reader). */
object TrackingState {
    val state = MutableStateFlow(UiState())
}
