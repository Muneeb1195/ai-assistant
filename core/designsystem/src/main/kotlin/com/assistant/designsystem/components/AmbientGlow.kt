package com.assistant.designsystem.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.assistant.designsystem.icons.AssistantIcons
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val GeminiBlue = Color(0xFF4285F4)
private val GeminiViolet = Color(0xFF9B72CB)
private val GeminiCoral = Color(0xFFD96570)

/**
 * Draws a smooth, animated Gemini-inspired 4-color iridescent gradient border
 * along the exact [cornerRadius] rounded contour of a card or floating pill.
 *
 * Replaces the old flat 4dp top bar (which clipped awkwardly against rounded
 * corners) with a true perimeter glow that reacts to live mic [voiceLevel].
 */
fun Modifier.geminiGlowBorder(
    active: Boolean,
    voiceLevel: Float,
    cornerRadius: Dp = 32.dp,
): Modifier = composed {
    val intensity by animateFloatAsState(
        targetValue = if (active) (0.65f + voiceLevel.coerceIn(0f, 1f) * 0.35f) else 0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 260f),
        label = "gemini-glow-intensity",
    )
    if (intensity <= 0.01f) return@composed this

    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary

    val infinite = rememberInfiniteTransition(label = "gemini-glow")
    val angle by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "gemini-glow-angle",
    )

    drawWithContent {
        drawContent()
        val cr = CornerRadius(cornerRadius.toPx(), cornerRadius.toPx())
        val cx = size.width / 2f
        val cy = size.height / 2f
        val radius = maxOf(size.width, size.height) * 0.7f
        val dx = cos(angle) * radius
        val dy = sin(angle) * radius

        val brush = Brush.linearGradient(
            colors = listOf(
                GeminiBlue.copy(alpha = intensity),
                GeminiViolet.copy(alpha = intensity),
                GeminiCoral.copy(alpha = intensity),
                primary.copy(alpha = intensity),
                tertiary.copy(alpha = intensity),
                GeminiBlue.copy(alpha = intensity),
            ),
            start = Offset(cx - dx, cy - dy),
            end = Offset(cx + dx, cy + dy),
        )

        // Soft outer halo stroke
        val haloWidth = (5f + 4f * voiceLevel.coerceIn(0f, 1f)).dp.toPx()
        drawRoundRect(
            brush = brush,
            topLeft = Offset(haloWidth / 2f, haloWidth / 2f),
            size = Size(size.width - haloWidth, size.height - haloWidth),
            cornerRadius = cr,
            alpha = 0.28f * intensity,
            style = Stroke(width = haloWidth),
        )

        // Crisp inner iridescent rim
        val strokeWidth = (2.2f + 1.4f * voiceLevel.coerceIn(0f, 1f)).dp.toPx()
        drawRoundRect(
            brush = brush,
            topLeft = Offset(strokeWidth / 2f, strokeWidth / 2f),
            size = Size(size.width - strokeWidth, size.height - strokeWidth),
            cornerRadius = cr,
            alpha = 0.95f * intensity,
            style = Stroke(width = strokeWidth),
        )
    }
}

/**
 * Living animated Gemini-style 4-point sparkle orb.
 * Scales smoothly with [voiceLevel] while listening and rotates gently while thinking.
 */
@Composable
fun GeminiSparkleOrb(
    active: Boolean,
    voiceLevel: Float = 0f,
    size: Dp = 44.dp,
    modifier: Modifier = Modifier,
) {
    val scale by animateFloatAsState(
        targetValue = if (active) (1.0f + voiceLevel.coerceIn(0f, 1f) * 0.16f) else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 320f),
        label = "sparkle-scale",
    )

    val rotation = if (active) {
        val infinite = rememberInfiniteTransition(label = "sparkle-spin")
        val deg by infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 4800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "sparkle-deg",
        )
        deg
    } else 0f

    val bgBrush = Brush.linearGradient(
        colors = listOf(
            GeminiBlue.copy(alpha = 0.22f),
            GeminiViolet.copy(alpha = 0.26f),
            GeminiCoral.copy(alpha = 0.20f),
        ),
    )

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .background(bgBrush, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = AssistantIcons.Sparkles,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .size(size * 0.54f)
                .graphicsLayer { rotationZ = rotation },
        )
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
        GeminiBlue,
        GeminiViolet,
        GeminiCoral,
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
