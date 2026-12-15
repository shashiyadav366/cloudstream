package com.lagradost.cloudstream3.providers.customlivestream

import android.content.Context
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.APIRepository

/**
 * Single registration path for the in-app live stream section.
 *
 * The provider is owned by [APIHolder.builtinProviders], but it is also kept in
 * [APIHolder.allProviders]/[APIHolder.apis] because several screens and the
 * duplicate-plugin rebuild read those lists directly. Plugin management only
 * removes providers whose `sourcePlugin` matches an unloaded plugin file, so the
 * builtin (whose `sourcePlugin` stays null) survives plugin unload, updates and
 * duplicate cleanup.
 *
 * [ensureRegistered] re-asserts the provider in every registry while the toggle
 * is on. It is idempotent and is called wherever a list is read or a lookup
 * happens, so the provider can never stay missing, whichever code path dropped
 * it: the picker, home reload and Continue Watching keep resolving it.
 *
 * When disabled the provider is not constructed, initialized or registered, so
 * no part of it can be reached from the UI. Startup and the settings switch both
 * go through [applyState].
 */
object CustomLiveStreamVisibility {
    private fun key(context: Context): String =
        context.getString(R.string.enable_custom_live_stream_key)

    private fun preferences(context: Context) =
        PreferenceManager.getDefaultSharedPreferences(context)

    fun isEnabled(context: Context): Boolean =
        preferences(context).getBoolean(key(context), false)

    /** Returns the single owned instance, creating and registering it if needed. */
    private fun ownedProvider(): CustomLiveStreamProvider {
        val registry = APIHolder.builtinProviders
        return registry.withLock {
            registry.filter { isCustom(it) }.firstOrNull() as? CustomLiveStreamProvider
                ?: CustomLiveStreamProvider().also {
                    it.init()
                    registry.add(it)
                }
        }
    }

    /** Adds [provider] to the plugin registries the UI reads, if it is missing. */
    private fun mirrorToPluginRegistries(provider: CustomLiveStreamProvider) {
        APIHolder.allProviders.withLock {
            if (APIHolder.allProviders.none { isCustom(it) }) {
                APIHolder.allProviders.add(provider)
            }
        }
        var changed = false
        APIHolder.apis.withLock {
            if (APIHolder.apis.none { isCustom(it) }) {
                APIHolder.apis = APIHolder.apis + provider
                changed = true
            }
        }
        if (changed) APIHolder.apiMap = null
    }

    /**
     * Idempotent re-assertion: while the toggle is on the provider is present in
     * all registries. Safe to call from UI, plugin and lookup code.
     */
    fun ensureRegistered() {
        val context = CloudStreamApp.context ?: return
        if (!isEnabled(context)) return
        mirrorToPluginRegistries(ownedProvider())
    }

    /**
     * Adds or removes the section. `notify` is off during startup so the normal
     * plugin-loaded refresh still owns the first Home load.
     */
    internal fun applyState(enabled: Boolean, notify: Boolean = true) {
        var removed = false

        if (enabled) {
            mirrorToPluginRegistries(ownedProvider())
        } else {
            val registry = APIHolder.builtinProviders
            registry.withLock {
                val current = registry.filter { isCustom(it) }
                if (current.isNotEmpty()) {
                    registry.removeAll(current)
                    removed = true
                }
            }
            if (removed) {
                APIHolder.allProviders.withLock {
                    APIHolder.allProviders.removeAll { isCustom(it) }
                }
                APIHolder.apis.withLock {
                    APIHolder.apis = APIHolder.apis.filter { !isCustom(it) }
                }
                APIHolder.apiMap = null
                CustomLiveStreamProvider.invalidateCaches()
            }
        }

        if (removed && notify) {
            APIRepository.clearCache()
            MainActivity.reloadHomeEvent.invoke(true)
        }
    }

    fun syncOnStartup(context: Context) {
        applyState(isEnabled(context), notify = false)
    }

    /**
     * Applied before writing the preference so disabling can still signal a fresh
     * resolution while the old value is readable. This is the only preference write.
     */
    fun setEnabled(context: Context, enabled: Boolean) {
        applyState(enabled)
        preferences(context).edit().putBoolean(key(context), enabled).apply()
    }

    private fun isCustom(api: MainAPI): Boolean =
        api is CustomLiveStreamProvider || api.name == CustomLiveStreamApi.SOURCE
}
