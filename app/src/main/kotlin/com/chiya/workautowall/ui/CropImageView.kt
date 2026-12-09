package com.chiya.workautowall.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.chiya.workautowall.util.CropMath
import com.chiya.workautowall.util.CropMath.Box
import com.chiya.workautowall.util.CropMath.Transform

/**
 * 固定比例裁剪 View：裁剪框不动，用户双指缩放、单指拖动图片
 *
 * 为什么自研而不用第三方裁剪库：需求只有"固定屏幕比例 + 缩放拖动"，
 * 自研几百行即可，且不引入额外依赖（项目要求不引入有副作用的模块）。
 * 坐标计算全部在 [CropMath] 中，View 只负责手势和绘制。
 *
 * 图片始终铺满裁剪框（不会出现空白），默认居中铺满，等同系统默认裁剪效果。
 */
class CropImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 裁剪区域变化时回调（归一化区域），用于实时显示输出分辨率 */
    var onCropChanged: ((Box) -> Unit)? = null

    private var bitmap: Bitmap? = null
    private var frameAspect = 9f / 16f
    private var frame = Box(0f, 0f, 0f, 0f)
    private var transform = Transform(1f, 0f, 0f)

    /** 布局完成前设置的初始区域，等尺寸确定后再应用 */
    private var pendingCrop: Box? = null

    private val density = resources.displayMetrics.density
    private val framePadding = 24 * density
    private val drawMatrix = Matrix()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val dimPaint = Paint().apply { color = 0x99000000.toInt() }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 1.5f * density
    }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x66FFFFFF
        strokeWidth = 1f * density
    }

    private var lastX = 0f
    private var lastY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                updateTransform(
                    CropMath.zoom(transform, detector.scaleFactor, detector.focusX, detector.focusY)
                )
                return true
            }
        }
    )

    /**
     * 设置图片与裁剪框比例
     *
     * @param aspect 裁剪框宽 / 高（即屏幕宽高比）
     * @param initialCrop 初始归一化区域；null 表示居中铺满
     */
    fun setImage(image: Bitmap, aspect: Float, initialCrop: Box?) {
        bitmap = image
        frameAspect = aspect
        pendingCrop = initialCrop
        if (width > 0 && height > 0) layoutFrame()
        invalidate()
    }

    /** 当前裁剪区域（归一化，相对于摆正后的图片） */
    fun currentCrop(): Box? {
        val image = bitmap ?: return null
        if (frame.width <= 0f) return pendingCrop
        return CropMath.cropOf(transform, image.width, image.height, frame)
    }

    /** 恢复为居中铺满 */
    fun reset() {
        val image = bitmap ?: return
        updateTransform(CropMath.defaultTransform(image.width, image.height, frame))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 尺寸变化（如旋转）前先记下当前区域，换框后按区域恢复
        if (pendingCrop == null && frame.width > 0f) pendingCrop = currentCrop()
        layoutFrame()
    }

    /**
     * 在 View 中放置尽可能大、比例为 [frameAspect] 的居中裁剪框，并应用待恢复的区域
     */
    private fun layoutFrame() {
        val image = bitmap ?: return
        val availW = width - 2 * framePadding
        val availH = height - 2 * framePadding
        if (availW <= 0f || availH <= 0f) return
        val (frameW, frameH) = if (availW / availH > frameAspect) {
            availH * frameAspect to availH
        } else {
            availW to availW / frameAspect
        }
        val left = (width - frameW) / 2f
        val top = (height - frameH) / 2f
        frame = Box(left, top, left + frameW, top + frameH)

        val crop = pendingCrop
        pendingCrop = null
        updateTransform(
            if (crop != null) {
                CropMath.transformFor(crop, image.width, image.height, frame)
            } else {
                CropMath.defaultTransform(image.width, image.height, frame)
            }
        )
    }

    private fun updateTransform(t: Transform) {
        val image = bitmap ?: return
        transform = CropMath.clamp(t, image.width, image.height, frame)
        invalidate()
        onCropChanged?.invoke(CropMath.cropOf(transform, image.width, image.height, frame))
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null || !isEnabled) return false
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // 抬起的是正在跟踪的手指时，改为跟踪剩下的一根，避免画面跳动
                val upIndex = event.actionIndex
                if (event.getPointerId(upIndex) == activePointerId) {
                    val newIndex = if (upIndex == 0) 1 else 0
                    activePointerId = event.getPointerId(newIndex)
                    lastX = event.getX(newIndex)
                    lastY = event.getY(newIndex)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointerId)
                if (index >= 0) {
                    val x = event.getX(index)
                    val y = event.getY(index)
                    if (!scaleDetector.isInProgress) {
                        updateTransform(transform.copy(tx = transform.tx + x - lastX, ty = transform.ty + y - lastY))
                    }
                    lastX = x
                    lastY = y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val image = bitmap ?: return
        drawMatrix.setScale(transform.scale, transform.scale)
        drawMatrix.postTranslate(transform.tx, transform.ty)
        canvas.drawBitmap(image, drawMatrix, bitmapPaint)

        // 框外压暗（四块矩形，兼容 API 24，不依赖 clipOutRect）
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, frame.top, dimPaint)
        canvas.drawRect(0f, frame.bottom, w, h, dimPaint)
        canvas.drawRect(0f, frame.top, frame.left, frame.bottom, dimPaint)
        canvas.drawRect(frame.right, frame.top, w, frame.bottom, dimPaint)

        // 三分线辅助构图
        for (i in 1..2) {
            val x = frame.left + frame.width * i / 3f
            val y = frame.top + frame.height * i / 3f
            canvas.drawLine(x, frame.top, x, frame.bottom, guidePaint)
            canvas.drawLine(frame.left, y, frame.right, y, guidePaint)
        }
        canvas.drawRect(frame.left, frame.top, frame.right, frame.bottom, borderPaint)
    }
}
