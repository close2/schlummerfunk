package monster.hexe.schlummerfunk.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlin.random.Random

val Good = Color(0xFF8FD9A8)
val Warn = Color(0xFFFFD58A)
val Bad = Color(0xFFFF8A80)

/** Always dark: this app is used in dark rooms. */
@Composable
fun AppTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Color(0xFFFFD58A), onPrimary = Color(0xFF3A2A00),
        primaryContainer = Color(0xFF4A3B14), onPrimaryContainer = Color(0xFFFFE9BF),
        secondary = Color(0xFF9DB4FF), onSecondary = Color(0xFF0F1B45),
        secondaryContainer = Color(0xFF2C3866), onSecondaryContainer = Color(0xFFDCE3FF),
        background = Color(0xFF101428), onBackground = Color(0xFFE4E6F2),
        surface = Color(0xFF101428), onSurface = Color(0xFFE4E6F2),
        surfaceVariant = Color(0xFF252B4A), onSurfaceVariant = Color(0xFFBFC4DC),
        outline = Color(0xFF4A527C), outlineVariant = Color(0xFF333A60),
        surfaceContainerHighest = Color(0xFF1B2140), surfaceContainerHigh = Color(0xFF1B2140), surfaceContainer = Color(0xFF1B2140),
        error = Bad, onError = Color(0xFF450A06),
    ),
    content = content,
)

private val Sky = Brush.verticalGradient(listOf(Color(0xFF1C2350), Color(0xFF101428), Color(0xFF0B0E1D)))
private val Stars = Random(7).let { r -> List(46) { floatArrayOf(r.nextFloat(), r.nextFloat() * r.nextFloat(), r.nextFloat()) } }

/** Background of all screens: more stars at the top, none that could be mistaken for a message. */
fun Modifier.nightSky() = drawBehind {
    drawRect(Sky)
    for ((x, y, s) in Stars) drawCircle(Color.White.copy(alpha = 0.08f + 0.22f * s), (0.6f + s).dp.toPx(), Offset(x * size.width, y * size.height * 0.7f))
}
