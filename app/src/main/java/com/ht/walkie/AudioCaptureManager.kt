package com.ht.walkie

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

interface AudioCaptureListener {
    fun onWaveform(waveform: ByteArray)
    fun onVisualizerActive(active: Boolean)
    fun onError(error: String)
}

private class DgcState {
    var envelope = 0.0f
    var gain = 1.0f
    val smoothedWave = FloatArray(64)
}

class AudioCaptureManager(
    private val context: Context,
    private val listener: AudioCaptureListener,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "AudioCaptureManager"
        private const val AUDIO_SAMPLE_RATE = 16000
        private const val WAVE_BUFFER_SIZE = 64
        private const val MIC_BUFFER_SIZE_SAMPLES = 512
        private const val DGC_TARGET_LEVEL = 0.28f
        private const val DGC_ATTACK_COEFF = 0.6f
        private const val DGC_RELEASE_COEFF = 0.05f
        private const val DGC_MIN_GAIN = 1.0f
        private const val DGC_MAX_GAIN = 14.0f
        private const val WAVEFORM_SMOOTHING_ALPHA = 0.45f
        private const val WAVEFORM_EMIT_INTERVAL_MS = 50L
        private const val MAX_ZERO_READS = 50
    }

    private val micRecordMutex = Mutex()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var recordingJob: Job? = null
    @Volatile private var isRecording = false
    private var audioRecord: AudioRecord? = null
    private val zeroWaveform = ByteArray(WAVE_BUFFER_SIZE)

    // Channel untuk mengirim waveform ke Main Thread
    private val waveformChannel = Channel<ByteArray>(
        capacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    init {
        // Konsumen channel berjalan di Main Thread
        scope.launch(Dispatchers.Main) {
            for (waveform in waveformChannel) {
                listener.onWaveform(waveform)
            }
        }
    }

    fun startMicAudioRecording() {
        scope.launch {
            micRecordMutex.withLock {
                if (isRecording) {
                    listener.onVisualizerActive(true)
                    return@withLock
                }
                if (recordingJob?.isActive == true) {
                    listener.onVisualizerActive(true)
                    return@withLock
                }
                recordingJob?.cancel()
                recordingJob = null
                listener.onVisualizerActive(true)

                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    listener.onVisualizerActive(false)
                    listener.onError(AppStrings.ERROR_MIC_NOT_GRANTED)
                    return@withLock
                }

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    startSyntheticVisualizerLoop()
                    return@withLock
                }

                try {
                    // Reuse existing AudioRecord untuk PTT responsif (skip create + start latency)
                    var record = audioRecord
                    if (record == null) {
                        val channelConfig = AudioFormat.CHANNEL_IN_MONO
                        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
                        val minBufferSize = AudioRecord.getMinBufferSize(AUDIO_SAMPLE_RATE, channelConfig, audioFormat)
                        val bufferSizeInBytes = maxOf(minBufferSize, MIC_BUFFER_SIZE_SAMPLES * 2)
                        record = AudioRecord(
                            MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            AUDIO_SAMPLE_RATE,
                            channelConfig,
                            audioFormat,
                            bufferSizeInBytes
                        )
                        audioRecord = record
                    }

                    if (record.state == AudioRecord.STATE_INITIALIZED) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            // [#11] setPreferredDevice butuh perangkat INPUT; communicationDevice adalah OUTPUT.
                            val inputDevice = audioManager?.communicationDevice?.let { findMatchingInputDevice(it) }
                            runCatching { record.setPreferredDevice(inputDevice) }
                                .onFailure { Log.w(TAG, "setPreferredDevice failed: ${it.message}") }
                        }
                        try {
                            record.startRecording()
                        } catch (e: Exception) {
                            // Restart gagal → recreate fresh
                            runCatching { record.release() }
                            audioRecord = null
                            throw e
                        }

                        val dgcState = DgcState()
                        val shortBuffer = ShortArray(MIC_BUFFER_SIZE_SAMPLES)
                        val bufferPool = arrayOf(ByteArray(WAVE_BUFFER_SIZE), ByteArray(WAVE_BUFFER_SIZE))
                        var bufferIndex = 0
                        var lastEmitTime = 0L
                        var consecutiveZeroReads = 0

                        recordingJob = scope.launch(Dispatchers.IO) {
                            isRecording = true
                            try {
                                while (isActive && record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                    val readSamples = record.read(shortBuffer, 0, shortBuffer.size)
                                    if (readSamples > 0) {
                                        var isZeroSample = true
                                        for (i in 0 until readSamples) {
                                            if (shortBuffer[i] != 0.toShort()) {
                                                isZeroSample = false
                                                break
                                            }
                                        }

                                        if (isZeroSample) {
                                            consecutiveZeroReads++
                                            if (consecutiveZeroReads > MAX_ZERO_READS) {
                                                waveformChannel.trySend(zeroWaveform)
                                                delay(20)
                                                continue
                                            }
                                        } else {
                                            consecutiveZeroReads = 0
                                        }

                                        val activeBuffer = bufferPool[bufferIndex]
                                        applyDgcAndSmoothing(shortBuffer, readSamples, activeBuffer, dgcState)
                                        val currentTime = System.currentTimeMillis()
                                        if (currentTime - lastEmitTime >= WAVEFORM_EMIT_INTERVAL_MS) {
                                            lastEmitTime = currentTime
                                            val bufferCopy = activeBuffer.clone()
                                            waveformChannel.trySend(bufferCopy)
                                        }
                                        bufferIndex = (bufferIndex + 1) % 2
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.e(TAG, "[AudioRecord] Recording loop failed", e)
                                FirebaseCrashlytics.getInstance().recordException(e)
                                listener.onError(AppStrings.ERROR_AUDIO_CAPTURE_FAILED)
                                startSyntheticVisualizerLoop()
                            } finally {
                                withContext(NonCancellable) {
                                    try {
                                        if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                            record.stop()
                                        }
                                        // Keep record alive untuk reuse — PTT down next time instant
                                        Unit
                                    } catch (e: Exception) {
                                        Log.e(TAG, "[AudioRecord] Stop failed: ${e.message}")
                                        if (e !is CancellationException) {
                                            FirebaseCrashlytics.getInstance().recordException(e)
                                        }
                                    }
                                    isRecording = false
                                }
                            }
                        }
                    } else {
                        runCatching { record.release() }
                        if (audioRecord == record) audioRecord = null
                        startSyntheticVisualizerLoop()
                    }
                } catch (_: Exception) {
                    startSyntheticVisualizerLoop()
                }
            }
        }
    }

    suspend fun stopAudioRecording() {
        micRecordMutex.withLock {
            recordingJob?.cancelAndJoin()
            recordingJob = null
            isRecording = false
            listener.onVisualizerActive(false)
        }
    }

    suspend fun release() {
        micRecordMutex.withLock {
            recordingJob?.cancelAndJoin()
            recordingJob = null
            isRecording = false
            runCatching {
                if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord?.stop()
                }
                audioRecord?.release()
            }
            audioRecord = null
            waveformChannel.close()
        }
    }

    private fun findMatchingInputDevice(output: AudioDeviceInfo): AudioDeviceInfo? {
        val inputs = audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS) ?: return null
        if (output.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            output.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        ) {
            return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        }
        return inputs.firstOrNull { it.type == output.type && (output.address.isBlank() || it.address == output.address) }
            ?: inputs.firstOrNull { it.type == output.type }
    }

    private fun startSyntheticVisualizerLoop() {
        recordingJob?.cancel()
        recordingJob = scope.launch(Dispatchers.Default) {
            isRecording = true
            try {
                var timeStep = 0.0
                val bufferPool = arrayOf(ByteArray(WAVE_BUFFER_SIZE), ByteArray(WAVE_BUFFER_SIZE))
                var bufferIndex = 0

                while (isActive) {
                    timeStep += 0.3
                    val activeBuffer = bufferPool[bufferIndex]

                    for (i in 0 until WAVE_BUFFER_SIZE) {
                        val baseValue = sin(timeStep + (i * 0.35)) * 80.0
                        val noise = Random.nextDouble(-15.0, 15.0)
                        val finalVal = (baseValue + noise).toInt()
                        activeBuffer[i] = finalVal.coerceIn(-128, 127).toByte()
                    }

                    val bufferCopy = activeBuffer.clone()
                    waveformChannel.trySend(bufferCopy)
                    bufferIndex = (bufferIndex + 1) % 2
                    delay(30)
                }
            } finally {
                isRecording = false
            }
        }
    }

    private fun applyDgcAndSmoothing(shortBuffer: ShortArray, readSamples: Int, outBuffer: ByteArray, dgcState: DgcState) {
        var sumSquares = 0.0
        for (i in 0 until readSamples) {
            val normalized = shortBuffer[i] / 32768.0
            sumSquares += normalized * normalized
        }
        val rms = sqrt(sumSquares / readSamples).toFloat().coerceAtLeast(0.0001f)
        val envelopeRate = if (rms > dgcState.envelope) DGC_ATTACK_COEFF else DGC_RELEASE_COEFF
        dgcState.envelope += envelopeRate * (rms - dgcState.envelope)

        val desiredGain = (DGC_TARGET_LEVEL / dgcState.envelope).coerceIn(DGC_MIN_GAIN, DGC_MAX_GAIN)
        dgcState.gain += 0.2f * (desiredGain - dgcState.gain)

        val samplesPerBucket = readSamples.toFloat() / WAVE_BUFFER_SIZE
        var sampleOffset = 0f
        for (i in 0 until WAVE_BUFFER_SIZE) {
            val startIndex = sampleOffset.toInt()
            val endIndex = ((i + 1) * samplesPerBucket).toInt().coerceAtMost(readSamples)
            var extremeSample = 0
            var extremeMagnitude = -1
            if (startIndex < endIndex && startIndex < readSamples) {
                for (j in startIndex until endIndex) {
                    val sample = shortBuffer[j].toInt()
                    val magnitude = abs(sample)
                    if (magnitude > extremeMagnitude) {
                        extremeMagnitude = magnitude
                        extremeSample = sample
                    }
                }
            }

            val gained = (extremeSample / 32768.0f) * dgcState.gain * 127f
            dgcState.smoothedWave[i] += WAVEFORM_SMOOTHING_ALPHA * (gained - dgcState.smoothedWave[i])
            outBuffer[i] = dgcState.smoothedWave[i].toInt().coerceIn(-128, 127).toByte()
            sampleOffset += samplesPerBucket
        }
    }
}