package com.chiya.workautowall

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.chiya.workautowall.databinding.ActivitySettingsBinding
import com.chiya.workautowall.util.AppLog
import com.chiya.workautowall.util.WallpaperSwitcher
import com.chiya.workautowall.util.WallpaperSwitcher.Mode
import com.chiya.workautowall.util.WallpaperSwitcher.SwitchResult
import kotlinx.coroutines.launch

/**
 * 设置界面
 *
 * 1. 工作壁纸预览与选择
 * 2. 手动切换到工作壁纸 / 恢复个人壁纸（按钮随当前模式启用或禁用）
 * 3. 备份管理（删除备份，带确认）
 *
 * 也是快捷方式和磁贴长按（QS_TILE_PREFERENCES）的入口。
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "SettingsActivity"
    }

    private lateinit var binding: ActivitySettingsBinding
    private val switcher get() = app.switcher

    /**
     * 系统照片选择器，无需存储权限
     */
    private val imagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        uri?.let { onWallpaperSelected(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnSelectWallpaper.setOnClickListener {
            imagePickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnApplyWorkWallpaper.setOnClickListener { onApplyWorkWallpaperClick() }
        binding.btnRestoreOriginalWallpaper.setOnClickListener {
            app.launchSwitch("settings") { restorePersonal() }
        }
        binding.btnDeleteBackup.setOnClickListener { showDeleteConfirmDialog() }

        loadWallpaperPreview()

        // 界面可见期间跟随切换器状态刷新（切换可能来自磁贴或桌面图标）
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                switcher.state.collect { render(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        switcher.refresh()
    }

    private fun render(state: WallpaperSwitcher.State) {
        val isWork = state.mode == Mode.WORK
        binding.tvBackupStatus.setText(
            when {
                state.busy -> R.string.tile_subtitle_switching
                isWork -> R.string.backup_status_yes
                else -> R.string.backup_status_no
            }
        )
        setButtonEnabled(binding.btnSelectWallpaper, !state.busy)
        setButtonEnabled(binding.btnApplyWorkWallpaper, !state.busy && !isWork && state.hasWorkWallpaper)
        setButtonEnabled(binding.btnRestoreOriginalWallpaper, !state.busy && isWork)
        setButtonEnabled(binding.btnDeleteBackup, !state.busy && isWork)
    }

    private fun setButtonEnabled(button: View, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1.0f else 0.5f
    }

    /**
     * 后台按界面宽度降采样加载预览，避免把整张大图解码到主线程
     */
    private fun loadWallpaperPreview() {
        val maxSide = resources.displayMetrics.widthPixels
        lifecycleScope.launch {
            val bitmap = switcher.loadWorkWallpaperPreview(maxSide)
            if (bitmap != null) {
                binding.ivWallpaperPreview.setImageBitmap(bitmap)
            } else {
                binding.ivWallpaperPreview.setImageResource(R.drawable.ic_placeholder_wallpaper)
            }
        }
    }

    private fun onApplyWorkWallpaperClick() {
        val result = app.launchSwitch("settings") { switchToWork() }
        lifecycleScope.launch {
            if (result.await() == SwitchResult.PERMISSION_REQUIRED) {
                // 权限申请流程集中在 MainActivity，授权后它会完成切换
                startActivity(Intent(this@SettingsActivity, MainActivity::class.java))
            }
        }
    }

    private fun onWallpaperSelected(uri: Uri) {
        AppLog.d(TAG, "Wallpaper selected: $uri")
        lifecycleScope.launch {
            val saved = switcher.saveWorkWallpaper(uri)
            Toast.makeText(
                this@SettingsActivity,
                if (saved) R.string.work_wallpaper_saved else R.string.work_wallpaper_save_failed,
                Toast.LENGTH_SHORT
            ).show()
            if (saved) loadWallpaperPreview()
        }
    }

    private fun showDeleteConfirmDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_delete_title)
            .setMessage(R.string.confirm_delete_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm) { _, _ -> performDeleteBackup() }
            .show()
    }

    private fun performDeleteBackup() {
        lifecycleScope.launch {
            val success = switcher.deleteBackup()
            Toast.makeText(
                this@SettingsActivity,
                if (success) R.string.backup_deleted_success else R.string.backup_delete_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }
}
