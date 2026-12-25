package com.opensync.foldersync.update

internal class UpdateCheckThrottle(private val intervalMillis: Long) {
    private var lastCheckAt: Long? = null

    /** Provides the try acquire result required by the update check throttle component. */
    fun tryAcquire(nowElapsedRealtime: Long): Boolean {
        val last = lastCheckAt
        if (last != null && nowElapsedRealtime - last < intervalMillis) return false
        lastCheckAt = nowElapsedRealtime
        return true
    }
}
