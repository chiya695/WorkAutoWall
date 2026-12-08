package com.chiya.workautowall.util

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageSizingTest {

    @Test
    fun smallImageIsNotSampled() {
        assertEquals(1, ImageSizing.sampleSizeToFit(1080, 2400, 8192))
    }

    @Test
    fun exactlyMaxSideIsNotSampled() {
        assertEquals(1, ImageSizing.sampleSizeToFit(8192, 4000, 8192))
    }

    @Test
    fun oversizedImageIsHalvedUntilItFits() {
        // 2 亿像素照片：16320x12240 → /2 = 8160 ≤ 8192
        assertEquals(2, ImageSizing.sampleSizeToFit(16320, 12240, 8192))
        // 最长边 20000 → /4 = 5000
        assertEquals(4, ImageSizing.sampleSizeToFit(3000, 20000, 8192))
    }

    @Test
    fun previewTargetSamplesDown() {
        // 4000x3000 照片按 1080 预览：/4 = 1000
        assertEquals(4, ImageSizing.sampleSizeToFit(4000, 3000, 1080))
    }

    @Test
    fun invalidDimensionsReturnOne() {
        assertEquals(1, ImageSizing.sampleSizeToFit(0, 100, 8192))
        assertEquals(1, ImageSizing.sampleSizeToFit(100, -1, 8192))
        assertEquals(1, ImageSizing.sampleSizeToFit(100, 100, 0))
    }
}
