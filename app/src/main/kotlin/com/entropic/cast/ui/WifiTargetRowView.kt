package com.entropic.cast.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.entropic.cast.model.WifiTarget

/**
 * Renders Wi-Fi target rows and displays a floating, keyboard-safe passkey dialog
 * anchored cleanly above the soft keyboard so the user can always see what they type.
 */
object WifiTargetRowView {

    fun build(
        context: Context,
        target: WifiTarget,
        onTap: () -> Unit
    ): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            val stroke = if (target.isConnected) EntropicCastTheme.EMERALD else EntropicCastTheme.BORDER
            background = EntropicCastTheme.cardDrawable(context, EntropicCastTheme.SURFACE_ELEVATED, stroke, 10f)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(8) }
            setOnClickListener { onTap() }
        }

        val dotColor = when {
            target.isConnected -> EntropicCastTheme.EMERALD
            target.signalBars >= 3 -> EntropicCastTheme.CYAN
            target.signalBars >= 2 -> EntropicCastTheme.AMBER
            else -> EntropicCastTheme.TEXT_MUTED
        }
        card.addView(View(context).apply {
            background = EntropicCastTheme.dotDrawable(dotColor)
            layoutParams = LinearLayout.LayoutParams(context.dp(9), context.dp(9)).apply {
                marginEnd = context.dp(10)
            }
        })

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
        card.addView(infoCol)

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
        card.addView(
            EntropicCastTheme.makeBadge(context, actionLabel, actionColor, EntropicCastTheme.SURFACE)
        )
        return card
    }

    /**
     * Floating modal dialog positioned near the upper-middle / above the soft keyboard
     * using SOFT_INPUT_ADJUST_RESIZE + Gravity.BOTTOM offset so typing is never obscured.
     */
    fun showPasswordDialog(
        context: Context,
        target: WifiTarget,
        savedPassword: String?,
        onConnect: (password: String) -> Unit,
        onForget: () -> Unit
    ) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = EntropicCastTheme.cardDrawable(
                context,
                EntropicCastTheme.SURFACE,
                EntropicCastTheme.CYAN,
                radiusDp = 14f,
                strokeDp = 1.25f
            )
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(14))
        }

        sheet.addView(TextView(context).apply {
            text = target.ssid
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            paint.isFakeBoldText = true
        })
        sheet.addView(TextView(context).apply {
            text = "${target.bandLabel} • ${target.rssiDbm} dBm • ${target.securityLabel} • Stored locally only if valid"
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(2); bottomMargin = context.dp(12) }
        })

        val pwRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val pwInput = EditText(context).apply {
            hint = "Enter Wi-Fi passphrase"
            setHintTextColor(EntropicCastTheme.TEXT_MUTED)
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setText(savedPassword.orEmpty())
            setSelection(text.length)
            background = EntropicCastTheme.cardDrawable(
                context,
                EntropicCastTheme.BG,
                EntropicCastTheme.BORDER,
                radiusDp = 10f
            )
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dp(8)
            }
        }
        pwRow.addView(pwInput)

        var visible = false
        val toggleBtn = TextView(context).apply {
            text = "SHOW"
            setTextColor(EntropicCastTheme.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            paint.isFakeBoldText = true
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = EntropicCastTheme.cardDrawable(
                context,
                EntropicCastTheme.SURFACE_ELEVATED,
                EntropicCastTheme.BORDER,
                radiusDp = 10f
            )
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
        sheet.addView(pwRow)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(14) }
        }

        if (!savedPassword.isNullOrEmpty()) {
            btnRow.addView(TextView(context).apply {
                text = "FORGET"
                setTextColor(EntropicCastTheme.CRIMSON)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                paint.isFakeBoldText = true
                setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
                background = EntropicCastTheme.cardDrawable(
                    context,
                    EntropicCastTheme.SURFACE_ELEVATED,
                    EntropicCastTheme.CRIMSON,
                    radiusDp = 8f
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = context.dp(8) }
                setOnClickListener {
                    dialog.dismiss()
                    onForget()
                }
            })
        }

        btnRow.addView(TextView(context).apply {
            text = "CANCEL"
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            background = EntropicCastTheme.cardDrawable(
                context,
                EntropicCastTheme.SURFACE_ELEVATED,
                EntropicCastTheme.BORDER,
                radiusDp = 8f
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = context.dp(8) }
            setOnClickListener { dialog.dismiss() }
        })

        btnRow.addView(TextView(context).apply {
            text = "CONNECT & BIND"
            setTextColor(EntropicCastTheme.BG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            paint.isFakeBoldText = true
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
            background = EntropicCastTheme.cardDrawable(
                context,
                EntropicCastTheme.CYAN,
                EntropicCastTheme.CYAN,
                radiusDp = 8f
            )
            setOnClickListener {
                val pw = pwInput.text.toString()
                if (pw.length < 8) {
                    pwInput.error = "WPA passphrase must be at least 8 characters"
                } else {
                    dialog.dismiss()
                    onConnect(pw)
                }
            }
        })
        sheet.addView(btnRow)

        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.65f)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            val widthPx = (context.resources.displayMetrics.widthPixels * 0.94f).toInt()
            setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            attributes = attributes.apply {
                y = context.dp(18) // float cleanly slightly above the keyboard top edge
            }
            @Suppress("DEPRECATION")
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            )
        }
        dialog.show()
        pwInput.requestFocus()
    }
}
