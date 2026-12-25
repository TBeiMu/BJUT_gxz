package io.github.tbeimu.gongxiaozhu.billing

import java.math.BigDecimal
import java.math.RoundingMode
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

private fun BillingMetric.isTrafficReading() = unit in trafficUnits && decimalReading.matches(value)

/** The card pair always describes one displayed snapshot, even when it came from the cache. */
internal val BillingSnapshot.usedTrafficFraction: Float?
    get() {
        val used = metrics["已用流量"] ?: return null
        val left = metrics["可用流量"] ?: return null
        if (used.unit != left.unit || !used.isTrafficReading() || !left.isTrafficReading()) return null
        val amount = used.value.toDouble()
        val total = amount + left.value.toDouble()
        return if (total > 0) (amount / total).toFloat() else null
    }

@Serializable
@ConsistentCopyVisibility
data class TrafficPoint internal constructor(
    val day: String, val at: Long, val value: String, val unit: String,
    val fell: Boolean = false, val unitChanged: Boolean = false,
    val available: String? = null,
) {
    val amount: BigDecimal get() = value.toBigDecimal()
    val availableAmount: BigDecimal? get() = available?.toBigDecimalOrNull()
    val availableLabel: String get() = when (available) {
        null -> "未获取"
        "不限量" -> "不限量"
        else -> "$available $unit"
    }
    val time: String get() = timeLabel.format(Instant.ofEpochMilli(at))
    override fun toString() = "TrafficPoint(<redacted>)"
}

internal fun trafficPoint(metric: BillingMetric?, at: Long, remaining: BillingMetric? = null): TrafficPoint? {
    if (metric == null || at <= 0 || !metric.isTrafficReading()) return null
    val day = Instant.ofEpochMilli(at).atZone(trafficZone).toLocalDate()
    val available = when {
        remaining?.value == "不限量" -> "不限量"
        remaining?.unit == metric.unit && decimalReading.matches(remaining.value) -> remaining.value
        else -> null
    }
    return TrafficPoint(day.toString(), at, metric.value, metric.unit, available = available)
}

internal const val DAY_MS = 86_400_000L
internal const val MAX_RECENT = 1440
internal fun trafficDate(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(trafficZone).toLocalDate()

// A single ordered stream. Only the last 24 hours need more than one point per day.
internal fun trimTraffic(history: List<TrafficPoint>, now: Long): List<TrafficPoint> {
    val first = trafficDate(now).minusDays(29).toString()
    val kept = history.filter { it.day >= first && it.at <= now }
    return kept.filterIndexed { index, p ->
        (p.at >= now - DAY_MS && index >= kept.size - MAX_RECENT) || p.day != kept.getOrNull(index + 1)?.day
    }
}

internal fun mergeTraffic(history: List<TrafficPoint>, point: TrafficPoint, now: Long): List<TrafficPoint> {
    val last = history.lastOrNull() ?: return trimTraffic(listOf(point), now)
    if (point.at <= last.at || point.at > now) return history
    val sameDay = last.day == point.day
    val sameMonth = last.day.take(7) == point.day.take(7)
    val next = point.copy(
        fell = (sameDay && last.fell) || (sameMonth && last.unit == point.unit && point.amount < last.amount),
        unitChanged = (sameDay && last.unitChanged) || (sameMonth && last.unit != point.unit),
    )
    return trimTraffic(history + next, now)
}

internal data class TrafficDay(val day: LocalDate, val point: TrafficPoint?, val change: String?,
    val from: String?, val connected: Boolean, val availableChange: String? = null) {
    val date: String get() = "${day.monthValue}/${day.dayOfMonth}"
    val comparison: String? get() {
        if (from == null || change == null) return change
        val used = "已用 ${change.removePrefix("较上次记录 ")}"
        val deltas = listOfNotNull(availableChange?.let { "可用 $it" }, used).joinToString(" · ")
        return "相比 $from  $deltas"
    }
    val description: String get() = if (point == null) "$date，当天无记录" else listOfNotNull(
        point.time, "可用流量 ${point.availableLabel}", "已用流量 ${point.value} ${point.unit}", comparison).joinToString("，")
}

/** Daily markers summarize the whole day. Individual samples compare just the two readings. */
internal fun trafficWindow(points: List<TrafficPoint>, now: Long, hourly: Boolean): List<TrafficDay> {
    val visible = trimTraffic(points, now)
    if (hourly) {
        val recent = visible.filter { it.at >= now - DAY_MS }
        return recent.mapIndexed { index, point ->
            reading(trafficDate(point.at), point, recent.getOrNull(index - 1), true)
        }
    }
    return trafficDays(visible, trafficDate(now))
}

internal fun trafficDays(points: List<TrafficPoint>, today: LocalDate): List<TrafficDay> {
    val byDate = points.associateBy { it.day }
    var previous: TrafficPoint? = null
    return (29 downTo 0).map { offset ->
        val day = today.minusDays(offset.toLong())
        val point = byDate[day.toString()] ?: return@map TrafficDay(day, null, null, null, false)
        reading(day, point, previous, false).also { previous = point }
    }
}

private fun reading(day: LocalDate, point: TrafficPoint, last: TrafficPoint?, hourly: Boolean): TrafficDay {
    val reason = when {
        last != null && last.day.take(7) != point.day.take(7) -> "跨月，未计算变化"
        !hourly && point.fell -> "已用读数回落，可能已重置"
        last == null -> null
        (!hourly && point.unitChanged) || point.unit != last.unit -> "单位变化，未计算变化"
        point.amount < last.amount -> "已用读数回落，可能已重置"
        else -> null
    }
    if (reason != null || last == null) return TrafficDay(day, point, reason, null, false)
    fun signed(delta: BigDecimal): String {
        val prefix = if (delta.signum() < 0) "" else "+"
        return "$prefix${delta.stripTrailingZeros().toPlainString()} ${point.unit}"
    }
    val left = point.availableAmount
    val previousLeft = last.availableAmount
    val availableChange = if (left != null && previousLeft != null) signed(left - previousLeft) else null
    return TrafficDay(day, point, "较上次记录 ${signed(point.amount - last.amount)}", last.time,
        hourly || day.minusDays(1).toString() == last.day, availableChange)
}

internal data class TrafficForecast(
    val title: String,
    val detail: String,
    val enough: Boolean? = null,
    val dailyBudget: String? = null,
    val summary: String = title,
)

internal fun trafficForecast(points: List<TrafficPoint>, now: Long): TrafficForecast {
    val month = YearMonth.from(trafficDate(now))
    val start = month.atDay(1).atStartOfDay(trafficZone).toInstant().toEpochMilli()
    val reset = month.plusMonths(1).atDay(1).atStartOfDay(trafficZone).toInstant().toEpochMilli()
    val latest = points.lastOrNull { it.at in start..now }
        ?: return TrafficForecast("本月暂无记录", "每月 1 日重置，查询资费后可估算。")
    if (now - latest.at > DAY_MS) return TrafficForecast("需要更新读数", "上次查询已超过 24 小时，请刷新资费。", summary = "请刷新资费")
    if (latest.available == "不限量") return TrafficForecast("本月不限量", "学校显示可用流量不限量。", true)
    val left = latest.availableAmount
        ?: return TrafficForecast("暂时无法预测", "需要同次查询中单位一致的已用和可用流量。")
    // Allocate the last known balance across whole calendar dates including the query date.
    val readingDate = trafficDate(latest.at)
    val daysLeft = month.lengthOfMonth() - readingDate.dayOfMonth + 1
    val allowance = left.divide(daysLeft.toBigDecimal(), 2, RoundingMode.DOWN)
    val amount = if (left.signum() > 0 && allowance.signum() == 0) "<0.01" else allowance.stripTrailingZeros().toPlainString()
    val budget = "每天可用 $amount ${latest.unit}"
    if (left.signum() == 0) return TrafficForecast("可用流量已用完", "每月 1 日重置。", false, budget, "流量已用完")

    // Never extrapolate across a counter drop or unit change.
    val daily = points.filter { it.at in start..latest.at }.associateBy { it.day }.values.toList()
    val boundary = daily.indices.lastOrNull { index ->
        val p = daily[index]
        val prev = daily.getOrNull(index - 1)
        p.fell || p.unitChanged || (prev != null && (prev.unit != p.unit || prev.amount > p.amount))
    }
    val base = daily.drop(boundary ?: 0).firstOrNull { latest.at - it.at in DAY_MS..7 * DAY_MS }
    if (base == null && (boundary != null || latest.at - start < DAY_MS)) {
        return TrafficForecast("正在积累数据", "积累满 24 小时的用量后，请再查一次资费。", dailyBudget = budget)
    }
    val span = (latest.at - (base?.at ?: start)).toBigDecimal()
    val used = latest.amount - (base?.amount ?: BigDecimal.ZERO)
    val basis = if (base == null) "本月" else "近期"
    val rate = (used * DAY_MS.toBigDecimal()).divide(span, 12, RoundingMode.HALF_UP)
    // Compare before rounding. Count the full interval from the reading, including time spent offline.
    val balance = left * span - used * (reset - latest.at).toBigDecimal()
    val enough = balance.signum() >= 0
    val margin = balance.abs().divide(span, 12, RoundingMode.HALF_UP)
    // Only a positive rate can run out before reset. Floor the interval so 23:59:59 stays on that day.
    val exhaustion = if (enough) null else latest.at + (left * span).divide(used, 0, RoundingMode.DOWN).longValueExact()
    val result = if (exhaustion == null) "预计能用到月底" else {
        val day = trafficDate(exhaustion).dayOfMonth
        if (exhaustion <= now) "预计已于 $day 日用完" else "预计 $day 日用完"
    }
    val summary = when {
        exhaustion == null -> "预计够用到月底"
        exhaustion <= now -> "预计已用完"
        else -> "预计${trafficDate(exhaustion).dayOfMonth}日用完"
    }
    val outcome = if (enough) "月底约剩" else "预计还差"
    val detail = "${basis}日均 ${rate.pretty()} ${latest.unit} · $outcome ${margin.pretty()} ${latest.unit}"
    return TrafficForecast(result, detail, enough, budget, summary)
}

private fun BigDecimal.pretty() = if (signum() > 0 && this < BigDecimal("0.01")) "<0.01"
    else setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
