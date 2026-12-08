package com.chiya.workautowall.util

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import com.chiya.workautowall.BuildConfig
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 应用日志：同时输出到 logcat 和私有目录文件
 *
 * 为什么需要文件日志：HyperOS 会丢弃普通应用 Debug/Info 级别的 logcat 输出，
 * 且系统日志量大、环形缓冲区几分钟就被冲掉，脱离电脑时发生的问题事后无法排查。
 *
 * - 仅 debug 构建写文件（[BuildConfig.DEBUG]），release 构建只走 logcat。
 * - 文件位于 `files/logs/`，`app.log` 超过 [MAX_FILE_BYTES] 时轮转为 `app.log.1`，总量不超过约 512 KB。
 * - 写入在单独的后台线程执行；崩溃时同步写入，保证堆栈落盘。
 * - 读取（debug 版）：`adb shell run-as com.chiya.workautowall cat files/logs/app.log`
 */
object AppLog {

    private const val MAX_FILE_BYTES = 256 * 1024L
    private const val FILE_NAME = "app.log"

    private val fileEnabled = BuildConfig.DEBUG
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "AppLog") }
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val lock = Any()

    @Volatile
    private var logFile: File? = null

    /**
     * 在 Application.onCreate 中调用：确定日志文件位置、写入设备信息、记录未捕获异常
     */
    fun init(context: Context) {
        if (!fileEnabled) return
        val dir = File(context.filesDir, "logs").apply { mkdirs() }
        logFile = File(dir, FILE_NAME)

        i(
            "AppLog",
            "===== 进程启动 pid=${Process.myPid()} v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) " +
                "${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE}(API ${Build.VERSION.SDK_INT}) " +
                "build=${Build.DISPLAY} ====="
        )

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // 进程即将结束，不能交给后台线程，直接同步写入
            append(format('E', "Crash", "Uncaught exception in ${thread.name}", throwable))
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun d(tag: String, msg: String) {
        Log.d(tag, msg)
        enqueue('D', tag, msg, null)
    }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        enqueue('I', tag, msg, null)
    }

    fun w(tag: String, msg: String, tr: Throwable? = null) {
        Log.w(tag, msg, tr)
        enqueue('W', tag, msg, tr)
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        Log.e(tag, msg, tr)
        enqueue('E', tag, msg, tr)
    }

    private fun enqueue(level: Char, tag: String, msg: String, tr: Throwable?) {
        if (logFile == null) return
        val line = format(level, tag, msg, tr)
        writer.execute { append(line) }
    }

    private fun format(level: Char, tag: String, msg: String, tr: Throwable?): String {
        val time = synchronized(timeFormat) { timeFormat.format(Date()) }
        val sb = StringBuilder()
            .append(time).append(' ').append(level).append('/').append(tag)
            .append(" [").append(Thread.currentThread().name).append("] ")
            .append(msg).append('\n')
        if (tr != null) sb.append(Log.getStackTraceString(tr)).append('\n')
        return sb.toString()
    }

    private fun append(text: String) {
        val file = logFile ?: return
        synchronized(lock) {
            try {
                if (file.length() > MAX_FILE_BYTES) {
                    val rotated = File(file.parentFile, "$FILE_NAME.1")
                    rotated.delete()
                    file.renameTo(rotated)
                }
                FileWriter(file, true).use { it.write(text) }
            } catch (e: Exception) {
                // 日志失败不能影响主功能
                Log.w("AppLog", "Failed to write log file", e)
            }
        }
    }
}
