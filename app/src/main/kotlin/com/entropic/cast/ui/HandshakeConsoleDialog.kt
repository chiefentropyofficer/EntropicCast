package com.entropic.cast.ui

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.entropic.cast.probe.HandshakeTester

/**
 * Floating console dialog that runs HandshakeTester live, prints every byte/reply,
 * and saves the full timestamped log to /Downloads.
 */
object HandshakeConsoleDialog {

    fun show(context: Context, targetHost: String) {
        val mainHandler = Handler(Looper.getMainLooper())
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = EntropicCastTheme.cardDrawable(
                context,
                EntropicCastTheme.SURFACE,
                EntropicCastTheme.CYAN,
                radiusDp = 14f,
                strokeDp = 1.25f
            )
            setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(context).apply {
            text = "Handshake Console"
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val statusBadge = EntropicCastTheme.makeBadge(context, "RUNNING", EntropicCastTheme.AMBER, EntropicCastTheme.BG)
        headerRow.addView(statusBadge)
        panel.addView(headerRow)

        val pathLabel = TextView(context).apply {
            text = "Saving to /Downloads on completion..."
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(4); bottomMargin = context.dp(8) }
        }
        panel.addView(pathLabel)

        val scroll = ScrollView(context).apply {
            background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.SHELL_BG, EntropicCastTheme.BORDER, 8f)
            val hPx = (context.resources.displayMetrics.heightPixels * 0.56f).toInt()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, hPx)
        }
        val consoleText = TextView(context).apply {
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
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
            text = "COPY"
            setTextColor(EntropicCastTheme.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            paint.isFakeBoldText = true
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
            background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.BORDER, 8f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = context.dp(8) }
            setOnClickListener {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("EntropicCast Handshake", fullReport.ifBlank { sb.toString() }))
                text = "COPIED"
            }
        }
        btnRow.addView(copyBtn)

        btnRow.addView(TextView(context).apply {
            text = "CLOSE"
            setTextColor(EntropicCastTheme.BG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            paint.isFakeBoldText = true
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
            background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.CYAN, EntropicCastTheme.CYAN, 8f)
            setOnClickListener { dialog.dismiss() }
        })
        panel.addView(btnRow)

        dialog.setContentView(panel)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.72f)
            val wPx = (context.resources.displayMetrics.widthPixels * 0.94f).toInt()
            setLayout(wPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()

        Thread {
            HandshakeTester.run(
                context = context.applicationContext,
                targetHost = targetHost,
                onLine = { line ->
                    mainHandler.post {
                        sb.appendLine(line)
                        consoleText.text = sb.toString()
                        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                    }
                },
                onComplete = { savedName, report ->
                    mainHandler.post {
                        fullReport = report
                        statusBadge.text = if (savedName.startsWith("FAILED")) "ERR" else "SAVED"
                        statusBadge.setTextColor(
                            if (savedName.startsWith("FAILED")) EntropicCastTheme.CRIMSON else EntropicCastTheme.EMERALD
                        )
                        pathLabel.text = "Saved: /Downloads/$savedName"
                    }
                }
            )
        }.start()
    }
}
