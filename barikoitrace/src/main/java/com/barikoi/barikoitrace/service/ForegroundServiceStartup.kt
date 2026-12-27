package com.barikoi.barikoitrace.service

/** Coordinates start and stop requests across the manager and service callbacks. */
internal class ForegroundServiceStartup {
    private var startPending = false
    private var stopRequested = false

    @Synchronized
    fun requestStart(start: () -> Unit) {
        stopRequested = false
        if (startPending) return
        startPending = true
        try {
            start()
        } catch (failure: RuntimeException) {
            startPending = false
            throw failure
        }
    }

    @Synchronized
    fun requestStop(stop: () -> Unit) {
        if (startPending) {
            stopRequested = true
        } else {
            stop()
        }
    }

    @Synchronized
    fun onPromoted(stop: () -> Unit): Boolean {
        val shouldStop = stopRequested
        clearPendingRequest()
        if (shouldStop) stop()
        return shouldStop
    }

    @Synchronized
    fun onPromotionFailed(stop: () -> Unit) {
        clearPendingRequest()
        stop()
    }

    private fun clearPendingRequest() {
        startPending = false
        stopRequested = false
    }
}
