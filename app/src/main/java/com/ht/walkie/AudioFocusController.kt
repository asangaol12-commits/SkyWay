package com.ht.walkie

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AudioFocusController(
    private val context: Context,
    private val listener: AudioFocusListener
) {
    interface AudioFocusListener {
        fun onAudioFocusLost()
        fun onAudioFocusLostTransient()
        fun onAudioFocusGain()
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioFocusGranted = false
    private var isBluetoothConnected: Boolean? = null
    private var bluetoothMonitorJob: Job? = null
    private val monitorScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val detachedCallScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingDetachedCalls = java.util.concurrent.atomic.AtomicInteger(0)
    private val routingMutex = Mutex()
    private companion object {
        const val SCO_ROUTING_SETTLE_DELAY_MS = 120L
    }
    private var shouldManageDevice = false
    private var audioDeviceCallback: AudioDeviceCallback? = null

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Reset both flags so the next PTT can request focus from scratch.
                audioFocusGranted = false
                shouldManageDevice = false
                listener.onAudioFocusLost()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                audioFocusGranted = false
                listener.onAudioFocusLostTransient()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                listener.onAudioFocusGain()
            }
        }
    }

    // ========== BLUETOOTH AUTO-SWITCH ==========
    fun registerAudioDeviceCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioDeviceCallback == null) {
            audioDeviceCallback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    monitorScope.launch { handleAudioDeviceChange() }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    monitorScope.launch { handleAudioDeviceChange() }
                }
            }
            audioManager?.registerAudioDeviceCallback(audioDeviceCallback, null)
        }
        monitorScope.launch { handleAudioDeviceChange() }
        startBluetoothMonitoring()
    }

    private fun startBluetoothMonitoring() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) return
        if (bluetoothMonitorJob?.isActive == true) return
        bluetoothMonitorJob = monitorScope.launch {
            while (isActive) {
                delay(5000)
                handleAudioDeviceChange()
            }
        }
    }

    fun pauseMonitoring() {
        bluetoothMonitorJob?.cancel()
        bluetoothMonitorJob = null
    }

    fun resumeMonitoring() {
        startBluetoothMonitoring()
    }

    private suspend fun handleAudioDeviceChange(forceApply: Boolean = false) {
        if (!shouldManageDevice) return
        val hasBluetooth = hasBluetoothDeviceConnected()
        if (forceApply) {
            val routedToBluetooth = updateAudioOutputDevice(hasBluetooth)
            isBluetoothConnected = hasBluetooth && routedToBluetooth
        } else if (hasBluetooth != isBluetoothConnected) {
            val routedToBluetooth = updateAudioOutputDevice(hasBluetooth)
            isBluetoothConnected = hasBluetooth && routedToBluetooth
        }
    }

    private fun hasBluetoothDeviceConnected(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val devices = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return false
        return devices.any { device ->
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun updateAudioOutputDevice(bluetoothConnected: Boolean? = null): Boolean {
        Log.d("AudioFocusController", "routingMutex lock requested at ${System.currentTimeMillis()}")
        return try {
            withTimeout(5000L) {
                routingMutex.withLock {
                    val acquiredAt = System.currentTimeMillis()
                    Log.d("AudioFocusController", "routingMutex lock acquired at $acquiredAt")
                    try {
                        updateAudioOutputDeviceSuspending(
                            bluetoothConnected ?: (isBluetoothConnected == true)
                        )
                    } finally {
                        val releasedAt = System.currentTimeMillis()
                        Log.d(
                            "AudioFocusController",
                            "routingMutex lock released at $releasedAt, held ${releasedAt - acquiredAt}ms"
                        )
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            Log.e(
                "AudioFocusController",
                "Timed out waiting for or holding routingMutex after 5000ms",
                e
            )
            FirebaseCrashlytics.getInstance().recordException(e)
            false
        }
    }

    private suspend fun setCommunicationDeviceWithTimeout(
        device: AudioDeviceInfo,
        timeoutMs: Long = 3000L
    ): Boolean {
        val pendingCalls = pendingDetachedCalls.incrementAndGet()
        if (pendingCalls > 5) {
            Log.w(
                "AudioFocusController",
                "Pending detached setCommunicationDevice calls: $pendingCalls"
            )
        }
        var deferred: Deferred<Boolean>? = null
        return try {
            withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.IO) {
                    deferred = detachedCallScope.async {
                        try {
                            audioManager?.setCommunicationDevice(device) == true
                        } finally {
                            pendingDetachedCalls.decrementAndGet()
                        }
                    }
                    deferred?.await() ?: false
                }
            } ?: run {
                deferred?.cancel()
                Log.e(
                    "AudioFocusController",
                    "setCommunicationDevice truly hung past ${timeoutMs}ms for ${device.productName}, abandoning wait"
                )
                false
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("AudioFocusController", "setCommunicationDevice failed: ${e.message}", e)
            FirebaseCrashlytics.getInstance().recordException(e)
            false
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun updateAudioOutputDeviceSuspending(bluetoothConnected: Boolean): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+ pakai setCommunicationDevice
            if (bluetoothConnected) {
                val btDevice = findCommunicationDevice(
                    "Bluetooth",
                    {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    },
                    isBluetooth = true
                )
                if (btDevice != null) {
                    val bluetoothRoutingSucceeded = setCommunicationDeviceWithTimeout(btDevice)
                    if (bluetoothRoutingSucceeded) {
                        return true
                    } else {
                        val speaker = findCommunicationDevice(
                            "built-in speaker",
                            { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                        )
                        speaker?.let { setCommunicationDeviceWithTimeout(it) }
                            ?: Log.w("AudioFocusController", "Built-in speaker unavailable after Bluetooth routing failure")
                    }
                } else {
                    val speaker = findCommunicationDevice(
                        "built-in speaker",
                        { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    )
                    speaker?.let { setCommunicationDeviceWithTimeout(it) }
                        ?: Log.w("AudioFocusController", "Built-in speaker unavailable while Bluetooth device is missing")
                }
            } else {
                val speaker = findCommunicationDevice(
                    "built-in speaker",
                    { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                )
                speaker?.let { setCommunicationDeviceWithTimeout(it) }
                    ?: Log.w("AudioFocusController", "Built-in speaker unavailable while Bluetooth is disconnected")
            }
        } else {
            // Android 11 ke bawah pakai SCO (fallback)
            if (bluetoothConnected) {
                audioManager?.isSpeakerphoneOn = false
                audioManager?.startBluetoothSco()
                audioManager?.setBluetoothScoOn(true)
            } else {
                audioManager?.stopBluetoothSco()
                audioManager?.setBluetoothScoOn(false)
                audioManager?.isSpeakerphoneOn = true
            }
            // Allow legacy SCO routing state to settle before reporting the result.
            delay(SCO_ROUTING_SETTLE_DELAY_MS)
            return bluetoothConnected
        }
        return false
    }

    private suspend fun findCommunicationDevice(
        deviceName: String,
        predicate: (AudioDeviceInfo) -> Boolean,
        isBluetooth: Boolean = false
    ): AudioDeviceInfo? {
        val maxAttempts = if (isBluetooth) 5 else 3
        val retryDelayMs = if (isBluetooth) 150L else 50L
        repeat(maxAttempts) { attempt ->
            val device = audioManager?.availableCommunicationDevices?.firstOrNull(predicate)
            if (device != null) return device
            if (attempt < maxAttempts - 1) delay(retryDelayMs)
        }
        Log.w("AudioFocusController", "Communication device not found: $deviceName")
        return null
    }

    fun refreshAudioDevice() {
        monitorScope.launch { handleAudioDeviceChange() }
    }

    fun setShouldManageDevice(enable: Boolean) {
        shouldManageDevice = enable
        if (enable) {
            monitorScope.launch { handleAudioDeviceChange() }
        }
    }

    @Suppress("DEPRECATION")
    suspend fun setupAudioRouting() {
        audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
        handleAudioDeviceChange(forceApply = true)
    }

    suspend fun requestAudioSpecificFocus(): Boolean {
        if (audioFocusGranted) {
            if (!shouldManageDevice) {
                shouldManageDevice = true
                setupAudioRouting()
            }
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

            audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()

            audioFocusRequest?.let {
                val result = audioManager?.requestAudioFocus(it)
                audioFocusGranted = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                if (audioFocusGranted) {
                    shouldManageDevice = true
                    setupAudioRouting()
                } else {
                    handleAudioDeviceChange()
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val result = audioManager?.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            )
            audioFocusGranted = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            if (audioFocusGranted) {
                shouldManageDevice = true
                setupAudioRouting()
            } else {
                handleAudioDeviceChange()
            }
        }
        return audioFocusGranted
    }

    fun isAudioFocusGranted(): Boolean = audioFocusGranted

    fun abandonAudioSpecificFocus() {
        if (!audioFocusGranted) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager?.abandonAudioFocus(audioFocusChangeListener)
        }
        audioFocusGranted = false
        shouldManageDevice = false
    }

    fun cleanup() {
        abandonAudioSpecificFocus()
        audioFocusRequest = null
        pauseMonitoring()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            audioDeviceCallback?.let { audioManager?.unregisterAudioDeviceCallback(it) }
            audioDeviceCallback = null
        }
        monitorScope.cancel()
        detachedCallScope.cancel()
        resetAudioRoutingFully()
    }

    @Suppress("DEPRECATION")
    fun resetAudioRoutingFully() {
        audioManager?.mode = AudioManager.MODE_NORMAL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager?.clearCommunicationDevice()
            audioManager?.isSpeakerphoneOn = false
        } else {
            audioManager?.stopBluetoothSco()
            audioManager?.setBluetoothScoOn(false)
        }
        shouldManageDevice = false
        isBluetoothConnected = null
    }

    suspend fun restoreAudioRoutingForCommunication() {
        setupAudioRouting()
    }

    fun setModeNormalOnly() {
        @Suppress("DEPRECATION")
        audioManager?.mode = AudioManager.MODE_NORMAL
    }
}
