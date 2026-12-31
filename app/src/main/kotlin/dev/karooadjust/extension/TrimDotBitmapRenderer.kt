package dev.karooadjust.extension

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import dev.karooadjust.axs.MicroAdjustState
import kotlin.math.max
import kotlin.math.min

/**
 * Renders the discrete dotted MicroAdjust scale into a compact, high-DPI transparent [Bitmap]
 * for Karoo [android.widget.RemoteViews] data fields (well under Android's Binder IPC limit).
 */
object TrimDotBitmapRenderer {

    fun renderDotBar(
        trim: MicroAdjustState?,
        widthPx: Int,
        heightPx: Int,
        isDarkTheme: Boolean,
        compact: Boolean = false,
    ): Bitmap {
        val w = widthPx.coerceIn(120, 440)
        val h = heightPx.coerceIn(24, 72)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val minStep = trim?.min ?: 1
        val maxStep = trim?.max ?: 29
        val centerStep = (minStep + maxStep) / 2
        val currentStep = trim?.current
        val count = (maxStep - minStep + 1).coerceAtLeast(2)

        val padX = (h * 0.34f).coerceIn(8f, 20f)
        val usableW = (w - padX * 2f).coerceAtLeast(1f)
        val stepPx = usableW / (count - 1).toFloat()
        val cy = h / 2f

        val inactiveColor = if (isDarkTheme) Color.parseColor("#3E4C5E") else Color.parseColor("#CBD5E1")
        val centerColor = if (isDarkTheme) Color.parseColor("#98A2B3") else Color.parseColor("#64748B")
        val trailColor = if (isDarkTheme) Color.parseColor("#FB7185") else Color.parseColor("#F04438")
        val activeColor = Color.parseColor("#F04438")
        val activeGlowColor = Color.argb(if (isDarkTheme) 85 else 55, 240, 68, 56)
        val activeCoreColor = Color.WHITE

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        // Center reference tick marks above and below midpoint
        val centerX = padX + (centerStep - minStep) * stepPx
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = centerColor
            strokeWidth = (h * 0.055f).coerceIn(1.5f, 3.2f)
            strokeCap = Paint.Cap.ROUND
        }
        val tickOuter = h * 0.42f
        val tickInner = h * 0.20f
        canvas.drawLine(centerX, cy - tickOuter, centerX, cy - tickInner, tickPaint)
        canvas.drawLine(centerX, cy + tickInner, centerX, cy + tickOuter, tickPaint)

        // Dot radii scaled cleanly to tile width so 29 dots never collide even on small tiles
        val maxBaseRadius = if (compact) h * 0.13f else h * 0.11f
        val baseRadius = (stepPx * 0.28f).coerceIn(1.8f, maxBaseRadius)
        val trailRadius = (baseRadius * 1.18f).coerceAtMost(stepPx * 0.36f)
        val activeOuter = (h * 0.36f).coerceIn(baseRadius * 2.2f, h * 0.44f)
        val activeRadius = (h * 0.23f).coerceIn(baseRadius * 1.6f, h * 0.30f)
        val activeCore = (activeRadius * 0.38f).coerceAtLeast(1.6f)

        val lowTrail = currentStep?.let { min(it, centerStep) }
        val highTrail = currentStep?.let { max(it, centerStep) }

        for (i in 0 until count) {
            val stepVal = minStep + i
            if (stepVal == currentStep) continue
            val x = padX + i * stepPx
            val inTrail = lowTrail != null && highTrail != null && stepVal in lowTrail..highTrail
            val isCenter = stepVal == centerStep

            paint.color = when {
                inTrail -> trailColor
                isCenter -> centerColor
                else -> inactiveColor
            }
            val r = when {
                isCenter -> (baseRadius * 1.35f).coerceAtMost(stepPx * 0.38f)
                inTrail -> trailRadius
                else -> baseRadius
            }
            canvas.drawCircle(x, cy, r, paint)
        }

        // Active glowing position dot on top
        if (currentStep != null && currentStep in minStep..maxStep) {
            val ax = padX + (currentStep - minStep) * stepPx
            paint.color = activeGlowColor
            canvas.drawCircle(ax, cy, activeOuter, paint)
            paint.color = activeColor
            canvas.drawCircle(ax, cy, activeRadius, paint)
            paint.color = activeCoreColor
            canvas.drawCircle(ax, cy, activeCore, paint)
        }

        return bmp
    }
}
