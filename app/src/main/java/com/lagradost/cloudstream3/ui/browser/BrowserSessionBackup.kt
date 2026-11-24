package com.lagradost.cloudstream3.ui.browser

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import androidx.core.content.edit
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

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
@Serializable
data class BrowserImportedCookie(
    val domain: String,
    val includeSubdomains: Boolean,
    val path: String,
    val secure: Boolean,
    val expiry: Long,
    val name: String,
    val value: String,
    val httpOnly: Boolean = false,
)

object BrowserSessionBackup {
    const val BACKUP_KEY = "browser_session_cookies"
    private const val KEY = BACKUP_KEY
    private const val URL_LIMIT = 120
    private const val COOKIE_LIMIT = 8192
    private const val COOKIE_FILE_CHAR_LIMIT = 1_000_000
    private const val COOKIE_LINE_LIMIT = 2_000
    private const val COOKIE_COUNT_LIMIT = 400

    private val cookieDateFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
    }

    /**
     * Removes whitespace that survived URL copying. A trailing `%20` is especially common when a
     * file name is copied from a listing; leaving it in produces a 404 even though the real file
     * exists. Only encoded whitespace at the very end is removed, never query or path content.
     */
    fun normalizeCookieImportUrl(raw: String): String {
        var url = raw.trim()
        while (
            url.endsWith("%20", ignoreCase = true) ||
            url.endsWith("%09", ignoreCase = true) ||
            url.endsWith("%0A", ignoreCase = true) ||
            url.endsWith("%0D", ignoreCase = true)
        ) {
            url = url.dropLast(3)
        }
        return url.trimEnd()
    }

    /**
     * Fetches a user-supplied Netscape cookie file and loads it into the shared WebView jar.
     * The URL is stored in settings, never hardcoded; cookie values are never logged.
     */
    suspend fun importNetscapeCookieUrl(context: Context, url: String): Int {
        val normalized = normalizeCookieImportUrl(url)
        require(MediaSniffer.isHttpUrl(normalized)) { "Invalid cookie file URL" }
        val text = withContext(Dispatchers.IO) {
            val response = app.get(normalized)
            val successful = response.isSuccessful
            val code = response.okhttpResponse.code
            val body = if (successful) response.text else ""
            response.okhttpResponse.close()
            if (!successful) throw IOException("HTTP $code")
            body
        }
        return importNetscapeCookieText(context, text)
    }

    /** Parses and installs cookies from Netscape content, returning the number loaded. */
    suspend fun importNetscapeCookieText(context: Context, text: String): Int {
        val nowSeconds = System.currentTimeMillis() / 1000L
        val cookies = parseNetscapeCookies(text, nowSeconds)
        if (cookies.isEmpty()) return 0

        val storedCount = withContext(Dispatchers.Main) {
            val manager = runCatching { CookieManager.getInstance() }.getOrNull()
                ?: throw IllegalStateException("CookieManager unavailable")
            clearStaleCookies(manager, cookies)
            cookies.forEach { cookie -> installCookie(manager, cookie, nowSeconds) }
            runCatching { manager.flush() }
            cookies.count { cookie -> cookieStored(manager, cookie) }
        }
        BrowserSettings.rememberImportedCookieDomains(
            cookies.map { it.domain.removePrefix(".").trimEnd('.') }
        )
        withContext(Dispatchers.IO) { capture(context) }
        return storedCount
    }

    private fun parseNetscapeCookies(text: String, nowSeconds: Long): List<BrowserImportedCookie> {
        val cookies = mutableListOf<BrowserImportedCookie>()
        text.take(COOKIE_FILE_CHAR_LIMIT).lineSequence().take(COOKIE_LINE_LIMIT)
            .forEach { raw ->
                var line = raw.trimEnd('\r')
                val httpOnly = line.startsWith("#HttpOnly_", ignoreCase = true)
                if (httpOnly) {
                    line = line.substring("#HttpOnly_".length)
                } else if (line.isBlank() || line.startsWith("#")) {
                    return@forEach
                }

                // Netscape rows are tab separated. Some files keep name=value together (6
                // columns), others put the name and value in separate columns (7 columns).
                // Keep any extra tabbed value content intact instead of rejecting the row.
                val parts = line.split('\t')
                if (parts.size < 6) return@forEach
                val originalDomain = parts[0].trim()
                val includeSubdomains = parts[1].trim().equals("TRUE", ignoreCase = true)
                val path = normalizeCookiePath(parts[2]) ?: return@forEach
                val secure = parts[3].trim().equals("TRUE", ignoreCase = true)
                val expiry = parts[4].trim().toLongOrNull() ?: 0L
                if (expiry in 1..nowSeconds) return@forEach

                val name: String
                val value: String
                if (parts.size >= 7) {
                    name = parts[5].trim()
                    value = parts.subList(6, parts.size).joinToString("\t").trim()
                } else {
                    val pair = parts[5]
                    val separator = pair.indexOf('=')
                    if (separator <= 0) return@forEach
                    name = pair.substring(0, separator).trim()
                    value = pair.substring(separator + 1).trim()
                }
                if (name.isBlank() || value.isBlank() || value.length > COOKIE_LIMIT) return@forEach
                if (name.any { it.isWhitespace() || it == ';' } ||
                    value.any { it == '\n' || it == '\r' || it == ';' }
                ) return@forEach

                val host = originalDomain.removePrefix(".").trimEnd('.').lowercase()
                if (host.isBlank() || host.any { it.isWhitespace() || it in "/?#:@\\" }) {
                    return@forEach
                }

                cookies += BrowserImportedCookie(
                    domain = if (includeSubdomains || originalDomain.startsWith(".")) ".$host" else host,
                    includeSubdomains = includeSubdomains,
                    path = path,
                    secure = secure,
                    expiry = expiry,
                    name = name,
                    value = value,
                    httpOnly = httpOnly,
                )
                if (cookies.size >= COOKIE_COUNT_LIMIT) return@forEach
            }
        return cookies
    }

    private fun normalizeCookiePath(raw: String): String? {
        val path = raw.trim().ifBlank { "/" }
        if (path.any { it == ';' || it.isWhitespace() }) return null
        return if (path.startsWith("/")) path else "/$path"
    }

    /** Removes old guest/account cookies for the same domains before installing a fresh file. */
    private fun clearStaleCookies(manager: CookieManager, cookies: List<BrowserImportedCookie>) {
        val hosts = cookies.map { it.host() }.distinct()
        val paths = (cookies.map { it.path } + "/").distinct()
        hosts.forEach { host ->
            val wwwHost = if (host.startsWith("www.")) host else "www.$host"
            listOf(
                "https://$host/",
                "http://$host/",
                "https://$wwwHost/",
                "http://$wwwHost/",
            ).distinct().forEach { url ->
                val existing = runCatching { manager.getCookie(url) }.getOrNull().orEmpty()
                val names = existing.split(';')
                    .mapNotNull { pair ->
                        pair.trim().takeIf { it.contains('=') }?.substringBefore('=')?.trim()
                    }
                    .filter { it.isNotBlank() }
                    .distinct()
                names.forEach { name ->
                    paths.forEach { path ->
                        runCatching { manager.setCookie(url, "$name=; Path=$path; Max-Age=0") }
                        runCatching {
                            manager.setCookie(url, "$name=; Domain=$host; Path=$path; Max-Age=0")
                        }
                        runCatching {
                            manager.setCookie(url, "$name=; Domain=.$host; Path=$path; Max-Age=0")
                        }
                    }
                }
            }
        }
    }

    private fun BrowserImportedCookie.host(): String = domain.removePrefix(".").trimEnd('.')

    private fun BrowserImportedCookie.hosts(): List<String> {
        val host = host()
        val wwwHost = if (host.startsWith("www.")) host else "www.$host"
        return listOf(host, wwwHost).distinct()
    }

    private fun BrowserImportedCookie.urlsForHost(host: String): List<String> {
        val schemes = if (secure) listOf("https") else listOf("https", "http")
        return schemes.map { "$it://$host/" }
    }

    private fun BrowserImportedCookie.candidateUrls(): List<String> =
        hosts().flatMap { urlsForHost(it) }.distinct()

    /** Domain forms WebView may accept: as written, without a leading dot, and host-only. */
    private fun BrowserImportedCookie.domainVariants(): List<String?> {
        val bare = host()
        return linkedSetOf<String?>(
            domain,
            bare,
            ".$bare",
            null,
        ).distinct()
    }

    private fun installCookie(
        manager: CookieManager,
        cookie: BrowserImportedCookie,
        nowSeconds: Long,
    ) {
        // Prefer a domain-scoped cookie: one cookie then covers both the apex domain and www.
        // WebView can silently reject one spelling, so try all safe forms before falling back.
        cookie.domainVariants().filterNotNull().forEach { domain ->
            cookie.hosts().forEach { host ->
                cookie.urlsForHost(host).forEach { url ->
                    runCatching {
                        manager.setCookie(url, cookie.cookieHeader(nowSeconds, domain))
                    }
                    if (cookieStored(manager, cookie, requireAllHosts = true)) return
                }
            }
        }

        // Last resort: host-only cookies. Install on both apex and www so the page sees them.
        cookie.hosts().forEach { host ->
            cookie.urlsForHost(host).forEach { url ->
                runCatching {
                    manager.setCookie(url, cookie.cookieHeader(nowSeconds, null))
                }
            }
        }
    }

    private fun cookieStored(
        manager: CookieManager,
        cookie: BrowserImportedCookie,
        requireAllHosts: Boolean = true,
    ): Boolean {
        val visibleOnHost = { host: String ->
            cookie.urlsForHost(host).any { url ->
                runCatching { manager.getCookie(url).orEmpty() }
                    .getOrDefault("")
                    .split(';')
                    .any { it.trim().startsWith("${cookie.name}=") }
            }
        }
        return if (requireAllHosts) cookie.hosts().all(visibleOnHost)
        else cookie.hosts().any(visibleOnHost)
    }

    private fun BrowserImportedCookie.cookieHeader(
        nowSeconds: Long,
        domainAttribute: String?,
    ): String {
        val attributes = mutableListOf("$name=$value")
        if (domainAttribute != null) attributes += "Domain=$domainAttribute"
        attributes += "Path=$path"
        if (expiry > nowSeconds) {
            attributes += "Max-Age=${expiry - nowSeconds}"
            val expiresAt = Date((expiry.coerceAtMost(Long.MAX_VALUE / 1000L)) * 1000L)
            attributes += "Expires=${cookieDateFormat.get().format(expiresAt)}"
        }
        if (secure) attributes += "Secure"
        // WebView's CookieManager can silently reject HttpOnly when cookies are set from code.
        // The flag only protects the cookie from JavaScript; the site still receives it without it.
        return attributes.joinToString("; ")
    }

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
        // Cookie files contain domains rather than page URLs. Remember them so the imported
        // session still travels in the next backup even before the site is reopened.
        BrowserSettings.importedCookieDomains().forEach { domain ->
            remember("https://$domain/")
            remember("http://$domain/")
        }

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
        BrowserSettings.rememberImportedCookieDomains(
            stored.entries.mapNotNull { entry -> runCatching { Uri.parse(entry.url).host }.getOrNull() }
        )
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
