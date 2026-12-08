package com.huson.network.interceptor

import com.huson.network.annotation.Domain
import com.huson.network.annotation.Retry
import com.huson.network.annotation.Timeout
import com.huson.network.config.RetryConfig
import com.huson.network.result.InterceptorException
import com.huson.network.result.StorageIOException
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import retrofit2.Invocation
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownServiceException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** 先看方法上的注解，再看接口上的。不是 Retrofit 发起的请求返回 null */
internal inline fun <reified A : Annotation> Request.findAnnotation(): A? {
    val method = tag(Invocation::class.java)?.method() ?: return null
    return method.getAnnotation(A::class.java) ?: method.declaringClass.getAnnotation(A::class.java)
}

/**
 * 把 @Domain 接口的地址从主 baseUrl 换到对应的域名上，保留相对路径和查询参数：
 * 主地址 http://a.com/api/ + "order/list" → 域名 https://pay.com/v2/ + "order/list"
 */
internal class DomainInterceptor(
    private val baseUrl: HttpUrl,
    private val domains: Map<String, HttpUrl>,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val domain = request.findAnnotation<Domain>() ?: return chain.proceed(request)
        val target = domains[domain.name] ?: throw InterceptorException(
            "未配置的 Domain",
            IllegalArgumentException("未配置的 Domain：${domain.name}，请在 NetClient 配置里调用 domain(\"${domain.name}\", baseUrl)"),
        )
        return chain.proceed(request.newBuilder().url(rewrite(request.url, target)).build())
    }

    private fun rewrite(url: HttpUrl, target: HttpUrl): HttpUrl {
        // 接口用 @Url 写了别的完整地址时不改
        if (url.scheme != baseUrl.scheme || url.host != baseUrl.host || url.port != baseUrl.port) return url
        val path = url.encodedPath
        val relative = if (path.startsWith(baseUrl.encodedPath)) path.removePrefix(baseUrl.encodedPath) else path.removePrefix("/")
        return url.newBuilder()
            .scheme(target.scheme)
            .host(target.host)
            .port(target.port)
            .encodedPath(target.encodedPath + relative)
            .build()
    }
}

/** 按 @Timeout 覆盖本次请求的超时 */
internal class TimeoutInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val timeout = chain.request().findAnnotation<Timeout>() ?: return chain.proceed(chain.request())
        var next = chain
        if (timeout.connect >= 0) next = next.withConnectTimeout(timeout.connect, timeout.unit)
        if (timeout.read >= 0) next = next.withReadTimeout(timeout.read, timeout.unit)
        if (timeout.write >= 0) next = next.withWriteTimeout(timeout.write, timeout.unit)
        return next.proceed(next.request())
    }
}

/**
 * 网络异常或网关临时故障（默认 502/503/504）时重试，等待时间从 initialDelay 开始每次翻倍，最多 10 秒。
 * 等待期间请求被取消（比如页面关闭）会立即停止。
 */
internal class RetryInterceptor(
    private val config: RetryConfig,
    private val log: ((String) -> Unit)?,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val maxRetries = maxRetriesFor(request)
        if (maxRetries <= 0) return chain.proceed(request)

        var attempt = 0
        while (true) {
            val response = try {
                chain.proceed(request)
            } catch (e: IOException) {
                if (attempt >= maxRetries || chain.call().isCanceled() || !isRetryable(e)) throw e
                attempt++
                log?.invoke("重试 $attempt/$maxRetries：${request.method} ${request.url}（${e.javaClass.simpleName}: ${e.message}）")
                backoff(chain, attempt)
                continue
            }
            if (response.code !in config.httpCodes || attempt >= maxRetries || chain.call().isCanceled()) return response
            response.close()
            attempt++
            log?.invoke("重试 $attempt/$maxRetries：${request.method} ${request.url}（HTTP ${response.code}）")
            backoff(chain, attempt)
        }
    }

    private fun maxRetriesFor(request: Request): Int {
        // 只能发送一次的请求体没法重发
        if (request.body?.let { it.isOneShot() || it.isDuplex() } == true) return 0
        request.findAnnotation<Retry>()?.let { return it.times }
        return if (request.method in IDEMPOTENT_METHODS) config.maxRetries else 0
    }

    /** 配置错误、证书问题这类重试也不会好的异常不重试 */
    private fun isRetryable(e: IOException): Boolean = when (e) {
        is InterceptorException, is StorageIOException -> false
        is UnknownServiceException -> false // 比如没在网络安全配置里允许明文 HTTP
        is ProtocolException -> false
        is SSLPeerUnverifiedException -> false
        is SSLHandshakeException -> e.cause !is CertificateException
        is SocketTimeoutException -> true
        is InterruptedIOException -> false // callTimeout 用完了或线程被中断
        else -> true
    }

    private fun backoff(chain: Interceptor.Chain, attempt: Int) {
        var remaining = (config.initialDelayMillis shl (attempt - 1).coerceAtMost(20)).coerceAtMost(MAX_DELAY_MILLIS)
        while (remaining > 0) {
            if (chain.call().isCanceled()) throw IOException("Canceled")
            val step = minOf(remaining, 50L)
            try {
                Thread.sleep(step)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("重试等待被中断")
            }
            remaining -= step
        }
        if (chain.call().isCanceled()) throw IOException("Canceled")
    }

    private companion object {
        val IDEMPOTENT_METHODS = setOf("GET", "HEAD", "OPTIONS", "PUT", "DELETE")
        const val MAX_DELAY_MILLIS = 10_000L
    }
}
