package com.huson.network.sample

import com.huson.network.annotation.Domain
import com.huson.network.annotation.Retry
import com.huson.network.annotation.Timeout
import com.huson.network.auth.NoAuth
import com.huson.network.result.NetResult
import com.huson.network.result.PageData
import retrofit2.Call
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST

data class UserInfo(val id: Int, val name: String, val phone: String, val deviceModel: String?)

data class PlanItem(val id: Int, val lineName: String, val startTime: String)

data class VehicleDetail(val vehCode: String, val plateNo: String)

/**
 * @JvmSuppressWildcards 不能省：Kotlin 会把 Map<String, Any> 编译成 Map<String, ? extends Object>，
 * Retrofit 遇到带通配符的参数类型会在调用时抛 IllegalArgumentException。
 * （参数声明成 MutableMap<String, Any> 也能避开：它的类型参数不变，不会生成通配符）
 */
@JvmSuppressWildcards
interface DemoApi {

    @GET("driver/user/info")
    suspend fun userInfo(): NetResult<UserInfo>

    /** 原来写成 BaseResult<Any?>，不关心 returnData 时用 Unit */
    @POST("driver/sign")
    suspend fun sign(@Body body: Map<String, Any>): NetResult<Unit>

    @POST("driver/plan/list")
    suspend fun planList(@Body body: Map<String, Any>): NetResult<PageData<PlanItem>>

    @POST("driver/plan/history")
    suspend fun planHistory(@Body body: Map<String, Any>): NetResult<PageData<PlanItem>>

    @GET("driver/vehicle/detail")
    suspend fun vehicleDetail(): NetResult<VehicleDetail>

    @GET("driver/vehicle/bind")
    suspend fun bindVehicle(): NetResult<Unit>

    @GET("driver/gateway")
    suspend fun gateway(): NetResult<Unit>

    /** 需要有效 token 的接口，token 失效时后端返回 returnCode 502 */
    @GET("driver/task/list")
    suspend fun taskList(): NetResult<TaskPage>

    /** 发到另一个后端，地址在 NetClient 配置里用 domain("pay", ...) 指定 */
    @Domain("pay")
    @GET("order/list")
    suspend fun payOrders(): NetResult<String>

    /** 慢接口单独设置读取超时；重试只会让用户多等几轮，所以关掉 */
    @Timeout(read = 1)
    @Retry(times = 0)
    @GET("driver/report/export")
    suspend fun exportReport(): NetResult<String>

    /** GET 按全局配置 retry { maxRetries = 2 } 自动重试 */
    @GET("driver/notice/list")
    suspend fun noticeList(): NetResult<String>

    /** POST 默认不重试，避免重复下单 */
    @POST("driver/order/submit")
    suspend fun submitOrder(@Body body: Map<String, Any>): NetResult<String>

    /** 上报位置重复提交没有副作用，用 @Retry 开启重试 */
    @Retry
    @POST("driver/location/report")
    suspend fun reportLocation(@Body body: Map<String, Any>): NetResult<String>
}

data class TaskPage(val usedToken: String, val tasks: List<String>)

data class LoginResult(val id: Int, val token: String)

data class TokenBean(val token: String)

/** 登录和刷新接口不带 token，也不做失效判断 */
@NoAuth
@JvmSuppressWildcards
interface AuthApi {

    @POST("driver/sms/login")
    suspend fun login(@Body body: Map<String, Any>): NetResult<LoginResult>

    /** 在 AuthHandler.refreshToken() 里同步调用，所以返回 Call 而不是 suspend */
    @POST("driver/token/refresh")
    fun refresh(@Body body: Map<String, Any>): Call<NetResult<TokenBean>>
}
