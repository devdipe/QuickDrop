package com.antigravity.quickdrop

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator

class CircleProgressRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density
    private val strokePx = 2.6f * density
    private val insetPx = strokePx / 2f + 0.5f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        color = 0x33D4D4D8
    }

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = 0xFFE4E4E7.toInt()
    }

    private val arcBounds = RectF()
    private var displayedProgress = 0f
    private var indeterminate = false
    private var spinAngle = 0f
    private var active = false

    private var sweepAnimator: ValueAnimator? = null
    private var spinAnimator: ValueAnimator? = null

    fun setProgress(percent: Int, visible: Boolean) {
        if (!visible) {
            hide()
            return
        }

        if (!active) {
            active = true
            visibility = VISIBLE
        }

        if (percent < 0) {
            if (!indeterminate) {
                indeterminate = true
                sweepAnimator?.cancel()
                startSpin()
            }
        } else {
            val target = percent.coerceIn(0, 100).toFloat()
            if (indeterminate) {
                indeterminate = false
                stopSpin()
            }
            animateSweepTo(target)
        }
    }

    private fun animateSweepTo(target: Float) {
        if (kotlin.math.abs(target - displayedProgress) < 0.5f) {
            displayedProgress = target
            invalidate()
            return
        }
        sweepAnimator?.cancel()
        sweepAnimator = ValueAnimator.ofFloat(displayedProgress, target).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                displayedProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun startSpin() {
        spinAnimator?.cancel()
        spinAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1050L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                spinAngle = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopSpin() {
        spinAnimator?.cancel()
        spinAnimator = null
    }

    private fun hide() {
        if (!active && visibility == GONE) return
        active = false
        indeterminate = false
        displayedProgress = 0f
        sweepAnimator?.cancel()
        sweepAnimator = null
        stopSpin()
        visibility = GONE
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        arcBounds.set(insetPx, insetPx, w - insetPx, h - insetPx)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!active) return
        canvas.drawOval(arcBounds, trackPaint)
        if (indeterminate) {
            canvas.drawArc(arcBounds, spinAngle - 90f, 95f, false, arcPaint)
        } else {
            val sweep = (displayedProgress / 100f) * 360f
            if (sweep > 0f) {
                canvas.drawArc(arcBounds, -90f, sweep, false, arcPaint)
            }
        }
    }

    override fun onDetachedFromWindow() {
        sweepAnimator?.cancel()
        stopSpin()
        super.onDetachedFromWindow()
    }
}
