package com.lagradost.cloudstream3.providers.customlivestream

import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.util.concurrent.ConcurrentHashMap

/** Short-lived cache of resolved link descriptors, keyed by content and session profile. */
object LiveLinkCache {
    data class CachedLink(
        val name: String,
        val url: String,
        val type: ExtractorLinkType,
        val drm: CustomLiveStreamApi.StreamDrm? = null,
    )

    private data class Entry(val links: List<CachedLink>, val at: Long, val ttlMs: Long)

    private const val DEFAULT_TTL_MS = 60_000L
    const val SIGNED_TTL_MS = 5_000L
    private val entries = ConcurrentHashMap<String, Entry>()

    fun key(
        slug: String,
        streamType: String,
        sessionClass: String,
        languageProfile: String,
    ): String = listOf(slug, streamType, sessionClass, languageProfile).joinToString("|")

    fun get(key: String): List<CachedLink>? =
        entries[key]?.takeIf { System.currentTimeMillis() - it.at < it.ttlMs }?.links

    fun has(key: String): Boolean = !get(key).isNullOrEmpty()

    fun put(key: String, links: List<CachedLink>, ttlMs: Long = DEFAULT_TTL_MS) {
        if (links.isNotEmpty()) entries[key] = Entry(links, System.currentTimeMillis(), ttlMs)
    }

    fun invalidate(slug: String) {
        val prefix = "$slug|"
        entries.keys.toList().filter { it.startsWith(prefix) }.forEach { entries.remove(it) }
    }

    fun clear() = entries.clear()
}
