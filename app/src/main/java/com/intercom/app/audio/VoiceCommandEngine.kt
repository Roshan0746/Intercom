package com.intercom.app.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class VoiceCommandEngine(
    private val context: Context,
    private val onWakeTriggered: () -> Unit,
    private val onCommandRecognized: (command: String, spokenLabel: String) -> Unit,
    private val onStateChanged: (statusLabel: String, isAwake: Boolean) -> Unit
) {
    companion object {
        private const val GRAMMAR_JSON = """[
            "hey intercom",
            "ok intercom",
            "hello intercom",
            "hey enter com",
            "hey rider",
            "hey music",
            "next song",
            "next",
            "previous song",
            "last song",
            "back song",
            "play",
            "play music",
            "pause",
            "pause music",
            "stop music",
            "mute music",
            "unmute music",
            "volume up",
            "volume down",
            "louder",
            "quieter",
            "next five songs",
            "next songs",
            "song list",
            "open visor mode",
            "visor mode",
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

        private val WAKE_PHRASES = listOf(
            "hey intercom",
            "ok intercom",
            "hello intercom",
            "hey enter com",
            "hey rider",
            "hey music"
        )
    }

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private val enabled = AtomicBoolean(true)
    private val ready = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val audioQueue = ArrayBlockingQueue<ShortArray>(32)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: Thread? = null

    @Volatile
    var isCommandWindowOpen = false
        private set

    @Volatile
    private var awakeUntilMs = 0L

    @Volatile
    private var lastCommandTimeMs = 0L

    @Volatile
    private var ignoreAudioUntilMs = 0L

    private val resetBadgeRunnable = Runnable {
        if (!isCommandWindowOpen && !released.get()) {
            onStateChanged(if (enabled.get() && ready.get()) "VOICE CMD: READY" else "VOICE CMD: OFF", false)
        }
    }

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

    fun isReady(): Boolean = ready.get()

    /** Lets user tap the Voice Cmd badge to speak a command directly without wake phrase. */
    fun triggerManualListen() {
        if (!enabled.get() || !ready.get() || released.get()) return
        val now = System.currentTimeMillis()
        isCommandWindowOpen = true
        awakeUntilMs = now + 5000L
        ignoreAudioUntilMs = now + 260L
        mainHandler.removeCallbacks(resetBadgeRunnable)
        try { recognizer?.reset() } catch (_: Throwable) {}
        audioQueue.clear()
        onWakeTriggered()
        onStateChanged("LISTENING...", true)
    }

    fun feedAudioFrame(pcm: ShortArray) {
        if (!enabled.get() || !ready.get() || released.get()) return
        if (System.currentTimeMillis() < ignoreAudioUntilMs) return
        if (!audioQueue.offer(pcm)) {
            audioQueue.poll()
            audioQueue.offer(pcm)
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
                    try { rec.reset() } catch (_: Throwable) {}
                    onStateChanged("VOICE CMD: READY", false)
                }

                try {
                    val isFinal = rec.acceptWaveForm(frame, frame.size)
                    val jsonStr = if (isFinal) rec.result else rec.partialResult
                    val text = extractText(jsonStr, isFinal)
                    if (text.isNotBlank() && text != "[unk]") {
                        handleTranscript(rec, text, isFinal)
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

    private fun handleTranscript(rec: Recognizer, text: String, isFinal: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastCommandTimeMs < 1300L) return

        if (!isCommandWindowOpen) {
            val matchedWake = WAKE_PHRASES.firstOrNull { text.contains(it) }
            if (matchedWake != null) {
                val afterWake = text.substringAfter(matchedWake).trim()
                val sameBreathCmd = if (afterWake.isNotBlank()) matchCommand(afterWake) else null
                if (sameBreathCmd != null) {
                    fireCommand(sameBreathCmd.first, sameBreathCmd.second)
                    return
                }

                isCommandWindowOpen = true
                awakeUntilMs = now + 5000L
                ignoreAudioUntilMs = now + 320L
                mainHandler.removeCallbacks(resetBadgeRunnable)
                audioQueue.clear()
                try { rec.reset() } catch (_: Throwable) {}
                onWakeTriggered()
                onStateChanged("LISTENING...", true)
            }
            return
        }

        // Command window is open — strip any leftover wake phrase and match command
        var cleaned = text
        for (w in WAKE_PHRASES) {
            cleaned = cleaned.replace(w, " ")
        }
        cleaned = cleaned.trim()
        if (cleaned.isBlank() || cleaned == "[unk]") return

        val matched = matchCommand(cleaned)
        if (matched != null) {
            fireCommand(matched.first, matched.second)
        } else if (isFinal) {
            awakeUntilMs = now + 2200L
        }
    }

    private fun matchCommand(text: String): Pair<String, String>? {
        return when {
            text.contains("next five") || text.contains("next songs") || text.contains("song list") ->
                "next_five_songs" to "NEXT 5 SONGS"
            text.contains("next song") || text == "next" ->
                "next_song" to "NEXT SONG"
            text.contains("previous") || text.contains("last song") || text.contains("back song") ->
                "previous_song" to "PREV SONG"
            text.contains("unmute music") ->
                "unmute_music" to "MUSIC ON"
            text.contains("mute music") ->
                "mute_music" to "MUSIC MUTED"
            text.contains("pause") || text.contains("stop music") ->
                "pause_music" to "PAUSED"
            text.contains("play") ->
                "play_music" to "PLAYING"
            text.contains("volume up") || text.contains("louder") ->
                "volume_up" to "VOL UP"
            text.contains("volume down") || text.contains("quieter") ->
                "volume_down" to "VOL DOWN"
            text.contains("open visor") || text.contains("visor mode") ->
                "mode_visor" to "VISOR MODE"
            text.contains("city mode") ->
                "mode_city" to "CITY MODE"
            text.contains("traffic mode") ->
                "mode_traffic" to "TRAFFIC MODE"
            text.contains("unmute mic") ->
                "unmute_mic" to "MIC ON"
            text.contains("mute mic") ->
                "mute_mic" to "MIC MUTED"
            text.contains("auto speed on") ->
                "auto_speed_on" to "SPEED ON"
            text.contains("auto speed off") ->
                "auto_speed_off" to "SPEED OFF"
            text.contains("check battery") ->
                "check_battery" to "BATTERY"
            text.contains("check speed") ->
                "check_speed" to "SPEED"
            else -> null
        }
    }

    private fun fireCommand(cmd: String, badgeLabel: String) {
        lastCommandTimeMs = System.currentTimeMillis()
        isCommandWindowOpen = false
        awakeUntilMs = 0L
        audioQueue.clear()
        try { recognizer?.reset() } catch (_: Throwable) {}
        onStateChanged("CMD: $badgeLabel", false)
        mainHandler.removeCallbacks(resetBadgeRunnable)
        mainHandler.postDelayed(resetBadgeRunnable, 2200L)
        onCommandRecognized(cmd, badgeLabel)
    }

    fun release() {
        released.set(true)
        ready.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        workerThread?.interrupt()
        workerThread = null
        try { recognizer?.close() } catch (_: Throwable) {}
        try { model?.close() } catch (_: Throwable) {}
        recognizer = null
        model = null
    }
}
