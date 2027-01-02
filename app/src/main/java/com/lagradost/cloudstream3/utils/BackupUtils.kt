package com.lagradost.cloudstream3.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.WorkerThread
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import androidx.preference.PreferenceManager
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.IGNORED_PLUGINS_KEY
import com.lagradost.cloudstream3.plugins.PLUGINS_KEY
import com.lagradost.cloudstream3.plugins.PLUGINS_KEY_LOCAL
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.providers.AniListApi.Companion.ANILIST_CACHED_LIST
import com.lagradost.cloudstream3.syncproviders.providers.MALApi.Companion.MAL_CACHED_LIST
import com.lagradost.cloudstream3.syncproviders.providers.KitsuApi.Companion.KITSU_CACHED_LIST
import com.lagradost.cloudstream3.ui.browser.BrowserRecentMedia
import com.lagradost.cloudstream3.ui.browser.BrowserRecentMediaStore
import com.lagradost.cloudstream3.ui.browser.BrowserSessionBackup
import com.lagradost.cloudstream3.ui.browser.BrowserVisit
import com.lagradost.cloudstream3.ui.browser.MediaSniffer
import com.lagradost.cloudstream3.ui.home.HomeCategorySettings
import com.lagradost.cloudstream3.ui.player.StreamLinkRenewal
import com.lagradost.cloudstream3.ui.home.ChildProviderSettings
import com.lagradost.cloudstream3.ui.home.CustomHomeSources
import com.lagradost.cloudstream3.ui.playlists.M3uPlaylist
import com.lagradost.cloudstream3.ui.playlists.M3uPlaylistSettings
import com.lagradost.cloudstream3.ui.settings.SettingsFragmentScreen.launchSafe
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DataStore.getDefaultSharedPrefs
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.utils.DataStore.removeKey
import com.lagradost.cloudstream3.utils.DataStore.setKey
import com.lagradost.cloudstream3.utils.UIHelper.checkWrite
import com.lagradost.cloudstream3.utils.UIHelper.requestRW
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.setupStream
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager.QUEUE_KEY
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_DOWNLOAD_INFO
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_RESUME_IN_QUEUE
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_RESUME_PACKAGES
import com.lagradost.safefile.MediaFileContentType
import com.lagradost.safefile.SafeFile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.internal.closeQuietly
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.PrintWriter
import java.lang.System.currentTimeMillis
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

object BackupUtils {

    const val BACKUP_DESTINATION_LOCAL = "local"
    const val BACKUP_DESTINATION_PATH_URL = "path_url"

    /**
     * One-shot flag set when a restore finishes. The activity is recreated right after a
     * restore, so the confirmation is consumed by the next MainActivity instead of being
     * tied to the activity that is about to be destroyed.
     */
    const val RESTORE_CONFIRMATION_KEY = "restore_confirmation_pending"

    fun getBackupDestination(context: Context): String? {
        return PreferenceManager.getDefaultSharedPreferences(context)
            .getString(context.getString(R.string.backup_destination_key), null)
    }

    fun getBackupUrl(context: Context): String? {
        return PreferenceManager.getDefaultSharedPreferences(context)
            .getString(context.getString(R.string.backup_url_key), null)
    }

    fun getBackupToken(context: Context): String? {
        return PreferenceManager.getDefaultSharedPreferences(context)
            .getString(context.getString(R.string.github_token_key), null)
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * No sensitive or breaking data in the backup
     */
    private val nonTransferableKeys = listOf(
        ANILIST_CACHED_LIST,
        MAL_CACHED_LIST,
        KITSU_CACHED_LIST,

        // Deletions are a local decision; they must not travel with a backup, otherwise the
        // same links would stay hidden on every device that restores it.
        BrowserRecentMediaStore.DELETED_KEY,

        // The plugins themselves are not backed up
        PLUGINS_KEY,
        PLUGINS_KEY_LOCAL,

        AccountManager.ACCOUNT_TOKEN,
        AccountManager.ACCOUNT_IDS,

        // TODO proper getter for string res keys to ensure that they are updated
        "biometric_key", // can lock down users if backup is shared on a incompatible device
        "nginx_user", // Nginx user key

        // The device identity belongs to one physical install. Restoring it on another device
        // would make two devices present the same id to the same account, which is a fraud
        // signal rather than a portability feature.
        "customlivestream_device_id",

        // Live account session material must never travel in a backup. A single-device plan
        // does not allow the same login to move to another device, and restoring the same token
        // (especially with the same device id) looks like account sharing or a cloned session.
        // Each install signs in once in the inbuilt browser and auto-renews its own session.
        "customlivestream_cookie_header",
        "customlivestream_cookie_url",
        "customlivestream_session_expiry",
        "customlivestream_last_refresh_at",
        // A guest session is device-local too. It must never travel in a backup or be restored
        // next to another install's account session.
        "customlivestream_guest_token",
        "customlivestream_guest_bootstrap_at",
        "browser_session_cookies",
        "browser_cookie_import_url",

        // No access rights after restore data from backup
        "download_path_key",
        "download_path_key_visual",
        "backup_path_key",
        "backup_dir_path_key",

        // GitHub token must not leave the device
        "github_token",

        // When sharing backup we do not want to transfer what is essentially the password
        // Note that this is deprecated, and can be removed after all tokens have expired
        "anilist_token",
        "anilist_user",
        "mal_user",
        "mal_token",
        "mal_refresh_token",
        "mal_unixtime",
        "open_subtitles_user",
        "subdl_user",
        "simkl_token",


        // Downloads can not be restored from backups.
        // The download path URI can not be transferred.
        // In the future we may potentially write metadata to files in the download directory
        // and make it possible to restore download folders using that metadata.
        DOWNLOAD_EPISODE_CACHE_BACKUP,
        DOWNLOAD_EPISODE_CACHE,
        
        // The download header cache is not backed up as a whole: it holds download metadata
        // and would grow with every title. The entries needed by Continue Watching are added
        // explicitly in getBackup, so only the cards the user actually watched travel with
        // a backup.

        // This may overwrite valid local data with invalid data
        KEY_DOWNLOAD_INFO,

        // Prevent backups from automatically starting downloads
        KEY_RESUME_IN_QUEUE,
        KEY_RESUME_PACKAGES,
        QUEUE_KEY,

        // Prevent automatic plugin download after restoring backup
        "auto_download_plugins_key2",

        // One-shot UI flag, must neither be backed up nor restored
        RESTORE_CONFIRMATION_KEY,

        // Restoring the app version used to fake a version change, which triggered an
        // automatic backup right after a restore. Backups are manual only now, but the
        // version should never be restored from another device.
        "VERSION_NAME",
    )

    /** false if key should not be contained in backup */
    private fun String.isTransferable(): Boolean {
        if (nonTransferableKeys.any { this.contains(it) }) return false
        // Cookie/token/session material is bound to this device and its login: Cloudflare
        // clearance cookies, extension session cookies and shared tokens must neither be
        // written into a (possibly shared) backup nor restored over a login that already
        // exists on this device. Login and cookie renewal happen only on-device. This also
        // neutralises older backups from either APK that still carry such keys.
        val lower = lowercase(Locale.ROOT)
        return !lower.contains("cookie") && !lower.contains("token") &&
            !lower.contains("session")
    }

    /**
     * Keys that are already transferable but are explicitly whitelisted because
     * losing them would change the home screen after a restore.
     */
    private val mustBackupKeys = setOf(IGNORED_PLUGINS_KEY)

    private var restoreFileSelector: ActivityResultLauncher<Array<String>>? = null

    // Kinda hack, but I couldn't think of a better way
    @Serializable
    data class BackupVars(
        @JsonProperty("_Bool") @SerialName("_Bool") val bool: Map<String, Boolean>?,
        @JsonProperty("_Int") @SerialName("_Int") val int: Map<String, Int>?,
        @JsonProperty("_String") @SerialName("_String") val string: Map<String, String>?,
        @JsonProperty("_Float") @SerialName("_Float") val float: Map<String, Float>?,
        @JsonProperty("_Long") @SerialName("_Long") val long: Map<String, Long>?,
        @JsonProperty("_StringSet") @SerialName("_StringSet") val stringSet: Map<String, Set<String>?>?,
    )

    @Serializable
    data class BackupFile(
        @JsonProperty("datastore") @SerialName("datastore") val datastore: BackupVars,
        @JsonProperty("settings") @SerialName("settings") val settings: BackupVars,
        // Child-provider checklists live in each plugin's own preference file,
        // not in the datastore/settings above. Keyed by preference file name.
        @JsonProperty("plugin_prefs") @SerialName("plugin_prefs")
        val pluginPrefs: Map<String, Map<String, Boolean>>? = null,
        // M3U playlists are stored as JSON in the M3U player plugin's own
        // preference file, so carry them as entries of their own. Nullable so
        // backups made before this field existed still restore.
        @JsonProperty("m3u_playlists") @SerialName("m3u_playlists")
        val m3uPlaylists: List<M3uPlaylist>? = null,
        // New-UI shared account/general settings live in the separate
        // "rebuild_preference" file (selectedApi, home toggles, pinned
        // providers, ...), which the sections above never covered. Nullable
        // so backups made before this field existed still restore.
        @JsonProperty("rebuild_prefs") @SerialName("rebuild_prefs")
        val rebuildPrefs: BackupVars? = null,
    )

    /** Keys of the cached card details that Continue Watching needs to show an entry. */
    private fun String.isHeaderCacheKey(): Boolean =
        startsWith("$DOWNLOAD_HEADER_CACHE/") || startsWith("$DOWNLOAD_HEADER_CACHE_BACKUP/")

    private const val BACKUP_LIST_LIMIT = 10

    private fun String.mentionsHotstar(): Boolean = contains("hotstar", ignoreCase = true)

    private fun backupHostOf(url: String): String? =
        runCatching { Uri.parse(url).host?.lowercase(Locale.ROOT)?.trimEnd('.') }.getOrNull()

    private inline fun <reified T : Any> capBackupList(
        raw: String?,
        crossinline timestamp: (T) -> Long = { 0L },
    ): String? {
        if (raw == null) return null
        val items = runCatching { parseJson<List<T>>(raw) }.getOrElse { emptyList() }
        return items
            .filterNot { it.toJson().mentionsHotstar() }
            .sortedByDescending(timestamp)
            .take(BACKUP_LIST_LIMIT)
            .toJson()
    }

    /** Removes signed query values from a URL kept in a portable backup. */
    private fun backupSafeMediaUrl(url: String): String =
        if (MediaSniffer.isSignedCdnUrl(url) ||
            MediaSniffer.isAivCdnUrl(url) ||
            backupHostOf(url)?.contains("hotstar", ignoreCase = true) == true ||
            StreamLinkRenewal.signedExpiryMillis(url) != null
        ) {
            url.substringBefore('?')
        } else {
            url
        }

    /**
     * Recent/history entries must survive a backup even when the site is a signed CDN host.
     * They are sanitized instead of dropped: no signed URL, cookie or token travels with them.
     */
    private inline fun <reified T : Any> capBackupListKeepingSignedHosts(
        raw: String?,
        crossinline timestamp: (T) -> Long,
        crossinline sanitize: (T) -> T,
    ): String? {
        if (raw == null) return null
        val items = runCatching { parseJson<List<T>>(raw) }.getOrElse { emptyList() }
        return items
            .sortedByDescending(timestamp)
            .take(BACKUP_LIST_LIMIT)
            .map { sanitize(it) }
            .toJson()
    }

    private fun BrowserRecentMedia.sanitizeForBackup(): BrowserRecentMedia = copy(
        url = backupSafeMediaUrl(url),
        poster = poster?.let(::backupSafeMediaUrl),
        pageUrl = pageUrl?.let(::backupSafeMediaUrl),
        headers = headers.filterKeys { name ->
            name.equals("Referer", ignoreCase = true) ||
                name.equals("User-Agent", ignoreCase = true) ||
                name.equals("Origin", ignoreCase = true) ||
                name.equals("Accept-Language", ignoreCase = true)
        },
    )

    private fun BrowserVisit.sanitizeForBackup(): BrowserVisit =
        copy(url = backupSafeMediaUrl(url))

    private fun capBackupPrefix(
        data: Map<String, Any?>,
        prefix: String,
    ): Map<String, Any?> {
        val keys = data.keys.filter { it.startsWith(prefix) }.toList()
        if (keys.isEmpty()) return data
        val kept = keys.mapNotNull { key ->
            (data[key] as? String)?.takeIf { !it.mentionsHotstar() }?.let { key to it }
        }.sortedBy { it.first }.take(BACKUP_LIST_LIMIT)
        return data.toMutableMap().apply {
            keys.forEach { remove(it) }
            kept.forEach { (key, value) -> put(key, value) }
        }
    }

    /**
     * Keeps the small, regenerable browser snapshot.
     *
     * The live login is deliberately absent: session cookies are non-transferable, so a
     * restored backup can never move an account session to another device.
     */
    private fun cleanBackupData(data: Map<String, Any?>): Map<String, Any?> {
        val cleaned = data.toMutableMap()
        cleaned.remove("ES_HOTSTAR_FEED")

        capBackupListKeepingSignedHosts<BrowserRecentMedia>(
            cleaned[BrowserRecentMediaStore.BACKUP_KEY] as? String,
            { it.playedAt },
        ) { it.sanitizeForBackup() }?.let { cleaned[BrowserRecentMediaStore.BACKUP_KEY] = it }
        capBackupListKeepingSignedHosts<BrowserVisit>(
            cleaned["browser_history"] as? String,
            { it.visitedAt },
        ) { it.sanitizeForBackup() }?.let { cleaned["browser_history"] = it }
        capBackupList<String>(cleaned["browser_open_tabs"] as? String)?.let {
            cleaned["browser_open_tabs"] = it
        }

        // Imported-cookie domains are session-related: they must not travel in a backup or be
        // restored over this device's own list. Cookies are loaded and renewed on-device only.
        cleaned.remove("browser_imported_cookie_domains")

        // Standalone browser-media entries embed the link's Cookie headers. They are
        // device-local playback state: never back them up, the browser re-detects and
        // renews them on-device.
        cleaned.keys.filter { it.startsWith("browser_standalone_media_") }
            .forEach { cleaned.remove(it) }

        var result: Map<String, Any?> = cleaned
        result = capBackupPrefix(result, "remembered_stream_source/")
        return result
    }

    @Suppress("UNCHECKED_CAST")
    private fun getBackup(context: Context): BackupFile {
        // Snapshot the live browser session before reading preferences so Recently played entries
        // keep working when this backup is restored on a tablet or TV.
        BrowserSessionBackup.capture(context)
        val dataPrefs = context.getSharedPrefs().all

        // A Continue Watching entry is just a reference to a cached "header" (name, poster,
        // card URL, type). Back up only the headers that a resume entry points at, instead
        // of the whole cache, so restoring actually brings Continue Watching back.
        val resumeSuffixes = dataPrefs.keys
            .filter { it.contains("/$RESULT_RESUME_WATCHING/") }
            .mapNotNull { it.substringAfterLast('/').takeIf(String::isNotBlank) }
            .toSet()

        // Local audio/video files only exist on this device, so their Continue Watching
        // entry, cached header and saved position must not travel with a backup.
        val standaloneSuffixes = resumeSuffixes.filterTo(mutableSetOf()) { suffix ->
            val header = context.getKey<DownloadObjects.DownloadHeaderCached>(
                DOWNLOAD_HEADER_CACHE, suffix
            ) ?: context.getKey<DownloadObjects.DownloadHeaderCached>(
                DOWNLOAD_HEADER_CACHE_BACKUP, suffix
            )
            header?.apiName == STANDALONE_MEDIA_API_NAME
        }

        val allData = cleanBackupData(dataPrefs.filter { (key, _) ->
            val suffix = key.substringAfterLast('/')
            when {
                key.isHeaderCacheKey() ->
                    suffix in resumeSuffixes && suffix !in standaloneSuffixes
                key.contains("/$RESULT_RESUME_WATCHING/") ->
                    suffix !in standaloneSuffixes
                key.contains("/$VIDEO_POS_DUR/") ->
                    suffix !in standaloneSuffixes
                else -> key.isTransferable() || key in mustBackupKeys
            }
        })
        val allSettings = context.getDefaultSharedPrefs().all.filter {
            // Category rules travel with the regular settings section and are
            // explicitly whitelisted so they cannot be dropped by future filters.
            it.key.isTransferable() || it.key in HomeCategorySettings.backupKeys ||
                it.key in CustomHomeSources.backupKeys
        }

        val allDataSorted = BackupVars(
            allData.filter { it.value is Boolean } as? Map<String, Boolean>,
            allData.filter { it.value is Int } as? Map<String, Int>,
            allData.filter { it.value is String } as? Map<String, String>,
            allData.filter { it.value is Float } as? Map<String, Float>,
            allData.filter { it.value is Long } as? Map<String, Long>,
            allData.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>,
        )

        val rebuildAll = context.getSharedPreferences("rebuild_preference", Context.MODE_PRIVATE)
            .all
            .filter { it.key.isTransferable() }
        val rebuildSorted = BackupVars(
            rebuildAll.filter { it.value is Boolean } as? Map<String, Boolean>,
            rebuildAll.filter { it.value is Int } as? Map<String, Int>,
            rebuildAll.filter { it.value is String } as? Map<String, String>,
            rebuildAll.filter { it.value is Float } as? Map<String, Float>,
            rebuildAll.filter { it.value is Long } as? Map<String, Long>,
            rebuildAll.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>,
        )

        val allSettingsSorted = BackupVars(
            allSettings.filter { it.value is Boolean } as? Map<String, Boolean>,
            allSettings.filter { it.value is Int } as? Map<String, Int>,
            allSettings.filter { it.value is String } as? Map<String, String>,
            allSettings.filter { it.value is Float } as? Map<String, Float>,
            allSettings.filter { it.value is Long } as? Map<String, Long>,
            allSettings.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>,
        )

        return BackupFile(
            allDataSorted,
            allSettingsSorted,
            ChildProviderSettings.backup(context),
            M3uPlaylistSettings.backup(context),
            rebuildSorted,
        )
    }

    @WorkerThread
    fun restore(
        context: Context?,
        backupFile: BackupFile,
        restoreSettings: Boolean,
        restoreDataStore: Boolean,
    ) {
        if (context == null) return
        if (restoreSettings) {
            context.restoreMap(backupFile.settings.bool, true)
            context.restoreMap(backupFile.settings.int, true)
            context.restoreMap(backupFile.settings.string, true)
            context.restoreMap(backupFile.settings.float, true)
            context.restoreMap(backupFile.settings.long, true)
            context.restoreMap(backupFile.settings.stringSet, true)

            // Child-provider selections are stored separately by plugins such as
            // Cricify/PlayFy, so restore them explicitly.
            backupFile.pluginPrefs?.let {
                ChildProviderSettings.restore(context, it)
            }

            // M3U playlists are JSON inside the M3U player plugin's own preference
            // file, so restore them explicitly too, then re-run the plugin when it
            // is installed so the restored playlists play without retyping them.
            backupFile.m3uPlaylists?.let { entries ->
                M3uPlaylistSettings.restore(context, entries)
                context.ioSafe { M3uPlaylistSettings.reload(it) }
            }
        }

        if (restoreDataStore) {
            // Restore replaces Continue Watching instead of merging it. Otherwise entries
            // created after the backup (and their cached cards) keep showing up next to
            // the restored ones, making the backup look wrong.
            val dataPrefs = context.getSharedPrefs()
            val watchHistoryKeys = dataPrefs.all.keys.filter { key ->
                key.contains("/$RESULT_RESUME_WATCHING/") ||
                    key.contains("/$VIDEO_POS_DUR/")
            }
            if (watchHistoryKeys.isNotEmpty()) {
                dataPrefs.edit { watchHistoryKeys.forEach { remove(it) } }
            }

            context.restoreMap(backupFile.datastore.bool)
            context.restoreMap(backupFile.datastore.int)
            context.restoreMap(backupFile.datastore.string)
            context.restoreMap(backupFile.datastore.float)
            context.restoreMap(backupFile.datastore.long)
            context.restoreMap(backupFile.datastore.stringSet)

            // New-UI account/general settings (rebuild_preference file):
            // selected home provider, home toggles, pinned providers, ...
            backupFile.rebuildPrefs?.let { vars ->
                val editor = context.getSharedPreferences(
                    "rebuild_preference", Context.MODE_PRIVATE
                ).edit()
                vars.bool?.forEach { (key, value) ->
                    if (key.isTransferable()) editor.putBoolean(key, value)
                }
                vars.int?.forEach { (key, value) ->
                    if (key.isTransferable()) editor.putInt(key, value)
                }
                vars.string?.forEach { (key, value) ->
                    if (key.isTransferable()) editor.putString(key, value)
                }
                vars.float?.forEach { (key, value) ->
                    if (key.isTransferable()) editor.putFloat(key, value)
                }
                vars.long?.forEach { (key, value) ->
                    if (key.isTransferable()) editor.putLong(key, value)
                }
                vars.stringSet?.forEach { (key, value) ->
                    if (key.isTransferable()) editor.putStringSet(key, value)
                }
                editor.commit()
            }

            // Put the saved browser cookies back into WebView so the source page can also refresh
            // signed links. Direct playback from Recently played works from the saved headers even
            // when the page itself is not reopened.
            BrowserSessionBackup.restore(context)
        }

        // Make sure the library is fresh
        for(api in AccountManager.syncApis) {
            api.requireLibraryRefresh = true
        }

        // Category rules are stored in the regular settings section, so they are
        // already part of the backup. Normalise restored provider keys to the
        // portable plugin-file key so they match on this device too.
        HomeCategorySettings.migrateProviderKeys(context)
        // The selected default homepage provider is stored in the datastore. Its
        // plugin path comes from the other device, so resolve it to the local path.
        DataStoreHelper.normalizeCurrentHomeSource()
    }

    /**
     * Wipes all app data (settings, datastore, plugins, databases, caches and the external
     * local plugins folder) so the app behaves as if it was freshly installed. Downloaded
     * videos in shared storage are left untouched, mirroring what uninstalling the app
     * would do.
     */
    @WorkerThread
    fun factoryReset(context: Context) {
        // SharedPreferences: DataStore and app settings
        runCatching { context.getSharedPrefs().edit(commit = true) { clear() } }
            .onFailure { logError(it) }
        runCatching { context.getDefaultSharedPrefs().edit(commit = true) { clear() } }
            .onFailure { logError(it) }

        // Databases
        runCatching { context.databaseList()?.forEach { context.deleteDatabase(it) } }
            .onFailure { logError(it) }

        // Internal/external app files (plugins live in filesDir/Extensions) and caches
        listOfNotNull(
            context.filesDir,
            context.cacheDir,
            context.codeCacheDir,
            context.noBackupFilesDir,
            context.getExternalFilesDir(null),
        ).forEach { dir ->
            runCatching { dir.listFiles()?.forEach { it.deleteRecursively() } }
                .onFailure { logError(it) }
        }

        // External local plugins (/Cloudstream3/plugins)
        runCatching { PluginManager.deleteLocalPluginsFolder() }
            .onFailure { logError(it) }
    }

    /** Restarts the app so all in-memory state is dropped, e.g. after a factory reset. */
    fun restartApp(context: Context) {
        val component =
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.component
        if (component != null) {
            context.startActivity(Intent.makeRestartActivityTask(component))
        }
        exitProcess(0)
    }

    fun backup(context: Context?) = ioSafe {
        if (context == null) return@ioSafe
        if (getBackupDestination(context) == BACKUP_DESTINATION_PATH_URL) {
            val path = getBackupUrl(context)
            if (!path.isNullOrBlank()) {
                backupToPathInternal(context, path)
                return@ioSafe
            }
        }
        backupLocalInternal(context)
    }

    /** Writes the backup to the given path or URL instead of the local backup folder. */
    fun backupToPath(context: Context?, path: String) = ioSafe {
        if (context == null) return@ioSafe
        backupToPathInternal(context, path)
    }

    private fun backupLocalInternal(context: Context) {
        var fileStream: OutputStream? = null
        var printStream: PrintWriter? = null

        try {
            if (!context.checkWrite()) {
                showToast(R.string.backup_failed, Toast.LENGTH_LONG)
                context.getActivity()?.requestRW()
                return
            }

            val date = SimpleDateFormat("yyyy_MM_dd_HH_mm", Locale.getDefault()).format(Date(currentTimeMillis()))
            val displayName = "CS3_Backup_${date}"
            val backupFile = getBackup(context)
            val stream = setupBackupStream(context, displayName)

            fileStream = stream.openNew()
            printStream = PrintWriter(fileStream)
            printStream.print(backupFile.toJson())
            showToast(R.string.backup_success, Toast.LENGTH_LONG)
        } catch (e: Exception) {
            logError(e)
            try {
                showToast(
                    txt(R.string.backup_failed_error_format, e.toString()),
                    Toast.LENGTH_LONG,
                )
            } catch (e: Exception) {
                logError(e)
            }
        } finally {
            printStream?.closeQuietly()
            fileStream?.closeQuietly()
        }
    }

    private fun backupToPathInternal(context: Context, path: String) {
        var fileStream: OutputStream? = null
        var printStream: PrintWriter? = null

        try {
            val backupFile = getBackup(context)
            val json = backupFile.toJson()
            if (path.startsWith("http://") || path.startsWith("https://")) {
                val resolvedUrl = when (val gh = parseGitHubPath(path)) {
                    null -> uploadToUrl(context, path, json)
                    else -> githubUpload(context, gh, json)
                }
                if (resolvedUrl != path) {
                    // Hosts like 0x0.st / paste.rs assign a new URL on upload,
                    // remember it so future backups and restores use it automatically.
                    PreferenceManager.getDefaultSharedPreferences(context).edit {
                        putString(context.getString(R.string.backup_url_key), resolvedUrl)
                    }
                }
                showToast(txt(R.string.backup_uploaded_format, resolvedUrl), Toast.LENGTH_LONG)
                return
            }

            fileStream = backupPathToFile(context, path).openOutputStreamOrThrow(false)
            printStream = PrintWriter(fileStream)
            printStream.print(json)
            showToast(txt(R.string.backup_saved_to_format, path), Toast.LENGTH_LONG)
        } catch (e: Exception) {
            logError(e)
            try {
                showToast(
                    txt(R.string.backup_failed_error_format, e.toString()),
                    Toast.LENGTH_LONG,
                )
            } catch (e: Exception) {
                logError(e)
            }
        } finally {
            printStream?.closeQuietly()
            fileStream?.closeQuietly()
        }
    }

    /**
     * Uploads the backup with PUT, falling back to POST for endpoints that do
     * not accept PUT requests. Returns the URL the file ended up at, which is
     * usually the same as [url] but may be a new URL returned by the host.
     */
    @Throws(IOException::class)
    private fun uploadToUrl(context: Context, url: String, json: String): String {
        val body = json.toRequestBody("text/plain; charset=utf-8".toMediaType())
        val putResponse =
            app.baseClient.newCall(Request.Builder().url(url).put(body).build()).execute()
        var response = putResponse
        if (!putResponse.isSuccessful && putResponse.code in listOf(404, 405)) {
            putResponse.close()
            val postResponse =
                app.baseClient.newCall(Request.Builder().url(url).post(body).build()).execute()
            response = postResponse
        }
        return response.use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            // The response body may contain the final file URL (e.g. paste hosts)
            it.body?.string()?.let { bodyText ->
                Regex("https?://[^\\s\"<>]+")
                    .find(bodyText)
                    ?.value
                    ?.trimEnd('.', ',', ')', ']', '"', '\'')
            } ?: url
        }
    }

    private data class GitHubPath(
        val owner: String,
        val repo: String,
        val branch: String,
        val path: String,
    )

    @Serializable
    private data class GitHubContentsResponse(
        val sha: String? = null,
        val message: String? = null,
    )

    private val githubRawRegex =
        Regex("^https?://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/(?:refs/heads/)?([^/]+)/(.+)$")
    private val githubBlobRegex =
        Regex("^https?://github\\.com/([^/]+)/([^/]+)/blob/([^/]+)/(.+)$")

    /** Extracts owner, repo, branch and file path from a GitHub file URL. */
    private fun parseGitHubPath(url: String): GitHubPath? {
        val match = githubRawRegex.find(url) ?: githubBlobRegex.find(url) ?: return null
        return GitHubPath(match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[4])
    }

    /**
     * Uploads the backup to a GitHub repository via the Contents API using the
     * token stored in settings. Returns the raw file URL used for restoring.
     */
    @Throws(IOException::class)
    private fun githubUpload(context: Context, gh: GitHubPath, json: String): String {
        val token = getBackupToken(context)
            ?: throw IOException("GitHub token missing")
        val apiUrl = "https://api.github.com/repos/${gh.owner}/${gh.repo}/contents/${gh.path}"

        // Existing files need their sha to be updated
        val existingSha = runCatching {
            val response = app.baseClient.newCall(
                Request.Builder()
                    .url("$apiUrl?ref=${gh.branch}")
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
            ).execute()
            response.use {
                if (it.isSuccessful) {
                    parseJson<GitHubContentsResponse>(it.body?.string() ?: "").sha
                } else {
                    null
                }
            }
        }.getOrNull()

        val contentB64 = Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val bodyJson = buildString {
            append("{\"message\":\"backup\",\"content\":\"")
            append(contentB64)
            append("\",\"branch\":\"")
            append(gh.branch.replace("\"", "\\\""))
            if (existingSha != null) {
                append("\",\"sha\":\"")
                append(existingSha)
            }
            append("\"}")
        }
        val response = app.baseClient.newCall(
            Request.Builder()
                .url(apiUrl)
                .header("Authorization", "Bearer $token")
                .put(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        ).execute()
        response.use {
            if (!it.isSuccessful) {
                throw IOException("HTTP ${it.code} ${it.body?.string()?.take(200)}")
            }
        }
        return "https://raw.githubusercontent.com/${gh.owner}/${gh.repo}/refs/heads/${gh.branch}/${gh.path}"
    }

    /**
     * Resolves the given path to a file. If the path points to a directory
     * (ends with a separator) a timestamped backup file is created in it.
     */
    @Throws(IOException::class)
    private fun backupPathToFile(context: Context, path: String): SafeFile {
        if (path.endsWith(File.separator) || path.endsWith("/")) {
            val dir = SafeFile.fromFilePath(context, path)
                ?: throw IOException("Bad path: $path")
            val date = SimpleDateFormat("yyyy_MM_dd_HH_mm", Locale.getDefault()).format(Date(currentTimeMillis()))
            return dir.createFileOrThrow("CS3_Backup_${date}.txt")
        }
        return SafeFile.fromFilePath(context, path) ?: throw IOException("Bad path: $path")
    }

    @Throws(IOException::class)
    private fun setupBackupStream(context: Context, name: String, ext: String = "txt"): DownloadObjects.StreamData {
        return setupStream(
            baseFile = getCurrentBackupDir(context).first ?: getDefaultBackupDir(context)
            ?: throw IOException("Bad config"),
            name,
            folder = null,
            extension = ext,
            tryResume = false,
        )
    }

    fun FragmentActivity.setUpBackup() {
        try {
            restoreFileSelector =
                registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
                    if (uri == null) return@registerForActivityResult
                    val activity = this
                    ioSafe {
                        try {
                            val input = activity.contentResolver.openInputStream(uri)
                                ?: return@ioSafe

                            val text = input.bufferedReader().readText()
                            activity.restoreFromText(text)
                        } catch (e: Exception) {
                            logError(e)
                            main { // smth can fail in .format
                                showToast(
                                    getString(R.string.restore_failed_format).format(e.toString())
                                )
                            }
                        }
                    }
                }
        } catch (e: Exception) {
            logError(e)
        }
    }

    /** Restores a backup from the given local path or http(s) URL. */
    fun FragmentActivity.restoreFromPath(path: String) {
        val activity = this
        ioSafe {
            try {
                val text = fetchPathText(activity, path)
                activity.restoreFromText(text)
            } catch (e: Exception) {
                logError(e)
                main { // smth can fail in .format
                    showToast(
                        getString(R.string.restore_failed_format).format(e.toString())
                    )
                }
            }
        }
    }

    /**
     * Refreshes only browser session cookies and Recently played from the configured backup URL.
     * Used by TV/tablet where typing a URL or walking through a full restore is awkward. Library,
     * settings, browsing history and tabs are left untouched.
     */
    fun Context.refreshBrowserSessionFromBackup(
        silent: Boolean = false,
        onComplete: (() -> Unit)? = null,
    ) {
        val path = getBackupUrl(this)
        if (path.isNullOrBlank()) {
            if (!silent) showToast(R.string.browser_session_no_backup_url)
            onComplete?.invoke()
            return
        }
        val context = this
        ioSafe {
            try {
                val text = fetchPathText(context, path)
                val backup = parseJson<BackupFile>(text)
                restoreBrowserSessionOnly(context, backup)
                if (!silent) main { showToast(R.string.browser_session_refreshed) }
            } catch (e: Exception) {
                logError(e)
                if (!silent) {
                    main {
                        showToast(
                            context.getString(R.string.browser_session_refresh_failed)
                                .format(e.toString())
                        )
                    }
                }
            }
            // Callers refresh their Recently played list only after the new session is stored.
            onComplete?.let { callback -> main { callback() } }
        }
    }

    private fun restoreBrowserSessionOnly(context: Context, backup: BackupFile) {
        val values = backup.datastore.string.orEmpty()
        val editor = DataStore.editor(context)
        values.forEach { (key, value) ->
            // Older backups may still contain the account session. isTransferable() rejects it,
            // so this refresh can never copy a login from another device.
            if (key == BrowserSessionBackup.BACKUP_KEY && key.isTransferable()) {
                editor.setKeyRaw(key, value)
            }
        }
        editor.apply()
        // Merge instead of overwrite: links played on this device must survive a refresh, and
        // links the user deleted here must stay deleted.
        val restoredRecent = values[BrowserRecentMediaStore.BACKUP_KEY]
            ?.let { raw -> runCatching { parseJson<List<BrowserRecentMedia>>(raw) }.getOrNull() }
            .orEmpty()
        BrowserRecentMediaStore.mergeRestored(restoredRecent)
        BrowserSessionBackup.restore(context)
    }

    @Throws(IOException::class)
    private fun fetchPathText(context: Context, path: String): String = when {
        path.startsWith("http://") || path.startsWith("https://") -> {
            val response = app.baseClient.newCall(Request.Builder().url(path).build()).execute()
            response.use {
                if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                it.body?.string() ?: throw IOException("Empty response")
            }
        }
        else -> {
            val file = SafeFile.fromFilePath(context, path)
                ?: throw IOException("Bad path: $path")
            file.openInputStreamOrThrow().bufferedReader().readText()
        }
    }

    private suspend fun FragmentActivity.restoreFromText(text: String) {
        val restoredValue = parseJson<BackupFile>(text)

        restore(
            this,
            restoredValue,
            restoreSettings = true,
            restoreDataStore = true,
        )

        // The skip list is restored from the backup, but plugin files are not. Uninstall any
        // plugin the restored skip list now blocks, so nothing is both blocked and installed.
        PluginManager.uninstallIgnoredPlugins()

        // Set before recreate() so the user still gets told the data was recovered
        setKey(RESTORE_CONFIRMATION_KEY, true)
        runOnUiThread { recreate() }
    }

    /**
     * Returns true if a restore completed since the last call, clearing the flag so the
     * confirmation is only ever shown once per restore.
     */
    fun consumeRestoreConfirmation(context: Context): Boolean {
        val restored = context.getKey(RESTORE_CONFIRMATION_KEY, false) == true
        if (restored) context.removeKey(RESTORE_CONFIRMATION_KEY)
        return restored
    }

    fun FragmentActivity.restorePrompt() {
        runOnUiThread {
            try {
                restoreFileSelector?.launchSafe(
                    arrayOf(
                        "text/plain",
                        "text/str",
                        "text/x-unknown",
                        "application/json",
                        "unknown/unknown",
                        "content/unknown",
                        "application/octet-stream",
                    )
                )
            } catch (e: Exception) {
                showToast(e.message)
                logError(e)
            }
        }
    }

    private fun <T> Context.restoreMap(
        map: Map<String, T>?,
        isEditingAppSettings: Boolean = false,
    ) {
        val editor = DataStore.editor(this, isEditingAppSettings)
        map?.forEach {
            if (it.key.isTransferable()) {
                editor.setKeyRaw(it.key, it.value)
            }
        }
        // The activity is recreated right after a restore and the process may die
        // (crash, force stop) before an asynchronous apply reaches the disk. That
        // made a restored backup look like it had never been applied.
        editor.commit()
    }

    /**
     * Copy of [com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getDefaultDir],
     * modified for backup-specific paths.
     */
    fun getDefaultBackupDir(context: Context): SafeFile? {
        return SafeFile.fromMedia(context, MediaFileContentType.Downloads)
    }

    /**
     * Copy of [com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath],
     * modified for backup-specific paths.
     */
    fun getCurrentBackupDir(context: Context): Pair<SafeFile?, String?> {
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
        val basePathSetting = settingsManager.getString(context.getString(R.string.backup_path_key), null)
        return baseBackupPathToFile(context, basePathSetting) to basePathSetting
    }

    /**
     * Copy of [com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.basePathToFile],
     * modified for backup-specific paths.
     */
    private fun baseBackupPathToFile(context: Context, path: String?): SafeFile? {
        return when {
            path.isNullOrBlank() -> getDefaultBackupDir(context)
            path.startsWith("content://") -> SafeFile.fromUri(context, path.toUri())
            else -> SafeFile.fromFilePath(context, path)
        }
    }
}
