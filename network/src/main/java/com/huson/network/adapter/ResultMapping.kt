package com.huson.network.adapter

import com.google.gson.reflect.TypeToken
import com.huson.network.auth.AuthExpiredMark
import com.huson.network.converter.Envelope
import com.huson.network.converter.EnvelopeParser
import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import com.huson.network.result.PageData
import okhttp3.Request
import okhttp3.ResponseBody
import java.lang.reflect.Type

/** Retrofit 接口和上传共用的“响应 → NetResult”规则 */

/** 认证拦截器放弃恢复时打的标记，优先于其他判断（失效也可能是 HTTP 401） */
internal fun authExpiredFailure(request: Request): NetResult.Failure? =
    request.tag(AuthExpiredMark::class.java)?.let { NetResult.Failure(NetException.AuthExpired(it.code, it.message)) }

internal fun httpFailure(code: Int, errorBody: ResponseBody?, parser: EnvelopeParser): NetResult.Failure {
    val message = errorBody?.use(parser::peekMessage) ?: defaultHttpMessage(code)
    return NetResult.Failure(NetException.Http(code, message))
}

/** [envelope] 为 null 表示没有响应体（204/205） */
internal fun envelopeToResult(envelope: Envelope<Any?>?, dataType: Type): NetResult<Any?> {
    if (envelope == null) return emptyOrFailure(null, dataType)
    if (!envelope.success) {
        return NetResult.Failure(NetException.Api(envelope.code, envelope.message ?: "请求失败（${envelope.code}）"))
    }
    val data = envelope.data ?: return emptyOrFailure(envelope.message, dataType)
    return NetResult.Success(data, envelope.message)
}

/** returnData 为空：Unit、集合、PageData 给空值，其他类型算失败 */
private fun emptyOrFailure(message: String?, dataType: Type): NetResult<Any?> {
    val empty = emptyValueOf(dataType)
        ?: return NetResult.Failure(NetException.EmptyData(message ?: "暂无数据"))
    return NetResult.Success(empty, message)
}

internal fun defaultHttpMessage(code: Int): String =
    if (code >= 500) "服务器异常（HTTP $code）" else "请求失败（HTTP $code）"

/**
 * 声明类型的“空值”，没有合适的空值时返回 null。
 * 集合按“声明类型能否接收 ArrayList/LinkedHashSet/LinkedHashMap”来选，声明成 ArrayList<T> 也不会类型转换失败。
 */
internal fun emptyValueOf(type: Type): Any? {
    val raw = TypeToken.get(type).rawType
    return when {
        raw == Unit::class.java -> Unit
        raw == PageData::class.java -> PageData<Any?>()
        Iterable::class.java.isAssignableFrom(raw) -> when {
            raw.isAssignableFrom(ArrayList::class.java) -> ArrayList<Any?>()
            raw.isAssignableFrom(LinkedHashSet::class.java) -> LinkedHashSet<Any?>()
            else -> null
        }
        Map::class.java.isAssignableFrom(raw) && raw.isAssignableFrom(LinkedHashMap::class.java) ->
            LinkedHashMap<Any?, Any?>()
        else -> null
    }
}
