package com.lagradost.cloudstream3.ui.browser

import android.net.Uri
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

enum class MediaKind {
    HLS,
    DASH,
    MPEGTS,
    MP4,
    MKV,
    WEBM,
    VIDEO,
    AUDIO,
}

/** DRM schemes that CloudStream's player can already decrypt. */
@Serializable
enum class DrmScheme {
    WIDEVINE,
    PLAYREADY,
    CLEARKEY,
}

data class DetectedMedia(
    val url: String,
    val kind: MediaKind,
    val pageUrl: String? = null,
    val name: String? = null,
    val detectedAt: Long = System.currentTimeMillis(),
    /** Best-effort label from the URL; never presented as guaranteed metadata. */
    val quality: String? = null,
    /** Headers the WebView already used for this URL, handed to the native player only. */
    val headers: Map<String, String> = emptyMap(),
    /** Optional ClearKey material in `kid:key` form, discovered from the site's player config. */
    val drmKey: String? = null,
    /** Widevine/PlayReady/ClearKey scheme reported by the page, manifest or license request. */
    val drmScheme: DrmScheme? = null,
    /** Widevine/PlayReady license endpoint captured from the page that owns this stream. */
    val drmLicenseUrl: String? = null,
    /** Headers used by that license request; also needed when replaying from Continue Watching. */
    val drmLicenseHeaders: Map<String, String> = emptyMap(),
    /** Feed alternates stay available but never outrank the stream the user selected. */
    val isFallback: Boolean = false,
    /** Page-reported playback time; used to gate autoplay without confusing discovery time. */
    val playbackAt: Long = 0L,
    /** Page image (og:image/twitter:image/video poster) used on Continue Watching cards. */
    val thumbnailUrl: String? = null,
    /** Hosted page/embed resolved by CloudStream extractors instead of played as a raw file. */
    val hosted: Boolean = false,
    /** Seconds reported by the page's video element; used to hide short ad clips from the list. */
    val durationSeconds: Double = 0.0,
)

data class MediaCandidate(
    val url: String,
    val contentType: String? = null,
    val drmKey: String? = null,
    val drmScheme: DrmScheme? = null,
    val license: String? = null,
    val isFallback: Boolean = false,
    /** The page's media element for this URL was actually playing at snapshot time. */
    val playing: Boolean = false,
    /** Seconds reported by the page's media element; 0 when unknown or live. */
    val durationSeconds: Double = 0.0,
)

/**
 * A separate audio rendition that belongs to a video stream.
 *
 * Many sites hand HLS/DASH video and audio to the WebView as two unrelated requests. The video
 * playlist is a complete-looking stream on its own, so handing only that URL to CloudStream's
 * player produces silent video. These are attached to the video as ExtractorLink.audioTracks
 * instead of being offered as separate Play cards.
 */
@Serializable
data class CompanionAudio(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
)

data class MediaSnapshot(
    val pageUrl: String?,
    val media: List<MediaCandidate>,
    val links: List<String> = emptyList(),
    val playbackActive: Boolean = false,
    val playbackAt: Long = 0L,
    /** Page-level DRM server, e.g. Shaka's `drm.servers['com.widevine.alpha']`. */
    val license: String? = null,
    /** Page-level DRM scheme captured alongside the server from player configs. */
    val drmScheme: DrmScheme? = null,
    /** Best page image for Continue Watching cards, captured from metadata or video poster. */
    val thumbnailUrl: String? = null,
) {
    val mediaUrls: List<String> get() = media.map { it.url }
}

/**
 * Finds playable media URLs in network requests and in the page DOM.
 *
 * Only URLs the site already handed to the WebView are reported. DRM protected streams,
 * blob:/MSE sources and segmented-only playback cannot be exported to an external player without
 * site specific logic, so they are intentionally not reported as playable.
 */
object MediaSniffer {

    private val videoExtensions = setOf(
        "mp4", "m4v", "mp4v", "webm", "mkv", "mk3d", "mov", "avi", "flv", "f4v",
        "wmv", "3gp", "3g2", "ogv", "ogg", "mpg", "mpeg", "m2v", "vob", "divx",
        "xvid", "rm", "rmvb", "asf", "ts", "mts", "m2ts", "mpegts",
        "hevc", "h265", "h264"
    )
    private val audioExtensions = setOf(
        "mp3", "mp2", "mpga", "m4a", "m4b", "aac", "ogg", "oga", "opus",
        "flac", "wav", "wma", "aiff", "aif", "amr"
    )
    private val ignoredExtensions = setOf(
        "m4s", "cmfv", "cmfa", "vtt", "srt", "key", "jpg", "jpeg", "png", "gif", "webp", "svg"
    )
    private val volatileQueryParams = setOf(
        "token", "auth", "sig", "signature", "expires", "expiry", "expires_in",
        "t", "ts", "stamp", "nonce", "session",
        // Signed-CDN credentials change on every renewal. They must not split the same manifest
        // into two detections; add() keeps the richer (signed) URL when merging.
        "hdnea", "hdnts", "hmac", "md5", "key-pair-id", "x-amz-signature",
        "policy", "access_token", "accesskeyid", "credential"
    )

    private val signedQueryParams = setOf(
        "hdnea", "hdnts", "signature", "sig", "hmac", "md5", "key-pair-id",
        "token", "auth", "access_token", "x-amz-signature", "policy"
    )
    private val expiryQueryParams = setOf(
        "expires", "expiry", "expire", "exp", "expires_in"
    )

    /** Higher means the URL carries real signed-CDN credentials rather than an unrelated query. */
    private fun signedUrlScore(url: String): Int {
        val rawQuery = runCatching { URI(url).query }.getOrNull().orEmpty()
        if (rawQuery.isBlank()) return 0
        val names = rawQuery.split('&').mapNotNull { part ->
            part.substringBefore('=').takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)
        }
        var value = 0
        if (names.any { it in signedQueryParams }) value += 4
        if (names.any { it in expiryQueryParams }) value += 2
        // An unrelated query string is not credentials; do not prefer it over a bare copy.
        if (value == 0) return 0
        // hdnea/hdnts pack st/exp/hmac into the value; the longer one is the useful token.
        return value + minOf(rawQuery.length, 512) / 128
    }

    /**
     * A page exposes two forms of the same manifest: a bare URL in the DOM and the real signed
     * request in the network trace. Both share a canonical key, so a naive merge can keep the bare
     * copy — that is the "half URL without expiry" users see when they copy a detected link.
     * Always keep the observation that carries the signature/token.
     */
    fun preferCompleteUrl(first: String, second: String): String =
        if (signedUrlScore(second) > signedUrlScore(first)) second else first

    /**
     * Xiaoshenke serves progressive MP4s at /vid/<id>/<quality> (plus /b for backup).
     * IDs can be numeric or hexadecimal strings. The sibling /i URL is a JPEG poster
     * and must never be offered as a video.
     */
    private val xiaoshenkeVideoPath = Regex("""^/vid/[a-z0-9]+/\d+(?:/b)?/?$""")

    /** MovieLinkBD changes its TLD; only `movielinkbd` is stable in the site URL. */
    private fun isMovieLinkBdPage(url: String?): Boolean {
        val value = url?.takeIf(::isHttpUrl).orEmpty()
        val host = runCatching { Uri.parse(value).host }.getOrNull()
            ?.lowercase(Locale.ROOT).orEmpty()
        return host.contains("movielinkbd", ignoreCase = true)
    }

    /** Last MovieLinkBD page seen in this browser, newest first; the domain may have changed. */
    private fun rememberedMovieLinkBdPage(): String? =
        BrowserHistory.getAll().firstOrNull { isMovieLinkBdPage(it.url) }?.url
            ?: BrowserRecentMediaStore.getAll().firstNotNullOfOrNull { item ->
                item.pageUrl?.takeIf(::isMovieLinkBdPage)
            }

    /**
     * MovieLinkBD's worker serves extensionless HLS manifests. It moved from
     * `mlbd-hls.fsldownload-worker.workers.dev/hls/…` to
     * `mlbd-hls-nbd.edge-*.workers.dev/m/…` (master) and `/hly/…` (variants),
     * with segment-slice files under `/s/`. Manifests are served
     * as `image/jpeg`, so the host/path pair — not the Content-Type — is the
     * only reliable identity. Only playlist paths qualify: `/s/` segments are
     * slices, never standalone media.
     */
    fun isMovieLinkBdHlsUrl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        if (host == "mlbd-hls.fsldownload-worker.workers.dev") return true
        val isMlbdWorker = host.endsWith(".workers.dev") &&
            (host.contains("mlbd") || host.endsWith(".fsldownload-worker.workers.dev"))
        return isMlbdWorker &&
            (path.startsWith("/hls/") || path.startsWith("/m/") || path.startsWith("/hly/"))
    }

    /**
     * The HLS worker rejects bare requests. Derive the Referer from the MovieLinkBD page that
     * exposed the stream, including older pages whose TLD has since changed. Never invent a domain
     * and never use an unrelated browser tab as the request identity.
     */
    fun movieLinkBdReferer(url: String, pageUrl: String?): String? {
        if (!isMovieLinkBdHlsUrl(url)) return null
        return pageUrl?.takeIf(::isMovieLinkBdPage)
            ?: rememberedMovieLinkBdPage()
    }

    /** Origin matching the MovieLinkBD referer; some Cloudflare rules require both. */
    fun movieLinkBdOrigin(url: String, pageUrl: String?): String? =
        movieLinkBdReferer(url, pageUrl)?.let { referer ->
            runCatching { Uri.parse(referer) }.getOrNull()?.let { uri ->
                val host = uri.host?.takeIf { it.isNotBlank() } ?: return@let null
                "${uri.scheme ?: "https"}://$host"
            }
        }

    fun detect(
        rawUrl: String?,
        contentType: String? = null,
        pageUrl: String? = null,
        headers: Map<String, String> = emptyMap(),
        drmKey: String? = null,
        drmScheme: DrmScheme? = null,
        licenseUrl: String? = null,
        licenseHeaders: Map<String, String> = emptyMap(),
        thumbnailUrl: String? = null,
    ): DetectedMedia? {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty() || !isHttpUrl(url)) return null

        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        val query = uri.query?.lowercase(Locale.ROOT).orEmpty()
        // Some CDNs (for example abxxx's /get_file/.../video.mp4/) keep a trailing slash after
        // the filename. Reading the extension from the untrimmed path would make that stream
        // look extensionless, so the browser would never offer it to CloudStream's player.
        val extension = path.trimEnd('/').substringAfterLast('/', "").substringAfterLast('.', "")
        if (extension in ignoredExtensions) return null
        if (isIndividualTsSegment(url)) return null

        // An init segment only contains the MP4 `moov` box. ExoPlayer cannot render it without
        // the matching media segments, so offering it as a video produces a black screen.
        if (isInitSegment(url)) return null
        if (isLicenseEndpoint(url)) return null

        val type = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        // Only a URL recognised *solely* as a share/embed page is handed to extractors. A stream
        // identified by MIME type, extension or a known bare endpoint stays on the direct path,
        // even when it happens to live on a file-host domain (e.g. the MovieLink/FSL player).
        var hosted = false
        val kind = when {
            // Audio-only renditions must be recognised before the HLS extension rules: a separate
            // audio playlist is usually a .m3u8 too and must not compete with the video as a Play
            // candidate. It is kept in the full list and later attached as a companion track.
            type.startsWith("audio/") -> MediaKind.AUDIO
            audioOnlyPathPart.containsMatchIn("$path $query") -> MediaKind.AUDIO
            type in hlsMimeTypes -> MediaKind.HLS
            type == "application/dash+xml" -> MediaKind.DASH

            // Manifest paths outrank a generic video/* request type. HLS/DASH loaders in a page
            // often send no Content-Type, and Sec-Fetch-Dest:video then produces a misleading
            // video/mp4 hint. Trusting that hint made signed `.m3u8` URLs play as progressive
            // files and fail with error 3003 (invalid HTTP content type).
            extension == "m3u8" || extension == "m3u" || path.contains(".m3u8") ||
                    query.contains("m3u8") || query.contains("format=m3u8") ||
                    // A raw TS file can live under /hls/. The extension is stronger evidence than
                    // the directory name; treating it as a playlist caused intermittent 3002.
                    (path.contains("/hls/") && !isTsMediaUrl(url)) -> MediaKind.HLS

            extension == "mpd" || path.contains(".mpd") ||
                    query.contains("format=dash") || path.contains("/dash/") -> MediaKind.DASH

            type == "video/mp4" -> MediaKind.MP4
            type == "video/mkv" || type == "video/x-matroska" -> MediaKind.MKV
            type == "video/webm" -> MediaKind.WEBM
            type.startsWith("video/") -> MediaKind.VIDEO

            extension == "mp4" || extension == "m4v" -> MediaKind.MP4
            extension == "mkv" -> MediaKind.MKV
            extension == "ts" || extension == "m2ts" || extension == "mts" ||
                    extension == "mpegts" -> MediaKind.MPEGTS
            extension == "webm" -> MediaKind.WEBM
            extension in videoExtensions -> MediaKind.VIDEO
            extension in audioExtensions -> MediaKind.AUDIO

            path.contains("videoplayback") || query.contains("videoplayback") -> {
                if (audioOnlyQuery(query)) MediaKind.AUDIO else MediaKind.MP4
            }

            // Some players expose extensionless manifests. Recognise the ones we can actually
            // hand to CloudStream's player instead of silently dropping them.
            host == "watch.movielink.tv" && path.startsWith("/m/") -> MediaKind.HLS
            // The new MovieLinkBD worker serves its manifest as image/jpeg under an
            // extensionless /m/ or /hly/ token, so neither MIME nor extension reveals HLS.
            isMovieLinkBdHlsUrl(url) -> MediaKind.HLS
            host == "fsl.movielink.tv" && path.startsWith("/p/") -> MediaKind.MP4
            // Xiaoshenke (used by fullporner and similar tube sites) serves progressive
            // MP4s from extensionless /vid/<id>/<quality> URLs. The iframe's <source> tag
            // normally labels them video/mp4, but accept the CDN path directly too so the
            // stream is still detected when a JS player rewrites that DOM before our snapshot.
            // The /i variant is a JPEG poster, so only exact video paths qualify.
            (host == "xiaoshenke.net" || host.endsWith(".xiaoshenke.net")) &&
                    xiaoshenkeVideoPath.matches(path) -> MediaKind.MP4
            isDirectMediaDownloadHost(url) -> MediaKind.MP4
            // PlayDrive/PA streams seal an HLS master behind a .js CDN path.
            extension == "js" && path.contains("/range/") &&
                    host.contains("furiosamedia") -> MediaKind.HLS
            HostedLinkResolver.isHostedMediaUrl(url) -> {
                hosted = true
                MediaKind.VIDEO
            }
            else -> return null
        }

        val resolvedLicense = licenseUrl?.takeIf(::isHttpUrl)
            ?: listOf("license_url", "licenseUrl", "license", "key_url", "keyUrl")
                .mapNotNull { uri.getQueryParameter(it) }
                .firstOrNull(::isHttpUrl)
        val resolvedScheme = drmScheme
            ?: if (!drmKey.isNullOrBlank()) DrmScheme.CLEARKEY
            else drmSchemeFromText(resolvedLicense)

        return DetectedMedia(
            url = url,
            kind = kind,
            pageUrl = pageUrl,
            name = uri.lastPathSegment?.substringBefore('?')?.takeIf { it.isNotBlank() },
            quality = qualityFrom(url),
            // ExoPlayer and the downloader manage ranges themselves. A Range (or Content-Length)
            // captured from the site's own request can make them replay a bounded range that the
            // CDN rejects, surfacing as an opaque IO error 2000 in the player.
            headers = headers.filterKeys { name ->
                name.lowercase(Locale.ROOT) !in setOf(
                    "range", "content-length", "host", "connection"
                )
            },
            drmKey = drmKey,
            drmScheme = resolvedScheme,
            drmLicenseUrl = resolvedLicense,
            drmLicenseHeaders = if (resolvedLicense == null) emptyMap() else licenseHeaders,
            thumbnailUrl = thumbnailUrl ?: HostedLinkResolver.thumbnailFor(url),
            hosted = hosted,
        )
    }

    fun detectHosted(
        rawUrl: String?,
        pageUrl: String? = null,
        thumbnailUrl: String? = null,
    ): DetectedMedia? {
        val url = rawUrl?.trim().orEmpty()
        if (!isHttpUrl(url) || !HostedLinkResolver.isHostedMediaUrl(url)) return null
        return DetectedMedia(
            url = url,
            kind = MediaKind.VIDEO,
            pageUrl = pageUrl,
            name = HostedLinkResolver.displayNameFor(url),
            thumbnailUrl = thumbnailUrl ?: HostedLinkResolver.thumbnailFor(url),
            hosted = true,
        )
    }

    fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private val tsExtensions = setOf("ts", "m2ts", "mts", "mpegts")

    /** True for URLs whose final path component is a raw MPEG-TS file. */
    fun isTsMediaUrl(url: String): Boolean {
        val path = runCatching { Uri.parse(url).path }.getOrNull()
            ?.lowercase(Locale.ROOT).orEmpty()
        val name = path.trimEnd('/').substringAfterLast('/', "")
        return name.substringAfterLast('.', "") in tsExtensions
    }

    /**
     * HLS playlists split a stream into numbered TS pieces. A bare piece is not a complete video:
     * it either fails with error 3002 or plays only a few seconds. Signed pieces carry CMCD data
     * such as `d=4000` and `nor="segment-9.ts"`, so they are rejected before the player sees them.
     */
    fun isIndividualTsSegment(url: String): Boolean {
        if (!isTsMediaUrl(url)) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        val name = path.trimEnd('/').substringAfterLast('/', "").substringBeforeLast('.')
        val decodedQuery = runCatching { URLDecoder.decode(uri.query.orEmpty(), "UTF-8") }
            .getOrDefault(uri.query.orEmpty())
            .lowercase(Locale.ROOT)
        val cmcdDuration = Regex("(?:^|,)d\\s*=\\s*\"?(\\d{1,6})\"?")
            .find(decodedQuery)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val cmcdNextSegment = Regex("(?:^|,)nor\\s*=").containsMatchIn(decodedQuery)
        val cmcdSegment = decodedQuery.contains("cmcd=") &&
                (cmcdNextSegment || (cmcdDuration != null && cmcdDuration <= 10_000))
        val numberedName = Regex(
            "(^|[-_.])(segments?|segs?|chunks?|parts?|pieces?|slices?)?[-_.]?\\d+([-_.]\\d+)*\\z"
        ).matches(name)
        val numberedDirectory = Regex(
            "(?:^|/)(media|segments?|segs?|chunks?|parts?|pieces?|slices?)[-_]?\\d+(?:/|\\z)"
        ).containsMatchIn(path)
        return cmcdSegment || numberedName || numberedDirectory
    }

    /**
     * The provider's hosts and its Akamai sports CDN expect the site's own Origin and Referer.
     * This is request identity, not a media-format test; it also covers signed VOD/live hosts
     * that are not under the provider's domain.
     */
    fun isSignedCdnUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host }.getOrNull()
            ?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (host == "hotstar.com" || host.endsWith(".hotstar.com")) return true
        // e.g. hssportsprepack.akamaized.net serves signed HLS manifests directly.
        return host.endsWith(".akamaized.net") &&
                (host.startsWith("hssports") || host.contains("hotstar"))
    }

    /** HLS masters use `master*.m3u8`; per-rendition links use `media.m3u8` or numbered names. */
    fun isHlsMasterPlaylist(url: String): Boolean {
        val path = runCatching { Uri.parse(url).path }.getOrNull()
            ?.lowercase(Locale.ROOT).orEmpty()
        val name = path.substringAfterLast('/', "")
        return name.startsWith("master") && name.endsWith(".m3u8")
    }

    /** Content identity below a signed CDN root, ignoring the rendition path and query. */
    private fun signedContentPrefix(url: String): String? {
        val path = runCatching { Uri.parse(url).path }.getOrNull()
            ?.lowercase(Locale.ROOT).orEmpty()
        val index = path.indexOf("/hls/", ignoreCase = true)
        if (index < 0) return null
        return path.substring(0, index)
    }

    /**
     * Provider playback is HLS. Keep the stream the page actually played at the very top, then
     * prefer a master playlist, then other HLS, then non-HLS. Other media stays unchanged.
     */
    private fun signedHlsPriority(media: DetectedMedia): Int {
        if (!isSignedCdnUrl(media.url)) return 0
        val hls = media.kind == MediaKind.HLS
        val played = media.playbackAt > 0L
        return when {
            hls && played && isHlsMasterPlaylist(media.url) -> 5
            hls && played -> 4
            hls && isHlsMasterPlaylist(media.url) -> 3
            hls -> 2
            else -> 1
        }
    }

    /**
     * True for live/DVR HLS streams, whose duration is only the rolling window. Their playhead
     * always sits near 100%, so they must never be treated as "finished" and removed from
     * Recently played. A `/live/` path (the provider, most broadcasters) or an explicit LIVE media
     * playlist type are strong signals; a VOD marker wins over both.
     */
    fun isLiveHls(url: String, playlistHead: String = ""): Boolean {
        val path = runCatching { Uri.parse(url).path }.getOrNull().orEmpty()
        if (path.contains("/live/", ignoreCase = true)) return true
        if (playlistHead.contains("#EXT-X-PLAYLIST-TYPE:LIVE", ignoreCase = true)) return true
        if (playlistHead.contains("#EXT-X-PLAYLIST-TYPE:VOD", ignoreCase = true)) return false
        return false
    }

    /** AIV/Akamai DASH CDNs use short-lived `hdntl`/`hdnts` session cookies or headers. */
    fun isAivCdnUrl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        return host == "aiv-cdn.net" || host.endsWith(".aiv-cdn.net") ||
                (host.endsWith(".akamaihd.net") &&
                        (path.contains("/dash/") || path.endsWith(".mpd")))
    }

    /**
     * Some CENC DASH manifests carry the Widevine license endpoint inline. Capturing it here lets
     * a pasted `.mpd` play with the same license the site would have used; a DRM-protected stream
     * still needs a valid license from the provider.
     */
    fun licenseUrlFromDash(manifest: String, manifestUrl: String): String? {
        if (!looksLikeDash(manifest)) return null
        val decoded = manifest.replace("&quot;", "\"").replace("&amp;", "&")
        val patterns = listOf(
            Regex("""dashif:laurl\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<[^>]*laurl[^>]*>\s*([^<\s]+)\s*</[^>]+>""", RegexOption.IGNORE_CASE),
            Regex("""<[^>]*licenseurl[^>]*>\s*([^<\s]+)\s*</[^>]+>""", RegexOption.IGNORE_CASE),
            Regex("""["']license[_-]?url["']\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE),
        )
        var raw: String? = null
        for (pattern in patterns) {
            raw = pattern.find(decoded)?.groupValues?.getOrNull(1)
            if (!raw.isNullOrBlank()) break
        }
        val value = raw?.takeIf { it.isNotBlank() } ?: return null
        val resolved = runCatching {
            val base = URI(manifestUrl)
            val candidate = URI(value)
            if (candidate.isAbsolute) candidate.toString() else base.resolve(candidate).toString()
        }.getOrNull() ?: value
        return resolved.takeIf(::isHttpUrl)
    }

    /**
     * Opaque CDN download URLs have no usable file extension. These hosts are known to serve
     * direct media files, so their metadata is probed with HEAD before loading the WebView.
     */
    fun isDirectMediaDownloadHost(rawUrl: String): Boolean {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        return when (host) {
            "video-downloads.googleusercontent.com",
            "drive.usercontent.google.com" -> true
            "pixeldrain.dev", "pixeldrain.com", "pixeldrain.io" -> path.startsWith("/api/file/")
            else -> false
        }
    }

    /** Referer expected by CDN hosts that reject bare direct links. */
    fun refererFor(url: String, pageUrl: String?): String? {
        val host = runCatching { Uri.parse(url).host }.getOrNull()
            ?.lowercase(Locale.ROOT).orEmpty()
        if (host.contains("furiosamedia")) return "https://playdrive.vip/"
        movieLinkBdReferer(url, pageUrl)?.let { return it }
        if (isSignedCdnUrl(url)) {
            val sourceHost = runCatching { Uri.parse(pageUrl.orEmpty()).host }.getOrNull()
                ?.lowercase(Locale.ROOT).orEmpty()
            // Only use the current tab when it is actually a provider page. A browser start page
            // or another site is not a valid Referer for CloudFront's signed requests.
            return pageUrl?.takeIf { isHttpUrl(it) && isSignedCdnUrl(it) && sourceHost.isNotBlank() }
                ?: "https://www.hotstar.com/"
        }
        return pageUrl?.takeIf(::isHttpUrl)
    }

    /** Builds a playable candidate from CDN headers when the URL itself has no media extension. */
    fun detectFromHeaders(
        url: String,
        contentType: String?,
        contentDisposition: String?,
        pageUrl: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): DetectedMedia? {
        val media = detect(
            rawUrl = url,
            contentType = contentType,
            pageUrl = pageUrl,
            headers = headers,
        ) ?: return null
        val name = contentDisposition?.let(::filenameFromContentDisposition)
        return if (name.isNullOrBlank()) media else media.copy(name = name)
    }

    private fun filenameFromContentDisposition(value: String): String? {
        val match = Regex(
            """filename\*?=(?:"([^"]*)"|([^;]+))""",
            RegexOption.IGNORE_CASE,
        ).find(value) ?: return null
        val raw = match.groupValues[1].ifBlank { match.groupValues[2] }.trim().trim('"')
        val decoded = if (raw.startsWith("UTF-8''", ignoreCase = true)) {
            runCatching { URLDecoder.decode(raw.substring(7), "UTF-8") }.getOrDefault(raw)
        } else raw
        return decoded.takeIf { it.isNotBlank() }
    }

    /**
     * CDNs that hide an HLS master, its variant playlists and raw MPEG-TS behind misleading
     * extensions. The only reliable way to tell a manifest from TS here is the response body,
     * so the player must also be able to fall back when an ambiguous URL was misclassified.
     */
    fun isAmbiguousCdnStream(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        if (!host.contains("furiosamedia") || !path.contains("/range/")) return false
        val extension = path.substringAfterLast('.', "")
        return extension !in setOf("m3u8", "m3u", "mpd", "ts", "m2ts", "mts", "mp4", "mkv", "webm")
    }

    /** True when the response head is an HLS manifest rather than a media payload. */
    fun looksLikeHls(head: String): Boolean =
        head.trimStart().removePrefix("\uFEFF").trimStart().startsWith("#EXTM3U", ignoreCase = true)

    /** True when the response head is a DASH manifest rather than an HTML error page. */
    fun looksLikeDash(head: String): Boolean {
        val value = head.trimStart().removePrefix("\uFEFF").trimStart()
        return value.startsWith("<MPD", ignoreCase = true) ||
                (value.startsWith("<?xml", ignoreCase = true) && value.contains("<MPD", ignoreCase = true))
    }

    /** Some CDNs serve raw MPEG-TS as `.js`; ExoPlayer needs the right MIME or it reports 3002. */
    fun looksLikeMpegTs(bytes: ByteArray): Boolean {
        if (bytes.size < 188 * 3) return false
        return (0..2).all { index -> bytes[index * 188] == 0x47.toByte() }
    }

    /**
     * Estimates the total duration of a TS file from its PCR timestamps. Sites such as PlayDrive
     * expose individual HLS segments as direct `.js` links; those play correctly but contain only
     * a few seconds, so the browser can warn the user to open the master playlist instead.
     */
    fun estimatedTsDurationSeconds(bytes: ByteArray, contentLength: Long? = null): Double? {
        if (!looksLikeMpegTs(bytes)) return null
        val timestamps = ArrayList<Pair<Int, Long>>()
        for (index in 0 until bytes.size / 188) {
            val pcr = pcrFromTsPacket(bytes, index * 188) ?: continue
            timestamps += index to pcr
        }
        if (timestamps.size < 2) return null
        val first = timestamps.first()
        val last = timestamps.last()
        val sampleSeconds = (last.second - first.second) / 27_000_000.0
        if (sampleSeconds <= 0.0) return null

        val totalBytes = contentLength?.takeIf { it > 0 } ?: bytes.size.toLong()
        if (totalBytes <= bytes.size) return sampleSeconds
        val sampleBytes = (last.first - first.first + 1) * 188.0
        if (sampleBytes <= 0.0) return null
        return sampleSeconds * totalBytes / sampleBytes
    }

    private fun pcrFromTsPacket(bytes: ByteArray, offset: Int): Long? {
        if (offset + 188 > bytes.size || bytes[offset] != 0x47.toByte()) return null
        val adaptationControl = (bytes[offset + 3].toInt() shr 4) and 0x3
        if (adaptationControl < 2) return null
        val adaptationLength = bytes[offset + 4].toInt() and 0xFF
        if (adaptationLength < 7 || (bytes[offset + 5].toInt() and 0x10) == 0) return null
        val base = ((bytes[offset + 6].toLong() and 0xFFL) shl 25) or
                ((bytes[offset + 7].toLong() and 0xFFL) shl 17) or
                ((bytes[offset + 8].toLong() and 0xFFL) shl 9) or
                ((bytes[offset + 9].toLong() and 0xFFL) shl 1) or
                ((bytes[offset + 10].toLong() and 0xFFL) shr 7)
        val extension = ((bytes[offset + 10].toLong() and 0x1L) shl 8) or
                (bytes[offset + 11].toLong() and 0xFFL)
        return base * 300 + extension
    }

    /**
     * True for a fragmented-MP4 initialization segment. These files have `ftyp` + `moov` only;
     * they are not a complete video and are a common cause of black playback when pasted directly.
     */
    fun isInitSegment(url: String): Boolean {
        val name = runCatching { Uri.parse(url).lastPathSegment }.getOrNull()
            ?.substringBefore('?')?.lowercase(Locale.ROOT).orEmpty()
        // Real files use names such as `video_4_0_init.mp4`; the init marker is a suffix, not the
        // start of the name. matches() only accepted names beginning with `init`, letting these
        // fragmented-MP4 headers reach the player as complete videos (error 3002).
        return initSegmentName.containsMatchIn(name)
    }

    private val initSegmentName = Regex(
        "(^|[-_.])(init|initsegment|initialization)([-_.].*)?\\.(mp4|m4s|mp4f)$"
    )

    /** License servers are never playable media, even when a site returns them as a fetch. */
    fun isLicenseEndpoint(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        return licensePathPart.containsMatchIn(path)
    }

    private val licensePathPart = Regex(
        "(?i)(^|/)(license|licence|getlicense|key|drm|widevine|clearkey)(/|$|\\.|-|_)"
    )

    /** Recognises the POST a player makes to obtain a Widevine/PlayReady license. */
    fun isDrmLicenseRequest(url: String, method: String?, contentType: String?): Boolean {
        if (!method.isNullOrBlank() && !method.equals("POST", ignoreCase = true)) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val haystack = listOfNotNull(
            uri.host, uri.path, uri.query, contentType
        ).joinToString(" ").lowercase(Locale.ROOT)
        if (licenseEndpointHint.containsMatchIn(haystack)) return true
        return isLicenseEndpoint(url)
    }

    private val licenseEndpointHint = Regex(
        "(?i)(widevine|playready|license|licence|getlicense|drm|/key|keyUrl|key_url)"
    )

    /**
     * Checks a DASH manifest for DRM protection without an embedded license URL. Such a manifest
     * cannot decrypt video by itself; the player needs a license endpoint from the site.
     */
    fun dashRequiresExternalLicense(manifest: String): Boolean {
        val lower = manifest.lowercase(Locale.ROOT)
        // ClearKey manifests can carry keys inline, so only server-backed schemes need this gate.
        val hasProtection = listOf(
            WIDEVINE_SCHEME, WIDEVINE_UUID, PLAYREADY_SCHEME, PLAYREADY_UUID
        ).any { lower.contains(it.lowercase(Locale.ROOT)) }
        if (!hasProtection) return false
        val hasEmbeddedLicense = lower.contains("dashif:laurl") ||
                lower.contains("licenseurl=") || lower.contains("license_url=")
        return !hasEmbeddedLicense
    }

    /** Maps scheme names, key-system UUIDs and license URLs to a player-supported DRM scheme. */
    fun drmSchemeFromText(value: String?): DrmScheme? {
        val lower = value?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT) ?: return null
        return when {
            lower.contains(CLEARKEY_UUID) || lower.contains("clearkey") ||
                    lower.contains("clear key") -> DrmScheme.CLEARKEY
            lower.contains(WIDEVINE_SCHEME) || lower.contains(WIDEVINE_UUID) ||
                    lower.contains("widevine") -> DrmScheme.WIDEVINE
            lower.contains(PLAYREADY_SCHEME) || lower.contains(PLAYREADY_UUID) ||
                    lower.contains("playready") -> DrmScheme.PLAYREADY
            else -> null
        }
    }

    /** Reads the scheme declared by a DASH manifest's ContentProtection elements. */
    fun drmSchemeFromDash(manifest: String): DrmScheme? =
        drmSchemeFromText(manifest.replace("&quot;", "\"").replace("&amp;", "&"))

    private const val WIDEVINE_SCHEME = "com.widevine.alpha"
    private const val PLAYREADY_SCHEME = "com.microsoft.playready"
    private const val WIDEVINE_UUID = "edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
    private const val PLAYREADY_UUID = "9a04f079-9840-4286-ab92-e65be0885f95"
    private const val CLEARKEY_UUID = "1077efec-c0b2-4d02-ace3-3c1e52e2fb4b"

    /** MIME type understood by CloudStream's existing player link model. */
    fun mimeTypeFor(kind: MediaKind): String = when (kind) {
        MediaKind.HLS -> "application/x-mpegURL"
        MediaKind.DASH -> "application/dash+xml"
        MediaKind.MPEGTS -> "video/mp2t"
        MediaKind.MKV -> "video/x-matroska"
        else -> "video/mp4"
    }

    fun rank(media: DetectedMedia): Int = when (media.kind) {
        MediaKind.HLS -> 600
        MediaKind.DASH -> 550
        MediaKind.MPEGTS -> 520
        MediaKind.MP4 -> 500
        MediaKind.MKV -> 480
        MediaKind.WEBM -> 450
        MediaKind.VIDEO -> 400
        MediaKind.AUDIO -> 100
    }

    fun sort(media: List<DetectedMedia>): List<DetectedMedia> = media.sortedWith(
        // The provider's live master must stay above per-rendition/short-window variants. The old build
        // got the 20-minute master right; putting the signature score first let a signed 5-minute
        // variant outrank it. Signature quality only breaks ties inside the same stream class.
        compareByDescending<DetectedMedia> { signedHlsPriority(it) }
            // A longer reported window is the better live master when both look like masters.
            .thenByDescending { if (isSignedCdnUrl(it.url)) it.durationSeconds else 0.0 }
            // Signed URLs outrank bare copies of the same stream (a bare copy returns 403).
            .thenByDescending { signedUrlScore(it.url) }
            .thenByDescending { it.playbackAt > 0L }
            .thenByDescending { !it.isFallback }
            .thenByDescending { rank(it) }
            .thenByDescending { it.detectedAt }
    )

    /**
     * Small, de-duplicated list shown to the user. Pages expose many prefetch, ad and quality
     * variants; the media sheet only needs the stream the page actually played plus its best
     * alternative. The full list is still kept in the tab so headers can be merged.
     */
    fun displayCandidates(
        media: List<DetectedMedia>,
        pageUrl: String? = null,
        limit: Int = 2,
    ): List<DetectedMedia> {
        val seen = HashSet<String>()
        val playable = sort(media).filterNot { candidate ->
            candidate.kind == MediaKind.AUDIO ||
                    isProbablyAudioOnly(candidate) ||
                    isIndividualTsSegment(candidate.url) ||
                    isInitSegment(candidate.url) ||
                    candidate.isFallback ||
                    isLikelyAd(candidate, pageUrl) ||
                    isShortClip(candidate)
        }
        // When the only detected URL is an audio rendition (for example index-a1.m3u8), keep it
        // visible so Play can recover its master playlist instead of leaving a dead end.
        val visible = playable.ifEmpty {
            sort(media).filterNot { candidate ->
                candidate.kind == MediaKind.AUDIO ||
                        isIndividualTsSegment(candidate.url) ||
                        isInitSegment(candidate.url) ||
                        candidate.isFallback ||
                        isLikelyAd(candidate, pageUrl) ||
                        isShortClip(candidate)
            }
        }
        return visible.filter { candidate -> seen.add(displayIdentity(candidate)) }.take(limit)
    }

    /**
     * True for a real video the page's own player started. Uses the same ad and short-clip
     * filters as the media sheet so prerolls and bumpers never become Recently played cards.
     */
    fun isPlayableRecentCandidate(media: DetectedMedia, pageUrl: String? = null): Boolean {
        if (media.kind == MediaKind.AUDIO || isProbablyAudioOnly(media)) return false
        if (isIndividualTsSegment(media.url) || isInitSegment(media.url)) return false
        if (isLikelyAd(media, pageUrl) || isShortClip(media)) return false
        return true
    }

    private val adPathPart = Regex(
        "(?i)(^|[/_-])(ads?|advert|advertising|advertisement|sponsor|sponsored|" +
                "preroll|midroll|postroll|bumper|commercial|promo|vast|vpaid)([/_-]|\$|\\d)"
    )

    /** Page-reported clips of a few seconds are ad creatives/bumpers, not a playable movie. */
    private fun isShortClip(media: DetectedMedia): Boolean =
        media.durationSeconds in 0.001..15.0

    private fun isLikelyAd(media: DetectedMedia, pageUrl: String?): Boolean {
        if (AdBlockEngine.isAdResource(media.url, pageUrl ?: media.pageUrl)) return true
        // isAdResource exempts known media formats, so a pre-roll MP4 from an ad CDN would
        // otherwise be offered alongside the real movie.
        if (AdBlockEngine.isAdHost(media.url)) return true
        val uri = runCatching { Uri.parse(media.url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        if (host.contains("adservice") || host.contains("doubleclick") ||
            host.contains("adsystem") || host.startsWith("ads.")
        ) return true
        return adPathPart.containsMatchIn(path)
    }

    private fun displayIdentity(media: DetectedMedia): String {
        val uri = runCatching { Uri.parse(media.url) }.getOrNull()
            ?: return canonicalKey(media.url)
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        // The provider rotates between Akamai and CloudFront hosts for the same live path. Keep one
        // display identity so a renewed URL cannot appear as a second copy in the media sheet.
        val identityHost = if (isSignedCdnUrl(media.url)) "signed-cdn" else host
        val parts = uri.path.orEmpty().lowercase(Locale.ROOT)
            .split('/')
            .filter { it.isNotBlank() }
        val parent = parts.dropLast(1).joinToString("/")
        val leaf = parts.lastOrNull().orEmpty().substringBefore('.')
        return "$identityHost/${parent.ifBlank { leaf }}"
    }

    fun add(
        current: List<DetectedMedia>,
        incoming: DetectedMedia,
        limit: Int = 40,
    ): List<DetectedMedia> {
        val index = current.indexOfFirst { isSameMediaUrl(it.url, incoming.url) }
        val next = if (index < 0) {
            current + incoming
        } else {
            current.toMutableList().also { it[index] = mergeObservation(it[index], incoming) }
        }
        return dedupe(next).let(::sort).take(limit)
    }

    /**
     * Collapses host-rotated observations of the same stream that older builds stored as two
     * entries. The signed/complete URL wins and headers are merged, so copying never returns a
     * bare or expired copy.
     */
    fun dedupe(media: List<DetectedMedia>): List<DetectedMedia> {
        val result = ArrayList<DetectedMedia>(media.size)
        for (item in sort(media)) {
            val index = result.indexOfFirst { isSameMediaUrl(it.url, item.url) }
            if (index < 0) result.add(item)
            else result[index] = mergeObservation(result[index], item)
        }
        return result
    }

    private fun mergeObservation(
        existing: DetectedMedia,
        incoming: DetectedMedia,
    ): DetectedMedia {
        // Prefer the copy that carries request headers: DOM snapshots have no headers of their
        // own, while a later network observation normally does.
        val mergedDrm = incoming.drmKey ?: existing.drmKey
        val mergedScheme = incoming.drmScheme ?: existing.drmScheme
        val mergedLicense = incoming.drmLicenseUrl ?: existing.drmLicenseUrl
        val mergedLicenseHeaders = existing.drmLicenseHeaders + incoming.drmLicenseHeaders
        val mergedAt = maxOf(existing.detectedAt, incoming.detectedAt)
        val mergedPlaybackAt = maxOf(existing.playbackAt, incoming.playbackAt)
        // Snapshot observations carry the page's real duration; network requests carry headers.
        // Keep both or ad/short-clip filtering would lose the page-reported duration.
        val mergedDuration = if (incoming.durationSeconds > 0.0) {
            incoming.durationSeconds
        } else existing.durationSeconds
        // Never let a header-count or DRM win replace a signed URL with the same path's bare URL.
        val mergedUrl = preferCompleteUrl(existing.url, incoming.url)
        return if (incoming.headers.size > existing.headers.size || incoming.drmLicenseUrl != null) {
            incoming.copy(
                url = mergedUrl,
                pageUrl = incoming.pageUrl ?: existing.pageUrl,
                name = incoming.name ?: existing.name,
                quality = incoming.quality ?: existing.quality,
                headers = incoming.headers + existing.headers,
                drmKey = mergedDrm,
                drmScheme = mergedScheme,
                drmLicenseUrl = mergedLicense,
                drmLicenseHeaders = mergedLicenseHeaders,
                detectedAt = mergedAt,
                isFallback = incoming.isFallback && existing.isFallback,
                playbackAt = mergedPlaybackAt,
                durationSeconds = mergedDuration,
                thumbnailUrl = incoming.thumbnailUrl ?: existing.thumbnailUrl,
                // Concrete media evidence beats a DOM share-page guess for the same URL.
                hosted = incoming.hosted && existing.hosted,
            )
        } else {
            existing.copy(
                url = mergedUrl,
                headers = existing.headers + incoming.headers,
                drmKey = mergedDrm,
                drmScheme = mergedScheme,
                drmLicenseUrl = mergedLicense,
                drmLicenseHeaders = mergedLicenseHeaders,
                detectedAt = mergedAt,
                isFallback = incoming.isFallback && existing.isFallback,
                playbackAt = mergedPlaybackAt,
                durationSeconds = mergedDuration,
                thumbnailUrl = incoming.thumbnailUrl ?: existing.thumbnailUrl,
                hosted = incoming.hosted && existing.hosted,
            )
        }
    }

    /**
     * Reads the immutable snapshot returned by [jsSnapshotScript].
     *
     * Using evaluateJavascript instead of a JavaScript interface means a page cannot call into
     * the app itself; it can only return data to a callback that the app explicitly requested.
     */
    fun parseSnapshot(value: String?): MediaSnapshot {
        if (value.isNullOrBlank() || value.equals("null", ignoreCase = true)) {
            return MediaSnapshot(null, emptyList())
        }
        return try {
            val root = JSONObject(value)
            val entries = JSONArray(root.optString("media", "[]"))
            val media = (0 until entries.length()).mapNotNull { index ->
                val entry = entries.opt(index) ?: return@mapNotNull null
                val url = when (entry) {
                    is JSONObject -> entry.optString("url", null)
                    is String -> entry
                    else -> null
                }?.takeIf(::isHttpUrl) ?: return@mapNotNull null
                val type = if (entry is JSONObject) entry.optString("type", null) else null
                val drm = if (entry is JSONObject) entry.optString("drm", null) else null
                val candidateScheme = if (entry is JSONObject) {
                    listOf(
                        entry.optString("drmScheme", null),
                        entry.optString("drm_scheme", null),
                        entry.optString("scheme", null),
                        drm,
                    ).joinToString(" ").let(::drmSchemeFromText)
                } else null
                MediaCandidate(
                    url = url,
                    contentType = when (type?.lowercase(Locale.ROOT)) {
                        "hls", "m3u8" -> "application/x-mpegURL"
                        "dash", "mpd" -> "application/dash+xml"
                        "mp4" -> "video/mp4"
                        "webm" -> "video/webm"
                        else -> type?.takeIf { it.contains('/') }
                    },
                    drmKey = drm?.takeIf { it.contains(':') && it.length < 512 },
                    drmScheme = candidateScheme,
                    license = if (entry is JSONObject) entry.optString("license", null) else null,
                    isFallback = entry is JSONObject && entry.optBoolean("fallback", false),
                    playing = entry is JSONObject && entry.optBoolean("playing", false),
                    durationSeconds = if (entry is JSONObject) {
                        runCatching { entry.optDouble("duration", 0.0) }.getOrDefault(0.0)
                    } else 0.0,
                )
            }
            MediaSnapshot(
                pageUrl = root.optString("page", null)?.takeIf(::isHttpUrl),
                media = media,
                links = JSONArray(root.optString("links", "[]")).let { array ->
                    (0 until array.length()).mapNotNull { array.optString(it, null)?.takeIf(::isHttpUrl) }
                },
                playbackActive = root.optBoolean("playbackActive", false),
                playbackAt = root.optLong("playbackAt", 0L),
                license = root.optString("license", null)?.takeIf(::isHttpUrl),
                drmScheme = listOf(
                    root.optString("drmScheme", null),
                    root.optString("drm_scheme", null),
                    root.optString("license", null),
                ).joinToString(" ").let(::drmSchemeFromText),
                thumbnailUrl = root.optString("image", null)?.takeIf(::isHttpUrl),
            )
        } catch (t: Throwable) {
            logError(t)
            MediaSnapshot(null, emptyList())
        }
    }

    /** YouTube serves audio-only DASH tracks from the same videoplayback endpoint. */
    private fun audioOnlyQuery(query: String): Boolean {
        if (query.contains("mime=audio") || query.contains("audio%2f") || query.contains("audio/webm")) {
            return true
        }
        val itag = Regex("(?:^|&)itag=(\\d+)").find(query)?.groupValues?.getOrNull(1) ?: return false
        return itag in setOf("139", "140", "141", "171", "172", "249", "250", "251")
    }

    private fun qualityFrom(url: String): String? {
        val match = QUALITY_REGEX.find(url) ?: return null
        val value = match.groupValues.getOrNull(1)?.uppercase(Locale.ROOT) ?: return null
        return if (value == "4K") "4K" else "${value}p"
    }

    /** True when two observations point at the same media, ignoring rotating signed params. */
    fun isSameMediaUrl(first: String, second: String): Boolean {
        if (canonicalKey(first) == canonicalKey(second)) return true
        // The provider rotates CDN hosts between renewals (Akamai -> CloudFront) while the
        // stream path stays identical. Without this the
        // renewed URL would not match the detected entry and the stale token would be copied.
        if (!isSignedCdnUrl(first) || !isSignedCdnUrl(second)) return false
        return canonicalKey(first, ignoreSignedCdnHost = true) ==
                canonicalKey(second, ignoreSignedCdnHost = true)
    }

    private fun canonicalKey(url: String, ignoreSignedCdnHost: Boolean = false): String {
        val clean = url.substringBefore('#').trim()
        val uri = runCatching { Uri.parse(clean) }.getOrNull() ?: return clean.lowercase(Locale.ROOT)
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = if (ignoreSignedCdnHost) "signed-cdn" else
            uri.host?.lowercase(Locale.ROOT).orEmpty()
        val path = uri.path.orEmpty().trimEnd('/')
        val query = uri.query.orEmpty()
            .split('&')
            .filter { part ->
                val name = part.substringBefore('=').lowercase(Locale.ROOT)
                name.isNotBlank() && name !in volatileQueryParams
            }
            .sorted()
            .joinToString("&")
        return buildString {
            append(scheme).append("://").append(host).append(path)
            if (query.isNotEmpty()) append('?').append(query)
        }
    }

    /**
     * Path/query hints for a rendition that carries audio only. Sites use these on both plain
     * audio files and audio-only HLS playlists, so the hint is checked before the .m3u8 rules.
     */
    private val audioOnlyPathPart = Regex(
        "(?i)(^|[/_.\\-])(audio|audios|soundtrack)(?:[/_.\\-]|\\z)|" +
                "(^|[?&])(mime|type|track|rendition|stream)=audio(/|%2f|\\z|&)"
    )
    /** hls.js style renditions: index-a1.m3u8 is audio, index-v1-a1.m3u8 is the video variant. */
    private val audioRenditionName = Regex("(?i)(^|[-_.])a\\d+(?=\\z|\\.|[-_]\\d+\\z)")
    private val videoRenditionName = Regex("(?i)(^|[-_.])(v\\d+|video)(?=\\z|\\.|[-_])")

    fun isProbablyAudioOnly(media: DetectedMedia): Boolean {
        if (media.kind == MediaKind.AUDIO) return true
        val uri = runCatching { Uri.parse(media.url) }.getOrNull() ?: return false
        val path = uri.path.orEmpty()
        // A variant name that mentions a video track always wins over its audio-group suffix.
        if (videoRenditionName.containsMatchIn(path.substringAfterLast('/'))) return false
        if (audioRenditionName.containsMatchIn(path.substringAfterLast('/'))) return true
        return audioOnlyPathPart.containsMatchIn(
            listOfNotNull(uri.path, uri.query).joinToString(" ")
        )
    }

    /** Looks for a master playlist the page already exposed next to an audio rendition. */
    fun masterCandidate(media: DetectedMedia, all: List<DetectedMedia>): String? {
        val nearby = all.firstOrNull { candidate ->
            candidate.kind == MediaKind.HLS &&
                    candidate.url.contains("master", ignoreCase = true) &&
                    sameDirectory(candidate.url, media.url)
        }
        if (nearby != null) return nearby.url

        // The provider puts master playlists above the per-rendition folders. Match the same content
        // root so two different matches never borrow each other's signed playlist.
        if (!isSignedCdnUrl(media.url)) return null
        val prefix = signedContentPrefix(media.url) ?: return null
        return all.firstOrNull { candidate ->
            candidate.kind == MediaKind.HLS &&
                    isSignedCdnUrl(candidate.url) &&
                    isHlsMasterPlaylist(candidate.url) &&
                    signedContentPrefix(candidate.url) == prefix
        }?.url
    }

    /**
     * Best-effort master playlist paths for a signed variant URL. Masters are usually at
     * the HLS root or directly under its delivery flavor, not beside the numbered rendition.
     * Each guess must be probed before use; a signed path may reject a different path.
     */
    fun deriveMasterCandidates(url: String): List<String> {
        val uri = runCatching { URI(url) }.getOrNull() ?: return emptyList()
        val path = uri.path ?: return emptyList()
        val index = path.lowercase(Locale.ROOT).indexOf("/hls/")
        if (index < 0) return emptyList()
        val prefix = path.substring(0, index)
        val flavor = path.substring(index + "/hls/".length).substringBefore('/')
        val paths = linkedSetOf<String>()
        paths += "$prefix/hls/master.m3u8"
        if (flavor.isNotBlank()) paths += "$prefix/hls/$flavor/master.m3u8"
        return paths.mapNotNull { candidatePath ->
            runCatching {
                URI(uri.scheme, null, uri.host, uri.port, candidatePath, uri.query, null).toString()
            }.getOrNull()
        }
    }

    /**
     * Most HLS packs expose `master.m3u8` beside per-track playlists. Deriving it lets a raw
     * audio-rendition link recover the full video instead of playing audio only.
     */
    fun deriveMasterUrl(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val path = uri.path ?: return null
        val slash = path.lastIndexOf('/')
        if (slash < 0) return null
        val masterPath = path.substring(0, slash + 1) + "master.m3u8"
        return runCatching {
            URI(uri.scheme, null, uri.host, uri.port, masterPath, uri.query, null).toString()
        }.getOrNull()?.takeIf { it != url }
    }

    private fun sameDirectory(first: String, second: String): Boolean {
        fun dir(url: String): String? {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val path = uri.path ?: return null
            val slash = path.lastIndexOf('/')
            return "${uri.scheme}://${uri.host}${path.substring(0, slash + 1)}"
        }
        val a = dir(first) ?: return false
        val b = dir(second) ?: return false
        return a.equals(b, ignoreCase = true)
    }

    /**
     * Picks the audio renditions that belong to [video] from everything the page exposed.
     *
     * The full detected-media list already contains these URLs; only the two-item media sheet
     * hides them. Attaching them here is what turns a silent video into a normal playback.
     */
    fun companionAudio(
        video: DetectedMedia,
        all: List<DetectedMedia>,
        limit: Int = 2,
    ): List<CompanionAudio> {
        if (all.size <= 1 || isProbablyAudioOnly(video)) return emptyList()
        val videoKey = canonicalKey(video.url)
        val videoHost = runCatching { Uri.parse(video.url).host }.getOrNull().orEmpty()

        return all.asSequence()
            .filter { candidate ->
                candidate.url != video.url && canonicalKey(candidate.url) != videoKey
            }
            .filterNot { it.isFallback || isLikelyAd(it, video.pageUrl) }
            .filter(::isProbablyAudioOnly)
            .map { candidate ->
                val host = runCatching { Uri.parse(candidate.url).host }.getOrNull().orEmpty()
                val score = (if (host.equals(videoHost, ignoreCase = true)) 4 else 0) +
                        (if (candidate.kind == MediaKind.AUDIO) 2 else 0) +
                        (if (candidate.playbackAt > 0L) 3 else 0) +
                        (if (candidate.headers.isNotEmpty()) 1 else 0)
                candidate to score
            }
            .sortedByDescending { it.second }
            .map { (candidate, _) -> CompanionAudio(candidate.url, candidate.headers) }
            .distinctBy { canonicalKey(it.url) }
            .take(limit)
            .toList()
    }

    /**
     * Reads AUDIO rendition URIs from the beginning of an HLS playlist. In-band audio needs no
     * entry here because ExoPlayer handles it when the playlist itself is handed to the player.
     * Relative URIs are resolved against the manifest URL.
     */
    fun audioRenditionUrls(manifest: String, manifestUrl: String): List<String> {
        if (!manifest.startsWith("#EXTM3U", ignoreCase = true)) return emptyList()
        // A master playlist already tells ExoPlayer which AUDIO group belongs to each video
        // variant. Adding those URLs again would merge duplicate audio into the same playback.
        if (manifest.contains("#EXT-X-STREAM-INF", ignoreCase = true)) return emptyList()
        val attributes = Regex("""([A-Z0-9\-]+)=("([^"]*)"|([^,]*))""", RegexOption.IGNORE_CASE)
        val found = LinkedHashSet<String>()
        manifest.lineSequence().forEach { line ->
            if (!line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) return@forEach
            val values = attributes.findAll(line.substringAfter(":"))
                .associate {
                    it.groupValues[1].uppercase(Locale.ROOT) to
                            it.groupValues[3].ifBlank { it.groupValues[4] }
                }
            if (!values["TYPE"].equals("AUDIO", ignoreCase = true)) return@forEach
            val uri = values["URI"]?.takeIf { it.isNotBlank() } ?: return@forEach
            val resolved = runCatching { URI(manifestUrl).resolve(uri).toString() }.getOrNull()
                ?: return@forEach
            if (isHttpUrl(resolved)) found.add(resolved)
        }
        return found.toList()
    }

    /**
     * Counts video renditions declared by an HLS multivariant playlist.
     *
     * A URL can contain "master" in its filename and still return a single media playlist, so the
     * response body is authoritative. This is used before playback to prefer the URL that actually
     * exposes every quality to ExoPlayer instead of one fixed rendition.
     */
    fun hlsVariantCount(manifest: String): Int {
        // Some CDNs prepend a UTF-8 BOM or whitespace before #EXTM3U.
        val normalized = manifest.trimStart().removePrefix("\uFEFF").trimStart()
        if (!normalized.startsWith("#EXTM3U", ignoreCase = true)) return 0
        return normalized.lineSequence().count { line ->
            line.trimStart().startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)
        }
    }

    private val hlsMimeTypes = setOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "audio/mpegurl",
        "audio/x-mpegurl",
    )
    private val QUALITY_REGEX =
        Regex("(?i)(?:^|[^0-9])(2160|1440|1080|720|480|360|4k)(?:p|[^0-9]|${'$'})")

    /**
     * Installs a passive playback observer in the page.
     *
     * A discovered URL only means the site *could* play something. This observer records the
     * moment a media element actually starts, or an embedded player reports playback. Cross-origin
     * embeds (cno.to -> cinesrc/vidfast) cannot be inspected directly, but they post messages to
     * the parent page, which is observable here.
     */
    val playbackObserverScript: String = """
        (function () {
          var store = window.__CS_BROWSER_MEDIA__;
          if (!store) {
            store = {};
            try { window.__CS_BROWSER_MEDIA__ = store; } catch (e) { }
          }
          if (!store.extra) store.extra = [];

          // Hash routes and SPA navigations reuse the same document, so reset page-owned state
          // when the address changes. Media URLs/prefetch manifests from the old page must not
          // become autoplay candidates for the new one.
          var pageKey = location.href;
          if (store.page !== pageKey) {
            store.page = pageKey;
            store.playbackActive = false;
            store.playbackAt = 0;
            store.extra = [];
            store.footlinksHash = '';
            store.footlinksStarted = false;
            store.cnoStarted = false;
          }

          function markPlayback() {
            if (!store.playbackActive) {
              store.playbackActive = true;
              store.playbackAt = Date.now();
            }
          }
          store.markPlayback = markPlayback;

          if (!store.playbackObserver) {
            store.playbackObserver = true;
            function messageMeansPlaying(data, fromFrame) {
              if (!fromFrame || !data || typeof data !== 'object') return false;
              var type = String(data.type || '');
              var payload = data.data && typeof data.data === 'object' ? data.data : data;
              var event = String(payload.event || '');
              if (/^cinesrc:(play|playing|timeupdate)${'$'}/i.test(type)) {
                return type !== 'cinesrc:timeupdate' || Number(data.currentTime) > 0;
              }
              if (type === 'PLAYER_EVENT' || data.ns === 'anipm.player') {
                if (/^(play|playing)${'$'}/i.test(event)) return true;
                return /^timeupdate${'$'}/i.test(event) &&
                  (payload.playing === true || Number(payload.currentTime) > 0);
              }
              return /^(vidfast|player)[:_-](play|playing)${'$'}/i.test(type);
            }
            try {
              window.addEventListener('message', function (e) {
                try {
                  if (messageMeansPlaying(e.data, !!e.source && e.source !== window)) markPlayback();
                } catch (err) { }
              }, true);
            } catch (e) { }
            try {
              document.addEventListener('play', markPlayback, true);
              document.addEventListener('playing', markPlayback, true);
              document.addEventListener('timeupdate', function (e) {
                try {
                  if (e.target && !e.target.paused && e.target.currentTime > 0) markPlayback();
                } catch (err) { }
              }, true);
            } catch (e) { }
          }

          // Muted/autoplay embeds may be playing before our event listeners were installed.
          try {
            var nodes = document.querySelectorAll('video, audio');
            for (var n = 0; n < nodes.length; n++) {
              if (!nodes[n].paused && (nodes[n].currentTime > 0 || nodes[n].readyState >= 3)) {
                markPlayback();
              }
            }
          } catch (e) { }
        })();
    """.trimIndent()

    /**
     * Silences the page's own player when CloudStream takes over playback.
     *
     * WebView.onPause() is not enough for every HTML5 player: some keep an audio track alive and
     * some restart on visibility changes. Pause the DOM nodes and the common JS player APIs, then
     * keep them paused until the user deliberately interacts with the browser again.
     */
    val pauseMediaScript: String = """
        (function () {
          var suspendedKey = '__CS_BROWSER_MEDIA_SUSPENDED__';
          window[suspendedKey] = true;

          function pauseNode(node) {
            if (!node) return;
            try { node.pause(); } catch (e) { }
            try { node.muted = true; } catch (e) { }
          }

          function pauseDocument(doc) {
            try {
              if (!doc) return;
              var nodes = doc.querySelectorAll('video, audio');
              for (var i = 0; i < nodes.length; i++) pauseNode(nodes[i]);
            } catch (e) { }
          }

          pauseDocument(document);
          try {
            var frames = document.querySelectorAll('iframe');
            for (var f = 0; f < frames.length; f++) {
              pauseDocument(frames[f].contentDocument);
              try { frames[f].contentWindow.postMessage('__CS_BROWSER_PAUSE__', '*'); } catch (e) { }
            }
          } catch (e) { }

          // MSE/DASH/HLS libraries keep their own transport alongside the DOM node.
          try {
            if (typeof window.jwplayer === 'function') {
              var jw = window.jwplayer();
              if (jw && typeof jw.pause === 'function') jw.pause();
            }
          } catch (e) { }
          try {
            var names = ['player', 'videoPlayer', 'hls', 'dashPlayer', 'plyr', 'videojs',
              'artplayer', 'APlayer', 'jwplayerInstance', '__PA_PLAYER__'];
            for (var n = 0; n < names.length; n++) {
              var p = window[names[n]];
              if (!p) continue;
              if (typeof p.pause === 'function') { try { p.pause(); } catch (e) { } }
              if (p.video) pauseNode(p.video);
              if (p.element) pauseNode(p.element);
            }
          } catch (e) { }

          // A capture listener stops sites that call play() again from a timer or on visibility
          // change. The suspension is lifted on a real user gesture, so returning to the browser
          // never silently restarts the site player while CloudStream is still playing.
          if (!window.__CS_BROWSER_PAUSE_LISTENER__) {
            window.__CS_BROWSER_PAUSE_LISTENER__ = true;
            document.addEventListener('play', function (e) {
              if (window[suspendedKey]) pauseNode(e.target);
            }, true);
            var clearSuspension = function () { window[suspendedKey] = false; };
            document.addEventListener('pointerdown', clearSuspension, true);
            document.addEventListener('touchstart', clearSuspension, true);
            document.addEventListener('keydown', clearSuspension, true);
          }
        })();
    """.trimIndent()

    /**
     * Evaluated in the page. Returns a JSON snapshot of the current URL, playback state and all
     * media URLs the page exposes. No native method is exposed to page JavaScript.
     */
    val jsSnapshotScript: String = playbackObserverScript + """
        (function () {
          var media = [];
          var store = window.__CS_BROWSER_MEDIA__;
          if (!store) {
            store = { extra: [], playbackActive: false, playbackAt: 0, drmScheme: '' };
            try { window.__CS_BROWSER_MEDIA__ = store; } catch (e) { }
          }
          // PlayDrive seals stream URLs as `pa!~base64url(xor(url, sealKey))`. The page decrypts
          // them before playback; mirroring that here lets CloudStream offer the same stream
          // without loading the site's own player.
          function decodeSealed(value) {
            try {
              var text = String(value || '');
              if (text.indexOf('pa!~') !== 0) return text;
              var sealKey = window.__PA_SEAL_KEY__ || 'pa4u-stream-seal-v1';
              var body = text.substring(4).replace(/-/g, '+').replace(/_/g, '/');
              while (body.length % 4) body += '=';
              var raw = atob(body);
              var out = '';
              for (var i = 0; i < raw.length; i++) {
                out += String.fromCharCode(raw.charCodeAt(i) ^ sealKey.charCodeAt(i % sealKey.length));
              }
              return out;
            } catch (e) { return String(value || ''); }
          }
          function schemeOf(value) {
            try {
              var text = String(value || '').toLowerCase();
              if (/playready|9a04f079/.test(text)) return 'playready';
              if (/clearkey|clear key|1077efec/.test(text)) return 'clearkey';
              if (/widevine|edef8ba9/.test(text)) return 'widevine';
            } catch (e) { }
            return '';
          }
          function add(value, type, key, fallback, playing, license, duration, scheme) {
            try {
              if (!value) return;
              var text = decodeSealed(value);
              if (text.indexOf('blob:') === 0 || text.indexOf('data:') === 0) return;
              if (!/^https?:\/\//i.test(text)) return;
              var found = null;
              for (var i = 0; i < media.length; i++) {
                if (media[i].url === text) { found = media[i]; break; }
              }
              if (!found) {
                found = { url: text, type: '', drm: '', drmScheme: '', license: '', fallback: !!fallback, playing: false };
                media.push(found);
              }
              if (type && !found.type) found.type = type;
              if (key && !found.drm) found.drm = key;
              if (scheme && !found.drmScheme) found.drmScheme = scheme;
              if (license && !found.license) found.license = license;
              if (fallback) found.fallback = true;
              if (playing) {
                found.playing = true;
                // A <video> inside a same-origin iframe cannot bubble its `play` event to
                // the observer installed in the top document. Record playback from the
                // snapshot as well so autoplay and Continue Watching still see it.
                try { if (store && store.markPlayback) store.markPlayback(); } catch (e) { }
              }
              if (duration && !found.duration) found.duration = duration;
            } catch (e) { }
          }
          function absolute(value) {
            try { return new URL(value, location.href).href; } catch (e) { return value; }
          }
          function thumbnail() {
            try {
              var selectors = [
                'meta[property="og:image:secure_url"]',
                'meta[property="og:image"]',
                'meta[name="twitter:image"]',
                'meta[property="twitter:image"]',
                'link[rel="image_src"]',
                'video[poster]'
              ];
              for (var s = 0; s < selectors.length; s++) {
                var nodes = document.querySelectorAll(selectors[s]);
                for (var i = 0; i < nodes.length; i++) {
                  var el = nodes[i];
                  var value = el.getAttribute('content') || el.getAttribute('href') ||
                    el.getAttribute('poster') || '';
                  if (!value) continue;
                  var url = absolute(value.trim());
                  if (/^https?:\/\//i.test(url)) return url;
                }
              }
            } catch (e) { }
            return '';
          }
          function looksLikeMedia(name) {
            return /\.(m3u8|m3u|mpd|mp4|m4v|webm|mkv|mov|mp3|m4a|aac|ogg|opus|flac)(\?|#|\/|${'$'})/i.test(name) ||
              /videoplayback|(?:^|[?&])(?:f|format|file|type)=[^&]*m3u8|(?:^|[?&])(?:f|format|file|type)=[^&]*mpd|\/hls\/|\/dash\//i.test(name);
          }
          function typeFromUrl(name) {
            if (/\.m3u8?(\?|#|\/|${'$'})/i.test(name) || /\/hls\//i.test(name) ||
                /(?:^|[?&])(?:f|format|file|type)=[^&]*m3u8/i.test(name)) return 'hls';
            if (/\.mpd(\?|#|\/|${'$'})/i.test(name) || /\/dash\//i.test(name) ||
                /(?:^|[?&])(?:f|format|file|type)=[^&]*mpd/i.test(name)) return 'dash';
            if (/\.mp4(\?|#|\/|${'$'})/i.test(name)) return 'mp4';
            if (/\.webm(\?|#|\/|${'$'})/i.test(name)) return 'webm';
            return '';
          }
          function walkConfig(value, depth, seen) {
            if (!value || typeof value !== 'object' || depth > 4) return;
            for (var s = 0; s < seen.length; s++) if (seen[s] === value) return;
            seen.push(value);
            for (var key in value) {
              try {
                var child = value[key];
                if (typeof child === 'string') child = decodeSealed(child);
                var lower = typeof child === 'string' ? key.toLowerCase() : '';
                if (typeof child === 'string') {
                  var detected = schemeOf(lower + ' ' + child);
                  if (detected && !store.drmScheme) store.drmScheme = detected;
                }
                if (typeof child === 'string' && /^https?:\/\//i.test(child)) {
                  if (/^(license|licenseurl|license_url|keyurl|key_url)${'$'}/.test(lower) ||
                      /widevine|playready|clearkey/i.test(lower + ' ' + child)) {
                    store.license = absolute(child);
                  }
                  if (/^(src|url|file|master|hls|hls2|hls3|hls4|mp4|dash|stream|link|m3u8_url|video_url|hls_url)${'$'}/.test(lower) ||
                      /\.(m3u8|mpd|mp4|webm)(\?|#|${'$'})/i.test(child)) {
                    var hint = /hls|m3u8/i.test(lower + ' ' + child) ? 'hls'
                      : (/dash|mpd/i.test(lower + ' ' + child) ? 'dash' : '');
                    add(absolute(child), hint, '', false, false, '', 0,
                      schemeOf(lower + ' ' + child));
                  }
                } else if (child && typeof child === 'object') {
                  walkConfig(child, depth + 1, seen);
                }
              } catch (e) { }
            }
          }

          // PlayDrive keeps the current episode in two sealed globals. Walk them explicitly so a
          // later script update cannot hide the stream behind a different key name or depth.
          function scanPlayDrive(win) {
            try {
              var play = win && win.__PA_PLAY__;
              if (play && play.ok) {
                if (play.item && play.item.video_url) {
                  add(absolute(decodeSealed(play.item.video_url)), 'hls', '');
                }
                var streams = play.streams || [];
                for (var i = 0; i < streams.length; i++) {
                  var raw = streams[i].m3u8_url || streams[i].video_url ||
                    streams[i].hls_url || streams[i].hls || streams[i].url;
                  if (raw) add(absolute(decodeSealed(raw)), 'hls', '', !!streams[i].fallback);
                }
              }
              var series = win && (win.__PA_SERIES__ || win.__PA_SERIES_DEMO__);
              if (series && series.hls) add(absolute(decodeSealed(series.hls)), 'hls', '');
            } catch (e) { }
          }

          function scanWindow(win) {
            try {
              scanPlayDrive(win);
              var doc = win && win.document;
              if (doc) {
                var nodes = doc.querySelectorAll('video, audio, source');
                for (var n = 0; n < nodes.length; n++) {
                  var el = nodes[n];
                  var isPlaying = !el.paused && (el.currentTime > 0 || el.readyState >= 3);
                  var dur = 0;
                  try {
                    if (isFinite(el.duration) && el.duration > 0) dur = el.duration;
                  } catch (e) { }
                  add(absolute(el.currentSrc), '', '', false, isPlaying, '', dur);
                  add(absolute(el.src), el.type || '', '', false, isPlaying, '', dur);
                }

                // Players often park the real source in data-* attributes until playback starts.
                var attrNodes = doc.querySelectorAll(
                  '[src],[href],[data-src],[data-url],[data-video],[data-hls],' +
                  '[data-m3u8],[data-mpd],[data-dash],[data-mp4],[data-file],[data-stream],' +
                  '[data-source],[data-playback]'
                );
                var attrs = ['src', 'href', 'data-src', 'data-url', 'data-video', 'data-hls',
                  'data-m3u8', 'data-mpd', 'data-dash', 'data-mp4', 'data-file', 'data-stream',
                  'data-source', 'data-playback'];
                for (var i = 0; i < attrNodes.length; i++) {
                  for (var a = 0; a < attrs.length; a++) {
                    var raw = attrNodes[i].getAttribute(attrs[a]);
                    if (!raw) continue;
                    var resolved = absolute(raw);
                    if (looksLikeMedia(resolved)) add(resolved, typeFromUrl(resolved), '');
                  }
                }

                // Inline player configs frequently contain plain stream URLs in script text.
                var scripts = doc.querySelectorAll('script:not([src])');
                for (var s = 0; s < scripts.length; s++) {
                  var text = (scripts[s].textContent || '').replace(/\\\//g, '/');
                  var re = /(?:https?:)?\/\/[^\s"'<>]+?\.(?:m3u8|mpd|mp4|m4v|webm|mkv|mov)(?:\/[^\s"'<>]*)?(?:\?[^\s"'<>]*)?/gi;
                  var match;
                  while ((match = re.exec(text))) {
                    var found = absolute(match[0]);
                    add(found, typeFromUrl(found), '');
                  }
                }
              }
            } catch (e) { }
            try {
              var entries = win && win.performance && win.performance.getEntriesByType
                ? win.performance.getEntriesByType('resource') : [];
              for (var p = 0; p < entries.length; p++) {
                var name = entries[p].name || '';
                if (looksLikeMedia(name)) add(absolute(name), typeFromUrl(name), '');
              }
            } catch (e) { }
            try {
              var pd = win && win.__PD2;
              if (pd) {
                add(pd.master, 'hls', '');
                add(pd.mp4, 'mp4', '');
                var eps = pd.episodes || [];
                for (var e = 0; e < eps.length; e++) {
                  add(eps[e].master, 'hls', '');
                  add(eps[e].mp4, 'mp4', '');
                }
              }
            } catch (e) { }
            try {
              var roots = ['__PD2', '__NEXT_DATA__', '__NUXT__', '__PLAYER_CONFIG__',
                'playerConfig', 'videoData', 'jwplayerConfig',
                // HDStream4u keeps the packed JWPlayer sources in a global `links` object.
                'links',
                // PlayDrive stores sealed stream URLs in this page-owned config object.
                // __PA_SERIES__ is scanned explicitly by scanPlayDrive so other episodes are not
                // added as current candidates.
                '__PA_PLAY__'];
              for (var r = 0; r < roots.length; r++) {
                try { walkConfig(win[roots[r]], 0, []); } catch (e) { }
              }
            } catch (e) { }
            // Generic fallback: inspect any global whose name suggests media/player state. This
            // catches site-specific globals without hardcoding one host per player library.
            try {
              var keys = Object.keys(win);
              for (var k = 0; k < keys.length && k < 400; k++) {
                var key = keys[k];
                if (/media|video|player|stream|hls|m3u8|dash|mpd|source|config|links|playlist|item/i.test(key)) {
                  try { walkConfig(win[key], 0, []); } catch (e) { }
                }
              }
            } catch (e) { }
            // Expose the URLs JWPlayer already loaded, without forcing the site player to start.
            try {
              if (typeof win.jwplayer === 'function') {
                var jw = win.jwplayer();
                if (jw && typeof jw.getPlaylist === 'function') walkConfig(jw.getPlaylist(), 0, []);
                if (jw && typeof jw.getConfig === 'function') walkConfig(jw.getConfig(), 0, []);
              }
            } catch (e) { }
          }

          // SPORTLINK-style pages keep their stream list in a JSON feed and start playback
          // through Shaka/JW, so the URL never lands in a <source> element. Resolve the feed
          // once, then let later snapshots pick it up from the page-owned store.
          try {
            if (/footlinks\.pages\.dev/i.test(location.host)) {
              if (!/watch/i.test(location.hash)) {
                store.extra = [];
                store.footlinksHash = '';
                store.footlinksStarted = false;
              } else if (store.footlinksHash !== location.hash) {
                store.footlinksHash = location.hash;
                store.extra = [];
                store.footlinksStarted = false;
              }
            }
            if (/footlinks\.pages\.dev/i.test(location.host) &&
                /watch/i.test(location.hash) && !store.footlinksStarted) {
              store.footlinksStarted = true;
              var html = document.documentElement.outerHTML;
              var feedMatch = html.match(/const\s+DATA_URL\s*=\s*["']([^"']+)["']/);
              var idMatch = location.hash.match(/[?&]id=([^&]+)/);
              var streamMatch = location.hash.match(/[?&]stream=(\d+)/);
              if (feedMatch && idMatch) {
                var wantedId = decodeURIComponent(idMatch[1]);
                fetch(feedMatch[1], { cache: 'no-store' })
                  .then(function (r) { return r.json(); })
                  .then(function (data) {
                    var list = Array.isArray(data) ? data : (data && data.events) || [];
                    var event = null;
                    for (var i = 0; i < list.length; i++) {
                      if (String(list[i].id) === wantedId) { event = list[i]; break; }
                    }
                    if (!event || !event.streams || !event.streams.length) return;
                    var index = streamMatch ? parseInt(streamMatch[1], 10) : 0;
                    if (!isFinite(index) || index < 0 || index >= event.streams.length) index = 0;
                    for (var s = 0; s < event.streams.length; s++) {
                      var stream = event.streams[s];
                      var link = String(stream.link || '').split('|')[0].trim();
                      if (!link) continue;
                      var st = String(stream.type || '').toLowerCase();
                      var type = st === 'hls' || st === 'm3u8' || /\.m3u8/i.test(link) ? 'hls'
                        : (st === 'dash' || st === 'mpd' || /\.mpd/i.test(link) ? 'dash' : '');
                      var key = String(stream.api || stream.key || '').trim();
                      store.extra.push({
                        url: absolute(link),
                        type: type,
                        drm: key,
                        drmScheme: schemeOf(String(stream.drm_scheme || stream.drmScheme || stream.scheme || '')),
                        fallback: s !== index
                      });
                    }
                    if (store.extra.length > 20) store.extra.shift();
                  })
                  .catch(function () { });
              }
            }
          } catch (e) { }

          // TubeCorp/txxx embeds (for example bigbootytube.net -> videotxxx.com) never put the
          // stream in the top-level DOM. The iframe asks /api/videofile.php for a base164-packed
          // URL and hands that to JWPlayer. The API allows CORS and the iframe src is readable
          // from the parent, so mirror that decoding here and offer the real file to the user.
          try {
            function decodeBase164(value) {
              var alphabet = "\u0410\u0412\u0421D\u0415FGHIJKL\u041CNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789.,~";
              var text = String(value || '').replace(/[^\u0410\u0412\u0421\u0415\u041CA-Za-z0-9.,~]/g, '');
              var out = '';
              var i = 0;
              while (i + 3 < text.length) {
                var a = alphabet.indexOf(text.charAt(i++));
                var b = alphabet.indexOf(text.charAt(i++));
                var c = alphabet.indexOf(text.charAt(i++));
                var d = alphabet.indexOf(text.charAt(i++));
                if (a < 0 || b < 0 || c < 0 || d < 0) break;
                var first = (a << 2) | (b >> 4);
                var second = ((15 & b) << 4) | (c >> 2);
                var third = ((3 & c) << 6) | d;
                out += String.fromCharCode(first);
                if (c !== 64) out += String.fromCharCode(second);
                if (d !== 64) out += String.fromCharCode(third);
              }
              try { return decodeURIComponent(escape(out)); } catch (e) { return out; }
            }
            if (!store.txxxFetched) store.txxxFetched = {};
            function collectTxxx() {
              var found = [];
              function from(text) {
                var re = /(?:https?:)?\/\/(?:www\.)?(?:videotxxx\.com|txxx\.(?:com|me))\/(?:embed|videos)\/(\d+)/i;
                var match = re.exec(String(text || ''));
                if (!match) return;
                var id = match[1];
                for (var j = 0; j < found.length; j++) if (found[j].id === id) return;
                var origin;
                try { origin = new URL(match[0], location.href).origin; } catch (e) { return; }
                found.push({ id: id, origin: origin });
              }
              from(location.href);
              try {
                var frames = document.querySelectorAll('iframe[src]');
                for (var i = 0; i < frames.length; i++) from(frames[i].getAttribute('src'));
              } catch (e) { }
              return found;
            }
            function fetchTxxx(id, origin) {
              if (!id || !origin || store.txxxFetched[id]) return;
              store.txxxFetched[id] = true;
              var endpoint = origin.replace(/\/$/, '') +
                '/api/videofile.php?video_id=' + encodeURIComponent(id) + '&lifetime=86400';
              fetch(endpoint, { cache: 'no-store', credentials: 'omit' })
                .then(function (response) { return response.ok ? response.json() : null; })
                .then(function (list) {
                  if (!Array.isArray(list)) return;
                  for (var k = 0; k < list.length; k++) {
                    var raw = list[k] && (list[k].video_url || list[k].videoUrl);
                    var decoded = decodeBase164(raw);
                    if (!/^https?:\/\//i.test(decoded)) {
                      decoded = (decoded.charAt(0) === '/' ? origin : origin + '/') + decoded;
                    }
                    if (!/^https?:\/\//i.test(decoded)) continue;
                    var type = /m3u8/i.test(decoded) ? 'hls' : 'mp4';
                    add(decoded, type, '', false, false, '');
                    store.extra.push({ url: decoded, type: type, fallback: k > 0 });
                  }
                  if (store.extra.length > 40) store.extra.splice(0, store.extra.length - 40);
                })
                .catch(function () { store.txxxFetched[id] = false; });
            }
            var txxxSources = collectTxxx();
            for (var t = 0; t < txxxSources.length; t++) {
              fetchTxxx(txxxSources[t].id, txxxSources[t].origin);
            }
          } catch (e) { }

          try {
            for (var s = 0; s < store.extra.length; s++) {
              add(store.extra[s].url, store.extra[s].type, store.extra[s].drm,
                store.extra[s].fallback, false, '', 0, store.extra[s].drmScheme);
            }
          } catch (e) { }
          scanWindow(window);
          var hostedLinks = [];
          try {
            var frames = document.querySelectorAll('iframe');
            for (var f = 0; f < frames.length; f++) {
              try { scanWindow(frames[f].contentWindow); } catch (e) { }
            }
          } catch (e) { }
          try {
            var hrefs = document.querySelectorAll('iframe[src],a[href]');
            for (var h = 0; h < hrefs.length && hostedLinks.length < 200; h++) {
              var u = absolute(hrefs[h].getAttribute('src') || hrefs[h].getAttribute('href') || '');
              if (u && hostedLinks.indexOf(u) < 0) hostedLinks.push(u);
            }
          } catch (e) { }

          try {
            return JSON.stringify({
              page: location.href,
              media: media,
              links: hostedLinks,
              playbackActive: !!store.playbackActive,
              playbackAt: store.playbackAt || 0,
              license: store.license || '',
              drmScheme: store.drmScheme || '',
              image: thumbnail()
            });
          } catch (e) {
            return JSON.stringify({
              page: location.href,
              media: [],
              links: [],
              playbackActive: !!store.playbackActive,
              playbackAt: store.playbackAt || 0,
              license: store.license || '',
              drmScheme: store.drmScheme || '',
              image: thumbnail()
            });
          }
        })();
    """.trimIndent()
}
