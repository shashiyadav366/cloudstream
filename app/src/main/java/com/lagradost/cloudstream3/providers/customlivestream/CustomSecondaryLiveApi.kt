package com.lagradost.cloudstream3.providers.customlivestream

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Secondary live source (the real host appears only in URLs/headers), ported from the JHS playlist generator.
 *
 * It needs no user cookies: a device/session pair plus the public GETTOKEN and GETPROFILE calls
 * are enough. Streams are rewritten to the long-lived edge master with a durable `hdnea`, which
 * makes them seamless (renewal swaps the URL in place instead of restarting the player).
 */
object CustomSecondaryLiveApi {
    private const val TAG = "CustomLiveStream"

    private const val API_V2 = "https://apiv2.sonyliv.com"
    private const val API_V3 = "https://apiv3.sonyliv.com"
    private const val ORIGIN = "https://www.sonyliv.com"
    private const val LIVE_EDGE = "https://sonyeventsglobal.akamaized.net/hls/live"
    private const val LEGACY_EDGE = "sonydaimenew.akamaized.net"

    private const val UA =
        "com.onemainstream.sonyliv.android/8.95 (Android 7.1.2; en_IN; AFTMM; Build/NS6281 )"
    private const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"

    private const val LONG_JSON = "https://raw.githubusercontent.com/drmlive/sliv-live-events/main/sonyliv.json"
    private const val LONG_M3U = "https://raw.githubusercontent.com/drmlive/sliv-live-events/main/sonyliv.m3u"

    private val NON_LIVE = Regex(
        "(highlights?|interview|preview|recap|top\\s*moments?|best\\s*of|" +
            "press\\s*conference|magazine|promo|trailer|shorts?|replay|" +
            "reviews?|shines?|delivers?|splendid|stunning\\s*spell|" +
            "part\\s*\\d|episode|web\\s*series)",
        RegexOption.IGNORE_CASE,
    )
    private val SPORT_WORDS = listOf(
        "cricket", "football", "soccer", "tennis", "hockey", "kabaddi",
        "wrestling", "wwe", "basketball", "golf", "sport", "ipl", "icc",
        "t20", "cup", "league", "vs", "ufc", "boxing",
    )
    private val LANG_RE = Regex("/(ENG|HIN|TAM|TEL|KAN|MAL|BEN|MAR|GUJ|PUN|PAN|ORI|URD)/", RegexOption.IGNORE_CASE)
    private val HDNEA_RE = Regex("(hdnea=[^&\\s\"']+)")
    private val CDN_MASTER_RE = Regex(
        "(?:sonymtmnew\\.akamaized\\.net|[A-Za-z0-9_-]+\\.slivcdn\\.com)" +
            "/v1/master/[^/]+/[^/]+/(\\d+)/([^/]+)/([A-Z]{2,4})/([^?]+\\.m3u8)",
        RegexOption.IGNORE_CASE,
    )

    private val LANG_NAMES = mapOf(
        "ENG" to "ENGLISH", "HIN" to "HINDI", "TAM" to "TAMIL", "TEL" to "TELUGU",
        "KAN" to "KANNADA", "MAL" to "MALAYALAM", "BEN" to "BENGALI", "MAR" to "MARATHI",
        "GUJ" to "GUJARATI", "PUN" to "PUNJABI", "PAN" to "PUNJABI", "ORI" to "ODIA",
    )

    // Bounded so a slow second source can never hold the home screen hostage.
    private val http by lazy {
        app.baseClient.newBuilder()
            .cache(null)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private class Session {
        private fun id() = "${UUID.randomUUID().toString().replace("-", "").take(16)}-${System.currentTimeMillis()}"
        val deviceId = id()
        val sessionId = id()
        var accessToken = ""
        var securityToken = ""
        var contactId = ""
    }

    private data class Event(
        val id: String,
        val title: String,
        val league: String,
        val logo: String,
        val live: Boolean,
        val ctype: String,
        val genres: List<String>,
        val isShow: Boolean,
    )

    private data class Entry(val url: String, val code: String, val label: String)

    private var session: Session? = null
    private val longTokenCache = ConcurrentHashMap<String, Pair<String, Long>>()

    // ------------------------------------------------------------------ http

    private suspend fun call(url: String, headers: Map<String, String>, body: String? = null): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(url).addHeader("Accept-Encoding", "identity")
                headers.forEach { (name, value) -> builder.addHeader(name, value) }
                if (body != null) {
                    builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                } else {
                    builder.get()
                }
                http.newCall(builder.build()).execute().use { response ->
                    if (response.isSuccessful) response.body?.string().orEmpty() else null
                }
            }.getOrNull()
        }

    private fun sessionHeaders(s: Session, extra: Map<String, String> = emptyMap()): Map<String, String> =
        buildMap {
            put("User-Agent", UA)
            put("Accept", "application/json, text/plain, */*")
            put("Content-Type", "application/json")
            put("Origin", ORIGIN)
            put("Referer", "$ORIGIN/")
            put("x-via-device", "true")
            put("app_version", "6.12.35")
            put("build_number", "10491")
            put("device_id", s.deviceId)
            put("session_id", s.sessionId)
            if (s.accessToken.isNotBlank()) put("Authorization", s.accessToken)
            if (s.securityToken.isNotBlank()) put("security_token", s.securityToken)
            putAll(extra)
        }

    private suspend fun getJson(s: Session, url: String, extra: Map<String, String> = emptyMap()): JSONObject? {
        val text = call(url, sessionHeaders(s, extra)) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    private suspend fun postJson(
        s: Session,
        url: String,
        body: String,
        extra: Map<String, String> = emptyMap(),
    ): JSONObject? {
        val text = call(url, sessionHeaders(s, extra), body) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    // ------------------------------------------------------------------ session

    private fun decodeContactId(token: String): String {
        val parts = token.split(".")
        if (parts.size < 2) return ""
        return runCatching {
            val padded = parts[1] + "=".repeat((4 - parts[1].length % 4) % 4)
            val bytes = Base64.decode(padded, Base64.URL_SAFE or Base64.NO_PADDING)
            JSONObject(String(bytes, Charsets.UTF_8)).optString("contactID", "")
        }.getOrDefault("")
    }

    private suspend fun ensureSession(): Session? {
        session?.let { return it }
        val s = Session()
        runCatching {
            val tokenUrl = "$API_V2/AGL/1.5/A/ENG/FIRE_TV/IN/GETTOKEN"
            val text = call(tokenUrl, mapOf("User-Agent" to "okhttp/3.14.9"))
            val token = runCatching { JSONObject(text.orEmpty()).optString("resultObj", "") }.getOrDefault("")
            if (token.isNotBlank()) s.securityToken = token
        }
        val profileUrl = "$API_V2/AGL/2.9/A/ENG/WEB/IN/BR/GETPROFILE?channelPartnerID=MSMIND"
        val profile = getJson(s, profileUrl)
        if (profile?.optString("resultCode", "") == "OK") {
            val ro = profile.optJSONObject("resultObj")
            val token = ro?.optString("accessToken", "").orEmpty().ifBlank { s.accessToken }
            if (token.isNotBlank()) {
                s.accessToken = token
                s.contactId = decodeContactId(token)
            }
        }
        session = s
        Log.i(TAG, "secondary session ready token=${s.accessToken.isNotBlank()} security=${s.securityToken.isNotBlank()}")
        return s
    }

    // ------------------------------------------------------------------ discovery

    private fun logoFrom(value: Any?): String = when (value) {
        is String -> if (value.startsWith("http")) value else ""
        is JSONObject -> {
            val url = value.optString("url", "").ifBlank { value.optString("src", "") }
            if (url.startsWith("http")) url else ""
        }
        else -> ""
    }

    private fun collectContainers(array: JSONArray?, out: LinkedHashMap<String, Event>) {
        if (array == null) return
        for (i in 0 until array.length()) {
            val c = array.optJSONObject(i) ?: continue
            collectContainers(c.optJSONArray("containers"), out)
            val m = c.optJSONObject("metadata") ?: continue
            val id = c.optString("id", "").ifBlank { m.optString("contentId", "") }
            var league = m.optString("title", "")
                .ifBlank { m.optString("seriesTitle", "") }
                .ifBlank { m.optString("showTitle", "") }.trim()
            var title = m.optString("episodeTitle", "").trim()
            if (title.isBlank()) {
                title = league
                league = ""
            }
            if (id.isBlank() || title.isBlank()) continue
            val ctype = m.optString("contentSubtype", "").ifBlank { m.optString("objectSubtype", "") }
            val isShow = ctype.equals("SHOW", true) || ctype.equals("SERIES", true) ||
                ctype.equals("TVSHOW", true) || ctype.equals("TVSERIES", true) ||
                ctype.equals("EPISODE", true)
            val genres = mutableListOf<String>()
            val g = m.optJSONArray("genres")
            if (g != null) for (j in 0 until g.length()) g.optString(j, "").takeIf { it.isNotBlank() }?.let(genres::add)
            val emf = m.optJSONObject("emfAttributes")
            var logo = ""
            for (key in listOf("landscape_thumb", "landscape", "masthead_logo_rectangular", "masthead_logo", "thumbnail", "poster")) {
                logo = logoFrom(emf?.opt(key) ?: m.opt(key))
                if (logo.isNotBlank()) break
            }
            val live = m.optBoolean("isLive", false) || m.optBoolean("isOnAir", false) ||
                m.optBoolean("isLiveEvent", false)
            out.putIfAbsent(
                id,
                Event(id, title, league, logo, live, ctype, genres, isShow),
            )
        }
    }

    private fun isRealLive(e: Event): Boolean {
        val title = e.title.trim()
        if (title.isBlank() || NON_LIVE.containsMatchIn(title)) return false
        if (!e.live || e.isShow) return false
        val ctype = e.ctype.uppercase()
        if (ctype in setOf(
                "SHOW", "SERIES", "TVSHOW", "TVSERIES", "EPISODE", "CLIP",
                "SPORTS_CLIP", "SPORTS_CLIPS", "VIDEO", "VIDEO_CLIP", "VOD",
                "HIGHLIGHT", "HIGHLIGHTS", "NEWS", "NEWS_CLIP",
            )
        ) return false
        val lower = title.lowercase()
        val hasVs = lower.contains(" vs ") || lower.contains(" v ") || lower.contains(" vs. ")
        if (ctype in setOf("LIVE_SPORT", "LIVE", "EVENT", "MATCH") || hasVs) return true
        val haystack = (e.genres.joinToString(" ") + " " + lower).lowercase()
        return SPORT_WORDS.any { it in haystack } && hasVs
    }

    suspend fun fetchLiveEvents(): List<CustomLiveStreamApi.LiveEvent> {
        val s = ensureSession() ?: return emptyList()
        val found = LinkedHashMap<String, Event>()
        for (coll in listOf("3937924064", "9014016", "9015093")) {
            val url = "$API_V3/AGL/4.9/R/ENG/WEB/IN/MH/TRAY/EXTCOLLECTION/$coll" +
                "?layout=portrait_layout&SSR=false&from=0&to=30&kids_safe=false"
            val data = getJson(s, url)?.takeIf { it.optString("resultCode", "") == "OK" }
                ?.optJSONObject("resultObj") ?: continue
            collectContainers(data.optJSONArray("containers"), found)
            if (found.size >= 5) break
        }
        if (found.size < 2) {
            val data = getJson(s, "$API_V2/AGL/1.4/R/ENG/WEB/IN/MH/LIVE/LIVELISTING")
                ?.takeIf { it.optString("resultCode", "") == "OK" }
                ?.optJSONObject("resultObj")
            collectContainers(data?.optJSONArray("containers"), found)
        }
        val live = found.values.filter(::isRealLive).take(20)
        Log.i(TAG, "secondary discovery items=${found.size} live=${live.size}")
        return live.map { event ->
            CustomLiveStreamApi.LiveEvent(
                line1 = event.league.ifBlank { "Live Stream" },
                line2 = event.title,
                url = "$ORIGIN/live/${event.id}",
                logo = event.logo,
            )
        }
    }

    /** Display-only future fixtures; recap wording and non-match cards are filtered out. */
    suspend fun fetchUpcomingCricket(): List<CustomLiveStreamApi.LiveEvent> {
        val s = ensureSession() ?: return emptyList()
        val found = LinkedHashMap<String, Event>()
        for (coll in listOf("3937924064", "9014016", "9015093")) {
            val url = "$API_V3/AGL/4.9/R/ENG/WEB/IN/MH/TRAY/EXTCOLLECTION/$coll" +
                "?layout=portrait_layout&SSR=false&from=0&to=30&kids_safe=false"
            val data = getJson(s, url)?.takeIf { it.optString("resultCode", "") == "OK" }
                ?.optJSONObject("resultObj") ?: continue
            collectContainers(data.optJSONArray("containers"), found)
        }
        val upcoming = found.values.filter { event ->
            !event.live && !event.isShow && CustomLiveStreamApi.isUpcomingCricketTitle(
                event.title,
                listOf(event.league, event.genres.joinToString(" "))
                    .filter { it.isNotBlank() }
                    .joinToString(" "),
            )
        }.take(20)
        Log.i(TAG, "secondary upcoming items=${found.size} matches=${upcoming.size}")
        return upcoming.map { event ->
            CustomLiveStreamApi.LiveEvent(
                line1 = event.league.ifBlank { "UPCOMING CRICKET" },
                line2 = event.title,
                url = CustomLiveStreamApi.upcomingUrl("2", event.id),
                logo = event.logo,
            )
        }
    }

    // ------------------------------------------------------------------ streams

    private fun videoBody(s: Session): String = JSONObject().apply {
        put("actionType", "play")
        put("browser", "Chrome")
        put("deviceId", s.deviceId)
        put("os", "Android")
        put("platform", "web")
        put("hasLAURLEnabled", true)
        put(
            "adsParams",
            JSONObject().apply {
                put("Idtype", "uuid")
                put("Is_lat", "0")
                put("ppid", s.deviceId)
            },
        )
    }.toString()

    private fun videoExtra(s: Session, tv: Boolean): Map<String, String> = buildMap {
        put("advertiserid", s.deviceId)
        if (tv) {
            put(
                "td_client_hints",
                JSONObject().apply {
                    put("os_name", "Android")
                    put("os_version", "10")
                    put("device_make", "Amazon")
                    put("device_model", "AFTMM")
                    put("display_res", "1080")
                    put("viewport_res", "1080")
                    put("supp_codec", "H264,AAC,EAC3,AC3")
                    put("audio_decoder", "EAC3,AAC,AC3")
                    put("hdr_decoder", "SDR")
                }.toString(),
            )
        } else {
            put("app_version", "3.6.79")
        }
    }

    private fun langLabel(code: String): String = LANG_NAMES[code.uppercase()] ?: code.uppercase().ifBlank { "LIVE" }

    private suspend fun videoEntries(s: Session, contentId: String): List<Entry> {
        val qs = if (s.contactId.isNotBlank()) "?contactId=${s.contactId}" else ""
        val base = "$API_V2/AGL"
        val web = videoExtra(s, tv = false)
        val tv = videoExtra(s, tv = true)
        val body = videoBody(s)
        val endpoints = mutableListOf<Triple<String, Map<String, String>, String>>()
        if (s.accessToken.isNotBlank()) {
            endpoints += Triple("$base/5.0/A/ENG/WEB/IN/MH/CONTENT/VIDEOURL/VOD/$contentId$qs", web, body)
            endpoints += Triple("$base/5.0/R/ENG/WEB/IN/MH/CONTENT/VIDEOURL/VOD/$contentId$qs", web, body)
            endpoints += Triple("$base/3.3/SR/ENG/FIRE_TV/IN/TN/CONTENT/VIDEOURL/VOD/$contentId$qs", tv, body)
            endpoints += Triple("$base/3.3/SR/ENG/SONY_ANDROID_TV/IN/TN/CONTENT/VIDEOURL/VOD/$contentId$qs", tv, body)
            endpoints += Triple("$base/5.0/A/ENG/WEB/IN/MH/CONTENT/VIDEOURL/LIVE/$contentId$qs", web, body)
            endpoints += Triple("$base/3.3/SR/ENG/FIRE_TV/IN/TN/CONTENT/VIDEOURL/LIVE/$contentId$qs", tv, body)
        }
        endpoints += Triple("$base/5.0/A/ENG/WEB/IN/MH/CONTENT/VIDEOURL/VOD/$contentId/freepreview", web, body)
        endpoints += Triple("$base/5.0/R/ENG/WEB/IN/MH/CONTENT/VIDEOURL/VOD/$contentId/freepreview", web, body)
        endpoints += Triple("$base/5.0/A/ENG/WEB/IN/MH/CONTENT/VIDEOURL/LIVE/$contentId/freepreview", web, body)
        endpoints += Triple("$base/5.0/A/ENG/WEB/IN/MH/CONTENT/VIDEOURL/VOD/$contentId$qs", web, body)
        endpoints += Triple("$base/3.3/SR/ENG/FIRE_TV/IN/TN/CONTENT/VIDEOURL/VOD/$contentId$qs", tv, body)

        for ((url, extra) in endpoints) {
            val response = postJson(s, url, body, extra)
                ?.takeIf { it.optString("resultCode", "") == "OK" }
                ?.optJSONObject("resultObj") ?: continue
            val primary = response.optString("videoURL", "")
            val multi = response.optJSONArray("multiLanguageVideoURL")
            val dict = response.optJSONObject("multiLanguageVideoURL")
            val entries = LinkedHashMap<String, Entry>()
            if (multi != null) for (i in 0 until multi.length()) {
                val item = multi.optJSONObject(i)
                val u = if (item != null) {
                    item.optString("videoURL", "").ifBlank { item.optString("url", "") }
                } else {
                    multi.optString(i, "")
                }
                val code = if (item != null) {
                    item.optString("audioLanguageName", "").ifBlank { item.optString("language", "") }
                } else {
                    ""
                }
                if (u.startsWith("http")) {
                    val c = code.uppercase().ifBlank { LANG_RE.find(u)?.groupValues?.get(1)?.uppercase().orEmpty() }
                    if (c.isNotBlank()) entries.putIfAbsent(c, Entry(u, c, langLabel(c)))
                }
            }
            if (dict != null) for (key in dict.keys()) {
                val u = dict.optString(key, "")
                if (u.startsWith("http")) {
                    val c = key.uppercase()
                    entries.putIfAbsent(c, Entry(u, c, langLabel(c)))
                }
            }
            val primaryCode = LANG_RE.find(primary)?.groupValues?.get(1)?.uppercase().orEmpty()
            if (primary.startsWith("http") && primaryCode.isNotBlank()) {
                entries.putIfAbsent(primaryCode, Entry(primary, primaryCode, langLabel(primaryCode)))
            }
            val languages = response.optJSONArray("audioLanguages") ?: response.optJSONArray("languages")
            if (languages != null && primary.startsWith("http")) for (i in 0 until languages.length()) {
                val item = languages.optJSONObject(i) ?: continue
                val code = item.optString("audioLanguageName", "").uppercase()
                if (code.isBlank() || entries.containsKey(code)) continue
                val label = item.optString("audioLanguageLabel", "").ifBlank { langLabel(code) }
                if (code == primaryCode) {
                    entries[code] = Entry(primary, code, label)
                    continue
                }
                val sep = if ("?" in url) "&" else "?"
                val localized = postJson(s, "$url$sep" + "audio=$code", body, extra)
                    ?.optJSONObject("resultObj")?.optString("videoURL", "").orEmpty()
                val candidate = localized.ifBlank {
                    if (primaryCode.isNotBlank()) {
                        primary.replaceFirst("/$primaryCode/", "/$code/", ignoreCase = true)
                    } else primary
                }
                if (candidate.startsWith("http") && candidate != primary) {
                    entries[code] = Entry(candidate, code, label)
                }
                if (entries.size >= 8) break
            }
            if (entries.isNotEmpty()) {
                Log.i(TAG, "secondary streams content=$contentId langs=${entries.keys.joinToString(",")}")
                return entries.values.take(8)
            }
            if (primary.startsWith("http")) {
                val code = primaryCode.ifBlank { "HIN" }
                return listOf(Entry(primary, code, langLabel(code)))
            }
        }
        Log.i(TAG, "secondary streams none content=$contentId")
        return emptyList()
    }

    // ------------------------------------------------------------------ token / rewrite

    /** Drops the cached long-lived token so a renewal fetches the current one. */
    fun invalidateCaches() {
        longTokenCache.clear()
    }

    private fun edgeFromCdn(url: String): String {
        val match = CDN_MASTER_RE.find(url) ?: return ""
        val hdnea = HDNEA_RE.find(url)?.groupValues?.get(1) ?: return ""
        val (channel, event, lang, file) = match.destructured
        return "$LIVE_EDGE/$channel/$event/${lang.uppercase()}/$file?$hdnea"
    }

    private suspend fun fetchLongHdnea(lang: String): String {
        val key = lang.uppercase().ifBlank { "_" }
        val now = System.currentTimeMillis()
        for (cacheKey in listOf(key, "_")) {
            val cached = longTokenCache[cacheKey] ?: continue
            if (now - cached.second < 30 * 60 * 1000L && cached.first.isNotBlank()) return cached.first
        }
        var found = ""
        for (source in listOf(LONG_JSON, LONG_M3U)) {
            val text = call(source, mapOf("User-Agent" to WEB_UA)) ?: continue
            if (source.endsWith(".json")) {
                val matches = runCatching { JSONObject(text).optJSONArray("matches") }.getOrNull() ?: continue
                for (i in 0 until matches.length()) {
                    val m = matches.optJSONObject(i) ?: continue
                    if (m.has("isLive") && !m.optBoolean("isLive", false)) continue
                    val u = listOf("dai_url", "video_url", "pub_url")
                        .firstNotNullOfOrNull { m.optString(it, "").takeIf { v -> v.isNotBlank() } }
                        .orEmpty()
                    val token = HDNEA_RE.find(u)?.groupValues?.get(1) ?: continue
                    found = token
                    if (key == "_" || "/$key/" in u.uppercase()) break
                }
            } else {
                for (line in text.lines()) {
                    if (("sonydaimenew" !in line && "sonyeventsglobal" !in line) ||
                        "hdnea=" !in line
                    ) continue
                    val token = HDNEA_RE.find(line)?.groupValues?.get(1) ?: continue
                    if (key != "_" && "/$key/" !in line.uppercase()) {
                        if (found.isBlank()) found = token
                        continue
                    }
                    found = token
                    break
                }
            }
            if (found.isNotBlank()) break
        }
        if (found.isNotBlank()) {
            longTokenCache[key] = found to now
            longTokenCache["_"] = found to now
        }
        return found
    }

    private suspend fun applyLongHdnea(url: String, lang: String): String {
        if (url.isBlank()) return url
        var final = url
        val alreadyLong = LIVE_EDGE in final || LEGACY_EDGE in final
        if (!alreadyLong && ".mpd" !in final.lowercase()) {
            final = edgeFromCdn(final).ifBlank { final }
        }
        if (LIVE_EDGE !in final && LEGACY_EDGE !in final) return final
        val base = final.substringBefore("?")
        val token = fetchLongHdnea(lang)
        if (token.isNotBlank()) return "$base?$token"
        val existing = HDNEA_RE.find(final)?.groupValues?.get(1)
        return if (existing != null) "$base?$existing" else base
    }

    suspend fun resolveStreams(contentId: String): List<ExtractorLink> {
        val s = ensureSession() ?: return emptyList()
        val entries = videoEntries(s, contentId)
        val links = ArrayList<ExtractorLink>()
        for (entry in entries) {
            val stream = applyLongHdnea(entry.url, entry.code)
            val type = if (stream.substringBefore("?").contains(".mpd", ignoreCase = true)) {
                ExtractorLinkType.DASH
            } else {
                ExtractorLinkType.M3U8
            }
            // Name is derived only from the language code: identical on every renewal so
            // StreamLinkRenewal can swap the URL without restarting playback.
            links += newExtractorLink(CustomLiveStreamApi.SOURCE, "${langLabel(entry.code)} FHD", stream, type) {
                referer = "$ORIGIN/"
                quality = Qualities.Unknown.value
                headers = mapOf(
                    "Origin" to ORIGIN,
                    "Referer" to "$ORIGIN/",
                    "User-Agent" to WEB_UA,
                )
            }
        }
        Log.i(TAG, "secondary resolve content=$contentId links=${links.size}")
        return links
    }

    fun contentIdFrom(url: String): String? = Regex("/live/(\\d+)").find(url)?.groupValues?.get(1)
}
