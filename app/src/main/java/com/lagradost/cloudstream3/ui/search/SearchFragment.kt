package com.lagradost.cloudstream3.ui.search

import android.app.Activity
import android.content.Intent
import android.content.DialogInterface
import android.graphics.Rect
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.core.view.isVisible
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.activityViewModels
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.doOnLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.AllLanguagesName
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKeys
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.databinding.FragmentSearchBinding
import com.lagradost.cloudstream3.databinding.HomeSelectMainpageBinding
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.observe
import com.lagradost.cloudstream3.plugins.NsfwPluginManager
import com.lagradost.cloudstream3.plugins.NsfwPluginStore
import com.lagradost.cloudstream3.plugins.RepositoryManager.getRepositoryAuthorForProvider
import com.lagradost.cloudstream3.plugins.isNsfw
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.BaseAdapter
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.home.HomeCategorySettings
import com.lagradost.cloudstream3.ui.home.HomeChildItemAdapter
import com.lagradost.cloudstream3.ui.home.HomeFragment
import com.lagradost.cloudstream3.ui.home.HomeFragment.Companion.bindChips
import com.lagradost.cloudstream3.ui.home.HomeFragment.Companion.currentSpan
import com.lagradost.cloudstream3.ui.home.HomeFragment.Companion.loadHomepageList
import com.lagradost.cloudstream3.ui.home.HomeFragment.Companion.updateChips
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.home.ParentItemAdapter
import com.lagradost.cloudstream3.ui.result.FOCUS_SELF
import com.lagradost.cloudstream3.ui.result.setLinearListLayout
import com.lagradost.cloudstream3.ui.setRecycledViewPool
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.AppContextUtils.filterSearchResultByFilmQuality
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiProviderLangSettings
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiSettings
import com.lagradost.cloudstream3.utils.AppContextUtils.ownHide
import com.lagradost.cloudstream3.utils.AppContextUtils.ownShow
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.detachBackPressedCallback
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.getSpanCount
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock

class SearchFragment : BaseFragment<FragmentSearchBinding>(
    BaseFragment.BindingCreator.Bind(FragmentSearchBinding::bind)
) {
    companion object {
        fun List<SearchResponse>.filterSearchResponse(): List<SearchResponse> {
            return this.filter { response ->
                if (response is AnimeSearchResponse) {
                    val status = response.dubStatus
                    (status.isNullOrEmpty()) || (status.any {
                        APIRepository.dubStatusActive.contains(it)
                    })
                } else {
                    true
                }
            }
        }

        const val SEARCH_QUERY = "search_query"

        fun newInstance(query: String): Bundle {
            return Bundle().apply {
                if (query.isNotBlank()) putString(SEARCH_QUERY, query)
            }
        }
    }

    private val searchViewModel: SearchViewModel by activityViewModels()
    private var bottomSheetDialog: BottomSheetDialog? = null

    private val speechRecognizerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                val data: Intent? = result.data
                val matches = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                if (!matches.isNullOrEmpty()) {
                    val recognizedText = matches[0]
                    binding?.mainSearch?.setQuery(recognizedText, true)
                }
            }
        }

    override fun pickLayout(): Int? =
        if (isLayout(TV or EMULATOR)) R.layout.fragment_search_tv else R.layout.fragment_search

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View? {
        activity?.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        )
        bottomSheetDialog?.ownShow()
        return super.onCreateView(inflater, container, savedInstanceState)
    }

    override fun onDestroyView() {
        hideKeyboard()
        bottomSheetDialog?.ownHide()
        activity?.detachBackPressedCallback("SearchFragment")
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        searchViewModel.clearSuggestions()
        afterPluginsLoadedEvent += ::reloadRepos
    }

    override fun onStop() {
        super.onStop()
        afterPluginsLoadedEvent -= ::reloadRepos
    }

    var selectedSearchTypes = mutableListOf<TvType>()
    var selectedApis = mutableSetOf<String>()

    private fun isNsfwMode(): Boolean = selectedSearchTypes.contains(TvType.NSFW)

    /** Increased for every NSFW operation so late/stale callbacks are ignored. */
    private var nsfwOperationToken = 0

    /**
     * True while an NSFW mode switch is requested/being applied. Automatic searches are
     * blocked during this time so the old 18+ query can never run as a global search.
     */
    private var nsfwModeChangeInProgress = false
    /** Mode being switched to, so searches typed while enabling NSFW are still allowed. */
    private var nsfwSwitchTargetEnabled = false

    /** Query of the last search that actually ran, so it is never repeated needlessly. */
    private var lastSearchedQuery: String? = null
    /** Tracks the on-screen keyboard so closing it can start the search. */
    private var imeWasVisible = false

    /** Runs the typed query when the input field closes, unless it already ran. */
    private fun searchWhenInputClosed() {
        val query = binding?.mainSearch?.query?.toString()
        if (shouldSearchOnClose(query, lastSearchedQuery)) search(query)
    }

    /**
     * Will filter all providers by preferred media and selectedSearchTypes.
     * If that results in no available providers then only filter
     * providers by preferred media
     **/
    fun search(query: String?) {
        if (query == null) return
        lastSearchedQuery = query
        searchViewModel.clearSuggestions()
        // A new query must not keep showing the previous query's results under the loader.
        (binding?.searchAutofitResults?.adapter as? SearchAdapter)?.submitList(emptyList())
        // don't resume state from prev search
        (binding?.searchMasterRecycler?.adapter as? BaseAdapter<*, *>)?.clearState()
        context?.let { ctx ->
            val default = enumValues<TvType>().sorted().filter { it != TvType.NSFW }
                .map { it.ordinal.toString() }.toSet()
            val preferredTypes = (PreferenceManager.getDefaultSharedPreferences(ctx)
                .getStringSet(this.getString(R.string.prefer_media_type_key), default)
                ?.ifEmpty { default } ?: default)
                .mapNotNull { it.toIntOrNull() ?: return@mapNotNull null }

            val settings = ctx.getApiSettings()

            // NSFW is its own search mode: when the NSFW chip is selected only 18+
            // providers are searched, otherwise 18+ providers are skipped entirely.
            // Manual 18+ marks take priority over the extension's own type list.
            val isNsfwSearch = selectedSearchTypes.contains(TvType.NSFW)
            val nsfwOverrides = NsfwPluginStore.getInstalledOverrides()

            val notFilteredBySelectedTypes = selectedApis.filter { name ->
                settings.contains(name)
            }.mapNotNull { name ->
                getApiFromNameNull(name)?.let { name to it }
            }.map { (name, api) ->
                Triple(name, api, NsfwPluginStore.effectiveTypes(api, nsfwOverrides))
            }.filter { (_, _, types) ->
                if (isNsfwSearch) {
                    types.contains(TvType.NSFW)
                } else {
                    !types.contains(TvType.NSFW) && types.any {
                        preferredTypes.contains(it.ordinal)
                    }
                }
            }.filter { (_, api, _) ->
                // Providers whose categories have all been hidden are not
                // searched anymore.
                !HomeCategorySettings.isProviderFullyHidden(ctx, api)
            }

            val activeProviders = notFilteredBySelectedTypes.filter { (_, _, types) ->
                types.any(selectedSearchTypes::contains)
            }.ifEmpty { notFilteredBySelectedTypes }.map { it.first }.toSet()

            // An empty provider set means "search everything". Never do that in NSFW
            // mode: without installed 18+ extensions there is nothing to search.
            if (isNsfwSearch && activeProviders.isEmpty()) {
                searchViewModel.clearSearch()
                return@let
            }

            searchViewModel.searchAndCancel(
                query = query,
                providersActive = activeProviders,
                isNsfw = isNsfwSearch
            )
        }
    }

    // Null if defined as a variable
    // This needs to be run after view created

    private fun reloadRepos(success: Boolean = false) = main {
        val previousProviderCount = searchViewModel.providerCount
        searchViewModel.reloadRepos()
        // A search can run before plugins have finished loading (cold start, or a Home
        // restored from another device). When the provider list grows, run the typed
        // query again instead of making the user leave and reopen the screen.
        val typedQuery = binding?.mainSearch?.query?.toString().orEmpty()
        if (typedQuery.length > 1 &&
            !nsfwModeChangeInProgress &&
            searchViewModel.providerCount > previousProviderCount
        ) {
            search(typedQuery)
        }
        context?.filterProviderByPreferredMedia()?.let { validAPIs ->
            val nsfwOverrides = NsfwPluginStore.getInstalledOverrides()
            bindChips(
                binding?.tvtypesChipsScroll?.tvtypesChips,
                selectedSearchTypes,
                (validAPIs.flatMap { api -> NsfwPluginStore.effectiveTypes(api, nsfwOverrides) }
                    .distinct() + TvType.NSFW).distinct()
            ) { list ->
                if (selectedSearchTypes.toSet() != list.toSet()) {
                    val nsfwWasEnabled = selectedSearchTypes.contains(TvType.NSFW)
                    if (!nsfwWasEnabled && list.isNotEmpty() && !list.contains(TvType.NSFW)) {
                        DataStoreHelper.searchTypesBeforeNsfw = list
                    }
                    DataStoreHelper.searchPreferenceTags = list
                    selectedSearchTypes.clear()
                    selectedSearchTypes.addAll(list)
                    val nsfwIsEnabled = list.contains(TvType.NSFW)
                    if (nsfwWasEnabled != nsfwIsEnabled) {
                        // The mode switch itself clears the input and runs the follow-up
                        // search once it is applied. Searching here would record the old
                        // 18+ query in global history.
                        handleNsfwModeChanged(nsfwIsEnabled)
                    } else if (!nsfwModeChangeInProgress) {
                        search(binding?.mainSearch?.query?.toString())
                    }
                }
            }
        }
    }

    private fun nsfwProviderNames(): List<String> {
        val nsfwOverrides = NsfwPluginStore.getInstalledOverrides()
        return apis.filter { it.isNsfw(nsfwOverrides) }.map { it.name }
    }

    /**
     * Ticks (enabled) or unticks (disabled) every 18+ provider in the search filter.
     */
    private fun syncNsfwProvidersSelection(enabled: Boolean, knownNsfwNames: List<String>) {
        val names = if (enabled) nsfwProviderNames() else knownNsfwNames
        if (names.isEmpty()) return

        val updated = selectedApis.toMutableSet()
        if (enabled) {
            updated.addAll(names)
        } else {
            updated.removeAll(names.toSet())
        }

        if (updated != selectedApis) {
            selectedApis = updated
            // Keep the "all providers" default untouched. Global search now excludes
            // 18+ providers entirely, so the default only ever contains normal
            // providers and persists to newly installed non-18+ extensions.
            if (!DataStoreHelper.searchPreferenceProvidersIsDefault) {
                DataStoreHelper.searchPreferenceProviders = updated.toList()
            }
        }
    }

    /**
     * The search NSFW chip mirrors the shared Settings switch. It updates the same preference and
     * goes through [NsfwPluginManager.setNsfwMode], so installing/removing 18+ extensions always
     * happens in one place no matter which control the user tapped.
     */
    private fun handleNsfwModeChanged(enabled: Boolean, onDone: (() -> Unit)? = null) {
        val activity = activity ?: return
        nsfwModeChangeInProgress = true
        nsfwSwitchTargetEnabled = enabled

        // Drop the 18+ query immediately so it can never become a global search.
        binding?.mainSearch?.setQuery("", false)
        searchViewModel.clearSuggestions()
        searchViewModel.clearSearch()
        searchViewModel.updateHistory(enabled)

        applyNsfwModeChange(enabled, onDone = onDone)
    }

    private fun applyNsfwModeChange(
        enabled: Boolean,
        onDone: (() -> Unit)? = null,
    ) {
        val activity = activity ?: run {
            nsfwModeChangeInProgress = false
            return
        }
        val token = ++nsfwOperationToken
        nsfwModeChangeInProgress = true
        val nsfwNames = nsfwProviderNames()

        if (enabled) {
            // Remember the normal filter before the NSFW chip replaces it.
            val normalTypes = selectedSearchTypes.filter { it != TvType.NSFW }
            if (normalTypes.isNotEmpty()) DataStoreHelper.searchTypesBeforeNsfw = normalTypes
        } else {
            // Leaving NSFW: restore the normal media chips and never carry the 18+
            // query over into global search.
            val normalTypes = selectedSearchTypes.filter { it != TvType.NSFW }
                .ifEmpty { DataStoreHelper.searchTypesBeforeNsfw }
            DataStoreHelper.searchTypesBeforeNsfw = normalTypes
            selectedSearchTypes.clear()
            selectedSearchTypes.addAll(normalTypes)
            DataStoreHelper.searchPreferenceTags = normalTypes
        }

        // Either direction starts with an empty input and a fresh result screen.
        // onQueryTextChange also swaps the visible history to the new mode.
        binding?.mainSearch?.setQuery("", false)
        searchViewModel.clearSuggestions()
        searchViewModel.clearSearch()
        // Show the history belonging to the new mode (normal or 18+).
        searchViewModel.updateHistory(enabled)

        val finished: (Int) -> Unit = finished@{ _ ->
            // Ignore a result that belongs to an older enable/disable operation.
            if (token != nsfwOperationToken) return@finished

            // Wait until the freshly installed 18+ providers are registered, then
            // run the search. Otherwise the search would start with no providers
            // and could get stuck on an empty result screen.
            ioSafe {
                if (enabled && nsfwProviderNames().isEmpty()) {
                    withTimeoutOrNull(8000) {
                        while (nsfwProviderNames().isEmpty()) {
                            delay(200)
                        }
                    }
                }

                main {
                    if (token == nsfwOperationToken) {
                        // Pick up the newly installed/removed providers before searching.
                        searchViewModel.reloadRepos()
                        syncNsfwProvidersSelection(enabled, nsfwNames)
                        onDone?.invoke()
                        reloadRepos()
                        // The old query was cleared when the switch was requested. Only
                        // search if the user typed something new in the meantime.
                        binding?.mainSearch?.query?.toString()?.let { query ->
                            if (query.length > 1) search(query)
                        }

                        nsfwModeChangeInProgress = false
                    }
                }
            }
        }

        NsfwPluginManager.setNsfwMode(activity, enabled, finished)
    }

    override fun fixLayout(view: View) {
        fixSystemBarsPadding(
            view,
            padBottom = isLandscape(),
            padLeft = isLayout(TV or EMULATOR)
        )

        // Fix grid
        currentSpan = view.context.getSpanCount()
        binding?.searchAutofitResults?.spanCount = currentSpan
        HomeFragment.configEvent.invoke()
    }

    override fun onBindingCreated(
        binding: FragmentSearchBinding,
        savedInstanceState: Bundle?
    ) {
        context?.let { HomeChildItemAdapter.updatePosterSize(it) }
        reloadRepos()
        binding.apply {
            val adapter =
                SearchAdapter(
                    searchAutofitResults,
                ) { callback ->
                    SearchHelper.handleSearchClickCallback(callback)
                }

            searchRoot.findViewById<TextView>(androidx.appcompat.R.id.search_src_text)?.tag =
                "tv_no_focus_tag"
            searchAutofitResults.setRecycledViewPool(SearchAdapter.sharedPool)
            searchAutofitResults.adapter = adapter
            searchLoadingBar.alpha = 0f
        }

        binding.voiceSearch.setOnClickListener { searchView ->
            searchView?.context?.let { ctx ->
                try {
                    if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                        showToast(R.string.speech_recognition_unavailable)
                    } else {
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(
                                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                            )
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                            putExtra(
                                RecognizerIntent.EXTRA_PROMPT,
                                ctx.getString(R.string.begin_speaking)
                            )
                        }
                        speechRecognizerLauncher.launch(intent)
                    }
                } catch (_: Throwable) {
                    // launch may throw
                    showToast(R.string.speech_recognition_unavailable)
                }
            }
        }

        val searchExitIcon =
            binding.mainSearch.findViewById<ImageView>(androidx.appcompat.R.id.search_close_btn)

        selectedApis = DataStoreHelper.searchPreferenceProviders.toMutableSet()

        binding.searchFilter.setOnClickListener { searchView ->
            searchView?.context?.let { ctx ->
                var validAPIs = ctx.filterProviderByPreferredMedia(hasHomePageIsRequired = false)
                    // Plugins whose categories have all been hidden are unchecked
                    // and removed from the global search provider filter.
                    .filterNot { api -> HomeCategorySettings.isProviderFullyHidden(ctx, api) }
                var currentValidApis = listOf<MainAPI>()
                val currentSelectedApis = if (selectedApis.isEmpty()) {
                    validAPIs.map { it.name }.toMutableSet()
                } else {
                    selectedApis.filter { name ->
                        validAPIs.any { api -> api.name == name }
                    }.toMutableSet()
                }

                val builder =
                    BottomSheetDialog(ctx)

                builder.behavior.state = BottomSheetBehavior.STATE_EXPANDED

                val selectMainpageBinding: HomeSelectMainpageBinding =
                    HomeSelectMainpageBinding.inflate(
                        builder.layoutInflater,
                        null,
                        false
                    )
                builder.setContentView(selectMainpageBinding.root)
                builder.show()
                builder.let { dialog ->
                    val previousSelectedApis = selectedApis.toSet()
                    val previousSelectedSearchTypes = selectedSearchTypes.toSet()

                    val isMultiLang = ctx.getApiProviderLangSettings().let { set ->
                        set.size > 1 || set.contains(AllLanguagesName)
                    }

                    val cancelBtt = dialog.findViewById<MaterialButton>(R.id.cancel_btt)
                    val applyBtt = dialog.findViewById<MaterialButton>(R.id.apply_btt)

                    val listView = dialog.findViewById<ListView>(R.id.listview1)
                    val arrayAdapter = ArrayAdapter<String>(ctx, R.layout.sort_bottom_single_choice)
                    listView?.adapter = arrayAdapter
                    listView?.choiceMode = AbsListView.CHOICE_MODE_MULTIPLE

                    // Current provider search query, empty shows everything
                    var providerQuery = ""

                    // On TV, focus starts on the list; the search field is focused by
                    // navigating up from the list so the keyboard doesn't pop immediately.
                    listView?.post {
                        listView?.requestFocus()
                    }

                    listView?.setOnItemClickListener { _, _, i, _ ->
                        if (currentValidApis.isNotEmpty()) {
                            val api = currentValidApis[i].name
                            if (currentSelectedApis.contains(api)) {
                                listView.setItemChecked(i, false)
                                currentSelectedApis -= api
                            } else {
                                listView.setItemChecked(i, true)
                                currentSelectedApis += api
                            }
                        }
                    }

                    fun updateList(types: List<TvType>) {
                        DataStoreHelper.searchPreferenceTags = types
                        if (types.isNotEmpty() && !types.contains(TvType.NSFW)) {
                            DataStoreHelper.searchTypesBeforeNsfw = types
                        }

                        // NSFW is searched separately: only 18+ providers when the
                        // NSFW chip is selected, and no 18+ providers otherwise.
                        // Manual 18+ marks win over the plugin's declared types.
                        val nsfwMode = types.contains(TvType.NSFW)
                        val nsfwOverrides = NsfwPluginStore.getInstalledOverrides()
                        arrayAdapter.clear()
                        currentValidApis = validAPIs.filter { api ->
                            val effectiveTypes =
                                NsfwPluginStore.effectiveTypes(api, nsfwOverrides)
                            val supportsNsfw = effectiveTypes.contains(TvType.NSFW)
                            if (nsfwMode) {
                                supportsNsfw
                            } else {
                                !supportsNsfw && effectiveTypes.any(types::contains)
                            }
                        }.sortedBy { it.name.lowercase() }

                        // Filter by the search query when set, matching both plugin
                        // name and repository author.
                        val query = providerQuery.trim()
                        if (query.isNotEmpty()) {
                            currentValidApis = currentValidApis.filter { api ->
                                api.name.contains(query, ignoreCase = true) ||
                                        api.getRepositoryAuthorForProvider()
                                            ?.contains(query, ignoreCase = true) == true
                            }
                        }

                        // Include the repository author so plugins with the same
                        // name can be told apart, e.g. "MovieBox - CNC".
                        val names = currentValidApis.map {
                            val prefix = if (isMultiLang) {
                                SubtitleHelper.getFlagFromIso(it.lang)?.plus(" ") ?: ""
                            } else ""
                            val author = it.getRepositoryAuthorForProvider()
                            if (author == null) "$prefix${it.name}"
                            else "$prefix${it.name} - $author"
                        }
                        for ((index, api) in currentValidApis.map { it.name }.withIndex()) {
                            listView?.setItemChecked(index, currentSelectedApis.contains(api))
                        }

                        //arrayAdapter.notifyDataSetChanged()
                        arrayAdapter.addAll(names)
                        arrayAdapter.notifyDataSetChanged()
                    }

                    bindChips(
                        selectMainpageBinding.tvtypesChipsScroll.tvtypesChips,
                        selectedSearchTypes,
                        (validAPIs.flatMap { api ->
                            NsfwPluginStore.effectiveTypes(api)
                        }.distinct() + TvType.NSFW).distinct()
                    ) { list ->
                        val nsfwWasEnabled = selectedSearchTypes.contains(TvType.NSFW)
                        updateList(list)

                        // refresh selected chips in main chips
                        if (selectedSearchTypes.toSet() != list.toSet()) {
                            selectedSearchTypes.clear()
                            selectedSearchTypes.addAll(list)
                            updateChips(
                                binding.tvtypesChipsScroll.tvtypesChips,
                                selectedSearchTypes
                            )

                            // Auto-tick all plugins that belong to the selected categories.
                            currentSelectedApis.clear()
                            currentSelectedApis.addAll(currentValidApis.map { it.name })
                            for ((index, api) in currentValidApis.map { it.name }.withIndex()) {
                                listView?.setItemChecked(index, true)
                            }

                            val nsfwIsEnabled = list.contains(TvType.NSFW)
                            if (nsfwWasEnabled != nsfwIsEnabled) {
                                handleNsfwModeChanged(nsfwIsEnabled) {
                                    if (dialog.isShowing) {
                                        validAPIs = ctx.filterProviderByPreferredMedia(
                                            hasHomePageIsRequired = false
                                        ).filterNot { api ->
                                            HomeCategorySettings.isProviderFullyHidden(ctx, api)
                                        }
                                        updateList(selectedSearchTypes.toList())
                                        // Keep all visible plugins selected after NSFW mode switch.
                                        currentSelectedApis.clear()
                                        currentSelectedApis.addAll(currentValidApis.map { it.name })
                                        for ((index, api) in currentValidApis.map { it.name }.withIndex()) {
                                            listView?.setItemChecked(index, true)
                                        }
                                    }
                                }
                            }
                        }
                    }


                    cancelBtt?.setOnClickListener {
                        dialog.dismissSafe()
                    }

                    cancelBtt?.setOnClickListener {
                        dialog.dismissSafe()
                    }

                    applyBtt?.setOnClickListener {
                        //if (currentApiName != selectedApiName) {
                        //    currentApiName?.let(callback)
                        //}
                        dialog.dismissSafe()
                    }

                    dialog.setOnDismissListener {
                        DataStoreHelper.searchPreferenceProviders = currentSelectedApis.toList()
                        selectedApis = currentSelectedApis

                        // run search when dialog is close
                        if (!nsfwModeChangeInProgress &&
                            (previousSelectedApis != selectedApis.toSet() ||
                                    previousSelectedSearchTypes != selectedSearchTypes.toSet())
                        ) {
                            val query = binding.mainSearch.query?.toString().orEmpty()
                            if (query.length > 1) search(query)
                        }
                    }
                    // Live provider search
                    selectMainpageBinding.providerSearchInput.addTextChangedListener(
                        object : TextWatcher {
                            override fun afterTextChanged(s: Editable?) {
                                providerQuery = s?.toString() ?: ""
                                updateList(selectedSearchTypes.toList())
                            }

                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        })

                    // TV: losing focus (e.g. pressing back out of the IME) hides the
                    // keyboard and returns D-pad focus to the list.
                    selectMainpageBinding.providerSearchInput.setOnFocusChangeListener { v, hasFocus ->
                        if (!hasFocus) {
                            hideKeyboard(v)
                        }
                    }

                    updateList(selectedSearchTypes.toList())
                }
            }
        }

        val settingsManager = context?.let { PreferenceManager.getDefaultSharedPreferences(it) }
        val isAdvancedSearch = settingsManager?.getBoolean("advanced_search", true) ?: true
        val isSearchSuggestionsEnabled = settingsManager?.getBoolean("search_suggestions_enabled", true) ?: true

        selectedSearchTypes = DataStoreHelper.searchPreferenceTags.toMutableList()
        // The global NSFW chip is only a view of the one shared switch. Keep it in sync with
        // Settings/Setup so the same preference drives install/uninstall everywhere.
        context?.let { ctx ->
            if (NsfwPluginManager.isNsfwModeEnabled(ctx)) {
                if (TvType.NSFW !in selectedSearchTypes) selectedSearchTypes.add(TvType.NSFW)
            } else {
                selectedSearchTypes.remove(TvType.NSFW)
            }
        }

        if (!isLayout(PHONE)) {
            binding.searchFilter.isFocusable = true
            binding.searchFilter.isFocusableInTouchMode = true
        }

        // Hide suggestions when search view loses focus (phone only)
        if (isLayout(PHONE)) {
            binding.mainSearch.setOnQueryTextFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    searchViewModel.clearSuggestions()
                    // Leaving the input field searches whatever was typed.
                    searchWhenInputClosed()
                }
            }
        }

        // Dismissing the keyboard usually keeps focus in the input, so focus loss alone
        // cannot catch "closed the input field". Search as soon as the keyboard goes away.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            // This listener replaces the one fixLayout() installed via
            // fixSystemBarsPadding(), so apply the same bar padding here —
            // otherwise the search field touches the top edge of the screen.
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                if (isLayout(TV or EMULATOR)) bars.left else view.paddingLeft,
                bars.top,
                bars.right,
                if (isLandscape()) bars.bottom else view.paddingBottom,
            )
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (imeWasVisible && !imeVisible) searchWhenInputClosed()
            imeWasVisible = imeVisible
            ViewCompat.onApplyWindowInsets(view, insets)
        }

        // Android 5/5.1 do not dispatch IME insets; detect the keyboard through the
        // reduced visible window height there. Harmless on newer versions, where the
        // visible frame does not change with edge-to-edge windows.
        binding.root.viewTreeObserver.addOnGlobalLayoutListener(
            object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    val frame = Rect()
                    binding.root.getWindowVisibleDisplayFrame(frame)
                    val height = binding.root.rootView.height
                    if (height <= 0) return
                    val keyboardVisible = height - frame.bottom > height / 5
                    if (imeWasVisible && !keyboardVisible) searchWhenInputClosed()
                    imeWasVisible = keyboardVisible
                }
            }
        )


        binding.mainSearch.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String): Boolean {
                // While leaving NSFW the old query must never become a global search.
                if (nsfwModeChangeInProgress && !nsfwSwitchTargetEnabled) return true
                search(query)
                searchViewModel.clearSuggestions()

                binding.mainSearch.let {
                    hideKeyboard(it)
                }

                return true
            }

            override fun onQueryTextChange(newText: String): Boolean {
                //searchViewModel.quickSearch(newText)
                val showHistory = newText.isBlank()
                if (showHistory) {
                    searchViewModel.clearSearch()
                    searchViewModel.updateHistory(isNsfwMode())
                    searchViewModel.clearSuggestions()
                } else {
                    // Fetch suggestions when user is typing (if enabled)
                    if (isSearchSuggestionsEnabled) {
                        searchViewModel.fetchSuggestions(newText)
                    }
                }
                binding.apply {
                    searchHistoryRecycler.isVisible = showHistory
                    searchMasterRecycler.isVisible = !showHistory && isAdvancedSearch
                    searchAutofitResults.isVisible = !showHistory && !isAdvancedSearch
                    // Hide suggestions when showing history or showing search results
                    searchSuggestionsRecycler.isVisible = !showHistory && isSearchSuggestionsEnabled
                }

                return true
            }
        })

        observe(searchViewModel.searchResponse) {
            when (it) {
                is Resource.Success -> {
                    it.value.let { data ->
                        val list = data.list
                        if (list.isNotEmpty()) {
                            (binding.searchAutofitResults.adapter as? SearchAdapter)?.submitList(
                                list
                            )
                        }
                    }
                    searchExitIcon?.alpha = 1f
                    binding.searchLoadingBar.alpha = 0f
                }

                is Resource.Failure -> {
                    // Toast.makeText(activity, "Server error", Toast.LENGTH_LONG).show()
                    searchExitIcon?.alpha = 1f
                    binding.searchLoadingBar.alpha = 0f
                }

                is Resource.Loading -> {
                    searchExitIcon?.alpha = 0f
                    binding.searchLoadingBar.alpha = 1f
                }
            }
        }

        val listLock = ReentrantLock()
        observe(searchViewModel.currentSearch) { list ->
            try {
                // https://stackoverflow.com/questions/6866238/concurrent-modification-exception-adding-to-an-arraylist
                listLock.lock()

                val pinnedOrder = DataStoreHelper.pinnedProviders.reversedArray()

                // Pin entries are provider names (legacy) or "name\u0000sourcePlugin" keys,
                // while search sections are keyed by labels like "Name - author".
                // Compare on the base name so same-named providers are ordered by their pin.
                val sortedList = list.toList().sortedWith(compareBy { (providerName, _) ->
                    val index = pinnedOrder.indexOfFirst { pin ->
                        val pinName = pin.substringBefore('\u0000')
                        providerName == pinName || providerName.startsWith("$pinName - ")
                    }
                    if (index == -1) Int.MAX_VALUE else index
                })

                (binding.searchMasterRecycler.adapter as? ParentItemAdapter)?.apply {
                    val newItems = sortedList.map { (providerName, providerData) ->
                        val dataList = providerData.list
                        val dataListFiltered =
                            context?.filterSearchResultByFilmQuality(dataList) ?: dataList

                        val homePageList = HomePageList(
                            providerName,
                            dataListFiltered
                        )

                        HomeViewModel.ExpandableHomepageList(
                            homePageList,
                            providerData.currentPage,
                            providerData.hasNext
                        )
                    }

                    submitList(newItems)
                    //notifyDataSetChanged()
                }
            } catch (e: Exception) {
                logError(e)
            } finally {
                listLock.unlock()
            }
        }


        /*main_search.setOnQueryTextFocusChangeListener { _, b ->
            if (b) {
                // https://stackoverflow.com/questions/12022715/unable-to-show-keyboard-automatically-in-the-searchview
                showInputMethod(view.findFocus())
            }
        }*/
        //main_search.onActionViewExpanded()*/

        val masterAdapter =
            ParentItemAdapter(id = "masterAdapter".hashCode(), { callback ->
                SearchHelper.handleSearchClickCallback(callback)
            }, { item ->
                bottomSheetDialog = activity?.loadHomepageList(item, dismissCallback = {
                    bottomSheetDialog = null
                }, expandCallback = { name -> searchViewModel.expandAndReturn(name) })
            }, expandCallback = { name ->
                ioSafe {
                    searchViewModel.expandAndReturn(name)
                }
            })

        val historyAdapter = SearchHistoryAdaptor { click ->
            val searchItem = click.item
            when (click.clickAction) {
                SEARCH_HISTORY_OPEN -> {
                    if (searchItem == null) return@SearchHistoryAdaptor
                    searchViewModel.clearSearch()
                    if (searchItem.type.isNotEmpty())
                        updateChips(
                            binding.tvtypesChipsScroll.tvtypesChips,
                            searchItem.type.toMutableList()
                        )
                    binding.mainSearch.setQuery(searchItem.searchText, true)
                }

                SEARCH_HISTORY_REMOVE -> {
                    if (searchItem == null) return@SearchHistoryAdaptor
                    removeKey(
                        searchViewModel.getSearchHistoryKey(isNsfwMode()),
                        searchItem.key
                    )
                    searchViewModel.updateHistory(isNsfwMode())
                }

                SEARCH_HISTORY_CLEAR -> {
                    // Show confirmation dialog (from footer button)
                    activity?.let { ctx ->
                        val builder: AlertDialog.Builder = AlertDialog.Builder(ctx)
                        val dialogClickListener =
                            DialogInterface.OnClickListener { _, which ->
                                when (which) {
                                    DialogInterface.BUTTON_POSITIVE -> {
                                        removeKeys(
                                            searchViewModel.getSearchHistoryKey(isNsfwMode())
                                        )
                                        searchViewModel.updateHistory(isNsfwMode())
                                    }

                                    DialogInterface.BUTTON_NEGATIVE -> {
                                    }
                                }
                            }

                        try {
                            builder.setTitle(R.string.clear_history).setMessage(
                                ctx.getString(R.string.delete_message).format(
                                    ctx.getString(R.string.history)
                                )
                            )
                                .setPositiveButton(R.string.sort_clear, dialogClickListener)
                                .setNegativeButton(R.string.cancel, dialogClickListener)
                                .show().setDefaultFocus()
                        } catch (e: Exception) {
                            logError(e)
                        }
                    }
                }

                else -> {
                    // wth are you doing???
                }
            }
        }

        val suggestionAdapter = SearchSuggestionAdapter { callback ->
            when (callback.clickAction) {
                SEARCH_SUGGESTION_CLICK -> {
                    // Search directly
                    binding.mainSearch.setQuery(callback.suggestion, true)
                    searchViewModel.clearSuggestions()
                }
                SEARCH_SUGGESTION_FILL -> {
                    // Fill the search box without searching
                    binding.mainSearch.setQuery(callback.suggestion, false)
                }
                SEARCH_SUGGESTION_CLEAR -> {
                    // Clear suggestions (from footer button)
                    searchViewModel.clearSuggestions()
                }
            }
        }

        binding.apply {
            searchHistoryRecycler.adapter = historyAdapter
            searchHistoryRecycler.setLinearListLayout(isHorizontal = false, nextRight = FOCUS_SELF)
            //searchHistoryRecycler.layoutManager = GridLayoutManager(context, 1)

            // Setup suggestions RecyclerView
            searchSuggestionsRecycler.adapter = suggestionAdapter
            searchSuggestionsRecycler.layoutManager = LinearLayoutManager(context)

            searchMasterRecycler.setRecycledViewPool(ParentItemAdapter.sharedPool)
            searchMasterRecycler.adapter = masterAdapter
            //searchMasterRecycler.setLinearListLayout(isHorizontal = false, nextRight = FOCUS_SELF)

            searchMasterRecycler.layoutManager = GridLayoutManager(context, 1)

            // Automatically search the specified query, this allows the app search to launch from intent
            var sq =
                arguments?.getString(SEARCH_QUERY) ?: savedInstanceState?.getString(SEARCH_QUERY)
            if (sq.isNullOrBlank()) {
                sq = MainActivity.nextSearchQuery
            }

            sq?.let { query ->
                if (query.isBlank()) return@let

                // Queries are dropped if you are submitted before layout finishes
                mainSearch.doOnLayout {
                    mainSearch.setQuery(query, true)
                }
                // Clear the query as to not make it request the same query every time the page is opened
                arguments?.remove(SEARCH_QUERY)
                savedInstanceState?.remove(SEARCH_QUERY)
                MainActivity.nextSearchQuery = null
            }
        }

        observe(searchViewModel.currentHistory) { list ->
            (binding.searchHistoryRecycler.adapter as? SearchHistoryAdaptor?)?.submitList(list)
             // Scroll to top to show newest items (list is sorted by newest first)
            if (list.isNotEmpty()) {
                binding.searchHistoryRecycler.scrollToPosition(0)
            }
        }

        // Observe search suggestions
        observe(searchViewModel.searchSuggestions) { suggestions ->
            val hasSuggestions = suggestions.isNotEmpty()
            binding.searchSuggestionsRecycler.isVisible = hasSuggestions
            (binding.searchSuggestionsRecycler.adapter as? SearchSuggestionAdapter?)?.submitList(suggestions)

            // On non-phone layouts, redirect focus and handle back button
            if (!isLayout(PHONE)) {
                if (hasSuggestions) {
                    binding.tvtypesChipsScroll.tvtypesChips.root.nextFocusDownId = R.id.search_suggestions_recycler
                    // Attach back button callback to clear suggestions
                    activity?.attachBackPressedCallback("SearchFragment") {
                        searchViewModel.clearSuggestions()
                    }
                } else {
                    // Reset to default focus target (history)
                    binding.tvtypesChipsScroll.tvtypesChips.root.nextFocusDownId = R.id.search_history_recycler
                    // Detach back button callback when no suggestions
                    activity?.detachBackPressedCallback("SearchFragment")
                }
            }
        }

        searchViewModel.updateHistory(isNsfwMode())
    }
}

/**
 * Whether closing the input field should run a search: a real query (more than one
 * character) that has not already been searched.
 */
internal fun shouldSearchOnClose(query: String?, lastSearched: String?): Boolean =
    query != null && query.length > 1 && query != lastSearched
