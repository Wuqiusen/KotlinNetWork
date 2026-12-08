package com.huson.network

import com.huson.network.annotation.Domain
import com.huson.network.annotation.Retry
import com.huson.network.annotation.Timeout
import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

interface RetryApi {
    @GET("get") suspend fun get(): NetResult<String>
    @POST("post") suspend fun post(): NetResult<String>
    @Retry(times = 2) @POST("post") suspend fun postWithRetry(): NetResult<String>
    @Retry(times = 0) @GET("get") suspend fun getWithoutRetry(): NetResult<String>
}

interface DomainApi {
    @GET("order/list") suspend fun main(@Query("x") x: Int): NetResult<String>
    @Domain("pay") @GET("order/list") suspend fun pay(@Query("x") x: Int): NetResult<String>
    @Domain("nope") @GET("a") suspend fun unknown(): NetResult<String>
}

@Domain("pay")
interface PayApi {
    @GET("order/list") suspend fun list(): NetResult<String>
}

interface TimeoutApi {
    @GET("slow") suspend fun normal(): NetResult<String>
    @Timeout(read = 300, unit = TimeUnit.MILLISECONDS) @GET("slow") suspend fun short(): NetResult<String>
    @Timeout(read = 5) @GET("slow") suspend fun long(): NetResult<String>
}

class AnnotationInterceptorsTest {

    private lateinit var server: MockWebServer
    private lateinit var payServer: MockWebServer
    private val attempts = AtomicInteger()
    private val logs = CopyOnWriteArrayList<String>()
    private val ok = """{"returnCode":200,"returnData":"ok"}"""

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        payServer = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
        payServer.shutdown()
    }

    private fun okResponse() = MockResponse().setHeader("Content-Type", "application/json").setBody(ok)

    private fun disconnect() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)

    private fun retryApi(maxRetries: Int? = 2, delay: Duration = 10.milliseconds): RetryApi = NetClient.build {
        // 用 IP 而不是 localhost：localhost 会解析出 IPv4、IPv6 两个地址，OkHttp 会在失败后换另一个地址，
        // 而 MockWebServer 只监听其中一个，会干扰重试次数的统计
        baseUrl = "http://127.0.0.1:${server.port}/"
        logLevel = com.huson.network.config.LogLevel.BASIC
        logger = { logs += it }
        if (maxRetries != null) {
            retry {
                this.maxRetries = maxRetries
                initialDelay = delay
            }
        }
        // 每次真正发出的请求都会经过这里（排在重试拦截器之后）
        addInterceptor(Interceptor { chain -> attempts.incrementAndGet(); chain.proceed(chain.request()) })
        // 关掉 OkHttp 自带的连接失败重试，让计数只反映框架的重试
        okHttp { retryOnConnectionFailure(false) }
    }.create()

    private fun NetResult<*>.error(): NetException {
        assertTrue("期望失败，实际为 $this", this is NetResult.Failure)
        return (this as NetResult.Failure).error
    }

    // ---------------- 重试 ----------------

    @Test
    fun get_networkFailureThenSuccess_isRetried() = runBlocking {
        server.enqueue(disconnect())
        server.enqueue(okResponse())

        assertEquals(NetResult.Success("ok", null), retryApi().get())
        assertEquals(2, attempts.get())
        assertTrue("应记录重试日志：$logs", logs.any { it.startsWith("重试 1/2：GET") })
    }

    @Test
    fun get_retriesExhausted_isNetworkFailure() = runBlocking {
        repeat(3) { server.enqueue(disconnect()) }

        assertTrue(retryApi().get().error() is NetException.Network)
        assertEquals(3, attempts.get())
    }

    @Test
    fun post_isNotRetriedByDefault() = runBlocking {
        server.enqueue(disconnect())
        server.enqueue(okResponse())

        assertTrue(retryApi().post().error() is NetException.Network)
        assertEquals(1, attempts.get())
    }

    @Test
    fun post_withRetryAnnotation_isRetried() = runBlocking {
        server.enqueue(disconnect())
        server.enqueue(okResponse())

        assertEquals(NetResult.Success("ok", null), retryApi(maxRetries = 0).postWithRetry())
        assertEquals(2, attempts.get())
    }

    @Test
    fun retryZeroAnnotation_disablesRetry() = runBlocking {
        server.enqueue(disconnect())
        server.enqueue(okResponse())

        assertTrue(retryApi().getWithoutRetry().error() is NetException.Network)
        assertEquals(1, attempts.get())
    }

    @Test
    fun defaultConfig_doesNotRetry() = runBlocking {
        server.enqueue(disconnect())
        server.enqueue(okResponse())

        assertTrue(retryApi(maxRetries = null).get().error() is NetException.Network)
        assertEquals(1, attempts.get())
    }

    @Test
    fun http503_isRetried_http500_isNot() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(okResponse())
        server.enqueue(MockResponse().setResponseCode(500))
        val api = retryApi()

        assertEquals(NetResult.Success("ok", null), api.get())
        assertEquals(500, (api.get().error() as NetException.Http).httpCode)
        assertEquals(3, attempts.get())
    }

    @Test
    fun http503_retriesExhausted_returnsLastResponse() = runBlocking {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }

        assertEquals(503, (retryApi().get().error() as NetException.Http).httpCode)
        assertEquals(3, attempts.get())
    }

    @Test
    fun cancelDuringBackoff_stopsWithoutFurtherAttempts() = runBlocking {
        server.enqueue(disconnect())
        server.enqueue(okResponse())
        val api = retryApi(delay = 1.seconds)

        val deferred = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { api.get() }
        val deadline = System.currentTimeMillis() + 2_000
        while (attempts.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        Thread.sleep(100) // 此时正处于 1 秒的重试等待中
        deferred.cancel()

        Thread.sleep(1_500) // 没有取消检查的话，1 秒后会发出第二次请求
        assertEquals(1, attempts.get())
        assertTrue(deferred.isCancelled)
    }

    // ---------------- 多域名 ----------------

    private fun domainClient() = NetClient.build {
        baseUrl = server.url("/api/").toString()
        domain("pay", payServer.url("/v2/").toString())
    }

    @Test
    fun domainAnnotation_rewritesHostAndBasePath() = runBlocking {
        payServer.enqueue(okResponse())
        server.enqueue(okResponse())
        val api = domainClient().create<DomainApi>()

        api.pay(1)
        api.main(2)

        assertEquals("/v2/order/list?x=1", payServer.takeRequest().path)
        assertEquals("/api/order/list?x=2", server.takeRequest().path)
    }

    @Test
    fun domainAnnotation_onInterface_appliesToAllMethods() = runBlocking {
        payServer.enqueue(okResponse())

        assertEquals(NetResult.Success("ok", null), domainClient().create<PayApi>().list())
        assertEquals("/v2/order/list", payServer.takeRequest().path)
    }

    @Test
    fun unknownDomain_isFailureWithClearMessage_andNoRequest() = runBlocking {
        val error = domainClient().create<DomainApi>().unknown().error()

        assertTrue(error is NetException.Unknown)
        assertTrue(error.message, error.message.contains("nope"))
        assertEquals(0, server.requestCount + payServer.requestCount)
    }

    @Test(expected = IllegalArgumentException::class)
    fun domainWithoutTrailingSlash_isRejectedAtBuild() {
        NetClient.build {
            baseUrl = server.url("/").toString()
            domain("pay", "https://pay.example.com/v2")
        }
    }

    // ---------------- 单接口超时 ----------------

    private fun timeoutApi(globalRead: Duration): TimeoutApi = NetClient.build {
        baseUrl = server.url("/").toString()
        timeout { read = globalRead }
    }.create()

    private fun slowResponse() = okResponse().setHeadersDelay(1, TimeUnit.SECONDS)

    @Test
    fun timeoutAnnotation_shorterThanGlobal() = runBlocking {
        server.enqueue(slowResponse())
        server.enqueue(slowResponse())
        val api = timeoutApi(globalRead = 5.seconds)

        val error = api.short().error() as NetException.Network
        assertEquals(NetException.Network.Reason.TIMEOUT, error.reason)
        assertEquals(NetResult.Success("ok", null), api.normal())
    }

    @Test
    fun timeoutAnnotation_longerThanGlobal() = runBlocking {
        server.enqueue(slowResponse())
        server.enqueue(slowResponse())
        val api = timeoutApi(globalRead = 300.milliseconds)

        assertEquals(NetResult.Success("ok", null), api.long())
        assertEquals(NetException.Network.Reason.TIMEOUT, (api.normal().error() as NetException.Network).reason)
    }

    @Test
    fun nonRetrofitRequest_ignoresAnnotations() {
        // 上传、下载等不经过 Retrofit 的请求没有方法注解，不受影响
        server.enqueue(okResponse())
        val client = domainClient()

        val response = client.okHttpClient.newCall(okhttp3.Request.Builder().url(server.url("/raw")).build()).execute()

        response.use { assertEquals(200, it.code) }
        assertNull(payServer.takeRequest(100, TimeUnit.MILLISECONDS))
    }
}
