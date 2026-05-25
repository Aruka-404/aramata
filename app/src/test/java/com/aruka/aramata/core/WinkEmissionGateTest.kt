package com.aruka.aramata.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WinkEmissionGateTest {

    @Test
    fun repeatedSameWink_rearmsAfterClosingEyeReopens() {
        val gate = WinkEmissionGate()

        assertTrue(gate.shouldEmit(leftWink(timestampMs = 1_000L, rapidClosureActive = true)))
        assertFalse(
            gate.shouldEmit(
                WinkEmissionInputs(
                    gesture = WinkGateGesture.NONE,
                    timestampMs = 1_120L,
                    leftOpenProbability = 0.62f,
                    rightOpenProbability = 0.33f,
                    leftClosedProbability = 0.24f,
                    rightClosedProbability = 0.55f
                )
            )
        )
        assertTrue(gate.shouldEmit(leftWink(timestampMs = 1_260L, rapidClosureActive = true)))
    }

    @Test
    fun sustainedSameWink_doesNotRetriggerWithoutFreshClosure() {
        val gate = WinkEmissionGate()

        assertTrue(gate.shouldEmit(leftWink(timestampMs = 1_000L, rapidClosureActive = true)))
        assertFalse(gate.shouldEmit(leftWink(timestampMs = 1_520L, rapidClosureActive = false)))
    }

    @Test
    fun missedNeutralFrame_canRetriggerAfterFreshRapidClosure() {
        val gate = WinkEmissionGate()

        assertTrue(gate.shouldEmit(leftWink(timestampMs = 1_000L, rapidClosureActive = true)))
        assertTrue(gate.shouldEmit(leftWink(timestampMs = 1_520L, rapidClosureActive = true)))
    }

    private fun leftWink(
        timestampMs: Long,
        rapidClosureActive: Boolean
    ): WinkEmissionInputs {
        return WinkEmissionInputs(
            gesture = WinkGateGesture.LEFT_WINK,
            timestampMs = timestampMs,
            leftOpenProbability = 0.18f,
            rightOpenProbability = 0.82f,
            leftClosedProbability = 0.84f,
            rightClosedProbability = 0.18f,
            leftRapidClosureActive = rapidClosureActive,
            rightRapidClosureActive = false
        )
    }
}
