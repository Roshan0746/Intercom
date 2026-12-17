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
import kotlin.math.PI
import kotlin.math.sin

class AudioEngine(
    private val listener: EngineListener
) {
    interface EngineListener {
        fun onConnectionChanged(state: String, peerInfo: String, isConnected: Boolean)
        fun onPeerTelemetry(peerBattery: Int, pingMs: Int)
        fun onRemoteTrackSync(title: String, isPlaying: Boolean, nextFive: List<String>)
        fun onRemoteMusicCommand(cmd: String)
        fun isVoiceCommandWindowOpen(): Boolean
        fun onMicFramePeek(pcm: ShortArray)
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
        private const val PACKET_MUSIC_SEQ: Byte = 0x04
        const val MUSIC_STREAM_RATE = 24000
        const val MUSIC_STREAM_SAMPLES = 480 // 20ms @ 24kHz
        private const val SELF_TEST_DELAY_FRAMES = 25 // 500ms voice loopback
        const val CUE_NONE = 0
        const val CUE_WAKE = 1     // Rising 3-note Siri-style assistant active chime (330ms)
        const val CUE_OK = 2       // Crisp 2-note command accepted confirmation (170ms)
        const val CUE_TIMEOUT = 3  // Soft falling tone when listen window ends (210ms)
    }

    private val running = AtomicBoolean(false)
    private val selfTestMode = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val musicOnlyMode = AtomicBoolean(false)
    private val musicSeqOut = AtomicInteger(0)
    private val lastMusicSeqIn = AtomicInteger(-1)
    private val micPausedForVoiceCmd = AtomicBoolean(false)
    private val micIsReleased = AtomicBoolean(true)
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

    // Larger jitter buffers for silky-smooth music playback (up to ~480ms cushion)
    private val voiceRxQueue = ArrayBlockingQueue<ShortArray>(16)
    private val musicMixQueue = ArrayBlockingQueue<ShortArray>(24)
    private val loopbackQueue = ArrayBlockingQueue<ShortArray>(56)

    private val localBatteryPct = AtomicInteger(100)
    private val lastPeerSeenMs = AtomicLong(0L)
    private val lastLocalTxMs = AtomicLong(0L)
    private val lastRemoteRxMs = AtomicLong(0L)
    private val forceDuckUntilMs = AtomicLong(0L)
    private val activeCueType = AtomicInteger(CUE_NONE)
    private val cueCursor = AtomicInteger(0)

    @Volatile private var peerConnectedNotified = false
    @Volatile private var currentTrackTitle = "No songs picked yet"
    @Volatile private var currentTrackPlaying = false
    @Volatile private var currentNextFive: List<String> = emptyList()

    fun isRnnoiseEnabled(): Boolean = nativeDsp.isRnnoiseActive()
    fun isHost(): Boolean = isHostMode.get()
    fun isConnected(): Boolean = peerAddress.get() != null && (System.currentTimeMillis() - lastPeerSeenMs.get() < 7500L)

    fun setMuted(isMuted: Boolean) = muted.set(isMuted)
    fun setMusicOnlyMode(enabled: Boolean) = musicOnlyMode.set(enabled)
    fun isMusicOnlyMode(): Boolean = musicOnlyMode.get()

    /**
     * Cleanly releases AudioRecord so Android's built-in SpeechRecognizer can capture
     * crystal-clear audio without mic conflict, while AudioTrack (music & voice RX) stays alive.
     */
    fun pauseMicForVoiceCommand(onReleased: () -> Unit) {
        micPausedForVoiceCmd.set(true)
        if (!running.get() || micIsReleased.get()) {
            onReleased()
            return
        }
        Thread({
            val deadline = System.currentTimeMillis() + 550L
            while (running.get() && !micIsReleased.get() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(20) } catch (_: InterruptedException) { break }
            }
            onReleased()
        }, "Intercom-MicHandoff").start()
    }

    fun resumeMicAfterVoiceCommand() {
        micPausedForVoiceCmd.set(false)
    }
    fun setLocalBattery(pct: Int) = localBatteryPct.set(pct.coerceIn(0, 100))

    fun triggerTemporaryDuck(durationMs: Long) {
        forceDuckUntilMs.set(System.currentTimeMillis() + durationMs)
    }

    fun clearTemporaryDuck() {
        forceDuckUntilMs.set(0L)
    }

    /**
     * Plays unmistakable Assistant cues directly inside AudioTrack so Bluetooth earbuds
     * always play them clearly regardless of ring/notification volume!
     */
    fun playCue(type: Int) {
        cueCursor.set(0)
        activeCueType.set(type)
    }

    fun playWakeChime() = playCue(CUE_WAKE)

    private fun isCuePending(): Boolean = activeCueType.get() != CUE_NONE

    private fun overlayWakeChime(outPcm: ShortArray) {
        val type = activeCueType.get()
        if (type == CUE_NONE) return

        val totalSamples = when (type) {
            CUE_WAKE -> 5280     // 330ms rising 3-note chime (D5 -> A5 -> D6)
            CUE_OK -> 2720       // 170ms crisp 2-note confirm (C6 -> G6)
            else -> 3360         // 210ms soft falling cancel/timeout (C5 -> F4)
        }
        var pos = cueCursor.get()
        for (i in 0 until FRAME_SAMPLES) {
            if (pos >= totalSamples) {
                activeCueType.set(CUE_NONE)
                cueCursor.set(0)
                return
            }

            val freq: Double
            val amp: Double
            val notePos: Int
            val noteLen: Int

            when (type) {
                CUE_WAKE -> {
                    noteLen = 1760 // 110ms per note
                    when {
                        pos < noteLen -> { freq = 587.33; notePos = pos }
                        pos < noteLen * 2 -> { freq = 880.0; notePos = pos - noteLen }
                        else -> { freq = 1174.66; notePos = pos - noteLen * 2 }
                    }
                    amp = 19500.0
                }
                CUE_OK -> {
                    noteLen = 1360 // 85ms per note
                    if (pos < noteLen) {
                        freq = 1046.5; notePos = pos
                    } else {
                        freq = 1568.0; notePos = pos - noteLen
                    }
                    amp = 17000.0
                }
                else -> {
                    noteLen = 1680 // 105ms per note
                    if (pos < noteLen) {
                        freq = 523.25; notePos = pos
                    } else {
                        freq = 349.23; notePos = pos - noteLen
                    }
                    amp = 12500.0
                }
            }

            val attack = (notePos / 110.0).coerceIn(0.0, 1.0)
            val release = ((noteLen - notePos) / 260.0).coerceIn(0.0, 1.0)
            val env = attack * release

            // Rich fundamental + gentle 2nd harmonic so chime cuts cleanly through helmet/road noise
            val t = pos.toDouble() / SAMPLE_RATE
            val wave = sin(2.0 * PI * freq * t) + 0.28 * sin(2.0 * PI * freq * 2.0 * t)
            val sample = (wave * amp * env * 0.78).toInt()

            val mixed = (outPcm[i].toInt() + sample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            outPcm[i] = mixed.toShort()
            pos++
        }
        cueCursor.set(pos)
    }

    private fun overlayWakeChimeStereo(outStereo: ShortArray) {
        val monoTemp = ShortArray(FRAME_SAMPLES)
        overlayWakeChime(monoTemp)
        for (i in 0 until FRAME_SAMPLES) {
            val c = monoTemp[i].toInt()
            if (c != 0) {
                outStereo[i * 2 + 0] = (outStereo[i * 2 + 0].toInt() + c).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                outStereo[i * 2 + 1] = (outStereo[i * 2 + 1].toInt() + c).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
    }

    fun updateDspConfig(cfg: DspConfig) {
        dspConfigRef.set(cfg)
        nativeDsp.updateConfig(cfg)
    }

    fun updateTrackMeta(title: String, isPlaying: Boolean, nextFive: List<String>) {
        currentTrackTitle = title
        currentTrackPlaying = isPlaying
        currentNextFive = nextFive
        if (!selfTestMode.get()) {
            sendControlMessage("TRACK|${if (isPlaying) 1 else 0}|$title|${nextFive.joinToString(";;")}")
        }
    }

    fun sendRemoteMusicCommand(cmd: String) {
        sendControlMessage("MCMD|$cmd")
    }

    /**
     * Called by MusicDecoder every 20ms with 320-sample 16kHz PCM.
     * Plays locally in BOTH Ride Mode AND Test Mode, and streams to Pillion in Ride Mode!
     */
    private fun downsampleTo16k320(src: ShortArray): ShortArray {
        if (src.size == FRAME_SAMPLES) return src
        val out = ShortArray(FRAME_SAMPLES)
        val ratio = src.size.toDouble() / FRAME_SAMPLES.toDouble()
        for (i in 0 until FRAME_SAMPLES) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceIn(0, src.size - 2)
            val frac = (pos - i0).toFloat()
            val v = src[i0] + (src[i0 + 1] - src[i0]) * frac
            out[i] = v.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    fun pushLocalMusicFrame(pcm: ShortArray) {
        if (!running.get() || pcm.isEmpty()) return

        val mixFrame = downsampleTo16k320(pcm)
        if (!musicMixQueue.offer(mixFrame)) {
            musicMixQueue.poll()
            musicMixQueue.offer(mixFrame)
        }

        if (selfTestMode.get()) return
        val peer = peerAddress.get()
        val sock = musicSocket
        if (peer != null && sock != null && !sock.isClosed) {
            try {
                val seq = musicSeqOut.incrementAndGet() and 0xFFFF
                val payloadBytes = pcm.size * 2
                val bytes = ByteArray(1 + 2 + payloadBytes)
                bytes[0] = PACKET_MUSIC_SEQ
                bytes[1] = ((seq shr 8) and 0xFF).toByte()
                bytes[2] = (seq and 0xFF).toByte()
                var idx = 3
                for (i in pcm.indices) {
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
        isHostMode.set(true)
        selfTestMode.set(true)
        running.set(true)
        loopbackQueue.clear()
        musicMixQueue.clear()

        listener.onConnectionChanged("TESTING", "Test Mode: Voice + Music + Hey Intercom active", false)
        mixerPlaybackThread = Thread({ runSelfTestPlaybackLoop() }, "Intercom-TestRX").apply { start() }
        txThread = Thread({ runTransmitLoop() }, "Intercom-TestTX").apply { start() }
    }

    fun stop() {
        running.set(false)
        selfTestMode.set(false)
        micPausedForVoiceCmd.set(false)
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

            if (peer != null && now - lastHbSentMs >= 480L) {
                lastHbSentMs = now
                try {
                    val msg = "HB|${localBatteryPct.get()}|$now".toByteArray(Charsets.UTF_8)
                    controlSocket?.send(DatagramPacket(msg, msg.size, peer, CONTROL_PORT))
                } catch (_: Throwable) {
                }
            }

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

                if (peerAddress.get() == null) peerAddress.set(sender)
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
        while (running.get()) {
            if (micPausedForVoiceCmd.get()) {
                micIsReleased.set(true)
                try { Thread.sleep(30) } catch (_: InterruptedException) { if (!running.get()) break }
                continue
            }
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
                micIsReleased.set(false)

                val pcmBuffer = ShortArray(FRAME_SAMPLES)
                val telemetry = IntArray(5)
                val packetBuffer = ByteArray(FRAME_BYTES + 1)

                var lastUiEmit = 0L
                var zeroReadCount = 0

                while (running.get() && !micPausedForVoiceCmd.get()) {
                    val read = recorder.read(pcmBuffer, 0, FRAME_SAMPLES)
                    if (read != FRAME_SAMPLES) {
                        zeroReadCount++
                        if (zeroReadCount > 80) break
                        continue
                    }
                    zeroReadCount = 0

                    val now = System.currentTimeMillis()
                    val isTest = selfTestMode.get()
                    val peer = peerAddress.get()
                    val isMuted = muted.get()

                    // Run 5-stage Native C++ DSP + RNNoise / Wiener for intercom audio
                    val gateOpen = nativeDsp.processFrame(pcmBuffer, FRAME_SAMPLES, telemetry)
                    if (!isMuted) {
                        listener.onMicFramePeek(pcmBuffer)
                    }

                    // Pause outgoing voice / loopback while speaking a command after wake phrase
                    val cmdWindowOpen = listener.isVoiceCommandWindowOpen()
                    val shouldSend = !isMuted && !musicOnlyMode.get() && gateOpen && !cmdWindowOpen

                    if (shouldSend) {
                        lastLocalTxMs.set(now)
                    }

                    if (isTest) {
                        val copy = ShortArray(FRAME_SAMPLES)
                        if (shouldSend) {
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
                micIsReleased.set(true)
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
                val pType = rxBytes[0]
                if (pType != PACKET_MUSIC && pType != PACKET_MUSIC_SEQ) continue
                if (isHostMode.get()) continue

                val startIdx: Int
                if (pType == PACKET_MUSIC_SEQ) {
                    if (len < 5) continue
                    val seq = ((rxBytes[1].toInt() and 0xFF) shl 8) or (rxBytes[2].toInt() and 0xFF)
                    val prevSeq = lastMusicSeqIn.getAndSet(seq)
                    if (prevSeq >= 0) {
                        val diff = (seq - prevSeq) and 0xFFFF
                        // Drop stale/out-of-order packets (> 12 frames behind)
                        if (diff == 0 || diff > 32768) continue
                    }
                    startIdx = 3
                } else {
                    if (len < 3) continue
                    startIdx = 1
                }

                val rawSampleCount = (len - startIdx) / 2
                if (rawSampleCount <= 0) continue
                val rawArr = ShortArray(rawSampleCount)
                var idx = startIdx
                for (i in 0 until rawSampleCount) {
                    val lo = rxBytes[idx++].toInt() and 0xFF
                    val hi = rxBytes[idx++].toInt()
                    rawArr[i] = ((hi shl 8) or lo).toShort()
                }
                val frame = downsampleTo16k320(rawArr)
                if (!musicMixQueue.offer(frame)) {
                    musicMixQueue.poll()
                    musicMixQueue.offer(frame)
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildLowLatencyTrack(stereo: Boolean = false): AudioTrack {
        val mask = if (stereo) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val frameBytes = if (stereo) FRAME_BYTES * 2 else FRAME_BYTES
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            mask,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameBytes * 4)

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
                    .setChannelMask(mask)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    private fun runUnifiedMixerPlaybackLoop() {
        var player: AudioTrack? = null
        try {
            player = buildLowLatencyTrack(stereo = true)
            player.play()

            val outStereo = ShortArray(FRAME_SAMPLES * 2)
            val silenceStereo = ShortArray(FRAME_SAMPLES * 2)
            var musicPrimed = false
            var emptyMusicTicks = 0
            var nextTickNs = System.nanoTime()

            while (running.get() && !selfTestMode.get()) {
                val now = System.currentTimeMillis()
                val cfg = dspConfigRef.get()

                val voiceFrame = voiceRxQueue.poll()
                var musicFrame: ShortArray? = null

                if (!musicPrimed) {
                    if (musicMixQueue.size >= 3) {
                        musicPrimed = true
                        emptyMusicTicks = 0
                        musicFrame = musicMixQueue.poll()
                    }
                } else {
                    musicFrame = musicMixQueue.poll()
                    if (musicFrame == null) {
                        emptyMusicTicks++
                        if (emptyMusicTicks >= 6) {
                            musicPrimed = false
                            emptyMusicTicks = 0
                        }
                    } else {
                        emptyMusicTicks = 0
                    }
                }

                val chimePending = isCuePending()
                if (voiceFrame != null || musicFrame != null || chimePending) {
                    val someoneSpeaking = (now - lastLocalTxMs.get() < 480L) ||
                        (now - lastRemoteRxMs.get() < 480L) ||
                        (now < forceDuckUntilMs.get())

                    val musicVol = if (cfg.musicMuted) 0f else cfg.musicVolume
                    val duckTarget = when {
                        listener.isVoiceCommandWindowOpen() || (now < forceDuckUntilMs.get()) -> 0.06f
                        cfg.autoDuckEnabled && someoneSpeaking -> 0.28f
                        else -> 1.0f
                    }

                    if (voiceFrame != null || musicFrame != null) {
                        nativeDsp.mixStereoOutput(
                            voicePcm = voiceFrame,
                            musicPcm = musicFrame,
                            outStereoPcm = outStereo,
                            numSamples = FRAME_SAMPLES,
                            voiceBoost = cfg.speakerBoost,
                            musicVolume = musicVol,
                            duckTarget = duckTarget,
                            routeMode = cfg.earRouteMode,
                            hasVoiceActivity = someoneSpeaking
                        )
                    } else {
                        System.arraycopy(silenceStereo, 0, outStereo, 0, FRAME_SAMPLES * 2)
                    }
                    if (chimePending) overlayWakeChimeStereo(outStereo)
                    player.write(outStereo, 0, FRAME_SAMPLES * 2)
                }

                nextTickNs += 20_000_000L
                val sleepNs = nextTickNs - System.nanoTime()
                if (sleepNs > 1_000_000L) {
                    Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                } else if (sleepNs < -60_000_000L) {
                    nextTickNs = System.nanoTime()
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { player?.stop() } catch (_: Throwable) {}
            try { player?.release() } catch (_: Throwable) {}
        }
    }

    /**
     * Test Mode Unified Mixer:
     * Plays 0.5s delayed helmet voice loopback + live Music (immediately!) + Auto-Duck + Wake Chime!
     */
    private fun runSelfTestPlaybackLoop() {
        var player: AudioTrack? = null
        try {
            player = buildLowLatencyTrack(stereo = true)
            player.play()

            val outSamples = ShortArray(FRAME_SAMPLES * 2)
            val silence = ShortArray(FRAME_SAMPLES * 2)
            var loopbackPrimed = false
            var musicPrimed = false
            var emptyMusicTicks = 0
            var nextTickNs = System.nanoTime()

            while (running.get() && selfTestMode.get()) {
                val now = System.currentTimeMillis()
                val cfg = dspConfigRef.get()

                var voiceFrame: ShortArray? = null
                if (!loopbackPrimed) {
                    if (loopbackQueue.size >= SELF_TEST_DELAY_FRAMES) {
                        loopbackPrimed = true
                        voiceFrame = loopbackQueue.poll()
                    }
                } else {
                    voiceFrame = loopbackQueue.poll()
                }

                var musicFrame: ShortArray? = null
                if (!musicPrimed) {
                    if (musicMixQueue.size >= 3) {
                        musicPrimed = true
                        emptyMusicTicks = 0
                        musicFrame = musicMixQueue.poll()
                    }
                } else {
                    musicFrame = musicMixQueue.poll()
                    if (musicFrame == null) {
                        emptyMusicTicks++
                        if (emptyMusicTicks >= 6) {
                            musicPrimed = false
                            emptyMusicTicks = 0
                        }
                    } else {
                        emptyMusicTicks = 0
                    }
                }

                val chimePending = isCuePending()
                if (voiceFrame != null || musicFrame != null || chimePending) {
                    val someoneSpeaking = (now - lastLocalTxMs.get() < 480L) ||
                        (now < forceDuckUntilMs.get())
                    val musicVol = if (cfg.musicMuted) 0f else cfg.musicVolume
                    val duckTarget = when {
                        listener.isVoiceCommandWindowOpen() || (now < forceDuckUntilMs.get()) -> 0.06f
                        cfg.autoDuckEnabled && someoneSpeaking -> 0.28f
                        else -> 1.0f
                    }

                    if (voiceFrame != null || musicFrame != null) {
                        nativeDsp.mixStereoOutput(
                            voicePcm = voiceFrame,
                            musicPcm = musicFrame,
                            outStereoPcm = outSamples,
                            numSamples = FRAME_SAMPLES,
                            voiceBoost = cfg.speakerBoost,
                            musicVolume = musicVol,
                            duckTarget = duckTarget,
                            routeMode = cfg.earRouteMode,
                            hasVoiceActivity = someoneSpeaking
                        )
                    } else {
                        System.arraycopy(silence, 0, outSamples, 0, FRAME_SAMPLES * 2)
                    }
                    if (chimePending) overlayWakeChimeStereo(outSamples)
                    player.write(outSamples, 0, FRAME_SAMPLES * 2)
                }

                nextTickNs += 20_000_000L
                val sleepNs = nextTickNs - System.nanoTime()
                if (sleepNs > 1_000_000L) {
                    Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                } else if (sleepNs < -60_000_000L) {
                    nextTickNs = System.nanoTime()
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { player?.stop() } catch (_: Throwable) {}
            try { player?.release() } catch (_: Throwable) {}
        }
    }
}
