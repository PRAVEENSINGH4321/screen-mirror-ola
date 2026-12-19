package com.local.lanmirror.viewer

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Hardware-accelerated H.264 (video/avc) decoder rendering directly to a TextureView Surface,
 * with automatic recovery on transient or recoverable MediaCodec errors.
 */
class H264Decoder {

    companion object {
        private const val TAG = "H264Decoder"
    }

    private val codecLock = Any()
    private var codec: MediaCodec? = null
    private val running = AtomicBoolean(false)
    @Volatile
    private var outputThread: Thread? = null

    private var lastWidth = 0
    private var lastHeight = 0
    private var lastCsd: ByteArray? = null
    private var lastSurface: Surface? = null

    fun configure(width: Int, height: Int, csd: ByteArray, surface: Surface): Boolean {
        stop()
        if (!surface.isValid) {
            Log.w(TAG, "Cannot configure decoder: surface is invalid")
            return false
        }

        return synchronized(codecLock) {
            lastWidth = width
            lastHeight = height
            lastCsd = csd
            lastSurface = surface
            configureLocked(width, height, csd, surface)
        }
    }

    private fun configureLocked(width: Int, height: Int, csd: ByteArray, surface: Surface): Boolean {
        return try {
            val mediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                width,
                height
            ).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, max(width * height, 512 * 1024))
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
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to configure H.264 decoder", t)
            releaseCodecLocked()
            false
        }
    }

    fun decodeFrame(nalBytes: ByteArray) {
        if (!running.get() || nalBytes.isEmpty()) return
        var needsReconfigure = false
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
            } catch (e: MediaCodec.CodecException) {
                if (running.get() && !e.isTransient) {
                    Log.w(TAG, "Decoder input CodecException, scheduling recovery", e)
                    needsReconfigure = true
                }
            } catch (e: IllegalStateException) {
                if (running.get()) {
                    Log.w(TAG, "Decoder input IllegalStateException, scheduling recovery", e)
                    needsReconfigure = true
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.e(TAG, "Decoder input error", t)
                }
            }
        }

        if (needsReconfigure) {
            attemptRecover()
        }
    }

    private fun attemptRecover() {
        val w = lastWidth
        val h = lastHeight
        val csd = lastCsd ?: return
        val surf = lastSurface ?: return
        if (w <= 0 || h <= 0 || !surf.isValid) return
        Log.i(TAG, "Recovering H.264 decoder ${w}x${h}")
        configure(w, h, csd, surf)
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
            } catch (e: MediaCodec.CodecException) {
                if (running.get()) {
                    if (e.isTransient) continue
                    Log.w(TAG, "Decoder output CodecException", e)
                }
                break
            } catch (e: IllegalStateException) {
                if (running.get()) {
                    Log.w(TAG, "Decoder output IllegalStateException", e)
                }
                break
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.e(TAG, "Decoder output error", t)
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
        running.set(false)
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
