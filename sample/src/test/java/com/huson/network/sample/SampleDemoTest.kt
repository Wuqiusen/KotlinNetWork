package com.huson.network.sample

import com.huson.network.NetClient
import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import com.huson.network.result.PageData
import com.huson.network.transfer.TransferState
import com.huson.network.transfer.UploadPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

/** 不启动 App，在 JVM 上把 sample 的每个演示接口走一遍，确认界面上会显示的状态 */
class SampleDemoTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var client: NetClient
    private lateinit var api: DemoApi

    @Before
    fun setUp() {
        FakeBackend.reset()
        FakeBackend.slowTransfer = false
        Session.token = "token-1"
        AuthEvents.reLogin.value = null
        // onReLogin 默认切主线程；JVM 测试里 Looper 是空桩（isReturnDefaultValues），会直接在当前线程执行
        client = NetClient.build {
            baseUrl = "https://fake.api.local/"
            headers { mapOf("Device-MODEL" to "Pixel 8") }
            domain("pay", "https://pay.fake.api.local/")
            retry {
                maxRetries = 2
                initialDelay = 10.milliseconds
            }
            authHandler = SampleAuthHandler { client.create() }
            okHttp { addInterceptor(FakeServerInterceptor()) }
        }
        api = client.create()
    }

    @Test
    fun userInfo_isSuccess_andCarriesCommonHeader() = runBlocking {
        val state = api.userInfo().toViewState()

        assertEquals(ViewState.Success(UserInfo(1001, "张师傅", "138****0000", "Pixel 8"), "成功"), state)
    }

    @Test
    fun sign_withBodyMap_isSuccessUnit() = runBlocking {
        assertEquals(ViewState.Success(Unit, "打卡成功"), api.sign(mapOf("type" to 2)).toViewState())
    }

    @Test
    fun planList_isSuccessPage() = runBlocking {
        val state = api.planList(mapOf("current" to 1, "size" to 10)).toViewState()

        val page = (state as ViewState.Success<PageData<PlanItem>>).data
        assertEquals(listOf("M101", "M102", "M205"), page.list.map { it.lineName })
        assertEquals(false, page.hasMore(pageSize = 10))
    }

    @Test
    fun emptyPage_isEmpty() = runBlocking {
        assertEquals(ViewState.Empty("暂无历史计划"), api.planHistory(mapOf("current" to 1)).toViewState())
    }

    @Test
    fun nullData_isEmpty() = runBlocking {
        assertEquals(ViewState.Empty("暂未绑定车辆"), api.vehicleDetail().toViewState())
    }

    @Test
    fun businessFailure_isFail() = runBlocking {
        assertEquals(ViewState.Fail(500, "车辆编号不存在"), api.bindVehicle().toViewState())
    }

    @Test
    fun gateway502_isErrorWithHttpException() = runBlocking {
        val error = (api.gateway() as NetResult.Failure).error
        assertTrue(error is NetException.Http)
        assertEquals(502, (error as NetException.Http).httpCode)
    }

    @Test
    fun tokenExpired_refreshesAndRetries() = runBlocking {
        FakeBackend.expireToken(refreshAllowed = true)

        val page = (api.taskList() as NetResult.Success).data

        assertEquals("token-2", page.usedToken)
        assertEquals("token-2", Session.token)
        assertEquals(1, FakeBackend.refreshCount.get())
        assertNull(AuthEvents.reLogin.value)
    }

    @Test
    fun fiveConcurrentExpired_refreshOnlyOnce() = runBlocking {
        FakeBackend.expireToken(refreshAllowed = true)

        val results = List(5) { async(Dispatchers.IO) { api.taskList() } }.awaitAll()

        assertTrue("全部应成功：$results", results.all { it is NetResult.Success })
        assertEquals(1, FakeBackend.refreshCount.get())
    }

    @Test
    fun refreshFails_reLoginThenLoginAgain() = runBlocking {
        FakeBackend.expireToken(refreshAllowed = false)

        assertEquals(ViewState.Fail(502, "登录已过期，请重新登录"), api.taskList().toViewState())
        assertEquals("登录已过期，请重新登录", AuthEvents.reLogin.value)

        // 对话框里点“重新登录”
        Session.token = (client.create<AuthApi>().login(mapOf("phone" to "1")) as NetResult.Success).data.token
        assertTrue(api.taskList() is NetResult.Success)
    }

    @Test
    fun upload_reportsProgressAndResult() = runBlocking {
        val file = folder.newFile("demo.bin").apply { writeBytes(ByteArray(200 * 1024)) }

        val states = client.upload<String>("driver/file/upload", listOf(UploadPart.FilePart("file", file))).toList()

        val last = states.last() as TransferState.Success
        assertTrue(last.data, last.data.startsWith("已接收"))
        assertEquals(100, states.filterIsInstance<TransferState.Progress>().last().percent)
    }

    @Test
    fun download_matchesFileAndMd5() = runBlocking {
        val dest = File(folder.root, "demo.apk")

        val states = client.download("files/demo.apk", dest, md5 = FakeBackend.demoFileMd5).toList()

        assertEquals(TransferState.Success(dest.absoluteFile), states.last())
        assertArrayEquals(FakeBackend.demoFile, dest.readBytes())
    }

    @Test
    fun domain_goesToPayBackend() = runBlocking {
        val state = api.payOrders().toViewState()

        assertEquals(ViewState.Success("支付后端收到请求：https://pay.fake.api.local/order/list", "成功"), state)
    }

    @Test
    fun timeoutAnnotation_isNetworkTimeout_withoutRetry() = runBlocking {
        val start = System.nanoTime()
        val error = (api.exportReport() as NetResult.Failure).error

        assertEquals(NetException.Network.Reason.TIMEOUT, (error as NetException.Network).reason)
        val elapsedMillis = (System.nanoTime() - start) / 1_000_000
        assertTrue("@Timeout(read = 1) 且不重试，应在 1 秒多一点返回，实际 $elapsedMillis ms", elapsedMillis in 1_000..1_900)
    }

    @Test
    fun get_503_isRetriedUntilSuccess() = runBlocking {
        FakeBackend.failNext(2)

        assertEquals(ViewState.Success("第 3 次请求成功", "成功"), api.noticeList().toViewState())
        assertEquals(3, FakeBackend.attempts.get())
    }

    @Test
    fun post_503_isNotRetried() = runBlocking {
        FakeBackend.failNext(2)

        val error = (api.submitOrder(mapOf("planId" to 1)) as NetResult.Failure).error

        assertEquals(503, (error as NetException.Http).httpCode)
        assertEquals(1, FakeBackend.attempts.get())
    }

    @Test
    fun postWithRetryAnnotation_503_isRetried() = runBlocking {
        FakeBackend.failNext(2)

        assertEquals(ViewState.Success("第 3 次请求成功", "成功"), api.reportLocation(mapOf("lat" to 30.27)).toViewState())
        assertEquals(3, FakeBackend.attempts.get())
    }
}
