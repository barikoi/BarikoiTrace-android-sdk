package com.barikoi.barikoitrace.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundServiceStartupTest {
    private val startup = ForegroundServiceStartup()

    @Test
    fun stopDuringStartupWaitsForPromotion() {
        startup.requestStart {}
        var stopped = false
        startup.requestStop { stopped = true }

        assertFalse(stopped)
        assertTrue(startup.onPromoted { stopped = true })
        assertTrue(stopped)
    }

    @Test
    fun laterStartSupersedesDeferredStop() {
        startup.requestStart {}
        startup.requestStop { error("Stop must wait for promotion") }
        startup.requestStart { error("A start is already pending") }

        assertFalse(startup.onPromoted { error("Tracking was requested again") })
    }

    @Test
    fun stopAfterPromotionRunsImmediately() {
        startup.requestStart {}
        assertFalse(startup.onPromoted { error("No stop requested") })
        var stopped = false
        startup.requestStop { stopped = true }

        assertTrue(stopped)
    }

    @Test
    fun failedLaunchReleasesPendingStart() {
        assertThrows(IllegalStateException::class.java) {
            startup.requestStart { error("Android rejected the start") }
        }

        var stopped = false
        startup.requestStop { stopped = true }
        assertTrue(stopped)
    }

    @Test
    fun failedPromotionClearsPendingStopBeforeRetry() {
        startup.requestStart {}
        startup.requestStop { error("Stop must wait for promotion") }
        var stopped = false
        startup.onPromotionFailed { stopped = true }
        assertTrue(stopped)

        var restarted = false
        startup.requestStart { restarted = true }
        assertTrue(restarted)
        assertFalse(startup.onPromoted { error("Do not replay the previous stop") })
    }
}
