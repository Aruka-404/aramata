package com.aruka.aramata.service

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.display.DisplayManager
import android.hardware.SensorManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.*
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.aruka.aramata.preference.CameraSource
import com.aruka.aramata.R
import com.aruka.aramata.core.EyeGestureDetector.AdaptiveBlinkDetector
import com.aruka.aramata.core.EyeGestureDetector.AdaptiveWinkDetector
import com.aruka.aramata.preference.UnifiedGraphicsOverlay
import com.aruka.aramata.normalizer.CalibrationCursorAssist
import com.aruka.aramata.normalizer.CursorCommitGate
import com.aruka.aramata.normalizer.CursorHorizontalCenterStabilizer
import com.aruka.aramata.normalizer.CursorMovementNormalizer
import com.aruka.aramata.normalizer.CursorTargetMapper
import com.aruka.aramata.normalizer.ScreenZoneCursorStabilizer
import com.aruka.aramata.normalizer.VerticalAxisMapper
import com.aruka.aramata.core.EyeTrackingCore
import com.aruka.aramata.core.GazeDataManager
import com.aruka.aramata.core.FaceDetectionCore
import com.aruka.aramata.normalizer.DeviceConfig
import com.aruka.aramata.core.HeadPostureCompensator
import com.aruka.aramata.normalizer.AdaptiveHighlightCursorMapper
import com.aruka.aramata.normalizer.LapPostureCursorCompensator
import com.aruka.aramata.normalizer.RawHighPitchCursorCompensator
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * CursorOverlayService - V1.2
 */
class CursorOverlayService : Service() {

    data class ScenarioAwareCursorSettings(
        var baseCursorOpacity: Float = 0.8f,
        var baseCursorSize: Float = 1.0f,
        var baseResponsiveness: Float = 0.7f,
        var baseAnimationDuration: Long = 150L,
        val normalHandheldMultipliers: ScenarioMultipliers = ScenarioMultipliers(1.0f, 1.0f, 1.0f, 1.0f),
        val phoneOnTableMultipliers: ScenarioMultipliers = ScenarioMultipliers(1.1f, 0.9f, 1.2f, 1.1f),
        val phoneOnLapMultipliers: ScenarioMultipliers = ScenarioMultipliers(0.9f, 1.1f, 0.8f, 1.3f),
        val lyingDownMultipliers: ScenarioMultipliers = ScenarioMultipliers(1.0f, 0.8f, 1.4f, 0.9f),
        val phoneTiltedMultipliers: ScenarioMultipliers = ScenarioMultipliers(1.0f, 1.0f, 1.0f, 1.0f),
        val unknownMultipliers: ScenarioMultipliers = ScenarioMultipliers(1.0f, 1.0f, 1.0f, 1.0f)
    )

    data class ScenarioMultipliers(
        val opacityMultiplier: Float,
        val sizeMultiplier: Float,
        val responsivenessMultiplier: Float,
        val smoothingMultiplier: Float
    )

    private data class CursorLogPoint(
        val x: Float,
        val y: Float,
    )

    private data class CursorMappingDiagnostics(
        val rawMapped: CursorLogPoint = CursorLogPoint(Float.NaN, Float.NaN),
        val compensated: CursorLogPoint = CursorLogPoint(Float.NaN, Float.NaN),
        val beforeVertical: CursorLogPoint = CursorLogPoint(Float.NaN, Float.NaN),
        val afterVertical: CursorLogPoint = CursorLogPoint(Float.NaN, Float.NaN),
        val afterScreenZone: CursorLogPoint = CursorLogPoint(Float.NaN, Float.NaN),
        val verticalRawAssistY: Float = Float.NaN,
        val verticalBlend: Float = Float.NaN,
        val verticalRawProgress: Float = Float.NaN,
        val verticalSource: String = "none",
        val screenZoneSource: String = "none",
        val screenZoneActiveRow: Int = -1,
        val screenZoneActiveColumn: String = "none",
        val screenZoneCandidateRow: Int = -1,
        val screenZoneCandidateColumn: String = "none",
        val screenZoneCandidateFrames: Int = 0,
        val screenZoneConfidence: Float = Float.NaN,
        val realWorldStrength: Float = Float.NaN,
        val realWorldPitchProgress: Float = Float.NaN,
        val realWorldDistanceProgress: Float = Float.NaN,
        val realWorldOrientationGate: Float = Float.NaN,
        val rawFaceDistanceCm: Float = Float.NaN,
        val zoom: Float = Float.NaN,
        val realFaceDistanceCm: Float = Float.NaN,
    )

    private data class HighlightPrisonState(
        val rect: CursorMagnetRect,
        val startedAtMs: Long,
        val outsideSinceMs: Long = 0L,
        val blinkExtendedUntilMs: Long = 0L,
        val blinkExtendedStartedAtMs: Long = 0L,
    )

    private enum class BlinkHighlightPrisonResult {
        NONE,
        ACTIVE,
        CONSUMED
    }

    private sealed class CursorLogCommand {
        data class WriteLine(val line: String) : CursorLogCommand()
        data class Flush(val ack: CompletableDeferred<Unit>) : CursorLogCommand()
        data class Close(val ack: CompletableDeferred<Unit>) : CursorLogCommand()
    }

    companion object {
        private const val TAG = "CursorOverlayService_V2"
        private const val CURSOR_TRACE_TAG = "AramataCursorTrace"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "cursor_overlay_channel"
        private const val CALIBRATION_STARTUP_FREEZE_MS = 2_500L
        private const val CURSOR_HIDDEN_ALPHA = 0.03f
        private const val CALIBRATION_CURSOR_MIN_ALPHA = 0.9f
        private const val PASS_THROUGH_WINDOW_ALPHA = 0.8f
        private const val CURSOR_LAYOUT_UPDATE_INTERVAL_MS = 33L
        private const val ACCESSIBILITY_CURSOR_UPDATE_INTERVAL_MS = 33L
        private const val CURSOR_LOG_SAMPLE_INTERVAL_MS = 100L
        private const val CURSOR_LOG_KEEPALIVE_MS = 250L
        private const val DEBUG_LOG_CURSOR_TRACE_TO_LOGCAT = false
        private const val HIGHLIGHT_PRISON_MIN_HOLD_MS = 220L
        private const val HIGHLIGHT_PRISON_MAX_HOLD_MS = 900L
        private const val HIGHLIGHT_PRISON_RELEASE_CONFIRM_MS = 180L
        private const val HIGHLIGHT_BLINK_PRISON_HOLD_MS = 3_000L
        private const val HIGHLIGHT_BLINK_PRISON_FAST_CONFIRM_MS = 1_200L
        private const val HIGHLIGHT_BLINK_CURSOR_FREEZE_MS = 1_000L
        private const val BLINK_EARLY_CURSOR_FREEZE_MS = 420L
        private const val BLINK_EARLY_FREEZE_OPEN_THRESHOLD = 0.48f
        private const val BLINK_EARLY_FREEZE_AVERAGE_THRESHOLD = 0.52f
        private const val BLINK_EARLY_FREEZE_MAX_EYE_GAP = 0.22f
        private const val HIGHLIGHT_BLINK_ARM_MIN_FOCUS_MS = 180L
        private const val VERTICAL_ONLY_PRISON_MIN_HOLD_MS = 90L
        private const val VERTICAL_ONLY_PRISON_MAX_HOLD_MS = 520L
        private const val VERTICAL_ONLY_PRISON_RELEASE_CONFIRM_MS = 70L
        private const val VERTICAL_ONLY_PRISON_EXIT_MARGIN_PX = 8f
        private const val HIGHLIGHT_PRISON_TARGET_EXIT_MARGIN_PX = 96f
        private const val HIGHLIGHT_PRISON_ADJACENT_EXIT_MARGIN_RATIO = 0.22f
        private const val CURSOR_STARTUP_WARMUP_MS = 1_200L
        private const val GESTURE_ARM_CURSOR_FREEZE_MS = 320L
        private const val DEBUG_HORIZONTAL_ONLY_CURSOR = false
        private const val DEBUG_VERTICAL_ONLY_CURSOR = false
        private const val DEBUG_FREEZE_RENDERED_CURSOR_AT_CENTER = false
        const val ACTION_START_OVERLAY = "START_OVERLAY"
        const val ACTION_STOP_OVERLAY = "STOP_OVERLAY"
        const val ACTION_SHARE_CURSOR_LOG = "SHARE_CURSOR_LOG"
        // Camera preview constants
        private const val PREVIEW_WIDTH = 200
        private const val PREVIEW_HEIGHT = 150

        // CONFIGURATION: Complete Monitor Overlay Control
        private const val DEFAULT_COMPLETE_MONITOR_ENABLED = false
        private const val DEBUG_SHOW_CAMERA_PREVIEW = false
        private const val DEBUG_SHOW_GESTURE_OVERLAY = true
        // Enhanced Y-Frame Debug Preview Configuration
        private const val DEBUG_SHOW_ENHANCED_PREVIEW = false
        private var isTrailStarted = true
        private val DEBUG_SHOW_CURSOR_TRAIL = false
        private const val DEBUG_SHOW_FACE_BOX = false
        private var isSurfaceReady = false
        private var isPendingCameraStart = false
        private const val ENHANCED_PREVIEW_WIDTH = 200
        private const val ENHANCED_PREVIEW_HEIGHT = 150
        const val ACTION_START_CALIBRATION_MODE = "START_CALIB_MODE"
        const val ACTION_STOP_CALIBRATION_MODE = "STOP_CALIB_MODE"
        // Broadcast action
        const val ACTION_SERVICE_STOPPED = "com.aruka.aramata.service.STOPPED"

        @Volatile
        var isServiceRunning = false
            private set

        @Volatile
        internal var instance: CursorOverlayService? = null

    }

    // === CURSOR TRAIL DEBUG ===
    private var trailView: CursorTrailView? = null
    private val trailPath = Path()

    private var isCalibrationActive = false
    @Volatile
    private var isCalibrationVisualCleanMode = false
    @Volatile
    private var isCalibrationCameraPreviewVisible = true

    // CONFIGURATION PROPERTY: Toggle for COMPLETE MONITOR v1.1 overlay
    @Volatile
    private var isCompleteMonitorEnabled: Boolean = DEFAULT_COMPLETE_MONITOR_ENABLED

    // Enhanced Y-Frame Debug Preview Properties
    private var enhancedPreviewView: ImageView? = null
    private var enhancedPreviewLabel: TextView? = null
    private var enhancedPreviewContainer: View? = null
    private var isEnhancedPreviewEnabled = DEBUG_SHOW_ENHANCED_PREVIEW

    // Scenario-aware cursor system
    private var scenarioAwareCursorSettings = ScenarioAwareCursorSettings()
    private var scenarioChangeCount = 0L
    private var lastScenarioChangeTime = 0L

    // LAST KNOWN STATE
    var lastPitch: Float = 0f
    var lastYaw: Float = 0f
    var lastRoll: Float = 0f
    var lastFaceDistance: Float = 60f
    var lastZoom: Float = 1f
    var lastFaceCenter: PointF = PointF(0f, 0f)
    var lastLeftBrightness: Int = 128
    var lastRightBrightness: Int = 128
    @Volatile
    private var lastFaceMetricsTimestampMs = 0L
    @Volatile
    private var hasDetectedFace = false

    // Device orientation & model tricking
    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var gyroscope: Sensor? = null
    private var lastAccelerometerReading = FloatArray(3)
    private var lastGyroscopeReading = FloatArray(3)

    @Volatile
    private var currentDeviceOrientation = 0f
    private var lastOrientationUpdate = 0L

    // Accessibility service connection for cursor highlighting and actions
    @Volatile
    private var accessibilityService: AccessibilityServiceModule? = null
    private val adaptiveBlinkDetector = AdaptiveBlinkDetector()
    private val gestureNavigationController = GestureNavigationController(
        debugStateListener = { snapshot ->
            serviceScope.launch {
                handleGestureNavigationStateChanged(snapshot)
            }
        },
        commandHandler = object : GestureNavigationController.CommandHandler {
            override fun onCommandRequested(
                command: GestureNavigationController.GestureCommand,
                timestampMs: Long
            ): Boolean = performGestureCommand(command, timestampMs)
        }
    )
    private var serviceConnectionJob: Job? = null

    // Existing service components
    @Volatile
    private var isShutdown = false
    private var windowManager: WindowManager? = null
    private var cursorView: View? = null
    private var stopButton: View? = null
    private var stopButtonLayoutParams: WindowManager.LayoutParams? = null
    private var overlayActionGroup: View? = null
    private var overlayToggleIconView: ImageView? = null
    private var cursorVisibilityButton: Button? = null
    private var pauseCursorButton: Button? = null
    private var cursorImageView: ImageView? = null
    private var highlightOverlay: View? = null
    private var cameraPreviewView: SurfaceView? = null
    private var surfaceHolder: SurfaceHolder? = null
    private var cameraSource: CameraSource? = null
    private var eyeTrackingCore: EyeTrackingCore? = null
    private var dummyGraphicsOverlay: UnifiedGraphicsOverlay? = null
    private var completeMonitorOverlay: View? = null
    private var completeMonitorPerformanceTextView: TextView? = null
    private var completeMonitorModelTextView: TextView? = null
    private var completeMonitorEyeTextView: TextView? = null
    private var completeMonitorEulerTextView: TextView? = null
    private var gestureDebugOverlay: View? = null
    private var gestureDebugTextView: TextView? = null
    private var completeMonitorUpdateJob: Job? = null
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var gazeUpdateJob: Job? = null
    private var settingsJob: Job? = null
    private var screenWidth = 0
    private var screenHeight = 0
    private var statusBarHeight = 0
    private var navigationBarHeight = 0

    // SMOOTH RENDERING VARIABLES (Choreographer)
    private var animationJob: Job? = null
    private var frameCallback: Choreographer.FrameCallback? = null
    private var lastFrameTimeNs: Long = 0L

    @Volatile private var targetCursorX = 0f
    @Volatile private var targetCursorY = 0f

    private var currentCursorX = 0f
    private var currentCursorY = 0f
    private var lastCursorLayoutX = Int.MIN_VALUE
    private var lastCursorLayoutY = Int.MIN_VALUE
    private var lastCursorLayoutUpdateMs = 0L
    private var lastAccessibilityCursorUpdateMs = 0L
    private val calibrationCursorAssist = CalibrationCursorAssist()
    private var highlightPrisonState: HighlightPrisonState? = null
    private val highlightPrisonTopLeftScratch = PointF()
    private var horizontalOnlyLockedCenterY = Float.NaN
    private var verticalOnlyLockedCenterX = Float.NaN

    private var isFirstRender = true
    private var cursorMovementActivationAtMs = 0L
    private var hasReleasedStartupCursorWarmup = true
    private var currentSettings = CursorSettings()
    private var smoothedCursorX = 0f
    private var smoothedCursorY = 0f
    private var isCursorPaused = false
    private var calibrationStartupFreezeUntilMs = 0L
    private var isCursorVisuallyHidden = false
    private var shouldRestoreCursorOpacity = false
    private var cursorOpacityBeforeHidden = CursorSettings().cursorOpacity
    private var isCursorPauseRequested = false
    private var isOverlayControlsExpanded = false
    private var gestureCursorFreezeUntilMs = 0L
    private var lastGestureNavigationDebugState = "IDLE"
    @Volatile
    private var latestDetectedFace: FaceDetectionCore.DetectedFace? = null
    private var currentCursorLogSessionId: String? = null
    private var currentCursorLogStartTimeMs = 0L
    private var currentCursorLogFile: File? = null
    private var latestCursorLogFile: File? = null
    private var cursorLogWriterJob: Job? = null
    private var cursorLogChannel: Channel<CursorLogCommand>? = null
    private var cursorLogSampleCount = 0L
    private var cursorLogHighlightSampleCount = 0L
    private var lastLoggedCursorTimeMs = 0L
    private var lastLoggedRawModelX = Float.NaN
    private var lastLoggedRawModelY = Float.NaN
    private var lastLoggedTargetX = Float.NaN
    private var lastLoggedTargetY = Float.NaN
    private var lastLoggedRenderedX = Float.NaN
    private var lastLoggedRenderedY = Float.NaN
    private var lastLoggedHighlightSignature: String? = null
    private var latestRawModelPoint = CursorLogPoint(Float.NaN, Float.NaN)
    private var latestTargetPoint = CursorLogPoint(Float.NaN, Float.NaN)
    private var latestPredictedTargetPoint = CursorLogPoint(Float.NaN, Float.NaN)
    private var latestCursorMappingDiagnostics = CursorMappingDiagnostics()

    private val sensorEventListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            when (event?.sensor?.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    System.arraycopy(event.values, 0, lastAccelerometerReading, 0, event.values.size)
                    updateDeviceOrientation()
                }
                Sensor.TYPE_GYROSCOPE -> {
                    System.arraycopy(event.values, 0, lastGyroscopeReading, 0, event.values.size)
                }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isShutdown = false
        when (intent?.action) {
            ACTION_START_OVERLAY -> {
                TestTelemetryManager.beginSession(this, "cursor_overlay")
                TestTelemetryManager.recordEvent(this, "overlay_start_received")
                if (canDrawOverlays()) {
                    if (cursorView == null && stopButton == null) {
                        startForegroundService()
                        startOverlay()
                    } else {
                        Log.d(TAG, "Overlay already active; ignoring duplicate start request")
                    }
                } else {
                    Toast.makeText(this, "Overlay permission required", Toast.LENGTH_SHORT).show()
                    stopSelf()
                }
            }
            ACTION_STOP_OVERLAY -> {
                stopOverlay()
                stopSelf()
            }
            ACTION_SHARE_CURSOR_LOG -> {
                shareLatestCursorLog()
            }
            ACTION_START_CALIBRATION_MODE -> {
                TestTelemetryManager.beginSession(this, "calibration_overlay")
                TestTelemetryManager.recordEvent(this, "calibration_overlay_start_received")
                if (canDrawOverlays()) {
                    if (cursorView == null && stopButton == null) {
                        startForegroundService()
                        startOverlay()
                    }
                } else {
                    Toast.makeText(this, "Overlay permission required", Toast.LENGTH_SHORT).show()
                    stopSelf()
                    return START_NOT_STICKY
                }

                isCalibrationActive = true
                calibrationStartupFreezeUntilMs =
                    SystemClock.elapsedRealtime() + CALIBRATION_STARTUP_FREEZE_MS
                GazeDataManager.setCalibrationMode(true)
                updateCursorPausedState()
                applyCalibrationVisualState()
                Log.d(TAG, "Calibration Mode: ON")
            }
            ACTION_STOP_CALIBRATION_MODE -> {
                isCalibrationActive = false
                calibrationStartupFreezeUntilMs = 0L
                GazeDataManager.setCalibrationMode(false)
                isCalibrationVisualCleanMode = false
                isCalibrationCameraPreviewVisible = true
                clearCalibrationAssistTarget()
                updateCursorPausedState()
                applyCalibrationVisualState()
                Log.d(TAG, "Calibration Mode: OFF")
            }
        }
        return START_STICKY
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    private fun initializeCameraAndProcessing() {
        try {
            Log.d(TAG, "Initializing Camera & MLKit Processing...")
            dummyGraphicsOverlay = UnifiedGraphicsOverlay(this)
            dummyGraphicsOverlay?.setFullScreenMode(true)

            val detectionConfig = FaceDetectionCore.DetectionConfig(
                performanceMode = FaceDetectionCore.DetectionConfig.PerformanceMode.FAST,
                landmarkMode = FaceDetectionCore.DetectionConfig.LandmarkMode.ALL,
                contourMode = FaceDetectionCore.DetectionConfig.ContourMode.ALL,
                classificationMode = FaceDetectionCore.DetectionConfig.ClassificationMode.ALL,
                minFaceSize = 0.1f,
                enableTracking = true
            )

            cameraSource = CameraSource(this, dummyGraphicsOverlay!!).apply {
                setFacing(CameraSource.CAMERA_FACING_FRONT)
            }

            eyeTrackingCore = EyeTrackingCore(this, detectionConfig, cameraSource)
            eyeTrackingCore?.onFaceDetectedCallback = { face ->
                latestDetectedFace = face
                if (face != null) {
                    val filteredPose = HeadPostureCompensator.observePose(
                        face.orientation.pitch,
                        face.orientation.yaw,
                        face.orientation.roll
                    )
                    lastPitch = filteredPose.pitch
                    lastYaw = filteredPose.yaw
                    lastRoll = filteredPose.roll
                    lastFaceCenter = PointF(
                        face.boundingBox.exactCenterX(),
                        face.boundingBox.exactCenterY()
                    )
                    hasDetectedFace = true
                    lastFaceMetricsTimestampMs = SystemClock.elapsedRealtime()
                    freezeCursorOnEarlyBlinkClosure(
                        leftOpenProbability = face.eyeData.leftEyeOpenProbability,
                        rightOpenProbability = face.eyeData.rightEyeOpenProbability,
                        timestampMs = lastFaceMetricsTimestampMs
                    )
                    if (adaptiveBlinkDetector.update(
                            leftOpenProbability = face.eyeData.leftEyeOpenProbability,
                            rightOpenProbability = face.eyeData.rightEyeOpenProbability,
                            timestampMs = lastFaceMetricsTimestampMs
                        )
                    ) {
                        handleBlinkResult(lastFaceMetricsTimestampMs)
                    }
                } else {
                    hasDetectedFace = false
                    adaptiveBlinkDetector.onFaceMissing(SystemClock.elapsedRealtime())
                    gestureNavigationController.onTrackingLost()
                }

                eyeTrackingCore?.let { processor ->
                    lastFaceDistance = processor.getLastFaceDistance()
                    lastLeftBrightness = processor.leftFaceBrightness
                    lastRightBrightness = processor.rightFaceBrightness
                }
                lastZoom = cameraSource?.getCurrentZoom() ?: lastZoom
            }
            eyeTrackingCore?.onWinkDetectedCallback = { result ->
                handleWinkResult(result)
            }
            cameraSource?.setEyeTrackingProcessor(eyeTrackingCore)
            setupEnhancedPreviewCallback()

            isPendingCameraStart = true
            if (isSurfaceReady) startCameraWithSurface()

        } catch (e: Exception) {
            Log.e(TAG, "Error initializing camera and processing: ${e.message}")
            throw e
        }
    }

    fun hasFreshFaceMetrics(maxAgeMs: Long = 1_500L): Boolean {
        if (!hasDetectedFace) return false
        return SystemClock.elapsedRealtime() - lastFaceMetricsTimestampMs <= maxAgeMs
    }

    private fun resolveAccessibilityService(): AccessibilityServiceModule? {
        val liveInstance = AccessibilityServiceModule.getInstance()
        if (liveInstance != null) {
            accessibilityService = liveInstance
            return liveInstance
        }
        accessibilityService = null
        return null
    }

    private fun handleBlinkResult(timestampMs: Long) {
        serviceScope.launch {
            if (isShutdown) {
                Log.d(TAG, "Blink ignored by service: shutdown")
                return@launch
            }
            if (isCalibrationActive) {
                Log.d(TAG, "Blink ignored by service: calibration active")
                TestTelemetryManager.recordEvent(this@CursorOverlayService, "blink_ignored", JSONObject().put("reason", "calibration_active"))
                return@launch
            }
            if (!hasFreshFaceMetrics()) {
                Log.d(TAG, "Blink ignored by service: stale face metrics")
                TestTelemetryManager.recordEvent(this@CursorOverlayService, "blink_ignored", JSONObject().put("reason", "stale_face_metrics"))
                return@launch
            }
            TestTelemetryManager.recordEvent(this@CursorOverlayService, "blink_detected")
            if (gestureNavigationController.isBlinkTapArmed() &&
                !hasActiveBlinkHighlightPrison(timestampMs)
            ) {
                Log.d(TAG, "Blink ignored: previous blink tap arm expired")
                gestureNavigationController.reset()
                TestTelemetryManager.recordEvent(
                    this@CursorOverlayService,
                    "blink_ignored",
                    JSONObject().put("reason", "blink_tap_arm_expired")
                )
                return@launch
            }
            val blinkHighlightPrisonResult = handleBlinkHighlightPrison(timestampMs)
            if (blinkHighlightPrisonResult == BlinkHighlightPrisonResult.CONSUMED) {
                return@launch
            }
            if (blinkHighlightPrisonResult == BlinkHighlightPrisonResult.NONE &&
                !gestureNavigationController.isWinkNavigationArmed()
            ) {
                Log.d(TAG, "Blink ignored: no highlight prison for double-blink tap")
                if (gestureNavigationController.isBlinkTapArmed()) {
                    Log.d(TAG, "Blink arm reset: highlight prison missing")
                    gestureNavigationController.reset()
                }
                TestTelemetryManager.recordEvent(
                    this@CursorOverlayService,
                    "blink_ignored",
                    JSONObject().put("reason", "no_highlight_prison")
                )
                return@launch
            }
            freezeCursorForBlink(timestampMs)
            gestureNavigationController.onBlinkDetected(timestampMs)
        }
    }

    private fun handleWinkResult(result: AdaptiveWinkDetector.WinkResult) {
        serviceScope.launch {
            if (isShutdown) {
                Log.d(TAG, "Wink ignored by service: shutdown ${result.debugSummary}")
                return@launch
            }
            if (isCalibrationActive) {
                Log.d(TAG, "Wink ignored by service: calibration active ${result.debugSummary}")
                TestTelemetryManager.recordEvent(
                    this@CursorOverlayService,
                    "wink_ignored",
                    JSONObject()
                        .put("reason", "calibration_active")
                        .put("summary", result.debugSummary)
                )
                return@launch
            }
            if (!result.faceDetected) {
                Log.d(TAG, "Wink ignored by service: no face")
                TestTelemetryManager.recordEvent(this@CursorOverlayService, "wink_ignored", JSONObject().put("reason", "no_face"))
                return@launch
            }
            if (!hasFreshFaceMetrics()) {
                Log.d(TAG, "Wink ignored by service: stale face metrics ${result.debugSummary}")
                gestureNavigationController.onTrackingLost()
                TestTelemetryManager.recordEvent(
                    this@CursorOverlayService,
                    "wink_ignored",
                    JSONObject()
                        .put("reason", "stale_face_metrics")
                        .put("summary", result.debugSummary)
                )
                return@launch
            }
            TestTelemetryManager.recordEvent(
                this@CursorOverlayService,
                "wink_detected",
                JSONObject()
                    .put("gesture", result.gesture.name)
                    .put("summary", result.debugSummary)
            )
            gestureNavigationController.onWinkDetected(result)
        }
    }

    private fun handleBlinkHighlightPrison(timestampMs: Long): BlinkHighlightPrisonResult {
        val service = accessibilityService ?: return BlinkHighlightPrisonResult.NONE
        val activePrison = highlightPrisonState
        val hasActiveBlinkPrison = hasActiveBlinkHighlightPrison(timestampMs)

        if (hasActiveBlinkPrison) {
            val blinkPrisonAgeMs = timestampMs - activePrison!!.blinkExtendedStartedAtMs
            return if (blinkPrisonAgeMs <= HIGHLIGHT_BLINK_PRISON_FAST_CONFIRM_MS) {
                Log.d(TAG, "Blink highlight prison confirmed for tap age=${blinkPrisonAgeMs}ms")
                freezeCursorForBlink(timestampMs)
                BlinkHighlightPrisonResult.ACTIVE
            } else {
                Log.d(TAG, "Blink highlight prison cancelled by delayed blink age=${blinkPrisonAgeMs}ms")
                clearHighlightPrison()
                gestureNavigationController.reset()
                BlinkHighlightPrisonResult.CONSUMED
            }
        }

        val highlightedRect = service.getHighlightedRect() ?: return BlinkHighlightPrisonResult.NONE
        val center = getCurrentCursorCenter() ?: return BlinkHighlightPrisonResult.NONE

        if (!highlightedRect.contains(center.x, center.y)) {
            return BlinkHighlightPrisonResult.NONE
        }

        val focusedPrison = activePrison
        if (focusedPrison == null || !sameHighlightRect(focusedPrison.rect, highlightedRect)) {
            Log.d(TAG, "Blink ignored: highlight has no active focus prison")
            return BlinkHighlightPrisonResult.NONE
        }
        val focusAgeMs = timestampMs - focusedPrison.startedAtMs
        if (focusAgeMs < HIGHLIGHT_BLINK_ARM_MIN_FOCUS_MS) {
            Log.d(TAG, "Blink ignored: highlight focus too young age=${focusAgeMs}ms")
            return BlinkHighlightPrisonResult.NONE
        }

        highlightPrisonState = focusedPrison.copy(
            blinkExtendedUntilMs = timestampMs + HIGHLIGHT_BLINK_PRISON_HOLD_MS,
            blinkExtendedStartedAtMs = timestampMs,
        )
        freezeCursorForBlink(timestampMs)
        Log.d(TAG, "Blink highlight prison armed until=${timestampMs + HIGHLIGHT_BLINK_PRISON_HOLD_MS}")
        return BlinkHighlightPrisonResult.ACTIVE
    }

    private fun hasActiveBlinkHighlightPrison(timestampMs: Long): Boolean {
        val activePrison = highlightPrisonState ?: return false
        return timestampMs < activePrison.blinkExtendedUntilMs
    }

    private fun freezeCursorForBlink(timestampMs: Long) {
        gestureCursorFreezeUntilMs = maxOf(
            gestureCursorFreezeUntilMs,
            timestampMs + HIGHLIGHT_BLINK_CURSOR_FREEZE_MS
        )
    }

    private fun freezeCursorOnEarlyBlinkClosure(
        leftOpenProbability: Float?,
        rightOpenProbability: Float?,
        timestampMs: Long
    ) {
        if (isCalibrationActive || isShutdown) return
        val left = leftOpenProbability ?: return
        val right = rightOpenProbability ?: return
        val eyeGap = abs(left - right)
        val averageOpen = (left + right) / 2f
        val bothEyesClosing = left <= BLINK_EARLY_FREEZE_OPEN_THRESHOLD &&
            right <= BLINK_EARLY_FREEZE_OPEN_THRESHOLD
        val alignedModerateClosure = averageOpen <= BLINK_EARLY_FREEZE_AVERAGE_THRESHOLD &&
            eyeGap <= BLINK_EARLY_FREEZE_MAX_EYE_GAP

        if (bothEyesClosing || alignedModerateClosure) {
            gestureCursorFreezeUntilMs = maxOf(
                gestureCursorFreezeUntilMs,
                timestampMs + BLINK_EARLY_CURSOR_FREEZE_MS
            )
        }
    }

    private fun performGestureCommand(
        command: GestureNavigationController.GestureCommand,
        timestampMs: Long
    ): Boolean {
        if (!isGestureCommandEnabled(command)) {
            Log.d(TAG, "Gesture command ignored by settings: $command")
            TestTelemetryManager.recordEvent(
                this,
                "gesture_command_ignored",
                JSONObject()
                    .put("command", command.name)
                    .put("reason", "disabled_by_settings")
            )
            return false
        }
        val service = resolveAccessibilityService() ?: run {
            TestTelemetryManager.recordEvent(
                this,
                "gesture_command_ignored",
                JSONObject()
                    .put("command", command.name)
                    .put("reason", "accessibility_unavailable")
            )
            return false
        }
        return try {
            val result = when (command) {
                GestureNavigationController.GestureCommand.CLICK -> performGestureClick(service, timestampMs)
                GestureNavigationController.GestureCommand.BACK -> service.performBackAction()
                GestureNavigationController.GestureCommand.HOME -> service.performHomeAction()
                GestureNavigationController.GestureCommand.SCROLL_UP -> service.performScrollUpAction()
                GestureNavigationController.GestureCommand.SCROLL_DOWN -> service.performScrollDownAction()
            }
            TestTelemetryManager.recordEvent(
                this,
                "gesture_command_executed",
                JSONObject()
                    .put("command", command.name)
                    .put("success", result)
                    .put("cursor", getCurrentCursorCenter()?.let { point ->
                        JSONObject().put("x", point.x).put("y", point.y)
                    } ?: JSONObject.NULL)
            )
            result
        } catch (e: Exception) {
            Log.e(TAG, "Gesture command failed: $command ${e.message}", e)
            TestTelemetryManager.recordEvent(
                this,
                "gesture_command_failed",
                JSONObject()
                    .put("command", command.name)
                    .put("error", e.message ?: "unknown")
            )
            false
        }
    }

    private fun isGestureCommandEnabled(command: GestureNavigationController.GestureCommand): Boolean {
        return when (command) {
            GestureNavigationController.GestureCommand.CLICK -> currentSettings.doubleBlinkTapEnabled
            GestureNavigationController.GestureCommand.BACK -> currentSettings.leftWinkBlinkEnabled
            GestureNavigationController.GestureCommand.HOME -> currentSettings.rightWinkBlinkEnabled
            GestureNavigationController.GestureCommand.SCROLL_UP -> currentSettings.leftWinkLeftWinkEnabled
            GestureNavigationController.GestureCommand.SCROLL_DOWN -> currentSettings.rightWinkRightWinkEnabled
        }
    }

    private fun performGestureClick(service: AccessibilityServiceModule, timestampMs: Long): Boolean {
        val blinkPrison = highlightPrisonState
        if (blinkPrison == null || timestampMs > blinkPrison.blinkExtendedUntilMs) {
            Log.d(TAG, "Gesture click rejected: no active blink highlight prison @ $timestampMs")
            return false
        }

        val clickX = blinkPrison.rect.left + (blinkPrison.rect.width / 2f)
        val clickY = blinkPrison.rect.top + (blinkPrison.rect.height / 2f)
        service.updateCursorPosition(clickX, clickY, screenWidth, screenHeight)
        if (!service.hasHighlightedElement()) {
            Log.d(TAG, "Gesture click rejected: no highlighted element @ $timestampMs")
            return false
        }
        val clicked = service.performClickOnHighlightedElement()
        if (clicked) {
            clearHighlightPrison()
        }
        return clicked
    }

    fun setCalibrationAssistTarget(
        targetX: Float,
        targetY: Float,
        activationRadiusPx: Float,
        prisonHalfSizePx: Float,
        magnetStrength: Float
    ) {
        calibrationCursorAssist.setTarget(
            targetX = targetX,
            targetY = targetY,
            activationRadiusPx = activationRadiusPx,
            prisonHalfSizePx = prisonHalfSizePx,
            magnetStrength = magnetStrength
        )
        calibrationCursorAssist.forceEngageTarget()
    }

    fun clearCalibrationAssistTarget() {
        calibrationCursorAssist.clear()
    }

    fun setCalibrationVisualCleanMode(enabled: Boolean) {
        isCalibrationVisualCleanMode = enabled
        applyCalibrationVisualState()
    }

    fun setCalibrationCameraPreviewVisible(enabled: Boolean) {
        isCalibrationCameraPreviewVisible = enabled
        applyCalibrationVisualState()
    }

    fun getCurrentCursorCenter(): PointF? {
        val cursor = cursorView ?: return null
        val cursorWidth = cursor.width.takeIf { it > 0 } ?: cursor.measuredWidth.takeIf { it > 0 } ?: 0
        val cursorHeight = cursor.height.takeIf { it > 0 } ?: cursor.measuredHeight.takeIf { it > 0 } ?: 0

        return PointF(
            currentCursorX + (cursorWidth / 2f),
            currentCursorY + (cursorHeight / 2f)
        )
    }

    fun getLatestRawModelGazePoint(): PointF? {
        return eyeTrackingCore?.getLatestRawModelGazePoint()
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    private fun startCameraWithSurface() {
        if (isShutdown || !isSurfaceReady) return
        try {
            cameraSource?.let { camera ->
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    val holder = surfaceHolder
                    if (holder != null && isSurfaceReady) {
                        camera.start(holder)
                        startGazeDataCollection()
                        isPendingCameraStart = false
                        Log.d(TAG, "✅ Camera started")
                    } else {
                        isPendingCameraStart = true
                    }
                } else {
                    throw SecurityException("Camera permission not granted")
                }
            } ?: throw IllegalStateException("Camera source is null")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting camera: ${e.message}")
            isPendingCameraStart = false
        }
    }

    // SERVICE LIFECYCLE
    override fun onCreate() {
        super.onCreate()
        instance = this
        isServiceRunning = true

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        getScreenDimensions()
        createNotificationChannel()

        initializeGazeDataManager()
        initializeDeviceOrientationMonitoring()
        initializeScenarioAwareCursorSettings()
        connectToAccessibilityService()

        if (DeviceConfig.USE_CUSTOM_DEVICE) {
            DeviceConfig.initializeDeviceConfig(this)
        }

        Log.d(TAG, "Complete Monitor: ${if (isCompleteMonitorEnabled) "enabled" else "disabled"}")
        Log.d(TAG, "Enhanced Y-Frame Preview: ${if (isEnhancedPreviewEnabled) "enabled" else "disabled"}")
    }

    private fun startGazeDataCollection() {
        gazeUpdateJob = serviceScope.launch {
            try {
                GazeDataManager.rawMappedGazePoint.collectLatest { gazePointF ->
                    if (isShutdown) return@collectLatest
                    updateCursorPosition(gazePointF.x, gazePointF.y)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in gaze data collection: ${e.message}")
            }
        }
    }

    private fun startAnimationLoop() {
        animationJob?.cancel()
        animationJob = null
        frameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }

        isCursorPauseRequested = false
        updateCursorPausedState()
        isFirstRender = true
        lastFrameTimeNs = System.nanoTime()

        frameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (isShutdown || cursorView == null || windowManager == null) return
                updateCursorPausedState()
                if (isCursorPaused) {
                    lastFrameTimeNs = frameTimeNanos
                    Choreographer.getInstance().postFrameCallback(this)
                    return
                }

                val dt = (frameTimeNanos - lastFrameTimeNs) / 1_000_000_000f
                lastFrameTimeNs = frameTimeNanos
                val cappedDt = dt.coerceIn(0f, 0.05f)

                try {
                    val nowMs = SystemClock.elapsedRealtime()
                    val isStartupWarmupActive = isStartupCursorWarmupActive(nowMs)
                    if (isStartupWarmupActive) {
                        keepCursorAtScreenCenter(cursorView!!)
                    } else {
                        releaseStartupCursorWarmupIfNeeded(cursorView!!)
                    }

                    val isGestureArmFreezeActive = nowMs < gestureCursorFreezeUntilMs
                    if (!isStartupWarmupActive && isGestureArmFreezeActive) {
                    } else if (!isStartupWarmupActive && (isFirstRender || calibrationCursorAssist.isEngaged)) {
                        currentCursorX = targetCursorX
                        currentCursorY = targetCursorY
                    } else if (!isStartupWarmupActive) {
                        moveRawCursorTowardTarget(cappedDt)
                    }
                    isFirstRender = false

                    clampCurrentCursorToCalibrationPrison(cursorView!!)
                    if (DEBUG_FREEZE_RENDERED_CURSOR_AT_CENTER && !isCalibrationActive) {
                        freezeRenderedCursorAtScreenCenter(cursorView!!)
                    }
                    val renderedCenterX = currentCursorX + (cursorView!!.width / 2f)
                    val renderedCenterY = currentCursorY + (cursorView!!.height / 2f)
                    smoothedCursorX = renderedCenterX
                    smoothedCursorY = renderedCenterY

                    val params = cursorView?.layoutParams as? WindowManager.LayoutParams
                    if (params != null) {
                        val nextLayoutX = currentCursorX.toInt()
                        val nextLayoutY = currentCursorY.toInt()
                        val layoutUpdateDue = nowMs - lastCursorLayoutUpdateMs >= CURSOR_LAYOUT_UPDATE_INTERVAL_MS
                        if (layoutUpdateDue && (nextLayoutX != lastCursorLayoutX || nextLayoutY != lastCursorLayoutY)) {
                            params.x = nextLayoutX
                            params.y = nextLayoutY
                            params.alpha = PASS_THROUGH_WINDOW_ALPHA
                            windowManager?.updateViewLayout(cursorView, params)
                            lastCursorLayoutX = nextLayoutX
                            lastCursorLayoutY = nextLayoutY
                            lastCursorLayoutUpdateMs = nowMs
                        }

                        if (DEBUG_SHOW_CURSOR_TRAIL && trailView != null) {
                            if (!isTrailStarted) {
                                trailPath.moveTo(renderedCenterX, renderedCenterY)
                                isTrailStarted = true
                            } else {
                                trailPath.lineTo(renderedCenterX, renderedCenterY)
                            }
                            trailView?.invalidate()
                        }

                        if (nowMs - lastAccessibilityCursorUpdateMs >= ACCESSIBILITY_CURSOR_UPDATE_INTERVAL_MS) {
                            accessibilityService?.updateCursorPosition(
                                renderedCenterX,
                                renderedCenterY,
                                screenWidth,
                                screenHeight
                            )
                            lastAccessibilityCursorUpdateMs = nowMs
                        }
                    }
                    logCursorSampleIfNeeded(
                        renderedCenterX = renderedCenterX,
                        renderedCenterY = renderedCenterY,
                        highlightRect = accessibilityService?.getHighlightedRect(),
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Error in animation loop: ${e.message}")
                }

                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        Choreographer.getInstance().postFrameCallback(frameCallback!!)
    }

    private fun unregisterSensorsSafely() {
        val sm = sensorManager ?: return
        try {
            sm.unregisterListener(sensorEventListener)
        } catch (e: Exception) {
            Log.w(TAG, "Sensor unregister error: ${e.message}")
        }
        accelerometer = null
        gyroscope = null
        sensorManager = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ENHANCED Y-FRAME DEBUG PREVIEW CREATION
    private fun createEnhancedPreviewOverlay() {
        if (!isEnhancedPreviewEnabled) return
        try {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(8, 8, 8, 8)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(Color.BLACK)
                    cornerRadius = 8f
                    setStroke(2, Color.YELLOW)
                }
            }

            val label = TextView(this).apply {
                text = "ENHANCED Y-FRAME (Input to MLKit)"
                setTextColor(Color.YELLOW)
                textSize = 8f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }

            val imageView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ENHANCED_PREVIEW_WIDTH,
                    ENHANCED_PREVIEW_HEIGHT
                )
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.BLACK)
            }

            container.addView(label)
            container.addView(imageView)

            val previewX = (screenWidth - ENHANCED_PREVIEW_WIDTH) / 2
            val previewY = 50 + PREVIEW_HEIGHT + 20

            val layoutParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = previewX
                y = previewY
            }

            windowManager?.addView(container, layoutParams)
            this.enhancedPreviewView = imageView
            this.enhancedPreviewLabel = label
            this.enhancedPreviewContainer = container

        } catch (e: Exception) {
            Log.e(TAG, "Error creating enhanced preview: ${e.message}", e)
        }
    }

    private fun setupEnhancedPreviewCallback() {
        if (!isEnhancedPreviewEnabled) return

        cameraSource?.setEnhancedPreviewCallback(object : CameraSource.EnhancedPreviewCallback {
            override fun onEnhancedFrame(yData: ByteArray, width: Int, height: Int) {
                serviceScope.launch(Dispatchers.Default) {
                    try {
                        val bitmap = convertYChannelToBitmap(yData, width, height)
                        withContext(Dispatchers.Main) {
                            if (!isShutdown && enhancedPreviewView != null) {
                                enhancedPreviewView?.setImageBitmap(bitmap)
                                val processor = eyeTrackingCore
                                if (processor != null) {
                                    val prepTime = processor.getLastPreprocessingTime()
                                    val infTime = processor.getLastInferenceTime()
                                    enhancedPreviewLabel?.text =
                                        "ENHANCED Y-FRAME | Prep:${prepTime}ms Inf:${infTime}ms"
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error updating enhanced preview: ${e.message}")
                    }
                }
            }
        })
        cameraSource?.setEnhancedPreviewEnabled(true)
    }

    private fun convertYChannelToBitmap(yData: ByteArray, width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)

        for (i in yData.indices) {
            val gray = yData[i].toInt() and 0xFF
            pixels[i] = Color.rgb(gray, gray, gray)
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)

        val matrix = Matrix().apply {
            preScale(-1f, 1f)
            postRotate(90f)
        }

        val rotatedBitmap = Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
        ).copy(Bitmap.Config.ARGB_8888, true)
        bitmap.recycle()

        if (DEBUG_SHOW_FACE_BOX) {
            latestDetectedFace?.let { face ->
                val canvas = Canvas(rotatedBitmap)
                val boxPaint = Paint().apply {
                    color = Color.RED
                    style = Paint.Style.STROKE
                    strokeWidth = 3f
                }
                val axisPaint = Paint().apply {
                    color = Color.CYAN
                    style = Paint.Style.STROKE
                    strokeWidth = 2f
                    pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
                }
                val textPaint = Paint().apply {
                    color = Color.CYAN
                    textSize = 20f
                    typeface = Typeface.DEFAULT_BOLD
                }

                val box = face.boundingBox
                val mirroredBoxLeft = rotatedBitmap.width - box.right
                val mirroredBoxRight = rotatedBitmap.width - box.left
                val boxCenterX = (mirroredBoxLeft + mirroredBoxRight) / 2f

                canvas.drawRect(
                    mirroredBoxLeft.toFloat(),
                    box.top.toFloat(),
                    mirroredBoxRight.toFloat(),
                    box.bottom.toFloat(),
                    boxPaint
                )
                canvas.drawLine(
                    boxCenterX,
                    box.top.toFloat(),
                    boxCenterX,
                    box.bottom.toFloat(),
                    axisPaint
                )
                canvas.drawText("L-ZONE", mirroredBoxLeft + 10f, box.top - 10f, textPaint)
                canvas.drawText("R-ZONE", boxCenterX + 10f, box.top - 10f, textPaint)
                canvas.drawText("AXIS", boxCenterX - 20f, box.bottom + 25f, textPaint)

                val eyeContourPaint = Paint().apply {
                    color = Color.GREEN
                    style = Paint.Style.STROKE
                    strokeWidth = 2f
                }
                fun drawEye(contourPoints: List<FaceDetectionCore.Point2D>?) {
                    if (contourPoints.isNullOrEmpty()) return
                    val path = Path()
                    val startX = rotatedBitmap.width - contourPoints[0].x
                    val startY = contourPoints[0].y
                    path.moveTo(startX, startY)
                    for (point in contourPoints) {
                        path.lineTo(rotatedBitmap.width - point.x, point.y)
                    }
                    path.close()
                    canvas.drawPath(path, eyeContourPaint)
                }
                drawEye(face.eyeData.leftEyeContour)
                drawEye(face.eyeData.rightEyeContour)
            }
        }
        return rotatedBitmap
    }

    private fun connectToAccessibilityService() {
        try {
            if (serviceConnectionJob?.isActive == true) return

            resolveAccessibilityService()?.let { service ->
                try {
                    service.restartScanner()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to restart accessibility scanner: ${e.message}")
                }
                return
            }

            Log.d(TAG, "Connecting to AccessibilityService for Cursor/Element support...")
            serviceConnectionJob = serviceScope.launch {
                var retryCount = 0
                while (retryCount < 10 && !isShutdown) {
                    accessibilityService = resolveAccessibilityService()
                    if (accessibilityService != null) {
                        Log.d(TAG, "✅ AccessibilityServiceModule connected")
                        withContext(Dispatchers.Main) {
                            accessibilityService?.restartScanner()
                            Toast.makeText(
                                this@CursorOverlayService,
                                "✅ Connected to A11y Service",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        break
                    } else {
                        delay(1000)
                        retryCount++
                    }
                }
                if (accessibilityService == null) {
                    Log.w(TAG, "Failed to connect to AccessibilityServiceModule.")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error connecting to Accessibility Service: ${e.message}")
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        return try {
            val enabledServices = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            enabledServices?.contains("${packageName}/${AccessibilityServiceModule::class.java.name}") == true
        } catch (e: Exception) {
            false
        }
    }

    private fun initializeGazeDataManager() {
        try {
            HeadPostureCompensator.loadBaseline(this)
            GazeDataManager.initialize(this)
            GazeDataManager.updateScreenDimensions(screenWidth.toFloat(), screenHeight.toFloat())
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing GazeDataManager: ${e.message}")
        }
    }

    private fun initializeDeviceOrientationMonitoring() {
        try {
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            gyroscope = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            accelerometer?.let { sensorManager?.registerListener(sensorEventListener, it, SensorManager.SENSOR_DELAY_UI) }
            gyroscope?.let { sensorManager?.registerListener(sensorEventListener, it, SensorManager.SENSOR_DELAY_UI) }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing device orientation monitoring: ${e.message}")
        }
    }

    private fun initializeScenarioAwareCursorSettings() {
        CursorSettingsManager.initialize(this)
        scenarioAwareCursorSettings = ScenarioAwareCursorSettings()
        observeSettings()
    }

    private fun startForegroundService() {
        val notification = buildServiceNotification("Cursor tracking enabled")
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun buildServiceNotification(message: String): Notification {
        val stopIntent = Intent(this, CursorOverlayService::class.java).apply {
            action = ACTION_STOP_OVERLAY
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val shareIntent = Intent(this, CursorOverlayService::class.java).apply {
            action = ACTION_SHARE_CURSOR_LOG
        }
        val sharePendingIntent = PendingIntent.getService(
            this,
            1,
            shareIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_visibility)
            .setOngoing(true)
            .addAction(R.drawable.ic_share, getString(R.string.overlay_action_share_log), sharePendingIntent)
            .addAction(R.drawable.ic_stop, getString(R.string.notification_stop_action), stopPendingIntent)
            .build()
    }

    private fun updateDeviceOrientation() {
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastOrientationUpdate < 100) return
        try {
            val x = lastAccelerometerReading[0]
            val y = lastAccelerometerReading[1]
            val z = lastAccelerometerReading[2]
            val pitch = atan2(-x, kotlin.math.sqrt(y * y + z * z)) * 180 / kotlin.math.PI
            val displayRotation = getPrimaryDisplayRotation()
            val displayAngle = when (displayRotation) {
                Surface.ROTATION_0 -> 0f
                Surface.ROTATION_90 -> 90f
                Surface.ROTATION_180 -> 180f
                Surface.ROTATION_270 -> 270f
                else -> 0f
            }
            currentDeviceOrientation = (displayAngle + pitch.toFloat()) % 360f
            lastOrientationUpdate = currentTime
        } catch (e: Exception) {
            Log.e(TAG, "Error updating device orientation: ${e.message}")
        }
    }

    private fun observeSettings() {
        settingsJob = serviceScope.launch {
            CursorSettingsManager.currentSettings.collectLatest { settings ->
                currentSettings = settings
                applyCursorSettings()
            }
        }
    }

    private fun applyCursorSettings() {
        syncGestureDebugOverlay()
        val cursorOpacity = when {
            isCalibrationActive -> currentSettings.cursorOpacity.coerceAtLeast(CALIBRATION_CURSOR_MIN_ALPHA)
            isStartupCursorWarmupActive(SystemClock.elapsedRealtime()) -> 0f
            isCursorVisuallyHidden -> CURSOR_HIDDEN_ALPHA
            shouldRestoreCursorOpacity -> cursorOpacityBeforeHidden
            else -> currentSettings.cursorOpacity
        }
        cursorView?.alpha = cursorOpacity
        cursorImageView?.apply {
            scaleX = currentSettings.cursorSize
            scaleY = currentSettings.cursorSize
        }
        if (shouldRestoreCursorOpacity && !isCursorVisuallyHidden) {
            shouldRestoreCursorOpacity = false
        }
    }

    private fun syncGestureDebugOverlay() {
        val shouldShow = DEBUG_SHOW_GESTURE_OVERLAY &&
            currentSettings.gestureDebugOverlayEnabled &&
            !isCalibrationActive

        when {
            shouldShow && gestureDebugOverlay == null -> createGestureDebugOverlay()
            !shouldShow && gestureDebugOverlay != null -> removeGestureDebugOverlay()
            shouldShow -> updateGestureDebugOverlay(gestureNavigationController.debugSnapshot())
        }
    }

    private fun handleGestureNavigationStateChanged(snapshot: GestureNavigationController.DebugSnapshot) {
        applyGestureArmCursorFreeze(snapshot)
        updateGestureDebugOverlay(snapshot)
    }

    private fun applyGestureArmCursorFreeze(snapshot: GestureNavigationController.DebugSnapshot) {
        if (isCalibrationActive || isShutdown) {
            lastGestureNavigationDebugState = snapshot.state
            return
        }

        val enteredArmedState = snapshot.state != "IDLE" &&
            snapshot.state != lastGestureNavigationDebugState &&
            snapshot.pendingCommand == null

        if (enteredArmedState) {
            gestureCursorFreezeUntilMs = SystemClock.elapsedRealtime() + GESTURE_ARM_CURSOR_FREEZE_MS
            Log.d(TAG, "Gesture cursor freeze armed state=${snapshot.state} duration=${GESTURE_ARM_CURSOR_FREEZE_MS}ms")
        }

        lastGestureNavigationDebugState = snapshot.state
    }

    private fun createGestureDebugOverlay() {
        if (!DEBUG_SHOW_GESTURE_OVERLAY || gestureDebugOverlay != null || windowManager == null) return

        try {
            val textView = TextView(this).apply {
                text = "G:IDLE"
                setTextColor(Color.WHITE)
                textSize = 9f
                typeface = Typeface.MONOSPACE
                setPadding(8, 5, 8, 5)
                background = createGestureDebugOverlayBackground()
                maxLines = 1
            }

            val layoutParams = createOverlayLayoutParams().apply {
                gravity = Gravity.TOP or Gravity.START
                x = dpToPx(8)
                y = statusBarInsetPx() + dpToPx(8)
                alpha = 0.88f
            }

            gestureDebugOverlay = textView
            gestureDebugTextView = textView
            windowManager?.addView(textView, layoutParams)
            updateGestureDebugOverlay(gestureNavigationController.debugSnapshot())
        } catch (e: Exception) {
            Log.e(TAG, "Error creating gesture debug overlay: ${e.message}", e)
            gestureDebugOverlay = null
            gestureDebugTextView = null
        }
    }

    private fun removeGestureDebugOverlay() {
        val overlay = gestureDebugOverlay ?: return
        try {
            windowManager?.removeView(overlay)
        } catch (e: Exception) {
            Log.e(TAG, "Error removing gesture debug overlay: ${e.message}", e)
        } finally {
            gestureDebugOverlay = null
            gestureDebugTextView = null
        }
    }

    private fun updateGestureDebugOverlay(snapshot: GestureNavigationController.DebugSnapshot) {
        if (!currentSettings.gestureDebugOverlayEnabled || !DEBUG_SHOW_GESTURE_OVERLAY || isCalibrationActive) return
        gestureDebugTextView?.text = buildCompactGestureDebugText(snapshot)
        updateGestureDebugOverlayPosition()
    }

    private fun buildCompactGestureDebugText(snapshot: GestureNavigationController.DebugSnapshot): String {
        val state = when (snapshot.state) {
            "BLINK_ARMED" -> "BLINK"
            "NAV_ARMED_LEFT" -> "L-WINK"
            "NAV_ARMED_RIGHT" -> "R-WINK"
            else -> "IDLE"
        }
        val pending = snapshot.pendingCommand?.let { ">$it" } ?: ""
        return "G:$state ${snapshot.stateAgeMs}ms$pending"
    }

    private fun updateGestureDebugOverlayPosition() {
        val overlay = gestureDebugOverlay ?: return
        val params = overlay.layoutParams as? WindowManager.LayoutParams ?: return
        val stopParams = stopButtonLayoutParams
        val overlayWidth = overlay.width.takeIf { it > 0 } ?: overlay.measuredWidth.takeIf { it > 0 } ?: dpToPx(112)
        val overlayHeight = overlay.height.takeIf { it > 0 } ?: overlay.measuredHeight.takeIf { it > 0 } ?: dpToPx(28)
        val targetX: Int
        val targetY: Int

        if (stopParams != null) {
            val stopWidth = stopButton?.width?.takeIf { it > 0 } ?: dpToPx(56)
            targetX = (stopParams.x + (stopWidth / 2) - (overlayWidth / 2))
                .coerceIn(dpToPx(8), (screenWidth - overlayWidth - dpToPx(8)).coerceAtLeast(dpToPx(8)))
            targetY = (stopParams.y - overlayHeight - dpToPx(6))
                .coerceAtLeast(statusBarInsetPx() + dpToPx(8))
        } else {
            targetX = dpToPx(8)
            targetY = statusBarInsetPx() + dpToPx(8)
        }

        if (params.x == targetX && params.y == targetY) return
        params.x = targetX
        params.y = targetY
        try {
            windowManager?.updateViewLayout(overlay, params)
        } catch (e: Exception) {
            Log.e(TAG, "Error moving gesture debug overlay: ${e.message}", e)
        }
    }

    private fun createGestureDebugOverlayBackground(): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor("#B0182433"))
            cornerRadius = dpToPx(8).toFloat()
            setStroke(dpToPx(1), Color.parseColor("#CC64B5F6"))
        }
    }

    private fun moveRawCursorTowardTarget(deltaSeconds: Float) {
        val nextPosition = CursorMovementNormalizer.moveTowardTarget(
            currentX = currentCursorX,
            currentY = currentCursorY,
            targetX = targetCursorX,
            targetY = targetCursorY,
            deltaSeconds = deltaSeconds,
            cursorMovementSpeed = currentSettings.cursormovementspeed,
            pitch = lastPitch
        )
        currentCursorX = nextPosition.x
        currentCursorY = nextPosition.y
    }

    private fun freezeRenderedCursorAtScreenCenter(cursor: View) {
        keepCursorAtScreenCenter(cursor)
    }

    private fun keepCursorAtScreenCenter(cursor: View) {
        val cursorWidth = cursor.width.takeIf { it > 0 } ?: cursor.measuredWidth.takeIf { it > 0 } ?: return
        val cursorHeight = cursor.height.takeIf { it > 0 } ?: cursor.measuredHeight.takeIf { it > 0 } ?: return
        currentCursorX = (screenWidth / 2f) - (cursorWidth / 2f)
        currentCursorY = (screenHeight / 2f) - (cursorHeight / 2f)
        targetCursorX = currentCursorX
        targetCursorY = currentCursorY
        smoothedCursorX = screenWidth / 2f
        smoothedCursorY = screenHeight / 2f
    }

    private fun beginStartupCursorWarmup() {
        hasReleasedStartupCursorWarmup = false
        cursorMovementActivationAtMs = SystemClock.elapsedRealtime() + CURSOR_STARTUP_WARMUP_MS
    }

    private fun isStartupCursorWarmupActive(nowMs: Long): Boolean {
        return !hasReleasedStartupCursorWarmup && cursorMovementActivationAtMs > 0L && nowMs < cursorMovementActivationAtMs
    }

    private fun releaseStartupCursorWarmupIfNeeded(cursor: View) {
        if (hasReleasedStartupCursorWarmup) return
        keepCursorAtScreenCenter(cursor)
        CursorCommitGate.reset()
        CursorHorizontalCenterStabilizer.reset()
        ScreenZoneCursorStabilizer.reset()
        AdaptiveHighlightCursorMapper.resetState(PointF(screenWidth / 2f, screenHeight / 2f))
        isFirstRender = false
        lastCursorLayoutX = Int.MIN_VALUE
        lastCursorLayoutY = Int.MIN_VALUE
        lastCursorLayoutUpdateMs = 0L
        lastAccessibilityCursorUpdateMs = 0L
        hasReleasedStartupCursorWarmup = true
        cursorMovementActivationAtMs = 0L
        applyCursorSettings()
    }

    private fun createCompleteMonitorOverlay() {
        if (!isCompleteMonitorEnabled) return
        try {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14, 10, 14, 10)
                background = createCompleteMonitorBackground()
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val header = TextView(this).apply {
                text = "COMPLETE MONITOR v2.2 (Cursor + Dwell + Zoom)"
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                textSize = 9f
            }
            val perf = TextView(this).apply {
                text = "Performance: initializing..."
                setTextColor(Color.WHITE)
                textSize = 8f
                typeface = Typeface.MONOSPACE
                maxLines = 14
            }
            val trick = TextView(this).apply {
                text = "Anchor & Scenario: initializing..."
                setTextColor(Color.CYAN)
                textSize = 8f
                typeface = Typeface.MONOSPACE
                maxLines = 15
            }
            val eyeMonitor = TextView(this).apply {
                text = "Eye Data: initializing..."
                setTextColor(Color.GREEN)
                textSize = 8f
                typeface = Typeface.MONOSPACE
                maxLines = 6
                setPadding(0, 8, 0, 0)
            }
            val eulerMonitor = TextView(this).apply {
                text = "Head Orientation: initializing..."
                setTextColor(Color.rgb(255, 165, 0))
                textSize = 8f
                typeface = Typeface.MONOSPACE
                maxLines = 4
                setPadding(0, 8, 0, 0)
            }

            container.addView(header)
            container.addView(perf)
            container.addView(trick)
            container.addView(eyeMonitor)
            container.addView(eulerMonitor)

            this.completeMonitorOverlay = container
            this.completeMonitorPerformanceTextView = perf
            this.completeMonitorModelTextView = trick
            this.completeMonitorEyeTextView = eyeMonitor
            this.completeMonitorEulerTextView = eulerMonitor

            val layoutParams = createOverlayLayoutParams().apply {
                gravity = Gravity.TOP or Gravity.START
                x = 10
                y = 640
            }
            windowManager?.addView(container, layoutParams)
        } catch (e: Exception) {
            Log.e(TAG, "Error creating complete monitor overlay: ${e.message}")
        }
    }

    private fun buildEulerMonitorDisplayText(): String {
        return try {
            val face = latestDetectedFace
            if (face == null) return "HEAD ORIENTATION\nNo Face Detected"

            val pitch = face.orientation.pitch
            val yaw = face.orientation.yaw
            val roll = face.orientation.roll

            """HEAD ORIENTATION
Pitch (Up/Down) : ${String.format("%+06.2f", pitch)}°
Yaw   (L/R)     : ${String.format("%+06.2f", yaw)}°
Roll  (Tilt)    : ${String.format("%+06.2f", roll)}°"""
        } catch (e: Exception) {
            "Euler Monitor Error"
        }
    }

    private fun buildEyeMonitorDisplayText(): String {
        return try {
            val face = latestDetectedFace
            if (face == null) return "👁️ EYE MONITOR\nNo Face Detected"

            val mlLeft = face.eyeData.rightEyeOpenProbability ?: 0f
            val mlRight = face.eyeData.leftEyeOpenProbability ?: 0f

            """👁️ EYE MONITOR
ML-Kit -> L: ${String.format("%.3f", mlLeft)} | R: ${String.format("%.3f", mlRight)}"""
        } catch (e: Exception) {
            "Eye Monitor Error: ${e.message}"
        }
    }

    private fun createCompleteMonitorBackground(): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor("#94000000"))
            cornerRadius = 12f
            setStroke(2, Color.parseColor("#80FFFFFF"))
        }
    }

    private fun createOverlayLayoutParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = PASS_THROUGH_WINDOW_ALPHA
        }
    }

    private fun startCompleteMonitorUpdates() {
        if (!isCompleteMonitorEnabled) return
        completeMonitorUpdateJob = serviceScope.launch {
            while (!isShutdown && completeMonitorUpdateJob?.isActive == true && isCompleteMonitorEnabled) {
                try {
                    val processor = eyeTrackingCore
                    val perfText = if (processor != null) buildCompletePerformanceDisplayText(processor) else "Performance: initializing..."
                    val trickText = buildModelTrickingWithScenarioDisplayText()
                    val eyeText = buildEyeMonitorDisplayText()
                    val eulerText = buildEulerMonitorDisplayText()

                    withContext(Dispatchers.Main) {
                        if (isCompleteMonitorEnabled) {
                            completeMonitorPerformanceTextView?.text = perfText
                            completeMonitorModelTextView?.text = trickText
                            completeMonitorEyeTextView?.text = eyeText
                            completeMonitorEulerTextView?.text = eulerText
                            completeMonitorEyeTextView?.setTextColor(Color.parseColor("#00FF00"))
                        }
                    }
                    if (processor != null && isCompleteMonitorEnabled) updateNotificationWithCompletePerformance(processor)
                    delay(500)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Error in complete monitor update loop: ${e.message}")
                    delay(1000)
                }
            }
        }
    }

    private fun buildCompletePerformanceDisplayText(processor: EyeTrackingCore): String {
        return try {
            val uiTime = processor.getLastUIUpdateTime()
            val infTime = processor.getLastInferenceTime()
            val rawFaceDistance = processor.getLastFaceDistance()
            val currentZoom = cameraSource?.getCurrentZoom() ?: 1.0f
            val realFaceDistance = rawFaceDistance * currentZoom
            val faceTime = processor.getLastFaceDetectionTime()
            val prepTime = processor.getLastPreprocessingTime()
            val totalTime = processor.getLastFrameProcessingTime()
            val bottleneck = identifyBottleneck(faceTime, prepTime, infTime, uiTime)
            val lightInfo = cameraSource?.getLightingDebugInfo() ?: "Light: Disabled"
            val accessibilityStatus = if (isAccessibilityServiceEnabled()) "Enabled" else "Disabled"
            val cursorPosText = "Cursor:(${String.format("%.1f", smoothedCursorX)}, ${String.format("%.1f", smoothedCursorY)})"
            val autoZoomStats = cameraSource?.getAutoZoomStats() ?: "Initializing..."
            val pitch = latestDetectedFace?.orientation?.pitch ?: 0f
            val brLeft = processor.leftFaceBrightness
            val brRight = processor.rightFaceBrightness
            val brDiff = kotlin.math.abs(brLeft - brRight)
            val lightingStatus = if (brDiff > 40) { "⚠️ UNEVEN ($brDiff)" } else if (brLeft < 40 && brRight < 40) { "⚠️ TOO DARK" } else { "OK" }

            """Face:${faceTime}ms Prep:${prepTime}ms Infer:${infTime}ms UI:${uiTime}ms Total:${totalTime}ms
BOTTLENECK: $bottleneck
Sensor:${String.format("%.1f", currentDeviceOrientation)}°
AvgInfer:${processor.getAverageInferenceTime()}ms
Light L:${brLeft} R:${brRight} | $lightingStatus
Dist:${String.format("%.1f", realFaceDistance)}cm (ZoomDistance:${String.format("%.1f", rawFaceDistance)}) | Pitch:${String.format("%.1f", pitch)}°
AZ: $autoZoomStats
A11y:$accessibilityStatus (Cursor/Dwell)
$cursorPosText Screen:${screenWidth}x${screenHeight}
$lightInfo
"""
        } catch (e: Exception) {
            "Performance Error: ${e.message}"
        }
    }

    private fun buildModelTrickingWithScenarioDisplayText(): String {
        return try {
            val accessibilityStatus = if (isAccessibilityServiceEnabled()) "Connected" else "Disconnected"
            val cursorTracking = "Cursor:(${String.format("%.0f", smoothedCursorX)},${String.format("%.0f", smoothedCursorY)})"

            """SYSTEM STATE
Raw Cursor Pipeline
Changes:$scenarioChangeCount Last:${if (lastScenarioChangeTime > 0) "${(System.currentTimeMillis() - lastScenarioChangeTime) / 1000}s ago" else "None"}
A11y Service:$accessibilityStatus
$cursorTracking
"""
        } catch (e: Exception) {
            "Monitor Error: ${e.message}"
        }
    }

    private fun identifyBottleneck(face: Long, prep: Long, inference: Long, ui: Long): String {
        val times = mapOf("Face" to face, "Prep" to prep, "Infer" to inference, "UI" to ui)
        val max = times.maxByOrNull { it.value }
        return "${max?.key}(${max?.value}ms)"
    }

    private fun updateNotificationWithCompletePerformance(processor: EyeTrackingCore) {
        try {
            val totalTime = processor.getLastFrameProcessingTime()
            val monitorStatus = if (isCompleteMonitorEnabled) "ON" else "OFF"
            val cursorPos = "(${String.format("%.0f", smoothedCursorX)},${String.format("%.0f", smoothedCursorY)})"

            val notification = buildServiceNotification("${totalTime}ms | Monitor:$monitorStatus | Cursor:$cursorPos")

            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Error updating notification: ${e.message}")
        }
    }

    private fun updateCursorPosition(gazeX: Float, gazeY: Float) {
        if (isShutdown || isCursorPaused) return

        try {
            val cursor = cursorView ?: return
            val cursorWidth = cursor.width.takeIf { it > 0 }
                ?: cursor.measuredWidth.takeIf { it > 0 }
                ?: 0
            val cursorHeight = cursor.height.takeIf { it > 0 }
                ?: cursor.measuredHeight.takeIf { it > 0 }
                ?: 0

            val rawModelPoint = getLatestRawModelGazePoint() ?: PointF(gazeX, gazeY)
            latestRawModelPoint = CursorLogPoint(rawModelPoint.x, rawModelPoint.y)
            val rawMappedPoint = PointF(gazeX, gazeY)
            val currentZoom = cameraSource?.getCurrentZoom() ?: lastZoom
            val realFaceDistanceCm = lastFaceDistance * currentZoom
            val rawGaze = RawHighPitchCursorCompensator.compensate(
                rawGaze = rawMappedPoint,
                pitch = lastPitch,
                yaw = lastYaw,
                roll = lastRoll,
                faceDistanceCm = realFaceDistanceCm,
                screenWidth = screenWidth.toFloat(),
                screenHeight = screenHeight.toFloat(),
                isCalibrationActive = false
            )
            val realWorldState = LapPostureCursorCompensator.getCurrentState()
            val calibratedGaze = rawGaze
            val nowMs = SystemClock.elapsedRealtime()
            val edgePaddingPx = if (isCalibrationActive) 0f else 2f
            val nonInteractiveInsetPadding = if (isCalibrationActive) 0f else dpToPx(4).toFloat()
            val topInteractiveInset = if (isCalibrationActive) {
                0f
            } else {
                (statusBarHeight.toFloat() + nonInteractiveInsetPadding).coerceAtLeast(edgePaddingPx)
            }
            val bottomInteractiveInset = if (isCalibrationActive) {
                0f
            } else {
                (navigationBarHeight.toFloat() + nonInteractiveInsetPadding).coerceAtLeast(edgePaddingPx)
            }
            var verticalMapping = VerticalAxisMapper.Result(
                y = calibratedGaze.y,
                rawAssistY = Float.NaN,
                blend = 0f,
                rawProgress = Float.NaN,
                source = "none"
            )
            val calibrationRealWorldCenter = if (isCalibrationActive) {
                verticalMapping = VerticalAxisMapper.map(
                    mappedY = calibratedGaze.y,
                    rawModelY = rawModelPoint.y,
                    realWorldStrength = realWorldState.strength,
                    screenHeight = screenHeight.toFloat(),
                    topInsetPx = topInteractiveInset,
                    bottomInsetPx = bottomInteractiveInset
                )
                PointF(calibratedGaze.x, verticalMapping.y)
            } else {
                calibratedGaze
            }
            val assistedCenter = calibrationCursorAssist.apply(
                gaze = calibrationRealWorldCenter,
                isCalibrationActive = isCalibrationActive,
                screenWidth = screenWidth,
                screenHeight = screenHeight
            )
            val verticalMappedCenter = if (isCalibrationActive) {
                assistedCenter
            } else {
                verticalMapping = VerticalAxisMapper.map(
                    mappedY = assistedCenter.y,
                    rawModelY = rawModelPoint.y,
                    realWorldStrength = realWorldState.strength,
                    screenHeight = screenHeight.toFloat(),
                    topInsetPx = topInteractiveInset,
                    bottomInsetPx = bottomInteractiveInset
                )
                PointF(assistedCenter.x, verticalMapping.y)
            }
            val stabilizedCenter = if (DEBUG_HORIZONTAL_ONLY_CURSOR && !isCalibrationActive) {
                val lockedCenterY = resolveHorizontalOnlyLockedCenterY(cursorHeight)
                val horizontalCenter = CursorHorizontalCenterStabilizer.apply(
                    center = PointF(verticalMappedCenter.x, lockedCenterY),
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    nowMs = nowMs,
                    enabled = true
                )
                PointF(
                    horizontalCenter.x,
                    lockedCenterY
                )
            } else if (DEBUG_VERTICAL_ONLY_CURSOR && !isCalibrationActive) {
                CursorHorizontalCenterStabilizer.reset()
                PointF(
                    resolveVerticalOnlyLockedCenterX(cursorWidth),
                    verticalMappedCenter.y
                )
            } else if (isCalibrationActive) {
                CursorHorizontalCenterStabilizer.reset()
                assistedCenter
            } else if (DEBUG_FREEZE_RENDERED_CURSOR_AT_CENTER) {
                CursorHorizontalCenterStabilizer.reset()
                AdaptiveHighlightCursorMapper.map(
                    center = verticalMappedCenter,
                    accessibilityService = null,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    smoothness = currentSettings.smoothness,
                    nowMs = nowMs,
                    preferActiveHighlight = false,
                    useStickyLock = false,
                )
            } else {
                CursorHorizontalCenterStabilizer.reset()
                AdaptiveHighlightCursorMapper.map(
                    center = verticalMappedCenter,
                    accessibilityService = accessibilityService,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    smoothness = currentSettings.smoothness,
                    nowMs = nowMs,
                    preferActiveHighlight = DEBUG_HORIZONTAL_ONLY_CURSOR,
                    useStickyLock = DEBUG_HORIZONTAL_ONLY_CURSOR,
                )
            }
            val screenZoneResult = ScreenZoneCursorStabilizer.apply(
                center = stabilizedCenter,
                screenWidth = screenWidth.toFloat(),
                screenHeight = screenHeight.toFloat(),
                leftInsetPx = edgePaddingPx,
                rightInsetPx = edgePaddingPx,
                topInsetPx = topInteractiveInset,
                bottomInsetPx = bottomInteractiveInset,
                nowMs = nowMs,
                enabled = !isCalibrationActive,
                lockHorizontal = DEBUG_VERTICAL_ONLY_CURSOR,
                lockVertical = DEBUG_HORIZONTAL_ONLY_CURSOR,
                calibrationProfileActive = DeviceConfig.GazeCenterCalibration.hasFivePointProfile
            )
            val screenZoneCenter = if (isCalibrationActive) {
                stabilizedCenter
            } else {
                screenZoneResult.point
            }
            latestCursorMappingDiagnostics = CursorMappingDiagnostics(
                rawMapped = CursorLogPoint(rawMappedPoint.x, rawMappedPoint.y),
                compensated = CursorLogPoint(rawGaze.x, rawGaze.y),
                beforeVertical = CursorLogPoint(assistedCenter.x, assistedCenter.y),
                afterVertical = CursorLogPoint(stabilizedCenter.x, stabilizedCenter.y),
                afterScreenZone = CursorLogPoint(screenZoneCenter.x, screenZoneCenter.y),
                verticalRawAssistY = verticalMapping.rawAssistY,
                verticalBlend = verticalMapping.blend,
                verticalRawProgress = verticalMapping.rawProgress,
                verticalSource = verticalMapping.source,
                screenZoneSource = screenZoneResult.source,
                screenZoneActiveRow = screenZoneResult.activeRow,
                screenZoneActiveColumn = screenZoneResult.activeColumn.name,
                screenZoneCandidateRow = screenZoneResult.candidateRow,
                screenZoneCandidateColumn = screenZoneResult.candidateColumn?.name ?: "none",
                screenZoneCandidateFrames = screenZoneResult.candidateFrames,
                screenZoneConfidence = screenZoneResult.confidence,
                realWorldStrength = realWorldState.strength,
                realWorldPitchProgress = realWorldState.pitchProgress,
                realWorldDistanceProgress = realWorldState.distanceProgress,
                realWorldOrientationGate = realWorldState.orientationGate,
                rawFaceDistanceCm = lastFaceDistance,
                zoom = currentZoom,
                realFaceDistanceCm = realFaceDistanceCm,
            )
            val predictedTarget = CursorTargetMapper.mapToTarget(
                center = screenZoneCenter,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                cursorWidth = cursorWidth,
                cursorHeight = cursorHeight,
                edgePaddingPx = edgePaddingPx,
                topInsetPx = topInteractiveInset,
                bottomInsetPx = bottomInteractiveInset
            )
            latestPredictedTargetPoint = CursorLogPoint(predictedTarget.centerX, predictedTarget.centerY)
            val target = CursorCommitGate.apply(
                predictedTarget = predictedTarget,
                nowMs = nowMs,
                bypass = isCalibrationActive || calibrationCursorAssist.isEngaged || DEBUG_VERTICAL_ONLY_CURSOR,
                screenWidth = screenWidth.toFloat(),
                screenHeight = screenHeight.toFloat()
            )

            latestTargetPoint = CursorLogPoint(target.centerX, target.centerY)
            targetCursorX = target.topLeftX
            targetCursorY = target.topLeftY

        } catch (e: Exception) {
            Log.e(TAG, "Error calculating cursor target: ${e.message}")
        }
    }

    private fun clampCurrentCursorToCalibrationPrison(cursor: View) {
        val cursorWidth = cursor.width.takeIf { it > 0 } ?: cursor.measuredWidth.takeIf { it > 0 } ?: return
        val cursorHeight = cursor.height.takeIf { it > 0 } ?: cursor.measuredHeight.takeIf { it > 0 } ?: return
        if (!isCalibrationActive) {
            val prisonClampedTopLeft = clampTopLeftToHighlightPrison(
                currentTopLeftX = currentCursorX,
                currentTopLeftY = currentCursorY,
                cursorWidth = cursorWidth,
                cursorHeight = cursorHeight,
                nowMs = SystemClock.elapsedRealtime()
            )
            currentCursorX = prisonClampedTopLeft.x
            currentCursorY = prisonClampedTopLeft.y
            val halfCursorWidth = cursorWidth / 2f
            val halfCursorHeight = cursorHeight / 2f
            val edgePaddingPx = 2f
            val nonInteractiveInsetPadding = dpToPx(4).toFloat()
            val minCenterX = edgePaddingPx
            val maxCenterX = (screenWidth - edgePaddingPx).coerceAtLeast(minCenterX)
            val minCenterY = (statusBarHeight + nonInteractiveInsetPadding).coerceAtLeast(edgePaddingPx)
            val maxCenterY = (screenHeight - navigationBarHeight - nonInteractiveInsetPadding).coerceAtLeast(minCenterY)
            val currentCenterX = (currentCursorX + halfCursorWidth).coerceIn(minCenterX, maxCenterX)
            val lockedCenterX = if (DEBUG_VERTICAL_ONLY_CURSOR) {
                resolveVerticalOnlyLockedCenterX(cursorWidth).coerceIn(minCenterX, maxCenterX)
            } else {
                currentCenterX
            }
            val currentCenterY = if (DEBUG_HORIZONTAL_ONLY_CURSOR) {
                resolveHorizontalOnlyLockedCenterY(cursorHeight).coerceIn(minCenterY, maxCenterY)
            } else {
                (currentCursorY + halfCursorHeight).coerceIn(minCenterY, maxCenterY)
            }
            currentCursorX = lockedCenterX - halfCursorWidth
            currentCursorY = currentCenterY - halfCursorHeight
            return
        }
        clearHighlightPrison()
        val clampedTopLeft = calibrationCursorAssist.clampTopLeftToPrison(
            currentTopLeftX = currentCursorX,
            currentTopLeftY = currentCursorY,
            cursorWidth = cursorWidth,
            cursorHeight = cursorHeight,
            isCalibrationActive = isCalibrationActive
        )
        currentCursorX = clampedTopLeft.x
        currentCursorY = clampedTopLeft.y
    }

    private fun resolveHorizontalOnlyLockedCenterY(cursorHeight: Int): Float {
        if (horizontalOnlyLockedCenterY.isFinite()) {
            return horizontalOnlyLockedCenterY
        }
        val halfCursorHeight = cursorHeight.coerceAtLeast(0) / 2f
        horizontalOnlyLockedCenterY = when {
            smoothedCursorY.isFinite() && smoothedCursorY > 0f -> smoothedCursorY
            currentCursorY.isFinite() && currentCursorY > 0f -> currentCursorY + halfCursorHeight
            screenHeight > 0 -> screenHeight / 2f
            else -> 0f
        }
        return horizontalOnlyLockedCenterY
    }

    private fun resolveVerticalOnlyLockedCenterX(cursorWidth: Int): Float {
        if (verticalOnlyLockedCenterX.isFinite()) {
            return verticalOnlyLockedCenterX
        }
        val halfCursorWidth = cursorWidth.coerceAtLeast(0) / 2f
        verticalOnlyLockedCenterX = when {
            smoothedCursorX.isFinite() && smoothedCursorX > 0f -> smoothedCursorX
            currentCursorX.isFinite() && currentCursorX > 0f -> currentCursorX + halfCursorWidth
            screenWidth > 0 -> screenWidth / 2f
            else -> 0f
        }
        return verticalOnlyLockedCenterX
    }

    private fun clampTopLeftToHighlightPrison(
        currentTopLeftX: Float,
        currentTopLeftY: Float,
        cursorWidth: Int,
        cursorHeight: Int,
        nowMs: Long,
    ): PointF {
        val currentHighlightRect = accessibilityService?.getHighlightedRect()
        val existingBlinkPrison = highlightPrisonState?.takeIf { nowMs < it.blinkExtendedUntilMs }
        val activeHighlightRect = currentHighlightRect ?: existingBlinkPrison?.rect ?: run {
            clearHighlightPrison()
            return setHighlightPrisonTopLeft(currentTopLeftX, currentTopLeftY)
        }
        val safeCursorWidth = cursorWidth.coerceAtLeast(1)
        val safeCursorHeight = cursorHeight.coerceAtLeast(1)
        val halfCursorWidth = safeCursorWidth / 2f
        val halfCursorHeight = safeCursorHeight / 2f
        val currentCenterX = currentTopLeftX + halfCursorWidth
        val currentCenterY = currentTopLeftY + halfCursorHeight
        val targetCenterX = if (latestPredictedTargetPoint.x.isFinite()) {
            latestPredictedTargetPoint.x
        } else {
            targetCursorX + halfCursorWidth
        }
        val targetCenterY = if (latestPredictedTargetPoint.y.isFinite()) {
            latestPredictedTargetPoint.y
        } else {
            targetCursorY + halfCursorHeight
        }

        var activePrison = when (val prison = highlightPrisonState) {
            null -> {
                if (!activeHighlightRect.contains(currentCenterX, currentCenterY)) {
                    return setHighlightPrisonTopLeft(currentTopLeftX, currentTopLeftY)
                }
                HighlightPrisonState(activeHighlightRect, nowMs).also { highlightPrisonState = it }
            }
            else -> {
                if (!sameHighlightRect(prison.rect, activeHighlightRect)) {
                    if (nowMs >= prison.blinkExtendedUntilMs) {
                        clearHighlightPrison()
                        return setHighlightPrisonTopLeft(currentTopLeftX, currentTopLeftY)
                    }
                }
                prison
            }
        }

        val prisonAgeMs = nowMs - activePrison.startedAtMs
        val targetExitMarginPx = if (DEBUG_VERTICAL_ONLY_CURSOR) {
            VERTICAL_ONLY_PRISON_EXIT_MARGIN_PX
        } else {
            (activePrison.rect.width * HIGHLIGHT_PRISON_ADJACENT_EXIT_MARGIN_RATIO)
                .coerceIn(24f, HIGHLIGHT_PRISON_TARGET_EXIT_MARGIN_PX)
        }
        val minHoldMs = if (DEBUG_VERTICAL_ONLY_CURSOR) {
            VERTICAL_ONLY_PRISON_MIN_HOLD_MS
        } else {
            HIGHLIGHT_PRISON_MIN_HOLD_MS
        }
        val maxHoldMs = if (DEBUG_VERTICAL_ONLY_CURSOR) {
            VERTICAL_ONLY_PRISON_MAX_HOLD_MS
        } else {
            HIGHLIGHT_PRISON_MAX_HOLD_MS
        }
        val releaseConfirmMs = if (DEBUG_VERTICAL_ONLY_CURSOR) {
            VERTICAL_ONLY_PRISON_RELEASE_CONFIRM_MS
        } else {
            HIGHLIGHT_PRISON_RELEASE_CONFIRM_MS
        }
        val targetOutsidePrison = isPointOutsideRectWithMargin(
            x = targetCenterX,
            y = targetCenterY,
            rect = activePrison.rect,
            marginPx = targetExitMarginPx
        )
        activePrison = when {
            !targetOutsidePrison && activePrison.outsideSinceMs != 0L -> {
                activePrison.copy(outsideSinceMs = 0L).also { highlightPrisonState = it }
            }
            targetOutsidePrison && activePrison.outsideSinceMs == 0L -> {
                activePrison.copy(outsideSinceMs = nowMs).also { highlightPrisonState = it }
            }
            else -> activePrison
        }

        val outsideDurationMs = if (activePrison.outsideSinceMs == 0L) {
            0L
        } else {
            nowMs - activePrison.outsideSinceMs
        }
        val blinkExtendedActive = nowMs < activePrison.blinkExtendedUntilMs
        val confirmedRelease = targetOutsidePrison &&
            !blinkExtendedActive &&
            prisonAgeMs >= minHoldMs &&
            outsideDurationMs >= releaseConfirmMs

        val effectiveMaxHoldMs = if (blinkExtendedActive) {
            maxOf(maxHoldMs, activePrison.blinkExtendedUntilMs - activePrison.startedAtMs)
        } else {
            maxHoldMs
        }

        if (prisonAgeMs > effectiveMaxHoldMs || confirmedRelease) {
            clearHighlightPrison()
            return setHighlightPrisonTopLeft(currentTopLeftX, currentTopLeftY)
        }

        val clampedCenterX = currentCenterX.coerceIn(
            activePrison.rect.left.toFloat(),
            activePrison.rect.right.toFloat()
        )
        val clampedCenterY = currentCenterY.coerceIn(
            activePrison.rect.top.toFloat(),
            activePrison.rect.bottom.toFloat()
        )

        return setHighlightPrisonTopLeft(
            clampedCenterX - halfCursorWidth,
            clampedCenterY - halfCursorHeight
        )
    }

    private fun isPointOutsideRectWithMargin(
        x: Float,
        y: Float,
        rect: CursorMagnetRect,
        marginPx: Float,
    ): Boolean {
        return x < rect.left - marginPx ||
            x > rect.right + marginPx ||
            y < rect.top - marginPx ||
            y > rect.bottom + marginPx
    }

    private fun setHighlightPrisonTopLeft(x: Float, y: Float): PointF {
        highlightPrisonTopLeftScratch.x = x
        highlightPrisonTopLeftScratch.y = y
        return highlightPrisonTopLeftScratch
    }

    private fun clearHighlightPrison() {
        highlightPrisonState = null
    }

    private fun sameHighlightRect(first: CursorMagnetRect, second: CursorMagnetRect): Boolean {
        return first.left == second.left &&
            first.top == second.top &&
            first.right == second.right &&
            first.bottom == second.bottom
    }

    private fun applyCalibrationVisualState() {
        val debugVisibility = if (isCalibrationActive && isCalibrationVisualCleanMode) {
            View.INVISIBLE
        } else {
            View.VISIBLE
        }
        val controlsVisibility = if (isCalibrationActive) {
            View.INVISIBLE
        } else {
            View.VISIBLE
        }
        val previewVisibility = if (!DEBUG_SHOW_CAMERA_PREVIEW || isCalibrationActive && !isCalibrationCameraPreviewVisible) {
            View.INVISIBLE
        } else {
            View.VISIBLE
        }

        if (isCalibrationActive) {
            isOverlayControlsExpanded = false
            overlayActionGroup?.visibility = View.GONE
        }
        stopButton?.visibility = controlsVisibility
        cursorView?.visibility = if (isCalibrationActive) View.INVISIBLE else View.VISIBLE
        highlightOverlay?.visibility = debugVisibility
        completeMonitorOverlay?.visibility = debugVisibility
        gestureDebugOverlay?.visibility = debugVisibility
        trailView?.visibility = debugVisibility
        applyCursorSettings()
        updateCameraPreviewPlacement(previewVisibility == View.VISIBLE)
        enhancedPreviewContainer?.visibility = if (debugVisibility == View.VISIBLE && previewVisibility == View.VISIBLE) {
            View.VISIBLE
        } else {
            View.INVISIBLE
        }
    }

    private fun updateCameraPreviewPlacement(isVisible: Boolean) {
        val preview = cameraPreviewView ?: return
        val params = preview.layoutParams as? WindowManager.LayoutParams ?: return

        val shouldShowPreview = DEBUG_SHOW_CAMERA_PREVIEW && isVisible
        val targetX = if (shouldShowPreview) {
            (screenWidth - PREVIEW_WIDTH) / 2
        } else {
            -(screenWidth + PREVIEW_WIDTH)
        }
        val targetY = if (shouldShowPreview) {
            50
        } else {
            -(screenHeight + PREVIEW_HEIGHT)
        }

        if (params.x == targetX && params.y == targetY) {
            return
        }

        params.x = targetX
        params.y = targetY
        preview.alpha = if (shouldShowPreview) 1f else 0f
        windowManager?.updateViewLayout(preview, params)
    }

    private fun getScreenDimensions() {
        val bounds = windowManager?.maximumWindowMetrics?.bounds
        if (bounds != null) {
            screenWidth = bounds.width()
            screenHeight = bounds.height()
        } else {
            val fallbackMetrics = resources.displayMetrics
            screenWidth = fallbackMetrics.widthPixels
            screenHeight = fallbackMetrics.heightPixels
        }

        val resourceIdStatus = resources.getIdentifier("status_bar_height", "dimen", "android")
        if (resourceIdStatus > 0) {
            statusBarHeight = resources.getDimensionPixelSize(resourceIdStatus)
        }

        val resourceIdNav = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        if (resourceIdNav > 0) {
            navigationBarHeight = resources.getDimensionPixelSize(resourceIdNav)
        }

        resetCursorToScreenCenter()
        CursorCommitGate.reset()
    }

    private fun resetCursorToScreenCenter() {
        val estimatedCursorSize = dpToPx(40).coerceAtLeast(1)
        val halfCursorSize = estimatedCursorSize / 2f
        val minCenterY = (statusBarHeight + dpToPx(48)).toFloat()
        val maxCenterY = (screenHeight - navigationBarHeight - halfCursorSize).coerceAtLeast(minCenterY)
        val initialCenterX = screenWidth / 2f
        val initialCenterY = (screenHeight / 2f).coerceIn(minCenterY, maxCenterY)

        targetCursorX = initialCenterX - halfCursorSize
        targetCursorY = initialCenterY - halfCursorSize
        currentCursorX = targetCursorX
        currentCursorY = targetCursorY
        smoothedCursorX = initialCenterX
        smoothedCursorY = initialCenterY
        horizontalOnlyLockedCenterY = initialCenterY
        verticalOnlyLockedCenterX = initialCenterX
        lastCursorLayoutUpdateMs = 0L
        lastAccessibilityCursorUpdateMs = 0L
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Eye Tracking V2.2", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Eye tracking cursor service"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun createCursorOverlay() {
        try {
            cursorView = LayoutInflater.from(this).inflate(R.layout.cursor_overlay, null)
            cursorImageView = cursorView?.findViewById(R.id.cursor_image)
            cursorView?.alpha = 0f
            applyCursorSettings()
            cursorImageView?.elevation = 16f

            val layoutParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = currentCursorX.roundToInt()
                y = currentCursorY.roundToInt()
                alpha = PASS_THROUGH_WINDOW_ALPHA
            }
            windowManager?.addView(cursorView, layoutParams)
            lastCursorLayoutX = layoutParams.x
            lastCursorLayoutY = layoutParams.y
        } catch (e: Exception) {
            Log.e(TAG, "Error creating cursor overlay: ${e.message}")
        }
    }

    private fun createCameraSourcePreview() {
        try {
            val previewSurfaceView = SurfaceView(this)
            val previewX = if (DEBUG_SHOW_CAMERA_PREVIEW) {
                (screenWidth - PREVIEW_WIDTH) / 2
            } else {
                -(screenWidth + PREVIEW_WIDTH)
            }
            val previewY = if (DEBUG_SHOW_CAMERA_PREVIEW) {
                50
            } else {
                -(screenHeight + PREVIEW_HEIGHT)
            }

            val layoutParams = WindowManager.LayoutParams(
                PREVIEW_WIDTH,
                PREVIEW_HEIGHT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = previewX
                y = previewY
            }
            previewSurfaceView.alpha = if (DEBUG_SHOW_CAMERA_PREVIEW) 1f else 0f

            surfaceHolder = previewSurfaceView.holder
            surfaceHolder?.addCallback(object : SurfaceHolder.Callback {
                @RequiresPermission(Manifest.permission.CAMERA)
                override fun surfaceCreated(holder: SurfaceHolder) {
                    isSurfaceReady = true
                    if (isPendingCameraStart && !isShutdown) startCameraWithSurface()
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { isSurfaceReady = true }
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    isSurfaceReady = false
                    try { cameraSource?.stop() } catch (e: Exception) { Log.e(TAG, "Error stopping camera: ${e.message}") }
                }
            })
            windowManager?.addView(previewSurfaceView, layoutParams)
            this.cameraPreviewView = previewSurfaceView
        } catch (e: Exception) {
            Log.e(TAG, "Error creating camera preview: ${e.message}")
        }
    }

    private fun createStopButton() {
        try {
            stopButton = LayoutInflater.from(this).inflate(R.layout.stop_button_overlay, null)
            overlayActionGroup = stopButton?.findViewById(R.id.overlay_action_group)
            overlayToggleIconView = stopButton?.findViewById(R.id.overlay_menu_icon)
            cursorVisibilityButton = stopButton?.findViewById(R.id.overlay_cursor_visibility_button)
            pauseCursorButton = stopButton?.findViewById(R.id.overlay_pause_button)
            val stopLayoutParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (screenWidth - dpToPx(84)).coerceAtLeast(dpToPx(12))
                y = (screenHeight * 0.42f).roundToInt().coerceAtLeast(statusBarInsetPx() + dpToPx(24))
            }
            stopButtonLayoutParams = stopLayoutParams
            val menuButton = stopButton?.findViewById<View>(R.id.overlay_menu_button)
            menuButton?.setOnClickListener {
                isOverlayControlsExpanded = !isOverlayControlsExpanded
                syncOverlayControlsUi()
                stopButton?.post { ensureOverlayControlsWithinScreen() }
            }
            menuButton?.let { installOverlayDragHandle(it, stopLayoutParams) }
            cursorVisibilityButton?.setOnClickListener {
                toggleCursorVisibility()
            }
            pauseCursorButton?.setOnClickListener {
                toggleCursorPause()
                collapseOverlayControls()
            }
            stopButton?.findViewById<View>(R.id.overlay_settings_button)?.setOnClickListener {
                openCursorSettings()
            }
            stopButton?.findViewById<View>(R.id.overlay_stop_button)?.setOnClickListener {
                collapseOverlayControls()
                stopOverlay()
                stopSelf()
            }
            syncOverlayControlsUi()
            windowManager?.addView(stopButton, stopLayoutParams)
            stopButton?.post {
                ensureOverlayControlsWithinScreen()
                updateGestureDebugOverlayPosition()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error creating stop button: ${e.message}")
        }
    }

    private fun canDrawOverlays(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    private fun startOverlay() {
        if (cursorView != null || stopButton != null) {
            Log.w(TAG, "Overlay views already exist; start request ignored")
            return
        }
        trailPath.reset()
        isTrailStarted = false
        gestureCursorFreezeUntilMs = 0L
        lastGestureNavigationDebugState = "IDLE"
        adaptiveBlinkDetector.reset()
        gestureNavigationController.reset()
        try {
            DeviceConfig.initializeDeviceConfig(applicationContext)
            beginStartupCursorWarmup()
            startCursorLoggingSession()
            createTrailOverlay()
            createCursorOverlay()
            createCameraSourcePreview()
            createEnhancedPreviewOverlay()
            createStopButton()
            syncGestureDebugOverlay()
            if (isCompleteMonitorEnabled) createCompleteMonitorOverlay()
            applyCalibrationVisualState()
            initializeCameraAndProcessing()
            isFirstRender = true
            startAnimationLoop()
            serviceScope.launch {
                delay(1000)
                if (isCompleteMonitorEnabled) startCompleteMonitorUpdates()
            }

            val monitorStatus = if (isCompleteMonitorEnabled) "with Monitor" else ""
            Toast.makeText(this, "✅ Eye tracking started $monitorStatus", Toast.LENGTH_LONG).show()

        } catch (e: Exception) {
            Log.e(TAG, "Error starting overlay: ${e.message}")
            stopSelf()
        }
    }

    private fun stopOverlay() {
        try {
            Log.d(TAG, "🛑 Shutdown sequence initiated...")
            val wasCalibrationActive = isCalibrationActive
            val finishedCursorLogFile = currentCursorLogFile
            isShutdown = true
            isOverlayControlsExpanded = false
            isCursorPauseRequested = false
            gestureCursorFreezeUntilMs = 0L
            lastGestureNavigationDebugState = "IDLE"
            calibrationStartupFreezeUntilMs = 0L
            updateCursorPausedState()
            runBlocking {
                closeCursorLoggingSession("overlay_stopped")
            }
            TestTelemetryManager.recordCursorLogFile(this, finishedCursorLogFile)
            TestTelemetryManager.recordEvent(
                this,
                if (wasCalibrationActive) "calibration_overlay_stopped" else "overlay_stopped",
                JSONObject().put("wasCalibrationActive", wasCalibrationActive)
            )
            if (!wasCalibrationActive) {
                TestTelemetryManager.endSession(this, "overlay_stopped")
            }

            animationJob?.cancel()
            animationJob = null

            frameCallback?.let {
                Choreographer.getInstance().removeFrameCallback(it)
                frameCallback = null
            }

            accessibilityService?.removeAllHighlights()
            gazeUpdateJob?.cancel()
            settingsJob?.cancel()
            completeMonitorUpdateJob?.cancel()
            serviceConnectionJob?.cancel()
            unregisterSensorsSafely()
            adaptiveBlinkDetector.reset()
            gestureNavigationController.reset()
            cameraSource?.stop()
            cameraSource?.release()
            cameraSource = null
            eyeTrackingCore?.stop()
            eyeTrackingCore = null
            GazeDataManager.shutdown()

            accessibilityService = null

            surfaceHolder?.removeCallback(null)
            surfaceHolder = null
            isSurfaceReady = false

            windowManager?.let { wm ->
                listOf(cursorView, stopButton, highlightOverlay, cameraPreviewView, completeMonitorOverlay, gestureDebugOverlay, enhancedPreviewView?.parent as? View).forEach { view ->
                    if (view != null) try { wm.removeView(view) } catch (e: Exception) {}
                }
            }
            if (DEBUG_SHOW_CURSOR_TRAIL && trailView != null) {
                try {
                    val wm = applicationContext.getSystemService(WINDOW_SERVICE) as WindowManager
                    val params = trailView?.layoutParams as? WindowManager.LayoutParams
                    if (params != null) {
                        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                        wm.updateViewLayout(trailView, params)

                        trailView?.setOnClickListener {
                            try {
                                wm.removeView(trailView)
                                trailPath.reset()
                                trailView = null
                            } catch (_: Exception) {}
                        }

                        Toast.makeText(
                            applicationContext,
                            "Trail Debug frozen. Tap anywhere to remove.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed holding trail: ${e.message}")
                    trailView = null
                }
            } else {
                trailView = null
            }
            cursorView = null
            stopButton = null
            stopButtonLayoutParams = null
            overlayActionGroup = null
            overlayToggleIconView = null
            cursorVisibilityButton = null
            pauseCursorButton = null
            highlightOverlay = null
            cursorImageView = null
            cameraPreviewView = null
            completeMonitorOverlay = null
            completeMonitorPerformanceTextView = null
            completeMonitorModelTextView = null
            completeMonitorEyeTextView = null
            completeMonitorEulerTextView = null
            gestureDebugOverlay = null
            gestureDebugTextView = null
            enhancedPreviewView = null
            enhancedPreviewLabel = null
            windowManager = null

            Log.d(TAG, "✅ Overlay shutdown complete")
            Toast.makeText(this, "Eye tracking stopped", Toast.LENGTH_SHORT).show()

        } catch (e: Exception) {
            Log.e(TAG, "Error in stopOverlay: ${e.message}", e)
        }
    }

    private fun startCursorLoggingSession() {
        val directory = resolveCursorLogDirectory()
        if (!directory.exists() && !directory.mkdirs()) {
            Log.w(TAG, "Failed to create cursor log directory: ${directory.absolutePath}")
            return
        }

        val sessionId = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(directory, "cursor_session_$sessionId.jsonl")
        val channel = Channel<CursorLogCommand>(Channel.UNLIMITED)

        currentCursorLogSessionId = sessionId
        currentCursorLogStartTimeMs = System.currentTimeMillis()
        currentCursorLogFile = file
        latestCursorLogFile = file
        cursorLogSampleCount = 0L
        cursorLogHighlightSampleCount = 0L
        lastLoggedCursorTimeMs = 0L
        lastLoggedRawModelX = Float.NaN
        lastLoggedRawModelY = Float.NaN
        lastLoggedTargetX = Float.NaN
        lastLoggedTargetY = Float.NaN
        lastLoggedRenderedX = Float.NaN
        lastLoggedRenderedY = Float.NaN
        lastLoggedHighlightSignature = null
        latestRawModelPoint = CursorLogPoint(Float.NaN, Float.NaN)
        latestTargetPoint = CursorLogPoint(Float.NaN, Float.NaN)
        latestPredictedTargetPoint = CursorLogPoint(Float.NaN, Float.NaN)
        latestCursorMappingDiagnostics = CursorMappingDiagnostics()
        cursorLogChannel = channel
        cursorLogWriterJob = serviceScope.launch(Dispatchers.IO) {
            file.bufferedWriter().use { writer ->
                while (true) {
                    when (val command = channel.receiveCatching().getOrNull() ?: break) {
                        is CursorLogCommand.WriteLine -> {
                            writer.write(command.line)
                            writer.newLine()
                        }
                        is CursorLogCommand.Flush -> {
                            writer.flush()
                            command.ack.complete(Unit)
                        }
                        is CursorLogCommand.Close -> {
                            writer.flush()
                            command.ack.complete(Unit)
                            return@launch
                        }
                    }
                }
            }
        }

        enqueueCursorLogLine(createCursorLogSessionStartLine(sessionId))
    }

    private suspend fun closeCursorLoggingSession(reason: String) {
        val sessionId = currentCursorLogSessionId ?: return
        enqueueCursorLogLine(createCursorLogSessionEndLine(sessionId, reason))
        val channel = cursorLogChannel
        val writerJob = cursorLogWriterJob
        if (channel != null) {
            val ack = CompletableDeferred<Unit>()
            if (channel.trySend(CursorLogCommand.Close(ack)).isSuccess) {
                withTimeoutOrNull(1500L) {
                    ack.await()
                }
            }
            channel.close()
        }
        writerJob?.join()
        cursorLogChannel = null
        cursorLogWriterJob = null
        currentCursorLogSessionId = null
        currentCursorLogFile = null
    }

    private fun enqueueCursorLogLine(line: String) {
        cursorLogChannel?.trySend(CursorLogCommand.WriteLine(line))
    }

    private suspend fun flushCursorLogFile() {
        val channel = cursorLogChannel ?: return
        val ack = CompletableDeferred<Unit>()
        if (channel.trySend(CursorLogCommand.Flush(ack)).isSuccess) {
            withTimeoutOrNull(1000L) {
                ack.await()
            }
        }
    }

    private fun resolveCursorLogDirectory(): File {
        val baseDir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
        return File(baseDir, "cursor_logs")
    }

    private fun createCursorLogSessionStartLine(sessionId: String): String {
        return JSONObject().apply {
            put("type", "session_start")
            put("time", currentCursorLogStartTimeMs)
            put("sessionId", sessionId)
            put("screen", JSONObject().apply {
                put("width", screenWidth)
                put("height", screenHeight)
            })
            put("device", JSONObject().apply {
                put("model", Build.MODEL)
                put("manufacturer", Build.MANUFACTURER)
                put("androidVersion", Build.VERSION.RELEASE)
                put("sdkInt", Build.VERSION.SDK_INT)
            })
        }.toString()
    }

    private fun createCursorLogSessionEndLine(sessionId: String, reason: String): String {
        val endTime = System.currentTimeMillis()
        return JSONObject().apply {
            put("type", "session_end")
            put("time", endTime)
            put("sessionId", sessionId)
            put("reason", reason)
            put("durationMs", (endTime - currentCursorLogStartTimeMs).coerceAtLeast(0L))
            put("sampleCount", cursorLogSampleCount)
            put("highlightSampleCount", cursorLogHighlightSampleCount)
            put("fileName", currentCursorLogFile?.name ?: "")
        }.toString()
    }

    private fun logCursorSampleIfNeeded(
        renderedCenterX: Float,
        renderedCenterY: Float,
        highlightRect: CursorMagnetRect?,
    ) {
        val nowMs = System.currentTimeMillis()
        val elapsedSinceLastSample = nowMs - lastLoggedCursorTimeMs
        if (lastLoggedCursorTimeMs > 0 && elapsedSinceLastSample < CURSOR_LOG_SAMPLE_INTERVAL_MS) {
            return
        }

        val rawPoint = latestRawModelPoint
        val targetPoint = latestTargetPoint
        val highlightSignature = highlightRect?.let {
            "${it.left},${it.top},${it.right},${it.bottom}"
        } ?: "NONE"
        val renderedChanged = hasPointChanged(renderedCenterX, renderedCenterY, lastLoggedRenderedX, lastLoggedRenderedY)
        val rawChanged = hasPointChanged(rawPoint.x, rawPoint.y, lastLoggedRawModelX, lastLoggedRawModelY)
        val targetChanged = hasPointChanged(targetPoint.x, targetPoint.y, lastLoggedTargetX, lastLoggedTargetY)
        val highlightChanged = highlightSignature != lastLoggedHighlightSignature
        val shouldKeepAliveLog = lastLoggedCursorTimeMs == 0L || elapsedSinceLastSample >= CURSOR_LOG_KEEPALIVE_MS

        if (!renderedChanged && !rawChanged && !targetChanged && !highlightChanged && !shouldKeepAliveLog) {
            return
        }

        val isInHighlight = highlightRect?.contains(renderedCenterX, renderedCenterY) == true
        if (isInHighlight) {
            cursorLogHighlightSampleCount++
        }
        cursorLogSampleCount++
        val sampleLogLine = createCursorSampleLogLine(
            time = nowMs,
            rawPoint = rawPoint,
            targetPoint = targetPoint,
            renderedPoint = CursorLogPoint(renderedCenterX, renderedCenterY),
            isInHighlight = isInHighlight,
            highlightRect = highlightRect,
        )
        enqueueCursorLogLine(sampleLogLine)
        if (DEBUG_LOG_CURSOR_TRACE_TO_LOGCAT && isAppDebuggable()) {
            Log.d(CURSOR_TRACE_TAG, sampleLogLine)
        }

        lastLoggedCursorTimeMs = nowMs
        lastLoggedRawModelX = rawPoint.x
        lastLoggedRawModelY = rawPoint.y
        lastLoggedTargetX = targetPoint.x
        lastLoggedTargetY = targetPoint.y
        lastLoggedRenderedX = renderedCenterX
        lastLoggedRenderedY = renderedCenterY
        lastLoggedHighlightSignature = highlightSignature
    }

    private fun createCursorSampleLogLine(
        time: Long,
        rawPoint: CursorLogPoint,
        targetPoint: CursorLogPoint,
        renderedPoint: CursorLogPoint,
        isInHighlight: Boolean,
        highlightRect: CursorMagnetRect?,
    ): String {
        return JSONObject().apply {
            put("type", "sample")
            put("time", time)
            put("sessionId", currentCursorLogSessionId ?: "")
            put("sampleIndex", cursorLogSampleCount)
            put("rawModel", rawPoint.toJson())
            put("target", targetPoint.toJson())
            put("rendered", renderedPoint.toJson())
            put("mapping", latestCursorMappingDiagnostics.toJson())
            put("highlightCursor", if (isInHighlight) renderedPoint.toJson() else JSONObject.NULL)
            put("isInHighlight", isInHighlight)
            put("highlightRect", highlightRect?.toJson() ?: JSONObject.NULL)
            put("snapDecision", AdaptiveHighlightCursorMapper.getDecisionStateName())
            put("headPose", JSONObject().apply {
                put("pitch", lastPitch)
                put("yaw", lastYaw)
                put("roll", lastRoll)
            })
        }.toString()
    }

    private fun CursorMappingDiagnostics.toJson(): JSONObject {
        return JSONObject().apply {
            put("rawMapped", rawMapped.toJson())
            put("compensated", compensated.toJson())
            put("beforeVertical", beforeVertical.toJson())
            put("afterVertical", afterVertical.toJson())
            put("afterScreenZone", afterScreenZone.toJson())
            put("verticalRawAssistY", if (verticalRawAssistY.isFinite()) verticalRawAssistY else JSONObject.NULL)
            put("verticalBlend", if (verticalBlend.isFinite()) verticalBlend else JSONObject.NULL)
            put("verticalRawProgress", if (verticalRawProgress.isFinite()) verticalRawProgress else JSONObject.NULL)
            put("verticalSource", verticalSource)
            put("screenZoneSource", screenZoneSource)
            put("screenZoneActiveRow", screenZoneActiveRow)
            put("screenZoneActiveColumn", screenZoneActiveColumn)
            put("screenZoneCandidateRow", screenZoneCandidateRow)
            put("screenZoneCandidateColumn", screenZoneCandidateColumn)
            put("screenZoneCandidateFrames", screenZoneCandidateFrames)
            put("screenZoneConfidence", if (screenZoneConfidence.isFinite()) screenZoneConfidence else JSONObject.NULL)
            put("realWorldStrength", if (realWorldStrength.isFinite()) realWorldStrength else JSONObject.NULL)
            put("realWorldPitchProgress", if (realWorldPitchProgress.isFinite()) realWorldPitchProgress else JSONObject.NULL)
            put("realWorldDistanceProgress", if (realWorldDistanceProgress.isFinite()) realWorldDistanceProgress else JSONObject.NULL)
            put("realWorldOrientationGate", if (realWorldOrientationGate.isFinite()) realWorldOrientationGate else JSONObject.NULL)
            put("rawFaceDistanceCm", if (rawFaceDistanceCm.isFinite()) rawFaceDistanceCm else JSONObject.NULL)
            put("zoom", if (zoom.isFinite()) zoom else JSONObject.NULL)
            put("realFaceDistanceCm", if (realFaceDistanceCm.isFinite()) realFaceDistanceCm else JSONObject.NULL)
        }
    }

    private fun CursorLogPoint.toJson(): JSONObject {
        return JSONObject().apply {
            put("x", if (x.isFinite()) x else JSONObject.NULL)
            put("y", if (y.isFinite()) y else JSONObject.NULL)
        }
    }

    private fun isAppDebuggable(): Boolean {
        return (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private fun CursorMagnetRect.toJson(): JSONObject {
        return JSONObject().apply {
            put("left", left)
            put("top", top)
            put("right", right)
            put("bottom", bottom)
            put("width", width)
            put("height", height)
        }
    }

    private fun hasPointChanged(currentX: Float, currentY: Float, previousX: Float, previousY: Float): Boolean {
        if (!currentX.isFinite() || !currentY.isFinite()) {
            return false
        }
        if (!previousX.isFinite() || !previousY.isFinite()) {
            return true
        }
        return kotlin.math.abs(currentX - previousX) > 0.5f ||
            kotlin.math.abs(currentY - previousY) > 0.5f
    }

    private fun shareLatestCursorLog() {
        runBlocking {
            flushCursorLogFile()
        }

        val file = currentCursorLogFile ?: latestCursorLogFile
        if (file == null || !file.exists()) {
            Toast.makeText(this, R.string.cursor_log_unavailable, Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val uri = FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                file
            )
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Cursor log ${file.name}")
                putExtra(Intent.EXTRA_TEXT, "Cursor movement log from Aramata.")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            if (isPackageInstalled("com.whatsapp")) {
                shareIntent.setPackage("com.whatsapp")
                startActivity(shareIntent)
            } else {
                val chooser = Intent.createChooser(shareIntent, getString(R.string.overlay_action_share_log)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(chooser)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to share cursor log: ${e.message}", e)
            Toast.makeText(this, R.string.cursor_log_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        isServiceRunning = false
        adaptiveBlinkDetector.reset()
        gestureNavigationController.reset()
        val intent = Intent(ACTION_SERVICE_STOPPED)
        intent.setPackage(packageName)
        sendBroadcast(intent)
        if (!isShutdown) {
            stopOverlay()
        }
        serviceScope.cancel()
        GazeDataManager.shutdown()
        Log.d(TAG, "✅ Service destroyed")
    }

    private fun updateCursorPausedState() {
        val nowMs = SystemClock.elapsedRealtime()
        isCursorPaused = isCursorPauseRequested ||
            nowMs < calibrationStartupFreezeUntilMs
    }

    private fun toggleCursorPause() {
        isCursorPauseRequested = !isCursorPauseRequested
        updateCursorPausedState()
        syncOverlayControlsUi()
        Toast.makeText(
            this,
            if (isCursorPauseRequested) R.string.cursor_pause_enabled else R.string.cursor_pause_disabled,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun collapseOverlayControls() {
        if (!isOverlayControlsExpanded) {
            return
        }
        isOverlayControlsExpanded = false
        syncOverlayControlsUi()
        stopButton?.post { ensureOverlayControlsWithinScreen() }
    }

    private fun syncOverlayControlsUi() {
        overlayActionGroup?.visibility = if (isOverlayControlsExpanded) View.VISIBLE else View.GONE
        cursorVisibilityButton?.apply {
            text = getString(
                if (isCursorVisuallyHidden) R.string.overlay_cursor_restore
                else R.string.overlay_cursor_hide
            )
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (isCursorVisuallyHidden) R.drawable.ic_visibility else R.drawable.ic_visibility_off,
                0,
                0,
                0
            )
            contentDescription = text
        }
        pauseCursorButton?.apply {
            text = getString(
                if (isCursorPauseRequested) R.string.overlay_action_resume_cursor
                else R.string.overlay_action_pause_cursor
            )
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (isCursorPauseRequested) R.drawable.ic_play_arrow else R.drawable.ic_pause,
                0,
                0,
                0
            )
        }
        overlayToggleIconView?.apply {
            setImageResource(if (isOverlayControlsExpanded) R.drawable.ic_clear else R.drawable.ic_overlay_controls)
            contentDescription = getString(
                if (isOverlayControlsExpanded) R.string.overlay_controls_close
                else R.string.overlay_controls_open
            )
        }
    }

    private fun openCursorSettings() {
        collapseOverlayControls()
        val settingsIntent = Intent().apply {
            setClassName(packageName, "com.aruka.aramata.activity.CursorSettingsActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(settingsIntent)
    }

    private fun toggleCursorVisibility() {
        if (isCursorVisuallyHidden) {
            isCursorVisuallyHidden = false
            shouldRestoreCursorOpacity = true
            applyCursorSettings()
            Toast.makeText(this, R.string.cursor_hidden_disabled, Toast.LENGTH_SHORT).show()
        } else {
            cursorOpacityBeforeHidden = (cursorView?.alpha ?: currentSettings.cursorOpacity).coerceIn(0f, 1f)
            isCursorVisuallyHidden = true
            shouldRestoreCursorOpacity = false
            applyCursorSettings()
            Toast.makeText(this, R.string.cursor_hidden_enabled, Toast.LENGTH_SHORT).show()
        }
        syncOverlayControlsUi()
    }

    private fun installOverlayDragHandle(dragHandle: View, layoutParams: WindowManager.LayoutParams) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var initialX = 0
        var initialY = 0
        var isDragging = false

        dragHandle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (isDragging || abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        isDragging = true
                        updateOverlayControlsPosition(initialX + dx, initialY + dy)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        ensureOverlayControlsWithinScreen()
                    } else {
                        view.performClick()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) {
                        ensureOverlayControlsWithinScreen()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun updateOverlayControlsPosition(requestedX: Int, requestedY: Int) {
        val rootView = stopButton ?: return
        val layoutParams = stopButtonLayoutParams ?: return
        val rootWidth = rootView.width.coerceAtLeast(dpToPx(56))
        val rootHeight = rootView.height.coerceAtLeast(dpToPx(56))
        val minX = dpToPx(8)
        val minY = statusBarInsetPx() + dpToPx(8)
        val maxX = (screenWidth - rootWidth - dpToPx(8)).coerceAtLeast(minX)
        val maxY = (screenHeight - navigationBarHeight - rootHeight - dpToPx(8)).coerceAtLeast(minY)
        layoutParams.x = requestedX.coerceIn(minX, maxX)
        layoutParams.y = requestedY.coerceIn(minY, maxY)
        windowManager?.updateViewLayout(rootView, layoutParams)
        updateGestureDebugOverlayPosition()
    }

    private fun ensureOverlayControlsWithinScreen() {
        val layoutParams = stopButtonLayoutParams ?: return
        updateOverlayControlsPosition(layoutParams.x, layoutParams.y)
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density + 0.5f).toInt()

    private fun statusBarInsetPx(): Int {
        val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resourceId > 0) resources.getDimensionPixelSize(resourceId) else 0
    }

    private inner class CursorTrailView(context: Context) : View(context) {

        private val paint = Paint().apply {
            color = Color.MAGENTA
            style = Paint.Style.STROKE
            strokeWidth = 8f
            isAntiAlias = true
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            alpha = 200
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawPath(trailPath, paint)
        }
    }

    private fun createTrailOverlay() {
        if (!DEBUG_SHOW_CURSOR_TRAIL) return

        trailPath.reset()
        isTrailStarted = false

        val wm = applicationContext.getSystemService(WINDOW_SERVICE) as WindowManager
        trailView = CursorTrailView(applicationContext)

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = PASS_THROUGH_WINDOW_ALPHA
        }

        wm.addView(trailView, layoutParams)
        Log.d(TAG, "✅ Cursor Trail Overlay created")
    }
    private fun overlayWindowType(): Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun getPrimaryDisplayRotation(): Int {
        val displayManager = getSystemService(DisplayManager::class.java)
        return displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    }
}

internal data class CursorMagnetCandidate(
    val rect: CursorMagnetRect,
    val containsCursor: Boolean,
    val distancePx: Float,
)

internal object CursorMagnetMath {
    private const val OUTSIDE_MIN_PULL = 0.16f
    private const val OUTSIDE_MAX_PULL = 0.48f
    private const val INSIDE_PULL = 0.34f
    private const val INSIDE_STABLE_PULL = 0.72f
    private const val SMALL_TARGET_MAX_EDGE_PX = 172f
    private const val SMALL_TARGET_OUTSIDE_PULL_BOOST = 0.06f
    private const val SMALL_TARGET_INSIDE_PULL = 0.62f
    private const val SMALL_TARGET_STABLE_PULL = 0.78f
    private const val SMALL_TARGET_CENTER_SNAP_RATIO = 0.14f
    private const val SMALL_TARGET_CENTER_SNAP_MIN_PX = 8f
    private const val SMALL_TARGET_CENTER_SNAP_MAX_PX = 18f
    private const val HIGHLIGHT_DISTANCE_RATIO = 1.1f
    private const val HIGHLIGHT_DISTANCE_MIN_PX = 96f
    private const val HIGHLIGHT_DISTANCE_MAX_PX = 220f
    private const val STABLE_INSET_RATIO = 0.22f
    private const val STABLE_INSET_MAX_PX = 42f
    private const val STABLE_INSET_MIN_PX = 12f
    private const val ACTIVE_HIGHLIGHT_SWITCH_MARGIN_RATIO = 0.10f
    private const val ACTIVE_HIGHLIGHT_SWITCH_MARGIN_MIN_PX = 10f
    private const val ACTIVE_HIGHLIGHT_SWITCH_MARGIN_MAX_PX = 42f

    fun selectNearestRect(
        rects: List<CursorMagnetRect>,
        cursorX: Int,
        cursorY: Int,
    ): CursorMagnetCandidate? {
        var best: CursorMagnetCandidate? = null

        for (rect in rects) {
            val containsCursor = rect.contains(cursorX.toFloat(), cursorY.toFloat())
            val distancePx = distanceToRect(rect, cursorX.toFloat(), cursorY.toFloat())
            val candidate = CursorMagnetCandidate(
                rect = rect,
                containsCursor = containsCursor,
                distancePx = distancePx,
            )

            val currentBest = best
            if (currentBest == null || isBetterCandidate(candidate, currentBest)) {
                best = candidate
            }
        }

        return best
    }

    fun applyMagnet(
        cursorX: Float,
        cursorY: Float,
        candidate: CursorMagnetCandidate,
    ): Pair<Float, Float> {
        val rect = candidate.rect
        val centerX = rect.centerX()
        val centerY = rect.centerY()
        val maxEdge = maxOf(rect.width, rect.height).toFloat()
        val isSmallTarget = maxEdge in 1f..SMALL_TARGET_MAX_EDGE_PX
        val centerDistance =
            sqrt(((cursorX - centerX) * (cursorX - centerX)) + ((cursorY - centerY) * (cursorY - centerY)))
        val cursorInsideRect = rect.contains(cursorX, cursorY)

        if (cursorInsideRect) {
            val stableInsetX = computeStableInset(rect.width)
            val stableInsetY = computeStableInset(rect.height)
            val stableRect = CursorMagnetRect(
                left = (rect.left + stableInsetX).coerceAtMost(rect.right),
                top = (rect.top + stableInsetY).coerceAtMost(rect.bottom),
                right = (rect.right - stableInsetX).coerceAtLeast(rect.left),
                bottom = (rect.bottom - stableInsetY).coerceAtLeast(rect.top),
            )

            if (isSmallTarget) {
                val snapRadius = (maxEdge * SMALL_TARGET_CENTER_SNAP_RATIO)
                    .coerceIn(SMALL_TARGET_CENTER_SNAP_MIN_PX, SMALL_TARGET_CENTER_SNAP_MAX_PX)
                if (centerDistance <= snapRadius) {
                    return Pair(centerX, centerY)
                }
            }

            val pullStrength = if (stableRect.contains(cursorX, cursorY)) {
                if (isSmallTarget) SMALL_TARGET_STABLE_PULL else INSIDE_STABLE_PULL
            } else {
                if (isSmallTarget) SMALL_TARGET_INSIDE_PULL else INSIDE_PULL
            }

            return Pair(
                lerp(cursorX, centerX, pullStrength),
                lerp(cursorY, centerY, pullStrength),
            )
        }

        val targetX = cursorX.coerceIn(rect.left.toFloat(), rect.right.toFloat())
        val targetY = cursorY.coerceIn(rect.top.toFloat(), rect.bottom.toFloat())
        val reachRadius = maxOf(
            sqrt((rect.width * rect.width + rect.height * rect.height).toFloat()) * 1.35f,
            120f,
        )
        val proximity = (1f - (candidate.distancePx / reachRadius)).coerceIn(0f, 1f)
        var pullStrength = lerp(OUTSIDE_MIN_PULL, OUTSIDE_MAX_PULL, proximity)
        if (isSmallTarget) {
            pullStrength = (pullStrength + (SMALL_TARGET_OUTSIDE_PULL_BOOST * proximity)).coerceAtMost(0.68f)
        }

        return Pair(
            lerp(cursorX, targetX, pullStrength),
            lerp(cursorY, targetY, pullStrength),
        )
    }

    fun preferActiveHighlightCandidate(
        rawCandidate: CursorMagnetCandidate?,
        activeHighlightRect: CursorMagnetRect?,
        selectionX: Float,
        selectionY: Float,
        anchorCursorX: Float?,
        anchorCursorY: Float?,
    ): CursorMagnetCandidate? {
        val activeRect = activeHighlightRect ?: return rawCandidate
        val anchorX = anchorCursorX ?: return rawCandidate
        val anchorY = anchorCursorY ?: return rawCandidate
        if (!activeRect.contains(anchorX, anchorY)) {
            return rawCandidate
        }

        val activeCandidate = candidateForRect(activeRect, selectionX, selectionY)
        val currentRawCandidate = rawCandidate ?: return activeCandidate
        if (sameRect(currentRawCandidate.rect, activeRect)) {
            return currentRawCandidate
        }

        val switchMargin = computeActiveHighlightSwitchMargin(activeRect, currentRawCandidate.rect)
        val rawClearlyBetter = currentRawCandidate.containsCursor ||
            (currentRawCandidate.distancePx + switchMargin) < activeCandidate.distancePx

        return if (rawClearlyBetter) currentRawCandidate else activeCandidate
    }

    fun isCandidateWithinHighlightRange(candidate: CursorMagnetCandidate): Boolean {
        if (candidate.containsCursor) {
            return true
        }

        val rect = candidate.rect
        val diagonal = sqrt((rect.width * rect.width + rect.height * rect.height).toFloat())
        val maxHighlightDistance = (diagonal * HIGHLIGHT_DISTANCE_RATIO)
            .coerceIn(HIGHLIGHT_DISTANCE_MIN_PX, HIGHLIGHT_DISTANCE_MAX_PX)

        return candidate.distancePx <= maxHighlightDistance
    }

    private fun isBetterCandidate(
        candidate: CursorMagnetCandidate,
        currentBest: CursorMagnetCandidate,
    ): Boolean {
        if (candidate.containsCursor != currentBest.containsCursor) {
            return candidate.containsCursor
        }
        if (abs(candidate.distancePx - currentBest.distancePx) > 0.5f) {
            return candidate.distancePx < currentBest.distancePx
        }
        return candidate.rect.area < currentBest.rect.area
    }

    private fun candidateForRect(
        rect: CursorMagnetRect,
        cursorX: Float,
        cursorY: Float,
    ): CursorMagnetCandidate {
        return CursorMagnetCandidate(
            rect = rect,
            containsCursor = rect.contains(cursorX, cursorY),
            distancePx = distanceToRect(rect, cursorX, cursorY),
        )
    }

    private fun sameRect(a: CursorMagnetRect, b: CursorMagnetRect): Boolean {
        return a.left == b.left &&
            a.top == b.top &&
            a.right == b.right &&
            a.bottom == b.bottom
    }

    private fun computeActiveHighlightSwitchMargin(
        activeRect: CursorMagnetRect,
        newRect: CursorMagnetRect,
    ): Float {
        val referenceEdge = maxOf(activeRect.width, activeRect.height, newRect.width, newRect.height).toFloat()
        return (referenceEdge * ACTIVE_HIGHLIGHT_SWITCH_MARGIN_RATIO)
            .coerceIn(ACTIVE_HIGHLIGHT_SWITCH_MARGIN_MIN_PX, ACTIVE_HIGHLIGHT_SWITCH_MARGIN_MAX_PX)
    }

    private fun distanceToRect(rect: CursorMagnetRect, x: Float, y: Float): Float {
        val dx = when {
            x < rect.left -> rect.left - x
            x > rect.right -> x - rect.right
            else -> 0f
        }
        val dy = when {
            y < rect.top -> rect.top - y
            y > rect.bottom -> y - rect.bottom
            else -> 0f
        }
        return sqrt((dx * dx) + (dy * dy))
    }

    private fun computeStableInset(sizePx: Int): Int {
        val ratioInset = sizePx * STABLE_INSET_RATIO
        return ratioInset
            .coerceIn(STABLE_INSET_MIN_PX, STABLE_INSET_MAX_PX)
            .toInt()
    }

    private fun lerp(start: Float, end: Float, progress: Float): Float {
        return start + ((end - start) * progress.coerceIn(0f, 1f))
    }
}

class GestureNavigationController(
    private val commandHandler: CommandHandler,
    private val debugStateListener: (DebugSnapshot) -> Unit = {},
    private val blinkArmWindowMs: Long = 1_200L,
    private val navigationWindowMs: Long = 2_300L,
    private val globalCommandCooldownMs: Long = 1_000L,
    private val maxWinkEventAgeMs: Long = 900L,
    private val winkBlinkMinDelayMs: Long = 650L,
    private val winkBlinkResolveDelayMs: Long = 1_000L,
    private val sameWinkPriorityWindowMs: Long = 1_150L,
    private val blinkFirstWinkSuppressMs: Long = 900L,
    private val blinkClickResolveDelayMs: Long = 140L
) 
{
    enum class GestureCommand { CLICK, BACK, HOME, SCROLL_UP, SCROLL_DOWN }

    data class DebugSnapshot(
        val state: String,
        val stateAgeMs: Long,
        val pendingCommand: String?,
        val pendingAgeMs: Long,
        val lastCommandAgoMs: Long,
    )

    interface CommandHandler {
        fun onCommandRequested(command: GestureCommand, timestampMs: Long): Boolean
    }

    private enum class State { IDLE, BLINK_ARMED, NAV_ARMED_LEFT, NAV_ARMED_RIGHT }
    private enum class BlinkDecision { ACCEPT, IGNORE_TOO_EARLY_AFTER_WINK }

    companion object {
        private const val TAG = "GestureNavigation"
        private const val FIRST_WINK_ARM_CLOSED_THRESHOLD = 0.66f
        private const val FIRST_WINK_ARM_SUPPORT_OPEN_THRESHOLD = 0.48f
        private const val FIRST_WINK_ARM_DOMINANCE_GAP = 0.10f
        private const val STRONG_WINK_CAN_REPLACE_BLINK_ARM_MS = 900L
    }

    private class GestureDecisionArbiter(
        private val winkBlinkMinDelayMs: Long,
        private val sameWinkPriorityWindowMs: Long
    ) {
        fun decideBlink(state: State, sequenceAgeMs: Long): BlinkDecision {
            val isWinkArmed = state == State.NAV_ARMED_LEFT || state == State.NAV_ARMED_RIGHT
            if (!isWinkArmed) return BlinkDecision.ACCEPT
            if (sequenceAgeMs in 0 until winkBlinkMinDelayMs) return BlinkDecision.IGNORE_TOO_EARLY_AFTER_WINK
            return BlinkDecision.ACCEPT
        }

        fun shouldSuppressWinkAfterBlink(state: State, sequenceAgeMs: Long, suppressWindowMs: Long): Boolean {
            return state == State.BLINK_ARMED && sequenceAgeMs in 0 until suppressWindowMs
        }
    }

    private var state = State.IDLE
    private var sequenceStartedAtMs = 0L
    private var lastCommandAtMs = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val decisionArbiter = GestureDecisionArbiter(
        winkBlinkMinDelayMs = winkBlinkMinDelayMs,
        sameWinkPriorityWindowMs = sameWinkPriorityWindowMs
    )
    private var pendingWinkBlinkCommand: GestureCommand? = null
    private var pendingWinkBlinkState = State.IDLE
    private var pendingWinkBlinkTimestampMs = 0L
    private val pendingWinkBlinkRunnable = Runnable { executePendingWinkBlink() }
    private var pendingBlinkClickTimestampMs = 0L
    private val pendingBlinkClickRunnable = Runnable { executePendingBlinkClick() }

    @Synchronized
    fun debugSnapshot(nowMs: Long = SystemClock.elapsedRealtime()): DebugSnapshot {
        return buildDebugSnapshot(nowMs)
    }

    @Synchronized
    fun isWinkNavigationArmed(): Boolean {
        return state == State.NAV_ARMED_LEFT || state == State.NAV_ARMED_RIGHT
    }

    @Synchronized
    fun isBlinkTapArmed(): Boolean {
        return state == State.BLINK_ARMED
    }

    @Synchronized
    fun onBlinkDetected(timestampMs: Long) {
        expireIfNeeded(timestampMs)
        if (timestampMs - lastCommandAtMs < globalCommandCooldownMs) {
            Log.d(
                TAG,
                "Blink ignored: global cooldown left=${globalCommandCooldownMs - (timestampMs - lastCommandAtMs)}ms state=$state"
            )
            return
        }

        Log.d(TAG, "Blink received state=$state")
        if (shouldIgnoreBlinkAfterWink(timestampMs)) {
            return
        }

        when (state) {
            State.IDLE -> arm(State.BLINK_ARMED, timestampMs)
            State.BLINK_ARMED -> scheduleBlinkClick(timestampMs)
            State.NAV_ARMED_LEFT -> scheduleWinkBlink(GestureCommand.BACK, timestampMs)
            State.NAV_ARMED_RIGHT -> scheduleWinkBlink(GestureCommand.HOME, timestampMs)
        }
    }

    private fun shouldIgnoreBlinkAfterWink(timestampMs: Long): Boolean {
        val sequenceAgeMs = timestampMs - sequenceStartedAtMs
        return when (decisionArbiter.decideBlink(state, sequenceAgeMs)) {
            BlinkDecision.ACCEPT -> false
            BlinkDecision.IGNORE_TOO_EARLY_AFTER_WINK -> {
                Log.d(
                    TAG,
                    "Blink ignored: wink-blink guard age=${sequenceAgeMs}ms min=${winkBlinkMinDelayMs}ms state=$state"
                )
                true
            }
        }
    }

    @Synchronized
    fun onWinkDetected(
        result: AdaptiveWinkDetector.WinkResult,
        deliveryTimestampMs: Long = SystemClock.elapsedRealtime()
    ) {
        if (!result.faceDetected) {
            Log.d(TAG, "Wink ignored: no face")
            return
        }
        val winkIgnoreReason = winkIgnoreReason(result.timestampMs, deliveryTimestampMs)
        if (winkIgnoreReason != null) {
            Log.d(TAG, "Wink ignored: $winkIgnoreReason ${result.debugSummary}")
            return
        }
        expireIfNeeded(result.timestampMs)
        if (result.timestampMs - lastCommandAtMs < globalCommandCooldownMs) {
            Log.d(
                TAG,
                "Wink ignored: global cooldown left=${globalCommandCooldownMs - (result.timestampMs - lastCommandAtMs)}ms " +
                    "state=$state ${result.debugSummary}"
            )
            return
        }

        Log.d(TAG, "Wink received state=$state ${result.debugSummary}")

        val strongWinkEvidence = isStrongFirstWinkArm(result)
        if (shouldIgnoreWinkAfterBlink(result.timestampMs, strongWinkEvidence)) {
            return
        }
        if (state == State.IDLE && !strongWinkEvidence) {
            Log.d(TAG, "Wink ignored: weak first-arm evidence ${result.debugSummary}")
            return
        }

        when (result.gesture) {
            AdaptiveWinkDetector.WinkGesture.LEFT_WINK -> handleLeftWink(result.timestampMs, strongWinkEvidence)
            AdaptiveWinkDetector.WinkGesture.RIGHT_WINK -> handleRightWink(result.timestampMs, strongWinkEvidence)
            AdaptiveWinkDetector.WinkGesture.BOTH_CLOSED,
            AdaptiveWinkDetector.WinkGesture.NONE -> Unit
        }
    }

    private fun shouldIgnoreWinkAfterBlink(timestampMs: Long, strongWinkEvidence: Boolean): Boolean {
        val sequenceAgeMs = timestampMs - sequenceStartedAtMs
        if (!decisionArbiter.shouldSuppressWinkAfterBlink(state, sequenceAgeMs, blinkFirstWinkSuppressMs)) {
            return false
        }
        if (strongWinkEvidence && sequenceAgeMs <= STRONG_WINK_CAN_REPLACE_BLINK_ARM_MS) {
            Log.d(
                TAG,
                "Wink allowed: strong wink replaces blink arm age=${sequenceAgeMs}ms"
            )
            return false
        }
        Log.d(
            TAG,
            "Wink ignored: blink-first priority active age=${sequenceAgeMs}ms " +
                "window=${blinkFirstWinkSuppressMs}ms state=$state"
        )
        return true
    }

    private fun isStrongFirstWinkArm(result: AdaptiveWinkDetector.WinkResult): Boolean {
        return when (result.gesture) {
            AdaptiveWinkDetector.WinkGesture.LEFT_WINK -> hasStrongFirstWinkEvidence(
                closingClosed = result.leftEye.closedProbability,
                supportOpen = result.rightEye.openProbability,
                supportClosed = result.rightEye.closedProbability,
            )
            AdaptiveWinkDetector.WinkGesture.RIGHT_WINK -> hasStrongFirstWinkEvidence(
                closingClosed = result.rightEye.closedProbability,
                supportOpen = result.leftEye.openProbability,
                supportClosed = result.leftEye.closedProbability,
            )
            AdaptiveWinkDetector.WinkGesture.BOTH_CLOSED,
            AdaptiveWinkDetector.WinkGesture.NONE -> false
        }
    }

    private fun hasStrongFirstWinkEvidence(
        closingClosed: Float,
        supportOpen: Float,
        supportClosed: Float,
    ): Boolean {
        return closingClosed >= FIRST_WINK_ARM_CLOSED_THRESHOLD &&
            supportOpen >= FIRST_WINK_ARM_SUPPORT_OPEN_THRESHOLD &&
            closingClosed - supportClosed >= FIRST_WINK_ARM_DOMINANCE_GAP
    }

    @Synchronized
    fun onTrackingLost() {
        if (state != State.IDLE) {
            Log.d(TAG, "Reset: tracking lost from $state")
            reset()
        }
    }

    @Synchronized
    fun reset() {
        cancelPendingWinkBlink()
        cancelPendingBlinkClick()
        state = State.IDLE
        sequenceStartedAtMs = 0L
        notifyDebugStateChanged()
    }

    private fun handleLeftWink(timestampMs: Long, strongWinkEvidence: Boolean) {
        when (state) {
            State.IDLE -> arm(State.NAV_ARMED_LEFT, timestampMs)
            State.NAV_ARMED_LEFT -> execute(GestureCommand.SCROLL_UP, timestampMs)
            State.NAV_ARMED_RIGHT -> {
                Log.d(TAG, "Left wink ignored: opposite wink noise while right navigation is armed")
                notifyDebugStateChanged(timestampMs)
            }
            State.BLINK_ARMED -> {
                if (strongWinkEvidence && timestampMs - sequenceStartedAtMs <= STRONG_WINK_CAN_REPLACE_BLINK_ARM_MS) {
                    Log.d(TAG, "Blink arm replaced by strong left wink")
                    cancelPendingBlinkClick()
                    arm(State.NAV_ARMED_LEFT, timestampMs)
                } else {
                    Log.d(TAG, "Left wink ignored: blink arm keeps double-blink priority")
                    notifyDebugStateChanged(timestampMs)
                }
            }
        }
    }

    private fun handleRightWink(timestampMs: Long, strongWinkEvidence: Boolean) {
        when (state) {
            State.IDLE -> arm(State.NAV_ARMED_RIGHT, timestampMs)
            State.NAV_ARMED_RIGHT -> execute(GestureCommand.SCROLL_DOWN, timestampMs)
            State.NAV_ARMED_LEFT -> {
                Log.d(TAG, "Right wink ignored: opposite wink noise while left navigation is armed")
                notifyDebugStateChanged(timestampMs)
            }
            State.BLINK_ARMED -> {
                if (strongWinkEvidence && timestampMs - sequenceStartedAtMs <= STRONG_WINK_CAN_REPLACE_BLINK_ARM_MS) {
                    Log.d(TAG, "Blink arm replaced by strong right wink")
                    cancelPendingBlinkClick()
                    arm(State.NAV_ARMED_RIGHT, timestampMs)
                } else {
                    Log.d(TAG, "Right wink ignored: blink arm keeps double-blink priority")
                    notifyDebugStateChanged(timestampMs)
                }
            }
        }
    }

    private fun arm(targetState: State, timestampMs: Long) {
        state = targetState
        sequenceStartedAtMs = timestampMs
        Log.d(TAG, "Armed $targetState")
        notifyDebugStateChanged(timestampMs)
    }

    private fun execute(command: GestureCommand, timestampMs: Long) {
        cancelPendingWinkBlink()
        cancelPendingBlinkClick()
        Log.d(TAG, "Command requested: $command state=$state")
        val handled = commandHandler.onCommandRequested(command, timestampMs)
        Log.d(TAG, "Command result: $command handled=$handled")
        if (handled) {
            lastCommandAtMs = timestampMs
        }
        reset()
    }

    private fun scheduleWinkBlink(command: GestureCommand, timestampMs: Long) {
        val sequenceAgeMs = (timestampMs - sequenceStartedAtMs).coerceAtLeast(0L)
        val sameWinkPriorityRemainingMs = (sameWinkPriorityWindowMs - sequenceAgeMs).coerceAtLeast(0L)
        val resolveDelayMs = maxOf(winkBlinkResolveDelayMs, sameWinkPriorityRemainingMs)

        pendingWinkBlinkCommand = command
        pendingWinkBlinkState = state
        pendingWinkBlinkTimestampMs = timestampMs
        handler.removeCallbacks(pendingWinkBlinkRunnable)
        handler.postDelayed(pendingWinkBlinkRunnable, resolveDelayMs)
        Log.d(
            TAG,
            "Wink-blink pending: command=$command state=$state age=${sequenceAgeMs}ms " +
                "resolveDelay=${resolveDelayMs}ms sameWinkPriority=${sameWinkPriorityWindowMs}ms"
        )
        notifyDebugStateChanged(timestampMs)
    }

    @Synchronized
    private fun executePendingWinkBlink() {
        val command = pendingWinkBlinkCommand ?: return
        val pendingState = pendingWinkBlinkState
        val timestampMs = pendingWinkBlinkTimestampMs
        pendingWinkBlinkCommand = null
        pendingWinkBlinkState = State.IDLE
        pendingWinkBlinkTimestampMs = 0L

        if (state != pendingState) {
            Log.d(TAG, "Wink-blink cancelled: state changed from $pendingState to $state")
            return
        }
        execute(command, timestampMs)
    }

    private fun scheduleBlinkClick(timestampMs: Long) {
        pendingBlinkClickTimestampMs = timestampMs
        handler.removeCallbacks(pendingBlinkClickRunnable)
        handler.postDelayed(pendingBlinkClickRunnable, blinkClickResolveDelayMs)
        Log.d(TAG, "Blink-click pending: resolveDelay=${blinkClickResolveDelayMs}ms")
        notifyDebugStateChanged(timestampMs)
    }

    @Synchronized
    private fun executePendingBlinkClick() {
        val timestampMs = pendingBlinkClickTimestampMs
        if (timestampMs <= 0L) return
        pendingBlinkClickTimestampMs = 0L

        if (state != State.BLINK_ARMED) {
            Log.d(TAG, "Blink-click cancelled: state changed to $state")
            return
        }
        execute(GestureCommand.CLICK, timestampMs)
    }

    private fun cancelPendingBlinkClick() {
        if (pendingBlinkClickTimestampMs <= 0L) return
        handler.removeCallbacks(pendingBlinkClickRunnable)
        Log.d(TAG, "Blink-click pending cancelled: state=$state")
        pendingBlinkClickTimestampMs = 0L
        notifyDebugStateChanged()
    }

    private fun cancelPendingWinkBlink() {
        if (pendingWinkBlinkCommand == null) return
        handler.removeCallbacks(pendingWinkBlinkRunnable)
        Log.d(TAG, "Wink-blink pending cancelled: state=$state")
        pendingWinkBlinkCommand = null
        pendingWinkBlinkState = State.IDLE
        pendingWinkBlinkTimestampMs = 0L
        notifyDebugStateChanged()
    }

    private fun winkIgnoreReason(eventTimestampMs: Long, deliveryTimestampMs: Long): String? {
        if (eventTimestampMs <= 0L) return "invalid timestamp"
        if (eventTimestampMs < lastCommandAtMs) return "older than last command"
        val eventAgeMs = (deliveryTimestampMs - eventTimestampMs).coerceAtLeast(0L)
        return if (eventAgeMs > maxWinkEventAgeMs) {
            "event too old age=${eventAgeMs}ms"
        } else {
            null
        }
    }

    private fun expireIfNeeded(timestampMs: Long) {
        val windowMs = when (state) {
            State.BLINK_ARMED -> blinkArmWindowMs
            State.NAV_ARMED_LEFT,
            State.NAV_ARMED_RIGHT -> navigationWindowMs
            State.IDLE -> return
        }
        if (timestampMs - sequenceStartedAtMs > windowMs) {
            Log.d(TAG, "Reset: state expired state=$state age=${timestampMs - sequenceStartedAtMs}ms window=${windowMs}ms")
            reset()
        }
    }

    private fun buildDebugSnapshot(nowMs: Long): DebugSnapshot {
        val stateAgeMs = if (state == State.IDLE || sequenceStartedAtMs <= 0L) {
            0L
        } else {
            (nowMs - sequenceStartedAtMs).coerceAtLeast(0L)
        }
        val pendingCommand = pendingWinkBlinkCommand?.name ?: if (pendingBlinkClickTimestampMs > 0L) {
            GestureCommand.CLICK.name
        } else {
            null
        }
        val pendingTimestampMs = when {
            pendingWinkBlinkTimestampMs > 0L -> pendingWinkBlinkTimestampMs
            pendingBlinkClickTimestampMs > 0L -> pendingBlinkClickTimestampMs
            else -> 0L
        }
        val pendingAgeMs = if (pendingTimestampMs > 0L) {
            (nowMs - pendingTimestampMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val lastCommandAgoMs = if (lastCommandAtMs > 0L) {
            (nowMs - lastCommandAtMs).coerceAtLeast(0L)
        } else {
            0L
        }
        return DebugSnapshot(
            state = state.name,
            stateAgeMs = stateAgeMs,
            pendingCommand = pendingCommand,
            pendingAgeMs = pendingAgeMs,
            lastCommandAgoMs = lastCommandAgoMs,
        )
    }

    private fun notifyDebugStateChanged(timestampMs: Long = SystemClock.elapsedRealtime()) {
        debugStateListener(buildDebugSnapshot(timestampMs))
    }
}
