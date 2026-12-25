package io.github.gdlbo.makerplay.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import io.github.gdlbo.makerplay.feature.settings.ThemeAccent
import io.github.gdlbo.makerplay.feature.settings.ThemeMode

private val MakerPlayTypography = Typography().run {
    copy(
        headlineLarge = headlineLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
        headlineMedium = headlineMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
        headlineSmall = headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = labelLarge.copy(fontWeight = FontWeight.SemiBold),
        labelMedium = labelMedium.copy(fontWeight = FontWeight.SemiBold),
    )
}

// Shape scale follows the stadia-plus M3E tokens: cards 20, hero/sheets 28,
// nested blocks 16, chips and inner segmented corners stay tight.
private val MakerPlayShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun MakerPlayTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    themeAccent: ThemeAccent = ThemeAccent.SYSTEM,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colors = accentColorScheme(themeAccent, darkTheme)
        ?: if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            context.findActivity()?.window?.let { window ->
                window.statusBarColor = colors.surface.toArgb()
                window.navigationBarColor = Color.Transparent.toArgb()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    window.navigationBarDividerColor = Color.Transparent.toArgb()
                }
                WindowCompat.setDecorFitsSystemWindows(window, false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }
                val insetsController = WindowCompat.getInsetsController(window, view)
                insetsController.isAppearanceLightStatusBars = !darkTheme
                insetsController.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
    MaterialTheme(
        colorScheme = colors,
        typography = MakerPlayTypography,
        shapes = MakerPlayShapes,
        content = content,
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Fixed accent palettes; null means "use the system dynamic colors". */
private fun accentColorScheme(
    accent: ThemeAccent,
    darkTheme: Boolean,
): androidx.compose.material3.ColorScheme? = when (accent) {
    ThemeAccent.SYSTEM -> null
    ThemeAccent.VIOLET -> if (darkTheme) {
        darkColorScheme(
            primary = Color(0xFFCDBDFF),
            onPrimary = Color(0xFF381E72),
            primaryContainer = Color(0xFF4F378B),
            onPrimaryContainer = Color(0xFFE9DDFF),
            secondary = Color(0xFFCCC2DC),
            tertiary = Color(0xFFEFB8C8),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF6750A4),
            onPrimary = Color(0xFFFFFFFF),
            primaryContainer = Color(0xFFE9DDFF),
            onPrimaryContainer = Color(0xFF22005D),
            secondary = Color(0xFF625B71),
            tertiary = Color(0xFF7D5260),
        )
    }
    ThemeAccent.TEAL -> if (darkTheme) {
        darkColorScheme(
            primary = Color(0xFF7FD8D2),
            onPrimary = Color(0xFF003735),
            primaryContainer = Color(0xFF00504D),
            onPrimaryContainer = Color(0xFF9BF2EC),
            secondary = Color(0xFFB0CCC8),
            tertiary = Color(0xFFA8C8E8),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF006A66),
            onPrimary = Color(0xFFFFFFFF),
            primaryContainer = Color(0xFF9BF2EC),
            onPrimaryContainer = Color(0xFF00201E),
            secondary = Color(0xFF4A6360),
            tertiary = Color(0xFF3E637E),
        )
    }
    ThemeAccent.AMBER -> if (darkTheme) {
        darkColorScheme(
            primary = Color(0xFFFFC46B),
            onPrimary = Color(0xFF432C00),
            primaryContainer = Color(0xFF5F4100),
            onPrimaryContainer = Color(0xFFFFDDB0),
            secondary = Color(0xFFD8C2A0),
            tertiary = Color(0xFFB8D0A8),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF7A5901),
            onPrimary = Color(0xFFFFFFFF),
            primaryContainer = Color(0xFFFFDDB0),
            onPrimaryContainer = Color(0xFF271900),
            secondary = Color(0xFF6B5D43),
            tertiary = Color(0xFF4C6540),
        )
    }
    ThemeAccent.ROSE -> if (darkTheme) {
        darkColorScheme(
            primary = Color(0xFFFFB1C8),
            onPrimary = Color(0xFF5E1132),
            primaryContainer = Color(0xFF7D2949),
            onPrimaryContainer = Color(0xFFFFD9E3),
            secondary = Color(0xFFE0BFC8),
            tertiary = Color(0xFFF0C29A),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF9C3D5E),
            onPrimary = Color(0xFFFFFFFF),
            primaryContainer = Color(0xFFFFD9E3),
            onPrimaryContainer = Color(0xFF3E001D),
            secondary = Color(0xFF75565F),
            tertiary = Color(0xFF7C5733),
        )
    }
    // True-black surfaces for OLED; accent stays neutral so games pop.
    ThemeAccent.AMOLED -> if (darkTheme) {
        darkColorScheme(
            primary = Color(0xFFE3E3E3),
            onPrimary = Color(0xFF1A1A1A),
            primaryContainer = Color(0xFF2A2A2A),
            onPrimaryContainer = Color(0xFFE3E3E3),
            secondary = Color(0xFFC8C8C8),
            tertiary = Color(0xFFB8C8E8),
            background = Color(0xFF000000),
            onBackground = Color(0xFFE8E8E8),
            surface = Color(0xFF000000),
            onSurface = Color(0xFFE8E8E8),
            surfaceVariant = Color(0xFF1C1C1C),
            onSurfaceVariant = Color(0xFFB8B8B8),
            surfaceContainerLowest = Color(0xFF000000),
            surfaceContainerLow = Color(0xFF0A0A0A),
            surfaceContainer = Color(0xFF121212),
            surfaceContainerHigh = Color(0xFF1A1A1A),
            surfaceContainerHighest = Color(0xFF242424),
            outline = Color(0xFF5A5A5A),
            outlineVariant = Color(0xFF333333),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF1A1A1A),
            onPrimary = Color(0xFFFFFFFF),
            primaryContainer = Color(0xFFE3E3E3),
            onPrimaryContainer = Color(0xFF1A1A1A),
            secondary = Color(0xFF4A4A4A),
            tertiary = Color(0xFF3E567E),
        )
    }
}
