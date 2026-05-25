package com.aruka.aramata.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveBlinkDetectorTest {

    @Test
    fun firstClosedOpenPairAfterStaleGap_doesNotTriggerBlink() {
        val detector = AdaptiveBlinkDetector()

        warmUp(detector)
        detector.onFaceMissing(2_200L)

        assertFalse(detector.update(0.08f, 0.10f, 2_300L))
        assertFalse(detector.update(0.96f, 0.94f, 2_380L))
    }

    @Test
    fun detectorRewarmsAfterStaleGap_beforeAcceptingBlinkAgain() {
        val detector = AdaptiveBlinkDetector()

        warmUp(detector)
        detector.onFaceMissing(2_200L)

        assertFalse(detector.update(0.95f, 0.96f, 2_300L))
        assertFalse(detector.update(0.94f, 0.95f, 2_380L))
        assertFalse(detector.update(0.96f, 0.95f, 2_460L))
        assertFalse(detector.update(0.08f, 0.10f, 2_540L))
        assertTrue(detector.update(0.96f, 0.95f, 2_620L))
    }

    private fun warmUp(detector: AdaptiveBlinkDetector) {
        var timestampMs = 0L
        repeat(6) {
            assertFalse(detector.update(0.95f, 0.95f, timestampMs))
            timestampMs += 80L
        }
    }
}
