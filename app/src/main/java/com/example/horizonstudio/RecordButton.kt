package com.example.horizonstudio

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.min

/** Кнопка записи в стиле iOS: кольцо + красный круг, который превращается в скруглённый квадрат. */
class RecordButton(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private var p = 0f
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 4 * d }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 69, 58) }
    private val rect = RectF()

    fun setRecording(on: Boolean) {
        ValueAnimator.ofFloat(p, if (on) 1f else 0f).apply {
            duration = 240
            interpolator = DecelerateInterpolator()
            addUpdateListener { p = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val r = min(width, height) / 2f - ring.strokeWidth
        canvas.drawCircle(cx, cy, r, ring)
        val half = (r - 6 * d) * (1f - p) + 15 * d * p
        val corner = half * (1f - p) + 6 * d * p
        rect.set(cx - half, cy - half, cx + half, cy + half)
        canvas.drawRoundRect(rect, corner, corner, fill)
    }
}
