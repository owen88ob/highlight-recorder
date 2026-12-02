package com.highlightrecorder.upload

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri

/** 在 IO 调用。只读媒体本身,先读元数据,缺帧率时读视频轨道或真实 sampleTime。 */
internal fun readSourceVideoMetadata(context: Context, uri: Uri): SourceVideoMetadata {
    val retrieverMetadata = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            SourceVideoMetadata(
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.takeIf { it > 0 },
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.takeIf { it > 0 },
                fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 },
            )
        } finally { retriever.release() }
    }.getOrDefault(SourceVideoMetadata())
    if (retrieverMetadata.validFps != null) return retrieverMetadata
    return runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val videoTrack = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return@runCatching retrieverMetadata
            val format = extractor.getTrackFormat(videoTrack)
            val declaredFps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                (runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrNull()
                    ?: runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrNull())
                    ?.takeIf { it.isFinite() && it > 0 }
            } else null
            if (declaredFps != null) return@runCatching retrieverMetadata.copy(fps = declaredFps)
            extractor.selectTrack(videoTrack)
            val times = ArrayList<Long>(180)
            repeat(180) {
                val time = extractor.sampleTime
                if (time < 0) return@repeat
                times += time
                extractor.advance()
            }
            val fps = estimateSampleFps(times)
            retrieverMetadata.copy(fps = fps, fpsEstimated = fps != null)
        } finally { extractor.release() }
    }.getOrDefault(retrieverMetadata)
}
