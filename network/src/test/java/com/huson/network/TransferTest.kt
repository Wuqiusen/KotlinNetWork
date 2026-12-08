package com.huson.network

import com.huson.network.config.LogLevel
import com.huson.network.result.NetException
import com.huson.network.transfer.TransferState
import com.huson.network.transfer.UploadPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** 按 Range / If-Range 返回文件内容的测试服务器 */
class FileServer(
    @Volatile var content: ByteArray,
    @Volatile var etag: String? = "\"v1\"",
    @Volatile var supportsRange: Boolean = true,
    @Volatile var throttle: Boolean = false,
) : Dispatcher() {
    val requests = CopyOnWriteArrayList<RecordedRequest>()

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        val response = MockResponse().setHeader("Content-Type", "application/octet-stream")
        etag?.let { response.setHeader("ETag", it) }
        val range = request.getHeader("Range")
        val ifRange = request.getHeader("If-Range")
        if (supportsRange && range != null && (ifRange == null || ifRange == etag)) {
            val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
            if (start >= content.size) {
                return response.setResponseCode(416).setHeader("Content-Range", "bytes */${content.size}")
            }
            response.setResponseCode(206)
                .setHeader("Content-Range", "bytes $start-${content.size - 1}/${content.size}")
                .setBody(Buffer().write(content, start, content.size - start))
        } else {
            response.setResponseCode(200).setBody(Buffer().write(content))
        }
        if (throttle) response.throttleBody(16 * 1024, 50, TimeUnit.MILLISECONDS)
        return response
    }
}

class TransferTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val logs = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(logLevel: LogLevel = LogLevel.NONE) = NetClient.build {
        baseUrl = server.url("/").toString()
        this.logLevel = logLevel
        logger = { logs += it }
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun <T> List<TransferState<T>>.progress() = filterIsInstance<TransferState.Progress>()

    private fun List<TransferState.Progress>.assertMonotonicToTotal() {
        assertTrue("应该有进度回调", isNotEmpty())
        zipWithNext().forEach { (a, b) -> assertTrue("进度倒退：$a → $b", b.bytes >= a.bytes) }
        assertEquals(last().total, last().bytes)
        assertEquals(100, last().percent)
    }

    private fun <T> TransferState<T>.failure(): NetException {
        assertTrue("期望失败，实际为 $this", this is TransferState.Failure)
        return (this as TransferState.Failure).error
    }

    // ---------------- 上传 ----------------

    @Test
    fun upload_sendsMultipart_andParsesEnvelope() = runBlocking {
        server.enqueue(json("""{"returnCode":200,"returnInfo":"上传成功","returnData":"https://cdn/a.txt"}"""))
        val file = folder.newFile("a.txt").apply { writeText("文件内容-MARKER-" + "x".repeat(100_000)) }

        val states = client().upload<String>(
            "driver/file/upload",
            files = listOf(UploadPart.FilePart("file", file), UploadPart.BytesPart("thumb", byteArrayOf(1, 2, 3), "t.png")),
            params = mapOf("type" to 1, "skip" to null),
        ).toList()

        assertEquals(TransferState.Success("https://cdn/a.txt", "上传成功"), states.last())
        states.progress().assertMonotonicToTotal()

        val request = server.takeRequest()
        assertEquals("/driver/file/upload", request.path)
        assertTrue(request.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("name=\"type\""))
        assertTrue(body.contains("name=\"file\"; filename=\"a.txt\""))
        assertTrue(body.contains("Content-Type: text/plain"))
        assertTrue(body.contains("文件内容-MARKER-"))
        assertTrue(body.contains("name=\"thumb\"; filename=\"t.png\""))
        assertFalse("值为 null 的参数应跳过", body.contains("name=\"skip\""))
    }

    @Test
    fun upload_withBodyLogging_progressNotDoubled_andFileNotLogged() = runBlocking {
        server.enqueue(json("""{"returnCode":200,"returnData":null}"""))
        val file = folder.newFile("big.txt").apply { writeText("SECRET-" + "y".repeat(300_000)) }

        val states = client(LogLevel.BODY).upload<Unit>("upload", listOf(UploadPart.FilePart("file", file))).toList()

        assertEquals(TransferState.Success(Unit, null), states.last())
        // BODY 日志会先把请求体完整写一遍，进度会从 100% 掉回 0；上传专用 Client 已把它降为 HEADERS
        states.progress().assertMonotonicToTotal()
        assertTrue("应该有请求日志", logs.any { it.startsWith("--> POST") })
        assertFalse("文件内容不应出现在日志里", logs.any { it.contains("SECRET-") })
    }

    @Test
    fun upload_missingFile_isStorageFailure_withoutRequest() = runBlocking {
        val states = client().upload<String>("upload", listOf(UploadPart.FilePart("file", File(folder.root, "none.jpg")))).toList()

        assertTrue(states.single().failure() is NetException.Storage)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun upload_businessFailure_isApi() = runBlocking {
        server.enqueue(json("""{"returnCode":500,"returnInfo":"文件类型不支持"}"""))

        val error = client().upload<String>("upload", listOf(UploadPart.BytesPart("file", ByteArray(10), "a.exe"))).toList().last().failure()

        assertEquals(500, (error as NetException.Api).code)
        assertEquals("文件类型不支持", error.message)
    }

    @Test
    fun upload_httpFailure_isHttp() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(413).setBody("<html>Request Entity Too Large</html>"))

        val error = client().upload<String>("upload", listOf(UploadPart.BytesPart("file", ByteArray(10), "a.bin"))).toList().last().failure()

        assertEquals(413, (error as NetException.Http).httpCode)
    }

    // ---------------- 下载 ----------------

    private fun content(size: Int) = Random(42).nextBytes(size)

    private fun md5(bytes: ByteArray) = bytes.toByteString().md5().hex()

    @Test
    fun download_fresh_writesFileAndReportsProgress() = runBlocking {
        val content = content(300 * 1024)
        val files = FileServer(content)
        server.dispatcher = files
        val dest = File(folder.root, "sub/app.apk")

        val states = client(LogLevel.BODY).download("files/app.apk", dest, md5 = md5(content)).toList()

        assertEquals(TransferState.Success(dest.absoluteFile), states.last())
        assertArrayEquals(content, dest.readBytes())
        states.progress().assertMonotonicToTotal()
        assertFalse(File(dest.path + ".download").exists())
        assertFalse(File(dest.path + ".download.meta").exists())
        val request = files.requests.single()
        assertEquals("identity", request.getHeader("Accept-Encoding"))
        assertNull(request.getHeader("Range"))
        assertFalse("下载内容不应被 BODY 日志读进内存", logs.any { it.contains("-byte body") })
    }

    @Test
    fun download_cancelThenResume_continuesFromBreakpoint() = runBlocking {
        val content = content(512 * 1024)
        val files = FileServer(content, throttle = true)
        server.dispatcher = files
        val dest = File(folder.root, "app.apk")
        val client = client()

        // 下到 30% 左右时取消（相当于“暂停”）
        client.download("app.apk", dest)
            .takeWhile { !(it is TransferState.Progress && it.percent >= 30) }
            .toList()
        val partial = File(dest.path + ".download").length()
        assertTrue("应保留已下载的部分：$partial", partial in 1 until content.size)
        assertFalse(dest.exists())

        files.throttle = false
        val states = client.download("app.apk", dest).toList()

        assertEquals(TransferState.Success(dest.absoluteFile), states.last())
        assertArrayEquals(content, dest.readBytes())
        val resumed = files.requests.last()
        assertEquals("bytes=$partial-", resumed.getHeader("Range"))
        assertEquals("\"v1\"", resumed.getHeader("If-Range"))
        assertEquals("续传时进度从已下载的位置开始", partial, states.progress().first().bytes)
    }

    @Test
    fun download_serverIgnoresRange_restartsFromZero() = runBlocking {
        val content = content(100 * 1024)
        server.dispatcher = FileServer(content, supportsRange = false)
        val dest = File(folder.root, "a.bin")
        givenPartial(dest, content.copyOf(40 * 1024), "\"v1\"")

        val states = client().download("a.bin", dest).toList()

        assertEquals(TransferState.Success(dest.absoluteFile), states.last())
        assertArrayEquals("服务器返回 200 时应覆盖而不是追加", content, dest.readBytes())
    }

    @Test
    fun download_fileChangedOnServer_ifRangeMismatch_downloadsNewFile() = runBlocking {
        val newContent = content(80 * 1024)
        server.dispatcher = FileServer(newContent, etag = "\"v2\"")
        val dest = File(folder.root, "a.bin")
        givenPartial(dest, ByteArray(30 * 1024) { 7 }, "\"v1\"")

        client().download("a.bin", dest).toList()

        assertArrayEquals(newContent, dest.readBytes())
    }

    @Test
    fun download_withoutValidator_doesNotResume() = runBlocking {
        val content = content(50 * 1024)
        val files = FileServer(content, etag = null)
        server.dispatcher = files
        val dest = File(folder.root, "a.bin")
        File(dest.path + ".download").writeBytes(content.copyOf(10 * 1024)) // 没有 meta 记录

        client().download("a.bin", dest).toList()

        assertNull(files.requests.single().getHeader("Range"))
        assertArrayEquals(content, dest.readBytes())
    }

    @Test
    fun download_tempAlreadyComplete_416_finishesWithoutRedownload() = runBlocking {
        val content = content(20 * 1024)
        server.dispatcher = FileServer(content)
        val dest = File(folder.root, "a.bin")
        givenPartial(dest, content, "\"v1\"")

        val states = client().download("a.bin", dest).toList()

        assertEquals(TransferState.Success(dest.absoluteFile), states.last())
        assertArrayEquals(content, dest.readBytes())
    }

    @Test
    fun download_md5Mismatch_isStorageFailure_andDiscardsFile() = runBlocking {
        server.dispatcher = FileServer(content(10 * 1024))
        val dest = File(folder.root, "a.bin")

        val error = client().download("a.bin", dest, md5 = "0".repeat(32)).toList().last().failure()

        assertTrue(error is NetException.Storage)
        assertFalse(dest.exists())
        assertFalse(File(dest.path + ".download").exists())
    }

    @Test
    fun download_404_isHttpFailure() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        val dest = File(folder.root, "a.bin")

        val error = client().download("missing.bin", dest).toList().last().failure()

        assertEquals(404, (error as NetException.Http).httpCode)
        assertFalse(dest.exists())
    }

    @Test
    fun download_jsonErrorWith200_isApiFailure() = runBlocking {
        server.enqueue(json("""{"returnCode":500,"returnInfo":"文件不存在"}"""))
        val dest = File(folder.root, "a.bin")

        val error = client().download("a.bin", dest).toList().last().failure()

        assertEquals("文件不存在", (error as NetException.Api).message)
        assertFalse(dest.exists())
    }

    @Test
    fun download_unknownLength_succeedsWithIndeterminateProgress() = runBlocking {
        val content = content(64 * 1024)
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(content), 4096))
        val dest = File(folder.root, "a.bin")

        val states = client().download("a.bin", dest).toList()

        assertEquals(TransferState.Success(dest.absoluteFile), states.last())
        assertArrayEquals(content, dest.readBytes())
        assertTrue(states.progress().all { it.total == -1L && it.percent == -1 })
    }

    @Test
    fun download_sameFileTwice_secondIsRejected() = runBlocking {
        val content = content(256 * 1024)
        val files = FileServer(content, throttle = true)
        server.dispatcher = files
        val dest = File(folder.root, "a.bin")
        val client = client()

        val first = async(Dispatchers.IO) { client.download("a.bin", dest).toList() }
        // 等第一个下载的请求到达服务器
        val deadline = System.currentTimeMillis() + 5_000
        while (files.requests.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        val second = client.download("a.bin", dest).toList()

        assertTrue(second.single().failure() is NetException.Storage)
        assertEquals(TransferState.Success(dest.absoluteFile), first.await().last())
        assertArrayEquals(content, dest.readBytes())
    }

    /** 模拟上次下载到一半：临时文件 + 记录了地址和 ETag 的 meta */
    private fun givenPartial(dest: File, bytes: ByteArray, etag: String) {
        File(dest.path + ".download").writeBytes(bytes)
        File(dest.path + ".download.meta").writeText("${server.url("/" + dest.name)}\n$etag")
    }
}
