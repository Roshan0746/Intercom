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
import kotlin.math.sqrt

class VoiceCommandEngine(
    private val context: Context,
    private val onWakeTriggered: () -> Unit,
    private val onListenTimeout: () -> Unit,
    private val onCommandRecognized: (command: String, spokenLabel: String) -> Unit,
    private val onStateChanged: (statusLabel: String, isAwake: Boolean) -> Unit,
    private val onDebugTranscript: (heardText: String, micPct: Int) -> Unit
) {
    companion object {
        // Batch 6 * 320 samples = 1920 samples (120ms) per JNI call for smooth real-time decoding
        private const val CHUNK_SAMPLES = 1920
        private const val MAX_QUEUED_CHUNKS = 30 // ~3.6s cushion so zero syllables drop

        // Broad phonetic wake phrases covering Indian-English & US-English small Vosk output
        private val WAKE_PATTERNS = listOf(
            // "Hey Intercom" and common small-model phonetic variants
            "hey intercom", "ok intercom", "okay intercom", "hello intercom", "hi intercom",
            "intercom", "inter com", "enter com", "enter come", "inter come", "in to come",
            "into come", "in ter com", "inner com", "in term", "hey in term", "hey telecom",
            "hey internal", "hey internet", "a intercom", "hey enter", "hey into", "hey in",
            // "Hey Rider" and phonetic variants
            "hey rider", "ok rider", "okay rider", "hello rider", "hi rider",
            "hey writer", "ok writer", "hello writer", "hey raider", "ok raider",
            "hey ride", "ok ride", "hey right there", "hey rather", "hey rada",
            // "Hey Music" and easy universal fallbacks
            "hey music", "ok music", "okay music", "hello music", "hi music", "a music",
            "hey buddy", "ok buddy", "okay buddy", "hello buddy",
            "hey bro", "ok bro", "hey jarvis", "ok jarvis", "assistant", "wake up"
        )

        // Stricter standalone check for short phrases so casual conversation rarely false-triggers
        private val STRICT_WAKE_PREFIXES = listOf("hey ", "ok ", "okay ", "hello ", "hi ", "a ")
    }

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private val enabled = AtomicBoolean(true)
    private val directMode = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    // Accumulator on producer thread -> 120ms chunks
    private val chunkAccum = ShortArray(CHUNK_SAMPLES)
    private var chunkPos = 0

    // Software AGC state (only affects the copy Vosk receives; never touches intercom voice)
    private var smoothAgcGain = 2.0f
    private var lastDebugEmitMs = 0L

    private val audioQueue = ArrayBlockingQueue<ShortArray>(MAX_QUEUED_CHUNKS)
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

    @Volatile
    private var lastHeardSent = ""

    private val resetBadgeRunnable = Runnable {
        if (!isCommandWindowOpen && !released.get()) {
            val base = when {
                !enabled.get() -> "VOICE CMD: OFF"
                ready.get() -> if (directMode.get()) "DIRECT: READY" else "VOICE CMD: READY"
                else -> "VOICE CMD: LOADING..."
            }
            onStateChanged(base, false)
        }
    }

    fun initializeAsync() {
        onStateChanged("VOICE CMD: LOADING...", false)
        onDebugTranscript("Loading offline voice engine...", 0)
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
                        // Open-vocabulary recognizer: NEVER silently drops "intercom", "rider", "visor", "unmute"!
                        recognizer = Recognizer(unpackedModel, 16000.0f)
                        // Default maxAlternatives is 0
                        ready.set(true)
                        startWorker()
                        val label = when {
                            !enabled.get() -> "VOICE CMD: OFF"
                            directMode.get() -> "DIRECT: READY"
                            else -> "VOICE CMD: READY"
                        }
                        onStateChanged(label, false)
                        onDebugTranscript("Say 'Hey Intercom' or 'Hey Rider'", 0)
                    } catch (t: Throwable) {
                        ready.set(false)
                        onStateChanged("VOICE CMD: ERROR", false)
                        onDebugTranscript("Init failed: ${t.javaClass.simpleName}", 0)
                    }
                },
                { err ->
                    ready.set(false)
                    onStateChanged("VOICE CMD: NO MODEL", false)
                    onDebugTranscript("Model missing: ${err?.message ?: "rebuild APK"}", 0)
                }
            )
        } catch (t: Throwable) {
            ready.set(false)
            onStateChanged("VOICE CMD: ERROR", false)
            onDebugTranscript("Unavailable: ${t.javaClass.simpleName}", 0)
        }
    }

    fun setEnabled(isOn: Boolean) {
        val changed = enabled.getAndSet(isOn) != isOn
        if (!isOn) {
            isCommandWindowOpen = false
            awakeUntilMs = 0L
            audioQueue.clear()
            chunkPos = 0
        }
        if (changed) {
            val label = when {
                !isOn -> "VOICE CMD: OFF"
                ready.get() -> if (directMode.get()) "DIRECT: READY" else "VOICE CMD: READY"
                else -> "VOICE CMD: LOADING..."
            }
            onStateChanged(label, false)
        }
    }

    fun setDirectMode(isDirect: Boolean) {
        val changed = directMode.getAndSet(isDirect) != isDirect
        if (changed && enabled.get() && ready.get() && !isCommandWindowOpen) {
            onStateChanged(if (isDirect) "DIRECT: READY" else "VOICE CMD: READY", false)
            onDebugTranscript(
                if (isDirect) "Direct mode: say 'next song', 'pause', 'volume up'"
                else "Say 'Hey Intercom' or 'Hey Rider'",
                0
            )
        }
    }

    fun isReady(): Boolean = ready.get()

    /** Suppresses mic feeding briefly so wake chime or TTS voice never re-triggers Vosk. */
    fun pauseListeningFor(durationMs: Long) {
        val target = System.currentTimeMillis() + durationMs
        if (target > ignoreAudioUntilMs) {
            ignoreAudioUntilMs = target
        }
        audioQueue.clear()
        chunkPos = 0
    }

    /** Tap-to-speak trigger: opens command window immediately and plays rising wake chime. */
    fun triggerManualListen() {
        if (!enabled.get() || !ready.get() || released.get()) {
            onDebugTranscript("Voice engine not ready yet", 0)
            return
        }
        val now = System.currentTimeMillis()
        isCommandWindowOpen = true
        awakeUntilMs = now + 6200L
        pauseListeningFor(460L) // Let rising 3-note chime play cleanly before listening
        mainHandler.removeCallbacks(resetBadgeRunnable)
        try { recognizer?.reset() } catch (_: Throwable) {}
        onWakeTriggered()
        onStateChanged("LISTENING...", true)
        onDebugTranscript("Listening... speak a command now!", 0)
    }

    fun feedAudioFrame(pcm: ShortArray) {
        if (!enabled.get() || !ready.get() || released.get()) return
        if (System.currentTimeMillis() < ignoreAudioUntilMs) return

        var srcPos = 0
        while (srcPos < pcm.size) {
            val copyLen = minOf(CHUNK_SAMPLES - chunkPos, pcm.size - srcPos)
            System.arraycopy(pcm, srcPos, chunkAccum, chunkPos, copyLen)
            chunkPos += copyLen
            srcPos += copyLen

            if (chunkPos == CHUNK_SAMPLES) {
                // Make a boosted copy for Vosk so quiet Bluetooth SCO earbud mics are crystal clear
                val boosted = chunkAccum.copyOf()
                val micPct = normalizeForVosk(boosted)
                val now = System.currentTimeMillis()
                if (now - lastDebugEmitMs >= 260L) {
                    lastDebugEmitMs = now
                    onDebugTranscript(lastHeardSent, micPct)
                }

                if (!audioQueue.offer(boosted)) {
                    audioQueue.poll()
                    audioQueue.offer(boosted)
                }
                chunkPos = 0
            }
        }
    }

    /**
     * Gentle automatic gain control specifically for Vosk input:
     * Bluetooth HFP/SCO mics often output very low amplitude (~300-900 RMS).
     * Scaling up quiet speech to ~4500 RMS makes wake-word & command detection dramatically better.
     */
    private fun normalizeForVosk(samples: ShortArray): Int {
        var sumSq = 0.0
        for (s in samples) {
            val v = s.toDouble()
            sumSq += v * v
        }
        val rms = sqrt(sumSq / samples.size.coerceAtLeast(1)).toFloat()

        // Only boost when there's meaningful signal above dead silence
        val desiredGain = if (rms > 180f) {
            (4600f / rms).coerceIn(1.0f, 6.0f)
        } else {
            1.5f
        }
        smoothAgcGain = smoothAgcGain * 0.72f + desiredGain * 0.28f

        for (i in samples.indices) {
            val scaled = (samples[i] * smoothAgcGain).toInt()
            // Soft clamp to avoid harsh digital wrap
            samples[i] = scaled.coerceIn(-30000, 30000).toShort()
        }

        // Convert boosted RMS to readable 0..100% UI indicator
        val boostedRms = rms * smoothAgcGain
        return ((boostedRms / 6000f) * 100f).toInt().coerceIn(0, 100)
    }

    private fun startWorker() {
        if (workerThread?.isAlive == true) return
        workerThread = Thread({
            while (!released.get()) {
                val chunk = try {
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
                    onListenTimeout()
                    onStateChanged(if (directMode.get()) "DIRECT: READY" else "VOICE CMD: READY", false)
                    lastHeardSent = "Timed out — say 'Hey Intercom' again"
                    onDebugTranscript(lastHeardSent, 0)
                }

                if (now < ignoreAudioUntilMs) continue

                try {
                    val isFinal = rec.acceptWaveForm(chunk, chunk.size)
                    val jsonStr = if (isFinal) rec.result else rec.partialResult
                    val text = extractText(jsonStr, isFinal)
                    if (text.isNotBlank() && text != "the" && text != "uh" && text != "hum") {
                        lastHeardSent = text
                        onDebugTranscript(text, -1)
                        handleTranscript(rec, text, isFinal)
                    }
                } catch (_: Throwable) {
                }
            }
        }, "Intercom-Vosk").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    private fun extractText(jsonStr: String?, isFinal: Boolean): String {
        if (jsonStr.isNullOrBlank()) return ""
        return try {
            val obj = JSONObject(jsonStr)
            val raw = if (isFinal) obj.optString("text", "") else obj.optString("partial", "")
            raw.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun findWakePhrase(text: String): String? {
        for (phrase in WAKE_PATTERNS) {
            if (text.contains(phrase)) {
                // Guard against ultra-short "hey in" matching "hey in the morning" unless near end or followed by command
                if (phrase == "hey in" || phrase == "hey into") {
                    if (text == phrase || text.contains("com") || text.contains("come") || text.contains("term")) {
                        return phrase
                    }
                    continue
                }
                // Guard against "rider" without greeting unless explicit phrase match
                return phrase
            }
        }
        // Extra fuzzy catch: any greeting prefix + words starting with "inter", "enter", "ride", "writ", "musi"
        val padded = " $text "
        for (prefix in STRICT_WAKE_PREFIXES) {
            val pIdx = padded.indexOf(" $prefix")
            if (pIdx >= 0) {
                val tail = padded.substring(pIdx + prefix.length + 1).trim()
                if (tail.startsWith("inter") || tail.startsWith("enter") || tail.startsWith("in ter") ||
                    tail.startsWith("in to") || tail.startsWith("into") || tail.startsWith("rider") ||
                    tail.startsWith("writer") || tail.startsWith("raider") || tail.startsWith("music") ||
                    tail.startsWith("buddy") || tail.startsWith("jarvis") || tail.startsWith("assist")
                ) {
                    val firstWord = tail.split(" ").firstOrNull() ?: tail
                    return "$prefix$firstWord"
                }
            }
        }
        return null
    }

    private fun handleTranscript(rec: Recognizer, text: String, isFinal: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastCommandTimeMs < 1100L) return

        // In Direct Mode (optional), allow commands directly without saying a wake word
        if (!isCommandWindowOpen && directMode.get()) {
            val directCmd = matchCommand(text)
            if (directCmd != null) {
                fireCommand(directCmd.first, directCmd.second)
                return
            }
        }

        if (!isCommandWindowOpen) {
            val matchedWake = findWakePhrase(text)
            if (matchedWake != null) {
                val afterWake = text.substringAfter(matchedWake, "").trim()
                val sameBreathCmd = if (afterWake.isNotBlank()) matchCommand(afterWake) else null
                if (sameBreathCmd != null) {
                    fireCommand(sameBreathCmd.first, sameBreathCmd.second)
                    return
                }

                // Open 6-second command window + rising triple wake chime + music auto-duck!
                isCommandWindowOpen = true
                awakeUntilMs = now + 6200L
                pauseListeningFor(500L) // Don't feed our own wake chime back into Vosk
                mainHandler.removeCallbacks(resetBadgeRunnable)
                try { rec.reset() } catch (_: Throwable) {}
                onWakeTriggered()
                onStateChanged("LISTENING...", true)
                lastHeardSent = "Activated! Speak command now..."
                onDebugTranscript(lastHeardSent, -1)
            }
            return
        }

        // Command window is open — strip any leftover wake phrase tokens and match command
        var cleaned = text
        for (w in WAKE_PATTERNS) {
            if (cleaned.contains(w)) {
                cleaned = cleaned.replace(w, " ")
            }
        }
        cleaned = cleaned.replace(Regex("\\s+"), " ").trim()
        if (cleaned.isBlank()) return

        val matched = matchCommand(cleaned)
        if (matched != null) {
            fireCommand(matched.first, matched.second)
        } else if (isFinal) {
            // Keep window open a bit longer if user paused mid-phrase
            awakeUntilMs = maxOf(awakeUntilMs, now + 2200L)
        }
    }

    private fun matchCommand(text: String): Pair<String, String>? {
        return when {
            text.contains("next five") || text.contains("next 5") || text.contains("five song") ||
                text.contains("5 song") || text.contains("song list") || text.contains("playlist") ||
                text.contains("upcoming") || text.contains("next songs") || text.contains("queue") ->
                "next_five_songs" to "NEXT 5 SONGS"

            text.contains("next song") || text.contains("next track") || text.contains("skip song") ||
                text == "next" || text == "skip" || text.contains("change song") ->
                "next_song" to "NEXT SONG"

            text.contains("previous") || text.contains("last song") || text.contains("back song") ||
                text.contains("prev song") || text == "previous" || text == "back" ->
                "previous_song" to "PREV SONG"

            text.contains("unmute music") || text.contains("music on") || text.contains("resume music") ->
                "unmute_music" to "MUSIC ON"

            text.contains("mute music") || text.contains("music off") || text.contains("quiet music") ->
                "mute_music" to "MUSIC MUTED"

            text.contains("pause") || text.contains("stop music") || text.contains("stop song") ||
                text.contains("paws") || text.contains("boss music") ->
                "pause_music" to "PAUSED"

            text.contains("play music") || text.contains("play song") || text.contains("start music") ||
                text.contains("resume") || text == "play" ->
                "play_music" to "PLAYING"

            text.contains("volume up") || text.contains("sound up") || text.contains("increase volume") ||
                text.contains("louder") || text.contains("raise volume") || text.contains("turn up") ||
                text.contains("more volume") ->
                "volume_up" to "VOL UP"

            text.contains("volume down") || text.contains("sound down") || text.contains("decrease volume") ||
                text.contains("lower volume") || text.contains("quieter") || text.contains("turn down") ||
                text.contains("less volume") ->
                "volume_down" to "VOL DOWN"

            text.contains("open visor") || text.contains("visor mode") || text.contains("why sir") ||
                text.contains("highway mode") || text.contains("wind mode") ->
                "mode_visor" to "VISOR MODE"

            text.contains("city mode") || text.contains("closed mode") || text.contains("normal mode") ->
                "mode_city" to "CITY MODE"

            text.contains("traffic mode") || text.contains("horn mode") ->
                "mode_traffic" to "TRAFFIC MODE"

            text.contains("unmute mic") || text.contains("mic on") || text.contains("mike on") ->
                "unmute_mic" to "MIC ON"

            text.contains("mute mic") || text.contains("mic off") || text.contains("mike off") ->
                "mute_mic" to "MIC MUTED"

            text.contains("auto speed on") || text.contains("speed mode on") ->
                "auto_speed_on" to "SPEED ON"

            text.contains("auto speed off") || text.contains("speed mode off") ->
                "auto_speed_off" to "SPEED OFF"

            text.contains("battery") || text.contains("charge") ->
                "check_battery" to "BATTERY"

            text.contains("check speed") || text.contains("my speed") || text.contains("what speed") || text == "speed" ->
                "check_speed" to "SPEED"

            else -> null
        }
    }

    private fun fireCommand(cmd: String, badgeLabel: String) {
        lastCommandTimeMs = System.currentTimeMillis()
        isCommandWindowOpen = false
        awakeUntilMs = 0L
        val muteMs = if (cmd == "next_five_songs") 5200L else 1400L
        pauseListeningFor(muteMs)
        try { recognizer?.reset() } catch (_: Throwable) {}
        onStateChanged("CMD: $badgeLabel", false)
        lastHeardSent = "Executed: $badgeLabel"
        onDebugTranscript(lastHeardSent, -1)
        mainHandler.removeCallbacks(resetBadgeRunnable)
        mainHandler.postDelayed(resetBadgeRunnable, 2400L)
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
