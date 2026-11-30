package com.lagradost.cloudstream3.providers.customlivestream

import android.webkit.CookieManager
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKeySync
import com.lagradost.cloudstream3.ui.browser.BrowserSettings
import org.json.JSONObject
import java.net.URI
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.text.SimpleDateFormat

/**
 * Provider-owned session storage.
 *
 * Once cookies have been loaded (by the browser importer or by a saved URL), this keeps a private
 * copy for this provider only. Valid saved cookies are re-installed into the shared WebView jar,
 * so the user does not have to paste or load anything again — even if the browser settings or
 * the WebView cookies were cleared in the meantime. Expired copies are never restored; they are
 * renewed from the user-supplied URL instead.
 */
object CustomLiveStreamSession {
    private const val COOKIE_URL_KEY = "customlivestream_cookie_url"
    private const val COOKIE_HEADER_KEY = "customlivestream_cookie_header"
    private const val LAST_REFRESH_KEY = "customlivestream_last_refresh_at"
    private const val SESSION_EXPIRY_KEY = "customlivestream_session_expiry"
    private const val MAIN = "https://www.hotstar.com"
    private const val DOMAIN = ".hotstar.com"
    private const val HOST = "hotstar.com"
    private val SESSION_URLS = listOf("$MAIN/", "https://hotstar.com/")
    private val SESSION_DOMAINS: List<String?> =
        listOf(null, ".hotstar.com", "hotstar.com", "www.hotstar.com")

    // Auto renewal only owns the account token cookies. Device/profile cookies are left untouched.
    private val TOKEN_COOKIES = listOf("userUP", "sessionUserUP")
    private const val MAX_AGE_SECONDS = 365L * 24 * 3600
    /** Tokens without an exp claim still need a horizon so renewal can stay armed. */
    private const val FALLBACK_SESSION_TTL_MS = 12 * 60 * 60 * 1000L

    private data class SubscriptionPlan(
        val name: String,
        val expiryText: String,
        val expiryMillis: Long,
        val adFree: Boolean,
    )

    /** URL entered once by the user; stored only for this provider. */
    var cookieUrl: String
        get() = getKey<String>(COOKIE_URL_KEY, defVal = "") ?: ""
        set(value) = setKeySync(COOKIE_URL_KEY, value.trim())

    /** Persisted timestamp of the last private session refresh. */
    var lastRefreshAt: Long
        get() = getKey(LAST_REFRESH_KEY, 0L) ?: 0L
        set(value) = setKeySync(LAST_REFRESH_KEY, value)

    /** Expiry decoded from the private session token, never from the cookie file timestamp. */
    var sessionExpiresAt: Long
        get() = getKey(SESSION_EXPIRY_KEY, 0L) ?: 0L
        set(value) = setKeySync(SESSION_EXPIRY_KEY, value)

    private fun jwtPayload(value: String): JSONObject? {
        val parts = value.split(".")
        if (parts.size < 2) return null
        return runCatching {
            val padded = parts[1] + "=".repeat((4 - parts[1].length % 4) % 4)
            val bytes = android.util.Base64.decode(
                padded,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING,
            )
            JSONObject(String(bytes, Charsets.UTF_8))
        }.getOrNull()
    }

    private fun jwtExpiryMillis(value: String): Long =
        jwtPayload(value)?.optLong("exp", 0L)?.times(1000L) ?: 0L

    /** Only a non-guest, unexpired account token may be restored or saved. */
    private fun isAccountToken(token: String): Boolean =
        token.isNotBlank() &&
            !CustomLiveStreamApi.isExpiredToken(token) &&
            !CustomLiveStreamApi.isGuestToken(token)

    /** Remembers a user-supplied URL seen in the browser importer for later renewal. */
    fun rememberCookieUrl(url: String) {
        val next = url.trim()
        if (next.isBlank() || cookieUrl.equals(next, ignoreCase = true)) return
        cookieUrl = next
        clearSavedCookies()
        lastRefreshAt = 0L
        sessionExpiresAt = 0L
    }

    /** Saves only the renewed account token cookies after a successful import. */
    fun captureCookies() {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val raw = runCatching { manager.getCookie("$MAIN/") }.getOrNull().orEmpty()
        val pairs = raw.split(";")
            .map { it.trim() }
            .filter { pair ->
                val name = pair.substringBefore("=").trim()
                pair.contains("=") && TOKEN_COOKIES.any { it.equals(name, ignoreCase = true) }
            }
            .filter { it.substringAfter("=").isNotBlank() }
        val chosenToken = pairs.firstOrNull { pair ->
            pair.substringBefore("=").trim().equals("userUP", ignoreCase = true) &&
                isAccountToken(pair.substringAfter("="))
        }?.substringAfter("=")?.trim().orEmpty()
        if (chosenToken.isBlank()) return

        val expiry = jwtExpiryMillis(chosenToken)
        val now = System.currentTimeMillis()
        if (expiry > 0L) {
            sessionExpiresAt = expiry
        } else if (sessionExpiresAt <= now) {
            sessionExpiresAt = now + FALLBACK_SESSION_TTL_MS
        }
        lastRefreshAt = now

        // Auto renewal only replaces token cookies. Device/profile cookies are not touched.
        val cleanPairs = linkedMapOf<String, String>()
        cleanPairs["userup"] = "userUP=$chosenToken"
        val sessionValue = pairs.firstOrNull { pair ->
            pair.substringBefore("=").trim().equals("sessionUserUP", ignoreCase = true)
        }?.substringAfter("=")?.trim().orEmpty()
        if (isAccountToken(sessionValue)) {
            cleanPairs["sessionuserup"] = "sessionUserUP=$sessionValue"
        }
        setKeySync(COOKIE_HEADER_KEY, cleanPairs.values.joinToString("; "))
    }

    /**
     * Manual extraction entry point. Reads the current inbuilt browser session and reports whether
     * a usable private copy was saved. Nothing is logged and nothing leaves the device.
     */
    fun captureBrowserCookies(): Boolean {
        captureCookies()
        return hasSavedCookies()
    }

    private fun currentSessionPairs(manager: CookieManager): List<Pair<String, String>> =
        SESSION_URLS.flatMap { url ->
            runCatching { manager.getCookie(url).orEmpty() }
                .getOrDefault("")
                .split(";")
                .map { it.trim() }
                .filter { it.contains("=") }
                .map { pair ->
                    pair.substringBefore("=").trim() to pair.substringAfter("=").trim()
                }
                .filter { (name, value) ->
                    value.isNotBlank() && TOKEN_COOKIES.any { it.equals(name, ignoreCase = true) }
                }
        }

    private fun hasBadSessionState(pairs: List<Pair<String, String>>): Boolean {
        val byName = LinkedHashMap<String, String>()
        pairs.forEach { (name, value) ->
            val key = name.lowercase()
            val existing = byName[key]
            if (existing != null && !existing.equals(value, ignoreCase = true)) return true
            if (existing == null) byName[key] = value
        }
        val userToken = byName["userup"].orEmpty()
        if (!isAccountToken(userToken)) return true
        val sessionToken = byName["sessionuserup"]
        if (sessionToken != null && !isAccountToken(sessionToken)) return true
        return false
    }

    private fun expireSessionCookies(manager: CookieManager) {
        TOKEN_COOKIES.forEach { name ->
            SESSION_URLS.forEach { url ->
                SESSION_DOMAINS.forEach { domain ->
                    val attributes = buildList {
                        add("$name=")
                        if (domain != null) add("Domain=$domain")
                        add("Path=/")
                        add("Max-Age=0")
                        add("Expires=Thu, 01 Jan 1970 00:00:00 GMT")
                    }
                    runCatching {
                        manager.setCookie(url, attributes.joinToString("; "))
                    }
                }
            }
        }
        runCatching { manager.flush() }
    }

    /** Re-installs only the saved token cookies before the provider makes any request. */
    fun restoreCookies() {
        val savedToken = savedUserToken()
        if (savedToken.isBlank()) return
        val tokenPairs = LinkedHashMap<String, String>()
        savedCookieHeader().split(";").map { it.trim() }.filter { it.contains("=") }
            .forEach { pair ->
                val name = pair.substringBefore("=").trim()
                val value = pair.substringAfter("=").trim()
                val key = name.lowercase()
                if (TOKEN_COOKIES.any { it.equals(name, ignoreCase = true) } &&
                    isAccountToken(value) && !tokenPairs.containsKey(key)
                ) {
                    val canonical = if (key == "userup") "userUP" else "sessionUserUP"
                    tokenPairs[key] = "$canonical=$value"
                }
            }
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val current = currentSessionPairs(manager)
        if (current.isNotEmpty() && !hasBadSessionState(current)) return

        // Replace only guest/expired token cookies. Device/profile cookies are left untouched.
        expireSessionCookies(manager)
        tokenPairs.values.forEach { pair ->
            runCatching {
                manager.setCookie(
                    "$MAIN/",
                    "$pair; Domain=$DOMAIN; Path=/; Max-Age=$MAX_AGE_SECONDS; Secure",
                )
            }
        }
        runCatching { manager.flush() }
    }

    /** Removes broken restored state so a fresh import is not shadowed by a duplicate. */
    fun clearStaleSessionCookies() {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val current = currentSessionPairs(manager)
        if (current.isNotEmpty() && !hasBadSessionState(current)) return
        expireSessionCookies(manager)
    }

    /** Current private cookie header, for internal use only. Never logged. */
    fun savedCookieHeader(): String =
        getKey<String>(COOKIE_HEADER_KEY, defVal = "").orEmpty()

    /** Exports every current inbuilt-browser cookie in the importer's Netscape format. */
    fun currentBrowserCookieNetscape(): String {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return ""
        val headers = SESSION_URLS.map { url ->
            runCatching { manager.getCookie(url) }.getOrDefault("").orEmpty()
        }
        return netscapeFromCookieHeaders(headers)
    }

    private fun netscapeFromCookieHeaders(headers: List<String>): String {
        val nowSeconds = System.currentTimeMillis() / 1000L
        val cookies = LinkedHashMap<String, Pair<String, String>>()
        headers.forEach { header ->
            header.split(";").map { it.trim() }.filter { it.contains("=") }.forEach { pair ->
                val name = pair.substringBefore("=").trim()
                val value = pair.substringAfter("=").trim()
                if (name.isBlank() || value.isBlank()) return@forEach
                val key = name.lowercase(Locale.US)
                val isToken = TOKEN_COOKIES.any { it.equals(name, ignoreCase = true) }
                if (isToken && !isAccountToken(value)) return@forEach
                val existing = cookies[key]
                if (existing == null || (isToken && !isAccountToken(existing.second))) {
                    cookies[key] = name to value
                }
            }
        }
        val userToken = cookies["userup"]?.second.orEmpty()
        if (userToken.isBlank()) return ""

        val tokenExpirySeconds =
            (jwtExpiryMillis(userToken) / 1000L).coerceAtLeast(nowSeconds + 3600L)
        val plan = bestSubscriptionPlan(userToken)
        val expiryDate = plan?.expiryText?.substringBefore("T").takeUnless { it.isNullOrBlank() }
            ?: utcDate(tokenExpirySeconds * 1000L)
        val rows = cookies.values.map { (name, value) ->
            val canonical = when (name.lowercase(Locale.US)) {
                "userup" -> "userUP"
                "sessionuserup" -> "sessionUserUP"
                else -> name
            }
            listOf(
                DOMAIN,
                "TRUE",
                "/",
                "TRUE",
                tokenExpirySeconds.toString(),
                canonical,
                value,
            ).joinToString("\t")
        }
        return buildString {
            append("# Netscape HTTP Cookie File\n")
            if (!plan?.name.isNullOrBlank()) append("# Plan: ${plan.name}\n")
            append("# Expiry: $expiryDate\n")
            rows.forEach { append(it).append('\n') }
        }
    }

    private fun bestSubscriptionPlan(token: String): SubscriptionPlan? {
        val subscriptions = jwtPayload(token)?.optJSONObject("subscriptions") ?: return null
        val plans = ArrayList<SubscriptionPlan>()

        fun scan(node: JSONObject, depth: Int) {
            if (depth > 4) return
            for (key in node.keys()) {
                val value = node.opt(key) ?: continue
                if (value !is JSONObject) continue
                val status = value.optString("status", "")
                val expiry = value.optString("expiry", "")
                if (status.equals("S", ignoreCase = true) && expiry.isNotBlank()) {
                    plans += SubscriptionPlan(
                        name = key,
                        expiryText = expiry,
                        expiryMillis = parseIsoMillis(expiry),
                        adFree = value.optString("showAds", "") == "0",
                    )
                }
                scan(value, depth + 1)
            }
        }
        scan(subscriptions, 0)
        return plans.sortedWith(
            compareByDescending<SubscriptionPlan> { it.adFree }
                .thenByDescending { it.expiryMillis },
        ).firstOrNull()
    }

    private fun parseIsoMillis(value: String): Long {
        for (pattern in listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )) {
            runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(value)?.time
            }.getOrNull()?.let { return it }
        }
        return 0L
    }

    private fun utcDate(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(millis))

    private fun savedUserToken(): String =
        savedCookieHeader().split(";")
            .map { it.trim() }
            .filter { it.startsWith("userUP=", ignoreCase = true) }
            .map { it.substringAfter("=").trim() }
            .firstOrNull { isAccountToken(it) }
            .orEmpty()

    /** Page loaded by the setup-free silent session refresh. */
    fun homeUrl(): String = MAIN

    /** User-supplied URLs in priority order: provider field, then browser field. */
    fun renewalUrls(): List<String> = buildList {
        cookieUrl.takeIf { it.isNotBlank() }?.let { add(it) }
        runCatching { BrowserSettings.cookieImportUrl }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { add(it) }
    }.distinctBy { it.trim() }

    /** True for inbuilt-browser pages that can carry this provider's login session. */
    fun isProviderUrl(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        return host.equals(HOST, ignoreCase = true) ||
            host.endsWith(".$HOST", ignoreCase = true)
    }

    /** A saved copy only counts as usable when it holds a live account token. */
    fun hasSavedCookies(): Boolean = savedUserToken().isNotBlank()

    /** Drops the private cookie copy when the user replaces or clears the cookie URL. */
    fun clearSavedCookies() {
        setKeySync(COOKIE_HEADER_KEY, "")
    }

    /** Removes the plugin's URL and cookie copy entirely. */
    fun clear() {
        setKeySync(COOKIE_URL_KEY, "")
        setKeySync(LAST_REFRESH_KEY, 0L)
        setKeySync(SESSION_EXPIRY_KEY, 0L)
        clearSavedCookies()
    }
}
