package com.chiya.workautowall.util

import android.app.Activity
import android.app.WallpaperManager
import android.os.Build
import android.util.DisplayMetrics
import kotlin.math.sqrt

/**
 * 本机主屏信息（统一按竖屏方向表示：宽 ≤ 高）
 *
 * 裁剪框比例、输出分辨率提示都以此为准。只使用公开 API，不依赖厂商接口。
 *
 * @property widthPx 全屏真实宽度（含状态栏、导航栏区域，即壁纸铺满的区域）
 * @property xdpi 横向物理像素密度（厂商上报，可能不准，仅用于估算物理尺寸）
 * @property desiredWallpaperWidth 桌面期望的壁纸宽度（[WallpaperManager.getDesiredMinimumWidth]），
 *   ≤ 0 表示未提供；明显大于屏幕宽度说明桌面使用视差滚动宽图
 */
data class ScreenInfo(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val xdpi: Float,
    val ydpi: Float,
    val desiredWallpaperWidth: Int,
    val desiredWallpaperHeight: Int
) {

    /** 宽高比文字，形如 "19.6:9"（长边相对短边 9 的比例） */
    val aspectLabel: String
        get() = String.format(java.util.Locale.US, "%.1f:9", heightPx * 9f / widthPx)

    /** 按 xdpi / ydpi 估算的对角线英寸数；dpi 无效时返回 null */
    val diagonalInches: Float?
        get() {
            if (xdpi <= 0f || ydpi <= 0f) return null
            val w = widthPx / xdpi
            val h = heightPx / ydpi
            return sqrt(w * w + h * h)
        }

    /** 桌面是否要求比屏幕更宽的壁纸（视差滚动）；此时系统可能对壁纸再做缩放裁剪 */
    val launcherWantsWiderWallpaper: Boolean
        get() = desiredWallpaperWidth > widthPx * 1.1f

    companion object {

        /**
         * 读取 [activity] 所在屏幕（正常为主屏）的信息
         *
         * 必须传 Activity：API 30+ 的 WindowMetrics 需要可视 Context。
         * 小米背屏、折叠屏外屏等副屏不在考虑范围内，以应用所在的主屏为准。
         */
        fun read(activity: Activity): ScreenInfo {
            val metrics = activity.resources.displayMetrics
            var (width, height) = realSize(activity, metrics)
            var xdpi = metrics.xdpi
            var ydpi = metrics.ydpi
            if (width > height) {
                width = height.also { height = width }
                xdpi = ydpi.also { ydpi = xdpi }
            }
            val wallpaperManager = WallpaperManager.getInstance(activity)
            return ScreenInfo(
                widthPx = width,
                heightPx = height,
                densityDpi = metrics.densityDpi,
                xdpi = xdpi,
                ydpi = ydpi,
                desiredWallpaperWidth = wallpaperManager.desiredMinimumWidth,
                desiredWallpaperHeight = wallpaperManager.desiredMinimumHeight
            )
        }

        private fun realSize(activity: Activity, metrics: DisplayMetrics): Pair<Int, Int> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = activity.windowManager.maximumWindowMetrics.bounds
                return bounds.width() to bounds.height()
            }
            val real = DisplayMetrics()
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.getRealMetrics(real)
            return if (real.widthPixels > 0) {
                real.widthPixels to real.heightPixels
            } else {
                metrics.widthPixels to metrics.heightPixels
            }
        }
    }
}
