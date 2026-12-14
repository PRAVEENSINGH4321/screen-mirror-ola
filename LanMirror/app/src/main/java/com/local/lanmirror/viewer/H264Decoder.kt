package com.local.lanmirror.viewer

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware-accelerated H.264 (video/avc) decoder rendering directly to a SurfaceView surface.
 */
class H264Decoder {

    companion object {
        private const val TAG = "H264Decoder"
    }

    private val codecLock = Any()
    private var codec: MediaCodec? = null
    private val running = AtomicBoolean(false)
    private var outputThread: Thread? = null

    fun configure(width: Int, height: Int, csd: ByteArray, surface: Surface): Boolean {
        stop()
        if (!surface.isValid) {
            Log.w(TAG, "Cannot configure decoder: surface is invalid")
            return false
        }

        return synchronized(codecLock) {
            try {
                val mediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC,
                    width,
                    height
                ).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        try {
                            val caps = mediaCodec.codecInfo
                                .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                            if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
                                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Low latency capability check failed", e)
                        }
                    }
                }

                mediaCodec.configure(format, surface, null, 0)
                mediaCodec.start()
                codec = mediaCodec
                running.set(true)

                outputThread = Thread({ drainOutputLoop(mediaCodec) }, "LanMirror-H264Dec").apply {
                    priority = Thread.MAX_PRIORITY
                    start()
                }
                Log.i(TAG, "Started H.264 decoder: ${width}x${height}")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to configure H.264 decoder", e)
                releaseCodecLocked()
                false
            }
        }
    }

    fun decodeFrame(nalBytes: ByteArray) {
        if (!running.get() || nalBytes.isEmpty()) return
        synchronized(codecLock) {
            val mediaCodec = codec ?: return
            if (!running.get()) return
            try {
                val inputIndex = mediaCodec.dequeueInputBuffer(5_000L)
                if (inputIndex >= 0) {
                    val inputBuffer = mediaCodec.getInputBuffer(inputIndex) ?: return
                    inputBuffer.clear()
                    if (nalBytes.size > inputBuffer.capacity()) {
                        Log.w(TAG, "Frame exceeds input buffer capacity: ${nalBytes.size} > ${inputBuffer.capacity()}")
                        mediaCodec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                        return
                    }
                    inputBuffer.put(nalBytes)
                    val ptsUs = System.nanoTime() / 1_000L
                    mediaCodec.queueInputBuffer(inputIndex, 0, nalBytes.size, ptsUs, 0)
                }
            } catch (e: IllegalStateException) {
                if (running.get()) {
                    Log.w(TAG, "Decoder input IllegalStateException", e)
                }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.e(TAG, "Decoder input error", e)
                }
            }
        }
    }

    private fun drainOutputLoop(mediaCodec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                val outIndex = mediaCodec.dequeueOutputBuffer(bufferInfo, 10_000L)
                if (outIndex >= 0) {
                    val render = running.get() && bufferInfo.size > 0
                    mediaCodec.releaseOutputBuffer(outIndex, render)
                }
            } catch (e: IllegalStateException) {
                if (running.get()) {
                    Log.w(TAG, "Decoder output IllegalStateException", e)
                }
                break
            } catch (e: Exception) {
                if (running.get()) {
                    Log.e(TAG, "Decoder output error", e)
                }
                break
            }
        }
    }

    fun stop() {
        running.set(false)
        val threadToJoin = outputThread
        outputThread = null
        try {
            threadToJoin?.join(300)
        } catch (_: InterruptedException) {
        }
        synchronized(codecLock) {
            releaseCodecLocked()
        }
    }

    private fun releaseCodecLocked() {
        val mediaCodec = codec ?: return
        codec = null
        try {
            mediaCodec.stop()
        } catch (_: Exception) {
        }
        try {
            mediaCodec.release()
        } catch (_: Exception) {
        }
        Log.i(TAG, "Stopped H.264 decoder")
    }
}
