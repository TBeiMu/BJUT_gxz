package io.github.tbeimu.gongxiaozhu.ui

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.ui.draw.shadow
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
    if (system.isNullOrEmpty()) return when (preset) {
        WallpaperPreset.BLUE_CYAN -> if (dark) listOf(Color(0xFF152B40), Color(0xFF264563), Color(0xFF213D5F))
            else listOf(Color(0xFFFFFFFF), Color(0xFFBBDCF8), Color(0xFFCCE6FF))
        WallpaperPreset.MINT -> if (dark) listOf(Color(0xFF0D2024), Color(0xFF144B45), Color(0xFF163B38))
            else listOf(Color(0xFFF4FFFC), Color(0xFFBAECDC), Color(0xFFD6F5E7))
        WallpaperPreset.LAVENDER -> if (dark) listOf(Color(0xFF281C27), Color(0xFF522E40), Color(0xFF412832))
            else listOf(Color(0xFFFFFCFA), Color(0xFFFFCFD8), Color(0xFFFFE5DB))
        WallpaperPreset.PINK -> if (dark) listOf(Color(0xFF211C36), Color(0xFF3F3560), Color(0xFF512A43))
            else listOf(Color(0xFFFBF8FF), Color(0xFFDECFFF), Color(0xFFFFD7E6))
        WallpaperPreset.APRICOT -> if (dark) listOf(Color(0xFF071427), Color(0xFF123B60), Color(0xFF092645))
            else listOf(Color(0xFFC3D9F1), Color(0xFFE9F5FF), Color(0xFFB5D6F5))
        WallpaperPreset.GRAY -> if (dark) listOf(Color(0xFF1C2859), Color(0xFF080B21), Color(0xFF101336))
            else listOf(Color(0xFFDBE1FF), Color(0xFFBFC6ED), Color(0xFFC9D6FF))
    }
    val colors = system
    val paper = if (dark) Color(0xFF101523) else Color(0xFFF1F6FC)
    return List(3) { index ->
        val source = colors[index % colors.size]
        lerp(paper, source, if (dark) .23f else .34f)
    }
}

internal val WallpaperPreset.glassTitle: String
    get() = when (this) {
        WallpaperPreset.BLUE_CYAN -> "冰蓝留白"
        WallpaperPreset.MINT -> "薄荷微光"
        WallpaperPreset.LAVENDER -> "白桃雾"
        WallpaperPreset.PINK -> "柔彩渐变"
        WallpaperPreset.APRICOT -> "深海蓝"
        WallpaperPreset.GRAY -> "午夜靛蓝"
    }

// Normalise both axes so the picker, preview and timetable share the same composition.
internal fun DrawScope.drawGlassPreset(preset: WallpaperPreset, colors: List<Color>) {
    val w = size.width
    val h = size.height
    if (w <= 0f || h <= 0f) return
    val (base, first, second) = colors
    drawRect(base)
    scale(w / h, 1f, Offset.Zero) {
        fun glow(color: Color, x: Float, y: Float, radius: Float) {
            drawRect(Brush.radialGradient(listOf(color, color.copy(alpha = 0f)),
                Offset(x * h, y * h), radius * h), size = Size(h, h))
        }
        when (preset) {
            WallpaperPreset.BLUE_CYAN, WallpaperPreset.GRAY -> drawRect(Brush.radialGradient(
                listOf(base, base, second, first), Offset(.5f * h, .46f * h), .72f * h), size = Size(h, h))
            WallpaperPreset.MINT -> {
                glow(first, .05f, .02f, 1.05f)
                glow(second, .95f, 1f, .82f)
            }
            WallpaperPreset.LAVENDER -> {
                glow(second, .82f, 1f, .92f)
                glow(first, 0f, .93f, 1.05f)
            }
            WallpaperPreset.PINK -> {
                glow(first, 0f, .08f, .88f)
                glow(second, 1f, .86f, .95f)
            }
            WallpaperPreset.APRICOT -> drawRect(Brush.verticalGradient(listOf(base, second, first)),
                size = Size(h, h))
        }
    }
}

internal fun DrawScope.drawLiquidLights(colors: List<Color>, dark: Boolean) {
    val w = size.width
    val h = size.height
    if (w <= 0f || h <= 0f) return
    val span = maxOf(w, h * .62f)
    fun pool(color: Color, x: Float, y: Float, radius: Float) {
        drawRect(Brush.radialGradient(listOf(color, color.copy(alpha = 0f)), Offset(w * x, h * y), radius * span))
    }
    if (dark) drawRect(Color(0xFF090F1D))
    pool(colors[0], .08f, .17f, .86f)
    pool(colors[2], .94f, .46f, .64f)
    pool(colors[1], .1f, .82f, .78f)
    pool(colors[0], .94f, 1f, .72f)
    // Elliptical arcs give the lens a contour to bend even on an untextured preset.
    // Both the miniature and the full page use the same normalised coordinates.
    scale(w / h, 1f, Offset.Zero) {
        fun arc(x: Float, y: Float, radius: Float, color: Color, gain: Float) {
            val glow = Color.White.copy(alpha = (if (dark) .20f else .72f) * gain)
            val shade = if (dark) color else lerp(color, Color(0xFF38609A), .28f)
            val band = Brush.radialGradient(
                0f to Color.Transparent, .63f to Color.Transparent,
                .85f to shade.copy(alpha = .42f * gain), .90f to shade.copy(alpha = .82f * gain),
                .914f to glow, .94f to glow.copy(alpha = glow.alpha * .46f), 1f to Color.Transparent,
                center = Offset(h * x, h * y), radius = h * radius)
            drawRect(band, size = Size(h, h))
        }
        arc(-.14f, -.35f, 1.06f, colors[0], 1f)
        arc(1.12f, 1.44f, 1.02f, colors[2], .85f)
    }
}

// The shader only sees a card-sized crop of the wallpaper. Project the rounded
// edge normal inwards, fading to an undistorted centre with a smooth derivative.
@RequiresApi(33)
private class GlassLens {
    private val shader = android.graphics.RuntimeShader("""
        uniform shader wallpaper;
        uniform float2 halfSize;
        uniform float radius;
        uniform float band;
        uniform float gain;
        half4 main(float2 xy) {
            float2 p = xy - halfSize;
            float2 q = abs(p) - halfSize + radius;
            float2 arc = max(q, float2(0.0));
            float len = length(arc);
            float depth = radius - len - min(max(q.x, q.y), 0.0);
            if (depth >= band) return wallpaper.eval(xy);
            float2 axis = q.x > q.y ? float2(1,0) : float2(0,1);
            float2 normal = sign(p) * (len > 0.001 ? arc / len : axis);
            float bend = 1.0 - smoothstep(0.0, band, depth);
            float2 ray = normal * (gain * band * bend * 1.55);
            return wallpaper.eval(xy - ray);
        }
    """)

    fun effect(size: Size, radius: Float, width: Float, gain: Float): RenderEffect {
        shader.setFloatUniform("halfSize", size.width * .5f, size.height * .5f)
        shader.setFloatUniform("radius", radius)
        shader.setFloatUniform("band", width)
        shader.setFloatUniform("gain", gain)
        return android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "wallpaper").asComposeRenderEffect()
    }
}

internal fun liquidRim(dark: Boolean) = Brush.linearGradient(
    0f to Color.White.copy(alpha = if (dark) .68f else 1f),
    .18f to Color(0xFFE5FBFF).copy(alpha = if (dark) .38f else .96f),
    .39f to Color.White.copy(alpha = if (dark) .09f else .48f),
    .58f to Color(0xFF7191BA).copy(alpha = if (dark) .26f else .29f),
    .82f to Color.White.copy(alpha = if (dark) .20f else .76f),
    1f to Color.White.copy(alpha = if (dark) .55f else 1f),
)

// Course colour encodes identity. It must remain recognisable even when ordinary
// cards are transparent. A finished course keeps a quieter version of the same hue.
internal fun CourseTone.glassTint(dark: Boolean, past: Boolean): Color {
    val base = lerp(fill, strong, if (dark) .26f else .52f)
    val color = if (past) lerp(base, if (dark) Color(0xFF303640) else Color(0xFFE2E7ED), .68f) else base
    return color.copy(alpha = if (past) .54f else if (dark) .72f else .66f)
}

internal fun courseDye(color: Color, dark: Boolean, start: Offset, end: Offset) = Brush.linearGradient(
    0f to lerp(color, Color.White, if (dark) .1f else .34f),
    .43f to color.copy(alpha = color.alpha * .86f),
    1f to color.copy(alpha = color.alpha + .14f), start = start, end = end)

internal fun Modifier.courseSurface(palette: GxzPalette, tone: CourseTone, shape: Shape,
    past: Boolean, compact: Boolean): Modifier {
    if (palette.liquidGlassEnabled) return liquidSurface(palette, shape, dock = false,
        courseTint = tone.glassTint(palette.dark, past), compact = compact)
    return then(if (compact && !past) Modifier.shadow(1.dp, shape, ambientColor = tone.strong, spotColor = tone.strong)
        else Modifier).clip(shape).background(if (past) palette.ink.copy(alpha = if (palette.dark) .06f else .045f) else tone.fill)
}

internal fun Modifier.liquidSurface(palette: GxzPalette, shape: Shape, dock: Boolean,
    courseTint: Color? = null, compact: Boolean = false): Modifier = composed {
    val source = LocalGlassBackdrop.current
    val tint = courseTint ?: if (dock) palette.glassDock else palette.glass
    val rim = remember(palette.dark) { liquidRim(palette.dark) }
    val edge = when { compact -> .7.dp; dock -> 1.dp; else -> .9.dp }
    if (tint.alpha == 0f) return@composed clip(shape).border(edge, rim, shape)
    val refracted = if (source != null && tint.alpha < 1f && Build.VERSION.SDK_INT >= 33)
        rememberGraphicsLayer() else null
    // Changing the slider or scrolling a card should not recompile its shader.
    val lensShader = if (Build.VERSION.SDK_INT >= 33 && refracted != null) remember { GlassLens() } else null
    var origin by remember { mutableStateOf(Offset.Zero) }
    val shadow = Shadow(radius = when { compact -> 2.dp; dock -> 12.dp; else -> 7.dp },
        offset = DpOffset(0.dp, when { compact -> 1.dp; dock -> 4.dp; else -> 2.dp }),
        color = if (palette.dark) Color.Black else courseTint?.let { lerp(it, Color(0xFF163664), .52f) } ?: Color(0xFF294574),
        alpha = (if (palette.dark) .24f else if (dock) .18f else .12f) * (tint.alpha * 4).coerceAtMost(1f))
    onGloballyPositioned { origin = it.positionInRoot() }.dropShadow(shape, shadow).clip(shape)
        .border(edge, rim, shape).drawWithCache {
            val dark = palette.dark
            // Fade the sheen out at both ends so opaque cards have a uniform centre.
            val strength = minOf(1f, tint.alpha * 4, (1f - tint.alpha) * 5)
            val dye = courseTint?.let { courseDye(it, dark, Offset.Zero, Offset(size.width, size.height)) }
            // Reflected light gathers along the lower edge, clear of the label.
            val reflection = if (dye == null) null else Brush.verticalGradient(
                0f to Color.Transparent, .84f to Color.Transparent,
                .97f to Color.White.copy(alpha = if (dark) .10f else .24f), 1f to Color.Transparent)
            val shine = Brush.linearGradient(
                0f to Color.White.copy(alpha = if (dark) .13f else .42f),
                .28f to Color(0xFFDAF5FF).copy(alpha = if (dark) .024f else .075f),
                .53f to Color.Transparent, .75f to Color.Transparent,
                1f to Color.White.copy(alpha = if (dark) .065f else .24f),
                end = Offset(size.width * .48f, size.height))
            val bevel = Brush.linearGradient(
                0f to Color.White.copy(alpha = if (dark) .36f else .78f),
                .24f to Color.Transparent, .46f to Color(0xFF123261).copy(alpha = if (dark) .26f else .12f),
                .76f to Color.Transparent, 1f to Color.White.copy(alpha = if (dark) .28f else .58f))
            val lens = (shape.createOutline(size, layoutDirection, this) as? Outline.Rounded)?.roundRect
            val radius = lens?.topLeftCornerRadius?.x ?: 0f
            val band = minOf((if (dock) 13.dp else 11.dp).toPx(), size.minDimension * .21f, radius * .82f)
            val lip = minOf((if (compact) 1.6.dp else 2.5.dp).toPx(), band * .38f)
            val effect = if (Build.VERSION.SDK_INT >= 33 && band > 0f)
                lensShader?.effect(size, radius, band, strength) else null
            // Android 12 has no RuntimeShader. Clip the extra samples to two thin
            // rings to avoid redrawing the whole card for every magnification.
            fun insetPath(d: Float) = Path().apply {
                addRoundRect(RoundRect(d, d, size.width - d, size.height - d, CornerRadius(radius - d)))
            }
            val inner = if (effect == null && band > 0f) insetPath(band * .77f) else null
            val outer = if (inner != null) insetPath(band * .36f) else null
            onDrawBehind {
                if (source != null && tint.alpha < 1f && size.minDimension > 0f) {
                    val delta = source.origin - origin
                    fun DrawScope.sample() = translate(delta.x, delta.y) { drawLayer(source.layer) }
                    if (effect != null && refracted != null) {
                        refracted.renderEffect = effect
                        refracted.record { sample() }
                        drawLayer(refracted)
                    } else {
                        sample()
                        fun rimSample(path: Path, factor: Float) = clipPath(path, ClipOp.Difference) {
                            val shift = band * factor * strength
                            scale(1 + shift / size.width, 1 + shift / size.height, center) { sample() }
                        }
                        if (inner != null) rimSample(inner, 1.2f)
                        if (outer != null) rimSample(outer, 3.2f)
                    }
                }
                if (dye == null) drawRect(tint) else drawRect(dye)
                drawRect(shine, alpha = strength)
                if (reflection != null) drawRect(reflection)
                if (lip > 0f) drawRoundRect(bevel, cornerRadius = CornerRadius(radius),
                    style = Stroke(lip * 2f), alpha = strength * .78f)
            }
        }
}

// Reuse the button’s own press lifecycle. Scroll cancellation, disabled state, keyboard
// focus and hit testing stay with the original control, including inside lazy lists.
@Composable
internal fun glassIndication(palette: GxzPalette, course: Boolean = false) =
    if (!palette.liquidGlassEnabled || LocalReducedMotion.current || (!course && palette.glass.alpha == 0f)) LocalIndication.current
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
        val unit = minOf(1.dp.toPx(), size.height / 58f)
        val inset = 4 * unit
        val x = if (reduced) index.toFloat() else front.value.coerceIn(0f, count - 1f)
        val stretch = if (reduced) 0f else (tail.value - x).coerceIn(-.32f, .32f)
        val start = (x + minOf(stretch, 0f)) * slot + inset
        val width = (1 + abs(stretch)) * slot - inset * 2
        val squeeze = abs(stretch) * 5 * unit
        val top = Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - start - width else start, inset + squeeze)
        val bounds = Size(width, size.height - 2 * top.y)
        val radius = CornerRadius(bounds.height / 2)
        val middle = top + Offset(width / 2, bounds.height / 2)
        val fill = Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) .25f else .94f),
            Color.White.copy(alpha = if (dark) .08f else .40f), Color.White.copy(alpha = if (dark) .16f else .80f)),
            top.y, top.y + bounds.height)
        drawRoundRect(palette.accent.copy(alpha = if (dark) .09f else .095f), top, bounds, radius)
        drawRoundRect(fill, top, bounds, radius)
        val edge = Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) .52f else 1f),
            Color.White.copy(alpha = .12f), Color.White.copy(alpha = if (dark) .32f else .95f)),
            top, top + Offset(width, bounds.height))
        drawRoundRect(edge, top, bounds, radius, style = Stroke(unit))
        // Keep the indicator exactly centred in the moving lens, including during a reversal.
        // A proportional dot in the miniature can be less than two pixels on mdpi.
        val dotRadius = (2 * unit).coerceAtLeast(1.5.dp.toPx())
        drawCircle(palette.accent, dotRadius, Offset(middle.x, size.height - 11 * unit))
    }
}
