package com.intercom.app.audio

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.concurrent.atomic.AtomicBoolean

class VoiceCommandEngine(
    private val context: Context,
    private val onRequestPauseMic: (onReleased: () -> Unit) -> Unit,
    private val onRequestResumeMic: () -> Unit,
    private val onWakeTriggered: () -> Unit,
    private val onListenFinishedNoCommand: () -> Unit,
    private val onCommandRecognized: (command: String, argInt: Int, badgeLabel: String) -> Unit,
    private val onStateChanged: (statusLabel: String, isAwake: Boolean) -> Unit,
    private val onDebugTranscript: (heardText: String, micPct: Int) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val enabled = AtomicBoolean(true)
    private val released = AtomicBoolean(false)

    private var recognizer: SpeechRecognizer? = null
    private var usingOnDevice = false
    private var fallbackTried = false
    private var engineLabel = "Checking..."
    private var sessionActive = false
    private var commandMatchedThisSession = false

    @Volatile
    var isCommandWindowOpen = false
        private set

    private val timeoutRunnable = Runnable {
        if (isCommandWindowOpen && !released.get()) {
            onDebugTranscript("Timed out — tap again to speak", 0)
            finishSession(matched = false, badgeAfter = null)
        }
    }

    private val resetBadgeRunnable = Runnable {
        if (!isCommandWindowOpen && !released.get()) {
            onStateChanged(idleBadgeLabel(), false)
        }
    }

    fun getEngineLabel(): String = engineLabel

    private fun idleBadgeLabel(): String {
        if (!enabled.get()) return "VOICE CMD: OFF"
        return when {
            engineLabel.startsWith("On-Device") -> "VOICE: OFFLINE"
            engineLabel.startsWith("Phone Voice") -> "VOICE: READY"
            engineLabel == "Unavailable" -> "VOICE: N/A"
            else -> "VOICE: READY"
        }
    }

    fun initialize() {
        mainHandler.post {
            detectEngineCapability()
            onStateChanged(idleBadgeLabel(), false)
            onDebugTranscript("Tap 'TAP TO SPEAK' and say a command", 0)
        }
    }

    private fun detectEngineCapability() {
        engineLabel = try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(context) -> "On-Device (Offline)"
                SpeechRecognizer.isRecognitionAvailable(context) -> "Phone Voice Service"
                else -> "Unavailable"
            }
        } catch (_: Throwable) {
            "Unavailable"
        }
    }

    fun setEnabled(isOn: Boolean) {
        enabled.set(isOn)
        if (!isOn) {
            cancelSession()
        }
        mainHandler.post {
            onStateChanged(idleBadgeLabel(), false)
        }
    }

    /**
     * Triggers a single high-accuracy built-in speech session:
     * 1) Duck music + play rising 3-note wake chime + buzz
     * 2) Wait 360ms so chime finishes cleanly in earbuds
     * 3) Release AudioRecord safely (keeping AudioTrack & BT earbuds connected)
     * 4) Launch SpeechRecognizer (On-Device offline first, auto fallback if needed)
     */
    fun triggerListen() {
        if (released.get() || !enabled.get()) {
            onDebugTranscript("Voice commands are turned off", 0)
            return
        }
        mainHandler.post {
            detectEngineCapability()
            if (engineLabel == "Unavailable") {
                onStateChanged("VOICE: N/A", false)
                onDebugTranscript("Phone speech service not installed (install Google app)", 0)
                return@post
            }
            if (sessionActive) {
                cancelSession()
                return@post
            }

            sessionActive = true
            isCommandWindowOpen = true
            commandMatchedThisSession = false
            fallbackTried = false

            mainHandler.removeCallbacks(resetBadgeRunnable)
            mainHandler.removeCallbacks(timeoutRunnable)

            onWakeTriggered()
            onStateChanged("LISTENING...", true)
            onDebugTranscript("Starting mic...", 0)

            // Let the 330ms wake chime finish before handing mic over to SpeechRecognizer
            mainHandler.postDelayed({
                if (!sessionActive || released.get()) return@postDelayed
                onRequestPauseMic {
                    mainHandler.post {
                        if (!sessionActive || released.get()) {
                            onRequestResumeMic()
                            return@post
                        }
                        val preferOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
                        startRecognizerInternal(useOnDevice = preferOnDevice)
                    }
                }
            }, 380L)
        }
    }

    fun cancelSession() {
        mainHandler.post {
            if (sessionActive || isCommandWindowOpen) {
                finishSession(matched = false, badgeAfter = null, playTimeoutTone = false)
            }
        }
    }

    private fun startRecognizerInternal(useOnDevice: Boolean) {
        destroyRecognizerOnly()
        usingOnDevice = useOnDevice

        try {
            recognizer = if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                engineLabel = "On-Device (Offline)"
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context.applicationContext)
            } else {
                engineLabel = "Phone Voice Service"
                SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            }

            recognizer?.setRecognitionListener(buildListener())

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            }

            mainHandler.removeCallbacks(timeoutRunnable)
            mainHandler.postDelayed(timeoutRunnable, 7000L)
            recognizer?.startListening(intent)
            onDebugTranscript("Speak now... ($engineLabel)", 0)
        } catch (t: Throwable) {
            if (useOnDevice && !fallbackTried && SpeechRecognizer.isRecognitionAvailable(context)) {
                fallbackTried = true
                startRecognizerInternal(useOnDevice = false)
            } else {
                onDebugTranscript("Could not start: ${t.javaClass.simpleName}", 0)
                finishSession(matched = false, badgeAfter = "VOICE ERROR")
            }
        }
    }

    private fun buildListener(): RecognitionListener {
        return object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!sessionActive) return
                onStateChanged("LISTENING...", true)
                onDebugTranscript("Speak command now ($engineLabel)", 5)
            }

            override fun onBeginningOfSpeech() {
                if (!sessionActive) return
                mainHandler.removeCallbacks(timeoutRunnable)
                mainHandler.postDelayed(timeoutRunnable, 6000L)
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (!sessionActive) return
                // Map typical SpeechRecognizer rmsdB (-2..12) to 0..100%
                val pct = (((rmsdB + 2f) / 14f) * 100f).toInt().coerceIn(0, 100)
                onDebugTranscript("", pct)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                if (!sessionActive) return
                onStateChanged("CHECKING...", true)
            }

            override fun onError(error: Int) {
                if (!sessionActive || released.get()) return

                // Auto fallback from On-Device to default Phone Voice Service if offline pack missing
                val shouldFallback = usingOnDevice && !fallbackTried &&
                    (error == 12 || error == 13 || error == 11 || error == 14 ||
                        error == SpeechRecognizer.ERROR_SERVER) &&
                    SpeechRecognizer.isRecognitionAvailable(context)

                if (shouldFallback) {
                    fallbackTried = true
                    onDebugTranscript("Offline pack missing, trying phone voice...", 0)
                    startRecognizerInternal(useOnDevice = false)
                    return
                }

                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that — try speaking clearly"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard — tap again"
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "No internet & offline English pack missing"
                    SpeechRecognizer.ERROR_AUDIO -> "Mic busy — please try again"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow Microphone permission"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice service busy — wait 1s and retry"
                    12, 13 -> "Download offline English in Google app settings"
                    else -> "Voice error ($error) — tap to retry"
                }
                onDebugTranscript(msg, 0)
                finishSession(matched = false, badgeAfter = null)
            }

            override fun onResults(results: Bundle?) {
                if (!sessionActive || commandMatchedThisSession) return
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                if (list.isEmpty()) {
                    onDebugTranscript("No words detected", 0)
                    finishSession(matched = false, badgeAfter = null)
                    return
                }

                val topText = list.first()
                for (candidate in list) {
                    val match = parseCommand(candidate)
                    if (match != null) {
                        commandMatchedThisSession = true
                        onDebugTranscript("Heard: '$candidate' -> ${match.third}", 0)
                        finishSession(matched = true, badgeAfter = "CMD: ${match.third}")
                        onCommandRecognized(match.first, match.second, match.third)
                        return
                    }
                }

                onDebugTranscript("Heard '$topText' (no matching command)", 0)
                finishSession(matched = false, badgeAfter = "UNKNOWN CMD")
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!sessionActive || commandMatchedThisSession) return
                val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val partial = list.firstOrNull()?.trim().orEmpty()
                if (partial.isNotBlank()) {
                    onDebugTranscript("Hearing: $partial", -1)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        }
    }

    private fun finishSession(
        matched: Boolean,
        badgeAfter: String?,
        playTimeoutTone: Boolean = true
    ) {
        mainHandler.removeCallbacks(timeoutRunnable)
        sessionActive = false
        isCommandWindowOpen = false
        destroyRecognizerOnly()
        onRequestResumeMic()

        if (!matched && playTimeoutTone) {
            onListenFinishedNoCommand()
        }

        if (badgeAfter != null) {
            onStateChanged(badgeAfter, false)
            mainHandler.removeCallbacks(resetBadgeRunnable)
            mainHandler.postDelayed(resetBadgeRunnable, 2400L)
        } else {
            onStateChanged(idleBadgeLabel(), false)
        }
    }

    private fun destroyRecognizerOnly() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        recognizer = null
    }

    /**
     * Parses natural English phrases into Triple(commandId, argInt, shortBadgeLabel).
     * Checks specific/multi-word phrases before short words to avoid false hits.
     */
    private fun parseCommand(raw: String): Triple<String, Int, String>? {
        val text = raw.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank()) return null

        // Helper for whole-word contains
        val padded = " $text "
        fun hasWord(w: String): Boolean = padded.contains(" $w ")

        // 0. Cancel / dismiss
        if (text == "cancel" || text == "never mind" || text == "nothing" || text == "close") {
            return Triple("cancel", 0, "CANCELLED")
        }

        // 1. Exact music volume percentage (e.g. "music volume 60", "set volume to 30 percent")
        if (text.contains("volume")) {
            val numMatch = Regex("(\\d{1,3})").find(text)
            if (numMatch != null) {
                val pct = numMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 100)
                if (pct != null) {
                    return Triple("volume_set", pct, "VOL $pct%")
                }
            }
        }

        // 2. Next 5 songs / queue readout
        if (text.contains("next five") || text.contains("next 5") || text.contains("five song") ||
            text.contains("5 song") || text.contains("song list") || text.contains("upcoming") ||
            text.contains("next songs") || text.contains("queue") || text.contains("playlist")
        ) {
            return Triple("next_five_songs", 0, "NEXT 5 SONGS")
        }

        // 3. Current playing song
        if (text.contains("what song") || text.contains("which song") ||
            text.contains("current song") || text.contains("now playing") ||
            text.contains("song name")
        ) {
            return Triple("current_song", 0, "NOW PLAYING")
        }

        // 4. Friend / Intercom voice volume
        if (text.contains("friend") || text.contains("voice volume") || text.contains("intercom volume")) {
            if (text.contains("up") || text.contains("increase") || text.contains("louder") || text.contains("high")) {
                return Triple("friend_vol_up", 0, "FRIEND VOL +")
            }
            if (text.contains("down") || text.contains("decrease") || text.contains("lower") || text.contains("low")) {
                return Triple("friend_vol_down", 0, "FRIEND VOL -")
            }
        }

        // 5. Track navigation
        if (text.contains("previous") || text.contains("last song") || text.contains("back song") ||
            text.contains("go back") || text.contains("prev song") || hasWord("prev") || hasWord("back")
        ) {
            return Triple("previous_song", 0, "PREV SONG")
        }
        if (text.contains("next song") || text.contains("next track") || text.contains("skip song") ||
            text.contains("change song") || hasWord("next") || hasWord("skip")
        ) {
            return Triple("next_song", 0, "NEXT SONG")
        }

        // 6. Music mute / unmute / pause / play
        if (text.contains("unmute music") || text.contains("music on") || text.contains("music unmute")) {
            return Triple("unmute_music", 0, "MUSIC ON")
        }
        if (text.contains("mute music") || text.contains("music off") || text.contains("music mute") ||
            text.contains("silence music")
        ) {
            return Triple("mute_music", 0, "MUSIC MUTED")
        }
        if (text.contains("pause") || text.contains("stop music") || text.contains("stop song") ||
            text.contains("stop playing") || text == "stop"
        ) {
            return Triple("pause_music", 0, "PAUSED")
        }
        if (text.contains("play music") || text.contains("play song") || text.contains("start music") ||
            text.contains("resume") || hasWord("play")
        ) {
            return Triple("play_music", 0, "PLAYING")
        }

        // 7. Music volume relative
        if (text.contains("volume up") || text.contains("increase volume") || text.contains("sound up") ||
            text.contains("raise volume") || text.contains("turn up") || hasWord("louder") ||
            text.contains("more volume") || text.contains("full volume")
        ) {
            return if (text.contains("full volume")) {
                Triple("volume_set", 100, "VOL 100%")
            } else {
                Triple("volume_up", 0, "VOL UP")
            }
        }
        if (text.contains("volume down") || text.contains("decrease volume") || text.contains("sound down") ||
            text.contains("lower volume") || text.contains("turn down") || hasWord("quieter") ||
            text.contains("less volume")
        ) {
            return Triple("volume_down", 0, "VOL DOWN")
        }

        // 8. Riding Modes
        if (text.contains("open visor") || text.contains("visor mode") || text.contains("highway mode") ||
            text.contains("wind mode")
        ) {
            return Triple("mode_visor", 0, "VISOR MODE")
        }
        if (text.contains("city mode") || text.contains("closed visor") || text.contains("normal mode")) {
            return Triple("mode_city", 0, "CITY MODE")
        }
        if (text.contains("traffic mode") || text.contains("horn mode")) {
            return Triple("mode_traffic", 0, "TRAFFIC MODE")
        }

        // 9. Mic Mute / Unmute
        if (text.contains("unmute mic") || text.contains("mic on") || text.contains("mike on") ||
            text.contains("unmute microphone") || text.contains("unmute")
        ) {
            return Triple("unmute_mic", 0, "MIC ON")
        }
        if (text.contains("mute mic") || text.contains("mic off") || text.contains("mike off") ||
            text.contains("mute microphone") || text == "mute"
        ) {
            return Triple("mute_mic", 0, "MIC MUTED")
        }

        // 10. Auto-Speed & Live Stats
        if (text.contains("auto speed on") || text.contains("speed mode on")) {
            return Triple("auto_speed_on", 0, "SPEED ON")
        }
        if (text.contains("auto speed off") || text.contains("speed mode off")) {
            return Triple("auto_speed_off", 0, "SPEED OFF")
        }
        if (text.contains("battery") || text.contains("charge")) {
            return Triple("check_battery", 0, "BATTERY")
        }
        if (text.contains("speed")) {
            return Triple("check_speed", 0, "SPEED")
        }

        return null
    }

    fun release() {
        released.set(true)
        sessionActive = false
        isCommandWindowOpen = false
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post { destroyRecognizerOnly() }
    }
}
