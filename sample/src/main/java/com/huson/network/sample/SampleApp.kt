package com.huson.network.sample

import android.app.Application
import android.os.Build
import com.huson.network.NetClient
import com.huson.network.config.LogLevel
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SampleApp : Application() {

    override fun onCreate() {
        super.onCreate()
        NetClient.init(this) {
            // 接真实后端时换成 BuildConfig.SERVICE_URL，并去掉下面的 FakeServerInterceptor
            baseUrl = "https://fake.api.local/"
            logLevel = if (BuildConfig.DEBUG) LogLevel.BODY else LogLevel.NONE
            timeout {
                connect = 6.seconds
                read = 30.seconds
            }
            headers {
                mapOf(
                    "Device-MODEL" to Build.MODEL,
                    "time" to System.currentTimeMillis().toString(),
                )
            }
            // 默认值就是这一套，写出来只是为了演示
            envelope {
                codeKey = "returnCode"
                msgKey = "returnInfo"
                dataKey = "returnData"
                successCode = 200
            }
            // 接口上加 @Domain("pay") 的请求发到这个地址
            domain("pay", "https://pay.fake.api.local/")
            // GET 遇到网络异常或网关 502/503/504 时自动重试 2 次；POST 要在接口上加 @Retry 才重试
            retry {
                maxRetries = 2
                initialDelay = 500.milliseconds
            }
            // returnCode 502 → 刷新 token → 刷新失败再重新登录，见 SampleAuth.kt
            authHandler = SampleAuthHandler { NetClient.create() }
            // 演示用：在日志拦截器之后挂一个假服务器，日志里能看到完整的请求和响应
            okHttp { addInterceptor(FakeServerInterceptor()) }
        }
    }
}
