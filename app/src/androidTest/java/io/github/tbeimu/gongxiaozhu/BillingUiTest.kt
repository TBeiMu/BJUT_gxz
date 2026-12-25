package io.github.tbeimu.gongxiaozhu

import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeLeft
import io.github.tbeimu.gongxiaozhu.ui.TrafficContent
import androidx.compose.material3.Surface
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertHasClickAction
import io.github.tbeimu.gongxiaozhu.billing.TrafficHistory
import io.github.tbeimu.gongxiaozhu.billing.trafficPoint
import io.github.tbeimu.gongxiaozhu.billing.trafficZone
import java.time.LocalDate
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.tbeimu.gongxiaozhu.billing.BillingMetric
import io.github.tbeimu.gongxiaozhu.billing.BillingDiagnostic
import io.github.tbeimu.gongxiaozhu.billing.BillingSnapshot
import io.github.tbeimu.gongxiaozhu.billing.BillingUiState
import io.github.tbeimu.gongxiaozhu.billing.BillingParser
import io.github.tbeimu.gongxiaozhu.billing.BillingProblem
import io.github.tbeimu.gongxiaozhu.data.AccountState
import io.github.tbeimu.gongxiaozhu.data.AccountSummary
import io.github.tbeimu.gongxiaozhu.ui.AppUiState
import io.github.tbeimu.gongxiaozhu.ui.BillingScreen
import io.github.tbeimu.gongxiaozhu.ui.GongXiaoZhuTheme
import io.github.tbeimu.gongxiaozhu.ui.AppBackdrop
import io.github.tbeimu.gongxiaozhu.ui.WallpaperState
import io.github.tbeimu.gongxiaozhu.ui.WallpaperPreferences
import io.github.tbeimu.gongxiaozhu.ui.AppThemeMode
import io.github.tbeimu.gongxiaozhu.ui.AccentPreset
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BillingUiTest {
    @get:Rule val compose = createComposeRule()
    private val account = AccountSummary("fake-id", "模拟资费账号", "billing-demo-only")
    private val data = AccountState(listOf(account), account.id)
    // Parse invented server responses on Android itself, exercising the HTML/JSON libraries at minSdk.
    private val metrics = BillingParser.metrics("""
        <dl><dt>1234 <small class="unit">MB</small></dt><dd>已用流量</dd></dl>
        <dl><dt>5678 <small class="unit">MB</small></dt><dd>可用流量</dd></dl>
        <dl><dt>未设置</dt><dd>消费保护</dd></dl>
        <dl><dt>12.3456 <small class="unit">元</small></dt><dd>账户余额</dd></dl>
        <table id="OnlineLisBig"></table>
    """.trimIndent())
    private val device = BillingParser.devices("""[{"sessionId":"fake-session", "ip":"192.0.2.10", "ipv6":"2001:db8::1",
        "mac":"00-11-22-33-44-55", "loginTime":"2026-01-01 10:00:00", "useTime":120,
        "downFlow":1024, "upFlow":512}]""").single()

    @Test fun trafficCardsShowComplementaryWaterLevelsAndClearThemWhenThePairIsMissing() {
        fun snapshot(used: String, left: String) = BillingSnapshot(mapOf(
            "已用流量" to BillingMetric(used, "GB"), "可用流量" to BillingMetric(left, "GB")), emptyList())
        val current = mutableStateOf(snapshot("14.85", "25.15"))
        val theme = mutableStateOf(AppThemeMode.LIGHT)
        compose.setContent {
            GongXiaoZhuTheme(WallpaperPreferences(themeMode = theme.value)) {
                Surface {
                    BillingScreen(AppUiState(data = data, loading = false, billing = BillingUiState(snapshot = current.value)),
                        Modifier, {}, {}, {})
                }
            }
        }
        fun ink(available: Boolean, x: Float = .5f, y: Float = .5f): Boolean {
            val tag = if (available) "water_available" else "water_used"
            val icon = compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().asAndroidBitmap()
            val pixel = icon.getPixel((icon.width * x).toInt(), (icon.height * y).toInt())
            val difference = android.graphics.Color.red(pixel) - android.graphics.Color.blue(pixel)
            return if (available) difference < -95 else difference > 95
        }
        for (mode in listOf(AppThemeMode.LIGHT, AppThemeMode.DARK)) {
            compose.runOnIdle { theme.value = mode }
            assertFalse(ink(false))
            assertTrue(ink(true))
            if (InstrumentationRegistry.getArguments().getString("gxzSavePreview") == "true") {
                InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
                    ?.resolve("water-" + mode.name + ".png")?.outputStream()?.use {
                        compose.onNodeWithTag("billing_traffic_cards").captureToImage().asAndroidBitmap()
                            .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
            }
        }
        compose.runOnIdle { current.value = snapshot("20", "20") }
        // The two wave crests face opposite directions, even at equal levels.
        assertFalse(ink(false, .30f)); assertTrue(ink(false, .70f))
        assertTrue(ink(true, .30f)); assertFalse(ink(true, .70f))
        compose.runOnIdle { current.value = snapshot("40", "0") }
        assertTrue(ink(false, y = .25f)); assertFalse(ink(true, y = .75f))
        compose.runOnIdle { current.value = snapshot("40", "不限量") }
        for (available in listOf(false, true)) {
            assertTrue(ink(available)) // dash instead of an empty circle
            assertFalse(ink(available, y = .75f))
        }
    }

    @Test fun offlineTrendSelectsRealAndEmptyDaysWithoutQueriesOrScrollingThePage() {
        val today = LocalDate.now(trafficZone)
        val points = listOf(6L, 1L, 0L).map { offset ->
            trafficPoint(BillingMetric((100 - offset).toString(), "MB"),
                today.minusDays(offset).atStartOfDay().atZone(trafficZone).toInstant().toEpochMilli(),
                BillingMetric((50 + offset).toString(), "MB"))!!
        }
        var queries = 0
        val screen = mutableStateOf(AppUiState(data = data, loading = false,
            billing = BillingUiState(queryFailed = true, traffic = TrafficHistory(account.id, points))))
        compose.setContent { BillingPreviewTheme { BillingScreen(screen.value, Modifier, {}, { queries++ }, {}) } }
        val card = compose.onNodeWithTag("metric_已用流量")
        val bounds = card.fetchSemanticsNode().boundsInRoot
        card.assertHasClickAction().performClick()
        compose.onNodeWithText("近 24 小时").assertIsSelected()
        compose.onNodeWithContentDescription("已用流量 100 MB", substring = true).assertExists()
        compose.onNodeWithContentDescription("可用流量 50 MB", substring = true).assertExists()
        compose.onNodeWithText("近 30 天").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithContentDescription("前一天").performClick()
        compose.onNodeWithContentDescription("已用流量 99 MB", substring = true).assertExists()
        compose.onNodeWithContentDescription("可用流量 51 MB", substring = true).assertExists()
        compose.onNodeWithTag("traffic_plot_MB").performScrollTo().performTouchInput { click(center) }
        compose.onNodeWithContentDescription("当天无记录", substring = true).assertExists()
        compose.onNodeWithContentDescription("关闭").performScrollTo().performClick()
        assertEquals(bounds, card.fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("metric_可用流量").assertHasClickAction().performClick()
        compose.onNodeWithText("近 24 小时").assertIsSelected()
        compose.onNodeWithContentDescription("可用流量 50 MB", substring = true).assertExists()
        compose.runOnIdle { screen.value = screen.value.copy(data = AccountState()) }
        compose.onNodeWithText("流量趋势").assertDoesNotExist()
        assertEquals(0, queries)
    }

    @Test fun dragAndStepThroughSameDayReadingsAndKeepCurrentForecast() {
        val now = System.currentTimeMillis()
        val readings = listOf("10.20", "10.45", "11.32", "11.59", "11.63", "12.47", "12.81", "14.25", "14.36", "14.85")
        val points = readings.mapIndexed { i, value ->
            val left = ("40.00".toBigDecimal() - value.toBigDecimal()).toPlainString()
            trafficPoint(BillingMetric(value, "GB"), now - (readings.lastIndex - i) * 3_600_000L, BillingMetric(left, "GB"))!!
        }
        val dark = mutableStateOf(false)
        compose.setContent {
            GongXiaoZhuTheme(WallpaperPreferences(themeMode = if (dark.value) AppThemeMode.DARK else AppThemeMode.LIGHT,
                liquidGlassEnabled = dark.value)) {
                Surface { TrafficContent(TrafficHistory(account.id, points)) {} }
            }
        }
        fun preview(name: String) {
            if (InstrumentationRegistry.getArguments().getString("gxzSavePreview") != "true") return
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            context.getExternalFilesDir(null)?.resolve("trend-$name.png")?.outputStream()?.use {
                compose.onNodeWithTag("trend_sheet").captureToImage().asAndroidBitmap()
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        compose.onNodeWithContentDescription("已用流量 14.85 GB", substring = true).assertExists()
        compose.onNodeWithContentDescription("可用流量 25.15 GB", substring = true).assertExists()
        compose.onNodeWithText("月底预测").assertExists()
        compose.onNodeWithText("每天可用", substring = true).assertExists()
        preview("light")
        compose.onNodeWithTag("traffic_plot_GB").performScrollTo().performTouchInput { swipeLeft() }
        compose.onNodeWithContentDescription("已用流量 10.20 GB", substring = true).assertExists()
        compose.onNodeWithContentDescription("可用流量 29.80 GB", substring = true).assertExists()
        compose.onNodeWithContentDescription("下一条").performScrollTo().performClick()
        compose.onNodeWithContentDescription("已用流量 10.45 GB", substring = true).assertExists()
        compose.onNodeWithContentDescription("可用流量 29.55 GB", substring = true).assertExists()
        compose.runOnIdle { dark.value = true }
        preview("dark")
        compose.onNodeWithText("近 30 天").performScrollTo().performClick()
        compose.onNodeWithContentDescription("已用流量 14.85 GB", substring = true).assertExists()
        compose.onNodeWithContentDescription("可用流量 25.15 GB", substring = true).assertExists()
        compose.onNodeWithText("月底预测").assertExists()
    }

    @Test fun availableTrendShowsRealZeroUnlimitedAndMissingWithoutReplacingUsedReadings() {
        val now = System.currentTimeMillis()
        val balances = listOf(null, BillingMetric("不限量", ""), BillingMetric("0", "GB"))
        val points = balances.mapIndexed { index, left ->
            trafficPoint(BillingMetric("$index", "GB"), now - (2 - index) * 60_000L, left)!!
        }
        compose.setContent { BillingPreviewTheme {
            TrafficContent(TrafficHistory(account.id, points)) {}
        } }
        compose.onNodeWithContentDescription("可用流量 0 GB，已用流量 2 GB", substring = true).assertExists()
        compose.onNodeWithTag("traffic_plot_GB").performScrollTo().performTouchInput { click(center) }
        compose.onNodeWithContentDescription("可用流量 不限量，已用流量 1 GB", substring = true).assertExists()
        compose.onNodeWithContentDescription("上一条").performScrollTo().performClick()
        compose.onNodeWithContentDescription("可用流量 未获取，已用流量 0 GB", substring = true).assertExists()
    }

    @Test fun chartDrawsBothLinesAndBreaksOnlyAvailableAtMissingReading() {
        val now = System.currentTimeMillis()
        // End before the reset when testing during the first three minutes of the month.
        val first = java.time.Instant.ofEpochMilli(now).atZone(trafficZone).toLocalDate().withDayOfMonth(1)
            .atStartOfDay(trafficZone).toInstant().toEpochMilli()
        val end = if (now - first < 180_000L) first - 1 else now
        val points = listOf("10", "9", null, "7").mapIndexed { index, left ->
            trafficPoint(BillingMetric("$index", "GB"), end - (3 - index) * 60_000L, left?.let { BillingMetric(it, "GB") })!!
        }
        compose.setContent {
            GongXiaoZhuTheme(WallpaperPreferences(themeMode = AppThemeMode.LIGHT, accentPreset = AccentPreset.BLUE)) {
                Surface { TrafficContent(TrafficHistory(account.id, points)) {} }
            }
        }
        val image = compose.onNodeWithTag("traffic_plot_GB").performScrollTo().captureToImage().asAndroidBitmap()
        // Sample inside the segments, away from markers. Blue accent uses green for the balance.
        fun hasLine(x: Int, top: Boolean): Boolean {
            val mid = image.height / 2
            return (if (top) 0 until mid else mid until image.height).any { y ->
                val pixel = image.getPixel(x, y)
                val green = android.graphics.Color.green(pixel)
                val blue = android.graphics.Color.blue(pixel)
                if (top) green - blue > 20 else blue - green > 30
            }
        }
        assertTrue(hasLine(image.width / 4, top = true))
        assertFalse(hasLine(image.width / 2, top = true))
        assertTrue(hasLine(image.width / 2, top = false))
        assertFalse(hasLine(image.width * 3 / 4, top = true))
        assertTrue(hasLine(image.width * 3 / 4, top = false))
    }

    @Test fun forecastReplacesBothResultsAfterDeadlineAndNeverMasksRequiredHints() {
        val now = System.currentTimeMillis()
        val sample = trafficPoint(BillingMetric("2", "GB"), now, BillingMetric("不限量", ""))!!
        val history = TrafficHistory(account.trafficId, listOf(sample))
        val billing = mutableStateOf(BillingUiState(message = "请登录查询", traffic = history))
        compose.setContent { BillingPreviewTheme {
            BillingScreen(AppUiState(data = data, loading = false, billing = billing.value), Modifier, {}, { error("offline") }, {})
        } }
        val header = compose.onNodeWithTag("billing_status")
        val card = compose.onNodeWithTag("metric_已用流量")
        val original = card.fetchSemanticsNode().boundsInRoot
        header.assertTextEquals("本月不限量")
        compose.mainClock.autoAdvance = false
        try {
            for (failed in listOf(false, true)) {
                compose.runOnIdle {
                    billing.value = billing.value.copy(message = if (failed) BillingProblem.CONNECTION.hint else "查询成功",
                        queryFailed = failed, resultDeadlineNanos = System.nanoTime() + 1_500_000_000L)
                }
                compose.mainClock.advanceTimeBy(300)
                header.assertTextEquals(if (failed) "查询失败" else "查询成功")
                compose.mainClock.advanceTimeBy(1_400)
                header.assertTextEquals("本月不限量")
                assertEquals(original, card.fetchSemanticsNode().boundsInRoot)
            }
            compose.runOnIdle { billing.value = billing.value.copy(message = "查询成功", queryFailed = false,
                resultDeadlineNanos = System.nanoTime() + 1_500_000_000L) }
            compose.mainClock.advanceTimeBy(100)
            compose.runOnIdle { billing.value = billing.value.copy(message = "正在查询", running = true, resultDeadlineNanos = null) }
            compose.mainClock.advanceTimeBy(1_600)
            header.assertTextEquals("正在查询")
            compose.runOnIdle { billing.value = billing.value.copy(message = BillingProblem.CAPTCHA.hint, running = false) }
            compose.mainClock.advanceTimeBy(2_000)
            header.assertTextEquals(BillingProblem.CAPTCHA.hint)
            compose.runOnIdle { billing.value = billing.value.copy(message = "查询成功", traffic = history.copy(owner = "other"),
                resultDeadlineNanos = System.nanoTime() - 1L) }
            compose.mainClock.advanceTimeByFrame()
            header.assertTextEquals("暂无预测")
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun trendDistinguishesFirstUseOlderRecordsAndStorageErrorAtLargeFont() {
        val history = mutableStateOf(TrafficHistory(account.id))
        compose.setContent { GongXiaoZhuTheme(WallpaperPreferences(themeMode = AppThemeMode.DARK, liquidGlassEnabled = true)) {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.8f)) {
                BillingScreen(AppUiState(data = data, loading = false, billing = BillingUiState(traffic = history.value)),
                    Modifier, {}, { error("offline") }, {})
            }
        } }
        compose.onNodeWithTag("metric_已用流量").performScrollTo().performClick()
        compose.onNodeWithText("成功查询资费后，这里会记录流量变化").performScrollTo().assertIsDisplayed()
        val old = LocalDate.now(trafficZone).minusDays(12).atStartOfDay(trafficZone).toInstant().toEpochMilli()
        compose.runOnIdle { history.value = history.value.copy(points = listOf(trafficPoint(BillingMetric("0", "GB"), old)!!)) }
        compose.onNodeWithText("近 24 小时无记录", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("近 30 天").performScrollTo().performClick()
        compose.onNodeWithTag("traffic_plot_GB").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("可用流量 未获取，已用流量 0 GB", substring = true).assertExists()
        compose.runOnIdle { history.value = TrafficHistory(account.id, warning = "流量记录无法读取") }
        compose.onNodeWithText("流量记录无法读取").performScrollTo().assertIsDisplayed()
    }

    @Test fun cardsShowRealStateAndOfflineClickSelectsOnlyOneDevice() {
        var selected: String? = null
        var queried = false
        var chooserVisible = false
        compose.setContent { BillingPreviewTheme { AppBackdrop(WallpaperState()) {
            BillingScreen(AppUiState(data = data, loading = false, billing = BillingUiState(wifiReady = true, snapshot = BillingSnapshot(metrics, listOf(device)),
                diagnostics = listOf(BillingDiagnostic("虚构诊断阶段", 200, "资费页", true)))),
                Modifier, {}, { queried = true }, { selected = it }, { chooserVisible = it })
        } } }
        compose.onNodeWithText("1234").assertExists()
        compose.onNodeWithText("12.3456").assertExists()
        compose.onNodeWithText("未设置").assertExists()
        compose.onNodeWithText("查看查询诊断").assertDoesNotExist()
        compose.onNodeWithText("虚构诊断阶段", substring = true).assertDoesNotExist()
        compose.onNodeWithText("这里显示所选账号的在线设备。注销会让选定设备下线。").assertDoesNotExist()
        // Optional visual review output contains only the invented state above.
        if (InstrumentationRegistry.getArguments().getString("gxzSavePreview") == "true") {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            context.getExternalFilesDir(null)?.resolve("billing-preview.png")?.outputStream()?.use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        compose.onNodeWithTag("device_traffic_0").performScrollTo()
        compose.onNodeWithText("1.500 MB").assertExists()
        if (InstrumentationRegistry.getArguments().getString("gxzSavePreview") == "true") {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            context.getExternalFilesDir(null)?.resolve("billing-online-preview.png")?.outputStream()?.use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        compose.onNodeWithTag("offline_device_0").performScrollTo().performClick()
        assertEquals(device.sessionId, selected)
        selected = null
        compose.onNodeWithTag("billing_offline").performScrollTo().performClick()
        compose.onNodeWithText("选择要注销的在线设备").assertDoesNotExist()
        compose.waitForIdle()
        assertFalse(chooserVisible)
        assertEquals(device.sessionId, selected)
        compose.onNodeWithTag("billing_login").performScrollTo().performClick()
        assertTrue(queried)
    }

    @Test fun missingMetricsAndOnlineErrorDoNotInventValuesOrDevices() {
        compose.setContent { BillingPreviewTheme {
            BillingScreen(AppUiState(data = data, loading = false, billing = BillingUiState(wifiReady = true, snapshot = BillingSnapshot(
                mapOf("可用流量" to BillingMetric("不限量", "")), emptyList(), "在线设备读取失败"))), Modifier, {}, {}, {})
        } }
        compose.onNodeWithText("不限量").assertExists()
        assertEquals(3, compose.onAllNodes(hasText("—")).fetchSemanticsNodes().size)
        compose.onNodeWithText("在线设备读取失败").performScrollTo().assertExists()
        compose.onNodeWithTag("offline_device_0").assertDoesNotExist()
        compose.onNodeWithTag("billing_offline").assertIsNotEnabled()
    }

    @Test fun multipleDevicesStillRequireSelectionAndChoosingOnlyRequestsConfirmation() {
        val selected = mutableListOf<String>()
        val other = device.copy(sessionId = "second-fake-session", ip = "192.0.2.11")
        compose.setContent { BillingPreviewTheme {
            BillingScreen(AppUiState(data = data, loading = false, billing = BillingUiState(wifiReady = true,
                snapshot = BillingSnapshot(metrics, listOf(device, other)))), Modifier, {}, {}, selected::add)
        } }
        compose.onNodeWithTag("billing_offline").performScrollTo().performClick()
        compose.onNodeWithText("选择要注销的在线设备").assertIsDisplayed()
        assertTrue(selected.isEmpty())
        compose.onNodeWithText("返回").performClick()
        assertTrue(selected.isEmpty())
        compose.onNodeWithTag("billing_offline").performClick()
        compose.onNodeWithTag("choose_offline_1").performClick()
        assertEquals(listOf(other.sessionId), selected)
        compose.onNodeWithText("选择要注销的在线设备").assertDoesNotExist()
    }

    @Test fun captchaDoneSubmitsOnlyExplicitCompleteInputAndHidesKeyboard() {
        val requests = mutableListOf<String?>()
        val billing = mutableStateOf(BillingUiState(wifiReady = true, captcha = byteArrayOf(1)))
        var hidden = 0
        val keyboard = object : SoftwareKeyboardController {
            override fun show() = Unit
            override fun hide() { hidden++ }
        }
        compose.setContent { BillingPreviewTheme {
            CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) {
                BillingScreen(AppUiState(data = data, loading = false, billing = billing.value), Modifier, {}, { code ->
                    requests += code
                    billing.value = billing.value.copy(running = true)
                }, {})
            }
        } }
        val captcha = compose.onNodeWithTag("billing_captcha")
        assertEquals(ImeAction.Done, captcha.fetchSemanticsNode().config[SemanticsProperties.ImeAction])
        captcha.performScrollTo().performClick()
        captcha.performImeAction()
        assertTrue(requests.isEmpty())
        captcha.performTextInput("123")
        captcha.performImeAction()
        assertTrue(requests.isEmpty())
        compose.onNodeWithTag("billing_login").assertIsNotEnabled()
        captcha.performTextInput("4")
        assertTrue("输入满四位不能自动提交", requests.isEmpty())
        captcha.performImeAction()
        // Disabled text fields omit Focused instead of exposing Focused=false.
        captcha.assert(isFocused().not())
        assertEquals(listOf("1234"), requests)
        assertEquals(1, hidden)
        compose.onNodeWithTag("billing_login").assertIsNotEnabled()
        compose.runOnIdle { billing.value = billing.value.copy(running = false, captcha = byteArrayOf(2), message = "验证码未通过，请重填") }
        captcha.assertIsNotFocused()
        assertEquals("", captcha.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        captcha.performScrollTo().performClick()
        captcha.performTextInput("5678")
        assertEquals(1, requests.size)
        compose.onNodeWithTag("billing_login").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("1234", "5678"), requests)
        captcha.assert(isFocused().not())
        assertEquals(2, hidden)
        compose.runOnIdle { billing.value = billing.value.copy(running = false) }
        captcha.assertIsNotFocused()
    }

    @Test fun imeAndButtonFromSameFrameDispatchOnceAndSynchronousFailureCanRetry() {
        val requests = mutableListOf<String?>()
        compose.setContent { BillingPreviewTheme {
            BillingScreen(AppUiState(data = data, loading = false, billing = BillingUiState(wifiReady = true, captcha = byteArrayOf(1))),
                Modifier, {}, requests::add, {})
        } }
        val captcha = compose.onNodeWithTag("billing_captcha")
        captcha.performScrollTo().performTextInput("1234")
        val ime = captcha.fetchSemanticsNode().config[SemanticsActions.OnImeAction].action!!
        val click = compose.onNodeWithTag("billing_login").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnIdle {
            ime()
            click()
            ime()
            assertEquals(listOf("1234"), requests)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("billing_login").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("1234", "1234"), requests)
    }

    @Test fun captchaSubmissionRequiresUsableAccountAndResetsWhenAccountChanges() {
        val requests = mutableListOf<String?>()
        val app = mutableStateOf(AppUiState(data = data, loading = false, billing = BillingUiState(wifiReady = true, captcha = byteArrayOf(1))))
        compose.setContent { BillingPreviewTheme {
            BillingScreen(app.value, Modifier, {}, requests::add, {})
        } }
        val captcha = compose.onNodeWithTag("billing_captcha")
        captcha.performScrollTo().performTextInput("1234")
        for (unavailable in listOf(app.value.copy(loading = true), app.value.copy(storageBlocked = true),
            app.value.copy(billing = app.value.billing.copy(wifiReady = false)),
            app.value.copy(busy = true), app.value.copy(billing = app.value.billing.copy(running = true)))) {
            compose.runOnIdle { app.value = unavailable }
            compose.onNodeWithTag("billing_login").assertIsNotEnabled()
            if (!unavailable.busy && !unavailable.billing.running) captcha.performImeAction()
            assertTrue(requests.isEmpty())
        }
        compose.runOnIdle { app.value = app.value.copy(loading = false, busy = false, storageBlocked = false,
            billing = app.value.billing.copy(running = false), data = AccountState()) }
        assertEquals("", captcha.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        captcha.performTextInput("5678")
        captcha.performImeAction()
        assertTrue(requests.isEmpty())
        compose.onNodeWithTag("billing_login").assertIsNotEnabled()
        val other = account.copy(id = "other-fake-id", username = "other-billing-demo")
        compose.runOnIdle { app.value = app.value.copy(data = AccountState(listOf(other), other.id)) }
        assertEquals("", captcha.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        captcha.performTextInput("9012")
        captcha.performImeAction()
        assertEquals(listOf("9012"), requests)
    }

    @Test fun queryStatusKeepsActionsStillAndDisablesDuplicateOperations() {
        val snapshot = BillingSnapshot(metrics, listOf(device))
        val billing = mutableStateOf(BillingUiState(wifiReady = true))
        val fontScale = mutableStateOf(1f)
        var expectedGap = 0f
        compose.setContent { BillingPreviewTheme { AppBackdrop(WallpaperState()) {
            val density = LocalDensity.current
            expectedGap = with(density) { 4.dp.toPx() }
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale.value)) {
                Box(Modifier.width(360.dp).height(680.dp).testTag("billing_layout_host")) {
                    BillingScreen(AppUiState(data = data, loading = false, billing = billing.value), Modifier, {}, {}, {})
                }
            }
        } } }
        // Use unclipped positions and sizes: on a small screen large-font actions can be below the viewport.
        fun bounds(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().let { it.positionInRoot to it.size }
        val fixed = listOf("metric_已用流量", "metric_可用流量", "metric_消费保护", "metric_账户余额",
            "billing_login", "billing_accounts", "billing_offline")
        for (scale in listOf(1f, 1.8f)) {
            compose.runOnIdle { fontScale.value = scale; billing.value = BillingUiState(wifiReady = true) }
            val original = fixed.associateWith(::bounds)
            val status = compose.onNodeWithTag("billing_status_area").fetchSemanticsNode().boundsInRoot
            val accountBounds = compose.onNodeWithTag("billing_account").fetchSemanticsNode().boundsInRoot
            val accountLayout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithTag("billing_account").performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(accountLayout)) }
            assertTrue(status.left >= accountBounds.right)
            assertTrue(status.bottom <= bounds("metric_可用流量").first.y)
            val notices = listOf(true to "正在查询", true to "正在准备登录页", false to "查询完成") +
                BillingProblem.entries.map { false to it.hint } + listOf(false to "已注销；账号不符，请重登",
                    false to "已注销，刷新失败，请重查", false to "预计31日用完", false to "预计够用到月底", false to "")
            for ((running, message) in notices) {
                compose.runOnIdle { billing.value = billing.value.copy(running = running, message = message,
                    snapshot = if (message == "查询完成") snapshot else billing.value.snapshot) }
                fixed.forEach { assertEquals("字号 $scale、提示「$message」使 $it 移动", original[it], bounds(it)) }
                compose.onNodeWithTag("billing_status_area").assertHasNoClickAction()
                compose.onNodeWithTag("billing_status").assertTextEquals(message).assertHasNoClickAction()
                    .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { get ->
                        val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                        assertTrue(get(results))
                        val layout = results.single()
                        assertEquals(accountLayout.single().layoutInput.style.fontSize, layout.layoutInput.style.fontSize)
                        assertEquals(accountLayout.single().layoutInput.style.lineHeight, layout.layoutInput.style.lineHeight)
                        // Content-sized Text can retain a wider paragraph; check painted lines instead of unused layout width.
                        for (line in 0 until layout.lineCount) {
                            assertFalse("字号 $scale 省略提示「$message」", layout.isLineEllipsized(line))
                            assertTrue("字号 $scale 截断提示「$message」", layout.getLineLeft(line) >= -1f &&
                                layout.getLineRight(line) <= layout.size.width + 1f && layout.getLineBottom(line) <= layout.size.height + 1f)
                        }
                    }
                if (running) {
                    val loaderBounds = compose.onNodeWithTag("billing_status_loader").fetchSemanticsNode().boundsInRoot
                    val textBounds = compose.onNodeWithTag("billing_status").fetchSemanticsNode().boundsInRoot
                    assertEquals("加载动画应贴近提示文字", expectedGap, textBounds.left - loaderBounds.right, 1f)
                    assertEquals("加载动画和文字应整体靠右", status.right, textBounds.right, 1f)
                    compose.onNodeWithTag("billing_login").assertIsNotEnabled()
                    compose.onNodeWithTag("billing_accounts").assertIsNotEnabled()
                    compose.onNodeWithTag("billing_offline").assertIsNotEnabled()
                }
                if (message == "正在查询" || message == BillingProblem.CONNECTION.hint) {
                    if (InstrumentationRegistry.getArguments().getString("gxzSavePreview") == "true") {
                        val context = InstrumentationRegistry.getInstrumentation().targetContext
                        context.getExternalFilesDir(null)?.resolve("billing-status-$scale-${if (running) "running" else "error"}.png")
                            ?.outputStream()?.use { compose.onNodeWithTag("billing_layout_host").captureToImage().asAndroidBitmap()
                                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    }
                }
            }
        }
        compose.runOnIdle { billing.value = billing.value.copy(running = true, message = "正在查询") }
        compose.onNodeWithTag("offline_device_0").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("billing_login").performScrollTo().assertIsNotEnabled()
    }

    @Test fun missingDeviceTrafficHasAnExplicitUnknownValue() {
        compose.setContent { BillingPreviewTheme {
            BillingScreen(AppUiState(data = data, loading = false, billing = BillingUiState(wifiReady = true, snapshot = BillingSnapshot(
                metrics, listOf(device.copy(traffic = null))))), Modifier, {}, {}, {})
        } }
        compose.onNodeWithTag("device_traffic_0").performScrollTo()
        compose.onNodeWithText("未获取").assertExists()
        compose.onNodeWithText("0.000 MB").assertDoesNotExist()
    }

    @Test fun largeFontKeepsUsageAndDeviceActionReadableOnSmallScreen() {
        var selected: String? = null
        compose.setContent { BillingPreviewTheme { AppBackdrop(WallpaperState()) {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                BillingScreen(AppUiState(data = data, loading = false, billing = BillingUiState(wifiReady = true, snapshot = BillingSnapshot(
                    metrics, listOf(device)))), Modifier.height(420.dp), {}, {}, { selected = it })
            }
        } } }
        compose.onNodeWithTag("device_traffic_0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1.500 MB").performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { get ->
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(get(results)); assertFalse(results.single().hasVisualOverflow)
        }
        compose.onNodeWithTag("offline_device_0").performScrollTo().performClick()
        assertEquals(device.sessionId, selected)
    }
}

@Composable
private fun BillingPreviewTheme(content: @Composable () -> Unit) = GongXiaoZhuTheme {
    // Match the content color supplied by the real app's Scaffold in standalone previews.
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, content = content)
}
