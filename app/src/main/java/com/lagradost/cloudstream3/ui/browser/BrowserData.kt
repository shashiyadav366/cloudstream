package com.lagradost.cloudstream3.ui.browser

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKeySync
import com.lagradost.cloudstream3.ui.player.StreamLinkRenewal
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
data class BrowserVisit(
    val url: String,
    val title: String = "",
    val visitedAt: Long = 0L,
)

@Serializable
data class BrowserRecentMedia(
    val url: String,
    val title: String = "",
    val kind: String = "",
    val playedAt: Long = 0L,
    val poster: String? = null,
    val position: Long = 0L,
    val duration: Long = 0L,
    /** Hosted share pages must be re-resolved by extractors when replayed from this list. */
    val hosted: Boolean = false,
    /** Signed CDNs need the page's cookies, Referer and User-Agent to play again later. */
    val headers: Map<String, String> = emptyMap(),
    /** Source page used to rebuild the Referer when replaying from Recently played. */
    val pageUrl: String? = null,
    /** Live/DVR streams report their window as duration and sit near 100%; never mark them finished. */
    val live: Boolean = false,
)

object BrowserHistory {
    private const val KEY = "browser_history"
    private const val LIMIT = 200

    fun getAll(): List<BrowserVisit> = getKey<List<BrowserVisit>>(KEY).orEmpty()
        // Stored lists can still contain duplicates (older builds, backup restores,
        // concurrent read-modify-write in add()). The history sheet uses the URL as
        // its LazyColumn key, so a duplicate crashes composition while scrolling.
        // The list is newest-first, so the first occurrence wins.
        .distinctBy { it.url.lowercase().trimEnd('/') }

    fun add(url: String, title: String) {
        val clean = BrowserUrls.cleanNavigationUrl(url) ?: return
        val existing = getAll().filterNot { BrowserUrls.samePage(it.url, clean) }.toMutableList()
        existing.add(0, BrowserVisit(clean, title.trim(), System.currentTimeMillis()))
        setKey(KEY, existing.take(LIMIT))
    }

    fun clear() = setKey(KEY, emptyList<BrowserVisit>())
}

object BrowserRecentMediaStore {
    const val BACKUP_KEY = "browser_recent_media"
    /** Local-only tombstones so a session refresh cannot resurrect deleted links. */
    const val DELETED_KEY = "browser_recent_media_deleted"
    private const val KEY = BACKUP_KEY
    private const val LIMIT = 100
    private const val TOMBSTONE_LIMIT = 300
    private const val FINISHED_PERCENT = 95L

    fun getAll(): List<BrowserRecentMedia> = getKey<List<BrowserRecentMedia>>(KEY).orEmpty()

    /** Signed tokens change on every renewal; the media path is the stable identity. */
    private fun canonicalMediaUrl(url: String): String =
        if (MediaSniffer.isSignedCdnUrl(url) ||
            MediaSniffer.isAivCdnUrl(url) ||
            StreamLinkRenewal.signedExpiryMillis(url) != null
        ) {
            url.substringBefore('?')
        } else {
            url
        }

    private fun keyOf(url: String): String? =
        BrowserUrls.cleanNavigationUrl(canonicalMediaUrl(url))
            ?.lowercase(Locale.ROOT)?.trimEnd('/')

    private fun sameMedia(first: String, second: String): Boolean {
        val firstKey = keyOf(first) ?: return false
        return firstKey == keyOf(second)
    }

    private fun deletedKeys(): LinkedHashSet<String> =
        getKey<List<String>>(DELETED_KEY).orEmpty()
            .mapNotNull(::keyOf)
            .toCollection(LinkedHashSet())

    private fun setDeletedKeys(keys: Set<String>) =
        setKey(DELETED_KEY, keys.toList().takeLast(TOMBSTONE_LIMIT))

    fun get(url: String): BrowserRecentMedia? =
        getAll().firstOrNull { sameMedia(it.url, url) }

    fun add(
        media: DetectedMedia,
        title: String,
        poster: String? = null,
        live: Boolean = false,
    ) {
        if (!BrowserSettings.saveRecentlyPlayed) return
        val clean = BrowserUrls.cleanNavigationUrl(media.url) ?: return
        val key = keyOf(clean) ?: return
        val saved = getAll()
        val previous = saved.firstOrNull { sameMedia(it.url, clean) }
        val existing = saved.filterNot { sameMedia(it.url, clean) }.toMutableList()
        existing.add(
            0,
            BrowserRecentMedia(
                url = clean,
                title = title.trim().ifBlank { media.name.orEmpty() },
                kind = media.kind.name,
                playedAt = System.currentTimeMillis(),
                poster = poster?.takeIf { it.isNotBlank() } ?: previous?.poster,
                // Replaying the same link must keep the saved position so it resumes.
                position = previous?.position ?: 0L,
                duration = previous?.duration ?: 0L,
                hosted = media.hosted || HostedLinkResolver.isHostedMediaUrl(clean),
                // Signed CDNs need the same User-Agent, Referer and cookies that the browser
                // used when it found the stream; a bare URL replays with error 3003.
                headers = media.headers.ifEmpty { previous?.headers.orEmpty() },
                pageUrl = media.pageUrl ?: previous?.pageUrl,
                live = live || previous?.live == true,
            )
        )
        setKey(KEY, existing.take(LIMIT))
        // Playing it again is an explicit undo of an earlier deletion.
        val deleted = deletedKeys()
        if (key in deleted) setDeletedKeys(deleted - key)
    }

    /**
     * Merges Recently played from a backup into this device's list.
     *
     * Replacing the list wholesale made links played on this device vanish when the TV/tablet
     * session refresh ran and brought every deleted link back. Local entries win on ties, newer
     * backup entries win on playedAt, and tombstones are always respected.
     */
    fun mergeRestored(backup: List<BrowserRecentMedia>) {
        if (!BrowserSettings.saveRecentlyPlayed) return
        val deleted = deletedKeys()
        val byKey = LinkedHashMap<String, BrowserRecentMedia>()
        getAll().forEach { item ->
            keyOf(item.url)?.let { byKey[it] = item }
        }
        backup.forEach { item ->
            val key = keyOf(item.url) ?: return@forEach
            if (key in deleted) return@forEach
            val local = byKey[key]
            byKey[key] = when {
                local == null -> item
                item.playedAt >= local.playedAt -> item.copy(
                    live = item.live || local.live,
                    headers = item.headers.ifEmpty { local.headers },
                    poster = item.poster ?: local.poster,
                    pageUrl = item.pageUrl ?: local.pageUrl,
                )
                else -> local.copy(live = local.live || item.live)
            }
        }
        setKey(KEY, byKey.values.sortedByDescending { it.playedAt }.take(LIMIT))
    }

    /** Keeps the exact position for this browser video so it can resume hours later. */
    fun updateProgress(url: String, position: Long, duration: Long) {
        if (!BrowserSettings.saveRecentlyPlayed) return
        if (duration <= 0L || position < 0L) return
        val all = getAll()
        val index = all.indexOfFirst { sameMedia(it.url, url) }
        if (index < 0) return

        val updated = all.toMutableList()
        val item = updated[index]
        // Live/DVR playlists report only their rolling window as duration, so the playhead
        // always looks close to the end. Never delete those entries as "finished".
        if (!item.live && position * 100L / duration >= FINISHED_PERCENT) {
            updated.removeAt(index)
        } else {
            updated[index] = item.copy(
                position = position,
                duration = duration,
                playedAt = System.currentTimeMillis(),
            )
        }
        setKey(KEY, updated)
    }

    fun resumePosition(url: String): Long {
        if (!BrowserSettings.saveRecentlyPlayed) return 0L
        val item = get(url) ?: return 0L
        // A live stream has no meaningful resume point; always start at the edge.
        if (item.live) return 0L
        if (item.duration <= 0L || item.position <= 0L) return 0L
        if (item.position * 100L / item.duration >= FINISHED_PERCENT) return 0L
        return item.position
    }

    /** Refreshes saved request headers with session cookies captured at backup time. */
    fun attachSessionCookies(cookieFor: (String) -> String?) {
        if (!BrowserSettings.saveRecentlyPlayed) return
        val updated = getAll().map { item ->
            val headers = item.headers.toMutableMap()
            val current = cookieFor(item.url)?.takeIf { it.isNotBlank() }
            when {
                current != null -> headers["Cookie"] = current
                headers.none { it.key.equals("Cookie", ignoreCase = true) } -> Unit
            }
            item.copy(headers = headers)
        }
        setKey(KEY, updated.take(LIMIT))
    }

    fun remove(url: String) {
        val key = keyOf(url) ?: return
        setKey(KEY, getAll().filterNot { keyOf(it.url) == key })
        setDeletedKeys(deletedKeys() + key)
    }

    fun clear() {
        val keys = getAll().mapNotNull { keyOf(it.url) }.toSet()
        setKey(KEY, emptyList<BrowserRecentMedia>())
        setDeletedKeys(deletedKeys() + keys)
    }
}

/**
 * Persisted browser preferences.
 *
 * These are normal CloudStream data-store keys, so they survive restarts and are included in
 * backups. Nothing here exposes Android accounts, files or other sensitive app functionality.
 */
object BrowserSettings {
    private const val ADBLOCK_KEY = "browser_adblock_enabled"
    private const val ADBLOCK_ALLOWED_SITES_KEY = "browser_adblock_allowed_sites"
    private const val ANTI_ADBLOCK_BYPASS_KEY = "browser_anti_adblock_bypass_sites"
    private const val FILTER_LISTS_KEY = "browser_adblock_filter_lists"
    private const val DESKTOP_UA_KEY = "browser_desktop_user_agent"
    private const val THIRD_PARTY_COOKIES_KEY = "browser_third_party_cookies_v2"
    private const val SPONSOR_BLOCK_KEY = "browser_sponsorblock_enabled"
    // New key makes the disabled default apply to existing installs as well as clean installs.
    private const val AUTO_PLAY_KEY = "browser_auto_play_media_v2"
    private const val SAVE_RECENT_MEDIA_KEY = "browser_save_recent_media_v2"
    private const val OPEN_TABS_KEY = "browser_open_tabs"
    private const val ACTIVE_TAB_KEY = "browser_active_tab"
    private const val AUTO_REFRESH_SESSION_KEY = "browser_auto_refresh_session_v2"
    private const val COOKIE_IMPORT_URL_KEY = "browser_cookie_import_url"
    private const val IMPORTED_COOKIE_DOMAINS_KEY = "browser_imported_cookie_domains"

    var adBlockEnabled: Boolean
        get() = getKey(ADBLOCK_KEY, true) ?: true
        set(value) = setKey(ADBLOCK_KEY, value)

    /** EasyList/EasyPrivacy is on by default and fetched on first browser use. */
    var useFilterLists: Boolean
        get() = getKey(FILTER_LISTS_KEY, true) ?: true
        set(value) = setKey(FILTER_LISTS_KEY, value)

    var desktopUserAgent: Boolean
        get() = getKey(DESKTOP_UA_KEY, true) ?: true
        set(value) = setKey(DESKTOP_UA_KEY, value)

    var thirdPartyCookiesEnabled: Boolean
        get() = getKey(THIRD_PARTY_COOKIES_KEY, true) ?: true
        set(value) = setKey(THIRD_PARTY_COOKIES_KEY, value)

    /** Opt-in: only an explicit refresh may replace the current inbuilt-browser session. */
    var autoRefreshSession: Boolean
        get() = getKey(AUTO_REFRESH_SESSION_KEY, false) ?: false
        set(value) = setKey(AUTO_REFRESH_SESSION_KEY, value)

    /** User-supplied Netscape cookie file URL. Never hardcoded or bundled with the app. */
    var cookieImportUrl: String
        get() = getKey(COOKIE_IMPORT_URL_KEY, "") ?: ""
        // commit() instead of apply(): TV boxes often kill the process immediately on exit,
        // which can drop a pending async SharedPreferences write.
        set(value) = setKeySync(COOKIE_IMPORT_URL_KEY, value.trim())

    /** Domains loaded from a cookie file, so session backups include their WebView cookies. */
    fun importedCookieDomains(): Set<String> =
        getKey<Set<String>>(IMPORTED_COOKIE_DOMAINS_KEY).orEmpty()

    fun rememberImportedCookieDomains(domains: Collection<String>) {
        val current = importedCookieDomains().toMutableSet()
        current.addAll(
            domains.mapNotNull { domain ->
                domain.trim().lowercase().removePrefix(".").trimEnd('.').takeIf { it.isNotBlank() }
            }
        )
        setKey(IMPORTED_COOKIE_DOMAINS_KEY, current.take(60).toSet())
    }

    /** SponsorBlock skips community-marked segments; YouTube's own ads are handled by the ad guard. */
    var sponsorBlockEnabled: Boolean
        get() = getKey(SPONSOR_BLOCK_KEY, true) ?: true
        set(value) = setKey(SPONSOR_BLOCK_KEY, value)

    /**
     * Auto-opening browser media in CloudStream's player is off by default. Playback still runs
     * through CloudStream when the user taps Play, and this can be enabled in browser settings.
     */
    var autoPlayDetectedMedia: Boolean
        get() = getKey(AUTO_PLAY_KEY, false) ?: false
        set(value) = setKey(AUTO_PLAY_KEY, value)

    /** Recently played cards stay inside the browser. Turn this off to stop saving them. */
    var saveRecentlyPlayed: Boolean
        get() = getKey(SAVE_RECENT_MEDIA_KEY, true) ?: true
        set(value) = setKey(SAVE_RECENT_MEDIA_KEY, value)

    fun allowedSites(): Set<String> = getKey<Set<String>>(ADBLOCK_ALLOWED_SITES_KEY).orEmpty()

    fun isSiteAllowed(url: String): Boolean {
        val host = BrowserUrls.hostOf(url) ?: return false
        val matches = { site: String -> host == site || host.endsWith(".$site") }
        return bypassedSites().any(matches) || allowedSites().any(matches)
    }

    /** Returns true when ads are now allowed on this site. */
    fun toggleSiteAllowed(url: String): Boolean {
        val host = BrowserUrls.hostOf(url) ?: return false
        val current = allowedSites().toMutableSet()
        val nowAllowed = if (host in current || current.any { host.endsWith(".$it") }) {
            current.removeAll { host == it || host.endsWith(".$it") }
            false
        } else {
            current += host
            true
        }
        setKey(ADBLOCK_ALLOWED_SITES_KEY, current)
        return nowAllowed
    }

    fun bypassedSites(): Set<String> = getKey<Set<String>>(ANTI_ADBLOCK_BYPASS_KEY).orEmpty()

    /** True when the site should ignore adblock checks even with the global switch off. */
    fun isAntiAdblockBypassed(url: String): Boolean {
        val host = BrowserUrls.hostOf(url) ?: return false
        return bypassedSites().any { site -> host == site || host.endsWith(".$site") }
    }

    /** Returns true when the bypass is now enabled for this site. */
    fun toggleAntiAdblockBypass(url: String): Boolean {
        val host = BrowserUrls.hostOf(url) ?: return false
        val current = bypassedSites().toMutableSet()
        val nowEnabled = if (host in current || current.any { host.endsWith(".$it") }) {
            current.removeAll { host == it || host.endsWith(".$it") }
            false
        } else {
            current += host
            true
        }
        setKey(ANTI_ADBLOCK_BYPASS_KEY, current)
        return nowEnabled
    }

    fun savedTabs(): List<String> = getKey<List<String>>(OPEN_TABS_KEY)
        .orEmpty()
        .mapNotNull(BrowserUrls::cleanNavigationUrl)
        .take(12)

    fun saveTabs(urls: List<String>, activeIndex: Int) {
        setKey(OPEN_TABS_KEY, urls.mapNotNull(BrowserUrls::cleanNavigationUrl).take(12))
        setKey(ACTIVE_TAB_KEY, activeIndex.coerceAtLeast(0))
    }

    fun savedActiveTab(): Int = getKey(ACTIVE_TAB_KEY, 0) ?: 0

    /** Clears browsing history and recently played links; saved sites are deliberately kept. */
    fun clearBrowsingData() {
        BrowserHistory.clear()
        BrowserRecentMediaStore.clear()
        BrowserFilterLists.clear()
    }

    /**
     * Clears every browser-owned setting that can bring an old session back. Preferences such as
     * adblock, desktop site and autoplay are left alone because they are not login state.
     */
    fun clearSessionState() {
        cookieImportUrl = ""
        setKey(IMPORTED_COOKIE_DOMAINS_KEY, emptySet<String>())
        clearBrowsingData()
        saveTabs(emptyList(), 0)
    }
}
