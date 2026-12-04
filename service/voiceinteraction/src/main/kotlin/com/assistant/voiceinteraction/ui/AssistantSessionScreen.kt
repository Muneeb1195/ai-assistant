package com.assistant.voiceinteraction.ui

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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.assistant.designsystem.theme.AssistantTheme

/**
 * The assistant surface the user sees after a gesture.
 *
 * Two things about this screen are deliberate:
 *
 * **The typed field is not a fallback, it's a first-class input.** Speech
 * recognition fails — no offline model, background noise, an unusual name. A
 * field that is always there makes the assistant usable on a plane and makes the
 * whole command loop testable without whispering at a phone.
 *
 * **The trace line is always visible.** Which rule fired, at what confidence,
 * with which slots, is the difference between a wrongly understood command being
 * a mystery and it being diagnosable in one glance. It's also the cheapest
 * possible substitute for the Tier 1/2 model result badges that arrive in Phase 3.
 */
@Composable
fun AssistantSessionScreen(
    state: AssistantUiState,
    onMic: () -> Unit,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AssistantTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f)),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 3.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .navigationBarsPadding(),
                ) {
                    Header(onDismiss = onDismiss, status = state.status)
                    Spacer(Modifier.height(12.dp))

                    if (state.exchanges.isEmpty()) {
                        EmptyHint(asrAvailable = state.asrAvailable)
                    } else {
                        Transcript(exchanges = state.exchanges)
                    }

                    Spacer(Modifier.height(12.dp))
                    CommandBar(
                        state = state,
                        onMic = onMic,
                        onSubmit = onSubmit,
                    )
                }
            }
        }
    }
}

@Composable
private fun Header(onDismiss: () -> Unit, status: AssistantStatus) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        MicOrb(listening = status == AssistantStatus.Listening, active = status != AssistantStatus.Idle)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = when (status) {
                    AssistantStatus.Idle -> "Ready"
                    AssistantStatus.Listening -> "Listening…"
                    AssistantStatus.Thinking -> "Thinking…"
                    AssistantStatus.Replying -> "Assistant"
                },
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "On-device · Tier 0 · FunctionGemma · Gemma 3",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onDismiss) {
            Icon(Icons.Default.Close, contentDescription = "Close")
        }
    }
}

/** Pulses only while actually listening, so a stuck recogniser is visibly stuck. */
@Composable
private fun MicOrb(listening: Boolean, active: Boolean) {
    // Expressive springs cannot live inside infiniteRepeatable (it only takes
    // duration-based specs — the compiler rejects spring there), so the motion
    // is split honestly: a springy scale that overshoots and settles whenever
    // listening toggles, plus a gentle infinite breath while listening.
    val scale by animateFloatAsState(
        targetValue = if (listening) 1.18f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 220f),
        label = "orb-scale",
    )
    val transition = rememberInfiniteTransition(label = "orb")
    val breath by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (listening) 0.82f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "orb-breath",
    )

    Box(
        modifier = Modifier
            .size(44.dp)
            .alpha(if (active) 1f else 0.55f)
            .background(MaterialTheme.colorScheme.primary, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Box(modifier = Modifier.size((20 * scale).dp)) {
            Icon(
                Icons.Default.Mic,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(breath),
            )
        }
    }
}

@Composable
private fun EmptyHint(asrAvailable: Boolean) {
    Text(
        text = buildString {
            append("Try “set an alarm for 7am”, “text mom I'm on my way”,\n")
            append("“play some music”, “turn off wifi”")
            if (!asrAvailable) append("\n\nNo speech recogniser on this device — type below.")
        },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Transcript(exchanges: List<Exchange>) {
    val listState = rememberLazyListState()
    // A new reply that lands below the fold is a reply the user never sees.
    // The state object was created for this from the start but nothing ever
    // drove it, so multi-turn conversations silently scrolled out of view.
    LaunchedEffect(exchanges.size) {
        if (exchanges.isNotEmpty()) listState.animateScrollToItem(exchanges.lastIndex)
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.heightIn(max = 300.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(exchanges) { exchange ->
            ExchangeCard(exchange)
        }
    }
}

@Composable
private fun ExchangeCard(exchange: Exchange) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (exchange.utterance.isNotBlank()) {
            Text(
                text = exchange.utterance,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.End,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (exchange.reply.isNotBlank()) {
            Text(
                text = exchange.reply,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            text = exchange.trace,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Five vertical bars in the wallpaper palette (`primary`, `secondary`,
 * `tertiary`, cycling). Each bar owns its own infinite transition with a
 * staggered duration, so the motion reads as a wave rather than a pulse.
 * The two branches are deliberate: toggling `active` disposes the transitions
 * instead of freezing them mid-frame, so a resting bar is truly still and
 * costs no recompositions.
 */
@Composable
private fun WaveformBars(active: Boolean) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.height(24.dp),
    ) {
        if (active) {
            repeat(5) { i -> AnimatedBar(i) }
        } else {
            repeat(5) { i -> RestingBar(i) }
        }
    }
}

@Composable
private fun AnimatedBar(i: Int) {
    val transition = rememberInfiniteTransition(label = "wave-$i")
    val frac by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 520 + i * 90),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "bar",
    )
    BarBox(frac = frac, i = i)
}

@Composable
private fun RestingBar(i: Int) {
    BarBox(frac = 0.28f, i = i)
}

@Composable
private fun BarBox(frac: Float, i: Int) {
    val colors = listOf(
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.secondary,
        MaterialTheme.colorScheme.tertiary,
    )
    Box(
        modifier = Modifier
            .width(4.dp)
            .height((6 + 18 * frac).dp)
            .background(colors[i % colors.size], RoundedCornerShape(2.dp)),
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CommandBar(
    state: AssistantUiState,
    onMic: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var draft by remember { mutableStateOf("") }

    Row(verticalAlignment = Alignment.CenterVertically) {
        // The voice signature: five bars in the wallpaper palette that dance
        // while the assistant listens or thinks and rest as dots otherwise.
        // It is always present (like the mark it echoes) so the row never
        // jumps when a turn starts — only the motion changes.
        WaveformBars(
            active = state.status == AssistantStatus.Listening ||
                state.status == AssistantStatus.Thinking,
        )
        Spacer(Modifier.width(8.dp))

        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            modifier = Modifier.weight(1f),
            placeholder = {
                Text(
                    state.partial.ifBlank {
                        if (state.listening) "Listening…" else "Type a command"
                    },
                )
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = {
                onSubmit(draft)
                draft = ""
            }),
            maxLines = 3,
        )

        Spacer(Modifier.width(8.dp))

        if (draft.isBlank()) {
            FilledIconButton(onClick = onMic, shapes = IconButtonDefaults.shapes()) {
                Icon(Icons.Default.Mic, contentDescription = "Speak")
            }
        } else {
            FilledIconButton(onClick = {
                onSubmit(draft)
                draft = ""
            }, shapes = IconButtonDefaults.shapes()) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
            }
        }
    }
}

