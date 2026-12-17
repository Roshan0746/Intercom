package com.intercom.app.audio

import android.content.Context
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class VoiceCommandEngine(
    private val context: Context,
    private val onWakeTriggered: () -> Unit,
    private val onCommandRecognized: (command: String) -> Unit,
    private val onStateChanged: (statusLabel: String, isAwake: Boolean) -> Unit
) {
    companion object {
        private const val GRAMMAR_JSON = """[
            "hey intercom",
            "next song",
            "previous song",
            "play",
            "pause",
            "stop music",
            "mute music",
            "unmute music",
            "volume up",
            "volume down",
            "next five songs",
            "song list",
            "open visor mode",
            "city mode",
            "traffic mode",
            "mute mic",
            "unmute mic",
            "auto speed on",
            "auto speed off",
            "check battery",
            "check speed",
            "[unk]"
        ]"""
    }

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private val enabled = AtomicBoolean(true)
    private val ready = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val audioQueue = ArrayBlockingQueue<ShortArray>(24)
    private var workerThread: Thread? = null

    @Volatile
    var isCommandWindowOpen = false
        private set

    @Volatile
    private var awakeUntilMs = 0L

    @Volatile
    private var lastCommandTimeMs = 0L

    fun initializeAsync() {
        onStateChanged("VOICE CMD: LOADING...", false)
        try {
            StorageService.unpack(
                context.applicationContext,
                "model-en",
                "vosk-model-v3",
                { unpackedModel ->
                    if (released.get()) {
                        try { unpackedModel.close() } catch (_: Throwable) {}
                        return@unpack
                    }
                    try {
                        model = unpackedModel
                        recognizer = Recognizer(unpackedModel, 16000.0f, GRAMMAR_JSON)
                        ready.set(true)
                        startWorker()
                        onStateChanged(if (enabled.get()) "VOICE CMD: READY" else "VOICE CMD: OFF", false)
                    } catch (_: Throwable) {
                        ready.set(false)
                        onStateChanged("VOICE CMD: UNAVAILABLE", false)
                    }
                },
                { _ ->
                    ready.set(false)
                    onStateChanged("VOICE CMD: NO MODEL", false)
                }
            )
        } catch (_: Throwable) {
            ready.set(false)
            onStateChanged("VOICE CMD: UNAVAILABLE", false)
        }
    }

    fun setEnabled(isOn: Boolean) {
        enabled.set(isOn)
        if (!isOn) {
            isCommandWindowOpen = false
            awakeUntilMs = 0L
        }
        val label = when {
            !isOn -> "VOICE CMD: OFF"
            ready.get() -> "VOICE CMD: READY"
            else -> "VOICE CMD: LOADING..."
        }
        onStateChanged(label, false)
    }

    fun feedAudioFrame(pcm: ShortArray) {
        if (!enabled.get() || !ready.get() || released.get()) return
        if (!audioQueue.offer(pcm.copyOf())) {
            audioQueue.poll()
            audioQueue.offer(pcm.copyOf())
        }
    }

    private fun startWorker() {
        if (workerThread?.isAlive == true) return
        workerThread = Thread({
            while (!released.get()) {
                val frame = try {
                    audioQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                if (!enabled.get() || !ready.get()) continue
                val rec = recognizer ?: continue

                val now = System.currentTimeMillis()
                if (isCommandWindowOpen && now > awakeUntilMs) {
                    isCommandWindowOpen = false
                    onStateChanged("VOICE CMD: READY", false)
                }

                try {
                    val isFinal = rec.acceptWaveForm(frame, frame.size)
                    val jsonStr = if (isFinal) rec.result else rec.partialResult
                    val text = extractText(jsonStr, isFinal)
                    if (text.isNotBlank()) {
                        handleTranscript(text, isFinal)
                    }
                } catch (_: Throwable) {
                }
            }
        }, "Intercom-Vosk").apply {
            priority = Thread.MIN_PRIORITY + 1
            start()
        }
    }

    private fun extractText(jsonStr: String?, isFinal: Boolean): String {
        if (jsonStr.isNullOrBlank()) return ""
        return try {
            val obj = JSONObject(jsonStr)
            val raw = if (isFinal) obj.optString("text", "") else obj.optString("partial", "")
            raw.lowercase().trim()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun handleTranscript(text: String, isFinal: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastCommandTimeMs < 900L) return

        // 1. Check Wake Word ("hey intercom")
        if (!isCommandWindowOpen && text.contains("hey intercom")) {
            isCommandWindowOpen = true
            awakeUntilMs = now + 4500L
            onWakeTriggered()
            onStateChanged("LISTENING...", true)

            // Check if user said wake word + command in one breath
            val afterWake = text.substringAfter("hey intercom").trim()
            if (afterWake.isNotBlank()) {
                val matched = matchCommand(afterWake)
                if (matched != null) {
                    fireCommand(matched)
                }
            }
            return
        }

        // 2. If command window is open, check for known command
        if (isCommandWindowOpen) {
            val cleaned = text.removePrefix("hey intercom").trim()
            val matched = matchCommand(cleaned)
            if (matched != null) {
                fireCommand(matched)
            } else if (isFinal && cleaned.isNotBlank() && cleaned != "[unk]") {
                // Keep listening briefly until timeout
            }
        }
    }

    private fun matchCommand(text: String): String? {
        return when {
            text.contains("next five songs") || text.contains("song list") -> "next_five_songs"
            text.contains("next song") -> "next_song"
            text.contains("previous song") -> "previous_song"
            text.contains("mute music") -> "mute_music"
            text.contains("unmute music") -> "unmute_music"
            text.contains("pause") || text.contains("stop music") -> "pause_music"
            text.contains("play") -> "play_music"
            text.contains("volume up") -> "volume_up"
            text.contains("volume down") -> "volume_down"
            text.contains("open visor") -> "mode_visor"
            text.contains("city mode") -> "mode_city"
            text.contains("traffic mode") -> "mode_traffic"
            text.contains("unmute mic") -> "unmute_mic"
            text.contains("mute mic") -> "mute_mic"
            text.contains("auto speed on") -> "auto_speed_on"
            text.contains("auto speed off") -> "auto_speed_off"
            text.contains("check battery") -> "check_battery"
            text.contains("check speed") -> "check_speed"
            else -> null
        }
    }

    private fun fireCommand(cmd: String) {
        lastCommandTimeMs = System.currentTimeMillis()
        isCommandWindowOpen = false
        awakeUntilMs = 0L
        try { recognizer?.reset() } catch (_: Throwable) {}
        onStateChanged("VOICE CMD: READY", false)
        onCommandRecognized(cmd)
    }

    fun release() {
        released.set(true)
        ready.set(false)
        workerThread?.interrupt()
        workerThread = null
        try { recognizer?.close() } catch (_: Throwable) {}
        try { model?.close() } catch (_: Throwable) {}
        recognizer = null
        model = null
    }
}
