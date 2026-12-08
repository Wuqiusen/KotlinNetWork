package com.huson.network.transfer

import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import kotlinx.coroutines.flow.Flow

/**
 * 上传、下载的进度和结果。Flow 先发若干个 [Progress]，最后以 [Success] 或 [Failure] 结束。
 * 取消收集的协程就会取消传输（下载的临时文件会保留，下次可以续传）。
 */
sealed interface TransferState<out T> {

    /**
     * @property bytes 已传输的字节数；续传时包含之前已下载的部分
     * @property total 总字节数，服务器没告诉长度时为 -1
     */
    data class Progress(val bytes: Long, val total: Long) : TransferState<Nothing> {
        /** 0–100，总长度未知时为 -1 */
        val percent: Int get() = if (total > 0) (bytes * 100 / total).toInt().coerceIn(0, 100) else -1
    }

    data class Success<out T>(val data: T, val message: String? = null) : TransferState<T>

    data class Failure(val error: NetException) : TransferState<Nothing>
}

/**
 * 收集到结束，进度交给 [onProgress]，返回最终结果。
 * ```
 * val result = NetClient.download(url, file).collectResult { progress = it.percent }
 * ```
 */
suspend fun <T> Flow<TransferState<T>>.collectResult(onProgress: (TransferState.Progress) -> Unit = {}): NetResult<T> {
    var result: NetResult<T>? = null
    collect { state ->
        when (state) {
            is TransferState.Progress -> onProgress(state)
            is TransferState.Success -> result = NetResult.Success(state.data, state.message)
            is TransferState.Failure -> result = NetResult.Failure(state.error)
        }
    }
    return result ?: NetResult.Failure(NetException.Unknown(IllegalStateException("传输没有返回结果")))
}

internal fun <T> NetResult<T>.toTransferState(): TransferState<T> = when (this) {
    is NetResult.Success -> TransferState.Success(data, message)
    is NetResult.Failure -> TransferState.Failure(error)
}

/**
 * 进度节流：百分比变化、距上次超过 100ms、或传输完成时才通知，避免每 8KB 刷一次界面。
 */
internal class ProgressThrottle(private val intervalNanos: Long = 100_000_000L) {
    private var lastPercent = Int.MIN_VALUE
    private var lastTime = 0L

    fun shouldEmit(bytes: Long, total: Long): Boolean {
        val now = System.nanoTime()
        val percent = if (total > 0) (bytes * 100 / total).toInt() else -1
        val done = total in 1..bytes
        val emit = done || percent != lastPercent || now - lastTime >= intervalNanos
        if (emit) {
            lastPercent = percent
            lastTime = now
        }
        return emit
    }
}
