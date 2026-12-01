package com.lagradost.cloudstream3.ui.browser

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.network.DeviceIdentity
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_PLAYER
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_REPO
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_RESUME_WATCHING
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_SEARCH
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_SHARE
import com.lagradost.cloudstream3.utils.LinkBlocker
import com.lagradost.cloudstream3.utils.UIHelper.hideSystemUI
import com.lagradost.cloudstream3.utils.UIHelper.showSystemUI
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * WebView tuned for browsing normal websites and exporting playable media.
 *
 * No JavaScript interface is exposed. Page scripts can only return values to evaluateJavascript
 * callbacks that the app explicitly requested, which keeps the native surface minimal.
 */
class BrowserWebView(context: Context) : WebView(context.applicationContext) {

    /** Tablets need the wide layout even when Desktop site is off, or pages render half-width. */
    private val largeScreen = context.resources.configuration.smallestScreenWidthDp >= 600
    private var pipActive = false

    /** History flings are only claimed in this strip, so page carousels keep normal swipes. */
    private val historyEdgePx =
        (48 * context.resources.displayMetrics.density).toInt().coerceAtLeast(24)

    interface Listener {
        fun onStateChanged(
            canGoBack: Boolean,
            canGoForward: Boolean,
            isLoading: Boolean,
            progress: Int,
        )

        fun onPageStarted(url: String)
        fun onPageFinished(url: String, title: String)
        fun onUrlChanged(url: String)
        /** The tab reached its final back target: the browser's own start page. */
        fun onHome()
        fun onMediaDetected(media: DetectedMedia)
        fun onPlaybackStateChanged(active: Boolean, startedAt: Long)
        fun onAdBlocked(url: String)
        fun onYouTubeVideo(videoId: String)
        fun onDownload(media: DetectedMedia)
        fun onDrmLicense(url: String, headers: Map<String, String>, scheme: DrmScheme?)
        fun onAppScheme(url: String)
        fun onAdRedirect(url: String, needsBack: Boolean)
        fun onError(message: String)
        fun onFullscreenChanged(isFullscreen: Boolean)
    }

    var listener: Listener? = null

    /** Read on the main thread only: shouldInterceptRequest runs on a WebView worker. */
    private var cachedUserAgent: String = DeviceIdentity.userAgent

    private var adBlockEnabled = true
    private var siteAllowed = false
    private var thirdPartyCookiesEnabled = false
    private var thirdPartyCookiesApplied = false
    private var lastPageUrl: String? = null
    private var currentPageUrl: String? = null
    private var lastPlaybackActive = false
    private var lastPlaybackAt = 0L
    private var loading = false
    private var progress = 0
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var fullscreenHost: ViewGroup? = null
    private var fullscreenActivity: Activity? = null
    private var fullscreen = false

    val isFullscreen: Boolean
        get() = fullscreen

    private val mainHandler = Handler(Looper.getMainLooper())
    private val chromeClient = BrowserChromeClient()
    private var pageActive = false
    /** True while the delayed/periodic media snapshots are queued. */
    private var snapshotsScheduled = false
    private val snapshotRunnable = Runnable { rescanPage() }
    /** Defers WebView.onPause until the page's own media has been explicitly stopped. */
    private var pendingPauseCallback: (() -> Unit)? = null
    private val pauseNotified = AtomicBoolean(false)
    /** True only after WebView.onPause actually ran, so resume never fires an unmatched onResume. */
    private var nativePaused = false
    private val suspendWebViewRunnable = Runnable {
        if (!pageActive && !nativePaused) {
            runCatching { onPause() }
            nativePaused = true
        }
        if (pauseNotified.compareAndSet(false, true)) {
            pendingPauseCallback?.invoke()
            pendingPauseCallback = null
        }
    }
    /** Normal tablet repaints stay hardware-accelerated; PiP uses [forceFullSurfaceRepaint]. */
    private val delayedRepaintRunnable = Runnable { postInvalidate() }
    private val restoreHardwareLayerRunnable = Runnable {
        setLayerType(View.LAYER_TYPE_NONE, null)
        requestFullRepaint()
    }

    private fun requestFullRepaint() {
        postInvalidateOnAnimation()
        (parent as? View)?.postInvalidateOnAnimation()
        if (largeScreen) {
            mainHandler.removeCallbacks(delayedRepaintRunnable)
            mainHandler.postDelayed(delayedRepaintRunnable, 120L)
        }
    }

    /**
     * PiP plus scrolling can leave a tablet WebView with a half-height surface: only the top tiles
     * are invalidated and the rest stays black. Reassert full-size layout and briefly toggle the
     * layer so Android rebuilds the whole surface instead of repainting stale tiles.
     */
    private fun forceFullSurfaceRepaint() {
        (parent as? ViewGroup)?.let { parent ->
            val params = layoutParams
            if (params == null ||
                params.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                params.height != ViewGroup.LayoutParams.MATCH_PARENT
            ) {
                layoutParams = fullscreenLayoutParams(parent)
            }
        }
        requestLayout()
        (parent as? View)?.requestLayout()
        postInvalidate()
        (parent as? View)?.postInvalidate()
        if (largeScreen) {
            mainHandler.removeCallbacks(restoreHardwareLayerRunnable)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            mainHandler.postDelayed(restoreHardwareLayerRunnable, 150L)
        }
        post { requestFullRepaint() }
    }

    private fun fullscreenLayoutParams(parent: ViewGroup): ViewGroup.LayoutParams =
        if (parent is FrameLayout) {
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        } else {
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

    /**
     * Reasserts edge-to-edge layout after a PiP transition. Without this, the WebView or its
     * fullscreen video view can keep the smaller PiP bounds and only paint the top half.
     */
    fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        pipActive = isInPictureInPictureMode
        customView?.let { view ->
            val parent = view.parent as? ViewGroup ?: fullscreenHost
            if (parent != null) view.layoutParams = fullscreenLayoutParams(parent)
            view.bringToFront()
        }
        forceFullSurfaceRepaint()
    }
    /** Playback can start long after page load, so keep observing while the tab is visible. */
    private val periodicSnapshotRunnable = object : Runnable {
        override fun run() {
            if (!pageActive || !isAttachedToWindow) {
                snapshotsScheduled = false
                return
            }
            rescanPage()
            mainHandler.postDelayed(this, 2_000L)
        }
    }

    private fun stopSnapshots() {
        mainHandler.removeCallbacks(snapshotRunnable)
        mainHandler.removeCallbacks(periodicSnapshotRunnable)
        snapshotsScheduled = false
    }

    private val emptyResponse: WebResourceResponse
        get() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    /** True only when blocking is enabled and the current site has not been allowlisted. */
    private val isAdBlockingActive: Boolean
        get() = adBlockEnabled && !siteAllowed

    init {
        // A transparent WebView surface leaves unpainted tiles black when a large page scrolls
        // back up on tablets. Give it an opaque, theme-matched background so those areas repaint.
        val backgroundAttrs = context.obtainStyledAttributes(
            intArrayOf(R.attr.primaryBlackBackground)
        )
        val webBackground = try {
            backgroundAttrs.getColor(0, Color.rgb(17, 17, 17))
        } finally {
            backgroundAttrs.recycle()
        }
        setBackgroundColor(webBackground)

        // Tablets use the wide layout from the first frame. Set the scale once here; calling it
        // again during a scroll resets the WebView zoom and leaves a half-repainted page.
        if (largeScreen) {
            setInitialScale(0)
            // A large WebView can leave a stale tile after a fling. Request one redraw on the next
            // animation frame once scrolling settles. This keeps hardware acceleration on, so the
            // page stays smooth instead of dropping to slow software rendering.
            var settleRedraw: Runnable? = null
            setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                if (scrollY == oldScrollY) return@setOnScrollChangeListener
                settleRedraw?.let { mainHandler.removeCallbacks(it) }
                val runnable = Runnable {
                    if (pipActive) forceFullSurfaceRepaint() else requestFullRepaint()
                }
                settleRedraw = runnable
                mainHandler.postDelayed(runnable, 90L)
            }
        }

        // TV navigation needs the WebView itself to own focus before a d-pad can reach page links.
        // Touch focus is enabled as well so a tap does not silently drop an existing d-pad focus.
        isFocusable = true
        isFocusableInTouchMode = true

        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = DeviceIdentity.userAgent
            // Mobile Chrome uses a wide viewport with overview mode and no forced zoom. These
            // are already set below; keep them stable on large screens to avoid the repaint
            // regressions the tablet layout depends on.
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            // HTTP media on HTTPS pages is common on streaming sites. All document and script
            // requests still use HTTPS; only passive media may fall back.
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            defaultTextEncodingName = "utf-8"
        }
        cachedUserAgent = settings.userAgentString.orEmpty().ifBlank { USER_AGENT }
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false

        CookieManager.getInstance().setAcceptCookie(true)
        setAcceptThirdPartyCookies(false)

        webViewClient = BrowserClient()
        webChromeClient = chromeClient
        setDownloadListener { url, _, _, mimeType, _ ->
            MediaSniffer.detect(
                rawUrl = url,
                contentType = mimeType,
                pageUrl = lastPageUrl,
                headers = headersFor(url, lastPageUrl),
            )?.let { listener?.onDownload(it) }
        }

        // Only edge flings belong to browser history. A horizontal swipe in the middle of the
        // page must reach the site (card rows, image galleries, maps, carousels); consuming it
        // here made those controls impossible to use and navigated back instead. Only the UP
        // event is consumed when a navigation actually happens, so links and vertical scrolling
        // still reach WebView normally.
        val historyFling = object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(
                down: MotionEvent?,
                up: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (down == null || fullscreen) return false
                val viewWidth = measuredWidth
                if (viewWidth <= 0) return false

                val dx = up.x - down.x
                val dy = up.y - down.y
                if (abs(dx) < 100 || abs(dx) <= abs(dy) * 1.4f ||
                    abs(velocityX) <= abs(velocityY)
                ) return false

                val edge = historyEdgePx.coerceAtMost(viewWidth / 4)
                val fromLeftEdge = down.x <= edge
                val fromRightEdge = down.x >= viewWidth - edge
                return when {
                    // Right edge, swipe left: go back. At the end of page history it lands on
                    // browser home, so it can never move the user to another app screen.
                    dx < 0 && fromRightEdge -> {
                        if (canGoBack()) goBack() else listener?.onHome()
                        true
                    }
                    // Left edge, swipe right: go forward.
                    dx > 0 && fromLeftEdge && canGoForward() -> {
                        goForward()
                        true
                    }
                    // Everything else belongs to the page, including horizontal card rows.
                    else -> false
                }
            }
        }
        val historyDetector = GestureDetector(context, historyFling)
        setOnTouchListener { _, event -> historyDetector.onTouchEvent(event) }

        // Page keys are handled here instead of relying on the WebView default, which varies by
        // Android version. D-pad up/down are deliberately left alone so page links keep focus.
        setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) {
                false
            } else {
                val page = if (measuredHeight > 0) measuredHeight * 3 / 4 else 480
                when (keyCode) {
                    KeyEvent.KEYCODE_PAGE_UP -> {
                        scrollBy(0, -page)
                        true
                    }
                    KeyEvent.KEYCODE_PAGE_DOWN -> {
                        scrollBy(0, page)
                        true
                    }
                    KeyEvent.KEYCODE_MOVE_HOME -> {
                        scrollTo(0, 0)
                        true
                    }
                    KeyEvent.KEYCODE_MOVE_END -> {
                        scrollTo(0, Int.MAX_VALUE)
                        true
                    }
                    else -> false
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            installServiceWorkerBlocking()
        }
    }

    fun applySettings(
        adBlockEnabled: Boolean,
        siteAllowed: Boolean,
        desktopUserAgent: Boolean,
        thirdPartyCookiesEnabled: Boolean,
    ) {
        this.adBlockEnabled = adBlockEnabled
        this.siteAllowed = siteAllowed
        // "Always identify as Phone" takes precedence over the browser's desktop-site toggle.
        // With the setting off, keep the previous behaviour exactly.
        val agent = when {
            DeviceIdentity.forcePhoneIdentity -> DeviceIdentity.MOBILE_USER_AGENT
            desktopUserAgent -> USER_AGENT
            else -> MOBILE_USER_AGENT
        }
        if (settings.userAgentString != agent) settings.userAgentString = agent
        cachedUserAgent = settings.userAgentString.orEmpty().ifBlank { DeviceIdentity.userAgent }
        // On a tablet the narrow phone viewport makes some sites render at half width and reflow
        // after the first scroll. Keep the wide viewport stable; reapplying it (or the scale) on
        // every recomposition resets the WebView mid-scroll and leaves half the page unpainted.
        val wideViewport = desktopUserAgent || largeScreen
        if (settings.useWideViewPort != wideViewport) settings.useWideViewPort = wideViewport
        if (settings.loadWithOverviewMode != wideViewport) {
            settings.loadWithOverviewMode = wideViewport
        }
        this.thirdPartyCookiesEnabled = thirdPartyCookiesEnabled
        updateThirdPartyCookiesForUrl(currentPageUrl ?: lastPageUrl)
    }

    /** Clears cookies and storage a site uses to remember an "adblock detected" state. */
    fun clearSiteData(url: String) {
        val host = runCatching { Uri.parse(url).host }.getOrNull()
            ?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return
        // The anti-adblock bypass must not throw away an account login. Hotstar keeps the
        // session only in these cookies, so clearing them is exactly what logs the user out.
        val keepLogin = host == "hotstar.com" || host.endsWith(".hotstar.com")
        runCatching {
            val manager = CookieManager.getInstance()
            val expired = "Expires=Thu, 01 Jan 1970 00:00:00 GMT"
            manager.getCookie(url).orEmpty()
                .split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { cookie ->
                    val name = cookie.substringBefore('=').trim()
                    if (name.isEmpty()) return@forEach
                    if (keepLogin && LOGIN_COOKIE_NAMES.any { it.equals(name, ignoreCase = true) }) {
                        return@forEach
                    }
                    manager.setCookie(url, "$name=; $expired; Path=/")
                    manager.setCookie(url, "$name=; $expired; Path=/; Domain=$host")
                    manager.setCookie("https://$host/", "$name=; $expired; Path=/; Domain=$host")
                }
            manager.flush()
        }
        runCatching {
            evaluateJavascript("try{localStorage.clear();sessionStorage.clear()}catch(e){}", null)
        }
        runCatching { clearCache(true) }
    }

    /** Clears everything this WebView can hold locally: storage, cache, form data and navigation. */
    fun clearAllBrowserData() {
        runCatching {
            evaluateJavascript("try{localStorage.clear();sessionStorage.clear()}catch(e){}", null)
        }
        runCatching { clearFormData() }
        runCatching { clearHistory() }
        runCatching { clearSslPreferences() }
        runCatching { clearCache(true) }
        runCatching { loadUrl("about:blank") }
    }

    /**
     * Direct media links are handed to the native player UI instead of being rendered by the
     * WebView, which otherwise shows a black page or starts the site's own player.
     */
    fun showDirectMediaPlaceholder() {
        stopLoading()
        stopSnapshots()
        pageActive = false
        lastPageUrl = null
        currentPageUrl = null
        resetPlaybackState()
        loading = false
        progress = 100
        notifyState()
        loadUrl("about:blank")
    }

    /** Final back target: clear the page/back stack and show the browser's own start page. */
    fun goHome() {
        stopLoading()
        stopSnapshots()
        resetPlaybackState(notify = true)
        pageActive = false
        lastPageUrl = null
        currentPageUrl = null
        loading = false
        progress = 100
        runCatching { clearHistory() }
        runCatching { loadUrl("about:blank") }
        listener?.onHome()
        notifyState()
    }

    fun loadPage(url: String) {
        val clean = BrowserUrls.cleanNavigationUrl(url) ?: return
        stopSnapshots()
        pageActive = true
        ensureNativeResumed()
        lastPageUrl = clean
        currentPageUrl = clean
        resetPlaybackState()
        updateThirdPartyCookiesForUrl(clean)
        // Errors can arrive before onPageStarted. Mark the tab as loading here so a genuine
        // navigation failure is reported, while late ad/pop-up failures after page load are not.
        loading = true
        progress = 0
        notifyState()
        loadUrl(clean)
    }

    fun exitFullscreen() = chromeClient.hideCustomView()

    /** Re-run cosmetic filtering and media discovery after the user starts playback. */
    fun rescanPage() {
        if (isAdBlockingActive) {
            evaluateJavascript(AdBlockEngine.playerAdNeutralizerScript(), null)
            evaluateJavascript(AdBlockEngine.hideAdsScript(), null)
            if (isYouTubeUrl(currentPageUrl ?: lastPageUrl)) {
                evaluateJavascript(AdBlockEngine.youtubeAdGuardScript(), null)
            }
        }
        evaluateJavascript(MediaSniffer.jsSnapshotScript) { value ->
            val snapshot = MediaSniffer.parseSnapshot(value)
            val page = snapshot.pageUrl ?: currentPageUrl ?: lastPageUrl
            if (snapshot.playbackActive != lastPlaybackActive ||
                (snapshot.playbackActive && snapshot.playbackAt != lastPlaybackAt)
            ) {
                lastPlaybackActive = snapshot.playbackActive
                lastPlaybackAt = if (snapshot.playbackActive) snapshot.playbackAt else 0L
                val startedAt = lastPlaybackAt
                mainHandler.post {
                    listener?.onPlaybackStateChanged(snapshot.playbackActive, startedAt)
                }
            }
            snapshot.media.forEach { candidate ->
                val raw = candidate.url
                if (isAdBlockingActive && AdBlockEngine.isAdResource(raw, page)) return@forEach
                val media = MediaSniffer.detect(
                    rawUrl = raw,
                    contentType = candidate.contentType,
                    pageUrl = page,
                    headers = headersFor(raw, page),
                    drmKey = candidate.drmKey,
                    drmScheme = candidate.drmScheme ?: snapshot.drmScheme,
                    licenseUrl = candidate.license?.takeIf { it.isNotBlank() } ?: snapshot.license,
                    thumbnailUrl = snapshot.thumbnailUrl,
                )?.copy(durationSeconds = candidate.durationSeconds) ?: return@forEach
                // The URL may have been discovered long before the user pressed play. Keep its
                // discovery time for ranking, but record when playback actually began so autoplay
                // is gated on the user's action rather than on URL detection.
                val playedCopy = if (snapshot.playbackAt > 0L &&
                    (snapshot.playbackActive || candidate.playing)
                ) {
                    media.copy(playbackAt = snapshot.playbackAt)
                } else media
                mainHandler.post { listener?.onMediaDetected(playedCopy) }
            }
            val hosted = buildList {
                MediaSniffer.detectHosted(page, page, snapshot.thumbnailUrl)?.let(::add)
                snapshot.links.forEach { link ->
                    MediaSniffer.detectHosted(link, page, snapshot.thumbnailUrl)?.let(::add)
                }
            }.distinctBy { it.url }.take(20)
            hosted.forEach { media -> mainHandler.post { listener?.onMediaDetected(media) } }
        }
    }

    fun injectScript(script: String) {
        evaluateJavascript(script, null)
    }

    fun pauseBrowser(onPaused: (() -> Unit)? = null) {
        exitFullscreen()
        pageActive = false
        stopSnapshots()
        mainHandler.removeCallbacks(suspendWebViewRunnable)
        pendingPauseCallback = onPaused
        pauseNotified.set(false)
        // Stop the site's <video>/JS player first. onPause alone lets some players keep audio,
        // which used to leave the browser and CloudStream's player playing at the same time.
        evaluateJavascript(MediaSniffer.pauseMediaScript) {
            mainHandler.post(suspendWebViewRunnable)
        }
        // Failsafe for pages where evaluateJavascript never calls back (e.g. a pending reload).
        mainHandler.postDelayed(suspendWebViewRunnable, 250L)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // A real reattach is the only time a still-active page needs its observers restarted.
        if (pageActive) post { scheduleSnapshots() }
    }

    /** Resumes a genuinely paused WebView once and forces a full repaint so no stale tiles remain. */
    private fun ensureNativeResumed() {
        if (!nativePaused) return
        runCatching { onResume() }
        nativePaused = false
        requestFullRepaint()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // A resize (sheet, keyboard, fullscreen) is the most common trigger for half-black tiles.
        if (largeScreen && (w != oldw || h != oldh)) requestFullRepaint()
    }

    fun resumeBrowser() {
        // Compose can call this on every recomposition. Repeating onResume()/invalidate() while a
        // live page is already running causes WebView repaint holes while the user scrolls.
        val wasActive = pageActive
        if (wasActive && snapshotsScheduled && !nativePaused) return
        mainHandler.removeCallbacks(suspendWebViewRunnable)
        pauseNotified.set(true)
        pendingPauseCallback = null
        pageActive = true
        ensureNativeResumed()
        if (currentPageUrl != null && isAttachedToWindow) scheduleSnapshots()
    }

    fun destroyBrowser() {
        exitFullscreen()
        stopLoading()
        mainHandler.removeCallbacksAndMessages(null)
        pauseNotified.set(true)
        pendingPauseCallback = null
        nativePaused = false
        listener = null
        destroy()
    }

    private fun setAcceptThirdPartyCookies(enabled: Boolean) {
        if (enabled == thirdPartyCookiesApplied) return
        runCatching {
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, enabled)
            thirdPartyCookiesApplied = enabled
        }
    }

    /**
     * Embed players (notably cno.to -> cinesrc/vidfast) need their own cookies inside the iframe.
     * Only enable third-party cookies for known player hosts; every other site keeps the user's
     * privacy setting.
     */
    private fun updateThirdPartyCookiesForUrl(url: String?) {
        val host = runCatching { Uri.parse(url.orEmpty()).host }.getOrNull()
            ?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
        val embedHost = host == "cno.to" || host.endsWith(".cno.to") ||
                host == "cinesrc.st" || host.endsWith(".cinesrc.st") ||
                host == "vidfast.vc" || host.endsWith(".vidfast.vc") ||
                host == "footlinks.pages.dev" ||
                // MovieLinkBD keeps only `movielinkbd` stable across TLD changes.
                host.contains("movielinkbd", ignoreCase = true) ||
                host == "watch.movielink.tv" || host == "fsl.movielink.tv"
        setAcceptThirdPartyCookies(thirdPartyCookiesEnabled || embedHost)
    }

    private fun resetPlaybackState(notify: Boolean = false) {
        val wasActive = lastPlaybackActive
        lastPlaybackActive = false
        lastPlaybackAt = 0L
        if (notify && wasActive) listener?.onPlaybackStateChanged(false, 0L)
    }

    private fun isYouTubeUrl(url: String?): Boolean {
        val host = runCatching { Uri.parse(url.orEmpty()).host }.getOrNull()
            ?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        return host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be"
    }

    /** Compares a WebView error URL with the page this tab is actually trying to display. */
    private fun isCurrentPage(errorUrl: String?): Boolean {
        val page = currentPageUrl ?: lastPageUrl ?: return false
        val candidate = errorUrl?.takeIf { it.isNotBlank() } ?: return false
        return candidate.trimEnd('/').equals(page.trimEnd('/'), ignoreCase = true)
    }

    /** Browser session headers for a URL that was pasted or reopened outside a page request. */
    fun headersForUrl(url: String): Map<String, String> =
        headersFor(url, currentPageUrl ?: lastPageUrl)

    private fun headersFor(url: String, pageUrl: String?): Map<String, String> = buildMap {
        put("User-Agent", cachedUserAgent)
        // Never copy a self-referer onto a direct link, and never send an unrelated page as the
        // Referer of a signed CDN request. Both make signed workers reject the replay.
        pageUrl?.takeIf { source ->
            source.isNotBlank() &&
                    !source.equals(url, ignoreCase = true) &&
                    (!MediaSniffer.isSignedCdnUrl(url) || MediaSniffer.isSignedCdnUrl(source))
        }?.let { source ->
            put("Referer", source)
            // These AIV/Akamai signed CDNs require the site's own Origin, not just Referer.
            if ((MediaSniffer.isAivCdnUrl(url) || MediaSniffer.isSignedCdnUrl(url)) &&
                MediaSniffer.isHttpUrl(source)
            ) {
                runCatching {
                    val uri = Uri.parse(source)
                    val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
                    "${uri.scheme}://$host"
                }.getOrNull()?.let { putIfAbsent("Origin", it) }
            }
        }
        // MovieLinkBD's HLS worker needs the site's Origin as well as Referer. Derive both from
        // the MovieLinkBD page when available, never from an unrelated browser tab.
        MediaSniffer.movieLinkBdOrigin(url, pageUrl)?.let { putIfAbsent("Origin", it) }
        runCatching { CookieManager.getInstance().getCookie(url) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { put("Cookie", it) }
    }

    private fun notifyState() {
        listener?.onStateChanged(canGoBack(), canGoForward(), loading, progress)
    }

    private fun scheduleSnapshots() {
        if (!pageActive || !isAttachedToWindow) return
        stopSnapshots()
        mainHandler.postDelayed(snapshotRunnable, 700)
        mainHandler.postDelayed(periodicSnapshotRunnable, 1_500)
        snapshotsScheduled = true
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun installServiceWorkerBlocking() {
        ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                return if (isAdBlockingActive && AdBlockEngine.shouldBlock(url, lastPageUrl)) {
                    emptyResponse
                } else null
            }
        })
    }

    private inner class BrowserClient : WebViewClient() {
        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            val page = url ?: return
            if (page == "about:blank") {
                // A real back navigation that reaches the initial blank page is browser home.
                // Direct-media placeholders load about:blank with pageActive = false and keep
                // their native card instead.
                if (pageActive) {
                    pageActive = false
                    lastPageUrl = null
                    currentPageUrl = null
                    resetPlaybackState(notify = true)
                    loading = false
                    progress = 100
                    listener?.onHome()
                    notifyState()
                }
                return
            }
            val previousPage = currentPageUrl
            lastPageUrl = page
            currentPageUrl = page
            resetPlaybackState()
            updateThirdPartyCookiesForUrl(page)
            loading = true
            progress = 0
            pageActive = true
            mainHandler.removeCallbacks(snapshotRunnable)
            mainHandler.removeCallbacks(periodicSnapshotRunnable)
            runCatching { evaluateJavascript(MediaSniffer.playbackObserverScript, null) }
            listener?.onPageStarted(page)
            if (isAdBlockingActive) {
                evaluateJavascript(AdBlockEngine.playerAdNeutralizerScript(), null)
                if (isYouTubeUrl(page)) evaluateJavascript(AdBlockEngine.youtubeAdGuardScript(), null)
                if (AdBlockEngine.isAdRedirect(page, previousPage)) {
                    listener?.onAdRedirect(page, true)
                }
            }
            notifyState()
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            val page = url ?: return
            if (page == "about:blank") {
                loading = false
                progress = 100
                notifyState()
                return
            }
            lastPageUrl = page
            currentPageUrl = page
            loading = false
            progress = 100
            listener?.onPageFinished(page, view?.title.orEmpty())
            // onPageStarted may run before a document exists; install the observer again now.
            runCatching { evaluateJavascript(MediaSniffer.playbackObserverScript, null) }
            if (isAdBlockingActive) {
                evaluateJavascript(AdBlockEngine.playerAdNeutralizerScript(), null)
                evaluateJavascript(AdBlockEngine.hideAdsScript(), null)
                if (isYouTubeUrl(page)) evaluateJavascript(AdBlockEngine.youtubeAdGuardScript(), null)
            }
            scheduleSnapshots()

            SponsorBlock.videoIdFromUrl(page)?.takeIf { BrowserSettings.sponsorBlockEnabled }
                ?.let { listener?.onYouTubeVideo(it) }
            notifyState()
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            val page = url ?: return
            if (page == "about:blank" && pageActive) {
                pageActive = false
                lastPageUrl = null
                currentPageUrl = null
                resetPlaybackState(notify = true)
                loading = false
                progress = 100
                listener?.onHome()
                notifyState()
                return
            }
            val previousPage = currentPageUrl
            val urlChanged = previousPage != page
            lastPageUrl = page
            currentPageUrl = page
            if (urlChanged) {
                resetPlaybackState()
                updateThirdPartyCookiesForUrl(page)
                runCatching { evaluateJavascript(MediaSniffer.playbackObserverScript, null) }
            }
            listener?.onUrlChanged(page)
            // Hash routing in single-page apps does not fire onPageFinished, so re-arm
            // media discovery for the newly selected page/stream.
            scheduleSnapshots()
            if (isAdBlockingActive && isYouTubeUrl(page)) {
                evaluateJavascript(AdBlockEngine.youtubeAdGuardScript(), null)
            }
            SponsorBlock.videoIdFromUrl(page)?.takeIf { BrowserSettings.sponsorBlockEnabled }
                ?.let { listener?.onYouTubeVideo(it) }
            notifyState()
        }

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
        ): WebResourceResponse? {
            val url = request?.url?.toString() ?: return super.shouldInterceptRequest(view, request)
            val isMainFrame = request.isForMainFrame
            if (isMainFrame) lastPageUrl = url
            val pageForRequest = if (isMainFrame) url else currentPageUrl ?: lastPageUrl

            var contentType = request.requestHeaders["Content-Type"]
                ?: request.requestHeaders["content-type"]
            val accept = request.requestHeaders["Accept"]?.lowercase(Locale.ROOT).orEmpty()
            if (contentType.isNullOrBlank()) {
                // HLS/DASH loaders often request extensionless manifests with a distinctive Accept.
                if (accept.contains("mpegurl")) contentType = "application/x-mpegURL"
                if (accept.contains("dash+xml")) contentType = "application/dash+xml"
                if (request.requestHeaders["Sec-Fetch-Dest"]
                        ?.equals("video", ignoreCase = true) == true
                ) contentType = "video/mp4"
            }
            val requestHeaders = request.requestHeaders
                .filterKeys { name ->
                    name.lowercase(Locale.ROOT) !in setOf(
                        "host", "content-length", "connection", "accept-encoding"
                    )
                }
                .toMutableMap()
                .apply {
                    // Preserve the iframe/CDN Referer from the real request. Snapshot-derived
                    // headers are only a fallback for URLs the WebView did not request itself.
                    headersFor(url, pageForRequest).forEach { (name, value) ->
                        putIfAbsent(name, value)
                    }
                }

            if (isAdBlockingActive && AdBlockEngine.isAdResource(url, pageForRequest)) {
                mainHandler.post { listener?.onAdBlocked(url) }
                return emptyResponse
            }

            if (MediaSniffer.isDrmLicenseRequest(url, request.method, contentType)) {
                val scheme = MediaSniffer.drmSchemeFromText(
                    listOf(url, contentType, requestHeaders["Content-Type"]).joinToString(" ")
                )
                mainHandler.post { listener?.onDrmLicense(url, requestHeaders, scheme) }
            }

            MediaSniffer.detect(url, contentType, pageForRequest, requestHeaders)?.let { media ->
                mainHandler.post { listener?.onMediaDetected(media) }
            }

            if (isAdBlockingActive && AdBlockEngine.shouldBlock(url, pageForRequest, isMainFrame)) {
                mainHandler.post { listener?.onAdBlocked(url) }
                return emptyResponse
            }

            return super.shouldInterceptRequest(view, request)
        }

        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?,
        ): Boolean {
            val uri = request?.url ?: return false
            val url = uri.toString()
            val scheme = uri.scheme?.lowercase(Locale.ROOT)

            if (scheme == "http" || scheme == "https") {
                if (LinkBlocker.isBlocked(url)) {
                    listener?.onError(view?.context?.getString(R.string.browser_link_blocked).orEmpty())
                    return true
                }
                if (isAdBlockingActive && request.isForMainFrame &&
                    AdBlockEngine.isAdRedirect(url, currentPageUrl ?: lastPageUrl)
                ) {
                    listener?.onAdRedirect(url, false)
                    return true
                }
                return false
            }

            val appSchemes = setOf(
                APP_STRING, APP_STRING_REPO, APP_STRING_PLAYER,
                APP_STRING_SEARCH, APP_STRING_RESUME_WATCHING,
            )
            if (scheme in appSchemes || url.startsWith(APP_STRING_SHARE)) {
                listener?.onAppScheme(url)
                return true
            }

            if (scheme == "mailto" || scheme == "tel") {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                return true
            }

            // Unknown schemes are never handed to other apps from page content.
            listener?.onError(view?.context?.getString(R.string.browser_scheme_blocked).orEmpty())
            return true
        }

        override fun onReceivedSslError(
            view: WebView?,
            handler: SslErrorHandler?,
            error: android.net.http.SslError?,
        ) {
            handler?.cancel()
            listener?.onError(view?.context?.getString(R.string.browser_ssl_error).orEmpty())
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
        ) {
            // Ad/pop-up scripts often start a main-frame navigation that dies with
            // ERR_CONNECTION_REFUSED while the real page is already loaded and being scanned.
            // Reporting those as page errors looks like the browser failed to detect the video.
            if (request?.isForMainFrame != true || !pageActive || !loading ||
                !isCurrentPage(request.url?.toString())
            ) return
            loading = false
            progress = 100
            notifyState()
            listener?.onError(error?.description?.toString().orEmpty())
        }

        @RequiresApi(Build.VERSION_CODES.O)
        override fun onRenderProcessGone(
            view: WebView?,
            detail: android.webkit.RenderProcessGoneDetail?,
        ): Boolean {
            listener?.onError(view?.context?.getString(R.string.browser_renderer_crash).orEmpty())
            return true
        }
    }

    private inner class BrowserChromeClient : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            progress = newProgress
            loading = newProgress < 100
            notifyState()
        }

        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (view == null || callback == null) return
            if (isFullscreen) {
                callback.onCustomViewHidden()
                return
            }

            // The WebView is created with an application context, so its own context cannot
            // resolve the Activity. rootView is attached to the Activity window and gives us the
            // real decor view; overlaying that makes the video cover the browser toolbar too.
            // A WebView built with an application context cannot resolve the Activity itself;
            // try both its own context and the attached root before falling back to the parent.
            val activity = BrowserFullscreenChrome.resolveActivity()
                ?: context.getActivity()
                ?: rootView.context.getActivity()
            val host = activity?.window?.decorView as? ViewGroup
                ?: parent as? ViewGroup
                ?: rootView as? ViewGroup
            if (host == null) {
                callback.onCustomViewHidden()
                return
            }

            fullscreen = true
            customView = view
            customViewCallback = callback
            fullscreenHost = host
            fullscreenActivity = activity
            activity?.hideSystemUI()
            BrowserFullscreenChrome.enter(activity)
            host.addView(view, fullscreenLayoutParams(host))
            view.bringToFront()
            listener?.onFullscreenChanged(true)
        }

        override fun onHideCustomView() = hideCustomView()

        fun hideCustomView() {
            val view = customView ?: return
            customView = null
            customViewCallback?.onCustomViewHidden()
            customViewCallback = null
            (view.parent as? ViewGroup ?: fullscreenHost)?.removeView(view)
            fullscreenHost = null
            fullscreen = false
            val activity = fullscreenActivity ?: rootView.context.getActivity()
            fullscreenActivity = null
            BrowserFullscreenChrome.exit(activity)
            activity?.showSystemUI()
            listener?.onFullscreenChanged(false)
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?,
        ): Boolean = false
    }

    companion object {
        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/149.0.0.0 Mobile Safari/537.36"

        /** Account-session cookies that a site-state cleanup must keep. */
        private val LOGIN_COOKIE_NAMES = setOf("userup", "sessionuserup")
    }
}
