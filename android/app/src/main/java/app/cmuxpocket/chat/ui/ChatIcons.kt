package app.cmuxpocket.chat.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Thin line icons drawn after the Claude Android app; Material's filled set is much heavier. */
internal object ChatIcons {
    private fun line(path: String) = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(
            addPathNodes(path), stroke = SolidColor(Color.White), strokeLineWidth = 1.6f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
        ).build()

    val Menu = line("M2 9H22M2 19H14")
    // Tiny circles: the stroke fills them to dots.
    val More = line("M12 3.2A.8 .8 0 0 1 12 4.8A.8 .8 0 0 1 12 3.2M12 11.2A.8 .8 0 0 1 12 12.8A.8 .8 0 0 1 12 11.2M12 19.2A.8 .8 0 0 1 12 20.8A.8 .8 0 0 1 12 19.2")
    val Plus = line("M12 4V20M4 12H20")
    val Mic = line("M12 3A3.5 3.5 0 0 1 15.5 6.5V11A3.5 3.5 0 0 1 8.5 11V6.5A3.5 3.5 0 0 1 12 3ZM5 11.5A7 7 0 0 0 19 11.5M12 18.5V21.5")
    val Up = line("M12 20.5V3.5M5 10.5L12 3.5L19 10.5")
    val Down = line("M12 3.5V20.5M5 13.5L12 20.5L19 13.5")
    val Back = line("M21 12H3M10 5L3 12L10 19")
    val Close = line("M4 4L20 20M20 4L4 20")
    val Right = line("M9 5L16 12L9 19")
    val Check = line("M3 14L9 20L21 3.5")
    val Camera = line("M4 6.5H7.5L9.5 3.5H14.5L16.5 6.5H20A2 2 0 0 1 22 8.5V18.5A2 2 0 0 1 20 20.5H4A2 2 0 0 1 2 18.5V8.5A2 2 0 0 1 4 6.5ZM12 9.5A3.5 3.5 0 0 1 12 16.5A3.5 3.5 0 0 1 12 9.5")
    val Photo = line("M5 2.5H19A2.5 2.5 0 0 1 21.5 5V19A2.5 2.5 0 0 1 19 21.5H5A2.5 2.5 0 0 1 2.5 19V5A2.5 2.5 0 0 1 5 2.5ZM15.5 6.5A2 2 0 0 1 15.5 10.5A2 2 0 0 1 15.5 6.5M2.5 15.5L8 12L16.5 21.5")
    val File = line("M10 21.5H6A2 2 0 0 1 4 19.5V4.5A2 2 0 0 1 6 2.5H14L20 8.5V11M14 2.5V8.5H20M17.5 13.5A4 4 0 0 1 17.5 21.5A4 4 0 0 1 17.5 13.5M17.5 19.3V15.7M16 17.2L17.5 15.7L19 17.2")
    val Bolt = line("M14 2.5L4.5 13.5H10.5L9.5 21.5L19.5 10.5H13.5Z")
    val Hand = line("M7 13V6A1.5 1.5 0 0 1 10 6V11M10 10.5V4A1.5 1.5 0 0 1 13 4V10.5M13 10.5V5A1.5 1.5 0 0 1 16 5V11M16 11V7.5A1.5 1.5 0 0 1 19 7.5V14.5A7 7 0 0 1 12 21.5C8.5 21.5 7 20 5.5 17.5L3 13.2A1.5 1.5 0 0 1 5.5 11.5L7 13.5")
    val Code = line("M6.5 7L1.5 12L6.5 17M17.5 7L22.5 12L17.5 17M13.5 3.5L10.5 20.5")
    val Plan = line("M18 15V4.5A2 2 0 0 0 16 2.5H6A2 2 0 0 0 4 4.5V19A2.5 2.5 0 0 0 6.5 21.5H18.5A2.5 2.5 0 0 0 21 19V15.5H10.5V19A2 2 0 0 1 6.5 21.5M8 7H13M8 11H11")
}
