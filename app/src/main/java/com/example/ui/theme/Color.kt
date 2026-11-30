package com.example.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

@Immutable
data class QuantSemanticColors(
    val isDark: Boolean,
    val emerald: Color,
    val emeraldContainer: Color,
    val onEmerald: Color,
    val onEmeraldContainer: Color,
    val amber: Color,
    val amberContainer: Color,
    val onAmberContainer: Color,
    val rose: Color,
    val roseContainer: Color,
    val onRose: Color,
    val onRoseContainer: Color,
    val userBubble: Color,
    val onUserBubble: Color,
    val assistantBubble: Color,
    val onAssistantBubble: Color
)

val DarkQuantSemanticColors = QuantSemanticColors(
    isDark = true,
    emerald = Color(0xFF4EDEA3),
    emeraldContainer = Color(0xFF0A3D2C),
    onEmerald = Color(0xFF003824),
    onEmeraldContainer = Color(0xFF9BF6CD),
    amber = Color(0xFFFBBF24),
    amberContainer = Color(0xFF3A2804),
    onAmberContainer = Color(0xFFFDE68A),
    rose = Color(0xFFFB7185),
    roseContainer = Color(0xFF3B0D18),
    onRose = Color(0xFF4C0519),
    onRoseContainer = Color(0xFFFFCBD4),
    userBubble = Color(0xFF1E293B),
    onUserBubble = Color(0xFFF1F5F9),
    assistantBubble = Color(0xFF151923),
    onAssistantBubble = Color(0xFFF1F3F8)
)

val LightQuantSemanticColors = QuantSemanticColors(
    isDark = false,
    emerald = Color(0xFF047857),
    emeraldContainer = Color(0xFFD1FAE5),
    onEmerald = Color(0xFFFFFFFF),
    onEmeraldContainer = Color(0xFF064E3B),
    amber = Color(0xFFB45309),
    amberContainer = Color(0xFFFEF3C7),
    onAmberContainer = Color(0xFF78350F),
    rose = Color(0xFFBE123C),
    roseContainer = Color(0xFFFFE4E6),
    onRose = Color(0xFFFFFFFF),
    onRoseContainer = Color(0xFF881337),
    userBubble = Color(0xFF0F172A),
    onUserBubble = Color(0xFFF8FAFC),
    assistantBubble = Color(0xFFFFFFFF),
    onAssistantBubble = Color(0xFF0F141F)
)

val QuantDarkColorScheme = darkColorScheme(
    primary = Color(0xFF4EDEA3),
    onPrimary = Color(0xFF003824),
    primaryContainer = Color(0xFF0B3F2D),
    onPrimaryContainer = Color(0xFF9BF6CD),
    secondary = Color(0xFF7DD3FC),
    onSecondary = Color(0xFF082F49),
    secondaryContainer = Color(0xFF0E354D),
    onSecondaryContainer = Color(0xFFBAE6FD),
    tertiary = Color(0xFFFB7185),
    onTertiary = Color(0xFF4C0519),
    tertiaryContainer = Color(0xFF3B0D18),
    onTertiaryContainer = Color(0xFFFFCBD4),
    background = Color(0xFF0B0D13),
    onBackground = Color(0xFFF1F3F8),
    surface = Color(0xFF0B0D13),
    onSurface = Color(0xFFF1F3F8),
    surfaceVariant = Color(0xFF232836),
    onSurfaceVariant = Color(0xFFC2C7D6),
    surfaceContainerLowest = Color(0xFF07090E),
    surfaceContainerLow = Color(0xFF12151E),
    surfaceContainer = Color(0xFF181C27),
    surfaceContainerHigh = Color(0xFF212634),
    surfaceContainerHighest = Color(0xFF2B3142),
    outline = Color(0xFF8D94A8),
    outlineVariant = Color(0xFF333A4D),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF540D15),
    onErrorContainer = Color(0xFFFFDAD6)
)

val QuantLightColorScheme = lightColorScheme(
    primary = Color(0xFF047857),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD1FAE5),
    onPrimaryContainer = Color(0xFF064E3B),
    secondary = Color(0xFF0369A1),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE0F2FE),
    onSecondaryContainer = Color(0xFF0C4A6E),
    tertiary = Color(0xFFBE123C),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFE4E6),
    onTertiaryContainer = Color(0xFF881337),
    background = Color(0xFFF4F6FA),
    onBackground = Color(0xFF0F141F),
    surface = Color(0xFFF4F6FA),
    onSurface = Color(0xFF0F141F),
    surfaceVariant = Color(0xFFE4EAF2),
    onSurfaceVariant = Color(0xFF3B4457),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFEDF1F7),
    surfaceContainer = Color(0xFFE4EAF2),
    surfaceContainerHigh = Color(0xFFD9E1EC),
    surfaceContainerHighest = Color(0xFFCFD8E6),
    outline = Color(0xFF636E85),
    outlineVariant = Color(0xFFBCC5D4),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002)
)
