package com.intercom.app.audio

import android.content.Context

data class DspConfig(
    val presetId: Int = PRESET_OPEN_VISOR,
    val aiStrength: Float = 0.92f,
    val micGain: Float = 1.6f,
    val clarityEq: Float = 0.72f,
    val windCutHz: Float = 340f,
    val voxMarginDb: Float = 10f,
    val speakerBoost: Float = 1.5f,
    val hornShieldMode: Int = 2,
    val voxEnabled: Boolean = true,
    val rawBypass: Boolean = false,
    // v6.0 60/40 Talk-Music & Earbud Routing Settings
    val musicVolume: Float = 0.40f,
    val musicMuted: Boolean = false,
    val autoDuckEnabled: Boolean = true,
    val autoSpeedEnabled: Boolean = true,
    val voiceCommandsEnabled: Boolean = true,
    val wakeWordEnabled: Boolean = true,
    val wakeSensitivity: Int = SENSITIVITY_NORMAL,
    val voiceAlertsEnabled: Boolean = true,
    val earRouteMode: Int = ROUTE_BOTH_60_40
) {
    companion object {
        const val PRESET_CITY = 0
        const val PRESET_OPEN_VISOR = 1
        const val PRESET_TRAFFIC = 2
        const val PRESET_CUSTOM = 3

        const val SENSITIVITY_HIGHWAY = 0
        const val SENSITIVITY_NORMAL = 1
        const val SENSITIVITY_QUIET = 2

        const val ROUTE_BOTH_60_40 = 0
        const val ROUTE_SPLIT_LR = 1

        private const val PREFS = "intercom_dsp_prefs_v6"

        fun forPreset(preset: Int, base: DspConfig): DspConfig {
            return when (preset) {
                PRESET_CITY -> base.copy(
                    presetId = PRESET_CITY,
                    aiStrength = 0.75f,
                    micGain = 1.4f,
                    clarityEq = 0.55f,
                    windCutHz = 240f,
                    voxMarginDb = 8f,
                    hornShieldMode = 1,
                    rawBypass = false
                )
                PRESET_TRAFFIC -> base.copy(
                    presetId = PRESET_TRAFFIC,
                    aiStrength = 1.0f,
                    micGain = 1.7f,
                    clarityEq = 0.80f,
                    windCutHz = 300f,
                    voxMarginDb = 12f,
                    hornShieldMode = 2,
                    rawBypass = false
                )
                else -> base.copy(
                    presetId = PRESET_OPEN_VISOR,
                    aiStrength = 0.92f,
                    micGain = 1.6f,
                    clarityEq = 0.72f,
                    windCutHz = 340f,
                    voxMarginDb = 10f,
                    hornShieldMode = 2,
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
                rawBypass = false,
                musicVolume = p.getFloat("musicVolume", 0.40f),
                musicMuted = false,
                autoDuckEnabled = p.getBoolean("autoDuckEnabled", true),
                autoSpeedEnabled = p.getBoolean("autoSpeedEnabled", true),
                voiceCommandsEnabled = p.getBoolean("voiceCommandsEnabled", true),
                wakeWordEnabled = p.getBoolean("wakeWordEnabled", true),
                wakeSensitivity = p.getInt("wakeSensitivity", SENSITIVITY_NORMAL),
                voiceAlertsEnabled = p.getBoolean("voiceAlertsEnabled", true),
                earRouteMode = p.getInt("earRouteMode", ROUTE_BOTH_60_40)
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
                .putFloat("musicVolume", cfg.musicVolume)
                .putBoolean("autoDuckEnabled", cfg.autoDuckEnabled)
                .putBoolean("autoSpeedEnabled", cfg.autoSpeedEnabled)
                .putBoolean("voiceCommandsEnabled", cfg.voiceCommandsEnabled)
                .putBoolean("wakeWordEnabled", cfg.wakeWordEnabled)
                .putInt("wakeSensitivity", cfg.wakeSensitivity)
                .putBoolean("voiceAlertsEnabled", cfg.voiceAlertsEnabled)
                .putInt("earRouteMode", cfg.earRouteMode)
                .apply()
        }
    }
}
