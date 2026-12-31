package com.lagradost.cloudstream3.ui.browser

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.fragment.app.FragmentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamProvider
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamSession
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamVisibility
import com.lagradost.cloudstream3.services.CustomLiveStreamRenewalWorker
import com.lagradost.cloudstream3.utils.BackupUtils.refreshBrowserSessionFromBackup
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_PLAYER
import coil3.compose.AsyncImage
import com.lagradost.cloudstream3.ui.player.OfflinePlaybackHelper
import com.lagradost.cloudstream4.compose.BlackTextField
import com.lagradost.cloudstream4.compose.RoundedShape
import com.lagradost.cloudstream4.compose.Screen
import com.lagradost.cloudstream4.compose.TV
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.compose.WhiteIconButton
import com.lagradost.cloudstream4.compose.focusOutline
import com.lagradost.cloudstream4.compose.isLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLDecoder

private enum class BrowserSheet {
    MEDIA,
    LINK,
    BOOKMARKS,
    TABS,
    HISTORY,
    RECENT,
    SETTINGS,
}

object BrowserScreen : Screen {
    private var retainedManager: BrowserTabManager? = null

    fun prepare(context: Context) {
        if (retainedManager == null) retainedManager = BrowserTabManager(context)
        // Old builds wrote some browser links to the shared Continue Watching row. Drop those
        // cards before the home screen reads them; new browser playback never writes them.
        OfflinePlaybackHelper.cleanupBrowserStandaloneHistory()
    }

    fun pause() = retainedManager?.pause()

    fun resume() = retainedManager?.resume()

    /** Keep the browser full-screen when the Activity enters or leaves Android PiP. */
    fun onPictureInPictureModeChanged(activity: Activity?, isInPictureInPictureMode: Boolean) {
        retainedManager?.onPictureInPictureModeChanged(isInPictureInPictureMode)
        BrowserFullscreenChrome.refreshAfterPictureInPicture(activity)
    }

    /**
     * Replaces a renewed signed URL in the detected list and drops older duplicate observations
     * of the same media, so copying from the sheet never returns an already-expired token.
     */
    fun replaceDetectedMediaUrl(oldUrl: String, freshUrl: String, headers: Map<String, String>) {
        val tab = retainedManager?.activeTab ?: return
        var replaced = false
        val updated = tab.detectedMedia.mapNotNull { media ->
            if (MediaSniffer.isSameMediaUrl(media.url, oldUrl)) {
                if (replaced) {
                    null
                } else {
                    replaced = true
                    media.copy(
                        url = freshUrl,
                        headers = media.headers + headers,
                        detectedAt = System.currentTimeMillis(),
                    )
                }
            } else {
                media
            }
        }
        // Also collapse duplicates already stored by older builds, even if this renewal did not
        // match an entry directly.
        val deduped = MediaSniffer.dedupe(updated)
        if (replaced || deduped.size != updated.size) tab.detectedMedia = deduped
    }

    fun destroy() {
        retainedManager?.destroy()
        retainedManager = null
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val activity = remember(context) { context.getActivity() }
        val manager = remember {
            retainedManager ?: BrowserTabManager(context).also { retainedManager = it }
        }
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val scope = rememberCoroutineScope()
        val isTv = isLayout(TV)
        val isTablet = LocalConfiguration.current.smallestScreenWidthDp >= 600

        val tab = manager.activeTab
        val currentUrl = tab?.url.orEmpty()
        val pageTitle = tab?.title.orEmpty()
        val addressText = tab?.addressText.orEmpty()
        val detectedMedia = tab?.detectedMedia.orEmpty()
        val playableMedia = remember(detectedMedia, currentUrl) {
            MediaSniffer.displayCandidates(detectedMedia, currentUrl)
        }
        val firstMedia = playableMedia.firstOrNull()
        val mediaDetails = firstMedia?.let {
            listOfNotNull(kindLabel(it.kind), it.quality, BrowserUrls.displayHost(it.url))
                .joinToString(" · ")
        }
        val blockedAds = tab?.blockedAds ?: 0
        val tabs = manager.tabs

        var sheet by remember { mutableStateOf<BrowserSheet?>(null) }
        var manualLinkText by remember { mutableStateOf("") }
        var manualLinkBusy by remember { mutableStateOf(false) }
        var bookmarks by remember { mutableStateOf(BrowserBookmarks.getAll()) }
        val bookmarked = currentUrl.isNotBlank() &&
            bookmarks.any { BrowserUrls.samePage(it.url, currentUrl) }
        var visits by remember { mutableStateOf(BrowserHistory.getAll()) }
        var recent by remember {
            mutableStateOf(
                if (BrowserSettings.saveRecentlyPlayed) BrowserRecentMediaStore.getAll()
                else emptyList()
            )
        }
        var adBlockEnabled by remember { mutableStateOf(BrowserSettings.adBlockEnabled) }
        var filterListsEnabled by remember { mutableStateOf(BrowserSettings.useFilterLists) }
        var sponsorBlockEnabled by remember { mutableStateOf(BrowserSettings.sponsorBlockEnabled) }
        var desktopUserAgent by remember { mutableStateOf(BrowserSettings.desktopUserAgent) }
        var thirdPartyCookies by remember { mutableStateOf(BrowserSettings.thirdPartyCookiesEnabled) }
        var autoPlay by remember { mutableStateOf(BrowserSettings.autoPlayDetectedMedia) }
        var saveRecent by remember { mutableStateOf(BrowserSettings.saveRecentlyPlayed) }
        var autoRefreshSession by remember { mutableStateOf(BrowserSettings.autoRefreshSession) }
        var cookieImportUrl by remember { mutableStateOf(BrowserSettings.cookieImportUrl) }
        var cookieImportBusy by remember { mutableStateOf(false) }

        val addressFocus = remember { FocusRequester() }

        fun refreshCollections() {
            bookmarks = BrowserBookmarks.getAll()
            visits = BrowserHistory.getAll()
            recent = if (BrowserSettings.saveRecentlyPlayed) {
                BrowserRecentMediaStore.getAll()
            } else {
                emptyList()
            }
        }

        fun navigateTo(input: String) {
            if (!manager.load(input)) return
            focusManager.clearFocus()
            keyboard?.hide()
            sheet = null
        }

        /** Opens a saved page as a page, not as a direct/hosted video shortcut. */
        fun navigateToPage(input: String) {
            if (!manager.loadWebPage(input)) return
            focusManager.clearFocus()
            keyboard?.hide()
            sheet = null
        }

        fun toggleBookmark() {
            if (currentUrl.isBlank()) return
            val added = BrowserBookmarks.toggle(currentUrl, pageTitle)
            refreshCollections()
            showToast(if (added) R.string.browser_bookmark_added else R.string.browser_bookmark_removed)
        }

        fun toggleAdBlock() {
            adBlockEnabled = !adBlockEnabled
            BrowserSettings.adBlockEnabled = adBlockEnabled
            manager.applySettings()
            // Ad configuration is built while the page loads. Reload so the current player is
            // created with the selected setting instead of keeping a half-configured ad break
            // from before the toggle, which made playback look random.
            manager.reload()
            showToast(
                if (adBlockEnabled) R.string.browser_adblock_enabled
                else R.string.browser_adblock_disabled
            )
        }

        fun toggleFilterLists() {
            filterListsEnabled = !filterListsEnabled
            BrowserSettings.useFilterLists = filterListsEnabled
            scope.launch {
                if (filterListsEnabled) BrowserFilterLists.refresh()
                manager.applySettings()
                manager.rescan()
            }
            showToast(
                if (filterListsEnabled) R.string.browser_filter_lists_enabled
                else R.string.browser_filter_lists_disabled
            )
        }

        fun toggleSponsorBlock() {
            sponsorBlockEnabled = !sponsorBlockEnabled
            BrowserSettings.sponsorBlockEnabled = sponsorBlockEnabled
            showToast(
                if (sponsorBlockEnabled) R.string.browser_sponsorblock_enabled
                else R.string.browser_sponsorblock_disabled
            )
        }

        fun toggleDesktopUserAgent() {
            desktopUserAgent = !desktopUserAgent
            BrowserSettings.desktopUserAgent = desktopUserAgent
            manager.applySettings()
            showToast(R.string.browser_reload_for_user_agent)
        }

        fun toggleThirdPartyCookies() {
            thirdPartyCookies = !thirdPartyCookies
            BrowserSettings.thirdPartyCookiesEnabled = thirdPartyCookies
            manager.applySettings()
        }

        fun toggleAutoPlay() {
            autoPlay = !autoPlay
            BrowserSettings.autoPlayDetectedMedia = autoPlay
            showToast(
                if (autoPlay) R.string.browser_auto_play_enabled
                else R.string.browser_auto_play_disabled
            )
        }

        fun toggleSaveRecent() {
            saveRecent = !saveRecent
            BrowserSettings.saveRecentlyPlayed = saveRecent
            refreshCollections()
            showToast(
                if (saveRecent) R.string.browser_recent_saving_enabled
                else R.string.browser_recent_saving_disabled
            )
        }

        fun toggleAutoRefreshSession() {
            autoRefreshSession = !autoRefreshSession
            BrowserSettings.autoRefreshSession = autoRefreshSession
            if (autoRefreshSession) {
                context.refreshBrowserSessionFromBackup(silent = true) { refreshCollections() }
            }
        }

        fun importCookies() {
            if (cookieImportBusy) return
            val url = BrowserSessionBackup.normalizeCookieImportUrl(cookieImportUrl)
            if (url.isBlank()) {
                showToast(R.string.browser_cookie_import_empty)
                return
            }
            if (!MediaSniffer.isHttpUrl(url)) {
                showToast(R.string.browser_cookie_import_invalid_url)
                return
            }
            BrowserSettings.cookieImportUrl = url
            // The browser's user-supplied URL is also the renewal URL. Persist it before the
            // fetch so a later expiry can re-import without asking the user to paste again.
            if (CustomLiveStreamVisibility.isEnabled(context)) {
                CustomLiveStreamSession.rememberCookieUrl(url)
                CustomLiveStreamSession.clearStaleSessionCookies()
            }
            cookieImportBusy = true
            focusManager.clearFocus()
            keyboard?.hide()
            scope.launch {
                showToast(R.string.browser_cookie_import_loading)
                val result = runCatching {
                    BrowserSessionBackup.importBrowserCookieUrl(context, url)
                }
                cookieImportBusy = false
                result.onSuccess { count ->
                    if (CustomLiveStreamVisibility.isEnabled(context)) {
                        CustomLiveStreamProvider.onCookieUrlImported(context)
                    }
                    if (count == 0) {
                        showToast(R.string.browser_cookie_import_none)
                    } else {
                        showToast(context.getString(R.string.browser_cookie_import_success, count))
                        manager.reload()
                        refreshCollections()
                    }
                }.onFailure {
                    showToast(R.string.browser_cookie_import_failed)
                }
            }
        }

        fun extractCookies() {
            if (!CustomLiveStreamVisibility.isEnabled(context)) return
            val saved = CustomLiveStreamProvider.captureBrowserSession()
            CustomLiveStreamRenewalWorker.enqueue(context)
            showToast(
                if (saved) R.string.browser_cookie_extract_success
                else R.string.browser_cookie_extract_none
            )
        }

        fun copyCookies() {
            if (!CustomLiveStreamVisibility.isEnabled(context)) return
            val netscape = CustomLiveStreamSession.currentBrowserCookieNetscape()
            if (netscape.isBlank()) {
                showToast(R.string.browser_cookie_copy_none)
                return
            }
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard == null) {
                showToast(R.string.browser_cookie_copy_failed)
                return
            }
            clipboard.setPrimaryClip(
                ClipData.newPlainText(
                    context.getString(R.string.browser_cookie_copy_label),
                    netscape,
                )
            )
            showToast(R.string.browser_cookie_copy_success)
        }

        manager.onAppLink = onAppLink@ { url ->
            // CloudStream player links clicked inside the browser stay in browser history.
            // Other app links (repos, login, search) keep the normal app handling.
            val linkActivity = activity
            val playerUri = runCatching { Uri.parse(url) }.getOrNull()
            if (linkActivity != null &&
                playerUri?.scheme?.equals(APP_STRING_PLAYER, ignoreCase = true) == true
            ) {
                val playerUrl = runCatching {
                    URLDecoder.decode(playerUri.authority.orEmpty(), "UTF-8")
                }.getOrDefault("")
                if (MediaSniffer.isHttpUrl(playerUrl)) {
                    manager.pause {
                        val title = playerUri.getQueryParameter("name").takeIf { !it.isNullOrBlank() }
                            ?: HostedLinkResolver.displayNameFor(playerUrl)
                            ?: BrowserUrls.displayHost(playerUrl)
                        if (!OfflinePlaybackHelper.playBrowserHostedLink(
                                linkActivity,
                                playerUrl,
                                title,
                                currentUrl.takeIf(MediaSniffer::isHttpUrl),
                            )
                        ) {
                            manager.resume()
                            showToast(R.string.browser_link_blocked)
                        } else {
                            sheet = null
                        }
                    }
                    return@onAppLink
                }
            }
            manager.pause {
                if (!MainActivity.handleAppIntentUrl(activity as? FragmentActivity, url, true)) {
                    manager.resume()
                }
            }
        }

        fun copyLink(url: String) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(
                ClipData.newPlainText(context.getString(R.string.browser_media_link_label), url)
            )
            showToast(R.string.toast_copied)
        }

        fun playMedia(media: DetectedMedia) {
            val targetActivity = activity ?: return
            // Old recent/history entries can still point at a manifest piece. Reject those here
            // as well so replaying them never sends a fragment to the player as a full video.
            if (MediaSniffer.isIndividualTsSegment(media.url)) {
                showToast(R.string.browser_media_segment_unsupported)
                return
            }
            if (MediaSniffer.isInitSegment(media.url)) {
                showToast(R.string.browser_media_init_segment)
                return
            }
            // Only share/embed pages go through extractors. They are plain VIDEO candidates with
            // no request headers; anything the site's player requested carries headers and a real
            // stream type, so it must keep using the direct playback path. Re-checking the raw URL
            // here used to misclassify MovieLink's bare HLS/MP4 endpoints.
            if (media.hosted && media.kind == MediaKind.VIDEO && media.headers.isEmpty()) {
                manager.pause {
                    val title = media.name?.takeIf { it.isNotBlank() } ?: pageTitle
                    val thumbnail = media.thumbnailUrl
                        ?: HostedLinkResolver.thumbnailFor(media.url)
                    if (!OfflinePlaybackHelper.playBrowserHostedLink(
                            targetActivity,
                            media.url,
                            title,
                            media.pageUrl ?: currentUrl,
                            thumbnail,
                        )
                    ) {
                        manager.resume()
                        showToast(R.string.browser_link_blocked)
                    } else {
                        sheet = null
                    }
                }
                return
            }
            // Stop the site player before the in-house player can start. Waiting for the pause
            // callback guarantees the two never play over each other, even on a busy page.
            // The page stays suspended until the user returns and interacts with it again.
            manager.pause {
                scope.launch {
                    // One bounded probe covers dead/blocked links, external-license DASH manifests
                    // and HLS playlists with AUDIO renditions. Only the head is read because some
                    // CDNs ignore Range and a VOD manifest can be several megabytes.
                    var headContentType = ""
                    var headContentLength: Long? = null
                    suspend fun probeHead(
                        candidate: DetectedMedia,
                        useRange: Boolean = true,
                    ): Triple<Boolean, String, ByteArray> {
                        headContentType = ""
                        headContentLength = null
                        val headers = candidate.headers.toMutableMap().apply {
                            // Open-ended only: some signed workers return 404 for bounded
                            // ranges such as bytes=0-65535. A few DASH CDNs reject even that,
                            // so the caller retries manifests once with no Range at all.
                            if (useRange) put("Range", "bytes=0-") else remove("Range")
                            // Some CDNs redirect bare range requests but accept the
                            // same request with the page that discovered the stream.
                            MediaSniffer.refererFor(candidate.url, candidate.pageUrl)
                                ?.let { referer ->
                                    // Old history entries may carry a Referer from another site.
                                    // The signed CDN needs the site's own value instead.
                                    if (MediaSniffer.isSignedCdnUrl(candidate.url)) {
                                        put("Referer", referer)
                                    } else {
                                        putIfAbsent("Referer", referer)
                                    }
                                    // Signed CDN requests can reject a correct Referer
                                    // when Origin is missing from an old saved header set.
                                    if ((MediaSniffer.isSignedCdnUrl(candidate.url) ||
                                                MediaSniffer.isAivCdnUrl(candidate.url)) &&
                                        MediaSniffer.isHttpUrl(referer)
                                    ) {
                                        runCatching { Uri.parse(referer) }.getOrNull()
                                            ?.let { uri ->
                                                val host = uri.host?.takeIf { it.isNotBlank() }
                                                    ?: return@let null
                                                "${uri.scheme ?: "https"}://$host"
                                            }?.let { putIfAbsent("Origin", it) }
                                    }
                                }
                            // Same identity as the WebView request: a bare probe is rejected by
                            // MovieLinkBD even when the manifest itself is still alive.
                            MediaSniffer.movieLinkBdOrigin(candidate.url, candidate.pageUrl)
                                ?.let { putIfAbsent("Origin", it) }
                        }
                        val response = withContext(Dispatchers.IO) {
                            runCatching {
                                app.get(candidate.url, headers = headers)
                            }.getOrNull()
                        }
                        if (response?.isSuccessful == true) {
                            // The master response carries the CDN's signed cookies (CloudFront
                            // Key-Pair-Id/Policy/Signature, hdntl). Store them in the shared
                            // WebView jar now, before the player snapshots cookies for this URL;
                            // without them HLS variants 403 and the first frame never appears.
                            if (MediaSniffer.isSignedCdnUrl(candidate.url) ||
                                MediaSniffer.isAivCdnUrl(candidate.url)
                            ) {
                                val setCookies = response.okhttpResponse.headers("Set-Cookie")
                                if (setCookies.isNotEmpty()) {
                                    withContext(Dispatchers.Main) {
                                        runCatching {
                                            val jar = android.webkit.CookieManager.getInstance()
                                            setCookies.forEach { jar.setCookie(candidate.url, it) }
                                        }
                                    }
                                }
                            }
                            val probeType = response.headers["Content-Type"].orEmpty()
                            // A poster/JPEG can share the same extensionless CDN path as the
                            // real video (Xiaoshenke's /i variant). Never send it to the player.
                            // Exception: MovieLinkBD's current HLS worker serves its manifests
                            // (as image/jpeg) disguised as images, so its body is read and
                            // classified as HLS below instead of being rejected here.
                            if (probeType.startsWith("image/", ignoreCase = true) &&
                                !MediaSniffer.isMovieLinkBdHlsUrl(candidate.url)
                            ) {
                                return Triple(false, "", ByteArray(0))
                            }
                            headContentType = probeType
                            headContentLength = response.headers["Content-Length"]?.toLongOrNull()
                            val bytes = runCatching {
                                response.okhttpResponse.body.source().use { it.readByteArray(128 * 1024L) }
                            }.getOrNull() ?: ByteArray(0)
                            val head = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
                            return Triple(true, head, bytes)
                        }
                        val headResponse = withContext(Dispatchers.IO) {
                            runCatching {
                                app.head(candidate.url, headers = headers - "Range")
                            }.getOrNull()
                        } ?: return Triple(false, "", ByteArray(0))
                        if (!headResponse.isSuccessful) return Triple(false, "", ByteArray(0))
                        val headType = headResponse.headers["Content-Type"].orEmpty()
                        if (headType.startsWith("text/html", ignoreCase = true) ||
                            headType.startsWith("application/json", ignoreCase = true) ||
                            (headType.startsWith("image/", ignoreCase = true) &&
                                !MediaSniffer.isMovieLinkBdHlsUrl(candidate.url))
                        ) {
                            return Triple(false, "", ByteArray(0))
                        }
                        headContentType = headType
                        headContentLength = headResponse.headers["Content-Length"]?.toLongOrNull()
                        return Triple(true, "", ByteArray(0))
                    }

                    val allMedia = manager.activeTab?.detectedMedia.orEmpty()
                    // Gofile's /download/web/ URL is only a share redirect. Resolve it to the real
                    // file through the same API the site uses, otherwise the player receives the
                    // HTML landing page and reports 3003.
                    var effective = OfflinePlaybackHelper.resolveGofileMedia(media)
                    val originalUrl = effective.url
                    var bodyHead = ""
                    var bodyBytes = ByteArray(0)

                    // index-a1.m3u8 style URLs are audio-only renditions. Recover the master so the
                    // player gets video and audio instead of an audio-only stream.
                    if (effective.kind == MediaKind.HLS && MediaSniffer.isProbablyAudioOnly(effective)) {
                        val masterUrl = MediaSniffer.masterCandidate(effective, allMedia)
                            ?: MediaSniffer.deriveMasterUrl(effective.url)
                        if (masterUrl != null) {
                            val candidate = effective.copy(url = masterUrl, name = null, quality = null)
                            val (ok, head, bytes) = probeHead(candidate)
                            if (ok && MediaSniffer.hlsVariantCount(head) > 0) {
                                effective = candidate
                                bodyHead = head
                                bodyBytes = bytes
                            }
                        }
                        if (effective.url == originalUrl) {
                            manager.resume()
                            showToast(R.string.browser_audio_only_track)
                            return@launch
                        }
                    }

                    if (bodyHead.isEmpty()) {
                        var probe = probeHead(effective)
                        // A signed CDN URL can expire between page load and the user pressing Play.
                        // Refresh it from the source page once before declaring it unavailable.
                        if (!probe.first) {
                            val refreshed = OfflinePlaybackHelper.refreshSignedMedia(
                                effective.url, effective.pageUrl, effective.headers
                            )
                            if (refreshed != null) {
                                effective = effective.copy(
                                    url = refreshed.first, headers = refreshed.second
                                )
                                probe = probeHead(effective)
                            }
                        }
                        // Some signed DASH CDNs (AIV/Akamai, CloudFront) reject Range requests.
                        // A full GET is still small for a manifest and avoids the opaque 3002 that
                        // appears when an empty/range response reaches ExoPlayer's MPD parser.
                        if (!probe.first && effective.kind == MediaKind.DASH) {
                            probe = probeHead(effective, useRange = false)
                        }
                        // Live edges and signed CDNs intermittently reject the first request.
                        // Retry once with the same browser session instead of error 3002/3003.
                        if (!probe.first) {
                            delay(400)
                            probe = probeHead(effective, useRange = effective.kind != MediaKind.DASH)
                        }
                        if (!probe.first) {
                            manager.resume()
                            showToast(
                                if (MediaSniffer.isSignedCdnUrl(effective.url)) {
                                    R.string.browser_media_signed_session_required
                                } else {
                                    R.string.browser_media_unavailable
                                }
                            )
                            return@launch
                        }
                        bodyHead = probe.second
                        bodyBytes = probe.third

                        // A DASH URL must actually return an MPD. Empty or error bodies are what
                        // ExoPlayer reports as 3002, so never hand them to the manifest parser.
                        if (effective.kind == MediaKind.DASH &&
                            !MediaSniffer.looksLikeDash(bodyHead)
                        ) {
                            val full = probeHead(effective, useRange = false)
                            if (full.first && MediaSniffer.looksLikeDash(full.second)) {
                                bodyHead = full.second
                                bodyBytes = full.third
                            } else {
                                manager.resume()
                                showToast(R.string.browser_media_unavailable)
                                return@launch
                            }
                        }
                    }

                    // A master playlist is what lets ExoPlayer show every quality. A shorter live
                    // window is fine: it is only the rewind buffer, not the match length, and the
                    // signed URL keeps renewing. Prefer the live master that exposes real qualities.
                    if (effective.kind == MediaKind.HLS) {
                        val currentVariantCount = MediaSniffer.hlsVariantCount(bodyHead)
                        if (currentVariantCount < 2) {
                            val selectedContentType = headContentType
                            val selectedContentLength = headContentLength
                            val masterCandidates = buildList {
                                MediaSniffer.masterCandidate(effective, allMedia)?.let(::add)
                                addAll(MediaSniffer.deriveMasterCandidates(effective.url))
                                MediaSniffer.deriveMasterUrl(effective.url)?.let(::add)
                            }.distinct().filterNot { it.equals(effective.url, ignoreCase = true) }

                            val bestMaster = masterCandidates.mapNotNull { masterUrl ->
                                // Use the detected observation so its page-reported window survives.
                                val detected = allMedia.firstOrNull {
                                    it.url.equals(masterUrl, ignoreCase = true)
                                }
                                val candidateWindow = detected?.durationSeconds ?: 0.0
                                // Keep it live; do not fall back to a short clip/ad just because it
                                // has renditions. A 5-minute live window is normal and renewable.
                                if (candidateWindow in 0.001..59.999) return@mapNotNull null
                                if (!MediaSniffer.isLiveHls(masterUrl) && candidateWindow <= 0.0) {
                                    return@mapNotNull null
                                }
                                val candidate = detected?.copy(name = null, quality = null)
                                    ?: effective.copy(url = masterUrl, name = null, quality = null)
                                val (ok, head, bytes) = probeHead(candidate)
                                if (!ok) {
                                    null
                                } else {
                                    Triple(candidate, MediaSniffer.hlsVariantCount(head), head to bytes)
                                }
                            }.filter { it.second > currentVariantCount }
                                .sortedWith(
                                    compareBy<Triple<DetectedMedia, Int, Pair<String, ByteArray>>> {
                                        it.second
                                    }.thenBy { it.first.durationSeconds }
                                )
                                .lastOrNull()

                            headContentType = selectedContentType
                            headContentLength = selectedContentLength
                            if (bestMaster != null) {
                                effective = bestMaster.first
                                bodyHead = bestMaster.third.first
                                bodyBytes = bestMaster.third.second
                            }
                        }
                    }

                    // YouTube's newer SABR/UMP videoplayback responses are not playable by
                    // ExoPlayer as progressive files. Fail with a clear message instead of
                    // letting the player report an opaque 3003 invalid-content-type error.
                    if (headContentType.contains("vnd.yt-ump", ignoreCase = true) ||
                        headContentType.contains("application/yt-ump", ignoreCase = true)
                    ) {
                        manager.resume()
                        showToast(R.string.browser_media_unsupported_youtube_stream)
                        return@launch
                    }

                    // furiosamedia.vip hides both HLS masters and raw MPEG-TS behind `.js` URLs.
                    // Reading the first packets lets the player use video/mp2t instead of trying to
                    // parse binary TS as an HLS manifest (error 3002). Do this for every candidate,
                    // even one detected as progressive video, so stale Continue Watching cards and
                    // page snapshots cannot keep the wrong stream type.
                    // The actual response is authoritative. Some HLS loaders request a `.m3u8`
                    // with only Sec-Fetch-Dest:video, which can make sniffing call it a progressive
                    // video; feeding that playlist to a progressive source is error 3003. If the
                    // probe already has the manifest bytes, correct the kind before loading.
                    if (MediaSniffer.looksLikeHls(bodyHead) && effective.kind != MediaKind.HLS) {
                        effective = effective.copy(kind = MediaKind.HLS)
                    }

                    if (MediaSniffer.looksLikeMpegTs(bodyBytes) ||
                        MediaSniffer.isTsMediaUrl(effective.url)
                    ) {
                        effective = effective.copy(kind = MediaKind.MPEGTS)
                    } else if (!MediaSniffer.looksLikeHls(bodyHead) && effective.kind == MediaKind.HLS &&
                        MediaSniffer.isAmbiguousCdnStream(effective.url)
                    ) {
                        // Neither manifest nor TS: never hand binary data to the HLS parser.
                        effective = effective.copy(kind = MediaKind.VIDEO)
                    }

                    // Direct `.js` links on some CDNs are individual HLS segments. They play, but
                    // only for a few seconds, so point the user at the page's master playlist.
                    if (effective.kind == MediaKind.MPEGTS) {
                        val seconds = MediaSniffer.estimatedTsDurationSeconds(bodyBytes, headContentLength)
                        if (seconds != null && seconds < 15.0) {
                            showToast(
                                context.getString(
                                    R.string.browser_media_short_segment,
                                    Math.round(seconds)
                                )
                            )
                        }
                    }

                    // Only reject a clearly HTML/JSON/XML error body. Many CDNs serve valid manifests
                    // with unusual leading bytes, compressed wrappers, or an empty range response,
                    // so requiring #EXTM3U/<MPD here would block working streams. Let the player
                    // decide in those cases; it already reports parse failures clearly.
                    val trimmedHead = bodyHead.trimStart().removePrefix("\uFEFF").trimStart()
                    val looksLikeHtmlError = trimmedHead.startsWith("<!doctype html", ignoreCase = true) ||
                            trimmedHead.startsWith("<html", ignoreCase = true)
                    val looksLikeJsonError = trimmedHead.startsWith("{") &&
                            bodyHead.contains("\"error\"", ignoreCase = true)
                    val looksLikeXmlError = trimmedHead.startsWith("<?xml", ignoreCase = true) &&
                            bodyHead.contains("<Error", ignoreCase = true)
                    if (looksLikeHtmlError || looksLikeJsonError || looksLikeXmlError) {
                        manager.resume()
                        showToast(R.string.browser_media_unavailable)
                        return@launch
                    }

                    if (effective.kind == MediaKind.DASH && effective.drmKey == null &&
                        effective.drmLicenseUrl == null
                    ) {
                        MediaSniffer.licenseUrlFromDash(bodyHead, effective.url)?.let { license ->
                            effective = effective.copy(
                                drmLicenseUrl = license,
                                drmLicenseHeaders = effective.drmLicenseHeaders
                                    .ifEmpty { effective.headers },
                                drmScheme = effective.drmScheme
                                    ?: MediaSniffer.drmSchemeFromText(license)
                                    ?: MediaSniffer.drmSchemeFromDash(bodyHead),
                            )
                        }
                    }

                    val missingLicense = effective.kind == MediaKind.DASH &&
                            effective.drmKey == null && effective.drmLicenseUrl == null &&
                            MediaSniffer.dashRequiresExternalLicense(bodyHead)
                    if (missingLicense) {
                        manager.resume()
                        showToast(R.string.browser_drm_license_required)
                        return@launch
                    }

                    // A video-only HLS variant is silent unless its companion audio playlist is
                    // also given to the player. Page-detected audio URLs and AUDIO renditions
                    // declared in a media playlist are attached, never shown as extra Play cards.
                    // Master playlists are left alone: ExoPlayer already handles their groups.
                    val companionAudio = buildList {
                        addAll(MediaSniffer.companionAudio(effective, allMedia))
                        MediaSniffer.audioRenditionUrls(bodyHead, effective.url).forEach { url ->
                            add(CompanionAudio(url, effective.headers))
                        }
                    }.distinctBy { it.url }
                    // Browser playback is remembered only inside the browser, never in the
                    // app-wide Continue Watching row. Live/DVR playlists must be flagged so
                    // their rolling-window progress is never mistaken for a finished video.
                    val thumbnail = effective.thumbnailUrl
                        ?: allMedia.mapNotNull { it.thumbnailUrl }.firstOrNull()
                    val live = effective.kind == MediaKind.HLS &&
                        MediaSniffer.isLiveHls(effective.url, bodyHead)
                    BrowserRecentMediaStore.add(effective, pageTitle, thumbnail, live)
                    if (!OfflinePlaybackHelper.playBrowserMedia(
                            targetActivity, effective, pageTitle, companionAudio, thumbnail
                        )
                    ) {
                        manager.resume()
                        showToast(R.string.browser_link_blocked)
                        return@launch
                    }
                    sheet = null
                }
            }
        }

        manager.onAutoPlay = { media -> playMedia(media) }

        manager.onVideoPlayed = { media ->
            // Pages that play video themselves never reach playMedia(), which is the only place
            // that used to save Recent. Keep those plays in the browser-only list too.
            val title = media.name?.takeIf { it.isNotBlank() }
                ?: pageTitle.takeIf { it.isNotBlank() }
                ?: HostedLinkResolver.displayNameFor(media.url)
                ?: BrowserUrls.displayHost(media.url)
            BrowserRecentMediaStore.add(
                media,
                title,
                media.thumbnailUrl,
                media.kind == MediaKind.HLS && MediaSniffer.isLiveHls(media.url),
            )
            refreshCollections()
        }

        fun downloadMedia(media: DetectedMedia) {
            val targetActivity = activity ?: return
            BrowserDownloadHelper.download(targetActivity, media, pageTitle)
        }

        /**
         * Uses the same detector as the page scanner, so a pasted direct file, HLS/DASH manifest
         * or hosted share page gets the exact same play/download treatment as a detected video.
         */
        fun useManualLink(rawUrl: String, download: Boolean) {
            if (activity == null || manualLinkBusy) return
            val url = rawUrl.trim()
            if (!MediaSniffer.isHttpUrl(url)) {
                showToast(R.string.browser_media_link_invalid)
                return
            }
            if (MediaSniffer.isIndividualTsSegment(url)) {
                showToast(R.string.browser_media_segment_unsupported)
                return
            }
            if (MediaSniffer.isInitSegment(url)) {
                showToast(R.string.browser_media_init_segment)
                return
            }
            manualLinkBusy = true
            scope.launch {
                val sourcePage = currentUrl.takeIf(MediaSniffer::isHttpUrl)
                // Reuse the WebView's cookies and User-Agent so signed CDNs still accept a link
                // pasted while the site is open in this browser tab.
                val browserHeaders = manager.headersFor(url)
                val candidate = runCatching {
                    MediaSniffer.detect(url, pageUrl = sourcePage, headers = browserHeaders)
                        ?: withContext(Dispatchers.IO) {
                            runCatching { app.head(url, headers = browserHeaders) }
                                .getOrNull()?.let { response ->
                                    MediaSniffer.detectFromHeaders(
                                        url = url,
                                        contentType = response.headers["Content-Type"],
                                        contentDisposition = response.headers["Content-Disposition"],
                                        pageUrl = sourcePage,
                                        headers = browserHeaders,
                                    )
                                }
                        }
                }.getOrNull()
                manualLinkBusy = false
                if (candidate == null) {
                    showToast(R.string.browser_media_link_unsupported)
                    return@launch
                }
                manager.activeTab?.let { tab ->
                    tab.detectedMedia = MediaSniffer.add(tab.detectedMedia, candidate)
                }
                sheet = null
                if (download) downloadMedia(candidate) else playMedia(candidate)
            }
        }

        LaunchedEffect(Unit) {
            // Re-apply identity on (re)entry: the setting may have changed while we were away.
            manager.applySettings()
            if (BrowserSettings.useFilterLists && BrowserFilterLists.rules().isEmpty) {
                BrowserFilterLists.refresh()
                manager.applySettings()
                manager.rescan()
            }
            if (isTv) {
                delay(250)
                runCatching { addressFocus.requestFocus() }
            }
        }

        // TV and tablet cannot type a backup URL comfortably. Keep their browser session and
        // Recently played in sync with the newest phone backup without disturbing the rest of the
        // device. The one-click button on the start page stays available as a manual fallback.
        if ((isTv || isTablet) && autoRefreshSession) {
            LaunchedEffect(Unit) {
                context.refreshBrowserSessionFromBackup(silent = true) { refreshCollections() }
            }
            LaunchedEffect(sheet) {
                if (sheet == BrowserSheet.RECENT) {
                    context.refreshBrowserSessionFromBackup(silent = true) { refreshCollections() }
                }
            }
        }

        // After any page navigation (or a sheet closes), hand focus back to the rendered page so
        // a TV remote can scroll it and select links without hunting for the WebView first.
        LaunchedEffect(currentUrl, sheet, tab?.isDirectMedia, tab?.isFullscreen, isTv) {
            if (isTv && sheet == null && currentUrl.isNotBlank() &&
                tab?.isDirectMedia != true && tab?.isFullscreen != true
            ) {
                delay(300)
                manager.requestPageFocus()
            }
        }

        LaunchedEffect(tab?.isFullscreen) {
            if (tab?.isFullscreen == true) {
                // Nothing from the browser chrome should sit above a fullscreen video.
                sheet = null
                focusManager.clearFocus()
                keyboard?.hide()
                // The WebView callback can come from an application-context WebView that cannot
                // resolve the Activity, so drive the app-level bars from Compose state too.
                // Both callers are idempotent.
                BrowserFullscreenChrome.enter(activity)
            } else {
                BrowserFullscreenChrome.exit(activity)
            }
        }

        LaunchedEffect(manager.lastError) {
            manager.lastError?.let { message ->
                showToast(message)
                manager.clearError()
            }
        }

        DisposableEffect(Unit) {
            // Re-entering the browser from another screen recreates the AndroidView. Resume here as
            // well as in Fragment.onResume so the WebView always gets a live surface and fresh
            // snapshot timers, no matter which lifecycle callback arrives last.
            BrowserFullscreenChrome.bind(activity)
            manager.resume()
            onDispose {
                manager.pause()
                // Snapshot the still-valid session so a cold start can restore it into WebView.
                BrowserSessionBackup.capture(context)
                if (!BrowserFullscreenChrome.isActive) BrowserFullscreenChrome.bind(null)
            }
        }

        BackHandler(enabled = tab?.isFullscreen == true) {
            manager.exitFullscreen()
        }
        BackHandler(enabled = sheet != null && tab?.isFullscreen != true) {
            sheet = null
        }
        BackHandler(
            enabled = sheet == null && tab?.isFullscreen != true && tab?.canGoBack == true
        ) {
            manager.goBack()
        }
        // Final back target is the browser's own start page, never another app screen. Once already
        // home the event is consumed, so leaving remains an explicit nav-bar/Home action.
        BackHandler(
            enabled = tab != null && sheet == null && tab.isFullscreen != true &&
                    tab.canGoBack != true
        ) {
            if (currentUrl.isNotBlank()) manager.goHome()
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            // WebView fullscreen video is overlaid on the Activity decor view. Removing the
            // browser chrome at the same time guarantees the same clean full view as the in-house
            // player, with no app bar or search field visible above it.
            if (tab?.isFullscreen != true) {
                Surface(
                    tonalElevation = 2.dp,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        val compact = !isTv && !isTablet
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = if (compact) 8.dp else 16.dp,
                                    vertical = 6.dp
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (compact) {
                                // Phone users should not need to open settings to go Home.
                                BrowserIconButton(
                                    icon = R.drawable.ic_outline_home_24,
                                    description = stringResource(R.string.title_home),
                                    enabled = currentUrl.isNotBlank(),
                                    onClick = { manager.goHome() },
                                )
                            }
                            if (!compact) {
                                BrowserIconButton(
                                    icon = R.drawable.ic_baseline_arrow_back_24,
                                    description = stringResource(R.string.browser_back),
                                    enabled = tab?.canGoBack == true || currentUrl.isNotBlank(),
                                    onClick = {
                                        if (tab?.canGoBack == true) manager.goBack()
                                        else manager.goHome()
                                    },
                                )
                                BrowserIconButton(
                                    icon = R.drawable.ic_baseline_arrow_forward_24,
                                    description = stringResource(R.string.browser_forward),
                                    enabled = tab?.canGoForward == true,
                                    onClick = { manager.goForward() }
                                )
                                BrowserIconButton(
                                    icon = if (tab?.isLoading == true) R.drawable.close_24px else R.drawable.ic_refresh,
                                    description = stringResource(
                                        if (tab?.isLoading == true) R.string.browser_stop
                                        else R.string.browser_reload
                                    ),
                                    onClick = {
                                        if (tab?.isLoading == true) manager.stopLoading() else manager.reload()
                                    }
                                )
                                BrowserIconButton(
                                    icon = R.drawable.ic_outline_home_24,
                                    description = stringResource(R.string.title_home),
                                    enabled = currentUrl.isNotBlank(),
                                    onClick = { manager.goHome() },
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            BlackTextField(
                                value = addressText,
                                placeHolder = stringResource(R.string.browser_address_hint),
                                modifier = Modifier
                                    .weight(1f)
                                    .focusRequester(addressFocus),
                                singleLine = true,
                                trailingIcon = {
                                    if (addressText.isNotBlank()) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_baseline_clear_24),
                                            contentDescription = stringResource(R.string.browser_clear_address),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .size(18.dp)
                                                .clickable {
                                                    tab?.addressText = ""
                                                    addressFocus.requestFocus()
                                                },
                                        )
                                    }
                                },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(
                                    onGo = { navigateTo(addressText) }
                                ),
                                onValueChange = { value ->
                                    tab?.addressText = value
                                },
                            )
                            Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
                            WhiteButton(
                                text = tabs.size.toString(),
                                modifier = Modifier.focusOutline(),
                                onClick = {
                                    refreshCollections()
                                    sheet = BrowserSheet.TABS
                                },
                            )
                            Spacer(Modifier.width(4.dp))
                            BrowserIconButton(
                                icon = R.drawable.ic_baseline_more_vert_24,
                                description = stringResource(R.string.browser_more),
                                onClick = {
                                    refreshCollections()
                                    sheet = BrowserSheet.SETTINGS
                                },
                            )
                        }

                        if (compact) {
                            // Frequently used controls stay pinned at the top instead of being
                            // hidden inside the settings sheet on phones.
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BrowserIconButton(
                                    icon = R.drawable.ic_baseline_arrow_back_24,
                                    description = stringResource(R.string.browser_back),
                                    enabled = tab?.canGoBack == true || currentUrl.isNotBlank(),
                                    onClick = {
                                        if (tab?.canGoBack == true) manager.goBack()
                                        else manager.goHome()
                                    },
                                )
                                BrowserIconButton(
                                    icon = R.drawable.ic_baseline_arrow_forward_24,
                                    description = stringResource(R.string.browser_forward),
                                    enabled = tab?.canGoForward == true,
                                    onClick = { manager.goForward() },
                                )
                                BrowserIconButton(
                                    icon = if (tab?.isLoading == true) R.drawable.close_24px
                                    else R.drawable.ic_refresh,
                                    description = stringResource(
                                        if (tab?.isLoading == true) R.string.browser_stop
                                        else R.string.browser_reload
                                    ),
                                    onClick = {
                                        if (tab?.isLoading == true) manager.stopLoading()
                                        else manager.reload()
                                    },
                                )
                                BrowserIconButton(
                                    icon = R.drawable.ic_baseline_block_24,
                                    description = stringResource(
                                        if (adBlockEnabled) R.string.browser_adblock_on
                                        else R.string.browser_adblock_off
                                    ),
                                    tint = if (adBlockEnabled) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    onClick = ::toggleAdBlock,
                                )
                                BrowserIconButton(
                                    icon = if (bookmarked) R.drawable.ic_baseline_star_24
                                    else R.drawable.ic_baseline_star_border_24,
                                    description = stringResource(
                                        if (bookmarked) R.string.browser_bookmark_remove
                                        else R.string.browser_bookmark_add
                                    ),
                                    tint = if (bookmarked) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    onClick = ::toggleBookmark,
                                )
                                BrowserIconButton(
                                    icon = R.drawable.add_24px,
                                    description = stringResource(R.string.browser_new_tab),
                                    onClick = { manager.newTab() },
                                )
                                BrowserIconButton(
                                    icon = R.drawable.ic_baseline_link_24,
                                    description = stringResource(R.string.browser_open_media_link),
                                    onClick = { sheet = BrowserSheet.LINK },
                                )
                            }
                        }

                        if (!compact) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = pageTitle.ifBlank { stringResource(R.string.browser_start_title) },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (mediaDetails != null) {
                                        Text(
                                            text = mediaDetails,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (blockedAds > 0) {
                                    Text(
                                        text = stringResource(R.string.browser_ads_blocked_format, blockedAds),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(end = 4.dp),
                                    )
                                }
                                BrowserIconButton(
                                    icon = R.drawable.ic_baseline_block_24,
                                    description = stringResource(
                                        if (adBlockEnabled) R.string.browser_adblock_on
                                        else R.string.browser_adblock_off
                                    ),
                                    tint = if (adBlockEnabled) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    onClick = ::toggleAdBlock,
                                )
                                BrowserIconButton(
                                    icon = if (bookmarked) R.drawable.ic_baseline_star_24
                                    else R.drawable.ic_baseline_star_border_24,
                                    description = stringResource(
                                        if (bookmarked) R.string.browser_bookmark_remove
                                        else R.string.browser_bookmark_add
                                    ),
                                    tint = if (bookmarked) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    onClick = ::toggleBookmark,
                                )
                                BrowserIconButton(
                                    icon = R.drawable.add_24px,
                                    description = stringResource(R.string.browser_new_tab),
                                    onClick = { manager.newTab() },
                                )
                                BrowserIconButton(
                                    icon = R.drawable.ic_baseline_link_24,
                                    description = stringResource(R.string.browser_open_media_link),
                                    onClick = {
                                        sheet = BrowserSheet.LINK
                                    },
                                )
                            }
                        }

                        if (isTv) {
                            // One remote press reaches each library from the browser chrome instead
                            // of forcing a detour through the settings sheet.
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                WhiteButton(
                                    text = stringResource(R.string.browser_bookmarks_title),
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        refreshCollections()
                                        sheet = BrowserSheet.BOOKMARKS
                                    },
                                )
                                WhiteButton(
                                    text = stringResource(R.string.browser_history),
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        refreshCollections()
                                        sheet = BrowserSheet.HISTORY
                                    },
                                )
                                WhiteButton(
                                    text = stringResource(R.string.browser_recent_media),
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        refreshCollections()
                                        sheet = BrowserSheet.RECENT
                                    },
                                )
                                WhiteButton(
                                    text = stringResource(R.string.browser_media_title),
                                    modifier = Modifier.weight(1f),
                                    onClick = { sheet = BrowserSheet.MEDIA },
                                )
                            }
                        }

                        if (tab?.isLoading == true) {
                            LinearProgressIndicator(
                                progress = { (tab?.progress ?: 0) / 100f },
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.onBackground,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            )
                        }
                    }
                }
            }

            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                AndroidView(
                    factory = { webContext -> manager.createContainer(webContext) },
                    update = { view -> manager.syncContainer(view) },
                    modifier = Modifier.fillMaxSize(),
                )

                if (isTv && currentUrl.isNotBlank() && tab?.isDirectMedia != true &&
                    tab?.isFullscreen != true && sheet == null
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedShape(),
                        tonalElevation = 2.dp,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 12.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            // The WebView owns D-pad focus after navigation, so the top chrome
                            // arrows can be skipped on TV. Keep navigation reachable here too.
                            BrowserIconButton(
                                icon = R.drawable.ic_baseline_arrow_back_24,
                                description = stringResource(R.string.browser_back),
                                enabled = tab?.canGoBack == true || currentUrl.isNotBlank(),
                                onClick = {
                                    if (tab?.canGoBack == true) manager.goBack()
                                    else manager.goHome()
                                },
                            )
                            BrowserIconButton(
                                icon = R.drawable.ic_baseline_arrow_forward_24,
                                description = stringResource(R.string.browser_forward),
                                enabled = tab?.canGoForward == true,
                                onClick = { manager.goForward() },
                            )
                            BrowserIconButton(
                                icon = R.drawable.round_keyboard_arrow_up_24,
                                description = stringResource(R.string.browser_scroll_up),
                                onClick = { manager.scrollPage(-1) },
                            )
                            BrowserIconButton(
                                icon = R.drawable.ic_baseline_keyboard_arrow_down_24,
                                description = stringResource(R.string.browser_scroll_down),
                                onClick = { manager.scrollPage(1) },
                            )
                        }
                    }
                }

                if (tab?.isDirectMedia == true && tab?.isFullscreen != true) {
                    DirectMediaScreen(
                        media = firstMedia,
                        url = currentUrl,
                        onPlay = ::playMedia,
                        onCopy = ::copyLink,
                        onDownload = ::downloadMedia,
                    )
                } else if (currentUrl.isBlank()) {
                    BrowserStartPage(
                        bookmarks = bookmarks,
                        onOpen = ::navigateTo,
                        onDelete = {
                            BrowserBookmarks.remove(it)
                            refreshCollections()
                        },
                        onOpenAll = {
                            refreshCollections()
                            sheet = BrowserSheet.BOOKMARKS
                        },
                        onHistory = {
                            refreshCollections()
                            sheet = BrowserSheet.HISTORY
                        },
                        onRecent = {
                            refreshCollections()
                            sheet = BrowserSheet.RECENT
                        },
                        onOpenLink = { sheet = BrowserSheet.LINK },
                        onRefreshSession = if (isTv || isTablet) {
                            { context.refreshBrowserSessionFromBackup() }
                        } else null,
                    )
                }

                if (playableMedia.isNotEmpty() && sheet == null &&
                    tab?.isDirectMedia != true && tab?.isFullscreen != true
                ) {
                    WhiteButton(
                        text = if (playableMedia.size == 1) stringResource(R.string.browser_media_one)
                        else stringResource(R.string.browser_media_found_format, playableMedia.size),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(16.dp)
                            .focusOutline(),
                        onClick = { sheet = BrowserSheet.MEDIA },
                    )
                }
            }
        }

        when (sheet) {
            BrowserSheet.MEDIA -> BrowserBottomSheet(onDismiss = { sheet = null }) {
                MediaSheetContent(
                    media = playableMedia,
                    isTv = isTv,
                    onDismiss = { sheet = null },
                    onPlay = ::playMedia,
                    onDownload = ::downloadMedia,
                    onCopy = ::copyLink,
                    onOpen = { url -> navigateTo(url) },
                    onRescan = { manager.rescan() },
                )
            }

            BrowserSheet.LINK -> BrowserBottomSheet(onDismiss = { sheet = null }) {
                ManualLinkSheetContent(
                    isTv = isTv,
                    url = manualLinkText,
                    busy = manualLinkBusy,
                    onUrlChange = { manualLinkText = it },
                    onDismiss = { sheet = null },
                    onUse = { download -> useManualLink(manualLinkText, download) },
                )
            }

            BrowserSheet.BOOKMARKS -> BrowserBottomSheet(onDismiss = { sheet = null }) {
                BookmarksSheetContent(
                    bookmarks = bookmarks,
                    isTv = isTv,
                    onDismiss = { sheet = null },
                    onOpen = { url -> navigateToPage(url) },
                    onDelete = { url ->
                        BrowserBookmarks.remove(url)
                        refreshCollections()
                    },
                )
            }

            BrowserSheet.TABS -> BrowserBottomSheet(onDismiss = { sheet = null }) {
                TabsSheetContent(
                    tabs = tabs,
                    activeIndex = manager.activeIndex,
                    isTv = isTv,
                    onDismiss = { sheet = null },
                    onSelect = { index ->
                        manager.selectTab(index)
                        sheet = null
                    },
                    onClose = { index -> manager.closeTab(index) },
                    onNew = { manager.newTab() },
                )
            }

            BrowserSheet.HISTORY -> BrowserBottomSheet(onDismiss = { sheet = null }) {
                LinkListSheetContent(
                    title = stringResource(R.string.browser_history),
                    items = visits.map { it.url to it.title.ifBlank { BrowserUrls.displayHost(it.url) } },
                    emptyText = stringResource(R.string.browser_history_empty),
                    isTv = isTv,
                    onDismiss = { sheet = null },
                    onOpen = { url -> navigateToPage(url) },
                    onClear = {
                        BrowserHistory.clear()
                        refreshCollections()
                    },
                )
            }

            BrowserSheet.RECENT -> BrowserBottomSheet(onDismiss = { sheet = null }) {
                RecentMediaSheetContent(
                    items = recent,
                    isTv = isTv,
                    onDismiss = { sheet = null },
                    onOpen = { item ->
                        val kind = item.kind.let { runCatching { MediaKind.valueOf(it) }.getOrNull() }
                            ?: MediaKind.VIDEO
                        playMedia(
                            DetectedMedia(
                                url = item.url,
                                kind = kind,
                                // Old entries have no source page; the current browser page is
                                // the best available Referer fallback for those links.
                                pageUrl = item.pageUrl ?: currentUrl,
                                name = item.title,
                                thumbnailUrl = item.poster,
                                hosted = item.hosted || HostedLinkResolver.isHostedMediaUrl(item.url),
                                headers = item.headers,
                            )
                        )
                    },
                    onDelete = { item ->
                        BrowserRecentMediaStore.remove(item.url)
                        refreshCollections()
                    },
                    onClear = {
                        BrowserRecentMediaStore.clear()
                        refreshCollections()
                    },
                )
            }

            BrowserSheet.SETTINGS -> BrowserBottomSheet(onDismiss = {
                BrowserSettings.cookieImportUrl = cookieImportUrl
                sheet = null
            }) {
                SettingsSheetContent(
                    isTv = isTv,
                    onDismiss = {
                        BrowserSettings.cookieImportUrl = cookieImportUrl
                        sheet = null
                    },
                    adBlockEnabled = adBlockEnabled,
                    filterListsEnabled = filterListsEnabled,
                    sponsorBlockEnabled = sponsorBlockEnabled,
                    desktopUserAgent = desktopUserAgent,
                    thirdPartyCookies = thirdPartyCookies,
                    autoPlay = autoPlay,
                    saveRecent = saveRecent,
                    autoRefreshSession = autoRefreshSession,
                    showAutoRefresh = isTv || isTablet,
                    customLiveStreamEnabled = CustomLiveStreamVisibility.isEnabled(context),
                    cookieImportUrl = cookieImportUrl,
                    cookieImportBusy = cookieImportBusy,
                    onCookieImportUrlChange = {
                        cookieImportUrl = it
                        // Persist while typing: on TV it is easy to leave the sheet before
                        // finding the Load button, and the field must survive reopening.
                        BrowserSettings.cookieImportUrl = it
                    },
                    onImportCookies = ::importCookies,
                    onClearCookieImportUrl = {
                        BrowserSettings.cookieImportUrl = ""
                        cookieImportUrl = ""
                        showToast(R.string.browser_cookie_import_cleared)
                    },
                    onExtractCookies = ::extractCookies,
                    onCopyCookies = ::copyCookies,
                    siteAllowed = currentUrl.isNotBlank() && BrowserSettings.isSiteAllowed(currentUrl),
                    antiAdblockBypassed = currentUrl.isNotBlank() &&
                        BrowserSettings.isAntiAdblockBypassed(currentUrl),
                    onToggleAdBlock = ::toggleAdBlock,
                    onToggleAntiAdblockBypass = {
                        val enabled = manager.toggleAntiAdblockBypass()
                        showToast(
                            if (enabled) R.string.browser_anti_adblock_bypass_enabled
                            else R.string.browser_anti_adblock_bypass_disabled
                        )
                        sheet = null
                    },
                    onToggleFilterLists = ::toggleFilterLists,
                    onToggleSponsorBlock = ::toggleSponsorBlock,
                    onToggleDesktopUserAgent = ::toggleDesktopUserAgent,
                    onToggleThirdPartyCookies = ::toggleThirdPartyCookies,
                    onToggleAutoPlay = ::toggleAutoPlay,
                    onToggleSaveRecent = ::toggleSaveRecent,
                    onToggleAutoRefreshSession = ::toggleAutoRefreshSession,
                    onToggleSite = {
                        manager.toggleCurrentSiteAdBlock()
                        manager.rescan()
                    },
                    onOpenBookmarks = {
                        refreshCollections()
                        sheet = BrowserSheet.BOOKMARKS
                    },
                    onOpenHistory = {
                        refreshCollections()
                        sheet = BrowserSheet.HISTORY
                    },
                    onOpenRecent = {
                        refreshCollections()
                        sheet = BrowserSheet.RECENT
                    },
                    onClearData = {
                        BrowserSettings.clearBrowsingData()
                        refreshCollections()
                        manager.applySettings()
                        showToast(R.string.browser_data_cleared)
                    },
                    onClearAllData = {
                        manager.clearAllData()
                        refreshCollections()
                        manager.applySettings()
                        cookieImportUrl = ""
                        showToast(R.string.browser_all_data_cleared)
                    },
                )
            }

            null -> Unit
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserBottomSheet(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        content()
    }
}

@Composable
private fun BrowserIconButton(
    icon: Int,
    description: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onBackground,
    onClick: () -> Unit,
) {
    WhiteIconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.size(if (isLayout(TV)) 44.dp else 38.dp),
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = description,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ManualLinkSheetContent(
    isTv: Boolean,
    url: String,
    busy: Boolean,
    onUrlChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onUse: (Boolean) -> Unit,
) {
    val linkFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (isTv) runCatching { linkFocus.requestFocus() }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.browser_open_media_link),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            BrowserIconButton(
                icon = R.drawable.close_24px,
                description = stringResource(R.string.browser_close),
                onClick = onDismiss,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.browser_media_link_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        BlackTextField(
            value = url,
            placeHolder = stringResource(R.string.browser_media_link_placeholder),
            modifier = Modifier.fillMaxWidth().focusRequester(linkFocus),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(
                onGo = { if (url.isNotBlank() && !busy) onUse(false) },
            ),
            onValueChange = onUrlChange,
        )
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WhiteButton(
                text = stringResource(
                    if (busy) R.string.browser_media_link_working
                    else R.string.browser_media_play
                ),
                modifier = Modifier.weight(1f).focusOutline(),
                onClick = { if (url.isNotBlank() && !busy) onUse(false) },
            )
            WhiteButton(
                text = stringResource(R.string.browser_media_download),
                modifier = Modifier.weight(1f).focusOutline(),
                onClick = { if (url.isNotBlank() && !busy) onUse(true) },
            )
        }
    }
}

@Composable
private fun DirectMediaScreen(
    media: DetectedMedia?,
    url: String,
    onPlay: (DetectedMedia) -> Unit,
    onCopy: (String) -> Unit,
    onDownload: (DetectedMedia) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier
            .fillMaxSize()
            .clickable { },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (isLayout(TV)) 32.dp else 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.play_arrow_24px),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(42.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.browser_direct_media_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.browser_direct_media_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(0.86f),
            )
            Spacer(Modifier.height(20.dp))
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedShape(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    media?.let {
                        Text(
                            text = kindLabel(it.kind),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        text = BrowserUrls.displayHost(url),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = BrowserUrls.pathLabel(url),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
            if (media != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WhiteButton(
                        text = stringResource(R.string.browser_media_play),
                        modifier = Modifier.weight(1f).focusOutline(),
                        onClick = { onPlay(media) },
                    )
                    WhiteButton(
                        text = stringResource(R.string.browser_media_copy),
                        modifier = Modifier.weight(1f).focusOutline(),
                        onClick = { onCopy(url) },
                    )
                }
                if (media.kind != MediaKind.DASH) {
                    Spacer(Modifier.height(8.dp))
                    WhiteButton(
                        text = stringResource(R.string.browser_media_download),
                        modifier = Modifier.fillMaxWidth().focusOutline(),
                        onClick = { onDownload(media) },
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.browser_media_init_segment),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                WhiteButton(
                    text = stringResource(R.string.browser_media_copy),
                    onClick = { onCopy(url) },
                )
            }
        }
    }
}

@Composable
private fun BrowserStartPage(
    bookmarks: List<BrowserBookmark>,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
    onOpenAll: () -> Unit,
    onHistory: () -> Unit,
    onRecent: () -> Unit,
    onOpenLink: () -> Unit,
    onRefreshSession: (() -> Unit)? = null,
) {
    val isTv = isLayout(TV)
    val compact = !isTv && LocalConfiguration.current.smallestScreenWidthDp < 600
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .background(MaterialTheme.colorScheme.background)
            .padding(
                horizontal = if (isTv) 32.dp else if (compact) 12.dp else 16.dp,
                vertical = if (isTv) 24.dp else if (compact) 8.dp else 12.dp,
            ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(if (isTv) 48.dp else if (compact) 32.dp else 40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_baseline_public_24),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(if (isTv) 26.dp else if (compact) 18.dp else 22.dp),
                )
            }
            Spacer(Modifier.width(if (compact) 10.dp else 14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.browser_start_title),
                    style = if (isTv) MaterialTheme.typography.titleLarge
                    else MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.browser_start_subtitle),
                    style = if (compact) MaterialTheme.typography.labelSmall
                    else MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (compact) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(if (compact) 12.dp else 20.dp))

        Text(
            text = stringResource(R.string.browser_quick_actions),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
        ) {
            QuickActionCard(
                icon = R.drawable.ic_baseline_star_24,
                label = stringResource(R.string.browser_bookmarks_title),
                onClick = onOpenAll,
                modifier = Modifier.weight(1f),
                compact = compact,
            )
            QuickActionCard(
                icon = R.drawable.ic_baseline_clock_24,
                label = stringResource(R.string.browser_history),
                onClick = onHistory,
                modifier = Modifier.weight(1f),
                compact = compact,
            )
            QuickActionCard(
                icon = R.drawable.ic_baseline_play_arrow_24,
                label = stringResource(R.string.browser_recent_media),
                onClick = onRecent,
                modifier = Modifier.weight(1f),
                compact = compact,
            )
            QuickActionCard(
                icon = R.drawable.ic_baseline_link_24,
                label = stringResource(R.string.browser_open_media_link),
                onClick = onOpenLink,
                modifier = Modifier.weight(1f),
                compact = compact,
            )
            if (onRefreshSession != null) {
                QuickActionCard(
                    icon = R.drawable.ic_refresh,
                    label = stringResource(R.string.browser_refresh_session),
                    onClick = { onRefreshSession?.invoke() },
                    modifier = Modifier.weight(1f),
                    compact = compact,
                )
            }
        }
        Spacer(Modifier.height(if (compact) 16.dp else 24.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.browser_saved_sites),
                style = if (compact) MaterialTheme.typography.titleSmall
                else MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (bookmarks.isNotEmpty()) {
                WhiteButton(
                    text = stringResource(R.string.browser_bookmarks_title),
                    onClick = onOpenAll,
                )
            }
        }
        Spacer(Modifier.height(if (compact) 6.dp else 10.dp))

        if (bookmarks.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedShape(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(if (compact) 12.dp else 16.dp)) {
                    Text(
                        text = stringResource(R.string.browser_no_bookmarks),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.browser_no_bookmarks_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            bookmarks.take(if (compact) 8 else 12).forEach { bookmark ->
                BookmarkCard(
                    bookmark = bookmark,
                    onOpen = onOpen,
                    onDelete = onDelete,
                    compact = compact,
                )
            }
        }
        Spacer(Modifier.height(if (compact) 16.dp else 32.dp))
    }
}

@Composable
private fun QuickActionCard(
    icon: Int,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedShape(),
        modifier = modifier
            .clip(RoundedShape())
            .clickable(onClick = onClick)
            .focusOutline(),
    ) {
        Column(
            modifier = Modifier.padding(
                vertical = if (compact) 9.dp else 14.dp,
                horizontal = if (compact) 4.dp else 6.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(if (compact) 18.dp else 20.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun BookmarkCard(
    bookmark: BrowserBookmark,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
    compact: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) 2.dp else 4.dp)
            .clip(RoundedShape())
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .focusOutline()
            .clickable { onOpen(bookmark.url) }
            .padding(
                horizontal = if (compact) 10.dp else 12.dp,
                vertical = if (compact) 8.dp else 12.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(if (compact) 32.dp else 40.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = bookmark.title.ifBlank { BrowserUrls.displayHost(bookmark.url) }.take(1).uppercase(),
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
                style = if (compact) MaterialTheme.typography.titleSmall
                else MaterialTheme.typography.titleMedium,
            )
        }
        Spacer(Modifier.width(if (compact) 10.dp else 12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = bookmark.title.ifBlank { BrowserUrls.displayHost(bookmark.url) },
                style = if (compact) MaterialTheme.typography.bodySmall
                else MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!compact || bookmark.title.isBlank()) {
                Text(
                    text = BrowserUrls.displayHost(bookmark.url),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        WhiteIconButton(
            onClick = { onDelete(bookmark.url) },
            modifier = Modifier.size(if (compact) 32.dp else 36.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.delete_24px),
                contentDescription = stringResource(R.string.browser_delete_bookmark),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(if (compact) 16.dp else 18.dp),
            )
        }
    }
}

@Composable
private fun MediaSheetContent(
    media: List<DetectedMedia>,
    isTv: Boolean,
    onDismiss: () -> Unit,
    onPlay: (DetectedMedia) -> Unit,
    onDownload: (DetectedMedia) -> Unit,
    onCopy: (String) -> Unit,
    onOpen: (String) -> Unit,
    onRescan: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val firstCardFocused = remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (isTv) {
            delay(120)
            runCatching { firstFocus.requestFocus() }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.browser_media_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            BrowserIconButton(
                icon = R.drawable.ic_refresh,
                description = stringResource(R.string.browser_media_rescan),
                modifier = (if (media.isEmpty()) Modifier.focusRequester(firstFocus) else Modifier)
                    .focusOutline(),
                onClick = onRescan,
            )
            BrowserIconButton(
                icon = R.drawable.close_24px,
                description = stringResource(R.string.browser_close),
                modifier = Modifier.focusOutline(),
                onClick = onDismiss,
            )
        }
        Spacer(Modifier.height(8.dp))

        if (media.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    painter = painterResource(R.drawable.play_arrow_24px),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(40.dp),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.browser_media_empty),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.browser_media_empty_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(media, key = { _, item -> item.url }) { index, item ->
                    var cardModifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedShape())
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .focusOutline()
                    if (index == 0) {
                        // focusRequester must come before the clickable/focusable node it targets.
                        cardModifier = cardModifier
                            .focusRequester(firstFocus)
                            // The sheet opens before LazyColumn has laid out its first item.
                            // Move d-pad focus as soon as that card exists so the remote can
                            // reach and activate the detected video instead of the page behind.
                            .onGloballyPositioned {
                                if (isTv && !firstCardFocused.value) {
                                    firstCardFocused.value = true
                                    runCatching { firstFocus.requestFocus() }
                                }
                            }
                    }
                    cardModifier = cardModifier
                        .clickable { onPlay(item) }
                        .padding(12.dp)

                    Column(modifier = cardModifier) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                                shape = RoundedShape(),
                            ) {
                                Text(
                                    text = kindLabel(item.kind),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                            item.quality?.takeIf { it.isNotBlank() }?.let { quality ->
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = quality,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = BrowserUrls.displayHost(item.url),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = BrowserUrls.pathLabel(item.url),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BrowserIconButton(
                                icon = R.drawable.copy_all_24px,
                                description = stringResource(R.string.browser_media_copy),
                                modifier = Modifier.focusOutline(),
                                onClick = { onCopy(item.url) },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            BrowserIconButton(
                                icon = R.drawable.ic_baseline_open_in_new_24,
                                description = stringResource(R.string.browser_media_open),
                                modifier = Modifier.focusOutline(),
                                onClick = { onOpen(item.url) },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WhiteButton(
                                text = stringResource(R.string.browser_media_play),
                                modifier = Modifier.weight(1f).focusOutline(),
                                onClick = { onPlay(item) },
                            )
                            if (item.kind != MediaKind.DASH) {
                                WhiteButton(
                                    text = stringResource(R.string.browser_media_download),
                                    modifier = Modifier.weight(1f).focusOutline(),
                                    onClick = { onDownload(item) },
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun BookmarksSheetContent(
    bookmarks: List<BrowserBookmark>,
    isTv: Boolean,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (isTv) runCatching { firstFocus.requestFocus() }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        SheetHeader(
            title = stringResource(R.string.browser_bookmarks_title),
            onDismiss = onDismiss,
            closeFocus = if (bookmarks.isEmpty()) firstFocus else null,
        )
        Spacer(Modifier.height(8.dp))
        if (bookmarks.isEmpty()) {
            Text(
                text = stringResource(R.string.browser_bookmarks_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 24.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(bookmarks, key = { _, item -> item.url }) { index, bookmark ->
                    var rowModifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedShape())
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .focusOutline()
                        .clickable { onOpen(bookmark.url) }
                        .padding(12.dp)
                    if (index == 0) rowModifier = rowModifier.focusRequester(firstFocus)

                    Row(modifier = rowModifier, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = bookmark.title.ifBlank { BrowserUrls.displayHost(bookmark.url) },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = BrowserUrls.displayHost(bookmark.url),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BrowserIconButton(
                            icon = R.drawable.delete_24px,
                            description = stringResource(R.string.browser_delete_bookmark),
                            onClick = { onDelete(bookmark.url) },
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun TabsSheetContent(
    tabs: List<BrowserTabState>,
    activeIndex: Int,
    isTv: Boolean,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onNew: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (isTv) runCatching { firstFocus.requestFocus() }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        SheetHeader(
            title = stringResource(R.string.browser_tabs_title),
            onDismiss = onDismiss,
            closeFocus = if (tabs.isEmpty()) firstFocus else null,
        )
        Spacer(Modifier.height(8.dp))
        WhiteButton(text = stringResource(R.string.browser_new_tab), onClick = onNew)
        Spacer(Modifier.height(10.dp))
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(tabs, key = { _, item -> item.id }) { index, item ->
                var rowModifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedShape())
                    .background(
                        if (index == activeIndex) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        else MaterialTheme.colorScheme.surfaceVariant
                    )
                    .focusOutline()
                    .clickable { onSelect(index) }
                    .padding(12.dp)
                if (index == 0) rowModifier = rowModifier.focusRequester(firstFocus)

                Row(modifier = rowModifier, verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.displayTitle.ifBlank { stringResource(R.string.browser_untitled) },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = BrowserUrls.displayUrl(item.url).ifBlank {
                                stringResource(R.string.browser_untitled)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BrowserIconButton(
                        icon = R.drawable.close_24px,
                        description = stringResource(R.string.browser_close_tab),
                        onClick = { onClose(index) },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun LinkListSheetContent(
    title: String,
    items: List<Pair<String, String>>,
    emptyText: String,
    isTv: Boolean,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit,
    onClear: () -> Unit,
) {
    // The URL is the LazyColumn key below; never let a duplicated entry (e.g. from
    // an older stored history) crash composition with a duplicate-key error.
    val uniqueItems = items.distinctBy { it.first }
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (isTv) runCatching { firstFocus.requestFocus() }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        SheetHeader(
            title = title,
            onDismiss = onDismiss,
            closeFocus = if (uniqueItems.isEmpty()) firstFocus else null,
        )
        Spacer(Modifier.height(8.dp))
        if (uniqueItems.isEmpty()) {
            Text(
                text = emptyText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 24.dp),
            )
        } else {
            WhiteButton(text = stringResource(R.string.browser_clear_list), onClick = onClear)
            Spacer(Modifier.height(10.dp))
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(uniqueItems, key = { _, item -> item.first }) { index, item ->
                    var rowModifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedShape())
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .focusOutline()
                        .clickable { onOpen(item.first) }
                        .padding(12.dp)
                    if (index == 0) rowModifier = rowModifier.focusRequester(firstFocus)

                    Column(modifier = rowModifier) {
                        Text(
                            text = item.second,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = BrowserUrls.displayUrl(item.first),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun RecentMediaSheetContent(
    items: List<BrowserRecentMedia>,
    isTv: Boolean,
    onDismiss: () -> Unit,
    onOpen: (BrowserRecentMedia) -> Unit,
    onDelete: (BrowserRecentMedia) -> Unit,
    onClear: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (isTv) runCatching { firstFocus.requestFocus() }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        SheetHeader(
            title = stringResource(R.string.browser_recent_media),
            onDismiss = onDismiss,
            closeFocus = if (items.isEmpty()) firstFocus else null,
        )
        Spacer(Modifier.height(8.dp))
        if (items.isEmpty()) {
            Text(
                text = stringResource(R.string.browser_recent_media_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 24.dp),
            )
        } else {
            WhiteButton(text = stringResource(R.string.browser_clear_list), onClick = onClear)
            Spacer(Modifier.height(10.dp))
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items, key = { it.url + it.playedAt }) { item ->
                    RecentMediaCard(
                        item = item,
                        focusRequester = if (item == items.firstOrNull()) firstFocus else null,
                        onOpen = { onOpen(item) },
                        onDelete = { onDelete(item) },
                    )
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun RecentMediaCard(
    item: BrowserRecentMedia,
    focusRequester: FocusRequester?,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val kind = runCatching { MediaKind.valueOf(item.kind) }.getOrNull()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedShape())
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .focusOutline()
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clickable(onClick = onOpen)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedShape())
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center,
        ) {
            if (!item.poster.isNullOrBlank()) {
                AsyncImage(
                    model = item.poster,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    text = item.title.take(1).uppercase(),
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title.ifBlank { BrowserUrls.displayHost(item.url) },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = listOfNotNull(
                    kind?.let { kindLabel(it) },
                    BrowserUrls.displayHost(item.url),
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.duration > 0L) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { (item.position.toFloat() / item.duration.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                )
                Text(
                    text = "${DateUtils.formatElapsedTime(item.position / 1000L)} / " +
                            DateUtils.formatElapsedTime(item.duration / 1000L),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        WhiteIconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
            Icon(
                painter = painterResource(R.drawable.delete_24px),
                contentDescription = stringResource(R.string.browser_delete_recent),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun SettingsSheetContent(
    isTv: Boolean,
    onDismiss: () -> Unit,
    adBlockEnabled: Boolean,
    filterListsEnabled: Boolean,
    sponsorBlockEnabled: Boolean,
    desktopUserAgent: Boolean,
    thirdPartyCookies: Boolean,
    autoPlay: Boolean,
    saveRecent: Boolean,
    autoRefreshSession: Boolean,
    showAutoRefresh: Boolean,
    customLiveStreamEnabled: Boolean,
    cookieImportUrl: String,
    cookieImportBusy: Boolean,
    onCookieImportUrlChange: (String) -> Unit,
    onImportCookies: () -> Unit,
    onClearCookieImportUrl: () -> Unit,
    onExtractCookies: () -> Unit,
    onCopyCookies: () -> Unit,
    siteAllowed: Boolean,
    antiAdblockBypassed: Boolean,
    onToggleAdBlock: () -> Unit,
    onToggleAntiAdblockBypass: () -> Unit,
    onToggleFilterLists: () -> Unit,
    onToggleSponsorBlock: () -> Unit,
    onToggleDesktopUserAgent: () -> Unit,
    onToggleThirdPartyCookies: () -> Unit,
    onToggleAutoPlay: () -> Unit,
    onToggleSaveRecent: () -> Unit,
    onToggleAutoRefreshSession: () -> Unit,
    onToggleSite: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenRecent: () -> Unit,
    onClearData: () -> Unit,
    onClearAllData: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (isTv) runCatching { firstFocus.requestFocus() }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .focusable()
            .padding(horizontal = 16.dp),
    ) {
        SheetHeader(title = stringResource(R.string.browser_settings_title), onDismiss = onDismiss)
        Spacer(Modifier.height(8.dp))

        BrowserSwitchRow(
            label = stringResource(R.string.browser_adblock),
            checked = adBlockEnabled,
            onCheckedChange = { onToggleAdBlock() },
            modifier = Modifier.focusRequester(firstFocus),
        )
        BrowserSwitchRow(
            label = stringResource(R.string.browser_auto_play),
            checked = autoPlay,
            onCheckedChange = { onToggleAutoPlay() },
        )
        BrowserSwitchRow(
            label = stringResource(R.string.browser_save_recent),
            checked = saveRecent,
            onCheckedChange = { onToggleSaveRecent() },
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.browser_cookie_import_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        OutlinedTextField(
            value = cookieImportUrl,
            onValueChange = onCookieImportUrlChange,
            label = { Text(stringResource(R.string.browser_cookie_import_url)) },
            placeholder = { Text(stringResource(R.string.browser_cookie_import_placeholder)) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !cookieImportBusy,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onImportCookies() }),
        )
        val cookieUrlSaved = BrowserSettings.cookieImportUrl.isNotBlank()
        Text(
            text = stringResource(
                if (cookieUrlSaved) R.string.browser_cookie_import_saved
                else R.string.browser_cookie_import_not_saved
            ),
            style = MaterialTheme.typography.bodySmall,
            color = if (cookieUrlSaved) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        if (cookieUrlSaved) {
            Spacer(Modifier.height(8.dp))
            WhiteButton(
                text = stringResource(R.string.browser_cookie_import_clear),
                modifier = Modifier.fillMaxWidth(),
                onClick = onClearCookieImportUrl,
            )
        }
        Spacer(Modifier.height(8.dp))
        WhiteButton(
            text = stringResource(
                if (cookieImportBusy) R.string.browser_cookie_import_loading
                else R.string.browser_cookie_import_load
            ),
            modifier = Modifier.fillMaxWidth(),
            onClick = onImportCookies,
        )
        if (customLiveStreamEnabled) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.browser_cookie_extract_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            WhiteButton(
                text = stringResource(R.string.browser_cookie_extract),
                modifier = Modifier.fillMaxWidth(),
                onClick = onExtractCookies,
            )
            Spacer(Modifier.height(8.dp))
            WhiteButton(
                text = stringResource(R.string.browser_cookie_copy),
                modifier = Modifier.fillMaxWidth(),
                onClick = onCopyCookies,
            )
        }
        if (showAutoRefresh) {
            BrowserSwitchRow(
                label = stringResource(R.string.browser_auto_refresh_session),
                checked = autoRefreshSession,
                onCheckedChange = { onToggleAutoRefreshSession() },
            )
            Text(
                text = stringResource(R.string.browser_auto_refresh_session_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            )
        }
        BrowserSwitchRow(
            label = stringResource(R.string.browser_filter_lists),
            checked = filterListsEnabled,
            onCheckedChange = { onToggleFilterLists() },
        )
        BrowserSwitchRow(
            label = stringResource(R.string.browser_sponsorblock),
            checked = sponsorBlockEnabled,
            onCheckedChange = { onToggleSponsorBlock() },
        )
        BrowserSwitchRow(
            label = stringResource(R.string.browser_desktop_site),
            checked = desktopUserAgent,
            onCheckedChange = { onToggleDesktopUserAgent() },
        )
        BrowserSwitchRow(
            label = stringResource(R.string.browser_third_party_cookies),
            checked = thirdPartyCookies,
            onCheckedChange = { onToggleThirdPartyCookies() },
        )
        BrowserSwitchRow(
            label = stringResource(R.string.browser_allow_site),
            checked = siteAllowed,
            onCheckedChange = { onToggleSite() },
        )
        BrowserSwitchRow(
            label = stringResource(R.string.browser_anti_adblock_bypass),
            checked = antiAdblockBypassed,
            onCheckedChange = { onToggleAntiAdblockBypass() },
        )
        Text(
            text = stringResource(R.string.browser_anti_adblock_bypass_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        )

        Text(
            text = stringResource(R.string.browser_filter_lists_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        Text(
            text = stringResource(R.string.browser_sponsorblock_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            WhiteButton(
                text = stringResource(R.string.browser_bookmarks_title),
                modifier = Modifier.weight(1f),
                onClick = onOpenBookmarks,
            )
            WhiteButton(
                text = stringResource(R.string.browser_history),
                modifier = Modifier.weight(1f),
                onClick = onOpenHistory,
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            WhiteButton(
                text = stringResource(R.string.browser_recent_media),
                modifier = Modifier.weight(1f),
                onClick = onOpenRecent,
            )
            WhiteButton(
                text = stringResource(R.string.browser_clear_data),
                modifier = Modifier.weight(1f),
                onClick = onClearData,
            )
        }
        Spacer(Modifier.height(8.dp))
        WhiteButton(
            text = stringResource(R.string.browser_clear_all_data),
            modifier = Modifier.fillMaxWidth(),
            onClick = onClearAllData,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun BrowserSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedShape())
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable { onCheckedChange(!checked) }
            .focusOutline()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        // The whole row handles the click, so the switch must not also consume it and toggle twice.
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun SheetHeader(
    title: String,
    onDismiss: () -> Unit,
    closeFocus: FocusRequester? = null,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        BrowserIconButton(
            icon = R.drawable.close_24px,
            description = stringResource(R.string.browser_close),
            modifier = closeFocus?.let { Modifier.focusRequester(it) } ?: Modifier,
            onClick = onDismiss,
        )
    }
}

@Composable
private fun kindLabel(kind: MediaKind): String = stringResource(
    when (kind) {
        MediaKind.HLS -> R.string.browser_media_kind_hls
        MediaKind.DASH -> R.string.browser_media_kind_dash
        MediaKind.MPEGTS -> R.string.browser_media_kind_ts
        MediaKind.MP4 -> R.string.browser_media_kind_mp4
        MediaKind.MKV -> R.string.browser_media_kind_mkv
        MediaKind.WEBM -> R.string.browser_media_kind_webm
        MediaKind.VIDEO -> R.string.browser_media_kind_video
        MediaKind.AUDIO -> R.string.browser_media_kind_audio
    }
)
