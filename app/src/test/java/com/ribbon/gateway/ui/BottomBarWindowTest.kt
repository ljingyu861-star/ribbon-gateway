package com.ribbon.gateway.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 底栏「窗口」规则：底栏固定 5 个槽位，页面多于 5 个时，滑到后面的页面
 * 底栏窗口跟着往后挪。纯逻辑，CI 直接执行。
 */
class BottomBarWindowTest {

    @Test
    fun `页面不超过 5 个：窗口始终从头开始`() {
        for (page in 0..4) assertEquals(0, BottomBarWindow.startOf(page, pageCount = 5))
        for (page in 0..3) assertEquals(0, BottomBarWindow.startOf(page, pageCount = 4))
    }

    @Test
    fun `6 个页面：前 5 页窗口在 0，第 6 页窗口挪到 1`() {
        assertEquals(0, BottomBarWindow.startOf(0, 6))
        assertEquals(0, BottomBarWindow.startOf(4, 6))
        assertEquals(1, BottomBarWindow.startOf(5, 6))
    }

    @Test
    fun `页面再多也只挪到能放下当前页的最小窗口`() {
        // 8 个页面：第 7 页（index 6）需要窗口从 2 开始才能放下（2..6）
        assertEquals(2, BottomBarWindow.startOf(6, 8))
        assertEquals(3, BottomBarWindow.startOf(7, 8))
    }

    @Test
    fun `页面在窗口里时窗口不乱跳`() {
        // 8 个页面，第 5 页（index 4）在窗口 0..4 和 1..5 都能放下，取最小窗口 0
        assertEquals(0, BottomBarWindow.startOf(4, 8))
    }

    @Test
    fun `底栏上某个页面显示在第几个槽位`() {
        assertEquals(0, BottomBarWindow.slotOf(page = 0, windowStart = 0))
        assertEquals(4, BottomBarWindow.slotOf(page = 4, windowStart = 0))
        assertEquals(4, BottomBarWindow.slotOf(page = 5, windowStart = 1))
    }

    @Test
    fun `底栏拖到最右槽位且后面还有页：切到窗口外的下一页`() {
        // 6 页、窗口在 0：无论当前在哪一页，拖到最右松手都是第 6 页
        assertEquals(5, BottomBarWindow.dropTarget(slot = 4, pageCount = 6, windowStart = 0))
        // 从控制台拖到最右也是第 6 页，不是第 2 页
        assertEquals(5, BottomBarWindow.dropTarget(slot = 4, pageCount = 6, windowStart = 0))
    }

    @Test
    fun `底栏拖到中间槽位：切到对应页（含窗口偏移）`() {
        assertEquals(2, BottomBarWindow.dropTarget(slot = 2, pageCount = 6, windowStart = 0))
        // 窗口在 1 时，槽位 2 对应第 3 页
        assertEquals(3, BottomBarWindow.dropTarget(slot = 2, pageCount = 6, windowStart = 1))
    }

    @Test
    fun `已经是最后一页时拖到最右不再往后`() {
        assertEquals(5, BottomBarWindow.dropTarget(slot = 4, pageCount = 6, windowStart = 1))
    }

    @Test
    fun `右侧是否还有下一页（用来画「更多」提示）`() {
        assertEquals(true, BottomBarWindow.hasMore(pageCount = 6, windowStart = 0))
        assertEquals(false, BottomBarWindow.hasMore(pageCount = 6, windowStart = 1))
        assertEquals(false, BottomBarWindow.hasMore(pageCount = 5, windowStart = 0))
    }
}
