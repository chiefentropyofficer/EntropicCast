package com.entropic.cast.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView

/**
 * Canonical Entropic design language tokens — aligned 1:1 with EntropicLinux and EntropicUI.
 */
object EntropicCastTheme {
    val BG = Color.parseColor("#090D12")
    val SURFACE = Color.parseColor("#111720")
    val SURFACE_ELEVATED = Color.parseColor("#18212E")
    val BORDER = Color.parseColor("#233042")
    val SHELL_BG = Color.parseColor("#070A0E")

    val CYAN = Color.parseColor("#00E5FF")
    val CYAN_DIM = Color.parseColor("#3300E5FF")
    val AMBER = Color.parseColor("#F59E0B")
    val AMBER_DIM = Color.parseColor("#33F59E0B")
    val EMERALD = Color.parseColor("#10B981")
    val CRIMSON = Color.parseColor("#EF4444")

    val TEXT_PRIMARY = Color.parseColor("#F1F5F9")
    val TEXT_SECONDARY = Color.parseColor("#8B9BB0")
    val TEXT_MUTED = Color.parseColor("#55657A")

    fun cardDrawable(
        context: Context,
        fillColor: Int = SURFACE,
        strokeColor: Int = BORDER,
        radiusDp: Float = 12f,
        strokeDp: Float = 1f
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        setStroke(context.dp(strokeDp), strokeColor)
        cornerRadius = context.dpF(radiusDp)
    }

    fun dotDrawable(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    fun makeBadge(context: Context, label: String, fgColor: Int, bgColor: Int): TextView =
        TextView(context).apply {
            text = label
            setTextColor(fgColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            gravity = Gravity.CENTER
            setPadding(context.dp(8f), context.dp(3f), context.dp(8f), context.dp(3f))
            background = cardDrawable(context, bgColor, fgColor, radiusDp = 8f, strokeDp = 0.75f)
        }
}

fun Context.dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()
fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
fun Context.dpF(value: Float): Float = value * resources.displayMetrics.density
