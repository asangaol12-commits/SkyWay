package com.ht.walkie

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.database.*
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import org.json.JSONObject
import com.ht.walkie.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

// Model untuk pesan chat
data class ChatMessage(
    val senderId: String = "",
    val senderName: String = "",
    val text: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

data class WalkieUiState(
    val status: SkyWayManager.ConnectionStatus = SkyWayManager.ConnectionStatus.INITIALIZING,
    val statusDetail: String = "",
    val speakerName: String = "",
    val roomName: String = "",
    val roomUsers: List<RoomParticipant> = emptyList(),
    val isPttLocked: Boolean = false,
    val isVisualizerActive: Boolean = false,
    val nickname: String = "",
    val photoUrl: String = "",
    val ping: Long? = null,
    val chatMessages: List<ChatMessage> = emptyList(),
    val chatInputText: String = "",
    val uploadError: String? = null,
    val isUploadingPhoto: Boolean = false
)

data class RoomParticipant(
    val id: String,
    val name: String,
    val photoUrl: String
)

class WalkieViewModel(application: Application) : AndroidViewModel(application), SkyWayManager.SkyWayListener {

    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val authManager = AuthManager(application)
    private var pingMonitoringJob: Job? = null
    private var tokenProactiveRefreshJob: Job? = null
    private val _uiState = MutableStateFlow(
        WalkieUiState(roomName = savedRoomId, nickname = savedNickname, photoUrl = savedPhotoUrl)
    )
    val uiState: StateFlow<WalkieUiState> = _uiState.asStateFlow()

    private val _audioWaveform = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val audioWaveform: SharedFlow<ByteArray> = _audioWaveform.asSharedFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private var touchDownTime = 0L
    private val photoUploadInProgress = AtomicBoolean(false)

    private val pingClient = OkHttpClient.Builder()
        .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private val cloudinaryClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    val savedRoomId: String
        get() = prefs.getString(KEY_SAVED_ROOM, AppStrings.DEFAULT_ROOM_ID) ?: AppStrings.DEFAULT_ROOM_ID

    private val _isSignedIn = MutableStateFlow(authManager.currentUser != null)
    val isSignedIn: StateFlow<Boolean> = _isSignedIn.asStateFlow()

    val savedUserId: String
        get() = authManager.currentUser?.uid ?: ""

    val savedNickname: String
        get() {
            val stored = prefs.getString(KEY_NICKNAME, null)
            if (!stored.isNullOrBlank()) return SkyWayManager.sanitizeSkyWayName(stored)
            val fromGoogleName = authManager.currentUser?.displayName?.takeIf { it.isNotBlank() }
            return SkyWayManager.sanitizeSkyWayName(fromGoogleName ?: AppStrings.randomDefaultNickname())
        }

    val savedPhotoUrl: String
        get() {
            val stored = prefs.getString(KEY_PHOTO_URL, null)
            return stored?.takeIf { it.isNotBlank() } ?: authManager.photoUrl
        }

    fun setNickname(nickname: String) {
        val sanitized = SkyWayManager.sanitizeSkyWayName(nickname)
        prefs.edit().putString(KEY_NICKNAME, sanitized).apply()
        _uiState.update { it.copy(nickname = sanitized) }
        (voiceDataSource as? SkyWayManager)?.updateProfile(sanitized, savedPhotoUrl)
    }

    fun updatePhotoUrl(newPhotoUrl: String) {
        prefs.edit().putString(KEY_PHOTO_URL, newPhotoUrl).apply()
        _uiState.update { it.copy(photoUrl = newPhotoUrl) }
        (voiceDataSource as? SkyWayManager)?.updateProfile(savedNickname, newPhotoUrl)
        authManager.currentUser?.uid?.let { uid ->
            database.getReference("users/$uid/photoUrl").setValue(newPhotoUrl)
        }
    }

    fun uploadPhotoToCloudinary(context: Context, uri: Uri) {
        if (!photoUploadInProgress.compareAndSet(false, true)) return
        _uiState.update { it.copy(uploadError = null, isUploadingPhoto = true) }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val contentResolver = context.contentResolver
                val bytes = withContext(Dispatchers.Default) {
                    resizeAndCompressPhoto(contentResolver, uri)
                }
    
                val requestBody = okhttp3.MultipartBody.Builder()
                    .setType(okhttp3.MultipartBody.FORM)
                    .addFormDataPart("file", "profile.jpg", bytes.toRequestBody("image/jpeg".toMediaType()))
                    .addFormDataPart("upload_preset", "walkie_preset")
                    .build()
    
                val request = Request.Builder()
                    .url("https://api.cloudinary.com/v1_1/nn3y0ux0/image/upload") // Ganti dengan cloud name Anda
                    .post(requestBody)
                    .build()
    
                cloudinaryClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Cloudinary upload failed with HTTP ${response.code}")
                    }
                    val json = JSONObject(response.body?.string().orEmpty())
                    val secureUrl = json.optString("secure_url").takeIf { it.isNotBlank() }
                        ?: throw IOException("Cloudinary response did not include secure_url")
                    updatePhotoUrl(secureUrl)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e("Cloudinary", "Upload failed", e)
                FirebaseCrashlytics.getInstance().recordException(e)
                _uiState.update { it.copy(uploadError = AppStrings.ERROR_UPLOAD_PHOTO_FAILED) }
            } finally {
                photoUploadInProgress.set(false)
                _uiState.update { it.copy(isUploadingPhoto = false) }
            }
        }
    }

    private fun resizeAndCompressPhoto(
        contentResolver: android.content.ContentResolver,
        uri: Uri
    ): ByteArray {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val boundsStream = contentResolver.openInputStream(uri)
                ?: throw IOException("Unable to read selected photo")
            boundsStream.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw IOException("Unable to decode selected photo")
            }

            val maxDimension = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (maxDimension / (sampleSize * 2) >= 800) {
                sampleSize *= 2
            }

            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOptions)
            } ?: throw IOException("Unable to decode selected photo")

            var oriented = decoded
            try {
                val orientation = contentResolver.openInputStream(uri)?.use {
                    ExifInterface(it).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL

                val rotation = when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
                if (rotation != 0f) {
                    oriented = Bitmap.createBitmap(
                        decoded,
                        0,
                        0,
                        decoded.width,
                        decoded.height,
                        Matrix().apply { postRotate(rotation) },
                        true
                    )
                    if (oriented !== decoded) decoded.recycle()
                }

                val scale = minOf(1f, 800f / maxOf(oriented.width, oriented.height))
                val finalBitmap = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        oriented,
                        (oriented.width * scale).roundToInt(),
                        (oriented.height * scale).roundToInt(),
                        true
                    )
                } else {
                    oriented
                }

                try {
                    return ByteArrayOutputStream().use { output ->
                        if (!finalBitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) {
                            throw IOException("Unable to compress selected photo")
                        }
                        output.toByteArray()
                    }
                } finally {
                    if (finalBitmap !== oriented && !finalBitmap.isRecycled) {
                        finalBitmap.recycle()
                    }
                }
            } finally {
                if (!oriented.isRecycled) oriented.recycle()
        }
    }

    fun clearUploadError() {
        _uiState.update { it.copy(uploadError = null) }
    }

    private fun createVoiceDataSource(): VoiceDataSource =
        SkyWayManager(getApplication(), this) { forceRefresh ->
            authManager.getIdToken(forceRefresh)
        }

    private var voiceDataSource: VoiceDataSource = createVoiceDataSource()

    private val connectivityManager = application.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    
    private var networkDebounceJob: Job? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        @Volatile private var hadValidatedNetwork = true
        @Volatile private var lastActiveNetId: Int? = null

        override fun onLost(network: Network) {
            super.onLost(network)
            viewModelScope.launch {
                val activeNet = connectivityManager.activeNetwork
                val activeCaps = connectivityManager.getNetworkCapabilities(activeNet)
                val stillValidated = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

                if (!stillValidated) {
                    hadValidatedNetwork = false
                    lastActiveNetId = null
                    networkDebounceJob?.cancel()
                    _uiState.update {
                        it.copy(
                            status = SkyWayManager.ConnectionStatus.DISCONNECTED,
                            statusDetail = AppStrings.ERROR_NO_INTERNET
                        )
                    }
                    resetPttLock()
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            super.onCapabilitiesChanged(network, networkCapabilities)
            val isValidated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val netId = network.hashCode()

            if (isValidated && (!hadValidatedNetwork || lastActiveNetId != netId)) {
                hadValidatedNetwork = true
                lastActiveNetId = netId
                networkDebounceJob?.cancel()
                networkDebounceJob = viewModelScope.launch {
                    delay(600L) // Tunggu routing & DNS stabil saat transisi Wi-Fi <-> Seluler
                    if (savedUserId.isNotEmpty()) {
                        Log.i(TAG, "Validated network ready (netId=$netId) -> triggering reconnect check")
                        if (!voiceDataSource.isSkyWayInitialized) {
                            initSkyWay()
                        } else {
                            voiceDataSource.notifyNetworkAvailable()
                        }
                    }
                }
            }
        }
    }

    init {
        registerNetworkCallback()
        resetPttLock()
        startPingMonitoring()
        if (_isSignedIn.value) {
            startProactiveTokenRefresh()
        }
    }

    private fun startPingMonitoring() {
        if (pingMonitoringJob?.isActive == true) return
        val pingUrl = "${BuildConfig.WORKER_URL}/ping"
        pingMonitoringJob = viewModelScope.launch {
            var consecutiveFailures = 0
            while (isActive) {
                try {
                    val start = System.currentTimeMillis()
                    val response = withContext(Dispatchers.IO) {
                        val request = Request.Builder().url(pingUrl).build()
                        pingClient.newCall(request).execute()
                    }
                    response.use { resp ->
                        if (resp.isSuccessful) {
                            consecutiveFailures = 0
                            val latency = System.currentTimeMillis() - start
                            _uiState.update { it.copy(ping = latency) }
                        } else {
                            consecutiveFailures++
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    consecutiveFailures++
                    // ignore, keep last ping
                }
                val status = _uiState.value.status
                val interval = if (consecutiveFailures > PING_FAILURE_THRESHOLD) {
                    PING_INTERVAL_BACKOFF_MS
                } else if (
                    status == SkyWayManager.ConnectionStatus.DISCONNECTED ||
                    status == SkyWayManager.ConnectionStatus.RECONNECTING
                ) {
                    PING_INTERVAL_IDLE_MS
                } else {
                    PING_INTERVAL_NORMAL_MS
                }
                delay(interval)
            }
        }
    }

    private fun pausePingMonitoring() {
        pingMonitoringJob?.cancel()
        pingMonitoringJob = null
    }

    private fun resumePingMonitoring() {
        startPingMonitoring()
    }

    private fun startProactiveTokenRefresh() {
        if (tokenProactiveRefreshJob?.isActive == true || authManager.currentUser == null) return
        tokenProactiveRefreshJob = viewModelScope.launch {
            while (isActive && _isSignedIn.value && authManager.currentUser != null) {
                delay(TOKEN_PROACTIVE_REFRESH_INTERVAL_MS)
                if (!isActive || !_isSignedIn.value || authManager.currentUser == null) break
                try {
                    val token = authManager.getIdToken(forceRefresh = true)
                    if (token.isNullOrBlank()) {
                        throw IllegalStateException("Proactive Firebase token refresh returned no token")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Proactive Firebase token refresh failed", e)
                    FirebaseCrashlytics.getInstance().recordException(e)
                }
            }
        }
    }

    private fun pauseProactiveTokenRefresh() {
        tokenProactiveRefreshJob?.cancel()
        tokenProactiveRefreshJob = null
    }

    private fun resumeProactiveTokenRefresh() {
        if (_isSignedIn.value) {
            startProactiveTokenRefresh()
        }
    }

    private fun registerNetworkCallback() {
        val networkRequest = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            connectivityManager.registerNetworkCallback(networkRequest, networkCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register network callback: ${e.message}")
            if (e !is CancellationException) {
                FirebaseCrashlytics.getInstance().recordException(e)
            }
        }
    }

    // ==================== FIREBASE CHAT ====================
    private val database = FirebaseDatabase.getInstance()
    private var chatListener: ChildEventListener? = null
    private var chatQuery: Query? = null

    private fun chatRef() = database.getReference("chat/${savedRoomId}/messages")

    fun sendChatMessage(text: String) {
        if (text.isBlank()) return
        val message = ChatMessage(
            senderId = savedUserId,
            senderName = savedNickname,
            text = text,
            timestamp = System.currentTimeMillis()
        )
        chatRef().push().setValue(message)
        // Kosongkan input setelah mengirim
        _uiState.update { it.copy(chatInputText = "") }
    }

    fun updateChatInput(newText: String) {
        _uiState.update { it.copy(chatInputText = newText) }
    }

    fun startChatListener() {
        stopChatListener()
        val targetRoomId = savedRoomId
        chatListener = object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                if (savedRoomId != targetRoomId) return
                val message = snapshot.getValue(ChatMessage::class.java) ?: return
                _uiState.update { it.copy(chatMessages = it.chatMessages + message) }
            }
            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onChildRemoved(snapshot: DataSnapshot) {}
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onCancelled(error: DatabaseError) {
                Log.e("Chat", "Listener cancelled: ${error.message}")
            }
        }
        // TODO: Extend this query for scroll-up pagination with startAt/endBefore(timestamp).
        chatQuery = chatRef().limitToLast(50)
        chatQuery?.addChildEventListener(chatListener!!)
    }

    fun stopChatListener() {
        chatQuery?.let { query ->
            chatListener?.let { query.removeEventListener(it) }
        }
        chatQuery = null
        chatListener = null
    }
    // ======================================================

    fun initSkyWay() {
        if (voiceDataSource.isSkyWayInitialized) {
            val currentStatus = _uiState.value.status
            if (currentStatus == SkyWayManager.ConnectionStatus.CONNECTING ||
                currentStatus == SkyWayManager.ConnectionStatus.RECONNECTING ||
                currentStatus == SkyWayManager.ConnectionStatus.CONNECTED ||
                currentStatus == SkyWayManager.ConnectionStatus.TRANSMITTING ||
                currentStatus == SkyWayManager.ConnectionStatus.RECEIVING
            ) {
                return
            }
            joinRoom(savedRoomId)
            return
        }
        _uiState.update {
            it.copy(
                status = SkyWayManager.ConnectionStatus.INITIALIZING,
                statusDetail = ""
            )
        }
        voiceDataSource.initSkyWay(savedUserId, savedRoomId) {
            joinRoom(savedRoomId)
        }
    }

    fun signInWithGoogle(activityContext: Context, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            var success = false
            try {
                val result = authManager.signInWithGoogle(activityContext)
                success = result.isSuccess
                _isSignedIn.update { success }
                if (success) {
                    startProactiveTokenRefresh()
                    _uiState.update { it.copy(nickname = savedNickname, photoUrl = savedPhotoUrl) }
                    syncRemotePhotoUrl()
                }
            } finally {
                onResult(success)
            }
        }
    }

    fun loginAnonymously(onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            var success = false
            try {
                val result = authManager.signInAnonymously()
                success = result.isSuccess
                _isSignedIn.update { success }
                if (success) {
                    startProactiveTokenRefresh()
                    _uiState.update { it.copy(nickname = savedNickname, photoUrl = savedPhotoUrl) }
                    syncRemotePhotoUrl()
                }
            } finally {
                onResult(success)
            }
        }
    }

    private fun syncRemotePhotoUrl() {
        val uid = authManager.currentUser?.uid ?: return
        database.getReference("users/$uid/photoUrl").get()
            .addOnSuccessListener { snapshot ->
                if (authManager.currentUser?.uid != uid) return@addOnSuccessListener
                val remotePhoto = snapshot.getValue(String::class.java)
                if (!remotePhoto.isNullOrBlank()) {
                    updatePhotoUrl(remotePhoto)
                }
            }
    }

    fun signOut() {
        viewModelScope.launch {
            stopChatListener()
            pauseProactiveTokenRefresh()
            voiceDataSource.cleanup()
            voiceDataSource = createVoiceDataSource()
            authManager.signOut()
            _isSignedIn.update { false }
            _uiState.update {
                WalkieUiState(
                    status = SkyWayManager.ConnectionStatus.DISCONNECTED,
                    roomName = savedRoomId,
                    nickname = savedNickname,
                    photoUrl = savedPhotoUrl
                )
            }
        }
    }

    fun saveRoomId(roomId: String) {
        prefs.edit().putString("saved_room", roomId).apply()
        _uiState.update { it.copy(roomName = roomId) }
    }

    fun joinRoom(roomId: String) {
        saveRoomId(roomId)
        voiceDataSource.setPttSpeaking(false)
        _uiState.update {
            it.copy(
                roomUsers = emptyList(),
                isPttLocked = false,
                isVisualizerActive = false,
                statusDetail = "",
                chatMessages = emptyList() // reset chat saat join room
            )
        }
        _audioLevel.value = 0f
        voiceDataSource.joinRoom(roomId, savedNickname, savedPhotoUrl)
        startChatListener() // mulai listen chat
    }

    private var isUnlockingTap = false
    
        fun onPttDown() {
            touchDownTime = System.currentTimeMillis()
            if (_uiState.value.isPttLocked) {
                isUnlockingTap = true
                _uiState.update {
                    it.copy(
                        isPttLocked = false,
                        status = if (it.status == SkyWayManager.ConnectionStatus.TRANSMITTING) SkyWayManager.ConnectionStatus.CONNECTED else it.status
                    )
                }
                voiceDataSource.setPttSpeaking(false)
                return
            }
    
            isUnlockingTap = false
            val currentStatus = _uiState.value.status
            if (currentStatus == SkyWayManager.ConnectionStatus.CONNECTED ||
                currentStatus == SkyWayManager.ConnectionStatus.RECEIVING) {
                _uiState.update {
                    it.copy(
                        status = SkyWayManager.ConnectionStatus.TRANSMITTING,
                        statusDetail = ""
                    )
                }
                voiceDataSource.setPttSpeaking(true)
            }
        }
    
        fun onPttUp() {
            if (isUnlockingTap) {
                isUnlockingTap = false
                return
            }
    
            val touchDuration = System.currentTimeMillis() - touchDownTime
            if (touchDuration < 250L) {
                val currentStatus = _uiState.value.status
                if (currentStatus == SkyWayManager.ConnectionStatus.CONNECTED ||
                    currentStatus == SkyWayManager.ConnectionStatus.RECEIVING ||
                    currentStatus == SkyWayManager.ConnectionStatus.TRANSMITTING) {
                    _uiState.update { it.copy(isPttLocked = true) }
                }
            } else {
                val wasTransmittingOrLocked = _uiState.value.isPttLocked ||
                    _uiState.value.status == SkyWayManager.ConnectionStatus.TRANSMITTING
                _uiState.update {
                    it.copy(
                        isPttLocked = false,
                        status = if (it.status == SkyWayManager.ConnectionStatus.TRANSMITTING) SkyWayManager.ConnectionStatus.CONNECTED else it.status
                    )
                }
                if (wasTransmittingOrLocked) {
                    voiceDataSource.setPttSpeaking(false)
                }
            }
        }
    
        fun resetPttLock() {
            voiceDataSource.setPttSpeaking(false)
            _uiState.update { currentState ->
                val nextStatus = if (currentState.status == SkyWayManager.ConnectionStatus.TRANSMITTING ||
                    currentState.status == SkyWayManager.ConnectionStatus.RECEIVING) {
                    SkyWayManager.ConnectionStatus.CONNECTED
                } else {
                    currentState.status
                }
                currentState.copy(
                    isPttLocked = false,
                    status = nextStatus
                )
            }
        }
    
        fun updateStatusExplicit(status: SkyWayManager.ConnectionStatus, detail: String) {
            _uiState.update { currentState -> 
                val forceUnlock = currentState.isPttLocked && status == SkyWayManager.ConnectionStatus.CONNECTED
                currentState.copy(
                    status = status, 
                    statusDetail = detail,
                    isPttLocked = if (forceUnlock) false else currentState.isPttLocked
                ) 
            }
        }
    
        override fun onStatusChanged(status: SkyWayManager.ConnectionStatus, detail: String) {
            _uiState.update { currentState ->
                val forceUnlock = currentState.isPttLocked && 
                    (status == SkyWayManager.ConnectionStatus.DISCONNECTED || status == SkyWayManager.ConnectionStatus.ERROR)
                
                val nextStatus = if (currentState.status == SkyWayManager.ConnectionStatus.TRANSMITTING && 
                                     status == SkyWayManager.ConnectionStatus.CONNECTED) {
                    SkyWayManager.ConnectionStatus.TRANSMITTING
                } else {
                    status
                }
    
                if (status == SkyWayManager.ConnectionStatus.RECEIVING) {
                    currentState.copy(
                        status = nextStatus, 
                        speakerName = detail, 
                        statusDetail = detail,
                        isPttLocked = if (forceUnlock) false else currentState.isPttLocked
                    )
                } else {
                    currentState.copy(
                        status = nextStatus, 
                        statusDetail = detail,
                        isPttLocked = if (forceUnlock) false else currentState.isPttLocked
                    )
                }
            }
        }

    override fun onPttForceStopped() {
        _uiState.update {
            it.copy(
                isPttLocked = false,
                status = if (it.status == SkyWayManager.ConnectionStatus.TRANSMITTING ||
                    it.status == SkyWayManager.ConnectionStatus.ERROR
                ) SkyWayManager.ConnectionStatus.CONNECTED else it.status
            )
        }
    }

    override fun onRoomJoined(roomId: String) {
        _uiState.update {
            it.copy(
                status = SkyWayManager.ConnectionStatus.CONNECTED,
                statusDetail = ""
            )
        }
        // chat listener sudah di-start di joinRoom, tidak perlu di sini
    }

    override fun onUsersUpdated(users: List<RoomParticipant>) {
        _uiState.update { it.copy(roomUsers = users) }
    }

    override fun onWaveform(waveform: ByteArray) {
        _audioWaveform.tryEmit(waveform)
    }

    override fun onVisualizerActive(active: Boolean) {
        _uiState.update { it.copy(isVisualizerActive = active) }
    }

    override fun onAudioLevelUpdated(level: Float) {
        _audioLevel.value = level
    }

    override fun onError(error: String) {
        _uiState.update {
            it.copy(
                status = SkyWayManager.ConnectionStatus.ERROR,
                statusDetail = error
            )
        }
    }

    override fun onCleared() {
        networkDebounceJob?.cancel()
        pingMonitoringJob?.cancel()
        tokenProactiveRefreshJob?.cancel()
        stopChatListener()
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        val dataSourceToClean = voiceDataSource
        CoroutineScope(Dispatchers.IO + NonCancellable).launch {
            dataSourceToClean.cleanup()
        }
        super.onCleared()
    }

    fun onAppPaused() {
        pausePingMonitoring()
        pauseProactiveTokenRefresh()
        (voiceDataSource as? SkyWayManager)?.onAppPaused()
    }

    fun onAppResumed() {
        resumePingMonitoring()
        resumeProactiveTokenRefresh()
        (voiceDataSource as? SkyWayManager)?.onAppResumed()
    }

    companion object {
        private const val TAG = "WalkieViewModel"
        private const val KEY_NICKNAME = "nickname"
        private const val KEY_PHOTO_URL = "photo_url"
        private const val PREFS_NAME = "WalkiePrefs"
        private const val KEY_SAVED_ROOM = "saved_room"
        private const val PING_INTERVAL_NORMAL_MS = 5_000L
        private const val PING_INTERVAL_IDLE_MS = 15_000L
        private const val PING_INTERVAL_BACKOFF_MS = 10_000L
        private const val PING_FAILURE_THRESHOLD = 3
        private const val TOKEN_PROACTIVE_REFRESH_INTERVAL_MS = 45 * 60 * 1_000L
    }
}
