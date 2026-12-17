package com.intercom.app.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import com.intercom.app.util.NetworkUtils
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AudioEngine(
    private val listener: EngineListener
) {
    interface EngineListener {
        fun onConnectionChanged(state: String, peerInfo: String, isConnected: Boolean)
        fun onPeerTelemetry(peerBattery: Int, pingMs: Int)
        fun onRemoteTrackSync(title: String, isPlaying: Boolean, nextFive: List<String>)
        fun onRemoteMusicCommand(cmd: String)
        fun onCleanMicFrameForVoiceCmd(pcm: ShortArray)
        fun isVoiceCommandWindowOpen(): Boolean
        fun onTelemetry(
            micLevel: Int,
            voiceProb: Int,
            isTx: Boolean,
            isRx: Boolean,
            hornShieldActive: Boolean,
            isSelfTest: Boolean
        )
    }

    companion object {
        const val DISCOVERY_PORT = 50001
        const val VOICE_PORT = 50002
        const val MUSIC_PORT = 50003
        const val CONTROL_PORT = 50004

        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 320 // 20ms
        const val FRAME_BYTES = FRAME_SAMPLES * 2

        private const val PACKET_VOICE: Byte = 0x01
        private const val PACKET_MUSIC: Byte = 0x03
        private const val SELF_TEST_DELAY_FRAMES = 25
    }

    private val running = AtomicBoolean(false)
    private val selfTestMode = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val isHostMode = AtomicBoolean(true)
    private val dspConfigRef = AtomicReference(DspConfig())
    private val peerAddress = AtomicReference<InetAddress?>(null)

    private val nativeDsp = NativeDspEngine()
    private var voiceSocket: DatagramSocket? = null
    private var musicSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var discoverySocket: DatagramSocket? = null

    private var bootThread: Thread? = null
    private var txThread: Thread? = null
    private var voiceRxThread: Thread? = null
    private var musicRxThread: Thread? = null
    private var mixerPlaybackThread: Thread? = null
    private var controlThread: Thread? = null
    private var discoveryThread: Thread? = null

    // Queues for unified software mixer (Voice + Music -> Single AudioTrack)
    private val voiceRxQueue = ArrayBlockingQueue<ShortArray>(12)
    private val musicMixQueue = ArrayBlockingQueue<ShortArray>(10) // ~60-200ms jitter buffer
    private val loopbackQueue = ArrayBlockingQueue<ShortArray>(48)

    private val localBatteryPct = AtomicInteger(100)
    private val lastPeerSeenMs = AtomicLong(0L)
    private val lastLocalTxMs = AtomicLong(0L)
    private val lastRemoteRxMs = AtomicLong(0L)
    private val forceDuckUntilMs = AtomicLong(0L)

    @Volatile private var peerConnectedNotified = false
    @Volatile private var currentTrackTitle = "No songs picked yet"
    @Volatile private var currentTrackPlaying = false
    @Volatile private var currentNextFive: List<String> = emptyList()

    fun isRnnoiseEnabled(): Boolean = nativeDsp.isRnnoiseActive()
    fun isHost(): Boolean = isHostMode.get()
    fun isConnected(): Boolean = peerAddress.get() != null && (System.currentTimeMillis() - lastPeerSeenMs.get() < 7500L)

    fun setMuted(isMuted: Boolean) = muted.set(isMuted)
    fun setLocalBattery(pct: Int) = localBatteryPct.set(pct.coerceIn(0, 100))

    fun triggerTemporaryDuck(durationMs: Long) {
        forceDuckUntilMs.set(System.currentTimeMillis() + durationMs)
    }

    fun updateDspConfig(cfg: DspConfig) {
        dspConfigRef.set(cfg)
        nativeDsp.updateConfig(cfg)
    }

    fun updateTrackMeta(title: String, isPlaying: Boolean, nextFive: List<String>) {
        currentTrackTitle = title
        currentTrackPlaying = isPlaying
        currentNextFive = nextFive
        sendControlMessage("TRACK|${if (isPlaying) 1 else 0}|$title|${nextFive.joinToString(";;")}")
    }

    fun sendRemoteMusicCommand(cmd: String) {
        sendControlMessage("MCMD|$cmd")
    }

    /**
     * Called by Rider's MusicDecoder every 20ms with 320-sample 16kHz PCM.
     * Mixes locally into Rider's earbuds AND streams over UDP 50003 to Pillion!
     */
    fun pushLocalMusicFrame(pcm: ShortArray) {
        if (!running.get() || selfTestMode.get()) return

        // 1. Push to local unified mixer
        if (!musicMixQueue.offer(pcm)) {
            musicMixQueue.poll()
            musicMixQueue.offer(pcm)
        }

        // 2. Stream to Pillion on Port 50003
        val peer = peerAddress.get()
        val sock = musicSocket
        if (peer != null && sock != null && !sock.isClosed) {
            try {
                val bytes = ByteArray(FRAME_BYTES + 1)
                bytes[0] = PACKET_MUSIC
                var idx = 1
                for (i in 0 until FRAME_SAMPLES) {
                    val s = pcm[i].toInt()
                    bytes[idx++] = (s and 0xFF).toByte()
                    bytes[idx++] = ((s shr 8) and 0xFF).toByte()
                }
                sock.send(DatagramPacket(bytes, bytes.size, peer, MUSIC_PORT))
            } catch (_: Throwable) {
            }
        }
    }

    fun startIntercom(isHost: Boolean, manualPeerIp: String?, cfg: DspConfig) {
        stop()
        updateDspConfig(cfg)
        isHostMode.set(isHost)
        selfTestMode.set(false)
        running.set(true)
        peerAddress.set(null)
        peerConnectedNotified = false
        lastPeerSeenMs.set(0L)

        listener.onConnectionChanged(
            if (isHost) "WAITING" else "LOOKING",
            if (isHost) "Waiting for Pillion to join..." else "Looking for Rider's phone...",
            false
        )

        bootThread = Thread({
            try {
                if (!manualPeerIp.isNullOrBlank()) {
                    try {
                        val addr = InetAddress.getByName(manualPeerIp.trim())
                        peerAddress.set(addr)
                        lastPeerSeenMs.set(System.currentTimeMillis())
                        listener.onConnectionChanged("CONNECTED", "Connected to ${manualPeerIp.trim()}", true)
                        peerConnectedNotified = true
                    } catch (_: Throwable) {
                    }
                }

                voiceSocket = DatagramSocket(null).apply {
                    reuseAddress = true; soTimeout = 400; bind(InetSocketAddress(VOICE_PORT))
                }
                musicSocket = DatagramSocket(null).apply {
                    reuseAddress = true; soTimeout = 400; bind(InetSocketAddress(MUSIC_PORT))
                }
                controlSocket = DatagramSocket(null).apply {
                    reuseAddress = true; soTimeout = 600; bind(InetSocketAddress(CONTROL_PORT))
                }

                if (!running.get()) {
                    closeSockets()
                    return@Thread
                }

                discoveryThread = Thread({ runDiscoveryLoop(isHost) }, "Intercom-Discovery").apply { start() }
                controlThread = Thread({ runControlAndWatchdogLoop() }, "Intercom-Control").apply { start() }
                voiceRxThread = Thread({ runVoiceReceiveLoop() }, "Intercom-VoiceRX").apply { start() }
                musicRxThread = Thread({ runMusicReceiveLoop() }, "Intercom-MusicRX").apply { start() }
                mixerPlaybackThread = Thread({ runUnifiedMixerPlaybackLoop() }, "Intercom-Mixer").apply { start() }
                txThread = Thread({ runTransmitLoop() }, "Intercom-TX").apply { start() }
            } catch (t: Throwable) {
                running.set(false)
                closeSockets()
                listener.onConnectionChanged("ERROR", "Network busy: ${t.localizedMessage ?: "Retry"}", false)
            }
        }, "Intercom-Boot").apply { start() }
    }

    fun startSelfTest(cfg: DspConfig) {
        stop()
        updateDspConfig(cfg)
        selfTestMode.set(true)
        running.set(true)
        loopbackQueue.clear()

        listener.onConnectionChanged("TESTING", "Speak now — you will hear your voice shortly", false)
        mixerPlaybackThread = Thread({ runSelfTestPlaybackLoop() }, "Intercom-TestRX").apply { start() }
        txThread = Thread({ runTransmitLoop() }, "Intercom-TestTX").apply { start() }
    }

    fun stop() {
        running.set(false)
        selfTestMode.set(false)
        closeSockets()

        val threads = listOfNotNull(
            bootThread, txThread, voiceRxThread, musicRxThread,
            mixerPlaybackThread, controlThread, discoveryThread
        )
        threads.forEach { it.interrupt() }
        threads.forEach { try { it.join(180) } catch (_: Throwable) {} }

        bootThread = null
        txThread = null
        voiceRxThread = null
        musicRxThread = null
        mixerPlaybackThread = null
        controlThread = null
        discoveryThread = null

        voiceRxQueue.clear()
        musicMixQueue.clear()
        loopbackQueue.clear()
        peerAddress.set(null)
        peerConnectedNotified = false
    }

    fun release() {
        stop()
        nativeDsp.release()
    }

    private fun closeSockets() {
        try { voiceSocket?.close() } catch (_: Throwable) {}
        try { musicSocket?.close() } catch (_: Throwable) {}
        try { controlSocket?.close() } catch (_: Throwable) {}
        try { discoverySocket?.close() } catch (_: Throwable) {}
        voiceSocket = null
        musicSocket = null
        controlSocket = null
        discoverySocket = null
    }

    private fun sendControlMessage(payload: String) {
        val peer = peerAddress.get() ?: return
        val sock = controlSocket ?: return
        if (sock.isClosed) return
        Thread {
            try {
                val bytes = payload.toByteArray(Charsets.UTF_8)
                sock.send(DatagramPacket(bytes, bytes.size, peer, CONTROL_PORT))
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun runDiscoveryLoop(isHost: Boolean) {
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1000
                bind(InetSocketAddress(if (isHost) DISCOVERY_PORT else 0))
            }
            discoverySocket = sock
            val buf = ByteArray(256)
            val deviceModel = Build.MODEL ?: "Phone"

            while (running.get() && !selfTestMode.get()) {
                if (isHost) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val msg = String(packet.data, 0, packet.length)
                        if (msg.startsWith("INTERCOM_DISCOVER")) {
                            val reply = "INTERCOM_HOST:$deviceModel".toByteArray()
                            sock.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                            val wasNull = peerAddress.get() == null || !peerConnectedNotified
                            peerAddress.set(packet.address)
                            lastPeerSeenMs.set(System.currentTimeMillis())
                            if (wasNull) {
                                peerConnectedNotified = true
                                listener.onConnectionChanged("CONNECTED", "Pillion connected!", true)
                                updateTrackMeta(currentTrackTitle, currentTrackPlaying, currentNextFive)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                    }
                } else {
                    val needSearch = peerAddress.get() == null || !peerConnectedNotified
                    if (needSearch) {
                        val localIp = NetworkUtils.getLocalIpAddress()
                        val candidates = NetworkUtils.getBroadcastCandidates(localIp)
                        val req = "INTERCOM_DISCOVER:$deviceModel".toByteArray()
                        for (ip in candidates) {
                            try {
                                sock.send(DatagramPacket(req, req.size, InetAddress.getByName(ip), DISCOVERY_PORT))
                            } catch (_: Throwable) {
                            }
                        }
                        try {
                            val resp = DatagramPacket(buf, buf.size)
                            sock.receive(resp)
                            val msg = String(resp.data, 0, resp.length)
                            if (msg.startsWith("INTERCOM_HOST:")) {
                                val hostName = msg.substringAfter("INTERCOM_HOST:")
                                peerAddress.set(resp.address)
                                lastPeerSeenMs.set(System.currentTimeMillis())
                                peerConnectedNotified = true
                                listener.onConnectionChanged("CONNECTED", "Connected to Rider ($hostName)", true)
                            }
                        } catch (_: SocketTimeoutException) {
                        }
                    } else {
                        try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { discoverySocket?.close() } catch (_: Throwable) {}
        }
    }

    private fun runControlAndWatchdogLoop() {
        val rxBuf = ByteArray(1024)
        var lastHbSentMs = 0L

        while (running.get() && !selfTestMode.get()) {
            val now = System.currentTimeMillis()
            val peer = peerAddress.get()

            // Send Heartbeat (Battery + Timestamp for RTT Ping) every 1.5s
            if (peer != null && now - lastHbSentMs >= 1500L) {
                lastHbSentMs = now
                try {
                    val msg = "HB|${localBatteryPct.get()}|$now".toByteArray(Charsets.UTF_8)
                    controlSocket?.send(DatagramPacket(msg, msg.size, peer, CONTROL_PORT))
                } catch (_: Throwable) {
                }
            }

            // Auto-Heal Link Watchdog: if connected peer goes silent > 6.5s, trigger auto-reconnect
            if (peerConnectedNotified && lastPeerSeenMs.get() > 0L && (now - lastPeerSeenMs.get() > 6500L)) {
                peerConnectedNotified = false
                listener.onConnectionChanged(
                    if (isHostMode.get()) "WAITING" else "LOOKING",
                    "Signal lost — reconnecting...",
                    false
                )
            }

            try {
                val packet = DatagramPacket(rxBuf, rxBuf.size)
                controlSocket?.receive(packet)
                val str = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val sender = packet.address

                if (peerAddress.get() == null) {
                    peerAddress.set(sender)
                }
                lastPeerSeenMs.set(System.currentTimeMillis())
                if (!peerConnectedNotified) {
                    peerConnectedNotified = true
                    listener.onConnectionChanged("CONNECTED", "Connected!", true)
                }

                when {
                    str.startsWith("HB|") -> {
                        val parts = str.split("|")
                        val peerBat = parts.getOrNull(1)?.toIntOrNull() ?: 100
                        val ts = parts.getOrNull(2) ?: "0"
                        // Reply PONG so sender calculates exact Ping
                        val pong = "PONG|${localBatteryPct.get()}|$ts".toByteArray(Charsets.UTF_8)
                        controlSocket?.send(DatagramPacket(pong, pong.size, sender, CONTROL_PORT))
                        listener.onPeerTelemetry(peerBat, -1)
                    }
                    str.startsWith("PONG|") -> {
                        val parts = str.split("|")
                        val peerBat = parts.getOrNull(1)?.toIntOrNull() ?: 100
                        val sentTs = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                        val rtt = if (sentTs > 0L) ((System.currentTimeMillis() - sentTs).toInt()).coerceIn(1, 999) else 25
                        listener.onPeerTelemetry(peerBat, rtt)
                    }
                    str.startsWith("TRACK|") -> {
                        val parts = str.split("|", limit = 4)
                        val isPlay = parts.getOrNull(1) == "1"
                        val title = parts.getOrNull(2) ?: "Music"
                        val nextRaw = parts.getOrNull(3).orEmpty()
                        val nextList = if (nextRaw.isBlank()) emptyList() else nextRaw.split(";;")
                        listener.onRemoteTrackSync(title, isPlay, nextList)
                    }
                    str.startsWith("MCMD|") -> {
                        val cmd = str.substringAfter("MCMD|")
                        listener.onRemoteMusicCommand(cmd)
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runTransmitLoop() {
        // Outer loop enables Automatic Mic Freeze Recovery Watchdog
        while (running.get()) {
            var recorder: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null

            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(FRAME_BYTES * 4)

                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    listener.onConnectionChanged("ERROR", "Mic is busy or not allowed", false)
                    return
                }

                val sessionId = recorder.audioSessionId
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                    }
                } catch (_: Throwable) {
                }

                recorder.startRecording()

                val pcmBuffer = ShortArray(FRAME_SAMPLES)
                val telemetry = IntArray(5)
                val packetBuffer = ByteArray(FRAME_BYTES + 1)

                var lastUiEmit = 0L
                var zeroReadCount = 0

                while (running.get()) {
                    val read = recorder.read(pcmBuffer, 0, FRAME_SAMPLES)
                    if (read != FRAME_SAMPLES) {
                        zeroReadCount++
                        if (zeroReadCount > 80) {
                            // Auto-Heal: Mic froze in background — restart recorder!
                            break
                        }
                        continue
                    }
                    zeroReadCount = 0

                    val now = System.currentTimeMillis()
                    val isTest = selfTestMode.get()
                    val peer = peerAddress.get()

                    // Run 5-stage Native C++ DSP + RNNoise / Wiener
                    val gateOpen = nativeDsp.processFrame(pcmBuffer, FRAME_SAMPLES, telemetry)
                    val isMuted = muted.get()

                    // Feed clean PCM into Offline Vosk Voice Command Engine
                    if (!isMuted && !isTest) {
                        listener.onCleanMicFrameForVoiceCmd(pcmBuffer)
                    }

                    // Pause outgoing voice to friend while speaking a voice command after wake word
                    val cmdWindowOpen = listener.isVoiceCommandWindowOpen()
                    val shouldSend = !isMuted && gateOpen && !cmdWindowOpen

                    if (shouldSend) {
                        lastLocalTxMs.set(now)
                    }

                    if (isTest) {
                        val copy = ShortArray(FRAME_SAMPLES)
                        if (!isMuted && gateOpen) {
                            System.arraycopy(pcmBuffer, 0, copy, 0, FRAME_SAMPLES)
                        }
                        if (!loopbackQueue.offer(copy)) {
                            loopbackQueue.poll()
                            loopbackQueue.offer(copy)
                        }
                    } else if (shouldSend && peer != null) {
                        packetBuffer[0] = PACKET_VOICE
                        var idx = 1
                        for (i in 0 until FRAME_SAMPLES) {
                            val s = pcmBuffer[i].toInt()
                            packetBuffer[idx++] = (s and 0xFF).toByte()
                            packetBuffer[idx++] = ((s shr 8) and 0xFF).toByte()
                        }
                        try {
                            voiceSocket?.send(DatagramPacket(packetBuffer, FRAME_BYTES + 1, peer, VOICE_PORT))
                        } catch (_: Throwable) {
                        }
                    }

                    if (now - lastUiEmit >= 70L) {
                        lastUiEmit = now
                        val rxActive = !isTest && (now - lastRemoteRxMs.get()) < 380L
                        listener.onTelemetry(
                            micLevel = if (isMuted) 0 else telemetry[0],
                            voiceProb = if (isMuted) 0 else telemetry[1],
                            isTx = shouldSend && (isTest || peer != null),
                            isRx = rxActive,
                            hornShieldActive = telemetry[4] == 1,
                            isSelfTest = isTest
                        )
                    }
                }
            } catch (_: Throwable) {
                if (!running.get()) break
                try { Thread.sleep(300) } catch (_: InterruptedException) { break }
            } finally {
                try { aec?.release() } catch (_: Throwable) {}
                try { ns?.release() } catch (_: Throwable) {}
                try { recorder?.stop() } catch (_: Throwable) {}
                try { recorder?.release() } catch (_: Throwable) {}
            }
        }
    }

    private fun runVoiceReceiveLoop() {
        val rxBytes = ByteArray(FRAME_BYTES + 64)
        while (running.get() && !selfTestMode.get()) {
            try {
                val packet = DatagramPacket(rxBytes, rxBytes.size)
                voiceSocket?.receive(packet)
                val len = packet.length
                if (len < 3 || rxBytes[0] != PACKET_VOICE) continue

                val sender = packet.address
                if (peerAddress.get() == null) peerAddress.set(sender)
                lastPeerSeenMs.set(System.currentTimeMillis())
                lastRemoteRxMs.set(System.currentTimeMillis())

                val count = ((len - 1) / 2).coerceAtMost(FRAME_SAMPLES)
                val frame = ShortArray(FRAME_SAMPLES)
                var idx = 1
                for (i in 0 until count) {
                    val lo = rxBytes[idx++].toInt() and 0xFF
                    val hi = rxBytes[idx++].toInt()
                    frame[i] = ((hi shl 8) or lo).toShort()
                }
                if (!voiceRxQueue.offer(frame)) {
                    voiceRxQueue.poll()
                    voiceRxQueue.offer(frame)
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Throwable) {
            }
        }
    }

    private fun runMusicReceiveLoop() {
        val rxBytes = ByteArray(FRAME_BYTES + 64)
        while (running.get() && !selfTestMode.get()) {
            try {
                val packet = DatagramPacket(rxBytes, rxBytes.size)
                musicSocket?.receive(packet)
                val len = packet.length
                if (len < 3 || rxBytes[0] != PACKET_MUSIC) continue

                // Only Pillion plays incoming UDP music (Rider plays local decoded stream)
                if (isHostMode.get()) continue

                val count = ((len - 1) / 2).coerceAtMost(FRAME_SAMPLES)
                val frame = ShortArray(FRAME_SAMPLES)
                var idx = 1
                for (i in 0 until count) {
                    val lo = rxBytes[idx++].toInt() and 0xFF
                    val hi = rxBytes[idx++].toInt()
                    frame[i] = ((hi shl 8) or lo).toShort()
                }
                if (!musicMixQueue.offer(frame)) {
                    musicMixQueue.poll()
                    musicMixQueue.offer(frame)
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildLowLatencyTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_BYTES * 3)

        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    /**
     * Unified 20ms Mixer Thread:
     * Combines Friend Voice + Shared Music via Native C++ Warm EQ & Smooth Sidechain Auto-Ducking!
     */
    private fun runUnifiedMixerPlaybackLoop() {
        var player: AudioTrack? = null
        try {
            player = buildLowLatencyTrack()
            player.play()

            val outPcm = ShortArray(FRAME_SAMPLES)
            var musicPrimed = false
            var nextTickNs = System.nanoTime()

            while (running.get() && !selfTestMode.get()) {
                val now = System.currentTimeMillis()
                val cfg = dspConfigRef.get()

                val voiceFrame = voiceRxQueue.poll()
                var musicFrame: ShortArray? = null

                // 60ms Jitter Buffer priming for silky smooth music
                if (!musicPrimed) {
                    if (musicMixQueue.size >= 3) {
                        musicPrimed = true
                        musicFrame = musicMixQueue.poll()
                    }
                } else {
                    musicFrame = musicMixQueue.poll()
                    if (musicFrame == null) {
                        musicPrimed = false
                    }
                }

                if (voiceFrame != null || musicFrame != null) {
                    val someoneSpeaking = (now - lastLocalTxMs.get() < 1500L) ||
                        (now - lastRemoteRxMs.get() < 1500L) ||
                        (now < forceDuckUntilMs.get())

                    val musicVol = if (cfg.musicMuted) 0f else cfg.musicVolume
                    val duckTarget = if (cfg.autoDuckEnabled && someoneSpeaking) 0.18f else 1.0f

                    nativeDsp.mixOutput(
                        voicePcm = voiceFrame,
                        musicPcm = musicFrame,
                        outPcm = outPcm,
                        numSamples = FRAME_SAMPLES,
                        voiceBoost = cfg.speakerBoost,
                        musicVolume = musicVol,
                        duckTarget = duckTarget
                    )
                    player.write(outPcm, 0, FRAME_SAMPLES)
                    nextTickNs = System.nanoTime() + 18_000_000L
                } else {
                    val sleepNs = nextTickNs - System.nanoTime()
                    if (sleepNs > 1_000_000L) {
                        Thread.sleep(sleepNs / 1_000_000L)
                    } else {
                        Thread.sleep(8)
                    }
                    nextTickNs = System.nanoTime() + 15_000_000L
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { player?.stop() } catch (_: Throwable) {}
            try { player?.release() } catch (_: Throwable) {}
        }
    }

    private fun runSelfTestPlaybackLoop() {
        var player: AudioTrack? = null
        try {
            player = buildLowLatencyTrack()
            player.play()

            while (running.get() && selfTestMode.get() && loopbackQueue.size < SELF_TEST_DELAY_FRAMES) {
                try { Thread.sleep(20) } catch (_: InterruptedException) { return }
            }

            val outSamples = ShortArray(FRAME_SAMPLES)
            while (running.get() && selfTestMode.get()) {
                val frame = try { loopbackQueue.take() } catch (_: InterruptedException) { break }
                val boost = dspConfigRef.get().speakerBoost
                nativeDsp.mixOutput(frame, null, outSamples, FRAME_SAMPLES, boost, 0f, 1f)
                player.write(outSamples, 0, FRAME_SAMPLES)
            }
        } catch (_: Throwable) {
        } finally {
            try { player?.stop() } catch (_: Throwable) {}
            try { player?.release() } catch (_: Throwable) {}
        }
    }
}
