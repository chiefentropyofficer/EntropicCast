package com.entropic.cast.ui

import android.content.Context
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.entropic.cast.model.WifiTarget

/**
 * Renders one Wi-Fi target row with an inline, Entropic-styled password prompt box
 * whenever the SSID requires a passphrase and the user taps to expand it.
 */
object WifiTargetRowView {

    fun build(
        context: Context,
        target: WifiTarget,
        expanded: Boolean,
        savedPassword: String?,
        onToggleExpand: () -> Unit,
        onConnect: (password: String?) -> Unit,
        onForget: () -> Unit
    ): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val stroke = when {
                target.isConnected -> EntropicCastTheme.EMERALD
                expanded -> EntropicCastTheme.CYAN
                else -> EntropicCastTheme.BORDER
            }
            background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.SURFACE_ELEVATED, stroke, 10f)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(8) }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener {
                if (target.requiresPassword) onToggleExpand() else onConnect(null)
            }
        }

        val dotColor = when {
            target.isConnected -> EntropicCastTheme.EMERALD
            target.signalBars >= 3 -> EntropicCastTheme.CYAN
            target.signalBars >= 2 -> EntropicCastTheme.AMBER
            else -> EntropicCastTheme.TEXT_MUTED
        }
        val dot = View(context).apply {
            background = EntropicCastTheme.dotDrawable(dotColor)
            layoutParams = LinearLayout.LayoutParams(context.dp(9), context.dp(9)).apply {
                marginEnd = context.dp(10)
            }
        }
        header.addView(dot)

        val infoCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        infoCol.addView(TextView(context).apply {
            text = target.ssid
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            paint.isFakeBoldText = true
        })
        val statusSuffix = buildString {
            append("${target.bandLabel} • ${target.rssiDbm} dBm • ${target.securityLabel}")
            if (target.hasSavedPassword) append(" • Saved")
            if (target.isConnected) append(" • Connected")
        }
        infoCol.addView(TextView(context).apply {
            text = statusSuffix
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        header.addView(infoCol)

        val actionLabel = when {
            target.isConnected -> "BOUND"
            target.requiresPassword && target.hasSavedPassword -> "SAVED"
            target.requiresPassword -> "LOCKED"
            else -> "OPEN"
        }
        val actionColor = when {
            target.isConnected -> EntropicCastTheme.EMERALD
            target.hasSavedPassword -> EntropicCastTheme.CYAN
            target.requiresPassword -> EntropicCastTheme.AMBER
            else -> EntropicCastTheme.CYAN
        }
        header.addView(
            EntropicCastTheme.makeBadge(context, actionLabel, actionColor, EntropicCastTheme.SURFACE)
        )
        card.addView(header)

        // Inline beautified password prompt box
        if (expanded && target.requiresPassword) {
            val inlineBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = EntropicCastTheme.cardDrawable(
                    context,
                    EntropicCastTheme.BG,
                    EntropicCastTheme.CYAN_DIM,
                    radiusDp = 8f
                )
                setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(10) }
            }

            inlineBox.addView(TextView(context).apply {
                text = "PASSKEY FOR ${target.ssid.uppercase()} (stored locally only if valid)"
                setTextColor(EntropicCastTheme.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            })

            val pwRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(6) }
            }

            val pwInput = EditText(context).apply {
                hint = "Enter Wi-Fi passphrase"
                setHintTextColor(EntropicCastTheme.TEXT_MUTED)
                setTextColor(EntropicCastTheme.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine(true)
                setText(savedPassword.orEmpty())
                background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.SURFACE, EntropicCastTheme.BORDER, 8f)
                setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = context.dp(8)
                }
            }
            pwRow.addView(pwInput)

            var visible = false
            val toggleBtn = TextView(context).apply {
                text = "SHOW"
                setTextColor(EntropicCastTheme.CYAN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.SURFACE, EntropicCastTheme.BORDER, 8f)
                setOnClickListener {
                    visible = !visible
                    pwInput.inputType = if (visible) {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    } else {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    }
                    pwInput.setSelection(pwInput.text.length)
                    text = if (visible) "HIDE" else "SHOW"
                }
            }
            pwRow.addView(toggleBtn)
            inlineBox.addView(pwRow)

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(8) }
            }

            if (!savedPassword.isNullOrEmpty()) {
                btnRow.addView(TextView(context).apply {
                    text = "FORGET"
                    setTextColor(EntropicCastTheme.CRIMSON)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setPadding(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
                    background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.SURFACE, EntropicCastTheme.CRIMSON, 8f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = context.dp(8) }
                    setOnClickListener { onForget() }
                })
            }

            btnRow.addView(TextView(context).apply {
                text = "CONNECT & BIND"
                setTextColor(EntropicCastTheme.BG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                paint.isFakeBoldText = true
                setPadding(context.dp(14), context.dp(7), context.dp(14), context.dp(7))
                background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.CYAN, EntropicCastTheme.CYAN, 8f)
                setOnClickListener {
                    val pw = pwInput.text.toString()
                    if (pw.length < 8) {
                        pwInput.error = "WPA passphrase must be at least 8 characters"
                    } else {
                        onConnect(pw)
                    }
                }
            })
            inlineBox.addView(btnRow)
            card.addView(inlineBox)
        }

        return card
    }
}
