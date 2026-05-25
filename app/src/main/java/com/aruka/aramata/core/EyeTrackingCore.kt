package com.aruka.aramata.core


import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.util.Log
import androidx.annotation.GuardedBy
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskExecutors


import com.aruka.aramata.preference.UnifiedGraphicsOverlay
import com.aruka.aramata.preference.CameraSource


import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import org.tensorflow.lite.gpu.CompatibilityList


import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.HashMap
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import android.os.Handler
import android.os.Looper
import com.aruka.aramata.core.EyeGestureDetector.AdaptiveWinkDetector
import com.aruka.aramata.core.FaceDetectionCore.calculateFaceDistance
import com.aruka.aramata.core.FaceDetectionCore.getContour
import com.aruka.aramata.core.GazeDataManager.updateGazePoint
import com.aruka.aramata.core.Utils.FaceProcessingUtils.createEyeTensorsInParallel
import com.aruka.aramata.core.Utils.FaceProcessingUtils.createFaceTensor
import com.aruka.aramata.core.Utils.FaceProcessingUtils.cropEyeRegions
import com.aruka.aramata.core.Utils.FaceProcessingUtils.estimateEyeDistance
import com.aruka.aramata.core.Utils.FaceProcessingUtils.fillEyeCornerTensors
import com.aruka.aramata.core.Utils.FaceProcessingUtils.implementEyeGrids
import com.aruka.aramata.core.Utils.FaceProcessingUtils.implementFaceGrid
import com.aruka.aramata.core.Utils.FaceProcessingUtils.performMemoryCleanup
import com.aruka.aramata.core.Utils.FaceProcessingUtils.safeRecycleBitmaps
import com.aruka.aramata.normalizer.DeviceConfig
import com.aruka.aramata.preference.CameraConfigOptimized.calculateAverageBrightness
import com.aruka.aramata.preference.ExecutorMaster
import com.aruka.aramata.preference.ScopedExecutor
import com.aruka.aramata.preference.ShadowBalancer
import kotlin.math.abs

class EyeTrackingCore(
    val context: Context,
    private val detectionConfig: FaceDetectionCore.DetectionConfig,
    private var cameraSource: CameraSource? = null
) {
    private data class FaceValidationData(
        val eyeContours: Pair<List<PointF>, List<PointF>>,
        val eyeRegions: Utils.FaceProcessingUtils.EyeRegions,
        val transformedRegions: Utils.FaceProcessingUtils.EyeRegions
    )

    data class CanonicalFrameState(
        val zoom: Float,
        val gimbalOffsetX: Float,
        val gimbalOffsetY: Float,
        val centerShiftX: Float,
        val centerShiftY: Float,
        val gammaLeft: Float,
        val gammaRight: Float
    )

    data class FramePerformanceData(
        val frameNumber: Long,
        val totalTime: Long,
        val faceDetectionTime: Long,
        val preprocessingTime: Long,
        val inferenceTime: Long,
        val uiUpdateTime: Long,
        val memoryUsage: Long,
        val queueDepth: Int
    )

    var numRuns = 0 ; var totalRunMs: Long = 0 ; private val fpsTimer = Timer()
    private var frameReceiveTime: Long = 0L ; private var slowFramesCount: Long = 0L
    private var faceDetectionStartTime: Long = 0L ; private var preprocessingStartTime: Long = 0L
    private var inferenceStartTime: Long = 0L ; private var uiUpdateStartTime: Long = 0L
    private var framesTotalCount: Long = 0L ; private var framesDroppedCount: Long = 0L
    private val performanceHistory = mutableListOf<FramePerformanceData>()
    private var maxRunMs: Long = 0 ; private var minRunMs = Long.MAX_VALUE
    private val maxInferenceHistory = 10 ; private var inferenceTimeHistory = mutableListOf<Long>()
    private var totalInferenceCount: Long = 0L ; private var totalInferenceTimeMs: Long = 0L

    @Volatile private var frameProcessedInOneSecondInterval = 0
    @Volatile var framesPerSecond = 0
        private set
    @Volatile private var lastFrameProcessingTimeMs: Long = 0L
    @Volatile private var lastFaceDetectionTimeMs: Long = 0L
    @Volatile private var lastPreprocessingTimeMs: Long = 0L
    @Volatile private var lastInferenceTimeMs: Long = 0L
    @Volatile private var lastUIUpdateTimeMs: Long = 0L
    @Volatile var isShutdown = false
        private set
    @Volatile private var lastGimbalState: GimbalDebugState? = null
    @Volatile private var averageInferenceTimeMs: Long = 0L
    @Volatile private var minInferenceTimeMs: Long = Long.MAX_VALUE
    @Volatile private var maxInferenceTimeMs: Long = 0L
    @Volatile var currentFaceDistanceCM: Float = 60f
        private set
    @Volatile private var compensationFaceDistanceCM: Float = 60f
    @Volatile private var targetFaceDistanceCM: Float = 60f
    @Volatile var currentFaceRatio: Float = 1.0f
        private set

    @Volatile private var lastFacePitch: Float = 0f
    @Volatile private var lastFaceYaw: Float = 0f
    @Volatile private var lastFaceRoll: Float = 0f
    @Volatile private var lastFaceArea: Float = 0f
    @Volatile var leftFaceBrightness: Int = 0
        private set
    @Volatile var rightFaceBrightness: Int = 0
        private set
    @Volatile private var lastCanonicalState: CanonicalFrameState? = null
    @Volatile private var lastValidGazeX: Float = CANVAS_WIDTH / 2f
    @Volatile private var lastValidGazeY: Float = CANVAS_HEIGHT / 2f
    @Volatile private var hasValidCanonicalFrame: Boolean = false
    @Volatile private var latestRawModelGazeX: Float = CANVAS_WIDTH / 2f
    @Volatile private var latestRawModelGazeY: Float = CANVAS_HEIGHT / 2f
    @Volatile private var hasRawModelGazeSample: Boolean = false
    @GuardedBy("this") private var latestImage: ByteBuffer? = null
    @GuardedBy("this") private var latestImageMetaData: Utils.ImageProcessingUtils.FrameMetadata? = null
    @GuardedBy("this") private var processingImage: ByteBuffer? = null
    @GuardedBy("this") private var processingMetaData: Utils.ImageProcessingUtils.FrameMetadata? = null

    private var lastStableEyeRegions: Utils.FaceProcessingUtils.EyeRegions? = null
    private var lastStableFaceBounds: Rect? = null
    private var lastStableEyeTimestampMs: Long = 0L
    private val distanceCompensationMinCm = 60f
    private val distanceCompensationMaxCm = 70f
    private val distanceCompensationDeadZoneCm = 2f
    private val distanceCompensationSmoothing = 0.18f

    val executor = ScopedExecutor(TaskExecutors.MAIN_THREAD)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingInferenceTask: Future<*>? = null
    private val frameCounter = AtomicLong(0)
    private val processedFrameCounter = AtomicLong(0)

    private val usesRelativeEyeCornerTensors = true

    private val detectionPipeline: FaceDetectionCore.FaceDetectionPipeline =
        FaceDetectionCore.createDetector(detectionConfig)

    private val adaptiveWinkDetector = AdaptiveWinkDetector(context)
    private val virtualGimbalforCameraFeed = VirtualGimbalforCameraFeed()

    private var lastFrameTime: Long = 0L
    private var frameSkipCounter = 0 ; private var FRAME_SKIP_INTERVAL = 2
    private var memoryCleanupCounter = 0 ; private val MEMORY_CLEANUP_INTERVAL = 30


    private val inferenceOutputBuffer = ByteBuffer.allocateDirect(2 * FLOAT_BYTES).order(ByteOrder.nativeOrder())
    private val inferenceOutputMap = HashMap<Int, Any>().apply {
        put(0, inferenceOutputBuffer)
    }

    companion object {
        private const val TAG = "EyeTracker"
        const val FLOAT_BYTES = 4
        private val isInterpreterInitialized = AtomicBoolean(false)
        @Volatile
        var tflite: Interpreter? = null
        @Volatile
        private var modelBuffer: ByteBuffer? = null
        @Volatile
        private var gpuDelegate: GpuDelegate? = null
        @Volatile
        var isUsingGpu: Boolean = false
            private set
        @Volatile
        private var _image: Bitmap? = null

        val image: Bitmap? get() = _image
        const val USE_FACE = true ; const val USE_EULER = true;
        const val USE_EYEGRID = false ; const val USE_FACEGRID = false;
        private const val INVERT_MODEL_OUTPUT_Y = false
        const val CANVAS_WIDTH = 729.0f ; const val CANVAS_HEIGHT = 891.0f ;
        const val resolution = 64 ; const val grid_size = 50 ; const val face_grid_size = 25
        private val leftEyePixelBuffer = IntArray(64 * 64)
        private val rightEyePixelBuffer = IntArray(64 * 64)
        private val facePixelBuffer = IntArray(64 * 64)

        private val cachedCornerTensors = Utils.FaceProcessingUtils.EyeCornerTensors(
            ByteBuffer.allocateDirect(2 * FLOAT_BYTES).order(ByteOrder.nativeOrder()),
            ByteBuffer.allocateDirect(2 * FLOAT_BYTES).order(ByteOrder.nativeOrder()),
            ByteBuffer.allocateDirect(2 * FLOAT_BYTES).order(ByteOrder.nativeOrder()),
            ByteBuffer.allocateDirect(2 * FLOAT_BYTES).order(ByteOrder.nativeOrder())
        )

        @Synchronized
        fun loadModelBuffer(context: Context) {
            if (modelBuffer != null) return

            try {
                Log.d(TAG, "LOADING TFLITE MODEL BUFFER")
                val inputStream: InputStream =
                    context.assets.open("custom_models/aramata/aramata_shared_ver9.tflite")
                val model = ByteArray(inputStream.available()); inputStream.read(model);
                val buffer = ByteBuffer.allocateDirect(model.size).order(ByteOrder.nativeOrder())
                buffer.put(model); buffer.rewind();
                modelBuffer = buffer
                Log.d(TAG, "✅ Model buffer loaded successfully")

            } catch (e: Exception) {
                Log.e(TAG, "❌ Failed to load model buffer: ${e.message}", e)
                throw RuntimeException("Failed to load TFLite model buffer", e)
            }
        }

        fun checkGpuDelegateSupport(context: Context, forceTest: Boolean = false): Pair<Boolean, String>
        {
            val sb = StringBuilder()
            sb.append("GPU Support Check:\n")

            try {
                val compatList = CompatibilityList()
                val isCompatible = compatList.isDelegateSupportedOnThisDevice

                if (isCompatible) { sb.append("- Device is in CompatibilityList (Whitelisted)\n")
                } else { sb.append("- Device NOT in CompatibilityList\n")
                    if (!forceTest) { sb.append("- forceTest = false → Stopping early\n")
                        return Pair(false, sb.toString())
                    }
                    sb.append("- forceTest = true → Continuing anyway\n")
                }

                val options = GpuDelegateFactory.Options().apply {
                    setPrecisionLossAllowed(true)
                    setQuantizedModelsAllowed(true)
                    setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_FAST_SINGLE_ANSWER)
                }

                val testDelegate = try { GpuDelegate(options)
                } catch (e: Exception) { sb.append("- GpuDelegate creation failed: ${e.message}\n")
                    return Pair(false, sb.toString())
                }
                try {
                    sb.append("- GpuDelegate created successfully\n")
                    val buffer = modelBuffer ?: run {
                    context.assets.open("custom_models/aramata/aramata_shared_ver9.tflite")
                            .use { it.readBytes() }
                    }.let { bytes -> ByteBuffer.allocateDirect(bytes.size)
                            .order(ByteOrder.nativeOrder())
                            .apply { put(bytes); rewind() }
                    }

                    val interpreterOptions = Interpreter.Options().addDelegate(testDelegate)
                    val interpreter = Interpreter(buffer, interpreterOptions)
                    interpreter.close()

                    sb.append("- Test Interpreter with GPU created successfully\n")

                    testDelegate.close(); return Pair(true, sb.toString())

                } catch (e: Exception) {
                    sb.append("- Interpreter creation with GPU failed: ${e.message}\n")
                    testDelegate.close(); return Pair(false, sb.toString())
                }

            } catch (e: Exception) { sb.append("- General GPU check error: ${e.message}")
                return Pair(false, sb.toString())
            }
        }

        @Synchronized
        fun ensureInterpreterInitialized() {
            if (isInterpreterInitialized.get()) return
            if (modelBuffer == null) throw IllegalStateException("Model buffer not loaded!")

            try {
                modelBuffer!!.rewind(); gpuDelegate?.close()
                gpuDelegate = null

                val optimalThreads = 2
                val cpuOptions = Interpreter.Options().apply { setNumThreads(optimalThreads)
                    setUseXNNPACK(true); setUseNNAPI(false);
                }

                tflite = Interpreter(modelBuffer!!, cpuOptions)
                isUsingGpu = false
                isInterpreterInitialized.set(true)
                Log.d(TAG, "⚡ CPU NATIVE (XNNPACK) INITIALIZED DENGAN $optimalThreads THREADS")

            } catch (e: Exception) {
                Log.e(TAG, "❌ CRITICAL ERROR: Interpreter initialization failed", e)
                isInterpreterInitialized.set(false)
                throw RuntimeException("Failed to initialize TFLite interpreter", e)
            }
        }

        @Synchronized
        fun cleanupTFLite() {
            tflite?.close();tflite = null; gpuDelegate?.close(); gpuDelegate = null;
            isUsingGpu = false; isInterpreterInitialized.set(false); modelBuffer = null
            Log.d(TAG, "TFLite resources cleaned up")
        }

        internal fun normalizeModelOutputY(inferredY: Float): Float {
            if (!INVERT_MODEL_OUTPUT_Y) { return inferredY }; return CANVAS_HEIGHT - inferredY
        }

        fun setImage(bitmap: Bitmap?) {
            if (_image != null && !_image!!.isRecycled) { _image!!.recycle() }
            _image = bitmap
        }
    }

    var leftEyeleft: Float = 0f; var leftEyetop: Float = 0f; var leftEyeright: Float = 0f;
    var leftEyebottom: Float = 0f; var rightEyeleft: Float = 0f; var rightEyetop: Float = 0f;
    var rightEyeright: Float = 0f; var rightEyebottom: Float = 0f;

    data class InferenceInputs(
        val leftEyeTensor: ByteBuffer, val rightEyeTensor: ByteBuffer, val euler: ByteBuffer,
        val facePos: ByteBuffer, val cornerTensors: Utils.FaceProcessingUtils.EyeCornerTensors,
        val faceTensor: ByteBuffer?, val faceGrid: ByteBuffer?,
        val eyeGrids: Pair<ByteBuffer, ByteBuffer>?
    )

    private val reusableEulerBuffer = ByteBuffer.allocateDirect(3 * FLOAT_BYTES).order(ByteOrder.nativeOrder())
    private val reusableFacePosBuffer = ByteBuffer.allocateDirect(2 * FLOAT_BYTES).order(ByteOrder.nativeOrder())
    private var reusableLeftBuffer: ByteBuffer? = null; private var reusableRightBuffer: ByteBuffer? = null
    private var left_buffer: ByteBuffer? = null; private var right_buffer: ByteBuffer? = null
    private var lefteye_grid_buffer: ByteBuffer? = null; private var righteye_grid_buffer: ByteBuffer? = null
    private var right_eye_right_top_buffer: ByteBuffer? = null
    private var left_eye_left_bottom_buffer: ByteBuffer? = null
    private var right_eye_left_bottom_buffer: ByteBuffer? = null
    private var left_eye_right_top_buffer: ByteBuffer? = null
    private var face_input_buffer: ByteBuffer? = null
    private var face_grid_buffer: ByteBuffer? = null
    private var facepos_buffer: ByteBuffer? = null
    private var euler_buffer: ByteBuffer? = null
    private var inputs: Array<Any>? = null
    private var yhatX: Float = 0f; private var yhatY: Float = 0f
    private val matrix: Matrix

    private val cachedFaceBuffer by lazy { ByteBuffer.allocateDirect(resolution * resolution * 1 * FLOAT_BYTES).order(ByteOrder.nativeOrder()) }
    private val cachedFaceGridBuffer by lazy { ByteBuffer.allocateDirect(face_grid_size * face_grid_size * 1 * FLOAT_BYTES).order(ByteOrder.nativeOrder()) }
    private val cachedLeftEyeGridBuffer by lazy { ByteBuffer.allocateDirect(grid_size * grid_size * 1 * FLOAT_BYTES).order(ByteOrder.nativeOrder()) }
    private val cachedRightEyeGridBuffer by lazy { ByteBuffer.allocateDirect(grid_size * grid_size * 1 * FLOAT_BYTES).order(ByteOrder.nativeOrder()) }

    init {
        Log.d(TAG, "Initializing EyeTrackingProcessor V3.1 (ByteBuffer Integration)")

        if (DeviceConfig.USE_CUSTOM_DEVICE) {
            DeviceConfig.initializeDeviceConfig(context)
        }

        loadModelBuffer(context)

        val mirrorY = floatArrayOf(
            -1f, 0f, 0f,
            0f, 1f, 0f,
            0f, 0f, 1f
        )
        matrix = Matrix(); matrix.setValues(mirrorY);

        val processingQuality = Utils.FaceProcessingUtils.getProcessingQuality()
        FRAME_SKIP_INTERVAL = if (processingQuality == Utils.FaceProcessingUtils.ProcessingQuality.LOW) 3 else 1

        try {
            fpsTimer.schedule(FpsTimerTask(), 1000)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start FPS timer", e)
        }

        adaptiveWinkDetector.onWinkDetected = { result ->
            onWinkDetectedCallback?.invoke(result)
        }
    }

    private fun updateInferenceTime(inferenceTimeMs: Long) {
        lastInferenceTimeMs = inferenceTimeMs; totalInferenceTimeMs += inferenceTimeMs;
        totalInferenceCount++

        minInferenceTimeMs = minOf(minInferenceTimeMs, inferenceTimeMs)
        maxInferenceTimeMs = maxOf(maxInferenceTimeMs, inferenceTimeMs)

        inferenceTimeHistory.add(inferenceTimeMs)
        if (inferenceTimeHistory.size > maxInferenceHistory) {
            inferenceTimeHistory.removeAt(0)
        }
        averageInferenceTimeMs = if (inferenceTimeHistory.isNotEmpty()) {
            inferenceTimeHistory.sum() / inferenceTimeHistory.size
        } else {
            inferenceTimeMs
        }
    }

    private fun storePerformanceData(frameNumber: Long, totalTime: Long) {
        val runtime = Runtime.getRuntime()
        val memoryUsed = (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024
        val queueDepth = try { (ExecutorMaster.tfliteExecutor as? ThreadPoolExecutor)?.queue?.size ?: 0 } catch(e:Exception) { 0 }

        val perfData = FramePerformanceData(
            frameNumber, totalTime, lastFaceDetectionTimeMs, lastPreprocessingTimeMs,
            lastInferenceTimeMs, lastUIUpdateTimeMs, memoryUsed, queueDepth
        )
        performanceHistory.add(perfData)
        if (performanceHistory.size > 50) performanceHistory.removeAt(0)
    }

    fun resetInferenceTimeStats() {
        lastInferenceTimeMs = 0L; averageInferenceTimeMs = 0L; maxInferenceTimeMs = 0L;
        totalInferenceCount = 0L; totalInferenceTimeMs = 0L; inferenceTimeHistory.clear();
        lastFacePitch = 0f; lastFaceYaw = 0f; lastFaceRoll = 0f; lastFaceArea = 0f;
        currentFaceDistanceCM = 60f; compensationFaceDistanceCM = 60f;
        targetFaceDistanceCM = 60f; currentFaceRatio = 1.0f

        performanceHistory.clear(); minInferenceTimeMs = Long.MAX_VALUE
    }

    private fun calculateFaceMetrics(face: FaceDetectionCore.DetectedFace) {
        try {
            val faceBox = face.boundingBox
            lastFaceArea = (faceBox.width() * faceBox.height()).toFloat()
            val optimalFaceArea = 80000f

            currentFaceRatio = calculateFaceDistance(face, optimalFaceArea)

            lastFacePitch = face.orientation.pitch
            lastFaceYaw = face.orientation.yaw
            lastFaceRoll = face.orientation.roll

            var distMM = 0f
            val leftEyeContour = getContour(face, FaceDetectionCore.ContourType.LEFT_EYE)
            val rightEyeContour = getContour(face, FaceDetectionCore.ContourType.RIGHT_EYE)

            if (leftEyeContour != null && rightEyeContour != null) {
                val leftPoints = leftEyeContour.map { it.toPointF() }
                val rightPoints = rightEyeContour.map { it.toPointF() }
                distMM = estimateEyeDistance(leftPoints, rightPoints)
            }

            if (distMM in 200f..1000f) {
                currentFaceDistanceCM = distMM / 10f
            } else {
                currentFaceDistanceCM = 60f * sqrt(currentFaceRatio)
            }

            updateCompensationDistance(currentFaceDistanceCM)
        } catch (e: Exception) {
            Log.e(TAG, "Error calculating face metrics: ${e.message}")
        }
    }

    private fun updateCompensationDistance(rawDistanceCm: Float) {
        val clampedDistance = rawDistanceCm.coerceIn(
            distanceCompensationMinCm, distanceCompensationMaxCm
        )
        if (abs(clampedDistance - targetFaceDistanceCM) >= distanceCompensationDeadZoneCm) {
            targetFaceDistanceCM = clampedDistance
        }
        compensationFaceDistanceCM +=
            (targetFaceDistanceCM - compensationFaceDistanceCM) * distanceCompensationSmoothing
    }

    fun getReusableByteBuffer( isLeft: Boolean, resolution: Int, channels: Int): ByteBuffer {
        val capacity = resolution * resolution * channels * FLOAT_BYTES
        var target = if (isLeft) reusableLeftBuffer else reusableRightBuffer

        if (target == null || target.capacity() != capacity) {
            target = ByteBuffer.allocateDirect(capacity).order(ByteOrder.nativeOrder())
            if (isLeft) { reusableLeftBuffer = target } else { reusableRightBuffer = target }
        }
        val reusableBuffer = target ?: error("Reusable buffer was not initialized")
        reusableBuffer.clear()
        return reusableBuffer
    }

    @Synchronized
    fun updateMetrics(currentLatencyMs: Long) {
        numRuns++
        frameProcessedInOneSecondInterval++
        totalRunMs += currentLatencyMs
        maxRunMs = max(currentLatencyMs, maxRunMs)
        minRunMs = min(currentLatencyMs, minRunMs)
    }

    @Synchronized
    fun processLatestImage(graphicOverlay: UnifiedGraphicsOverlay) {
        if (isShutdown) return
        processingImage = latestImage; processingMetaData = latestImageMetaData;
        latestImage = null; latestImageMetaData = null;

        val currentProcessingImage = processingImage
        val currentProcessingMetaData = processingMetaData

        if (currentProcessingImage != null && currentProcessingMetaData != null) {
            Utils.ImageProcessingUtils.processImage(currentProcessingImage,
                currentProcessingMetaData, graphicOverlay, this
            )
        }
    }

    fun detectInImage(imageInput: FaceDetectionCore.ImageInput): Task<FaceDetectionCore.DetectionResult> {
        return detectionPipeline.detectFaces(imageInput)
    }

    @Synchronized
    fun processByteBuffer(data: ByteBuffer?, frameMetadata: Utils.ImageProcessingUtils.FrameMetadata?,
        graphicOverlay: UnifiedGraphicsOverlay?
    ) {
        if (isShutdown || data == null || frameMetadata == null || graphicOverlay == null) return
        adaptiveWinkDetector.processFrame(data, frameMetadata)
        latestImage = data
        latestImageMetaData = frameMetadata
        if (processingImage == null && processingMetaData == null) {
            processLatestImage(graphicOverlay)
        }
    }

    fun onFailure(e: Exception) {
        Log.e(TAG, "Face detection failed: ${e.message}")
    }

    var onFaceDetectedCallback: ((FaceDetectionCore.DetectedFace?) -> Unit)? = null
    var onWinkDetectedCallback: ((AdaptiveWinkDetector.WinkResult) -> Unit)? = null
    fun onSuccess(results: List<FaceDetectionCore.DetectedFace>, graphicOverlay: UnifiedGraphicsOverlay) {
        val frameStartTime = System.currentTimeMillis()
        frameReceiveTime = frameStartTime
        val currentFrameNumber = frameCounter.incrementAndGet()
        framesTotalCount++
        frameSkipCounter++
        if (frameSkipCounter < FRAME_SKIP_INTERVAL) { framesDroppedCount++
            return
        }
        frameSkipCounter = 0

        graphicOverlay.clear()
        image?.let { graphicOverlay.setCameraImage(it) }
        faceDetectionStartTime = System.currentTimeMillis()
        lastFaceDetectionTimeMs = faceDetectionStartTime - frameReceiveTime

        val primaryFace = results.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
        onFaceDetectedCallback?.invoke(primaryFace)
        cameraSource?.onFaceDetectionResult(results, primaryFace, frameStartTime)

        if (primaryFace != null && image != null) {

            val faceRect = primaryFace.boundingBox.toRect(); val centerX = faceRect.centerX();
            val leftSideRect = Rect(faceRect.left, faceRect.top, centerX, faceRect.bottom)
            val rightSideRect = Rect(centerX, faceRect.top, faceRect.right, faceRect.bottom)

            leftFaceBrightness = calculateAverageBrightness(image!!, leftSideRect)
            rightFaceBrightness = calculateAverageBrightness(image!!, rightSideRect)

            try {
                calculateFaceMetrics(primaryFace)

                preprocessingStartTime = System.currentTimeMillis()
                val validationData = validateAndPrepareFaceData(primaryFace)

                if (validationData == null) {
                    hasValidCanonicalFrame = false
                } else {
                    val eyeRegions = validationData.eyeRegions
                    val validatedRegions = Utils.FaceProcessingUtils.validateAndClampBoundaries(
                        eyeRegions, image!!.width, image!!.height
                    )

                    if (validatedRegions != null) {
                        val inferenceData = prepareInferenceInputs(primaryFace, image!!, validatedRegions)
                        assignTensors(inferenceData)
                        inputs = if (USE_EULER) {
                            arrayOf(
                                facepos_buffer!!, right_buffer!!, left_eye_right_top_buffer!!,
                                euler_buffer!!, right_eye_right_top_buffer!!, left_buffer!!
                            )
                        } else {
                            arrayOf(left_buffer!!, right_buffer!!)
                        }
                        lastPreprocessingTimeMs = System.currentTimeMillis() - preprocessingStartTime
                        executeInferenceWithTiming(primaryFace); performPeriodicMemoryCleanup()
                    } else {
                        hasValidCanonicalFrame = false
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception in pipeline: ${e.message}", e)
                handleInferenceError()
            }
        } else { hasValidCanonicalFrame = false }

        val totalFrameTime = System.currentTimeMillis() - frameStartTime
        lastFrameProcessingTimeMs = totalFrameTime
        if (totalFrameTime > 100) slowFramesCount++
        storePerformanceData(currentFrameNumber, totalFrameTime)
        processedFrameCounter.incrementAndGet()
    }

    private fun prepareInferenceInputs(face: FaceDetectionCore.DetectedFace, img: Bitmap,
        validatedRegions: Utils.FaceProcessingUtils.EyeRegions
    ): InferenceInputs {

        val rawCenterX = (validatedRegions.leftEyeleft + validatedRegions.rightEyeright) / 2f
        val rawCenterY = (validatedRegions.leftEyetop + validatedRegions.rightEyebottom) / 2f
        val rawPitch = face.orientation.pitch
        val rawRoll = face.orientation.roll
        val rawYaw = face.orientation.yaw

        val gimbalResult = virtualGimbalforCameraFeed.update(rawCenterX, rawCenterY,
            rawRoll, rawPitch, rawYaw)
        val stableX = gimbalResult.x; val stableY = gimbalResult.y;
        val stableRoll = gimbalResult.roll; val stablePitch = gimbalResult.pitch
        val stableYaw = gimbalResult.yaw

        lastGimbalState = GimbalDebugState(rawCenterX, rawCenterY, stableX,
            stableY, rawRoll, stableRoll
        )

        val shiftX = stableX - rawCenterX ; val shiftY = stableY - rawCenterY;

        val stabilizedRegions = Utils.FaceProcessingUtils.EyeRegions(
            leftEyeleft = validatedRegions.leftEyeleft + shiftX,
            leftEyetop = validatedRegions.leftEyetop + shiftY,
            leftEyeright = validatedRegions.leftEyeright + shiftX,
            leftEyebottom = validatedRegions.leftEyebottom + shiftY,
            rightEyeleft = validatedRegions.rightEyeleft + shiftX,
            rightEyetop = validatedRegions.rightEyetop + shiftY,
            rightEyeright = validatedRegions.rightEyeright + shiftX,
            rightEyebottom = validatedRegions.rightEyebottom + shiftY,
            lefteyeboxsize = validatedRegions.lefteyeboxsize,
            righteyeboxsize = validatedRegions.righteyeboxsize
        )

        val stabilizationMatrix = Matrix()
        stabilizationMatrix.setValues( floatArrayOf(-1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f) )
        stabilizationMatrix.postRotate(-rawRoll, rawCenterX, rawCenterY)

        val eyeBitmaps = cropEyeRegions(img, validatedRegions, stabilizationMatrix)

        val shadowResult = if (abs(rawRoll) < 20f) { ShadowBalancer.analyze(img, face) }
        else {
            ShadowBalancer.ShadowResult(1f, 1f, false,
                false, "Tilt Skip")
        }

        val eyeTensors = createEyeTensorsInParallel(eyeBitmaps, resolution,
            this, shadowResult.leftGamma, shadowResult.rightGamma,
            leftEyePixelBuffer, rightEyePixelBuffer
        )

        reusableEulerBuffer.clear()
        reusableEulerBuffer.putFloat(stablePitch)
        reusableEulerBuffer.putFloat(stableYaw)
        reusableEulerBuffer.putFloat(stableRoll)

        reusableFacePosBuffer.clear()
        reusableFacePosBuffer.putFloat(stableX)
        reusableFacePosBuffer.putFloat(stableY)

        fillEyeCornerTensors(
            cachedCornerTensors, stabilizedRegions, CANVAS_WIDTH,
            CANVAS_HEIGHT, usesRelativeEyeCornerTensors
        )
        val cornerTensors = cachedCornerTensors

        val faceTensor = if (USE_FACE) {
            createFaceTensor(
                img, face.boundingBox.toRect(), matrix,
                resolution, cachedFaceBuffer, facePixelBuffer
            )
        } else null

        val faceGrid = if (USE_FACEGRID) {
            implementFaceGrid(
                face.boundingBox.toRect(), img.width, img.height,
                face_grid_size, cachedFaceGridBuffer
            )
        } else null

        val eyeGrids = if (USE_EYEGRID) {
            implementEyeGrids(
                img.width, img.height, stabilizedRegions.leftEyeleft,
                stabilizedRegions.leftEyebottom, stabilizedRegions.lefteyeboxsize,
                stabilizedRegions.rightEyeleft, stabilizedRegions.rightEyebottom,
                stabilizedRegions.righteyeboxsize, grid_size,
                cachedLeftEyeGridBuffer, cachedRightEyeGridBuffer
            )
        } else null

        safeRecycleBitmaps(eyeBitmaps.leftBitmap, eyeBitmaps.rightBitmap)

        lastCanonicalState = CanonicalFrameState(
            zoom = cameraSource?.getCurrentZoom() ?: 1f, gimbalOffsetX = shiftX,
            gimbalOffsetY = shiftY, centerShiftX = stableX, centerShiftY = stableY,
            gammaLeft = shadowResult.leftGamma, gammaRight = shadowResult.rightGamma
        )
        hasValidCanonicalFrame = true

        return InferenceInputs(
            eyeTensors.leftBuffer, eyeTensors.rightBuffer,
            reusableEulerBuffer, reusableFacePosBuffer,
            cornerTensors, faceTensor, faceGrid, eyeGrids
        )
    }

    private fun assignTensors(data: InferenceInputs) {
        euler_buffer = data.euler; facepos_buffer = data.facePos;
        right_eye_right_top_buffer = data.cornerTensors.rightEyeRightTop
        left_eye_left_bottom_buffer = data.cornerTensors.leftEyeLeftBottom
        right_eye_left_bottom_buffer = data.cornerTensors.rightEyeLeftBottom
        left_eye_right_top_buffer = data.cornerTensors.leftEyeRightTop
        face_input_buffer = data.faceTensor; face_grid_buffer = data.faceGrid
        left_buffer = data.leftEyeTensor; right_buffer = data.rightEyeTensor

        data.eyeGrids?.let { (leftGrid, rightGrid) ->
            lefteye_grid_buffer = leftGrid; righteye_grid_buffer = rightGrid;
        }
    }

    private fun executeInferenceWithTiming(face: FaceDetectionCore.DetectedFace) {
        val currentInputs = inputs ?: return
        pendingInferenceTask?.cancel(true)
        inferenceStartTime = System.currentTimeMillis()
        pendingInferenceTask = ExecutorMaster.tfliteExecutor.submit {
            try {
                if (isShutdown) return@submit
                ensureInterpreterInitialized()
                if (tflite == null) {
                    mainHandler.post { if (!isShutdown) handleInferenceError() }
                    return@submit
                }

                currentInputs.forEach { (it as ByteBuffer).rewind() }

                inferenceOutputBuffer.rewind()

                val actualStart = System.currentTimeMillis()
                tflite!!.runForMultipleInputsOutputs(currentInputs, inferenceOutputMap)
                val inferenceTime = System.currentTimeMillis() - actualStart
                updateInferenceTime(inferenceTime)
                
                inferenceOutputBuffer.rewind()
                val inferredX = inferenceOutputBuffer.float
                val inferredY = inferenceOutputBuffer.float

                mainHandler.post {
                    if (!isShutdown) {
                        uiUpdateStartTime = System.currentTimeMillis()
                        processInferenceResults(inferredX, inferredY, face)
                        lastUIUpdateTimeMs = System.currentTimeMillis() - uiUpdateStartTime
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Inference failed: ${e.message}", e)
                mainHandler.post { if (!isShutdown) handleInferenceError() }
            }
        }
    }

    private fun processInferenceResults(inferredX: Float, inferredY: Float,
        face: FaceDetectionCore.DetectedFace
    ) {
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastFrameTime < 16) return
        lastFrameTime = currentTime
        if (!hasValidCanonicalFrame) {
            updateGazePoint(
                x = lastValidGazeX, y = lastValidGazeY, face = face, deviceOrientation = 0f,
                verticalBias = 0f, currentZoom = 1.0f, faceDistance = compensationFaceDistanceCM
            )
            return
        }

        yhatX = inferredX; yhatY = normalizeModelOutputY(inferredY);
        latestRawModelGazeX = inferredX; latestRawModelGazeY = yhatY;
        hasRawModelGazeSample = true

        val (customX, customY) = if (DeviceConfig.requiresDevices()) {
            DeviceConfig.mapToCustomDeviceScreen(
                yhatX = yhatX, yhatY = yhatY, sourceWidth = CANVAS_WIDTH, sourceHeight = CANVAS_HEIGHT
            )
        } else { Pair(yhatX, yhatY) }

        lastValidGazeX = customX; lastValidGazeY = customY;

        updateGazePoint(
            x = customX, y = customY, face = face, deviceOrientation = 0f,
            verticalBias = 0f, currentZoom = 1.0f, faceDistance = compensationFaceDistanceCM
        )
    }

    fun getLatestRawModelGazePoint(): PointF? {
        if (!hasRawModelGazeSample) return null
        return PointF(latestRawModelGazeX, latestRawModelGazeY)
    }

    private fun validateAndPrepareFaceData(face: FaceDetectionCore.DetectedFace): FaceValidationData? {
        if (!Utils.FaceProcessingUtils.validateFaceDistance(face)) {
            Utils.FaceProcessingUtils.updateDistanceIndicator(face)
            return null
        }

        val leftContour = getContour(face, FaceDetectionCore.ContourType.LEFT_EYE)
        val rightContour = getContour(face, FaceDetectionCore.ContourType.RIGHT_EYE)
        val faceRect = face.boundingBox.toRect()

        if ((leftContour?.size ?: 0) >= 9 && (rightContour?.size ?: 0) >= 9) {
            val leftPoints = leftContour!!.map { it.toPointF() }
            val rightPoints = rightContour!!.map { it.toPointF() }
            val regions = Utils.FaceProcessingUtils.calculateEyeRegions(leftPoints, rightPoints)

            updateCurrentEyeBounds(regions); lastStableEyeRegions = regions;
            lastStableFaceBounds = Rect(faceRect)
            lastStableEyeTimestampMs = System.currentTimeMillis()

            return FaceValidationData(Pair(leftPoints, rightPoints), regions, regions)
        }

        val fallbackRegions = estimateFallbackEyeRegions(faceRect) ?: return null
        updateCurrentEyeBounds(fallbackRegions)
        return FaceValidationData(Pair(emptyList(), emptyList()), fallbackRegions, fallbackRegions)
    }

    private fun updateCurrentEyeBounds(regions: Utils.FaceProcessingUtils.EyeRegions) {
        leftEyeleft = regions.leftEyeleft; leftEyetop = regions.leftEyetop;
        leftEyeright = regions.leftEyeright; leftEyebottom = regions.leftEyebottom;
        rightEyeleft = regions.rightEyeleft; rightEyetop = regions.rightEyetop;
        rightEyeright = regions.rightEyeright; rightEyebottom = regions.rightEyebottom;
    }

    private fun estimateFallbackEyeRegions(faceRect: Rect): Utils.FaceProcessingUtils.EyeRegions? {
        val stableRegions = lastStableEyeRegions
        val stableFaceBounds = lastStableFaceBounds
        val now = System.currentTimeMillis()

        if (stableRegions != null && stableFaceBounds != null && stableFaceBounds.width() > 0 &&
            stableFaceBounds.height() > 0 && now - lastStableEyeTimestampMs <= 700L) {

            val scaleX = faceRect.width().toFloat() / stableFaceBounds.width().toFloat()
            val scaleY = faceRect.height().toFloat() / stableFaceBounds.height().toFloat()
            val scaleBox = ((scaleX + scaleY) / 2f).coerceAtLeast(0.5f)

            return Utils.FaceProcessingUtils.EyeRegions(
                leftEyeleft = faceRect.left + ((stableRegions.leftEyeleft - stableFaceBounds.left) * scaleX),
                leftEyetop = faceRect.top + ((stableRegions.leftEyetop - stableFaceBounds.top) * scaleY),
                leftEyeright = faceRect.left + ((stableRegions.leftEyeright - stableFaceBounds.left) * scaleX),
                leftEyebottom = faceRect.top + ((stableRegions.leftEyebottom - stableFaceBounds.top) * scaleY),
                rightEyeleft = faceRect.left + ((stableRegions.rightEyeleft - stableFaceBounds.left) * scaleX),
                rightEyetop = faceRect.top + ((stableRegions.rightEyetop - stableFaceBounds.top) * scaleY),
                rightEyeright = faceRect.left + ((stableRegions.rightEyeright - stableFaceBounds.left) * scaleX),
                rightEyebottom = faceRect.top + ((stableRegions.rightEyebottom - stableFaceBounds.top) * scaleY),
                lefteyeboxsize = stableRegions.lefteyeboxsize * scaleBox,
                righteyeboxsize = stableRegions.righteyeboxsize * scaleBox
            )
        }

        val faceWidth = faceRect.width().toFloat()
        val faceHeight = faceRect.height().toFloat()
        if (faceWidth <= 0f || faceHeight <= 0f) return null

        val boxSize = min(faceWidth * 0.16f, faceHeight * 0.14f).coerceAtLeast(8f)
        val eyeCenterY = faceRect.top + (faceHeight * 0.38f)
        val leftCenterX = faceRect.left + (faceWidth * 0.34f)
        val rightCenterX = faceRect.left + (faceWidth * 0.66f)

        return Utils.FaceProcessingUtils.EyeRegions(
            leftEyeleft = leftCenterX - boxSize, leftEyetop = eyeCenterY + boxSize,
            leftEyeright = leftCenterX + boxSize, leftEyebottom = eyeCenterY - boxSize,
            rightEyeleft = rightCenterX - boxSize, rightEyetop = eyeCenterY + boxSize,
            rightEyeright = rightCenterX + boxSize, rightEyebottom = eyeCenterY - boxSize,
            lefteyeboxsize = boxSize, righteyeboxsize = boxSize
        )
    }

    private fun handleInferenceError() {
        framesDroppedCount++
        hasValidCanonicalFrame = false
        lastInferenceTimeMs = if (inferenceStartTime > 0L) {
            System.currentTimeMillis() - inferenceStartTime
        } else { 0L }
        latestRawModelGazeX = lastValidGazeX; latestRawModelGazeY = lastValidGazeY;
        hasRawModelGazeSample = true
        updateGazePoint(x = lastValidGazeX, y = lastValidGazeY)
    }

    private fun performPeriodicMemoryCleanup() {
        memoryCleanupCounter++
        if (memoryCleanupCounter >= MEMORY_CLEANUP_INTERVAL) { memoryCleanupCounter = 0
            performMemoryCleanup()
        }
    }

    fun stop() {
        if (isShutdown) return
        isShutdown = true
        Log.d(TAG, "Stopping EyeTrackingProcessor...")

        pendingInferenceTask?.cancel(true)

        try {
            Utils.BitmapPoolUtils.globalBitmapPool.clear()
        } catch (e: Exception) { Log.e(TAG, "Error shutdown executors: ${e.message}") }

        try {
            fpsTimer.cancel(); detectionPipeline.close(); adaptiveWinkDetector.close();
            resetInferenceTimeStats(); cleanupTFLite();
        } catch (e: Exception) { Log.e(TAG, "Error cleanup: ${e.message}") }

        lastStableEyeRegions = null; lastStableFaceBounds = null; cameraSource = null;
        lastStableEyeTimestampMs = 0L

        Log.d(TAG, "✅ EyeTrackingProcessor stopped")
    }

    fun setCameraSource(cameraSource: CameraSource?) { this.cameraSource = cameraSource }
    fun getLastFrameProcessingTime(): Long = lastFrameProcessingTimeMs
    fun getLastFaceDetectionTime(): Long = lastFaceDetectionTimeMs
    fun getLastPreprocessingTime(): Long = lastPreprocessingTimeMs
    fun getLastInferenceTime(): Long = lastInferenceTimeMs
    fun getLastUIUpdateTime(): Long = lastUIUpdateTimeMs
    fun getAverageInferenceTime(): Long = averageInferenceTimeMs
    fun getLastFaceDistance(): Float = currentFaceDistanceCM

    private inner class FpsTimerTask : TimerTask() {
        override fun run() {
            framesPerSecond = frameProcessedInOneSecondInterval
            frameProcessedInOneSecondInterval = 0

            if (!isShutdown) {
                try {
                    fpsTimer.schedule(FpsTimerTask(), 1000)
                } catch (e: IllegalStateException) {

                }
            }
        }
    }

    private class VirtualGimbalforCameraFeed {
        private var isInitialized = false;

        private var gimbalX = 0f; private var gimbalY = 0f; private var gimbalRoll = 0f;
        private var gimbalPitch = 0f; private var gimbalYaw = 0f;

        private val DEADZONE_PIXELS = 20.0f
        private val FRICTION_COEFFICIENT = 0.08f
        private val VELOCITY_SNAP_THRESHOLD = 50.0f

        class GimbalResult(
            val x: Float, val y: Float, val roll: Float, val pitch: Float, val yaw: Float
        )

        fun update(targetX: Float, targetY: Float, targetRoll: Float, targetPitch: Float, targetYaw: Float): GimbalResult {
            if (!isInitialized) {
                gimbalX = targetX; gimbalY = targetY;gimbalRoll = targetRoll;
                gimbalPitch = targetPitch; gimbalYaw = targetYaw; isInitialized = true;
                return GimbalResult(gimbalX, gimbalY, gimbalRoll, gimbalPitch, gimbalYaw)
            }

            val dx = targetX - gimbalX; val dy = targetY - gimbalY;
            val distance = sqrt(dx * dx + dy * dy)
            val dynamicAlpha = when {
                distance < DEADZONE_PIXELS -> 0.0f
                distance < VELOCITY_SNAP_THRESHOLD -> FRICTION_COEFFICIENT
                else -> 0.3f
            }
            if (dynamicAlpha > 0) {
                gimbalX += dx * dynamicAlpha
                gimbalY += dy * dynamicAlpha
            }

            gimbalRoll = targetRoll; gimbalPitch = targetPitch; gimbalYaw = targetYaw;

            return GimbalResult(gimbalX, gimbalY, gimbalRoll, gimbalPitch, gimbalYaw)
        }

        fun reset() { isInitialized = false }
    }

    data class GimbalDebugState(
        val rawX: Float, val rawY: Float, val smoothedX: Float, val smoothedY: Float,
        val rawRoll: Float, val smoothedRoll: Float
    )

}
