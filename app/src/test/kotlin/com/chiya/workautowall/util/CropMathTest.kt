package com.chiya.workautowall.util

import com.chiya.workautowall.util.CropMath.Box
import com.chiya.workautowall.util.CropMath.PixelRect
import com.chiya.workautowall.util.CropMath.Transform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CropMathTest {

    private val eps = 1e-3f

    /** 1200x2608 屏幕比例的裁剪框，放在 View 的 (100, 50) 处 */
    private val frame = Box(100f, 50f, 100f + 600f, 50f + 1304f)

    private fun assertBox(expected: Box, actual: Box) {
        assertEquals(expected.left, actual.left, eps)
        assertEquals(expected.top, actual.top, eps)
        assertEquals(expected.right, actual.right, eps)
        assertEquals(expected.bottom, actual.bottom, eps)
    }

    @Test
    fun defaultCropOfLandscapeImageIsCenteredFullHeight() {
        // 4000x3000 横图放进竖屏框：高度铺满，左右居中
        val t = CropMath.defaultTransform(4000, 3000, frame)
        val crop = CropMath.cropOf(t, 4000, 3000, frame)
        assertEquals(0f, crop.top, eps)
        assertEquals(1f, crop.bottom, eps)
        assertEquals(0.5f, (crop.left + crop.right) / 2f, eps)
        // 选区比例 = 屏幕比例
        assertEquals(1200f / 2608f, crop.width * 4000 / (crop.height * 3000), eps)
    }

    @Test
    fun defaultCropOfTallImageIsCenteredFullWidth() {
        val t = CropMath.defaultTransform(1000, 4000, frame)
        val crop = CropMath.cropOf(t, 1000, 4000, frame)
        assertEquals(0f, crop.left, eps)
        assertEquals(1f, crop.right, eps)
        assertEquals(0.5f, (crop.top + crop.bottom) / 2f, eps)
    }

    @Test
    fun clampPreventsZoomingOutBelowCover() {
        val t = CropMath.clamp(Transform(0.01f, 0f, 0f), 4000, 3000, frame)
        assertEquals(CropMath.coverScale(4000, 3000, frame), t.scale, eps)
    }

    @Test
    fun clampLimitsMaxZoom() {
        val cover = CropMath.coverScale(4000, 3000, frame)
        val t = CropMath.clamp(Transform(cover * 100, 0f, 0f), 4000, 3000, frame)
        assertEquals(cover * CropMath.MAX_ZOOM, t.scale, eps)
    }

    @Test
    fun clampKeepsFrameCovered() {
        val cover = CropMath.coverScale(4000, 3000, frame)
        // 把图片拖得很远：右移、下移
        val t = CropMath.clamp(Transform(cover, 5000f, 5000f), 4000, 3000, frame)
        assertEquals(frame.left, t.tx, eps)
        assertEquals(frame.top, t.ty, eps)
        // 左移、上移
        val t2 = CropMath.clamp(Transform(cover, -50000f, -50000f), 4000, 3000, frame)
        assertEquals(frame.right, t2.tx + 4000 * cover, eps)
        assertEquals(frame.bottom, t2.ty + 3000 * cover, eps)
    }

    @Test
    fun clampSurvivesFloatErrorWhenImageExactlyCoversFrame() {
        // 真机发现（ColorOS 移植包，1080x2400）：点"居中"后图片高度恰好铺满框，
        // 浮点误差使下限 72.00012 > 上限 72.0，coerceIn 抛异常导致崩溃。
        // 按 CropImageView 的布局方式遍历多种 View 尺寸与图片尺寸。
        val padding = 72f
        val aspects = listOf(1080f / 2400f, 1200f / 2608f, 9f / 16f)
        val images = listOf(800 to 1424, 1600 to 2848, 4000 to 3000, 1000 to 4000, 1284 to 2778)
        var checked = 0
        for (aspect in aspects) {
            for ((imageW, imageH) in images) {
                for (viewH in 1200..2200) {
                    val viewW = 1080f
                    val availW = viewW - 2 * padding
                    val availH = viewH - 2 * padding
                    val (frameW, frameH) = if (availW / availH > aspect) {
                        availH * aspect to availH
                    } else {
                        availW to availW / aspect
                    }
                    val left = (viewW - frameW) / 2f
                    val top = (viewH - frameH) / 2f
                    val box = Box(left, top, left + frameW, top + frameH)
                    val t = CropMath.clamp(CropMath.defaultTransform(imageW, imageH, box), imageW, imageH, box)
                    // 图片仍覆盖整个裁剪框（允许浮点误差）
                    assertTrue(t.tx <= box.left + eps && t.tx + imageW * t.scale >= box.right - eps)
                    assertTrue(t.ty <= box.top + eps && t.ty + imageH * t.scale >= box.bottom - eps)
                    checked++
                }
            }
        }
        assertTrue(checked > 0)
    }

    @Test
    fun zoomKeepsFocusPointFixed() {
        val t = Transform(0.5f, 10f, 20f)
        val focusX = 300f
        val focusY = 400f
        // 焦点下的图片坐标
        val imgX = (focusX - t.tx) / t.scale
        val imgY = (focusY - t.ty) / t.scale
        val z = CropMath.zoom(t, 2f, focusX, focusY)
        assertEquals(1f, z.scale, eps)
        assertEquals(focusX, z.tx + imgX * z.scale, eps)
        assertEquals(focusY, z.ty + imgY * z.scale, eps)
    }

    @Test
    fun transformForRoundTripsCrop() {
        val cover = CropMath.coverScale(4000, 3000, frame)
        val original = CropMath.clamp(Transform(cover * 2.5f, -900f, -700f), 4000, 3000, frame)
        val crop = CropMath.cropOf(original, 4000, 3000, frame)
        // 换一个不同大小（同比例）的框恢复，选区应一致
        val otherFrame = Box(0f, 0f, 300f, 652f)
        val restored = CropMath.transformFor(crop, 4000, 3000, otherFrame)
        assertBox(crop, CropMath.cropOf(restored, 4000, 3000, otherFrame))
    }

    @Test
    fun transformForWithDifferentAspectStaysValid() {
        // 保存时是 9:16 的选区，现在换成更瘦长的框：结果仍需铺满且不越界
        val crop = Box(0.2f, 0f, 0.6f, 1f)
        val t = CropMath.transformFor(crop, 4000, 3000, frame)
        val result = CropMath.cropOf(t, 4000, 3000, frame)
        assertTrue(result.left >= 0f && result.right <= 1f)
        assertTrue(result.top >= 0f && result.bottom <= 1f)
        assertEquals(t, CropMath.clamp(t, 4000, 3000, frame))
    }

    @Test
    fun toPixelsRoundsAndClamps() {
        assertEquals(PixelRect(0, 0, 1000, 2000), CropMath.toPixels(Box(0f, 0f, 1f, 1f), 1000, 2000))
        assertEquals(PixelRect(250, 500, 750, 1500), CropMath.toPixels(Box(0.25f, 0.25f, 0.75f, 0.75f), 1000, 2000))
        // 超界与零面积输入也至少得到 1 像素的合法区域
        val degenerate = CropMath.toPixels(Box(1.2f, -0.1f, 1.2f, -0.1f), 1000, 2000)
        assertTrue(degenerate.left in 0 until 1000 && degenerate.width >= 1 && degenerate.right <= 1000)
        assertTrue(degenerate.top in 0 until 2000 && degenerate.height >= 1 && degenerate.bottom <= 2000)
    }

    @Test
    fun toPixelsSizeIsStableWhilePanning() {
        // 真机发现：同样宽度的选区平移时，分别取整左右边界会得到 1884 / 1885 两种宽度
        val width = 1884f / 3072f
        val sizes = (0..200).map { i ->
            val left = (1f - width) * i / 200f
            CropMath.toPixels(Box(left, 0f, left + width, 1f), 3072, 4096).width
        }.toSet()
        assertEquals(setOf(1884), sizes)
    }

    @Test
    fun orientedSizeSwapsForRotations() {
        assertEquals(4000 to 3000, CropMath.orientedSize(4000, 3000, 1))
        assertEquals(4000 to 3000, CropMath.orientedSize(4000, 3000, 3))
        assertEquals(3000 to 4000, CropMath.orientedSize(4000, 3000, 6))
        assertEquals(3000 to 4000, CropMath.orientedSize(4000, 3000, 8))
        assertEquals(4000 to 3000, CropMath.orientedSize(4000, 3000, 0))
    }

    @Test
    fun orientationMappingsAreInverse() {
        val rawW = 400
        val rawH = 300
        for (orientation in 0..8) {
            for ((x, y) in listOf(0f to 0f, 400f to 300f, 123f to 45f, 400f to 0f)) {
                val (ox, oy) = CropMath.rawToOriented(x, y, rawW, rawH, orientation)
                val (ow, oh) = CropMath.orientedSize(rawW, rawH, orientation)
                assertTrue("o=$orientation out of bounds", ox in 0f..ow.toFloat() && oy in 0f..oh.toFloat())
                val (rx, ry) = CropMath.orientedToRaw(ox, oy, rawW, rawH, orientation)
                assertEquals("o=$orientation x", x, rx, eps)
                assertEquals("o=$orientation y", y, ry, eps)
            }
        }
    }

    @Test
    fun rotate90MapsTopLeftToTopRight() {
        // 顺时针 90°：原图左上角出现在摆正后图片的右上角
        assertEquals(300f to 0f, CropMath.rawToOriented(0f, 0f, 400, 300, 6))
        // 顺时针 270°：原图左上角出现在左下角
        assertEquals(0f to 400f, CropMath.rawToOriented(0f, 0f, 400, 300, 8))
    }

    @Test
    fun orientedRectToRawForRotate90() {
        // 原图 400x300，方向 6，摆正后 300x400；摆正后左上 100x50 区域
        // 对应原图：x ∈ [0, 50]，y ∈ [300-100, 300] = [200, 300]
        val raw = CropMath.orientedRectToRaw(PixelRect(0, 0, 100, 50), 400, 300, 6)
        assertEquals(PixelRect(0, 200, 50, 300), raw)
    }

    @Test
    fun orientedRectToRawIsIdentityForNormal() {
        val rect = PixelRect(10, 20, 110, 220)
        assertEquals(rect, CropMath.orientedRectToRaw(rect, 400, 300, 1))
    }
}
