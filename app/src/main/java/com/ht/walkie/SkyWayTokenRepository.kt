package com.ht.walkie

import android.content.Context
import android.util.Log
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.ntt.skyway.core.SkyWayContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class WorkerTokenResult(val token: String, val peerName: String)

class SkyWayTokenRepository(
    private val context: Context,
    private val idTokenProvider: suspend (forceRefresh: Boolean) -> String?
) {
    companion object {
        private const val TAG = "SkyWayTokenRepository"
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 30000L
        private const val MAX_RETRY_ATTEMPTS = 3
        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build()
        }
    }

    private val tokenMutex = Mutex()

    @Volatile
    var resolvedPeerName: String? = null
        private set

    @Volatile
    var isSkyWaySetup = false
        private set

    private var lastRoomId: String? = null

    suspend fun resetSkyWayContext() = tokenMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching { SkyWayContext.dispose() }
        }
        isSkyWaySetup = false
    }

    suspend fun fetchAndApplyRoomScopedToken(
        roomId: String,
        forceResetContext: Boolean = false
    ): Boolean = tokenMutex.withLock {
        var idToken = idTokenProvider(false)
        var fetchResult = idToken?.let { withContext(Dispatchers.IO) { fetchSkyWayTokenFromWorker(it, roomId) } }

        if (fetchResult == null) {
            idToken = idTokenProvider(true)
            fetchResult = idToken?.let { withContext(Dispatchers.IO) { fetchSkyWayTokenFromWorker(it, roomId) } }
        }

        if (fetchResult == null) return@withLock false

        resolvedPeerName = fetchResult.peerName
        lastRoomId = roomId

        if (forceResetContext) {
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(3000L) {
                    runCatching { SkyWayContext.dispose() }
                }
            }
            isSkyWaySetup = false
        }

        if (!isSkyWaySetup || !SkyWayContext.isSetup) {
            val setupSuccess = withContext(Dispatchers.IO) { SkyWayContext.setup(context, fetchResult.token) }
            isSkyWaySetup = setupSuccess && SkyWayContext.isSetup
            isSkyWaySetup
        } else {
            withContext(Dispatchers.IO) {
                SkyWayContext.updateAuthToken(fetchResult.token)
            }
            true
        }
    }

    suspend fun fetchAndApplyRoomScopedTokenWithRetry(roomId: String): Boolean {
        var attempt = 0
        var backoffMs = INITIAL_BACKOFF_MS

        while (attempt < MAX_RETRY_ATTEMPTS) {
            attempt++
            try {
                if (fetchAndApplyRoomScopedToken(roomId)) return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Token refresh attempt $attempt failed: ${e.message}", e)
                FirebaseCrashlytics.getInstance().recordException(e)
            }

            if (attempt < MAX_RETRY_ATTEMPTS) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }

        return false
    }

    fun setTokenRefreshHandler(handler: () -> Unit) {
        SkyWayContext.onTokenRefreshingNeededHandler = handler
    }

    fun setContextLifecycleHandlers(
        onReconnectStart: () -> Unit,
        onReconnectSuccess: () -> Unit,
        onFatalError: (String) -> Unit
    ) {
        SkyWayContext.onReconnectStartHandler = {
            Log.i(TAG, "SkyWayContext.onReconnectStartHandler triggered")
            onReconnectStart()
        }
        SkyWayContext.onReconnectSuccessHandler = {
            Log.i(TAG, "SkyWayContext.onReconnectSuccessHandler triggered")
            onReconnectSuccess()
        }
        SkyWayContext.onErrorHandler = { error ->
            val msg = error.toString()
            Log.e(TAG, "SkyWayContext.onErrorHandler triggered: $msg")
            isSkyWaySetup = false
            onFatalError(msg)
        }
    }

    private fun fetchSkyWayTokenFromWorker(idToken: String, roomId: String): WorkerTokenResult? {
        return try {
            val url = BuildConfig.WORKER_URL
            val jsonBody = JSONObject().put("roomId", roomId).toString()
            val body = jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType())
            val request = Request.Builder()
                .url(url)
                .post(body)
                .addHeader("Authorization", "Bearer $idToken")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val responseData = response.body?.string() ?: return null
                val json = JSONObject(responseData)
                val token = json.optString("token", "")
                val peerName = json.optString("peerName", "")
                if (token.isEmpty() || peerName.isEmpty()) return null
                WorkerTokenResult(token, peerName)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch token from worker: ${e.message}")
            if (e !is kotlinx.coroutines.CancellationException) {
                FirebaseCrashlytics.getInstance().recordException(e)
            }
            null
        }
    }
}