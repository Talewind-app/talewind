package app.talewind

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.core.graphics.ColorUtils

/** Material's standard colors, or the same roles and tones built around the choice's hue. */
fun colorsOf(choice: ColorChoice, dark: Boolean): ColorScheme {
    val hue = choice.hue ?: return if (dark) darkColorScheme() else lightColorScheme()
    fun palette(hue: Float, chroma: Float) = { tone: Int -> Color(ColorUtils.M3HCTToColor(hue % 360, chroma, tone.toFloat())) }
    val main = palette(hue, 48f)
    val second = palette(hue, 16f)
    val third = palette(hue + 60, 24f)
    val plain = palette(hue, 6f)
    val muted = palette(hue, 8f)
    return if (dark) {
        darkColorScheme(
            primary = main(80), onPrimary = main(20), primaryContainer = main(30), onPrimaryContainer = main(90), inversePrimary = main(40),
            secondary = second(80), onSecondary = second(20), secondaryContainer = second(30), onSecondaryContainer = second(90),
            tertiary = third(80), onTertiary = third(20), tertiaryContainer = third(30), onTertiaryContainer = third(90),
            background = plain(6), onBackground = plain(90), surface = plain(6), onSurface = plain(90),
            surfaceVariant = muted(30), onSurfaceVariant = muted(80), surfaceTint = main(80),
            inverseSurface = plain(90), inverseOnSurface = plain(20), outline = muted(60), outlineVariant = muted(30),
            surfaceBright = plain(24), surfaceDim = plain(6), surfaceContainerLowest = plain(4), surfaceContainerLow = plain(10),
            surfaceContainer = plain(12), surfaceContainerHigh = plain(17), surfaceContainerHighest = plain(22),
        )
    } else {
        lightColorScheme(
            primary = main(40), onPrimary = main(100), primaryContainer = main(90), onPrimaryContainer = main(10), inversePrimary = main(80),
            secondary = second(40), onSecondary = second(100), secondaryContainer = second(90), onSecondaryContainer = second(10),
            tertiary = third(40), onTertiary = third(100), tertiaryContainer = third(90), onTertiaryContainer = third(10),
            background = plain(98), onBackground = plain(10), surface = plain(98), onSurface = plain(10),
            surfaceVariant = muted(90), onSurfaceVariant = muted(30), surfaceTint = main(40),
            inverseSurface = plain(20), inverseOnSurface = plain(95), outline = muted(50), outlineVariant = muted(80),
            surfaceBright = plain(98), surfaceDim = plain(87), surfaceContainerLowest = plain(100), surfaceContainerLow = plain(96),
            surfaceContainer = plain(94), surfaceContainerHigh = plain(92), surfaceContainerHighest = plain(90),
        )
    }
}
