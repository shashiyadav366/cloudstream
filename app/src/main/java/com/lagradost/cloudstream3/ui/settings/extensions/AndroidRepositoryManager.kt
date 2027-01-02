package com.lagradost.cloudstream3.ui.settings.extensions

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.cmap
import com.lagradost.cloudstream3.plugins.PLUGIN_VERSION_NOT_SET
import com.lagradost.cloudstream3.plugins.NsfwPluginStore
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginManager.deletePlugin
import com.lagradost.cloudstream3.plugins.PluginManager.getPluginPath
import com.lagradost.cloudstream3.plugins.PluginManager.getPluginSanitizedFileName
import com.lagradost.cloudstream3.plugins.PluginManager.unloadPlugin
import com.lagradost.cloudstream3.plugins.RepositoryManager.ONLINE_PLUGINS_FOLDER
import com.lagradost.cloudstream3.plugins.RepositoryManager.getRepositoryAuthor
import com.lagradost.cloudstream3.plugins.RepositoryManager.PREBUILT_REPOSITORIES
import com.lagradost.cloudstream3.plugins.RepositoryManager.addRepository
import com.lagradost.cloudstream3.plugins.RepositoryManager.convertRawGitUrl
import com.lagradost.cloudstream3.plugins.RepositoryManager.parseRepoUrl
import com.lagradost.cloudstream3.plugins.RepositoryManager.removeRepository
import com.lagradost.cloudstream3.plugins.SitePlugin
import com.lagradost.cloudstream3.ui.settings.ApkUpdater
import com.lagradost.cloudstream3.ui.settings.ApkUpdater.isFileDigest
import com.lagradost.cloudstream4.viewmodels.DigestPair
import com.lagradost.cloudstream4.viewmodels.Plugin
import com.lagradost.cloudstream4.viewmodels.PluginDownloadSource
import com.lagradost.cloudstream4.viewmodels.PluginInfo
import com.lagradost.cloudstream4.viewmodels.PluginStatus
import com.lagradost.cloudstream4.viewmodels.RepositoryInfo
import com.lagradost.cloudstream4.viewmodels.RepositoryManager
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

@InternalAPI
object AndroidRepositoryManager : RepositoryManager {
    fun RepositoryInfo.toData() =
        RepositoryData(
            name = name,
            url = url,
            iconUrl = iconUrl,
            description = description
        )

    fun RepositoryData.toInfo() =
        RepositoryInfo(
            name = name,
            url = url,
            iconUrl = iconUrl,
            description = description
        )

    override fun getRepositories(): List<RepositoryInfo> {
        return ((getKey<Array<RepositoryData>>(REPOSITORIES_KEY)
            ?: emptyArray()) + PREBUILT_REPOSITORIES).map { info ->
            info.toInfo()
        }
    }

    override suspend fun getPlugins(
        repository: RepositoryInfo,
        repositoryUuid: Uuid
    ): Pair<RepositoryInfo, List<Plugin>> =
        withContext(Dispatchers.IO) {
            val activity =
                CommonActivity.activity ?: throw ErrorLoadingException("No activity found")

            val url = parseRepoUrl(repository.url)
            if (url.isNullOrBlank()) {
                throw ErrorLoadingException(activity.getString(R.string.error_invalid_url))
            }

            try {
            val parsedRepository = app.get(
                url = convertRawGitUrl(url),
                cacheTime = 15,
                cacheUnit = TimeUnit.MINUTES
            ).parsed<com.lagradost.cloudstream3.plugins.Repository>()

            /**
             * No sane repository should be able to DDoS the app when navigating to settings, so
             * we limit this to a maximum of 10
             *
             * Note that this list is on all verified repos = 1, as pluginLists is a list of lists
             * */
            require(parsedRepository.pluginLists.size <= 10)

            /** Add this as a new repository -> replaces the old data with new icon,name and description */
            addRepository(
                RepositoryData(
                    iconUrl = parsedRepository.iconUrl,
                    url = url,
                    name = parsedRepository.name,
                    description = parsedRepository.description
                )
            )

            val plugins = parsedRepository.pluginLists.cmap { url ->
                /** This should really be a list of size ~ 1 */
                app.get(
                    url = convertRawGitUrl(url),
                    cacheTime = 15,
                    cacheUnit = TimeUnit.MINUTES
                ).parsed<Array<SitePlugin>>()
            }.flatMap { plugins ->
                plugins.map { plugin ->
                    // The computed path alone is not reliable: it changes when the
                    // repository renames the plugin or the repository url string
                    // changed since install. Fall back to the installed registry.
                    val installedPath = PluginManager.getInstalledPluginPath(
                        context = activity,
                        internalName = plugin.internalName,
                        repositoryUrl = url,
                        pluginUrl = plugin.url
                    )
                    val language = plugin.language?.trim()
                    // Repository metadata stays authoritative unless the user manually marked
                    // this plugin, in which case the manual mark wins.
                    val repositoryTypes = plugin.tvTypes
                        ?.mapNotNull { runCatching { TvType.valueOf(it) }.getOrNull() }
                        ?: emptyList()
                    Plugin(
                        info = PluginInfo(
                            name = plugin.name,
                            status = plugin.status,
                            internalName = plugin.internalName,
                            version = plugin.version,
                            tvTypes = NsfwPluginStore.applyOverride(
                                internalName = plugin.internalName,
                                pluginUrl = plugin.url,
                                repositoryTypes = repositoryTypes,
                            ).toPersistentList(),
                            authors = plugin.authors.toPersistentList(),
                            iconUrl = plugin.iconUrl,
                            language = if (language.isNullOrBlank()) {
                                null
                            } else {
                                language
                            },
                            description = plugin.description,
                            repositoryUrl = plugin.repositoryUrl,
                            ignored = PluginManager.isPluginIgnored(plugin.internalName, plugin.url)
                        ),
                        source = PluginDownloadSource(
                            size = plugin.fileSize,
                            repositoryUrl = url,
                            pluginUrl = plugin.url,
                            internalName = plugin.internalName,
                            digest = DigestPair.parse(plugin.fileHash)
                        ),
                        status = PluginStatus.Idle,
                        downloadLocation = installedPath?.absolutePath,
                        repository = repositoryUuid,
                    )
                }
            }

            val info = RepositoryInfo(
                iconUrl = parsedRepository.iconUrl,
                url = url,
                name = parsedRepository.name,
                description = parsedRepository.description,
            )
            info to plugins
            } catch (t: CancellationException) {
                throw t
            } catch (t: Exception) {
                // The repository could not be fetched (e.g. its repo.json now
                // returns 404). Already-installed plugins of this repository
                // must stay visible instead of vanishing from the list until
                // they are uninstalled and installed again.
                val installedPlugins = installedPluginsForRepository(
                    context = activity,
                    repositoryUrl = url,
                    repositoryUuid = repositoryUuid
                )
                if (installedPlugins.isEmpty()) throw t
                repository to installedPlugins
            }
        }

    /**
     * Plugins installed from [repositoryUrl], synthesized from the installed
     * registry. Used when the remote repository cannot be fetched.
     */
    private fun installedPluginsForRepository(
        context: android.content.Context,
        repositoryUrl: String,
        repositoryUuid: Uuid,
    ): List<Plugin> {
        val repoFolder = File(context.filesDir, ONLINE_PLUGINS_FOLDER)
            .resolve(getPluginSanitizedFileName(repositoryUrl))
        return PluginManager.getPluginsOnline()
            .filter { data ->
                File(data.filePath).parentFile == repoFolder && File(data.filePath).exists()
            }
            .map { data ->
                Plugin(
                    info = PluginInfo(
                        name = data.internalName,
                        internalName = data.internalName,
                        version = data.version,
                        tvTypes = NsfwPluginStore.applyOverride(
                            internalName = data.internalName,
                            pluginUrl = data.url,
                            repositoryTypes = emptyList(),
                        ).toPersistentList(),
                        authors = listOfNotNull(getRepositoryAuthor(repositoryUrl)).toPersistentList(),
                        status = 1,
                        iconUrl = null,
                        language = null,
                        description = null,
                        repositoryUrl = repositoryUrl,
                        ignored = PluginManager.isPluginIgnored(data.internalName, data.url),
                    ),
                    source = data.url?.let { pluginUrl ->
                        PluginDownloadSource(
                            size = File(data.filePath).length(),
                            repositoryUrl = repositoryUrl,
                            pluginUrl = pluginUrl,
                            internalName = data.internalName,
                            digest = null,
                        )
                    },
                    status = PluginStatus.Idle,
                    downloadLocation = data.filePath,
                    repository = repositoryUuid,
                )
            }
    }

    override suspend fun downloadPlugin(
        source: PluginDownloadSource,
        downloadProgress: (Long, Long?) -> Unit
    ): String = withContext(Dispatchers.IO) {
        // Blocked plugins are on the skip list: never download or load them, no matter which
        // UI path asked for it (single install, batch install or update).
        if (PluginManager.isPluginIgnored(source.internalName, source.pluginUrl)) {
            throw ErrorLoadingException("Plugin ${source.internalName} is blocked")
        }

        val context = CommonActivity.activity ?: throw ErrorLoadingException("No activity found")
        val file = getPluginPath(
            context = context,
            internalName = source.internalName,
            repositoryUrl = source.repositoryUrl
        )

        /**
         * Before we do anything that needs a network connection,
         * we actually check if we need to update it
         *
         * Because if the file digest is correct, then why do we need to do a network connection?
         * */
        if (isFileDigest(file, source.digest)) {
            return@withContext file.absolutePath
        }

        val tempFile = File.createTempFile(file.name, ".tmp", context.cacheDir)

        tempFile.outputStream().use { writeStream ->
            app.get(convertRawGitUrl(source.pluginUrl)).body.use { body ->
                val readStream = body.byteStream()
                ApkUpdater.transfer(
                    writeStream = writeStream,
                    readStream = readStream,
                    length = source.size,
                    downloadProgress = downloadProgress,
                    digest = source.digest
                )
            }
        }

        // Always load the plugin
        unloadPlugin(file.absolutePath)

        file.delete() // delete if we somehow already have this downloaded?
        file.parentFile?.mkdirs() // make the directories as Files.move needs this to work

        try {
            Files.move(
                tempFile.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tempFile.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }

        val result = PluginManager.loadPlugin(
            context = context,
            file = file,
            data = PluginData(
                internalName = source.internalName,
                url = source.pluginUrl,
                isOnline = true,
                filePath = file.absolutePath,
                version = PLUGIN_VERSION_NOT_SET
            )
        )
        if (!result) {
            throw ErrorLoadingException("Unable to load plugin ${source.internalName}")
        }

        return@withContext file.absolutePath
    }

    override fun getLocalPlugins(localUuid: Uuid): List<Plugin> {
        val plugins = PluginManager.getPluginsLocal()
        return plugins.map { plugin ->
            Plugin(
                info = PluginInfo(
                    name = plugin.internalName,
                    internalName = plugin.internalName,
                    version = plugin.version,
                    tvTypes = NsfwPluginStore.applyOverride(
                        internalName = plugin.internalName,
                        pluginUrl = null,
                        repositoryTypes = emptyList(),
                    ).toPersistentList(),
                    authors = listOfNotNull(getRepositoryAuthor(plugin.url)).toPersistentList(),
                    status = 1,
                    iconUrl = null,
                    language = null,
                    description = null,
                    repositoryUrl = null
                ),
                source = null,
                status = PluginStatus.Idle,
                downloadLocation = plugin.filePath,
                repository = localUuid,
            )
        }
    }

    override suspend fun deletePlugin(location: String) {
        deletePlugin(File(location))
    }

    override suspend fun ignorePlugin(
        internalName: String,
        pluginUrl: String?,
        location: String?,
    ): Boolean = withContext(Dispatchers.IO) {
        PluginManager.ignorePluginAndUninstall(
            internalName,
            pluginUrl,
            location?.let { File(it) }
        )
    }

    override fun unignorePlugin(internalName: String, pluginUrl: String?) {
        PluginManager.unignorePlugin(internalName, pluginUrl)
    }

    override fun isPluginIgnored(internalName: String, pluginUrl: String?): Boolean {
        return PluginManager.isPluginIgnored(internalName, pluginUrl)
    }

    override fun setPluginNsfw(internalName: String, pluginUrl: String?, isNsfw: Boolean) {
        NsfwPluginStore.setOverride(internalName, pluginUrl, isNsfw)
    }

    override suspend fun deleteRepository(repository: RepositoryInfo) {
        val context = CommonActivity.activity ?: throw ErrorLoadingException("No activity found")
        removeRepository(
            context,
            repository.toData()
        )
    }

    override suspend fun updateRepositoryInfo(repository: RepositoryInfo) {
        addRepository(
            repository.toData()
        )
    }
}