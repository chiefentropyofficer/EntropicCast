package com.entropic.cast.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles 1-tap `com.entropic.cast.action.STOP_CAST` broadcasts from EntropicUI's top rail.
 */
class CastStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != CastBridgeContract.ACTION_STOP_CAST) return
        // stopCast joins the capture-hub teardown thread (up to ~1.5s); keep it off the main
        // thread and hold the broadcast alive via goAsync() until the work finishes.
        val pending = goAsync()
        Thread({
            try {
                CastBridgeRuntime.stopCast(context, "Stopped from EntropicUI rail")
            } finally {
                pending.finish()
            }
        }, "cast-stop-rail").apply { isDaemon = true; start() }
    }
}
