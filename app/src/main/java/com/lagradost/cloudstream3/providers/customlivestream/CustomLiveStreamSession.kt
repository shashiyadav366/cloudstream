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
import java.util.UUID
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
    private const val GUEST_TOKEN_KEY = "customlivestream_guest_token"
    private const val GUEST_EXPIRY_KEY = "customlivestream_guest_expiry"
    private const val GUEST_BOOTSTRAP_KEY = "customlivestream_guest_bootstrap_at"
    private const val DEVICE_ID_KEY = "customlivestream_device_id"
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

    @Volatile
    private var cachedDeviceId: String? = null

    /**
     * Stable per-install device identifier. The site treats a changing `x-hs-device-id` as a new
     * device on every request, which looks like account sharing. One id is generated on first use
     * and reused for the life of the install.
     *
     * The in-memory cache keeps the id stable even if the preference store is not reachable yet.
     */
    @Synchronized
    private fun loadOrCreateDeviceId(): String {
        cachedDeviceId?.let { return it }
        val stored = getKey<String>(DEVICE_ID_KEY, defVal = "") ?: ""
        val id = stored.ifBlank {
            UUID.randomUUID().toString().also { setKeySync(DEVICE_ID_KEY, it) }
        }
        cachedDeviceId = id
        return id
    }

    internal val deviceId: String
        get() = loadOrCreateDeviceId()

    private fun jwtExpiryMillis(value: String): Long =
        CustomLiveStreamToken.expiryMillis(value)

    /** Only a non-guest, unexpired account token may be restored or saved. */
    private fun isAccountToken(token: String): Boolean =
        token.isNotBlank() &&
            !CustomLiveStreamApi.isExpiredToken(token) &&
            !CustomLiveStreamApi.isGuestToken(token)

    /**
     * Persisted guest token. It lives in its own private key, never in the shared cookie jar and
     * never in a portable backup, so it cannot overwrite or mix with an account login. Keeping it
     * across launches means a guest session is created once instead of on every app start.
     */
    private var guestTokenValue: String
        get() = getKey<String>(GUEST_TOKEN_KEY, defVal = "") ?: ""
        set(value) = setKeySync(GUEST_TOKEN_KEY, value.trim())

    /**
     * Persisted expiry of the guest token (JWT exp, or issue time + fallback TTL
     * when the token has no exp claim). Mirrors the account [sessionExpiresAt]:
     * renewal scheduling and reuse decisions must not treat a guest token as
     * valid forever just because it carries no exp claim.
     */
    var guestTokenExpiresAt: Long
        get() = getKey(GUEST_EXPIRY_KEY, 0L) ?: 0L
        set(value) = setKeySync(GUEST_EXPIRY_KEY, value)

    /** A persisted guest token that is still usable, or empty. */
    fun savedGuestToken(): String {
        val value = guestTokenValue
        if (value.isBlank()) return ""
        if (!CustomLiveStreamApi.isGuestToken(value)) return ""
        if (CustomLiveStreamApi.isExpiredToken(value)) return ""
        // Legacy installs saved the token before its expiry was persisted:
        // treat unknown expiry as expired so a fresh, tracked token is minted.
        if (guestTokenExpiresAt <= System.currentTimeMillis()) return ""
        return value
    }

    /** Saves a newer guest token. Older/expired copies are ignored so a late response cannot win. */
    fun storeGuestToken(token: String): Boolean {
        val value = token.trim()
        if (value.isBlank() || !CustomLiveStreamApi.isGuestToken(value)) return false
        if (CustomLiveStreamApi.isExpiredToken(value)) return false
        val previous = guestTokenValue
        val previousExpiry = jwtExpiryMillis(previous)
        val newExpiry = jwtExpiryMillis(value)
        if (previousExpiry > 0L && (newExpiry == 0L || newExpiry < previousExpiry)) return false
        if (value == previous) {
            // Backfill the persisted expiry for tokens saved before it was tracked.
            if (guestTokenExpiresAt <= 0L) {
                guestTokenExpiresAt = if (newExpiry > 0L) {
                    newExpiry
                } else {
                    System.currentTimeMillis() + FALLBACK_SESSION_TTL_MS
                }
            }
            return false
        }
        guestTokenValue = value
        guestTokenExpiresAt = if (newExpiry > 0L) {
            newExpiry
        } else {
            System.currentTimeMillis() + FALLBACK_SESSION_TTL_MS
        }
        return true
    }

    /**
     * Last automatic guest-session bootstrap attempt. Persisted so a device whose WebView cannot
     * complete the handshake does not pay the timeout again on every cold start.
     */
    var guestBootstrapAt: Long
        get() = getKey(GUEST_BOOTSTRAP_KEY, 0L) ?: 0L
        set(value) = setKeySync(GUEST_BOOTSTRAP_KEY, value)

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
        // Read both the www and apex hosts: a host-only cookie on one host must not hide the
        // account token the other host is using.
        val pairs = currentSessionPairs(manager)
        val chosenToken = pairs
            .filter { (name, _) -> name.equals("userUP", ignoreCase = true) }
            .map { (_, value) -> value }
            .filter { isAccountToken(it) }
            .maxByOrNull { jwtExpiryMillis(it) }
            .orEmpty()
        if (chosenToken.isBlank()) return

        val expiry = jwtExpiryMillis(chosenToken)
        // The private copy can still hold a later-expiring token (for example after a rotation
        // was saved only privately). Keep that copy, but never force it over the live jar: the
        // cookie this device is currently logged in with always wins. The saved copy is only
        // re-installed when the live jar has none (see restoreCookies).
        if (jwtExpiryMillis(savedUserToken()) > expiry) {
            return
        }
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
        val sessionValue = pairs
            .filter { (name, _) -> name.equals("sessionUserUP", ignoreCase = true) }
            .map { (_, value) -> value }
            .filter { isAccountToken(it) }
            .maxByOrNull { jwtExpiryMillis(it) }
            .orEmpty()
        if (sessionValue.isNotBlank()) {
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
        // Only a missing/guest/expired userUP is fatal. Duplicate values across cookie paths are
        // common and must never make the app wipe an otherwise valid login.
        val userTokens = pairs.filter { (name, _) -> name.equals("userUP", ignoreCase = true) }
            .map { (_, value) -> value }
            .filter { it.isNotBlank() }
        return userTokens.none { isAccountToken(it) }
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

    /**
     * Re-installs only the saved token cookies before the provider makes any request.
     *
     * A live jar holding a usable account token is always kept (unless [force] is set): the
     * saved copy is only installed when the jar has no usable login. This matters after the
     * site (or a background refresh) rotates the account token, and after a backup restore:
     * neither may swap the account this device is logged in with.
     */
    fun restoreCookies(force: Boolean = false) {
        val savedToken = savedUserToken()
        if (savedToken.isBlank()) return
        val bestPairs = LinkedHashMap<String, Triple<String, String, Long>>()
        savedCookieHeader().split(";").map { it.trim() }.filter { it.contains("=") }
            .forEach { pair ->
                val name = pair.substringBefore("=").trim()
                val value = pair.substringAfter("=").trim()
                val key = name.lowercase(Locale.US)
                if (TOKEN_COOKIES.any { it.equals(name, ignoreCase = true) } &&
                    isAccountToken(value)
                ) {
                    val canonical = if (key == "userup") "userUP" else "sessionUserUP"
                    val expiry = jwtExpiryMillis(value)
                    val existing = bestPairs[key]
                    if (existing == null || expiry > existing.third) {
                        bestPairs[key] = Triple(canonical, value, expiry)
                    }
                }
            }
        val tokenPairs = bestPairs.mapValues { (_, triple) -> "${triple.first}=${triple.second}" }
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val current = currentSessionPairs(manager)
        val savedExpiry = jwtExpiryMillis(savedToken)
        // The live jar already holds this device's login (a usable, non-guest, unexpired
        // account token). Keep it whatever the saved copy's expiry: a restore must never swap
        // the account this device is logged in with. Realign the renewal alarm with the token
        // actually in use instead.
        val liveAccountToken = current
            .filter { (name, _) -> name.equals("userUP", ignoreCase = true) }
            .map { (_, value) -> value }
            .filter { isAccountToken(it) }
            .maxByOrNull { jwtExpiryMillis(it) }
            .orEmpty()
        if (!force && liveAccountToken.isNotBlank()) {
            val liveExpiry = jwtExpiryMillis(liveAccountToken)
            if (liveExpiry > 0L && liveExpiry != sessionExpiresAt) {
                sessionExpiresAt = liveExpiry
            }
            return
        }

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
        if (savedExpiry > 0L) sessionExpiresAt = savedExpiry
    }

    /**
     * Persists a token rotated by the site itself (the BFF returns it as
     * `x-hs-updatedusertoken`). This is the automatic renewal path: the account session is
     * replaced before it expires, without asking the user to log in again.
     *
     * Guest rotations are routed to the separate guest store, so they can never overwrite an
     * account session.
     *
     * @return true when a newer token was stored.
     */
    fun storeRotatedToken(token: String): Boolean {
        val value = token.trim()
        if (value.isBlank() || CustomLiveStreamApi.isExpiredToken(value)) return false
        // Guest rotations belong to the separate guest store; they must never touch the account
        // cookie copy. Account rotations continue through the existing path below.
        if (CustomLiveStreamApi.isGuestToken(value)) return storeGuestToken(value)
        val previous = savedUserToken()
        val newExpiry = jwtExpiryMillis(value)
        val previousExpiry = jwtExpiryMillis(previous)
        // Only accept a token that is at least as long-lived as the stored one. A response from
        // an older request can arrive after a newer rotation and must not shorten the session.
        if (previousExpiry > 0L && (newExpiry == 0L || newExpiry < previousExpiry)) return false
        if (value == previous) return false

        val pairs = LinkedHashMap<String, String>()
        savedCookieHeader().split(";").map { it.trim() }.filter { it.contains("=") }
            .forEach { pair ->
                val name = pair.substringBefore("=").trim()
                val pairValue = pair.substringAfter("=").trim()
                val key = name.lowercase(Locale.US)
                if (TOKEN_COOKIES.any { it.equals(name, ignoreCase = true) } &&
                    isAccountToken(pairValue) && !pairs.containsKey(key)
                ) {
                    val canonical = if (key == "userup") "userUP" else "sessionUserUP"
                    pairs[key] = "$canonical=$pairValue"
                }
            }
        pairs["userup"] = "userUP=$value"

        setKeySync(COOKIE_HEADER_KEY, pairs.values.joinToString("; "))
        val expiry = jwtExpiryMillis(value)
        val now = System.currentTimeMillis()
        sessionExpiresAt = if (expiry > 0L) expiry else now + FALLBACK_SESSION_TTL_MS
        lastRefreshAt = now

        // Install the rotated token into the live WebView jar straight away. Requests read the
        // token back from CookieManager, so saving only the private copy would keep sending the
        // token the server just replaced.
        runCatching {
            val manager = CookieManager.getInstance()
            expireSessionCookies(manager)
            pairs.values.forEach { pair ->
                manager.setCookie(
                    "$MAIN/",
                    "$pair; Domain=$DOMAIN; Path=/; Max-Age=$MAX_AGE_SECONDS; Secure",
                )
            }
            manager.flush()
        }
        return true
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
        val subscriptions = CustomLiveStreamToken.json(token)?.optJSONObject("subscriptions")
            ?: return null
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
            .filter { isAccountToken(it) }
            .maxByOrNull { jwtExpiryMillis(it) }
            .orEmpty()

    /** Page loaded by the setup-free silent session refresh. */
    fun homeUrl(): String = MAIN

    /** Cookie-jar URLs covering every host the site uses for its session. */
    fun cookieJarUrls(): List<String> = SESSION_URLS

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

    /** True when the shared WebView jar holds a usable account login. */
    fun hasAccountToken(): Boolean {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
        return currentSessionPairs(manager).any { (name, value) ->
            name.equals("userUP", ignoreCase = true) && isAccountToken(value)
        }
    }

    /**
     * Installs a renewed guest token into the shared jar.
     *
     * The player merges the WebView jar into every stream request, and jar cookies override
     * the request's own Cookie header. Saving a renewed guest token only privately would
     * therefore keep sending the previous guest identity. A usable account login always
     * wins; only guest/expired copies are replaced.
     */
    fun installGuestToken(token: String) {
        if (token.isBlank() || !CustomLiveStreamApi.isGuestToken(token)) return
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        if (hasAccountToken()) return
        runCatching {
            manager.setCookie(
                "$MAIN/",
                "userUP=$token; Domain=$DOMAIN; Path=/; Max-Age=$MAX_AGE_SECONDS; Secure",
            )
            manager.flush()
        }
    }

    /**
     * Expires the cookies a stale guest identity left in the shared WebView jar.
     *
     * This is the automatic version of clearing the browser data by hand: the player sends
     * these cookies with every stream request, so a CDN refusal (HTTP 429) survives any
     * number of renewals while they stay. Never touches the jar while a valid account login
     * is present - that session is renewed by the token rotation path instead.
     */
    fun expireGuestBrowserCookies(streamUrl: String? = null) {
        if (hasAccountToken()) return
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val urls = buildList {
            addAll(SESSION_URLS)
            streamUrl?.takeIf { isProviderUrl(it) }?.let { add(it) }
        }
        val streamHost = streamUrl
            ?.let { runCatching { URI(it).host }.getOrNull() }
            ?.trimEnd('.')
            ?.takeIf { it.isNotBlank() }
        val names = urls.flatMap { url ->
            runCatching { manager.getCookie(url) }.getOrNull().orEmpty()
                .split(';')
                .map { it.trim().substringBefore('=').trim() }
                .filter { it.isNotEmpty() }
        }.toSortedSet()
        if (names.isEmpty()) return
        val expired = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
        names.forEach { name ->
            SESSION_DOMAINS.forEach { domain ->
                val domainPart = domain?.let { "; Domain=$it" }.orEmpty()
                runCatching { manager.setCookie(MAIN, "$name=; $expired$domainPart") }
            }
            if (streamHost != null) {
                runCatching { manager.setCookie("https://$streamHost/", "$name=; $expired") }
                runCatching {
                    manager.setCookie("https://$streamHost/", "$name=; $expired; Domain=$streamHost")
                }
            }
        }
        runCatching { manager.flush() }
    }

    /** Forgets the private guest copy so the next resolution mints a fresh identity. */
    fun resetGuestToken() {
        setKeySync(GUEST_TOKEN_KEY, "")
        setKeySync(GUEST_EXPIRY_KEY, 0L)
        setKeySync(GUEST_BOOTSTRAP_KEY, 0L)
    }

    /** Drops the private cookie copy when the user replaces or clears the cookie URL. */
    fun clearSavedCookies() {
        setKeySync(COOKIE_HEADER_KEY, "")
    }

    /** Removes the plugin's URL, account cookie copy and guest session entirely. */
    fun clear() {
        setKeySync(COOKIE_URL_KEY, "")
        setKeySync(LAST_REFRESH_KEY, 0L)
        setKeySync(SESSION_EXPIRY_KEY, 0L)
        setKeySync(GUEST_TOKEN_KEY, "")
        setKeySync(GUEST_EXPIRY_KEY, 0L)
        setKeySync(GUEST_BOOTSTRAP_KEY, 0L)
        clearSavedCookies()
    }
}
