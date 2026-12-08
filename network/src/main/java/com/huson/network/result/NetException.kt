package com.huson.network.result

import com.google.gson.JsonIOException
import com.google.gson.JsonParseException
import com.google.gson.stream.MalformedJsonException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 请求失败的统一类型。message 都是可以直接提示给用户的中文。
 *
 * 子类写成嵌套类，避免和 retrofit2.HttpException、java.text.ParseException 重名导致导错包：
 * ```
 * when (e) {
 *     is NetException.Api -> toast(e.message)
 *     is NetException.Network -> showRetry()
 *     else -> ...
 * }
 * ```
 */
sealed class NetException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    override val message: String get() = super.message.orEmpty()

    /** 业务失败：HTTP 正常，但响应体的 returnCode 不是成功码。[code] 即 returnCode */
    class Api(val code: Int, message: String) : NetException(message)

    /**
     * 认证失效且无法恢复（没配置刷新，或刷新失败），框架已经调用过 AuthHandler.onReLogin。
     * [code] 是 returnCode，响应体里没有时是 HTTP 状态码。
     */
    class AuthExpired(val code: Int, message: String) : NetException(message)

    /** HTTP 状态码不是 2xx，比如网关报 502、服务器 500。[message] 优先取响应体里的 returnInfo */
    class Http(val httpCode: Int, message: String) : NetException(message)

    /** 网络层失败：没网、超时、连不上服务器等 */
    class Network(val reason: Reason, message: String, cause: Throwable?) : NetException(message, cause) {
        enum class Reason { TIMEOUT, NO_NETWORK, CONNECT_FAILED, SSL, OTHER }
    }

    /** 响应体不是约定的格式，或 returnData 无法转成声明的类型 */
    class Parse(message: String, cause: Throwable? = null) : NetException(message, cause)

    /** 请求成功，但 returnData 为空，而接口声明的类型又不能为空（Unit、List、PageData 除外） */
    class EmptyData(message: String) : NetException(message)

    /** 本地文件出错：文件不存在或不可读、写入失败（比如磁盘已满）、下载后 MD5 校验不通过 */
    class Storage(message: String, cause: Throwable? = null) : NetException(message, cause)

    /** 其他未预料到的异常，原始异常见 [cause] */
    class Unknown(cause: Throwable) : NetException(cause.message ?: "未知错误", cause)
}

/** 拦截器里的非 IO 异常（比如 headers{} 里抛错）包成它，避免在 OkHttp 线程上直接崩溃 */
internal class InterceptorException(message: String, cause: Throwable) : IOException(message, cause)

/**
 * 在 OkHttp 线程上（比如上传时 RequestBody.writeTo 里）读本地文件失败时抛它：
 * 必须是 IOException 才不会让 App 崩溃，又要和网络异常区分开
 */
internal class StorageIOException(message: String, cause: Throwable?) : IOException(message, cause)

internal fun Throwable.toNetException(): NetException = when (this) {
    is NetException -> this
    is InterceptorException -> NetException.Unknown(cause ?: this)
    is StorageIOException -> NetException.Storage(message ?: "文件读取失败", cause)
    // MalformedJsonException 继承自 IOException，必须排在 IOException 前面
    is MalformedJsonException -> NetException.Parse("数据格式错误", this)
    is JsonIOException -> (cause as? IOException)?.toNetException() ?: NetException.Parse("数据读取失败", this)
    is JsonParseException -> NetException.Parse("数据解析失败", this)
    is SocketTimeoutException -> timeout(this)
    // OkHttp 的 callTimeout 超时抛的是 InterruptedIOException("timeout")
    is InterruptedIOException -> if (message == "timeout") timeout(this) else otherNetwork(this)
    is UnknownHostException ->
        NetException.Network(NetException.Network.Reason.NO_NETWORK, "网络不可用，请检查网络设置", this)
    is ConnectException, is NoRouteToHostException ->
        NetException.Network(NetException.Network.Reason.CONNECT_FAILED, "无法连接服务器，请稍后重试", this)
    is SSLException -> NetException.Network(NetException.Network.Reason.SSL, "安全连接失败", this)
    is IOException -> otherNetwork(this)
    else -> NetException.Unknown(this)
}

private fun timeout(e: Throwable) =
    NetException.Network(NetException.Network.Reason.TIMEOUT, "网络连接超时，请稍后重试", e)

private fun otherNetwork(e: Throwable) =
    NetException.Network(NetException.Network.Reason.OTHER, "网络异常，请稍后重试", e)
