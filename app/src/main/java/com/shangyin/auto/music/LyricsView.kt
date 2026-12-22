package com.shangyin.auto.music

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.TextPaint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * v4.3.3 阶段二-2：沉浸式歌词视图（纯 Canvas 自绘，不持有子 View）。
 *
 * 本版在 v4.3.3 初版基础上重写了滚动模型，做到：
 * 1. 当前行居中高亮，上下行按与中心距离渐隐；
 * 2. 随播放进度自动滚动（ValueAnimator 平滑位移，不逐帧重建 View）；
 * 3. 手指可上下拖动浏览，拖动 / 松手后 3 秒内不强制拉回当前行；
 * 4. 轻量刷新：仅在行切换、行内进度变化超阈值或拖动时 invalidate；
 * 5. 无歌词时显示明确占位文案（而不是空白）。
 *
 * 对外 API 与初版保持一致（setLyric / setColors / setEmptyHint / updatePosition / onSeekTo），
 * 便于 MusicExtras 继续复用。
 */
class LyricsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class Line(val timeMs: Long, val text: String, val translated: String = "")

    private val mainPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(16f)
        textAlign = Paint.Align.CENTER
        color = normalColor
    }

    private val activePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(19f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        color = highlightColor
    }

    private val transPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(12f)
        textAlign = Paint.Align.CENTER
        color = dimColor
    }

    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(14f)
        textAlign = Paint.Align.CENTER
        color = dimColor
    }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var lines: List<Line> = emptyList()
    private var hint: String = "暂无歌词"
    private var activeIndex = -1
    private var progressInLine = 0f

    private var highlightColor: Int = Color.WHITE
    private var normalColor: Int = Color.parseColor("#B3FFFFFF")
    private var dimColor: Int = Color.parseColor("#66FFFFFF")

    /** 当前内容纵向平移量：screenY(i) = offsetY + i * lineHeight + lineHeight / 2 */
    private var offsetY = 0f
    private var scrollAnim: ValueAnimator? = null

    private var dragging = false
    private var downY = 0f
    private var downX = 0f
    private var baseOffset = 0f
    /** 手动拖动 / 点击跳转后的保护截止时间（uptimeMillis），此期间不自动拉回当前行 */
    private var manualUntil = 0L

    private val lineHeight: Float get() = dp(46f)
    private val touchSlop: Float get() = dp(8f)

    /** 点击某一行跳转到该行时间点 */
    var onSeekTo: ((Long) -> Unit)? = null

    fun setColors(active: Int, normal: Int, dim: Int) {
        highlightColor = active
        normalColor = normal
        dimColor = dim
        activePaint.color = active
        mainPaint.color = normal
        transPaint.color = dim
        hintPaint.color = dim
        invalidate()
    }

    fun setEmptyHint(text: String) {
        hint = text
        lines = emptyList()
        activeIndex = -1
        progressInLine = 0f
        offsetY = 0f
        cancelScrollAnim()
        invalidate()
    }

    fun setLyric(lrc: String?, translation: String? = null) {
        val parsed = parseLrc(lrc, translation)
        lines = parsed
        activeIndex = -1
        progressInLine = 0f
        offsetY = 0f
        manualUntil = 0L
        cancelScrollAnim()
        invalidate()
    }

    fun hasLyric(): Boolean = lines.isNotEmpty()

    fun updatePosition(positionMs: Long) {
        if (lines.isEmpty()) return
        val idx = indexOf(positionMs)
        val inLine: Float = if (idx >= 0) {
            val start = lines[idx].timeMs
            val end = lines.getOrNull(idx + 1)?.timeMs ?: (start + 5000L)
            val span = (end - start).coerceAtLeast(400L)
            ((positionMs - start).toFloat() / span).coerceIn(0f, 1f)
        } else 0f

        val lineChanged = idx != activeIndex
        val progressChanged = abs(inLine - progressInLine) >= 0.04f
        activeIndex = idx
        progressInLine = inLine

        if (lineChanged) {
            // 手动拖动保护期 / 正在拖动时，只更新高亮，不强制把视图拉回当前行
            if (!dragging && SystemClock.uptimeMillis() >= manualUntil) {
                animateToActive()
            }
            invalidate()
        } else if (progressChanged && !dragging) {
            invalidate()
        }
    }

    private fun indexOf(positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        var lo = 0
        var hi = lines.size - 1
        var result = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (lines[mid].timeMs <= positionMs) {
                result = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return if (result < 0) 0 else result
    }

    // ---------------- 滚动控制 ----------------

    private fun targetOffset(index: Int): Float {
        val i = index.coerceAtLeast(0)
        return height / 2f - i * lineHeight - lineHeight / 2f
    }

    private fun animateToActive() {
        if (lines.isEmpty() || height == 0) return
        val target = targetOffset(activeIndex.coerceAtLeast(0))
        if (abs(target - offsetY) < 0.5f) {
            offsetY = target
            return
        }
        cancelScrollAnim()
        val anim = ValueAnimator.ofFloat(offsetY, target).apply {
            duration = 280L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                offsetY = it.animatedValue as Float
                invalidate()
            }
        }
        scrollAnim = anim
        anim.start()
    }

    private fun cancelScrollAnim() {
        scrollAnim?.let { runCatching { it.cancel() } }
        scrollAnim = null
    }

    private fun scheduleRestore() {
        postDelayed({
            if (!dragging && SystemClock.uptimeMillis() >= manualUntil) {
                animateToActive()
            }
        }, RESTORE_DELAY_MS + 40L)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        offsetY = targetOffset(activeIndex.coerceAtLeast(0))
    }

    // ---------------- 绘制 ----------------

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val centerY = h / 2f

        if (lines.isEmpty()) {
            canvas.drawText(hint, w / 2f, centerY + hintPaint.textSize / 3f, hintPaint)
            return
        }

        val lh = lineHeight
        val first = max(0, ((0f - offsetY) / lh).toInt() - 1)
        val last = min(lines.size - 1, ((h - offsetY) / lh).toInt() + 1)
        val maxWidth = w - dp(48f)

        for (i in first..last) {
            val line = lines[i]
            val lineCenter = offsetY + i * lh + lh / 2f
            val distance = abs(lineCenter - centerY)
            val ratio = (1f - distance / (lh * 2.8f)).coerceIn(0f, 1f)
            if (ratio <= 0.02f) continue

            val isActive = i == activeIndex
            val paint = if (isActive) activePaint else mainPaint
            val baseSize = if (isActive) dp(19f) else dp(16f)
            paint.textSize = baseSize * (0.90f + 0.12f * ratio)
            paint.alpha = (255 * (if (isActive) 1f else 0.30f + 0.62f * ratio)).toInt().coerceIn(0, 255)

            val text = ellipsize(line.text, paint, maxWidth)
            canvas.drawText(text, w / 2f, lineCenter + paint.textSize / 3f, paint)

            // 当前行的翻译 / 罗马音小字
            if (isActive && line.translated.isNotBlank()) {
                transPaint.alpha = (255 * 0.62f).toInt()
                canvas.drawText(
                    ellipsize(line.translated, transPaint, maxWidth),
                    w / 2f,
                    lineCenter + paint.textSize / 3f + dp(19f),
                    transPaint
                )
            }

            // 当前行底部进度条：有翻译时放在翻译下方，避免对撞
            if (isActive && progressInLine > 0f) {
                val barWidth = (w - dp(96f)) * progressInLine
                val hasTrans = line.translated.isNotBlank()
                val barTop = if (hasTrans) {
                    lineCenter + paint.textSize / 3f + dp(19f) + dp(8f)
                } else {
                    lineCenter + lh / 2f - dp(6f)
                }
                barPaint.color = highlightColor
                barPaint.alpha = 110
                canvas.drawRoundRect(
                    (w - barWidth) / 2f, barTop, (w + barWidth) / 2f, barTop + dp(2.5f),
                    dp(2f), dp(2f), barPaint
                )
            }
        }
    }

    // ---------------- 触摸：拖动浏览 + 点击跳转 ----------------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (lines.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                cancelScrollAnim()
                downY = event.y
                downX = event.x
                baseOffset = offsetY
                dragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - downY
                if (!dragging && abs(dy) > touchSlop && abs(dy) > abs(event.x - downX)) {
                    dragging = true
                }
                if (dragging) {
                    val minOffset = targetOffset(lines.size - 1) - dp(40f)
                    val maxOffset = dp(40f) // 首行允许略微下移
                    offsetY = (baseOffset + dy).coerceIn(min(minOffset, maxOffset), max(minOffset, maxOffset))
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val moved = abs(event.y - downY)
                if (!dragging && moved <= touchSlop) {
                    // 视为点击：跳转到点中那一行
                    val idx = ((event.y - offsetY) / lineHeight).toInt()
                    val target = lines.getOrNull(idx)
                    if (target != null) {
                        runCatching { onSeekTo?.invoke(target.timeMs) }
                        activeIndex = idx
                        manualUntil = SystemClock.uptimeMillis() + RESTORE_DELAY_MS
                        animateToActive()
                    }
                } else {
                    manualUntil = SystemClock.uptimeMillis() + RESTORE_DELAY_MS
                    scheduleRestore()
                }
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        cancelScrollAnim()
        super.onDetachedFromWindow()
    }

    // ---------------- 工具 ----------------

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 0) {
            val candidate = text.substring(0, end) + "…"
            if (paint.measureText(candidate) <= maxWidth) return candidate
            end--
        }
        return ""
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    companion object {
        private const val RESTORE_DELAY_MS = 3000L

        private val TIME_TAG = Regex("\\[(\\d{1,2}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")
        private val OFFSET_TAG = Regex("(?i)\\[offset:(-?\\d+)]")

        fun parseLrc(lrc: String?, translation: String? = null): List<Line> {
            if (lrc.isNullOrBlank()) return emptyList()
            // 读取 LRC 里的 [offset:xxx] 整体偏移（毫秒）
            val offset = OFFSET_TAG.findAll(lrc).mapNotNull { it.groupValues[1].toLongOrNull() }.firstOrNull() ?: 0L
            val map = LinkedHashMap<Long, String>()
            parseInto(lrc, map, offset)
            if (map.isEmpty()) return emptyList()
            val trans = LinkedHashMap<Long, String>()
            if (!translation.isNullOrBlank()) parseInto(translation, trans, offset)
            return map.keys.sorted().map { key ->
                Line(key, map[key] ?: "", trans[key] ?: "")
            }
        }

        private fun parseInto(raw: String?, into: MutableMap<Long, String>, offsetMs: Long = 0L) {
            if (raw.isNullOrBlank()) return
            raw.split('\n').forEach { line ->
                val matches = TIME_TAG.findAll(line).toList()
                if (matches.isEmpty()) return@forEach
                val text = line.substring(matches.last().range.last + 1).trim()
                if (text.isEmpty()) return@forEach
                matches.forEach { m ->
                    val min = m.groupValues[1].toLongOrNull()
                    val sec = m.groupValues[2].toLongOrNull()
                    if (min != null && sec != null) {
                        val fracRaw = m.groupValues[3]
                        val ms = when (fracRaw.length) {
                            1 -> fracRaw.toLongOrNull()?.times(100) ?: 0L
                            2 -> fracRaw.toLongOrNull()?.times(10) ?: 0L
                            3 -> fracRaw.toLongOrNull() ?: 0L
                            else -> 0L
                        }
                        val t = min * 60_000L + sec * 1000L + ms + offsetMs
                        if (t >= 0) into[t] = text
                    }
                }
            }
        }
    }
}
