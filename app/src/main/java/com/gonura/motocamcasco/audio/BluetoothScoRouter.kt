package com.gonura.motocamcasco.audio

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.gonura.motocamcasco.data.AudioRoutingMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ScoState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    UNAVAILABLE
}

data class ScoStatus(
    val state: ScoState = ScoState.DISCONNECTED,
    val deviceName: String? = null,
    val activeDevice: AudioDeviceInfo? = null,
    val headsetDetected: Boolean = false
)

class BluetoothScoRouter(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _status = MutableStateFlow(ScoStatus())
    val status: StateFlow<ScoStatus> = _status.asStateFlow()

    private var audioFocusRequest: AudioFocusRequest? = null
    private var pendingCallback: ((Boolean) -> Unit)? = null
    private var timeoutRunnable: Runnable? = null
    private var receiverRegistered = false
    private var commListenerRegistered = false
    private var currentScoDevice: AudioDeviceInfo? = null

    private val commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AudioManager.OnCommunicationDeviceChangedListener { device ->
                mainHandler.post {
                    if (device != null && isBluetoothVoiceDevice(device)) {
                        currentScoDevice = device
                        onScoReady(device)
                    } else if (_status.value.state == ScoState.CONNECTED) {
                        currentScoDevice = null
                        refreshAvailableHeadset()
                    }
                }
            }
        } else {
            null
        }

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
            val state = intent.getIntExtra(
                AudioManager.EXTRA_SCO_AUDIO_STATE,
                AudioManager.SCO_AUDIO_STATE_ERROR
            )
            when (state) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                    val dev = findBluetoothInputDevice() ?: currentScoDevice
                    onScoReady(dev)
                }
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                    if (_status.value.state == ScoState.CONNECTED) {
                        currentScoDevice = null
                        refreshAvailableHeadset()
                    }
                }
                AudioManager.SCO_AUDIO_STATE_ERROR -> {
                    failPendingConnect()
                }
            }
        }
    }

    fun register() {
        if (!receiverRegistered) {
            val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            ContextCompat.registerReceiver(
                context,
                scoReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !commListenerRegistered) {
            commDeviceListener?.let { listener ->
                try {
                    audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
                    commListenerRegistered = true
                } catch (_: Exception) {
                }
            }
        }
        refreshAvailableHeadset()
    }

    fun unregister() {
        disconnectSco()
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(scoReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && commListenerRegistered) {
            commDeviceListener?.let { listener ->
                try {
                    audioManager.removeOnCommunicationDeviceChangedListener(listener)
                } catch (_: Exception) {
                }
            }
            commListenerRegistered = false
        }
    }

    fun hasBluetoothPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun refreshAvailableHeadset(): AudioDeviceInfo? {
        val device = findBluetoothCommDevice() ?: findBluetoothInputDevice()
        val hasHfp = device != null || isBluetoothHeadsetConnected()
        val name = device?.productName?.toString()?.takeIf { it.isNotBlank() }
            ?: if (hasHfp) "Intercomunicador BT" else null

        val isConnectedNow = isScoCurrentlyActive()
        _status.value = ScoStatus(
            state = when {
                isConnectedNow -> ScoState.CONNECTED
                hasHfp -> ScoState.DISCONNECTED
                else -> ScoState.UNAVAILABLE
            },
            deviceName = name,
            activeDevice = if (isConnectedNow) device else null,
            headsetDetected = hasHfp
        )
        return device
    }

    fun findPreferredInputDevice(): AudioDeviceInfo? {
        return currentScoDevice ?: findBluetoothInputDevice()
    }

    fun connectSco(mode: AudioRoutingMode, onResult: (Boolean) -> Unit) {
        if (mode == AudioRoutingMode.PHONE_MIC) {
            disconnectSco()
            onResult(false)
            return
        }

        if (!hasBluetoothPermission()) {
            refreshAvailableHeadset()
            onResult(false)
            return
        }

        if (isScoCurrentlyActive()) {
            val dev = findBluetoothInputDevice() ?: currentScoDevice
            _status.value = ScoStatus(
                state = ScoState.CONNECTED,
                deviceName = dev?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Intercomunicador BT",
                activeDevice = dev,
                headsetDetected = true
            )
            onResult(true)
            return
        }

        val btDevice = findBluetoothCommDevice() ?: findBluetoothInputDevice()
        if (btDevice == null && !isBluetoothHeadsetConnected()) {
            _status.value = ScoStatus(state = ScoState.UNAVAILABLE, headsetDetected = false)
            onResult(false)
            return
        }

        cancelPending()
        pendingCallback = onResult
        val btName = btDevice?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Intercomunicador BT"
        _status.value = ScoStatus(
            state = ScoState.CONNECTING,
            deviceName = btName,
            activeDevice = btDevice,
            headsetDetected = true
        )

        try {
            requestVoiceAudioFocus()

            if (mode != AudioRoutingMode.FORCE_SCO_TELEGRAM) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDev = findBluetoothCommDevice()
                if (commDev != null) {
                    currentScoDevice = commDev
                    audioManager.setCommunicationDevice(commDev)
                }
            }

            @Suppress("DEPRECATION")
            if (audioManager.isBluetoothScoAvailableOffCall || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
            }

            // Respaldo para equipos donde el callback ya está activo antes del broadcast
            mainHandler.postDelayed({
                if (pendingCallback != null && isScoCurrentlyActive()) {
                    onScoReady(findBluetoothInputDevice() ?: currentScoDevice)
                }
            }, 900L)

            val timeout = Runnable {
                if (pendingCallback != null) {
                    if (isScoCurrentlyActive()) {
                        onScoReady(findBluetoothInputDevice() ?: currentScoDevice)
                    } else {
                        failPendingConnect()
                    }
                }
            }
            timeoutRunnable = timeout
            mainHandler.postDelayed(timeout, SCO_CONNECT_TIMEOUT_MS)
        } catch (_: SecurityException) {
            failPendingConnect()
        } catch (_: Exception) {
            failPendingConnect()
        }
    }

    fun disconnectSco() {
        cancelPending()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            }
            @Suppress("DEPRECATION")
            if (audioManager.isBluetoothScoOn) {
                audioManager.isBluetoothScoOn = false
            }
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
        } catch (_: Exception) {
        }
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
        abandonVoiceAudioFocus()
        currentScoDevice = null
        refreshAvailableHeadset()
    }

    private fun onScoReady(device: AudioDeviceInfo?) {
        val dev = device ?: findBluetoothInputDevice() ?: currentScoDevice
        currentScoDevice = dev
        val name = dev?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Intercomunicador BT"

        _status.value = ScoStatus(
            state = ScoState.CONNECTED,
            deviceName = name,
            activeDevice = dev,
            headsetDetected = true
        )

        val callback = pendingCallback ?: return
        cancelPending()
        // Breve pausa para evitar capturar el tono de apertura del intercomunicador
        mainHandler.postDelayed({ callback(true) }, SCO_SETTLE_DELAY_MS)
    }

    private fun failPendingConnect() {
        val callback = pendingCallback
        cancelPending()
        disconnectSco()
        callback?.invoke(false)
    }

    private fun cancelPending() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
        pendingCallback = null
    }

    private fun isScoCurrentlyActive(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val comm = audioManager.communicationDevice
            if (comm != null && isBluetoothVoiceDevice(comm)) {
                return true
            }
        }
        @Suppress("DEPRECATION")
        return audioManager.isBluetoothScoOn
    }

    private fun findBluetoothCommDevice(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            audioManager.availableCommunicationDevices.firstOrNull { isBluetoothVoiceDevice(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun findBluetoothInputDevice(): AudioDeviceInfo? {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { isBluetoothVoiceDevice(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun isBluetoothVoiceDevice(device: AudioDeviceInfo): Boolean {
        if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        ) {
            return true
        }
        return false
    }

    private fun isBluetoothHeadsetConnected(): Boolean {
        if (!hasBluetoothPermission()) return false
        return try {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = manager?.adapter ?: return false
            adapter.isEnabled &&
                adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothAdapter.STATE_CONNECTED
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun requestVoiceAudioFocus() {
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req)
        } catch (_: Exception) {
        }
    }

    private fun abandonVoiceAudioFocus() {
        audioFocusRequest?.let { req ->
            try {
                audioManager.abandonAudioFocusRequest(req)
            } catch (_: Exception) {
            }
        }
        audioFocusRequest = null
    }

    companion object {
        private const val SCO_CONNECT_TIMEOUT_MS = 3500L
        private const val SCO_SETTLE_DELAY_MS = 250L
    }
}
