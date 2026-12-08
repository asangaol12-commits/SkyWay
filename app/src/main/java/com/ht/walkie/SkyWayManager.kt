package com.ht.walkie

import android.content.Context
import android.util.Log
import com.ntt.skyway.core.SkyWayContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class SkyWayManager(
    context: Context,
    private val listener: SkyWayListener,
    private val idTokenProvider: suspend (forceRefresh: Boolean) -> String?
) : VoiceDataSource {

    companion object {
        private const val TAG = "SkyWayManager"
        // Jeda sebelum focus/routing dilepas saat idle. Besar = giliran bicara cepat tanpa re-setup SCO,
        // kecil = musik app lain cepat lanjut. Sesuaikan.
        private const val IDLE_RELEASE_DELAY_MS = 3000L
        private val SKYWAY_NAME_ALLOWED_REGEX = Regex("[^.A-Za-z0-9%*_-]")

        fun sanitizeSkyWayName(raw: String): String {
            val cleaned = raw.trim().replace(SKYWAY_NAME_ALLOWED_REGEX, "_")
            return if (cleaned.isBlank() || cleaned == "*") {
                AppStrings.randomDefaultNickname()
            } else {
                cleaned
            }
        }
    }

    interface SkyWayListener {
        fun onStatusChanged(status: ConnectionStatus, detail: String)
        fun onRoomJoined(roomId: String)
        fun onUsersUpdated(users: List<RoomParticipant>)
        fun onWaveform(waveform: ByteArray)
        fun onVisualizerActive(active: Boolean)
        fun onError(error: String)
        fun onAudioLevelUpdated(level: Float)
        /** Pipeline PTT dihentikan dari sisi audio (focus hilang/ditolak); UI harus lepas state TRANSMITTING/lock. */
        fun onPttForceStopped() {}
    }

    enum class ConnectionStatus {
        INITIALIZING, DISCONNECTED, CONNECTING, CONNECTED, TRANSMITTING, RECEIVING, ERROR, RECONNECTING
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val tokenRepository = SkyWayTokenRepository(appContext, idTokenProvider)
    private val audioCaptureManager: AudioCaptureManager
    private lateinit var audioFocusController: AudioFocusController
    private lateinit var roomController: SkyWayRoomController

    @Volatile private var isInitialized = false
    @Volatile private var isManuallyLeft = false
    @Volatile private var isPttHeld = false
    @Volatile private var receivingIntentActive = false
    @Volatile private var pausedByTransientFocusLoss = false
    @Volatile private var isCleanedUp = false

    private val pttMutex = Mutex()
    private var idleReleaseJob: Job? = null
    private val desiredPttState = MutableStateFlow(false)
    private var lastRoomId: String? = null
    private var lastUserId: String? = null
    private var lastNickname: String? = null

    init {
        audioCaptureManager = AudioCaptureManager(appContext, object : AudioCaptureListener {
            override fun onWaveform(waveform: ByteArray) {
                if (!isCleanedUp) listener.onWaveform(waveform)
            }
            override fun onVisualizerActive(active: Boolean) {
                if (!isCleanedUp) listener.onVisualizerActive(active)
            }
            override fun onError(error: String) {
                if (!isCleanedUp) listener.onError(error)
            }
        }, scope)

        audioFocusController = AudioFocusController(appContext, object : AudioFocusController.AudioFocusListener {
            override fun onAudioFocusLost() {
                scope.launch {
                    pttMutex.withLock {
                        pausedByTransientFocusLoss = false
                        val wasTransmitting = isPttHeld
                        isPttHeld = false
                        desiredPttState.value = false
                        if (!isCleanedUp) {
                            audioCaptureManager.stopAudioRecording()
                            roomController.setLocalPublicationEnabled(false)
                            if (!receivingIntentActive) {
                                // Tidak ada suara masuk: aman kembali ke mode normal.
                                listener.onVisualizerActive(false)
                                audioFocusController.resetAudioRoutingFully()
                            }
                            // Jika stream masuk masih berjalan, JANGAN reset rute di tengah kalimat [#8];
                            // rute dilepas oleh idle-release setelah stream selesai.
                            if (wasTransmitting) listener.onPttForceStopped()
                            else if (!receivingIntentActive) listener.onStatusChanged(ConnectionStatus.CONNECTED, "")
                        }
                    }
                }
            }

            override fun onAudioFocusLostTransient() {
                scope.launch {
                    Log.d(TAG, "onAudioFocusLostTransient requesting pttMutex at ${System.currentTimeMillis()}")
                    pttMutex.withLock {
                        Log.d(TAG, "onAudioFocusLostTransient acquired pttMutex at ${System.currentTimeMillis()}")
                        if (isPttHeld || receivingIntentActive) {
                            pausedByTransientFocusLoss = true
                            if (!isCleanedUp) {
                                audioCaptureManager.stopAudioRecording()
                                roomController.setLocalPublicationEnabled(false)
                                audioFocusController.setShouldManageDevice(false)
                                audioFocusController.resetAudioRoutingFully()
                            }
                        }
                    }
                }
            }

            override fun onAudioFocusGain() {
                scope.launch {
                    Log.d(TAG, "onAudioFocusGain requesting pttMutex at ${System.currentTimeMillis()}")
                    pttMutex.withLock {
                        Log.d(TAG, "onAudioFocusGain acquired pttMutex at ${System.currentTimeMillis()}")
                        if (pausedByTransientFocusLoss) {
                            pausedByTransientFocusLoss = false
                            if (isCleanedUp) return@withLock
                    
                            if (lastRoomId != null && !isManuallyLeft) {
                                audioFocusController.restoreAudioRoutingForCommunication()
                            }
                    
                            if (isPttHeld) {
                                roomController.setLocalPublicationEnabled(true)
                                listener.onVisualizerActive(true)
                            } else if (receivingIntentActive) {
                                listener.onVisualizerActive(true)
                            }
                        }
                    }
                }
            }
        })

        audioFocusController.registerAudioDeviceCallback()
        roomController = SkyWayRoomController(tokenRepository, object : SkyWayRoomListener {
            override fun onStatusChanged(status: ConnectionStatus, detail: String) {
                if (!isCleanedUp) listener.onStatusChanged(status, detail)
            }

            override fun onRoomJoined(roomId: String) {
                if (!isCleanedUp) listener.onRoomJoined(roomId)
            }

            override fun onUsersUpdated(users: List<RoomParticipant>) {
                if (!isCleanedUp) listener.onUsersUpdated(users)
            }

            override fun onError(error: String) {
                if (!isCleanedUp) listener.onError(error)
            }

            override fun onRemoteStreamStarted() {
                receivingIntentActive = true
                cancelIdleRelease()
                if (!isCleanedUp) {
                    scope.launch {
                        Log.d(TAG, "onRemoteStreamStarted requesting pttMutex at ${System.currentTimeMillis()}")
                        pttMutex.withLock {
                            Log.d(TAG, "onRemoteStreamStarted acquired pttMutex at ${System.currentTimeMillis()}")
                            if (!isCleanedUp) {
                                // [#9] userInitiated=false: tidak merebut focus dari panggilan/VoIP lain.
                                audioFocusController.requestAudioSpecificFocus(userInitiated = false)
                                if (!isCleanedUp) listener.onVisualizerActive(true)
                            }
                        }
                    }
                }
            }

            override fun onRemoteStreamStopped() {
                receivingIntentActive = false
                if (!isCleanedUp && !isPttHeld) {
                    scope.launch { audioCaptureManager.stopAudioRecording() }
                    listener.onVisualizerActive(false)
                    scheduleIdleRelease()
                }
            }

            override fun onAudioLevelUpdated(level: Float) {
                if (!isCleanedUp) listener.onAudioLevelUpdated(level)
            }
        }, scope)

        scope.launch {
            desiredPttState.drop(1).collectLatest { speaking ->
                Log.d(TAG, "setPttSpeaking requesting pttMutex at ${System.currentTimeMillis()}")
                pttMutex.withLock {
                    Log.d(TAG, "setPttSpeaking acquired pttMutex at ${System.currentTimeMillis()}")
                    if (isCleanedUp) return@withLock
                    if (speaking) {
                        cancelIdleRelease()
                        val focusGranted = audioFocusController.requestAudioSpecificFocus(userInitiated = true)
                        if (!focusGranted) {
                            listener.onError(AppStrings.ERROR_AUDIO_FOCUS_DENIED)
                            isPttHeld = false
                            desiredPttState.value = false
                            listener.onPttForceStopped()
                            return@withLock
                        }
                        roomController.setLocalPublicationEnabled(true)
                        listener.onVisualizerActive(true)
                    } else {
                        roomController.setLocalPublicationEnabled(false)
                        audioCaptureManager.stopAudioRecording()
                        if (!receivingIntentActive) {
                            listener.onVisualizerActive(false)
                            scheduleIdleRelease()
                        }
                    }
                }
            }
        }

        tokenRepository.setTokenRefreshHandler {
            val roomId = lastRoomId ?: return@setTokenRefreshHandler
            if (!isCleanedUp) {
                scope.launch {
                    val refreshed = tokenRepository.fetchAndApplyRoomScopedTokenWithRetry(roomId)
                    if (!refreshed && !isCleanedUp) {
                        listener.onError(AppStrings.ERROR_TOKEN_REFRESH_FAILED)
                    }
                }
            }
        }

        tokenRepository.setContextLifecycleHandlers(
            onReconnectStart = {
                if (!isCleanedUp && !isManuallyLeft) {
                    roomController.onSdkReconnectStarted()
                }
            },
            onReconnectSuccess = {
                if (!isCleanedUp && !isManuallyLeft) {
                    roomController.onSdkReconnectSucceeded()
                }
            },
            onFatalError = { reason ->
                if (!isCleanedUp && !isManuallyLeft) {
                    Log.w(TAG, "Forwarding SkyWayContext fatal error to roomController: $reason")
                    roomController.onContextFatalError()
                }
            }
        )
    }

    override val isSkyWayInitialized: Boolean
        get() = isInitialized

    override fun initSkyWay(userId: String, roomId: String, onComplete: Runnable) {
        if (isCleanedUp) return
        lastUserId = userId
        lastRoomId = roomId   // ✅ tambahkan
        scope.launch {
            val ok = tokenRepository.fetchAndApplyRoomScopedToken(roomId)
            if (ok) {
                isInitialized = true
                onComplete.run()
            } else {
                listener.onStatusChanged(ConnectionStatus.ERROR, AppStrings.ERROR_FETCH_TOKEN)
            }
        }
    }

    override fun notifyNetworkAvailable() {
        if (!isCleanedUp) {
            roomController.onNetworkAvailable()
        }
    }

    override fun joinRoom(roomId: String, nickname: String, photoUrl: String) {
        if (isCleanedUp) return
        isManuallyLeft = false
        lastRoomId = roomId
        lastNickname = nickname
        roomController.joinRoom(roomId, nickname, photoUrl)
    }

    fun updateProfile(nickname: String, photoUrl: String) {
        lastNickname = nickname
        scope.launch {
            roomController.updateProfile(nickname, photoUrl)
        }
    }

    override fun setPttSpeaking(speaking: Boolean) {
        if (isPttHeld == speaking) return
        if (isCleanedUp) return
        isPttHeld = speaking
        if (speaking) cancelIdleRelease()
        desiredPttState.value = speaking
    }

    // [#1] Lepas focus + routing setelah idle supaya musik/app lain bisa lanjut dan SCO tidak terus terbuka.
    private fun scheduleIdleRelease() {
        idleReleaseJob?.cancel()
        idleReleaseJob = scope.launch {
            delay(IDLE_RELEASE_DELAY_MS)
            pttMutex.withLock {
                if (!isCleanedUp && !isPttHeld && !receivingIntentActive && !pausedByTransientFocusLoss) {
                    audioFocusController.releaseAudioSession()
                }
            }
        }
    }

    private fun cancelIdleRelease() {
        idleReleaseJob?.cancel()
        idleReleaseJob = null
    }

    fun onAppPaused() {
        audioFocusController.pauseMonitoring()
        if (!isPttHeld && !receivingIntentActive) {
            cancelIdleRelease()
            audioFocusController.releaseAudioSession() // abandon focus + reset rute
        }
    }
    
    fun onAppResumed() {
        audioFocusController.resumeMonitoring()
        if (lastRoomId != null && !isManuallyLeft && (isPttHeld || receivingIntentActive)) {
            scope.launch {
                audioFocusController.restoreAudioRoutingForCommunication()
                audioFocusController.refreshAudioDevice()
            }
        }
    }

    override suspend fun cleanup() {
        if (isCleanedUp) return
        isCleanedUp = true
        isManuallyLeft = true
        isInitialized = false
        cancelIdleRelease()
    
        withContext(Dispatchers.IO) {
            audioCaptureManager.release()
            roomController.cleanup()
            audioFocusController.cleanup()
            // SkyWayContext.dispose() // Dinonaktifkan untuk mencegah pemutusan koneksi global
        }

        WalkieAudioService.stop(appContext)

        scope.coroutineContext.cancelChildren()
        scope.cancel()
    }
}