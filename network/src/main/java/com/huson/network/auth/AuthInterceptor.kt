package com.huson.network.auth

import android.os.Handler
import android.os.Looper
import com.huson.network.converter.EnvelopeParser
import com.huson.network.interceptor.findAnnotation
import com.huson.network.result.InterceptorException
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.Executor

/**
 * 认证失效时最终放弃了，就在请求上打这个标记，由 NetResultCall 映射成 NetException.AuthExpired。
 * 响应本身原样返回，所以返回 BaseResult<T> 的老接口仍然能拿到 returnCode 502。
 */
internal class AuthExpiredMark(val code: Int, val message: String)

internal class AuthInterceptor(
    private val handler: AuthHandler,
    private val parser: EnvelopeParser,
    private val callbackExecutor: Executor,
    private val reLoginDebounceMillis: Long,
) : Interceptor {

    private val lock = Any()

    // 以下字段只在 lock 内读写
    private var refreshFailed = false
    private var failedToken: String? = null
    private var lastReLoginAt: Long? = null

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (original.findAnnotation<NoAuth>() != null) return chain.proceed(original)

        val tokenUsed = userCode("currentToken") { handler.currentToken() }
        val response = chain.proceed(sign(original))
        val expired = findExpired(response) ?: return response

        if (!recover(tokenUsed)) return giveUp(response, expired)

        // 只重试一次，重试后仍然失效就放弃，避免死循环
        response.close()
        val retried = chain.proceed(sign(original))
        val retryExpired = findExpired(retried) ?: return retried
        return giveUp(retried, retryExpired)
    }

    private fun sign(request: Request): Request {
        val builder = request.newBuilder()
        userCode("applyAuth") { handler.applyAuth(builder) }
        return builder.build()
    }

    private fun findExpired(response: Response): ExpiredContext? {
        val context = ExpiredContext(response.request, response, parser)
        return if (userCode("isExpired") { handler.isExpired(context) }) context else null
    }

    /**
     * 决定能否用新 token 重试。整个过程持锁，保证同一时间只有一个请求在刷新：
     * 后到的请求进来时，token 已经被前一个请求换掉了，直接用新 token 重试即可。
     */
    private fun recover(tokenUsed: String?): Boolean = synchronized(lock) {
        val current = userCode("currentToken") { handler.currentToken() }
        when {
            // 当前 token 已经刷新失败过，不再重复刷新，等用户重新登录拿到新 token
            refreshFailed && current == failedToken -> false
            // 别的请求已经换了新 token，直接重试；token 被清空说明已退出登录，放弃
            current != tokenUsed -> current != null
            else -> {
                val refreshed = userCode("refreshToken") { handler.refreshToken() }
                refreshFailed = !refreshed
                failedToken = if (refreshed) null else current
                refreshed
            }
        }
    }

    private fun giveUp(response: Response, context: ExpiredContext): Response {
        val code = context.bizCode ?: context.httpCode
        val message = context.bizMessage?.takeIf { it.isNotBlank() } ?: DEFAULT_MESSAGE
        notifyReLogin(message)
        val marked = response.request.newBuilder()
            .tag(AuthExpiredMark::class.java, AuthExpiredMark(code, message))
            .build()
        return response.newBuilder().request(marked).build()
    }

    private fun notifyReLogin(message: String) {
        val now = System.nanoTime() / 1_000_000
        val shouldNotify = synchronized(lock) {
            val last = lastReLoginAt
            if (last != null && now - last < reLoginDebounceMillis) {
                false
            } else {
                lastReLoginAt = now
                true
            }
        }
        if (shouldNotify) callbackExecutor.execute { handler.onReLogin(message) }
    }

    /** App 实现里抛出的非 IO 异常包成 IOException，否则会在 OkHttp 线程上直接让 App 崩溃 */
    private inline fun <T> userCode(name: String, block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw InterceptorException("AuthHandler.$name() 执行失败：${e.message}", e)
    }

    private companion object {
        const val DEFAULT_MESSAGE = "登录已失效，请重新登录"
    }
}

/** 已在主线程就直接执行，否则 post 到主线程 */
internal object MainThreadExecutor : Executor {
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun execute(command: Runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) command.run() else handler.post(command)
    }
}
