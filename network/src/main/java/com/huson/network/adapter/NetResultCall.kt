package com.huson.network.adapter

import com.huson.network.converter.Envelope
import com.huson.network.converter.EnvelopeParser
import com.huson.network.result.NetResult
import com.huson.network.result.toNetException
import okhttp3.Request
import okio.Timeout
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.lang.reflect.Type

/**
 * 把 `Call<Envelope<T>>` 包装成 `Call<NetResult<T>>`：任何失败都变成 [NetResult.Failure] 正常返回，
 * 只有请求被取消时才走 onFailure，让协程按取消处理（CancellationException 不会被吞成 Failure）。
 */
internal class NetResultCall(
    private val delegate: Call<Envelope<Any?>>,
    private val dataType: Type,
    private val parser: EnvelopeParser,
) : Call<NetResult<Any?>> {

    override fun enqueue(callback: Callback<NetResult<Any?>>) {
        delegate.enqueue(object : Callback<Envelope<Any?>> {
            override fun onResponse(call: Call<Envelope<Any?>>, response: Response<Envelope<Any?>>) {
                // Retrofit 会吞掉 onResponse 里抛出的异常，协程就永远等不到结果，所以这里不能让异常漏出去
                val result = try {
                    toResult(response)
                } catch (e: Exception) {
                    NetResult.Failure(e.toNetException())
                }
                callback.onResponse(this@NetResultCall, Response.success(result))
            }

            override fun onFailure(call: Call<Envelope<Any?>>, t: Throwable) {
                if (call.isCanceled) {
                    callback.onFailure(this@NetResultCall, t)
                } else {
                    callback.onResponse(this@NetResultCall, Response.success(NetResult.Failure(t.toNetException())))
                }
            }
        })
    }

    override fun execute(): Response<NetResult<Any?>> {
        val result = try {
            toResult(delegate.execute())
        } catch (e: Exception) {
            if (delegate.isCanceled) throw e
            NetResult.Failure(e.toNetException())
        }
        return Response.success(result)
    }

    private fun toResult(response: Response<Envelope<Any?>>): NetResult<Any?> {
        authExpiredFailure(response.raw().request)?.let { return it }
        if (!response.isSuccessful) return httpFailure(response.code(), response.errorBody(), parser)
        // 204/205 时 Retrofit 不调用转换器，body 为 null
        return envelopeToResult(response.body(), dataType)
    }

    override fun clone(): Call<NetResult<Any?>> = NetResultCall(delegate.clone(), dataType, parser)

    override fun isExecuted(): Boolean = delegate.isExecuted

    override fun cancel() = delegate.cancel()

    override fun isCanceled(): Boolean = delegate.isCanceled

    override fun request(): Request = delegate.request()

    override fun timeout(): Timeout = delegate.timeout()
}
