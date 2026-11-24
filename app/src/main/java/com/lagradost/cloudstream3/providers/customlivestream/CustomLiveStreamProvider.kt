package com.lagradost.cloudstream3.providers.customlivestream

import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.ui.browser.BrowserSessionBackup
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A fully in-app custom live-stream provider.
 *
 * The channel list and every playable URL are resolved from the phone itself
 * using cookies imported in the browser cookie importer. There is no hosted
 * playlist, updater, worker or proxy involved.
 *
 * Link identity (source / name / type) is intentionally stable across calls so
 * StreamLinkRenewal can match a freshly resolved link and swap it in place.
 */
class CustomLiveStreamProvider : MainAPI() {
    companion object {
        private const val TAG = "CustomLiveStream"
        private const val TOKEN_TTL_MS = 60_000L
        private const val CHANNEL_TTL_MS = 60_000L
        private const val UPCOMING_TTL_MS = 10 * 60_000L

        // Short-lived in-memory caches. They remove repeat work between opening the home rows and
        // tapping a card, but are never allowed to serve a renewal: the player sets a
        // fresh-resolution signal before every re-resolve and consumeFreshResolution() bypasses
        // these values. Companion state keeps cache invalidation independent of provider instance.
        private var cachedToken = ""
        private var cachedTokenAt = 0L
        private var cachedChannels: List<CustomLiveStreamApi.LiveEvent> = emptyList()
        private var cachedChannelsAt = 0L
        private var cachedUpcoming: List<CustomLiveStreamApi.LiveEvent> = emptyList()
        private var cachedUpcomingAt = 0L
        private var lastAutoImportAt = 0L
        /** Forces one cache-bypassing session read on first play without re-importing cookies. */
        private val initialSessionRefresh = AtomicBoolean(true)

        private fun consumeInitialSessionRefresh(): Boolean =
            initialSessionRefresh.getAndSet(false)

        /** Drops short-lived in-memory state when the user replaces the cookie URL. */
        fun invalidateCaches() {
            LiveLinkCache.clear()
            cachedToken = ""
            cachedTokenAt = 0L
            cachedChannels = emptyList()
            cachedChannelsAt = 0L
            cachedUpcoming = emptyList()
            cachedUpcomingAt = 0L
            initialSessionRefresh.set(true)
            CustomLiveStreamApi.clearUpcoming()
            CustomLiveStreamApi.requestFreshResolution()
        }
    }

    override var name = CustomLiveStreamApi.SOURCE
    override var mainUrl = "https://www.hotstar.com"
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "en"
    override val hasMainPage = true
    override val mainPage = listOf(MainPageData("Live TV", "live", true))

    /** Plugin-only cookie URL dialog; the browser has its own independent field. */
    override var providerSetupAction: (() -> Unit)? = {
        CommonActivity.activity?.let { CustomLiveStreamSettings.showCookieUrlDialog(it) }
    }

    private val SHOW_WORDS = listOf(
        "bigg boss", "biggboss", "reality", "serial", "episode", "live show",
    )

    private fun CustomLiveStreamApi.LiveEvent.upcomingOrigin(): String =
        url.substringAfter(CustomLiveStreamApi.UPCOMING_PREFIX, "").substringBefore("/")

    /** Splits live events into rows using their public URL instead of title guesses. */
    private fun CustomLiveStreamApi.LiveEvent.row(): String {
        val url = this.url.lowercase()
        val title = "$line1 $line2".lowercase()
        val otherLiveSource = "sonyliv.com" in url
        val channelPath = "/tv/" in url
        val vijay = "vijay" in url || "vijay" in title
        // TV channel cards stay in the TV row even when the channel name mentions a sport.
        val cricket = if (otherLiveSource) {
            "cricket" in url
        } else {
            !channelPath && ("/cricket/" in url || CustomLiveStreamApi.hasCricketContext(title))
        }
        val sports = if (otherLiveSource) {
            "live-sport" in url || "/sports/" in url
        } else {
            "/sports/" in url
        }
        return when {
            vijay -> "vijay"
            cricket -> "cricket"
            sports -> "sports"
            "/shows/" in url || SHOW_WORDS.any { it in title } -> "shows"
            else -> "tv"
        }
    }

    /**
     * Imported account cookies are always used first. Only when they are missing or expired
     * does the provider re-import the saved cookie URL, and only then fall back to the guest
     * session. The guest token lives in memory and never touches the shared cookie store, so
     * it can never overwrite the imported account cookies.
     */
    private suspend fun sessionToken(
        retry: Boolean = false,
        force: Boolean = false,
        bypassCache: Boolean = false,
    ): String {
        // Re-install this provider's private copy of the account cookies on every open. This is
        // independent of the browser: even if its cookies were cleared, playback still works.
        CustomLiveStreamSession.restoreCookies()
        val now = System.currentTimeMillis()
        if (!retry && !force && !bypassCache &&
            cachedToken.isNotBlank() && now - cachedTokenAt < TOKEN_TTL_MS
        ) {
            return cachedToken
        }

        var token = CustomLiveStreamApi.userToken()
        // The browser field is intentionally not used here: this provider owns its URL.
        val url = CustomLiveStreamSession.cookieUrl
        Log.i(
            TAG,
            "session token: present=${token.isNotBlank()} len=${token.length} " +
                "savedImportUrl=${url.isNotBlank()} hasSavedCookies=" +
                "${CustomLiveStreamSession.hasSavedCookies()} retry=$retry force=$force " +
                "bypass=$bypassCache",
        )
        if (token.isBlank() || retry || force) {
            val context = CloudStreamApp.context
            val allowed = retry || force || now - lastAutoImportAt > 60_000L
            if (url.isNotBlank() && context != null && allowed) {
                lastAutoImportAt = now
                val imported = runCatching {
                    BrowserSessionBackup.importNetscapeCookieUrl(context, url)
                }.getOrElse { error ->
                    Log.i(TAG, "auto import failed: ${error.javaClass.simpleName}")
                    0
                }
                token = CustomLiveStreamApi.userToken()
                Log.i(TAG, "auto import: cookies=$imported tokenPresent=${token.isNotBlank()}")
            } else if (token.isBlank()) {
                Log.i(TAG, "auto import skipped: url=${url.isNotBlank()} allowed=$allowed")
            }
        }
        if (token.isNotBlank()) CustomLiveStreamSession.captureCookies()
        if (token.isBlank()) {
            token = CustomLiveStreamApi.guestToken(force = retry || force)
            Log.i(TAG, "guest session tokenPresent=${token.isNotBlank()}")
        }
        cachedToken = token
        cachedTokenAt = System.currentTimeMillis()
        return token
    }

    private suspend fun channels(): List<CustomLiveStreamApi.LiveEvent> = coroutineScope {
        val now = System.currentTimeMillis()
        if (cachedChannels.isNotEmpty() && now - cachedChannelsAt < CHANNEL_TTL_MS) {
            return@coroutineScope cachedChannels
        }
        val secondaryCall = async {
            runCatching { CustomSecondaryLiveApi.fetchLiveEvents() }
                .onFailure { Log.i(TAG, "secondary discovery failed: ${it.javaClass.simpleName}") }
                .getOrDefault(emptyList())
        }
        val extraCall = async {
            runCatching { CustomExtraLiveApi.fetchLiveEvents() }
                .onFailure { Log.i(TAG, "additional discovery failed: ${it.javaClass.simpleName}") }
                .getOrDefault(emptyList())
        }
        var events = CustomLiveStreamApi.fetchLiveEvents(sessionToken())
        if (events.isEmpty()) {
            Log.i(TAG, "discovery returned 0; retrying with a fresh cookie import")
            events = CustomLiveStreamApi.fetchLiveEvents(sessionToken(retry = true))
        }
        if (events.isEmpty()) {
            // Account cookies missing/expired: the guest session can still list channels.
            val guest = CustomLiveStreamApi.guestToken()
            if (guest.isNotBlank()) events = CustomLiveStreamApi.fetchLiveEvents(guest)
        }
        // Both cookie-free sources are always merged in; their links are long-lived.
        val secondary = secondaryCall.await()
        val extra = extraCall.await()
        if (secondary.isNotEmpty()) events = events + secondary
        if (extra.isNotEmpty()) events = events + extra
        CustomLiveStreamApi.rememberEvents(events)
        cachedChannels = events
        cachedChannelsAt = System.currentTimeMillis()
        Log.i(TAG, "channels ready: ${events.size} secondary=${secondary.size} extra=${extra.size}")
        events
    }

    /** Optional future fixtures. No matches means no row, never placeholders or recaps. */
    private suspend fun upcoming(): List<CustomLiveStreamApi.LiveEvent> = coroutineScope {
        val now = System.currentTimeMillis()
        if (cachedUpcoming.isNotEmpty() && now - cachedUpcomingAt < UPCOMING_TTL_MS) {
            return@coroutineScope cachedUpcoming
        }
        val secondaryCall = async {
            runCatching { CustomSecondaryLiveApi.fetchUpcomingCricket() }
                .onFailure { Log.i(TAG, "secondary upcoming failed: ${it.javaClass.simpleName}") }
                .getOrDefault(emptyList())
        }
        val extraCall = async {
            runCatching { CustomExtraLiveApi.fetchUpcomingCricket() }
                .onFailure { Log.i(TAG, "additional upcoming failed: ${it.javaClass.simpleName}") }
                .getOrDefault(emptyList())
        }
        var found = CustomLiveStreamApi.fetchUpcomingCricket(sessionToken())
        if (found.isEmpty()) {
            val guest = CustomLiveStreamApi.guestToken()
            if (guest.isNotBlank()) found = CustomLiveStreamApi.fetchUpcomingCricket(guest)
        }
        val other = secondaryCall.await()
        val extra = extraCall.await()
        val merged = LinkedHashMap<String, CustomLiveStreamApi.LiveEvent>()
        for (event in found + other + extra) {
            val key = event.line2.trim().lowercase()
            if (key.isBlank() || merged.containsKey(key)) continue
            merged[key] = event
        }
        val events = merged.values.toList()
        CustomLiveStreamApi.rememberUpcoming(events)
        cachedUpcoming = events
        cachedUpcomingAt = System.currentTimeMillis()
        Log.i(TAG, "upcoming ready: ${events.size} extra=${extra.size}")
        events
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse? {
        if (request.data != "live") return null
        val all = channels()
        val future = upcoming()
        // Shows and general TV stay with the first source. Cricket and sports combine both
        // live sources; their non-sport leftovers stay in their own row. Every row uses
        // horizontal cards.
        val first = all.filterNot {
            "sonyliv.com" in it.url || CustomExtraLiveApi.isExtra(it.url)
        }
        val second = all.filter { "sonyliv.com" in it.url }
        val public = all.filter {
            CustomExtraLiveApi.isExtra(it.url) && CustomExtraLiveApi.isCricketEvent(it.url)
        }
        val live = first + second
        val rows = buildList {
            fun addRow(
                name: String,
                events: List<CustomLiveStreamApi.LiveEvent>,
                horizontal: Boolean = true,
            ) {
                if (events.isNotEmpty()) {
                    add(HomePageList(name, events.map { it.toSearchResponse() }, horizontal))
                }
            }
            addRow("Live Cricket", live.filter { it.row() == "cricket" })
            addRow(
                "More Live Events",
                second.filter {
                    it.row() != "cricket" && it.row() != "sports" && it.row() != "vijay"
                },
            )
            addRow("Public Live Events", public)
            addRow("Live Shows", first.filter { it.row() == "shows" })
            addRow("Live TV", first.filter { it.row() == "tv" })
            addRow("Live Sports", live.filter { it.row() == "sports" })
            addRow("Live Vijay", live.filter { it.row() == "vijay" })
            addRow("Upcoming Cricket", future.filter { it.upcomingOrigin() == "1" })
            addRow("Upcoming Events", future.filter { it.upcomingOrigin() == "2" })
            addRow("Upcoming Public Events", future.filter { it.upcomingOrigin() == "3" })
        }
        Log.i(TAG, "main page rows=${rows.size} cards=${rows.sumOf { it.list.size }}")
        return newHomePageResponse(rows, false)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val all = channels()
        if (query.isBlank()) return all.map { it.toSearchResponse() }
        val needle = query.trim()
        return all.filter { event ->
            event.line1.contains(needle, ignoreCase = true) ||
                event.line2.contains(needle, ignoreCase = true) ||
                event.url.contains(needle, ignoreCase = true)
        }.map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        if (CustomLiveStreamApi.isUpcoming(url)) {
            val event = CustomLiveStreamApi.upcomingFor(url)
            val title = event?.line2?.ifBlank { event.line1 } ?: "Upcoming Cricket"
            // Blank data marks the detail page as coming soon, so no play link is exposed.
            return newLiveStreamLoadResponse(title, url, "") {
                posterUrl = event?.logo
                plot = event?.line1?.takeIf { it.isNotBlank() && it != "UPCOMING CRICKET" }
            }
        }
        if (CustomExtraLiveApi.isExtra(url)) {
            val event = CustomExtraLiveApi.detailsFor(url)
            val title = event?.title ?: "Live Event"
            val dataUrl = if (event != null) "${CustomExtraLiveApi.PREFIX}${event.id}" else url
            return newLiveStreamLoadResponse(title, url, dataUrl) {
                posterUrl = event?.poster
                plot = event?.subtitle
            }
        }
        val event = CustomLiveStreamApi.eventFor(url)
        val title = event?.line2?.ifBlank { event.line1 }
            ?: CustomLiveStreamApi.extractSlugPath(url)
                ?.substringAfterLast("/")
                ?.replace('-', ' ')
                ?.uppercase()
            ?: "Live Stream"
        return newLiveStreamLoadResponse(title, url, url) {
            posterUrl = event?.logo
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
        val initial = consumeInitialSessionRefresh()
        val currentToken = sessionToken()
        val cold = "sonyliv.com" !in data && !CustomLiveStreamApi.hasCached(data, currentToken)
        val fresh = renewed || cold
        val token = if (fresh) {
            sessionToken(bypassCache = true, force = true)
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
                "initialSession=$initial data=${data.take(120)}",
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

    private fun CustomLiveStreamApi.LiveEvent.toSearchResponse(): SearchResponse {
        val title = line2.ifBlank { line1 }
        return newLiveSearchResponse(title, url, TvType.Live, fix = false) {
            posterUrl = logo
        }
    }
}
