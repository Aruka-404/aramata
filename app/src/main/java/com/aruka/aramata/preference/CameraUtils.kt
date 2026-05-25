package com.aruka.aramata.preference

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.util.Log
import com.aruka.aramata.normalizer.DeviceConfig
import com.aruka.aramata.core.FaceDetectionCore
import com.aruka.aramata.normalizer.HardwareAnalyzer
import kotlin.math.*

object AutoZoomConfig {
    private const val TAG = "AutoZoomConfig"

    // === ZOOM PARAMETERS ===
    // TARGET: 82% target forces 2.3x zoom at 100cm distance.
    var TARGET_FACE_COVERAGE_PERCENTAGE: Float = 80f

    // THRESHOLDS:
    // 1.1f allows zooming OUT if you get closer than 60cm.
    var ZOOM_IN_THRESHOLD_FACTOR: Float = 0.88f
    var ZOOM_OUT_THRESHOLD_FACTOR: Float = 1.05f

    // === TIMING & SPEED ===
    var MIN_ZOOM_ADJUSTMENT_DELAY_MS: Long = 100L

    // SPEED: 1.2f for "Cinematic" slow feel.
    var MAX_ZOOM_CHANGE_PER_SECOND: Float = 1.2f

    // THRESHOLD: 0.05f for smooth micro-adjustments.
    var MIN_ZOOM_CHANGE_THRESHOLD: Float = 0.05f

    // === STABILITY ===
    var MIN_CONFIDENT_DETECTIONS: Int = 2

    // SMOOTHING: 0.15f (Heavy smoothing/Steadicam feel).
    var ZOOM_ADJUSTMENT_SMOOTHING: Float = 0.15f

    var MIN_ZOOM_LEVEL: Float = 1.0f

    // === SHARPENING ===
    var ENABLE_DIGITAL_SHARPENING: Boolean = true
    var SHARPENING_THRESHOLD: Int = 10

    // === TEMPORAL SMOOTHING ===
    var TEMPORAL_SMOOTHING_ALPHA: Float = 0.4f
    var ENABLE_TEMPORAL_SMOOTHING: Boolean = true

    // === MOTION PREDICTION ===
    var MOTION_FREEZE_THRESHOLD: Float = 100f
    var MOTION_VELOCITY_SMOOTHING: Float = 0.7f
    var ENABLE_MOTION_PREDICTION: Boolean = true

    // === FACE HISTORY ===
    var FACE_DISTANCE_HISTORY_SIZE: Int = 10
    var FACE_DISTANCE_EMA_ALPHA: Float = 0.3f
    var MIN_STABLE_DISTANCE_FRAMES: Int = 3
    var DISTANCE_STABILITY_THRESHOLD: Float = 0.12f

    var ENABLE_AUTO_ZOOM: Boolean
        get() = PreferenceUtils.FeatureFlags.AUTO_ZOOM_ENABLED
        set(value) { PreferenceUtils.FeatureFlags.AUTO_ZOOM_ENABLED = value }

    val targetFaceCoverage: Float
        get() = TARGET_FACE_COVERAGE_PERCENTAGE / 100f

    fun resetToOptimalSettings() {
        // === CINEMATIC ZOOM SETTINGS ===
        TARGET_FACE_COVERAGE_PERCENTAGE = 82f
        ZOOM_ADJUSTMENT_SMOOTHING = 0.15f
        MAX_ZOOM_CHANGE_PER_SECOND = 1.2f
        MIN_ZOOM_ADJUSTMENT_DELAY_MS = 100L
        ENABLE_DIGITAL_SHARPENING = true
    }
}

// ================================================================================================
// NEW: SHADOW BALANCER (PER-EYE BRIGHTNESS CORRECTION)
// Handles "Window Light" and "Brow Ridge" shadows
// ================================================================================================

object ShadowBalancer {
    private const val TAG = "ShadowBalancer"
    private const val SHADOW_THRESHOLD_RATIO = 0.65f // Eye is shadow if < 65% brightness of cheek
    private const val MIN_GAMMA = 0.40f // Max boost limit
    private const val DEFAULT_GAMMA = 1.0f

    data class ShadowResult(
        val leftGamma: Float,
        val rightGamma: Float,
        val isLeftShadowed: Boolean,
        val isRightShadowed: Boolean,
        val debugInfo: String
    )

    fun analyze(
        bitmap: Bitmap?,
        face: FaceDetectionCore.DetectedFace?
    ): ShadowResult {
        if (bitmap == null || face == null) {
            return ShadowResult(1f, 1f, false, false, "No Data")
        }

        // 1. Get Geometry (Eye Boxes)
        // We use bounding box heuristic. If contours are available, we could be more precise,
        // but rect logic is robust enough for lighting checks.
        val leftEyeRect = getEyeRect(face, FaceDetectionCore.ContourType.LEFT_EYE)
        val rightEyeRect = getEyeRect(face, FaceDetectionCore.ContourType.RIGHT_EYE)

        // 2. Get Geometry (Cheek Boxes - Just below eyes)
        val leftCheekRect = getCheekRect(leftEyeRect)
        val rightCheekRect = getCheekRect(rightEyeRect)

        // 3. Measure Brightness (Sampling)
        val bLeftEye = CameraConfigOptimized.calculateAverageBrightness(bitmap, leftEyeRect)
        val bLeftCheek = CameraConfigOptimized.calculateAverageBrightness(bitmap, leftCheekRect).coerceAtLeast(1) // Avoid div/0

        val bRightEye = CameraConfigOptimized.calculateAverageBrightness(bitmap, rightEyeRect)
        val bRightCheek = CameraConfigOptimized.calculateAverageBrightness(bitmap, rightCheekRect).coerceAtLeast(1)

        // 4. Calculate Ratios (Eye / Cheek)
        // e.g. Eye(40) / Cheek(100) = 0.4 (Shadowed!)
        // e.g. Eye(90) / Cheek(100) = 0.9 (Normal)
        val leftRatio = bLeftEye.toFloat() / bLeftCheek.toFloat()
        val rightRatio = bRightEye.toFloat() / bRightCheek.toFloat()

        // 5. Determine Correction (Dynamic Gamma)
        val (leftGamma, leftShadowed) = calculateDynamicGamma(leftRatio)
        val (rightGamma, rightShadowed) = calculateDynamicGamma(rightRatio)

        val debug = "L:${bLeftEye}/${bLeftCheek}(${String.format("%.2f", leftGamma)}) R:${bRightEye}/${bRightCheek}(${String.format("%.2f", rightGamma)})"

        return ShadowResult(
            leftGamma = leftGamma,
            rightGamma = rightGamma,
            isLeftShadowed = leftShadowed,
            isRightShadowed = rightShadowed,
            debugInfo = debug
        )
    }

    /**
     * Maps the brightness ratio to a Gamma correction curve.
     * Lower Ratio (Darker eye) -> Lower Gamma (Stronger Boost)
     */
    private fun calculateDynamicGamma(ratio: Float): Pair<Float, Boolean> {
        if (ratio >= SHADOW_THRESHOLD_RATIO) {
            return Pair(DEFAULT_GAMMA, false)
        }

        // Linear interpolation for smooth transition
        // Ratio 0.3 -> Gamma 0.4 (Max Boost)
        // Ratio 0.65 -> Gamma 1.0 (No Boost)
        val t = (ratio - 0.3f) / (SHADOW_THRESHOLD_RATIO - 0.3f)
        val clampedT = t.coerceIn(0f, 1f)

        // Lerp: Gamma = 0.4 + (1.0 - 0.4) * t
        val gamma = MIN_GAMMA + (DEFAULT_GAMMA - MIN_GAMMA) * clampedT
        return Pair(gamma, true)
    }

    /**
     * Heuristic to get a valid Eye Rect from contours or landmarks
     */
    private fun getEyeRect(face: FaceDetectionCore.DetectedFace, type: FaceDetectionCore.ContourType): Rect {
        // Try contours first for precision
        val contour = FaceDetectionCore.getContour(face, type)
        if (contour != null && contour.isNotEmpty()) {
            var minX = Float.MAX_VALUE; var maxX = Float.MIN_VALUE
            var minY = Float.MAX_VALUE; var maxY = Float.MIN_VALUE
            contour.forEach { p ->
                minX = min(minX, p.x)
                maxX = max(maxX, p.x)
                minY = min(minY, p.y)
                maxY = max(maxY, p.y)
            }
            return Rect(minX.toInt(), minY.toInt(), maxX.toInt(), maxY.toInt())
        }

        // Fallback: Estimate from face box (Rough fallback)
        val faceRect = face.boundingBox.toRect()
        val w = faceRect.width()
        val h = faceRect.height()
        return if (type == FaceDetectionCore.ContourType.LEFT_EYE) {
            // Left eye is on the User's left (Image Right)
            Rect(faceRect.left + (w * 0.55).toInt(), faceRect.top + (h * 0.25).toInt(), faceRect.right - (w * 0.1).toInt(), faceRect.top + (h * 0.45).toInt())
        } else {
            Rect(faceRect.left + (w * 0.1).toInt(), faceRect.top + (h * 0.25).toInt(), faceRect.left + (w * 0.45).toInt(), faceRect.top + (h * 0.45).toInt())
        }
    }

    /**
     * Gets the cheek area immediately below the eye
     */
    private fun getCheekRect(eyeRect: Rect): Rect {
        val height = eyeRect.height()
        // Cheek is roughly the same size as eye, positioned below it
        // We add a small gap (0.2h) to avoid the lower eyelid/lashes
        val top = eyeRect.bottom + (height * 0.2).toInt()
        val bottom = top + height
        return Rect(eyeRect.left, top, eyeRect.right, bottom)
    }
}

object CameraConfigOptimized {
    var MAX_CAMERA_RETRIES = 3
    var CAMERA_RETRY_DELAY_MS = 500L

    /**
     * Calculates average brightness (0-255) of a specific region.
     * Uses a stride of 8 to minimize CPU usage.
     */
    fun calculateAverageBrightness(bitmap: Bitmap?, rect: Rect): Int {
        if (bitmap == null || bitmap.isRecycled) return 0

        // Safety Clamps to prevent crashes if face is partially off-screen
        val left = rect.left.coerceIn(0, bitmap.width - 1)
        val top = rect.top.coerceIn(0, bitmap.height - 1)
        val right = rect.right.coerceIn(left + 1, bitmap.width)
        val bottom = rect.bottom.coerceIn(top + 1, bitmap.height)

        if (right <= left || bottom <= top) return 0

        var totalBrightness: Long = 0
        var pixelCount = 0
        val stride = 8 // Skip pixels for performance

        for (x in left until right step stride) {
            for (y in top until bottom step stride) {
                val pixel = bitmap.getPixel(x, y)
                // Extract Green channel as a cheap approximation of Luminance
                // (Green is the largest component of human perceived brightness)
                val brightness = (pixel shr 8) and 0xFF
                totalBrightness += brightness
                pixelCount++
            }
        }

        return if (pixelCount > 0) (totalBrightness / pixelCount).toInt() else 0
    }
}

class FaceAwareLumaStabilizer {
    private data class EyeSamplingResult(
        val eyeRect: Rect,
        val cheekRect: Rect,
        val eyeLuma: Int,
        val cheekLuma: Int
    )

    data class DebugInfo(
        val globalLuma: Int = 0,
        val faceLuma: Int = 0,
        val eyeLuma: Int = 0,
        val cheekLuma: Int = 0,
        val globalGain: Float = 1f,
        val globalOffset: Float = 0f,
        val eyeLift: Int = 0,
        val faceAgeMs: Long = Long.MAX_VALUE,
        val faceApplied: Boolean = false
    ) {
        fun asDebugString(): String {
            val ageText = if (faceAgeMs == Long.MAX_VALUE) "NA" else "${faceAgeMs}ms"
            val mode = if (faceApplied) "Face" else "Global"
            return "Pre-ML Light G:$globalLuma F:$faceLuma E:$eyeLuma C:$cheekLuma Gain:${String.format("%.2f", globalGain)} Off:${globalOffset.roundToInt()} Lift:$eyeLift Age:$ageText Mode:$mode"
        }
    }

    companion object {
        private const val TARGET_GLOBAL_LUMA = 86f
        private const val TARGET_FACE_LUMA = 104f
        private const val MAX_GLOBAL_GAIN = 1.45f
        private const val MAX_GLOBAL_OFFSET = 18f
        private const val MAX_LOCAL_EYE_LIFT = 34
        private const val BACKLIGHT_DELTA = 18
        private const val SHADOW_DELTA = 12
        private const val GLOBAL_EYE_DELTA = 28
        private const val MAX_FACE_STALENESS_MS = 450L
        private const val GAIN_SMOOTHING = 0.22f
        private const val OFFSET_SMOOTHING = 0.22f
        private const val LIFT_SMOOTHING = 0.25f
    }

    private var smoothedGlobalGain = 1f
    private var smoothedGlobalOffset = 0f
    private var smoothedEyeLift = 0f
    private var lastDebugInfo = DebugInfo()

    fun stabilize(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        analysisRotation: Int,
        primaryFace: FaceDetectionCore.DetectedFace?,
        faceAgeMs: Long
    ): DebugInfo {
        if (yPlane.isEmpty() || width <= 0 || height <= 0) {
            lastDebugInfo = DebugInfo()
            return lastDebugInfo
        }

        val globalLuma = sampleRegionMean(
            yPlane = yPlane,
            width = width,
            height = height,
            rect = Rect(0, 0, width, height),
            step = 8
        )

        var faceLuma = 0
        var eyeLuma = 0
        var cheekLuma = 0
        var targetGain = 1f
        var targetOffset = 0f
        var targetEyeLift = 0f
        var faceApplied = false
        var eyeLiftRect: Rect? = null

        val sensorFaceRect = if (primaryFace != null && faceAgeMs <= MAX_FACE_STALENESS_MS) {
            mapAnalysisRectToSensorRect(
                analysisRect = primaryFace.boundingBox.toRect(),
                rawWidth = width,
                rawHeight = height,
                rotationDegrees = analysisRotation
            )
        } else {
            null
        }

        if (sensorFaceRect != null && sensorFaceRect.width() > 4 && sensorFaceRect.height() > 4) {
            val faceCoreRect = buildRelativeRect(sensorFaceRect, 0.16f, 0.12f, 0.84f, 0.88f)
            val fallbackEyeBandRect = buildRelativeRect(sensorFaceRect, 0.16f, 0.18f, 0.84f, 0.55f)
            val fallbackCheekBandRect = buildRelativeRect(sensorFaceRect, 0.20f, 0.48f, 0.80f, 0.82f)

            faceLuma = sampleRegionMean(yPlane, width, height, faceCoreRect, 4)

            val eyeSamples = listOfNotNull(
                buildEyeSamplingResult(
                    face = primaryFace,
                    type = FaceDetectionCore.ContourType.LEFT_EYE,
                    rawWidth = width,
                    rawHeight = height,
                    rotationDegrees = analysisRotation,
                    sensorFaceRect = sensorFaceRect,
                    yPlane = yPlane
                ),
                buildEyeSamplingResult(
                    face = primaryFace,
                    type = FaceDetectionCore.ContourType.RIGHT_EYE,
                    rawWidth = width,
                    rawHeight = height,
                    rotationDegrees = analysisRotation,
                    sensorFaceRect = sensorFaceRect,
                    yPlane = yPlane
                )
            )

            if (eyeSamples.isNotEmpty()) {
                eyeLuma = eyeSamples.map { it.eyeLuma }.average().roundToInt()
                cheekLuma = eyeSamples.map { it.cheekLuma }.average().roundToInt()
                eyeLiftRect = unionRects(eyeSamples.map { it.eyeRect })
            } else {
                eyeLuma = sampleRegionMean(yPlane, width, height, fallbackEyeBandRect, 4)
                cheekLuma = sampleRegionMean(yPlane, width, height, fallbackCheekBandRect, 4)
                eyeLiftRect = fallbackEyeBandRect
            }

            faceApplied = faceLuma > 0

            if (faceLuma > 0) {
                if (faceLuma < TARGET_FACE_LUMA) {
                    targetGain = max(targetGain, TARGET_FACE_LUMA / faceLuma.toFloat())
                    targetOffset = max(
                        targetOffset,
                        ((TARGET_FACE_LUMA - faceLuma) * 0.22f).coerceIn(0f, MAX_GLOBAL_OFFSET)
                    )
                }

                if (globalLuma > faceLuma + BACKLIGHT_DELTA) {
                    targetGain = max(targetGain, 1f + ((globalLuma - faceLuma) / 120f))
                }

                if (eyeLuma > 0 && cheekLuma > eyeLuma + SHADOW_DELTA) {
                    targetEyeLift = max(
                        targetEyeLift,
                        ((cheekLuma - eyeLuma) * 0.70f).coerceIn(0f, MAX_LOCAL_EYE_LIFT.toFloat())
                    )
                }

                if (eyeLuma > 0 && globalLuma > eyeLuma + GLOBAL_EYE_DELTA) {
                    targetEyeLift = max(
                        targetEyeLift,
                        ((globalLuma - eyeLuma) * 0.42f).coerceIn(0f, MAX_LOCAL_EYE_LIFT.toFloat())
                    )
                }
            }
        }

        if (!faceApplied && globalLuma > 0 && globalLuma < TARGET_GLOBAL_LUMA) {
            targetGain = max(targetGain, TARGET_GLOBAL_LUMA / globalLuma.toFloat())
            targetOffset = max(
                targetOffset,
                ((TARGET_GLOBAL_LUMA - globalLuma) * 0.18f).coerceIn(0f, MAX_GLOBAL_OFFSET)
            )
        }

        targetGain = targetGain.coerceIn(1f, MAX_GLOBAL_GAIN)
        targetOffset = targetOffset.coerceIn(0f, MAX_GLOBAL_OFFSET)
        targetEyeLift = targetEyeLift.coerceIn(0f, MAX_LOCAL_EYE_LIFT.toFloat())

        smoothedGlobalGain += (targetGain - smoothedGlobalGain) * GAIN_SMOOTHING
        smoothedGlobalOffset += (targetOffset - smoothedGlobalOffset) * OFFSET_SMOOTHING
        smoothedEyeLift += (targetEyeLift - smoothedEyeLift) * LIFT_SMOOTHING

        if (smoothedGlobalGain > 1.02f || smoothedGlobalOffset > 1f) {
            applyGlobalToneMap(yPlane, smoothedGlobalGain, smoothedGlobalOffset)
        }

        if (eyeLiftRect != null && smoothedEyeLift >= 2f) {
            applyLocalLift(
                yPlane = yPlane,
                width = width,
                height = height,
                rect = eyeLiftRect,
                lift = smoothedEyeLift.roundToInt()
            )
        }

        lastDebugInfo = DebugInfo(
            globalLuma = globalLuma,
            faceLuma = faceLuma,
            eyeLuma = eyeLuma,
            cheekLuma = cheekLuma,
            globalGain = smoothedGlobalGain,
            globalOffset = smoothedGlobalOffset,
            eyeLift = smoothedEyeLift.roundToInt(),
            faceAgeMs = if (faceApplied) faceAgeMs else Long.MAX_VALUE,
            faceApplied = faceApplied
        )
        return lastDebugInfo
    }

    fun getDebugInfo(): String = lastDebugInfo.asDebugString()

    fun reset() {
        smoothedGlobalGain = 1f
        smoothedGlobalOffset = 0f
        smoothedEyeLift = 0f
        lastDebugInfo = DebugInfo()
    }

    private fun sampleRegionMean(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        rect: Rect,
        step: Int
    ): Int {
        val clamped = Rect(
            rect.left.coerceIn(0, width - 1),
            rect.top.coerceIn(0, height - 1),
            rect.right.coerceIn(1, width),
            rect.bottom.coerceIn(1, height)
        )

        if (clamped.width() <= 0 || clamped.height() <= 0) return 0

        var total = 0L
        var count = 0
        for (y in clamped.top until clamped.bottom step step) {
            val rowOffset = y * width
            for (x in clamped.left until clamped.right step step) {
                total += yPlane[rowOffset + x].toInt() and 0xFF
                count++
            }
        }

        return if (count > 0) (total / count).toInt() else 0
    }

    private fun applyGlobalToneMap(
        yPlane: ByteArray,
        gain: Float,
        offset: Float
    ) {
        val lut = IntArray(256)
        for (i in 0 until 256) {
            var adjusted = (i * gain) + offset
            if (adjusted > 200f) {
                adjusted = 200f + ((adjusted - 200f) * 0.55f)
            }
            lut[i] = adjusted.roundToInt().coerceIn(0, 255)
        }

        for (index in yPlane.indices) {
            yPlane[index] = lut[yPlane[index].toInt() and 0xFF].toByte()
        }
    }

    private fun applyLocalLift(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        rect: Rect,
        lift: Int
    ) {
        if (lift <= 0) return

        val clamped = Rect(
            rect.left.coerceIn(0, width - 1),
            rect.top.coerceIn(0, height - 1),
            rect.right.coerceIn(1, width),
            rect.bottom.coerceIn(1, height)
        )

        if (clamped.width() <= 0 || clamped.height() <= 0) return

        val centerY = clamped.exactCenterY()
        val halfHeight = max(1f, clamped.height() / 2f)

        for (y in clamped.top until clamped.bottom) {
            val rowOffset = y * width
            val verticalWeight = (1f - ((abs(y - centerY) / halfHeight) * 0.35f)).coerceIn(0.65f, 1f)
            val rowLift = (lift * verticalWeight).roundToInt()

            for (x in clamped.left until clamped.right) {
                val index = rowOffset + x
                val current = yPlane[index].toInt() and 0xFF
                yPlane[index] = (current + rowLift).coerceIn(0, 235).toByte()
            }
        }
    }

    private fun buildEyeSamplingResult(
        face: FaceDetectionCore.DetectedFace?,
        type: FaceDetectionCore.ContourType,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int,
        sensorFaceRect: Rect,
        yPlane: ByteArray
    ): EyeSamplingResult? {
        if (face == null) return null

        val contour = FaceDetectionCore.getContour(face, type)
        if (contour.isNullOrEmpty()) return null

        val eyeRect = buildContourEyeRect(
            contour = contour,
            rawWidth = rawWidth,
            rawHeight = rawHeight,
            rotationDegrees = rotationDegrees,
            sensorFaceRect = sensorFaceRect
        ) ?: return null

        val cheekRect = buildCheekRectFromEyeRect(eyeRect, sensorFaceRect)
        val eyeLuma = sampleRegionMean(yPlane, rawWidth, rawHeight, eyeRect, 2)
        val cheekLuma = sampleRegionMean(yPlane, rawWidth, rawHeight, cheekRect, 2)

        return EyeSamplingResult(
            eyeRect = eyeRect,
            cheekRect = cheekRect,
            eyeLuma = eyeLuma,
            cheekLuma = cheekLuma
        )
    }

    private fun buildContourEyeRect(
        contour: List<FaceDetectionCore.Point2D>,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int,
        sensorFaceRect: Rect
    ): Rect? {
        if (contour.isEmpty()) return null

        var minX = rawWidth - 1
        var minY = rawHeight - 1
        var maxX = 0
        var maxY = 0

        contour.forEach { point ->
            val sensorPoint = mapAnalysisPointToSensor(
                x = point.x,
                y = point.y,
                rawWidth = rawWidth,
                rawHeight = rawHeight,
                rotationDegrees = rotationDegrees
            )
            val x = sensorPoint.x.roundToInt().coerceIn(0, rawWidth - 1)
            val y = sensorPoint.y.roundToInt().coerceIn(0, rawHeight - 1)
            minX = min(minX, x)
            minY = min(minY, y)
            maxX = max(maxX, x)
            maxY = max(maxY, y)
        }

        if (maxX <= minX || maxY <= minY) return null

        val contourWidth = (maxX - minX).toFloat()
        val contourHeight = (maxY - minY).toFloat()
        val padX = max(contourWidth * 0.35f, sensorFaceRect.width() * 0.025f).roundToInt()
        val padY = max(contourHeight * 0.95f, sensorFaceRect.height() * 0.035f).roundToInt()

        return Rect(
            (minX - padX).coerceAtLeast(sensorFaceRect.left).coerceAtLeast(0),
            (minY - padY).coerceAtLeast(sensorFaceRect.top).coerceAtLeast(0),
            (maxX + padX + 1).coerceAtMost(sensorFaceRect.right).coerceAtMost(rawWidth),
            (maxY + padY + 1).coerceAtMost(sensorFaceRect.bottom).coerceAtMost(rawHeight)
        )
    }

    private fun buildCheekRectFromEyeRect(eyeRect: Rect, sensorFaceRect: Rect): Rect {
        val cheekTop = (eyeRect.bottom + (eyeRect.height() * 0.18f)).roundToInt()
        val cheekBottom = (cheekTop + max(eyeRect.height() * 0.95f, sensorFaceRect.height() * 0.10f)).roundToInt()
        val horizontalInset = (eyeRect.width() * 0.05f).roundToInt()

        return Rect(
            (eyeRect.left + horizontalInset).coerceAtLeast(sensorFaceRect.left),
            cheekTop.coerceAtMost(sensorFaceRect.bottom - 1).coerceAtLeast(sensorFaceRect.top),
            (eyeRect.right - horizontalInset).coerceAtMost(sensorFaceRect.right).coerceAtLeast(sensorFaceRect.left + 1),
            cheekBottom.coerceAtMost(sensorFaceRect.bottom).coerceAtLeast(sensorFaceRect.top + 1)
        )
    }

    private fun unionRects(rects: List<Rect>): Rect? {
        if (rects.isEmpty()) return null
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE

        rects.forEach { rect ->
            left = min(left, rect.left)
            top = min(top, rect.top)
            right = max(right, rect.right)
            bottom = max(bottom, rect.bottom)
        }

        return Rect(left, top, right, bottom)
    }

    private fun buildRelativeRect(
        source: Rect,
        leftFraction: Float,
        topFraction: Float,
        rightFraction: Float,
        bottomFraction: Float
    ): Rect {
        val width = source.width().toFloat()
        val height = source.height().toFloat()

        return Rect(
            (source.left + (width * leftFraction)).roundToInt(),
            (source.top + (height * topFraction)).roundToInt(),
            (source.left + (width * rightFraction)).roundToInt(),
            (source.top + (height * bottomFraction)).roundToInt()
        )
    }

    private fun mapAnalysisRectToSensorRect(
        analysisRect: Rect,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int
    ): Rect {
        val points = listOf(
            mapAnalysisPointToSensor(analysisRect.left.toFloat(), analysisRect.top.toFloat(), rawWidth, rawHeight, rotationDegrees),
            mapAnalysisPointToSensor((analysisRect.right - 1).toFloat(), analysisRect.top.toFloat(), rawWidth, rawHeight, rotationDegrees),
            mapAnalysisPointToSensor(analysisRect.left.toFloat(), (analysisRect.bottom - 1).toFloat(), rawWidth, rawHeight, rotationDegrees),
            mapAnalysisPointToSensor((analysisRect.right - 1).toFloat(), (analysisRect.bottom - 1).toFloat(), rawWidth, rawHeight, rotationDegrees)
        )

        var minX = rawWidth - 1
        var minY = rawHeight - 1
        var maxX = 0
        var maxY = 0

        points.forEach { point ->
            minX = min(minX, point.x.roundToInt())
            minY = min(minY, point.y.roundToInt())
            maxX = max(maxX, point.x.roundToInt())
            maxY = max(maxY, point.y.roundToInt())
        }

        return Rect(
            minX.coerceIn(0, rawWidth - 1),
            minY.coerceIn(0, rawHeight - 1),
            (maxX + 1).coerceIn(1, rawWidth),
            (maxY + 1).coerceIn(1, rawHeight)
        )
    }

    private fun mapAnalysisPointToSensor(
        x: Float,
        y: Float,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int
    ): PointF {
        return when (((rotationDegrees % 360) + 360) % 360) {
            90 -> PointF(y, (rawHeight - 1) - x)
            180 -> PointF((rawWidth - 1) - x, (rawHeight - 1) - y)
            270 -> PointF((rawWidth - 1) - y, x)
            else -> PointF(x, y)
        }
    }
}

// ================================================================================================
// IMAGE ENHANCEMENT PROCESSOR (FACE-CENTRIC + BACKLIGHT AWARE)
// Optimized for Stability & Eye Protection
// ================================================================================================

class FastNoiseReducer {
    companion object {
        fun smooth(yData: ByteArray, width: Int, height: Int): ByteArray {
            val output = yData.copyOf()

            for (y in 1 until height - 1) {
                val rowOffset = y * width
                for (x in 1 until width - 1) {
                    val idx = rowOffset + x
                    val pCenter = yData[idx].toInt() and 0xFF
                    val pLeft   = yData[idx - 1].toInt() and 0xFF
                    val pRight  = yData[idx + 1].toInt() and 0xFF
                    val pUp     = yData[idx - width].toInt() and 0xFF
                    val pDown   = yData[idx + width].toInt() and 0xFF
                    val avg = (pCenter + pLeft + pRight + pUp + pDown) / 5
                    output[idx] = avg.toByte()
                }
            }
            return output
        }
    }
}

// ================================================================================================
// ZOOM ENHANCEMENT (SHARPENING)
// ================================================================================================

class ZoomEnhancementProcessor {
    companion object {
        private const val TAG = "ZoomEnhancement"
    }

    /**
     * PARALLEL SHARPENING (Optimized)
     * Uses ExecutorMaster to split the image into chunks and process on multiple cores.
     */
    fun sharpen(
        yData: ByteArray,
        width: Int,
        height: Int,
        zoomLevel: Float
    ): ByteArray {
        // 1. Optimization: Early exit if zoom is low (save CPU)
        if (zoomLevel < 1.2f) return yData

        // 2. Prepare Output Buffer (Copy input so we don't modify the source while reading it)
        val output = yData.copyOf()

        // 3. Dynamic Strength Calculation
        val strength = ((zoomLevel - 1.0f) * 0.25f).coerceIn(0.1f, 0.8f)

        // 4. Determine Threading Strategy
        val numThreads = if (DeviceConfig.CustomDevice.PERFORMANCE_TIER == HardwareAnalyzer.PerformanceTier.ENTRY) 2 else 4
        val chunkSize = height / numThreads
        val futures = ArrayList<java.util.concurrent.Future<*>>()

        // 5. Submit Tasks to ExecutorMaster
        for (i in 0 until numThreads) {
            // Calculate vertical slice for this thread
            // We ensure we start at 1 and end at height-1 to handle the filter boundaries safely
            val startY = (i * chunkSize).coerceAtLeast(1)
            val endY = if (i == numThreads - 1) height - 1 else (i + 1) * chunkSize

            val future = ExecutorMaster.processingExecutor.submit {
                applyLaplacianFilterToChunk(
                    src = yData,
                    dst = output,
                    width = width,
                    startRow = startY,
                    endRow = endY,
                    strength = strength
                )
            }
            futures.add(future)
        }

        // 6. Barrier: Wait for all threads to finish
        try {
            for (f in futures) f.get()
        } catch (e: Exception) {
            Log.e(TAG, "Parallel sharpening failed: ${e.message}")
            return yData // Return original on failure
        }

        return output
    }

    /**
     * The heavy math logic, isolated to run on a specific chunk of rows.
     */
    private fun applyLaplacianFilterToChunk(
        src: ByteArray,
        dst: ByteArray,
        width: Int,
        startRow: Int,
        endRow: Int,
        strength: Float
    ) {
        val threshold = AutoZoomConfig.SHARPENING_THRESHOLD

        for (y in startRow until endRow) {
            // Pre-calculate row indices to avoid multiplication in the inner loop
            val rowOffset = y * width
            val topOffset = (y - 1) * width
            val bottomOffset = (y + 1) * width

            for (x in 1 until width - 1) {
                // Read 5 pixels (Cross Pattern)
                // Note: 'toInt() and 0xFF' is needed to treat the byte as unsigned 0-255
                val center = src[rowOffset + x].toInt() and 0xFF
                val left   = src[rowOffset + x - 1].toInt() and 0xFF
                val right  = src[rowOffset + x + 1].toInt() and 0xFF
                val top    = src[topOffset + x].toInt() and 0xFF
                val bottom = src[bottomOffset + x].toInt() and 0xFF

                // Laplacian Calculation: 4*Center - Neighbors
                val edgeVal = (4 * center) - (left + right + top + bottom)

                // Only apply if edge is strong enough (Noise Reduction)
                if (kotlin.math.abs(edgeVal) > threshold) {
                    val newPixel = center + (edgeVal * strength)
                    // Write result to destination buffer
                    dst[rowOffset + x] = newPixel.toInt().coerceIn(0, 255).toByte()
                }
            }
        }
    }
}

// ================================================================================================
// AUTO ZOOM OPTIMIZER (SQRT MATH + STABILITY)
// ================================================================================================

class ImprovedAutoZoomOptimizer(private val maxZoomRatio: Float) {

    private val faceDistanceHistory = mutableListOf<Float>()
    private var smoothedFaceDistance = 0f
    private var currentZoomRatio = 1.0f
    private var targetZoomRatio = 1.0f
    private var previousSmoothZoom = 1.0f

    private var lastZoomAdjustment = 0L
    private var consecutiveConfidentDetections = 0
    private var stableDistanceFrames = 0
    private var consecutiveMissedFrames = 0

    // Motion state
    private var lastFaceCenter: PointF? = null
    private var currentMotionVelocity = 0f
    private var isMotionFrozen = false
    private var motionFreezeStartTime = 0L

    companion object {
        private const val TAG = "StandaloneAutoZoom"
        private const val MOTION_FREEZE_DURATION_MS = 300L
        private const val MAX_MISSED_FRAMES_TOLERANCE = 5
        // Margin of safety (0.1 = 10% of frame width/height) to keep face away from edges
        private const val EDGE_SAFETY_MARGIN_PERCENT = 0.10f
    }

    /**
     * Returns a debug string for the Complete Monitor in cursoroverlayservice.
     */
    fun getDebugInfo(): String {
        val zoomStr = String.format("%.2f", currentZoomRatio)
        val targetStr = String.format("%.2f", targetZoomRatio)
        return "x$zoomStr (T:$targetStr) Stb:$stableDistanceFrames/${AutoZoomConfig.MIN_STABLE_DISTANCE_FRAMES} Mis:$consecutiveMissedFrames"
    }

    fun calculateOptimalZoom(
        faceDetectionResult: CameraSource.FaceDetectionResult,
        frameWidth: Int,
        frameHeight: Int
    ): Float {
        if (!AutoZoomConfig.ENABLE_AUTO_ZOOM) return currentZoomRatio

        val currentTime = System.currentTimeMillis()
        if (currentTime - lastZoomAdjustment < AutoZoomConfig.MIN_ZOOM_ADJUSTMENT_DELAY_MS) {
            return currentZoomRatio
        }

        val faces = faceDetectionResult.faces

        // ==================================================================================
        // 1. SAFETY: LOST FACE RESCUE (The logic you requested)
        // ==================================================================================
        if (faces.isEmpty()) {
            consecutiveMissedFrames++

            // CONDITION: Face is lost AND we are currently zoomed in
            if (currentZoomRatio > 1.05f && consecutiveMissedFrames >= 2) {
                // ACTION: "Rescue Zoom" - Back off by 5% per frame
                // This creates a fast-but-smooth zoom out to find the face again.
                val rescueZoom = (currentZoomRatio * 0.95f).coerceAtLeast(1.0f)

                // IMPORTANT: Force update internal state to bypass smoothing delay
                // We need to react IMMEDIATELY, not wait for the smooth animator.
                currentZoomRatio = rescueZoom
                targetZoomRatio = rescueZoom
                previousSmoothZoom = rescueZoom

                return rescueZoom
            }

            // Existing hard-reset if face is gone for too long
            if (consecutiveMissedFrames > MAX_MISSED_FRAMES_TOLERANCE) {
                handleNoFaceDetected()
            }
            return currentZoomRatio
        }

        val primaryFace = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
            ?: return currentZoomRatio

        // GRACE PERIOD LOGIC: LOW CONFIDENCE
        if (!validateFaceConfidence(primaryFace)) {
            consecutiveMissedFrames++
            if (consecutiveMissedFrames > MAX_MISSED_FRAMES_TOLERANCE) {
                consecutiveConfidentDetections = 0
            }
            return currentZoomRatio
        }

        // Face is good! Reset missed frames counter.
        consecutiveMissedFrames = 0

        consecutiveConfidentDetections++
        if (consecutiveConfidentDetections < AutoZoomConfig.MIN_CONFIDENT_DETECTIONS) return currentZoomRatio

        val faceRect = primaryFace.boundingBox
        val faceCenter = PointF(faceRect.exactCenterX(), faceRect.exactCenterY())
        val faceRatio = (faceRect.width() * faceRect.height()).toFloat() / (frameWidth * frameHeight)

        updateFaceDistanceHistory(faceRatio)

        val motionSpeed = calculateMotionSpeed(faceCenter)
        updateMotionHistory(motionSpeed)
        lastFaceCenter = faceCenter

        if (shouldFreezeForMotion(currentTime)) return currentZoomRatio

        if (!isFaceDistanceStable()) {
            stableDistanceFrames = 0
            return currentZoomRatio
        }
        stableDistanceFrames++

        if (stableDistanceFrames < AutoZoomConfig.MIN_STABLE_DISTANCE_FRAMES) return currentZoomRatio

        // --- SQRT ZOOM LOGIC ---
        val targetCoverage = AutoZoomConfig.targetFaceCoverage

        // Hysteresis: Only zoom if we are significantly outside the target zone
        if (!shouldTriggerZoom(smoothedFaceDistance, targetCoverage)) {
            return currentZoomRatio
        }

        // 1. Calculate the Ideal Zoom based on SIZE (Area)
        var idealZoom = calculateTargetZoom(smoothedFaceDistance, targetCoverage)

        // 2. SAFETY CLAMP: Calculate Max Zoom based on POSITION
        val maxSafeZoom = calculateDetectionSafeMaxZoom(faceRect, frameWidth, frameHeight)

        // 3. Apply Clamp (Also forces zoom OUT if user moves to edge while zoomed in)
        // If our ideal zoom is higher than what is safe, we clamp it down.
        if (idealZoom > maxSafeZoom) {
            idealZoom = maxSafeZoom
        }

        targetZoomRatio = idealZoom

        // 4. Smoothing
        val smoothedZoom = applyTemporalSmoothing(targetZoomRatio, currentZoomRatio, currentTime)
        val zoomDelta = kotlin.math.abs(smoothedZoom - currentZoomRatio)

        if (zoomDelta >= AutoZoomConfig.MIN_ZOOM_CHANGE_THRESHOLD) {
            val finalZoom = smoothedZoom.coerceIn(AutoZoomConfig.MIN_ZOOM_LEVEL, maxZoomRatio)
            lastZoomAdjustment = currentTime
            currentZoomRatio = finalZoom
            previousSmoothZoom = finalZoom
            return finalZoom
        }

        return currentZoomRatio
    }

    /**
     * [NEW] Calculates the maximum zoom level allowed that keeps the face within the frame.
     * Prevents "Zoom-induced Detection Loss".
     */
    private fun calculateDetectionSafeMaxZoom(
        faceBox: FaceDetectionCore.BoundingBox,
        frameWidth: Int,
        frameHeight: Int
    ): Float {
        val rect = faceBox.toRect()
        val centerX = frameWidth / 2f
        val centerY = frameHeight / 2f

        // === CINEMATIC CORE LOGIC ===
        // To achieve the "Expected" look (Face filling screen), we must accept
        // that the chin and hair might be cropped.
        // We only protect the inner 65% of the face (Eyes, Nose, Mouth).
        val protectionScale = 0.60f

        val faceW = rect.width() * protectionScale
        val faceH = rect.height() * protectionScale
        val faceCx = rect.centerX()
        val faceCy = rect.centerY()

        // Calculate distances from Screen Center to the "Core Face" edges
        // (Instead of the full box edges)
        val distLeft = abs((faceCx - faceW/2) - centerX)
        val distRight = abs((faceCx + faceW/2) - centerX)
        val distTop = abs((faceCy - faceH/2) - centerY)
        val distBottom = abs((faceCy + faceH/2) - centerY)

        val maxDistX = max(distLeft, distRight)
        val maxDistY = max(distTop, distBottom)

        // Safety Padding (tiny breathing room for the core features)
        val safetyMargin = 0.05f
        val paddingX = faceW * safetyMargin
        val paddingY = faceH * safetyMargin

        val safeX = maxDistX + paddingX
        val safeY = maxDistY + paddingY

        // Calculate Limits based on the CORE face
        val limitX = (centerX / safeX.coerceAtLeast(1f))
        val limitY = (centerY / safeY.coerceAtLeast(1f))

        // Take the stricter limit
        val maxSafeRelZoom = min(limitX, limitY)

        return (currentZoomRatio * maxSafeRelZoom).coerceIn(1.0f, maxZoomRatio)
    }

    private fun shouldTriggerZoom(currentRatio: Float, targetCoverage: Float): Boolean {
        val zoomInThreshold = targetCoverage * AutoZoomConfig.ZOOM_IN_THRESHOLD_FACTOR
        val zoomOutThreshold = targetCoverage * AutoZoomConfig.ZOOM_OUT_THRESHOLD_FACTOR
        return currentRatio < zoomInThreshold || currentRatio > zoomOutThreshold
    }

    private fun calculateTargetZoom(faceRatio: Float, targetCoverage: Float): Float {
        if (faceRatio < 0.01f) return maxZoomRatio
        val areaMultiplier = targetCoverage / faceRatio
        val linearZoomFactor = sqrt(areaMultiplier)
        return (currentZoomRatio * linearZoomFactor).coerceIn(AutoZoomConfig.MIN_ZOOM_LEVEL, maxZoomRatio)
    }

    private fun updateFaceDistanceHistory(faceRatio: Float) {
        faceDistanceHistory.add(faceRatio)
        if (faceDistanceHistory.size > AutoZoomConfig.FACE_DISTANCE_HISTORY_SIZE) {
            faceDistanceHistory.removeAt(0)
        }
        if (faceDistanceHistory.size >= 3) {
            val alpha = AutoZoomConfig.FACE_DISTANCE_EMA_ALPHA
            smoothedFaceDistance = if (smoothedFaceDistance == 0f) {
                faceDistanceHistory.average().toFloat()
            } else {
                alpha * faceRatio + (1 - alpha) * smoothedFaceDistance
            }
        } else {
            smoothedFaceDistance = faceRatio
        }
    }

    private fun isFaceDistanceStable(): Boolean {
        if (faceDistanceHistory.size < 3) return false
        val recent = faceDistanceHistory.takeLast(5)
        val mean = recent.average()
        val maxDeviation = recent.maxOfOrNull { abs(it - mean) } ?: return false
        return (maxDeviation / mean) < AutoZoomConfig.DISTANCE_STABILITY_THRESHOLD
    }

    private fun applyTemporalSmoothing(target: Float, current: Float, time: Long): Float {
        if (!AutoZoomConfig.ENABLE_TEMPORAL_SMOOTHING) return target
        val alpha = AutoZoomConfig.TEMPORAL_SMOOTHING_ALPHA
        val smoothed = alpha * target + (1 - alpha) * previousSmoothZoom

        val timeDelta = (time - lastZoomAdjustment) / 1000.0f
        val maxChange = AutoZoomConfig.MAX_ZOOM_CHANGE_PER_SECOND * timeDelta
        val delta = (smoothed - current).coerceIn(-maxChange, maxChange)

        return current + delta
    }

    private fun calculateMotionSpeed(currentCenter: PointF): Float {
        val last = lastFaceCenter ?: return 0f
        val dx = currentCenter.x - last.x
        val dy = currentCenter.y - last.y
        return sqrt(dx * dx + dy * dy)
    }

    private fun updateMotionHistory(speed: Float) {
        val smoothing = AutoZoomConfig.MOTION_VELOCITY_SMOOTHING
        currentMotionVelocity = smoothing * speed + (1 - smoothing) * currentMotionVelocity
    }

    private fun shouldFreezeForMotion(time: Long): Boolean {
        if (!AutoZoomConfig.ENABLE_MOTION_PREDICTION) return false
        val threshold = AutoZoomConfig.MOTION_FREEZE_THRESHOLD * 2.0f

        if (currentMotionVelocity > threshold) {
            if (!isMotionFrozen) {
                isMotionFrozen = true
                motionFreezeStartTime = time
            }
            return true
        }
        if (isMotionFrozen) {
            if (time - motionFreezeStartTime < MOTION_FREEZE_DURATION_MS / 2) return true
            isMotionFrozen = false
        }
        return false
    }

    private fun validateFaceConfidence(face: FaceDetectionCore.DetectedFace): Boolean {
        return try { face.trackingId != null && face.trackingId != -1 } catch (e: Exception) { false }
    }

    private fun handleNoFaceDetected() {
        consecutiveConfidentDetections = 0
        stableDistanceFrames = 0
        faceDistanceHistory.clear()
        smoothedFaceDistance = 0f
    }

    fun reset() {
        faceDistanceHistory.clear()
        currentZoomRatio = 1.0f
        targetZoomRatio = 1.0f
        previousSmoothZoom = 1.0f
        smoothedFaceDistance = 0f
        consecutiveConfidentDetections = 0
        consecutiveMissedFrames = 0
        stableDistanceFrames = 0
        lastFaceCenter = null
        currentMotionVelocity = 0f
        isMotionFrozen = false
    }
}
