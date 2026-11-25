package com.lagradost.cloudstream3.ui.search

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin

/**
 * Card-only animated gradient backdrop. It draws inside its own bounds; the rounded
 * CardView parent clips it. Animation stops whenever the view is detached or hidden.
 */
class CardBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class Style {
        ROYAL_PURPLE,
        EMERALD,
        BLUE_ORANGE,
        NEON_MAGENTA,
        MIDNIGHT_INDIGO,
        GOLDEN_ARENA,
        RUBY_STADIUM,
        TEAL_PULSE,
    }

    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val solidPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()

    private var base: Shader? = null
    private var baseRight: Shader? = null
    private var glowTop: Shader? = null
    private var glowBottom: Shader? = null
    private var vignette: Shader? = null

    private var style: Style = Style.ROYAL_PURPLE
    private var phase = 0.08f
    private var animator: ValueAnimator? = null
    private var lastFrameAt = 0L

    init {
        setWillNotDraw(false)
    }

    fun setStyle(value: Style) {
        if (style == value) return
        style = value
        rebuildShaders()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShaders()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimation()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) startAnimation() else stopAnimation()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) startAnimation() else stopAnimation()
    }

    private fun shouldAnimate(): Boolean =
        isAttachedToWindow && windowVisibility == VISIBLE && visibility == VISIBLE

    private fun startAnimation() {
        if (animator != null || !shouldAnimate()) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 6800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { animation ->
                val now = System.nanoTime()
                if (now - lastFrameAt < 32_000_000L) return@addUpdateListener
                lastFrameAt = now
                phase = animation.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopAnimation() {
        animator?.cancel()
        animator = null
        phase = 0.08f
        invalidate()
    }

    private fun rebuildShaders() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val radialRadius = maxOf(w, h) * 0.78f
        val vignetteRadius = maxOf(w, h) * 0.92f

        base = when (style) {
            Style.ROYAL_PURPLE -> verticalGradient("#180D2E", "#06040C", h)
            Style.EMERALD -> verticalGradient("#0B2418", "#030A06", h)
            Style.BLUE_ORANGE -> verticalGradient("#081C3D", "#030915", h)
            Style.NEON_MAGENTA -> verticalGradient("#260A25", "#0A030B", h)
            Style.MIDNIGHT_INDIGO -> verticalGradient("#101338", "#040511", h)
            Style.GOLDEN_ARENA -> verticalGradient("#2B2108", "#0B0802", h)
            Style.RUBY_STADIUM -> verticalGradient("#2A0A12", "#0B0306", h)
            Style.TEAL_PULSE -> verticalGradient("#06262A", "#020A0B", h)
        }
        baseRight = if (style == Style.BLUE_ORANGE) {
            verticalGradient("#4A1D08", "#120604", h)
        } else {
            null
        }

        glowTop = when (style) {
            Style.ROYAL_PURPLE -> radialGradient(radialRadius, "#B57B2BFF", "#4B3B8AFF")
            Style.EMERALD -> radialGradient(radialRadius, "#B234D399", "#4B0F6B3F")
            Style.BLUE_ORANGE -> radialGradient(radialRadius, "#B23B82FF", "#3B1A6F44")
            Style.NEON_MAGENTA -> radialGradient(radialRadius, "#C4FF2BD4", "#5A166A44")
            Style.MIDNIGHT_INDIGO -> radialGradient(radialRadius, "#B24B5CE6", "#3B1D6B55")
            Style.GOLDEN_ARENA -> radialGradient(radialRadius, "#C4FFC43D", "#6B4E0B44")
            Style.RUBY_STADIUM -> radialGradient(radialRadius, "#C4FF3355", "#6B122A44")
            Style.TEAL_PULSE -> radialGradient(radialRadius, "#B22DD4C2", "#1B6D7A44")
        }
        glowBottom = when (style) {
            Style.ROYAL_PURPLE -> radialGradient(radialRadius, "#663D8CFF", "#00142900")
            Style.EMERALD -> radialGradient(radialRadius, "#5536B277", "#00290F00")
            Style.BLUE_ORANGE -> radialGradient(radialRadius, "#B2FF7A1A", "#2E030500")
            Style.NEON_MAGENTA -> radialGradient(radialRadius, "#6639FF88", "#12002E00")
            Style.MIDNIGHT_INDIGO -> radialGradient(radialRadius, "#6636A0AA", "#0A0B2B00")
            Style.GOLDEN_ARENA -> radialGradient(radialRadius, "#66387A00", "#2B1B0200")
            Style.RUBY_STADIUM -> radialGradient(radialRadius, "#663D0A22", "#2A050D00")
            Style.TEAL_PULSE -> radialGradient(radialRadius, "#6636A0A6", "#03212500")
        }
        vignette = RadialGradient(
            0f,
            0f,
            vignetteRadius,
            intArrayOf(Color.TRANSPARENT, Color.parseColor("#2A000000"), Color.parseColor("#C8000000")),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun verticalGradient(start: String, end: String, h: Int): LinearGradient =
        LinearGradient(
            0f,
            0f,
            0f,
            h.toFloat(),
            intArrayOf(Color.parseColor(start), Color.parseColor(end)),
            null,
            Shader.TileMode.CLAMP,
        )

    private fun radialGradient(radius: Float, center: String, middle: String): RadialGradient =
        RadialGradient(
            0f,
            0f,
            radius,
            intArrayOf(Color.parseColor(center), Color.parseColor(middle), Color.TRANSPARENT),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        )

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        if (style == Style.BLUE_ORANGE && baseRight != null) {
            drawShader(canvas, base, 0f, 0f, w * 0.5f, h.toFloat())
            drawShader(canvas, baseRight, w * 0.5f, 0f, w.toFloat(), h.toFloat())
        } else {
            drawShader(canvas, base, 0f, 0f, w.toFloat(), h.toFloat())
        }

        val wave = phase * Math.PI.toFloat() * 2f
        val drift = sin(wave)
        val breath = (cos(wave) + 1f) * 0.5f

        drawGlow(
            canvas,
            w,
            h,
            glowTop,
            w * (0.43f + 0.10f * drift),
            h * (0.40f + 0.06f * cos(wave * 0.5f)),
            (188f + 42f * breath).toInt(),
        )
        drawGlow(
            canvas,
            w,
            h,
            glowBottom,
            w * (0.62f - 0.08f * drift),
            h * (0.64f - 0.05f * cos(wave * 0.5f)),
            (118f + 34f * (1f - breath)).toInt(),
        )

        drawGlow(canvas, w, h, vignette, w * 0.5f, h * 0.5f)

        if (style == Style.BLUE_ORANGE) {
            canvas.save()
            canvas.rotate(-12f, w * 0.5f, h * 0.5f)
            solidPaint.color = Color.parseColor("#33FFE1C4")
            canvas.drawRect(w * 0.5f - 0.7f, -h.toFloat(), w * 0.5f + 0.7f, h * 2f, solidPaint)
            canvas.restore()
        }
    }

    private fun drawGlow(
        canvas: Canvas,
        w: Int,
        h: Int,
        shader: Shader?,
        cx: Float,
        cy: Float,
        alpha: Int = 255,
    ) {
        if (shader == null) return
        matrix.reset()
        matrix.setTranslate(cx, cy)
        shader.setLocalMatrix(matrix)
        drawShader(canvas, shader, 0f, 0f, w.toFloat(), h.toFloat(), alpha)
    }

    private fun drawShader(
        canvas: Canvas,
        shader: Shader?,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        alpha: Int = 255,
    ) {
        if (shader == null) return
        shaderPaint.shader = shader
        shaderPaint.alpha = alpha
        canvas.drawRect(left, top, right, bottom, shaderPaint)
        shaderPaint.shader = null
        shaderPaint.alpha = 255
    }
}
