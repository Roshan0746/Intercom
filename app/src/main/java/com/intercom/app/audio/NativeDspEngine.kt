package com.intercom.app.audio

class NativeDspEngine {

    companion object {
        @Volatile
        private var loaded = false

        init {
            try {
                System.loadLibrary("intercom_dsp")
                loaded = true
            } catch (_: Throwable) {
                loaded = false
            }
        }
    }

    private var handle: Long = 0L

    init {
        if (loaded) {
            try {
                handle = nativeCreate()
            } catch (_: Throwable) {
                handle = 0L
            }
        }
    }

    fun isRnnoiseActive(): Boolean {
        return try {
            loaded && handle != 0L && nativeIsRnnoiseEnabled()
        } catch (_: Throwable) {
            false
        }
    }

    fun updateConfig(cfg: DspConfig) {
        if (handle == 0L) return
        try {
            nativeUpdateConfig(
                handle,
                cfg.micGain,
                cfg.windCutHz,
                cfg.aiStrength,
                cfg.clarityEq,
                cfg.voxMarginDb,
                cfg.hornShieldMode,
                cfg.voxEnabled,
                cfg.rawBypass
            )
        } catch (_: Throwable) {
        }
    }

    fun processFrame(pcmInOut: ShortArray, numSamples: Int, telemetryOut: IntArray): Boolean {
        if (handle == 0L) return true
        return try {
            nativeProcessFrame(handle, pcmInOut, numSamples, telemetryOut)
        } catch (_: Throwable) {
            true
        }
    }

    fun mixOutput(
        voicePcm: ShortArray?,
        musicPcm: ShortArray?,
        outPcm: ShortArray,
        numSamples: Int,
        voiceBoost: Float,
        musicVolume: Float,
        duckTarget: Float
    ) {
        if (handle == 0L) {
            // Safe Kotlin fallback mixer
            for (i in 0 until numSamples) {
                val v = if (voicePcm != null) (voicePcm[i] * voiceBoost).toInt() else 0
                val m = if (musicPcm != null) (musicPcm[i] * musicVolume * duckTarget).toInt() else 0
                outPcm[i] = (v + m).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return
        }
        try {
            nativeMixOutput(handle, voicePcm, musicPcm, outPcm, numSamples, voiceBoost, musicVolume, duckTarget)
        } catch (_: Throwable) {
        }
    }

    fun mixStereoOutput(
        voicePcm: ShortArray?,
        musicPcm: ShortArray?,
        outStereoPcm: ShortArray,
        numSamples: Int,
        voiceBoost: Float,
        musicVolume: Float,
        duckTarget: Float,
        routeMode: Int,
        hasVoiceActivity: Boolean
    ) {
        if (handle == 0L) {
            val cap = if (routeMode == DspConfig.ROUTE_BOTH_60_40) {
                minOf(0.68f, (0.40f / 0.60f) * maxOf(0.5f, voiceBoost))
            } else {
                minOf(0.75f, 0.72f * maxOf(0.5f, voiceBoost))
            }
            val effMusic = minOf(musicVolume, cap)
            for (i in 0 until numSamples) {
                val v = if (voicePcm != null) (voicePcm[i] * voiceBoost).toInt() else 0
                val m = if (musicPcm != null) (musicPcm[i] * effMusic * duckTarget).toInt() else 0
                val l = if (routeMode == DspConfig.ROUTE_SPLIT_LR) m else (v + m)
                val r = if (routeMode == DspConfig.ROUTE_SPLIT_LR) v else (v + m)
                outStereoPcm[i * 2 + 0] = l.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                outStereoPcm[i * 2 + 1] = r.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return
        }
        try {
            nativeMixStereoOutput(
                handle, voicePcm, musicPcm, outStereoPcm, numSamples,
                voiceBoost, musicVolume, duckTarget, routeMode, hasVoiceActivity
            )
        } catch (_: Throwable) {
        }
    }

    fun release() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            try {
                nativeDestroy(h)
            } catch (_: Throwable) {
            }
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeUpdateConfig(
        handle: Long,
        micGain: Float,
        windCutHz: Float,
        aiStrength: Float,
        clarityEq: Float,
        voxMarginDb: Float,
        hornShieldMode: Int,
        voxEnabled: Boolean,
        rawBypass: Boolean
    )
    private external fun nativeProcessFrame(
        handle: Long,
        pcmInOut: ShortArray,
        numSamples: Int,
        telemetryOut: IntArray
    ): Boolean
    private external fun nativeMixOutput(
        handle: Long,
        voicePcm: ShortArray?,
        musicPcm: ShortArray?,
        outPcm: ShortArray,
        numSamples: Int,
        voiceBoost: Float,
        musicVolume: Float,
        duckTarget: Float
    )
    private external fun nativeMixStereoOutput(
        handle: Long,
        voicePcm: ShortArray?,
        musicPcm: ShortArray?,
        outStereoPcm: ShortArray,
        numSamples: Int,
        voiceBoost: Float,
        musicVolume: Float,
        duckTarget: Float,
        routeMode: Int,
        hasVoiceActivity: Boolean
    )
    private external fun nativeIsRnnoiseEnabled(): Boolean
}
