package com.remotecam.remotecam_flutter

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

class CamEngine(
    val context: Context,
    private var targetFps: Int,
    private var currentAntiFlickerMode: Int,
    private var currentNoiseReductionMode: Int,
    private var isStabilizationOff: Boolean
) {

    var http: HttpService? = null
    var resW = 1280
    var resH = 720

    var insidePause = false
    var isShowingPreview: Boolean = false

    // --- Callbacks (replacing BroadcastReceiver) ---
    var onDataUpdated: ((Data) -> Unit)? = null
    var onQuickDataUpdated: ((DataQuick) -> Unit)? = null

    private var cameraManager: CameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraList: List<Selector.SensorDesc> = Selector.enumerateCameras(cameraManager)

    val camOutPutFormat = ImageFormat.JPEG

    @Volatile
    private var isInitializing = false
    @Volatile
    private var restartPending = false
    @Volatile
    private var isShuttingDown = false

    private var lastQuickUpdateTime = 0L
    private val quickUpdateIntervalMs = 1200L

    private var currentSmoothingDelay: Int = SettingsManager.loadZoomSmoothingDelay(context)
    private var zoomAnimatorJob: Job? = null
    private val zoomAnimationSteps = 10

    // --- H.264 / Codec Variables ---
    private var mediaCodec: MediaCodec? = null
    private var codecInputSurface: Surface? = null
    private var h264ConfigData: ByteArray? = null

    private var minZoom: Float = 1.0f
    private var maxZoom: Float = 1.0f
    private var currentZoomRatio: Float = 1.0f
    private var useZoomRatioApi: Boolean = false

    private lateinit var activeArraySize: Rect
    private var captureRequestBuilder: CaptureRequest.Builder? = null
    private var sessionCallback: CameraCaptureSession.CaptureCallback? = null
    private var hasFlash: Boolean = false
    private var maxFlashLevel: Int = 1
    private lateinit var fpsRanges: Array<Range<Int>>
    private var availableAntiFlickerModes: IntArray = intArrayOf()
    private var availableNoiseReductionModes: IntArray = intArrayOf()
    private var availableOisModes: IntArray = intArrayOf()
    private var availableEisModes: IntArray = intArrayOf()
    private lateinit var characteristics: CameraCharacteristics
    private lateinit var sizes: List<Size>
    private var sensorOrientation: Int = 0

    // --- New camera parameters ---
    // Exposure compensation
    private var exposureMin: Int = 0
    private var exposureMax: Int = 0
    private var exposureStep: Float = 1.0f
    private var exposureCompensation: Int = SettingsManager.loadExposureCompensation(context)
    // White balance
    private var availableWhiteBalanceModes: IntArray = intArrayOf()
    private var whiteBalanceMode: Int = SettingsManager.loadWhiteBalanceMode(context)
    // Focus mode
    private var availableFocusModes: IntArray = intArrayOf()
    private var focusMode: Int = SettingsManager.loadFocusMode(context)
    // Scene mode
    private var availableSceneModes: IntArray = intArrayOf()
    private var sceneMode: Int = SettingsManager.loadSceneMode(context)
    // Color effect
    private var availableEffectModes: IntArray = intArrayOf()
    private var effectMode: Int = SettingsManager.loadEffectMode(context)

    // --- Direct state fields (replacing ViewState) ---
    private val defaultCameraId = cameraList.firstOrNull()?.cameraId ?: "0"
    var preview: Boolean = true
    var stream: Boolean = false
    var cameraId: String = defaultCameraId
    var resolutionIndex: Int? = null
    var quality: Int = 80
    var flash: Boolean = false
    var flashLevel: Int = -1
    var streamFormat: Int = SettingsManager.loadStreamFormat(context)
    var h264Bitrate: Int = SettingsManager.loadH264Bitrate(context)
    var h264Mode: Int = SettingsManager.loadH264Mode(context)

    private lateinit var imageReader: ImageReader
    private val cameraThread = HandlerThread("CameraThread").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraScope = CoroutineScope(cameraHandler.asCoroutineDispatcher())
    private lateinit var camera: CameraDevice
    var previewSurface: Surface? = null
    var previewSurfaceTexture: android.graphics.SurfaceTexture? = null
    private var session: CameraCaptureSession? = null

    private fun stopRunning() {
        zoomAnimatorJob?.cancel()

        try {
            mediaCodec?.stop()
            mediaCodec?.release()
            mediaCodec = null
            codecInputSurface = null
        } catch (e: Exception) {}

        if (session != null) {
            try {
                session!!.stopRepeating()
                session!!.close()
            } catch (e: Exception) {}
            session = null
        }
        try {
            if (::camera.isInitialized) camera.close()
            if (::imageReader.isInitialized) imageReader.close()
        } catch (e: Exception) {}
    }

    fun restart(disconnectClients: Boolean = false) {
        if (isShuttingDown) return
        cameraScope.launch {
            if (isInitializing) {
                restartPending = true
                return@launch
            }
            isInitializing = true
            try {
                if (disconnectClients) http?.disconnectClients()
                stopRunning()
                initializeCameraInternal()
            } catch (e: Exception) {
                Log.e("camengine", "failed to restart camera", e)
            } finally {
                isInitializing = false
                if (restartPending) {
                    restartPending = false
                    restart(disconnectClients)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCamera(manager: CameraManager, cameraId: String, handler: Handler? = null): CameraDevice = suspendCancellableCoroutine { cont ->
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (isShuttingDown || !cont.context.isActive) {
                        device.close()
                        return
                    }
                    if (cont.context.isActive) cont.resume(device)
                }
                override fun onDisconnected(device: CameraDevice) {
                    try { device.close() } catch(_: Exception){}
                }
                override fun onError(device: CameraDevice, error: Int) {
                    val exc = RuntimeException("camera $cameraId error: $error")
                    if (cont.context.isActive) cont.resumeWithException(exc)
                }
            }, handler)
        } catch (e: Exception) {
            if (cont.context.isActive) cont.resumeWithException(e)
        }
    }

    private suspend fun createCaptureSession(device: CameraDevice, targets: List<Surface>, handler: Handler? = null): CameraCaptureSession = suspendCoroutine { cont ->
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (isShuttingDown || !cont.context.isActive) {
                    session.close()
                    return
                }
                if (cont.context.isActive) cont.resume(session)
            }
            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e("camengine", "session onConfigureFailed")
                val exc = RuntimeException("camera session configuration failed")
                if (cont.context.isActive) cont.resumeWithException(exc)
            }
        }
        try {
            val outputConfigs = targets.map { OutputConfiguration(it) }
            val executor = Executor { runnable -> handler?.post(runnable) ?: runnable.run() }
            val sessionConfig = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputConfigs, executor, stateCallback)
            device.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            if (cont.context.isActive) cont.resumeWithException(e)
        }
    }

    private suspend fun initializeCameraInternal() {
        if (isShuttingDown) return
        stopRunning()

        if (cameraList.none { it.cameraId == cameraId }) {
            cameraId = defaultCameraId
        }

        try {
            characteristics = cameraManager.getCameraCharacteristics(cameraId)
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(camOutPutFormat).reversed()
            hasFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false

            // --- RESTAURATION LOGIQUE VERSION 1 / FLASHDIM ---
            // Ensure that if API >= 33, we request max power from the system.
            maxFlashLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                characteristics.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
            } else {
                1
            }

            fpsRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: arrayOf()
            availableAntiFlickerModes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: intArrayOf()
            availableNoiseReductionModes = characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            availableOisModes = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
            availableEisModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()

            // New parameters: exposure / WB / focus / scene / effect
            val exposureRange = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            exposureMin = exposureRange?.lower ?: 0
            exposureMax = exposureRange?.upper ?: 0
            val exposureStepRational = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            // Rational extends Number; toFloat() resolves via Number. Use explicit
            // Number.toFloat() to avoid Kotlin version resolution issues.
            exposureStep = (exposureStepRational as? Number)?.toFloat() ?: 1.0f
            availableWhiteBalanceModes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            availableFocusModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            availableSceneModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: intArrayOf()
            availableEffectModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS) ?: intArrayOf()

            // Sanitize persisted values against the new sensor's capabilities.
            // If the persisted value isn't supported, fall back to a sensible
            // default that IS in the supported list (avoid leaving the field
            // in a state that has no corresponding option in the UI).
            if (exposureCompensation < exposureMin || exposureCompensation > exposureMax) exposureCompensation = 0
            if (availableWhiteBalanceModes.isNotEmpty() && !availableWhiteBalanceModes.contains(whiteBalanceMode)) {
                whiteBalanceMode = if (availableWhiteBalanceModes.contains(CameraCharacteristics.CONTROL_AWB_MODE_AUTO))
                    CameraCharacteristics.CONTROL_AWB_MODE_AUTO else availableWhiteBalanceModes.first()
            }
            if (availableFocusModes.isNotEmpty() && !availableFocusModes.contains(focusMode)) {
                focusMode = if (availableFocusModes.contains(CameraCharacteristics.CONTROL_AF_MODE_AUTO))
                    CameraCharacteristics.CONTROL_AF_MODE_AUTO else availableFocusModes.first()
            }
            if (availableSceneModes.isNotEmpty() && !availableSceneModes.contains(sceneMode)) {
                sceneMode = if (availableSceneModes.contains(CameraCharacteristics.CONTROL_SCENE_MODE_DISABLED))
                    CameraCharacteristics.CONTROL_SCENE_MODE_DISABLED else availableSceneModes.first()
            }
            if (availableEffectModes.isNotEmpty() && !availableEffectModes.contains(effectMode)) {
                effectMode = if (availableEffectModes.contains(CameraCharacteristics.CONTROL_EFFECT_MODE_OFF))
                    CameraCharacteristics.CONTROL_EFFECT_MODE_OFF else availableEffectModes.first()
            }

            activeArraySize = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val zoomRatioRange = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                minZoom = zoomRatioRange?.lower ?: 1.0f
                maxZoom = zoomRatioRange?.upper ?: (characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f)
                useZoomRatioApi = (zoomRatioRange != null)
            } else {
                useZoomRatioApi = false
                minZoom = 1.0f
                maxZoom = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
            }
        } catch (e: Exception) { return }

        if (sizes.isEmpty()) return
        val selectedSize = sizes[resolutionIndex ?: (sizes.size - 1)]
        resW = selectedSize.width
        resH = selectedSize.height

        val showLiveSurface = preview && !insidePause && previewSurface != null
        isShowingPreview = showLiveSurface

        // Update the SurfaceTexture's default buffer size to a resolution
        // supported for PRIV (SurfaceTexture) output. Using the JPEG output
        // size here fails on many devices because SurfaceTexture supports a
        // different size set than ImageReader(JPEG). We pick the closest one.
        if (showLiveSurface) {
            try {
                val previewSizes = characteristics
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
                    .getOutputSizes(android.graphics.SurfaceTexture::class.java)
                val best = previewSizes?.minByOrNull {
                    Math.abs(it.width - resW) + Math.abs(it.height - resH)
                }
                if (best != null) {
                    previewSurfaceTexture?.setDefaultBufferSize(best.width, best.height)
                } else {
                    previewSurfaceTexture?.setDefaultBufferSize(resW, resH)
                }
            } catch (e: Exception) {
                // Some SurfaceTexture impls reject non-supported sizes; ignore.
            }
        }

        try { camera = openCamera(cameraManager, cameraId, cameraHandler) } catch (e: Exception) { return }

        var targets = mutableListOf<Surface>()
        // Use a null check instead of Surface.isValid — Flutter's
        // SurfaceTexture may report invalid before the first frame is
        // rendered, which would permanently prevent preview from starting.
        if (showLiveSurface && previewSurface != null) targets.add(previewSurface!!)

        if (streamFormat == SettingsManager.FORMAT_H264) {
            try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, resW, resH)
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                format.setInteger(MediaFormat.KEY_BIT_RATE, h264Bitrate * 1_000_000)
                format.setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

                val mode = if (h264Mode == SettingsManager.H264_MODE_VBR) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                format.setInteger(MediaFormat.KEY_BITRATE_MODE, mode)

                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                format.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1000000 / targetFps)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LATENCY, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)

                mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                mediaCodec?.setCallback(h264CodecCallback)
                mediaCodec?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codecInputSurface = mediaCodec?.createInputSurface()
                mediaCodec?.start()
                targets.add(codecInputSurface!!)
            } catch (e: Exception) {
                mediaCodec?.release(); mediaCodec = null; codecInputSurface = null
            }
        }

        if (streamFormat != SettingsManager.FORMAT_H264 || codecInputSurface == null) {
            imageReader = ImageReader.newInstance(resW, resH, camOutPutFormat, 4)
            targets.add(imageReader.surface)
        }

        try {
            session = createCaptureSession(camera, targets, cameraHandler)
            Log.d("camengine", "session created with ${targets.size} targets (preview=$showLiveSurface, format=$streamFormat, ${resW}x$resH)")
        } catch (e: Exception) {
            Log.e("camengine", "session creation failed: ${e.message}", e)
            return
        }

        captureRequestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        targets.forEach { captureRequestBuilder!!.addTarget(it) }

        applyFlash(captureRequestBuilder!!)
        applyZoom(captureRequestBuilder!!)
        applyFps(captureRequestBuilder!!)
        applyStabilization(captureRequestBuilder!!)
        applyNoiseReduction(captureRequestBuilder!!)
        applyAntiFlicker(captureRequestBuilder!!)
        applyExposure(captureRequestBuilder!!)
        applyWhiteBalance(captureRequestBuilder!!)
        applyFocus(captureRequestBuilder!!)
        applySceneMode(captureRequestBuilder!!)
        applyEffect(captureRequestBuilder!!)
        captureRequestBuilder!!.set(CaptureRequest.JPEG_QUALITY, quality.toByte())

        var lastTimeMjpeg = System.currentTimeMillis()
        val acquired = AtomicInteger(0)
        sessionCallback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                if (streamFormat == SettingsManager.FORMAT_H264) return
                var img: android.media.Image? = try { imageReader.acquireNextImage() } catch (e: Exception) { null }
                if (acquired.get() > 1 && img != null) { img.close(); img = null }
                val image = img ?: return
                acquired.incrementAndGet()
                val now = System.currentTimeMillis()
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining()).apply { buffer.get(this) }
                if (stream && !insidePause) http?.sendFrame(bytes)
                image.close(); acquired.decrementAndGet()
                if (now - lastQuickUpdateTime > quickUpdateIntervalMs) {
                    val rate = (bytes.size.toLong() * 1000) / ((now - lastTimeMjpeg).coerceAtLeast(1) * 1024)
                    updateViewQuick(DataQuick(ms = (now - lastTimeMjpeg).toInt(), rateKbs = rate.toInt()))
                    lastQuickUpdateTime = now; lastTimeMjpeg = now
                }
            }
        }

        session?.setRepeatingRequest(captureRequestBuilder!!.build(), sessionCallback!!, cameraHandler)
        if (streamFormat == SettingsManager.FORMAT_H264) {
            h264LastTime = System.currentTimeMillis()
            h264BytesAccumulated = 0
        }
        updateView()
    }

    // H.264 encoder statistics (used by async callback)
    private var h264BytesAccumulated = 0
    private var h264LastTime = 0L

    /**
     * Async MediaCodec callback — replaces the old polling loop.
     * onOutputBufferAvailable is invoked immediately when an encoded frame is ready,
     * eliminating the 10 ms dequeue polling latency.
     */
    private val h264CodecCallback = object : MediaCodec.Callback() {
        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (index < 0) return
            try {
                val buffer = codec.getOutputBuffer(index)
                if (buffer == null) {
                    codec.releaseOutputBuffer(index, false)
                    return
                }
                val bytes = ByteArray(info.size)
                buffer.get(bytes)

                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    h264ConfigData = bytes
                } else {
                    val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    val data = if (isKey && h264ConfigData != null) h264ConfigData!! + bytes else bytes
                    if (stream && !insidePause) http?.sendH264Frame(data, isKey)

                    h264BytesAccumulated += bytes.size
                    val now = System.currentTimeMillis()
                    if (now - h264LastTime > quickUpdateIntervalMs) {
                        val rate = if (now > h264LastTime)
                            (h264BytesAccumulated * 1000L / ((now - h264LastTime) * 1024L)).toInt() else 0
                        updateViewQuick(DataQuick(ms = 0, rateKbs = rate))
                        h264LastTime = now; h264BytesAccumulated = 0
                    }
                }
                codec.releaseOutputBuffer(index, false)
            } catch (e: Exception) {
                try { codec.releaseOutputBuffer(index, false) } catch (_: Exception) {}
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {}
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}
        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
    }

    @JvmName("applyStreamFormat")
    fun setStreamFormat(f: Int) { if (streamFormat != f) { streamFormat = f; SettingsManager.saveStreamFormat(context, f); restart(true) } }
    @JvmName("applyH264Bitrate")
    fun setH264Bitrate(b: Int) { if (h264Bitrate != b) { h264Bitrate = b; SettingsManager.saveH264Bitrate(context, b); restart(false) } }
    @JvmName("applyH264Mode")
    fun setH264Mode(m: Int) { if (h264Mode != m) { h264Mode = m; SettingsManager.saveH264Mode(context, m); restart(false) } }

    private fun applyZoom(builder: CaptureRequest.Builder) {
        if (useZoomRatioApi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoomRatio)
        } else {
            if (!::activeArraySize.isInitialized) return
            val zW = (activeArraySize.width() / currentZoomRatio.coerceAtLeast(1f)).toInt()
            val zH = (activeArraySize.height() / currentZoomRatio.coerceAtLeast(1f)).toInt()
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(activeArraySize.centerX() - zW/2, activeArraySize.centerY() - zH/2, activeArraySize.centerX() + zW/2, activeArraySize.centerY() + zH/2))
        }
    }

    fun setZoomRatio(r: Float) {
        val t = minZoom + (maxZoom - minZoom) * r.coerceIn(0f, 1f)
        if (t == currentZoomRatio || isShuttingDown) return
        currentZoomRatio = t; applyZoom(captureRequestBuilder ?: return)
        try { session?.setRepeatingRequest(captureRequestBuilder!!.build(), sessionCallback!!, cameraHandler); SettingsManager.saveZoomRatio(context, currentZoomRatio); updateView() } catch (e: Exception) {}
    }

    fun scaleZoom(s: Float) {
        // Calculate new theoretical zoom
        var nextZoom = (currentZoomRatio * s).coerceIn(minZoom, maxZoom)

        // --- LOGIQUE MAGNETIQUE ---
        // If approaching 1.0x with fingers (threshold of 0.08x)
        if (kotlin.math.abs(nextZoom - 1.0f) < 0.08f) {
            nextZoom = 1.0f
        }

        if (nextZoom != currentZoomRatio) {
            currentZoomRatio = nextZoom
            applyZoom(captureRequestBuilder ?: return)
            try {
                session?.setRepeatingRequest(captureRequestBuilder!!.build(), sessionCallback!!, cameraHandler)
                updateView()
            } catch (e: Exception) {
                Log.e("CamEngine", "Failed to update zoom on scale: ${e.message}")
            }
        }
    }
    fun stepZoomIn() { animateZoom((currentZoomRatio + (maxZoom - minZoom) * 0.1f).coerceIn(minZoom, maxZoom)) }
    fun stepZoomOut() { animateZoom((currentZoomRatio - (maxZoom - minZoom) * 0.1f).coerceIn(minZoom, maxZoom)) }

    private fun animateZoom(t: Float) {
        zoomAnimatorJob?.cancel()
        if (currentSmoothingDelay == 0) { currentZoomRatio = t; applyZoom(captureRequestBuilder ?: return); session?.setRepeatingRequest(captureRequestBuilder!!.build(), sessionCallback!!, cameraHandler); updateView(); return }
        zoomAnimatorJob = cameraScope.launch {
            val s = currentZoomRatio
            for (i in 1..zoomAnimationSteps) {
                if (!isActive) break
                currentZoomRatio = s + (t - s) * (i.toFloat() / zoomAnimationSteps)
                applyZoom(captureRequestBuilder ?: break)
                session?.setRepeatingRequest(captureRequestBuilder!!.build(), sessionCallback!!, cameraHandler)
                delay(currentSmoothingDelay.toLong())
            }
            updateView()
        }
    }

    private fun applyFlash(b: CaptureRequest.Builder) {
        if (!hasFlash) return
        // On active le mode TORCH classique
        b.set(CaptureRequest.FLASH_MODE, if (flash) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)

        // If API 35+ (Android 15), use the new key.
        // For lower versions, rely on setFlashLevel() which will call CameraManager.
        if (flash && Build.VERSION.SDK_INT >= 35 && maxFlashLevel > 1) {
            try {
                val k = CaptureRequest::class.java.getDeclaredField("FLASH_STRENGTH_LEVEL").get(null) as CaptureRequest.Key<Int>
                b.set(k, flashLevel)
            } catch (e: Exception) {}
        }
    }

    @JvmName("applyFlashLevel")
    fun setFlashLevel(level: Int) {
        if (level == flashLevel || isShuttingDown) return

        flashLevel = level

        if (Build.VERSION.SDK_INT >= 35) {
            // API 35+: FLASH_STRENGTH_LEVEL key is in applyFlash()
            updateRepeatingRequest()
        } else if (Build.VERSION.SDK_INT >= 33) {
            // API 33-34: direct control via CameraManager
            // NO updateRepeatingRequest() otherwise it overwrites the level!
            try {
                cameraManager.turnOnTorchWithStrengthLevel(cameraId, level)
            } catch (e: Exception) {
                Log.e("CamEngine", "Failed to set torch strength: ${e.message}")
            }
        }
        updateView()
    }

    private fun applyFps(b: CaptureRequest.Builder) { val s = fpsRanges.find { it.lower == targetFps && it.upper == targetFps } ?: fpsRanges.filter { it.upper >= targetFps && it.lower <= targetFps }.minByOrNull { it.upper }; if (s != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, s) }
    private fun applyStabilization(b: CaptureRequest.Builder) { val m = if (isStabilizationOff) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON; if (availableEisModes.contains(m)) b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, m) }
    private fun applyNoiseReduction(b: CaptureRequest.Builder) { val m = when(currentNoiseReductionMode) { SettingsManager.NR_OFF -> CaptureRequest.NOISE_REDUCTION_MODE_OFF; SettingsManager.NR_LOW -> CaptureRequest.NOISE_REDUCTION_MODE_FAST; SettingsManager.NR_HIGH -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY; else -> CaptureRequest.NOISE_REDUCTION_MODE_FAST }; if (availableNoiseReductionModes.contains(m)) b.set(CaptureRequest.NOISE_REDUCTION_MODE, m) }
    private fun applyAntiFlicker(b: CaptureRequest.Builder) { val m = when(currentAntiFlickerMode) { SettingsManager.ANTI_FLICKER_OFF -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_OFF; SettingsManager.ANTI_FLICKER_50HZ -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ; SettingsManager.ANTI_FLICKER_60HZ -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_60HZ; else -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO }; if (availableAntiFlickerModes.contains(m)) b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, m) }

    /** Exposure compensation: only valid when AE is in automatic mode. */
    private fun applyExposure(b: CaptureRequest.Builder) {
        if (exposureMin == 0 && exposureMax == 0) return
        try { b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposureCompensation) } catch (e: Exception) {}
    }

    /** White balance mode (auto / incandescent / daylight / cloudy / ...). */
    private fun applyWhiteBalance(b: CaptureRequest.Builder) {
        if (availableWhiteBalanceModes.contains(whiteBalanceMode)) {
            try { b.set(CaptureRequest.CONTROL_AWB_MODE, whiteBalanceMode) } catch (e: Exception) {}
        }
    }

    /** Focus mode (auto / macro / continuous picture / continuous video / EDOF / off). */
    private fun applyFocus(b: CaptureRequest.Builder) {
        if (availableFocusModes.contains(focusMode)) {
            try { b.set(CaptureRequest.CONTROL_AF_MODE, focusMode) } catch (e: Exception) {}
        }
    }

    /** Scene mode: when set, puts the camera into USE_SCENE_MODE and overrides some auto settings. */
    private fun applySceneMode(b: CaptureRequest.Builder) {
        if (availableSceneModes.isEmpty()) return
        val m = if (availableSceneModes.contains(sceneMode)) sceneMode else CaptureRequest.CONTROL_SCENE_MODE_DISABLED
        try {
            b.set(CaptureRequest.CONTROL_MODE, if (m == CaptureRequest.CONTROL_SCENE_MODE_DISABLED) CaptureRequest.CONTROL_MODE_AUTO else CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
            b.set(CaptureRequest.CONTROL_SCENE_MODE, m)
        } catch (e: Exception) {}
    }

    /** Color effect (mono / negative / sepia / solarize / ...). */
    private fun applyEffect(b: CaptureRequest.Builder) {
        if (availableEffectModes.contains(effectMode)) {
            try { b.set(CaptureRequest.CONTROL_EFFECT_MODE, effectMode) } catch (e: Exception) {}
        }
    }

    fun updateRepeatingRequest() {
        if (session == null || captureRequestBuilder == null || !::camera.isInitialized || isShuttingDown) return
        applyFlash(captureRequestBuilder!!); applyNoiseReduction(captureRequestBuilder!!); applyAntiFlicker(captureRequestBuilder!!)
        applyExposure(captureRequestBuilder!!); applyWhiteBalance(captureRequestBuilder!!); applyFocus(captureRequestBuilder!!)
        applySceneMode(captureRequestBuilder!!); applyEffect(captureRequestBuilder!!)
        captureRequestBuilder!!.set(CaptureRequest.JPEG_QUALITY, quality.toByte())
        try { session?.setRepeatingRequest(captureRequestBuilder!!.build(), sessionCallback!!, cameraHandler) } catch (e: Exception) {}
    }

    fun setTargetFps(f: Int) { targetFps = f; SettingsManager.saveTargetFps(context, f); restart(false) }
    fun setAntiFlickerMode(m: Int) { currentAntiFlickerMode = m; SettingsManager.saveAntiFlickerMode(context, m); updateRepeatingRequest() }
    fun setNoiseReductionMode(m: Int) { currentNoiseReductionMode = m; SettingsManager.saveNoiseReductionMode(context, m); updateRepeatingRequest() }
    fun setStabilizationOff(o: Boolean) { isStabilizationOff = o; SettingsManager.saveStabilizationOff(context, o); restart(false) }
    fun setZoomSmoothingDelay(d: Int) { currentSmoothingDelay = d; SettingsManager.saveZoomSmoothingDelay(context, d) }

    /** Set exposure compensation; clamped to the sensor's supported range. */
    fun setExposureCompensation(value: Int) {
        if (exposureMin == 0 && exposureMax == 0) return
        val v = value.coerceIn(exposureMin, exposureMax)
        if (v == exposureCompensation) return
        exposureCompensation = v; SettingsManager.saveExposureCompensation(context, v); updateRepeatingRequest(); updateView()
    }

    fun setWhiteBalanceMode(m: Int) { if (availableWhiteBalanceModes.contains(m)) { whiteBalanceMode = m; SettingsManager.saveWhiteBalanceMode(context, m); updateRepeatingRequest(); updateView() } }
    fun setFocusMode(m: Int) { if (availableFocusModes.contains(m)) { focusMode = m; SettingsManager.saveFocusMode(context, m); updateRepeatingRequest(); updateView() } }
    fun setSceneMode(m: Int) { if (availableSceneModes.isEmpty() || availableSceneModes.contains(m)) { sceneMode = m; SettingsManager.saveSceneMode(context, m); updateRepeatingRequest(); updateView() } }
    fun setEffectMode(m: Int) { if (availableEffectModes.contains(m)) { effectMode = m; SettingsManager.saveEffectMode(context, m); updateRepeatingRequest(); updateView() } }

    fun switchToNextCamera() {
        val idx = cameraList.indexOfFirst { it.cameraId == cameraId }
        cameraId = cameraList[(idx + 1) % cameraList.size].cameraId
        flash = false
        resolutionIndex = null
        currentZoomRatio = 1.0f; SettingsManager.saveZoomRatio(context, 1.0f); restart(true)
    }

    /**
     * Switch directly to the first camera with the requested lens facing.
     * 0=Back, 1=Front, 2=External (mirrors CameraCharacteristics.LENS_FACING_*).
     * If no camera with the requested facing exists, or the current camera
     * already has that facing, returns false and does nothing.
     */
    fun switchToCameraByFacing(facing: Int): Boolean {
        val current = cameraList.find { it.cameraId == cameraId }
        if (current != null && current.lensFacing == facing) return false
        val target = cameraList.firstOrNull { it.lensFacing == facing } ?: return false
        if (target.cameraId == cameraId) return false
        cameraId = target.cameraId
        flash = false
        resolutionIndex = null
        currentZoomRatio = 1.0f; SettingsManager.saveZoomRatio(context, 1.0f)
        restart(true)
        return true
    }

    fun toggleFlash() { flash = !flash; updateRepeatingRequest(); updateView() }
    fun toggleZoom() { animateZoom(if (currentZoomRatio in 0.9f..1.1f) 2.0f.coerceAtMost(maxZoom) else 1.0f) }

    fun updateView() {
        if (!::sizes.isInitialized || isShuttingDown) return
        val sensor = cameraList.find { it.cameraId == cameraId } ?: return
        val data = Data(
            cameraList, sensor, sizes.map { ParcelableSize(it.width, it.height) },
            resolutionIndex ?: (sizes.size - 1), currentZoomRatio, minZoom, maxZoom,
            hasFlash, maxFlashLevel, quality, flash, flashLevel, sensorOrientation,
            exposureMin, exposureMax, exposureStep, exposureCompensation,
            availableWhiteBalanceModes, whiteBalanceMode,
            availableFocusModes, focusMode,
            availableSceneModes, sceneMode,
            availableEffectModes, effectMode
        )
        onDataUpdated?.invoke(data)
    }

    fun updateViewQuick(dq: DataQuick) {
        if (isShuttingDown) return
        onQuickDataUpdated?.invoke(dq)
    }

    fun initializeCamera() { restart(false) }
    fun destroy() { isShuttingDown = true; cameraScope.launch { stopRunning(); cameraThread.quitSafely() } }

    data class ParcelableSize(val width: Int, val height: Int) {
        override fun toString() = "$width x $height"
        fun toMap(): Map<String, Any> = mapOf("width" to width, "height" to height)
    }

    data class Data(
        val sensors: List<Selector.SensorDesc>,
        val sensorSelected: Selector.SensorDesc,
        val resolutions: List<ParcelableSize>,
        val resolutionSelected: Int,
        val currentZoom: Float,
        val minZoom: Float,
        val maxZoom: Float,
        val hasFlash: Boolean,
        val maxFlashLevel: Int,
        val quality: Int,
        val flashState: Boolean,
        val flashLevel: Int,
        val sensorOrientation: Int,
        val exposureMin: Int = 0,
        val exposureMax: Int = 0,
        val exposureStep: Float = 1.0f,
        val exposureCompensation: Int = 0,
        val availableWhiteBalanceModes: IntArray = intArrayOf(),
        val whiteBalanceMode: Int = 1,
        val availableFocusModes: IntArray = intArrayOf(),
        val focusMode: Int = 1,
        val availableSceneModes: IntArray = intArrayOf(),
        val sceneMode: Int = 0,
        val availableEffectModes: IntArray = intArrayOf(),
        val effectMode: Int = 0
    ) {
        fun toMap() = mapOf(
            "sensors" to sensors.map { it.toMap() },
            "sensorSelected" to sensorSelected.toMap(),
            "resolutions" to resolutions.map { it.toMap() },
            "resolutionSelected" to resolutionSelected,
            "currentZoom" to currentZoom,
            "minZoom" to minZoom,
            "maxZoom" to maxZoom,
            "hasFlash" to hasFlash,
            "maxFlashLevel" to maxFlashLevel,
            "quality" to quality,
            "flashState" to flashState,
            "flashLevel" to flashLevel,
            "sensorOrientation" to sensorOrientation,
            "exposureMin" to exposureMin,
            "exposureMax" to exposureMax,
            "exposureStep" to exposureStep,
            "exposureCompensation" to exposureCompensation,
            "availableWhiteBalanceModes" to availableWhiteBalanceModes.toList(),
            "whiteBalanceMode" to whiteBalanceMode,
            "availableFocusModes" to availableFocusModes.toList(),
            "focusMode" to focusMode,
            "availableSceneModes" to availableSceneModes.toList(),
            "sceneMode" to sceneMode,
            "availableEffectModes" to availableEffectModes.toList(),
            "effectMode" to effectMode
        )
    }

    data class DataQuick(val ms: Int, val rateKbs: Int) {
        fun toMap() = mapOf("ms" to ms, "rateKbs" to rateKbs)
    }
}
