package com.lagradost.cloudstream3.ui.browser

import android.net.Uri
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

data class SponsorSegment(
    val start: Float,
    val end: Float,
    val videoDuration: Float?,
)

/**
 * SponsorBlock lookup for YouTube pages shown in the in-app browser.
 *
 * The hash-prefix endpoint sends only the first four characters of the video id hash, so the
 * server does not learn exactly which video is being watched. Segments are community submitted:
 * only "skip" segments with a non-negative score (or a locked vote) are applied, and segments
 * whose recorded duration differs from the actual video are ignored by the injected script.
 */
object SponsorBlock {
    const val ATTRIBUTION = "Sponsor segments provided by SponsorBlock (sponsor.ajay.app)"

    private const val API_BASE = "https://sponsor.ajay.app/api/skipSegments/"
    private val videoIdRegex = Regex("^[A-Za-z0-9_-]{11}$")
    private val categories = listOf(
        "sponsor", "selfpromo", "interaction", "intro", "outro", "preview", "music_offtopic", "filler"
    )

    fun videoIdFromUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return null

        val candidate = when (host) {
            "youtu.be" -> uri.pathSegments.firstOrNull()
            "youtube.com", "m.youtube.com", "music.youtube.com" -> when {
                uri.path?.startsWith("/watch") == true -> uri.getQueryParameter("v")
                uri.path?.startsWith("/shorts/") == true -> uri.pathSegments.getOrNull(1)
                uri.path?.startsWith("/embed/") == true -> uri.pathSegments.getOrNull(1)
                uri.path?.startsWith("/live/") == true -> uri.pathSegments.getOrNull(1)
                else -> null
            }
            else -> null
        }
        return candidate?.takeIf(videoIdRegex::matches)
    }

    suspend fun segmentsFor(videoId: String): List<SponsorSegment> {
        if (!videoIdRegex.matches(videoId)) return emptyList()
        return try {
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(videoId.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(Locale.ROOT, it) }
                .take(4)
            val query = buildString {
                append("?categories=").append(encode(JSONArray(categories).toString()))
                append("&actionTypes=").append(encode(JSONArray(listOf("skip")).toString()))
            }
            val body = app.get(API_BASE + hash + query).text
            val groups = JSONArray(body)
            val result = mutableListOf<SponsorSegment>()

            for (index in 0 until groups.length()) {
                val group = groups.optJSONObject(index) ?: continue
                if (group.optString("videoID", "") != videoId) continue
                val entries = group.optJSONArray("segments") ?: continue
                for (entryIndex in 0 until entries.length()) {
                    val entry = entries.optJSONObject(entryIndex) ?: continue
                    if (entry.optString("actionType", "skip") != "skip") continue
                    val votes = entry.optInt("votes", 0)
                    val locked = entry.optInt("locked", 0) == 1
                    if (votes < 0 && !locked) continue

                    val times = entry.optJSONArray("segment") ?: continue
                    if (times.length() < 2) continue
                    val start = times.optDouble(0, Double.NaN).toFloat()
                    val end = times.optDouble(1, Double.NaN).toFloat()
                    if (!start.isFinite() || !end.isFinite() || end <= start) continue

                    val duration = entry.optDouble("videoDuration", -1.0)
                        .takeIf { it.isFinite() && it > 0.0 }
                        ?.toFloat()
                    result += SponsorSegment(start, end, duration)
                }
            }
            result
        } catch (t: Throwable) {
            // 404 means nobody submitted segments; it is not an error worth showing.
            logError(t)
            emptyList()
        }
    }

    /** Installed in the page after segments arrive. No JavaScript bridge is exposed. */
    fun skipScript(videoId: String, segments: List<SponsorSegment>): String {
        val data = JSONArray(segments.map { segment ->
            JSONArray(
                listOf(
                    segment.start,
                    segment.end,
                    segment.videoDuration ?: -1f,
                )
            )
        }).toString()

        return """
            (function () {
              var key = ${JSONObject.quote(videoId)};
              var segments = $data;
              if (window.__csSponsorBlockVideo === key) return;
              window.__csSponsorBlockVideo = key;
              var skipped = {};
              function tick() {
                try {
                  var video = document.querySelector('video');
                  if (video) {
                    var duration = video.duration;
                    for (var i = 0; i < segments.length; i++) {
                      var item = segments[i];
                      var start = Number(item[0]);
                      var end = Number(item[1]);
                      var submittedDuration = Number(item[2]);
                      if (submittedDuration > 0 && isFinite(duration) && Math.abs(duration - submittedDuration) > 2) continue;
                      if (video.currentTime >= start && video.currentTime < end) {
                        if (!skipped[i]) {
                          skipped[i] = true;
                          try {
                            video.currentTime = end + 0.05;
                            var promise = video.play();
                            if (promise && promise.catch) promise.catch(function () {});
                          } catch (e) { }
                        }
                      } else if (video.currentTime < start) {
                        skipped[i] = false;
                      }
                    }
                  }
                } catch (e) { }
                setTimeout(tick, 250);
              }
              tick();
            })();
        """.trimIndent()
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
}
