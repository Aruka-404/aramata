package com.aruka.aramata.core

import android.content.Context
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.components.containers.Category
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceContour
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.ArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

object FaceDetectionCore {
    private const val TAG = "FaceDetectionCore"

    class BoundingBox {
        var left: Int = 0; var top: Int = 0; var right: Int = 0; var bottom: Int = 0

        fun set(rect: Rect) {
            this.left = rect.left
            this.top = rect.top
            this.right = rect.right
            this.bottom = rect.bottom
        }

        fun width(): Int = right - left
        fun height(): Int = bottom - top
        fun centerX(): Float = (left + right) / 2f
        fun centerY(): Float = (top + bottom) / 2f
        fun exactCenterX(): Float = centerX()
        fun exactCenterY(): Float = centerY()
        internal fun toRect(): Rect = Rect(left, top, right, bottom)
    }

    class Orientation {
        var pitch: Float = 0f; var yaw: Float = 0f; var roll: Float = 0f;
        fun set(pitch: Float, yaw: Float, roll: Float) {
            this.pitch = pitch ; this.yaw = yaw ; this.roll = roll
        }
    }

    class EyeData {
        var leftEyeOpenProbability: Float? = null
        var rightEyeOpenProbability: Float? = null
        val leftEyeContour: List<Point2D>? get() = null
        val rightEyeContour: List<Point2D>? get() = null

        fun set(leftProb: Float?, rightProb: Float?) {
            this.leftEyeOpenProbability = leftProb
            this.rightEyeOpenProbability = rightProb
        }
    }

    class Point2D(var x: Float = 0f, var y: Float = 0f) {
        internal fun toPointF(): PointF = PointF(x, y)
    }
    
    class FaceMetrics {
        var distance: Float = 0f; var area: Float = 0f; var confidence: Float = 1.0f;
        fun set(area: Float) { this.area = area }
    }

    class DetectedFace {
        var trackingId: Int? = null; val boundingBox = BoundingBox(); val orientation = Orientation();
        val eyeData = EyeData(); val metrics = FaceMetrics();
        val allContours: Map<ContourType, List<Point2D>> = emptyMap()
        internal val leftEyeContourPoints = ArrayList<Point2D>(16)
        internal val rightEyeContourPoints = ArrayList<Point2D>(16)

        fun reset() { trackingId = null }
    }
    
    enum class ContourType { LEFT_EYE, RIGHT_EYE }
    enum class ImageFormat { NV21, YV12 }
    
    data class ImageInput(val data: ByteBuffer, val width: Int, val height: Int, val rotation: Int,
        val format: ImageFormat
    )
    
    sealed class DetectionResult {
        data class Success(val faces: List<DetectedFace>) : DetectionResult()
        data class Failure(val error: String, val exception: Exception?) : DetectionResult()
        object NoFaces : DetectionResult()
    }

    data class DetectionConfig(
        val performanceMode: PerformanceMode = PerformanceMode.FAST,
        val landmarkMode: LandmarkMode = LandmarkMode.ALL,
        val contourMode: ContourMode = ContourMode.ALL,
        val classificationMode: ClassificationMode = ClassificationMode.ALL,
        val minFaceSize: Float = 0.1f,
        val enableTracking: Boolean = true
    ) {
        enum class PerformanceMode { FAST, ACCURATE }
        enum class LandmarkMode { NONE, ALL }
        enum class ContourMode { NONE, ALL }
        enum class ClassificationMode { NONE, ALL }
    }

    fun createDetector(config: DetectionConfig): FaceDetectionPipeline {
        return FaceDetectionPipelineImpl(config)
    }

    interface FaceDetectionPipeline {
        fun detectFaces(image: ImageInput): Task<DetectionResult>
        fun detectFacesSync(image: ImageInput): DetectionResult
        fun close()
    }

    private class FaceDetectionPipelineImpl(private val config: DetectionConfig
    ) : FaceDetectionPipeline {
        private val mlKitDetector: FaceDetector by lazy {
            val options = FaceDetectorOptions.Builder().apply {
                setPerformanceMode(if (config.performanceMode == DetectionConfig.PerformanceMode.FAST) FaceDetectorOptions.PERFORMANCE_MODE_FAST else FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                setLandmarkMode(if (config.landmarkMode == DetectionConfig.LandmarkMode.ALL) FaceDetectorOptions.LANDMARK_MODE_ALL else FaceDetectorOptions.LANDMARK_MODE_NONE)
                setContourMode(if (config.contourMode == DetectionConfig.ContourMode.ALL) FaceDetectorOptions.CONTOUR_MODE_ALL else FaceDetectorOptions.CONTOUR_MODE_NONE)
                setClassificationMode(if (config.classificationMode == DetectionConfig.ClassificationMode.ALL) FaceDetectorOptions.CLASSIFICATION_MODE_ALL else FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                setMinFaceSize(config.minFaceSize)
                if (config.enableTracking) enableTracking()
            }.build()

            FaceDetection.getClient(options)
        }

        override fun detectFaces(image: ImageInput): Task<DetectionResult> {
            return try {
                val inputImage = convertToMLKitImage(image)
                mlKitDetector.process(inputImage).continueWith { task ->
                    if (task.isSuccessful) { processFaces(task.result) }
                    else {
                     DetectionResult.Failure(task.exception?.message ?: "Unknown", task.exception)
                    }
                }
            } catch (e: Exception) {
                Tasks.forResult(DetectionResult.Failure(e.message ?: "Failed", e))
            }
        }

        override fun detectFacesSync(image: ImageInput): DetectionResult {
            return try {
                val inputImage = convertToMLKitImage(image)
                val task = mlKitDetector.process(inputImage)
                Tasks.await(task)
                if (task.isSuccessful) {
                    processFaces(task.result)
                } else {
                    DetectionResult.Failure(task.exception?.message ?: "Unknown", task.exception)
                }
            } catch (e: Exception) {
                DetectionResult.Failure(e.message ?: "Failed", e)
            }
        }

        private fun processFaces(mlKitFaces: List<Face>?): DetectionResult {
            if (mlKitFaces.isNullOrEmpty()) return DetectionResult.NoFaces
            val resultList = ArrayList<DetectedFace>(mlKitFaces.size)
            val size = mlKitFaces.size
            for (i in 0 until size) {
                val mlKitFace = mlKitFaces[i] ; val detectedFace = DetectedFace()
                detectedFace.reset()
                detectedFace.trackingId = mlKitFace.trackingId
                detectedFace.boundingBox.set(mlKitFace.boundingBox)
                detectedFace.orientation.set(
                    mlKitFace.headEulerAngleX,
                    mlKitFace.headEulerAngleY,
                    mlKitFace.headEulerAngleZ
                )
                detectedFace.eyeData.set(
                    mlKitFace.leftEyeOpenProbability, mlKitFace.rightEyeOpenProbability
                )
                detectedFace.metrics.set((mlKitFace.boundingBox.width() * mlKitFace.boundingBox.height()).toFloat())
                copyContourPoints(mlKitFace, FaceContour.LEFT_EYE, detectedFace.leftEyeContourPoints)
                copyContourPoints(mlKitFace, FaceContour.RIGHT_EYE, detectedFace.rightEyeContourPoints)

                resultList.add(detectedFace)
            }

            return DetectionResult.Success(resultList)
        }

        private fun copyContourPoints(mlFace: Face, type: Int, targetList: ArrayList<Point2D>) {
            val rawPoints = mlFace.getContour(type)?.points
            if (rawPoints.isNullOrEmpty()) { targetList.clear() ; return }
            val needed = rawPoints.size
            targetList.ensureCapacity(needed)

            for (i in 0 until needed) {
                val p = rawPoints[i]
                if (i < targetList.size) { targetList[i].x = p.x ; targetList[i].y = p.y } else {
                    targetList.add(Point2D(p.x, p.y))
                }
            }
            if (targetList.size > needed) { targetList.subList(needed, targetList.size).clear() }
        }

        override fun close() {
         try { mlKitDetector.close() } catch (e: Exception) { Log.e(TAG, "Error closing", e) }
        }

        private fun convertToMLKitImage(image: ImageInput): InputImage {
            return InputImage.fromByteBuffer(
              image.data, image.width, image.height, image.rotation,
              if (image.format == ImageFormat.YV12) InputImage.IMAGE_FORMAT_YV12 else InputImage.IMAGE_FORMAT_NV21
            )
        }
    }

    fun calculateFaceDistance(face: DetectedFace, optimalFaceArea: Float = 80000f): Float {
        val faceArea = face.boundingBox.width() * face.boundingBox.height()
        return if (faceArea > 0) optimalFaceArea / faceArea else Float.MAX_VALUE
    }
    
    fun getContour(face: DetectedFace, type: ContourType): List<Point2D>? {
        return when (type) {
            ContourType.LEFT_EYE -> face.leftEyeContourPoints
            ContourType.RIGHT_EYE -> face.rightEyeContourPoints
        }
    }
}

class EyeGestureDetector {
class AdaptiveBlinkDetector {
    companion object {
        private const val DEFAULT_OPEN_BASELINE = 0.82f
        private const val MIN_OPEN_BASELINE = 0.45f
        private const val MAX_OPEN_BASELINE = 0.99f
        private const val MIN_BASELINE_SAMPLE = 0.18f
        private const val WARMUP_SAMPLE_COUNT = 6
        private const val MIN_SAMPLES_BEFORE_DETECTION = 3
        private const val BASELINE_WARMUP_ALPHA = 0.28f
        private const val BASELINE_RISE_ALPHA = 0.10f
        private const val BASELINE_FALL_ALPHA = 0.05f
        private const val CLOSE_RATIO = 0.62f
        private const val REOPEN_RATIO = 0.84f
        private const val MIN_CLOSE_THRESHOLD = 0.22f
        private const val MAX_CLOSE_THRESHOLD = 0.58f
        private const val REOPEN_HYSTERESIS = 0.07f
        private const val MAX_REOPEN_THRESHOLD = 0.88f
        private const val MAX_INTER_EYE_ASYMMETRY = 0.18f
        private const val MAX_MODERATE_CLOSURE_ASYMMETRY = 0.12f
        private const val MIN_BLINK_DURATION_MS = 90L
        private const val MIN_DELIBERATE_MODERATE_BLINK_DURATION_MS = 180L
        private const val MAX_BLINK_DURATION_MS = 1_500L
        private const val BLINK_COOLDOWN_MS = 280L
        private const val STALE_SAMPLE_TIMEOUT_MS = 1_400L
    }

    private var leftOpenBaseline = DEFAULT_OPEN_BASELINE
    private var rightOpenBaseline = DEFAULT_OPEN_BASELINE
    private var lastLeftProbability = DEFAULT_OPEN_BASELINE
    private var lastRightProbability = DEFAULT_OPEN_BASELINE
    private var sampleCount = 0
    private var isCurrentlyClosed = false
    private var hasStrongClosureInCurrentBlink = false
    private var closeStartedAtMs = 0L
    private var lastBlinkAtMs = 0L
    private var lastSampleAtMs = 0L

    fun update(
        leftOpenProbability: Float?,
        rightOpenProbability: Float?,
        timestampMs: Long = SystemClock.elapsedRealtime()
    ): Boolean {
        if (leftOpenProbability == null && rightOpenProbability == null) {
            handleMissingSample(timestampMs)
            return false
        }
        if (lastSampleAtMs > 0L && timestampMs - lastSampleAtMs > STALE_SAMPLE_TIMEOUT_MS) {
            reset()
        }

        val left = (leftOpenProbability ?: rightOpenProbability ?: lastLeftProbability).coerceIn(0f, 1f)
        val right = (rightOpenProbability ?: leftOpenProbability ?: lastRightProbability).coerceIn(0f, 1f)
        val warmup = sampleCount < WARMUP_SAMPLE_COUNT
        lastLeftProbability = left
        lastRightProbability = right
        lastSampleAtMs = timestampMs

        if (!isCurrentlyClosed) {
            leftOpenBaseline = adaptBaseline(leftOpenBaseline, left, warmup)
            rightOpenBaseline = adaptBaseline(rightOpenBaseline, right, warmup)
        }
        sampleCount++

        val leftCloseThreshold = computeCloseThreshold(leftOpenBaseline)
        val rightCloseThreshold = computeCloseThreshold(rightOpenBaseline)
        val leftReopenThreshold = computeReopenThreshold(leftOpenBaseline, leftCloseThreshold)
        val rightReopenThreshold = computeReopenThreshold(rightOpenBaseline, rightCloseThreshold)
        val averageProbability = (left + right) / 2f
        val averageCloseThreshold = (leftCloseThreshold + rightCloseThreshold) / 2f
        val averageReopenThreshold = (leftReopenThreshold + rightReopenThreshold) / 2f
        val eyeProbabilityGap = abs(left - right)
        val eyesRoughlyAligned = eyeProbabilityGap <= MAX_INTER_EYE_ASYMMETRY
        val bothEyesStronglyClosed = left <= leftCloseThreshold && right <= rightCloseThreshold
        val bothEyesModeratelyClosed =
            left <= leftReopenThreshold &&
                right <= rightReopenThreshold &&
                eyeProbabilityGap <= MAX_MODERATE_CLOSURE_ASYMMETRY
        val bothEyesClosedNow =
            bothEyesStronglyClosed ||
                (eyesRoughlyAligned && averageProbability <= averageCloseThreshold) ||
                bothEyesModeratelyClosed
        val bothEyesOpenNow =
            (left >= leftReopenThreshold && right >= rightReopenThreshold) ||
                (eyesRoughlyAligned && averageProbability >= averageReopenThreshold)

        if (bothEyesClosedNow) {
            if (!isCurrentlyClosed) {
                isCurrentlyClosed = true
                hasStrongClosureInCurrentBlink = bothEyesStronglyClosed
                closeStartedAtMs = timestampMs
            } else if (bothEyesStronglyClosed) {
                hasStrongClosureInCurrentBlink = true
            }
            return false
        }

        if (isCurrentlyClosed && bothEyesOpenNow) {
            val closureDurationMs = timestampMs - closeStartedAtMs
            val hadStrongClosure = hasStrongClosureInCurrentBlink
            isCurrentlyClosed = false
            hasStrongClosureInCurrentBlink = false
            closeStartedAtMs = 0L

            if (sampleCount < MIN_SAMPLES_BEFORE_DETECTION) return false
            val acceptedClosureStrength = hadStrongClosure ||
                closureDurationMs >= MIN_DELIBERATE_MODERATE_BLINK_DURATION_MS

            if (acceptedClosureStrength &&
                closureDurationMs in MIN_BLINK_DURATION_MS..MAX_BLINK_DURATION_MS &&
                timestampMs - lastBlinkAtMs >= BLINK_COOLDOWN_MS
            ) {
                lastBlinkAtMs = timestampMs
                return true
            }
        }
        return false
    }

    fun onFaceMissing(timestampMs: Long = SystemClock.elapsedRealtime()) {
        handleMissingSample(timestampMs)
    }

    fun reset() {
        leftOpenBaseline = DEFAULT_OPEN_BASELINE
        rightOpenBaseline = DEFAULT_OPEN_BASELINE
        lastLeftProbability = DEFAULT_OPEN_BASELINE
        lastRightProbability = DEFAULT_OPEN_BASELINE
        sampleCount = 0
        isCurrentlyClosed = false
        hasStrongClosureInCurrentBlink = false
        closeStartedAtMs = 0L
        lastBlinkAtMs = 0L
        lastSampleAtMs = 0L
    }

    private fun handleMissingSample(timestampMs: Long) {
        if (lastSampleAtMs > 0L && timestampMs - lastSampleAtMs > STALE_SAMPLE_TIMEOUT_MS) {
            reset()
        } else {
            isCurrentlyClosed = false
            hasStrongClosureInCurrentBlink = false
            closeStartedAtMs = 0L
        }
    }

    private fun adaptBaseline(currentBaseline: Float, sample: Float, warmup: Boolean): Float {
        if (sample < MIN_BASELINE_SAMPLE) return currentBaseline
        val alpha = when {
            warmup -> BASELINE_WARMUP_ALPHA
            sample >= currentBaseline -> BASELINE_RISE_ALPHA
            else -> BASELINE_FALL_ALPHA
        }
        return (currentBaseline + ((sample - currentBaseline) * alpha))
            .coerceIn(MIN_OPEN_BASELINE, MAX_OPEN_BASELINE)
    }

    private fun computeCloseThreshold(openBaseline: Float): Float {
        return (openBaseline * CLOSE_RATIO).coerceIn(MIN_CLOSE_THRESHOLD, MAX_CLOSE_THRESHOLD)
    }

    private fun computeReopenThreshold(openBaseline: Float, closeThreshold: Float): Float {
        return max(
            closeThreshold + REOPEN_HYSTERESIS,
            (openBaseline * REOPEN_RATIO).coerceAtMost(MAX_REOPEN_THRESHOLD)
        )
    }
}

private enum class WinkGateGesture {
    NONE,
    LEFT_WINK,
    RIGHT_WINK,
    BOTH_CLOSED
}

private data class WinkEmissionProfile(
    val winkCooldownMs: Long = 2_150L,
    val neutralResetOpenThreshold: Float = 0.58f,
    val rapidClosureResetClosedProbability: Float = 0.28f,
    val sameGestureRetriggerMinIntervalMs: Long = 450L
)

private data class WinkEmissionInputs(
    val gesture: WinkGateGesture,
    val timestampMs: Long,
    val leftOpenProbability: Float = 0f,
    val rightOpenProbability: Float = 0f,
    val leftClosedProbability: Float = 0f,
    val rightClosedProbability: Float = 0f,
    val leftRapidClosureActive: Boolean = false,
    val rightRapidClosureActive: Boolean = false
)

private class WinkEmissionGate(
    private val profile: WinkEmissionProfile = WinkEmissionProfile()
)
{
    private var lastLatchedGesture = WinkGateGesture.NONE
    private var lastEmittedGestureAtMs = 0L

    fun shouldEmit(inputs: WinkEmissionInputs): Boolean {
        resetIfReleased(inputs)
        if (inputs.gesture == WinkGateGesture.NONE) return false

        val sinceLastMs = inputs.timestampMs - lastEmittedGestureAtMs
        val shouldEmit = inputs.gesture != lastLatchedGesture ||
            sinceLastMs >= profile.winkCooldownMs ||
            canRetriggerSameGesture(inputs, sinceLastMs)

        if (shouldEmit) {
            lastLatchedGesture = inputs.gesture
            lastEmittedGestureAtMs = inputs.timestampMs
        }
        return shouldEmit
    }

    private fun resetIfReleased(inputs: WinkEmissionInputs) {
        lastLatchedGesture = when (lastLatchedGesture) {
            WinkGateGesture.LEFT_WINK ->
                if (inputs.leftOpenProbability >= profile.neutralResetOpenThreshold ||
                    inputs.leftClosedProbability <= profile.rapidClosureResetClosedProbability
                ) WinkGateGesture.NONE else lastLatchedGesture
            WinkGateGesture.RIGHT_WINK ->
                if (inputs.rightOpenProbability >= profile.neutralResetOpenThreshold ||
                    inputs.rightClosedProbability <= profile.rapidClosureResetClosedProbability
                ) WinkGateGesture.NONE else lastLatchedGesture
            WinkGateGesture.BOTH_CLOSED ->
                if (inputs.leftOpenProbability >= profile.neutralResetOpenThreshold &&
                    inputs.rightOpenProbability >= profile.neutralResetOpenThreshold
                ) WinkGateGesture.NONE else lastLatchedGesture
            WinkGateGesture.NONE -> WinkGateGesture.NONE
        }
    }

    private fun canRetriggerSameGesture(inputs: WinkEmissionInputs, sinceLastMs: Long): Boolean {
        if (sinceLastMs < profile.sameGestureRetriggerMinIntervalMs) return false
        return when (inputs.gesture) {
            WinkGateGesture.LEFT_WINK -> inputs.leftRapidClosureActive
            WinkGateGesture.RIGHT_WINK -> inputs.rightRapidClosureActive
            WinkGateGesture.BOTH_CLOSED -> inputs.leftRapidClosureActive && inputs.rightRapidClosureActive
            WinkGateGesture.NONE -> false
        }
    }
}

class AdaptiveWinkDetector(context: Context) : Closeable {
    data class TunableProfile(
        val minProcessIntervalMs: Long = 75L,
        val winkCooldownMs: Long = 2_150L,
        val sameGestureRetriggerMinIntervalMs: Long = 450L,
        val rapidClosureWindowMs: Long = 220L,
        val winkClosedThreshold: Float = 0.68f,
        val supportOpenThreshold: Float = 0.40f,
        val bilateralClosedThreshold: Float = 0.82f,
        val dominanceGapThreshold: Float = 0.08f,
        val softWinkClosedThreshold: Float = 0.48f,
        val softSupportOpenThreshold: Float = 0.35f,
        val softDominanceGapThreshold: Float = 0.07f,
        val blinkAssistThreshold: Float = 0.30f,
        val squintAssistThreshold: Float = 0.32f,
        val earClosedAssistRatio: Float = 0.52f,
        val neutralResetOpenThreshold: Float = 0.58f,
        val rapidClosureOpenUpperBound: Float = 0.48f,
        val rapidClosureMinimumClosedProbability: Float = 0.52f,
        val rapidClosureDeltaThreshold: Float = 0.10f,
        val rapidBlinkDeltaThreshold: Float = 0.12f,
        val rapidSquintDeltaThreshold: Float = 0.10f,
        val rapidClosureRateThreshold: Float = 0.8f,
        val rapidClosureResetClosedProbability: Float = 0.28f,
        val transitionBlinkOverrideThreshold: Float = 0.55f,
        val bilateralVerticalLookSuppressionThreshold: Float = 0.65f,
        val verticalLookBalanceTolerance: Float = 0.22f,
        val verticalLookBlinkOverrideThreshold: Float = 0.60f,
        val defaultOpenEar: Float = 0.16f,
        val defaultClosedEar: Float = 0.07f,
        val minimumAdaptiveEarSpan: Float = 0.040f
    )

    enum class WinkGesture { NONE, LEFT_WINK, RIGHT_WINK, BOTH_CLOSED }

    data class EyeProbability(
        val openProbability: Float = 0.5f,
        val closedProbability: Float = 0.5f,
        val blinkScore: Float = 0f,
        val squintScore: Float = 0f,
        val wideScore: Float = 0f,
        val lookUpScore: Float = 0f,
        val lookDownScore: Float = 0f,
        val rapidClosureScore: Float = 0f,
        val rapidClosureActive: Boolean = false,
        val eyeAspectRatio: Float = 0f,
        val adaptiveOpenReference: Float = 0f,
        val adaptiveClosedReference: Float = 0f,
        val bounds: RectF = RectF()
    )

    data class WinkResult(
        val timestampMs: Long = 0L,
        val gesture: WinkGesture = WinkGesture.NONE,
        val faceDetected: Boolean = false,
        val leftEye: EyeProbability = EyeProbability(),
        val rightEye: EyeProbability = EyeProbability(),
        val debugSummary: String = "Wink detector idle"
    )

    companion object {
        private const val TAG = "AdaptiveWinkDetector"
        private const val MODEL_ASSET_PATH = "face_landmarker.task"
        private const val REQUIRED_FACE_LANDMARKS = 468

        private val LEFT_EAR_INDICES = intArrayOf(362, 385, 387, 263, 373, 380)
        private val RIGHT_EAR_INDICES = intArrayOf(33, 160, 158, 133, 153, 144)
        private val LEFT_EYE_BOUNDS_INDICES = intArrayOf(
            362, 382, 381, 380, 374, 373, 390, 249,
            263, 466, 388, 387, 386, 385, 384, 398
        )
        private val RIGHT_EYE_BOUNDS_INDICES = intArrayOf(
            33, 7, 163, 144, 145, 153, 154, 155,
            133, 173, 157, 158, 159, 160, 161, 246
        )
    }

    private class AdaptiveEyeState(
        defaultOpenEar: Float,
        defaultClosedEar: Float,
        private val minEarSpan: Float
    ) {
        var openReference: Float = defaultOpenEar
            private set
        var closedReference: Float = defaultClosedEar
            private set

        fun observe(eyeAspectRatio: Float, blinkScore: Float, squintScore: Float, wideScore: Float) {
            val closedEvidence = max(blinkScore, squintScore)
            if (closedEvidence <= 0.25f && blinkScore <= 0.20f) {
                openReference = moveTowardExtreme(
                    current = openReference,
                    sample = eyeAspectRatio,
                    alpha = if (wideScore >= 0.45f) 0.10f else 0.06f,
                    prefersHigher = true
                )
            }
            if (closedEvidence >= 0.60f) {
                closedReference = moveTowardExtreme(
                    current = closedReference,
                    sample = eyeAspectRatio,
                    alpha = 0.18f,
                    prefersHigher = false
                )
            }
            if (openReference - closedReference < minEarSpan) {
                val center = (openReference + closedReference) / 2f
                openReference = center + (minEarSpan / 2f)
                closedReference = center - (minEarSpan / 2f)
            }
            closedReference = closedReference.coerceAtLeast(0.03f)
            openReference = openReference.coerceAtLeast(closedReference + minEarSpan)
        }

        fun normalizedOpen(eyeAspectRatio: Float): Float {
            val denominator = (openReference - closedReference).coerceAtLeast(minEarSpan)
            return ((eyeAspectRatio - closedReference) / denominator).coerceIn(0f, 1f)
        }

        private fun moveTowardExtreme(
            current: Float,
            sample: Float,
            alpha: Float,
            prefersHigher: Boolean
        ): Float {
            return if (prefersHigher) {
                if (sample >= current) current + ((sample - current) * alpha)
                else current + ((sample - current) * (alpha * 0.08f))
            } else {
                if (sample <= current) current + ((sample - current) * alpha)
                else current + ((sample - current) * (alpha * 0.05f))
            }
        }
    }

    private data class RapidClosureSignal(
        val score: Float = 0f,
        val isActive: Boolean = false
    )

    private class RapidClosureState(private val profile: TunableProfile) {
        private var previousClosedProbability = 0f
        private var previousBlinkScore = 0f
        private var previousSquintScore = 0f
        private var previousTimestampMs = 0L
        private var rapidClosureLatchedUntilMs = 0L

        fun observe(
            closedProbability: Float,
            blinkScore: Float,
            squintScore: Float,
            timestampMs: Long
        ): RapidClosureSignal {
            var rapidScore = 0f
            if (previousTimestampMs > 0L && timestampMs > previousTimestampMs) {
                val dtMs = (timestampMs - previousTimestampMs).coerceAtLeast(1L)
                val closedDelta = (closedProbability - previousClosedProbability).coerceAtLeast(0f)
                val blinkDelta = (blinkScore - previousBlinkScore).coerceAtLeast(0f)
                val squintDelta = (squintScore - previousSquintScore).coerceAtLeast(0f)
                val closureRatePerSecond = closedDelta * (1000f / dtMs.toFloat())
                val deltaScore = closedDelta / profile.rapidClosureDeltaThreshold
                val blinkScoreDelta = blinkDelta / profile.rapidBlinkDeltaThreshold
                val squintScoreDelta = squintDelta / profile.rapidSquintDeltaThreshold
                val rateScore = closureRatePerSecond / profile.rapidClosureRateThreshold
                rapidScore = max(max(deltaScore, blinkScoreDelta), max(squintScoreDelta, rateScore))
                    .coerceIn(0f, 1.5f)

                val wasOpenEnough = previousClosedProbability <= profile.rapidClosureOpenUpperBound
                val nowClosedEnough = closedProbability >= profile.rapidClosureMinimumClosedProbability
                if (wasOpenEnough && nowClosedEnough && rapidScore >= 1f) {
                    rapidClosureLatchedUntilMs = timestampMs + profile.rapidClosureWindowMs
                }
            }
            if (closedProbability <= profile.rapidClosureResetClosedProbability) {
                rapidClosureLatchedUntilMs = 0L
            }

            previousClosedProbability = closedProbability
            previousBlinkScore = blinkScore
            previousSquintScore = squintScore
            previousTimestampMs = timestampMs

            return RapidClosureSignal(
                score = rapidScore,
                isActive = rapidClosureLatchedUntilMs >= timestampMs
            )
        }
    }

    private val appContext = context.applicationContext
    private val profile = TunableProfile()
    private val detectorLock = Any()
    private val isClosed = AtomicBoolean(false)
    private val isProcessing = AtomicBoolean(false)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Aramata-WinkDetector").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
        }
    }
    private val lastAcceptedFrameAtMs = AtomicLong(0L)
    private val leftEyeState = AdaptiveEyeState(profile.defaultOpenEar, profile.defaultClosedEar, profile.minimumAdaptiveEarSpan)
    private val rightEyeState = AdaptiveEyeState(profile.defaultOpenEar, profile.defaultClosedEar, profile.minimumAdaptiveEarSpan)
    private val leftRapidClosureState = RapidClosureState(profile)
    private val rightRapidClosureState = RapidClosureState(profile)
    private val emissionGate = WinkEmissionGate(
        profile = WinkEmissionProfile(
            winkCooldownMs = profile.winkCooldownMs,
            neutralResetOpenThreshold = profile.neutralResetOpenThreshold,
            rapidClosureResetClosedProbability = profile.rapidClosureResetClosedProbability,
            sameGestureRetriggerMinIntervalMs = profile.sameGestureRetriggerMinIntervalMs
        )
    )

    @Volatile private var latestResult = WinkResult()
    @Volatile var onWinkDetected: ((WinkResult) -> Unit)? = null

    private var faceLandmarker: FaceLandmarker? = createFaceLandmarker()
    private var reusableFrameCopy: ByteArray? = null

    fun processFrame(data: ByteBuffer, frameMetadata: Utils.ImageProcessingUtils.FrameMetadata) {
        if (isClosed.get()) return
        val now = SystemClock.elapsedRealtime()
        val previousAccepted = lastAcceptedFrameAtMs.get()
        if (now - previousAccepted < profile.minProcessIntervalMs) return
        if (!lastAcceptedFrameAtMs.compareAndSet(previousAccepted, now)) return
        if (!isProcessing.compareAndSet(false, true)) return

        val frameBytes = copyFrame(data)
        executor.execute {
            try {
                analyzeFrame(frameBytes, frameMetadata, now)
            } catch (e: Exception) {
                Log.e(TAG, "Adaptive wink analysis failed: ${e.message}", e)
            } finally {
                isProcessing.set(false)
            }
        }
    }

    fun getLatestResult(): WinkResult = latestResult

    private fun createFaceLandmarker(): FaceLandmarker? {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET_PATH)
                .setDelegate(Delegate.CPU)
                .build()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.VIDEO)
                .setNumFaces(1)
                .setMinFaceDetectionConfidence(0.45f)
                .setMinFacePresenceConfidence(0.45f)
                .setMinTrackingConfidence(0.40f)
                .setOutputFaceBlendshapes(true)
                .setOutputFacialTransformationMatrixes(false)
                .build()
            FaceLandmarker.createFromOptions(appContext, options)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize MediaPipe FaceLandmarker: ${e.message}", e)
            latestResult = WinkResult(debugSummary = "Wink MP init failed: ${e.message ?: "unknown"}")
            null
        }
    }

    private fun analyzeFrame(
        frameBytes: ByteArray,
        frameMetadata: Utils.ImageProcessingUtils.FrameMetadata,
        timestampMs: Long
    ) {
        val detector = synchronized(detectorLock) { faceLandmarker } ?: return
        val bitmap = Utils.BitmapUtils.getBitmap(ByteBuffer.wrap(frameBytes), frameMetadata) ?: return
        var mpImage: MPImage? = null

        try {
            mpImage = BitmapImageBuilder(bitmap).build()
            val result = detector.detectForVideo(mpImage, timestampMs)
            val winkResult = buildResult(result, bitmap.width, bitmap.height, timestampMs)
            latestResult = winkResult
            maybeEmitGesture(winkResult)
        } catch (e: Exception) {
            Log.e(TAG, "FaceLandmarker detectForVideo failed: ${e.message}", e)
            latestResult = WinkResult(timestampMs = timestampMs, debugSummary = "Wink detect error: ${e.message ?: "unknown"}")
        } finally {
            try {
                mpImage?.close()
            } catch (_: Exception) {
            }
            Utils.BitmapPoolUtils.globalBitmapPool.release(bitmap)
        }
    }

    private fun buildResult(
        result: FaceLandmarkerResult,
        frameWidth: Int,
        frameHeight: Int,
        timestampMs: Long
    ): WinkResult {
        val faceLandmarks = result.faceLandmarks().firstOrNull()
        if (faceLandmarks == null || faceLandmarks.size < REQUIRED_FACE_LANDMARKS) {
            return WinkResult(timestampMs = timestampMs, faceDetected = false, debugSummary = "Wink: no face")
        }
        val blendshapes = if (result.faceBlendshapes().isPresent) {
            result.faceBlendshapes().get().firstOrNull().orEmpty()
        } else {
            emptyList()
        }
        val leftEye = buildEyeProbability(faceLandmarks, blendshapes, true, timestampMs, frameWidth, frameHeight)
        val rightEye = buildEyeProbability(faceLandmarks, blendshapes, false, timestampMs, frameWidth, frameHeight)
        val gesture = classifyGesture(leftEye, rightEye)
        return WinkResult(
            timestampMs = timestampMs,
            gesture = gesture,
            faceDetected = true,
            leftEye = leftEye,
            rightEye = rightEye,
            debugSummary = buildDebugSummary(gesture, leftEye, rightEye)
        )
    }

    private fun buildEyeProbability(
        landmarks: List<NormalizedLandmark>,
        blendshapes: List<Category>,
        isLeftEye: Boolean,
        timestampMs: Long,
        frameWidth: Int,
        frameHeight: Int
    ): EyeProbability {
        val blinkKey = if (isLeftEye) "eyeBlinkLeft" else "eyeBlinkRight"
        val squintKey = if (isLeftEye) "eyeSquintLeft" else "eyeSquintRight"
        val wideKey = if (isLeftEye) "eyeWideLeft" else "eyeWideRight"
        val lookUpKey = if (isLeftEye) "eyeLookUpLeft" else "eyeLookUpRight"
        val lookDownKey = if (isLeftEye) "eyeLookDownLeft" else "eyeLookDownRight"

        val blinkScore = findBlendshapeScore(blendshapes, blinkKey)
        val squintScore = findBlendshapeScore(blendshapes, squintKey)
        val wideScore = findBlendshapeScore(blendshapes, wideKey)
        val lookUpScore = findBlendshapeScore(blendshapes, lookUpKey)
        val lookDownScore = findBlendshapeScore(blendshapes, lookDownKey)
        val earIndices = if (isLeftEye) LEFT_EAR_INDICES else RIGHT_EAR_INDICES
        val boundsIndices = if (isLeftEye) LEFT_EYE_BOUNDS_INDICES else RIGHT_EYE_BOUNDS_INDICES
        val adaptiveState = if (isLeftEye) leftEyeState else rightEyeState
        val rapidClosureState = if (isLeftEye) leftRapidClosureState else rightRapidClosureState

        val eyeAspectRatio = computeEyeAspectRatio(landmarks, earIndices)
        adaptiveState.observe(eyeAspectRatio, blinkScore, squintScore, wideScore)

        val normalizedEarOpen = adaptiveState.normalizedOpen(eyeAspectRatio)
        val rawOpenEvidence = ((normalizedEarOpen * 0.58f) + ((1f - blinkScore) * 0.24f) + (wideScore * 0.18f))
            .coerceAtLeast(0.01f)
        val rawClosedEvidence = ((blinkScore * 0.55f) + (squintScore * 0.20f) + ((1f - normalizedEarOpen) * 0.25f))
            .coerceAtLeast(0.01f)
        val evidenceTotal = (rawOpenEvidence + rawClosedEvidence).coerceAtLeast(0.01f)
        val closedProbability = (rawClosedEvidence / evidenceTotal).coerceIn(0f, 1f)
        val rapidClosureSignal = rapidClosureState.observe(closedProbability, blinkScore, squintScore, timestampMs)

        return EyeProbability(
            openProbability = (rawOpenEvidence / evidenceTotal).coerceIn(0f, 1f),
            closedProbability = closedProbability,
            blinkScore = blinkScore,
            squintScore = squintScore,
            wideScore = wideScore,
            lookUpScore = lookUpScore,
            lookDownScore = lookDownScore,
            rapidClosureScore = rapidClosureSignal.score,
            rapidClosureActive = rapidClosureSignal.isActive,
            eyeAspectRatio = eyeAspectRatio,
            adaptiveOpenReference = adaptiveState.openReference,
            adaptiveClosedReference = adaptiveState.closedReference,
            bounds = computeEyeBounds(landmarks, boundsIndices, frameWidth, frameHeight)
        )
    }

    private fun classifyGesture(leftEye: EyeProbability, rightEye: EyeProbability): WinkGesture {
        val leftDominance = leftEye.closedProbability - rightEye.closedProbability
        val rightDominance = rightEye.closedProbability - leftEye.closedProbability
        val bilateralVerticalLook = computeBilateralVerticalLook(leftEye, rightEye)
        val isVerticalLookBalanced =
            abs(leftEye.lookUpScore - rightEye.lookUpScore) <= profile.verticalLookBalanceTolerance ||
                abs(leftEye.lookDownScore - rightEye.lookDownScore) <= profile.verticalLookBalanceTolerance
        val suppressForVerticalLook =
            bilateralVerticalLook >= profile.bilateralVerticalLookSuppressionThreshold &&
                isVerticalLookBalanced

        if (leftEye.closedProbability >= profile.bilateralClosedThreshold &&
            rightEye.closedProbability >= profile.bilateralClosedThreshold
        ) {
            return WinkGesture.BOTH_CLOSED
        }
        if (isWinkCandidate(leftEye, rightEye, leftDominance, suppressForVerticalLook)) return WinkGesture.LEFT_WINK
        if (isWinkCandidate(rightEye, leftEye, rightDominance, suppressForVerticalLook)) return WinkGesture.RIGHT_WINK
        return WinkGesture.NONE
    }

    private fun isWinkCandidate(
        closingEye: EyeProbability,
        supportEye: EyeProbability,
        dominance: Float,
        suppressForVerticalLook: Boolean
    ): Boolean {
        if (suppressForVerticalLook && closingEye.blinkScore < profile.verticalLookBlinkOverrideThreshold) {
            return false
        }

        val passesTransitionGate =
            closingEye.rapidClosureActive ||
                (closingEye.blinkScore >= profile.transitionBlinkOverrideThreshold &&
                    closingEye.closedProbability >= profile.winkClosedThreshold)
        if (!passesTransitionGate) return false

        val strongMatch =
            closingEye.closedProbability >= profile.winkClosedThreshold &&
                supportEye.openProbability >= profile.supportOpenThreshold &&
                dominance >= profile.dominanceGapThreshold
        if (strongMatch) return true

        val adaptiveSpan = (closingEye.adaptiveOpenReference - closingEye.adaptiveClosedReference)
            .coerceAtLeast(profile.minimumAdaptiveEarSpan)
        val earClosedAssistLimit = closingEye.adaptiveClosedReference + (adaptiveSpan * profile.earClosedAssistRatio)
        val blinkAssist =
            closingEye.blinkScore >= profile.blinkAssistThreshold ||
                closingEye.squintScore >= profile.squintAssistThreshold ||
                closingEye.eyeAspectRatio <= earClosedAssistLimit

        return closingEye.closedProbability >= profile.softWinkClosedThreshold &&
            supportEye.openProbability >= profile.softSupportOpenThreshold &&
            dominance >= profile.softDominanceGapThreshold &&
            blinkAssist
    }

    private fun computeBilateralVerticalLook(leftEye: EyeProbability, rightEye: EyeProbability): Float {
        val sharedLookUp = min(leftEye.lookUpScore, rightEye.lookUpScore)
        val sharedLookDown = min(leftEye.lookDownScore, rightEye.lookDownScore)
        return max(sharedLookUp, sharedLookDown)
    }

    private fun maybeEmitGesture(result: WinkResult) {
        if (emissionGate.shouldEmit(result.toEmissionInputs())) {
            onWinkDetected?.invoke(result)
        }
    }

    private fun WinkResult.toEmissionInputs(): WinkEmissionInputs {
        return WinkEmissionInputs(
            gesture = gesture.toGateGesture(),
            timestampMs = timestampMs,
            leftOpenProbability = leftEye.openProbability,
            rightOpenProbability = rightEye.openProbability,
            leftClosedProbability = leftEye.closedProbability,
            rightClosedProbability = rightEye.closedProbability,
            leftRapidClosureActive = leftEye.rapidClosureActive,
            rightRapidClosureActive = rightEye.rapidClosureActive
        )
    }

    private fun WinkGesture.toGateGesture(): WinkGateGesture {
        return when (this) {
            WinkGesture.NONE -> WinkGateGesture.NONE
            WinkGesture.LEFT_WINK -> WinkGateGesture.LEFT_WINK
            WinkGesture.RIGHT_WINK -> WinkGateGesture.RIGHT_WINK
            WinkGesture.BOTH_CLOSED -> WinkGateGesture.BOTH_CLOSED
        }
    }

    private fun buildDebugSummary(gesture: WinkGesture, leftEye: EyeProbability, rightEye: EyeProbability): String {
        return "Wink:${gesture.name} | L O:${format(leftEye.openProbability)} C:${format(leftEye.closedProbability)} " +
            "EAR:${formatRatio(leftEye.eyeAspectRatio)} RC:${format(leftEye.rapidClosureScore)}" +
            if (leftEye.rapidClosureActive) "*" else "" +
            " | R O:${format(rightEye.openProbability)} C:${format(rightEye.closedProbability)} " +
            "EAR:${formatRatio(rightEye.eyeAspectRatio)} RC:${format(rightEye.rapidClosureScore)}" +
            if (rightEye.rapidClosureActive) "*" else ""
    }

    private fun copyFrame(data: ByteBuffer): ByteArray {
        val buffer = data.duplicate()
        buffer.rewind()
        val size = buffer.remaining()
        var output = reusableFrameCopy
        if (output == null || output.size != size) {
            output = ByteArray(size)
            reusableFrameCopy = output
        }
        buffer.get(output)
        return output
    }

    private fun computeEyeAspectRatio(landmarks: List<NormalizedLandmark>, indices: IntArray): Float {
        if (indices.any { it < 0 || it >= landmarks.size }) return 0f
        val p1 = landmarks[indices[0]]
        val p2 = landmarks[indices[1]]
        val p3 = landmarks[indices[2]]
        val p4 = landmarks[indices[3]]
        val p5 = landmarks[indices[4]]
        val p6 = landmarks[indices[5]]
        val horizontal = distance(p1, p4).coerceAtLeast(1e-4f)
        val verticalA = distance(p2, p6)
        val verticalB = distance(p3, p5)
        return ((verticalA + verticalB) / (2f * horizontal)).coerceIn(0f, 0.5f)
    }

    private fun computeEyeBounds(
        landmarks: List<NormalizedLandmark>,
        indices: IntArray,
        frameWidth: Int,
        frameHeight: Int
    ): RectF {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = Float.MIN_VALUE
        var maxY = Float.MIN_VALUE
        for (index in indices) {
            if (index < 0 || index >= landmarks.size) continue
            val point = landmarks[index]
            minX = min(minX, point.x() * frameWidth)
            minY = min(minY, point.y() * frameHeight)
            maxX = max(maxX, point.x() * frameWidth)
            maxY = max(maxY, point.y() * frameHeight)
        }
        if (minX == Float.MAX_VALUE || minY == Float.MAX_VALUE) return RectF()
        return RectF(minX, minY, maxX, maxY)
    }

    private fun findBlendshapeScore(blendshapes: List<Category>, categoryName: String): Float {
        for (category in blendshapes) {
            if (category.categoryName().equals(categoryName, ignoreCase = true)) {
                return category.score().coerceIn(0f, 1f)
            }
        }
        return 0f
    }

    private fun distance(p1: NormalizedLandmark, p2: NormalizedLandmark): Float {
        val dx = p1.x() - p2.x()
        val dy = p1.y() - p2.y()
        return sqrt((dx * dx) + (dy * dy))
    }

    private fun format(value: Float): String = String.format("%.2f", value)
    private fun formatRatio(value: Float): String = String.format("%.3f", value)

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        synchronized(detectorLock) {
            try {
                faceLandmarker?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing FaceLandmarker: ${e.message}")
            } finally {
                faceLandmarker = null
            }
        }
        executor.shutdownNow()
    }
}
}
