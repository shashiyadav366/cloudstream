package com.lagradost.cloudstream3.services

import android.content.Context
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamApi
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Refreshes the provider session without asking the user for a cookie URL.
 *
 * The site rotates its own account token when its home page is loaded in a WebView that already
 * has the saved cookies. A temporary, unattached WebView is created on the main thread, reuses the
 * shared CookieManager, captures the rotated token, and is destroyed immediately afterwards. No
 * cookie or token value is logged.
 */
object CustomLiveStreamCookieRefresher {
    private const val REFRESH_TIMEOUT_MS = 20_000L

    private fun hasFreshBrowserToken(): Boolean {
        val token = CustomLiveStreamApi.userToken()
        return token.isNotBlank() &&
            !CustomLiveStreamApi.isGuestToken(token) &&
            !CustomLiveStreamApi.isExpiredToken(token)
    }

    suspend fun refresh(context: Context): Boolean = withContext(Dispatchers.Main) {
        if (!CustomLiveStreamSession.hasSavedCookies()) return@withContext false
        CustomLiveStreamSession.restoreCookies()
        runCatching {
            val result = CompletableDeferred<Boolean>()
            var webView: WebView? = null
            try {
                webView = WebView(context.applicationContext).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.userAgentString = USER_AGENT
                    webViewClient = object : WebViewClient() {
                        private fun finish(ok: Boolean) {
                            if (!result.isCompleted) result.complete(ok)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            val captured = CustomLiveStreamSession.captureBrowserCookies()
                            // A page that saw an expired token can replace it with a guest cookie.
                            // Put the still-valid private copy back so the browser stays logged in.
                            if (!hasFreshBrowserToken()) CustomLiveStreamSession.restoreCookies()
                            finish(captured && hasFreshBrowserToken())
                        }

                        @Deprecated("Deprecated for new APIs, kept for Android 5 compatibility")
                        override fun onReceivedError(
                            view: WebView?,
                            errorCode: Int,
                            description: String?,
                            failingUrl: String?,
                        ) {
                            CustomLiveStreamSession.restoreCookies()
                            finish(false)
                        }
                    }
                    loadUrl(CustomLiveStreamSession.homeUrl())
                }
                val ok = withTimeoutOrNull(REFRESH_TIMEOUT_MS) { result.await() } ?: false
                if (!hasFreshBrowserToken()) CustomLiveStreamSession.restoreCookies()
                ok
            } finally {
                webView?.destroy()
            }
        }.getOrDefault(false)
    }
}
