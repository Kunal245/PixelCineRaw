package com.kunal.pixelcineraw.video

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.resume

/**
 * Hardware-accelerated HDR10+ / HLG10 -> Instagram-Safe Cinema Rec.709 SDR Exporter.
 *
 * Uses MediaExtractor + MediaCodec 10-bit hardware HEVC decoder (raw 10-bit PQ / HLG output,
 * without hardware COLOR_TRANSFER_SDR_VIDEO local tone-mapping so zero white edge halos occur) ->
 * SurfaceTexture -> OpenGL ES 3.0 pure per-pixel global BT.2446 / filmic HDR-to-SDR shader
 * (DataSpace range-aware 10-bit limited-range 64/1023..940/1023 PQ normalization -> ST.2084/HLG
 * to Linear Rec.2020 [100 nits = 1.0] -> exact Rec.2020-to-Rec.709 matrix -> global luminance
 * Y / (1 + 0.22 * Y) with smooth > 0.75 highlight knee + proportional RGB scaling + +6% natural
 * vibrancy -> Rec.709 OETF + 8-bit IGN dither) -> MediaCodec H.264/HEVC 8-bit BT.709
 * COLOR_RANGE_LIMITED encoder (35 Mbps VBR) + MediaMuxer with lossless original audio passthrough.
 *
 * Never modifies the original HDR10+ / HLG10 master file.
 */
object HdrToSdrExporter {

    private const val TAG = "HdrToSdrExporter"
    private const val EGL_RECORDABLE_ANDROID = 0x3142
    private const val TARGET_BITRATE_BPS = 35_000_000
    private const val CODEC_TIMEOUT_US = 10_000L
    private const val FRAME_WAIT_TIMEOUT_MS = 2_500L

    private val VERTICES = floatArrayOf(
        -1.0f, -1.0f,
         1.0f, -1.0f,
        -1.0f,  1.0f,
         1.0f,  1.0f
    )

    private val TEX_COORDS = floatArrayOf(
        0.0f, 0.0f,
        1.0f, 0.0f,
        0.0f, 1.0f,
        1.0f, 1.0f
    )

    private const val VERTEX_SHADER = """#version 300 es
uniform mat4 uSTMatrix;
in vec4 aPosition;
in vec4 aTextureCoord;
out vec2 vTextureCoord;

void main() {
    gl_Position = aPosition;
    vTextureCoord = (uSTMatrix * aTextureCoord).xy;
}
"""

    private const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

uniform samplerExternalOES sTexture;
uniform int uInputMode;      // 0 = SDR Rec.709 (or hardware COLOR_TRANSFER_SDR_VIDEO), 1 = HLG10 BT.2020, 2 = HDR10+ PQ BT.2020
uniform int uIsLimitedRange; // 1 = limited-range 64..940/1023 input, 0 = full-range 0..1023 input
in vec2 vTextureCoord;
out vec4 fragColor;

const vec3 LUMA_2020 = vec3(0.2627, 0.6780, 0.0593);
const vec3 LUMA_709  = vec3(0.2126, 0.7152, 0.0722);

const mat3 REC2020_TO_REC709 = mat3(
     1.6604910, -0.1245505, -0.0181508,
    -0.5876411,  1.1328999, -0.1005789,
    -0.0728499, -0.0083494,  1.1187297
);

// ITU-R BT.2100 HLG Inverse OETF constants
const float HLG_A = 0.17883277;
const float HLG_B = 0.28466892;
const float HLG_C = 0.55991073;

// SMPTE ST.2084 PQ EOTF constants
const float PQ_M1 = 0.1593017578125;
const float PQ_M2 = 78.84375;
const float PQ_C1 = 0.8359375;
const float PQ_C2 = 18.8515625;
const float PQ_C3 = 18.6875;

float hlgInvOetfScalar(float ePrime) {
    float v = clamp(ePrime, 0.0, 1.0);
    if (v <= 0.5) {
        return (v * v) / 3.0;
    } else {
        return (exp((v - HLG_C) / HLG_A) + HLG_B) / 12.0;
    }
}

// Decodes HLG10 to Linear Rec.2020 normalized to 100 nits = 1.0 (1,000 nits = 10.0)
vec3 decodeHlgToLinear2020(vec3 hlgRgb) {
    vec3 src = (uIsLimitedRange == 1)
        ? clamp((hlgRgb - 0.06256) / (0.91887 - 0.06256), 0.0, 1.0)
        : clamp(hlgRgb, 0.0, 1.0);
    vec3 scene = vec3(
        hlgInvOetfScalar(src.r),
        hlgInvOetfScalar(src.g),
        hlgInvOetfScalar(src.b)
    );
    float ys = max(dot(scene, LUMA_2020), 1e-6);
    scene *= pow(ys, 0.2); // 1000-nit system OOTF gamma 1.2 -> 1.0 = 1000 nits
    return max(vec3(0.0), scene * 10.0); // 100 nits = 1.0, 1000 nits = 10.0
}

// Decodes ST.2084 PQ (normalizing 10-bit limited-range 64/1023..940/1023 pedestal when limited) to Linear Rec.2020 (100 nits = 1.0)
vec3 decodePqToLinear2020(vec3 pqRgb) {
    vec3 v = (uIsLimitedRange == 1)
        ? clamp((pqRgb - 0.06256) / (0.91887 - 0.06256), 0.0, 1.0)
        : clamp(pqRgb, 0.0, 1.0);
    vec3 vm = pow(max(v, vec3(1e-10)), vec3(1.0 / PQ_M2));
    vec3 num = max(vm - vec3(PQ_C1), vec3(0.0));
    vec3 den = max(vec3(PQ_C2) - vec3(PQ_C3) * vm, vec3(1e-6));
    vec3 l = pow(num / den, vec3(1.0 / PQ_M1)); // 1.0 = 10,000 nits
    return mix(vec3(0.0), l * 100.0, step(vec3(1e-6), v)); // nits / 100.0: 100 nits = 1.0, 1000 nits = 10.0
}

// Interleaved Gradient Noise (IGN) for band-free 8-bit skies
float ign(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

vec3 applyTriangularDither8Bit(vec3 color, vec2 fragCoord) {
    float peak = max(color.r, max(color.g, color.b));
    float blackFade = smoothstep(0.0, 0.008, peak);
    float n1 = ign(fragCoord);
    float n2 = ign(fragCoord + vec2(1.7, 3.1));
    float tri = (n1 + n2 - 1.0);
    return clamp(color + vec3(tri * (0.5 / 255.0) * blackFade), 0.0, 1.0);
}

// Standard ITU-R BT.709 Opto-Electronic Transfer Function (linear Rec.709 -> Rec.709 gamma)
vec3 encodeRec709Oetf(vec3 lin) {
    vec3 v = clamp(lin, 0.0, 1.0);
    vec3 low = 4.5 * v;
    vec3 high = 1.099 * pow(max(v, vec3(0.018)), vec3(0.45)) - 0.099;
    return mix(low, high, step(vec3(0.018), v));
}

void main() {
    vec3 src = texture(sTexture, vTextureCoord).rgb;
    vec3 outSdr;

    if (uInputMode > 0) {
        // Step 1: Decode PQ (ST.2084) / HLG to Linear Rec.2020 (100 nits = 1.0, 1000 nits = 10.0)
        vec3 rec2020 = (uInputMode == 2)
            ? decodePqToLinear2020(src)
            : decodeHlgToLinear2020(src);

        // Step 2: Convert Wide-Gamut Rec.2020 to Rec.709 Linear Space & soft-clamp out-of-gamut negatives
        vec3 rgb709 = max(REC2020_TO_REC709 * rec2020, vec3(0.0));

        // Step 3: Pure Per-Pixel Global BT.2408 (203-Nit) / Filmic Luminance Tone-Map (zero halos)
        // Scale 100-nit = 1.0 by 0.34 so 203-nit BT.2408 diffuse white maps cleanly to rich SDR mid-highlights
        vec3 rgbScaled = rgb709 * 0.34;
        float yScaled = dot(rgbScaled, LUMA_709);

        if (yScaled <= 1e-5) {
            outSdr = vec3(0.0);
        } else {
            // Crisp black-floor toe + shadow/midtone contrast anchor keeps dark clothing ink-black
            float shadowToe = mix(0.20, 1.0, smoothstep(0.0, 0.025, yScaled));
            float yContrast = pow(max(yScaled, 0.0), 1.14) * shadowToe;

            // Smooth global shoulder compression anchoring 203-550 nit sky/walls in deep 0.56-0.68 display mid-highlights
            float ySdr = yContrast / (1.0 + yContrast * 1.65);

            // Gentle specular extension above 2.4 so 1000-nit peaks roll off smoothly around 0.85-0.90 without clipping
            if (yContrast > 2.4) {
                float over = yContrast - 2.4;
                ySdr += 0.38 * (over / (1.4 + over));
            }
            ySdr = clamp(ySdr, 0.0, 1.0);

            // Proportional RGB scaling preserves exact chromaticity & edge transitions
            vec3 rgbSdr = rgbScaled * (ySdr / max(yScaled, 1e-5));

            // +10% natural color vibrancy boost in linear Rec.709 space
            float outLuma = dot(rgbSdr, LUMA_709);
            rgbSdr = max(vec3(0.0), mix(vec3(outLuma), rgbSdr, 1.10));

            // Proportional primary soft-knee above 0.85 so saturated skies/flowers never clip per-channel
            float maxC = max(rgbSdr.r, max(rgbSdr.g, rgbSdr.b));
            if (maxC > 0.85) {
                float over = maxC - 0.85;
                float targetMax = 0.85 + 0.15 * (over / (0.15 + over));
                rgbSdr *= (targetMax / maxC);
            }

            // Step 4: Encode using standard Rec.709 OETF
            outSdr = encodeRec709Oetf(rgbSdr);
        }
    } else {
        // Already Rec.709 SDR: clean pass-through blit
        outSdr = clamp(src, 0.0, 1.0);
    }

    outSdr = applyTriangularDither8Bit(outSdr, gl_FragCoord.xy);
    fragColor = vec4(outSdr, 1.0);
}
"""

    data class ExportResult(
        val outputUri: Uri,
        val displayName: String,
        val width: Int,
        val height: Int,
        val rotation: Int,
        val colorStandard: Int,
        val colorTransfer: Int,
        val colorRange: Int,
        val hasAudio: Boolean
    )

    suspend fun exportToIgSdr(
        context: Context,
        sourceUri: Uri,
        onProgress: (Float) -> Unit
    ): Result<ExportResult> = withContext(Dispatchers.Default) {
        suspendCancellableCoroutine { cont ->
            val cancelled = AtomicBoolean(false)
            val thread = Thread({
                val result = runCatching {
                    transcodeBlocking(context, sourceUri, cancelled, onProgress)
                }
                if (cont.isActive) {
                    if (cancelled.get()) {
                        cont.resume(Result.failure(CancellationException("IG SDR export cancelled")))
                    } else {
                        cont.resume(result)
                    }
                }
            }, "HdrToSdrTranscoder").apply {
                priority = Thread.NORM_PRIORITY + 1
            }

            cont.invokeOnCancellation {
                cancelled.set(true)
            }
            thread.start()
        }
    }

    private fun resolveSourceDisplayName(context: Context, sourceUri: Uri): String {
        try {
            context.contentResolver.query(
                sourceUri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query display name for $sourceUri", e)
        }
        val lastSeg = sourceUri.lastPathSegment ?: "PIXELCINE_CLIP.mp4"
        return lastSeg.substringAfterLast('/')
    }

    private fun buildOutputDisplayName(sourceName: String): String {
        val base = sourceName.substringBeforeLast('.', sourceName)
            .removeSuffix("_IG_SDR")
            .ifBlank { "PIXELCINE_CLIP" }
        return "${base}_IG_SDR.mp4"
    }

    private fun transcodeBlocking(
        context: Context,
        sourceUri: Uri,
        cancelled: AtomicBoolean,
        onProgress: (Float) -> Unit
    ): ExportResult {
        val resolver = context.contentResolver
        val srcDisplayName = resolveSourceDisplayName(context, sourceUri)
        val outDisplayName = buildOutputDisplayName(srcDisplayName)

        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var outUri: Uri? = null
        var outPfd: ParcelFileDescriptor? = null

        var decoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var syncThread: HandlerThread? = null
        var encoderInputSurface: Surface? = null

        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var programId = 0
        var oesTextureId = 0

        var completedNormally = false

        try {
            videoExtractor = MediaExtractor().apply {
                setDataSource(context, sourceUri, null)
            }

            var videoTrackIndex = -1
            var audioTrackIndex = -1
            var srcVideoFormat: MediaFormat? = null
            var srcAudioFormat: MediaFormat? = null

            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrackIndex < 0) {
                    videoTrackIndex = i
                    srcVideoFormat = fmt
                } else if (mime.startsWith("audio/") && audioTrackIndex < 0) {
                    audioTrackIndex = i
                    srcAudioFormat = fmt
                }
            }

            val videoFmt = srcVideoFormat
                ?: throw IllegalStateException("No video track found in $srcDisplayName")
            val videoMime = videoFmt.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("Missing video MIME type")

            videoExtractor.selectTrack(videoTrackIndex)

            if (audioTrackIndex >= 0) {
                audioExtractor = MediaExtractor().apply {
                    setDataSource(context, sourceUri, null)
                    selectTrack(audioTrackIndex)
                }
            }

            val rawW = videoFmt.getInteger(MediaFormat.KEY_WIDTH)
            val rawH = videoFmt.getInteger(MediaFormat.KEY_HEIGHT)
            val encWidth = (rawW and 1.inv()).coerceAtLeast(2)
            val encHeight = (rawH and 1.inv()).coerceAtLeast(2)
            val rotation = if (videoFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFmt.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            val durationUs = if (videoFmt.containsKey(MediaFormat.KEY_DURATION)) {
                videoFmt.getLong(MediaFormat.KEY_DURATION)
            } else 0L
            val fps = if (videoFmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                videoFmt.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 120)
            } else 30
            val srcTransfer = if (videoFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                videoFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            } else -1
            val initialInputMode = when (srcTransfer) {
                MediaFormat.COLOR_TRANSFER_ST2084 -> 2
                MediaFormat.COLOR_TRANSFER_HLG -> 1
                else -> 0
            }

            Log.i(
                TAG,
                "Starting IG SDR export: src=$srcDisplayName (${rawW}x${rawH}, rot=$rotation, fps=$fps, xfer=$srcTransfer, inputMode=$initialInputMode, audio=${srcAudioFormat != null}) -> $outDisplayName"
            )

            // Create pending MediaStore entry
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, outDisplayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/PixelCineRaw")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            outUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create MediaStore output for $outDisplayName")
            outPfd = resolver.openFileDescriptor(outUri, "rw")
                ?: throw IllegalStateException("Failed to open output file descriptor for $outUri")

            val activeMuxer = MediaMuxer(outPfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                setOrientationHint(rotation)
            }
            muxer = activeMuxer

            // Configure 8-bit Rec.709 SDR hardware encoder (H.264 High Profile @ 35 Mbps first, HEVC fallback)
            val (configuredEncoder, configuredColorRange) = configureSdrEncoder(encWidth, encHeight, fps)
            encoder = configuredEncoder
            encoderInputSurface = encoder.createInputSurface()

            // Set up EGL & OpenGL ES 3.0 shader bound to encoderInputSurface
            val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (dpy == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("eglGetDisplay failed")
            eglDisplay = dpy
            val vers = IntArray(2)
            if (!EGL14.eglInitialize(dpy, vers, 0, vers, 1)) {
                throw IllegalStateException("eglInitialize failed")
            }

            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(dpy, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                throw IllegalStateException("eglChooseConfig failed")
            }
            val eglConfig = configs[0]!!

            val ctxAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(dpy, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) throw IllegalStateException("eglCreateContext failed")

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(dpy, eglConfig, encoderInputSurface, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) throw IllegalStateException("eglCreateWindowSurface failed")

            if (!EGL14.eglMakeCurrent(dpy, eglSurface, eglSurface, eglContext)) {
                throw IllegalStateException("eglMakeCurrent failed")
            }

            // Build GL program & OES texture
            programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            val texIds = IntArray(1)
            GLES30.glGenTextures(1, texIds, 0)
            oesTextureId = texIds[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            val vertexBuf = createFloatBuffer(VERTICES)
            val texCoordBuf = createFloatBuffer(TEX_COORDS)
            val aPosLoc = GLES30.glGetAttribLocation(programId, "aPosition")
            val aTexLoc = GLES30.glGetAttribLocation(programId, "aTextureCoord")
            val uStMatLoc = GLES30.glGetUniformLocation(programId, "uSTMatrix")
            val sTexLoc = GLES30.glGetUniformLocation(programId, "sTexture")
            val uInputModeLoc = GLES30.glGetUniformLocation(programId, "uInputMode")
            val uIsLimitedRangeLoc = GLES30.glGetUniformLocation(programId, "uIsLimitedRange")

            val frameLock = ReentrantLock()
            val frameCondition = frameLock.newCondition()
            var frameAvailable = false
            syncThread = HandlerThread("HdrToSdrFrameSync").apply { start() }
            val syncHandler = Handler(syncThread.looper)

            surfaceTexture = SurfaceTexture(oesTextureId).apply {
                setDefaultBufferSize(encWidth, encHeight)
                setOnFrameAvailableListener({
                    frameLock.withLock {
                        frameAvailable = true
                        frameCondition.signalAll()
                    }
                }, syncHandler)
            }
            decoderSurface = Surface(surfaceTexture)

            // Prevent decoder from applying internal rotation transform when MediaMuxer preserves orientationHint.
            // Do NOT set KEY_COLOR_TRANSFER_REQUEST so raw 10-bit PQ/HLG feeds directly into OpenGL
            // without hardware local tone-mapping (LTM) white halos.
            val decoderFormat = MediaFormat(videoFmt).apply {
                setInteger(MediaFormat.KEY_ROTATION, 0)
            }
            decoder = MediaCodec.createDecoderByType(videoMime).apply {
                configure(decoderFormat, decoderSurface, null, 0)
                start()
            }
            var decoderOutputTransfer = runCatching {
                val outFmt = decoder.outputFormat
                if (outFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    outFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                } else -1
            }.getOrDefault(-1)
            var decoderOutputRange = runCatching {
                val outFmt = decoder.outputFormat
                if (outFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                    outFmt.getInteger(MediaFormat.KEY_COLOR_RANGE)
                } else -1
            }.getOrDefault(-1)
            Log.i(TAG, "Configured raw 10-bit decoder (no LTM request); initial outTransfer=$decoderOutputTransfer, outRange=$decoderOutputRange")
            encoder.start()

            // Transcode state
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val stMatrix = FloatArray(16)

            var decoderInputDone = false
            var decoderOutputDone = false
            var encoderOutputDone = false

            var muxVideoTrack = -1
            var muxAudioTrack = -1
            var muxerStarted = false
            var outColorStandard = MediaFormat.COLOR_STANDARD_BT709
            var outColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO
            var outColorRange = configuredColorRange

            var audioDone = audioExtractor == null
            val audioMaxSampleSize = if (srcAudioFormat != null && srcAudioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                srcAudioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(65_536)
            } else {
                256 * 1024
            }
            val audioBuffer = ByteBuffer.allocateDirect(audioMaxSampleSize)
            val audioInfo = MediaCodec.BufferInfo()
            var lastAudioPtsUs = -1L

            var lastEncodedPtsNs = -1L
            var lastVideoPtsUs: Long
            var resolvedInputMode = initialInputMode
            var resolvedLimitedRange = 0
            var loggedDataSpace = false
            var lastReportedProgress = 0f

            fun drainAudioUpTo(targetPtsUs: Long, drainAll: Boolean = false) {
                val aExt = audioExtractor ?: return
                if (!muxerStarted || muxAudioTrack < 0 || audioDone) return

                while (!audioDone) {
                    val samplePts = aExt.sampleTime
                    if (samplePts < 0L) {
                        audioDone = true
                        break
                    }
                    if (!drainAll && samplePts > targetPtsUs) {
                        break
                    }
                    audioBuffer.clear()
                    val sampleSize = aExt.readSampleData(audioBuffer, 0)
                    if (sampleSize < 0) {
                        audioDone = true
                        break
                    }
                    audioBuffer.position(0)
                    audioBuffer.limit(sampleSize)
                    val safePts = if (samplePts <= lastAudioPtsUs) lastAudioPtsUs + 1L else samplePts
                    lastAudioPtsUs = safePts
                    val flags = aExt.sampleFlags
                    val codecFlags = if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    audioInfo.set(0, sampleSize, safePts, codecFlags)
                    activeMuxer.writeSampleData(muxAudioTrack, audioBuffer, audioInfo)
                    aExt.advance()
                }
            }

            fun drainEncoder() {
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(encInfo, 0L)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) {
                            throw IllegalStateException("Encoder output format changed twice")
                        }
                        val outFmt = encoder.outputFormat
                        outFmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                        outFmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                        outFmt.setInteger(MediaFormat.KEY_COLOR_RANGE, configuredColorRange)
                        outColorStandard = outFmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
                        outColorTransfer = outFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                        outColorRange = outFmt.getInteger(MediaFormat.KEY_COLOR_RANGE)

                        muxVideoTrack = activeMuxer.addTrack(outFmt)
                        if (srcAudioFormat != null) {
                            muxAudioTrack = activeMuxer.addTrack(srcAudioFormat)
                        }
                        activeMuxer.start()
                        muxerStarted = true
                        Log.i(TAG, "Muxer started: std=$outColorStandard, xfer=$outColorTransfer, range=$outColorRange, audioTrack=$muxAudioTrack")
                    } else if (outIdx >= 0) {
                        val encoded = encoder.getOutputBuffer(outIdx)
                        if (encoded != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            if (muxerStarted) {
                                encoded.position(encInfo.offset)
                                encoded.limit(encInfo.offset + encInfo.size)
                                activeMuxer.writeSampleData(muxVideoTrack, encoded, encInfo)
                                lastVideoPtsUs = encInfo.presentationTimeUs
                                drainAudioUpTo(lastVideoPtsUs + 250_000L, drainAll = false)
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderOutputDone = true
                            break
                        }
                    }
                }
            }

            onProgress(0.0f)

            while (!encoderOutputDone) {
                if (cancelled.get()) {
                    throw CancellationException("Export cancelled by user")
                }

                // 1. Feed compressed packets into decoder
                if (!decoderInputDone) {
                    val inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            decoderInputDone = true
                        } else {
                            val ptsUs = videoExtractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                // 2. Pull decoded frames from decoder -> SurfaceTexture -> GLSL shader -> encoder
                if (!decoderOutputDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, CODEC_TIMEOUT_US)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val fmt = decoder.outputFormat
                        decoderOutputTransfer = if (fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                            fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                        } else -1
                        val outStd = if (fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
                        decoderOutputRange = if (fmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) fmt.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
                        Log.i(TAG, "Decoder output format changed: std=$outStd, xfer=$decoderOutputTransfer, range=$decoderOutputRange")
                    } else if (outIdx >= 0) {
                        val doRender = decInfo.size != 0
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                        if (doRender) {
                            frameLock.withLock {
                                frameAvailable = false
                            }
                        }

                        decoder.releaseOutputBuffer(outIdx, doRender)

                        if (doRender) {
                            val gotFrame = frameLock.withLock {
                                val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FRAME_WAIT_TIMEOUT_MS)
                                while (!frameAvailable) {
                                    val remainingNs = deadlineNs - System.nanoTime()
                                    if (remainingNs <= 0L) break
                                    frameCondition.awaitNanos(remainingNs)
                                }
                                val ok = frameAvailable
                                frameAvailable = false
                                ok
                            }

                            if (!gotFrame) {
                                Log.w(TAG, "Timed out waiting for decoded frame at pts=${decInfo.presentationTimeUs}us")
                            }

                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(stMatrix)

                            if (!loggedDataSpace) {
                                val (mode, isLim) = resolveInputModeAndRange(
                                    ds = surfaceTexture.dataSpace,
                                    decoderOutputTransfer = decoderOutputTransfer,
                                    decoderOutputRange = decoderOutputRange,
                                    fallbackMode = initialInputMode
                                )
                                resolvedInputMode = mode
                                resolvedLimitedRange = isLim
                                loggedDataSpace = true
                            }

                            GLES30.glViewport(0, 0, encWidth, encHeight)
                            GLES30.glClearColor(0f, 0f, 0f, 1f)
                            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

                            GLES30.glUseProgram(programId)
                            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                            if (sTexLoc >= 0) GLES30.glUniform1i(sTexLoc, 0)
                            if (uInputModeLoc >= 0) GLES30.glUniform1i(uInputModeLoc, resolvedInputMode)
                            if (uIsLimitedRangeLoc >= 0) GLES30.glUniform1i(uIsLimitedRangeLoc, resolvedLimitedRange)
                            if (uStMatLoc >= 0) GLES30.glUniformMatrix4fv(uStMatLoc, 1, false, stMatrix, 0)

                            GLES30.glEnableVertexAttribArray(aPosLoc)
                            GLES30.glVertexAttribPointer(aPosLoc, 2, GLES30.GL_FLOAT, false, 0, vertexBuf)
                            GLES30.glEnableVertexAttribArray(aTexLoc)
                            GLES30.glVertexAttribPointer(aTexLoc, 2, GLES30.GL_FLOAT, false, 0, texCoordBuf)

                            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

                            GLES30.glDisableVertexAttribArray(aPosLoc)
                            GLES30.glDisableVertexAttribArray(aTexLoc)

                            val rawPtsNs = decInfo.presentationTimeUs.coerceAtLeast(0L) * 1000L
                            val monoPtsNs = if (rawPtsNs <= lastEncodedPtsNs) lastEncodedPtsNs + 1000L else rawPtsNs
                            lastEncodedPtsNs = monoPtsNs
                            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, monoPtsNs)
                            EGL14.eglSwapBuffers(eglDisplay, eglSurface)

                            if (durationUs > 0L) {
                                val p = (decInfo.presentationTimeUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 0.99f)
                                if (p - lastReportedProgress >= 0.01f) {
                                    lastReportedProgress = p
                                    onProgress(p)
                                }
                            }
                        }

                        if (isEos) {
                            decoderOutputDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }

                // 3. Drain encoded SDR packets & interleaved audio
                drainEncoder()
            }

            // Drain any trailing audio frames after video EOS
            if (muxerStarted && !audioDone) {
                drainAudioUpTo(Long.MAX_VALUE, drainAll = true)
            }

            // Stop muxer cleanly before finalizing MediaStore
            if (muxerStarted) {
                muxer.stop()
            }
            muxer.release()
            muxer = null

            outPfd.close()
            outPfd = null

            val doneValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            resolver.update(outUri, doneValues, null, null)

            onProgress(1.0f)
            completedNormally = true

            // Verify finalized MP4 metadata via MediaExtractor
            val verified = verifyExportedMp4(context, outUri, outColorStandard, outColorTransfer, outColorRange, srcAudioFormat != null)
            Log.i(
                TAG,
                "IG SDR export complete: $outDisplayName (std=${verified.colorStandard}, xfer=${verified.colorTransfer}, range=${verified.colorRange}, audio=${verified.hasAudio})"
            )

            return ExportResult(
                outputUri = outUri,
                displayName = outDisplayName,
                width = encWidth,
                height = encHeight,
                rotation = rotation,
                colorStandard = verified.colorStandard,
                colorTransfer = verified.colorTransfer,
                colorRange = verified.colorRange,
                hasAudio = verified.hasAudio
            )
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { videoExtractor?.release() } catch (_: Exception) {}
            try { audioExtractor?.release() } catch (_: Exception) {}

            try { decoderSurface?.release() } catch (_: Exception) {}
            try { surfaceTexture?.release() } catch (_: Exception) {}
            try { syncThread?.quitSafely() } catch (_: Exception) {}
            try { encoderInputSurface?.release() } catch (_: Exception) {}

            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                try {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (oesTextureId != 0) GLES30.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                    if (programId != 0) GLES30.glDeleteProgram(programId)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                } catch (_: Exception) {}
            }

            try { outPfd?.close() } catch (_: Exception) {}
            if (!completedNormally && outUri != null) {
                try {
                    resolver.delete(outUri, null, null)
                } catch (_: Exception) {}
            }
        }
    }

    @SuppressLint("WrongConstant")
    private fun resolveInputModeAndRange(
        ds: Int,
        decoderOutputTransfer: Int,
        decoderOutputRange: Int,
        fallbackMode: Int
    ): Pair<Int, Int> {
        val dsXfer = DataSpace.getTransfer(ds)
        val dsStd = DataSpace.getStandard(ds)
        val dsRange = DataSpace.getRange(ds)
        val hardwareSdrFromDecoder = decoderOutputTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO
        val hardwareSdrFromDataSpace = dsXfer == DataSpace.TRANSFER_SRGB ||
            dsXfer == DataSpace.TRANSFER_SMPTE_170M ||
            dsXfer == DataSpace.TRANSFER_GAMMA2_2 ||
            dsXfer == DataSpace.TRANSFER_GAMMA2_6 ||
            dsXfer == DataSpace.TRANSFER_GAMMA2_8
        val resolvedMode = when {
            hardwareSdrFromDecoder || hardwareSdrFromDataSpace -> 0
            dsXfer == DataSpace.TRANSFER_ST2084 -> 2
            dsXfer == DataSpace.TRANSFER_HLG -> 1
            else -> fallbackMode
        }
        val isLimited = when {
            dsRange == DataSpace.RANGE_LIMITED -> 1
            dsRange == DataSpace.RANGE_FULL -> 0
            decoderOutputRange == MediaFormat.COLOR_RANGE_LIMITED -> 1
            else -> 0
        }
        Log.i(
            TAG,
            "Resolved GL inputMode=$resolvedMode, limitedRange=$isLimited (decoderXfer=$decoderOutputTransfer, decoderRange=$decoderOutputRange, ds=0x${Integer.toHexString(ds)} std=$dsStd xfer=$dsXfer range=$dsRange, hwSdr=$hardwareSdrFromDecoder/$hardwareSdrFromDataSpace)"
        )
        return resolvedMode to isLimited
    }

    private data class VerifiedTrackInfo(
        val colorStandard: Int,
        val colorTransfer: Int,
        val colorRange: Int,
        val hasAudio: Boolean
    )

    private fun verifyExportedMp4(
        context: Context,
        uri: Uri,
        fallbackStd: Int,
        fallbackXfer: Int,
        fallbackRange: Int,
        fallbackAudio: Boolean
    ): VerifiedTrackInfo {
        val ext = MediaExtractor()
        return try {
            ext.setDataSource(context, uri, null)
            var std = fallbackStd
            var xfer = fallbackXfer
            var range = fallbackRange
            var hasAudio = false
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    if (fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) std = fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
                    if (fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) xfer = fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    if (fmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) range = fmt.getInteger(MediaFormat.KEY_COLOR_RANGE)
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                }
            }
            VerifiedTrackInfo(std, xfer, range, hasAudio)
        } catch (e: Exception) {
            Log.w(TAG, "Verification readback failed", e)
            VerifiedTrackInfo(fallbackStd, fallbackXfer, fallbackRange, fallbackAudio)
        } finally {
            try { ext.release() } catch (_: Exception) {}
        }
    }

    private fun configureSdrEncoder(width: Int, height: Int, fps: Int): Pair<MediaCodec, Int> {
        val mimeCandidates = listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
        val rangeCandidates = listOf(MediaFormat.COLOR_RANGE_LIMITED)
        val bitrateModeCandidates = listOf<Int?>(
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            null,
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        )
        var lastError: Exception? = null

        for (mime in mimeCandidates) {
            val profileCandidates: List<Int?> = if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                listOf(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, null)
            } else {
                listOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, null)
            }
            for (prof in profileCandidates) {
                for (colorRange in rangeCandidates) {
                    for (bitrateMode in bitrateModeCandidates) {
                        var codec: MediaCodec? = null
                        try {
                            val fmt = MediaFormat.createVideoFormat(mime, width, height).apply {
                                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                                setInteger(MediaFormat.KEY_BIT_RATE, TARGET_BITRATE_BPS)
                                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                                setInteger(MediaFormat.KEY_COLOR_RANGE, colorRange)
                                if (bitrateMode != null) {
                                    setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
                                }
                                if (prof != null) {
                                    setInteger(MediaFormat.KEY_PROFILE, prof)
                                }
                            }
                            codec = MediaCodec.createEncoderByType(mime)
                            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            Log.i(TAG, "Configured SDR encoder: mime=$mime, ${width}x${height}@${fps}fps, 35Mbps, prof=$prof, range=$colorRange, mode=$bitrateMode")
                            return codec to colorRange
                        } catch (e: Exception) {
                            lastError = e
                            try { codec?.release() } catch (_: Exception) {}
                        }
                    }
                }
            }
        }
        throw lastError ?: IllegalStateException("Failed to configure 8-bit Rec.709 SDR encoder")
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("Shader compile error: $log")
        }
        return shader
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            throw IllegalStateException("Program link error: $log")
        }
        return prog
    }
}
