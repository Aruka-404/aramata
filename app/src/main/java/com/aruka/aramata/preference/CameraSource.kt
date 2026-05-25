package com.aruka.aramata.preference

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import com.google.android.gms.common.images.Size
import com.aruka.aramata.core.FaceDetectionCore
import com.aruka.aramata.core.EyeTrackingCore
import com.aruka.aramata.core.Utils
import com.aruka.aramata.normalizer.DeviceConfig
import kotlinx.coroutines.*
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * CameraSource.kt - VERSION 1.0 (Low-End Optimization)
 */
@RequiresApi(Build.VERSION_CODES.R)
class CameraSource(
    private var context: Context?,
    private val graphicOverlay: UnifiedGraphicsOverlay
) {

    // ============================================================================================
    // CAMERA2 API COMPONENTS
    // ============================================================================================

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewRequest: CaptureRequest? = null
    private var imageReader: ImageReader? = null
    private var backgroundHandler: Handler? = null
    private var backgroundThread: HandlerThread? = null
    private val cameraOpenCloseLock = Semaphore(1)
    private var sensorOrientation = 0

    // ============================================================================================
    // NEW ENHANCEMENT COMPONENTS
    // ============================================================================================

    // The sharpener for Digital Zoom
    private val zoomEnhancer = ZoomEnhancementProcessor()

    // Face-aware pre-processing that stabilizes brightness before ML Kit and TFLite.
    private val lumaStabilizer = FaceAwareLumaStabilizer()

    // ============================================================================================
    // MEMORY OPTIMIZATION BUFFERS (ZERO-ALLOCATION)
    // ============================================================================================
    private var cachedNv21Buffer: ByteArray? = null
    private var cachedYBuffer: ByteArray? = null
    private var cachedProcessingBuffer: ByteBuffer? = null
    private var cachedUvRowBufferU: ByteArray? = null
    private var cachedUvRowBufferV: ByteArray? = null

    // ============================================================================================
    // FACE DETECTION & AUTO ZOOM STATE
    // ============================================================================================

    interface FaceDetectionCallback {
        fun onFacesDetected(
            faces: List<FaceDetectionCore.DetectedFace>,
            primaryFace: FaceDetectionCore.DetectedFace?,
            timestamp: Long
        )
        fun onFaceDetectionFailed(error: String)
    }

    data class FaceDetectionResult(
        val faces: List<FaceDetectionCore.DetectedFace>,
        val primaryFace: FaceDetectionCore.DetectedFace?,
        val timestamp: Long
    )

    @Volatile
    private var lastFaceDetectionResult: FaceDetectionResult? = null

    @Volatile
    private var lastFaceDetectionTime = 0L

    private var faceDetectionCallback: FaceDetectionCallback? = null

    // Auto Zoom Logic
    private var autoZoomOptimizer: ImprovedAutoZoomOptimizer? = null
    private var maxZoomRatio = 1.0f
    private var currentZoomRatio = 1.0f

    // ============================================================================================
    // FRAME PROCESSING METRICS
    // ============================================================================================

    private var targetFrameIntervalMs = 40L // ~25 FPS Cap to save CPU
    private var lastFrameProcessedTime = 0L
    private var frameDropCount = 0
    private var totalFramesReceived = 0
    private var totalFramesProcessed = 0

    // ============================================================================================
    // CAMERA CONFIGURATION
    // ============================================================================================

    var cameraFacing: Int = CAMERA_FACING_BACK
        private set
    var previewSize: Size? = null
        private set
    private var surfaceTexture: SurfaceTexture? = null
    private var surfaceHolder: SurfaceHolder? = null
    private var usingSurfaceTexture = false

    @Volatile
    private var isShutdown = false

    // ============================================================================================
    // THREADING & PROCESSING
    // ============================================================================================

    private var processingJob: Job? = null
    private val processingScope = CoroutineScope(
        Dispatchers.Default + SupervisorJob() + CoroutineName("CameraProcessing")
    )
    private val processingRunnable: FrameProcessingRunnable = FrameProcessingRunnable()
    private val processorLock = Any()
    private var eyeTrackingCore: EyeTrackingCore? = null

    private var cameraRetryCount = 0
    private var isRecoveringFromError = false

    // ============================================================================================
    // DEBUG / PREVIEW UTILS
    // ============================================================================================

    interface EnhancedPreviewCallback {
        fun onEnhancedFrame(yData: ByteArray, width: Int, height: Int)
    }

    @Volatile
    private var enhancedPreviewCallback: EnhancedPreviewCallback? = null
    private var isEnhancedPreviewEnabled = false
    private var lastEnhancedFrameTime = 0L
    private val enhancedPreviewInterval = 100L

    // ============================================================================================
    // INITIALIZATION
    // ============================================================================================

    init {
        graphicOverlay.clear()
        withContext { ctx ->
            if (DeviceConfig.USE_CUSTOM_DEVICE) {
                DeviceConfig.initializeDeviceConfig(ctx)
            }
        }
        initializeComponents()
    }

    private fun initializeComponents() {
        try {
            AutoZoomConfig.resetToOptimalSettings()
            withContext {
                AutoZoomConfig.ENABLE_AUTO_ZOOM = PreferenceUtils.FeatureFlags.AUTO_ZOOM_ENABLED
                Log.d(TAG, "CameraSource initialized - Auto Zoom: ${AutoZoomConfig.ENABLE_AUTO_ZOOM}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing components: ${e.message}")
        }
    }

    // ============================================================================================
    // CORE: LIGHTWEIGHT FRAME PROCESSING
    // ============================================================================================

    private fun processImageLightweight(image: Image) {
        val currentTime = System.currentTimeMillis()
        totalFramesReceived++

        // Frame Throttling
        if (currentTime - lastFrameProcessedTime < targetFrameIntervalMs) {
            frameDropCount++
            safeCloseImage(image)
            return
        }

        lastFrameProcessedTime = currentTime

        try {
            // 1. Convert YUV to NV21. We will adjust only the Y plane so ML Kit and
            // the TFLite eye crop both receive the same stabilized luminance stream.
            cachedNv21Buffer = convertYUV420ToNV21(image, cachedNv21Buffer)
            val nv21Buffer = cachedNv21Buffer ?: return
            val ySize = image.width * image.height

            if (cachedYBuffer == null || cachedYBuffer!!.size != ySize) {
                cachedYBuffer = ByteArray(ySize)
            }

            System.arraycopy(nv21Buffer, 0, cachedYBuffer!!, 0, ySize)

            val recentFaceResult = lastFaceDetectionResult
            val faceAgeMs = recentFaceResult?.let { currentTime - it.timestamp } ?: Long.MAX_VALUE
            val primaryFace = recentFaceResult?.primaryFace?.takeIf { faceAgeMs <= 450L }

            lumaStabilizer.stabilize(
                yPlane = cachedYBuffer!!,
                width = image.width,
                height = image.height,
                analysisRotation = getCurrentFrameRotation(),
                primaryFace = primaryFace,
                faceAgeMs = faceAgeMs
            )

            val processedY = if (AutoZoomConfig.ENABLE_DIGITAL_SHARPENING && currentZoomRatio > 1.2f) {
                zoomEnhancer.sharpen(
                    cachedYBuffer!!,
                    image.width,
                    image.height,
                    currentZoomRatio
                )
            } else {
                cachedYBuffer!!
            }

            System.arraycopy(processedY, 0, nv21Buffer, 0, ySize)
            val processingFrame = ByteBuffer.wrap(nv21Buffer)

            // 3. Y-FRAME PREVIEW (THIS IS THE FEATURE YOU WANTED TO KEEP)
            // It now shows the same stabilized Y plane that ML Kit is using.
            if (isEnhancedPreviewEnabled &&
                enhancedPreviewCallback != null &&
                currentTime - lastEnhancedFrameTime >= enhancedPreviewInterval) {
                val previewY = ByteArray(ySize)
                System.arraycopy(processedY, 0, previewY, 0, ySize)
                enhancedPreviewCallback?.onEnhancedFrame(previewY, image.width, image.height)
                lastEnhancedFrameTime = currentTime
            }

            // 4. Send to ML Kit / EyeTrackingProcessor
            processingRunnable.setNextFrame(processingFrame, image.width, image.height)
            totalFramesProcessed++

        } catch (e: Exception) {
            Log.e(TAG, "Error in image processing: ${e.message}")
        } finally {
            safeCloseImage(image)
        }
    }

    /**
     * [NEW] Updates the Hardware Auto-Exposure (AE) region to target the face.
     * This fixes "Window Backlighting" by forcing the camera to expose for the skin, not the background.
     */
    private fun updateMeteringArea(face: FaceDetectionCore.DetectedFace?) {
        if (cameraDevice == null || captureSession == null || previewRequestBuilder == null || previewSize == null) return

        try {
            // 1. Get the Active Array Size (The full sensor coordinate space)
            val characteristics = getCameraCharacteristics() ?: return
            val sensorRect = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

            // 2. Define the Metering Rectangle
            val meteringRect = if (face != null) {
                // A: If face detected, focus exposure on the face box
                val faceRect = face.boundingBox.toRect()

                // Calculate scaling factors (Preview Size -> Sensor Size)
                val scaleX = sensorRect.width().toFloat() / previewSize!!.width
                val scaleY = sensorRect.height().toFloat() / previewSize!!.height

                // Map coordinates
                val l = (faceRect.left * scaleX).toInt()
                val t = (faceRect.top * scaleY).toInt()
                val r = (faceRect.right * scaleX).toInt()
                val b = (faceRect.bottom * scaleY).toInt()

                // Weight: 1000 (Maximum priority for the face)
                MeteringRectangle(
                    l.coerceIn(0, sensorRect.width()),
                    t.coerceIn(0, sensorRect.height()),
                    r.coerceIn(0, sensorRect.width()),
                    b.coerceIn(0, sensorRect.height()),
                    1000
                )
            } else {
                // B: No face? Expose for the center of the screen (Standard behavior)
                val halfW = sensorRect.width() / 2
                val halfH = sensorRect.height() / 2
                val size = sensorRect.width() / 4 // Meter the center 25%
                MeteringRectangle(
                    (halfW - size).coerceIn(0, sensorRect.width()),
                    (halfH - size).coerceIn(0, sensorRect.height()),
                    (halfW + size).coerceIn(0, sensorRect.width()),
                    (halfH + size).coerceIn(0, sensorRect.height()),
                    1000
                )
            }

            // 3. Apply to Request Builder
            // CONTROL_AE_REGIONS: Auto-Exposure (The most important one)
            previewRequestBuilder!!.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))

            // Optional: Also focus (AF) on the face if supported
            previewRequestBuilder!!.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))

            // 4. Update the Session (Non-blocking)
            // We use setRepeatingRequest to make this the new standard for the video stream
            captureSession!!.setRepeatingRequest(previewRequestBuilder!!.build(), null, backgroundHandler)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to update metering area: ${e.message}")
        }
    }

    // ============================================================================================
    // AUTO ZOOM UPDATE LOGIC
    // ============================================================================================

    private fun updateAutoZoom(currentTime: Long) {
        if (!AutoZoomConfig.ENABLE_AUTO_ZOOM) return
        if (previewRequestBuilder == null || captureSession == null) return

        val faceResult = lastFaceDetectionResult ?: return

        // Don't use data older than 200ms for zooming
        val age = currentTime - faceResult.timestamp
        if (age > 200L) return

        val requestBuilder = previewRequestBuilder!!
        try {
            if (autoZoomOptimizer != null) {
                val oldZoom = currentZoomRatio

                val newZoom = autoZoomOptimizer!!.calculateOptimalZoom(
                    faceResult,
                    previewSize?.width ?: 1920,
                    previewSize?.height ?: 1080
                )

                // Only apply if change is significant (Threshold reduces motor/digital jitter)
                if (abs(newZoom - oldZoom) > AutoZoomConfig.MIN_ZOOM_CHANGE_THRESHOLD) {
                    applyZoom(requestBuilder, newZoom)
                    val newRequest = requestBuilder.build()
                    captureSession!!.setRepeatingRequest(newRequest, null, backgroundHandler)
                    previewRequest = newRequest
                    currentZoomRatio = newZoom
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in auto zoom update: ${e.message}")
        }
    }

    private fun applyZoom(requestBuilder: CaptureRequest.Builder, newZoomRatio: Float) {
        try {
            val cropRegion = calculateCropRegion(newZoomRatio)
            requestBuilder.set(CaptureRequest.SCALER_CROP_REGION, cropRegion)
        } catch (e: Exception) {
            Log.e(TAG, "Error applying zoom: ${e.message}")
        }
    }

    private fun calculateCropRegion(zoomRatio: Float): Rect {
        val characteristics = getCameraCharacteristics()
        val sensorRect = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: Rect(0, 0, 1920, 1080)

        val cropWidth = (sensorRect.width() / zoomRatio).toInt()
        val cropHeight = (sensorRect.height() / zoomRatio).toInt()
        val cropX = (sensorRect.width() - cropWidth) / 2
        val cropY = (sensorRect.height() - cropHeight) / 2

        return Rect(cropX, cropY, cropX + cropWidth, cropY + cropHeight)
    }

    // ============================================================================================
    // FACE DETECTION BRIDGE
    // ============================================================================================

    fun setFaceDetectionCallback(callback: FaceDetectionCallback?) {
        this.faceDetectionCallback = callback
    }

    /**
     * Called by EyeTrackingProcessor when a face is found.
     * Stores result so the next frame can use it for Enhancement.
     * Triggers AutoZoom update.
     */
    fun onFaceDetectionResult(
        faces: List<FaceDetectionCore.DetectedFace>,
        primaryFace: FaceDetectionCore.DetectedFace?,
        timestamp: Long
    ) {
        // Add this line:
        updateMeteringArea(primaryFace)
        
        lastFaceDetectionResult = FaceDetectionResult(faces, primaryFace, timestamp)
        lastFaceDetectionTime = timestamp
        updateAutoZoom(System.currentTimeMillis())
        faceDetectionCallback?.onFacesDetected(faces, primaryFace, timestamp)
    }

    // ============================================================================================
    // HELPER FUNCTIONS
    // ============================================================================================

    private fun safeCloseImage(image: Image?) {
        if (image != null) {
            try {
                image.close()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to close image: ${e.message}")
            }
        }
    }

    private fun getCurrentFrameRotation(): Int {
        return try {
            val displayManager = withContext { ctx -> ctx.getSystemService(DisplayManager::class.java) }
            val displayRotation = when (displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation) {
                Surface.ROTATION_0 -> 0
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            if (cameraFacing == CAMERA_FACING_FRONT) {
                (sensorOrientation + displayRotation) % 360
            } else {
                (sensorOrientation - displayRotation + 360) % 360
            }
        } catch (e: Exception) {
            0
        }
    }

    private fun convertYUV420ToNV21(image: Image, reuseBuffer: ByteArray?): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 4
        val totalSize = ySize + uvSize * 2

        // 1. Siapkan Buffer (Zero-Allocation tetap dipertahankan)
        val nv21 = if (reuseBuffer != null && reuseBuffer.size == totalSize) {
            reuseBuffer
        } else {
            ByteArray(totalSize)
        }

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        // 2. Salin Y Channel (Luminance)
        // Jika stride cocok, salin sekaligus (Sangat Cepat!)
        if (yPlane.rowStride == width) {
            yBuffer.get(nv21, 0, ySize)
        } else {
            // Jika tidak, salin per baris (Masih lebih cepat dari per pixel)
            for (row in 0 until height) {
                yBuffer.position(row * yPlane.rowStride)
                yBuffer.get(nv21, row * width, width)
            }
        }

        // 3. Salin UV Channel (Chrominance) dengan Optimasi Bulk
        // Kita baca satu baris penuh ke array sementara, baru kita proses di memori Java
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride
        val uvWidth = width / 2
        val uvHeight = height / 2
        var pos = ySize

        if (cachedUvRowBufferU == null || cachedUvRowBufferU!!.size < uvRowStride) {
            cachedUvRowBufferU = ByteArray(uvRowStride)
        }
        if (cachedUvRowBufferV == null || cachedUvRowBufferV!!.size < uvRowStride) {
            cachedUvRowBufferV = ByteArray(uvRowStride)
        }
        val rowBufferU = cachedUvRowBufferU!!
        val rowBufferV = cachedUvRowBufferV!!

        for (row in 0 until uvHeight) {
            // Bulk Copy satu baris dari Native Buffer ke Java Array
            uBuffer.position(row * uvRowStride)
            vBuffer.position(row * uvRowStride)

            // Ambil data sebanyak rowStride
            val bytesToRead = minOf(uvRowStride, uBuffer.remaining())
            uBuffer.get(rowBufferU, 0, bytesToRead)
            vBuffer.get(rowBufferV, 0, bytesToRead)

            // Interleaving (V, U, V, U...) dilakukan di dalam Java Array (Cepat)
            for (col in 0 until uvWidth) {
                val bufferIndex = col * uvPixelStride
                nv21[pos++] = rowBufferV[bufferIndex] // V
                nv21[pos++] = rowBufferU[bufferIndex] // U
            }
        }

        return nv21
    }

    // ============================================================================================
    // CAMERA LIFECYCLE MANAGEMENT
    // ============================================================================================

    @RequiresPermission(Manifest.permission.CAMERA)
    @Synchronized
    @Throws(IOException::class)
    fun start(): CameraSource {
        if (!validateCameraAccess()) throw SecurityException("Camera access validation failed")
        if (cameraDevice != null) return this
        totalFramesReceived = 0
        totalFramesProcessed = 0
        frameDropCount = 0
        lumaStabilizer.reset()
        autoZoomOptimizer?.reset()
        startBackgroundThread()
        surfaceTexture = SurfaceTexture(DUMMY_TEXTURE_NAME)
        surfaceTexture?.setDefaultBufferSize(640, 480)
        usingSurfaceTexture = true
        openCamera()
        processingJob = processingScope.launch {
            processingRunnable.setActive(true)
            processingRunnable.run()
        }
        return this
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Synchronized
    @Throws(IOException::class)
    fun start(surfaceHolder: SurfaceHolder?): CameraSource {
        if (!validateCameraAccess()) throw SecurityException("Camera access validation failed")
        if (cameraDevice != null) return this
        this.surfaceHolder = surfaceHolder
        usingSurfaceTexture = false
        totalFramesReceived = 0
        totalFramesProcessed = 0
        frameDropCount = 0
        lumaStabilizer.reset()
        autoZoomOptimizer?.reset()
        startBackgroundThread()
        openCamera()
        processingJob = processingScope.launch {
            processingRunnable.setActive(true)
            processingRunnable.run()
        }
        return this
    }

    @Synchronized
    fun stop() {
        isShutdown = true
        processingRunnable.setActive(false)
        processingJob?.cancel()
        runBlocking {
            try {
                withTimeout(2000) { processingJob?.join() }
            } catch (e: Exception) {
                Log.e(TAG, "Error joining processing job: ${e.message}")
            }
        }
        processingJob = null
        closeCamera()
        stopBackgroundThread()
        totalFramesReceived = 0
        totalFramesProcessed = 0
        frameDropCount = 0
        cameraRetryCount = 0
        isRecoveringFromError = false
        lastFaceDetectionResult = null
        lumaStabilizer.reset()
        autoZoomOptimizer?.reset()
    }

    fun release() {
        synchronized(processorLock) {
            isShutdown = true
            stop()
            processingRunnable.release()
            if (eyeTrackingCore != null) {
                eyeTrackingCore!!.stop()
                eyeTrackingCore = null
            }
            surfaceTexture?.release()
            surfaceTexture = null
            processingScope.cancel()
            faceDetectionCallback = null
            context = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!validateCameraAccess()) throw SecurityException("Camera access validation failed")
        val manager = withContext { ctx -> ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager }
            ?: throw IOException("Unable to get CameraManager")
        try {
            if (!cameraOpenCloseLock.tryAcquire(2000, TimeUnit.MILLISECONDS)) {
                throw IOException("Time out waiting to lock camera opening")
            }
            val cameraId = getIdForRequestedCamera(manager, cameraFacing)
                ?: throw IOException("Could not find requested camera")
            val characteristics = manager.getCameraCharacteristics(cameraId)
            setupImageReader(characteristics)
            setupBasicCameraParameters(characteristics)
            manager.openCamera(cameraId, createCameraStateCallback(), backgroundHandler)
        } catch (e: Exception) {
            Log.e(TAG, "Exception accessing camera", e)
            throw IOException("Exception accessing camera", e)
        }
    }

    private fun setupImageReader(characteristics: CameraCharacteristics) {
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IOException("Cannot get available preview/video sizes")
        val displaySize = chooseOptimalSize(map.getOutputSizes(SurfaceTexture::class.java))
        val imageFormat = ImageFormat.YUV_420_888
        imageReader = ImageReader.newInstance(displaySize.width, displaySize.height, imageFormat, 3)
        imageReader?.setOnImageAvailableListener({ reader ->
            if (!isShutdown) {
                val image = reader.acquireLatestImage()
                if (image != null) processImageLightweight(image)
            }
        }, backgroundHandler)
        previewSize = Size(displaySize.width, displaySize.height)
        if (usingSurfaceTexture) surfaceTexture?.setDefaultBufferSize(displaySize.width, displaySize.height)
    }

    private fun setupBasicCameraParameters(characteristics: CameraCharacteristics) {
        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        maxZoomRatio = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
        autoZoomOptimizer = ImprovedAutoZoomOptimizer(maxZoomRatio)
    }

    private fun createCameraStateCallback() = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraOpenCloseLock.release()
            cameraDevice = camera
            cameraRetryCount = 0
            isRecoveringFromError = false
            createCameraPreviewSession()
        }
        override fun onDisconnected(camera: CameraDevice) {
            cameraOpenCloseLock.release()
            camera.close()
            cameraDevice = null
        }
        override fun onError(camera: CameraDevice, error: Int) {
            cameraOpenCloseLock.release()
            camera.close()
            cameraDevice = null
            if (shouldRetryAfterError(error) && cameraRetryCount < CameraConfigOptimized.MAX_CAMERA_RETRIES) {
                scheduleRetry()
            }
        }
    }

    private fun createCameraPreviewSession() {
        if (!validateCameraAccess() || cameraDevice == null) return
        try {
            val surfaces = mutableListOf<Surface>()
            val previewSurface: Surface = if (usingSurfaceTexture) Surface(surfaceTexture) else surfaceHolder!!.surface
            surfaces.add(previewSurface)
            surfaces.add(imageReader!!.surface)
            previewRequestBuilder = cameraDevice!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            previewRequestBuilder!!.addTarget(previewSurface)
            previewRequestBuilder!!.addTarget(imageReader!!.surface)

            val characteristics = getCameraCharacteristics()
            if (characteristics != null) {
                val maxFaces = characteristics.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0
                if (maxFaces > 0) previewRequestBuilder!!.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL)
            }
            previewRequestBuilder!!.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            previewRequestBuilder!!.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            previewRequestBuilder!!.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

            val executor = withContext { ctx -> ContextCompat.getMainExecutor(ctx) } ?: return
            val sessionConfiguration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                surfaces.map(::OutputConfiguration),
                executor,
                createSessionStateCallback()
            )
            cameraDevice!!.createCaptureSession(sessionConfiguration)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create camera preview session", e)
        }
    }

    private fun createSessionStateCallback() = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            if (cameraDevice == null || isShutdown) return
            captureSession = session
            try {
                previewRequest = previewRequestBuilder!!.build()
                captureSession!!.setRepeatingRequest(previewRequest!!, null, backgroundHandler)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start camera preview", e)
            }
        }
        override fun onConfigureFailed(session: CameraCaptureSession) { }
    }

    private fun shouldRetryAfterError(error: Int): Boolean {
        return error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE || error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE || error == CameraDevice.StateCallback.ERROR_CAMERA_DEVICE
    }

    private fun scheduleRetry() {
        if (isShutdown || !validateCameraAccess()) return
        cameraRetryCount++
        isRecoveringFromError = true
        backgroundHandler?.postDelayed({
            if (!isShutdown && validateCameraAccess() && isRecoveringFromError) {
                try {
                    closeCamera()
                    openCamera()
                } catch (e: Exception) { }
            }
        }, CameraConfigOptimized.CAMERA_RETRY_DELAY_MS * cameraRetryCount)
    }

    private fun closeCamera() {
        try {
            cameraOpenCloseLock.acquire()
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            imageReader?.close()
            imageReader = null
        } catch (e: Exception) {
            Log.e(TAG, "Error closing camera", e)
        } finally {
            cameraOpenCloseLock.release()
        }
    }

    private fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("CameraBackground").apply {
            start()
            backgroundHandler = Handler(looper)
        }
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join(3000)
        } catch (e: Exception) {
            Log.e(TAG, "Exception stopping background thread", e)
        } finally {
            backgroundThread = null
            backgroundHandler = null
        }
    }

    private inner class FrameProcessingRunnable : Runnable {
        private val lock = Object()
        private var active = true
        private var pendingFrameData: ByteBuffer? = null
        private var pendingWidth = 0
        private var pendingHeight = 0

        fun release() {
            synchronized(lock) {
                active = false
                pendingFrameData = null
                lock.notifyAll()
            }
        }

        fun setActive(active: Boolean) {
            synchronized(lock) {
                this.active = active
                lock.notifyAll()
            }
        }

        fun setNextFrame(data: ByteBuffer, width: Int, height: Int) {
            synchronized(lock) {
                if (active && !isShutdown) {
                    pendingFrameData = data
                    pendingWidth = width
                    pendingHeight = height
                    lock.notifyAll()
                }
            }
        }

        override fun run() {
            var data: ByteBuffer?
            var width: Int
            var height: Int
            while (true) {
                synchronized(lock) {
                    while (active && pendingFrameData == null && !isShutdown) {
                        try { lock.wait(1000) } catch (e: InterruptedException) { return }
                    }
                    if (!active || isShutdown) return
                    data = pendingFrameData
                    width = pendingWidth
                    height = pendingHeight
                    pendingFrameData = null
                }
                try {
                    synchronized(processorLock) {
                        if (eyeTrackingCore != null && !isShutdown) {
                            eyeTrackingCore!!.processByteBuffer(
                                data,
                                Utils.ImageProcessingUtils.FrameMetadata.Builder()
                                    .setWidth(width)
                                    .setHeight(height)
                                    .setRotation(getAdjustedRotation())
                                    .build(),
                                graphicOverlay
                            )
                        }
                    }
                } catch (t: Exception) {
                    Log.e(TAG, "Exception in frame processor", t)
                }
            }
        }

        private fun getAdjustedRotation(): Int {
            return getCurrentFrameRotation()
        }
    }

    private fun getCameraCharacteristics(): CameraCharacteristics? {
        return try {
            val manager = withContext { ctx -> ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager } ?: return null
            val cameraId = getIdForRequestedCamera(manager, cameraFacing) ?: return null
            manager.getCameraCharacteristics(cameraId)
        } catch (e: Exception) { null }
    }

    private fun chooseOptimalSize(choices: Array<android.util.Size>): android.util.Size {
        if (choices.isEmpty()) return android.util.Size(DEFAULT_REQUESTED_CAMERA_PREVIEW_WIDTH, DEFAULT_REQUESTED_CAMERA_PREVIEW_HEIGHT)
        val desiredWidth = DEFAULT_REQUESTED_CAMERA_PREVIEW_WIDTH
        val desiredHeight = DEFAULT_REQUESTED_CAMERA_PREVIEW_HEIGHT
        return choices.minByOrNull { abs((it.width - desiredWidth).toDouble()) + abs((it.height - desiredHeight).toDouble()) } ?: choices[0]
    }

    private fun getIdForRequestedCamera(manager: CameraManager, facing: Int): String? {
        try {
            for (cameraId in manager.cameraIdList) {
                val characteristics = manager.getCameraCharacteristics(cameraId)
                val cameraFacing = characteristics.get(CameraCharacteristics.LENS_FACING)
                if ((facing == CAMERA_FACING_FRONT && cameraFacing == CameraCharacteristics.LENS_FACING_FRONT) ||
                    (facing == CAMERA_FACING_BACK && cameraFacing == CameraCharacteristics.LENS_FACING_BACK)) {
                    return cameraId
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting camera ID", e)
        }
        return null
    }

    private inline fun <T> withContext(action: (Context) -> T): T? = context?.let(action)

    private fun validateCameraAccess(): Boolean {
        if (context == null || isShutdown) return false
        return ContextCompat.checkSelfPermission(context!!, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    fun setEyeTrackingProcessor(processor: EyeTrackingCore?) {
        synchronized(processorLock) {
            if (eyeTrackingCore != null) eyeTrackingCore!!.stop()
            eyeTrackingCore = processor
            processor?.setCameraSource(this)
        }
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Synchronized
    fun setFacing(facing: Int) {
        if (this.cameraFacing == facing) return
        this.cameraFacing = facing
        if (cameraDevice != null && validateCameraAccess()) {
            stop()
            if (usingSurfaceTexture) start() else start(surfaceHolder)
        }
    }

    fun setEnhancedPreviewCallback(callback: EnhancedPreviewCallback?) { this.enhancedPreviewCallback = callback }
    fun setEnhancedPreviewEnabled(enabled: Boolean) { isEnhancedPreviewEnabled = enabled }

    companion object {
        const val CAMERA_FACING_BACK = 0
        const val CAMERA_FACING_FRONT = 1
        private const val TAG = "ARAMATA_CameraSource"
        private const val DUMMY_TEXTURE_NAME = 100
        const val DEFAULT_REQUESTED_CAMERA_PREVIEW_WIDTH = 480
        const val DEFAULT_REQUESTED_CAMERA_PREVIEW_HEIGHT = 360
    }
    fun getAutoZoomStats(): String {
        return autoZoomOptimizer?.getDebugInfo() ?: "Disabled"
    }

    fun getLightingDebugInfo(): String {
        return lumaStabilizer.getDebugInfo()
    }

    fun getCurrentZoom(): Float {
        return currentZoomRatio
    }
}
