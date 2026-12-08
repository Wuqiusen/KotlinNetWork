package com.huson.network.sample

import com.huson.network.auth.AuthHandler
import com.huson.network.auth.ExpiredContext
import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Request
import java.io.IOException

/** 登录态。真实项目里 token 和 userId 一般存到本地，启动时恢复 */
object Session {
    private val _token = MutableStateFlow<String?>("token-1")
    val tokenFlow: StateFlow<String?> = _token.asStateFlow()

    var token: String?
        get() = _token.value
        set(value) {
            _token.value = value
        }

    @Volatile
    var userId: Int? = 1001
}

/** 重新登录事件，页面收到后弹框。也可以换成项目里已有的事件总线 */
object AuthEvents {
    val reLogin = MutableStateFlow<String?>(null)
}

/**
 * 认证处理示例：returnCode 502 视为失效，先刷新 token，刷新失败再重新登录。
 * 后端暂时没有刷新接口的话，删掉 refreshToken() 即可，失效后会直接重新登录。
 */
class SampleAuthHandler(private val authApi: () -> AuthApi) : AuthHandler {

    override fun currentToken(): String? = Session.token

    override fun applyAuth(builder: Request.Builder) {
        Session.token?.let { builder.header("token", it) }
        Session.userId?.let { builder.header("userId", it.toString()) }
    }

    override fun isExpired(context: ExpiredContext): Boolean = context.bizCode == 502

    override fun refreshToken(): Boolean {
        // 刷新接口声明为 @NoAuth + Call<NetResult<T>>，这里用 execute() 同步调用
        val result = authApi().refresh(mapOf("userId" to (Session.userId ?: 0))).execute().body()
        return when (result) {
            is NetResult.Success -> {
                Session.token = result.data.token
                true
            }
            // 网络问题抛 IOException：本次请求按网络失败处理，不把用户踢下线
            is NetResult.Failure -> if (result.error is NetException.Network) throw IOException(result.error) else false
            null -> false
        }
    }

    override fun onReLogin(message: String) {
        AuthEvents.reLogin.value = message
    }
}
