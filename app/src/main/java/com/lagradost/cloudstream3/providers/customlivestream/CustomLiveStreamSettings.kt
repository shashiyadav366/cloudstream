package com.lagradost.cloudstream3.providers.customlivestream

import android.app.Activity
import android.text.InputType
import androidx.appcompat.app.AlertDialog
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.services.CustomLiveStreamRenewalWorker
import com.lagradost.cloudstream3.ui.browser.BrowserSessionBackup
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showNginxTextInputDialog

/**
 * The only setup UI for this provider. Reachable from the provider settings gear in the home
 * screen; it deliberately does not touch the browser's own cookie URL field.
 */
object CustomLiveStreamSettings {
    fun showCookieUrlDialog(context: Activity) {
        if (CustomLiveStreamSession.cookieUrl.isBlank()) {
            showUrlInput(context)
            return
        }
        AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.custom_live_cookie_url_title)
            .setItems(
                arrayOf(
                    context.getString(R.string.custom_live_cookie_url_change),
                    context.getString(R.string.custom_live_cookie_url_clear),
                )
            ) { _, which ->
                if (which == 0) showUrlInput(context) else clearUrl(context)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun clearUrl(context: Activity) {
        CustomLiveStreamSession.clear()
        CustomLiveStreamProvider.invalidateCaches()
        showToast(R.string.custom_live_cookie_url_cleared)
    }

    private fun showUrlInput(context: Activity) {
        context.showNginxTextInputDialog(
            name = context.getString(R.string.custom_live_cookie_url_title),
            value = CustomLiveStreamSession.cookieUrl,
            textInputType = InputType.TYPE_TEXT_VARIATION_URI,
            dismissCallback = {},
        ) { value ->
            val url = value.trim()
            if (url.isBlank()) {
                showToast(R.string.custom_live_cookie_url_empty)
                return@showNginxTextInputDialog
            }
            if (!url.startsWith("http://", ignoreCase = true) &&
                !url.startsWith("https://", ignoreCase = true)
            ) {
                showToast(R.string.custom_live_cookie_url_invalid)
                return@showNginxTextInputDialog
            }

            // Persist the URL first, synchronously. Even if the import fails or the app is killed
            // immediately, the provider will retry with this URL the next time it is opened.
            CustomLiveStreamSession.cookieUrl = url
            CustomLiveStreamSession.clearSavedCookies()
            CustomLiveStreamSession.clearStaleSessionCookies()
            CustomLiveStreamProvider.invalidateCaches()

            ioSafe {
                val loaded = runCatching {
                    BrowserSessionBackup.importCustomLiveCookieUrl(context, url)
                }.getOrDefault(0)
                CustomLiveStreamSession.captureCookies()
                CustomLiveStreamRenewalWorker.enqueue(context)
                main {
                    if (loaded > 0) showToast(R.string.custom_live_cookie_url_saved)
                    else showToast(R.string.custom_live_cookie_url_failed)
                }
            }
        }
    }
}
