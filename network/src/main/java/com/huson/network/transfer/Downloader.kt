package com.huson.network.transfer

import com.huson.network.adapter.authExpiredFailure
import com.huson.network.adapter.defaultHttpMessage
import com.huson.network.converter.EnvelopeParser
import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import com.huson.network.result.toNetException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.HashingSink
import okio.appendingSink
import okio.blackholeSink
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * 断点续传下载：
 * - 先写到 `目标文件.download`，下完（并通过 MD5 校验）再改名，目标文件不会出现半截内容
 * - 续传时带 `Range: bytes=已下载-`，并用 `If-Range`（ETag 或 Last-Modified）确认服务器上的文件没变；
 *   服务器返回 206 就接着写，返回 200 说明不支持续传或文件已变，从头写
 * - 服务器既没有 ETag 也没有 Last-Modified 时不续传，避免把两个版本的文件拼在一起
 */
internal class Downloader(
    private val client: OkHttpClient,
    private val baseUrl: HttpUrl,
    private val parser: EnvelopeParser,
    private val successCode: Int,
    maxConcurrent: Int,
) {
    private val semaphore = Semaphore(maxConcurrent)
    private val activeFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun download(
        url: String,
        destFile: File,
        resume: Boolean,
        md5: String?,
        headers: Map<String, String>,
    ): Flow<TransferState<File>> = flow {
        val dest = destFile.absoluteFile
        val result = if (!activeFiles.add(dest.path)) {
            TransferState.Failure(NetException.Storage("该文件正在下载中：${dest.name}"))
        } else {
            try {
                semaphore.withPermit { run(url, dest, resume, md5, headers) { emit(it) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TransferState.Failure(e.toNetException())
            } finally {
                activeFiles.remove(dest.path)
            }
        }
        emit(result)
    }.flowOn(Dispatchers.IO)

    /** 删除未下载完的临时文件。要先取消正在进行的下载 */
    fun clearPartial(destFile: File) {
        val dest = destFile.absoluteFile
        tempFile(dest).delete()
        metaFile(dest).delete()
    }

    private suspend fun run(
        url: String,
        dest: File,
        resume: Boolean,
        md5: String?,
        headers: Map<String, String>,
        onProgress: suspend (TransferState.Progress) -> Unit,
    ): TransferState<File> {
        val target = baseUrl.resolve(url)
            ?: return TransferState.Failure(NetException.Unknown(IllegalArgumentException("无效的下载地址：$url")))
        val tmp = tempFile(dest)
        val meta = metaFile(dest)
        storage("无法创建下载目录") { dest.parentFile?.mkdirs() }
        if (!resume) clearPartial(dest)

        // 只有临时文件和记录的地址、校验信息都对得上才续传
        var offset = 0L
        var validator: String? = null
        val saved = readMeta(meta)
        if (tmp.length() > 0 && saved != null && saved.url == target.toString()) {
            offset = tmp.length()
            validator = saved.validator
        } else {
            clearPartial(dest)
        }

        // 第二轮只在续传失败、需要从头下载时才会走到
        repeat(2) {
            val request = Request.Builder().url(target)
                // 关掉 OkHttp 的自动 gzip：压缩后长度未知，Range 也会作用在压缩后的字节上
                .header("Accept-Encoding", "identity")
                .apply {
                    headers.forEach { (name, value) -> header(name, value) }
                    if (offset > 0 && validator != null) {
                        header("Range", "bytes=$offset-")
                        header("If-Range", validator!!)
                    }
                }
                .build()
            val response = client.newCall(request).await()
            val outcome = response.use { receive(it, target, offset, tmp, meta, onProgress) }
            when (outcome) {
                is Outcome.Done -> return outcome.state
                Outcome.Complete -> return finish(tmp, meta, dest, md5)
                Outcome.Restart -> {
                    clearPartial(dest)
                    offset = 0
                    validator = null
                }
            }
        }
        return TransferState.Failure(NetException.Unknown(IllegalStateException("下载重试后仍失败")))
    }

    private sealed interface Outcome {
        class Done(val state: TransferState<File>) : Outcome
        object Complete : Outcome
        object Restart : Outcome
    }

    private suspend fun receive(
        response: Response,
        url: HttpUrl,
        offset: Long,
        tmp: File,
        meta: File,
        onProgress: suspend (TransferState.Progress) -> Unit,
    ): Outcome {
        authExpiredFailure(response.request)?.let { return Outcome.Done(TransferState.Failure(it.error)) }

        if (response.code == 416) {
            // 请求的起点超出文件长度：多半是上次已下完但没来得及改名
            val total = parseContentRange(response.header("Content-Range"))?.total
            return if (offset > 0 && total == offset) Outcome.Complete else Outcome.Restart
        }
        if (!response.isSuccessful) {
            val message = response.body?.let(parser::peekMessage) ?: defaultHttpMessage(response.code)
            return Outcome.Done(TransferState.Failure(NetException.Http(response.code, message)))
        }
        // 很多后端出错时仍返回 200 + {"returnCode":500,...}，而不是文件
        val body = response.body ?: return Outcome.Done(TransferState.Failure(NetException.Parse("响应体为空")))
        if (body.contentType()?.subtype?.contains("json", ignoreCase = true) == true) {
            val head = parser.peekHead(response)
            if (head.code != null && head.code != successCode) {
                return Outcome.Done(TransferState.Failure(NetException.Api(head.code, head.message ?: "下载失败")))
            }
        }

        val start: Long
        val total: Long
        if (response.code == 206) {
            val range = parseContentRange(response.header("Content-Range"))
            if (offset == 0L || range == null || range.start != offset) return Outcome.Restart
            start = offset
            total = range.total
        } else {
            // 200：服务器从头返回了完整文件
            start = 0
            total = body.contentLength()
            val newValidator = strongValidator(response)
            storage("无法写入下载记录") {
                if (newValidator != null) meta.writeText("${url}\n$newValidator") else meta.delete()
            }
        }

        val throttle = ProgressThrottle()
        var written = start
        if (throttle.shouldEmit(written, total)) onProgress(TransferState.Progress(written, total))

        val sink = storage("无法写入文件") { (if (start > 0) tmp.appendingSink() else tmp.sink()).buffer() }
        try {
            val source = body.source()
            val buffer = Buffer()
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = source.read(buffer, SEGMENT) // 网络异常 → NetException.Network
                if (read == -1L) break
                storage("文件写入失败，请检查存储空间") { sink.write(buffer, read) }
                written += read
                if (throttle.shouldEmit(written, total)) onProgress(TransferState.Progress(written, total))
            }
        } finally {
            closeQuietly(sink)
        }

        if (total > 0 && written != total) {
            // 保留临时文件，下次续传
            return Outcome.Done(
                TransferState.Failure(NetException.Network(NetException.Network.Reason.OTHER, "下载不完整，请重试", null)),
            )
        }
        return Outcome.Complete
    }

    private fun finish(tmp: File, meta: File, dest: File, md5: String?): TransferState<File> {
        if (md5 != null) {
            val actual = storage("文件校验失败") { md5Of(tmp) }
            if (!actual.equals(md5.trim(), ignoreCase = true)) {
                tmp.delete()
                meta.delete()
                return TransferState.Failure(NetException.Storage("文件校验失败（MD5 不一致），请重新下载"))
            }
        }
        storage("无法保存文件") {
            if (dest.exists() && !dest.delete()) throw IOException("无法覆盖已有文件：${dest.path}")
            if (!tmp.renameTo(dest)) throw IOException("重命名失败：${tmp.path}")
        }
        meta.delete()
        return TransferState.Success(dest)
    }

    private fun closeQuietly(sink: BufferedSink) {
        try {
            sink.close()
        } catch (e: IOException) {
            // 写入时已经报过错，或数据已经刷到磁盘
        }
    }

    private companion object {
        const val SEGMENT = 8 * 1024L
    }
}

private fun tempFile(dest: File) = File(dest.path + ".download")

private fun metaFile(dest: File) = File(dest.path + ".download.meta")

private class Meta(val url: String, val validator: String)

private fun readMeta(meta: File): Meta? = runCatching {
    val lines = meta.readLines()
    if (lines.size >= 2) Meta(lines[0], lines[1]) else null
}.getOrNull()

/** If-Range 只接受强校验值：弱 ETag（W/ 开头）不能用，退回 Last-Modified */
private fun strongValidator(response: Response): String? =
    response.header("ETag")?.takeUnless { it.startsWith("W/") } ?: response.header("Last-Modified")

private class ContentRange(val start: Long, val total: Long)

// 解析 Content-Range：“bytes 100-999/1000”；总长未知时斜杠后是星号；416 响应里起点是星号
private fun parseContentRange(value: String?): ContentRange? {
    val match = Regex("""bytes\s+(\d+|\*)(?:-\d+)?/(\d+|\*)""").find(value ?: return null) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: -1L
    val total = match.groupValues[2].toLongOrNull() ?: -1L
    return ContentRange(start, total)
}

private fun md5Of(file: File): String =
    HashingSink.md5(blackholeSink()).use { hashing ->
        file.source().buffer().use { it.readAll(hashing) }
        hashing.hash.hex()
    }

/** 本地文件操作的 IOException 归为 Storage，和网络异常区分开 */
private inline fun <T> storage(message: String, block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw NetException.Storage(message, e)
}
