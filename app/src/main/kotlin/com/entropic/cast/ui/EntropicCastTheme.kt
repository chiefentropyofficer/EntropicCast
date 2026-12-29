package com.entropic.cast.ui

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens

/**
 * EntropicCast theme facade backed directly by canonical ENTROPIC // DATUM tokens.
 */
object EntropicCastTheme {
    val FONT_MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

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
