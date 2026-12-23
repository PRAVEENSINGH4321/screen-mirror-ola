package com.local.lanmirror.network

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Length-prefixed binary framing protocol over TCP port 8888.
 *
 * Frame layout:
 * [1-byte packetType][4-byte big-endian payloadLength][payloadBytes]
 */
object Protocol {
    const val DEFAULT_PORT = 8888
    const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024

    const val TYPE_AUTH: Byte = 0x01
    const val TYPE_VIDEO_CONFIG: Byte = 0x02
    const val TYPE_VIDEO_FRAME: Byte = 0x03
    const val TYPE_TOUCH_EVENT: Byte = 0x04
    const val TYPE_GLOBAL_ACTION: Byte = 0x05
    const val TYPE_PING: Byte = 0x06
    const val TYPE_AUDIO_FRAME: Byte = 0x07
    const val TYPE_RIDE_ALERT: Byte = 0x08

    const val AUDIO_SAMPLE_RATE = 24_000

    const val TOUCH_DOWN: Byte = 0
    const val TOUCH_MOVE: Byte = 1
    const val TOUCH_UP: Byte = 2

    const val NAV_BACK: Byte = 1
    const val NAV_HOME: Byte = 2
    const val NAV_RECENTS: Byte = 3
    const val NAV_NOTIFICATIONS: Byte = 4
    const val NAV_APP_DRAWER: Byte = 5
    const val NAV_RIDE_ACCEPT: Byte = 6
    const val NAV_RIDE_REJECT: Byte = 7

    const val AUTH_OK = "OK"
    const val AUTH_DENIED = "DENIED"

    data class Packet(
        val type: Byte,
        val payload: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Packet) return false
            return type == other.type && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            return 31 * type.toInt() + payload.contentHashCode()
        }
    }

    data class VideoConfig(
        val width: Int,
        val height: Int,
        val csd: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is VideoConfig) return false
            return width == other.width && height == other.height && csd.contentEquals(other.csd)
        }

        override fun hashCode(): Int {
            var result = width
            result = 31 * result + height
            result = 31 * result + csd.contentHashCode()
            return result
        }
    }

    data class TouchEvent(
        val action: Byte,
        val normX: Float,
        val normY: Float
    )

    fun encodeAuth(pinOrStatus: String): ByteArray {
        return pinOrStatus.toByteArray(Charsets.UTF_8)
    }

    fun decodeAuth(payload: ByteArray): String {
        return payload.toString(Charsets.UTF_8).trim()
    }

    fun encodeVideoConfig(width: Int, height: Int, csd: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(8 + csd.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(width)
        buffer.putInt(height)
        buffer.put(csd)
        return buffer.array()
    }

    fun decodeVideoConfig(payload: ByteArray): VideoConfig {
        if (payload.size < 8) {
            throw IOException("Invalid VideoConfig payload size: ${payload.size}")
        }
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val width = buffer.int
        val height = buffer.int
        val csd = ByteArray(payload.size - 8)
        buffer.get(csd)
        return VideoConfig(width = width, height = height, csd = csd)
    }

    fun encodeTouchEvent(action: Byte, normX: Float, normY: Float): ByteArray {
        val buffer = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
        buffer.put(action)
        buffer.putFloat(normX.coerceIn(0f, 1f))
        buffer.putFloat(normY.coerceIn(0f, 1f))
        return buffer.array()
    }

    fun decodeTouchEvent(payload: ByteArray): TouchEvent {
        if (payload.size != 9) {
            throw IOException("Invalid TouchEvent payload size: ${payload.size}")
        }
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val action = buffer.get()
        val normX = buffer.float.coerceIn(0f, 1f)
        val normY = buffer.float.coerceIn(0f, 1f)
        return TouchEvent(action = action, normX = normX, normY = normY)
    }

    fun encodeGlobalAction(action: Byte): ByteArray {
        return byteArrayOf(action)
    }

    fun decodeGlobalAction(payload: ByteArray): Byte {
        if (payload.size != 1) {
            throw IOException("Invalid GlobalAction payload size: ${payload.size}")
        }
        return payload[0]
    }

    class PacketReader(inputStream: InputStream) {
        private val dataIn = DataInputStream(inputStream)

        @Throws(IOException::class)
        fun readPacket(): Packet {
            val type = try {
                dataIn.readByte()
            } catch (e: EOFException) {
                throw EOFException("Stream closed while reading packet header")
            }
            val length = dataIn.readInt()
            if (length < 0 || length > MAX_PAYLOAD_BYTES) {
                throw IOException("Invalid packet length: $length for type=$type")
            }
            val payload = ByteArray(length)
            if (length > 0) {
                dataIn.readFully(payload)
            }
            return Packet(type = type, payload = payload)
        }
    }

    class PacketWriter(outputStream: OutputStream) {
        private val dataOut = DataOutputStream(outputStream)
        private val writeLock = Any()

        @Throws(IOException::class)
        fun writePacket(type: Byte, payload: ByteArray) {
            synchronized(writeLock) {
                dataOut.writeByte(type.toInt())
                dataOut.writeInt(payload.size)
                if (payload.isNotEmpty()) {
                    dataOut.write(payload)
                }
                dataOut.flush()
            }
        }
    }
}
