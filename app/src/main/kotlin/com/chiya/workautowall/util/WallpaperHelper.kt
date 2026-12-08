package com.chiya.workautowall.util

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * 壁纸文件与 WallpaperManager 的底层操作
 *
 * 只负责单步操作（备份、设置、恢复、保存），不做状态判断与线程调度，
 * 由 [WallpaperSwitcher] 在后台线程、互斥锁内调用。所有方法内部捕获异常并返回结果，不会抛出。
 *
 * 文件策略：
 * - 尽量保留图片原始字节（直接复制流 + setStream），不重新编码，保证画质且速度快。
 * - 写入先落到临时文件再重命名，避免中途失败留下损坏文件。
 * - 新文件名不带扩展名（内容可能是 JPEG/PNG/HEIF，解码器按内容识别），
 *   同时兼容 v1.0.x 遗留的 .png / .jpg 文件。
 */
class WallpaperHelper(context: Context) {

    companion object {
        private const val TAG = "WallpaperHelper"
        private const val BACKUP_FILE_NAME = "wallpaper_backup"
        private const val WORK_WALLPAPER_FILE_NAME = "work_wallpaper"
        private val LEGACY_BACKUP_FILE_NAMES = listOf("wallpaper_backup.png", "wallpaper_backup.jpg")
        private val LEGACY_WORK_FILE_NAMES = listOf("work_wallpaper.png", "work_wallpaper.jpg")
        private const val TEMP_SUFFIX = ".tmp"
        private const val JPEG_QUALITY = 95
    }

    private val appContext = context.applicationContext
    private val wallpaperManager = WallpaperManager.getInstance(appContext)

    fun hasBackup(): Boolean = resolveExisting(BACKUP_FILE_NAME, LEGACY_BACKUP_FILE_NAMES) != null

    fun hasWorkWallpaper(): Boolean = resolveExisting(WORK_WALLPAPER_FILE_NAME, LEGACY_WORK_FILE_NAMES) != null

    /**
     * 当前桌面是否为动态壁纸
     *
     * 动态壁纸无法以图片形式备份（读到的是底层静态图或默认图），恢复时会丢失动态壁纸。
     */
    fun isLiveWallpaperActive(): Boolean {
        return try {
            wallpaperManager.wallpaperInfo != null
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to query wallpaperInfo", e)
            false
        }
    }

    /**
     * 备份当前桌面壁纸
     *
     * 优先通过 getWallpaperFile() 直接复制原始文件；
     * 返回 null（如系统默认壁纸）或被拦截时，降级为 getDrawable() 绘制后存 PNG。
     * 两种方式都需要存储权限（Android 11+ 为"所有文件访问"）。
     */
    fun backupCurrentWallpaper(): Boolean {
        val target = File(appContext.filesDir, BACKUP_FILE_NAME)
        if (copyWallpaperFile(target) || drawWallpaperDrawable(target)) {
            deleteLegacy(LEGACY_BACKUP_FILE_NAMES)
            AppLog.i(TAG, "Wallpaper backed up, size=${target.length()}")
            return true
        }
        AppLog.e(TAG, "All methods to back up current wallpaper failed")
        return false
    }

    /**
     * 设置工作壁纸为系统壁纸（桌面 + 锁屏，与 v1.0.x 行为一致）
     */
    fun applyWorkWallpaper(): Boolean {
        val file = resolveExisting(WORK_WALLPAPER_FILE_NAME, LEGACY_WORK_FILE_NAMES) ?: return false
        return setWallpaperFromFile(file)
    }

    /**
     * 用备份恢复系统壁纸，成功后删除备份
     */
    fun restoreBackupWallpaper(): Boolean {
        val file = resolveExisting(BACKUP_FILE_NAME, LEGACY_BACKUP_FILE_NAMES) ?: return false
        if (!setWallpaperFromFile(file)) return false
        if (!deleteBackup()) {
            AppLog.e(TAG, "Wallpaper restored but backup could not be deleted")
        }
        return true
    }

    /**
     * 删除备份（含遗留格式）
     *
     * @return 删除后不再存在任何备份文件时返回 true
     */
    fun deleteBackup(): Boolean {
        (listOf(BACKUP_FILE_NAME) + LEGACY_BACKUP_FILE_NAMES).forEach {
            File(appContext.filesDir, it).delete()
        }
        return !hasBackup()
    }

    /**
     * 从相册 Uri 保存工作壁纸
     *
     * 原样复制字节；仅当图片超过 [ImageSizing.MAX_WALLPAPER_DIMENSION] 时降采样重新编码。
     */
    fun saveWorkWallpaperFromUri(uri: Uri): Boolean {
        val target = File(appContext.filesDir, WORK_WALLPAPER_FILE_NAME)
        val temp = File(appContext.filesDir, WORK_WALLPAPER_FILE_NAME + TEMP_SUFFIX)
        return try {
            val copied = appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { output -> input.copyTo(output) }
                true
            } ?: false
            if (!copied) {
                AppLog.e(TAG, "Failed to open input stream from uri")
                return false
            }

            val bounds = decodeBounds(temp)
            if (bounds == null) {
                AppLog.e(TAG, "Selected file is not a decodable image")
                return false
            }
            if (maxOf(bounds.outWidth, bounds.outHeight) > ImageSizing.MAX_WALLPAPER_DIMENSION) {
                AppLog.i(TAG, "Image ${bounds.outWidth}x${bounds.outHeight} too large, downsampling")
                if (!downsampleInPlace(temp, bounds)) return false
            }

            if (!temp.renameTo(target)) {
                AppLog.e(TAG, "Failed to move temp file to ${target.absolutePath}")
                return false
            }
            deleteLegacy(LEGACY_WORK_FILE_NAMES)
            AppLog.i(TAG, "Work wallpaper saved, size=${target.length()}")
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to save work wallpaper from uri", e)
            false
        } finally {
            temp.delete()
        }
    }

    /**
     * 加载工作壁纸预览图（按 [maxSide] 降采样）
     */
    fun loadWorkWallpaperPreview(maxSide: Int): Bitmap? {
        val file = resolveExisting(WORK_WALLPAPER_FILE_NAME, LEGACY_WORK_FILE_NAMES) ?: return null
        return decodeSampled(file, maxSide)
    }

    // ---------------------------------------------------------------- 内部实现

    /**
     * 方法1：复制 getWallpaperFile() 返回的原始文件
     */
    private fun copyWallpaperFile(target: File): Boolean {
        return try {
            val pfd = wallpaperManager.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)
            if (pfd == null) {
                AppLog.w(TAG, "getWallpaperFile() returned null")
                return false
            }
            // AutoCloseInputStream 接管 pfd 的关闭，避免同一 fd 被关闭两次
            val written = ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                writeAtomically(target) { input.copyTo(it) }
            }
            // 部分 ROM 返回的描述符可能是空文件或非图片，校验一次可解码
            if (written && decodeBounds(target) == null) {
                AppLog.w(TAG, "Copied wallpaper file is not decodable, discarding")
                target.delete()
                return false
            }
            written
        } catch (e: Exception) {
            AppLog.w(TAG, "getWallpaperFile() failed", e)
            false
        }
    }

    /**
     * 方法2：将 getDrawable() 绘制为 Bitmap 后存为 PNG
     */
    private fun drawWallpaperDrawable(target: File): Boolean {
        return try {
            val drawable = wallpaperManager.drawable ?: return false
            val width = drawable.intrinsicWidth.coerceAtLeast(1)
            val height = drawable.intrinsicHeight.coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                drawable.setBounds(0, 0, width, height)
                drawable.draw(Canvas(bitmap))
                writeAtomically(target) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally {
                bitmap.recycle()
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "getDrawable() fallback failed", e)
            false
        }
    }

    /**
     * 将文件设置为系统壁纸
     *
     * 优先 setStream() 直接传原始字节（系统自行按屏幕裁剪缩放）；
     * 失败时降级为解码后的 Bitmap + setBitmap()。
     */
    private fun setWallpaperFromFile(file: File): Boolean {
        try {
            FileInputStream(file).buffered().use { wallpaperManager.setStream(it) }
            AppLog.i(TAG, "Wallpaper set via setStream(): ${file.name}")
            return true
        } catch (e: Exception) {
            AppLog.w(TAG, "setStream() failed, trying setBitmap()", e)
        }

        val bitmap = decodeSampled(file, ImageSizing.MAX_WALLPAPER_DIMENSION) ?: return false
        return try {
            wallpaperManager.setBitmap(bitmap)
            AppLog.i(TAG, "Wallpaper set via setBitmap(): ${file.name}")
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "setBitmap() also failed", e)
            false
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * 将超大图片降采样后覆盖原文件（PNG 源保持 PNG，其余转 JPEG）
     */
    private fun downsampleInPlace(file: File, bounds: BitmapFactory.Options): Boolean {
        val bitmap = decodeSampled(file, ImageSizing.MAX_WALLPAPER_DIMENSION) ?: return false
        return try {
            val format = if (bounds.outMimeType == "image/png") {
                Bitmap.CompressFormat.PNG
            } else {
                Bitmap.CompressFormat.JPEG
            }
            FileOutputStream(file).use { bitmap.compress(format, JPEG_QUALITY, it) }
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to downsample image", e)
            false
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * 读取图片尺寸，不可解码时返回 null
     */
    private fun decodeBounds(file: File): BitmapFactory.Options? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        return if (options.outWidth > 0 && options.outHeight > 0) options else null
    }

    private fun decodeSampled(file: File, maxSide: Int): Bitmap? {
        return try {
            val bounds = decodeBounds(file) ?: return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = ImageSizing.sampleSizeToFit(bounds.outWidth, bounds.outHeight, maxSide)
            }
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (e: Throwable) {
            // OutOfMemoryError 也在此兜住，避免整个进程崩溃
            AppLog.e(TAG, "Failed to decode ${file.name}", e)
            null
        }
    }

    /**
     * 先写临时文件，成功后重命名为目标文件
     */
    private inline fun writeAtomically(target: File, write: (OutputStream) -> Unit): Boolean {
        val temp = File(target.parentFile, target.name + TEMP_SUFFIX)
        return try {
            FileOutputStream(temp).use(write)
            if (temp.length() == 0L) {
                AppLog.w(TAG, "Nothing written for ${target.name}")
                false
            } else {
                temp.renameTo(target)
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to write ${target.name}", e)
            false
        } finally {
            temp.delete()
        }
    }

    /**
     * 返回现存的文件：优先新文件名，其次遗留文件名
     */
    private fun resolveExisting(name: String, legacyNames: List<String>): File? {
        return (listOf(name) + legacyNames)
            .map { File(appContext.filesDir, it) }
            .firstOrNull { it.exists() && it.length() > 0 }
    }

    private fun deleteLegacy(legacyNames: List<String>) {
        legacyNames.forEach { File(appContext.filesDir, it).delete() }
    }
}
