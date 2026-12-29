package com.highlightrecorder.capture

import com.highlightrecorder.buffer.EncodedPacket
import java.util.ArrayDeque

/** Packets use the provisional frame-zero origin until its constant correction is known. */
internal class StartupAacPackets(private val emit: (EncodedPacket) -> Unit) {
    private val pending = ArrayDeque<EncodedPacket>()
    private var correctionUs: Long? = null
    val isSettled get() = correctionUs != null

    fun accept(packet: EncodedPacket) {
        val delta = correctionUs
        if (delta == null) pending.addLast(packet)
        else emit(if (delta == 0L) packet else EncodedPacket(packet.data, packet.ptsUs + delta, durationUs = packet.durationUs))
    }

    fun settle(deltaUs: Long) {
        check(!isSettled)
        correctionUs = deltaUs
        while (pending.isNotEmpty()) accept(pending.removeFirst())
    }
}
