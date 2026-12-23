package com.shangyin.auto.music

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.Animation
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.shangyin.auto.R
import com.shangyin.auto.databinding.ActivityMainBinding
import com.shangyin.auto.databinding.ItemSongBinding
import com.shangyin.auto.databinding.ViewDeskLyricBinding
import com.shangyin.auto.databinding.ViewMusicPageBinding
import com.shangyin.auto.overlay.FloatingPanel
import com.shangyin.auto.util.LogBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * v4.3.3 音乐模块扩展层：示例推荐 / 每日推荐 / 收藏 / 历史 / 下载 / 排行榜 /
 * 专辑·歌单·MV·B站 搜索 / 沉浸式歌词 / 桌面歌词 / 明暗主题 / 迷你模式 /
 * 多语言 / 音质选择 / 单曲选源 / 下载 / EQ / 定时 / 倍速。
 *
 * 设计原则：
 * 1) 所有耗时操作（网络、解析、歌词、下载）一律在 [Dispatchers.IO] 执行，主线程只做视图更新；
 * 2) 列表项复用 [ItemSongBinding] 模板，避免重复 inflate 复杂布局，滚动只做数据绑定；
 * 3) 视图全部挂在既有音乐页布局的空容器里（llTabsRow / llPlayerActions /
 *    flLyricHost），不改动原有搜索与播放器链路，失败不影响主流程。
 */
class MusicExtras(
    private val activity: AppCompatActivity,
    private val b: ActivityMainBinding,
    /** v4.3.4：音乐页视图（由 MainActivity 用音乐页专属主题上下文 inflate，取色/背景都走它的 context） */
    private val page: ViewMusicPageBinding,
    private val repo: SourceRepository,
    private val scope: CoroutineScope,
    private val onPlay: (List<Song>, Int) -> Unit,
    private val onToast: (String) -> Unit,
    private val onStatus: (String) -> Unit
) {

    private companion object {
        const val UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0 Mobile Safari/537.36"
        // v4.3.3 第②段第三批：在「收藏」之后插入「我的歌单」tab
        val HOME_KEYS =
            listOf("recommend", "daily", "favorites", "playlist", "history", "downloads", "chart")
        val TYPE_KEYS = listOf("song", "album", "playlist", "mv", "bili")

        // v4.3.3 第③段第三批：下载落点固定为公共 Music/ShangYin（系统下载通知栏进度条）
        /** 公共音乐目录下的子目录名 */
        const val DOWNLOAD_SUBDIR = "ShangYin"
        /** API 26–28 申请存储权限的请求码 */
        const val REQ_WRITE_STORAGE = 7301

        // v4.3.3 第②段第四批：「最近搜索」标签流视图 id（动态创建，取值落在资源 id 范围外）
        /** 最近搜索整块（标题行 + 标签流） */
        const val ID_SEARCH_HISTORY_PANEL = 0x00F40001
        /** 标签流容器（多行流式排布） */
        const val ID_SEARCH_HISTORY_FLOW = 0x00F40002
        /** 标签流右侧「清空」按钮 */
        const val ID_SEARCH_HISTORY_CLEAR = 0x00F40003
    }

      private val inflater: LayoutInflater get() = LayoutInflater.from(activity)

    private var homeKey = "recommend"
  /** v4.3.4：音乐页黑白主题切换回调（由 MusicHub 接管，重建音乐页） */
  var onThemeChanged: (() -> Unit)? = null

  /** v4.3.4：当前音乐页首页 tab（主题重建后保持原位） */
  fun currentHomeKey(): String = homeKey
    private var typeKey = "song"

    /** v4.3.3：内部类型 tab 变化时通知外部（顶栏下拉同步显示） */
    var onTypeKeyChanged: ((String) -> Unit)? = null

    /**
     * v4.3.3 第②段第五批：顶栏曲库类型下拉 → 内部搜索类型。
     * 切换类型后若当前已有搜索关键词，立即按新类型重新发起搜索并刷新结果；
     * 返回 true 表示已触发重新搜索（供 MusicHub 给出对应提示）。
     */
    fun applyTypeFromTopBar(key: String): Boolean {
        if (typeKey == key) return false
        typeKey = key
        buildTypeTabs()
        val kw = currentKeyword()
        if (kw.isBlank()) return false
        runSearch(kw, recordHistory = false)
        return true
    }
    private var keyword = ""

    // v4.3.3 第②段第五批：搜索空态 / 失败态的动作按钮与对应回调（null 表示当前无动作）
    private var searchActionButton: TextView? = null
    private var searchAction: (() -> Unit)? = null
    private var currentList: List<Song> = emptyList()
    private var listTitle = ""
    private var busy = false

    /** v4.3.3 第②段：上次同步收藏态时的「曲目 id + 收藏值」，用于跳过重复刷新 */
    private var lastFavKey: String? = null

    // v4.3.3 第②段第三批：当前打开的自建歌单（null 表示停留在歌单列表页）
    private var currentPlaylistId: String? = null

    // v4.3.8：最近搜索改为「点搜索框后在其正下方悬浮弹出」——覆盖层 + 悬浮卡片 + 词条容器
    private var searchHistoryOverlay: FrameLayout? = null
    private var searchHistoryPanel: View? = null
    private var searchHistoryFlow: LinearLayout? = null
    private var searchHistoryScroller: ScrollView? = null

    private var lyricView: LyricsView? = null
    private var lyricTitleView: TextView? = null
    private var lyricSubView: TextView? = null
    private var lyricFavView: TextView? = null
    private var lyricPlayView: ImageView? = null
    private var lyricPlayBox: FrameLayout? = null
    private var lyricPlayRing: ImageView? = null
    // v4.3.20：歌词页底部控制栏（横屏移到右下角 + 爱心收藏键）与顶栏同步显隐
    private var lyricCtrlBar: LinearLayout? = null
    private var lyricFavBtn: ImageView? = null
    private var lyricPulseAnim: Animation? = null
    private var lyricRingAlphaAnim: Animation? = null
    private var lyricRaw: Pair<String, String>? = null
    private var lyricSongId = ""
    private var lyricVisible = false
    private var lyricFromPlayer = false  // v4.3.5 追踪歌词页来源：true=从播放页进入，返回时应回到播放页
    private var landscapeMode = false    // v4.3.8 歌词页横屏模式标记，退出歌词页时恢复竖屏
    // v4.3.3 沉浸歌词页：大图封面 + 全屏模糊背景
    private var lyricCoverView: ImageView? = null
    private var lyricBgView: ImageView? = null
    private var lyricScrimView: View? = null
    private var lyricCoverKey: String? = null
    // v4.3.15 歌词界面自定义的本地图片：整屏背景图层（铺满全屏，竖/横屏各一套）
    private var lyricUserBgView: ImageView? = null
    private var lyricUserBgUri: String = ""
    private var miniMode = true  // v4.3.5：默认开启迷你条，大播放器已废弃

    // v4.3.3 阶段二-2：播放页（单曲页）与迷你条
    private var playerPage: PlayerPage? = null
    private var miniCoverKey: String? = null
    // v4.3.5 迷你条动画状态：滑入/滑出 + tab 感知
    private enum class MiniAnim { HIDDEN, SLIDING_UP, SLIDING_DOWN, VISIBLE }
    private var miniAnim = MiniAnim.HIDDEN
    private var isMusicTab = false  // 当前是否在音乐 tab（首页时迷你条完全隐藏）

    // v4.3.3 阶段二-2：独立桌面歌词悬浮窗（一次性 inflate，只做差分 setText，不重建 View）
    private var deskRoot: View? = null
    private var deskManager: WindowManager? = null
    private var deskParams: WindowManager.LayoutParams? = null
    private var deskLine1: TextView? = null
    private var deskLine2: TextView? = null
    private var deskLockIcon: ImageView? = null
    private var deskLocked = false
    private var deskText = ""
    private var deskText2 = ""
    private var deskLines: List<LyricsView.Line> = emptyList()
    private var deskLinesKey: String? = null

    private val playerListener: (MusicPlayer.State) -> Unit = { state ->
        if (lyricVisible) {
            lyricView?.setPlaying(state.playing)
            lyricView?.updatePosition(state.positionMs.toLong())
            lyricPlayView?.setImageResource(
                if (state.playing) R.drawable.ic_pause_v2 else R.drawable.ic_play_v2
            )
            if (state.playing) startLyricPlayAnim() else stopLyricPlayAnim()
        }
        runCatching { playerPage?.takeIf { it.isShowing }?.render(state) }
        renderMiniBar(state)
        updateDeskLyric(state)
        refreshFavMark()
        val song = state.song
        if (song != null && song.id != lyricSongId) {
            lyricSongId = song.id
            loadLyric(song)
        }
    }

    // ------------------------------------------------------------------ 安装 / 销毁

    fun install(startTab: String? = null) {
        buildHomeTabs()
        buildTypeTabs()
        buildSearchHistoryPanel()
        installSearchActionButton()
        bindSearchBoxWatch()
        buildPlayerActions()
        buildLyricPage()
        buildPlayerPage()
        bindClearHistory()
        bindPlaylistChrome()
        bindMiniBar()
        toggleMini()  // v4.3.5：启动即强制进入迷你条模式（隐藏大播放器）
        MusicPlayer.addListener(playerListener)
        // v4.3.3 第③段：EQ 真正挂接——恢复音效偏好，并在每次播放器准备完成时把音频会话交给均衡器；
        // 会话释放时解挂，切歌 / 重新解析后自动重挂且保持已选预设（预设与手动曲线持久化在 MusicEq 内）。
        val eqContext = activity.applicationContext
        MusicEq.init(eqContext)
        MusicPlayer.onAudioSession = { sessionId ->
            MusicEq.init(eqContext)
            MusicEq.attach(sessionId)
        }
        MusicPlayer.onPlayerRelease = { MusicEq.release() }
        MusicPlayer.audioSessionId.takeIf { it > 0 }?.let { MusicEq.attach(it) }
        // 桌面歌词开关持久化：上次为开启状态时在窗口就绪后自动恢复悬浮窗
        activity.window?.decorView?.post { restoreDeskLyricIfNeeded() }
        showHome(startTab ?: "recommend")
    }

    fun destroy() {
        runCatching { MusicPlayer.removeListener(playerListener) }
        // 退到后台/销毁时只摘掉悬浮窗，不清持久化标记：下次 install 时自动恢复
        hideDeskLyric(persist = false)
    }

    /** v4.3.5 处理物理返回键：返回 true 表示被音乐模块消费 */
    fun handleBack(): Boolean {
        return when {
            lyricVisible -> { exitLyricPage(); true }
            playerPage?.isShowing == true -> { playerPage?.hide(); true }
            else -> false
        }
    }

    /** v4.3.5：底部导航 tab 切换回调，更新迷你条 tab 感知状态 */
    fun onTabSwitched(isMusicTab: Boolean) {
        this.isMusicTab = isMusicTab
        // 切到首页 → 迷你条立即隐藏 + 播放页/歌词页也必须收起（不收起会盖在首页上）
        if (!isMusicTab) {
            runCatching {
                val bar = b.globalMiniBar.root
                bar.animate().cancel()
                bar.visibility = View.GONE
                bar.translationY = bar.height.toFloat()
                miniAnim = MiniAnim.HIDDEN
            }
            // v4.3.7 切到首页：收起所有音乐模块的全屏覆盖层
            if (lyricVisible) exitLyricPage()
            runCatching { playerPage?.hide() }
        } else {
            renderMiniBar(MusicPlayer.state)
        }
    }

    /** 供 MusicHub 判断当前是否处于非单曲搜索类型 */
    fun searchTypeKey(): String = typeKey

    // ------------------------------------------------------------------ 小组件工厂

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private fun color(id: Int): Int = ContextCompat.getColor(page.root.context, id)

    private fun pill(text: String, selected: Boolean): TextView {
        val tv = TextView(page.root.context)
        tv.text = text
        tv.textSize = 12f
        tv.gravity = Gravity.CENTER
        tv.setPadding(dp(11), dp(6), dp(11), dp(6))
        tv.setTextColor(color(if (selected) R.color.ui_green_link else R.color.ui_text_caption))
        tv.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_ui_pill)
        tv.isClickable = true
        tv.isFocusable = true
        tv.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) }
        return tv
    }

    /** v4.3.3 通用行模型：交给 [SongRowAdapter] 复用视图，不再每次 inflate */
/** v4.3.3：列表标签只暴露轨道归属，聚合轨道统一显示「内置」，不暴露上游平台名 */
    private fun shortSourceTag(song: Song): String {
        val name = song.sourceName
        return when {
            name.contains("内置") -> I18n.t("source_builtin")
            name.isBlank() -> I18n.t("source_local")
            else -> name
        }
    }

    /** v4.3.3 第④段：可能作为列表标题的词条 key（用于语言切换时保持副标题前缀同步） */
    private val LIST_TITLE_KEYS = listOf(
        "recommend", "daily", "favorites", "history", "home_my_playlists",
        "tab_song", "tab_album", "tab_playlist", "tab_mv", "tab_bili", "tab_chart"
    )

    private fun rowOf(
        title: String,
        subtitle: String,
        tag: String,
        coverUrl: String? = null,
        // v4.3.12：大列表收藏支持（type="album"/"playlist"/"mv"/"bili"，id=对应ID）
        favType: String? = null,
        favId: String? = null,
        // v4.3.12：歌单收藏时的回调（异步拉取歌曲后创建本地歌单）
        onFavPlaylist: ((String, String, String) -> Unit)? = null,
        // v4.3.3 第③段第三批：下载页需要长按「删除本地文件」，其余页面保持不传
        onLongClick: (() -> Boolean)? = null,
        onClick: () -> Unit
    ): SongRow {
        val favorited = if (favType != null && favId != null) {
            MusicStore.isFavBig(favType, favId)
        } else false
        val favClick: (() -> Unit)? = if (favType != null && favId != null) {
            {
                if (favType == "playlist" && onFavPlaylist != null) {
                    // 歌单收藏：创建本地歌单 + 拉取歌曲
                    if (MusicStore.isFavBig(favType, favId)) {
                        // 已收藏→取消：从 favBigKeys 移除（本地歌单保留）
                        MusicStore.toggleFavBig(favType, favId)
                        onToast("已取消收藏歌单")
                    } else {
                        onFavPlaylist(title, coverUrl ?: "", favId)
                    }
                } else {
                    val added = MusicStore.toggleFavBig(favType, favId)
                    onToast(if (added) "已收藏" else "已取消收藏")
                }
                refreshRowFavMarks()
            }
        } else null
        return SongRow(title, subtitle, tag, coverUrl, onClick, onLongClick,
            favorited = favorited,
            onFavClick = favClick
        )
    }

    /** v4.3.3 统一提交到 RecyclerView，并回到顶部 */
    private fun showRows(rows: List<SongRow>) {
        // v4.3.3 第②段第五批：有结果就收起空态 / 失败态动作按钮
        clearSearchAction()
        songAdapter().submit(rows)
        runCatching { page.rvSongs.scrollToPosition(0) }
    }

    private fun songAdapter(): SongRowAdapter = SongRowAdapter.of(page.rvSongs)

    // ------------------------------------------------------------------ 顶部内容 tab

    private fun homeLabel(key: String): String = when (key) {
        "chart" -> I18n.t("tab_chart")
        // v4.3.3 第②段第三批：自建歌单 tab（放在「收藏」之后）
        "playlist" -> I18n.t("home_my_playlists")
        else -> I18n.t(key)
    }

    private fun buildHomeTabs() {
        val box = page.llTabsRow
        box.removeAllViews()
        HOME_KEYS.forEach { key ->
            val tv = pill(homeLabel(key), key == homeKey)
            tv.setOnClickListener { switchHome(key) }
            box.addView(tv)
        }
        // v4.3.9：主题/语言/迷你/账号 pill 已从标签行移除，功能保留在设置弹窗内
    }

    private fun themeLabel(): String =
        if (MusicStore.isLightTheme) I18n.t("theme_light_pill") else I18n.t("theme_dark_pill")

    private fun miniLabel(): String = I18n.t("mini_label")

    /**
     * v4.3.4：音乐页「设置」弹窗——仅保留 设置 / 主题 / 中英 三行。
     * 右侧为主题与语言的可滑动开关（参考图样式）：点整行或直接拖动开关都会切换；
     * 主题开关接入 [applyMusicTheme]，真正改变音乐页黑白配色，首页配色不受影响。
     */
    fun showSettingsMenu(onEnter: () -> Unit, onSources: () -> Unit) {
        val ctx = page.root.context
        val light = MusicStore.isLightTheme

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_ui_dialog)
        }

        var dialogRef: AlertDialog? = null
        // 语言切换后弹窗自身的标题也要立即换成新语言
        val rowLabels = mutableListOf<Pair<TextView, String>>()

        fun refreshRowLabels() {
            rowLabels.forEach { (tv, key) -> tv.text = I18n.t(key) }
        }

        // ---------------------------------------------------------------- 语言滑动切换
        // v4.3.4：按参考图做成「长椭圆胶囊 + 白色圆钮」，左侧「中」、右侧「EN」；
        // 点任一侧或左右拖动都会切换，白圆钮位移到位且所在侧文字高亮加粗。
        val trackW = dp(68)
        val trackH = dp(36)
        val thumbSize = dp(32)
        val inset = dp(2)
        val maxShift = (trackW - thumbSize - inset * 2).toFloat()

        val langTrack = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(trackW, trackH)
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_lang_track)
            isClickable = true
            isFocusable = true
        }
        val langThumb = View(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(thumbSize, thumbSize).apply {
                leftMargin = inset
                topMargin = inset
            }
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_lang_thumb)
            elevation = dp(2).toFloat()
        }
        langTrack.addView(langThumb)

        val tvLangZh = TextView(ctx).apply {
            text = "中"
            textSize = 13f
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        val tvLangEn = TextView(ctx).apply {
            text = "EN"
            textSize = 11f
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        langTrack.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(inset, 0, inset, 0)
            addView(
                tvLangZh,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            )
            addView(
                tvLangEn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            )
        })

        fun renderLangToggle(animate: Boolean) {
            val en = runCatching { I18n.isEnglish() }.getOrDefault(false)
            val to = if (en) maxShift else 0f
            if (animate) {
                langThumb.animate().translationX(to).setDuration(180).start()
            } else {
                langThumb.animate().cancel()
                langThumb.translationX = to
            }
            val ink = color(R.color.lang_toggle_ink)
            val white = color(R.color.lang_toggle_thumb)
            // 白圆钮所在侧＝选中侧：文字用青色加粗高亮，另一侧白字
            tvLangZh.setTextColor(if (en) white else ink)
            tvLangEn.setTextColor(if (en) ink else white)
            tvLangZh.setTypeface(null, if (en) Typeface.NORMAL else Typeface.BOLD)
            tvLangEn.setTypeface(null, if (en) Typeface.BOLD else Typeface.NORMAL)
        }

        fun switchLanguageTo(en: Boolean) {
            if (en != runCatching { I18n.isEnglish() }.getOrDefault(false)) {
                // toggleLanguage 内部刷新列表 / 顶栏 / 底部导航 / 播放卡等全站文案
                toggleLanguage()
                refreshRowLabels()
            }
            renderLangToggle(true)
        }

        var touchDownX = 0f
        var dragging = false
        langTrack.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = ev.x
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - touchDownX
                    if (!dragging && kotlin.math.abs(dx) > dp(12)) {
                        dragging = true
                        switchLanguageTo(dx > 0)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) switchLanguageTo(ev.x > v.width / 2f)
                    dragging = false
                    v.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    true
                }
                else -> false
            }
        }

        fun addRow(
            iconRes: Int,
            labelKey: String,
            switchChecked: Boolean?,
            custom: View? = null,
            onSwitch: ((Boolean) -> Unit)? = null,
            // v4.3.5：「设置」行右侧新增「进入」按钮后，整行点击走这里，直接进入独立设置页
            onRowClick: (() -> Unit)? = null
        ) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(10), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(52)
                )
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_topbar_item)
            }
            row.addView(ImageView(ctx).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(color(R.color.ui_text_primary))
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            })
            val tvLabel = TextView(ctx).apply {
                text = I18n.t(labelKey)
                textSize = 15f
                setTextColor(color(R.color.ui_text_primary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(12) }
            }
            rowLabels.add(tvLabel to labelKey)
            row.addView(tvLabel)
            val sw = if (switchChecked != null) {
                android.widget.Switch(ctx).apply {
                    isChecked = switchChecked
                    isClickable = true
                    isFocusable = true
                    setOnCheckedChangeListener { _, checked -> onSwitch?.invoke(checked) }
                }
            } else null
            sw?.let { row.addView(it) }
            custom?.let { row.addView(it) }
            row.setOnClickListener {
                when {
                    onRowClick != null -> onRowClick.invoke()
                    sw != null -> sw.isChecked = !sw.isChecked
                    custom != null -> switchLanguageTo(!I18n.isEnglish())
                    else -> runCatching { dialogRef?.dismiss() }
                }
            }
            root.addView(row)
        }

        // v4.3.5：设置行右侧新增「进入」按钮，点击进入独立设置页（参考图1）
        val enterLabel = if (runCatching { I18n.isEnglish() }.getOrDefault(false)) "Enter" else "进入"
        val enterBtn = TextView(ctx).apply {
            text = enterLabel
            textSize = 13f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(color(R.color.ui_text_primary))
            setPadding(dp(16), dp(7), dp(16), dp(7))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(color(R.color.ui_row_button_bg))
            }
        }
        fun goSettings() {
            runCatching { dialogRef?.dismiss() }
            runCatching { onEnter() }
        }
        enterBtn.setOnClickListener { goSettings() }

        addRow(R.drawable.ic_row_settings, "topbar_settings", null, enterBtn, null) { goSettings() }
        addRow(R.drawable.ic_row_theme, "settings_theme", light, onSwitch = { on ->
            // 开关打开 = 白底黑字（亮色）；关闭 = 黑底白字（暗色）
            applyMusicTheme(on) { runCatching { dialogRef?.dismiss() } }
        })
        addRow(R.drawable.ic_row_language, "settings_language", null, langTrack)
        renderLangToggle(false)

        runCatching {
            val dialog = AlertDialog.Builder(activity).setView(root).create()
            dialogRef = dialog
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            val w = (page.root.resources.displayMetrics.widthPixels * 0.88f).toInt()
            dialog.window?.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        }.onFailure { onToast(it.message ?: "settings failed") }
    }

    private fun switchHome(key: String) {
        homeKey = key
        buildHomeTabs()
        showHome(key)
    }

    private fun showHome(key: String) {
        exitLyricPage()
        // 离开任何 tab 先停下载页轮询，downloads 分支会按需重新启动
        stopDownloadTicker()
        // v4.3.3 第②段第三批：切换 tab 一律回到歌单列表，避免残留详情态
        currentPlaylistId = null
        syncClearHistoryButton(key)
        syncPlaylistChrome(key)
        when (key) {
            "recommend" -> loadSongs("recommend") { CatalogApi.recommend(30) }
            "daily" -> loadSongs("daily") { CatalogApi.dailyRecommend(20) }
            "favorites" -> {
                keyword = ""
                renderSongs(MusicStore.favorites(), I18n.t("favorites"))
            }
            "playlist" -> {
                keyword = ""
                showMyPlaylists()
            }
            "history" -> {
                keyword = ""
                renderSongs(MusicStore.history(), I18n.t("history"))
            }
            "downloads" -> showDownloads()
            "chart" -> showCharts()
        }
    }

    /**
     * v4.3.3 第②段：「清空历史」入口只在历史 tab 下出现（历史列表头部右侧），
     * 其他 tab 一律隐藏，避免误触。
     */
    private fun syncClearHistoryButton(key: String) {
        runCatching {
            page.btnClearHistory.visibility = if (key == "history") View.VISIBLE else View.GONE
            page.btnClearHistory.text = I18n.t("clear_history")
            page.btnClearHistory.contentDescription =
                I18n.t("clear_history_title")
        }
    }

    private fun bindClearHistory() {
        safeClick("clear_history", page.btnClearHistory) { confirmClearHistory() }
    }

    /** 二次确认弹窗：历史清空不可恢复，必须显式确认后才落库 */
    private fun confirmClearHistory() {
        if (MusicStore.history().isEmpty()) {
            onToast(I18n.t("history_empty_tip"))
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("clear_history_title"))
            .setMessage(
                I18n.t("clear_history_message")
            )
            .setPositiveButton(I18n.t("clear_action")) { _, _ -> doClearHistory() }
            .setNegativeButton(I18n.t("cancel_action"), null)
            .show()
    }

    /** 清空历史并立即刷新列表（空历史走空态文案） */
    private fun doClearHistory() {
        MusicStore.clearHistory()
        lastFavKey = null
        renderSongs(emptyList(), I18n.t("history"))
        onToast(I18n.t("history_cleared_tip"))
    }

    private fun loadSongs(labelKey: String, block: suspend () -> List<Song>) {
        // v4.3.10：每次点击都允许刷新，不再用 busy 锁跳过
        val label = homeLabel(labelKey)
        onStatus(I18n.t("loading_tip", label))
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { block() }.getOrDefault(emptyList())
            }
            renderSongs(list, label)
        }
    }

    // ------------------------------------- v4.3.8 最近搜索：搜索框正下方悬浮面板（不占列表空间）

    /** 覆盖层宿主：优先音乐页所在的宿主 FrameLayout，取不到时退回 Activity 内容根 */
    private fun resolveOverlayHost(): FrameLayout? = runCatching {
        (page.root.parent as? FrameLayout)
            ?: activity.findViewById<FrameLayout>(R.id.flMusicHost)
    }.getOrNull()

    /**
     * 构建悬浮面板骨架（install 时创建一次，后续只做显隐与重绘）。
     *
     * 面板不参与音乐页的布局测量：它挂在音乐页宿主的全屏透明覆盖层里，按搜索框的实际
     * 位置绝对定位，因此弹出时不会挤压下方 tab、列表与播放卡的空间。
     * 覆盖层只承担「点面板外部收起」——点面板内部的事件由面板自身消费，不会误收起。
     */
    private fun buildSearchHistoryPanel() {
        if (searchHistoryOverlay != null) return
        val host = resolveOverlayHost() ?: return
        val ctx = page.root.context

        val flow = LinearLayout(ctx).apply {
            id = ID_SEARCH_HISTORY_FLOW
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val scroller = ScrollView(ctx).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                flow,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val card = LinearLayout(ctx).apply {
            id = ID_SEARCH_HISTORY_PANEL
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(4))
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_ui_dialog)
            elevation = dp(10).toFloat()
            // 面板自身消费触摸：避免点在面板内边距时被覆盖层判成「点外部」而误收起
            isClickable = true
            addView(
                scroller,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val overlay = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            isClickable = true
            visibility = View.GONE
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) hideSearchHistoryPanel()
                true
            }
        }
        overlay.addView(
            card,
            FrameLayout.LayoutParams(dp(240), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        // 键盘弹出 / 旋转导致覆盖层尺寸变化时重新定位，保证面板仍贴在搜索框下沿
        overlay.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
            if ((r - l) != (or - ol) || (bt - t) != (ob - ot)) {
                if (overlay.visibility == View.VISIBLE) layoutSearchHistoryPanel()
            }
        }
        host.addView(overlay)
        searchHistoryOverlay = overlay
        searchHistoryPanel = card
        searchHistoryFlow = flow
        searchHistoryScroller = scroller
    }

    /** 监听顶栏搜索框：输入变化与焦点变化都按「聚焦 + 空输入 + 有历史」决定面板显隐 */
    private fun bindSearchBoxWatch() {
        val et = runCatching { page.rowSearch.etSearch }.getOrNull() ?: return
        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = syncSearchHistoryPanel()
        })
        // 叠加全局焦点监听：TopBar 自身的 OnFocusChangeListener 已被搜索胶囊描边占用，
        // 直接 setOnFocusChangeListener 会覆盖它，这里改用可叠加的 ViewTreeObserver 观察者
        runCatching {
            et.viewTreeObserver.addOnGlobalFocusChangeListener { oldFocus, newFocus ->
                if (oldFocus === et && newFocus !== et) hideSearchHistoryPanel()
            }
        }
    }

    /** 顶栏搜索框被点击（聚焦）时由 MusicHub 回调：搜索态空白场景展开「最近搜索」 */
    fun onSearchBoxClicked() {
        // 点击搜索框时焦点可能还在别处，先让输入框拿到焦点再按最新状态判断
        val et = runCatching { page.rowSearch.etSearch }.getOrNull()
        if (et != null && !et.hasFocus()) runCatching { et.requestFocus() }
        syncSearchHistoryPanel()
    }

    /** 按「搜索框是否聚焦 + 是否已输入 + 是否有历史词」决定面板显隐，显示时按最新数据重绘 */
    private fun syncSearchHistoryPanel() {
        if (searchHistoryOverlay == null) return
        val et = runCatching { page.rowSearch.etSearch }.getOrNull()
        val text = et?.text?.toString()?.trim().orEmpty()
        val focused = et?.hasFocus() == true
        val keys = runCatching { MusicStore.searchKeys() }.getOrDefault(emptyList())
        if (!focused || text.isNotEmpty() || keys.isEmpty()) {
            hideSearchHistoryPanel()
            return
        }
        showSearchHistoryPanel(keys)
    }

    /** 显示面板：先重绘词条，再在下一帧按搜索框位置定位（保证能取到覆盖层尺寸） */
    private fun showSearchHistoryPanel(keys: List<String>) {
        val overlay = searchHistoryOverlay ?: return
        renderSearchHistoryTags(keys)
        if (overlay.visibility != View.VISIBLE) overlay.visibility = View.VISIBLE
        overlay.post { layoutSearchHistoryPanel() }
    }

    /** 收起面板：只做显隐，不销毁视图，重复弹出不重建视图树 */
    private fun hideSearchHistoryPanel() {
        searchHistoryOverlay?.visibility = View.GONE
    }

    /**
     * 定位面板：左边缘对齐搜索框左边缘、上边缘贴在搜索框下沿；
     * 搜索框过窄时按最小宽度展示，右越界则向左贴靠，底部越界时改为面板内部滚动。
     */
    private fun layoutSearchHistoryPanel() {
        val overlay = searchHistoryOverlay ?: return
        val card = searchHistoryPanel ?: return
        if (overlay.visibility != View.VISIBLE) return
        val et = runCatching { page.rowSearch.etSearch }.getOrNull() ?: return
        val overlayW = overlay.width
        val overlayH = overlay.height
        if (overlayW <= 0 || overlayH <= 0) return

        val etLoc = IntArray(2)
        val ovLoc = IntArray(2)
        et.getLocationOnScreen(etLoc)
        overlay.getLocationOnScreen(ovLoc)

        val gap = dp(12)
        val maxWidth = (overlayW - gap * 2).coerceAtLeast(dp(120))
        val width = et.width.coerceAtLeast(dp(230)).coerceAtMost(maxWidth)
        var left = etLoc[0] - ovLoc[0]
        if (left + width > overlayW - gap) left = overlayW - gap - width
        left = left.coerceAtLeast(gap)
        val top = (etLoc[1] - ovLoc[1] + et.height + dp(6)).coerceAtLeast(0)
        card.layoutParams = FrameLayout.LayoutParams(
            width,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = left
            topMargin = top
        }

        // 面板整体最高不超过覆盖层剩余高度：超出的词条改为面板内滚动
        val scroller = searchHistoryScroller ?: return
        val rows = (searchHistoryFlow?.childCount ?: 0) - 1
        if (rows <= 0) return
        // 卡片上下内边距 + 底部「清空」行占用的固定高度
        val chrome = dp(6 + 4 + 36)
        val maxList = (overlayH - top - dp(10) - chrome).coerceAtLeast(dp(40))
        val listH = (rows * dp(40)).coerceAtMost(maxList)
        scroller.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            listH
        )
    }

    /** 词条流重绘：每条一行，左侧关键词、右侧删除 X；底部保留「清空最近搜索」入口 */
    private fun renderSearchHistoryTags(keys: List<String>) {
        val host = searchHistoryFlow ?: return
        host.removeAllViews()
        keys.forEach { kw -> host.addView(buildSearchHistoryRow(kw)) }
        host.addView(buildSearchHistoryClearRow())
    }

    /** 单条历史：整行点击即搜索该词并收起面板；右侧 X 只删这一条 */
    private fun buildSearchHistoryRow(kw: String): View {
        val ctx = page.root.context
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            )
            setPadding(dp(10), 0, dp(4), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                hideSearchHistoryPanel()
                searchByKeyword(kw)
            }
        }
        row.addView(TextView(ctx).apply {
            text = kw
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(color(R.color.ui_text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(color(R.color.ui_text_caption))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = I18n.t("delete_action")
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginStart = dp(6) }
            isClickable = true
            isFocusable = true
            setOnClickListener { deleteSearchHistoryItem(kw) }
        })
        return row
    }

    /** 面板底部：清空全部最近搜索（二次确认，确认后收起面板） */
    private fun buildSearchHistoryClearRow(): View {
        val ctx = page.root.context
        return TextView(ctx).apply {
            id = ID_SEARCH_HISTORY_CLEAR
            text = I18n.t("clear_recent_searches")
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.ui_text_caption))
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_ui_pill)
            isClickable = true
            isFocusable = true
            setPadding(dp(14), dp(4), dp(14), dp(4))
            setOnClickListener {
                hideSearchHistoryPanel()
                confirmClearSearchKeys()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(30)
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(4)
            }
        }
    }

    /** 点行内 X：只删这一条，随后从持久化数据重读并立即刷新面板；删空则收起 */
    private fun deleteSearchHistoryItem(kw: String) {
        MusicStore.removeSearchKey(kw)
        val keys = runCatching { MusicStore.searchKeys() }.getOrDefault(emptyList())
        if (keys.isEmpty()) {
            hideSearchHistoryPanel()
        } else {
            showSearchHistoryPanel(keys)
        }
    }

    /** 点「最近搜索」词条：回填搜索框并按当前类型立即搜索（同词会再次置顶） */
    private fun searchByKeyword(kw: String) {
        val et = runCatching { page.rowSearch.etSearch }.getOrNull()
        if (et != null) {
            et.setText(kw)
            et.setSelection(et.text?.length ?: 0)
        }
        syncSearchHistoryPanel()
        performSearch()
    }

    /** 二次确认：搜索关键词清空不可恢复 */
    private fun confirmClearSearchKeys() {
        val keys = runCatching { MusicStore.searchKeys() }.getOrDefault(emptyList())
        if (keys.isEmpty()) {
            onToast(I18n.t("no_recent_searches"))
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("clear_recent_searches"))
            .setMessage(I18n.t("clear_recent_message"))
            .setPositiveButton(I18n.t("clear_short")) { _, _ ->
                doClearSearchKeys()
            }
            // 取消或确认后按搜索框实际状态复位面板（避免弹窗期间失焦导致面板残留）
            .setOnDismissListener { syncSearchHistoryPanel() }
            .show()
    }

    /** 清空搜索关键词并立即收起面板 */
    private fun doClearSearchKeys() {
        MusicStore.clearSearchKeys()
        searchHistoryFlow?.removeAllViews()
        hideSearchHistoryPanel()
        onToast(I18n.t("recent_cleared"))
    }


    /**
     * v4.3.5：搜索结果类型切换栏（单曲/专辑/歌单/MV/B站）已从音乐页移除，
     * 类型统一由顶栏搜索框内的「单曲▼」下拉控制（TopBar.showTypePopup），
     * 这里保留空实现，避免既有调用点（初始化、切语言、主题刷新）空转崩溃。
     */
    @Suppress("UNUSED_PARAMETER")
    private fun buildTypeTabs() = Unit

    // ------------------------------------------------- 搜索类型联动与空态（第②段第五批）

    /** 顶栏搜索框当前输入（去空白）；取不到输入框时回退上一次已生效的关键词 */
    private fun currentKeyword(): String {
        val text = runCatching { page.rowSearch.etSearch.text?.toString() }.getOrNull()
        return text?.trim().orEmpty().ifBlank { keyword.trim() }
    }

    /** 当前搜索类型名（单曲 / 专辑 / 歌单 / MV / B站），用于空态文案 */
    private fun typeLabel(): String = I18n.t("tab_$typeKey")

    /**
     * 空态 / 失败态的动作按钮：插在状态栏下方，默认 gone，
     * 只在「没有结果」与「加载失败」时出现，任何正常结果渲染都会隐藏它。
     */
    private fun installSearchActionButton() {
        val status = runCatching { page.tvMusicStatus }.getOrNull() ?: return
        // 锚定在歌曲列表正上方：即使搜索历史面板已插入状态栏下方，按钮也不会被夹在中间
        val anchor = runCatching { page.rvSongs }.getOrNull() ?: status
        val host = anchor.parent as? LinearLayout ?: return
        val btn = TextView(page.root.context).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.ui_green_link))
            background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_ui_pill)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(16)
                bottomMargin = dp(6)
            }
        }
        btn.setOnClickListener { searchAction?.invoke() }
        runCatching { host.addView(btn, host.indexOfChild(anchor)) }
        searchActionButton = btn
    }

    /** 显示动作按钮（「换个关键词」/「重试」）并绑定回调 */
    private fun showSearchAction(text: String, action: () -> Unit) {
        searchAction = action
        val btn = searchActionButton ?: return
        btn.text = text
        btn.visibility = View.VISIBLE
    }

    /** 离开空态 / 失败态：清掉按钮与回调，避免旧动作残留 */
    private fun clearSearchAction() {
        searchAction = null
        searchActionButton?.visibility = View.GONE
    }

    /** 空态：「没有找到 xxx 的 单曲」+「换个关键词」，点按钮把焦点交回搜索框 */
    private fun showSearchEmpty(kw: String) {
        songAdapter().clear()
        onStatus(I18n.t("search_empty", kw, typeLabel()))
        showSearchAction(I18n.t("try_other_keyword")) { focusSearchBox() }
    }

    /** 失败态：「加载失败，点击重试」，点按钮沿用当前关键词与类型重发请求 */
    private fun showSearchFailed(kw: String) {
        songAdapter().clear()
        onStatus(I18n.t("load_failed"))
        showSearchAction(I18n.t("retry")) { retrySearch(kw) }
    }

    /** 点「换个关键词」：把焦点与输入法交回顶栏搜索框，便于直接改写关键词 */
    private fun focusSearchBox() {
        val et = runCatching { page.rowSearch.etSearch }.getOrNull() ?: return
        runCatching {
            et.requestFocus()
            et.setSelection(et.text?.length ?: 0)
            et.post {
                runCatching {
                    val imm = activity.getSystemService(InputMethodManager::class.java)
                    imm?.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    /** 失败重试：不重复写入「最近搜索」，其余与正常搜索完全一致 */
    private fun retrySearch(kw: String) {
        val target = kw.ifBlank { keyword }
        if (target.isBlank()) return
        runSearch(target, recordHistory = false)
    }

    /** 类型变化后按已有关键词重新搜索；没有关键词则保持当前列表等用户输入 */
    private fun restartSearchForType() {
        val kw = currentKeyword()
        if (kw.isBlank()) return
        runSearch(kw, recordHistory = false)
    }

    /**
     * 按类型分发搜索。
     * [recordHistory] 为 true 时写入「最近搜索」（用户主动搜索）；类型切换与失败重试传 false，
     * 避免同一关键词被反复置顶。
     */
    private fun runSearch(kw: String, recordHistory: Boolean) {
        keyword = kw
        if (recordHistory) runCatching { MusicStore.addSearchKey(kw) }
        clearSearchAction()
        syncSearchHistoryPanel()
        exitLyricPage()
        onStatus(I18n.t("searching", kw))
        // v4.3.3 第②段第五批：上一次请求还没结束（busy）时，等它释放后再按新类型发起，
        // 否则会被各 searchXxx 的 busy 防重入直接丢弃，出现「类型已切、结果没变」。
        if (busy) {
            scope.launch {
                delay(250)
                launchSearch(kw)
            }
        } else {
            launchSearch(kw)
        }
    }

    /** 真正按当前 [typeKey] 分发到具体搜索实现 */
    private fun launchSearch(kw: String) {
        when (typeKey) {
            "song" -> searchSongs(kw)
            "album" -> searchAlbums(kw)
            "playlist" -> searchPlaylists(kw)
            "mv" -> searchMvs(kw)
            else -> searchBili(kw)
        }
    }

    /** 统一的搜索入口：按当前类型分发 */
    fun performSearch() {
        val kw = page.rowSearch.etSearch.text?.toString()?.trim().orEmpty()
        if (kw.isBlank()) {
            onToast(I18n.t("empty_keyword"))
            return
        }
        // v4.3.3 第②段第四批：只有真正发起搜索才记入「最近搜索」（关键词去重置顶，上限 20）
        runSearch(kw, recordHistory = true)
    }

    private fun searchSongs(kw: String) {
        if (busy) return
        busy = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { repo.searchAll(kw) }.getOrNull()
            }
            busy = false
            // v4.3.3 第②段第五批：无返回（异常 / 超时）按失败处理，给出可点重试
            if (outcome == null) {
                showSearchFailed(kw)
                return@launch
            }
            val songs = outcome.songs
            if (songs.isEmpty()) {
                val note = outcome.note.orEmpty()
                if (note.isNotBlank()) {
                    songAdapter().clear()
                    onStatus(note)
                    clearSearchAction()
                } else {
                    showSearchEmpty(kw)
                }
                return@launch
            }
            renderSongs(songs, I18n.t("tab_song"))
        }
    }

    private fun searchAlbums(kw: String) {
        if (busy) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { CatalogApi.searchAlbums(kw, 20) }
            }
            busy = false
            // v4.3.3 第②段第五批：异常与空结果分开处理（失败可重试，空结果给「换个关键词」）
            val list = result.getOrNull()
            if (list == null) {
                showSearchFailed(kw)
                return@launch
            }
            if (list.isEmpty()) {
                showSearchEmpty(kw)
                return@launch
            }
            onStatus(I18n.t("list_album_sub", list.size))
            showRows(
                list.map { album ->
                    rowOf(
                        album.name,
                        if (album.artist.isBlank()) I18n.t("list_track_count", album.count)
                        else "${album.artist} · " + I18n.t("list_track_count", album.count),
                        I18n.t("tab_album"),
                        coverUrl = album.cover,
                        favType = "album",
                        favId = album.id.toString()
                    ) {
                        loadSongs("tab_album") { CatalogApi.albumSongs(album.id) }
                    }
                }
            )
        }
    }

    private fun searchPlaylists(kw: String) {
        if (busy) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { CatalogApi.searchPlaylists(kw, 20) }
            }
            busy = false
            val list = result.getOrNull()
            if (list == null) {
                showSearchFailed(kw)
                return@launch
            }
            if (list.isEmpty()) {
                showSearchEmpty(kw)
                return@launch
            }
            onStatus(I18n.t("list_playlist_sub", list.size))
            showRows(
                list.map { pl ->
                    val sub = if (pl.creator.isBlank()) "${pl.count}" else "${pl.creator} · ${pl.count}"
                    rowOf(pl.name, sub, I18n.t("tab_playlist"),
                        coverUrl = pl.cover,
                        favType = "playlist",
                        favId = pl.id.toString(),
                        // v4.3.12：收藏歌单→创建本地歌单+拉取歌曲
                        onFavPlaylist = { title, cover, remoteId ->
                            onToast("正在收藏歌单…")
                            scope.launch {
                                // v4.3.13：拉取 + 建单 + 批量写入统一在 IO 线程完成。
                                // 此前逐首 addSongToPlaylist（每次都全量解析并回写整个歌单 JSON）
                                // 在几百首以上时是平方级开销，直接卡死主线程。
                                val added = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val songs = CatalogApi.playlistSongs(pl.id)
                                        if (songs.isEmpty()) {
                                            0
                                        } else {
                                            val local = MusicStore.createPlaylist(title, cover)
                                            MusicStore.addSongsToPlaylist(local.id, songs)
                                        }
                                    }.getOrDefault(0)
                                }
                                withContext(Dispatchers.IO) { MusicStore.toggleFavBig("playlist", remoteId) }
                                onToast("已收藏歌单：$title（$added 首）")
                                refreshRowFavMarks()
                            }
                        }
                    ) {
                        loadSongs("tab_playlist") { CatalogApi.playlistSongs(pl.id) }
                    }
                }
            )
        }
    }

    private fun searchMvs(kw: String) {
        if (busy) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { CatalogApi.searchMvs(kw, 20) }
            }
            busy = false
            val list = result.getOrNull()
            if (list == null) {
                showSearchFailed(kw)
                return@launch
            }
            if (list.isEmpty()) {
                showSearchEmpty(kw)
                return@launch
            }
            onStatus(I18n.t("list_mv_sub", list.size))
            showRows(
                list.map { mv ->
                    rowOf(mv.name, mv.artist, "MV",
                        coverUrl = mv.cover,
                        favType = "mv",
                        favId = mv.id.toString()
                    ) { playMv(mv.id, mv.name) }
                }
            )
        }
    }

    private fun searchBili(kw: String) {
        if (busy) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { CatalogApi.searchBili(kw) }
            }
            busy = false
            val list = result.getOrNull()
            if (list == null) {
                showSearchFailed(kw)
                return@launch
            }
            if (list.isEmpty()) {
                showSearchEmpty(kw)
                return@launch
            }
            onStatus(I18n.t("list_bili_sub", list.size))
            showRows(
                list.map { v ->
                    rowOf(v.title, "${v.author} · ${formatSec(v.durationSec)}", I18n.t("tab_bili"),
                        coverUrl = v.cover,
                        favType = "bili",
                        favId = v.bvid
                    ) {
                        playBili(v.bvid, v.title)
                    }
                }
            )
        }
    }

    // ------------------------------------------------------------------ 结果渲染

    /** v4.3.3 歌曲封面地址：lx 脚本回传 img/pic 二选一，其余音源为空 */
    fun coverOf(song: Song?): String? {
        val s = song ?: return null
        val u = s.extra["pic"]?.takeIf { it.isNotBlank() }
            ?: s.extra["img"]?.takeIf { it.isNotBlank() }
            ?: s.extra["coverUrl"]?.takeIf { it.isNotBlank() }
            ?: s.extra["cover"]?.takeIf { it.isNotBlank() }
            ?: s.extra["albumPic"]?.takeIf { it.isNotBlank() }
        return u
    }

    private fun renderSongs(list: List<Song>, title: String) {
        currentList = list
        listTitle = title
        // v4.3.3 第②段第五批：进入正常渲染即收起空态 / 失败态动作按钮
        clearSearchAction()
        if (list.isEmpty()) {
            songAdapter().clear()
            onStatus(emptyHintOf(title))
            return
        }
        onStatus(I18n.t("list_song_sub", title, list.size))
        showRows(buildSongRows(list))
    }

    /** v4.3.3 第④段：把当前语言下的列表标题反查成词条 key，供切换语言时重算副标题前缀 */
    private fun titleKeyOf(title: String): String? = LIST_TITLE_KEYS.firstOrNull { I18n.t(it) == title }

    /** v4.3.3 第②段：列表空态文案，收藏 / 历史给出各自的引导语 */
    private fun emptyHintOf(title: String): String = when (homeKey) {
        "history" -> I18n.t("list_empty_history")
        "favorites" -> I18n.t("list_empty_favorites")
        else -> I18n.t("list_empty_generic", title)
    }

    // ------------------------------------------------------------------ 我的歌单（第②段第三批）

    /**
     * v4.3.3 第②段第三批：歌单列表页。
     * 只读取 MusicStore.playlists() 的歌单元数据（歌单名 / 封面 / 曲目数），
     * 点击行调用 openPlaylistDetail 打开该歌单详情（详情由 renderPlaylistDetail 渲染）。
     */
    private fun showMyPlaylists() {
        // 回到列表一律清掉详情指针，避免详情态残留
        currentPlaylistId = null
        syncPlaylistChrome(homeKey)
        val lists = runCatching { MusicStore.playlists() }.getOrDefault(emptyList())
        if (lists.isEmpty()) {
            songAdapter().clear()
            // v4.3.16：旧版把全部歌单塞在一个键里，升级后首次进入需后台迁移到文件存储，
            // 迁移期间先提示并轮询，完成后自动刷新，避免误显示「还没有歌单」
            if (MusicStore.isPlaylistMigrating()) {
                onStatus("正在整理本地歌单数据…")
                scope.launch {
                    var waited = 0
                    while (MusicStore.isPlaylistMigrating() && waited < 30000) {
                        delay(200)
                        waited += 200
                    }
                    showMyPlaylists()
                }
                return
            }
            onStatus(I18n.t("playlist_empty"))
            return
        }
        onStatus(I18n.t("playlist_list_hint", lists.size))
        showRows(lists.map { playlistRow(it) })
    }

    /** 歌单行：封面优先用歌单自定义封面，缺失时回落到首曲封面；副标题固定展示曲目数 */
    private fun playlistRow(p: Playlist): SongRow {
        val cover = p.cover.takeIf { it.isNotBlank() }
            ?: p.songs.firstOrNull()?.let { coverOf(it) }
        val sub = I18n.t("song_count", p.count)
        return rowOf(p.title, sub, I18n.t("playlist_tag"), cover) {
            openPlaylistDetail(p.id)
        }
    }

    /** 新建歌单：弹输入框，确认后写入 MusicStore 并立即刷新列表（空名由 MusicStore 回退默认名） */
    private fun promptCreatePlaylist() {
        val input = EditText(activity).apply {
            hint = I18n.t("playlist_name_hint")
            setSingleLine(true)
            setTextColor(color(R.color.ui_text_primary))
            setHintTextColor(color(R.color.ui_text_caption))
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("playlist_new_title"))
            .setView(input)
            .setNegativeButton(I18n.t("cancel_action"), null)
            .setPositiveButton(I18n.t("create_action")) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                val created = runCatching { MusicStore.createPlaylist(name) }.getOrNull()
                if (created == null) {
                    onToast(I18n.t("playlist_create_failed"))
                } else {
                    onToast(I18n.t("playlist_created", created.title))
                }
                // 列表态回到歌单列表；若在详情态（从「加入歌单…」新建）则只刷新当前详情，避免被踢回列表
                if (currentPlaylistId == null) showMyPlaylists() else refreshPlaylistDetail()
            }
            .show()
    }

    /** v4.3.12：导入歌单——粘贴分享链接，自动识别 QQ音乐/网易云/酷狗 并拉取歌曲 */
    private fun promptImportPlaylist() {
        val input = EditText(activity).apply {
            hint = "粘贴歌单分享链接"
            setSingleLine(true)
            setTextColor(color(R.color.ui_text_primary))
            setHintTextColor(color(R.color.ui_text_caption))
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        AlertDialog.Builder(activity)
            .setTitle("导入歌单")
            .setMessage("支持 QQ音乐 / 网易云 / 酷狗 分享链接")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("导入") { _, _ ->
                val link = input.text?.toString()?.trim().orEmpty()
                if (link.isBlank()) {
                    onToast("请输入链接")
                    return@setPositiveButton
                }
                onToast("正在解析歌单…")
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { CatalogApi.importPlaylistFromUrl(link) }.getOrNull()
                    }
                    if (result == null || result.songs.isEmpty()) {
                        onToast("解析失败，请检查链接")
                        return@launch
                    }
                    val total = result.songs.size
                    if (total > 300) onToast("正在写入歌单（$total 首），请稍候…")
                    // v4.3.13：建单 + 批量写入一次性放到 IO 线程，避免主线程长时间阻塞造成 ANR
                    val added = withContext(Dispatchers.IO) {
                        runCatching {
                            val pl = MusicStore.createPlaylist(result.title, result.cover)
                            MusicStore.addSongsToPlaylist(pl.id, result.songs)
                        }.getOrDefault(0)
                    }
                    onToast("已导入：${result.title}（$added 首）")
                    showMyPlaylists()
                }
            }
            .show()
    }

    /** 歌单 tab 的头部元素同步：列表页只露出「新建歌单」，详情标题栏仅详情态可见 */
    private fun syncPlaylistChrome(key: String) {
        runCatching {
            val inPlaylist = key == "playlist"
            val detail = inPlaylist && currentPlaylistId != null
            page.btnNewPlaylist.visibility = if (inPlaylist && !detail) View.VISIBLE else View.GONE
            page.btnImportPlaylist.visibility = if (inPlaylist && !detail) View.VISIBLE else View.GONE
            page.btnNewPlaylist.text = I18n.t("playlist_new_btn")
            page.rowPlaylistHeader.visibility = if (detail) View.VISIBLE else View.GONE
            if (!detail) {
                page.tvPlaylistTitle.text = I18n.t("home_my_playlists")
                page.tvPlaylistSub.text = I18n.t("song_count_total", 0)
            }
        }
    }

    private fun bindPlaylistChrome() {
        safeClick("new_playlist", page.btnNewPlaylist) { promptCreatePlaylist() }
        safeClick("import_playlist", page.btnImportPlaylist) { promptImportPlaylist() }
        // 标题栏返回：详情态回歌单列表，列表态也回列表（幂等兜底）
        safeClick("playlist_back", page.ivPlaylistBack) { backToPlaylists() }
        safeClick("playlist_more", page.ivPlaylistMore) {
            // 详情态才展开歌单操作菜单，列表态点更多只回列表兜底
            val p = currentPlaylistId?.let { id ->
                runCatching { MusicStore.playlist(id) }.getOrNull()
            }
            if (p == null) backToPlaylists() else showPlaylistMenu(p)
        }
    }

    /** 详情态 → 列表：不切 tab，只重置详情指针并重渲染列表 */
    private fun backToPlaylists() {
        currentPlaylistId = null
        showMyPlaylists()
    }

    // ------------------------------------------------------------------ 歌单详情（第②段第三批-B）

    /**
     * v4.3.3 第②段第三批-B：进入歌单详情。
     * 详情仍属于「歌单」tab，只切换 currentPlaylistId 后重渲染，不切 tab、不重建页面容器。
     */
    private fun openPlaylistDetail(id: String) {
        val p = runCatching { MusicStore.playlist(id) }.getOrNull()
        if (p == null) {
            // 迁移未完成时列表还不存在，等迁移结束再重试一次，避免误报「歌单不存在」
            if (MusicStore.isPlaylistMigrating()) {
                onStatus("正在整理本地歌单数据…")
                scope.launch {
                    var waited = 0
                    while (MusicStore.isPlaylistMigrating() && waited < 30000) {
                        delay(200)
                        waited += 200
                    }
                    openPlaylistDetail(id)
                }
                return
            }
            onToast(I18n.t("playlist_not_found"))
            backToPlaylists()
            return
        }
        currentPlaylistId = p.id
        syncPlaylistChrome(homeKey)
        renderPlaylistDetail(p)
    }

    /** 详情渲染：标题栏（歌单名 + 曲目数）+ 曲目列表（点播 / 长按移出歌单） */
    private fun renderPlaylistDetail(p: Playlist) {
        currentList = p.songs
        listTitle = p.title
        page.tvPlaylistTitle.text = p.title
        page.tvPlaylistSub.text = I18n.t("song_count_total", p.count)
        if (p.songs.isEmpty()) {
            songAdapter().clear()
            onStatus(I18n.t("playlist_detail_empty"))
            return
        }
        onStatus(I18n.t("playlist_detail_hint", p.title, p.count))
        showRows(p.songs.mapIndexed { index, _ -> playlistSongRow(p, p.songs, index) })
    }

    /** 详情曲目行：点播以「歌单全曲」为队列，长按弹本歌单专用菜单（含从歌单移除） */
    private fun playlistSongRow(p: Playlist, list: List<Song>, index: Int): SongRow {
        val song = list[index]
        return SongRow(
            title = song.title,
            subtitle = if (song.artist.isBlank()) {
                I18n.t("unknown_artist")
            } else {
                song.artist
            },
            tag = shortSourceTag(song),
            coverUrl = coverOf(song),
            onClick = { onPlay(list, index) },
            onLongClick = {
                showPlaylistSongMenu(p, song)
                true
            },
            favorited = MusicStore.isFavorite(song),
            // v4.3.12：歌单详情单曲也显示爱心，点击收藏
            onFavClick = {
                MusicStore.toggleFavorite(song)
                onToast(
                    if (MusicStore.isFavorite(song)) {
                        I18n.t("fav_added")
                    } else {
                        I18n.t("fav_removed")
                    }
                )
                lastFavKey = null
                refreshFavMark()
                refreshRowFavMarks()
                if (homeKey == "favorites") {
                    renderSongs(MusicStore.favorites(), I18n.t("favorites"))
                }
            }
        )
    }

    /** 详情曲目长按菜单：播放 / 从歌单移除（移除只改歌单成员，不删除歌曲文件，故不二次确认） */
    private fun showPlaylistSongMenu(p: Playlist, song: Song) {
        val items = arrayOf(
            I18n.t("play"),
            I18n.t("playlist_remove_song")
        )
        AlertDialog.Builder(activity)
            .setTitle(song.title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val list = p.songs
                        if (list.isNotEmpty()) {
                            val idx = list.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
                            onPlay(list, idx)
                        }
                    }
                    1 -> {
                        val ok = runCatching {
                            MusicStore.removeSongFromPlaylist(p.id, song.id)
                        }.getOrDefault(false)
                        onToast(
                            if (ok) {
                                I18n.t("playlist_removed", song.title)
                            } else {
                                I18n.t("playlist_remove_failed")
                            }
                        )
                        if (ok) refreshPlaylistDetail()
                    }
                }
            }
            .setNegativeButton(I18n.t("cancel_action"), null)
            .show()
    }

    /** 标题栏「更多」菜单：重命名 / 删除 / 播放全部 / 加入队列 */
    private fun showPlaylistMenu(p: Playlist) {
        val items = arrayOf(
            I18n.t("rename_action"),
            I18n.t("playlist_delete"),
            I18n.t("play_all"),
            I18n.t("add_to_queue")
        )
        AlertDialog.Builder(activity)
            .setTitle(p.title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> promptRenamePlaylist(p)
                    1 -> confirmDeletePlaylist(p)
                    2 -> playPlaylistAll(p)
                    3 -> enqueuePlaylist(p)
                }
            }
            .setNegativeButton(I18n.t("cancel_action"), null)
            .show()
    }

    /** 重命名：弹输入框（预填旧名）作为二次确认，确认后写入 MusicStore 并刷新详情 */
    private fun promptRenamePlaylist(p: Playlist) {
        val input = EditText(activity).apply {
            hint = I18n.t("playlist_name_hint")
            setSingleLine(true)
            setText(p.title)
            setSelection(text?.length ?: 0)
            setTextColor(color(R.color.ui_text_primary))
            setHintTextColor(color(R.color.ui_text_caption))
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("playlist_rename_title"))
            .setView(input)
            .setNegativeButton(I18n.t("cancel_action"), null)
            .setPositiveButton(I18n.t("save_action")) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    onToast(I18n.t("playlist_name_empty"))
                    return@setPositiveButton
                }
                val ok = runCatching { MusicStore.renamePlaylist(p.id, name) }.getOrDefault(false)
                if (ok) {
                    onToast(
                        I18n.t("playlist_renamed", name)
                    )
                    refreshPlaylistDetail()
                } else {
                    onToast(I18n.t("playlist_rename_failed"))
                }
            }
            .show()
    }

    /** 删除：不可恢复，必须二次确认；删除成功后回歌单列表，失败则停留在详情 */
    private fun confirmDeletePlaylist(p: Playlist) {
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("playlist_delete"))
            .setMessage(
                I18n.t("playlist_delete_message", p.title, p.count)
            )
            .setNegativeButton(I18n.t("cancel_action"), null)
            .setPositiveButton(I18n.t("delete_action")) { _, _ ->
                val ok = runCatching { MusicStore.deletePlaylist(p.id) }.getOrDefault(false)
                onToast(
                    if (ok) {
                        I18n.t("playlist_deleted", p.title)
                    } else {
                        I18n.t("delete_failed")
                    }
                )
                if (ok) backToPlaylists() else refreshPlaylistDetail()
            }
            .show()
    }

    /** 播放全部：以歌单全曲作为播放队列，从第一首开始播 */
    private fun playPlaylistAll(p: Playlist) {
        if (p.songs.isEmpty()) {
            onToast(I18n.t("playlist_is_empty"))
            return
        }
        onPlay(p.songs, 0)
    }

    /**
     * 加入队列：在现有队列末尾追加整张歌单。
     * MusicPlayer 只有整队覆盖式 setQueue，这里先拼接再以 autoPlay=false 写回，
     * 并把原来正在播放的状态恢复回来，避免队列变更把播放器 UI 卡在暂停态。
     */
    private fun enqueuePlaylist(p: Playlist) {
        if (p.songs.isEmpty()) {
            onToast(I18n.t("playlist_is_empty"))
            return
        }
        val st = MusicPlayer.state
        val merged = st.queue + p.songs
        val keep = st.index.coerceIn(0, merged.size - 1)
        MusicPlayer.setQueue(merged, keep, autoPlay = false)
        if (st.playing) runCatching { MusicPlayer.play() }
        onToast(
            I18n.t("playlist_queued", p.songs.size, merged.size)
        )
    }

    /** 详情刷新：按 currentPlaylistId 重读 MusicStore，歌单已被删除时退回列表 */
    private fun refreshPlaylistDetail() {
        val id = currentPlaylistId ?: return
        val p = runCatching { MusicStore.playlist(id) }.getOrNull()
        if (p == null) {
            backToPlaylists()
            return
        }
        currentPlaylistId = p.id
        syncPlaylistChrome(homeKey)
        renderPlaylistDetail(p)
    }

    /**
     * v4.3.3 第②段：歌曲列表行构建。
     * 收藏标记直接取 [MusicStore.isFavorite]，首屏渲染与收藏状态刷新共用同一份构建逻辑，
     * 保证列表行、播放页快捷图标、歌词页星标三处始终一致。
     */
    private fun buildSongRows(list: List<Song>): List<SongRow> = list.mapIndexed { index, song ->
        SongRow(
            title = song.title,
            subtitle = if (song.artist.isBlank()) {
                I18n.t("unknown_artist")
            } else {
                song.artist
            },
            tag = shortSourceTag(song),
            coverUrl = coverOf(song),
            onClick = { onPlay(list, index) },
            onLongClick = {
                showSongMenu(song)
                true
            },
            favorited = MusicStore.isFavorite(song),
            // v4.3.12：单曲行也显示爱心，点击收藏
            onFavClick = {
                MusicStore.toggleFavorite(song)
                onToast(
                    if (MusicStore.isFavorite(song)) {
                        I18n.t("fav_added")
                    } else {
                        I18n.t("fav_removed")
                    }
                )
                lastFavKey = null
                refreshFavMark()
                refreshRowFavMarks()
                if (homeKey == "favorites") {
                    renderSongs(MusicStore.favorites(), I18n.t("favorites"))
                }
            }
        )
    }

    /** v4.3.3 第②段：收藏状态变化后就地刷新当前列表行的收藏标记（不改变滚动位置） */
    private fun refreshRowFavMarks() {
        if (currentList.isEmpty()) return
        runCatching {
            // 歌单详情态沿用详情行构建，避免收藏刷新把「从歌单移除」长按菜单覆盖成通用菜单
            val detail = currentPlaylistId?.let { id ->
                runCatching { MusicStore.playlist(id) }.getOrNull()
            }
            val rows = if (detail != null && homeKey == "playlist") {
                currentList.mapIndexed { index, _ -> playlistSongRow(detail, currentList, index) }
            } else {
                buildSongRows(currentList)
            }
            songAdapter().submit(rows)
        }
    }

    private fun showDownloads() {
        keyword = ""
        renderDownloads()
    }

    private data class DlState(val status: Int, val soFar: Long, val total: Long, val reason: Int) {
        val running: Boolean get() = status == DownloadManager.STATUS_RUNNING ||
            status == DownloadManager.STATUS_PENDING || status == DownloadManager.STATUS_PAUSED
    }

    private fun downloadManager(): DownloadManager? =
        activity.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager

    private fun queryDownloadStates(ids: List<Long>): Map<Long, DlState> {
        val dm = downloadManager() ?: return emptyMap()
        if (ids.isEmpty()) return emptyMap()
        val out = HashMap<Long, DlState>()
        runCatching {
            dm.query(DownloadManager.Query().setFilterById(*ids.toLongArray()))?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID))
                    val soFar = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)).toLong()
                    val total = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)).toLong()
                    val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val rs = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    out[id] = DlState(st, soFar, total, rs)
                }
            }
        }
        return out
    }

    private fun downloadReasonText(code: Int): String = when (code) {
        DownloadManager.ERROR_CANNOT_RESUME -> I18n.t("dl_reason_cannot_resume")
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> I18n.t("dl_reason_no_storage")
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> I18n.t("dl_reason_exists")
        DownloadManager.ERROR_FILE_ERROR -> I18n.t("dl_reason_file_error")
        DownloadManager.ERROR_HTTP_DATA_ERROR -> I18n.t("dl_reason_network")
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> I18n.t("dl_reason_no_space")
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> I18n.t("dl_reason_redirects")
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> I18n.t("dl_reason_bad_response")
        DownloadManager.ERROR_UNKNOWN -> I18n.t("dl_reason_unknown")
        else -> if (I18n.isEnglish()) "HTTP $code" else "HTTP $code"
    }

    private fun downloadSavedFile(task: DownloadTask): File? {
        val candidates = ArrayList<File>()
        if (task.path.isNotBlank()) candidates.add(File(task.path))
        candidates.add(File(publicDownloadPath(task.name)))
        activity.getExternalFilesDir(Environment.DIRECTORY_MUSIC)?.let {
            candidates.add(File(it, "$DOWNLOAD_SUBDIR/${task.name}"))
            candidates.add(File(it, task.name))
        }
        return candidates.firstOrNull { it.isFile && it.length() > 0 }
    }

    private var downloadTicker: Job? = null

    private fun localSongOf(f: File, title: String): Song = Song(
        id = f.absolutePath,
        title = title.ifBlank { f.nameWithoutExtension },
        artist = "",
        sourceId = "builtin_local",
        sourceName = I18n.t("download_action"),
        playUrl = f.absolutePath,
        localUri = f.absolutePath
    )

    private fun renderDownloads(scrollTop: Boolean = true) {
        val tasks = MusicStore.downloadTasks()
        val states = queryDownloadStates(tasks.map { it.id })
        val songs = ArrayList<Song>()
        tasks.forEach { t -> downloadSavedFile(t)?.let { songs.add(localSongOf(it, t.title)) } }
        val legacyFiles = MusicStore.downloads().map { File(it) }
            .filter { f -> f.isFile && songs.none { s -> s.localUri == f.absolutePath } }
        legacyFiles.forEach { f -> songs.add(localSongOf(f, f.nameWithoutExtension)) }
        currentList = songs
        if (tasks.isEmpty() && songs.isEmpty()) {
            songAdapter().clear()
            onStatus(I18n.t("dl_empty"))
            stopDownloadTicker()
            return
        }
        val running = tasks.count { states[it.id]?.running == true }
        onStatus(
            if (tasks.isEmpty()) {
                I18n.t("dl_legacy_count", legacyFiles.size)
            } else {
                I18n.t("dl_task_count", tasks.size, running)
            }
        )
        val rows = tasks.map { downloadRow(it, states[it.id]) } + legacyFiles.map { f ->
            val i = currentList.indexOfFirst { it.localUri == f.absolutePath }
            rowOf(
                f.nameWithoutExtension,
                I18n.t("dl_done_prefix") + readableSize(f.length()),
                I18n.t("dl_done_state")
            ) { if (i >= 0) onPlay(currentList, i) }
        }
        if (scrollTop) showRows(rows) else songAdapter().submit(rows)
        syncDownloadTicker(running > 0)
    }

    /** 有进行中的任务时每秒刷新一次下载页。 */
    private fun syncDownloadTicker(active: Boolean) {
        if (!active) {
            stopDownloadTicker()
            return
        }
        if (downloadTicker?.isActive == true) return
        downloadTicker = scope.launch {
            while (true) {
                delay(1_000L)
                if (homeKey != "downloads") break
                withContext(Dispatchers.Main) { runCatching { renderDownloads(false) } }
            }
            downloadTicker = null
        }
    }

    private fun stopDownloadTicker() {
        downloadTicker?.cancel()
        downloadTicker = null
    }

    private fun percentOf(st: DlState): Int =
        if (st.total > 0) ((st.soFar * 100) / st.total).toInt().coerceIn(0, 100) else 0

    private fun downloadSubtitle(t: DownloadTask, st: DlState?, file: File?): String {
        if (st == null) {
            return if (file != null) I18n.t("dl_done_prefix") + readableSize(file.length())
            else I18n.t("dl_queued_wait")
        }
        return when (st.status) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                val size = file?.length()?.takeIf { it > 0 } ?: st.soFar
                I18n.t("dl_done_prefix") + readableSize(size)
            }

            DownloadManager.STATUS_FAILED ->
                I18n.t("dl_failed_prefix") + downloadReasonText(st.reason)

            DownloadManager.STATUS_PAUSED ->
                I18n.t("dl_paused_prefix") + "${percentOf(st)}%"

            else -> {
                val pct = percentOf(st)
                val body = I18n.t("dl_downloading", pct)
                if (st.total > 0) "$body · ${readableSize(st.soFar)}/${readableSize(st.total)}" else body
            }
        }
    }

    private fun downloadRow(t: DownloadTask, st: DlState?): SongRow {
        val file = downloadSavedFile(t)
        val tag = when {
            st == null -> if (file != null) I18n.t("dl_done_state") else I18n.t("dl_queued_state")
            st.status == DownloadManager.STATUS_SUCCESSFUL -> I18n.t("dl_done_state")
            st.status == DownloadManager.STATUS_FAILED -> I18n.t("dl_failed_state")
            st.status == DownloadManager.STATUS_PAUSED -> I18n.t("dl_paused_state")
            else -> I18n.t("dl_running_state")
        }
        val idx = currentList.indexOfFirst { it.localUri == file?.absolutePath }
        return rowOf(t.title.ifBlank { t.name }, downloadSubtitle(t, st, file), tag) {
            if (idx >= 0) onPlay(currentList, idx)
            else onStatus(I18n.t("dl_not_ready"))
        }
    }

    private fun showCharts() {
        if (busy) return
        busy = true
        onStatus(I18n.t("chart_loading"))
        scope.launch {
            val charts = withContext(Dispatchers.IO) {
                runCatching { CatalogApi.charts() }.getOrDefault(emptyList())
            }
            busy = false
            // v4.3.3 第②段：B站音乐榜是本地固定入口，不依赖 QQ 音乐榜单目录是否可用
            val biliRow = rowOf(
                I18n.t("bili_chart"),
                I18n.t("bili_chart_desc"),
                I18n.t("tab_bili")
            ) { showBiliRanking() }
            if (charts.isEmpty()) {
                onStatus(I18n.t("chart_unavailable"))
                return@launch
            }
            onStatus(I18n.t("chart_hint", charts.size + 1))
            val rows = charts.map { ref ->
                rowOf(ref.name, "", I18n.t("chart_tag")) {
                    loadSongs("tab_chart") { CatalogApi.chartSongs(ref.id, 50) }
                }
            }
            showRows(rows + biliRow)
        }
    }

    /**
     * v4.3.3 第②段：B站音乐榜。
     * 走 [CatalogApi.biliRanking]（bilibili 音乐区 rid=3 的 ranking/v2），
     * 曲目点击复用 [playBili] 的音频解析与播放路径，不新增播放链路。
     */
    private fun showBiliRanking() {
        if (busy) return
        busy = true
        onStatus(I18n.t("bili_loading"))
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { CatalogApi.biliRanking() }.getOrDefault(emptyList())
            }
            busy = false
            if (list.isEmpty()) {
                songAdapter().clear()
                onStatus(I18n.t("bili_unavailable"))
                return@launch
            }
            onStatus(I18n.t("bili_hint", list.size))
            showRows(
                list.map { v ->
                    rowOf(
                        v.title,
                        if (v.author.isBlank()) {
                            formatSec(v.durationSec)
                        } else {
                            "${v.author} · ${formatSec(v.durationSec)}"
                        },
                        I18n.t("tab_bili"),
                        v.cover.takeIf { it.isNotBlank() }
                    ) { playBili(v.bvid, v.title) }
                }
            )
        }
    }

    // ------------------------------------------------------------------ 播放器功能行

    private fun buildPlayerActions() {
        val box = page.llPlayerActions
        box.removeAllViews()
        box.gravity = Gravity.CENTER_VERTICAL

        val cover = ImageView(page.root.context)
        cover.layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(8) }
        cover.setPadding(dp(8), dp(8), dp(8), dp(8))
        cover.setImageResource(R.drawable.ic_play)
        cover.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_circle_play)
        cover.isClickable = true
        cover.contentDescription = I18n.t("player_action_lyric_page")
        cover.setOnClickListener { enterLyricPage() }
        box.addView(cover)

        action("player", I18n.t("player_action_now_playing")) { enterPlayerPage() }
        action("lyric", I18n.t("player_action_lyric")) { enterLyricPage() }
        action("desk", I18n.t("desk_lyric")) { toggleDeskLyric() }
        action("quality", I18n.t("player_action_quality", qualityShort())) { chooseQuality() }
        action("source", I18n.t("player_action_resolve_source")) { pickSourceForCurrent() }
        action("download", I18n.t("download_action")) { downloadCurrent() }
        action("eq", I18n.t("eq")) { showEqDialog() }
        action("timer", I18n.t("sleep_timer")) { showSleepDialog() }
        action("speed", I18n.t("player_action_speed", speedText())) { showSpeedDialog() }
        action("theme", themeLabel()) { toggleTheme() }
        action("lang", I18n.languageLabel()) { toggleLanguage() }
    }

    private fun action(key: String, label: String, onClick: () -> Unit) {
        val tv = pill(label, false)
        tv.tag = key
        tv.setOnClickListener { onClick() }
        page.llPlayerActions.addView(tv)
    }

    private fun qualityShort(): String = when (MusicStore.quality) {
        MusicStore.QUALITY_FLAC -> "FLAC"
        MusicStore.QUALITY_320 -> "320K"
        else -> "128K"
    }

    private fun speedText(): String {
        val v = MusicPlayer.speed
        return if (v == 1f) "1.0x" else String.format("%.2fx", v).replace(".00x", ".0x")
    }

    private fun refreshActionLabels() {
        // 仅刷新倍速按钮文案，避免整行重建导致点击抖动
        val box = page.llPlayerActions
        for (i in 0 until box.childCount) {
            val child = box.getChildAt(i)
            if (child is TextView && child.tag == "speed") {
                val text = I18n.t("player_action_speed", speedText())
                if (child.text.toString() != text) child.text = text
            }
        }
    }

    // ------------------------------------------------------------------ 音质 / 选源 / 下载

    private fun chooseQuality() {
        val labels = arrayOf(
            I18n.t("quality_flac"),
            I18n.t("quality_320"),
            I18n.t("quality_128")
        )
        val values = arrayOf(
            MusicStore.QUALITY_FLAC,
            MusicStore.QUALITY_320,
            MusicStore.QUALITY_128
        )
        val checked = values.indexOf(MusicStore.quality).coerceAtLeast(0)
        val hasSong = MusicPlayer.state.song != null
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("quality_choice_title"))
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                MusicStore.quality = values[which]
                SongResolver.preferredQuality = values[which]
                if (hasSong) MusicPlayer.reloadCurrent()
                onToast(
                    if (hasSong) I18n.t("quality_set_reload", labels[which])
                    else I18n.t("quality_set_next", labels[which])
                )
                dialog.dismiss()
                buildPlayerActions()
            }
            .setNegativeButton(I18n.t("cancel_action"), null)
            .show()
    }

    private fun shortTrack(track: String): String = when (track) {
        MusicSource.TRACK_A -> if (I18n.isEnglish()) "Track A" else "A轨"
        MusicSource.TRACK_B -> if (I18n.isEnglish()) "Track B" else "B轨"
        else -> if (I18n.isEnglish()) "Local" else "本机"
    }

    /**
     * v4.3.3：单曲手动选源。
     * 首项是「自动」，其余按 A/B/本机 轨道分组列出已启用音源；
     * 选具体音源时先走该音源，失败后仍按跨轨顺序继续降级（A 轨失败→B 轨→A 轨备用端点）。
     */
    /** v4.3.3：为指定歌曲手动选源（A 轨 / B 轨分组，选中后本次运行内优先解析该曲） */
    private fun pickSourceForSong(song: Song) {
        val enabledAll = repo.enabledSources()
        if (enabledAll.isEmpty()) {
            onToast(if (I18n.isEnglish()) "No source enabled" else "没有已启用的音源")
            return
        }
        val items = ArrayList<String>()
        val table = ArrayList<MusicSource?>()
        val pinned = SongResolver.pinnedSource(song.id)
        items.add(if (I18n.isEnglish()) "Auto (A track → B track)" else "自动（先 A 轨，再 B 轨）")
        table.add(null)
        val groups = repo.grouped()
        listOf(MusicSource.TRACK_A, MusicSource.TRACK_B, MusicSource.TRACK_LOCAL).forEach { track ->
            groups[track].orEmpty().filter { repo.isEnabled(it.id) }.forEach { s ->
                val mark = if (s.id == pinned) " ✓" else ""
                items.add("[" + shortTrack(track) + "] " + s.displayName + mark)
                table.add(s)
            }
        }
        AlertDialog.Builder(activity)
            .setTitle(if (I18n.isEnglish()) "Resolve with this source" else "用此音源解析")
            .setItems(items.toTypedArray()) { _, which ->
                val src = table.getOrNull(which)
                if (src == null) resolveAuto(song) else resolveWithSource(song, src)
            }
            .setNegativeButton(I18n.t("cancel_action"), null)
            .show()
    }

    private fun pickSourceForCurrent() {
        val song = MusicPlayer.state.song
        if (song == null) {
            onToast(if (I18n.isEnglish()) "Nothing playing" else "当前没有播放中的歌曲")
            return
        }
        pickSourceForSong(song)
    }


    private fun resolveAuto(song: Song) {
        SongResolver.unpinSource(song.id)
        onStatus(if (I18n.isEnglish()) "Resolving across tracks…" else "正在按轨道顺序解析…")
        resolveAndPlay(song, null)
    }


    private fun resolveWithSource(song: Song, src: MusicSource) {
        // 本次运行内该曲固定优先用这个音源，失败后仍会按轨道顺序继续降级
        SongResolver.pinSource(song.id, src.id)
        onStatus(
            if (I18n.isEnglish()) "Resolving with ${src.displayName}…"
            else "正在用「${src.displayName}」解析…"
        )
        resolveAndPlay(song, src.id)
    }


    /** 统一走 [SourceRepository.resolveAcrossTracks]，失败时把每一次真实尝试原因完整展示。 */
    private fun resolveAndPlay(song: Song, preferredId: String?) {
        scope.launch {
            val trials = ArrayList<String>()
            var used: com.shangyin.auto.music.MusicSource? = null
            val url = withContext(Dispatchers.IO) {
                runCatching {
                    repo.resolveAcrossTracks(
                        song,
                        preferredId ?: SongResolver.pinnedSource(song.id),
                        { t -> trials.add(t.label()) },
                        { s -> used = s }
                    )
                }.getOrNull()
            }
            if (url.isNullOrBlank()) {
                val lines = trials.joinToString("\n").ifBlank {
                    MusicSourceErrors.last.orEmpty().ifBlank {
                        if (I18n.isEnglish()) "no playable url" else "取不到可播放地址"
                    }
                }
                onStatus((if (I18n.isEnglish()) "Resolve failed" else "解析失败") + "：" + (trials.lastOrNull() ?: lines))
                AlertDialog.Builder(activity)
                    .setTitle(if (I18n.isEnglish()) "All sources failed" else "该曲所有音源均解析失败")
                    .setMessage(lines)
                    .setPositiveButton(if (I18n.isEnglish()) "OK" else "知道了", null)
                    .show()
                return@launch
            }
            SongResolver.putCache(song, url)
            // v4.3.3 阶段二修复：播放项必须带「实际解析音源 + 已解析直链」写回队列，
            // 否则 playAt() 会拿队列里的旧副本重新解析，界面继续显示旧音源名。
            val actual = used
            val playing = if (actual == null) song.copy(playUrl = url) else song.copy(
                sourceId = actual.id,
                sourceName = actual.displayName,
                playUrl = url
            )
            val baseQueue = MusicPlayer.state.queue.ifEmpty { listOf(song) }
            val newQueue = baseQueue.map { if (song.id.isNotBlank() && it.id == song.id) playing else it }
            val index = newQueue.indexOfFirst { playing.id.isNotBlank() && it.id == playing.id }
                .let { if (it >= 0) it else newQueue.indexOfFirst { it == playing } }
                .coerceAtLeast(0)
            MusicPlayer.setQueue(newQueue, index, autoPlay = true)
            val ok = trials.lastOrNull()?.let { "$it" }
            onStatus(
                if (I18n.isEnglish()) "Playing via ${ok ?: "auto"}"
                else "已解析并播放（${ok ?: "自动"}）"
            )
            if (trials.size > 1) onToast(trials.joinToString("\n"))
        }
    }

    private fun downloadCurrent() {
        // v4.3.5：设置页「应用设置 → 开启下载」关闭时，不再发起新的下载任务
        if (!MusicStore.downloadEnabled) {
            onToast(if (I18n.isEnglish()) "Download is off in Settings" else "已在设置中关闭下载")
            return
        }
        val song = MusicPlayer.state.song
        if (song == null) {
            onToast(if (I18n.isEnglish()) "Nothing playing" else "当前没有播放中的歌曲")
            return
        }
        if (!song.localUri.isNullOrBlank()) {
            onToast(I18n.t("dl_already_local"))
            return
        }
        // v4.3.3 第③段第三批：API 26–28 写公共 Music 目录需要存储权限；29+ 分区存储直接放行
        if (!ensureDownloadStorage()) return
        onStatus(I18n.t("dl_start"))
        scope.launch {
            // v4.3.12：resolve 是网络操作，必须切到 IO，否则主线程阻塞 ANR
            val result = withContext(Dispatchers.IO) {
                runCatching { downloadSong(song) }
            }
            result.onSuccess { id ->
                // 交给系统 DownloadManager 后台下载，通知栏显示进度，本地只留 downloadId
                val msg = I18n.t("dl_queued_saved", DOWNLOAD_SUBDIR, id)
                onStatus(msg)
                onToast(msg)
                // 停留在下载页时立刻插入新任务并启动每秒轮询
                if (homeKey == "downloads") renderDownloads()
            }.onFailure { e ->
                val reason = e.message ?: e.javaClass.simpleName
                onStatus(I18n.t("dl_failed", reason))
                onToast(I18n.t("dl_failed", reason))
            }
        }
    }

    /**
     * v4.3.3 第③段第三批：改为交给系统 DownloadManager 下载直链。
     * 系统负责断点续传 + 通知栏进度，进程被杀也不中断；本地只保留 downloadId。
     * @return DownloadManager 分配的 downloadId
     */
    private fun downloadSong(song: Song): Long {
        val url = song.playUrl?.takeIf { it.startsWith("http") }
            ?: SongResolver.cached(song)
            ?: SongResolver.resolve(song, repo.enabledSources()).url
            ?: throw IllegalStateException(
                MusicSourceErrors.last.orEmpty().ifBlank {
                    I18n.t("no_playable_url")
                }
            )
        val ext = when {
            url.contains("flac", true) -> "flac"
            url.contains("m4a", true) -> "m4a"
            url.contains("ogg", true) -> "ogg"
            else -> "mp3"
        }
        val name = safeName(song) + "." + ext
        return enqueueDownload(url, name, song.title)
    }

    /**
     * 把直链交给系统下载，落到公共 Music/DOWNLOAD_SUBDIR，
     * 并把 downloadId + 目标绝对路径登记到 MusicStore（供下载页查询进度/播放）。
     */
    private fun enqueueDownload(url: String, fileName: String, title: String): Long {
        val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: throw IllegalStateException(
                I18n.t("dl_service_unavailable")
            )
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(title.ifBlank { fileName })
            setDescription(
                I18n.t("dl_saved_desc", DOWNLOAD_SUBDIR)
            )
            // 通知栏显示下载进度，完成后保留可点击通知
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setAllowedOverMetered(true)
            setAllowedOverRoaming(true)
            addRequestHeader("User-Agent", UA)
            addRequestHeader("Accept", "*/*")
            // API 29+：系统把该相对路径落到公共 Music/ShangYin，无需存储权限；
            // API 26–28（minSdk 26）：无 RELATIVE_PATH，回退 Environment.DIRECTORY_MUSIC，需 WRITE_EXTERNAL_STORAGE
            setDestinationInExternalPublicDir(Environment.DIRECTORY_MUSIC, "$DOWNLOAD_SUBDIR/$fileName")
        }
        val id = dm.enqueue(request)
        if (id <= 0L) {
            throw IllegalStateException(
                I18n.t("dl_enqueue_failed")
            )
        }
        MusicStore.addDownloadTask(
            DownloadTask(
                id = id,
                name = fileName,
                title = title,
                url = url,
                path = publicDownloadPath(fileName)
            )
        )
        return id
    }

    /** 预期的落盘绝对路径：公共 Music/DOWNLOAD_SUBDIR/文件名 */
    private fun publicDownloadPath(fileName: String): String {
        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        return File(File(base, DOWNLOAD_SUBDIR), fileName).absolutePath
    }

    private fun mimeOf(fileName: String): String = when {
        fileName.endsWith(".flac", true) -> "audio/flac"
        fileName.endsWith(".m4a", true) -> "audio/mp4"
        fileName.endsWith(".ogg", true) -> "audio/ogg"
        else -> "audio/mpeg"
    }

    /** API 26–28 写公共 Music 目录需要存储权限；29+ 走分区存储直接放行 */
    private fun ensureDownloadStorage(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
        val granted = activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) return true
        runCatching {
            activity.requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQ_WRITE_STORAGE
            )
        }
        onToast(I18n.t("dl_need_permission"))
        return false
    }

    private fun safeName(song: Song): String {
        val base = (song.artist + " - " + song.title).trim().trim('-').trim()
        val cleaned = base.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_')
        return cleaned.ifBlank { "music_" + System.currentTimeMillis() }
    }

    // ------------------------------------------------------------------ EQ / 定时 / 倍速

    /** 预设名显示：中文用 MusicEq 内置名，英文走映射，避免同一列表混语言 */
    private fun eqPresetLabel(index: Int): String {
        val preset = MusicEq.PRESETS.getOrNull(index) ?: return ""
        if (!I18n.isEnglish()) return preset.name
        return when (index) {
            0 -> "Off"
            1 -> "Pop"
            2 -> "Rock"
            3 -> "Classical"
            4 -> "Bass boost"
            5 -> "Vocal"
            6 -> "Electronic"
            else -> preset.name
        }
    }

    /** millibel → dB 文本（如 +6.0dB / -3.5dB） */
    private fun eqLevelLabel(millibel: Int): String {
        val db = millibel / 100f
        return (if (db > 0f) "+" else "") + String.format(java.util.Locale.US, "%.1f", db) + "dB"
    }

    /** 频段标题：优先显示设备真实中心频率，未挂接时退回频段序号 */
    private fun eqBandTitle(index: Int): String {
        val hz = MusicEq.bandFreq(index)
        if (hz <= 0) return I18n.t("eq_band", index + 1)
        return if (hz >= 1000) {
            String.format(java.util.Locale.US, "%.1fkHz", hz / 1000f)
        } else {
            "${hz}Hz"
        }
    }

    /**
     * v4.3.3 第③段：EQ 对话框重做 —— 预设芯片 + 按设备 bandCount 动态生成的频段滑杆。
     * 滑杆区间取设备 bandLevelRange（各机型不同），拖动即切「自定义」并实时 setBandLevel；
     * 点预设后滑杆同步回填；无音频会话时提示「均衡器需播放后生效」。
     */
    private fun showEqDialog() {
        val zen = I18n.isEnglish()
        MusicEq.init(activity)
        val attached = MusicEq.attached
        if (!attached) {
            onToast(I18n.t("eq_need_play"))
        }

        val range = MusicEq.bandRange()
        val minMb = range[0]
        val span = (range[1] - range[0]).coerceAtLeast(1)
        val bands = MusicEq.bandCount().coerceIn(1, 16)

        val root = LinearLayout(page.root.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(2))
        }

        val chipRow = LinearLayout(page.root.context).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = ArrayList<TextView>(MusicEq.PRESETS.size)
        val sliders = ArrayList<SeekBar>(bands)
        val bandLabelViews = ArrayList<TextView>(bands)
        var syncing = false

        fun paintBand(index: Int) {
            bandLabelViews[index].text =
                eqBandTitle(index) + "  " + eqLevelLabel(MusicEq.bandLevel(index))
        }

        fun refreshBands() {
            syncing = true
            for (i in sliders.indices) {
                sliders[i].progress = (MusicEq.bandLevel(i) - minMb).coerceIn(0, span)
                bandLabelViews[i].text = eqBandTitle(i) + "  " + eqLevelLabel(MusicEq.bandLevel(i))
            }
            syncing = false
        }

        fun paintChips() {
            for (i in chips.indices) {
                val on = MusicEq.enabled && !MusicEq.manual && i == MusicEq.presetIndex
                chips[i].setTextColor(color(if (on) R.color.ui_green_link else R.color.ui_text_caption))
            }
        }

        for (i in MusicEq.PRESETS.indices) {
            val chip = pill(eqPresetLabel(i), false)
            chip.setOnClickListener {
                MusicEq.applyPreset(i)
                MusicEq.setEnabled(true)
                refreshBands()
                paintChips()
                onToast(I18n.t("eq_preset_switched", eqPresetLabel(i)))
            }
            chips.add(chip)
            chipRow.addView(chip)
        }

        if (!attached) {
            root.addView(TextView(page.root.context).apply {
                text = I18n.t("eq_no_session")
                textSize = 12f
                setTextColor(color(R.color.ui_text_caption))
                setPadding(0, dp(6), 0, 0)
            })
        }

        root.addView(
            ScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(chipRow)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        for (i in 0 until bands) {
            val label = TextView(page.root.context).apply {
                text = eqBandTitle(i)
                textSize = 12f
                setTextColor(color(R.color.ui_text_caption))
                setPadding(0, dp(5), 0, 0)
            }
            val bar = SeekBar(activity).apply {
                max = span
                progress = (MusicEq.bandLevel(i) - minMb).coerceIn(0, span)
            }
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || syncing) return
                    if (!MusicEq.enabled) MusicEq.setEnabled(true)
                    MusicEq.setBandLevel(i, progress + minMb)
                    paintBand(i)
                    paintChips()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}

                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            sliders.add(bar)
            bandLabelViews.add(label)
            root.addView(label)
            root.addView(bar)
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(
                I18n.t("eq") + " · " + MusicEq.presetName() +
                    (if (MusicEq.enabled) "" else I18n.t("eq_off_suffix"))
            )
            .setView(root)
            .setPositiveButton(I18n.t("eq_disable")) { _, _ ->
                MusicEq.setEnabled(false)
                onToast(I18n.t("eq_disabled"))
            }
            .setNegativeButton(I18n.t("close_action"), null)
            .create()
        dialog.setOnShowListener {
            refreshBands()
            paintChips()
        }
        dialog.show()
    }

    /**
     * v4.3.3 第③段第二批：定时停止对话框。
     *
     * 档位固定 15 / 30 / 45 / 60 / 120 分钟，另加「自定义分钟」与「播完当前曲目停止」；
     * 定时生效时首项为「取消定时」，标题带实时剩余倒计时（mm:ss 或「播完本曲后停止」）。
     */
    private fun showSleepDialog() {
        val active = MusicPlayer.sleepActive()
        val presets = intArrayOf(15, 30, 45, 60, 120)
        val items = ArrayList<String>()
        if (active) items.add(I18n.t("sleep_cancel"))
        presets.forEach { items.add(I18n.t("sleep_min", it)) }
        items.add(I18n.t("sleep_custom"))
        items.add(I18n.t("sleep_after_song"))

        val baseTitle = I18n.t("sleep_timer")
        val title = if (active) "$baseTitle · ${MusicPlayer.sleepCountdownLabel()}" else baseTitle
        val offset = if (active) 1 else 0

        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(items.toTypedArray()) { _, which ->
                val idx = which - offset
                if (which < offset) {
                    MusicPlayer.cancelSleepTimer()
                    onToast(I18n.t("sleep_cancelled"))
                    return@setItems
                }
                when {
                    idx < presets.size -> {
                        val minutes = presets[idx]
                        MusicPlayer.setSleepTimer(minutes)
                        onToast(
                            I18n.t("sleep_set_min", minutes)
                        )
                    }
                    idx == presets.size -> askCustomSleepMinutes()
                    else -> {
                        MusicPlayer.setSleepAfterTrack(true)
                        onToast(
                            I18n.t("sleep_set_after_song")
                        )
                    }
                }
            }
            .setNegativeButton(I18n.t("cancel_action"), null)
            .create()
        dialog.show()
        // 定时生效时标题每秒刷新剩余倒计时（mm:ss），关闭对话框即停止刷新
        if (active) {
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            val tick = object : Runnable {
                override fun run() {
                    if (!dialog.isShowing) return
                    if (!MusicPlayer.sleepActive()) {
                        dialog.setTitle(baseTitle)
                        return
                    }
                    dialog.setTitle("$baseTitle · ${MusicPlayer.sleepCountdownLabel()}")
                    handler.postDelayed(this, 1000L)
                }
            }
            handler.postDelayed(tick, 1000L)
            dialog.setOnDismissListener { handler.removeCallbacks(tick) }
        }
    }

    /** v4.3.3 第③段第二批：自定义定时分钟数输入（1-600，默认取上次设定值） */
    private fun askCustomSleepMinutes() {
        val density = activity.resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = I18n.t("sleep_custom_hint")
            val preset = MusicPlayer.sleepTotal().let { if (it > 0) it else 45 }
            setText(preset.toString())
            setSelection(text.length)
            setSingleLine(true)
        }
        val wrap = FrameLayout(page.root.context).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("sleep_custom_title"))
            .setView(wrap)
            .setPositiveButton(I18n.t("start_action")) { _, _ ->
                val minutes = input.text.toString().trim().toIntOrNull()
                if (minutes == null || minutes <= 0) {
                    onToast(I18n.t("sleep_custom_invalid"))
                } else {
                    val fixed = minutes.coerceIn(1, 600)
                    MusicPlayer.setSleepTimer(fixed)
                    onToast(
                        I18n.t("sleep_set_min", fixed)
                    )
                }
            }
            .setNegativeButton(I18n.t("cancel_action"), null)
            .show()
        runCatching {
            input.requestFocus()
            val imm = activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as? InputMethodManager
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** v4.3.3 第③段第二批：倍速对话框扩展到 7 档（0.5x - 3.0x），标题显示当前值 */
    private fun showSpeedDialog() {
        val values = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)
        val labels = values.map {
            when (it) {
                0.5f -> "0.5x"
                0.75f -> "0.75x"
                1.0f -> "1.0x"
                1.25f -> "1.25x"
                1.5f -> "1.5x"
                2.0f -> "2.0x"
                else -> "3.0x"
            }
        }.toTypedArray()
        val current = speedText()
        val checked = values.indexOfFirst { kotlin.math.abs(it - MusicPlayer.speed) < 0.001f }
            .coerceAtLeast(2)
        val title = I18n.t("speed") + " · " + I18n.t("speed_now", current)
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                MusicPlayer.speed = values[which]
                MusicStore.speed = values[which]
                refreshActionLabels()
                onToast(
                    I18n.t("speed_set", labels[which])
                )
                dialog.dismiss()
            }
            .setNegativeButton(I18n.t("cancel_action"), null)
            .show()
    }

    // ------------------------------------------------------------------ 沉浸式歌词页

    /**
     * 沉浸式歌词页（照 AlgerMusicPlayer 单曲页皮肤还原）：
     * 纯黑底 + 顶栏（左返回圆钮 / 居中双行标题 / 右侧收藏胶囊与桌面歌词圆钮）
     * + 胶囊页签（播放 / 歌词，当前「歌词」高亮深绿）+ 居中大字滚动歌词 + 底部播放控制条。
     * 进入时收起播放卡、功能行与底部导航，做到整屏沉浸。
     */
    private fun buildLyricPage() {
        val host = page.flLyricHost
        host.removeAllViews()
        host.setBackgroundColor(color(R.color.alg_bg))

        // v4.3.15 沉浸背景第 0 层：歌词界面自定义的「本地图片」作为整屏背景图，
        // 铺满全屏（CENTER_CROP）。未设置本地图片时该层隐藏，由下面的封面模糊层兜底。
        val userBg = ImageView(page.root.context)
        userBg.scaleType = ImageView.ScaleType.CENTER_CROP
        userBg.alpha = 1f
        userBg.visibility = View.GONE
        userBg.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        host.addView(userBg)
        lyricUserBgView = userBg
        lyricUserBgUri = ""

        // 沉浸背景第一层：当前曲目封面铺满整屏并做模糊处理（与歌词页共用 CoverLoader 缓存，
        // 不新增任何网络请求）；封面缺失时该层留空，退化为纯黑底。
        val bgView = ImageView(page.root.context)
        bgView.scaleType = ImageView.ScaleType.CENTER_CROP
        bgView.alpha = 0.55f
        bgView.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        host.addView(bgView)
        lyricBgView = bgView

        // 沉浸背景第二层：自上而下的暗色遮罩，保证任意封面下歌词文字对比度都够
        val scrim = View(activity)
        scrim.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xB3000000.toInt(), 0xF0000000.toInt())
        )
        scrim.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        host.addView(scrim)
        lyricScrimView = scrim

        val root = LinearLayout(page.root.context)
        root.tag = "lyric_root"
        root.orientation = LinearLayout.VERTICAL
        // 内容层透明，透出下层的模糊封面与暗色遮罩
        root.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        root.setPadding(dp(10), dp(8), dp(10), dp(18))
        root.layoutParams = android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        // v4.3.8 给 root 加全局布局监听：每次 layout 都尝试重排（自己判断要不要动）
        root.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (!lyricVisible) return
                val isLand = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                root.post { relayoutLyricForLandscape(isLand) }
            }
        })

        // v4.3.5 只移除胶囊页签（播放/歌词），顶栏完整保留
        // ---------------------------------------------------------- 顶栏
        val top = LinearLayout(page.root.context)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        // v4.3.19：点空白时整条顶栏在原位置消失 / 出现，靠 tag 定位
        top.tag = "lyric_topbar"

        // 左：返回圆钮（白箭头）
        val back = ImageView(page.root.context)
        back.setImageResource(R.drawable.ic_back)
        back.setColorFilter(color(R.color.alg_text))
        back.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_alg_ripple)
        back.setPadding(dp(8), dp(8), dp(8), dp(8))
        back.contentDescription = I18n.t("lyric_back")
        back.layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
        safeClick("lyric_back", back) { exitLyricPage() }
        top.addView(back)

        // 中：标题 + 副标题（歌手 · 音源）
        val center = LinearLayout(page.root.context)
        center.orientation = LinearLayout.VERTICAL
        center.gravity = Gravity.CENTER
        center.setPadding(dp(6), 0, dp(6), 0)
        center.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

        val title = TextView(page.root.context)
        title.text = ""
        title.textSize = 15f
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.END
        title.setTextColor(color(R.color.alg_text))
        title.gravity = Gravity.CENTER
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        title.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        center.addView(title)
        lyricTitleView = title

        val sub = TextView(page.root.context)
        sub.text = ""
        sub.textSize = 10f
        sub.maxLines = 1
        sub.ellipsize = TextUtils.TruncateAt.END
        sub.setTextColor(color(R.color.alg_text_dim))
        sub.gravity = Gravity.CENTER
        sub.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        center.addView(sub)
        lyricSubView = sub

        top.addView(center)

        // 右：横屏旋转圆钮 + 收藏胶囊 + 桌面歌词圆钮
        val rotate = ImageView(page.root.context)
        rotate.setImageResource(R.drawable.ic_rotate_landscape)
        rotate.setColorFilter(color(R.color.alg_text))
        rotate.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_alg_top_circle)
        rotate.setPadding(dp(7), dp(7), dp(7), dp(7))
        rotate.contentDescription = "横屏"
        rotate.layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
            marginEnd = dp(8)
        }
        safeClick("lyric_rotate", rotate) { toggleLandscape() }
        top.addView(rotate)

        val fav = TextView(page.root.context)
        fav.text = "☆"
        fav.textSize = 12f
        fav.gravity = Gravity.CENTER
        fav.setPadding(dp(11), dp(4), dp(11), dp(4))
        fav.setTextColor(color(R.color.alg_text_dim))
        fav.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_alg_pill_off)
        fav.contentDescription = I18n.t("lyric_fav_desc")
        fav.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        safeClick("lyric_fav", fav) { toggleFavOfCurrent() }
        top.addView(fav)
        lyricFavView = fav

        val desk = TextView(page.root.context)
        desk.text = "词"
        desk.textSize = 14f
        desk.setTypeface(desk.typeface, android.graphics.Typeface.BOLD)
        desk.gravity = Gravity.CENTER
        desk.setTextColor(color(R.color.alg_text))
        desk.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_alg_top_circle)
        desk.contentDescription = deskLabel()
        desk.layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
            marginStart = dp(8)
        }
        safeClick("lyric_desk", desk) { toggleDeskLyric() }
        top.addView(desk)

        root.addView(top)

        // ---------------------------------------------------------- 大图封面
        // 沉浸页视觉主体：当前曲目大图封面（圆角 + 播放页同款底板），点击可回到播放页
        val cover = ImageView(page.root.context)
        cover.scaleType = ImageView.ScaleType.CENTER_CROP
        cover.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_player_cover)
        cover.clipToOutline = true
        cover.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, dp(22).toFloat())
            }
        }
        cover.layoutParams = LinearLayout.LayoutParams(dp(150), dp(150)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(10)
        }
        safeClick("lyric_cover", cover) { exitLyricPage() }
        // v4.3.21：竖屏不再展示大图封面（用户要求移除），封面仅横屏使用；
        // 横屏由 relayoutLyricForLandscape(true) 挂载，这里只创建实例不加入布局。
        cover.visibility = View.GONE
        lyricCoverView = cover

        // ---------------------------------------------------------- 歌词主体
        val lv = LyricsView(activity)
        lv.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
        // 当前行亮绿、其它行白、远端行淡灰（Alger 深色皮肤）
        lv.setColors(
            color(R.color.alg_green_bright),
            color(R.color.alg_text),
            color(R.color.alg_text_faint)
        )
        lv.setEmptyHint(I18n.t("lyric_empty"))
        // v4.3.14：应用「歌词界面自定义」样式（竖屏 / 横屏各一套）
        lv.setLyricStyle(MusicStore.lyricStyle(effectiveLyricLandscape()))
        lv.onSeekTo = { ms -> runCatching { MusicPlayer.seekTo(ms.toInt()) } }
        // v4.3.17：点歌词里的空白处也能隐藏 / 恢复系统栏
        lv.onBlankTap = { runCatching { toggleLyricBars() } }
        root.addView(lv)
        lyricView = lv

        // ---------------------------------------------------------- 底部播控（纯图标三键 + 爱心，按参考图无圆底）
        val ctrl = LinearLayout(page.root.context)
        ctrl.orientation = LinearLayout.HORIZONTAL
        ctrl.gravity = Gravity.CENTER
        ctrl.tag = "lyric_ctrl"
        ctrl.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) }

        // 上一首
        val prev = ImageView(page.root.context)
        prev.setImageResource(R.drawable.ic_skip_prev_v2)
        prev.setColorFilter(color(R.color.alg_text))
        prev.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_alg_ripple)
        prev.setPadding(dp(13), dp(13), dp(13), dp(13))
        prev.contentDescription = I18n.t("prev")
        prev.layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        safeClick("lyric_prev", prev) { runCatching { MusicPlayer.prev() } }
        ctrl.addView(prev)

        // 播放/暂停：无圆底、无光环，纯白色图标；未播放=实心三角，播放中=双竖线
        val playWrap = android.widget.FrameLayout(page.root.context)
        playWrap.isClickable = true
        playWrap.layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply {
            marginStart = dp(6); marginEnd = dp(6)
        }

        val playBox = android.widget.FrameLayout(page.root.context)
        playBox.layoutParams = android.widget.FrameLayout.LayoutParams(dp(56), dp(56)).apply {
            gravity = Gravity.CENTER
        }
        playWrap.addView(playBox)

        val ring = ImageView(page.root.context)
        ring.visibility = View.GONE

        val play = ImageView(page.root.context)
        play.setImageResource(
            if (MusicPlayer.state.playing) R.drawable.ic_pause_v2 else R.drawable.ic_play_v2
        )
        play.setColorFilter(color(R.color.alg_text))
        play.contentDescription = I18n.t("play")
        play.layoutParams = android.widget.FrameLayout.LayoutParams(dp(30), dp(30)).apply { gravity = Gravity.CENTER }
        playBox.addView(play)
        safeClick("lyric_play", playWrap) { runCatching { MusicPlayer.toggle() } }
        ctrl.addView(playWrap)
        lyricPlayView = play
        lyricPlayBox = playBox
        lyricPlayRing = ring

        // 下一首
        val next = ImageView(page.root.context)
        next.setImageResource(R.drawable.ic_skip_next_v2)
        next.setColorFilter(color(R.color.alg_text))
        next.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_alg_ripple)
        next.setPadding(dp(13), dp(13), dp(13), dp(13))
        next.contentDescription = I18n.t("next")
        next.layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        safeClick("lyric_next", next) { runCatching { MusicPlayer.next() } }
        ctrl.addView(next)

        // 爱心收藏：仅横屏显示，与三键同一排、同尺寸同基线，不会错位
        val favBtn = ImageView(page.root.context)
        favBtn.setImageResource(R.drawable.ic_heart_outline)
        favBtn.setColorFilter(color(R.color.alg_text))
        favBtn.background = ContextCompat.getDrawable(page.root.context, R.drawable.bg_alg_ripple)
        favBtn.setPadding(dp(13), dp(13), dp(13), dp(13))
        favBtn.contentDescription = I18n.t("favorites")
        favBtn.layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply {
            marginStart = dp(6)
            marginEnd = dp(6)
        }
        favBtn.visibility = View.GONE
        safeClick("lyric_fav", favBtn) { runCatching { toggleFavOfCurrent() } }
        ctrl.addView(favBtn)
        lyricFavBtn = favBtn
        lyricCtrlBar = ctrl
        // 首次渲染先对齐当前歌曲的收藏态
        runCatching { refreshLyricFavBtn() }

        // 初始化播放状态动画
        if (MusicPlayer.state.playing) startLyricPlayAnim() else stopLyricPlayAnim()

        root.addView(ctrl)

        // v4.3.17：点击歌词页其它空白区域（顶栏外、封面两侧、控制栏上下）切换系统栏显隐
        root.isClickable = true
        root.setOnClickListener { runCatching { toggleLyricBars() } }
        root.tag = "lyric_root"

        host.addView(root)
        // 页面重建后按当前系统栏状态重新让出安全区，竖屏横屏都走这里
        runCatching { installLyricInsetsListener(root) }
        root.post { runCatching { syncLyricBarsPadding() } }
        // 页面每次重建都是新的 bgView / lyricCoverView 实例，必须清掉旧 key 才能重新灌入
        // 封面与模糊背景，否则同一首歌二次进入会命中 key 短路导致背景空白。
        lyricCoverKey = null
        updateLyricCover()
        lyricRaw?.let { lv.setLyric(it.first, it.second) }
        refreshFavMark()
    }

    fun enterLyricPage() {
        lyricVisible = true
        // v4.3.5 记录来源：播放页正在显示 => 退出时应回到播放页
        lyricFromPlayer = playerPage?.isShowing == true
        LogBus.info("进入沉浸歌词页（来源：播放页=$lyricFromPlayer）")
        // 歌词页挂在音乐页容器内，播放页是整页覆盖层，进入歌词前必须先收起播放页
        exitPlayerPage()
        // v4.3.5 不调 toggleMini()——toggleMini 里的 if(lyricVisible) exitLyricPage() 会把刚设置的 lyricVisible=true 立刻清掉！
        page.rvSongs.visibility = View.GONE
        page.svTabsRow.visibility = View.GONE
        page.tvMusicStatus.visibility = View.GONE
        // v4.3.12：进入歌词页时隐藏清空历史/新建歌单按钮（否则会残留在左上角）
        page.btnClearHistory.visibility = View.GONE
        page.btnNewPlaylist.visibility = View.GONE
        page.btnImportPlaylist.visibility = View.GONE
        // 沉浸：顶栏（v4.3.3 统一 include 的 view_topbar）整体收起
        page.rowSearch.root.visibility = View.GONE
        // v4.3.13：歌单详情标题栏（返回/歌单名/共N首/更多）也要收起，否则会残留在歌词页顶部
        page.rowPlaylistHeader.visibility = View.GONE
        // 沉浸：歌词页全屏显示时收起底部播放卡、功能行与底部导航，避免与歌词区争屏
        page.rowPlayer.visibility = View.GONE
        page.svPlayerActions.visibility = View.GONE
        hostBottomNav()?.visibility = View.GONE
        page.flLyricHost.visibility = View.VISIBLE
        // v4.3.16：进入歌词页隐藏状态栏，让本地图片背景整屏铺满（横竖屏一致）
        applyLyricImmersive(true)
        val song = MusicPlayer.state.song
        lyricTitleView?.text = song?.title ?: I18n.t("now_playing")
        lyricSubView?.text = if (song == null) {
            I18n.t("tap_to_play")
        } else if (song.artist.isBlank()) {
            song.sourceName
        } else {
            "${song.artist} · ${song.sourceName}"
        }
        lyricPlayView?.setImageResource(
            if (MusicPlayer.state.playing) R.drawable.ic_pause_v2 else R.drawable.ic_play_v2
        )
        refreshFavMark()
        updateLyricCover()
        if (song != null && lyricRaw == null) loadLyric(song)
        lyricView?.setPlaying(MusicPlayer.state.playing)
        lyricView?.updatePosition(MusicPlayer.state.positionMs.toLong())
        // v4.3.14：每次进入歌词页都按当前方向重新应用自定义样式
        refreshLyricStyle()
    }

    /**
     * v4.3.14：当前歌词页应使用的方向（竖屏样式 / 横屏样式）。
     * 优先看歌词页横屏按钮标记，其次看系统当前方向，保证自动旋转时也能取到对应配色。
     */
    private fun effectiveLyricLandscape(): Boolean {
        if (landscapeMode) return true
        val ori = runCatching { activity.resources.configuration.orientation }.getOrNull()
        return ori == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    }

    /**
     * v4.3.14：「歌词界面自定义」设置变更后立即刷新歌词样式
     * （歌词颜色 / 颜色渐变 / 本地图片背景，按竖屏与横屏分别生效）。
     */
    fun refreshLyricStyle() {
        val lv = lyricView
        if (lv != null) {
            runCatching { lv.setLyricStyle(MusicStore.lyricStyle(effectiveLyricLandscape())) }
        }
        // v4.3.15：本地图片按当前屏幕方向整屏铺满（竖屏 / 横屏各一套）
        applyLyricBackground()
    }

    /**
     * v4.3.15：把「歌词界面自定义 - 本地图片」作为整屏背景图铺满全屏。
     * 竖屏取竖屏那套、横屏取横屏那套；未设置时隐藏该层，回落到封面模糊背景。
     */
    private fun applyLyricBackground() {
        val iv = lyricUserBgView ?: return
        val style = runCatching { MusicStore.lyricStyle(effectiveLyricLandscape()) }
            .getOrDefault(MusicStore.LyricStyle())
        val uri = style.imageUri
        // v4.3.15：整屏背景层有三种状态——本地图片 > 背景渐变 > 封面模糊背景。
        // 用统一的 key 做幂等判断，图片与渐变都按「方向各自一套配置」渲染。
        val key = when {
            uri.isNotBlank() -> "img:" + uri
            style.bgGradOn -> "grad:" + style.bgGradStart + "-" + style.bgGradEnd
            else -> ""
        }
        if (key == lyricUserBgUri) {
            val settled = if (key.isBlank()) {
                iv.visibility != View.VISIBLE
            } else {
                iv.visibility == View.VISIBLE && (iv.drawable != null || iv.background != null)
            }
            if (settled) return
        }
        lyricUserBgUri = key
        if (key.isBlank()) {
            iv.setImageDrawable(null)
            iv.background = null
            iv.visibility = View.GONE
            lyricBgView?.visibility = View.VISIBLE
            // 交回封面模糊背景：清 key 触发重新灌图
            lyricCoverKey = null
            updateLyricCover()
            return
        }
        if (uri.isBlank()) {
            // 背景渐变色：与本地图片一样整屏铺满，GradientDrawable 直接作为整页背景
            val start = if (style.bgGradStart != 0) style.bgGradStart else 0xFF243B55.toInt()
            val end = if (style.bgGradEnd != 0) style.bgGradEnd else 0xFF0B0F1A.toInt()
            iv.setImageDrawable(null)
            iv.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(start, end)
            )
            iv.visibility = View.VISIBLE
            lyricBgView?.visibility = View.GONE
            // 遮罩按渐变亮度自适应：浅色渐变用极淡遮罩，深色渐变保留压暗以突出歌词
            val light = bgLuminance(start) + bgLuminance(end) > 1.1f
            lyricScrimView?.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                if (light) intArrayOf(0x00000000, 0x33000000)
                else intArrayOf(0x40000000, 0xB0000000.toInt())
            )
            return
        }
        val bmp = decodeUserBg(uri)
        if (bmp == null) {
            iv.setImageDrawable(null)
            iv.background = null
            iv.visibility = View.GONE
            lyricBgView?.visibility = View.VISIBLE
            return
        }
        iv.background = null
        iv.setImageBitmap(bmp)
        iv.visibility = View.VISIBLE
        // 有本地背景图时隐藏封面模糊层；遮罩调淡，既让图片可见又不影响歌词可读
        lyricBgView?.visibility = View.GONE
        lyricScrimView?.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x59000000, 0xC0000000.toInt())
        )
    }

    /** 相对亮度（0~1），用于按背景渐变深浅自适应遮罩浓度 */
    private fun bgLuminance(c: Int): Float =
        (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)) / 255f

    /** 解码整屏背景图：按最大边采样，避免大图 OOM */
    private fun decodeUserBg(uriText: String): Bitmap? = runCatching {
        val uri = Uri.parse(uriText)
        val cr = activity.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        val target = 2048
        while (longest > 0 && longest / sample > target) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }.getOrNull()

    private fun exitLyricPage() {
        if (!lyricVisible) return
        lyricVisible = false
        // v4.3.16：退出歌词页恢复系统状态栏
        applyLyricImmersive(false)
        stopLyricPlayAnim()
        // v4.3.8 退出歌词页时恢复竖屏
        if (landscapeMode) {
            runCatching {
                activity.requestedOrientation =
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            landscapeMode = false
        }
        LogBus.info("退出沉浸歌词页（返回播放页=$lyricFromPlayer）")
        page.flLyricHost.visibility = View.GONE
        // v4.3.5 无论回哪都先恢复列表页组件与底部导航（enterLyricPage 全 GONE 了）
        page.rvSongs.visibility = View.VISIBLE
        page.svTabsRow.visibility = View.VISIBLE
        page.tvMusicStatus.visibility = View.VISIBLE
        page.rowSearch.root.visibility = View.VISIBLE
        // v4.3.12：恢复清空历史/新建歌单按钮的显示状态（按当前 tab）
        syncClearHistoryButton(homeKey)
        syncPlaylistChrome(homeKey)
        page.rowPlayer.visibility = if (miniMode) View.GONE else View.VISIBLE
        page.svPlayerActions.visibility = if (miniMode) View.GONE else View.VISIBLE
        hostBottomNav()?.visibility = View.VISIBLE
        // 歌词页是整屏沉浸：退出时恢复迷你条播放状态
        if (miniMode && !MusicPlayer.state.playing) {
            runCatching { b.globalMiniBar.root.visibility = View.VISIBLE }
        }
        // v4.3.7 首页 tab 正在切换中 → 不重新显示 playerPage
        if (lyricFromPlayer && isMusicTab) {
            playerPage?.show()
            lyricFromPlayer = false
        }
    }

    // v4.3.20：播放按钮改为纯静态图标，去掉呼吸脉冲与外圈光环，保证显隐切换时图标永远在原位置、原尺寸
    private fun startLyricPlayAnim() {
        lyricPlayBox?.clearAnimation()
        lyricPlayRing?.clearAnimation()
        lyricPlayRing?.visibility = View.GONE
    }

    private fun stopLyricPlayAnim() {
        lyricPlayBox?.clearAnimation()
        lyricPlayRing?.clearAnimation()
        lyricPlayRing?.visibility = View.GONE
    }

    // v4.3.16：歌词页沉浸式——隐藏系统状态栏，本地图片背景可整屏铺满到屏幕顶部
    // 横屏与竖屏统一走同一套逻辑，退出时恢复进入前的状态栏颜色
    private var lyricPrevStatusBarColor: Int = Int.MIN_VALUE
    private var lyricPrevNavBarColor: Int = Int.MIN_VALUE

    // v4.3.17：歌词页内系统栏是否可见，进入时默认可见（透明悬浮），点空白处可隐藏 / 恢复
    private var lyricBarsVisible: Boolean = true
    // v4.3.19：进入歌词页即沉浸（系统栏常隐），点空白只切换顶栏显隐，且顶栏位置固定不位移
    private var lyricTopBarVisible: Boolean = true
    // v4.3.18：空白点击可能同时由歌词区与根布局触发，用时间戳去抖，避免一次点击切两次
    private var lyricLastToggleAt: Long = 0L

    private fun applyLyricImmersive(enable: Boolean) {
        val win = runCatching { activity.window }.getOrNull() ?: return
        val decor = win.decorView
        runCatching {
            if (enable) {
                if (lyricPrevStatusBarColor == Int.MIN_VALUE) lyricPrevStatusBarColor = win.statusBarColor
                if (lyricPrevNavBarColor == Int.MIN_VALUE) lyricPrevNavBarColor = win.navigationBarColor
                // v4.3.19：进入即沉浸，系统栏默认隐藏，顶栏按固定位置显示
                lyricBarsVisible = false
                lyricTopBarVisible = true
                applyLyricBarsState()
                applyLyricTopBarState()
            } else {
                // v4.3.18：退出歌词页时把系统栏让位权交回系统，其它页面保持原有安全区布局
                win.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(win, true)
                setSystemUiVisibilityCompat(decor, View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
                if (lyricPrevStatusBarColor != Int.MIN_VALUE) {
                    win.statusBarColor = lyricPrevStatusBarColor
                    lyricPrevStatusBarColor = Int.MIN_VALUE
                }
                if (lyricPrevNavBarColor != Int.MIN_VALUE) {
                    win.navigationBarColor = lyricPrevNavBarColor
                    lyricPrevNavBarColor = Int.MIN_VALUE
                }
                lyricBarsVisible = true
                lyricTopBarVisible = true
                applyLyricTopBarState()
                syncLyricBarsPadding()
            }
            decor.requestApplyInsets()
        }.onFailure { LogBus.error("沉浸式状态栏切换失败：${it.message}") }
    }

    @Suppress("DEPRECATION")
    private fun setSystemUiVisibilityCompat(decor: View, visibility: Int) {
        decor.systemUiVisibility = visibility
    }

    /** v4.3.19：点歌词页空白区域切换顶栏显隐；系统栏保持沉浸，顶栏位置固定（用 INVISIBLE 保留占位） */
    private fun toggleLyricBars() {
        if (!lyricVisible) return
        // v4.3.18：歌词区点击与根布局点击可能同时到达，300ms 内只响应一次
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lyricLastToggleAt < 300L) return
        lyricLastToggleAt = now
        lyricTopBarVisible = !lyricTopBarVisible
        LogBus.info("歌词页顶栏 visible=$lyricTopBarVisible")
        applyLyricTopBarState()
    }

    /** 顶栏显隐：INVISIBLE 保留布局高度，元素在原位置消失 / 在原位置出现，不产生位移 */
    private fun applyLyricTopBarState() {
        val root = page.flLyricHost?.findViewWithTag<LinearLayout>("lyric_root") ?: return
        val bar = root.findViewWithTag<View>("lyric_topbar") ?: return
        bar.visibility = if (lyricTopBarVisible) View.VISIBLE else View.INVISIBLE
        // v4.3.20：底部播控栏（含横屏爱心键）跟顶栏同一开关一起显隐；INVISIBLE 保留原占位，位置不漂移
        root.findViewWithTag<View>("lyric_ctrl")?.visibility =
            if (lyricTopBarVisible) View.VISIBLE else View.INVISIBLE
        android.util.Log.w("LYRIC_TOPBAR", "visible=" + lyricTopBarVisible)
    }

    /** 按当前状态设置窗口标记：可见 = 透明悬浮可见，不可见 = 整屏沉浸 */
    private fun applyLyricBarsState() {
        val win = runCatching { activity.window }.getOrNull() ?: return
        val decor = win.decorView
        runCatching {
            // v4.3.18：内容自行延伸到系统栏下方，insets 交给 lyric_root 的监听器分配
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(win, false)
            val controller = androidx.core.view.WindowInsetsControllerCompat(win, decor)
            val sysBars = androidx.core.view.WindowInsetsCompat.Type.systemBars()
            if (lyricBarsVisible) {
                win.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
                controller.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
                controller.show(sysBars)
            } else {
                win.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
                controller.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(sysBars)
            }
            // 歌词页底色偏暗，系统栏图标统一用浅色，避免隐藏后半透明看不清
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
            win.statusBarColor = android.graphics.Color.TRANSPARENT
            win.navigationBarColor = android.graphics.Color.TRANSPARENT
            decor.requestApplyInsets()
        }.onFailure { LogBus.error("歌词页系统栏切换失败：${it.message}") }
    }

    /** 系统栏可见时给歌词页上下让出安全区；隐藏时内容贴边，背景图整屏铺满 */
    private fun syncLyricBarsPadding() {
        val root = page.flLyricHost?.findViewWithTag<LinearLayout>("lyric_root") ?: return
        val insets = runCatching {
            androidx.core.view.ViewCompat.getRootWindowInsets(root)
        }.getOrNull()
        if (!applyLyricBarsPadding(root, insets)) {
            root.requestApplyInsets()
        }
    }

    /** v4.3.19：歌词页恒定沉浸，上下内边距固定不使用 insets.top/bottom，保证顶栏不随系统栏显隐上下跳动 */
    private fun applyLyricBarsPadding(
        root: LinearLayout,
        insets: androidx.core.view.WindowInsetsCompat?
    ): Boolean {
        val sys = insets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            ?: return false
        root.setPadding(
            dp(10) + sys.left,
            dp(8),
            dp(10) + sys.right,
            dp(18)
        )
        return true
    }

    /** v4.3.18：系统栏显隐、旋转都会回调这里，顶栏自动让位，不再依赖手动 post */
    private fun installLyricInsetsListener(root: LinearLayout) {
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            applyLyricBarsPadding(root, insets)
            insets
        }
        root.requestApplyInsets()
    }

    // v4.3.8 歌词页横屏切换：Activity 级旋转（requestedOrientation 触发 configChanges）
    // 旋转完成后 MainActivity.onConfigurationChanged 会回调进来重排布局
    private fun toggleLandscape() {
        landscapeMode = !landscapeMode
        val ori = if (landscapeMode)
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        else
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        try {
            activity.requestedOrientation = ori
        } catch (t: Throwable) {
            LogBus.error("设置 orientation 失败：${t.message}")
        }
        // v4.3.14：横竖版切换后立即换成对应方向的歌词样式
        refreshLyricStyle()
    }

    // v4.3.8 MainActivity.onConfigurationChanged 透传过来的回调
    // 这个时机 View 已完成新方向的 layout，是重排歌词封面的最佳时机
    fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        if (!lyricVisible) return
        val isLandNow = newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        LogBus.info("onConfigurationChanged isLand=$isLandNow landscapeMode=$landscapeMode")
        // 如果用户之前点了横屏按钮（landscapeMode=true），或当前确实是横屏，都重排
        relayoutLyricForLandscape(isLandNow)
        // v4.3.17：横竖屏旋转后系统会重置窗口标记，按当前显示状态重新应用，并恢复安全区
        applyLyricBarsState()
        page.flLyricHost?.post { runCatching { syncLyricBarsPadding() } }
        // v4.3.14：方向真正切换完成后按新方向重新应用歌词样式
        refreshLyricStyle()
    }

    // 横屏重排：封面在左，歌词在右；竖屏恢复封面在上
    private fun relayoutLyricForLandscape(isLand: Boolean) {
        val host = page.flLyricHost ?: return
        if (host.childCount == 0) return
        val root = host.findViewWithTag<LinearLayout>("lyric_root") ?: return
        val cover = lyricCoverView ?: return
        val lv = lyricView ?: return

        // 用 tag 找 mid（比 getChildAt 更稳，不受其他 view 插入影响）
        val mid = root.findViewWithTag<LinearLayout>("lyric_mid")
        val alreadyLandWrapped = mid != null && mid.orientation == LinearLayout.HORIZONTAL

        LogBus.info("relayoutLyricForLandscape isLand=$isLand alreadyLandWrapped=$alreadyLandWrapped rootChildren=${root.childCount}")

        if (isLand && !alreadyLandWrapped) {
            // 横屏：包装成 HORIZONTAL 中间容器
            val newMid = LinearLayout(page.root.context).apply {
                tag = "lyric_mid"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            root.removeView(cover)
            root.removeView(lv)
            cover.visibility = View.VISIBLE
            cover.layoutParams = LinearLayout.LayoutParams(dp(170), dp(170)).apply { marginStart = dp(24) }
            lv.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.5f).apply {
                marginStart = dp(24); marginEnd = dp(12)
            }
            newMid.addView(cover)
            newMid.addView(lv)
            // 插到顶栏之后（index=1），如果已有 mid 先移除
            root.findViewWithTag<LinearLayout>("lyric_mid")?.let { root.removeView(it) }
            root.addView(newMid, 1)
            // v4.3.20：横屏播控整排靠右下角，右侧爱心收藏键同排出现
            applyLyricCtrlLayout(true)
            root.requestLayout()
        } else if (!isLand && alreadyLandWrapped) {
            // 竖屏恢复：拆掉中间容器，插回到顶栏之后、ctrl 之前
            root.removeView(mid)
            mid.removeView(cover)
            mid.removeView(lv)
            // v4.3.21：竖屏移除大图封面，歌词从顶栏下直接铺满
            cover.visibility = View.GONE
            lv.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            // 顶栏 index=0，ctrl 在最后；把 lv 插到 index=1，不再插入封面
            root.addView(lv, 1)
            // v4.3.20：竖屏播控恢复居中，爱心收藏键隐藏
            applyLyricCtrlLayout(false)
            root.requestLayout()
        }
    }

    /**
     * v4.3.20：播控栏定位。横屏整排贴右下角并显示爱心键；竖屏恢复居中并隐藏爱心键。
     * 只调整对齐与边距、复用同一批按钮视图，不重建也不改按钮尺寸，
     * 因此横竖屏来回切换、以及显隐切换都不会让按钮错位或位移。
     */
    private fun applyLyricCtrlLayout(landscape: Boolean) {
        val bar = lyricCtrlBar ?: return
        bar.gravity = if (landscape) Gravity.END else Gravity.CENTER
        (bar.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (landscape) {
                lp.topMargin = 0
                lp.bottomMargin = dp(18)
                lp.rightMargin = dp(24)
                lp.leftMargin = 0
            } else {
                lp.topMargin = dp(16)
                lp.bottomMargin = 0
                lp.rightMargin = 0
                lp.leftMargin = 0
            }
            bar.layoutParams = lp
        }
        lyricFavBtn?.visibility = if (landscape) View.VISIBLE else View.GONE
        // 显隐由顶栏开关统一管理，重排后按当前状态重放，避免横竖屏切换把隐藏态冲掉
        bar.visibility = if (lyricTopBarVisible) View.VISIBLE else View.INVISIBLE
        bar.requestLayout()
    }

    /** 底部导航属于 Activity 级容器，不在音乐页 binding 内，统一定位一次 */
    private fun hostBottomNav(): View? =
        runCatching { activity.findViewById<View>(R.id.bottomNav) }.getOrNull()

    /**
     * 歌词页大图封面与全屏模糊背景同源刷新。
     * 封面地址复用现有 coverOf(song) + CoverLoader 缓存，同一首歌只加载一次，不新增网络请求。
     */
    private fun updateLyricCover() {
        val cover = lyricCoverView ?: return
        val song = MusicPlayer.state.song
        val url = runCatching { song?.let { coverOf(it) } }.getOrNull()
        val key = (song?.id ?: "") + "|" + (url ?: "")
        if (key == lyricCoverKey) return
        lyricCoverKey = key
        cover.contentDescription = song?.title ?: ""
        CoverLoader.load(activity, url, cover, R.drawable.ic_music)
        // v4.3.15：已启用整屏本地背景图时，不再改动背景层与遮罩（只更新大图封面）
        if (lyricUserBgView?.visibility == View.VISIBLE) return
        val bg = lyricBgView ?: return
        bg.setImageDrawable(null)
        if (url.isNullOrBlank()) {
            // 内置音源没有封面地址（coverOf 取 extra.pic/img）：此时用深绿→黑渐变兜底，
            // 同时把暗色遮罩调淡，避免整页纯黑没有任何视觉层次；不涉及任何网络请求。
            bg.alpha = 1f
            bg.setImageDrawable(
                GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(0xFF2E7A54.toInt(), 0xFF16232B.toInt(), 0xFF05070A.toInt())
                )
            )
            lyricScrimView?.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x4D000000, 0xD9000000.toInt())
            )
            return
        }
        bg.alpha = 0.55f
        lyricScrimView?.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xB3000000.toInt(), 0xF0000000.toInt())
        )
        CoverLoader.load(activity, url, bg, R.drawable.ic_music) { bmp ->
            if (bmp != null) runCatching { blurCoverInto(bg, bmp) }
        }
    }

    /**
     * 把封面渲染成模糊背景：API 31+ 直接用 RenderEffect 做真实高斯模糊；
     * 低版本退化为「强降采样再放大」的柔和模糊。两条路径都只用内存里已有的 bitmap。
     */
    private fun blurCoverInto(iv: ImageView, src: Bitmap) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val ok = runCatching {
                // 轻微放大盖住模糊后的边缘，避免四周出现亮边
                iv.scaleX = 1.12f
                iv.scaleY = 1.12f
                iv.setRenderEffect(RenderEffect.createBlurEffect(20f, 20f, Shader.TileMode.CLAMP))
            }.isSuccess
            if (ok) return
        }
        val w = (src.width / 12).coerceAtLeast(1)
        val h = (src.height / 12).coerceAtLeast(1)
        val small = runCatching { Bitmap.createScaledBitmap(src, w, h, true) }.getOrNull() ?: return
        val big = runCatching {
            Bitmap.createScaledBitmap(small, src.width.coerceAtLeast(1), src.height.coerceAtLeast(1), true)
        }.getOrNull()
        if (big != null) iv.setImageBitmap(big)
    }

    private fun loadLyric(song: Song) {
        lyricRaw = null
        lyricView?.setLyric(null, null)
        lyricTitleView?.text = song.title
        // 切歌时标题与副标题必须一起换，否则歌词页会出现「新歌名 + 上一首歌手」的错位
        lyricSubView?.text = if (song.artist.isBlank()) song.sourceName else "${song.artist} · ${song.sourceName}"
        refreshFavMark()
        updateLyricCover()
        scope.launch {
            val pair = withContext(Dispatchers.IO) {
                runCatching { repo.lyricOf(song) }.getOrNull()
            }
            if (song.id != lyricSongId) return@launch
            if (pair == null || pair.first.isBlank()) {
                lyricView?.setEmptyHint(I18n.t("lyric_empty"))
                return@launch
            }
            lyricRaw = pair
            lyricView?.setLyric(pair.first, pair.second)
            lyricView?.updatePosition(MusicPlayer.state.positionMs.toLong())
        }
    }

    // ------------------------------------------------------------------ 播放页 / 迷你条（阶段二-2）

    /** 统一的点击包装：任何入口抛异常都只记日志，不闪退 */
    private fun safeClick(tag: String, view: View, action: () -> Unit) {
        view.setOnClickListener {
            try {
                action()
            } catch (t: Throwable) {
                runCatching { LogBus.warn("点击[$tag] 异常：${t.message}") }
            }
        }
    }

    private fun buildPlayerPage() {
        val vb = runCatching { b.playerPage }
            .onFailure { LogBus.warn("播放页绑定失败：${it.message}") }
            .getOrNull() ?: return
        LogBus.info("播放页绑定成功")
        playerPage = PlayerPage(
            host = activity,
            vb = vb,
            coverOf = { song -> coverOf(song) },
            onBack = { exitPlayerPage() },
            onEnterLyric = { enterLyricPage() },
            onDeskLyric = { toggleDeskLyric() },
            onMini = { toggleMini() },
            onMore = { openPlayerMore() },
            onQueue = { showQueueDialog() },
            onFavorite = { toggleFavOfCurrent() },
            // v4.3.3 第③段：下载 / 音质 / 定时三个快捷图标全部接真
            onDownload = { downloadCurrent() },
            onQuality = { chooseQuality() },
            onTimer = { showSleepDialog() },
            // v4.3.3 第①段：播放页空态「去搜索一首」-> 关闭播放页回到搜索/首页
            onGoSearch = { exitPlayerPage() },
            onMode = {
                MusicPlayer.cycleMode()
                onToast(MusicPlayer.state.mode.label)
            },
            onToast = { onToast(it) }
        )
    }

    /** 打开播放页（单曲页）：底部播放卡的封面、迷你条都从这里进入 */
    fun enterPlayerPage() {
        if (MusicPlayer.state.song == null) {
            onToast(I18n.t("player_need_song"))
            return
        }
        if (lyricVisible) exitLyricPage()
        LogBus.info("进入播放页：page=${playerPage != null} song=${MusicPlayer.state.song?.title}")
        runCatching { b.globalMiniBar.root.visibility = View.GONE }
        runCatching {
            playerPage?.apply {
                render(MusicPlayer.state)
                show()
            }
        }.onFailure { LogBus.warn("打开播放页失败：${it.message}") }
        // v4.3.8 playerPage 是全屏 match_parent 的 FrameLayout，会盖在底部导航栏上面吃掉 tab 点击；
        // 把底部导航 bringToFront 让它在 playerPage 之上，导航可点，playerPage 遮罩其他全部内容。
        runCatching { hostBottomNav()?.bringToFront() }
    }

    fun exitPlayerPage() {
        LogBus.info("退出播放页")
        runCatching { playerPage?.hide() }
        // v4.3.5：退出播放页后恢复迷你条
        if (miniMode && !lyricVisible) {
            runCatching { b.globalMiniBar.root.visibility = View.VISIBLE }
        }
    }

    fun isPlayerPageShowing(): Boolean =
        runCatching { playerPage?.isShowing == true }.getOrDefault(false)

    private fun openPlayerMore() {
        val song = MusicPlayer.state.song
        if (song == null) {
            onToast(I18n.t("player_nothing_playing"))
            return
        }
        runCatching { showSongMenu(song) }
            .onFailure { LogBus.warn("播放页更多菜单失败：${it.message}") }
    }

    private fun showQueueDialog() {
        val state = MusicPlayer.state
        val queue = state.queue
        if (queue.isEmpty()) {
            onToast(I18n.t("queue_empty"))
            return
        }
        val labels = queue.mapIndexed { index, song ->
            (if (index == state.index) "▶ " else "") + song.title
        }.toTypedArray()
        runCatching {
            AlertDialog.Builder(activity)
                .setTitle(I18n.t("queue_title", queue.size))
                .setItems(labels) { _, which ->
                    runCatching { MusicPlayer.setQueue(queue, which, autoPlay = true) }
                        .onFailure { LogBus.warn("队列切歌失败：${it.message}") }
                }
                .setNegativeButton(I18n.t("close_action"), null)
                .show()
        }.onFailure { LogBus.warn("播放队列弹窗失败：${it.message}") }
    }

    private fun bindMiniBar() {
        val mb = runCatching { b.globalMiniBar }.getOrNull() ?: return
        mb.root.visibility = if (miniMode) View.VISIBLE else View.GONE

        // 封面圆形裁剪（自定义 OutlineProvider，兼容所有 Android 版本）
        runCatching {
            mb.ivMiniCover.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                    val size = Math.min(view.width, view.height)
                    if (size > 0) {
                        // setRoundRect 在 API 30+ 才支持，低版本用 setOval
                        outline.setRoundRect(0, 0, size, size, size / 2f)
                    }
                }
            }
            mb.ivMiniCover.clipToOutline = true
        }

        // QQ音乐风格：封面和文字区点击展开播放页；整条支持左右滑动切歌
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        mb.root.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; downTime = System.currentTimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    val dx = e.x - downX
                    val dy = e.y - downY
                    val dt = System.currentTimeMillis() - downTime
                    if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) && dt < 500) {
                        // 左右滑动触发切歌
                        if (dx < 0) {
                            // 左滑 -> 下一首
                            LogBus.info("迷你条左滑 -> next")
                            MusicPlayer.next()
                        } else {
                            // 右滑 -> 上一首
                            LogBus.info("迷你条右滑 -> prev")
                            MusicPlayer.prev()
                        }
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }

        // 封面区域独立点击 -> 展开播放页（不被整条滑动拦截）
        safeClick("mini_open", mb.ivMiniCover) {
            if (miniMode) toggleMini()
            enterPlayerPage()
        }
        safeClick("mini_open2", mb.tvMiniTitle) {
            if (miniMode) toggleMini()
            enterPlayerPage()
        }
        safeClick("mini_open3", mb.tvMiniSub) {
            if (miniMode) toggleMini()
            enterPlayerPage()
        }

        safeClick("mini_prev", mb.ivMiniPrev) {
            MusicPlayer.prev()
        }
        safeClick("mini_play", mb.ivMiniPlay) {
            if (MusicPlayer.state.song == null) {
                onToast(if (I18n.isEnglish()) "Pick a song first" else "先点一首歌播放")
            } else {
                MusicPlayer.toggle()
            }
        }
        safeClick("mini_next", mb.ivMiniNext) {
            if (MusicPlayer.state.song == null) {
                onToast(if (I18n.isEnglish()) "Pick a song first" else "先点一首歌播放")
            } else {
                MusicPlayer.next()
            }
        }
        renderMiniBar(MusicPlayer.state)
    }

    /** 迷你条差分刷新：只有文案 / 图标 / 封面变化时才动 View */
    private fun renderMiniBar(state: MusicPlayer.State) {
        val mb = runCatching { b.globalMiniBar }.getOrNull() ?: return
        val bar = mb.root
        val song = state.song

        // v4.3.5：首页 / 播放页 / 歌词页时迷你条完全隐藏（不参与动画）
        val shouldShow = miniMode && isMusicTab && !lyricVisible && playerPage?.isShowing != true && song != null
        if (!shouldShow) {
            // 直接隐藏，取消正在进行的动画
            bar.animate().cancel()
            bar.visibility = View.GONE
            bar.translationY = bar.height.toFloat()  // 动画起点
            miniAnim = MiniAnim.HIDDEN
            return
        }

        // 正常显示状态：填充数据
        bar.visibility = View.VISIBLE
        val title = song?.title?.takeIf { it.isNotBlank() } ?: I18n.t("now_playing")
        if (mb.tvMiniTitle.text.toString() != title) mb.tvMiniTitle.text = title
        val sub = if (song == null) {
            I18n.t("tap_to_play")
        } else if (song.artist.isBlank()) {
            song.sourceName
        } else {
            "${song.artist} · ${song.sourceName}"
        }
        if (mb.tvMiniSub.text.toString() != sub) mb.tvMiniSub.text = sub
        val icon = if (state.playing) R.drawable.ic_pause else R.drawable.ic_play
        if (mb.ivMiniPlay.tag != icon) {
            mb.ivMiniPlay.tag = icon
            mb.ivMiniPlay.setImageResource(icon)
        }
        runCatching { mb.pbMiniProgress.progress = state.progressPercent * 10 }
        val url = song?.let { coverOf(it) }
        val key = (song?.id ?: "") + "|" + (url ?: "")
        if (key != miniCoverKey) {
            miniCoverKey = key
            if (url.isNullOrBlank()) {
                mb.ivMiniCover.setImageResource(R.drawable.bg_cover_mini_placeholder)
            } else {
                CoverLoader.load(activity, url, mb.ivMiniCover, R.drawable.bg_cover_mini_placeholder)
            }
        }

        // v4.3.5 滑入滑出动画：播放中滑上来，暂停滑下去
        val targetY = if (state.playing) 0f else bar.height.toFloat()
        if (miniAnim == MiniAnim.HIDDEN && state.playing) {
            // 初始显示：先定位到屏幕外再滑上来
            bar.translationY = bar.height.toFloat()
            bar.animate().cancel()
            bar.animate()
                .translationY(0f)
                .setDuration(350)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .withStartAction { miniAnim = MiniAnim.SLIDING_UP }
                .withEndAction { miniAnim = MiniAnim.VISIBLE }
                .start()
        } else if (state.playing && miniAnim != MiniAnim.VISIBLE) {
            // 从暂停/隐藏态 -> 播放中：滑上来
            bar.animate().cancel()
            bar.animate()
                .translationY(0f)
                .setDuration(300)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .withStartAction { miniAnim = MiniAnim.SLIDING_UP }
                .withEndAction { miniAnim = MiniAnim.VISIBLE }
                .start()
        } else if (!state.playing && miniAnim == MiniAnim.VISIBLE) {
            // 播放中 → 暂停：完全滑出到导航栏后面
            bar.animate().cancel()
            bar.animate()
                .translationY(bar.height.toFloat() + 12f)
                .setDuration(400)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .withStartAction { miniAnim = MiniAnim.SLIDING_DOWN }
                .withEndAction {
                    miniAnim = MiniAnim.HIDDEN
                    bar.visibility = View.GONE
                }
                .start()
        } else if (!state.playing && miniAnim != MiniAnim.HIDDEN && miniAnim != MiniAnim.SLIDING_DOWN) {
            // 状态同步：暂停时确保在底部外
            bar.translationY = bar.height.toFloat() + 12f
            miniAnim = MiniAnim.HIDDEN
            bar.visibility = View.GONE
        }
    }

    /** v4.3.20：歌词页底部爱心键的收藏态渲染（未收藏=白色空心，已收藏=红色实心） */
    private fun refreshLyricFavBtn() {
        val v = lyricFavBtn ?: return
        val song = MusicPlayer.state.song
        val fav = song != null && MusicStore.isFavorite(song)
        v.setImageResource(if (fav) R.drawable.ic_heart else R.drawable.ic_heart_outline)
        v.contentDescription = I18n.t("favorites") + if (fav) " ✓" else ""
        if (fav) v.clearColorFilter() else v.setColorFilter(color(R.color.alg_text))
    }

    private fun toggleFavOfCurrent() {
        val song = MusicPlayer.state.song
        if (song == null) {
            onToast(if (I18n.isEnglish()) "Nothing playing" else "当前没有播放中的歌曲")
            return
        }
        val added = MusicStore.toggleFavorite(song)
        refreshFavMark()
        onToast(
            if (added) {
                I18n.t("fav_added")
            } else {
                I18n.t("fav_removed")
            }
        )
        if (homeKey == "favorites") {
            renderSongs(MusicStore.favorites(), if (I18n.isEnglish()) "Favorites" else "收藏")
        }
    }

    private fun refreshFavMark() {
        val song = MusicPlayer.state.song
        val fav = song != null && MusicStore.isFavorite(song)
        // v4.3.20：歌词页底部爱心键每次回调都对齐收藏态（自身只是换图，开销可忽略）
        runCatching { refreshLyricFavBtn() }
        // 播放器回调频率很高，收藏态未变化时直接跳过，避免列表反复重绑
        val key = (song?.id ?: "") + "|" + fav
        if (key == lastFavKey) return
        lastFavKey = key
        lyricFavView?.let { v ->
            v.text = if (fav) "★" else "☆"
            v.setTextColor(color(if (fav) R.color.alg_green_bright else R.color.alg_text_dim))
        }
        // v4.3.3 第②段：播放页底部快捷收藏图标、列表行收藏标记与歌词页星标同源刷新
        runCatching { playerPage?.refreshFavorite() }
        refreshRowFavMarks()
    }

    private fun showSongMenu(song: Song) {
        val items = arrayOf(
            I18n.t("play"),
            if (MusicStore.isFavorite(song)) {
                I18n.t("player_fav_remove")
            } else {
                I18n.t("player_fav_add")
            },
            I18n.t("add_to_playlist"),
            I18n.t("resolve_with_source"),
            I18n.t("download_action")
        )
        // v4.3.12：圆润现代化弹窗，替代旧 AlertDialog
        val dialog = android.app.Dialog(activity)
        dialog.setContentView(R.layout.dialog_song_menu)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.85f).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.findViewById<TextView>(R.id.tvMenuTitle).text = song.title
        val container = dialog.findViewById<LinearLayout>(R.id.menuItems)
        items.forEachIndexed { idx, label ->
            val tv = android.view.LayoutInflater.from(activity)
                .inflate(R.layout.item_song_menu, container, false) as TextView
            tv.text = label
            tv.setOnClickListener {
                dialog.dismiss()
                when (idx) {
                    0 -> {
                        val list = currentList.ifEmpty { listOf(song) }
                        val i = list.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
                        onPlay(list, i)
                    }
                    1 -> {
                        MusicStore.toggleFavorite(song)
                        onToast(
                            if (MusicStore.isFavorite(song)) {
                                I18n.t("fav_added")
                            } else {
                                I18n.t("fav_removed")
                            }
                        )
                        lastFavKey = null
                        refreshFavMark()
                        if (homeKey == "favorites") {
                            renderSongs(MusicStore.favorites(), I18n.t("favorites"))
                        }
                    }
                    2 -> promptAddToPlaylist(song)
                    3 -> pickSourceForSong(song)
                    4 -> {
                        MusicPlayer.playSong(song, currentList.ifEmpty { listOf(song) })
                        downloadCurrent()
                    }
                }
            }
            container.addView(tv)
        }
        dialog.show()
    }

    /**
     * v4.3.3 第②段第三批-C：歌曲长按菜单的「加入歌单…」。
     * 弹歌单选择列表：首项固定为「新建歌单…」（复用 [promptCreatePlaylist]），其余为现有歌单（带曲目数）。
     * 选中后调 [MusicStore.addSongToPlaylist]：true → 「已加入 歌单名」，重复歌曲 → 「该歌曲已在此歌单中」。
     */
    private fun promptAddToPlaylist(song: Song) {
        val lists = runCatching { MusicStore.playlists() }.getOrDefault(emptyList())
        val labels = ArrayList<String>(lists.size + 1)
        labels.add(I18n.t("playlist_new_menu"))
        lists.forEach { p ->
            labels.add(I18n.t("playlist_item_label", p.title, p.count))
        }
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("add_to_playlist_title"))
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) {
                    // 复用已有新建歌单流程（含空名回退默认名与失败提示）
                    promptCreatePlaylist()
                    return@setItems
                }
                val p = lists.getOrNull(which - 1) ?: return@setItems
                // addSongToPlaylist 的 false 无法区分原因，先按曲目判定是否重复，再决定提示文案
                val exists = p.songs.any {
                    it.id == song.id || (it.title == song.title && it.artist == song.artist)
                }
                val ok = runCatching { MusicStore.addSongToPlaylist(p.id, song) }.getOrDefault(false)
                onToast(
                    when {
                        ok -> I18n.t("playlist_song_added", p.title)
                        exists -> I18n.t("playlist_song_exists")
                        else -> I18n.t("playlist_add_failed")
                    }
                )
                // 若当前正停在该歌单详情，加入后立即刷新曲目列表
                if (ok && currentPlaylistId == p.id) refreshPlaylistDetail()
            }
            .setNegativeButton(I18n.t("cancel_action"), null)
            .show()
    }

    // ------------------------------------------------------------------ 桌面歌词

    private fun deskLabel(): String = I18n.t("desk_lyric")

    /** 重启后按持久化标记自动恢复（已授权 + 无互斥占用才恢复，避免启动即弹权限引导） */
    private fun restoreDeskLyricIfNeeded() {
        if (deskRoot != null) return
        if (!MusicStore.deskLyricOn) return
        if (!Settings.canDrawOverlays(activity)) {
            LogBus.info("桌面歌词：持久化为开启但缺少悬浮窗权限，跳过自动恢复")
            return
        }
        if (runCatching { FloatingPanel.visible }.getOrDefault(false)) {
            LogBus.info("桌面歌词：自动化悬浮条占用中，跳过自动恢复")
            return
        }
        LogBus.info("桌面歌词：按持久化状态自动恢复")
        showDeskLyric(silent = true)
    }

    private fun toggleDeskLyric() {
        if (deskRoot != null) {
            if (deskLocked) {
                setDeskLocked(false)
                onToast(I18n.t("desk_lyric_unlocked"))
            } else {
                hideDeskLyric()
                onToast(I18n.t("desk_lyric_off"))
            }
            return
        }
        if (!Settings.canDrawOverlays(activity)) {
            onToast(I18n.t("desk_lyric_need_overlay"))
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + activity.packageName)
                    )
                )
            }.onFailure { onToast(I18n.t("desk_lyric_settings_failed")) }
            return
        }
        // 与自动化悬浮条互斥：两者同为 TYPE_APPLICATION_OVERLAY，同时存在会互相遮挡并抢占触摸
        if (runCatching { FloatingPanel.visible }.getOrDefault(false)) {
            onToast(I18n.t("desk_lyric_floating_conflict"))
            return
        }
        showDeskLyric()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showDeskLyric(silent: Boolean = false) {
        val wm = activity.getSystemService(AppCompatActivity.WINDOW_SERVICE) as? WindowManager
            ?: activity.getSystemService(android.content.Context.WINDOW_SERVICE) as? WindowManager
            ?: return
        val vb = runCatching { ViewDeskLyricBinding.inflate(inflater) }.getOrNull()
        if (vb == null) {
            onToast(I18n.t("desk_lyric_fail_inflate"))
            return
        }
        val root = vb.root
        deskLine1 = vb.tvDeskLine1
        deskLine2 = vb.tvDeskLine2
        deskLockIcon = vb.ivDeskLock
        deskText = ""
        deskText2 = ""
        deskLinesKey = null
        deskLines = emptyList()
        deskLocked = false

        // 窗口宽度固定为 300dp：OVERLAY 窗口用 WRAP_CONTENT 时根视图的 300dp 不会生效
        val params = WindowManager.LayoutParams(
            dp(300),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        // 默认落在屏幕上 1/3 处：太靠上会挡住沉浸歌词页与播放页的顶栏
        params.x = dp(24)
        params.y = dp(240)
        LogBus.info("桌面歌词：显示 x=${params.x} y=${params.y}")

        // 拖动 + 单击播放/暂停：整体手势在 root 上处理，关闭/锁定按钮是子 View 优先消费
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        root.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var startX = 0
            private var startY = 0
            private var moved = false

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        startX = params.x
                        startY = params.y
                        moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) moved = true
                        if (moved) {
                            params.x = startX + dx.toInt()
                            params.y = startY + dy.toInt()
                            runCatching { wm.updateViewLayout(root, params) }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            // 命中判定在 root 坐标系内做：两个小图标区域分别走锁定 / 关闭，
                            // 其余区域（歌词文本）单击切换播放，避免把手势和按钮点击混在一起。
                            val hitLock = e.x >= vb.ivDeskLock.left && e.x <= vb.ivDeskLock.right &&
                                e.y >= vb.ivDeskLock.top && e.y <= vb.ivDeskLock.bottom
                            val hitClose = e.x >= vb.ivDeskClose.left && e.x <= vb.ivDeskClose.right &&
                                e.y >= vb.ivDeskClose.top && e.y <= vb.ivDeskClose.bottom
                            when {
                                hitClose -> {
                                    LogBus.info("桌面歌词：点击关闭")
                                    hideDeskLyric()
                                    onToast(I18n.t("desk_lyric_off"))
                                }
                                hitLock -> {
                                    LogBus.info("桌面歌词：点击锁定")
                                    setDeskLocked(!deskLocked)
                                    onToast(
                                        if (deskLocked) {
                                            I18n.t("desk_lyric_locked")
                                        } else {
                                            I18n.t("desk_lyric_unlock_drag")
                                        }
                                    )
                                }
                                else -> {
                                    LogBus.info("桌面歌词：单击切换播放")
                                    runCatching { MusicPlayer.toggle() }
                                }
                            }
                        }
                    }
                }
                return true
            }
        })

        safeClick("desk_close", vb.ivDeskClose) {
            hideDeskLyric()
            onToast(I18n.t("desk_lyric_off"))
        }
        safeClick("desk_lock", vb.ivDeskLock) {
            setDeskLocked(!deskLocked)
            onToast(
                if (deskLocked) {
                    I18n.t("desk_lyric_locked")
                } else {
                    I18n.t("desk_lyric_unlock_drag")
                }
            )
        }

        val added = runCatching { wm.addView(root, params) }.isSuccess
        if (!added) {
            deskLine1 = null
            deskLine2 = null
            deskLockIcon = null
            onToast(I18n.t("desk_lyric_fail_overlay"))
            return
        }
        deskRoot = root
        deskManager = wm
        deskParams = params
        MusicStore.deskLyricOn = true
        updateDeskLyric(MusicPlayer.state)
        // 验证用：把浮层与两个按钮的实际屏幕几何打到日志，便于逐项点按取证
        root.post {
            runCatching {
                val pl = IntArray(2); root.getLocationOnScreen(pl)
                val ll = IntArray(2); vb.ivDeskLock.getLocationOnScreen(ll)
                val cl = IntArray(2); vb.ivDeskClose.getLocationOnScreen(cl)
                LogBus.info(
                    "桌面歌词几何：root=${pl[0]},${pl[1]} ${root.width}x${root.height} " +
                        "lock=${ll[0] + vb.ivDeskLock.width / 2},${ll[1] + vb.ivDeskLock.height / 2} " +
                        "close=${cl[0] + vb.ivDeskClose.width / 2},${cl[1] + vb.ivDeskClose.height / 2}"
                )
            }
        }
        if (!silent) onToast(I18n.t("desk_lyric_on"))
    }

    /** 锁定 = 加 FLAG_NOT_TOUCHABLE（点击穿透，不抢其它应用的触摸），解锁后恢复拖动 */
    private fun setDeskLocked(locked: Boolean) {
        val root = deskRoot ?: return
        val params = deskParams ?: return
        val wm = deskManager ?: return
        deskLocked = locked
        LogBus.info("桌面歌词：locked=$locked")
        params.flags = if (locked) {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        runCatching { wm.updateViewLayout(root, params) }
        deskLockIcon?.let {
            it.setImageResource(if (locked) R.drawable.ic_lock else R.drawable.ic_unlock)
            it.setColorFilter(color(if (locked) R.color.ui_green_link else R.color.ui_text_caption))
        }
    }

    /** persist=true 表示用户主动关闭（同时清掉持久化标记）；销毁时传 false 以便下次启动恢复 */
    private fun hideDeskLyric(persist: Boolean = true) {
        if (persist) MusicStore.deskLyricOn = false
        val root = deskRoot ?: return
        LogBus.info("桌面歌词：关闭")
        runCatching { deskManager?.removeView(root) }
        deskRoot = null
        deskManager = null
        deskParams = null
        deskLine1 = null
        deskLine2 = null
        deskLockIcon = null
        deskLocked = false
        deskText = ""
        deskText2 = ""
        deskLines = emptyList()
        deskLinesKey = null
    }

    /** 桌面歌词差分刷新：LRC 只解析一次（key 变化才重解析），文本变化才 setText */
    private fun updateDeskLyric(state: MusicPlayer.State) {
        val line1View = deskLine1 ?: return
        val lrc = lyricRaw?.first
        var first = ""
        var second = ""
        if (!lrc.isNullOrBlank()) {
            if (deskLinesKey != lrc) {
                deskLinesKey = lrc
                deskLines = runCatching { LyricsView.parseLrc(lrc, null) }.getOrDefault(emptyList())
            }
            var idx = -1
            for (i in deskLines.indices) {
                if (deskLines[i].timeMs <= state.positionMs.toLong()) idx = i else break
            }
            first = deskLines.getOrNull(idx)?.text ?: ""
            second = deskLines.getOrNull(idx + 1)?.text ?: ""
        }
        val song = state.song
        if (first.isBlank()) first = song?.title ?: deskLabel()
        if (deskText != first) {
            deskText = first
            line1View.text = first
        }
        if (deskText2 != second) {
            deskText2 = second
            deskLine2?.text = second
            deskLine2?.visibility = if (second.isBlank()) View.GONE else View.VISIBLE
        }
    }

    private fun currentLine(lrc: String, positionMs: Int): String {
        val lines = LyricsView.parseLrc(lrc, null)
        if (lines.isEmpty()) return ""
        var result = ""
        for (line in lines) {
            if (line.timeMs <= positionMs) result = line.text else break
        }
        return result
    }

    // ------------------------------------------------------------------ 主题 / 语言 / 迷你

    /**
     * v4.3.4：只切换「音乐页」黑白主题——不调用 [AppCompatDelegate.setDefaultNightMode]，
     * 因此首页配色、系统夜间模式、其他页面完全不受影响；
     * 音乐页视图由 [onThemeChanged] 用对应主题上下文重建后立即生效。
     */
    private fun applyMusicTheme(light: Boolean, onApplied: (() -> Unit)? = null) {
        if (MusicStore.isLightTheme != light) {
            MusicStore.isLightTheme = light
        }
        onToast(I18n.t(if (light) "theme_light_pill" else "theme_dark_pill"))
        onApplied?.invoke()
        onThemeChanged?.invoke()
    }

    private fun toggleTheme() {
        applyMusicTheme(!MusicStore.isLightTheme)
    }

    private fun toggleLanguage() {
        // v4.3.3 第④段：切换语言前先把列表标题反查成稳定 key，
        // 切换后重新取值，避免列表副标题前缀残留旧语言文案
        val keptTitleKey = titleKeyOf(listTitle)
        // v4.3.3 第④段：切换前快照语言与状态行文案，切换后按新语言就地重建
        val wasEnglish = I18n.isEnglish()
        val oldStatus = runCatching { page.tvMusicStatus.text.toString() }.getOrNull()
        MusicStore.language =
            if (I18n.isEnglish()) MusicStore.LANG_ZH else MusicStore.LANG_EN
        buildHomeTabs()
        buildTypeTabs()
        buildPlayerActions()
        buildLyricPage()
        if (currentList.isNotEmpty()) {
            if (keptTitleKey != null) listTitle = I18n.t(keptTitleKey)
            renderSongs(currentList, listTitle)
        } else showHome(homeKey)
        refreshLocaleChrome(wasEnglish, oldStatus)
        onToast("Language: " + I18n.languageLabel())
    }

    /**
     * v4.3.3 第④段：语言切换后立即重建三处常驻文案，避免需要手动切页才更新。
     * 1) 播放卡空态（未播放：未在播放 / 搜索后点歌即可播放）；
     * 2) 底部迷你条（标题、副标题）；
     * 3) 当前页状态行（按旧语言字典反查词条后重译，业务数据原文保留）。
     */
    private fun refreshLocaleChrome(wasEnglish: Boolean, oldStatus: String?) {
        runCatching {
            if (MusicPlayer.state.song == null) {
                page.tvNowPlaying.text = I18n.t("now_playing")
                page.tvNowPlayingSub.text = I18n.t("tap_to_play")
            }
        }
        runCatching { renderMiniBar(MusicPlayer.state) }
        // v4.3.3 第⑤段：播放模式标签（顺序播放 / 单曲循环 / 随机播放）随语言即时刷新
        runCatching { page.tvMode.text = MusicPlayer.state.mode.label }
        runCatching { playerPage?.takeIf { it.isShowing }?.render(MusicPlayer.state) }
        // v4.3.3 第⑤段：顶栏曲库类型 / 登录胶囊、底部导航「首页 / 音乐」同步换语言
        runCatching {
            page.rowSearch.tvLibraryType.text = I18n.t("tab_$typeKey")
            page.rowSearch.btnLogin.text = I18n.t("login")
            // v4.3.4：顶栏改版后同步刷新「设置」/「搜索」按钮与搜索框提示
            page.rowSearch.btnSettings.text = I18n.t("topbar_settings")
            page.rowSearch.btnSearch.text = I18n.t("search")
            page.rowSearch.etSearch.hint = I18n.t("topbar_search_hint")
        }
        runCatching {
            b.bottomNav.tvNavHome.text = I18n.t("home")
            b.bottomNav.tvNavMusic.text = I18n.t("music")
            b.bottomNav.ivNavHome.contentDescription = I18n.t("home")
            b.bottomNav.ivNavMusic.contentDescription = I18n.t("music")
        }
        if (!oldStatus.isNullOrBlank()) {
            I18n.retranslate(oldStatus, wasEnglish)?.let { fresh ->
                if (fresh != oldStatus) onStatus(fresh)
            }
        }
    }

    private fun toggleMini() {
        // v4.3.5：永远使用迷你条模式，不再提供切换（半透明大播放器已废弃）
        miniMode = true
        LogBus.info("迷你模式（固定开启）：mini=$miniMode")
        // 搜索栏/分类/列表保持可见
        page.rowSearch.root.visibility = View.VISIBLE
        page.svTabsRow.visibility = View.VISIBLE
        page.tvMusicStatus.visibility = View.VISIBLE
        page.rvSongs.visibility = View.VISIBLE
        if (lyricVisible) exitLyricPage()
        page.flLyricHost.visibility = View.GONE
        // 永远隐藏大播放器，永远显示迷你条
        page.rowPlayer.visibility = View.GONE
        runCatching { b.globalMiniBar.root.visibility = View.VISIBLE }
        page.svPlayerActions.visibility = View.GONE
        // 列表给迷你条留 padding
        page.rvSongs.setPadding(
            page.rvSongs.paddingStart,
            page.rvSongs.paddingTop,
            page.rvSongs.paddingEnd,
            // 只给迷你条本身让位（57dp），导航栏由 FrameLayout weight=1 自动排除
            dp(62)
        )
        runCatching { playerPage?.hide() }
        miniCoverKey = null
        renderMiniBar(MusicPlayer.state)
        buildHomeTabs()
    }

    // ------------------------------------------------------------------ MV / B站 播放

    private fun playMv(mvId: Long, name: String) {
        onStatus(I18n.t("mv_resolving"))
        scope.launch {
            val src = withContext(Dispatchers.IO) {
                runCatching { CatalogApi.mvSource(mvId) }.getOrNull()
            }
            if (src == null || src.url.isBlank()) {
                onStatus(I18n.t("mv_unavailable"))
                return@launch
            }
            val song = Song(
                id = "mv_" + mvId,
                title = name.ifBlank { src.name },
                artist = I18n.t("mv_source_name"),
                sourceId = "mv",
                sourceName = I18n.t("mv_source_name"),
                playUrl = src.url
            )
            onPlay(listOf(song), 0)
            onStatus(I18n.t("mv_playing"))
        }
    }

    private fun playBili(bvid: String, title: String) {
        onStatus(I18n.t("bili_resolving"))
        scope.launch {
            val pair = withContext(Dispatchers.IO) {
                runCatching { CatalogApi.biliAudio(bvid) }.getOrNull()
            }
            if (pair == null || pair.first.isBlank()) {
                onStatus(I18n.t("bili_audio_unavailable"))
                return@launch
            }
            val song = Song(
                id = "bili_" + bvid,
                title = title,
                artist = "bilibili",
                sourceId = "bili",
                sourceName = I18n.t("bili_source_name"),
                playUrl = pair.first
            )
            onPlay(listOf(song), 0)
            onStatus(I18n.t("bili_playing"))
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun readableSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun formatSec(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return String.format("%d:%02d", m, s)
    }
}
