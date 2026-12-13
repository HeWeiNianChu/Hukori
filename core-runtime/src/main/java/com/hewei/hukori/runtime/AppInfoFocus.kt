package com.hewei.hukori.runtime

/** Snapshot of the actual framework focus bit, not task recency or list position. */
data class AppInfoFocusedTask(val userId: Int, val displayId: Int, val packageName: String?, val focused: Boolean,
    val activityName: String? = null)
data class AppInfoFocusedActivity(val packageName: String, val activityName: String?)

object AppInfoFocus {
    fun packageName(rows: List<AppInfoFocusedTask>, userId: Int, displayId: Int): String? =
        activity(rows, userId, displayId)?.packageName
    fun activity(rows: List<AppInfoFocusedTask>, userId: Int, displayId: Int): AppInfoFocusedActivity? {
        require(rows.size < 128) { "前台任务读取超过预算，无法确认完整性" }
        val focused = rows.filter { it.displayId == displayId && it.focused }
        check(focused.size <= 1) { "显示屏存在多个焦点任务，不能任取列表第一项" }
        val row = focused.singleOrNull()?.takeIf { it.userId == userId } ?: return null
        return row.packageName?.let { AppInfoFocusedActivity(it, row.activityName) }
    }
}
