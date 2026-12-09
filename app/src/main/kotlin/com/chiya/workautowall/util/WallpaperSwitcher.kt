package com.chiya.workautowall.util

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.StringRes
import com.chiya.workautowall.R
import com.chiya.workautowall.util.WallpaperHelper.CropSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * 壁纸切换的唯一入口
 *
 * 磁贴、桌面图标、设置页都通过它切换，保证行为一致。
 * - 所有操作在 IO 线程执行，且不可被调用方取消（避免切到一半时 Activity 重建导致状态错乱）。
 * - 同一时间只允许一个操作；正在切换时再次触发直接返回 [SwitchResult.BUSY]，
 *   防止连点磁贴把壁纸切过去又切回来。
 * - 当前模式由"备份文件是否存在"决定：有备份 = 工作模式（个人壁纸已备份）。
 *
 * 通过 [WorkAutoWallApp.switcher][com.chiya.workautowall.WorkAutoWallApp.switcher] 获取单例。
 */
class WallpaperSwitcher(context: Context) {

    companion object {
        private const val TAG = "WallpaperSwitcher"
    }

    enum class Mode { WORK, PERSONAL }

    data class State(
        val mode: Mode,
        val hasWorkWallpaper: Boolean,
        /** 工作壁纸文件变化时改变，设置页据此刷新预览 */
        val workWallpaperStamp: Long = 0L,
        val busy: Boolean = false
    )

    enum class SwitchResult(@StringRes val messageRes: Int) {
        SWITCHED_TO_WORK(R.string.work_wallpaper_set_success),
        RESTORED_PERSONAL(R.string.personal_wallpaper_restored),
        ALREADY_WORK(R.string.already_work_mode_hint),
        NO_BACKUP(R.string.no_backup_file_hint),
        NO_WORK_WALLPAPER(R.string.no_work_wallpaper_hint),
        PERMISSION_REQUIRED(R.string.permission_denied_hint),
        LIVE_WALLPAPER_UNSUPPORTED(R.string.live_wallpaper_unsupported_hint),
        BUSY(R.string.switch_busy_hint),
        FAILED(R.string.wallpaper_switch_failed)
    }

    private val appContext = context.applicationContext
    private val helper = WallpaperHelper(appContext)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(readState())

    /** 当前状态；磁贴和设置页订阅它刷新界面 */
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * 按当前模式切换：生活 → 工作，工作 → 生活
     */
    suspend fun toggle(): SwitchResult = runSwitch {
        if (helper.hasBackup()) doRestorePersonal() else doSwitchToWork()
    }

    suspend fun switchToWork(): SwitchResult = runSwitch { doSwitchToWork() }

    suspend fun restorePersonal(): SwitchResult = runSwitch { doRestorePersonal() }

    /**
     * 把相册选中的图片复制为待裁剪文件（只写待裁剪文件，不影响当前工作壁纸，无需互斥）
     */
    suspend fun importPendingWorkWallpaper(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        helper.importPendingFromUri(uri)
    }

    /** 用户取消裁剪时丢弃待裁剪文件 */
    suspend fun discardPendingWorkWallpaper() = withContext(Dispatchers.IO) {
        helper.discardPending()
    }

    /**
     * "重新调整范围"前确保原图存在（兼容旧版本只保存了未裁剪工作壁纸的情况）
     *
     * @return 原图可用；正在切换时返回 false
     */
    suspend fun prepareRecrop(): Boolean = exclusive { helper.ensureOriginal() } ?: false

    suspend fun loadSavedCrop(): CropMath.Box? = withContext(Dispatchers.IO) { helper.loadSavedCrop() }

    suspend fun loadCropPreview(source: CropSource, maxSide: Int): WallpaperHelper.CropPreview? =
        withContext(Dispatchers.IO) { helper.loadCropPreview(source, maxSide) }

    /**
     * 按裁剪区域保存工作壁纸；如果当前处于工作模式，立即应用新壁纸（不影响已备份的个人壁纸）
     *
     * @return 保存是否成功；正在切换时返回 false
     */
    suspend fun saveCroppedWorkWallpaper(source: CropSource, crop: CropMath.Box): Boolean {
        return exclusive {
            val saved = helper.saveCroppedWorkWallpaper(source, crop)
            if (saved && helper.hasBackup() && !helper.applyWorkWallpaper()) {
                AppLog.w(TAG, "New work wallpaper saved but could not be applied")
            }
            saved
        } ?: false
    }

    /**
     * 删除个人壁纸备份（之后当前壁纸会被视为个人壁纸）
     */
    suspend fun deleteBackup(): Boolean = exclusive { helper.deleteBackup() } ?: false

    suspend fun loadWorkWallpaperPreview(maxSide: Int): Bitmap? = withContext(Dispatchers.IO) {
        helper.loadWorkWallpaperPreview(maxSide)
    }

    /**
     * 从文件重新读取状态（文件可能在别处被改动），切换进行中时不刷新
     */
    fun refresh() {
        if (!mutex.isLocked) _state.value = readState()
    }

    private fun doSwitchToWork(): SwitchResult {
        if (helper.hasBackup()) return SwitchResult.ALREADY_WORK
        if (!helper.hasWorkWallpaper()) return SwitchResult.NO_WORK_WALLPAPER
        if (!StoragePermission.isGranted(appContext)) return SwitchResult.PERMISSION_REQUIRED
        if (helper.isLiveWallpaperActive()) return SwitchResult.LIVE_WALLPAPER_UNSUPPORTED

        if (!helper.backupCurrentWallpaper()) return SwitchResult.FAILED
        if (!helper.applyWorkWallpaper()) {
            // 壁纸未被改动，丢弃刚创建的备份即可回到原状态
            helper.deleteBackup()
            return SwitchResult.FAILED
        }
        return SwitchResult.SWITCHED_TO_WORK
    }

    private fun doRestorePersonal(): SwitchResult {
        if (!helper.hasBackup()) return SwitchResult.NO_BACKUP
        return if (helper.restoreBackupWallpaper()) {
            SwitchResult.RESTORED_PERSONAL
        } else {
            SwitchResult.FAILED
        }
    }

    /**
     * 在 IO 线程、互斥锁内执行，不可取消；锁被占用时返回 null（调用方映射为 BUSY）
     */
    private suspend fun <T> exclusive(block: () -> T): T? {
        if (!mutex.tryLock()) {
            AppLog.i(TAG, "Operation ignored, another switch is in progress")
            return null
        }
        _state.value = _state.value.copy(busy = true)
        try {
            return withContext(Dispatchers.IO + NonCancellable) {
                try {
                    block()
                } finally {
                    _state.value = readState()
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun runSwitch(block: () -> SwitchResult): SwitchResult {
        val result = exclusive(block) ?: SwitchResult.BUSY
        AppLog.i(TAG, "Switch result: $result")
        return result
    }

    private fun readState() = State(
        mode = if (helper.hasBackup()) Mode.WORK else Mode.PERSONAL,
        hasWorkWallpaper = helper.hasWorkWallpaper(),
        workWallpaperStamp = helper.workWallpaperStamp()
    )
}
