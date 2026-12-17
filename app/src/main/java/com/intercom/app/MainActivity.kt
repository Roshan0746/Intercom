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
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

        if (micGranted) {
            pendingAction?.invoke()
            pendingAction = null
        } else {
            Toast.makeText(this, "Mic permission zaroori hai Intercom ke liye", Toast.LENGTH_LONG).show()
        }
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
                    val hornShield = intent.getBooleanExtra("hornShield", false)
                    val isTest = intent.getBooleanExtra("isSelfTest", false)

                    binding.voiceVisualizer.updateAudioState(
                        micLevel = level,
                        txActive = isTx,
                        rxActive = isRx,
                        selfTestActive = isTest
                    )

                    if (isTest) {
                        binding.tvTxRxState.text = if (dspConfig.rawBypass) {
                            "TEST: RAW MIC"
                        } else {
                            "TEST: AI 0.5s"
                        }
                    } else {
                        val txStr = if (isTx) "TX: LIVE" else "TX: GATE"
                        val rxStr = if (isRx) "RX: TALK" else "RX: IDLE"
                        binding.tvTxRxState.text = "$txStr | $rxStr"
                    }

                    binding.tvVoiceConfidence.text = String.format(Locale.US, "VOICE: %2d%%", voiceProb)
                    if (hornShield) {
                        binding.tvShieldBadge.text = "HORN CUT!"
                        binding.tvShieldBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.neon_red))
                    } else {
                        val shieldLabel = when (dspConfig.hornShieldMode) {
                            2 -> "SHIELD: MAX"
                            1 -> "SHIELD: MED"
                            else -> "SHIELD: OFF"
                        }
                        binding.tvShieldBadge.text = shieldLabel
                        binding.tvShieldBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.neon_amber))
                    }
                }
                IntercomService.BROADCAST_APP_KILLED -> {
                    finishAffinity()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        dspConfig = if (IntercomService.isRunning) {
            IntercomService.currentDspConfig
        } else {
            DspConfig.load(this)
        }
        IntercomService.currentDspConfig = dspConfig

        detectAiEngineBadge()
        setupTabs()
        setupCockpitClicks()
        setupAudioLabControls()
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
        ContextCompat.registerReceiver(
            this,
            serviceReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        binding.tvLocalIp.text = "IP: ${NetworkUtils.getLocalIpAddress()}"
        updateBatteryStatus()
        refreshUiFromService()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(serviceReceiver)
        } catch (_: Throwable) {
        }
    }

    private fun detectAiEngineBadge() {
        val probe = NativeDspEngine()
        val hasRnnoise = probe.isRnnoiseActive()
        probe.release()
        binding.tvAiEngineBadge.text = if (hasRnnoise) "AI: RNNOISE" else "AI: WIENER C++"
    }

    private fun setupTabs() {
        binding.btnTabCockpit.setOnClickListener {
            binding.layoutCockpit.visibility = View.VISIBLE
            binding.layoutAudioLab.visibility = View.GONE
            binding.btnTabCockpit.setBackgroundResource(R.drawable.bg_tab_active)
            binding.btnTabCockpit.setTextColor(ContextCompat.getColor(this, R.color.neon_cyan))
            binding.btnTabAudioLab.setBackgroundColor(Color.TRANSPARENT)
            binding.btnTabAudioLab.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        binding.btnTabAudioLab.setOnClickListener {
            binding.layoutCockpit.visibility = View.GONE
            binding.layoutAudioLab.visibility = View.VISIBLE
            binding.btnTabAudioLab.setBackgroundResource(R.drawable.bg_tab_active)
            binding.btnTabAudioLab.setTextColor(ContextCompat.getColor(this, R.color.neon_cyan))
            binding.btnTabCockpit.setBackgroundColor(Color.TRANSPARENT)
            binding.btnTabCockpit.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun setupCockpitClicks() {
        binding.btnStartHost.setOnClickListener {
            ensureMicAndRun { launchIntercomService(isHost = true) }
        }

        binding.btnJoinPeer.setOnClickListener {
            ensureMicAndRun { launchIntercomService(isHost = false) }
        }

        val toggleSelfTest = View.OnClickListener {
            if (IntercomService.isSelfTestActive) {
                sendServiceAction(IntercomService.ACTION_STOP_SELF_TEST)
                binding.voiceVisualizer.resetIdle()
            } else {
                ensureMicAndRun {
                    try {
                        val intent = Intent(this, IntercomService::class.java).apply {
                            action = IntercomService.ACTION_START_SELF_TEST
                        }
                        ContextCompat.startForegroundService(this, intent)
                    } catch (t: Throwable) {
                        Toast.makeText(this, "Could not start mic test: ${t.localizedMessage}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        binding.btnQuickSelfTest.setOnClickListener(toggleSelfTest)
        binding.btnLabSelfTest.setOnClickListener(toggleSelfTest)

        binding.btnPresetCity.setOnClickListener { applyPreset(DspConfig.PRESET_CITY) }
        binding.btnPresetVisor.setOnClickListener { applyPreset(DspConfig.PRESET_OPEN_VISOR) }
        binding.btnPresetTraffic.setOnClickListener { applyPreset(DspConfig.PRESET_TRAFFIC) }

        binding.btnMuteToggle.setOnClickListener {
            if (!IntercomService.isRunning) {
                Toast.makeText(this, "Pehle Rider, Pillion ya Mic Test start karo", Toast.LENGTH_SHORT).show()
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
                Toast.makeText(this, "Earbuds SCO re-syncing...", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Start Intercom or Mic Test first", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnKillApp.setOnClickListener {
            try {
                val intent = Intent(this, IntercomService::class.java).apply {
                    action = IntercomService.ACTION_KILL_APP
                }
                startService(intent)
            } catch (_: Throwable) {
            }
            finishAffinity()
        }
    }

    private fun setupAudioLabControls() {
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
                    R.id.sbAiStrength -> dspConfig.copy(
                        presetId = DspConfig.PRESET_CUSTOM,
                        aiStrength = progress / 100f
                    )
                    R.id.sbMicGain -> dspConfig.copy(
                        presetId = DspConfig.PRESET_CUSTOM,
                        micGain = 0.5f + (progress * 0.1f)
                    )
                    R.id.sbClarityEq -> dspConfig.copy(
                        presetId = DspConfig.PRESET_CUSTOM,
                        clarityEq = progress / 100f
                    )
                    R.id.sbWindCut -> dspConfig.copy(
                        presetId = DspConfig.PRESET_CUSTOM,
                        windCutHz = (180 + progress).toFloat()
                    )
                    R.id.sbVoxMargin -> dspConfig.copy(
                        presetId = DspConfig.PRESET_CUSTOM,
                        voxMarginDb = (4 + progress).toFloat()
                    )
                    R.id.sbSpeakerBoost -> dspConfig.copy(
                        speakerBoost = 1.0f + (progress * 0.1f)
                    )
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
        val next = DspConfig.forPreset(
            preset = presetId,
            currentSpeakerBoost = dspConfig.speakerBoost,
            voxOn = dspConfig.voxEnabled
        )
        commitDspChange(next)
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

        stylePresetCard(binding.btnPresetCity, binding.tvPresetCityTitle, cfg.presetId == DspConfig.PRESET_CITY)
        stylePresetCard(binding.btnPresetVisor, binding.tvPresetVisorTitle, cfg.presetId == DspConfig.PRESET_OPEN_VISOR)
        stylePresetCard(binding.btnPresetTraffic, binding.tvPresetTrafficTitle, cfg.presetId == DspConfig.PRESET_TRAFFIC)

        styleChip(binding.btnShieldOff, cfg.hornShieldMode == 0)
        styleChip(binding.btnShieldMed, cfg.hornShieldMode == 1)
        styleChip(binding.btnShieldMax, cfg.hornShieldMode == 2)

        if (cfg.voxEnabled) {
            binding.btnVoxMode.text = "VOX: AUTO"
            binding.btnVoxMode.setTextColor(ContextCompat.getColor(this, R.color.neon_cyan))
        } else {
            binding.btnVoxMode.text = "MIC: OPEN"
            binding.btnVoxMode.setTextColor(ContextCompat.getColor(this, R.color.neon_amber))
        }

        if (cfg.rawBypass) {
            binding.btnRawBypass.text = "RAW MIC (OFF)"
            binding.btnRawBypass.setBackgroundResource(R.drawable.bg_preset_idle)
            binding.btnRawBypass.setTextColor(ContextCompat.getColor(this, R.color.neon_amber))
        } else {
            binding.btnRawBypass.text = "AI FILTER: ON"
            binding.btnRawBypass.setBackgroundResource(R.drawable.bg_preset_active)
            binding.btnRawBypass.setTextColor(ContextCompat.getColor(this, R.color.neon_green))
        }

        suppressSliderCallbacks = false
    }

    private fun stylePresetCard(container: View, titleView: TextView, active: Boolean) {
        if (active) {
            container.setBackgroundResource(R.drawable.bg_preset_active)
            titleView.setTextColor(ContextCompat.getColor(this, R.color.neon_cyan))
        } else {
            container.setBackgroundResource(R.drawable.bg_preset_idle)
            titleView.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun styleChip(view: TextView, active: Boolean) {
        if (active) {
            view.setBackgroundResource(R.drawable.bg_preset_active)
            view.setTextColor(ContextCompat.getColor(this, R.color.neon_cyan))
        } else {
            view.setBackgroundResource(R.drawable.bg_preset_idle)
            view.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun refreshUiFromService() {
        val status = IntercomService.currentStatus
        binding.tvStatusBadge.text = status
        val badgeColor = when (status) {
            "CONNECTED" -> ContextCompat.getColor(this, R.color.neon_green)
            "MIC TEST" -> ContextCompat.getColor(this, R.color.neon_purple)
            "HOSTING", "SEARCHING" -> ContextCompat.getColor(this, R.color.neon_cyan)
            "ERROR" -> ContextCompat.getColor(this, R.color.neon_red)
            else -> ContextCompat.getColor(this, R.color.text_secondary)
        }
        binding.tvStatusBadge.setTextColor(badgeColor)
        binding.tvPeerInfo.text = IntercomService.currentPeerInfo
        binding.tvBluetoothStatus.text = "Earbuds: ${IntercomService.currentBtStatus}"

        if (IntercomService.isMutedState) {
            binding.btnMuteToggle.text = "MIC: MUTED"
            binding.btnMuteToggle.setTextColor(ContextCompat.getColor(this, R.color.neon_red))
        } else {
            binding.btnMuteToggle.text = "MIC: LIVE"
            binding.btnMuteToggle.setTextColor(ContextCompat.getColor(this, R.color.neon_green))
        }

        if (IntercomService.isSelfTestActive) {
            binding.btnQuickSelfTest.text = "STOP VOICE TEST  •  LIVE"
            binding.btnQuickSelfTest.setBackgroundResource(R.drawable.bg_btn_test_active)
            binding.btnLabSelfTest.text = "STOP MIC TEST"
            binding.btnLabSelfTest.setBackgroundResource(R.drawable.bg_btn_test_active)
        } else {
            binding.btnQuickSelfTest.text = "TEST MY VOICE  •  HELMET CHECK"
            binding.btnQuickSelfTest.setBackgroundResource(R.drawable.bg_btn_test_idle)
            binding.btnLabSelfTest.text = "START MIC TEST"
            binding.btnLabSelfTest.setBackgroundResource(R.drawable.bg_btn_test_idle)
            if (!IntercomService.isRunning) {
                binding.voiceVisualizer.resetIdle()
            }
        }
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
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
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMic) {
            pendingAction = action
            permissionLauncher.launch(requiredPermissions())
            return
        }
        action()
    }

    private fun launchIntercomService(isHost: Boolean) {
        binding.tvLocalIp.text = "IP: ${NetworkUtils.getLocalIpAddress()}"
        val manualIp = binding.etPeerIp.text?.toString()?.trim().orEmpty()
        try {
            val intent = Intent(this, IntercomService::class.java).apply {
                action = IntercomService.ACTION_START
                putExtra(IntercomService.EXTRA_IS_HOST, isHost)
                putExtra(IntercomService.EXTRA_PEER_IP, manualIp)
            }
            ContextCompat.startForegroundService(this, intent)
        } catch (t: Throwable) {
            Toast.makeText(this, "Start failed: ${t.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendServiceAction(actionName: String) {
        try {
            val intent = Intent(this, IntercomService::class.java).apply {
                action = actionName
            }
            startService(intent)
        } catch (_: Throwable) {
        }
    }

    private fun updateBatteryStatus() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        if (ignoring) {
            binding.tvBatteryStatus.text = "Anti-Kill Armor: UNRESTRICTED (Locked for Ride)"
            binding.tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.neon_green))
        } else {
            binding.tvBatteryStatus.text = "Anti-Kill Armor: RESTRICTED (Tap Allow Anti-Kill)"
            binding.tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.neon_amber))
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                Toast.makeText(this, "Already Unrestricted!", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
            }
        }
    }
}
