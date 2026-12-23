package com.lagradost.cloudstream3.ui.home

import android.content.SharedPreferences
import android.os.Build
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.APIHolder.getApiFromSourceAndNameNull
import com.lagradost.cloudstream3.CloudStreamApp.Companion.context
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.setSourcePlugin
import com.lagradost.cloudstream3.isLiveStream
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamProvider
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamVisibility
import com.lagradost.cloudstream3.services.LiveEventScheduleWorker
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.APIRepository.Companion.noneApi
import com.lagradost.cloudstream3.ui.APIRepository.Companion.randomApi
import com.lagradost.cloudstream3.ui.player.OfflinePlaybackHelper
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_FOCUSED
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.search.SearchHelper
import com.lagradost.cloudstream3.ui.search.ResumeLinkRefresher
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.addProgramsToContinueWatching
import com.lagradost.cloudstream3.utils.AppContextUtils.filterHomePageListByFilmQuality
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.AppContextUtils.filterSearchResultByFilmQuality
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.STANDALONE_MEDIA_API_NAME
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.getCurrentAccount
import com.lagradost.cloudstream3.utils.DataStoreHelper.getViewPos
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class HomeViewModel : ViewModel() {
    companion object {
        private const val CRICKET_LIVE_CACHE_MS = 2 * 60 * 1000L
        private const val CRICKET_LIVE_PREF_KEY = LIVE_CRICKET_EVENTS_PREF_KEY
        // Plugin lists and the first live-event request can still be warming up when the
        // home screen is created. Retry briefly instead of caching an empty result, which
        // used to require reopening home before live cards appeared. The delay backs off
        // (750 ms, 1.5 s, 3 s, then every 6 s) so a failing request is not retried ~20 times
        // in 15 seconds while the user is looking at the home screen.
        private const val CRICKET_LIVE_RETRY_MS = 750L
        private const val CRICKET_LIVE_MAX_RETRIES = 10
        // Let plugin batches settle, then rebuild a custom home entry once so every
        // category shows without a manual refresh.
        private const val CUSTOM_HOME_REFRESH_DELAY_MS = 1500L
        // Some providers publish their categories before their cards are ready during
        // a cold start, and different categories can fail on different requests. Retry
        // an incomplete page a few times and merge the results, instead of leaving the
        // home screen stuck with headers only.
        private const val INCOMPLETE_HOME_RETRY_DELAY_MS = 1500L
        private const val INCOMPLETE_HOME_MAX_RETRIES = 3

        suspend fun getResumeWatching(): List<DataStoreHelper.ResumeWatchingResult>? {
            if (!DataStoreHelper.isWatchHistoryEnabled()) return emptyList()
            val resumeWatching = withContext(Dispatchers.IO) {
                DataStoreHelper.getAllResumeStates()?.sortedBy { -it.updateTime }
            }
            val resumeWatchingResult =
                withContext<List<DataStoreHelper.ResumeWatchingResult>?>(Dispatchers.IO) {
                val entries = resumeWatching?.mapNotNull { resume ->
                    // Each plugin keeps its own cached header so two plugins that play the
                    // same movie resolve to their own card instead of the last one loaded.
                    val headerKey = DataStoreHelper.headerCacheKey(
                        resume.parentId,
                        resume.sourcePlugin
                    )
                    val headerCache = getKey<DownloadObjects.DownloadHeaderCached>(
                        DOWNLOAD_HEADER_CACHE,
                        headerKey
                    )

                    val data = if (headerCache == null) {
                        // We store resume watching data in download header cache
                        // Because downloads automatically pruned outdated download headers we
                        // removed resume watching data. We should restore the data for affected users.
                        val oldData = getKey<DownloadObjects.DownloadHeaderCached>(
                            DOWNLOAD_HEADER_CACHE_BACKUP,
                            headerKey
                        ) ?: getKey<DownloadObjects.DownloadHeaderCached>(
                            // Entries saved before per-plugin headers existed live under the
                            // plain id.
                            DOWNLOAD_HEADER_CACHE_BACKUP,
                            resume.parentId.toString()
                        ) ?: return@mapNotNull null

                        // Restore data
                        setKey(DOWNLOAD_HEADER_CACHE, headerKey, oldData)
                        oldData
                    } else {
                        headerCache
                    }
                    resume to data
                } ?: return@withContext null

                entries.map { (resume, data) ->
                    val watchPos = getViewPos(resume.episodeId, resume.sourcePlugin)

                    DataStoreHelper.ResumeWatchingResult(
                        data.name,
                        data.url,
                        data.apiName,
                        data.type,
                        data.poster,
                        watchPos,
                        resume.episodeId,
                        resume.parentId,
                        resume.episode,
                        resume.season,
                        resume.isFromDownload,
                        updateTime = resume.updateTime,
                        episodeData = resume.episodeData,
                    ).apply {
                        sourcePlugin = resume.sourcePlugin
                    }
                }
            }
            // Collapse duplicates: the same movie/show can end up saved under multiple ids
            // (e.g. provider id changes). Entries of different plugins are never merged:
            // each plugin's play stays its own card, so it never redirects to another one.
            // Some providers rotate the mirror host and page token, so the same title is
            // saved under a new URL and id; identity is therefore plugin + provider +
            // normalized title (+ poster when present), not the exact URL. Entries are
            // sorted newest first, so the freshest copy wins.
            fun titleKey(card: DataStoreHelper.ResumeWatchingResult): String =
                "${card.apiName}|${DataStoreHelper.normalizedResumeTitle(card.name)}" +
                    "|${card.posterUrl.orEmpty()}"
            val scopedParentIds = resumeWatchingResult
                ?.filter { it.sourcePlugin != null }
                ?.mapNotNull { it.parentId }
                ?.toSet()
                .orEmpty()
            val scopedTitleKeys = resumeWatchingResult
                ?.filter { it.sourcePlugin != null }
                ?.map { titleKey(it) }
                ?.toSet()
                .orEmpty()
            return resumeWatchingResult
                // Once a title has a per-plugin card, hide the legacy shared card for the
                // same title so it does not linger as a duplicate.
                ?.filterNot {
                    it.sourcePlugin == null &&
                        (it.parentId in scopedParentIds || titleKey(it) in scopedTitleKeys)
                }
                // Browser videos and pasted browser links must never appear in the app-wide row.
                ?.filterNot {
                    it.apiName == STANDALONE_MEDIA_API_NAME &&
                            OfflinePlaybackHelper.isBrowserMediaUrl(it.url)
                }
                ?.distinctBy { card ->
                    if (card.apiName == STANDALONE_MEDIA_API_NAME) {
                        // Standalone files/links have their identity in the URL itself.
                        "standalone|${card.url}"
                    } else {
                        "${card.sourcePlugin.orEmpty()}|${titleKey(card)}"
                    }
                }
        }
    }

    fun deleteResumeWatching() {
        DataStoreHelper.deleteAllWatchHistory()
        loadResumeWatching()
    }

    var repo: APIRepository? = null

    private val _apiName = MutableLiveData<String>()
    val apiName: LiveData<String> = _apiName

    private val _currentAccount = MutableLiveData<DataStoreHelper.Account?>()
    val currentAccount: MutableLiveData<DataStoreHelper.Account?> = _currentAccount

    private val _randomItems = MutableLiveData<List<SearchResponse>?>(null)
    val randomItems: LiveData<List<SearchResponse>?> = _randomItems

    /** Shuffled pool the hero preview paginates through. Guarded by [previewLock]. */
    private var previewPool: List<SearchResponse> = listOf()

    private fun autoloadRepo(): APIRepository {
        return APIRepository(apis.withLock { apis.first { it.hasMainPage } })
    }

    private val _resumeWatching = MutableLiveData<List<SearchResponse>>()
    private val _previewUiState =
        MutableLiveData(HomePreviewUiState(isLoading = true))
    val previewUiState: LiveData<HomePreviewUiState> = _previewUiState

    val resumeWatching: LiveData<List<SearchResponse>> = _resumeWatching

    /**
     * Hero-preview state. Every field below is guarded by [previewLock] and only ever
     * replaced with immutable snapshots — never mutated after publishing — so the
     * slider, upgrade jobs and pagination can never observe a half-updated list.
     * [previewGeneration] is bumped whenever a page seeds the preview; upgrade jobs
     * from an older generation discard their result instead of writing into a newer
     * provider's slider.
     */
    private val previewLock = Any()
    private var previewPluginItems: List<LoadResponse> = emptyList()
    private val previewAddedUrls = mutableSetOf<String>()
    private var previewGeneration = 0L
    private var previewIsLoading = true
    private var previewLoadMoreInFlight = false
    private val previewJobs = mutableListOf<Job>()
    private var previewLivePluginItems: List<LoadResponse> = emptyList()
    private var previewCustomLiveItems: List<LoadResponse> = emptyList()

    private val _cricketLive = MutableLiveData<List<SearchResponse>>(emptyList())
    val cricketLive: LiveData<List<SearchResponse>> = _cricketLive
    private var cricketLiveJob: Job? = null

    /** Live cricket cards from the in-app Custom Live Stream provider, slider-only. */
    private val _customCricketLive = MutableLiveData<List<SearchResponse>>(emptyList())
    val customCricketLive: LiveData<List<SearchResponse>> = _customCricketLive
    private var customCricketJob: Job? = null

    @Volatile
    private var cricketLiveCachedAt = 0L

    @Volatile
    private var customCricketCachedAt = 0L

    /** The row is opt-in, so no live-event requests are made while it is off. */
    private fun isCricketLiveEnabled(): Boolean {
        val ctx = context ?: return false
        return LiveEventNotifier.isEnabled(ctx)
    }

    private fun clearCricketLive() {
        cricketLiveJob?.cancel()
        customCricketJob?.cancel()
        cricketLiveCachedAt = 0L
        customCricketCachedAt = 0L
        context?.let {
            LiveEventNotifier.cancelScheduledEvents(it)
            LiveEventScheduleWorker.cancelPeriodicWork(it)
        }
        if (_cricketLive.value?.isNotEmpty() == true) {
            _cricketLive.postValue(emptyList())
        }
        if (_customCricketLive.value?.isNotEmpty() == true) {
            _customCricketLive.postValue(emptyList())
        }
        synchronized(previewLock) {
            previewLivePluginItems = emptyList()
            previewCustomLiveItems = emptyList()
            publishPreviewStateLocked()
        }
    }

    private val cricketLivePreferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == CRICKET_LIVE_PREF_KEY) {
                if (isCricketLiveEnabled()) {
                    loadCricketLive(force = true)
                } else {
                    clearCricketLive()
                }
            }
        }

    private val watchHistoryPreferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == context?.getString(R.string.watch_history_key)) {
                reloadStored()
            }
        }

    /**
     * Fills the Cricket Live header row with the plugin's cricket cards.
     * PlayFy is used when available, otherwise Cricify. Independent of the selected
     * home provider.
     */
    fun loadCricketLive(force: Boolean = false) {
        if (!isCricketLiveEnabled()) {
            clearCricketLive()
            return
        }

        // The custom provider contributes to the hero slider only, so load it on its
        // own schedule instead of making it depend on PlayFy/Cricify succeeding.
        loadCustomCricketLive(force)

        if (!force) {
            if (System.currentTimeMillis() - cricketLiveCachedAt < CRICKET_LIVE_CACHE_MS) return
            if (cricketLiveJob?.isActive == true) return
        } else {
            cricketLiveJob?.cancel()
        }

        cricketLiveJob = viewModelScope.launchSafe {
            var attempts = 0
            while (true) {
                // PlayFy is tried first. Cricify is only called when PlayFy has no
                // cards, so the normal case makes one API call for the row and slider.
                val fetched = LiveEventSchedule.fetchFirstAvailable()

                // Extensions are typically loaded shortly after the home screen starts.
                // Keep retrying for a few seconds so the first visit gets live cards
                // without the user having to leave and reopen home.
                if (fetched == null) {
                    if (attempts++ >= CRICKET_LIVE_MAX_RETRIES) {
                        cricketLiveCachedAt = 0L
                        return@launchSafe
                    }
                    delay(CRICKET_LIVE_RETRY_MS shl minOf(attempts - 1, 3))
                    if (!isCricketLiveEnabled()) return@launchSafe
                    continue
                }

                // Date parsing for every card, alarm scheduling and work enqueueing used to
                // run on the main thread while the row appeared. Keep it off the UI thread.
                val cards = withContext(Dispatchers.IO) {
                    fetched.cards.filter { LiveEventNotifier.isLiveOrToday(it) }
                }
                // Remember exactly what the Cricket Live row is serving. If a match is
                // removed or ends, the next fetch can also drop it from Continue Watching.
                rememberCards(fetched.api, cards)

                if (!isCricketLiveEnabled()) return@launchSafe

                cricketLiveCachedAt = System.currentTimeMillis()
                _cricketLive.postValue(cards)
                // Slider precedence is resolved in one place (buildHomePreviewState);
                // only matches streaming right now may take over the hero slider.
                synchronized(previewLock) {
                    previewLivePluginItems = cards
                        .filter { LiveEventNotifier.isCurrentlyLive(it) }
                        .map { it.toHomePreviewLoadResponse() }
                    publishPreviewStateLocked()
                }
                cleanupLiveCards(listOf(fetched.api to cards))
                context?.let { ctx ->
                    withContext(Dispatchers.IO) {
                        LiveEventNotifier.scheduleUpcomingEvents(ctx, fetched.cards)
                    }
                }
                return@launchSafe
            }
        }
    }

    /**
     * Loads the in-app Custom Live Stream provider's live cricket cards for the hero
     * slider. The Cricket Live row itself stays PlayFy/Cricify; these cards are merged
     * only into the slider so both sources can be shown together.
     */
    private fun loadCustomCricketLive(force: Boolean = false) {
        if (!isCricketLiveEnabled()) return

        if (!force) {
            if (System.currentTimeMillis() - customCricketCachedAt < CRICKET_LIVE_CACHE_MS) return
            if (customCricketJob?.isActive == true) return
        } else {
            customCricketJob?.cancel()
        }

        customCricketJob = viewModelScope.launchSafe {
            val api = LiveEventSchedule.findCustomApi() ?: return@launchSafe
            val cards = LiveEventSchedule.fetchCustomCards(api) ?: return@launchSafe

            if (!isCricketLiveEnabled()) return@launchSafe

            customCricketCachedAt = System.currentTimeMillis()
            _customCricketLive.postValue(cards)
            synchronized(previewLock) {
                previewCustomLiveItems = cards.map { it.toHomePreviewLoadResponse() }
                publishPreviewStateLocked()
            }
            // The in-app provider serves every live row (cricket, public events, Live TV,
            // shows, sports) from one home page. This refresh only knows the cricket row,
            // so it must not replace that provider's full card set or prune Continue
            // Watching against it: doing so removed still-running public events. The
            // provider's own home load remembers every row and prunes against that.
            if (api !is CustomLiveStreamProvider) {
                rememberCards(api, cards)
                cleanupLiveCards(listOf(api to cards))
            }
        }
    }

    /**
     * The original cards last loaded for each plugin's first home page. Live stream
     * Continue Watching entries are checked against this instead of asking every plugin
     * again: if the plugin no longer returns the card, the original card is gone and the
     * saved entry can be dropped without a single extra request.
     */
    private data class LoadedHomeCards(
        val urls: Set<String>,
        val ids: Set<Int>,
        val names: Set<String>,
        val hasLiveCards: Boolean,
        /** URL each card is currently served under, keyed by stable card id. */
        val urlById: Map<Int, String> = emptyMap(),
        /** Same as [urlById], for cards whose id the provider changed. */
        val urlByName: Map<String, String> = emptyMap(),
    )

    private var loadedHomeCards: Map<String, LoadedHomeCards> = emptyMap()

    /** Guards against overlapping background verifications when reloads happen rapidly. */
    private val staleResumeCleanupRunning = AtomicBoolean(false)

    private fun homeCardsKey(api: MainAPI): String =
        "${api.sourcePlugin.orEmpty()}|${api.name}"

    /** Card titles are not unique across providers, so compare them case/space-insensitively. */
    private fun normalizeCardName(name: String): String =
        name.trim().lowercase().replace(Regex("\\s+"), " ")

    /**
     * Whether a saved entry is still one of the cards the plugin is currently serving.
     * Matching only by URL is not enough: live providers embed tokens, timestamps and
     * live scores in the card URL, so a still-running stream can get a different URL
     * between two loads. The id and the title stay stable, so they are checked too.
     */
    private fun LoadedHomeCards.contains(
        entry: DataStoreHelper.ResumeWatchingResult
    ): Boolean {
        if (entry.url.isNotBlank() && entry.url in urls) return true
        if (entry.parentId != null && entry.parentId in ids) return true
        return entry.name.isNotBlank() && normalizeCardName(entry.name) in names
    }

    /**
     * A multi-provider extension can export several live sources under one extension
     * file. Matching by file alone would check a card from one provider against another
     * provider's home page, which does not list it, so the provider name has to match.
     */
    private fun DataStoreHelper.ResumeWatchingResult.belongsTo(api: MainAPI): Boolean {
        val sameExtension = sourcePlugin == null || sourcePlugin == api.sourcePlugin
        return sameExtension && apiName == api.name
    }

    private fun toLoadedHomeCards(cards: List<SearchResponse>): LoadedHomeCards {
        val withUrl = cards.filter { it.url.isNotBlank() }
        return LoadedHomeCards(
            urls = withUrl.map { it.url }.toSet(),
            ids = cards.mapNotNull { it.id }.toSet(),
            names = cards.mapNotNull {
                it.name.takeIf(String::isNotBlank)?.let(::normalizeCardName)
            }.toSet(),
            hasLiveCards = cards.any { it.type?.isLiveStream() == true },
            urlById = withUrl.mapNotNull { card -> card.id?.let { it to card.url } }.toMap(),
            urlByName = withUrl.mapNotNull { card ->
                card.name.takeIf(String::isNotBlank)?.let { normalizeCardName(it) to card.url }
            }.toMap(),
        )
    }

    /** The cards of the plugin a saved entry came from, when that plugin was loaded. */
    private fun cardsFor(
        entry: DataStoreHelper.ResumeWatchingResult
    ): List<LoadedHomeCards> = loadedHomeCards.entries
        .filter { (key, _) ->
            key.substringAfterLast('|') == entry.apiName &&
                (entry.sourcePlugin == null ||
                    key.substringBeforeLast('|') == entry.sourcePlugin)
        }
        .map { it.value }

    /**
     * Live providers put the session or event id in the card URL, so the same still
     * running event can be served under a new URL between two loads. A Continue
     * Watching entry keeps the URL it was opened with, which then points at an event
     * page that no longer resolves any stream. The id and title stay stable, so they
     * are used to find the URL the provider is serving right now.
     */
    private fun freshLiveCardUrl(
        entry: DataStoreHelper.ResumeWatchingResult
    ): String? {
        // Only live entries are moved: a static title keeps its saved URL.
        if (entry.type?.isLiveStream() != true) return null
        val cards = cardsFor(entry)
        if (cards.isEmpty()) return null

        val freshUrl = entry.parentId?.let { id ->
            cards.firstNotNullOfOrNull { it.urlById[id] }
        } ?: entry.name.takeIf(String::isNotBlank)?.let { name ->
            val normalized = normalizeCardName(name)
            cards.firstNotNullOfOrNull { it.urlByName[normalized] }
        }

        return freshUrl?.takeIf { it.isNotBlank() }
    }

    /**
     * Moves live Continue Watching entries to the URL their provider serves them
     * under now, and persists it in the cached header so opening the card later
     * loads the current event page instead of an expired one.
     */
    private fun refreshLiveCardUrls(
        entries: List<DataStoreHelper.ResumeWatchingResult>
    ): List<DataStoreHelper.ResumeWatchingResult> {
        var changed = false
        val refreshed = entries.map { entry ->
            val freshUrl = freshLiveCardUrl(entry) ?: return@map entry
            val headerKey = DataStoreHelper.headerCacheKey(entry.parentId, entry.sourcePlugin)
            getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, headerKey)
                ?.let { header ->
                    setKey(DOWNLOAD_HEADER_CACHE, headerKey, header.copy(url = freshUrl))
                }
            changed = true
            // sourcePlugin is a transient, non-constructor property, so copy drops it.
            entry.copy(url = freshUrl).apply { sourcePlugin = entry.sourcePlugin }
        }
        return if (changed) refreshed else entries
    }

    @Synchronized
    private fun rememberCards(api: MainAPI, cards: List<SearchResponse>) {
        loadedHomeCards = loadedHomeCards + (homeCardsKey(api) to toLoadedHomeCards(cards))
    }

    private fun rememberHomeCards(api: MainAPI, data: List<HomePageResponse?>) {
        rememberCards(api, data.flatMap { it?.items.orEmpty() }.flatMap { it.list })
    }

    /**
     * Drops live stream entries that the current plugin is no longer serving. Only the
     * provider that just loaded its original cards is checked, and only when those cards
     * actually contain live streams, so a failed or non-live home page never removes
     * anything. The check is immediate: an entry not served by its own provider anymore
     * is removed as soon as that provider's home page loads.
     */
    private suspend fun applyLiveCardCleanup(
        entries: List<DataStoreHelper.ResumeWatchingResult>,
        api: MainAPI? = repo?.api,
        cardsOverride: List<SearchResponse>? = null,
        requireLiveCards: Boolean = true,
    ): List<DataStoreHelper.ResumeWatchingResult> {
        val currentApi = api ?: return entries
        val cards = cardsOverride?.let { toLoadedHomeCards(it) }
            ?: loadedHomeCards[homeCardsKey(currentApi)]
            ?: return entries
        if (requireLiveCards && !cards.hasLiveCards) return entries

        val goneEntries = entries.filter { entry ->
            entry.type?.isLiveStream() == true &&
                entry.belongsTo(currentApi) &&
                !cards.contains(entry)
        }
        if (goneEntries.isEmpty()) return entries

        withContext(Dispatchers.IO) {
            goneEntries.forEach { entry ->
                DataStoreHelper.removeResumeWatching(
                    entry.parentId,
                    entry.id,
                    entry.url,
                    entry.sourcePlugin
                )
            }
        }

        val goneKeys = goneEntries.map {
            Triple(it.parentId, it.sourcePlugin, it.url)
        }.toSet()
        return entries.filterNot {
            Triple(it.parentId, it.sourcePlugin, it.url) in goneKeys
        }
    }

    /**
     * Prunes Continue Watching after a Cricket Live refresh. This only touches live
     * entries from PlayFy/Cricify, so other providers and normal live-event cleanup
     * keep their existing behavior.
     */
    private suspend fun cleanupLiveCards(
        fetchedApis: List<Pair<MainAPI, List<SearchResponse>>>
    ) {
        if (fetchedApis.isEmpty()) return
        val entries = getResumeWatching() ?: return
        var cleaned = entries
        for ((api, cards) in fetchedApis) {
            cleaned = applyLiveCardCleanup(
                entries = cleaned,
                api = api,
                cardsOverride = cards,
                requireLiveCards = false,
            )
        }
        // The refresh also moves still served events to their new event page URL.
        cleaned = withContext(Dispatchers.IO) { refreshLiveCardUrls(cleaned) }
        if (cleaned != entries) {
            publishResumeWatching(cleaned)
        }
    }

    private fun publishResumeWatching(resumeWatchingResult: List<DataStoreHelper.ResumeWatchingResult>) {
        if (isLayout(TV) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ioSafe {
                // this WILL crash on non tvs, so keep this inside a try catch
                activity?.addProgramsToContinueWatching(resumeWatchingResult)
            }
        }
        _resumeWatching.postValue(resumeWatchingResult)
    }

    private fun loadResumeWatching() = viewModelScope.launchSafe {
        val resumeWatchingResult = getResumeWatching() ?: return@launchSafe
        // Nothing is requested here: the entry is compared with the original home cards
        // that are already loaded, so Continue Watching is never held up.
        val cleaned = applyLiveCardCleanup(resumeWatchingResult)
        val published = withContext(Dispatchers.IO) { refreshLiveCardUrls(cleaned) }
        publishResumeWatching(published)
        // Stale movie cards and live match cards are the exception: they are
        // verified against their plugin in the background so a card whose
        // title the plugin no longer serves disappears on its own instead of
        // lingering as a dead card.
        cleanupStaleResumeCards(published)
    }

    /**
     * Verifies saved entries against their original plugin in the background:
     * - stale movie entries are re-resolved (fresh link migrates the card,
     *   a title the plugin no longer serves removes it);
     * - live entries (e.g. a match card) are checked against the plugin's
     *   current listing — fetched here directly, so the user no longer has to
     *   open that plugin once for its cleanup to run. A match the plugin still
     *   lists keeps its card (moved to the current URL when it rotated); a
     *   match that is gone is removed.
     * Anything inconclusive (plugin missing, network/search failure, listing
     * without live cards) keeps the card untouched. Runs after publishing on
     * every Continue Watching load (first load and reloads alike), so Continue
     * Watching is never held up by these requests. A reload is only triggered
     * when the saved data actually changed, so this cannot loop: a refreshed
     * movie entry is no longer stale, a removed entry is gone, an inconclusive
     * check changes nothing.
     */
    private fun cleanupStaleResumeCards(
        entries: List<DataStoreHelper.ResumeWatchingResult>,
    ) {
        val movieCandidates = entries.filter { ResumeLinkRefresher.isStaleResumeMovie(it) }
        val liveCandidates = entries.filter { entry ->
            !entry.isFromDownload &&
                entry.apiName != STANDALONE_MEDIA_API_NAME &&
                entry.type?.isLiveStream() == true
        }
        if (movieCandidates.isEmpty() && liveCandidates.isEmpty()) return
        if (!staleResumeCleanupRunning.compareAndSet(false, true)) return
        viewModelScope.launchSafe(Dispatchers.IO) {
            try {
                var changed = false
                for (entry in movieCandidates) {
                    val refreshResult: Pair<
                        ResumeLinkRefresher.ResumeLinkRefreshOutcome,
                        DataStoreHelper.ResumeWatchingResult?,
                        > = try {
                        withTimeoutOrNull(45_000L) {
                            ResumeLinkRefresher.refreshResumeEntry(entry)
                        } ?: Pair(
                            ResumeLinkRefresher.ResumeLinkRefreshOutcome.UNKNOWN, null
                        )
                    } catch (e: Exception) {
                        Pair(ResumeLinkRefresher.ResumeLinkRefreshOutcome.UNKNOWN, null)
                    }
                    when (refreshResult.first) {
                        ResumeLinkRefresher.ResumeLinkRefreshOutcome.GONE -> {
                            DataStoreHelper.removeResumeWatching(
                                entry.parentId,
                                entry.id,
                                entry.url,
                                entry.sourcePlugin,
                            )
                            changed = true
                        }
                        ResumeLinkRefresher.ResumeLinkRefreshOutcome.FRESH -> {
                            // Only reload when the migration actually persisted (it
                            // is skipped in an NSFW session); otherwise the same
                            // stale entry would be refreshed again on the reload
                            // this triggers, looping forever.
                            val fresh = refreshResult.second
                            if (fresh != null &&
                                DataStoreHelper.getLastWatched(
                                    fresh.parentId,
                                    fresh.sourcePlugin
                                ) != null
                            ) {
                                changed = true
                            }
                        }
                        else -> Unit
                    }
                }
                if (liveCandidates.isNotEmpty()) {
                    changed = cleanupLiveResumeCards(liveCandidates) || changed
                }
                if (changed) loadResumeWatching()
            } finally {
                staleResumeCleanupRunning.set(false)
            }
        }
    }

    /**
     * Checks live entries against their plugin's current listing (fetched here,
     * without the user opening the plugin). Returns true if any card was
     * removed or moved to a fresh URL. Same evidence rules as
     * [applyLiveCardCleanup]: only a listing that actually contains live cards
     * can condemn an entry, and a still-listed match keeps its card.
     */
    private suspend fun cleanupLiveResumeCards(
        entries: List<DataStoreHelper.ResumeWatchingResult>,
    ): Boolean {
        var changed = false
        val byPlugin = entries.groupBy { it.sourcePlugin.orEmpty() + "|" + it.apiName }
        for ((_, group) in byPlugin) {
            val due = group
            val first = due.first()
            val api = getApiFromSourceAndNameNull(first.apiName, first.sourcePlugin)
                ?: getApiFromNameNull(first.apiName)
                ?: continue
            val pages = try {
                withTimeoutOrNull(45_000L) {
                    APIRepository(api).getMainPage(1)
                } as? Resource.Success<List<HomePageResponse?>>
            } catch (e: Exception) {
                null
            } ?: continue
            val cards = pages.value.flatMap { it?.items.orEmpty() }.flatMap { it.list }
            if (cards.isEmpty()) continue
            val loaded = toLoadedHomeCards(cards)
            // Remember the listing like a normal plugin open would, so the
            // existing live cleanup/URL refresh below can use it too.
            rememberCards(api, cards)
            if (!loaded.hasLiveCards) continue
            val kept = mutableListOf<DataStoreHelper.ResumeWatchingResult>()
            for (entry in due) {
                if (loaded.contains(entry) || loaded.namesContain(entry)) {
                    kept.add(entry)
                } else {
                    // Not in the listing: one last check via the plugin's own
                    // search, in case the match is served there but not on the
                    // fetched listing page. Only a plausible hit keeps it.
                    val searchResult = try {
                        withTimeoutOrNull(45_000L) {
                            APIRepository(api).search(entry.name, 1)
                        }
                    } catch (e: Exception) {
                        null
                    }
                    val stillSearchable = (searchResult as? Resource.Success<SearchResponseList>)
                        ?.value?.items?.any {
                            ResumeLinkRefresher.mightBeSameTitle(it, entry)
                        } == true
                    if (stillSearchable) {
                        kept.add(entry)
                    } else {
                        DataStoreHelper.removeResumeWatching(
                            entry.parentId,
                            entry.id,
                            entry.url,
                            entry.sourcePlugin,
                        )
                        changed = true
                    }
                }
            }
            if (kept.isNotEmpty()) {
                val refreshed = refreshLiveCardUrls(kept)
                // refreshLiveCardUrls reports a change whenever the plugin
                // serves a URL for the entry, even the one already saved;
                // count only real URL changes so the reload this triggers
                // does not loop.
                if (refreshed.zip(kept).any { (newEntry, oldEntry) ->
                        newEntry.url != oldEntry.url
                    }
                ) {
                    changed = true
                }
            }
        }
        return changed
    }

    /**
     * Loose keep-check for live titles: providers append scores/status to the
     * same match's card name, so an exact name match is too strict. Keeping a
     * card that is actually gone is recoverable; removing a live one is not.
     */
    private fun LoadedHomeCards.namesContain(
        entry: DataStoreHelper.ResumeWatchingResult,
    ): Boolean {
        val saved = normalizeCardName(entry.name)
        if (saved.isBlank()) return false
        return names.any { it.contains(saved) || saved.contains(it) }
    }

    private var onGoingLoad: Job? = null
    private var isCurrentlyLoadingName: String? = null
    private var incompleteHomeRetryJob: Job? = null
    private var incompleteHomeRetryKey: String? = null
    private var incompleteHomeRetryCount = 0

    /**
     * The last page shown for a provider. A refresh can come back with only some of
     * its rows filled (providers often fetch each category separately), so this is
     * used as a fallback until the remaining rows arrive. It is in-memory only and
     * keyed by provider, so switching providers never mixes their cards.
     */
    private var lastHomePagesKey: String? = null
    private var lastHomePages: List<HomePageResponse?>? = null

    /** True when the provider returned at least one section with cards. */
    private fun List<HomePageResponse?>.hasHomeCards(): Boolean =
        any { page -> page?.items?.any { it.list.isNotEmpty() } == true }

    /** True when the visible page has at least one card, not just category headers. */
    private fun Map<String, ExpandableHomepageList>.hasHomeCards(): Boolean =
        values.any { it.list.list.isNotEmpty() }

    /** True when a category row is present but has no cards in it. */
    private fun List<HomePageResponse?>.hasEmptyHomeSections(): Boolean =
        any { page -> page?.items?.any { it.list.isEmpty() } == true }

    /** True when a category row is visible but has no cards in it. */
    private fun Map<String, ExpandableHomepageList>.hasEmptyHomeSections(): Boolean =
        values.any { it.list.list.isEmpty() }

    /** A page is complete only when every section it returned has cards. */
    private fun List<HomePageResponse?>.isIncompleteHome(): Boolean =
        !hasHomeCards() || hasEmptyHomeSections()

    /**
     * Fills rows that came back empty from [fallback] (the cache or an earlier
     * retry). A partial provider response must not hide cards that are already
     * known, and a later retry can complete the remaining rows.
     */
    private fun mergeHomePages(
        primary: List<HomePageResponse?>,
        fallback: List<HomePageResponse?>?,
    ): List<HomePageResponse?> {
        if (fallback.isNullOrEmpty()) return primary

        val fallbackSections = fallback
            .flatMap { it?.items.orEmpty() }
            .filter { it.list.isNotEmpty() }
            .associateBy { HomeCategorySettings.normalize(it.name) }
        if (fallbackSections.isEmpty()) return primary

        val merged = primary.map { page ->
            page?.copy(
                items = page.items.map { section ->
                    if (section.list.isNotEmpty()) {
                        section
                    } else {
                        fallbackSections[HomeCategorySettings.normalize(section.name)]
                            ?.let { section.copy(list = it.list) }
                            ?: section
                    }
                }
            )
        }.toMutableList()

        // A partial response may omit a whole page/category. Recover those from
        // fallback, but only while the fresh response itself is incomplete: a
        // complete response is authoritative and may have removed a category.
        if (!primary.isIncompleteHome()) return merged

        val knownNames = merged
            .flatMap { it?.items.orEmpty() }
            .mapTo(HashSet()) { HomeCategorySettings.normalize(it.name) }
        fallback.forEach { page ->
            val missing = page?.items
                ?.filter { it.list.isNotEmpty() }
                ?.filterNot { HomeCategorySettings.normalize(it.name) in knownNames }
                .orEmpty()
            if (page != null && missing.isNotEmpty()) {
                merged += page.copy(items = missing)
            }
        }
        return merged
    }

    private fun clearIncompleteHomeRetry() {
        incompleteHomeRetryJob?.cancel()
        incompleteHomeRetryJob = null
        incompleteHomeRetryKey = null
        incompleteHomeRetryCount = 0
    }

    /**
     * A provider can return only part of its categories before it is ready to serve
     * all cards. Each retry is merged with what is already known, so the next
     * attempt can fill the remaining rows instead of replacing the visible cards.
     * Repeated incomplete responses are bounded.
     */
    private fun scheduleIncompleteHomeRetry(api: MainAPI) {
        val key = homeCardsKey(api)
        if (incompleteHomeRetryKey != key) {
            incompleteHomeRetryKey = key
            incompleteHomeRetryCount = 0
        }
        if (incompleteHomeRetryCount >= INCOMPLETE_HOME_MAX_RETRIES) return

        incompleteHomeRetryJob?.cancel()
        incompleteHomeRetryJob = viewModelScope.launchSafe {
            delay(INCOMPLETE_HOME_RETRY_DELAY_MS)
            if (repo?.api?.let { homeCardsKey(it) } != key) return@launchSafe
            val current = page.value
            if (
                current is Resource.Success &&
                current.value.hasHomeCards() &&
                !current.value.hasEmptyHomeSections()
            ) {
                return@launchSafe
            }
            if (isCurrentlyLoadingName != null) return@launchSafe
            incompleteHomeRetryCount++
            // A background retry must not clear the rows already on screen. It only
            // publishes the merged result when the provider responds.
            loadAndCancel(api, skipCache = false, silent = true)
        }
    }

    /**
     * Every new load gets a higher number. Responses belonging to an older
     * request are ignored, so two loads of the same provider cannot race and
     * let the slower/older one overwrite the cache or the visible page.
     */
    private val loadRequestId = AtomicLong(0)

    private fun loadAndCancel(
        api: MainAPI,
        skipCache: Boolean = false,
        silent: Boolean = false,
    ) {
        //println("loaded ${api.name}")
        onGoingLoad?.cancel()
        isCurrentlyLoadingName = api.name
        // Invalidate the previous request synchronously, before its coroutine can
        // observe itself as current one more time. The generation bump and the
        // final cache commit share HomeCache's gate: once this new generation is
        // assigned, an older request can no longer commit its cache entry.
        val requestId = HomeCache.withCommitGate { loadRequestId.incrementAndGet() }
        onGoingLoad = load(api, requestId, skipCache, silent)
    }

    data class ExpandableHomepageList(
        var list: HomePageList,
        var currentPage: Int,
        var hasNext: Boolean,
    )

    private val expandable: MutableMap<String, ExpandableHomepageList> = mutableMapOf()

    /**
     * Guards [expandable]. Loads and expansions run on background threads while the
     * UI may still read the published page, so the map must never be handed out live.
     */
    private val expandableLock = Any()

    private val _page =
        MutableLiveData<Resource<Map<String, ExpandableHomepageList>>>(Resource.Loading())
    val page: LiveData<Resource<Map<String, ExpandableHomepageList>>> = _page

    /**
     * Publishes an immutable snapshot of [expandable]. The UI iterates the page on
     * the main thread while a load/expand can still be filling in the live map on a
     * background thread; sharing the mutable instance caused a
     * ConcurrentModificationException in HomeFragment.submitHomePage.
     */
    private fun publishPageSnapshot() {
        val snapshot = synchronized(expandableLock) { expandable.toMap() }
        _page.postValue(Resource.Success(snapshot))
    }

    /**
     * Bumped whenever a real provider response (not a cache fallback) with cards is
     * published. The UI uses it to show the reload toast only after fresh data has
     * actually arrived.
     */
    var freshHomeVersion: Long = 0L
        private set

    val lock: MutableSet<String> = mutableSetOf()

    suspend fun expandAndReturn(name: String): ExpandableHomepageList? {
        if (lock.contains(name)) return null
        lock += name

        repo?.apply {
            waitForHomeDelay()

            val current = synchronized(expandableLock) { expandable[name] }
            current?.let {
                debugAssert({ !it.hasNext }) {
                    "Expand called when not needed"
                }

                val nextPage = it.currentPage + 1
                val next = getMainPage(nextPage, mainPage.indexOfFirst { it.name == name })
                if (next is Resource.Success) {
                    synchronized(expandableLock) {
                        next.value.filterNotNull().forEach { main ->
                            main.items.forEach { newList ->
                                val key = newList.name
                                expandable[key]?.apply {
                                    hasNext = main.hasNext
                                    currentPage = nextPage

                                    debugWarning({ newList.list.any { outer -> this.list.list.any { it.url == outer.url } } }) {
                                        "Expanded contained an item that was previously already in the list\n${list.name} = ${this.list.list}\n${newList.name} = ${newList.list}"
                                    }

                                    this.list.list += newList.list
                                    this.list.list.distinctBy { it.url } // just to be sure we are not adding the same shit for some reason
                                } ?: debugWarning {
                                    "Expanded an item not in main load named $key, current list is ${expandable.keys}"
                                }
                            }
                        }
                    }
                } else {
                    it.hasNext = false
                }
            }
            publishPageSnapshot()
        }

        lock -= name

        return synchronized(expandableLock) { expandable[name] }
    }

    // this is soo over engineered, but idk how I can make it clean without making the main api harder to use :pensive:
    fun expand(name: String) = viewModelScope.launchSafe {
        expandAndReturn(name)
    }

    /** Must be called with [previewLock] held. Posts one immutable merged snapshot. */
    private fun publishPreviewStateLocked() {
        _previewUiState.postValue(
            buildHomePreviewState(
                pluginItems = previewPluginItems,
                livePluginItems = previewLivePluginItems,
                customLiveItems = previewCustomLiveItems,
                hasMorePluginItems = previewAddedUrls.size < previewPool.size,
                isLoading = previewIsLoading,
            )
        )
    }

    private fun cancelPreviewJobsLocked() {
        previewJobs.forEach { it.cancel() }
        previewJobs.clear()
    }

    /**
     * Replaces the plugin preview with instant items built from cards already on
     * screen, so the slider paints with the rows instead of after detail requests.
     * Returns the new generation and the URLs the caller should upgrade in place.
     */
    private fun seedInstantPreview(candidates: List<SearchResponse>): Pair<Long, List<String>> {
        val pool = candidates.distinctBy { it.url }.shuffled()
        synchronized(previewLock) {
            previewGeneration++
            cancelPreviewJobsLocked()
            previewPool = pool
            previewAddedUrls.clear()
            val initial = pool.take(HOME_PREVIEW_INITIAL_COUNT)
            previewAddedUrls.addAll(initial.map { it.url })
            previewPluginItems = initial.map { it.toHomePreviewLoadResponse() }
            previewIsLoading = false
            previewLoadMoreInFlight = false
            publishPreviewStateLocked()
            _randomItems.postValue(pool)
            return previewGeneration to initial.map { it.url }
        }
    }

    /**
     * Replaces instant items with full detail loads, publishing each completion as it
     * lands so the first finished item upgrades first. Results from a superseded
     * generation (new page or provider) are dropped; a failed load keeps the instant
     * item instead of leaving a gap.
     */
    private fun upgradePreviewItems(generation: Long, urls: List<String>) {
        val currentRepo = repo ?: return
        urls.forEach { url ->
            val job = viewModelScope.launchSafe(Dispatchers.IO) {
                val loaded = (currentRepo.load(url) as? Resource.Success)?.value
                if (loaded != null) {
                    applyPreviewUpgrade(generation, url, loaded)
                } else {
                    synchronized(previewLock) {
                        if (generation == previewGeneration) previewLoadMoreInFlight = false
                    }
                }
            }
            synchronized(previewLock) { previewJobs += job }
        }
    }

    private fun applyPreviewUpgrade(
        generation: Long,
        requestedUrl: String,
        loaded: LoadResponse,
    ) {
        synchronized(previewLock) {
            if (generation != previewGeneration) return
            val index = previewPluginItems.indexOfFirst { it.url == requestedUrl }
            if (index >= 0) {
                // Keep the instant poster if the detail load somehow has none.
                if (loaded.posterUrl == null) {
                    loaded.posterUrl = previewPluginItems[index].posterUrl
                }
                previewPluginItems = previewPluginItems.toMutableList().apply {
                    this[index] = loaded
                }
            }
            previewLoadMoreInFlight = false
            publishPreviewStateLocked()
        }
    }

    /**
     * Appends the next pool card instantly, then upgrades it in the background. The
     * URL is reserved under [previewLock] before any suspension point, so rapid calls
     * can never request the same item twice.
     */
    fun loadMoreHomeScrollResponses() {
        val reserved = synchronized(previewLock) {
            if (previewLoadMoreInFlight || previewPool.isEmpty()) {
                null
            } else {
                val next = previewPool.firstOrNull { it.url !in previewAddedUrls }
                if (next == null) {
                    null
                } else {
                    previewAddedUrls += next.url
                    previewPluginItems =
                        previewPluginItems + next.toHomePreviewLoadResponse()
                    previewIsLoading = false
                    previewLoadMoreInFlight = true
                    publishPreviewStateLocked()
                    previewGeneration to next.url
                }
            }
        } ?: return
        upgradePreviewItems(reserved.first, listOf(reserved.second))
    }

    /** Shimmer for a load with no cached page to seed from; live cards still win. */
    private fun setPreviewLoading() {
        synchronized(previewLock) {
            previewGeneration++
            cancelPreviewJobsLocked()
            previewPluginItems = emptyList()
            previewPool = emptyList()
            previewAddedUrls.clear()
            previewLoadMoreInFlight = false
            previewIsLoading = true
            publishPreviewStateLocked()
        }
    }

    /** Terminal empty state: no homepage, or a load failed with nothing cached. */
    private fun publishPreviewFailure() {
        synchronized(previewLock) {
            previewGeneration++
            cancelPreviewJobsLocked()
            previewPluginItems = emptyList()
            previewPool = emptyList()
            previewAddedUrls.clear()
            previewLoadMoreInFlight = false
            previewIsLoading = false
            publishPreviewStateLocked()
        }
    }

    private fun applyHiddenCategories(
        rawValue: List<HomePageResponse?>,
        hiddenNormalized: Set<String>
    ): List<HomePageResponse?> {
        if (hiddenNormalized.isEmpty()) return rawValue
        return rawValue.mapNotNull { response ->
            val items = response?.items?.filterNot {
                HomeCategorySettings.normalize(it.name) in hiddenNormalized
            }.orEmpty()
            if (response == null || items.isEmpty()) null
            else response.copy(items = items)
        }
    }

    /**
     * Publishes one home page to the UI.
     *
     * A [fromCache] page is shown as soon as it is read from disk, but it does not
     * feed [rememberHomeCards] or [loadResumeWatching]: stale cards must never be
     * used to prune Continue Watching. The fresh response that follows does that a
     * moment later, after the rows are already on screen.
     */
    /**
     * The refresh failed, but the cached page already seeded instant preview items in
     * [renderHome]. Keep showing those instead of hiding the slider; only a cache
     * with no cards at all falls through to the empty state.
     */
    private fun publishCachedFallbackPreview() {
        synchronized(previewLock) {
            if (previewPluginItems.isEmpty()) {
                previewPool = emptyList()
                previewAddedUrls.clear()
                _randomItems.postValue(emptyList())
            }
            previewIsLoading = false
            publishPreviewStateLocked()
        }
    }

    private suspend fun renderHome(
        api: MainAPI,
        rawValue: List<HomePageResponse?>,
        hiddenNormalized: Set<String>,
        fromCache: Boolean,
    ) {
        try {
            val ctx = context
            if (ctx != null && !fromCache) {
                HomeCategorySettings.rememberCategories(
                    ctx,
                    HomeCategorySettings.providerKey(api),
                    rawValue.filterNotNull()
                        .flatMap { it.items }
                        .map { it.name }
                )
            }

            val loadedValue = applyHiddenCategories(rawValue, hiddenNormalized)

            if (!fromCache && !loadedValue.isIncompleteHome()) {
                rememberHomeCards(api, loadedValue)
            }

            val rendered = LinkedHashMap<String, ExpandableHomepageList>()
            loadedValue.forEach { home ->
                home?.items?.forEach { list ->
                    val filteredList =
                        ctx?.filterHomePageListByFilmQuality(list) ?: list
                    // Remember which plugin produced these items so opening one
                    // resolves that exact plugin (two plugins may share a name).
                    val homeSourcePlugin = api.sourcePlugin
                    if (homeSourcePlugin != null) {
                        filteredList.list.forEach { it.setSourcePlugin(homeSourcePlugin) }
                    }
                    rendered[list.name] =
                        ExpandableHomepageList(
                            filteredList.copy(
                                list = CopyOnWriteArrayList(
                                    filteredList.list
                                )
                            ), 1, home.hasNext
                        )
                }
            }
            synchronized(expandableLock) {
                expandable.clear()
                expandable.putAll(rendered)
            }

            // Publish the rows before the hero previews are loaded. Preview loading
            // makes several provider requests; waiting for them made the whole home
            // screen look empty on a cold start.
            publishPageSnapshot()

            // Seed the slider from the top cards of each row (the featured items a
            // plugin puts first), so it paints immediately — from cache on a cold
            // start, from the fresh page otherwise. Cached seeds are not upgraded:
            // the fresh response that follows re-seeds and upgrades them in place.
            val previewCandidates = rendered.values.flatMap {
                it.list.list.take(HOME_PREVIEW_CANDIDATES_PER_ROW)
            }
            val (previewGeneration, initialUrls) = seedInstantPreview(previewCandidates)

            if (fromCache) return

            upgradePreviewItems(previewGeneration, initialUrls)
            // The original cards are now known: prune live entries from this
            // plugin that it no longer serves.
            loadResumeWatching()
        } catch (e: Exception) {
            _randomItems.postValue(emptyList())
            logError(e)
        }
    }

    private fun load(
        api: MainAPI,
        requestId: Long,
        skipCache: Boolean = false,
        silent: Boolean = false,
    ): Job = ioSafe {
        // A silent background retry reloads the same provider. Reuse its repository
        // instead of rebuilding it, and never reset the provider name or the rows.
        if (!silent || repo?.api !== api) {
            repo = APIRepository(api)
        }

        if (!silent) {
            _apiName.postValue(repo?.name)
            _randomItems.postValue(listOf())
        }

        if (repo?.hasMainPage != true) {
            if (!silent) {
                _page.postValue(Resource.Success(emptyMap()))
                publishPreviewFailure()
            }
            return@ioSafe
        }

        // Hidden categories are skipped before the provider request when its
        // main page is declared as named entries. This saves both network
        // requests and homepage processing time; dynamic homepages are
        // filtered after loading below.
        val ctx = context
        val providerKey = HomeCategorySettings.providerKey(api)
        val hiddenCategories = ctx?.let {
            HomeCategorySettings.hiddenFor(it, providerKey)
        }.orEmpty()
        val hiddenNormalized = hiddenCategories
            .mapTo(HashSet(hiddenCategories.size)) { HomeCategorySettings.normalize(it) }
        val skipCategory: ((String) -> Boolean)? =
            if (hiddenNormalized.isEmpty()) null
            else { name -> HomeCategorySettings.normalize(name) in hiddenNormalized }

        // Each provider has its own cache entry, so switching to a new plugin
        // never shows the previous plugin's rows while the new one is fetching.
        // The cache is always read: skipCache only controls whether it is shown
        // immediately, not whether its rows may fill a partial fresh response.
        val cachedResult = ctx?.let {
            HomeCache.read(it, providerKey)
        }
        val cachedValue = cachedResult?.pages
        val hasCachedCards = cachedValue?.hasHomeCards() == true
        // Older than the expiry bucket: do not show it up front. It is still kept
        // as a fallback for when the refresh fails (e.g. offline).
        val useCacheImmediately =
            !skipCache && hasCachedCards && cachedResult?.isExpired != true

        // A newer load started while the cache was being read.
        if (requestId != loadRequestId.get()) return@ioSafe

        if (silent) {
            // Background retry: keep the rows and the spinner state the user is
            // looking at. Only the merged result is published below, so a retry
            // cannot blank the home screen or restart the shimmer.
        } else if (useCacheImmediately && cachedValue != null) {
            // Rows (and the instant slider seeded from them) appear immediately; the
            // request below refreshes them behind.
            renderHome(api, cachedValue, hiddenNormalized, fromCache = true)
        } else {
            _page.postValue(Resource.Loading())
            setPreviewLoading()
        }

        when (val data = repo?.getMainPage(1, null, skipCategory)) {
            is Resource.Success -> {
                // This response is stale; a newer request owns the cache and UI.
                if (requestId != loadRequestId.get()) return@ioSafe

                val rawValue = data.value
                val key = homeCardsKey(api)
                // The provider may have answered only part of its categories. Keep
                // the cards that were already on screen for the rows it skipped,
                // then let the retry below fill the rest.
                val fallbackValue = lastHomePages
                    ?.takeIf { lastHomePagesKey == key }
                    ?: cachedValue
                val mergedValue = mergeHomePages(rawValue, fallbackValue)
                val freshHasCards = rawValue.hasHomeCards()
                val hasCards = mergedValue.hasHomeCards()
                val isIncomplete = mergedValue.isIncompleteHome()
                if (ctx != null) {
                    if (freshHasCards) {
                        // Cache the merged page so a partial response cannot drop
                        // cards that were already known for other categories.
                        HomeCache.write(ctx, providerKey, mergedValue) {
                            requestId == loadRequestId.get()
                        }
                    } else if (!hasCachedCards) {
                        // Do not keep a headers-only page, but never throw away a
                        // previously good cache when the provider is briefly empty.
                        HomeCache.remove(ctx, providerKey) {
                            requestId == loadRequestId.get()
                        }
                    }
                }
                // The cache write suspends; a newer load may have started while it
                // ran. Re-check immediately before publishing this response.
                if (requestId != loadRequestId.get()) return@ioSafe

                lastHomePagesKey = key
                lastHomePages = mergedValue
                if (freshHasCards) {
                    freshHomeVersion++
                }

                // A response with no cards but known cards on screen is a failed
                // refresh: keep the current rows (and their instant slider seed);
                // publishCachedFallbackPreview below keeps that seed on screen.
                val isCacheOnly = !freshHasCards && hasCards
                renderHome(api, mergedValue, hiddenNormalized, fromCache = isCacheOnly)
                if (isCacheOnly && !silent) publishCachedFallbackPreview()

                if (isIncomplete) {
                    scheduleIncompleteHomeRetry(api)
                } else {
                    clearIncompleteHomeRetry()
                }
            }

            is Resource.Failure -> {
                if (requestId != loadRequestId.get()) return@ioSafe

                if (silent) {
                    // A failed background retry must never replace the visible cards
                    // with an error. Try again shortly if the page is still incomplete.
                    if (page.value is Resource.Success) scheduleIncompleteHomeRetry(api)
                    return@ioSafe
                }

                // Keeping cached rows is better than replacing them with an error
                // while the provider is temporarily unreachable or still loading.
                when {
                    useCacheImmediately -> publishCachedFallbackPreview()
                    // Expired cache was hidden while refreshing; show it now as an
                    // offline fallback instead of an error screen.
                    hasCachedCards && cachedValue != null -> {
                        renderHome(api, cachedValue, hiddenNormalized, fromCache = true)
                        publishCachedFallbackPreview()
                    }

                    else -> {
                        @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                        _page.postValue(data!!)
                        publishPreviewFailure()
                    }
                }
            }

            else -> Unit
        }
        if (requestId == loadRequestId.get()) {
            isCurrentlyLoadingName = null
        }
    }

    fun click(callback: SearchClickCallback) {
        if (callback.action == SEARCH_ACTION_FOCUSED) return
        val entry = callback.card as? DataStoreHelper.ResumeWatchingResult
        if (entry != null && entry.type?.isLiveStream() == true) {
            // Live Continue Watching always loads fresh, exactly like opening the original
            // card from home: find the current URL from loaded home pages. If home pages
            // aren't loaded yet, fall through to the saved URL — never load the provider's
            // main page, which some providers (PlayFy) cannot serve as a link source.
            val freshUrl = freshLiveCardUrl(entry)
            if (freshUrl != null) {
                SearchHelper.handleSearchClickCallback(
                    SearchClickCallback(
                        callback.action,
                        callback.view,
                        callback.position,
                        entry.copy(url = freshUrl).apply { sourcePlugin = entry.sourcePlugin },
                    )
                )
                return
            }
        }
        val freshUrl = entry?.let { freshLiveCardUrl(it) }
        if (entry == null || freshUrl == null) {
            SearchHelper.handleSearchClickCallback(callback)
            return
        }
        SearchHelper.handleSearchClickCallback(
            SearchClickCallback(
                callback.action,
                callback.view,
                callback.position,
                entry.copy(url = freshUrl).apply { sourcePlugin = entry.sourcePlugin },
            )
        )
    }

    private val _popup = MutableLiveData<Pair<ExpandableHomepageList, (() -> Unit)?>?>(null)
    val popup: LiveData<Pair<ExpandableHomepageList, (() -> Unit)?>?> = _popup

    fun popup(list: ExpandableHomepageList?, deleteCallback: (() -> Unit)? = null) {
        if (list == null)
            _popup.postValue(null)
        else
            _popup.postValue(list to deleteCallback)
    }

    private fun afterPluginsLoaded(forceReload: Boolean) {
        scheduleCustomHomeRefresh(CUSTOM_HOME_REFRESH_DELAY_MS)
        // Don't force reload on plugin-loaded events — the page already loads with
        // available plugins, and forcing reposts Resource.Loading() ~7× per cold start,
        // causing black screen jitter. The early-return guard skips if content exists.
        loadAndCancel(DataStoreHelper.currentHomePage, false)
        // Live cards can only be validated once the plugins that own them are loaded.
        loadResumeWatching()
        // Do not force: this event fires several times per cold start, and forcing cancels
        // and refetches the whole schedule every time. The 2 minute cache is only advanced
        // on success, so a first attempt that ran before the live plugins were loaded still
        // retries here, while a successful one is reused.
        loadCricketLive()
    }

    private fun afterMainPluginsLoaded(unused: Boolean = false) {
        scheduleCustomHomeRefresh(CUSTOM_HOME_REFRESH_DELAY_MS)
        loadAndCancel(DataStoreHelper.currentHomePage, false)
        loadResumeWatching()
        loadCricketLive()
    }

    private var customHomeRefreshJob: Job? = null

    /** True when the selected homepage is one of the user's own custom entries. */
    private fun isCustomHomeSelected(): Boolean {
        val ctx = context ?: return false
        val name = DataStoreHelper.currentHomePage ?: return false
        if (name == noneApi.name || name == randomApi.name) return false
        return CustomHomeSources.findByName(ctx, name) != null
    }

    /**
     * True when the custom entry on screen was built from fewer plugins than it can
     * resolve now — the cold-start case where its plugins finished loading after the
     * page was rendered. Purely in-memory state: no network, no provider request.
     */
    private fun customHomeIsStale(): Boolean {
        val ctx = context ?: return false
        val name = DataStoreHelper.currentHomePage ?: return false
        if (name == noneApi.name || name == randomApi.name) return false
        val source = CustomHomeSources.findByName(ctx, name) ?: return false
        val expected = CustomHomeSourceApi.resolvableCount(source, ctx)
        val current = repo?.api
        if (current == null || current.name != name) return expected > 0
        return current.mainPage.size != expected
    }

    /**
     * Rebuilds a custom homepage once, after the plugin batches of a cold start have
     * settled: one scheduled load instead of one fetch per plugin-loaded event. Never
     * waits — shows what is available now, fills in the rest after plugins load.
     */
    private fun scheduleCustomHomeRefresh(delayMs: Long) {
        if (!isCustomHomeSelected()) return
        customHomeRefreshJob?.cancel()
        customHomeRefreshJob = viewModelScope.launchSafe {
            delay(delayMs)
            val stale = customHomeIsStale()
            val waiting = page.value !is Resource.Success
            if (stale || (waiting && isCurrentlyLoadingName == null)) {
                loadAndCancel(DataStoreHelper.currentHomePage, true)
            }
        }
    }

    private fun reloadHome(unused: Boolean = false) {
        if (MainActivity.deferPluginsOnEmptyHome &&
            DataStoreHelper.currentHomePage.let {
                it == null || it == APIRepository.noneApi.name
            }
        ) {
            return
        }
        // A reload means "give me the current provider data", not the saved page.
        loadAndCancel(DataStoreHelper.currentHomePage, true, skipCache = true)
        loadCricketLive(force = true)
    }

    private fun onReloadStoredEvent(unused: Boolean) {
        reloadStored()
    }

    /**
     * Refresh button path: reload the selected home provider and fetch a fresh
     * cricket schedule/cards too, without leaving and reopening Home.
     */
    fun reloadHomeFromUI() {
        // skipCache is what makes ic_refresh always perform a real provider
        // request: the saved page is not shown up front, so the user sees the
        // loading state and then the fresh API response. Its rows are still used
        // to fill categories that the fresh response did not return.
        loadAndCancel(
            // Displayed name can be stuck on None after a transient lookup miss;
            // fall back to the persisted selection so reload can recover it.
            apiName.value?.takeIf { it != noneApi.name }
                ?: DataStoreHelper.currentHomePage
                ?: noneApi.name,
            forceReload = true,
            fromUI = true,
            skipCache = true,
        )
        loadCricketLive(force = true)
    }

    private fun reloadAccount(unused: Boolean = false) {
        _currentAccount.postValue(
            getCurrentAccount()
        )
    }

    init {
        MainActivity.afterPluginsLoadedEvent += ::afterPluginsLoaded
        MainActivity.mainPluginsLoadedEvent += ::afterMainPluginsLoaded
        MainActivity.reloadHomeEvent += ::reloadHome
        MainActivity.reloadStoredEvent += ::onReloadStoredEvent
        MainActivity.reloadAccountEvent += ::reloadAccount
        context?.let {
            PreferenceManager.getDefaultSharedPreferences(it)
                .registerOnSharedPreferenceChangeListener(cricketLivePreferenceListener)
            PreferenceManager.getDefaultSharedPreferences(it)
                .registerOnSharedPreferenceChangeListener(watchHistoryPreferenceListener)
        }
        // Cold start with no selected provider must not fetch schedules.
        if (!MainActivity.deferPluginsOnEmptyHome) {
            loadCricketLive()
        }
    }

    override fun onCleared() {
        context?.let {
            PreferenceManager.getDefaultSharedPreferences(it)
                .unregisterOnSharedPreferenceChangeListener(cricketLivePreferenceListener)
            PreferenceManager.getDefaultSharedPreferences(it)
                .unregisterOnSharedPreferenceChangeListener(watchHistoryPreferenceListener)
        }
        MainActivity.afterPluginsLoadedEvent -= ::afterPluginsLoaded
        MainActivity.mainPluginsLoadedEvent -= ::afterMainPluginsLoaded
        MainActivity.reloadHomeEvent -= ::reloadHome
        MainActivity.reloadStoredEvent -= ::onReloadStoredEvent
        MainActivity.reloadAccountEvent -= ::reloadAccount
        super.onCleared()
    }

    fun queryTextSubmit(query: String) {
        QuickSearchFragment.pushSearch(
            query,
            repo?.name?.let { arrayOf(it) })
    }

    fun queryTextChange(newText: String) {
        // do nothing
    }

    fun reloadStored() {
        loadResumeWatching()
    }

    fun click(load: LoadClickCallback) {
        // The preview hero carries plain LoadResponses, which have no plugin of their own.
        // The home provider that produced them does, so pass it along: without it both
        // extensions playing the same video would share one progress entry.
        loadResult(
            load.response.url,
            load.response.apiName,
            load.response.name,
            load.action,
            sourcePlugin = (load.response as? ResultViewModel2.LoadResponseFromSearch)?.sourcePlugin
                ?: repo?.api?.sourcePlugin,
        )
    }

    // only save the key if it is from UI, as we don't want internal functions changing the setting
    fun loadAndCancel(
        preferredApi: MainAPI,
        forceReload: Boolean = true,
        fromUI: Boolean = false,
        skipCache: Boolean = false,
    ) =
        ioSafe {
            if (fromUI) {
                DataStoreHelper.currentHomePage = preferredApi.name
                DataStoreHelper.currentHomeSource = preferredApi.sourcePlugin
            }
            loadAndCancel(preferredApi, skipCache)
            reloadAccount()
        }

    // only save the key if it is from UI, as we don't want internal functions changing the setting
    fun loadAndCancel(
        preferredApiName: String?,
        forceReload: Boolean = true,
        fromUI: Boolean = false,
        skipCache: Boolean = false,
    ) =
        ioSafe {
            //println("trying to load $preferredApiName")
            // Since plugins are loaded in stages this function can get called multiple times.
            // The issue with this is that the homepage may be fetched multiple times while the first request is loading
            // api?.let { expandable[it.name]?.list?.list?.isNotEmpty() } == true
            val currentPage = page.value

            // if we don't need to reload and we have a complete homepage or currently loading the same thing then return
            val currentLoading = isCurrentlyLoadingName
            // A complete page only counts when it belongs to the provider that was asked
            // for. The first cold-start load can run before the saved plugin is registered
            // and fall back to the in-app live provider; without this check that fallback
            // page would look complete and the plugins-loaded retry would never switch back.
            val currentApi = repo?.api
            val requestedSource = DataStoreHelper.currentHomeSource
            val showingRequestedProvider =
                preferredApiName == null ||
                    preferredApiName == noneApi.name ||
                    preferredApiName == randomApi.name ||
                    (
                        currentApi?.name == preferredApiName &&
                            (requestedSource == null || currentApi?.sourcePlugin == requestedSource)
                        )
            val hasCompleteHome =
                currentPage is Resource.Success &&
                    currentPage.value.hasHomeCards() &&
                    !currentPage.value.hasEmptyHomeSections() &&
                    showingRequestedProvider
            if (!forceReload && (hasCompleteHome || (currentLoading != null && currentLoading == preferredApiName))) {
                return@ioSafe
            }

            val customSource = if (
                preferredApiName != noneApi.name && preferredApiName != randomApi.name
            ) {
                context?.let { CustomHomeSources.findByName(it, preferredApiName) }
            } else {
                null
            }
            if (customSource != null) {
                // Never fall back to "None" for a custom entry — keep the custom name
                // on screen with loading state, load what plugins are ready now, and
                // let the debounced refresh fill in the rest after they settle.
                val customApi = context?.let {
                    CustomHomeSourceApi.create(customSource, it)
                }
                _page.postValue(Resource.Loading())
                _apiName.postValue(customSource.name)
                if (customApi == null) {
                    // Plugins behind this entry aren't loaded yet — show loading
                    // immediately, rebuild once they settle (1.5 s debounce).
                    if (!fromUI) {
                        scheduleCustomHomeRefresh(CUSTOM_HOME_REFRESH_DELAY_MS)
                    }
                } else {
                    if (fromUI) {
                        DataStoreHelper.currentHomePage = customApi.name
                        DataStoreHelper.currentHomeSource = null
                    }
                    loadAndCancel(customApi, skipCache = skipCache)
                }
                reloadAccount()
                return@ioSafe
            }

            val api =
                if (DataStoreHelper.currentHomeSource == null) {
                    getApiFromNameNull(preferredApiName)
                } else {
                    APIHolder.getApiFromSourceAndNameNull(
                        preferredApiName,
                        DataStoreHelper.currentHomeSource
                    ) ?: getApiFromNameNull(preferredApiName)
                }
            if (preferredApiName == noneApi.name) {
                // just set to random
                if (fromUI) {
                    DataStoreHelper.currentHomePage = noneApi.name
                    DataStoreHelper.currentHomeSource = null
                }
                loadAndCancel(noneApi, skipCache = skipCache)
            } else if (preferredApiName == randomApi.name) {
                // randomize the api, if none exist like if not loaded or not installed
                // then use nothing
                val ctx = context
                val validAPIs = ctx
                    ?.filterProviderByPreferredMedia(
                        includeNsfw = MainAPI.settingsForProvider.enableAdult
                    )
                    ?.filterNot {
                        HomeCategorySettings.isProviderFullyHidden(ctx, it) ||
                            CustomHomeSources.isBlockedProvider(it)
                    }
                if (validAPIs.isNullOrEmpty()) {
                    loadAndCancel(noneApi, skipCache = skipCache)
                } else {
                    val apiRandom = validAPIs.random()
                    loadAndCancel(apiRandom, skipCache = skipCache)
                    if (fromUI) {
                        DataStoreHelper.currentHomePage = apiRandom.name
                        DataStoreHelper.currentHomeSource = apiRandom.sourcePlugin
                    }
                }
            } else if (api == null) {
                // The provider must never look gone while its toggle is on: re-assert
                // it and retry the same lookup once before falling back to None.
                CustomLiveStreamVisibility.ensureRegistered()
                val retriedApi =
                    if (DataStoreHelper.currentHomeSource == null) {
                        getApiFromNameNull(preferredApiName)
                    } else {
                        APIHolder.getApiFromSourceAndNameNull(
                            preferredApiName,
                            DataStoreHelper.currentHomeSource
                        ) ?: getApiFromNameNull(preferredApiName)
                    }
                if (retriedApi != null) {
                    loadAndCancel(retriedApi, skipCache = skipCache)
                    reloadAccount()
                    return@ioSafe
                }
                // The plugin file may still be on disk while its provider is not
                // loaded (deferred startup or a lost registry entry). Load it now
                // instead of switching Home away from the saved provider.
                val loadContext = context
                if (preferredApiName != null && loadContext != null) {
                    runCatching {
                        PluginManager.reloadSinglePlugin(loadContext, preferredApiName)
                    }
                    val reloadedApi =
                        if (DataStoreHelper.currentHomeSource == null) {
                            getApiFromNameNull(preferredApiName)
                        } else {
                            APIHolder.getApiFromSourceAndNameNull(
                                preferredApiName,
                                DataStoreHelper.currentHomeSource
                            ) ?: getApiFromNameNull(preferredApiName)
                        }
                    if (reloadedApi != null) {
                        loadAndCancel(reloadedApi, skipCache = skipCache)
                        reloadAccount()
                        return@ioSafe
                    }
                }
                // A restore can point Home at an extension this device does not have,
                // because a backup never carries plugin files. Never strand Home on
                // "None" when something is usable: show the in-app live section when
                // it is on, otherwise the first provider that is really installed.
                // The restored selection is left untouched, so installing the
                // extension brings it back on the next load.
                val fallback = context?.let { ctx ->
                    ctx.filterProviderByPreferredMedia(
                        includeNsfw = MainAPI.settingsForProvider.enableAdult
                    ).firstOrNull { candidate ->
                        !HomeCategorySettings.isProviderFullyHidden(ctx, candidate) &&
                            !CustomHomeSources.isBlockedProvider(candidate)
                    }
                }
                val usableFallback = LiveEventSchedule.findCustomApi() ?: fallback
                if (usableFallback != null) {
                    // Plugins are still loading: the saved provider may still appear, so
                    // don't publish the fallback's name or start a second homepage fetch.
                    // Keep the saved name on screen behind the loading state; the
                    // plugins-loaded retry loads the real provider when it registers.
                    val pluginsSettled =
                        PluginManager.loadedOnlinePlugins || PluginManager.isSafeMode()
                    if (!pluginsSettled && !fromUI && preferredApiName != null) {
                        _page.postValue(Resource.Loading())
                        _apiName.postValue(preferredApiName)
                    } else {
                        // Never keep showing the in-app live provider after its
                        // toggle was turned off: it is unregistered, so Home must
                        // switch to the first installed provider below instead of
                        // reusing the removed instance already on screen.
                        val showingDisabledCls =
                            currentApi is CustomLiveStreamProvider &&
                                context?.let { !CustomLiveStreamVisibility.isEnabled(it) } == true
                        val alreadyShowing =
                            !showingDisabledCls &&
                                currentApi === usableFallback && currentPage is Resource.Success
                        if (!alreadyShowing) {
                            loadAndCancel(usableFallback, skipCache = skipCache)
                        } else {
                            _apiName.postValue(usableFallback.name)
                        }
                    }
                } else if (PluginManager.loadedOnlinePlugins || PluginManager.isSafeMode()) {
                    loadAndCancel(noneApi, skipCache = skipCache)
                } else {
                    _page.postValue(Resource.Loading())
                    if (preferredApiName != null)
                        _apiName.postValue(preferredApiName)
                }
            } else {
                // if the api is found, then set it to it and save key
                if (fromUI) {
                    DataStoreHelper.currentHomePage = api.name
                    DataStoreHelper.currentHomeSource = api.sourcePlugin
                }
                loadAndCancel(api, skipCache = skipCache)
            }
            reloadAccount()
        }
}