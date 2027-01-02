package com.entropic.cast.ui.datum

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.entropic.cast.R

/**
 * Shared 2-slot bottom navigation bar for EntropicCast (portrait and landscape):
 * Probe (Home) and Settings (tucked debug/workbench controls).
 * Matches EntropicLinux's EntropicNavBar geometry: 56dp height, centered equal-width cells,
 * icon + sentence-case label, and 2dp top signal tick anchored via Gravity.TOP | FILL_HORIZONTAL.
 */
enum class CastNavSlot(
    val label: String,
    val iconRes: Int
) {
    PROBE("Probe", R.drawable.ic_nav_cast),
    SETTINGS("Settings", R.drawable.ic_nav_settings)
}

object CastNavBar {

    fun build(
        context: Context,
        activeSlot: CastNavSlot,
        onSelect: (CastNavSlot) -> Unit
    ): LinearLayout {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = DatumDrawables.hairlineBorder(
                context = context,
                bgColor = DatumTokens.PLATE,
                top = true,
                ruleColor = DatumTokens.RULE
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                DatumTokens.dp(context, DatumTokens.BOTTOM_BAR_HEIGHT_DP)
            )
        }

        val tickPx = DatumTokens.dpF(context, DatumTokens.TICK_STROKE_DP).toInt().coerceAtLeast(2)

        for (slot in CastNavSlot.entries) {
            val isActive = slot == activeSlot
            val tint = if (isActive) DatumTokens.SIGNAL else DatumTokens.INK_SECONDARY

            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                if (isActive) {
                    val wash = GradientDrawable().apply { setColor(DatumTokens.SIGNAL_WASH) }
                    val tick = GradientDrawable().apply { setColor(DatumTokens.SIGNAL) }
                    background = LayerDrawable(arrayOf(wash, tick)).apply {
                        setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL)
                        setLayerHeight(1, tickPx)
                    }
                } else {
                    setBackgroundColor(Color.TRANSPARENT)
                }
                setOnClickListener { onSelect(slot) }
            }

            val icon = ImageView(context).apply {
                setImageResource(slot.iconRes)
                imageTintList = ColorStateList.valueOf(tint)
                contentDescription = slot.label
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            cell.addView(
                icon,
                LinearLayout.LayoutParams(DatumTokens.dp(context, 19), DatumTokens.dp(context, 19))
            )

            cell.addView(TextView(context).apply {
                text = slot.label
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
                maxLines = 1
                setTextColor(tint)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = DatumTokens.dp(context, 2) }
            })

            bar.addView(cell)
        }

        return bar
    }
}
