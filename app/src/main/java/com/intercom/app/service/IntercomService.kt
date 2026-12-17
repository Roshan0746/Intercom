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
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.intercom.app.MainActivity
import com.intercom.app.R
import com.intercom.app.audio.AudioEngine
import com.intercom.app.audio.BluetoothAudioRouter
import com.intercom.app.audio.DspConfig

class IntercomService : Service(), AudioEngine.EngineListener {

    companion object {
        const val CHANNEL_ID = "intercom_live_channel"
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
        const val ACTION_SYNC_BT = "com.intercom.app.ACTION_SYNC_BT"
        const val ACTION_KILL_APP = "com.intercom.app.ACTION_KILL_APP"

        const val EXTRA_IS_HOST = "extra_is_host"
        const val EXTRA_PEER_IP = "extra_peer_ip"

        const val BROADCAST_STATE = "com.intercom.app.BROADCAST_STATE"
        const val BROADCAST_TELEMETRY = "com.intercom.app.BROADCAST_TELEMETRY"
        const val BROADCAST_APP_KILLED = "com.intercom.app.BROADCAST_APP_KILLED"

        @Volatile var isRunning = false
            private set
        @Volatile var isSelfTestActive = false
            private set
        @Volatile var isRnnoiseEnabled = false
            private set
        @Volatile var currentStatus = "STANDBY"
            private set
        @Volatile var currentPeerInfo = "Ready for Ride • Hotspot or Test Mic"
            private set
        @Volatile var currentBtStatus = "Earbuds: Standby"
            private set
        @Volatile var isMutedState = false
            private set
        @Volatile var currentDspConfig = DspConfig()
    }

    private lateinit var audioEngine: AudioEngine
    private lateinit var btRouter: BluetoothAudioRouter
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        currentDspConfig = DspConfig.load(this)
        audioEngine = AudioEngine(this)
        isRnnoiseEnabled = audioEngine.isRnnoiseEnabled()
        audioEngine.updateDspConfig(currentDspConfig)
        btRouter = BluetoothAudioRouter(this) { btMsg ->
            currentBtStatus = btMsg
            emitStateBroadcast()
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

                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putBoolean(KEY_EXPLICITLY_KILLED, false)
                        .putBoolean(KEY_IS_HOST, isHost)
                        .putString(KEY_MANUAL_IP, peerIp)
                        .apply()

                    if (!startForegroundSafe()) {
                        return START_NOT_STICKY
                    }
                    isRunning = true
                    isSelfTestActive = false
                    acquireLocks()
                    btRouter.startRouting()
                    audioEngine.startIntercom(isHost, peerIp, currentDspConfig)
                    updateNotification()
                    emitStateBroadcast()
                }

                ACTION_START_SELF_TEST -> {
                    if (!startForegroundSafe()) {
                        return START_NOT_STICKY
                    }
                    isRunning = true
                    isSelfTestActive = true
                    acquireLocks()
                    btRouter.startRouting()
                    audioEngine.startSelfTest(currentDspConfig)
                    updateNotification()
                    emitStateBroadcast()
                }

                ACTION_STOP_SELF_TEST -> {
                    isSelfTestActive = false
                    isRunning = false
                    currentStatus = "STANDBY"
                    currentPeerInfo = "Helmet Test Stopped • Ready"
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
                    emitStateBroadcast()
                }

                ACTION_TOGGLE_MUTE -> {
                    isMutedState = !isMutedState
                    audioEngine.setMuted(isMutedState)
                    updateNotification()
                    emitStateBroadcast()
                }

                ACTION_SYNC_BT -> {
                    btRouter.routeToBestDevice()
                }

                null -> {
                    val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    val killed = prefs.getBoolean(KEY_EXPLICITLY_KILLED, true)
                    if (!killed && startForegroundSafe()) {
                        val isHost = prefs.getBoolean(KEY_IS_HOST, true)
                        val peerIp = prefs.getString(KEY_MANUAL_IP, "") ?: ""
                        isRunning = true
                        isSelfTestActive = false
                        acquireLocks()
                        btRouter.startRouting()
                        audioEngine.startIntercom(isHost, peerIp, currentDspConfig)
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
            currentPeerInfo = "Start error: ${t.javaClass.simpleName}"
            emitStateBroadcast()
        }

        return START_STICKY
    }

    private fun startForegroundSafe(): Boolean {
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            currentStatus = "ERROR"
            currentPeerInfo = "Mic permission required!"
            emitStateBroadcast()
            stopSelf()
            return false
        }

        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            currentStatus = "ERROR"
            currentPeerInfo = "Service error: ${t.localizedMessage ?: t.javaClass.simpleName}"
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
        currentStatus = "STANDBY"
        currentPeerInfo = "Stopped by User"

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
                this,
                77,
                reviveIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarm.set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 1200L,
                pi
            )
        } catch (_: Throwable) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Intercom Active Ride Link",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Intercom live in background during ride"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteIntent = Intent(this, IntercomService::class.java).apply {
            action = ACTION_TOGGLE_MUTE
        }
        val mutePi = PendingIntent.getService(
            this,
            1,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val killIntent = Intent(this, IntercomService::class.java).apply {
            action = ACTION_KILL_APP
        }
        val killPi = PendingIntent.getService(
            this,
            2,
            killIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteLabel = if (isMutedState) "UNMUTE" else "MUTE"
        val title = "Intercom • $currentStatus"
        val text = if (isMutedState) "MIC MUTED • $currentPeerInfo" else currentPeerInfo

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
            .addAction(0, "KILL APP", killPi)
            .build()
    }

    private fun updateNotification() {
        if (!isRunning) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null || wakeLock?.isHeld == false) {
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "Intercom::RideWakeLock"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null || wifiLock?.isHeld == false) {
                val lockType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(lockType, "Intercom::WifiLowLatency").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            if (multicastLock == null || multicastLock?.isHeld == false) {
                multicastLock = wm.createMulticastLock("Intercom::Multicast").apply {
                    setReferenceCounted(false)
                    acquire()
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

    override fun onConnectionChanged(state: String, peerInfo: String) {
        currentStatus = state
        currentPeerInfo = peerInfo
        updateNotification()
        emitStateBroadcast()
    }

    override fun onTelemetry(
        micLevel: Int,
        voiceProb: Int,
        noiseFloor: Int,
        isTx: Boolean,
        isRx: Boolean,
        hornShieldActive: Boolean,
        isSelfTest: Boolean
    ) {
        val intent = Intent(BROADCAST_TELEMETRY).apply {
            setPackage(packageName)
            putExtra("micLevel", micLevel)
            putExtra("voiceProb", voiceProb)
            putExtra("noiseFloor", noiseFloor)
            putExtra("isTx", isTx)
            putExtra("isRx", isRx)
            putExtra("hornShield", hornShieldActive)
            putExtra("isSelfTest", isSelfTest)
        }
        sendBroadcast(intent)
    }

    private fun emitStateBroadcast() {
        val intent = Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
