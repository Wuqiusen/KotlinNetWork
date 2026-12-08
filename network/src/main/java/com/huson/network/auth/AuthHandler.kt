package com.huson.network.auth

import com.huson.network.converter.EnvelopeHead
import com.huson.network.converter.EnvelopeParser
import okhttp3.Request
import okhttp3.Response

/**
 * 认证处理，由 App 实现：怎么带 token、什么算失效、能不能刷新、怎么重新登录，都由这里决定。
 *
 * 失效后的流程：
 * 1. 调 [refreshToken]。多个请求同时失效时只有一个请求去刷新，其他请求等它的结果
 * 2. 刷新成功：用新 token 重发原请求，最多重发 1 次
 * 3. 刷新失败（或不支持刷新）：调 [onReLogin]，请求返回 NetException.AuthExpired
 *
 * ```
 * class DriverAuthHandler : AuthHandler {
 *     override fun currentToken() = Session.token
 *     override fun applyAuth(builder: Request.Builder) {
 *         Session.token?.let { builder.header("token", it) }
 *         Session.userId?.let { builder.header("userId", "$it") }
 *     }
 *     override fun isExpired(context: ExpiredContext) = context.bizCode == 502
 *     override fun onReLogin(message: String) = EventBus.post(AppEvent.ReLogin(message))
 * }
 * ```
 */
interface AuthHandler {

    /** 当前 token，未登录返回 null。框架靠它判断是否已有别的请求刷新过 token */
    fun currentToken(): String?

    /** 给请求加认证信息（token、userId 等请求头）。每次发请求都会调用，重试时也会 */
    fun applyAuth(builder: Request.Builder)

    /** 这次响应是否表示认证失效，可以看 HTTP 状态码、returnCode，也可以按接口区分 */
    fun isExpired(context: ExpiredContext): Boolean

    /**
     * 同步刷新 token，并自己保存新 token。返回 true 表示成功，框架会用新 token 重发原请求。
     * 默认返回 false，也就是不刷新、直接重新登录。
     *
     * - 刷新接口要加 [NoAuth]，并且声明成 `Call<NetResult<T>>`、用 `execute()` 同步调用。
     *   **不要**在这里用 suspend 接口或 enqueue：这时 OkHttp 的并发名额被等待刷新的请求占着，会死锁。
     * - 刷新时遇到网络异常可以抛 IOException：本次请求按网络失败返回，不会让用户重新登录。
     * - 运行在 OkHttp 线程，同一时间只有一个请求在执行它。
     */
    fun refreshToken(): Boolean = false

    /**
     * 需要重新登录时调用，在主线程执行。
     * 多个请求在短时间内（reLoginDebounce，默认 3 秒）相继失效时只调用一次。
     *
     * @param message 后端的 returnInfo，没有时为“登录已失效，请重新登录”
     */
    fun onReLogin(message: String)
}

/**
 * 加在 Retrofit 接口方法或整个接口上：请求不加认证信息，也不做失效判断。
 * 用于登录、刷新 token 这类接口，避免刷新接口本身失效时又触发刷新。
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class NoAuth

/** 传给 [AuthHandler.isExpired] 的响应信息 */
class ExpiredContext internal constructor(
    /** 实际发出的请求（已带认证信息） */
    val request: Request,
    private val response: Response,
    private val parser: EnvelopeParser,
) {
    /** HTTP 状态码 */
    val httpCode: Int get() = response.code

    /** 响应体里的 returnCode；不是 JSON 或读不到时为 null。第一次访问时才读取响应体 */
    val bizCode: Int? get() = head.code

    /** 响应体里的 returnInfo */
    val bizMessage: String? get() = head.message

    private val head: EnvelopeHead by lazy(LazyThreadSafetyMode.NONE) { parser.peekHead(response) }
}
