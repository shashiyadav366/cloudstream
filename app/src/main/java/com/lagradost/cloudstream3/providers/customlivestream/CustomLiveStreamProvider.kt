package com.lagradost.cloudstream3.providers.customlivestream

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.CardBadgeSearchResponse
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.services.CustomLiveStreamRenewalWorker
import com.lagradost.cloudstream3.ui.browser.BrowserSessionBackup
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap

/**
 * A fully in-app custom live-stream provider.
 *
 * The channel list and every playable URL are resolved from the phone itself
 * using cookies imported in the browser cookie importer. There is no hosted
 * playlist, updater, server or proxy involved.
 *
 * Link identity (source / name / type) is intentionally stable across calls so
 * StreamLinkRenewal can match a freshly resolved link and swap it in place.
 */
class CustomLiveStreamProvider : MainAPI() {
    companion object {
        private const val TAG = "CustomLiveStream"
        private const val TOKEN_TTL_MS = 60_000L
        private const val CHANNEL_TTL_MS = 20_000L
        private const val COOKIE_REFRESH_MS = 24 * 60 * 60 * 1000L
        private const val SESSION_REFRESH_MARGIN_MS = 10 * 60_000L

        // Short-lived in-memory caches. They remove repeat work between opening the home rows and
        // tapping a card, but are never allowed to serve a renewal: the player sets a
        // fresh-resolution signal before every re-resolve and consumeFreshResolution() bypasses
        // these values. Companion state keeps cache invalidation independent of provider instance.
        private var cachedToken = ""
        private var cachedTokenAt = 0L
        private var cachedChannels: List<CustomLiveStreamApi.LiveEvent> = emptyList()
        private var cachedChannelsAt = 0L
        private var lastAutoImportAt = 0L

        /**
         * When the user last tapped play on a specific item.
         *
         * A signed live URL is bound to a single playback session, so reusing the link a
         * previous play already consumed makes every tap after the first one fail. Each play
         * tap therefore records its item here and that item is always resolved fresh for this
         * window, no matter how many other items were played before it in the same process.
         */
        private val manualPlayAt = ConcurrentHashMap<String, Long>()
        private const val MANUAL_PLAY_FRESH_MS = 5 * 60_000L

        /**
         * Marks a real user play action. The next link load for this item takes the verified
         * fresh path without touching setup state, saved cookies, or the renewal/import flags.
         */
        fun markManualPlay(data: String? = null) {
            if (data.isNullOrBlank()) return
            if (CustomExtraLiveApi.isExtra(data)) return
            val key = CustomLiveStreamApi.extractSlugPath(data) ?: return
            val now = System.currentTimeMillis()
            // Bounded: entries older than the window are meaningless, so they are dropped
            // before adding a new one instead of keeping a per-process history.
            manualPlayAt.entries.removeAll { now - it.value > MANUAL_PLAY_FRESH_MS }
            manualPlayAt[key] = now
        }

        /** True while this item is being played by the user, i.e. it must not reuse a link. */
        private fun isManualPlay(data: String): Boolean {
            val key = CustomLiveStreamApi.extractSlugPath(data) ?: return false
            val at = manualPlayAt[key] ?: return false
            return System.currentTimeMillis() - at <= MANUAL_PLAY_FRESH_MS
        }

        /** Reads a fresh login automatically when the inbuilt browser finishes a provider page. */
        fun onBrowserLogin(url: String): Boolean {
            val context = CloudStreamApp.context ?: return false
            if (!CustomLiveStreamVisibility.isEnabled(context)) return false
            if (!CustomLiveStreamSession.isProviderUrl(url)) return false
            return captureAndSchedule(context)
        }

        /** Reads a cookie URL imported from either setup field and arms its renewal immediately. */
        fun onCookieUrlImported(context: Context): Boolean {
            val appContext = context.applicationContext
            if (!CustomLiveStreamVisibility.isEnabled(appContext)) return false
            return captureAndSchedule(appContext)
        }

        /**
         * Saves a UI-supplied session once, refreshes caches only when its expiry moved, and always
         * re-arms the alarm so a newly entered URL cannot rely on an older scheduled time.
         */
        private fun captureAndSchedule(context: Context): Boolean {
            val before = CustomLiveStreamSession.sessionExpiresAt
            if (!CustomLiveStreamSession.captureBrowserCookies()) return false
            CustomLiveStreamSession.restoreCookies()
            if (CustomLiveStreamSession.sessionExpiresAt != before) invalidateCaches()
            CustomLiveStreamRenewalWorker.enqueue(context)
            return true
        }

        /** Keeps the expiry alarm aligned with the latest session read from the inbuilt browser. */
        private fun captureSessionAndReschedule() {
            val before = CustomLiveStreamSession.sessionExpiresAt
            CustomLiveStreamSession.captureCookies()
            if (CustomLiveStreamSession.sessionExpiresAt != before) {
                CloudStreamApp.context?.let { CustomLiveStreamRenewalWorker.enqueue(it) }
            }
        }

        /** Drops short-lived in-memory state when the user replaces the cookie URL. */
        fun invalidateCaches() {
            LiveLinkCache.clear()
            cachedToken = ""
            cachedTokenAt = 0L
            cachedChannels = emptyList()
            cachedChannelsAt = 0L
            manualPlayAt.clear()
            CustomLiveStreamApi.invalidateGuestSession()
            CustomLiveStreamApi.clearUpcoming()
            CustomLiveStreamApi.requestFreshResolution()
        }

        /** Saves the current browser session for the next session read. */
        fun captureBrowserSession(): Boolean {
            val activity = CommonActivity.activity ?: return false
            if (!CustomLiveStreamVisibility.isEnabled(activity)) return false
            val saved = CustomLiveStreamSession.captureBrowserCookies()
            if (saved) {
                CustomLiveStreamSession.restoreCookies()
                invalidateCaches()
            }
            return saved
        }
    }

    override var name = CustomLiveStreamApi.SOURCE
    override var mainUrl = "https://www.hotstar.com"
    override val dataSources: List<Pair<String, String>> = listOf(
        CustomExtraLiveApi.DATA_LABEL to CustomExtraLiveApi.DATA_URL,
    )
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val mainPage = listOf(MainPageData("Live TV", "live", true))

    /**
     * Search performs an extra playability probe on top of the explore request. A slow CDN
     * must never hold the whole app search for the default two minutes.
     */
    override val searchTimeoutMs: Long? = 30_000L

    /** Plugin-only cookie URL dialog; the browser has its own independent field. */
    override var providerSetupAction: (() -> Unit)? = {
        CommonActivity.activity?.let { CustomLiveStreamSettings.showCookieUrlDialog(it) }
    }

    private val SHOW_WORDS = listOf(
        "bigg boss", "biggboss", "reality", "serial", "episode", "live show",
    )

    /** Splits live events into rows using their public URL instead of title guesses. */
    private fun CustomLiveStreamApi.LiveEvent.row(): String {
        val url = this.url.lowercase()
        val title = "$line1 $line2".lowercase()
        val channelPath = "/tv/" in url
        val vijay = "vijay" in url || "vijay" in title
        // Live cricket is determined only by the Hotstar URL path. A title word such as
        // "Series" must not pull rugby or other sports into the cricket row.
        val cricket = !channelPath && "/cricket/" in url
        val sports = "/sports/" in url
        return when {
            vijay -> "vijay"
            cricket -> "cricket"
            sports -> "sports"
            "/shows/" in url || SHOW_WORDS.any { it in title } -> "shows"
            else -> "tv"
        }
    }

    /**
     * The inbuilt browser session is the primary cookie source: whatever the user logged in
     * with is extracted on every session read. The saved cookie URL is only a fallback when
     * the browser has no usable session. The guest token is persisted privately and renewed
     * automatically, so a guest never has to visit the site manually.
     */
    private suspend fun sessionToken(
        retry: Boolean = false,
        force: Boolean = false,
        bypassCache: Boolean = false,
    ): String {
        // Re-install the private copy, then extract the freshest session from the inbuilt
        // browser. If the browser is logged in, it wins over the saved URL.
        CustomLiveStreamSession.restoreCookies()
        captureSessionAndReschedule()
        val now = System.currentTimeMillis()
        var sessionExpiry = CustomLiveStreamSession.sessionExpiresAt
        var stale = if (sessionExpiry > 0L) {
            now >= sessionExpiry - SESSION_REFRESH_MARGIN_MS
        } else {
            now - CustomLiveStreamSession.lastRefreshAt > COOKIE_REFRESH_MS
        }
        if (!retry && !force && !bypassCache &&
            cachedToken.isNotBlank() && !CustomLiveStreamApi.isExpiredToken(cachedToken) &&
            now - cachedTokenAt < TOKEN_TTL_MS
        ) {
            return cachedToken
        }

        var token = CustomLiveStreamApi.userToken()
        // Any URL the user entered, here or in the browser, can supply fresh cookies.
        val urls = CustomLiveStreamSession.renewalUrls()
        Log.i(
            TAG,
            "session token: present=${token.isNotBlank()} len=${token.length} " +
                "savedImportUrls=${urls.size} hasSavedCookies=" +
                "${CustomLiveStreamSession.hasSavedCookies()} retry=$retry force=$force " +
                "bypass=$bypassCache stale=$stale",
        )
        // The site may have already refreshed the browser session. Extract once more before
        // considering the saved URL. A valid browser session always wins and is never replaced.
        if (stale && token.isNotBlank()) {
            captureSessionAndReschedule()
            token = CustomLiveStreamApi.userToken()
            sessionExpiry = CustomLiveStreamSession.sessionExpiresAt
            stale = sessionExpiry <= 0L || now >= sessionExpiry - SESSION_REFRESH_MARGIN_MS
        }
        val expired = sessionExpiry > 0L && now >= sessionExpiry
        val needsImport = token.isBlank() ||
            CustomLiveStreamApi.isExpiredToken(token) ||
            retry || force || expired
        if (needsImport) {
            val context = CloudStreamApp.context
            val allowed = retry || force || expired || now - lastAutoImportAt > 60_000L
            if (urls.isNotEmpty() && context != null && allowed) {
                lastAutoImportAt = now
                var imported = 0
                for (candidate in urls) {
                    // A restored older backup may still hold expired cookies in WebView. Clear
                    // them before each additive import so a fresh file is not shadowed.
                    CustomLiveStreamSession.clearStaleSessionCookies()
                    imported += runCatching {
                        BrowserSessionBackup.importCustomLiveCookieUrl(context, candidate)
                    }.getOrElse { error ->
                        Log.i(TAG, "auto import failed: ${error.javaClass.simpleName}")
                        0
                    }
                    token = CustomLiveStreamApi.userToken()
                    if (token.isNotBlank() && !CustomLiveStreamApi.isExpiredToken(token)) break
                }
                val fresh = token.isNotBlank() &&
                    !CustomLiveStreamApi.isExpiredToken(token) &&
                    !CustomLiveStreamApi.isGuestToken(token)
                if (fresh) {
                    CustomLiveStreamSession.lastRefreshAt = System.currentTimeMillis()
                    // The cookie file can contain a guest token beside the account token. Save
                    // only the account session and re-install it cleanly into WebView.
                    captureSessionAndReschedule()
                    CustomLiveStreamSession.restoreCookies()
                }
                Log.i(
                    TAG,
                    "auto import: urls=${urls.size} cookies=$imported tokenFresh=$fresh",
                )
            } else if (token.isBlank()) {
                Log.i(TAG, "auto import skipped: urls=${urls.size} allowed=$allowed")
            }
        }
        if (token.isNotBlank()) captureSessionAndReschedule()
        if (token.isBlank()) {
            token = CustomLiveStreamApi.guestToken(force = retry || force)
            Log.i(TAG, "guest session tokenPresent=${token.isNotBlank()}")
        }
        cachedToken = token
        cachedTokenAt = System.currentTimeMillis()
        return token
    }

    /** Warm the short-lived signed-link cache so opening a search card is ready to play. */
    private suspend fun preloadMediaLink(data: String) {
        val count = runCatching {
            CustomLiveStreamApi.resolveStreams(
                data,
                sessionToken(),
                forceRefresh = true,
            ).size
        }.getOrDefault(0)
        Log.i(TAG, "media preload links=$count data=${data.take(120)}")
    }

    /** Catalog browsing works with a guest session; an entitled account is used when present. */
    private suspend fun mediaToken(): String {
        val account = CustomLiveStreamApi.userToken()
        if (account.isNotBlank() &&
            !CustomLiveStreamApi.isExpiredToken(account) &&
            !CustomLiveStreamApi.isGuestToken(account)
        ) return account
        return CustomLiveStreamApi.guestToken()
    }

    /**
     * Guest mode for the catalog. An account session is tried first, but if it returns nothing
     * (expired, restricted, or not entitled) the same rows are fetched again with a guest token.
     * The cookie-free public feed is merged separately, so at least those cards still appear if
     * the guest endpoint is unavailable too. No login is required to browse.
     */
    private suspend fun mediaCatalogWithGuestFallback(): List<CustomLiveStreamApi.MediaItem> {
        val token = mediaToken()
        val first = runCatching { CustomLiveStreamApi.fetchMediaCatalog(token) }
            .onFailure { Log.i(TAG, "media catalog failed: ${it.javaClass.simpleName}") }
            .getOrDefault(emptyList())
        if (first.isNotEmpty() || CustomLiveStreamApi.isGuestToken(token)) return first
        val guest = CustomLiveStreamApi.guestToken()
        if (guest.isBlank()) return first
        return runCatching { CustomLiveStreamApi.fetchMediaCatalog(guest, force = true) }
            .onFailure { Log.i(TAG, "guest media catalog failed: ${it.javaClass.simpleName}") }
            .getOrDefault(first)
    }

    /** Search must also work as a guest; premium cards are shown but not pre-verified. */
    private suspend fun exploreSearchWithGuestFallback(
        query: String,
        verifyLinks: Boolean,
    ): List<CustomLiveStreamApi.MediaItem> {
        val token = mediaToken()
        val first = runCatching {
            CustomLiveStreamApi.fetchExploreSearch(query, token, verifyLinks)
        }.onFailure {
            Log.i(TAG, "explore search failed: ${it.javaClass.simpleName}")
        }.getOrDefault(emptyList())
        if (first.isNotEmpty() || CustomLiveStreamApi.isGuestToken(token)) return first
        val guest = CustomLiveStreamApi.guestToken()
        if (guest.isBlank()) return first
        return runCatching {
            // Guest probes always hit the premium login wall, so never verify guest cards.
            CustomLiveStreamApi.fetchExploreSearch(query, guest, verifyLinks = false)
        }.onFailure {
            Log.i(TAG, "guest explore search failed: ${it.javaClass.simpleName}")
        }.getOrDefault(first)
    }

    private suspend fun channels(): List<CustomLiveStreamApi.LiveEvent> = coroutineScope {
        val now = System.currentTimeMillis()
        if (cachedChannels.isNotEmpty() && now - cachedChannelsAt < CHANNEL_TTL_MS) {
            return@coroutineScope cachedChannels
        }
        val extraCall = async {
            runCatching { CustomExtraLiveApi.fetchLiveEvents() }
                .onFailure { Log.i(TAG, "additional discovery failed: ${it.javaClass.simpleName}") }
                .getOrDefault(emptyList())
        }
        val token = sessionToken()
        var events = CustomLiveStreamApi.fetchLiveEvents(token)
        // A guest/blank token has no better session to fall back to: retrying with a
        // freshly minted guest token just repeats the same discovery chain several
        // times over and makes the rows look frozen. Only an account session earns
        // the fresh-import retry and the guest fallback below.
        val accountToken = token.isNotBlank() && !CustomLiveStreamApi.isGuestToken(token)
        if (events.isEmpty() && accountToken) {
            Log.i(TAG, "discovery returned 0; retrying with a fresh cookie import")
            events = CustomLiveStreamApi.fetchLiveEvents(sessionToken(retry = true))
        }
        if (events.isEmpty() && accountToken) {
            // Account cookies missing/expired: the guest session can still list channels.
            val guest = CustomLiveStreamApi.guestToken()
            if (guest.isNotBlank()) events = CustomLiveStreamApi.fetchLiveEvents(guest)
        }
        // The cookie-free public feed is always merged in; its links are long-lived.
        val extra = extraCall.await()
        if (extra.isNotEmpty()) events = events + extra
        CustomLiveStreamApi.rememberEvents(events)
        cachedChannels = events
        cachedChannelsAt = System.currentTimeMillis()
        Log.i(TAG, "channels ready: ${events.size} extra=${extra.size}")
        events
    }

    private data class LiveRows(
        val first: List<CustomLiveStreamApi.LiveEvent>,
        val public: List<CustomLiveStreamApi.LiveEvent>,
    )

    /**
     * Fetches the live-event lists without the media catalog. The Home header only
     * needs the live cricket cards, so skipping the catalog keeps its refresh light.
     */
    private suspend fun loadLiveRows(): LiveRows = coroutineScope {
        // Guest cricket is fetched here, not only through the account channel path. This
        // keeps the live match cards visible even when an account token returns no cricket
        // cards or the channel list is cached.
        val cricketCall = async {
            runCatching {
                val guest = CustomLiveStreamApi.guestToken()
                if (guest.isBlank()) {
                    emptyList()
                } else {
                    CustomLiveStreamApi.fetchCricketLive(guest)
                }
            }.onFailure {
                Log.i(TAG, "guest cricket discovery failed: ${it.javaClass.simpleName}")
            }.getOrDefault(emptyList())
        }
        val all = runCatching { channels() }
            .onFailure { Log.i(TAG, "channel discovery failed: ${it.javaClass.simpleName}") }
            .getOrDefault(emptyList())
        val cricket = cricketCall.await()
        val combined = (all + cricket).distinctBy { it.url.substringBefore("?").trim() }
        Log.i(TAG, "live cricket cards=${combined.count { it.row() == "cricket" }}")
        // First-source cards keep their category rows; public feed cards stay in their own row.
        val first = combined.filterNot { CustomExtraLiveApi.isExtra(it.url) }
        val public = combined.filter { CustomExtraLiveApi.isExtra(it.url) }
        LiveRows(first, public)
    }

    /**
     * Hotstar's own live cricket cards for the Home hero slider. Only the provider's
     * live cricket row is included; the separate public feed is intentionally excluded.
     * The row already contains only currently live events, so no schedule filtering is
     * needed here.
     */
    suspend fun getLiveCricketCards(): List<SearchResponse> {
        val (first, _) = loadLiveRows()
        return first.filter { it.row() == "cricket" }
            .distinctBy { it.url.substringBefore("?").trim() }
            .map { it.toSearchResponse() }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse? {
        if (request.data != "live") return null
        // Guest-first: browsing never waits for or asks for a login. The cookie URL dialog stays
        // available from provider setup for users who want an account session.
        return coroutineScope {
            val mediaCall = async { mediaCatalogWithGuestFallback() }
            val (first, public) = loadLiveRows()
            // Live rows must never wait on the (cold) media catalog: a slow Hotstar
            // catalog round-trip otherwise delays or fails the whole home page and
            // the screen keeps showing the previous session's cards. The catalog is
            // cached for hours once fetched, so it fills in on the next load.
            val media = try {
                withTimeout(8_000L) { mediaCall.await() }
            } catch (_: TimeoutCancellationException) {
                mediaCall.cancel()
                Log.i(TAG, "media catalog timed out; serving live rows without it")
                emptyList()
            }
            val rows = buildList {
                fun addRow(
                    name: String,
                    events: List<CustomLiveStreamApi.LiveEvent>,
                    badge: String = "",
                ) {
                    if (events.isNotEmpty()) {
                        val cards = events.map { event ->
                            if (badge.isBlank()) {
                                event.toSearchResponse()
                            } else {
                                event.toBadgeSearchResponse(badge)
                            }
                        }
                        // This provider only exposes landscape cards; keep every row horizontal.
                        add(HomePageList(name, cards, true))
                    }
                }
                addRow("Live Cricket", first.filter { it.row() == "cricket" })
                // Public feed cards use the team matchup badge design. Their URLs still identify
                // them so live cards can start playback.
                addRow("Public Live Events", public, badge = "LIVE")
                addRow("Live Shows", first.filter { it.row() == "shows" })
                addRow("Live TV", first.filter { it.row() == "tv" })
                addRow("Live Sports", first.filter { it.row() == "sports" })
                addRow("Live Vijay", first.filter { it.row() == "vijay" })
                fun addMediaRow(name: String, items: List<CustomLiveStreamApi.MediaItem>, landscape: Boolean) {
                    items.takeIf { it.isNotEmpty() }?.let {
                        add(HomePageList(name, it.map { item -> item.toSearchResponse() }, landscape))
                    }
                }

                val catalog = media.filterNot { it.source == CustomLiveStreamApi.NEW_SOURCE }
                media.filter { it.source == CustomLiveStreamApi.NEW_SOURCE }
                    .takeIf { it.isNotEmpty() }
                    ?.let { addMediaRow("Brand New", it, landscape = false) }

                val movies = catalog.filter { it.kind == CustomLiveStreamApi.MediaKind.MOVIE }
                addMediaRow("New Hindi Movies", movies.filterNot { it.landscape }, landscape = false)
                addMediaRow("Hindi Movies", movies.filter { it.landscape }, landscape = true)

                val series = catalog.filter { it.kind == CustomLiveStreamApi.MediaKind.SERIES }
                addMediaRow("New Hindi Shows", series.filterNot { it.landscape }, landscape = false)
                addMediaRow("Hindi Shows", series.filter { it.landscape }, landscape = true)
            }
            Log.i(TAG, "main page rows=${rows.size} cards=${rows.sumOf { it.list.size }}")
            newHomePageResponse(rows, false)
        }
    }

    /** Typed search always mirrors Hotstar's explore page, without live-event fallback. */
    override suspend fun search(query: String): List<SearchResponse>? {
        val trimmed = query.trim()
        // An empty query lists the catalog; both paths retry as a guest when the account
        // session returns nothing, so search keeps working without a login.
        val media = if (trimmed.isBlank()) {
            mediaCatalogWithGuestFallback()
        } else {
            exploreSearchWithGuestFallback(trimmed, verifyLinks = true)
        }
        Log.i(TAG, "explore search query=$trimmed cards=${media.size}")
        return media.map { it.toSearchResponse() }
    }

    /** As-you-type results come only from the same Hotstar explore search endpoint. */
    override suspend fun quickSearch(query: String): List<SearchResponse>? {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        return exploreSearchWithGuestFallback(trimmed, verifyLinks = false)
            .map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val media = CustomLiveStreamApi.mediaFor(url)
        if (media != null) {
            val playUrl = CustomLiveStreamApi.watchUrl(url)
            var description = media.subtitle
            if (description.isBlank() && media.kind != CustomLiveStreamApi.MediaKind.VIDEO) {
                description = CustomLiveStreamApi.fetchMediaDescription(url, mediaToken())
            }
            if (media.kind == CustomLiveStreamApi.MediaKind.MOVIE) {
                preloadMediaLink(playUrl)
                return newMovieLoadResponse(media.title, url, TvType.Movie, playUrl) {
                    posterUrl = media.poster
                    posterHeaders = CustomLiveStreamApi.imageHeaders()
                    plot = description
                    sourcePlugin = this@CustomLiveStreamProvider.sourcePlugin
                    comingSoon = false
                }
            }
            if (media.kind == CustomLiveStreamApi.MediaKind.VIDEO) {
                preloadMediaLink(playUrl)
                return newLiveStreamLoadResponse(media.title, url, playUrl) {
                    posterUrl = media.poster
                    posterHeaders = CustomLiveStreamApi.imageHeaders()
                    plot = description
                    comingSoon = false
                }
            }
            val episodeData = runCatching {
                CustomLiveStreamApi.fetchSeriesEpisodes(url, mediaToken())
            }.getOrDefault(emptyList())
            val episodes = episodeData.map { episode ->
                newEpisode(
                    episode.url,
                    initializer = {
                        name = episode.title
                        this.episode = episode.number
                        posterUrl = episode.poster
                    },
                    fix = false,
                )
            }.ifEmpty {
                // Some cards expose only a show-level watch link. Keep them playable instead
                // of letting an empty episode list mark the result as "Coming soon".
                listOf(
                    newEpisode(
                        playUrl,
                        initializer = {
                            name = "Watch"
                            posterUrl = media.poster
                        },
                        fix = false,
                    ),
                )
            }
            episodes.firstOrNull()?.let { preloadMediaLink(it.data) }
            return newTvSeriesLoadResponse(media.title, url, TvType.TvSeries, episodes) {
                posterUrl = media.poster
                posterHeaders = CustomLiveStreamApi.imageHeaders()
                plot = description
                sourcePlugin = this@CustomLiveStreamProvider.sourcePlugin
                comingSoon = false
            }
        }
        if (CustomLiveStreamApi.isUpcoming(url)) {
            // A public card can stay on Home after its event goes live. Refresh the public
            // feed once so the old upcoming card opens the real stream instead of a
            // "coming soon" page when streams are available.
            val id = url.substringAfterLast('/').trim()
            val live = if (id.isNotBlank()) {
                CustomExtraLiveApi.fetchLiveEvents(forceRefresh = true)
                CustomExtraLiveApi.liveDetailsForId(id)
            } else {
                null
            }
            if (live != null) {
                val dataUrl = "${CustomExtraLiveApi.PREFIX}${live.id}"
                return newLiveStreamLoadResponse(live.title, url, dataUrl) {
                    posterUrl = live.poster
                    posterHeaders = CustomLiveStreamApi.imageHeaders()
                    plot = live.subtitle
                }
            }
            val event = CustomLiveStreamApi.upcomingFor(url)
            val title = event?.line2?.ifBlank { event.line1 } ?: "Upcoming Cricket"
            // Blank data marks the detail page as coming soon, so no play link is exposed.
            return newLiveStreamLoadResponse(title, url, "") {
                posterUrl = event?.logo
                posterHeaders = CustomLiveStreamApi.imageHeaders()
                plot = event?.line1?.takeIf { it.isNotBlank() && it != "UPCOMING CRICKET" }
            }
        }
        if (CustomExtraLiveApi.isExtra(url)) {
            val event = CustomExtraLiveApi.detailsFor(url)
            val title = event?.title ?: "Live Event"
            val dataUrl = if (event != null) "${CustomExtraLiveApi.PREFIX}${event.id}" else url
            return newLiveStreamLoadResponse(title, url, dataUrl) {
                posterUrl = event?.poster
                posterHeaders = CustomLiveStreamApi.imageHeaders()
                plot = event?.subtitle
            }
        }
        // The home can be restored from cache before the live feed has been fetched, so
        // refresh the event once when the in-memory lookup misses.
        val event = CustomLiveStreamApi.eventFor(url)
            ?: channels().firstOrNull { it.url == url }
        val title = event?.line2?.ifBlank { event.line1 }
            ?: CustomLiveStreamApi.extractSlugPath(url)
                ?.substringAfterLast("/")
                ?.replace('-', ' ')
                ?.uppercase()
            ?: "Live Stream"
        return newLiveStreamLoadResponse(title, url, url) {
            posterUrl = event?.logo
            posterHeaders = CustomLiveStreamApi.imageHeaders()
            // Same plot field other plugins use for the result page description.
            plot = listOfNotNull(
                event?.line1?.takeIf { it.isNotBlank() && !it.equals(title, ignoreCase = true) },
                event?.startTime?.takeIf { it.isNotBlank() },
            ).joinToString(" • ").ifBlank {
                when {
                    "/cricket/" in url -> "Live Cricket"
                    "/sports/" in url -> "Live Sports"
                    "/tv/" in url -> "Live TV"
                    "/shows/" in url -> "Live Shows"
                    else -> null
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (data.isBlank() || CustomLiveStreamApi.isUpcoming(data)) {
            Log.i(TAG, "upcoming card is display-only")
            return false
        }
        if (CustomExtraLiveApi.isExtra(data)) {
            return CustomExtraLiveApi.loadLinks(data, callback)
        }
        val renewed = CustomLiveStreamApi.consumeFreshResolution()
        val manual = isManualPlay(data)
        val currentToken = sessionToken()
        val cold = !CustomLiveStreamApi.hasCached(data, currentToken)
        // A play tap and a renewal take the same verified fresh path. Serving the link a
        // previous play already used is what made every tap after the first one fail.
        val fresh = renewed || manual || cold
        val token = if (fresh) {
            sessionToken(bypassCache = true, force = renewed)
        } else {
            currentToken
        }
        var links = CustomLiveStreamApi.resolveStreams(
            data,
            token,
            forceRefresh = fresh,
        )
        Log.i(
            TAG,
            "loadLinks links=${links.size} fresh=$fresh renewed=$renewed cold=$cold " +
                "manual=$manual data=${data.take(120)}",
        )
        if (links.isEmpty()) {
            // The saved token can be present but expired server-side. Re-import the saved
            // cookie URL once before showing "no link found".
            Log.i(TAG, "loadLinks empty; retrying with a fresh cookie import")
            links = CustomLiveStreamApi.resolveStreams(
                data,
                sessionToken(retry = true, force = true),
                forceRefresh = true,
            )
            Log.i(TAG, "loadLinks retry links=${links.size}")
        }
        if (links.isEmpty()) {
            // Last resort: guest preview access (eligible matches only). Premium streams
            // still need valid account cookies; the watch log says "login-wall" for those.
            val guest = CustomLiveStreamApi.guestToken()
            if (guest.isNotBlank()) {
                links = CustomLiveStreamApi.resolveStreams(data, guest)
                Log.i(TAG, "loadLinks guest fallback links=${links.size}")
            }
        }
        links.forEach(callback)
        return links.isNotEmpty()
    }

    private fun CustomLiveStreamApi.LiveEvent.toBadgeSearchResponse(
        badge: String,
    ): CardBadgeSearchResponse {
        val title = line2.ifBlank { line1 }
        return CardBadgeSearchResponse(
            name = title,
            url = url,
            apiName = this@CustomLiveStreamProvider.name,
            type = TvType.Live,
            posterUrl = logo,
            posterHeaders = CustomLiveStreamApi.imageHeaders(),
            badge = badge,
            teamLeftLogo = teamLeftLogo,
            teamRightLogo = teamRightLogo,
            teamLeftName = this.teamLeftName,
            teamRightName = this.teamRightName,
            tournamentName = line1,
        ).apply {
            sourcePlugin = this@CustomLiveStreamProvider.sourcePlugin
        }
    }

    private fun CustomLiveStreamApi.LiveEvent.toSearchResponse(): SearchResponse {
        val title = line2.ifBlank { line1 }
        return newLiveSearchResponse(title, url, TvType.Live, fix = false) {
            posterUrl = logo
            posterHeaders = CustomLiveStreamApi.imageHeaders()
            sourcePlugin = this@CustomLiveStreamProvider.sourcePlugin
        }
    }

    private fun CustomLiveStreamApi.MediaItem.toSearchResponse(): SearchResponse {
        return when (kind) {
            CustomLiveStreamApi.MediaKind.MOVIE ->
                newMovieSearchResponse(title, url, TvType.Movie, fix = false) {
                    posterUrl = poster
                    posterHeaders = CustomLiveStreamApi.imageHeaders()
                    sourcePlugin = this@CustomLiveStreamProvider.sourcePlugin
                }

            CustomLiveStreamApi.MediaKind.SERIES ->
                newTvSeriesSearchResponse(title, url, TvType.TvSeries, fix = false) {
                    posterUrl = poster
                    posterHeaders = CustomLiveStreamApi.imageHeaders()
                    sourcePlugin = this@CustomLiveStreamProvider.sourcePlugin
                }

            CustomLiveStreamApi.MediaKind.VIDEO ->
                newLiveSearchResponse(title, url, TvType.Live, fix = false) {
                    posterUrl = poster
                    posterHeaders = CustomLiveStreamApi.imageHeaders()
                    sourcePlugin = this@CustomLiveStreamProvider.sourcePlugin
                }
        }
    }
}
