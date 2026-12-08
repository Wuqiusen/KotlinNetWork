package com.huson.network.sample

import com.huson.network.result.NetException
import com.huson.network.result.NetResult
import com.huson.network.result.PageData

/**
 * 页面状态：把 NetResult 转成 加载中 / 成功 / 空数据 / 业务失败 / 网络错误。
 * 这个文件属于 App 层，接入时复制到你的项目里即可。
 */
sealed class ViewState<out T> {
    data object Idle : ViewState<Nothing>()
    data object Loading : ViewState<Nothing>()
    data class Success<T>(val data: T, val message: String?) : ViewState<T>()
    data class Empty(val message: String?) : ViewState<Nothing>()
    data class Fail(val errorCode: Int, val errorMsg: String) : ViewState<Nothing>()
    data class Error(val exception: Throwable) : ViewState<Nothing>()
}

/**
 * 替代原来 BaseViewModel.launch 里那段 resultOk / returnData == null / list.isEmpty 的判断。
 */
fun <T> NetResult<T>.toViewState(): ViewState<T> = when (this) {
    is NetResult.Success -> if (data.isEmptyData()) ViewState.Empty(message) else ViewState.Success(data, message)
    is NetResult.Failure -> when (val e = error) {
        is NetException.Api -> ViewState.Fail(e.code, e.message)
        // 弹框和跳登录页已经由 AuthHandler.onReLogin 统一处理，页面上只显示失败
        is NetException.AuthExpired -> ViewState.Fail(e.code, e.message)
        is NetException.EmptyData -> ViewState.Empty(e.message)
        else -> ViewState.Error(e)
    }
}

private fun Any?.isEmptyData(): Boolean =
    (this is Collection<*> && isEmpty()) || (this is PageData<*> && list.isEmpty())
