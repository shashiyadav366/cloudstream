package com.lagradost.cloudstream3.providers.customlivestream

import android.webkit.CookieManager
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKeySync
import org.json.JSONObject

/**
 * Provider-owned session storage.
 *
 * Once cookies have been loaded (by the browser importer or by a saved URL), this keeps a private
 * copy for this provider only. Every time the provider is opened the cookies are re-installed into
 * the shared WebView jar, so the user does not have to paste or load anything again — even if the
 * browser settings or the WebView cookies were cleared in the meantime.
 */
object CustomLiveStreamSession {
    private const val COOKIE_URL_KEY = "customlivestream_cookie_url"
    private const val COOKIE_HEADER_KEY = "customlivestream_cookie_header"
    private const val LAST_REFRESH_KEY = "customlivestream_last_refresh_at"
    private const val SESSION_EXPIRY_KEY = "customlivestream_session_expiry"
    private const val MAIN = "https://www.hotstar.com"
    private const val DOMAIN = ".hotstar.com"

    // Only session-critical cookies are kept. Never log their values.
    private val KEEP = listOf(
        "userUP", "sessionUserUP", "deviceId", "userCountryCode", "userHID", "userPID",
    )

    private const val MAX_AGE_SECONDS = 365L * 24 * 3600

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

    private fun jwtExpiryMillis(value: String): Long {
        val parts = value.split(".")
        if (parts.size < 2) return 0L
        return runCatching {
            val padded = parts[1] + "=".repeat((4 - parts[1].length % 4) % 4)
            val bytes = android.util.Base64.decode(
                padded,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING,
            )
            JSONObject(String(bytes, Charsets.UTF_8)).optLong("exp", 0L) * 1000L
        }.getOrDefault(0L)
    }

    /** Remembers the cookie URL the first time it is seen in the browser importer. */
    fun rememberCookieUrl(url: String) {
        if (url.isNotBlank()) cookieUrl = url
    }

    /** Saves the current account cookie header after a successful import. */
    fun captureCookies() {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val raw = runCatching { manager.getCookie("$MAIN/") }.getOrNull().orEmpty()
        val pairs = raw.split(";")
            .map { it.trim() }
            .filter { pair ->
                val name = pair.substringBefore("=").trim()
                KEEP.any { it.equals(name, ignoreCase = true) } && pair.contains("=")
            }
            .filter { it.substringAfter("=").isNotBlank() }
        val userPair = pairs.firstOrNull { it.startsWith("userUP=", ignoreCase = true) }
            ?: return
        val expiry = jwtExpiryMillis(userPair.substringAfter("="))
        if (expiry > 0L) sessionExpiresAt = expiry
        lastRefreshAt = System.currentTimeMillis()
        setKeySync(COOKIE_HEADER_KEY, pairs.joinToString("; "))
    }

    /**
     * Manual extraction entry point. Reads the current inbuilt browser session and reports whether
     * a usable private copy was saved. Nothing is logged and nothing leaves the device.
     */
    fun captureBrowserCookies(): Boolean {
        captureCookies()
        return hasSavedCookies()
    }

    /** Re-installs the saved cookies before the provider makes any request. */
    fun restoreCookies() {
        val header = getKey<String>(COOKIE_HEADER_KEY, defVal = "").orEmpty()
        if (header.isBlank()) return
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val current = runCatching { manager.getCookie("$MAIN/") }.getOrNull().orEmpty()
        if (current.split(";").any {
                it.trim().startsWith("userUP=", ignoreCase = true) &&
                    it.substringAfter("=").isNotBlank()
            }
        ) return

        header.split(";").map { it.trim() }.filter { it.contains("=") }.forEach { pair ->
            runCatching {
                manager.setCookie(
                    "$MAIN/",
                    "$pair; Domain=$DOMAIN; Path=/; Max-Age=$MAX_AGE_SECONDS; Secure",
                )
            }
        }
        runCatching { manager.flush() }
    }

    /** Current private cookie header, for an explicit user-triggered copy. Never logged. */
    fun savedCookieHeader(): String =
        getKey<String>(COOKIE_HEADER_KEY, defVal = "").orEmpty()

    fun hasSavedCookies(): Boolean = savedCookieHeader().contains("userUP=")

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
