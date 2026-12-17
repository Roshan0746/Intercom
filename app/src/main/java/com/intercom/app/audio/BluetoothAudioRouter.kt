package com.intercom.app.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat

class BluetoothAudioRouter(
    private val context: Context,
    private val onStatusChanged: (String) -> Unit
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var isRegistered = false
    private var active = false

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (!active) return
            when (intent?.action) {
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    val state = intent.getIntExtra(
                        AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                    )
                    when (state) {
                        AudioManager.SCO_AUDIO_STATE_CONNECTED ->
                            onStatusChanged("Bluetooth Earbuds ACTIVE (SCO)")
                        AudioManager.SCO_AUDIO_STATE_CONNECTING ->
                            onStatusChanged("Connecting Earbuds SCO...")
                        else ->
                            onStatusChanged("Phone / Wired Audio (Tap Sync Buds)")
                    }
                }
            }
        }
    }

    fun startRouting() {
        active = true
        try {
            if (!isRegistered) {
                val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                ContextCompat.registerReceiver(
                    context,
                    scoReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                isRegistered = true
            }
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            routeToBestDevice()
        } catch (e: Exception) {
            onStatusChanged("Audio route warning: ${e.localizedMessage}")
        }
    }

    fun routeToBestDevice() {
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = audioManager.availableCommunicationDevices
                val btDevice = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btDevice != null) {
                    val ok = audioManager.setCommunicationDevice(btDevice)
                    if (ok) {
                        val name = btDevice.productName?.toString()?.takeIf { it.isNotBlank() }
                            ?: "Bluetooth Earbuds"
                        onStatusChanged("Routed to $name")
                        return
                    }
                }
                val wired = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (wired != null) {
                    audioManager.setCommunicationDevice(wired)
                    onStatusChanged("Routed to Wired Headset")
                    return
                }
                onStatusChanged("Earbuds not detected (Phone Mic/Earpiece)")
            } else {
                @Suppress("DEPRECATION")
                if (audioManager.isBluetoothScoAvailableOffCall) {
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                    onStatusChanged("Bluetooth SCO Requested")
                } else {
                    onStatusChanged("Using Phone / Wired Audio")
                }
            }
        } catch (_: Exception) {
            onStatusChanged("Bluetooth routing fallback")
        }
    }

    fun stopRouting() {
        active = false
        try {
            if (isRegistered) {
                context.unregisterReceiver(scoReceiver)
                isRegistered = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
    }
}
