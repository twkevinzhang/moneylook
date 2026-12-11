package tw.kevinzhang.moneylook.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import tw.kevinzhang.moneylook.ui.transactions.ComparisonTone

/** Blue reads as good news and orange as bad news; both stay distinct for red/green blindness. */
@Composable
fun favorableColor(): Color = if (isDarkSurface()) Color(0xFF8CC4FF) else Color(0xFF1D63C4)

@Composable
fun unfavorableColor(): Color = if (isDarkSurface()) Color(0xFFF4AE63) else Color(0xFF9A4F05)

@Composable
fun ComparisonTone.color(): Color = when (this) {
    ComparisonTone.FAVORABLE -> favorableColor()
    ComparisonTone.UNFAVORABLE -> unfavorableColor()
    ComparisonTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun isDarkSurface(): Boolean = MaterialTheme.colorScheme.background.luminance() < 0.5f
