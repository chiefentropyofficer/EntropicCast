package com.entropic.cast.ui

import android.content.Context
import android.graphics.Typeface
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
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens

/**
 * TV screen observation marker bar aligned to ENTROPIC // DATUM styling.
 */
object TvScreenMarkerBar {

    fun build(
        context: Context,
        onLog: (ProbeLogEntry) -> Unit,
        onMarkerRecorded: ((stateName: String, kb: String) -> Unit)? = null
    ): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = DatumDrawables.hairlineBorder(context, DatumTokens.GROUND, bottom = true)
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(context).apply {
            text = "Optional KB readout"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val kbInput = EditText(context).apply {
            hint = "KB"
            inputType = InputType.TYPE_CLASS_NUMBER
            setHintTextColor(DatumTokens.INK_MUTED)
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            background = DatumDrawables.recessedWell(context)
            setPadding(context.dp(8), dp(context, 6), context.dp(8), dp(context, 6))
            layoutParams = LinearLayout.LayoutParams(context.dp(88), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        headerRow.addView(kbInput)
        root.addView(headerRow)

        val markers = listOf(
            Triple("Picture", "PICTURE", DatumTokens.PROVEN),
            Triple("Smeared", "SMEARED", DatumTokens.CAUTION),
            Triple("Buffer", "BUFFERING", DatumTokens.CAUTION),
            Triple("Frozen", "FROZEN", DatumTokens.SIGNAL),
            Triple("Black", "BLACK", DatumTokens.INK_SECONDARY),
            Triple("Error", "ERROR", DatumTokens.STOP)
        )
        for (rowMarkers in markers.chunked(3)) {
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(8) }
            }
            for ((index, triple) in rowMarkers.withIndex()) {
                val (label, stateName, color) = triple
                val btn = TextView(context).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextColor(color)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = EntropicCastTheme.FONT_MEDIUM
                    setPadding(context.dp(6), context.dp(9), context.dp(6), context.dp(9))
                    background = DatumDrawables.flatPlate(context, DatumTokens.PLATE, DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index > 0) leftMargin = context.dp(6)
                    }
                    setOnClickListener {
                        val kb = kbInput.text.toString().trim()
                        val kbPart = if (kb.isNotEmpty()) " kb=$kb" else ""
                        val detail = "state=$stateName$kbPart button=${SessionTimeline.activeButton}"
                        SessionTimeline.user("TV_SCREEN", detail)
                        onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "TV_SCREEN", detail))
                        onMarkerRecorded?.invoke(stateName, kb)
                        Toast.makeText(context, "Marked: $label$kbPart", Toast.LENGTH_SHORT).show()
                    }
                }
                btnRow.addView(btn)
            }
            root.addView(btnRow)
        }
        return root
    }

    private fun dp(context: Context, v: Int): Int = DatumTokens.dp(context, v)
}
