package com.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.assistant.designsystem.components.GeminiSparkleOrb
import com.assistant.designsystem.icons.AssistantIcons

/**
 * Gemini-inspired empty-state hero with sparkle orb, 2×2 M3E bento prompt grid,
 * and quick link to AI Models & Backends.
 */
@Composable
internal fun HomeEmptyHero(
    listening: Boolean,
    voiceLevel: Float,
    onQuickPrompt: (String) -> Unit,
    onOpenModels: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val gradientTextStyle = MaterialTheme.typography.displaySmall.copy(
        brush = Brush.linearGradient(
            colors = listOf(
                Color(0xFF4285F4),
                Color(0xFF9B72CB),
                Color(0xFFD96570),
            )
        )
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        GeminiSparkleOrb(
            active = listening,
            voiceLevel = voiceLevel,
            size = 56.dp,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = "Hello,\nhow can I help?",
            style = gradientTextStyle,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Instant offline actions · Gemini Nano, GPU, or BYO AI",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(22.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BentoActionCard(
                title = "Alarms & Timers",
                example = "“Wake me at 7am”",
                icon = AssistantIcons.Alarm,
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                iconBg = MaterialTheme.colorScheme.primary,
                iconTint = MaterialTheme.colorScheme.onPrimary,
                onClick = { onQuickPrompt("Wake me around 7am") },
                modifier = Modifier.weight(1f),
            )
            BentoActionCard(
                title = "Weather",
                example = "“How's the weather?”",
                icon = AssistantIcons.Weather,
                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                iconBg = MaterialTheme.colorScheme.secondary,
                iconTint = MaterialTheme.colorScheme.onSecondary,
                onClick = { onQuickPrompt("How's the weather looking?") },
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BentoActionCard(
                title = "Math & Units",
                example = "“15 km to miles”",
                icon = AssistantIcons.Calculate,
                containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.68f),
                iconBg = MaterialTheme.colorScheme.tertiary,
                iconTint = MaterialTheme.colorScheme.onTertiary,
                onClick = { onQuickPrompt("How many miles is 15 km?") },
                modifier = Modifier.weight(1f),
            )
            BentoActionCard(
                title = "Quick Actions",
                example = "“Flip a coin”",
                icon = AssistantIcons.Bolt,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                iconBg = MaterialTheme.colorScheme.primaryContainer,
                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                onClick = { onQuickPrompt("Flip a coin") },
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(Modifier.height(14.dp))
        Surface(
            onClick = onOpenModels,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    AssistantIcons.Memory,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "AI Models & Backends",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Gemini Nano (AICore), local GPU .litertlm, or BYO API",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    AssistantIcons.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun BentoActionCard(
    title: String,
    example: String,
    icon: ImageVector,
    containerColor: Color,
    iconBg: Color,
    iconTint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        color = containerColor,
        shape = RoundedCornerShape(26.dp),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                color = iconBg,
                shape = CircleShape,
                modifier = Modifier.size(38.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = example,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
