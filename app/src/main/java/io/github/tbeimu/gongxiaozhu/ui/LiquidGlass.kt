package io.github.tbeimu.gongxiaozhu.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sqrt

internal val LocalGlassBackdrop = staticCompositionLocalOf<ScheduleBackdrop?> { null }

// Only a sharp photo needs a second, softened display list. All visible surfaces share it.
internal fun Modifier.recordFrost(frost: ScheduleBackdrop?, source: ScheduleBackdrop, blurDp: Int): Modifier {
    if (frost == null) return this
    return onGloballyPositioned { frost.origin = it.positionInRoot() }.drawWithCache {
        // Gaussian blur variances add. Keep the glass continuous as the photo slider passes 12 dp.
        val radius = sqrt(144f - blurDp * blurDp).dp.toPx()
        frost.layer.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
        onDrawWithContent {
            drawContent()
            frost.layer.record { drawLayer(source.layer) }
        }
    }
}

internal fun liquidLights(preset: WallpaperPreset, system: List<Color>?, dark: Boolean): List<Color> {
    if (dark && system.isNullOrEmpty()) {
        // Separate night hues retain chroma without raising the black level.
        return when (preset) {
            WallpaperPreset.BLUE_CYAN -> listOf(0xFF20436C, 0xFF104151, 0xFF443254)
            WallpaperPreset.MINT -> listOf(0xFF104B49, 0xFF174055, 0xFF414431)
            WallpaperPreset.LAVENDER -> listOf(0xFF393166, 0xFF173D60, 0xFF522946)
            WallpaperPreset.PINK -> listOf(0xFF542640, 0xFF3D2854, 0xFF572F2B)
            WallpaperPreset.APRICOT -> listOf(0xFF543524, 0xFF402641, 0xFF602B38)
            WallpaperPreset.GRAY -> listOf(0xFF2F3946, 0xFF232F38, 0xFF344253)
        }.map { Color(it) }
    }
    val colors = system?.takeIf { it.isNotEmpty() } ?: (wallpaperPresetSwatch(preset).take(2) + wallpaperPresetBloom(preset))
    val paper = if (dark) Color(0xFF101523) else Color(0xFFF1F6FC)
    return List(3) { index ->
        val source = colors[index % colors.size]
        lerp(paper, source, if (dark) .23f else if (system.isNullOrEmpty()) .93f else .34f)
    }
}

internal fun DrawScope.drawLiquidLights(colors: List<Color>, dark: Boolean) {
    val w = size.width
    val h = size.height
    val span = maxOf(w, h * .62f)
    fun pool(color: Color, x: Float, y: Float, radius: Float) {
        drawRect(Brush.radialGradient(listOf(color, color.copy(alpha = 0f)), Offset(w * x, h * y), radius * span))
    }
    if (dark) drawRect(Color(0xFF090F1D))
    pool(colors[0], .04f, .16f, .78f)
    pool(colors[2], .98f, .42f, .66f)
    pool(colors[1], .15f, .83f, .69f)
    pool(colors[0], 1f, 1.04f, .68f)
    // A long, curved band of light gives the lens a contour to bend even on a plain wallpaper.
    val arc = Path().apply {
        moveTo(-w * .1f, h * .56f)
        cubicTo(w * .25f, h * .38f, w * .72f, h * .54f, w * 1.1f, h * .05f)
        lineTo(w * 1.1f, h * .92f)
        cubicTo(w * .72f, h * .64f, w * .34f, h * .95f, -w * .1f, h * .76f)
        close()
    }
    drawPath(arc, Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = if (dark) .062f else .35f),
        Color.Transparent), Offset(0f, h * .22f), Offset(w, h * .83f)))
}

internal fun liquidRim(dark: Boolean) = Brush.linearGradient(
    0f to Color.White.copy(alpha = if (dark) .52f else 1f),
    .32f to Color.White.copy(alpha = if (dark) .10f else .54f),
    .62f to Color(0xFF7293B1).copy(alpha = if (dark) .18f else .25f),
    1f to Color.White.copy(alpha = if (dark) .32f else .94f),
)

internal fun Modifier.liquidSurface(palette: GxzPalette, shape: Shape, dock: Boolean): Modifier = composed {
    val source = LocalGlassBackdrop.current
    val tint = if (dock) palette.glassDock else palette.glass
    val rim = remember(palette.dark) { liquidRim(palette.dark) }
    val edge = if (dock) 1.dp else .8.dp
    if (tint.alpha == 0f) return@composed clip(shape).border(edge, rim, shape)
    var origin by remember { mutableStateOf(Offset.Zero) }
    val shadow = Shadow(radius = if (dock) 12.dp else 7.dp, offset = DpOffset(0.dp, if (dock) 4.dp else 2.dp),
        color = if (palette.dark) Color.Black else Color(0xFF294574),
        alpha = (if (palette.dark) .20f else if (dock) .14f else .08f) * (tint.alpha * 4).coerceAtMost(1f))
    onGloballyPositioned { origin = it.positionInRoot() }.dropShadow(shape, shadow).clip(shape)
        .border(edge, rim, shape).drawWithCache {
            val dark = palette.dark
            val strength = if (dark) .075f else .28f
            val shine = Brush.linearGradient(0f to Color.White.copy(alpha = strength),
                .45f to Color.White.copy(alpha = strength * .09f), .78f to Color.Transparent,
                1f to Color.White.copy(alpha = strength * .5f))
            val bevel = Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) .09f else .22f),
                Color.Transparent, Color(0xFF334969).copy(alpha = if (dark) .18f else .065f)))
            val lens = (shape.createOutline(size, layoutDirection, this) as? Outline.Rounded)?.roundRect
            val lip = minOf((if (dock) 5.dp else 3.dp).toPx(), size.minDimension / 4f)
            val core = lens?.let {
                val r = (it.topLeftCornerRadius.x - lip).coerceAtLeast(0f)
                Path().apply { addRoundRect(RoundRect(lip, lip, size.width - lip, size.height - lip, CornerRadius(r))) }
            }
            onDrawBehind {
                if (source != null && tint.alpha < 1f && size.minDimension > 0f) {
                    val delta = source.origin - origin
                    // Two concentric samples: stronger magnification in the curved rim, gentle through the centre.
                    fun sample(inset: Float) {
                        scale(1 + inset / size.width, 1 + inset / size.height, center) {
                            translate(delta.x, delta.y) { drawLayer(source.layer) }
                        }
                    }
                    if (core == null) sample(lip) else {
                        sample(lip * 4f)
                        clipPath(core) { sample(lip) }
                    }
                }
                drawRect(tint)
                drawRect(shine, alpha = (tint.alpha * 4).coerceAtMost(1f))
                if (lens != null) drawRoundRect(bevel, cornerRadius = lens.topLeftCornerRadius, style = Stroke(lip * 2),
                    alpha = (tint.alpha * 4).coerceAtMost(1f))
            }
        }
}

// Reuse the button’s own press lifecycle. Scroll cancellation, disabled state, keyboard
// focus and hit testing stay with the original control, including inside lazy lists.
@Composable
internal fun glassIndication(palette: GxzPalette) =
    if (!palette.liquidGlassEnabled || LocalReducedMotion.current || palette.glass.alpha == 0f) LocalIndication.current
    else GlassIndication(palette.dark)

private data class GlassIndication(val dark: Boolean) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource) = GlassHighlight(interactionSource, dark)
}

private class GlassHighlight(private val source: InteractionSource, private val dark: Boolean) :
    Modifier.Node(), DrawModifierNode {
    private var light = Animatable(0f)
    private var point by mutableStateOf(Offset.Unspecified)
    private var focused by mutableStateOf(false)

    override fun onDetach() {
        light = Animatable(0f)
        focused = false
    }

    override fun onAttach() {
        coroutineScope.launch {
            var pulse: Job? = null
            source.interactions.collect { event ->
                when (event) {
                    is PressInteraction.Press -> {
                        pulse?.cancel()
                        point = event.pressPosition
                        pulse = launch { light.animateTo(1f, tween(75)) }
                    }
                    is PressInteraction.Release -> {
                        // Even a tap that starts and finishes in a single frame gets a short glint.
                        val attack = pulse
                        pulse = launch { attack?.join(); light.animateTo(0f, tween(270)) }
                    }
                    is PressInteraction.Cancel -> {
                        pulse?.cancel()
                        pulse = launch { light.animateTo(0f, tween(65)) }
                    }
                    is FocusInteraction.Focus -> focused = true
                    is FocusInteraction.Unfocus -> focused = false
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        if (focused) drawRoundRect((if (dark) Color.White else Color.Black).copy(alpha = .65f), cornerRadius = CornerRadius(16.dp.toPx()),
            style = Stroke(3.dp.toPx()))
        val level = light.value
        if (level <= 0f) return drawContent()
        val origin = if (point.isSpecified) point else center
        val radius = (68 + level * 38).dp.toPx()
        val glow = Brush.radialGradient(listOf(Color.White.copy(alpha = if (dark) .14f else .45f),
            Color(0xFFAEDCFF).copy(alpha = if (dark) .075f else .18f), Color.Transparent), origin, radius)
        drawRect(glow, alpha = level)
        drawContent()
    }
}

@Composable
internal fun LiquidSelection(index: Int, count: Int, palette: GxzPalette, modifier: Modifier) {
    val reduced = LocalReducedMotion.current
    val dark = palette.dark
    val front = animateFloatAsState(index.toFloat(), Motion.snappy(), label = "选中背景")
    val tail = animateFloatAsState(index.toFloat(), Motion.soft(), label = "玻璃回弹")
    Canvas(modifier) {
        val slot = size.width / count
        val inset = 4.dp.toPx()
        val x = if (reduced) index.toFloat() else front.value.coerceIn(0f, count - 1f)
        val stretch = if (reduced) 0f else (tail.value - x).coerceIn(-.32f, .32f)
        val start = (x + minOf(stretch, 0f)) * slot + inset
        val width = (1 + abs(stretch)) * slot - inset * 2
        val squeeze = abs(stretch) * 5.dp.toPx()
        val top = Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - start - width else start, inset + squeeze)
        val bounds = Size(width, size.height - 2 * top.y)
        val radius = CornerRadius(bounds.height / 2)
        val middle = top + Offset(width / 2, bounds.height / 2)
        val fill = Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) .20f else .85f),
            Color.White.copy(alpha = if (dark) .085f else .46f), Color.White.copy(alpha = if (dark) .14f else .68f)),
            top.y, top.y + bounds.height)
        drawRoundRect(fill, top, bounds, radius)
        val edge = Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) .52f else 1f),
            Color.White.copy(alpha = .12f), Color.White.copy(alpha = if (dark) .32f else .95f)),
            top, top + Offset(width, bounds.height))
        drawRoundRect(edge, top, bounds, radius, style = Stroke(.85.dp.toPx()))
        // Keep the indicator exactly centred in the moving lens, including during a reversal.
        drawCircle(palette.accent, 2.dp.toPx(), Offset(middle.x, size.height - 11.dp.toPx()))
    }
}
