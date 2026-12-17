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
            handle = nativeCreate()
        }
    }

    fun isRnnoiseActive(): Boolean {
        return loaded && nativeIsRnnoiseEnabled()
    }

    fun updateConfig(cfg: DspConfig) {
        if (handle == 0L) return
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
    }

    /**
     * Processes 16kHz PCM frame in-place.
     * telemetryOut[5] = [micLevel(0..100), voiceProb(0..100), noiseFloor(0..100), gateOpen(0/1), hornDuck(0/1)]
     */
    fun processFrame(pcmInOut: ShortArray, numSamples: Int, telemetryOut: IntArray): Boolean {
        if (handle == 0L) return true
        return nativeProcessFrame(handle, pcmInOut, numSamples, telemetryOut)
    }

    fun release() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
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
    private external fun nativeIsRnnoiseEnabled(): Boolean
}
