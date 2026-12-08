package com.chiya.workautowall.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

/**
 * 读取当前壁纸所需的存储权限
 *
 * 只有"备份当前壁纸"（切到工作壁纸）需要；恢复、设置壁纸不需要。
 * - Android 11+：MANAGE_EXTERNAL_STORAGE（所有文件访问）。Android 14+ 起第三方应用读取当前壁纸
 *   只剩这一途径，HyperOS 上 WallpaperManager 还会检查已废弃的 READ_EXTERNAL_STORAGE。
 * - Android 10 及以下：READ_EXTERNAL_STORAGE。
 *
 * 第二阶段改为用户自选生活壁纸后，此权限将被移除。
 */
object StoragePermission {

    /** Android 10 及以下需要运行时申请的权限 */
    val legacyPermissions = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    fun isGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            legacyPermissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        }
    }

    /**
     * 本应用的"所有文件访问"设置页（Android 11+）
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun manageStorageIntent(context: Context): Intent {
        return Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            .setData(Uri.parse("package:${context.packageName}"))
    }

    /**
     * 通用"所有文件访问"列表页，部分 ROM 不支持按应用直达时使用
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun manageStorageFallbackIntent(): Intent {
        return Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
    }
}
