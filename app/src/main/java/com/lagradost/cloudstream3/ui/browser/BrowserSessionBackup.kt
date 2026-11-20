package com.lagradost.cloudstream3.ui.browser

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import androidx.core.content.edit
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import kotlinx.serialization.Serializable

@Serializable
data class BrowserSessionCookie(
    val url: String,
    val cookie: String,
)

@Serializable
data class BrowserSessionCookies(
    val entries: List<BrowserSessionCookie> = emptyList(),
)

/**
 * Keeps the small piece of browser session state a restored Recently played entry needs.
 *
 * Browser playback already stores the request headers (including cookies) with each recent video,
 * but a backup taken while a stream is live should refresh those headers and also carry the cookies
 * of the source page. This lets the tablet replay the same link directly instead of asking the user
 * to reopen the site and create a new session.
 */
object BrowserSessionBackup {
    const val BACKUP_KEY = "browser_session_cookies"
    private const val KEY = BACKUP_KEY
    private const val URL_LIMIT = 120
    private const val COOKIE_LIMIT = 8192

    /** Called immediately before a backup is written. */
    fun capture(context: Context) {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val cookies = LinkedHashMap<String, String>()

        fun remember(url: String?) {
            if (url.isNullOrBlank() || !MediaSniffer.isHttpUrl(url)) return
            val value = runCatching { manager.getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: return
            cookies[url] = value.take(COOKIE_LIMIT)
        }

        val recent = BrowserRecentMediaStore.getAll()
        recent.take(60).forEach { item ->
            remember(item.pageUrl)
            remember(item.url)
        }
        BrowserSettings.savedTabs().take(30).forEach(::remember)

        // Refresh the saved header set so a backup written right after playback starts contains
        // the exact Cookie/Referer/Origin values of the active session.
        BrowserRecentMediaStore.attachSessionCookies { url -> cookies[url] }

        val json = BrowserSessionCookies(
            cookies.entries.take(URL_LIMIT).map { BrowserSessionCookie(it.key, it.value) }
        ).toJson()
        runCatching {
            context.getSharedPrefs().edit(commit = true) { putString(KEY, json) }
        }
    }

    /** Called after a backup is restored, before the activity is recreated. */
    fun restore(context: Context) {
        val raw = runCatching { context.getSharedPrefs().getString(KEY, null) }.getOrNull()
            ?: return
        val stored = runCatching { parseJson<BrowserSessionCookies>(raw) }.getOrNull() ?: return
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return

        stored.entries.take(URL_LIMIT).forEach { entry ->
            if (!MediaSniffer.isHttpUrl(entry.url)) return@forEach
            val host = runCatching { Uri.parse(entry.url).host }.getOrNull()
                ?.lowercase()?.trimEnd('.').orEmpty()
            entry.cookie.split(';')
                .map { it.trim() }
                .filter { it.contains('=') && it.length <= COOKIE_LIMIT }
                .forEach { pair ->
                    runCatching { manager.setCookie(entry.url, "$pair; Path=/") }
                    if (host.isNotBlank()) {
                        runCatching { manager.setCookie(entry.url, "$pair; Path=/; Domain=$host") }
                    }
                }
        }
        runCatching { manager.flush() }
    }
}
