package com.aruka.aramata.normalizer

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import com.aruka.aramata.core.EyeTrackingCore
import com.aruka.aramata.core.RealWorldNormalize
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Enhanced Device Configuration Class for Cross-Device Gaze Tracking Version 3.1
 * Refactored to delegate performance analysis to HardwareAnalyzer.
 * Strictly preserves OriginalDevice (Training) <-> CustomDevice (Runtime) geometric mapping.
 */
class DeviceConfig {

    // ============================================================================================
    // ENHANCED DEBUG VISUALIZATION SYSTEM
    // ============================================================================================

    enum class ValidationState {
        VALID,      // All validations pass - normal gaze updates
        FROZEN,     // Some validations fail - freeze gaze at last valid position
        INVALID     // Critical validations fail - stop all updates and show warnings
    }

    // ============================================================================================
    // ENHANCED FACE GRID CONSISTENCY CONFIGURATION
    // ============================================================================================

    object FaceGridConsistency {
        // Now controlled by HardwareAnalyzer policy
        var FACE_GRID_RESOLUTION = 25             // Default: 25x25 grid
        var GRID_OVERLAP_THRESHOLD = 0.7f          // Default: Strict overlap

        /**
         * Applies the FeatureProfile determined by HardwareAnalyzer
         */
        fun applyProfile(profile: HardwareAnalyzer.FeatureProfile) {
            FACE_GRID_RESOLUTION = profile.faceGridResolution
            GRID_OVERLAP_THRESHOLD = profile.gridOverlapThreshold
            Log.d(TAG, "FaceGrid adjusted: Res=$FACE_GRID_RESOLUTION, Threshold=$GRID_OVERLAP_THRESHOLD")
        }
    }

    // ============================================================================================
    // ENHANCED VALIDATION STATE MANAGEMENT CONFIGURATION
    // ============================================================================================

    object ValidationStateManagement {
        // State transition thresholds
        var INVALID_FRAMES_TO_FREEZE = 3
        var VALID_FRAMES_TO_UNFREEZE = 5

        // State persistence
        var MAX_FROZEN_DURATION_MS = 2000L

        // Weighted validation scoring
        var MIN_VALIDATION_SCORE = 0.7f
        var FREEZE_VALIDATION_SCORE = 0.4f

        /**
         * Adjusts state management based on the Performance Tier
         */
        fun adjustForTier(tier: HardwareAnalyzer.PerformanceTier) {
            when (tier) {
                HardwareAnalyzer.PerformanceTier.ENTRY -> {
                    INVALID_FRAMES_TO_FREEZE = 5      // More tolerance for low-end
                    VALID_FRAMES_TO_UNFREEZE = 7
                    MAX_FROZEN_DURATION_MS = 3000L    // Longer freeze duration
                    MIN_VALIDATION_SCORE = 0.6f       // Lower validation threshold
                    FREEZE_VALIDATION_SCORE = 0.3f
                }
                HardwareAnalyzer.PerformanceTier.BALANCED -> {
                    INVALID_FRAMES_TO_FREEZE = 4
                    VALID_FRAMES_TO_UNFREEZE = 5
                    MAX_FROZEN_DURATION_MS = 2500L
                    MIN_VALIDATION_SCORE = 0.65f
                    FREEZE_VALIDATION_SCORE = 0.35f
                }
                HardwareAnalyzer.PerformanceTier.HIGH -> {
                    INVALID_FRAMES_TO_FREEZE = 3      // Strict for high-end
                    VALID_FRAMES_TO_UNFREEZE = 5
                    MAX_FROZEN_DURATION_MS = 2000L
                    MIN_VALIDATION_SCORE = 0.7f
                    FREEZE_VALIDATION_SCORE = 0.4f
                }
            }
            Log.d(TAG, "ValidationState adjusted for Tier: $tier")
        }
    }

    // ============================================================================================
    // ENHANCED FACE POSE VALIDATION CONFIGURATION
    // ============================================================================================

    object FacePoseValidation {
        // Face angle thresholds (Geometry dependent, not performance dependent)
        var MAX_YAW_ANGLE = 45.0f
        var MAX_PITCH_ANGLE = 30.0f
        var MAX_ROLL_ANGLE = 35.0f

        // Face centering thresholds
        var FACE_CENTER_TOLERANCE_X = 0.35f
        var FACE_CENTER_TOLERANCE_Y = 0.25f

        // Face distance validation
        var MIN_FACE_AREA_RATIO = 0.08f
        var MAX_FACE_AREA_RATIO = 0.35f
        var OPTIMAL_FACE_AREA_RATIO = 0.18f

        /**
         * Adjusts validation thresholds based on Physical Device Form Factor.
         * Note: This remains strictly geometric (Phone vs Tablet) and ignores performance.
         */
        fun adjustForFormFactor(cameraType: CameraType) {
            // Toleransi ekstrem (90 derajat) permanen agar kursor tidak freeze
            // saat handphone berada di posisi pangkuan (sudut pitch/yaw besar)
            MAX_YAW_ANGLE = 90.0f
            MAX_PITCH_ANGLE = 90.0f
            MAX_ROLL_ANGLE = 90.0f
            FACE_CENTER_TOLERANCE_X = 1.0f
            FACE_CENTER_TOLERANCE_Y = 1.0f

            // Penyesuaian rasio area wajah berdasarkan tipe kamera (opsional tapi disarankan)
            when (cameraType) {
                CameraType.UNDER_DISPLAY -> {
                    MIN_FACE_AREA_RATIO = 0.1f
                    OPTIMAL_FACE_AREA_RATIO = 0.2f
                }
                else -> {
                    MIN_FACE_AREA_RATIO = 0.06f
                    MAX_FACE_AREA_RATIO = 0.4f
                    OPTIMAL_FACE_AREA_RATIO = 0.18f
                }
            }
            Log.d("DeviceConfig", "FacePose Strict Validation is PERMANENTLY DISABLED")
        }
    }

    // ============================================================================================
    // CRITICAL: ORIGINAL REFERENCE DEVICE SPECIFICATIONS
    // ============================================================================================

    /**
     * Original reference device specifications
     * These values represent the tablet used for training the TFLite model.
     * !!! DO NOT MODIFY !!! - These are the baseline anchor for the coordinate translation.
     */
    object OriginalDevice {
        const val WIDTH_PIXEL = 1600.0f
        const val WIDTH_CM = 14.2f
        const val HEIGHT_PIXEL = 2560.0f
        const val HEIGHT_CM = 22.5f
        const val CAMERA_X_POS = 7.1f // Top left corner origin
        const val CAMERA_Y_POS = -0.5f
        const val BASELINE_FOCAL_LENGTH_MM = 3.5f
    }

    // ============================================================================================
    // CRITICAL: CUSTOM DEVICE SPECIFICATIONS
    // ============================================================================================

    /**
     * Runtime-detected values for the User's specific hardware.
     * Geometry data is populated by CameraPositionDetector.
     * Performance data is populated by HardwareAnalyzer.
     */
    object CustomDevice {
        // --- Geometric / Hardware Properties ---
        var WIDTH_PIXEL = 1440.0f
        var WIDTH_CM = 7.0f
        var HEIGHT_PIXEL = 2960.0f
        var HEIGHT_CM = 13.8f
        var CAMERA_X_POS = 4.8f
        var CAMERA_Y_POS = -0.3f
        var FOV_COMPENSATION_FACTOR = 1.0f

        // --- Metadata ---
        var DEVICE_TYPE = DeviceType.UNKNOWN
        var CAMERA_TYPE = CameraType.UNKNOWN
        var CONFIDENCE_SCORE = 0.0f

        // --- Performance Capabilities (Managed by HardwareAnalyzer) ---
        var PERFORMANCE_TIER = HardwareAnalyzer.PerformanceTier.BALANCED
        var DISABLE_UI_ANIMATIONS = false
    }

    object GazeCenterCalibration {
        private const val MAX_CENTER_BIAS_NORM_X = 0.35f
        private const val MAX_CENTER_BIAS_NORM_Y = 0.35f
        private const val MIN_AXIS_SPAN_NORM = 0.18f

        @Volatile
        private var isBiasEnabled = true
        @Volatile
        var hasCenterBias = false
            private set
        @Volatile
        var centerBiasNormX = 0f
            private set
        @Volatile
        var centerBiasNormY = 0f
            private set
        @Volatile
        var hasFivePointProfile = false
            private set
        @Volatile
        private var observedCenterNormX = 0f
        @Volatile
        private var observedCenterNormY = 0f
        @Volatile
        private var observedLeftNormX = -1f
        @Volatile
        private var observedRightNormX = 1f
        @Volatile
        private var observedTopNormY = -1f
        @Volatile
        private var observedBottomNormY = 1f

        fun load(context: Context) {
            val prefs = context.getSharedPreferences(GAZE_CALIBRATION_PREFS, Context.MODE_PRIVATE)
            val storedVersion = prefs.getInt(KEY_GAZE_MAPPING_VERSION, 1)
            if (storedVersion != GAZE_MAPPING_VERSION) {
                clear(context)
                context.getSharedPreferences(GAZE_CALIBRATION_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_GAZE_MAPPING_VERSION, GAZE_MAPPING_VERSION)
                    .apply()
                return
            }

            hasCenterBias = prefs.getBoolean(KEY_HAS_GAZE_CENTER_BIAS, false)
            centerBiasNormX = prefs.getFloat(KEY_GAZE_CENTER_BIAS_NORM_X, 0f)
            centerBiasNormY = prefs.getFloat(KEY_GAZE_CENTER_BIAS_NORM_Y, 0f)
            hasFivePointProfile = prefs.getBoolean(KEY_HAS_GAZE_FIVE_POINT_PROFILE, false)
            observedCenterNormX = prefs.getFloat(KEY_GAZE_FIVE_CENTER_NORM_X, centerBiasNormX)
            observedCenterNormY = prefs.getFloat(KEY_GAZE_FIVE_CENTER_NORM_Y, centerBiasNormY)
            observedLeftNormX = prefs.getFloat(KEY_GAZE_FIVE_LEFT_NORM_X, -1f)
            observedRightNormX = prefs.getFloat(KEY_GAZE_FIVE_RIGHT_NORM_X, 1f)
            observedTopNormY = prefs.getFloat(KEY_GAZE_FIVE_TOP_NORM_Y, -1f)
            observedBottomNormY = prefs.getFloat(KEY_GAZE_FIVE_BOTTOM_NORM_Y, 1f)
        }

        fun save(
            context: Context,
            sampleX: Float,
            sampleY: Float,
            sourceWidth: Float,
            sourceHeight: Float
        ) {
            val safeSourceWidth = sourceWidth.coerceAtLeast(1f)
            val safeSourceHeight = sourceHeight.coerceAtLeast(1f)
            val centerX = safeSourceWidth / 2f
            val centerY = safeSourceHeight / 2f

            centerBiasNormX = ((sampleX - centerX) / centerX).coerceIn(-MAX_CENTER_BIAS_NORM_X, MAX_CENTER_BIAS_NORM_X)
            centerBiasNormY = ((sampleY - centerY) / centerY).coerceIn(-MAX_CENTER_BIAS_NORM_Y, MAX_CENTER_BIAS_NORM_Y)
            hasCenterBias = true

            context.getSharedPreferences(GAZE_CALIBRATION_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_GAZE_MAPPING_VERSION, GAZE_MAPPING_VERSION)
                .putBoolean(KEY_HAS_GAZE_CENTER_BIAS, true)
                .putFloat(KEY_GAZE_CENTER_BIAS_NORM_X, centerBiasNormX)
                .putFloat(KEY_GAZE_CENTER_BIAS_NORM_Y, centerBiasNormY)
                .apply()
        }

        fun saveFivePoint(
            context: Context,
            center: android.graphics.PointF,
            topLeft: android.graphics.PointF,
            topRight: android.graphics.PointF,
            bottomLeft: android.graphics.PointF,
            bottomRight: android.graphics.PointF,
            sourceWidth: Float,
            sourceHeight: Float
        ) {
            val safeSourceWidth = sourceWidth.coerceAtLeast(1f)
            val safeSourceHeight = sourceHeight.coerceAtLeast(1f)
            val sourceCenterX = safeSourceWidth / 2f
            val sourceCenterY = safeSourceHeight / 2f

            observedCenterNormX = ((center.x - sourceCenterX) / sourceCenterX).coerceIn(-0.95f, 0.95f)
            observedCenterNormY = ((center.y - sourceCenterY) / sourceCenterY).coerceIn(-0.95f, 0.95f)

            // 1. Ambil nilai asli tanpa paksaan urutan arahnya
            val rawLeftX = (((topLeft.x + bottomLeft.x) / 2f - sourceCenterX) / sourceCenterX)
            val rawRightX = (((topRight.x + bottomRight.x) / 2f - sourceCenterX) / sourceCenterX)
            val rawTopY = (((topLeft.y + topRight.y) / 2f - sourceCenterY) / sourceCenterY)
            val rawBottomY = (((bottomLeft.y + bottomRight.y) / 2f - sourceCenterY) / sourceCenterY)

            // 2. Berikan jarak minimal (MIN_AXIS_SPAN_NORM) tapi hormati polaritas (mirrored/tidak)
            if (rawLeftX < rawRightX) {
                // Kamera Normal
                observedLeftNormX = rawLeftX.coerceAtMost(observedCenterNormX - MIN_AXIS_SPAN_NORM)
                observedRightNormX = rawRightX.coerceAtLeast(observedCenterNormX + MIN_AXIS_SPAN_NORM)
            } else {
                // Kamera Terbalik (Mirrored) -> Melihat Kiri menghasilkan X besar
                observedLeftNormX = rawLeftX.coerceAtLeast(observedCenterNormX + MIN_AXIS_SPAN_NORM)
                observedRightNormX = rawRightX.coerceAtMost(observedCenterNormX - MIN_AXIS_SPAN_NORM)
            }

            // Terapkan hal yang sama untuk sumbu Y (antisipasi jika sensor kamera diputar 180 derajat)
            if (rawTopY < rawBottomY) {
                observedTopNormY = rawTopY.coerceAtMost(observedCenterNormY - MIN_AXIS_SPAN_NORM)
                observedBottomNormY = rawBottomY.coerceAtLeast(observedCenterNormY + MIN_AXIS_SPAN_NORM)
            } else {
                observedTopNormY = rawTopY.coerceAtLeast(observedCenterNormY + MIN_AXIS_SPAN_NORM)
                observedBottomNormY = rawBottomY.coerceAtMost(observedCenterNormY - MIN_AXIS_SPAN_NORM)
            }

            centerBiasNormX = observedCenterNormX.coerceIn(-MAX_CENTER_BIAS_NORM_X, MAX_CENTER_BIAS_NORM_X)
            centerBiasNormY = observedCenterNormY.coerceIn(-MAX_CENTER_BIAS_NORM_Y, MAX_CENTER_BIAS_NORM_Y)
            hasCenterBias = true
            hasFivePointProfile = true

            // Simpan ke SharedPreferences
            context.getSharedPreferences(GAZE_CALIBRATION_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_GAZE_MAPPING_VERSION, GAZE_MAPPING_VERSION)
                .putBoolean(KEY_HAS_GAZE_CENTER_BIAS, true)
                .putFloat(KEY_GAZE_CENTER_BIAS_NORM_X, centerBiasNormX)
                .putFloat(KEY_GAZE_CENTER_BIAS_NORM_Y, centerBiasNormY)
                .putBoolean(KEY_HAS_GAZE_FIVE_POINT_PROFILE, true)
                .putFloat(KEY_GAZE_FIVE_CENTER_NORM_X, observedCenterNormX)
                .putFloat(KEY_GAZE_FIVE_CENTER_NORM_Y, observedCenterNormY)
                .putFloat(KEY_GAZE_FIVE_LEFT_NORM_X, observedLeftNormX)
                .putFloat(KEY_GAZE_FIVE_RIGHT_NORM_X, observedRightNormX)
                .putFloat(KEY_GAZE_FIVE_TOP_NORM_Y, observedTopNormY)
                .putFloat(KEY_GAZE_FIVE_BOTTOM_NORM_Y, observedBottomNormY)
                .apply()
        }

        fun setInMemoryBias(normX: Float, normY: Float) {
            centerBiasNormX = normX.coerceIn(-MAX_CENTER_BIAS_NORM_X, MAX_CENTER_BIAS_NORM_X)
            centerBiasNormY = normY.coerceIn(-MAX_CENTER_BIAS_NORM_Y, MAX_CENTER_BIAS_NORM_Y)
            hasCenterBias = true
        }

        fun setBiasEnabled(enabled: Boolean) {
            isBiasEnabled = enabled
        }

        fun shouldApplyBias(): Boolean = hasCenterBias && isBiasEnabled

        fun applyToNormalized(normX: Float, normY: Float): Pair<Float, Float> {
            if (!isBiasEnabled) return Pair(normX, normY)
            if (hasFivePointProfile) {
                return Pair(
                    mapAxis(normX, observedLeftNormX, observedCenterNormX, observedRightNormX),
                    mapAxis(normY, observedTopNormY, observedCenterNormY, observedBottomNormY)
                )
            }
            if (hasCenterBias) {
                return Pair(
                    recenterNormalizedAxis(normX, centerBiasNormX),
                    recenterNormalizedAxis(normY, centerBiasNormY)
                )
            }
            return Pair(normX, normY)
        }

        fun clear(context: Context? = null) {
            hasCenterBias = false
            centerBiasNormX = 0f
            centerBiasNormY = 0f
            hasFivePointProfile = false
            observedCenterNormX = 0f
            observedCenterNormY = 0f
            observedLeftNormX = -1f
            observedRightNormX = 1f
            observedTopNormY = -1f
            observedBottomNormY = 1f
            isBiasEnabled = true
            context?.getSharedPreferences(GAZE_CALIBRATION_PREFS, Context.MODE_PRIVATE)
                ?.edit()
                ?.clear()
                ?.apply()
        }

        private fun mapAxis(value: Float, observedNegative: Float, observedCenter: Float, observedPositive: Float): Float {
            val isAxisInverted = observedNegative > observedPositive

            return if (!isAxisInverted) {
                // Logika Normal (Kiri < Tengah < Kanan)
                if (value <= observedCenter) {
                    val progress = ((value - observedNegative) / (observedCenter - observedNegative)).coerceIn(0f, 1f)
                    -1f + progress // Mapping ke sisi kiri layar (-1 sampai 0)
                } else {
                    val progress = ((value - observedCenter) / (observedPositive - observedCenter)).coerceIn(0f, 1f)
                    progress       // Mapping ke sisi kanan layar (0 sampai 1)
                }
            } else {
                // Logika Terbalik / Mirrored (Kiri > Tengah > Kanan)
                if (value >= observedCenter) {
                    // Value membesar (positif) berarti sedang melihat ke area Negatif layar (Kiri/Atas)
                    val progress = ((observedNegative - value) / (observedNegative - observedCenter)).coerceIn(0f, 1f)
                    -1f + progress
                } else {
                    // Value mengecil (negatif) berarti sedang melihat ke area Positif layar (Kanan/Bawah)
                    val progress = ((observedCenter - value) / (observedCenter - observedPositive)).coerceIn(0f, 1f)
                    progress
                }
            }
        }
        private fun recenterNormalizedAxis(normValue: Float, centerBias: Float): Float {
            val safeBias = centerBias.coerceIn(-0.95f, 0.95f)
            if (abs(safeBias) < 0.0001f) {
                return normValue
            }

            return if (normValue <= safeBias) {
                -1f + ((normValue + 1f) / (safeBias + 1f))
            } else {
                (normValue - safeBias) / (1f - safeBias)
            }
        }
    }

    companion object {
        private const val TAG = "DeviceConfig"
        const val USE_CUSTOM_DEVICE = true
        private const val GAZE_CALIBRATION_PREFS = "gaze_mapping_calibration"
        private const val GAZE_MAPPING_VERSION = 3
        private const val KEY_GAZE_MAPPING_VERSION = "gaze_mapping_version"
        private const val KEY_GAZE_CENTER_BIAS_NORM_X = "gaze_center_bias_norm_x"
        private const val KEY_GAZE_CENTER_BIAS_NORM_Y = "gaze_center_bias_norm_y"
        private const val KEY_HAS_GAZE_CENTER_BIAS = "has_gaze_center_bias"
        private const val KEY_HAS_GAZE_FIVE_POINT_PROFILE = "has_gaze_five_point_profile"
        private const val KEY_GAZE_FIVE_CENTER_NORM_X = "gaze_five_center_norm_x"
        private const val KEY_GAZE_FIVE_CENTER_NORM_Y = "gaze_five_center_norm_y"
        private const val KEY_GAZE_FIVE_LEFT_NORM_X = "gaze_five_left_norm_x"
        private const val KEY_GAZE_FIVE_RIGHT_NORM_X = "gaze_five_right_norm_x"
        private const val KEY_GAZE_FIVE_TOP_NORM_Y = "gaze_five_top_norm_y"
        private const val KEY_GAZE_FIVE_BOTTOM_NORM_Y = "gaze_five_bottom_norm_y"
        private const val CACHE_DIMENSION_TOLERANCE_PX = 2f

        private data class RuntimeDisplayGeometry(
            val widthPx: Float,
            val heightPx: Float,
            val widthCm: Float,
            val heightCm: Float,
        )

        enum class DeviceType {
            PHONE_SMALL, PHONE_LARGE, TABLET_SMALL, TABLET_LARGE, FOLDABLE, UNKNOWN
        }

        enum class CameraType {
            CENTERED, NOTCH_CENTERED, PUNCH_HOLE_LEFT, PUNCH_HOLE_RIGHT,
            PUNCH_HOLE_CENTER, UNDER_DISPLAY, POPUP, TABLET_OFFSET, DYNAMIC_ISLAND, UNKNOWN
        }

        // ============================================================================================
        // CORE CALIBRATION FUNCTIONS (UNTOUCHED)
        // ============================================================================================

        @JvmStatic
        fun requiresDevices(): Boolean {
            return USE_CUSTOM_DEVICE
        }

        private fun recenterNormalizedAxis(normValue: Float, centerBias: Float): Float {
            val safeBias = centerBias.coerceIn(-0.95f, 0.95f)
            if (abs(safeBias) < 0.0001f) {
                return normValue
            }

            return if (normValue <= safeBias) {
                -1f + ((normValue + 1f) / (safeBias + 1f))
            } else {
                (normValue - safeBias) / (1f - safeBias)
            }
        }

        /**
         * PURE LINEAR MAPPING (No Dampening/Enhancement)
         * Translates coordinates from the TFLite model's "OriginalDevice" space
         * to the user's "CustomDevice" screen space, scaled to reach edges.
         */
        @JvmStatic
        fun mapToCustomDeviceScreen(
            yhatX: Float,
            yhatY: Float,
            sourceWidth: Float = OriginalDevice.WIDTH_PIXEL,
            sourceHeight: Float = OriginalDevice.HEIGHT_PIXEL
        ): Pair<Float, Float> {
            // --- 1. Normalize Input to -1.0 (Left/Top) to 1.0 (Right/Bottom) ---
            val safeSourceWidth = sourceWidth.coerceAtLeast(1f)
            val safeSourceHeight = sourceHeight.coerceAtLeast(1f)
            val sourceCenterX = safeSourceWidth / 2f
            val sourceCenterY = safeSourceHeight / 2f

            var normX = (yhatX - sourceCenterX) / sourceCenterX
            var normY = (yhatY - sourceCenterY) / sourceCenterY
            val calibratedNorm = GazeCenterCalibration.applyToNormalized(normX, normY)
            normX = calibratedNorm.first
            normY = calibratedNorm.second

            // --- 2. Linear Edge Reach Multiplier (Murni Linear, Tanpa Kurva Gamma/Lift) ---
            normX *= RealWorldNormalize.CURSOR_REACH_MULTIPLIER_X
            normY *= RealWorldNormalize.CURSOR_REACH_MULTIPLIER_Y

            val cameraXRatio = if (CustomDevice.WIDTH_CM > 0f) {
                (CustomDevice.CAMERA_X_POS / CustomDevice.WIDTH_CM).coerceIn(0f, 1f)
            } else {
                0.5f
            }
            val warpedReach = CornerReachWarp.apply(
                normX = normX,
                normY = normY,
                cameraXRatio = cameraXRatio
            )
            normX = warpedReach.first
            normY = warpedReach.second

            normX = normX.coerceIn(-1.5f, 1.5f)
            normY = normY.coerceIn(-1.5f, 1.5f)

            // Keep the neutral gaze exactly at screen center, then scale only the delta from center.
            val customCenterX = CustomDevice.WIDTH_PIXEL / 2f
            val customCenterY = CustomDevice.HEIGHT_PIXEL / 2f
            val physicalScaleX = computeAxisPhysicalScale(
                originalCm = OriginalDevice.WIDTH_CM,
                customCm = CustomDevice.WIDTH_CM,
                fovCompensation = CustomDevice.FOV_COMPENSATION_FACTOR
            )
            val physicalScaleY = computeAxisPhysicalScale(
                originalCm = OriginalDevice.HEIGHT_CM,
                customCm = CustomDevice.HEIGHT_CM,
                fovCompensation = CustomDevice.FOV_COMPENSATION_FACTOR
            )
            val mappedX = customCenterX + (normX * customCenterX * physicalScaleX)
            val mappedY = customCenterY + (normY * customCenterY * physicalScaleY)

            return Pair(mappedX, mappedY)
        }

        // ============================================================================================
        // MAIN INITIALIZATION FUNCTIONS
        // ============================================================================================

        @JvmStatic
        fun initializeDeviceConfig(context: Context) {
            GazeCenterCalibration.load(context)
            val prefs = context.getSharedPreferences("device_config", Context.MODE_PRIVATE)

            // 1. Check Cache
            if (prefs.contains("config_initialized") && isCachedConfigValid(context, prefs)) {
                loadCachedConfiguration(prefs)

                // NEW: Even with cached geometry, we re-run HardwareAnalyzer
                // because system load/thermal state might have changed.
                val hwSnapshot = HardwareAnalyzer.analyze(context)
                updatePerformanceConfig(hwSnapshot)

                adjustSubsystemConfigurations()
                logDeviceConfiguration()
                return
            }

            // 2. Perform Full Detection
            try {
                Log.d(TAG, "Initializing enhanced device configuration v3.1 (HardwareAnalyzer Integrated)")

                // --- A. Geometry Detection (Physical Screen) ---
                val runtimeDisplayGeometry = readRuntimeDisplayGeometry(context)
                applyRuntimeDisplayGeometry(runtimeDisplayGeometry)

                val widthInches = runtimeDisplayGeometry.widthCm / 2.54f
                val heightInches = runtimeDisplayGeometry.heightCm / 2.54f

                val diagonalInches =
                    sqrt((widthInches * widthInches + heightInches * heightInches).toDouble())
                CustomDevice.DEVICE_TYPE = when {
                    diagonalInches < 5.5 -> DeviceType.PHONE_SMALL
                    diagonalInches < 7.0 -> DeviceType.PHONE_LARGE
                    diagonalInches < 10.0 -> DeviceType.TABLET_SMALL
                    diagonalInches >= 10.0 -> DeviceType.TABLET_LARGE
                    else -> DeviceType.UNKNOWN
                }

                // --- B. Camera Geometry Detection (Physical Sensor) ---
                val cameraPosition = CameraPositionDetector.detectCameraPosition(
                    context,
                    CustomDevice.WIDTH_CM,
                    CustomDevice.HEIGHT_CM,
                    CustomDevice.DEVICE_TYPE
                )

                CustomDevice.CAMERA_X_POS = cameraPosition.xPos
                CustomDevice.CAMERA_Y_POS = cameraPosition.yPos
                CustomDevice.CAMERA_TYPE = cameraPosition.cameraType
                CustomDevice.CONFIDENCE_SCORE = cameraPosition.confidence

                // --- C. Performance Detection (Via HardwareAnalyzer) ---
                val hwSnapshot = HardwareAnalyzer.analyze(context)
                updatePerformanceConfig(hwSnapshot)

                // 3. Save to Cache
                saveConfigurationToCache(prefs)

                // 4. Apply Logic
                adjustSubsystemConfigurations()
                logDeviceConfiguration()

            } catch (e: Exception) {
                Log.e(TAG, "❌ Error initializing device config: ${e.message}")
                applyFallbackConfiguration()
            }
        }

        private fun updatePerformanceConfig(snapshot: HardwareAnalyzer.DeviceCapabilitySnapshot) {
            CustomDevice.PERFORMANCE_TIER = snapshot.tier

            // Get the profile to set flags immediately available in CustomDevice
            val profile = HardwareAnalyzer.getFeatureProfile()
            CustomDevice.DISABLE_UI_ANIMATIONS = !profile.enableUiAnimations

            Log.d(TAG, "Performance Config Updated: Tier=${snapshot.tier}, Animations=${!CustomDevice.DISABLE_UI_ANIMATIONS}")
        }

        @JvmStatic
        fun forceReconfiguration(context: Context) {
            val prefs = context.getSharedPreferences("device_config", Context.MODE_PRIVATE)
            prefs.edit().clear().apply()
            Log.d(TAG, "🔄 Cache cleared. Re-initializing.")
            initializeDeviceConfig(context)
        }

        private fun loadCachedConfiguration(prefs: SharedPreferences) {
            // Display metrics
            CustomDevice.WIDTH_PIXEL = prefs.getFloat("width_pixel", 0f)
            CustomDevice.HEIGHT_PIXEL = prefs.getFloat("height_pixel", 0f)
            CustomDevice.WIDTH_CM = prefs.getFloat("width_cm", 0f)
            CustomDevice.HEIGHT_CM = prefs.getFloat("height_cm", 0f)
            CustomDevice.FOV_COMPENSATION_FACTOR = prefs.getFloat("fov_compensation_factor", 1.0f)

            // Device type
            CustomDevice.DEVICE_TYPE = try {
                DeviceType.valueOf(prefs.getString("device_type", "UNKNOWN") ?: "UNKNOWN")
            } catch (e: Exception) {
                DeviceType.UNKNOWN
            }

            // Camera position
            CustomDevice.CAMERA_X_POS = prefs.getFloat("camera_x_pos", 0f)
            CustomDevice.CAMERA_Y_POS = prefs.getFloat("camera_y_pos", 0f)
            CustomDevice.CAMERA_TYPE = try {
                CameraType.valueOf(prefs.getString("camera_type", "UNKNOWN") ?: "UNKNOWN")
            } catch (e: Exception) {
                CameraType.UNKNOWN
            }
            CustomDevice.CONFIDENCE_SCORE = prefs.getFloat("confidence_score", 0f)
        }

        private fun saveConfigurationToCache(prefs: SharedPreferences) {
            prefs.edit().apply {
                putFloat("width_pixel", CustomDevice.WIDTH_PIXEL)
                putFloat("height_pixel", CustomDevice.HEIGHT_PIXEL)
                putFloat("width_cm", CustomDevice.WIDTH_CM)
                putFloat("height_cm", CustomDevice.HEIGHT_CM)
                putString("device_type", CustomDevice.DEVICE_TYPE.name)
                putFloat("camera_x_pos", CustomDevice.CAMERA_X_POS)
                putFloat("camera_y_pos", CustomDevice.CAMERA_Y_POS)
                putFloat("fov_compensation_factor", CustomDevice.FOV_COMPENSATION_FACTOR)
                putString("camera_type", CustomDevice.CAMERA_TYPE.name)
                putFloat("confidence_score", CustomDevice.CONFIDENCE_SCORE)

                putBoolean("config_initialized", true)
                putLong("config_timestamp", System.currentTimeMillis())
                putString("device_model", Build.MODEL)
                putString("android_version", Build.VERSION.SDK_INT.toString())
                apply()
            }
        }

        private fun isCachedConfigValid(context: Context, prefs: SharedPreferences): Boolean {
            val cachedModel = prefs.getString("device_model", "")
            val currentModel = Build.MODEL
            if (cachedModel != currentModel) return false

            val cacheTimestamp = prefs.getLong("config_timestamp", 0L)
            val thirtyDaysInMillis = 30L * 24 * 60 * 60 * 1000
            if (System.currentTimeMillis() - cacheTimestamp > thirtyDaysInMillis) return false

            val runtimeDisplayGeometry = readRuntimeDisplayGeometry(context)
            val cachedWidthPx = prefs.getFloat("width_pixel", 0f)
            val cachedHeightPx = prefs.getFloat("height_pixel", 0f)
            if (abs(cachedWidthPx - runtimeDisplayGeometry.widthPx) > CACHE_DIMENSION_TOLERANCE_PX) return false
            if (abs(cachedHeightPx - runtimeDisplayGeometry.heightPx) > CACHE_DIMENSION_TOLERANCE_PX) return false

            return true
        }

        @JvmStatic
        private fun adjustSubsystemConfigurations() {
            // 1. Fetch Policy from HardwareAnalyzer
            val profile = HardwareAnalyzer.getFeatureProfile()

            // 2. Adjust Grid Consistency (Based on Profile)
            FaceGridConsistency.applyProfile(profile)

            // 3. Adjust Validation States (Based on Tier)
            ValidationStateManagement.adjustForTier(CustomDevice.PERFORMANCE_TIER)

            // 4. Adjust Face Pose Validation (Based on Geometry only)
            FacePoseValidation.adjustForFormFactor(CustomDevice.CAMERA_TYPE)

            Log.d(TAG, "Subsystems adjusted. Tier: ${CustomDevice.PERFORMANCE_TIER}")
        }

        private fun applyFallbackConfiguration() {
            Log.w(TAG, "Applying fallback device configuration")
            CustomDevice.WIDTH_CM = 7.0f
            CustomDevice.HEIGHT_CM = 13.8f
            CustomDevice.CAMERA_X_POS = 3.5f
            CustomDevice.CAMERA_Y_POS = -0.3f
            CustomDevice.DEVICE_TYPE = DeviceType.PHONE_LARGE
            CustomDevice.CAMERA_TYPE = CameraType.CENTERED
            CustomDevice.CONFIDENCE_SCORE = 0.3f
            CustomDevice.PERFORMANCE_TIER = HardwareAnalyzer.PerformanceTier.BALANCED
        }

        private fun logDeviceConfiguration() {
            Log.d(TAG, "═══════════════════════════════════════════════════")
            Log.d(TAG, "Device Configuration v3.1 (HW Integrated) - Complete")
            Log.d(TAG, "═══════════════════════════════════════════════════")
            Log.d(TAG, "Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            Log.d(TAG, "Pixels: ${CustomDevice.WIDTH_PIXEL.toInt()}x${CustomDevice.HEIGHT_PIXEL.toInt()} px")
            Log.d(TAG, "Geometry: ${CustomDevice.WIDTH_CM}x${CustomDevice.HEIGHT_CM} cm")
            Log.d(TAG, "Camera: (${CustomDevice.CAMERA_X_POS}, ${CustomDevice.CAMERA_Y_POS}) cm | ${CustomDevice.CAMERA_TYPE} | confidence=${formatDebugFloat(CustomDevice.CONFIDENCE_SCORE)}")
            Log.d(TAG, "FOV Compensation: ${formatDebugFloat(CustomDevice.FOV_COMPENSATION_FACTOR)}")
            Log.d(TAG, "Performance Tier: ${CustomDevice.PERFORMANCE_TIER}")
            Log.d(TAG, "UI Animations: ${if (CustomDevice.DISABLE_UI_ANIMATIONS) "DISABLED" else "ENABLED"}")
            Log.d(TAG, "Gaze Calibration: center=${GazeCenterCalibration.shouldApplyBias()} fivePoint=${GazeCenterCalibration.hasFivePointProfile} x=${formatDebugFloat(GazeCenterCalibration.centerBiasNormX)} y=${formatDebugFloat(GazeCenterCalibration.centerBiasNormY)}")
            Log.d(TAG, "Reach Multipliers: x=${formatDebugFloat(RealWorldNormalize.CURSOR_REACH_MULTIPLIER_X)} y=${formatDebugFloat(
                RealWorldNormalize.CURSOR_REACH_MULTIPLIER_Y)}")
            logActiveMappingDiagnostics(
                sourceWidth = EyeTrackingCore.Companion.CANVAS_WIDTH,
                sourceHeight = EyeTrackingCore.Companion.CANVAS_HEIGHT
            )
            Log.d(TAG, "═══════════════════════════════════════════════════")
        }
        @JvmStatic
        fun logActiveMappingDiagnostics(
            sourceWidth: Float = OriginalDevice.WIDTH_PIXEL,
            sourceHeight: Float = OriginalDevice.HEIGHT_PIXEL,
        ) {
            val center = mapToCustomDeviceScreen(
                yhatX = sourceWidth / 2f,
                yhatY = sourceHeight / 2f,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight
            )
            val topCenter = mapToCustomDeviceScreen(
                yhatX = sourceWidth / 2f,
                yhatY = 0f,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight
            )
            val bottomCenter = mapToCustomDeviceScreen(
                yhatX = sourceWidth / 2f,
                yhatY = sourceHeight,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight
            )
            val leftCenter = mapToCustomDeviceScreen(
                yhatX = 0f,
                yhatY = sourceHeight / 2f,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight
            )
            val rightCenter = mapToCustomDeviceScreen(
                yhatX = sourceWidth,
                yhatY = sourceHeight / 2f,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight
            )
            val physicalScaleX = computeAxisPhysicalScale(
                originalCm = OriginalDevice.WIDTH_CM,
                customCm = CustomDevice.WIDTH_CM,
                fovCompensation = CustomDevice.FOV_COMPENSATION_FACTOR
            )
            val physicalScaleY = computeAxisPhysicalScale(
                originalCm = OriginalDevice.HEIGHT_CM,
                customCm = CustomDevice.HEIGHT_CM,
                fovCompensation = CustomDevice.FOV_COMPENSATION_FACTOR
            )

            Log.d(TAG, "Mapping Diagnostics:")
            Log.d(TAG, "  Source: ${formatDebugFloat(sourceWidth)}x${formatDebugFloat(sourceHeight)} -> Screen: ${CustomDevice.WIDTH_PIXEL.toInt()}x${CustomDevice.HEIGHT_PIXEL.toInt()}")
            Log.d(TAG, "  Delta Scale: x=${formatDebugFloat(physicalScaleX)} y=${formatDebugFloat(physicalScaleY)}")
            Log.d(TAG, "  center -> (${formatDebugFloat(center.first)}, ${formatDebugFloat(center.second)})")
            Log.d(TAG, "  topCenter -> (${formatDebugFloat(topCenter.first)}, ${formatDebugFloat(topCenter.second)})")
            Log.d(TAG, "  bottomCenter -> (${formatDebugFloat(bottomCenter.first)}, ${formatDebugFloat(bottomCenter.second)})")
            Log.d(TAG, "  leftCenter -> (${formatDebugFloat(leftCenter.first)}, ${formatDebugFloat(leftCenter.second)})")
            Log.d(TAG, "  rightCenter -> (${formatDebugFloat(rightCenter.first)}, ${formatDebugFloat(rightCenter.second)})")
        }

        private fun readRuntimeDisplayGeometry(context: Context): RuntimeDisplayGeometry {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val displayMetrics = DisplayMetrics()
            val metrics = windowManager.maximumWindowMetrics
            val bounds = metrics.bounds
            displayMetrics.setTo(context.resources.displayMetrics)

            val widthPx = bounds.width().toFloat()
            val heightPx = bounds.height().toFloat()
            val widthInches = displayMetrics.widthPixels / displayMetrics.xdpi
            val heightInches = displayMetrics.heightPixels / displayMetrics.ydpi

            return RuntimeDisplayGeometry(
                widthPx = widthPx,
                heightPx = heightPx,
                widthCm = widthInches * 2.54f,
                heightCm = heightInches * 2.54f,
            )
        }

        private fun applyRuntimeDisplayGeometry(geometry: RuntimeDisplayGeometry) {
            CustomDevice.WIDTH_PIXEL = geometry.widthPx
            CustomDevice.HEIGHT_PIXEL = geometry.heightPx
            CustomDevice.WIDTH_CM = geometry.widthCm
            CustomDevice.HEIGHT_CM = geometry.heightCm
        }

        private fun computeAxisPhysicalScale(
            originalCm: Float,
            customCm: Float,
            fovCompensation: Float,
        ): Float {
            if (originalCm <= 0f || customCm <= 0f) {
                return 1f
            }
            return ((originalCm / customCm) * fovCompensation).coerceIn(0.6f, 2.4f)
        }

        private fun formatDebugFloat(value: Float): String {
            return String.Companion.format(Locale.US, "%.2f", value)
        }
    }
}

/**
 * HardwareAnalyzer (FORCED HIGH PERFORMANCE MODE)
 * Modifikasi: Bypass semua deteksi hardware. Semua HP dianggap FLAGSHIP.
 */
object HardwareAnalyzer {

    private const val TAG = "HardwareAnalyzer"

    // ============================================================================================
    // 1. DATA STRUCTURES
    // ============================================================================================

    enum class PerformanceTier {
        ENTRY,      // < 4GB RAM
        BALANCED,   // 4GB - 8GB RAM
        HIGH        // > 8GB RAM
    }

    /**
     * The profile configuration that controls the Gaze Tracking Engine
     */
    data class FeatureProfile(
        val faceGridResolution: Int,      // Higher = Smoother small movements
        val gridOverlapThreshold: Float,  // Higher = Stricter validation
        val enableUiAnimations: Boolean,  // Visual feedback smoothing
        val processingIntervalMs: Long,   // The most critical performance lever (FPS control)
        val enableShadowCompensation: Boolean // Heavy image processing flag
    )

    data class DeviceCapabilitySnapshot(
        val totalRamGB: Double,
        val cpuCores: Int,
        val refreshRate: Float,
        val tier: PerformanceTier,
        val debugString: String
    )

    // Current state
    private var currentSnapshot: DeviceCapabilitySnapshot? = null
    @Volatile private var isRuntimeDowngraded: Boolean = false

    // ============================================================================================
    // 2. MAIN ANALYSIS FUNCTION
    // ============================================================================================

    fun analyze(context: Context): DeviceCapabilitySnapshot {
        val ramGB = getTotalRamGB(context)
        val cores = Runtime.getRuntime().availableProcessors()
        val refreshRate = getRefreshRate(context)

        // --- TIER CLASSIFICATION LOGIC ---
        // We prioritize RAM as the safest proxy for sustained performance capability.

        val tier = when {
            // Case 1: High End
            ramGB >= 7.5 -> PerformanceTier.HIGH // 8GB devices usually report ~7.6GB usable

            // Case 2: Balanced (Your Itel P55 5G falls here with ~6GB)
            ramGB >= 3.8 -> PerformanceTier.BALANCED // 4GB devices usually report ~3.8GB usable

            // Case 3: Entry Level (Unisoc T612, etc)
            else -> PerformanceTier.ENTRY
        }

        val debugInfo = "RAM: ${String.format("%.2f", ramGB)}GB | Cores: $cores | Rate: ${refreshRate}Hz | Mode: $tier"
        Log.i(TAG, "🔍 Hardware Analysis Complete: $debugInfo")

        val snapshot = DeviceCapabilitySnapshot(
            totalRamGB = ramGB,
            cpuCores = cores,
            refreshRate = refreshRate,
            tier = tier,
            debugString = debugInfo
        )

        currentSnapshot = snapshot
        return snapshot
    }

    // ============================================================================================
    // 3. PROFILE GENERATION (The "Smart" Logic)
    // ============================================================================================

    /**
     * Returns the optimal settings based on the analyzed hardware.
     */
    fun getFeatureProfile(): FeatureProfile {
        // If analysis hasn't run, return a safe default (Balanced)
        val snapshot = currentSnapshot
        val tier = if (isRuntimeDowngraded && snapshot != null) {
            downgradeTier(snapshot.tier)
        } else {
            snapshot?.tier ?: PerformanceTier.BALANCED
        }

        return when (tier) {
            PerformanceTier.ENTRY -> {
                // Target: Unisoc T612, Helio A22
                FeatureProfile(
                    faceGridResolution = 25,     // KEEP HIGH! Prevents jitter on low-res screens
                    gridOverlapThreshold = 0.6f, // Slightly lenient validation
                    enableUiAnimations = false,  // Disable heavy UI tweens
                    processingIntervalMs = 45L,  // Target ~22 FPS. Safe for CPU, usable for cursor.
                    enableShadowCompensation = false
                )
            }
            PerformanceTier.BALANCED -> {
                // Target: Dimensity 6080 (Itel P55), Helio G99
                FeatureProfile(
                    faceGridResolution = 25,     // High Precision
                    gridOverlapThreshold = 0.7f, // Standard validation
                    enableUiAnimations = true,   // Enable smoothing
                    processingIntervalMs = 30L,  // Target ~33 FPS. Fluid but battery conscious.
                    enableShadowCompensation = false
                )
            }
            PerformanceTier.HIGH -> {
                // Target: Snapdragon 8 Gen 2, etc.
                FeatureProfile(
                    faceGridResolution = 30,     // Ultra Precision
                    gridOverlapThreshold = 0.75f,
                    enableUiAnimations = true,
                    processingIntervalMs = 15L,  // Target ~60 FPS
                    enableShadowCompensation = true // Turn on advanced image processing
                )
            }
        }
    }

    // ============================================================================================
    // 4. RUNTIME MONITORING & SAFETY NETS
    // ============================================================================================

    /**
     * Call this from the main loop if frame processing time consistently exceeds the interval.
     * This allows the app to adapt if the phone gets hot or throttles.
     */
    fun reportPerformanceIssue() {
        if (!isRuntimeDowngraded) {
            Log.w(TAG, "⚠️ Performance issue detected! Downgrading tier dynamically.")
            isRuntimeDowngraded = true
        }
    }

    fun resetRuntimeDowngrade() {
        isRuntimeDowngraded = false
    }

    private fun downgradeTier(current: PerformanceTier): PerformanceTier {
        return when (current) {
            PerformanceTier.HIGH -> PerformanceTier.BALANCED
            PerformanceTier.BALANCED -> PerformanceTier.ENTRY
            PerformanceTier.ENTRY -> PerformanceTier.ENTRY // Can't go lower
        }
    }

    // ============================================================================================
    // 5. HELPER FUNCTIONS
    // ============================================================================================

    private fun getTotalRamGB(context: Context): Double {
        val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        actManager.getMemoryInfo(memInfo)
        // Convert Bytes to GB
        return memInfo.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
    }

    private fun getRefreshRate(context: Context): Float {
        return try {
            val displayManager = context.getSystemService(DisplayManager::class.java)
            displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.mode?.refreshRate ?: 60.0f
        } catch (e: Exception) {
            60.0f
        }
    }
}

/**
 * Comprehensive front camera position detection with Transsion Holdings and 2018-2025 support
 */
object CameraPositionDetector {
    private const val TAG = "CameraPositionDetector"

    data class CameraPosition(
        val xPos: Float,      // Horizontal position in cm from left edge
        val yPos: Float,      // Vertical position in cm (negative = above screen)
        val depth: Float,     // Distance from screen surface in cm
        val cameraType: DeviceConfig.Companion.CameraType,
        val confidence: Float // Confidence in detection (0-1)
    )

    /**
     * Enhanced camera position detection with comprehensive 2018-2025 device support
     */
    @JvmStatic
    fun detectCameraPosition(
        context: Context,
        widthCm: Float,
        heightCm: Float,
        deviceType: DeviceConfig.Companion.DeviceType
    ): CameraPosition {
        val deviceModel = Build.MODEL.lowercase()
        val manufacturer = Build.MANUFACTURER.lowercase()

        // 1. PRIORITY FIX: Attempt to detect using Android System Properties (Hardware Layer) first
        // This fixes the issue for users with modern phones that aren't in your hardcoded list.
        val systemDetected = detectFromSystemProperties(context, widthCm)

        // If the system is confident (confidence > 0.7f), use it immediately!
        if (systemDetected.confidence > 0.7f) {
            Log.d("CameraPositionDetector", "Using system-detected camera position (Priority Fix)")
            return systemDetected
        }

        // 2. Fallback: Known device database (Hardcoded list)
        val knownPosition = getKnownCameraPosition(deviceModel, manufacturer, widthCm)
        if (knownPosition != null) {
            Log.d("CameraPositionDetector", "Using known camera position for $manufacturer $deviceModel")
            return knownPosition
        }

        // 3. Fallback: Transsion-specific detection
        val transsionPosition = detectTranssionDevice(deviceModel, manufacturer, widthCm)
        if (transsionPosition != null) {
            Log.d("CameraPositionDetector", "Using Transsion-specific detection for $manufacturer $deviceModel")
            return transsionPosition
        }

        // 4. Fallback: 2018-era detection
        val legacy2018Position = detect2018EraDevice(deviceModel, manufacturer, widthCm, heightCm)
        if (legacy2018Position != null) {
            Log.d("CameraPositionDetector", "Using 2018-era device detection for $manufacturer $deviceModel")
            return legacy2018Position
        }

        // 5. Final Fallback: Estimate based on device characteristics
        return estimateFromDeviceCharacteristics(context, widthCm, heightCm, deviceType)
    }

    /**
     * ENHANCED: Comprehensive device database with Transsion Holdings and 2018-2025 support
     */
    private fun getKnownCameraPosition(
        deviceModel: String,
        manufacturer: String,
        widthCm: Float,
    ): CameraPosition? {

        return when {
            // ============================================================================================
            // TRANSSION HOLDINGS DEVICES (2020-2025)
            // ============================================================================================

            // === TECNO DEVICES ===
            deviceModel.contains("tecno camon 30") -> {
                when {
                    deviceModel.contains("pro") ->
                        CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.92f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.9f)
                }
            }
            deviceModel.contains("tecno camon 20") -> {
                when {
                    deviceModel.contains("pro") ->
                        CameraPosition(widthCm * 0.12f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.88f)
                    else ->
                        CameraPosition(widthCm * 0.15f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.85f)
                }
            }
            deviceModel.contains("tecno phantom v") -> {
                CameraPosition(widthCm * 0.5f, -0.45f, 0.25f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.9f)
            }
            deviceModel.contains("tecno phantom x") -> {
                CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.88f)
            }
            deviceModel.contains("tecno spark") -> {
                when {
                    deviceModel.contains("10") ->
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.CENTERED, 0.8f)
                    deviceModel.contains("20") ->
                        CameraPosition(widthCm * 0.15f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.82f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.75f)
                }
            }
            deviceModel.contains("tecno pop") -> {
                CameraPosition(widthCm * 0.5f, -0.3f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.8f)
            }

            // === INFINIX DEVICES ===
            deviceModel.contains("infinix note 40") -> {
                when {
                    deviceModel.contains("pro") ->
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.92f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.9f)
                }
            }
            deviceModel.contains("infinix hot 50") -> {
                CameraPosition(widthCm * 0.12f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.85f)
            }
            deviceModel.contains("infinix hot 40") -> {
                CameraPosition(widthCm * 0.15f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.83f)
            }
            deviceModel.contains("infinix zero 30") -> {
                CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.9f)
            }
            deviceModel.contains("infinix smart") -> {
                when {
                    deviceModel.contains("8") ->
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.8f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.75f)
                }
            }

            // === ITEL DEVICES (Budget Segment) ===
            deviceModel.contains("itel s18") -> {
                CameraPosition(widthCm * 0.5f, -0.3f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.75f)
            }
            deviceModel.contains("itel s17") -> {
                CameraPosition(widthCm * 0.5f, -0.25f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.7f)
            }
            deviceModel.contains("itel a70") -> {
                CameraPosition(widthCm * 0.5f, -0.35f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.72f)
            }
            deviceModel.contains("itel a") -> {
                CameraPosition(widthCm * 0.5f, -0.3f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.7f)
            }
            deviceModel.contains("itel p55") -> {
                CameraPosition(widthCm * 0.5f, -0.35f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.85f)
            }

            // ============================================================================================
            // 2018 ERA DEVICES (CENTERED CAMERAS)
            // ============================================================================================

            // === SAMSUNG 2018 DEVICES ===
            deviceModel.contains("galaxy s9") -> {
                when {
                    deviceModel.contains("plus") ->
                        CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.95f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.95f)
                }
            }
            deviceModel.contains("galaxy note 9") -> {
                CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.95f)
            }
            deviceModel.contains("galaxy a9") && deviceModel.contains("2018") -> {
                CameraPosition(widthCm * 0.5f, -0.3f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.9f)
            }
            deviceModel.contains("galaxy j") && deviceModel.contains("2018") -> {
                CameraPosition(widthCm * 0.5f, -0.35f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.85f)
            }

            // === IPHONE 2018 DEVICES ===
            deviceModel.contains("iphone xs") || deviceModel.contains("iphone xr") -> {
                when {
                    deviceModel.contains("max") ->
                        CameraPosition(widthCm * 0.5f, -0.45f, 0.22f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.95f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.95f)
                }
            }

            // === GOOGLE PIXEL 2018 ===
            deviceModel.contains("pixel 3") -> {
                when {
                    deviceModel.contains("xl") ->
                        CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.9f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.9f)
                }
            }

            // === ONEPLUS 2018 ===
            deviceModel.contains("oneplus 6") -> {
                when {
                    deviceModel.contains("t") ->
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.92f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.CENTERED, 0.9f)
                }
            }

            // === XIAOMI 2018 ===
            deviceModel.contains("mi 8") -> {
                when {
                    deviceModel.contains("se") ->
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.CENTERED, 0.88f)
                    deviceModel.contains("explorer") ->
                        CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.9f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.85f)
                }
            }
            deviceModel.contains("poco f1") -> {
                CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.88f)
            }
            deviceModel.contains("redmi note 6") -> {
                CameraPosition(widthCm * 0.5f, -0.3f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.82f)
            }

            // === LG 2018 ===
            deviceModel.contains("lg g7") -> {
                CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.85f)
            }
            deviceModel.contains("lg v40") -> {
                CameraPosition(widthCm * 0.5f, -0.45f, 0.22f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.87f)
            }

            // === HUAWEI 2018 ===
            deviceModel.contains("huawei p20") -> {
                when {
                    deviceModel.contains("pro") ->
                        CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.9f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.88f)
                }
            }
            deviceModel.contains("huawei mate 20") -> {
                when {
                    deviceModel.contains("pro") ->
                        CameraPosition(widthCm * 0.5f, -0.45f, 0.22f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.92f)
                    else ->
                        CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.9f)
                }
            }

            // === OPPO/VIVO 2018 ===
            deviceModel.contains("oppo r15") -> {
                CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.8f)
            }
            deviceModel.contains("vivo v9") -> {
                CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.8f)
            }

            // ============================================================================================
            // MODERN DEVICES (2019-2025)
            // ============================================================================================

            // === SAMSUNG GALAXY DEVICES (2024 UPDATES) ===
            deviceModel.contains("galaxy s24") -> {
                when {
                    deviceModel.contains("ultra") ->
                        CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.95f)
                    else ->
                        CameraPosition(widthCm * 0.12f, -0.35f, 0.15f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.95f)
                }
            }
            deviceModel.contains("galaxy s23") -> {
                CameraPosition(widthCm * 0.15f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.95f)
            }
            deviceModel.contains("galaxy fold") || deviceModel.contains("galaxy flip") -> {
                CameraPosition(widthCm * 0.5f, -0.45f, 0.25f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.9f)
            }

            // === GOOGLE PIXEL DEVICES (2024 UPDATES) ===
            deviceModel.contains("pixel 9") -> {
                CameraPosition(widthCm * 0.5f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.CENTERED, 0.95f)
            }
            deviceModel.contains("pixel 8") -> {
                CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.95f)
            }
            deviceModel.contains("pixel fold") -> {
                CameraPosition(widthCm * 0.2f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.TABLET_OFFSET, 0.9f)
            }

            // === IPHONE DEVICES ===
            deviceModel.contains("iphone 16") || deviceModel.contains("iphone 15") -> {
                CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.DYNAMIC_ISLAND, 0.98f)
            }
            deviceModel.contains("iphone 14") || deviceModel.contains("iphone 13") -> {
                CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.95f)
            }

            // === ONEPLUS DEVICES (2024 UPDATES) ===
            deviceModel.contains("oneplus 12") || deviceModel.contains("oneplus 13") -> {
                CameraPosition(widthCm * 0.15f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.9f)
            }

            // === XIAOMI DEVICES (2024 UPDATES) ===
            deviceModel.contains("xiaomi 14") || deviceModel.contains("mi 14") -> {
                CameraPosition(widthCm * 0.5f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.9f)
            }

            // === GENERIC TABLET DETECTION ===
            deviceModel.contains("tab") || deviceModel.contains("tablet") -> {
                when {
                    manufacturer.contains("samsung") -> {
                        CameraPosition(widthCm * 0.2f, -0.5f, 0.3f, DeviceConfig.Companion.CameraType.TABLET_OFFSET, 0.9f)
                    }
                    else -> {
                        CameraPosition(widthCm * 0.25f, -0.4f, 0.25f, DeviceConfig.Companion.CameraType.TABLET_OFFSET, 0.8f)
                    }
                }
            }

            else -> null
        }
    }

    /**
     * NEW: Dedicated Transsion Holdings device detection
     */
    private fun detectTranssionDevice(
        deviceModel: String,
        manufacturer: String,
        widthCm: Float,
    ): CameraPosition? {

        return when {
            // === TECNO BRAND DETECTION ===
            manufacturer.contains("tecno") -> {
                when {
                    // Premium Tecno devices (typically punch-hole center)
                    deviceModel.contains("phantom") || deviceModel.contains("camon 3") -> {
                        CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.85f)
                    }
                    // Mid-range Tecno devices (often punch-hole left)
                    deviceModel.contains("camon 2") || deviceModel.contains("spark 2") -> {
                        CameraPosition(widthCm * 0.15f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.8f)
                    }
                    // Budget Tecno devices (typically centered)
                    deviceModel.contains("spark 1") || deviceModel.contains("pop") -> {
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.75f)
                    }
                    // Generic Tecno fallback
                    else -> {
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.7f)
                    }
                }
            }

            // === INFINIX BRAND DETECTION ===
            manufacturer.contains("infinix") -> {
                when {
                    // Premium Infinix devices (punch-hole center)
                    deviceModel.contains("zero") || deviceModel.contains("note 4") -> {
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.82f)
                    }
                    // Mid-range Infinix devices (punch-hole left)
                    deviceModel.contains("hot 5") || deviceModel.contains("hot 4") || deviceModel.contains("note 3") -> {
                        CameraPosition(widthCm * 0.12f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.8f)
                    }
                    // Budget Infinix devices (centered)
                    deviceModel.contains("smart") || deviceModel.contains("hot 1") || deviceModel.contains("hot 2") -> {
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.75f)
                    }
                    // Generic Infinix fallback
                    else -> {
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.75f)
                    }
                }
            }

            // === ITEL BRAND DETECTION ===
            manufacturer.contains("itel") -> {
                // itel devices are typically budget with centered cameras
                when {
                    deviceModel.contains("s18") || deviceModel.contains("s17") -> {
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.75f)
                    }
                    deviceModel.contains("a70") || deviceModel.contains("a60") -> {
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.72f)
                    }
                    // Generic itel fallback
                    else -> {
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.7f)
                    }
                }
            }

            else -> null
        }
    }

    /**
     * NEW: Dedicated 2018-era device detection with heuristics
     */
    private fun detect2018EraDevice(
        deviceModel: String,
        manufacturer: String,
        widthCm: Float,
        heightCm: Float
    ): CameraPosition? {

        // Heuristics to detect 2018-era devices
        val isLikely2018Device = when {
            // Samsung 2018 models
            deviceModel.contains("sm-g96") -> true  // Galaxy S9 series
            deviceModel.contains("sm-n960") -> true // Galaxy Note 9
            deviceModel.contains("sm-g965") -> true // Galaxy S9+

            // iPhone 2018 models
            deviceModel.contains("iphone10,3") || deviceModel.contains("iphone10,6") -> true // iPhone X
            deviceModel.contains("iphone11,2") || deviceModel.contains("iphone11,6") || deviceModel.contains("iphone11,8") -> true // iPhone XS/XR

            // Google Pixel 2018
            deviceModel.contains("pixel 3") -> true

            // OnePlus 2018
            deviceModel.contains("a6000") -> true // OnePlus 6
            deviceModel.contains("a6010") -> true // OnePlus 6T

            // Xiaomi 2018
            deviceModel.contains("mi 8") || deviceModel.contains("poco f1") -> true

            // LG 2018
            deviceModel.contains("lg-h870") -> true // LG G7

            // Huawei 2018
            deviceModel.contains("ele-") || deviceModel.contains("clt-") -> true // P20 series

            // Build date heuristic (rough approximation for 2018)
            Build.TIME in (1514764800000L..1546300799000L) -> true // 2018 range

            else -> false
        }

        return if (isLikely2018Device) {
            when {
                manufacturer.contains("samsung") -> {
                    CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.8f)
                }
                manufacturer.contains("google") && heightCm / widthCm > 2.0f -> {
                    CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.8f)
                }
                manufacturer.contains("oneplus") -> {
                    CameraPosition(widthCm * 0.5f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.CENTERED, 0.8f)
                }
                manufacturer.contains("xiaomi") -> {
                    CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.78f)
                }
                manufacturer.contains("lg") -> {
                    CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.75f)
                }
                manufacturer.contains("huawei") -> {
                    CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.78f)
                }
                else -> {
                    // Generic 2018 device - most had centered cameras
                    CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.75f)
                }
            }
        } else {
            null
        }
    }

    /**
     * ✅ COMPLETE IMPLEMENTATION: Real camera hardware detection using Camera2 API
     * INCLUDES: FOV Compensation for Wide-Angle Selfie Cameras
     */
    private fun detectFromSystemProperties(
        context: Context,
        widthCm: Float,
    ): CameraPosition {
        try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return CameraPosition(widthCm / 2f, -0.3f, 0.2f, DeviceConfig.Companion.CameraType.UNKNOWN, 0.3f)

            val cameraIdList = cameraManager.cameraIdList

            // Find front-facing camera
            for (cameraId in cameraIdList) {
                val characteristics = cameraManager.getCameraCharacteristics(cameraId)
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)

                // Only process front-facing camera
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {

                    // ========================================================================
                    // 🔭 FOV COMPENSATION LOGIC (The "Wide-Angle Fix")
                    // ========================================================================
                    // We detect the actual focal length to see how "wide" the user's lens is
                    // compared to the model's training tablet (Ref: 3.5mm).
                    val focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)

                    if (focalLengths != null && focalLengths.isNotEmpty()) {
                        // Use the primary focal length (usually index 0)
                        val currentFocalMm = focalLengths[0]

                        // Calculate the compensation ratio.
                        // Example:
                        // - Reference Tablet (Training): 3.5mm (Narrower)
                        // - User Phone (Samsung S24): ~2.6mm (Wider)
                        // - Ratio: 3.5 / 2.6 = ~1.34x
                        // This means we boost the cursor movement by 34% to fill the screen.
                        val rawRatio = DeviceConfig.OriginalDevice.BASELINE_FOCAL_LENGTH_MM / currentFocalMm

                        // Safety Clamp: Prevent extreme values (e.g. ultra-wide 120° cams)
                        // from making the cursor unusable. Range: 0.8x (Zoomed) to 1.8x (Super Wide)
                        DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR = rawRatio.coerceIn(0.8f, 1.8f)

                        Log.d(TAG, "🔭 FOV Compensation: User=${currentFocalMm}mm vs Ref=${DeviceConfig.OriginalDevice.BASELINE_FOCAL_LENGTH_MM}mm -> Factor ${String.format("%.2f", DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR)}")
                    } else {
                        // Fallback Heuristic: If hardware info is hidden, guess based on device type.
                        // Phones generally have wider lenses (factor > 1.0) than tablets.
                        DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR = when(DeviceConfig.CustomDevice.DEVICE_TYPE) {
                            DeviceConfig.Companion.DeviceType.PHONE_SMALL, DeviceConfig.Companion.DeviceType.PHONE_LARGE -> 1.15f // Phones usually ~15% wider than old tablets
                            else -> 1.0f // Tablets usually match the reference
                        }
                        Log.d(TAG, "🔭 FOV Compensation: Hardware info unavailable. Using heuristic factor: ${DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR}")
                    }
                    // ========================================================================

                    // Get camera physical position (if available on Android 10+)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val poseTranslation = characteristics.get(CameraCharacteristics.LENS_POSE_TRANSLATION)

                        if (poseTranslation != null && poseTranslation.size >= 3) {
                            // Camera physical position detected!
                            val xPos = poseTranslation[0] * 100f // Convert to cm
                            val yPos = poseTranslation[1] * 100f
                            val depth = poseTranslation[2] * 100f

                            Log.d(TAG, "✅ Hardware camera position detected: ($xPos, $yPos, $depth)")

                            // Determine camera type based on position
                            val cameraType = determineCameraTypeFromPosition(xPos, widthCm)

                            return CameraPosition(
                                xPos = if (xPos > 0) xPos else widthCm / 2f,
                                yPos = if (yPos > 0) yPos else -0.3f,
                                depth = if (depth > 0) depth else 0.2f,
                                cameraType = cameraType,
                                confidence = 0.95f // High confidence from hardware detection
                            )
                        }
                    }

                    // Fallback: Estimate based on sensor orientation
                    val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0

                    Log.d(TAG, "Front camera sensor orientation: $sensorOrientation°")

                    // Estimate camera type based on sensor array size and orientation
                    val sensorSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)

                    if (sensorSize != null) {
                        Log.d(TAG, "Camera sensor size: ${sensorSize.width}x${sensorSize.height} mm")

                        // Smaller sensors often indicate punch-hole cameras
                        val isProbablyPunchHole = sensorSize.width < 5.0f || sensorSize.height < 5.0f

                        val estimatedType = if (isProbablyPunchHole) {
                            DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER
                        } else {
                            DeviceConfig.Companion.CameraType.CENTERED
                        }

                        return CameraPosition(
                            xPos = widthCm / 2f,
                            yPos = -0.35f,
                            depth = 0.2f,
                            cameraType = estimatedType,
                            confidence = 0.6f
                        )
                    }

                    // Minimal fallback
                    return CameraPosition(
                        xPos = widthCm / 2f,
                        yPos = -0.3f,
                        depth = 0.2f,
                        cameraType = DeviceConfig.Companion.CameraType.CENTERED,
                        confidence = 0.5f
                    )
                }
            }

        } catch (e: Exception) {
            Log.w(TAG, "System camera detection failed: ${e.message}")
        }

        return CameraPosition(widthCm / 2f, -0.3f, 0.2f, DeviceConfig.Companion.CameraType.UNKNOWN, 0.3f)
    }

    /**
     * Helper: Determine camera type from X position
     */
    private fun determineCameraTypeFromPosition(xPos: Float, widthCm: Float): DeviceConfig.Companion.CameraType {
        val centerX = widthCm / 2f
        val tolerance = widthCm * 0.15f // 15% tolerance

        return when {
            abs(xPos - centerX) < tolerance -> DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER
            xPos < centerX - tolerance -> DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT
            xPos > centerX + tolerance -> DeviceConfig.Companion.CameraType.PUNCH_HOLE_RIGHT
            else -> DeviceConfig.Companion.CameraType.CENTERED
        }
    }

    /**
     * ENHANCED: Improved device characteristic estimation with Transsion and 2018 support
     */
    private fun estimateFromDeviceCharacteristics(
        context: Context,
        widthCm: Float,
        heightCm: Float,
        deviceType: DeviceConfig.Companion.DeviceType
    ): CameraPosition {
        val aspectRatio = heightCm / widthCm
        val manufacturer = Build.MANUFACTURER.lowercase()

        // Detect likely 2018-era or budget devices
        val isLikely2018Device = Build.TIME < 1577836799000L // Before 2020
        val isLikelyBudgetDevice = isLowEndDevice(context)

        return when (deviceType) {
            DeviceConfig.Companion.DeviceType.FOLDABLE -> {
                CameraPosition(widthCm * 0.5f, -0.4f, 0.25f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.7f)
            }
            DeviceConfig.Companion.DeviceType.PHONE_SMALL -> {
                when {
                    isLikely2018Device -> {
                        // Small phones in 2018 typically had centered cameras
                        CameraPosition(widthCm * 0.5f, -0.25f, 0.15f, DeviceConfig.Companion.CameraType.CENTERED, 0.65f)
                    }
                    isLikelyBudgetDevice -> {
                        // Budget phones often have centered cameras
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.6f)
                    }
                    else -> {
                        CameraPosition(widthCm / 2f, -0.25f, 0.15f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.6f)
                    }
                }
            }
            DeviceConfig.Companion.DeviceType.PHONE_LARGE -> {
                when {
                    isLikely2018Device -> {
                        // 2018 large phones: centered or notch
                        if (aspectRatio > 2.0f) {
                            CameraPosition(widthCm * 0.5f, -0.4f, 0.2f, DeviceConfig.Companion.CameraType.NOTCH_CENTERED, 0.7f)
                        } else {
                            CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.68f)
                        }
                    }
                    manufacturer.contains("transsion") || manufacturer.contains("tecno") ||
                            manufacturer.contains("infinix") || manufacturer.contains("itel") -> {
                        // Transsion devices estimation
                        when {
                            isLikelyBudgetDevice -> {
                                CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.65f)
                            }
                            else -> {
                                CameraPosition(widthCm * 0.15f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.7f)
                            }
                        }
                    }
                    aspectRatio > 2.0f -> {
                        // Modern tall phones - likely punch-hole
                        when {
                            manufacturer.contains("samsung") -> {
                                CameraPosition(widthCm * 0.15f, -0.3f, 0.15f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_LEFT, 0.75f)
                            }
                            else -> {
                                CameraPosition(widthCm * 0.5f, -0.35f, 0.2f, DeviceConfig.Companion.CameraType.PUNCH_HOLE_CENTER, 0.65f)
                            }
                        }
                    }
                    else -> {
                        CameraPosition(widthCm / 2f, -0.35f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.6f)
                    }
                }
            }
            DeviceConfig.Companion.DeviceType.TABLET_SMALL -> {
                CameraPosition(widthCm * 0.3f, -0.4f, 0.25f, DeviceConfig.Companion.CameraType.TABLET_OFFSET, 0.7f)
            }
            DeviceConfig.Companion.DeviceType.TABLET_LARGE -> {
                CameraPosition(widthCm * 0.2f, -0.5f, 0.3f, DeviceConfig.Companion.CameraType.TABLET_OFFSET, 0.75f)
            }
            DeviceConfig.Companion.DeviceType.UNKNOWN -> {
                when {
                    isLikely2018Device -> {
                        // Most 2018 devices had centered cameras
                        CameraPosition(widthCm * 0.5f, -0.35f, 0.18f, DeviceConfig.Companion.CameraType.CENTERED, 0.5f)
                    }
                    isLikelyBudgetDevice -> {
                        // Budget devices often have centered cameras
                        CameraPosition(widthCm * 0.5f, -0.3f, 0.2f, DeviceConfig.Companion.CameraType.CENTERED, 0.5f)
                    }
                    else -> {
                        CameraPosition(widthCm / 2f, -0.3f, 0.2f, DeviceConfig.Companion.CameraType.UNKNOWN, 0.4f)
                    }
                }
            }
        }
    }

    private fun isLowEndDevice(context: Context): Boolean {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)

        val totalMemoryGB = memoryInfo.totalMem / (1024 * 1024 * 1024)
        return totalMemoryGB < 4
    }
}

internal object CornerReachWarp {
    private const val SIDE_EDGE_WARP_START = 0.58f
    private const val SIDE_EDGE_X_BOOST = 0.16f
    private const val SIDE_EDGE_CAMERA_SHEAR = 0.08f
    private const val TOP_EDGE_WARP_START = 0.18f
    private const val TOP_EDGE_X_SYMMETRIC_BOOST = 0.40f
    private const val TOP_EDGE_CAMERA_SHEAR = 0.14f
    private const val BOTTOM_EDGE_WARP_START = 0.22f
    private const val BOTTOM_EDGE_X_BOOST_START = 0.42f
    private const val BOTTOM_EDGE_X_SIDE_EXTRA_BOOST = 0.08f
    private const val BOTTOM_EDGE_CENTER_Y_BOOST = 0.26f
    private const val BOTTOM_EDGE_SIDE_Y_BOOST = 0.12f
    private const val RIGHT_MID_ASSIST_START_X = 0.24f
    private const val RIGHT_MID_ASSIST_END_X = 0.78f
    private const val RIGHT_MID_ASSIST_Y_FADE_START = 0.42f
    private const val RIGHT_MID_ASSIST_Y_FADE_END = 0.78f
    private const val RIGHT_MID_ASSIST_MAX_BOOST = 0.14f

    fun apply(normX: Float, normY: Float, cameraXRatio: Float): Pair<Float, Float> {
        val clampedX = normX.coerceIn(-1.5f, 1.5f)
        val clampedY = normY.coerceIn(-1.5f, 1.5f)

        var warpedX = clampedX
        var warpedY = clampedY

        val rightMidProgress = normalize(clampedX, RIGHT_MID_ASSIST_START_X, RIGHT_MID_ASSIST_END_X)
        if (rightMidProgress > 0f) {
            val verticalMidWeight = 1f - normalize(abs(clampedY), RIGHT_MID_ASSIST_Y_FADE_START, RIGHT_MID_ASSIST_Y_FADE_END)
            val boost = RIGHT_MID_ASSIST_MAX_BOOST * rightMidProgress * verticalMidWeight
            warpedX += boost
        }

        val sideEdgeProgress = normalize(abs(clampedX).coerceAtLeast(0f), SIDE_EDGE_WARP_START, 1f)
        if (sideEdgeProgress > 0f) {
            val horizontalExcursion = abs(clampedX).coerceIn(0f, 1f)
            val stretchMultiplier = 1f + (SIDE_EDGE_X_BOOST * sideEdgeProgress * horizontalExcursion)
            warpedX *= stretchMultiplier

            val centeredCameraRatio = (cameraXRatio - 0.5f).coerceIn(-0.5f, 0.5f)
            warpedX -= centeredCameraRatio * SIDE_EDGE_CAMERA_SHEAR * sideEdgeProgress
        }

        val topEdgeProgress = normalize((-clampedY).coerceAtLeast(0f), TOP_EDGE_WARP_START, 1f)
        if (topEdgeProgress > 0f) {
            val horizontalExcursion = abs(warpedX).coerceIn(0f, 1f)
            val stretchMultiplier = 1f + (TOP_EDGE_X_SYMMETRIC_BOOST * topEdgeProgress * horizontalExcursion)

            warpedX *= stretchMultiplier

            val centeredCameraRatio = (cameraXRatio - 0.5f).coerceIn(-0.5f, 0.5f)
            warpedX -= centeredCameraRatio * TOP_EDGE_CAMERA_SHEAR * topEdgeProgress
        }

        val bottomEdgeProgress = normalize(clampedY.coerceAtLeast(0f), BOTTOM_EDGE_WARP_START, 1f)
        if (bottomEdgeProgress > 0f) {
            val horizontalExcursion = abs(clampedX).coerceIn(0f, 1f)
            val horizontalSideProgress = normalize(horizontalExcursion, BOTTOM_EDGE_X_BOOST_START, 1f)
            val horizontalStretchMultiplier = 1f +
                (BOTTOM_EDGE_X_SIDE_EXTRA_BOOST * bottomEdgeProgress * horizontalSideProgress * horizontalExcursion)
            warpedX *= horizontalStretchMultiplier

            val horizontalCenterWeight = 1f - abs(clampedX).coerceIn(0f, 1f)
            val bottomBoost = lerp(
                start = BOTTOM_EDGE_SIDE_Y_BOOST,
                end = BOTTOM_EDGE_CENTER_Y_BOOST,
                progress = horizontalCenterWeight
            )
            val verticalExcursion = clampedY.coerceIn(0f, 1f)
            val stretchMultiplier = 1f + (bottomBoost * bottomEdgeProgress * verticalExcursion)
            warpedY = clampedY * stretchMultiplier
        }

        return Pair(
            warpedX.coerceIn(-1.5f, 1.5f),
            warpedY.coerceIn(-1.5f, 1.5f)
        )
    }

    private fun normalize(value: Float, start: Float, end: Float): Float {
        if (value <= start) return 0f
        if (end <= start) return 1f
        return ((value - start) / (end - start)).coerceIn(0f, 1f)
    }

    private fun lerp(start: Float, end: Float, progress: Float): Float {
        return start + ((end - start) * progress.coerceIn(0f, 1f))
    }
}
