package com.lagradost.cloudstream3

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.preference.PreferenceManager
import androidx.work.WorkManager
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import com.lagradost.api.setContext
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.mvvm.safeAsync
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamApi
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamSession
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamVisibility
import com.lagradost.cloudstream3.services.CustomLiveStreamRenewalWorker
import com.lagradost.cloudstream3.services.LiveEventScheduleWorker
import com.lagradost.cloudstream3.ui.browser.BrowserSessionBackup
import com.lagradost.cloudstream3.ui.home.LIVE_CRICKET_EVENTS_PREF_KEY
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.openBrowser
import com.lagradost.cloudstream3.utils.AppDebug
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.DataStore.removeKey
import com.lagradost.cloudstream3.utils.DataStore.removeKeys
import com.lagradost.cloudstream3.utils.DataStore.setKey
import com.lagradost.cloudstream3.utils.DataStore.setKeySync
import com.lagradost.cloudstream3.utils.ImageLoader.buildImageLoader
import com.lagradost.cloudstream3.utils.LinkBlocker
import com.lagradost.cloudstream3.utils.PromoPopupFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.io.PrintStream
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.system.exitProcess

class ExceptionHandler(
    val errorFile: File,
    val onError: (() -> Unit)
) : Thread.UncaughtExceptionHandler {

    override fun uncaughtException(thread: Thread, error: Throwable) {
        try {
            val threadId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                thread.threadId()
            } else {
                @Suppress("DEPRECATION")
                thread.id
            }

            PrintStream(errorFile).use { ps ->
                ps.println("Currently loading extension: ${PluginManager.currentlyLoading ?: "none"}")
                ps.println("Fatal exception on thread ${thread.name} ($threadId)")
                error.printStackTrace(ps)
            }
        } catch (_: FileNotFoundException) {
        }
        try {
            onError()
        } catch (_: Exception) {
        }
        exitProcess(1)
    }
}

class CloudStreamApp : Application(), SingletonImageLoader.Factory {

    private var filteredWindowManager: WindowManager? = null

    private val liveEventPreferenceListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == LIVE_CRICKET_EVENTS_PREF_KEY) {
                LiveEventScheduleWorker.enqueuePeriodicWork(this)
                LiveEventScheduleWorker.enqueueImmediateRefresh(this)
            }
            if (key == this@CloudStreamApp.getString(R.string.enable_custom_live_stream_key)) {
                CustomLiveStreamRenewalWorker.enqueue(this)
            }
        }

    private val promoActivityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            PromoPopupFilter.installForActivity(activity)
        }

        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {
            PromoPopupFilter.onActivityResumed(activity)
        }

        override fun onActivityPaused(activity: Activity) {
            PromoPopupFilter.onActivityPaused()
        }

        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    override fun onCreate() {
        super.onCreate()
        // Extensions share one provider registry and an extension hook can remove
        // another extension's provider. A removed mapping is restored on a failed
        // lookup, but never for a plugin that is no longer installed.
        APIHolder.restorePolicy = { api ->
            api.sourcePlugin == null || PluginManager.plugins.containsKey(api.sourcePlugin)
        }
        // Only the owning plugin may remove a provider mapping in the first place.
        APIHolder.mutationGuard = { api -> PluginManager.isProviderRemovalAllowed(api) }
        // Put the last inbuilt-browser session back before any WebView is created. Cookies
        // captured on exit are otherwise lost when Android kills the app between visits.
        runCatching { BrowserSessionBackup.restore(this) }
        // The provider keeps its own copy of the account token. Re-install it too, so opening the
        // inbuilt browser after a cold start never looks like a logout even when the snapshot is
        // older than the last rotation.
        runCatching {
            if (CustomLiveStreamVisibility.isEnabled(this)) CustomLiveStreamSession.restoreCookies()
        }
        // A backup never carries a session, so a restored install starts with none. Create the
        // free guest session on-device right away (network only, no WebView) so the first live
        // tap already has a token instead of waiting for it during playback.
        runCatching {
            if (CustomLiveStreamVisibility.isEnabled(this)) {
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching { CustomLiveStreamApi.warmSession() }
                }
            }
        }
        // If we want to initialize Coil as early as possible, maybe when
        // loading an image or GIF in a splash screen activity.
        // buildImageLoader(applicationContext)

        ExceptionHandler(filesDir.resolve("last_error")) {
            val intent = context!!.packageManager.getLaunchIntentForPackage(context!!.packageName)
            startActivity(Intent.makeRestartActivityTask(intent!!.component))
        }.also {
            exceptionHandler = it
            Thread.setDefaultUncaughtExceptionHandler(it)
        }

        AppDebug.isDebug = BuildConfig.DEBUG
        registerActivityLifecycleCallbacks(promoActivityCallbacks)
        PreferenceManager.getDefaultSharedPreferences(this)
            .registerOnSharedPreferenceChangeListener(liveEventPreferenceListener)
        // Home schedules the first refresh after plugins have loaded. Running an
        // immediate worker here can load the same .cs3 files concurrently and make
        // their plugin load fail.
        LiveEventScheduleWorker.enqueuePeriodicWork(this)
        CustomLiveStreamRenewalWorker.enqueue(this)

        // Automatic backups were removed in favour of manual backups only. Cancel any
        // periodic backup an older version may still have scheduled.
        runCatching { WorkManager.getInstance(this).cancelUniqueWork("work_backup") }

        // Old versions used a dedicated "Backups" notification channel for background
        // backups. Remove it so it no longer shows up in the system settings. The live
        // event and download channels are different and are left untouched.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                    ?.deleteNotificationChannel("cloudstream3.backups")
            }
        }
    }

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        // Keep the Application itself, not the raw base context, so `getContext()` from
        // extensions returns an instance whose getSystemService/startActivity overrides
        // are used by the popup filter and the link blocker.
        context = this
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        // Coil module will be initialized globally when first loadImage() is invoked.
        return buildImageLoader(applicationContext)
    }

    /**
     * Extensions get this Application through `com.lagradost.api.getContext()` and use it to
     * create their dialogs/popup windows. Returning a filtering WindowManager here lets
     * [PromoPopupFilter] inspect those windows centrally. DialogFragment popups are handled
     * separately by [promoActivityCallbacks].
     */
    override fun getSystemService(name: String): Any? {
        val service = super.getSystemService(name)
        if (name == Context.WINDOW_SERVICE && service is WindowManager) {
            return filteredWindowManager ?: PromoPopupFilter.wrap(service).also {
                filteredWindowManager = it
            }
        }
        return service
    }

    /**
     * Plugins load in-process and obtain this Application instance through
     * `com.lagradost.api.getContext()`. Blocked external links (e.g. the omg10.com
     * ad-redirect used by some plugins) are silently swallowed before the system
     * intent resolver ever sees them.
     */
    override fun startActivity(intent: Intent) {
        if (LinkBlocker.isBlocked(intent.dataString)) {
            Log.i("CloudStream", "Blocked external link: ${intent.dataString}")
            return
        }
        super.startActivity(intent)
    }

    override fun startActivity(intent: Intent, options: Bundle?) {
        if (LinkBlocker.isBlocked(intent.dataString)) {
            Log.i("CloudStream", "Blocked external link: ${intent.dataString}")
            return
        }
        super.startActivity(intent, options)
    }

    companion object {
        var exceptionHandler: ExceptionHandler? = null

        /** Use to get Activity from Context. */
        tailrec fun Context.getActivity(): Activity? {
            return when (this) {
                is Activity -> this
                is ContextWrapper -> baseContext.getActivity()
                else -> null
            }
        }

        private var _context: WeakReference<Context>? = null
        var context
            get() = _context?.get()
            private set(value) {
                _context = WeakReference(value)
                // Give plugins the Application instance (not the raw base context) so that
                // `getContext().startActivity(...)` from any extension is routed through
                // CloudStreamApp.startActivity and thus intercepted by LinkBlocker.
                setContext(value)
            }

        fun <T : Any> getKeyClass(path: String, valueType: Class<T>): T? {
            return context?.getKey(path, valueType)
        }

        fun <T : Any> setKeyClass(path: String, value: T) {
            context?.setKey(path, value)
        }

        fun removeKeys(folder: String): Int? {
            return context?.removeKeys(folder)
        }

        fun <T> setKey(path: String, value: T) {
            context?.setKey(path, value)
        }

        fun <T> setKeySync(path: String, value: T) {
            context?.setKeySync(path, value)
        }

        fun <T> setKey(folder: String, path: String, value: T) {
            context?.setKey(folder, path, value)
        }

        inline fun <reified T : Any> getKey(path: String, defVal: T?): T? {
            return context?.getKey(path, defVal)
        }

        inline fun <reified T : Any> getKey(path: String): T? {
            return context?.getKey(path)
        }

        inline fun <reified T : Any> getKey(folder: String, path: String): T? {
            return context?.getKey(folder, path)
        }

        inline fun <reified T : Any> getKey(folder: String, path: String, defVal: T?): T? {
            return context?.getKey(folder, path, defVal)
        }

        fun getKeys(folder: String): List<String>? {
            return context?.getKeys(folder)
        }

        fun removeKey(folder: String, path: String) {
            context?.removeKey(folder, path)
        }

        fun removeKey(path: String) {
            context?.removeKey(path)
        }

        /** If fallbackWebView is true and a fragment is supplied then it will open a WebView with the URL if the browser fails. */
        fun openBrowser(url: String, fallbackWebView: Boolean = false, fragment: Fragment? = null) {
            context?.openBrowser(url, fallbackWebView, fragment)
        }

        /** Will fall back to WebView if in TV or emulator layout. */
        fun openBrowser(url: String, activity: Activity?) {
            openBrowser(
                url,
                isLayout(TV or EMULATOR),
                (activity as? FragmentActivity)?.supportFragmentManager?.fragments?.lastOrNull()
            )
        }
    }
}
