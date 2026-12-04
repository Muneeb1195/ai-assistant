package com.assistant.designsystem.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/**
 * Gemini-inspired animated Material You gradient glow strip across the top of
 * the assistant sheet. Reacts dynamically to live microphone amplitude
 * ([voiceLevel] 0..1) when listening, flows smoothly while thinking, and fades
 * out cleanly when idle to save battery and GPU frames.
 */
@Composable
fun AmbientGlowBar(
    active: Boolean,
    voiceLevel: Float,
    modifier: Modifier = Modifier,
) {
    val intensity by animateFloatAsState(
        targetValue = if (active) (0.55f + voiceLevel.coerceIn(0f, 1f) * 0.45f) else 0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 260f),
        label = "glow-intensity",
    )
    if (intensity <= 0.01f) return

    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val secondary = MaterialTheme.colorScheme.secondary

    val infinite = rememberInfiniteTransition(label = "ambient-glow")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "glow-phase",
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height((4f + 4f * intensity).dp),
    ) {
        val w = size.width
        val shift = w * phase
        val brush = Brush.linearGradient(
            colors = listOf(
                primary.copy(alpha = intensity),
                tertiary.copy(alpha = intensity),
                secondary.copy(alpha = intensity),
                primary.copy(alpha = intensity),
            ),
            start = Offset(shift - w, 0f),
            end = Offset(shift + w, 0f),
        )
        drawRect(brush = brush)
    }
}

/**
 * Five expressive pill bars that react to live microphone RMS ([voiceLevel])
 * while listening, pulse smoothly while thinking, and rest quietly when idle.
 */
@Composable
fun ReactiveVoiceBars(
    listening: Boolean,
    thinking: Boolean,
    voiceLevel: Float,
    modifier: Modifier = Modifier,
) {
    val active = listening || thinking
    val colors = listOf(
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.tertiary,
        MaterialTheme.colorScheme.secondary,
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.tertiary,
    )

    Row(
        modifier = modifier.height(26.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!active) {
            colors.forEach { color ->
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(6.dp)
                        .background(color.copy(alpha = 0.45f), RoundedCornerShape(50)),
                )
            }
        } else {
            val infinite = rememberInfiniteTransition(label = "voice-bars")
            val wavePhase by infinite.animateFloat(
                initialValue = 0f,
                targetValue = (2 * PI).toFloat(),
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = if (listening) 900 else 1300, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "bar-wave",
            )
            val weights = floatArrayOf(0.65f, 0.9f, 1.0f, 0.85f, 0.6f)
            colors.forEachIndexed { idx, color ->
                val wave = ((sin(wavePhase + idx * 0.9f) + 1f) * 0.5f)
                val targetFrac = if (listening) {
                    val energy = voiceLevel.coerceIn(0.08f, 1f)
                    (0.22f + energy * weights[idx] * (0.55f + 0.45f * wave)).coerceIn(0.2f, 1f)
                } else {
                    (0.28f + 0.58f * wave * weights[idx]).coerceIn(0.22f, 0.92f)
                }
                val smoothFrac by animateFloatAsState(
                    targetValue = targetFrac,
                    animationSpec = spring(dampingRatio = 0.6f, stiffness = 420f),
                    label = "bar-$idx",
                )
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height((6f + 18f * smoothFrac).dp)
                        .background(color, RoundedCornerShape(50)),
                )
            }
        }
    }
}
