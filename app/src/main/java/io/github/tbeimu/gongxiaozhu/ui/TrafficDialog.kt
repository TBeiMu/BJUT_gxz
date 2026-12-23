package io.github.tbeimu.gongxiaozhu.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.tbeimu.gongxiaozhu.billing.TrafficDay
import io.github.tbeimu.gongxiaozhu.billing.TrafficHistory
import io.github.tbeimu.gongxiaozhu.billing.trafficDays
import java.math.RoundingMode
import kotlin.math.roundToInt

@Composable
internal fun TrafficDialog(history: TrafficHistory?, close: () -> Unit) {
    var count by rememberSaveable { mutableIntStateOf(7) }
    val moment by rememberForegroundMoment(::shanghaiNow)
    val today = moment.toLocalDate()
    val days = remember(history, today, count) { trafficDays(history?.points.orEmpty(), today, count) }
    val recorded = days.count { it.point != null }
    var picked by rememberSaveable(count, today, history?.owner) { mutableIntStateOf(-1) }
    val selected = if (picked in days.indices) picked else days.indexOfLast { it.point != null }.coerceAtLeast(0)
    val palette = gxz
    Dialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(16.dp).widthIn(max = 520.dp).fillMaxWidth(), shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface, contentColor = palette.ink) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("流量趋势", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close) { Text("关闭") }
                }
                Row(Modifier.fillMaxWidth().selectableGroup().clip(RoundedCornerShape(16.dp)).background(palette.well).padding(3.dp)) {
                    for (size in listOf(7, 30)) {
                        val active = size == count
                        Box(Modifier.weight(1f).clip(RoundedCornerShape(13.dp))
                            .background(if (active) palette.ink else palette.well)
                            .selectable(active, role = Role.Tab, onClick = { count = size })
                            .heightIn(min = 48.dp).padding(4.dp), contentAlignment = Alignment.Center) {
                            Text("近 $size 天", color = if (active) palette.onInk else palette.inkSoft,
                                style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                        }
                    }
                }
                Text("${days.first().date} 至 ${days.last().date}   ·   有记录 $recorded 天",
                    color = palette.inkSoft, style = MaterialTheme.typography.bodyMedium)
                history?.warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                when {
                    history == null -> Text("正在读取本机记录…")
                    recorded == 0 -> if (history.warning == null) {
                        val hasOlder = trafficDays(history.points, today, 30).any { it.point != null }
                        Text(if (hasOlder) "近 $count 天无记录，可切换到近 30 天查看" else "成功查询资费后，这里会记录流量变化",
                            Modifier.padding(vertical = 28.dp), color = palette.inkSoft)
                    }
                    else -> {
                        TrafficSelection(days, selected) { picked = it }
                        days.mapNotNull { it.point?.unit }.distinct().forEach { unit ->
                            TrafficPlot(days, selected, unit) { picked = it }
                        }
                        Text("仅记录成功查询的数据，空白日期无记录。变化按两次查询的读数计算。",
                            color = palette.inkSoft, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun TrafficSelection(days: List<TrafficDay>, selected: Int, pick: (Int) -> Unit) {
    val item = days[selected]
    val point = item.point
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(gxz.well).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { pick(selected - 1) }, enabled = selected > 0, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(48.dp).semantics { contentDescription = "前一天" }) { Text("‹", style = MaterialTheme.typography.headlineMedium) }
            Text(point?.time ?: item.date, Modifier.weight(1f), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { pick(selected + 1) }, enabled = selected < days.lastIndex, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(48.dp).semantics { contentDescription = "后一天" }) { Text("›", style = MaterialTheme.typography.headlineMedium) }
        }
        Column(Modifier.fillMaxWidth().testTag("traffic_reading").clearAndSetSemantics {
            contentDescription = item.description
            liveRegion = LiveRegionMode.Polite
        }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(if (point == null) "当天无记录" else "已用流量 ${point.value} ${point.unit}",
                style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            item.change?.let { Text(it, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center) }
            item.from?.let { Text("上次记录 $it", style = MaterialTheme.typography.bodySmall, color = gxz.inkSoft) }
        }
    }
}

@Composable
private fun TrafficPlot(days: List<TrafficDay>, selected: Int, unit: String, pick: (Int) -> Unit) {
    val palette = gxz
    val values = days.map { it.point?.takeIf { value -> value.unit == unit }?.amount }
    val low = values.filterNotNull().min()
    val high = values.filterNotNull().max()
    val scale = if (high.compareTo(low) == 0) low.toPlainString() else "${low.toPlainString()} – ${high.toPlainString()}"
    val fraction = values.map { it?.let { value -> if (high.compareTo(low) == 0) .5f else
        (value - low).divide(high - low, 8, RoundingMode.HALF_UP).toFloat() } }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("读数范围  $scale $unit", style = MaterialTheme.typography.bodySmall, color = palette.inkSoft)
        Canvas(Modifier.fillMaxWidth().height(148.dp).testTag("traffic_plot_$unit")
            .pointerInput(days) {
                detectTapGestures { at ->
                    val pad = 10.dp.toPx()
                    pick(((at.x - pad) / (size.width - 2 * pad).coerceAtLeast(1f) * days.lastIndex).roundToInt().coerceIn(days.indices))
                }
            }) {
            val pad = 10.dp.toPx()
            fun x(i: Int) = pad + (size.width - 2 * pad) * i / days.lastIndex
            fun y(value: Float) = pad + (size.height - 2 * pad) * (1f - value)
            for (level in listOf(0f, .5f, 1f)) drawLine(palette.hairline, Offset(pad, y(level)), Offset(size.width - pad, y(level)), 1.dp.toPx())
            drawLine(palette.inkSoft, Offset(x(selected), 0f), Offset(x(selected), size.height), 1.dp.toPx())
            fraction.forEachIndexed { index, value ->
                if (value == null) return@forEachIndexed
                val center = Offset(x(index), y(value))
                if (days[index].connected) fraction.getOrNull(index - 1)?.let {
                    drawLine(palette.ink, Offset(x(index - 1), y(it)), center, 2.dp.toPx(), StrokeCap.Round)
                }
                if (index == selected) drawCircle(palette.ink, 7.dp.toPx(), center)
                drawCircle(if (index == selected) palette.onInk else palette.ink, 3.5.dp.toPx(), center)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (index in listOf(0, days.size / 2, days.lastIndex)) {
                Text(days[index].date, color = palette.inkSoft, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
