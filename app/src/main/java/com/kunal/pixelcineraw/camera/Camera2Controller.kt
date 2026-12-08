package com.kunal.pixelcineraw.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.PixelCopy
import android.view.Surface
import android.view.WindowManager
import com.kunal.pixelcineraw.gl.HlgGlRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-performance Camera2 Controller providing low-level hardware control
 * over Google Pixel 9a (Tensor G4) camera sensors.
 */
class Camera2Controller(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "PixelCineCam2"
        private const val FOCUS_AREA_SIZE = 150
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    // Background Threading for deterministic Camera2 loop
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    // Probed Sensors
    private val _probedSensors = mutableListOf<CameraSensorSpec>()
    val probedSensors: List<CameraSensorSpec> get() = _probedSensors

    // Active Camera Objects
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var videoRecordingSurface: Surface? = null
    private var rawImageReader: ImageReader? = null
    var lastCaptureResult: TotalCaptureResult? = null
        private set
    var onRawFrameAvailable: ((Image, TotalCaptureResult) -> Unit)? = null

    // Transition Pre-matching Cache
    private var lastExposureNs: Long? = null
    private var lastIso: Int? = null
    private var lastColorGains: RggbChannelVector? = null

    // HLG Fallback & OpenGL ES BT.2020 Render Pipeline (Lazily instantiated for HLG10)
    private var hardwareHlgFallback = false
    @Volatile
    private var previewStabFallback = false
    @Volatile
    private var logNextCaptureStab = false
    @Volatile
    private var activeSessionDynamicRangeProfile: Long = DynamicRangeProfiles.STANDARD
    private var hlgGlRenderer: HlgGlRenderer? = null
    var onFirstEncoderFrame: ((Long) -> Unit)? = null
        set(value) {
            field = value
            hlgGlRenderer?.onFirstEncoderFrame = value
        }

    // Settings repository
    val settingsRepo = CameraSettingsRepository(context)

    // State flow initialized with persisted settings
    private val _state = MutableStateFlow(settingsRepo.loadSettings(CinemaState()))
    val state: StateFlow<CinemaState> = _state.asStateFlow()

    // Isolated high-frequency telemetry flows so timer/VU/histogram updates NEVER recompose the full CinemaScreen tree
    private val _recordingTimerSeconds = MutableStateFlow(0L)
    val recordingTimerSeconds: StateFlow<Long> = _recordingTimerSeconds.asStateFlow()

    private val _audioLevels = MutableStateFlow(-60f to -60f)
    val audioLevels: StateFlow<Pair<Float, Float>> = _audioLevels.asStateFlow()

    private val _histogramData = MutableStateFlow(HistogramData())
    val histogramData: StateFlow<HistogramData> = _histogramData.asStateFlow()

    // Sensor pointers
    private var mainCameraSpec: CameraSensorSpec? = null
    private var frontCameraSpec: CameraSensorSpec? = null
    private var ultraWideCameraSpec: CameraSensorSpec? = null

    // Gyroflow & Rack Focus
    private val gyroflowLogger by lazy { com.kunal.pixelcineraw.imu.GyroflowLogger(context) }
    private var rackFocusJob: kotlinx.coroutines.Job? = null

    // FPS Metering (stored without mutating UI CinemaState every second)
    private var frameCount = 0
    private var lastFpsTimestamp = System.nanoTime()
    @Volatile var currentMeasuredFps = 24.0f
        private set

    // Lock-free VSYNC Zoom Sync State
    private val pendingZoomRatio = AtomicReference<Float>(_state.value.zoomRatio)
    @Volatile private var lastAppliedZoomRatio = _state.value.zoomRatio
    @Volatile private var smoothedZoomRatio = _state.value.zoomRatio
    private var isZoomCheckScheduled = false

    // Lock-free VSYNC ISO Sync State (Sub-Stop Analog Base + Gain Boost)
    private val pendingEffectiveIso = AtomicReference<Float>(_state.value.iso.toFloat())
    @Volatile private var currentEffectiveIso = _state.value.iso.toFloat()
    @Volatile private var lastAppliedIso = _state.value.iso
    @Volatile private var lastAppliedBoost = 100
    private var isIsoCheckScheduled = false

    // Lock-free VSYNC Focus Sync State
    private val pendingFocusDistance = AtomicReference<Float>(_state.value.focusDistance)
    @Volatile private var lastAppliedFocusDistance = _state.value.focusDistance
    @Volatile private var smoothedFocusDistance = _state.value.focusDistance
    private var isFocusCheckScheduled = false

    // Lock-free VSYNC Shutter Exposure Sync State
    private val pendingExposureNs = AtomicReference<Long>(_state.value.shutterSpeedNs)
    @Volatile private var lastAppliedExposureNs = _state.value.shutterSpeedNs
    @Volatile private var smoothedExposureNs = _state.value.shutterSpeedNs.toDouble()
    private var isExposureCheckScheduled = false

    // Lock-free VSYNC White Balance Sync State
    private val pendingWbKelvin = AtomicInteger(_state.value.wbKelvin)
    private val pendingWbTint = AtomicInteger(_state.value.wbTint)
    @Volatile private var lastAppliedWbKelvin = _state.value.wbKelvin
    @Volatile private var lastAppliedWbTint = _state.value.wbTint
    @Volatile private var smoothedWbKelvin = _state.value.wbKelvin.toFloat()
    private var isWbCheckScheduled = false

    // Reusable pre-allocated Rect for zero-allocation crop regions
    private val cachedCropRect = Rect()

    // 30ms Coalesced Exposure Compensation (EV) Throttle State
    private var lastEvRequestTimeMs = 0L
    private var isEvApplyScheduled = false
    private val pendingEvApplyRunnable = Runnable {
        isEvApplyScheduled = false
        lastEvRequestTimeMs = SystemClock.uptimeMillis()
        createAndSetRepeatingRequest()
    }
    private val persistEvRunnable = Runnable {
        persistState()
    }

    // Throttled UI Readouts for Auto Exposure & Focus (prevents recomposition flooding)
    private var lastAutoExposureReadoutTime = 0L
    private var lastAutoFocusReadoutTime = 0L

    // 12Hz Telemetry & Histogram Dispatch Throttle State
    private var lastHistogramUpdateTime = 0L
    private var pendingHistogramData: HistogramData? = null
    private var isHistogramDispatchScheduled = false
    private var lastAudioUpdateTime = 0L
    private var lastMetricsUpdateTime = 0L

    // iPhone-Style Cinema Auto-ISO Controller State (180° Shutter + AUTO ISO)
    @Volatile private var currentContinuousIso = _state.value.iso.toFloat()
    @Volatile private var latestEvError = 0f
    private var autoIsoSustainedFrames = 0
    private var framesSinceLastHardwareIsoUpdate = 0
    private var activeTapMeteringRect: MeteringRectangle? = null

    // Hardware Log TonemapCurve Cache & Tap-to-Focus Auto-Resume State
    private var cachedFlatTonemapPointCount: Int = 0
    private var cachedFlatTonemapCurve: TonemapCurve? = null
    @Volatile private var aeSmoothedExposureProduct: Double = 0.0
    @Volatile private var aePrevRawExposureProduct: Double = 0.0
    @Volatile private var aeLastDamperTimestampNs: Long = 0L
    @Volatile private var aeDamperActive: Boolean = false
    @Volatile private var isTapFocusSettling: Boolean = false
    private val autoResumeContinuousAfRunnable = Runnable {
        isTapFocusSettling = false
        val stateVal = _state.value
        if (stateVal.isAeAfLocked || stateVal.focusMode == FocusMode.MANUAL) {
            return@Runnable
        }
        if (stateVal.focusMode != FocusMode.AUTO_CONTINUOUS || stateVal.tapToFocusPoint != null) {
            _state.update {
                it.copy(
                    focusMode = FocusMode.AUTO_CONTINUOUS,
                    tapToFocusPoint = null,
                    isAfConverged = false
                )
            }
        }
        val session = captureSession
        val builder = previewRequestBuilder
        val handler = cameraHandler
        if (session != null && builder != null && handler != null) {
            try {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                activeTapMeteringRect?.let { rect ->
                    val spec = _state.value.currentSensorSpec
                    if (spec != null) {
                        val chars = getCameraCharacteristics(spec.cameraId)
                        val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                        val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                        if (maxAf > 0) builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                        if (maxAe > 0) builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                    }
                }
                createAndSetRepeatingRequest()
                Log.i(TAG, "Auto-resumed CONTROL_AF_MODE_CONTINUOUS_VIDEO after tap-to-focus settle (2.5s)")
            } catch (e: Exception) {
                Log.w(TAG, "Error auto-resuming continuous AF", e)
            }
        }
    }

    init {
        startBackgroundThread()
        probeSensors()
    }

    private fun startBackgroundThread() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("PixelCineCamera", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
                start()
                cameraHandler = Handler(looper)
            }
            cameraHandler?.post {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to set URGENT_DISPLAY priority on camera thread", e)
                }
            }
        }
    }

    fun stopBackgroundThread() {
        hlgGlRenderer?.release()
        hlgGlRenderer = null
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(1000)
            cameraThread = null
            cameraHandler = null
        } catch (e: InterruptedException) {
            Log.e(TAG, "Error stopping camera thread", e)
        }
    }

    /**
     * Probes all camera sensors on the device, specifically tuning for Pixel 9a's
     * 48MP main sensor (1x), 13MP ultrawide (0.5x), and 2x crop capability.
     */
    fun probeSensors() {
        _probedSensors.clear()
        try {
            val cameraIds = cameraManager.cameraIdList.toMutableList()
            for (id in cameraManager.cameraIdList) {
                try {
                    val chars = cameraManager.getCameraCharacteristics(id)
                    chars.physicalCameraIds.forEach { physId ->
                        if (!cameraIds.contains(physId)) {
                            cameraIds.add(physId)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error querying physical IDs for $id", e)
                }
            }
            var mainWideSpec: CameraSensorSpec? = null
            var ultraWideSpec: CameraSensorSpec? = null
            var frontSpec: CameraSensorSpec? = null

            for (id in cameraIds) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue

                val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: floatArrayOf(0f)
                val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES) ?: floatArrayOf(0f)
                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
                val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 1_000_000_000L)
                val maxAnalogIso = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: 800
                val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0.0f
                val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)
                val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: Size(4000, 3000)

                val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                val isManual = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
                val isRaw = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
                val supportsOis = oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON)

                val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
                val supportsEis = eisModes.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                val supportsPreviewStab = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    eisModes.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
                } else false

                val physicalIds = chars.physicalCameraIds

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val stSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
                val shSizes = map?.getOutputSizes(android.view.SurfaceHolder::class.java)?.toList() ?: emptyList()
                val previewSizes = if (stSizes.isNotEmpty()) stSizes else shSizes
                val videoSizes = map?.getOutputSizes(android.media.MediaRecorder::class.java)?.toList() ?: emptyList()

                // Check for 10-bit dynamic range profile (Android 13+)
                val dynamicRangeProfiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                val drProfilesSet = dynamicRangeProfiles?.supportedProfiles ?: emptySet()
                val hasTenBitCapability = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT)
                val supports10Bit = hasTenBitCapability && drProfilesSet.any { it != DynamicRangeProfiles.STANDARD }
                val supportsHlg10 = supports10Bit && drProfilesSet.contains(DynamicRangeProfiles.HLG10)
                val supportsHdr10Plus = supports10Bit && (
                    drProfilesSet.contains(DynamicRangeProfiles.HDR10_PLUS) ||
                    drProfilesSet.contains(DynamicRangeProfiles.HDR10)
                )
                Log.i(TAG, "Probed sensor $id (facing=$facing): 10bitCap=$hasTenBitCapability, drProfiles=$drProfilesSet")

                // Detect ultrawide vs main wide by focal length (Pixel 9a ultrawide is ~2.2mm, main is ~6.8mm)
                val minFocal = focalLengths.minOrNull() ?: 5.0f
                val isUltraWide = (facing == CameraCharacteristics.LENS_FACING_BACK) && minFocal < 3.0f
                val isMain = (facing == CameraCharacteristics.LENS_FACING_BACK) && !isUltraWide

                val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: (if (facing == CameraCharacteristics.LENS_FACING_FRONT) 270 else 90)
                val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1.0f, 8.0f)
                val isLogicalMultiCam = (facing == CameraCharacteristics.LENS_FACING_BACK) &&
                        capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) &&
                        zoomRange.lower <= 0.6f

                val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
                val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
                val tonemapModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
                val maxTonemapCurvePoints = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
                Log.i(TAG, "Sensor $id tonemapModes=${tonemapModes.contentToString()}, maxCurvePoints=$maxTonemapCurvePoints")

                val spec = CameraSensorSpec(
                    cameraId = id,
                    lensFacing = facing,
                    focalLengths = focalLengths,
                    apertures = apertures,
                    isoRange = isoRange,
                    exposureTimeRange = exposureRange,
                    maxAnalogSensitivity = maxAnalogIso,
                    minimumFocusDistance = minFocusDist,
                    activeArraySize = activeArray,
                    pixelArraySize = pixelArray,
                    isManualSensorCapable = isManual,
                    isRawCapable = isRaw,
                    is10BitDynamicRangeSupported = supports10Bit,
                    isHlg10Supported = supportsHlg10,
                    isHdr10PlusSupported = supportsHdr10Plus,
                    supportedDynamicRangeProfiles = drProfilesSet,
                    supportsOis = supportsOis,
                    supportsEis = supportsEis,
                    supportsPreviewStabilization = supportsPreviewStab,
                    physicalCameraIds = physicalIds,
                    previewSizes = previewSizes,
                    surfaceTextureSizes = stSizes,
                    videoSizes = videoSizes,
                    supportedNoiseReductionModes = nrModes,
                    supportedEdgeModes = edgeModes,
                    supportedTonemapModes = tonemapModes,
                    maxTonemapCurvePoints = maxTonemapCurvePoints,
                    isUltraWide = isUltraWide,
                    isMainWide = isMain,
                    isLogicalMultiCamera = isLogicalMultiCam,
                    sensorOrientation = sensorOrientation,
                    zoomRatioRange = zoomRange
                )

                _probedSensors.add(spec)

                if (facing == CameraCharacteristics.LENS_FACING_FRONT && frontSpec == null) {
                    frontSpec = spec
                } else if (isLogicalMultiCam && mainWideSpec == null) {
                    mainWideSpec = spec
                } else if (isMain && mainWideSpec == null) {
                    mainWideSpec = spec
                } else if (isUltraWide && ultraWideSpec == null) {
                    ultraWideSpec = spec
                }
            }

            mainCameraSpec = mainWideSpec
            frontCameraSpec = frontSpec
            ultraWideCameraSpec = ultraWideSpec

            // Build list of supported cinema custom resolutions from selected sensor capabilities
            val initialSpec = mainWideSpec ?: _probedSensors.firstOrNull()
            val probedResolutions = buildSupportedResolutions(initialSpec)

            if (initialSpec != null) {
                val (minZ, maxZ) = zoomBoundsForSpec(initialSpec)
                _state.update { current ->
                    val matchedRes = probedResolutions.find { r ->
                        r.width == current.videoResolution.width && r.height == current.videoResolution.height
                    } ?: probedResolutions.firstOrNull { r -> r.width == 3840 && r.height == 2160 }
                      ?: probedResolutions.firstOrNull { r -> r.width == 1920 && r.height == 1080 }
                      ?: CustomResolution.UHD_4K

                    val safeIso = current.iso.coerceIn(initialSpec.isoRange.lower, initialSpec.isoRange.upper)
                    current.copy(
                        currentSensorSpec = initialSpec,
                        supportedResolutions = probedResolutions,
                        videoResolution = matchedRes,
                        iso = safeIso,
                        minZoomRatio = minZ,
                        maxZoomRatio = maxZ,
                        zoomRatio = current.zoomRatio.coerceIn(minZ, maxZ)
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to probe camera sensors", e)
        }
    }

    private fun buildSupportedResolutions(spec: CameraSensorSpec?): List<CustomResolution> {
        val resolutions = mutableListOf<CustomResolution>()
        if (spec != null) {
            val allVideoSizes: List<Size> = (spec.videoSizes + spec.previewSizes)
                .filter { it.width >= 640 && it.height >= 480 }
                .distinctBy { "${it.width}x${it.height}" }
                .sortedWith(compareByDescending<Size> { it.width * it.height }.thenByDescending { it.width })
            for (size in allVideoSizes) {
                resolutions.add(CustomResolution.fromSize(size.width, size.height))
            }
        }
        if (resolutions.isEmpty()) {
            resolutions.add(CustomResolution.FHD_1080P)
            resolutions.add(CustomResolution.UHD_4K)
        }
        return resolutions
    }

    private fun zoomBoundsForSpec(spec: CameraSensorSpec): Pair<Float, Float> {
        val minZ = if (spec.zoomRatioRange.lower < 1.0f) 0.5f else spec.zoomRatioRange.lower
        val maxZ = max(minZ, spec.zoomRatioRange.upper)
        return minZ to maxZ
    }

    private fun clampTargetFpsForSpec(spec: CameraSensorSpec, desiredFps: Int): Int {
        val ranges = try {
            getCameraCharacteristics(spec.cameraId)
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        } catch (_: Exception) {
            null
        } ?: return desiredFps

        if (ranges.any { it.lower == desiredFps && it.upper == desiredFps }) {
            return desiredFps
        }
        val bestFixed = ranges
            .filter { it.lower == it.upper && it.upper <= desiredFps }
            .maxByOrNull { it.upper }?.upper
        if (bestFixed != null) return bestFixed

        val maxUpper = ranges.maxOfOrNull { it.upper } ?: desiredFps
        return minOf(desiredFps, maxUpper).coerceAtLeast(15)
    }

    @Volatile
    private var latestActivityDisplayRotation: Int? = null
    @Volatile
    private var lastPreviewSurfaceW: Int = 0
    @Volatile
    private var lastPreviewSurfaceH: Int = 0

    fun getDisplayRotation(): Int {
        val dmRotation = try {
            (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
        } catch (_: Exception) {
            null
        }
        val rawRotation = latestActivityDisplayRotation ?: dmRotation ?: Surface.ROTATION_90
        if (_state.value.orientationLockMode == OrientationLockMode.LOCK_PORTRAIT) {
            return if (rawRotation == Surface.ROTATION_180) Surface.ROTATION_180 else Surface.ROTATION_0
        }
        return rawRotation
    }

    fun setDisplayRotation(rotation: Int) {
        latestActivityDisplayRotation = rotation
        hlgGlRenderer?.setDisplayRotation(rotation)
    }

    fun onPreviewSurfaceSizeChanged(width: Int, height: Int, rotation: Int) {
        if (width > 0 && height > 0) {
            lastPreviewSurfaceW = width
            lastPreviewSurfaceH = height
        }
        latestActivityDisplayRotation = rotation
        hlgGlRenderer?.updatePreviewSize(width, height, rotation)
    }

    /**
     * Computes MediaMuxer orientationHint (0, 90, 180, 270) relative to the native
     * landscape (ROTATION_90) encoder surface so all devices/players rotate upright in hardware.
     */
    fun computeVideoOrientationHint(): Int {
        val isFront = _state.value.currentSensorSpec?.isFrontCamera == true
        if (_state.value.orientationLockMode == OrientationLockMode.LOCK_PORTRAIT) {
            return if (isFront) 270 else 90
        }
        return if (isFront) {
            when (getDisplayRotation()) {
                Surface.ROTATION_0 -> 270
                Surface.ROTATION_90 -> 0
                Surface.ROTATION_180 -> 90
                Surface.ROTATION_270 -> 180
                else -> 270
            }
        } else {
            when (getDisplayRotation()) {
                Surface.ROTATION_0 -> 90
                Surface.ROTATION_90 -> 0
                Surface.ROTATION_180 -> 270
                Surface.ROTATION_270 -> 180
                else -> 90
            }
        }
    }

    /**
     * Attaches the preview surface and starts the camera stream.
     */
    fun attachPreviewSurface(surface: Surface) {
        previewSurface = surface
        hlgGlRenderer?.setDisplayRotation(getDisplayRotation())
        val currentSpec = _state.value.currentSensorSpec
        if (currentSpec != null) {
            openCamera(currentSpec.cameraId)
        }
    }

    fun detachPreviewSurface() {
        closeCamera()
        hlgGlRenderer?.setPreviewSurface(null, 0, 0, 0, 0)
        previewSurface = null
        lastPreviewSurfaceW = 0
        lastPreviewSurfaceH = 0
    }

    @SuppressLint("MissingPermission")
    fun openCamera(cameraId: String) {
        startBackgroundThread()
        closeCamera()

        val handler = cameraHandler ?: return

        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startCaptureSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(TAG, "Camera device error: $error")
                    camera.close()
                    cameraDevice = null
                }
            }, handler)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open camera: $cameraId", e)
        }
    }

    fun closeCamera() {
        try {
            captureSession?.stopRepeating()
            captureSession?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing capture session", e)
        } finally {
            captureSession = null
            activeSessionDynamicRangeProfile = DynamicRangeProfiles.STANDARD
        }

        try {
            cameraDevice?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing camera device", e)
        } finally {
            cameraDevice = null
        }

        rawImageReader?.close()
        rawImageReader = null
    }

    val optimalStreamSize: Size
        get() {
            val spec = _state.value.currentSensorSpec ?: return Size(3840, 2160)
            val selectedRes = _state.value.videoResolution
            val targetRatio = selectedRes.width.toFloat() / selectedRes.height.toFloat()

            // Strictly restrict to SurfaceTexture output sizes supported on hardware and <= 3840x2160
            val validSizes = (if (spec.surfaceTextureSizes.isNotEmpty()) spec.surfaceTextureSizes else spec.previewSizes)
                .filter { it.width <= 3840 && it.height <= 2160 }

            // 1. Exact match with selected video resolution (e.g. 3840x2160, 1920x1080)
            val exactMatch = validSizes.firstOrNull {
                it.width == selectedRes.width && it.height == selectedRes.height
            }
            if (exactMatch != null) return exactMatch

            // 2. Stream with matching aspect ratio (tolerance 0.02)
            val matchingAspect = validSizes
                .filter { Math.abs((it.width.toFloat() / it.height.toFloat()) - targetRatio) < 0.02f }
                .sortedByDescending { it.width * it.height }
            if (matchingAspect.isNotEmpty()) {
                val targetPixels = selectedRes.width * selectedRes.height
                return matchingAspect.firstOrNull { it.width * it.height >= targetPixels }
                    ?: matchingAspect.first()
            }

            // 3. For custom aspect ratios (e.g. 2.39:1 Scope, 1.90:1 DCI, 1:1 Square, 4:3 Open Gate):
            // Pick native 4:3 stream <= 3840x2160 (e.g. 2048x1536, 1920x1440, 1600x1200)
            val fourThreeStreams = validSizes
                .filter { Math.abs((it.width.toFloat() / it.height.toFloat()) - (4f / 3f)) < 0.05f }
                .sortedByDescending { it.width * it.height }
            if (fourThreeStreams.isNotEmpty()) {
                return fourThreeStreams.first()
            }

            // 4. Fallback: largest valid SurfaceTexture stream size <= 3840x2160
            return validSizes.maxByOrNull { it.width * it.height } ?: Size(1920, 1080)
        }

    val optimalPreviewSize: Size
        get() = optimalStreamSize

    private fun dynamicRangeProfileName(profile: Long): String = when (profile) {
        DynamicRangeProfiles.STANDARD -> "STANDARD"
        DynamicRangeProfiles.HLG10 -> "HLG10"
        DynamicRangeProfiles.HDR10 -> "HDR10"
        DynamicRangeProfiles.HDR10_PLUS -> "HDR10_PLUS"
        else -> "0x${java.lang.Long.toHexString(profile)}"
    }

    private fun resolveTargetDynamicRangeProfile(
        spec: CameraSensorSpec,
        colorProfile: ColorProfile,
        forceStandardFallback: Boolean = false
    ): Long {
        if (forceStandardFallback || hardwareHlgFallback || _state.value.recordingFormat == RecordingFormat.RAW_DNG) {
            return DynamicRangeProfiles.STANDARD
        }
        val supported = spec.supportedDynamicRangeProfiles
        if (!spec.is10BitDynamicRangeSupported || supported.isEmpty()) {
            return DynamicRangeProfiles.STANDARD
        }
        return when (colorProfile) {
            ColorProfile.HDR10_PLUS -> when {
                supported.contains(DynamicRangeProfiles.HDR10_PLUS) -> DynamicRangeProfiles.HDR10_PLUS
                supported.contains(DynamicRangeProfiles.HDR10) -> DynamicRangeProfiles.HDR10
                supported.contains(DynamicRangeProfiles.HLG10) -> DynamicRangeProfiles.HLG10
                else -> DynamicRangeProfiles.STANDARD
            }
            ColorProfile.HLG_10BIT -> when {
                supported.contains(DynamicRangeProfiles.HLG10) -> DynamicRangeProfiles.HLG10
                supported.contains(DynamicRangeProfiles.HDR10_PLUS) -> DynamicRangeProfiles.HDR10_PLUS
                supported.contains(DynamicRangeProfiles.HDR10) -> DynamicRangeProfiles.HDR10
                else -> DynamicRangeProfiles.STANDARD
            }
            else -> DynamicRangeProfiles.STANDARD
        }
    }

    /**
     * Creates a deterministic Camera2 CaptureSession supporting:
     * 1. Viewfinder preview Surface (10-bit HDR10+/HLG10 when supported, or SDR STANDARD fallback)
     * 2. Video recording Surface (when active)
     * 3. Automatic onConfigureFailed fallback to DynamicRangeProfiles.STANDARD + 10-bit GL curve
     */
    fun startCaptureSession(forceStandardFallback: Boolean = false, onConfigured: () -> Unit = {}) {
        val device = cameraDevice ?: return
        val surface = previewSurface ?: return
        val handler = cameraHandler ?: return
        val spec = _state.value.currentSensorSpec ?: return

        try {
            // Properly close existing capture session before reconfiguring
            try {
                captureSession?.stopRepeating()
                captureSession?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing previous capture session", e)
            } finally {
                captureSession = null
            }

            val streamSize = optimalStreamSize
            val vRes = _state.value.videoResolution
            val selectedDrProfile = resolveTargetDynamicRangeProfile(
                spec = spec,
                colorProfile = _state.value.colorProfile,
                forceStandardFallback = forceStandardFallback
            )

            val renderer = hlgGlRenderer ?: HlgGlRenderer(context).also {
                it.onFirstEncoderFrame = onFirstEncoderFrame
                it.setTargetFps(_state.value.targetFps)
                it.onHistogramExtracted = { data ->
                    updateHistogramData(data)
                }
                it.isAutoIsoEnabled = _state.value.isAutoIso && _state.value.isManualExposure
                it.setManualIso(_state.value.iso.toFloat())
                val activeRange = getActiveSensorIsoRange()
                it.minSensorIso = activeRange.lower.toFloat()
                it.maxSensorIso = minOf(_state.value.autoIsoCap.toFloat(), activeRange.upper.toFloat())
                it.setSensorMaxIso(getActiveSensorMaxAnalogIso())
                it.setDeband(_state.value.isDebandEnabled)
                it.setCinemaLut(_state.value.lutPreset, _state.value.showLutPreview)
                it.setLutIntensity(_state.value.lutIntensity)
                it.setLutBakeEnabled(_state.value.isLutBakeEnabled)
                it.setCinemaIspEnabled(_state.value.ispMode == IspMode.CINEMA)
                hlgGlRenderer = it
            }
            val initialUseFlatTonemap = shouldUseHardwareFlatTonemapForProfile(spec, _state.value, selectedDrProfile)
            renderer.setCinemaIspEnabled(_state.value.ispMode == IspMode.CINEMA)
            renderer.setHardwareFlatTonemap(initialUseFlatTonemap)
            renderer.setSensorMaxIso(getActiveSensorMaxAnalogIso())
            renderer.setInputDynamicRangeProfile(selectedDrProfile)

            if (!renderer.isReady) {
                renderer.initialize(
                    previewSurface = surface,
                    viewWidth = vRes.width,
                    viewHeight = vRes.height,
                    streamWidth = streamSize.width,
                    streamHeight = streamSize.height
                ) {
                    cameraHandler?.post {
                        startCaptureSession(forceStandardFallback = forceStandardFallback, onConfigured = onConfigured)
                    }
                }
                return
            }

            val rot = getDisplayRotation()
            val isPortrait = when {
                lastPreviewSurfaceW > 0 && lastPreviewSurfaceH > 0 && lastPreviewSurfaceW != lastPreviewSurfaceH ->
                    lastPreviewSurfaceW < lastPreviewSurfaceH
                else -> rot == Surface.ROTATION_0 || rot == Surface.ROTATION_180 ||
                    _state.value.orientationLockMode == OrientationLockMode.LOCK_PORTRAIT
            }
            val prevW = if (isPortrait) minOf(vRes.width, vRes.height) else maxOf(vRes.width, vRes.height)
            val prevH = if (isPortrait) maxOf(vRes.width, vRes.height) else minOf(vRes.width, vRes.height)
            val effectiveRot = when {
                prevW < prevH -> if (rot == Surface.ROTATION_180) Surface.ROTATION_180 else Surface.ROTATION_0
                prevW > prevH -> if (rot == Surface.ROTATION_270) Surface.ROTATION_270 else Surface.ROTATION_90
                else -> rot
            }
            renderer.setDisplayRotation(effectiveRot)
            renderer.setCameraOrientation(spec.isFrontCamera, spec.sensorOrientation)
            renderer.setPreviewSurface(surface, prevW, prevH, streamSize.width, streamSize.height)
            renderer.setColorMode(_state.value.colorProfile)

            if (videoRecordingSurface != null) {
                val encW = maxOf(vRes.width, vRes.height)
                val encH = minOf(vRes.width, vRes.height)
                renderer.setEncoderSurface(videoRecordingSurface, encW, encH, _state.value.targetFps)
            } else {
                renderer.setEncoderSurface(null, 0, 0)
            }

            val outputConfigs = mutableListOf<OutputConfiguration>()
            val glInputSurface = renderer.getCameraInputSurface()
            if (glInputSurface != null && glInputSurface.isValid) {
                val glOutputConfig = OutputConfiguration(glInputSurface).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        setMirrorMode(OutputConfiguration.MIRROR_MODE_NONE)
                        if (selectedDrProfile != DynamicRangeProfiles.STANDARD) {
                            setDynamicRangeProfile(selectedDrProfile)
                        }
                    }
                }
                outputConfigs.add(glOutputConfig)
                Log.i(TAG, "Camera2 OutputConfiguration camera=${spec.cameraId}, dynamicRangeProfile=${dynamicRangeProfileName(selectedDrProfile)}, colorProfile=${_state.value.colorProfile}, fps=${_state.value.targetFps}")
            } else {
                Log.w(TAG, "GL input surface invalid, falling back to direct SurfaceView")
                outputConfigs.add(OutputConfiguration(surface))
            }

            // In RAW mode, attach RAW_SENSOR stream
            if (_state.value.recordingFormat == RecordingFormat.RAW_DNG && spec.isRawCapable) {
                val rawSize = spec.pixelArraySize
                rawImageReader = ImageReader.newInstance(
                    rawSize.width,
                    rawSize.height,
                    ImageFormat.RAW_SENSOR,
                    5 // 5-frame ring buffer
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        val image = reader.acquireLatestImage()
                        val result = lastCaptureResult
                        if (image != null && result != null) {
                            onRawFrameAvailable?.invoke(image, result)
                        } else {
                            image?.close()
                        }
                    }, handler)
                    outputConfigs.add(OutputConfiguration(this.surface))
                }
            }

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputConfigs,
                Executors.newSingleThreadExecutor(),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        activeSessionDynamicRangeProfile = selectedDrProfile
                        if (selectedDrProfile != DynamicRangeProfiles.STANDARD) {
                            hardwareHlgFallback = false
                        }
                        val status = when (_state.value.colorProfile) {
                            ColorProfile.HLG_10BIT -> if (selectedDrProfile != DynamicRangeProfiles.STANDARD) {
                                HdrPipelineStatus.HW_HLG10
                            } else {
                                HdrPipelineStatus.CURVE_HLG10
                            }
                            ColorProfile.HDR10_PLUS -> HdrPipelineStatus.HDR10_PLUS
                            else -> HdrPipelineStatus.NONE
                        }
                        _state.update { it.copy(hdrPipelineStatus = status) }
                        createAndSetRepeatingRequest()
                        onConfigured()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "CaptureSession configuration failed (dynamicRangeProfile=${dynamicRangeProfileName(selectedDrProfile)}, forceStandardFallback=$forceStandardFallback)")
                        if (!forceStandardFallback && selectedDrProfile != DynamicRangeProfiles.STANDARD) {
                            Log.w(TAG, "Retrying CaptureSession with DynamicRangeProfiles.STANDARD fallback")
                            hardwareHlgFallback = true
                            cameraHandler?.post {
                                startCaptureSession(forceStandardFallback = true, onConfigured = onConfigured)
                            }
                        } else if (!previewStabFallback && _state.value.stabilizationMode == StabilizationMode.OIS_EIS) {
                            Log.w(TAG, "CaptureSession failed with Preview EIS at ${_state.value.targetFps}fps; falling back to OIS + EIS OFF")
                            previewStabFallback = true
                            cameraHandler?.post {
                                startCaptureSession(forceStandardFallback = forceStandardFallback, onConfigured = onConfigured)
                            }
                        }
                    }
                }
            )

            device.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start capture session", e)
        }
    }

    fun startRecordingSession(surface: Surface, fileName: String, onStarted: () -> Unit = {}) {
        videoRecordingSurface = surface
        _recordingTimerSeconds.value = 0L
        _state.update {
            it.copy(
                isRecording = true,
                currentSavedFilePath = fileName,
                recordingTimeSeconds = 0L,
                recordedBytes = 0L,
                droppedFramesCount = 0
            )
        }
        val vRes = _state.value.videoResolution
        // Always configure GL encoder viewport in native landscape dimensions (max x min)
        val encW = maxOf(vRes.width, vRes.height)
        val encH = minOf(vRes.width, vRes.height)
        lastMetricsUpdateTime = 0L
        hlgGlRenderer?.setRecordingActive(true)
        hlgGlRenderer?.setEncoderSurface(surface, encW, encH, _state.value.targetFps)

        if (_state.value.isGyroflowLoggingEnabled) {
            try {
                val gcsvName = fileName.removeSuffix(".mp4") + ".gcsv"
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, gcsvName)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "${android.os.Environment.DIRECTORY_MOVIES}/PixelCineRaw")
                }
                val uri = context.contentResolver.insert(android.provider.MediaStore.Files.getContentUri("external"), values)
                if (uri != null) {
                    val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                    if (pfd != null) {
                        gyroflowLogger.start(java.io.FileOutputStream(pfd.fileDescriptor))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start Gyroflow logger", e)
            }
        }

        onStarted()
    }

    fun stopRecordingSession(onStopped: () -> Unit = {}) {
        try {
            gyroflowLogger.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping Gyroflow logger", e)
        }
        hlgGlRenderer?.setRecordingActive(false)
        hlgGlRenderer?.setEncoderSurface(null, 0, 0)
        videoRecordingSurface = null
        _recordingTimerSeconds.value = 0L
        _state.update { it.copy(isRecording = false) }
        onStopped()
    }

    /**
     * Builds and submits the repeating CaptureRequest with full manual cinema controls.
     */
    fun createAndSetRepeatingRequest() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return
        val handler = cameraHandler ?: return
        val spec = _state.value.currentSensorSpec ?: return
        val stateVal = _state.value

        try {
            val template = if (stateVal.isRecording) {
                CameraDevice.TEMPLATE_RECORD
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }

            val streamSurface = hlgGlRenderer?.inputSurface ?: pSurface

            val builder = device.createCaptureRequest(template).apply {
                addTarget(streamSurface)

                // Add raw surface if in RAW mode
                rawImageReader?.let { reader ->
                    if (reader.surface.isValid) {
                        addTarget(reader.surface)
                    }
                }
            }

            // Apply Manual Sensor parameters
            applySensorParameters(builder, spec, stateVal)

            previewRequestBuilder = builder
            logNextCaptureStab = true

            try {
                session.setRepeatingRequest(builder.build(), captureCallback, handler)
            } catch (e: IllegalArgumentException) {
                if (!previewStabFallback && stateVal.stabilizationMode == StabilizationMode.OIS_EIS) {
                    Log.w(TAG, "CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION rejected at ${stateVal.targetFps}fps; falling back to OFF", e)
                    previewStabFallback = true
                    applySensorParameters(builder, spec, stateVal)
                    previewRequestBuilder = builder
                    session.setRepeatingRequest(builder.build(), captureCallback, handler)
                } else {
                    throw e
                }
            }
            lastAppliedZoomRatio = stateVal.zoomRatio
            smoothedZoomRatio = stateVal.zoomRatio
            pendingZoomRatio.set(stateVal.zoomRatio)
            lastAppliedIso = stateVal.iso
            currentEffectiveIso = stateVal.iso.toFloat()
            pendingEffectiveIso.set(stateVal.iso.toFloat())
            lastAppliedFocusDistance = stateVal.focusDistance
            smoothedFocusDistance = stateVal.focusDistance
            pendingFocusDistance.set(stateVal.focusDistance)
            lastAppliedExposureNs = stateVal.shutterSpeedNs
            smoothedExposureNs = stateVal.shutterSpeedNs.toDouble()
            pendingExposureNs.set(stateVal.shutterSpeedNs)
            lastAppliedWbKelvin = stateVal.wbKelvin
            lastAppliedWbTint = stateVal.wbTint
            smoothedWbKelvin = stateVal.wbKelvin.toFloat()
            pendingWbKelvin.set(stateVal.wbKelvin)
            pendingWbTint.set(stateVal.wbTint)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set repeating request", e)
        }
    }

    /**
     * Applies full manual camera parameters: Shutter speed / angle, ISO, Focus, WB, OIS, EIS,
     * Log tone curve, and 2x in-sensor lossless crop.
     */
    private fun applySensorParameters(
        builder: CaptureRequest.Builder,
        spec: CameraSensorSpec,
        state: CinemaState
    ) {
        // 1. Locked Constant Target FPS Range [effectiveFps, effectiveFps]
        val effectiveFps = clampTargetFpsForSpec(spec, state.targetFps)
        val fpsRange = Range(effectiveFps, effectiveFps)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)

        // 2. Anti-Banding Mode (50Hz / 60Hz / Auto / Off)
        builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, state.antiBandingMode.camera2Mode)

        // 2b. AE Metering Regions & Scene Mode Configuration (mcpro24fps Center-Weighted Protection)
        // Disables Google's aggressive night/backlight scene detection overrides so brightness doesn't pump mid-pan
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)

        val chars = getCameraCharacteristics(spec.cameraId)
        val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (maxAeRegions > 0) {
            val tapRect = activeTapMeteringRect
            if (tapRect != null) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(tapRect))
            } else {
                when (state.aeMeteringMode) {
                    AeMeteringMode.CENTER -> {
                        val activeArray = spec.activeArraySize
                        val cwW = (activeArray.width() * 0.65f).roundToInt()
                        val cwH = (activeArray.height() * 0.65f).roundToInt()
                        val cwLeft = activeArray.left + (activeArray.width() - cwW) / 2
                        val cwTop = activeArray.top + (activeArray.height() - cwH) / 2
                        val centerRect = MeteringRectangle(
                            Rect(cwLeft, cwTop, cwLeft + cwW, cwTop + cwH),
                            1000
                        )
                        val aeRegions = if (maxAeRegions >= 2) {
                            val peripheralRect = MeteringRectangle(activeArray, 150)
                            arrayOf(centerRect, peripheralRect)
                        } else {
                            arrayOf(centerRect)
                        }
                        builder.set(CaptureRequest.CONTROL_AE_REGIONS, aeRegions)
                    }
                    AeMeteringMode.MATRIX -> {
                        val fullFrameRect = MeteringRectangle(spec.activeArraySize, MeteringRectangle.METERING_WEIGHT_MAX)
                        builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(fullFrameRect))
                    }
                }
            }
        }

        val useFlatHardwareTonemap = shouldUseHardwareFlatTonemap(spec, state)
        hlgGlRenderer?.setHardwareFlatTonemap(useFlatHardwareTonemap)

        // 3. Exposure & Sensitivity (Shutter & ISO & EV)
        val useHardwareAe = !state.isManualExposure || state.isAutoIso

        if (useHardwareAe) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, state.isAeAfLocked)

            // Highlight headroom & calibrated cinema metering bias:
            // - Pixel 9a Camera2 EV 0 meters ~0.7 stops hotter than iPhone HDR, so apply a -0.7 EV
            //   hardware bias when IspMode.CINEMA, HDR10+, or HLG10 is active while keeping HUD at +0.0.
            // - In 8-bit STANDARD capture without hardware flat TonemapCurve, also apply the -1.0 EV
            //   SDR headroom bias paired with GL +1.0 EV recovery.
            val useSdrHeadroomBias = activeSessionDynamicRangeProfile == DynamicRangeProfiles.STANDARD &&
                    !useFlatHardwareTonemap &&
                    (state.colorProfile == ColorProfile.HLG_10BIT ||
                     state.colorProfile == ColorProfile.HDR10_PLUS ||
                     state.colorProfile == ColorProfile.FLAT_LOG)

            val applyCinemaEvBias = state.ispMode == IspMode.CINEMA ||
                    state.colorProfile == ColorProfile.HDR10_PLUS ||
                    state.colorProfile == ColorProfile.HLG_10BIT
            val baseCinemaEvBias = if (applyCinemaEvBias) -0.7f else 0.0f
            val headroomBias = if (useSdrHeadroomBias) -1.0f else 0.0f

            val step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: android.util.Rational(1, 3)
            val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-6, 6)
            val stepVal = step.toFloat().coerceAtLeast(0.01f)

            val targetEv = state.evCompensation + baseCinemaEvBias + headroomBias
            val evIndex = (targetEv / stepVal).roundToInt().coerceIn(range.lower, range.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)

            // If manual shutter (e.g. 180° shutter or manual speed) is selected while ISO is Auto, lock shutter speed
            if (state.isManualExposure) {
                val baseExposureNs = computeTargetShutterSpeedNs(
                    shutterAngle = state.shutterAngle,
                    targetFps = state.targetFps,
                    antiBandingMode = state.antiBandingMode,
                    manualSpeedNs = state.shutterSpeedNs,
                    shutterUnit = state.shutterUnit
                )
                val exposureNs = baseExposureNs.coerceIn(spec.exposureTimeRange.lower, spec.exposureTimeRange.upper)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
                val minFrameDurationNs = 1_000_000_000L / state.targetFps
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, minFrameDurationNs)
            }

            // Pre-match exposure from previous sensor during physical transition to eliminate brightness flash
            if (state.isTransitioningLens) {
                lastExposureNs?.let { exp ->
                    val safeExp = exp.coerceIn(spec.exposureTimeRange.lower, spec.exposureTimeRange.upper)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, safeExp)
                }
                lastIso?.let { iso ->
                    val safeIso = iso.coerceIn(spec.isoRange.lower, spec.isoRange.upper)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, safeIso)
                }
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)

            // Calculate exposure time in nanoseconds with anti-banding 180° sync
            val baseExposureNs = computeTargetShutterSpeedNs(
                shutterAngle = state.shutterAngle,
                targetFps = state.targetFps,
                antiBandingMode = state.antiBandingMode,
                manualSpeedNs = state.shutterSpeedNs,
                shutterUnit = state.shutterUnit
            )
            // Apply EV compensation bias in manual mode: 2^ev multiplier
            val evMultiplier = Math.pow(2.0, state.evCompensation.toDouble()).toFloat()
            val exposureNs = (baseExposureNs * evMultiplier).toLong()
                .coerceIn(spec.exposureTimeRange.lower, spec.exposureTimeRange.upper)

            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)

            // Hardware SENSOR_SENSITIVITY with fixed boost = 100 (avoids Tensor G4 analog/digital bank glitches)
            val activeRange = spec.isoRange
            val effectiveIso = currentEffectiveIso.coerceIn(activeRange.lower.toFloat(), activeRange.upper.toFloat())
            val applyBase = effectiveIso.roundToInt().coerceIn(activeRange.lower, activeRange.upper)

            val boostRange = chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)
            val supportsBoost = boostRange != null

            builder.set(CaptureRequest.SENSOR_SENSITIVITY, applyBase)
            if (supportsBoost) {
                builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100)
            }
            lastAppliedIso = applyBase
            lastAppliedBoost = 100

            // Clamp frame duration to ensure sensor doesn't drop target FPS
            val minFrameDurationNs = 1_000_000_000L / state.targetFps
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, minFrameDurationNs)
        }

        // 2b. Torch / Continuous Video Light
        val flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        if (flashAvailable) {
            val flashMode = if (state.isTorchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            builder.set(CaptureRequest.FLASH_MODE, flashMode)
        }

        // 3. Manual Focus / Long-Press AE+AF Lock / Tap-to-Focus Settle / Continuous AF
        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        when {
            state.isAeAfLocked || state.focusMode == FocusMode.LOCKED || isTapFocusSettling -> {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                if (maxAfRegions > 0) {
                    activeTapMeteringRect?.let { rect ->
                        builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                    }
                }
            }
            state.focusMode == FocusMode.MANUAL -> {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                val clampedDist = state.focusDistance.coerceIn(0.0f, max(0.1f, spec.minimumFocusDistance))
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, clampedDist)
            }
            state.focusMode == FocusMode.AUTO_CONTINUOUS -> {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                if (maxAfRegions > 0) {
                    activeTapMeteringRect?.let { rect ->
                        builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                    }
                }
            }
            else -> {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            }
        }

        // 4. White Balance (Manual Kelvin / Tint vs Auto)
        if (state.isManualWb) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            val rggb = ColorMath.kelvinToRggbChannelVector(state.wbKelvin, state.wbTint)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, rggb)
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY)
            // Pre-match color gains from previous sensor during physical transition to eliminate color flash
            if (state.isTransitioningLens && lastColorGains != null) {
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, lastColorGains)
            }
        }

        // 5. Hardware OIS + Cinema Preview EIS Sync (OFF / OIS / OIS+PREVIEW_EIS with graceful OFF fallback)
        when (state.stabilizationMode) {
            StabilizationMode.OFF -> {
                if (spec.supportsOis) {
                    builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                }
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            }
            StabilizationMode.OIS -> {
                if (spec.supportsOis) {
                    builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            }
            StabilizationMode.OIS_EIS -> {
                if (spec.supportsOis) {
                    builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }
                val eisMode = if (!previewStabFallback &&
                    spec.supportsPreviewStabilization &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ) {
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                } else {
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                }
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eisMode)
            }
        }

        // 6. Hardware-Accelerated Smooth Zoom (CONTROL_ZOOM_RATIO)
        val zoomRatio = state.zoomRatio
        val targetHardwareZoom = if (spec.isLogicalMultiCamera) {
            // Logical multi-camera directly handles the full range (e.g. 0.5x to 8.0x) natively
            zoomRatio.coerceIn(spec.zoomRatioRange.lower, spec.zoomRatioRange.upper)
        } else if (spec.isUltraWide) {
            // Physical Ultrawide sensor (displays 0.5x to 0.99x)
            (zoomRatio / 0.5f).coerceIn(spec.zoomRatioRange.lower, spec.zoomRatioRange.upper)
        } else {
            // Physical Main wide sensor (displays 1.0x to 8.0x)
            zoomRatio.coerceIn(spec.zoomRatioRange.lower, spec.zoomRatioRange.upper)
        }

        try {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, targetHardwareZoom)
        } catch (e: Exception) {
            // Fallback for devices without CONTROL_ZOOM_RATIO support
            val activeArray = spec.activeArraySize
            val cropW = (activeArray.width() / targetHardwareZoom).toInt()
            val cropH = (activeArray.height() / targetHardwareZoom).toInt()
            val cropL = (activeArray.width() - cropW) / 2
            val cropT = (activeArray.height() - cropH) / 2
            cachedCropRect.set(cropL, cropT, cropL + cropW, cropT + cropH)
            builder.set(CaptureRequest.SCALER_CROP_REGION, cachedCropRect)
        }

        // 7. Tone Curves: 32-point Hardware Log TonemapCurve for CINEMA / PIXEL-LOG wide DR, else FAST
        if (useFlatHardwareTonemap) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            builder.set(CaptureRequest.TONEMAP_CURVE, getOrCreateFlatLogTonemapCurve(spec.maxTonemapCurvePoints))
        } else {
            val fallbackTonemap = if (spec.supportedTonemapModes.contains(CaptureRequest.TONEMAP_MODE_FAST)) {
                CaptureRequest.TONEMAP_MODE_FAST
            } else {
                CaptureRequest.TONEMAP_MODE_HIGH_QUALITY
            }
            builder.set(CaptureRequest.TONEMAP_MODE, fallbackTonemap)
        }

        // 8. Hybrid Cinema ISP (RAW optical luma sharpness + GPU YCbCr chroma denoise) vs Raw/Clean vs Stock
        when (state.ispMode) {
            IspMode.CINEMA -> {
                val edgeMode = when {
                    spec.supportedEdgeModes.contains(CaptureRequest.EDGE_MODE_OFF) -> CaptureRequest.EDGE_MODE_OFF
                    spec.supportedEdgeModes.contains(CaptureRequest.EDGE_MODE_FAST) -> CaptureRequest.EDGE_MODE_FAST
                    else -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
                }
                builder.set(CaptureRequest.EDGE_MODE, edgeMode)

                val nrMode = when {
                    spec.supportedNoiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) ->
                        CaptureRequest.NOISE_REDUCTION_MODE_OFF
                    spec.supportedNoiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) ->
                        CaptureRequest.NOISE_REDUCTION_MODE_FAST
                    else -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                }
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, nrMode)

                try {
                    builder.set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                    builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                    builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                    builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
                } catch (e: Exception) {
                    Log.w(TAG, "Optional ISP quality modes not supported on this sensor", e)
                }
            }
            IspMode.CLEAN -> {
                val edgeMode = when {
                    spec.supportedEdgeModes.contains(CaptureRequest.EDGE_MODE_OFF) -> CaptureRequest.EDGE_MODE_OFF
                    spec.supportedEdgeModes.contains(CaptureRequest.EDGE_MODE_FAST) -> CaptureRequest.EDGE_MODE_FAST
                    else -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
                }
                builder.set(CaptureRequest.EDGE_MODE, edgeMode)

                val nrMode = when {
                    spec.supportedNoiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
                    spec.supportedNoiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
                    else -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                }
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, nrMode)

                try {
                    builder.set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                    builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                    builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                    builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
                } catch (e: Exception) {
                    Log.w(TAG, "Optional ISP quality modes not supported on this sensor", e)
                }
            }
            IspMode.STOCK -> {
                val edgeMode = if (spec.supportedEdgeModes.contains(CaptureRequest.EDGE_MODE_FAST)) {
                    CaptureRequest.EDGE_MODE_FAST
                } else {
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY
                }
                builder.set(CaptureRequest.EDGE_MODE, edgeMode)

                val nrMode = if (spec.supportedNoiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST
                } else {
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                }
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, nrMode)
            }
        }
    }

    /**
     * Real-time metadata capture callback for live metrics and viewfinder updates.
     */
    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            lastCaptureResult = result
            lastExposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            lastIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            lastColorGains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)

            if (logNextCaptureStab) {
                logNextCaptureStab = false
                val oisActual = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
                val eisActual = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
                val afActual = result.get(CaptureResult.CONTROL_AF_MODE)
                val tmActual = result.get(CaptureResult.TONEMAP_MODE)
                Log.i(TAG, "Hardware CaptureResult: OIS=$oisActual, EIS=$eisActual (mode=${_state.value.stabilizationMode}, fps=${_state.value.targetFps}), AF=$afActual, TM=$tmActual")
            }

            // Track AF lock convergence for tap-to-focus anti-breathing lock feedback
            val afState = result.get(CaptureResult.CONTROL_AF_STATE)
            if (afState != null && (_state.value.focusMode == FocusMode.LOCKED || _state.value.isAeAfLocked)) {
                val converged = afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                if (converged != _state.value.isAfConverged) {
                    _state.update { it.copy(isAfConverged = converged) }
                }
            }

            val frameTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP)
            val curExpNs = lastExposureNs
            val curIso = lastIso
            if (curIso != null) {
                hlgGlRenderer?.currentSensorIso = curIso
                if (frameTimestampNs != null) {
                    hlgGlRenderer?.timestampIsoMap?.put(frameTimestampNs, curIso)
                }
            }

            // Optical AE transition damper (~0.45s exponential low-pass on > 4% hardware AE steps)
            val aeStateSnap = _state.value
            val isHardwareAeActive = (!aeStateSnap.isManualExposure || aeStateSnap.isAutoIso) && !aeStateSnap.isTransitioningLens
            var smoothGain = 1.0f
            if (isHardwareAeActive && curExpNs != null && curExpNs > 0L && curIso != null && curIso > 0) {
                val targetExp = curIso.toDouble() * curExpNs.toDouble()
                val nowDamperNs = frameTimestampNs ?: System.nanoTime()
                val prevRaw = aePrevRawExposureProduct
                if (prevRaw <= 0.0 || aeSmoothedExposureProduct <= 0.0) {
                    aeSmoothedExposureProduct = targetExp
                    aePrevRawExposureProduct = targetExp
                    aeLastDamperTimestampNs = nowDamperNs
                    aeDamperActive = false
                } else {
                    val frameJumpFrac = Math.abs(targetExp - prevRaw) / prevRaw
                    if (frameJumpFrac > 0.04) {
                        aeDamperActive = true
                    }
                    aePrevRawExposureProduct = targetExp
                    if (aeDamperActive) {
                        val dtSec = ((nowDamperNs - aeLastDamperTimestampNs).coerceIn(1_000_000L, 100_000_000L)) / 1_000_000_000.0
                        val alpha = 1.0 - Math.exp(-dtSec / 0.15)
                        aeSmoothedExposureProduct += alpha * (targetExp - aeSmoothedExposureProduct)
                        val ratio = aeSmoothedExposureProduct / targetExp
                        if (Math.abs(ratio - 1.0) < 0.005 && frameJumpFrac <= 0.04) {
                            aeSmoothedExposureProduct = targetExp
                            aeDamperActive = false
                            smoothGain = 1.0f
                        } else {
                            smoothGain = ratio.toFloat().coerceIn(0.65f, 1.55f)
                        }
                    } else {
                        aeSmoothedExposureProduct = targetExp
                        smoothGain = 1.0f
                    }
                    aeLastDamperTimestampNs = nowDamperNs
                }
            } else {
                aeSmoothedExposureProduct = 0.0
                aePrevRawExposureProduct = 0.0
                aeLastDamperTimestampNs = 0L
                aeDamperActive = false
            }
            hlgGlRenderer?.let { renderer ->
                renderer.currentExposureSmoothGain = smoothGain
                if (frameTimestampNs != null) {
                    renderer.timestampExposureGainMap.put(frameTimestampNs, smoothGain)
                }
            }
            val activePhysId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            } else null
            var activePhysMaxIso: Int? = null
            if (activePhysId != null) {
                for (i in _probedSensors.indices) {
                    val probed = _probedSensors[i]
                    if (probed.cameraId == activePhysId) {
                        activePhysMaxIso = if (probed.maxAnalogSensitivity > 0) probed.maxAnalogSensitivity else probed.isoRange.upper
                        break
                    }
                }
            }
            hlgGlRenderer?.setSensorMaxIso(activePhysMaxIso ?: getActiveSensorMaxAnalogIso())

            // If transitioning between physical lenses, first captured frame marks completion
            if (_state.value.isTransitioningLens) {
                _state.update {
                    it.copy(
                        isTransitioningLens = false,
                        transitionScale = 1.0f,
                        transitionBitmap = null
                    )
                }
            }

            // Measure actual FPS without forcing UI recomposition every second
            frameCount++
            val now = System.nanoTime()
            val elapsed = now - lastFpsTimestamp
            if (elapsed >= 1_000_000_000L) {
                currentMeasuredFps = (frameCount * 1_000_000_000.0 / elapsed).toFloat()
                frameCount = 0
                lastFpsTimestamp = now
            }

            // Tensor G4 Hardware AE readout sync (throttled & only emits when displayed values actually change)
            val nowMs = SystemClock.uptimeMillis()
            val curState = _state.value
            val isUsingHardwareAe = !curState.isManualExposure || curState.isAutoIso
            val readoutIntervalMs = if (curState.isRecording) 500L else 200L
            if (isUsingHardwareAe && (nowMs - lastAutoExposureReadoutTime >= readoutIntervalMs)) {
                val actualExposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                if (actualIso != null) {
                    val isoChanged = if (curState.isRecording) {
                        Math.abs(actualIso - curState.iso) >= 2
                    } else {
                        actualIso != curState.iso
                    }
                    val shutterDisplayedChanged = !curState.isManualExposure &&
                            curState.shutterUnit == ShutterUnit.SPEED &&
                            actualExposure != null &&
                            ColorMath.formatShutterSpeed(actualExposure) != ColorMath.formatShutterSpeed(curState.shutterSpeedNs)
                    if (isoChanged || shutterDisplayedChanged) {
                        lastAutoExposureReadoutTime = nowMs
                        _state.update {
                            it.copy(
                                iso = if (isoChanged) actualIso else it.iso,
                                shutterSpeedNs = if (shutterDisplayedChanged && actualExposure != null) actualExposure else it.shutterSpeedNs
                            )
                        }
                    }
                }
            } else if (!curState.isAutoIso) {
                autoIsoSustainedFrames = 0
                framesSinceLastHardwareIsoUpdate = 0
            }

            // Sync actual focus distance if in auto focus (skip state emission while recording to avoid HUD churn)
            if (!curState.isRecording && curState.focusMode != FocusMode.MANUAL && (nowMs - lastAutoFocusReadoutTime >= 200L)) {
                val actualFocusDist = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                if (actualFocusDist != null && Math.abs(actualFocusDist - curState.focusDistance) > 0.05f) {
                    lastAutoFocusReadoutTime = nowMs
                    _state.update { it.copy(focusDistance = actualFocusDist) }
                }
            }

            // Multi-Frame Hardware Parameter Ramping: ONLY call when manual parameter has actually changed!
            // Stops immediately when target reached - NEVER touches setRepeatingRequest while panning!
            val isManualIsoActive = _state.value.isManualExposure && !_state.value.isAutoIso
            val hasPendingRamp = (Math.abs(pendingZoomRatio.get() - lastAppliedZoomRatio) > 0.001f) ||
                    (isManualIsoActive && Math.abs(pendingEffectiveIso.get() - currentEffectiveIso) >= 0.5f) ||
                    (_state.value.isManualExposure && (Math.abs(pendingExposureNs.get() - lastAppliedExposureNs) > 50_000L)) ||
                    (_state.value.focusMode == FocusMode.MANUAL && (Math.abs(pendingFocusDistance.get() - lastAppliedFocusDistance) > 0.002f)) ||
                    (_state.value.isManualWb && (pendingWbKelvin.get() != lastAppliedWbKelvin || pendingWbTint.get() != lastAppliedWbTint))

            if (hasPendingRamp) {
                applyHardwareParametersRamping(force = false)
            }
        }
    }

    /**
     * User Action: Switch Lens (0.5x Ultrawide, 1x Main Wide, 2x Lossless Center Crop)
     */
    fun selectLens(lens: LensSelection) {
        hardwareHlgFallback = false
        val currentSpec = _state.value.currentSensorSpec

        // If current camera is a logical multi-camera covering 0.5x..8.0x, keep same camera device!
        if (currentSpec != null && currentSpec.isLogicalMultiCamera && lens != LensSelection.FRONT) {
            val targetZoom = when (lens) {
                LensSelection.ULTRAWIDE -> 0.5f
                LensSelection.WIDE_1X -> 1.0f
                LensSelection.CROP_2X -> 2.0f
                LensSelection.FRONT -> 1.0f
            }
            _state.update {
                it.copy(
                    selectedLens = lens,
                    zoomRatio = targetZoom
                )
            }
            pendingZoomRatio.set(targetZoom)
            val isoRange = getActiveSensorIsoRange()
            hlgGlRenderer?.setSensorMaxIso(getActiveSensorMaxAnalogIso())
            hlgGlRenderer?.resetTemporalHistory()
            if (_state.value.iso !in isoRange.lower..isoRange.upper) {
                val clamped = _state.value.iso.coerceIn(isoRange.lower, isoRange.upper)
                _state.update { it.copy(iso = clamped) }
                pendingEffectiveIso.set(clamped.toFloat())
                currentEffectiveIso = clamped.toFloat()
            }
            persistState()
            cameraHandler?.post { applyHardwareParametersRamping(force = true) }
            return
        }

        val targetSpec = when (lens) {
            LensSelection.ULTRAWIDE -> _probedSensors.find { it.isUltraWide } ?: _probedSensors.firstOrNull()
            LensSelection.WIDE_1X, LensSelection.CROP_2X -> _probedSensors.find { it.isMainWide } ?: _probedSensors.firstOrNull()
            LensSelection.FRONT -> frontCameraSpec ?: _probedSensors.find { it.isFrontCamera } ?: _probedSensors.firstOrNull()
        }

        val probedResolutions = mutableListOf<CustomResolution>()
        if (targetSpec != null) {
            val allVideoSizes: List<Size> = (targetSpec.videoSizes + targetSpec.previewSizes)
                .filter { it.width >= 640 && it.height >= 480 }
                .distinctBy { "${it.width}x${it.height}" }
                .sortedWith(compareByDescending<Size> { it.width * it.height }.thenByDescending { it.width })
            for (size in allVideoSizes) {
                probedResolutions.add(CustomResolution.fromSize(size.width, size.height))
            }
        }

        val targetZoom = when (lens) {
            LensSelection.ULTRAWIDE -> 0.5f
            LensSelection.WIDE_1X -> 1.0f
            LensSelection.CROP_2X -> 2.0f
            LensSelection.FRONT -> 1.0f
        }

        val isSwitchingDevice = targetSpec != null && targetSpec.cameraId != cameraDevice?.id
        val (minZ, maxZ) = if (targetSpec != null) zoomBoundsForSpec(targetSpec) else (_state.value.minZoomRatio to _state.value.maxZoomRatio)
        val clampedZoom = targetZoom.coerceIn(minZ, maxZ)

        _state.update {
            it.copy(
                selectedLens = lens,
                zoomRatio = clampedZoom,
                minZoomRatio = minZ,
                maxZoomRatio = maxZ,
                currentSensorSpec = targetSpec ?: it.currentSensorSpec,
                supportedResolutions = if (probedResolutions.isNotEmpty()) probedResolutions else it.supportedResolutions,
                isTransitioningLens = isSwitchingDevice,
                transitionScale = if (lens == LensSelection.ULTRAWIDE) 0.95f else 1.05f
            )
        }
        pendingZoomRatio.set(clampedZoom)

        val isoRange = getActiveSensorIsoRange()
        hlgGlRenderer?.setSensorMaxIso(getActiveSensorMaxAnalogIso())
        hlgGlRenderer?.resetTemporalHistory()
        if (_state.value.iso !in isoRange.lower..isoRange.upper) {
            val clamped = _state.value.iso.coerceIn(isoRange.lower, isoRange.upper)
            _state.update { it.copy(iso = clamped) }
            pendingEffectiveIso.set(clamped.toFloat())
            currentEffectiveIso = clamped.toFloat()
        }
        persistState()

        if (isSwitchingDevice && targetSpec != null) {
            val surface = previewSurface
            if (surface != null && surface.isValid) {
                try {
                    val pSize = optimalPreviewSize
                    if (pSize.width > 0 && pSize.height > 0) {
                        val bitmap = Bitmap.createBitmap(pSize.width, pSize.height, Bitmap.Config.ARGB_8888)
                        PixelCopy.request(surface, bitmap, { copyResult ->
                            if (copyResult == PixelCopy.SUCCESS) {
                                _state.update { it.copy(transitionBitmap = bitmap) }
                            }
                        }, cameraHandler ?: Handler(Looper.getMainLooper()))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to capture transition frame", e)
                }
            }
            openCamera(targetSpec.cameraId)
        } else {
            createAndSetRepeatingRequest()
        }
    }

    /**
     * User Action: Smooth Zoom Ratio update.
     * Updates UI state instantly at 120Hz, queues zoom into lock-free AtomicReference,
     * and throttles Camera2 setRepeatingRequest cleanly to actual frame completion (VSYNC).
     */
    fun setZoomRatio(ratio: Float, forceUpdate: Boolean = false) {
        val clampedZoom = ratio.coerceIn(_state.value.minZoomRatio, _state.value.maxZoomRatio)
        val currentSpec = _state.value.currentSensorSpec

        val newLensSelection = when {
            clampedZoom < 1.0f -> LensSelection.ULTRAWIDE
            clampedZoom >= 2.0f -> LensSelection.CROP_2X
            else -> LensSelection.WIDE_1X
        }

        _state.update {
            it.copy(
                zoomRatio = clampedZoom,
                selectedLens = newLensSelection
            )
        }

        pendingZoomRatio.set(clampedZoom)

        val isoRange = getActiveSensorIsoRange()
        hlgGlRenderer?.setSensorMaxIso(getActiveSensorMaxAnalogIso())
        if (_state.value.iso !in isoRange.lower..isoRange.upper) {
            val clamped = _state.value.iso.coerceIn(isoRange.lower, isoRange.upper)
            _state.update { it.copy(iso = clamped) }
            pendingEffectiveIso.set(clamped.toFloat())
            currentEffectiveIso = clamped.toFloat()
        }
        persistState()

        if (currentSpec != null && currentSpec.isLogicalMultiCamera) {
            if (forceUpdate) {
                cameraHandler?.post { applyHardwareParametersRamping(force = true) }
            } else if (!isZoomCheckScheduled) {
                isZoomCheckScheduled = true
                cameraHandler?.post {
                    isZoomCheckScheduled = false
                    applyHardwareParametersRamping(force = false)
                }
            }
            return
        }

        // Fallback for separate physical camera devices
        val currentLens = _state.value.selectedLens
        val needsUltrawide = clampedZoom < 1.0f
        val isCurrentlyUltrawide = currentLens == LensSelection.ULTRAWIDE

        if (needsUltrawide && !isCurrentlyUltrawide) {
            selectLens(LensSelection.ULTRAWIDE)
        } else if (!needsUltrawide && isCurrentlyUltrawide) {
            selectLens(LensSelection.WIDE_1X)
        }

        if (forceUpdate) {
            cameraHandler?.post { applyHardwareParametersRamping(force = true) }
        } else if (!isZoomCheckScheduled) {
            isZoomCheckScheduled = true
            cameraHandler?.post {
                isZoomCheckScheduled = false
                applyHardwareParametersRamping(force = false)
            }
        }
    }

    /**
     * Multi-frame hardware parameter ramping synced 1:1 to camera frame VSYNC.
     * Damps ISO, Focus, Shutter Exposure, White Balance gains, and Zoom with exponential
     * decay (current += (target - current) * 0.22f) and batches all changed hardware keys
     * into at most ONE setRepeatingRequest per camera frame to eliminate HAL queue flooding.
     */
    private fun applyHardwareParametersRamping(force: Boolean = false) {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val handler = cameraHandler ?: return
        val spec = _state.value.currentSensorSpec ?: return
        val stateVal = _state.value

        var needsRepeatingRequest = force

        // 1. Hardware Zoom Ratio Ramping
        val targetZoom = pendingZoomRatio.get()
        if (force || Math.abs(targetZoom - smoothedZoomRatio) < 0.005f) {
            smoothedZoomRatio = targetZoom
        } else {
            val deltaZoom = targetZoom - smoothedZoomRatio
            smoothedZoomRatio += deltaZoom * 0.22f
        }
        val applyZoom = smoothedZoomRatio
        if (force || Math.abs(applyZoom - lastAppliedZoomRatio) > 0.001f) {
            val targetHardwareZoom = if (spec.isLogicalMultiCamera) {
                applyZoom.coerceIn(spec.zoomRatioRange.lower, spec.zoomRatioRange.upper)
            } else if (spec.isUltraWide) {
                (applyZoom / 0.5f).coerceIn(spec.zoomRatioRange.lower, spec.zoomRatioRange.upper)
            } else {
                applyZoom.coerceIn(spec.zoomRatioRange.lower, spec.zoomRatioRange.upper)
            }

            try {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, targetHardwareZoom)
            } catch (_: Exception) {
                val activeArray = spec.activeArraySize
                val cropW = (activeArray.width() / targetHardwareZoom).toInt()
                val cropH = (activeArray.height() / targetHardwareZoom).toInt()
                val cropL = (activeArray.width() - cropW) / 2
                val cropT = (activeArray.height() - cropH) / 2
                cachedCropRect.set(cropL, cropT, cropL + cropW, cropT + cropH)
                builder.set(CaptureRequest.SCALER_CROP_REGION, cachedCropRect)
            }
            lastAppliedZoomRatio = applyZoom
            needsRepeatingRequest = true
        }

        // 2. ISO Sensitivity Ramping (Active only for manual ISO)
        if (stateVal.isManualExposure && !stateVal.isAutoIso) {
            val activeRange = getActiveSensorIsoRange()
            val targetIso = pendingEffectiveIso.get()
            val clampedTargetIso = targetIso.coerceIn(activeRange.lower.toFloat(), activeRange.upper.toFloat())
            if (force) {
                currentEffectiveIso = clampedTargetIso
            } else if (clampedTargetIso > currentEffectiveIso) {
                currentEffectiveIso = minOf(clampedTargetIso, currentEffectiveIso * 1.04f)
            } else if (clampedTargetIso < currentEffectiveIso) {
                currentEffectiveIso = maxOf(clampedTargetIso, currentEffectiveIso * 0.96f)
            }
            val applyBase = currentEffectiveIso.roundToInt().coerceIn(activeRange.lower, activeRange.upper)

            val chars = getCameraCharacteristics(spec.cameraId)
            val boostRange = chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)
            val supportsBoost = boostRange != null

            if (force || applyBase != lastAppliedIso) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, applyBase)
                if (supportsBoost) {
                    builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100)
                }
                lastAppliedIso = applyBase
                lastAppliedBoost = 100
                needsRepeatingRequest = true
            }
        }

        // 3. Shutter Exposure Time Ramping
        if (stateVal.isManualExposure) {
            val targetExp = pendingExposureNs.get().coerceIn(spec.exposureTimeRange.lower, spec.exposureTimeRange.upper)
            val evMultiplier = if (stateVal.isAutoIso) 1.0 else Math.pow(2.0, stateVal.evCompensation.toDouble())
            val biasedTargetExp = (targetExp * evMultiplier).toLong()
                .coerceIn(spec.exposureTimeRange.lower, spec.exposureTimeRange.upper)

            if (force || Math.abs(biasedTargetExp - smoothedExposureNs) < 100_000.0) {
                smoothedExposureNs = biasedTargetExp.toDouble()
            } else {
                val deltaExp = biasedTargetExp - smoothedExposureNs
                smoothedExposureNs += deltaExp * 0.22
            }
            val applyExp = smoothedExposureNs.toLong().coerceIn(spec.exposureTimeRange.lower, spec.exposureTimeRange.upper)
            if (force || Math.abs(applyExp - lastAppliedExposureNs) > 50_000L) {
                if (stateVal.isAutoIso) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                } else {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                }
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, applyExp)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / stateVal.targetFps)
                lastAppliedExposureNs = applyExp
                needsRepeatingRequest = true
            }
        }

        // 4. Focus Distance Ramping
        if (stateVal.focusMode == FocusMode.MANUAL) {
            val targetDist = pendingFocusDistance.get()
            val maxDiopters = max(0.1f, spec.minimumFocusDistance)
            val clampedTargetDist = targetDist.coerceIn(0.0f, maxDiopters)
            if (force || Math.abs(clampedTargetDist - smoothedFocusDistance) < 0.003f) {
                smoothedFocusDistance = clampedTargetDist
            } else {
                val deltaDist = clampedTargetDist - smoothedFocusDistance
                smoothedFocusDistance += deltaDist * 0.22f
            }
            val applyDist = smoothedFocusDistance
            if (force || Math.abs(applyDist - lastAppliedFocusDistance) > 0.002f) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, applyDist)
                lastAppliedFocusDistance = applyDist
                needsRepeatingRequest = true
            }
        }

        // 5. White Balance Ramping (Kelvin / RGGB Color Gains)
        if (stateVal.isManualWb) {
            val targetKelvin = pendingWbKelvin.get()
            val targetTint = pendingWbTint.get()
            if (force || Math.abs(targetKelvin - smoothedWbKelvin) < 4f) {
                smoothedWbKelvin = targetKelvin.toFloat()
            } else {
                val deltaK = targetKelvin - smoothedWbKelvin
                smoothedWbKelvin += deltaK * 0.22f
            }
            val applyKelvin = smoothedWbKelvin.roundToInt()
            if (force || applyKelvin != lastAppliedWbKelvin || targetTint != lastAppliedWbTint) {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                val rggb = ColorMath.kelvinToRggbChannelVector(applyKelvin, targetTint)
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, rggb)
                lastAppliedWbKelvin = applyKelvin
                lastAppliedWbTint = targetTint
                needsRepeatingRequest = true
            }
        }

        // Always ensure CONTROL_AE_TARGET_FPS_RANGE is strictly locked to [targetFps, targetFps]
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(stateVal.targetFps, stateVal.targetFps))

        // Submit batched request ONLY if a hardware key actually changed
        if (needsRepeatingRequest) {
            try {
                session.setRepeatingRequest(builder.build(), captureCallback, handler)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to submit smoothed repeating request", e)
            }
        }
    }

    fun setZoomSliderVisibility(visible: Boolean) {
        _state.update { it.copy(isZoomSliderVisible = visible) }
    }

    /**
     * Computes exposure time in nanoseconds, enforcing physical 180° cinema motion blur
     * with exact 50Hz / 60Hz indoor flicker-free multiples.
     */
    fun computeTargetShutterSpeedNs(
        shutterAngle: Float,
        targetFps: Int,
        antiBandingMode: AntiBandingMode,
        manualSpeedNs: Long = 20_000_000L,
        shutterUnit: ShutterUnit = ShutterUnit.ANGLE
    ): Long {
        if (shutterUnit == ShutterUnit.SPEED) {
            return manualSpeedNs
        }
        // Physical 180° Cinema Shutter with indoor flicker-free anti-banding alignment
        if (shutterAngle == 180f) {
            return when (antiBandingMode) {
                AntiBandingMode.HZ_50 -> {
                    // Exact 50Hz flicker-free multiples: 1/50s or 1/100s
                    if (targetFps <= 30) 20_000_000L // 1/50s
                    else 10_000_000L // 1/100s
                }
                AntiBandingMode.HZ_60 -> {
                    // Exact 60Hz flicker-free multiples: 1/60s or 1/120s
                    if (targetFps <= 30) 16_666_667L // 1/60s
                    else 8_333_333L // 1/120s
                }
                else -> {
                    ColorMath.shutterAngleToNanos(shutterAngle, targetFps)
                }
            }
        }
        return ColorMath.shutterAngleToNanos(shutterAngle, targetFps)
    }

    /**
     * User Action: Set Shutter (Speed in Nanos or Angle in Degrees)
     */
    fun setShutterSpeed(nanos: Long) {
        _state.update {
            it.copy(
                isManualExposure = true,
                shutterSpeedNs = nanos,
                shutterAngle = ColorMath.nanosToShutterAngle(nanos, it.targetFps)
            )
        }
        pendingExposureNs.set(nanos)
        persistState()

        if (!isExposureCheckScheduled) {
            isExposureCheckScheduled = true
            cameraHandler?.post {
                isExposureCheckScheduled = false
                applyHardwareParametersRamping(force = false)
            }
        }
    }

    fun setShutterAngle(degrees: Float) {
        val nanos = computeTargetShutterSpeedNs(degrees, _state.value.targetFps, _state.value.antiBandingMode)
        _state.update {
            it.copy(
                isManualExposure = true,
                shutterAngle = degrees,
                shutterSpeedNs = nanos
            )
        }
        pendingExposureNs.set(nanos)
        persistState()

        if (!isExposureCheckScheduled) {
            isExposureCheckScheduled = true
            cameraHandler?.post {
                isExposureCheckScheduled = false
                applyHardwareParametersRamping(force = false)
            }
        }
    }

    fun toggleShutterUnit() {
        _state.update {
            it.copy(
                shutterUnit = if (it.shutterUnit == ShutterUnit.ANGLE) ShutterUnit.SPEED else ShutterUnit.ANGLE
            )
        }
        persistState()
    }

    fun persistState() {
        settingsRepo.saveSettings(_state.value)
    }

    fun resetToDefaults() {
        val defaultState = settingsRepo.resetToDefaults()
        val spec = _state.value.currentSensorSpec
        _state.update {
            defaultState.copy(
                currentSensorSpec = spec,
                supportedResolutions = it.supportedResolutions
            )
        }
        pendingZoomRatio.set(defaultState.zoomRatio)
        lastAppliedZoomRatio = defaultState.zoomRatio
        smoothedZoomRatio = defaultState.zoomRatio

        pendingEffectiveIso.set(defaultState.iso.toFloat())
        currentEffectiveIso = defaultState.iso.toFloat()
        lastAppliedIso = defaultState.iso
        lastAppliedBoost = 100

        pendingFocusDistance.set(defaultState.focusDistance)
        lastAppliedFocusDistance = defaultState.focusDistance
        smoothedFocusDistance = defaultState.focusDistance

        pendingExposureNs.set(defaultState.shutterSpeedNs)
        lastAppliedExposureNs = defaultState.shutterSpeedNs
        smoothedExposureNs = defaultState.shutterSpeedNs.toDouble()

        pendingWbKelvin.set(defaultState.wbKelvin)
        pendingWbTint.set(defaultState.wbTint)
        lastAppliedWbKelvin = defaultState.wbKelvin
        smoothedWbKelvin = defaultState.wbKelvin.toFloat()

        cameraHandler?.removeCallbacks(autoResumeContinuousAfRunnable)
        isTapFocusSettling = false
        activeTapMeteringRect = null
        resetAeExposureDamper()
        hlgGlRenderer?.setCinemaIspEnabled(defaultState.ispMode == IspMode.CINEMA)
        hlgGlRenderer?.setCinemaLut(defaultState.lutPreset, defaultState.showLutPreview)
        hlgGlRenderer?.setLutIntensity(defaultState.lutIntensity)
        hlgGlRenderer?.setLutBakeEnabled(defaultState.isLutBakeEnabled)
        hlgGlRenderer?.setHardwareFlatTonemap(shouldUseHardwareFlatTonemap(spec, defaultState))
        selectLens(defaultState.selectedLens)
        createAndSetRepeatingRequest()
    }

    private fun resetAeExposureDamper() {
        aeSmoothedExposureProduct = 0.0
        aePrevRawExposureProduct = 0.0
        aeLastDamperTimestampNs = 0L
        aeDamperActive = false
        hlgGlRenderer?.setExposureSmoothGain(1.0f)
        hlgGlRenderer?.timestampExposureGainMap?.clear()
    }

    private fun shouldUseHardwareFlatTonemap(spec: CameraSensorSpec?, state: CinemaState): Boolean {
        return shouldUseHardwareFlatTonemapForProfile(spec, state, activeSessionDynamicRangeProfile)
    }

    private fun shouldUseHardwareFlatTonemapForProfile(
        spec: CameraSensorSpec?,
        state: CinemaState,
        drProfile: Long
    ): Boolean {
        if (spec == null) return false
        if (drProfile != DynamicRangeProfiles.STANDARD) return false
        val supportsContrastCurve = spec.supportedTonemapModes.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE) &&
            spec.maxTonemapCurvePoints >= 16
        if (!supportsContrastCurve) return false
        return state.ispMode == IspMode.CINEMA || state.colorProfile == ColorProfile.FLAT_LOG
    }

    private fun getOrCreateFlatLogTonemapCurve(maxPoints: Int): TonemapCurve {
        val pointCount = maxPoints.coerceIn(16, 32)
        val existing = cachedFlatTonemapCurve
        if (existing != null && cachedFlatTonemapPointCount == pointCount) {
            return existing
        }
        val curve = FloatArray(pointCount * 2)
        val normDenom = kotlin.math.ln(4.8)
        for (i in 0 until pointCount) {
            val t = i.toDouble() / (pointCount - 1).toDouble()
            val xIn = when (i) {
                0 -> 0.0f
                pointCount - 1 -> 1.0f
                else -> Math.pow(t, 2.2).toFloat()
            }
            val yOut = when (i) {
                0 -> 0.0f
                pointCount - 1 -> 1.0f
                else -> (kotlin.math.ln(1.0 + 3.8 * Math.pow(xIn.toDouble(), 0.68)) / normDenom)
                    .toFloat().coerceIn(0f, 1f)
            }
            curve[i * 2] = xIn
            curve[i * 2 + 1] = yOut
        }
        val tonemapCurve = TonemapCurve(curve, curve, curve)
        cachedFlatTonemapPointCount = pointCount
        cachedFlatTonemapCurve = tonemapCurve
        return tonemapCurve
    }

    /**
     * Queries the active physical sensor's exact sensitivity range.
     * When using a logical multi-camera with 0.5x ultrawide, retrieves the physical
     * ultrawide sensor's characteristics so ISO bounds are never clamped to the main sensor.
     */
    fun getActiveSensorIsoRange(): Range<Int> {
        val stateVal = _state.value
        val currentSpec = stateVal.currentSensorSpec ?: return Range(50, 6400)
        if (currentSpec.isLogicalMultiCamera) {
            val isUltrawide = stateVal.selectedLens == LensSelection.ULTRAWIDE || stateVal.zoomRatio < 1.0f
            val physSpec = if (isUltrawide) {
                _probedSensors.find { it.isUltraWide }
            } else {
                _probedSensors.find { it.isMainWide }
            }
            if (physSpec != null) {
                return physSpec.isoRange
            }
        }
        return currentSpec.isoRange
    }

    /**
     * Returns the active physical sensor's analog ISO ceiling (SENSOR_MAX_ANALOG_SENSITIVITY)
     * where hardware AE saturates in low light (e.g. 1865 on 1x main, 804 on 0.5x ultrawide).
     */
    fun getActiveSensorMaxAnalogIso(): Int {
        val stateVal = _state.value
        val currentSpec = stateVal.currentSensorSpec ?: return 1600
        if (currentSpec.isLogicalMultiCamera) {
            val isUltrawide = stateVal.selectedLens == LensSelection.ULTRAWIDE || stateVal.zoomRatio < 1.0f
            val physSpec = if (isUltrawide) {
                _probedSensors.find { it.isUltraWide }
            } else {
                _probedSensors.find { it.isMainWide }
            }
            if (physSpec != null && physSpec.maxAnalogSensitivity > 0) {
                return physSpec.maxAnalogSensitivity
            }
        }
        return if (currentSpec.maxAnalogSensitivity > 0) currentSpec.maxAnalogSensitivity else currentSpec.isoRange.upper
    }

    /**
     * User Action: Set ISO (Sub-Stop Analog Base + Post-RAW Gain Boost)
     */
    fun setIso(iso: Int) {
        setEffectiveIso(iso.toFloat())
    }

    fun setEffectiveIso(iso: Float) {
        val activeRange = getActiveSensorIsoRange()
        val clampedIso = iso.coerceIn(activeRange.lower.toFloat(), activeRange.upper.toFloat())
        currentContinuousIso = clampedIso
        autoIsoSustainedFrames = 0
        hlgGlRenderer?.isAutoIsoEnabled = false
        hlgGlRenderer?.setManualIso(clampedIso)
        hlgGlRenderer?.setExposureTrim(1.0f)
        val lockedExposureNs = lastExposureNs ?: _state.value.shutterSpeedNs
        val wasAuto = _state.value.isAutoIso || !_state.value.isManualExposure
        _state.update {
            it.copy(
                isManualExposure = true,
                isAutoIso = false,
                iso = clampedIso.roundToInt(),
                shutterSpeedNs = lockedExposureNs
            )
        }
        pendingExposureNs.set(lockedExposureNs)
        pendingEffectiveIso.set(clampedIso)
        currentEffectiveIso = clampedIso
        persistState()

        if (wasAuto) {
            createAndSetRepeatingRequest()
        } else if (!isIsoCheckScheduled) {
            isIsoCheckScheduled = true
            cameraHandler?.post {
                isIsoCheckScheduled = false
                applyHardwareParametersRamping(force = false)
            }
        }
    }

    fun toggleExposureMode() {
        val willBeManual = !_state.value.isManualExposure
        if (willBeManual) {
            // Zero-flash auto-to-manual handoff: lock current auto exposure parameters
            val exp = lastExposureNs ?: _state.value.shutterSpeedNs
            val iso = lastIso ?: _state.value.iso
            currentContinuousIso = iso.toFloat()
            autoIsoSustainedFrames = 0
            hlgGlRenderer?.isAutoIsoEnabled = false
            hlgGlRenderer?.setManualIso(iso.toFloat())
            hlgGlRenderer?.setExposureTrim(1.0f)
            _state.update {
                it.copy(
                    isManualExposure = true,
                    isAutoIso = false,
                    isNdNeeded = false,
                    shutterSpeedNs = exp,
                    iso = iso
                )
            }
            pendingExposureNs.set(exp)
            pendingEffectiveIso.set(iso.toFloat())
            currentEffectiveIso = iso.toFloat()
            lastAppliedIso = iso
            lastAppliedExposureNs = exp
        } else {
            autoIsoSustainedFrames = 0
            hlgGlRenderer?.isAutoIsoEnabled = false
            hlgGlRenderer?.setExposureTrim(1.0f)
            _state.update {
                it.copy(
                    isManualExposure = false,
                    isAutoIso = false,
                    isNdNeeded = false
                )
            }
        }
        persistState()
        createAndSetRepeatingRequest()
    }

    fun toggleAutoIso() {
        val willBeAuto = !_state.value.isAutoIso
        autoIsoSustainedFrames = 0
        hlgGlRenderer?.isAutoIsoEnabled = false
        hlgGlRenderer?.setExposureTrim(1.0f)
        _state.update { it.copy(isAutoIso = willBeAuto) }
        persistState()
        createAndSetRepeatingRequest()
    }

    fun setAutoShutter() {
        autoIsoSustainedFrames = 0
        hlgGlRenderer?.isAutoIsoEnabled = false
        hlgGlRenderer?.setExposureTrim(1.0f)
        _state.update {
            it.copy(
                isManualExposure = false,
                isAutoIso = false,
                isNdNeeded = false
            )
        }
        persistState()
        cameraHandler?.post { applyHardwareParametersRamping(force = true) }
    }

    fun cycleAntiBandingMode() {
        val next = when (_state.value.antiBandingMode) {
            AntiBandingMode.HZ_50 -> AntiBandingMode.HZ_60
            AntiBandingMode.HZ_60 -> AntiBandingMode.AUTO
            AntiBandingMode.AUTO -> AntiBandingMode.OFF
            AntiBandingMode.OFF -> AntiBandingMode.HZ_50
        }
        setAntiBandingMode(next)
    }

    fun setAntiBandingMode(mode: AntiBandingMode) {
        _state.update { it.copy(antiBandingMode = mode) }
        if (_state.value.shutterUnit == ShutterUnit.ANGLE) {
            val nanos = computeTargetShutterSpeedNs(_state.value.shutterAngle, _state.value.targetFps, mode)
            _state.update { it.copy(shutterSpeedNs = nanos) }
            pendingExposureNs.set(nanos)
        }
        persistState()
        cameraHandler?.post { applyHardwareParametersRamping(force = true) }
    }

    /**
     * User Action: AE Metering Mode (Center-Weighted Subject vs Full-Frame Matrix)
     * Prevents ceiling tube lights, lamps, and windows at frame edges from causing exposure plunges when panning.
     */
    fun cycleAeMeteringMode() {
        val next = when (_state.value.aeMeteringMode) {
            AeMeteringMode.CENTER -> AeMeteringMode.MATRIX
            AeMeteringMode.MATRIX -> AeMeteringMode.CENTER
        }
        setAeMeteringMode(next)
    }

    fun setAeMeteringMode(mode: AeMeteringMode) {
        activeTapMeteringRect = null
        _state.update { it.copy(aeMeteringMode = mode) }
        persistState()
        cameraHandler?.post { applyHardwareParametersRamping(force = true) }
    }

    /**
     * Unlocks anti-breathing tap-to-focus (and AE/AF lock if engaged) smoothly back to
     * CONTROL_AF_MODE_CONTINUOUS_VIDEO.
     */
    fun unlockFocusToContinuous() {
        cameraHandler?.removeCallbacks(autoResumeContinuousAfRunnable)
        isTapFocusSettling = false
        activeTapMeteringRect = null
        _state.update {
            it.copy(
                tapToFocusPoint = null,
                focusMode = FocusMode.AUTO_CONTINUOUS,
                isAfConverged = false,
                isAeAfLocked = false
            )
        }
        persistState()
        val session = captureSession
        val builder = previewRequestBuilder
        val handler = cameraHandler
        if (session != null && builder != null && handler != null) {
            handler.post {
                try {
                    val spec = _state.value.currentSensorSpec
                    if (spec != null) {
                        val fullRect = MeteringRectangle(spec.activeArraySize, MeteringRectangle.METERING_WEIGHT_DONT_CARE)
                        builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(fullRect))
                    }
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                    session.capture(builder.build(), null, handler)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    createAndSetRepeatingRequest()
                    Log.i(TAG, "Returned AF smoothly to CONTROL_AF_MODE_CONTINUOUS_VIDEO")
                } catch (e: Exception) {
                    Log.w(TAG, "Error unlocking focus to CONTINUOUS_VIDEO, recreating repeating request", e)
                    createAndSetRepeatingRequest()
                }
            }
        }
    }

    /**
     * Resets any active tap-to-meter / tap-to-focus lock back to continuous AF & active AE metering.
     */
    fun resetTapToFocus() {
        unlockFocusToContinuous()
    }

    /**
     * User Action: Set Manual Focus Distance (0.0 = Infinity, max = macro) (Synchronized to VSYNC)
     */
    fun setFocusDistance(distance: Float) {
        val spec = _state.value.currentSensorSpec
        val maxDiopters = max(0.1f, spec?.minimumFocusDistance ?: 10.0f)
        val clampedDist = distance.coerceIn(0.0f, maxDiopters)

        cameraHandler?.removeCallbacks(autoResumeContinuousAfRunnable)
        isTapFocusSettling = false
        activeTapMeteringRect = null
        _state.update {
            it.copy(
                focusMode = FocusMode.MANUAL,
                focusDistance = clampedDist,
                tapToFocusPoint = null,
                isAfConverged = false,
                isAeAfLocked = false
            )
        }
        pendingFocusDistance.set(clampedDist)
        persistState()

        if (!isFocusCheckScheduled) {
            isFocusCheckScheduled = true
            cameraHandler?.post {
                isFocusCheckScheduled = false
                applyHardwareParametersRamping(force = false)
            }
        }
    }

    fun setFocusMode(mode: FocusMode) {
        if (mode == FocusMode.AUTO_CONTINUOUS) {
            unlockFocusToContinuous()
            return
        }
        cameraHandler?.removeCallbacks(autoResumeContinuousAfRunnable)
        isTapFocusSettling = false
        _state.update { it.copy(focusMode = mode) }
        persistState()
        createAndSetRepeatingRequest()
    }

    private fun computeTapMeteringRectangle(spec: CameraSensorSpec, clampedNormX: Float, clampedNormY: Float): MeteringRectangle {
        val activeArray = spec.activeArraySize
        val displayRot = getDisplayRotation()
        val (u, v) = if (spec.isFrontCamera) {
            when (displayRot) {
                Surface.ROTATION_0 -> Pair(1.0f - clampedNormY, 1.0f - clampedNormX)
                Surface.ROTATION_180 -> Pair(clampedNormY, clampedNormX)
                Surface.ROTATION_270 -> Pair(clampedNormX, 1.0f - clampedNormY)
                else -> Pair(1.0f - clampedNormX, clampedNormY)
            }
        } else {
            when (displayRot) {
                Surface.ROTATION_0 -> Pair(clampedNormY, 1.0f - clampedNormX)
                Surface.ROTATION_180 -> Pair(1.0f - clampedNormY, clampedNormX)
                Surface.ROTATION_270 -> Pair(1.0f - clampedNormX, 1.0f - clampedNormY)
                else -> Pair(clampedNormX, clampedNormY)
            }
        }

        val wa = activeArray.width().toFloat()
        val ha = activeArray.height().toFloat()
        val sensorAspect = wa / ha

        val vRes = _state.value.videoResolution
        val resW = maxOf(vRes.width, vRes.height).toFloat()
        val resH = minOf(vRes.width, vRes.height).toFloat()
        val videoAspect = resW / resH

        val (xBase, yBase) = when {
            videoAspect > sensorAspect -> {
                val hVisible = wa / videoAspect
                val yOffset = (ha - hVisible) / 2.0f
                Pair(u * wa, yOffset + v * hVisible)
            }
            videoAspect < sensorAspect -> {
                val wVisible = ha * videoAspect
                val xOffset = (wa - wVisible) / 2.0f
                Pair(xOffset + u * wVisible, v * ha)
            }
            else -> Pair(u * wa, v * ha)
        }

        val zoomRatio = _state.value.zoomRatio
        val targetHardwareZoom = if (spec.isLogicalMultiCamera) {
            zoomRatio.coerceIn(spec.zoomRatioRange.lower, spec.zoomRatioRange.upper)
        } else if (spec.isUltraWide) {
            (zoomRatio / 0.5f).coerceIn(spec.zoomRatioRange.lower, spec.zoomRatioRange.upper)
        } else {
            zoomRatio.coerceIn(spec.zoomRatioRange.lower, spec.zoomRatioRange.upper)
        }.coerceAtLeast(1.0f)

        val cx = wa / 2.0f
        val cy = ha / 2.0f
        val sensorX = cx + (xBase - cx) / targetHardwareZoom
        val sensorY = cy + (yBase - cy) / targetHardwareZoom

        val sensorXInt = sensorX.roundToInt().coerceIn(0, activeArray.width())
        val sensorYInt = sensorY.roundToInt().coerceIn(0, activeArray.height())

        val halfArea = (FOCUS_AREA_SIZE / (2 * targetHardwareZoom)).roundToInt().coerceAtLeast(40)
        val left = max(0, sensorXInt - halfArea)
        val top = max(0, sensorYInt - halfArea)
        val right = min(activeArray.width(), sensorXInt + halfArea)
        val bottom = min(activeArray.height(), sensorYInt + halfArea)

        return MeteringRectangle(Rect(left, top, right, bottom), MeteringRectangle.METERING_WEIGHT_MAX)
    }

    /**
     * iPhone-style Single Tap-to-Focus:
     * Sets CONTROL_AF_REGIONS + CONTROL_AE_REGIONS, runs a fast CONTROL_AF_TRIGGER_START focus pull,
     * and after 2.5 seconds automatically returns to CONTROL_AF_MODE_CONTINUOUS_VIDEO while keeping
     * the tapped metering region active.
     */
    fun tapToFocus(normX: Float, normY: Float) {
        val spec = _state.value.currentSensorSpec ?: return
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val handler = cameraHandler ?: return

        val clampedNormX = normX.coerceIn(0f, 1f)
        val clampedNormY = normY.coerceIn(0f, 1f)
        val meteringRect = computeTapMeteringRectangle(spec, clampedNormX, clampedNormY)
        activeTapMeteringRect = meteringRect

        handler.removeCallbacks(autoResumeContinuousAfRunnable)
        isTapFocusSettling = true

        _state.update {
            it.copy(
                tapToFocusPoint = Pair(clampedNormX, clampedNormY),
                focusMode = FocusMode.AUTO_CONTINUOUS,
                isAfConverged = false,
                isAeAfLocked = false
            )
        }

        val stateSnapshot = _state.value
        val useHardwareAe = !stateSnapshot.isManualExposure || stateSnapshot.isAutoIso
        val chars = getCameraCharacteristics(spec.cameraId)
        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0

        handler.post {
            try {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                if (maxAfRegions > 0) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                }
                if (useHardwareAe) {
                    builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
                    if (maxAeRegions > 0) {
                        builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                    }
                }
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(builder.build(), null, handler)

                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                if (useHardwareAe) {
                    builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                }
                session.capture(builder.build(), captureCallback, handler)

                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                if (useHardwareAe) {
                    builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
                }
                session.setRepeatingRequest(builder.build(), captureCallback, handler)
                handler.postDelayed(autoResumeContinuousAfRunnable, 2500L)
                Log.i(TAG, "Triggered tap-to-focus pull (auto-resumes CONTINUOUS_VIDEO in 2.5s) at ${meteringRect.rect}")
            } catch (e: Exception) {
                isTapFocusSettling = false
                Log.e(TAG, "Failed tap-to-focus trigger", e)
            }
        }
    }

    /**
     * Long-Press (>= 450ms) AE/AF LOCK:
     * Locks focus and exposure permanently at the tapped point until explicitly unlocked.
     */
    fun lockAeAfAtPoint(normX: Float, normY: Float) {
        val spec = _state.value.currentSensorSpec ?: return
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val handler = cameraHandler ?: return

        val clampedNormX = normX.coerceIn(0f, 1f)
        val clampedNormY = normY.coerceIn(0f, 1f)
        val meteringRect = computeTapMeteringRectangle(spec, clampedNormX, clampedNormY)
        activeTapMeteringRect = meteringRect

        handler.removeCallbacks(autoResumeContinuousAfRunnable)
        isTapFocusSettling = false

        _state.update {
            it.copy(
                tapToFocusPoint = Pair(clampedNormX, clampedNormY),
                focusMode = FocusMode.LOCKED,
                isAeAfLocked = true,
                isAfConverged = false
            )
        }

        val stateSnapshot = _state.value
        val useHardwareAe = !stateSnapshot.isManualExposure || stateSnapshot.isAutoIso
        val chars = getCameraCharacteristics(spec.cameraId)
        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0

        handler.post {
            try {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                if (maxAfRegions > 0) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                }
                if (useHardwareAe) {
                    if (maxAeRegions > 0) {
                        builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                    }
                    builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
                }
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(builder.build(), null, handler)

                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                session.capture(builder.build(), captureCallback, handler)

                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), captureCallback, handler)
                Log.i(TAG, "Locked AE/AF via long-press at ${meteringRect.rect}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed long-press AE/AF lock", e)
            }
        }
    }

    /**
     * User Action: White Balance (Kelvin & Tint)
     */
    fun setWhiteBalance(kelvin: Int, tint: Int = 0) {
        _state.update {
            it.copy(
                isManualWb = true,
                wbKelvin = kelvin,
                wbTint = tint
            )
        }
        pendingWbKelvin.set(kelvin)
        pendingWbTint.set(tint)
        persistState()

        if (!isWbCheckScheduled) {
            isWbCheckScheduled = true
            cameraHandler?.post {
                isWbCheckScheduled = false
                applyHardwareParametersRamping(force = false)
            }
        }
    }

    fun toggleAutoWb() {
        _state.update {
            it.copy(isManualWb = !it.isManualWb)
        }
        persistState()
        createAndSetRepeatingRequest()
    }

    /**
     * User Action: Target FPS (24, 30, 60)
     */
    fun setTargetFps(fps: Int) {
        previewStabFallback = false
        _state.update {
            val newShutterNs = if (it.shutterUnit == ShutterUnit.ANGLE) {
                ColorMath.shutterAngleToNanos(it.shutterAngle, fps)
            } else {
                it.shutterSpeedNs
            }
            it.copy(
                targetFps = fps,
                shutterSpeedNs = newShutterNs
            )
        }
        hlgGlRenderer?.setTargetFps(fps)
        persistState()
        createAndSetRepeatingRequest()
    }

    /**
     * User Action: Color Profile (Rec.709 8-bit, Pixel-Log, HLG10 HDR 10-bit)
     *
     * mcpro24fps unified architecture: updates GLSL shader uniform uColorMode instantly
     * with ZERO CameraCaptureSession restart and ZERO SurfaceView recreation!
     */
    fun setColorProfile(profile: ColorProfile) {
        hardwareHlgFallback = false
        val spec = _state.value.currentSensorSpec
        val targetDrProfile = if (spec != null) {
            resolveTargetDynamicRangeProfile(spec, profile)
        } else {
            DynamicRangeProfiles.STANDARD
        }

        val status = when (profile) {
            ColorProfile.HLG_10BIT -> if (targetDrProfile != DynamicRangeProfiles.STANDARD) {
                HdrPipelineStatus.HW_HLG10
            } else {
                HdrPipelineStatus.CURVE_HLG10
            }
            ColorProfile.HDR10_PLUS -> HdrPipelineStatus.HDR10_PLUS
            else -> HdrPipelineStatus.NONE
        }

        _state.update { it.copy(colorProfile = profile, hdrPipelineStatus = status) }

        // Instantly switch shader color mode & hardware tonemap flag on the running GL thread
        hlgGlRenderer?.setColorMode(profile)
        hlgGlRenderer?.setHardwareFlatTonemap(shouldUseHardwareFlatTonemapForProfile(spec, _state.value, targetDrProfile))
        persistState()

        if (spec != null && captureSession != null && targetDrProfile != activeSessionDynamicRangeProfile) {
            Log.i(TAG, "Reconfiguring CaptureSession for DynamicRangeProfile=${dynamicRangeProfileName(targetDrProfile)} (prev=${dynamicRangeProfileName(activeSessionDynamicRangeProfile)})")
            startCaptureSession()
        } else {
            // Zero-restart instant GL switch on STANDARD hardware or REC.709 <-> PIXEL-LOG
            createAndSetRepeatingRequest()
        }
    }

    /**
     * User Action: Stabilization (OFF / OIS / OIS+EIS)
     */
    fun setStabilizationMode(mode: StabilizationMode) {
        previewStabFallback = false
        _state.update {
            it.copy(
                stabilizationMode = mode,
                oisEnabed = mode != StabilizationMode.OFF,
                eisEnabled = mode == StabilizationMode.OIS_EIS
            )
        }
        persistState()
        createAndSetRepeatingRequest()
    }

    fun cycleStabilizationMode() {
        val nextMode = when (_state.value.stabilizationMode) {
            StabilizationMode.OFF -> StabilizationMode.OIS
            StabilizationMode.OIS -> StabilizationMode.OIS_EIS
            StabilizationMode.OIS_EIS -> StabilizationMode.OFF
        }
        setStabilizationMode(nextMode)
    }

    fun toggleOis() {
        cycleStabilizationMode()
    }

    fun toggleEis() {
        cycleStabilizationMode()
    }

    /**
     * User Action: Cinema ISP Mode (CINEMA -> CLEAN -> STOCK -> CINEMA)
     */
    fun toggleIspMode() {
        val nextMode = when (_state.value.ispMode) {
            IspMode.CINEMA -> IspMode.CLEAN
            IspMode.CLEAN -> IspMode.STOCK
            IspMode.STOCK -> IspMode.CINEMA
        }
        _state.update { it.copy(ispMode = nextMode) }
        hlgGlRenderer?.setCinemaIspEnabled(nextMode == IspMode.CINEMA)
        hlgGlRenderer?.setHardwareFlatTonemap(shouldUseHardwareFlatTonemap(_state.value.currentSensorSpec, _state.value))
        persistState()
        createAndSetRepeatingRequest()
    }

    /**
     * User Action: Intra-Frame Encoding Mode (ALL-I vs Long GOP)
     */
    fun toggleIntraFrameMode() {
        val nextMode = if (_state.value.intraFrameMode == IntraFrameMode.ALL_INTRA) IntraFrameMode.GOP_LONG else IntraFrameMode.ALL_INTRA
        val badge = updateChromaBadgeString(_state.value.encoderChromaBadge, nextMode)
        _state.update { it.copy(intraFrameMode = nextMode, encoderChromaBadge = badge) }
        persistState()
    }

    fun setIntraFrameMode(mode: IntraFrameMode) {
        val badge = updateChromaBadgeString(_state.value.encoderChromaBadge, mode)
        _state.update { it.copy(intraFrameMode = mode, encoderChromaBadge = badge) }
        persistState()
    }

    /**
     * User Action: 48kHz WAV PCM Sidecar Recording Toggle
     */
    fun toggleRecordWavSidecar() {
        _state.update { it.copy(recordWavSidecar = !it.recordWavSidecar) }
        persistState()
    }

    fun setEncoderChromaBadge(badge: String) {
        _state.update { it.copy(encoderChromaBadge = badge) }
    }

    private fun updateChromaBadgeString(current: String, mode: IntraFrameMode): String {
        val base = if (current.contains("4:2:2")) "10B 4:2:2" else "10B 4:2:0"
        return if (mode == IntraFrameMode.ALL_INTRA) "$base ALL-I" else "$base GOP"
    }

    /**
     * User Action: Video Resolution & Bitrate
     */
    fun setVideoResolution(res: CustomResolution) {
        _state.update { it.copy(videoResolution = res) }
        persistState()
        startCaptureSession()
    }

    fun setVideoCodec(codec: VideoCodec) {
        _state.update { it.copy(videoCodec = codec) }
        persistState()
    }

    fun setBitrateMbps(mbps: Int) {
        _state.update { it.copy(targetBitrateMbps = mbps.coerceIn(20, 280)) }
        persistState()
    }

    fun setRecordingFormat(format: RecordingFormat) {
        _state.update { it.copy(recordingFormat = format) }
        startCaptureSession()
    }

    // Monitoring Overlays & Cinema Controls toggles
    fun toggleHistogram() {
        _state.update { it.copy(showHistogram = !it.showHistogram) }
        persistState()
    }
    fun toggleFocusPeaking() {
        _state.update { it.copy(showFocusPeaking = !it.showFocusPeaking) }
        persistState()
    }
    fun setPeakingColor(color: PeakingColor) {
        _state.update { it.copy(peakingColor = color) }
        persistState()
    }
    fun setPeakingSensitivity(sens: Float) {
        _state.update { it.copy(peakingSensitivity = sens.coerceIn(0.1f, 1.0f)) }
        persistState()
    }
    fun toggleZebras() {
        _state.update { it.copy(showZebras = !it.showZebras) }
        persistState()
    }
    fun setZebraThreshold(ire: Int) {
        _state.update { it.copy(zebraIreThreshold = ire.coerceIn(50, 100)) }
        persistState()
    }
    fun toggleLutPreview() {
        val current = _state.value
        val nextShow = !current.showLutPreview
        val nextPreset = if (nextShow && current.lutPreset == LutPreset.OFF) {
            com.kunal.pixelcineraw.gl.CinemaLutPreset.MODERN_CINE
        } else {
            current.lutPreset
        }
        _state.update { it.copy(showLutPreview = nextShow, lutPreset = nextPreset) }
        hlgGlRenderer?.setCinemaLut(nextPreset, showPreview = nextShow)
        hlgGlRenderer?.setLutPreviewEnabled(nextShow)
        persistState()
    }
    fun setFrameGuide(guide: FrameGuide) {
        _state.update { it.copy(frameGuide = guide) }
        persistState()
    }
    fun toggleGrid() {
        _state.update { it.copy(showGrid = !it.showGrid) }
        persistState()
    }
    fun toggleHorizonLeveler() {
        _state.update { it.copy(showHorizonLeveler = !it.showHorizonLeveler) }
        persistState()
    }
    fun toggleCleanViewfinder() = _state.update { it.copy(isCleanViewfinder = !it.isCleanViewfinder) }

    fun toggleTorch() {
        val nextTorch = !_state.value.isTorchOn
        _state.update { it.copy(isTorchOn = nextTorch) }
        createAndSetRepeatingRequest()
    }

    fun setTorchLevel(level: Float) {
        _state.update { it.copy(torchLevel = level.coerceIn(0.1f, 1.0f), isTorchOn = true) }
        createAndSetRepeatingRequest()
    }

    fun setEvCompensation(ev: Float) {
        val clamped = (Math.round(ev * 10f) / 10f).coerceIn(-2.0f, 2.0f)
        if (_state.value.evCompensation == clamped) return
        _state.update { it.copy(evCompensation = clamped) }

        val handler = cameraHandler
        if (handler != null) {
            val nowMs = SystemClock.uptimeMillis()
            val elapsed = nowMs - lastEvRequestTimeMs
            if (elapsed >= 30L) {
                handler.removeCallbacks(pendingEvApplyRunnable)
                isEvApplyScheduled = false
                lastEvRequestTimeMs = nowMs
                handler.post { createAndSetRepeatingRequest() }
            } else if (!isEvApplyScheduled) {
                isEvApplyScheduled = true
                handler.postDelayed(pendingEvApplyRunnable, (30L - elapsed).coerceAtLeast(1L))
            }
            handler.removeCallbacks(persistEvRunnable)
            handler.postDelayed(persistEvRunnable, 300L)
        } else {
            persistState()
            createAndSetRepeatingRequest()
        }
    }

    fun commitEvCompensation(ev: Float) {
        val clamped = (Math.round(ev * 10f) / 10f).coerceIn(-2.0f, 2.0f)
        _state.update { it.copy(evCompensation = clamped) }
        val handler = cameraHandler
        if (handler != null) {
            handler.removeCallbacks(pendingEvApplyRunnable)
            handler.removeCallbacks(persistEvRunnable)
            isEvApplyScheduled = false
            lastEvRequestTimeMs = SystemClock.uptimeMillis()
            handler.post { createAndSetRepeatingRequest() }
        } else {
            createAndSetRepeatingRequest()
        }
        persistState()
    }

    fun toggleAeAfLock() {
        val nextLock = !_state.value.isAeAfLocked
        cameraHandler?.removeCallbacks(autoResumeContinuousAfRunnable)
        isTapFocusSettling = false
        if (!nextLock) {
            unlockFocusToContinuous()
            return
        }
        _state.update {
            it.copy(
                isAeAfLocked = true,
                focusMode = FocusMode.LOCKED
            )
        }
        createAndSetRepeatingRequest()
    }

    fun setRecordingPaused(paused: Boolean) {
        _state.update { it.copy(isRecordingPaused = paused) }
    }

    fun setLastRecordedClip(uri: String?, thumbnail: Bitmap?) {
        _state.update { it.copy(lastRecordedClipUri = uri, lastRecordedClipThumbnail = thumbnail) }
    }

    fun updateTelemetry(
        battery: Int,
        storageGb: Float,
        thermal: ThermalStatus,
        micConnected: Boolean
    ) {
        val cur = _state.value
        val bitrateBytesPerSec = (cur.targetBitrateMbps * 1_000_000L) / 8L
        val remainingMins = if (bitrateBytesPerSec > 0) {
            ((storageGb * 1_000_000_000L) / (bitrateBytesPerSec * 60L)).toInt()
        } else 120

        if (battery == cur.batteryPercent &&
            storageGb.toInt() == cur.remainingStorageGb.toInt() &&
            remainingMins == cur.remainingRecordingMinutes &&
            thermal == cur.thermalStatus &&
            micConnected == cur.isExternalMicConnected
        ) {
            return
        }

        _state.update {
            val brBytesPerSec = (it.targetBitrateMbps * 1_000_000L) / 8L
            val remMins = if (brBytesPerSec > 0) {
                ((storageGb * 1_000_000_000L) / (brBytesPerSec * 60L)).toInt()
            } else 120

            it.copy(
                batteryPercent = battery,
                remainingStorageGb = storageGb,
                remainingRecordingMinutes = remMins,
                thermalStatus = thermal,
                isExternalMicConnected = micConnected
            )
        }
    }

    fun setRecordingSurface(surface: Surface?) {
        videoRecordingSurface = surface
    }

    fun setRecordingActive(active: Boolean, path: String? = null) {
        if (active) lastMetricsUpdateTime = 0L
        _recordingTimerSeconds.value = 0L
        hlgGlRenderer?.setRecordingActive(active)
        _state.update {
            it.copy(
                isRecording = active,
                currentSavedFilePath = path,
                recordingTimeSeconds = 0L
            )
        }
        createAndSetRepeatingRequest()
    }

    fun updateAudioLevels(peakL: Float, peakR: Float) {
        val now = SystemClock.uptimeMillis()
        val throttleMs = if (_state.value.isRecording) 125L else 83L // 8Hz while recording, 12Hz standby
        if (now - lastAudioUpdateTime < throttleMs) {
            return
        }
        lastAudioUpdateTime = now
        val qL = Math.round(peakL).toFloat()
        val qR = Math.round(peakR).toFloat()
        val next = qL to qR
        if (_audioLevels.value != next) {
            _audioLevels.value = next
        }
    }

    fun updateRecordingMetrics(seconds: Long, bytes: Long, droppedFrames: Int) {
        if (seconds != _recordingTimerSeconds.value) {
            _recordingTimerSeconds.value = seconds
        }
    }

    fun updateHistogramData(data: HistogramData) {
        // Never update histogram/waveform UI during active recording
        if (_state.value.isRecording) return

        // Calculate scene luminance and highlight clipping from lumaBins
        var totalWeight = 0f
        var weightedLuma = 0f
        var highClipWeight = 0f
        for (i in 0 until 32) {
            val count = data.lumaBins[i]
            totalWeight += count
            weightedLuma += count * (i / 31.0f)
            if (i >= 30) {
                highClipWeight += count
            }
        }

        val activeRange = getActiveSensorIsoRange()
        var ndNeeded = false

        if (totalWeight > 0f) {
            val avgLuma = weightedLuma / totalWeight
            val highlightRatio = highClipWeight / totalWeight

            val isAtMinIso = currentContinuousIso <= (activeRange.lower + 15f)
            if (isAtMinIso && highlightRatio > 0.04f && avgLuma > 0.45f) {
                ndNeeded = true
            }

            latestEvError = 0f
            autoIsoSustainedFrames = 0
        }

        val now = SystemClock.uptimeMillis()
        if (now - lastHistogramUpdateTime < 100L) {
            pendingHistogramData = data
            if (!isHistogramDispatchScheduled) {
                isHistogramDispatchScheduled = true
                scope.launch(Dispatchers.Default) {
                    kotlinx.coroutines.delay(100L)
                    isHistogramDispatchScheduled = false
                    if (_state.value.isRecording) return@launch
                    val latest = pendingHistogramData
                    if (latest != null) {
                        _histogramData.value = latest
                        if (_state.value.isNdNeeded != ndNeeded) {
                            _state.update { it.copy(isNdNeeded = ndNeeded) }
                        }
                    }
                }
            }
            return
        }
        lastHistogramUpdateTime = now
        _histogramData.value = data
        if (_state.value.isNdNeeded != ndNeeded) {
            _state.update { it.copy(isNdNeeded = ndNeeded) }
        }
    }

    fun flipCamera() {
        if (_state.value.isRecording) {
            Log.w(TAG, "Cannot flip camera while recording")
            return
        }
        hardwareHlgFallback = false
        cameraHandler?.removeCallbacks(autoResumeContinuousAfRunnable)
        isTapFocusSettling = false
        activeTapMeteringRect = null
        resetAeExposureDamper()

        val isCurrentlyFront = _state.value.isFrontCamera
        val targetIsFront = !isCurrentlyFront
        val targetSpec = if (isCurrentlyFront) {
            mainCameraSpec ?: _probedSensors.firstOrNull { it.lensFacing == CameraCharacteristics.LENS_FACING_BACK }
        } else {
            frontCameraSpec ?: _probedSensors.firstOrNull { it.lensFacing == CameraCharacteristics.LENS_FACING_FRONT }
        } ?: return

        val (minZ, maxZ) = zoomBoundsForSpec(targetSpec)
        val clampedZoom = 1.0f.coerceIn(minZ, maxZ)
        val probedResolutions = buildSupportedResolutions(targetSpec)
        val currentRes = _state.value.videoResolution
        val matchedRes = probedResolutions.find { it.width == currentRes.width && it.height == currentRes.height }
            ?: probedResolutions.firstOrNull { it.width == 1920 && it.height == 1080 }
            ?: probedResolutions.firstOrNull()
            ?: currentRes
        val safeFps = clampTargetFpsForSpec(targetSpec, _state.value.targetFps)
        val safeIso = _state.value.iso.coerceIn(targetSpec.isoRange.lower, targetSpec.isoRange.upper)

        _state.update {
            it.copy(
                isFrontCamera = targetIsFront,
                selectedLens = if (targetIsFront) LensSelection.FRONT else LensSelection.WIDE_1X,
                availableLenses = if (targetIsFront) {
                    listOf(LensSelection.FRONT)
                } else {
                    listOf(LensSelection.ULTRAWIDE, LensSelection.WIDE_1X, LensSelection.CROP_2X)
                },
                currentSensorSpec = targetSpec,
                supportedResolutions = probedResolutions,
                videoResolution = matchedRes,
                targetFps = safeFps,
                iso = safeIso,
                minZoomRatio = minZ,
                maxZoomRatio = maxZ,
                zoomRatio = clampedZoom,
                focusMode = FocusMode.AUTO_CONTINUOUS,
                tapToFocusPoint = null,
                isAfConverged = false,
                isTorchOn = false,
                isAeAfLocked = false
            )
        }

        pendingZoomRatio.set(clampedZoom)
        lastAppliedZoomRatio = clampedZoom
        smoothedZoomRatio = clampedZoom
        pendingEffectiveIso.set(safeIso.toFloat())
        currentEffectiveIso = safeIso.toFloat()

        hlgGlRenderer?.setCameraOrientation(targetIsFront, targetSpec.sensorOrientation)
        hlgGlRenderer?.setTargetFps(safeFps)
        hlgGlRenderer?.setSensorMaxIso(if (targetSpec.maxAnalogSensitivity > 0) targetSpec.maxAnalogSensitivity else targetSpec.isoRange.upper)
        openCamera(targetSpec.cameraId)
    }

    // --- Pro Cinema Suite Controls ---

    fun toggleProToolsDrawer() {
        _state.update { it.copy(isProToolsDrawerOpen = !it.isProToolsDrawerOpen) }
    }

    fun setProToolsDrawerOpen(open: Boolean) {
        _state.update { it.copy(isProToolsDrawerOpen = open) }
    }

    fun setLutPreset(preset: LutPreset) {
        _state.update {
            it.copy(
                lutPreset = preset,
                showLutPreview = preset != LutPreset.OFF,
                customLutFileName = null
            )
        }
        hlgGlRenderer?.setCinemaLut(preset, showPreview = preset != LutPreset.OFF)
        persistState()
    }

    fun setLutIntensity(intensity: Float) {
        val clamped = intensity.coerceIn(0.0f, 1.0f)
        _state.update { it.copy(lutIntensity = clamped) }
        hlgGlRenderer?.setLutIntensity(clamped)
        persistState()
    }

    fun setCustomCubeLut(cube: com.kunal.pixelcineraw.gl.CubeLut) {
        _state.update {
            it.copy(
                lutPreset = com.kunal.pixelcineraw.gl.CinemaLutPreset.MODERN_CINE,
                showLutPreview = true,
                customLutFileName = cube.title
            )
        }
        hlgGlRenderer?.setCustomCubeLut(cube)
        persistState()
    }

    fun setLutBakeEnabled(enabled: Boolean) {
        _state.update { it.copy(isLutBakeEnabled = enabled) }
        hlgGlRenderer?.setLutBakeEnabled(enabled)
        persistState()
    }

    fun toggleFalseColor() {
        val next = !_state.value.showFalseColor
        _state.update { it.copy(showFalseColor = next) }
        hlgGlRenderer?.setFalseColor(next)
        persistState()
    }

    fun toggleWaveform() {
        _state.update { it.copy(showWaveform = !it.showWaveform) }
        persistState()
    }

    fun setAnamorphicDeSqueeze(squeeze: AnamorphicDeSqueeze) {
        _state.update { it.copy(anamorphicDeSqueeze = squeeze) }
        hlgGlRenderer?.setAnamorphicScale(squeeze.factor)
        persistState()
    }

    fun setDeband(enabled: Boolean) {
        _state.update { it.copy(isDebandEnabled = enabled) }
        hlgGlRenderer?.setDeband(enabled)
        persistState()
    }

    fun toggleDeband() {
        setDeband(!_state.value.isDebandEnabled)
    }

    fun setGyroflowLoggingEnabled(enabled: Boolean) {
        _state.update { it.copy(isGyroflowLoggingEnabled = enabled) }
        persistState()
    }

    fun setOrientationLockMode(mode: OrientationLockMode) {
        _state.update { it.copy(orientationLockMode = mode) }
        persistState()
    }

    fun cycleOrientationLockMode() {
        val nextMode = when (_state.value.orientationLockMode) {
            OrientationLockMode.AUTO -> OrientationLockMode.LOCK_LANDSCAPE
            OrientationLockMode.LOCK_LANDSCAPE -> OrientationLockMode.LOCK_PORTRAIT
            OrientationLockMode.LOCK_PORTRAIT -> OrientationLockMode.AUTO
        }
        setOrientationLockMode(nextMode)
    }

    // --- Programmable A -> B Cinema Rack Focus ---

    fun setRackPointA() {
        val currentDist = _state.value.focusDistance
        _state.update { it.copy(rackFocusPointA = currentDist) }
    }

    fun setRackPointB() {
        val currentDist = _state.value.focusDistance
        _state.update { it.copy(rackFocusPointB = currentDist) }
    }

    fun setRackPullDurationMs(durationMs: Long) {
        _state.update { it.copy(rackPullDurationMs = durationMs) }
    }

    fun pullRackFocus(fromAtoB: Boolean = true) {
        val pA = _state.value.rackFocusPointA ?: 0.0f
        val pB = _state.value.rackFocusPointB ?: 5.0f
        val startDist = if (fromAtoB) pA else pB
        val endDist = if (fromAtoB) pB else pA
        val durationMs = _state.value.rackPullDurationMs

        rackFocusJob?.cancel()
        rackFocusJob = scope.launch(Dispatchers.Default) {
            _state.update { it.copy(isRackPulling = true) }
            val startTime = System.currentTimeMillis()
            val totalSteps = (durationMs / 16L).coerceAtLeast(10L)
            for (step in 0..totalSteps) {
                val elapsed = System.currentTimeMillis() - startTime
                val progress = (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                val easedProgress = (1.0f - kotlin.math.cos(progress * Math.PI.toFloat())) * 0.5f
                val currentDistance = startDist + (endDist - startDist) * easedProgress
                setFocusDistance(currentDistance)
                if (progress >= 1.0f) break
                kotlinx.coroutines.delay(16L)
            }
            _state.update { it.copy(isRackPulling = false) }
        }
    }

    fun getCameraCharacteristics(cameraId: String): CameraCharacteristics {
        return cameraManager.getCameraCharacteristics(cameraId)
    }
}
