package com.entropic.cast.ui.datum

import android.content.Context
import android.graphics.Color

/**
 * Canonical ENTROPIC // DATUM Graphite Matte palette and spacing constants.
 * Pure Android SDK + Kotlin stdlib (zero AndroidX/Material dependencies).
 */
object DatumTokens {
    const val HEX_GROUND = "#111214"
    const val HEX_WELL = "#0A0B0C"
    const val HEX_PLATE = "#191B1E"
    const val HEX_PLATE_HOVER = "#22252A"
    const val HEX_RULE = "#2A2D32"
    const val HEX_RULE_ACTIVE = "#474C54"
    const val HEX_INK = "#ECEAE4"
    const val HEX_INK_SECONDARY = "#9E9C94"
    const val HEX_INK_MUTED = "#63615A"
    const val HEX_SIGNAL = "#E05A2B"
    const val HEX_PROVEN = "#7DA678"
    const val HEX_CAUTION = "#D4A14A"
    const val HEX_STOP = "#C94A4A"

    val GROUND: Int = Color.parseColor(HEX_GROUND)
    val WELL: Int = Color.parseColor(HEX_WELL)
    val PLATE: Int = Color.parseColor(HEX_PLATE)
    val PLATE_HOVER: Int = Color.parseColor(HEX_PLATE_HOVER)
    val RULE: Int = Color.parseColor(HEX_RULE)
    val RULE_ACTIVE: Int = Color.parseColor(HEX_RULE_ACTIVE)
    val INK: Int = Color.parseColor(HEX_INK)
    val INK_SECONDARY: Int = Color.parseColor(HEX_INK_SECONDARY)
    val INK_MUTED: Int = Color.parseColor(HEX_INK_MUTED)
    val SIGNAL: Int = Color.parseColor(HEX_SIGNAL)
    val SIGNAL_WASH: Int = Color.argb(36, 0xE0, 0x5A, 0x2B)
    val PROVEN: Int = Color.parseColor(HEX_PROVEN)
    val CAUTION: Int = Color.parseColor(HEX_CAUTION)
    val STOP: Int = Color.parseColor(HEX_STOP)

    const val RADIUS_SEAM_DP = 0f
    const val RADIUS_PIP_DP = 1f
    const val RADIUS_WELL_DP = 2f
    const val TICK_STROKE_DP = 2f
    const val TOP_RAIL_HEIGHT_DP = 40
    const val BOTTOM_BAR_HEIGHT_DP = 56

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun dpF(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    fun clampRadiusDp(radiusDp: Float): Float =
        radiusDp.coerceIn(RADIUS_SEAM_DP, RADIUS_WELL_DP)
}
