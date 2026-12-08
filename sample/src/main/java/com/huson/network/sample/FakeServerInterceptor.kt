package com.huson.network.sample

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ByteString.Companion.toByteString
import okio.Sink
import okio.Source
import okio.Timeout
import okio.buffer
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** 模拟后端的登录态：只认 [validToken]，其他 token 访问受保护接口都返回 returnCode 502 */
object FakeBackend {
    @Volatile
    var validToken: String? = "token-1"

    @Volatile
    var refreshAllowed = true

    /** 刷新接口被调用的次数 */
    val refreshCount = AtomicInteger()

    private val version = AtomicInteger(1)

    /** 下载演示用的 2MB 文件 */
    val demoFile: ByteArray by lazy { Random(7).nextBytes(2 * 1024 * 1024) }
    val demoFileMd5: String by lazy { demoFile.toByteString().md5().hex() }
    const val DEMO_ETAG = "\"demo-v1\""

    /** 上传、下载是否放慢速度，方便看进度和暂停。单元测试里关掉 */
    @Volatile
    var slowTransfer = true

    /** 让客户端手上的 token 失效；[refreshAllowed] 为 false 时刷新接口也会失败，只能重新登录 */
    fun expireToken(refreshAllowed: Boolean) {
        validToken = null
        this.refreshAllowed = refreshAllowed
        refreshCount.set(0)
    }

    fun issueToken(): String = "token-${version.incrementAndGet()}".also { validToken = it }

    /** 重试演示：接下来 [times] 次请求返回 503，[attempts] 记录一共收到了几次请求 */
    private val failuresLeft = AtomicInteger()
    val attempts = AtomicInteger()

    fun failNext(times: Int) {
        failuresLeft.set(times)
        attempts.set(0)
    }

    internal fun nextAttemptFails(): Boolean {
        attempts.incrementAndGet()
        return failuresLeft.getAndDecrement() > 0
    }

    fun reset() {
        validToken = "token-1"
        version.set(1)
        refreshAllowed = true
        refreshCount.set(0)
        failNext(0)
    }
}

/** 模拟后端，按 returnCode / returnInfo / returnData 格式返回。只给 sample 用 */
class FakeServerInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        when (request.url.encodedPath) {
            "/files/demo.apk" -> return download(request)
            "/driver/file/upload" -> return upload(request)
            "/driver/report/export" -> slowEndpoint(chain)
        }
        Thread.sleep(400) // 模拟网络耗时，方便看到“请求中”

        val (httpCode, body) = when {
            // domain("pay", "https://pay.fake.api.local/") 配置的另一个后端
            request.url.host == PAY_HOST -> 200 to
                """{"returnCode":200,"returnInfo":"成功","returnData":"支付后端收到请求：${request.url}"}"""

            request.url.encodedPath in FLAKY_PATHS && FakeBackend.nextAttemptFails() ->
                503 to "<html><body>503 Service Unavailable</body></html>"

            request.url.encodedPath in FLAKY_PATHS -> 200 to
                """{"returnCode":200,"returnInfo":"成功","returnData":"第 ${FakeBackend.attempts.get()} 次请求成功"}"""

            else -> route(request)
        }

        val contentType = if (body.startsWith("<")) "text/html" else "application/json; charset=utf-8"
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(httpCode)
            .message(if (httpCode == 200) "OK" else "Error")
            .body(body.toResponseBody(contentType.toMediaType()))
            .build()
    }

    /**
     * 2 秒才返回的接口。假服务器没有真实的 socket，这里按本次请求的读取超时（@Timeout 会改它）模拟超时：
     * 超时时间比 2 秒短，就等到超时再抛 SocketTimeoutException，和真实网络的表现一样
     */
    private fun slowEndpoint(chain: Interceptor.Chain) {
        val readTimeout = chain.readTimeoutMillis().toLong()
        if (readTimeout in 1 until SLOW_ENDPOINT_MILLIS) {
            Thread.sleep(readTimeout)
            throw SocketTimeoutException("timeout")
        }
        Thread.sleep(SLOW_ENDPOINT_MILLIS - 400)
    }

    private fun route(request: Request): Pair<Int, String> {
        return when (request.url.encodedPath) {
            "/driver/user/info" -> 200 to """
                {"returnCode":200,"returnInfo":"成功","returnData":{
                  "id":1001,"name":"张师傅","phone":"138****0000",
                  "deviceModel":"${request.header("Device-MODEL")}"}}
            """.trimIndent()

            "/driver/sign" -> 200 to """{"returnCode":200,"returnInfo":"打卡成功","returnData":null}"""

            "/driver/plan/list" -> 200 to """
                {"returnCode":200,"returnInfo":"成功","returnData":{"current":1,"total":3,"list":[
                  {"id":1,"lineName":"M101","startTime":"07:30"},
                  {"id":2,"lineName":"M102","startTime":"08:00"},
                  {"id":3,"lineName":"M205","startTime":"08:45"}]}}
            """.trimIndent()

            "/driver/plan/history" -> 200 to
                """{"returnCode":200,"returnInfo":"暂无历史计划","returnData":{"current":1,"total":0,"list":[]}}"""

            "/driver/vehicle/detail" -> 200 to """{"returnCode":200,"returnInfo":"暂未绑定车辆","returnData":null}"""

            "/driver/vehicle/bind" -> 200 to """{"returnCode":500,"returnInfo":"车辆编号不存在","returnData":null}"""

            "/driver/gateway" -> 502 to "<html><body>502 Bad Gateway</body></html>"

            "/driver/task/list" -> {
                val token = request.header("token")
                if (token != null && token == FakeBackend.validToken) {
                    200 to """{"returnCode":200,"returnInfo":"成功","returnData":{"usedToken":"$token","tasks":["M101 早班","M205 晚班"]}}"""
                } else {
                    200 to """{"returnCode":502,"returnInfo":"登录已过期，请重新登录","returnData":null}"""
                }
            }

            "/driver/token/refresh" -> {
                FakeBackend.refreshCount.incrementAndGet()
                Thread.sleep(300) // 刷新慢一点，方便并发演示里其他请求在刷新期间到达
                if (FakeBackend.refreshAllowed) {
                    200 to """{"returnCode":200,"returnInfo":"成功","returnData":{"token":"${FakeBackend.issueToken()}"}}"""
                } else {
                    200 to """{"returnCode":500,"returnInfo":"刷新令牌已失效","returnData":null}"""
                }
            }

            "/driver/sms/login" -> 200 to
                """{"returnCode":200,"returnInfo":"登录成功","returnData":{"id":1001,"token":"${FakeBackend.issueToken()}"}}"""

            "/driver/report/export" -> 200 to """{"returnCode":200,"returnInfo":"成功","returnData":"报表已生成"}"""

            else -> 404 to """{"returnCode":404,"returnInfo":"接口不存在"}"""
        }
    }

    /** 把请求体慢慢“收”下来，客户端的上传进度才会一点点涨 */
    private fun upload(request: Request): Response {
        val sink = SlowSink()
        request.body?.let { body ->
            val buffered = sink.buffer()
            body.writeTo(buffered)
            buffered.flush()
        }
        val json = """{"returnCode":200,"returnInfo":"上传成功","returnData":"已接收 ${sink.received / 1024} KB"}"""
        return respond(request, 200, json.toResponseBody(JSON))
    }

    /** 支持 Range / If-Range 的文件下载，内容慢慢吐出来，方便演示暂停和续传 */
    private fun download(request: Request): Response {
        val data = FakeBackend.demoFile
        val range = request.header("Range")
        val ifRange = request.header("If-Range")
        val start = if (range != null && (ifRange == null || ifRange == FakeBackend.DEMO_ETAG)) {
            range.removePrefix("bytes=").removeSuffix("-").toIntOrNull() ?: 0
        } else {
            0
        }
        val length = (data.size - start).toLong()
        val body = SlowSource(data, start).buffer().asResponseBody(BINARY, length)
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .header("ETag", FakeBackend.DEMO_ETAG)
            .body(body)
        return if (start > 0) {
            builder.code(206).message("Partial Content")
                .header("Content-Range", "bytes $start-${data.size - 1}/${data.size}")
                .build()
        } else {
            builder.code(200).message("OK").build()
        }
    }

    private fun respond(request: Request, code: Int, body: okhttp3.ResponseBody) = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("OK")
        .body(body)
        .build()

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        val BINARY = "application/octet-stream".toMediaType()
        const val PAY_HOST = "pay.fake.api.local"
        const val SLOW_ENDPOINT_MILLIS = 2_000L
        val FLAKY_PATHS = setOf("/driver/notice/list", "/driver/order/submit", "/driver/location/report")
    }
}

private class SlowSink : Sink {
    var received = 0L

    override fun write(source: Buffer, byteCount: Long) {
        if (FakeBackend.slowTransfer) Thread.sleep(15)
        source.skip(byteCount)
        received += byteCount
    }

    override fun flush() {}
    override fun timeout() = Timeout.NONE
    override fun close() {}
}

private class SlowSource(private val data: ByteArray, private var position: Int) : Source {
    override fun read(sink: Buffer, byteCount: Long): Long {
        if (position >= data.size) return -1
        if (FakeBackend.slowTransfer) Thread.sleep(40)
        val count = minOf(32 * 1024L, byteCount, (data.size - position).toLong()).toInt()
        sink.write(data, position, count)
        position += count
        return count.toLong()
    }

    override fun timeout() = Timeout.NONE
    override fun close() {}
}
