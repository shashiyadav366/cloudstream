package com.lagradost.cloudstream3.providers.customlivestream

import android.webkit.CookieManager
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKeySync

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
    private const val MAIN = "https://www.hotstar.com"
    private const val DOMAIN = ".hotstar.com"

    // Only session-critical cookies are kept. Never log their values.
    private val KEEP = listOf("userUP", "deviceId", "userCountryCode", "userHID", "userPID")

    private const val MAX_AGE_SECONDS = 365L * 24 * 3600

    /** URL entered once by the user; stored only for this provider. */
    var cookieUrl: String
        get() = getKey<String>(COOKIE_URL_KEY, defVal = "") ?: ""
        set(value) = setKeySync(COOKIE_URL_KEY, value.trim())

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
        if (pairs.none { it.startsWith("userUP=", ignoreCase = true) }) return
        setKeySync(COOKIE_HEADER_KEY, pairs.joinToString("; "))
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

    fun hasSavedCookies(): Boolean =
        getKey<String>(COOKIE_HEADER_KEY, defVal = "").orEmpty().contains("userUP=")

    /** Drops the private cookie copy when the user replaces or clears the cookie URL. */
    fun clearSavedCookies() {
        setKeySync(COOKIE_HEADER_KEY, "")
    }

    /** Removes the plugin's URL and cookie copy entirely. */
    fun clear() {
        setKeySync(COOKIE_URL_KEY, "")
        clearSavedCookies()
    }
}
