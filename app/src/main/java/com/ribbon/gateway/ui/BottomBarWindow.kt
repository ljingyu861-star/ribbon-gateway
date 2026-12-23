package com.ribbon.gateway.ui

/**
 * 底栏窗口规则（纯逻辑，可单独检查）。
 *
 * 底栏固定 5 个槽位；页面多于 5 个时，滑到后面的页面底栏窗口跟着往后挪，
 * 最后一个页面靠左右滑动到达，不占底栏常驻位置。
 */
/** 底栏窗口规则。 */
object BottomBarWindow {
    const val SLOTS = 5

    /** 底栏从第几个 tab 开始显示：能放下当前页的最小窗口起点。 */
    fun startOf(page: Int, pageCount: Int): Int {
        if (pageCount <= SLOTS) return 0
        return (page - SLOTS + 1).coerceIn(0, pageCount - SLOTS)
    }

    /** 页面在底栏上的槽位；不在窗口内返回 -1。 */
    fun slotOf(page: Int, windowStart: Int): Int {
        val slot = page - windowStart
        return if (slot in 0 until SLOTS) slot else -1
    }

    fun hasMore(pageCount: Int, windowStart: Int): Boolean = windowStart + SLOTS < pageCount

    /**
     * 底栏拖动松手时该切到哪一页。
     *
     * 拖到最右槽位且后面还有页面 → 切到**窗口外的下一页**（窗口跟着后移，那个页面的
     * tab 就显示出来了）。注意不是「当前页的下一页」：从第 1 页拖到最右应该到第 6 页，
     * 不是第 2 页。
     */
    fun dropTarget(slot: Int, pageCount: Int, windowStart: Int): Int {
        if (slot == SLOTS - 1 && hasMore(pageCount, windowStart)) {
            return (windowStart + SLOTS).coerceAtMost(pageCount - 1)
        }
        return (slot + windowStart).coerceIn(0, pageCount - 1)
    }
}
