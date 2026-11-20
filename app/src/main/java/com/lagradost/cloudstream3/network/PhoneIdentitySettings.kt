package com.lagradost.cloudstream3.network

import android.content.Context
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.network.DeviceIdentity.DEFAULT_FORCE_PHONE_IDENTITY
import com.lagradost.cloudstream3.network.DeviceIdentity.FORCE_PHONE_IDENTITY_KEY
import com.lagradost.cloudstream4.compose.DeviceLayout.Companion.isAutoTv

/**
 * Android-side binding for the persisted "Always identify as Phone" setting.
 *
 * Called once from [com.lagradost.cloudstream3.CloudStreamApp.onCreate] and again from the
 * settings screen when the switch changes. Keeping the SharedPreferences access in the app
 * module avoids adding Android dependencies to the shared library/extension API.
 */
object PhoneIdentitySettings {
    /** Reads the persisted setting. Defaults to enabled for new and existing installs. */
    fun isEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(FORCE_PHONE_IDENTITY_KEY, DEFAULT_FORCE_PHONE_IDENTITY)

    /**
     * Publishes the setting and the real device category to the shared identity manager.
     * Networking reads the manager on every request, so no OkHttp client needs rebuilding.
     */
    fun apply(context: Context) = apply(context, isEnabled(context))

    /** Applies an explicit value, used by the settings switch before the store is updated. */
    fun apply(context: Context, forcePhoneIdentity: Boolean) {
        DeviceIdentity.nativeDeviceType = when {
            isAutoTv(context) -> DeviceIdentity.DEVICE_TYPE_TV
            context.resources.configuration.smallestScreenWidthDp >= 600 ->
                DeviceIdentity.DEVICE_TYPE_TABLET
            else -> DeviceIdentity.DEVICE_TYPE_PHONE
        }
        DeviceIdentity.forcePhoneIdentity = forcePhoneIdentity
    }
}
