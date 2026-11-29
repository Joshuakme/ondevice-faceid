package dev.localml.faceid.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Brand palette: near-black surfaces with a gold accent (fintech look). */
object Palette {
    val Gold = Color(0xFFF0B90B)
    val GoldDim = Color(0xFFC99A06)
    val Ink = Color(0xFF0B0E11)
    val Surface = Color(0xFF181A20)
    val SurfaceHigh = Color(0xFF2B3139)
    val TextPrimary = Color(0xFFEAECEF)
    val TextSecondary = Color(0xFF9AA1AC)
    val Success = Color(0xFF0ECB81)
    val Danger = Color(0xFFF6465D)
}

private val DarkColors = darkColorScheme(
    primary = Palette.Gold,
    onPrimary = Palette.Ink,
    primaryContainer = Palette.GoldDim,
    onPrimaryContainer = Palette.Ink,
    secondary = Palette.Gold,
    onSecondary = Palette.Ink,
    background = Palette.Ink,
    onBackground = Palette.TextPrimary,
    surface = Palette.Surface,
    onSurface = Palette.TextPrimary,
    surfaceVariant = Palette.SurfaceHigh,
    onSurfaceVariant = Palette.TextSecondary,
    surfaceContainer = Palette.Surface,
    surfaceContainerHigh = Palette.SurfaceHigh,
    outline = Palette.SurfaceHigh,
    error = Palette.Danger,
    onError = Palette.Ink,
)

/**
 * Always-dark theme. Dynamic color is intentionally not used: a verification product should look
 * the same on every device, and a dark UI keeps the camera preview the visual focus.
 */
@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkColors, content = content)
}
