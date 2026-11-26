package com.lagradost.cloudstream3.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Exact-alarm trigger for the pre-expiry custom live stream session check. */
class CustomLiveStreamRenewalAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        CustomLiveStreamRenewalWorker.enqueueNow(context.applicationContext)
    }
}
