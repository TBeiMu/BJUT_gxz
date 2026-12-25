package io.github.tbeimu.gongxiaozhu.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.testTag

@Composable
internal fun TrafficWaterIcon(fraction: Float?, available: Boolean, modifier: Modifier = Modifier) {
    val color = if (available) gxz.availableColor else gxz.accent
    val animated = if (fraction != null && !LocalReducedMotion.current) {
        animateFloatAsState(fraction, tween(Motion.LONG, easing = Motion.Emphasized), label = "trafficLevel")
    } else null
    Canvas(modifier.testTag(if (available) "water_available" else "water_used")) {
        val level = animated?.value ?: fraction
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            val middle = Offset(12f, 12f)
            val radius = 9.6f
            drawCircle(color, radius, middle, alpha = .07f)
            when {
                level == null -> drawLine(color, Offset(8f, 12f), Offset(16f, 12f), 1.9f, StrokeCap.Round)
                level >= 1f -> drawCircle(color, radius, middle)
                level > 0f -> clipPath(Path().apply { addOval(Rect(middle, radius)) }) {
                    // Taper the crests near empty and full so they never imply an extra reserve.
                    val amplitude = minOf(1f, level * 6f, (1f - level) * 6f)
                    val surface = 12f + (1f - 2f * level) * radius
                    fun y(offset: Float) = surface + offset * amplitude
                    scale(if (available) -1f else 1f, 1f, pivot = middle) {
                        drawPath(Path().apply {
                            moveTo(0f, y(-1f))
                            quadraticTo(6f, y(-4f), 11f, y(-1f))
                            quadraticTo(16f, y(2f), 24f, y(-3f))
                            lineTo(24f, 24f); lineTo(0f, 24f); close()
                        }, color, alpha = .38f)
                        drawPath(Path().apply {
                            moveTo(0f, y(.6f))
                            cubicTo(5.2f, y(2.6f), 8.3f, y(2.95f), 12f, y(.1f))
                            cubicTo(15.7f, y(-2.75f), 19f, y(-2.2f), 24f, y(-1.1f))
                            lineTo(24f, 24f); lineTo(0f, 24f); close()
                        }, color)
                    }
                }
            }
            drawCircle(color, radius, middle, style = Stroke(1.72f))
        }
    }
}
