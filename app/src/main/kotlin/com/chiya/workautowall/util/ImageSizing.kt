package com.chiya.workautowall.util

/**
 * 图片尺寸计算（纯函数，便于单元测试）
 */
object ImageSizing {

    /**
     * 壁纸允许的最长边像素
     *
     * 超过此尺寸的图片在保存时降采样，避免系统壁纸服务解码超大图时内存不足
     * 或超出 GPU 纹理上限。5000 万像素手机照片（约 8160x6120）不受影响。
     */
    const val MAX_WALLPAPER_DIMENSION = 8192

    /**
     * 计算使最长边不超过 [maxSide] 的最小 inSampleSize（2 的幂）
     *
     * @return 至少为 1；尺寸非法时返回 1
     */
    fun sampleSizeToFit(width: Int, height: Int, maxSide: Int): Int {
        if (width <= 0 || height <= 0 || maxSide <= 0) return 1
        val longest = maxOf(width, height)
        var sampleSize = 1
        while (longest / sampleSize > maxSide) {
            sampleSize *= 2
        }
        return sampleSize
    }
}
