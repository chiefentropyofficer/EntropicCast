package com.entropic.cast.sandbox

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import com.entropic.cast.model.FrameSourceMode
import com.entropic.cast.model.SeesawSnapshot
import kotlin.math.sin

/**
 * Isolated sandbox frame view (ConduitCube visual adapter blueprint).
 *
 * Generates a deterministic, continuously moving test signal (color bars, sweeping
 * crosshair, pulsing target orb, monotonic frame counter & timestamp). Once the
 * test cast succeeds on a receiver, the exact same surface/capture pipeline swaps
 * [sourceMode] to [FrameSourceMode.VIEWPORT_MIRROR] for 1:1 real-time transmission.
 */
class SandboxTestFrameView(context: Context) : View(context) {

    var sourceMode: FrameSourceMode = FrameSourceMode.SANDBOX_TEST
        set(value) {
            field = value
            invalidate()
        }

    var onActivitySample: ((Float) -> Unit)? = null

    private var frameCount = 0L
    private var startElapsedMs = SystemClock.elapsedRealtime()
    private var latestSeesaw: SeesawSnapshot? = null
    private var running = false
    private var motionSpeed = 1.0f

    private val barColors = intArrayOf(
        Color.parseColor("#18212E"),
        Color.parseColor("#00E5FF"),
        Color.parseColor("#10B981"),
        Color.parseColor("#F59E0B"),
        Color.parseColor("#EF4444"),
        Color.parseColor("#3B82F6"),
        Color.parseColor("#233042")
    )

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = Color.parseColor("#F1F5F9")
        textSize = 26f
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = Color.parseColor("#8B9BB0")
        textSize = 20f
    }
    private val orbRect = RectF()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            frameCount++
            if (frameCount % 15L == 0L) {
                val activity = if (sourceMode == FrameSourceMode.SANDBOX_TEST) {
                    (0.45f + 0.35f * sin(frameCount * 0.08f).toFloat()).coerceIn(0.15f, 0.92f)
                } else {
                    0.50f
                }
                onActivitySample?.invoke(activity)
            }
            invalidate()
            postDelayed(this, 33L) // ~30 fps sandbox signal
        }
    }

    fun updateSeesaw(snapshot: SeesawSnapshot) {
        latestSeesaw = snapshot
    }

    fun startSignal() {
        if (running) return
        running = true
        startElapsedMs = SystemClock.elapsedRealtime()
        post(tickRunnable)
    }

    fun stopSignal() {
        running = false
        removeCallbacks(tickRunnable)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startSignal()
    }

    override fun onDetachedFromWindow() {
        stopSignal()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Obsidian floor
        canvas.drawColor(Color.parseColor("#070A0E"))

        // Top color bar strip (proves color accuracy + chroma)
        val barHeight = h * 0.14f
        val barW = w / barColors.size
        for (i in barColors.indices) {
            fillPaint.color = barColors[i]
            canvas.drawRect(i * barW, 0f, (i + 1) * barW, barHeight, fillPaint)
        }

        // Subtle alignment grid
        strokePaint.color = Color.parseColor("#18212E")
        strokePaint.strokeWidth = 1.5f
        val cols = 8
        val rows = 4
        for (c in 1 until cols) {
            val x = w * c / cols
            canvas.drawLine(x, barHeight, x, h, strokePaint)
        }
        for (r in 1 until rows) {
            val y = barHeight + (h - barHeight) * r / rows
            canvas.drawLine(0f, y, w, y, strokePaint)
        }

        // Sweeping latency crosshair & orb
        val elapsedSec = (SystemClock.elapsedRealtime() - startElapsedMs) / 1000f
        val t = elapsedSec * motionSpeed
        val sweepX = ((t * 0.55f) % 1f) * w
        val orbY = barHeight + (h - barHeight) * (0.5f + 0.30f * sin(t * 2.4f).toFloat())

        strokePaint.color = Color.parseColor("#6600E5FF")
        strokePaint.strokeWidth = 2f
        canvas.drawLine(sweepX, barHeight, sweepX, h, strokePaint)
        canvas.drawLine(0f, orbY, w, orbY, strokePaint)

        val orbR = (minOf(w, h) * 0.055f).coerceIn(10f, 24f)
        fillPaint.color = Color.parseColor("#00E5FF")
        orbRect.set(sweepX - orbR, orbY - orbR, sweepX + orbR, orbY + orbR)
        canvas.drawOval(orbRect, fillPaint)

        // Inner dark ring so motion blur / lag is immediately visible to the eye
        strokePaint.color = Color.parseColor("#090D12")
        strokePaint.strokeWidth = 3f
        canvas.drawCircle(sweepX, orbY, orbR * 0.55f, strokePaint)

        // Telemetry HUD overlay
        val pad = 18f
        val elapsedMs = SystemClock.elapsedRealtime() - startElapsedMs
        val modeTag = if (sourceMode == FrameSourceMode.SANDBOX_TEST) "SANDBOX TEST" else "1:1 VIEWPORT"
        textPaint.textSize = (h * 0.095f).coerceIn(20f, 30f)
        subTextPaint.textSize = (h * 0.072f).coerceIn(15f, 22f)

        canvas.drawText("$modeTag  #$frameCount  +${elapsedMs}ms", pad, barHeight + textPaint.textSize + 10f, textPaint)

        val ss = latestSeesaw
        if (ss != null) {
            val mbps = String.format("%.2f Mbps", ss.targetBitrateBps / 1_000_000f)
            val hud = "$mbps @ ${ss.targetFps}fps | ${ss.measuredLatencyMs.toInt()}ms | ${ss.phase.label}"
            canvas.drawText(hud, pad, h - pad, subTextPaint)
        } else {
            canvas.drawText("Seesaw ready — waiting for encoder/link telemetry", pad, h - pad, subTextPaint)
        }

        // Crisp border frame
        strokePaint.color = Color.parseColor("#233042")
        strokePaint.strokeWidth = 2f
        canvas.drawRect(1f, 1f, w - 1f, h - 1f, strokePaint)
    }
}
