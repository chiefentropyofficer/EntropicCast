package com.entropic.cast.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.entropic.cast.model.WifiTarget
import com.entropic.cast.ui.datum.DatumAnchors
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens

/**
 * DATUM-aligned Wi-Fi target hairline rows and zero-dim keyboard-safe passkey dialog.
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
            background = if (target.isConnected) {
                DatumDrawables.selectionRow(
                    context = context,
                    bgColor = DatumTokens.PLATE,
                    signalWash = Color.TRANSPARENT,
                    signalColor = DatumTokens.PROVEN,
                    bottomRuleColor = DatumTokens.RULE
                )
            } else {
                DatumDrawables.hairlineBorder(
                    context = context,
                    bgColor = DatumTokens.GROUND,
                    bottom = true,
                    ruleColor = DatumTokens.RULE
                )
            }
            setPadding(context.dp(14), context.dp(11), context.dp(14), context.dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onTap() }
        }

        val pipColor = when {
            target.isConnected -> DatumTokens.PROVEN
            target.signalBars >= 3 -> DatumTokens.SIGNAL
            target.signalBars >= 2 -> DatumTokens.CAUTION
            else -> DatumTokens.INK_MUTED
        }
        card.addView(View(context).apply {
            background = DatumDrawables.squarePip(context, pipColor)
            layoutParams = LinearLayout.LayoutParams(context.dp(8), context.dp(8)).apply {
                marginEnd = context.dp(10)
            }
        })

        val infoCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        infoCol.addView(TextView(context).apply {
            text = target.ssid
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
        })
        val statusSuffix = buildString {
            append("${target.bandLabel} · ${target.rssiDbm} dBm · ${target.securityLabel}")
            if (target.hasSavedPassword) append(" · Saved")
            if (target.isConnected) append(" · Connected")
        }
        infoCol.addView(TextView(context).apply {
            text = statusSuffix
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        })
        card.addView(infoCol)

        val actionLabel = when {
            target.isConnected -> "Active"
            target.requiresPassword && target.hasSavedPassword -> "Saved"
            target.requiresPassword -> "Locked"
            else -> "Open"
        }
        val actionColor = when {
            target.isConnected -> DatumTokens.PROVEN
            target.hasSavedPassword -> DatumTokens.SIGNAL
            target.requiresPassword -> DatumTokens.CAUTION
            else -> DatumTokens.INK_SECONDARY
        }
        card.addView(
            EntropicCastTheme.makeBadge(context, actionLabel, actionColor, DatumTokens.WELL)
        )
        return card
    }

    fun showPasswordDialog(
        context: Context,
        target: WifiTarget,
        savedPassword: String?,
        onConnect: (password: String) -> Unit,
        onForget: () -> Unit
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = DatumDrawables.flatPlate(
                context = context,
                bgColor = DatumTokens.PLATE,
                borderColor = DatumTokens.RULE_ACTIVE,
                radiusDp = DatumTokens.RADIUS_WELL_DP
            )
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(14))
        }

        sheet.addView(TextView(context).apply {
            text = target.ssid
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = EntropicCastTheme.FONT_MEDIUM
        })
        sheet.addView(TextView(context).apply {
            text = "${target.bandLabel} · ${target.rssiDbm} dBm · ${target.securityLabel} · Stored locally only if valid"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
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
            setHintTextColor(DatumTokens.INK_MUTED)
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setText(savedPassword.orEmpty())
            setSelection(text.length)
            background = DatumDrawables.recessedWell(context)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dp(8)
            }
        }
        pwRow.addView(pwInput)

        var visible = false
        val toggleBtn = TextView(context).apply {
            text = "Show"
            setTextColor(DatumTokens.SIGNAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = DatumDrawables.flatPlate(context, DatumTokens.PLATE_HOVER, DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP)
            setOnClickListener {
                visible = !visible
                pwInput.inputType = if (visible) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                pwInput.setSelection(pwInput.text.length)
                text = if (visible) "Hide" else "Show"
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
                text = "Forget"
                setTextColor(DatumTokens.STOP)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = EntropicCastTheme.FONT_MEDIUM
                setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
                background = DatumDrawables.flatPlate(context, DatumTokens.WELL, DatumTokens.STOP, DatumTokens.RADIUS_WELL_DP)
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
            text = "Cancel"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            background = DatumDrawables.flatPlate(context, DatumTokens.PLATE_HOVER, DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = context.dp(8) }
            setOnClickListener { dialog.dismiss() }
        })

        btnRow.addView(TextView(context).apply {
            text = "Connect & bind"
            setTextColor(DatumTokens.GROUND)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
            background = DatumDrawables.flatPlate(context, DatumTokens.SIGNAL, DatumTokens.SIGNAL, DatumTokens.RADIUS_WELL_DP)
            setOnClickListener {
                val pw = pwInput.text.toString()
                when {
                    pw.length < 8 -> pwInput.error = "WPA passphrase must be at least 8 characters"
                    pw.length > 63 -> pwInput.error = "WPA passphrase must be at most 63 characters"
                    pw.any { it.code !in 32..126 } -> pwInput.error = "WPA passphrase must use printable ASCII characters"
                    else -> {
                        dialog.dismiss()
                        onConnect(pw)
                    }
                }
            }
        })
        sheet.addView(btnRow)

        dialog.setContentView(sheet)
        DatumAnchors.anchorDialogBelowSpine(dialog, context, wrapHeight = true, bottomAnchored = true)
        dialog.window?.apply {
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            decorView.setOnApplyWindowInsetsListener { v, insets ->
                val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
                v.setPadding(0, 0, 0, imeBottom)
                insets
            }
        }
        dialog.show()
        pwInput.requestFocus()
        return dialog
    }
}
