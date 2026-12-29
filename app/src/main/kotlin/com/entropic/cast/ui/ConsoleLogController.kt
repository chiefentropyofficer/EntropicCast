package com.entropic.cast.ui

import android.content.Context
import android.os.Handler
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.entropic.cast.diag.AuditRunner
import com.entropic.cast.log.LogManager
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owns the on-screen diagnostic log ring buffer, SessionTimeline forwarding,
 * run snapshot formatting, and master-log badge feedback extracted from [MainActivity].
 */
internal class ConsoleLogController(
    context: Context,
    private val mainHandler: Handler,
    private val isAlive: () -> Boolean = { true }
) {
    private val appContext = context.applicationContext
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val logLines = ArrayDeque<String>()
    private var flushScheduled = false
    private var pendingDiagText: TextView? = null
    private var pendingDiagScroll: ScrollView? = null

    private val flushRunnable = Runnable {
        flushScheduled = false
        if (!isAlive()) return@Runnable
        val tv = pendingDiagText ?: return@Runnable
        val sc = pendingDiagScroll
        tv.text = logLines.joinToString("\n")
        sc?.post { if (isAlive()) sc.fullScroll(View.FOCUS_DOWN) }
    }

    fun append(
        entry: ProbeLogEntry,
        audit: AuditRunner,
        diagText: TextView,
        diagScroll: ScrollView
    ) {
        val ts = timeFmt.format(Date(entry.timestampMs))
        val line = "[$ts] [${entry.level.name}] ${entry.tag}: ${entry.message}"
        logLines.addLast(line)
        audit.record(line)
        when (entry.level) {
            ProbeLevel.FAIL -> SessionTimeline.err(entry.tag, entry.message)
            else -> SessionTimeline.state(entry.tag, "[${entry.level.name}] ${entry.message}")
        }
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        pendingDiagText = diagText
        pendingDiagScroll = diagScroll
        if (!flushScheduled) {
            flushScheduled = true
            mainHandler.postDelayed(flushRunnable, REDRAW_COALESCE_MS)
        }
    }

    fun buildSnapshot(linkInfo: CharSequence, encoderInfo: CharSequence): String = buildString {
        appendLine("=== EntropicCast Run Snapshot ===")
        appendLine(linkInfo)
        appendLine(encoderInfo)
        appendLine("--- Log Lines ---")
        for (l in logLines) appendLine(l)
    }

    fun appendToMasterLog(tag: String, content: String, badge: TextView?) {
        LogManager.appendToMasterLog(appContext, tag, content) { ok, detail ->
            if (badge == null) return@appendToMasterLog
            mainHandler.post {
                if (!isAlive()) return@post
                val inDownloads = ok && detail.contains("/Downloads/")
                val fg = when {
                    !ok -> DatumTokens.STOP
                    inDownloads -> DatumTokens.PROVEN
                    else -> DatumTokens.CAUTION
                }
                badge.text = when {
                    !ok -> "Log err"
                    inDownloads -> "Log saved"
                    else -> "Log local"
                }
                badge.setTextColor(fg)
                badge.background = DatumDrawables.flatPlate(appContext, DatumTokens.WELL, fg, DatumTokens.RADIUS_WELL_DP)
                if (tag == "MANUAL_EXPORT") {
                    Toast.makeText(
                        badge.context,
                        detail.ifBlank { if (ok) "Master log saved" else "Log save failed" },
                        Toast.LENGTH_SHORT
                    ).show()
                    resetBadgeRunnable?.let { mainHandler.removeCallbacks(it) }
                    val r = Runnable {
                        if (!isAlive()) return@Runnable
                        badge.text = "Log idle"
                        badge.setTextColor(DatumTokens.INK_SECONDARY)
                        badge.background = DatumDrawables.flatPlate(
                            appContext, DatumTokens.WELL, DatumTokens.INK_SECONDARY, DatumTokens.RADIUS_WELL_DP
                        )
                    }
                    resetBadgeRunnable = r
                    mainHandler.postDelayed(r, 2500)
                }
            }
        }
    }

    private var resetBadgeRunnable: Runnable? = null

    fun clear() {
        mainHandler.removeCallbacks(flushRunnable)
        resetBadgeRunnable?.let { mainHandler.removeCallbacks(it) }
        resetBadgeRunnable = null
        flushScheduled = false
        pendingDiagText = null
        pendingDiagScroll = null
    }

    companion object {
        private const val MAX_LOG_LINES = 300
        private const val REDRAW_COALESCE_MS = 80L
    }
}
