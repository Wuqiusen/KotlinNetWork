package com.huson.network

import com.huson.network.result.PageData
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageDataTest {

    private fun page(current: Int, size: Int, total: Int) = PageData(current, total, List(size) { it })

    @Test
    fun hasMore_whenPageIsFullAndBelowTotal() {
        assertTrue(page(current = 1, size = 10, total = 25).hasMore(pageSize = 10))
        assertTrue(page(current = 2, size = 10, total = 25).hasMore(pageSize = 10))
    }

    @Test
    fun noMore_whenPageNotFull() {
        assertFalse(page(current = 3, size = 5, total = 25).hasMore(pageSize = 10))
    }

    @Test
    fun noMore_whenTotalReached() {
        assertFalse(page(current = 2, size = 10, total = 20).hasMore(pageSize = 10))
    }

    @Test
    fun unknownTotal_reliesOnPageSize() {
        assertTrue(page(current = 5, size = 10, total = 0).hasMore(pageSize = 10))
    }
}
