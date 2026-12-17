package com.intercom.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.speech.tts.TextToSpeech
import java.util.Locale

class VoiceAnnouncer(context: Context) {

    private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile var enabled = true

    init {
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    try {
                        tts?.language = Locale("en", "IN")
                        tts?.setSpeechRate(1.05f)
                        tts?.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        ready = true
                    } catch (_: Throwable) {
                        ready = false
                    }
                }
            }
        } catch (_: Throwable) {
            ready = false
        }
    }

    fun speak(message: String, force: Boolean = false) {
        if (!force && !enabled) return
        if (!ready) return
        try {
            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_VOICE_CALL)
            }
            tts?.speak(message, TextToSpeech.QUEUE_FLUSH, params, "intercom_tts_${System.currentTimeMillis()}")
        } catch (_: Throwable) {
        }
    }

    fun playWakeBeep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 75)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 130)
            Thread {
                try {
                    Thread.sleep(180)
                    tg.release()
                } catch (_: Throwable) {
                }
            }.start()
        } catch (_: Throwable) {
        }
    }

    fun release() {
        ready = false
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = null
    }
}
