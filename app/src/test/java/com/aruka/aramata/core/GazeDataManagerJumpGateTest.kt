package com.aruka.aramata.core

import org.junit.Assert.assertEquals
import org.junit.Test

class GazeDataManagerJumpGateTest {

    @Test
    fun isolatedLargeJump_doesNotTeleportCursor() {
        prepareStableFilter()

        GazeDataManager.updateGazePoint(500f, 1000f)
        val stablePoint = GazeDataManager.getCurrentGazePoint()

        GazeDataManager.updateGazePoint(1500f, 3000f)
        val afterSpike = GazeDataManager.getCurrentGazePoint()

        assertEquals(stablePoint.x, afterSpike.x, 0.001f)
        assertEquals(stablePoint.y, afterSpike.y, 0.001f)
    }

    private fun prepareStableFilter() {
        GazeDataManager.updateScreenDimensions(1000f, 2000f)
        GazeDataManager.configureStability(
            emaAlpha = 0.5f,
            minMovementThreshold = 1f,
            updateInterval = 0L
        )
        GazeDataManager.reset()
        GazeDataManager.updateScreenDimensions(1000f, 2000f)
    }
}
