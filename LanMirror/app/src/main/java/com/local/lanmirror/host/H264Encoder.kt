package com.local.lanmirror.host

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hardware-accelerated H.264 (video/avc) encoder fed zero-copy via MediaCodec Surface.
 */
class H264Encoder(
    val width: Int,
    val height: Int,
    private val bitrate: Int = DEFAULT_BITRATE,
    private val fps: Int = DEFAULT_FPS,
    private val iFrameInterval: Int = DEFAULT_I_FRAME_INTERVAL,
    private val onCodecConfig: (width: Int, height: Int, csd: ByteArray) -> Unit,
    private val onEncodedFrame: (frameBytes: ByteArray) -> Unit,
    private val onEncoderError: (Throwable) -> Unit = {}
) {

    companion object {
        private const val TAG = "H264Encoder"
        const val DEFAULT_BITRATE = 3_000_000 // 3 Mbps
        const val DEFAULT_FPS = 30
        const val DEFAULT_I_FRAME_INTERVAL = 1

        /**
         * Scales screen dimensions proportionally so the shorter edge is at most [targetShortEdge]
         * (default 720p), aligned to 16-pixel macroblock boundaries.
         */
        fun calculateScaledSize(
            rawWidth: Int,
            rawHeight: Int,
            targetShortEdge: Int = 720
        ): Pair<Int, Int> {
            val safeW = max(rawWidth, 16)
            val safeH = max(rawHeight, 16)
            val shortEdge = min(safeW, safeH)
            val scale = if (shortEdge > targetShortEdge) {
                targetShortEdge.toFloat() / shortEdge.toFloat()
            } else {
                1f
            }
            val scaledW = align16((safeW * scale).roundToInt())
            val scaledH = align16((safeH * scale).roundToInt())
            return scaledW to scaledH
        }

        private fun align16(value: Int): Int {
            val aligned = ((value + 8) / 16) * 16
            return max(16, aligned)
        }
    }

    @Volatile
    private var codec: MediaCodec? = null
    var inputSurface: Surface? = null
        private set

    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null

    @Volatile
    var latestCsd: ByteArray? = null
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return

        var mediaCodec: MediaCodec? = null
        var createdSurface: Surface? = null
        try {
            mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000L)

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

            mediaCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            createdSurface = mediaCodec.createInputSurface()
            mediaCodec.start()

            inputSurface = createdSurface
            codec = mediaCodec

            val startedCodec = mediaCodec
            drainThread = Thread({ drainLoop(startedCodec) }, "LanMirror-H264Enc").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            Log.i(TAG, "Started H.264 encoder: ${width}x${height} @ ${bitrate / 1000} kbps, ${fps}fps")
        } catch (t: Throwable) {
            running.set(false)
            try {
                createdSurface?.release()
            } catch (_: Throwable) {
            }
            try {
                mediaCodec?.stop()
            } catch (_: Throwable) {
            }
            try {
                mediaCodec?.release()
            } catch (_: Throwable) {
            }
            inputSurface = null
            codec = null
            throw t
        }
    }

    fun requestSyncFrame() {
        val activeCodec = codec ?: return
        if (!running.get()) return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            activeCodec.setParameters(params)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to request sync frame", e)
        }
    }

    private fun drainLoop(mediaCodec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        var fatalError: Throwable? = null
        while (running.get()) {
            try {
                val outIndex = mediaCodec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex >= 0 -> {
                        val outputBuffer: ByteBuffer? = mediaCodec.getOutputBuffer(outIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            val data = ByteArray(bufferInfo.size)
                            outputBuffer.get(data)

                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                latestCsd = data
                                onCodecConfig(width, height, data)
                            } else {
                                onEncodedFrame(data)
                            }
                        }
                        mediaCodec.releaseOutputBuffer(outIndex, false)
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFormat = mediaCodec.outputFormat
                        Log.i(TAG, "Encoder output format changed: $newFormat")
                        val csd0 = newFormat.getByteBuffer("csd-0")
                        val csd1 = newFormat.getByteBuffer("csd-1")
                        if (csd0 != null) {
                            val combined = combineCsd(csd0, csd1)
                            if (combined.isNotEmpty() && latestCsd == null) {
                                latestCsd = combined
                                onCodecConfig(width, height, combined)
                            }
                        }
                    }
                }
            } catch (e: MediaCodec.CodecException) {
                if (running.get()) {
                    if (e.isTransient) {
                        Log.w(TAG, "Transient encoder CodecException, continuing", e)
                        continue
                    }
                    Log.e(TAG, "Fatal encoder CodecException", e)
                    fatalError = e
                }
                break
            } catch (e: IllegalStateException) {
                if (running.get()) {
                    Log.w(TAG, "Encoder IllegalStateException during drain", e)
                    fatalError = e
                }
                break
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.e(TAG, "Encoder drain error", t)
                    fatalError = t
                }
                break
            }
        }

        if (fatalError != null && running.get()) {
            onEncoderError(fatalError)
        }
    }

    private fun combineCsd(csd0: ByteBuffer, csd1: ByteBuffer?): ByteArray {
        val dup0 = csd0.duplicate()
        val bytes0 = ByteArray(dup0.remaining())
        dup0.get(bytes0)
        if (csd1 == null) return bytes0

        val dup1 = csd1.duplicate()
        val bytes1 = ByteArray(dup1.remaining())
        dup1.get(bytes1)
        return bytes0 + bytes1
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            codec?.signalEndOfInputStream()
        } catch (_: Exception) {
        }
        try {
            drainThread?.join(500)
        } catch (_: InterruptedException) {
        }
        drainThread = null

        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null
        latestCsd = null
        Log.i(TAG, "Stopped H.264 encoder")
    }
}
