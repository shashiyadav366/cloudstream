package com.lagradost.cloudstream3.ui.browser

import com.lagradost.cloudstream3.utils.extractorApis
import java.net.URI

object HostedLinkResolver {
    private val genericHosts = setOf(
        "vimeo.com", "dailymotion.com", "twitch.tv", "rumble.com", "odysee.com",
        "streamable.com", "bilibili.com", "facebook.com", "instagram.com", "tiktok.com",
        "twitter.com", "x.com"
    )

    private val fileHostTokens = listOf(
        "mixdrop", "rapidgator", "trbt", "vikingfile", "1fichier", "dailyuploads", "gofile",
        "gdirect", "g-direct", "fast-dl.one", "vgmlinks", "drive.google.com", "docs.google.com",
        "r2.dev", "hubcloud", "hubdrive", "hubcdn", "instant", "mediator", "fsl", "pixelserver",
        "111477", "gdflix", "slowcloud", "drivenext", "buzzdownload", "10gbps",
        "sendspace", "katfile", "turbobit", "hitfile", "keep2share", "nitroflare",
        "uploaded", "filefactory", "depositfiles", "filejoker", "uptobox", "uploadhaven",
        "sendcm", "4shared", "mega.nz", "dropbox", "workupload", "filerio", "bayfiles",
        "movielinkbd", "movielink.tv", "freshlink", "streamtape", "vcloud", "v-drive",
        "vegadrive", "filepress", "filebee", "lulustream", "luluvdo", "luluvdoo",
        "luluvid", "luluvido", "luluvids", "lulu.st", "lulust.com", "lplaygo", "streamhihi",
        "d00ds.site", "cdntelly", "morencius", "dood", "doodcdn", "dooodster", "d0o0d", "do0od",
        "ds2play", "ds2video", "dsvplay", "d-s.io", "myvidplay", "vidply",
        "playmogo", "all3do", "do7go", "doply"
    )

    private val directMediaExtensions = setOf(
        "mp4", "m4v", "mkv", "webm", "avi", "mov", "mpg", "mpeg",
        "ts", "m2ts", "mts", "mpegts", "m3u8", "m3u", "mpd",
    )

    /**
     * Analytics/beacon paths on otherwise valid hosted-media domains. Facebook's `/tr/` pixel is
     * requested on almost every page and is never a playable video, so it must not show up in the
     * browser's media detector.
     */
    private val trackingPathPrefixes = listOf(
        "/tr", "/track", "/pixel", "/beacon", "/analytics",
        "/collect", "/pageview", "/telemetry", "/stats",
    )

    // MovieLink's bare HLS/MP4 endpoints have no file extension. They are streams, not share
    // pages, and must stay on the browser's direct-playback path (with the page's headers).
    private val directStreamPaths = listOf(
        "watch.movielink.tv" to "/m/",
        "fsl.movielink.tv" to "/p/",
    )

    /** True for URLs that already point at a playable file rather than a hosted share page. */
    fun isDirectStreamUrl(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase()?.removePrefix("www.")?.trimEnd('.') ?: return false
        val path = uri.path.orEmpty().lowercase()
        if (directStreamPaths.any { (streamHost, prefix) ->
                host == streamHost && path.startsWith(prefix)
            }
        ) return true
        val extension = path.trimEnd('/').substringAfterLast('/', "").substringAfterLast('.', "")
        return extension in directMediaExtensions
    }

    fun youtubeId(url: String): String? = Regex(
        "(?:youtu\\.be/|youtube(?:-nocookie)?\\.com/(?:.*v=|v/|u/\\w/|embed/|shorts/|live/))([\\w-]{11})",
        RegexOption.IGNORE_CASE,
    ).find(url)?.groupValues?.getOrNull(1)

    /** True when a registered CloudStream extractor owns this host, including its subdomains. */
    private fun isRegisteredExtractorHost(host: String): Boolean {
        val normalized = host.lowercase().removePrefix("www.").trimEnd('.')
        if (normalized.isBlank()) return false
        // Plugin installs/uninstalls mutate this list on another thread while WebView workers
        // sniff requests. The list iterator is not synchronized, so hold the lock for the scan.
        return extractorApis.withLock {
            extractorApis.any { api ->
                val mainHost = runCatching { URI(api.mainUrl).host }
                    .getOrNull()
                    ?.lowercase()
                    ?.removePrefix("www.")
                    ?.trimEnd('.')
                !mainHost.isNullOrBlank() &&
                    (normalized == mainHost || normalized.endsWith(".$mainHost"))
            }
        }
    }

    fun isHostedMediaUrl(rawUrl: String): Boolean {
        if (isDirectStreamUrl(rawUrl)) return false
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase()?.removePrefix("www.")?.trimEnd('.') ?: return false
        val path = uri.path.orEmpty().lowercase()
        val query = uri.query.orEmpty().lowercase()
        // Beacons like facebook.com/tr/ are not share pages, even though their host is valid.
        if (trackingPathPrefixes.any { prefix ->
                path == prefix || path.startsWith("$prefix/")
            }
        ) return false
        if (fileHostTokens.any(host::contains)) return true
        if (isRegisteredExtractorHost(host)) return true
        return when (host) {
            "youtu.be" -> path.trim('/').isNotBlank()
            "youtube.com", "youtube-nocookie.com", "m.youtube.com", "music.youtube.com" ->
                youtubeId(rawUrl) != null
            "vimeo.com" -> path.trim('/').firstOrNull()?.isDigit() == true || path.startsWith("/video/")
            "player.vimeo.com" -> path.startsWith("/video/")
            "dailymotion.com" -> path.startsWith("/video/") || Regex("(?:^|&)video=[\\w]+").containsMatchIn(query)
            "twitch.tv" -> path.trim('/').isNotBlank()
            else -> host in genericHosts && path.trim('/').isNotBlank()
        }
    }

    fun thumbnailFor(url: String): String? =
        youtubeId(url)?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }

    fun displayNameFor(url: String): String? = youtubeId(url)?.let { "YouTube: $it" }
}
