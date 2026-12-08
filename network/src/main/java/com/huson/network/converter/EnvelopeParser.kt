package com.huson.network.converter

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.huson.network.config.EnvelopeConfig
import com.huson.network.result.NetException
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.io.Reader
import java.lang.reflect.Type

/** 拆掉外层后的中间结果，只在框架内部流转 */
internal class Envelope<T>(
    val code: Int,
    val message: String?,
    val success: Boolean,
    val data: T?,
)

internal class EnvelopeParser(private val gson: Gson, private val config: EnvelopeConfig) {

    /**
     * 解析 `{returnCode, returnInfo, returnData}`。
     * 只有成功时才解析 returnData，失败时后端放在 returnData 里的内容不可信。
     */
    fun parse(reader: Reader, dataType: Type): Envelope<Any?> {
        val root = JsonParser.parseReader(reader)
        if (!root.isJsonObject) throw NetException.Parse("响应不是 JSON 对象")
        val obj = root.asJsonObject
        val code = readCode(obj) ?: throw NetException.Parse("响应缺少 ${config.codeKey} 字段")
        val message = readMessage(obj)
        if (code != config.successCode) return Envelope(code, message, success = false, data = null)

        val data: Any? = if (dataType == Unit::class.java) {
            Unit
        } else {
            obj.get(config.dataKey)?.takeUnless { it.isJsonNull }?.let { gson.fromJson<Any?>(it, dataType) }
        }
        return Envelope(code, message, success = true, data = data)
    }

    /** 尽量从错误响应体里读出 returnInfo，读不出返回 null */
    fun peekMessage(body: ResponseBody): String? = readHead(body.charStream()).message

    /**
     * 不消费响应体，只读出 returnCode / returnInfo，给认证拦截器判断是否失效用。
     * 只看 JSON 和文本类型，最多读 [MAX_PEEK_BYTES]：失效响应都很小，文件下载之类的响应不会被读进内存。
     */
    fun peekHead(response: Response): EnvelopeHead {
        val body = response.body ?: return EnvelopeHead.NONE
        val type = body.contentType()
        if (type != null && !type.subtype.contains("json", ignoreCase = true) && type.type != "text") {
            return EnvelopeHead.NONE
        }
        return try {
            readHead(response.peekBody(MAX_PEEK_BYTES).charStream())
        } catch (e: IOException) {
            EnvelopeHead.NONE
        }
    }

    /**
     * 流式读取顶层对象里的 code 和 message，两个都读到就停，不解析 returnData。
     * 内容被截断或格式不对时，返回已经读到的部分。
     */
    private fun readHead(reader: Reader): EnvelopeHead {
        var code: Int? = null
        var message: String? = null
        try {
            val json = JsonReader(reader)
            if (json.peek() != JsonToken.BEGIN_OBJECT) return EnvelopeHead.NONE
            json.beginObject()
            while (json.hasNext() && (code == null || message == null)) {
                when (json.nextName()) {
                    config.codeKey -> code = json.nextScalarOrNull()?.trim()?.let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() }
                    config.msgKey -> message = json.nextScalarOrNull()
                    else -> json.skipValue()
                }
            }
        } catch (e: IOException) {
            // 截断（EOF）或 JSON 格式错误，用已读到的
        } catch (e: IllegalStateException) {
            // 结构和预期不符，同上
        }
        return EnvelopeHead(code, message)
    }

    private fun JsonReader.nextScalarOrNull(): String? = when (peek()) {
        JsonToken.STRING, JsonToken.NUMBER -> nextString()
        else -> {
            skipValue()
            null
        }
    }

    private fun readCode(obj: JsonObject): Int? {
        val primitive = obj.get(config.codeKey)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive ?: return null
        // 兼容后端把 returnCode 写成字符串 "200"
        return if (primitive.isNumber) primitive.asInt else primitive.asString.trim().toIntOrNull()
    }

    private fun readMessage(obj: JsonObject): String? =
        obj.get(config.msgKey)?.takeIf(JsonElement::isJsonPrimitive)?.asString

    private companion object {
        const val MAX_PEEK_BYTES = 64 * 1024L
    }
}

/** 响应体里的 returnCode / returnInfo，读不到时为 null */
internal class EnvelopeHead(val code: Int?, val message: String?) {
    companion object {
        val NONE = EnvelopeHead(null, null)
    }
}
