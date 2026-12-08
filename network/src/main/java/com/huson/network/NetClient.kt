package com.huson.network

import android.content.Context
import com.huson.network.adapter.NetResultCallAdapterFactory
import com.huson.network.auth.AuthInterceptor
import com.huson.network.config.LogLevel
import com.huson.network.config.NetConfig
import com.huson.network.config.NetConfigBuilder
import com.huson.network.converter.EnvelopeConverterFactory
import com.huson.network.converter.EnvelopeParser
import com.google.gson.reflect.TypeToken
import com.huson.network.interceptor.DomainInterceptor
import com.huson.network.interceptor.HeadersInterceptor
import com.huson.network.interceptor.RetryInterceptor
import com.huson.network.interceptor.TimeoutInterceptor
import com.huson.network.transfer.Downloader
import com.huson.network.transfer.TransferState
import com.huson.network.transfer.UploadPart
import com.huson.network.transfer.Uploader
import kotlinx.coroutines.flow.Flow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.lang.reflect.Type
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 框架入口。
 *
 * ```
 * // Application.onCreate
 * NetClient.init(this) {
 *     baseUrl = BuildConfig.SERVICE_URL
 *     headers { mapOf("Device-MODEL" to Build.MODEL) }
 * }
 *
 * // 任意位置
 * val api = NetClient.create<DriverApi>()
 * ```
 * 需要连第二个后端或在单元测试里使用时，用 [NetClient.build] 创建独立实例。
 */
class NetClient private constructor(
    val config: NetConfig,
    /** init() 传入的 ApplicationContext，build() 创建的实例为 null。上传 Uri 等功能会用到 */
    val context: Context?,
) {

    private val parser = EnvelopeParser(config.gson, config.envelope)

    val okHttpClient: OkHttpClient = createOkHttpClient(config, parser)

    val retrofit: Retrofit = Retrofit.Builder()
        .baseUrl(config.baseUrl)
        .client(okHttpClient)
        .addCallAdapterFactory(NetResultCallAdapterFactory(parser))
        // 顺序很重要：Gson 会接管所有类型，必须放最后
        .addConverterFactory(EnvelopeConverterFactory(parser))
        .apply { config.converterFactories.forEach { addConverterFactory(it) } }
        .addConverterFactory(GsonConverterFactory.create(config.gson))
        .build()

    private val services = ConcurrentHashMap<Class<*>, Any>()

    @Suppress("UNCHECKED_CAST")
    fun <T> create(service: Class<T>): T = services.getOrPut(service) { retrofit.create(service) } as T

    inline fun <reified T> create(): T = create(T::class.java)

    /** 上传下载专用：和 okHttpClient 共用连接池和拦截器，但 BODY 级日志降为 HEADERS，否则文件内容会被整个读进内存 */
    private val transferClient: OkHttpClient by lazy { createTransferClient(okHttpClient, config) }

    private val uploader by lazy { Uploader(transferClient, config.baseUrl.toHttpUrl(), parser, context) }

    private val downloader by lazy {
        Downloader(transferClient, config.baseUrl.toHttpUrl(), parser, config.envelope.successCode, config.maxConcurrentDownloads)
    }

    /**
     * 以 multipart/form-data 上传文件，响应按 `{returnCode, returnInfo, returnData}` 解析成 [T]。
     * ```
     * NetClient.upload<String>("driver/file/upload", listOf(UploadPart.FilePart("file", photo)), mapOf("type" to 1))
     *     .collect { state -> ... }
     * ```
     * @param url 相对 baseUrl 的路径，或完整地址
     * @param params 普通表单字段，值为 null 的跳过
     */
    inline fun <reified T> upload(
        url: String,
        files: List<UploadPart>,
        params: Map<String, Any?> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
    ): Flow<TransferState<T>> = upload(url, files, params, headers, object : TypeToken<T>() {}.type)

    fun <T> upload(
        url: String,
        files: List<UploadPart>,
        params: Map<String, Any?>,
        headers: Map<String, String>,
        dataType: Type,
    ): Flow<TransferState<T>> = uploader.upload(url, files, params, headers, dataType)

    /**
     * 下载到 [destFile]，支持断点续传：取消收集协程即暂停，再次调用同样的参数会接着下载。
     *
     * @param url 相对 baseUrl 的路径，或完整地址
     * @param resume false 时丢弃之前未下完的部分，从头下载
     * @param md5 下载完成后校验，不一致会删除文件并返回 NetException.Storage
     */
    fun download(
        url: String,
        destFile: File,
        resume: Boolean = true,
        md5: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Flow<TransferState<File>> = downloader.download(url, destFile, resume, md5, headers)

    /** 删除 [destFile] 未下载完的临时文件（“取消下载”）。要先取消正在进行的下载 */
    fun clearPartialDownload(destFile: File) = downloader.clearPartial(destFile)

    companion object {

        @Volatile
        private var instance: NetClient? = null

        /** 在 Application.onCreate 里调用一次，生成全局默认实例 */
        @JvmStatic
        fun init(context: Context, block: NetConfigBuilder.() -> Unit): NetClient =
            NetClient(NetConfigBuilder().apply(block).build(), context.applicationContext).also { instance = it }

        /** 创建独立实例，不影响全局默认实例 */
        @JvmStatic
        fun build(block: NetConfigBuilder.() -> Unit): NetClient =
            NetClient(NetConfigBuilder().apply(block).build(), null)

        @JvmStatic
        val default: NetClient
            get() = instance ?: error("NetClient 未初始化，请先在 Application.onCreate 里调用 NetClient.init()")

        inline fun <reified T> create(): T = default.create(T::class.java)

        inline fun <reified T> upload(
            url: String,
            files: List<UploadPart>,
            params: Map<String, Any?> = emptyMap(),
            headers: Map<String, String> = emptyMap(),
        ): Flow<TransferState<T>> = default.upload(url, files, params, headers, object : TypeToken<T>() {}.type)

        fun download(
            url: String,
            destFile: File,
            resume: Boolean = true,
            md5: String? = null,
            headers: Map<String, String> = emptyMap(),
        ): Flow<TransferState<File>> = default.download(url, destFile, resume, md5, headers)
    }
}

private fun createOkHttpClient(config: NetConfig, parser: EnvelopeParser): OkHttpClient {
    val builder = OkHttpClient.Builder()
        .connectTimeout(config.connectTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .readTimeout(config.readTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .writeTimeout(config.writeTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        // 顺序：换域名 → 超时 → 公共头 → 认证 → 重试 → 自定义拦截器 → 日志
        .addInterceptor(DomainInterceptor(config.baseUrl.toHttpUrl(), config.domains.mapValues { it.value.toHttpUrl() }))
        .addInterceptor(TimeoutInterceptor())
        .addInterceptor(HeadersInterceptor(config.headers))

    config.authHandler?.let {
        builder.addInterceptor(
            AuthInterceptor(it, parser, config.callbackExecutor, config.reLoginDebounce.inWholeMilliseconds),
        )
    }
    builder.addInterceptor(RetryInterceptor(config.retry, config.logger.takeIf { config.logLevel != LogLevel.NONE }))

    config.interceptors.forEach { builder.addInterceptor(it) }
    config.networkInterceptors.forEach { builder.addNetworkInterceptor(it) }

    // 日志放在应用拦截器的最后，打印的是真正发出去的请求头
    if (config.logLevel != LogLevel.NONE) {
        val logging = HttpLoggingInterceptor { message -> config.logger(message) }
        logging.level = when (config.logLevel) {
            LogLevel.BASIC -> HttpLoggingInterceptor.Level.BASIC
            LogLevel.HEADERS -> HttpLoggingInterceptor.Level.HEADERS
            else -> HttpLoggingInterceptor.Level.BODY
        }
        builder.addInterceptor(logging)
    }

    config.okHttpCustomizer?.invoke(builder)
    return builder.build()
}

private fun createTransferClient(base: OkHttpClient, config: NetConfig): OkHttpClient {
    val builder = base.newBuilder()
    capBodyLogging(builder.interceptors(), config)
    capBodyLogging(builder.networkInterceptors(), config)
    return builder.build()
}

/** 原地替换，保持拦截器顺序不变 */
private fun capBodyLogging(interceptors: MutableList<Interceptor>, config: NetConfig) {
    for (i in interceptors.indices) {
        val interceptor = interceptors[i]
        if (interceptor is HttpLoggingInterceptor && interceptor.level == HttpLoggingInterceptor.Level.BODY) {
            interceptors[i] = HttpLoggingInterceptor { message -> config.logger(message) }
                .apply { level = HttpLoggingInterceptor.Level.HEADERS }
        }
    }
}
