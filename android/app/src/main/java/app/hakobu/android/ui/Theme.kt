package app.hakobu.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

private val Dark = darkColorScheme(
    primary = Color(0xFFE0B252),
    onPrimary = Color(0xFF1A1405),
    primaryContainer = Color(0xFF3B2F14),
    onPrimaryContainer = Color(0xFFF7E6BC),
    secondaryContainer = Color(0xFF33291A),
    onSecondaryContainer = Color(0xFFF4EBDA),
    background = Color(0xFF0B0D12),
    onBackground = Color(0xFFEEF1F6),
    surface = Color(0xFF0B0D12),
    onSurface = Color(0xFFEEF1F6),
    onSurfaceVariant = Color(0xFF9AA3B5),
    surfaceContainerLowest = Color(0xFF0F1219),
    surfaceContainerLow = Color(0xFF11141B),
    surfaceContainer = Color(0xFF11141B),
    surfaceContainerHigh = Color(0xFF151922),
    surfaceContainerHighest = Color(0xFF222A3B),
    outline = Color(0xFF2E3546),
    outlineVariant = Color(0xFF262D3D),
    error = Color(0xFFFF9A8F),
)

private val Light = lightColorScheme(
    primary = Color(0xFF94650F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF6E7C4),
    onPrimaryContainer = Color(0xFF3A2805),
    secondaryContainer = Color(0xFFF3E9D4),
    background = Color(0xFFF6F7FA),
    surface = Color(0xFFF6F7FA),
    onSurfaceVariant = Color(0xFF586074),
    surfaceContainerLowest = Color(0xFFEDEFF4),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    surfaceContainerHighest = Color(0xFFE3E7EF),
    outline = Color(0xFFC9CFDB),
    outlineVariant = Color(0xFFDDE1E9),
    error = Color(0xFFC62828),
)

private val HakobuType = Typography().let { t ->
    t.copy(
        headlineMedium = t.headlineMedium.copy(fontWeight = FontWeight.Bold, fontSize = 30.sp, letterSpacing = (-0.5).sp),
        headlineSmall = t.headlineSmall.copy(fontWeight = FontWeight.Bold, fontSize = 24.sp),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.Medium),
        labelLarge = t.labelLarge.copy(fontWeight = FontWeight.Medium),
    )
}

private val HakobuShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(22.dp),
)

@Composable
fun HakobuTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = HakobuType,
        shapes = HakobuShapes,
        content = content,
    )
}

/** Small secondary text. */
val MutedSmall: TextStyle @Composable get() = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)

/** The gold of the app icon. */
val HakobuGold = Color(0xFFD9A93F)
val HakobuGoldDeep = Color(0xFFB07A1C)

/** Brush-stroke face of the icon (Yuji Boku, SIL OFL), cut down to the letters the title uses. */
val BrushFont = androidx.compose.ui.text.font.FontFamily(androidx.compose.ui.text.font.Font(app.hakobu.android.R.font.yuji_boku_title))

private val GoldBrush = androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFFF3D27A), HakobuGold, HakobuGoldDeep))

/** The centered "運 Hakobu" title in gold brush strokes, with a thin stroke underneath. */
@Composable
fun HakobuTitle(modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier) {
    androidx.compose.foundation.layout.Column(modifier, horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            androidx.compose.material3.Text(
                "運",
                style = TextStyle(fontFamily = BrushFont, fontSize = 40.sp, brush = GoldBrush),
                modifier = androidx.compose.ui.Modifier.semantics { contentDescription = "" },
            )
            androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.width(10.dp))
            androidx.compose.material3.Text(
                "Hakobu",
                style = TextStyle(fontFamily = BrushFont, fontSize = 36.sp, letterSpacing = 1.sp, brush = GoldBrush),
            )
        }
        androidx.compose.foundation.layout.Box(
            androidx.compose.ui.Modifier.padding(top = 2.dp).width(150.dp).height(2.dp).background(
                androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Transparent, HakobuGold.copy(alpha = 0.8f), Color.Transparent)),
            ),
        )
    }
}
