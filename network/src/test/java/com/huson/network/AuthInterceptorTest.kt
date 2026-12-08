package com.huson.network

import com.huson.network.auth.AuthHandler
import com.huson.network.auth.ExpiredContext
import com.huson.network.auth.NoAuth
import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Call
import retrofit2.http.GET
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

interface AuthTestApi {
    @GET("task") suspend fun task(): NetResult<String>
    @GET("task") suspend fun taskLegacy(): LegacyResult<String>
    @NoAuth @GET("task") suspend fun taskNoAuth(): NetResult<String>
    @NoAuth @GET("refresh") fun refresh(): Call<NetResult<String>>
    @GET("gateway") suspend fun gateway(): NetResult<String>
}

/** token 存在内存里；refresh 返回新 token 表示刷新成功，返回 null 表示失败 */
class TestAuthHandler(
    @Volatile var token: String?,
    private val expiredWhen: (ExpiredContext) -> Boolean = { it.bizCode == 502 },
    private val refresh: () -> String? = { null },
) : AuthHandler {
    val refreshCount = AtomicInteger()
    val reLoginMessages = CopyOnWriteArrayList<String>()

    override fun currentToken() = token
    override fun applyAuth(builder: Request.Builder) {
        token?.let { builder.header("token", it) }
    }
    override fun isExpired(context: ExpiredContext) = expiredWhen(context)
    override fun refreshToken(): Boolean {
        refreshCount.incrementAndGet()
        token = refresh() ?: return false
        return true
    }
    override fun onReLogin(message: String) {
        reLoginMessages += message
    }
}

class AuthInterceptorTest {

    private lateinit var server: MockWebServer

    /** 服务端认可的 token，其他 token 一律返回 returnCode 502 */
    @Volatile private var validToken = "new-token"

    private val okBody = """{"returnCode":200,"returnInfo":"成功","returnData":"任务列表"}"""
    private val expiredBody = """{"returnCode":502,"returnInfo":"登录已过期，请重新登录"}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/gateway" -> MockResponse().setResponseCode(502).setBody("<html>Bad Gateway</html>")
                "/refresh" -> json("""{"returnCode":200,"returnData":"$validToken"}""")
                else -> json(if (request.getHeader("token") == validToken) okBody else expiredBody)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun api(handler: AuthHandler, debounce: Duration = 1.hours): AuthTestApi = NetClient.build {
        baseUrl = server.url("/").toString()
        authHandler = handler
        reLoginDebounce = debounce
        callbackExecutor = Executor { it.run() }
    }.create()

    private fun NetResult<*>.authExpired(): NetException.AuthExpired {
        val error = (this as? NetResult.Failure)?.error
        assertTrue("期望 AuthExpired，实际为 $this", error is NetException.AuthExpired)
        return error as NetException.AuthExpired
    }

    @Test
    fun validToken_passesThrough_withAuthHeader() = runBlocking {
        val handler = TestAuthHandler(token = "new-token")

        assertEquals(NetResult.Success("任务列表", "成功"), api(handler).task())
        assertEquals("new-token", server.takeRequest().getHeader("token"))
        assertEquals(0, handler.refreshCount.get())
        assertTrue(handler.reLoginMessages.isEmpty())
    }

    @Test
    fun expired_withoutRefresh_reLoginsOnce_andDoesNotRetry() = runBlocking {
        val recorder = TestAuthHandler(token = "old-token")
        // 不重写 refreshToken，验证接口默认实现：不刷新，直接重新登录
        val handler = object : AuthHandler {
            override fun currentToken() = recorder.currentToken()
            override fun applyAuth(builder: Request.Builder) = recorder.applyAuth(builder)
            override fun isExpired(context: ExpiredContext) = recorder.isExpired(context)
            override fun onReLogin(message: String) = recorder.onReLogin(message)
        }

        val error = api(handler).task().authExpired()

        assertEquals(502, error.code)
        assertEquals("登录已过期，请重新登录", error.message)
        assertEquals(listOf("登录已过期，请重新登录"), recorder.reLoginMessages)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun expired_refreshSucceeds_retriesWithNewToken() = runBlocking {
        val handler = TestAuthHandler(token = "old-token", refresh = { "new-token" })

        assertEquals(NetResult.Success("任务列表", "成功"), api(handler).task())
        assertEquals("old-token", server.takeRequest().getHeader("token"))
        assertEquals("new-token", server.takeRequest().getHeader("token"))
        assertEquals(1, handler.refreshCount.get())
        assertTrue(handler.reLoginMessages.isEmpty())
    }

    @Test
    fun concurrentExpired_refreshOnlyOnce() = runBlocking {
        val handler = TestAuthHandler(token = "old-token", refresh = {
            Thread.sleep(200) // 让其他请求在刷新期间到达
            "new-token"
        })
        val api = api(handler)

        val results = List(10) { async(Dispatchers.IO) { api.task() } }.awaitAll()

        assertTrue("全部应成功：$results", results.all { it == NetResult.Success("任务列表", "成功") })
        assertEquals(1, handler.refreshCount.get())
        assertTrue(handler.reLoginMessages.isEmpty())
    }

    @Test
    fun concurrentExpired_refreshFails_refreshOnceAndReLoginOnce() = runBlocking {
        val handler = TestAuthHandler(token = "old-token", refresh = {
            Thread.sleep(200)
            null
        })
        val api = api(handler)

        val results = List(10) { async(Dispatchers.IO) { api.task() } }.awaitAll()

        results.forEach { it.authExpired() }
        assertEquals(1, handler.refreshCount.get())
        assertEquals(1, handler.reLoginMessages.size)
    }

    @Test
    fun refreshedTokenStillRejected_givesUpAfterOneRetry() = runBlocking {
        val handler = TestAuthHandler(token = "old-token", refresh = { "also-bad-token" })

        api(handler).task().authExpired()

        assertEquals(2, server.requestCount)
        assertEquals(1, handler.refreshCount.get())
        assertEquals(1, handler.reLoginMessages.size)
    }

    @Test
    fun refreshViaNoAuthCallExecute_doesNotDeadlockOrRecurse() = runBlocking {
        lateinit var api: AuthTestApi
        val handler = TestAuthHandler(token = "old-token", refresh = {
            (api.refresh().execute().body() as? NetResult.Success)?.data
        })
        api = api(handler)

        val results = List(8) { async(Dispatchers.IO) { api.task() } }.awaitAll()

        assertTrue("全部应成功：$results", results.all { it is NetResult.Success })
        assertEquals(1, handler.refreshCount.get())
    }

    @Test
    fun refreshThrowsIOException_isNetworkFailure_noReLogin() = runBlocking {
        val handler = TestAuthHandler(token = "old-token", refresh = { throw IOException("刷新接口超时") })

        val error = (api(handler).task() as NetResult.Failure).error

        assertTrue("期望 Network，实际为 $error", error is NetException.Network)
        assertTrue(handler.reLoginMessages.isEmpty())
    }

    @Test
    fun gatewayHttp502_isNotAuthExpired() = runBlocking {
        val handler = TestAuthHandler(token = "new-token")

        val error = (api(handler).gateway() as NetResult.Failure).error

        assertTrue("期望 Http，实际为 $error", error is NetException.Http)
        assertTrue(handler.reLoginMessages.isEmpty())
    }

    @Test
    fun customRule_http401_canBeTreatedAsExpired() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(401).setBody("Unauthorized")
        }
        val handler = TestAuthHandler(token = "any", expiredWhen = { it.httpCode == 401 })

        val error = api(handler).task().authExpired()

        assertEquals(401, error.code)
        assertEquals("登录已失效，请重新登录", error.message)
        assertEquals(1, handler.reLoginMessages.size)
    }

    @Test
    fun noAuthApi_skipsTokenAndExpiryCheck() = runBlocking {
        val handler = TestAuthHandler(token = "old-token", refresh = { "new-token" })

        val error = (api(handler).taskNoAuth() as NetResult.Failure).error

        assertTrue("@NoAuth 接口的 502 是普通业务失败：$error", error is NetException.Api)
        assertNull(server.takeRequest().getHeader("token"))
        assertEquals(0, handler.refreshCount.get())
        assertTrue(handler.reLoginMessages.isEmpty())
    }

    @Test
    fun legacyReturnType_stillGetsBody_andReLoginIsTriggered() = runBlocking {
        val handler = TestAuthHandler(token = "old-token")

        val legacy = api(handler).taskLegacy()

        assertEquals(502, legacy.returnCode)
        assertEquals(1, handler.reLoginMessages.size)
    }

    @Test
    fun reLogin_isDebounced() = runBlocking {
        val handler = TestAuthHandler(token = "old-token")
        val api = api(handler, debounce = 1.hours)

        repeat(3) { api.task().authExpired() }

        assertEquals(1, handler.reLoginMessages.size)
    }

    @Test
    fun reLogin_notDebouncedWhenWindowIsZero() = runBlocking {
        val handler = TestAuthHandler(token = "old-token")
        val api = api(handler, debounce = Duration.ZERO)

        repeat(3) { api.task().authExpired() }

        assertEquals(3, handler.reLoginMessages.size)
    }

    @Test
    fun afterReLoginWithNewToken_requestsSucceedAgain() = runBlocking {
        val handler = TestAuthHandler(token = "old-token")
        val api = api(handler)
        api.task().authExpired()

        handler.token = "new-token" // 模拟用户重新登录

        assertEquals(NetResult.Success("任务列表", "成功"), api.task())
    }

    @Test
    fun handlerThrowing_isFailureNotCrash() = runBlocking {
        val handler = TestAuthHandler(token = "old-token", expiredWhen = { error("规则写错了") })

        val error = (api(handler).task() as NetResult.Failure).error

        assertTrue("期望 Unknown，实际为 $error", error is NetException.Unknown)
        assertEquals("规则写错了", error.cause?.message)
    }
}
