package com.assistant.voiceinteraction.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.assistant.designsystem.components.AmbientGlowBar
import com.assistant.designsystem.components.AssistantActionCard
import com.assistant.designsystem.components.ClarificationChipsRow
import com.assistant.designsystem.components.ExpressivePromptBar
import com.assistant.designsystem.components.MarkdownText
import com.assistant.designsystem.icons.AssistantIcons
import com.assistant.designsystem.theme.AssistantTheme

/**
 * Gemini-inspired Material 3 Expressive assist overlay.
 *
 * Features a morphing edge-to-edge bottom sheet with animated Material You
 * ambient glow reacting to live microphone RMS, rich native action cards,
 * tappable clarification chips, and live streaming markdown replies.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AssistantSessionScreen(
    state: AssistantUiState,
    onMic: () -> Unit,
    onSubmit: (String) -> Unit,
    onStop: () -> Unit = {},
    onSpeak: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    AssistantTheme {
        var draft by remember { mutableStateOf("") }
        val isActive = state.status == AssistantStatus.Listening ||
            state.status == AssistantStatus.Thinking ||
            state.status == AssistantStatus.Replying

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f),
                        )
                    )
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 4.dp,
                shadowElevation = 16.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .animateContentSize(
                        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                    ),
            ) {
                Column(modifier = Modifier.navigationBarsPadding()) {
                    // Animated Gemini-style ambient top glow reacting to mic amplitude
                    AmbientGlowBar(
                        active = isActive,
                        voiceLevel = state.voiceLevel,
                        modifier = Modifier.clip(RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)),
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                    ) {
                        OverlayHeader(
                            status = state.status,
                            engineLabel = state.activeEngineLabel,
                            onDismiss = onDismiss,
                        )

                        Spacer(Modifier.height(12.dp))

                        if (state.exchanges.isEmpty()) {
                            OverlayEmptyPrompt(
                                partial = state.partial,
                                listening = state.listening,
                                asrAvailable = state.asrAvailable,
                                onQuickPrompt = onSubmit,
                            )
                        } else {
                            OverlayTranscript(
                                exchanges = state.exchanges,
                                loadingNotice = state.loadingNotice,
                                showDeveloperTraces = state.showDeveloperTraces,
                                onSelectSuggestion = onSubmit,
                                onSpeak = onSpeak,
                            )
                        }

                        Spacer(Modifier.height(14.dp))

                        ExpressivePromptBar(
                            draft = draft,
                            onDraftChange = { draft = it },
                            placeholder = state.partial.ifBlank {
                                if (state.listening) "Listening…" else "Ask Assistant"
                            },
                            listening = state.listening,
                            thinking = state.status == AssistantStatus.Thinking ||
                                state.status == AssistantStatus.Replying,
                            voiceLevel = state.voiceLevel,
                            onMic = onMic,
                            onSend = {
                                val text = draft.trim()
                                if (text.isNotEmpty()) {
                                    draft = ""
                                    onSubmit(text)
                                }
                            },
                            onStop = onStop,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayHeader(
    status: AssistantStatus,
    engineLabel: String,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = CircleShape,
            modifier = Modifier.size(34.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = AssistantIcons.Sparkles,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = when (status) {
                    AssistantStatus.Listening -> "Listening"
                    AssistantStatus.Thinking -> "Thinking"
                    AssistantStatus.Replying -> "Responding"
                    AssistantStatus.Idle -> "Assistant"
                },
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(50),
        ) {
            Text(
                text = engineLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        Spacer(Modifier.width(4.dp))
        IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
            Icon(
                AssistantIcons.Close,
                contentDescription = "Close",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun OverlayEmptyPrompt(
    partial: String,
    listening: Boolean,
    asrAvailable: Boolean,
    onQuickPrompt: (String) -> Unit,
) {
    val quickActions = remember {
        listOf(
            "Set alarm for 7am",
            "What's the weather?",
            "15% of 240",
            "Convert 10 km to miles",
            "Flip a coin",
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = when {
                partial.isNotBlank() -> partial
                listening -> "Go ahead, I'm listening…"
                !asrAvailable -> "Type anything below"
                else -> "How can I help?"
            },
            style = MaterialTheme.typography.headlineSmall,
            color = if (partial.isNotBlank()) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(end = 8.dp),
        ) {
            items(quickActions) { chip ->
                AssistChip(
                    onClick = { onQuickPrompt(chip) },
                    label = { Text(chip, style = MaterialTheme.typography.labelLarge) },
                    shape = RoundedCornerShape(50),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun OverlayTranscript(
    exchanges: List<Exchange>,
    loadingNotice: String?,
    showDeveloperTraces: Boolean,
    onSelectSuggestion: (String) -> Unit,
    onSpeak: (String) -> Unit,
) {
    val listState = rememberLazyListState()
    val lastReplyLen = exchanges.lastOrNull()?.reply?.length ?: 0

    LaunchedEffect(exchanges.size, lastReplyLen) {
        if (exchanges.isNotEmpty()) {
            listState.animateScrollToItem(exchanges.lastIndex)
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 360.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items(exchanges, key = { it.id }) { exchange ->
            ExchangeItem(
                exchange = exchange,
                loadingNotice = if (exchange.id == exchanges.lastOrNull()?.id) loadingNotice else null,
                showDeveloperTraces = showDeveloperTraces,
                onSelectSuggestion = onSelectSuggestion,
                onSpeak = onSpeak,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExchangeItem(
    exchange: Exchange,
    loadingNotice: String?,
    showDeveloperTraces: Boolean,
    onSelectSuggestion: (String) -> Unit,
    onSpeak: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // User prompt pill (right-aligned, Gemini style)
        if (exchange.utterance.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(
                        topStart = 22.dp,
                        topEnd = 6.dp,
                        bottomStart = 22.dp,
                        bottomEnd = 22.dp,
                    ),
                ) {
                    Text(
                        text = exchange.utterance,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
        }

        // Loading / prefilling indicator
        if (exchange.isStreaming && exchange.reply.isBlank()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(vertical = 4.dp),
            ) {
                LoadingIndicator(modifier = Modifier.size(28.dp))
                Text(
                    text = loadingNotice ?: "Thinking…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Rich Tier 0 Action Card OR Streaming Markdown Chat Reply
        val card = exchange.card
        if (card != null) {
            AssistantActionCard(card = card)
        } else if (exchange.reply.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                MarkdownText(markdown = exchange.reply)

                if (exchange.suggestions.isNotEmpty()) {
                    ClarificationChipsRow(
                        suggestions = exchange.suggestions,
                        onSelect = onSelectSuggestion,
                    )
                }

                if (!exchange.isStreaming && exchange.outcomeKind == OutcomeKind.Chat) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            onClick = { clipboard.setText(AnnotatedString(exchange.reply)) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                AssistantIcons.Copy,
                                contentDescription = "Copy",
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = { onSpeak(exchange.reply) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                AssistantIcons.VolumeUp,
                                contentDescription = "Read aloud",
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (exchange.modelLabel.isNotBlank()) {
                            Text(
                                text = exchange.modelLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        if (showDeveloperTraces && exchange.trace.isNotBlank()) {
            Text(
                text = exchange.trace,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
            )
        }
    }
}
