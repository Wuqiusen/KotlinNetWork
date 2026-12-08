package com.huson.network.sample

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.huson.network.NetClient
import com.huson.network.result.NetResult
import com.huson.network.result.map
import com.huson.network.result.onSuccess
import com.huson.network.transfer.TransferState
import com.huson.network.transfer.UploadPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.random.Random

class Demo(val title: String, val api: String, val call: suspend () -> NetResult<Any?>)

/** 上传、下载卡片的显示状态 */
data class TransferUi(val running: Boolean = false, val percent: Int = 0, val text: String)

class SampleViewModel(app: Application) : AndroidViewModel(app) {

    private val api = NetClient.create<DemoApi>()
    private val authApi = NetClient.create<AuthApi>()

    val demos = listOf(
        Demo("正常返回数据", "GET driver/user/info → NetResult<UserInfo>") { api.userInfo() },
        Demo("不关心 returnData", "POST driver/sign → NetResult<Unit>") { api.sign(mapOf("type" to 2)) },
        Demo("分页列表", "POST driver/plan/list → NetResult<PageData<PlanItem>>") {
            api.planList(mapOf("current" to 1, "size" to 10))
        },
        Demo("分页列表为空", "POST driver/plan/history → Empty") { api.planHistory(mapOf("current" to 1)) },
        Demo("returnData 为 null", "GET driver/vehicle/detail → Empty") { api.vehicleDetail() },
        Demo("业务失败 returnCode=500", "GET driver/vehicle/bind → Fail") { api.bindVehicle() },
        Demo("网关故障 HTTP 502", "GET driver/gateway → 自动重试 2 次仍失败 → Error（不会触发重新登录）") { api.gateway() },

        Demo("Token 过期 → 自动刷新", "returnCode=502 → refreshToken() → 用新 token 重发") {
            FakeBackend.expireToken(refreshAllowed = true)
            api.taskList().map { "${it.tasks}\n使用的 token：${it.usedToken}，刷新次数：${FakeBackend.refreshCount.get()}" }
        },
        Demo("5 个请求同时过期", "只刷新 1 次，5 个请求都用新 token 重发") {
            FakeBackend.expireToken(refreshAllowed = true)
            val results = coroutineScope { List(5) { async { api.taskList() } }.awaitAll() }
            results.firstOrNull { it is NetResult.Failure }
                ?: NetResult.Success("5 个请求全部成功，刷新次数：${FakeBackend.refreshCount.get()}")
        },
        Demo("刷新也失败 → 重新登录", "onReLogin() 弹框，请求返回 AuthExpired") {
            FakeBackend.expireToken(refreshAllowed = false)
            api.taskList()
        },

        Demo("另一个后端 @Domain", "@Domain(\"pay\") GET order/list → https://pay.fake.api.local/") { api.payOrders() },
        Demo("单接口超时 @Timeout", "@Timeout(read = 1)，接口 2 秒才返回 → Error 超时") { api.exportReport() },
        Demo("GET 自动重试", "前 2 次返回 503 → 等 0.5 秒、1 秒后重试 → 第 3 次成功") {
            FakeBackend.failNext(2)
            api.noticeList()
        },
        Demo("POST 默认不重试", "返回 503 → 只请求 1 次，直接 Error") {
            FakeBackend.failNext(2)
            api.submitOrder(mapOf("planId" to 1))
        },
        Demo("POST 加 @Retry", "前 2 次返回 503 → 第 3 次成功") {
            FakeBackend.failNext(2)
            api.reportLocation(mapOf("lat" to 30.27, "lng" to 120.15))
        },
    )

    private val _states = MutableStateFlow<Map<String, ViewState<Any?>>>(emptyMap())
    val states: StateFlow<Map<String, ViewState<Any?>>> = _states.asStateFlow()

    fun run(demo: Demo) {
        viewModelScope.launch {
            _states.update { it + (demo.title to ViewState.Loading) }
            val state = demo.call().toViewState()
            _states.update { it + (demo.title to state) }
        }
    }

    /** 对话框里的“重新登录”。真实项目里是跳到登录页 */
    fun login() {
        AuthEvents.reLogin.value = null
        viewModelScope.launch {
            authApi.login(mapOf("phone" to "13800000000", "code" to "1234"))
                .onSuccess { Session.token = it.token }
        }
    }

    fun dismissReLogin() {
        AuthEvents.reLogin.value = null
    }

    // ---------------- 上传 / 下载 ----------------

    private val _upload = MutableStateFlow(TransferUi(text = "上传一个 1MB 的测试文件"))
    val upload: StateFlow<TransferUi> = _upload.asStateFlow()

    private val _download = MutableStateFlow(TransferUi(text = "下载 2MB 文件，可暂停后从断点继续"))
    val download: StateFlow<TransferUi> = _download.asStateFlow()

    private val downloadFile = File(app.filesDir, "downloads/demo.apk")
    private var downloadJob: Job? = null

    fun startUpload() {
        if (_upload.value.running) return
        viewModelScope.launch {
            _upload.value = TransferUi(running = true, text = "准备文件…")
            val file = withContext(Dispatchers.IO) {
                File(getApplication<Application>().cacheDir, "upload-demo.bin").apply { writeBytes(Random.nextBytes(1024 * 1024)) }
            }
            NetClient.upload<String>("driver/file/upload", listOf(UploadPart.FilePart("file", file)), mapOf("type" to 1))
                .collect { _upload.value = it.toUi("上传", _upload.value) }
        }
    }

    fun startDownload() {
        if (downloadJob?.isActive == true) return
        downloadJob = viewModelScope.launch {
            NetClient.download("files/demo.apk", downloadFile, md5 = FakeBackend.demoFileMd5)
                .collect { _download.value = it.toUi("下载", _download.value) }
        }
    }

    /** 暂停 = 取消收集，临时文件保留，下次 startDownload 会带 Range 续传 */
    fun pauseDownload() {
        val job = downloadJob ?: return
        if (!job.isActive) return
        job.cancel()
        _download.value = _download.value.copy(running = false, text = "已暂停在 ${_download.value.percent}%，点“开始”从断点继续")
    }

    /** 取消下载并删除已下载的部分 */
    fun deleteDownload() {
        viewModelScope.launch {
            downloadJob?.cancel()
            downloadJob?.join()
            withContext(Dispatchers.IO) {
                NetClient.default.clearPartialDownload(downloadFile)
                downloadFile.delete()
            }
            _download.value = TransferUi(text = "已删除，点“开始”重新下载")
        }
    }

    private fun TransferState<Any?>.toUi(verb: String, previous: TransferUi): TransferUi = when (this) {
        is TransferState.Progress -> TransferUi(
            running = true,
            percent = percent.coerceAtLeast(0),
            text = "${verb}中 $percent%（${bytes / 1024} / ${total / 1024} KB）",
        )
        is TransferState.Success -> TransferUi(
            running = false,
            percent = 100,
            text = when (val result = data) {
                is File -> "${verb}完成：${result.name}，${result.length() / 1024} KB，MD5 校验通过"
                else -> "${verb}完成：$result"
            },
        )
        is TransferState.Failure -> previous.copy(running = false, text = "${verb}失败：${error.message}")
    }
}
