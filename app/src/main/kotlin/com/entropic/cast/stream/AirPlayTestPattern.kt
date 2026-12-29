package com.entropic.cast.stream

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date

/**
 * Draws the live diagnostic test pattern for [AirPlayUdpStreamer] when no
 * MediaProjection capture token is active.
 */
internal object AirPlayTestPattern {
    private val barColors = intArrayOf(
        Color.parseColor("#191B1E"),
        Color.parseColor("#E05A2B"),
        Color.parseColor("#7DA678"),
        Color.parseColor("#D4A14A"),
        Color.parseColor("#C94A4A"),
        Color.parseColor("#4A7FB5"),
        Color.parseColor("#2A2D32")
    )

    fun draw(
        canvas: Canvas,
        w: Int,
        h: Int,
        seq: Long,
        paint: Paint,
        timeFmt: SimpleDateFormat,
        isClassicMirror: Boolean,
        targetPort: Int
    ) {
        canvas.drawColor(Color.parseColor("#111214"))

        val barWidth = w.toFloat() / barColors.size
        for (i in barColors.indices) {
            paint.color = barColors[i]
            canvas.drawRect(i * barWidth, 0f, (i + 1) * barWidth, 120f, paint)
        }

        val t = (seq % 60) / 60f
        val sweepX = t * w
        paint.color = Color.parseColor("#E05A2B")
        paint.strokeWidth = 8f
        canvas.drawLine(sweepX, 120f, sweepX, h.toFloat(), paint)

        paint.typeface = Typeface.MONOSPACE
        paint.color = Color.parseColor("#ECEAE4")
        paint.textSize = 46f
        canvas.drawText("AIRPLAY MIRRORING LIVE", 70f, 240f, paint)

        paint.color = Color.parseColor("#E05A2B")
        paint.textSize = 34f
        val timeStr = timeFmt.format(Date())
        canvas.drawText("FRAME #$seq | CLOCK: $timeStr", 70f, 320f, paint)

        paint.color = Color.parseColor("#7DA678")
        paint.textSize = 28f
        canvas.drawText(
            if (isClassicMirror) "1280x720 @ 30 FPS | HW: c2.qti.avc.encoder | TCP 7100 CLASSIC MIRROR"
            else "1280x720 @ 30 FPS | HW: c2.qti.avc.encoder | UDP Port: $targetPort",
            70f,
            400f,
            paint
        )
    }
}
