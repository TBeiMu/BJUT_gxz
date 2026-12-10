package io.github.tbeimu.gongxiaozhu.network

import io.github.tbeimu.gongxiaozhu.data.NetworkMode
import java.net.Proxy
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HttpPortalTransportTest {
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private lateinit var transport: HttpPortalTransport
    private val originalRequests = java.util.Collections.synchronizedList(mutableListOf<okhttp3.Request>())
    private val testDns = NetworkDns { listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) }

    @Before fun setup() {
        server = MockWebServer()
        server.start()
        // Test-only destination rewrite: production requests retain their fixed campus origins.
        client = portalClientBuilder().addInterceptor { chain ->
            val original = chain.request()
            originalRequests += original
            val local = original.url.newBuilder().scheme("http").host("127.0.0.1").port(server.port).build()
            chain.proceed(original.newBuilder().url(local).build())
        }.build()
        transport = HttpPortalTransport(client)
    }

    @After fun cleanup() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        server.shutdown()
    }

    @Test fun clientDisablesRedirectsProxiesAndAutomaticRetries() {
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertEquals(8000, client.callTimeoutMillis)
    }

    @Test fun connectivityCheckUsesFixedHttpsUrlWithoutCredentialsAndRequires204() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(HttpPortalTransport(client, client, testDns).hasIpv4Internet())
        val request = originalRequests.first()
        assertTrue(request.url.host in setOf("connectivitycheck.platform.hicloud.com", "connect.rom.miui.com"))
        assertEquals("GET", request.method)
        assertNull(request.url.query)
        assertNull(request.body)
        assertNull(request.header("Authorization"))
        assertNull(request.header("Cookie"))
        assertEquals("no-store", request.header("Cache-Control"))
    }

    @Test fun connectivityCheckRejectsCaptivePagesRedirectsAndHttpErrors() = runBlocking {
        val checker = HttpPortalTransport(client, client, testDns)
        server.enqueue(MockResponse().setBody("<html>login required</html>"))
        server.enqueue(MockResponse().setBody("<html>login required</html>"))
        assertFalse(checker.hasIpv4Internet())
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/login")))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/login")))
        assertFalse(checker.hasIpv4Internet())
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))
        assertFalse(checker.hasIpv4Internet())
        assertEquals(6, server.requestCount)
        assertTrue(originalRequests.none { it.url.host == server.hostName })
    }

    @Test fun failedPrimaryUsesOnlyFixedHttpsBackupOnSameBoundFactoryWithoutCredentials() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://example.org/captive"))
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(HttpPortalTransport(client, client, testDns).hasIpv4Internet())
        assertEquals(setOf("connectivitycheck.platform.hicloud.com", "connect.rom.miui.com"), originalRequests.map { it.url.host }.toSet())
        originalRequests.forEach { request ->
            assertEquals("https", request.url.scheme)
            assertEquals("GET", request.method)
            assertNull(request.url.query)
            assertNull(request.body)
            assertNull(request.header("Cookie"))
            assertNull(request.header("Authorization"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun unreachablePrimaryCanUseBackupButBackupHtmlIsNotConnectivityProof() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(HttpPortalTransport(client, client, testDns).hasIpv4Internet())
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("<html>ordinary web page</html>"))
        assertFalse(HttpPortalTransport(client, client, testDns).hasIpv4Internet())
        assertEquals(4, server.requestCount)
    }

    @Test fun connectivityCheckNeverFallsBackToUnboundDefaultNetwork() = runBlocking {
        assertFalse(transport.hasIpv4Internet())
        assertEquals(0, server.requestCount)
    }

    @Test fun ipv6OnlyDnsCannotCountAsIpv4Connectivity() = runBlocking {
        val ipv6 = InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 })
        assertFalse(HttpPortalTransport(client, client, NetworkDns { listOf(ipv6) }).hasIpv4Internet())
        assertEquals(0, server.requestCount)
    }

    @Test fun stalledDnsIsCancelledInsideOverallProbeDeadline() = kotlinx.coroutines.test.runTest {
        var cancelled = 0
        val dns = NetworkDns { try { kotlinx.coroutines.awaitCancellation() } finally { cancelled++ } }
        assertFalse(HttpPortalTransport(client, client, dns).hasIpv4Internet())
        assertEquals(4000, testScheduler.currentTime)
        assertEquals(2, cancelled)
        assertEquals(0, server.requestCount)
    }

    @Test fun successfulProbePublishesConfirmationBeforeCancelledDnsFinishes() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val confirmed = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val dns = NetworkDns { host ->
            if (host.contains("hicloud")) {
                started.complete(Unit)
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { cleaning.complete(Unit); finishCleanup.await() }
                }
            } else { started.await(); testDns.lookup(host) }
        }
        server.enqueue(MockResponse().setResponseCode(204))
        val checker = DiagnosticPortalTransport(HttpPortalTransport(client, client, dns), {})
        val pending = async { checker.hasIpv4Internet { confirmed.complete(Unit) } }
        try {
            withTimeout(2000) { cleaning.await() }
            assertTrue(confirmed.isCompleted); assertFalse(pending.isCompleted)
        } finally { finishCleanup.complete(Unit) }
        assertTrue(withTimeout(2000) { pending.await() })
        assertEquals(1, server.requestCount)
    }

    @Test fun cancelledConnectivityCheckCancelsBoundHttpCall() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = async(Dispatchers.Default) { HttpPortalTransport(client, client, testDns).hasIpv4Internet() }
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        withTimeout(2000) { pending.cancelAndJoin() }
        assertTrue(pending.isCancelled)
        assertTrue(client.dispatcher.runningCalls().all { it.isCanceled() })
    }

    @Test fun getEncodesSpecialCharactersWithoutAddingParameters() = runBlocking {
        server.enqueue(MockResponse().setBody("{\"result\":1}"))
        val password = "  demo&+%?=中文#  "
        transport.execute(PortalRequest(PortalEndpoint.PUBLIC_LOGIN, listOf("upass" to password, "DDDDD" to "demo+&user")))
        val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals(password, recorded.requestUrl!!.queryParameter("upass"))
        assertEquals("demo+&user", recorded.requestUrl!!.queryParameter("DDDDD"))
        assertEquals(2, recorded.requestUrl!!.querySize)
        assertEquals("GET", recorded.method)
        assertFalse(recorded.path!!.contains("中文"))
    }

    @Test fun dormLoginEncodesExactPasswordAtItsFixedEndpoint() = runBlocking {
        server.enqueue(MockResponse().setBody("OK"))
        val password = "  demo&+%?=中文#  "
        transport.execute(PortalRequest(PortalEndpoint.DORM_LOGIN, listOf("user_password" to password, "user_account" to "fictional@campus")))
        val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("GET", recorded.method)
        assertEquals(password, recorded.requestUrl!!.queryParameter("user_password"))
        assertEquals("fictional@campus", recorded.requestUrl!!.queryParameter("user_account"))
        assertEquals(2, recorded.requestUrl!!.querySize)
        assertEquals("10.21.221.98", originalRequests.single().url.host)
        assertEquals(801, originalRequests.single().url.port)
        assertEquals("/eportal/", originalRequests.single().url.encodedPath)
    }

    @Test fun credentialRedirectIsRejectedWithoutSecondRequest() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/unexpected")))
        server.enqueue(MockResponse().setBody("must not follow"))
        assertEquals(PortalProblem.REDIRECT, failure(PortalRequest(PortalEndpoint.PUBLIC_LOGIN,
            listOf("upass" to "demo-secret"))).problem)
        assertEquals(1, server.requestCount)
    }

    @Test fun serviceUnavailableMustNotAutomaticallyResubmitCredentials() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody("{\"result\":1}"))
        assertEquals(PortalProblem.CONNECTION, failure(PortalRequest(PortalEndpoint.PUBLIC_LOGIN,
            listOf("upass" to "demo-secret"))).problem)
        assertEquals(1, server.requestCount)
    }

    @Test fun serviceUnavailableMustNotAutomaticallyRepeatDormLogin() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody("{\"result\":1}"))
        assertEquals(PortalProblem.CONNECTION, failure(PortalRequest(PortalEndpoint.DORM_LOGIN,
            listOf("user_password" to "demo-secret"))).problem)
        assertEquals(1, server.requestCount)
    }

    @Test fun oversizedAndChunkedResponsesAreBounded() = runBlocking {
        server.enqueue(MockResponse().setBody("x".repeat(128 * 1024 + 1)))
        assertEquals(PortalProblem.RESPONSE, failure(PortalRequest(PortalEndpoint.PUBLIC_STATUS)).problem)
        server.enqueue(MockResponse().setChunkedBody("x".repeat(128 * 1024 + 1), 4096))
        assertEquals(PortalProblem.RESPONSE, failure(PortalRequest(PortalEndpoint.PUBLIC_STATUS)).problem)
    }

    @Test fun legacyHtmlCharsetIsDecoded() = runBlocking {
        val text = "<meta charset=gb2312>模拟认证页面"
        server.enqueue(MockResponse().setBody(okio.Buffer().write(text.toByteArray(charset("GB2312")))))
        assertEquals(text, transport.execute(PortalRequest(PortalEndpoint.DORM_STATUS)))
    }

    @Test fun cancelledRequestStopsHttpCall() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = async(Dispatchers.Default) { transport.execute(PortalRequest(PortalEndpoint.PUBLIC_STATUS)) }
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        withTimeout(2000) { pending.cancelAndJoin() }
        assertTrue(pending.isCancelled)
        assertTrue(client.dispatcher.runningCalls().all { it.isCanceled() })
    }

    @Test fun automaticLoginShowsTimeoutWhenNeitherPortalAnswers() = runBlocking {
        repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
        val fastClient = client.newBuilder().callTimeout(800, TimeUnit.MILLISECONDS).build()
        val notice = CampusConnectionNotice(this).apply { setVisible(true) }
        val starts = mutableListOf<String>()
        val controller = CampusLoginController(this, CampusLogin(), { error("No credential reads expected") }, starts::add, {})
        val observer = launch { controller.state.collect(notice::update) }
        try {
            controller.configure(true, true, NetworkMode.AUTO, "fictional-account")
            controller.wifiChanged(WifiConnection("fictional-wifi", HttpPortalTransport(fastClient)))
            controller.enterForeground()
            check(controller.serviceStarted(starts.single()))
            val result = withTimeout(3000) { controller.state.first { it.taskId != null && !it.running } }
            assertEquals(LoginTaskOutcome.TIMED_OUT, result.outcome)
            assertTrue(result.message.startsWith("登录超时"))
            withTimeout(1000) { notice.state.first { it?.phase == CampusTitlePhase.TIMED_OUT } }
            assertNull(result.mode)
            assertFalse(result.completed)
            assertEquals(setOf("10.21.251.3", "10.21.221.98"), originalRequests.map { it.url.host }.toSet())
            assertEquals(listOf("/drcom/chkstatus", "/drcom/chkstatus"), originalRequests.map { it.url.encodedPath })
        } finally {
            observer.cancelAndJoin()
        }
    }

    @Test fun timeoutAndHttpErrorsNeverEchoServerContent() = runBlocking {
        val fastClient = client.newBuilder().callTimeout(150, TimeUnit.MILLISECONDS).build()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        try {
            HttpPortalTransport(fastClient).execute(PortalRequest(PortalEndpoint.PUBLIC_STATUS))
            fail("Expected timeout")
        } catch (error: PortalException) {
            assertEquals(PortalProblem.TIMED_OUT, error.problem)
            assertNull(error.cause)
        }
        server.enqueue(MockResponse().setResponseCode(500).setBody("secret server echo"))
        val error = failure(PortalRequest(PortalEndpoint.PUBLIC_LOGIN))
        assertEquals(PortalProblem.CONNECTION, error.problem)
        assertFalse(error.message!!.contains("secret server echo"))
        assertNull(error.cause)
    }

    @Test fun responseBodyReadTimeoutRetainsItsType() = runBlocking {
        val fastClient = client.newBuilder().readTimeout(250, TimeUnit.MILLISECONDS).build()
        server.enqueue(MockResponse().setBody("{\"result\":1}").setBodyDelay(1200, TimeUnit.MILLISECONDS))
        try {
            HttpPortalTransport(fastClient).execute(PortalRequest(PortalEndpoint.DORM_STATUS))
            fail("Expected body read timeout")
        } catch (error: PortalException) {
            assertEquals(PortalProblem.TIMED_OUT, error.problem)
            assertNull(error.cause)
        }
    }

    @Test fun totalCallTimeoutDuringResponseBodyRetainsItsType() = runBlocking {
        val fastClient = client.newBuilder().callTimeout(250, TimeUnit.MILLISECONDS).build()
        server.enqueue(MockResponse().setBody("{\"result\":1}").setBodyDelay(1200, TimeUnit.MILLISECONDS))
        try {
            HttpPortalTransport(fastClient).execute(PortalRequest(PortalEndpoint.PUBLIC_STATUS))
            fail("Expected call timeout while reading response body")
        } catch (error: PortalException) {
            assertEquals(PortalProblem.TIMED_OUT, error.problem)
            assertNull(error.cause)
        }
    }

    @Test fun requestsNeverExposeParametersInToString() {
        assertFalse(PortalRequest(PortalEndpoint.PUBLIC_LOGIN, listOf("upass" to "demo-secret")).toString().contains("demo-secret"))
    }

    private suspend fun failure(request: PortalRequest): PortalException = try {
        transport.execute(request)
        throw AssertionError("Expected safe transport error")
    } catch (error: CancellationException) { throw error }
    catch (error: PortalException) { error }
}
