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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owns the on-screen diagnostic log ring buffer, SessionTimeline forwarding,
 * run snapshot formatting, and master-log badge feedback extracted from
 * [MainActivity] (Spec v7 Phase 3D, D14).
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
                badge.text = if (ok) "MASTER LOG OK" else "LOG ERR"
                badge.setTextColor(if (ok) EntropicCastTheme.EMERALD else EntropicCastTheme.CRIMSON)
                if (tag == "MANUAL_EXPORT") {
                    // WS6 quirk: the badge never reset, so every save after the
                    // first looked like a no-op and got hammered (three identical
                    // MANUAL_EXPORT entries in one session). Toast the result and
                    // reset the badge so the next save is visibly a new event.
                    Toast.makeText(
                        context,
                        if (ok) "Master log saved to Downloads" else "Log save failed",
                        Toast.LENGTH_SHORT
                    ).show()
                    mainHandler.postDelayed({
                        badge.text = "MASTER LOG"
                        badge.setTextColor(EntropicCastTheme.EMERALD)
                    }, 2500)
                }
            }
        }
    }

    companion object {
        private const val MAX_LOG_LINES = 300
    }
}
