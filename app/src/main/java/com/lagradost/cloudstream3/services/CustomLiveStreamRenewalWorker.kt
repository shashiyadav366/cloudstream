package com.lagradost.cloudstream3.services

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.PendingIntentCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lagradost.cloudstream3.ui.browser.BrowserSessionBackup
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamApi
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamProvider
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamSession
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamVisibility
import java.util.concurrent.TimeUnit

/**
 * Checks each device's stored session only in the short window before the saved token expires.
 * A fresh inbuilt-browser session wins; otherwise the user-supplied cookie URL is re-imported.
 * It cannot create a token after logout.
 */
class CustomLiveStreamRenewalWorker(
    context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {
    companion object {
        private const val WORK_NAME = "custom_live_stream_renewal_work"
        private const val WORK_NAME_NOW = "custom_live_stream_renewal_now"
        private const val WORK_TAG = "custom_live_stream_renewal_work"
        private const val PRE_EXPIRY_WINDOW_MS = 10 * 60_000L
        private const val FALLBACK_DELAY_MS = 2 * 60_000L
        private const val REQUEST_CODE = 7391

        private fun networkConstraints() = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        private fun alarmPendingIntent(context: Context): PendingIntent? =
            PendingIntentCompat.getBroadcast(
                context,
                REQUEST_CODE,
                Intent(context, CustomLiveStreamRenewalAlarmReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                false,
            )

        private fun scheduleAlarm(context: Context, triggerAt: Long) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: return
            val pendingIntent = alarmPendingIntent(context) ?: return
            try {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                        alarmManager.setExactAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP,
                            triggerAt,
                            pendingIntent,
                        )
                    else -> alarmManager.setExact(
                        AlarmManager.RTC_WAKEUP,
                        triggerAt,
                        pendingIntent,
                    )
                }
            } catch (_: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAt,
                        pendingIntent,
                    )
                } else {
                    alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                }
            }
        }

        private fun cancelAlarm(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: return
            val pendingIntent = alarmPendingIntent(context) ?: return
            runCatching { alarmManager.cancel(pendingIntent) }
        }

        fun enqueueNow(context: Context?) {
            if (context == null || !CustomLiveStreamVisibility.isEnabled(context)) return
            val request = OneTimeWorkRequestBuilder<CustomLiveStreamRenewalWorker>()
                .addTag(WORK_TAG)
                .setConstraints(networkConstraints())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME_NOW,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        /** Retries shortly before expiry when only a browser session is available. */
        private fun scheduleRetry(context: Context, expiry: Long) {
            val remaining = expiry - System.currentTimeMillis()
            if (remaining <= 0L || !CustomLiveStreamVisibility.isEnabled(context)) return
            val delay = (remaining / 2)
                .coerceAtMost(FALLBACK_DELAY_MS)
                .coerceAtLeast(30_000L)
            val request = OneTimeWorkRequestBuilder<CustomLiveStreamRenewalWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .addTag(WORK_TAG)
                .setConstraints(networkConstraints())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME_NOW,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        fun enqueue(context: Context?) {
            if (context == null) return
            val workManager = WorkManager.getInstance(context)
            workManager.cancelUniqueWork(WORK_NAME)
            workManager.cancelUniqueWork(WORK_NAME_NOW)
            cancelAlarm(context)
            if (!CustomLiveStreamVisibility.isEnabled(context)) return

            val expiry = CustomLiveStreamSession.sessionExpiresAt.takeIf { it > 0L }
                ?: CustomLiveStreamSession.guestTokenExpiresAt
            if (expiry <= 0L) return
            val delay = (expiry - System.currentTimeMillis() - PRE_EXPIRY_WINDOW_MS)
                .coerceAtLeast(0L)
            val triggerAt = System.currentTimeMillis() + delay

            val request = OneTimeWorkRequestBuilder<CustomLiveStreamRenewalWorker>()
                .setInitialDelay(delay + FALLBACK_DELAY_MS, TimeUnit.MILLISECONDS)
                .addTag(WORK_TAG)
                .setConstraints(networkConstraints())
                .build()
            workManager.enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
            scheduleAlarm(context, triggerAt)
        }
    }

    private fun hasFreshToken(): Boolean {
        val token = CustomLiveStreamApi.userToken()
        return token.isNotBlank() &&
            !CustomLiveStreamApi.isExpiredToken(token) &&
            !CustomLiveStreamApi.isGuestToken(token)
    }

    override suspend fun doWork(): Result {
        if (!CustomLiveStreamVisibility.isEnabled(applicationContext)) return Result.success()

        val now = System.currentTimeMillis()
        CustomLiveStreamSession.restoreCookies()
        CustomLiveStreamSession.captureCookies()

        val expiry = CustomLiveStreamSession.sessionExpiresAt
        val inRefreshWindow = expiry <= 0L || now >= expiry - PRE_EXPIRY_WINDOW_MS
        if (hasFreshToken() && !inRefreshWindow) {
            enqueue(applicationContext)
            return Result.success()
        }
        // The site may have refreshed the browser session already. Keep it only if it moved
        // safely past the refresh window; otherwise fall through to the saved URL.
        if (hasFreshToken() && expiry > now + PRE_EXPIRY_WINDOW_MS) {
            enqueue(applicationContext)
            return Result.success()
        }

        // Guest (non-login) sessions renew proactively before expiry, mirroring
        // the account flow: mint a fresh guest token inside the refresh window
        // so stale guest sessions never accumulate into server-side limit or
        // internal-server-error responses. Account sessions are untouched.
        if (!hasFreshToken()) {
            val guestExpiry = CustomLiveStreamSession.guestTokenExpiresAt
            if (guestExpiry <= 0L || now >= guestExpiry - PRE_EXPIRY_WINDOW_MS) {
                val freshGuest = runCatching {
                    CustomLiveStreamApi.guestToken(force = true)
                }.getOrDefault("")
                if (freshGuest.isNotBlank()) {
                    CustomLiveStreamProvider.invalidateCaches()
                    enqueue(applicationContext)
                    return Result.success()
                }
            } else {
                enqueue(applicationContext)
                return Result.success()
            }
        }

        // No saved URL is required: the site rotates its own token when its home page is
        // loaded with the saved cookies. Capture that rotation before falling back to URLs.
        if (!hasFreshToken() || inRefreshWindow) {
            val refreshed = CustomLiveStreamCookieRefresher.refresh(applicationContext)
            if (refreshed && hasFreshToken()) {
                val nextExpiry = CustomLiveStreamSession.sessionExpiresAt
                if (nextExpiry > System.currentTimeMillis() + PRE_EXPIRY_WINDOW_MS) {
                    CustomLiveStreamSession.restoreCookies()
                    CustomLiveStreamProvider.invalidateCaches()
                    enqueue(applicationContext)
                    return Result.success()
                }
            }
        }

        val urls = CustomLiveStreamSession.renewalUrls()
        if (urls.isEmpty()) {
            scheduleRetry(applicationContext, expiry)
            return Result.success()
        }

        for (candidate in urls) {
            CustomLiveStreamSession.clearStaleSessionCookies()
            runCatching {
                BrowserSessionBackup.importCustomLiveCookieUrl(applicationContext, candidate)
            }
            CustomLiveStreamSession.captureCookies()
            if (hasFreshToken() &&
                CustomLiveStreamSession.sessionExpiresAt > System.currentTimeMillis() +
                    PRE_EXPIRY_WINDOW_MS
            ) {
                break
            }
        }

        if (hasFreshToken()) {
            CustomLiveStreamSession.restoreCookies()
            CustomLiveStreamProvider.invalidateCaches()
            val nextExpiry = CustomLiveStreamSession.sessionExpiresAt
            if (nextExpiry > System.currentTimeMillis() + PRE_EXPIRY_WINDOW_MS) {
                enqueue(applicationContext)
            } else {
                scheduleRetry(applicationContext, nextExpiry)
            }
        } else {
            scheduleRetry(applicationContext, expiry)
        }
        return Result.success()
    }
}
