package com.opensync.foldersync.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckThrottleTest {

    @Test
    fun allowsFirstCheckAndBlocksFurtherChecksUntilOneDayHasPassed() {
        val oneDayMillis = 24 * 60 * 60 * 1000L
        val throttle = UpdateCheckThrottle(oneDayMillis)

        assertTrue(throttle.tryAcquire(0L))
        assertFalse(throttle.tryAcquire(oneDayMillis - 1L))
        assertTrue(throttle.tryAcquire(oneDayMillis))
    }

    @Test
    fun blockedChecksDoNotExtendTheInterval() {
        val oneDayMillis = 24 * 60 * 60 * 1000L
        val throttle = UpdateCheckThrottle(oneDayMillis)

        assertTrue(throttle.tryAcquire(1_000L))
        assertFalse(throttle.tryAcquire(oneDayMillis))
        assertTrue(throttle.tryAcquire(oneDayMillis + 1_000L))
    }
}