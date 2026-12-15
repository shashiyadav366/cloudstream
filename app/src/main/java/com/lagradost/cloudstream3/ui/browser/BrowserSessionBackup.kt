package com.lagradost.cloudstream3.ui.browser

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.webkit.CookieManager
import androidx.core.content.edit
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.json.JSONObject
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

@Serializable
private data class GithubCommitEntry(
    val sha: String? = null,
    val files: List<GithubCommitFile>? = null,
)

@Serializable
private data class GithubCommitFile(
    val filename: String? = null,
    val status: String? = null,
)

private data class GithubCookieSource(
    val owner: String,
    val repo: String,
    val ref: String? = null,
    val path: String? = null,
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
    private const val RESTORED_COOKIE_MAX_AGE_SECONDS = 365L * 24 * 3600
    private const val BACKUP_URL_LIMIT = 24
    private const val CANDIDATE_LIMIT = 12
    private const val COMMIT_PAGE_LIMIT = 20
    private const val COMMIT_DETAIL_LIMIT = 6

    private val managedCookieNames = setOf("userUP", "sessionUserUP")
    private val sessionHosts = setOf("hotstar.com", "www.hotstar.com")
    private val changedFileStatuses = setOf("added", "modified", "renamed")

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

    private suspend fun fetchText(url: String, githubApi: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val headers = if (githubApi) {
                mapOf("Accept" to "application/vnd.github+json")
            } else {
                emptyMap()
            }
            val response = app.get(url, headers = headers)
            val successful = response.isSuccessful
            val code = response.okhttpResponse.code
            val body = if (successful) response.text else ""
            response.okhttpResponse.close()
            if (!successful) throw IOException("HTTP $code")
            body
        }

    /**
     * Fetches a user-supplied Netscape cookie file and loads it into the shared WebView jar.
     * The URL is stored in settings, never hardcoded; cookie values are never logged.
     */
    suspend fun importNetscapeCookieUrl(context: Context, url: String): Int {
        val normalized = normalizeCookieImportUrl(url)
        require(MediaSniffer.isHttpUrl(normalized)) { "Invalid cookie file URL" }
        return importNetscapeCookieText(context, fetchText(normalized))
    }

    /**
     * Browser import accepts either a direct file URL or a repository URL entered by the user.
     * Only repository URLs use the managed-cookie resolver; direct files keep the old behavior.
     */
    suspend fun importBrowserCookieUrl(context: Context, url: String): Int {
        val normalized = normalizeCookieImportUrl(url)
        require(MediaSniffer.isHttpUrl(normalized)) { "Invalid cookie file URL" }
        return if (parseGithubSource(normalized) != null) {
            importCustomLiveCookieUrl(context, normalized)
        } else {
            importNetscapeCookieUrl(context, normalized)
        }
    }

    /**
     * Resolves the newest usable file from a user-supplied URL and installs only the two account
     * token cookies. Older candidates are skipped when their token is expired.
     */
    suspend fun importCustomLiveCookieUrl(context: Context, url: String): Int {
        val normalized = normalizeCookieImportUrl(url)
        require(MediaSniffer.isHttpUrl(normalized)) { "Invalid cookie file URL" }

        for (candidate in resolveCookieCandidates(normalized)) {
            val text = runCatching { fetchText(candidate) }.getOrNull() ?: continue
            val nowSeconds = System.currentTimeMillis() / 1000L
            val managed = parseNetscapeCookies(text, nowSeconds)
                .filter { isFreshManagedCookie(it, nowSeconds) }
            // A fresh sessionUserUP alone is not a usable provider session: the private capture
            // step requires userUP. Do not count such a file as loaded cookies.
            if (managed.none { it.name.equals("userUP", ignoreCase = true) }) continue

            val stored = installNetscapeCookies(context, managed)
            if (stored > 0) {
                BrowserSettings.rememberImportedCookieDomains(managed.map { it.host() })
                return stored
            }
        }
        return 0
    }

    private suspend fun resolveCookieCandidates(url: String): List<String> {
        val source = parseGithubSource(url)
            ?: return listOf(url).filter { it.endsWith(".txt", ignoreCase = true) }

        if (source.ref != null && source.path != null && url.contains("/blob/", ignoreCase = true)) {
            return listOf(rawUrl(source.owner, source.repo, source.ref, source.path))
        }

        val candidates = linkedSetOf<String>()
        // A pinned raw .txt URL names one exact file. Try it before commit discovery so a
        // rate-limited or incomplete GitHub lookup cannot hide the file the user supplied.
        if (url.endsWith(".txt", ignoreCase = true)) candidates += url
        candidates.addAll(collectCookieCandidates(source, source.path ?: "cookies"))
        if (candidates.isEmpty() && source.path == null) {
            candidates.addAll(collectCookieCandidates(source, null))
        }
        return candidates.take(CANDIDATE_LIMIT).toList()
    }

    private suspend fun collectCookieCandidates(
        source: GithubCookieSource,
        path: String?,
    ): LinkedHashSet<String> {
        val commitsUrl = buildString {
            append("https://api.github.com/repos/")
            append(source.owner)
            append('/')
            append(source.repo)
            append("/commits?per_page=")
            append(COMMIT_PAGE_LIMIT)
            source.ref?.let { append("&sha=").append(Uri.encode(it)) }
            path?.let { append("&path=").append(Uri.encode(it)) }
        }
        val commits = runCatching {
            parseJson<List<GithubCommitEntry>>(fetchText(commitsUrl, githubApi = true))
        }.getOrElse { emptyList<GithubCommitEntry>() }

        val candidates = linkedSetOf<String>()
        val seenPaths = hashSetOf<String>()
        for (commit in commits.take(COMMIT_DETAIL_LIMIT)) {
            val sha = commit.sha?.takeIf { it.isNotBlank() } ?: continue
            val detailUrl = "https://api.github.com/repos/${source.owner}/${source.repo}/commits/$sha"
            val detail = runCatching {
                parseJson<GithubCommitEntry>(fetchText(detailUrl, githubApi = true))
            }.getOrNull() ?: continue

            detail.files.orEmpty().forEach { file ->
                val filePath = file.filename?.trim().orEmpty()
                val status = file.status?.lowercase(Locale.ROOT).orEmpty()
                if (status in changedFileStatuses && isCookieFilePath(filePath) &&
                    seenPaths.add(filePath)
                ) {
                    candidates += rawUrl(source.owner, source.repo, sha, filePath)
                }
            }
            if (candidates.size >= CANDIDATE_LIMIT) break
        }
        return candidates
    }

    private fun parseGithubSource(url: String): GithubCookieSource? {
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = parsed.host?.lowercase(Locale.ROOT).orEmpty()
        val parts = parsed.pathSegments.filter { it.isNotBlank() }
        if (parts.isEmpty()) return null

        return when (host) {
            "github.com", "www.github.com" -> {
                if (parts.size < 2) return null
                val ref = parts.getOrNull(3)?.takeIf { marker ->
                    marker.equals("tree", ignoreCase = true) || marker.equals("blob", ignoreCase = true)
                }
                val path = if (ref != null) parts.drop(4).joinToString("/").takeIf { it.isNotBlank() } else null
                GithubCookieSource(parts[0], parts[1].removeSuffix(".git"), ref, path)
            }

            "api.github.com" -> {
                if (parts.size < 3 || !parts[0].equals("repos", ignoreCase = true)) return null
                GithubCookieSource(parts[1], parts[2].removeSuffix(".git"))
            }

            "raw.githubusercontent.com" -> {
                if (parts.size < 2) return null
                GithubCookieSource(
                    parts[0],
                    parts[1].removeSuffix(".git"),
                    parts.getOrNull(2),
                    parts.drop(3).joinToString("/").takeIf { it.isNotBlank() },
                )
            }

            else -> null
        }
    }

    private fun rawUrl(owner: String, repo: String, ref: String, path: String): String =
        path.split('/').joinToString("/") { Uri.encode(it) }.let { encoded ->
            "https://raw.githubusercontent.com/$owner/$repo/${Uri.encode(ref)}/$encoded"
        }

    private fun isCookieFilePath(path: String): Boolean =
        path.endsWith(".txt", ignoreCase = true) &&
            (path.equals("cookies.txt", ignoreCase = true) ||
                path.startsWith("cookies/", ignoreCase = true))

    private fun jwtPayload(value: String): String? {
        val segment = value.split('.').getOrNull(1) ?: return null
        val padded = segment + "=".repeat((4 - segment.length % 4) % 4)
        return runCatching {
            String(
                Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP),
                Charsets.UTF_8,
            )
        }.getOrNull()
    }

    private fun isFreshManagedCookie(cookie: BrowserImportedCookie, nowSeconds: Long): Boolean {
        if (managedCookieNames.none { it.equals(cookie.name, ignoreCase = true) }) return false
        val payload = jwtPayload(cookie.value) ?: return false
        if (payload.contains("guest", ignoreCase = true) ||
            payload.contains("\"accountType\":1", ignoreCase = true)
        ) return false
        val exp = runCatching { JSONObject(payload).optLong("exp", 0L) }.getOrDefault(0L)
        return exp <= 0L || exp > nowSeconds
    }

    /** Parses and installs cookies from Netscape content, returning the number loaded. */
    suspend fun importNetscapeCookieText(context: Context, text: String): Int {
        val nowSeconds = System.currentTimeMillis() / 1000L
        return installNetscapeCookies(context, parseNetscapeCookies(text, nowSeconds))
    }

    private suspend fun installNetscapeCookies(
        context: Context,
        cookies: List<BrowserImportedCookie>,
    ): Int {
        if (cookies.isEmpty()) return 0
        val nowSeconds = System.currentTimeMillis() / 1000L

        val storedCount = withContext(Dispatchers.Main) {
            val manager = runCatching { CookieManager.getInstance() }.getOrNull()
                ?: throw IllegalStateException("CookieManager unavailable")
            // Additive upsert: never clear other cookies for the host. A fresh inbuilt-browser
            // login must survive an import of an older saved file.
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

    private fun hostOf(url: String): String? =
        runCatching { Uri.parse(url).host?.lowercase(Locale.ROOT)?.trimEnd('.') }.getOrNull()

    private fun isSessionUrl(url: String): Boolean = hostOf(url)?.let { it in sessionHosts } == true

    private data class ManagedCookie(
        val name: String,
        val value: String,
        val expirySeconds: Long,
    )

    private fun jwtExpirySeconds(payload: String?): Long =
        payload?.let { runCatching { JSONObject(it).optLong("exp", 0L) }.getOrDefault(0L) } ?: 0L

    private fun isGuestPayload(payload: String): Boolean =
        payload.contains("guest", ignoreCase = true) ||
            payload.contains("\"accountType\":1", ignoreCase = true)

    private fun canonicalManagedName(name: String): String =
        if (name.equals("userUP", ignoreCase = true)) "userUP" else "sessionUserUP"

    /**
     * Keeps the freshest usable account token per name. Guest, expired and malformed values are
     * dropped so neither a snapshot nor a restore can turn a logged-in jar into a logged-out one.
     */
    private fun managedCookies(
        header: String,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
    ): List<ManagedCookie> = header.split(';')
        .map { it.trim() }
        .filter { it.contains('=') }
        .mapNotNull { pair ->
            val name = pair.substringBefore('=').trim()
            val value = pair.substringAfter('=').trim()
            if (value.isBlank() ||
                managedCookieNames.none { it.equals(name, ignoreCase = true) }
            ) {
                return@mapNotNull null
            }
            val payload = jwtPayload(value)
            if (payload != null && isGuestPayload(payload)) return@mapNotNull null
            val expiry = jwtExpirySeconds(payload)
            if (expiry > 0L && expiry <= nowSeconds) return@mapNotNull null
            ManagedCookie(canonicalManagedName(name), value, expiry)
        }

    private fun bestManagedCookies(vararg headers: String): List<ManagedCookie> {
        val best = LinkedHashMap<String, ManagedCookie>()
        headers.forEach { header ->
            managedCookies(header).forEach { cookie ->
                val key = cookie.name.lowercase(Locale.US)
                val existing = best[key]
                if (existing == null || cookie.expirySeconds > existing.expirySeconds) {
                    best[key] = cookie
                }
            }
        }
        return best.values.toList()
    }

    private fun bestManagedHeader(vararg headers: String): String =
        bestManagedCookies(*headers).joinToString("; ") { "${it.name}=${it.value}" }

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
        // A snapshot must never downgrade the saved account session. The live WebView jar can
        // hold an older token (or a guest cookie the site wrote after expiry), so merge with the
        // previous snapshot and keep whichever token expires later.
        val stored = runCatching {
            context.getSharedPrefs().getString(KEY, null)
                ?.let { parseJson<BrowserSessionCookies>(it) }
        }.getOrNull()
        val storedSessionHeader = stored?.entries.orEmpty()
            .filter { isSessionUrl(it.url) }
            .joinToString("; ") { it.cookie }

        fun remember(url: String?) {
            if (url.isNullOrBlank() || !MediaSniffer.isHttpUrl(url)) return
            val host = hostOf(url)
            if (host != null && host.contains("hotstar", ignoreCase = true) && !isSessionUrl(url)) {
                return
            }
            val raw = runCatching { manager.getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: return
            val value = if (isSessionUrl(url)) {
                bestManagedHeader(raw, storedSessionHeader)
            } else {
                raw
            }
            if (value.isBlank()) return
            cookies[url] = value.take(COOKIE_LIMIT)
        }

        // Account token cookies are first so link caps can never push them out of a backup.
        listOf("https://www.hotstar.com/", "https://hotstar.com/").forEach(::remember)

        // If the live jar has no usable token at all, keep the previous snapshot's token rather
        // than writing an empty entry that would erase a still-valid login.
        if (cookies.keys.none { isSessionUrl(it) }) {
            val kept = bestManagedHeader(storedSessionHeader)
            if (kept.isNotBlank()) {
                cookies["https://www.hotstar.com/"] = kept.take(COOKIE_LIMIT)
                cookies["https://hotstar.com/"] = kept.take(COOKIE_LIMIT)
            }
        }

        val recent = BrowserRecentMediaStore.getAll()
        recent.take(10).forEach { item ->
            remember(item.pageUrl)
            remember(item.url)
        }
        BrowserSettings.savedTabs().take(10).forEach(::remember)
        // Cookie files contain domains rather than page URLs. Remember them so the imported
        // session still travels in the next backup even before the site is reopened.
        BrowserSettings.importedCookieDomains().take(10).forEach { domain ->
            remember("https://$domain/")
            remember("http://$domain/")
        }

        // Refresh the saved header set so a backup written right after playback starts contains
        // the exact Cookie/Referer/Origin values of the active session.
        BrowserRecentMediaStore.attachSessionCookies { url -> cookies[url] }

        val json = BrowserSessionCookies(
            cookies.entries
                .sortedByDescending { isSessionUrl(it.key) }
                .take(BACKUP_URL_LIMIT)
                .map { BrowserSessionCookie(it.key, it.value) }
        ).toJson()
        runCatching {
            context.getSharedPrefs().edit(commit = true) { putString(KEY, json) }
        }
    }

    /**
     * Called after a backup is restored, before the activity is recreated.
     *
     * The snapshot only fills gaps: a usable cookie already in the live jar always wins, so a
     * restore (or a cold start right after one) can never overwrite the login this device
     * already has — not even with a longer-lived token captured earlier on this same device.
     */
    fun restore(context: Context) {
        val raw = runCatching { context.getSharedPrefs().getString(KEY, null) }.getOrNull()
            ?: return
        val stored = runCatching { parseJson<BrowserSessionCookies>(raw) }.getOrNull() ?: return
        BrowserSettings.rememberImportedCookieDomains(
            stored.entries.mapNotNull { entry -> runCatching { Uri.parse(entry.url).host }.getOrNull() }
        )
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val nowSeconds = System.currentTimeMillis() / 1000L

        stored.entries.take(URL_LIMIT).forEach { entry ->
            if (!MediaSniffer.isHttpUrl(entry.url)) return@forEach
            val host = hostOf(entry.url).orEmpty()
            if (isSessionUrl(entry.url)) {
                // Never replace a live account token with a saved one, whatever their expiries:
                // the live jar holds this device's current login, and replacing it is what used
                // to log the inbuilt browser out on the next cold start after a rotation. A
                // saved token is only installed when the live jar has no usable account token
                // of that name (missing, guest or expired — all filtered out above).
                val live = managedCookies(
                    runCatching { manager.getCookie(entry.url).orEmpty() }.getOrDefault(""),
                    nowSeconds,
                ).associateBy { it.name.lowercase(Locale.US) }
                bestManagedCookies(entry.cookie).forEach cookieLoop@{ cookie ->
                    if (live[cookie.name.lowercase(Locale.US)] != null) {
                        return@cookieLoop
                    }
                    val maxAge = if (cookie.expirySeconds > nowSeconds) {
                        (cookie.expirySeconds - nowSeconds).coerceAtLeast(60L)
                    } else {
                        RESTORED_COOKIE_MAX_AGE_SECONDS
                    }
                    val persistent = "${cookie.name}=${cookie.value}; Path=/; Max-Age=$maxAge"
                    runCatching { manager.setCookie(entry.url, persistent) }
                    if (host.isNotBlank()) {
                        runCatching {
                            manager.setCookie(entry.url, "$persistent; Domain=$host")
                        }
                    }
                }
                return@forEach
            }
            // Fill missing cookies only: a cookie the live jar already has belongs to this
            // device's current session and must never be overwritten by the snapshot.
            val liveNames = runCatching { manager.getCookie(entry.url).orEmpty() }
                .getOrDefault("")
                .split(';')
                .mapNotNull { it.substringBefore('=').trim().takeIf(String::isNotBlank) }
                .map { it.lowercase(Locale.US) }
                .toMutableSet()
            entry.cookie.split(';')
                .map { it.trim() }
                .filter { it.contains('=') && it.length <= COOKIE_LIMIT }
                .forEach { pair ->
                    val name = pair.substringBefore('=').trim().lowercase(Locale.US)
                    if (!liveNames.add(name)) return@forEach
                    val persistent = "$pair; Path=/; Max-Age=$RESTORED_COOKIE_MAX_AGE_SECONDS"
                    runCatching { manager.setCookie(entry.url, persistent) }
                    if (host.isNotBlank()) {
                        runCatching {
                            manager.setCookie(entry.url, "$persistent; Domain=$host")
                        }
                    }
                }
        }
        runCatching { manager.flush() }
    }

    /** Drops the saved session snapshot so a fresh login cannot be overridden by an old copy. */
    fun clear(context: Context) {
        runCatching {
            context.getSharedPrefs().edit(commit = true) { remove(KEY) }
        }
    }
}
