package com.aruka.aramata.core

import android.content.Context
import android.graphics.PointF
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

object GazeDataManager {
    private val _gazePoint = MutableStateFlow(PointF(0f, 0f))
    val gazePoint: StateFlow<PointF> = _gazePoint.asStateFlow()
    private val _rawMappedGazePoint = MutableStateFlow(PointF(0f, 0f))
    val rawMappedGazePoint: StateFlow<PointF> = _rawMappedGazePoint.asStateFlow()

    @Volatile private var screenWidth = 1080f
    @Volatile private var screenHeight = 2340f

    private val lock = Any()
    @Volatile private var isFrozen = false
    @Volatile private var forcedCalibrationMode = false
    private const val INPUT_OVERSCAN_RATIO = 0.10f

    fun initialize(ctx: Context) {
        val metrics = ctx.resources.displayMetrics
        updateScreenDimensions(metrics.widthPixels.toFloat(), metrics.heightPixels.toFloat())
    }

    fun updateScreenDimensions(width: Float, height: Float) {
        synchronized(lock) {
            this.screenWidth = width
            this.screenHeight = height
            val center = PointF(width / 2f, height / 2f)
            _gazePoint.value = center
            _rawMappedGazePoint.value = center
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun updateGazePoint(
        x: Float,
        y: Float,
        face: FaceDetectionCore.DetectedFace? = null,
        deviceOrientation: Float = 0f,
        type: Any? = null,
        verticalBias: Float = 0.0f,
        currentZoom: Float = 1.0f,
        faceDistance: Float = 60f,
        isCalibrationMode: Boolean = false,
        gimbalOffset: PointF = PointF(0f, 0f)
    ) {
        if (isFrozen) return

        val effectiveCalibrationMode = isCalibrationMode || forcedCalibrationMode
        val inputX = x + gimbalOffset.x
        val inputY = y + gimbalOffset.y
        val rawX = if (effectiveCalibrationMode) inputX else softClampInput(inputX, screenWidth)
        val rawY = if (effectiveCalibrationMode) inputY else softClampInput(inputY, screenHeight)

        emitRawMappedState(rawX, rawY)
        _gazePoint.value = PointF(rawX.coerceIn(0f, screenWidth), rawY.coerceIn(0f, screenHeight))
    }

    fun updateGazePoint(x: Float, y: Float, type: Any? = null, isCalibrationMode: Boolean = false) {
        updateGazePoint(x, y, null, 0f, type, 0f, 1.0f, 60f, isCalibrationMode)
    }

    private fun softClampInput(value: Float, screenSize: Float): Float {
        val overscan = screenSize * INPUT_OVERSCAN_RATIO
        return value.coerceIn(-overscan, screenSize + overscan)
    }

    private fun emitRawMappedState(x: Float, y: Float) {
        _rawMappedGazePoint.value = PointF(x, y)
    }

    fun freeze() { isFrozen = true }
    fun unfreeze() { isFrozen = false }
    fun setCalibrationMode(enabled: Boolean) {
        synchronized(lock) {
            forcedCalibrationMode = enabled
        }
    }

    fun reset() {
        synchronized(lock) {
            val centerX = screenWidth / 2f
            val centerY = screenHeight / 2f
            _gazePoint.value = PointF(centerX, centerY)
            _rawMappedGazePoint.value = PointF(centerX, centerY)
            isFrozen = false
            forcedCalibrationMode = false
        }
    }

    fun shutdown() { reset() }

    fun getCurrentGazePoint(): PointF = _gazePoint.value
    fun isActive(): Boolean = !isFrozen
}

object RealWorldNormalize {

    var ENABLE_ALL_PHYSICS_MODIFIERS = true

    var ENABLE_PITCH_YAW_AMPLIFICATION = true
    var YAW_MULTIPLIER_X = 6.0f
    var PITCH_MULTIPLIER_Y = 7.0f

    var ENABLE_EXTREME_PITCH_STABILIZER = false
    var ENABLE_POSTURE_INVARIANT_COMPENSATION = false
    var EXTREME_PITCH_THRESHOLD = 2.0f
    var EXTREME_PITCH_RADIUS_MULTIPLIER = 1.5f
    var EXTREME_PITCH_X_MULTIPLIER = 2.35f
    var EXTREME_PITCH_Y_MULTIPLIER = 2.45f
    var EXTREME_PITCH_MAX_COMPENSATION = 28.0f
    var LOW_PITCH_FREE_RANGE_START = 0.75f
    var LOW_PITCH_FREE_RANGE_FULL = 3.0f
    var HIGH_PITCH_FREE_RANGE_START = 7.0f
    var HIGH_PITCH_FREE_RANGE_FULL = 15.0f
    var PITCH_FREE_RANGE_Y_MULTIPLIER = 2.6f
    var EXTREME_PITCH_STABILIZER_START = 9.0f
    var EXTREME_PITCH_STABILIZER_FULL = 16.0f
    var MAX_COMBINED_COMPENSATION_SCALE_X = 1.18f
    var MAX_COMBINED_COMPENSATION_SCALE_Y = 1.38f
    var POSITIVE_PITCH_RECENTER_START = 10.0f
    var POSITIVE_PITCH_RECENTER_FULL = 16.0f
    var POSITIVE_PITCH_RECENTER_X_RATIO = 0.10f
    var POSITIVE_PITCH_RECENTER_Y_RATIO = 0.16f
    var YAW_COMPENSATION_START = 4.0f
    var YAW_COMPENSATION_FULL = 15.0f
    var YAW_COMPENSATION_X_RATIO = 0.16f
    var ROLL_AXIS_BLEND_START = 12.0f
    var ROLL_AXIS_BLEND_FULL = 58.0f
    var POSE_OFFSET_START = 2.5f
    var POSE_OFFSET_FULL = 18.0f
    var POSE_OFFSET_MAX_X_RATIO = 0.12f
    var POSE_OFFSET_MAX_Y_RATIO = 0.16f
    var POSE_DISTANCE_SCALE_MIN = 0.88f
    var POSE_DISTANCE_SCALE_MAX = 1.12f
    var POSE_CENTER_FADE_WIDTH_RATIO = 0.22f

    var ENABLE_RAW_HIGH_PITCH_COMPENSATION = true
    var RAW_HIGH_PITCH_MAX_EFFECTIVE = 26.0f
    var RAW_HIGH_PITCH_START = 1.5f
    var RAW_HIGH_PITCH_FULL = 20.0f
    var RAW_HIGH_PITCH_RIGHT_SHIFT_RATIO = 0.14f
    var RAW_HIGH_PITCH_DOWN_SHIFT_RATIO = 0.18f
    var RAW_HIGH_PITCH_EXTRA_START = 10.0f
    var RAW_HIGH_PITCH_EXTRA_FULL = 22.0f
    var RAW_HIGH_PITCH_EXTRA_RIGHT_SHIFT_RATIO = 0.18f
    var RAW_HIGH_PITCH_EXTRA_DOWN_SHIFT_RATIO = 0.18f
    var RAW_HIGH_PITCH_EDGE_FADE_MIN = 0.18f
    var RAW_HIGH_PITCH_LEFT_FADE_START_RATIO = 0.08f
    var RAW_HIGH_PITCH_LEFT_FADE_FULL_RATIO = 0.30f
    var RAW_HIGH_PITCH_TOP_FADE_START_RATIO = 0.08f
    var RAW_HIGH_PITCH_TOP_FADE_FULL_RATIO = 0.30f

    var ENABLE_LAP_POSTURE_CURSOR_COMPENSATION = true
    var LAP_POSTURE_PITCH_START = 23.0f
    var LAP_POSTURE_PITCH_FULL = 28.0f
    var LAP_POSTURE_PITCH_MAX_EFFECTIVE = 30.0f
    var LAP_POSTURE_PITCH_RELEASE = 18.0f
    var LAP_POSTURE_ENTER_ALPHA = 0.18f
    var LAP_POSTURE_EXIT_ALPHA = 0.08f
    var LAP_POSTURE_MIN_ACTIVE_STRENGTH = 0.01f
    var LAP_POSTURE_ROLL_GATE_START = 10.0f
    var LAP_POSTURE_ROLL_GATE_FULL = 24.0f
    var LAP_POSTURE_ROLL_GATE_REDUCTION = 0.55f
    var LAP_POSTURE_YAW_GATE_START = 8.0f
    var LAP_POSTURE_YAW_GATE_FULL = 22.0f
    var LAP_POSTURE_YAW_GATE_REDUCTION = 0.25f
    var LAP_POSTURE_MIN_ORIENTATION_GATE = 0.35f
    var LAP_POSTURE_DISTANCE_START_CM = 70.0f
    var LAP_POSTURE_DISTANCE_FULL_CM = 115.0f
    var LAP_POSTURE_X_RANGE_GAIN = 0.45f
    var LAP_POSTURE_Y_RANGE_GAIN = 0.62f
    var LAP_POSTURE_DISTANCE_X_GAIN = 0.12f
    var LAP_POSTURE_DISTANCE_Y_GAIN = 0.20f
    var LAP_POSTURE_RIGHT_BIAS_RATIO = 0.08f
    var LAP_POSTURE_DOWN_BIAS_RATIO = 0.12f

    var CURSOR_REACH_MULTIPLIER_X = 1.15f
    var CURSOR_REACH_MULTIPLIER_Y = 1.10f
}

object HeadPostureCompensator {
    data class FilteredPose(
        val pitch: Float,
        val yaw: Float,
        val roll: Float
    )

    data class ScreenAxisPose(
        val horizontal: Float,
        val vertical: Float,
        val relativeRoll: Float,
    )

    private var pitchBaseline: Float = 0f
    private var yawBaseline: Float = 0f
    private var rollBaseline: Float = 0f
    private var distanceBaseline: Float = 60f
    private var filteredPitch: Float = 0f
    private var filteredYaw: Float = 0f
    private var filteredRoll: Float = 0f
    private var hasFilteredPose: Boolean = false

    private const val PREFS_NAME = "HeadPosturePrefs"
    private const val KEY_PITCH_BASELINE = "pitch_baseline"
    private const val KEY_YAW_BASELINE = "yaw_baseline"
    private const val KEY_ROLL_BASELINE = "roll_baseline"
    private const val KEY_DISTANCE_BASELINE = "distance_baseline"
    private const val POSE_FILTER_ALPHA = 0.22f

    fun loadBaseline(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        pitchBaseline = prefs.getFloat(KEY_PITCH_BASELINE, 0f)
        yawBaseline = prefs.getFloat(KEY_YAW_BASELINE, 0f)
        rollBaseline = prefs.getFloat(KEY_ROLL_BASELINE, 0f)
        distanceBaseline = prefs.getFloat(KEY_DISTANCE_BASELINE, 60f)
    }

    fun calibrateCenter(
        context: Context,
        currentPitch: Float,
        currentYaw: Float,
        currentRoll: Float,
        faceDistance: Float
    ) {
        pitchBaseline = currentPitch
        yawBaseline = currentYaw
        rollBaseline = currentRoll
        distanceBaseline = faceDistance

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putFloat(KEY_PITCH_BASELINE, currentPitch)
            putFloat(KEY_YAW_BASELINE, currentYaw)
            putFloat(KEY_ROLL_BASELINE, currentRoll)
            putFloat(KEY_DISTANCE_BASELINE, faceDistance)
            apply()
        }
    }

    fun applyWorkingBaseline(
        currentPitch: Float,
        currentYaw: Float,
        currentRoll: Float,
        faceDistance: Float
    ) {
        pitchBaseline = currentPitch
        yawBaseline = currentYaw
        rollBaseline = currentRoll
        distanceBaseline = faceDistance
    }

    fun clearBaseline(context: Context) {
        pitchBaseline = 0f
        yawBaseline = 0f
        rollBaseline = 0f
        distanceBaseline = 60f

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            remove(KEY_PITCH_BASELINE)
            remove(KEY_YAW_BASELINE)
            remove(KEY_ROLL_BASELINE)
            remove(KEY_DISTANCE_BASELINE)
            apply()
        }
    }

    fun resetTransientState() {
        filteredPitch = 0f
        filteredYaw = 0f
        filteredRoll = 0f
        hasFilteredPose = false
    }

    fun observePose(rawPitch: Float, rawYaw: Float, rawRoll: Float): FilteredPose {
        if (!hasFilteredPose) {
            filteredPitch = rawPitch
            filteredYaw = rawYaw
            filteredRoll = rawRoll
            hasFilteredPose = true
        } else {
            filteredPitch += (rawPitch - filteredPitch) * POSE_FILTER_ALPHA
            filteredYaw += (rawYaw - filteredYaw) * POSE_FILTER_ALPHA
            filteredRoll += (rawRoll - filteredRoll) * POSE_FILTER_ALPHA
        }

        return FilteredPose(filteredPitch, filteredYaw, filteredRoll)
    }

    fun getFilteredPose(): FilteredPose? {
        if (!hasFilteredPose) return null
        return FilteredPose(filteredPitch, filteredYaw, filteredRoll)
    }

    private fun normalizeProgress(value: Float, start: Float, end: Float): Float {
        if (value <= start) return 0f
        if (end <= start) return 1f
        return ((value - start) / (end - start)).coerceIn(0f, 1f)
    }

    private fun normalizeAngleDegrees(value: Float): Float {
        var wrapped = value
        while (wrapped > 180f) wrapped -= 360f
        while (wrapped < -180f) wrapped += 360f
        return wrapped
    }

    private fun projectRelativePoseToScreenAxes(
        relativePitch: Float,
        relativeYaw: Float,
        relativeRoll: Float,
    ): ScreenAxisPose {
        val rollBlend = normalizeProgress(
            value = abs(relativeRoll),
            start = RealWorldNormalize.ROLL_AXIS_BLEND_START,
            end = RealWorldNormalize.ROLL_AXIS_BLEND_FULL,
        )
        val effectiveRoll = relativeRoll * rollBlend
        val radians = Math.toRadians(effectiveRoll.toDouble())
        val cosRoll = cos(radians).toFloat()
        val sinRoll = sin(radians).toFloat()

        val horizontal = (relativeYaw * cosRoll) - (relativePitch * sinRoll)
        val vertical = (relativeYaw * sinRoll) + (relativePitch * cosRoll)

        return ScreenAxisPose(
            horizontal = horizontal,
            vertical = vertical,
            relativeRoll = relativeRoll,
        )
    }

    private fun computePitchFreeRangeProgress(relativePitch: Float): Float {
        return if (relativePitch < 0f) {
            normalizeProgress(
                value = abs(relativePitch),
                start = RealWorldNormalize.LOW_PITCH_FREE_RANGE_START,
                end = RealWorldNormalize.LOW_PITCH_FREE_RANGE_FULL
            )
        } else {
            normalizeProgress(
                value = relativePitch,
                start = RealWorldNormalize.HIGH_PITCH_FREE_RANGE_START,
                end = RealWorldNormalize.HIGH_PITCH_FREE_RANGE_FULL
            )
        }
    }

    private fun computeAxisOffsetPx(
        axisDegrees: Float,
        startDegrees: Float,
        fullDegrees: Float,
        maxOffsetPx: Float,
    ): Float {
        val progress = normalizeProgress(
            value = abs(axisDegrees),
            start = startDegrees,
            end = fullDegrees,
        )
        return maxOffsetPx * progress * if (axisDegrees >= 0f) 1f else -1f
    }

    fun applyCompensation(
        rawX: Float,
        rawY: Float,
        rawPitch: Float,
        rawYaw: Float,
        rawRoll: Float,
        currentFaceDistance: Float,
        screenWidth: Float,
        screenHeight: Float,
        isCalibrationMode: Boolean = false
    ): PointF {
        val filteredPose = getFilteredPose() ?: observePose(rawPitch, rawYaw, rawRoll)
        val posePitch = filteredPose.pitch
        val poseYaw = filteredPose.yaw
        val poseRoll = filteredPose.roll

        if (isCalibrationMode) {
            return PointF(rawX, rawY)
        }

        val relativePitch = posePitch - pitchBaseline
        val relativeYaw = poseYaw - yawBaseline

        val relativeRoll = normalizeAngleDegrees(poseRoll - rollBaseline)
        val screenAxisPose = projectRelativePoseToScreenAxes(
            relativePitch = relativePitch,
            relativeYaw = relativeYaw,
            relativeRoll = relativeRoll,
        )

        if (!RealWorldNormalize.ENABLE_ALL_PHYSICS_MODIFIERS ||
            !RealWorldNormalize.ENABLE_POSTURE_INVARIANT_COMPENSATION
        ) {
            return PointF(rawX, rawY)
        }

        val distanceScale = if (distanceBaseline > 0f) {
            (distanceBaseline / max(currentFaceDistance, 1f)).coerceIn(
                RealWorldNormalize.POSE_DISTANCE_SCALE_MIN,
                RealWorldNormalize.POSE_DISTANCE_SCALE_MAX,
            )
        } else {
            1f
        }

        val horizontalOffsetPx = computeAxisOffsetPx(
            axisDegrees = screenAxisPose.horizontal,
            startDegrees = RealWorldNormalize.POSE_OFFSET_START,
            fullDegrees = RealWorldNormalize.POSE_OFFSET_FULL,
            maxOffsetPx = screenWidth * RealWorldNormalize.POSE_OFFSET_MAX_X_RATIO,
        )
        val centerFadeDistanceX = (screenWidth * RealWorldNormalize.POSE_CENTER_FADE_WIDTH_RATIO).coerceAtLeast(1f)
        val centerFadeX = (kotlin.math.abs(rawX - (screenWidth / 2f)) / centerFadeDistanceX).coerceIn(0f, 1f)
        val verticalPoseStrength = max(
            normalizeProgress(
                value = abs(screenAxisPose.vertical),
                start = RealWorldNormalize.POSE_OFFSET_START,
                end = RealWorldNormalize.POSE_OFFSET_FULL,
            ),
            computePitchFreeRangeProgress(screenAxisPose.vertical),
        )
        val verticalOffsetPx = (screenHeight * RealWorldNormalize.POSE_OFFSET_MAX_Y_RATIO) *
            verticalPoseStrength * if (screenAxisPose.vertical >= 0f) 1f else -1f

        return PointF(
            rawX + (horizontalOffsetPx * distanceScale * centerFadeX),
            rawY + (verticalOffsetPx * distanceScale),
        )
    }

    fun getRelativePitch(rawPitch: Float): Float {
        return (getFilteredPose()?.pitch ?: rawPitch) - pitchBaseline
    }

    fun getRelativeScreenPose(rawPitch: Float, rawYaw: Float, rawRoll: Float): ScreenAxisPose {
        val filteredPose = getFilteredPose() ?: observePose(rawPitch, rawYaw, rawRoll)
        return projectRelativePoseToScreenAxes(
            relativePitch = filteredPose.pitch - pitchBaseline,
            relativeYaw = filteredPose.yaw - yawBaseline,
            relativeRoll = normalizeAngleDegrees(filteredPose.roll - rollBaseline),
        )
    }

    fun getPitchStabilizerProgress(relativePitch: Float): Float {
        return normalizeProgress(
            value = abs(relativePitch),
            start = RealWorldNormalize.EXTREME_PITCH_STABILIZER_START,
            end = RealWorldNormalize.EXTREME_PITCH_STABILIZER_FULL
        )
    }
}
