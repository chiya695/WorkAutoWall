package com.chiya.workautowall

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.chiya.workautowall.util.AppLog
import com.chiya.workautowall.util.StoragePermission
import com.chiya.workautowall.util.WallpaperSwitcher.Mode
import com.chiya.workautowall.util.WallpaperSwitcher.SwitchResult
import kotlinx.coroutines.launch

/**
 * 主 Activity（透明主题，无界面）
 *
 * 点击桌面图标：在工作壁纸与个人壁纸之间切换，完成后退出。
 * 也作为磁贴的"权限申请入口"：磁贴无法直接申请权限，会跳转到这里申请后继续切换。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val KEY_SWITCH_STARTED = "switch_started"

        /**
         * 切换完成后的防重入窗口
         *
         * HyperOS 在壁纸变化（取色/主题变化）后可能在 finish() 之后重新拉起本 Activity，
         * 不加防护会再切换一次，形成"切过去又切回来"的循环。
         */
        private const val RELAUNCH_GUARD_MS = 3000L

        /** 上次切换完成的时间（elapsedRealtime），进程存活期间有效 */
        private var lastSwitchFinishedAt = 0L
    }

    /** 本实例是否已开始切换（随 savedInstanceState 保存，用于识别重建） */
    private var switchStarted = false

    /**
     * Android 10 及以下：READ_EXTERNAL_STORAGE 运行时权限
     */
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { onPermissionResult() }

    /**
     * Android 11+：从"所有文件访问"设置页返回
     */
    private val manageStorageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { onPermissionResult() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val switcher = app.switcher

        if (savedInstanceState != null) {
            // 被系统重建：如果切换已在进行，结果由进程级作用域负责提示，这里直接退出；
            // 否则说明正在等待权限页返回，结果会通过 ActivityResult 回调送达，保持等待。
            if (savedInstanceState.getBoolean(KEY_SWITCH_STARTED)) {
                AppLog.i(TAG, "Recreated after switch started, finishing")
                finish()
            }
            return
        }

        val sinceLastSwitch = SystemClock.elapsedRealtime() - lastSwitchFinishedAt
        if (switcher.state.value.busy || (lastSwitchFinishedAt > 0 && sinceLastSwitch < RELAUNCH_GUARD_MS)) {
            AppLog.w(TAG, "Switch in progress or just finished (${sinceLastSwitch}ms ago), ignoring launch")
            finish()
            return
        }

        val state = switcher.state.value
        if (state.mode == Mode.PERSONAL) {
            if (!state.hasWorkWallpaper) {
                Toast.makeText(this, R.string.no_work_wallpaper_hint, Toast.LENGTH_SHORT).show()
                navigateToSettings()
                return
            }
            if (!StoragePermission.isGranted(this)) {
                requestStoragePermission()
                return
            }
        }
        startSwitch()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SWITCH_STARTED, switchStarted)
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AppLog.i(TAG, "Requesting all files access permission")
            try {
                manageStorageLauncher.launch(StoragePermission.manageStorageIntent(this))
            } catch (e: Exception) {
                AppLog.w(TAG, "App-specific all files access page unavailable, using fallback", e)
                manageStorageLauncher.launch(StoragePermission.manageStorageFallbackIntent())
            }
        } else {
            AppLog.i(TAG, "Requesting READ_EXTERNAL_STORAGE")
            requestPermissionLauncher.launch(StoragePermission.legacyPermissions)
        }
    }

    private fun onPermissionResult() {
        if (StoragePermission.isGranted(this)) {
            AppLog.i(TAG, "Storage permission granted, switching")
            startSwitch()
        } else {
            AppLog.w(TAG, "Storage permission denied")
            Toast.makeText(this, R.string.permission_denied_hint, Toast.LENGTH_LONG).show()
            navigateToSettings()
        }
    }

    /**
     * 在进程级作用域中切换，本 Activity 只等待结果后退出
     */
    private fun startSwitch() {
        switchStarted = true
        val result = app.launchSwitch("launcher") { toggle() }
        // 不依赖本 Activity 存活，切换结束即记录时间
        result.invokeOnCompletion { lastSwitchFinishedAt = SystemClock.elapsedRealtime() }
        lifecycleScope.launch {
            val switchResult = result.await()
            if (switchResult == SwitchResult.NO_WORK_WALLPAPER) {
                navigateToSettings()
            } else {
                finish()
            }
        }
    }

    /**
     * 打开设置页：设置页有独立的 taskAffinity，需 NEW_TASK 才会进入它自己的任务，
     * 否则会留在本（不出现在最近任务中的）任务里，且下次点图标会直接回到设置页而不切换
     */
    private fun navigateToSettings() {
        startActivity(
            Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        finish()
    }
}
