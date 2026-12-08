package com.huson.network.adapter

import com.google.gson.reflect.TypeToken
import com.huson.network.converter.Envelope
import com.huson.network.converter.EnvelopeParser
import com.huson.network.result.NetResult
import retrofit2.Call
import retrofit2.CallAdapter
import retrofit2.Retrofit
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type

/**
 * 接管返回类型为 `NetResult<T>` 的接口（suspend 函数在 Retrofit 内部表现为 `Call<NetResult<T>>`）。
 * 让转换器产出 `Envelope<T>`，再由 [NetResultCall] 映射成 NetResult，请求本身永远不抛异常（取消除外）。
 */
internal class NetResultCallAdapterFactory(private val parser: EnvelopeParser) : CallAdapter.Factory() {

    override fun get(returnType: Type, annotations: Array<out Annotation>, retrofit: Retrofit): CallAdapter<*, *>? {
        if (getRawType(returnType) != Call::class.java || returnType !is ParameterizedType) return null
        val resultType = getParameterUpperBound(0, returnType)
        if (getRawType(resultType) != NetResult::class.java) return null
        check(resultType is ParameterizedType) { "NetResult 需要声明数据类型，例如 NetResult<User>" }
        return NetResultCallAdapter(getParameterUpperBound(0, resultType), parser)
    }
}

private class NetResultCallAdapter(
    private val dataType: Type,
    private val parser: EnvelopeParser,
) : CallAdapter<Envelope<Any?>, Call<NetResult<Any?>>> {

    private val envelopeType: Type = TypeToken.getParameterized(Envelope::class.java, dataType).type

    override fun responseType(): Type = envelopeType

    override fun adapt(call: Call<Envelope<Any?>>): Call<NetResult<Any?>> = NetResultCall(call, dataType, parser)
}
