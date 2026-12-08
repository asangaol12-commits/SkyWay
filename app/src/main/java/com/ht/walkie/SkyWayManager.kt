package com.ht.walkie

import android.content.Context
import android.util.Log
import com.ntt.skyway.core.SkyWayContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
                    Log.d(TAG, "onAudioFocusLost requesting pttMutex at ${System.currentTimeMillis()}")
                    pttMutex.withLock {
                        Log.d(TAG, "onAudioFocusLost acquired pttMutex at ${System.currentTimeMillis()}")
                        pausedByTransientFocusLoss = false
                        isPttHeld = false
                        desiredPttState.value = false
                        receivingIntentActive = false
                        if (!isCleanedUp) {
                            audioCaptureManager.stopAudioRecording()
                            roomController.setLocalPublicationEnabled(false)
                            listener.onVisualizerActive(false)
                            listener.onStatusChanged(ConnectionStatus.CONNECTED, "")
                            audioFocusController.resetAudioRoutingFully()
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
                            audioFocusController.setShouldManageDevice(true)
                            if (isCleanedUp) return@withLock
                    
                            if (lastRoomId != null && !isManuallyLeft) {
                                audioFocusController.restoreAudioRoutingForCommunication()
                            }
                    
                            if (isPttHeld) {
                                roomController.setLocalPublicationEnabled(true)
                                audioCaptureManager.startMicAudioRecording()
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
                if (!isCleanedUp) {
                    scope.launch {
                        Log.d(TAG, "onRemoteStreamStarted requesting pttMutex at ${System.currentTimeMillis()}")
                        pttMutex.withLock {
                            Log.d(TAG, "onRemoteStreamStarted acquired pttMutex at ${System.currentTimeMillis()}")
                            if (!isCleanedUp) {
                                audioFocusController.requestAudioSpecificFocus()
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
                        val focusGranted = audioFocusController.requestAudioSpecificFocus()
                        if (!focusGranted) {
                            listener.onError(AppStrings.ERROR_AUDIO_FOCUS_DENIED)
                            isPttHeld = false
                            desiredPttState.value = false
                            if (!receivingIntentActive) {
                                listener.onStatusChanged(ConnectionStatus.CONNECTED, "")
                            }
                            return@withLock
                        }
                        roomController.setLocalPublicationEnabled(true)
                        audioCaptureManager.startMicAudioRecording()
                    } else {
                        audioCaptureManager.stopAudioRecording()
                        roomController.setLocalPublicationEnabled(false)
                        if (!receivingIntentActive) {
                            listener.onVisualizerActive(false)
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
        desiredPttState.value = speaking
    }

    fun onAppPaused() {
        audioFocusController.pauseMonitoring()
        if (!isPttHeld && !receivingIntentActive) {
            audioFocusController.resetAudioRoutingFully()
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
    
        withContext(Dispatchers.IO) {
            audioCaptureManager.release()
            roomController.cleanup()
            audioFocusController.cleanup()
            // SkyWayContext.dispose() // Dinonaktifkan untuk mencegah pemutusan koneksi global
        }
    
        scope.coroutineContext.cancelChildren()
        scope.cancel()
    }
}