package com.entropic.cast.ui.datum

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager

/**
 * Anchors dialogs cleanly below Band 1 (Top Spine) with zero dimming so Band 1 stays visible.
 */
object DatumAnchors {

    fun anchorDialogBelowSpine(
        dialog: Dialog,
        context: Context,
        wrapHeight: Boolean = true,
        gravityHorizontal: Int = Gravity.CENTER_HORIZONTAL,
        bottomAnchored: Boolean = false
    ) {
        val dm = context.resources.displayMetrics
        val rootInsets = (context as? Activity)?.window?.decorView?.rootWindowInsets
        val bars = rootInsets?.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val topInset = bars?.top ?: 0
        val bottomInset = bars?.bottom ?: 0
        val topOffset = topInset + DatumTokens.dp(context, DatumTokens.TOP_RAIL_HEIGHT_DP) + DatumTokens.dp(context, 1)
        val widthPx = (dm.widthPixels * 0.94f).toInt().coerceAtMost(DatumTokens.dp(context, 640))
        val heightPx = if (wrapHeight) {
            ViewGroup.LayoutParams.WRAP_CONTENT
        } else {
            (dm.heightPixels - topOffset - bottomInset - DatumTokens.dp(context, DatumTokens.BOTTOM_BAR_HEIGHT_DP))
                .coerceAtLeast(DatumTokens.dp(context, 240))
        }
        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.setDimAmount(0f)
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            win.setGravity((if (bottomAnchored) Gravity.BOTTOM else Gravity.TOP) or gravityHorizontal)
            win.attributes = win.attributes.apply {
                y = if (bottomAnchored) bottomInset + DatumTokens.dp(context, 12) else topOffset
            }
            win.setLayout(widthPx, heightPx)
        }
    }
}
