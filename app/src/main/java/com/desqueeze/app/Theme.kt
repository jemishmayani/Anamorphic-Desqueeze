package com.desqueeze.app

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Ice blue: the brand accent and default. */
val Flare = Color(0xFF7CCBFF)

/**
 * Accent colours over Material 3 tonal neutrals (solid surfaces, no translucency), like a native Android app.
 * Every accent shade is derived from one colour.
 */
enum class Accent(val label: String, val argb: Long) {
    ICE("Ice", 0xFF7CCBFF), AMBER("Amber", 0xFFF2A33A), MINT("Mint", 0xFF4FD8A4), CYAN("Cyan", 0xFF3DD6E0),
    VIOLET("Violet", 0xFFA98BFF), ROSE("Rose", 0xFFFF7FA3), MONO("Mono", 0xFFE4E6EA),
    DYNAMIC("Wallpaper", 0),
}

private fun onColor(c: Color) = if (c.luminance() > 0.40f) Color(0xFF04121F) else Color.White

/** Neutral tones with a faint tint of the accent, the way Material 3 builds its surfaces. */
private fun tone(base: Color, accent: Color, k: Float = 0.05f) = lerp(base, accent, k)

fun darkScheme(accent: Color) = darkColorScheme(
    primary = accent, onPrimary = onColor(accent),
    primaryContainer = lerp(Color(0xFF101418), accent, 0.30f), onPrimaryContainer = lerp(accent, Color.White, 0.65f),
    secondary = lerp(accent, Color(0xFFB8C4D0), 0.5f), onSecondary = Color(0xFF0B1620),
    secondaryContainer = tone(Color(0xFF2A3139), accent, 0.12f), onSecondaryContainer = Color(0xFFDCE4EC),
    tertiary = Color(0xFFD6E3F0), onTertiary = Color(0xFF0B1620),
    background = tone(Color(0xFF111316), accent), onBackground = Color(0xFFE2E2E6),
    surface = tone(Color(0xFF111316), accent), onSurface = Color(0xFFE2E2E6),
    surfaceVariant = tone(Color(0xFF41474D), accent), onSurfaceVariant = Color(0xFFC1C7CE),
    surfaceContainerLowest = tone(Color(0xFF0C0E11), accent), surfaceContainerLow = tone(Color(0xFF191C1F), accent),
    surfaceContainer = tone(Color(0xFF1D2023), accent), surfaceContainerHigh = tone(Color(0xFF272A2E), accent),
    surfaceContainerHighest = tone(Color(0xFF323539), accent),
    surfaceTint = accent,
    outline = Color(0xFF8B9198), outlineVariant = tone(Color(0xFF41474D), accent),
    inverseSurface = Color(0xFFE2E2E6), inverseOnSurface = Color(0xFF2E3135),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005), errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
)

fun lightScheme(accent: Color): ColorScheme {
    // Darken the accent just enough for text and icons on white to reach WCAG AA (4.5:1).
    fun contrastOnWhite(c: Color) = 1.05f / (c.luminance() + 0.05f)
    var p = accent; var i = 0
    while (contrastOnWhite(p) < 4.6f && i++ < 30) p = lerp(p, Color.Black, 0.06f)
    return lightColorScheme(
        primary = p, onPrimary = onColor(p),
        primaryContainer = lerp(Color.White, accent, 0.30f), onPrimaryContainer = lerp(p, Color.Black, 0.5f),
        secondaryContainer = tone(Color(0xFFDCE3EA), accent, 0.10f), onSecondaryContainer = Color(0xFF151C23),
        background = tone(Color(0xFFF9F9FC), accent, 0.03f), onBackground = Color(0xFF1A1C1E),
        surface = tone(Color(0xFFF9F9FC), accent, 0.03f), onSurface = Color(0xFF1A1C1E),
        surfaceVariant = tone(Color(0xFFDEE3EA), accent, 0.04f), onSurfaceVariant = Color(0xFF42474E),
        surfaceContainerLowest = Color.White, surfaceContainerLow = tone(Color(0xFFF3F3F6), accent, 0.03f),
        surfaceContainer = tone(Color(0xFFEDEDF0), accent, 0.04f), surfaceContainerHigh = tone(Color(0xFFE7E8EB), accent, 0.04f),
        surfaceContainerHighest = tone(Color(0xFFE2E2E5), accent, 0.04f),
        outline = Color(0xFF72777F), outlineVariant = Color(0xFFC2C7CF),
    )
}

/** The phone's own system font (Roboto or the maker's) with Material 3's type scale, so it reads like the rest of Android. */
val AppType = Typography()

/** Material 3's standard corners. */
val AppShapes = Shapes()

@Composable
fun AppTheme(dark: Boolean, accent: Accent = Accent.ICE, content: @Composable () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scheme = if (accent == Accent.DYNAMIC && android.os.Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    } else {
        val a = Color(if (accent == Accent.DYNAMIC) Accent.ICE.argb else accent.argb)
        if (dark) darkScheme(a) else lightScheme(a)
    }
    MaterialTheme(colorScheme = scheme, typography = AppType, shapes = AppShapes, content = content)
}

/** The signature element: a thin horizontal anamorphic lens flare. */
@Composable
fun FlareLine(modifier: Modifier = Modifier, alpha: Float = 1f) {
    val c = MaterialTheme.colorScheme.primary
    Canvas(modifier.fillMaxWidth().height(2.dp)) {
        drawLine(
            Brush.horizontalGradient(listOf(c.copy(alpha = 0f), c.copy(alpha = 0.9f * alpha), c.copy(alpha = 0f))),
            Offset(0f, size.height / 2), Offset(size.width, size.height / 2), strokeWidth = size.height,
        )
    }
}

/** Numbers in the system font, with equal-width digits so values hold still as they change. */
val Mono = TextStyle(fontFeatureSettings = "tnum")

/** The window background: one solid tonal colour (the earlier blurred-clip backdrop and glows looked like a web page). */
@Composable
fun GlassBackdrop(@Suppress("UNUSED_PARAMETER") image: androidx.compose.ui.graphics.ImageBitmap?, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
}
