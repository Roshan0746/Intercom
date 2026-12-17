package com.intercom.app.service

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.intercom.app.MainActivity
import com.intercom.app.R
import com.intercom.app.audio.AudioEngine
import com.intercom.app.audio.BluetoothAudioRouter
import com.intercom.app.audio.DspConfig
import com.intercom.app.audio.MusicDecoder
import com.intercom.app.audio.VoiceAnnouncer
import com.intercom.app.audio.VoiceCommandEngine
import com.intercom.app.location.SpeedTracker
import kotlin.math.roundToInt

class IntercomService : Service(), AudioEngine.EngineListener {

    companion object {
        const val CHANNEL_ID = "intercom_live_channel_v3"
        const val NOTIFICATION_ID = 101

        const val PREFS_NAME = "intercom_prefs"
        const val KEY_EXPLICITLY_KILLED = "explicitly_killed"
        const val KEY_IS_HOST = "is_host"
        const val KEY_MANUAL_IP = "manual_ip"

        const val ACTION_START = "com.intercom.app.ACTION_START"
        const val ACTION_START_SELF_TEST = "com.intercom.app.ACTION_START_SELF_TEST"
        const val ACTION_STOP_SELF_TEST = "com.intercom.app.ACTION_STOP_SELF_TEST"
        const val ACTION_UPDATE_DSP = "com.intercom.app.ACTION_UPDATE_DSP"
        const val ACTION_TOGGLE_MUTE = "com.intercom.app.ACTION_TOGGLE_MUTE"
        const val ACTION_TOGGLE_MUSIC_ONLY = "com.intercom.app.ACTION_TOGGLE_MUSIC_ONLY"
        const val ACTION_SYNC_BT = "com.intercom.app.ACTION_SYNC_BT"
        const val ACTION_MUSIC_PLAY_PAUSE = "com.intercom.app.ACTION_MUSIC_PLAY_PAUSE"
        const val ACTION_MUSIC_PLAY_INDEX = "com.intercom.app.ACTION_MUSIC_PLAY_INDEX"
        const val ACTION_MUSIC_NEXT = "com.intercom.app.ACTION_MUSIC_NEXT"
        const val ACTION_MUSIC_PREV = "com.intercom.app.ACTION_MUSIC_PREV"
        const val ACTION_SPEAK_NEXT_5 = "com.intercom.app.ACTION_SPEAK_NEXT_5"
        const val ACTION_TRIGGER_VOICE_CMD = "com.intercom.app.ACTION_TRIGGER_VOICE_CMD"
        const val ACTION_TEST_WAKE_BEEP = "com.intercom.app.ACTION_TEST_WAKE_BEEP"
        const val ACTION_KILL_APP = "com.intercom.app.ACTION_KILL_APP"

        const val EXTRA_IS_HOST = "extra_is_host"
        const val EXTRA_PEER_IP = "extra_peer_ip"
        const val EXTRA_TRACK_INDEX = "extra_track_index"
        const val EXTRA_AUTO_PLAY = "extra_auto_play"

        const val BROADCAST_STATE = "com.intercom.app.BROADCAST_STATE"
        const val BROADCAST_TELEMETRY = "com.intercom.app.BROADCAST_TELEMETRY"
        const val BROADCAST_APP_KILLED = "com.intercom.app.BROADCAST_APP_KILLED"

        @Volatile var isRunning = false
            private set
        @Volatile var isSelfTestActive = false
            private set
        @Volatile var isHostRole = true
            private set
        @Volatile var currentStatus = "READY"
            private set
        @Volatile var currentPeerInfo = "Not connected yet"
            private set
        @Volatile var currentBtStatus = "Not connected yet"
            private set
        @Volatile var isMutedState = false
            private set
        @Volatile var isMusicOnlyState = false
            private set
        @Volatile var currentDspConfig = DspConfig()

        @Volatile var currentSpeedKmh = 0
            private set
        @Volatile var currentSpeedZoneName = "Manual Mode"
            private set
        @Volatile var peerBatteryPct = -1
            private set
        @Volatile var currentPingMs = -1
            private set
        @Volatile var voiceCmdStatus = "VOICE: OFF"
            private set
        @Volatile var voiceCmdAwake = false
            private set
        @Volatile var voiceLastHeard = "Tap 'TAP TO SPEAK' and say a command"
            private set
        @Volatile var voiceMicPct = 0
            private set
        @Volatile var voiceEngineName = "Checking..."
            private set

        @Volatile var nowPlayingTitle = "No songs picked yet"
        @Volatile var currentTrackIndex = -1
        @Volatile var isMusicPlaying = false
            private set
        @Volatile var upcomingSongs: List<String> = emptyList()
        @Volatile var allPlaylistTitles: List<String> = emptyList()

        @Volatile var pendingPlaylistUris: List<Uri> = emptyList()
        @Volatile var pendingPlaylistAppend: Boolean = false
    }

    private lateinit var audioEngine: AudioEngine
    private lateinit var btRouter: BluetoothAudioRouter
    private lateinit var announcer: VoiceAnnouncer
    private lateinit var musicDecoder: MusicDecoder
    private lateinit var speedTracker: SpeedTracker
    private lateinit var voiceCmdEngine: VoiceCommandEngine

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private var lastLowBatWarnMs = 0L
    private var lastAutoSpeedZone = -1

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        currentDspConfig = DspConfig.load(this)

        announcer = VoiceAnnouncer(this).apply {
            enabled = currentDspConfig.voiceAlertsEnabled
        }

        audioEngine = AudioEngine(this)
        audioEngine.updateDspConfig(currentDspConfig)
        audioEngine.setLocalBattery(readBatteryPct())

        btRouter = BluetoothAudioRouter(this) { btMsg ->
            currentBtStatus = btMsg
            emitStateBroadcast()
        }

        musicDecoder = MusicDecoder(
            context = this,
            targetSampleRate = AudioEngine.MUSIC_STREAM_RATE,
            onPcmFrame = { pcm -> audioEngine.pushLocalMusicFrame(pcm) },
            onTrackChanged = { title, idx, playing, nextFive, allTitles ->
                nowPlayingTitle = title
                currentTrackIndex = idx
                isMusicPlaying = playing
                upcomingSongs = nextFive
                allPlaylistTitles = allTitles
                if (isHostRole) {
                    audioEngine.updateTrackMeta(title, playing, nextFive)
                }
                updateNotification()
                emitStateBroadcast()
            }
        )
        consumePendingPlaylistIfAny()

        speedTracker = SpeedTracker(this) { kmh, _, zone, zoneName ->
            currentSpeedKmh = kmh
            if (currentDspConfig.autoSpeedEnabled) {
                currentSpeedZoneName = zoneName
                if (zone != lastAutoSpeedZone) {
                    lastAutoSpeedZone = zone
                    applySpeedZoneTuning(zone)
                }
            } else {
                currentSpeedZoneName = "Manual Mode"
            }
            emitStateBroadcast()
        }

        voiceCmdEngine = VoiceCommandEngine(
            context = this,
            onRequestPauseMic = { onReleased ->
                audioEngine.pauseMicForVoiceCommand(onReleased)
            },
            onRequestResumeMic = {
                audioEngine.resumeMicAfterVoiceCommand()
            },
            onWakeTriggered = {
                audioEngine.triggerTemporaryDuck(8500L)
                audioEngine.playCue(AudioEngine.CUE_WAKE)
                vibratePattern(longArrayOf(0, 55, 65, 75))
            },
            onListenFinishedNoCommand = {
                audioEngine.clearTemporaryDuck()
                audioEngine.playCue(AudioEngine.CUE_TIMEOUT)
            },
            onCommandRecognized = { cmd, argInt, _ ->
                if (cmd == "cancel") {
                    audioEngine.clearTemporaryDuck()
                    audioEngine.playCue(AudioEngine.CUE_TIMEOUT)
                } else {
                    audioEngine.playCue(AudioEngine.CUE_OK)
                    vibratePattern(longArrayOf(0, 45))
                    handleVoiceCommand(cmd, argInt)
                }
            },
            onStateChanged = { statusLabel, isAwake ->
                voiceCmdStatus = statusLabel
                voiceCmdAwake = isAwake
                voiceEngineName = voiceCmdEngine.getEngineLabel()
                emitStateBroadcast()
            },
            onDebugTranscript = { heardText, micPct ->
                if (heardText.isNotBlank()) voiceLastHeard = heardText
                if (micPct >= 0) voiceMicPct = micPct
                voiceEngineName = voiceCmdEngine.getEngineLabel()
                emitStateBroadcast()
            }
        )
        voiceCmdEngine.setEnabled(currentDspConfig.voiceCommandsEnabled)
        voiceCmdEngine.setWakeWordEnabled(currentDspConfig.wakeWordEnabled)
        voiceCmdEngine.setWakeSensitivity(currentDspConfig.wakeSensitivity)
        voiceCmdEngine.initialize()
    }

    private fun consumePendingPlaylistIfAny() {
        val pending = pendingPlaylistUris
        if (pending.isNotEmpty()) {
            val append = pendingPlaylistAppend
            pendingPlaylistUris = emptyList()
            pendingPlaylistAppend = false
            musicDecoder.setPlaylist(pending, append = append)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        if (action == ACTION_KILL_APP) {
            performExplicitKill()
            return START_NOT_STICKY
        }

        try {
            when (action) {
                ACTION_START -> {
                    val isHost = intent.getBooleanExtra(EXTRA_IS_HOST, true)
                    val peerIp = intent.getStringExtra(EXTRA_PEER_IP) ?: ""
                    isHostRole = isHost

                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putBoolean(KEY_EXPLICITLY_KILLED, false)
                        .putBoolean(KEY_IS_HOST, isHost)
                        .putString(KEY_MANUAL_IP, peerIp)
                        .apply()

                    if (!startForegroundSafe()) return START_NOT_STICKY
                    isRunning = true
                    isSelfTestActive = false
                    acquireLocks()
                    btRouter.startRouting()
                    audioEngine.setLocalBattery(readBatteryPct())
                    audioEngine.startIntercom(isHost, peerIp, currentDspConfig)
                    if (currentDspConfig.autoSpeedEnabled) speedTracker.start()
                    consumePendingPlaylistIfAny()
                    updateNotification()
                    emitStateBroadcast()
                }

                ACTION_START_SELF_TEST -> {
                    val autoPlay = intent.getBooleanExtra(EXTRA_AUTO_PLAY, false)
                    if (!startForegroundSafe()) return START_NOT_STICKY
                    isHostRole = true
                    isRunning = true
                    isSelfTestActive = true
                    acquireLocks()
                    btRouter.startRouting()
                    audioEngine.startSelfTest(currentDspConfig)
                    consumePendingPlaylistIfAny()
                    if (autoPlay && musicDecoder.hasSongs()) {
                        musicDecoder.play()
                    }
                    updateNotification()
                    emitStateBroadcast()
                }

                ACTION_STOP_SELF_TEST -> {
                    isSelfTestActive = false
                    isRunning = false
                    currentStatus = "READY"
                    currentPeerInfo = "Voice test stopped"
                    musicDecoder.pause()
                    audioEngine.stop()
                    btRouter.stopRouting()
                    releaseLocks()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    emitStateBroadcast()
                    stopSelf()
                    return START_NOT_STICKY
                }

                ACTION_UPDATE_DSP -> {
                    audioEngine.updateDspConfig(currentDspConfig)
                    announcer.enabled = currentDspConfig.voiceAlertsEnabled
                    voiceCmdEngine.setEnabled(currentDspConfig.voiceCommandsEnabled)
                    voiceCmdEngine.setWakeWordEnabled(currentDspConfig.wakeWordEnabled)
                    voiceCmdEngine.setWakeSensitivity(currentDspConfig.wakeSensitivity)
                    if (currentDspConfig.autoSpeedEnabled && isRunning && !isSelfTestActive) {
                        speedTracker.start()
                    } else {
                        speedTracker.stop()
                        currentSpeedZoneName = "Manual Mode"
                    }
                    consumePendingPlaylistIfAny()
                    emitStateBroadcast()
                }

                ACTION_TOGGLE_MUTE -> {
                    isMutedState = !isMutedState
                    audioEngine.setMuted(isMutedState)
                    announcer.speak(if (isMutedState) "Mic muted" else "Mic on")
                    updateNotification()
                    emitStateBroadcast()
                }
                ACTION_TOGGLE_MUSIC_ONLY -> {
                    isMusicOnlyState = !isMusicOnlyState
                    audioEngine.setMusicOnlyMode(isMusicOnlyState)
                    announcer.speak(if (isMusicOnlyState) "Music only mode" else "Talk and music mode")
                    updateNotification()
                    emitStateBroadcast()
                }

                ACTION_SYNC_BT -> btRouter.routeToBestDevice()

                ACTION_MUSIC_PLAY_PAUSE -> handleMusicAction("toggle")
                ACTION_MUSIC_NEXT -> handleMusicAction("next")
                ACTION_MUSIC_PREV -> handleMusicAction("prev")
                ACTION_MUSIC_PLAY_INDEX -> {
                    consumePendingPlaylistIfAny()
                    val idx = intent.getIntExtra(EXTRA_TRACK_INDEX, 0)
                    if (isHostRole) musicDecoder.playAtIndex(idx)
                }
                ACTION_SPEAK_NEXT_5 -> speakNextFiveSongs()
                ACTION_TRIGGER_VOICE_CMD -> {
                    if (isRunning) {
                        voiceCmdEngine.triggerListen()
                    }
                }
                ACTION_TEST_WAKE_BEEP -> {
                    if (isRunning) {
                        audioEngine.triggerTemporaryDuck(2000L)
                        audioEngine.playCue(AudioEngine.CUE_WAKE)
                        vibratePattern(longArrayOf(0, 55, 65, 75))
                        voiceLastHeard = "Played wake chime! Check your earbuds."
                        emitStateBroadcast()
                    }
                }

                null -> {
                    val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    val killed = prefs.getBoolean(KEY_EXPLICITLY_KILLED, true)
                    if (!killed && startForegroundSafe()) {
                        val isHost = prefs.getBoolean(KEY_IS_HOST, true)
                        val peerIp = prefs.getString(KEY_MANUAL_IP, "") ?: ""
                        isHostRole = isHost
                        isRunning = true
                        isSelfTestActive = false
                        acquireLocks()
                        btRouter.startRouting()
                        audioEngine.startIntercom(isHost, peerIp, currentDspConfig)
                        if (currentDspConfig.autoSpeedEnabled) speedTracker.start()
                        updateNotification()
                        emitStateBroadcast()
                    } else {
                        stopSelf()
                        return START_NOT_STICKY
                    }
                }
            }
        } catch (t: Throwable) {
            currentStatus = "ERROR"
            currentPeerInfo = "Error: ${t.javaClass.simpleName}"
            emitStateBroadcast()
        }

        return START_STICKY
    }

    private fun handleMusicAction(cmd: String) {
        consumePendingPlaylistIfAny()
        if (isHostRole || isSelfTestActive) {
            when (cmd) {
                "toggle" -> musicDecoder.togglePlayPause()
                "play" -> musicDecoder.play()
                "pause" -> musicDecoder.pause()
                "next" -> musicDecoder.nextTrack()
                "prev" -> musicDecoder.prevTrack()
            }
        } else {
            audioEngine.sendRemoteMusicCommand(cmd)
        }
    }

    private fun speakNextFiveSongs() {
        val list = if ((isHostRole || isSelfTestActive) && musicDecoder.hasSongs()) {
            musicDecoder.getNextFiveTitles()
        } else upcomingSongs
        audioEngine.triggerTemporaryDuck(8000L)
        if (list.isEmpty()) {
            announcer.speak("No songs picked yet", force = true)
            return
        }
        val spoken = buildString {
            append("Next songs are: ")
            list.forEachIndexed { idx, name ->
                append("${idx + 1}, ${name.replace(" (Repeating)", "")}. ")
            }
        }
        voiceCmdEngine.suppressWakeFor(7500L)
        announcer.speak(spoken, force = true)
    }

    private fun handleVoiceCommand(cmd: String, argInt: Int = 0) {
        audioEngine.triggerTemporaryDuck(3000L)
        voiceCmdEngine.suppressWakeFor(2600L)
        try { Thread.sleep(220L) } catch (_: Throwable) {}
        when (cmd) {
            "next_song" -> {
                handleMusicAction("next")
                announcer.speak("Next song", force = true)
            }
            "previous_song" -> {
                handleMusicAction("prev")
                announcer.speak("Previous song", force = true)
            }
            "play_music" -> {
                handleMusicAction("play")
                announcer.speak("Playing music", force = true)
            }
            "pause_music" -> {
                handleMusicAction("pause")
                announcer.speak("Music paused", force = true)
            }
            "mute_music" -> {
                currentDspConfig = currentDspConfig.copy(musicMuted = true)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("Music muted", force = true)
            }
            "unmute_music" -> {
                currentDspConfig = currentDspConfig.copy(musicMuted = false)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("Music unmuted", force = true)
            }
            "volume_up" -> {
                val nextVol = (currentDspConfig.musicVolume + 0.15f).coerceIn(0.1f, 1.0f)
                currentDspConfig = currentDspConfig.copy(musicVolume = nextVol, musicMuted = false)
                DspConfig.save(this, currentDspConfig)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("Music volume ${(nextVol * 100).roundToInt()} percent", force = true)
            }
            "volume_down" -> {
                val nextVol = (currentDspConfig.musicVolume - 0.15f).coerceIn(0.1f, 1.0f)
                currentDspConfig = currentDspConfig.copy(musicVolume = nextVol)
                DspConfig.save(this, currentDspConfig)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("Music volume ${(nextVol * 100).roundToInt()} percent", force = true)
            }
            "volume_set" -> {
                val targetVol = (argInt / 100f).coerceIn(0f, 1f)
                currentDspConfig = currentDspConfig.copy(musicVolume = targetVol, musicMuted = (argInt == 0))
                DspConfig.save(this, currentDspConfig)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("Music volume $argInt percent", force = true)
            }
            "friend_vol_up" -> {
                val nextBoost = (currentDspConfig.speakerBoost + 0.25f).coerceIn(1.0f, 2.5f)
                currentDspConfig = currentDspConfig.copy(speakerBoost = nextBoost)
                DspConfig.save(this, currentDspConfig)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("Friend volume up", force = true)
            }
            "friend_vol_down" -> {
                val nextBoost = (currentDspConfig.speakerBoost - 0.25f).coerceIn(1.0f, 2.5f)
                currentDspConfig = currentDspConfig.copy(speakerBoost = nextBoost)
                DspConfig.save(this, currentDspConfig)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("Friend volume down", force = true)
            }
            "current_song" -> {
                announcer.speak("Now playing $nowPlayingTitle", force = true)
            }
            "next_five_songs" -> speakNextFiveSongs()
            "mode_visor" -> {
                currentDspConfig = DspConfig.forPreset(DspConfig.PRESET_OPEN_VISOR, currentDspConfig)
                DspConfig.save(this, currentDspConfig)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("Open visor mode", force = true)
            }
            "mode_city" -> {
                currentDspConfig = DspConfig.forPreset(DspConfig.PRESET_CITY, currentDspConfig)
                DspConfig.save(this, currentDspConfig)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("City mode", force = true)
            }
            "mode_traffic" -> {
                currentDspConfig = DspConfig.forPreset(DspConfig.PRESET_TRAFFIC, currentDspConfig)
                DspConfig.save(this, currentDspConfig)
                audioEngine.updateDspConfig(currentDspConfig)
                announcer.speak("Traffic mode", force = true)
            }
            "mute_mic" -> {
                isMutedState = true
                audioEngine.setMuted(true)
                announcer.speak("Mic muted", force = true)
                updateNotification()
            }
            "unmute_mic" -> {
                isMutedState = false
                audioEngine.setMuted(false)
                announcer.speak("Mic on", force = true)
                updateNotification()
            }
            "auto_speed_on" -> {
                currentDspConfig = currentDspConfig.copy(autoSpeedEnabled = true)
                DspConfig.save(this, currentDspConfig)
                if (!isSelfTestActive) speedTracker.start()
                announcer.speak("Auto speed on", force = true)
            }
            "auto_speed_off" -> {
                currentDspConfig = currentDspConfig.copy(autoSpeedEnabled = false)
                DspConfig.save(this, currentDspConfig)
                speedTracker.stop()
                currentSpeedZoneName = "Manual Mode"
                announcer.speak("Auto speed off", force = true)
            }
            "check_battery" -> {
                val myBat = readBatteryPct()
                val msg = if (peerBatteryPct >= 0) {
                    "Your battery $myBat percent. Friend battery $peerBatteryPct percent."
                } else {
                    "Your battery $myBat percent."
                }
                announcer.speak(msg, force = true)
            }
            "check_speed" -> {
                announcer.speak("Speed is $currentSpeedKmh kilometers per hour", force = true)
            }
        }
        emitStateBroadcast()
    }

    private fun applySpeedZoneTuning(zone: Int) {
        val updated = when (zone) {
            SpeedTracker.ZONE_HIGHWAY -> currentDspConfig.copy(
                windCutHz = 360f, speakerBoost = 1.9f, voxMarginDb = 12f, hornShieldMode = 2
            )
            SpeedTracker.ZONE_CITY -> currentDspConfig.copy(
                windCutHz = 280f, speakerBoost = 1.5f, voxMarginDb = 10f, hornShieldMode = 1
            )
            else -> currentDspConfig.copy(
                windCutHz = 200f, speakerBoost = 1.2f, voxMarginDb = 8f, hornShieldMode = 1
            )
        }
        currentDspConfig = updated
        audioEngine.updateDspConfig(updated)
    }

    @Suppress("DEPRECATION")
    private fun vibratePattern(timings: LongArray) {
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createWaveform(timings, -1))
            } else {
                vib.vibrate(timings, -1)
            }
        } catch (_: Throwable) {
        }
    }

    private fun readBatteryPct(): Int {
        return try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
        } catch (_: Throwable) {
            100
        }
    }

    private fun startForegroundSafe(): Boolean {
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            currentStatus = "ERROR"
            currentPeerInfo = "Allow Microphone access first"
            emitStateBroadcast()
            stopSelf()
            return false
        }

        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            currentStatus = "ERROR"
            currentPeerInfo = "Service error: ${t.javaClass.simpleName}"
            emitStateBroadcast()
            stopSelf()
            false
        }
    }

    private fun performExplicitKill() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(KEY_EXPLICITLY_KILLED, true)
            .apply()

        isRunning = false
        isSelfTestActive = false
        isMutedState = false
        isMusicPlaying = false
        isMusicOnlyState = false
        currentStatus = "READY"
        currentPeerInfo = "App stopped"

        speedTracker.stop()
        musicDecoder.stopAndRelease()
        audioEngine.stop()
        btRouter.stopRouting()
        releaseLocks()

        sendBroadcast(Intent(BROADCAST_APP_KILLED).setPackage(packageName))
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val killed = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_EXPLICITLY_KILLED, true)
        if (!killed && !isSelfTestActive) {
            scheduleReviveCheck()
        }
    }

    override fun onDestroy() {
        val killed = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_EXPLICITLY_KILLED, true)
        speedTracker.stop()
        musicDecoder.stopAndRelease()
        voiceCmdEngine.release()
        announcer.release()
        audioEngine.release()
        btRouter.stopRouting()
        releaseLocks()
        val wasSelfTest = isSelfTestActive
        isRunning = false
        isSelfTestActive = false

        if (!killed && !wasSelfTest) {
            scheduleReviveCheck()
        }
        super.onDestroy()
    }

    private fun scheduleReviveCheck() {
        try {
            val reviveIntent = Intent(this, RestartReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                this, 77, reviveIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1200L, pi)
        } catch (_: Throwable) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Intercom Active Ride", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Intercom running while your screen is off"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val mutePi = PendingIntent.getService(
            this, 1,
            Intent(this, IntercomService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val voicePi = PendingIntent.getService(
            this, 3,
            Intent(this, IntercomService::class.java).apply { action = ACTION_TRIGGER_VOICE_CMD },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val killPi = PendingIntent.getService(
            this, 2,
            Intent(this, IntercomService::class.java).apply { action = ACTION_KILL_APP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteLabel = if (isMutedState) "UNMUTE" else "MUTE"
        val title = "Intercom • $currentStatus"
        val text = if (isMusicPlaying) "Playing: $nowPlayingTitle" else currentPeerInfo

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_intercom_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .addAction(0, muteLabel, mutePi)
            .addAction(0, "VOICE CMD", voicePi)
            .addAction(0, "STOP APP", killPi)
            .build()
    }

    private fun updateNotification() {
        if (!isRunning) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null || wakeLock?.isHeld == false) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Intercom::RideWakeLock").apply {
                    setReferenceCounted(false); acquire()
                }
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null || wifiLock?.isHeld == false) {
                val lockType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(lockType, "Intercom::WifiLowLatency").apply {
                    setReferenceCounted(false); acquire()
                }
            }
            if (multicastLock == null || multicastLock?.isHeld == false) {
                multicastLock = wm.createMulticastLock("Intercom::Multicast").apply {
                    setReferenceCounted(false); acquire()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Throwable) {}
        try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Throwable) {}
    }

    override fun onConnectionChanged(state: String, peerInfo: String, isConnected: Boolean) {
        val prev = currentStatus
        currentStatus = state
        currentPeerInfo = peerInfo
        if (isConnected && prev != "CONNECTED") {
            announcer.speak("Intercom connected")
        } else if (!isConnected && prev == "CONNECTED") {
            announcer.speak("Connection lost, reconnecting")
        }
        updateNotification()
        emitStateBroadcast()
    }

    override fun onPeerTelemetry(peerBattery: Int, pingMs: Int) {
        peerBatteryPct = peerBattery
        if (pingMs >= 0) currentPingMs = pingMs
        audioEngine.setLocalBattery(readBatteryPct())

        val now = System.currentTimeMillis()
        if (peerBattery in 1..15 && (now - lastLowBatWarnMs > 180_000L)) {
            lastLowBatWarnMs = now
            announcer.speak("Friend battery is low, $peerBattery percent")
        }
        emitStateBroadcast()
    }

    override fun onRemoteTrackSync(title: String, isPlaying: Boolean, nextFive: List<String>) {
        if (!isHostRole) {
            nowPlayingTitle = title
            isMusicPlaying = isPlaying
            upcomingSongs = nextFive
            updateNotification()
            emitStateBroadcast()
        }
    }

    override fun onRemoteMusicCommand(cmd: String) {
        if (isHostRole) {
            handleMusicAction(cmd)
        }
    }

    override fun isVoiceCommandWindowOpen(): Boolean = voiceCmdEngine.isCommandWindowOpen

    override fun onMicFramePeek(pcm: ShortArray) {
        voiceCmdEngine.onMicFramePeek(pcm)
    }

    override fun onTelemetry(
        micLevel: Int,
        voiceProb: Int,
        isTx: Boolean,
        isRx: Boolean,
        hornShieldActive: Boolean,
        isSelfTest: Boolean
    ) {
        val intent = Intent(BROADCAST_TELEMETRY).apply {
            setPackage(packageName)
            putExtra("micLevel", micLevel)
            putExtra("voiceProb", voiceProb)
            putExtra("isTx", isTx)
            putExtra("isRx", isRx)
            putExtra("hornShield", hornShieldActive)
            putExtra("isSelfTest", isSelfTest)
        }
        sendBroadcast(intent)
    }

    private fun emitStateBroadcast() {
        sendBroadcast(Intent(BROADCAST_STATE).setPackage(packageName))
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
