package com.lagradost.cloudstream3.ui.home

import android.widget.TextView
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.getSourcePlugin
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamApi
import com.lagradost.cloudstream3.ui.result.ResultViewModel2

/** Number of hero items shown as soon as a home page (cached or fresh) is known. */
const val HOME_PREVIEW_INITIAL_COUNT = 3

/**
 * Only the top cards of each visible plugin row are eligible for the hero slider.
 * Rows removed by customization (hidden categories) never reach the seed: seeding
 * builds from the already-filtered visible rows.
 */
const val HOME_PREVIEW_CANDIDATES_PER_ROW = 10

/**
 * The single, immutable snapshot the home header slider renders.
 *
 * [items] is already resolved by [buildHomePreviewState]: live cricket cards win over
 * plugin preview cards, so the UI never merges sources or guesses which list to show.
 * A state is either loading (nothing to show yet), showing [items], or failed/empty
 * ([isFailure]) — never more than one of those at a time.
 */
data class HomePreviewUiState(
    val items: List<LoadResponse> = emptyList(),
    val isLive: Boolean = false,
    val hasMore: Boolean = false,
    val isLoading: Boolean = false,
) {
    /** Nothing will be shown; the header hides the slider instead of shimmering forever. */
    val isFailure: Boolean get() = items.isEmpty() && !isLoading
}

/**
 * Merges the three preview sources into one renderable state.
 *
 * Live cricket (plugin schedule first, then the in-app custom provider) takes over the
 * slider whenever it has cards, de-duplicated by URL; otherwise the plugin preview is
 * shown and [hasMorePluginItems] decides whether pagination can continue. Loading and
 * failure are only reported while there is nothing to show, so a refresh or a failed
 * upgrade can never blank a slider that already has items.
 */
fun buildHomePreviewState(
    pluginItems: List<LoadResponse>,
    livePluginItems: List<LoadResponse>,
    customLiveItems: List<LoadResponse>,
    hasMorePluginItems: Boolean,
    isLoading: Boolean,
): HomePreviewUiState {
    val liveItems = (livePluginItems + customLiveItems).distinctBy { it.url }
    val items = liveItems.ifEmpty { pluginItems }
    return HomePreviewUiState(
        items = items,
        isLive = liveItems.isNotEmpty(),
        hasMore = liveItems.isEmpty() && hasMorePluginItems && items.isNotEmpty(),
        isLoading = isLoading && items.isEmpty(),
    )
}

/** Shows or clears the small red live dot in front of a slider title. */
fun TextView.setLiveDotIndicator(show: Boolean) {
    setCompoundDrawablesWithIntrinsicBounds(
        if (show) R.drawable.bg_live_dot_red else 0, 0, 0, 0
    )
    // One alphabet (space) gap between the dot and the title.
    compoundDrawablePadding = paint.measureText(" ").toInt().coerceAtLeast(1)
}

/**
 * True for the in-app live provider's cricket and sports cards, which are shown
 * with a red live dot in front of their title (matching their row cards).
 */
fun LoadResponse.isLiveDotCard(): Boolean {
    if (apiName != CustomLiveStreamApi.SOURCE) return false
    val path = url.lowercase()
    return "/cricket/" in path || "/sports/" in path
}

/**
 * Builds a slider-ready [LoadResponse] directly from a home [SearchResponse], with no
 * provider detail request. This is the instant first paint for both the plugin preview
 * and live cricket cards; plugin items are later replaced in place by their full
 * `repo.load()` result (plot, cast, backdrop, ...) when that request finishes.
 *
 * Fields a search card cannot know (plot, actors, duration, backdrop, logo) stay null
 * until the upgrade; everything the slider poster itself binds is already present.
 */
fun SearchResponse.toHomePreviewLoadResponse(): LoadResponse =
    ResultViewModel2.LoadResponseFromSearch(
        name = name,
        url = url,
        apiName = apiName,
        type = type ?: TvType.Others,
        posterUrl = posterUrl,
        year = (this as? MovieSearchResponse)?.year
            ?: (this as? TvSeriesSearchResponse)?.year,
        score = score,
        posterHeaders = posterHeaders,
        id = id,
        sourcePlugin = getSourcePlugin(),
    )
