package com.lagradost.cloudstream3.ui.browser

import android.net.Uri
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import kotlinx.serialization.Serializable
import java.net.URLEncoder

@Serializable
data class BrowserBookmark(
    val url: String,
    val title: String = "",
    val addedAt: Long = 0L,
)

/**
 * Favourites / saved websites for the Browser.
 *
 * Entries live in the normal data store, which means they survive app restarts and are
 * included in CloudStream backups like other user preferences.
 */
object BrowserBookmarks {
    private const val KEY = "browser_saved_sites"

    fun getAll(): List<BrowserBookmark> {
        val saved = getKey<List<BrowserBookmark>>(KEY) ?: emptyList()
        return saved
            .filter { it.url.startsWith("http://") || it.url.startsWith("https://") }
            .distinctBy { bookmarkKey(it.url) }
            .sortedByDescending { it.addedAt }
    }

    fun isSaved(url: String): Boolean {
        val key = bookmarkKey(url)
        return getAll().any { bookmarkKey(it.url) == key }
    }

    /** Returns true when the site was added, false when it was removed. */
    fun toggle(url: String, title: String): Boolean {
        val cleanUrl = BrowserUrls.cleanNavigationUrl(url) ?: return false
        val existing = getAll().toMutableList()
        val index = existing.indexOfFirst { bookmarkKey(it.url) == bookmarkKey(cleanUrl) }
        if (index >= 0) {
            existing.removeAt(index)
            setKey(KEY, existing)
            return false
        }

        existing.add(
            0,
            BrowserBookmark(
                url = cleanUrl,
                title = title.trim().ifBlank { BrowserUrls.displayHost(cleanUrl) },
                addedAt = System.currentTimeMillis(),
            )
        )
        setKey(KEY, existing.take(250))
        return true
    }

    fun remove(url: String) {
        val key = bookmarkKey(url)
        val existing = getAll().filterNot { bookmarkKey(it.url) == key }
        setKey(KEY, existing)
    }

    private fun bookmarkKey(url: String): String =
        url.trim().substringBefore('#').lowercase().trimEnd('/')
}

object BrowserUrls {
    private const val SEARCH_URL = "https://www.google.com/search?q="

    fun normalizeInput(input: String): String {
        val value = input.trim()
        if (value.isEmpty()) return ""
        if (value.startsWith("http://", true) || value.startsWith("https://", true)) return value

        val looksLikeHost = !value.contains(' ') &&
                (value.contains('.') ||
                        value.startsWith("localhost", true) ||
                        value.matches(Regex("^\\d+(\\.\\d+){3}(:\\d+)?$")))
        if (looksLikeHost) {
            return if (value.startsWith("localhost", true) ||
                value.matches(Regex("^\\d+(\\.\\d+){3}(:\\d+)?$"))
            ) {
                "http://$value"
            } else {
                "https://$value"
            }
        }

        return SEARCH_URL + URLEncoder.encode(value, "UTF-8")
    }

    fun cleanNavigationUrl(url: String): String? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) return null
        // Fragments are real navigation state for single-page players (for example
        // footlinks.pages.dev/#watch?id=...). Stripping them makes the saved URL reopen the wrong
        // page, so keep them and let canonicalKey() decide what is the same media URL.
        return trimmed.ifBlank { null }
    }

    fun hostOf(url: String): String? = runCatching { Uri.parse(url)?.host }
        .getOrNull()
        ?.lowercase()
        ?.trimEnd('.')
        ?.takeIf { it.isNotBlank() }

    fun samePage(first: String, second: String): Boolean {
        val a = cleanNavigationUrl(first)?.lowercase()?.trimEnd('/') ?: return false
        val b = cleanNavigationUrl(second)?.lowercase()?.trimEnd('/') ?: return false
        return a == b
    }

    fun displayHost(url: String): String {
        val host = hostOf(url)
        return host?.removePrefix("www.")?.ifBlank { null } ?: url
    }

    fun displayUrl(url: String): String = url
        .substringAfter("://")
        .substringBefore('#')
        .ifBlank { url }

    fun pathLabel(url: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return url
        val path = uri.path?.takeIf { it.isNotBlank() && it != "/" } ?: ""
        val query = uri.query?.takeIf { it.isNotBlank() }?.let { "?$it" } ?: ""
        return (path + query).ifBlank { displayHost(url) }
    }
}
