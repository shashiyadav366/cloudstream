package com.lagradost.cloudstream3.ui.player

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight in-memory playback telemetry. Counters are process-local and only logged
 * at debug/info level; no URLs, tokens, headers, or other secrets are recorded.
 */
object PlaybackTelemetry {
    private val renewalAttempts = AtomicInteger(0)
    private val inPlaceSwaps = AtomicInteger(0)
    private val reloads = AtomicInteger(0)
    private val prepareRetries = AtomicInteger(0)
    private val fatalPlayerErrors = AtomicInteger(0)
    private val fatalErrorsByCategory = ConcurrentHashMap<String, AtomicInteger>()

    fun recordRenewalAttempt() {
        renewalAttempts.incrementAndGet()
    }

    fun recordInPlaceSwap() {
        inPlaceSwaps.incrementAndGet()
    }

    fun recordReload() {
        reloads.incrementAndGet()
    }

    fun recordPrepareRetry() {
        prepareRetries.incrementAndGet()
    }

    fun recordFatalPlayerError(category: String) {
        fatalPlayerErrors.incrementAndGet()
        fatalErrorsByCategory.getOrPut(category) { AtomicInteger(0) }.incrementAndGet()
    }

    fun snapshot(): Map<String, Any> {
        val categories = fatalErrorsByCategory.entries
            .sortedBy { it.key }
            .associate { it.key to it.value.get() }
        return linkedMapOf(
            "renewalAttempts" to renewalAttempts.get(),
            "inPlaceSwaps" to inPlaceSwaps.get(),
            "reloads" to reloads.get(),
            "prepareRetries" to prepareRetries.get(),
            "fatalPlayerErrors" to fatalPlayerErrors.get(),
            "fatalErrorCategories" to categories,
        )
    }

    fun summary(): String = snapshot().toString()

    fun logSummary(tag: String, info: Boolean = true) {
        val message = "playback telemetry ${summary()}"
        if (info) {
            Log.i(tag, message)
        } else {
            Log.d(tag, message)
        }
    }
}
