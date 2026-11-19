package com.lagradost.cloudstream3.plugins

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType

/**
 * User-managed 18+ marks for extensions.
 *
 * Repositories do not always publish the NSFW type for their plugins, and some publish it for
 * plugins that are not actually 18+. This store lets the user correct both cases without touching
 * the repository. An entry can be:
 *
 *  - `true`  -> always 18+, even when the repository forgot the NSFW type
 *  - `false` -> never 18+, fixing an incorrect 18+ marker
 *  - absent  -> use the repository metadata as before
 *
 * Keys are scoped by plugin url and internal name, the same way the ignore list works, so two
 * repositories can publish plugins with the same internal name without mixing their marks up.
 * Local plugins have no download url and are keyed by internal name only.
 *
 * Stored through the regular [setKey] path, so the list is included in backups and restored on
 * import, exactly like the ignore list.
 *
 * NOTE: the key deliberately avoids the substring "PLUGINS_KEY" because [BackupUtils] filters
 * non-transferable keys by substring match.
 */
const val NSFW_PLUGIN_OVERRIDES_KEY = "NSFW_EXTENSION_OVERRIDES"

object NsfwPluginStore {
    private const val SEPARATOR = "|"

    /** Raw manual marks, `true` = 18+, `false` = explicitly not 18+. */
    fun getOverrides(): Map<String, Boolean> {
        return getKey<Map<String, Boolean>>(NSFW_PLUGIN_OVERRIDES_KEY) ?: emptyMap()
    }

    private fun pluginKey(internalName: String, pluginUrl: String?): String {
        return if (pluginUrl.isNullOrBlank() || !pluginUrl.startsWith("http")) {
            internalName
        } else {
            "$pluginUrl$SEPARATOR$internalName"
        }
    }

    /** The user's mark for this plugin, or null when the repository metadata should be used. */
    fun getOverride(internalName: String, pluginUrl: String?): Boolean? {
        return getOverrides()[pluginKey(internalName, pluginUrl)]
    }

    /** Stores a manual mark. Pass false to force a plugin to be treated as non-18+. */
    fun setOverride(internalName: String, pluginUrl: String?, isNsfw: Boolean) {
        val overrides = getOverrides().toMutableMap()
        overrides[pluginKey(internalName, pluginUrl)] = isNsfw
        setKey(NSFW_PLUGIN_OVERRIDES_KEY, overrides)
    }

    /** Removes the manual mark and falls back to the repository metadata. */
    fun clearOverride(internalName: String, pluginUrl: String?) {
        val overrides = getOverrides().toMutableMap()
        overrides.remove(pluginKey(internalName, pluginUrl))
        setKey(NSFW_PLUGIN_OVERRIDES_KEY, overrides)
    }

    /** Applies a manual mark on top of the repository type list. */
    fun applyOverride(
        internalName: String,
        pluginUrl: String?,
        repositoryTypes: List<TvType>,
    ): List<TvType> {
        return when (getOverride(internalName, pluginUrl)) {
            true -> if (repositoryTypes.contains(TvType.NSFW)) {
                repositoryTypes
            } else {
                repositoryTypes + TvType.NSFW
            }

            false -> repositoryTypes.filterNot { it == TvType.NSFW }
            null -> repositoryTypes
        }
    }

    /** Applies a manual mark to a string type list, as used by the legacy plugin lists. */
    fun applyStringOverride(
        internalName: String,
        pluginUrl: String?,
        repositoryTypes: Collection<String>,
    ): List<String> {
        val nsfwName = TvType.NSFW.name
        return when (getOverride(internalName, pluginUrl)) {
            true -> if (repositoryTypes.contains(nsfwName)) {
                repositoryTypes.toList()
            } else {
                repositoryTypes + nsfwName
            }

            false -> repositoryTypes.filterNot { it == nsfwName }
            null -> repositoryTypes.toList()
        }
    }

    /** Whether a repository plugin is 18+, taking a manual mark into account. */
    fun isNsfwPlugin(
        internalName: String,
        pluginUrl: String?,
        repositoryTypes: Collection<String>?,
    ): Boolean {
        return getOverride(internalName, pluginUrl)
            ?: (repositoryTypes?.contains(TvType.NSFW.name) == true)
    }

    /**
     * Manual marks for installed plugins, keyed by the loaded plugin file path. The map contains
     * both true and false entries so a false mark can also override the provider's own NSFW type.
     */
    fun getInstalledOverrides(): Map<String, Boolean> {
        val overrides = getOverrides()
        if (overrides.isEmpty()) return emptyMap()

        return buildMap {
            (PluginManager.getPluginsOnline() + PluginManager.getPluginsLocal()).forEach { data ->
                val mark = overrides[pluginKey(data.internalName, data.url)]
                if (mark != null) put(data.filePath, mark)
            }
        }
    }

    /** Installed plugin files that the user explicitly marked as 18+. */
    fun getNsfwInstalledFiles(
        overrides: Map<String, Boolean> = getInstalledOverrides(),
    ): Set<String> {
        return overrides.filterValues { it }.keys
    }

    /**
     * The provider types after applying the user's manual 18+ mark. A `false` mark removes the
     * NSFW type even when the plugin itself declares it, so the provider is treated as normal
     * content everywhere (search, home and provider filters).
     */
    fun effectiveTypes(
        api: MainAPI,
        installedOverrides: Map<String, Boolean> = getInstalledOverrides(),
    ): List<TvType> {
        val manual = api.sourcePlugin?.let { installedOverrides[it] } ?: return api.supportedTypes
        return if (manual) {
            if (api.supportedTypes.contains(TvType.NSFW)) {
                api.supportedTypes
            } else {
                api.supportedTypes + TvType.NSFW
            }
        } else {
            api.supportedTypes.filterNot { it == TvType.NSFW }
        }
    }
}

/** Whether this loaded provider is 18+, taking the user's manual mark into account. */
fun MainAPI.isNsfw(
    installedOverrides: Map<String, Boolean> = NsfwPluginStore.getInstalledOverrides(),
): Boolean = NsfwPluginStore.effectiveTypes(this, installedOverrides).contains(TvType.NSFW)
