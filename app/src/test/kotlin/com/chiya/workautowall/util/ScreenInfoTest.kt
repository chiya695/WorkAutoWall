package com.chiya.workautowall.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenInfoTest {

    private fun info(desiredW: Int = 1200, xdpi: Float = 460f, ydpi: Float = 460f) =
        ScreenInfo(1200, 2608, 560, xdpi, ydpi, desiredW, 2608)

    @Test
    fun aspectLabelUsesNineAsShortSide() {
        assertEquals("19.6:9", info().aspectLabel)
        assertEquals("16.0:9", ScreenInfo(1080, 1920, 480, 400f, 400f, 0, 0).aspectLabel)
    }

    @Test
    fun diagonalFromDpi() {
        // 1200/460 ≈ 2.609，2608/460 ≈ 5.670 → 对角线 ≈ 6.24
        assertEquals(6.24f, info().diagonalInches!!, 0.01f)
    }

    @Test
    fun diagonalUnknownWhenDpiInvalid() {
        assertNull(info(xdpi = 0f).diagonalInches)
    }

    @Test
    fun parallaxDetection() {
        assertFalse(info(desiredW = 1200).launcherWantsWiderWallpaper)
        assertFalse(info(desiredW = 0).launcherWantsWiderWallpaper)
        assertTrue(info(desiredW = 2400).launcherWantsWiderWallpaper)
    }
}
