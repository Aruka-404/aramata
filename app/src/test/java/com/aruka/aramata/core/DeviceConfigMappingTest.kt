package com.aruka.aramata.core

import com.aruka.aramata.normalizer.DeviceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceConfigMappingTest {

    @Test
    fun canvasCenter_mapsToCustomScreenCenter() {
        DeviceConfig.GazeCenterCalibration.clear()
        DeviceConfig.CustomDevice.WIDTH_PIXEL = 1080f
        DeviceConfig.CustomDevice.HEIGHT_PIXEL = 2400f
        DeviceConfig.CustomDevice.WIDTH_CM = DeviceConfig.OriginalDevice.WIDTH_CM
        DeviceConfig.CustomDevice.HEIGHT_CM = DeviceConfig.OriginalDevice.HEIGHT_CM
        DeviceConfig.CustomDevice.CAMERA_X_POS = DeviceConfig.CustomDevice.WIDTH_CM / 2f
        DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR = 1.0f

        val mapped = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = EyeTrackingCore.CANVAS_WIDTH / 2f,
            yhatY = EyeTrackingCore.CANVAS_HEIGHT / 2f,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )

        assertEquals(DeviceConfig.CustomDevice.WIDTH_PIXEL / 2f, mapped.first, 0.01f)
        assertEquals(DeviceConfig.CustomDevice.HEIGHT_PIXEL / 2f, mapped.second, 0.01f)
    }

    @Test
    fun canvasCenter_staysAtScreenCenter_evenWhenPhysicalSizeDiffersFromTrainingDevice() {
        DeviceConfig.GazeCenterCalibration.clear()
        DeviceConfig.CustomDevice.WIDTH_PIXEL = 720f
        DeviceConfig.CustomDevice.HEIGHT_PIXEL = 1612f
        DeviceConfig.CustomDevice.WIDTH_CM = 6.8f
        DeviceConfig.CustomDevice.HEIGHT_CM = 15.2f
        DeviceConfig.CustomDevice.CAMERA_X_POS = DeviceConfig.CustomDevice.WIDTH_CM / 2f
        DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR = 1.0f

        val mapped = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = EyeTrackingCore.CANVAS_WIDTH / 2f,
            yhatY = EyeTrackingCore.CANVAS_HEIGHT / 2f,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )

        assertEquals(DeviceConfig.CustomDevice.WIDTH_PIXEL / 2f, mapped.first, 0.01f)
        assertEquals(DeviceConfig.CustomDevice.HEIGHT_PIXEL / 2f, mapped.second, 0.01f)
    }

    @Test
    fun canvasCorners_expandBeyondCustomScreenBoundsForClamping() {
        DeviceConfig.GazeCenterCalibration.clear()
        DeviceConfig.CustomDevice.WIDTH_PIXEL = 1080f
        DeviceConfig.CustomDevice.HEIGHT_PIXEL = 2400f
        DeviceConfig.CustomDevice.WIDTH_CM = 6.8f
        DeviceConfig.CustomDevice.HEIGHT_CM = 15.2f
        DeviceConfig.CustomDevice.CAMERA_X_POS = 3.4f
        DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR = 1.0f

        val topLeft = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = 0f,
            yhatY = 0f,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )
        val bottomRight = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = EyeTrackingCore.CANVAS_WIDTH,
            yhatY = EyeTrackingCore.CANVAS_HEIGHT,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )

        assertTrue(topLeft.first < 0f)
        assertTrue(topLeft.second < 0f)
        assertTrue(bottomRight.first > DeviceConfig.CustomDevice.WIDTH_PIXEL)
        assertTrue(bottomRight.second > DeviceConfig.CustomDevice.HEIGHT_PIXEL)
    }

    @Test
    fun pointsAboveAndBelowCenter_remainOnCorrectSideOfScreenCenter() {
        DeviceConfig.GazeCenterCalibration.clear()
        DeviceConfig.CustomDevice.WIDTH_PIXEL = 720f
        DeviceConfig.CustomDevice.HEIGHT_PIXEL = 1612f
        DeviceConfig.CustomDevice.WIDTH_CM = 6.8f
        DeviceConfig.CustomDevice.HEIGHT_CM = 15.2f
        DeviceConfig.CustomDevice.CAMERA_X_POS = DeviceConfig.CustomDevice.WIDTH_CM / 2f
        DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR = 1.0f

        val aboveCenter = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = EyeTrackingCore.CANVAS_WIDTH / 2f,
            yhatY = EyeTrackingCore.CANVAS_HEIGHT * 0.35f,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )
        val belowCenter = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = EyeTrackingCore.CANVAS_WIDTH / 2f,
            yhatY = EyeTrackingCore.CANVAS_HEIGHT * 0.65f,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )

        assertTrue(aboveCenter.second < DeviceConfig.CustomDevice.HEIGHT_PIXEL / 2f)
        assertTrue(belowCenter.second > DeviceConfig.CustomDevice.HEIGHT_PIXEL / 2f)
    }

    @Test
    fun calibratedCenterBias_mapsCapturedCenterToScreenCenter() {
        DeviceConfig.GazeCenterCalibration.clear()
        DeviceConfig.CustomDevice.WIDTH_PIXEL = 1080f
        DeviceConfig.CustomDevice.HEIGHT_PIXEL = 2400f
        DeviceConfig.CustomDevice.WIDTH_CM = DeviceConfig.OriginalDevice.WIDTH_CM
        DeviceConfig.CustomDevice.HEIGHT_CM = DeviceConfig.OriginalDevice.HEIGHT_CM
        DeviceConfig.CustomDevice.CAMERA_X_POS = DeviceConfig.CustomDevice.WIDTH_CM / 2f
        DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR = 1.0f

        DeviceConfig.GazeCenterCalibration.setInMemoryBias(normX = 0.08f, normY = 0.22f)

        val sourceCenterX = EyeTrackingCore.CANVAS_WIDTH / 2f
        val sourceCenterY = EyeTrackingCore.CANVAS_HEIGHT / 2f
        val capturedCenterX = sourceCenterX + (sourceCenterX * DeviceConfig.GazeCenterCalibration.centerBiasNormX)
        val capturedCenterY = sourceCenterY + (sourceCenterY * DeviceConfig.GazeCenterCalibration.centerBiasNormY)

        val mapped = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = capturedCenterX,
            yhatY = capturedCenterY,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )

        assertEquals(DeviceConfig.CustomDevice.WIDTH_PIXEL / 2f, mapped.first, 0.01f)
        assertEquals(DeviceConfig.CustomDevice.HEIGHT_PIXEL / 2f, mapped.second, 0.01f)
    }

    @Test
    fun calibratedCenterBias_preservesLeftAndRightReach() {
        DeviceConfig.GazeCenterCalibration.clear()
        DeviceConfig.CustomDevice.WIDTH_PIXEL = 1080f
        DeviceConfig.CustomDevice.HEIGHT_PIXEL = 2400f
        DeviceConfig.CustomDevice.WIDTH_CM = 6.8f
        DeviceConfig.CustomDevice.HEIGHT_CM = 15.2f
        DeviceConfig.CustomDevice.CAMERA_X_POS = 3.4f
        DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR = 1.0f

        DeviceConfig.GazeCenterCalibration.setInMemoryBias(normX = -0.25f, normY = 0f)

        val left = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = 0f,
            yhatY = EyeTrackingCore.CANVAS_HEIGHT / 2f,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )
        val right = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = EyeTrackingCore.CANVAS_WIDTH,
            yhatY = EyeTrackingCore.CANVAS_HEIGHT / 2f,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )

        assertTrue(left.first < 0f)
        assertTrue(right.first > DeviceConfig.CustomDevice.WIDTH_PIXEL)
    }

    @Test
    fun disabledCenterBias_isIgnoredDuringCalibrationFlow() {
        DeviceConfig.GazeCenterCalibration.clear()
        DeviceConfig.CustomDevice.WIDTH_PIXEL = 1080f
        DeviceConfig.CustomDevice.HEIGHT_PIXEL = 2400f
        DeviceConfig.CustomDevice.WIDTH_CM = DeviceConfig.OriginalDevice.WIDTH_CM
        DeviceConfig.CustomDevice.HEIGHT_CM = DeviceConfig.OriginalDevice.HEIGHT_CM
        DeviceConfig.CustomDevice.CAMERA_X_POS = DeviceConfig.CustomDevice.WIDTH_CM / 2f
        DeviceConfig.CustomDevice.FOV_COMPENSATION_FACTOR = 1.0f

        DeviceConfig.GazeCenterCalibration.setInMemoryBias(normX = 0.2f, normY = 0.1f)
        DeviceConfig.GazeCenterCalibration.setBiasEnabled(false)

        val mapped = DeviceConfig.mapToCustomDeviceScreen(
            yhatX = EyeTrackingCore.CANVAS_WIDTH / 2f,
            yhatY = EyeTrackingCore.CANVAS_HEIGHT / 2f,
            sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
            sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
        )

        assertEquals(DeviceConfig.CustomDevice.WIDTH_PIXEL / 2f, mapped.first, 0.01f)
        assertEquals(DeviceConfig.CustomDevice.HEIGHT_PIXEL / 2f, mapped.second, 0.01f)
    }
}
