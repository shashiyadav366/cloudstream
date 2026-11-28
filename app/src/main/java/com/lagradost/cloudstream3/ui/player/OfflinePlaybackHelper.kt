package com.lagradost.cloudstream3.ui.player

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.webkit.CookieManager
import androidx.core.content.ContextCompat.getString
import androidx.core.net.toUri
import androidx.navigation.NavOptions
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.actions.temp.CloudStreamPackage
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.ui.browser.BrowserHistory
import com.lagradost.cloudstream3.ui.browser.BrowserRecentMediaStore
import com.lagradost.cloudstream3.ui.browser.BrowserUrls
import com.lagradost.cloudstream3.ui.browser.CompanionAudio
import com.lagradost.cloudstream3.ui.browser.DetectedMedia
import com.lagradost.cloudstream3.ui.browser.DrmScheme
import com.lagradost.cloudstream3.ui.browser.HostedLinkResolver
import com.lagradost.cloudstream3.ui.browser.MediaKind
import com.lagradost.cloudstream3.ui.browser.MediaSniffer
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.PLAYREADY_DRM_UUID
import com.lagradost.cloudstream3.utils.STANDALONE_MEDIA_API_NAME
import com.lagradost.cloudstream3.utils.WIDEVINE_DRM_UUID
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.evalJs
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.LinkBlocker
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.safefile.SafeFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Locale

/**
 * Feeds a browser-detected stream into CloudStream's own player.
 *
 * ClearKey streams need a DrmExtractorLink rather than the plain MinimalVideoLink path, so
 * every browser play path uses this generator. Browser videos are not written to the shared
 * Continue Watching history.
 */
class BrowserMediaLinkGenerator(
    private val url: String,
    private val name: String,
    private val kind: MediaKind,
    private val mimeType: String,
    private val headers: Map<String, String>,
    private val quality: Int,
    private val drmKey: String?,
    private val drmScheme: DrmScheme? = null,
    private val drmLicenseUrl: String? = null,
    private val drmLicenseHeaders: Map<String, String> = emptyMap(),
    private val audioTracks: List<CompanionAudio> = emptyList(),
    private val posterUrl: String? = null,
    /** Browser page that exposed this stream, used to renew short-lived signed URLs. */
    private val sourcePageUrl: String? = null,
    /** Original browser link used for browser-only history when an extractor rewrites the URL. */
    private val historyUrl: String? = null,
    /** Hosted share pages must be resolved by CloudStream extractors before playback. */
    private val extractHosted: Boolean = false,
    id: Int?,
) : NoVideoGenerator(id) {
    /** Key used by browser history and resume; never the rewritten CDN URL. */
    val browserHistoryUrl: String get() = historyUrl?.takeIf { it.isNotBlank() } ?: url

    override suspend fun generateLinks(
        clearCache: Boolean,
        sourceTypes: Set<ExtractorLinkType>,
        callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
        subtitleCallback: (SubtitleData) -> Unit,
        offset: Int,
        isCasting: Boolean
    ): Boolean {
        if (extractHosted) {
            var emitted = false
            loadExtractor(
                url,
                sourcePageUrl,
                { subtitle -> subtitleCallback(PlayerSubtitleHelper.getSubtitleData(subtitle)) }
            ) { link ->
                emitted = true
                callback(link to null)
            }
            // Re-run on refresh too: hosted links rotate their signed CDN URLs.
            if (emitted) return true
        }

        val type = when (kind) {
            MediaKind.HLS -> ExtractorLinkType.M3U8
            MediaKind.DASH -> ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }
        // Re-resolution after HTTP 403 asks this generator for fresh links. Provider generators
        // re-run their extractor; a browser link has no extractor, but its source page usually
        // contains a renewed signed URL, so read that instead of replaying the dead token.
        val (playableUrl, playableHeaders) = if (clearCache && !sourcePageUrl.isNullOrBlank()) {
            OfflinePlaybackHelper.refreshSignedMedia(url, sourcePageUrl, headers)
                ?: (url to headers)
        } else url to headers
        val referer = playableHeaders.entries.firstOrNull {
            it.key.equals("Referer", ignoreCase = true)
        }?.value.orEmpty()
        val parts = drmKey?.split(':', limit = 2)?.map { it.trim().removePrefix("0x") }

        // A video-only HLS/DASH variant has no audio track of its own. CloudStream's player
        // already merges ExtractorLink.audioTracks into the video, exactly like YouTube's
        // separate audio streams, so attach the URLs captured by the browser here.
        val videoHeaders = playableHeaders
        val audioFiles = audioTracks.mapNotNull { track ->
            runCatching {
                newAudioFile(track.url) {
                    headers = videoHeaders + track.headers
                }
            }.getOrNull()
        }

        val clearKey = if (parts?.size == 2) {
            runCatching { hexToBase64Url(parts[0]) to hexToBase64Url(parts[1]) }.getOrNull()
        } else null
        // ClearKey with explicit kid/key is handled below. A ClearKey license URL without key
        // material has no local key callback, so keep the existing license-server fallback.
        val licenseUuid = when (drmScheme) {
            DrmScheme.PLAYREADY -> PLAYREADY_DRM_UUID
            else -> WIDEVINE_DRM_UUID
        }

        if (clearKey != null) {
            callback(
                newDrmExtractorLink(
                    source = "Browser",
                    name = name,
                    url = playableUrl,
                    type = type,
                    uuid = CLEARKEY_DRM_UUID,
                ) {
                    this.headers = playableHeaders
                    this.quality = quality
                    this.referer = referer
                    this.audioTracks = audioFiles
                    this.mimeType = mimeType
                    this.posterUrl = posterUrl
                    this.kid = clearKey.first
                    this.key = clearKey.second
                    this.kty = "oct"
                } to null
            )
        } else if (!drmLicenseUrl.isNullOrBlank()) {
            // Widevine/PlayReady streams need the license endpoint the source site used. The
            // browser captures it from the page's own player request and caches it with the media.
            callback(
                newDrmExtractorLink(
                    source = "Browser",
                    name = name,
                    url = playableUrl,
                    type = type,
                    uuid = licenseUuid,
                ) {
                    this.headers = playableHeaders
                    this.quality = quality
                    this.referer = referer
                    this.audioTracks = audioFiles
                    this.mimeType = mimeType
                    this.posterUrl = posterUrl
                    this.licenseUrl = drmLicenseUrl
                    this.keyRequestParameters = HashMap(drmLicenseHeaders)
                } to null
            )
        } else {
            callback(
                newExtractorLink(
                    source = "Browser",
                    name = name,
                    url = playableUrl,
                    type = type,
                ) {
                    this.headers = playableHeaders
                    this.quality = quality
                    this.referer = referer
                    this.audioTracks = audioFiles
                    this.mimeType = mimeType
                    this.posterUrl = posterUrl
                } to null
            )
        }
        return true
    }

    private fun hexToBase64Url(value: String): String {
        require(value.length % 2 == 0 && value.isNotBlank())
        val bytes = ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
        return Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }
}

object OfflinePlaybackHelper {
    /**
     * Pop any existing player off the nav back stack before pushing the new one,
     * keeping the stack flat (at most one player at a time). This prevents an
     * OOM when many files are opened in sequence via DownloadedPlayerActivity.
     */
    private val replacePlayerNavOptions = NavOptions.Builder()
        .setPopUpTo(R.id.navigation_player, inclusive = true, saveState = false)
        .build()

    fun playLink(activity: Activity, url: String) = playLink(activity, url, null, null)

    fun playLink(activity: Activity, url: String, referer: String?, name: String?) {
        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                LinkGenerator(
                    listOf(
                        BasicLink(url, name)
                    ),
                    refererUrl = referer,
                    id = url.hashCode()
                ), 0
            ),
            replacePlayerNavOptions
        )
    }

    @Serializable
    private data class StandaloneMediaCache(
        val url: String,
        val name: String,
        val mimeType: String,
        val headers: Map<String, String>,
        val quality: Int,
        val drmKey: String? = null,
        val drmScheme: DrmScheme? = null,
        val drmLicenseUrl: String? = null,
        val drmLicenseHeaders: Map<String, String> = emptyMap(),
        /** Companion audio must be cached too, or Continue Watching reopens a silent video. */
        val audioTracks: List<CompanionAudio> = emptyList(),
        /** Page image used by the standalone Continue Watching card. */
        val thumbnailUrl: String? = null,
        /** Source page used to renew signed URLs when the token expires. */
        val sourcePageUrl: String? = null,
    )

    private const val BROWSER_MEDIA_CACHE_PREFIX = "browser_standalone_media_"

    /** Never matched: media URLs are collected through WebViewResolver.additionalUrls instead. */
    private val NO_INTERCEPT = Regex("(?!)")

    private const val HIDDEN_WEBVIEW_TIMEOUT_MS = 30_000L

    /**
     * Warms the fresh signed manifest before the player is pointed at it. The CDN's signed
     * cookies are issued by this response, so a prefetch also gives Media3's next playlist
     * refresh everything it needs without a visible stall.
     */
    suspend fun prefetchSignedMedia(link: ExtractorLink): ExtractorLink? = runCatching {
        val response = app.get(
            link.url,
            headers = link.headers + mapOf("Range" to "bytes=0-"),
        )
        val successful = response.okhttpResponse.isSuccessful
        // The fresh master's response mints the CDN cookies that authorize variants/segments.
        // They must be stored before the player loads this host, or a host change reload 403s.
        val setCookies = response.okhttpResponse.headers("Set-Cookie")
        response.okhttpResponse.close()
        if (!successful) return@runCatching null

        if (setCookies.isNotEmpty()) {
            withContext(Dispatchers.Main) {
                runCatching {
                    val jar = CookieManager.getInstance()
                    setCookies.forEach { jar.setCookie(link.url, it) }
                }
            }
            val jarCookie = runCatching { CookieManager.getInstance().getCookie(link.url) }
                .getOrNull()
            val existing = StreamRequestContext.findHeader(link.headers, "Cookie")
            StreamRequestContext.mergeCookieHeaders(existing, jarCookie)
                ?.takeIf { it.isNotBlank() }
                ?.let { merged ->
                    val key = link.headers.keys.firstOrNull { it.equals("Cookie", true) }
                        ?: "Cookie"
                    // ExtractorLink is an open class, not a data class; update its mutable header
                    // map instead of relying on copy().
                    link.headers = link.headers + (key to merged)
                    return@runCatching link
                }
        }
        link
    }.getOrNull()

    /**
     * Idempotent start script for the hidden renewal WebView. The provider issues the signed manifest
     * only after its player starts, so replay the same user gesture the browser used. The script is
     * injected on every intercepted request by WebViewResolver; the guard keeps it harmless.
     */
    private val HIDDEN_REPLAY_SCRIPT = """
        (function () {
          if (window.__CS_RENEWAL_STARTED__) return;
          window.__CS_RENEWAL_STARTED__ = true;
          function start() {
            try {
              var videos = document.querySelectorAll('video');
              for (var i = 0; i < videos.length; i++) {
                try { videos[i].muted = true; } catch (e) { }
                try { var p = videos[i].play(); if (p && p.catch) p.catch(function () {}); } catch (e) { }
              }
              var selectors = [
                'button[aria-label*="play" i]', 'button[title*="play" i]',
                'button[data-testid*="play" i]', '[class*="play-button" i]',
                '[class*="playButton" i]', '[data-testid*="play" i]'
              ];
              for (var s = 0; s < selectors.length; s++) {
                var nodes = document.querySelectorAll(selectors[s]);
                for (var j = 0; j < nodes.length; j++) {
                  try { nodes[j].click(); } catch (e) { }
                }
              }
            } catch (e) { }
          }
          try { start(); } catch (e) { }
          setTimeout(start, 1200);
          setTimeout(start, 3000);
        })();
    """.trimIndent()

    /**
     * Opens media found by the in-app browser in CloudStream's own player.
     *
     * Headers, cookies, Referer and User-Agent are passed through the existing MinimalLinkGenerator
     * contract, so no separate ExoPlayer implementation is needed. The same details are cached so
     * reopening the Continue Watching card keeps working.
     */
    fun playBrowserMedia(
        activity: Activity,
        media: DetectedMedia,
        title: String,
        audioTracks: List<CompanionAudio> = emptyList(),
        thumbnailUrl: String? = null,
    ): Boolean {
        if (LinkBlocker.isBlocked(media.url)) return false
        val headers = browserHeaders(media)
        val quality = getQualityFromName(media.quality)
        val name = title.trim().ifBlank { media.name ?: media.url }
        val mimeType = MediaSniffer.mimeTypeFor(media.kind)
        val companionAudio = audioTracks.asSequence()
            .filter { it.url != media.url && it.url.isNotBlank() }
            .filterNot { LinkBlocker.isBlocked(it.url) }
            .distinctBy { it.url }
            .take(4)
            .toList()

        setKey(
            BROWSER_MEDIA_CACHE_PREFIX + media.url.hashCode(),
            StandaloneMediaCache(
                url = media.url,
                name = name,
                mimeType = mimeType,
                headers = headers,
                quality = quality,
                drmKey = media.drmKey,
                drmScheme = media.drmScheme,
                drmLicenseUrl = media.drmLicenseUrl,
                drmLicenseHeaders = media.drmLicenseHeaders,
                audioTracks = companionAudio,
                thumbnailUrl = thumbnailUrl,
                sourcePageUrl = media.pageUrl,
            )
        )

        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                BrowserMediaLinkGenerator(
                    url = media.url,
                    name = name,
                    kind = media.kind,
                    mimeType = mimeType,
                    headers = headers,
                    quality = quality,
                    drmKey = media.drmKey,
                    drmScheme = media.drmScheme,
                    drmLicenseUrl = media.drmLicenseUrl,
                    drmLicenseHeaders = media.drmLicenseHeaders,
                    audioTracks = companionAudio,
                    posterUrl = thumbnailUrl,
                    sourcePageUrl = media.pageUrl,
                    id = media.url.hashCode(),
                ), 0
            ),
            replacePlayerNavOptions
        )
        return true
    }

    /**
     * Opens a hosted link found or pasted inside the browser. These links are resolved by
     * extractors, but their history and resume position stay inside the browser only.
     */
    fun playBrowserHostedLink(
        activity: Activity,
        url: String,
        title: String,
        pageUrl: String? = null,
        thumbnailUrl: String? = null,
    ): Boolean {
        if (LinkBlocker.isBlocked(url)) return false
        val name = title.trim().ifBlank { HostedLinkResolver.displayNameFor(url) ?: url }
        val thumbnail = thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: HostedLinkResolver.thumbnailFor(url)
        BrowserRecentMediaStore.add(
            DetectedMedia(
                url = url,
                kind = MediaKind.VIDEO,
                pageUrl = pageUrl,
                name = name,
                thumbnailUrl = thumbnail,
                hosted = true,
            ),
            name,
            thumbnail,
        )
        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                BrowserMediaLinkGenerator(
                    url = url,
                    name = name,
                    kind = MediaKind.VIDEO,
                    mimeType = MediaSniffer.mimeTypeFor(MediaKind.VIDEO),
                    headers = emptyMap(),
                    quality = Qualities.Unknown.value,
                    posterUrl = thumbnail,
                    sourcePageUrl = pageUrl,
                    historyUrl = url,
                    extractHosted = true,
                    drmKey = null,
                    id = url.hashCode(),
                ), 0
            ),
            replacePlayerNavOptions
        )
        return true
    }

    /** True when this URL belongs to browser playback and must stay out of global history. */
    fun isBrowserMediaUrl(url: String): Boolean {
        if (url.isBlank()) return false
        if (BrowserRecentMediaStore.get(url) != null) return true
        if (BrowserHistory.getAll().any { BrowserUrls.samePage(it.url, url) }) return true
        return getKey<StandaloneMediaCache>(BROWSER_MEDIA_CACHE_PREFIX + url.hashCode()) != null
    }

    /** Removes Continue Watching cards written before browser links were fully isolated. */
    fun cleanupBrowserStandaloneHistory() {
        val browserUrls = (
            BrowserRecentMediaStore.getAll().map { it.url } +
                BrowserHistory.getAll().map { it.url }
            ).toHashSet()
        DataStoreHelper.getAllResumeStates()?.forEach { resume ->
            val headerKey = DataStoreHelper.headerCacheKey(resume.parentId, resume.sourcePlugin)
            val header =
                getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, headerKey)
                    ?: getKey<DownloadObjects.DownloadHeaderCached>(
                        DOWNLOAD_HEADER_CACHE_BACKUP,
                        headerKey
                    )
            if (header?.apiName != STANDALONE_MEDIA_API_NAME) return@forEach
            if (browserUrls.none { BrowserUrls.samePage(it, header.url) }) return@forEach
            DataStoreHelper.removeResumeWatching(
                parentId = resume.parentId,
                episodeId = resume.episodeId,
                url = header.url,
                sourcePlugin = resume.sourcePlugin,
            )
        }
    }

    private fun browserHeaders(media: DetectedMedia): Map<String, String> {
        // Never replay a Range captured from the site's player: the player and downloader choose
        // their own byte ranges, and bounded ranges are rejected by some signed workers.
        val headers = media.headers.toMutableMap().also { result ->
            result.keys.removeAll { name -> name.equals("Range", ignoreCase = true) }
        }
        if (!headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
            headers["User-Agent"] = USER_AGENT
        }
        MediaSniffer.refererFor(media.url, media.pageUrl)?.takeIf { it.isNotBlank() }
            ?.let { referer ->
                if (!headers.keys.any { it.equals("Referer", ignoreCase = true) }) {
                    headers["Referer"] = referer
                }
            }
        // MovieLinkBD's HLS worker checks Origin too. Keep it tied to the same MovieLinkBD page
        // used for the Referer so an unrelated tab can never become the request identity.
        MediaSniffer.movieLinkBdOrigin(media.url, media.pageUrl)?.let { headers.putIfAbsent("Origin", it) }
        // CloudFront requests for the provider are tied to the site origin. The signed cookies come from
        // the WebView session already stored in media.headers; these defaults complete the request.
        if (MediaSniffer.isSignedCdnUrl(media.url)) {
            headers.putIfAbsent("Origin", "https://www.hotstar.com")
            val savedReferer = headers.entries.firstOrNull {
                it.key.equals("Referer", ignoreCase = true)
            }?.value
            if (savedReferer.isNullOrBlank() || !MediaSniffer.isSignedCdnUrl(savedReferer)) {
                headers["Referer"] = "https://www.hotstar.com/"
            }
        }
        // AIV/Akamai DASH CDNs accept signed cookies only when the site origin is also present.
        // Derive it from the page that exposed the stream; never invent a foreign origin.
        if (MediaSniffer.isAivCdnUrl(media.url)) {
            val origin = media.pageUrl?.takeIf(MediaSniffer::isHttpUrl)?.let { page ->
                runCatching {
                    val uri = Uri.parse(page)
                    val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
                    "${uri.scheme}://$host"
                }.getOrNull()
            }
            origin?.takeIf { it.isNotBlank() }?.let { headers.putIfAbsent("Origin", it) }
        }
        // Signed googlevideo URLs are bound to the browser origin that requested them.
        val host = runCatching { Uri.parse(media.url).host }.getOrNull().orEmpty()
        if (host.endsWith("googlevideo.com", ignoreCase = true)) {
            headers.putIfAbsent("Origin", "https://www.youtube.com")
            if (!headers.keys.any { it.equals("Referer", ignoreCase = true) }) {
                headers["Referer"] = "https://www.youtube.com/"
            }
            headers["User-Agent"] = USER_AGENT
        }
        return headers
    }

    /**
     * Renews a `?md5=...&expires=...` signed media URL from the page that discovered it.
     *
     * nginx secure-link, CloudFront and Akamai-token URLs are short lived. Provider generators
     * re-run their extractor on HTTP 403; browser links have no extractor, so the source page is
     * the only place with a fresh token. Hosts may change between tokens (gosexpod serves
     * e2c/e7c/ef2c), so the URL is matched by path instead of host.
     */
    suspend fun refreshSignedMedia(
        currentUrl: String,
        sourcePageUrl: String?,
        currentHeaders: Map<String, String>,
    ): Pair<String, Map<String, String>>? {
        val page = sourcePageUrl?.takeIf(MediaSniffer::isHttpUrl) ?: return null
        if (page.equals(currentUrl, ignoreCase = true)) return null
        val current = runCatching { Uri.parse(currentUrl) }.getOrNull() ?: return null
        val currentMd5 = current.getQueryParameter("md5")
        // Signed live links may use an Akamai hdnea token (`st~exp~acl~hmac`) instead of
        // CloudFront Expires/Signature/Key-Pair-Id. Both need the same expiry-aware page re-read.
        if (currentMd5 == null && (
                MediaSniffer.isSignedCdnUrl(currentUrl) ||
                    MediaSniffer.isAivCdnUrl(currentUrl) ||
                    current.host?.endsWith("cloudfront.net", ignoreCase = true) == true ||
                    StreamLinkRenewal.signedExpiryMillis(currentUrl) != null
                )
        ) {
            return refreshExpiringSignedMedia(currentUrl, page, currentHeaders)
        }
        if (currentMd5 == null) return null
        val currentExpires = current.getQueryParameter("expires")?.toLongOrNull() ?: return null
        val currentPath = current.path?.trimEnd('/')?.lowercase(Locale.ROOT).orEmpty()
        if (currentPath.isBlank() || currentPath == "/") return null

        val pageHeaders = buildMap {
            put(
                "User-Agent",
                currentHeaders.entries.firstOrNull {
                    it.key.equals("User-Agent", ignoreCase = true)
                }?.value?.takeIf { it.isNotBlank() } ?: USER_AGENT
            )
            put("Referer", page)
            runCatching { CookieManager.getInstance().getCookie(page) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { put("Cookie", it) }
        }
        val html = runCatching { app.get(page, headers = pageHeaders).text }.getOrNull()
            ?: return null
        // Inline player configs and HTML attributes both embed these URLs. Decode the common
        // escaping forms before matching so a fresh token is not missed.
        val decoded = html.replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("&#38;", "&")
            .replace("&#x26;", "&", ignoreCase = true)

        val fresh = Regex("""(?:https?:)?//[^\s"'<>\\]+""")
            .findAll(decoded)
            .mapNotNull { match ->
                val raw = match.value.trimEnd(')', ']', '}', ',', ';')
                val absolute = when {
                    raw.startsWith("http://", ignoreCase = true) ||
                            raw.startsWith("https://", ignoreCase = true) -> raw
                    raw.startsWith("//") -> "https:$raw"
                    else -> return@mapNotNull null
                }
                val uri = runCatching { Uri.parse(absolute) }.getOrNull() ?: return@mapNotNull null
                if (uri.scheme?.equals("http", ignoreCase = true) != true &&
                    uri.scheme?.equals("https", ignoreCase = true) != true
                ) return@mapNotNull null
                if (uri.path?.trimEnd('/')?.lowercase(Locale.ROOT).orEmpty() != currentPath) {
                    return@mapNotNull null
                }
                val md5 = uri.getQueryParameter("md5") ?: return@mapNotNull null
                val expires = uri.getQueryParameter("expires")?.toLongOrNull()
                    ?: return@mapNotNull null
                if (expires <= currentExpires && md5.equals(currentMd5, ignoreCase = true)) {
                    return@mapNotNull null
                }
                Triple(expires, absolute, md5)
            }
            .maxByOrNull { it.first } ?: return null

        val freshUrl = fresh.second
        if (freshUrl == currentUrl) return null
        val freshHeaders = currentHeaders.toMutableMap().apply {
            put("Referer", page)
            if (none { it.key.equals("User-Agent", ignoreCase = true) }) {
                put("User-Agent", pageHeaders.getValue("User-Agent"))
            }
        }
        // Continue Watching still points at the old URL. Cache the renewed details under both
        // keys so replaying that card does not send the expired token back to the player.
        val oldCacheKey = BROWSER_MEDIA_CACHE_PREFIX + currentUrl.hashCode()
        getKey<StandaloneMediaCache>(oldCacheKey)?.let { cached ->
            val updated = cached.copy(url = freshUrl, headers = freshHeaders)
            setKey(oldCacheKey, updated)
            setKey(BROWSER_MEDIA_CACHE_PREFIX + freshUrl.hashCode(), updated)
        }
        return freshUrl to freshHeaders
    }

    /**
     * Renews an expiry-bearing signed media URL from the page that discovered it.
     *
     * Supports CloudFront (`Expires`/`Signature`/`Key-Pair-Id`), nginx (`expires`/`md5`) and
     * Akamai tokens (`hdnea`/`hdnts` with `st~exp~acl~hmac`). The provider signs its live and VOD
     * manifests with cookies bound to the site session. Reloading the source page with the saved
     * cookies can expose a newer signed URL. Only a still-valid URL that expires later than the
     * saved one is accepted, so an expired session is never recreated here.
     */
    private suspend fun refreshExpiringSignedMedia(
        currentUrl: String,
        page: String,
        currentHeaders: Map<String, String>,
    ): Pair<String, Map<String, String>>? {
        val current = runCatching { Uri.parse(currentUrl) }.getOrNull() ?: return null
        // A bare URL saved by an older build has no token to read. Signed URLs can still be
        // renewed from the live page; other hosts require a readable expiry to stay safe.
        val currentExpiry = StreamLinkRenewal.signedExpiryMillis(currentUrl)
            ?: if (MediaSniffer.isSignedCdnUrl(currentUrl) || MediaSniffer.isAivCdnUrl(currentUrl)) {
                0L
            } else return null
        val currentPath = current.path?.trimEnd('/')?.lowercase(Locale.ROOT).orEmpty()
        if (currentPath.isBlank() || currentPath == "/") return null

        val userAgent = currentHeaders.entries.firstOrNull {
            it.key.equals("User-Agent", ignoreCase = true)
        }?.value?.takeIf { it.isNotBlank() } ?: USER_AGENT
        val pageUri = runCatching { Uri.parse(page) }.getOrNull()
        val pageHost = pageUri?.host?.takeIf { it.isNotBlank() }
        val pageOrigin = if (pageHost != null) {
            "${pageUri?.scheme?.takeIf { it.isNotBlank() } ?: "https"}://$pageHost"
        } else null

        // The provider and AIV mint the token from player JS after a play gesture. A plain HTTP re-read of
        // the page never sees it, so replay the source page in a hidden WebView first.
        if (MediaSniffer.isSignedCdnUrl(currentUrl) || MediaSniffer.isAivCdnUrl(currentUrl)) {
            renewViaHiddenWebView(
                currentUrl, page, currentHeaders, currentExpiry, currentPath, userAgent, pageOrigin
            )?.let { return it }
        }

        val pageHeaders = buildMap {
            put("User-Agent", userAgent)
            put("Referer", page)
            pageOrigin?.let { put("Origin", it) }
            runCatching { CookieManager.getInstance().getCookie(page) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { put("Cookie", it) }
        }
        val html = runCatching { app.get(page, headers = pageHeaders).text }.getOrNull()
            ?: return null
        val decoded = html.replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("&#38;", "&")
            .replace("&#x26;", "&", ignoreCase = true)

        val nowMillis = System.currentTimeMillis()
        val fresh = Regex("""(?:https?:)?//[^\s"'<>\\]+""")
            .findAll(decoded)
            .mapNotNull { match ->
                val raw = match.value.trimEnd(')', ']', '}', ',', ';')
                val absolute = when {
                    raw.startsWith("http://", ignoreCase = true) ||
                            raw.startsWith("https://", ignoreCase = true) -> raw
                    raw.startsWith("//") -> "https:$raw"
                    else -> return@mapNotNull null
                }
                val uri = runCatching { Uri.parse(absolute) }.getOrNull() ?: return@mapNotNull null
                if (uri.path?.trimEnd('/')?.lowercase(Locale.ROOT).orEmpty() != currentPath) {
                    return@mapNotNull null
                }
                // Works for CloudFront Expires, nginx expires and Akamai hdnea/hdnts tokens.
                val expires = StreamLinkRenewal.signedExpiryMillis(absolute)
                    ?: return@mapNotNull null
                // Only reuse a link that is still valid and expires later than the saved one.
                if (expires <= nowMillis || expires <= currentExpiry) return@mapNotNull null
                expires to absolute
            }
            .maxByOrNull { it.first } ?: return null

        return applyRenewedMedia(
            currentUrl, page, fresh.second, currentHeaders, userAgent, pageOrigin
        )
    }

    /** True only for a still-valid, genuinely newer signed URL of the same media path. */
    private fun isFresherSignedUrl(
        candidate: String,
        currentUrl: String,
        currentPath: String,
        currentExpiry: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (candidate.equals(currentUrl, ignoreCase = true)) return false
        val uri = runCatching { Uri.parse(candidate) }.getOrNull() ?: return false
        if (uri.path?.trimEnd('/')?.lowercase(Locale.ROOT).orEmpty() != currentPath) return false
        val expiry = StreamLinkRenewal.signedExpiryMillis(candidate) ?: return false
        return expiry > nowMillis && (currentExpiry <= 0L || expiry > currentExpiry)
    }

    /**
     * Replays the source page in a short-lived WebView using the browser's own session cookies,
     * User-Agent and Referer, and captures the fresh media request emitted by the site's player.
     * Requests are matched by path (the CDN host and token change between renewals).
     */
    private suspend fun renewViaHiddenWebView(
        currentUrl: String,
        page: String,
        currentHeaders: Map<String, String>,
        currentExpiry: Long,
        currentPath: String,
        userAgent: String,
        pageOrigin: String?,
    ): Pair<String, Map<String, String>>? {
        val mediaPath = Regex(
            "https?://[^/]+" + Regex.escape(currentPath) + """(?:[?#]|${'$'})""",
            RegexOption.IGNORE_CASE,
        )
        val referer = currentHeaders.entries.firstOrNull {
            it.key.equals("Referer", ignoreCase = true)
        }?.value?.takeIf { it.isNotBlank() } ?: page
        val nowMillis = System.currentTimeMillis()

        val resolver = WebViewResolver(
            interceptUrl = NO_INTERCEPT,
            additionalUrls = listOf(mediaPath),
            userAgent = userAgent,
            useOkhttp = false,
            script = HIDDEN_REPLAY_SCRIPT,
            timeout = HIDDEN_WEBVIEW_TIMEOUT_MS,
        )
        val (_, captured) = resolver.resolveUsingWebView(
            url = page,
            referer = referer,
            headers = buildMap {
                put("User-Agent", userAgent)
                put("Referer", referer)
                pageOrigin?.let { put("Origin", it) }
                put("Accept-Language", "en-US,en;q=0.9")
                // Do not add a Cookie header here. The WebView already sends the shared
                // CookieManager cookies for this domain; a manual copy can duplicate/conflict
                // with the session cookie and make the provider report a logged-out session.
            },
            method = "GET",
            requestCallBack = { request ->
                isFresherSignedUrl(
                    request.url.toString(), currentUrl, currentPath, currentExpiry, nowMillis
                )
            },
        )

        val freshUrl = captured
            .map { it.url.toString() }
            .filter {
                isFresherSignedUrl(it, currentUrl, currentPath, currentExpiry, nowMillis)
            }
            .maxByOrNull { StreamLinkRenewal.signedExpiryMillis(it) ?: 0L }
            ?: return null
        return applyRenewedMedia(currentUrl, page, freshUrl, currentHeaders, userAgent, pageOrigin)
    }

    /** Installs the fresh link with the page's request identity and updates both cache keys. */
    private fun applyRenewedMedia(
        currentUrl: String,
        page: String,
        freshUrl: String,
        currentHeaders: Map<String, String>,
        userAgent: String,
        pageOrigin: String?,
    ): Pair<String, Map<String, String>> {
        val freshHeaders = currentHeaders.toMutableMap().apply {
            put("Referer", page)
            if (none { it.key.equals("User-Agent", ignoreCase = true) }) put("User-Agent", userAgent)
            pageOrigin?.let { origin ->
                if (none { it.key.equals("Origin", ignoreCase = true) }) put("Origin", origin)
            }
            // Replace a stale saved cookie with the WebView's current session cookie for the
            // page, then merge the CDN-scoped signed cookies minted for the fresh master. Those
            // are issued by the master response and are what authorize variant/segment requests.
            val pageCookies = runCatching { CookieManager.getInstance().getCookie(page) }
                .getOrNull()
            val oldCdnCookies = runCatching { CookieManager.getInstance().getCookie(currentUrl) }
                .getOrNull()
            val freshCdnCookies = runCatching { CookieManager.getInstance().getCookie(freshUrl) }
                .getOrNull()
            StreamRequestContext.mergeCookieHeaders(
                StreamRequestContext.mergeCookieHeaders(pageCookies, oldCdnCookies),
                freshCdnCookies,
            )
                ?.takeIf { it.isNotBlank() }
                ?.let { put("Cookie", it) }
        }
        // Continue Watching still points at the old URL. Cache the renewed details under both
        // keys so replaying that card does not send the expired token back to the player.
        val oldCacheKey = BROWSER_MEDIA_CACHE_PREFIX + currentUrl.hashCode()
        getKey<StandaloneMediaCache>(oldCacheKey)?.let { cached ->
            val updated = cached.copy(url = freshUrl, headers = freshHeaders)
            setKey(oldCacheKey, updated)
            setKey(BROWSER_MEDIA_CACHE_PREFIX + freshUrl.hashCode(), updated)
        }
        return freshUrl to freshHeaders
    }

    /**
     * Gofile download URLs redirect to the share page unless the request carries the site's
     * guest account token. Without this, ExoPlayer receives HTML and reports 3003. Resolve the
     * file through the same public API the website uses, then hand the real link to the player.
     * Non-Gofile links are returned untouched.
     */
    suspend fun resolveGofileMedia(media: DetectedMedia): DetectedMedia {
        val id = gofileContentId(media.url) ?: return media
        val token = gofileAccountToken() ?: return media
        val wt = gofileWebsiteToken(token) ?: return media

        val response = runCatching {
            app.get(
                "https://api.gofile.io/contents/$id?page=1&pageSize=1000&sortField=name&sortDirection=1",
                headers = mapOf(
                    "Authorization" to "Bearer $token",
                    "X-Website-Token" to wt,
                    "X-BL" to "en-US",
                ),
            )
        }.getOrNull() ?: return media
        val root = runCatching { JSONObject(response.text) }.getOrNull() ?: return media
        if (root.optString("status") != "ok") return media
        val children = root.optJSONObject("data")?.optJSONObject("children") ?: return media

        val wantedName = runCatching {
            URLDecoder.decode(media.url.substringAfterLast('/'), "UTF-8")
        }.getOrDefault(media.name.orEmpty())
        val files = children.keys().asSequence()
            .mapNotNull { key -> children.optJSONObject(key) }
            .filter { it.optString("type") == "file" && it.optString("link").isNotBlank() }
            .toList()
        val file = files.firstOrNull {
            normalizeGofileName(it.optString("name")) == normalizeGofileName(wantedName)
        } ?: files.firstOrNull { looksLikeVideoFile(it.optString("name")) } ?: return media

        val resolvedUrl = file.optString("link")
        val resolvedName = file.optString("name").ifBlank { wantedName }
        val headers = media.headers.toMutableMap().apply {
            put("Cookie", "accountToken=$token")
            putIfAbsent("Referer", "https://gofile.io/")
            put("User-Agent", USER_AGENT)
        }
        val pageUrl = "https://gofile.io/d/$id"
        val resolvedKind = MediaSniffer.detect(resolvedUrl, pageUrl = pageUrl)?.kind ?: media.kind
        return media.copy(
            url = resolvedUrl,
            name = resolvedName.ifBlank { media.name },
            kind = resolvedKind,
            headers = headers,
            pageUrl = pageUrl,
        )
    }

    private fun gofileContentId(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        if (host != "gofile.io" && host != "www.gofile.io" && !host.endsWith(".gofile.io")) {
            return null
        }
        Regex("/(?:d|download/web)/([\\w-]+)").find(uri.path.orEmpty())
            ?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return uri.getQueryParameter("c")?.takeIf { it.matches(Regex("[\\w-]+")) }
    }

    private suspend fun gofileAccountToken(): String? {
        val fromCookie = runCatching {
            CookieManager.getInstance().getCookie("https://gofile.io/")
        }.getOrNull()
            ?.split(';')
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("accountToken=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
        if (fromCookie != null) return fromCookie

        val body = runCatching { app.post("https://api.gofile.io/accounts").text }.getOrNull()
            ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.optString("status") != "ok") return null
        return root.optJSONObject("data")?.optString("token")?.takeIf { it.isNotBlank() }
    }

    private suspend fun gofileWebsiteToken(token: String): String? {
        val script = runCatching { app.get("https://gofile.io/js/wt.obf.js").text }.getOrNull()
            ?: return null
        // The obfuscated helper uses Date.now(), which the lightweight JS evaluator does not
        // provide. Feed it the device's real time so the signed token stays within the server's
        // time window instead of relying on a fake constant.
        val js = """
            var navigator = { userAgent: "Mozilla/5.0", language: "en-US" };
            var document = {};
            var Date = { now: function () { return ${System.currentTimeMillis()}; } };
            ${script}
            var __csGofileWt = generateWT('$token');
        """.trimIndent()
        return runCatching {
            evalJs(js, "__csGofileWt")?.toString()?.takeIf { it.length in 16..256 }
        }.getOrNull()
    }

    private fun normalizeGofileName(name: String): String =
        name.replace('_', ' ').replace(Regex("\\s+"), " ").trim().lowercase(Locale.ROOT)

    private fun looksLikeVideoFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in setOf(
            "mp4", "m4v", "mkv", "webm", "mov", "avi", "ts", "m2ts", "mts", "mpeg", "mpg", "3gp"
        )
    }

    private fun playCachedMedia(activity: Activity, cached: StandaloneMediaCache) {
        val kind = when {
            cached.mimeType.contains("mpegurl", ignoreCase = true) -> MediaKind.HLS
            cached.mimeType.contains("dash", ignoreCase = true) -> MediaKind.DASH
            cached.mimeType.contains("matroska", ignoreCase = true) ||
                    cached.mimeType.contains("mkv", ignoreCase = true) -> MediaKind.MKV
            cached.mimeType.contains("mp2t", ignoreCase = true) ||
                    cached.mimeType.contains("mpegts", ignoreCase = true) -> MediaKind.MPEGTS
            cached.mimeType.contains("webm", ignoreCase = true) -> MediaKind.WEBM
            else -> MediaKind.MP4
        }
        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                BrowserMediaLinkGenerator(
                    url = cached.url,
                    name = cached.name,
                    kind = kind,
                    mimeType = cached.mimeType,
                    headers = cached.headers,
                    quality = cached.quality,
                    drmKey = cached.drmKey,
                    drmScheme = cached.drmScheme,
                    drmLicenseUrl = cached.drmLicenseUrl,
                    drmLicenseHeaders = cached.drmLicenseHeaders,
                    audioTracks = cached.audioTracks,
                    posterUrl = cached.thumbnailUrl,
                    sourcePageUrl = cached.sourcePageUrl,
                    id = cached.url.hashCode(),
                ), 0
            ),
            replacePlayerNavOptions
        )
    }

    fun getLongExtra(intent: Intent, name: String): Long? {
        val value = intent.getLongExtra(name, -1L)
        if (value == -1L) {
            val intValue = intent.getIntExtra(name, -1)
            if (intValue == -1) {
                return null
            }
            return intValue.toLong()
        }
        return value
    }

    // See CloudStreamPackage
    fun playIntent(activity: Activity, intent: Intent?): Boolean {
        if (intent == null) return false
        val links = intent.getStringArrayExtra(CloudStreamPackage.LINKS_EXTRA)
            ?.mapNotNull { tryParseJson<CloudStreamPackage.MinimalVideoLink>(it) } ?: emptyList()
        if (links.isEmpty()) return false
        val subs = intent.getStringArrayExtra(CloudStreamPackage.SUBTITLE_EXTRA)
            ?.mapNotNull { tryParseJson<CloudStreamPackage.MinimalSubtitleLink>(it) } ?: emptyList()

        val id = intent.getIntExtra(CloudStreamPackage.ID_EXTRA, -1)
        //val title = intent.getStringExtra(CloudStreamPackage.TITLE_EXTRA) // unused
        val pos = getLongExtra(intent, CloudStreamPackage.POSITION_EXTRA)
            ?: getLongExtra(intent, CloudStreamPackage.POSITION_EXTRA_ALT)
        val dur = getLongExtra(intent, CloudStreamPackage.DURATION_EXTRA)
            ?: getLongExtra(intent, CloudStreamPackage.DURATION_EXTRA_ALT)

        if (id != -1 && pos != null) {
            val duration = dur ?: (DataStoreHelper.getViewPos(id)?.duration ?: pos)
            DataStoreHelper.setViewPos(id, pos, duration)
        }

        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                MinimalLinkGenerator(
                    links,
                    subs,
                    if (id != -1) id else null,
                ), 0
            ),
            replacePlayerNavOptions
        )
        return true
    }

    fun playUri(activity: Activity, uri: Uri) {
        if (uri.scheme == "magnet") {
            playLink(activity, uri.toString())
            return
        }
        // A file is normally read through a temporary uri grant. Keep that access when the
        // granting app allows it, so the Continue watching card can replay the file later.
        runCatching {
            activity.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val name = SafeFile.fromUri(activity, uri)?.name()
        activity.navigate(
            R.id.global_to_navigation_player, GeneratorPlayer.newInstance(
                DownloadFileGenerator(
                    listOf(
                        ExtractorUri(
                            uri = uri,
                            name = name ?: getString(activity, R.string.downloaded_file),
                            // well not the same as a normal id, but we take it as users may want to
                            // play downloaded files and save the location
                            id = uri.lastPathSegment?.toLongOrNull()?.hashCode()
                                ?: uri.lastPathSegment?.hashCode()
                                ?: uri.toString().hashCode(),
                        )
                    )
                ), 0
            ),
            replacePlayerNavOptions
        )
    }

    /**
     * Restarts content that belongs to no provider (a file or link played from outside the
     * app) from the location stored in its Continue watching card.
     * @return false when the stored location cannot be played.
     */
    fun playStandalone(activity: Activity, location: String): Boolean {
        if (location.isBlank()) return false
        if (location.startsWith("content://") || location.startsWith("file://")) {
            playUri(activity, location.toUri())
            return true
        }

        val cached = getKey<StandaloneMediaCache>(BROWSER_MEDIA_CACHE_PREFIX + location.hashCode())
        if (cached != null && !LinkBlocker.isBlocked(cached.url)) {
            playCachedMedia(activity, cached)
            return true
        }
        if (LinkBlocker.isBlocked(location)) return false
        playLink(activity, location)
        return true
    }
}