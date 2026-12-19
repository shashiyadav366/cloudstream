package com.lagradost.cloudstream3.plugins

import android.app.Activity
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.PROVIDER_STATUS_DOWN
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.plugins.RepositoryManager.PREBUILT_REPOSITORIES
import com.lagradost.cloudstream3.ui.settings.extensions.PluginsViewModel
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.txt
import java.io.File

/**
 * Plugin update helper used by the existing Automatic plugin updates setting.
 *
 * Only plugins whose repository version is newer are downloaded again. Replacements are
 * downloaded to a temp file and swapped in atomically by the download path, so the old
 * file and registry entry survive until the new copy is in place; provider/search caches
 * are then forced to rebuild so a TV does not keep using a stale provider. Plugins that
 * are already current are left untouched.
 */
object PluginHardRefresh {

    private suspend fun fetchFreshPlugins(): List<PluginWrapper> {
        val repositories = (RepositoryManager.getRepositories() + PREBUILT_REPOSITORIES)
            .distinctBy { it.url }

        return repositories.amap { repository ->
            RepositoryManager.getRepoPlugins(repository, cacheMinutes = 0).orEmpty()
        }.flatten()
            .filter { it.plugin.url.isNotBlank() }
            .distinctBy { it.plugin.url + it.plugin.internalName }
    }

    private fun deleteOatCache(activity: Activity, repositoryUrl: String) {
        val repoFolder = PluginManager.getPluginPath(activity, "oat", repositoryUrl).parentFile
            ?: return
        runCatching { File(repoFolder, "oat").deleteRecursively() }
    }

    /**
     * Checks fresh repository data and hard-refreshes only outdated plugins.
     * Returns true when a refresh was done.
     */
    suspend fun runIfNeeded(activity: Activity, showToasts: Boolean = false): Boolean {
        val installed = PluginManager.getPluginsOnline()
        if (installed.isEmpty()) return false

        val freshPlugins = fetchFreshPlugins()
        val installedByKey = installed.associateBy { it.internalName to it.url }

        val outdated = freshPlugins.mapNotNull { wrapper ->
            val local = installedByKey[wrapper.plugin.internalName to wrapper.plugin.url]
                ?: return@mapNotNull null
            val shouldUpdate = wrapper.plugin.version == PLUGIN_VERSION_ALWAYS_UPDATE ||
                    wrapper.plugin.version > local.version
            if (shouldUpdate) wrapper to local else null
        }
        if (outdated.isEmpty()) return false

        if (showToasts) {
            main { showToast(R.string.hard_refresh_plugins_start, Toast.LENGTH_LONG) }
        }

        // Only the generated dex caches are removed up front. The plugin files and
        // registry entries stay until their replacement has actually downloaded:
        // deleting them first meant any failed startup download (offline, repo
        // hiccup, hash mismatch) permanently removed the provider until the user
        // manually reinstalled it. downloadPlugin() swaps the file atomically and
        // reloads it, and leaves the old copy untouched when the download fails.
        outdated.map { (wrapper, _) -> wrapper.repositoryData.url }
            .distinct()
            .forEach { repositoryUrl -> deleteOatCache(activity, repositoryUrl) }

        PluginsViewModel.clearRepositoryCache()

        val toInstall = outdated.map { (wrapper, _) -> wrapper }
            .filter { wrapper ->
                !PluginManager.isPluginIgnored(wrapper.plugin.internalName, wrapper.plugin.url)
            }

        // Remotely disabled plugins are downloaded but not loaded; drop their
        // currently loaded copy so they disappear for this session as before.
        toInstall.filter { it.plugin.status == PROVIDER_STATUS_DOWN }
            .forEach { wrapper ->
                val local = installedByKey[wrapper.plugin.internalName to wrapper.plugin.url]
                    ?: return@forEach
                PluginManager.unloadPlugin(local.filePath)
            }

        if (showToasts) {
            main {
                showToast(
                    txt(
                        R.string.hard_refresh_plugins_install_format,
                        toInstall.size,
                        txt(R.string.plugin)
                    ),
                    Toast.LENGTH_SHORT
                )
            }
        }

        val results = toInstall.amap { wrapper ->
            PluginManager.downloadPlugin(
                activity,
                wrapper.plugin.url,
                wrapper.plugin.fileHash,
                wrapper.plugin.internalName,
                wrapper.repositoryData.url,
                wrapper.plugin.status != PROVIDER_STATUS_DOWN
            )
        }

        // Force provider lists and search/home caches to rebuild with the fresh plugins.
        main { afterPluginsLoadedEvent.invoke(true) }

        if (showToasts) {
            val installedCount = results.count { it }
            main {
                showToast(
                    txt(R.string.hard_refresh_plugins_done_format, installedCount, toInstall.size),
                    Toast.LENGTH_LONG
                )
            }
        }
        return true
    }

    /**
     * Explicit full clean refresh from the manual Update Plugins action.
     */
    suspend fun run(activity: Activity, showToasts: Boolean = true) {
        if (showToasts) {
            main { showToast(R.string.hard_refresh_plugins_start, Toast.LENGTH_LONG) }
        }

        val freshPlugins = fetchFreshPlugins()
        val previouslyInstalled = PluginManager.getPluginsOnline().toList()
        val installedKeys = previouslyInstalled
            .map { it.internalName to it.url }
            .toSet()

        // Dex caches are cleared up front; plugin files are only replaced once their
        // fresh copy has downloaded (see runIfNeeded), so a failed refresh cannot
        // wipe out every installed provider.
        PluginManager.deleteAllOatFiles(activity)
        PluginsViewModel.clearRepositoryCache()

        val toInstall = freshPlugins.filter { wrapper ->
            wrapper.plugin.internalName to wrapper.plugin.url in installedKeys &&
                    !PluginManager.isPluginIgnored(wrapper.plugin.internalName, wrapper.plugin.url)
        }

        // Remotely disabled plugins are downloaded but not loaded; drop their
        // currently loaded copy so they disappear for this session as before.
        val previouslyByKey = previouslyInstalled.associateBy { it.internalName to it.url }
        toInstall.filter { it.plugin.status == PROVIDER_STATUS_DOWN }
            .forEach { wrapper ->
                previouslyByKey[wrapper.plugin.internalName to wrapper.plugin.url]
                    ?.let { PluginManager.unloadPlugin(it.filePath) }
            }

        val results = toInstall.amap { wrapper ->
            PluginManager.downloadPlugin(
                activity,
                wrapper.plugin.url,
                wrapper.plugin.fileHash,
                wrapper.plugin.internalName,
                wrapper.repositoryData.url,
                wrapper.plugin.status != PROVIDER_STATUS_DOWN
            )
        }

        // Everything installed before that is not being (re)installed above — no
        // longer published by any repository, or blocked — is now removed for real.
        // This still only happens after the replacements above have been attempted,
        // and a plugin whose download failed keeps its old working copy.
        val reinstalledKeys: Set<Pair<String, String?>> = toInstall
            .map { it.plugin.internalName to it.plugin.url }
            .toSet()
        previouslyInstalled
            .filter { (it.internalName to it.url) !in reinstalledKeys }
            .forEach { data -> PluginManager.hardDeletePlugin(data) }

        main { afterPluginsLoadedEvent.invoke(true) }

        if (showToasts) {
            val installedCount = results.count { it }
            main {
                showToast(
                    txt(R.string.hard_refresh_plugins_done_format, installedCount, toInstall.size),
                    Toast.LENGTH_LONG
                )
            }
        }
    }
}
