package com.lagradost.cloudstream3.ui.search

import com.lagradost.cloudstream3.APIHolder.getApiFromNameLoose
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.APIHolder.getApiFromSourceAndNameNull
import com.lagradost.cloudstream3.CloudStreamApp.Companion.context
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isLiveStream
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.STANDALONE_MEDIA_API_NAME
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager

/**
 * Re-resolves stale Continue Watching movie entries against their original
 * plugin. Some providers rotate the mirror host and the page/stream token, so
 * the link stored in a card dies after a few days even though the title is
 * unchanged; others drop the title entirely. This object finds the fresh link
 * (migrating the saved card to it) or proves the title is gone, without the
 * user having to open the plugin again.
 */
object ResumeLinkRefresher {
    /**
     * Saved playable data older than this is re-resolved before playing. A day
     * is well inside the lifetime of rotating tokens, and the entry timestamp
     * refreshes on every play, so cards watched daily keep the direct path.
     */
    private const val RESUME_LINK_REFRESH_AFTER_MS = 24L * 60 * 60 * 1000L

    /** A movie freshly resolved from its provider, ready to replace a stale saved entry. */
    private data class FreshMovie(
        val dataUrl: String,
        val url: String,
        val name: String,
        val poster: String?,
        val type: TvType?,
        val parentId: Int,
    )

    /**
     * Result of re-resolving a stale entry against its provider: [FRESH] the title
     * was found under a new link (the saved card has been updated), [GONE] the
     * provider no longer serves the title at all, [UNKNOWN] nothing conclusive
     * could be learned (plugin missing, network/search failure) so the saved
     * entry must be kept.
     */
    enum class ResumeLinkRefreshOutcome { FRESH, GONE, UNKNOWN }

    /** Whether [card]'s saved link is old enough that it should be re-resolved. */
    fun isStaleResumeMovie(card: DataStoreHelper.ResumeWatchingResult): Boolean {
        if (card.isFromDownload) return false
        if (card.apiName == STANDALONE_MEDIA_API_NAME) return false
        val tvType = card.type ?: return false
        if (!tvType.isMovieType() || tvType.isLiveStream()) return false
        if (card.episodeData.isNullOrBlank() || card.updateTime <= 0L) return false
        // A completed local download of this episode plays directly with no
        // provider link involved (see RepoLinkGenerator's preferDownloads
        // path), so the card must never be re-resolved, migrated, or removed
        // — not even when the provider has dropped the title.
        val episodeId = card.id
        val ctx = context
        if (episodeId != null && ctx != null &&
            VideoDownloadManager.isDownloadComplete(ctx, episodeId)
        ) {
            return false
        }
        return System.currentTimeMillis() - card.updateTime > RESUME_LINK_REFRESH_AFTER_MS
    }

    /**
     * Asks the provider for the title again (saved page first, then search by
     * name). On success the saved entry is migrated to the fresh page/stream
     * link under its new id, carrying the watch position over. When the saved
     * page no longer loads and the provider's own search (which succeeded)
     * contains nothing resembling the title, the title is gone from the
     * provider: reported as [ResumeLinkRefreshOutcome.GONE] so callers can drop
     * the saved card. Anything inconclusive stays [ResumeLinkRefreshOutcome.UNKNOWN]
     * and the saved entry is kept.
     */
    suspend fun refreshResumeEntry(
        card: DataStoreHelper.ResumeWatchingResult,
    ): Pair<ResumeLinkRefreshOutcome, DataStoreHelper.ResumeWatchingResult?> {
        val api = getApiFromSourceAndNameNull(card.apiName, card.sourcePlugin)
            ?: getApiFromNameNull(card.apiName)
            ?: getApiFromNameLoose(card.apiName, card.sourcePlugin)
            ?: return Pair(ResumeLinkRefreshOutcome.UNKNOWN, null)
        val (outcome, fresh) = loadFreshMovie(APIRepository(api), card)
        if (outcome != ResumeLinkRefreshOutcome.FRESH || fresh == null) {
            return Pair(outcome, null)
        }
        val header = DownloadObjects.DownloadHeaderCached(
            apiName = api.name,
            url = fresh.url,
            type = fresh.type ?: card.type ?: TvType.Movie,
            name = fresh.name,
            poster = fresh.poster ?: card.posterUrl,
            cacheTime = System.currentTimeMillis(),
            id = fresh.parentId,
            sourcePlugin = card.sourcePlugin,
        )
        DataStoreHelper.migrateResumeWatchingToFreshEntry(
            oldParentId = card.parentId,
            oldEpisodeId = card.id,
            newHeader = header,
            newEpisodeId = fresh.parentId,
            episode = card.episode,
            season = card.season,
            isFromDownload = false,
            sourcePlugin = card.sourcePlugin,
            episodeData = fresh.dataUrl,
        )
        // copy() drops the transient sourcePlugin, so restore it like other callers do.
        return Pair(
            ResumeLinkRefreshOutcome.FRESH,
            card.copy(
                name = header.name,
                url = header.url,
                apiName = header.apiName,
                type = header.type,
                posterUrl = header.poster,
                id = fresh.parentId,
                parentId = fresh.parentId,
                updateTime = System.currentTimeMillis(),
                episodeData = fresh.dataUrl,
            ).apply { sourcePlugin = card.sourcePlugin }
        )
    }

    private suspend fun loadFreshMovie(
        repo: APIRepository,
        card: DataStoreHelper.ResumeWatchingResult,
    ): Pair<ResumeLinkRefreshOutcome, FreshMovie?> {
        // The saved page sometimes still resolves and hands out a fresh stream
        // link even when the page URL itself is unchanged. Whether it resolved
        // at all is also the first half of the "title is gone" evidence below.
        var oldPageChecked = card.url.isBlank()
        var oldPageExists = false
        if (card.url.isNotBlank()) {
            when (val result = repo.load(card.url)) {
                is Resource.Success -> {
                    oldPageChecked = true
                    val loaded = result.value
                    val movie = loaded as? MovieLoadResponse
                    if (movie != null && resumeTitlesMatch(loaded.name, card.name)) {
                        oldPageExists = true
                        if (movie.dataUrl.isNotBlank() &&
                            movie.dataUrl != card.episodeData &&
                            !loaded.type.isLiveStream()
                        ) {
                            return Pair(
                                ResumeLinkRefreshOutcome.FRESH,
                                FreshMovie(
                                    dataUrl = movie.dataUrl,
                                    url = loaded.url.ifBlank { card.url },
                                    name = loaded.name,
                                    poster = loaded.posterUrl,
                                    type = loaded.type,
                                    parentId = loaded.getId(),
                                )
                            )
                        }
                    }
                }
                is Resource.Failure -> oldPageChecked = true
                else -> Unit // Loading: inconclusive, keep the saved entry.
            }
        }
        // Otherwise find the title the way the user does: search the plugin.
        var searchSucceeded = false
        var plausibleMatch = oldPageExists
        val queries = listOf(
            card.name,
            card.name.replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "").trim(),
        ).distinct()
        for (query in queries) {
            if (query.isBlank()) continue
            val searchResult = repo.search(query, 1)
            var items = (searchResult as? Resource.Success<SearchResponseList>)
                ?.value?.items.orEmpty()
            if (searchResult is Resource.Success) searchSucceeded = true
            if (items.isEmpty()) {
                val quickResult = repo.quickSearch(query)
                items = (quickResult as? Resource.Success<SearchResponseList>)
                    ?.value?.items.orEmpty()
                if (quickResult is Resource.Success) searchSucceeded = true
            }
            if (items.any { mightBeSameTitle(it, card) }) plausibleMatch = true
            val matches = items
                .filter { resumeTitlesMatch(it.name, card.name) }
                .filter { candidate ->
                    val type = candidate.type
                    type == null || (type.isMovieType() && !type.isLiveStream())
                }
                .sortedByDescending { candidate ->
                    !card.posterUrl.isNullOrBlank() && candidate.posterUrl == card.posterUrl
                }
                .take(3)
            for (match in matches) {
                loadMovieAt(repo, match.url, match.id, card)?.let { fresh ->
                    return Pair(ResumeLinkRefreshOutcome.FRESH, fresh)
                }
            }
        }
        // Gone only on positive evidence: the saved page was checked and is not
        // this title anymore, the provider's own search answered successfully,
        // and nothing in it plausibly is this title. A search/network failure
        // alone never removes a card.
        val gone = oldPageChecked && !oldPageExists && searchSucceeded && !plausibleMatch
        return Pair(
            if (gone) ResumeLinkRefreshOutcome.GONE else ResumeLinkRefreshOutcome.UNKNOWN,
            null
        )
    }

    /**
     * Loose existence check used only to protect a saved card from removal:
     * same poster, same title (allowing the year suffix), or one title
     * containing the other. Keeping a dead card is recoverable; deleting a
     * live one is not, so this errs toward "might still exist".
     */
    internal fun mightBeSameTitle(
        candidate: SearchResponse,
        card: DataStoreHelper.ResumeWatchingResult,
    ): Boolean {
        if (!card.posterUrl.isNullOrBlank() && candidate.posterUrl == card.posterUrl) {
            return true
        }
        if (resumeTitlesMatch(candidate.name, card.name)) return true
        val yearSuffix = Regex("\\s*\\(\\d{4}\\)\\s*$")
        val savedCore = DataStoreHelper.normalizedResumeTitle(card.name)
            .replace(yearSuffix, "").trim()
        val candidateCore = DataStoreHelper.normalizedResumeTitle(candidate.name)
            .replace(yearSuffix, "").trim()
        if (savedCore.isBlank() || candidateCore.isBlank()) return false
        return candidateCore.contains(savedCore) || savedCore.contains(candidateCore)
    }

    private suspend fun loadMovieAt(
        repo: APIRepository,
        url: String,
        candidateId: Int?,
        card: DataStoreHelper.ResumeWatchingResult,
    ): FreshMovie? {
        val loaded = (repo.load(url) as? Resource.Success<LoadResponse>)?.value ?: return null
        val movie = loaded as? MovieLoadResponse ?: return null
        if (movie.dataUrl.isBlank()) return null
        // Same stream data as the saved entry means nothing was refreshed: the
        // provider handed back the dead link again, so keep looking / fall back.
        if (movie.dataUrl == card.episodeData) return null
        if (loaded.type.isLiveStream()) return null
        if (!resumeTitlesMatch(loaded.name, card.name)) return null
        // A known poster that differs means a different edition/remake with a
        // similar title: never migrate the saved card onto it.
        val savedPoster = card.posterUrl
        val candidatePoster = movie.posterUrl
        if (!savedPoster.isNullOrBlank() &&
            !candidatePoster.isNullOrBlank() &&
            candidatePoster != savedPoster
        ) {
            return null
        }
        return FreshMovie(
            dataUrl = movie.dataUrl,
            url = loaded.url.ifBlank { url },
            name = loaded.name,
            poster = loaded.posterUrl,
            type = loaded.type,
            parentId = candidateId ?: loaded.getId(),
        )
    }

    /** Same title, allowing a trailing "(YYYY)" to be present on only one side. */
    internal fun resumeTitlesMatch(candidateName: String, cardName: String): Boolean {
        val candidate = DataStoreHelper.normalizedResumeTitle(candidateName)
        val saved = DataStoreHelper.normalizedResumeTitle(cardName)
        if (candidate.isBlank() || saved.isBlank()) return false
        if (candidate == saved) return true
        val yearRegex = Regex("\\((\\d{4})\\)\\s*$")
        val candidateYear = yearRegex.find(candidate)?.groupValues?.get(1)
        val savedYear = yearRegex.find(saved)?.groupValues?.get(1)
        if (candidateYear != null && savedYear != null && candidateYear != savedYear) return false
        val candidateNoYear = candidate.replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "").trim()
        val savedNoYear = saved.replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "").trim()
        return candidateNoYear.isNotBlank() && candidateNoYear == savedNoYear
    }
}
