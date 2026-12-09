package com.chiya.workautowall.util

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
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
 * - 个人壁纸备份保留原始字节（直接复制流 + setStream），不重新编码，保证画质且速度快。
 * - 工作壁纸 = 原图按用户所选范围裁剪后编码一次（JPEG 95 / PNG）；原图另存原始字节，
 *   重新调整范围时总是从原图裁剪，不会累积画质损失。
 * - 写入先落到临时文件再重命名，避免中途失败留下损坏文件。
 * - 新文件名不带扩展名（内容可能是 JPEG/PNG/HEIF，解码器按内容识别），
 *   同时兼容 v1.0.x 遗留的 .png / .jpg 文件。
 */
class WallpaperHelper(context: Context) {

    companion object {
        private const val TAG = "WallpaperHelper"
        private const val BACKUP_FILE_NAME = "wallpaper_backup"
        private const val WORK_WALLPAPER_FILE_NAME = "work_wallpaper"
        /** 工作壁纸的原图（原始字节），用于"重新调整范围" */
        private const val WORK_ORIGINAL_FILE_NAME = "work_wallpaper_original"
        /** 刚从相册选来、尚未确认裁剪的图片；确认后改名为原图，取消则删除 */
        private const val WORK_PENDING_FILE_NAME = "work_wallpaper_pending"
        private val LEGACY_BACKUP_FILE_NAMES = listOf("wallpaper_backup.png", "wallpaper_backup.jpg")
        private val LEGACY_WORK_FILE_NAMES = listOf("work_wallpaper.png", "work_wallpaper.jpg")
        private const val TEMP_SUFFIX = ".tmp"
        private const val JPEG_QUALITY = 95

        private const val CROP_PREFS = "work_wallpaper_crop"
        private const val KEY_LEFT = "left"
        private const val KEY_TOP = "top"
        private const val KEY_RIGHT = "right"
        private const val KEY_BOTTOM = "bottom"
    }

    /** 裁剪页的图片来源 */
    enum class CropSource { PENDING, ORIGINAL }

    /**
     * 裁剪页用的预览数据
     *
     * @property preview 已按 EXIF 摆正、按屏幕尺寸降采样的预览图
     * @property imageWidth 摆正后原图的完整宽度（用于显示输出分辨率）
     */
    class CropPreview(val preview: Bitmap, val imageWidth: Int, val imageHeight: Int)

    private val appContext = context.applicationContext
    private val wallpaperManager = WallpaperManager.getInstance(appContext)
    private val cropPrefs = appContext.getSharedPreferences(CROP_PREFS, Context.MODE_PRIVATE)

    fun hasBackup(): Boolean = resolveExisting(BACKUP_FILE_NAME, LEGACY_BACKUP_FILE_NAMES) != null

    fun hasWorkWallpaper(): Boolean = resolveExisting(WORK_WALLPAPER_FILE_NAME, LEGACY_WORK_FILE_NAMES) != null

    /**
     * 工作壁纸文件的版本标记（修改时间 + 大小），文件变化后随之变化；不存在时为 0
     *
     * 界面据此判断是否需要重新加载预览，不依赖保存操作的回调（回调可能因 Activity 重建而丢失）。
     */
    fun workWallpaperStamp(): Long {
        val file = resolveExisting(WORK_WALLPAPER_FILE_NAME, LEGACY_WORK_FILE_NAMES) ?: return 0L
        return file.lastModified() * 31 + file.length()
    }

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
     * 把相册选中的图片原样复制为"待裁剪"文件，供裁剪页使用
     *
     * 复制一份而不是让裁剪页直接读 Uri：避免 Uri 授权随进程失效，也避免云端图片被读两遍。
     */
    fun importPendingFromUri(uri: Uri): Boolean {
        val target = File(appContext.filesDir, WORK_PENDING_FILE_NAME)
        return try {
            val written = appContext.contentResolver.openInputStream(uri)?.use { input ->
                writeAtomically(target) { input.copyTo(it) }
            } ?: false
            if (!written || decodeBounds(target) == null) {
                AppLog.e(TAG, "Selected file could not be copied or is not a decodable image")
                target.delete()
                return false
            }
            AppLog.i(TAG, "Pending work wallpaper imported, size=${target.length()}")
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to import image from uri", e)
            target.delete()
            false
        }
    }

    fun discardPending() {
        File(appContext.filesDir, WORK_PENDING_FILE_NAME).delete()
    }

    /**
     * 确保存在工作壁纸原图，供"重新调整范围"使用
     *
     * v1.0.5 及更早版本保存的工作壁纸就是未裁剪的原始字节，没有原图时复制一份作为原图。
     */
    fun ensureOriginal(): Boolean {
        val original = File(appContext.filesDir, WORK_ORIGINAL_FILE_NAME)
        if (original.exists() && original.length() > 0) return true
        val work = resolveExisting(WORK_WALLPAPER_FILE_NAME, LEGACY_WORK_FILE_NAMES) ?: return false
        val copied = try {
            FileInputStream(work).use { input -> writeAtomically(original) { input.copyTo(it) } }
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to read legacy work wallpaper", e)
            false
        }
        if (copied) {
            cropPrefs.edit().clear().apply()
            AppLog.i(TAG, "Original created from legacy work wallpaper ${work.name}")
        }
        return copied
    }

    /**
     * 上次保存的归一化裁剪区域；没有（旧版本或从未裁剪）时返回 null
     */
    fun loadSavedCrop(): CropMath.Box? {
        if (!cropPrefs.contains(KEY_LEFT)) return null
        return CropMath.Box(
            cropPrefs.getFloat(KEY_LEFT, 0f),
            cropPrefs.getFloat(KEY_TOP, 0f),
            cropPrefs.getFloat(KEY_RIGHT, 1f),
            cropPrefs.getFloat(KEY_BOTTOM, 1f)
        )
    }

    /**
     * 加载裁剪页预览：按 [maxSide] 降采样并按 EXIF 摆正
     */
    fun loadCropPreview(source: CropSource, maxSide: Int): CropPreview? {
        val file = cropSourceFile(source)
        val bounds = decodeBounds(file) ?: return null
        val orientation = readOrientation(file)
        val raw = decodeSampled(file, maxSide) ?: return null
        val preview = orient(raw, orientation) ?: return null
        val (width, height) = CropMath.orientedSize(bounds.outWidth, bounds.outHeight, orientation)
        AppLog.i(TAG, "Crop source $source: ${width}x$height (orientation=$orientation, ${bounds.outMimeType})")
        return CropPreview(preview, width, height)
    }

    /**
     * 按归一化区域 [crop] 裁剪来源图片，保存为工作壁纸
     *
     * 只解码选区（BitmapRegionDecoder），超过 [ImageSizing.MAX_WALLPAPER_DIMENSION] 时降采样；
     * 编码为 JPEG（源为 PNG 时保持 PNG）。来源为待裁剪文件时，成功后它成为新的原图。
     */
    fun saveCroppedWorkWallpaper(source: CropSource, crop: CropMath.Box): Boolean {
        val sourceFile = cropSourceFile(source)
        val target = File(appContext.filesDir, WORK_WALLPAPER_FILE_NAME)
        val bounds = decodeBounds(sourceFile) ?: run {
            AppLog.e(TAG, "Crop source $source missing or not decodable")
            return false
        }
        val bitmap = decodeCropped(sourceFile, bounds, crop) ?: return false
        val format = if (bounds.outMimeType == "image/png") {
            Bitmap.CompressFormat.PNG
        } else {
            Bitmap.CompressFormat.JPEG
        }
        val written = try {
            writeAtomically(target) { bitmap.compress(format, JPEG_QUALITY, it) }
        } finally {
            bitmap.recycle()
        }
        if (!written) return false

        if (source == CropSource.PENDING &&
            !sourceFile.renameTo(File(appContext.filesDir, WORK_ORIGINAL_FILE_NAME))
        ) {
            AppLog.w(TAG, "Failed to keep pending image as original")
        }
        cropPrefs.edit()
            .putFloat(KEY_LEFT, crop.left)
            .putFloat(KEY_TOP, crop.top)
            .putFloat(KEY_RIGHT, crop.right)
            .putFloat(KEY_BOTTOM, crop.bottom)
            .apply()
        deleteLegacy(LEGACY_WORK_FILE_NAMES)
        AppLog.i(TAG, "Cropped work wallpaper saved: crop=$crop, size=${target.length()}")
        return true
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

    private fun cropSourceFile(source: CropSource): File = File(
        appContext.filesDir,
        if (source == CropSource.PENDING) WORK_PENDING_FILE_NAME else WORK_ORIGINAL_FILE_NAME
    )

    /**
     * 解码 [file] 中归一化区域 [crop] 对应的部分，返回已按 EXIF 摆正的 Bitmap
     *
     * 优先 BitmapRegionDecoder 只解码选区；格式不支持时（如部分 HEIF、GIF）
     * 降级为整图降采样解码后截取。
     */
    private fun decodeCropped(file: File, bounds: BitmapFactory.Options, crop: CropMath.Box): Bitmap? {
        val orientation = readOrientation(file)
        val (imageW, imageH) = CropMath.orientedSize(bounds.outWidth, bounds.outHeight, orientation)
        val rect = CropMath.toPixels(crop, imageW, imageH)
        val raw = CropMath.orientedRectToRaw(rect, bounds.outWidth, bounds.outHeight, orientation)
        val sampleSize = ImageSizing.sampleSizeToFit(raw.width, raw.height, ImageSizing.MAX_WALLPAPER_DIMENSION)
        AppLog.i(TAG, "Decoding crop $rect (raw $raw, orientation=$orientation, sample=$sampleSize)")

        val region = try {
            decodeRegion(file, raw, sampleSize)
        } catch (e: Throwable) {
            AppLog.w(TAG, "BitmapRegionDecoder failed, falling back to full decode", e)
            null
        } ?: decodeRegionFallback(file, bounds, raw, sampleSize) ?: return null
        return orient(region, orientation)
    }

    private fun decodeRegion(file: File, raw: CropMath.PixelRect, sampleSize: Int): Bitmap? {
        val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(file.absolutePath)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(file.absolutePath, false)
        }
        return try {
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            decoder.decodeRegion(Rect(raw.left, raw.top, raw.right, raw.bottom), options)
        } finally {
            decoder.recycle()
        }
    }

    private fun decodeRegionFallback(
        file: File,
        bounds: BitmapFactory.Options,
        raw: CropMath.PixelRect,
        sampleSize: Int
    ): Bitmap? {
        // 整图解码内存压力更大，至少按选区所需倍数降采样，再按整图尺寸限制
        val fullSample = maxOf(
            sampleSize,
            ImageSizing.sampleSizeToFit(bounds.outWidth, bounds.outHeight, ImageSizing.MAX_WALLPAPER_DIMENSION)
        )
        val full = try {
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = fullSample })
        } catch (e: Throwable) {
            AppLog.e(TAG, "Fallback full decode failed", e)
            null
        } ?: return null
        // 实际采样倍数以解码结果为准（解码器可能向下取整）
        val scaleX = full.width.toFloat() / bounds.outWidth
        val scaleY = full.height.toFloat() / bounds.outHeight
        val left = (raw.left * scaleX).toInt().coerceIn(0, full.width - 1)
        val top = (raw.top * scaleY).toInt().coerceIn(0, full.height - 1)
        val width = (raw.width * scaleX).toInt().coerceIn(1, full.width - left)
        val height = (raw.height * scaleY).toInt().coerceIn(1, full.height - top)
        return try {
            // 选区即整图时 createBitmap 返回同一对象，此时不能回收
            Bitmap.createBitmap(full, left, top, width, height).also { if (it !== full) full.recycle() }
        } catch (e: Throwable) {
            AppLog.e(TAG, "Fallback crop failed", e)
            full.recycle()
            null
        }
    }

    /**
     * 读取 EXIF 方向；无 EXIF 或读取失败按"正常"处理
     */
    private fun readOrientation(file: File): Int {
        return try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read EXIF of ${file.name}", e)
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    /**
     * 按 EXIF 方向摆正 Bitmap（与 [CropMath.rawToOriented] 一致）；生成新图时回收原图
     */
    private fun orient(bitmap: Bitmap, orientation: Int): Bitmap? {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(-90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(-90f)
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                .also { if (it !== bitmap) bitmap.recycle() }
        } catch (e: Throwable) {
            AppLog.e(TAG, "Failed to rotate bitmap", e)
            bitmap.recycle()
            null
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
