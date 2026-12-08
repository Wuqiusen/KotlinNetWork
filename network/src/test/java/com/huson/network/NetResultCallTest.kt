package com.huson.network

import com.huson.network.config.LogLevel
import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import com.huson.network.result.PageData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Header
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

data class User(val id: Int, val name: String)

/** 老项目里的写法，用来验证不返回 NetResult 的接口不受影响 */
data class LegacyResult<T>(val returnCode: Int?, val returnInfo: String?, val returnData: T?)

interface TestApi {
    @GET("user") suspend fun user(): NetResult<User>
    @GET("user") fun userCall(): Call<NetResult<User>>
    @GET("sign") suspend fun sign(): NetResult<Unit>
    @GET("list") suspend fun list(): NetResult<List<User>>
    @GET("arrayList") suspend fun arrayList(): NetResult<ArrayList<User>>
    @GET("page") suspend fun page(): NetResult<PageData<User>>
    @GET("legacy") suspend fun legacy(): LegacyResult<User>
    @GET("header") suspend fun withHeader(@Header("time") time: String): NetResult<Unit>
}

class NetResultCallTest {

    private lateinit var server: MockWebServer
    private lateinit var api: TestApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = newClient().create()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun newClient(readTimeoutMs: Long = 2_000) = NetClient.build {
        baseUrl = server.url("/").toString()
        logLevel = LogLevel.NONE
        timeout { read = readTimeoutMs.milliseconds }
        headers { mapOf("Device-MODEL" to "测试机型", "time" to "123") }
    }

    private fun enqueueJson(json: String, httpCode: Int = 200) {
        server.enqueue(MockResponse().setResponseCode(httpCode).setHeader("Content-Type", "application/json").setBody(json))
    }

    private inline fun <reified E : NetException> NetResult<*>.assertFailure(): E {
        assertTrue("期望失败，实际为 $this", this is NetResult.Failure)
        val error = (this as NetResult.Failure).error
        assertTrue("期望 ${E::class.simpleName}，实际为 $error", error is E)
        return error as E
    }

    @Test
    fun success_parsesReturnData() = runBlocking {
        enqueueJson("""{"returnCode":200,"returnInfo":"成功","returnData":{"id":1,"name":"张三"}}""")

        val result = api.user()

        assertEquals(NetResult.Success(User(1, "张三"), "成功"), result)
    }

    @Test
    fun success_returnCodeAsString() = runBlocking {
        enqueueJson("""{"returnCode":"200","returnInfo":"成功","returnData":{"id":1,"name":"张三"}}""")

        assertEquals(User(1, "张三"), (api.user() as NetResult.Success).data)
    }

    @Test
    fun unit_ignoresReturnData() = runBlocking {
        enqueueJson("""{"returnCode":200,"returnInfo":"打卡成功","returnData":"任意内容"}""")
        enqueueJson("""{"returnCode":200,"returnInfo":"打卡成功","returnData":null}""")

        assertEquals(NetResult.Success(Unit, "打卡成功"), api.sign())
        assertEquals(NetResult.Success(Unit, "打卡成功"), api.sign())
    }

    @Test
    fun nullData_givesEmptyCollections() = runBlocking {
        enqueueJson("""{"returnCode":200,"returnInfo":"成功","returnData":null}""")
        enqueueJson("""{"returnCode":200,"returnInfo":"成功"}""")
        enqueueJson("""{"returnCode":200,"returnInfo":"成功","returnData":null}""")

        assertEquals(emptyList<User>(), (api.list() as NetResult.Success).data)
        assertEquals(ArrayList<User>(), (api.arrayList() as NetResult.Success).data)
        assertEquals(emptyList<User>(), (api.page() as NetResult.Success).data.list)
    }

    @Test
    fun nullData_forObject_isEmptyData() = runBlocking {
        enqueueJson("""{"returnCode":200,"returnInfo":"暂无车辆","returnData":null}""")

        val error = api.user().assertFailure<NetException.EmptyData>()
        assertEquals("暂无车辆", error.message)
    }

    @Test
    fun pageData_parsesAndHandlesNullList() = runBlocking {
        enqueueJson("""{"returnCode":200,"returnData":{"current":1,"total":3,"list":[{"id":1,"name":"a"},{"id":2,"name":"b"}]}}""")
        enqueueJson("""{"returnCode":200,"returnData":{"current":2,"total":null,"list":null}}""")

        val page = (api.page() as NetResult.Success).data
        assertEquals(listOf(User(1, "a"), User(2, "b")), page.list)
        assertEquals(3, page.total)
        assertTrue(page.hasMore(pageSize = 2))

        val emptyPage = (api.page() as NetResult.Success).data
        assertEquals(2, emptyPage.current)
        assertEquals(0, emptyPage.total)
        assertEquals(emptyList<User>(), emptyPage.list)
    }

    @Test
    fun businessFailure_isApiException() = runBlocking {
        enqueueJson("""{"returnCode":500,"returnInfo":"参数错误","returnData":{"unexpected":true}}""")

        val error = api.user().assertFailure<NetException.Api>()
        assertEquals(500, error.code)
        assertEquals("参数错误", error.message)
    }

    @Test
    fun returnCode502_withoutAuthHandler_isPlainApiException() = runBlocking {
        // 没配置 AuthHandler 时框架不认识“失效”，502 只是普通业务失败
        enqueueJson("""{"returnCode":502,"returnInfo":"登录已过期"}""")

        assertEquals(502, api.user().assertFailure<NetException.Api>().code)
    }

    @Test
    fun httpError_readsMessageFromBody() = runBlocking {
        enqueueJson("""{"returnCode":500,"returnInfo":"服务器开小差了"}""", httpCode = 500)

        val error = api.user().assertFailure<NetException.Http>()
        assertEquals(500, error.httpCode)
        assertEquals("服务器开小差了", error.message)
    }

    @Test
    fun gateway502_html_isHttpException() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>Bad Gateway</html>"))

        val error = api.user().assertFailure<NetException.Http>()
        assertEquals(502, error.httpCode)
        assertEquals("服务器异常（HTTP 502）", error.message)
    }

    @Test
    fun malformedJson_isParseException() = runBlocking {
        enqueueJson("""{"returnCode":200,"returnData":{"id":""")
        enqueueJson("""[1,2,3]""")
        enqueueJson("""{"returnInfo":"缺少 code"}""")
        enqueueJson("""{"returnCode":200,"returnData":"不是对象"}""")

        repeat(4) { api.user().assertFailure<NetException.Parse>() }
    }

    @Test
    fun timeout_isNetworkTimeout() = runBlocking {
        val slowApi = newClient(readTimeoutMs = 200).create<TestApi>()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val error = slowApi.user().assertFailure<NetException.Network>()
        assertEquals(NetException.Network.Reason.TIMEOUT, error.reason)
    }

    @Test
    fun connectionRefused_isConnectFailed() = runBlocking {
        val port = server.port
        server.shutdown()
        val deadApi = NetClient.build { baseUrl = "http://127.0.0.1:$port/" }.create<TestApi>()

        val error = deadApi.user().assertFailure<NetException.Network>()
        assertEquals(NetException.Network.Reason.CONNECT_FAILED, error.reason)
    }

    @Test
    fun coroutineCancellation_isNotSwallowedAsFailure() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val deferred = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { api.user() }
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        deferred.cancel()

        val outcome = withTimeoutOrNull(2_000) { runCatching { deferred.await() } }
        assertNotNull("取消后 await 没有及时结束", outcome)
        assertTrue("期望 CancellationException，实际为 $outcome", outcome!!.exceptionOrNull() is CancellationException)
    }

    @Test
    fun canceledCall_reportsOnFailure_notFailureResult() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val latch = CountDownLatch(1)
        var response: Response<NetResult<User>>? = null
        var failure: Throwable? = null

        val call = api.userCall()
        call.enqueue(object : Callback<NetResult<User>> {
            override fun onResponse(call: Call<NetResult<User>>, r: Response<NetResult<User>>) {
                response = r
                latch.countDown()
            }

            override fun onFailure(call: Call<NetResult<User>>, t: Throwable) {
                failure = t
                latch.countDown()
            }
        })
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        call.cancel()

        assertTrue("取消后没有回调", latch.await(2, TimeUnit.SECONDS))
        assertNull("取消不应该变成 NetResult.Failure：$response", response)
        assertTrue(failure is IOException)
    }

    @Test
    fun legacyReturnType_stillUsesGson() = runBlocking {
        enqueueJson("""{"returnCode":500,"returnInfo":"失败","returnData":null}""")

        assertEquals(LegacyResult<User>(500, "失败", null), api.legacy())
    }

    @Test
    fun commonHeaders_addedButNotOverridingApiHeader() = runBlocking {
        enqueueJson("""{"returnCode":200}""")

        api.withHeader(time = "999")

        val request = server.takeRequest()
        assertEquals("测试机型", request.getHeader("Device-MODEL"))
        assertEquals("999", request.getHeader("time"))
    }

    @Test
    fun headersProviderThrowing_isFailureNotCrash() = runBlocking {
        val brokenApi = NetClient.build {
            baseUrl = server.url("/").toString()
            headers { error("token 读取失败") }
        }.create<TestApi>()

        val error = brokenApi.user().assertFailure<NetException.Unknown>()
        assertEquals("token 读取失败", error.cause?.message)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }
}
