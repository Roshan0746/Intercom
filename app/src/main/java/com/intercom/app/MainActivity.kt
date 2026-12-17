package com.intercom.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.intercom.app.audio.DspConfig
import com.intercom.app.audio.NativeDspEngine
import com.intercom.app.databinding.ActivityMainBinding
import com.intercom.app.service.IntercomService
import com.intercom.app.util.NetworkUtils
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var dspConfig: DspConfig
    private var suppressSliderCallbacks = false
    private var pendingAction: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        if (micGranted) {
            pendingAction?.invoke()
            pendingAction = null
        } else {
            Toast.makeText(this, "Please allow Microphone access to use Intercom", Toast.LENGTH_LONG).show()
        }
    }

    private val songPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@registerForActivityResult
        uris.forEach { uri ->
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {
            }
        }
        IntercomService.pendingPlaylistUris = uris
        if (IntercomService.isRunning) {
            sendServiceAction(IntercomService.ACTION_UPDATE_DSP)
        }
        Toast.makeText(this, "${uris.size} songs added to playlist!", Toast.LENGTH_SHORT).show()
        binding.tvNowPlaying.text = "${uris.size} songs ready — tap PLAY"
    }

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                IntercomService.BROADCAST_STATE -> refreshUiFromService()
                IntercomService.BROADCAST_TELEMETRY -> {
                    val level = intent.getIntExtra("micLevel", 0)
                    val voiceProb = intent.getIntExtra("voiceProb", 0)
                    val isTx = intent.getBooleanExtra("isTx", false)
                    val isRx = intent.getBooleanExtra("isRx", false)
                    val isTest = intent.getBooleanExtra("isSelfTest", false)

                    binding.voiceVisualizer.updateAudioState(
                        micLevel = level,
                        txActive = isTx,
                        rxActive = isRx,
                        selfTestActive = isTest,
                        cmdAwake = IntercomService.voiceCmdAwake
                    )

                    if (IntercomService.voiceCmdAwake) {
                        binding.tvTxRxState.text = "LISTENING FOR COMMAND..."
                    } else if (isTest) {
                        binding.tvTxRxState.text = if (dspConfig.rawBypass) "TEST: FILTER OFF" else "TEST: FILTER ON"
                    } else {
                        val txStr = if (isTx) "YOU: TALK" else "YOU: QUIET"
                        val rxStr = if (isRx) "FRIEND: TALK" else "FRIEND: QUIET"
                        binding.tvTxRxState.text = "$txStr | $rxStr"
                    }
                    binding.tvVoiceConfidence.text = String.format(Locale.US, "VOICE: %2d%%", voiceProb)
                }
                IntercomService.BROADCAST_APP_KILLED -> finishAffinity()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        dspConfig = if (IntercomService.isRunning) IntercomService.currentDspConfig else DspConfig.load(this)
        IntercomService.currentDspConfig = dspConfig

        detectAiEngineBadge()
        setupTabs()
        setupTalkClicks()
        setupMusicClicks()
        setupSettingsControls()
        applyConfigToUi(dspConfig)
        requestInitialPermissions()
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter().apply {
            addAction(IntercomService.BROADCAST_STATE)
            addAction(IntercomService.BROADCAST_TELEMETRY)
            addAction(IntercomService.BROADCAST_APP_KILLED)
        }
        ContextCompat.registerReceiver(this, serviceReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        binding.tvLocalIp.text = "My Address: ${NetworkUtils.getLocalIpAddress()}"
        updateBatteryStatus()
        refreshUiFromService()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(serviceReceiver) } catch (_: Throwable) {}
    }

    private fun detectAiEngineBadge() {
        val probe = NativeDspEngine()
        val hasRnnoise = probe.isRnnoiseActive()
        probe.release()
        binding.tvAiEngineBadge.text = if (hasRnnoise) "AI PRO v3" else "PRO v3"
    }

    private fun setupTabs() {
        fun selectTab(index: Int) {
            binding.layoutTalk.visibility = if (index == 0) View.VISIBLE else View.GONE
            binding.layoutMusic.visibility = if (index == 1) View.VISIBLE else View.GONE
            binding.layoutSettings.visibility = if (index == 2) View.VISIBLE else View.GONE

            val tabs = listOf(binding.btnTabTalk, binding.btnTabMusic, binding.btnTabSettings)
            tabs.forEachIndexed { i, tv ->
                if (i == index) {
                    tv.setBackgroundResource(R.drawable.bg_tab_active)
                    tv.setTextColor(ContextCompat.getColor(this, R.color.neon_cyan))
                } else {
                    tv.setBackgroundColor(Color.TRANSPARENT)
                    tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                }
            }
        }
        binding.btnTabTalk.setOnClickListener { selectTab(0) }
        binding.btnTabMusic.setOnClickListener { selectTab(1) }
        binding.btnTabSettings.setOnClickListener { selectTab(2) }
    }

    private fun setupTalkClicks() {
        binding.btnStartHost.setOnClickListener {
            ensureMicAndRun { launchIntercomService(isHost = true) }
        }
        binding.btnJoinPeer.setOnClickListener {
            ensureMicAndRun { launchIntercomService(isHost = false) }
        }
        binding.btnPresetCity.setOnClickListener { applyPreset(DspConfig.PRESET_CITY) }
        binding.btnPresetVisor.setOnClickListener { applyPreset(DspConfig.PRESET_OPEN_VISOR) }
        binding.btnPresetTraffic.setOnClickListener { applyPreset(DspConfig.PRESET_TRAFFIC) }

        binding.btnMuteToggle.setOnClickListener {
            if (!IntercomService.isRunning) {
                Toast.makeText(this, "First tap Rider or Pillion to start", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            sendServiceAction(IntercomService.ACTION_TOGGLE_MUTE)
        }

        binding.btnVoxMode.setOnClickListener {
            commitDspChange(dspConfig.copy(voxEnabled = !dspConfig.voxEnabled))
        }

        binding.btnBatteryWhitelist.setOnClickListener { requestBatteryExemption() }

        binding.btnReconnectBt.setOnClickListener {
            if (IntercomService.isRunning) {
                sendServiceAction(IntercomService.ACTION_SYNC_BT)
                Toast.makeText(this, "Looking for earbuds...", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Start Rider or Pillion first", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnKillApp.setOnClickListener {
            try {
                startService(Intent(this, IntercomService::class.java).apply { action = IntercomService.ACTION_KILL_APP })
            } catch (_: Throwable) {
            }
            finishAffinity()
        }
    }

    private fun setupMusicClicks() {
        binding.btnPickSongs.setOnClickListener {
            try {
                songPickerLauncher.launch(arrayOf("audio/*"))
            } catch (_: Throwable) {
                Toast.makeText(this, "Could not open file picker", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnMusicPlayPause.setOnClickListener {
            if (!IntercomService.isRunning) {
                Toast.makeText(this, "Tap Rider or Pillion on Talk tab first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            sendServiceAction(IntercomService.ACTION_MUSIC_PLAY_PAUSE)
        }

        binding.btnMusicNext.setOnClickListener {
            if (IntercomService.isRunning) sendServiceAction(IntercomService.ACTION_MUSIC_NEXT)
        }

        binding.btnMusicPrev.setOnClickListener {
            if (IntercomService.isRunning) sendServiceAction(IntercomService.ACTION_MUSIC_PREV)
        }

        binding.btnToggleAutoDuck.setOnClickListener {
            commitDspChange(dspConfig.copy(autoDuckEnabled = !dspConfig.autoDuckEnabled))
        }

        binding.btnReadNext5.setOnClickListener {
            if (IntercomService.isRunning) {
                sendServiceAction(IntercomService.ACTION_SPEAK_NEXT_5)
            } else {
                Toast.makeText(this, "Start Intercom first to hear voice readout", Toast.LENGTH_SHORT).show()
            }
        }

        binding.sbMusicVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (suppressSliderCallbacks || !fromUser) return
                commitDspChange(dspConfig.copy(musicVolume = (progress / 100f).coerceIn(0f, 1f), musicMuted = false))
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun setupSettingsControls() {
        binding.btnToggleVoiceCmd.setOnClickListener {
            commitDspChange(dspConfig.copy(voiceCommandsEnabled = !dspConfig.voiceCommandsEnabled))
        }
        binding.btnToggleAutoSpeed.setOnClickListener {
            commitDspChange(dspConfig.copy(autoSpeedEnabled = !dspConfig.autoSpeedEnabled))
        }
        binding.btnToggleVoiceAlerts.setOnClickListener {
            commitDspChange(dspConfig.copy(voiceAlertsEnabled = !dspConfig.voiceAlertsEnabled))
        }

        binding.btnLabSelfTest.setOnClickListener {
            if (IntercomService.isSelfTestActive) {
                sendServiceAction(IntercomService.ACTION_STOP_SELF_TEST)
                binding.voiceVisualizer.resetIdle()
            } else {
                ensureMicAndRun {
                    try {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, IntercomService::class.java).apply { action = IntercomService.ACTION_START_SELF_TEST }
                        )
                    } catch (t: Throwable) {
                        Toast.makeText(this, "Could not start test: ${t.localizedMessage}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        binding.btnRawBypass.setOnClickListener {
            commitDspChange(dspConfig.copy(rawBypass = !dspConfig.rawBypass))
        }

        binding.btnShieldOff.setOnClickListener {
            commitDspChange(dspConfig.copy(presetId = DspConfig.PRESET_CUSTOM, hornShieldMode = 0))
        }
        binding.btnShieldMed.setOnClickListener {
            commitDspChange(dspConfig.copy(presetId = DspConfig.PRESET_CUSTOM, hornShieldMode = 1))
        }
        binding.btnShieldMax.setOnClickListener {
            commitDspChange(dspConfig.copy(presetId = DspConfig.PRESET_CUSTOM, hornShieldMode = 2))
        }

        val sliderListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (suppressSliderCallbacks || !fromUser) return
                val updated = when (sb?.id) {
                    R.id.sbAiStrength -> dspConfig.copy(presetId = DspConfig.PRESET_CUSTOM, aiStrength = progress / 100f)
                    R.id.sbMicGain -> dspConfig.copy(presetId = DspConfig.PRESET_CUSTOM, micGain = 0.5f + (progress * 0.1f))
                    R.id.sbClarityEq -> dspConfig.copy(presetId = DspConfig.PRESET_CUSTOM, clarityEq = progress / 100f)
                    R.id.sbWindCut -> dspConfig.copy(presetId = DspConfig.PRESET_CUSTOM, windCutHz = (180 + progress).toFloat())
                    R.id.sbVoxMargin -> dspConfig.copy(presetId = DspConfig.PRESET_CUSTOM, voxMarginDb = (4 + progress).toFloat())
                    R.id.sbSpeakerBoost -> dspConfig.copy(speakerBoost = 1.0f + (progress * 0.1f))
                    else -> dspConfig
                }
                commitDspChange(updated)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }

        binding.sbAiStrength.setOnSeekBarChangeListener(sliderListener)
        binding.sbMicGain.setOnSeekBarChangeListener(sliderListener)
        binding.sbClarityEq.setOnSeekBarChangeListener(sliderListener)
        binding.sbWindCut.setOnSeekBarChangeListener(sliderListener)
        binding.sbVoxMargin.setOnSeekBarChangeListener(sliderListener)
        binding.sbSpeakerBoost.setOnSeekBarChangeListener(sliderListener)
    }

    private fun applyPreset(presetId: Int) {
        commitDspChange(DspConfig.forPreset(presetId, dspConfig))
    }

    private fun commitDspChange(updated: DspConfig) {
        dspConfig = updated
        IntercomService.currentDspConfig = updated
        DspConfig.save(this, updated)
        applyConfigToUi(updated)
        if (IntercomService.isRunning) {
            sendServiceAction(IntercomService.ACTION_UPDATE_DSP)
        }
    }

    private fun applyConfigToUi(cfg: DspConfig) {
        suppressSliderCallbacks = true

        val aiPct = (cfg.aiStrength * 100f).roundToInt().coerceIn(0, 100)
        binding.sbAiStrength.progress = aiPct
        binding.tvAiStrengthVal.text = "$aiPct%"

        val gainProg = ((cfg.micGain - 0.5f) * 10f).roundToInt().coerceIn(0, 25)
        binding.sbMicGain.progress = gainProg
        binding.tvMicGainVal.text = String.format(Locale.US, "%.1fx", cfg.micGain)

        val clarityPct = (cfg.clarityEq * 100f).roundToInt().coerceIn(0, 100)
        binding.sbClarityEq.progress = clarityPct
        binding.tvClarityVal.text = "$clarityPct%"

        val windHz = cfg.windCutHz.roundToInt().coerceIn(180, 400)
        binding.sbWindCut.progress = windHz - 180
        binding.tvWindCutVal.text = "$windHz Hz"

        val voxDb = cfg.voxMarginDb.roundToInt().coerceIn(4, 20)
        binding.sbVoxMargin.progress = voxDb - 4
        binding.tvVoxMarginVal.text = "+$voxDb dB"

        val boostProg = ((cfg.speakerBoost - 1.0f) * 10f).roundToInt().coerceIn(0, 15)
        binding.sbSpeakerBoost.progress = boostProg
        binding.tvBoostVal.text = String.format(Locale.US, "%.1fx", cfg.speakerBoost)

        val musicPct = (cfg.musicVolume * 100f).roundToInt().coerceIn(0, 100)
        binding.sbMusicVolume.progress = musicPct
        binding.tvMusicVolVal.text = if (cfg.musicMuted) "MUTED" else "$musicPct%"

        stylePresetCard(binding.btnPresetCity, binding.tvPresetCityTitle, cfg.presetId == DspConfig.PRESET_CITY)
        stylePresetCard(binding.btnPresetVisor, binding.tvPresetVisorTitle, cfg.presetId == DspConfig.PRESET_OPEN_VISOR)
        stylePresetCard(binding.btnPresetTraffic, binding.tvPresetTrafficTitle, cfg.presetId == DspConfig.PRESET_TRAFFIC)

        styleChip(binding.btnShieldOff, cfg.hornShieldMode == 0)
        styleChip(binding.btnShieldMed, cfg.hornShieldMode == 1)
        styleChip(binding.btnShieldMax, cfg.hornShieldMode == 2)

        binding.btnVoxMode.text = if (cfg.voxEnabled) "AUTO TALK: ON" else "ALWAYS ON"
        binding.btnVoxMode.setTextColor(ContextCompat.getColor(this, if (cfg.voxEnabled) R.color.neon_cyan else R.color.neon_amber))

        binding.btnRawBypass.text = if (cfg.rawBypass) "FILTER: OFF" else "FILTER: ON"
        styleChip(binding.btnRawBypass, !cfg.rawBypass)

        binding.btnToggleAutoDuck.text = if (cfg.autoDuckEnabled) "AUTO-LOWER: ON" else "AUTO-LOWER: OFF"
        styleChip(binding.btnToggleAutoDuck, cfg.autoDuckEnabled)
        binding.tvMusicDuckBadge.text = if (cfg.autoDuckEnabled) "AUTO-DUCK: ON" else "AUTO-DUCK: OFF"

        binding.btnToggleVoiceCmd.text = if (cfg.voiceCommandsEnabled) {
            "VOICE COMMANDS ('HEY INTERCOM'): ON"
        } else {
            "VOICE COMMANDS ('HEY INTERCOM'): OFF"
        }
        styleChip(binding.btnToggleVoiceCmd, cfg.voiceCommandsEnabled)

        binding.btnToggleAutoSpeed.text = if (cfg.autoSpeedEnabled) "GPS AUTO-SPEED: ON" else "GPS AUTO-SPEED: OFF"
        styleChip(binding.btnToggleAutoSpeed, cfg.autoSpeedEnabled)

        binding.btnToggleVoiceAlerts.text = if (cfg.voiceAlertsEnabled) "VOICE ALERTS: ON" else "VOICE ALERTS: OFF"
        styleChip(binding.btnToggleVoiceAlerts, cfg.voiceAlertsEnabled)

        suppressSliderCallbacks = false
    }

    private fun stylePresetCard(container: View, titleView: TextView, active: Boolean) {
        container.setBackgroundResource(if (active) R.drawable.bg_preset_active else R.drawable.bg_preset_idle)
        titleView.setTextColor(ContextCompat.getColor(this, if (active) R.color.neon_cyan else R.color.text_secondary))
    }

    private fun styleChip(view: TextView, active: Boolean) {
        view.setBackgroundResource(if (active) R.drawable.bg_preset_active else R.drawable.bg_preset_idle)
        view.setTextColor(ContextCompat.getColor(this, if (active) R.color.neon_cyan else R.color.text_secondary))
    }

    private fun refreshUiFromService() {
        dspConfig = IntercomService.currentDspConfig
        applyConfigToUi(dspConfig)

        val status = IntercomService.currentStatus
        binding.tvStatusBadge.text = status
        val badgeColor = when (status) {
            "CONNECTED" -> ContextCompat.getColor(this, R.color.neon_green)
            "TESTING" -> ContextCompat.getColor(this, R.color.neon_purple)
            "WAITING", "LOOKING" -> ContextCompat.getColor(this, R.color.neon_cyan)
            "ERROR" -> ContextCompat.getColor(this, R.color.neon_red)
            else -> ContextCompat.getColor(this, R.color.text_secondary)
        }
        binding.tvStatusBadge.setTextColor(badgeColor)
        binding.tvPeerInfo.text = IntercomService.currentPeerInfo
        binding.tvBluetoothStatus.text = "Earbuds: ${IntercomService.currentBtStatus}"

        // Telemetry strip
        binding.tvSpeedStat.text = "${IntercomService.currentSpeedKmh} km/h"
        binding.tvSpeedZoneLabel.text = IntercomService.currentSpeedZoneName
        binding.tvPeerBattery.text = if (IntercomService.peerBatteryPct >= 0) "${IntercomService.peerBatteryPct}%" else "--%"
        binding.tvPingStat.text = if (IntercomService.currentPingMs >= 0) "${IntercomService.currentPingMs} ms" else "-- ms"

        // Voice command badge
        binding.tvVoiceCmdBadge.text = IntercomService.voiceCmdStatus
        binding.tvVoiceCmdBadge.setTextColor(
            ContextCompat.getColor(
                this,
                if (IntercomService.voiceCmdAwake) R.color.neon_amber
                else if (IntercomService.voiceCmdStatus.contains("READY")) R.color.neon_green
                else R.color.text_muted
            )
        )

        // Music UI sync
        binding.tvNowPlaying.text = IntercomService.nowPlayingTitle
        binding.btnMusicPlayPause.text = if (IntercomService.isMusicPlaying) "PAUSE" else "PLAY"
        val nextList = IntercomService.upcomingSongs
        binding.tvUpcomingSongs.text = if (nextList.isEmpty()) {
            "Pick songs above to see your playlist queue.\nTip: Say 'Hey Intercom, next five songs' while riding to hear them in your earbuds!"
        } else {
            nextList.mapIndexed { idx, name -> "${idx + 1}. $name" }.joinToString("\n")
        }

        // Mute button
        binding.btnMuteToggle.text = if (IntercomService.isMutedState) "MIC: MUTED" else "MIC: ON"
        binding.btnMuteToggle.setTextColor(
            ContextCompat.getColor(this, if (IntercomService.isMutedState) R.color.neon_red else R.color.neon_green)
        )

        // Self test button
        if (IntercomService.isSelfTestActive) {
            binding.btnLabSelfTest.text = "STOP TEST"
            binding.btnLabSelfTest.setBackgroundResource(R.drawable.bg_btn_test_active)
        } else {
            binding.btnLabSelfTest.text = "TEST MY VOICE"
            binding.btnLabSelfTest.setBackgroundResource(R.drawable.bg_btn_test_idle)
            if (!IntercomService.isRunning) binding.voiceVisualizer.resetIdle()
        }
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun requestInitialPermissions() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun ensureMicAndRun(action: () -> Unit) {
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            pendingAction = action
            permissionLauncher.launch(requiredPermissions())
            return
        }
        action()
    }

    private fun launchIntercomService(isHost: Boolean) {
        binding.tvLocalIp.text = "My Address: ${NetworkUtils.getLocalIpAddress()}"
        val manualIp = binding.etPeerIp.text?.toString()?.trim().orEmpty()
        try {
            val intent = Intent(this, IntercomService::class.java).apply {
                action = IntercomService.ACTION_START
                putExtra(IntercomService.EXTRA_IS_HOST, isHost)
                putExtra(IntercomService.EXTRA_PEER_IP, manualIp)
            }
            ContextCompat.startForegroundService(this, intent)
        } catch (t: Throwable) {
            Toast.makeText(this, "Could not start: ${t.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendServiceAction(actionName: String) {
        try {
            startService(Intent(this, IntercomService::class.java).apply { action = actionName })
        } catch (_: Throwable) {
        }
    }

    private fun updateBatteryStatus() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        if (ignoring) {
            binding.tvBatteryStatus.text = "Background mode: Allowed (stays on in pocket)"
            binding.tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.neon_green))
        } else {
            binding.tvBatteryStatus.text = "Background mode: Blocked (tap KEEP RUNNING below)"
            binding.tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.neon_amber))
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                })
            } else {
                Toast.makeText(this, "Already set to keep running!", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Throwable) {}
        }
    }
}
