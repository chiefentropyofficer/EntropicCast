package com.entropic.cast.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens

/**
 * EntropicCast theme facade backed directly by canonical ENTROPIC // DATUM tokens.
 */
object EntropicCastTheme {
    val BG: Int = DatumTokens.GROUND
    val SURFACE: Int = DatumTokens.PLATE
    val SURFACE_ELEVATED: Int = DatumTokens.PLATE_HOVER
    val BORDER: Int = DatumTokens.RULE
    val BORDER_ACTIVE: Int = DatumTokens.RULE_ACTIVE
    val SHELL_BG: Int = DatumTokens.WELL

    val SIGNAL: Int = DatumTokens.SIGNAL
    val SIGNAL_WASH: Int = DatumTokens.SIGNAL_WASH
    val AMBER: Int = DatumTokens.CAUTION
    val EMERALD: Int = DatumTokens.PROVEN
    val CRIMSON: Int = DatumTokens.STOP

    val TEXT_PRIMARY: Int = DatumTokens.INK
    val TEXT_SECONDARY: Int = DatumTokens.INK_SECONDARY
    val TEXT_MUTED: Int = DatumTokens.INK_MUTED

    val FONT_MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun cardDrawable(
        context: Context,
        fillColor: Int = SURFACE,
        strokeColor: Int = BORDER,
        radiusDp: Float = DatumTokens.RADIUS_WELL_DP,
        strokeDp: Float = 1f
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        setStroke(context.dp(strokeDp).coerceAtLeast(1), strokeColor)
        cornerRadius = context.dpF(DatumTokens.clampRadiusDp(radiusDp))
    }

    fun dotDrawable(context: Context, color: Int): GradientDrawable =
        DatumDrawables.squarePip(context, color)

    fun makeBadge(context: Context, label: String, fgColor: Int, bgColor: Int): TextView =
        TextView(context).apply {
            text = label
            setTextColor(fgColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            setPadding(context.dp(8f), context.dp(3f), context.dp(8f), context.dp(3f))
            background = DatumDrawables.flatPlate(context, bgColor, fgColor, DatumTokens.RADIUS_WELL_DP)
        }
}

fun Context.dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()
fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
fun Context.dpF(value: Float): Float = value * resources.displayMetrics.density
