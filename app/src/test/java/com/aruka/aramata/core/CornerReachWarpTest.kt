package com.aruka.aramata.core

import com.aruka.aramata.normalizer.CornerReachWarp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CornerReachWarpTest {

    @Test
    fun midScreenCoordinates_remainUnchanged() {
        val warped = CornerReachWarp.apply(
            normX = 0.10f,
            normY = -0.05f,
            cameraXRatio = 0.5f
        )

        assertEquals(0.10f, warped.first, 0.0001f)
        assertEquals(-0.05f, warped.second, 0.0001f)
    }

    @Test
    fun rightMiddleAssist_increasesHorizontalReachWithoutChangingY() {
        val warped = CornerReachWarp.apply(
            normX = 0.55f,
            normY = -0.05f,
            cameraXRatio = 0.5f
        )

        assertTrue(warped.first > 0.55f)
        assertEquals(-0.05f, warped.second, 0.0001f)
    }

    @Test
    fun topEdgeStretch_increasesHorizontalReach() {
        val warped = CornerReachWarp.apply(
            normX = 0.60f,
            normY = -0.92f,
            cameraXRatio = 0.5f
        )

        assertTrue(warped.first > 0.60f)
        assertEquals(-0.92f, warped.second, 0.0001f)
    }

    @Test
    fun leftCameraBias_pushesTopEdgeFurtherRight() {
        val centered = CornerReachWarp.apply(
            normX = 0.12f,
            normY = -0.96f,
            cameraXRatio = 0.5f
        )
        val leftCamera = CornerReachWarp.apply(
            normX = 0.12f,
            normY = -0.96f,
            cameraXRatio = 0.12f
        )

        assertTrue(leftCamera.first > centered.first)
    }

    @Test
    fun sideEdgeStretch_increasesHorizontalReach() {
        val warped = CornerReachWarp.apply(
            normX = 0.90f,
            normY = 0.02f,
            cameraXRatio = 0.5f
        )

        assertTrue(warped.first > 0.90f)
        assertEquals(0.02f, warped.second, 0.0001f)
    }

    @Test
    fun bottomEdgeStretch_increasesVerticalReach() {
        val warped = CornerReachWarp.apply(
            normX = 0.08f,
            normY = 0.90f,
            cameraXRatio = 0.5f
        )

        assertEquals(0.08f, warped.first, 0.01f)
        assertTrue(warped.second > 0.90f)
    }

    @Test
    fun bottomEdgeStretch_alsoImprovesHorizontalReach() {
        val neutral = CornerReachWarp.apply(
            normX = 0.72f,
            normY = 0.05f,
            cameraXRatio = 0.5f
        )
        val bottom = CornerReachWarp.apply(
            normX = 0.72f,
            normY = 0.92f,
            cameraXRatio = 0.5f
        )

        assertTrue(neutral.first > 0.72f)
        assertTrue(bottom.first > 0.72f)
        assertTrue(bottom.second > neutral.second)
    }

    @Test
    fun bottomCenterGetsMoreLiftThanBottomEdge() {
        val nearCenter = CornerReachWarp.apply(
            normX = 0.05f,
            normY = 0.88f,
            cameraXRatio = 0.5f
        )
        val nearEdge = CornerReachWarp.apply(
            normX = 0.92f,
            normY = 0.88f,
            cameraXRatio = 0.5f
        )

        assertTrue(nearCenter.second > nearEdge.second)
    }
}
