package com.highlightrecorder.capture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.highlightrecorder.buffer.EncodedPacket
import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.data.FileLogger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 音频采集 + AAC 编码:内录(AudioPlaybackCapture, API 29+)、麦克风,
 * 或两者混音(INTERNAL_AND_MIC:两路 PCM 相加截幅后送同一编码器,输出单音轨)。
 * 单线程同时喂 PCM 输入与 drain AAC 输出;PTS 以 System.nanoTime 为基,
 * 与视频编码器的时间基准一致。
 *
 * 麦克风在部分设备上不支持立体声,会自动回退单声道并正确上混。
 */
class AudioCaptureEncoder(
    private val source: AudioSource,
    private val projection: MediaProjection?,
    private val offsetMs: Int = 0,
) {
    companion object {
        private const val TAG = "AudioCaptureEncoder"
        private const val SAMPLE_RATE = 44100
        private const val CHANNELS = 2
        private const val BITRATE = 128_000
        private const val MIME = "audio/mp4a-latm"
    }

    interface Listener {
        fun onPacket(packet: EncodedPacket)
        fun onOutputFormat(format: MediaFormat)
        fun onError(t: Throwable)
    }

    var listener: Listener? = null

    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private var activeRecords: List<RecordChannel> = emptyList()
    private var thread: Thread? = null

    @Volatile
    var outputFormat: MediaFormat? = null
        private set

    private data class RecordChannel(
        val record: AudioRecord,
        val channels: Int,
        /** 采集缓冲区容量(帧),用于 overrun 丢帧检测。 */
        val bufferFrames: Int,
    )

    @SuppressLint("MissingPermission")
    fun start(isCancelled: () -> Boolean = { false }) {
        check(source != AudioSource.MUTE)
        check(started.compareAndSet(false, true)) { "audio encoder already started" }
        fun checkActive() {
            if (stopped.get() || isCancelled()) {
                throw java.util.concurrent.CancellationException("audio startup cancelled")
            }
        }
        var records = emptyList<RecordChannel>()
        var codec: MediaCodec? = null
        var workerOwnsResources = false
        try {
            checkActive()
            val selected = MediaCodec.createEncoderByType(MIME)
            val encoderName = try { selected.name } finally { selected.release() }
            checkActive()
            val timing = AacEncoderTiming.calibrate(encoderName, SAMPLE_RATE, CHANNELS, BITRATE)
            checkActive()
            FileLogger.log(TAG, "AAC timing codec=$encoderName delayFrames=${timing?.delayFrames} confidence=${timing?.confidence}")
            records = buildAudioRecords()
            checkActive()
            val captureCodec = MediaCodec.createByCodecName(encoderName)
            codec = captureCodec
            val format = MediaFormat.createAudioFormat(MIME, SAMPLE_RATE, CHANNELS).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
            captureCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            checkActive()
            captureCodec.start()
            checkActive()
            records.forEach {
                checkActive()
                it.record.startRecording()
                check(it.record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    "audio source did not start recording"
                }
            }
            // Fallback origin is captured alongside startRecording, before worker scheduling.
            // A hardware timestamp, when available, provides the sample/time relationship.
            val startNs = System.nanoTime()
            synchronized(lifecycleLock) {
                checkActive()
                activeRecords = records
                running.set(true)
                val worker = Thread {
                    runLoop(records, captureCodec, startNs, timing?.delayFrames)
                }.apply { name = "AudioCaptureEncoder" }
                thread = worker
                worker.start()
                workerOwnsResources = true
            }
            Log.i(TAG, "audio started source=$source records=" + records.joinToString { "${it.channels}ch" })
        } finally {
            if (!workerOwnsResources) {
                running.set(false)
                synchronized(lifecycleLock) {
                    activeRecords = emptyList()
                    thread = null
                    releaseRecords(records)
                }
                codec?.let { releaseCodec(it) }
            }
        }
    }

    fun stop() {
        stopped.set(true)
        val worker = synchronized(lifecycleLock) {
            running.set(false)
            // Unblock a native READ_BLOCKING before joining. Release stays with its owner.
            activeRecords.forEach { runCatching { it.record.stop() } }
            thread
        }
        if (worker != null && worker !== Thread.currentThread()) worker.join(1500)
        Log.i(TAG, "audio stopped")
    }

    private fun releaseRecords(records: List<RecordChannel>) {
        records.forEach { rc ->
            runCatching { rc.record.stop() }
            runCatching { rc.record.release() }.onFailure { Log.w(TAG, "release audio record", it) }
        }
    }

    private fun releaseCodec(codec: MediaCodec) {
        runCatching { codec.stop() }
        runCatching { codec.release() }.onFailure { Log.w(TAG, "release AAC codec", it) }
    }

    private fun runLoop(records: List<RecordChannel>, codec: MediaCodec, startNs: Long, delayFrames: Int?) {
        try {
        val primary = records[0]
        val secondary = records.getOrNull(1)
        // 混音/上混暂存缓冲
        val mixBuf = ByteBuffer.allocateDirect(SAMPLE_RATE / 10 * CHANNELS * 2)
        val timestampedMixer = if (secondary != null) TimestampedPcmMixer(SAMPLE_RATE) else null
        val secondaryClock = HardwareFrameClock(SAMPLE_RATE)
        var secondaryPhaseUs: Long? = null
        var secondaryFramesRead = 0L
        var secondaryValidTimestamps = 0
        var secondaryInvalidTimestamps = 0
        var secondaryPhaseLogged = false
        var secondaryLastTraceNs = 0L
        var secondaryLastBytes = Int.MIN_VALUE
        val secondaryReadBuffer = ByteBuffer.allocateDirect(SAMPLE_RATE / 20 * CHANNELS * 2).order(ByteOrder.LITTLE_ENDIAN)
        var secondaryAlignmentWarned = false
        var lastSecondaryMixLogUs = Long.MIN_VALUE
        var lastMixedTraceNs = 0L
        val secondaryTimestamp = android.media.AudioTimestamp()

        // 高负载(2K@120 等)下游戏与视频编码会抢 CPU,音频线程必须抢占式调度,
        // 否则 AudioRecord 缓冲溢出丢帧,纯采样计数 PTS 就会逐渐落后真实时间(音画不同步)
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        val baseUs = startNs / 1000
        val threadStartDelayMs = (System.nanoTime() - startNs) / 1_000_000
        var framesRead = 0L
        var inputFrames = 0L
        var firstInputPtsUs: Long? = null
        var captureOriginUs: Long? = null
        var captureOriginFrame = 0L
        val startupPhase = AudioPhaseEstimator(SAMPLE_RATE)
        var settledPhaseUs: Long? = null
        val sampleTimeline = AudioSampleTimeline(SAMPLE_RATE)
        var outputFrames = 0L
        val outputClock = AacOutputClock(SAMPLE_RATE)
        var lastPtsUs = Long.MIN_VALUE
        val hwTs = android.media.AudioTimestamp()
        val info = MediaCodec.BufferInfo()
        val syncProbe = PcmSyncProbe(SAMPLE_RATE, CHANNELS)
        var loggedAnchor = false
        var loggedAnchorSwitch = false
        var nextAnchorTraceFrames = 0L
        val bytesPerFrame = CHANNELS * 2
        val startupBuffer = if (delayFrames != null) {
            AudioStartupBuffer(SAMPLE_RATE, bytesPerFrame, SAMPLE_RATE * bytesPerFrame * 2)
        } else null
        var replayAnchorFrames = -1L
        var replayAnchorUs = 0L
        var replayStartNs = 0L

        fun enqueuePcm(
            index: Int,
            buf: ByteBuffer,
            bytes: Int,
            rawPts: Long,
            recordFrame: Long,
            anchorFrame: Long,
            anchorUs: Long,
        ) {
            var pts = rawPts
            if (!loggedAnchor) {
                loggedAnchor = true
                FileLogger.log(TAG, "audio first input hwAnchor=${anchorFrame >= 0} " +
                    "anchorFrames=$anchorFrame anchorUs=$anchorUs framesRead=$recordFrame " +
                    "ptsUs=$pts offsetPtsUs=${pts + offsetMs * 1000L} bytes=$bytes")
            }
            if (!loggedAnchorSwitch && anchorFrame >= 0) {
                loggedAnchorSwitch = true
                val fallback = baseUs + recordFrame * 1_000_000L / SAMPLE_RATE
                FileLogger.log(
                    TAG,
                    "audio anchor switch anchorFrames=$anchorFrame framesRead=$recordFrame " +
                        "anchorPtsUs=$pts fallbackPtsUs=$fallback deltaMs=${(pts - fallback) / 1000}",
                )
            }
            // 锚点切换瞬间可能产生微小回跳,强制单调递增(muxer 要求)
            if (lastPtsUs != Long.MIN_VALUE && pts <= lastPtsUs) {
                pts = lastPtsUs + 1
            }
            // 用户可微调音画偏移:正值让声音延后,负值让声音提前。
            // 仅调整音频时间戳,不修改采样数据;保存时重定基仍保持单调。
            val queuedPtsUs = pts + offsetMs * 1000L
            val firstPtsUs = firstInputPtsUs ?: queuedPtsUs
            syncProbe.observe(
                buf, bytes, queuedPtsUs, anchorFrame, anchorUs,
                inputFrameIndex = inputFrames,
                firstInputPtsUs = firstPtsUs,
                framesRead = recordFrame,
            )
            if (delayFrames != null) {
                sampleTimeline.recordInput(inputFrames, queuedPtsUs, bytes / bytesPerFrame)
            }
            codec.queueInputBuffer(index, 0, bytes, queuedPtsUs, 0)
            firstInputPtsUs = firstPtsUs
            lastPtsUs = pts
            inputFrames += bytes / bytesPerFrame
        }

        FileLogger.log(TAG, "audio clock source=$source sampleRate=$SAMPLE_RATE channels=$CHANNELS " +
            "baseUs=$baseUs offsetMs=$offsetMs bufferFrames=${primary.bufferFrames} " +
            "threadStartDelayMs=$threadStartDelayMs")
            while (running.get()) {
                // 喂输入
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = checkNotNull(codec.getInputBuffer(inIdx)) { "missing AAC input buffer" }
                    buf.clear()
                    if (startupBuffer != null && startupBuffer.isSettled && !startupBuffer.isEmpty) {
                        // Replay already mixed PCM before touching AudioRecord again. Its reader
                        // cursor stays at the end of collection, including any capture gaps.
                        if (replayStartNs == 0L) {
                            replayStartNs = System.nanoTime()
                            FileLogger.log(TAG, "audio startup replay begin pendingBytes=${startupBuffer.pendingBytes} " +
                                "durationUs=${startupBuffer.pendingBytes / bytesPerFrame * 1_000_000L / SAMPLE_RATE}")
                        }
                        val span = checkNotNull(startupBuffer.drain(buf)) {
                            "AAC input buffer cannot hold a startup PCM frame"
                        }
                        enqueuePcm(
                            inIdx, buf, span.byteCount, span.presentationTimeUs, span.frameStart,
                            replayAnchorFrames, replayAnchorUs,
                        )
                        if (startupBuffer.isEmpty) {
                            FileLogger.log(TAG, "audio startup replay end pendingBytes=${startupBuffer.pendingBytes} " +
                                "durationUs=${(System.nanoTime() - replayStartNs) / 1000}")
                        }
                    } else {
                        // 读之前先取硬件时间锚点:framePosition 是声卡已采集的总帧数,
                        // 与 framesRead 的差即"缓冲中 + 已丢失"的帧数
                        var anchorFrames = -1L
                        var anchorNanoUs = 0L
                        @Suppress("DEPRECATION")
                        if (primary.record.getTimestamp(
                                hwTs, android.media.AudioTimestamp.TIMEBASE_MONOTONIC,
                            ) == AudioRecord.SUCCESS
                        ) {
                            anchorFrames = hwTs.framePosition
                            anchorNanoUs = hwTs.nanoTime / 1000
                            if (startupBuffer?.isSettled == false) {
                                settledPhaseUs = startupPhase.observe(anchorFrames, anchorNanoUs, System.nanoTime() / 1000)
                            }
                        }
                        if (anchorFrames >= 0) {
                            val pending = anchorFrames - framesRead
                            if (pending > primary.bufferFrames) {
                                // 缓冲溢出:AudioRecord 悄悄丢弃了最旧的数据,
                                // 必须把丢失的帧数补回 framesRead,否则之后的音频全部提前
                                val lost = pending - primary.bufferFrames
                                framesRead += lost
                                FileLogger.log(
                                    TAG,
                                    "audio overrun: lost ~$lost frames (${lost * 1000 / SAMPLE_RATE}ms), re-anchored",
                                )
                            }
                        }
                        val bytes = readPrimary(primary, buf, mixBuf)
                        if (!running.get()) break
                        check(bytes >= 0) { "audio read failed: $bytes" }
                        if (bytes > 0) {
                            if (secondary != null && System.nanoTime() - secondaryLastTraceNs >= 2_000_000_000L) {
                                secondaryLastTraceNs = System.nanoTime()
                                FileLogger.log(TAG, "secondary trace lastBytes=$secondaryLastBytes frames=$secondaryFramesRead " +
                                    "validTs=$secondaryValidTimestamps invalidTs=$secondaryInvalidTimestamps phaseUs=$secondaryPhaseUs " +
                                    "recording=${secondary.record.recordingState}")
                            }
                            val frameStart = framesRead
                            framesRead += bytes / bytesPerFrame
                            // Establish the capture clock after startup has supplied a real
                            // timestamp. Preserve sample continuity rather than copying each
                            // jittering timestamp report directly into adjacent AAC packets.
                            val measuredPts = if (anchorFrames >= 0) {
                                anchorNanoUs - (anchorFrames - frameStart) * 1_000_000L / SAMPLE_RATE
                            } else baseUs + frameStart * 1_000_000L / SAMPLE_RATE
                            secondary?.let {
                                drainSecondary(it, timestampedMixer!!, secondaryClock,
                                    onPhase = { phase -> secondaryPhaseUs = phase },
                                    onFrames = { frames -> secondaryFramesRead = frames },
                                    framesRead = { secondaryFramesRead },
                                    buffer = secondaryReadBuffer,
                                    timestamp = secondaryTimestamp,
                                    onValid = { secondaryValidTimestamps++ },
                                    onInvalid = { secondaryInvalidTimestamps++ },
                                    onRead = { bytes -> secondaryLastBytes = bytes },
                                )
                                val mixed = if (delayFrames != null && startupBuffer?.isSettled != true) {
                                    0
                                } else {
                                    val primaryPtsUs = if (delayFrames != null) {
                                        val origin = captureOriginUs ?: baseUs
                                        origin + (frameStart - captureOriginFrame) * 1_000_000L / SAMPLE_RATE
                                    } else measuredPts
                                    timestampedMixer.mixInto(buf, bytes, primaryPtsUs).also {
                                        if (SystemClock.elapsedRealtime() - lastMixedTraceNs >= 2_000L) {
                                            lastMixedTraceNs = SystemClock.elapsedRealtime()
                                            FileLogger.log(TAG, "mixed secondary sample primaryPtsUs=$primaryPtsUs mixed=$it coverageUs=${timestampedMixer.coverageUs()}")
                                        }
                                    }
                                }
                                if (mixed == 0 && !secondaryAlignmentWarned) {
                                    secondaryAlignmentWarned = true
                                    FileLogger.log(TAG, "mixed secondary alignment unavailable; retaining primary audio " +
                                        "validTs=$secondaryValidTimestamps invalidTs=$secondaryInvalidTimestamps phaseUs=$secondaryPhaseUs")
                                    if (!secondaryPhaseLogged && secondaryPhaseUs != null) {
                                        secondaryPhaseLogged = true
                                        FileLogger.log(TAG, "mixed secondary clock settled phaseUs=$secondaryPhaseUs")
                                    }
                                }
                                if (mixed > 0 && frameStart * 1_000_000L / SAMPLE_RATE - lastSecondaryMixLogUs >= 10_000_000L) {
                                    lastSecondaryMixLogUs = frameStart * 1_000_000L / SAMPLE_RATE
                                    FileLogger.log(TAG, "mixed secondary aligned frames=$mixed bufferedBytes=${timestampedMixer.bufferedBytes} discarded=${timestampedMixer.discardedFrames()} coverageUs=${timestampedMixer.coverageUs()}")
                                } else if (SystemClock.elapsedRealtime() % 5_000L < 100L) {
                                    val primaryPtsUs = if (delayFrames != null) {
                                        (captureOriginUs ?: baseUs) + (frameStart - captureOriginFrame) * 1_000_000L / SAMPLE_RATE
                                    } else measuredPts
                                    FileLogger.log(TAG, "mixed secondary no-overlap primaryPtsUs=$primaryPtsUs " +
                                        "coverageUs=${timestampedMixer.coverageUs()} bufferedBytes=${timestampedMixer.bufferedBytes}")
                                }
                            }
                            if (anchorFrames >= 0 && frameStart >= nextAnchorTraceFrames && frameStart <= SAMPLE_RATE * 4) {
                                nextAnchorTraceFrames = frameStart + SAMPLE_RATE / 10
                                FileLogger.log(TAG, "audio startup anchor frames=$frameStart originUs=${measuredPts - frameStart * 1_000_000L / SAMPLE_RATE} " +
                                    "fallbackBaseUs=$baseUs anchorFrame=$anchorFrames anchorUs=$anchorNanoUs")
                            }
                            if (firstInputPtsUs == null && anchorFrames >= 0 && startupBuffer?.isSettled != true) {
                                val origin = measuredPts - frameStart * 1_000_000L / SAMPLE_RATE
                                captureOriginUs = minOf(captureOriginUs ?: origin, origin)
                                captureOriginFrame = 0
                            }
                            if (startupBuffer != null && !startupBuffer.isSettled) {
                                // add copies the mixed/upmixed bytes before the codec reuses buf.
                                check(startupBuffer.add(buf, bytes, frameStart) == AudioStartupBuffer.AddResult.ACCEPTED) {
                                    "startup PCM exceeded ${startupBuffer.maxBytes}-byte limit"
                                }
                                // Use repeated agreeing hardware windows, with a one-second
                                // collection deadline and deterministic fallback if unavailable.
                                if (settledPhaseUs != null || frameStart >= SAMPLE_RATE) {
                                    captureOriginUs = settledPhaseUs ?: baseUs
                                    captureOriginFrame = 0L
                                    FileLogger.log(TAG, "audio startup phase settled=${settledPhaseUs != null} " +
                                        "phaseUs=$captureOriginUs stagedFrames=${framesRead}")
                                    startupBuffer.settle(checkNotNull(captureOriginUs))
                                    replayAnchorFrames = anchorFrames
                                    replayAnchorUs = anchorNanoUs
                                }
                                codec.queueInputBuffer(inIdx, 0, 0, baseUs, 0)
                            } else {
                                if (captureOriginUs == null) {
                                    captureOriginUs = measuredPts
                                    captureOriginFrame = frameStart
                                }
                                val pts = if (delayFrames != null) {
                                    checkNotNull(captureOriginUs) + (frameStart - captureOriginFrame) * 1_000_000L / SAMPLE_RATE
                                } else measuredPts
                                enqueuePcm(inIdx, buf, bytes, pts, frameStart, anchorFrames, anchorNanoUs)
                            }
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, baseUs, 0)
                        }
                    }
                }
                // drain 输出
                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(info, 0)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            outputFormat = codec.outputFormat
                            check(codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) == SAMPLE_RATE &&
                                codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == CHANNELS) {
                                "AAC format changed outside calibrated configuration"
                            }
                            syncProbe.observeOutputFormat(codec.outputFormat)
                            listener?.onOutputFormat(codec.outputFormat)
                        }
                        outIdx >= 0 -> {
                            syncProbe.observeAacOutput(info)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                                val buf = checkNotNull(codec.getOutputBuffer(outIdx)) { "missing AAC output buffer" }
                                run {
                                    check(info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME == 0) { "partial AAC access unit" }
                                    val data = ByteArray(info.size)
                                    buf.position(info.offset)
                                    buf.limit(info.offset + info.size)
                                    buf.get(data)
                                    val contentFrame = outputFrames - (delayFrames ?: 0)
                                    val mappedPts = if (delayFrames == null) null else if (contentFrame < 0) {
                                        firstInputPtsUs?.plus(contentFrame * 1_000_000L / SAMPLE_RATE)
                                    } else checkNotNull(sampleTimeline.presentationTimeForFrame(contentFrame)) {
                                        "AAC content frame no longer present in PCM timeline: $contentFrame"
                                    }
                                    val outputPts = if (mappedPts != null) outputClock.next(mappedPts) else info.presentationTimeUs
                                    listener?.onPacket(EncodedPacket(
                                        data, outputPts,
                                        durationUs = 1024L * 1_000_000 / SAMPLE_RATE,
                                    ))
                                    outputFrames += 1024
                                    if (delayFrames != null) sampleTimeline.removeBefore(maxOf(0L, contentFrame))
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                        }
                        else -> break
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) listener?.onError(t)
        } finally {
            running.set(false)
            synchronized(lifecycleLock) {
                activeRecords = emptyList()
                thread = null
                releaseRecords(records)
            }
            releaseCodec(codec)
        }
    }

    /** 读主路到 [buf](编码器输入),单声道源自动上混为立体声。返回立体声字节数。 */
    private fun readPrimary(primary: RecordChannel, buf: ByteBuffer, mixBuf: ByteBuffer): Int {
        buf.clear()
        if (primary.channels == CHANNELS) {
            return primary.record.read(buf, buf.remaining())
        }
        // 单声道主路(纯麦克风且设备仅支持 mono):先读 mono 再扩展
        mixBuf.clear()
        val monoBytes = primary.record.read(mixBuf, minOf(mixBuf.capacity(), buf.remaining() / 2))
        return if (monoBytes > 0) PcmMixer.monoToStereo(buf, mixBuf, monoBytes) else monoBytes
    }

    /** 按主路采样时间混入第二路；未对齐的样本不会按读取顺序补入。 */
    private fun drainSecondary(
        secondary: RecordChannel,
        mixer: TimestampedPcmMixer,
        clock: HardwareFrameClock,
        onPhase: (Long) -> Unit,
        onFrames: (Long) -> Unit,
        framesRead: () -> Long,
        buffer: ByteBuffer,
        timestamp: android.media.AudioTimestamp,
        onValid: () -> Unit,
        onInvalid: () -> Unit,
        onRead: (Int) -> Unit,
    ) {
        repeat(4) {
            buffer.clear()
            val bytes = secondary.record.read(buffer, buffer.remaining(), AudioRecord.READ_NON_BLOCKING)
            onRead(bytes)
            if (bytes <= 0) return
            val before = framesRead()
            @Suppress("DEPRECATION")
            val valid = secondary.record.getTimestamp(timestamp, android.media.AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
            if (valid) onValid() else onInvalid()
            val firstPts = if (valid) clock.timestampUs(timestamp.framePosition, timestamp.nanoTime / 1000) else null
            if (firstPts != null) {
                onPhase(firstPts - timestamp.framePosition * 1_000_000L / SAMPLE_RATE)
                val samples = ShortArray(bytes / 2)
                buffer.position(0)
                repeat(samples.size) { samples[it] = buffer.short }
                mixer.appendSecondary(samples, secondary.channels, firstPts)
            }
            onFrames(before + bytes / 2 / secondary.channels)
        }
    }

    /** 读第二路并混入 [buf] 中已采集的立体声数据。 */
    private fun mixSecondary(
        secondary: RecordChannel,
        buf: ByteBuffer,
        bytes: Int,
        mixBuf: ByteBuffer,
    ) {
        val want = if (secondary.channels == 1) {
            minOf(bytes / 2, mixBuf.capacity())
        } else {
            minOf(bytes, mixBuf.capacity())
        }
        mixBuf.clear()
        val n = try {
            secondary.record.read(mixBuf, want)
        } catch (t: Throwable) {
            Log.w(TAG, "secondary read failed", t)
            return
        }
        if (n <= 0) return
        if (secondary.channels == 1) {
            PcmMixer.mixMonoIntoStereo(buf, mixBuf, n, bytes)
        } else {
            PcmMixer.mixStereoInto(buf, mixBuf, n, bytes)
        }
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecords(): List<RecordChannel> {
        val internal: RecordChannel? = when (source) {
            AudioSource.INTERNAL, AudioSource.INTERNAL_AND_MIC -> buildInternalRecord()
            else -> null
        }
        val mic: RecordChannel? = try {
            when (source) {
                AudioSource.MIC, AudioSource.INTERNAL_AND_MIC -> buildMicRecord()
                else -> null
            }
        } catch (t: Throwable) {
            internal?.let { releaseRecords(listOf(it)) }
            throw t
        }
        // 混音时一路不可用则退化为另一路;权限缺失等异常由上层兜底
        val out = listOfNotNull(internal, mic)
        check(out.isNotEmpty()) { "no usable audio source" }
        if (source == AudioSource.INTERNAL_AND_MIC && out.size == 1) {
            Log.w(TAG, "mixed source degraded to single track")
        }
        return out
    }

    @SuppressLint("MissingPermission")
    private fun buildInternalRecord(): RecordChannel? {
        if (Build.VERSION.SDK_INT < 29 || projection == null) {
            Log.w(TAG, "内录需要 Android 10+ 且持有 MediaProjection,跳过")
            return null
        }
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val record = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(pcmFormat(CHANNELS))
            .setBufferSizeInBytes(bufferSize(CHANNELS))
            .build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "internal record init failed")
            record.release()
            return null
        }
        return RecordChannel(record, CHANNELS, bufferSize(CHANNELS) / (2 * CHANNELS))
    }

    @SuppressLint("MissingPermission")
    private fun buildMicRecord(): RecordChannel? {
        // 需 RECORD_AUDIO 权限,由调用方保证。立体声不被支持时回退单声道。
        for (ch in listOf(CHANNELS, 1)) {
            val record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(pcmFormat(ch))
                .setBufferSizeInBytes(bufferSize(ch))
                .build()
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                if (ch == 1) Log.i(TAG, "mic fallback to mono")
                return RecordChannel(record, ch, bufferSize(ch) / (2 * ch))
            }
            Log.w(TAG, "mic record init failed for ${ch}ch")
            record.release()
        }
        return null
    }

    private fun pcmFormat(channels: Int): AudioFormat {
        val channelConfig = if (channels == 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        return AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(channelConfig)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
    }

    private fun bufferSize(channels: Int): Int {
        val channelConfig = if (channels == 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, channelConfig, AudioFormat.ENCODING_PCM_16BIT,
        )
        // 高负载下保留约0.5秒调度余量；同步由采样时钟映射处理，不靠缩小缓冲。
        return maxOf(minBuf * 4, SAMPLE_RATE / 2 * channels * 2)
    }
}
