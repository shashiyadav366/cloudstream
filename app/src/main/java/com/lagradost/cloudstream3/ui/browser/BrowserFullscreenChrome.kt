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
    private data class NavHostBounds(val width: Int, val height: Int, val marginStart: Int)
    private var savedNavHostBounds: NavHostBounds? = null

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
                if (savedNavHostBounds == null) {
                    savedNavHostBounds = NavHostBounds(
                        params.width,
                        params.height,
                        params.marginStart,
                    )
                }
            }
        }

        // Also re-apply when already active. MainActivity can reset visibility during a
        // configuration change or destination update while fullscreen is still showing.
        for (id in CHROME_IDS) {
            activity.findViewById<View>(id)?.visibility = View.GONE
        }
        setNavHostFullscreen(activity)
    }

    fun exit(activity: Activity?) {
        if (!isActive && savedVisibility.isEmpty() && savedNavHostBounds == null) return

        isActive = false
        if (activity != null) {
            for ((id, visibility) in savedVisibility) {
                activity.findViewById<View>(id)?.visibility = visibility
            }
            savedNavHostBounds?.let { bounds ->
                val (host, params) = navHostParams(activity) ?: return@let
                params.width = bounds.width
                params.height = bounds.height
                params.marginStart = bounds.marginStart
                host.layoutParams = params
            }
        }
        savedVisibility.clear()
        savedNavHostBounds = null
    }

    /**
     * PiP transitions resize the hosting window and can leave the browser surface half-sized.
     * Reapply fullscreen bounds now and once after layout settles so the page/video returns
     * edge-to-edge instead of showing a black lower half.
     */
    fun refreshAfterPictureInPicture(activity: Activity?) {
        if (!isActive) return
        enter(activity)
        activity?.window?.decorView?.post {
            if (isActive) enter(activity)
        }
    }

    private fun navHostParams(activity: Activity): Pair<View, ViewGroup.MarginLayoutParams>? {
        val host = activity.findViewById<View>(R.id.nav_host_fragment) ?: return null
        val params = host.layoutParams as? ViewGroup.MarginLayoutParams ?: return null
        return host to params
    }

    private fun setNavHostFullscreen(activity: Activity) {
        val (host, params) = navHostParams(activity) ?: return
        params.width = ViewGroup.LayoutParams.MATCH_PARENT
        params.height = ViewGroup.LayoutParams.MATCH_PARENT
        params.marginStart = 0
        host.layoutParams = params
    }

    private val CHROME_IDS = intArrayOf(
        R.id.nav_view,
        R.id.nav_rail_view,
        R.id.cast_mini_controller_holder,
    )
}
