package com.entropic.cast.ui

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.entropic.cast.probe.HandshakeTester
import com.entropic.cast.ui.datum.DatumAnchors
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens

/**
 * DATUM-aligned console dialog anchored below Band 1 (zero dim) that runs HandshakeTester live.
 */
object HandshakeConsoleDialog {

    fun show(context: Context, targetHost: String, dlnaPort: Int = 60099): Dialog {
        val mainHandler = Handler(Looper.getMainLooper())
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dismissed = java.util.concurrent.atomic.AtomicBoolean(false)
        dialog.setOnDismissListener { dismissed.set(true) }

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = DatumDrawables.flatPlate(
                context = context,
                bgColor = DatumTokens.PLATE,
                borderColor = DatumTokens.RULE_ACTIVE,
                radiusDp = DatumTokens.RADIUS_WELL_DP
            )
            setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(context).apply {
            text = "Handshake console"
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val statusBadge = EntropicCastTheme.makeBadge(context, "Running", DatumTokens.CAUTION, DatumTokens.WELL)
        headerRow.addView(statusBadge)
        panel.addView(headerRow)

        val pathLabel = TextView(context).apply {
            text = "Saving to /Downloads on completion..."
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(4); bottomMargin = context.dp(8) }
        }
        panel.addView(pathLabel)

        val scroll = ScrollView(context).apply {
            background = DatumDrawables.recessedWell(context)
            val hPx = (context.resources.displayMetrics.heightPixels * 0.54f).toInt()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, hPx)
        }
        val consoleText = TextView(context).apply {
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
        }
        scroll.addView(consoleText)
        panel.addView(scroll)

        var fullReport = ""
        val sb = StringBuilder()

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(10) }
        }
        val copyBtn = TextView(context).apply {
            text = "Copy"
            setTextColor(DatumTokens.SIGNAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
            background = DatumDrawables.flatPlate(context, DatumTokens.PLATE_HOVER, DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = context.dp(8) }
            setOnClickListener {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@setOnClickListener
                cm.setPrimaryClip(ClipData.newPlainText("EntropicCast Handshake", fullReport.ifBlank { sb.toString() }))
                text = "Copied"
            }
        }
        btnRow.addView(copyBtn)

        btnRow.addView(TextView(context).apply {
            text = "Close"
            setTextColor(DatumTokens.GROUND)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
            background = DatumDrawables.flatPlate(context, DatumTokens.SIGNAL, DatumTokens.SIGNAL, DatumTokens.RADIUS_WELL_DP)
            setOnClickListener { dialog.dismiss() }
        })
        panel.addView(btnRow)

        dialog.setContentView(panel)
        DatumAnchors.anchorDialogBelowSpine(dialog, context, wrapHeight = true)
        dialog.show()

        val appCtx = context.applicationContext
        Thread({
            HandshakeTester.run(
                context = appCtx,
                targetHost = targetHost,
                dlnaPort = dlnaPort,
                isCancelled = { dismissed.get() },
                onLine = { line ->
                    mainHandler.post {
                        if (dismissed.get() || !dialog.isShowing) return@post
                        sb.appendLine(line)
                        consoleText.text = sb.toString()
                        scroll.post { if (!dismissed.get()) scroll.fullScroll(View.FOCUS_DOWN) }
                    }
                },
                onComplete = { savedName, report ->
                    mainHandler.post {
                        if (dismissed.get() || !dialog.isShowing) return@post
                        fullReport = report
                        val failed = savedName.startsWith("FAILED")
                        statusBadge.text = if (failed) "Error" else "Saved"
                        val fg = if (failed) DatumTokens.STOP else DatumTokens.PROVEN
                        statusBadge.setTextColor(fg)
                        statusBadge.background = DatumDrawables.flatPlate(
                            appCtx, DatumTokens.WELL, fg, DatumTokens.RADIUS_WELL_DP
                        )
                        pathLabel.text = if (failed) {
                            "Save failed: $savedName"
                        } else {
                            "Saved: /Downloads/$savedName"
                        }
                    }
                }
            )
        }, "handshake-console").apply { isDaemon = true; start() }
        return dialog
    }
}
