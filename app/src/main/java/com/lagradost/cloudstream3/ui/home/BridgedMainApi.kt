package com.lagradost.cloudstream3.ui.home

import android.content.Context
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Interceptor
import java.util.concurrent.ConcurrentHashMap

/**
 * Delegating [MainAPI] used only by the new Compose home (via AndroidRepository).
 *
 * Everything delegates to the real provider except [getMainPage], which:
 * - re-applies the local home's hidden-category rules (HomeCategorySettings)
 *   that the upstream shared ViewModel does not know about, and
 * - serves the fe69 [HomeCache] entry instantly on first load, refreshing it
 *   in the background and signalling one reload when fresh data lands
 *   (same behaviour as the old HomeViewModel: cache first, refresh behind).
 */
class BridgedMainApi(
    val delegate: MainAPI,
    private val onRefreshed: () -> Unit = {},
) : MainAPI() {

    companion object {
        // Providers already served from cache this process: only the first
        // load may be cache-served, later loads go straight to the network.
        // Cleared on plugin (re)load so a cold banner can be served again
        // and refreshed behind, exactly like fe69 re-read its cache per load.
        private val cacheServedProviders = ConcurrentHashMap.newKeySet<String>()

        fun clearServedCache() {
            cacheServedProviders.clear()
        }
        private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val writeMutex = Mutex()
    }

    override var name: String
        get() = delegate.name
        set(value) { delegate.name = value }

    override var mainUrl: String
        get() = delegate.mainUrl
        set(value) { delegate.mainUrl = value }

    override var lang: String
        get() = delegate.lang
        set(value) { delegate.lang = value }

    override var sequentialMainPage: Boolean
        get() = delegate.sequentialMainPage
        set(value) { delegate.sequentialMainPage = value }

    override var sequentialMainPageDelay: Long
        get() = delegate.sequentialMainPageDelay
        set(value) { delegate.sequentialMainPageDelay = value }

    override var sequentialMainPageScrollDelay: Long
        get() = delegate.sequentialMainPageScrollDelay
        set(value) { delegate.sequentialMainPageScrollDelay = value }

    override val supportedTypes: Set<TvType>
        get() = delegate.supportedTypes

    override val hasMainPage: Boolean
        get() = delegate.hasMainPage

    override val hasQuickSearch: Boolean
        get() = delegate.hasQuickSearch

    override val hasChromecastSupport: Boolean
        get() = delegate.hasChromecastSupport

    override val hasDownloadSupport: Boolean
        get() = delegate.hasDownloadSupport

    override val usesWebView: Boolean
        get() = delegate.usesWebView

    override val instantLinkLoading: Boolean
        get() = delegate.instantLinkLoading

    override val mainPage
        get() = delegate.mainPage

    override val loadLinksTimeoutMs: Long?
        get() = delegate.loadLinksTimeoutMs

    override val getMainPageTimeoutMs: Long?
        get() = delegate.getMainPageTimeoutMs

    override val searchTimeoutMs: Long?
        get() = delegate.searchTimeoutMs

    override val quickSearchTimeoutMs: Long?
        get() = delegate.quickSearchTimeoutMs

    override val loadTimeoutMs: Long?
        get() = delegate.loadTimeoutMs

    override val vpnStatus: VPNStatus
        get() = delegate.vpnStatus

    override val providerType: ProviderType
        get() = delegate.providerType

    override val dataSources: List<Pair<String, String>>
        get() = delegate.dataSources

    private fun filterHidden(
        response: HomePageResponse,
        context: Context,
        cacheKey: String,
    ): HomePageResponse {
        val hidden = HomeCategorySettings.hiddenFor(context, cacheKey)
        if (hidden.isEmpty()) return response
        val filtered = response.items.filterNot { list ->
            HomeCategorySettings.isHidden(hidden, list.name)
        }
        if (filtered.size == response.items.size) return response
        @Suppress("DEPRECATION_ERROR")
        return HomePageResponse(filtered, response.hasNext)
    }

    private fun hasCards(response: HomePageResponse?): Boolean =
        response?.items?.any { it.list.isNotEmpty() } == true

    private suspend fun refreshAndReload(context: Context, cacheKey: String) {
        val pages = mutableListOf<HomePageResponse?>()
        for ((index, entry) in delegate.mainPage.withIndex()) {
            if (index > 0 && delegate.sequentialMainPage) {
                delay(delegate.sequentialMainPageDelay)
            }
            pages += runCatching {
                delegate.getMainPage(1, MainPageRequest(entry.name, entry.data, entry.horizontalImages))
            }.getOrNull()
        }
        if (pages.none { hasCards(it) }) return
        writeMutex.withLock {
            HomeCache.write(context, cacheKey, pages)
        }
        onRefreshed()
    }

    private suspend fun mergeEntryIntoCache(
        context: Context,
        cacheKey: String,
        index: Int,
        entry: HomePageResponse,
    ) {
        writeMutex.withLock {
            val existing = HomeCache.read(context, cacheKey)?.pages?.toMutableList()
                ?: mutableListOf()
            while (existing.size <= index) existing.add(null)
            // Never overwrite a good cached entry with an empty fresh one.
            val currentHasCards = hasCards(existing.getOrNull(index))
            if (!hasCards(entry) && currentHasCards) return@withLock
            existing[index] = entry
            HomeCache.write(context, cacheKey, existing)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val context = CloudStreamApp.context
        // fe69: a fully-hidden plugin never contributes rows, even if it is
        // still the saved/active provider.
        if (context != null && HomeCategorySettings.isProviderFullyHidden(context, delegate)) {
            @Suppress("DEPRECATION_ERROR")
            return HomePageResponse(emptyList(), false)
        }
        val cacheKey = HomeCategorySettings.providerKey(delegate)
        val index = delegate.mainPage.indexOfFirst {
            it.name == request.name && it.data == request.data
        }.takeIf { it >= 0 }
            ?: delegate.mainPage.indexOfFirst { it.name == request.name }.takeIf { it >= 0 }

        if (page == 1 && context != null && index != null &&
            cacheServedProviders.add(cacheKey)
        ) {
            val cached = runCatching { HomeCache.read(context, cacheKey) }.getOrNull()
            val cachedEntry = cached?.pages?.getOrNull(index)
            if (cached != null && !cached.isExpired && hasCards(cachedEntry)) {
                refreshScope.launch { refreshAndReload(context, cacheKey) }
                return filterHidden(cachedEntry!!, context, cacheKey)
            }
        }

        val response = delegate.getMainPage(page, request) ?: return null
        if (page == 1 && context != null && index != null && hasCards(response)) {
            // Keep the on-disk cache warm even when serving fresh data.
            refreshScope.launch { mergeEntryIntoCache(context, cacheKey, index, response) }
        }
        return if (context != null) filterHidden(response, context, cacheKey) else response
    }

    override suspend fun load(url: String) = delegate.load(url)

    override suspend fun search(query: String): List<SearchResponse>? = delegate.search(query)

    override suspend fun search(query: String, page: Int) = delegate.search(query, page)

    override suspend fun quickSearch(query: String): List<SearchResponse>? =
        delegate.quickSearch(query)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = delegate.loadLinks(data, isCasting, subtitleCallback, callback)

    override suspend fun extractorVerifierJob(extractorData: String?) =
        delegate.extractorVerifierJob(extractorData)

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? =
        delegate.getVideoInterceptor(extractorLink)
}
