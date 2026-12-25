package io.github.tbeimu.gongxiaozhu.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.tbeimu.gongxiaozhu.billing.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrafficDialog(history: TrafficHistory?, close: () -> Unit) {
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
        shape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp), dragHandle = null,
        containerColor = MaterialTheme.colorScheme.surface, contentColor = gxz.ink) {
        TrafficContent(history, close)
    }
}

@Composable
internal fun TrafficContent(history: TrafficHistory?, close: () -> Unit) {
    var hourly by rememberSaveable { mutableStateOf(true) }
    val moment by rememberForegroundMoment(::shanghaiNow)
    val now = remember(moment, hourly, history) { System.currentTimeMillis() }
    val points = history?.points.orEmpty()
    val days = remember(points, now, hourly) { trafficWindow(points, now, hourly) }
    val units = remember(days) { days.mapNotNull { it.point?.unit }.distinct() }
    var picked by rememberSaveable(hourly, history?.owner) { mutableStateOf<String?>(null) }
    fun key(index: Int) = if (hourly) days[index].point!!.at.toString() else days[index].date
    val selected = picked?.let { id -> days.indices.firstOrNull { key(it) == id } } ?: days.indexOfLast { it.point != null }
    val palette = gxz
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().testTag("trend_sheet").verticalScroll(rememberScrollState())
        .padding(horizontal = 22.dp).padding(top = 10.dp, bottom = 22.dp)) {
        Box(Modifier.align(Alignment.CenterHorizontally).size(36.dp, 4.dp).background(palette.hairline, CircleShape))
        Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("流量趋势", Modifier.weight(1f).semantics { heading() }, style = type.headlineSmall)
            PlainIconButton(close, Modifier.semantics { contentDescription = "关闭" }) {
                Box(Modifier.size(32.dp).background(palette.well, CircleShape), contentAlignment = Alignment.Center) {
                    LineGlyph(AppGlyph.PLUS, Modifier.size(20.dp).rotate(45f), palette.inkSoft)
                }
            }
        }
        Row(Modifier.fillMaxWidth().selectableGroup().clip(CircleShape).background(palette.well).padding(4.dp)) {
            for (short in listOf(true, false)) {
                val active = short == hourly
                Box(Modifier.weight(1f).clip(CircleShape)
                    .background(when {
                        !active -> Color.Transparent
                        palette.dark -> palette.ink.copy(alpha = .16f)
                        else -> palette.glassStrong
                    })
                    .selectable(active, role = Role.Tab, onClick = { hourly = short })
                    .heightIn(min = 42.dp).padding(4.dp), contentAlignment = Alignment.Center) {
                    Text(if (short) "近 24 小时" else "近 30 天", color = if (active) palette.ink else palette.inkSoft,
                        style = if (active) type.labelLarge else type.bodyMedium, textAlign = TextAlign.Center)
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        history?.warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        when {
            history == null -> Text("正在读取本机记录…")
            units.isEmpty() -> if (history.warning == null) {
                val older = hourly && trimTraffic(points, now).isNotEmpty()
                Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    GlyphChip(AppGlyph.TREND, tint = palette.accent, container = palette.accent.copy(alpha = .10f))
                    Text(if (older) "近 24 小时无记录" else "暂无流量记录", style = type.titleMedium)
                    Text(if (older) "可切换到近 30 天查看" else "成功查询资费后，这里会记录流量变化",
                        style = type.bodyMedium, color = palette.inkSoft, textAlign = TextAlign.Center)
                }
            }
            else -> {
                TrafficSelection(days, selected, hourly) { picked = key(it) }
                for (unit in units) {
                    TrafficPlot(days, selected, unit, hourly, now) { picked = key(it) }
                }
                Spacer(Modifier.height(20.dp))
            }
        }
        if (history != null && history.warning == null && trimTraffic(points, now).isNotEmpty()) {
            ForecastCard(remember(points, now) { trafficForecast(points, now) })
        }
    }
}

@Composable
private fun ForecastCard(forecast: TrafficForecast) {
    val color = when (forecast.enough) { true -> gxz.positive; false -> gxz.brandAccent; null -> gxz.inkSoft }
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().clip(TileShape).background(Brush.linearGradient(
        listOf(color.copy(alpha = if (gxz.liquidGlassEnabled) .16f else .10f), color.copy(alpha = .045f))))
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LineGlyph(AppGlyph.SPARKLES, Modifier.size(18.dp), color)
            Text("月底预测", style = type.titleSmall)
            Text("每月 1 日重置", Modifier.weight(1f), style = type.bodySmall, color = gxz.inkSoft, textAlign = TextAlign.End)
        }
        Text(forecast.title, style = type.titleLarge)
        forecast.dailyBudget?.let { budget ->
            Text(buildAnnotatedString {
                append(budget)
                withStyle(type.bodySmall.copy(color = gxz.inkSoft).toSpanStyle()) { append("  含查询当天") }
            }, style = type.titleMedium)
        }
        Text(forecast.detail, style = type.bodyMedium, color = gxz.inkSoft)
    }
}

internal val GxzPalette.availableColor: Color get() {
    val blue = accentColors(AccentPreset.BLUE, dark).first
    return if (accent == blue || accent == accentColors(AccentPreset.VIOLET, dark).first) positive else blue
}

@Composable
private fun TrafficSelection(days: List<TrafficDay>, selected: Int, hourly: Boolean, pick: (Int) -> Unit) {
    val item = days[selected]
    val point = item.point
    val type = MaterialTheme.typography
    val secondary = gxz.inkSoft
    val longValues = remember(days) { days.any { day ->
        val p = day.point
        p != null && maxOf(p.value.length, p.available.orEmpty().length) > 8
    } }
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(point?.time ?: "${item.date}  ·  当天无记录", style = type.titleMedium,
                modifier = Modifier.weight(1f).testTag("traffic_reading").clearAndSetSemantics {
                    contentDescription = item.description
                    liveRegion = LiveRegionMode.Polite
                })
            for (step in listOf(-1, 1)) {
                val label = if (step < 0) (if (hourly) "上一条" else "前一天") else (if (hourly) "下一条" else "后一天")
                RoundIconButton({ pick(selected + step) }, Modifier.semantics { contentDescription = label },
                    enabled = selected + step in days.indices) {
                    LineGlyph(AppGlyph.CHEVRON, Modifier.size(18.dp).rotate(if (step < 0) 180f else 0f))
                }
            }
        }
        // Keep both keys visible even on empty dates and avoid moving the plot during a drag.
        BoxWithConstraints(Modifier.fillMaxWidth().clearAndSetSemantics {}) {
            val stacked = longValues || maxWidth.value / LocalDensity.current.fontScale < 270f
            if (stacked) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TrafficFigure(point, available = true)
                    TrafficFigure(point, available = false)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TrafficFigure(point, available = true, modifier = Modifier.weight(1f))
                    TrafficFigure(point, available = false, modifier = Modifier.weight(1f))
                }
            }
        }
        val hint = item.comparison ?: when {
            point == null -> "选择有记录的日期查看读数"
            hourly && days.size == 1 -> "再次查询后可查看变化"
            else -> "所选范围内的第一条记录"
        }
        Text(hint, Modifier.padding(top = 4.dp).clearAndSetSemantics {}, color = secondary, style = type.bodySmall)
    }
}

@Composable
private fun TrafficFigure(point: TrafficPoint?, available: Boolean, modifier: Modifier = Modifier) {
    val type = MaterialTheme.typography
    val color = if (available) gxz.availableColor else gxz.accent
    val value = when {
        point == null -> "—"
        available -> point.available ?: "未获取"
        else -> point.value
    }
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(9.dp).background(color, if (available) CircleShape else RectangleShape))
            Text(if (available) "可用流量" else "已用流量", style = type.bodyMedium, color = gxz.inkSoft)
        }
        Text(buildAnnotatedString {
            append(value)
            if (point != null && (!available || point.availableAmount != null)) {
                withStyle(type.titleMedium.copy(color = gxz.inkSoft).toSpanStyle()) { append(" ${point.unit}") }
            }
        }, modifier = Modifier.heightIn(min = with(LocalDensity.current) { type.headlineMedium.lineHeight.toDp() }),
            style = if (value.length > 5) type.titleLarge else type.headlineMedium)
    }
}

/** Both series share one scale per unit. Keep nulls in place so gaps never get bridged. */
internal class TrafficPlotData(days: List<TrafficDay>, unit: String) {
    val low: BigDecimal
    val high: BigDecimal
    val flat: Boolean get() = low.compareTo(high) == 0
    val used: List<Float?>
    val available: List<Float?>

    init {
        val points = days.map { it.point?.takeIf { p -> p.unit == unit } }
        val amounts = points.map { it?.amount }
        val balances = points.map { it?.availableAmount }
        val values = (amounts + balances).filterNotNull()
        low = values.min()
        high = values.max()
        fun fraction(value: BigDecimal?): Float? = when {
            value == null -> null
            flat -> .5f
            else -> (value - low).divide(high - low, 8, RoundingMode.HALF_UP).toFloat()
        }
        used = amounts.map(::fraction)
        available = balances.map(::fraction)
    }
}

@Composable
private fun TrafficPlot(days: List<TrafficDay>, selected: Int, unit: String, hourly: Boolean, now: Long, pick: (Int) -> Unit) {
    val colors = gxz
    val plot = remember(days, unit) { TrafficPlotData(days, unit) }
    val low = plot.low
    val high = plot.high
    val flat = plot.flat
    // Zoom to the real sample span so that two queries minutes apart remain selectable.
    val zoom = hourly && days.size > 1
    val start = if (zoom) days.first().point!!.at else now - DAY_MS
    val end = if (zoom) days.last().point!!.at else now
    val positions = remember(days, start, end) { days.mapIndexed { i, day ->
        if (hourly) (day.point!!.at - start).toFloat() / (end - start) else i.toFloat() / days.lastIndex
    } }
    val labels = remember(days, start, end) {
        if (!hourly) listOf(days.first().date, days[15].date, days.last().date)
        else if (!zoom) listOf("24 小时前", "12 小时前", "现在")
        else {
            val clock = DateTimeFormatter.ofPattern(if (end - start < 120_000) "HH:mm:ss" else "HH:mm").withZone(trafficZone)
            listOf(start, (start + end) / 2, end).map { clock.format(Instant.ofEpochMilli(it)) }
        }
    }
    val selectable = remember(plot) { plot.used.indices.filter { plot.used[it] != null } }
    fun select(x: Float, width: Int, pad: Float) {
        val ratio = ((x - pad) / (width - 2 * pad).coerceAtLeast(1f)).coerceIn(0f, 1f)
        if (!hourly) pick((ratio * days.lastIndex).roundToInt())
        else selectable.minByOrNull { abs(positions[it] - ratio) }?.let(pick)
    }
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (days.any { it.point != null && it.point.unit != unit }) Text(unit, style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val height = if (flat) 82.dp else 158.dp
            if (!flat && maxOf(low.toPlainString().length, high.toPlainString().length) * LocalDensity.current.fontScale <= 10) {
                Column(Modifier.heightIn(min = height).padding(vertical = 3.dp), verticalArrangement = Arrangement.SpaceBetween) {
                    for (n in listOf(high, low)) Text(n.stripTrailingZeros().toPlainString(), style = MaterialTheme.typography.labelSmall, color = colors.inkSoft)
                }
            }
            Canvas(Modifier.weight(1f).height(height).testTag("traffic_plot_$unit")
                .pointerInput(days, unit) { detectTapGestures { select(it.x, size.width, 12.dp.toPx()) } }
                .pointerInput(days, unit) {
                    detectHorizontalDragGestures { change, _ -> change.consume(); select(change.position.x, size.width, 12.dp.toPx()) }
                }) {
                val pad = 12.dp.toPx()
                val base = size.height - pad
                fun x(i: Int) = pad + (size.width - 2 * pad) * positions[i]
                fun center(i: Int, fraction: Float) = Offset(x(i), base - (size.height - 2 * pad) * fraction)
                for (y in if (flat) listOf(size.height / 2) else listOf(pad, size.height / 2, base)) {
                    drawLine(colors.hairline, Offset(pad, y), Offset(size.width - pad, y), 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
                }
                if (plot.used[selected] != null) {
                    drawLine(colors.inkSoft.copy(alpha = .35f), Offset(x(selected), pad), Offset(x(selected), base), 1.dp.toPx())
                }
                fun series(fractions: List<Float?>, color: Color, round: Boolean) {
                    fun mark(pt: Offset, radius: Float, tint: Color) {
                        if (round) drawCircle(tint, radius, pt)
                        else drawRect(tint, pt - Offset(radius, radius), Size(2 * radius, 2 * radius))
                    }
                    for (i in fractions.indices) {
                        val pt = center(i, fractions[i] ?: continue)
                        if (i > 0 && days[i].connected) {
                            fractions[i - 1]?.let { prev -> drawLine(color, center(i - 1, prev), pt,
                                if (round) 2.8.dp.toPx() else 2.2.dp.toPx(), StrokeCap.Round) }
                        }
                        mark(pt, if (round) 3.dp.toPx() else 3.5.dp.toPx(), color)
                    }
                    fractions[selected]?.let { value ->
                        val pt = center(selected, value)
                        drawCircle(color.copy(alpha = .17f), 11.dp.toPx(), pt)
                        mark(pt, if (round) 6.dp.toPx() else 7.dp.toPx(), color)
                        mark(pt, 3.dp.toPx(), colors.glassStrong)
                    }
                }
                // The larger square stays visible behind the circle when the readings coincide.
                series(plot.used, colors.accent, round = false)
                series(plot.available, colors.availableColor, round = true)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for ((index, label) in labels.withIndex()) {
                if (index != 1 || LocalDensity.current.fontScale <= 1.3f) {
                    Text(label, color = colors.inkSoft, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
