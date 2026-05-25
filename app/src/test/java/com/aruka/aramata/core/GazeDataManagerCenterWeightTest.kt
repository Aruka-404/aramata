package com.aruka.aramata.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GazeDataManagerCenterWeightTest {

    @Test
    fun centerCalmZone_reachesTopAndBottomCenterThroughVerticalLane() {
        GazeDataManager.updateScreenDimensions(1000f, 2000f)

        val method = GazeDataManager::class.java.getDeclaredMethod(
            "computeCenterStabilityWeight",
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
        )
        method.isAccessible = true

        fun weight(x: Float, y: Float): Float {
            return method.invoke(GazeDataManager, x, y) as Float
        }

        assertEquals(1f, weight(500f, 1000f), 0.001f)
        assertEquals(1f, weight(500f, 0f), 0.001f)
        assertEquals(1f, weight(500f, 2000f), 0.001f)
        assertTrue(weight(0f, 0f) < 0.001f)
    }
}
