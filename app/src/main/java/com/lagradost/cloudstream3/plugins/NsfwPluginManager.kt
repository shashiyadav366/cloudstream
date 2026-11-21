package com.lagradost.cloudstream3.plugins

import android.app.Activity
import android.content.Context
import android.widget.Toast
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.PROVIDER_STATUS_DOWN
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.plugins.PluginManager.getPluginPath
import com.lagradost.cloudstream3.plugins.RepositoryManager.PREBUILT_REPOSITORIES
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Installs and removes every NSFW (18+) extension published by the configured repositories.
 *
 * One shared switch controls this behavior from Settings, global Search and first-time Setup.
 * Enabling it installs all available 18+ extensions; disabling it removes them again so a normal
 * search never touches 18+ content. A manual [NsfwPluginStore] mark always wins over the
 * repository's own 18+ metadata.
 */
object NsfwPluginManager {

    /** Serializes install/remove so a second tap can never run two operations at once. */
    private val operationLock = Mutex()

    /** The same preference is shown by Settings and mirrored by the Search/Setup 18+ controls. */
    fun isNsfwModeEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(context.getString(R.string.enable_nsfw_on_providers_key), false)

    /**
     * Single entry point for every 18+ switch in the app. Writes the shared preference, updates
     * the current provider session, and installs or removes all marked 18+ extensions.
     */
    fun setNsfwMode(activity: Activity, enabled: Boolean, onFinished: (Int) -> Unit = {}) {
        PreferenceManager.getDefaultSharedPreferences(activity)
            .edit()
            .putBoolean(activity.getString(R.string.enable_nsfw_on_providers_key), enabled)
            .apply()
        MainAPI.settingsForProvider.enableAdult = enabled

        if (enabled) installAll(activity, onFinished) else uninstallAll(activity, onFinished)
    }

    /** All 18+ extensions available from the user's repositories and the prebuilt ones. */
    suspend fun getAvailableNsfwPlugins(): List<PluginWrapper> {
        val repositories = (RepositoryManager.getRepositories() + PREBUILT_REPOSITORIES)
            .distinctBy { it.url }
            .toList()

        return repositories.amap { repository ->
            RepositoryManager.getRepoPlugins(repository)?.toList() ?: emptyList()
        }.flatten()
            .filter { wrapper ->
                wrapper.plugin.url.isNotBlank() &&
                        NsfwPluginStore.isNsfwPlugin(
                            internalName = wrapper.plugin.internalName,
                            pluginUrl = wrapper.plugin.url,
                            repositoryTypes = wrapper.plugin.tvTypes,
                        )
            }
            .distinctBy { it.plugin.url }
    }

    /**
     * Downloads and loads every 18+ extension that is not installed yet.
     * [onFinished] is called on the main thread with the amount of newly installed extensions.
     */
    fun installAll(activity: Activity, onFinished: (Int) -> Unit) = ioSafe {
        operationLock.withLock {
            val nsfwPlugins = getAvailableNsfwPlugins()

            if (nsfwPlugins.isEmpty()) {
                main {
                    showToast(R.string.nsfw_no_extensions_found, Toast.LENGTH_SHORT)
                    onFinished(0)
                }
                return@withLock
            }

            val toInstall = nsfwPlugins.filter { wrapper ->
                !PluginManager.isPluginIgnored(wrapper.plugin.internalName, wrapper.plugin.url) &&
                        !getPluginPath(
                            activity,
                            wrapper.plugin.internalName,
                            wrapper.repositoryData.url
                        ).exists()
            }

            if (toInstall.isEmpty()) {
                main { onFinished(0) }
                return@withLock
            }

            main {
                showToast(
                    txt(
                        R.string.nsfw_install_start_format,
                        toInstall.size,
                        txt(if (toInstall.size == 1) R.string.plugin_singular else R.string.plugin)
                    ),
                    Toast.LENGTH_SHORT
                )
            }

            val installed = toInstall.amap { wrapper ->
                PluginManager.downloadPlugin(
                    activity,
                    wrapper.plugin.url,
                    wrapper.plugin.fileHash,
                    wrapper.plugin.internalName,
                    wrapper.repositoryData.url,
                    wrapper.plugin.status != PROVIDER_STATUS_DOWN
                )
            }.count { it }

            main {
                if (installed > 0) {
                    afterPluginsLoadedEvent.invoke(false)
                }
                if (installed == toInstall.size) {
                    showToast(
                        txt(
                            R.string.nsfw_install_finish_format,
                            installed,
                            txt(
                                if (installed == 1) R.string.plugin_singular else R.string.plugin
                            )
                        ),
                        Toast.LENGTH_SHORT
                    )
                } else {
                    showToast(
                        txt(
                            R.string.nsfw_install_partial_format,
                            installed,
                            toInstall.size,
                            txt(if (toInstall.size == 1) R.string.plugin_singular else R.string.plugin)
                        ),
                        Toast.LENGTH_SHORT
                    )
                }
                onFinished(installed)
            }
        }
    }

    /**
     * Deletes every installed 18+ extension.
     * [onFinished] is called on the main thread with the amount of removed extensions.
     */
    fun uninstallAll(activity: Activity, onFinished: (Int) -> Unit) = ioSafe {
        operationLock.withLock {
            val files = mutableSetOf<File>()
            val installedOverrides = NsfwPluginStore.getInstalledOverrides()

            // Providers currently loaded in this session (works offline). A manual 18+ mark
            // wins here, so a manually unmarked provider is kept and a manually marked one
            // is removed even when its repository metadata says otherwise.
            apis.filter { api -> api.isNsfw(installedOverrides) }
                .forEach { api ->
                    api.sourcePlugin?.let { source -> files.add(File(source)) }
                }

            // Explicitly marked installed plugins, including plugins with no repository entry.
            NsfwPluginStore.getNsfwInstalledFiles(installedOverrides)
                .mapTo(files) { File(it) }

            // Installed extensions that exist on disk but failed to load, matched by internal name.
            val nsfwInternalNames = getAvailableNsfwPlugins()
                .mapTo(mutableSetOf()) { it.plugin.internalName }
            if (nsfwInternalNames.isNotEmpty()) {
                PluginManager.getPluginsOnline()
                    .filter { it.internalName in nsfwInternalNames }
                    .forEach { data ->
                        val file = File(data.filePath)
                        if (file.exists()) files.add(file)
                    }
            }

            val toRemove = files.filter { it.exists() }
            if (toRemove.isEmpty()) {
                main { onFinished(0) }
                return@withLock
            }

            main {
                showToast(
                    txt(
                        R.string.nsfw_uninstall_start_format,
                        toRemove.size,
                        txt(if (toRemove.size == 1) R.string.plugin_singular else R.string.plugin)
                    ),
                    Toast.LENGTH_SHORT
                )
            }

            val removed = toRemove.amap { file ->
                PluginManager.deletePlugin(file)
            }.count { it }

            main {
                if (removed > 0) {
                    afterPluginsLoadedEvent.invoke(false)
                }
                if (removed == toRemove.size) {
                    showToast(
                        txt(
                            R.string.nsfw_uninstall_finish_format,
                            removed,
                            txt(
                                if (removed == 1) R.string.plugin_singular else R.string.plugin
                            )
                        ),
                        Toast.LENGTH_SHORT
                    )
                } else {
                    showToast(
                        txt(
                            R.string.nsfw_uninstall_partial_format,
                            removed,
                            toRemove.size,
                            txt(if (toRemove.size == 1) R.string.plugin_singular else R.string.plugin)
                        ),
                        Toast.LENGTH_SHORT
                    )
                }
                onFinished(removed)
            }
        }
    }
}
