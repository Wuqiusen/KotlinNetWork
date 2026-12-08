package com.huson.network.result

import com.google.gson.annotations.SerializedName

/**
 * 分页数据，对应后端 `returnData = {current, list, total}`。
 *
 * ```
 * @POST("driver/plan/list") suspend fun planList(@Body body: Map<String, Any>): NetResult<PageData<PlanItem>>
 * ```
 * returnData 为 null 时框架会给一个空的 PageData，不会走失败。
 */
data class PageData<T>(
    /** 当前页码 */
    val current: Int = 1,
    /** 总条数，后端没给时为 0 */
    val total: Int = 0,
    // Gson 会把 JSON 里的 null 直接写进字段，绕过 Kotlin 的非空检查，所以原始字段声明为可空
    @field:SerializedName("list") private val rawList: List<T>? = null,
) {
    /** 当前页数据，后端返回 null 时为空列表 */
    val list: List<T> get() = rawList.orEmpty()

    /**
     * 是否还有下一页。本页条数不足 [pageSize]，或已加载条数达到 [total]，都视为没有了。
     */
    fun hasMore(pageSize: Int): Boolean {
        if (list.size < pageSize) return false
        return total <= 0 || current.toLong() * pageSize < total
    }
}
