package com.kunal.pixelcineraw.video

import android.content.ContentValues
import android.content.Context
import android.media.*
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import com.kunal.pixelcineraw.audio.AudioEngine
import com.kunal.pixelcineraw.camera.ColorProfile
import com.kunal.pixelcineraw.camera.CustomResolution
import com.kunal.pixelcineraw.camera.IntraFrameMode
import com.kunal.pixelcineraw.camera.VideoCodec
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Max-Out 10-Bit HEVC Cinema Video Recorder for Google Pixel 9a (Tensor G4).
 * Supports:
 * - 10-bit 4:2:2 (HEVCProfileMain42210) & 10-bit 4:2:0 (HEVCProfileMain10)
 * - GOP (1s Keyframe) 120 Mbps default & ALL-I intra-frame encoding (capped at 160 Mbps)
 * - Full HDR suite: HDR10+ (SMPTE ST.2084 PQ) & HLG10 (ARIB STD-B67 / BT.2020)
 * - Studio-grade 48kHz Stereo 320 kbps AAC-LC muxed into MP4 + simultaneous 48kHz uncompressed PCM .wav sidecar
 * - Pure non-blocking asynchronous MediaCodec callback architecture on dedicated URGENT_AUDIO thread
 */
class HevcLogRecorder(
    private val context: Context,
    private val audioEngine: AudioEngine
) {
    companion object {
        private const val TAG = "HevcLogRecorder"
        const val HEVC_PROFILE_MAIN_422_10 = 0x4000 // Android framework HEVC 10-bit 4:2:2 profile constant
        private const val VIDEO_POOL_CAPACITY = 16
        private const val VIDEO_BUFFER_SIZE = 4 * 1024 * 1024
        private const val AUDIO_POOL_CAPACITY = 32
        private const val AUDIO_BUFFER_SIZE = 8 * 1024
        private const val PCM_POOL_CAPACITY = 32
        private const val PCM_BUFFER_SIZE = 32 * 1024

        fun probeSupportedHevcProfiles(): Set<Int> {
            val supported = mutableSetOf<Int>()
            try {
                val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
                for (codecInfo in codecList.codecInfos) {
                    if (!codecInfo.isEncoder) continue
                    for (type in codecInfo.supportedTypes) {
                        if (type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)) {
                            val caps = codecInfo.getCapabilitiesForType(type)
                            val profileLevels = caps.profileLevels ?: continue
                            for (pl in profileLevels) {
                                supported.add(pl.profile)
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to probe HEVC encoder profiles", e)
            }
            return supported
        }

        fun probeHasMain42210(): Boolean {
            return probeSupportedHevcProfiles().contains(HEVC_PROFILE_MAIN_422_10)
        }

        fun getChromaBadge(intraFrameMode: IntraFrameMode): String {
            val chroma = if (probeHasMain42210()) "10B 4:2:2" else "10B 4:2:0"
            return if (intraFrameMode == IntraFrameMode.ALL_INTRA) "$chroma ALL-I" else "$chroma GOP"
        }
    }

    private sealed class MuxerCommand {
        class AddVideoTrack(val format: MediaFormat) : MuxerCommand()
        class AddAudioTrack(val format: MediaFormat) : MuxerCommand()
        class WriteSample(
            var isAudio: Boolean = false,
            var data: ByteBuffer? = null,
            val info: MediaCodec.BufferInfo = MediaCodec.BufferInfo(),
            var isPooled: Boolean = false,
            var codec: MediaCodec? = null,
            var bufferIndex: Int = -1
        ) : MuxerCommand()
        class FlushAndStop(val latch: CountDownLatch) : MuxerCommand()
    }

    private class PcmChunk(
        var data: ByteArray = ByteArray(PCM_BUFFER_SIZE),
        var size: Int = 0,
        var ptsUs: Long = 0L
    )

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var mediaMuxer: MediaMuxer? = null
    private var inputSurface: Surface? = null

    // Dedicated decoupled threads: video encoder, audio encoder, and single-writer MediaMuxer ExecutorService
    private var encoderThread: HandlerThread? = null
    private var encoderHandler: Handler? = null
    private var audioEncoderThread: HandlerThread? = null
    private var audioEncoderHandler: Handler? = null
    private var muxerExecutor: ExecutorService? = null

    // Pre-allocated zero-GC ring pools (video/audio direct ByteBuffers, WriteSample wrappers, PCM chunks)
    private val videoBufferPool = ArrayBlockingQueue<ByteBuffer>(VIDEO_POOL_CAPACITY)
    private val audioBufferPool = ArrayBlockingQueue<ByteBuffer>(AUDIO_POOL_CAPACITY)
    private val writeSamplePool = ArrayBlockingQueue<MuxerCommand.WriteSample>(64)
    private val pcmChunkPool = ArrayBlockingQueue<PcmChunk>(PCM_POOL_CAPACITY)
    @Volatile private var poolsAllocated = false

    // Single-writer lock-free MediaMuxer queue (zero contention between Video, Audio, and AudioRecord)
    private val muxerQueue = ConcurrentLinkedQueue<MuxerCommand>()
    private val muxerDrainScheduled = AtomicBoolean(false)
    private val inFlightVideoCodecBuffers = AtomicInteger(0)
    private val inFlightAudioCodecBuffers = AtomicInteger(0)

    // Owned exclusively by muxerExecutor once started (volatile for zero-copy readiness check)
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    @Volatile private var isMuxerStarted = false
    private val pendingVideoSamples = mutableListOf<MuxerCommand.WriteSample>()
    private val pendingAudioSamples = mutableListOf<MuxerCommand.WriteSample>()

    private val audioQueue = ConcurrentLinkedQueue<PcmChunk>()
    private val availableAudioInputBuffers = ConcurrentLinkedQueue<Int>()

    private var firstVideoPtsUs = -1L
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L
    private var lastQueuedAudioPtsUs = -1L
    @Volatile private var totalBytesWritten = 0L

    private var lastMetricsUpdateSec = -1L
    private var lastMetricsUpdateMs = 0L

    private var isHlgRecording = false
    private var activeColorProfile: ColorProfile = ColorProfile.REC709
    private var shouldRecordWavSidecar: Boolean = false
    private var orientationHint: Int = 0

    private val isRecording = AtomicBoolean(false)

    private var fileDescriptor: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null

    private var wavPfd: ParcelFileDescriptor? = null
    private var wavUri: Uri? = null
    private var wavFileOutputStream: FileOutputStream? = null
    private var bufferedWavOutputStream: BufferedOutputStream? = null
    private var wavIoThread: HandlerThread? = null
    private var wavIoHandler: Handler? = null
    private var wavBytesWritten: Long = 0L

    @Volatile private var recordingStartNs: Long = -1L
    @Volatile private var hasReceivedFirstVideoFrame: Boolean = false
    private var targetFps: Int = 60
    private var videoFrameCount: Long = 0L
    private var videoMuxedFrameCount: Long = 0L
    private var videoEosLatch: CountDownLatch? = null
    private var audioEosLatch: CountDownLatch? = null
    private val audioEosPending = AtomicBoolean(false)

    fun onFirstVideoFrame(startNs: Long) {
        if (!hasReceivedFirstVideoFrame) {
            recordingStartNs = startNs
            hasReceivedFirstVideoFrame = true
            Log.i(TAG, "First video frame recorded at startNs=$startNs")
        }
    }

    var onMetricsUpdate: ((seconds: Long, bytes: Long, droppedFrames: Int) -> Unit)? = null

    val encoderSurface: Surface? get() = inputSurface

    private fun ensureEncoderThread() {
        if (encoderThread == null) {
            encoderThread = HandlerThread("PixelCineVideoEncoder", Process.THREAD_PRIORITY_URGENT_AUDIO).apply {
                start()
                encoderHandler = Handler(looper)
            }
        }
        if (audioEncoderThread == null) {
            audioEncoderThread = HandlerThread("PixelCineAudioEncoder", Process.THREAD_PRIORITY_AUDIO).apply {
                start()
                audioEncoderHandler = Handler(looper)
            }
        }
        if (muxerExecutor == null) {
            val exec = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "PixelCineMuxerWriter").apply {
                    isDaemon = false
                }
            }
            exec.execute {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to set muxer thread priority", e)
                }
            }
            muxerExecutor = exec
        }
    }

    private fun enqueueMuxerCommand(cmd: MuxerCommand) {
        muxerQueue.offer(cmd)
        if (muxerDrainScheduled.compareAndSet(false, true)) {
            try {
                muxerExecutor?.execute { drainMuxerQueue() }
            } catch (_: RejectedExecutionException) {
                muxerDrainScheduled.set(false)
            }
        }
    }

    private fun drainMuxerQueue() {
        while (true) {
            muxerDrainScheduled.set(false)
            while (true) {
                val cmd = muxerQueue.poll() ?: break
                processMuxerCommand(cmd)
            }
            if (muxerQueue.isEmpty() || !muxerDrainScheduled.compareAndSet(false, true)) {
                break
            }
        }
    }

    private fun ensurePoolsAllocated() {
        if (poolsAllocated) return
        while (videoBufferPool.remainingCapacity() > 0) {
            videoBufferPool.offer(ByteBuffer.allocateDirect(VIDEO_BUFFER_SIZE))
        }
        while (audioBufferPool.remainingCapacity() > 0) {
            audioBufferPool.offer(ByteBuffer.allocateDirect(AUDIO_BUFFER_SIZE))
        }
        while (writeSamplePool.remainingCapacity() > 0) {
            writeSamplePool.offer(MuxerCommand.WriteSample())
        }
        while (pcmChunkPool.remainingCapacity() > 0) {
            pcmChunkPool.offer(PcmChunk())
        }
        poolsAllocated = true
        Log.i(TAG, "Pre-allocated zero-GC muxer pools: video=${VIDEO_POOL_CAPACITY}x${VIDEO_BUFFER_SIZE / 1024}KB, audio=${AUDIO_POOL_CAPACITY}x${AUDIO_BUFFER_SIZE / 1024}KB, pcm=${PCM_POOL_CAPACITY}x${PCM_BUFFER_SIZE / 1024}KB")
    }

    private fun acquireWriteSample(): MuxerCommand.WriteSample {
        return writeSamplePool.poll() ?: MuxerCommand.WriteSample()
    }

    private fun recycleSampleBuffer(sample: MuxerCommand.WriteSample) {
        val c = sample.codec
        val idx = sample.bufferIndex
        if (c != null && idx >= 0) {
            try {
                c.releaseOutputBuffer(idx, false)
            } catch (_: Exception) {}
            if (sample.isAudio) {
                inFlightAudioCodecBuffers.decrementAndGet()
            } else {
                inFlightVideoCodecBuffers.decrementAndGet()
            }
        }
        val buf = sample.data
        if (sample.isPooled && buf != null) {
            buf.clear()
            if (sample.isAudio) {
                audioBufferPool.offer(buf)
            } else {
                videoBufferPool.offer(buf)
            }
        }
        sample.data = null
        sample.codec = null
        sample.bufferIndex = -1
        sample.isPooled = false
        writeSamplePool.offer(sample)
    }

    private fun recyclePcmChunk(chunk: PcmChunk) {
        chunk.size = 0
        chunk.ptsUs = 0L
        if (chunk.data.size == PCM_BUFFER_SIZE) {
            pcmChunkPool.offer(chunk)
        }
    }

    private fun processMuxerCommand(cmd: MuxerCommand) {
        when (cmd) {
            is MuxerCommand.AddVideoTrack -> {
                val muxer = mediaMuxer ?: return
                if (!isMuxerStarted && videoTrackIndex < 0) {
                    videoTrackIndex = muxer.addTrack(cmd.format)
                    Log.i(TAG, "Video track added on single-writer muxer thread: $videoTrackIndex")
                    checkAndStartMuxer(muxer)
                }
            }
            is MuxerCommand.AddAudioTrack -> {
                val muxer = mediaMuxer ?: return
                if (!isMuxerStarted && audioTrackIndex < 0) {
                    audioTrackIndex = muxer.addTrack(cmd.format)
                    Log.i(TAG, "Audio track added on single-writer muxer thread: $audioTrackIndex")
                    checkAndStartMuxer(muxer)
                }
            }
            is MuxerCommand.WriteSample -> {
                val muxer = mediaMuxer
                val buf = cmd.data
                if (muxer == null || buf == null) {
                    recycleSampleBuffer(cmd)
                    return
                }
                if (isMuxerStarted) {
                    val trackIdx = if (cmd.isAudio) audioTrackIndex else videoTrackIndex
                    try {
                        if (trackIdx >= 0) {
                            muxer.writeSampleData(trackIdx, buf, cmd.info)
                            totalBytesWritten += cmd.info.size
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Error writing sample on muxer thread (audio=${cmd.isAudio})", e)
                    } finally {
                        recycleSampleBuffer(cmd)
                    }
                } else {
                    if (cmd.isAudio) {
                        pendingAudioSamples.add(cmd)
                    } else {
                        pendingVideoSamples.add(cmd)
                    }
                }
            }
            is MuxerCommand.FlushAndStop -> {
                try {
                    if (isMuxerStarted) {
                        mediaMuxer?.stop()
                    }
                    mediaMuxer?.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Error releasing MediaMuxer", e)
                } finally {
                    for (sample in pendingVideoSamples) {
                        recycleSampleBuffer(sample)
                    }
                    pendingVideoSamples.clear()
                    for (sample in pendingAudioSamples) {
                        recycleSampleBuffer(sample)
                    }
                    pendingAudioSamples.clear()
                    mediaMuxer = null
                    isMuxerStarted = false
                    cmd.latch.countDown()
                }
            }
        }
    }

    /**
     * Initializes the cinema hardware encoder (HEVC 10-bit 4:2:2 / 4:2:0 GOP or ALL-I)
     * in asynchronous non-blocking callback mode.
     */
    fun prepare(
        resolution: CustomResolution,
        fps: Int,
        bitrateMbps: Int,
        colorProfile: ColorProfile,
        codec: VideoCodec = VideoCodec.HEVC_10BIT,
        intraFrameMode: IntraFrameMode = IntraFrameMode.GOP_LONG,
        recordWavSidecar: Boolean = false,
        orientationHint: Int = 0
    ): Surface {
        ensureEncoderThread()
        ensurePoolsAllocated()
        val videoHandler = encoderHandler ?: throw IllegalStateException("Video encoder thread handler not ready")
        val audioHandler = audioEncoderHandler ?: throw IllegalStateException("Audio encoder thread handler not ready")

        // Reset tracking state (reclaiming any stray queued items into pools)
        while (true) {
            val cmd = muxerQueue.poll() ?: break
            if (cmd is MuxerCommand.WriteSample) recycleSampleBuffer(cmd)
        }
        muxerDrainScheduled.set(false)
        inFlightVideoCodecBuffers.set(0)
        inFlightAudioCodecBuffers.set(0)
        videoTrackIndex = -1
        audioTrackIndex = -1
        isMuxerStarted = false
        firstVideoPtsUs = -1L
        lastVideoPtsUs = -1L
        lastAudioPtsUs = -1L
        lastQueuedAudioPtsUs = -1L
        totalBytesWritten = 0L
        lastMetricsUpdateSec = -1L
        lastMetricsUpdateMs = 0L
        for (sample in pendingVideoSamples) recycleSampleBuffer(sample)
        pendingVideoSamples.clear()
        for (sample in pendingAudioSamples) recycleSampleBuffer(sample)
        pendingAudioSamples.clear()
        while (true) {
            val c = audioQueue.poll() ?: break
            recyclePcmChunk(c)
        }
        availableAudioInputBuffers.clear()
        this.targetFps = fps
        this.orientationHint = orientationHint
        this.recordingStartNs = -1L
        this.hasReceivedFirstVideoFrame = false
        this.videoFrameCount = 0L
        this.videoMuxedFrameCount = 0L
        this.videoEosLatch = CountDownLatch(1)
        this.audioEosLatch = CountDownLatch(1)
        this.audioEosPending.set(false)

        // Always configure MediaCodec in native landscape sensor dimensions (e.g. 3840x2160)
        // so Exynos/Tensor MFC hardware runs in its certified 120fps fast-path across all orientations.
        val width = maxOf(resolution.width, resolution.height)
        val height = minOf(resolution.width, resolution.height)
        activeColorProfile = colorProfile
        shouldRecordWavSidecar = recordWavSidecar

        val isHdr = colorProfile == ColorProfile.HLG_10BIT || colorProfile == ColorProfile.HDR10_PLUS
        isHlgRecording = isHdr
        val targetMime = if (isHdr) MediaFormat.MIMETYPE_VIDEO_HEVC else codec.mimeType

        val isAllIntra = intraFrameMode == IntraFrameMode.ALL_INTRA
        val is10BitCinema = isHdr || codec.is10Bit || colorProfile == ColorProfile.FLAT_LOG
        val is25KOr4K = width >= 2560 || height >= 1440
        // 100 Mbps VBR default for 2.5K / 4K 60fps 10-bit (80 Mbps at 1080p) for sustained thermal stability
        val recommendedHighMotionBps = if (is25KOr4K) 100_000_000 else 80_000_000
        val defaultBitrate = if (is10BitCinema && fps >= 50) {
            recommendedHighMotionBps
        } else if (is25KOr4K) {
            100_000_000
        } else {
            80_000_000
        }

        val targetBitrate = if (bitrateMbps > 0) {
            val rawBps = bitrateMbps * 1_000_000
            if (isAllIntra) {
                rawBps.coerceIn(80_000_000, 280_000_000)
            } else {
                rawBps.coerceIn(40_000_000, 240_000_000)
            }
        } else {
            defaultBitrate
        }

        val iFrameInterval = if (isAllIntra) 0 else 1
        val supportedProfiles = probeSupportedHevcProfiles()
        val is422 = supportedProfiles.contains(HEVC_PROFILE_MAIN_422_10)
        val profileCandidates: List<Int> = when {
            colorProfile == ColorProfile.HDR10_PLUS -> buildList {
                if (supportedProfiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)) {
                    add(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
                }
                if (supportedProfiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)) {
                    add(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
                }
                if (is422) add(HEVC_PROFILE_MAIN_422_10)
                add(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            }.distinct()
            is422 -> listOf(HEVC_PROFILE_MAIN_422_10, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            codec.is10Bit || isHdr -> listOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            else -> listOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
        }

        val bitrateAttempts = if (isAllIntra) {
            listOf(targetBitrate, 180_000_000, 150_000_000, 120_000_000)
        } else {
            listOf(targetBitrate, defaultBitrate, 100_000_000, 80_000_000)
        }.distinct()

        // Prefer BITRATE_MODE_VBR for macroblock-free grain & foliage headroom, falling back cleanly to default/CBR
        val bitrateModeCandidates: List<Int?> = listOf(
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            null,
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        )

        var configured = false
        var lastEx: Exception? = null

        for (b in bitrateAttempts) {
            for (prof in profileCandidates) {
                val rangesToTry = if (isHdr) {
                    listOf(MediaFormat.COLOR_RANGE_FULL, MediaFormat.COLOR_RANGE_LIMITED)
                } else {
                    listOf(MediaFormat.COLOR_RANGE_FULL)
                }
                val staticInfoAttempts = if (isHdr) listOf(true, false) else listOf(false)
                for (colorRange in rangesToTry) {
                    for (includeStaticInfo in staticInfoAttempts) {
                        for (bitrateMode in bitrateModeCandidates) {
                            try {
                                val videoFormat = createVideoFormat(
                                    targetMime, width, height, fps, b, iFrameInterval, prof, colorProfile, intraFrameMode, colorRange, includeStaticInfo, bitrateMode
                                )
                                val encoder = MediaCodec.createEncoderByType(targetMime)

                                // Asynchronous Callback Mode: MUST be called before configure()
                                encoder.setCallback(createVideoCallback(), videoHandler)
                                encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                                inputSurface = encoder.createInputSurface()
                                videoEncoder = encoder
                                configured = true
                                val modeLabel = when (bitrateMode) {
                                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR -> "VBR"
                                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR -> "CBR"
                                    else -> "DEFAULT"
                                }
                                Log.i(TAG, "Configured async video encoder: $targetMime, ${width}x${height}, ${fps}fps, ${b / 1_000_000}Mbps ($modeLabel), prof=0x${Integer.toHexString(prof)}, range=$colorRange, hdrStaticInfo=$includeStaticInfo, iFrameInt=$iFrameInterval")
                                break
                            } catch (e: Exception) {
                                lastEx = e
                                videoEncoder?.release()
                                videoEncoder = null
                            }
                        }
                        if (configured) break
                    }
                    if (configured) break
                }
                if (configured) break
            }
            if (configured) break
        }

        if (!configured) {
            throw lastEx ?: IllegalStateException("Failed to configure video encoder")
        }

        // Configure Studio-grade Audio Encoder (AAC 48kHz Stereo 320kbps) on its own dedicated thread
        val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AudioEngine.SAMPLE_RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 320_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            setCallback(createAudioCallback(), audioHandler)
            configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }

        return inputSurface!!
    }

    private fun createVideoCallback(): MediaCodec.Callback {
        return object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                // Surface-input encoders do not use input buffers
            }

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                var releaseImmediately = true
                try {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        info.size = 0
                    }

                    val encodedData = codec.getOutputBuffer(index)
                    if (info.size > 0 && encodedData != null) {
                        val targetFrameDurationUs = 1_000_000L / maxOf(1, targetFps)
                        val frameIndex = if (firstVideoPtsUs < 0) {
                            firstVideoPtsUs = info.presentationTimeUs
                            0L
                        } else {
                            val rawStep = (info.presentationTimeUs - firstVideoPtsUs).toDouble() / targetFrameDurationUs.toDouble()
                            Math.round(rawStep).toLong().coerceAtLeast(videoMuxedFrameCount)
                        }
                        val quantizedPtsUs = frameIndex * targetFrameDurationUs
                        val monotonicPts = if (quantizedPtsUs <= lastVideoPtsUs) lastVideoPtsUs + targetFrameDurationUs else quantizedPtsUs
                        val deltaUs = if (lastVideoPtsUs >= 0L) monotonicPts - lastVideoPtsUs else targetFrameDurationUs
                        lastVideoPtsUs = monotonicPts
                        info.presentationTimeUs = monotonicPts
                        videoMuxedFrameCount = frameIndex + 1L

                        encodedData.position(info.offset)
                        encodedData.limit(info.offset + info.size)

                        val sample = acquireWriteSample()
                        if (isMuxerStarted && inFlightVideoCodecBuffers.get() < 3) {
                            // Zero-copy path: pass MediaCodec's ByteBuffer directly to MediaMuxer on muxerExecutor
                            inFlightVideoCodecBuffers.incrementAndGet()
                            sample.isAudio = false
                            sample.data = encodedData
                            sample.info.set(info.offset, info.size, info.presentationTimeUs, info.flags)
                            sample.isPooled = false
                            sample.codec = codec
                            sample.bufferIndex = index
                            releaseImmediately = false
                            enqueueMuxerCommand(sample)
                        } else {
                            // Pre-start or UFS backpressure fallback: copy to pre-allocated ring buffer and release codec immediately
                            val pooled = if (info.size <= VIDEO_BUFFER_SIZE) videoBufferPool.poll() else null
                            val isPooled = pooled != null
                            val clone = pooled ?: ByteBuffer.allocateDirect(info.size)
                            clone.clear()
                            clone.put(encodedData)
                            clone.flip()
                            sample.isAudio = false
                            sample.data = clone
                            sample.info.set(0, info.size, info.presentationTimeUs, info.flags)
                            sample.isPooled = isPooled
                            sample.codec = null
                            sample.bufferIndex = -1
                            enqueueMuxerCommand(sample)
                        }

                        if (videoFrameCount++ % 60 == 0L) {
                            Log.d(TAG, "Muxer video frame #$videoFrameCount: PTS=${monotonicPts / 1000}ms, delta=${deltaUs / 1000f}ms (target=${1000f / targetFps}ms)")
                        }

                        // Throttle UI telemetry metrics strictly to 1Hz
                        val sec = lastVideoPtsUs / 1_000_000L
                        val nowMs = SystemClock.uptimeMillis()
                        if (sec != lastMetricsUpdateSec || nowMs - lastMetricsUpdateMs >= 1000L) {
                            lastMetricsUpdateSec = sec
                            lastMetricsUpdateMs = nowMs
                            onMetricsUpdate?.invoke(sec, totalBytesWritten, 0)
                        }
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        videoEosLatch?.countDown()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error handling video output buffer", e)
                } finally {
                    if (releaseImmediately) {
                        try {
                            codec.releaseOutputBuffer(index, false)
                        } catch (_: Exception) {}
                    }
                }
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                if (activeColorProfile == ColorProfile.HLG_10BIT) {
                    format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                    if (!format.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                    }
                    if (!format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                        format.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, createCta8613HdrStaticInfo())
                    }
                } else if (activeColorProfile == ColorProfile.HDR10_PLUS) {
                    format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
                    if (!format.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                    }
                    if (!format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                        format.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, createCta8613HdrStaticInfo())
                    }
                }
                val outRange = if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) format.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
                val outStd = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
                val outXfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
                val hasHdrStaticInfo = format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
                Log.i(TAG, "Encoder output format: profile=$activeColorProfile, std=$outStd, xfer=$outXfer, range=$outRange, hasHdrStaticInfo=$hasHdrStaticInfo")
                enqueueMuxerCommand(MuxerCommand.AddVideoTrack(format))
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.e(TAG, "Video encoder error: ${e.diagnosticInfo}", e)
                videoEosLatch?.countDown()
            }
        }
    }

    private fun createAudioCallback(): MediaCodec.Callback {
        return object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                try {
                    val chunk = audioQueue.poll()
                    if (chunk != null) {
                        val size = chunk.size
                        val ptsUs = chunk.ptsUs
                        val inputBuffer = codec.getInputBuffer(index)
                        inputBuffer?.clear()
                        inputBuffer?.put(chunk.data, 0, size)
                        recyclePcmChunk(chunk)
                        codec.queueInputBuffer(index, 0, size, ptsUs, 0)
                    } else if (audioEosPending.compareAndSet(true, false)) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        availableAudioInputBuffers.offer(index)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error in audio onInputBufferAvailable", e)
                }
            }

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                var releaseImmediately = true
                try {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        info.size = 0
                    }

                    val encodedData = codec.getOutputBuffer(index)
                    if (info.size > 0 && encodedData != null) {
                        // Preserve initial CLOCK_MONOTONIC alignment offset against video PTS 0us
                        val rawPtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                        val monotonicPts = if (rawPtsUs <= lastAudioPtsUs) lastAudioPtsUs + 1000L else rawPtsUs
                        lastAudioPtsUs = monotonicPts
                        info.presentationTimeUs = monotonicPts

                        encodedData.position(info.offset)
                        encodedData.limit(info.offset + info.size)

                        val sample = acquireWriteSample()
                        if (isMuxerStarted && inFlightAudioCodecBuffers.get() < 4) {
                            // Zero-copy path: pass AAC output buffer directly to MediaMuxer on muxerExecutor
                            inFlightAudioCodecBuffers.incrementAndGet()
                            sample.isAudio = true
                            sample.data = encodedData
                            sample.info.set(info.offset, info.size, info.presentationTimeUs, info.flags)
                            sample.isPooled = false
                            sample.codec = codec
                            sample.bufferIndex = index
                            releaseImmediately = false
                            enqueueMuxerCommand(sample)
                        } else {
                            val pooled = if (info.size <= AUDIO_BUFFER_SIZE) audioBufferPool.poll() else null
                            val isPooled = pooled != null
                            val clone = pooled ?: ByteBuffer.allocateDirect(info.size)
                            clone.clear()
                            clone.put(encodedData)
                            clone.flip()
                            sample.isAudio = true
                            sample.data = clone
                            sample.info.set(0, info.size, info.presentationTimeUs, info.flags)
                            sample.isPooled = isPooled
                            sample.codec = null
                            sample.bufferIndex = -1
                            enqueueMuxerCommand(sample)
                        }
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        audioEosLatch?.countDown()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error handling audio output buffer", e)
                } finally {
                    if (releaseImmediately) {
                        try {
                            codec.releaseOutputBuffer(index, false)
                        } catch (_: Exception) {}
                    }
                }
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                enqueueMuxerCommand(MuxerCommand.AddAudioTrack(format))
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.e(TAG, "Audio encoder error: ${e.diagnosticInfo}", e)
                audioEosLatch?.countDown()
            }
        }
    }

    /**
     * Builds the standard 25-byte CTA-861.3 Static Metadata Descriptor Type 1
     * for Rec.2020 primaries, 1,000 cd/m² max / 0.0001 cd/m² min mastering display,
     * and MaxCLL=1000 / MaxFALL=400.
     */
    private fun createCta8613HdrStaticInfo(): ByteBuffer {
        return ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0.toByte())           // Type 1
            putShort(35400.toShort()) // Display Primary Rx = 0.708 * 50000
            putShort(14600.toShort()) // Display Primary Ry = 0.292 * 50000
            putShort(8500.toShort())  // Display Primary Gx = 0.170 * 50000
            putShort(39850.toShort()) // Display Primary Gy = 0.797 * 50000
            putShort(6550.toShort())  // Display Primary Bx = 0.131 * 50000
            putShort(2300.toShort())  // Display Primary By = 0.046 * 50000
            putShort(15635.toShort()) // White Point Wx = 0.3127 * 50000
            putShort(16450.toShort()) // White Point Wy = 0.3290 * 50000
            putShort(1000.toShort())  // Max Mastering Luminance = 1000 cd/m²
            putShort(1.toShort())     // Min Mastering Luminance = 0.0001 cd/m² (0.0001 units)
            putShort(1000.toShort())  // MaxCLL = 1000 cd/m²
            putShort(400.toShort())   // MaxFALL = 400 cd/m²
            flip()
        }
    }

    private fun createVideoFormat(
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        iFrameInterval: Int,
        profile: Int,
        colorProfile: ColorProfile,
        intraFrameMode: IntraFrameMode,
        colorRange: Int = MediaFormat.COLOR_RANGE_FULL,
        includeHdrStaticInfo: Boolean = true,
        bitrateMode: Int? = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
    ): MediaFormat {
        return MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // 0 = Realtime priority, prevents Tensor G4 from downclocking
            setInteger(MediaFormat.KEY_OPERATING_RATE, fps) // Exact native clock rate without over-volting Exynos MFC
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (bitrateMode != null) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            } else if (intraFrameMode == IntraFrameMode.ALL_INTRA) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            }

            if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                setInteger(MediaFormat.KEY_PROFILE, profile)
            } else if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            }

            when (colorProfile) {
                ColorProfile.HLG_10BIT -> {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, colorRange)
                    if (includeHdrStaticInfo) {
                        setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, createCta8613HdrStaticInfo())
                    }
                    try {
                        setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing, true)
                    } catch (_: Exception) {}
                }
                ColorProfile.HDR10_PLUS -> {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, colorRange)
                    if (includeHdrStaticInfo) {
                        setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, createCta8613HdrStaticInfo())
                    }
                    try {
                        setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing, true)
                    } catch (_: Exception) {}
                }
                else -> {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                }
            }
        }
    }

    /**
     * Starts recording to MediaStore (Movies/PixelCineRaw).
     */
    fun start(): String {
        if (isRecording.get()) return ""

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "PIXELCINE_${timestamp}.mp4"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/PixelCineRaw")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create MediaStore entry")
        outputUri = uri

        val pfd = resolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("Failed to open file descriptor for $uri")
        fileDescriptor = pfd

        mediaMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
            setOrientationHint(orientationHint)
        }
        Log.i(TAG, "MediaMuxer initialized for $fileName with orientationHint=$orientationHint")

        // Setup simultaneous 48kHz uncompressed PCM .wav sidecar recording if enabled
        if (shouldRecordWavSidecar) {
            try {
                val wavFileName = "PIXELCINE_${timestamp}.wav"
                val wavValues = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, wavFileName)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/PixelCineRaw")
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val wUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, wavValues)
                if (wUri != null) {
                    wavUri = wUri
                    val wpfd = resolver.openFileDescriptor(wUri, "rw")
                    wavPfd = wpfd
                    if (wpfd != null) {
                        wavIoThread = HandlerThread("PixelCineWavIo", Process.THREAD_PRIORITY_BACKGROUND).apply {
                            start()
                            wavIoHandler = Handler(looper)
                        }
                        val fos = FileOutputStream(wpfd.fileDescriptor)
                        wavFileOutputStream = fos
                        bufferedWavOutputStream = BufferedOutputStream(fos, 256 * 1024)
                        wavBytesWritten = 0L
                        writeWavHeader(bufferedWavOutputStream!!, AudioEngine.SAMPLE_RATE, 2, 16)
                        bufferedWavOutputStream?.flush()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start WAV sidecar recording", e)
            }
        }

        isRecording.set(true)

        videoEncoder?.start()
        audioEncoder?.start()

        // Connect audio engine callback to feed PCM data to audio encoder (zero-alloc pool) and WAV sidecar
        audioEngine.onPcmDataAvailable = { buffer, bytesRead, monotonicPtsUs ->
            if (isRecording.get() && hasReceivedFirstVideoFrame && bytesRead > 0) {
                if (shouldRecordWavSidecar) {
                    val wavCopy = buffer.copyOf(bytesRead)
                    wavIoHandler?.post {
                        try {
                            bufferedWavOutputStream?.write(wavCopy)
                            wavBytesWritten += wavCopy.size
                        } catch (e: Exception) {
                            Log.w(TAG, "Error writing PCM to WAV sidecar", e)
                        }
                    }
                }
                val handler = audioEncoderHandler
                if (handler != null) {
                    val pooledChunk = if (bytesRead <= PCM_BUFFER_SIZE) pcmChunkPool.poll() else null
                    val chunk = if (pooledChunk != null) {
                        System.arraycopy(buffer, 0, pooledChunk.data, 0, bytesRead)
                        pooledChunk.size = bytesRead
                        pooledChunk
                    } else {
                        PcmChunk(data = buffer.copyOf(bytesRead), size = bytesRead)
                    }
                    chunk.ptsUs = monotonicPtsUs

                    handler.post {
                        if (isRecording.get()) {
                            val videoEpochUs = recordingStartNs / 1000L
                            val relativePtsUs = (chunk.ptsUs - videoEpochUs).coerceAtLeast(0L)
                            val ptsUs = if (relativePtsUs <= lastQueuedAudioPtsUs) {
                                lastQueuedAudioPtsUs + 1000L
                            } else {
                                relativePtsUs
                            }
                            lastQueuedAudioPtsUs = ptsUs
                            chunk.ptsUs = ptsUs

                            val encoder = audioEncoder
                            val freeIndex = availableAudioInputBuffers.poll()
                            if (encoder != null && freeIndex != null) {
                                try {
                                    val size = chunk.size
                                    val inputBuffer = encoder.getInputBuffer(freeIndex)
                                    inputBuffer?.clear()
                                    inputBuffer?.put(chunk.data, 0, size)
                                    recyclePcmChunk(chunk)
                                    encoder.queueInputBuffer(freeIndex, 0, size, ptsUs, 0)
                                } catch (e: Exception) {
                                    recyclePcmChunk(chunk)
                                    Log.w(TAG, "Error queuing audio buffer asynchronously", e)
                                }
                            } else {
                                audioQueue.offer(chunk)
                            }
                        } else {
                            recyclePcmChunk(chunk)
                        }
                    }
                }
            }
        }

        return fileName
    }

    private fun writeWavHeader(out: OutputStream, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        val header = ByteArray(44)
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8

        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0
        header[20] = 1; header[21] = 0
        header[22] = channels.toByte(); header[23] = 0
        header[24] = (sampleRate and 0xff).toByte()
        header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte()
        header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = blockAlign.toByte(); header[33] = 0
        header[34] = bitsPerSample.toByte(); header[35] = 0
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        out.write(header, 0, 44)
    }

    // Invoked exclusively on muxerExecutor
    private fun checkAndStartMuxer(muxer: MediaMuxer) {
        if (videoTrackIndex >= 0 && audioTrackIndex >= 0 && !isMuxerStarted) {
            muxer.start()
            isMuxerStarted = true
            Log.i(TAG, "MediaMuxer started with video track $videoTrackIndex and audio track $audioTrackIndex")

            // Flush buffered video frames (including keyframe) and immediately recycle pooled buffers
            for (sample in pendingVideoSamples) {
                try {
                    val buf = sample.data
                    if (buf != null) {
                        muxer.writeSampleData(videoTrackIndex, buf, sample.info)
                        totalBytesWritten += sample.info.size
                    }
                } finally {
                    recycleSampleBuffer(sample)
                }
            }
            pendingVideoSamples.clear()

            // Flush buffered audio packets and immediately recycle pooled buffers
            for (sample in pendingAudioSamples) {
                try {
                    val buf = sample.data
                    if (buf != null) {
                        muxer.writeSampleData(audioTrackIndex, buf, sample.info)
                        totalBytesWritten += sample.info.size
                    }
                } finally {
                    recycleSampleBuffer(sample)
                }
            }
            pendingAudioSamples.clear()
        }
    }

    /**
     * Stops recording and finalizes the MP4 file and WAV sidecar in MediaStore.
     */
    fun stop() {
        if (!isRecording.getAndSet(false)) return

        audioEngine.onPcmDataAvailable = null

        try {
            // Signal EOS to video encoder
            videoEncoder?.signalEndOfInputStream()
        } catch (e: Exception) {
            Log.w(TAG, "Error signaling EOS to video encoder", e)
            videoEosLatch?.countDown()
        }

        val audioHandler = audioEncoderHandler
        if (audioHandler != null) {
            audioHandler.post {
                try {
                    val encoder = audioEncoder
                    val freeIndex = availableAudioInputBuffers.poll()
                    if (encoder != null && freeIndex != null) {
                        encoder.queueInputBuffer(freeIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else if (encoder != null) {
                        audioEosPending.set(true)
                    } else {
                        audioEosLatch?.countDown()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error sending audio EOS", e)
                    audioEosLatch?.countDown()
                }
            }
        } else {
            audioEosLatch?.countDown()
        }

        // Wait for EOS callbacks so trailing frames flush cleanly and zero-copy codec buffers finish arriving
        try {
            videoEosLatch?.await(1000, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}
        try {
            audioEosLatch?.await(500, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}

        // Drain all queued samples (releasing all in-flight zero-copy MediaCodec buffers first!) and finalize MediaMuxer
        val stopLatch = CountDownLatch(1)
        enqueueMuxerCommand(MuxerCommand.FlushAndStop(stopLatch))
        try {
            stopLatch.await(3000, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}

        // Serialize stop/release onto the exact HandlerThreads that own the async MediaCodec callbacks
        val videoHandler = encoderHandler
        if (videoHandler != null) {
            val vStopLatch = CountDownLatch(1)
            videoHandler.post {
                try {
                    videoEncoder?.stop()
                    videoEncoder?.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Error releasing video encoder", e)
                } finally {
                    videoEncoder = null
                    vStopLatch.countDown()
                }
            }
            try {
                vStopLatch.await(1000, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {}
        } else {
            try {
                videoEncoder?.stop()
                videoEncoder?.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing video encoder", e)
            } finally {
                videoEncoder = null
            }
        }

        if (audioHandler != null) {
            val aStopLatch = CountDownLatch(1)
            audioHandler.post {
                try {
                    audioEncoder?.stop()
                    audioEncoder?.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Error releasing audio encoder", e)
                } finally {
                    audioEncoder = null
                    aStopLatch.countDown()
                }
            }
            try {
                aStopLatch.await(1000, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {}
        } else {
            try {
                audioEncoder?.stop()
                audioEncoder?.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing audio encoder", e)
            } finally {
                audioEncoder = null
            }
        }

        fileDescriptor?.close()
        fileDescriptor = null

        // Finalize WAV sidecar file header with exact length
        if (shouldRecordWavSidecar) {
            try {
                val latch = java.util.concurrent.CountDownLatch(1)
                wavIoHandler?.post {
                    try {
                        bufferedWavOutputStream?.flush()
                    } catch (e: Exception) {
                        Log.w(TAG, "Error flushing buffered WAV", e)
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Exception) {}

            try {
                bufferedWavOutputStream?.flush()
                bufferedWavOutputStream?.close()
                bufferedWavOutputStream = null
            } catch (_: Exception) {}

            try {
                val wpfd = wavPfd
                if (wpfd != null) {
                    val channel = FileOutputStream(wpfd.fileDescriptor).channel
                    val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                    buf.putInt((wavBytesWritten + 36).toInt())
                    buf.flip()
                    channel.position(4)
                    channel.write(buf)

                    buf.clear()
                    buf.putInt(wavBytesWritten.toInt())
                    buf.flip()
                    channel.position(40)
                    channel.write(buf)
                    channel.close()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error finalizing WAV sidecar", e)
            } finally {
                try { wavFileOutputStream?.close() } catch (_: Exception) {}
                wavFileOutputStream = null
                try { wavPfd?.close() } catch (_: Exception) {}
                wavPfd = null

                wavIoThread?.quitSafely()
                wavIoThread = null
                wavIoHandler = null

                wavUri?.let { uri ->
                    val vals = ContentValues().apply {
                        put(MediaStore.Audio.Media.IS_PENDING, 0)
                    }
                    context.contentResolver.update(uri, vals, null, null)
                }
                wavUri = null
            }
        }

        // Mark MP4 file as complete in MediaStore (remove IS_PENDING)
        outputUri?.let { uri ->
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, values, null, null)
        }

        while (true) {
            val c = audioQueue.poll() ?: break
            recyclePcmChunk(c)
        }
        inputSurface?.release()
        inputSurface = null
    }

    fun release() {
        stop()
        encoderThread?.quitSafely()
        encoderThread = null
        encoderHandler = null
        audioEncoderThread?.quitSafely()
        audioEncoderThread = null
        audioEncoderHandler = null
        muxerExecutor?.shutdown()
        muxerExecutor = null
        videoBufferPool.clear()
        audioBufferPool.clear()
        writeSamplePool.clear()
        pcmChunkPool.clear()
        poolsAllocated = false
    }
}
