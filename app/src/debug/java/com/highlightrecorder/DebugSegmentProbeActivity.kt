package com.highlightrecorder

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.highlightrecorder.buffer.EncodedPacket
import com.highlightrecorder.buffer.FullGameSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Uses the real MediaMuxer path to prove segment rotation does not close the session queue. */
class DebugSegmentProbeActivity : Activity() {
    private fun packetsFromSample(): Pair<android.media.MediaFormat, List<com.highlightrecorder.buffer.EncodedPacket>> {
        val extractor = android.media.MediaExtractor()
        val source = java.io.File(getExternalFilesDir(null), "material-box-e2e.mp4")
        if (!source.isFile) error("synthetic source missing")
        extractor.setDataSource(source.absolutePath)
        val videoIndex = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        val format = extractor.getTrackFormat(videoIndex)
        extractor.selectTrack(videoIndex)
        val packets = mutableListOf<com.highlightrecorder.buffer.EncodedPacket>()
        val buffer = java.nio.ByteBuffer.allocate(2 * 1024 * 1024)
        while (true) {
            buffer.clear()
            val bytes = extractor.readSampleData(buffer, 0)
            if (bytes < 0) break
            val data = ByteArray(bytes)
            buffer.get(data)
            packets += com.highlightrecorder.buffer.EncodedPacket(data, extractor.sampleTime, extractor.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0)
            extractor.advance()
        }
        extractor.release()
        return format to packets
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            runCatching {
                runBlocking {
                    val session = FullGameSession(
                        applicationContext, CoroutineScope(Dispatchers.IO),
                        onError = { Log.e("DebugSegmentProbe", it) }, onSpaceCheck = { true },
                        segmentIntervalUs = 1_000_000L,
                    )
                    val (format, packets) = packetsFromSample()
                    session.start(format, null)
                    packets.forEach { session.onVideo(it) }
                    session.requestStop()
                    session.awaitClosed()
                    val repo = com.highlightrecorder.data.FullGameRepository(applicationContext)
                    val recoverable = repo.recoverable().firstOrNull { it.id == session.id }
                    val item = if (recoverable != null) repo.publish(recoverable) else null
                    Log.i("DebugSegmentProbe", "completed id=${session.id} bytes=${session.bytesWritten} publishedUri=${item?.uri} duration=${item?.durationMs} size=${item?.sizeBytes}")
                }
            }.onFailure { Log.e("DebugSegmentProbe", "probe failed", it) }
            finish()
        }.start()
    }
}
