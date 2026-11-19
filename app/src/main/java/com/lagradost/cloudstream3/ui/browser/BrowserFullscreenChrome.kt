package com.lagradost.cloudstream3.ui.browser

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import com.lagradost.cloudstream3.R

/**
 * WebView fullscreen is an Activity-level state: the browser screen owns its own toolbar, but the
 * bottom navigation / left rail live in MainActivity. Hiding only the Compose browser chrome left
 * those CloudStream bars visible behind the video, so they are hidden here and restored on exit.
 */
object BrowserFullscreenChrome {
    private val savedVisibility = mutableMapOf<Int, Int>()
    private var savedNavHostMarginStart: Int? = null

    @Volatile
    var isActive: Boolean = false
        private set

    /** The Activity hosting the browser. WebViews are built with an application context, so they
     * cannot resolve it themselves when creating the fullscreen decor overlay. */
    @Volatile
    private var hostActivity: Activity? = null

    fun bind(activity: Activity?) {
        hostActivity = activity
    }

    fun resolveActivity(): Activity? = hostActivity

    fun enter(activity: Activity?) {
        if (activity == null) return

        if (!isActive) {
            isActive = true
            for (id in CHROME_IDS) {
                val view = activity.findViewById<View>(id) ?: continue
                if (!savedVisibility.containsKey(id)) savedVisibility[id] = view.visibility
            }
            navHostParams(activity)?.let { (_, params) ->
                if (savedNavHostMarginStart == null) savedNavHostMarginStart = params.marginStart
            }
        }

        // Also re-apply when already active. MainActivity can reset visibility during a
        // configuration change or destination update while fullscreen is still showing.
        for (id in CHROME_IDS) {
            activity.findViewById<View>(id)?.visibility = View.GONE
        }
        setNavHostMargin(activity, 0)
    }

    fun exit(activity: Activity?) {
        if (!isActive && savedVisibility.isEmpty() && savedNavHostMarginStart == null) return

        isActive = false
        if (activity != null) {
            for ((id, visibility) in savedVisibility) {
                activity.findViewById<View>(id)?.visibility = visibility
            }
            savedNavHostMarginStart?.let { setNavHostMargin(activity, it) }
        }
        savedVisibility.clear()
        savedNavHostMarginStart = null
    }

    private fun navHostParams(activity: Activity): Pair<View, ViewGroup.MarginLayoutParams>? {
        val host = activity.findViewById<View>(R.id.nav_host_fragment) ?: return null
        val params = host.layoutParams as? ViewGroup.MarginLayoutParams ?: return null
        return host to params
    }

    private fun setNavHostMargin(activity: Activity, marginStart: Int) {
        val (host, params) = navHostParams(activity) ?: return
        params.marginStart = marginStart
        host.layoutParams = params
    }

    private val CHROME_IDS = intArrayOf(
        R.id.nav_view,
        R.id.nav_rail_view,
        R.id.cast_mini_controller_holder,
    )
}
