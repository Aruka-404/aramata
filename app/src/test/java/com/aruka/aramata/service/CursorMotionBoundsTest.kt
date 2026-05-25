package com.aruka.aramata.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorMotionBoundsTest {

    @Test
    fun edgePadding_isAppliedSymmetricallyAcrossAllSides() {
        val bounds = calculateCursorMotionBounds(
            screenWidth = 720,
            screenHeight = 1612,
            cursorWidth = 56,
            cursorHeight = 56,
            edgePaddingPx = 2f
        )

        assertEquals(2f, bounds.minX + 28f, 0.001f)
        assertEquals(718f, bounds.maxX + 28f, 0.001f)
        assertEquals(2f, bounds.minY + 28f, 0.001f)
        assertEquals(1610f, bounds.maxY + 28f, 0.001f)
    }

    @Test
    fun oversizedCursor_neverProducesInvertedBounds() {
        val bounds = calculateCursorMotionBounds(
            screenWidth = 40,
            screenHeight = 40,
            cursorWidth = 80,
            cursorHeight = 80,
            edgePaddingPx = 2f
        )

        assertTrue(bounds.maxX >= bounds.minX)
        assertTrue(bounds.maxY >= bounds.minY)
    }
}
