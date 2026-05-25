package com.aruka.aramata.core

import org.junit.Assert.assertEquals
import org.junit.Test

class GazeDataManagerPoseInvariantTest {

    @Test
    fun defaultTracking_keepsTargetInvariantAcrossHeadPose() {
        val originalPhysics = RealWorldNormalize.ENABLE_ALL_PHYSICS_MODIFIERS
        val originalCompensation = RealWorldNormalize.ENABLE_POSTURE_INVARIANT_COMPENSATION
        val originalPitchStabilizer = RealWorldNormalize.ENABLE_EXTREME_PITCH_STABILIZER

        try {
            RealWorldNormalize.ENABLE_ALL_PHYSICS_MODIFIERS = true
            RealWorldNormalize.ENABLE_POSTURE_INVARIANT_COMPENSATION = false
            RealWorldNormalize.ENABLE_EXTREME_PITCH_STABILIZER = false

            GazeDataManager.updateScreenDimensions(1000f, 2000f)
            GazeDataManager.configureStability(emaAlpha = 0.5f, minMovementThreshold = 1f, updateInterval = 0L)

            GazeDataManager.reset()
            HeadPostureCompensator.resetTransientState()
            GazeDataManager.updateGazePoint(
                x = 300f,
                y = 700f,
                face = face(pitch = 0f, yaw = 0f, roll = 0f),
                faceDistance = 60f
            )
            val neutralPoint = GazeDataManager.gazePoint.value

            GazeDataManager.reset()
            HeadPostureCompensator.resetTransientState()
            GazeDataManager.updateGazePoint(
                x = 300f,
                y = 700f,
                face = face(pitch = 24f, yaw = -18f, roll = 37f),
                faceDistance = 60f
            )
            val angledPoint = GazeDataManager.gazePoint.value

            assertEquals(neutralPoint.x, angledPoint.x, 0.001f)
            assertEquals(neutralPoint.y, angledPoint.y, 0.001f)
        } finally {
            RealWorldNormalize.ENABLE_ALL_PHYSICS_MODIFIERS = originalPhysics
            RealWorldNormalize.ENABLE_POSTURE_INVARIANT_COMPENSATION = originalCompensation
            RealWorldNormalize.ENABLE_EXTREME_PITCH_STABILIZER = originalPitchStabilizer
            GazeDataManager.reset()
            HeadPostureCompensator.resetTransientState()
        }
    }

    private fun face(
        pitch: Float,
        yaw: Float,
        roll: Float,
    ): FaceDetectionCore.DetectedFace {
        return FaceDetectionCore.DetectedFace().apply {
            orientation.set(pitch, yaw, roll)
        }
    }
}
