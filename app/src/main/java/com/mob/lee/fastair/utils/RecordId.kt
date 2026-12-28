package com.mob.lee.fastair.utils

/**
 * 为分享/接收记录生成单调递增的本地历史主键，避免同一毫秒内多条记录
 * 使用相同时间戳导致 Room REPLACE 互相覆盖。
 */
object RecordId {
    private var last = 0L

    @Synchronized
    fun next(): Long {
        val now = System.currentTimeMillis()
        last = if (now > last) now else last + 1
        return last
    }
}
