package com.shangyin.auto.music

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.FileOutputStream
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * v4.3.14：可复用图片裁剪弹窗。
 *
 * 两处入口共用同一实现：
 *  1) 设置页「主题自定义 - 本地图片」选图后裁剪；
 *  2) 「歌词界面自定义 - 本地图片」选图后裁剪。
 *
 * 能力：单指拖动、双指缩放、双击复位；裁剪框按调用方给定的宽高比居中固定，图片始终铺满裁剪框；
 * 确认后把结果写入应用缓存目录（cache/crop）并以 file URI 回调，取消回调 null。
 */
class ImageCropDialog(private val activity: AppCompatActivity) {

    /**
     * @param source 原图 URI（content:// 或 file:// 均可）
     * @param aspect 裁剪框宽高比（width / height），如竖屏全屏背景传 屏宽/屏高
     * @param onResult 确认返回缓存文件 URI，取消或解码失败返回 null
     */
    fun show(source: Uri, aspect: Float, onResult: (Uri?) -> Unit) {
        val src = decode(source)
        if (src == null) {
            onResult(null)
            return
        }
        val ratio = if (aspect > 0.01f) aspect else 1f
        var delivered = false

        val cropView = CropView(activity, src).apply { this.aspect = ratio }

        val title = TextView(activity).apply {
            text = L("裁剪图片", "Crop image")
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cancelBtn = actionText(L("取消", "Cancel"), Color.parseColor("#D9FFFFFF"))
        val okBtn = actionText(L("确定", "OK"), Color.parseColor("#4CD58A"))

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setBackgroundColor(Color.parseColor("#B3000000"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.TOP }
            addView(cancelBtn)
            addView(title)
            addView(okBtn)
        }

        val hint = TextView(activity).apply {
            text = L(
                "拖动调整位置 · 双指缩放 · 双击复位",
                "Drag to move · Pinch to zoom · Double tap to reset"
            )
            textSize = 12f
            setTextColor(Color.parseColor("#CCFFFFFF"))
            includeFontPadding = false
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM
                bottomMargin = dp(26)
            }
        }

        val rootView = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            addView(cropView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            addView(topBar)
            addView(hint)
        }

        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(rootView)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            if (!delivered) runCatching { onResult(null) }
            runCatching { if (!src.isRecycled) src.recycle() }
        }

        fun finish(apply: Boolean) {
            if (apply) {
                val cropped = runCatching { cropView.cropResult() }.getOrNull()
                if (cropped != null) {
                    val saved = runCatching { saveToCache(cropped) }.getOrNull()
                    runCatching { if (!cropped.isRecycled) cropped.recycle() }
                    if (saved != null) {
                        delivered = true
                        onResult(Uri.fromFile(saved))
                        runCatching { dialog.dismiss() }
                        return
                    }
                }
                toast(L("裁剪失败，请重试", "Crop failed"))
            }
            runCatching { dialog.dismiss() }
        }

        cancelBtn.setOnClickListener { finish(false) }
        okBtn.setOnClickListener { finish(true) }

        runCatching {
            dialog.show()
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }.onFailure {
            toast(it.message ?: "crop dialog failed")
            runCatching { dialog.dismiss() }
        }
    }

    private fun saveToCache(bmp: Bitmap): File? {
        val dir = File(activity.cacheDir, "crop")
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = File(dir, "crop_${System.currentTimeMillis()}.jpg")
        return runCatching {
            FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            if (file.length() > 0L) file else null
        }.getOrNull()
    }

    private fun decode(uri: Uri): Bitmap? = runCatching {
        val cr = activity.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        val limit = 2400
        while (bounds.outWidth / sample > limit || bounds.outHeight / sample > limit) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }.getOrNull()

    private fun actionText(text: String, tint: Int): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        setTextColor(tint)
        includeFontPadding = false
        setPadding(dp(10), dp(8), dp(10), dp(8))
        isClickable = true
    }

    private fun toast(message: String) {
        runCatching { android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun L(zh: String, en: String): String = if (I18n.isEnglish()) en else zh

    // ------------------------------------------------------------------ 裁剪画布

    private class CropView(context: Context, private val src: Bitmap) : View(context) {

        /** 裁剪框宽高比（宽 / 高） */
        var aspect: Float = 1f

        private val matrix = Matrix()
        private val savedMatrix = Matrix()
        private val cropRect = RectF()
        private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB3000000.toInt() }
        private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = 0xFFFFFFFF.toInt()
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(0.8f)
            color = 0x4DFFFFFF
        }

        private var lastX = 0f
        private var lastY = 0f
        private var startDist = 0f
        private var settled = false

        private val gesture = GestureDetector(context, object :
            GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                resetTransform()
                invalidate()
                return true
            }
        })

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            resetTransform()
        }

        /** 计算裁剪框并让图片按 cover 铺满 */
        private fun resetTransform() {
            if (width == 0 || height == 0) return
            var cw = width.toFloat()
            var ch = cw / aspect
            val maxH = height * 0.66f
            if (ch > maxH) {
                ch = maxH
                cw = ch * aspect
            }
            val left = (width - cw) / 2f
            val top = (height - ch) / 2f
            cropRect.set(left, top, left + cw, top + ch)

            val scale = max(cw / src.width, ch / src.height)
            matrix.reset()
            matrix.postScale(scale, scale)
            matrix.postTranslate(
                cropRect.centerX() - src.width * scale / 2f,
                cropRect.centerY() - src.height * scale / 2f
            )
            clampToCrop()
            settled = true
        }

        /** 把图片拉回裁剪框内，保证始终铺满不露黑边 */
        private fun clampToCrop() {
            val mapped = RectF(0f, 0f, src.width.toFloat(), src.height.toFloat())
            matrix.mapRect(mapped)
            var dx = 0f
            var dy = 0f
            if (mapped.width() <= cropRect.width()) {
                dx = cropRect.centerX() - mapped.centerX()
            } else {
                if (mapped.left > cropRect.left) dx = cropRect.left - mapped.left
                if (mapped.right < cropRect.right) dx = cropRect.right - mapped.right
            }
            if (mapped.height() <= cropRect.height()) {
                dy = cropRect.centerY() - mapped.centerY()
            } else {
                if (mapped.top > cropRect.top) dy = cropRect.top - mapped.top
                if (mapped.bottom < cropRect.bottom) dy = cropRect.bottom - mapped.bottom
            }
            if (dx != 0f || dy != 0f) matrix.postTranslate(dx, dy)
        }

        private fun spacing(event: MotionEvent): Float {
            if (event.pointerCount < 2) return 0f
            val dx = event.getX(1) - event.getX(0)
            val dy = event.getY(1) - event.getY(0)
            return kotlin.math.sqrt(dx * dx + dy * dy)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!settled) return false
            gesture.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    savedMatrix.set(matrix)
                    lastX = event.x
                    lastY = event.y
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    savedMatrix.set(matrix)
                    startDist = spacing(event)
                }

                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount >= 2) {
                        val dist = spacing(event)
                        if (startDist > 0f && dist > 0f) {
                            val candidate = Matrix(savedMatrix)
                            val s = dist / startDist
                            val midX = (event.getX(0) + event.getX(1)) / 2f
                            val midY = (event.getY(0) + event.getY(1)) / 2f
                            candidate.postScale(s, s, midX, midY)
                            val probe = RectF(0f, 0f, src.width.toFloat(), src.height.toFloat())
                            candidate.mapRect(probe)
                            // 缩得太小会露黑边，直接忽略这次缩放
                            if (probe.width() >= cropRect.width() - 1f &&
                                probe.height() >= cropRect.height() - 1f
                            ) {
                                matrix.set(candidate)
                                clampToCrop()
                            }
                        }
                    } else {
                        val candidate = Matrix(savedMatrix)
                        candidate.postTranslate(event.x - lastX, event.y - lastY)
                        matrix.set(candidate)
                        clampToCrop()
                    }
                    invalidate()
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    // 抬起一指后重置基准，避免后续单指拖动跳变
                    savedMatrix.set(matrix)
                    if (event.pointerCount >= 1) {
                        val remain = if (event.actionIndex == 0) 1 else 0
                        lastX = event.getX(remain)
                        lastY = event.getY(remain)
                    }
                    startDist = 0f
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    savedMatrix.set(matrix)
                    startDist = 0f
                }
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawBitmap(src, matrix, bgPaint)

            // 裁剪框外压暗：上下 + 左右四块
            canvas.drawRect(0f, 0f, width.toFloat(), cropRect.top, maskPaint)
            canvas.drawRect(0f, cropRect.bottom, width.toFloat(), height.toFloat(), maskPaint)
            canvas.drawRect(0f, cropRect.top, cropRect.left, cropRect.bottom, maskPaint)
            canvas.drawRect(cropRect.right, cropRect.top, width.toFloat(), cropRect.bottom, maskPaint)

            canvas.drawRect(cropRect, framePaint)
            // 三分线辅助构图
            val thirdW = cropRect.width() / 3f
            val thirdH = cropRect.height() / 3f
            for (i in 1..2) {
                canvas.drawLine(
                    cropRect.left + thirdW * i, cropRect.top,
                    cropRect.left + thirdW * i, cropRect.bottom, gridPaint
                )
                canvas.drawLine(
                    cropRect.left, cropRect.top + thirdH * i,
                    cropRect.right, cropRect.top + thirdH * i, gridPaint
                )
            }
        }

        /** 按当前变换裁出裁剪框内的像素 */
        fun cropResult(): Bitmap? {
            if (src.isRecycled || cropRect.width() < 1f || cropRect.height() < 1f) return null
            val inverse = Matrix()
            if (!matrix.invert(inverse)) return null
            val region = RectF(cropRect)
            inverse.mapRect(region)
            val l = floor(region.left).toInt().coerceIn(0, src.width - 1)
            val t = floor(region.top).toInt().coerceIn(0, src.height - 1)
            val r = region.right.toInt().coerceIn(l + 1, src.width)
            val b = region.bottom.toInt().coerceIn(t + 1, src.height)
            val w = r - l
            val h = b - t
            if (w <= 0 || h <= 0) return null
            return Bitmap.createBitmap(src, l, t, w, h)
        }

        private fun dp(value: Float): Float = value * resources.displayMetrics.density
    }
}
