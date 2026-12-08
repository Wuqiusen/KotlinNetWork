package com.huson.network.interceptor

import com.huson.network.result.InterceptorException
import okhttp3.Interceptor
import okhttp3.Response

/**
 * 给每个请求加公共请求头。接口上已有的同名请求头不覆盖。
 *
 * 用 addUnsafeNonAscii 写入：OkHttp 默认遇到中文等非 ASCII 字符会抛 IllegalArgumentException，
 * 而拦截器里的非 IO 异常会直接让 App 崩溃（比如某些机型的 Build.MODEL 带中文）。
 */
internal class HeadersInterceptor(private val provider: () -> Map<String, String>) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val headers = try {
            provider()
        } catch (e: Exception) {
            throw InterceptorException("headers {} 执行失败：${e.message}", e)
        }
        if (headers.isEmpty()) return chain.proceed(original)

        val builder = original.headers.newBuilder()
        for ((name, value) in headers) {
            if (original.header(name) == null) builder.addUnsafeNonAscii(name, value)
        }
        return chain.proceed(original.newBuilder().headers(builder.build()).build())
    }
}
