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
    private val context: Context,
    private val mainHandler: Handler
) {
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val logLines = ArrayDeque<String>()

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
        diagText.text = logLines.joinToString("\n")
        diagScroll.post { diagScroll.fullScroll(View.FOCUS_DOWN) }
    }

    fun buildSnapshot(linkInfo: CharSequence, encoderInfo: CharSequence): String = buildString {
        appendLine("=== EntropicCast Run Snapshot ===")
        appendLine(linkInfo)
        appendLine(encoderInfo)
        appendLine("--- Log Lines ---")
        for (l in logLines) appendLine(l)
    }

    fun appendToMasterLog(tag: String, content: String, badge: TextView) {
        LogManager.appendToMasterLog(context, tag, content) { ok, _ ->
            mainHandler.post {
                val fg = if (ok) DatumTokens.PROVEN else DatumTokens.STOP
                badge.text = if (ok) "Log saved" else "Log err"
                badge.setTextColor(fg)
                badge.background = DatumDrawables.flatPlate(context, DatumTokens.WELL, fg, DatumTokens.RADIUS_WELL_DP)
                if (tag == "MANUAL_EXPORT") {
                    Toast.makeText(
                        context,
                        if (ok) "Master log saved to Downloads" else "Log save failed",
                        Toast.LENGTH_SHORT
                    ).show()
                    mainHandler.postDelayed({
                        badge.text = "Log idle"
                        badge.setTextColor(DatumTokens.INK_SECONDARY)
                        badge.background = DatumDrawables.flatPlate(
                            context, DatumTokens.WELL, DatumTokens.INK_SECONDARY, DatumTokens.RADIUS_WELL_DP
                        )
                    }, 2500)
                }
            }
        }
    }

    companion object {
        private const val MAX_LOG_LINES = 300
    }
}
