package com.lagradost.cloudstream3.ui.browser

import android.content.Context
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamProvider
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamSession
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.LinkBlocker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** UI state for one browser tab. Each tab has its own WebView, URL, history and media list. */
class BrowserTabState(
    val id: Long,
    initialUrl: String = "",
    initialTitle: String = "",
) {
    var addressText by mutableStateOf(initialUrl)
    var url by mutableStateOf(initialUrl)
    var title by mutableStateOf(initialTitle)
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    var isLoading by mutableStateOf(false)
    var progress by mutableStateOf(0)
    var detectedMedia by mutableStateOf<List<DetectedMedia>>(emptyList())
    var blockedAds by mutableStateOf(0)
    var isFullscreen by mutableStateOf(false)
    var autoPlayTriggered by mutableStateOf(false)
    /** Direct stream links have no rendered webpage; show a native ready-to-play card instead. */
    var isDirectMedia by mutableStateOf(false)
    /** License endpoint/headers/scheme captured from the page's own player requests. */
    var drmLicenseUrl by mutableStateOf<String?>(null)
    var drmLicenseHeaders by mutableStateOf<Map<String, String>>(emptyMap())
    var drmScheme by mutableStateOf<DrmScheme?>(null)
    /** Set only after the page/embed reports real playback; gates URL-only autoplay. */
    var playbackStartedAt by mutableStateOf(0L)
    /** Avoids writing the same site-player playback to Recently played more than once. */
    var recentNotifiedUrl: String? = null
    var lastContentUrl: String = ""
    var adRecoveryRetries by mutableStateOf(0)
    val history = mutableStateListOf<BrowserVisit>()

    val displayTitle: String
        get() = title.ifBlank { BrowserUrls.displayHost(url).takeIf { it.isNotBlank() } ?: url }
}

/**
 * Owns one WebView per tab. WebViews are kept alive while switched (so page state is not lost),
 * attached to a single Compose-owned container, and destroyed when a tab closes or the browser
 * leaves the screen.
 */
class BrowserTabManager(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val views = mutableMapOf<Long, BrowserWebView>()
    private var nextId = System.currentTimeMillis()
    private var container: FrameLayout? = null
    private var refreshLayout: SwipeRefreshLayout? = null
    private var lastSponsorVideoId: String? = null

    val tabs = mutableStateListOf<BrowserTabState>()
    var activeIndex by mutableStateOf(0)
        private set

    val activeTab: BrowserTabState?
        get() = tabs.getOrNull(activeIndex)

    var lastError by mutableStateOf<String?>(null)
        private set

    var onAppLink: ((String) -> Unit)? = null
    var onAutoPlay: ((DetectedMedia) -> Unit)? = null
    /** Site-player playback also belongs in browser-only Recently played. */
    var onVideoPlayed: ((DetectedMedia) -> Unit)? = null

    init {
        val saved = BrowserSettings.savedTabs()
        if (saved.isEmpty()) {
            tabs += BrowserTabState(nextId++)
        } else {
            saved.forEach { url ->
                tabs += BrowserTabState(nextId++, initialUrl = url, initialTitle = BrowserUrls.displayHost(url))
            }
            activeIndex = BrowserSettings.savedActiveTab().coerceIn(0, tabs.lastIndex)
            // Restoring only the address bar used to leave a black AndroidView after the process
            // or Activity was recreated. Load each saved tab into its own WebView immediately.
            tabs.forEach { tab ->
                if (tab.url.isBlank()) return@forEach
                openSavedTab(tab, tab.url)
            }
        }
    }

    /** Creates (or replaces) the native container used by Compose. */
    fun createContainer(context: Context): FrameLayout {
        // Pull down from the top of a page to reload it on every screen size, tablets included.
        // The WebView keeps its opaque background and scroll-settle redraw so the wrapper does
        // not leave unpainted tiles after scrolling back up.
        val swipe = SwipeRefreshLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setColorSchemeColors(Color.WHITE)
            setProgressBackgroundColorSchemeColor(Color.parseColor("#2B2B2B"))
            setOnRefreshListener {
                if (activeTab?.url.isNullOrBlank()) {
                    isRefreshing = false
                    return@setOnRefreshListener
                }
                reload()
            }
        }
        val frame = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(
                swipe,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            )
        }
        refreshLayout = swipe
        container = frame
        attachActiveView()
        return frame
    }

    fun syncContainer(frame: FrameLayout) {
        if (container !== frame) container = frame
        // This runs on ordinary Compose recompositions. Do not resume/invalidate here: a live
        // WebView repaints with holes when its rendering state is touched during a scroll.
        attachActiveView()
    }

    fun load(input: String): Boolean {
        val url = BrowserUrls.cleanNavigationUrl(BrowserUrls.normalizeInput(input)) ?: return false
        if (LinkBlocker.isBlocked(url)) {
            lastError = "Link blocked"
            return false
        }

        val tab = activeTab ?: return false
        prepareTab(tab, url)
        if (prepareDirectMedia(tab, url)) return true
        if (probeDirectMediaHost(tab, url)) return true
        viewFor(tab).loadPage(url)
        saveTabs()
        return true
    }

    /**
     * History and bookmarks are saved web pages. Opening them must always render the page, never
     * take the direct/hosted-media shortcut used by the address bar for pasted video links.
     */
    fun loadWebPage(input: String): Boolean {
        val url = BrowserUrls.cleanNavigationUrl(BrowserUrls.normalizeInput(input)) ?: return false
        if (LinkBlocker.isBlocked(url)) {
            lastError = "Link blocked"
            return false
        }

        val tab = activeTab ?: return false
        prepareTab(tab, url)
        viewFor(tab).loadPage(url)
        saveTabs()
        return true
    }

    /**
     * Browser cookies and User-Agent for a URL the user pasted into the address bar. Signed CDNs
     * reject the same link when it is probed without the session the WebView already has.
     */
    fun headersFor(url: String): Map<String, String> =
        views[activeTab?.id]?.headersForUrl(url) ?: mapOf("User-Agent" to USER_AGENT)

    private fun prepareTab(tab: BrowserTabState, url: String) {
        tab.addressText = url
        tab.url = url
        tab.title = ""
        tab.detectedMedia = emptyList()
        tab.blockedAds = 0
        tab.autoPlayTriggered = false
        tab.isDirectMedia = false
        tab.playbackStartedAt = 0L
        tab.recentNotifiedUrl = null
        tab.adRecoveryRetries = 0
        tab.drmLicenseUrl = null
        tab.drmLicenseHeaders = emptyMap()
        tab.drmScheme = null
        tab.lastContentUrl = url
    }

    /**
     * Direct stream links must never be rendered by the WebView: it either shows a black page or
     * starts the site's own player. Keep them as a detected item so the user still presses Play.
     */
    private fun prepareDirectMedia(tab: BrowserTabState, url: String): Boolean {
        val headers = viewFor(tab).headersForUrl(url)
        MediaSniffer.detect(url, pageUrl = url, headers = headers)?.let { media ->
            applyDirectMedia(tab, url, media)
            return true
        }
        if (MediaSniffer.isIndividualTsSegment(url)) {
            tab.isDirectMedia = true
            viewFor(tab).showDirectMediaPlaceholder()
            lastError = appContext.getString(R.string.browser_media_segment_unsupported)
            return true
        }
        if (MediaSniffer.isInitSegment(url)) {
            tab.isDirectMedia = true
            viewFor(tab).showDirectMediaPlaceholder()
            lastError = appContext.getString(R.string.browser_media_init_segment)
            return true
        }
        return false
    }

    private fun applyDirectMedia(tab: BrowserTabState, url: String, media: DetectedMedia) {
        tab.detectedMedia = listOf(media)
        tab.isDirectMedia = true
        tab.title = media.name?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
            ?: BrowserUrls.displayHost(url)
        viewFor(tab).showDirectMediaPlaceholder()
        addHistory(tab, url, tab.title)
        saveTabs()
    }

    private fun openSavedTab(tab: BrowserTabState, url: String) {
        if (prepareDirectMedia(tab, url)) return
        if (probeDirectMediaHost(tab, url)) return
        viewFor(tab).loadPage(url)
        saveTabs()
    }

    /**
     * Some downloads (notably Google's opaque video-downloads URLs) have no file extension. Ask
     * the CDN with HEAD and use its Content-Type/Content-Disposition instead of rendering a black
     * WebView page or guessing from the URL.
     */
    private fun probeDirectMediaHost(tab: BrowserTabState, url: String): Boolean {
        if (!MediaSniffer.isDirectMediaDownloadHost(url)) return false
        val headers = viewFor(tab).headersForUrl(url)
        scope.launch {
            val response = withContext(Dispatchers.IO) {
                runCatching {
                    app.head(
                        url,
                        headers = headers,
                        timeout = 5L,
                    )
                }.getOrNull()
            }
            if (activeTab?.id != tab.id || tab.url != url) return@launch

            fun headerValue(name: String): String? = response?.headers?.get(name)

            val media = MediaSniffer.detectFromHeaders(
                url = url,
                contentType = headerValue("Content-Type"),
                contentDisposition = headerValue("Content-Disposition"),
                pageUrl = url,
                headers = headers,
            )
            if (media == null) {
                viewFor(tab).loadPage(url)
                saveTabs()
                return@launch
            }
            applyDirectMedia(tab, url, media.copy(pageUrl = url))
        }
        return true
    }

    fun newTab(url: String = ""): BrowserTabState {
        val clean = url.takeIf { it.isNotBlank() }?.let(BrowserUrls::cleanNavigationUrl)
        val tab = BrowserTabState(
            id = nextId++,
            initialUrl = clean.orEmpty(),
            initialTitle = clean?.let(BrowserUrls::displayHost).orEmpty(),
        )
        tabs.add(tab)
        activeIndex = tabs.lastIndex
        refreshLayout?.isRefreshing = false
        if (clean != null) {
            prepareTab(tab, clean)
            if (!prepareDirectMedia(tab, clean) && !probeDirectMediaHost(tab, clean)) {
                viewFor(tab).loadPage(clean)
            }
        }
        attachActiveView()
        saveTabs()
        return tab
    }

    fun closeTab(index: Int) {
        if (tabs.isEmpty()) return
        val safeIndex = index.coerceIn(0, tabs.lastIndex)
        val tab = tabs[safeIndex]
        views.remove(tab.id)?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroyBrowser()
        }
        tabs.removeAt(safeIndex)
        if (tabs.isEmpty()) tabs.add(BrowserTabState(nextId++))

        activeIndex = when {
            safeIndex < tabs.size -> safeIndex
            else -> tabs.lastIndex
        }.coerceIn(0, tabs.lastIndex)
        refreshLayout?.isRefreshing = false
        attachActiveView()
        saveTabs()
    }

    fun selectTab(index: Int) {
        if (index !in tabs.indices || index == activeIndex) return
        views[activeTab?.id]?.pauseBrowser()
        activeIndex = index
        refreshLayout?.isRefreshing = false
        attachActiveView()
        views[activeTab?.id]?.resumeBrowser()
        saveTabs()
    }

    fun goBack() = activeTab?.let { viewFor(it).goBack() }
    /** Final back/swipe-back target: always the browser's own start page. */
    fun goHome() = activeTab?.let { viewFor(it).goHome() }
    fun goForward() = activeTab?.let { viewFor(it).goForward() }

    /** Gives the rendered page keyboard focus so d-pad navigation can reach its links. */
    fun requestPageFocus() {
        val view = views[activeTab?.id] ?: return
        view.post {
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.requestFocus()
        }
    }

    /** TV page scrolling. Direction is -1 for up and 1 for down. */
    fun scrollPage(direction: Int) {
        val view = views[activeTab?.id] ?: return
        view.post {
            val step = (view.measuredHeight * 0.8f).toInt().coerceAtLeast(240)
            view.scrollBy(0, step * direction)
        }
    }

    fun reload() = activeTab?.let { tab ->
        refreshLayout?.isRefreshing = true
        viewFor(tab).reload()
        // A page can finish without firing WebView callbacks (blank/home state). Never leave
        // the swipe indicator spinning forever in that case.
        refreshLayout?.postDelayed({
            if (!tab.isLoading) refreshLayout?.isRefreshing = false
        }, 800L)
    }
    fun stopLoading() = activeTab?.let { tab ->
        viewFor(tab).stopLoading()
        refreshLayout?.isRefreshing = false
    }
    fun rescan() = activeTab?.let { viewFor(it).rescanPage() }
    fun exitFullscreen() = activeTab?.let { viewFor(it).exitFullscreen() }

    fun applySettings() {
        val enabled = BrowserSettings.adBlockEnabled
        val desktop = BrowserSettings.desktopUserAgent
        val thirdParty = BrowserSettings.thirdPartyCookiesEnabled
        views.forEach { (_, view) ->
            view.applySettings(
                adBlockEnabled = enabled,
                siteAllowed = BrowserSettings.isSiteAllowed(view.url.orEmpty()),
                desktopUserAgent = desktop,
                thirdPartyCookiesEnabled = thirdParty,
            )
        }
    }

    fun toggleCurrentSiteAdBlock(): Boolean {
        val url = activeTab?.url.orEmpty()
        val allowed = BrowserSettings.toggleSiteAllowed(url)
        applySettings()
        return allowed
    }

    /** Clears an anti-adblock wall's saved state and reloads, even when AdBlock is off. */
    fun toggleAntiAdblockBypass(): Boolean {
        val tab = activeTab ?: return false
        val url = tab.url
        if (url.isBlank()) return false
        val enabled = BrowserSettings.toggleAntiAdblockBypass(url)
        viewFor(tab).clearSiteData(url)
        applySettings()
        reload()
        return enabled
    }

    fun injectSponsorSegments(videoId: String, script: String) {
        val tab = activeTab ?: return
        if (SponsorBlock.videoIdFromUrl(tab.url) != videoId) return
        viewFor(tab).injectScript(script)
    }

    fun clearError() {
        lastError = null
    }

    /**
     * Full reset: WebView storage/cookies plus every saved copy that can restore the old session.
     * Keeps general preferences (adblock, desktop site, autoplay) but drops all login state.
     */
    fun clearAllData() {
        views.values.forEach { it.clearAllBrowserData() }
        runCatching {
            val manager = CookieManager.getInstance()
            manager.removeAllCookies { }
            manager.flush()
        }
        BrowserSessionBackup.clear(appContext)
        BrowserSettings.clearSessionState()
        CustomLiveStreamSession.clear()
        CustomLiveStreamProvider.invalidateCaches()

        views.values.forEach { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroyBrowser()
        }
        views.clear()
        tabs.clear()
        tabs += BrowserTabState(nextId++)
        activeIndex = 0
        refreshLayout?.isRefreshing = false
        attachActiveView()
        saveTabs()
        clearError()
    }

    fun pause(onPaused: (() -> Unit)? = null) {
        // A background tab can still own an audio track. Silence every live WebView when the
        // browser leaves the foreground or hands media to CloudStream's own player.
        val openViews = views.values.toList()
        if (openViews.isEmpty()) {
            onPaused?.invoke()
            return
        }
        val remaining = AtomicInteger(openViews.size)
        openViews.forEach { view ->
            view.pauseBrowser {
                if (remaining.decrementAndGet() == 0) onPaused?.invoke()
            }
        }
    }

    fun resume() {
        val view = views[activeTab?.id] ?: return
        view.resumeBrowser()
        view.post { attachActiveView() }
    }

    /** PiP can resize the browser window; restore every WebView to full width/height and repaint. */
    fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        views.values.forEach { it.onPictureInPictureModeChanged(isInPictureInPictureMode) }
        container?.post { attachActiveView() }
    }

    fun destroy() {
        scope.cancel()
        container = null
        refreshLayout = null
        views.values.forEach { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroyBrowser()
        }
        views.clear()
        tabs.clear()
    }

    private fun viewFor(tab: BrowserTabState): BrowserWebView =
        views.getOrPut(tab.id) {
            BrowserWebView(appContext).apply {
                listener = TabListener(tab)
                applySettings(
                    adBlockEnabled = BrowserSettings.adBlockEnabled,
                    siteAllowed = BrowserSettings.isSiteAllowed(tab.url),
                    desktopUserAgent = BrowserSettings.desktopUserAgent,
                    thirdPartyCookiesEnabled = BrowserSettings.thirdPartyCookiesEnabled,
                )
            }
        }

    private fun attachActiveView() {
        val frame = container ?: return
        val tab = activeTab ?: return
        val view = viewFor(tab)
        val host: ViewGroup = refreshLayout ?: frame

        views.forEach { (id, other) ->
            if (id != tab.id && other.parent === host) host.removeView(other)
        }
        if (view.parent !== host) {
            (view.parent as? ViewGroup)?.removeView(view)
            host.addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            )
        }
    }

    private fun saveTabs() {
        BrowserSettings.saveTabs(tabs.map { it.url }, activeIndex)
    }

    private fun addHistory(tab: BrowserTabState, url: String, title: String) {
        val clean = BrowserUrls.cleanNavigationUrl(url) ?: return
        val existing = tab.history.filterNot { BrowserUrls.samePage(it.url, clean) }
        tab.history.clear()
        tab.history.add(0, BrowserVisit(clean, title, System.currentTimeMillis()))
        tab.history.addAll(existing.take(49))
        BrowserHistory.add(clean, title)
    }

    /** Reset Compose-visible tab state when the WebView reaches browser home. */
    private fun resetTabToHome(tab: BrowserTabState) {
        tab.addressText = ""
        tab.url = ""
        tab.title = ""
        tab.detectedMedia = emptyList()
        tab.blockedAds = 0
        tab.isDirectMedia = false
        tab.autoPlayTriggered = false
        tab.playbackStartedAt = 0L
        tab.drmLicenseUrl = null
        tab.drmLicenseHeaders = emptyMap()
        tab.drmScheme = null
        tab.isLoading = false
        tab.progress = 100
        tab.canGoBack = false
        tab.canGoForward = false
        tab.lastContentUrl = ""
        tab.adRecoveryRetries = 0
        saveTabs()
    }

    private inner class TabListener(private val tab: BrowserTabState) : BrowserWebView.Listener {
        override fun onStateChanged(
            canGoBack: Boolean,
            canGoForward: Boolean,
            isLoading: Boolean,
            progress: Int,
        ) {
            tab.canGoBack = canGoBack
            tab.canGoForward = canGoForward
            tab.isLoading = isLoading
            tab.progress = progress
        }

        override fun onPageStarted(url: String) {
            if (url == "about:blank") return
            val previousUrl = tab.url
            if (!AdBlockEngine.isAdRedirect(url, previousUrl)) tab.lastContentUrl = url
            tab.addressText = url
            tab.url = url
            tab.detectedMedia = emptyList()
            tab.isDirectMedia = false
            tab.blockedAds = 0
            tab.autoPlayTriggered = false
            tab.drmLicenseUrl = null
            tab.drmLicenseHeaders = emptyMap()
            tab.drmScheme = null
        }

        override fun onPageFinished(url: String, title: String) {
            if (url == "about:blank") return
            tab.addressText = url
            tab.url = url
            if (title.isNotBlank()) tab.title = title
            if (!AdBlockEngine.isAdRedirect(url, tab.lastContentUrl) &&
                BrowserUrls.samePage(url, tab.lastContentUrl)
            ) tab.adRecoveryRetries = 0
            MediaSniffer.detectHosted(url, url)?.let { hosted ->
                if (tab.detectedMedia.none { it.url == hosted.url }) {
                    tab.detectedMedia = tab.detectedMedia + hosted
                }
            }
            addHistory(tab, url, title.ifBlank { tab.title })
            saveTabs()
            CustomLiveStreamProvider.onBrowserLogin(url)
            if (activeTab?.id == tab.id) refreshLayout?.isRefreshing = false
        }

        override fun onHome() {
            resetTabToHome(tab)
            if (activeTab?.id == tab.id) refreshLayout?.isRefreshing = false
        }

        override fun onUrlChanged(url: String) {
            if (url == "about:blank") return
            val previousUrl = tab.url
            if (!AdBlockEngine.isAdRedirect(url, previousUrl)) tab.lastContentUrl = url
            tab.addressText = url
            tab.url = url
            // Hash routes select a different stream without a document reload. Let the
            // newly discovered media become an autoplay candidate again.
            if (url != previousUrl) {
                tab.autoPlayTriggered = false
                tab.playbackStartedAt = 0L
                tab.recentNotifiedUrl = null
                tab.detectedMedia = emptyList()
            }
            SponsorBlock.videoIdFromUrl(url)?.let { loadSponsorBlock(it) }
        }

        override fun onMediaDetected(media: DetectedMedia) {
            val enriched = applyLicense(media)
            tab.detectedMedia = MediaSniffer.add(tab.detectedMedia, enriched)
            tab.adRecoveryRetries = 0
            considerRecentPlayback()
            considerAutoPlay()
        }

        private fun applyLicense(media: DetectedMedia): DetectedMedia {
            if (media.kind !in setOf(MediaKind.DASH, MediaKind.HLS) || media.drmKey != null ||
                media.drmLicenseUrl != null || tab.drmLicenseUrl == null
            ) return media
            return media.copy(
                drmLicenseUrl = tab.drmLicenseUrl,
                drmLicenseHeaders = tab.drmLicenseHeaders,
                drmScheme = media.drmScheme
                    ?: tab.drmScheme
                    ?: MediaSniffer.drmSchemeFromText(tab.drmLicenseUrl),
            )
        }

        override fun onPlaybackStateChanged(active: Boolean, startedAt: Long) {
            tab.playbackStartedAt = if (active && startedAt > 0L) startedAt else 0L
            if (active) {
                considerRecentPlayback()
                considerAutoPlay()
            }
        }

        override fun onAdBlocked(url: String) {
            tab.blockedAds += 1
        }

        override fun onYouTubeVideo(videoId: String) = loadSponsorBlock(videoId)

        override fun onDownload(media: DetectedMedia) {
            tab.detectedMedia = MediaSniffer.add(tab.detectedMedia, applyLicense(media))
        }

        override fun onDrmLicense(url: String, headers: Map<String, String>, scheme: DrmScheme?) {
            val detectedScheme = scheme ?: MediaSniffer.drmSchemeFromText(url)
            tab.drmLicenseUrl = url
            tab.drmLicenseHeaders = headers
            tab.drmScheme = detectedScheme ?: tab.drmScheme
            tab.detectedMedia = tab.detectedMedia.map { media ->
                if (media.kind in setOf(MediaKind.DASH, MediaKind.HLS) &&
                    media.drmKey == null && media.drmLicenseUrl == null
                ) {
                    media.copy(
                        drmLicenseUrl = url,
                        drmLicenseHeaders = headers,
                        drmScheme = media.drmScheme ?: detectedScheme,
                    )
                } else media
            }
        }

        override fun onAppScheme(url: String) {
            onAppLink?.invoke(url)
        }

        /**
         * Ad links are stopped at the click itself. If a site still managed to commit an ad page,
         * jump straight back to the last real page and rescan it immediately.
         */
        override fun onAdRedirect(url: String, needsBack: Boolean) {
            if (!BrowserSettings.adBlockEnabled || BrowserSettings.isSiteAllowed(tab.url)) return
            if (tab.adRecoveryRetries >= 3) return
            tab.adRecoveryRetries += 1
            tab.autoPlayTriggered = false
            tab.playbackStartedAt = 0L
            tab.blockedAds += 1

            val view = viewFor(tab)
            val returnUrl = tab.lastContentUrl.takeIf { it.isNotBlank() && !BrowserUrls.samePage(it, url) }
            scope.launch {
                when {
                    needsBack && view.canGoBack() -> view.goBack()
                    needsBack && !returnUrl.isNullOrBlank() -> view.loadPage(returnUrl)
                }
                delay(80)
                if (activeTab?.id == tab.id) {
                    val restored = returnUrl ?: view.url.orEmpty().ifBlank { tab.url }
                    tab.addressText = restored
                    tab.url = restored
                    view.rescanPage()
                }
            }
        }

        /**
         * Sites often play video in their own WebView player, so the CloudStream Play button is
         * never pressed. Save that real playback to browser-only Recently played as well.
         */
        private fun considerRecentPlayback() {
            val handler = onVideoPlayed ?: return
            val page = tab.url
            val startedAt = tab.playbackStartedAt
            if (page.isBlank() || startedAt <= 0L || page == tab.recentNotifiedUrl) return
            val candidate = MediaSniffer.sort(tab.detectedMedia).firstOrNull { media ->
                media.kind != MediaKind.AUDIO &&
                        media.playbackAt >= startedAt - 1500L &&
                        MediaSniffer.isPlayableRecentCandidate(media, page)
            } ?: return
            tab.recentNotifiedUrl = page
            scope.launch {
                delay(120)
                if (activeTab?.id == tab.id) handler(candidate)
            }
        }

        private fun considerAutoPlay() {
            if (!BrowserSettings.autoPlayDetectedMedia || tab.autoPlayTriggered) return
            // A URL alone is not enough: sites prefetch manifests and hide posters with media
            // configs. Only switch after the page/embed confirms that playback actually began.
            val startedAt = tab.playbackStartedAt
            if (startedAt <= 0L) return
            val handler = onAutoPlay ?: return
            tab.autoPlayTriggered = true
            scope.launch {
                // Short enough to feel instant, but lets quality variants arrive together.
                delay(120)
                val sincePlayback = startedAt - 1500L
                val candidate = MediaSniffer.sort(tab.detectedMedia)
                    .firstOrNull { media ->
                        media.kind != MediaKind.AUDIO && media.playbackAt >= sincePlayback &&
                                MediaSniffer.isPlayableRecentCandidate(media, tab.url)
                    }
                if (candidate == null) {
                    // Playback was reported before the stream request was seen; keep watching for
                    // the next snapshot/network observation.
                    tab.autoPlayTriggered = false
                    return@launch
                }
                if (activeTab?.id == tab.id) handler(candidate)
            }
        }

        override fun onError(message: String) {
            if (message.isNotBlank()) lastError = message
            if (activeTab?.id == tab.id) refreshLayout?.isRefreshing = false
        }

        override fun onFullscreenChanged(isFullscreen: Boolean) {
            tab.isFullscreen = isFullscreen
        }

        private fun loadSponsorBlock(videoId: String) {
            if (!BrowserSettings.sponsorBlockEnabled || videoId == lastSponsorVideoId) return
            lastSponsorVideoId = videoId
            scope.launch {
                val segments = SponsorBlock.segmentsFor(videoId)
                if (segments.isEmpty()) return@launch
                injectSponsorSegments(videoId, SponsorBlock.skipScript(videoId, segments))
            }
        }
    }
}
