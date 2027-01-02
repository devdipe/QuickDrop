package com.antigravity.quickdrop

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.animation.DecelerateInterpolator
import androidx.annotation.DrawableRes
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import kotlin.math.abs

/**
 * ImageView that progressively fills ONLY the foreground icon glyph from bottom to top
 * with emerald green (#4ADE80) as download progress advances.
 */
class FillableIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    companion object {
        private const val FILL_COLOR = 0xFF4ADE80.toInt()
    }

    private var greenOverlay: Drawable? = null
    private var currentResId = 0

    private var displayedPercent = 0f
    private var active = false
    private var fillAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null

    init {
        refreshGreenOverlay()
    }

    override fun setImageResource(@DrawableRes resId: Int) {
        super.setImageResource(resId)
        if (resId != currentResId) {
            currentResId = resId
            refreshGreenOverlay()
        }
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        refreshGreenOverlay()
    }

    private fun refreshGreenOverlay() {
        val base = if (currentResId != 0) {
            ContextCompat.getDrawable(context, currentResId)
        } else {
            drawable
        }
        greenOverlay = base?.constantState?.newDrawable(resources)?.mutate()?.also { copy ->
            DrawableCompat.setTint(copy, FILL_COLOR)
        }
        invalidate()
    }

    fun setFillProgress(percent: Int, visible: Boolean) {
        if (!visible) {
            resetFill()
            return
        }
        active = true
        if (percent < 0) {
            fillAnimator?.cancel()
            startPulse()
        } else {
            stopPulse()
            animateFillTo(percent.coerceIn(0, 100).toFloat())
        }
    }

    private fun resetFill() {
        if (!active && displayedPercent == 0f) return
        active = false
        stopPulse()
        fillAnimator?.cancel()
        displayedPercent = 0f
        invalidate()
    }

    private fun animateFillTo(target: Float) {
        if (abs(target - displayedPercent) < 0.5f) {
            displayedPercent = target
            invalidate()
            return
        }
        fillAnimator?.cancel()
        fillAnimator = ValueAnimator.ofFloat(displayedPercent, target).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                displayedPercent = va.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun startPulse() {
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ValueAnimator.ofFloat(12f, 38f).apply {
            duration = 700L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                displayedPercent = va.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    private val mappedBounds = android.graphics.RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!active || displayedPercent <= 0.1f) return
        val base = drawable ?: return
        val overlay = greenOverlay ?: return

        val matrix = imageMatrix
        mappedBounds.set(base.bounds)
        if (!matrix.isIdentity) {
            matrix.mapRect(mappedBounds)
        }
        val iconTop = paddingTop + mappedBounds.top
        val iconBottom = paddingTop + mappedBounds.bottom
        val drawHeight = (iconBottom - iconTop).coerceAtLeast(1f)
        val fraction = (displayedPercent / 100f).coerceIn(0f, 1f)
        val clipTop = iconBottom - drawHeight * fraction

        val saveCount = canvas.save()
        canvas.clipRect(0f, clipTop, width.toFloat(), height.toFloat())
        canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        if (!matrix.isIdentity) {
            canvas.concat(matrix)
        }
        overlay.bounds = base.bounds
        overlay.draw(canvas)
        canvas.restoreToCount(saveCount)
    }

    override fun onDetachedFromWindow() {
        fillAnimator?.cancel()
        stopPulse()
        super.onDetachedFromWindow()
    }
}
