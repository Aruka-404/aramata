package com.aruka.aramata.core

import org.junit.Assert.assertEquals
import org.junit.Test

class EyeTrackingCoreModelOutputTest {

    @Test
    fun modelOutputY_keepsRawVerticalDirectionBeforeScreenMapping() {
        val modelTopY = 120f
        val normalizedY = EyeTrackingCore.normalizeModelOutputY(modelTopY)

        assertEquals(modelTopY, normalizedY, 0.001f)
    }
}
