package com.lagradost.cloudstream3.ui.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.fragment.app.FragmentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.R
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
    }

    fun pause() = retainedManager?.pause()

    fun resume() = retainedManager?.resume()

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
        val isTablet = LocalConfiguration.current.screenWidthDp >= 600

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

        manager.onAppLink = { url ->
            // CloudStream scheme links can open the in-house player. Silence the page before
            // leaving it, and only restore it when the link was not actually handled.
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
            // Only share/embed pages go through extractors. They are plain VIDEO candidates with
            // no request headers; anything the site's player requested carries headers and a real
            // stream type, so it must keep using the direct playback path. Re-checking the raw URL
            // here used to misclassify MovieLink's bare HLS/MP4 endpoints.
            if (media.hosted && media.kind == MediaKind.VIDEO && media.headers.isEmpty()) {
                manager.pause {
                    OfflinePlaybackHelper.playLink(
                        targetActivity,
                        media.url,
                        media.pageUrl ?: currentUrl,
                        media.name ?: pageTitle,
                    )
                    sheet = null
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
                    suspend fun probeHead(candidate: DetectedMedia): Triple<Boolean, String, ByteArray> {
                        headContentType = ""
                        headContentLength = null
                        val headers = candidate.headers.toMutableMap().apply {
                            // Open-ended only: some signed workers return 404 for bounded
                            // ranges such as bytes=0-65535. We read just the first bytes and
                            // close the response, so the missing upper bound is harmless.
                            put("Range", "bytes=0-")
                            // Some CDNs redirect bare range requests but accept the
                            // same request with the page that discovered the stream.
                            MediaSniffer.refererFor(candidate.url, candidate.pageUrl)
                                ?.let { putIfAbsent("Referer", it) }
                        }
                        val response = withContext(Dispatchers.IO) {
                            runCatching {
                                app.get(candidate.url, headers = headers)
                            }.getOrNull()
                        }
                        if (response?.isSuccessful == true) {
                            headContentType = response.headers["Content-Type"].orEmpty()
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
                            headType.startsWith("application/json", ignoreCase = true)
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
                            if (ok && head.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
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
                        if (!probe.first) {
                            manager.resume()
                            showToast(R.string.browser_media_unavailable)
                            return@launch
                        }
                        bodyHead = probe.second
                        bodyBytes = probe.third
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
                    if (MediaSniffer.looksLikeMpegTs(bodyBytes)) {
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

                    // Only reject a clearly HTML/JSON error body. Many CDNs serve valid manifests
                    // with unusual leading bytes, compressed wrappers, or an empty range response,
                    // so requiring #EXTM3U/<MPD here would block working streams. Let the player
                    // decide in those cases; it already reports parse failures clearly.
                    val trimmedHead = bodyHead.trimStart().removePrefix("\uFEFF").trimStart()
                    val looksLikeHtmlError = trimmedHead.startsWith("<!doctype html", ignoreCase = true) ||
                            trimmedHead.startsWith("<html", ignoreCase = true)
                    val looksLikeJsonError = trimmedHead.startsWith("{") &&
                            bodyHead.contains("\"error\"", ignoreCase = true)
                    if (looksLikeHtmlError || looksLikeJsonError) {
                        manager.resume()
                        showToast(R.string.browser_media_unavailable)
                        return@launch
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
                    // app-wide Continue Watching row.
                    val thumbnail = effective.thumbnailUrl
                        ?: allMedia.mapNotNull { it.thumbnailUrl }.firstOrNull()
                    BrowserRecentMediaStore.add(effective, pageTitle, thumbnail)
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
            manualLinkBusy = true
            scope.launch {
                val sourcePage = currentUrl.takeIf(MediaSniffer::isHttpUrl)
                val candidate = runCatching {
                    MediaSniffer.detect(url, pageUrl = sourcePage)
                        ?: withContext(Dispatchers.IO) {
                            runCatching { app.head(url) }.getOrNull()?.let { response ->
                                MediaSniffer.detectFromHeaders(
                                    url = url,
                                    contentType = response.headers["Content-Type"],
                                    contentDisposition = response.headers["Content-Disposition"],
                                    pageUrl = sourcePage,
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
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = if (isTv || isTablet) 16.dp else 6.dp,
                                    vertical = 6.dp
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BrowserIconButton(
                                icon = R.drawable.ic_baseline_arrow_back_24,
                                description = stringResource(R.string.browser_back),
                                enabled = tab?.canGoBack == true || currentUrl.isNotBlank(),
                                onClick = {
                                    if (tab?.canGoBack == true) manager.goBack()
                                    else manager.goHome()
                                }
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
                            Spacer(Modifier.width(4.dp))
                            BlackTextField(
                                value = addressText,
                                placeHolder = stringResource(R.string.browser_address_hint),
                                modifier = Modifier
                                    .weight(1f)
                                    .focusRequester(addressFocus),
                                singleLine = true,
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_google),
                                        contentDescription = stringResource(R.string.browser_open_google),
                                        tint = Color.Unspecified,
                                        modifier = Modifier
                                            .size(18.dp)
                                            .clickable { navigateTo("https://www.google.com") },
                                    )
                                },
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
                            WhiteButton(
                                text = tabs.size.toString(),
                                modifier = Modifier.focusOutline(),
                                onClick = {
                                    refreshCollections()
                                    sheet = BrowserSheet.TABS
                                },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = if (isTv || isTablet) 16.dp else 10.dp,
                                    vertical = 2.dp
                                ),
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
                                icon = if (currentUrl.isNotBlank() &&
                                    bookmarks.any { BrowserUrls.samePage(it.url, currentUrl) }
                                ) R.drawable.ic_baseline_star_24
                                else R.drawable.ic_baseline_star_border_24,
                                description = stringResource(
                                    if (currentUrl.isNotBlank() &&
                                        bookmarks.any { BrowserUrls.samePage(it.url, currentUrl) }
                                    ) R.string.browser_bookmark_remove
                                    else R.string.browser_bookmark_add
                                ),
                                tint = if (currentUrl.isNotBlank() &&
                                    bookmarks.any { BrowserUrls.samePage(it.url, currentUrl) }
                                ) MaterialTheme.colorScheme.primary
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
                            BrowserIconButton(
                                icon = R.drawable.ic_baseline_more_vert_24,
                                description = stringResource(R.string.browser_more),
                                onClick = {
                                    refreshCollections()
                                    sheet = BrowserSheet.SETTINGS
                                },
                            )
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

            Box(modifier = Modifier.fillMaxSize().weight(1f)) {
                AndroidView(
                    factory = { webContext -> manager.createContainer(webContext) },
                    update = { view -> manager.syncContainer(view) },
                    modifier = Modifier.fillMaxSize(),
                )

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
                    onOpen = { url -> navigateTo(url) },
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
                    onOpen = { url -> navigateTo(url) },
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
                        playMedia(DetectedMedia(url = item.url, kind = kind, pageUrl = currentUrl))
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

            BrowserSheet.SETTINGS -> BrowserBottomSheet(onDismiss = { sheet = null }) {
                SettingsSheetContent(
                    isTv = isTv,
                    onDismiss = { sheet = null },
                    adBlockEnabled = adBlockEnabled,
                    filterListsEnabled = filterListsEnabled,
                    sponsorBlockEnabled = sponsorBlockEnabled,
                    desktopUserAgent = desktopUserAgent,
                    thirdPartyCookies = thirdPartyCookies,
                    autoPlay = autoPlay,
                    saveRecent = saveRecent,
                    siteAllowed = currentUrl.isNotBlank() && BrowserSettings.isSiteAllowed(currentUrl),
                    onToggleAdBlock = ::toggleAdBlock,
                    onToggleFilterLists = ::toggleFilterLists,
                    onToggleSponsorBlock = ::toggleSponsorBlock,
                    onToggleDesktopUserAgent = ::toggleDesktopUserAgent,
                    onToggleThirdPartyCookies = ::toggleThirdPartyCookies,
                    onToggleAutoPlay = ::toggleAutoPlay,
                    onToggleSaveRecent = ::toggleSaveRecent,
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
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = if (isLayout(TV)) 32.dp else 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(if (isLayout(TV)) 32.dp else 16.dp))
        Box(
            modifier = Modifier
                .size(76.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_baseline_public_24),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(42.dp),
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.browser_start_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.browser_start_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth(0.85f),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WhiteButton(
                text = stringResource(R.string.browser_history),
                modifier = Modifier.weight(1f),
                onClick = onHistory,
            )
            WhiteButton(
                text = stringResource(R.string.browser_recent_media),
                modifier = Modifier.weight(1f),
                onClick = onRecent,
            )
        }
        Spacer(Modifier.height(8.dp))
        WhiteButton(
            text = stringResource(R.string.browser_open_media_link),
            modifier = Modifier.fillMaxWidth(),
            onClick = onOpenLink,
        )
        Spacer(Modifier.height(24.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.browser_saved_sites),
                style = MaterialTheme.typography.titleMedium,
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
        Spacer(Modifier.height(10.dp))

        if (bookmarks.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedShape(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.browser_no_bookmarks),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.browser_no_bookmarks_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            bookmarks.take(12).forEach { bookmark ->
                BookmarkCard(bookmark = bookmark, onOpen = onOpen, onDelete = onDelete)
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun BookmarkCard(
    bookmark: BrowserBookmark,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedShape())
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .focusOutline()
            .clickable { onOpen(bookmark.url) }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = bookmark.title.ifBlank { BrowserUrls.displayHost(bookmark.url) }.take(1).uppercase(),
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleMedium,
            )
        }
        Spacer(Modifier.width(12.dp))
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
        WhiteIconButton(
            onClick = { onDelete(bookmark.url) },
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.delete_24px),
                contentDescription = stringResource(R.string.browser_delete_bookmark),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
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
    LaunchedEffect(Unit) {
        if (isTv) runCatching { firstFocus.requestFocus() }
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
                onClick = onRescan,
            )
            BrowserIconButton(
                icon = R.drawable.close_24px,
                description = stringResource(R.string.browser_close),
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
                        .clickable { onPlay(item) }
                        .padding(12.dp)
                    if (index == 0) cardModifier = cardModifier.focusRequester(firstFocus)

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
                                onClick = { onCopy(item.url) },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            BrowserIconButton(
                                icon = R.drawable.ic_baseline_open_in_new_24,
                                description = stringResource(R.string.browser_media_open),
                                onClick = { onOpen(item.url) },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WhiteButton(
                                text = stringResource(R.string.browser_media_play),
                                modifier = Modifier.weight(1f),
                                onClick = { onPlay(item) },
                            )
                            if (item.kind != MediaKind.DASH) {
                                WhiteButton(
                                    text = stringResource(R.string.browser_media_download),
                                    modifier = Modifier.weight(1f),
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
        SheetHeader(title = stringResource(R.string.browser_bookmarks_title), onDismiss = onDismiss)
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
        SheetHeader(title = stringResource(R.string.browser_tabs_title), onDismiss = onDismiss)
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
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (isTv) runCatching { firstFocus.requestFocus() }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        SheetHeader(title = title, onDismiss = onDismiss)
        Spacer(Modifier.height(8.dp))
        if (items.isEmpty()) {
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
                itemsIndexed(items, key = { _, item -> item.first }) { index, item ->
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
        SheetHeader(title = stringResource(R.string.browser_recent_media), onDismiss = onDismiss)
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
    siteAllowed: Boolean,
    onToggleAdBlock: () -> Unit,
    onToggleFilterLists: () -> Unit,
    onToggleSponsorBlock: () -> Unit,
    onToggleDesktopUserAgent: () -> Unit,
    onToggleThirdPartyCookies: () -> Unit,
    onToggleAutoPlay: () -> Unit,
    onToggleSaveRecent: () -> Unit,
    onToggleSite: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenRecent: () -> Unit,
    onClearData: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (isTv) runCatching { firstFocus.requestFocus() }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        SheetHeader(title = stringResource(R.string.browser_settings_title), onDismiss = onDismiss)
        Spacer(Modifier.height(8.dp))

        BrowserSwitchRow(
            label = stringResource(R.string.browser_adblock),
            checked = adBlockEnabled,
            onCheckedChange = { onToggleAdBlock() },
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
                modifier = Modifier.weight(1f).focusOutline().let { it },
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
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun BrowserSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = checked, onCheckedChange = { onCheckedChange(it) })
    }
}

@Composable
private fun SheetHeader(title: String, onDismiss: () -> Unit) {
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
