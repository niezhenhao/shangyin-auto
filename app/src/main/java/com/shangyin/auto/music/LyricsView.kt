package com.shangyin.auto.music

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.text.TextPaint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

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

    // ---------------- v4.3.14：歌词界面自定义（单色 / 双色渐变 / 背景图） ----------------
    /** setColors 传入的默认三色（主题色），自定义样式关闭时回落到这里 */
    private var defaultHighlightColor: Int = Color.WHITE
    private var defaultNormalColor: Int = Color.parseColor("#B3FFFFFF")
    private var defaultDimColor: Int = Color.parseColor("#66FFFFFF")

    /** 单色歌词色（0 = 跟随默认配色） */
    private var customColor: Int = 0
    /** 双色渐变开关，开启后当前行文字按水平渐变着色（逐字填充等动效保留） */
    private var lyricGradientOn: Boolean = false
    private var lyricGradStart: Int = 0
    private var lyricGradEnd: Int = 0

    /** 歌词页背景图（绘制在本视图最底层，CENTER_CROP 铺满 + 暗化遮罩） */
    private var bgBitmap: Bitmap? = null
    private var bgUriText: String = ""
    private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bgScrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bgDstRect = RectF()
    private var bgScrimShaderH: Float = -1f

    /**
     * v4.3.14：应用一套歌词样式（竖屏 / 横屏各一份，由 MusicStore 持久化）。
     *
     * 与 [setColors] 的关系：setColors 记下主题默认三色，本方法按自定义项覆盖，
     * 保证「未自定义」时外观与改造前完全一致。
     */
    fun setLyricStyle(style: MusicStore.LyricStyle) {
        customColor = style.color
        lyricGradientOn = style.gradientOn
        lyricGradStart = if (style.gradStart != 0) style.gradStart else SettingsPage.PALETTE[2]
        lyricGradEnd = if (style.gradEnd != 0) style.gradEnd else SettingsPage.PALETTE[0]
        applyStyleColors()
        // v4.3.15：背景图不再画在歌词控件内部（那样只覆盖中间歌词区域），
        // 改由歌词页的整屏背景层渲染，这里只做释放，避免同一张图解码两份。
        releaseBackground()
        bgUriText = ""
        invalidate()
    }

    /** 按自定义项覆盖三色；渐变开启时高亮行主体改由渐变着色器绘制 */
    private fun applyStyleColors() {
        val active: Int = when {
            customColor != 0 -> customColor
            else -> defaultHighlightColor
        }
        highlightColor = if (lyricGradientOn) lyricGradEnd else active
        normalColor =
            if (customColor != 0) withAlpha(customColor, 0.70f) else defaultNormalColor
        dimColor = if (customColor != 0) withAlpha(customColor, 0.40f) else defaultDimColor
        activePaint.color = highlightColor
        mainPaint.color = normalColor
        transPaint.color = dimColor
        hintPaint.color = dimColor
    }

    /** 加载 / 释放背景图（content:// 与 file:// 都走 ContentResolver） */
    private fun loadBackground(uriText: String) {
        if (uriText == bgUriText && bgBitmap != null) return
        releaseBackground()
        bgUriText = uriText
        if (uriText.isBlank()) {
            invalidate()
            return
        }
        bgBitmap = runCatching { decodeBackground(Uri.parse(uriText)) }.getOrNull()
        invalidate()
    }

    private fun decodeBackground(uri: Uri): Bitmap? {
        val cr = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = max(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= BACKGROUND_MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun releaseBackground() {
        val bmp = bgBitmap ?: return
        bgBitmap = null
        runCatching { if (!bmp.isRecycled) bmp.recycle() }
    }

    /** 背景图绘制：CENTER_CROP 铺满，再叠一层自上而下的暗化遮罩保证文字可读 */
    private fun drawBackground(canvas: Canvas, w: Float, h: Float) {
        val bmp = bgBitmap ?: return
        if (bmp.isRecycled || w <= 0f || h <= 0f) return
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f) return
        val scale = max(w / bw, h / bh)
        val dw = bw * scale
        val dh = bh * scale
        bgDstRect.set((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)
        bgPaint.alpha = 255
        canvas.drawBitmap(bmp, null, bgDstRect, bgPaint)
        if (bgScrimShaderH != h) {
            bgScrimShaderH = h
            bgScrimPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0x99000000.toInt(), 0xC8000000.toInt(), 0xE6000000.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w, h, bgScrimPaint)
    }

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

    /** v4.3.17：点击歌词空白处（未命中有效歌词行）时回调，用于切换系统栏显隐 */
    var onBlankTap: (() -> Unit)? = null

    fun setColors(active: Int, normal: Int, dim: Int) {
        defaultHighlightColor = active
        defaultNormalColor = normal
        defaultDimColor = dim
        applyStyleColors()
        invalidate()
    }

    fun setEmptyHint(text: String) {
        hint = text
        lines = emptyList()
        activeIndex = -1
        prevActiveIndex = -1
        progressInLine = 0f
        shownProgress = 0f
        offsetY = 0f
        cancelScrollAnim()
        invalidate()
    }

    fun setLyric(lrc: String?, translation: String? = null) {
        val parsed = parseLrc(lrc, translation)
        lines = parsed
        activeIndex = -1
        prevActiveIndex = -1
        progressInLine = 0f
        shownProgress = 0f
        activeEnterAt = SystemClock.uptimeMillis()
        offsetY = 0f
        manualUntil = 0L
        cancelScrollAnim()
        invalidate()
    }

    fun hasLyric(): Boolean = lines.isNotEmpty()

    // ---------------- v4.3.13：时间外推 + 节奏律动 ----------------
    /**
     * MediaPlayer 的进度播报是 500ms 一次，直接用回调值驱动歌词，行切换和高亮推进都会"卡半拍"，
     * 观感就是歌词和音乐对不上。这里把每次回调当作锚点，用 uptime 在两次回调之间线性外推播放位置，
     * 绘制时按屏幕刷新率平滑推进；竖版与横版歌词页共用本视图，故两端同时生效。
     */
    private var anchorPosMs = 0L
    private var anchorUptime = 0L
    private var playingFlag = false
    private var lineEnterAt = 0L

    // ---------------- v4.3.13：参考 Mineradio-paused 歌词舞台动效 ----------------
    /**
     * 动效参考项目 https://github.com/XxHuberrr/Mineradio-paused
     * （public/js/modules/02-visual/08-lyrics-display-modes.js 的 motionProfile、
     *  02-visual/11-lyrics-shaders.js 的逐字填充着色器、
     *  02-visual/14-stage-lyrics-rendering.js 的 tickMesh 行动画），按 Canvas 能力做了等价实现：
     * 1. 逐字卡拉OK填充：整行随进度从左到右染色，交界处保留羽化过渡（uProgress + uFeather）；
     * 2. 边缘发光 + 周期扫光：当前行随进度加亮边缘光晕，并叠加缓慢横扫的高光（uEdgeBoost / uSweep）；
     * 3. 行进入 / 退出曲线：新行按 smoothstep 在 enter 时长内滑入、放大、淡入，旧行按 exit 曲线退出；
     * 4. 呼吸漂浮：纵向双频正弦漂浮 + 缓慢缩放呼吸（motionStyle=float 的 floatAmp）；
     * 5. 行内漂移：随进度做 (0.5 - progress) 的轻微纵向漂移（contextDrift）。
     * 竖版与横版歌词页共用本视图，故两端同时生效。
     */
    private val motionEnterSec = 0.55f
    private val motionExitSec = 0.45f
    private val motionFloatAmp = 1.45f
    private val motionDriftPx: Float get() = dp(7f)

    /** 当前行成为高亮的时刻（行进入 / 上一行退出曲线的时间基准） */
    private var activeEnterAt = 0L
    /** 上一个高亮行，用于播放上一行的退出动画 */
    private var prevActiveIndex = -1
    /** 新行滑入方向：1 = 自下而上（行进方向），-1 = 自上而下（回退） */
    private var slideDir = 1f
    /** 逐字填充进度（缓动跟随 progressInLine，避免进度跳变时染色突跳） */
    private var shownProgress = 0f
    private var lastFrameAt = 0L
    private val animT0 = SystemClock.uptimeMillis()

    private val glowPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val sweepPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun setPlaying(playing: Boolean) {
        if (playing == playingFlag) return
        anchorPosMs = currentPositionEstimate()
        anchorUptime = SystemClock.uptimeMillis()
        playingFlag = playing
        invalidate()
    }

    private fun currentPositionEstimate(): Long {
        if (!playingFlag) return anchorPosMs
        return anchorPosMs + (SystemClock.uptimeMillis() - anchorUptime).coerceAtLeast(0L)
    }

    private fun progressOf(positionMs: Long, idx: Int): Float {
        if (idx < 0 || idx >= lines.size) return 0f
        val start = lines[idx].timeMs
        val end = lines.getOrNull(idx + 1)?.timeMs ?: (start + 5000L)
        val span = (end - start).coerceAtLeast(400L)
        return ((positionMs - start).toFloat() / span).coerceIn(0f, 1f)
    }

    fun updatePosition(positionMs: Long) {
        if (lines.isEmpty()) return
        // 真实进度到达即校准锚点，两次回调之间交给外推
        anchorPosMs = positionMs
        anchorUptime = SystemClock.uptimeMillis()
        val pos = currentPositionEstimate()
        val idx = indexOf(pos)
        progressInLine = progressOf(pos, idx)
        if (idx != activeIndex) {
            prevActiveIndex = activeIndex
            slideDir = if (activeIndex >= 0 && idx < activeIndex) -1f else 1f
            activeIndex = idx
            lineEnterAt = SystemClock.uptimeMillis()
            activeEnterAt = lineEnterAt
            shownProgress = 0f
            // 手动拖动保护期 / 正在拖动时，只更新高亮，不强制把视图拉回当前行
            if (!dragging && SystemClock.uptimeMillis() >= manualUntil) {
                animateToActive()
            }
        }
        if (playingFlag) postInvalidateOnAnimation() else invalidate()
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

        // v4.3.14：自定义背景图绘制在最底层（CENTER_CROP 铺满 + 暗化遮罩），空歌词时同样生效
        drawBackground(canvas, w, h)

        if (lines.isEmpty()) {
            canvas.drawText(hint, w / 2f, centerY + hintPaint.textSize / 3f, hintPaint)
            return
        }

        val nowMs = SystemClock.uptimeMillis()
        val dt = if (lastFrameAt == 0L) 0f else ((nowMs - lastFrameAt).coerceIn(0L, 100L)) / 1000f
        lastFrameAt = nowMs
        val nowSec = (nowMs - animT0) / 1000f

        // v4.3.13：绘制前用外推位置逐帧校正当前行与行内进度，消除 500ms 回调造成的歌词滞后
        val livePos = currentPositionEstimate()
        val liveIdx = indexOf(livePos)
        if (liveIdx != activeIndex) {
            prevActiveIndex = activeIndex
            slideDir = if (activeIndex >= 0 && liveIdx < activeIndex) -1f else 1f
            activeIndex = liveIdx
            lineEnterAt = nowMs
            activeEnterAt = nowMs
            shownProgress = 0f
            if (!dragging && nowMs >= manualUntil) animateToActive()
        }
        progressInLine = progressOf(livePos, liveIdx)

        // 逐字填充缓动：跳变较大时加速追赶，行刚进入时也稍快（等价于 motionProfile.progressEase）
        if (playingFlag) {
            val diff = progressInLine - shownProgress
            val rate = when {
                abs(diff) > 0.42f -> 34f
                nowMs - activeEnterAt < 160L -> 22f
                else -> 14f
            }
            shownProgress = approach(shownProgress, progressInLine, rate, dt)
        } else {
            shownProgress = progressInLine
        }

        val lh = lineHeight
        val first = max(0, ((0f - offsetY) / lh).toInt() - 1)
        val last = min(lines.size - 1, ((h - offsetY) / lh).toInt() + 1)
        val maxWidth = w - dp(48f)

        // 分两遍绘制：先画上下文行，再把当前行叠到最上层，避免高亮行的光晕被相邻行盖住
        for (pass in 0..1) {
            val wantActive = pass == 1
            for (i in first..last) {
                val isActive = i == activeIndex
                if (isActive != wantActive) continue

                val line = lines[i]
                val seed = (i * 1.37f) % (2f * PI.toFloat())
                val aIn = if (isActive) smooth01((nowMs - activeEnterAt) / 1000f / motionEnterSec) else 0f
                val aOut = if (!isActive && i == prevActiveIndex) {
                    smooth01((nowMs - activeEnterAt) / 1000f / motionExitSec)
                } else 0f

                var lineCenter = offsetY + i * lh + lh / 2f
                if (isActive) {
                    // 呼吸漂浮（双频正弦）+ 行内进度漂移 + 切行滑入位移（对应 contextDrift / floatAmp）
                    val floatY = (sin(nowSec * 0.92f + seed) * 0.050f +
                            sin(nowSec * 0.41f + seed * 0.7f) * 0.028f) * motionFloatAmp * lh * 0.30f
                    val driftY = (0.5f - shownProgress) * motionDriftPx
                    val slideY = (1f - aIn) * slideDir * lh * 0.55f
                    lineCenter += floatY + driftY + slideY
                } else if (aOut < 1f) {
                    lineCenter += -slideDir * lh * 0.18f * aOut
                }

                val distance = abs(lineCenter - centerY)
                val ratio = (1f - distance / (lh * 2.8f)).coerceIn(0f, 1f)
                if (!isActive && ratio <= 0.02f) continue

                if (isActive) {
                    drawActiveLine(canvas, w, lineCenter, line, maxWidth, nowSec, aIn, seed)
                } else {
                    val paint = mainPaint
                    paint.textSize = dp(16f) * (0.90f + 0.12f * ratio)
                    paint.shader = null
                    paint.clearShadowLayer()
                    val fade = 1f - 0.72f * aOut
                    paint.alpha = (255f * (0.30f + 0.62f * ratio) * fade).toInt().coerceIn(0, 255)
                    val text = ellipsize(line.text, paint, maxWidth)
                    canvas.drawText(text, w / 2f, lineCenter + paint.textSize * 0.33f, paint)
                }
            }
        }

        // v4.3.13：播放中按帧重绘，保证外推位置与动效连贯（竖版 / 横版同一视图，同步生效）
        if (playingFlag) postInvalidateOnAnimation()
    }

    /**
     * 当前高亮行：逐字卡拉OK填充 + 边缘光晕 + 周期扫光，等价于参考项目的 uProgress / uEdgeBoost / uSweep。
     * 已移除行下方进度条，行内推进全部由染色与光效体现。
     */
    private fun drawActiveLine(
        canvas: Canvas,
        w: Float,
        lineCenter: Float,
        line: Line,
        maxWidth: Float,
        nowSec: Float,
        aIn: Float,
        seed: Float
    ) {
        val paint = activePaint
        // 进入时轻微放大 + 缓慢呼吸缩放（float 风格的 scale 呼吸项）
        paint.textSize = dp(19f) * (1f + 0.06f * aIn + 0.018f * sin(nowSec * 0.72f + seed))
        val text = ellipsize(line.text, paint, maxWidth)
        if (text.isEmpty()) return
        val tw = paint.measureText(text).coerceAtLeast(1f)
        val left = w / 2f - tw / 2f
        val baseline = lineCenter + paint.textSize * 0.33f

        val fade = 0.18f + 0.82f * aIn
        val hiFull = withAlpha(highlightColor, fade)
        val baseDim = withAlpha(highlightColor, (0.40f + 0.12f * shownProgress) * fade)

        // v4.3.14：渐变模式下当前行文字按双色渐变着色；逐字填充 / 光晕 / 扫光 / 滑入 / 呼吸全部保留
        val bodyShader: Shader = if (lyricGradientOn) {
            karaokeGradientShader(
                left, tw, shownProgress,
                withAlpha(lyricGradStart, fade),
                withAlpha(lyricGradEnd, fade),
                baseDim
            )
        } else {
            karaokeShader(left, tw, shownProgress, hiFull, baseDim)
        }

        // 1) 边缘光晕：阴影半径随进度推进变亮
        glowPaint.textSize = paint.textSize
        glowPaint.shader = bodyShader
        glowPaint.setShadowLayer(
            dp(5f) + dp(4f) * shownProgress,
            0f,
            0f,
            withAlpha(highlightColor, (0.30f + 0.45f * shownProgress) * fade * 0.6f)
        )
        canvas.drawText(text, w / 2f, baseline, glowPaint)
        glowPaint.clearShadowLayer()
        glowPaint.shader = null

        // 2) 主体：逐字填充，交界处羽化
        paint.shader = bodyShader
        canvas.drawText(text, w / 2f, baseline, paint)
        paint.shader = null

        // 3) 扫光：高光以固定相位自左向右掠过当前行
        val sweepPhase = fract(nowSec * 0.28f)
        val sweepX = left + tw * (sweepPhase * 1.42f - 0.21f)
        sweepPaint.textSize = paint.textSize
        sweepPaint.shader = LinearGradient(
            sweepX - tw * 0.12f,
            0f,
            sweepX + tw * 0.12f,
            0f,
            intArrayOf(
                withAlpha(highlightColor, 0f),
                withAlpha(highlightColor, 0.42f * fade),
                withAlpha(highlightColor, 0f)
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawText(text, w / 2f, baseline, sweepPaint)
        sweepPaint.shader = null

        // 当前行的翻译 / 罗马音小字：随行进入淡入
        if (line.translated.isNotBlank()) {
            transPaint.alpha = (255f * 0.62f * aIn).toInt().coerceIn(0, 255)
            canvas.drawText(
                ellipsize(line.translated, transPaint, maxWidth),
                w / 2f,
                baseline + dp(20f),
                transPaint
            )
        }
    }

    private fun smooth01(v: Float): Float {
        val x = v.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    private fun approach(cur: Float, target: Float, rate: Float, dt: Float): Float {
        if (dt <= 0f) return cur
        val k = (1f - exp(-rate * dt)).coerceIn(0f, 1f)
        return cur + (target - cur) * k
    }

    private fun fract(v: Float): Float = v - floor(v)

    private fun withAlpha(color: Int, ratio: Float): Int {
        val a = (Color.alpha(color) * ratio.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    /** 逐字渐变：progress 之前为高亮色，交接处羽化，之后回落到低透明度底色 */
    private fun karaokeShader(left: Float, width: Float, progress: Float, hi: Int, base: Int): Shader {
        val p = progress.coerceIn(0f, 1f)
        val feather = 0.045f
        val positions = floatArrayOf(
            0f,
            (p - feather).coerceIn(0f, 1f),
            (p + feather * 0.4f).coerceIn(0f, 1f),
            1f
        )
        for (i in 1..3) if (positions[i] < positions[i - 1]) positions[i] = positions[i - 1]
        val colors = intArrayOf(hi, hi, base, base)
        return LinearGradient(left, 0f, left + width, 0f, colors, positions, Shader.TileMode.CLAMP)
    }

    /**
     * v4.3.14：双色渐变 + 逐字填充着色器。
     *
     * 已唱段在 [startColor] → [endColor] 之间水平采样，交接处羽化回落到 [baseColor]（未唱段暗色），
     * 因此「逐字填充」的观感完全保留，仅把单色高亮替换为双色渐变。
     */
    private fun karaokeGradientShader(
        left: Float,
        width: Float,
        progress: Float,
        startColor: Int,
        endColor: Int,
        baseColor: Int
    ): Shader {
        val p = progress.coerceIn(0f, 1f)
        val feather = 0.045f
        val sung = (p - feather).coerceAtLeast(0f)
        val samples = 12
        val posList = ArrayList<Float>(samples + 4)
        val colList = ArrayList<Int>(samples + 4)
        for (i in 0..samples) {
            val t = i.toFloat() / samples
            posList.add(sung * t)
            colList.add(lerpColor(startColor, endColor, t))
        }
        posList.add(p)
        colList.add(baseColor)
        posList.add(1f)
        colList.add(baseColor)
        val positions = FloatArray(posList.size) { posList[it].coerceIn(0f, 1f) }
        for (i in 1 until positions.size) {
            if (positions[i] < positions[i - 1]) positions[i] = positions[i - 1]
        }
        val colors = IntArray(colList.size) { colList[it] }
        return LinearGradient(left, 0f, left + width, 0f, colors, positions, Shader.TileMode.CLAMP)
    }

    private fun lerpColor(c1: Int, c2: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val a = (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * k).toInt()
        val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * k).toInt()
        val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * k).toInt()
        val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * k).toInt()
        return Color.argb(
            a.coerceIn(0, 255), r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255)
        )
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
                    // v4.3.18：点到行间空隙或左右留白（视觉上的空白处）也交给页面切换系统栏显隐，
                    // 否则歌词行铺满整屏时几乎点不到空白，用户会觉得点了没反应
                    val inLine = (event.y - offsetY) - idx * lineHeight
                    val gapY = abs(inLine - lineHeight / 2f)
                    val gapX = abs(event.x - width / 2f)
                    val onText = target != null && target.text.isNotBlank() &&
                            gapY <= lineHeight * 0.34f && gapX <= width * 0.42f
                    if (onText && target != null) {
                        runCatching { onSeekTo?.invoke(target.timeMs) }
                        activeIndex = idx
                        manualUntil = SystemClock.uptimeMillis() + RESTORE_DELAY_MS
                        animateToActive()
                    } else {
                        // v4.3.17：点在空白处（无歌词行）时交给页面切换系统栏显隐
                        runCatching { onBlankTap?.invoke() }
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
        // v4.3.14：切走歌词页 / 横竖切换重建视图时释放弃背景 Bitmap，避免泄漏
        releaseBackground()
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

        /** v4.3.14：歌词背景图解码时的最长边上限，避免大图占用过多内存 */
        private const val BACKGROUND_MAX_SIDE = 1600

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
