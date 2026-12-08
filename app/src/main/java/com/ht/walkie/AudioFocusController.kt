package com.ht.walkie

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

class AudioFocusController(
    private val context: Context,
    private val listener: AudioFocusListener
) {
    interface AudioFocusListener {
        fun onAudioFocusLost()
        fun onAudioFocusLostTransient()
        fun onAudioFocusGain()
    }

    private companion object {
        const val TAG = "AudioFocusController"
        const val ROUTE_TIMEOUT_MS = 6000L
        const val SET_DEVICE_TIMEOUT_MS = 1500L
        const val BT_APPEAR_ATTEMPTS = 5
        const val BT_APPEAR_RETRY_MS = 150L
        const val BT_ACTIVE_WAIT_MS = 2000L
        const val BT_SETTLE_MS = 200L

        // [#4] Urutan prioritas perangkat komunikasi. A2DP sengaja TIDAK ada:
        // A2DP bukan communication device (tidak punya mic), jadi jatuh ke speaker.
        val COMM_PRIORITY = intArrayOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        )
    }

    private enum class LegacyRoute { BLUETOOTH, WIRED, SPEAKER }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    // audioFocusGranted = kita sedang memegang focus aktif.
    // focusRequestOutstanding = ada request yang belum di-abandon (tetap true saat transient loss).
    @Volatile private var audioFocusGranted = false
    @Volatile private var focusRequestOutstanding = false
    @Volatile private var shouldManageDevice = false
    @Volatile private var ownsCommunicationMode = false
    @Volatile private var routedKey: String? = null

    private val monitorScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val detachedCallScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingDetachedCalls = AtomicInteger(0)
    private val routingMutex = Mutex()
    private var audioDeviceCallback: AudioDeviceCallback? = null

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                audioFocusGranted = false
                focusRequestOutstanding = false // sistem sudah mengeluarkan kita dari stack
                shouldManageDevice = false
                listener.onAudioFocusLost()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                audioFocusGranted = false
                listener.onAudioFocusLostTransient()
            }
            // [#3] Ducking (mis. prompt navigasi) bukan alasan memutus PTT/rute.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> Unit
            AudioManager.AUDIOFOCUS_GAIN -> {
                // [#2] Sinkronkan flag dengan kenyataan.
                audioFocusGranted = true
                listener.onAudioFocusGain()
            }
        }
    }

    // ========== DEVICE CALLBACK ==========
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
    }

    // [#11] Polling lama dihapus (kode mati: hanya jalan di API < M, padahal deteksi BT butuh API >= M).
    fun pauseMonitoring() = Unit
    fun resumeMonitoring() = Unit

    private suspend fun handleAudioDeviceChange(force: Boolean = false) {
        if (!shouldManageDevice) return
        if (force || currentTargetKey() != routedKey) {
            applyRoute()
        }
    }

    // ========== PEMILIHAN RUTE ==========
    private fun AudioDeviceInfo.isBluetoothComm(): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_HEARING_AID

    private fun keyOf(d: AudioDeviceInfo) = "${d.type}:${d.id}"

    @RequiresApi(Build.VERSION_CODES.S)
    private fun bestCommunicationDevice(): AudioDeviceInfo? {
        val available = audioManager?.availableCommunicationDevices ?: return null
        return available
            .filter { COMM_PRIORITY.contains(it.type) }
            .minByOrNull { COMM_PRIORITY.indexOf(it.type) }
    }

    @Suppress("DEPRECATION")
    private fun legacyTarget(): LegacyRoute {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return LegacyRoute.SPEAKER
        val outs = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return LegacyRoute.SPEAKER
        return when {
            outs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } -> LegacyRoute.BLUETOOTH
            outs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            } -> LegacyRoute.WIRED
            else -> LegacyRoute.SPEAKER
        }
    }

    private fun currentTargetKey(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            bestCommunicationDevice()?.let { keyOf(it) } ?: "none"
        } else {
            legacyTarget().name
        }

    private suspend fun applyRoute() {
        try {
            withTimeout(ROUTE_TIMEOUT_MS) {
                routingMutex.withLock {
                    if (shouldManageDevice) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) applyRouteApi31()
                        else applyRouteLegacy()
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "applyRoute timed out after ${ROUTE_TIMEOUT_MS}ms", e)
            FirebaseCrashlytics.getInstance().recordException(e)
            routedKey = null
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun resolveCommunicationDevice(): AudioDeviceInfo? {
        val am = audioManager ?: return null
        // [#5] Hanya tunggu BT kalau ada perangkat BT yang BENAR-BENAR bisa dipakai komunikasi.
        // A2DP-only tidak memicu retry 750 ms lagi.
        val expectBluetooth = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.isBluetoothComm() }
        val attempts = if (expectBluetooth) BT_APPEAR_ATTEMPTS else 1
        for (i in 0 until attempts) {
            val best = bestCommunicationDevice()
            if (best != null && (!expectBluetooth || best.isBluetoothComm())) return best
            if (i < attempts - 1) delay(BT_APPEAR_RETRY_MS)
        }
        return bestCommunicationDevice()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun applyRouteApi31() {
        val am = audioManager ?: return
        val device = resolveCommunicationDevice()
        if (device == null) {
            Log.w(TAG, "No communication device available")
            routedKey = null
            return
        }

        if (!setCommunicationDeviceWithTimeout(device)) {
            if (device.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                val speaker = am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null && setCommunicationDeviceWithTimeout(speaker)) {
                    routedKey = keyOf(speaker)
                    return
                }
            }
            routedKey = null
            return
        }

        // [#6] Tunggu sampai sistem benar-benar memilih perangkat BT sebelum mic dibuka.
        if (device.isBluetoothComm()) awaitCommunicationDevice(device, BT_ACTIVE_WAIT_MS)

        // Guard race: reset terjadi saat kita menunggu.
        if (!shouldManageDevice) {
            runCatching { am.clearCommunicationDevice() }
            routedKey = null
            return
        }
        routedKey = keyOf(device)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun awaitCommunicationDevice(target: AudioDeviceInfo, timeoutMs: Long) {
        val am = audioManager ?: return
        val done = CompletableDeferred<Unit>()
        val executor = Executor { it.run() }
        val l = AudioManager.OnCommunicationDeviceChangedListener { d ->
            if (d?.id == target.id) done.complete(Unit)
        }
        am.addOnCommunicationDeviceChangedListener(executor, l)
        try {
            if (am.communicationDevice?.id == target.id) done.complete(Unit)
            withTimeoutOrNull(timeoutMs) { done.await() }
                ?: Log.w(TAG, "Timeout waiting communication device ${target.productName}")
        } finally {
            am.removeOnCommunicationDeviceChangedListener(l)
        }
        // Heuristik: seleksi perangkat != link SCO sudah stabil. Beri jeda singkat.
        delay(BT_SETTLE_MS)
    }

    private suspend fun setCommunicationDeviceWithTimeout(
        device: AudioDeviceInfo,
        timeoutMs: Long = SET_DEVICE_TIMEOUT_MS
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val pending = pendingDetachedCalls.incrementAndGet()
        if (pending > 5) Log.w(TAG, "Pending detached setCommunicationDevice calls: $pending")
        // Dijalankan di scope terpisah supaya panggilan binder yang macet tidak ikut membatalkan kita.
        val call = detachedCallScope.async {
            try {
                audioManager?.setCommunicationDevice(device) == true
            } finally {
                pendingDetachedCalls.decrementAndGet()
            }
        }
        return try {
            withTimeoutOrNull(timeoutMs) { call.await() } ?: run {
                Log.e(TAG, "setCommunicationDevice hung >${timeoutMs}ms for ${device.productName}")
                false
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "setCommunicationDevice failed: ${e.message}", e)
            FirebaseCrashlytics.getInstance().recordException(e)
            false
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun applyRouteLegacy() {
        val am = audioManager ?: return
        when (legacyTarget()) {
            LegacyRoute.BLUETOOTH -> {
                am.isSpeakerphoneOn = false
                am.startBluetoothSco()
                am.setBluetoothScoOn(true)
                awaitLegacyScoConnected(BT_ACTIVE_WAIT_MS + 500L)
            }
            LegacyRoute.WIRED -> {
                // [#4] Jangan paksa speaker kalau ada headset kabel/USB.
                am.stopBluetoothSco()
                am.setBluetoothScoOn(false)
                am.isSpeakerphoneOn = false
            }
            LegacyRoute.SPEAKER -> {
                am.stopBluetoothSco()
                am.setBluetoothScoOn(false)
                am.isSpeakerphoneOn = true
            }
        }
        routedKey = legacyTarget().name
    }

    @Suppress("DEPRECATION", "UnspecifiedRegisterReceiverFlag")
    private suspend fun awaitLegacyScoConnected(timeoutMs: Long) {
        val done = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (i?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ==
                    AudioManager.SCO_AUDIO_STATE_CONNECTED
                ) done.complete(Unit)
            }
        }
        val sticky = context.registerReceiver(
            receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        )
        try {
            if (sticky?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ==
                AudioManager.SCO_AUDIO_STATE_CONNECTED
            ) done.complete(Unit)
            withTimeoutOrNull(timeoutMs) { done.await() }
                ?: Log.w(TAG, "Timeout waiting for SCO connected")
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    // ========== API PUBLIK ==========
    fun refreshAudioDevice() {
        monitorScope.launch { handleAudioDeviceChange() }
    }

    fun setShouldManageDevice(enable: Boolean) {
        shouldManageDevice = enable
        if (enable) monitorScope.launch { handleAudioDeviceChange() }
    }

    @Suppress("DEPRECATION")
    suspend fun setupAudioRouting() {
        shouldManageDevice = true
        audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
        ownsCommunicationMode = true
        handleAudioDeviceChange(force = true)
    }

    /** Dipakai saat focus kembali (GAIN) atau app resume: set manage + mode + rute sekaligus. */
    suspend fun restoreAudioRoutingForCommunication() {
        setupAudioRouting()
    }

    /** [#9] True jika mode audio sedang dipegang panggilan/VoIP lain (bukan kita). */
    private fun isOtherCallActive(): Boolean {
        val m = audioManager?.mode ?: return false
        return m == AudioManager.MODE_IN_CALL ||
            m == AudioManager.MODE_RINGTONE ||
            m == AudioManager.MODE_CALL_SCREENING ||
            (m == AudioManager.MODE_IN_COMMUNICATION && !ownsCommunicationMode)
    }

    /**
     * @param userInitiated true untuk PTT (niat pengguna). false untuk suara masuk otomatis:
     * tidak boleh merebut focus dari panggilan telepon/VoIP yang sedang berjalan [#9].
     */
    suspend fun requestAudioSpecificFocus(userInitiated: Boolean = true): Boolean {
        if (!userInitiated && isOtherCallActive()) {
            Log.d(TAG, "Skip auto focus request: another call/VoIP owns audio mode")
            return false
        }
        if (audioFocusGranted) {
            if (!shouldManageDevice) setupAudioRouting()
            return true
        }

        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = audioFocusRequest ?: AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            )
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
                .also { audioFocusRequest = it }
            audioManager?.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audioManager?.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            )
        }

        audioFocusGranted = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        if (audioFocusGranted) {
            focusRequestOutstanding = true
            setupAudioRouting()
        }
        return audioFocusGranted
    }

    fun isAudioFocusGranted(): Boolean = audioFocusGranted

    /** [#1][#2] Abandon berdasarkan "ada request tertunda", bukan flag granted yang bisa basi. */
    fun abandonAudioSpecificFocus() {
        if (focusRequestOutstanding) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager?.abandonAudioFocus(audioFocusChangeListener)
            }
        }
        focusRequestOutstanding = false
        audioFocusGranted = false
        shouldManageDevice = false
    }

    /** [#1] Dipanggil saat idle: musik/app lain bisa lanjut, mode kembali NORMAL, SCO ditutup. */
    fun releaseAudioSession() {
        abandonAudioSpecificFocus()
        resetAudioRoutingFully()
    }

    fun cleanup() {
        abandonAudioSpecificFocus()
        audioFocusRequest = null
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
        // Jangan menyentuh mode/speakerphone global kalau yang memegangnya app lain (panggilan/VoIP) [#9].
        val owned = ownsCommunicationMode
        shouldManageDevice = false
        routedKey = null
        ownsCommunicationMode = false
        if (owned) audioManager?.mode = AudioManager.MODE_NORMAL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager?.clearCommunicationDevice() // per-client: hanya membatalkan permintaan kita
        } else if (owned) {
            audioManager?.stopBluetoothSco()
            audioManager?.setBluetoothScoOn(false)
            // [#11] Sebelumnya tertinggal ON di Android <= 11.
            audioManager?.isSpeakerphoneOn = false
        }
    }

    fun setModeNormalOnly() {
        @Suppress("DEPRECATION")
        audioManager?.mode = AudioManager.MODE_NORMAL
        ownsCommunicationMode = false
    }
}
