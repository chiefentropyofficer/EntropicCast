package com.entropic.cast.ui

import android.content.Context
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry

/**
 * TV screen observation marker bar (EntropicCast Spec v5 Section 10.2).
 * Stamps Picture, Buffering, Frozen, Black, Error plus an optional KB figure
 * directly into the unified [SessionTimeline].
 */
object TvScreenMarkerBar {

    fun build(context: Context, onLog: (ProbeLogEntry) -> Unit): View {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val title = TextView(context).apply {
            text = "TV SCREEN MARKERS"
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val kbInput = EditText(context).apply {
            hint = "KB"
            inputType = InputType.TYPE_CLASS_NUMBER
            setHintTextColor(EntropicCastTheme.TEXT_MUTED)
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setSingleLine(true)
            background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.BG, EntropicCastTheme.BORDER, 6f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(dp(84), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        headerRow.addView(title)
        headerRow.addView(kbInput)
        root.addView(headerRow)

        val markers = listOf(
            "PICTURE" to EntropicCastTheme.EMERALD,
            "SMEARED" to EntropicCastTheme.AMBER,
            "BUFFER" to EntropicCastTheme.AMBER,
            "FROZEN" to EntropicCastTheme.CYAN,
            "BLACK" to EntropicCastTheme.TEXT_SECONDARY,
            "ERROR" to EntropicCastTheme.CRIMSON
        )
        for (rowMarkers in markers.chunked(3)) {
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            for ((index, pair) in rowMarkers.withIndex()) {
                val (label, color) = pair
                val btn = TextView(context).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextColor(color)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.BORDER, 6f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index > 0) leftMargin = dp(4)
                    }
                    setOnClickListener {
                        val kb = kbInput.text.toString().trim()
                        val kbPart = if (kb.isNotEmpty()) " kb=$kb" else ""
                        val stateName = if (label == "BUFFER") "BUFFERING" else label
                        val detail = "state=$stateName$kbPart button=${SessionTimeline.activeButton}"
                        SessionTimeline.user("TV_SCREEN", detail)
                        onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "TV_SCREEN", detail))
                        Toast.makeText(context, "Marked: $stateName$kbPart", Toast.LENGTH_SHORT).show()
                    }
                }
                btnRow.addView(btn)
            }
            root.addView(btnRow)
        }
        return root
    }
}
