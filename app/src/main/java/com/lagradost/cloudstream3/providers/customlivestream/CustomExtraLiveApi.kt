package com.lagradost.cloudstream3.providers.customlivestream

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Additional live source backed by a public event feed.
 *
 * It needs no user cookies. Event URLs keep only local ids; the media links and their
 * ClearKey material stay in memory so the player never logs or persists sensitive values.
 */
object CustomExtraLiveApi {
    const val PREFIX = "more-live://"
    const val SOURCE = "More Live Events"

    private const val TAG = "CustomLiveStream"
    private const val DATA_ORIGIN = "https://sonujson-v6.pages.dev"
    const val DATA_URL = "$DATA_ORIGIN/Data/events/allinone.json"
    const val DATA_LABEL = "Public live events"
    private const val FEED_TTL_MS = 60_000L

    private val NON_UPCOMING = Regex(
        "highlight|highlght|recap|replay|clip|trailer|promo|interview|review|" +
            "best\\s*of|top\\s*\\d+|full\\s*match|special|classic|journey|" +
            "relive|celebrat|podcast|movie|result|report",
        RegexOption.IGNORE_CASE,
    )

    internal data class Stream(
        val title: String,
        val url: String,
        val key: String,
        val dash: Boolean,
    )

    internal data class Event(
        val id: String,
        val title: String,
        val subtitle: String,
        val poster: String,
        val streams: List<Stream>,
        val status: String,
        val category: String,
        val startTime: String,
        val teamLeftLogo: String,
        val teamRightLogo: String,
        val teamLeftName: String,
        val teamRightName: String,
    )

    private val eventsById = ConcurrentHashMap<String, Event>()
    private val feedLock = Mutex()
    private var cachedFeed: List<Event> = emptyList()
    private var cachedFeedAt = 0L

    private val http by lazy {
        app.baseClient.newBuilder()
            .cache(null)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun isExtra(url: String): Boolean = url.contains(PREFIX, ignoreCase = true)

    private fun isCricketCategory(category: String): Boolean =
        category.contains("cricket", ignoreCase = true)

    /** Uses the feed's own category, never a title guess. */
    internal fun isCricketEvent(event: Event): Boolean = isCricketCategory(event.category)

    private fun eventId(url: String): String =
        url.substringAfter(PREFIX, "").substringBefore("/").trim()

    internal fun eventFor(url: String): Event? = eventsById[eventId(url)]

    /** A public event that has become live can be played from its old upcoming card. */
    internal fun liveDetailsForId(id: String): Event? =
        eventsById[id.trim()]?.takeIf {
            it.status.equals("live", ignoreCase = true) && it.streams.isNotEmpty()
        }

    fun isCricketEvent(url: String): Boolean = eventFor(url)?.let { isCricketEvent(it) } == true

    internal suspend fun detailsFor(url: String): Event? {
        eventFor(url)?.let { return it }
        fetchLiveEvents()
        return eventFor(url)
    }

    private fun httpUrl(value: String): String =
        value.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: ""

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

    private fun clearKey(raw: String): Pair<String, String>? {
        val parts = raw.split(":", limit = 2)
        if (parts.size != 2) return null
        return runCatching { hexToBase64Url(parts[0]) to hexToBase64Url(parts[1]) }.getOrNull()
    }

    private fun parseStreams(array: JSONArray?): List<Stream> {
        if (array == null) return emptyList()
        val result = ArrayList<Stream>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val url = httpUrl(item.optString("link", ""))
            if (url.isBlank()) continue
            val lower = url.lowercase()
            val declared = item.optString("type", "").lowercase()
            val dash = declared == "mpd" || ".mpd" in lower
            val hls = declared == "m3u8" || ".m3u8" in lower || ".m3u" in lower
            if (!dash && !hls) continue
            val rawKey = item.optString("api", "").ifBlank { item.optString("key", "") }
            if (dash && clearKey(rawKey) == null) continue
            val title = item.optString("title", "").ifBlank { if (dash) "DASH" else "HLS" }
            result += Stream(title, url, rawKey, dash)
        }
        return result
    }

    private suspend fun feedEvents(forceRefresh: Boolean = false): List<Event> =
        withContext(Dispatchers.IO) {
            feedLock.withLock {
                val now = System.currentTimeMillis()
                if (!forceRefresh && cachedFeed.isNotEmpty() && now - cachedFeedAt < FEED_TTL_MS) {
                    return@withLock cachedFeed
                }
                val text = runCatching {
                    http.newCall(
                        Request.Builder()
                            .url(DATA_URL)
                            .addHeader("Accept", "application/json")
                            .build()
                    ).execute().use { response ->
                        if (response.isSuccessful) response.body?.string().orEmpty() else ""
                    }
                }.getOrDefault("")
                if (text.isBlank()) return@withLock cachedFeed
                val array: JSONArray = runCatching {
                    JSONObject(text).optJSONArray("events")
                }.getOrNull() ?: return@withLock cachedFeed
                val found = ArrayList<Event>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id", "").ifBlank { item.optString("slug", "") }
                    val title = item.optString("title", "").trim()
                    if (id.isBlank() || title.isBlank()) continue
                    val meta = item.optJSONObject("event") ?: JSONObject()
                    val category = item.optString("cat", "")
                        .ifBlank { meta.optString("category", "") }
                    val subtitle = meta.optString("name", "")
                        .ifBlank { category }
                        .ifBlank { "Live Event" }
                    val poster = httpUrl(meta.optString("logo", ""))
                    found += Event(
                        id = id,
                        title = title,
                        subtitle = subtitle,
                        poster = poster,
                        streams = parseStreams(item.optJSONArray("streams")),
                        status = item.optString("status", ""),
                        category = category,
                        startTime = meta.optString("startTimeIST", ""),
                        teamLeftLogo = httpUrl(meta.optString("teamAFlag", "")),
                        teamRightLogo = httpUrl(meta.optString("teamBFlag", "")),
                        teamLeftName = meta.optString("teamA", "").trim(),
                        teamRightName = meta.optString("teamB", "").trim(),
                    )
                }
                cachedFeed = found
                cachedFeedAt = now
                found
            }
        }

    private suspend fun fetchEvents(
        status: String,
        requireStreams: Boolean = true,
        forceRefresh: Boolean = false,
    ): List<Event> = feedEvents(forceRefresh).filter { event ->
        event.status.equals(status, ignoreCase = true) &&
            (!requireStreams || event.streams.isNotEmpty())
    }

    suspend fun fetchLiveEvents(forceRefresh: Boolean = false): List<CustomLiveStreamApi.LiveEvent> {
        val events = fetchEvents("live", forceRefresh = forceRefresh).filter { isCricketEvent(it) }
        events.forEach { eventsById[it.id] = it }
        Log.i(TAG, "additional discovery events=${events.size}")
        return events.map { event ->
            CustomLiveStreamApi.LiveEvent(
                line1 = event.subtitle,
                line2 = event.title,
                url = "$PREFIX${event.id}",
                logo = event.poster,
                startTime = event.startTime,
                teamLeftLogo = event.teamLeftLogo,
                teamRightLogo = event.teamRightLogo,
                teamLeftName = event.teamLeftName,
                teamRightName = event.teamRightName,
            )
        }
    }

    suspend fun fetchUpcomingEvents(): List<CustomLiveStreamApi.LiveEvent> {
        val found = fetchEvents("upcoming", requireStreams = false).filter { event ->
            isCricketEvent(event) &&
                !NON_UPCOMING.containsMatchIn("${event.title} ${event.subtitle}")
        }
        Log.i(TAG, "additional upcoming events=${found.size}")
        return found.map { event ->
            CustomLiveStreamApi.LiveEvent(
                line1 = event.subtitle,
                line2 = event.title,
                url = CustomLiveStreamApi.upcomingUrl("3", event.id),
                logo = event.poster,
                startTime = event.startTime,
                teamLeftLogo = event.teamLeftLogo,
                teamRightLogo = event.teamRightLogo,
                teamLeftName = event.teamLeftName,
                teamRightName = event.teamRightName,
            )
        }
    }

    suspend fun loadLinks(
        url: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var event = detailsFor(url)
        if (event == null) {
            feedLock.withLock {
                cachedFeed = emptyList()
                cachedFeedAt = 0L
            }
            event = detailsFor(url)
        }
        if (event == null) {
            Log.i(TAG, "additional links miss id=${eventId(url)}")
            return false
        }
        var emitted = 0
        for (stream in event.streams) {
            val name = stream.title.trim().ifBlank { if (stream.dash) "DASH" else "HLS" }
            if (!stream.dash) {
                callback(
                    newExtractorLink(SOURCE, name, stream.url, ExtractorLinkType.M3U8) {
                        quality = Qualities.Unknown.value
                    }
                )
                emitted++
                continue
            }
            val key = clearKey(stream.key) ?: continue
            callback(
                newDrmExtractorLink(
                    source = SOURCE,
                    name = name,
                    url = stream.url,
                    type = ExtractorLinkType.DASH,
                    uuid = CLEARKEY_DRM_UUID,
                ) {
                    quality = Qualities.Unknown.value
                    kid = key.first
                    this.key = key.second
                    kty = "oct"
                }
            )
            emitted++
        }
        Log.i(TAG, "additional links emitted=$emitted total=${event.streams.size}")
        return emitted > 0
    }
}
