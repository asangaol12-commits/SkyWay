package com.ht.walkie.ui.components

import androidx.compose.animation.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ht.walkie.ui.theme.CyberGreen
import com.ht.walkie.ui.theme.CyberPrimary
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

fun Modifier.hyprlandBorder(
    cornerRadius: Dp = 16.dp,
    borderWidth: Dp = 1.5.dp
): Modifier = this then HyprlandBorderElement(cornerRadius, borderWidth)

private data class HyprlandBorderElement(
    val cornerRadius: Dp,
    val borderWidth: Dp
) : ModifierNodeElement<HyprlandBorderNode>() {

    override fun create(): HyprlandBorderNode = HyprlandBorderNode(cornerRadius, borderWidth)

    override fun update(node: HyprlandBorderNode) {
        node.cornerRadius = cornerRadius
        node.borderWidth = borderWidth
    }
}

private class HyprlandBorderNode(
    var cornerRadius: Dp,
    var borderWidth: Dp
) : Modifier.Node(), DrawModifierNode {

    private val colorAnimatable = Animatable(CyberPrimary)
    private var animationJob: Job? = null

    override fun onAttach() {
        super.onAttach()
        animationJob = coroutineScope.launch {
            colorAnimatable.animateTo(
                targetValue = CyberGreen,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 3000, easing = LinearEasing),
                    repeatMode = RepeatMode.Reverse
                )
            )
        }
    }
    
    override fun onDetach() {
        animationJob?.cancel()
        super.onDetach()
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        drawRoundRect(
            color = colorAnimatable.value,
            cornerRadius = CornerRadius(cornerRadius.toPx()),
            style = Stroke(width = borderWidth.toPx())
        )
    }
}
