package com.assistant.designsystem.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/*
 * The assistant spends most of its life on top of another app, so the palette
 * is deliberately quiet. A saturated accent reserved for the one thing the user
 * is meant to read: what the assistant understood.
 */
private val AssistantBlue = Color(0xFF7FB3FF)
private val AssistantBlueDark = Color(0xFF3B82F6)
private val Ink = Color(0xFF0B1220)
private val InkLight = Color(0xFF10151F)

private val DarkScheme = darkColorScheme(
    primary = AssistantBlue,
    onPrimary = Ink,
    surface = InkLight,
    onSurface = Color(0xFFE6EAF2),
    surfaceVariant = Color(0xFF1C2430),
    onSurfaceVariant = Color(0xFFAEB8C8),
    error = Color(0xFFFF8A80),
)

private val LightScheme = lightColorScheme(
    primary = AssistantBlueDark,
    onPrimary = Color.White,
    surface = Color(0xFFFDFCFF),
    onSurface = Ink,
    surfaceVariant = Color(0xFFE8EDF6),
    onSurfaceVariant = Color(0xFF4A5568),
    error = Color(0xFFB3261E),
)

/**
 * One size larger than Material's default on the body styles, because this UI is
 * read out loud and often at arm's length on a phone stand in a kitchen.
 */
private val AssistantTypography = Typography(
    displaySmall = TextStyle(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.Medium),
    headlineSmall = TextStyle(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Medium),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 18.sp, lineHeight = 26.sp),
    bodyMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AssistantTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    // Material 3 Expressive (material3 1.5.0-beta01, pinned ahead of the BOM in
    // libs.versions.toml). `MaterialExpressiveTheme` is `MaterialTheme` plus the
    // expressive motion scheme, so the whole app — both screens, every button
    // and indicator below it — moves with spring physics by default. The motion
    // is the theme's; the larger body styles stay ours (read at arm's length).
    //
    // The palette is Material You dynamic color: on Android 12+ the scheme is
    // built from the user's wallpaper, so the app follows the phone instead of
    // imposing its own blue. The fixed AssistantBlue schemes below are the
    // fallback for devices without dynamic color (unreachable while minSdk is
    // 33, kept so the theme still compiles if that ever changes). Both screens
    // use only theme roles, so this one swap recolours the whole app.
    val colorScheme = when {
        dynamicColor -> if (darkTheme) dynamicDarkColorScheme(LocalContext.current)
            else dynamicLightColorScheme(LocalContext.current)
        darkTheme -> DarkScheme
        else -> LightScheme
    }
    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        motionScheme = MotionScheme.expressive(),
        typography = AssistantTypography,
        content = content,
    )
}
