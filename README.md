# KotlinNetWork

基于 OkHttp + Retrofit + 协程的 Android 网络框架，响应格式默认为 `{returnCode, returnInfo, returnData}`，可配置。

| 模块 | 说明 |
|---|---|
| `network` | 框架本体（Android Library） |
| `sample` | 示例 App，用 `FakeServerInterceptor` 模拟后端，不需要真实服务器 |

## 引入

通过 [JitPack](https://jitpack.io/#Wuqiusen/KotlinNetWork) 发布。

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.Wuqiusen:KotlinNetWork:1.0.0")
}
```

要求 minSdk 24、Kotlin 2.0 及以上。Retrofit、OkHttp、Gson、协程会作为传递依赖一起引入，不用再单独声明。混淆规则已打包在 aar 里，会自动生效。

## 快速开始

```kotlin
// Application.onCreate
NetClient.init(this) {
    baseUrl = BuildConfig.SERVICE_URL
    logLevel = if (BuildConfig.DEBUG) LogLevel.BODY else LogLevel.NONE
    timeout { connect = 6.seconds }
    headers { mapOf("Device-MODEL" to Build.MODEL, "time" to "${System.currentTimeMillis()}") }
    // envelope { } 默认 returnCode / returnInfo / returnData，成功码 200
    authHandler = DriverAuthHandler()   // 见下文“认证失效处理”
    // okHttp { proxy(Proxy.NO_PROXY) } 直接定制 OkHttpClient
}

@JvmSuppressWildcards
interface DriverApi {
    @POST("driver/sms/login") suspend fun login(@Body body: Map<String, Any>): NetResult<Author>
    @POST("driver/sign")      suspend fun clockIn(@Body body: Map<String, Any>): NetResult<Unit>
    @POST("driver/plan/list") suspend fun planList(@Body body: Map<String, Any>): NetResult<PageData<PlanItem>>
}

viewModelScope.launch {
    NetClient.create<DriverApi>().login(params)
        .onSuccess { author -> ... }
        .onFailure { e ->
            when (e) {
                is NetException.Api -> toast(e.message)       // returnCode != 200
                is NetException.Network -> showRetry()        // 没网、超时
                else -> toast(e.message)
            }
        }
}
```

## 结果映射

| 情况 | 结果 |
|---|---|
| `returnCode == 200` | `Success(data, returnInfo)` |
| 成功但 `returnData == null` | `Unit` → 成功；`List`/`Set`/`Map`/`PageData` → 空值；其他类型 → `NetException.EmptyData` |
| `returnCode` 为其他值 | `NetException.Api(code, returnInfo)` |
| 认证失效且刷新不了 | `NetException.AuthExpired(code, returnInfo)`，同时已调用 `onReLogin` |
| HTTP 非 2xx（含网关 502） | `NetException.Http(httpCode, message)`，message 优先取响应体里的 returnInfo |
| 断网、超时、连不上 | `NetException.Network(reason, message)` |
| 格式不对、类型不匹配 | `NetException.Parse` |
| 本地文件出错（不存在、写入失败、MD5 不符） | `NetException.Storage` |

协程取消时抛出 `CancellationException`，不会变成 `Failure`。
返回值不是 `NetResult` 的老接口（比如 `BaseResult<T>`）照常由 Gson 解析，可以一个一个地迁移。

## 认证失效处理

实现 `AuthHandler`：怎么带 token、什么算失效、能不能刷新、怎么重新登录，都由 App 决定。

```kotlin
class DriverAuthHandler : AuthHandler {
    override fun currentToken() = Session.token
    override fun applyAuth(builder: Request.Builder) {
        Session.token?.let { builder.header("token", it) }
        Session.userId?.let { builder.header("userId", "$it") }
    }
    override fun isExpired(context: ExpiredContext) = context.bizCode == 502   // 也可以用 httpCode、按 request 区分
    override fun refreshToken(): Boolean = false                               // 不刷新：失效直接重新登录
    override fun onReLogin(message: String) = EventBus.post(AppEvent.ReLogin(message))  // 主线程
}
```

失效后的流程：

1. 调 `refreshToken()`。多个请求同时失效时只刷新一次，其他请求等结果后直接用新 token 重发。
2. 刷新成功就用新 token 重发原请求，最多重发 1 次。
3. 刷新失败或不支持刷新：调 `onReLogin(returnInfo)`（3 秒内多次失效只调一次，可用 `reLoginDebounce` 调整），请求返回 `AuthExpired`。
4. HTTP 状态码 502（网关故障）不会触发重新登录，只有响应体里 `returnCode == 502` 才会。

要支持刷新 token 的话，参考 `sample/.../SampleAuth.kt`：

- 登录、刷新接口加 `@NoAuth`：不带 token，也不做失效判断，避免递归。
- 刷新接口声明为 `Call<NetResult<T>>`，在 `refreshToken()` 里用 `execute()` 同步调用。**不要用 suspend 或 enqueue**：等待刷新的请求占着 OkHttp 的并发名额，会死锁。
- 刷新时遇到网络异常可以抛 `IOException`：本次请求按网络失败返回，不会把用户踢下线。
- 返回 `BaseResult<T>` 的老接口照常拿到 `returnCode == 502` 的响应体，同时也会触发 `onReLogin`。迁移时要删掉 `BaseViewModel` 里判断 502 的分支，否则会弹两次框。

## 文件上传和下载

两者都返回 `Flow<TransferState<T>>`：先发若干个 `Progress(bytes, total)`（`percent` 为 0–100，长度未知时为 -1），最后以 `Success` 或 `Failure` 结束。取消收集的协程就会取消传输。

```kotlin
// 上传：multipart/form-data，响应按 returnCode/returnInfo/returnData 解析
NetClient.upload<String>(
    "driver/file/upload",
    files = listOf(UploadPart.FilePart("file", photo), UploadPart.UriPart("img", uri)),
    params = mapOf("type" to 1),
).collect { state ->
    when (state) {
        is TransferState.Progress -> progress = state.percent
        is TransferState.Success -> url = state.data
        is TransferState.Failure -> toast(state.error.message)
    }
}

// 下载：断点续传 + MD5 校验
downloadJob = viewModelScope.launch {
    val result = NetClient.download(apkUrl, apkFile, md5 = version.md5).collectResult { progress = it.percent }
}
downloadJob.cancel()                               // 暂停：临时文件保留，再次 download 会续传
NetClient.default.clearPartialDownload(apkFile)    // 取消并删除已下载部分（先 cancel）
```

- **上传**：支持 `FilePart`、`BytesPart`、`UriPart`（相册或文件选择器返回的 `content://`，需要先调用 `NetClient.init(context)`）。
- **下载**：先写到 `xxx.download`，下完并校验通过后再改名，目标文件不会出现半截内容。续传时带 `Range` 和 `If-Range`，服务器文件变了会自动从头下载；服务器既没有 ETag 也没有 Last-Modified 时不续传。
- **出错时返回 200 + JSON**：下载接口出错时如果返回 HTTP 200 加 `{"returnCode":500,...}`，会识别为 `NetException.Api`，不会把 JSON 当成文件保存。
- **日志**：上传和下载会自动把 BODY 级日志降为 HEADERS。否则文件内容会被整个读进内存，上传进度也会从 100% 掉回 0。
- **并发**：同时下载数默认 3 个（`maxConcurrentDownloads`），同一个目标文件不能同时下载两次。

## 多域名、单接口超时、重试

三个功能都通过接口上的注解开启。注解可以加在方法上，也可以加在整个接口上，方法上的优先。

```kotlin
NetClient.init(this) {
    baseUrl = BuildConfig.SERVICE_URL
    domain("pay", "https://pay.xxx.com/v2/")   // 必须以 / 结尾
    retry {
        maxRetries = 2                         // 默认 0，不重试
        initialDelay = 1.seconds               // 之后每次翻倍，最多 10 秒
        // httpCodes = setOf(502, 503, 504)    // 默认值
    }
}

interface OrderApi {
    @Domain("pay") @POST("order/create")
    suspend fun create(@Body body: Map<String, Any>): NetResult<Order>        // → https://pay.xxx.com/v2/order/create

    @Timeout(read = 60) @Retry(times = 0) @GET("report/export")
    suspend fun export(): NetResult<String>                                  // 读取超时 60 秒，不重试

    @Retry @POST("location/report")
    suspend fun report(@Body body: Map<String, Any>): NetResult<Unit>        // POST 显式开启重试
}
```

- **`@Domain`**：只替换地址前缀，相对路径和查询参数不变。名字没配置时请求不会发出，返回 `NetException.Unknown`，message 里写明缺哪个 `domain(...)`。用 `@Url` 写了完整地址的接口不受影响。
- **其他域名也会带上 token 和公共请求头**。发给第三方服务的接口记得加 `@NoAuth`。
- **`@Timeout`**：`connect` / `read` / `write` 单独设置，没写的项沿用全局配置，`unit` 默认秒。
- **重试规则**：
  - 默认关闭。`retry { maxRetries }` 只对 GET、HEAD、OPTIONS、PUT、DELETE 生效。POST 重复提交可能产生重复数据，必须加 `@Retry` 才会重试。`@Retry(times = 0)` 关闭某个接口的重试。
  - 会重试的情况：网络异常（连不上、超时、连接中断），以及网关返回 HTTP 502/503/504。
  - 不会重试的情况：响应体里的 `returnCode`（包括 502 重新登录）、HTTP 4xx/500、证书错误、明文 HTTP 未放行等配置错误。
  - 等待重试时页面关闭（协程取消），会立即停止，不再发请求。
  - 每次重试都会打一行日志：`重试 1/2：GET https://...（SocketTimeoutException: timeout）`。
- **下载也受全局重试影响**（下载是 GET）。只在拿到响应之前重试；下到一半断了不会自动重来，再次调用 `download()` 会从断点续传。上传是 POST，不会重试。

## 注意事项

- **接口上加 `@JvmSuppressWildcards`**：Kotlin 会把参数类型 `Map<String, Any>` 编译成带通配符的类型，Retrofit 调用时会抛 `IllegalArgumentException`。
- **混淆**：框架自带 consumer rules（保留 `NetResult` 的泛型签名、`PageData`，以及 `@NoAuth`、`@Domain`、`@Timeout`、`@Retry` 注解和参数），已用 sample 的 release 包验证。App 自己的数据类需要自行 keep，参考 `sample/proguard-rules.pro`。
- `NetResult` 转成页面状态的写法见 `sample/.../ViewState.kt`，可直接复制到项目里。

## 命令

```bash
./gradlew :network:testDebugUnitTest   # 框架单测（MockWebServer）
./gradlew :sample:testDebugUnitTest    # 示例接口在 JVM 上跑一遍
./gradlew :sample:installDebug         # 安装示例 App
./gradlew :network:publishReleasePublicationToMavenLocal   # 发布到本机 ~/.m2，版本号 1.0.0-SNAPSHOT
```

发布新版本：打 tag 并推送，JitPack 会在第一次有人请求这个版本时开始构建（构建配置见 `jitpack.yml`）。

```bash
git tag 1.0.1 && git push origin 1.0.1
# 构建日志：https://jitpack.io/com/github/Wuqiusen/KotlinNetWork/1.0.1/build.log
```

## 进度

- [x] 阶段 1：工程搭建
- [x] 阶段 2：核心请求层（NetClient、配置 DSL、NetResult、外层解析、异常映射、公共请求头、日志）
- [x] 阶段 3：AuthHandler（returnCode 502 重新登录 / 刷新 Token，可自定义）
- [x] 阶段 4：文件上传、下载（进度、断点续传）
- [x] 阶段 5：多 BaseUrl、按接口超时、重试
- [x] 阶段 6：发布 aar（JitPack）
