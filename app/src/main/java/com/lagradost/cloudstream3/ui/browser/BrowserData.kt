package com.lagradost.cloudstream3.ui.browser

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import kotlinx.serialization.Serializable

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
)

object BrowserHistory {
    private const val KEY = "browser_history"
    private const val LIMIT = 200

    fun getAll(): List<BrowserVisit> = getKey<List<BrowserVisit>>(KEY).orEmpty()

    fun add(url: String, title: String) {
        val clean = BrowserUrls.cleanNavigationUrl(url) ?: return
        val existing = getAll().filterNot { BrowserUrls.samePage(it.url, clean) }.toMutableList()
        existing.add(0, BrowserVisit(clean, title.trim(), System.currentTimeMillis()))
        setKey(KEY, existing.take(LIMIT))
    }

    fun clear() = setKey(KEY, emptyList<BrowserVisit>())
}

object BrowserRecentMediaStore {
    private const val KEY = "browser_recent_media"
    private const val LIMIT = 100
    private const val FINISHED_PERCENT = 95L

    fun getAll(): List<BrowserRecentMedia> = getKey<List<BrowserRecentMedia>>(KEY).orEmpty()

    fun get(url: String): BrowserRecentMedia? =
        getAll().firstOrNull { BrowserUrls.samePage(it.url, url) }

    fun add(media: DetectedMedia, title: String, poster: String? = null) {
        if (!BrowserSettings.saveRecentlyPlayed) return
        val clean = BrowserUrls.cleanNavigationUrl(media.url) ?: return
        val saved = getAll()
        val previous = saved.firstOrNull { BrowserUrls.samePage(it.url, clean) }
        val existing = saved.filterNot { BrowserUrls.samePage(it.url, clean) }.toMutableList()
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
            )
        )
        setKey(KEY, existing.take(LIMIT))
    }

    /** Keeps the exact position for this browser video so it can resume hours later. */
    fun updateProgress(url: String, position: Long, duration: Long) {
        if (!BrowserSettings.saveRecentlyPlayed) return
        if (duration <= 0L || position < 0L) return
        val all = getAll()
        val index = all.indexOfFirst { BrowserUrls.samePage(it.url, url) }
        if (index < 0) return

        val updated = all.toMutableList()
        if (position * 100L / duration >= FINISHED_PERCENT) {
            updated.removeAt(index)
        } else {
            val item = updated[index]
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
        if (item.duration <= 0L || item.position <= 0L) return 0L
        if (item.position * 100L / item.duration >= FINISHED_PERCENT) return 0L
        return item.position
    }

    fun remove(url: String) {
        setKey(KEY, getAll().filterNot { BrowserUrls.samePage(it.url, url) })
    }

    fun clear() = setKey(KEY, emptyList<BrowserRecentMedia>())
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
    private const val FILTER_LISTS_KEY = "browser_adblock_filter_lists"
    private const val DESKTOP_UA_KEY = "browser_desktop_user_agent"
    private const val THIRD_PARTY_COOKIES_KEY = "browser_third_party_cookies"
    private const val SPONSOR_BLOCK_KEY = "browser_sponsorblock_enabled"
    // New key makes the disabled default apply to existing installs as well as clean installs.
    private const val AUTO_PLAY_KEY = "browser_auto_play_media_v2"
    private const val SAVE_RECENT_MEDIA_KEY = "browser_save_recent_media_v2"
    private const val OPEN_TABS_KEY = "browser_open_tabs"
    private const val ACTIVE_TAB_KEY = "browser_active_tab"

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
        get() = getKey(THIRD_PARTY_COOKIES_KEY, false) ?: false
        set(value) = setKey(THIRD_PARTY_COOKIES_KEY, value)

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
        return allowedSites().any { allowed -> host == allowed || host.endsWith(".$allowed") }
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
}
