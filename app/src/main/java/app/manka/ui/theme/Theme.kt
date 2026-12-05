package app.manka.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.manka.R

/**
 * Material 3 Expressive, the vibrant dark scheme of variant 1: violet primary, lavender containers,
 * pink tertiary, neutral surfaces with clear tonal steps. The app is dark-only; dynamic color is
 * off so the two builds (Android and PC) keep one identity.
 */
private val Manka = darkColorScheme(
    primary = Color(0xFFD0BCFF),
    onPrimary = Color(0xFF381E72),
    primaryContainer = Color(0xFF4F378B),
    onPrimaryContainer = Color(0xFFEADDFF),
    inversePrimary = Color(0xFF6750A4),
    secondary = Color(0xFFCCC2DC),
    onSecondary = Color(0xFF332D41),
    secondaryContainer = Color(0xFF4A4458),
    onSecondaryContainer = Color(0xFFE8DEF8),
    tertiary = Color(0xFFEFB8C8),
    onTertiary = Color(0xFF492532),
    tertiaryContainer = Color(0xFF633B48),
    onTertiaryContainer = Color(0xFFFFD8E4),
    background = Color(0xFF141218),
    onBackground = Color(0xFFE6E0E9),
    surface = Color(0xFF141218),
    onSurface = Color(0xFFE6E0E9),
    surfaceVariant = Color(0xFF49454F),
    onSurfaceVariant = Color(0xFFCAC4D0),
    surfaceContainerLowest = Color(0xFF0F0D13),
    surfaceContainerLow = Color(0xFF1D1B20),
    surfaceContainer = Color(0xFF211F26),
    surfaceContainerHigh = Color(0xFF2B2930),
    surfaceContainerHighest = Color(0xFF36343B),
    outline = Color(0xFF938F99),
    outlineVariant = Color(0xFF49454F),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC),
    inverseSurface = Color(0xFFE6E0E9),
    inverseOnSurface = Color(0xFF313033),
    scrim = Color(0xFF000000),
)

/** M3 Expressive shape scale: large containers are 28, cards 28, fields 16. */
private val MankaShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/**
 * Expressive typography: display and headline styles are heavy (700-800), titles are semibold.
 * Body and label styles keep the base weights so long lists stay calm.
 *
 * The font is bundled (Manrope, OFL): some vendor ROMs do not map Compose font weights to their
 * system font, and the headings silently render regular on those phones.
 */
private val MankaFont = FontFamily(
    Font(R.font.manrope_regular, FontWeight.Normal),
    Font(R.font.manrope_medium, FontWeight.Medium),
    Font(R.font.manrope_semibold, FontWeight.SemiBold),
    Font(R.font.manrope_bold, FontWeight.Bold),
    Font(R.font.manrope_extrabold, FontWeight.ExtraBold),
)

private fun TextStyle.manka() = copy(fontFamily = MankaFont)

private val MankaTypography = Typography().let { base ->
    Typography(
        displayLarge = base.displayLarge.manka(),
        displayMedium = base.displayMedium.manka(),
        displaySmall = base.displaySmall.manka().copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
        headlineLarge = base.headlineLarge.manka(),
        headlineMedium = base.headlineMedium.manka().copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
        headlineSmall = base.headlineSmall.manka().copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.3).sp),
        titleLarge = base.titleLarge.manka().copy(fontWeight = FontWeight.Bold),
        titleMedium = base.titleMedium.manka().copy(fontWeight = FontWeight.SemiBold),
        titleSmall = base.titleSmall.manka(),
        bodyLarge = base.bodyLarge.manka(),
        bodyMedium = base.bodyMedium.manka(),
        bodySmall = base.bodySmall.manka(),
        labelLarge = base.labelLarge.manka().copy(fontWeight = FontWeight.SemiBold),
        labelMedium = base.labelMedium.manka(),
        labelSmall = base.labelSmall.manka(),
    )
}

@Composable
fun MankaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = Manka,
        shapes = MankaShapes,
        typography = MankaTypography,
        content = content,
    )
}
