package dev.stannybyte.tiledogs

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

// Keep the existing Aurora dark colours exactly as shipped.
internal val AuroraScheme = darkColorScheme(
    primary = Color(0xFF5B4BB8), onPrimary = Color.White,
    secondary = Color(0xFF75D7B2), background = Color.Black,
    surface = Color(0xFF0E0C14), onBackground = Color(0xFFECECEC),
    onSurface = Color(0xFFECECEC), onSurfaceVariant = Color(0xFF8F8F8F),
    outline = Color(0xFF1C1A24), surfaceVariant = Color(0xFF100E16),
    error = Color(0xFFFF6467)
)

internal val AuroraLightScheme = lightColorScheme(
    primary = Color(0xFF5B4BB8), onPrimary = Color.White,
    secondary = Color(0xFF167555), onSecondary = Color.White,
    background = Color(0xFFF7F6FA), onBackground = Color(0xFF201B2C),
    surface = Color.White, onSurface = Color(0xFF201B2C),
    onSurfaceVariant = Color(0xFF625C70), outline = Color(0xFFB8B1C4),
    outlineVariant = Color(0xFFE3DFEB), surfaceVariant = Color(0xFFF0EDF5),
    primaryContainer = Color(0xFFEAE4FF), onPrimaryContainer = Color(0xFF302263),
    secondaryContainer = Color(0xFFD9F5E8), onSecondaryContainer = Color(0xFF124B39),
    tertiary = Color(0xFF825582), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF4E5F5), onTertiaryContainer = Color(0xFF432544),
    surfaceTint = Color(0xFF5B4BB8),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF7F5FB),
    surfaceContainer = Color(0xFFF2EFF7), surfaceContainerHigh = Color(0xFFECE8F2),
    surfaceContainerHighest = Color(0xFFE6E1EE),
    error = Color(0xFFB4232B), onError = Color.White,
    errorContainer = Color(0xFFFFDADB), onErrorContainer = Color(0xFF650B13),
    inverseSurface = Color(0xFF312B3D), inverseOnSurface = Color(0xFFF6F1FF),
    inversePrimary = Color(0xFFC9BEFF)
)

internal enum class Appearance(val label: String) {
    SYSTEM("System"), DARK("Dark"), LIGHT("Light");

    fun isDark(systemDark: Boolean) = when (this) {
        SYSTEM -> systemDark
        DARK -> true
        LIGHT -> false
    }

    companion object {
        fun fromSaved(value: String?) = entries.firstOrNull { it.name == value } ?: SYSTEM
    }
}

private data class AppearanceControl(val choice: Appearance, val save: (Appearance) -> Boolean)
private val LocalAppearance = staticCompositionLocalOf { AppearanceControl(Appearance.SYSTEM) { false } }
internal val LocalAuroraDark = staticCompositionLocalOf { true }
internal val CurrentAppearance: Appearance @Composable get() = LocalAppearance.current.choice
@Composable internal fun appearanceSetter(): (Appearance) -> Boolean = LocalAppearance.current.save

internal val Focus: Color @Composable get() = if (LocalAuroraDark.current) Color(0xFF9D8EFF) else Color(0xFF5B4BB8)
internal val Muted: Color @Composable get() = if (LocalAuroraDark.current) Color(0xFF8F8F8F) else Color(0xFF625C70)
internal val SignalTint: Color @Composable get() = if (LocalAuroraDark.current) Color(0xFF75D7B2) else Color(0xFF167555)
internal val CautionTint: Color @Composable get() = if (LocalAuroraDark.current) Color(0xFFFFB900) else Color(0xFF885100)
internal val SubtleTint: Color @Composable get() = if (LocalAuroraDark.current) Color(0xFF494453) else Color(0xFFC5BECE)
internal val SelectedTab: Color @Composable get() = if (LocalAuroraDark.current) Color(0xFF29223D) else Color(0xFFEAE4FF)
internal val SelectedTabText: Color @Composable get() = if (LocalAuroraDark.current) Color.White else Color(0xFF302263)
internal val AvatarTint: Color @Composable get() = if (LocalAuroraDark.current) Color(0xFF242035) else Color(0xFFEAE4FF)
internal val StopButtonTint: Color @Composable get() = if (LocalAuroraDark.current) Color(0xFF44334F) else Color(0xFF7A4E83)

@Composable
internal fun DogsAppearanceTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("tag-finder-appearance", Context.MODE_PRIVATE) }
    var appearance by remember(prefs) { mutableStateOf(Appearance.fromSaved(prefs.getString("mode", null))) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { shared, key ->
            if (key == "mode" || key == null) appearance = Appearance.fromSaved(shared.getString("mode", null))
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val dark = appearance.isDark(isSystemInDarkTheme())
    val scheme = if (dark) AuroraScheme else AuroraLightScheme
    val save: (Appearance) -> Boolean = { next ->
        prefs.edit().putString("mode", next.name).commit().also { if (it) appearance = next }
    }
    SideEffect {
        (context as? Activity)?.window?.let { window ->
            // Edge-to-edge releases ignore some colour setters; the theme's
            // background still fills the safe area and insets icon contrast.
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
            @Suppress("DEPRECATION")
            window.statusBarColor = scheme.background.toArgb()
            @Suppress("DEPRECATION")
            window.navigationBarColor = scheme.background.toArgb()
            window.setBackgroundDrawable(ColorDrawable(scheme.background.toArgb()))
        }
    }
    CompositionLocalProvider(LocalAuroraDark provides dark,
        LocalAppearance provides AppearanceControl(appearance, save)) {
        MaterialTheme(colorScheme = scheme,
            shapes = Shapes(small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp),
                large = RoundedCornerShape(18.dp)), content = content)
    }
}
