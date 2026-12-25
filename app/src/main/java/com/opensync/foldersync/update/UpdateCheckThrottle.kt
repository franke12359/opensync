package com.opensync.foldersync.update

internal class UpdateCheckThrottle(private val intervalMillis: Long) {
    private var lastCheckAt: Long? = null

    fun tryAcquire(nowElapsedRealtime: Long): Boolean {
        val last = lastCheckAt
        if (last != null && nowElapsedRealtime - last < intervalMillis) return false
        lastCheckAt = nowElapsedRealtime
        return true
    }
}