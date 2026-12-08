package com.huson.network.converter

import okhttp3.ResponseBody
import retrofit2.Converter
import retrofit2.Retrofit
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type

/**
 * 只处理 [Envelope] 类型，也就是返回值声明为 NetResult 的接口。
 * 其他返回类型（比如老代码里的 BaseResult<T>）交给后面的 Gson 转换器，所以两种写法可以共存。
 */
internal class EnvelopeConverterFactory(private val parser: EnvelopeParser) : Converter.Factory() {

    override fun responseBodyConverter(
        type: Type,
        annotations: Array<out Annotation>,
        retrofit: Retrofit,
    ): Converter<ResponseBody, *>? {
        if (getRawType(type) != Envelope::class.java) return null
        val dataType = getParameterUpperBound(0, type as ParameterizedType)
        return Converter<ResponseBody, Envelope<Any?>> { body ->
            body.use { parser.parse(it.charStream(), dataType) }
        }
    }
}
