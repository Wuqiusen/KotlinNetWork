package com.huson.network.transfer

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.huson.network.result.NetException
import com.huson.network.result.StorageIOException
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import java.io.File
import java.net.URLConnection

/**
 * 要上传的一个文件。[name] 是表单字段名，对应后端 @RequestParam("file") 里的 file。
 * ```
 * NetClient.upload<String>("driver/file/upload", files = listOf(UploadPart.FilePart("file", photo)))
 * ```
 */
sealed class UploadPart(val name: String) {

    internal abstract fun resolve(context: Context?): ResolvedPart

    class FilePart(
        name: String,
        val file: File,
        val fileName: String = file.name,
        val mimeType: String? = null,
    ) : UploadPart(name) {
        override fun resolve(context: Context?): ResolvedPart {
            if (!file.isFile || !file.canRead()) throw NetException.Storage("文件不存在或不可读：${file.path}")
            return ResolvedPart(fileName, file.asRequestBody(mediaType(mimeType, fileName)))
        }
    }

    class BytesPart(
        name: String,
        val bytes: ByteArray,
        val fileName: String,
        val mimeType: String? = null,
    ) : UploadPart(name) {
        override fun resolve(context: Context?) =
            ResolvedPart(fileName, bytes.toRequestBody(mediaType(mimeType, fileName)))
    }

    /**
     * 相册、文件选择器返回的 content:// Uri（Android 10 以上的分区存储拿不到文件路径时用它）。
     * 需要通过 NetClient.init(context) 初始化，build() 创建的实例不支持。
     */
    class UriPart(
        name: String,
        val uri: Uri,
        val fileName: String? = null,
        val mimeType: String? = null,
    ) : UploadPart(name) {
        override fun resolve(context: Context?): ResolvedPart {
            val resolver = checkNotNull(context) { "UriPart 需要先调用 NetClient.init(context)" }.contentResolver
            try {
                val info = queryInfo(resolver, uri)
                val name = fileName ?: info.displayName ?: uri.lastPathSegment ?: "file"
                val type = mimeType ?: resolver.getType(uri)
                return ResolvedPart(name, UriRequestBody(resolver, uri, mediaType(type, name), info.size))
            } catch (e: SecurityException) {
                throw NetException.Storage("没有读取该文件的权限：$uri", e)
            }
        }
    }
}

internal class ResolvedPart(val fileName: String, val body: RequestBody)

private fun mediaType(mimeType: String?, fileName: String): MediaType? =
    (mimeType ?: URLConnection.guessContentTypeFromName(fileName) ?: "application/octet-stream").toMediaTypeOrNull()

private class UriInfo(val displayName: String?, val size: Long)

private fun queryInfo(resolver: ContentResolver, uri: Uri): UriInfo {
    var name: String? = null
    var size = -1L
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { name = c.getString(it) }
            c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
        }
    }
    if (size < 0) {
        // file:// 等不支持 query 的 Uri
        size = runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1L
    }
    return UriInfo(name, size)
}

/** 长度未知时返回 -1，OkHttp 会改用分块传输，进度百分比为 -1 */
private class UriRequestBody(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private val contentType: MediaType?,
    private val length: Long,
) : RequestBody() {
    override fun contentType() = contentType
    override fun contentLength() = length

    override fun writeTo(sink: BufferedSink) {
        // 这里在 OkHttp 线程上执行，打开失败必须抛 IOException，否则 App 会崩溃
        val input = try {
            resolver.openInputStream(uri)
        } catch (e: Exception) {
            throw StorageIOException("无法读取文件：$uri", e)
        } ?: throw StorageIOException("无法读取文件：$uri", null)
        input.source().use { sink.writeAll(it) }
    }
}
