package com.lagradost.cloudstream3.network

import com.lagradost.cloudstream3.USER_AGENT
import kotlin.concurrent.Volatile

/**
 * Single source of truth for the device identity CloudStream presents to third parties.
 *
 * The identity is deliberately kept in the shared library module: the Android app, the player,
 * the WebViews and every extension that uses the CloudStream-managed `app` / `insecureApp`
 * helpers all resolve their identity through this object. Nothing here touches the Android
 * system or the browser's JavaScript environment; it only controls values CloudStream itself
 * puts on the wire and metadata CloudStream exposes to its own extensions.
 *
 * [forcePhoneIdentity] is a volatile snapshot of the persisted "Always identify as Phone"
 * setting. The Android application writes it once at startup (see `PhoneIdentitySettings`)
 * and again whenever the setting changes. Networking layers read it on every request, so no
 * client has to be rebuilt when the user toggles it.
 */
object DeviceIdentity {
    /** SharedPreferences key used by the settings UI and by the application initializer. */
    const val FORCE_PHONE_IDENTITY_KEY = "force_phone_identity"
    const val DEFAULT_FORCE_PHONE_IDENTITY = true

    const val DEVICE_TYPE_PHONE = "phone"
    const val DEVICE_TYPE_TABLET = "tablet"
    const val DEVICE_TYPE_TV = "tv"

    const val FORM_FACTOR_MOBILE = "mobile"
    const val FORM_FACTOR_TABLET = "tablet"
    const val FORM_FACTOR_TV = "tv"

    const val PLATFORM_ANDROID = "Android"

    /**
     * Stable Android phone identity. Kept here (instead of in the app module) so extensions
     * and JVM builds can reference the exact same value that the interceptors install.
     */
    const val MOBILE_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/149.0.0.0 Mobile Safari/537.36"

    /** Client hints used for requests whose identity is managed by CloudStream. */
    const val SEC_CH_UA_MOBILE = "?1"
    const val SEC_CH_UA_PLATFORM = "\"Android\""
    const val SEC_CH_UA =
        "\"Chromium\";v=\"149\", \"Android\";v=\"14\", \"Not?A_Brand\";v=\"24\""

    /** Only applied to document-like GET requests that did not specify their own Accept. */
    const val MOBILE_ACCEPT =
        "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"

    /** True while "Always identify as Phone" is enabled. Default: enabled. */
    @Volatile
    var forcePhoneIdentity: Boolean = DEFAULT_FORCE_PHONE_IDENTITY

    /**
     * The real device category, captured by the Android app at startup. Only reported by the
     * extension-facing metadata when [forcePhoneIdentity] is disabled, so disabling the
     * setting restores native identification instead of permanently claiming "phone".
     */
    @Volatile
    var nativeDeviceType: String = DEVICE_TYPE_PHONE

    /** Identity reported to extensions through CloudStream-controlled APIs. */
    val deviceType: String
        get() = if (forcePhoneIdentity) DEVICE_TYPE_PHONE else nativeDeviceType

    /** Identity reported to extensions through CloudStream-controlled APIs. */
    val formFactor: String
        get() = when (deviceType) {
            DEVICE_TYPE_TABLET -> FORM_FACTOR_TABLET
            DEVICE_TYPE_TV -> FORM_FACTOR_TV
            else -> FORM_FACTOR_MOBILE
        }

    /** Always Android: CloudStream is an Android-first application. */
    val platform: String get() = PLATFORM_ANDROID

    val isMobile: Boolean get() = deviceType == DEVICE_TYPE_PHONE
    val isTablet: Boolean get() = deviceType == DEVICE_TYPE_TABLET
    val isTV: Boolean get() = deviceType == DEVICE_TYPE_TV

    /** Effective User-Agent for CloudStream-managed clients and WebViews. */
    val userAgent: String get() = if (forcePhoneIdentity) MOBILE_USER_AGENT else USER_AGENT

    /**
     * True when a User-Agent value is one CloudStream owns (or no User-Agent was supplied at
     * all). Any other value is treated as an explicit provider/extension override and must be
     * preserved verbatim.
     */
    fun isManagedUserAgent(userAgent: String?): Boolean {
        if (userAgent.isNullOrBlank()) return true
        if (userAgent.equals(USER_AGENT, ignoreCase = true)) return true
        if (userAgent.equals(MOBILE_USER_AGENT, ignoreCase = true)) return true
        // WebViews create Android UAs themselves. A tablet's WebView UA omits "Mobile", but it
        // is still a CloudStream-controlled request when we later relay it through OkHttp.
        return userAgent.contains("Linux; Android", ignoreCase = true) &&
                userAgent.contains("AppleWebKit", ignoreCase = true) &&
                userAgent.contains("Safari/", ignoreCase = true)
    }
}
