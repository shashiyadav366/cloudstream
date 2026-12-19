package com.lagradost.cloudstream3.ui.home

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.RelativeSizeSpan
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.core.view.doOnLayout
import androidx.core.view.isGone
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import com.lagradost.cloudstream3.plugins.NsfwPluginStore
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.settings.extensions.REPOSITORIES_KEY
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.lagradost.api.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.AllLanguagesName
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.databinding.FragmentHomeBinding
import com.lagradost.cloudstream3.databinding.HomeEpisodesExpandedBinding
import com.lagradost.cloudstream3.databinding.HomeSelectMainpageBinding
import com.lagradost.cloudstream3.databinding.TvtypesChipsBinding
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.observe
import com.lagradost.cloudstream3.mvvm.observeNullable
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.ui.APIRepository.Companion.noneApi
import com.lagradost.cloudstream3.ui.APIRepository.Companion.randomApi
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.account.AccountHelper.showAccountSelectLinear
import com.lagradost.cloudstream3.ui.account.AccountViewModel
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_LOAD
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_PLAY_FILE
import com.lagradost.cloudstream3.ui.search.SearchAdapter
import com.lagradost.cloudstream3.ui.search.SearchHelper.handleSearchClickCallback
import com.lagradost.cloudstream3.ui.setRecycledViewPool
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiProviderLangSettings
import com.lagradost.cloudstream3.utils.AppContextUtils.isNetworkAvailable
import com.lagradost.cloudstream3.utils.AppContextUtils.isRecyclerScrollable
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult
import com.lagradost.cloudstream3.utils.AppContextUtils.openBrowser
import com.lagradost.cloudstream3.utils.AppContextUtils.ownHide
import com.lagradost.cloudstream3.utils.AppContextUtils.ownShow
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.detachBackPressedCallback
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.EmptyEvent
import com.lagradost.cloudstream3.utils.SubtitleHelper.getFlagFromIso
import com.lagradost.cloudstream3.utils.TvChannelUtils
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.getSpanCount
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UIHelper.popupMenuNoIconsAndNoStringRes
import com.lagradost.cloudstream3.utils.UIHelper.toPx

private const val TAG = "HomeFragment"

class HomeFragment : BaseFragment<FragmentHomeBinding>(
    BindingCreator.Bind(FragmentHomeBinding::bind)
) {
    companion object {
        private const val ACTION_HIDE_CATEGORY = 0
        private const val ACTION_UNHIDE_CATEGORY = 1
        private const val ACTION_UNHIDE_ALL = 2
        private const val ACTION_MANAGE = 3
        private const val ACTION_ONLY_THIS = 4

        // Used for configuration changed events to fix any popups that are not attached to a fragment
        val configEvent = EmptyEvent()
        var currentSpan = 1

        private val errorProfilePics = listOf(
            R.drawable.monke_benene,
            R.drawable.monke_burrito,
            R.drawable.monke_coco,
            R.drawable.monke_cookie,
            R.drawable.monke_flusdered,
            R.drawable.monke_funny,
            R.drawable.monke_like,
            R.drawable.monke_party,
            R.drawable.monke_sob,
            R.drawable.monke_drink,
        )

        val errorProfilePic = errorProfilePics.random()

        fun Context.getDisplayName(apiName: String?): String? {
            return when (apiName) {
                noneApi.name -> getString(R.string.none)
                randomApi.name -> getString(R.string.home_random)
                else -> apiName
            }
        }

        // Returns the GitHub author name a provider plugin's repository was published
        // under, or null for built-in/non-plugin providers. Falls back to the repo name.
        fun Context.getRepositoryAuthorForProvider(api: MainAPI): String? {
            val source = api.sourcePlugin ?: return null
            val folderName = File(source).parentFile?.name ?: return null
            val repositories = (getKey<Array<RepositoryData>>(REPOSITORIES_KEY)
                ?: emptyArray()) + RepositoryManager.PREBUILT_REPOSITORIES
            val repository = repositories.firstOrNull {
                PluginManager.getPluginSanitizedFileName(it.url) == folderName
            } ?: return null
            return RepositoryManager.getRepositoryAuthor(repository.url) ?: repository.name
        }

        // Builds the provider label "baseName - author" where the author suffix is
        // rendered in a very small font so identical provider names can be told apart.
        fun Context.getProviderSelectorLabel(api: MainAPI, isMultiLang: Boolean): CharSequence {
            val baseName = getDisplayName(api.name) ?: api.name
            val author = getRepositoryAuthorForProvider(api)
            val prefix =
                if (isMultiLang) "${getFlagFromIso(api.lang)?.plus(" ") ?: ""}" else ""
            if (author == null) return SpannableString("$prefix$baseName")
            val full = "$prefix$baseName - $author"
            return SpannableString(full).apply {
                setSpan(
                    RelativeSizeSpan(0.6f),
                    (prefix + baseName + " - ").length,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        //fun Activity.loadHomepageList(
        //    item: HomePageList,
        //    deleteCallback: (() -> Unit)? = null,
        //) {
        //    loadHomepageList(
        //        expand = HomeViewModel.ExpandableHomepageList(item, 1, false),
        //        deleteCallback = deleteCallback,
        //        expandCallback = null
        //    )
        //}

        // returns a BottomSheetDialog that will be hidden with OwnHidden upon hide, and must be saved to be able call ownShow in onCreateView

        fun Activity.loadHomepageList(
            expand: HomeViewModel.ExpandableHomepageList,
            deleteCallback: (() -> Unit)? = null,
            expandCallback: (suspend (String) -> HomeViewModel.ExpandableHomepageList?)? = null,
            dismissCallback: (() -> Unit),
        ): BottomSheetDialog {
            val context = this
            val bottomSheetDialogBuilder = BottomSheetDialog(context)
            val binding: HomeEpisodesExpandedBinding = HomeEpisodesExpandedBinding.inflate(
                bottomSheetDialogBuilder.layoutInflater,
                null,
                false
            )
            bottomSheetDialogBuilder.setContentView(binding.root)
            //val title = bottomSheetDialogBuilder.findViewById<TextView>(R.id.home_expanded_text)!!

            //title.findViewTreeLifecycleOwner().lifecycle.addObserver()

            val item = expand.list
            binding.homeExpandedText.text = item.name
            // val recycle =
            //    bottomSheetDialogBuilder.findViewById<AutofitRecyclerView>(R.id.home_expanded_recycler)!!
            //val titleHolder =
            //    bottomSheetDialogBuilder.findViewById<FrameLayout>(R.id.home_expanded_drag_down)!!

            // main {
            //(bottomSheetDialogBuilder.ownerActivity as androidx.fragment.app.FragmentActivity?)?.supportFragmentManager?.fragments?.lastOrNull()?.viewLifecycleOwner?.apply {
            //    println("GOT LIFE: lifecycle $this")
            //    this.lifecycle.addObserver(object : DefaultLifecycleObserver {
            //        override fun onResume(owner: LifecycleOwner) {
            //            super.onResume(owner)
            //            println("onResume!!!!")
            //            bottomSheetDialogBuilder?.ownShow()
            //        }

            //        override fun onStop(owner: LifecycleOwner) {
            //            super.onStop(owner)
            //            bottomSheetDialogBuilder?.ownHide()
            //        }
            //    })
            //}
            // }
            //val delete = bottomSheetDialogBuilder.home_expanded_delete
            binding.homeExpandedDelete.isGone = deleteCallback == null
            if (deleteCallback != null) {
                binding.homeExpandedDelete.setOnClickListener {
                    try {
                        val builder: AlertDialog.Builder = AlertDialog.Builder(context)
                        val dialogClickListener =
                            DialogInterface.OnClickListener { _, which ->
                                when (which) {
                                    DialogInterface.BUTTON_POSITIVE -> {
                                        deleteCallback.invoke()
                                        bottomSheetDialogBuilder.dismissSafe(this)
                                    }

                                    DialogInterface.BUTTON_NEGATIVE -> {}
                                }
                            }

                        builder.setTitle(R.string.clear_history)
                            .setMessage(
                                context.getString(R.string.delete_message).format(
                                    item.name
                                )
                            )
                            .setPositiveButton(R.string.delete, dialogClickListener)
                            .setNegativeButton(R.string.cancel, dialogClickListener)
                            .show().setDefaultFocus()
                    } catch (e: Exception) {
                        logError(e)
                        // ye you somehow fucked up formatting did you?
                    }
                }
            }
            binding.homeExpandedDragDown.setOnClickListener {
                bottomSheetDialogBuilder.dismissSafe(this)
            }


            // Span settings
            binding.homeExpandedRecycler.spanCount = context.getSpanCount(item.isHorizontalImages)
            binding.homeExpandedRecycler.setRecycledViewPool(SearchAdapter.sharedPool)
            binding.homeExpandedRecycler.adapter =
                SearchAdapter(binding.homeExpandedRecycler,item.isHorizontalImages) { callback ->
                    handleSearchClickCallback(callback)
                    if (callback.action == SEARCH_ACTION_LOAD || callback.action == SEARCH_ACTION_PLAY_FILE) {
                        bottomSheetDialogBuilder.ownHide() // we hide here because we want to resume it later
                        //bottomSheetDialogBuilder.dismissSafe(this)
                    }
                }.apply {
                    submitList(item.list)
                    hasNext = expand.hasNext
                }

            binding.homeExpandedRecycler.addOnScrollListener(object :
                RecyclerView.OnScrollListener() {
                var expandCount = 0
                val name = expand.list.name

                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    super.onScrollStateChanged(recyclerView, newState)

                    val adapter = recyclerView.adapter
                    if (adapter !is SearchAdapter) return

                    val count = adapter.itemCount
                    val currentHasNext = adapter.hasNext
                    //!recyclerView.canScrollVertically(1)
                    if (!recyclerView.isRecyclerScrollable() && currentHasNext && expandCount != count) {
                        expandCount = count
                        ioSafe {
                            expandCallback?.invoke(name)?.let { newExpand ->
                                (recyclerView.adapter as? SearchAdapter?)?.apply {
                                    hasNext = newExpand.hasNext
                                    submitList(newExpand.list.list)
                                }
                            }
                        }
                    }
                }
            })

            val spanListener = Runnable {
                binding.homeExpandedRecycler.spanCount = context.getSpanCount(item.isHorizontalImages)
                // We want to rebind everything to update the UI, however we also want to avoid
                // any animations ect, this is the easiest way to do this, and the most correct
                @SuppressLint("NotifyDataSetChanged")
                binding.homeExpandedRecycler.adapter?.notifyDataSetChanged()
            }

            configEvent += spanListener

            bottomSheetDialogBuilder.setOnDismissListener {
                dismissCallback.invoke()
                configEvent -= spanListener
            }

            //(recycle.adapter as SearchAdapter).notifyDataSetChanged()

            bottomSheetDialogBuilder.show()
            return bottomSheetDialogBuilder
        }

        private fun getPairList(
            anime: Chip?,
            cartoons: Chip?,
            tvs: Chip?,
            docs: Chip?,
            movies: Chip?,
            asian: Chip?,
            livestream: Chip?,
            torrent: Chip?,
            nsfw: Chip?,
            others: Chip?,
        ): List<Pair<Chip?, List<TvType>>> {
            // This list should be same order as home screen to aid navigation
            return listOf(
                Pair(movies, listOf(TvType.Movie)),
                Pair(tvs, listOf(TvType.TvSeries)),
                Pair(anime, listOf(TvType.Anime, TvType.OVA, TvType.AnimeMovie)),
                Pair(asian, listOf(TvType.AsianDrama)),
                Pair(cartoons, listOf(TvType.Cartoon)),
                Pair(docs, listOf(TvType.Documentary)),
                Pair(livestream, listOf(TvType.Live)),
                Pair(torrent, listOf(TvType.Torrent)),
                Pair(nsfw, listOf(TvType.NSFW)),
                Pair(others, listOf(TvType.Others)),
            )
        }

        private fun getPairList(header: TvtypesChipsBinding) = getPairList(
            header.homeSelectAnime,
            header.homeSelectCartoons,
            header.homeSelectTvSeries,
            header.homeSelectDocumentaries,
            header.homeSelectMovies,
            header.homeSelectAsian,
            header.homeSelectLivestreams,
            header.homeSelectTorrents,
            header.homeSelectNsfw,
            header.homeSelectOthers
        )

        fun validateChips(header: TvtypesChipsBinding?, validTypes: List<TvType>) {
            if (header == null) return
            val pairList = getPairList(header)
            for ((button, types) in pairList) {
                val isValid = validTypes.any { types.contains(it) }
                button?.isVisible = isValid
            }
        }

        fun updateChips(header: TvtypesChipsBinding?, selectedTypes: List<TvType>) {
            if (header == null) return
            val pairList = getPairList(header)
            for ((button, types) in pairList) {
                button?.isChecked =
                    button.isVisible && selectedTypes.any { types.contains(it) }
            }
        }

        fun bindChips(
            header: TvtypesChipsBinding?,
            selectedTypes: List<TvType>,
            validTypes: List<TvType>,
            callback: (List<TvType>) -> Unit
        ) {
            bindChips(header, selectedTypes, validTypes, callback, null, null)
        }

        fun bindChips(
            header: TvtypesChipsBinding?,
            selectedTypes: List<TvType>,
            validTypes: List<TvType>,
            callback: (List<TvType>) -> Unit,
            nextFocusDown: Int?,
            nextFocusUp: Int?
        ) {
            if (header == null) return
            val pairList = getPairList(header)
            for ((button, types) in pairList) {
                val isValid = validTypes.any { types.contains(it) }
                button?.isVisible = isValid
                button?.isChecked = isValid && selectedTypes.any { types.contains(it) }
                button?.isFocusable = true
                if (isLayout(TV)) {
                    button?.isFocusableInTouchMode = true
                }

                if (nextFocusDown != null)
                    button?.nextFocusDownId = nextFocusDown

                if (nextFocusUp != null)
                    button?.nextFocusUpId = nextFocusUp

                button?.setOnCheckedChangeListener { _, isChecked ->
                    if (types.contains(TvType.NSFW)) {
                        if (isChecked) {
                            // If NSFW selected, uncheck all others
                            for ((sbutton, _) in pairList) {
                                if (sbutton != button) {
                                    sbutton?.setOnCheckedChangeListener(null)
                                    sbutton?.isChecked = false
                                    sbutton?.setOnCheckedChangeListener { v, c ->
                                        val p = pairList.find { it.first == v } ?: return@setOnCheckedChangeListener
                                        // re-trigger
                                        v.isChecked = c
                                    }
                                }
                            }
                            callback(listOf(TvType.NSFW))
                            return@setOnCheckedChangeListener
                        } else {
                            // If NSFW unchecked, select all others that are valid
                            val result = ArrayList<TvType>()
                            for ((sbutton, vvalidTypes) in pairList) {
                                if (sbutton == button) continue
                                val isValidBtn = validTypes.any { vvalidTypes.contains(it) }
                                if (isValidBtn) {
                                    sbutton?.setOnCheckedChangeListener(null)
                                    sbutton?.isChecked = true
                                    sbutton?.setOnCheckedChangeListener { v, c ->
                                        val p = pairList.find { it.first == v } ?: return@setOnCheckedChangeListener
                                        v.isChecked = c
                                    }
                                    result.addAll(vvalidTypes)
                                }
                            }
                            callback(result)
                            return@setOnCheckedChangeListener
                        }
                    } else {
                        // Another chip was checked -> if NSFW is currently checked, uncheck NSFW
                        val nsfwPair = pairList.find { it.second.contains(TvType.NSFW) }
                        val nsfwButton = nsfwPair?.first
                        if (nsfwButton?.isChecked == true) {
                            nsfwButton.setOnCheckedChangeListener(null)
                            nsfwButton.isChecked = false
                            nsfwButton.setOnCheckedChangeListener { v, c ->
                                val p = pairList.find { it.first == v } ?: return@setOnCheckedChangeListener
                                v.isChecked = c
                            }
                        }
                    }
                    val result = ArrayList<TvType>()
                    for ((sbutton, vvalidTypes) in pairList) {
                        if (sbutton?.isChecked == true)
                            result.addAll(vvalidTypes)
                    }
                    callback(result)
                }
            }
        }

        fun Context.selectHomepage(
            selectedApiName: String?,
            selectedApiSource: String? = null,
            callback: (MainAPI) -> Unit,
        ) {
            val validAPIs = mutableListOf<MainAPI>().apply {
                add(noneApi)
                add(randomApi)
                addAll(
                    CustomHomeSources.all(this@selectHomepage)
                        .mapNotNull { CustomHomeSourceApi.create(it, this@selectHomepage) }
                )
                addAll(
                    filterProviderByPreferredMedia(
                        includeNsfw = MainAPI.settingsForProvider.enableAdult
                    )
                        .filterNot {
                            HomeCategorySettings.isProviderFullyHidden(this@selectHomepage, it) ||
                                CustomHomeSources.isBlockedProvider(it)
                        }
                        // A hooked wrapper can register the same provider name
                        // without a plugin source. It is an implementation detail,
                        // not a choice, and has no repository label, so hide it when
                        // a plugin-backed copy with the same name exists (builtins
                        // have no source either and are kept).
                        .let { providers ->
                            val pluginBackedNames = providers
                                .filter { it.sourcePlugin != null }
                                .mapTo(hashSetOf()) { it.name }
                            providers.filterNot { api ->
                                api.sourcePlugin == null &&
                                    api.name in pluginBackedNames &&
                                    !APIHolder.builtinProviders.contains(api)
                            }
                        }
                )
            }
            //val builder: AlertDialog.Builder = AlertDialog.Builder(this)
            //builder.setView(R.layout.home_select_mainpage)
            val builder =
                BottomSheetDialog(this)

            builder.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            val binding: HomeSelectMainpageBinding = HomeSelectMainpageBinding.inflate(
                builder.layoutInflater,
                null,
                false
            )

            builder.setContentView(binding.root)
            builder.show()
            builder.let { dialog ->
                val isMultiLang = getApiProviderLangSettings().let { set ->
                    set.size > 1 || set.contains(AllLanguagesName)
                }
                //dialog.window?.setGravity(Gravity.BOTTOM)

                // On TV, focus starts on the list; the search field is focused by
                // navigating up from the list so the keyboard doesn't pop immediately.
                binding.listview1.post {
                    binding.listview1.requestFocus()
                }

                var currentApiName = selectedApiName
                var currentApiSource = selectedApiSource

                var currentValidApis: MutableList<MainAPI> = mutableListOf()
                val preSelectedTypes = DataStoreHelper.homePreference.toMutableList()

                // Current provider search query, empty shows everything
                var providerQuery = ""

                binding.cancelBtt.setOnClickListener {
                    dialog.dismissSafe()
                }

                binding.applyBtt.setOnClickListener {
                    if (currentApiName != selectedApiName) {
                        (
                            currentValidApis.firstOrNull {
                                it.name == currentApiName && it.sourcePlugin == currentApiSource
                            } ?: currentValidApis.firstOrNull { it.name == currentApiName }
                            )?.let(callback)
                    }
                    dialog.dismissSafe()
                }

                var pinnedphashset = DataStoreHelper.pinnedProviders.toHashSet()

                val listView = dialog.findViewById<ListView>(R.id.listview1)

                val arrayAdapter = object : ArrayAdapter<CharSequence>(
                    this, R.layout.sort_bottom_single_provider_choice,
                    mutableListOf()
                ) {
                    override fun getView(
                        position: Int,
                        convertView: View?,
                        parent: ViewGroup
                    ): View {
                        val view = convertView ?: LayoutInflater.from(context)
                            .inflate(R.layout.sort_bottom_single_provider_choice, parent, false)
                        val titleText = view.findViewById<TextView>(R.id.text1)
                        val pinIcon = view.findViewById<ImageView>(R.id.pinicon)
                        val settingsIcon = view.findViewById<ImageView>(R.id.action_settings)

                        val providerApi = currentValidApis[position]
                        titleText?.text = getProviderSelectorLabel(providerApi, isMultiLang)
                        val isPinned = DataStoreHelper.isProviderPinned(
                            pinnedphashset, providerApi.name, providerApi.sourcePlugin
                        )
                        pinIcon.visibility = if (isPinned) View.VISIBLE else View.GONE

                        val pluginInstance = providerApi.sourcePlugin?.let { PluginManager.plugins[it] } as? Plugin
                        val pluginSettings = pluginInstance?.openSettings
                        val providerSettings = providerApi.providerSetupAction
                        // A built-in provider can expose its own setup without shipping a plugin.
                        val hasSettings = (pluginSettings != null || providerSettings != null) && !isLayout(TV)

                        settingsIcon.visibility = if (hasSettings) View.VISIBLE else View.GONE
                        if (hasSettings) {
                            settingsIcon.setOnClickListener {
                                try {
                                    val activityContext = it.context.getActivity() ?: it.context
                                    if (pluginSettings != null) pluginSettings.invoke(activityContext)
                                    else providerSettings?.invoke()
                                } catch (e: Throwable) {
                                    logError(e)
                                }
                            }
                        }

                        return view
                    }
                }
                listView?.adapter = arrayAdapter
                listView?.choiceMode = AbsListView.CHOICE_MODE_SINGLE

                listView?.setOnItemClickListener { _, _, i, _ ->
                    if (currentValidApis.isNotEmpty()) {
                        currentApiName = currentValidApis[i].name
                        currentApiSource = currentValidApis[i].sourcePlugin
                        //to switch to apply simply remove this
                        currentValidApis[i].let(callback)
                        dialog.dismissSafe()
                    }
                }

                fun updateList() {
                    DataStoreHelper.homePreference = preSelectedTypes

                    // Upgrade legacy name-only pins (pre multi-pin support) to exact
                    // name+source keys before any pin state is used, so with identical
                    // plugin names only the actually pinned one shows the pin icon.
                    // Resolved against the full provider list, independent of filters.
                    val allApiMap = LinkedHashMap<String, MainAPI>().apply {
                        validAPIs.forEach {
                            put(DataStoreHelper.getProviderPinKey(it.name, it.sourcePlugin), it)
                        }
                    }
                    var pinnedp = DataStoreHelper.pinnedProviders.toList()
                    if (pinnedp.any { !allApiMap.containsKey(it) }) {
                        val claimedExactKeys = pinnedp.filterTo(HashSet()) { allApiMap.containsKey(it) }
                        val resolvedPins = pinnedp.map { pin ->
                            if (allApiMap.containsKey(pin)) {
                                pin
                            } else {
                                allApiMap.entries.firstOrNull { (key, api) ->
                                    pin == api.name && !claimedExactKeys.contains(key)
                                }?.let { (_, api) ->
                                    DataStoreHelper.getProviderPinKey(api.name, api.sourcePlugin)
                                } ?: pin
                            }
                        }
                        if (resolvedPins != pinnedp) {
                            DataStoreHelper.pinnedProviders = resolvedPins.toTypedArray()
                        }
                        pinnedp = resolvedPins
                    }
                    pinnedphashset = pinnedp.toHashSet()
                    arrayAdapter.clear()
                    val nsfwOverrides = NsfwPluginStore.getInstalledOverrides()
                    val sortedApis = validAPIs
                        .filter {
                            val isPinned = DataStoreHelper.isProviderPinned(
                                pinnedphashset, it.name, it.sourcePlugin
                            )
                            val types = NsfwPluginStore.effectiveTypes(it, nsfwOverrides)
                            val nsfwSelected = preSelectedTypes.contains(TvType.NSFW)
                            val isNsfw = types.contains(TvType.NSFW)

                            // 18+ providers belong to the NSFW chip only. A manual
                            // "not 18+" mark removes the NSFW type, so such a provider
                            // is treated as normal. Pinned mixed providers stay visible,
                            // but pinned NSFW-only ones are hidden until NSFW is selected.
                            if (isNsfw && !nsfwSelected) {
                                if (!isPinned || types.all { type -> type == TvType.NSFW }) {
                                    return@filter false
                                }
                            }

                            it.hasMainPage && (isPinned || types.any(
                                preSelectedTypes::contains
                            ))
                        }
                        .sortedBy { it.name.lowercase() }

                    // Filter by the search query when set. None/Random and the currently
                    // selected provider always stay visible so the dialog can't get stuck.
                    val query = providerQuery.trim()
                    val queriedApis = if (query.isEmpty()) sortedApis else sortedApis.filter { api ->
                        val isFixed = api == noneApi || api == randomApi ||
                            (api.name == currentApiName &&
                                (api.sourcePlugin == currentApiSource || currentApiSource == null))
                        isFixed || getProviderSelectorLabel(api, isMultiLang)
                            .toString().contains(query, ignoreCase = true)
                    }

                    // Key by name + sourcePlugin so same-named providers from different
                    // plugins don't collapse into one entry ("Moviebox" from two repos).
                    val sortedApiMap = LinkedHashMap<String, MainAPI>().apply {
                        queriedApis.forEach {
                            put(DataStoreHelper.getProviderPinKey(it.name, it.sourcePlugin), it)
                        }
                    }

                    val pinnedApis = pinnedp.asReversed().mapNotNull { pin ->
                        sortedApiMap[pin]
                    }.distinct()

                    val remainingApis = queriedApis.filterNot { api ->
                        DataStoreHelper.isProviderPinned(pinnedphashset, api.name, api.sourcePlugin) &&
                            pinnedApis.any { it.name == api.name && it.sourcePlugin == api.sourcePlugin }
                    }

                    currentValidApis = mutableListOf<MainAPI>().apply {
                        addAll(validAPIs.take(2))
                        addAll(pinnedApis)
                        addAll(remainingApis)
                    }

                    val names = currentValidApis.map { api ->
                        getProviderSelectorLabel(api, isMultiLang)
                    }
                    val index = currentValidApis.indexOfFirst {
                        it.name == currentApiName && (currentApiSource == null || it.sourcePlugin == currentApiSource)
                    }.takeIf { it != -1 }
                        ?: -1
                    if (index >= 0) listView?.setItemChecked(index, true)
                    arrayAdapter.addAll(names)
                    arrayAdapter.notifyDataSetChanged()
                }
                fun togglePin(position: Int) {
                    if (currentValidApis.isEmpty() || position <= 1 || position >= currentValidApis.size) {
                        return
                    }
                    val pinnedp = DataStoreHelper.pinnedProviders.toMutableList()
                    val thisapi = currentValidApis[position]
                    val pinKey = DataStoreHelper.getProviderPinKey(thisapi.name, thisapi.sourcePlugin)
                    if (pinnedp.contains(pinKey)) {
                        pinnedp.remove(pinKey)
                    } else {
                        // Replace any legacy name-only pin with the name+source key so
                        // only this provider is pinned and the other same-named
                        // provider stays in the list (pin one "Moviebox" at a time).
                        pinnedp.remove(thisapi.name)
                        pinnedp.add(pinKey)
                    }
                    DataStoreHelper.pinnedProviders = pinnedp.toTypedArray()
                    updateList()
                }

                // pin provider on hold (phone)
                listView?.setOnItemLongClickListener { _, _, i, _ ->
                    togglePin(i)
                    true
                }

                // TV remotes cannot reliably deliver a ListView item long-click through the
                // D-pad center/OK button, so emulate a long press to pin/unpin the highlighted
                // provider while a short press still selects it. The framework's own key
                // long-press is disabled here to avoid toggling the pin twice.
                if (isLayout(TV or EMULATOR)) {
                    listView?.isLongClickable = false
                    val longPressHandler = Handler(Looper.getMainLooper())
                    val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
                    var longPressRunnable: Runnable? = null
                    var longPressTriggered = false
                    listView?.setOnKeyListener { _, keyCode, event ->
                        if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER &&
                            keyCode != KeyEvent.KEYCODE_ENTER
                        ) {
                            return@setOnKeyListener false
                        }
                        when (event.action) {
                            KeyEvent.ACTION_DOWN -> {
                                if (event.repeatCount == 0) {
                                    longPressTriggered = false
                                    longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                                    val position = listView.selectedItemPosition
                                    val runnable = Runnable {
                                        longPressTriggered = true
                                        togglePin(position)
                                    }
                                    longPressRunnable = runnable
                                    longPressHandler.postDelayed(runnable, longPressTimeout)
                                }
                                false
                            }

                            KeyEvent.ACTION_UP -> {
                                longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                                longPressRunnable = null
                                if (longPressTriggered) {
                                    longPressTriggered = false
                                    true
                                } else {
                                    false
                                }
                            }

                            else -> false
                        }
                    }
                }

                bindChips(
                    binding.tvtypesChipsScroll.tvtypesChips,
                    preSelectedTypes,
                    validAPIs.flatMap { NsfwPluginStore.effectiveTypes(it) }.distinct()
                ) { list ->
                    preSelectedTypes.clear()
                    preSelectedTypes.addAll(list)
                    updateList()
                }

                // Live provider search
                binding.providerSearchInput.addTextChangedListener(object : TextWatcher {
                    override fun afterTextChanged(s: Editable?) {
                        providerQuery = s?.toString() ?: ""
                        updateList()
                    }

                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                })

                // TV: pressing back from the search field should leave the field, not
                // close the dialog. Clearing focus returns D-pad focus to the list.
                binding.providerSearchInput.setOnFocusChangeListener { v, hasFocus ->
                    if (!hasFocus) {
                        hideKeyboard(v)
                    }
                }

                // Move focus/selection from the search field onto the provider list,
                // exactly like the on-screen keyboard's "Next" key does. The selector
                // (focus border) lands on the first row ("None") while the check mark
                // stays on the currently selected provider, and D-pad up/down then
                // moves the selector across the other plugins. Deferred until the
                // keyboard has hidden so the list can actually take focus.
                fun focusProviderList() {
                    hideKeyboard(binding.providerSearchInput)
                    binding.listview1.post {
                        binding.listview1.setSelection(0)
                        binding.listview1.requestFocus()
                    }
                }

                // The keyboard's Next/action key.
                binding.providerSearchInput.setOnEditorActionListener { _, _, _ ->
                    focusProviderList()
                    true
                }

                // The remote Back button: while the search field is focused it should
                // behave like Next (return to the list) instead of just dismissing the
                // keyboard/dialog with nothing selected. Back from the list still closes.
                builder.setOnKeyListener { _, keyCode, event ->
                    if (keyCode == KeyEvent.KEYCODE_BACK &&
                        binding.providerSearchInput.hasFocus() &&
                        (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)
                    ) {
                        focusProviderList()
                        true
                    } else {
                        false
                    }
                }

                updateList()
            }
        }
    }

    private val homeViewModel: HomeViewModel by activityViewModels()
    private val accountViewModel: AccountViewModel by activityViewModels()

    fun addMovies(cards: List<SearchResponse>) {
        val ctx = context ?: run {
            Log.e(TAG, "Context is null, aborting addMovies")
            return
        }

        try {
            val existingId = TvChannelUtils.getChannelId(ctx, getString(R.string.app_name))
            if (existingId != null) {
                Log.d(TAG, "Channel ID: $existingId")

                val programCards = cards

                TvChannelUtils.addPrograms(
                    context = ctx,
                    channelId = existingId,
                    items = programCards
                )
            } else {
                Log.d(TAG, "Channel does not exist")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error adding movies: $e")
        }
    }

    private fun deleteAll() {
        val ctx = context ?: run {
            Log.e(TAG, "Context is null, aborting deleteAll")
            return
        }

        try {
            val existingId = TvChannelUtils.getChannelId(ctx, getString(R.string.app_name))
            if (existingId != null) {
                Log.d(TAG, "Channel ID: $existingId")
                TvChannelUtils.deleteStoredPrograms(ctx)
            } else {
                Log.d(TAG, "Channel does not exist")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting programs: ${e.message}")
        }
    }

    override fun pickLayout(): Int? =
        if (isLayout(PHONE)) R.layout.fragment_home else R.layout.fragment_home_tv

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        bottomSheetDialog?.ownShow()
        return super.onCreateView(inflater, container, savedInstanceState)
    }

    override fun onDestroyView() {
        (activity as? ComponentActivity)?.detachBackPressedCallback("HomeFragment_BackPress")
        isPullToRefresh = false
        showReloadToastOnSuccess = false
        bottomSheetDialog?.ownHide()
        super.onDestroyView()
    }

    private val apiChangeClickListener = View.OnClickListener { view ->
        // A deferred cold start may not have loaded providers yet.
        (activity as? MainActivity)?.ensurePluginsLoaded()
        view.context.selectHomepage(currentApiName, DataStoreHelper.currentHomeSource) { api ->
            homeViewModel.loadAndCancel(api, forceReload = true, fromUI = true)
        }
        /*val validAPIs = view.context?.filterProviderByPreferredMedia()?.toMutableList() ?: mutableListOf()

        validAPIs.add(0, randomApi)
        validAPIs.add(0, noneApi)
        view.popupMenuNoIconsAndNoStringRes(validAPIs.mapIndexed { index, api -> Pair(index, api.name) }) {
            homeViewModel.loadAndCancel(validAPIs[itemId].name)
        }*/
    }

    private var currentApiName: String? = null
    private var currentApiSource: String? = null
    private var toggleRandomButton = false

    private var bottomSheetDialog: BottomSheetDialog? = null

    var lastSavedHomepage: String? = null

    private var lastHomePage: Map<String, HomeViewModel.ExpandableHomepageList>? = null
    private var lastHomeFilterSignature: String? = null
    private var lastHiddenSignature: String? = null

    private fun currentProviderApi(): MainAPI? =
        homeViewModel.repo?.api
            ?: APIHolder.getApiFromSourceAndNameNull(
                homeViewModel.apiName.value,
                DataStoreHelper.currentHomeSource
            )
            ?: homeViewModel.apiName.value?.let { getApiFromNameNull(it) }

    private fun currentProviderKey(): String? =
        currentProviderApi()?.let { HomeCategorySettings.providerKey(it) }

    private fun filterHomePage(
        page: Map<String, HomeViewModel.ExpandableHomepageList>
    ): Map<String, HomeViewModel.ExpandableHomepageList> {
        val ctx = context ?: return page
        val api = currentProviderApi() ?: return page
        val providerKey = HomeCategorySettings.providerKey(api)
        HomeCategorySettings.rememberCategories(
            ctx,
            providerKey,
            page.values.map { it.list.name }
        )
        val hidden = HomeCategorySettings.hiddenFor(ctx, providerKey)
        if (hidden.isEmpty()) return page
        val hiddenNormalized = hidden
            .mapTo(HashSet(hidden.size)) { HomeCategorySettings.normalize(it) }
        return page.filterValues {
            HomeCategorySettings.normalize(it.list.name) !in hiddenNormalized
        }
    }

    private fun submitHomePage(
        page: Map<String, HomeViewModel.ExpandableHomepageList>
    ) {
        lastHomePage = page
        val filtered = filterHomePage(page)
        val providerKey = currentProviderKey()
        lastHomeFilterSignature = filtered.values.joinToString("\u001F") { it.list.name } +
            "\u001E" + providerKey.orEmpty()
        lastHiddenSignature = providerKey?.let { key ->
            context?.let { HomeCategorySettings.hiddenFor(it, key) }
                ?.sorted()
                ?.joinToString("\u001F")
        }
        (binding?.homeMasterRecycler?.adapter as? ParentItemAdapter)?.submitList(
            filtered.values.map {
                it.copy(
                    list = it.list.copy(list = it.list.list.toMutableList())
                )
            }
        )
        saveHomepageToTV(filtered)
    }

    private fun refreshHomeCategories() {
        val page = lastHomePage ?: return
        submitHomePage(page)
    }

    private fun showCategoryMenu(item: HomeViewModel.ExpandableHomepageList) {
        val ctx = context ?: return
        val providerKey = currentProviderKey() ?: return
        val name = item.list.name
        val hidden = HomeCategorySettings.hiddenFor(ctx, providerKey)
        val isHidden = HomeCategorySettings.isHidden(hidden, name)

        val options = mutableListOf<String>()
        val actions = mutableListOf<Int>()
        if (isHidden) {
            options += getString(R.string.home_unhide_category)
            actions += ACTION_UNHIDE_CATEGORY
        } else {
            options += getString(R.string.home_hide_category)
            actions += ACTION_HIDE_CATEGORY
            options += getString(R.string.home_only_this_category)
            actions += ACTION_ONLY_THIS
        }
        if (hidden.isNotEmpty()) {
            options += getString(R.string.home_unhide_all_categories)
            actions += ACTION_UNHIDE_ALL
        }
        options += getString(R.string.home_manage_categories)
        actions += ACTION_MANAGE

        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(name)
            .setItems(options.toTypedArray()) { _, which ->
                when (actions.getOrNull(which)) {
                    ACTION_HIDE_CATEGORY -> {
                        HomeCategorySettings.setHidden(ctx, providerKey, name, true)
                        showToast(R.string.home_category_hidden, Toast.LENGTH_SHORT)
                        refreshHomeCategories()
                    }

                    ACTION_UNHIDE_CATEGORY -> {
                        HomeCategorySettings.setHidden(ctx, providerKey, name, false)
                        showToast(R.string.home_category_unhidden, Toast.LENGTH_SHORT)
                        // The category was skipped before loading, so fetch the
                        // provider again to bring its row back.
                        homeViewModel.reloadHomeFromUI()
                    }

                    ACTION_ONLY_THIS -> {
                        val normalizedName = HomeCategorySettings.normalize(name)
                        val allCategories = mutableListOf<String>()
                        allCategories += name
                        allCategories += HomeCategorySettings.knownFor(ctx, providerKey)
                        allCategories += lastHomePage?.values
                            ?.map { it.list.name }
                            .orEmpty()
                        allCategories += currentProviderApi()?.mainPage
                            ?.map { it.name }
                            .orEmpty()
                        val others = allCategories
                            .filter { it.isNotBlank() }
                            .distinctBy { HomeCategorySettings.normalize(it) }
                            .filterNot {
                                HomeCategorySettings.normalize(it) == normalizedName
                            }
                        HomeCategorySettings.setAllHidden(
                            ctx,
                            providerKey,
                            others,
                            true
                        )
                        HomeCategorySettings.setHidden(ctx, providerKey, name, false)
                        showToast(
                            getString(R.string.home_only_this_category_toast, name),
                            Toast.LENGTH_SHORT
                        )
                        // Only the selected shelf must be requested from now on.
                        homeViewModel.reloadHomeFromUI()
                    }

                    ACTION_UNHIDE_ALL -> showUnhideCategoriesDialog(providerKey)

                    ACTION_MANAGE -> activity?.navigate(
                        R.id.action_navigation_global_to_navigation_home_categories
                    )
                }
            }
            .showWithTvFocus()
    }

    /**
     * Category menus are opened by clicking the shelf title on TV (a long D-pad
     * press is not reliable there). Put the focus on the option list so the
     * remote can immediately select hide/unhide.
     */
    private fun AlertDialog.Builder.showWithTvFocus(): AlertDialog {
        val dialog = create()
        if (isLayout(TV)) {
            dialog.setOnShowListener {
                dialog.listView?.post { dialog.listView?.requestFocus() }
            }
        }
        dialog.show()
        return dialog
    }

    private fun showUnhideCategoriesDialog(providerKey: String) {
        val ctx = context ?: return
        val hidden = HomeCategorySettings.hiddenFor(ctx, providerKey).sorted()
        if (hidden.isEmpty()) return
        val checked = BooleanArray(hidden.size)
        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(R.string.home_unhide_all_categories)
            .setMultiChoiceItems(hidden.toTypedArray(), checked) { _, index, isChecked ->
                checked[index] = isChecked
            }
            .setPositiveButton(R.string.ok) { _, _ ->
                val restored = hidden.filterIndexed { index, _ -> checked[index] }
                if (restored.isNotEmpty()) {
                    restored.forEach { category ->
                        HomeCategorySettings.setHidden(ctx, providerKey, category, false)
                    }
                    // Reload so the previously skipped categories are fetched.
                    showToast(R.string.home_categories_shown, Toast.LENGTH_SHORT)
                    homeViewModel.reloadHomeFromUI()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showWithTvFocus()
    }

    override fun onResume() {
        super.onResume()
        // The category manager lives in Settings. If its rules changed, reload
        // the provider so newly shown categories are fetched and hidden ones
        // are skipped before their requests. Otherwise just re-apply the
        // filter to the page already in memory.
        val page = lastHomePage ?: return
        val providerKey = currentProviderKey()
        val hiddenSignature = providerKey?.let { key ->
            context?.let { HomeCategorySettings.hiddenFor(it, key) }
                ?.sorted()
                ?.joinToString("\u001F")
        }
        if (hiddenSignature != null && hiddenSignature != lastHiddenSignature) {
            lastHiddenSignature = hiddenSignature
            homeViewModel.reloadHomeFromUI()
            return
        }
        val filtered = filterHomePage(page)
        val signature = filtered.values.joinToString("\u001F") { it.list.name } +
            "\u001E" + providerKey.orEmpty()
        if (signature != lastHomeFilterSignature) {
            submitHomePage(page)
        }
    }

    fun saveHomepageToTV(page: Map<String, HomeViewModel.ExpandableHomepageList>) {
        // No need to update for phone
        if (isLayout(PHONE)) {
            return
        }
        val (name, data) = page.entries.firstOrNull() ?: return
        // Modifying homepage is an expensive operation, and therefore we avoid it at all cost
        if (name == lastSavedHomepage) {
            return
        }
        Log.i(TAG, "Adding programs $name to TV")
        lastSavedHomepage = name
        ioSafe {
            // empty the channel
            deleteAll()
            // insert the program from first array
            addMovies(data.list.list)
        }
    }

    override fun fixLayout(view: View) {
        fixSystemBarsPadding(
            view,
            padTop = false,
            padBottom = isLandscape(),
            padLeft = isLayout(TV or EMULATOR)
        )

        // Fix grid
        configEvent.invoke()
    }

    private var isPullToRefresh = false
    private var showReloadToastOnSuccess = false
    private var freshHomeVersionAtRefresh = 0L

    /** Start a refresh and show the toast only when fresh cards arrive. */
    private fun reloadHomeShowingToast() {
        freshHomeVersionAtRefresh = homeViewModel.freshHomeVersion
        showReloadToastOnSuccess = true
        homeViewModel.reloadHomeFromUI()
    }

    @SuppressLint("SetTextI18n")
    override fun onBindingCreated(binding: FragmentHomeBinding) {
        context?.let { HomeChildItemAdapter.updatePosterSize(it) }
        (activity as? ComponentActivity)?.attachBackPressedCallback("HomeFragment_BackPress") {
            handleTvBackPress(this)
        }
        binding.apply {
            //homeChangeApiLoading.setOnClickListener(apiChangeClickListener)
            //homeChangeApiLoading.setOnClickListener(apiChangeClickListener)
            homeApiFab.setOnClickListener(apiChangeClickListener)
            homeApiFab.setOnLongClickListener {
                if (currentApiName == noneApi.name) return@setOnLongClickListener false
                reloadHomeShowingToast()
                true
            }
            homeChangeApi.setOnClickListener(apiChangeClickListener)
            homeSwitchAccount.setOnClickListener {
                activity?.showAccountSelectLinear()
            }

            val homeMasterAdapter = HomeParentItemAdapterPreview(
                homeViewModel, accountViewModel
            ).apply {
                categoryLongClickCallback = { showCategoryMenu(it) }
            }
            homeMasterRecycler.setRecycledViewPool(ParentItemAdapter.sharedPool)
            homeMasterRecycler.adapter = homeMasterAdapter

            // Pull-to-refresh replaces the refresh button on phones. A white
            // ring on a translucent dark circle matches the app's dark theme.
            homeSwipeRefresh.setColorSchemeColors(Color.WHITE)
            homeSwipeRefresh.setProgressBackgroundColorSchemeColor(
                Color.parseColor("#E6111111")
            )
            homeSwipeRefresh.isEnabled = isLayout(PHONE)
            homeSwipeRefresh.setOnRefreshListener {
                if (!isLayout(PHONE)) return@setOnRefreshListener
                isPullToRefresh = true
                reloadHomeShowingToast()
            }

            homeApiFab.isVisible = isLayout(PHONE)

            homePreviewReloadProvider.setOnClickListener {
                reloadHomeShowingToast()
            }

            homePreviewSearchButton.setOnClickListener { _ ->
                // Open blank screen.
                homeViewModel.queryTextSubmit("")
            }

            homePreviewSettingsButton.setOnClickListener { view ->
                val api = APIHolder.getApiFromNameNull(homeViewModel.apiName.value)
                val plugin = api?.sourcePlugin?.let { PluginManager.plugins[it] } as? Plugin
                val pluginSettings = plugin?.openSettings
                val providerSettings = api?.providerSetupAction
                if (pluginSettings != null || providerSettings != null) {
                    try {
                        val activityContext = view.context.getActivity() ?: view.context
                        if (pluginSettings != null) pluginSettings.invoke(activityContext)
                        else providerSettings?.invoke()
                    } catch (e: Throwable) {
                        logError(e)
                    }
                }
            }

            // Load value for toggling Tv layout real time clock. Hide by default at startup
            // set visibility first, to apply a scroll effect later
            context?.let {
                if (isLayout(TV)) {
                    val settingsManager = PreferenceManager.getDefaultSharedPreferences(it)
                    val toggleClock =
                        settingsManager.getBoolean(
                            getString(R.string.tv_layout_clock_key),
                            false
                        )
                    binding.homeClock.isVisible = toggleClock
                } else {
                    binding.homeClock.isVisible = false
                }
            }


            homeMasterRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (isLayout(PHONE)) {
                        // Fab is only relevant to Phone
                        if (dy > 0) { //check for scroll down
                            homeApiFab.shrink() // hide
                            homeRandom.shrink()
                        } else if (dy < -5) {
                            if (isLayout(PHONE)) {
                                homeApiFab.extend() // show
                                homeRandom.extend()
                            }
                        }
                    } else {
                        // Header scrolling is only relevant to TV/Emulator

                        val view = recyclerView.findViewHolderForAdapterPosition(0)?.itemView
                        val scrollParent = binding.homeApiHolder

                        if (view == null) {
                            // The first view is not laid out. When the list has content this
                            // means we scrolled past it, so hide the selector. But when the
                            // list is empty (e.g. the "None" provider) there is nothing to
                            // scroll past, so keep the selector visible and in place instead
                            // of removing it.
                            val hasContent = (recyclerView.adapter?.itemCount ?: 0) > 0
                            scrollParent.isVisible = !hasContent
                            if (!hasContent) scrollParent.translationY = 0f
                        } else {
                            // A bit weird, but this is a major limitation we are working around here
                            // 1. We cant have a real parent to the recyclerview as android cant layout that without lagging
                            // 2. We cant put the view in the recyclerview, as it should always be shown
                            // 3. We cant mirror the view in the recyclerview as then it causes focus issues when swaping out the mirror view
                            //
                            // This means that if we want to have a parent view to the recyclerview we are out of luck
                            // Instead this uses getLocationInWindow to calculate how much the view should be scrolled
                            // as recyclerView has no scrollY (always 0)
                            //
                            // Then it manually "scrolls" it to the correct position
                            //
                            // Hopefully getLocationInWindow acts correctly on all devices
                            val rect = IntArray(2)
                            view.getLocationInWindow(rect)
                            scrollParent.isVisible = true
                            scrollParent.translationY = rect[1].toFloat() - 60.toPx

                            // Move the TV layout real time clock out of the way too
                            // We check if we have the correct layout and if the clock is enabled
                            if(isLayout(TV) && binding.homeClock.isVisible) {
                                val scrollParent = binding.homeClock

                                val rect = IntArray(2)
                                view.getLocationInWindow(rect)
                                scrollParent.isVisible = true
                                scrollParent.translationY = rect[1].toFloat() - 60.toPx
                            }
                        }
                    }
                    super.onScrolled(recyclerView, dx, dy)
                    updateTvRailFocus()
                }
            })

            homeMasterRecycler.doOnLayout { updateTvRailFocus() }

        }

        //Load value for toggling Random button. Hide at startup
        context?.let {
            val settingsManager = PreferenceManager.getDefaultSharedPreferences(it)
            toggleRandomButton =
                settingsManager.getBoolean(
                    getString(R.string.random_button_key),
                    false
                )
            binding.homeRandom.visibility = View.GONE
            binding.homeRandomButtonTv.visibility = View.GONE
        }

        observe(homeViewModel.apiName) { apiName ->
            currentApiName = apiName
            currentApiSource = DataStoreHelper.currentHomeSource
            val displayApiName = context?.getDisplayName(apiName) ?: apiName
            binding.apply {
                homeApiFab.text = displayApiName
                homeChangeApi.text = displayApiName
                homePreviewReloadProvider.isGone = (apiName == noneApi.name)
                homePreviewSearchButton.isGone = (apiName == noneApi.name)
                if (isLayout(TV or EMULATOR)) {
                    // This row carries the provider selector, reload and search. It is
                    // normally positioned by the scroll mirror, which only runs once the
                    // header has been laid out and scrolled. A provider without a hero
                    // preview - a custom plugin merging categories has none - never gets
                    // that far, so show the row as soon as a provider is selected.
                    homeApiHolder.isVisible = true
                }
            }
        }

        observe(homeViewModel.page) { data ->
            // Keep the current page visible during a pull-to-refresh; the spinner
            // at the top is the only progress feedback, as in Reels.
            if (isPullToRefresh && data is Resource.Loading) return@observe

            isPullToRefresh = false

            binding.apply {
                homeSwipeRefresh.isRefreshing = false

                if (isLayout(TV or EMULATOR)) {
                    val api = APIHolder.getApiFromNameNull(homeViewModel.apiName.value)
                    val plugin = api?.sourcePlugin?.let { PluginManager.plugins[it] } as? Plugin
                    homePreviewSettingsButton.isGone =
                        plugin?.openSettings == null && api?.providerSetupAction == null
                }
                
                when (data) {
                    is Resource.Success -> {
                        val d = data.value
                        submitHomePage(d)

                        homeLoading.isVisible = false
                        homeLoadingError.isVisible = false
                        homeSwipeRefresh.isVisible = true
                        homeMasterRecycler.isVisible = true
                        homeLoadingShimmer.stopShimmer()

                        if (
                            showReloadToastOnSuccess &&
                            homeViewModel.freshHomeVersion != freshHomeVersionAtRefresh
                        ) {
                            showReloadToastOnSuccess = false
                            showToast(R.string.action_reload, Toast.LENGTH_SHORT)
                        }

                        //home_loaded?.isVisible = true
                        if (toggleRandomButton) {
                            val distinct = d.values
                                .flatMap { it.list.list }
                                .distinctBy { it.url }
                            val hasItems = distinct.isNotEmpty()
                            val isPhone = isLayout(PHONE)
                            val randomClickListener = View.OnClickListener {
                                distinct.randomOrNull()?.let { activity.loadSearchResult(it) }
                            }

                            homeRandom.isVisible = isPhone && hasItems
                            homeRandom.setOnClickListener(randomClickListener)
                            homeRandomButtonTv.isVisible = !isPhone && hasItems
                            homeRandomButtonTv.setOnClickListener(randomClickListener)
                        } else {
                            homeRandom.isGone = true
                            homeRandomButtonTv.isGone = true
                        }
                    }
                    //Open browser directly, without a menu.
                    is Resource.Failure -> {
                        showReloadToastOnSuccess = false
                        homeLoadingShimmer.stopShimmer()
                        homeReloadConnectionerror.setOnClickListener(apiChangeClickListener)
                        homeReloadConnectionOpenInBrowser.setOnClickListener {
                            val currentApi = currentApiName?.let { getApiFromNameNull(it) }
                                ?: homeViewModel.apiName.value?.let { getApiFromNameNull(it) }
                            val mainUrl = currentApi?.mainUrl
                            if (!mainUrl.isNullOrBlank()) {
                                context?.openBrowser(mainUrl)
                            }
                        }

                        homeLoading.isVisible = false
                        homeLoadingError.isVisible = true
                        homeSwipeRefresh.isInvisible = true
                        homeMasterRecycler.isInvisible = true

                        // Based on https://github.com/recloudstream/cloudstream/pull/1438
                        val hasNoNetworkConnection = context?.isNetworkAvailable() == false
                        val isNetworkError = data.isNetworkError

                        // Show the downloads button if we have any sort of network shenanigans
                        homeReloadConnectionGoToDownloads.isVisible =
                            hasNoNetworkConnection || isNetworkError

                        // Only hide the open in browser button if we know this is not network shenanigans related to cs3
                        homeReloadConnectionOpenInBrowser.isGone = hasNoNetworkConnection

                        resultErrorText.text = if (hasNoNetworkConnection) {
                            getString(R.string.no_internet_connection)
                        } else {
                            data.errorString
                        }

                        homeReloadConnectionGoToDownloads.setOnClickListener {
                            activity.navigate(R.id.navigation_downloads)
                        }

                        lastHomePage = null
                        (homeMasterRecycler.adapter as? ParentItemAdapter)?.apply {
                            submitList(null)
                            clearState()
                        }
                    }

                    is Resource.Loading -> {
                        homeLoadingShimmer.startShimmer()
                        homeLoading.isVisible = true
                        homeLoadingError.isVisible = false
                        homeSwipeRefresh.isInvisible = true
                        homeMasterRecycler.isInvisible = true
                        lastHomePage = null
                        (homeMasterRecycler.adapter as? ParentItemAdapter)?.apply {
                            submitList(null)
                            clearState()
                        }
                        //home_loaded?.isVisible = false
                    }
                }
            }
        }

        observeNullable(homeViewModel.popup) { item ->
            if (item == null) {
                bottomSheetDialog?.dismissSafe()
                bottomSheetDialog = null
                return@observeNullable
            }

            // don't recreate
            if (bottomSheetDialog != null) {
                return@observeNullable
            }

            val (items, delete) = item

            bottomSheetDialog = activity?.loadHomepageList(items, expandCallback = {
                homeViewModel.expandAndReturn(it)
            }, dismissCallback = {
                homeViewModel.popup(null)
                bottomSheetDialog = null
            }, deleteCallback = delete)
        }

        homeViewModel.reloadStored()
        if (!MainActivity.deferPluginsOnEmptyHome) {
            homeViewModel.loadAndCancel(DataStoreHelper.currentHomePage, false)
        }
        //loadHomePage(false)

        // nice profile pic on homepage
        //home_profile_picture_holder?.isVisible = false
        // just in case

        //TODO READD THIS
        /*for (syncApi in OAuth2Apis) {
            val login = SyncAPI2.loginInfo()
            val pic = login?.profilePicture
            if (home_profile_picture?.setImage(
                    pic,
                    errorImageDrawable = errorProfilePic
                ) == true
            ) {
                home_profile_picture_holder?.isVisible = true
                break
            }
        }*/
    }

    private fun updateTvRailFocus() {
        if (!isLayout(TV or EMULATOR)) return
        // home_api_holder is glued to the header row's top by the mirror logic in
        // the scroll listener above. Only target the provider button while the
        // holder is actually on screen; once the header scrolls off (y < 0) let
        // the rail fall back to default focus search so RIGHT enters content rows
        val holder = binding?.homeApiHolder
        val target =
            if (holder != null && holder.isVisible && holder.y >= 0f) R.id.home_change_api
            else View.NO_ID
        val rail = activity?.findViewById<View>(R.id.nav_rail_view) ?: return
        rail.nextFocusRightId = target
        for (focusView in arrayOf(
            R.id.navigation_downloads,
            R.id.navigation_home,
            R.id.navigation_search,
            R.id.navigation_browser,
            R.id.navigation_library,
            R.id.navigation_settings,
        )) {
            rail.findViewById<View>(focusView)?.nextFocusRightId = target
        }
    }

    private fun handleTvBackPress(helper: BackPressedCallbackHelper.CallbackHelper) {
        // Only apply custom behavior on TV interface
        if (!isLayout(TV)) {
            helper.runDefault()
            return
        }
        // When the selected provider page is empty (e.g. "None") there is no
        // focusable content, so currentFocus can be null. In that case recover
        // onto the plugin selector instead of falling through to default Back.
        val currentFocus = activity?.currentFocus ?: run {
            if (focusPluginSelector()) return
            helper.runDefault()
            return
        }
        // isInsideRecycle is true when focus is inside home_master_recycler
        var parent = currentFocus.parent
        var isInsideRecycler = false
        while (parent != null) {
            if (parent is View && parent.id == R.id.home_master_recycler) {
                isInsideRecycler = true
                break
            }
            parent = parent.parent
        }
        when {
            // Case 1: Focus is within plugin content -> Move to plugin selector
            isInsideRecycler -> {
                binding?.homeMasterRecycler?.scrollToPosition(0)
                focusPluginSelector()
            }
            // Case 2: Focus is on plugin selector or nearby buttons -> Move to home navigation
            currentFocus.id == R.id.home_change_api ||
            currentFocus.id == R.id.home_preview_reload_provider ||
            currentFocus.id == R.id.home_preview_search_button -> {
                activity?.findViewById<View>(R.id.navigation_home)?.requestFocus()
            }
            // Case 3: Any other location -> Use default back behavior
            else -> helper.runDefault()
        }
    }

    /**
     * Restores focus onto the plugin selector (home_change_api) so the focus
     * selector/bar that lets the user reach the dropdown of all plugin options
     * is visible again after Back. The selector is hidden while the header row
     * is scrolled off screen and focusing a hidden/offscreen view fails, so make
     * sure it is visible and reset its vertical mirror offset before focusing.
     */
    private fun focusPluginSelector(): Boolean {
        val holder = binding?.homeApiHolder ?: return false
        val selector = binding?.homeChangeApi ?: return false
        holder.isVisible = true
        holder.translationY = 0f
        selector.requestFocus()
        selector.post {
            if (!selector.hasFocus()) {
                holder.isVisible = true
                holder.translationY = 0f
                selector.requestFocus()
            }
        }
        return true
    }
}
