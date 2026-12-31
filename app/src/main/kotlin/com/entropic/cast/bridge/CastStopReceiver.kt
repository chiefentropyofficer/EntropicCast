package com.entropic.cast.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles 1-tap `com.entropic.cast.action.STOP_CAST` broadcasts from EntropicUI's top rail.
 */
class CastStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == CastBridgeContract.ACTION_STOP_CAST) {
            CastBridgeRuntime.stopCast(context, "Stopped from EntropicUI rail")
        }
    }
}
