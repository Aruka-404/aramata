package com.aruka.aramata.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorMagnetMathTest {

    @Test
    fun nearbyCandidate_remainsWithinHighlightRange() {
        val rect = CursorMagnetRect(100, 100, 200, 200)
        val candidate = CursorMagnetCandidate(
            rect = rect,
            containsCursor = false,
            distancePx = 70f,
        )

        assertTrue(CursorMagnetMath.isCandidateWithinHighlightRange(candidate))
    }

    @Test
    fun distantCandidate_fallsOutsideHighlightRange() {
        val rect = CursorMagnetRect(100, 100, 200, 200)
        val candidate = CursorMagnetCandidate(
            rect = rect,
            containsCursor = false,
            distancePx = 260f,
        )

        assertFalse(CursorMagnetMath.isCandidateWithinHighlightRange(candidate))
    }

    @Test
    fun smallTargetNearCenter_snapsToTargetCenter() {
        val rect = CursorMagnetRect(100, 100, 164, 164)
        val centerX = rect.centerX()
        val centerY = rect.centerY()

        val magnetized = CursorMagnetMath.applyMagnet(
            cursorX = centerX + 6f,
            cursorY = centerY - 5f,
            candidate = CursorMagnetCandidate(
                rect = rect,
                containsCursor = true,
                distancePx = 0f,
            )
        )

        assertEquals(centerX, magnetized.first, 0.001f)
        assertEquals(centerY, magnetized.second, 0.001f)
    }

    @Test
    fun cursorAlreadyInsideTarget_stillStabilizesEvenWhenCandidateWasSelectedFromOutside() {
        val rect = CursorMagnetRect(100, 100, 180, 180)
        val centerX = rect.centerX()
        val centerY = rect.centerY()

        val magnetized = CursorMagnetMath.applyMagnet(
            cursorX = centerX + 8f,
            cursorY = centerY + 7f,
            candidate = CursorMagnetCandidate(
                rect = rect,
                containsCursor = false,
                distancePx = 18f,
            )
        )

        assertTrue(magnetized.first < centerX + 8f)
        assertTrue(magnetized.second < centerY + 7f)
    }

    @Test
    fun activeHighlight_isKeptWhenNewCandidateIsOnlySlightlyCloser() {
        val activeRect = CursorMagnetRect(100, 100, 180, 180)
        val nearbyRect = CursorMagnetRect(188, 100, 268, 180)

        val preferred = CursorMagnetMath.preferActiveHighlightCandidate(
            rawCandidate = CursorMagnetCandidate(
                rect = nearbyRect,
                containsCursor = false,
                distancePx = 18f,
            ),
            activeHighlightRect = activeRect,
            selectionX = 184f,
            selectionY = 140f,
            anchorCursorX = 140f,
            anchorCursorY = 140f,
        )

        assertEquals(activeRect, preferred?.rect)
    }

    @Test
    fun activeHighlight_switchesWhenNewCandidateIsDecisive() {
        val activeRect = CursorMagnetRect(100, 100, 180, 180)
        val nearbyRect = CursorMagnetRect(220, 100, 300, 180)

        val preferred = CursorMagnetMath.preferActiveHighlightCandidate(
            rawCandidate = CursorMagnetCandidate(
                rect = nearbyRect,
                containsCursor = true,
                distancePx = 0f,
            ),
            activeHighlightRect = activeRect,
            selectionX = 250f,
            selectionY = 140f,
            anchorCursorX = 140f,
            anchorCursorY = 140f,
        )

        assertEquals(nearbyRect, preferred?.rect)
    }
}
