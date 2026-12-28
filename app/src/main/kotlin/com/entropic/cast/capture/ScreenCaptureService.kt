package com.entropic.cast.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.entropic.cast.log.SessionTimeline
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Foreground service required by Android 10–17 before calling
 * MediaProjectionManager.getMediaProjection().
 *
 * Uses zero AndroidX dependencies — pure public Android SDK (API 30–36).
 */
class ScreenCaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
            SessionTimeline.state("CAPTURE_SVC", "Foreground service active (mediaProjection)")
            isForeground = true
        } catch (t: Throwable) {
            SessionTimeline.err("CAPTURE_SVC", "startForeground failed", t)
            isForeground = false
            stopSelf()
        } finally {
            readyLatch.countDown()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isForeground = false
        SessionTimeline.state("CAPTURE_SVC", "Foreground service destroyed")
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Screen Casting",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Active wireless display mirroring session"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("EntropicCast")
            .setContentText("Mirroring screen to wireless display")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "entropic_cast_capture"
        private const val NOTIF_ID = 7101

        @Volatile
        private var isForeground: Boolean = false

        @Volatile
        private var readyLatch: CountDownLatch = CountDownLatch(1)

        /**
         * Starts the foreground service and blocks up to [timeoutMs] until
         * startForeground() has completed so getMediaProjection() is legal.
         */
        fun startAndAwait(context: Context, timeoutMs: Long = 3_000L): Boolean {
            if (isForeground) return true
            readyLatch = CountDownLatch(1)
            val intent = Intent(context, ScreenCaptureService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (t: Throwable) {
                SessionTimeline.err("CAPTURE_SVC", "Failed to start foreground service", t)
                return false
            }
            val signaled = try {
                readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                false
            }
            return signaled && isForeground
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, ScreenCaptureService::class.java))
            }
        }
    }
}
