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
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

class AudioEngine(
    private val listener: EngineListener
) {
    interface EngineListener {
        fun onConnectionChanged(state: String, peerInfo: String)
        fun onTelemetry(
            micLevel: Int,
            voiceProb: Int,
            noiseFloor: Int,
            isTx: Boolean,
            isRx: Boolean,
            hornShieldActive: Boolean,
            isSelfTest: Boolean
        )
    }

    companion object {
        const val DISCOVERY_PORT = 50001
        const val AUDIO_PORT = 50002
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 320 // 20 ms per frame
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val PACKET_TYPE_AUDIO: Byte = 0x01
        private const val PACKET_TYPE_PING: Byte = 0x02
        private const val SELF_TEST_DELAY_FRAMES = 25 // 25 * 20ms = 500ms Helmet Loopback
    }

    private val running = AtomicBoolean(false)
    private val selfTestMode = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val dspConfigRef = AtomicReference(DspConfig())
    private val peerAddress = AtomicReference<InetAddress?>(null)

    private val nativeDsp = NativeDspEngine()
    private var audioSocket: DatagramSocket? = null
    private var discoverySocket: DatagramSocket? = null

    private var txThread: Thread? = null
    private var rxThread: Thread? = null
    private var discoveryThread: Thread? = null
    private val loopbackQueue = ArrayBlockingQueue<ShortArray>(48)

    @Volatile
    private var lastRxPacketTime = 0L

    fun isRnnoiseEnabled(): Boolean = nativeDsp.isRnnoiseActive()

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
    }

    fun updateDspConfig(cfg: DspConfig) {
        dspConfigRef.set(cfg)
        nativeDsp.updateConfig(cfg)
    }

    fun startIntercom(isHost: Boolean, manualPeerIp: String?, cfg: DspConfig) {
        stop()
        updateDspConfig(cfg)
        selfTestMode.set(false)
        running.set(true)
        peerAddress.set(null)

        if (!manualPeerIp.isNullOrBlank()) {
            try {
                peerAddress.set(InetAddress.getByName(manualPeerIp.trim()))
                listener.onConnectionChanged("CONNECTED", "Manual Peer: ${manualPeerIp.trim()}")
            } catch (_: Exception) {
            }
        } else {
            listener.onConnectionChanged(
                if (isHost) "HOSTING" else "SEARCHING",
                if (isHost) "Waiting for Pillion on Wi-Fi..." else "Auto-discovering Rider..."
            )
        }

        try {
            audioSocket = DatagramSocket(AUDIO_PORT).apply {
                reuseAddress = true
                soTimeout = 500
            }
        } catch (e: Exception) {
            listener.onConnectionChanged("ERROR", "Port busy: ${e.localizedMessage}")
            running.set(false)
            return
        }

        discoveryThread = Thread({ runDiscoveryLoop(isHost) }, "Intercom-Discovery").apply { start() }
        rxThread = Thread({ runUdpReceiveLoop() }, "Intercom-RX").apply { start() }
        txThread = Thread({ runTransmitLoop() }, "Intercom-TX").apply { start() }
    }

    fun startSelfTest(cfg: DspConfig) {
        stop()
        updateDspConfig(cfg)
        selfTestMode.set(true)
        running.set(true)
        loopbackQueue.clear()

        listener.onConnectionChanged(
            "MIC TEST",
            "Speak in Helmet • 0.5s Earbuds Loopback Active"
        )

        rxThread = Thread({ runSelfTestPlaybackLoop() }, "Intercom-TestRX").apply { start() }
        txThread = Thread({ runTransmitLoop() }, "Intercom-TestTX").apply { start() }
    }

    fun stop() {
        running.set(false)
        selfTestMode.set(false)
        try { audioSocket?.close() } catch (_: Exception) {}
        try { discoverySocket?.close() } catch (_: Exception) {}
        audioSocket = null
        discoverySocket = null
        txThread?.interrupt()
        rxThread?.interrupt()
        discoveryThread?.interrupt()
        txThread = null
        rxThread = null
        discoveryThread = null
        loopbackQueue.clear()
        peerAddress.set(null)
    }

    fun release() {
        stop()
        nativeDsp.release()
    }

    private fun runDiscoveryLoop(isHost: Boolean) {
        try {
            discoverySocket = DatagramSocket(if (isHost) DISCOVERY_PORT else 0).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1000
            }
            val buf = ByteArray(256)
            val deviceModel = Build.MODEL ?: "RiderPhone"

            while (running.get() && !selfTestMode.get()) {
                if (isHost) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        discoverySocket?.receive(packet)
                        val msg = String(packet.data, 0, packet.length)
                        if (msg.startsWith("INTERCOM_DISCOVER")) {
                            val reply = "INTERCOM_HOST:$deviceModel".toByteArray()
                            discoverySocket?.send(
                                DatagramPacket(reply, reply.size, packet.address, packet.port)
                            )
                            if (peerAddress.get() == null) {
                                peerAddress.set(packet.address)
                                listener.onConnectionChanged(
                                    "CONNECTED",
                                    "Pillion Linked • ${packet.address.hostAddress}"
                                )
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                    }
                } else {
                    if (peerAddress.get() == null) {
                        val localIp = NetworkUtils.getLocalIpAddress()
                        val candidates = NetworkUtils.getBroadcastCandidates(localIp)
                        val req = "INTERCOM_DISCOVER:$deviceModel".toByteArray()
                        for (ip in candidates) {
                            try {
                                val target = InetAddress.getByName(ip)
                                discoverySocket?.send(
                                    DatagramPacket(req, req.size, target, DISCOVERY_PORT)
                                )
                            } catch (_: Exception) {
                            }
                        }
                        try {
                            val resp = DatagramPacket(buf, buf.size)
                            discoverySocket?.receive(resp)
                            val msg = String(resp.data, 0, resp.length)
                            if (msg.startsWith("INTERCOM_HOST:")) {
                                val hostName = msg.substringAfter("INTERCOM_HOST:")
                                peerAddress.set(resp.address)
                                listener.onConnectionChanged(
                                    "CONNECTED",
                                    "Linked to $hostName (${resp.address.hostAddress})"
                                )
                            }
                        } catch (_: SocketTimeoutException) {
                        }
                    } else {
                        try {
                            Thread.sleep(1500)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { discoverySocket?.close() } catch (_: Exception) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun runTransmitLoop() {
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
                listener.onConnectionChanged("ERROR", "Mic init failed (Check permission)")
                return
            }

            val sessionId = recorder.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }

            recorder.startRecording()

            val pcmBuffer = ShortArray(FRAME_SAMPLES)
            val telemetry = IntArray(5)
            val packetBuffer = ByteArray(FRAME_BYTES + 1)
            val pingBuffer = byteArrayOf(PACKET_TYPE_PING)

            var lastPingTime = 0L
            var lastUiEmit = 0L

            while (running.get()) {
                val read = recorder.read(pcmBuffer, 0, FRAME_SAMPLES)
                if (read != FRAME_SAMPLES) continue

                val now = System.currentTimeMillis()
                val isTest = selfTestMode.get()
                val peer = peerAddress.get()

                if (!isTest && peer != null && now - lastPingTime > 2000L) {
                    lastPingTime = now
                    try {
                        audioSocket?.send(DatagramPacket(pingBuffer, 1, peer, AUDIO_PORT))
                    } catch (_: Exception) {
                    }
                }

                // Run full Native C++ 5-Stage DSP + RNNoise / Spectral Wiener
                val gateOpen = nativeDsp.processFrame(pcmBuffer, FRAME_SAMPLES, telemetry)
                val isMuted = muted.get()
                val shouldSend = !isMuted && gateOpen

                if (isTest) {
                    // Push processed frame into 500ms loopback buffer
                    val copy = ShortArray(FRAME_SAMPLES)
                    if (shouldSend) {
                        System.arraycopy(pcmBuffer, 0, copy, 0, FRAME_SAMPLES)
                    }
                    if (!loopbackQueue.offer(copy)) {
                        loopbackQueue.poll()
                        loopbackQueue.offer(copy)
                    }
                } else if (shouldSend && peer != null) {
                    packetBuffer[0] = PACKET_TYPE_AUDIO
                    var idx = 1
                    for (i in 0 until FRAME_SAMPLES) {
                        val s = pcmBuffer[i].toInt()
                        packetBuffer[idx++] = (s and 0xFF).toByte()
                        packetBuffer[idx++] = ((s shr 8) and 0xFF).toByte()
                    }
                    try {
                        audioSocket?.send(
                            DatagramPacket(packetBuffer, FRAME_BYTES + 1, peer, AUDIO_PORT)
                        )
                    } catch (_: Exception) {
                    }
                }

                if (now - lastUiEmit >= 65L) {
                    lastUiEmit = now
                    val rxActive = !isTest && (now - lastRxPacketTime) < 350L
                    listener.onTelemetry(
                        micLevel = if (isMuted) 0 else telemetry[0],
                        voiceProb = if (isMuted) 0 else telemetry[1],
                        noiseFloor = telemetry[2],
                        isTx = shouldSend && (isTest || peer != null),
                        isRx = rxActive,
                        hornShieldActive = telemetry[4] == 1,
                        isSelfTest = isTest
                    )
                }
            }
        } catch (_: Exception) {
        } finally {
            try { aec?.release() } catch (_: Exception) {}
            try { ns?.release() } catch (_: Exception) {}
            try { recorder?.stop() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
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

    private fun runSelfTestPlaybackLoop() {
        var player: AudioTrack? = null
        try {
            player = buildLowLatencyTrack()
            player.play()

            // Wait until ~500ms of audio is buffered so rider hears clear delayed playback
            while (running.get() && selfTestMode.get() && loopbackQueue.size < SELF_TEST_DELAY_FRAMES) {
                try {
                    Thread.sleep(20)
                } catch (_: InterruptedException) {
                    return
                }
            }

            val outSamples = ShortArray(FRAME_SAMPLES)
            while (running.get() && selfTestMode.get()) {
                val frame = try {
                    loopbackQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                val boost = dspConfigRef.get().speakerBoost
                for (i in 0 until FRAME_SAMPLES) {
                    val v = (frame[i] * boost).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    outSamples[i] = v.toShort()
                }
                player.write(outSamples, 0, FRAME_SAMPLES)
            }
        } catch (_: Exception) {
        } finally {
            try { player?.stop() } catch (_: Exception) {}
            try { player?.release() } catch (_: Exception) {}
        }
    }

    private fun runUdpReceiveLoop() {
        var player: AudioTrack? = null
        try {
            player = buildLowLatencyTrack()
            player.play()

            val rxBytes = ByteArray(FRAME_BYTES + 64)
            val outSamples = ShortArray(FRAME_SAMPLES + 32)

            while (running.get() && !selfTestMode.get()) {
                try {
                    val packet = DatagramPacket(rxBytes, rxBytes.size)
                    audioSocket?.receive(packet)
                    val len = packet.length
                    if (len < 1) continue

                    val sender = packet.address
                    if (peerAddress.get() == null || peerAddress.get() != sender) {
                        peerAddress.set(sender)
                        listener.onConnectionChanged(
                            "CONNECTED",
                            "Live Peer • ${sender.hostAddress}"
                        )
                    }

                    if (rxBytes[0] == PACKET_TYPE_AUDIO && len > 1) {
                        lastRxPacketTime = System.currentTimeMillis()
                        val sampleCount = ((len - 1) / 2).coerceAtMost(outSamples.size)
                        val boost = dspConfigRef.get().speakerBoost

                        var idx = 1
                        for (i in 0 until sampleCount) {
                            val lo = rxBytes[idx++].toInt() and 0xFF
                            val hi = rxBytes[idx++].toInt()
                            val sample = (hi shl 8) or lo
                            val boosted = (sample * boost).roundToInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            outSamples[i] = boosted.toShort()
                        }
                        player.write(outSamples, 0, sampleCount)
                    }
                } catch (_: SocketTimeoutException) {
                }
            }
        } catch (_: Exception) {
        } finally {
            try { player?.stop() } catch (_: Exception) {}
            try { player?.release() } catch (_: Exception) {}
        }
    }
}
