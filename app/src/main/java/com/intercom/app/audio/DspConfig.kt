package com.intercom.app.audio

import android.content.Context

data class DspConfig(
    val presetId: Int = PRESET_OPEN_VISOR,
    val aiStrength: Float = 0.90f,      // 0..1
    val micGain: Float = 1.6f,          // 0.5..3.0
    val clarityEq: Float = 0.70f,       // 0..1
    val windCutHz: Float = 320f,        // 180..400
    val voxMarginDb: Float = 10f,       // 4..20
    val speakerBoost: Float = 1.5f,     // 1.0..2.5
    val hornShieldMode: Int = 1,        // 0=OFF, 1=MED, 2=MAX
    val voxEnabled: Boolean = true,
    val rawBypass: Boolean = false
) {
    companion object {
        const val PRESET_CITY = 0
        const val PRESET_OPEN_VISOR = 1
        const val PRESET_TRAFFIC = 2
        const val PRESET_CUSTOM = 3

        private const val PREFS = "intercom_dsp_prefs"

        fun forPreset(preset: Int, currentSpeakerBoost: Float = 1.5f, voxOn: Boolean = true): DspConfig {
            return when (preset) {
                PRESET_CITY -> DspConfig(
                    presetId = PRESET_CITY,
                    aiStrength = 0.75f,
                    micGain = 1.4f,
                    clarityEq = 0.55f,
                    windCutHz = 240f,
                    voxMarginDb = 8f,
                    speakerBoost = currentSpeakerBoost,
                    hornShieldMode = 1,
                    voxEnabled = voxOn,
                    rawBypass = false
                )
                PRESET_TRAFFIC -> DspConfig(
                    presetId = PRESET_TRAFFIC,
                    aiStrength = 1.0f,
                    micGain = 1.7f,
                    clarityEq = 0.80f,
                    windCutHz = 300f,
                    voxMarginDb = 12f,
                    speakerBoost = currentSpeakerBoost,
                    hornShieldMode = 2,
                    voxEnabled = voxOn,
                    rawBypass = false
                )
                else -> DspConfig(
                    presetId = PRESET_OPEN_VISOR,
                    aiStrength = 0.92f,
                    micGain = 1.6f,
                    clarityEq = 0.72f,
                    windCutHz = 340f,
                    voxMarginDb = 10f,
                    speakerBoost = currentSpeakerBoost,
                    hornShieldMode = 2,
                    voxEnabled = voxOn,
                    rawBypass = false
                )
            }
        }

        fun load(context: Context): DspConfig {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return DspConfig(
                presetId = p.getInt("presetId", PRESET_OPEN_VISOR),
                aiStrength = p.getFloat("aiStrength", 0.92f),
                micGain = p.getFloat("micGain", 1.6f),
                clarityEq = p.getFloat("clarityEq", 0.72f),
                windCutHz = p.getFloat("windCutHz", 340f),
                voxMarginDb = p.getFloat("voxMarginDb", 10f),
                speakerBoost = p.getFloat("speakerBoost", 1.5f),
                hornShieldMode = p.getInt("hornShieldMode", 2),
                voxEnabled = p.getBoolean("voxEnabled", true),
                rawBypass = false
            )
        }

        fun save(context: Context, cfg: DspConfig) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("presetId", cfg.presetId)
                .putFloat("aiStrength", cfg.aiStrength)
                .putFloat("micGain", cfg.micGain)
                .putFloat("clarityEq", cfg.clarityEq)
                .putFloat("windCutHz", cfg.windCutHz)
                .putFloat("voxMarginDb", cfg.voxMarginDb)
                .putFloat("speakerBoost", cfg.speakerBoost)
                .putInt("hornShieldMode", cfg.hornShieldMode)
                .putBoolean("voxEnabled", cfg.voxEnabled)
                .apply()
        }
    }
}
