package com.chiya.workautowall

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.chiya.workautowall.util.AppLog
import com.chiya.workautowall.util.StoragePermission
import com.chiya.workautowall.util.WallpaperSwitcher
import com.chiya.workautowall.util.WallpaperSwitcher.Mode
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 快捷设置磁贴
 *
 * - 点击：在工作壁纸 / 个人壁纸之间切换
 * - 长按：进入设置界面（SettingsActivity 声明了 QS_TILE_PREFERENCES）
 * - 磁贴亮起 + 公文包图标 = 工作模式；熄灭 + 房子图标 = 生活模式
 * - Android 10+ 副标题显示当前模式或"切换中…"（HyperOS 控制中心不显示副标题，以图标和亮灭为准）
 *
 * 使用标准（非 ACTIVE_TILE）模式：每次展开通知栏时系统调用 onStartListening，
 * 因此无论壁纸是从桌面图标、设置页还是磁贴切换的，磁贴都能显示最新状态。
 */
class WallpaperTileService : TileService() {

    companion object {
        private const val TAG = "WallpaperTileService"
    }

    private var listeningJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        val switcher = app.switcher
        switcher.refresh()
        listeningJob?.cancel()
        listeningJob = app.appScope.launch {
            switcher.state.collect { render(it) }
        }
    }

    override fun onStopListening() {
        listeningJob?.cancel()
        listeningJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val switcher = app.switcher
        val state = switcher.state.value
        AppLog.d(TAG, "Tile clicked, state=$state")

        if (state.busy) return

        // 只有切到工作壁纸时需要读取并备份当前壁纸；恢复个人壁纸不需要任何权限
        if (state.mode == Mode.PERSONAL) {
            if (!state.hasWorkWallpaper) {
                Toast.makeText(applicationContext, R.string.no_work_wallpaper_hint, Toast.LENGTH_SHORT).show()
                openActivity(SettingsActivity::class.java)
                return
            }
            if (!StoragePermission.isGranted(this)) {
                // 磁贴无法申请权限，交给 MainActivity 申请，授权后它会继续完成切换
                openActivity(MainActivity::class.java)
                return
            }
        }

        app.launchSwitch("tile") { toggle() }
    }

    /**
     * 根据切换器状态刷新磁贴外观
     */
    private fun render(state: WallpaperSwitcher.State) {
        val tile = qsTile ?: return
        val isWork = state.mode == Mode.WORK

        tile.state = if (isWork) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(
            this,
            if (isWork) R.drawable.ic_tile_work else R.drawable.ic_tile_personal
        )
        tile.contentDescription = getString(
            if (isWork) R.string.tile_content_desc_restore else R.string.tile_content_desc_switch
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(
                when {
                    state.busy -> R.string.tile_subtitle_switching
                    isWork -> R.string.mode_work
                    else -> R.string.mode_personal
                }
            )
        }
        tile.updateTile()
    }

    /**
     * 收起通知栏并打开 Activity；锁屏状态下先要求解锁
     */
    @SuppressLint("StartActivityAndCollapseDeprecated") // Intent 版本仅在 Android 13 及以下调用
    private fun openActivity(activityClass: Class<*>) {
        val launch = {
            val intent = Intent(this, activityClass).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ 只能使用 PendingIntent 版本，Intent 版本会抛 UnsupportedOperationException
                val pendingIntent = PendingIntent.getActivity(
                    this, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
        if (isLocked) unlockAndRun { launch() } else launch()
    }
}
