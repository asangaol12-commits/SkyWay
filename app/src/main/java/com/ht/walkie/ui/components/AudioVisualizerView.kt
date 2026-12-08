package com.ht.walkie.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.sin
import com.ht.walkie.ui.theme.CyberAccent
import com.ht.walkie.ui.theme.CyberBg
import com.ht.walkie.ui.theme.CyberPrimary

private const val DEFAULT_WAVE_SIZE = 64

@Composable
fun AudioVisualizer(
    waveform: ByteArray,
    modifier: Modifier = Modifier,
    audioLevel: Float = 0f,
    glowColor: Color = CyberPrimary,
    accentColor: Color = CyberAccent
) {
    val smoothedBytesState = remember { mutableStateOf(FloatArray(DEFAULT_WAVE_SIZE)) }
    val latestAudioLevel by rememberUpdatedState(audioLevel)

    LaunchedEffect(waveform) {
        if (waveform.isNotEmpty()) {
            val current = smoothedBytesState.value
            val next = if (current.size != waveform.size) {
                FloatArray(waveform.size)
            } else {
                current.copyOf()
            }

            val smoothingFactor = 0.75f
            val limit = minOf(waveform.size, next.size)
            for (i in 0 until limit) {
                next[i] += smoothingFactor * (waveform[i] - next[i])
            }
            smoothedBytesState.value = next
        } else {
            var phase = 0.0
            while (isActive) {
                val clampedLevel = latestAudioLevel.coerceIn(0f, 1f)
                val current = smoothedBytesState.value
                val next = current.copyOf()
                val amplitude = clampedLevel * 110f
                val smoothingFactor = 0.45f
                for (i in next.indices) {
                    val targetVal = if (clampedLevel > 0.01f) {
                        (sin(phase + i * 0.35) * amplitude).toFloat()
                    } else {
                        0f
                    }
                    next[i] += smoothingFactor * (targetVal - next[i])
                }
                smoothedBytesState.value = next
                if (clampedLevel <= 0.01f && next.all { kotlin.math.abs(it) < 0.5f }) {
                    // Diam hemat CPU saat hening, tunggu hingga audioLevel naik lagi
                    while (isActive && latestAudioLevel.coerceIn(0f, 1f) <= 0.01f) {
                        delay(50L)
                    }
                    continue
                }
                phase += 0.35
                delay(16L)
            }
        }
    }

    val smoothedBytes = smoothedBytesState.value

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(60.dp)
    ) {
        val count = smoothedBytes.size
        if (count < 2 || size.width <= 0 || size.height <= 0) return@Canvas

        val halfHeight = size.height / 2f
        val sliceWidth = size.width / (count - 1)

        val wavePath = Path()
        val fillPath = Path()

        wavePath.reset()
        fillPath.reset()

        var prevX = 0f
        var prevY = halfHeight + (smoothedBytes[0] / 128f) * halfHeight

        wavePath.moveTo(prevX, prevY)
        fillPath.moveTo(prevX, size.height)
        fillPath.lineTo(prevX, prevY)

        for (i in 1 until count) {
            val currentX = i * sliceWidth
            val currentY = halfHeight + (smoothedBytes[i] / 128f) * halfHeight
            val midX = (prevX + currentX) / 2f
            val midY = (prevY + currentY) / 2f

            wavePath.quadraticTo(prevX, prevY, midX, midY)
            fillPath.quadraticTo(prevX, prevY, midX, midY)

            prevX = currentX
            prevY = currentY
        }

        wavePath.lineTo(prevX, prevY)
        fillPath.lineTo(prevX, prevY)
        fillPath.lineTo(size.width, size.height)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(
                    accentColor.copy(alpha = 0.2f),
                    CyberBg.copy(alpha = 0f)
                )
            )
        )

        drawPath(
            path = wavePath,
            color = glowColor.copy(alpha = 0.35f),
            style = Stroke(width = 14f)
        )

        drawPath(
            path = wavePath,
            brush = Brush.horizontalGradient(
                colors = listOf(glowColor, accentColor, glowColor)
            ),
            style = Stroke(width = 5f)
        )
    }
}
