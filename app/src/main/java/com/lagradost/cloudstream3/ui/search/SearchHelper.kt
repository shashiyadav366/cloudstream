package com.lagradost.cloudstream3.ui.search

import android.util.Log
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.isLiveStream
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_PLAY_FILE
import com.lagradost.cloudstream3.ui.download.DownloadButtonSetup
import com.lagradost.cloudstream3.ui.download.DownloadButtonSetup.handleDownloadClick
import com.lagradost.cloudstream3.ui.download.DownloadClickEvent
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.OfflinePlaybackHelper
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.START_ACTION_LOAD_EP
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.STANDALONE_MEDIA_API_NAME
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

object SearchHelper {
    private const val TAG = "SearchHelper"

    /** How long a stale card may take to re-resolve before falling back to the saved link. */
    private const val RESUME_LINK_REFRESH_TIMEOUT_MS = 45_000L

    private val refreshScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val resumeRefreshInProgress = AtomicBoolean(false)

    private fun needsLinkRefresh(card: DataStoreHelper.ResumeWatchingResult): Boolean =
        ResumeLinkRefresher.isStaleResumeMovie(card)


    /**
     * Re-resolves a stale movie entry from its provider, updates the saved
     * Continue Watching card to the fresh link, then plays it. If the provider
     * no longer serves the title, the card is removed instead of opening a dead
     * link. Falls back to the saved link (it may still work) and then to the
     * normal result page, exactly like a card that was never refreshed.
     */
    private fun refreshResumeCard(card: DataStoreHelper.ResumeWatchingResult) {
        if (!resumeRefreshInProgress.compareAndSet(false, true)) return
        showToast(R.string.loading)
        refreshScope.launch {
            try {
                val refreshResult: Pair<
                    ResumeLinkRefresher.ResumeLinkRefreshOutcome,
                    DataStoreHelper.ResumeWatchingResult?,
                    > = try {
                    withTimeoutOrNull(RESUME_LINK_REFRESH_TIMEOUT_MS) {
                        ResumeLinkRefresher.refreshResumeEntry(card)
                    } ?: Pair(ResumeLinkRefresher.ResumeLinkRefreshOutcome.UNKNOWN, null)
                } catch (e: Exception) {
                    Log.i(TAG, "stale resume link refresh failed for ${card.apiName}: ${e.message}")
                    Pair(ResumeLinkRefresher.ResumeLinkRefreshOutcome.UNKNOWN, null)
                }
                val outcome = refreshResult.first
                val fresh = refreshResult.second
                withContext(Dispatchers.Main) {
                    when (outcome) {
                        ResumeLinkRefresher.ResumeLinkRefreshOutcome.GONE -> {
                            DataStoreHelper.removeResumeWatching(
                                card.parentId,
                                card.id,
                                card.url,
                                card.sourcePlugin,
                            )
                            showToast(R.string.removed_from_continue_watching)
                            MainActivity.reloadStoredEvent(true)
                        }
                        ResumeLinkRefresher.ResumeLinkRefreshOutcome.FRESH -> {
                            if (fresh == null || !playResumeCardDirectly(fresh)) {
                                if (!playResumeCardDirectly(card)) {
                                    playResumeCardViaResultPage(card)
                                }
                            }
                        }
                        ResumeLinkRefresher.ResumeLinkRefreshOutcome.UNKNOWN -> {
                            if (!playResumeCardDirectly(card)) {
                                playResumeCardViaResultPage(card)
                            }
                        }
                    }
                }
            } finally {
                resumeRefreshInProgress.set(false)
            }
        }
    }



    /** The pre-direct-play path: open the provider page for this card. */
    private fun playResumeCardViaResultPage(card: DataStoreHelper.ResumeWatchingResult) {
        val id = card.id
        if (id == null && !card.isFromDownload) {
            // Live streams (and migrated history) have no saved episode id,
            // so resume from the latest entry to auto start playback
            loadSearchResult(card, START_ACTION_RESUME_LATEST)
        } else if (id == null) {
            showToast(R.string.error_invalid_id, Toast.LENGTH_SHORT)
        } else {
            if (card.isFromDownload) {
                handleDownloadClick(
                    DownloadClickEvent(
                        DOWNLOAD_ACTION_PLAY_FILE,
                        DownloadObjects.DownloadEpisodeCached(
                            name = card.name,
                            poster = card.posterUrl,
                            episode = card.episode ?: 0,
                            season = card.season,
                            id = id,
                            parentId = card.parentId ?: return,
                            score = null,
                            description = null,
                            cacheTime = System.currentTimeMillis(),
                            sourcePlugin = card.sourcePlugin,
                        )
                    )
                )
            } else {
                loadSearchResult(card, START_ACTION_LOAD_EP, id)
            }
        }
    }

    /**
     * Starts a Continue Watching entry directly in the player, skipping the provider page
     * load that used to happen first.
     *
     * Only movies take the direct player path. Live events still load the result page so
     * the playable session is resolved fresh, but that page auto-starts playback. Series
     * keep the result page because the episode list drives next/previous controls.
     *
     * @return true when the player was opened, false when the caller should use the regular
     * result page path instead (missing playable data, unknown plugin, or downloads).
     */
    private fun playResumeCardDirectly(card: DataStoreHelper.ResumeWatchingResult): Boolean {
        val tvType = card.type ?: return false
        if (!tvType.isMovieType() && !tvType.isLiveStream()) return false
        // Live events must open the original card way: load the provider page fresh so the
        // playable URL/session is current. Reusing stored episodeData after it expires
        // (e.g. 20+ minutes later) ends in a long load and "no link found". Movies keep
        // the direct path, except stale entries: those are re-resolved to a fresh link
        // first (see needsLinkRefresh), since some providers rotate their tokens and
        // the saved data stops working after a few days.
        if (tvType.isLiveStream()) return false

        val episodeData = card.episodeData?.takeIf { it.isNotBlank() } ?: return false

        // Keep source tracking consistent with online playback. RepoLinkGenerator can serve
        // a completed local download when preferDownloads is true, while preserving the same
        // plugin-scoped continue watching/progress state.
        val generator = RepoLinkGenerator.fromResume(
            episodeData = episodeData,
            apiName = card.apiName,
            sourcePlugin = card.sourcePlugin,
            id = card.id,
            parentId = card.parentId,
            episode = card.episode,
            season = card.season,
            tvType = tvType,
            name = card.name,
            poster = card.posterUrl,
            preferDownloads = true,
        ) ?: return false

        val act = activity as? FragmentActivity ?: return false
        act.navigate(
            R.id.global_to_navigation_player,
            GeneratorPlayer.newInstance(generator, 0),
        )
        return true
    }

    fun handleSearchClickCallback(callback: SearchClickCallback) {
        val card = callback.card
        when (callback.action) {
            SEARCH_ACTION_LOAD -> {
                // Every normal card click opens its detail page. Only Continue Watching
                // (SEARCH_ACTION_PLAY_FILE) skips that step and starts playback directly.
                loadSearchResult(card)
            }

            SEARCH_ACTION_PLAY_FILE -> {
                if (card is DataStoreHelper.ResumeWatchingResult &&
                    card.apiName == STANDALONE_MEDIA_API_NAME
                ) {
                    // Content played from outside the app has no provider page to open:
                    // restart the stored file/link directly.
                    val act = activity
                    if (act != null && OfflinePlaybackHelper.playStandalone(act, card.url)) return
                }

                if (card is DataStoreHelper.ResumeWatchingResult) {
                    // A card not watched for a while may carry a dead link (the provider
                    // rotated its urls): refresh it to the current link first, which
                    // also updates the saved card, then play as usual.
                    if (!card.isFromDownload && needsLinkRefresh(card)) {
                        refreshResumeCard(card)
                        return
                    }
                    // The entry still knows the plugin's playable data, so open the player
                    // straight away instead of loading the provider page and navigating
                    // through it first. Falls through to the normal path when unavailable.
                    if (!card.isFromDownload && playResumeCardDirectly(card)) return

                    playResumeCardViaResultPage(card)
                } else {
                    handleSearchClickCallback(
                        SearchClickCallback(SEARCH_ACTION_LOAD, callback.view, -1, callback.card)
                    )
                }
            }

            SEARCH_ACTION_SHOW_METADATA -> {
                (activity as? MainActivity?)?.apply {
                    loadPopup(callback.card)
                } ?: kotlin.run {
                    showToast(callback.card.name, Toast.LENGTH_SHORT)
                }
            }
        }
    }
}