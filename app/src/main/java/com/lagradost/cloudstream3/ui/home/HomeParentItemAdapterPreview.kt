package com.lagradost.cloudstream3.ui.home

import android.content.Context
import android.os.Bundle
import android.os.Parcelable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.navigation.NavigationBarItemView
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.ui.APIRepository.Companion.noneApi
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.plugins.RepositoryManager.getProviderLabel
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.databinding.FragmentHomeHeadBinding
import com.lagradost.cloudstream3.databinding.FragmentHomeHeadTvBinding
import com.lagradost.cloudstream3.mvvm.debugException
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.observe
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.ui.account.AccountHelper.showAccountEditDialog
import com.lagradost.cloudstream3.ui.account.AccountHelper.showAccountSelectLinear
import com.lagradost.cloudstream3.ui.account.AccountViewModel
import com.lagradost.cloudstream3.ui.result.FOCUS_SELF
import com.lagradost.cloudstream3.ui.result.ResultFragment.bindLogo
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.ui.result.setLinearListLayout
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_LOAD
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_SHOW_METADATA
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showOptionSelectStringRes
import com.lagradost.cloudstream3.utils.UIHelper.populateChips
import androidx.core.graphics.toColorInt
import com.lagradost.cloudstream3.ui.setRecycledViewPool

private const val SLIDER_AUTO_SLIDE_INTERVAL_MS = 8_000L

/** Fixed distance from the screen top to the home search/profile row. */
private const val SEARCH_ROW_TOP_MARGIN_DP = 35

class HomeParentItemAdapterPreview(
    private val viewModel: HomeViewModel,
    private val accountViewModel: AccountViewModel
) : ParentItemAdapter(
    id = "HomeParentItemAdapterPreview".hashCode(),
    clickCallback = {
        viewModel.click(it)
    }, moreInfoClickCallback = {
        viewModel.popup(it)
    }, expandCallback = {
        viewModel.expand(it)
    }) {
    override val headers = 1
    override fun onCreateHeader(parent: ViewGroup): ViewHolderState<Bundle> {
        val inflater = LayoutInflater.from(parent.context)
        val binding = if (isLayout(TV or EMULATOR)) FragmentHomeHeadTvBinding.inflate(
            inflater,
            parent,
            false
        ) else FragmentHomeHeadBinding.inflate(inflater, parent, false)

        if (binding is FragmentHomeHeadTvBinding && isLayout(EMULATOR)) {
            binding.homeWatchParentItemTitle.setCompoundDrawablesWithIntrinsicBounds(
                null,
                null,
                ContextCompat.getDrawable(
                    parent.context,
                    R.drawable.ic_baseline_arrow_forward_24
                ),
                null
            )
        }

        return HeaderViewHolder(binding, viewModel, accountViewModel)
    }

    override fun onViewDetachedFromWindow(holder: ViewHolderState<Bundle>) {
        when (holder) {
            is HeaderViewHolder -> {
                holder.onViewDetachedFromWindow()
            }
        }
    }

    override fun onViewAttachedToWindow(holder: ViewHolderState<Bundle>) {
        when (holder) {
            is HeaderViewHolder -> {
                holder.onViewAttachedToWindow()
            }
        }
    }

    private class HeaderViewHolder(
        val binding: ViewBinding,
        val viewModel: HomeViewModel,
        accountViewModel: AccountViewModel,
    ) :
        ViewHolderState<Bundle>(binding) {

        override fun save(): Bundle =
            Bundle().apply {
                putParcelable(
                    "resumeRecyclerView",
                    resumeRecyclerView.layoutManager?.onSaveInstanceState()
                )
                //putInt("previewViewpager", previewViewpager.currentItem)
            }

        override fun restore(state: Bundle) {
            state.getSafeParcelable<Parcelable>("resumeRecyclerView")?.let { recycle ->
                resumeRecyclerView.layoutManager?.onRestoreInstanceState(recycle)
            }
        }

        val previewAdapter = HomeScrollAdapter { view, position, item ->
            viewModel.click(
                LoadClickCallback(0, view, position, item)
            )
        }

        /** Whether the slider currently shows live cricket; switching resets to the first item. */
        private var showingLivePreview = false

        private fun moveSlider(offset: Int) {
            val count = previewAdapter.itemCount
            if (count <= 1) return
            val next = (previewViewpager.currentItem + offset).coerceIn(0, count - 1)
            if (next != previewViewpager.currentItem) {
                // Smooth swipe transition, full card to full card. Safe now that
                // the peeking transformer is gone and slider updates are deferred
                // until the pager settles, so it cannot freeze halfway.
                previewViewpager.setCurrentItem(next, true)
            }
        }

        /** The next page's art is loaded, so sliding to it shows a full image. */
        private fun nextSlideIsReady(): Boolean {
            val next = previewViewpager.currentItem + 1
            val item = previewAdapter.getItemOrNull(next) ?: return true
            return previewAdapter.isArtLoaded(item.backgroundPosterUrl ?: item.posterUrl)
        }

        private val autoSlideRunnable = object : Runnable {
            override fun run() {
                // Never move the slider while the user is interacting with it
                // (dragging or settling after a swipe/fling), and never slide to
                // a page whose image is still loading: that shows half an image
                // stuck at the side. Wait in short steps until it is ready.
                val idle = sliderScrollState == ViewPager2.SCROLL_STATE_IDLE
                val ready = idle && nextSlideIsReady()
                if (ready) moveSlider(1)
                if (itemView.isAttachedToWindow) {
                    itemView.postDelayed(
                        this,
                        if (ready) SLIDER_AUTO_SLIDE_INTERVAL_MS else 750L,
                    )
                }
            }
        }

        private fun startAutoSlide() {
            itemView.removeCallbacks(autoSlideRunnable)
            itemView.postDelayed(autoSlideRunnable, SLIDER_AUTO_SLIDE_INTERVAL_MS)
        }

        private fun stopAutoSlide() {
            itemView.removeCallbacks(autoSlideRunnable)
        }

        private val resumeAdapter = ResumeItemAdapter(
            nextFocusUp = itemView.nextFocusUpId,
            nextFocusDown = itemView.nextFocusDownId,
            removeCallback = { v ->
                try {
                    val context = v.context ?: return@ResumeItemAdapter
                    val builder: AlertDialog.Builder =
                        AlertDialog.Builder(context)
                    // Copy pasted from https://github.com/recloudstream/cloudstream/pull/1658/files
                    builder.apply {
                        setTitle(R.string.clear_history)
                        setMessage(
                            context.getString(R.string.delete_message).format(
                                context.getString(
                                    R.string.continue_watching
                                )
                            )
                        )
                        setNegativeButton(R.string.cancel) { _, _ -> /*NO-OP*/ }
                        setPositiveButton(R.string.delete) { _, _ ->
                            DataStoreHelper.deleteAllWatchHistory()
                            viewModel.reloadStored()
                        }
                        show().setDefaultFocus()
                    }
                } catch (t: Throwable) {
                    // This may throw a formatting error
                    logError(t)
                }
            },
            clickCallback = { callback ->
                if (callback.action != SEARCH_ACTION_SHOW_METADATA) {
                    viewModel.click(callback)
                    return@ResumeItemAdapter
                }

                // The touch popup cannot be opened from a TV remote, so the same
                // options are offered as a D-pad friendly dialog instead.
                if (isLayout(TV or EMULATOR)) {
                    showResumeCardMenu(callback.view.context) { option ->
                        when (option) {
                            ResumeCardOption.Play -> viewModel.click(
                                SearchClickCallback(
                                    START_ACTION_RESUME_LATEST,
                                    callback.view,
                                    -1,
                                    callback.card
                                )
                            )

                            ResumeCardOption.MoreInfo -> viewModel.click(
                                SearchClickCallback(
                                    SEARCH_ACTION_LOAD,
                                    callback.view,
                                    -1,
                                    callback.card
                                )
                            )

                            ResumeCardOption.Remove -> {
                                val card = callback.card
                                if (card is DataStoreHelper.ResumeWatchingResult) {
                                    DataStoreHelper.removeResumeWatching(
                                        card.parentId,
                                        card.id,
                                        card.url,
                                        card.sourcePlugin
                                    )
                                    viewModel.reloadStored()
                                }
                            }
                        }
                    }
                    return@ResumeItemAdapter
                }

                callback.view.context?.getActivity()?.showOptionSelectStringRes(
                    callback.view,
                    callback.card.posterUrl,
                    listOf(
                        R.string.action_open_watching,
                        R.string.action_remove_watching
                    ),
                    listOf(
                        R.string.action_open_play,
                        R.string.action_open_watching,
                        R.string.action_remove_watching
                    )
                ) { (isTv, actionId) ->
                    when (actionId + if (isTv) 0 else 1) {
                        // play
                        0 -> {
                            viewModel.click(
                                SearchClickCallback(
                                    START_ACTION_RESUME_LATEST,
                                    callback.view,
                                    -1,
                                    callback.card
                                )
                            )
                        }
                        //info
                        1 -> {
                            viewModel.click(
                                SearchClickCallback(
                                    SEARCH_ACTION_LOAD,
                                    callback.view,
                                    -1,
                                    callback.card
                                )
                            )
                        }
                        // remove
                        2 -> {
                            val card = callback.card
                            if (card is DataStoreHelper.ResumeWatchingResult) {
                                DataStoreHelper.removeResumeWatching(
                                    card.parentId,
                                    card.id,
                                    card.url,
                                    card.sourcePlugin
                                )
                                viewModel.reloadStored()
                            }
                        }
                    }
                }
            })
        private val cricketAdapter = HomeChildItemAdapter(
            id = "cricketLiveAdapter".hashCode(),
            nextFocusUp = itemView.nextFocusUpId,
            nextFocusDown = itemView.nextFocusDownId,
            clickCallback = { callback -> viewModel.click(callback) }
        ).apply {
            isHorizontal = true
            // Live cricket cards are 20% smaller than the poster scale.
            landscapeScale = 0.8f
        }

private val previewViewpager: ViewPager2 =
    itemView.findViewById(R.id.home_preview_viewpager)

private val previewViewpagerText: ViewGroup =
    itemView.findViewById(R.id.home_preview_viewpager_text)

/** Play/Info buttons row overlaid on the phone slider. Absent (null) on TV. */
private val previewTitleHolder: View? =
    itemView.findViewById(R.id.home_preview_title_holder)

/** Hero title + provider block overlaid on the phone slider. Absent on TV. */
private val previewTitleBlock: View? =
    itemView.findViewById(R.id.home_preview_title_block)

// private val previewHeader: FrameLayout = itemView.findViewById(R.id.home_preview)
private val resumeHolder: View =
    itemView.findViewById(R.id.home_watch_holder)

private val homePreviewShimmer: com.facebook.shimmer.ShimmerFrameLayout? =
    itemView.findViewById(R.id.home_preview_shimmer)

private val resumeRecyclerView: RecyclerView =
    itemView.findViewById(R.id.home_watch_child_recyclerview)

private val cricketHolder: View =
    itemView.findViewById(R.id.home_cricket_holder)

private val cricketRecyclerView: RecyclerView =
    itemView.findViewById(R.id.home_cricket_child_recyclerview)

private val headProfilePic: ImageView? =
    itemView.findViewById(R.id.home_head_profile_pic)

private val headProfilePicCard: View? =
    itemView.findViewById(R.id.home_head_profile_padding)

private val alternateHeadProfilePic: ImageView? =
    itemView.findViewById(R.id.alternate_home_head_profile_pic)

private val alternateHeadProfilePicCard: View? =
    itemView.findViewById(R.id.alternate_home_head_profile_padding)

private val topPadding: View? =
    itemView.findViewById(R.id.home_padding)

/** Search-row top margin before any status-bar offset, captured at init. */
private var searchRowInitialTopMargin: Int? = null

private val alternativeAccountPadding: View? =
    itemView.findViewById(R.id.alternative_account_padding)

private val homeNonePadding: View =
    itemView.findViewById(R.id.home_none_padding)
        
        fun onSelect(item: LoadResponse, position: Int) {
            (binding as? FragmentHomeHeadTvBinding)?.apply {
                homePreviewDescription.isGone = item.plot.isNullOrBlank()
                homePreviewDescription.text = item.plot?.html() ?: ""

                val scoreText = item.score?.toStringNull(0.1, 10, 1, false)

                scoreText?.let { score ->
                    homePreviewScore.text =
                        homePreviewScore.context.getString(R.string.extension_rating, score)

                    // while it should never fail, we do this just in case
                    val rating = score.toDoubleOrNull() ?: item.score?.toDouble() ?: 0.0

                    val color = when {
                        rating < 5.0 -> "#eb2f2f".toColorInt() // Red
                        rating < 8.0 -> "#eda009".toColorInt() // Yellow
                        else -> "#3bb33b".toColorInt() // Green
                    }
                    homePreviewScore.backgroundTintList =
                        android.content.res.ColorStateList.valueOf(color)
                }
                homePreviewScore.isGone = scoreText == null

                item.year?.let { year ->
                    homePreviewYear.text = year.toString()
                }
                homePreviewYear.isGone = item.year == null

                val duration = item.duration
                duration?.let { min ->
                    homePreviewDuration.text =
                        homePreviewDuration.context.getString(R.string.duration_format, min)
                }
                homePreviewDuration.isGone = duration == null || duration <= 0

                val castText = item.actors?.take(3)?.joinToString(", ") { it.actor.name }
                if (!castText.isNullOrBlank()) {
                    homePreviewCast.text =
                        homePreviewCast.context.getString(R.string.cast_format, castText)
                    homePreviewCast.isVisible = true
                } else {
                    homePreviewCast.isVisible = false
                }

                homePreviewText.text = cleanSliderTitle(item.name).html()
                val providerLabel = runCatching {
                    getApiFromNameNull(item.apiName)?.getProviderLabel()
                }.getOrNull().orEmpty()
                homePreviewProvider.text = providerLabel
                homePreviewProvider.isVisible = providerLabel.isNotBlank()
                homePreviewText.setLiveDotIndicator(item.isLiveDotCard())
                populateChips(
                    homePreviewTags,
                    item.tags?.take(6) ?: emptyList(),
                    R.style.ChipFilledSemiTransparent,
                    null
                )


                bindLogo(
                    url = item.logoUrl,
                    headers = item.posterHeaders,
                    titleView = homePreviewText,
                    logoView = homeBackgroundPosterWatermarkBadgeHolder
                )

                homePreviewTags.isGone =
                    item.tags.isNullOrEmpty()

                homePreviewInfoBtt.setOnClickListener { view ->
                    viewModel.click(
                        LoadClickCallback(0, view, position, item)
                    )
                }
            }
            (binding as? FragmentHomeHeadBinding)?.apply {
                //homePreviewImage.setImage(item.posterUrl, item.posterHeaders)

                homePreviewTitle.text = cleanSliderTitle(item.name).html()
                val providerLabel = runCatching {
                    getApiFromNameNull(item.apiName)?.getProviderLabel()
                }.getOrNull().orEmpty()
                homePreviewProvider.text = providerLabel
                homePreviewProvider.isVisible = providerLabel.isNotBlank()

                homePreviewPlay.setOnClickListener { view ->
                    viewModel.click(
                        LoadClickCallback(
                            START_ACTION_RESUME_LATEST,
                            view,
                            position,
                            item
                        )
                    )
                }

                homePreviewInfo.setOnClickListener { view ->
                    viewModel.click(
                        LoadClickCallback(0, view, position, item)
                    )
                }

            }
        }

        private var sliderScrollState = ViewPager2.SCROLL_STATE_IDLE
        private var pendingSliderState: HomePreviewUiState? = null

        /**
         * Defers slider list updates until the pager is idle. Applying a new list (or
         * jumping to a centered position) mid-swipe/settle can freeze the pager with
         * a card half on screen; the pending state applies as soon as it settles.
         */
        private val sliderScrollCallback: ViewPager2.OnPageChangeCallback =
            object : ViewPager2.OnPageChangeCallback() {
                override fun onPageScrollStateChanged(state: Int) {
                    sliderScrollState = state
                    // While the user is dragging, auto-slide pauses; once settled it
                    // resumes with a full interval instead of firing mid-interaction.
                    if (state == ViewPager2.SCROLL_STATE_DRAGGING) {
                        stopAutoSlide()
                    }
                    if (state == ViewPager2.SCROLL_STATE_IDLE) {
                        startAutoSlide()
                        pendingSliderState?.let { pending ->
                            pendingSliderState = null
                            showSlider(pending)
                        }
                    }
                }
            }

        private val previewCallback: ViewPager2.OnPageChangeCallback =
            object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    val realPosition = previewAdapter.realPosition(position)
                    if (previewAdapter.isLastItem(position) && previewAdapter.hasMoreItems) {
                        previewAdapter.hasMoreItems = false // don't make two requests
                        viewModel.loadMoreHomeScrollResponses()
                    }
                    val item = previewAdapter.getItemOrNull(position) ?: return
                    onSelect(item, realPosition)
                }
            }

        fun onViewDetachedFromWindow() {
            stopAutoSlide()
            previewViewpager.unregisterOnPageChangeCallback(previewCallback)
            previewViewpager.unregisterOnPageChangeCallback(sliderScrollCallback)
        }

        init {
            // No page transformer: the previous padding effect let the next card
            // peek at half width while the current card was at rest.
            previewViewpager.adapter = previewAdapter
            // Bind neighbouring pages ahead of the swipe so their artwork is
            // already loading when the user lands on them.
            previewViewpager.offscreenPageLimit = 2
            resumeRecyclerView.adapter = resumeAdapter
            cricketRecyclerView.adapter = cricketAdapter
            cricketRecyclerView.setLinearListLayout(
                nextLeft = R.id.nav_rail_view,
                nextRight = FOCUS_SELF
            )

            resumeRecyclerView.setLinearListLayout(
                nextLeft = R.id.nav_rail_view,
                nextRight = FOCUS_SELF
            )

            // Pull the search row below the status bar using the real inset. (The
            // old status_bar_height dimen can be 0 on newer Android, which left
            // the field touching the top edge of the screen.) The Home fragment
            // consumes window insets at its root, so they never dispatch down to
            // this row — onViewAttachedToWindow() reads them from the window
            // directly; this listener covers any later dispatch that does arrive.
            topPadding?.let { searchRow ->
                // Margin, not padding: this row has a fixed height, so padding
                // would squeeze and clip its contents instead of pushing the
                // whole row down (the original fixPaddingStatusbarMargin did
                // exactly this margin adjustment).
                val initialTopMargin =
                    (searchRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
                searchRowInitialTopMargin = initialTopMargin
                ViewCompat.setOnApplyWindowInsetsListener(searchRow) { view, insets ->
                    val topMargin = initialTopMargin +
                        (SEARCH_ROW_TOP_MARGIN_DP * view.resources.displayMetrics.density).toInt()
                    (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                        params.topMargin = topMargin
                        view.layoutParams = params
                    }
                    insets
                }
                ViewCompat.requestApplyInsets(searchRow)
            }

            headProfilePicCard?.isGone = isLayout(TV or EMULATOR)
            alternateHeadProfilePicCard?.isGone = isLayout(TV or EMULATOR)

            (headProfilePic ?: alternateHeadProfilePic)?.observe(viewModel.currentAccount) { currentAccount ->
                headProfilePic?.loadImage(currentAccount?.image)
                alternateHeadProfilePic?.loadImage(currentAccount?.image)
            }

            headProfilePicCard?.setOnClickListener {
                activity?.showAccountSelectLinear()
            }

            fun showAccountEditBox(context: Context): Boolean {
                val currentAccount = DataStoreHelper.getCurrentAccount()
                return if (currentAccount != null) {
                    showAccountEditDialog(
                        context = context,
                        account = currentAccount,
                        isNewAccount = false,
                        accountEditCallback = { accountViewModel.handleAccountUpdate(it, context) },
                        accountDeleteCallback = {
                            accountViewModel.handleAccountDelete(
                                it,
                                context
                            )
                        }
                    )
                    true
                } else false
            }

            alternateHeadProfilePicCard?.setOnLongClickListener {
                showAccountEditBox(it.context)
            }
            headProfilePicCard?.setOnLongClickListener {
                showAccountEditBox(it.context)
            }

            alternateHeadProfilePicCard?.setOnClickListener {
                activity?.showAccountSelectLinear()
            }

            (binding as? FragmentHomeHeadTvBinding)?.apply {
                /*homePreviewChangeApi.setOnClickListener { view ->
                    view.context.selectHomepage(viewModel.repo?.name) { api ->
                        viewModel.loadAndCancel(api, forceReload = true, fromUI = true)
                    }
                }
                homePreviewReloadProvider.setOnClickListener {
                    viewModel.reloadHomeFromUI()
                    showToast(R.string.action_reload, Toast.LENGTH_SHORT)
                    true
                }
                homePreviewSearchButton.setOnClickListener { _ ->
                    // Open blank screen.
                    viewModel.queryTextSubmit("")
                }*/

                // A workaround to the focus problem of always centering the view on focus
                // as that causes higher android versions to stretch the ui when switching between shows
                var lastFocusTimeoutMs = 0L
                homePreviewInfoBtt.setOnFocusChangeListener { view, hasFocus ->
                    val lastFocusMs = lastFocusTimeoutMs
                    // Always reset timer, as we only want to update
                    // it if we have not interacted in half a second
                    lastFocusTimeoutMs = System.currentTimeMillis()
                    if (!hasFocus) return@setOnFocusChangeListener
                    if (lastFocusMs + 500L < System.currentTimeMillis()) {
                        MainActivity.centerView(view)
                    }
                }

                homePreviewHiddenNextFocus.setOnFocusChangeListener { _, hasFocus ->
                    if (!hasFocus) return@setOnFocusChangeListener
                    moveSlider(1)
                    startAutoSlide()
                    homePreviewInfoBtt.requestFocus()
                }

                homePreviewHiddenPrevFocus.setOnFocusChangeListener { _, hasFocus ->
                    if (!hasFocus) return@setOnFocusChangeListener
                    if (previewViewpager.currentItem <= 0) {
                        //Focus the Home item as the default focus will be the header item
                        (activity as? MainActivity)?.binding?.navRailView?.findViewById<NavigationBarItemView>(
                            R.id.navigation_home
                        )?.requestFocus()
                    } else {
                        previewViewpager.setCurrentItem(previewViewpager.currentItem - 1, true)
                        binding.homePreviewInfoBtt.requestFocus()
                        //binding.homePreviewPlayBtt.requestFocus()
                    }
                }
            }

            (binding as? FragmentHomeHeadBinding)?.apply {
                homeSearch.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                    override fun onQueryTextSubmit(query: String): Boolean {
                        viewModel.queryTextSubmit(query)
                        return true
                    }

                    override fun onQueryTextChange(newText: String): Boolean {
                        viewModel.queryTextChange(newText)
                        return true
                    }
                })
            }
        }

        /**
         * Renders one already-merged snapshot from HomeViewModel: live cricket when
         * present, otherwise the plugin preview. This holder only binds views and
         * preserves the current page across in-place upgrades of the same list.
         */
        private fun showSlider(state: HomePreviewUiState) {
            if (state.items.isNotEmpty() &&
                sliderScrollState != ViewPager2.SCROLL_STATE_IDLE
            ) {
                // Pager is mid-swipe/settle: applying now could freeze a half card.
                pendingSliderState = state
                return
            }
            val resetToFirst = showingLivePreview != state.isLive
            showingLivePreview = state.isLive
            // The slider space is permanent: the phone 500dp frame and the TV 400dp
            // card stay visible in every state — loading, empty or showing items —
            // so the rows below never jump when the slider loads, fails or is empty.
            // Only the contents change. The search/profile row inside the frame
            // already carries the status-bar margin, and the alternate profile row
            // below the frame is redundant while the frame exists.
            homeNonePadding.apply {
                val params = layoutParams
                params.height = 0
                layoutParams = params
            }
            if (binding is FragmentHomeHeadBinding) {
                previewViewpagerText.isVisible = true
            }
            alternativeAccountPadding?.isVisible = false
            (binding as? FragmentHomeHeadTvBinding)?.apply {
                homePreviewInfoBtt.isVisible = true
            }

            when {
                state.items.isNotEmpty() -> {
                    homePreviewShimmer?.stopShimmer()
                    homePreviewShimmer?.isGone = true
                    val items = state.items
                    val previousPosition =
                        previewAdapter.realPosition(previewViewpager.currentItem)
                    previewAdapter.submitList(items)
                    previewTitleBlock?.isVisible = true
                    // Warm every card's artwork now so the first swipe to each
                    // page (and auto-slide) does not wait on its decode.
                    previewAdapter.preloadArt(previewViewpager.context)
                    previewAdapter.hasMoreItems = state.hasMore
                    /*if (!.setItems(
                            preview.value.second,
                            preview.value.first
                        )
                    ) {
                        // this might seam weird and useless, however this prevents a very weird andrid bug were the viewpager is not rendered properly
                        // I have no idea why that happens, but this is my ducktape solution
                        previewViewpager.setCurrentItem(0, false)
                        previewViewpager.beginFakeDrag()
                        previewViewpager.fakeDragBy(1f)
                        previewViewpager.endFakeDrag()
                        previewCallback.onPageSelected(0)
                        //previewHeader.isVisible = true
                    }*/

                    previewViewpager.isVisible = true
                    previewViewpagerText.isVisible = true
                    previewTitleHolder?.isVisible = true
                    alternativeAccountPadding?.isVisible = false
                    (binding as? FragmentHomeHeadTvBinding)?.apply {
                        homePreviewInfoBtt.isVisible = true
                    }
                    // Explicitly bind the current item to ensure instant loading
                    if (items.isNotEmpty()) {
                        val currentPos = if (resetToFirst) {
                            0
                        } else {
                            previousPosition.coerceIn(0, items.lastIndex)
                        }
                        val target = previewAdapter.centeredPosition(currentPos)
                        // Only teleport when the visible card actually changes. Jumping
                        // to the re-centered virtual index on every state emission
                        // (image upgrades, live items arriving) snaps the pager back
                        // while the user is swiping, which reads as a frozen slider.
                        // Exception: the very first load leaves currentItem at virtual
                        // 0, where swiping backwards (right swipe) has nowhere to go
                        // and never wraps to the last card. Re-center whenever the
                        // pager is anywhere near a virtual edge, not just on a
                        // card change.
                        val itemCount = previewAdapter.itemCount
                        val nearVirtualEdge = itemCount > 0 &&
                            (previewViewpager.currentItem < itemCount / 4 ||
                                previewViewpager.currentItem > itemCount * 3 / 4)
                        if ((nearVirtualEdge ||
                                previewAdapter.realPosition(previewViewpager.currentItem) != currentPos) &&
                            previewViewpager.currentItem != target
                        ) {
                            previewViewpager.setCurrentItem(target, false)
                        }
                        onSelect(items[currentPos], currentPos)
                    }
                }

                state.isLoading -> {
                    previewTitleBlock?.isGone = true
                    previewViewpager.isGone = true
                    // Phone: home_preview_viewpager_text is the outer 500dp frame and
                    // stays visible around the shimmer. TV: it is the text overlay
                    // inside the always-visible 400dp card, so only that hides.
                    if (binding is FragmentHomeHeadTvBinding) {
                        previewViewpagerText.isGone = true
                        binding.homePreviewInfoBtt.setOnClickListener(null)
                    }
                    previewTitleHolder?.isGone = true
                    homePreviewShimmer?.isVisible = true
                    homePreviewShimmer?.startShimmer()
                }

                else -> {
                    // No items (yet): keep the blank slider space reserved instead of
                    // collapsing it and shifting every row below it up.
                    homePreviewShimmer?.stopShimmer()
                    homePreviewShimmer?.isGone = true
                    previewAdapter.submitList(listOf())
                    previewTitleBlock?.isGone = true
                    previewViewpager.setCurrentItem(0, false)
                    previewViewpager.isVisible = false
                    if (binding is FragmentHomeHeadTvBinding) {
                        previewViewpagerText.isGone = true
                        binding.homePreviewInfoBtt.setOnClickListener(null)
                    }
                    previewTitleHolder?.isGone = true
                    (binding as? FragmentHomeHeadTvBinding)?.apply {
                        homePreviewInfoBtt.isVisible = true
                    }
                }
            }
        }

        private fun updateCricketLive(matches: List<SearchResponse>) {
            val show = matches.isNotEmpty()
            cricketHolder.isVisible = show
            cricketAdapter.submitList(matches)

            // The row keeps today's scheduled events; only matches streaming right
            // now enter the slider, which HomeViewModel merges via previewUiState.

            val cricketTitle =
                (binding as? FragmentHomeHeadBinding)?.homeCricketParentItemTitle
                    ?: (binding as? FragmentHomeHeadTvBinding)?.homeCricketParentItemTitle
            cricketTitle?.setOnClickListener {
                if (matches.isEmpty()) return@setOnClickListener
                viewModel.popup(
                    HomeViewModel.ExpandableHomepageList(
                        HomePageList(
                            cricketTitle.text.toString(),
                            matches,
                            true
                        ), 1, false
                    )
                )
            }

            if (isLayout(TV or EMULATOR)) {
                // Keep d-pad navigation in visual order on TV: watch -> cricket -> home rows.
                resumeRecyclerView.nextFocusDownId = if (show) {
                    R.id.home_cricket_child_recyclerview
                } else {
                    R.id.home_child_recyclerview
                }
            }
        }

        private fun updateResume(resumeWatching: List<SearchResponse>) {
            resumeHolder.isVisible = resumeWatching.isNotEmpty()
            resumeAdapter.submitList(resumeWatching)

            if (
                binding is FragmentHomeHeadBinding ||
                binding is FragmentHomeHeadTvBinding &&
                isLayout(EMULATOR)
            ) {
                val title = (binding as? FragmentHomeHeadBinding)?.homeWatchParentItemTitle
                    ?: (binding as? FragmentHomeHeadTvBinding)?.homeWatchParentItemTitle

                title?.setOnClickListener {
                    viewModel.popup(
                        HomeViewModel.ExpandableHomepageList(
                            HomePageList(
                                title.text.toString(),
                                resumeWatching,
                                false
                            ), 1, false
                        ),
                        deleteCallback = {
                            viewModel.deleteResumeWatching()
                        }
                    )
                }
            }
        }

        fun onViewAttachedToWindow() {
            // Insets never dispatch down to the search row (the Home fragment
            // consumes them at its root), so read the status-bar inset directly
            // from the attached window and pull the row below it.
            topPadding?.let { searchRow ->
                fun applyTopMargin() {
                    val top = (SEARCH_ROW_TOP_MARGIN_DP *
                        searchRow.resources.displayMetrics.density).toInt()
                    (searchRow.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                        params.topMargin =
                            (searchRowInitialTopMargin ?: params.topMargin) + top
                        searchRow.layoutParams = params
                    }
                }
                applyTopMargin()
                searchRow.post { applyTopMargin() }
            }
            // The scroll state may be stale (DRAGGING/SETTLING) if this holder was
            // detached mid-swipe: callbacks were unregistered then, so no IDLE ever
            // arrived. Resetting here keeps showSlider from deferring forever after
            // the header scrolls off-screen and back.
            sliderScrollState = ViewPager2.SCROLL_STATE_IDLE
            pendingSliderState = null
            previewViewpager.registerOnPageChangeCallback(previewCallback)
            previewViewpager.registerOnPageChangeCallback(sliderScrollCallback)
            startAutoSlide()

            previewViewpager.apply {
                observe(viewModel.previewUiState) {
                    showSlider(it)
                }
                /*if (binding is FragmentHomeHeadTvBinding) {
                    observe(viewModel.apiName) { name ->
                        binding.homePreviewChangeApi.text = name
                        binding.homePreviewReloadProvider.isGone = (name == noneApi.name)
                    }
                }*/
                observe(viewModel.resumeWatching) {
                    updateResume(it)
                }
                observe(viewModel.cricketLive) {
                    updateCricketLive(it)
                }
            }
        }
    }
}

private enum class ResumeCardOption { Play, MoreInfo, Remove }

/**
 * Options for a single Continue Watching card. Uses a plain list dialog so it
 * stays usable with a D-pad, unlike the touch popup used on phones.
 */
private fun showResumeCardMenu(
    context: Context,
    onSelected: (ResumeCardOption) -> Unit,
) {
    val options = listOf(
        ResumeCardOption.Play to context.getString(R.string.action_open_play),
        ResumeCardOption.MoreInfo to context.getString(R.string.action_open_watching),
        ResumeCardOption.Remove to context.getString(R.string.action_remove_watching),
    )
    AlertDialog.Builder(context)
        .setTitle(R.string.continue_watching)
        .setItems(options.map { it.second }.toTypedArray()) { _, which ->
            onSelected(options[which].first)
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
        .setDefaultFocus()
}
