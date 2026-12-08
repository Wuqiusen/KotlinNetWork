package com.huson.network.transfer

import android.content.Context
import com.huson.network.adapter.authExpiredFailure
import com.huson.network.adapter.envelopeToResult
import com.huson.network.adapter.httpFailure
import com.huson.network.converter.EnvelopeParser
import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import com.huson.network.result.toNetException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import okhttp3.HttpUrl
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import java.lang.reflect.Type

internal class Uploader(
    private val client: OkHttpClient,
    private val baseUrl: HttpUrl,
    private val parser: EnvelopeParser,
    private val context: Context?,
) {

    fun <T> upload(
        url: String,
        files: List<UploadPart>,
        params: Map<String, Any?>,
        headers: Map<String, String>,
        dataType: Type,
    ): Flow<TransferState<T>> = channelFlow {
        val result = try {
            val request = buildRequest(url, files, params, headers, progressSink())
            val response = client.newCall(request).await()
            @Suppress("UNCHECKED_CAST")
            response.use { toResult(it, dataType) as NetResult<T> }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NetResult.Failure(e.toNetException())
        }
        send(result.toTransferState())
    }.flowOn(Dispatchers.IO)

    /** 进度回调在 OkHttp 线程上，用 trySend：界面跟不上时丢掉中间进度，最终结果用 send 不会丢 */
    private fun <T> ProducerScope<TransferState<T>>.progressSink(): (Long, Long) -> Unit {
        val throttle = ProgressThrottle()
        return { bytes, total ->
            if (throttle.shouldEmit(bytes, total)) trySend(TransferState.Progress(bytes, total))
        }
    }

    private fun buildRequest(
        url: String,
        files: List<UploadPart>,
        params: Map<String, Any?>,
        headers: Map<String, String>,
        onProgress: (Long, Long) -> Unit,
    ): Request {
        val target = baseUrl.resolve(url) ?: throw NetException.Unknown(IllegalArgumentException("无效的上传地址：$url"))
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
        for ((key, value) in params) {
            if (value != null) multipart.addFormDataPart(key, value.toString())
        }
        for (part in files) {
            val resolved = part.resolve(context)
            multipart.addFormDataPart(part.name, resolved.fileName, resolved.body)
        }
        val builder = Request.Builder().url(target).post(ProgressRequestBody(multipart.build(), onProgress))
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    private fun toResult(response: Response, dataType: Type): NetResult<Any?> {
        authExpiredFailure(response.request)?.let { return it }
        if (!response.isSuccessful) return httpFailure(response.code, response.body, parser)
        val envelope = response.body?.let { parser.parse(it.charStream(), dataType) }
        return envelopeToResult(envelope, dataType)
    }
}

/**
 * 统计写出的字节数。字节进入网络缓冲区时才计数，所以进度反映的是真实发送情况。
 * 请求被重发（比如 token 刷新后重试）时会重新从 0 开始计数。
 */
internal class ProgressRequestBody(
    private val delegate: RequestBody,
    private val onProgress: (bytes: Long, total: Long) -> Unit,
) : RequestBody() {

    override fun contentType() = delegate.contentType()

    override fun contentLength() = delegate.contentLength()

    override fun writeTo(sink: BufferedSink) {
        val total = contentLength()
        var written = 0L
        val counting = object : ForwardingSink(sink) {
            override fun write(source: Buffer, byteCount: Long) {
                super.write(source, byteCount)
                written += byteCount
                onProgress(written, total)
            }
        }.buffer()
        delegate.writeTo(counting)
        counting.flush()
    }
}
