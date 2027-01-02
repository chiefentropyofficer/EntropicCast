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
    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    }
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
        val ts = timeFmt.get()!!.format(Date(entry.timestampMs))
        val line = "[$ts] [${entry.level.name}] ${entry.tag}: ${entry.message}"
        appendFormattedLine(line, diagText, diagScroll)
        audit.record(line)
        when (entry.level) {
            ProbeLevel.FAIL -> SessionTimeline.err(entry.tag, entry.message)
            else -> SessionTimeline.state(entry.tag, "[${entry.level.name}] ${entry.message}")
        }
    }

    /**
     * Mirrors select wire-level [SessionTimeline.TimelineEvent]s (HTTP, SOAP, TCP, AirPlay,
     * CaptureHub, 8-slot IR) directly into the live Home console without duplicating ProbeLogEntry rows.
     */
    fun appendWireEvent(
        evt: SessionTimeline.TimelineEvent,
        diagText: TextView,
        diagScroll: ScrollView
    ) {
        if (evt.tag !in MIRRORED_WIRE_TAGS) return
        val detail = if (evt.detail.length > MAX_WIRE_DETAIL_CHARS) {
            evt.detail.take(MAX_WIRE_DETAIL_CHARS) + "..."
        } else {
            evt.detail
        }
        val wallShort = evt.wallTime.substringAfter(' ').substringBefore('.')
        val line = "[$wallShort] [${evt.dir.name}] ${evt.tag}: $detail"
        appendFormattedLine(line, diagText, diagScroll)
    }

    private fun appendFormattedLine(line: String, diagText: TextView, diagScroll: ScrollView) {
        logLines.addLast(line)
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
                        appContext,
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
        private const val MAX_LOG_LINES = 400
        private const val REDRAW_COALESCE_MS = 80L
        private const val MAX_WIRE_DETAIL_CHARS = 240
        private val MIRRORED_WIRE_TAGS = setOf(
            "CONDUIT_IR",
            "CAPTURE_HUB_START",
            "CAPTURE_ATTACH",
            "CAPTURE_REVOKED",
            "SOAP_RESP",
            "SOAP_ERR",
            "DLNA_NO_FETCH",
            "DLNA_STATE",
            "HTTP_REQ",
            "HTTP_RESP",
            "TCP_CLOSE",
            "AIRPLAY_CODEC",
            "AIRPLAY_7100_RX"
        )
    }
}
