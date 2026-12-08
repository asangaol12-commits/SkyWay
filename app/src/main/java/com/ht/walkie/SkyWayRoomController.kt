package com.ht.walkie

import android.util.Log
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.ntt.skyway.core.SkyWayContext
import com.ntt.skyway.core.channel.Publication
import com.ntt.skyway.core.content.local.LocalAudioStream
import com.ntt.skyway.core.content.local.source.AudioSource
import com.ntt.skyway.core.content.remote.RemoteAudioStream
import com.ntt.skyway.room.RoomPublication
import com.ntt.skyway.room.RoomSubscription
import com.ntt.skyway.room.member.RoomMember
import com.ntt.skyway.room.sfu.LocalSFURoomMember
import com.ntt.skyway.room.sfu.SFURoom
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.io.IOException
import org.json.JSONObject
import kotlin.math.pow
import kotlin.random.Random

sealed class SkyWayResult<out T> {
    data class Success<T>(val data: T) : SkyWayResult<T>()
    data class Failure(val error: SkyWayError) : SkyWayResult<Nothing>()
}

enum class SkyWayError {
    NETWORK_ERROR,
    AUTH_TOKEN_EXPIRED,
    ROOM_NOT_FOUND,
    UNKNOWN
}

interface SkyWayRoomListener {
    fun onStatusChanged(status: SkyWayManager.ConnectionStatus, detail: String)
    fun onRoomJoined(roomId: String)
    fun onUsersUpdated(users: List<RoomParticipant>)
    fun onError(error: String)
    fun onRemoteStreamStarted()
    fun onRemoteStreamStopped()
    fun onAudioLevelUpdated(level: Float)
}

class SkyWayRoomController(
    private val tokenRepository: SkyWayTokenRepository,
    private val listener: SkyWayRoomListener,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "SkyWayRoomController"
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 30000L
        private const val MAX_RETRY_ATTEMPTS = 10
        private const val AUDIO_LEVEL_UPDATE_INTERVAL_MS = 100L
    }

    private val roomMutex = Mutex()
    private val subscribeMutex = Mutex()
    private val reconnectMutex = Mutex()
    private val remoteSubscriptions = CopyOnWriteArrayList<RoomSubscription>()
    private var roomJob: Job? = null
    private var reconnectJob: Job? = null
    private var sdkRecoveryWatchdogJob: Job? = null
    @Volatile private var pendingContextReset = false
    @Volatile private var isSdkInternalReconnecting = false
    @Volatile private var lastSdkReconnectSuccessMs = 0L

    @Volatile private var currentRoom: SFURoom? = null
    @Volatile private var localMember: LocalSFURoomMember? = null
    @Volatile private var localPublication: RoomPublication? = null
    @Volatile private var localAudioStream: LocalAudioStream? = null
    @Volatile private var isManuallyLeft = false

    @Volatile private var lastRoomId: String? = null
    @Volatile private var lastNickname: String? = null
    @Volatile private var lastPhotoUrl: String? = null

    suspend fun updateProfile(nickname: String, photoUrl: String) {
        lastNickname = nickname
        lastPhotoUrl = photoUrl

        val member = localMember ?: return
        val metadata = JSONObject()
            .put("name", nickname)
            .put("photoUrl", photoUrl)
            .toString()

        withContext(Dispatchers.IO) {
            val updated = member.updateMetadata(metadata)
            if (!updated) {
                Log.e(TAG, "[SKYWAY] Failed to update local member metadata")
            }
        }
        updateMemberList()
    }

    @Volatile private var joinGeneration = 0L
    private var retryCount = 0

    private val audioStreamMap = ConcurrentHashMap<String, RemoteAudioStream>()
    private val audioLevelJobMap = ConcurrentHashMap<String, Job>()
    private val audioLevelMap = ConcurrentHashMap<String, Float>()
    private val activeRemoteStreamCount = AtomicInteger(0)

    // Channel untuk mengirim audio level ke Main Thread
    private val audioLevelChannel = Channel<Float>(
        capacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private var lastSentAudioLevel = -1f
    private val audioLevelAggregationJob = scope.launch {
        while (isActive) {
            val remoteLevel = audioLevelMap.values.maxOrNull() ?: 0f
            val localLevel = localAudioStream?.let { stream ->
                runCatching { stream.getAudioLevel().toFloat().coerceIn(0f, 1f) }.getOrDefault(0f)
            } ?: 0f
            val level = maxOf(remoteLevel, localLevel)
            if (level != lastSentAudioLevel) {
                lastSentAudioLevel = level
                audioLevelChannel.trySend(level)
            }
            delay(AUDIO_LEVEL_UPDATE_INTERVAL_MS)
        }
    }

    init {
        // Konsumen channel berjalan di Main Thread
        scope.launch(Dispatchers.Main) {
            for (level in audioLevelChannel) {
                listener.onAudioLevelUpdated(level)
            }
        }
    }

    fun joinRoom(roomId: String, nickname: String, photoUrl: String) {
        scope.launch {
            reconnectMutex.withLock {
                lastRoomId = roomId
                lastNickname = nickname
                lastPhotoUrl = photoUrl
                isManuallyLeft = false
                retryCount = 0
                reconnectJob?.cancel()
                reconnectJob = null
                sdkRecoveryWatchdogJob?.cancel()
                sdkRecoveryWatchdogJob = null
                executeJoinRoom(roomId, nickname, photoUrl)
            }
        }
    }

    private fun executeJoinRoom(roomId: String, nickname: String, photoUrl: String) {
        val currentGen = ++joinGeneration
        roomJob?.cancel()
        roomJob = scope.launch {
            roomMutex.withLock {
                val skipNet = pendingContextReset || !SkyWayContext.isSetup
                try {
                    leaveRoomInternal(isManual = false, skipNetworkCalls = skipNet)
                    delay(100)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e(TAG, "[SKYWAY] Exception while clearing room: ${e.message}")
                    FirebaseCrashlytics.getInstance().recordException(e)
                }
                if (isManuallyLeft || !isActive || currentGen != joinGeneration) return@withLock

                val shouldResetContext = pendingContextReset
                listener.onStatusChanged(SkyWayManager.ConnectionStatus.CONNECTING, AppStrings.STATUS_CONNECTING)
                val room = setupRoomWithToken(roomId, forceResetContext = shouldResetContext)
                if (room != null && shouldResetContext) {
                    pendingContextReset = false
                }
                if (!isActive || currentGen != joinGeneration) return@withLock
                if (room == null) {
                    return@withLock
                }

                try {
                    currentRoom = room

                    room.onMemberJoinedHandler = { updateMemberList() }
                    room.onMemberLeftHandler = { updateMemberList() }
                    room.onMemberMetadataUpdatedHandler = { _, _ -> updateMemberList() }
                    room.onClosedHandler = { triggerAutoReconnect() }

                    val peerName = tokenRepository.resolvedPeerName
                    if (peerName.isNullOrBlank()) {
                        handleConnectionFailure(AppStrings.ERROR_PEER_NAME_MISSING)
                        return@withLock
                    }
                    val member = createLocalMember(room, peerName, nickname, photoUrl)
                    if (!isActive || currentGen != joinGeneration) {
                        withContext(Dispatchers.IO + NonCancellable) { runCatching { member?.leave() } }
                        return@withLock
                    }
                    localMember = member

                    if (member == null) {
                        handleConnectionFailure(AppStrings.ERROR_JOIN_ROOM)
                        return@withLock
                    }

                    member.onLeftHandler = {
                        if (!isManuallyLeft && currentGen == joinGeneration) {
                            Log.w(TAG, "[SKYWAY] Local member kicked/left by server (keepalive timeout) -> scheduling rejoin")
                            isSdkInternalReconnecting = false
                            pendingContextReset = false
                            triggerAutoReconnect(immediateFirstAttempt = true)
                        }
                    }

                    // Audio stream dipublish on-demand saat PTT ditekan agar AudioRecordJava tidak menyala saat standby
                    if (!isActive || currentGen != joinGeneration) return@withLock

                    room.onStreamPublishedHandler = { pub ->
                        if (pub.type == RoomPublication.Type.SFU) {
                            scope.launch(Dispatchers.IO) { subscribeAndListen(pub, member) }
                        }
                    }
                    room.onStreamUnpublishedHandler = { pub ->
                        scope.launch(Dispatchers.IO) { unsubscribeAndCleanup(pub.id, member)                         }
                    }

                    subscribeToExistingPublications(room, member)
                    if (!isActive || currentGen != joinGeneration) return@withLock

                    if (isActive && currentGen == joinGeneration) {
                        retryCount = 0
                        sdkRecoveryWatchdogJob?.cancel()
                        sdkRecoveryWatchdogJob = null
                        listener.onRoomJoined(roomId)
                        updateMemberList()
                        listener.onStatusChanged(SkyWayManager.ConnectionStatus.CONNECTED, "")
                    }

                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (isActive) {
                        handleConnectionFailure(e.localizedMessage ?: AppStrings.ERROR_GENERAL)
                    }
                }
            }
        }
    }

    private suspend fun setupRoomWithToken(
        roomId: String,
        forceResetContext: Boolean = false
    ): SFURoom? {
        val tokenOk = tokenRepository.fetchAndApplyRoomScopedToken(
            roomId = roomId,
            forceResetContext = forceResetContext
        )
        if (!tokenOk) {
            handleConnectionFailure(AppStrings.ERROR_FETCH_TOKEN)
            return null
        }
        val room = withContext(Dispatchers.IO) { SFURoom.findOrCreate(roomId) }
        if (room == null) {
            handleConnectionFailure(AppStrings.ERROR_CREATE_ROOM)
        }
        return room
    }

    private suspend fun createLocalMember(
        room: SFURoom,
        peerName: String,
        nickname: String,
        photoUrl: String
    ): LocalSFURoomMember? {
        val uniqueMemberName = "${peerName}-${UUID.randomUUID().toString().take(5)}"
        return withContext(Dispatchers.IO + NonCancellable) {
            room.join(
                RoomMember.Init(
                    name = uniqueMemberName,
                    metadata = JSONObject()
                        .put("name", nickname)
                        .put("photoUrl", photoUrl)
                        .toString(),
                   keepaliveIntervalSec = 8,
                   keepaliveIntervalGapSec = 5
                )
            )
        }
    }

    private suspend fun publishLocalAudioStream(member: LocalSFURoomMember): RoomPublication? {
        val audioStream = AudioSource.createStream()
        localAudioStream = audioStream
        localPublication = withContext(Dispatchers.IO + NonCancellable) {
            val pub = member.publish(audioStream)
            pub
        }
        withContext(Dispatchers.IO) {
            runCatching { localPublication?.disable() }
            runCatching { AudioSource.stop() }
        }
        return localPublication
    }

    private suspend fun subscribeToExistingPublications(room: SFURoom, member: LocalSFURoomMember) {
        withContext(Dispatchers.IO) {
            room.publications.forEach { pub ->
                if (pub.type == RoomPublication.Type.SFU) {
                    subscribeAndListen(pub, member)
                }
            }
        }
    }

    fun onSdkReconnectStarted() {
        isSdkInternalReconnecting = true
        sdkRecoveryWatchdogJob?.cancel()
        sdkRecoveryWatchdogJob = null
        if (!isManuallyLeft) {
            listener.onStatusChanged(SkyWayManager.ConnectionStatus.RECONNECTING, "Menghubungkan ulang...")
        }
    }

    fun onSdkReconnectSucceeded() {
        isSdkInternalReconnecting = false
        lastSdkReconnectSuccessMs = System.currentTimeMillis()
        sdkRecoveryWatchdogJob?.cancel()
        sdkRecoveryWatchdogJob = null
        retryCount = 0
        if (!isManuallyLeft) {
            listener.onStatusChanged(SkyWayManager.ConnectionStatus.CONNECTED, "")
        }
    }

    fun onContextFatalError() {
        Log.w(TAG, "[SKYWAY] Context fatal error received -> scheduling full context reset & reconnect")
        isSdkInternalReconnecting = false
        sdkRecoveryWatchdogJob?.cancel()
        sdkRecoveryWatchdogJob = null
        pendingContextReset = true
        triggerAutoReconnect(immediateFirstAttempt = true)
    }

    fun onNetworkAvailable() {
        scope.launch {
            reconnectMutex.withLock {
                if (isManuallyLeft) return@withLock
                val roomId = lastRoomId ?: return@withLock
                val nickname = lastNickname ?: return@withLock
                val photoUrl = lastPhotoUrl.orEmpty()

                if (reconnectJob?.isActive == true) {
                    Log.i(TAG, "[SKYWAY] Network available -> expediting pending reconnect job")
                    reconnectJob?.cancel()
                    reconnectJob = null
                    executeJoinRoom(roomId, nickname, photoUrl)
                } else if (currentRoom == null || !SkyWayContext.isSetup || retryCount > MAX_RETRY_ATTEMPTS) {
                    Log.i(TAG, "[SKYWAY] Network available -> starting fresh room join")
                    retryCount = 0
                    if (!SkyWayContext.isSetup) pendingContextReset = true
                    executeJoinRoom(roomId, nickname, photoUrl)
                } else if (isSdkInternalReconnecting) {
                    Log.i(TAG, "[SKYWAY] Network available while SDK is internally reconnecting -> letting SDK finish")
                } else if (System.currentTimeMillis() - lastSdkReconnectSuccessMs < 5000L) {
                    Log.i(TAG, "[SKYWAY] SDK already recovered recently -> skipping fallback watchdog")
                } else {
                    sdkRecoveryWatchdogJob?.cancel()
                    val genSnapshot = joinGeneration
                    sdkRecoveryWatchdogJob = scope.launch {
                        delay(4000L)
                        if (!isManuallyLeft && !isSdkInternalReconnecting &&
                            System.currentTimeMillis() - lastSdkReconnectSuccessMs >= 5000L &&
                            genSnapshot == joinGeneration
                        ) {
                            Log.w(TAG, "[SKYWAY] Fallback watchdog expired -> forcing clean rejoin")
                            pendingContextReset = true
                            triggerAutoReconnect(immediateFirstAttempt = true)
                        }
                    }
                }
            }
        }
    }

    private fun handleConnectionFailure(errorMsg: String) {
        listener.onError(errorMsg)
        triggerAutoReconnect(immediateFirstAttempt = false)
    }

    private fun triggerAutoReconnect(immediateFirstAttempt: Boolean = false) {
        scope.launch {
            reconnectMutex.withLock {
                if (isManuallyLeft || reconnectJob?.isActive == true) return@withLock

                val currentRetry = ++retryCount
                if (currentRetry > MAX_RETRY_ATTEMPTS) {
                    listener.onStatusChanged(SkyWayManager.ConnectionStatus.ERROR, AppStrings.ERROR_DISCONNECTED_PERMANENT)
                    return@withLock
                }

                val roomId = lastRoomId ?: return@withLock
                val nickname = lastNickname ?: return@withLock
                val photoUrl = lastPhotoUrl.orEmpty()
                val genAtSchedule = joinGeneration

                val totalDelay = if (immediateFirstAttempt && currentRetry == 1) {
                    300L
                } else {
                    val exponentialDelay = minOf(INITIAL_BACKOFF_MS * (1.5).pow(currentRetry.toDouble()).toLong(), MAX_BACKOFF_MS)
                    val jitter = Random.nextLong(0, 1000)
                    exponentialDelay + jitter
                }

                listener.onStatusChanged(SkyWayManager.ConnectionStatus.RECONNECTING, AppStrings.statusReconnecting(currentRetry, MAX_RETRY_ATTEMPTS))

                reconnectJob = scope.launch {
                    delay(totalDelay)
                    if (!isManuallyLeft && genAtSchedule == joinGeneration) {
                        executeJoinRoom(roomId, nickname, photoUrl)
                    }
                }
            }
        }
    }

    private suspend fun subscribeAndListen(
        pub: RoomPublication,
        member: LocalSFURoomMember
    ): SkyWayResult<Unit> {
        if (pub.publisher?.id == member.id) return SkyWayResult.Success(Unit)

        val result = subscribeMutex.withLock {
            if (remoteSubscriptions.any { it.publication.id == pub.id }) {
                return@withLock SkyWayResult.Success(Unit)
            }
            try {
                val subscription = member.subscribe(pub.id)
                if (subscription == null) {
                    SkyWayResult.Failure(SkyWayError.UNKNOWN)
                } else {
                    remoteSubscriptions.add(subscription)
                    if (subscription.stream is RemoteAudioStream) {
                        val stream = subscription.stream as RemoteAudioStream
                        val pubId = pub.id
                        audioStreamMap[pubId] = stream
                    }
                    SkyWayResult.Success(Unit)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SkyWayResult.Failure(classifyError(e))
            }
        }
        if (result is SkyWayResult.Failure) {
            handleSkyWayFailure("Subscribe failed for ${pub.id}", result.error)
            return result
        }

        val speakerName = parseParticipant(
            pub.publisher?.id.orEmpty(),
            pub.publisher?.metadata
        ).name

        val streamActiveFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        pub.onEnabledHandler = {
            if (streamActiveFlag.compareAndSet(false, true)) {
                scope.launch {
                    startAudioLevelMonitoring(pub.id)
                    notifyStreamStarted(speakerName)
                }
            }
        }

        pub.onDisabledHandler = {
            if (streamActiveFlag.compareAndSet(true, false)) {
                scope.launch {
                    stopAudioLevelMonitoring(pub.id)
                    notifyStreamStopped()
                }
            }
        }

        if (pub.state == Publication.State.ENABLED && streamActiveFlag.compareAndSet(false, true)) {
            scope.launch {
                startAudioLevelMonitoring(pub.id)
                notifyStreamStarted(speakerName)
            }
        }
        return SkyWayResult.Success(Unit)
    }

    private fun notifyStreamStarted(speakerName: String) {
        if (activeRemoteStreamCount.incrementAndGet() == 1) {
            listener.onRemoteStreamStarted()
            listener.onStatusChanged(SkyWayManager.ConnectionStatus.RECEIVING, speakerName)
        }
    }

    private fun notifyStreamStopped() {
        val remaining = activeRemoteStreamCount.updateAndGet { current ->
            if (current > 0) current - 1 else 0
        }
        if (remaining == 0) {
            listener.onRemoteStreamStopped()
            listener.onStatusChanged(SkyWayManager.ConnectionStatus.CONNECTED, "")
        }
    }

    private fun startAudioLevelMonitoring(pubId: String) {
        val existingJob = audioLevelJobMap[pubId]
        existingJob?.cancel()
        val job = scope.launch {
            while (isActive) {
                val stream = audioStreamMap[pubId]
                if (stream != null) {
                    val level = try {
                        stream.getAudioLevel().toFloat().coerceIn(0f, 1f)
                    } catch (e: Exception) {
                        0f
                    }
                    audioLevelMap[pubId] = level
                }
                delay(AUDIO_LEVEL_UPDATE_INTERVAL_MS)
            }
        }
        audioLevelJobMap[pubId] = job
    }

    private fun stopAudioLevelMonitoring(pubId: String) {
        audioLevelJobMap[pubId]?.cancel()
        audioLevelJobMap.remove(pubId)
        audioLevelMap.remove(pubId)
    }

    private suspend fun unsubscribeAndCleanup(
        publicationId: String,
        member: LocalSFURoomMember
    ): SkyWayResult<Unit> {
        stopAudioLevelMonitoring(publicationId)
        audioStreamMap.remove(publicationId)
        val subToUnsubscribe = remoteSubscriptions.find { it.publication.id == publicationId }
        if (subToUnsubscribe == null) return SkyWayResult.Success(Unit)

        var failure: SkyWayError? = null
        suspend fun execute(operation: String, action: suspend () -> Unit) {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = classifyError(e)
                failure = failure ?: error
                Log.e(TAG, "$operation failed for $publicationId: ${e.message}", e)
                FirebaseCrashlytics.getInstance().recordException(e)
                handleSkyWayFailure("$operation failed for $publicationId", error)
            }
        }
        execute("clear enabled handler") { subToUnsubscribe.publication.onEnabledHandler = null }
        execute("clear disabled handler") { subToUnsubscribe.publication.onDisabledHandler = null }
        execute("notify stream stopped") {
            if (subToUnsubscribe.publication.state == Publication.State.ENABLED) {
                notifyStreamStopped()
            }
        }
        execute("unsubscribe") { member.unsubscribe(subToUnsubscribe.id) }
        remoteSubscriptions.remove(subToUnsubscribe)
        return failure?.let { SkyWayResult.Failure(it) } ?: SkyWayResult.Success(Unit)
    }

    suspend fun setLocalPublicationEnabled(enabled: Boolean) {
        withContext(Dispatchers.IO + NonCancellable) {
            val member = localMember ?: return@withContext
            if (enabled) {
                if (localPublication == null) {
                    runCatching {
                        AudioSource.start()
                        val stream = AudioSource.createStream()
                        localAudioStream = stream
                        localPublication = member.publish(stream)
                    }.onFailure {
                        Log.e(TAG, "[SKYWAY] On-demand publish failed: ${it.message}")
                        runCatching { AudioSource.stop() }
                        localAudioStream = null
                        localPublication = null
                    }
                } else {
                    runCatching { AudioSource.start() }
                    runCatching { localPublication?.enable() }
                }
            } else {
                val pub = localPublication
                localPublication = null
                localAudioStream = null
                if (pub != null) {
                    runCatching { pub.disable() }
                    runCatching { member.unpublish(pub) }
                        .onFailure { Log.e(TAG, "[SKYWAY] Unpublish failed: ${it.message}") }
                }
                runCatching { AudioSource.stop() }
                    .onFailure { Log.e(TAG, "[SKYWAY] AudioSource.stop failed: ${it.message}") }
                audioLevelChannel.trySend(0f)
            }
        }
    }

    private suspend fun leaveRoomInternal(isManual: Boolean, skipNetworkCalls: Boolean = false): SkyWayResult<Unit> =
        withContext(NonCancellable) {
        if (isManual) isManuallyLeft = true
        var failure: SkyWayError? = null

        // Hentikan semua monitoring
        audioLevelJobMap.keys.toList().forEach { stopAudioLevelMonitoring(it) }
        audioStreamMap.clear()

        currentRoom?.let { room ->
            room.onMemberJoinedHandler = null
            room.onMemberLeftHandler = null
            room.onMemberMetadataUpdatedHandler = null
            room.onClosedHandler = null
            room.onStreamPublishedHandler = null
            room.onStreamUnpublishedHandler = null
        }

        val memberToLeave = localMember
        memberToLeave?.onLeftHandler = null

        localPublication?.let { pub ->
            try {
                if (!skipNetworkCalls) memberToLeave?.unpublish(pub)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val error = classifyError(e)
                failure = failure ?: error
                Log.e(TAG, "Unpublish failed: ${e.message}", e)
                FirebaseCrashlytics.getInstance().recordException(e)
                handleSkyWayFailure("Unpublish failed", error)
            }
        }
        localPublication = null
        localAudioStream = null
        runCatching { AudioSource.stop() }

        suspend fun executeCleanup(operation: String, action: suspend () -> Unit) {
                try {
                    action()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val error = classifyError(e)
                    failure = failure ?: error
                    Log.e(TAG, "$operation failed: ${e.message}", e)
                    FirebaseCrashlytics.getInstance().recordException(e)
                    handleSkyWayFailure(operation, error)
                }
            }
        for (sub in remoteSubscriptions) {
                executeCleanup("notify stream stopped") {
                    if (sub.publication.state == Publication.State.ENABLED) {
                        notifyStreamStopped()
                    }
                }
                executeCleanup("clear onEnabled handler") { sub.publication.onEnabledHandler = null }
                executeCleanup("clear onDisabled handler") { sub.publication.onDisabledHandler = null }
                executeCleanup("unsubscribe") { if (!skipNetworkCalls) memberToLeave?.unsubscribe(sub.id) }
            }
        remoteSubscriptions.clear()
        activeRemoteStreamCount.set(0)
        audioLevelChannel.trySend(0f)

        if (!skipNetworkCalls) {
            memberToLeave?.let { member ->
                try {
                    withTimeout(3000L) {
                        member.leave()
                    }
                } catch (e: Exception) {
                if (e is CancellationException) throw e
                val error = classifyError(e)
                failure = failure ?: error
                Log.e(TAG, "Leave failed: ${e.message}", e)
                FirebaseCrashlytics.getInstance().recordException(e)
                    handleSkyWayFailure("Leave failed", error)
                }
            }
        }
        localMember = null

        currentRoom = null
        failure?.let { SkyWayResult.Failure(it) } ?: SkyWayResult.Success(Unit)
    }

    private fun classifyError(error: Throwable): SkyWayError {
        val message = error.message.orEmpty().lowercase()
        return when {
            error is IOException || message.contains("network") ||
                message.contains("timeout") || message.contains("connection") ->
                SkyWayError.NETWORK_ERROR
            message.contains("401") || message.contains("403") ||
                message.contains("token") || message.contains("auth") ||
                message.contains("unauthorized") || message.contains("expired") ->
                SkyWayError.AUTH_TOKEN_EXPIRED
            message.contains("room") && (message.contains("not found") ||
                message.contains("不存在") || message.contains("404")) ->
                SkyWayError.ROOM_NOT_FOUND
            else -> SkyWayError.UNKNOWN
        }
    }

    private fun handleSkyWayFailure(operation: String, error: SkyWayError) {
        if (error == SkyWayError.AUTH_TOKEN_EXPIRED || error == SkyWayError.ROOM_NOT_FOUND) {
            listener.onError(
                when (error) {
                    SkyWayError.AUTH_TOKEN_EXPIRED -> AppStrings.ERROR_TOKEN_EXPIRED
                    SkyWayError.ROOM_NOT_FOUND -> AppStrings.ERROR_ROOM_NOT_FOUND
                    else -> AppStrings.ERROR_GENERAL
                }
            )
        } else {
            Log.e(TAG, "$operation: $error")
        }
    }

    private fun updateMemberList() {
        scope.launch {
            val members = currentRoom?.members
                ?.map { member -> parseParticipant(member.id, member.metadata) }
                ?.distinctBy { it.id }
                ?: emptyList()
            listener.onUsersUpdated(members)
        }
    }

    private fun parseParticipant(memberId: String, metadata: String?): RoomParticipant {
        val rawMetadata = metadata.orEmpty()
        return runCatching {
            val json = JSONObject(rawMetadata)
            RoomParticipant(
                id = memberId,
                name = json.optString("name").ifBlank { memberId },
                photoUrl = json.optString("photoUrl")
            )
        }.getOrElse {
            RoomParticipant(
                id = memberId,
                name = rawMetadata.ifBlank { AppStrings.DEFAULT_USER_NAME },
                photoUrl = ""
            )
        }
    }

    suspend fun cleanup() {
        isManuallyLeft = true
        sdkRecoveryWatchdogJob?.cancel()
        reconnectJob?.cancel()
        audioLevelAggregationJob.cancel()
        audioLevelChannel.close()
        roomMutex.withLock {
            leaveRoomInternal(isManual = true)
        }
    }
}
