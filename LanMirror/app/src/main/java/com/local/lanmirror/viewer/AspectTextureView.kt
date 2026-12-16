package com.local.lanmirror.viewer

import android.content.Context
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.TextureView
import kotlin.math.roundToInt

/**
 * TextureView that sizes itself to preserve the Host stream's aspect ratio
 * (including 90/270-degree stream rotation) and supports smooth hardware-accelerated
 * zoom & pan transforms underneath floating UI overlays.
 */
class AspectTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TextureView(context, attrs, defStyleAttr) {

    private var videoWidth = 9
    private var videoHeight = 16
    var videoRotation: Int = 0
        private set

    fun setAspectRatio(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        requestLayout()
    }

    fun setVideoRotation(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        if (videoRotation == normalized) return
        videoRotation = normalized
        requestLayout()
        applyTextureTransform(width, height)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val maxH = MeasureSpec.getSize(heightMeasureSpec)
        if (maxW <= 0 || maxH <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        val swapped = videoRotation == 90 || videoRotation == 270
        val effW = if (swapped) videoHeight else videoWidth
        val effH = if (swapped) videoWidth else videoHeight

        val viewRatio = maxW.toFloat() / maxH.toFloat()
        val videoRatio = effW.toFloat() / effH.toFloat()

        val measuredW: Int
        val measuredH: Int
        if (videoRatio > viewRatio) {
            measuredW = maxW
            measuredH = (maxW / videoRatio).roundToInt().coerceAtLeast(1)
        } else {
            measuredH = maxH
            measuredW = (maxH * videoRatio).roundToInt().coerceAtLeast(1)
        }
        setMeasuredDimension(measuredW, measuredH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTextureTransform(w, h)
    }

    private fun applyTextureTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0) return
        val matrix = Matrix()
        if (videoRotation != 0) {
            val cx = viewW / 2f
            val cy = viewH / 2f
            matrix.postTranslate(-cx, -cy)
            matrix.postRotate(videoRotation.toFloat())
            if (videoRotation == 90 || videoRotation == 270) {
                matrix.postScale(
                    viewW.toFloat() / viewH.toFloat(),
                    viewH.toFloat() / viewW.toFloat()
                )
            }
            matrix.postTranslate(cx, cy)
        }
        setTransform(matrix)
    }
}
