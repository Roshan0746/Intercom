package com.intercom.app.audio

import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

class BluetoothAudioRouter(
    private val context: Context,
    private val onStatusChanged: (String) -> Unit
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isRegistered = false
    private var active = false

    private val btReceiver = object : BroadcastReceiver() {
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
                            onStatusChanged("Bluetooth earbuds connected")
                        AudioManager.SCO_AUDIO_STATE_CONNECTING ->
                            onStatusChanged("Connecting earbuds...")
                        else ->
                            onStatusChanged("Using phone mic (tap FIND EARBUDS)")
                    }
                }
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothProfile.EXTRA_STATE,
                        BluetoothProfile.STATE_DISCONNECTED
                    )
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        onStatusChanged("Earbuds reconnected — routing audio...")
                        // Auto-heal: re-lock audio route 1.2s after earbuds reconnect
                        mainHandler.postDelayed({
                            if (active) routeToBestDevice()
                        }, 1200L)
                    } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        onStatusChanged("Earbuds disconnected (waiting to reconnect)")
                    }
                }
            }
        }
    }

    fun startRouting() {
        active = true
        try {
            if (!isRegistered) {
                val filter = IntentFilter().apply {
                    addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                    addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                }
                ContextCompat.registerReceiver(
                    context,
                    btReceiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                isRegistered = true
            }
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            routeToBestDevice()
        } catch (_: Throwable) {
            onStatusChanged("Using phone mic & speaker")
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
                        onStatusChanged("Connected to $name")
                        return
                    }
                }
                val wired = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (wired != null) {
                    audioManager.setCommunicationDevice(wired)
                    onStatusChanged("Connected to wired headset")
                    return
                }
                onStatusChanged("No earbuds found (using phone)")
            } else {
                @Suppress("DEPRECATION")
                if (audioManager.isBluetoothScoAvailableOffCall) {
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                    onStatusChanged("Connecting Bluetooth earbuds...")
                } else {
                    onStatusChanged("Using phone mic & speaker")
                }
            }
        } catch (_: Throwable) {
            onStatusChanged("Using phone mic & speaker")
        }
    }

    fun stopRouting() {
        active = false
        mainHandler.removeCallbacksAndMessages(null)
        try {
            if (isRegistered) {
                context.unregisterReceiver(btReceiver)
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
        } catch (_: Throwable) {
        }
    }
}
