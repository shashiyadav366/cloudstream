package com.lagradost.cloudstream3.ui.player

import android.net.Uri
import com.lagradost.cloudstream3.utils.ExtractorLink

/**
 * Pure decision helpers for the legitimate re-resolution of an expired authorized stream.
 * [ExtractorLink] uses identity equality, so freshness has to be compared on fields.
 */
object StreamLinkRenewal {
    /** Same logical stream slot (provider, display name, kind) in the link list. */
    fun matchesIdentity(current: ExtractorLink, candidate: ExtractorLink): Boolean =
        candidate.source == current.source &&
                candidate.name == current.name &&
                candidate.type == current.type

    /** The candidate carries a genuinely new URL or new request headers. */
    fun isFresher(current: ExtractorLink, candidate: ExtractorLink): Boolean =
        candidate.url != current.url ||
                candidate.headers != current.headers ||
                candidate.referer != current.referer

    /** First re-resolved link that occupies the same slot with new credentials, if any. */
    fun pickFreshCandidate(
        current: ExtractorLink,
        candidates: List<ExtractorLink>,
    ): ExtractorLink? = candidates.firstOrNull {
        matchesIdentity(current, it) && isFresher(current, it)
    }

    /**
     * Expiry of a signed URL in epoch milliseconds, or null when the URL is not one we can
     * safely reason about. Covers CloudFront/AIV (`Expires` + `Signature`/`Key-Pair-Id`),
     * nginx-style (`expires` + `md5`) and Akamai tokens (`hdnea`/`hdnts` with `exp=`). Also
     * recognizes common signed expiry params (`exp`, `expires`, `expiry`, `se`, `ts`, `e`) in
     * Unix seconds/milliseconds or ISO-8601 form when there is recognizable signed context.
     * Query parameter names are compared without regard to case because providers are inconsistent.
     */
    fun signedExpiryMillis(url: String): Long? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        // Opaque URIs (intent:, data:, mailto:, "https:opaque", ...) have no query component.
        // android.net.Uri throws UnsupportedOperationException for every query accessor on them,
        // so treat them as "not a signed URL we can reason about" instead of crashing playback.
        if (!uri.isHierarchical) return null
        val names = uri.queryParameterNames.orEmpty()

        // Akamai tokens pack st/exp/acl/hmac into one query value, e.g. a signed live stream:
        // ?hdnea=st=1795229100~exp=1795230900~acl=/*~hmac=...
        for (tokenName in arrayOf("hdnea", "hdnts")) {
            expiryFromToken(uri.getQueryParameter(tokenName))?.let { return it }
        }

        val expiryName = names.firstOrNull(::isExpiryParamName) ?: return null
        val hasSignedContext = names.any(::isSignedContextParamName)
        if (!hasSignedContext) return null

        val rawValue = uri.getQueryParameter(expiryName)?.takeIf { it.isNotBlank() } ?: return null
        return parseExpiryValue(rawValue)
    }

    private fun isExpiryParamName(name: String): Boolean =
        name.equals("Expires", ignoreCase = true) ||
                name.equals("expires", ignoreCase = true) ||
                name.equals("expire", ignoreCase = true) ||
                name.equals("expiry", ignoreCase = true) ||
                name.equals("exp", ignoreCase = true) ||
                name.equals("se", ignoreCase = true) ||
                name.equals("ts", ignoreCase = true) ||
                name.equals("e", ignoreCase = true)

    private fun isSignedContextParamName(name: String): Boolean =
        name.equals("Signature", ignoreCase = true) ||
                name.equals("sig", ignoreCase = true) ||
                name.equals("md5", ignoreCase = true) ||
                name.equals("token", ignoreCase = true) ||
                name.equals("x-amz-signature", ignoreCase = true) ||
                name.equals("Key-Pair-Id", ignoreCase = true) ||
                name.equals("hdnea", ignoreCase = true) ||
                name.equals("hdnts", ignoreCase = true) ||
                name.equals("hmac", ignoreCase = true) ||
                name.equals("Policy", ignoreCase = true) ||
                name.equals("st", ignoreCase = true) ||
                name.equals("sp", ignoreCase = true) ||
                name.equals("sv", ignoreCase = true) ||
                name.equals("sr", ignoreCase = true)

    private fun parseExpiryValue(raw: String): Long? {
        raw.toLongOrNull()?.let { return normalizeEpoch(it) }

        val trimmed = raw.trim()
        runCatching { java.time.Instant.parse(trimmed).toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { java.time.OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }
            .getOrNull()?.let { return it }
        return null
    }

    private fun expiryFromToken(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        for (part in value.split('~', '|', '&', ';')) {
            val trimmed = part.trim()
            if (!trimmed.startsWith("exp=", ignoreCase = true) &&
                !trimmed.startsWith("expires=", ignoreCase = true)
            ) continue
            val raw = trimmed.substringAfter('=').toLongOrNull() ?: continue
            normalizeEpoch(raw)?.let { return it }
        }
        return null
    }

    private fun normalizeEpoch(raw: Long): Long? = when {
        // Already milliseconds.
        raw > 1_000_000_000_000L -> raw
        // Unix seconds (CloudFront, nginx, Akamai, most CDNs).
        raw > 1_000_000_000L -> raw * 1000L
        else -> null
    }

    /**
     * Proactive candidate: same stream slot, genuinely different URL and a later, still-valid
     * expiry. A candidate without a readable expiry is rejected — swapping a known short-lived
     * URL for an unknown one would only move the failure later.
     */
    fun pickFreshProactiveCandidate(
        current: ExtractorLink,
        candidates: List<ExtractorLink>,
        now: Long = System.currentTimeMillis(),
    ): ExtractorLink? {
        val currentExpiry = signedExpiryMillis(current.url) ?: return null
        val fresh = candidates.filter { candidate ->
            if (!matchesIdentity(current, candidate) || !isFresher(current, candidate)) {
                return@filter false
            }
            val candidateExpiry = signedExpiryMillis(candidate.url) ?: return@filter false
            candidateExpiry > currentExpiry && candidateExpiry > now
        }
        // Prefer a candidate on the same host/path: its credentials can be swapped in place,
        // so playback continues without the reload a CDN host change requires.
        return fresh.minByOrNull { if (isSameLocation(current.url, it.url)) 0 else 1 }
    }

    /** Same scheme/host/path, i.e. the URL can be re-pointed without reloading the source. */
    private fun isSameLocation(first: String, second: String): Boolean {
        val a = runCatching { Uri.parse(first) }.getOrNull() ?: return false
        val b = runCatching { Uri.parse(second) }.getOrNull() ?: return false
        return a.scheme == b.scheme && a.host == b.host && a.path == b.path
    }

    /**
     * Links saved before the provider exposed a token have no readable expiry to compare. Accept
     * any still-valid fresh URL in the same slot; after it is installed the normal expiry-aware
     * scheduling takes over.
     */
    fun pickFreshProactiveCandidateWithoutExpiry(
        current: ExtractorLink,
        candidates: List<ExtractorLink>,
        now: Long = System.currentTimeMillis(),
    ): ExtractorLink? = candidates.firstOrNull { candidate ->
        matchesIdentity(current, candidate) &&
                isFresher(current, candidate) &&
                (signedExpiryMillis(candidate.url) ?: 0L) > now
    }

    /**
     * Checkpoints before the signed URL dies. Several attempts are intentional: some sites only
     * expose the next token shortly before expiry, and a failed scrape must not be fatal while
     * the current URL is still usable. The reactive 401/403 path remains the final fallback.
     */
    fun proactiveRefreshTimes(
        expiryMillis: Long,
        now: Long = System.currentTimeMillis(),
    ): List<Long> {
        val remaining = expiryMillis - now
        if (remaining <= PROACTIVE_MIN_REMAINING_MS) return emptyList()

        val absolute = PROACTIVE_LEAD_TIMES_MS
            .map { expiryMillis - it }
            .filter { it - now >= PROACTIVE_MIN_FIRST_DELAY_MS }
            .distinct()
        if (absolute.isNotEmpty()) return absolute

        // Very short-lived links: spread a few checks across the remaining lifetime, always
        // leaving a few seconds of slack before the URL actually expires.
        return listOf(0.5, 0.75, 0.9)
            .map { now + (remaining * it).toLong() }
            .filter {
                it - now >= PROACTIVE_MIN_FIRST_DELAY_MS &&
                        expiryMillis - it >= PROACTIVE_MIN_LAST_LEAD_MS
            }
            .distinct()
    }

    // A 5-minute lead fires immediately for the short-lived tokens these CDNs hand out, which
    // turns a healthy first open into an unnecessary second load. Refresh later instead.
    private val PROACTIVE_LEAD_TIMES_MS = longArrayOf(90_000L, 30_000L, 10_000L)
    private const val PROACTIVE_MIN_REMAINING_MS = 30_000L
    private const val PROACTIVE_MIN_FIRST_DELAY_MS = 5_000L
    private const val PROACTIVE_MIN_LAST_LEAD_MS = 5_000L
}

/**
 * Bounds proactive signed-URL refreshes independently of [StreamRenewalBudget]: a proactive
 * miss is not a playback error and must not exhaust the reactive budget. One success resets the
 * budget for the newly installed URL.
 */
class ProactiveRefreshBudget(
    private val maxAttemptsPerUrl: Int = MAX_ATTEMPTS_PER_URL,
    private val minAttemptIntervalMs: Long = MIN_ATTEMPT_INTERVAL_MS,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var targetUrl: String? = null
    private var attemptsForUrl = 0
    private var lastAttemptAt: Long? = null

    fun tryBeginAttempt(url: String): Boolean {
        val time = now()
        if (targetUrl != url) {
            targetUrl = url
            attemptsForUrl = 0
            lastAttemptAt = null
        }
        if (attemptsForUrl >= maxAttemptsPerUrl) return false
        val last = lastAttemptAt
        if (last != null && time - last < minAttemptIntervalMs) return false
        attemptsForUrl++
        lastAttemptAt = time
        return true
    }

    fun recordRenewed(newUrl: String) {
        targetUrl = newUrl
        attemptsForUrl = 0
        lastAttemptAt = null
    }

    companion object {
        const val MAX_ATTEMPTS_PER_URL = 3
        const val MIN_ATTEMPT_INTERVAL_MS = 45_000L
    }
}

/**
 * Bounds how often automatic re-resolution may start, so a misbehaving provider can
 * never cause an error/renewal loop:
 *  - at most [maxAttemptsPerUrl] attempts per expired URL,
 *  - at most [maxRapidFailures] attempts inside [rapidFailureWindowMs] (global hard bound,
 *    also covers providers that hand out a different URL on every attempt),
 *  - at least [minAttemptIntervalMs] between consecutive attempts.
 *
 * A successful renewal ([recordRenewed]) starts a fresh per-URL budget and lifts the
 * interval guard, while past failure timestamps are kept — a stream that keeps dying
 * quickly still hits the rapid-failure bound.
 *
 * All time handling goes through [now] so tests can drive a fake clock.
 */
class StreamRenewalBudget(
    private val maxAttemptsPerUrl: Int = MAX_ATTEMPTS_PER_URL,
    private val rapidFailureWindowMs: Long = RAPID_FAILURE_WINDOW_MS,
    private val maxRapidFailures: Int = MAX_RAPID_FAILURES,
    private val minAttemptIntervalMs: Long = MIN_ATTEMPT_INTERVAL_MS,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var targetUrl: String? = null
    private var attemptsForUrl = 0
    private var lastAttemptAt: Long? = null
    private val recentAttempts = ArrayDeque<Long>()

    /**
     * Returns true if one more automatic re-resolution may start for [url], recording the
     * attempt. False means the original playback error must be surfaced to the user.
     */
    fun tryBeginAttempt(url: String): Boolean {
        val time = now()
        prune(time)

        if (targetUrl != url) {
            targetUrl = url
            attemptsForUrl = 0
        }

        if (attemptsForUrl >= maxAttemptsPerUrl) return false
        val last = lastAttemptAt
        if (last != null && time - last < minAttemptIntervalMs) return false
        if (recentAttempts.size >= maxRapidFailures) return false

        attemptsForUrl++
        lastAttemptAt = time
        recentAttempts.addLast(time)
        return true
    }

    /** A renewal succeeded: clean per-URL budget for [newUrl], failure debounce lifted. */
    fun recordRenewed(newUrl: String) {
        targetUrl = newUrl
        attemptsForUrl = 0
        lastAttemptAt = null
    }

    private fun prune(time: Long) {
        while (recentAttempts.isNotEmpty() && time - recentAttempts.first() > rapidFailureWindowMs) {
            recentAttempts.removeFirst()
        }
    }

    companion object {
        const val MAX_ATTEMPTS_PER_URL = 2
        const val RAPID_FAILURE_WINDOW_MS = 90_000L
        const val MAX_RAPID_FAILURES = 3
        const val MIN_ATTEMPT_INTERVAL_MS = 10_000L
    }
}
