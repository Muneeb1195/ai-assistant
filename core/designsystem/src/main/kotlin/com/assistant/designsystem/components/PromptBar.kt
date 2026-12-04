package com.assistant.designsystem.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.assistant.designsystem.icons.AssistantIcons

/**
 * Gemini-style floating pill prompt bar built with Material 3 Expressive shapes.
 * Seamlessly morphs its primary action between Mic (voice), Send (typed), and Stop (streaming).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExpressivePromptBar(
    draft: String,
    onDraftChange: (String) -> Unit,
    placeholder: String,
    listening: Boolean,
    thinking: Boolean,
    voiceLevel: Float,
    onMic: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(32.dp),
        tonalElevation = 2.dp,
        modifier = modifier
            .fillMaxWidth()
            .geminiGlowBorder(
                active = listening || thinking,
                voiceLevel = voiceLevel,
                cornerRadius = 32.dp,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ReactiveVoiceBars(
                listening = listening,
                thinking = thinking,
                voiceLevel = voiceLevel,
            )
            Spacer(Modifier.width(12.dp))

            BasicTextField(
                value = draft,
                onValueChange = onDraftChange,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 36.dp)
                    .padding(vertical = 8.dp),
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    if (draft.isNotBlank()) onSend()
                }),
                decorationBox = { inner ->
                    if (draft.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    inner()
                },
            )

            Spacer(Modifier.width(8.dp))

            when {
                thinking -> {
                    FilledIconButton(
                        onClick = onStop,
                        shapes = IconButtonDefaults.shapes(),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            AssistantIcons.Stop,
                            contentDescription = "Stop generating",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                draft.isNotBlank() -> {
                    FilledIconButton(
                        onClick = onSend,
                        shapes = IconButtonDefaults.shapes(),
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            AssistantIcons.Send,
                            contentDescription = "Send",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                else -> {
                    FilledIconButton(
                        onClick = onMic,
                        shapes = IconButtonDefaults.shapes(),
                        colors = if (listening) {
                            IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.tertiary,
                                contentColor = MaterialTheme.colorScheme.onTertiary,
                            )
                        } else {
                            IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            )
                        },
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            AssistantIcons.Mic,
                            contentDescription = if (listening) "Stop listening" else "Speak",
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        }
    }
}
