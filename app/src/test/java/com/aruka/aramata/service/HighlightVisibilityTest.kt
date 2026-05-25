package com.aruka.aramata.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HighlightVisibilityTest {

    @Test
    fun highlightVisible_onlyWhenCursorIsInsideCandidate() {
        val candidate = CursorMagnetCandidate(
            rect = CursorMagnetRect(100, 100, 180, 180),
            containsCursor = true,
            distancePx = 0f,
        )

        assertTrue(shouldDisplayHighlight(candidate))
    }

    @Test
    fun highlightVisible_whenMagnetCandidateIsCloseEnoughForApproach() {
        val candidate = CursorMagnetCandidate(
            rect = CursorMagnetRect(100, 100, 180, 180),
            containsCursor = false,
            distancePx = 24f,
        )

        assertTrue(shouldDisplayHighlight(candidate))
    }

    @Test
    fun highlightHidden_whenMagnetCandidateIsStillTooFarOutside() {
        val candidate = CursorMagnetCandidate(
            rect = CursorMagnetRect(100, 100, 180, 180),
            containsCursor = false,
            distancePx = 48f,
        )

        assertFalse(shouldDisplayHighlight(candidate))
    }

    @Test
    fun highlightHidden_whenNoCandidateExists() {
        assertFalse(shouldDisplayHighlight(null))
    }
}
