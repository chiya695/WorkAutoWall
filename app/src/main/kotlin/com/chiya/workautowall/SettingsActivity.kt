package com.chiya.workautowall

import android.content.Intent
import android.net.Uri
import android.os.Build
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
import com.chiya.workautowall.util.ScreenInfo
import com.chiya.workautowall.util.WallpaperHelper.CropSource
import com.chiya.workautowall.util.WallpaperSwitcher
import com.chiya.workautowall.util.WallpaperSwitcher.Mode
import com.chiya.workautowall.util.WallpaperSwitcher.SwitchResult
import kotlinx.coroutines.launch

/**
 * 设置界面
 *
 * 1. 工作壁纸预览、选择（选图后进入 [CropActivity] 调整范围）、重新调整范围
 * 2. 手动切换到工作壁纸 / 恢复个人壁纸（按钮随当前模式启用或禁用）
 * 3. 备份管理（删除备份，带确认）
 * 4. 本机屏幕信息（裁剪比例的依据）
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

    /** 当前预览对应的工作壁纸版本；与状态中的版本不同时重新加载预览 */
    private var previewStamp: Long? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnSelectWallpaper.setOnClickListener {
            imagePickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnRecropWallpaper.setOnClickListener { onRecropClick() }
        binding.btnApplyWorkWallpaper.setOnClickListener { onApplyWorkWallpaperClick() }
        binding.btnRestoreOriginalWallpaper.setOnClickListener {
            app.launchSwitch("settings") { restorePersonal() }
        }
        binding.btnDeleteBackup.setOnClickListener { showDeleteConfirmDialog() }

        showScreenInfo()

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
        // 工作壁纸可能在裁剪页、甚至本页被重建期间保存，统一按文件版本刷新预览
        if (state.workWallpaperStamp != previewStamp) {
            previewStamp = state.workWallpaperStamp
            loadWallpaperPreview()
        }
        val isWork = state.mode == Mode.WORK
        binding.tvBackupStatus.setText(
            when {
                state.busy -> R.string.tile_subtitle_switching
                isWork -> R.string.backup_status_yes
                else -> R.string.backup_status_no
            }
        )
        setButtonEnabled(binding.btnSelectWallpaper, !state.busy)
        setButtonEnabled(binding.btnRecropWallpaper, !state.busy && state.hasWorkWallpaper)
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

    /**
     * 选图后先复制为待裁剪文件，再进入裁剪页；确认裁剪前不影响当前工作壁纸
     */
    private fun onWallpaperSelected(uri: Uri) {
        AppLog.d(TAG, "Wallpaper selected: $uri")
        lifecycleScope.launch {
            if (switcher.importPendingWorkWallpaper(uri)) {
                startActivity(CropActivity.intent(this@SettingsActivity, CropSource.PENDING))
            } else {
                Toast.makeText(this@SettingsActivity, R.string.image_import_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun onRecropClick() {
        lifecycleScope.launch {
            if (switcher.prepareRecrop()) {
                startActivity(CropActivity.intent(this@SettingsActivity, CropSource.ORIGINAL))
            } else {
                Toast.makeText(this@SettingsActivity, R.string.crop_load_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 展示本机屏幕信息（裁剪框比例的依据），同时写入日志便于排查不同机型的问题
     */
    private fun showScreenInfo() {
        val info = ScreenInfo.read(this)
        AppLog.i(TAG, "Screen: $info")
        // 只记日志不在界面提示：HyperOS 桌面报告 2608×2608 的期望尺寸，但实测并不会再裁剪
        // 屏幕比例的壁纸，界面提示会误导用户；保留日志以便排查其他桌面是否真的二次裁剪
        if (info.launcherWantsWiderWallpaper) {
            AppLog.i(
                TAG,
                "Launcher desires wider wallpaper (${info.desiredWallpaperWidth}x${info.desiredWallpaperHeight}), " +
                    "system may rescale screen-ratio wallpapers"
            )
        }
        val inches = info.diagonalInches?.let { getString(R.string.screen_info_inches, it) }
            ?: getString(R.string.screen_info_unknown)
        val desired = if (info.desiredWallpaperWidth > 0 && info.desiredWallpaperHeight > 0) {
            getString(R.string.screen_info_size, info.desiredWallpaperWidth, info.desiredWallpaperHeight)
        } else {
            getString(R.string.screen_info_unknown)
        }
        val device = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
        binding.tvScreenInfo.text = getString(
            R.string.screen_info_format,
            info.widthPx, info.heightPx, info.aspectLabel, info.densityDpi, inches, desired, device
        )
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
