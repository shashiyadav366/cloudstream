package com.lagradost.cloudstream3.ui.home

import android.content.Context
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.services.LiveEventScheduleWorker
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min

/**
 * Cricket-today row state for the new Compose home, ported from the fe69 local
 * home logic: PlayFy + Cricify schedules plus the in-app custom provider
 * (Hotstar cricket etc.) merged via [LiveEventSchedule], filtered
 * to live-or-today cards via [LiveEventNotifier.isLiveOrToday], independent of
 * the selected home provider, gated by the existing live-cricket toggle
 * ([LiveEventNotifier.isEnabled]). Notifications are scheduled for upcoming
 * events exactly as before. The old home's hero-slider takeover and Continue
 * Watching pruning for live cards are not ported (new home has its own hero).
 */
object CricketLiveState {
    private const val CACHE_MS = 2 * 60 * 1000L
    private const val RETRY_MS = 750L
    private const val MAX_RETRIES = 10

    val cards = MutableStateFlow<List<SearchResponse>>(emptyList())
    val apiName = MutableStateFlow<String?>(null)

    /** Cards streaming right now (PlayFy/Cricify currently-live + custom-live
     *  provider live cricket), shown first in the hero slider as in fe69. */
    val liveHeroCards = MutableStateFlow<List<SearchResponse>>(emptyList())

    private var job: Job? = null

    /** URLs served by the last successful fetch, for Continue Watching cleanup. */
    private var previousFetchedUrls: Set<String> = emptySet()

    @Volatile
    private var cachedAt = 0L

    fun isEnabled(): Boolean {
        val ctx = CloudStreamApp.context ?: return false
        return LiveEventNotifier.isEnabled(ctx)
    }

    fun refresh(scope: CoroutineScope, force: Boolean = false) {
        val ctx = CloudStreamApp.context ?: return
        if (!isEnabled()) {
            clear(ctx)
            return
        }
        if (!force) {
            if (System.currentTimeMillis() - cachedAt < CACHE_MS) return
            if (job?.isActive == true) return
        } else {
            job?.cancel()
        }
        job = scope.launch(Dispatchers.IO) {
            var attempts = 0
            while (true) {
                // All sources merged: PlayFy + Cricify schedules plus the
                // in-app custom provider (Hotstar cricket etc.), deduped.
                val fetchedList = mutableListOf<SearchResponse>()
                var primaryApiName: String? = null
                var anyResponse = false
                for (api in LiveEventSchedule.findApis()) {
                    val apiCards = runCatching { LiveEventSchedule.fetchCards(api) }
                        .onFailure { logError(it) }
                        .getOrNull()
                    if (apiCards != null) {
                        anyResponse = true
                        if (apiCards.isNotEmpty() && primaryApiName == null) {
                            primaryApiName = api.name
                        }
                        fetchedList += apiCards
                    }
                }
                val customCards = runCatching {
                    val customApi = LiveEventSchedule.findCustomApi()
                    if (customApi != null) {
                        withContext(Dispatchers.IO) {
                            LiveEventSchedule.fetchCustomCards(customApi)
                        }
                    } else null
                }.getOrNull().orEmpty()
                if (!anyResponse && customCards.isEmpty()) {
                    if (attempts++ >= MAX_RETRIES) {
                        cachedAt = 0L
                        return@launch
                    }
                    delay(RETRY_MS shl minOf(attempts - 1, 3))
                    if (!isEnabled()) return@launch
                    continue
                }
                val allFetched = (fetchedList + customCards).distinctBy { it.url }
                val todayCards = withContext(Dispatchers.IO) {
                    allFetched.filter { LiveEventNotifier.isLiveOrToday(it) }
                }
                cachedAt = System.currentTimeMillis()
                apiName.value = primaryApiName ?: LiveEventSchedule.findCustomApi()?.name
                cards.value = todayCards
                // Slider priority (fe69): matches streaming right now first,
                // plus the in-app custom provider's live cricket cards.
                val liveNow = todayCards.filter { LiveEventNotifier.isCurrentlyLive(it) }
                liveHeroCards.value = (liveNow + customCards).distinctBy { it.url }
                runCatching {
                    LiveEventNotifier.scheduleUpcomingEvents(ctx, allFetched)
                }.onFailure { logError(it) }
                // fe69 cleanup: drop Continue Watching entries whose live card
                // is no longer served by any source (ended/removed events).
                runCatching { cleanupEndedLiveCards(allFetched.map { it.url }.toSet()) }
                    .onFailure { logError(it) }
                return@launch
            }
        }
    }

    private fun cleanupEndedLiveCards(currentUrls: Set<String>) {
        val removedUrls = previousFetchedUrls - currentUrls
        previousFetchedUrls = currentUrls
        if (removedUrls.isEmpty()) return
        val entries = DataStoreHelper.getAllResumeStates() ?: return
        entries.forEach { entry ->
            val header = getKey<DownloadObjects.DownloadHeaderCached>(
                DOWNLOAD_HEADER_CACHE,
                DataStoreHelper.headerCacheKey(entry.parentId, entry.sourcePlugin)
            )
            val url = header?.url
            if (url != null && url in removedUrls) {
                DataStoreHelper.removeResumeWatching(
                    entry.parentId, entry.episodeId, url, entry.sourcePlugin
                )
                val parentId = entry.parentId
                if (parentId != null) {
                    ContinueWatching.notifyChanged(DataStoreHelper.selectedKeyIndex, parentId)
                }
            }
        }
    }

    fun clear(context: Context) {
        previousFetchedUrls = emptySet()
        job?.cancel()
        cachedAt = 0L
        cards.value = emptyList()
        apiName.value = null
        liveHeroCards.value = emptyList()
        runCatching { LiveEventNotifier.cancelScheduledEvents(context) }
        runCatching { LiveEventScheduleWorker.cancelPeriodicWork(context) }
    }
}
