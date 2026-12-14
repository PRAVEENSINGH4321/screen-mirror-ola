package com.local.lanmirror.viewer

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * SurfaceView that sizes itself to preserve the Host stream's aspect ratio,
 * ensuring 1:1 normalized touch coordinate mapping with no letterbox offset.
 */
class AspectSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var videoWidth = 9
    private var videoHeight = 16

    fun setAspectRatio(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val maxH = MeasureSpec.getSize(heightMeasureSpec)
        if (maxW <= 0 || maxH <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        val viewRatio = maxW.toFloat() / maxH.toFloat()
        val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()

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
}
