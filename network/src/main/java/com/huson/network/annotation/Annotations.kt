package com.huson.network.annotation

import java.util.concurrent.TimeUnit

/**
 * 请求发到另一个后端。[name] 对应配置里的 `domain(name, baseUrl)`。
 * 可以加在方法上，也可以加在整个接口上。
 * ```
 * @Domain("pay") @POST("order/create") suspend fun createOrder(...): NetResult<Order>
 * ```
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Domain(val name: String)

/**
 * 单独设置这个接口的超时，没写的项沿用全局配置。
 * ```
 * @Timeout(read = 60) @GET("report/export") suspend fun export(): NetResult<String>
 * ```
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Timeout(
    val connect: Int = -1,
    val read: Int = -1,
    val write: Int = -1,
    val unit: TimeUnit = TimeUnit.SECONDS,
)

/**
 * 指定这个接口失败后重试的次数，优先于全局的 `retry { maxRetries }`。
 * - POST 默认不重试（重复提交可能产生重复数据），确认可以重复提交的接口加 `@Retry` 开启
 * - `@Retry(times = 0)` 关闭这个接口的重试
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Retry(val times: Int = 2)
