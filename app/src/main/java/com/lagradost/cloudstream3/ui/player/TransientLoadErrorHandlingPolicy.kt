package com.lagradost.cloudstream3.ui.player

import androidx.media3.common.C
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * Retries transient HLS/DASH manifest and segment failures with bounded exponential
 * backoff before surfacing them to the player. Non-transient failures delegate to
 * [DefaultLoadErrorHandlingPolicy].
 */
class TransientLoadErrorHandlingPolicy(
    private val minLoadableRetryCount: Int = DEFAULT_MIN_LOADABLE_RETRY_COUNT,
) : DefaultLoadErrorHandlingPolicy(minLoadableRetryCount) {

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val exception = loadErrorInfo.exception
        if (!isTransient(exception)) {
            return super.getRetryDelayMsFor(loadErrorInfo)
        }

        val attempt = (loadErrorInfo.errorCount - 1).coerceAtLeast(0)
        if (attempt >= MAX_TRANSIENT_RETRIES) {
            return C.TIME_UNSET
        }

        val shift = attempt.coerceAtMost(MAX_BACKOFF_SHIFT)
        val delay = (BASE_DELAY_MS * (1L shl shift)).coerceAtMost(MAX_DELAY_MS)
        return delay
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int {
        return minLoadableRetryCount
    }

    private fun isTransient(error: IOException): Boolean {
        if (error is HttpDataSource.InvalidResponseCodeException) {
            val code = error.responseCode
            return code == 408 || code == 429 || code in 500..599
        }

        if (error is SocketTimeoutException || error is InterruptedIOException) {
            return true
        }

        // Generic IO failures (connection reset, DNS hiccups, broken pipe, etc.).
        // Exclude clear HTTP 4xx client errors that arrived wrapped differently.
        val cause = error.cause
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            val code = cause.responseCode
            return code == 408 || code == 429 || code in 500..599
        }

        return error is IOException
    }

    companion object {
        private const val MAX_TRANSIENT_RETRIES = 4
        private const val BASE_DELAY_MS = 1_000L
        private const val MAX_DELAY_MS = 8_000L
        private const val MAX_BACKOFF_SHIFT = 3
    }
}
