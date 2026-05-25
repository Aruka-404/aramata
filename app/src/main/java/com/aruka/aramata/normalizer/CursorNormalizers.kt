package com.aruka.aramata.normalizer

import android.graphics.PointF
import com.aruka.aramata.core.RealWorldNormalize
import com.aruka.aramata.service.AccessibilityServiceModule
import com.aruka.aramata.service.CursorMagnetCandidate
import com.aruka.aramata.service.CursorMagnetMath
import com.aruka.aramata.service.CursorMagnetRect
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Helper matematis untuk mengubah nilai sensor/pose menjadi progress 0..1.
 * Object ini tidak tahu soal service, overlay, atau skenario posture.
 */
object CursorNormalizationMath {
    fun normalizeRange(value: Float, start: Float, end: Float): Float {
        if (value <= start) return 0f
        if (end <= start) return 1f
        return ((value - start) / (end - start)).coerceIn(0f, 1f)
    }

    fun capAt(value: Float, max: Float): Float {
        return value.coerceAtMost(max)
    }
}

/**
 * Mengubah center gaze di layar menjadi target top-left cursor yang aman digambar.
 */
object CursorTargetMapper {
    data class Target(
        val centerX: Float,
        val centerY: Float,
        val topLeftX: Float,
        val topLeftY: Float,
    )

    fun mapToTarget(
        center: PointF,
        screenWidth: Int,
        screenHeight: Int,
        cursorWidth: Int,
        cursorHeight: Int,
        edgePaddingPx: Float,
        topInsetPx: Float = edgePaddingPx,
        bottomInsetPx: Float = edgePaddingPx,
    ): Target {
        val padding = edgePaddingPx.coerceAtLeast(0f)
        val topInset = topInsetPx.coerceAtLeast(padding)
        val bottomInset = bottomInsetPx.coerceAtLeast(padding)
        val minCenterX = padding
        val minCenterY = topInset
        val maxCenterX = (screenWidth - padding).coerceAtLeast(minCenterX)
        val maxCenterY = (screenHeight - bottomInset).coerceAtLeast(minCenterY)
        val boundedCenterX = center.x.coerceIn(minCenterX, maxCenterX)
        val boundedCenterY = center.y.coerceIn(minCenterY, maxCenterY)

        val halfCursorWidth = cursorWidth.coerceAtLeast(0) / 2f
        val halfCursorHeight = cursorHeight.coerceAtLeast(0) / 2f
        val minTopLeftX = padding - halfCursorWidth
        val maxTopLeftX = ((screenWidth - padding) - halfCursorWidth).coerceAtLeast(minTopLeftX)
        val minTopLeftY = topInset - halfCursorHeight
        val maxTopLeftY = ((screenHeight - bottomInset) - halfCursorHeight).coerceAtLeast(minTopLeftY)

        return Target(
            centerX = boundedCenterX,
            centerY = boundedCenterY,
            topLeftX = (boundedCenterX - halfCursorWidth).coerceIn(minTopLeftX, maxTopLeftX),
            topLeftY = (boundedCenterY - halfCursorHeight).coerceIn(minTopLeftY, maxTopLeftY),
        )
    }
}

object CursorHorizontalCenterStabilizer {
    private const val TOP_FOCUS_ZONE_RATIO = 0.40f
    private const val CENTER_CAPTURE_RATIO = 0.18f
    private const val CENTER_INNER_RATIO = 0.08f
    private const val OUTER_SIDE_RATIO = 0.30f
    private const val SIDE_FLIP_WINDOW_MS = 260L
    private const val CENTER_HOLD_MS = 220L
    private const val CAPTURE_CENTER_STRENGTH = 0.68f
    private const val HOLD_CENTER_STRENGTH = 0.86f

    private var lastOuterSide = 0
    private var lastOuterSideAtMs = 0L
    private var centerHoldUntilMs = 0L

    fun apply(
        center: PointF,
        screenWidth: Int,
        screenHeight: Int,
        nowMs: Long,
        enabled: Boolean,
    ): PointF {
        if (!enabled || screenWidth <= 0 || screenHeight <= 0) {
            reset()
            return center
        }

        val screenCenterX = screenWidth / 2f
        val isTopFocusZone = center.y <= screenHeight * TOP_FOCUS_ZONE_RATIO
        if (!isTopFocusZone) {
            reset()
            return center
        }

        val distanceFromCenter = abs(center.x - screenCenterX)
        val centerCaptureRadius = screenWidth * CENTER_CAPTURE_RATIO
        val centerInnerRadius = screenWidth * CENTER_INNER_RATIO
        val outerSideThreshold = screenWidth * OUTER_SIDE_RATIO
        val outerSide = when {
            center.x <= screenCenterX - outerSideThreshold -> -1
            center.x >= screenCenterX + outerSideThreshold -> 1
            else -> 0
        }

        if (outerSide != 0) {
            val recentOppositeSide = lastOuterSide != 0 &&
                lastOuterSide != outerSide &&
                nowMs - lastOuterSideAtMs <= SIDE_FLIP_WINDOW_MS
            if (recentOppositeSide) {
                centerHoldUntilMs = nowMs + CENTER_HOLD_MS
            }
            lastOuterSide = outerSide
            lastOuterSideAtMs = nowMs
        }

        val isCenterCapture = distanceFromCenter <= centerCaptureRadius
        val isCenterHold = nowMs <= centerHoldUntilMs
        if (!isCenterCapture && !isCenterHold) {
            return center
        }

        val captureProgress = if (distanceFromCenter <= centerInnerRadius) {
            1f
        } else {
            1f - CursorNormalizationMath.normalizeRange(
                value = distanceFromCenter,
                start = centerInnerRadius,
                end = centerCaptureRadius
            )
        }
        val centerStrength = if (isCenterHold) {
            HOLD_CENTER_STRENGTH
        } else {
            CAPTURE_CENTER_STRENGTH * captureProgress
        }.coerceIn(0f, 1f)

        return PointF(
            center.x + ((screenCenterX - center.x) * centerStrength),
            center.y
        )
    }

    fun reset() {
        lastOuterSide = 0
        lastOuterSideAtMs = 0L
        centerHoldUntilMs = 0L
    }
}

object ScreenZoneCursorStabilizer {
    enum class Column {
        LEFT,
        CENTER_LEFT,
        CENTER_RIGHT,
        RIGHT
    }

    data class Result(
        val point: PointF,
        val activeRow: Int,
        val activeColumn: Column,
        val candidateRow: Int,
        val candidateColumn: Column?,
        val candidateFrames: Int,
        val confidence: Float,
        val source: String,
    )

    private data class Cell(
        val rowIndex: Int,
        val columnIndex: Int,
    )

    private const val COLUMN_COUNT = 4
    private const val ROW_COUNT = 8
    private const val MIN_CONFIRM_FRAMES = 4
    private const val CONFIRM_MS = 110L
    private const val SWITCH_COOLDOWN_MS = 220L
    private const val COLUMN_CONFIRM_FRAMES = 2
    private const val COLUMN_CONFIRM_MS = 45L
    private const val COLUMN_SWITCH_COOLDOWN_MS = 70L
    private const val ACTIVE_COLUMN_CENTER_PULL = 0.08f
    private const val ACTIVE_ROW_CENTER_PULL = 0.18f
    private const val ACTIVE_ROW_EDGE_PULL = 0.10f
    private const val CANDIDATE_COLUMN_CENTER_PULL = 0.14f
    private const val CANDIDATE_ROW_CENTER_PULL = 0.32f
    private const val SWITCH_COLUMN_CENTER_PULL = 0.12f
    private const val SWITCH_ROW_CENTER_PULL = 0.22f
    private const val CANDIDATE_MIN_PULL_RATIO = 0.25f
    private const val INNER_FREE_RATIO = 0.36f
    private const val MAX_ROW_STEP_PER_SWITCH = 1
    private const val MAX_COLUMN_STEP_PER_SWITCH = 1
    private const val ACTIVE_OUTPUT_ALPHA = 0.36f
    private const val CANDIDATE_OUTPUT_ALPHA = 0.52f
    private const val SWITCH_OUTPUT_ALPHA = 0.46f
    private const val ACTIVE_DEADBAND_PX = 12f
    private const val DIRECT_HORIZONTAL_ESCAPE_RATIO = 0.30f

    private var activeCell: Cell? = null
    private var candidateCell: Cell? = null
    private var candidateSinceMs = 0L
    private var candidateFrames = 0
    private var lastSwitchAtMs = 0L
    private var lastColumnSwitchAtMs = 0L
    private var lastOutputPoint: PointF? = null

    fun apply(
        center: PointF,
        screenWidth: Float,
        screenHeight: Float,
        leftInsetPx: Float,
        rightInsetPx: Float,
        topInsetPx: Float,
        bottomInsetPx: Float,
        nowMs: Long,
        enabled: Boolean,
        lockHorizontal: Boolean,
        lockVertical: Boolean,
        calibrationProfileActive: Boolean = false,
    ): Result {
        if (!enabled || screenWidth <= 0f || screenHeight <= 0f) {
            reset()
            return Result(center, -1, Column.CENTER_LEFT, -1, null, 0, 0f, "disabled")
        }

        val usableLeft = leftInsetPx.coerceAtLeast(0f)
        val usableRight = (screenWidth - rightInsetPx.coerceAtLeast(0f)).coerceAtLeast(usableLeft)
        val usableTop = topInsetPx.coerceAtLeast(0f)
        val usableBottom = (screenHeight - bottomInsetPx.coerceAtLeast(0f)).coerceAtLeast(usableTop)
        if (usableRight <= usableLeft || usableBottom <= usableTop) {
            reset()
            return Result(center, -1, Column.CENTER_LEFT, -1, null, 0, 0f, "invalidBounds")
        }

        val observedCell = resolveCell(
            center = center,
            usableLeft = usableLeft,
            usableRight = usableRight,
            usableTop = usableTop,
            usableBottom = usableBottom
        )
        val committedCell = activeCell
        if (committedCell == null) {
            activeCell = observedCell
            candidateCell = null
            candidateFrames = 0
            return buildResult(
                center = center,
                active = observedCell,
                candidate = null,
                confidence = 1f,
                source = "init",
                usableLeft = usableLeft,
                usableRight = usableRight,
                usableTop = usableTop,
                usableBottom = usableBottom,
                lockHorizontal = lockHorizontal,
                lockVertical = lockVertical,
                calibrationProfileActive = calibrationProfileActive
            )
        }

        val usableWidth = usableRight - usableLeft
        val committedCenter = cellCenter(committedCell, usableLeft, usableRight, usableTop, usableBottom)
        val directHorizontalEscape = !lockHorizontal &&
            abs(observedCell.columnIndex - committedCell.columnIndex) >= 2 &&
            abs(center.x - committedCenter.x) >= usableWidth * DIRECT_HORIZONTAL_ESCAPE_RATIO
        val transitionCell = if (directHorizontalEscape) {
            observedCell
        } else {
            limitTransitionCell(
                active = committedCell,
                observed = observedCell,
                allowColumnStep = nowMs - lastColumnSwitchAtMs >= COLUMN_SWITCH_COOLDOWN_MS
            )
        }
        val rowChanged = transitionCell.rowIndex != committedCell.rowIndex
        val columnChanged = transitionCell.columnIndex != committedCell.columnIndex
        val requiredFrames = when {
            directHorizontalEscape -> 1
            rowChanged -> MIN_CONFIRM_FRAMES
            else -> COLUMN_CONFIRM_FRAMES
        }
        val requiredMs = when {
            directHorizontalEscape -> 0L
            rowChanged -> CONFIRM_MS
            else -> COLUMN_CONFIRM_MS
        }
        val isCoolingDownAfterSwitch = rowChanged && nowMs - lastSwitchAtMs < SWITCH_COOLDOWN_MS
        val source = if (sameCell(transitionCell, committedCell) || isCoolingDownAfterSwitch) {
            candidateCell = null
            candidateFrames = 0
            "active"
        } else {
            updateCandidate(transitionCell, nowMs)
            val elapsedMs = nowMs - candidateSinceMs
            val confidence = maxOf(
                candidateFrames / requiredFrames.toFloat(),
                elapsedMs / requiredMs.toFloat()
            ).coerceIn(0f, 1f)
            if (confidence >= 1f) {
                activeCell = transitionCell
                if (rowChanged) {
                    lastSwitchAtMs = nowMs
                }
                if (columnChanged) {
                    lastColumnSwitchAtMs = nowMs
                }
                candidateCell = null
                candidateFrames = 0
                "switch"
            } else {
                "candidate"
            }
        }

        val active = activeCell ?: observedCell
        val candidate = candidateCell
        val confidence = if (source == "candidate") {
            val candidateRowChanged = candidate?.rowIndex != active.rowIndex
            val candidateRequiredFrames = if (candidateRowChanged) MIN_CONFIRM_FRAMES else COLUMN_CONFIRM_FRAMES
            val candidateRequiredMs = if (candidateRowChanged) CONFIRM_MS else COLUMN_CONFIRM_MS
            maxOf(
                candidateFrames / candidateRequiredFrames.toFloat(),
                (nowMs - candidateSinceMs) / candidateRequiredMs.toFloat()
            ).coerceIn(0f, 1f)
        } else {
            1f
        }

        return buildResult(
            center = center,
            active = active,
            candidate = candidate,
            confidence = confidence,
            source = source,
            usableLeft = usableLeft,
            usableRight = usableRight,
            usableTop = usableTop,
            usableBottom = usableBottom,
            lockHorizontal = lockHorizontal,
            lockVertical = lockVertical,
            calibrationProfileActive = calibrationProfileActive
        )
    }

    fun reset() {
        activeCell = null
        candidateCell = null
        candidateSinceMs = 0L
        candidateFrames = 0
        lastSwitchAtMs = 0L
        lastColumnSwitchAtMs = 0L
        lastOutputPoint = null
    }

    private fun updateCandidate(observedCell: Cell, nowMs: Long) {
        val candidate = candidateCell
        if (candidate == null || !sameCell(candidate, observedCell)) {
            candidateCell = observedCell
            candidateSinceMs = nowMs
            candidateFrames = 1
            return
        }
        candidateFrames++
    }

    private fun buildResult(
        center: PointF,
        active: Cell,
        candidate: Cell?,
        confidence: Float,
        source: String,
        usableLeft: Float,
        usableRight: Float,
        usableTop: Float,
        usableBottom: Float,
        lockHorizontal: Boolean,
        lockVertical: Boolean,
        calibrationProfileActive: Boolean,
    ): Result {
        val activeCenter = cellCenter(active, usableLeft, usableRight, usableTop, usableBottom)
        val candidateCenter = candidate?.let { cellCenter(it, usableLeft, usableRight, usableTop, usableBottom) }
        val targetCenter = if (source == "candidate" && candidateCenter != null) candidateCenter else activeCenter
        val isInsideInnerCell = isInsideInnerCell(
            center = center,
            cell = active,
            usableLeft = usableLeft,
            usableRight = usableRight,
            usableTop = usableTop,
            usableBottom = usableBottom
        )
        val candidatePullRatio = CANDIDATE_MIN_PULL_RATIO +
            ((1f - CANDIDATE_MIN_PULL_RATIO) * confidence.coerceIn(0f, 1f))
        val pullScale = if (calibrationProfileActive) 0.58f else 1f
        val xPull = (when (source) {
            "candidate" -> CANDIDATE_COLUMN_CENTER_PULL * candidatePullRatio
            "switch" -> SWITCH_COLUMN_CENTER_PULL
            "active", "init" -> if (isInsideInnerCell) ACTIVE_COLUMN_CENTER_PULL else 0f
            else -> 0f
        } * pullScale).coerceIn(0f, 1f)
        val yPull = (when (source) {
            "candidate" -> CANDIDATE_ROW_CENTER_PULL * candidatePullRatio
            "switch" -> SWITCH_ROW_CENTER_PULL
            "active", "init" -> if (isInsideInnerCell) ACTIVE_ROW_CENTER_PULL else ACTIVE_ROW_EDGE_PULL
            else -> 0f
        } * pullScale).coerceIn(0f, 1f)

        val stabilizedX = if (lockHorizontal) {
            center.x
        } else {
            center.x + ((targetCenter.x - center.x) * xPull)
        }
        val stabilizedY = if (lockVertical) {
            center.y
        } else {
            center.y + ((targetCenter.y - center.y) * yPull)
        }

        val outputPoint = dampOutput(
            point = PointF(stabilizedX, stabilizedY),
            source = source,
            lockHorizontal = lockHorizontal,
            lockVertical = lockVertical,
            calibrationProfileActive = calibrationProfileActive
        )

        return Result(
            point = outputPoint,
            activeRow = active.rowIndex + 1,
            activeColumn = columnFromIndex(active.columnIndex),
            candidateRow = (candidate?.rowIndex ?: -1) + 1,
            candidateColumn = candidate?.let { columnFromIndex(it.columnIndex) },
            candidateFrames = candidateFrames,
            confidence = confidence,
            source = source,
        )
    }

    private fun dampOutput(
        point: PointF,
        source: String,
        lockHorizontal: Boolean,
        lockVertical: Boolean,
        calibrationProfileActive: Boolean,
    ): PointF {
        val previous = lastOutputPoint ?: run {
            lastOutputPoint = point
            return point
        }
        val dx = point.x - previous.x
        val dy = point.y - previous.y
        val distance = sqrt((dx * dx) + (dy * dy))
        val activeDeadbandPx = if (calibrationProfileActive) ACTIVE_DEADBAND_PX * 0.65f else ACTIVE_DEADBAND_PX
        if (source == "active" && distance <= activeDeadbandPx) {
            return previous
        }

        val alpha = when (source) {
            "candidate" -> if (calibrationProfileActive) 0.60f else CANDIDATE_OUTPUT_ALPHA
            "switch" -> if (calibrationProfileActive) 0.54f else SWITCH_OUTPUT_ALPHA
            "active", "init" -> if (calibrationProfileActive) 0.44f else ACTIVE_OUTPUT_ALPHA
            else -> 1f
        }.coerceIn(0f, 1f)

        val output = PointF(
            if (lockHorizontal) point.x else previous.x + (dx * alpha),
            if (lockVertical) point.y else previous.y + (dy * alpha)
        )
        lastOutputPoint = output
        return output
    }

    private fun resolveCell(
        center: PointF,
        usableLeft: Float,
        usableRight: Float,
        usableTop: Float,
        usableBottom: Float,
    ): Cell {
        val columnWidth = (usableRight - usableLeft) / COLUMN_COUNT
        val rowHeight = (usableBottom - usableTop) / ROW_COUNT
        val columnIndex = ((center.x - usableLeft) / columnWidth).toInt().coerceIn(0, COLUMN_COUNT - 1)
        val rowIndex = ((center.y - usableTop) / rowHeight).toInt().coerceIn(0, ROW_COUNT - 1)
        return Cell(rowIndex, columnIndex)
    }

    private fun cellCenter(
        cell: Cell,
        usableLeft: Float,
        usableRight: Float,
        usableTop: Float,
        usableBottom: Float,
    ): PointF {
        val columnWidth = (usableRight - usableLeft) / COLUMN_COUNT
        val rowHeight = (usableBottom - usableTop) / ROW_COUNT
        return PointF(
            usableLeft + (columnWidth * cell.columnIndex) + (columnWidth / 2f),
            usableTop + (rowHeight * cell.rowIndex) + (rowHeight / 2f)
        )
    }

    private fun isInsideInnerCell(
        center: PointF,
        cell: Cell,
        usableLeft: Float,
        usableRight: Float,
        usableTop: Float,
        usableBottom: Float,
    ): Boolean {
        val columnWidth = (usableRight - usableLeft) / COLUMN_COUNT
        val rowHeight = (usableBottom - usableTop) / ROW_COUNT
        val cellCenter = cellCenter(cell, usableLeft, usableRight, usableTop, usableBottom)
        val halfInnerWidth = columnWidth * INNER_FREE_RATIO
        val halfInnerHeight = rowHeight * INNER_FREE_RATIO
        return abs(center.x - cellCenter.x) <= halfInnerWidth &&
            abs(center.y - cellCenter.y) <= halfInnerHeight
    }

    private fun sameCell(a: Cell, b: Cell): Boolean {
        return a.rowIndex == b.rowIndex && a.columnIndex == b.columnIndex
    }

    private fun limitTransitionCell(active: Cell, observed: Cell, allowColumnStep: Boolean): Cell {
        val rowDelta = (observed.rowIndex - active.rowIndex)
            .coerceIn(-MAX_ROW_STEP_PER_SWITCH, MAX_ROW_STEP_PER_SWITCH)
        val columnDelta = if (allowColumnStep) {
            (observed.columnIndex - active.columnIndex)
                .coerceIn(-MAX_COLUMN_STEP_PER_SWITCH, MAX_COLUMN_STEP_PER_SWITCH)
        } else {
            0
        }
        return Cell(
            rowIndex = (active.rowIndex + rowDelta).coerceIn(0, ROW_COUNT - 1),
            columnIndex = (active.columnIndex + columnDelta).coerceIn(0, COLUMN_COUNT - 1)
        )
    }

    private fun columnFromIndex(index: Int): Column {
        return when (index.coerceIn(0, COLUMN_COUNT - 1)) {
            0 -> Column.LEFT
            1 -> Column.CENTER_LEFT
            2 -> Column.CENTER_RIGHT
            else -> Column.RIGHT
        }
    }
}

object VerticalAxisMapper {
    data class Result(
        val y: Float,
        val rawAssistY: Float,
        val blend: Float,
        val rawProgress: Float,
        val source: String,
    )

    private const val RAW_TOP_Y = 120f
    private const val RAW_UPPER_MID_Y = 300f
    private const val RAW_LOWER_MID_Y = 560f
    private const val RAW_BOTTOM_Y = 900f
    private const val SCREEN_TOP_PROGRESS = 0.02f
    private const val SCREEN_UPPER_MID_PROGRESS = 0.24f
    private const val SCREEN_LOWER_MID_PROGRESS = 0.58f
    private const val SCREEN_BOTTOM_PROGRESS = 0.94f
    private const val TOP_DEAD_ZONE_PROGRESS = 0.20f
    private const val TOP_DEAD_ZONE_BLEND = 0.42f
    private const val TOP_DEAD_ZONE_EXTRA_BLEND = 0.14f
    private const val BACKGROUND_BLEND = 0.68f
    private const val SMALL_CORRECTION_BLEND = 0.22f
    private const val SMALL_CORRECTION_DISTANCE_RATIO = 0.10f
    private const val TOP_DEAD_ZONE_MAX_STEP_RATIO = 0.22f
    private const val NORMAL_TOP_EXIT_BLEND = 0.38f
    private const val NORMAL_TOP_EXIT_MAX_STEP_RATIO = 0.12f
    private const val NORMAL_MAX_STEP_RATIO = 0.34f
    private const val MAX_BLEND = 0.95f

    fun map(
        mappedY: Float,
        rawModelY: Float,
        realWorldStrength: Float,
        screenHeight: Float,
        topInsetPx: Float,
        bottomInsetPx: Float,
    ): Result {
        val minY = topInsetPx.coerceAtLeast(0f)
        val maxY = (screenHeight - bottomInsetPx.coerceAtLeast(0f)).coerceAtLeast(minY)
        val safeMappedY = if (mappedY.isFinite()) mappedY.coerceIn(minY, maxY) else minY
        if (!rawModelY.isFinite() || screenHeight <= 0f || maxY <= minY) {
            return Result(
                y = safeMappedY,
                rawAssistY = Float.NaN,
                blend = 0f,
                rawProgress = Float.NaN,
                source = "mapped"
            )
        }

        val range = maxY - minY
        val rawProgress = rawModelYToScreenProgress(rawModelY).coerceIn(0f, 1f)
        val rawAssistY = minY + (range * rawProgress)
        val mappedProgress = ((safeMappedY - minY) / range).coerceIn(0f, 1f)
        val distanceRatio = (abs(rawAssistY - safeMappedY) / range).coerceIn(0f, 1f)
        val topRecoveryStrength = realWorldStrength.coerceIn(0f, 1f)
        val isTopDeadZone = mappedProgress <= TOP_DEAD_ZONE_PROGRESS
        val needsTopRecovery = isTopDeadZone && rawAssistY > safeMappedY && topRecoveryStrength > 0f
        val needsNormalTopExit = isTopDeadZone && rawAssistY > safeMappedY && !needsTopRecovery

        val blend = when {
            needsTopRecovery -> (
                TOP_DEAD_ZONE_BLEND + (TOP_DEAD_ZONE_EXTRA_BLEND * distanceRatio)
                ) * topRecoveryStrength
            needsNormalTopExit -> NORMAL_TOP_EXIT_BLEND
            distanceRatio <= SMALL_CORRECTION_DISTANCE_RATIO -> SMALL_CORRECTION_BLEND
            else -> BACKGROUND_BLEND
        }.coerceIn(0f, MAX_BLEND)

        val maxStep = range * when {
            needsTopRecovery -> TOP_DEAD_ZONE_MAX_STEP_RATIO
            needsNormalTopExit -> NORMAL_TOP_EXIT_MAX_STEP_RATIO
            else -> NORMAL_MAX_STEP_RATIO
        }
        val assistedDelta = (rawAssistY - safeMappedY).coerceIn(-maxStep, maxStep)
        val resultY = (safeMappedY + (assistedDelta * blend)).coerceIn(minY, maxY)

        return Result(
            y = resultY,
            rawAssistY = rawAssistY,
            blend = blend,
            rawProgress = rawProgress,
            source = when {
                needsTopRecovery -> "topRecovery"
                needsNormalTopExit -> "topExit"
                else -> "rawAssist"
            }
        )
    }

    private fun rawModelYToScreenProgress(rawY: Float): Float {
        return when {
            rawY <= RAW_TOP_Y -> SCREEN_TOP_PROGRESS
            rawY <= RAW_UPPER_MID_Y -> interpolate(
                rawY,
                RAW_TOP_Y,
                RAW_UPPER_MID_Y,
                SCREEN_TOP_PROGRESS,
                SCREEN_UPPER_MID_PROGRESS
            )
            rawY <= RAW_LOWER_MID_Y -> interpolate(
                rawY,
                RAW_UPPER_MID_Y,
                RAW_LOWER_MID_Y,
                SCREEN_UPPER_MID_PROGRESS,
                SCREEN_LOWER_MID_PROGRESS
            )
            rawY <= RAW_BOTTOM_Y -> interpolate(
                rawY,
                RAW_LOWER_MID_Y,
                RAW_BOTTOM_Y,
                SCREEN_LOWER_MID_PROGRESS,
                SCREEN_BOTTOM_PROGRESS
            )
            else -> SCREEN_BOTTOM_PROGRESS
        }
    }

    private fun interpolate(value: Float, start: Float, end: Float, outStart: Float, outEnd: Float): Float {
        val progress = CursorNormalizationMath.normalizeRange(value, start, end)
        return outStart + ((outEnd - outStart) * progress)
    }
}

object CursorCommitGate {
    private const val COMMIT_DELAY_MS = 35L
    private const val LARGE_MOVE_COMMIT_DELAY_MS = 60L
    private const val MICRO_JITTER_RADIUS_PX = 24f
    private const val LARGE_MOVE_DISTANCE_PX = 1000f
    private const val MAX_UNCOMMITTED_DRIFT_PX = 220f
    private const val MAX_INTENT_DIRECTION_CHANGE_DEG = 65f
    private const val MAX_LARGE_MOVE_DIRECTION_CHANGE_DEG = 55f
    private const val VERTICAL_INTENT_COMMIT_DELAY_MS = 20L
    private const val VERTICAL_INTENT_MIN_MOVE_PX = 180f
    private const val CENTER_GATE_LEFT_RATIO = 0.34f
    private const val CENTER_GATE_RIGHT_RATIO = 0.66f
    private const val CENTER_GATE_TOP_RATIO = 0.36f
    private const val CENTER_GATE_BOTTOM_RATIO = 0.64f
    private const val CENTER_VERTICAL_MAX_X_DRIFT_RATIO = 0.18f
    private const val EDGE_VERTICAL_ZONE_RATIO = 0.12f
    private const val EDGE_VERTICAL_MIN_MOVE_PX = 220f
    private const val EDGE_VERTICAL_MAX_X_DRIFT_RATIO = 0.55f
    private const val MID_VERTICAL_MIN_MOVE_PX = 280f
    private const val MID_VERTICAL_MAX_X_DRIFT_RATIO = 0.32f
    private const val EDGE_VERTICAL_DOMINANCE_RATIO = 0.42f
    private const val MID_VERTICAL_DOMINANCE_RATIO = 0.34f

    private var committedTarget: CursorTargetMapper.Target? = null
    private var candidateTarget: CursorTargetMapper.Target? = null
    private var candidateSinceMs = 0L
    private var candidateIsLargeMove = false

    fun apply(
        predictedTarget: CursorTargetMapper.Target,
        nowMs: Long,
        bypass: Boolean = false,
        screenWidth: Float = 0f,
        screenHeight: Float = 0f,
    ): CursorTargetMapper.Target {
        if (bypass) {
            commit(predictedTarget)
            return predictedTarget
        }

        val committed = committedTarget ?: run {
            commit(predictedTarget)
            return predictedTarget
        }
        val gatedPrediction = preserveVerticalLane(
            predictedTarget = predictedTarget,
            committedTarget = committed,
            screenWidth = screenWidth
        )
        val distanceFromCommitted = distance(gatedPrediction, committed)

        if (distanceFromCommitted <= MICRO_JITTER_RADIUS_PX) {
            candidateTarget = null
            candidateSinceMs = 0L
            candidateIsLargeMove = false
            return committed
        }

        val candidate = candidateTarget
        val isLargeMove = distanceFromCommitted >= LARGE_MOVE_DISTANCE_PX
        if (candidate == null) {
            startCandidate(gatedPrediction, nowMs, isLargeMove)
            return committed
        }

        val candidateDrift = distance(gatedPrediction, candidate)
        if (candidateDrift > MAX_UNCOMMITTED_DRIFT_PX) {
            val keepsIntentDirection =
                angleBetween(committed, candidate, gatedPrediction) <= MAX_INTENT_DIRECTION_CHANGE_DEG
            val keepsLargeMoveDirection = isLargeMove &&
                candidateIsLargeMove &&
                angleBetween(committed, candidate, gatedPrediction) <= MAX_LARGE_MOVE_DIRECTION_CHANGE_DEG

            if (keepsIntentDirection || keepsLargeMoveDirection) {
                candidateTarget = gatedPrediction
                candidateIsLargeMove = candidateIsLargeMove || isLargeMove
            } else {
                startCandidate(gatedPrediction, nowMs, isLargeMove)
                return committed
            }
        }

        val hasVerticalIntent = hasCenterVerticalGateIntent(
            committedTarget = committed,
            predictedTarget = gatedPrediction,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )
        val requiredDelay = when {
            hasVerticalIntent -> VERTICAL_INTENT_COMMIT_DELAY_MS
            candidateIsLargeMove -> LARGE_MOVE_COMMIT_DELAY_MS
            else -> COMMIT_DELAY_MS
        }
        if (nowMs - candidateSinceMs >= requiredDelay) {
            commit(gatedPrediction)
            return gatedPrediction
        }

        return committed
    }

    fun reset(target: CursorTargetMapper.Target? = null) {
        committedTarget = target
        candidateTarget = null
        candidateSinceMs = 0L
        candidateIsLargeMove = false
    }

    private fun commit(target: CursorTargetMapper.Target) {
        committedTarget = target
        candidateTarget = null
        candidateSinceMs = 0L
        candidateIsLargeMove = false
    }

    private fun distance(a: CursorTargetMapper.Target, b: CursorTargetMapper.Target): Float {
        val dx = a.centerX - b.centerX
        val dy = a.centerY - b.centerY
        return sqrt((dx * dx) + (dy * dy))
    }

    private fun startCandidate(
        target: CursorTargetMapper.Target,
        nowMs: Long,
        isLargeMove: Boolean,
    ) {
        candidateTarget = target
        candidateSinceMs = nowMs
        candidateIsLargeMove = isLargeMove
    }

    private fun hasCenterVerticalGateIntent(
        committedTarget: CursorTargetMapper.Target,
        predictedTarget: CursorTargetMapper.Target,
        screenWidth: Float,
        screenHeight: Float,
    ): Boolean {
        if (screenWidth <= 0f || screenHeight <= 0f) return false

        val verticalMove = abs(predictedTarget.centerY - committedTarget.centerY)
        val horizontalDrift = abs(predictedTarget.centerX - committedTarget.centerX)
        val maxHorizontalDrift = screenWidth * CENTER_VERTICAL_MAX_X_DRIFT_RATIO
        val isCenterColumn =
            committedTarget.centerX in (screenWidth * CENTER_GATE_LEFT_RATIO)..(screenWidth * CENTER_GATE_RIGHT_RATIO)
        val isTopGate = committedTarget.centerY <= screenHeight * CENTER_GATE_TOP_RATIO
        val isBottomGate = committedTarget.centerY >= screenHeight * CENTER_GATE_BOTTOM_RATIO
        val movesDownFromTop = isTopGate && predictedTarget.centerY > committedTarget.centerY
        val movesUpFromBottom = isBottomGate && predictedTarget.centerY < committedTarget.centerY

        return isCenterColumn &&
            (movesDownFromTop || movesUpFromBottom) &&
            verticalMove >= VERTICAL_INTENT_MIN_MOVE_PX &&
            horizontalDrift <= maxHorizontalDrift
    }

    private fun preserveVerticalLane(
        predictedTarget: CursorTargetMapper.Target,
        committedTarget: CursorTargetMapper.Target,
        screenWidth: Float,
    ): CursorTargetMapper.Target {
        if (screenWidth <= 0f) return predictedTarget

        val verticalMove = abs(predictedTarget.centerY - committedTarget.centerY)
        val horizontalDrift = abs(predictedTarget.centerX - committedTarget.centerX)
        val edgeZone = screenWidth * EDGE_VERTICAL_ZONE_RATIO
        val maxEdgeDrift = screenWidth * EDGE_VERTICAL_MAX_X_DRIFT_RATIO
        val maxMidDrift = screenWidth * MID_VERTICAL_MAX_X_DRIFT_RATIO
        val isRightEdge = committedTarget.centerX >= screenWidth - edgeZone
        val isLeftEdge = committedTarget.centerX <= edgeZone
        val edgeVerticalIntent =
            (isRightEdge || isLeftEdge) &&
                verticalMove >= EDGE_VERTICAL_MIN_MOVE_PX &&
                horizontalDrift <= maxEdgeDrift &&
                horizontalDrift <= verticalMove * EDGE_VERTICAL_DOMINANCE_RATIO
        val midVerticalIntent =
            !isRightEdge &&
                !isLeftEdge &&
                verticalMove >= MID_VERTICAL_MIN_MOVE_PX &&
                horizontalDrift <= maxMidDrift &&
                horizontalDrift <= verticalMove * MID_VERTICAL_DOMINANCE_RATIO

        if (!edgeVerticalIntent && !midVerticalIntent) {
            return predictedTarget
        }

        val topLeftOffsetX = predictedTarget.topLeftX - predictedTarget.centerX
        return predictedTarget.copy(
            centerX = committedTarget.centerX,
            topLeftX = committedTarget.centerX + topLeftOffsetX
        )
    }

    private fun angleBetween(
        origin: CursorTargetMapper.Target,
        first: CursorTargetMapper.Target,
        second: CursorTargetMapper.Target,
    ): Float {
        val ax = first.centerX - origin.centerX
        val ay = first.centerY - origin.centerY
        val bx = second.centerX - origin.centerX
        val by = second.centerY - origin.centerY
        val aLen = sqrt((ax * ax) + (ay * ay))
        val bLen = sqrt((bx * bx) + (by * by))
        if (aLen <= 0.001f || bLen <= 0.001f) return 180f

        val dot = ((ax * bx) + (ay * by)) / (aLen * bLen)
        val radians = kotlin.math.acos(dot.coerceIn(-1f, 1f))
        return Math.toDegrees(radians.toDouble()).toFloat()
    }
}

/**
 * Mengubah target cursor menjadi posisi render berikutnya dengan speed setting dan boost posture.
 */
object CursorMovementNormalizer {
    private const val RAW_CURSOR_SPEED_SCALE = 0.58f
    private const val APPROACH_SLOWDOWN_START_PX = 28f
    private const val APPROACH_SLOWDOWN_FULL_PX = 260f
    private const val MIN_APPROACH_SPEED_SCALE = 0.48f
    private const val ACQUISITION_BOOST_START_PX = 90f
    private const val ACQUISITION_BOOST_FULL_PX = 420f
    private const val ACQUISITION_MAX_EXTRA_SPEED = 0.18f
    private const val HORIZONTAL_CATCHUP_START_PX = 140f
    private const val HORIZONTAL_CATCHUP_FULL_PX = 560f
    private const val HORIZONTAL_CATCHUP_MAX_EXTRA_SPEED = 0.55f
    private const val HIGH_PITCH_RENDER_BOOST_START_DEG = 20f
    private const val HIGH_PITCH_RENDER_BOOST_FULL_DEG = 28f
    private const val HIGH_PITCH_RENDER_BOOST_DISTANCE_START_PX = 160f
    private const val HIGH_PITCH_RENDER_BOOST_DISTANCE_FULL_PX = 760f
    private const val HIGH_PITCH_RENDER_MAX_EXTRA_SPEED = 2.2f

    fun moveTowardTarget(
        currentX: Float,
        currentY: Float,
        targetX: Float,
        targetY: Float,
        deltaSeconds: Float,
        cursorMovementSpeed: Float,
        pitch: Float,
    ): PointF {
        val dx = targetX - currentX
        val dy = targetY - currentY
        val distance = sqrt((dx * dx) + (dy * dy))
        if (distance <= 1.0f || deltaSeconds <= 0f) {
            return PointF(targetX, targetY)
        }

        val highPitchProgress = CursorNormalizationMath.normalizeRange(
            value = pitch,
            start = HIGH_PITCH_RENDER_BOOST_START_DEG,
            end = HIGH_PITCH_RENDER_BOOST_FULL_DEG
        )
        val longDistanceProgress = CursorNormalizationMath.normalizeRange(
            value = distance,
            start = HIGH_PITCH_RENDER_BOOST_DISTANCE_START_PX,
            end = HIGH_PITCH_RENDER_BOOST_DISTANCE_FULL_PX
        )
        val highPitchSpeedScale = 1f +
            (HIGH_PITCH_RENDER_MAX_EXTRA_SPEED * highPitchProgress * longDistanceProgress)
        val approachProgress = CursorNormalizationMath.normalizeRange(
            value = distance,
            start = APPROACH_SLOWDOWN_START_PX,
            end = APPROACH_SLOWDOWN_FULL_PX
        )
        val approachSpeedScale = MIN_APPROACH_SPEED_SCALE +
            ((1f - MIN_APPROACH_SPEED_SCALE) * approachProgress)
        val acquisitionProgress = CursorNormalizationMath.normalizeRange(
            value = distance,
            start = ACQUISITION_BOOST_START_PX,
            end = ACQUISITION_BOOST_FULL_PX
        )
        val acquisitionSpeedScale = 1f + (ACQUISITION_MAX_EXTRA_SPEED * acquisitionProgress)
        val horizontalGap = abs(dx)
        val verticalGap = abs(dy)
        val horizontalIntent = horizontalGap >= verticalGap * 0.55f
        val horizontalCatchupProgress = if (horizontalIntent) {
            CursorNormalizationMath.normalizeRange(
                value = horizontalGap,
                start = HORIZONTAL_CATCHUP_START_PX,
                end = HORIZONTAL_CATCHUP_FULL_PX
            )
        } else {
            0f
        }
        val horizontalCatchupScale = 1f + (HORIZONTAL_CATCHUP_MAX_EXTRA_SPEED * horizontalCatchupProgress)
        val maxStep = mapCursorSpeedToPixelsPerSecond(cursorMovementSpeed) *
            RAW_CURSOR_SPEED_SCALE *
            approachSpeedScale *
            acquisitionSpeedScale *
            horizontalCatchupScale *
            highPitchSpeedScale *
            deltaSeconds

        if (distance <= maxStep) {
            return PointF(targetX, targetY)
        }

        val ratio = maxStep / distance
        return PointF(
            currentX + (dx * ratio),
            currentY + (dy * ratio)
        )
    }

    private fun mapCursorSpeedToPixelsPerSecond(speed: Float): Float {
        val clampedSpeed = speed.coerceIn(1.0f, 3.0f)
        return if (clampedSpeed <= 2.0f) {
            320f + ((clampedSpeed - 1.0f) * 580f)
        } else {
            900f + ((clampedSpeed - 2.0f) * 450f)
        }
    }
}

data class CalibrationAssistConfig(
    val targetX: Float,
    val targetY: Float,
    val activationRadiusPx: Float,
    val prisonHalfSizePx: Float,
    val magnetStrength: Float,
)

/**
 * Mapping/constraint khusus mode kalibrasi agar cursor bisa snap ke target.
 */
class CalibrationCursorAssist {
    private var config: CalibrationAssistConfig? = null
    private var isPrisonEngaged = false

    var isEngaged: Boolean = false
        private set

    fun setTarget(
        targetX: Float,
        targetY: Float,
        activationRadiusPx: Float,
        prisonHalfSizePx: Float,
        magnetStrength: Float,
    ) {
        config = CalibrationAssistConfig(
            targetX = targetX,
            targetY = targetY,
            activationRadiusPx = activationRadiusPx.coerceAtLeast(1f),
            prisonHalfSizePx = prisonHalfSizePx.coerceAtLeast(1f),
            magnetStrength = magnetStrength.coerceIn(0f, 0.95f)
        )
        isEngaged = false
        isPrisonEngaged = false
    }

    fun clear() {
        config = null
        isEngaged = false
        isPrisonEngaged = false
    }

    fun forceEngageTarget() {
        if (config == null) return
        isEngaged = true
        isPrisonEngaged = true
    }

    fun apply(
        gaze: PointF,
        isCalibrationActive: Boolean,
        screenWidth: Int,
        screenHeight: Int,
    ): PointF {
        if (!isCalibrationActive) return gaze
        val assist = config ?: return gaze
        if (isEngaged) {
            return PointF(assist.targetX, assist.targetY)
        }

        if (shouldTeleportToCalibrationTarget(gaze, assist, screenWidth, screenHeight)) {
            isEngaged = true
            isPrisonEngaged = true
            return PointF(assist.targetX, assist.targetY)
        }

        return gaze
    }

    fun clampTopLeftToPrison(
        currentTopLeftX: Float,
        currentTopLeftY: Float,
        cursorWidth: Int,
        cursorHeight: Int,
        isCalibrationActive: Boolean,
    ): PointF {
        if (!isCalibrationActive || !isPrisonEngaged) {
            return PointF(currentTopLeftX, currentTopLeftY)
        }

        val assist = config ?: return PointF(currentTopLeftX, currentTopLeftY)
        val safeCursorWidth = cursorWidth.takeIf { it > 0 } ?: return PointF(currentTopLeftX, currentTopLeftY)
        val safeCursorHeight = cursorHeight.takeIf { it > 0 } ?: return PointF(currentTopLeftX, currentTopLeftY)

        val currentCenterX = currentTopLeftX + (safeCursorWidth / 2f)
        val currentCenterY = currentTopLeftY + (safeCursorHeight / 2f)

        if (!isPrisonEngaged) {
            val isInsidePrison =
                abs(currentCenterX - assist.targetX) <= assist.prisonHalfSizePx &&
                    abs(currentCenterY - assist.targetY) <= assist.prisonHalfSizePx

            if (!isInsidePrison) {
                return PointF(currentTopLeftX, currentTopLeftY)
            }

            isPrisonEngaged = true
            isEngaged = true
        }

        val clampedCenterX = currentCenterX.coerceIn(
            assist.targetX - assist.prisonHalfSizePx,
            assist.targetX + assist.prisonHalfSizePx
        )
        val clampedCenterY = currentCenterY.coerceIn(
            assist.targetY - assist.prisonHalfSizePx,
            assist.targetY + assist.prisonHalfSizePx
        )

        return PointF(
            clampedCenterX - (safeCursorWidth / 2f),
            clampedCenterY - (safeCursorHeight / 2f)
        )
    }

    private fun shouldTeleportToCalibrationTarget(
        gaze: PointF,
        assist: CalibrationAssistConfig,
        screenWidth: Int,
        screenHeight: Int,
    ): Boolean {
        val dxToTarget = gaze.x - assist.targetX
        val dyToTarget = gaze.y - assist.targetY
        val directDistance = sqrt((dxToTarget * dxToTarget) + (dyToTarget * dyToTarget))
        if (directDistance <= assist.activationRadiusPx) {
            return true
        }

        val centerX = screenWidth / 2f
        val centerY = screenHeight / 2f
        val targetOffsetX = assist.targetX - centerX
        val targetOffsetY = assist.targetY - centerY
        val isCenterTarget =
            abs(targetOffsetX) <= assist.prisonHalfSizePx &&
                abs(targetOffsetY) <= assist.prisonHalfSizePx

        val normalizedGazeX = gaze.x / screenWidth.coerceAtLeast(1)
        val normalizedGazeY = gaze.y / screenHeight.coerceAtLeast(1)

        if (isCenterTarget) {
            return abs(normalizedGazeX - 0.5f) <= 0.24f &&
                abs(normalizedGazeY - 0.5f) <= 0.24f
        }

        val horizontalZoneMatches = when {
            targetOffsetX > assist.prisonHalfSizePx -> normalizedGazeX >= 0.42f
            targetOffsetX < -assist.prisonHalfSizePx -> normalizedGazeX <= 0.58f
            else -> abs(normalizedGazeX - 0.5f) <= 0.24f
        }

        val verticalZoneMatches = when {
            targetOffsetY > assist.prisonHalfSizePx -> normalizedGazeY >= 0.52f
            targetOffsetY < -assist.prisonHalfSizePx -> normalizedGazeY <= 0.48f
            else -> abs(normalizedGazeY - 0.5f) <= 0.24f
        }

        return horizontalZoneMatches && verticalZoneMatches
    }
}

/**
 * Normalisasi raw cursor saat pitch tinggi sebelum cursor target dihitung.
 */
object RawHighPitchCursorCompensator {
    fun compensate(
        rawGaze: PointF,
        pitch: Float,
        yaw: Float,
        roll: Float,
        faceDistanceCm: Float,
        screenWidth: Float,
        screenHeight: Float,
        isCalibrationActive: Boolean,
    ): PointF {
        if (isCalibrationActive ||
            screenWidth <= 0f ||
            screenHeight <= 0f ||
            !RealWorldNormalize.ENABLE_ALL_PHYSICS_MODIFIERS ||
            !RealWorldNormalize.ENABLE_RAW_HIGH_PITCH_COMPENSATION
        ) {
            return rawGaze
        }

        val effectivePitch = CursorNormalizationMath.capAt(
            pitch,
            RealWorldNormalize.RAW_HIGH_PITCH_MAX_EFFECTIVE
        )
        val pitchProgress = CursorNormalizationMath.normalizeRange(
            value = effectivePitch,
            start = RealWorldNormalize.RAW_HIGH_PITCH_START,
            end = RealWorldNormalize.RAW_HIGH_PITCH_FULL
        )
        if (pitchProgress <= 0f) {
            return LapPostureCursorCompensator.compensate(
                rawGaze = rawGaze,
                pitch = pitch,
                yaw = yaw,
                roll = roll,
                faceDistanceCm = faceDistanceCm,
                screenWidth = screenWidth,
                screenHeight = screenHeight
            )
        }

        val highPitchProgress = CursorNormalizationMath.normalizeRange(
            value = effectivePitch,
            start = RealWorldNormalize.RAW_HIGH_PITCH_EXTRA_START,
            end = RealWorldNormalize.RAW_HIGH_PITCH_EXTRA_FULL
        )
        val rightShiftRatio = RealWorldNormalize.RAW_HIGH_PITCH_RIGHT_SHIFT_RATIO +
            (RealWorldNormalize.RAW_HIGH_PITCH_EXTRA_RIGHT_SHIFT_RATIO * highPitchProgress)
        val downShiftRatio = RealWorldNormalize.RAW_HIGH_PITCH_DOWN_SHIFT_RATIO +
            (RealWorldNormalize.RAW_HIGH_PITCH_EXTRA_DOWN_SHIFT_RATIO * highPitchProgress)
        val leftReachFade = CursorNormalizationMath.normalizeRange(
            value = rawGaze.x / screenWidth.coerceAtLeast(1f),
            start = RealWorldNormalize.RAW_HIGH_PITCH_LEFT_FADE_START_RATIO,
            end = RealWorldNormalize.RAW_HIGH_PITCH_LEFT_FADE_FULL_RATIO
        ).coerceAtLeast(RealWorldNormalize.RAW_HIGH_PITCH_EDGE_FADE_MIN * highPitchProgress)
        val topReachFade = CursorNormalizationMath.normalizeRange(
            value = rawGaze.y / screenHeight.coerceAtLeast(1f),
            start = RealWorldNormalize.RAW_HIGH_PITCH_TOP_FADE_START_RATIO,
            end = RealWorldNormalize.RAW_HIGH_PITCH_TOP_FADE_FULL_RATIO
        ).coerceAtLeast(RealWorldNormalize.RAW_HIGH_PITCH_EDGE_FADE_MIN * highPitchProgress)

        val highPitchAdjusted = PointF(
            rawGaze.x + (screenWidth * rightShiftRatio * pitchProgress * leftReachFade),
            rawGaze.y + (screenHeight * downShiftRatio * pitchProgress * topReachFade)
        )

        return LapPostureCursorCompensator.compensate(
            rawGaze = highPitchAdjusted,
            pitch = pitch,
            yaw = yaw,
            roll = roll,
            faceDistanceCm = faceDistanceCm,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )
    }
}

/**
 * Koreksi khusus untuk skenario HP di pangkuan: pitch tinggi, wajah relatif jauh,
 * dan raw gaze cenderung menyempit/tertarik ke kiri-atas.
 */
object LapPostureCursorCompensator {
    private var smoothedStrength = 0f

    data class State(
        val strength: Float,
        val pitchProgress: Float,
        val distanceProgress: Float,
        val orientationGate: Float,
    )

    private var currentState = State(
        strength = 0f,
        pitchProgress = 0f,
        distanceProgress = 0f,
        orientationGate = 1f,
    )

    fun getCurrentState(): State = currentState

    fun compensate(
        rawGaze: PointF,
        pitch: Float,
        yaw: Float,
        roll: Float,
        faceDistanceCm: Float,
        screenWidth: Float,
        screenHeight: Float,
    ): PointF {
        if (!RealWorldNormalize.ENABLE_LAP_POSTURE_CURSOR_COMPENSATION ||
            screenWidth <= 0f ||
            screenHeight <= 0f
        ) {
            currentState = State(
                strength = 0f,
                pitchProgress = 0f,
                distanceProgress = 0f,
                orientationGate = 1f,
            )
            smoothedStrength = 0f
            return rawGaze
        }

        val effectivePitch = pitch.coerceAtMost(RealWorldNormalize.LAP_POSTURE_PITCH_MAX_EFFECTIVE)
        val pitchProgress = CursorNormalizationMath.normalizeRange(
            value = effectivePitch,
            start = RealWorldNormalize.LAP_POSTURE_PITCH_START,
            end = RealWorldNormalize.LAP_POSTURE_PITCH_FULL
        )
        val releaseProgress = CursorNormalizationMath.normalizeRange(
            value = effectivePitch,
            start = RealWorldNormalize.LAP_POSTURE_PITCH_RELEASE,
            end = RealWorldNormalize.LAP_POSTURE_PITCH_START
        )
        if (pitchProgress <= 0f && releaseProgress <= 0f && smoothedStrength <= RealWorldNormalize.LAP_POSTURE_MIN_ACTIVE_STRENGTH) {
            return rawGaze
        }

        val rollPenalty = CursorNormalizationMath.normalizeRange(
            value = abs(roll),
            start = RealWorldNormalize.LAP_POSTURE_ROLL_GATE_START,
            end = RealWorldNormalize.LAP_POSTURE_ROLL_GATE_FULL
        ) * RealWorldNormalize.LAP_POSTURE_ROLL_GATE_REDUCTION
        val yawPenalty = CursorNormalizationMath.normalizeRange(
            value = abs(yaw),
            start = RealWorldNormalize.LAP_POSTURE_YAW_GATE_START,
            end = RealWorldNormalize.LAP_POSTURE_YAW_GATE_FULL
        ) * RealWorldNormalize.LAP_POSTURE_YAW_GATE_REDUCTION
        val orientationGate = (1f - rollPenalty - yawPenalty).coerceIn(
            RealWorldNormalize.LAP_POSTURE_MIN_ORIENTATION_GATE,
            1f
        )
        val distanceProgress = CursorNormalizationMath.normalizeRange(
            value = faceDistanceCm,
            start = RealWorldNormalize.LAP_POSTURE_DISTANCE_START_CM,
            end = RealWorldNormalize.LAP_POSTURE_DISTANCE_FULL_CM
        )
        val targetStrength = (pitchProgress * orientationGate).coerceIn(0f, 1f)
        val transitionAlpha = if (targetStrength >= smoothedStrength) {
            RealWorldNormalize.LAP_POSTURE_ENTER_ALPHA
        } else {
            RealWorldNormalize.LAP_POSTURE_EXIT_ALPHA
        }.coerceIn(0.01f, 1f)
        smoothedStrength += (targetStrength - smoothedStrength) * transitionAlpha
        if (targetStrength <= 0f && releaseProgress > 0f) {
            smoothedStrength = smoothedStrength.coerceAtLeast(
                releaseProgress * RealWorldNormalize.LAP_POSTURE_MIN_ACTIVE_STRENGTH
            )
        }
        currentState = State(
            strength = smoothedStrength.coerceIn(0f, 1f),
            pitchProgress = pitchProgress,
            distanceProgress = distanceProgress,
            orientationGate = orientationGate,
        )
        if (smoothedStrength <= RealWorldNormalize.LAP_POSTURE_MIN_ACTIVE_STRENGTH) {
            smoothedStrength = 0f
            currentState = currentState.copy(strength = 0f)
            return rawGaze
        }

        val strength = smoothedStrength.coerceIn(0f, 1f)
        val distanceAssist = strength * distanceProgress

        val centerX = screenWidth / 2f
        val centerY = screenHeight / 2f
        val xGain = 1f +
            (RealWorldNormalize.LAP_POSTURE_X_RANGE_GAIN * strength) +
            (RealWorldNormalize.LAP_POSTURE_DISTANCE_X_GAIN * distanceAssist)
        val yGain = 1f +
            (RealWorldNormalize.LAP_POSTURE_Y_RANGE_GAIN * strength) +
            (RealWorldNormalize.LAP_POSTURE_DISTANCE_Y_GAIN * distanceAssist)

        val expandedX = centerX + ((rawGaze.x - centerX) * xGain)
        val expandedY = centerY + ((rawGaze.y - centerY) * yGain)

        val rightBiasPx = screenWidth * RealWorldNormalize.LAP_POSTURE_RIGHT_BIAS_RATIO * strength
        val downBiasPx = screenHeight * RealWorldNormalize.LAP_POSTURE_DOWN_BIAS_RATIO * strength

        return PointF(
            expandedX + rightBiasPx,
            expandedY + downBiasPx
        )
    }
}

internal object AdaptiveHighlightCursorMapper {
    private const val MIN_ACQUIRE_DWELL_MS = 65L
    private const val MAX_ACQUIRE_DWELL_MS = 145L
    private const val MIN_RELEASE_DWELL_MS = 80L
    private const val MAX_RELEASE_DWELL_MS = 180L
    private const val CENTER_LOCK_PULL_MIN = 0.34f
    private const val CENTER_LOCK_PULL_MAX = 0.66f
    private const val TARGET_DAMPING_MIN = 0.38f
    private const val TARGET_DAMPING_MAX = 0.68f
    private const val LOCK_ENTRY_RADIUS_RATIO = 0.82f
    private const val LOCK_ENTRY_RADIUS_MIN_PX = 64f
    private const val LOCK_ENTRY_RADIUS_MAX_PX = 190f
    private const val LOCK_RELEASE_MARGIN_RATIO = 0.42f
    private const val LOCK_RELEASE_MARGIN_MIN_PX = 34f
    private const val LOCK_RELEASE_MARGIN_MAX_PX = 118f
    private const val DECISIVE_SWITCH_DISTANCE_RATIO = 0.72f
    private const val DECISIVE_SWITCH_DISTANCE_MIN_PX = 48f
    private const val DECISIVE_SWITCH_DISTANCE_MAX_PX = 142f

    enum class DecisionState {
        FREE,
        ACQUIRING,
        LOCKED,
    }

    private var lastHighlightRect: CursorMagnetRect? = null
    private var lastMappedPoint: PointF? = null
    private var candidateRect: CursorMagnetRect? = null
    private var candidateSinceMs = 0L
    private var releaseSinceMs = 0L
    private var state = DecisionState.FREE

    fun map(
        center: PointF,
        accessibilityService: AccessibilityServiceModule?,
        screenWidth: Int,
        screenHeight: Int,
        smoothness: Float,
        nowMs: Long,
        preferActiveHighlight: Boolean = false,
        useStickyLock: Boolean = false,
    ): PointF {
        val candidate = accessibilityService?.resolveCursorMagnetTarget(
            x = center.x,
            y = center.y,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            anchorCursorX = center.x,
            anchorCursorY = center.y,
            useStickyLock = useStickyLock,
            preferActiveHighlight = preferActiveHighlight,
        ) ?: return reset(center)

        val rect = candidate.rect
        val acquireDwellMs = lerp(MAX_ACQUIRE_DWELL_MS.toFloat(), MIN_ACQUIRE_DWELL_MS.toFloat(), smoothness).toLong()
        val releaseDwellMs = lerp(MIN_RELEASE_DWELL_MS.toFloat(), MAX_RELEASE_DWELL_MS.toFloat(), smoothness).toLong()
        val lockEntryRadius = computeRadius(
            rect = rect,
            ratio = LOCK_ENTRY_RADIUS_RATIO,
            minPx = LOCK_ENTRY_RADIUS_MIN_PX,
            maxPx = LOCK_ENTRY_RADIUS_MAX_PX
        )
        val canAcquire = candidate.containsCursor || distanceToCenter(center, rect) <= lockEntryRadius
        if (!canAcquire && state != DecisionState.LOCKED) {
            return reset(center)
        }

        val isSameHighlight = isSameRect(lastHighlightRect, rect)
        if (!isSameCandidate(candidateRect, rect)) {
            candidateRect = rect
            candidateSinceMs = nowMs
        }

        if (state != DecisionState.LOCKED) {
            state = DecisionState.ACQUIRING
            if (candidate.containsCursor || nowMs - candidateSinceMs >= acquireDwellMs) {
                state = DecisionState.LOCKED
                lastHighlightRect = rect
                releaseSinceMs = 0L
            } else {
                return mapApproach(center, candidate, smoothness)
            }
        }

        val switchCandidate = state == DecisionState.LOCKED &&
            !isSameHighlight &&
            distanceToCenter(center, rect) <= computeRadius(
                rect = rect,
                ratio = DECISIVE_SWITCH_DISTANCE_RATIO,
                minPx = DECISIVE_SWITCH_DISTANCE_MIN_PX,
                maxPx = DECISIVE_SWITCH_DISTANCE_MAX_PX
            )
        if (switchCandidate) {
            lastHighlightRect = rect
            lastMappedPoint = null
            releaseSinceMs = 0L
        }

        val activeRect = lastHighlightRect ?: rect
        val wantsRelease = isOutsideReleaseZone(center, activeRect)
        if (wantsRelease) {
            if (releaseSinceMs == 0L) {
                releaseSinceMs = nowMs
            }
            if (nowMs - releaseSinceMs >= releaseDwellMs) {
                return reset(center)
            }
        } else {
            releaseSinceMs = 0L
        }

        return mapLocked(center, activeRect, smoothness)
    }

    fun getDecisionState(): DecisionState {
        return state
    }

    fun getDecisionStateName(): String {
        return state.name
    }

    fun resetState(center: PointF = PointF(0f, 0f)) {
        reset(center)
    }

    private fun mapApproach(
        center: PointF,
        candidate: CursorMagnetCandidate,
        smoothness: Float,
    ): PointF {
        val mapped = CursorMagnetMath.applyMagnet(
            cursorX = center.x,
            cursorY = center.y,
            candidate = candidate,
        )
        val pull = lerp(0.42f, 0.22f, smoothness)
        return PointF(
            lerp(center.x, mapped.first, pull),
            lerp(center.y, mapped.second, pull),
        )
    }

    private fun mapLocked(
        center: PointF,
        rect: CursorMagnetRect,
        smoothness: Float,
    ): PointF {
        val candidate = CursorMagnetCandidate(
            rect = rect,
            containsCursor = rect.contains(center.x, center.y),
            distancePx = distanceToRect(center, rect),
        )
        val mapped = CursorMagnetMath.applyMagnet(
            cursorX = center.x,
            cursorY = center.y,
            candidate = candidate,
        )
        val lockPull = lerp(CENTER_LOCK_PULL_MIN, CENTER_LOCK_PULL_MAX, smoothness)
        val dampingAlpha = lerp(TARGET_DAMPING_MAX, TARGET_DAMPING_MIN, smoothness)
        val centerHeldPoint = PointF(
            lerp(mapped.first, rect.centerX(), lockPull),
            lerp(mapped.second, rect.centerY(), lockPull),
        )
        val dampedPoint = lastMappedPoint?.let {
            PointF(
                lerp(it.x, centerHeldPoint.x, dampingAlpha),
                lerp(it.y, centerHeldPoint.y, dampingAlpha),
            )
        } ?: centerHeldPoint
        val boundedPoint = PointF(
            dampedPoint.x.coerceIn(rect.left.toFloat(), rect.right.toFloat()),
            dampedPoint.y.coerceIn(rect.top.toFloat(), rect.bottom.toFloat()),
        )
        lastHighlightRect = rect
        lastMappedPoint = boundedPoint
        return boundedPoint
    }

    private fun reset(center: PointF): PointF {
        lastHighlightRect = null
        lastMappedPoint = null
        candidateRect = null
        candidateSinceMs = 0L
        releaseSinceMs = 0L
        state = DecisionState.FREE
        return center
    }

    private fun isSameRect(first: CursorMagnetRect?, second: CursorMagnetRect): Boolean {
        return first?.left == second.left &&
            first.top == second.top &&
            first.right == second.right &&
            first.bottom == second.bottom
    }

    private fun isSameCandidate(first: CursorMagnetRect?, second: CursorMagnetRect): Boolean {
        return isSameRect(first, second)
    }

    private fun isOutsideReleaseZone(center: PointF, rect: CursorMagnetRect): Boolean {
        val margin = computeRadius(
            rect = rect,
            ratio = LOCK_RELEASE_MARGIN_RATIO,
            minPx = LOCK_RELEASE_MARGIN_MIN_PX,
            maxPx = LOCK_RELEASE_MARGIN_MAX_PX
        )
        return center.x < rect.left - margin ||
            center.x > rect.right + margin ||
            center.y < rect.top - margin ||
            center.y > rect.bottom + margin
    }

    private fun computeRadius(
        rect: CursorMagnetRect,
        ratio: Float,
        minPx: Float,
        maxPx: Float,
    ): Float {
        return (maxOf(rect.width, rect.height) * ratio).coerceIn(minPx, maxPx)
    }

    private fun distanceToCenter(center: PointF, rect: CursorMagnetRect): Float {
        val dx = center.x - rect.centerX()
        val dy = center.y - rect.centerY()
        return sqrt((dx * dx) + (dy * dy))
    }

    private fun distanceToRect(center: PointF, rect: CursorMagnetRect): Float {
        val dx = when {
            center.x < rect.left -> rect.left - center.x
            center.x > rect.right -> center.x - rect.right
            else -> 0f
        }
        val dy = when {
            center.y < rect.top -> rect.top - center.y
            center.y > rect.bottom -> center.y - rect.bottom
            else -> 0f
        }
        return sqrt((dx * dx) + (dy * dy))
    }

    private fun lerp(start: Float, end: Float, progress: Float): Float {
        return start + ((end - start) * progress.coerceIn(0f, 1f))
    }
}
