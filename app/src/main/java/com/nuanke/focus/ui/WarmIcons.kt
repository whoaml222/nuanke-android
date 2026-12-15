package com.nuanke.focus.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Small matching line icons for the few symbols missing from material-icons-core. */
object WarmIcons {
    private fun outline(name: String, draw: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = draw)
        }.build()

    private fun PathBuilder.dial(top: Float) {
        moveTo(12f, top)
        curveTo(23.6f, top, 23.6f, 21.5f, 12f, 21.5f)
        curveTo(0.4f, 21.5f, 0.4f, top, 12f, top)
        close()
    }

    val Timer by lazy { outline("Timer") {
        dial(5f)
        moveTo(10f, 2f); horizontalLineTo(14f)
        moveTo(18f, 7f); lineTo(20f, 5f)
        moveTo(12f, 9f); verticalLineTo(13.5f); lineTo(15f, 15f)
    } }
    val Clock by lazy { outline("Clock") {
        dial(2.5f)
        moveTo(12f, 7f); verticalLineTo(12f); lineTo(15.5f, 14f)
    } }
    val Shield by lazy { outline("Shield") {
        moveTo(12f, 2f); lineTo(20f, 5.5f); verticalLineTo(10.5f)
        curveTo(20f, 16f, 16f, 20f, 12f, 22f)
        curveTo(8f, 20f, 4f, 16f, 4f, 10.5f)
        verticalLineTo(5.5f); close()
        moveTo(8.5f, 11.5f); lineTo(11f, 14f); lineTo(15.5f, 9f)
    } }
    val Chart by lazy { outline("Chart") {
        moveTo(5f, 19f); verticalLineTo(11f)
        moveTo(12f, 19f); verticalLineTo(4f)
        moveTo(19f, 19f); verticalLineTo(9f)
    } }
    val Diary by lazy { outline("Diary") {
        moveTo(5f, 3f); horizontalLineTo(17f); curveTo(19f, 3f, 20f, 4f, 20f, 6f)
        verticalLineTo(18f); curveTo(20f, 20f, 19f, 21f, 17f, 21f)
        horizontalLineTo(5f); close()
        moveTo(9f, 3f); verticalLineTo(21f)
        moveTo(12.5f, 9f); horizontalLineTo(16f)
        moveTo(12.5f, 13f); horizontalLineTo(15f)
    } }
    val Photo by lazy { outline("Photo") {
        moveTo(12f, 4f); horizontalLineTo(5f); curveTo(3f, 4f, 3f, 5f, 3f, 6f)
        verticalLineTo(18f); curveTo(3f, 19f, 3f, 20f, 5f, 20f)
        horizontalLineTo(19f); curveTo(20f, 20f, 21f, 19f, 21f, 18f)
        verticalLineTo(12f)
        moveTo(3f, 17f); lineTo(9f, 11f); lineTo(14f, 16f); lineTo(17f, 13f); lineTo(21f, 17f)
        moveTo(18f, 2f); verticalLineTo(8f)
        moveTo(15f, 5f); horizontalLineTo(21f)
    } }
    val Sprout by lazy { outline("Sprout") {
        moveTo(12f, 21f); verticalLineTo(14f)
        curveTo(12f, 6f, 16f, 4f, 22f, 3f)
        curveTo(22f, 10f, 19f, 13f, 12f, 14f)
        moveTo(12f, 18f); curveTo(6f, 18f, 2f, 15f, 2f, 9f)
        curveTo(8f, 9f, 12f, 12f, 12f, 18f)
    } }
}
