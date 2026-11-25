package com.lagradost.cloudstream3.providers.customlivestream

import android.content.Context
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.allProviders
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.APIRepository

/**
 * Single registry path for the in-app live stream section.
 *
 * When disabled the section is not constructed, initialized or registered, so no
 * part of it can be reached from the UI. Startup and the settings switch both go
 * through [applyState], so they cannot drift apart.
 */
object CustomLiveStreamVisibility {
    private fun key(context: Context): String =
        context.getString(R.string.enable_custom_live_stream_key)

    private fun preferences(context: Context) =
        PreferenceManager.getDefaultSharedPreferences(context)

    fun isEnabled(context: Context): Boolean =
        preferences(context).getBoolean(key(context), false)

    /**
     * Adds or removes the section exactly once. `notify` is off during startup so
     * the normal plugin-loaded refresh still owns the first Home load.
     */
    internal fun applyState(enabled: Boolean, notify: Boolean = true) {
        var added = false
        var removed = false

        allProviders.withLock {
            val current = allProviders.filter(::isCustom)
            if (enabled && current.isEmpty()) {
                val provider = CustomLiveStreamProvider()
                provider.init()
                allProviders.add(provider)
                added = true
            } else if (!enabled && current.isNotEmpty()) {
                allProviders.removeAll(current)
                removed = true
            }
            apis = allProviders.distinctBy { it }
            APIHolder.apiMap = null
        }

        if (added) CustomLiveStreamProvider.markSetupPending()
        if (removed) CustomLiveStreamProvider.invalidateCaches()

        if (notify) {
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
