package com.huson.network.config

import android.util.Log
import com.google.gson.Gson
import com.huson.network.auth.AuthHandler
import com.huson.network.auth.MainThreadExecutor
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import retrofit2.Converter
import java.util.concurrent.Executor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@DslMarker
annotation class NetDsl

enum class LogLevel { NONE, BASIC, HEADERS, BODY }

/** 后端统一响应外层的字段名和成功码 */
class EnvelopeConfig internal constructor(
    val codeKey: String,
    val msgKey: String,
    val dataKey: String,
    val successCode: Int,
)

class RetryConfig internal constructor(
    val maxRetries: Int,
    val initialDelayMillis: Long,
    val httpCodes: Set<Int>,
)

/** 由 [NetConfigBuilder] 生成，创建后不可修改 */
class NetConfig internal constructor(
    val baseUrl: String,
    val connectTimeout: Duration,
    val readTimeout: Duration,
    val writeTimeout: Duration,
    val headers: () -> Map<String, String>,
    val logLevel: LogLevel,
    val logger: (String) -> Unit,
    val envelope: EnvelopeConfig,
    val gson: Gson,
    val interceptors: List<Interceptor>,
    val networkInterceptors: List<Interceptor>,
    val converterFactories: List<Converter.Factory>,
    val okHttpCustomizer: (OkHttpClient.Builder.() -> Unit)?,
    val authHandler: AuthHandler?,
    val reLoginDebounce: Duration,
    val maxConcurrentDownloads: Int,
    /** @Domain 用的额外地址，name → baseUrl */
    val domains: Map<String, String>,
    val retry: RetryConfig,
    internal val callbackExecutor: Executor,
)

@NetDsl
class NetConfigBuilder internal constructor() {

    /** 必填，必须以 / 结尾，比如 "http://124.71.65.100:24003/" */
    var baseUrl: String = ""

    var logLevel: LogLevel = LogLevel.NONE

    /** 日志输出位置，默认 Logcat，tag 为 NetClient */
    var logger: (String) -> Unit = { Log.d("NetClient", it) }

    /** 解析 returnData 和普通响应用的 Gson，需要注册 TypeAdapter 时替换它 */
    var gson: Gson = Gson()

    /** 认证处理：带 token、判断失效、刷新、重新登录。不设置则不做任何认证处理 */
    var authHandler: AuthHandler? = null

    /** 这段时间内多个请求相继失效，onReLogin 只调用一次 */
    var reLoginDebounce: Duration = 3.seconds

    /** 同时进行的下载数，超出的排队等待 */
    var maxConcurrentDownloads: Int = 3

    /** onReLogin 在哪个线程执行，默认主线程。单元测试里换成直接执行 */
    internal var callbackExecutor: Executor = MainThreadExecutor

    private val timeout = TimeoutBuilder()
    private val envelope = EnvelopeBuilder()
    private val retry = RetryBuilder()
    private val domains = linkedMapOf<String, String>()
    private var headers: () -> Map<String, String> = { emptyMap() }
    private val interceptors = mutableListOf<Interceptor>()
    private val networkInterceptors = mutableListOf<Interceptor>()
    private val converterFactories = mutableListOf<Converter.Factory>()
    private var okHttpCustomizer: (OkHttpClient.Builder.() -> Unit)? = null

    fun timeout(block: TimeoutBuilder.() -> Unit) {
        timeout.block()
    }

    /**
     * 公共请求头，每次请求都会重新调用一次（在 OkHttp 线程上），所以 time、token 这类会变的值可以直接写在里面。
     * 接口上用 @Header 单独指定的同名请求头优先，不会被覆盖。
     */
    fun headers(provider: () -> Map<String, String>) {
        headers = provider
    }

    /** 响应外层的字段名和成功码，默认 returnCode / returnInfo / returnData，成功码 200 */
    fun envelope(block: EnvelopeBuilder.() -> Unit) {
        envelope.block()
    }

    /**
     * 额外的后端地址，接口或方法上用 @Domain(name) 切换过去。必须以 / 结尾。
     * ```
     * domain("pay", "https://pay.xxx.com/")
     * ```
     */
    fun domain(name: String, baseUrl: String) {
        domains[name] = baseUrl
    }

    /** 失败重试，默认关闭，见 [RetryBuilder] */
    fun retry(block: RetryBuilder.() -> Unit) {
        retry.block()
    }

    /** 加在公共请求头之后、日志之前 */
    fun addInterceptor(interceptor: Interceptor) {
        interceptors += interceptor
    }

    fun addNetworkInterceptor(interceptor: Interceptor) {
        networkInterceptors += interceptor
    }

    /** 给非 NetResult 返回类型用的额外 Converter，排在内置 Gson 之前 */
    fun addConverterFactory(factory: Converter.Factory) {
        converterFactories += factory
    }

    /** 兜底：直接定制 OkHttpClient，比如 proxy(Proxy.NO_PROXY)、证书校验。在框架配置完之后执行 */
    fun okHttp(block: OkHttpClient.Builder.() -> Unit) {
        okHttpCustomizer = block
    }

    internal fun build(): NetConfig {
        require(baseUrl.isNotBlank()) { "baseUrl 不能为空" }
        require(baseUrl.endsWith("/")) { "baseUrl 必须以 / 结尾：$baseUrl" }
        require(maxConcurrentDownloads > 0) { "maxConcurrentDownloads 必须大于 0" }
        require(retry.maxRetries >= 0) { "retry.maxRetries 不能小于 0" }
        for ((name, url) in domains) {
            require(url.toHttpUrlOrNull() != null) { "domain(\"$name\") 的地址无效：$url" }
            require(url.endsWith("/")) { "domain(\"$name\") 的地址必须以 / 结尾：$url" }
        }
        return NetConfig(
            baseUrl = baseUrl,
            connectTimeout = timeout.connect,
            readTimeout = timeout.read,
            writeTimeout = timeout.write,
            headers = headers,
            logLevel = logLevel,
            logger = logger,
            envelope = EnvelopeConfig(envelope.codeKey, envelope.msgKey, envelope.dataKey, envelope.successCode),
            gson = gson,
            interceptors = interceptors.toList(),
            networkInterceptors = networkInterceptors.toList(),
            converterFactories = converterFactories.toList(),
            okHttpCustomizer = okHttpCustomizer,
            authHandler = authHandler,
            reLoginDebounce = reLoginDebounce,
            maxConcurrentDownloads = maxConcurrentDownloads,
            domains = domains.toMap(),
            retry = RetryConfig(retry.maxRetries, retry.initialDelay.inWholeMilliseconds, retry.httpCodes.toSet()),
            callbackExecutor = callbackExecutor,
        )
    }
}

@NetDsl
class TimeoutBuilder internal constructor() {
    var connect: Duration = 15.seconds
    var read: Duration = 30.seconds
    var write: Duration = 30.seconds
}

@NetDsl
class EnvelopeBuilder internal constructor() {
    var codeKey: String = "returnCode"
    var msgKey: String = "returnInfo"
    var dataKey: String = "returnData"
    var successCode: Int = 200
}

@NetDsl
class RetryBuilder internal constructor() {
    /**
     * GET、HEAD、OPTIONS、PUT、DELETE 请求遇到网络异常或 [httpCodes] 时自动重试的次数，默认 0（不重试）。
     * POST 不受这里影响，需要在接口上加 @Retry。
     */
    var maxRetries: Int = 0

    /** 第一次重试前等待的时间，之后每次翻倍，最多 10 秒 */
    var initialDelay: Duration = 1.seconds

    /** 遇到这些 HTTP 状态码也重试（网关临时故障）。响应体里的 returnCode 不受影响 */
    var httpCodes: Set<Int> = setOf(502, 503, 504)
}
