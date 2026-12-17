package com.intercom.app.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

data class SongItem(
    val uri: Uri,
    val title: String
)

class MusicDecoder(
    private val context: Context,
    private val targetSampleRate: Int = AudioEngine.SAMPLE_RATE,
    private val onPcmFrame: (ShortArray) -> Unit,
    private val onTrackChanged: (
        currentTitle: String,
        currentIndex: Int,
        isPlaying: Boolean,
        nextFive: List<String>,
        allTitles: List<String>
    ) -> Unit
) {
    private val playlist = CopyOnWriteArrayList<SongItem>()
    private val currentIndex = AtomicInteger(0)
    private val playing = AtomicBoolean(false)
    private val skipRequested = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    private var workerThread: Thread? = null

    fun setPlaylist(uris: List<Uri>, append: Boolean = false) {
        if (uris.isEmpty()) return
        val items = uris.map { uri ->
            SongItem(uri = uri, title = resolveTitle(context, uri))
        }
        if (append && playlist.isNotEmpty()) {
            val existingUris = playlist.map { it.uri }.toSet()
            val newOnes = items.filter { it.uri !in existingUris }
            playlist.addAll(newOnes)
        } else {
            playlist.clear()
            playlist.addAll(items)
            currentIndex.set(0)
            skipRequested.set(true)
        }
        emitTrackUpdate()
    }

    fun hasSongs(): Boolean = playlist.isNotEmpty()
    fun isPlaying(): Boolean = playing.get()
    fun getCurrentIndex(): Int = if (playlist.isEmpty()) -1 else currentIndex.get().coerceIn(0, playlist.size - 1)
    fun getAllTitles(): List<String> = playlist.map { it.title }

    fun getCurrentTitle(): String {
        val list = playlist.toList()
        if (list.isEmpty()) return "No songs picked yet"
        val idx = currentIndex.get().coerceIn(0, list.size - 1)
        return list[idx].title
    }

    fun getNextFiveTitles(): List<String> {
        val list = playlist.toList()
        if (list.isEmpty()) return emptyList()
        val start = currentIndex.get().coerceIn(0, list.size - 1)
        if (list.size == 1) {
            return listOf("${list[0].title} (Repeating)")
        }
        val result = mutableListOf<String>()
        val count = minOf(5, list.size - 1)
        for (offset in 1..count) {
            val idx = (start + offset) % list.size
            result.add(list[idx].title)
        }
        return result
    }

    fun play() {
        if (playlist.isEmpty()) return
        playing.set(true)
        ensureWorker()
        emitTrackUpdate()
    }

    fun pause() {
        playing.set(false)
        emitTrackUpdate()
    }

    fun togglePlayPause() {
        if (playing.get()) pause() else play()
    }

    fun playAtIndex(index: Int) {
        val size = playlist.size
        if (size == 0) return
        currentIndex.set(index.coerceIn(0, size - 1))
        skipRequested.set(true)
        playing.set(true)
        ensureWorker()
        emitTrackUpdate()
    }

    fun nextTrack() {
        val size = playlist.size
        if (size == 0) return
        currentIndex.set((currentIndex.get() + 1) % size)
        skipRequested.set(true)
        playing.set(true)
        ensureWorker()
        emitTrackUpdate()
    }

    fun prevTrack() {
        val size = playlist.size
        if (size == 0) return
        currentIndex.set((currentIndex.get() - 1 + size) % size)
        skipRequested.set(true)
        playing.set(true)
        ensureWorker()
        emitTrackUpdate()
    }

    fun stopAndRelease() {
        released.set(true)
        playing.set(false)
        skipRequested.set(true)
        workerThread?.interrupt()
        workerThread = null
    }

    private fun ensureWorker() {
        if (workerThread?.isAlive == true) return
        released.set(false)
        workerThread = Thread({ runDecoderLoop() }, "Intercom-MusicDecoder").apply { start() }
    }

    private fun emitTrackUpdate() {
        onTrackChanged(
            getCurrentTitle(),
            getCurrentIndex(),
            playing.get(),
            getNextFiveTitles(),
            getAllTitles()
        )
    }

    companion object {
        fun resolveTitle(context: Context, uri: Uri): String {
            try {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val raw = c.getString(0) ?: ""
                        if (raw.isNotBlank()) return cleanTitle(raw)
                    }
                }
            } catch (_: Throwable) {
            }
            val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "Track"
            return cleanTitle(fallback)
        }

        fun cleanTitle(raw: String): String {
            return raw.substringBeforeLast('.')
                .replace('_', ' ')
                .replace('-', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { "Track" }
        }
    }

    private fun runDecoderLoop() {
        while (!released.get()) {
            if (!playing.get() || playlist.isEmpty()) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }

            val list = playlist.toList()
            if (list.isEmpty()) continue
            val idx = currentIndex.get().coerceIn(0, list.size - 1)
            val song = list[idx]
            skipRequested.set(false)
            emitTrackUpdate()

            val finishedNaturally = decodeSingleTrack(song.uri)
            if (finishedNaturally && playing.get() && !skipRequested.get() && !released.get()) {
                val size = playlist.size
                if (size > 0) {
                    currentIndex.set((currentIndex.get() + 1) % size)
                    emitTrackUpdate()
                }
            }
        }
    }

    private fun decodeSingleTrack(uri: Uri): Boolean {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(context, uri, null)

            var audioTrackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    format = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || format == null) return true

            extractor.selectTrack(audioTrackIdx)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return true
            var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 44100
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 2

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            val outFrameLen = (AudioEngine.FRAME_SAMPLES * (targetSampleRate.toLong() / AudioEngine.SAMPLE_RATE.toLong())).toInt().coerceAtLeast(AudioEngine.FRAME_SAMPLES)
            val outFrame = ShortArray(outFrameLen)
            var outPos = 0
            var resamplePhase = 0.0
            var nextFrameTimeNs = System.nanoTime()

            while (!outputDone && !released.get() && !skipRequested.get()) {
                if (!playing.get()) {
                    Thread.sleep(40)
                    nextFrameTimeNs = System.nanoTime()
                    continue
                }

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val readSize = extractor.readSampleData(inBuf, 0)
                            if (readSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, readSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size >= 2) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val totalShorts = shortBuf.remaining()
                        val ch = channels.coerceAtLeast(1)
                        val srcFrames = totalShorts / ch
                        if (srcFrames > 1) {
                            val step = srcRate.toDouble() / targetSampleRate.toDouble()
                            val mono = ShortArray(srcFrames)
                            if (ch >= 2) {
                                for (i in 0 until srcFrames) {
                                    val l = shortBuf.get(i * ch).toInt()
                                    val r = shortBuf.get(i * ch + 1).toInt()
                                    mono[i] = ((l + r) / 2).toShort()
                                }
                            } else {
                                shortBuf.get(mono, 0, srcFrames)
                            }

                            var pos = resamplePhase
                            while (pos < srcFrames - 1 && !released.get() && !skipRequested.get()) {
                                val i0 = pos.toInt()
                                val frac = (pos - i0).toFloat()
                                val s0 = mono[i0].toFloat()
                                val s1 = mono[i0 + 1].toFloat()
                                val sample = (s0 + (s1 - s0) * frac).toInt()
                                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                    .toShort()

                                outFrame[outPos++] = sample
                                if (outPos == outFrameLen) {
                                    // Per-frame RMS leveler keeps quiet MP3s punchy without clipping loud tracks
                                    var sumSq = 0.0
                                    for (k in 0 until outFrameLen) {
                                        val v = outFrame[k].toDouble()
                                        sumSq += v * v
                                    }
                                    val rms = sqrt(sumSq / outFrameLen)
                                    if (rms > 350.0) {
                                        val gain = (5800.0 / rms).coerceIn(0.85, 2.2)
                                        for (k in 0 until outFrameLen) {
                                            outFrame[k] = (outFrame[k] * gain).toInt()
                                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                                .toShort()
                                        }
                                    }

                                    val nowNs = System.nanoTime()
                                    val sleepNs = nextFrameTimeNs - nowNs
                                    if (sleepNs > 1_000_000L) {
                                        Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                                        nextFrameTimeNs += 20_000_000L
                                    } else if (sleepNs < -80_000_000L) {
                                        nextFrameTimeNs = nowNs + 20_000_000L
                                    } else {
                                        nextFrameTimeNs += 20_000_000L
                                    }

                                    if (playing.get() && !skipRequested.get()) {
                                        onPcmFrame(outFrame.copyOf())
                                    }
                                    outPos = 0
                                }
                                pos += step
                            }
                            resamplePhase = (pos - (srcFrames - 1)).coerceAtLeast(0.0)
                        }
                    }

                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
            return outputDone
        } catch (_: Throwable) {
            try { Thread.sleep(250) } catch (_: Throwable) {}
            return true
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }
}
