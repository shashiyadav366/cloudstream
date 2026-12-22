package com.lagradost.cloudstream3.ui.home

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

/**
 * Slider artwork view that decides its own scale mode from the actual image
 * aspect, before the first frame of that image is ever drawn:
 *
 * - Image orientation matches the slot (wide art on a wide TV/tablet slot,
 *   tall art on a tall phone slot): fills the slot, centred horizontally,
 *   anchored near the top so the upper part occupies the slider and the
 *   bottom is what gets skipped.
 * - Otherwise: fits the whole image (letterboxed), leaving room for the
 *   blurred ambient copy behind it.
 *
 * Because the matrix is computed in the same callback that installs the
 * drawable (and in setFrame for size changes), the art never appears in one
 * mode and then resizes into another - that resize was the visible jitter.
 */
class SliderArtImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AppCompatImageView(context, attrs, defStyleAttr) {

    /** Fraction of the slot height skipped at the top when filling (TV safe area). */
    var topSkipFraction: Float = 0f

    /** Fraction of the slot height kept clear at the bottom when filling. */
    var bottomReserveFraction: Float = 0f

    /**
     * When set, decides "wide slot" from the device instead of the view bounds:
     * the result hero is wider than tall on phones in dp, but the slider on the
     * same device treats vertical art as the matching orientation.
     */
    var forceSlotWide: Boolean? = null

    /** Visible part of the artwork in view coordinates (empty until laid out). */
    val visibleArtRect: RectF = RectF()

    /** Invoked whenever the art rect changes (size change/rotation), never animated. */
    var onArtRectChanged: (() -> Unit)? = null

    private fun computeMatrix() {
        val d: Drawable = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return

        val slotWide = forceSlotWide ?: (vw >= vh)
        val imageWide = dw >= dh
        if (slotWide != imageWide) {
            if (scaleType != ScaleType.FIT_CENTER) scaleType = ScaleType.FIT_CENTER
            val fit = minOf(vw / dw, vh / dh)
            val fdx = (vw - dw * fit) / 2f
            val fdy = (vh - dh * fit) / 2f
            visibleArtRect.set(
                fdx.coerceAtLeast(0f),
                fdy.coerceAtLeast(0f),
                (fdx + dw * fit).coerceAtMost(vw),
                (fdy + dh * fit).coerceAtMost(vh),
            )
            onArtRectChanged?.invoke()
            return
        }

        val scale = maxOf(vw / dw, vh / dh)
        val dx = (vw - dw * scale) / 2f
        val overflow = dh * scale - vh
        val dy = if (overflow > 0f) {
            val topSkip = topSkipFraction * vh
            val bottomReserve = bottomReserveFraction * vh
            -minOf(topSkip, maxOf(0f, overflow - bottomReserve))
        } else {
            0f
        }
        scaleType = ScaleType.MATRIX
        imageMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        visibleArtRect.set(
            dx.coerceAtLeast(0f),
            dy.coerceAtLeast(0f),
            (dx + dw * scale).coerceAtMost(vw),
            (dy + dh * scale).coerceAtMost(vh),
        )
        onArtRectChanged?.invoke()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Only the final size matters: recomputing on every layout pass (as
        // setFrame would) makes the art visibly settle again on rotation.
        computeMatrix()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        computeMatrix()
    }
}
