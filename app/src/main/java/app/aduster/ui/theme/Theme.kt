package app.aduster.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.aduster.R
import app.aduster.settings.ThemeMode

/**
 * Graphite & Signal Teal: neutral graphite (or light grey) pages with grouped cards, and one
 * teal accent for active or selected controls (switches, the active tab underline, today's bar,
 * primary sheet actions), save/add/clear/undo text links, and allowed rows in the Log. [blocked]
 * marks blocked items and destructive actions; [warn] marks paused states and warnings. [line] is
 * for hairlines only; outlined control edges use [edge] (>= 3:1) and text uses [muted] or stronger
 * (>= 4.5:1).
 */
@Immutable
data class Palette(
    val dark: Boolean,
    val bg: Color,
    /** Cards, grouped rows and dialogs. */
    val surface: Color,
    /** Tonal buttons, icon tiles, active chips. */
    val surfaceHigh: Color,
    /** Home's header surface behind the robot. */
    val tone: Color,
    /** Hairlines between rows and around cards. */
    val line: Color,
    /** Outlined control edges (pills, chips, fields, unchecked switches). */
    val edge: Color,
    /** Past days' bars in Home's week chart. */
    val chart: Color,
    val text: Color,
    /** Secondary text: details beside a value, captions. */
    val text2: Color,
    val muted: Color,
    val accent: Color,
    val onAccent: Color,
    /** Blocked items and destructive actions. */
    val blocked: Color,
    val warn: Color,
)

/** Always provided by [AdusterTheme]; a read outside it fails loudly, not with a default. */
val LocalPalette = staticCompositionLocalOf<Palette> { error("no palette: wrap the content in AdusterTheme") }

/**
 * Google Sans (OFL, bundled; static Regular and Medium cut from the variable font, Latin, Greek
 * and Cyrillic) for all text. Other scripts fall back to the system font glyph by glyph.
 */
val GoogleSans = FontFamily(
    Font(R.font.google_sans_regular, FontWeight.Normal),
    Font(R.font.google_sans_medium, FontWeight.Medium),
)

/** Google Sans Code (OFL, bundled) only for times, rules and fingerprints, where characters must line up. */
val GoogleSansCode = FontFamily(
    Font(R.font.google_sans_code_light, FontWeight.Light),
    Font(R.font.google_sans_code_regular, FontWeight.Normal),
    Font(R.font.google_sans_code_medium, FontWeight.Medium),
)

object Type {
    /** Even-width digits in the proportional face: numbers line up and keep their own punctuation. */
    private val tnum = "tnum"
    /** Home's blocked count. */
    val hero = TextStyle(fontSize = 46.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Medium, letterSpacing = (-1.6).sp, lineHeight = 50.sp, fontFeatureSettings = tnum)
    /** Top-level tab titles (Filters, Settings, Log). */
    val screenTitle = TextStyle(fontSize = 30.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Medium, letterSpacing = (-0.5).sp, lineHeight = 38.sp)
    val title = TextStyle(fontSize = 24.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Medium, letterSpacing = (-0.3).sp, lineHeight = 30.sp)
    val dialogTitle = TextStyle(fontSize = 21.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Medium, letterSpacing = (-0.2).sp, lineHeight = 28.sp)
    val body = TextStyle(fontSize = 15.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Normal, lineHeight = 21.sp)
    val bodyStrong = TextStyle(fontSize = 15.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Medium, lineHeight = 21.sp)
    val small = TextStyle(fontSize = 13.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Normal, lineHeight = 18.sp, fontFeatureSettings = tnum)
    /** Section headings, sentence case. */
    val heading = TextStyle(fontSize = 13.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Medium, lineHeight = 18.sp)
    val nav = TextStyle(fontSize = 12.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Normal, lineHeight = 16.sp)
    val mono = TextStyle(fontSize = 13.sp, fontFamily = GoogleSansCode, lineHeight = 19.sp)
    val number = TextStyle(fontSize = 14.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Medium, lineHeight = 20.sp, fontFeatureSettings = tnum)
    /** A domain in the Log or Sites list. */
    val domain = TextStyle(fontSize = 15.sp, fontFamily = GoogleSans, fontWeight = FontWeight.Medium, lineHeight = 20.sp, fontFeatureSettings = tnum)
    /** A time of day, as in the Log's rows. */
    val time = TextStyle(fontSize = 12.sp, fontFamily = GoogleSansCode, lineHeight = 18.sp)
}

/** Material's own text (dialog buttons, toasts aside) in Google Sans too. */
private val typography = Typography().let { t ->
    fun TextStyle.sans() = copy(fontFamily = GoogleSans)
    Typography(
        displayLarge = t.displayLarge.sans(), displayMedium = t.displayMedium.sans(), displaySmall = t.displaySmall.sans(),
        headlineLarge = t.headlineLarge.sans(), headlineMedium = t.headlineMedium.sans(), headlineSmall = t.headlineSmall.sans(),
        titleLarge = t.titleLarge.sans(), titleMedium = t.titleMedium.sans(), titleSmall = t.titleSmall.sans(),
        bodyLarge = t.bodyLarge.sans(), bodyMedium = t.bodyMedium.sans(), bodySmall = t.bodySmall.sans(),
        labelLarge = t.labelLarge.sans(), labelMedium = t.labelMedium.sans(), labelSmall = t.labelSmall.sans(),
    )
}

/**
 * Theme to draw on frame 1 before the stored settings are read: uses the remembered window theme
 * ([lightWindow]) until [read] is true so Light-theme installs never flash Dark.
 */
internal fun initialTheme(read: Boolean, stored: ThemeMode, lightWindow: Boolean): ThemeMode =
    if (read) stored else if (lightWindow) ThemeMode.LIGHT else ThemeMode.DARK

@Composable
fun AdusterTheme(mode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val palette = if (dark) DarkPalette else LightPalette
    MaterialTheme(colorScheme = colorScheme(palette), typography = typography, shapes = shapes) {
        CompositionLocalProvider(LocalPalette provides palette, content = content)
    }
}

/** Dialogs (Material's extra-large shape) take the cards' corners. */
private val shapes = Shapes(extraLarge = RoundedCornerShape(16.dp))

/** Material's own parts (dialogs, menus, ripples, text fields) in the palette's colours, nothing from the wallpaper. */
internal fun colorScheme(p: Palette): ColorScheme = (if (p.dark) darkColorScheme() else lightColorScheme()).copy(
    primary = p.accent, onPrimary = p.onAccent, primaryContainer = p.surfaceHigh, onPrimaryContainer = p.text, inversePrimary = p.accent,
    secondary = p.accent, onSecondary = p.onAccent, secondaryContainer = p.surfaceHigh, onSecondaryContainer = p.text,
    tertiary = p.accent, onTertiary = p.onAccent, tertiaryContainer = p.surfaceHigh, onTertiaryContainer = p.text,
    background = p.bg, onBackground = p.text, surface = p.bg, onSurface = p.text, surfaceVariant = p.surfaceHigh, onSurfaceVariant = p.muted,
    surfaceTint = p.surface, inverseSurface = p.text, inverseOnSurface = p.bg,
    error = p.warn, onError = p.bg, errorContainer = p.surfaceHigh, onErrorContainer = p.warn,
    outline = p.edge, outlineVariant = p.line, scrim = Color.Black,
    surfaceBright = p.surfaceHigh, surfaceDim = p.bg, surfaceContainerLowest = p.bg, surfaceContainerLow = p.surface,
    surfaceContainer = p.surface, surfaceContainerHigh = p.surface, surfaceContainerHighest = p.surfaceHigh,
)

/** Data graphics and control edges, each at least 3:1 against its surface. */
internal fun Palette.pastBar(): Color = chart
internal val Palette.switchEdge: Color get() = edge

/** Every text colour keeps at least 4.5:1 on [Palette.bg], [Palette.surface], [Palette.surfaceHigh] and [Palette.tone]. */
internal val DarkPalette = Palette(
    dark = true,
    bg = Color(0xFF0E0F13),
    surface = Color(0xFF171920),
    surfaceHigh = Color(0xFF1E212B),
    tone = Color(0xFF13151B),
    line = Color(0xFF22252E),
    edge = Color(0xFF676E82),
    chart = Color(0xFF61687B),
    text = Color(0xFFF1F2F5),
    text2 = Color(0xFF9CA1AE),
    muted = Color(0xFF828998),
    accent = Color(0xFF5ED4C7),
    onAccent = Color(0xFF0B1918),
    blocked = Color(0xFFEB7B6E),
    warn = Color(0xFFFFB547),
)

internal val LightPalette = Palette(
    dark = false,
    bg = Color(0xFFF4F5F7),
    surface = Color.White,
    surfaceHigh = Color(0xFFF0F2F6),
    tone = Color(0xFFEAEDF2),
    line = Color(0xFFE4E6EC),
    edge = Color(0xFF7B8396),
    chart = Color(0xFF7E8699),
    text = Color(0xFF14161B),
    text2 = Color(0xFF525866),
    muted = Color(0xFF5E6575),
    accent = Color(0xFF0F766E),
    onAccent = Color.White,
    blocked = Color(0xFFBF3D2F),
    warn = Color(0xFF9A5900),
)
