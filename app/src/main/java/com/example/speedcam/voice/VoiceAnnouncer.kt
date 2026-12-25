package com.example.speedcam.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

/**
 * Speaks alerts with Android TextToSpeech. Uses Vietnamese when the phone has the
 * Vietnamese voice installed, English otherwise. Lowers music while speaking.
 */
class VoiceAnnouncer(context: Context) : TextToSpeech.OnInitListener {

    enum class Priority {
        /** Cuts off whatever is being said (camera alerts). */
        HIGH,
        /** Waits its turn after what is being said. */
        NORMAL,
        /** Dropped if something is already being said (routine speed readouts). */
        LOW,
    }

    private val audio = context.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs)
        .build()
    private val tts = TextToSpeech(context.applicationContext, this)

    @Volatile private var ready = false
    @Volatile private var vietnamese = false

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts.setAudioAttributes(attrs)
        vietnamese = tts.setLanguage(Locale.forLanguageTag("vi-VN")) >= TextToSpeech.LANG_AVAILABLE
        if (!vietnamese) tts.setLanguage(Locale.US)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = releaseFocusIfIdle()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = releaseFocusIfIdle()
        })
        ready = true
    }

    /** Returns false if the voice engine is not ready, so the caller can beep instead. */
    fun speak(callout: Callout, priority: Priority = Priority.NORMAL): Boolean =
        speak(Phrases.of(callout, vietnamese), priority)

    fun speakCamera(stage: Int, limitKmh: Int?): Boolean =
        speak(Phrases.camera(stage, limitKmh, vietnamese), Priority.HIGH)

    fun shutdown() {
        tts.stop()
        tts.shutdown()
        audio.abandonAudioFocusRequest(focus)
    }

    private fun speak(text: String, priority: Priority): Boolean {
        if (!ready) return false
        if (priority == Priority.LOW && tts.isSpeaking) return true
        audio.requestAudioFocus(focus)
        val mode = if (priority == Priority.HIGH) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        return tts.speak(text, mode, null, UUID.randomUUID().toString()) == TextToSpeech.SUCCESS
    }

    private fun releaseFocusIfIdle() {
        if (!tts.isSpeaking) audio.abandonAudioFocusRequest(focus)
    }
}

/** What gets said, in Vietnamese or English. Kept short so it is clear while driving. */
object Phrases {
    fun of(callout: Callout, vi: Boolean): String = when (callout) {
        is Callout.Speed -> yourSpeed(callout.kmh, vi)
        is Callout.LimitChanged ->
            if (vi) "Giới hạn ${callout.limitKmh}" else "Speed limit ${callout.limitKmh}"
        is Callout.OverLimit ->
            if (vi) "Quá tốc độ. ${yourSpeed(callout.kmh, vi)}. Giới hạn ${callout.limitKmh}"
            else "Slow down. ${yourSpeed(callout.kmh, vi)}. Limit ${callout.limitKmh}"
    }

    private fun yourSpeed(kmh: Int, vi: Boolean) =
        if (vi) "Tốc độ của bạn là $kmh ki lô mét trên giờ"
        else "Your speed is $kmh kilometres per hour"

    fun camera(stage: Int, limitKmh: Int?, vi: Boolean): String {
        val limit = when {
            limitKmh == null -> ""
            vi -> ". Giới hạn $limitKmh"
            else -> ". Limit $limitKmh"
        }
        val base = when {
            vi && stage == 1 -> "Camera phía trước, một ki lô mét"
            vi -> "Camera còn 500 mét"
            stage == 1 -> "Speed camera ahead, one kilometre"
            else -> "Speed camera in 500 metres"
        }
        return base + limit
    }
}
