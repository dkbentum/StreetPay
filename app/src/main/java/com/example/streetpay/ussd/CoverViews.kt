package com.example.streetpay.ussd

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator

/** Colours of the cover (TransPay green with an MTN-gold accent). */
internal object CoverColors {
    val BG_CENTER = Color.rgb(0x0E, 0x8A, 0x55)
    val BG_EDGE = Color.rgb(0x02, 0x2A, 0x1A)
    val GLOW = Color.rgb(0x7F, 0xD9, 0xA8)
    val GOLD = Color.rgb(0xFF, 0xCC, 0x00)
    val GOLD_LIGHT = Color.rgb(0xFF, 0xE6, 0x80)
    val TEXT = Color.WHITE
    val TEXT_MUTED = Color.argb(0xB3, 0xFF, 0xFF, 0xFF)
}

/** Full-screen radial gradient: bright green in the middle, deep green at the edges. */
internal class CoverBackgroundView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        paint.shader = RadialGradient(
            w / 2f, h * 0.38f, maxOf(w, h) * 0.75f,
            intArrayOf(CoverColors.BG_CENTER, CoverColors.BG_EDGE), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}

/** A soft breathing halo drawn behind the logo. */
internal class GlowView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var pulse = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1600
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        interpolator = AccelerateDecelerateInterpolator()
        addUpdateListener { pulse = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); animator.start() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(width, height) / 2f * (0.78f + 0.22f * pulse)
        if (radius <= 0f) return
        val alpha = (110 + 90 * pulse).toInt()
        paint.shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(Color.argb(alpha, Color.red(CoverColors.GLOW), Color.green(CoverColors.GLOW), Color.blue(CoverColors.GLOW)), Color.TRANSPARENT),
            floatArrayOf(0.35f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, paint)
    }
}

/**
 * Rounded loading bar with a gold fill that glides to each new step and a light sheen sweeping
 * across it. [indeterminate] = just the sweep (Server mode).
 */
internal class GlowProgressView(context: Context, private val indeterminate: Boolean) : View(context) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0x33, 0xFF, 0xFF, 0xFF) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var shown = 0f      // 0..1, animated
    private var sweep = 0f      // 0..1, loops
    private var stepAnimator: ValueAnimator? = null
    private val sweepAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = if (indeterminate) 1300 else 1800
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { sweep = it.animatedValue as Float; invalidate() }
    }

    /** Moves the bar smoothly to [fraction] (0..1). */
    fun setProgress(fraction: Float) {
        val target = fraction.coerceIn(0f, 1f)
        stepAnimator?.cancel()
        stepAnimator = ValueAnimator.ofFloat(shown, target).apply {
            duration = 500
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { shown = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); sweepAnimator.start() }
    override fun onDetachedFromWindow() { sweepAnimator.cancel(); stepAnimator?.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val w = width.toFloat()
        val barH = h * 0.5f
        val top = (h - barH) / 2f
        val r = barH / 2f
        rect.set(0f, top, w, top + barH)
        canvas.drawRoundRect(rect, r, r, track)

        val (start, end) = if (indeterminate) {
            val segment = w * 0.35f
            val x = -segment + (w + segment) * sweep
            x.coerceAtLeast(0f) to (x + segment).coerceAtMost(w)
        } else 0f to w * shown
        if (end - start < 1f) return

        // Soft glow under the fill.
        glow.shader = LinearGradient(start, 0f, end, 0f,
            Color.argb(0x00, 0xFF, 0xCC, 0x00), Color.argb(0x66, 0xFF, 0xCC, 0x00), Shader.TileMode.CLAMP)
        rect.set(start, 0f, end, h)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, glow)

        fill.shader = LinearGradient(start, 0f, end, 0f, CoverColors.GOLD_LIGHT, CoverColors.GOLD, Shader.TileMode.CLAMP)
        rect.set(start, top, end, top + barH)
        canvas.drawRoundRect(rect, r, r, fill)

        if (!indeterminate) {
            // Light sweeping over the filled part.
            val sx = start + (end - start) * sweep
            val half = barH * 3
            sheen.shader = LinearGradient(sx - half, 0f, sx + half, 0f,
                intArrayOf(Color.TRANSPARENT, Color.argb(0x99, 0xFF, 0xFF, 0xFF), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
            canvas.save()
            canvas.clipRect(start, top, end, top + barH)
            canvas.drawRoundRect(rect, r, r, sheen)
            canvas.restore()
        }
    }
}
