package com.highlightrecorder.capture

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** AudioRecord writes from byte zero and leaves position unchanged. */
internal class CapturePcmBlock {
    companion object {
        const val CHANNELS = 2
        const val FRAME_BYTES = CHANNELS * Short.SIZE_BYTES
        const val MAX_BYTES = 1024 * FRAME_BYTES
    }

    val buffer: ByteBuffer = ByteBuffer.allocateDirect(MAX_BYTES).order(ByteOrder.LITTLE_ENDIAN)

    fun readSize(codecCapacity: Int, channels: Int): Int {
        require(channels in 1..CHANNELS && codecCapacity >= FRAME_BYTES)
        buffer.clear()
        return minOf(MAX_BYTES, codecCapacity) / FRAME_BYTES * channels * Short.SIZE_BYTES
    }

    fun transfer(codec: ByteBuffer, bytes: Int, channels: Int): Int {
        require(bytes > 0 && bytes % (channels * Short.SIZE_BYTES) == 0)
        codec.clear()
        buffer.position(0)
        buffer.limit(bytes)
        return if (channels == 1) {
            PcmMixer.monoToStereo(codec, buffer, bytes)
        } else {
            codec.put(buffer)
            bytes
        }
    }
}
