package dev.spofify.mobile.designsystem

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect

/** Refresh visible dates and deadlines on resume, including manual clock and zone changes. */
@Composable
internal fun CivilClockEffect(visible: Boolean, onChange: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val update by rememberUpdatedState(onChange)
    LifecycleResumeEffect(visible, context) {
        val receiver = if (visible) object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { update() }
        } else null
        if (receiver != null) {
            ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            update()
        }
        onPauseOrDispose { if (receiver != null) context.unregisterReceiver(receiver) }
    }
}
