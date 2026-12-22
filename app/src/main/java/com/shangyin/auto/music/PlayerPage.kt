package com.shangyin.auto.music

import android.content.res.ColorStateList
import android.view.View
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import com.shangyin.auto.R
import com.shangyin.auto.databinding.ViewPlayerPageBinding
import com.shangyin.auto.util.LogBus

/**
 * v4.3.3 阶段二-2：播放页（单曲页）控制器。
 *
 * 结构参照 AlgerMusicPlayer 手机版单曲页：左返回、居中标题 + 副标题、右侧图标组，
 * 主体是大圆角封面 + 歌名/歌手/音源标签 + 可拖动进度 + 控制按钮 + 队列入口。
 * 配色全部取自通用令牌：底色 @color/ui_bg，主文字 @color/ui_text_primary，
 * 次文字 @color/ui_text_secondary，说明文字 @color/ui_text_caption；
 * 进度/强调取 @color/player_accent、@color/player_track。明暗主题下均保持可读。
 *
 * 所有点击入口都经过 [safe] 包裹，异常只记录日志不会闪退。
 */
class PlayerPage(
    private val host: AppCompatActivity,
    private val vb: ViewPlayerPageBinding,
    private val coverOf: (Song) -> String?,
    private val onBack: () -> Unit,
    private val onEnterLyric: () -> Unit,
    private val onDeskLyric: () -> Unit,
    private val onMini: () -> Unit,
    private val onMore: () -> Unit,
    private val onQueue: () -> Unit,
    private val onFavorite: () -> Unit,
    private val onDownload: () -> Unit,
    private val onQuality: () -> Unit,
    private val onTimer: () -> Unit,
    private val onMode: () -> Unit,
    private val onGoSearch: () -> Unit,
    private val onToast: (String) -> Unit
) {

    private var dragging = false
    private var lastSongId: String? = null
    private var lastCoverUrl: String? = null

    val isShowing: Boolean
        get() = runCatching { vb.root.visibility == View.VISIBLE }.getOrDefault(false)

    init {
        bind()
    }

    private fun safe(tag: String, action: () -> Unit) {
        try {
            action()
        } catch (t: Throwable) {
            runCatching { LogBus.warn("播放页[$tag] 失败：${t.message}") }
        }
    }

    private fun bind() {
        vb.ivPlayerBack.safeClick2("back") { safe("back") { onBack() } }
        // 大封面是进入沉浸歌词的入口（底部播放卡封面 -> 播放页 -> 沉浸歌词）
        vb.ivPlayerCover.safeClick2("cover") { safe("lyric") { onEnterLyric() } }
        vb.ivPlayerDesk.safeClick2("desk") { safe("desk") { onDeskLyric() } }
        vb.ivPlayerMore.safeClick2("more") { safe("more") { onMore() } }
        vb.ivPlayerQueue.safeClick2("queue") { safe("queue") { onQueue() } }
        vb.tvPlayerMode.safeClick2("mode") { safe("mode") { onMode() } }
        // v4.3.3 第①段：底部快捷行 4 个图标按钮（收藏/下载/音质/定时）
        // 第②段：收藏接真实收藏链路（onFavorite -> MusicStore.toggleFavorite），图标随曲目状态切换
        // 第③段：下载 / 音质 / 定时全部接真（downloadCurrent / chooseQuality / showSleepDialog）
        vb.ivPlayerQuickFav.safeClick2("quick_fav") {
            safe("quick_fav") { onFavorite() }
        }
        vb.ivPlayerQuickDownload.safeClick2("quick_download") {
            safe("quick_download") { onDownload() }
        }
        vb.ivPlayerQuickQuality.safeClick2("quick_quality") {
            safe("quick_quality") { onQuality() }
        }
        vb.ivPlayerQuickTimer.safeClick2("quick_timer") {
            safe("quick_timer") { onTimer() }
        }
        // 空态「去搜索一首」：退出播放页回到搜索/首页
        vb.btnPlayerEmptySearch.safeClick2("empty_search") {
            safe("empty_search") { onGoSearch() }
        }
        vb.tvPlayerDeskPill.safeClick2("deskpill") { safe("deskpill") { onDeskLyric() } }
        vb.tvPlayerMiniPill.safeClick2("minipill") { safe("minipill") { onMini() } }

        // 胶囊页签（照 AlgerMusicPlayer 单曲页）：当前页「播放」高亮，「歌词」切到沉浸歌词页
        vb.tvPlayerTabPlay.safeClick2("tab_play") { safe("tab_play") { renderTabs(lyricTab = false) } }
        vb.tvPlayerTabLyric.safeClick2("tab_lyric") {
            safe("tab_lyric") {
                renderTabs(lyricTab = true)
                onEnterLyric()
            }
        }

        vb.ivPlayerPrev.safeClick2("prev") {
            safe("prev") {
                MusicPlayer.prev()
                onToast(I18n.t("prev"))
            }
        }
        vb.ivPlayerNext.safeClick2("next") {
            safe("next") {
                MusicPlayer.next()
            }
        }
        vb.flPlayerPlay.safeClick2("play") {
            safe("play") {
                if (MusicPlayer.state.song == null) {
                    onToast(I18n.t("player_search_tap_song"))
                } else {
                    MusicPlayer.toggle()
                }
            }
        }

        vb.sbPlayerProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                safe("progress") {
                    // 用户正在拖动：置位 dragging，之后播放器的进度回调（render）不再覆盖刻度与时间
                    dragging = true
                    val dur = MusicPlayer.state.durationMs
                    // SeekBar 的 max 是 1000 刻度而不是 100 百分比，必须按刻度换算成毫秒
                    val posMs = scaleToMs(progress, dur)
                    vb.tvPlayerPos.text = MusicPlayer.formatTime(posMs)
                    // 拖动浮标：只跟随展示目标时间，不参与 seek 计算
                    showSeekBubble(posMs)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                dragging = true
                safe("bubble_show") {
                    showSeekBubble(scaleToMs(seekBar?.progress ?: 0, MusicPlayer.state.durationMs))
                }
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val dur = MusicPlayer.state.durationMs
                // 统一按刻度换算成毫秒再交给 seekTo（seekTo 入参是毫秒），避免越界被夹到 durationMs
                val posMs = scaleToMs(seekBar?.progress ?: 0, dur)
                safe("seek") {
                    if (dur > 0) MusicPlayer.seekTo(posMs)
                }
                dragging = false
                // 松手瞬间先把文字对齐到目标位置，等播放器回调再接管
                vb.tvPlayerPos.text = MusicPlayer.formatTime(posMs)
                safe("bubble_hide") { hideSeekBubble() }
            }
        })
    }

    /**
     * 胶囊页签选中态渲染：两个页签共用 bg_player_pill 底板，
     * 选中项文字为 @color/ui_text_primary，未选中项为 @color/ui_text_secondary。
     * 进入沉浸歌词后返回时由 [show] 重置回「播放」态。
     */
    private fun renderTabs(lyricTab: Boolean) {
        vb.tvPlayerTabPlay.setBackgroundResource(R.drawable.bg_player_pill)
        vb.tvPlayerTabLyric.setBackgroundResource(R.drawable.bg_player_pill)
        vb.tvPlayerTabPlay.setTextColor(
            host.getColor(if (lyricTab) R.color.ui_text_secondary else R.color.ui_text_primary)
        )
        vb.tvPlayerTabLyric.setTextColor(
            host.getColor(if (lyricTab) R.color.ui_text_primary else R.color.ui_text_secondary)
        )
    }

    /**
     * SeekBar 刻度（0..max，当前 max=1000）换算为毫秒。
     * 进度条用的是 1000 刻度而不是 100 百分比，这里统一走 max 做换算，
     * 避免把刻度当成百分比导致时间放大 10 倍、seek 越界落到曲尾。
     */
    private fun scaleToMs(scale: Int, durationMs: Int): Int {
        if (durationMs <= 0) return 0
        val max = vb.sbPlayerProgress.max.coerceAtLeast(1)
        return (durationMs.toLong() * scale / max).toInt().coerceIn(0, durationMs)
    }

    /** 毫秒换算回 SeekBar 刻度，供播放中刷新使用（原先按 0..100 赋值只走到 1/10 位置）。 */
    private fun msToScale(positionMs: Int, durationMs: Int): Int {
        if (durationMs <= 0) return 0
        val max = vb.sbPlayerProgress.max.coerceAtLeast(1)
        return (positionMs.toLong() * max / durationMs).toInt().coerceIn(0, max)
    }

    /**
     * 拖动浮标：在 thumb 上方显示目标时间气泡（mm:ss）。
     * 气泡水平位置跟随 thumb 中心并夹在进度条两端内，垂直方向浮在进度条上方（父容器已关裁剪）。
     * 只做展示，不参与跟手与 seek 计算。
     *
     * @param positionMs 目标位置，单位毫秒（与 [MusicPlayer.formatTime] 的入参单位一致）
     */
    private fun showSeekBubble(positionMs: Int) {
        val bubble = vb.tvPlayerSeekBubble
        val bar = vb.sbPlayerProgress
        if (bar.width <= 0) return

        bubble.animate().cancel()
        bubble.alpha = 1f
        bubble.visibility = View.VISIBLE
        bubble.text = MusicPlayer.formatTime(positionMs)

        bubble.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val bubbleW = bubble.measuredWidth.toFloat()
        val bubbleH = bubble.measuredHeight.toFloat()

        // thumb 中心：左右各扣掉 padding 与滑块宽度，按当前刻度线性插值
        val thumbW = bar.thumb?.intrinsicWidth?.takeIf { it > 0 }?.toFloat()
            ?: (11f * host.resources.displayMetrics.density)
        val trackSpan = (bar.width - bar.paddingLeft - bar.paddingRight - thumbW).coerceAtLeast(0f)
        val ratio = if (bar.max > 0) bar.progress.toFloat() / bar.max else 0f
        val centerX = bar.paddingLeft + thumbW / 2f + trackSpan * ratio

        val maxLeft = (bar.width - bubbleW).coerceAtLeast(0f)
        bubble.translationX = (centerX - bubbleW / 2f).coerceIn(0f, maxLeft)
        bubble.translationY = -(bubbleH + 2f * host.resources.displayMetrics.density)
    }

    /** 松手后 200ms 淡出并隐藏；再次按下时 [showSeekBubble] 会取消动画并复位 alpha。 */
    private fun hideSeekBubble() {
        val bubble = vb.tvPlayerSeekBubble
        bubble.animate().alpha(0f).setDuration(200L).withEndAction {
            if (!dragging) {
                bubble.visibility = View.GONE
                bubble.alpha = 1f
            }
        }.start()
    }

    private fun View.safeClick2(tag: String, action: () -> Unit) {
        setOnClickListener { try { action() } catch (t: Throwable) { runCatching { LogBus.warn("播放页点击[$tag] 失败：${t.message}") } } }
    }

    fun show() {
        safe("show") {
            vb.root.visibility = View.VISIBLE
            renderTabs(lyricTab = false)
            render(MusicPlayer.state)
            LogBus.info("播放页 show：vis=${vb.root.visibility} w=${vb.root.width} h=${vb.root.height}")
        }
    }

    fun hide() {
        safe("hide") { vb.root.visibility = View.GONE }
    }

    fun render(state: MusicPlayer.State) {
        safe("render") {
            val song = state.song
            val title = song?.title?.takeIf { it.isNotBlank() } ?: I18n.t("now_playing")
            val artist = if (song == null) {
                I18n.t("tap_to_play")
            } else if (song.artist.isBlank()) {
                song.sourceName
            } else {
                "${song.artist} · ${song.sourceName}"
            }

            vb.tvPlayerTopTitle.text = title
            vb.tvPlayerTopSub.text = if (song == null) I18n.t("tap_to_play") else artist
            vb.tvPlayerTitle.text = title
            vb.tvPlayerArtist.text = artist
            vb.tvPlayerSource.text = song?.sourceName?.takeIf { it.isNotBlank() } ?: I18n.t("sources")

            vb.tvPlayerMode.text = state.mode.label

            // 拖动期间完全忽略播放器回调，只由用户手指决定刻度与时间
            if (!dragging) {
                // 进度条 max=1000 刻度，不能用 0..100 的 progressPercent 直接赋值
                vb.sbPlayerProgress.progress = msToScale(state.positionMs, state.durationMs)
                vb.tvPlayerPos.text = MusicPlayer.formatTime(state.positionMs)
            }
            vb.tvPlayerDur.text = MusicPlayer.formatTime(state.durationMs)

            vb.ivPlayerPlayState.setImageResource(
                if (state.playing) R.drawable.ic_pause else R.drawable.ic_play
            )

            if (song == null) {
                vb.tvPlayerHint.text = I18n.t("tap_to_play")
            } else if (state.preparing) {
                vb.tvPlayerHint.text = I18n.t("resolving_url")
            } else {
                vb.tvPlayerHint.text = I18n.t("player_hint_lyric")
            }

            // v4.3.3 第②段：底部快捷收藏图标随当前曲目收藏状态切换（实心=已收藏 / 空心=未收藏）
            refreshFavorite()

            // 封面：URL 变化才重新加载，走 CoverLoader 缓存（IO 线程 + 磁盘缓存），不在主线程读图
            val url = song?.let { coverOf(it) }
            if (song?.id != lastSongId || url != lastCoverUrl) {
                lastSongId = song?.id
                lastCoverUrl = url
                CoverLoader.load(host, url, vb.ivPlayerCover, R.drawable.ic_music)
            }

            // v4.3.3 第①段：每次渲染同步空态（无歌曲 -> 空态视图，有歌曲 -> 正常控制区）
            renderEmpty(state.song == null)
        }
    }

    /**
     * v4.3.3 第②段：同步底部快捷「收藏」图标的选中态。
     *
     * 已收藏 -> ic_heart（实心）+ @color/alg_green_bright；未收藏 -> ic_heart_outline（空心）+
     * @color/ui_text_secondary。无播放曲目时按未收藏渲染。歌词页星标、列表行标记由
     * MusicExtras.refreshFavMark() 统一驱动，三处状态始终一致。
     */
    fun refreshFavorite() {
        safe("fav_icon") {
            val song = MusicPlayer.state.song
            val fav = song != null && MusicStore.isFavorite(song)
            vb.ivPlayerQuickFav.setImageResource(
                if (fav) R.drawable.ic_heart else R.drawable.ic_heart_outline
            )
            // v4.3.6：已收藏→红色（QQ音乐风格），未收藏→深灰
            vb.ivPlayerQuickFav.imageTintList = ColorStateList.valueOf(
                if (fav) 0xFFFF3366.toInt() else host.getColor(R.color.ui_text_secondary)
            )
            vb.ivPlayerQuickFav.contentDescription = I18n.t(if (fav) "player_fav_remove" else "player_fav_add")
        }
    }

    /** 快捷图标占位提示（中英随语言切换）——第③段起四个快捷图标全部接真，保留以便后续占位复用 */
    @Suppress("unused")
    private fun pendingToast(name: String): String = I18n.t("player_pending_todo", name)

    /**
     * v4.3.3 第①段：播放页空态切换。
     *
     * 无歌曲时隐藏封面 / 曲目信息 / 进度条 / 时间行 / 主控制行，只显示居中空态视图
     * （大图标 + 「还没有在播放的歌曲」+「去搜索一首」）；有歌曲时全部恢复，
     * 不改动原有播放与歌词链路。
     */
    private fun renderEmpty(empty: Boolean) {
        val songState = if (empty) View.GONE else View.VISIBLE
        runCatching {
            vb.llPlayerEmpty.visibility = if (empty) View.VISIBLE else View.GONE
            vb.ivPlayerCover.visibility = songState
            vb.tvPlayerTitle.visibility = songState
            vb.tvPlayerArtist.visibility = songState
            vb.tvPlayerSource.visibility = songState
            vb.flPlayerSeekWrap.visibility = songState
            vb.llPlayerTimeRow.visibility = songState
            vb.llPlayerControls.visibility = songState
        }
    }
}
