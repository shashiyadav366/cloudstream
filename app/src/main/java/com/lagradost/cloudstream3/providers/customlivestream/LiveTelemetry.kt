package com.lagradost.cloudstream3.providers.customlivestream

import android.util.Log

/** Metadata-only telemetry. Never pass cookies, tokens, stream URLs, or playlist URLs here. */
object LiveTelemetry {
    private const val TAG = "LiveTelemetry"

    fun record(event: String, vararg fields: String) {
        val detail = fields.joinToString(" ")
        Log.i(TAG, if (detail.isBlank()) event else "$event $detail")
    }

    fun elapsed(start: Long): Long = System.currentTimeMillis() - start
}
