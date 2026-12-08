package com.huson.network.result

/**
 * 一次请求的结果：要么成功拿到数据，要么失败并带上分类好的 [NetException]。
 *
 * 在 Retrofit 接口里直接声明为返回值即可，外层 `{returnCode, returnInfo, returnData}` 由框架拆掉：
 * ```
 * @GET("user/info") suspend fun info(): NetResult<User>
 * ```
 * 不关心 returnData 的接口用 `NetResult<Unit>`。
 */
sealed interface NetResult<out T> {

    /** @property message 后端的 returnInfo，比如“打卡成功” */
    data class Success<out T>(val data: T, val message: String? = null) : NetResult<T>

    data class Failure(val error: NetException) : NetResult<Nothing>

    val isSuccess: Boolean get() = this is Success

    val isFailure: Boolean get() = this is Failure
}

fun <T> NetResult<T>.getOrNull(): T? = (this as? NetResult.Success)?.data

fun NetResult<*>.exceptionOrNull(): NetException? = (this as? NetResult.Failure)?.error

fun <T> NetResult<T>.getOrThrow(): T = when (this) {
    is NetResult.Success -> data
    is NetResult.Failure -> throw error
}

inline fun <R, T : R> NetResult<T>.getOrElse(onFailure: (NetException) -> R): R = when (this) {
    is NetResult.Success -> data
    is NetResult.Failure -> onFailure(error)
}

inline fun <T> NetResult<T>.onSuccess(action: (T) -> Unit): NetResult<T> {
    if (this is NetResult.Success) action(data)
    return this
}

inline fun <T> NetResult<T>.onFailure(action: (NetException) -> Unit): NetResult<T> {
    if (this is NetResult.Failure) action(error)
    return this
}

inline fun <T, R> NetResult<T>.map(transform: (T) -> R): NetResult<R> = when (this) {
    is NetResult.Success -> NetResult.Success(transform(data), message)
    is NetResult.Failure -> this
}

inline fun <T, R> NetResult<T>.fold(onSuccess: (T) -> R, onFailure: (NetException) -> R): R = when (this) {
    is NetResult.Success -> onSuccess(data)
    is NetResult.Failure -> onFailure(error)
}
