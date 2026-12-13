package com.chiya.workautowall.util

import kotlin.math.roundToInt

/**
 * 裁剪相关的坐标换算（纯函数，不依赖 Android，便于单元测试）
 *
 * 坐标约定：
 * - "图片坐标"指按 EXIF 方向摆正后（用户看到的方向）的像素坐标；
 * - "原始坐标"指文件中实际存储的像素坐标（BitmapRegionDecoder 使用的坐标）；
 * - 裁剪区域以 0..1 的归一化 [Box] 表示，与预览图采样倍数无关，可直接持久化。
 */
object CropMath {

    /** 最大放大倍数（相对于刚好铺满裁剪框的缩放） */
    const val MAX_ZOOM = 8f

    /** 浮点矩形：既用于归一化裁剪区域，也用于 View 中的像素区域 */
    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width get() = right - left
        val height get() = bottom - top
    }

    /** 整数像素矩形（右、下边界不含） */
    data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    /**
     * 图片在 View 中的变换：图片点 (x, y) 显示在 (tx + scale·x, ty + scale·y)
     */
    data class Transform(val scale: Float, val tx: Float, val ty: Float)

    /**
     * 让图片刚好铺满裁剪框的缩放（等同系统壁纸默认的"居中裁剪"）
     */
    fun coverScale(imageW: Int, imageH: Int, frame: Box): Float =
        maxOf(frame.width / imageW, frame.height / imageH)

    /**
     * 默认变换：铺满并居中，与系统直接设置整张图片时的效果一致
     */
    fun defaultTransform(imageW: Int, imageH: Int, frame: Box): Transform {
        val scale = coverScale(imageW, imageH, frame)
        return Transform(
            scale,
            frame.left + (frame.width - imageW * scale) / 2f,
            frame.top + (frame.height - imageH * scale) / 2f
        )
    }

    /**
     * 约束变换：缩放在 [铺满, 铺满 × MAX_ZOOM] 之间，且图片始终覆盖整个裁剪框（不露空白）
     */
    fun clamp(t: Transform, imageW: Int, imageH: Int, frame: Box): Transform {
        val minScale = coverScale(imageW, imageH, frame)
        val scale = t.scale.coerceIn(minScale, minScale * MAX_ZOOM)
        // 图片左边不能进入框内（tx ≤ frame.left），右边不能离开框（tx + w ≥ frame.right）
        val tx = coerceInTolerant(t.tx, frame.right - imageW * scale, frame.left)
        val ty = coerceInTolerant(t.ty, frame.bottom - imageH * scale, frame.top)
        return Transform(scale, tx, ty)
    }

    /**
     * 与 coerceIn 相同，但下限略大于上限时不抛异常，取两者中点
     *
     * 图片某一边恰好铺满裁剪框时，两端理论上相等，浮点误差可能使下限稍大
     * （真机出现过 72.00012 > 72.0），coerceIn 会因区间为空而抛异常导致崩溃。
     */
    private fun coerceInTolerant(value: Float, min: Float, max: Float): Float =
        if (min <= max) value.coerceIn(min, max) else (min + max) / 2f

    /**
     * 以 (focusX, focusY) 为中心缩放 [factor] 倍，焦点下的图片内容保持不动
     */
    fun zoom(t: Transform, factor: Float, focusX: Float, focusY: Float): Transform {
        val scale = t.scale * factor
        return Transform(
            scale,
            focusX - (focusX - t.tx) * factor,
            focusY - (focusY - t.ty) * factor
        )
    }

    /**
     * 当前变换下裁剪框对应的归一化图片区域
     */
    fun cropOf(t: Transform, imageW: Int, imageH: Int, frame: Box): Box {
        val w = imageW * t.scale
        val h = imageH * t.scale
        return Box(
            ((frame.left - t.tx) / w).coerceIn(0f, 1f),
            ((frame.top - t.ty) / h).coerceIn(0f, 1f),
            ((frame.right - t.tx) / w).coerceIn(0f, 1f),
            ((frame.bottom - t.ty) / h).coerceIn(0f, 1f)
        )
    }

    /**
     * 由已保存的归一化裁剪区域恢复变换（已约束）
     *
     * 裁剪框比例与保存时不同（例如换了设备）时，以原区域中心为准并重新铺满。
     */
    fun transformFor(crop: Box, imageW: Int, imageH: Int, frame: Box): Transform {
        val cropW = crop.width * imageW
        val cropH = crop.height * imageH
        if (cropW <= 0f || cropH <= 0f) return defaultTransform(imageW, imageH, frame)
        val scale = maxOf(frame.width / cropW, frame.height / cropH)
        val centerX = (crop.left + crop.right) / 2f * imageW
        val centerY = (crop.top + crop.bottom) / 2f * imageH
        val t = Transform(
            scale,
            frame.left + frame.width / 2f - centerX * scale,
            frame.top + frame.height / 2f - centerY * scale
        )
        return clamp(t, imageW, imageH, frame)
    }

    /**
     * 归一化区域换算为图片像素区域（限制在图片范围内，至少 1 像素）
     *
     * 先取整宽高、再取整位置：若左右边界分别取整，平移时输出尺寸会在 ±1 像素间跳动。
     */
    fun toPixels(crop: Box, imageW: Int, imageH: Int): PixelRect {
        val width = (crop.width * imageW).roundToInt().coerceIn(1, imageW)
        val height = (crop.height * imageH).roundToInt().coerceIn(1, imageH)
        val left = (crop.left * imageW).roundToInt().coerceIn(0, imageW - width)
        val top = (crop.top * imageH).roundToInt().coerceIn(0, imageH - height)
        return PixelRect(left, top, left + width, top + height)
    }

    // ---------------------------------------------------------------- EXIF 方向

    /**
     * EXIF 方向 5–8 会交换宽高
     */
    fun swapsDimensions(orientation: Int): Boolean = orientation in 5..8

    /**
     * 摆正后的图片尺寸 (宽, 高)
     */
    fun orientedSize(rawW: Int, rawH: Int, orientation: Int): Pair<Int, Int> =
        if (swapsDimensions(orientation)) rawH to rawW else rawW to rawH

    /**
     * 原始坐标 → 摆正后坐标（连续坐标，边界点也成立）
     *
     * 方向取值同 ExifInterface.ORIENTATION_*：1 正常，2 水平翻转，3 旋转 180°，4 垂直翻转，
     * 5 转置，6 顺时针 90°，7 反转置，8 顺时针 270°；未知值按 1 处理。
     */
    fun rawToOriented(x: Float, y: Float, rawW: Int, rawH: Int, orientation: Int): Pair<Float, Float> =
        when (orientation) {
            2 -> (rawW - x) to y
            3 -> (rawW - x) to (rawH - y)
            4 -> x to (rawH - y)
            5 -> y to x
            6 -> (rawH - y) to x
            7 -> (rawH - y) to (rawW - x)
            8 -> y to (rawW - x)
            else -> x to y
        }

    /**
     * 摆正后坐标 → 原始坐标（[rawToOriented] 的逆变换）
     */
    fun orientedToRaw(x: Float, y: Float, rawW: Int, rawH: Int, orientation: Int): Pair<Float, Float> =
        when (orientation) {
            2 -> (rawW - x) to y
            3 -> (rawW - x) to (rawH - y)
            4 -> x to (rawH - y)
            5 -> y to x
            6 -> y to (rawH - x)
            7 -> (rawW - y) to (rawH - x)
            8 -> (rawW - y) to x
            else -> x to y
        }

    /**
     * 摆正后的像素区域 → 原始像素区域（BitmapRegionDecoder 解码用）
     */
    fun orientedRectToRaw(rect: PixelRect, rawW: Int, rawH: Int, orientation: Int): PixelRect {
        val (x1, y1) = orientedToRaw(rect.left.toFloat(), rect.top.toFloat(), rawW, rawH, orientation)
        val (x2, y2) = orientedToRaw(rect.right.toFloat(), rect.bottom.toFloat(), rawW, rawH, orientation)
        return PixelRect(
            minOf(x1, x2).roundToInt(),
            minOf(y1, y2).roundToInt(),
            maxOf(x1, x2).roundToInt(),
            maxOf(y1, y2).roundToInt()
        )
    }
}
