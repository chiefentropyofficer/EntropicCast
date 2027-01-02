package com.entropic.cast.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.entropic.cast.log.SessionTimeline
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Foreground service that must be started (with the mediaProjection foreground service
 * type) before calling MediaProjectionManager.getMediaProjection() — an Android 10+
 * platform requirement on every version EntropicCast supports (API 30–36).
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
        val gen = intent?.getLongExtra(EXTRA_START_GEN, 0L) ?: 0L
        val notification = buildNotification()
        try {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            SessionTimeline.state("CAPTURE_SVC", "Foreground service active (mediaProjection, gen=$gen)")
            var minGen = 0L
            synchronized(stateLock) {
                if (gen >= minRequiredGen) {
                    if (gen >= readyGen) readyGen = gen
                    isForeground = true
                }
                if (gen >= activeGen) activeGen = gen
                minGen = minRequiredGen
                releaseWaitersLocked(readyGen)
            }
            if (gen < minGen) {
                // P-3: this start raced a stop()/timeout — minRequiredGen already moved past
                // us, so no caller is waiting and no mirroring will ever attach to this
                // instance. stopSelf() immediately or the "Mirroring screen" notification
                // lingers forever with nothing behind it.
                SessionTimeline.state("CAPTURE_SVC", "Stopping orphaned foreground start (gen=$gen < min=$minGen)")
                stopSelf()
            }
        } catch (t: Throwable) {
            SessionTimeline.err("CAPTURE_SVC", "startForeground failed", t)
            synchronized(stateLock) {
                if (gen >= minRequiredGen) isForeground = false
                releaseWaitersLocked(gen)
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            if (activeGen < minRequiredGen) {
                // Stopping an older session's FGS; do not wake waiters for a newer generation.
                releaseWaitersLocked(activeGen)
            } else {
                isForeground = false
                releaseWaitersLocked(activeGen)
            }
        }
        SessionTimeline.state("CAPTURE_SVC", "Foreground service destroyed")
        super.onDestroy()
    }

    private fun ensureChannel() {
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

    private fun buildNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("EntropicCast")
            .setContentText("Mirroring screen to wireless display")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()

    companion object {
        private const val CHANNEL_ID = "entropic_cast_capture"
        private const val NOTIF_ID = 7101
        private const val EXTRA_START_GEN = "com.entropic.cast.EXTRA_START_GEN"

        private val stateLock = Any()
        private var isForeground: Boolean = false
        private var nextGen: Long = 0L
        private var activeGen: Long = 0L
        private var readyGen: Long = 0L
        private var minRequiredGen: Long = 0L
        private val waiters = ArrayList<Pair<Long, CountDownLatch>>()

        private fun releaseWaitersLocked(upToGen: Long) {
            val it = waiters.iterator()
            while (it.hasNext()) {
                val (gen, latch) = it.next()
                if (gen <= upToGen) {
                    latch.countDown()
                    it.remove()
                }
            }
        }

        /**
         * Starts the foreground service and blocks up to [timeoutMs] until a matching
         * startForeground() call completes so getMediaProjection() is legal.
         */
        fun startAndAwait(context: Context, timeoutMs: Long = 3_000L): Boolean {
            // R6 (L-15): the fast path is checked under the ownership transition lock —
            // a dying session's (ownership release -> stop) pair must complete (or not
            // have started) before this trusts the current foreground state. After our
            // caller's CaptureOwnership.acquire, any concurrent stop() sees our
            // registration and no-ops, so this check is the only window that mattered.
            val fastPathOk = synchronized(CaptureOwnership.PROCESS.transitionLock) {
                synchronized(stateLock) {
                    isForeground && readyGen >= minRequiredGen
                }
            }
            if (fastPathOk) return true
            val myGen: Long
            val latch: CountDownLatch
            synchronized(stateLock) {
                myGen = ++nextGen
                latch = CountDownLatch(1)
                waiters.add(myGen to latch)
            }
            val intent = Intent(context, ScreenCaptureService::class.java).putExtra(EXTRA_START_GEN, myGen)
            try {
                context.startForegroundService(intent)
            } catch (t: Throwable) {
                synchronized(stateLock) {
                    waiters.removeAll { it.second === latch }
                }
                SessionTimeline.err("CAPTURE_SVC", "Failed to start foreground service", t)
                return false
            }
            val signaled = try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                false
            }
            val ok = synchronized(stateLock) {
                waiters.removeAll { it.second === latch }
                signaled && isForeground && readyGen >= myGen
            }
            if (!ok) {
                stopIfCurrent(context, myGen)
            }
            return ok
        }

        private fun stopIfCurrent(context: Context, gen: Long) {
            val shouldStop = synchronized(stateLock) {
                if (nextGen == gen) {
                    isForeground = false
                    minRequiredGen = nextGen + 1
                    true
                } else {
                    false
                }
            }
            if (shouldStop) {
                runCatching {
                    context.stopService(Intent(context, ScreenCaptureService::class.java))
                }
            }
        }

        /**
         * Stops the foreground service when no capture sessions remain active.
         *
         * Precondition: callers MUST hold [CaptureOwnership.PROCESS]'s `transitionLock` across
         * the `(release -> stop)` pair so a concurrent [startAndAwait] fast path cannot observe
         * stale foreground state in between.
         */
        internal fun stop(context: Context) {
            val activeSessions = CaptureOwnership.PROCESS.activeCount
            if (activeSessions > 0) {
                // H-5 defense in depth: another live capture session still requires this
                // foreground service (a second consented projection auto-stops the first on
                // Android 14+, and the dying session must not take the FGS down with it).
                // The last session's release reaches count 0 and stops the service here.
                SessionTimeline.state(
                    "CAPTURE_SVC",
                    "stop() skipped — $activeSessions capture session(s) still active"
                )
                return
            }
            synchronized(stateLock) {
                // Invalidate current foreground state immediately so a back-to-back
                // startAndAwait waits for a fresh onStartCommand instead of trusting stale state.
                isForeground = false
                minRequiredGen = nextGen + 1
            }
            runCatching {
                context.stopService(Intent(context, ScreenCaptureService::class.java))
            }
        }
    }
}
