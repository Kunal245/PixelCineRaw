package com.kunal.pixelcineraw.camera

import android.app.Application
import android.content.ContentUris
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kunal.pixelcineraw.audio.AudioEngine
import com.kunal.pixelcineraw.raw.RawDngRecorder
import com.kunal.pixelcineraw.video.HdrToSdrExporter
import com.kunal.pixelcineraw.video.HevcLogRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RecordedClip(
    val uri: Uri,
    val displayName: String,
    val dateAddedSec: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val thumbnail: Bitmap? = null,
    val colorTransfer: Int = -1,
    val colorStandard: Int = -1,
    val fps: Int = 0,
    val rotation: Int = 0
) {
    val isIgSdr: Boolean
        get() = displayName.contains("_IG_SDR", ignoreCase = true)

    val isHdr10Plus: Boolean
        get() = colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084

    val isHlg10: Boolean
        get() = colorTransfer == MediaFormat.COLOR_TRANSFER_HLG

    val colorBadge: String
        get() = when {
            isHdr10Plus -> "HDR10+ PQ"
            isHlg10 -> "HLG10"
            colorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO || isIgSdr -> "REC.709 SDR"
            else -> "MP4"
        }
}

/**
 * ViewModel managing the cinema camera lifecycle, manual controls, monitoring telemetry,
 * 10-bit HEVC Log video recording, RAW Bayer DNG capture, and in-app gallery / IG SDR export.
 */
class CinemaViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "CinemaViewModel"
    }

    val cameraController = Camera2Controller(application.applicationContext, viewModelScope)
    val state: StateFlow<CinemaState> = cameraController.state
    val recordingTimerSeconds: StateFlow<Long> = cameraController.recordingTimerSeconds
    val audioLevels: StateFlow<Pair<Float, Float>> = cameraController.audioLevels
    val histogramData: StateFlow<HistogramData> = cameraController.histogramData

    val audioEngine = AudioEngine(application.applicationContext) { peakL, peakR ->
        cameraController.updateAudioLevels(peakL, peakR)
    }

    val hevcRecorder = HevcLogRecorder(application.applicationContext, audioEngine)
    val rawDngRecorder = RawDngRecorder(application.applicationContext)

    private val telemetryMonitor = SystemTelemetryMonitor(application.applicationContext) { battery, storageGb, thermal, mic ->
        cameraController.updateTelemetry(battery, storageGb, thermal, mic)
    }

    private val _galleryClips = MutableStateFlow<List<RecordedClip>>(emptyList())
    val galleryClips: StateFlow<List<RecordedClip>> = _galleryClips.asStateFlow()

    private val _selectedClipUri = MutableStateFlow<Uri?>(null)
    val selectedClipUri: StateFlow<Uri?> = _selectedClipUri.asStateFlow()

    private val _isExportingIgSdr = MutableStateFlow(false)
    val isExportingIgSdr: StateFlow<Boolean> = _isExportingIgSdr.asStateFlow()

    private val _exportProgress = MutableStateFlow(0f)
    val exportProgress: StateFlow<Float> = _exportProgress.asStateFlow()

    private val _exportingClipName = MutableStateFlow<String?>(null)
    val exportingClipName: StateFlow<String?> = _exportingClipName.asStateFlow()

    private val _exportedShareEvent = MutableStateFlow<HdrToSdrExporter.ExportResult?>(null)
    val exportedShareEvent: StateFlow<HdrToSdrExporter.ExportResult?> = _exportedShareEvent.asStateFlow()

    private val _exportError = MutableStateFlow<String?>(null)
    val exportError: StateFlow<String?> = _exportError.asStateFlow()

    private var exportJob: Job? = null

    init {
        audioEngine.start()
        telemetryMonitor.start()

        val initialBadge = HevcLogRecorder.getChromaBadge(cameraController.state.value.intraFrameMode)
        cameraController.setEncoderChromaBadge(initialBadge)

        hevcRecorder.onMetricsUpdate = { secs, bytes, dropped ->
            cameraController.updateRecordingMetrics(secs, bytes, dropped)
        }

        rawDngRecorder.onMetricsUpdate = { secs, bytes, dropped ->
            cameraController.updateRecordingMetrics(secs, bytes, dropped)
        }

        loadLatestClipThumbnail()
    }

    fun loadLatestClipThumbnail() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val projection = arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DATE_ADDED
                )
                val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
                val selectionArgs = arrayOf("%Movies/PixelCineRaw%")
                val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC, ${MediaStore.Video.Media._ID} DESC"

                val resolver = getApplication<Application>().contentResolver
                val queryUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI

                resolver.query(queryUri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                        val id = cursor.getLong(idColumn)
                        val contentUri = ContentUris.withAppendedId(queryUri, id)

                        val thumbnail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            try {
                                resolver.loadThumbnail(contentUri, android.util.Size(160, 160), null)
                            } catch (e: Exception) {
                                null
                            }
                        } else null

                        cameraController.setLastRecordedClip(contentUri.toString(), thumbnail)
                    } else {
                        cameraController.setLastRecordedClip(null, null)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load latest clip thumbnail", e)
            }
        }
    }

    fun loadGalleryClips(preferredSelectUri: Uri? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val resolver = getApplication<Application>().contentResolver
                val queryUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                val projection = arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.DATE_ADDED,
                    MediaStore.Video.Media.DURATION,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.WIDTH,
                    MediaStore.Video.Media.HEIGHT
                )
                val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING} = 0"
                val selectionArgs = arrayOf("%Movies/PixelCineRaw%")
                val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC, ${MediaStore.Video.Media._ID} DESC"

                val existingMap = _galleryClips.value.associateBy { it.uri }
                val clips = mutableListOf<RecordedClip>()

                resolver.query(queryUri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                    val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                    val wCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
                    val hCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val contentUri = ContentUris.withAppendedId(queryUri, id)
                        val cached = existingMap[contentUri]
                        val displayName = cursor.getString(nameCol) ?: "PIXELCINE_$id.mp4"
                        val dateAdded = cursor.getLong(dateCol)
                        val durationMs = cursor.getLong(durCol)
                        val sizeBytes = cursor.getLong(sizeCol)
                        val w = cursor.getInt(wCol)
                        val h = cursor.getInt(hCol)

                        val thumb = cached?.thumbnail ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            try {
                                resolver.loadThumbnail(contentUri, android.util.Size(180, 180), null)
                            } catch (_: Exception) {
                                null
                            }
                        } else null

                        val baseClip = RecordedClip(
                            uri = contentUri,
                            displayName = displayName,
                            dateAddedSec = dateAdded,
                            durationMs = durationMs,
                            sizeBytes = sizeBytes,
                            width = w,
                            height = h,
                            thumbnail = thumb,
                            colorTransfer = cached?.colorTransfer ?: -1,
                            colorStandard = cached?.colorStandard ?: -1,
                            fps = cached?.fps ?: 0,
                            rotation = cached?.rotation ?: 0
                        )
                        clips.add(baseClip)
                    }
                }

                _galleryClips.value = clips
                if (clips.isNotEmpty()) {
                    val newest = clips.first()
                    cameraController.setLastRecordedClip(newest.uri.toString(), newest.thumbnail)
                } else {
                    cameraController.setLastRecordedClip(null, null)
                }

                val targetSelection = when {
                    preferredSelectUri != null && clips.any { it.uri == preferredSelectUri } -> preferredSelectUri
                    _selectedClipUri.value != null && clips.any { it.uri == _selectedClipUri.value } -> _selectedClipUri.value
                    else -> clips.firstOrNull()?.uri
                }
                _selectedClipUri.value = targetSelection

                // Probe color/FPS metadata asynchronously for unprobed clips
                val probedList = clips.map { clip ->
                    if (clip.colorTransfer >= 0 && clip.fps > 0) clip else probeClipMetadata(clip)
                }
                _galleryClips.value = probedList
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query gallery clips", e)
            }
        }
    }

    private fun probeClipMetadata(clip: RecordedClip): RecordedClip {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(getApplication(), clip.uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    val xfer = if (fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    } else MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                    val std = if (fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                        fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
                    } else MediaFormat.COLOR_STANDARD_BT709
                    val fps = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fmt.getInteger(MediaFormat.KEY_FRAME_RATE)
                    } else 0
                    val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                        fmt.getInteger(MediaFormat.KEY_ROTATION)
                    } else 0
                    val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else clip.width
                    val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else clip.height
                    return clip.copy(
                        width = if (w > 0) w else clip.width,
                        height = if (h > 0) h else clip.height,
                        colorTransfer = xfer,
                        colorStandard = std,
                        fps = fps,
                        rotation = rot
                    )
                }
            }
            clip
        } catch (_: Exception) {
            clip
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    fun selectGalleryClip(uri: Uri) {
        _selectedClipUri.value = uri
        val existing = _galleryClips.value.firstOrNull { it.uri == uri } ?: return
        if (existing.colorTransfer < 0) {
            viewModelScope.launch(Dispatchers.IO) {
                val probed = probeClipMetadata(existing)
                _galleryClips.value = _galleryClips.value.map {
                    if (it.uri == uri) probed else it
                }
            }
        }
    }

    fun exportClipToIgSdr(clip: RecordedClip) {
        if (_isExportingIgSdr.value) return
        exportJob?.cancel()
        _isExportingIgSdr.value = true
        _exportProgress.value = 0f
        _exportingClipName.value = clip.displayName
        _exportError.value = null

        exportJob = viewModelScope.launch {
            val result = HdrToSdrExporter.exportToIgSdr(
                context = getApplication(),
                sourceUri = clip.uri,
                onProgress = { progress ->
                    _exportProgress.value = progress
                }
            )
            _isExportingIgSdr.value = false
            _exportingClipName.value = null

            result.onSuccess { exportResult ->
                _exportProgress.value = 1f
                withContext(Dispatchers.Main) {
                    _exportedShareEvent.value = exportResult
                }
                val keepSelected = _selectedClipUri.value ?: clip.uri
                loadGalleryClips(preferredSelectUri = keepSelected)
                delay(1200L)
                loadGalleryClips(preferredSelectUri = _selectedClipUri.value ?: keepSelected)
            }.onFailure { err ->
                if (err !is kotlinx.coroutines.CancellationException) {
                    Log.e(TAG, "IG SDR export failed", err)
                    _exportError.value = err.message ?: "IG SDR export failed"
                }
            }
        }
    }

    fun cancelIgSdrExport() {
        exportJob?.cancel()
        exportJob = null
        _isExportingIgSdr.value = false
        _exportProgress.value = 0f
        _exportingClipName.value = null
    }

    fun consumeExportShareEvent() {
        _exportedShareEvent.value = null
    }

    fun consumeExportError() {
        _exportError.value = null
    }

    fun attachPreviewSurface(surface: Surface) {
        cameraController.attachPreviewSurface(surface)
    }

    fun detachPreviewSurface() {
        cameraController.detachPreviewSurface()
    }

    /**
     * Toggles recording between 10-bit HEVC Log mode and RAW Bayer DNG sequence mode.
     */
    fun toggleRecording() {
        val currentState = state.value
        if (currentState.isRecording) {
            stopRecording(currentState.recordingFormat)
        } else {
            startRecording(currentState)
        }
    }

    private fun startRecording(state: CinemaState) {
        try {
            when (state.recordingFormat) {
                RecordingFormat.VIDEO_PRO -> {
                    val orientationHint = cameraController.computeVideoOrientationHint()

                    // Prepare hardware video encoder in native landscape dimensions + MediaMuxer orientationHint
                    val surface = hevcRecorder.prepare(
                        resolution = state.videoResolution,
                        fps = state.targetFps,
                        bitrateMbps = state.targetBitrateMbps,
                        colorProfile = state.colorProfile,
                        codec = state.videoCodec,
                        intraFrameMode = state.intraFrameMode,
                        recordWavSidecar = state.recordWavSidecar,
                        orientationHint = orientationHint
                    )

                    cameraController.onFirstEncoderFrame = { startNs ->
                        hevcRecorder.onFirstVideoFrame(startNs)
                    }

                    val fileName = hevcRecorder.start()

                    cameraController.startRecordingSession(surface, fileName) {
                        Log.i(TAG, "Camera2 session active and streaming to landscape encoder: $fileName (orientationHint=$orientationHint)")
                    }
                }
                RecordingFormat.RAW_DNG -> {
                    val spec = state.currentSensorSpec ?: return
                    val chars = cameraController.getCameraCharacteristics(spec.cameraId)

                    cameraController.onRawFrameAvailable = { image, result ->
                        rawDngRecorder.enqueueRawFrame(image, result)
                    }

                    val sessionFolder = rawDngRecorder.start(chars)
                    cameraController.setRecordingActive(true, sessionFolder)
                    Log.i(TAG, "Started RAW DNG stream recording to $sessionFolder")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            cameraController.setRecordingActive(false)
        }
    }

    private fun stopRecording(format: RecordingFormat) {
        try {
            when (format) {
                RecordingFormat.VIDEO_PRO -> {
                    cameraController.onFirstEncoderFrame = null
                    cameraController.stopRecordingSession {
                        Log.i(TAG, "Camera2 session restored to clean preview mode")
                    }
                    hevcRecorder.stop()
                    Log.i(TAG, "Stopped video recording successfully")
                    viewModelScope.launch {
                        delay(600L)
                        loadLatestClipThumbnail()
                    }
                }
                RecordingFormat.RAW_DNG -> {
                    cameraController.onRawFrameAvailable = null
                    rawDngRecorder.stop()
                    cameraController.setRecordingActive(false)
                    Log.i(TAG, "Stopped RAW DNG recording successfully")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping recording", e)
            cameraController.setRecordingActive(false)
        }
    }

    override fun onCleared() {
        super.onCleared()
        exportJob?.cancel()
        if (state.value.isRecording) {
            stopRecording(state.value.recordingFormat)
        }
        audioEngine.stop()
        telemetryMonitor.stop()
        cameraController.closeCamera()
        cameraController.stopBackgroundThread()
    }
}
