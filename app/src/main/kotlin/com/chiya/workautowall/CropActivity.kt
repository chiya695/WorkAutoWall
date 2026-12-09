package com.chiya.workautowall

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.chiya.workautowall.databinding.ActivityCropBinding
import com.chiya.workautowall.util.AppLog
import com.chiya.workautowall.util.CropMath
import com.chiya.workautowall.util.ImageSizing
import com.chiya.workautowall.util.ScreenInfo
import com.chiya.workautowall.util.WallpaperHelper.CropSource
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * 工作壁纸裁剪页
 *
 * 裁剪框固定为本机屏幕宽高比，框内即壁纸实际显示范围（壁纸与屏幕同比例时系统不再裁剪）。
 * 来源为新选的图片（[CropSource.PENDING]）或已保存的原图（[CropSource.ORIGINAL]，重新调整）。
 * 取消时丢弃新选的图片，当前工作壁纸不受影响；设置页通过切换器状态感知保存结果。
 */
class CropActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "CropActivity"
        private const val EXTRA_SOURCE = "source"
        private const val KEY_CROP = "crop"
        private const val KEY_SAVING = "saving"

        fun intent(context: Context, source: CropSource): Intent =
            Intent(context, CropActivity::class.java).putExtra(EXTRA_SOURCE, source.name)
    }

    private lateinit var binding: ActivityCropBinding
    private lateinit var source: CropSource
    private lateinit var screen: ScreenInfo
    private val switcher get() = app.switcher

    /** 摆正后原图的完整尺寸，加载完成前为 0 */
    private var imageWidth = 0
    private var imageHeight = 0
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCropBinding.inflate(layoutInflater)
        setContentView(binding.root)

        source = intent.getStringExtra(EXTRA_SOURCE)
            ?.let { runCatching { CropSource.valueOf(it) }.getOrNull() }
            ?: CropSource.PENDING
        screen = ScreenInfo.read(this)

        binding.cropView.onCropChanged = { updateOutputInfo(it) }
        binding.btnCancel.setOnClickListener { cancel() }
        binding.btnReset.setOnClickListener { binding.cropView.reset() }
        binding.btnConfirm.setOnClickListener { confirm() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = cancel()
        })
        setControlsEnabled(false)

        if (savedInstanceState?.getBoolean(KEY_SAVING) == true) {
            // 保存进行中被重建：保存在进程级作用域继续完成并提示，设置页按文件变化刷新预览
            AppLog.i(TAG, "Recreated while saving, finishing")
            finish()
            return
        }

        val restoredCrop = savedInstanceState?.getFloatArray(KEY_CROP)
            ?.takeIf { it.size == 4 }
            ?.let { CropMath.Box(it[0], it[1], it[2], it[3]) }
        loadImage(restoredCrop)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SAVING, saving)
        // HyperOS 换壁纸后可能因取色变化重建 Activity，保留用户已调整的范围
        binding.cropView.currentCrop()?.let {
            outState.putFloatArray(KEY_CROP, floatArrayOf(it.left, it.top, it.right, it.bottom))
        }
    }

    private fun loadImage(restoredCrop: CropMath.Box?) {
        // 预览按屏幕长边降采样，足够在屏幕上清晰显示，又不会占用过多内存
        val maxSide = maxOf(screen.widthPx, screen.heightPx)
        lifecycleScope.launch {
            val preview = switcher.loadCropPreview(source, maxSide)
            binding.progress.visibility = View.GONE
            if (preview == null) {
                Toast.makeText(this@CropActivity, R.string.crop_load_failed, Toast.LENGTH_SHORT).show()
                cancel()
                return@launch
            }
            imageWidth = preview.imageWidth
            imageHeight = preview.imageHeight
            val initialCrop = restoredCrop
                ?: if (source == CropSource.ORIGINAL) switcher.loadSavedCrop() else null
            binding.cropView.setImage(
                preview.preview,
                screen.widthPx.toFloat() / screen.heightPx,
                initialCrop
            )
            setControlsEnabled(true)
        }
    }

    /**
     * 显示实际输出分辨率（与保存时的计算一致），低于屏幕分辨率时提示
     */
    private fun updateOutputInfo(crop: CropMath.Box) {
        if (imageWidth <= 0) return
        val rect = CropMath.toPixels(crop, imageWidth, imageHeight)
        val sample = ImageSizing.sampleSizeToFit(rect.width, rect.height, ImageSizing.MAX_WALLPAPER_DIMENSION)
        val outW = rect.width / sample
        val outH = rect.height / sample
        binding.tvOutputInfo.text =
            getString(R.string.crop_output_resolution, outW, outH, screen.widthPx, screen.heightPx)
        binding.tvLowResWarning.visibility = if (outW < screen.widthPx) View.VISIBLE else View.GONE
    }

    private fun confirm() {
        val crop = binding.cropView.currentCrop() ?: return
        saving = true
        setControlsEnabled(false)
        binding.progress.visibility = View.VISIBLE
        binding.tvOutputInfo.setText(R.string.crop_saving)
        AppLog.i(TAG, "Confirm crop from $source: $crop")
        // 在进程级作用域保存并提示：工作模式下保存会立即换壁纸，HyperOS 可能因此重建本页，
        // 不能让保存结果随本页的协程一起丢失
        val result = app.appScope.async {
            val saved = switcher.saveCroppedWorkWallpaper(source, crop)
            Toast.makeText(
                app,
                if (saved) R.string.work_wallpaper_saved else R.string.work_wallpaper_save_failed,
                Toast.LENGTH_SHORT
            ).show()
            saved
        }
        lifecycleScope.launch {
            if (result.await()) {
                finish()
            } else {
                saving = false
                binding.progress.visibility = View.GONE
                updateOutputInfo(crop)
                setControlsEnabled(true)
            }
        }
    }

    private fun cancel() {
        if (saving) return
        if (source == CropSource.PENDING) {
            app.appScope.launch { switcher.discardPendingWorkWallpaper() }
        }
        finish()
    }

    private fun setControlsEnabled(enabled: Boolean) {
        binding.btnConfirm.isEnabled = enabled
        binding.btnReset.isEnabled = enabled
        binding.cropView.isEnabled = enabled
    }
}
