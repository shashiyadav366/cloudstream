package com.lagradost.cloudstream3.providers.customlivestream

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
     * play. The secondary source's short-lived token cache is dropped at the same time.
     */
    private val freshResolutionRequested = AtomicBoolean(false)

    fun requestFreshResolution() {
        val activity = CommonActivity.activity ?: return
        if (!CustomLiveStreamVisibility.isEnabled(activity)) return
        freshResolutionRequested.set(true)
        CustomSecondaryLiveApi.invalidateCaches()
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

    /** Short, cache-free client for metadata-only link checks. Bodies are never read or logged. */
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

    private data class RawResult(val code: Int, val text: String, val headers: Headers)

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
                RawResult(
                    code = response.code,
                    text = response.body?.string().orEmpty(),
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

    // Guest session issued by the website's own start API. Kept in memory only: writing it
    // into the shared CookieManager would overwrite imported account cookies.
    private var guestTokenCache: String = ""
    private var guestTokenExpiresAt = 0L

    private const val MAIN = "https://www.hotstar.com"
    private const val IMAGE_BASE = "https://img10.hotstar.com/image/upload/f_auto,q_auto,w_640"
    private const val LIVE_SLUGS_API =
        "$MAIN/api/internal/bff/v2/slugs/in/browse/editorial/live-now/1271392364"
    private const val SPORTS_SLUGS_API =
        "$MAIN/api/internal/bff/v2/slugs/in/browse/editorial/best-in-sports/6517"
    private const val SEARCH_API = "$MAIN/api/internal/bff/v2/pages/search"
    private const val EXPLORE_API = "$MAIN/api/internal/bff/v2/slugs/in/explore"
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

    private val CATEGORY_SEARCH_QUERIES = listOf("live show", "live tv", "football")
    private val SEARCH_QUERIES = listOf(
        "Live",
        "live show",
        "bigg boss",
        "bigg boss live",
        "bbhin",
    )
    private val CARD_KEYS = listOf(
        "horizontal_content_card", "vertical_content_card", "content_card", "card",
        "search_horizontal_content_card", "search_vertical_content_card",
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
    private val TITLE_REGEX = Regex("\"title\"\\s*:\\s*\"([^\"]{2,120})\"")
    private val IMAGE_SRC_REGEX = Regex("\"image\"\\s*:\\s*\\{\\s*\"src\"\\s*:\\s*\"([^\"]+)\"")

    // Client identity used on the stream request itself.
    private const val PLAYBACK_UA = "Hotstar;in.startv.hotstar/25.02.24.8.11169(Android/15)"
    private const val PLAYBACK_REFERER = "https://www.hotstar.com/"
    private const val PLAYBACK_ORIGIN = "https://www.hotstar.com"

    private const val LIVE_CAPABILITIES =
        """{"ads":["non_ssai"],"audio_channel":["stereo"],"container":["fmp4","fmp4br","ts"],"dvr":["short"],"dynamic_range":["sdr"],"encryption":["plain"],"ladder":["phone","web"],"package":["hls","dash"],"resolution":["sd","hd","fhd"],"video_codec":["h264"],"video_codec_non_secure":["h265","h264"]}"""
    private const val LIVE_DRM =
        """{"hdcp_version":["HDCP_V2_2"],"widevine_security_level":["SW_SECURE_DECODE","SW_SECURE_CRYPTO"]}"""
    private const val CAPABILITIES =
        """{"ads":["non_ssai","ssai"],"audio_channel":["stereo"],"container":["fmp4","fmp4br","ts"],"dvr":["short"],"dynamic_range":["sdr"],"encryption":["widevine","plain"],"ladder":["web","tv","phone"],"package":["dash","hls"],"resolution":["sd","hd","fhd"],"video_codec":["h264","h265"],"video_codec_non_secure":["h264","h265"]}"""
    private const val DRM =
        """{"hdcp_version":["HDCP_V2_2"],"widevine_security_level":["SW_SECURE_DECODE","SW_SECURE_CRYPTO"]}"""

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

    fun eventFor(url: String): LiveEvent? = eventByUrl[url]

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
        put("x-hs-device-id", UUID.randomUUID().toString())
        if (token.isNotBlank()) put("x-hs-usertoken", token)
        put("Pragma", "no-cache")
        put("Cache-Control", "no-cache")
    }

    private fun webHeaders(token: String, encodedQuery: String): Map<String, String> = buildMap {
        put("User-Agent", WEB_UA)
        put("Accept", "application/json, text/plain, */*")
        put("Accept-Language", "en-IN,en;q=0.9")
        put("X-HS-Platform", "web")
        put("X-Country-Code", "in")
        put("X-HS-Accept-language", "eng")
        put("X-HS-Client", WEB_CLIENT)
        put("Referer", "$MAIN/in/explore?search_query=$encodedQuery")
        put("Origin", MAIN)
        put("Pragma", "no-cache")
        put("Cache-Control", "no-cache")
        if (token.isNotBlank()) put("x-hs-usertoken", token)
    }

    private fun jwtPayload(token: String): String? {
        val payload = token.split(".").getOrNull(1) ?: return null
        return runCatching {
            val bytes = Base64.decode(payload, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            String(bytes, Charsets.UTF_8)
        }.getOrNull()
    }

    /** True for the guest token the website creates before any login. */
    internal fun isGuestToken(token: String): Boolean {
        val decoded = jwtPayload(token) ?: return false
        return decoded.contains("guest", ignoreCase = true) ||
            decoded.contains("\"accountType\":1", ignoreCase = true)
    }

    /** JWT exp claim (with a little clock-skew slack); tokens without exp never count as expired. */
    internal fun isExpiredToken(token: String): Boolean {
        val decoded = jwtPayload(token) ?: return false
        val exp = runCatching { JSONObject(decoded).optLong("exp", 0L) }.getOrDefault(0L)
        if (exp <= 0L) return false
        return exp * 1000L + 300_000L < System.currentTimeMillis()
    }

    /**
     * Guest session straight from the website's start API — the same call the site itself makes
     * before login. The token stays in memory; it is never written into the shared cookie store,
     * so imported account cookies can never be overwritten by a guest session.
     */
    suspend fun guestToken(force: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!force && guestTokenCache.isNotBlank() && now < guestTokenExpiresAt) {
            return guestTokenCache
        }
        val deviceId = UUID.randomUUID().toString()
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
        )
        val token = result?.headers?.get("x-hs-updatedusertoken")
            ?.takeIf { it.isNotBlank() }
            ?: result?.headers?.get("x-hs-usertoken")?.takeIf { it.isNotBlank() }
            ?: ""
        if (token.isBlank()) {
            Log.i(TAG, "guest start API returned no token")
            return guestTokenCache
        }
        guestTokenCache = token
        val exp = runCatching {
            JSONObject(jwtPayload(token).orEmpty()).optLong("exp", 0L)
        }.getOrDefault(0L)
        guestTokenExpiresAt = if (exp > 0L) exp * 1000L - 60_000L else now + 12 * 3600_000L
        Log.i(TAG, "guest session issued len=${token.length}")
        return token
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
        put("x-hs-device-id", UUID.randomUUID().toString())
        put("x-hs-usertoken", token)
        put("Referer", referer)
        put("Origin", MAIN)
        put("Pragma", "no-cache")
        put("Cache-Control", "no-cache")
    }

    /**
     * Reads the account session token from cookies installed by the browser cookie importer.
     * Imported account cookies always win: a guest userUP left in the shared cookie store must
     * never mask them, and an expired account token falls through to re-import / guest mode.
     */
    fun userToken(): String {
        val cookies = runCatching {
            android.webkit.CookieManager.getInstance()?.getCookie("$MAIN/")
        }.getOrNull().orEmpty()
        val candidates = cookies.split(";")
            .map { it.trim() }
            .filter { it.startsWith("userUP=", ignoreCase = true) }
            .map { it.substringAfter("=").trim() }
            .filter { it.isNotBlank() && !isGuestToken(it) }
        return candidates.firstOrNull { !isExpiredToken(it) }
            ?: candidates.firstOrNull().orEmpty()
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

        val editorial = fetchEditorialEvents(token)
        merge(editorial)
        Log.i(TAG, "discovery editorial=${editorial.size} merged=${merged.size}")

        // Sports cards can be live while the general feed is empty, and the general queries
        // do not surface every fixture. Run this lookup alongside search instead of gating it.
        val sportsCall = async {
            runCatching { fetchSportsLive(token) }.getOrDefault(emptyList())
        }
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

    private suspend fun fetchEditorialEvents(token: String): List<LiveEvent> {
        val url = LIVE_SLUGS_API +
            "?client_capabilities=" + encode(LIVE_CAPABILITIES) +
            "&drm_parameters=" + encode(LIVE_DRM) +
            "&request_features=consent_supported" +
            "&lang=eng"
        val referer = "$MAIN/in/browse/editorial/live-now/1271392364"
        val headers = if (isGuestToken(token)) {
            guestHeaders(token, tablet = false, referer = referer)
        } else {
            apiHeaders(token) + mapOf("Referer" to referer, "Origin" to MAIN)
        }
        val payload = fetchJson(url, headers) ?: return emptyList()
        return collectEvents(extractSpaces(payload.json) ?: return emptyList())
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

    private fun collectFromItems(items: JSONArray, liveOnly: Boolean): List<LiveEvent> {
        val data = JSONObject().put("items", items)
        val wrapper = JSONObject().put("widget", JSONObject().put("data", data))
        val spaces = JSONObject().put(
            "pg",
            JSONObject().put("widget_wrappers", JSONArray().put(wrapper)),
        )
        return collectEvents(spaces, liveOnly)
    }

    private fun collectEvents(spaces: JSONObject, liveOnly: Boolean = false): List<LiveEvent> {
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
                for (item in candidates) {
                    val event = extractEvent(item) ?: continue
                    if (event.line1.isBlank() || event.line2.isBlank() || event.url.isBlank()) continue
                    if (liveOnly && !isLiveCandidate(item, event)) continue
                    if (!seen.add(event.url)) continue
                    result.add(event)
                }
            }
        }
        return result
    }

    private fun isTrueLiveSlug(value: String): Boolean {
        val slug = value.substringBefore("?").lowercase()
        if (slug.isBlank()) return false
        if ("/video/highlights" in slug || "/highlights/" in slug) return false
        return "/live/watch" in slug
    }

    /** Conservative cricket context used for live row placement as well. */
    fun hasCricketContext(text: String): Boolean = UPCOMING_CRICKET_RE.containsMatchIn(text)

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

    private fun extractEvent(item: JSONObject): LiveEvent? {
        for (cardKey in CARD_KEYS) {
            val card = item.optJSONObject(cardKey) ?: continue
            val d = card.optJSONObject("data") ?: card
            var line1 = firstString(d, "title_line1", "line1", "sportsSeasonName", "show_name", "series_name")
            var line2 = firstString(d, "title_line2", "line2")
            var title = ""
            for (fk in listOf("footer", "header", "body")) {
                title = firstString(d.optJSONObject(fk), "title", "subtitle", "name")
                if (title.isNotBlank()) break
            }
            if (title.isBlank()) title = firstString(d, "title", "name")
            if (line1.isBlank()) line1 = firstString(item, "title_line1", "line1").ifBlank { title }
            if (line2.isBlank()) line2 = firstString(item, "title_line2", "line2").ifBlank { title }

            var slug = ""
            val onClick = d.optJSONObject("actions")?.optJSONArray("on_click")
            if (onClick != null) {
                for (i in 0 until onClick.length()) {
                    slug = onClick.optJSONObject(i)
                        ?.optJSONObject("page_navigation")
                        ?.optString("page_slug")
                        .orEmpty()
                    if (slug.isNotBlank()) break
                }
            }
            if (slug.isBlank()) {
                slug = firstString(d, "web_url", "deeplink_url", "share_url", "slug")
            }
            if (title.isBlank() || slug.isBlank()) continue
            if (line1.isBlank()) line1 = title
            if (line2.isBlank()) line2 = title
            return LiveEvent(line1, line2, normalizeUrl(slug), extractLogo(item, d))
        }

        val title = firstString(item, "title", "name", "show_name", "series_name")
        val slug = firstString(item, "web_url", "slug", "share_url", "deeplink_url")
        if (title.isBlank() || slug.isBlank()) return null
        return LiveEvent(title, title, normalizeUrl(slug), extractLogo(item, item))
    }

    private fun extractLogo(item: JSONObject, data: JSONObject): String {
        for (cardKey in CARD_KEYS) {
            val card = item.optJSONObject(cardKey) ?: continue
            val d = card.optJSONObject("data") ?: card
            val src = d.optJSONObject("image")?.optString("src").orEmpty()
            if (src.contains("cms/prod")) return posterFromSrc(src)
            val h = d.optJSONObject("images")?.optString("h").orEmpty()
            if (h.isNotBlank()) return posterFromSrc(h)
        }
        // Android's JSONObject escapes slashes, so normalize before the fallback scan.
        val raw = data.toString().replace("\\/", "/")
        val m = Regex("""sources/r\d+/cms/prod/\d+/\d+-[a-z]""").find(raw)
        return m?.value?.let(::posterFromSrc).orEmpty()
    }

    /** BFF image paths are Cloudinary public IDs, not paths on the web host. */
    private fun posterFromSrc(src: String): String {
        val trimmed = src.trim()
        if (trimmed.isBlank()) return ""
        if (trimmed.startsWith("http", ignoreCase = true)) return trimmed
        val horizontal = Regex("""(sources/r\d+/cms/prod/\d+/)(\d+)-[a-z]""")
            .find(trimmed)?.let { "${it.groupValues[1]}${it.groupValues[2]}-h" }
        val path = (horizontal ?: trimmed).trimStart('/')
        return if (path.startsWith("sources/")) "$IMAGE_BASE/$path" else ""
    }

    private fun normalizeUrl(slug: String): String = when {
        slug.startsWith("http", ignoreCase = true) -> slug
        slug.startsWith("/") -> "$MAIN$slug"
        else -> "$MAIN/in/$slug"
    }

    // ------------------------------------------------------------------ streams

    /** Cold plays have no reusable signed link and need the forced fresh path. */
    fun hasCached(url: String, token: String): Boolean {
        if ("sonyliv.com" in url) return false
        val slug = extractSlugPath(url) ?: return false
        val sessionClass = if (isGuestToken(token)) "guest" else "account"
        val languageProfile = LANGUAGES.take(3).joinToString(",") { it.first }
        return LiveLinkCache.has(
            LiveLinkCache.key(slug, extractStreamType(url), sessionClass, languageProfile),
        )
    }

    /** Resolve fresh, playable links for one event. Called on every renewal. */
    suspend fun resolveStreams(
        url: String,
        token: String,
        forceRefresh: Boolean = false,
    ): List<ExtractorLink> = coroutineScope {
        if ("sonyliv.com" in url) {
            val id = CustomSecondaryLiveApi.contentIdFrom(url)
            if (id == null) {
                Log.i(TAG, "secondary resolve failed: no content id in ${url.take(120)}")
                return@coroutineScope emptyList()
            }
            return@coroutineScope CustomSecondaryLiveApi.resolveStreams(id)
        }
        val slug = extractSlugPath(url) ?: run {
            Log.i(TAG, "resolve failed: no slug from ${url.take(160)}")
            return@coroutineScope emptyList()
        }
        val started = System.currentTimeMillis()
        val streamType = extractStreamType(url)
        val sessionClass = if (isGuestToken(token)) "guest" else "account"
        val languageProfile = LANGUAGES.take(3).joinToString(",") { it.first }
        val cacheKey = LiveLinkCache.key(slug, streamType, sessionClass, languageProfile)

        if (forceRefresh) {
            LiveLinkCache.invalidate(slug)
        } else {
            val cached = LiveLinkCache.get(cacheKey)
            if (!cached.isNullOrEmpty()) {
                val links = ArrayList<ExtractorLink>(cached.size)
                for (item in cached) links.add(rebuildLink(item))
                LiveTelemetry.record(
                    "resolve",
                    "path=cache",
                    "links=${links.size}",
                    "ms=${LiveTelemetry.elapsed(started)}",
                )
                return@coroutineScope links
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
        var verified = verifyLinks(built.map { it.second })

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
            verified = verifyLinks(built.map { it.second })
        }

        val verifiedSet = verified.toHashSet()
        val signedLinks = built.filter { it.first.signed }.map { it.second }.toHashSet()
        val allLinks = built.map { it.second }
        val links = allLinks.filter { it in verifiedSet }
            .ifEmpty { allLinks.take(2) }
            .take(2)
        val cacheable = links.filter { it in verifiedSet && it in signedLinks }
            .map { link -> LiveLinkCache.CachedLink(link.name, link.url, link.type) }
        LiveLinkCache.put(cacheKey, cacheable, LiveLinkCache.SIGNED_TTL_MS)
        LiveTelemetry.record(
            "resolve",
            "path=$path",
            "links=${links.size}",
            "verified=${verified.size}",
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

    /** Metadata-only probe. It never reads or logs a playlist body. */
    private suspend fun verifyLinks(links: List<ExtractorLink>): List<ExtractorLink> =
        coroutineScope {
            if (links.isEmpty()) return@coroutineScope emptyList()
            val started = System.currentTimeMillis()
            val checked = links.map { link -> async { if (verifyLink(link)) link else null } }
                .awaitAll().filterNotNull()
            LiveTelemetry.record(
                "verify",
                "checked=${links.size}",
                "ok=${checked.size}",
                "ms=${LiveTelemetry.elapsed(started)}",
            )
            checked
        }

    /** Ranged GET probe. It never reads or logs a playlist body. */
    private suspend fun verifyLink(link: ExtractorLink): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val headers = playbackHeaders(link.url).toMutableMap()
            headers["Range"] = "bytes=0-0"
            val request = Request.Builder()
                .url(link.url)
                .headers(headers.toHeaders())
                .get()
                .build()
            verifyHttp.newCall(request).execute().use { response ->
                response.code in 200..299
            }
        }.getOrDefault(false)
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
        newExtractorLink(SOURCE, resolved.lang, stream, type) {
            referer = PLAYBACK_REFERER
            quality = Qualities.Unknown.value
            headers = playbackHeaders(stream)
        }
    }.getOrNull()

    private suspend fun rebuildLink(cached: LiveLinkCache.CachedLink): ExtractorLink =
        newExtractorLink(SOURCE, cached.name, cached.url, cached.type) {
            referer = PLAYBACK_REFERER
            quality = Qualities.Unknown.value
            headers = playbackHeaders(cached.url)
        }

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

    private data class StreamResult(
        val lang: String,
        val stream: String,
        val signed: Boolean = false,
    )

    private data class IdentityAttempt(
        val label: String,
        val result: StreamResult?,
        val signed: Boolean,
        val loginWall: Boolean,
    )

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
        // Prefer the most reliable identities first, but run them together so one slow
        // response cannot hold up the first playable link.
        val ordered = identities ?: if (isGuestToken(token)) {
            listOf("web", "phone", "tablet", "api", "broad")
        } else {
            listOf("web", "api", "broad", "phone", "tablet")
        }

        val attempts = Channel<IdentityAttempt>(Channel.UNLIMITED)
        val jobs = ordered.map { label ->
            launch {
                val attempt = runCatching {
                    val (url, headers) = when (label) {
                        "web" -> liveUrl to watchHeaders(token, slug, web = true)
                        "phone" -> liveUrl to guestHeaders(token, tablet = false, referer = referer)
                        "tablet" -> liveUrl to guestHeaders(token, tablet = true, referer = referer)
                        "broad" -> broadUrl to watchHeaders(token, slug)
                        else -> liveUrl to watchHeaders(token, slug)
                    }
                    val payload = fetchJson(url, headers, "watch[$code] $label")
                    if (payload != null && "Login to watch" in payload.raw) {
                        Log.i(TAG, "watch[$code] $label login-wall: account cookies required")
                        IdentityAttempt(label, null, false, true)
                    } else {
                        val config = payload?.json?.let(::findPlayerConfig)
                        val fields = config?.length() ?: 0
                        Log.i(TAG, "watch[$code] $label configFields=$fields")
                        var stream =
                            config?.takeIf { it.length() > 0 }?.let { extractBestStream(it, streamType) }
                        if (stream == null && payload != null) {
                            stream = findContentUrlAnywhere(payload.json)
                            if (stream != null) {
                                Log.i(TAG, "watch[$code] $label stream via recursive fallback")
                            }
                        }
                        val preview = stream?.substringBefore("?")?.take(180).orEmpty()
                        Log.i(TAG, "watch[$code] $label stream=${preview.ifBlank { "none" }}")
                        if (stream == null) {
                            IdentityAttempt(label, null, false, false)
                        } else {
                            val lang = langFromStreamUrl(stream, config ?: JSONObject(), fallbackLang)
                            val signed = hasSignedQuery(stream)
                            Log.i(TAG, "watch[$code] $label lang=$lang signed=$signed")
                            if (!signed) {
                                Log.i(TAG, "watch[$code] $label unsigned stream, keeping as fallback")
                            }
                            IdentityAttempt(label, StreamResult(lang, stream, signed), signed, false)
                        }
                    }
                }.getOrElse { IdentityAttempt(label, null, false, false) }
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

    private fun extractBestStream(playerConfig: JSONObject, streamType: String): String? {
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
                val url = asset.optJSONObject(key)?.optString("content_url").orEmpty()
                if (url.isBlank() || (!url.contains(".m3u8") && !url.contains(".mpd"))) continue
                val base = url.substringBefore("?")
                if (base.contains(".mpd", ignoreCase = true)) return url
                if (streamType in setOf("LIVE TV", "MOVIE", "TV SHOW")) return url
                if (streamType == "REPLAY") {
                    val query = url.substringAfter("?", "")
                    val replay = base.substringBeforeLast("/") + "/index_7.m3u8"
                    return if (query.isBlank()) replay else "$replay?$query"
                }
                return url
            }
        }
        return null
    }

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
