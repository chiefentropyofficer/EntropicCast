package com.entropic.cast.ui.datum

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity

/**
 * Pure Android SDK drawable builders enforcing ENTROPIC // DATUM flat matte geometry:
 * 0-2dp corners, 1dp hairline seams, 2dp selection ticks, recessed wells, zero elevation.
 */
object DatumDrawables {

    fun flatPlate(
        context: Context,
        bgColor: Int = DatumTokens.PLATE,
        borderColor: Int = Color.TRANSPARENT,
        radiusDp: Float = DatumTokens.RADIUS_WELL_DP
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(bgColor)
        cornerRadius = DatumTokens.dpF(context, DatumTokens.clampRadiusDp(radiusDp))
        if (borderColor != Color.TRANSPARENT) {
            setStroke(DatumTokens.dp(context, 1).coerceAtLeast(1), borderColor)
        }
    }

    fun recessedWell(
        context: Context,
        wellColor: Int = DatumTokens.WELL,
        ruleColor: Int = DatumTokens.RULE,
        radiusDp: Float = DatumTokens.RADIUS_WELL_DP
    ): GradientDrawable = flatPlate(context, wellColor, ruleColor, radiusDp)

    fun hairlineBorder(
        context: Context,
        bgColor: Int = Color.TRANSPARENT,
        top: Boolean = false,
        bottom: Boolean = false,
        left: Boolean = false,
        right: Boolean = false,
        ruleColor: Int = DatumTokens.RULE
    ): Drawable {
        val rulePx = DatumTokens.dp(context, 1).coerceAtLeast(1)
        val layers = ArrayList<Drawable>(5)
        layers.add(GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(bgColor)
        })
        val gravities = ArrayList<Int>(4)
        if (top) gravities.add(Gravity.TOP or Gravity.FILL_HORIZONTAL)
        if (bottom) gravities.add(Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
        if (left) gravities.add(Gravity.START or Gravity.FILL_VERTICAL)
        if (right) gravities.add(Gravity.END or Gravity.FILL_VERTICAL)
        for (@Suppress("UNUSED_VARIABLE") g in gravities) {
            layers.add(GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(ruleColor)
            })
        }
        return LayerDrawable(layers.toTypedArray()).apply {
            for (i in gravities.indices) {
                val idx = i + 1
                val g = gravities[i]
                setLayerGravity(idx, g)
                if (g == (Gravity.TOP or Gravity.FILL_HORIZONTAL) || g == (Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)) {
                    setLayerHeight(idx, rulePx)
                } else {
                    setLayerWidth(idx, rulePx)
                }
            }
        }
    }

    fun selectionRow(
        context: Context,
        bgColor: Int = DatumTokens.GROUND,
        signalWash: Int = DatumTokens.SIGNAL_WASH,
        signalColor: Int = DatumTokens.SIGNAL,
        bottomRuleColor: Int = DatumTokens.RULE,
        topRuleColor: Int = Color.TRANSPARENT
    ): Drawable {
        val rulePx = DatumTokens.dp(context, 1).coerceAtLeast(1)
        val tickPx = DatumTokens.dpF(context, DatumTokens.TICK_STROKE_DP).toInt().coerceAtLeast(2)
        val base = GradientDrawable().apply { setColor(bgColor) }
        val wash = GradientDrawable().apply { setColor(signalWash) }
        val bottomRule = GradientDrawable().apply { setColor(bottomRuleColor) }
        val tick = GradientDrawable().apply { setColor(signalColor) }
        return if (topRuleColor != Color.TRANSPARENT) {
            val topRule = GradientDrawable().apply { setColor(topRuleColor) }
            LayerDrawable(arrayOf(base, wash, topRule, bottomRule, tick)).apply {
                setLayerGravity(2, Gravity.TOP or Gravity.FILL_HORIZONTAL)
                setLayerHeight(2, rulePx)
                setLayerGravity(3, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
                setLayerHeight(3, rulePx)
                setLayerGravity(4, Gravity.START or Gravity.FILL_VERTICAL)
                setLayerWidth(4, tickPx)
            }
        } else {
            LayerDrawable(arrayOf(base, wash, bottomRule, tick)).apply {
                setLayerGravity(2, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
                setLayerHeight(2, rulePx)
                setLayerGravity(3, Gravity.START or Gravity.FILL_VERTICAL)
                setLayerWidth(3, tickPx)
            }
        }
    }

    fun squarePip(context: Context, color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = DatumTokens.dpF(context, DatumTokens.RADIUS_PIP_DP)
        setColor(color)
    }
}
