package com.example.speedcam

import android.content.Context

/** Settings and the driver's own limit corrections, kept on the phone. */
class Prefs(context: Context) {
    private val p = context.getSharedPreferences("speedcam", Context.MODE_PRIVATE)

    /** Speed and speed-limit speech. Camera alerts are not affected. */
    var speedVoiceOn: Boolean
        get() = p.getBoolean("speedVoice", true)
        set(on) = p.edit().putBoolean("speedVoice", on).apply()

    /** The driver's limit for [roadKey]: null = no correction, 0 = there is no sign here. */
    fun correction(roadKey: String): Int? = if (p.contains(roadKey)) p.getInt(roadKey, 0) else null

    /** Pass null to remove the correction and use the map again. */
    fun setCorrection(roadKey: String, kmh: Int?) {
        p.edit().apply { if (kmh == null) remove(roadKey) else putInt(roadKey, kmh) }
            .putInt(EDITS, correctionEdits + 1)
            .apply()
    }

    /** Goes up by one on every [setCorrection], so the tracking service can see a change. */
    val correctionEdits: Int get() = p.getInt(EDITS, 0)

    private companion object {
        const val EDITS = "correctionEdits"
    }
}
