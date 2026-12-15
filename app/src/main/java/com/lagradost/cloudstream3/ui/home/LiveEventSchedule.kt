package com.lagradost.cloudstream3.ui.home

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamProvider
import com.lagradost.cloudstream3.setSourcePlugin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Shared live cricket card access for the Home row/slider and background notifications. */
object LiveEventSchedule {
    /**
     * PlayFy is preferred; Cricify is the fallback.
     *
     * Matches the provider name loosely (plugin name + "live") instead of the exact display
     * name, so renaming a provider inside the plugin cannot silently drop the live row. The
     * extra "live" requirement keeps the plugin's other live sources from being picked
     * as the live row provider.
     */
    fun findApis(): List<MainAPI> = apis.withLock {
        fun findLiveApi(marker: String) = apis.firstOrNull { api ->
            api.name.contains(marker, ignoreCase = true) &&
                    api.name.contains("live", ignoreCase = true)
        }

        listOfNotNull(findLiveApi("playfy"), findLiveApi("cricify"))
    }

    /**
     * The in-app Custom Live Stream provider. It is not a downloaded live-event plugin,
     * so it is not part of [findApis], but its live cricket rows can still feed the
     * Home header slider.
     */
    fun findCustomApi(): MainAPI? =
        APIHolder.builtinProviders.firstOrNull { it is CustomLiveStreamProvider }

    /**
     * Returns all cricket cards from a plugin's 2-3 day schedule. The Home row
     * filters this down to live/today, while notifications use upcoming cards too.
     */
    suspend fun fetchCards(api: MainAPI): List<SearchResponse>? {
        val page = withContext(Dispatchers.IO) {
            runCatching {
                api.getMainPage(1, MainPageRequest("", "", true))
            }.getOrNull()
        } ?: return null

        val cards = page.items
            .filter { it.name.contains("cricket", ignoreCase = true) }
            .flatMap { it.list }
            .distinctBy { it.url }

        cards.forEach { it.setSourcePlugin(api.sourcePlugin) }
        return cards
    }

    /**
     * Live cricket cards from the in-app Custom Live Stream provider. Its live rows
     * already exclude ended events, so [fetchCards]-style schedule filtering is not
     * needed here.
     */
    suspend fun fetchCustomCards(api: MainAPI): List<SearchResponse>? {
        val provider = api as? CustomLiveStreamProvider ?: return null
        val cards = withContext(Dispatchers.IO) {
            runCatching { provider.getLiveCricketCards() }.getOrNull()
        } ?: return null

        cards.forEach { it.setSourcePlugin(api.sourcePlugin) }
        return cards
    }

    data class FetchedSchedule(
        val api: MainAPI,
        val cards: List<SearchResponse>,
    )

    /**
     * Returns PlayFy's cards when it has any. Cricify is called only if PlayFy is
     * unavailable or returns no cricket cards, so a normal refresh makes one call.
     */
    suspend fun fetchFirstAvailable(): FetchedSchedule? {
        var emptyFallback: FetchedSchedule? = null
        for (api in findApis()) {
            val cards = fetchCards(api) ?: continue
            val result = FetchedSchedule(api, cards)
            if (cards.isNotEmpty()) return result
            if (emptyFallback == null) emptyFallback = result
        }
        return emptyFallback
    }
}
