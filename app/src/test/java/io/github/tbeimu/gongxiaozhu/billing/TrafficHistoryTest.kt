package io.github.tbeimu.gongxiaozhu.billing

import io.github.tbeimu.gongxiaozhu.data.*
import io.github.tbeimu.gongxiaozhu.ui.TrafficPlotData
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.Executors
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.*
import org.junit.Test

internal class TrafficFixture {
    var today: LocalDate = LocalDate.of(2026, 12, 23)
    var bytes: ByteArray? = null
    var fail = false
    val store = object : VaultStore {
        override fun read() = bytes?.copyOf()
        override fun write(bytes: ByteArray) { check(!fail); this@TrafficFixture.bytes = bytes.copyOf() }
        override fun clear() { check(!fail); bytes = null }
    }
    val cipher = AesGcmVaultCipher(object : VaultKeySource {
        private var key: SecretKey? = null
        override fun encryptionKey() = key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        override fun decryptionKey() = checkNotNull(key)
        override fun clear() { key = null }
    })
    val history = TrafficHistoryRepository(store, cipher) { at(today.dayOfMonth, 23) }
    fun at(day: Int, hour: Int = 12) = today.withDayOfMonth(day).atTime(hour, 0).atZone(trafficZone).toInstant().toEpochMilli()
    fun point(day: Int, value: String, hour: Int = 12, unit: String = "MB") = trafficPoint(BillingMetric(value, unit), at(day, hour))!!
}

class TrafficHistoryTest {
    private fun share(used: String, left: String, unit: String = "GB", leftUnit: String = unit) = BillingSnapshot(
        mapOf("已用流量" to BillingMetric(used, unit), "可用流量" to BillingMetric(left, leftUnit)), emptyList()
    ).usedTrafficFraction

    @Test fun cardLevelsUseOnlyTheTwoDisplayedReadingsIncludingRealZero() {
        assertEquals(.37125f, share("14.85", "25.15")!!, .000001f)
        assertEquals(.25f, share("0.000000000001", "0.000000000003", "MiB")!!, .000001f)
        assertEquals(.5f, share("999999999999999999", "999999999999999999", "B")!!, .000001f)
        assertEquals(0f, share("0", "1.75"))
        assertEquals(1f, share("1.75", "0.0"))
    }

    @Test fun missingOrIncomparableReadingsDoNotImplyAnEmptyOrFullCard() {
        assertNull(share("0", "0.0"))
        assertNull(share("1", "512", "GB", "MB"))
        assertNull(share("1", "1", "Mb/s"))
        for (text in listOf("不限量", "未获取", "", "-1", "NaN", "2E6", "0.0000000000001")) {
            assertNull(share(text, "1"))
            assertNull(share("1", text))
        }
        for (key in listOf("可用流量", "已用流量")) {
            assertNull(BillingSnapshot(mapOf(key to BillingMetric("1", "GB")), emptyList()).usedTrafficFraction)
        }
    }

    @Test fun sameDayGapAndRecoveryKeepLastReadingAndDetectIntradayDrop() = with(TrafficFixture()) {
        val input = listOf(point(17, "100"), point(17, "120", 23), point(18, "150", 1), point(20, "210"),
            point(21, "10"), point(21, "230", 20))
        for (p in input) history.history("a", p)
        val result = history.history("a", point(21, "500", 19))!!
        assertEquals(listOf("120", "150", "210", "230"), result.points.map { it.value })
        val days = trafficDays(result.points, today).takeLast(7)
        assertNull(days.first().change)
        assertTrue(days[1].connected)
        assertEquals("较上次记录 +30 MB", days[1].change)
        assertEquals("12/17 23:00", days[1].from)
        assertNull(days[2].point)
        assertFalse(days[3].connected)
        assertEquals("较上次记录 +60 MB", days[3].change)
        assertEquals("已用读数回落，可能已重置", days[4].change)
        assertFalse(days[4].connected)
    }

    @Test fun unitChangeIncludingRoundTripCannotProduceADelta() = with(TrafficFixture()) {
        listOf(point(17, "150"), point(18, "1", unit = "GB"), point(18, "200", 14), point(19, "0.5", unit = "GB")).forEach { history.history("a", it) }
        val days = trafficDays(history.history("a")!!.points, today).takeLast(7)
        for (index in 1..2) {
            assertFalse(days[index].connected)
            assertEquals("单位变化，未计算变化", days[index].change)
            assertFalse(days[index].point!!.fell)
        }
    }

    @Test fun decimalInputIsStrictAndSubtractionPrecedesDisplay() = with(TrafficFixture()) {
        for (value in listOf("", "-0.1", "NaN", "2E9", "10MB", "1000000000000000000", "0.0000000000001", "不限量")) {
            assertNull(trafficPoint(BillingMetric(value, "MB"), at(20)))
        }
        assertNull(trafficPoint(BillingMetric("1", "Mb/s"), at(20)))
        assertNull(trafficPoint(null, at(20)))
        val points = listOf(point(20, "999999999999999999.123456789123"), point(21, "999999999999999999.123456789124"))
        assertEquals("较上次记录 +0.000000000001 MB", trafficDays(points, today).takeLast(7)[4].change)
    }

    @Test fun shanghaiMidnightAcrossLeapDayYearAndWindowEdges() = with(TrafficFixture()) {
        val atMidnight = Instant.parse("2024-02-29T16:00:00Z").toEpochMilli()
        val first = trafficPoint(BillingMetric("0", "B"), atMidnight - 1)!!
        val second = trafficPoint(BillingMetric("1", "B"), atMidnight)!!
        assertEquals("2024-02-29", first.day)
        val days = trafficDays(listOf(first, second), LocalDate.parse("2024-03-01"))
        assertEquals("跨月，未计算变化", days.last().change)
        assertFalse(days.last().connected)
        val reset = second.copy(fell = true)
        val warning = trafficDays(listOf(first, reset), LocalDate.parse("2024-03-01")).last().change!!
        assertTrue(warning.contains("跨月"))
        today = LocalDate.parse("2027-01-05")
        for (offset in 30 downTo 0) {
            val date = today.minusDays(offset.toLong())
            history.history("a", trafficPoint(BillingMetric((31 - offset).toString(), "MB"), date.atStartOfDay(trafficZone).toInstant().toEpochMilli()))
        }
        val points = history.history("a")!!.points
        assertEquals(30, points.size)
        val month = trafficDays(points, today)
        assertEquals(LocalDate.parse("2026-12-07"), month.first().day)
        assertNull(month.first().change)
        assertEquals("跨月，未计算变化", month[25].change)
        today = today.plusDays(30)
        assertTrue(history.history("a")!!.points.isEmpty())
        assertNull(bytes)
    }

    @Test fun encryptedIndependentAtomicAndFailsClosed() = with(TrafficFixture()) {
        history.history("local-id-a", point(20, "111.0"))
        val saved = bytes!!.copyOf()
        assertFalse(saved.decodeToString().contains("local-id-a"))
        val plain = cipher.decrypt(saved).decodeToString()
        assertTrue(plain.contains("111.0"))
        assertFalse(listOf("password", "username", "devices", "session", "cookie").any { plain.contains(it, ignoreCase = true) })
        fail = true
        val old = history.history("local-id-a", point(21, "150"))!!
        assertNotNull(old.warning); assertEquals("111.0", old.points.single().value)
        assertArrayEquals(saved, bytes)
        fail = false
        assertNull(history.history("local-id-a", point(21, "150"))!!.warning)
        val corrupted = bytes!!.apply { this[lastIndex] = (last() + 1).toByte() }.copyOf()
        assertNotNull(history.history("local-id-a", point(22, "200"))!!.warning)
        assertArrayEquals(corrupted, bytes)
    }

    @Test fun concurrentWritersAndInvalidationAtCommit() = with(TrafficFixture()) {
        val pool = Executors.newFixedThreadPool(4)
        try {
            (0..23).map { hour -> pool.submit { history.history(if (hour % 2 == 0) "a" else "b", point(20, hour.toString(), hour)) } }.forEach { it.get() }
        } finally { pool.shutdownNow() }
        assertEquals("22", history.history("a")!!.points.single().value)
        assertEquals("23", history.history("b")!!.points.single().value)
        var checks = 0
        assertNull(history.history("a", point(21, "30")) { ++checks < 3 })
        assertEquals("22", history.history("a")!!.points.single().value)
        history.retain(setOf("b"))
        assertNull(history.history("a", point(22, "40")))
        assertEquals("23", TrafficHistoryRepository(store, cipher) { at(today.dayOfMonth, 23) }.history("b")!!.points.single().value)
    }

    @Test fun accountMutationsRetireOnlyReplacedIdentityEvenWhenCleanupFails() = with(TrafficFixture()) {
        val vault = TrafficFixture()
        val accounts = AccountRepository(vault.store, vault.cipher, retainTraffic = history::retain)
        accounts.load()
        val a = accounts.save(AccountDraft(null, "甲", "demo-a", "fictional")).defaultAccount!!
        val b = accounts.save(AccountDraft(null, "乙", "demo-b", "fictional")).accounts.last()
        history.history(a.trafficId, point(19, "3")); history.history(b.trafficId, point(20, "5"))
        accounts.setDefault(b.id); accounts.setDefault(a.id)
        val edited = accounts.save(AccountDraft(a.id, "新备注", "demo-a", "changed")).defaultAccount!!
        assertEquals("3", history.history(edited.trafficId)!!.points.single().value)
        fail = true
        val changed = accounts.save(AccountDraft(a.id, "新账号", "demo-c", "changed")).defaultAccount!!
        assertNotEquals(a.trafficId, changed.trafficId)
        assertTrue(history.history(changed.trafficId)!!.points.isEmpty())
        assertNull(history.history(a.trafficId, point(21, "7")))
        fail = false
        accounts.load()
        assertEquals("5", history.history(b.trafficId)!!.points.single().value)
        accounts.delete(b.id)
        assertNull(history.history(b.trafficId, point(22, "9")))
        history.history(changed.trafficId, point(21, "9"))
        accounts.reset(); assertNull(bytes)
    }

    @Test fun rollingSamplesAcrossMidnightExpirePreciselyAndDailyMarkersSurvive() = with(TrafficFixture()) {
        var now = at(23)
        val repo = TrafficHistoryRepository(store, cipher) { now }
        val samples = listOf(point(22, "9", 11), point(22, "10"), point(22, "11", 23),
            point(23, "2", 2), point(23, "12", 9), point(23, "13"))
        for (p in samples) repo.history("a", p)
        val raw = repo.history("a", point(23, "99", 10))!!.points
        val recent = trafficWindow(raw, now, true)
        assertEquals(listOf("10", "11", "2", "12", "13"), recent.map { it.point!!.value })
        assertNull(recent.first().change)
        assertFalse(recent[2].connected)
        assertEquals("较上次记录 +10 MB", recent[3].change)
        assertTrue(recent.last().connected)
        assertEquals(4, trafficWindow(raw, now + 1, true).size)
        assertEquals(4, trafficWindow(raw, now - 1, true).size)
        now--
        assertEquals(raw, repo.history("a", point(23, "40", 11))!!.points)
        now += DAY_MS + 2
        val daily = repo.history("a")!!.points
        assertEquals(listOf("11", "13"), daily.map { it.value })
        assertTrue(trafficWindow(daily, now, true).isEmpty())
        assertTrue(trafficWindow(daily, now, false).filter { it.point != null }.last().point!!.fell)
    }

    @Test fun versionOneDailyReadingMigratesWithoutInventingSamples() = with(TrafficFixture()) {
        val original = """{"schema":1,"accounts":{"a":[{"day":"2026-12-23","at":${at(23, 1)},"value":"2","unit":"MB"}]}}"""
        bytes = cipher.encrypt(original.encodeToByteArray())
        assertEquals(point(23, "2", 1), history.history("a")!!.points.single())
        val sample = trafficPoint(BillingMetric("4", "MB"), at(23, 3), BillingMetric("16", "MB"))!!
        history.history("a", sample)
        val reopened = TrafficHistoryRepository(store, cipher) { at(23) }.history("a")!!.points
        assertEquals(listOf(point(23, "2", 1), sample), reopened)
        assertEquals(sample, trafficWindow(reopened, at(23), false).last().point)
        assertEquals("16", reopened.last().available)
        val rows = trafficWindow(reopened, at(23), true)
        assertTrue(rows.first().description.contains("可用流量 未获取"))
        assertNull(rows.last().availableChange)
        assertEquals(listOf(null, 1f), TrafficPlotData(rows, "MB").available)
    }

    @Test fun availableTracksActualBalanceIncludingIncreasesAndZeroOnTheSameScale() = with(TrafficFixture()) {
        val samples = listOf(point(23, "2", 1).copy(available = "8.000000000001"),
            point(23, "3", 2).copy(available = "8"), point(23, "4", 3).copy(available = "10"),
            point(23, "5", 4).copy(available = "0"))
        val rows = trafficWindow(samples, at(23), true)
        assertEquals(listOf(null, "-0.000000000001 MB", "+2 MB", "-10 MB"), rows.map { it.availableChange })
        assertTrue(rows.drop(1).all { it.connected })
        assertTrue(rows.last().description.contains("可用流量 0 MB，已用流量 5 MB"))
        assertEquals("相比 12/23 03:00  可用 -10 MB · 已用 +1 MB", rows.last().comparison)
        val chart = TrafficPlotData(rows, "MB")
        assertEquals(listOf(.2f, .3f, .4f, .5f), chart.used)
        assertEquals(listOf(.8f, .8f, 1f, 0f), chart.available)
    }

    @Test fun missingUnlimitedAndMismatchedBalancesNeverBridgeOrZeroFillTheAvailableLine() = with(TrafficFixture()) {
        val previous = point(23, "1", 1).copy(available = "9")
        val next = point(23, "3", 3).copy(available = "7")
        for (other in listOf(null, BillingMetric("不限量", ""), BillingMetric("8", "GB"), BillingMetric("-8", "MB"))) {
            val middle = trafficPoint(BillingMetric("2", "MB"), at(23, 2), other)!!
            val days = trafficWindow(listOf(previous, middle, next), at(23), true)
            assertEquals(listOf(1f, null, .75f), TrafficPlotData(days, "MB").available)
            assertTrue(days.all { it.availableChange == null })
            assertTrue(days[1].description.contains(if (other?.value == "不限量") "可用流量 不限量，" else "可用流量 未获取，"))
            assertTrue(days.drop(1).all { it.connected && it.change == "较上次记录 +1 MB" })
        }
    }

    @Test fun dailyLastBalancePreservesGapsAndCounterBoundaries() = with(TrafficFixture()) {
        val samples = listOf(point(18, "1").copy(available = "9"), point(18, "2", 18).copy(available = "8"),
            point(20, "3").copy(available = "7"), point(21, "1").copy(available = "9"),
            point(22, "1", unit = "GB").copy(available = "1.00"), point(23, "1", unit = "GB").copy(available = "1"))
        val rows = trafficWindow(samples, at(23), false).takeLast(6)
        assertEquals(listOf("8", null, "7", "9", "1.00", "1"), rows.map { it.point?.available })
        assertEquals(listOf(null, null, "-1 MB", null, null, "+0 GB"), rows.map { it.availableChange })
        assertEquals(listOf(false, false, false, false, false, true), rows.map { it.connected })
        val chart = TrafficPlotData(rows, "GB")
        assertTrue(chart.flat)
        assertEquals(listOf(null, null, null, null, .5f, .5f), chart.available)
        assertEquals(chart.used, chart.available)
        val month = at(1, 0)
        val pair = listOf(-1L, 0L).map { trafficPoint(BillingMetric("2", "GB"), month + it, BillingMetric("5", "GB"))!! }
        for (hourly in listOf(true, false)) {
            val after = trafficWindow(pair, month, hourly).last()
            assertFalse(after.connected)
            assertNull(after.availableChange)
            assertEquals("跨月，未计算变化", after.comparison)
        }
    }

    @Test fun timestampTiesUnitsMonthlyResetAndBoundedRetention() = with(TrafficFixture()) {
        val now = at(23)
        val first = point(23, "10", 1)
        val second = point(23, "0.5", 2, "GB")
        assertEquals(listOf(first), mergeTraffic(listOf(first), first.copy(value = "99"), now))
        assertFalse(trafficWindow(listOf(first, second), now, true).last().connected)
        val midnight = at(1, 0)
        val pair = listOf(-1L, 0L).map { trafficPoint(BillingMetric("2", "GB"), midnight + it)!! }
        assertEquals("跨月，未计算变化", trafficWindow(pair, midnight, true).last().change)
        val points = (MAX_RECENT + 5 downTo 0).map { first.copy(at = now - it) }
        assertEquals(points.takeLast(MAX_RECENT), trimTraffic(points, now))
    }

    @Test fun recentPaceOverridesMonthlyPaceAndUsesActualIntervalFromReading() = with(TrafficFixture()) {
        val base = point(16, "100", 12)
        val recent = point(23, "107", 12).copy(available = "8.5")
        fun forecast(left: String) = trafficForecast(listOf(point(3, "0"), base, recent.copy(available = left)), at(23, 20))
        assertEquals(true, forecast("8.5").enough)
        assertEquals(false, forecast("8.499999999999").enough)
        assertEquals("近期日均 1 MB · 预计还差 1.5 MB", forecast("7").detail)
        assertEquals("近期日均 1 MB · 月底约剩 1.5 MB", forecast("10").detail)
        assertEquals(false, trafficForecast(listOf(recent), at(23, 20)).enough)
        assertTrue(trafficForecast(listOf(base, recent.copy(value = "100")), recent.at).detail.contains("日均 0 MB"))
    }

    @Test fun forecastUsesShanghaiLeapMonthAndResetsAtJanuaryFirst() = with(TrafficFixture()) {
        today = LocalDate.parse("2024-02-29")
        val p = point(29, "28", 0).copy(available = "1")
        assertEquals("本月日均 1 MB · 月底约剩 0 MB", trafficForecast(listOf(p), p.at).detail)
        assertNull(trafficForecast(listOf(p), p.at + DAY_MS).enough)
        today = LocalDate.parse("2026-12-31")
        val yearEnd = point(31, "61", 12).copy(available = "0.99")
        assertEquals(false, trafficForecast(listOf(yearEnd), yearEnd.at).enough)
        assertEquals("本月暂无记录", trafficForecast(listOf(yearEnd), yearEnd.at + DAY_MS / 2).title)
        assertNull(trafficForecast(listOf(point(1, "0").copy(available = "3")), at(1)).enough)
    }

    @Test fun forecastHandlesUnavailableUnlimitedStaleAndBrokenCounters() = with(TrafficFixture()) {
        val p = point(23, "44").copy(available = "10")
        fun predict(last: TrafficPoint, now: Long = last.at) = trafficForecast(listOf(last), now)
        assertNull(predict(p, at(24, 13)).enough)
        assertNull(predict(p, at(23, 11)).enough)
        assertNull(predict(p.copy(fell = true)).enough)
        assertNull(predict(p.copy(unitChanged = true)).enough)
        assertEquals(false, predict(p.copy(available = "0")).enough)
        val metric = BillingMetric("44", "MB")
        for (other in listOf(null, BillingMetric("12", "GB"), BillingMetric("-2", "MB"), BillingMetric("NaN", "MB"))) {
            assertNull(predict(trafficPoint(metric, p.at, other)!!).enough)
        }
        assertEquals("本月不限量", predict(trafficPoint(metric, p.at, BillingMetric("不限量", ""))!!).title)
    }

    @Test fun dailyBudgetCountsQueryDateRoundsDownAndIsIndependentOfForecastConfidence() = with(TrafficFixture()) {
        fun daily(day: Int, left: String, hour: Int = 12): String? {
            val sample = point(day, "2", hour, "GB").copy(available = left)
            return trafficForecast(listOf(sample), sample.at).dailyBudget
        }
        assertEquals("每天可用 1.11 GB", daily(23, "10", 23))
        assertEquals("每天可用 0.32 GB", daily(1, "10"))
        assertEquals("每天可用 10 GB", daily(31, "10", 23))
        assertEquals("每天可用 <0.01 GB", daily(31, "0.001"))
        assertEquals("每天可用 0 GB", daily(23, "0"))
        assertNull(daily(23, "不限量"))
        today = LocalDate.parse("2024-02-28")
        assertEquals("每天可用 1.5 GB", daily(28, "3"))
        val sample = point(28, "2", 23, "GB").copy(available = "3")
        assertEquals("每天可用 1.5 GB", trafficForecast(listOf(sample), at(29, 7)).dailyBudget)
        assertNull(trafficForecast(listOf(sample), at(29, 23) + 1).dailyBudget)
        today = LocalDate.parse("2025-02-28")
        assertEquals("每天可用 3 GB", daily(28, "3"))
    }

    @Test fun exhaustionUsesUnroundedRateAndShanghaiMidnightIncludingExactReset() = with(TrafficFixture()) {
        val earlier = point(16, "30")
        val latest = point(23, "37")
        fun forecast(left: String, now: Long = latest.at) = trafficForecast(listOf(earlier, latest.copy(available = left)), now)
        assertEquals("预计 26 日用完", forecast("2.5").title)
        assertEquals("预计26日用完", forecast("2.5").summary)
        assertEquals("预计25日用完", forecast("2.499999999999").summary)
        assertEquals("预计31日用完", forecast("8.499999999999").summary)
        assertEquals("预计够用到月底", forecast("8.5").summary)
        assertEquals("预计已于 23 日用完", forecast("0.25", at(23, 19)).title)
        assertEquals("预计已用完", forecast("0.25", at(23, 19)).summary)
        assertEquals("流量已用完", forecast("0").summary)
        assertEquals("本月不限量", forecast("不限量").summary)
        assertEquals("请刷新资费", forecast("8.5", at(24, 13)).summary)
        assertEquals("预计够用到月底", trafficForecast(listOf(earlier, latest.copy(value = "30", available = "1")), latest.at).summary)
        assertNull(trafficForecast(listOf(latest), latest.at).dailyBudget)
        val monthOnly = point(10, "9", 0).copy(available = "2.5")
        assertEquals("预计12日用完", trafficForecast(listOf(monthOnly), monthOnly.at).summary)
    }
}
