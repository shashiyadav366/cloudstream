package com.lagradost.cloudstream3.ui.browser

import android.os.Bundle
import android.view.View
import com.lagradost.cloudstream3.utils.BaseComposeFragment
import com.lagradost.cloudstream4.compose.Screen

/**
 * Navigation entry for the in-app Browser.
 *
 * The fragment must not be retained: Navigation's multi-back-stack saving rejects transactions
 * that contain retained fragments. WebViews survive rotation through BrowserScreen's manager
 * instead, and are only destroyed when the browser is really leaving the screen.
 */
class BrowserFragment : BaseComposeFragment(), Screen by BrowserScreen {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BrowserScreen.prepare(requireContext().applicationContext)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Make sure D-pad input has a root to land on before the browser address field focuses.
        view.isFocusable = true
        view.requestFocus()
    }

    override fun onPause() {
        BrowserScreen.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        BrowserScreen.resume()
    }

    override fun onDestroy() {
        // Keep the tab manager alive when only this fragment is destroyed. CloudStream opens the
        // player in a separate Activity and users also jump to other screens, so destroying here
        // used to discard live WebViews and reopen the browser as an empty/black page. The manager
        // is released only when the app task is really finishing.
        if (activity?.isFinishing == true) BrowserScreen.destroy()
        super.onDestroy()
    }
}
