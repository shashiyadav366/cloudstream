package com.lagradost.cloudstream3.ui.setup

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.navigation.fragment.findNavController
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.MainActivity.Companion.afterRepositoryLoadedEvent
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.FragmentSetupExtensionsBinding
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.plugins.NsfwPluginManager
import com.lagradost.cloudstream3.plugins.NsfwPluginStore
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginWrapper
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.settings.extensions.PluginsViewModel
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding

class SetupFragmentExtensions : BaseFragment<FragmentSetupExtensionsBinding>(
    BaseFragment.BindingCreator.Inflate(FragmentSetupExtensionsBinding::inflate)
) {
    companion object {
        const val SETUP_EXTENSION_BUNDLE_IS_SETUP = "isSetup"

        /**
         * If false then this is treated a singular screen with a done button
         * */
        fun newInstance(isSetup: Boolean): Bundle {
            return Bundle().apply {
                putBoolean(SETUP_EXTENSION_BUNDLE_IS_SETUP, isSetup)
            }
        }
    }

    private val selectedPluginKeys = mutableSetOf<String>()
    private val knownPluginKeys = mutableSetOf<String>()

    private val pluginAdapter = SetupPluginAdapter { item, selected ->
        if (selected) selectedPluginKeys.add(item.key) else selectedPluginKeys.remove(item.key)
        updateSelectionLabel()
    }

    override fun onResume() {
        super.onResume()
        afterRepositoryLoadedEvent += ::setPlugins
    }

    override fun onStop() {
        super.onStop()
        afterRepositoryLoadedEvent -= ::setPlugins
    }

    override fun fixLayout(view: View) {
        fixSystemBarsPadding(view)
    }

    private fun pluginKey(wrapper: PluginWrapper): String =
        wrapper.plugin.url + "|" + wrapper.plugin.internalName

    private fun updateNsfwButton() {
        val enabled = context?.let { NsfwPluginManager.isNsfwModeEnabled(it) } ?: false
        binding?.nsfwBtt?.setText(
            if (enabled) R.string.setup_adult_extensions_on
            else R.string.setup_adult_extensions_off
        )
    }

    private fun updateSelectionLabel() {
        val count = pluginAdapter.currentItems().count { it.isSelected }
        binding?.selectionInfo?.text = getString(R.string.setup_extensions_selected_count, count)
    }

    private fun setPlugins(@Suppress("UNUSED_PARAMETER") success: Boolean = true) {
        ioSafe {
            val context = context ?: return@ioSafe
            val nsfwEnabled = NsfwPluginManager.isNsfwModeEnabled(context)

            val items = PluginsViewModel.getAvailablePlugins()
                .filter { wrapper ->
                    // Plugins the user blocked/ignored must never reappear in setup.
                    !PluginManager.isPluginIgnored(wrapper.plugin.internalName, wrapper.plugin.url)
                }
                .mapNotNull { wrapper ->
                    val isNsfw = NsfwPluginStore.isNsfwPlugin(
                        internalName = wrapper.plugin.internalName,
                        pluginUrl = wrapper.plugin.url,
                        repositoryTypes = wrapper.plugin.tvTypes,
                    )
                    // 18+ sites stay out of setup until the shared NSFW switch turns them on.
                    if (isNsfw && !nsfwEnabled) return@mapNotNull null

                    SetupPluginItem(
                        wrapper = wrapper,
                        key = pluginKey(wrapper),
                        name = wrapper.plugin.name.removeSuffix("Provider"),
                        isNsfw = isNsfw,
                        isSelected = false,
                    )
                }

            main {
                items.forEach { item ->
                    // Newly discovered sites start selected. Once the user has changed a
                    // checkbox that choice is kept across reloads and NSFW toggles.
                    if (knownPluginKeys.add(item.key)) selectedPluginKeys.add(item.key)
                    item.isSelected = item.key in selectedPluginKeys
                }
                // Only offer "Add extensions" on a truly fresh setup. If extensions are already
                // installed, skip that prompt and keep the normal setup controls.
                val hasInstalledExtensions = PluginManager.getPluginsOnline().isNotEmpty() ||
                        PluginManager.getPluginsLocal().isNotEmpty()
                binding?.blankRepoScreen?.isVisible = items.isEmpty() && !hasInstalledExtensions
                binding?.repoRecyclerView?.isVisible = items.isNotEmpty()
                // With no plugins available there is nothing to select or filter by 18+, so
                // hide both buttons until repositories actually provide extensions.
                binding?.nsfwBtt?.isVisible = items.isNotEmpty()
                binding?.installSelectedBtt?.isVisible = items.isNotEmpty()
                pluginAdapter.submitList(items)
                updateNsfwButton()
                updateSelectionLabel()
            }
        }
    }

    override fun onBindingCreated(binding: FragmentSetupExtensionsBinding) {
        val isSetup = arguments?.getBoolean(SETUP_EXTENSION_BUNDLE_IS_SETUP) ?: false

        safe {
            binding.repoRecyclerView.adapter = pluginAdapter
            setPlugins()
            binding.apply {
                if (!isSetup) {
                    nextBtt.setText(R.string.setup_done)
                }
                prevBtt.isVisible = false

                installSelectedBtt.setOnClickListener {
                    val selected = pluginAdapter.currentItems()
                        .filter { it.isSelected }
                        .map { it.wrapper }
                    PluginsViewModel.downloadSelected(activity, selected)
                }

                addExtensionsBtt.setOnClickListener {
                    findNavController().navigate(R.id.navigation_settings_extensions)
                }

                nsfwBtt.setOnClickListener {
                    val host = activity ?: return@setOnClickListener
                    val enabled = !NsfwPluginManager.isNsfwModeEnabled(host)
                    NsfwPluginManager.setNsfwMode(host, enabled) {
                        setPlugins()
                    }
                    updateNsfwButton()
                }

                nextBtt.setOnClickListener {
                    // Continue setup
                    if (isSetup)
                        if (
                        // If any available languages
                            apis.distinctBy { it.lang }.size > 1
                        ) {
                            findNavController().navigate(R.id.action_navigation_setup_extensions_to_navigation_setup_provider_languages)
                        } else {
                            findNavController().navigate(R.id.action_navigation_setup_extensions_to_navigation_setup_media)
                        }
                    else
                        findNavController().navigate(R.id.navigation_home)
                }
            }
        }
    }
}
