package com.lagradost.cloudstream3.ui.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.Locale
import kotlin.math.min

/**
 * Rewrites bounded HTTP range requests to open-ended ones.
 *
 * Some Cloudflare workers advertise `Accept-Ranges: bytes` and accept `bytes=<start>-`, but
 * reject bounded ranges such as `bytes=0-65535` with `404 File Not Found`. Media3's HTTP data
 * sources add a bounded header whenever a [DataSpec] has a finite length, so playback fails on
 * those hosts even though the same file plays where bounded ranges are supported.
 *
 * This wrapper only changes the wire request. It still exposes exactly the number of bytes the
 * caller asked for, then stops reading and lets the caller close the connection.
 */
@OptIn(UnstableApi::class)
internal class OpenEndedRangeDataSource(private val delegate: DataSource) : DataSource {
    private var remaining: Long = LENGTH_UNSET
    private var opened = false

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        delegate.close()
        val isHttp = dataSpec.uri.scheme?.equals("http", ignoreCase = true) == true ||
            dataSpec.uri.scheme?.equals("https", ignoreCase = true) == true
        val bounded = isHttp && dataSpec.length != LENGTH_UNSET && dataSpec.length >= 0L
        // MovieLinkBD's HLS worker and MovieLink/FSL only serve the exact byte ranges advertised
        // in their playlists. An open-ended or missing Range gets 500/416, so finite DataSpecs
        // for these hosts must keep their original bounded request.
        val host = dataSpec.uri.host?.lowercase(Locale.ROOT).orEmpty()
        val exactRangesRequired = bounded && requiresExactRange(host)

        remaining = if (bounded) dataSpec.length else LENGTH_UNSET
        val upstreamSpec = if (bounded && !exactRangesRequired) {
            val headers = LinkedHashMap(dataSpec.httpRequestHeaders)
            // Keep a suffix range (bytes=-N) at position 0: it cannot be expressed as an
            // open-ended range from a known start. All other Range headers are replaced.
            val suffixRange = headers.entries.firstOrNull { it.key.equals("Range", true) }?.value
                ?.takeIf { dataSpec.position == 0L && SUFFIX_RANGE.matches(it.trim()) }
            headers.keys.removeAll { it.equals("Range", ignoreCase = true) }
            if (suffixRange != null) headers["Range"] = suffixRange
            // With an unset length, both OkHttpDataSource and CronetDataSource generate an
            // open-ended bytes=<position>- header themselves, so no header is added here.
            // The original length is enforced in read() instead.
            dataSpec.buildUpon()
                .setLength(LENGTH_UNSET)
                .setHttpRequestHeaders(headers)
                .build()
        } else {
            dataSpec
        }

        val upstreamLength = delegate.open(upstreamSpec)
        opened = true
        return when {
            !bounded -> upstreamLength
            upstreamLength == LENGTH_UNSET -> remaining
            else -> min(upstreamLength, remaining)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!opened) return C.RESULT_END_OF_INPUT
        val allowed = if (remaining == LENGTH_UNSET) {
            length
        } else {
            min(length.toLong(), remaining).toInt()
        }
        if (allowed <= 0) return C.RESULT_END_OF_INPUT
        val read = delegate.read(buffer, offset, allowed)
        if (read > 0 && remaining != LENGTH_UNSET) remaining -= read.toLong()
        return read
    }

    override fun getUri(): Uri? = delegate.getUri()

    override fun getResponseHeaders(): Map<String, List<String>> = delegate.getResponseHeaders()

    @Throws(IOException::class)
    override fun close() {
        opened = false
        remaining = LENGTH_UNSET
        delegate.close()
    }

    internal class Factory(private val delegate: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = OpenEndedRangeDataSource(delegate.createDataSource())
    }

    private companion object {
        /** CDNs that reject open-ended ranges and require the playlist's exact byte range. */
        val EXACT_RANGE_HOSTS = setOf("watch.movielink.tv", "fsl.movielink.tv")

        /**
         * MovieLinkBD changes its site TLD and worker subdomain, but the worker keeps `mlbd`
         * in the hostname (`mlbd-hls-nbd.edge-*.workers.dev`). Its `/s/` byte-range slices
         * reject range-less requests with 416, and an open-ended range returns the rest of
         * the multi-GB file instead of the playlist's exact slice.
         */
        fun requiresExactRange(host: String): Boolean =
            host in EXACT_RANGE_HOSTS ||
                host == "mlbd-hls.fsldownload-worker.workers.dev" ||
                (host.contains("mlbd", ignoreCase = true) &&
                    host.endsWith(".workers.dev"))

        /** [C.LENGTH_UNSET] is an Int in Media3, while DataSpec.length is a Long. */
        val LENGTH_UNSET = C.LENGTH_UNSET.toLong()
        val SUFFIX_RANGE = Regex("""bytes=-\d+""")
    }
}
