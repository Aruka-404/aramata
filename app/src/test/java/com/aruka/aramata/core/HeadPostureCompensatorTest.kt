package com.aruka.aramata.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadPostureCompensatorTest {

    @Test
    fun resetTransientState_clearsFilteredPose() {
        HeadPostureCompensator.resetTransientState()
        HeadPostureCompensator.observePose(10f, 2f, 68f)

        HeadPostureCompensator.resetTransientState()

        assertNull(HeadPostureCompensator.getFilteredPose())
    }

    @Test
    fun relativePitch_usesWorkingBaseline() {
        HeadPostureCompensator.resetTransientState()
        HeadPostureCompensator.applyWorkingBaseline(
            currentPitch = 3f,
            currentYaw = 0f,
            currentRoll = 0f,
            faceDistance = 60f
        )

        HeadPostureCompensator.observePose(10f, 0f, 4f)

        assertEquals(7f, HeadPostureCompensator.getRelativePitch(10f), 0.001f)
    }

    @Test
    fun pitchStabilizerProgress_respectsThreshold() {
        assertEquals(0f, HeadPostureCompensator.getPitchStabilizerProgress(5f), 0.001f)
        assertTrue(HeadPostureCompensator.getPitchStabilizerProgress(14f) > 0f)
    }

    @Test
    fun screenPose_projectionUsesRelativeRollWithoutShrinkingReach() {
        HeadPostureCompensator.resetTransientState()
        HeadPostureCompensator.applyWorkingBaseline(
            currentPitch = 0f,
            currentYaw = 0f,
            currentRoll = 0f,
            faceDistance = 60f
        )

        val pose = HeadPostureCompensator.getRelativeScreenPose(
            rawPitch = 10f,
            rawYaw = 0f,
            rawRoll = 72f
        )

        assertTrue(kotlin.math.abs(pose.horizontal) > 4f)
        assertTrue(kotlin.math.abs(pose.vertical) < 9f)
    }
}
