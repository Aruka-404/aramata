package com.aruka.aramata.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import kotlin.math.sqrt

class HighlightStickyLockTest {

    @Test
    fun smallMovement_keepsPreviousHighlightDuringHoldWindow() {
        val lock = HighlightStickyLock(holdDurationMs = 5_000L)
        val left = rect(100, 100, 200, 200)
        val right = rect(220, 100, 320, 200)
        val rects = listOf(left, right)

        val initial = lock.resolve(
            rawCandidate = candidate(left, 150f, 150f),
            rects = rects,
            cursorX = 150f,
            cursorY = 150f,
            nowMs = 0L,
        )
        val jitterTowardsRight = lock.resolve(
            rawCandidate = candidate(right, 215f, 150f),
            rects = rects,
            cursorX = 215f,
            cursorY = 150f,
            nowMs = 1_000L,
        )

        assertNotNull(initial)
        assertEquals(left, jitterTowardsRight?.rect)
    }

    @Test
    fun deliberateExit_switchesHighlightImmediately() {
        val lock = HighlightStickyLock(holdDurationMs = 5_000L)
        val left = rect(100, 100, 200, 200)
        val right = rect(260, 100, 360, 200)
        val rects = listOf(left, right)

        lock.resolve(
            rawCandidate = candidate(left, 150f, 150f),
            rects = rects,
            cursorX = 150f,
            cursorY = 150f,
            nowMs = 0L,
        )
        val deliberateMove = lock.resolve(
            rawCandidate = candidate(right, 300f, 150f),
            rects = rects,
            cursorX = 300f,
            cursorY = 150f,
            nowMs = 800L,
        )

        assertEquals(right, deliberateMove?.rect)
    }

    @Test
    fun holdWindowExpiry_allowsAdjacentSwitch() {
        val lock = HighlightStickyLock(holdDurationMs = 5_000L)
        val left = rect(100, 100, 200, 200)
        val right = rect(220, 100, 320, 200)
        val rects = listOf(left, right)

        lock.resolve(
            rawCandidate = candidate(left, 150f, 150f),
            rects = rects,
            cursorX = 150f,
            cursorY = 150f,
            nowMs = 0L,
        )
        val afterExpiry = lock.resolve(
            rawCandidate = candidate(right, 215f, 150f),
            rects = rects,
            cursorX = 215f,
            cursorY = 150f,
            nowMs = 5_100L,
        )

        assertEquals(right, afterExpiry?.rect)
    }

    @Test
    fun persistentAdjacentCandidate_switchesBeforeHoldTimeout() {
        val lock = HighlightStickyLock(
            holdDurationMs = 3_000L,
            pendingSwitchDurationMs = 180L,
        )
        val left = rect(100, 100, 200, 200)
        val right = rect(220, 100, 320, 200)
        val rects = listOf(left, right)

        lock.resolve(
            rawCandidate = candidate(left, 150f, 150f),
            rects = rects,
            cursorX = 150f,
            cursorY = 150f,
            nowMs = 0L,
        )

        val firstProbe = lock.resolve(
            rawCandidate = candidate(right, 215f, 150f),
            rects = rects,
            cursorX = 215f,
            cursorY = 150f,
            nowMs = 1_000L,
        )
        val committedSwitch = lock.resolve(
            rawCandidate = candidate(right, 215f, 150f),
            rects = rects,
            cursorX = 215f,
            cursorY = 150f,
            nowMs = 1_220L,
        )

        assertEquals(left, firstProbe?.rect)
        assertEquals(right, committedSwitch?.rect)
    }

    private fun rect(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ): CursorMagnetRect {
        return CursorMagnetRect(left, top, right, bottom)
    }

    private fun candidate(
        rect: CursorMagnetRect,
        cursorX: Float,
        cursorY: Float,
    ): CursorMagnetCandidate {
        val dx = when {
            cursorX < rect.left -> rect.left - cursorX
            cursorX > rect.right -> cursorX - rect.right
            else -> 0f
        }
        val dy = when {
            cursorY < rect.top -> rect.top - cursorY
            cursorY > rect.bottom -> cursorY - rect.bottom
            else -> 0f
        }
        return CursorMagnetCandidate(
            rect = rect,
            containsCursor = rect.contains(cursorX, cursorY),
            distancePx = sqrt((dx * dx) + (dy * dy)),
        )
    }
}
