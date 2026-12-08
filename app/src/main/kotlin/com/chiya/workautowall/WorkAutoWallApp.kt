package com.chiya.workautowall

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import com.chiya.workautowall.util.AppLog
import com.chiya.workautowall.util.WallpaperSwitcher
import com.chiya.workautowall.util.WallpaperSwitcher.SwitchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * Application：持有进程级的协程作用域与 [WallpaperSwitcher] 单例
 *
 * 切换操作放在进程级作用域中执行，而不是 Activity / TileService 自己的作用域：
 * 磁贴服务在点击后可能很快被解绑，Activity 也可能因壁纸取色变化被系统重建（HyperOS 常见），
 * 这些都不应打断切换或吞掉结果提示。
 */
class WorkAutoWallApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val switcher: WallpaperSwitcher by lazy { WallpaperSwitcher(this) }

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
    }

    /**
     * 在进程级作用域执行一次切换操作，完成后用 Toast 提示结果
     *
     * @param source 触发来源（tile / launcher / settings），仅用于日志
     * @return 可供调用方等待结果（例如 Activity 在完成后 finish）
     */
    fun launchSwitch(
        source: String,
        operation: suspend WallpaperSwitcher.() -> SwitchResult
    ): Deferred<SwitchResult> {
        return appScope.async {
            AppLog.i(TAG, "Switch requested from $source, state=${switcher.state.value}")
            val start = SystemClock.elapsedRealtime()
            val result = switcher.operation()
            AppLog.i(TAG, "Switch from $source finished: $result in ${SystemClock.elapsedRealtime() - start}ms")
            Toast.makeText(this@WorkAutoWallApp, result.messageRes, Toast.LENGTH_SHORT).show()
            result
        }
    }

    private companion object {
        const val TAG = "WorkAutoWallApp"
    }
}

val Context.app: WorkAutoWallApp
    get() = applicationContext as WorkAutoWallApp
