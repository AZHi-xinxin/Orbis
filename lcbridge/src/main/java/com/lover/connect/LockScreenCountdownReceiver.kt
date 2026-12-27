package com.lover.connect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class LockScreenCountdownReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val sessionId = intent.getLongExtra(EXTRA_LOCK_SESSION_ID, -1L)
        if (sessionId <= 0L) return
        when (intent.action) {
            ACTION_CANCEL_PENDING_LOCK -> AndroidCompanionLockScreen.cancel(context, sessionId)
            ACTION_LOCK_NOW_PENDING_LOCK -> AndroidCompanionLockScreen.lockNowFromCountdown(context, sessionId)
        }
    }
}
