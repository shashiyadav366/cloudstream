package com.lagradost.cloudstream3.providers.customlivestream

import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.PLAYREADY_DRM_UUID
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.WIDEVINE_DRM_UUID
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Custom live-stream API, ported from the original generator script.
 *
 * Every request is made by the app on the phone's own IP. The only user input
 * is the token taken from cookies imported in the browser cookie importer.
 * No file, worker, server or updater is involved.
 */
object CustomLiveStreamApi {
    const val SOURCE = "Custom Live Stream"
    const val UPCOMING_PREFIX = "upcoming-event://"

    private const val TAG = "CustomLiveStream"

    /**
     * Set by the player immediately before a cache-bypassing re-resolution. The provider consumes
     * it on the next link load so renewal cannot be handed a link that was cached for the first
     * play. The public feed has no token cache to drop.
     */
    private val freshResolutionRequested = AtomicBoolean(false)

    fun requestFreshResolution() {
        val activity = CommonActivity.activity ?: return
        if (!CustomLiveStreamVisibility.isEnabled(activity)) return
        freshResolutionRequested.set(true)
    }

    internal fun consumeFreshResolution(): Boolean = freshResolutionRequested.getAndSet(false)

    /**
     * Live BFF answers must always come from the network. NiceHttp rewrites every response to
     * `Cache-Control: only-if-cached` and its body reader can then return an empty body, so these
     * calls use a plain cache-free OkHttp client directly.
     */
    private val rawHttp by lazy {
        app.baseClient.newBuilder().cache(null).build()
    }

    /** Short, cache-free client for pre-play checks. Only a small body prefix is read, never logged. */
    private val verifyHttp by lazy {
        rawHttp.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    // Bounded so the optional upcoming row can never hold the home screen hostage.
    private val upcomingHttp by lazy {
        app.baseClient.newBuilder()
            .cache(null)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** Bounded client for guest-session creation, which runs while the session mutex is held. */
    private val guestHttp by lazy {
        rawHttp.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private data class RawResult(val code: Int, val text: String, val headers: Headers)

    /**
     * Reads a response body as text. The BFF sends gzipped bodies even when the request
     * asked for identity encoding, which used to surface as unreadable garbage in the logs.
     */
    private fun readBodyText(response: Response): String = runCatching {
        val bytes = response.body?.bytes() ?: ByteArray(0)
        val gzipped = bytes.size >= 2 &&
            bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()
        if (!gzipped) return@runCatching bytes.toString(Charsets.UTF_8)
        runCatching {
            GZIPInputStream(bytes.inputStream()).use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrDefault("")
    }.getOrDefault("")

    private data class CatalogBundle(
        val movies: List<MediaItem>,
        val series: List<MediaItem>,
        val searched: List<MediaItem>,
        val newItems: List<MediaItem>,
    )

    private suspend fun rawCall(
        url: String,
        headers: Map<String, String>,
        body: RequestBody? = null,
        client: OkHttpClient = rawHttp,
    ): RawResult? = withContext(Dispatchers.IO) {
        runCatching {
            val builder = Request.Builder().url(url)
                // Avoid OkHttp's transparent gzip: some BFF answers arrive with a broken
                // compressed body, which makes the body reader throw and lose the response.
                .addHeader("Accept-Encoding", "identity")
            headers.forEach { (name, value) -> builder.addHeader(name, value) }
            if (body != null) builder.post(body) else builder.get()
            client.newCall(builder.build()).execute().use { response ->
                // The BFF rotates the account token on ordinary API calls. Persist the newest
                // one immediately, otherwise the next request keeps using the token it just
                // replaced and the account session can lapse mid-session.
                response.headers.get("x-hs-updatedusertoken")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { CustomLiveStreamSession.storeRotatedToken(it) }
                RawResult(
                    code = response.code,
                    text = readBodyText(response),
                    headers = response.headers,
                )
            }
        }.onFailure { error ->
            val safeMessage = error.message
                ?.replace(Regex("https?://\\S+"), "<url>")
                ?.take(120)
                .orEmpty()
            Log.i(
                TAG,
                "raw call failed ${url.substringBefore("?").substringAfterLast("/")} " +
                    "${error.javaClass.simpleName} $safeMessage",
            )
        }.getOrNull()
    }

    // Guest session issued by the website's own start API. Kept in a private preference (never
    // in the shared CookieManager) so it survives app restarts without touching account cookies.
    private var guestTokenCache: String = ""
    private var guestTokenExpiresAt = 0L
    /** Earliest time a near-expiry guest token may be refreshed again after a failed attempt. */
    private var guestRefreshAfter = 0L
    private val guestTokenMutex = Mutex()
    /** Background WebView bootstrap for browsing paths, which must not wait for it. */
    private val guestBootstrapScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val guestBootstrapInFlight = AtomicBoolean(false)
    /** Refresh a persisted guest token this long before it expires. */
    private const val GUEST_REFRESH_MARGIN_MS = 60 * 60 * 1000L
    /** After a failed refresh, keep serving the still-valid token for this long before retrying. */
    private const val GUEST_RETRY_BACKOFF_MS = 10 * 60 * 1000L
    /**
     * After guest creation fails everywhere (no token at all), don't repeat the same
     * minting round-trips on every request. Without this, each home/search/row load
     * paid the full freshstart attempts again, so contents stayed blank for that long.
     */
    private const val GUEST_FAILURE_BACKOFF_MS = 60 * 1000L
    /** Horizon used when a token has no `exp` claim. */
    private const val GUEST_FALLBACK_TTL_MS = 12 * 60 * 60 * 1000L
    /** Never run the one-time WebView bootstrap more often than this. Persisted across launches. */
    private const val GUEST_BOOTSTRAP_COOLDOWN_MS = 10 * 60 * 1000L
    /** Retry delay for the bootstrap when there is no guest session at all to protect. */
    private const val GUEST_RETRY_BOOTSTRAP_COOLDOWN_MS = 60 * 1000L
    /** Upper bound for one WebView bootstrap; polling usually finishes long before this. */
    private const val GUEST_BOOTSTRAP_TIMEOUT_MS = 30_000L
    private const val GUEST_BOOTSTRAP_POLL_MS = 500L
    private const val GUEST_BOOTSTRAP_POLL_ATTEMPTS = 60

    private const val MAIN = "https://www.hotstar.com"
    // w_1920 instead of w_640: the same images feed the full-size home slider,
    // where a 640px cap looked blurry on tablet/TV screens.
    private const val IMAGE_BASE = "https://img10.hotstar.com/image/upload/f_auto,q_auto,w_1920"
    private const val SPORTS_PAGE_API =
        "$MAIN/api/internal/bff/v2/slugs/in/sports"
    private const val SPORTS_SLUGS_API =
        "$MAIN/api/internal/bff/v2/slugs/in/browse/editorial/best-in-sports/6517"
    private const val SEARCH_API = "$MAIN/api/internal/bff/v2/pages/search"
    private const val EXPLORE_API = "$MAIN/api/internal/bff/v2/slugs/in/explore"
    private const val MOVIES_WEB_PATH = "/in/browse/category/hindi/5710"
    private const val SERIES_WEB_PATH = "/in/studios/specials/1260037749"
    private const val ORIGINALS_WEB_PATH = "/in/browse/editorial/must-watch-originals/1271391331"
    private const val NEW_WEB_PATH =
        "/in/browse/reco-editorial/new-on-jiohotstar/tp-ed_CJE3EAEaAQI"
    private const val MOVIES_PAGE_API = "$MAIN/api/internal/bff/v2/slugs$MOVIES_WEB_PATH"
    private const val SHOWS_PAGE_API = "$MAIN/api/internal/bff/v2/slugs$SERIES_WEB_PATH"
    private const val ORIGINALS_PAGE_API = "$MAIN/api/internal/bff/v2/slugs$ORIGINALS_WEB_PATH"
    private const val NEW_PAGE_API = "$MAIN/api/internal/bff/v2/slugs$NEW_WEB_PATH"
    const val NEW_SOURCE = "new-on-jiohotstar"
    private const val MOVIES_EXTRA_WEB_PATH = "/in/movies"
    private const val SHOWS_EXTRA_WEB_PATH = "/in/shows"
    private const val MOVIES_EXTRA_API = "$MAIN/api/internal/bff/v2/pages/movies"
    private const val SHOWS_EXTRA_API = "$MAIN/api/internal/bff/v2/pages/shows"
    private const val DETAIL_API = "$MAIN/api/internal/bff/v2/pages/detail"
    private const val HINDI_LANGUAGE = "hin"
    private const val BFF_BASE = "$MAIN/api/internal/bff"
    private const val API_TEMPLATE =
        "$MAIN/api/internal/bff/v2/slugs/in/%s/watch"

    // Client identity used for the BFF calls.
    private const val API_UA = "Hotstar;in.startv.hotstar.dplus.tv/26.05.10.2 (Android/14; tv)"
    private const val API_CLIENT =
        "platform:androidtv;app_id:in.startv.hotstar.dplus.tv;" +
            "app_version:26.05.10.2;os:Android;os_version:14;schema_version:0.0.1690"

    // The search BFF only returns live cards when called with a web client identity.
    private const val WEB_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/140.0.0.0 Safari/537.36"
    private const val WEB_CLIENT =
        "platform:web;app_version:26.08.19.1;browser:Chrome;" +
            "schema_version:0.0.1797;os:Linux;os_version:x86_64;" +
            "browser_version:140;network_data:4g"

    // Guest/free sessions created by simply visiting the website, with no login.
    private const val GUEST_PHONE_UA =
        "Hotstar;in.startv.hotstar/25.06.30.0.11580 (Android/12)"
    private const val GUEST_PHONE_CLIENT =
        "platform:android;app_id:in.startv.hotstar;app_version:25.06.30.0;" +
            "os:Android;os_version:12;schema_version:0.0.1523"
    private const val GUEST_TABLET_UA =
        "Hotstar;in.startv.hotstar/25.06.30.0.11580 (Android/12; tablet)"
    private const val GUEST_TABLET_CLIENT =
        "platform:android;device_type:tablet;app_id:in.startv.hotstar;" +
            "app_version:25.06.30.0;os:Android;os_version:12;schema_version:0.0.1523"

    private const val MIN_EVENTS = 4
    private const val MAX_MORE_PAGES = 20
    private const val MAX_EPISODE_PAGES = 300

    private val CATEGORY_SEARCH_QUERIES = listOf("live show", "live tv", "football", "cricket")
    private val HINDI_CATALOG_QUERIES = buildList {
        addAll(
            listOf(
                "hindi movies", "hindi shows", "hindi web series", "hindi series",
                "bollywood movies", "hindi films",
            ),
        )
        addAll(
            listOf(
                "hindi", "bollywood", "indian", "movie", "movies", "film", "films",
                "show", "shows", "series", "web series", "original", "originals",
                "hotstar specials", "new hindi", "popular hindi", "trending hindi",
                "top rated hindi",
            ),
        )
        addAll(
            listOf(
                "action", "comedy", "drama", "romance", "thriller", "horror",
                "crime", "family", "mystery", "adventure",
            ).map { "$it hindi" },
        )
        addAll((2020..2025).map { "$it hindi" })
        addAll(('a'..'z').map { "$it hindi" })
    }.distinct()
    private val SEARCH_QUERIES = listOf(
        "Live",
        "live show",
        "bigg boss",
        "bigg boss live",
        "bbhin",
    )
    private val CARD_KEYS = listOf(
        "horizontal_content_card", "vertical_content_card", "vertical_content_poster",
        "content_card", "card", "search_horizontal_content_card",
        "search_vertical_content_card",
    )
    private val UPCOMING_QUERY = "Upcoming cricket match"
    private val UPCOMING_SKIP_RE = Regex(
        "highlight|highlght|recap|replay|clip|trailer|promo|interview|review|" +
            "best\\s*of|top\\s*\\d+|full\\s*match|special|classic|journey|" +
            "relive|celebrat|fall\\s*flat|quest|look\\s*forward|podcast|movie",
        RegexOption.IGNORE_CASE,
    )
    private val UPCOMING_CRICKET_RE = Regex(
        "\\b(cricket|ipl|t20|t20i|odi|test|wpl|sa20|world\\s*cup|trophy|series)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val UPCOMING_MATCH_RE = Regex(
        "\\bvs\\b|\\bv\\b|\\bmatch(?:es)?\\b|" +
            "\\b(?:\\d+(?:st|nd|rd|th)?\\s+)?(?:test|tests|odi|odis|t20|t20i|wpl|sa20|ipl)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val PAGE_SLUG_REGEX = Regex(
        "\"page_slug\"\\s*:\\s*\"(/in/(?:shows|tv|news|sports|channels)/[^\"]+(?:/live)?/watch[^\"]*)\""
    )
    private val MEDIA_EPISODE_SLUG_REGEX = Regex(
        "\"page_slug\"\\s*:\\s*\"(/in/shows/[^\"]+/watch[^\"]*)\""
    )
    private val TITLE_REGEX = Regex("\"title\"\\s*:\\s*\"([^\"]{2,120})\"")
    private val IMAGE_SRC_REGEX = Regex("\"image\"\\s*:\\s*\\{\\s*\"src\"\\s*:\\s*\"([^\"]+)\"")
    private val CLIP_URL_REGEX = Regex("""(^|/)clips?(/|$)""")

    // Client identity used on the stream request itself.
    private const val PLAYBACK_UA = "Hotstar;in.startv.hotstar/25.02.24.8.11169(Android/15)"
    private const val PLAYBACK_REFERER = "https://www.hotstar.com/"
    private const val PLAYBACK_ORIGIN = "https://www.hotstar.com"

    private const val LIVE_CAPABILITIES =
        """{"ads":["non_ssai"],"audio_channel":["stereo"],"container":["fmp4","fmp4br","ts"],"dvr":["short"],"dynamic_range":["sdr","hdr10"],"encryption":["plain","widevine"],"ladder":["phone","web","tv"],"package":["hls","dash"],"resolution":["sd","hd","fhd","uhd"],"video_codec":["h264","h265"],"video_codec_non_secure":["h265","h264"]}"""
    private const val LIVE_DRM =
        """{"hdcp_version":["HDCP_V2_2","HDCP_V2_3"],"widevine_security_level":["HW_SECURE_DECODE","HW_SECURE_CRYPTO","HW_SECURE_ALL","SW_SECURE_DECODE","SW_SECURE_CRYPTO"]}"""
    private const val CAPABILITIES =
        """{"ads":["non_ssai","ssai"],"audio_channel":["stereo"],"container":["fmp4","fmp4br","ts"],"dvr":["short"],"dynamic_range":["sdr","hdr10"],"encryption":["widevine","plain"],"ladder":["web","tv","phone"],"package":["dash","hls"],"resolution":["sd","hd","fhd","uhd"],"video_codec":["h264","h265"],"video_codec_non_secure":["h264","h265"]}"""
    private const val DRM =
        """{"hdcp_version":["HDCP_V2_2","HDCP_V2_3"],"widevine_security_level":["HW_SECURE_DECODE","HW_SECURE_CRYPTO","HW_SECURE_ALL","SW_SECURE_DECODE","SW_SECURE_CRYPTO"]}"""

    /** Code → display name. Preferred feeds first so first play lands on a working mirror. */
    private val LANGUAGES = listOf(
        "eng" to "ENGLISH",
        "hin" to "HINDI",
        "mar" to "MARATHI",
        "guj" to "GUJARATI",
        "bho" to "BHOJPURI",
        "pan" to "PUNJABI",
        "tam" to "TAMIL",
        "tel" to "TELUGU",
        "kan" to "KANNADA",
        "mal" to "MALAYALAM",
        "ben" to "BENGALI",
    )

    data class LiveEvent(
        val line1: String,
        val line2: String,
        val url: String,
        val logo: String,
        val startTime: String = "",
        val teamLeftLogo: String = "",
        val teamRightLogo: String = "",
        val teamLeftName: String = "",
        val teamRightName: String = "",
        val playable: Boolean = true,
        val landscape: Boolean = false,
    )

    enum class MediaKind { MOVIE, SERIES, VIDEO }

    data class MediaItem(
        val title: String,
        val url: String,
        val poster: String,
        val kind: MediaKind,
        val subtitle: String = "",
        val source: String = "",
        val landscape: Boolean = false,
    )

    data class MediaEpisode(
        val title: String,
        val url: String,
        val number: Int,
        val poster: String = "",
    )

    private data class MoreRequest(
        val url: String,
        val widgetId: String,
        val offset: Int,
    )

    /** Android's JSONObject.toString() escapes `/`, which breaks raw page_slug matching. */
    private data class JsonPayload(val json: JSONObject, val raw: String)

    /** Last fetched events, used by load() to keep the title/poster of a result. */
    private val eventByUrl = ConcurrentHashMap<String, LiveEvent>()
    private val upcomingByUrl = ConcurrentHashMap<String, LiveEvent>()
    private val mediaByUrl = ConcurrentHashMap<String, MediaItem>()
    private var mediaCatalog: List<MediaItem> = emptyList()
    private var mediaCatalogAt = 0L

    fun eventFor(url: String): LiveEvent? = eventByUrl[url]

    fun mediaFor(url: String): MediaItem? = mediaByUrl[url]

    fun watchUrl(url: String): String {
        val clean = url.substringBefore("?").trim().trimEnd('/')
        return if (clean.endsWith("/watch", ignoreCase = true)) clean else "$clean/watch"
    }

    fun isUpcoming(url: String): Boolean = url.startsWith(UPCOMING_PREFIX, ignoreCase = true)

    fun upcomingUrl(origin: String, id: String): String =
        "$UPCOMING_PREFIX$origin/$id"

    fun upcomingFor(url: String): LiveEvent? = upcomingByUrl[url]

    fun rememberUpcoming(events: List<LiveEvent>) {
        events.forEach { upcomingByUrl[it.url] = it }
    }

    fun clearUpcoming() {
        upcomingByUrl.clear()
    }

    /** Lets the provider register events discovered by other sources in the same card list. */
    fun rememberEvents(events: List<LiveEvent>) {
        events.forEach { eventByUrl[it.url] = it }
    }

    private fun rememberMedia(items: List<MediaItem>) {
        items.forEach { mediaByUrl[it.url] = it }
        // The canonical watch URL points at the same metadata as the detail URL.
        items.forEach { mediaByUrl[watchUrl(it.url)] = it }
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")

    /** Form encoding uses `+` for spaces; BFF query strings expect `%20`. */
    private fun encodeQuery(value: String): String = encode(value).replace("+", "%20")

    private fun apiHeaders(token: String): Map<String, String> = buildMap {
        put("User-Agent", API_UA)
        put("Accept", "application/json, text/plain, */*")
        put("Accept-Language", "en")
        put("Connection", "keep-alive")
        put("X-HS-Platform", "androidtv")
        put("X-Country-Code", "in")
        put("X-HS-Accept-language", "eng")
        put("x-hs-retry-count", "0")
        put("x-hs-is-retry", "false")
        put("X-HS-Client", API_CLIENT)
        put("x-hs-app", "260510002")
        put("X-Request-Id", UUID.randomUUID().toString())
        put("x-hs-request-id", UUID.randomUUID().toString())
        // One stable device id for the whole install. A new random id per request makes a single
        // user look like many devices to the account's anti-abuse system.
        put("x-hs-device-id", CustomLiveStreamSession.deviceId)
        if (token.isNotBlank()) put("x-hs-usertoken", token)
        put("Pragma", "no-cache")
        put("Cache-Control", "no-cache")
    }

    /** Hotstar's image CDN stalls plain OkHttp clients, so cards use a browser identity. */
    fun imageHeaders(): Map<String, String> = mapOf(
        "User-Agent" to WEB_UA,
        "Referer" to "$MAIN/",
    )

    private fun webHeaders(token: String, encodedQuery: String): Map<String, String> = buildMap {
        put("User-Agent", WEB_UA)
        put("Accept", "application/json, text/plain, */*")
        put("Accept-Language", "en-IN,en;q=0.9")
        put("X-HS-Platform", "web")
        put("X-Country-Code", "in")
        put("X-HS-Accept-language", "eng")
        put("X-HS-Client", WEB_CLIENT)
        // Same install-wide id as the app identities, so the account is never seen as a new
        // web device on every watch request.
        put("x-hs-device-id", CustomLiveStreamSession.deviceId)
        put("Referer", "$MAIN/in/explore?search_query=$encodedQuery")
        put("Origin", MAIN)
        put("Pragma", "no-cache")
        put("Cache-Control", "no-cache")
        if (token.isNotBlank()) put("x-hs-usertoken", token)
    }

    /** True for the guest token the website creates before any login. */
    internal fun isGuestToken(token: String): Boolean = CustomLiveStreamToken.isGuest(token)

    /** JWT exp claim (with a little clock-skew slack); tokens without exp never count as expired. */
    internal fun isExpiredToken(token: String): Boolean = CustomLiveStreamToken.isExpired(token)

    /** JWT exp in milliseconds; 0 when absent. Used to keep the newest token. */
    internal fun tokenExpiryMillis(token: String): Long =
        CustomLiveStreamToken.expiryMillis(token)

    /**
     * A cached guest token that may still be used, or empty when it is time to refresh.
     *
     * A token is refreshed [GUEST_REFRESH_MARGIN_MS] before expiry. If that refresh fails, the
     * still-valid token keeps being served until the backoff passes, so live rows never blank.
     */
    private fun usableGuestToken(now: Long): String {
        val token = guestTokenCache
        if (token.isBlank()) return ""
        val expiry = guestTokenExpiresAt
        if (expiry > 0L && now >= expiry) return ""
        val due = expiry > 0L && now >= expiry - GUEST_REFRESH_MARGIN_MS
        if (!due || now < guestRefreshAfter) return token
        return ""
    }

    /**
     * Effective expiry of a guest token: the earlier of its JWT exp claim and
     * the persisted expiry (mirrors the account session expiry), falling back
     * to the fallback TTL only when neither is known.
     */
    private fun effectiveGuestExpiry(token: String, now: Long): Long {
        val jwtExpiry = tokenExpiryMillis(token)
        val persistedExpiry = CustomLiveStreamSession.guestTokenExpiresAt
        return when {
            jwtExpiry > 0L && persistedExpiry > 0L -> minOf(jwtExpiry, persistedExpiry)
            jwtExpiry > 0L -> jwtExpiry
            persistedExpiry > 0L -> persistedExpiry
            else -> now + GUEST_FALLBACK_TTL_MS
        }
    }

    /** Replaces the in-memory guest session and clears any previous failure backoff. */
    private fun cacheGuestToken(token: String, now: Long) {
        guestTokenCache = token
        guestTokenExpiresAt = effectiveGuestExpiry(token, now)
        guestRefreshAfter = 0L
        // Keep the shared jar in sync: the player sends its cookies with every request and
        // they override the request's own Cookie header.
        CustomLiveStreamSession.installGuestToken(token)
    }

    /** Keeps a still-valid token during a refresh failure and delays the next attempt. */
    private fun keepGuestTokenDuringBackoff(token: String, now: Long): String {
        if (token.isNotBlank()) {
            guestTokenCache = token
            guestTokenExpiresAt = effectiveGuestExpiry(token, now)
            guestRefreshAfter = now + GUEST_RETRY_BACKOFF_MS
        }
        return token
    }

    /**
     * Guest session straight from the website's start API — the same call the site itself makes
     * before login. The token is persisted privately (never in the shared cookie store), so a
     * single successful creation survives app restarts and is reused instead of asking again.
     */
    suspend fun guestToken(
        force: Boolean = false,
        allowWebViewBootstrap: Boolean? = null,
    ): String = guestTokenMutex.withLock {
        // Every live and search request depends on this session, so creating it must finish
        // even when the caller is cancelled. An as-you-type search is replaced on the next
        // keystroke; cancelling the session creation there used to leave the app without a
        // token, so the first search after typing came back empty until the plugin was
        // reopened and a later request happened to finish the session.
        // The WebView bootstrap only runs inline on forced calls (playback retry,
        // renewal); browsing calls launch it in the background so contents are not
        // held hostage to a WebView handshake (especially slow on TVs).
        withContext(NonCancellable) {
            resolveGuestToken(force, allowWebViewBootstrap ?: force)
        }
    }

    private suspend fun resolveGuestToken(
        force: Boolean,
        allowWebViewBootstrap: Boolean,
    ): String {
        val now = System.currentTimeMillis()
        if (!force) {
            val cached = usableGuestToken(now)
            if (cached.isNotBlank()) return cached
        }

        // A previously created guest session is reused across app launches. Refresh it only
        // when it is close to expiry (or when a caller explicitly forces a retry).
        val saved = CustomLiveStreamSession.savedGuestToken()
        val savedExpiry = if (saved.isNotBlank()) effectiveGuestExpiry(saved, now) else 0L
        if (!force && saved.isNotBlank() &&
            savedExpiry - now > GUEST_REFRESH_MARGIN_MS
        ) {
            cacheGuestToken(saved, now)
            Log.i(TAG, "guest session restored from storage")
            return saved
        }

        if (!force) {
            // Reuse a guest token the inbuilt browser already holds before spending two
            // freshstart round-trips: where the endpoint refuses to mint (HTTP 400), those
            // calls only delayed the contents. A token due for refresh still mints below.
            val browserToken = browserGuestToken()
            if (browserToken.isNotBlank()) {
                val browserExpiry = tokenExpiryMillis(browserToken)
                    .takeIf { it > 0L } ?: (now + GUEST_FALLBACK_TTL_MS)
                if (browserExpiry - now > GUEST_REFRESH_MARGIN_MS) {
                    cacheGuestToken(browserToken, now)
                    CustomLiveStreamSession.storeGuestToken(browserToken)
                    return browserToken
                }
            }
            // A recent attempt already failed everywhere; don't repeat the same minting
            // round-trips on every request. A browser token appearing since is handled
            // by the check above, and an explicit force retry bypasses this.
            if (saved.isBlank() && guestTokenCache.isBlank() && now < guestRefreshAfter) {
                launchGuestBootstrapInBackground()
                return ""
            }
        }

        // First try the stable install id. If the server refuses it, a throwaway guest id is
        // used only for this public guest session; the account device identity is unchanged.
        var token = requestGuestToken(CustomLiveStreamSession.deviceId)
        if (token.isBlank()) {
            token = requestGuestToken(UUID.randomUUID().toString())
            if (token.isNotBlank()) Log.i(TAG, "guest session issued with fallback id")
        }
        // Reuse a guest token the inbuilt browser already holds. No login needed.
        if (token.isBlank()) {
            token = browserGuestToken()
            if (token.isNotBlank()) Log.i(TAG, "guest session reused from browser")
        }
        // Automate the website step itself: let the real page create the guest cookie inside a
        // WebView, then persist it. This removes the manual "open the site" chore.
        // Browsing calls don't wait for it: the bootstrap runs in the background and
        // caches the token for the next load, so contents show immediately.
        if (token.isBlank()) {
            if (allowWebViewBootstrap) {
                token = bootstrapGuestTokenFromWebView()
                if (token.isNotBlank()) Log.i(TAG, "guest session created automatically")
            } else {
                launchGuestBootstrapInBackground()
            }
        }
        if (token.isBlank()) {
            // A refresh failure must not drop a still-valid saved session.
            if (saved.isNotBlank()) {
                Log.i(TAG, "guest refresh failed; keeping saved session")
                return keepGuestTokenDuringBackoff(saved, now)
            }
            guestRefreshAfter = now + GUEST_FAILURE_BACKOFF_MS
            Log.i(TAG, "guest session unavailable; backing off")
            return ""
        }
        cacheGuestToken(token, now)
        CustomLiveStreamSession.storeGuestToken(token)
        Log.i(TAG, "guest session issued len=${token.length}")
        return token
    }

    /**
     * Makes sure this install has a usable session before the first live tap.
     *
     * A backup never carries a session, so a restored or freshly installed device starts
     * with none. The site mints a free guest session for the app itself, so it is created
     * on-device here, once, at startup: an account login is used when present, an already
     * saved guest token is reused, and otherwise the guest endpoint is called directly.
     *
     * Network only (no WebView), so it is safe to call from Application startup. The
     * WebView handshake stays on the play path where an activity exists.
     *
     * @return true when a token is available afterwards.
     */
    suspend fun warmSession(): Boolean {
        val now = System.currentTimeMillis()
        if (userToken().isNotBlank()) return true
        if (usableGuestToken(now).isNotBlank()) return true
        if (CustomLiveStreamSession.savedGuestToken().isNotBlank()) return true
        // The browser may already hold a guest session; reusing it avoids burning the
        // startup minting attempts (and the first home load repeating them) on devices
        // where freshstart refuses to mint.
        val browserToken = browserGuestToken()
        if (browserToken.isNotBlank()) {
            cacheGuestToken(browserToken, now)
            CustomLiveStreamSession.storeGuestToken(browserToken)
            Log.i(TAG, "guest session reused from browser at startup")
            return true
        }
        repeat(2) { attempt ->
            var token = requestGuestToken(CustomLiveStreamSession.deviceId)
            if (token.isBlank()) token = requestGuestToken(UUID.randomUUID().toString())
            if (token.isNotBlank()) {
                cacheGuestToken(token, now)
                CustomLiveStreamSession.storeGuestToken(token)
                Log.i(TAG, "guest session created at startup")
                return true
            }
            if (attempt == 0) delay(1_500L)
        }
        // Don't let the first home load immediately repeat all of the above.
        guestRefreshAfter = System.currentTimeMillis() + GUEST_FAILURE_BACKOFF_MS
        Log.i(TAG, "guest session not created at startup")
        return false
    }

    /** Drops only the in-memory guest layer; the persisted token is reloaded on next use. */
    internal fun invalidateGuestSession() {
        guestTokenCache = ""
        guestTokenExpiresAt = 0L
        guestRefreshAfter = 0L
    }

    /**
     * Renews a guest identity the CDN has started refusing (HTTP 429).
     *
     * An account session is renewed automatically and its rotated token is written into the
     * WebView jar. A guest token used to be renewed only in private storage, while the old
     * guest cookies stayed in the jar - and since the player merges that jar into every
     * stream request, the refusal survived every retry until the browser data was cleared by
     * hand. Expire the stale guest cookies, forget the private copy and let the next
     * resolution mint a fresh guest session.
     *
     * Does nothing for non-Hotstar URLs or while a real account login is present.
     */
    fun renewGuestIdentityAfterRefusal(streamUrl: String?) {
        if (streamUrl.isNullOrBlank() || !CustomLiveStreamSession.isProviderUrl(streamUrl)) return
        if (CustomLiveStreamSession.hasAccountToken()) return
        CustomLiveStreamSession.expireGuestBrowserCookies(streamUrl)
        CustomLiveStreamSession.resetGuestToken()
        invalidateGuestSession()
        Log.i(TAG, "guest identity renewed after CDN refusal")
    }

    /** Starts the WebView bootstrap without holding up the caller. At most one runs at a time. */
    private fun launchGuestBootstrapInBackground() {
        if (!guestBootstrapInFlight.compareAndSet(false, true)) return
        guestBootstrapScope.launch {
            try {
                val token = bootstrapGuestTokenFromWebView()
                if (token.isNotBlank()) {
                    cacheGuestToken(token, System.currentTimeMillis())
                    CustomLiveStreamSession.storeGuestToken(token)
                    Log.i(TAG, "guest session created automatically (background)")
                }
            } catch (t: Throwable) {
                Log.i(TAG, "guest background bootstrap failed: ${t.javaClass.simpleName}")
            } finally {
                guestBootstrapInFlight.set(false)
            }
        }
    }

    /**
     * Last-resort automatic guest creation. Loads the real page in a WebView so the site's own
     * JavaScript performs its normal freshstart handshake and installs the guest cookie. The
     * cookie is then saved privately, so later launches never need this again.
     *
     * Polls for the cookie and stops as soon as it appears, and fails immediately when no
     * WebView is available (common on TVs), instead of always burning the full timeout.
     *
     * The attempt time is persisted, so a device with a broken WebView does not pay the timeout
     * on every cold start.
     */
    private suspend fun bootstrapGuestTokenFromWebView(): String {
        val now = System.currentTimeMillis()
        // The long cooldown protects an existing session from WebView spam. With no
        // session at all there is nothing to protect: retry every minute so a refused
        // guest mint cannot leave the plugin without contents until the app restarts.
        val hasSession = guestTokenCache.isNotBlank() ||
            CustomLiveStreamSession.savedGuestToken().isNotBlank() ||
            CustomLiveStreamSession.hasSavedCookies()
        val cooldown =
            if (hasSession) GUEST_BOOTSTRAP_COOLDOWN_MS else GUEST_RETRY_BOOTSTRAP_COOLDOWN_MS
        if (now - CustomLiveStreamSession.guestBootstrapAt < cooldown) {
            Log.i(TAG, "guest auto-create skipped: cooldown")
            return ""
        }
        CustomLiveStreamSession.guestBootstrapAt = now
        Log.i(TAG, "guest auto-create: opening site once")
        val before = browserGuestToken()
        if (before.isNotBlank()) return before
        // A logged-in account already has full access; never pop a WebView for a guest session.
        if (userToken().isNotBlank()) return ""
        if (CustomLiveStreamSession.hasSavedCookies()) return ""
        val context = CloudStreamApp.context?.applicationContext ?: return ""
        return runCatching {
            withContext(Dispatchers.Main) {
                val result = CompletableDeferred<String>()
                var webView: WebView? = null
                var active = true

                fun finish(token: String) {
                    if (active && !result.isCompleted) result.complete(token)
                }

                fun poll(view: WebView, attempt: Int) {
                    if (!active) return
                    val token = browserGuestToken()
                    if (token.isNotBlank()) {
                        finish(token)
                        return
                    }
                    if (attempt >= GUEST_BOOTSTRAP_POLL_ATTEMPTS) {
                        finish("")
                        return
                    }
                    view.postDelayed({ poll(view, attempt + 1) }, GUEST_BOOTSTRAP_POLL_MS)
                }

                try {
                    val view = WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.userAgentString = WEB_UA
                        webViewClient = object : WebViewClient() {
                            @Deprecated("Deprecated for new APIs, kept for Android 5 compatibility")
                            override fun onReceivedError(
                                view: WebView?,
                                errorCode: Int,
                                description: String?,
                                failingUrl: String?,
                            ) {
                                finish("")
                            }
                        }
                    }
                    webView = view
                    view.loadUrl("$MAIN/in")
                    view.postDelayed({ poll(view, 0) }, GUEST_BOOTSTRAP_POLL_MS)
                } catch (t: Throwable) {
                    Log.i(TAG, "guest auto-create: WebView unavailable: ${t.javaClass.simpleName}")
                    finish("")
                }
                try {
                    withTimeoutOrNull(GUEST_BOOTSTRAP_TIMEOUT_MS) { result.await() } ?: ""
                } finally {
                    active = false
                    webView?.stopLoading()
                    webView?.destroy()
                    webView = null
                }
            }
        }.onFailure {
            Log.i(TAG, "guest auto-create failed: ${it.javaClass.simpleName}")
        }.getOrDefault("")
    }

    /** One freshstart attempt. Never logs the id or the token, only whether a header arrived. */
    private suspend fun requestGuestToken(deviceId: String): String {
        val body = JSONObject()
            .put("deeplink_url", "$MAIN/in")
            .put("app_launch_count", 1)
            .put(
                "device_info",
                JSONObject()
                    .put(
                        "device_ids",
                        JSONArray().put(JSONObject().put("id", deviceId).put("type", 3)),
                    )
                    .put("device_meta", JSONObject()),
            )
            .toString()
        val headers = webHeaders("", "live") + mapOf(
            "Content-Type" to "application/json",
            "x-hs-device-id" to deviceId,
            "Referer" to "$MAIN/in",
        )
        val result = rawCall(
            "$MAIN/api/internal/bff/v2/freshstart",
            headers,
            body.toRequestBody("application/json".toMediaTypeOrNull()),
            client = guestHttp,
        )
        val updated = result?.headers?.get("x-hs-updatedusertoken")
        val plain = result?.headers?.get("x-hs-usertoken")
        Log.i(
            TAG,
            "guest start http=${result?.code ?: -1} bytes=${result?.text?.length ?: 0} " +
                "updated=${!updated.isNullOrBlank()} plain=${!plain.isNullOrBlank()} " +
                "idLen=${deviceId.length}",
        )
        if ((result?.code ?: 0) >= 400) {
            // The refusal reason is the only clue when the site stops minting guests.
            Log.i(TAG, "guest start refused: ${result?.text?.take(160)}")
        }
        return updated?.takeIf { it.isNotBlank() }
            ?: plain?.takeIf { it.isNotBlank() }
            ?: ""
    }

    /** Free/guest playback identity; used when no imported account cookie is available. */
    private fun guestHeaders(
        token: String,
        tablet: Boolean,
        referer: String = "$MAIN/in",
    ): Map<String, String> = buildMap {
        put("User-Agent", if (tablet) GUEST_TABLET_UA else GUEST_PHONE_UA)
        put("Accept", "application/json, text/plain, */*")
        put("Accept-Language", "en")
        put("X-HS-Platform", "android")
        put("X-HS-Client", if (tablet) GUEST_TABLET_CLIENT else GUEST_PHONE_CLIENT)
        put("X-Country-Code", "in")
        put("X-HS-Accept-language", "eng")
        put("x-hs-device-id", CustomLiveStreamSession.deviceId)
        put("x-hs-usertoken", token)
        put("Referer", referer)
        put("Origin", MAIN)
        put("Pragma", "no-cache")
        put("Cache-Control", "no-cache")
    }

    /**
     * Every `userUP` value held by the shared browser jar, across both hosts.
     *
     * A host-only cookie on the apex domain is invisible to a www-only lookup, so both are read.
     */
    private fun browserUserUpTokens(): List<String> {
        val cookies = CustomLiveStreamSession.cookieJarUrls()
            .mapNotNull { url ->
                runCatching { CookieManager.getInstance()?.getCookie(url) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
            }
            .joinToString("; ")
        return cookies.split(";")
            .map { it.trim() }
            .filter { it.startsWith("userUP=", ignoreCase = true) }
            .map { it.substringAfter("=").trim() }
            .filter { it.isNotBlank() }
    }

    /**
     * Reads the account session token from cookies installed by the browser cookie importer.
     * Imported account cookies always win: a guest userUP left in the shared cookie store must
     * never mask them, and an expired account token falls through to re-import / guest mode.
     */
    fun userToken(): String = browserUserUpTokens()
        .filter { !isGuestToken(it) && !isExpiredToken(it) }
        .maxByOrNull { tokenExpiryMillis(it) }
        .orEmpty()

    /**
     * A guest token already held by the inbuilt browser. Guest browsing needs no login, so this
     * lets the provider keep working when the freshstart endpoint refuses to mint a new guest
     * session. Account tokens are never returned here.
     */
    internal fun browserGuestToken(): String {
        val token = browserUserUpTokens()
            .filter { isGuestToken(it) && !isExpiredToken(it) }
            .maxByOrNull { tokenExpiryMillis(it) }
            .orEmpty()
        if (token.isNotBlank()) Log.i(TAG, "browser guest token reused")
        return token
    }

    // ------------------------------------------------------------------ events

    suspend fun fetchLiveEvents(token: String): List<LiveEvent> = coroutineScope {
        val merged = LinkedHashMap<String, LiveEvent>()

        fun merge(found: List<LiveEvent>) {
            for (event in found) {
                if (!shouldKeep(event)) continue
                val key = event.url.substringBefore("?").trim()
                if (key.isBlank() || merged.containsKey(key)) continue
                merged[key] = event.copy(url = key)
            }
        }

        // The current Sports landing page is also what the website shows. Live fixtures only
        // appear there while they are running; the old editorial "live-now" tray kept stale
        // matches forever and made ended games look live.
        val sportsPageCall = async {
            runCatching { fetchSportsPageLive(token) }.getOrDefault(emptyList())
        }

        // Sports cards can be live while the general feed is empty, and the general queries
        // do not surface every fixture. Run this lookup alongside search instead of gating it.
        val sportsCall = async {
            runCatching { fetchSportsLive(token) }.getOrDefault(emptyList())
        }
        val sportsPage = sportsPageCall.await()
        merge(sportsPage)
        Log.i(TAG, "discovery sports page=${sportsPage.size} merged=${merged.size}")
        val categoryCalls = CATEGORY_SEARCH_QUERIES.map { query ->
            query to async {
                runCatching { fetchLiveFromSearch(query, token) }.getOrDefault(emptyList())
            }
        }
        for ((query, call) in categoryCalls) {
            val found = call.await()
            merge(found)
            Log.i(TAG, "discovery category[$query]=${found.size} merged=${merged.size}")
        }
        val sports = sportsCall.await()
        merge(sports)
        Log.i(TAG, "discovery sports=${sports.size} merged=${merged.size}")
        if (merged.size < MIN_EVENTS) {
            for (query in SEARCH_QUERIES) {
                val found = fetchLiveFromSearch(query, token)
                merge(found)
                Log.i(TAG, "discovery search[$query]=${found.size} merged=${merged.size}")
                if (merged.size >= MIN_EVENTS) break
            }
        }

        if (merged.isNotEmpty()) {
            eventByUrl.clear()
            merged.values.forEach { eventByUrl[it.url] = it }
        }
        merged.values.toList()
    }

    /**
     * Guest-visible live cricket cards. A guest search for "cricket" includes the current
     * match cards even when the account search does not, so the home screen can merge these
     * in without requiring a login. The raw slug scan is deliberate: a malformed card in the
     * JSON must never hide a live match.
     */
    suspend fun fetchCricketLive(token: String): List<LiveEvent> {
        val q = encodeQuery("cricket")
        val queryParams =
            "client_capabilities=" + encode(LIVE_CAPABILITIES) +
                "&drm_parameters=" + encode(LIVE_DRM) +
                "&request_features=consent_supported&lang=eng"
        val url = "$SEARCH_API?search_query=$q&slug=in&slug=explore&$queryParams"
        val result = rawCall(url, webHeaders(token, q)) ?: return emptyList()
        val raw = result.text
        if (raw.isBlank() || raw.trimStart().startsWith("<")) return emptyList()

        val events = LinkedHashMap<String, LiveEvent>()
        // Structured cards first, but never let one bad card abort the raw scan below.
        runCatching {
            val spaces = extractSpaces(JSONObject(raw)) ?: return@runCatching
            for (event in collectEvents(spaces)) {
                if (!isTrueLiveSlug(event.url)) continue
                val key = event.url.substringBefore("?").trim()
                if ("/cricket/" in key.lowercase()) events[key] = event.copy(url = key)
            }
        }.onFailure {
            Log.i(TAG, "cricket card parse failed: ${it.javaClass.simpleName}")
        }

        for (match in PAGE_SLUG_REGEX.findAll(raw)) {
            val slug = match.groupValues[1].substringBefore("?")
            if (!isTrueLiveSlug(slug) || "/cricket/" !in slug.lowercase()) continue
            val liveUrl = "$MAIN$slug"
            if (events.containsKey(liveUrl)) continue
            val start = maxOf(0, match.range.first - 3000)
            val chunk = raw.substring(start, match.range.first)
            val title = TITLE_REGEX.findAll(chunk).lastOrNull()?.groupValues?.get(1)
                ?: slug.trim('/').split('/').let { parts ->
                    parts.getOrNull(parts.lastIndex - 1)?.replace('-', ' ') ?: "Live Cricket"
                }
            val poster = IMAGE_SRC_REGEX.findAll(chunk).lastOrNull()
                ?.groupValues?.get(1)
                ?.let(::posterFromSrc)
                .orEmpty()
            events[liveUrl] = LiveEvent("LIVE CRICKET", title, liveUrl, poster)
        }
        return events.values.toList()
    }

    /** Optional display-only cards. Empty results simply omit the row. */
    suspend fun fetchUpcomingCricket(token: String): List<LiveEvent> {
        val q = encodeQuery(UPCOMING_QUERY)
        val queryParams =
            "client_capabilities=" + encode(LIVE_CAPABILITIES) +
                "&drm_parameters=" + encode(LIVE_DRM) +
                "&request_features=consent_supported&lang=eng"
        val url = "$SEARCH_API?search_query=$q&slug=in&slug=explore&$queryParams"
        val headers = webHeaders(token, q) + mapOf(
            "Referer" to "$MAIN/in/explore?search_query=$q",
            "Origin" to MAIN,
        )
        val payload = fetchJson(url, headers, label = "upcoming", client = upcomingHttp)
            ?: return emptyList()
        val spaces = extractSpaces(payload.json) ?: return emptyList()
        val found = collectUpcomingFromItems(spaces, "1")
        Log.i(TAG, "upcoming cards=${found.size}")
        return found
    }

    /**
     * Live items from the current Sports landing page. Unlike the removed "live-now" editorial
     * tray, this page is refreshed by Hotstar and stops featuring a match once it ends.
     */
    private suspend fun fetchSportsPageLive(token: String): List<LiveEvent> {
        val url = SPORTS_PAGE_API +
            "?client_capabilities=" + encode(LIVE_CAPABILITIES) +
            "&drm_parameters=" + encode(LIVE_DRM) +
            "&request_features=consent_supported" +
            "&lang=eng"
        val referer = "$MAIN/in/sports"
        val headers = if (isGuestToken(token)) {
            guestHeaders(token, tablet = false, referer = referer)
        } else {
            apiHeaders(token) + mapOf("Referer" to referer, "Origin" to MAIN)
        }
        val payload = fetchJson(url, headers, label = "sports page") ?: return emptyList()
        val spaces = extractSpaces(payload.json) ?: return emptyList()
        return collectEvents(spaces, liveOnly = true)
    }

    private suspend fun fetchJson(
        url: String,
        headers: Map<String, String>,
        label: String? = null,
        client: OkHttpClient = rawHttp,
    ): JsonPayload? {
        val endpoint = label ?: url.substringBefore("?").substringAfterLast("/")
        val result = rawCall(url, headers, client = client)
        if (result == null) {
            Log.i(TAG, "request $endpoint failed")
            return null
        }
        val code = result.code
        val text = result.text
        if (text.isBlank() || text.trimStart().startsWith("<")) {
            Log.i(TAG, "request $endpoint http=$code bytes=${text.length} unusable")
            return null
        }
        val json = runCatching { JSONObject(text) }.getOrNull()
        Log.i(TAG, "request $endpoint http=$code bytes=${text.length} json=${json != null}")
        return json?.let { JsonPayload(it, text) }
    }

    private fun extractSpaces(data: JSONObject): JSONObject? {
        val nested = data.optJSONObject("success")
            ?.optJSONObject("page")
            ?.optJSONObject("spaces")
        if (nested != null && nested.length() > 0) return nested
        return data.optJSONObject("success")?.takeIf { it.length() > 0 }
    }

    /** The editorial sports page uses a different content-type filter than search. */
    private suspend fun fetchSportsLive(token: String): List<LiveEvent> {
        val base = SPORTS_SLUGS_API +
            "?client_capabilities=" + encode(LIVE_CAPABILITIES) +
            "&drm_parameters=" + encode(LIVE_DRM) +
            "&request_features=consent_supported" +
            "&lang=eng"
        val referer = "$MAIN/in/browse/editorial/best-in-sports/6517"
        val headers = if (isGuestToken(token)) {
            guestHeaders(token, tablet = false, referer = referer)
        } else {
            apiHeaders(token) + mapOf("Referer" to referer, "Origin" to MAIN)
        }
        val payload = fetchJson(base, headers) ?: return emptyList()
        val spaces = extractSpaces(payload.json) ?: return emptyList()
        val events = LinkedHashMap<String, LiveEvent>()

        fun add(found: List<LiveEvent>): Int {
            var added = 0
            for (event in found) {
                val key = event.url.substringBefore("?").trim()
                if (key.isBlank() || events.containsKey(key)) continue
                events[key] = event.copy(url = key)
                added++
            }
            return added
        }

        add(collectEvents(spaces, liveOnly = true))

        fun moreUrl(widgetId: String, offset: Int): String =
            "/api/internal/bff/v2/pages/in/browse/editorial/best-in-sports/6517" +
                "/widgets/$widgetId/items?size=10&offset=$offset"

        val queue = ArrayList<MoreRequest>()
        for (spaceName in spaces.keys()) {
            val space = spaces.optJSONObject(spaceName) ?: continue
            val wrappers = space.optJSONArray("widget_wrappers") ?: continue
            for (i in 0 until wrappers.length()) {
                val wrapper = wrappers.optJSONObject(i) ?: continue
                val widget = wrapper.optJSONObject("widget") ?: continue
                val wData = widget.optJSONObject("data") ?: continue
                val more = firstString(wData, "more_grid_items_url")
                    .ifBlank { firstString(widget, "more_grid_items_url") }
                    .ifBlank { firstString(wrapper, "more_grid_items_url") }
                val widgetId = firstString(widget, "id", "widget_id")
                    .ifBlank { firstString(wData, "id", "widget_id") }
                val count = wData.optJSONArray("items")?.length() ?: 0
                val first = when {
                    more.isNotBlank() -> more
                    count > 0 && widgetId.isNotBlank() -> moreUrl(widgetId, count)
                    else -> ""
                }
                if (first.isNotBlank()) queue.add(MoreRequest(first, widgetId, count + 10))
            }
        }

        var pages = 0
        var index = 0
        while (index < queue.size && pages < MAX_MORE_PAGES) {
            val request = queue[index++]
            pages++
            val full = when {
                request.url.startsWith("http", ignoreCase = true) -> request.url
                request.url.startsWith("/api/internal/bff") -> "$MAIN${request.url}"
                request.url.startsWith("/") -> "$BFF_BASE${request.url}"
                else -> request.url
            }
            val moreJson = fetchJson(full, headers) ?: continue
            val payload = moreJson.json.optJSONObject("data")
                ?: moreJson.json.optJSONObject("success")
                ?: continue
            val items = payload.optJSONArray("items") ?: continue
            val added = add(collectFromItems(items, liveOnly = true))
            val next = firstString(payload, "more_grid_items_url")
            if (next.isNotBlank()) {
                queue.add(MoreRequest(next, request.widgetId, request.offset))
            } else if (request.widgetId.isNotBlank() && added > 0) {
                queue.add(
                    MoreRequest(
                        moreUrl(request.widgetId, request.offset),
                        request.widgetId,
                        request.offset + 10,
                    )
                )
            }
        }
        return events.values.toList()
    }

    /** Search is the fallback that still returns live cards when editorial pages are empty. */
    private suspend fun fetchLiveFromSearch(query: String, token: String): List<LiveEvent> {
        val q = encodeQuery(query)
        val queryParams =
            "client_capabilities=" + encode(LIVE_CAPABILITIES) +
                "&drm_parameters=" + encode(LIVE_DRM) +
                "&request_features=consent_supported&lang=eng"
        val urls = listOf(
            "$SEARCH_API?search_query=$q&slug=in&slug=explore&$queryParams",
            "$EXPLORE_API?search_query=$q&$queryParams",
        )
        val headers = webHeaders(token, q)
        val events = LinkedHashMap<String, LiveEvent>()

        for (url in urls) {
            val response = fetchJson(url, headers) ?: continue
            val data = response.json
            val spaces = extractSpaces(data)
            if (spaces != null) {
                for (event in collectEvents(spaces)) {
                    if (!isTrueLiveSlug(event.url)) continue
                    val key = event.url.substringBefore("?").trim()
                    if (key.isNotBlank() && !events.containsKey(key)) {
                        events[key] = event.copy(url = key)
                    }
                }
            }

            // Some live cards only appear as navigation actions in the raw BFF response.
            // Use the original body: JSONObject.toString() escapes `/` on Android.
            val raw = response.raw
            val matches = PAGE_SLUG_REGEX.findAll(raw).toList()
            Log.i(TAG, "search[$query] raw matches=${matches.size}")
            for (match in matches) {
                val slug = match.groupValues[1].substringBefore("?")
                if (!isTrueLiveSlug(slug)) continue
                val liveUrl = "$MAIN$slug"
                if (events.containsKey(liveUrl)) continue
                val start = maxOf(0, match.range.first - 3000)
                val chunk = raw.substring(start, match.range.first)
                val title = TITLE_REGEX.findAll(chunk).lastOrNull()?.groupValues?.get(1)
                    ?: slug.trim('/').split('/').let { parts ->
                        parts.getOrNull(parts.lastIndex - 1)
                            ?.replace('-', ' ')
                            ?: parts.lastOrNull()?.replace('-', ' ').orEmpty()
                    }
                if (title.isBlank()) continue
                val poster = IMAGE_SRC_REGEX.findAll(chunk).lastOrNull()
                    ?.groupValues?.get(1)
                    ?.let(::posterFromSrc)
                    .orEmpty()
                val line1 = when {
                    "/sports/" in slug -> "LIVE SPORTS"
                    "/news/" in slug -> "LIVE NEWS"
                    "/tv/" in slug -> "LIVE TV"
                    else -> "LIVE SHOW"
                }
                val line2 = title.replace('-', ' ').replace(Regex("\\s+"), " ").trim()
                events[liveUrl] = LiveEvent(line1, line2, liveUrl, poster)
            }
            if (events.isNotEmpty()) break
        }
        return events.values.toList()
    }

    private fun cardData(item: JSONObject): JSONObject? {
        for (cardKey in CARD_KEYS) {
            val card = item.optJSONObject(cardKey) ?: continue
            return card.optJSONObject("data") ?: card
        }
        return null
    }

    private fun contentIdFromCard(item: JSONObject): String {
        val raw = item.toString()
        Regex("\"content_id\"\\s*:\\s*\"?(\\d{5,})\"")
            .find(raw)?.groupValues?.get(1)?.let { return it }
        Regex("page_slug\"\\s*:\\s*\"[^\"]*?/(\\d{5,})")
            .find(raw)?.groupValues?.get(1)?.let { return it }
        return ""
    }

    private fun collectUpcomingFromItems(spaces: JSONObject, origin: String): List<LiveEvent> {
        val seen = HashSet<String>()
        val result = ArrayList<LiveEvent>()
        val itemKeys = listOf("items", "cards", "assets", "tray", "content", "data")
        for (spaceName in spaces.keys()) {
            val space = spaces.optJSONObject(spaceName) ?: continue
            val wrappers = space.optJSONArray("widget_wrappers") ?: continue
            for (i in 0 until wrappers.length()) {
                val wData = wrappers.optJSONObject(i)
                    ?.optJSONObject("widget")?.optJSONObject("data") ?: continue
                val candidates = ArrayList<JSONObject>()
                for (key in itemKeys) {
                    when (val value = wData.opt(key)) {
                        is JSONArray -> for (j in 0 until value.length()) {
                            value.optJSONObject(j)?.let(candidates::add)
                        }
                        is JSONObject -> for (nested in itemKeys) {
                            val array = value.optJSONArray(nested) ?: continue
                            for (j in 0 until array.length()) {
                                array.optJSONObject(j)?.let(candidates::add)
                            }
                        }
                    }
                }
                for (item in candidates) {
                    val data = cardData(item) ?: continue
                    val title = firstString(data.optJSONObject("footer"), "title")
                        .ifBlank { firstString(data, "title") }
                    val subtitle = firstString(data, "sub_title", "subtitle")
                    if (!isUpcomingCricketTitle(title, subtitle)) continue
                    val badge = firstString(
                        data.optJSONObject("badge"),
                        "badge_text", "text", "label", "badge_type",
                    )
                    if (badge.contains("LIVE", ignoreCase = true)) continue
                    val id = contentIdFromCard(item)
                        .ifBlank { Integer.toHexString(title.hashCode()) }
                    val url = upcomingUrl(origin, id)
                    if (!seen.add(url)) continue
                    result += LiveEvent(
                        subtitle.ifBlank { "UPCOMING CRICKET" },
                        title,
                        url,
                        extractLogo(item, data),
                    )
                }
            }
        }
        return result
    }

    private fun collectFromItems(
        items: JSONArray,
        liveOnly: Boolean,
        language: String? = null,
        excludeEnglish: Boolean = false,
    ): List<LiveEvent> {
        val data = JSONObject().put("items", items)
        val wrapper = JSONObject().put("widget", JSONObject().put("data", data))
        val spaces = JSONObject().put(
            "pg",
            JSONObject().put("widget_wrappers", JSONArray().put(wrapper)),
        )
        return collectEvents(spaces, liveOnly, language, excludeEnglish)
    }

    private fun collectEvents(
        spaces: JSONObject,
        liveOnly: Boolean = false,
        language: String? = null,
        excludeEnglish: Boolean = false,
    ): List<LiveEvent> {
        val seen = HashSet<String>()
        val result = ArrayList<LiveEvent>()
        val itemKeys = listOf("items", "cards", "assets", "tray", "content", "data")
        val spaceNames = spaces.keys()
        for (spaceName in spaceNames) {
            val space = spaces.optJSONObject(spaceName) ?: continue
            val wrappers = space.optJSONArray("widget_wrappers") ?: continue
            for (i in 0 until wrappers.length()) {
                val wrapper = wrappers.optJSONObject(i) ?: continue
                val wData = wrapper.optJSONObject("widget")?.optJSONObject("data") ?: continue
                val candidates = ArrayList<JSONObject>()
                for (k in itemKeys) {
                    when (val v = wData.opt(k)) {
                        is JSONArray -> for (j in 0 until v.length()) {
                            v.optJSONObject(j)?.let { candidates.add(it) }
                        }
                        is JSONObject -> for (kk in itemKeys) {
                            val sub = v.optJSONArray(kk) ?: continue
                            for (j in 0 until sub.length()) {
                                sub.optJSONObject(j)?.let { candidates.add(it) }
                            }
                        }
                    }
                }
                // Search featured cards (for example a movie's own "Thanal" header) live on
                // the widget itself, not inside an items array.
                candidates.add(wData)
                for (item in candidates) {
                    if (excludeEnglish && isEnglishCard(item)) continue
                    if (language != null && !cardLanguage(item).equals(language, ignoreCase = true)) {
                        continue
                    }
                    val event = extractEvent(item) ?: continue
                    if (event.line1.isBlank() || event.line2.isBlank() || event.url.isBlank()) continue
                    if (!event.playable) continue
                    if (liveOnly && !isLiveCandidate(item, event)) continue
                    if (!seen.add(event.url)) continue
                    result.add(event)
                }
            }
        }
        return result
    }

    // ---------------------------------------------------------- movies / series

    private fun mediaQueryParams(query: String): String =
        "client_capabilities=" + encode(CAPABILITIES) +
            "&drm_parameters=" + encode(DRM) +
            "&request_features=consent_supported&lang=eng" +
            "&search_query=" + encodeQuery(query)

    private fun toMediaItem(
        event: LiveEvent,
        forcedKind: MediaKind? = null,
        allowVideo: Boolean = false,
        includeAllSlugs: Boolean = false,
        source: String = "",
    ): MediaItem? {
        val clean = event.url.substringBefore("?").trim().trimEnd('/')
        if (clean.isBlank() || event.logo.isBlank()) return null
        if (!includeAllSlugs && (
                "/live/" in clean || "/highlights" in clean ||
                    "/news/" in clean || "/video/" in clean
            )
        ) return null
        val kind = forcedKind ?: when {
            "/movies/" in clean -> MediaKind.MOVIE
            "/shows/" in clean -> MediaKind.SERIES
            allowVideo -> MediaKind.VIDEO
            else -> return null
        }
        val title = event.line2.ifBlank { event.line1 }
            .replace(Regex("\\s+"), " ")
            .trim()
        if (title.isBlank()) return null
        val subtitle = event.line1.takeIf { it.isNotBlank() && it != title }.orEmpty()
        return MediaItem(title, clean, event.logo, kind, subtitle, source, event.landscape)
    }

    private val mediaDescriptionCache = ConcurrentHashMap<String, String>()

    private val descriptionRegex = Regex(""""description"\s*:\s*"((?:\\.|[^"\\])*)"""")

    private fun cleanDescription(raw: String): String = raw
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace(Regex("\\s+"), " ")
        .trim()

    /** Card payloads have no synopsis, so read it from the same detail BFF the site uses. */
    suspend fun fetchMediaDescription(url: String, token: String): String {
        val contentId = Regex("/in/(?:movies|shows)/[^/]+/(\\d+)").find(url)?.groupValues?.get(1)
            ?: return ""
        mediaDescriptionCache[contentId]?.let { return it }
        val query = "series"
        val headers = webHeaders(token, encodeQuery(query)) + mapOf(
            "Referer" to url.substringBefore("?").trim().trimEnd('/'),
            "Origin" to MAIN,
        )
        val payload = fetchJson(
            "$DETAIL_API?content_id=$contentId&${mediaQueryParams(query)}",
            headers,
            label = "media detail",
        ) ?: return ""
        val description = descriptionRegex.findAll(payload.raw)
            .map { match ->
                runCatching {
                    JSONObject("{\"v\":\"${match.groupValues[1]}\"}").optString("v", "")
                }.getOrDefault("")
            }
            .map(::cleanDescription)
            .firstOrNull { it.length >= 40 }
            .orEmpty()
        if (description.isNotBlank()) mediaDescriptionCache[contentId] = description
        return description
    }

    private suspend fun fetchMediaPage(
        endpoint: String,
        token: String,
        kind: MediaKind?,
        query: String,
        refererPath: String? = null,
        source: String = "",
        language: String? = HINDI_LANGUAGE,
        allowVideo: Boolean = false,
        includeAllSlugs: Boolean = false,
        followMore: Boolean = false,
        excludeEnglish: Boolean = false,
    ): List<MediaItem> {
        val path = refererPath ?: if (kind == MediaKind.MOVIE) {
            MOVIES_WEB_PATH
        } else {
            SERIES_WEB_PATH
        }
        val referer = "$MAIN$path"
        val headers = webHeaders(token, encodeQuery(query)) + mapOf(
            "Referer" to referer,
            "Origin" to MAIN,
        )
        val payload = fetchJson(
            "$endpoint?${mediaQueryParams(query)}",
            headers,
            label = "media catalog",
        ) ?: return emptyList()
        val spaces = extractSpaces(payload.json) ?: return emptyList()
        val found = LinkedHashMap<String, MediaItem>()

        fun add(events: List<LiveEvent>) {
            for (event in events) {
                val item = toMediaItem(
                    event,
                    kind,
                    allowVideo = allowVideo,
                    includeAllSlugs = includeAllSlugs,
                    source = source,
                ) ?: continue
                found.putIfAbsent(if (item.landscape) "${item.url}|wide" else item.url, item)
            }
        }

        add(collectEvents(spaces, language = language, excludeEnglish = excludeEnglish))

        // Editorial rows such as "Brand New" expose every remaining card through
        // more_grid_items_url. Follow that chain so the row is not limited to the first page.
        if (followMore) {
            val queue = ArrayList<String>()
            for (spaceName in spaces.keys()) {
                val wrappers = spaces.optJSONObject(spaceName)?.optJSONArray("widget_wrappers")
                    ?: continue
                for (i in 0 until wrappers.length()) {
                    val wData = wrappers.optJSONObject(i)
                        ?.optJSONObject("widget")
                        ?.optJSONObject("data")
                        ?: continue
                    val more = firstString(wData, "more_grid_items_url")
                        .ifBlank { firstString(wrappers.optJSONObject(i)?.optJSONObject("widget"), "more_grid_items_url") }
                    if (more.isNotBlank()) queue.add(more)
                }
            }
            var index = 0
            var pages = 0
            while (index < queue.size && pages < MAX_MORE_PAGES) {
                val request = queue[index++]
                pages++
                val full = when {
                    request.startsWith("http", ignoreCase = true) -> request
                    request.startsWith("/api/internal/bff") -> "$MAIN$request"
                    request.startsWith("/") -> "$BFF_BASE$request"
                    else -> request
                }
                val moreJson = fetchJson(full, headers, label = "media more") ?: continue
                val wrapper = moreJson.json.optJSONObject("success")?.optJSONObject("widget_wrapper")
                val widget = wrapper?.optJSONObject("widget")
                val data = moreJson.json.optJSONObject("data")
                    ?: widget?.optJSONObject("data")
                    ?: moreJson.json.optJSONObject("success")?.optJSONObject("data")
                    ?: continue
                val items = data.optJSONArray("items") ?: continue
                add(
                    collectFromItems(
                        items,
                        liveOnly = false,
                        language = language,
                        excludeEnglish = excludeEnglish,
                    ),
                )
                val next = firstString(data, "more_grid_items_url")
                    .ifBlank { firstString(widget, "more_grid_items_url") }
                if (next.isNotBlank()) queue.add(next)
            }
        }
        return found.values.toList()
    }

    /** Full catalog rows are fetched once and cached briefly; search stays live per query. */
    suspend fun fetchMediaCatalog(token: String, force: Boolean = false): List<MediaItem> {
        val now = System.currentTimeMillis()
        if (!force && mediaCatalog.isNotEmpty() && now - mediaCatalogAt < 6 * 3600_000L) {
            return mediaCatalog
        }
        val bundle: CatalogBundle = coroutineScope {
            // Every source is mixed; the slug decides whether a card is a movie or a show.
            val pageCalls = listOf(
                async {
                    runCatching {
                        fetchMediaPage(
                            MOVIES_PAGE_API,
                            token,
                            null,
                            "movie",
                            MOVIES_WEB_PATH,
                            excludeEnglish = true,
                        )
                    }.getOrDefault(emptyList())
                },
                async {
                    runCatching {
                        fetchMediaPage(
                            MOVIES_EXTRA_API,
                            token,
                            null,
                            "movie",
                            MOVIES_EXTRA_WEB_PATH,
                            excludeEnglish = true,
                        )
                    }.getOrDefault(emptyList())
                },
                async {
                    runCatching {
                        fetchMediaPage(
                            SHOWS_PAGE_API,
                            token,
                            null,
                            "series",
                            SERIES_WEB_PATH,
                            excludeEnglish = true,
                        )
                    }.getOrDefault(emptyList())
                },
                async {
                    runCatching {
                        fetchMediaPage(
                            SHOWS_EXTRA_API,
                            token,
                            null,
                            "series",
                            SHOWS_EXTRA_WEB_PATH,
                            excludeEnglish = true,
                        )
                    }.getOrDefault(emptyList())
                },
                async {
                    runCatching {
                        fetchMediaPage(
                            ORIGINALS_PAGE_API,
                            token,
                            null,
                            "original",
                            ORIGINALS_WEB_PATH,
                            excludeEnglish = true,
                        )
                    }.getOrDefault(emptyList())
                },
                async {
                    runCatching {
                        fetchMediaPage(
                            NEW_PAGE_API,
                            token,
                            null,
                            "new",
                            NEW_WEB_PATH,
                            source = NEW_SOURCE,
                            language = HINDI_LANGUAGE,
                            excludeEnglish = true,
                            allowVideo = true,
                            includeAllSlugs = true,
                            followMore = true,
                        )
                    }.getOrDefault(emptyList())
                },
            )
            // Keep the broad discovery sweep gentle on the CDN.
            val searchGate = Semaphore(6)
            val searchCalls = HINDI_CATALOG_QUERIES.map { query ->
                async {
                    searchGate.acquire()
                    try {
                        runCatching { fetchMediaSearch(query, token) }
                            .getOrDefault(emptyList())
                    } finally {
                        searchGate.release()
                    }
                }
            }
            val pages = pageCalls.awaitAll().flatten()
            val catalog = pages.filterNot { it.source == NEW_SOURCE }
            val newCards = pages.filter { it.source == NEW_SOURCE }
            val found = searchCalls.awaitAll().flatten()
            CatalogBundle(
                movies = catalog.filter { it.kind == MediaKind.MOVIE },
                series = catalog.filter { it.kind == MediaKind.SERIES },
                searched = found,
                newItems = newCards,
            )
        }
        val (movies, series, searched, newItems) = bundle
        val merged = LinkedHashMap<String, MediaItem>()
        (movies + series + searched + newItems).forEach { item ->
            // Keep both artwork variants of the same title so the vertical and wide rows can
            // each show the artwork Hotstar actually returned for them.
            merged.putIfAbsent(if (item.landscape) "${item.url}|wide" else item.url, item)
        }
        val result = merged.values.toList()
        Log.i(
            TAG,
            "media catalog movies=${movies.size} series=${series.size} " +
                "searched=${searched.size} new=${newItems.size} total=${result.size}",
        )
        if (result.isNotEmpty()) {
            mediaCatalog = result
            mediaCatalogAt = now
            rememberMedia(result)
        }
        return result
    }

    /** User-typed search over the same movie/series catalog. */
    suspend fun fetchMediaSearch(query: String, token: String): List<MediaItem> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val q = encodeQuery(trimmed)
        val headers = webHeaders(token, q) + mapOf(
            "Referer" to "$MAIN/in/explore?search_query=$q",
            "Origin" to MAIN,
        )
        val url = "$SEARCH_API?slug=in&slug=explore&${mediaQueryParams(trimmed)}"
        val payload = fetchJson(url, headers, label = "media search") ?: return emptyList()
        val spaces = extractSpaces(payload.json) ?: return emptyList()
        val found = collectEvents(spaces, language = HINDI_LANGUAGE, excludeEnglish = true)
            .filterNot { isClipUrl(it.url) }
            .mapNotNull { toMediaItem(it) }
        rememberMedia(found)
        return found
    }

    /**
     * Exact user search over Hotstar's explore endpoint. Unlike catalog discovery this keeps
     * every playable card the page returns, including sports/video results, while dropping
     * English originals. It is used by both provider search and as-you-type search.
     */
    suspend fun fetchExploreSearch(
        query: String,
        token: String,
        verifyLinks: Boolean = false,
    ): List<MediaItem> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val q = encodeQuery(trimmed)
        val headers = webHeaders(token, q) + mapOf(
            "Referer" to "$MAIN/in/explore?search_query=$q",
            "Origin" to MAIN,
        )
        val url = "$SEARCH_API?slug=in&slug=explore&${mediaQueryParams(trimmed)}"
        val payload = fetchJson(url, headers, label = "explore search") ?: return emptyList()
        val spaces = extractSpaces(payload.json) ?: return emptyList()
        val found = LinkedHashMap<String, MediaItem>()
        for (event in collectEvents(spaces, excludeEnglish = true)) {
            if (isClipUrl(event.url)) continue
            val item = toMediaItem(
                event,
                allowVideo = true,
                includeAllSlugs = true,
            ) ?: continue
            if (item.kind == MediaKind.VIDEO && "/watch" !in item.url) continue
            found.putIfAbsent(item.url, item)
        }
        val result = found.values.toList()
        rememberMedia(result)
        // A guest probe always hits the login wall for premium movies, so only verify with a
        // real account session. Guest browsing still shows the genuine explore cards.
        if (!verifyLinks || isGuestToken(token)) return result
        // Verification probes every card, so bound it: a slow CDN must not keep the search
        // open for tens of seconds. If the probe does not finish in time the cards are
        // still returned, since opening one resolves a fresh link anyway.
        return withTimeoutOrNull(8_000L) { keepPlayable(result, token) } ?: result
    }

    /** Drops cards whose watch API cannot return a link, so search never offers dead cards. */
    private suspend fun keepPlayable(
        items: List<MediaItem>,
        token: String,
    ): List<MediaItem> = coroutineScope {
        if (items.isEmpty()) return@coroutineScope emptyList()
        val gate = Semaphore(8)
        val checked = items.map { item ->
            async {
                gate.acquire()
                try {
                    val links = withTimeoutOrNull(6_000L) {
                        resolveStreams(watchUrl(item.url), token)
                    }.orEmpty()
                    item to links.isNotEmpty()
                } finally {
                    gate.release()
                }
            }
        }.awaitAll()
        val playable = checked.filter { it.second }.map { it.first }
        Log.i(
            TAG,
            "explore playable ${playable.size}/${items.size}",
        )
        playable
    }

    /** Episode cards come from the detail page; their watch slugs resolve through the same BFF. */
    suspend fun fetchSeriesEpisodes(url: String, token: String): List<MediaEpisode> {
        val contentId = Regex("/in/shows/[^/]+/(\\d+)").find(url)?.groupValues?.get(1)
            ?: return emptyList()
        val query = "series"
        val headers = webHeaders(token, encodeQuery(query)) + mapOf(
            "Referer" to "$MAIN/in/shows/$contentId",
            "Origin" to MAIN,
        )
        val payload = fetchJson(
            "$DETAIL_API?content_id=$contentId&${mediaQueryParams(query)}",
            headers,
            label = "series detail",
        ) ?: return emptyList()
        val result = ArrayList<MediaEpisode>()
        val seen = HashSet<String>()

        fun addEpisodes(raw: String) {
            for (match in MEDIA_EPISODE_SLUG_REGEX.findAll(raw)) {
                val slug = match.groupValues[1].substringBefore("?")
                val parts = slug.trim('/').split('/')
                // Show-level watch links end after the content id; episode links add an episode id.
                if (parts.size < 7 || parts.last() != "watch") continue
                val episodeUrl = "$MAIN$slug"
                if (!seen.add(episodeUrl)) continue
                val start = maxOf(0, match.range.first - 2500)
                val chunk = raw.substring(start, match.range.first)
                val title = TITLE_REGEX.findAll(chunk).lastOrNull()?.groupValues?.get(1)
                    ?.replace(Regex("\\s+"), " ")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: parts[parts.lastIndex - 2].replace('-', ' ')
                val poster = CLOUDINARY_ID_REGEX.find(
                    chunk.replace("\\/", "/"),
                )?.value?.let(::posterFromSrc).orEmpty()
                result += MediaEpisode(
                    title = title,
                    url = episodeUrl,
                    number = result.size + 1,
                    poster = poster,
                )
            }
        }

        fun absolute(request: String): String = when {
            request.startsWith("http", ignoreCase = true) -> request
            request.startsWith("/api/internal/bff") -> "$MAIN$request"
            request.startsWith("/") -> "$BFF_BASE$request"
            else -> request
        }

        addEpisodes(payload.raw)
        val spaces = extractSpaces(payload.json) ?: JSONObject()
        val queue = ArrayList<String>()
        for (spaceName in spaces.keys()) {
            val wrappers = spaces.optJSONObject(spaceName)?.optJSONArray("widget_wrappers")
                ?: continue
            for (i in 0 until wrappers.length()) {
                val wData = wrappers.optJSONObject(i)
                    ?.optJSONObject("widget")
                    ?.optJSONObject("data")
                    ?: continue
                val tabs = wData.optJSONObject("category_picker")
                    ?.optJSONObject("data")
                    ?.optJSONArray("tabs")
                    ?: continue
                for (t in 0 until tabs.length()) {
                    val tab = tabs.optJSONObject(t)
                        ?.optJSONObject("tab")
                        ?.optJSONObject("data")
                        ?: continue
                    firstString(tab, "tray_widget_url")
                        .takeIf { it.isNotBlank() }
                        ?.let(queue::add)
                }
            }
        }
        val visited = HashSet<String>()
        var pages = 0
        while (queue.isNotEmpty() && pages < MAX_EPISODE_PAGES) {
            val request = queue.removeAt(0)
            pages++
            val full = absolute(request)
            if (!visited.add(full)) continue
            val moreJson = fetchJson(full, headers, label = "series episodes") ?: continue
            addEpisodes(moreJson.raw)
            val data = moreJson.json.optJSONObject("success")
                ?.optJSONObject("widget_wrapper")
                ?.optJSONObject("widget")
                ?.optJSONObject("data")
            firstString(data, "next_tray_url")
                .takeIf { it.isNotBlank() }
                ?.let(queue::add)
        }
        Log.i(TAG, "series episodes=${result.size} pages=$pages")
        return result
    }

    private fun isTrueLiveSlug(value: String): Boolean {
        val slug = value.substringBefore("?").lowercase()
        if (slug.isBlank()) return false
        if ("/video/highlights" in slug || "/highlights/" in slug) return false
        return "/live/watch" in slug
    }

    /** Explore search mixes trailers and other short clips into movie/show results. */
    private fun isClipUrl(value: String): Boolean {
        val slug = value.substringBefore("?").lowercase()
        return CLIP_URL_REGEX.containsMatchIn(slug)
    }

    /** Keeps only genuine future fixtures: cricket context, a match, and no recap wording. */
    fun isUpcomingCricketTitle(title: String, context: String): Boolean {
        val all = "$title $context".trim()
        if (all.isBlank()) return false
        if (UPCOMING_SKIP_RE.containsMatchIn(all)) return false
        if (!title.startsWith("Upcoming", ignoreCase = true) &&
            !context.startsWith("Upcoming", ignoreCase = true)
        ) return false
        return UPCOMING_CRICKET_RE.containsMatchIn(all) && UPCOMING_MATCH_RE.containsMatchIn(all)
    }

    private fun isLiveCandidate(item: JSONObject, event: LiveEvent): Boolean {
        val url = event.url.lowercase()
        if ("/highlights" in url || "/clip" in url) return false
        if ("/live/" in url) return true
        return detectContentType(item).contains("LIVE", ignoreCase = true)
    }

    private fun detectContentType(item: JSONObject): String {
        for (cardKey in CARD_KEYS) {
            val card = item.optJSONObject(cardKey) ?: continue
            val data = card.optJSONObject("data") ?: card
            val direct = firstString(data, "content_type", "asset_type", "type", "content_sub_type")
            if (direct.isNotBlank()) return direct
            val badge = firstString(data.optJSONObject("badge"), "text", "label")
            if (badge.contains("LIVE", ignoreCase = true)) return "LIVE"
        }
        return firstString(item, "content_type", "asset_type", "type", "content_sub_type")
    }

    /** Live sports, shows and TV channels (cricket included); news channels stay out. */
    private fun shouldKeep(event: LiveEvent): Boolean {
        val line1 = event.line1.uppercase()
        val line2 = event.line2.uppercase()
        val url = event.url.lowercase()
        if ("LIVE EPISODE" in line1) return true
        if ("LIVE NEWS" in line1 || "/news/" in url) return false
        if ("NEWS18" in line2 || "CNBC" in line2 || "CNN NEWS" in line2) return false
        return true
    }

    private fun firstString(obj: JSONObject?, vararg keys: String): String {
        if (obj == null) return ""
        for (key in keys) {
            val value = obj.opt(key) ?: continue
            val text = when (value) {
                is String -> value
                is Number -> value.toString()
                else -> continue
            }.replace("'", "").trim()
            if (text.isNotBlank()) return text
        }
        return ""
    }

    /** Hotstar cards carry an explicit playable flag; cards without one stay eligible. */
    private fun cardPlayable(data: JSONObject): Boolean {
        if (!data.has("playable") && !data.has("play")) return true
        return when (val value = data.opt("playable")) {
            is Boolean -> value
            is String -> value.equals("true", ignoreCase = true)
            is JSONObject -> true
            else -> data.has("play") && !data.isNull("play")
        }
    }

    private fun extractEvent(item: JSONObject): LiveEvent? {
        fun actionSlug(holder: JSONObject?, watchOnly: Boolean): String {
            val actions = holder?.optJSONObject("actions")?.optJSONArray("on_click")
                ?: return ""
            for (i in 0 until actions.length()) {
                val action = actions.optJSONObject(i) ?: continue
                val slug = action.optJSONObject("page_navigation")
                    ?.optString("page_slug")
                    .orEmpty()
                    .ifBlank {
                        action.optJSONObject("open_page_overlay")
                            ?.optString("page_slug")
                            .orEmpty()
                    }
                if (slug.isBlank()) continue
                if (!watchOnly || "/watch" in slug) return slug
            }
            return ""
        }

        data class CardCandidate(val json: JSONObject, val landscape: Boolean)

        val candidates = ArrayList<CardCandidate>()
        for (cardKey in CARD_KEYS) {
            item.optJSONObject(cardKey)?.let { card ->
                val d = card.optJSONObject("data") ?: card
                candidates.add(
                    CardCandidate(
                        card,
                        thumbnailLandscape(card, d, cardKey.startsWith("horizontal")),
                    ),
                )
            }
        }
        // Featured search cards live on the widget itself, not inside an items array.
        candidates.add(CardCandidate(item, thumbnailLandscape(item, item, false)))

        for (candidate in candidates) {
            val d = candidate.json.optJSONObject("data") ?: candidate.json
            var line1 = firstString(d, "title_line1", "line1", "sportsSeasonName", "show_name", "series_name")
            var line2 = firstString(d, "title_line2", "line2")
            var title = ""
            for (fk in listOf("footer", "header", "body", "expanded_content_poster", "content_info")) {
                val holder = d.optJSONObject(fk) ?: continue
                title = firstString(holder, "title", "subtitle", "name")
                if (title.isBlank()) {
                    title = firstString(holder.optJSONObject("content_info"), "title", "name")
                }
                if (title.isNotBlank()) break
            }
            if (title.isBlank()) title = firstString(d, "title", "name")
            if (title.isBlank()) {
                title = d.optJSONObject("alt")?.optString("label").orEmpty()
                    .substringBefore(",")
                    .trim()
            }
            if (line1.isBlank()) line1 = firstString(item, "title_line1", "line1").ifBlank { title }
            if (line2.isBlank()) line2 = firstString(item, "title_line2", "line2").ifBlank { title }

            var slug = ""
            val contentInfo = d.optJSONObject("expanded_content_poster")?.optJSONObject("content_info")
                ?: d.optJSONObject("content_info")
                ?: d.optJSONObject("gec_masthead")?.optJSONObject("data")?.optJSONObject("content_info")
            val ctas = ArrayList<JSONObject>()
            contentInfo?.optJSONObject("primary_cta")?.let(ctas::add)
            d.optJSONObject("primary_cta")?.let(ctas::add)
            contentInfo?.optJSONObject("see_more_cta")?.let(ctas::add)
            d.optJSONObject("see_more_cta")?.let(ctas::add)
            // Prefer the primary CTA so cards point at a real /watch link, not a detail page.
            for (cta in ctas) {
                val found = actionSlug(cta, watchOnly = true)
                if (found.isNotBlank()) {
                    slug = found
                    break
                }
            }
            if (slug.isBlank()) slug = actionSlug(d, watchOnly = true)
            if (slug.isBlank()) slug = actionSlug(d, watchOnly = false)
            if (slug.isBlank()) {
                slug = d.optJSONObject("open_page_overlay")?.optString("page_slug").orEmpty()
            }
            if (slug.isBlank()) {
                slug = firstString(d, "web_url", "deeplink_url", "share_url", "slug")
            }
            if (title.isBlank() || slug.isBlank()) continue
            if (line1.isBlank()) line1 = title
            if (line2.isBlank()) line2 = title
            return LiveEvent(
                line1,
                line2,
                normalizeUrl(slug),
                extractLogo(item, d),
                playable = cardPlayable(d),
                landscape = candidate.landscape,
            )
        }

        val title = firstString(item, "title", "name", "show_name", "series_name")
        val slug = firstString(item, "web_url", "slug", "share_url", "deeplink_url")
        if (title.isBlank() || slug.isBlank()) return null
        return LiveEvent(
            title,
            title,
            normalizeUrl(slug),
            extractLogo(item, item),
            playable = cardPlayable(item),
            landscape = thumbnailLandscape(item, item, false),
        )
    }

    /** Primary title language only; available dubbed-language lists are ignored. */
    private fun cardLanguage(item: JSONObject): String {
        for (cardKey in CARD_KEYS) {
            val card = item.optJSONObject(cardKey) ?: continue
            val d = card.optJSONObject("data") ?: card
            val info = d.optJSONObject("expanded_content_poster")?.optJSONObject("content_info")
                ?: d.optJSONObject("content_info")
                ?: d.optJSONObject("gec_masthead")?.optJSONObject("data")?.optJSONObject("content_info")
            val preference = info?.optJSONObject("language_preference_info")
                ?: info?.optJSONObject("autoplay_info")?.optJSONObject("language_preference_info")
                ?: d.optJSONObject("autoplay_info")?.optJSONObject("language_preference_info")
            val code = normalizeLanguageCode(
                firstString(
                    preference,
                    "lang_code", "iso3code", "iso2code", "code", "language",
                ),
            )
            if (code.isNotBlank()) return code
            val selected = selectedLanguageCode(
                info?.optJSONObject("content_language_selector")
                    ?: d.optJSONObject("content_language_selector"),
            )
            if (selected.isNotBlank()) return selected
            val tags = info?.optJSONArray("tags")
            if (tags != null) {
                for (tagIndex in 0 until tags.length()) {
                    val tag = tags.optJSONObject(tagIndex)
                    val value = firstString(tag, "value", "label", "name")
                        .ifBlank { tags.optString(tagIndex).orEmpty() }
                    if (value.equals("Hindi", ignoreCase = true) || value.contains("हिंदी")) {
                        return HINDI_LANGUAGE
                    }
                }
            }
            val subtitle = firstString(d, "sub_title", "subtitle")
            if (subtitle.contains("Hindi", ignoreCase = true) || subtitle.contains("हिंदी")) {
                return HINDI_LANGUAGE
            }
        }
        return instrumentationLanguage(item)
    }

    private fun normalizeLanguageCode(code: String): String {
        val value = code.trim().lowercase()
        return when {
            value == "en" || value.startsWith("eng") || value.contains("english") -> "eng"
            value == "hi" || value.startsWith("hin") || value.contains("hindi") -> HINDI_LANGUAGE
            else -> value
        }
    }

    private fun selectedLanguageCode(selector: JSONObject?): String {
        val languages = selector?.optJSONArray("languages") ?: return ""
        for (i in 0 until languages.length()) {
            val entry = languages.optJSONObject(i) ?: continue
            if (!entry.optBoolean("is_selected")) continue
            val language = entry.optJSONObject("language") ?: continue
            val code = normalizeLanguageCode(
                firstString(language, "iso3code", "iso2code", "code", "language", "name"),
            )
            if (code.isNotBlank()) return code
        }
        return ""
    }

    /**
     * Hotstar's card context encodes the primary language in protobuf field 13 (`j`).
     * Field 14 (`r`) lists dubbed languages and must not mark a Hindi original as English.
     */
    private fun instrumentationLanguage(item: JSONObject): String {
        val value = item.optJSONObject("widget_commons")
            ?.optJSONObject("instrumentation")
            ?.optJSONObject("instrumentation_context_v2")
            ?.optString("value")
            .orEmpty()
        if (value.isBlank()) return ""
        val bytes = runCatching { Base64.decode(value, Base64.DEFAULT) }
            .getOrElse {
                runCatching {
                    Base64.decode(value, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                }.getOrNull()
            } ?: return ""
        for (i in 0 until bytes.size - 4) {
            if (bytes[i] != 0x6a.toByte() || bytes[i + 1] != 3.toByte()) continue
            val code = String(bytes, i + 2, 3, Charsets.US_ASCII)
            if (code.all { it in 'a'..'z' }) return normalizeLanguageCode(code)
        }
        return ""
    }

    /** True when a card is an English original, even if Hindi dubs are also available. */
    private fun isEnglishCard(item: JSONObject): Boolean {
        for (cardKey in CARD_KEYS) {
            val card = item.optJSONObject(cardKey) ?: continue
            val d = card.optJSONObject("data") ?: card
            val info = d.optJSONObject("expanded_content_poster")?.optJSONObject("content_info")
                ?: d.optJSONObject("content_info")
                ?: d.optJSONObject("gec_masthead")?.optJSONObject("data")?.optJSONObject("content_info")
            val preference = info?.optJSONObject("language_preference_info")
                ?: info?.optJSONObject("autoplay_info")?.optJSONObject("language_preference_info")
                ?: d.optJSONObject("autoplay_info")?.optJSONObject("language_preference_info")
            val code = normalizeLanguageCode(
                firstString(preference, "lang_code", "iso3code", "iso2code", "code", "language"),
            )
            if (code == "eng") return true
            val selected = selectedLanguageCode(
                info?.optJSONObject("content_language_selector")
                    ?: d.optJSONObject("content_language_selector"),
            )
            if (selected == "eng") return true
        }
        return instrumentationLanguage(item) == "eng"
    }

    private val CLOUDINARY_ID_REGEX =
        Regex("""sources/r\d+/cms/prod/\d+/[A-Za-z0-9_.-]+""")

    private val IMAGE_VALUE_KEYS = listOf(
        "src", "h", "v", "i", "poster", "thumbnail", "image_url", "poster_url",
    )
    private val DIMENSION_PARENT_KEYS = listOf(
        "image", "images", "poster", "thumbnail", "expanded_content_poster",
        "content_info", "data", "items", "cards",
    )
    private val SKIP_IMAGE_KEYS = setOf(
        "actions", "instrumentation", "instrumentation_context_v2",
        "page_url", "share_url", "deeplink_url", "web_url",
    )

    private fun imageFrom(value: Any?, depth: Int): String? {
        if (depth > 8) return null
        return when (value) {
            is String -> posterFromSrc(value).takeIf { it.isNotBlank() }
            is JSONObject -> findImage(value, depth + 1)
            is JSONArray -> {
                for (i in 0 until value.length()) {
                    val found = imageFrom(value.opt(i), depth + 1)
                    if (!found.isNullOrBlank()) return found
                }
                null
            }
            else -> null
        }
    }

    /** Finds a poster in any card shape, not just the two common image holders. */
    private fun findImage(node: JSONObject, depth: Int = 0): String? {
        if (depth > 8) return null
        for (key in IMAGE_VALUE_KEYS) {
            val found = imageFrom(node.opt(key), depth)
            if (!found.isNullOrBlank()) return found
        }
        for (key in node.keys()) {
            if (key in SKIP_IMAGE_KEYS) continue
            val found = imageFrom(node.opt(key), depth)
            if (!found.isNullOrBlank()) return found
        }
        return null
    }

    /**
     * Maps a card to the row that matches its actual thumbnail. Hotstar either declares the
     * image dimensions or encodes the shape in the Cloudinary variant suffix (`-v` / `-h`).
     */
    private fun thumbnailLandscape(
        item: JSONObject,
        data: JSONObject,
        fallback: Boolean,
    ): Boolean {
        for (cardKey in CARD_KEYS) {
            val card = item.optJSONObject(cardKey) ?: continue
            val d = card.optJSONObject("data") ?: card
            dimensionFrom(d.optJSONObject("image"))?.let { return it }
            val images = d.optJSONObject("images")
            dimensionFrom(images)?.let { return it }
            if (images != null) {
                for (key in images.keys()) {
                    dimensionFrom(images.optJSONObject(key))?.let { return it }
                }
            }
            dimensionFrom(d)?.let { return it }
            findDimension(d)?.let { return it }
        }
        dimensionFrom(item)?.let { return it }
        dimensionFrom(data)?.let { return it }
        findDimension(item)?.let { return it }
        findDimension(data)?.let { return it }
        val fileName = extractLogo(item, data).substringAfterLast('/').substringBefore('?')
        return when {
            fileName.endsWith("-v", ignoreCase = true) -> false
            fileName.endsWith("-h", ignoreCase = true) -> true
            else -> fallback
        }
    }

    private fun dimensionFrom(node: JSONObject?): Boolean? {
        val dimension = node?.optJSONObject("dimension") ?: return null
        val width = dimension.optInt("width", 0)
        val height = dimension.optInt("height", 0)
        if (width <= 0 || height <= 0 || width == height) return null
        return width > height
    }

    private fun findDimension(node: JSONObject, depth: Int = 0): Boolean? {
        if (depth > 8) return null
        for (key in DIMENSION_PARENT_KEYS) {
            when (val value = node.opt(key)) {
                is JSONObject -> {
                    dimensionFrom(value)?.let { return it }
                    findDimension(value, depth + 1)?.let { return it }
                }
                is JSONArray -> {
                    for (i in 0 until value.length()) {
                        val child = value.optJSONObject(i) ?: continue
                        dimensionFrom(child)?.let { return it }
                        findDimension(child, depth + 1)?.let { return it }
                    }
                }
            }
        }
        return null
    }

    private fun extractLogo(item: JSONObject, data: JSONObject): String {
        for (cardKey in CARD_KEYS) {
            val card = item.optJSONObject(cardKey) ?: continue
            val d = card.optJSONObject("data") ?: card
            val src = d.optJSONObject("image")?.optString("src").orEmpty()
            if (src.contains("cms/prod")) return posterFromSrc(src)
            val h = d.optJSONObject("images")?.optString("h").orEmpty()
            if (h.isNotBlank()) return posterFromSrc(h)
            val found = findImage(d)
            if (!found.isNullOrBlank()) return found
        }
        findImage(item)?.let { return it }
        // Android's JSONObject escapes slashes, so normalize before the fallback scan.
        val raw = data.toString().replace("\\/", "/")
        return CLOUDINARY_ID_REGEX.find(raw)?.value?.let(::posterFromSrc).orEmpty()
    }

    /** BFF image paths are Cloudinary public IDs; keep their original variant suffix. */
    private fun posterFromSrc(src: String): String {
        val trimmed = src.trim()
        if (trimmed.isBlank()) return ""
        if (trimmed.startsWith("http", ignoreCase = true)) {
            if (!trimmed.contains("hotstar.com", ignoreCase = true)) return ""
            val marker = "/image/upload/"
            val index = trimmed.indexOf(marker, ignoreCase = true)
            if (index < 0) return ""
            val afterUpload = trimmed.substring(index + marker.length)
            val publicId = afterUpload.substringAfter("sources/", "")
                .substringBefore("?")
                .trim('/')
            return if (publicId.isBlank()) "" else "$IMAGE_BASE/sources/$publicId"
        }
        val path = trimmed.trimStart('/')
        return if (path.startsWith("sources/")) "$IMAGE_BASE/$path" else ""
    }

    private fun normalizeUrl(slug: String): String = when {
        slug.startsWith("http", ignoreCase = true) -> slug
        slug.startsWith("/") -> "$MAIN$slug"
        else -> "$MAIN/in/$slug"
    }

    // ------------------------------------------------------------------ streams

    /** Session profile never stores the token itself, only a disposable fingerprint. */
    private fun sessionProfile(token: String): String {
        val kind = if (isGuestToken(token)) "guest" else "account"
        return "$kind:${Integer.toHexString(token.hashCode())}"
    }

    /** Cold plays have no reusable signed link and need the forced fresh path. */
    fun hasCached(url: String, token: String): Boolean {
        val slug = extractSlugPath(url) ?: return false
        val profile = sessionProfile(token)
        val languageProfile = LANGUAGES.take(3).joinToString(",") { it.first }
        return LiveLinkCache.has(
            LiveLinkCache.key(slug, extractStreamType(url), profile, languageProfile),
        )
    }

    /** Resolve fresh, playable links for one event. Called on every renewal. */
    suspend fun resolveStreams(
        url: String,
        token: String,
        forceRefresh: Boolean = false,
    ): List<ExtractorLink> = coroutineScope {
        val slug = extractSlugPath(url) ?: run {
            Log.i(TAG, "resolve failed: no slug from ${url.take(160)}")
            return@coroutineScope emptyList()
        }
        val started = System.currentTimeMillis()
        val streamType = extractStreamType(url)
        val session = sessionProfile(token)
        val languageProfile = LANGUAGES.take(3).joinToString(",") { it.first }
        val cacheKey = LiveLinkCache.key(slug, streamType, session, languageProfile)

        if (forceRefresh) {
            LiveLinkCache.invalidate(slug)
        } else {
            val cached = LiveLinkCache.get(cacheKey)
            if (!cached.isNullOrEmpty()) {
                val links = ArrayList<ExtractorLink>(cached.size)
                for (item in cached) links.add(rebuildLink(item))
                val cacheProbe = verifyLinks(links)
                if (cacheProbe.first.isNotEmpty() || cacheProbe.second == 0) {
                    val usable = if (cacheProbe.first.isNotEmpty()) cacheProbe.first else links
                    LiveTelemetry.record(
                        "resolve",
                        "path=cache",
                        "links=${usable.size}",
                        "rejected=${cacheProbe.second}",
                        "ms=${LiveTelemetry.elapsed(started)}",
                    )
                    return@coroutineScope usable
                }
                // Cached signature was rejected; drop it and resolve a fresh one below.
                LiveLinkCache.invalidate(slug)
            }
        }

        // Fast path: preferred languages and identities race within a short settle window.
        // Signed answers are collected instead of accepting the first arrival blindly.
        val seenNames = ConcurrentHashMap.newKeySet<String>()
        val resolved = ArrayList<StreamResult>()
        val fast = fastStreams(slug, streamType, token)
        for (result in fast) {
            if (seenNames.add(result.lang)) resolved.add(result)
        }

        var path = if (fast.isNotEmpty()) "fast" else "fallback"
        val built = ArrayList<Pair<StreamResult, ExtractorLink>>()
        for (result in resolved) {
            if (built.size >= 2) break
            val link = buildLink(result) ?: continue
            built.add(result to link)
        }
        var probe = verifyLinks(built.map { it.second })
        var verified = probe.first
        var rejected = probe.second

        // Escalate only when no candidate answers a metadata probe. The original limited sweep
        // keeps request volume low while giving the verified path another chance.
        if (verified.isEmpty()) {
            for ((code, fallbackLang) in LANGUAGES.take(3)) {
                if (built.size >= 4) break
                val found = runCatching {
                    fetchLangStream(slug, code, fallbackLang, streamType, token)
                }.getOrNull() ?: continue
                if (!seenNames.add(found.lang)) continue
                val link = buildLink(found) ?: continue
                built.add(found to link)
            }
            path = "escalated"
            probe = verifyLinks(built.map { it.second })
            verified = probe.first
            rejected = probe.second
        }

        val verifiedSet = verified.toHashSet()
        val signedLinks = built.filter { it.first.signed }.map { it.second }.toHashSet()
        val allLinks = built.map { it.second }
        // Auth/expiry failures must not be handed to the player as an unverified fallback:
        // that is what surfaces as a bad-HTTP-status playback error. Rate limits, server errors
        // and range-only failures are harmless, so those links can still be tried.
        val links = allLinks.filter { it in verifiedSet }
            .ifEmpty { if (rejected > 0) emptyList<ExtractorLink>() else allLinks.take(2) }
            .take(2)
        val cacheable = links.filter { it in verifiedSet && it in signedLinks }
            .mapNotNull { link ->
                val result = built.firstOrNull { it.second === link }?.first ?: return@mapNotNull null
                LiveLinkCache.CachedLink(
                    name = link.name,
                    url = link.url,
                    type = link.type,
                    drm = result.drm,
                )
            }
        LiveLinkCache.put(cacheKey, cacheable, LiveLinkCache.SIGNED_TTL_MS)
        LiveTelemetry.record(
            "resolve",
            "path=$path",
            "links=${links.size}",
            "verified=${verified.size}",
            "rejected=$rejected",
            "ms=${LiveTelemetry.elapsed(started)}",
        )
        links
    }

    private suspend fun fastStreams(
        slug: String,
        streamType: String,
        token: String,
    ): List<StreamResult> = coroutineScope {
        val identities = listOf("web", "api")
        // Every watch call can register as a playback session. An account must never have two
        // of them open at the same moment, so its languages are tried one after another. Only a
        // signed answer ends the search; an unsigned one falls through to the next language.
        if (!isGuestToken(token)) {
            val results = ArrayList<StreamResult>(2)
            for ((code, fallbackLang) in LANGUAGES.take(2)) {
                val result = runCatching {
                    fetchLangStream(slug, code, fallbackLang, streamType, token, identities)
                }.getOrNull() ?: continue
                if (!result.signed) continue
                if (results.none { it.lang == result.lang }) results.add(result)
                break
            }
            return@coroutineScope results
        }

        val attempts = Channel<StreamResult>(Channel.UNLIMITED)
        val jobs = LANGUAGES.take(2).map { (code, fallbackLang) ->
            launch {
                val result = runCatching {
                    fetchLangStream(slug, code, fallbackLang, streamType, token, identities)
                }.getOrNull()
                if (result?.signed == true) runCatching { attempts.send(result) }
            }
        }
        launch {
            jobs.joinAll()
            attempts.close()
        }
        val results = ArrayList<StreamResult>()
        val first = runCatching {
            withTimeoutOrNull(1_200L) { attempts.receive() }
        }.getOrNull() ?: return@coroutineScope results.also {
            jobs.forEach { it.cancel() }
            attempts.close()
        }
        if (results.none { it.lang == first.lang }) results.add(first)
        val deadline = System.currentTimeMillis() + 300L
        while (results.size < 2) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val next = runCatching {
                withTimeoutOrNull(remaining) { attempts.receive() }
            }.getOrNull() ?: break
            if (results.none { it.lang == next.lang }) results.add(next)
        }
        jobs.forEach { it.cancel() }
        attempts.close()
        results
    }

    private enum class LinkProbe { OK, SOFT, REJECTED }

    private data class PlaylistProbe(
        val status: Int?,
        val ready: Boolean,
        val authInvalid: Boolean,
    )

    private val AUTH_INVALID_STATUSES = setOf(401, 403)
    private val WARMUP_DELAYS_MS = longArrayOf(150L, 300L, 600L, 1_000L)
    private const val READINESS_WINDOW_MS = 4_500L
    private const val PLAIN_PROBE_BYTES = 16 * 1024

    /**
     * Silent pre-play check. A fresh signed link can be valid before the CDN has published its
     * manifest, so a status-only answer is not enough: the small body prefix must look like the
     * playlist the player expects.
     */
    private suspend fun verifyLinks(
        links: List<ExtractorLink>,
    ): Pair<List<ExtractorLink>, Int> = coroutineScope {
        if (links.isEmpty()) return@coroutineScope emptyList<ExtractorLink>() to 0
        val started = System.currentTimeMillis()
        val checked = links.map { link -> async { link to verifyLink(link) } }.awaitAll()
        // A rate-limited or not-yet-published link is not proof that the signature is dead. Keep
        // those links usable; only a repeated, clearly auth-invalid answer is rejected.
        val ok = checked.filter { it.second != LinkProbe.REJECTED }.map { it.first }
        val soft = checked.count { it.second == LinkProbe.SOFT }
        val rejected = checked.count { it.second == LinkProbe.REJECTED }
        LiveTelemetry.record(
            "verify",
            "checked=${links.size}",
            "ok=${ok.size}",
            "soft=$soft",
            "rejected=$rejected",
            "ms=${LiveTelemetry.elapsed(started)}",
        )
        ok to rejected
    }

    private suspend fun probePlaylist(link: ExtractorLink, ranged: Boolean): PlaylistProbe =
        withContext(Dispatchers.IO) {
            runCatching {
                val headers = playbackHeaders(link.url).toMutableMap()
                if (ranged) headers["Range"] = "bytes=0-${PLAIN_PROBE_BYTES - 1}"
                val request = Request.Builder()
                    .url(link.url)
                    .headers(headers.toHeaders())
                    .get()
                    .build()
                verifyHttp.newCall(request).execute().use { response ->
                    val prefix = runCatching {
                        val buffer = Buffer()
                        response.body?.source()?.read(buffer, PLAIN_PROBE_BYTES.toLong())
                        buffer.readUtf8()
                    }.getOrDefault("")
                    val status = response.code
                    // A successful master response mints the signed CDN cookies. Save them now,
                    // otherwise the player's first variant request sees a different cookie jar
                    // and fails before the reactive renewal can warm it.
                    val setCookies = response.headers.values("Set-Cookie")
                    val jarCookie = if (status in 200..299 && setCookies.isNotEmpty()) {
                        persistProbeCookies(link.url, setCookies)
                    } else null
                    mergeProbeCookie(findHeader(link.headers, "Cookie"), jarCookie)?.let { merged ->
                        val key = link.headers.keys.firstOrNull { it.equals("Cookie", true) }
                            ?: "Cookie"
                        link.headers = link.headers + (key to merged)
                    }
                    PlaylistProbe(
                        status = status,
                        ready = status in 200..299 && isPlaylistBody(link.type, prefix),
                        authInvalid = status in AUTH_INVALID_STATUSES && looksAuthInvalid(prefix),
                    )
                }
            }.getOrElse { PlaylistProbe(null, false, false) }
        }

    private suspend fun persistProbeCookies(url: String, cookies: List<String>): String? =
        withContext(Dispatchers.Main) {
            runCatching {
                val jar = CookieManager.getInstance()
                jar.setAcceptCookie(true)
                cookies.forEach { jar.setCookie(url, it) }
                jar.flush()
                jar.getCookie(url)
            }.getOrNull()
        }

    private fun findHeader(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    /** Merges by cookie name so the probe's fresh value wins without sending a pair twice. */
    private fun mergeProbeCookie(existing: String?, fresh: String?): String? {
        val result = LinkedHashMap<String, String>()
        fun add(raw: String?) {
            raw?.split(';')?.forEach { part ->
                val cookie = part.trim()
                if (cookie.isEmpty()) return@forEach
                val name = cookie.substringBefore('=').trim()
                if (name.isNotEmpty()) result[name] = cookie
            }
        }
        add(existing)
        add(fresh)
        return result.values.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /** Accepts only a manifest body, not a 200 HTML/error page from an edge cache. */
    private fun isPlaylistBody(type: ExtractorLinkType, body: String): Boolean {
        val head = body.take(PLAIN_PROBE_BYTES)
        return when (type) {
            ExtractorLinkType.M3U8 ->
                head.contains("#EXTM3U", ignoreCase = true) &&
                    (head.contains("#EXT-X-STREAM-INF", ignoreCase = true) ||
                        head.contains("#EXTINF", ignoreCase = true))

            ExtractorLinkType.DASH ->
                head.contains("<MPD", ignoreCase = true) &&
                    (head.contains("AdaptationSet", ignoreCase = true) ||
                        head.contains("Representation", ignoreCase = true))

            else -> true
        }
    }

    /** Detects a definitive auth/expiry answer without ever logging the body or signed URL. */
    private fun looksAuthInvalid(body: String): Boolean {
        val text = body.take(PLAIN_PROBE_BYTES).lowercase()
        val strong = listOf(
            "signature expired",
            "signature not valid",
            "invalid signature",
            "token expired",
            "invalid token",
            "unauthorized",
            "not authorized",
        )
        val generic = listOf("access denied", "forbidden")
        val qualified = listOf("signature", "token", "expired", "author", "credential")
        return strong.any { text.contains(it) } ||
            (generic.any { text.contains(it) } && qualified.any { text.contains(it) })
    }

    private suspend fun verifyLink(link: ExtractorLink): LinkProbe =
        withTimeoutOrNull(READINESS_WINDOW_MS) { verifyLinkWithWarmup(link) } ?: LinkProbe.SOFT

    /**
     * Ranged GET keeps strict CDNs happy; the plain retry confirms the manifest is really ready.
     * 401/403/404/410/429/5xx are retried briefly because a just-signed link can be published a
     * moment later. Only a repeated clearly auth-invalid answer is rejected before playback.
     */
    private suspend fun verifyLinkWithWarmup(link: ExtractorLink): LinkProbe {
        val initial = probePlaylist(link, ranged = true)
        if (initial.ready) return LinkProbe.OK

        var latest = probePlaylist(link, ranged = false)
        if (latest.ready) return LinkProbe.OK
        for (delayMs in WARMUP_DELAYS_MS) {
            delay(delayMs)
            latest = probePlaylist(link, ranged = false)
            if (latest.ready) return LinkProbe.OK
        }
        return if (latest.status != null && latest.status in AUTH_INVALID_STATUSES &&
            latest.authInvalid
        ) {
            LinkProbe.REJECTED
        } else {
            LinkProbe.SOFT
        }
    }

    private suspend fun buildLink(resolved: StreamResult): ExtractorLink? = runCatching {
        var stream = resolved.stream
        val host = runCatching { URI(stream).host.orEmpty() }.getOrDefault("")
        if (host.contains("live-cf.cdn.hotstar.com") || host.contains("ssai") ||
            Regex("""live\d+m?p?-""").containsMatchIn(host)
        ) {
            stream = rewriteCdnToLiveHost(stream)
        }
        stream = embedHdntl(stream)
        val type = if (stream.substringBefore("?").contains(".mpd", ignoreCase = true)) {
            ExtractorLinkType.DASH
        } else {
            ExtractorLinkType.M3U8
        }
        buildLinkFrom(resolved.lang, stream, type, resolved.drm)
    }.getOrNull()

    private suspend fun buildLinkFrom(
        name: String,
        stream: String,
        type: ExtractorLinkType,
        drm: StreamDrm?,
    ): ExtractorLink {
        val headers = playbackHeaders(stream)
        val keyParts = drm?.key?.split(':', limit = 2)?.map { it.trim().removePrefix("0x") }
        val clearKey = if (keyParts?.size == 2) {
            runCatching { hexToBase64Url(keyParts[0]) to hexToBase64Url(keyParts[1]) }.getOrNull()
        } else null
        val license = drm?.licenseUrl?.takeIf { it.startsWith("http", ignoreCase = true) }

        return when {
            clearKey != null -> newDrmExtractorLink(
                source = SOURCE,
                name = name,
                url = stream,
                type = type,
                uuid = CLEARKEY_DRM_UUID,
            ) {
                referer = PLAYBACK_REFERER
                quality = Qualities.Unknown.value
                this.headers = headers
                kid = clearKey.first
                key = clearKey.second
                kty = "oct"
            }

            license != null -> newDrmExtractorLink(
                source = SOURCE,
                name = name,
                url = stream,
                type = type,
                uuid = when (drm.scheme) {
                    LiveDrmScheme.PLAYREADY -> PLAYREADY_DRM_UUID
                    else -> WIDEVINE_DRM_UUID
                },
            ) {
                referer = PLAYBACK_REFERER
                quality = Qualities.Unknown.value
                this.headers = headers
                licenseUrl = license
                keyRequestParameters = HashMap(headers + drm.licenseHeaders)
            }

            else -> newExtractorLink(SOURCE, name, stream, type) {
                referer = PLAYBACK_REFERER
                quality = Qualities.Unknown.value
                this.headers = headers
            }
        }
    }

    private fun hexToBase64Url(value: String): String {
        require(value.length % 2 == 0 && value.isNotBlank())
        val bytes = ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
        return Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
    }

    private suspend fun rebuildLink(cached: LiveLinkCache.CachedLink): ExtractorLink =
        buildLinkFrom(cached.name, cached.url, cached.type, cached.drm)

    private fun buildApiUrl(
        slug: String,
        lang: String,
        capabilities: String = LIVE_CAPABILITIES,
        drm: String = LIVE_DRM,
    ): String =
        String.format(API_TEMPLATE, slug) +
            "?search_query=live" +
            "&client_capabilities=" + encode(capabilities) +
            "&drm_parameters=" + encode(drm) +
            "&request_features=consent_supported" +
            "&lang=" + encode(lang)

    private fun watchHeaders(token: String, slug: String, web: Boolean = false): Map<String, String> {
        val headers = if (web) webHeaders(token, "live") else apiHeaders(token)
        return headers + mapOf(
            "Referer" to "$MAIN/$slug",
            "Origin" to MAIN,
        )
    }

    enum class LiveDrmScheme {
        WIDEVINE,
        PLAYREADY,
        CLEARKEY,
    }

    data class StreamDrm(
        val scheme: LiveDrmScheme,
        val licenseUrl: String? = null,
        /** ClearKey material in `kid:key` form. */
        val key: String? = null,
        val licenseHeaders: Map<String, String> = emptyMap(),
    )

    private data class StreamAsset(
        val url: String,
        val drm: StreamDrm? = null,
    )

    private data class StreamResult(
        val lang: String,
        val stream: String,
        val signed: Boolean = false,
        val drm: StreamDrm? = null,
    )

    private data class IdentityAttempt(
        val label: String,
        val result: StreamResult?,
        val signed: Boolean,
        val loginWall: Boolean,
    )

    /**
     * One watch request under one client identity. Kept separate so the signed-in path can run
     * identities strictly one after another while the guest path still races them.
     */
    private suspend fun attemptIdentity(
        label: String,
        slug: String,
        code: String,
        fallbackLang: String,
        streamType: String,
        token: String,
        liveUrl: String,
        broadUrl: String,
        referer: String,
    ): IdentityAttempt = runCatching {
        val (url, headers) = when (label) {
            "web" -> liveUrl to watchHeaders(token, slug, web = true)
            "phone" -> liveUrl to guestHeaders(token, tablet = false, referer = referer)
            "tablet" -> liveUrl to guestHeaders(token, tablet = true, referer = referer)
            "broad" -> broadUrl to watchHeaders(token, slug)
            else -> liveUrl to watchHeaders(token, slug)
        }
        val payload = fetchJson(url, headers, "watch[$code] $label")
        // A guest watch response can contain both a "Login to watch" upsell widget and a
        // playable 10-minute preview stream. Parse the stream first; the upsell text alone
        // must never discard a preview that the player can actually use.
        val loginWall = payload != null && "Login to watch" in payload.raw
        val config = payload?.json?.let(::findPlayerConfig)
        val fields = config?.length() ?: 0
        Log.i(TAG, "watch[$code] $label configFields=$fields")
        var asset =
            config?.takeIf { it.length() > 0 }?.let { extractBestStream(it, streamType) }
        if (asset == null && payload != null) {
            findContentUrlAnywhere(payload.json)?.let { contentUrl ->
                asset = StreamAsset(contentUrl)
                Log.i(TAG, "watch[$code] $label stream via recursive fallback")
            }
        }
        val drm = asset?.drm
            ?: config?.let(::extractDrm)
            ?: payload?.json?.let(::extractDrm)
        val stream = asset?.url
        val preview = stream?.substringBefore("?")?.take(180).orEmpty()
        Log.i(TAG, "watch[$code] $label stream=${preview.ifBlank { "none" }}")
        if (stream == null) {
            if (loginWall) {
                Log.i(TAG, "watch[$code] $label login-wall: account cookies required")
                IdentityAttempt(label, null, false, true)
            } else {
                IdentityAttempt(label, null, false, false)
            }
        } else {
            val lang = langFromStreamUrl(stream, config ?: JSONObject(), fallbackLang)
            val signed = hasSignedQuery(stream)
            Log.i(TAG, "watch[$code] $label lang=$lang signed=$signed preview=$loginWall")
            if (!signed) {
                Log.i(TAG, "watch[$code] $label unsigned stream, keeping as fallback")
            }
            IdentityAttempt(
                label,
                StreamResult(lang, stream, signed, drm),
                signed,
                false,
            )
        }
    }.getOrElse { IdentityAttempt(label, null, false, false) }

    private suspend fun fetchLangStream(
        slug: String,
        code: String,
        fallbackLang: String,
        streamType: String,
        token: String,
        identities: List<String>? = null,
    ): StreamResult? = coroutineScope {
        Log.i(TAG, "watch[$code] start slug=${slug.takeLast(80)}")
        val liveUrl = buildApiUrl(slug, code)
        val broadUrl = buildApiUrl(slug, code, CAPABILITIES, DRM)
        val referer = "$MAIN/$slug"
        val guest = isGuestToken(token)
        // Prefer the most reliable identity first. Guests have no account to protect, so they
        // can still run the list together; an account session must not.
        val ordered = identities ?: if (guest) {
            listOf("web", "phone", "tablet", "api", "broad")
        } else {
            listOf("web", "api", "broad", "phone", "tablet")
        }

        // A signed-in account must look like one normal client. Firing web + TV + phone + tablet
        // at the same instant reads as account sharing to the anti-abuse system. Use the browser
        // identity first (the login itself comes from the inbuilt browser) and fall through one
        // identity at a time only when it produces nothing playable.
        if (!guest) {
            var unsignedFallback: StreamResult? = null
            var loginWall = false
            for (label in ordered) {
                val attempt = attemptIdentity(
                    label, slug, code, fallbackLang, streamType, token,
                    liveUrl, broadUrl, referer,
                )
                if (attempt.loginWall) {
                    loginWall = true
                    continue
                }
                if (attempt.signed) return@coroutineScope attempt.result
                if (unsignedFallback == null) unsignedFallback = attempt.result
            }
            return@coroutineScope if (unsignedFallback == null && loginWall) null else unsignedFallback
        }

        val attempts = Channel<IdentityAttempt>(Channel.UNLIMITED)
        val jobs = ordered.map { label ->
            launch {
                val attempt = attemptIdentity(
                    label, slug, code, fallbackLang, streamType, token,
                    liveUrl, broadUrl, referer,
                )
                runCatching {
                    if (!attempts.isClosedForSend) attempts.send(attempt)
                }
            }
        }

        var unsignedFallback: StreamResult? = null
        var loginWall = false
        repeat(jobs.size) {
            val attempt = attempts.receive()
            if (attempt.loginWall) {
                // One identity can report a login wall while another still has a stream.
                loginWall = true
                return@repeat
            }
            if (attempt.signed) {
                jobs.forEach { it.cancel() }
                attempts.close()
                return@coroutineScope attempt.result
            }
            if (unsignedFallback == null) unsignedFallback = attempt.result
        }
        attempts.close()
        if (unsignedFallback == null && loginWall) null else unsignedFallback
    }

    private fun findPlayerConfig(data: JSONObject): JSONObject? {
        val spaces = extractSpaces(data) ?: return null
        for (spaceName in spaces.keys()) {
            val wrappers = spaces.optJSONObject(spaceName)?.optJSONArray("widget_wrappers")
                ?: continue
            for (i in 0 until wrappers.length()) {
                val config = wrappers.optJSONObject(i)
                    ?.optJSONObject("widget")
                    ?.optJSONObject("data")
                    ?.optJSONObject("player_config")
                if (config != null) return config
            }
        }
        return null
    }

    /** Last-resort scan for any playable HLS/DASH URL when player_config moved in the BFF. */
    private fun findContentUrlAnywhere(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                for (key in node.keys()) {
                    if (key.equals("content_url", ignoreCase = true)) {
                        val value = node.optString(key).orEmpty()
                        if (value.contains(".m3u8") || value.contains(".mpd")) return value
                    }
                    findContentUrlAnywhere(node.opt(key))?.let { return it }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    findContentUrlAnywhere(node.opt(i))?.let { return it }
                }
            }
        }
        return null
    }

    private fun extractBestStream(playerConfig: JSONObject, streamType: String): StreamAsset? {
        val assets = ArrayList<JSONObject>()
        for (key in listOf("media_asset", "media_asset_v2", "media_assets")) {
            when (val a = playerConfig.opt(key)) {
                is JSONObject -> assets.add(a)
                is JSONArray -> for (i in 0 until a.length()) {
                    a.optJSONObject(i)?.let { assets.add(it) }
                }
            }
        }
        for (asset in assets) {
            // Account sessions get fallback/primary; guest sessions only get the free preview
            // asset on eligible matches. Renewal re-fetches a fresh preview before it ends.
            for (key in listOf("fallback", "primary", "preview")) {
                val holder = asset.optJSONObject(key) ?: continue
                val url = holder.optString("content_url").orEmpty()
                if (url.isBlank() || (!url.contains(".m3u8") && !url.contains(".mpd"))) continue
                val drm = extractDrm(holder) ?: extractDrm(playerConfig)
                val base = url.substringBefore("?")
                val selected = if (base.contains(".mpd", ignoreCase = true)) {
                    url
                } else if (streamType in setOf("LIVE TV", "MOVIE", "TV SHOW")) {
                    url
                } else if (streamType == "REPLAY") {
                    val query = url.substringAfter("?", "")
                    val replay = base.substringBeforeLast("/") + "/index_7.m3u8"
                    if (query.isBlank()) replay else "$replay?$query"
                } else url
                return StreamAsset(selected, drm)
            }
        }
        return null
    }

    /** Finds the smallest JSON object that actually declares DRM metadata. */
    private fun findDrmHolder(node: Any?): JSONObject? {
        when (node) {
            is JSONObject -> {
                for (key in node.keys()) {
                    if (!drmHolderKeys.any { key.equals(it, ignoreCase = true) }) continue
                    when (val value = node.opt(key)) {
                        is JSONObject -> return value
                        is String -> if (value.isNotBlank()) return node
                    }
                }
                for (key in node.keys()) {
                    findDrmHolder(node.opt(key))?.let { return it }
                }
            }

            is JSONArray -> for (i in 0 until node.length()) {
                findDrmHolder(node.opt(i))?.let { return it }
            }
        }
        return null
    }

    private fun extractDrm(node: Any?): StreamDrm? {
        val holder = findDrmHolder(node) ?: return null
        val license = listOf(
            "license_url", "licenseUrl", "license_server_url", "licenseServerUrl",
            "license_endpoint", "licenseEndpoint", "key_url", "keyUrl",
        ).mapNotNull { holder.optString(it).takeIf { value -> value.isNotBlank() } }
            .firstOrNull { it.startsWith("http", ignoreCase = true) }
        val key = listOf("drm_key", "drmKey", "clearkey", "clear_key", "key")
            .mapNotNull { holder.optString(it).takeIf { value -> value.isNotBlank() } }
            .firstOrNull { it.contains(':') }
        val text = holder.toString().lowercase()
        val scheme = when {
            key != null && !text.contains("widevine") && !text.contains("playready") -> {
                LiveDrmScheme.CLEARKEY
            }
            text.contains("playready") -> LiveDrmScheme.PLAYREADY
            text.contains("widevine") -> LiveDrmScheme.WIDEVINE
            text.contains("clearkey") -> LiveDrmScheme.CLEARKEY
            key != null -> LiveDrmScheme.CLEARKEY
            license != null -> LiveDrmScheme.WIDEVINE
            else -> null
        } ?: return null
        val headers = (holder.optJSONObject("license_headers") ?: holder.optJSONObject("headers"))
            ?.let { json ->
                buildMap {
                    for (name in json.keys()) {
                        json.optString(name).takeIf { it.isNotBlank() }?.let { put(name, it) }
                    }
                }
            } ?: emptyMap()
        return StreamDrm(scheme, license, key, headers)
    }

    private val drmHolderKeys = listOf(
        "drm", "drm_info", "drmInfo", "drm_config", "drmConfig", "drm_parameters",
        "protection", "protection_info", "widevine", "playready", "clearkey", "clear_key",
        "license", "license_url", "licenseUrl", "license_server_url", "licenseServerUrl",
        "key_url", "keyUrl", "drm_key", "drmKey",
    )

    private fun langFromStreamUrl(
        url: String,
        playerConfig: JSONObject,
        fallback: String,
    ): String {
        val path = url.substringBefore("?").lowercase()
        val segments = path.split("/").toHashSet()
        for ((code, name) in LANGUAGES) {
            if (segments.contains(code)) return name
            if (path.contains("-$code") || path.contains("/$code/")) return name
        }
        val tags = playerConfig.optString("playback_tags").lowercase()
        for (tag in tags.split(";")) {
            val trimmed = tag.trim()
            if (!trimmed.startsWith("language:")) continue
            val detected = trimmed.substringAfter(":").trim()
            LANGUAGES.firstOrNull { it.first == detected || it.first == detected.take(3) }
                ?.let { return it.second }
        }
        return fallback
    }

    private fun extractStreamType(url: String): String {
        val u = url.lowercase()
        return when {
            "replay" in u -> "REPLAY"
            "highlights" in u -> "HIGHLIGHTS"
            "clips" in u -> "CLIP"
            "/movies/" in u -> "MOVIE"
            "/sports/" in u && "/video/live/" in u -> "LIVE TV"
            "/tv/" in u && "live" in u -> "LIVE TV"
            "/shows/" in u -> "TV SHOW"
            else -> "STREAM"
        }
    }

    fun extractSlugPath(url: String): String? {
        val trimmed = url.substringBefore("?").trim()
        val path = if (trimmed.contains("://")) {
            runCatching { URI(trimmed).path.orEmpty() }.getOrDefault(trimmed)
        } else {
            trimmed
        }
        val segments = path.split("/").filter { it.isNotBlank() }.toMutableList()
        if (segments.firstOrNull() == "in") segments.removeAt(0)
        if (segments.lastOrNull() == "watch") segments.removeAt(segments.lastIndex)
        return if (segments.isEmpty()) null else segments.joinToString("/")
    }

    // --------------------------------------------------------------- token / cdn

    /** True when the URL already carries a CDN signature that can be played directly. */
    private fun hasSignedQuery(url: String): Boolean {
        val query = url.substringBefore("|").substringAfter("?", "")
        return listOf("hdnea=", "hdntl=", "expires=", "signature=", "key-pair-id=")
            .any { query.contains(it, ignoreCase = true) }
    }

    private fun extractHdntl(url: String): String {
        val query = url.substringBefore("|").substringAfter("?", "")
        for (key in listOf("hdnea", "hdntl")) {
            val match = Regex("""(?:^|&)$key=([^&|;\s]+)""", RegexOption.IGNORE_CASE)
                .find(query) ?: continue
            val token = match.groupValues[1]
            if ("exp=" in token) return token
        }
        return ""
    }

    private suspend fun fetchHdntlToken(url: String): String {
        val headers = mapOf(
            "User-Agent" to PLAYBACK_UA,
            "Referer" to PLAYBACK_REFERER,
            "Origin" to PLAYBACK_ORIGIN,
            "Accept" to "*/*",
        )
        repeat(4) {
            val result = rawCall(url, headers) ?: return@repeat
            for (cookie in result.headers.values("Set-Cookie")) {
                val match = Regex("""hdntl=([^;\s,]+)""", RegexOption.IGNORE_CASE)
                    .find(cookie) ?: continue
                val token = match.groupValues[1]
                if ("exp=" in token) return token
            }
            // OkHttp follows redirects, so a token can also be left in the final Location.
            result.headers.values("Location").firstNotNullOfOrNull { location ->
                extractHdntl(location).takeIf { it.contains("exp=") }
            }?.let { return it }
        }
        return extractHdntl(url)
    }

    private fun stripTokenParam(token: String): String =
        token.removePrefix("hdntl=").removePrefix("hdnea=")

    private fun appendHdnea(baseUrl: String, rawToken: String): String {
        val token = stripTokenParam(rawToken)
        val base = baseUrl.substringBefore("?")
        val query = baseUrl.substringAfter("?", "")
            .split("&")
            .filter { part ->
                val key = part.substringBefore("=").lowercase()
                part.isNotBlank() && key !in setOf("hdnea", "hdntl")
            }
            .joinToString("&")
        val withoutToken = if (query.isEmpty()) base else "$base?$query"
        return withoutToken + (if ("?" in withoutToken) "&" else "?") + "hdnea=$token"
    }

    private suspend fun embedHdntl(url: String): String {
        // The watch API already returns a fully signed URL: hdnea plus the CloudFront
        // Expires/Signature/Key-Pair-Id parameters. Never strip or rebuild those, or the
        // CDN rejects playback. Keep the URL byte-for-byte; renewal re-fetches a new one.
        val raw = url.substringBefore("|")
        val existing = extractHdntl(raw)
        if (existing.contains("exp=")) return raw

        // Only an unsigned URL needs a token appended. Keep every existing query parameter.
        val fresh = fetchHdntlToken(raw)
        return if (fresh.contains("exp=")) appendHdnea(raw, fresh) else raw
    }

    private fun extractLivePrefix(host: String): String {
        val match = Regex("""(live\d+)m?p?(?:-|\.|$)""", RegexOption.IGNORE_CASE)
            .find(host)
        if (match != null) return match.groupValues[1].lowercase() + "p"
        if (host.contains("live-jiol", ignoreCase = true)) return "live-jiol.cdn"
        return ""
    }

    private fun rewriteCdnToLiveHost(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val query = uri.query.orEmpty()
        var prefix = ""
        val playbackHost = Regex("""(?:^|&)playback_host=([^&]+)""")
            .find(query)?.groupValues?.get(1)
        if (playbackHost != null) {
            prefix = extractLivePrefix(
                runCatching { URLDecoder.decode(playbackHost, "UTF-8") }
                    .getOrDefault(playbackHost)
            )
        }
        if (prefix.isBlank()) prefix = extractLivePrefix(uri.host.orEmpty())
        if (prefix.isBlank()) return url

        val cleanHost = if (prefix == "live-jiol.cdn") {
            "live-jiol.cdn.hotstar.com"
        } else {
            "$prefix.hotstar.com"
        }
        // Keep every signed query parameter; the CDN signature covers the whole URL.
        val kept = query.split("&").filter { it.isNotBlank() }.joinToString("&")
        val base = url.substringBefore("?")
        val oldHost = uri.host.orEmpty()
        val newBase = if (oldHost.isNotBlank()) {
            base.replace(oldHost, cleanHost, ignoreCase = true)
        } else {
            base
        }
        return if (kept.isEmpty()) newBase else "$newBase?$kept"
    }

    private fun playbackHeaders(url: String): Map<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to PLAYBACK_UA,
            "Referer" to PLAYBACK_REFERER,
            "Origin" to PLAYBACK_ORIGIN,
            "Accept" to "*/*",
        )
        val token = extractHdntl(url)
        if (token.isNotBlank()) headers["Cookie"] = "hdntl=${stripTokenParam(token)}"
        return headers
    }
}
