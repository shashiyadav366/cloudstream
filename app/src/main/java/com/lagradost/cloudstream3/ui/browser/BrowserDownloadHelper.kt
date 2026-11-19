package com.lagradost.cloudstream3.ui.browser

import android.app.Activity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.STANDALONE_MEDIA_API_NAME
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.LinkBlocker
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink

/** Sends browser media into CloudStream's existing download queue and file storage. */
object BrowserDownloadHelper {
    fun download(activity: Activity, media: DetectedMedia, pageTitle: String = ""): Boolean {
        if (LinkBlocker.isBlocked(media.url)) {
            showToast(activity, R.string.browser_link_blocked)
            return false
        }
        if (media.kind == MediaKind.DASH) {
            showToast(activity, R.string.browser_download_dash_unsupported)
            return false
        }
        if (!MediaSniffer.isHttpUrl(media.url)) return false

        val id = media.url.hashCode()
        val name = pageTitle.trim()
            .ifBlank { media.name?.substringBefore('?')?.trim().orEmpty() }
            .ifBlank { BrowserUrls.displayHost(media.url) }
        val tvType = if (media.kind == MediaKind.AUDIO) TvType.Music else TvType.Movie

        ioSafe {
            val headers = media.headers.toMutableMap()
            if (!headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
                headers["User-Agent"] = USER_AGENT
            }
            media.pageUrl?.takeIf { it.isNotBlank() }?.let { referer ->
                if (!headers.keys.any { it.equals("Referer", ignoreCase = true) }) {
                    headers["Referer"] = referer
                }
            }

            val link = newExtractorLink(
                source = "CloudStream Browser",
                name = name,
                url = media.url,
                type = when (media.kind) {
                    MediaKind.HLS -> ExtractorLinkType.M3U8
                    else -> ExtractorLinkType.VIDEO
                },
            ) {
                this.headers = headers
                this.referer = media.pageUrl.orEmpty()
                this.quality = getQualityFromName(media.quality)
            }

            val episode = ResultEpisode(
                headerName = name,
                name = name,
                poster = null,
                episode = 0,
                seasonIndex = null,
                season = null,
                data = media.url,
                apiName = STANDALONE_MEDIA_API_NAME,
                id = id,
                index = 0,
                position = 0L,
                duration = 0L,
                score = null,
                description = null,
                isFiller = false,
                tvType = tvType,
                parentId = id,
                videoWatchState = VideoWatchState.None,
            )
            val item = DownloadObjects.DownloadQueueItem(
                episode = episode,
                isMovie = tvType != TvType.Music,
                resultName = name,
                resultType = tvType,
                resultPoster = null,
                apiName = STANDALONE_MEDIA_API_NAME,
                resultId = id,
                resultUrl = media.pageUrl ?: media.url,
                links = listOf(link),
                subs = emptyList(),
            )

            main {
                DownloadQueueManager.addToQueue(item.toWrapper())
                showToast(activity, R.string.download_started)
            }
        }
        return true
    }
}
