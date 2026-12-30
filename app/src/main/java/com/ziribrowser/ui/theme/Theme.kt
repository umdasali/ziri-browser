package com.ziribrowser.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.ziribrowser.data.AppFont
import com.ziribrowser.data.TextSize
import com.ziribrowser.data.ThemeColor
import com.ziribrowser.data.ThemeMode

/** True when [mode] resolves to the dark palette. */
@Composable
fun isDark(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
}

/** Accent colour as it appears in the given mode (used for the colour swatches in Settings). */
fun ThemeColor.seed(dark: Boolean): Color = if (dark) darkAccent(Color(this.light)) else Color(this.light)

// ---- OKLCH helpers: every accent gets the same perceptual lightness on dark surfaces, so yellow and blue look equally bright. ----
private fun lin(c: Float): Double = c.toDouble().let { if (it <= 0.04045) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
private fun gam(x: Double): Float = (if (x <= 0.0031308) 12.92 * x else 1.055 * Math.pow(x, 1 / 2.4) - 0.055).coerceIn(0.0, 1.0).toFloat()

/** Lightness, chroma and hue (degrees) of an sRGB colour in OKLCH. */
private fun oklch(c: Color): Triple<Double, Double, Double> {
    val r = lin(c.red); val g = lin(c.green); val b = lin(c.blue)
    val l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
    val m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
    val sx = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
    val L = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * sx
    val a = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * sx
    val bb = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * sx
    return Triple(L, Math.hypot(a, bb), Math.toDegrees(Math.atan2(bb, a)))
}

/** sRGB for an OKLCH colour, or null when it falls outside the sRGB gamut. */
private fun fromOklch(L: Double, C: Double, hDeg: Double): Color? {
    val a = C * Math.cos(Math.toRadians(hDeg)); val b = C * Math.sin(Math.toRadians(hDeg))
    val l = Math.pow(L + 0.3963377774 * a + 0.2158037573 * b, 3.0)
    val m = Math.pow(L - 0.1055613458 * a - 0.0638541728 * b, 3.0)
    val s = Math.pow(L - 0.0894841775 * a - 1.2914855480 * b, 3.0)
    val r = 4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s
    val g = -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s
    val bl = -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
    val eps = 0.0005
    if (r < -eps || r > 1 + eps || g < -eps || g > 1 + eps || bl < -eps || bl > 1 + eps) return null
    return Color(gam(r), gam(g), gam(bl))
}

/** The accent as used on dark surfaces: the brand's hue at a fixed lightness (76%) with chroma capped at 0.14 (and pulled in to stay in gamut). */
private fun darkAccent(light: Color): Color {
    val (_, c0, h) = oklch(light)
    var c = minOf(0.14, c0)
    while (c > 0.0) { fromOklch(0.76, c, h)?.let { return it }; c -= 0.005 }
    return fromOklch(0.76, 0.0, h) ?: Color(0xFFBBBBBB)
}

/** Text on a dark-theme accent fill: dark on light accents, white on deep ones (switches at 72% lightness). */
private fun onDarkAccent(accent: Color): Color = if (oklch(accent).first > 0.72) Color(0xFF111111) else Color.White

private val White = Color.White
private val Black = Color.Black

/** Text/icon colour that stays readable on top of [bg]. */
private fun onColor(bg: Color): Color = if (bg.luminance() > 0.4f) Color(0xFF16181D) else Color.White

/** The background colour a theme will use, so the window can be painted correctly before Compose starts. */
fun themeBackground(color: ThemeColor, dark: Boolean, amoled: Boolean = false): Color =
    buildScheme(color.seed(dark), dark, amoled).background

/** Builds a full Material 3 scheme from one accent: every surface carries a faint tint of it. */
private fun buildScheme(accent: Color, dark: Boolean, amoled: Boolean = false): ColorScheme {
    return if (!dark) {
        val bg = lerp(White, accent, 0.025f)
        lightColorScheme(
            primary = accent,
            onPrimary = onColor(accent),
            primaryContainer = lerp(White, accent, 0.16f),
            onPrimaryContainer = lerp(accent, Black, 0.55f),
            secondary = lerp(accent, Color(0xFF475569), 0.45f),
            onSecondary = White,
            secondaryContainer = lerp(White, accent, 0.20f),
            onSecondaryContainer = lerp(accent, Black, 0.55f),
            tertiary = lerp(accent, Color(0xFF7C3AED), 0.5f),
            background = bg,
            onBackground = Color(0xFF16181D),
            surface = bg,
            onSurface = Color(0xFF16181D),
            surfaceVariant = lerp(White, accent, 0.08f),
            onSurfaceVariant = Color(0xFF5B6270),
            surfaceTint = accent,
            surfaceContainerLowest = White,
            surfaceContainerLow = lerp(White, accent, 0.035f),
            surfaceContainer = lerp(White, accent, 0.055f),
            surfaceContainerHigh = lerp(White, accent, 0.08f),
            surfaceContainerHighest = lerp(White, accent, 0.11f),
            outline = Color(0xFF8A91A0),
            outlineVariant = lerp(Color(0xFFE2E5EA), accent, 0.12f),
            error = Color(0xFFDC2626),
        )
    } else {
        // Neutral elevation ladder (no hue), with the accent only on fills, text and icons that carry it.
        val bg = if (amoled) Black else Color(0xFF111113)
        val s1 = Color(0xFF18181B)   // cards
        val s2 = Color(0xFF222226)   // raised / modal
        val s3 = Color(0xFF2A2A2E)   // highest
        val textPrimary = Color(0xFFF4F4F6)
        val textSecondary = Color(0xFFA1A1AA)
        darkColorScheme(
            primary = accent,
            onPrimary = onDarkAccent(accent),
            primaryContainer = lerp(s1, accent, 0.15f),          // translucent tint: brand at 15% over the card
            onPrimaryContainer = accent,
            secondary = lerp(accent, textSecondary, 0.45f),
            onSecondary = Color(0xFF111111),
            secondaryContainer = lerp(s1, accent, 0.12f),
            onSecondaryContainer = accent,
            tertiary = lerp(accent, Color(0xFFA78BFA), 0.5f),
            background = bg,
            onBackground = textPrimary,
            surface = bg,
            onSurface = textPrimary,
            surfaceVariant = s2,
            onSurfaceVariant = textSecondary,
            surfaceTint = textPrimary,
            surfaceContainerLowest = if (amoled) Black else Color(0xFF101012),
            surfaceContainerLow = s1,
            surfaceContainer = s1,
            surfaceContainerHigh = s2,
            surfaceContainerHighest = s3,
            outline = Color(0xFF52525B),
            outlineVariant = lerp(bg, White, 0.08f),             // hairline: white at 8%
            error = Color(0xFFF87171),
        )
    }
}

fun AppFont.fontFamily(): FontFamily = when (this) {
    AppFont.DEFAULT -> FontFamily.Default
    AppFont.SANS -> FontFamily.SansSerif
    AppFont.SERIF -> FontFamily.Serif
    AppFont.MONO -> FontFamily.Monospace
    AppFont.CASUAL -> FontFamily.Cursive
}

private fun typography(font: FontFamily): Typography {
    val t = Typography()
    fun TextStyle.f() = copy(fontFamily = font)
    return Typography(
        displayLarge = t.displayLarge.f(), displayMedium = t.displayMedium.f(), displaySmall = t.displaySmall.f(),
        headlineLarge = t.headlineLarge.f(), headlineMedium = t.headlineMedium.f(), headlineSmall = t.headlineSmall.f(),
        titleLarge = t.titleLarge.f(), titleMedium = t.titleMedium.f(), titleSmall = t.titleSmall.f(),
        bodyLarge = t.bodyLarge.f(), bodyMedium = t.bodyMedium.f(), bodySmall = t.bodySmall.f(),
        labelLarge = t.labelLarge.f(), labelMedium = t.labelMedium.f(), labelSmall = t.labelSmall.f(),
    )
}

private val ZiriShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/** The dark colour scheme, offered while the light theme is on, for screens that sit on a dark wallpaper (null when already dark). */
val LocalDarkAlternative = androidx.compose.runtime.staticCompositionLocalOf<ColorScheme?> { null }

@Composable
fun ZiriTheme(
    mode: ThemeMode,
    color: ThemeColor = ThemeColor.TEAL,
    font: AppFont = AppFont.DEFAULT,
    textSize: TextSize = TextSize.DEFAULT,
    amoled: Boolean = false,
    content: @Composable () -> Unit,
) {
    val dark = isDark(mode)
    val scheme = buildScheme(color.seed(dark), dark, amoled)
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale * textSize.scale)) {
        val alt = if (dark) null else androidx.compose.runtime.remember(color, amoled) { buildScheme(color.seed(true), true, amoled) }
        CompositionLocalProvider(LocalDarkAlternative provides alt) {
            androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
                MaterialTheme(colorScheme = scheme, typography = typography(font.fontFamily()), shapes = ZiriShapes, content = content)
                ThemeFadeOverlay(Triple(dark, color, amoled))
            }
        }
    }
}


/**
 * Smooth theme switching. Animating ~25 colours made the whole screen recompose on every frame (laggy, and panels changed shape
 * halfway). Instead the new theme is applied at once and a picture of the old screen is faded out on top of it: one cheap alpha
 * animation, and it works the same for every screen.
 */
object ThemeFade {
    var shot by androidx.compose.runtime.mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)

    /** Takes a picture of the current screen, then runs [change] (which switches the theme). Falls back to a plain switch if no picture can be taken. */
    suspend fun around(activity: android.app.Activity?, change: suspend () -> Unit) {
        shot = activity?.let { grab(it) }
        change()
    }

    private suspend fun grab(activity: android.app.Activity): androidx.compose.ui.graphics.ImageBitmap? =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val window = activity.window
            val v = window.decorView
            if (v.width <= 0 || v.height <= 0) { cont.resumeWith(Result.success(null)); return@suspendCancellableCoroutine }
            val bmp = android.graphics.Bitmap.createBitmap(v.width, v.height, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                android.view.PixelCopy.request(window, bmp, { r ->
                    cont.resumeWith(Result.success(if (r == android.view.PixelCopy.SUCCESS) bmp.asImageBitmap() else null))
                }, android.os.Handler(android.os.Looper.getMainLooper()))
            } catch (_: Throwable) { cont.resumeWith(Result.success(null)) }
        }
}

/** Shows the picture taken by [ThemeFade] and fades it away once the theme [key] has changed. */
@Composable
private fun ThemeFadeOverlay(key: Any) {
    val shot = ThemeFade.shot ?: return
    val firstKey = androidx.compose.runtime.remember(shot) { key }
    val alpha = androidx.compose.runtime.remember(shot) { androidx.compose.animation.core.Animatable(1f) }
    androidx.compose.runtime.LaunchedEffect(shot, key) {
        if (key != firstKey) { alpha.animateTo(0f, tween(420)); ThemeFade.shot = null }
        else { kotlinx.coroutines.delay(1500); ThemeFade.shot = null } // the theme didn't change after all
    }
    androidx.compose.foundation.Image(
        shot, null, Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha.value },
        contentScale = androidx.compose.ui.layout.ContentScale.FillBounds,
    )
}
