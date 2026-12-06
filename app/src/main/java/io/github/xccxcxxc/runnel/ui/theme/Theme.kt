package io.github.xccxcxxc.runnel.ui.theme

import androidx.compose.animation.core.*
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import io.github.xccxcxxc.runnel.data.AppFont
import io.github.xccxcxxc.runnel.data.Settings
import io.github.xccxcxxc.runnel.data.ThemeMode
import io.github.xccxcxxc.runnel.ui.components.LocalGrayIcons
import top.yukonga.miuix.kmp.utils.MiuixOverscrollFactory
import kotlin.math.PI
import kotlin.math.abs

@Immutable
data class RunnelColors(
    val isDark: Boolean, val background: Color, val groupedBackground: Color, val cell: Color, val bar: Color,
    val label: Color, val secondaryLabel: Color, val tertiaryLabel: Color, val separator: Color,
    val highlight: Color, val accent: Color, val icon: Color, val star: Color, val readAction: Color, val destructive: Color,
)

val LightColors = RunnelColors(
    isDark = false, background = Color(0xFFF8F7F5), groupedBackground = Color(0xFFEFEEEB), cell = Color(0xFFF8F7F5),
    bar = Color(0xF2F8F7F5), label = Color(0xFF4A4A4A), secondaryLabel = Color(0xFF8E8E8E), tertiaryLabel = Color(0xFFB4B4B4),
    separator = Color(0xFFE6E4E1), highlight = Color(0xFFE8E6E3), accent = Color(0xFF2F8F83), icon = Color(0xFF6E6E6E),
    star = Color(0xFFE9A92B), readAction = Color(0xFF5A8FD6), destructive = Color(0xFFD9473A),
)

val DarkColors = RunnelColors(
    isDark = true, background = Color(0xFF171615), groupedBackground = Color(0xFF0F0E0D), cell = Color(0xFF222120),
    bar = Color(0xF2171615), label = Color(0xFFD9D7D4), secondaryLabel = Color(0xFF8E8C89), tertiaryLabel = Color(0xFF5E5C5A),
    separator = Color(0xFF2E2D2B), highlight = Color(0xFF2A2927), accent = Color(0xFF4FB3A6), icon = Color(0xFFA09E9B),
    star = Color(0xFFE9B23B), readAction = Color(0xFF6A9FE0), destructive = Color(0xFFE5584B),
)

@Immutable
data class RunnelType(
    val largeTitle: TextStyle = TextStyle(fontSize = 33.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    val listTitle: TextStyle = TextStyle(fontSize = 27.sp, lineHeight = 33.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    val title: TextStyle = TextStyle(fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold),
    val headline: TextStyle = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    val body: TextStyle = TextStyle(fontSize = 17.sp, lineHeight = 22.sp),
    val articleTitle: TextStyle = TextStyle(fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.Medium),
    val callout: TextStyle = TextStyle(fontSize = 16.sp, lineHeight = 21.sp),
    val subhead: TextStyle = TextStyle(fontSize = 15.sp, lineHeight = 20.sp),
    val footnote: TextStyle = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    val groupHeader: TextStyle = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.4.sp),
    val tabularFootnote: TextStyle = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
    val caption: TextStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp),
)

val FontSteps = floatArrayOf(0.85f, 0.93f, 1.0f, 1.1f, 1.22f)
val FontStepLabels = listOf("XS", "S", "M", "L", "XL")

private fun RunnelType.withFamily(f: FontFamily) = RunnelType(
    largeTitle.copy(fontFamily = f), listTitle.copy(fontFamily = f), title.copy(fontFamily = f), headline.copy(fontFamily = f),
    body.copy(fontFamily = f), articleTitle.copy(fontFamily = f), callout.copy(fontFamily = f), subhead.copy(fontFamily = f),
    footnote.copy(fontFamily = f), groupHeader.copy(fontFamily = f), tabularFootnote.copy(fontFamily = f), caption.copy(fontFamily = f),
)

val LocalColors = staticCompositionLocalOf { LightColors }
val LocalType = staticCompositionLocalOf { RunnelType() }
val LocalListFling = staticCompositionLocalOf<FlingBehavior?> { null }

object Runnel {
    val colors: RunnelColors @Composable get() = LocalColors.current
    val type: RunnelType @Composable get() = LocalType.current
}

@Composable
fun listFling(): FlingBehavior = LocalListFling.current ?: ScrollableDefaults.flingBehavior()

@Composable
fun RunnelTheme(settings: Settings, content: @Composable () -> Unit) {
    val dark = when (settings.theme) { ThemeMode.SYSTEM -> isSystemInDarkTheme(); ThemeMode.LIGHT -> false; ThemeMode.DARK -> true }
    val colors = if (dark) DarkColors else LightColors
    val material = if (dark) darkColorScheme(primary = colors.accent, background = colors.background, surface = colors.cell, onSurface = colors.label)
    else lightColorScheme(primary = colors.accent, background = colors.background, surface = colors.cell, onSurface = colors.label)
    val fling = if (settings.iosFling) rememberIosFlingBehavior() else null
    val type = remember(settings.appFont) { if (settings.appFont == AppFont.SERIF) RunnelType().withFamily(FontFamily.Serif) else RunnelType() }
    val density = LocalDensity.current
    val scaled = if (settings.useSystemFontSize) density else Density(density.density, density.fontScale * FontSteps[settings.appFontStep.coerceIn(0, FontSteps.lastIndex)])
    MaterialTheme(colorScheme = material) {
        CompositionLocalProvider(
            LocalColors provides colors, LocalType provides type, LocalDensity provides scaled,
            LocalListFling provides fling, LocalGrayIcons provides settings.grayFavicons,
            LocalOverscrollFactory provides MiuixOverscrollFactory, content = content,
        )
    }
}

object Motion {
    @Volatile var speed = 1f
    const val SHEET_BEHIND_SCALE = 0.92f
    fun <T> ios(response: Float, dampingFraction: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        spring(dampingRatio = dampingFraction, stiffness = (2 * PI / (response / speed)).let { (it * it).toFloat() }, visibilityThreshold = visibilityThreshold)
    val navigation: SpringSpec<Float> get() = ios(0.42f, 1f, 0.0005f)
    val navigationRelease: SpringSpec<Float> get() = ios(0.35f, 1f, 0.0005f)
    val sheet: SpringSpec<Float> get() = ios(0.5f, 1f, 0.0005f)
    val sheetRelease: SpringSpec<Float> get() = ios(0.4f, 1f, 0.0005f)
    val snappy: SpringSpec<Float> get() = ios(0.3f, 0.86f, 0.5f)
    val iosDecay: DecayAnimationSpec<Float> = exponentialDecay(frictionMultiplier = 0.477f, absVelocityThreshold = 0.5f)
}

@Composable
fun rememberIosFlingBehavior(): FlingBehavior = remember {
    object : FlingBehavior {
        override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
            if (abs(initialVelocity) <= 1f) return initialVelocity
            var velocityLeft = initialVelocity; var lastValue = 0f
            AnimationState(initialValue = 0f, initialVelocity = initialVelocity).animateDecay(Motion.iosDecay) {
                val delta = value - lastValue
                val consumed = scrollBy(delta)
                lastValue = value; velocityLeft = velocity
                if (abs(delta - consumed) > 0.5f) cancelAnimation()
            }
            return velocityLeft
        }
    }
}
