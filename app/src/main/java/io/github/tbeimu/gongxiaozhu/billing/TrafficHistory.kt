package io.github.tbeimu.gongxiaozhu.billing

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable

internal val trafficZone: ZoneId = ZoneId.of("Asia/Shanghai")
private val timeLabel = DateTimeFormatter.ofPattern("M/d HH:mm").withZone(trafficZone)
private val trafficUnits = setOf("B", "KB", "MB", "GB", "TB", "KiB", "MiB", "GiB", "TiB")
// The decimal string is the stored fixed-point representation. Both platforms use these bounds.
private val decimalReading = Regex("[0-9]{1,18}(?:[.][0-9]{1,12})?")

@Serializable
@ConsistentCopyVisibility
data class TrafficPoint internal constructor(
    val day: String, val at: Long, val value: String, val unit: String,
    val fell: Boolean = false, val unitChanged: Boolean = false,
) {
    val amount: BigDecimal get() = value.toBigDecimal()
    val time: String get() = timeLabel.format(Instant.ofEpochMilli(at))
    override fun toString() = "TrafficPoint(<redacted>)"
}

internal fun trafficPoint(metric: BillingMetric?, at: Long): TrafficPoint? {
    if (metric == null || at <= 0 || metric.unit !in trafficUnits || !decimalReading.matches(metric.value)) return null
    val day = Instant.ofEpochMilli(at).atZone(trafficZone).toLocalDate()
    return TrafficPoint(day.toString(), at, metric.value, metric.unit)
}

internal fun mergeTraffic(history: List<TrafficPoint>, point: TrafficPoint, today: LocalDate): List<TrafficPoint> {
    val first = today.minusDays(29).toString()
    val retained = history.filter { it.day in first..today.toString() }
    val last = retained.lastOrNull()
    if (point.day !in first..today.toString() || last != null && point.at <= last.at) return retained
    val sameDay = last?.day == point.day
    val next = if (last == null) point else point.copy(
        fell = (sameDay && last.fell) || (last.unit == point.unit && point.amount < last.amount),
        unitChanged = (sameDay && last.unitChanged) || last.unit != point.unit,
    )
    return (if (sameDay) retained.dropLast(1) else retained) + next
}

internal data class TrafficDay(val day: LocalDate, val point: TrafficPoint?, val change: String?,
    val from: String?, val connected: Boolean) {
    val date: String get() = "${day.monthValue}/${day.dayOfMonth}"
    val description: String get() = if (point == null) "$date，当天无记录" else listOfNotNull(
        "${point.time}，已用流量 ${point.value} ${point.unit}", change, from?.let { "上次记录 $it" }).joinToString("，")
}

/** Compare only with the preceding visible reading. Gaps affect the stroke, not a valid net change. */
internal fun trafficDays(points: List<TrafficPoint>, today: LocalDate, count: Int): List<TrafficDay> {
    require(count == 7 || count == 30)
    val byDate = points.associateBy { it.day }
    var previous: TrafficPoint? = null
    return (count - 1 downTo 0).map { offset ->
        val day = today.minusDays(offset.toLong())
        val point = byDate[day.toString()] ?: return@map TrafficDay(day, null, null, null, false)
        val last = previous
        previous = point
        val crossesMonth = last != null && YearMonth.from(day) != YearMonth.from(LocalDate.parse(last.day))
        val reason = when {
            point.fell && crossesMonth -> "读数回落，可能已重置。跨月，未计算变化"
            point.fell -> "读数回落，可能已重置"
            last == null -> null
            crossesMonth -> "跨月，未计算变化"
            point.unitChanged || point.unit != last.unit -> "单位变化，未计算变化"
            point.amount < last.amount -> "读数回落，可能已重置"
            else -> null
        }
        if (reason != null || last == null) TrafficDay(day, point, reason, null, false)
        else {
            val delta = (point.amount - last.amount).stripTrailingZeros().toPlainString()
            TrafficDay(day, point, "较上次记录 +$delta ${point.unit}", last.time, day.minusDays(1).toString() == last.day)
        }
    }
}
