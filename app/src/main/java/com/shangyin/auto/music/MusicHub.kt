package com.shangyin.auto.music

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.shangyin.auto.R
import com.shangyin.auto.databinding.ActivityMainBinding
import com.shangyin.auto.databinding.DialogAggregateEndpointsBinding
import com.shangyin.auto.databinding.DialogOnlineImportBinding
import com.shangyin.auto.databinding.DialogSourceHealthBinding
import com.shangyin.auto.databinding.DialogSourceManagerBinding
import com.shangyin.auto.databinding.ItemCatalogEntryBinding
import com.shangyin.auto.databinding.ItemEndpointRowBinding
import com.shangyin.auto.databinding.ItemHealthRowBinding
import com.shangyin.auto.databinding.ItemSongBinding
import com.shangyin.auto.databinding.ItemSourceRowBinding
import com.shangyin.auto.databinding.ViewMusicPageBinding
import com.shangyin.auto.util.LogBus
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v4.3.1 音乐模块：音乐页控制器。
 *
 * 相对 v4.3.0 的变化：
 *  - 搜索栏整体迁入音乐页内部（首页不再出现搜索栏），首页保持上音原有看广告等内容不变；
 *  - 播放交给 [MusicPlayer] 单例 + [MusicPlayService] 前台服务，支持进度、切歌、模式、音量与后台播放；
 *  - 音源面板支持在线导入（洛雪音源清单 + 自定义 URL）、可用性检测（可用 / 异常 / 失效）与脚本展示。
 */
class MusicHub(
    private val activity: AppCompatActivity,
    private val b: ActivityMainBinding,
    /** v4.3.4：音乐页视图由 MainActivity 用「音乐页专属主题上下文」inflate，黑白主题只覆盖音乐页 */
    private val page: ViewMusicPageBinding
) {

    private companion object {
        const val TAB_HOME = 0
        const val TAB_MUSIC = 1
    }

    private val repo = SourceRepository(activity)
    private val scope = CoroutineScope(
        Dispatchers.Main + SupervisorJob() + CoroutineExceptionHandler { _, t ->
            // v4.3.2：音乐模块任何协程异常都不得导致闪退，只做可见提示
            val reason = t.message ?: t.javaClass.simpleName
            MusicSourceErrors.last = "音乐模块异常：" + reason
            runCatching { toast(I18n.t("music_error", reason)) }
        }
    )

    private var sourcesLoaded = false
    private var lastResults: List<Song> = emptyList()
    private var managerDialog: AlertDialog? = null
    private var importDialog: AlertDialog? = null
    private var healthDialog: AlertDialog? = null
    private var audioPermRequested = false
    private var serviceStarted = false
    private var dragging = false
    private var mutedVolume = 60

    /** v4.3.3：音乐模块扩展能力（首页 tab、搜索分类、播放页、歌词、主题、倍速、定时、收藏历史等） */
    private val extras: MusicExtras by lazy {
        MusicExtras(
            activity, b, page, repo, scope,
            { list, index -> playList(list, index) },
            { msg -> toast(msg) },
            { msg -> setStatus(msg) }
        )
    }

    /** v4.3.3 顶栏控制器（搜索胶囊 / 曲库类型下拉 / 登录胶囊 / 图标按钮） */
    private val topBar by lazy { TopBar(activity, page.rowSearch) }

    private val playerListener: (MusicPlayer.State) -> Unit = { state -> renderPlayer(state) }

    private val importLauncher = activity.registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) importLocalFile(uri)
    }

    // v4.3.5 设置页：本地图片背景选择器（OpenDocument 以便重启后仍有读取权限）
    private var pendingImagePick: ((Uri?) -> Unit)? = null
    private val imagePickLauncher = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val cb = pendingImagePick
        pendingImagePick = null
        runCatching { cb?.invoke(uri) }
    }

    /** v4.3.5：独立设置页（左上角设置弹窗「进入」按钮打开） */
    private val settingsPage: SettingsPage by lazy {
        SettingsPage(
            activity,
            page,
            { runCatching { openSourceManager() } },
            // 下载管理优先跳手机本地 Music/ShangYin 文件夹，SettingsPage 内部已兜底 toast 路径，
            // 这里不再回调 MusicExtras.showDownloads（private，且设置页不应切走音乐 tab）
            { },
            { runCatching { applyMusicBackground() } },
            { cb ->
                pendingImagePick = cb
                runCatching { imagePickLauncher.launch(arrayOf("image/*")) }
            },
            { msg -> toast(msg) },
            // v4.3.14：设置页「歌词界面自定义」入口
            { runCatching { lyricsStylePage.show() } }
        )
    }

    /** v4.3.14：歌词界面自定义独立页（竖屏 / 横屏各三项设置） */
    private val lyricsStylePage: LyricsStylePage by lazy {
        LyricsStylePage(
            activity,
            page,
            { cb ->
                pendingImagePick = cb
                runCatching { imagePickLauncher.launch(arrayOf("image/*")) }
            },
            // 样式变更 / 页面关闭后立即刷新歌词视图
            { runCatching { extras.refreshLyricStyle() } },
            { msg -> toast(msg) }
        )
    }

    // ------------------------------------------------------------------ 生命周期

    fun install(startTab: String? = null) {
        setupNav()
        setupSearch()
        setupPlayerControls()
        extras.onThemeChanged = { onThemeSwitched() }
        extras.install(startTab)

        MusicPlayer.attach(activity)
        MusicPlayer.resolver = { song ->
            var url: String? = null
            try {
                val outcome = SongResolver.resolve(song, repo.enabledSources())
                url = outcome.url
                MusicSourceErrors.last = if (outcome.url == null) outcome.summary else null
            } catch (t: Throwable) {
                MusicSourceErrors.last = "解析异常：" + (t.message ?: t.javaClass.simpleName)
            }
            url
        }
        page.sbVolume.progress = (MusicPlayer.currentVolume() * 100).toInt()
        tintVolume(page.sbVolume.progress)
        MusicPlayer.addListener(playerListener)

        switchTab(if (startTab != null) TAB_MUSIC else TAB_HOME)
        scope.launch {
            withContext(Dispatchers.IO) { ensureSourcesLoaded() }
            refreshSourceEntry()
            renderPlayer(MusicPlayer.state)
            maybeResumeLastPlayback()
        }
    }

    /**
     * v4.3.5：设置页「自动播放」开启时，重新打开应用自动续播上次的曲目与进度。
     * 只在当前没有播放现场时介入，避免打断用户已发起的播放。
     */
    private fun maybeResumeLastPlayback() {
        runCatching {
            if (!MusicStore.autoPlayOnLaunch) return@runCatching
            if (MusicPlayer.state.song != null) return@runCatching
            val queue = MusicStore.lastQueue()
            if (queue.isEmpty()) return@runCatching
            val index = MusicStore.lastIndex().coerceIn(0, queue.size - 1)
            MusicPlayer.setPendingResume(MusicStore.lastPositionMs().toInt())
            MusicPlayer.setQueue(queue, index, autoPlay = true)
            android.util.Log.i("MusicResume", "续播上次现场 index=$index pos=${MusicStore.lastPositionMs()}")
        }.onFailure {
            android.util.Log.w("MusicResume", "续播失败", it)
        }
    }

    /** v4.3.5：把当前播放现场写入本地，供「自动播放」下次续播（节流写入，避免频繁落盘） */
    private var lastSavedSongId: String? = null
    private var lastSaveAt = 0L

    private fun persistPlayback(state: MusicPlayer.State) {
        val song = state.song ?: return
        if (state.queue.isEmpty() || state.index !in state.queue.indices) return
        val now = System.currentTimeMillis()
        if (song.id == lastSavedSongId && now - lastSaveAt < 10_000L) return
        lastSavedSongId = song.id
        lastSaveAt = now
        runCatching { MusicStore.saveLastPlayback(state.queue, state.index, state.positionMs.toLong()) }
    }

    /** v4.3.5：应用用户自定义的音乐页背景（颜色渐变 / 本地图片）；无自定义则保持主题纯色 */
    fun applyMusicBackground() {
        // v4.3.15：顶部导航栏与状态栏跟随整页背景——渐变生效时顶栏透明、状态栏取渐变起始色
        runCatching {
            MusicBackground.applyTopBar(page.rowSearch.root)
            val topColor = MusicBackground.gradientTopColor()
            if (topColor != 0) activity.window.statusBarColor = topColor
            else topBar.applyStatusBar(!MusicStore.isLightTheme)
        }.onFailure {
            LogBus.warn("顶栏背景同步失败：" + (it.message ?: it.javaClass.simpleName))
        }
        if (!MusicBackground.hasCustom()) return
        runCatching {
            MusicBackground.applyTo(page.root.context, page.root)
            android.util.Log.i("MusicBg", "已应用自定义音乐页背景")
        }.onFailure {
            LogBus.warn("音乐页背景应用失败：" + (it.message ?: it.javaClass.simpleName))
        }
    }

    /** v4.3.5 透传物理返回键处理 */
    fun handleBack(): Boolean = runCatching { extras.handleBack() }.getOrDefault(false)

    fun destroy() {
        runCatching { extras.destroy() }
        runCatching { MusicPlayer.removeListener(playerListener) }
        runCatching { managerDialog?.dismiss() }
        runCatching { importDialog?.dismiss() }
        runCatching { healthDialog?.dismiss() }
        managerDialog = null
        importDialog = null
        healthDialog = null
        scope.cancel()
    }

    // v4.3.8 歌词页横屏旋转重排（由 MainActivity.onConfigurationChanged 透传）
    fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        runCatching { extras.onConfigurationChanged(newConfig) }
    }

    // ------------------------------------------------------------------ 顶部导航

    private fun setupNav() {
        applyNavLabels()
        b.bottomNav.navHome.safeClick("ui") { switchTab(TAB_HOME) }
        b.bottomNav.navMusic.safeClick("ui") { switchTab(TAB_MUSIC) }
    }

    /** v4.3.3 第⑤段：底部导航「首页 / 音乐」文案走 I18n，语言切换后可再次调用刷新 */
    fun applyNavLabels() {
        runCatching {
            b.bottomNav.tvNavHome.text = I18n.t("home")
            b.bottomNav.tvNavMusic.text = I18n.t("music")
            b.bottomNav.ivNavHome.contentDescription = I18n.t("home")
            b.bottomNav.ivNavMusic.contentDescription = I18n.t("music")
        }
    }

    private fun switchTab(tab: Int) {
        val home = tab == TAB_HOME
        // v4.3.5：通知音乐模块迷你条 tab 感知状态
        extras.onTabSwitched(isMusicTab = !home)
        b.homeContent.visibility = if (home) View.VISIBLE else View.GONE
        page.root.visibility = if (home) View.GONE else View.VISIBLE

        val activeColor = ContextCompat.getColor(activity, R.color.brand)
        val idleColor = ContextCompat.getColor(activity, R.color.ink_tertiary)
        // v4.3.4：音乐页因黑白主题可能为黑底，导航条文字改用音乐页主题色，保证可读；首页沿用原配色
        val navActive = if (home) activeColor else ContextCompat.getColor(page.root.context, R.color.topbar_text)
        val navIdle = if (home) idleColor else ContextCompat.getColor(page.root.context, R.color.topbar_text_sub)
        // v4.3.5：音乐页暗色主题下「音乐」选中胶囊改为反色（白胶囊 + 深色图标），
        // 与黑色前景区分明显；「音乐」文字在胶囊外，仍用浅色，保证清晰。
        val musicOnDark = !home && !MusicStore.isLightTheme
        b.bottomNav.musicCircle.setBackgroundResource(
            if (musicOnDark) R.drawable.bg_nav_item_on_dark else R.drawable.bg_nav_item_on
        )
        val musicIconActive = if (musicOnDark) {
            ContextCompat.getColor(activity, R.color.ui_text_primary)
        } else {
            navActive
        }
        b.bottomNav.ivNavHome.setColorFilter(if (home) navActive else navIdle)
        b.bottomNav.tvNavHome.setTextColor(if (home) navActive else navIdle)
        b.bottomNav.tvNavHome.setTypeface(null, if (home) Typeface.BOLD else Typeface.NORMAL)
        b.bottomNav.ivNavMusic.setColorFilter(if (home) navIdle else musicIconActive)
        b.bottomNav.tvNavMusic.setTextColor(if (home) navIdle else navActive)
        b.bottomNav.tvNavMusic.setTypeface(null, if (home) Typeface.NORMAL else Typeface.BOLD)

        // v4.3.4：首页保持原有配色与系统栏；音乐页状态栏/导航栏/整页底色/底部导航条跟随音乐页黑白主题
        runCatching {
            if (home) {
                // v4.3.5：首页状态栏/导航栏按首页浅色样式复位，避免音乐页暗色主题外溢
                topBar.applyHomeBars()
                b.root.setBackgroundResource(R.color.bg)
                b.bottomNav.root.setBackgroundResource(R.drawable.bg_bottom_nav)
            } else {
                topBar.applyStatusBar(!MusicStore.isLightTheme)
                val musicBg = ContextCompat.getColor(page.root.context, R.color.topbar_bg)
                b.root.setBackgroundColor(musicBg)
                b.bottomNav.root.background = android.graphics.drawable.ColorDrawable(musicBg)
                // v4.3.5：设置页配置的颜色渐变 / 本地图片背景优先于主题纯色
                applyMusicBackground()
            }
            android.util.Log.i("MusicTheme", "switchTab home=$home musicBgApplied=${!home}")
        }.onFailure {
            android.util.Log.w("MusicTheme", "switchTab 配色失败", it)
        }
        MusicStore.lastTabMusic = !home
    }

    /** v4.3.4：设置弹窗切换音乐页黑白主题后重建音乐页；首页视图与配色完全不受影响 */
    private fun onThemeSwitched() {
        runCatching {
            val host = activity as? com.shangyin.auto.MainActivity ?: return@runCatching
            host.recreateMusicPage(extras.currentHomeKey())
        }.onFailure {
            LogBus.warn("音乐页主题切换失败：" + (it.message ?: it.javaClass.simpleName))
        }
    }

    // ------------------------------------------------------------------ 搜索

    /** v4.3.3：顶栏曲库类型 ↔ 内部搜索类型 key 映射 */
    private fun libraryTypeOf(key: String): TopBar.LibraryType = when (key) {
        "album" -> TopBar.LibraryType.ALBUM
        "playlist" -> TopBar.LibraryType.PLAYLIST
        "mv" -> TopBar.LibraryType.MV
        "bili" -> TopBar.LibraryType.BILIBILI
        else -> TopBar.LibraryType.SONG
    }

    private fun typeKeyOf(type: TopBar.LibraryType): String = when (type) {
        TopBar.LibraryType.ALBUM -> "album"
        TopBar.LibraryType.PLAYLIST -> "playlist"
        TopBar.LibraryType.MV -> "mv"
        TopBar.LibraryType.BILIBILI -> "bili"
        else -> "song"
    }

    private fun setupSearch() {
        // v4.3.3：顶栏为统一 include 的自绘 ConstraintLayout（view_topbar.xml），交互集中在 TopBar
        topBar.bind()
        topBar.onSearchClick = {
            // v4.3.3 第②段第四批：聚焦搜索框即进入搜索态，未输入时展开「最近搜索」标签流
            runCatching { extras.onSearchBoxClicked() }
        }
        topBar.onSearchSubmit = {
            guard(I18n.t("search")) { extras.performSearch() }
        }
        // v4.3.4：顶栏最左侧「设置」按钮，聚合主题 / 语言 / 迷你模式 / 音源管理 / 账号
        // v4.3.5：弹窗「设置」行右侧新增「进入」按钮，进入独立设置页（音源/自动播放/下载/主题自定义）
        topBar.onSettingsClick = {
            extras.showSettingsMenu(
                onEnter = {
                    runCatching { settingsPage.show() }.onFailure {
                        LogBus.warn("打开设置页失败：" + (it.message ?: it.javaClass.simpleName))
                    }
                },
                onSources = { runCatching { openSourceManager() } }
            )
        }
        topBar.onLogin = { toast(I18n.t("topbar_login_todo")) }
        topBar.onGithub = { toast(I18n.t("topbar_github_todo")) }
        topBar.onGithubLong = { openSourceManager() }
        // 顶栏曲库类型 ↔ 内部搜索类型双向同步；第②段第五批起切换类型会按已有关键词自动重搜
        topBar.setType(libraryTypeOf(extras.searchTypeKey()), notify = false)
        topBar.onTypeChanged = { type ->
            val key = typeKeyOf(type)
            val retried = runCatching { extras.applyTypeFromTopBar(key) }.getOrDefault(false)
            toast(
                if (retried) I18n.t("library_type_retried", type.label)
                else I18n.t("library_type", type.label)
            )
        }
        extras.onTypeKeyChanged = { key ->
            runCatching { topBar.setType(libraryTypeOf(key), notify = false) }
        }
    }

    // ------------------------------------------------------------------ 播放

    private fun setupPlayerControls() {
        page.ivCoverArt.safeClick("ui") {
            if (MusicPlayer.state.song == null) {
                toast(I18n.t("lyric_need_play"))
            } else {
                extras.enterLyricPage()
            }
        }
        page.btnPlayDisc.safeClick("ui") {
            if (MusicPlayer.state.song == null) playFromList(0) else MusicPlayer.toggle()
        }
        page.tvNowPlaying.safeClick("ui") {
            if (MusicPlayer.state.song == null) playFromList(0) else MusicPlayer.toggle()
        }
        page.btnPrev.safeClick("ui") {
            MusicPlayer.prev()
            ensureService()
        }
        page.btnNext.safeClick("ui") {
            MusicPlayer.next()
            ensureService()
        }
        page.tvMode.safeClick("ui") {
            val mode = MusicPlayer.cycleMode()
            toast(I18n.t("play_mode", mode.label))
        }
        page.sbProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                dragging = true
                val dur = MusicPlayer.state.durationMs
                page.tvPos.text = MusicPlayer.formatTime(dur * progress / 100)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {
                dragging = true
            }

            override fun onStopTrackingTouch(bar: SeekBar?) {
                val dur = MusicPlayer.state.durationMs
                val percent = bar?.progress ?: 0
                if (dur > 0) MusicPlayer.seekTo(dur * percent / 100)
                dragging = false
            }
        })
        page.sbVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (progress > 0) mutedVolume = progress
                MusicPlayer.setVolume(progress / 100f)
                tintVolume(progress)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit

            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        page.ivVolume.safeClick("ui") {
            val current = (MusicPlayer.currentVolume() * 100).toInt()
            val target = if (current > 0) 0 else mutedVolume.coerceAtLeast(30)
            page.sbVolume.progress = target
            MusicPlayer.setVolume(target / 100f)
            tintVolume(target)
        }
    }

    private fun playFromList(index: Int) {
        playList(lastResults, index)
    }

    /** v4.3.3：以指定列表作为播放队列（列表页与搜索页共用） */
    fun playList(list: List<Song>, index: Int) {
        if (list.isEmpty()) {
            toast(I18n.t("play_need_search"))
            return
        }
        lastResults = list
        val idx = index.coerceIn(0, list.lastIndex)
        ensureAudioPermission()
        runCatching { MusicPlayer.setQueue(list, idx, autoPlay = true) }
            .onFailure { toast(I18n.t("play_failed", it.message ?: it.javaClass.simpleName)) }
        ensureService()
    }

    private fun renderPlayer(state: MusicPlayer.State) {
        persistPlayback(state)
        val song = state.song
        page.tvNowPlaying.text = song?.title ?: I18n.t("now_playing")
        page.tvNowPlayingSub.text = when {
            song == null -> I18n.t("tap_to_play")
            song.artist.isBlank() -> song.sourceName
            else -> "${song.artist} · ${song.sourceName}"
        }
        runCatching {
            CoverLoader.load(
                activity,
                extras.coverOf(song),
                page.ivCoverArt,
                R.drawable.ic_music
            )
        }
        page.ivPlayState.setImageResource(
            if (state.playing) R.drawable.ic_pause else R.drawable.ic_play
        )
        page.tvMode.text = state.mode.label
        page.tvDur.text = MusicPlayer.formatTime(state.durationMs)
        if (!dragging) {
            page.sbProgress.progress = state.progressPercent
            page.tvPos.text = MusicPlayer.formatTime(state.positionMs)
        }
        if (state.preparing) setStatus(I18n.t("resolving_url"))
        state.message?.let { message ->
            setStatus(message)
            if (state.messageIsError) LogBus.warn("播放提示：$message")
        }
        if (state.playing || state.preparing) ensureService()
    }

    private fun ensureService() {
        if (serviceStarted) return
        serviceStarted = true
        runCatching { MusicPlayService.start(activity) }
            .onFailure { LogBus.warn("音乐前台服务启动失败：${it.message}") }
    }

    private fun tintVolume(progress: Int) {
        page.ivVolume.alpha = if (progress <= 0) 0.35f else 1f
    }

    // ------------------------------------------------------------------ 音源：管理面板

    private fun openSourceManager() {
        scope.launch {
            withContext(Dispatchers.IO) { ensureSourcesLoaded() }
            refreshSourceEntry()
            runCatching { managerDialog?.dismiss() }
            showSourceManager()
        }
    }

    private fun showSourceManager() {
        val binding = DialogSourceManagerBinding.inflate(LayoutInflater.from(activity))
        val dialog = AlertDialog.Builder(activity).setView(binding.root).create()
        val inflater = LayoutInflater.from(activity)

        fun refresh() {
            val groups = repo.grouped()
            val all = repo.all()
            val health = repo.loadHealth()
            val enabled = all.count { repo.isEnabled(it.id) }
            binding.tvSourceSummary.text = buildString {
                // v4.3.3 第⑥段：弹窗内摘要文案走 I18n
                append(I18n.t("src_dialog_sum_track_a")).append(groups[MusicSource.TRACK_A].orEmpty().size)
                append(I18n.t("src_dialog_sum_track_b")).append(groups[MusicSource.TRACK_B].orEmpty().size)
                append(I18n.t("src_dialog_sum_enabled")).append(enabled).append("/").append(all.size)
            }
            binding.llSourceList.removeAllViews()
            groups.forEach { (track, list) ->
                if (list.isEmpty()) return@forEach
                addTrackHeader(binding.llSourceList, track, list.size)
                list.forEach { source ->
                    val row = sourceRow(inflater, source, health[source.id]) { refresh() }
                    binding.llSourceList.addView(
                        row,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    )
                }
            }
        }

        refresh()

        // v4.3.3 第⑥段：弹窗标题与按钮文案走 I18n
        binding.tvSourceTitle.text = I18n.t("src_dialog_title")
        binding.btnOnlineImport.text = I18n.t("src_dialog_btn_online")
        binding.btnHealthCheck.text = I18n.t("src_dialog_btn_health")
        binding.btnImportLocal.text = I18n.t("src_dialog_btn_local")
        // v4.3.5：内置音源库入口
        binding.btnPresetLibrary.text =
            if (I18n.isEnglish()) "Built-in sources (" + PresetSources.all(activity).size + ")"
            else "内置音源库（" + PresetSources.all(activity).size + "）"
        binding.btnPresetLibrary.safeClick("ui") { openPresetLibrary() }
        binding.btnSourceClose.text = I18n.t("close_action")

        binding.btnOnlineImport.safeClick("ui") { openOnlineImport() }
        binding.btnImportLocal.safeClick("ui") {
            runCatching { importLauncher.launch("*/*") }
                .onFailure { toast(I18n.t("src_toast_picker_fail", it.message ?: "")) }
        }
        binding.btnHealthCheck.safeClick("ui") { openHealthDialog() }
        binding.btnSourceClose.safeClick("ui") { dialog.dismiss() }

        managerDialog = dialog
        dialog.setOnDismissListener { if (managerDialog === dialog) managerDialog = null }
        dialog.show()
    }

    /**
     * v4.3.5：内置音源库。
     * assets/lx/presets 里打包了经沙箱实测可初始化、且声明了 sources 的音乐源脚本，
     * 这里按需一键导入到本机音源列表（轨道B），导入后与本地 .js 导入完全等价。
     */
    private fun openPresetLibrary() {
        val ctx = activity
        val items = PresetSources.all(ctx)
        if (items.isEmpty()) {
            toast(if (I18n.isEnglish()) "No built-in sources" else "未找到内置音源")
            return
        }
        val list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        val scroll = android.widget.ScrollView(ctx).apply { addView(list) }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(
                if (I18n.isEnglish()) "Built-in sources (" + items.size + ")"
                else "内置音源库（" + items.size + "）"
            )
            .setView(scroll)
            .setNegativeButton(I18n.t("close_action"), null)
            .create()

        fun render() {
            list.removeAllViews()
            val existing = repo.custom().map { it.id }.toSet()
            items.forEach { item ->
                val key = "预设_" + item.id
                val imported = existing.contains(key)
                val tv = android.widget.TextView(ctx).apply {
                    text = if (imported) "✓ " + item.label() else item.label()
                    textSize = 13f
                    setTextColor(
                        ContextCompat.getColor(ctx, if (imported) R.color.accent else R.color.ink)
                    )
                    setPadding(dp(8), dp(10), dp(8), dp(10))
                    isClickable = true
                    background = ContextCompat.getDrawable(ctx, R.drawable.bg_topbar_item)
                }
                tv.safeClick("ui") {
                    if (imported) {
                        toast(if (I18n.isEnglish()) "Already imported" else "该音源已导入")
                    } else {
                        val bytes = PresetSources.read(ctx, item)
                        if (bytes == null) {
                            toast(if (I18n.isEnglish()) "Read failed" else "读取音源失败")
                        } else {
                            scope.launch {
                                repo.importFromBytes(key + ".js", bytes, origin = "内置音源库")
                                    .onSuccess {
                                        toast(
                                            if (I18n.isEnglish()) "Imported: " + item.name
                                            else "已导入：" + item.name
                                        )
                                        render()
                                    }
                                    .onFailure {
                                        toast(
                                            (if (I18n.isEnglish()) "Import failed: " else "导入失败：")
                                                + (it.message ?: "")
                                        )
                                    }
                            }
                        }
                    }
                }
                list.addView(tv)
            }
        }
        render()
        dialog.show()
    }

    /** v4.3.3：音源管理页的轨道分组标题（A/B/本机），A 轨附带「端点配置」入口。 */
    private fun addTrackHeader(parent: LinearLayout, track: String, count: Int) {
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(9), dp(2), dp(5))
        }
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val title = android.widget.TextView(activity).apply {
            // v4.3.3 第⑥段：分组标题与计数格式走 I18n
            text = I18n.t("src_track_count_format", MusicSource.trackLabel(track), count)
            setTextColor(ContextCompat.getColor(activity, R.color.ink))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        line.addView(title)
        if (track == MusicSource.TRACK_A) {
            val ep = android.widget.TextView(activity).apply {
                text = I18n.t("src_dialog_ep_config")
                setTextColor(ContextCompat.getColor(activity, R.color.accent))
                textSize = 11f
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = ContextCompat.getDrawable(activity, R.drawable.bg_pill)
            }
            ep.safeClick("ui") { openAggregateEndpoints() }
            line.addView(ep)
        }
        wrap.addView(line)
        val desc = android.widget.TextView(activity).apply {
            text = when (track) {
                MusicSource.TRACK_A -> I18n.t("src_dialog_desc_a")
                MusicSource.TRACK_B -> I18n.t("src_dialog_desc_b")
                else -> I18n.t("src_dialog_desc_local")
            }
            setTextColor(ContextCompat.getColor(activity, R.color.ink_tertiary))
            textSize = 10f
            setPadding(0, dp(2), 0, 0)
        }
        wrap.addView(desc)
        parent.addView(
            wrap,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    /** v4.3.3：轨道A 聚合端点配置（多端点排序 + 失效自动切换）。 */
    private fun openAggregateEndpoints() {
        val binding = DialogAggregateEndpointsBinding.inflate(LayoutInflater.from(activity))
        val dialog = AlertDialog.Builder(activity).setView(binding.root).create()
        binding.btnEpClose.safeClick("ui") { dialog.dismiss() }
        binding.btnEpResetAll.safeClick("ui") {
            AggregateEndpoints.resetAll(activity)
            renderEndpoints(binding)
            toast(I18n.t("src_toast_endpoints_restored"))
        }
        renderEndpoints(binding)
        dialog.show()
    }

    private fun renderEndpoints(binding: DialogAggregateEndpointsBinding) {
        val inflater = LayoutInflater.from(activity)
        binding.llEpList.removeAllViews()
        AggregateEndpoints.CHANNELS.forEach { ch ->
            val row = ItemEndpointRowBinding.inflate(inflater, binding.llEpList, false)
            val platform = when (AggregateEndpoints.platformOf(ch)) {
                "kw" -> "酷我"
                "wy" -> "网易云"
                "tx" -> "QQ音乐"
                else -> AggregateEndpoints.platformOf(ch)
            }
            val kind = if (AggregateEndpoints.isResolve(ch)) "取流" else "搜索"
            val list = AggregateEndpoints.endpoints(activity, ch)
            row.tvEpName.text = AggregateEndpoints.channelNo(ch).toString() + " · " + platform + " " + kind
            row.tvEpValue.text = if (list.isEmpty()) {
                "（未配置，点击「加备用端点」）"
            } else {
                list.mapIndexed { i, u -> (if (i == 0) "主用 " else "备用 " + i + " ") + u }.joinToString("\n")
            }
            row.tvEpCount.text = AggregateEndpoints.summary(activity, ch)
            row.btnEpEdit.safeClick("ui") {
                val input = android.widget.EditText(activity).apply {
                    setText(list.joinToString("\n"))
                    setHint("每行一个端点，可用 {kw} {id} {name} 占位符")
                    minLines = 4
                    maxLines = 8
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }
                AlertDialog.Builder(activity)
                    .setTitle("编辑端点顺序 · " + platform + " " + kind)
                    .setView(input)
                    .setPositiveButton("保存") { _, _ ->
                        val urls = input.text.toString().split("\n")
                            .map { it.trim() }.filter { it.isNotEmpty() }
                        if (urls.isEmpty()) {
                            toast(I18n.t("src_toast_keep_one_endpoint"))
                        } else {
                            AggregateEndpoints.setEndpoints(activity, ch, urls)
                            renderEndpoints(binding)
                            toast(I18n.t("src_toast_endpoints_saved", urls.size))
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            row.btnEpAdd.safeClick("ui") {
                val input = android.widget.EditText(activity).apply {
                    setHint("新的备用端点 URL")
                    setSingleLine()
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }
                AlertDialog.Builder(activity)
                    .setTitle("新增备用端点 · " + platform + " " + kind)
                    .setView(input)
                    .setPositiveButton("添加") { _, _ ->
                        val url = input.text.toString().trim()
                        if (url.isEmpty()) {
                            toast(I18n.t("src_toast_endpoint_empty"))
                        } else {
                            AggregateEndpoints.addEndpoint(activity, ch, url)
                            renderEndpoints(binding)
                            toast(I18n.t("src_toast_endpoint_added"))
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            row.btnEpReset.safeClick("ui") {
                AggregateEndpoints.reset(activity, ch)
                renderEndpoints(binding)
                toast(I18n.t("src_toast_endpoint_default_restored"))
            }
            binding.llEpList.addView(
                row.root,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            )
        }
    }

    private fun sourceRow(
        inflater: LayoutInflater,
        source: MusicSource,
        health: SourceHealth?,
        onRefresh: () -> Unit
    ): View {
        val row = ItemSourceRowBinding.inflate(inflater)
        row.tvRowTitle.text = source.displayName
        row.tvRowOrigin.text = when (source.track) {
            MusicSource.TRACK_A -> I18n.t("src_dialog_track_a")
            MusicSource.TRACK_B -> I18n.t("src_dialog_track_b")
            else -> I18n.t("src_dialog_track_local")
        }

        val meta = buildString {
            // v4.3.3：A 轨统一显示「上音内置音源」，不暴露具体平台名
            if (source.track == MusicSource.TRACK_A) {
                append(I18n.t("src_dialog_meta_aggregate"))
            }
            if (source.version.isNotBlank()) append("v").append(source.version).append(" · ")
            if (source.author.isNotBlank()) append(source.author).append(" · ")
            if (source.track != MusicSource.TRACK_A && source.supportedSources.isNotEmpty()) {
                append(I18n.t("src_dialog_meta_platform")).append(source.supportedSources.joinToString("/")).append(" · ")
            }
            if (source.qualities.isNotEmpty()) append(I18n.t("src_dialog_meta_quality")).append(source.qualities.joinToString("/"))
        }.trim().trimEnd('·').trim()
        row.tvRowMeta.text = meta.ifBlank {
            if (source.builtin) I18n.t("src_dialog_meta_native") else I18n.t("src_dialog_meta_unversioned")
        }

        val url = (source as? JsMusicSource)?.sourceUrl.orEmpty()
        if (url.isBlank()) {
            row.tvRowUrl.visibility = View.GONE
        } else {
            row.tvRowUrl.visibility = View.VISIBLE
            row.tvRowUrl.text = url
            row.tvRowUrl.safeClick("ui") { copyToClipboard(url) }
        }

        val enabled = repo.isEnabled(source.id)
        row.btnRowToggle.text = if (enabled) I18n.t("src_dialog_enabled") else I18n.t("src_dialog_disabled")
        row.btnRowToggle.safeClick("ui") {
            repo.setEnabled(source.id, !enabled)
            onRefresh()
        }

        row.btnRowUp.safeClick("ui") {
            repo.moveSourceWithinTrack(source.id, -1)
            onRefresh()
        }
        row.btnRowDown.safeClick("ui") {
            repo.moveSourceWithinTrack(source.id, 1)
            onRefresh()
        }

        // v4.3.3 第⑥段：行内删除按钮文案走 I18n
        row.btnRowDelete.text = I18n.t("delete_action")
        if (source.builtin) {
            row.btnRowDelete.visibility = View.GONE
        } else {
            row.btnRowDelete.visibility = View.VISIBLE
            row.btnRowDelete.safeClick("ui") {
                val ok = repo.deleteSource(source.id)
                repo.dropHealth(source.id)
                toast(if (ok) I18n.t("src_toast_source_deleted", source.displayName) else I18n.t("src_toast_source_delete_fail"))
                onRefresh()
            }
        }

        // v4.3.3 第⑥段：状态标签走 I18n
        val (label, colorRes) = when (health?.status) {
            SourceHealth.Status.OK -> I18n.t("src_state_ok") to R.color.ok
            SourceHealth.Status.WARN -> I18n.t("src_state_warn") to R.color.warn
            SourceHealth.Status.FAIL -> I18n.t("src_state_fail") to R.color.bad
            else -> I18n.t("src_state_unknown") to R.color.ink_tertiary
        }
        val detail = health?.detail?.takeIf { it.isNotBlank() }
        row.tvRowState.text = if (detail == null) label else label + " · " + detail
        row.tvRowState.setTextColor(ContextCompat.getColor(activity, colorRes))
        return row.root
    }

    // ------------------------------------------------------------------ 音源：在线导入

    private fun openOnlineImport() {
        val binding = DialogOnlineImportBinding.inflate(LayoutInflater.from(activity))
        val dialog = AlertDialog.Builder(activity).setView(binding.root).create()
        binding.btnImportClose.safeClick("ui") { dialog.dismiss() }
        binding.tvImportHint.text = I18n.t("src_import_hint_default")

        binding.llCatalogList.removeAllViews()
        val inflater = LayoutInflater.from(activity)
        OnlineCatalog.entries.forEach { entry ->
            val item = ItemCatalogEntryBinding.inflate(inflater, binding.llCatalogList, false)
            item.tvCatalogTitle.text = entry.title
            item.tvCatalogUrl.text = entry.rawUrl
            item.tvCatalogUrl.safeClick("ui") { copyToClipboard(entry.rawUrl) }
            item.btnCatalogRaw.safeClick("ui") { startImport(binding, entry.rawUrl, entry.title) }
            item.btnCatalogProxy.safeClick("ui") { startImport(binding, entry.proxyUrl, entry.title) }
            binding.llCatalogList.addView(
                item.root,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            )
        }

        binding.btnDoImport.safeClick("ui") {
            val url = binding.etImportUrl.text?.toString()?.trim().orEmpty()
            startImport(binding, url, "")
        }

        importDialog = dialog
        dialog.setOnDismissListener { if (importDialog === dialog) importDialog = null }
        dialog.show()
    }

    private fun startImport(binding: DialogOnlineImportBinding, url: String, title: String) {
        if (url.isBlank()) {
            binding.tvImportHint.text = I18n.t("src_import_hint_input")
            return
        }
        binding.tvImportHint.text = I18n.t("src_import_hint_downloading")
        binding.btnDoImport.isEnabled = false
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                repo.importFromUrl(url, title)
            }
            binding.btnDoImport.isEnabled = true
            binding.tvImportHint.text = result.message
            if (result.ok) {
                toast(result.message)
                sourcesLoaded = false
                withContext(Dispatchers.IO) { ensureSourcesLoaded() }
                refreshSourceEntry()
            }
        }
    }

    private fun importLocalFile(uri: Uri) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val name = queryDisplayName(uri) ?: "custom_${System.currentTimeMillis()}.js"
                    val bytes = activity.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("无法读取所选文件")
                    repo.importFromBytes(name, bytes, origin = "本地文件").getOrThrow()
                }
            }
            result.fold(
                onSuccess = { toast(I18n.t("src_toast_import_ok", it.displayName)) },
                onFailure = { toast(I18n.t("src_toast_import_fail", it.message ?: I18n.t("src_toast_script_unavailable"))) }
            )
            if (result.isSuccess) {
                sourcesLoaded = false
                withContext(Dispatchers.IO) { ensureSourcesLoaded() }
                refreshSourceEntry()
                runCatching { managerDialog?.dismiss() }
                openSourceManager()
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()

    // ------------------------------------------------------------------ 音源：可用性检测

    private fun openHealthDialog() {
        scope.launch {
            withContext(Dispatchers.IO) { ensureSourcesLoaded() }
            runCatching { healthDialog?.dismiss() }
            showHealthDialog()
        }
    }

    private fun showHealthDialog() {
        val binding = DialogSourceHealthBinding.inflate(LayoutInflater.from(activity))
        val dialog = AlertDialog.Builder(activity).setView(binding.root).create()
        binding.btnHealthClose.safeClick("ui") { dialog.dismiss() }
        binding.btnRecheck.safeClick("ui") { runHealthCheck(binding) }
        healthDialog = dialog
        dialog.setOnDismissListener { if (healthDialog === dialog) healthDialog = null }
        dialog.show()

        renderHealth(binding)
        if (repo.loadHealth().isEmpty()) runHealthCheck(binding)
    }

    /** 从自检详情里提炼失败类别：超时 / 接口错误码 / 返回 HTML / 无版权 */
    private fun healthKind(detail: String?): String? {
        val s = detail.orEmpty()
        return when {
            s.contains("超时") -> "超时"
            s.contains("返回 HTML") -> "返回HTML"
            s.contains("无版权") -> "无版权"
            s.contains("接口错误码") -> "接口错误码" + s.substringAfter("接口错误码").trim().take(3)
            else -> null
        }
    }

    private fun renderHealth(binding: DialogSourceHealthBinding) {
        val health = repo.loadHealth()
        binding.llHealthList.removeAllViews()
        val inflater = LayoutInflater.from(activity)
        val groups = repo.grouped()
        groups.forEach { (track, list) ->
            if (list.isEmpty()) return@forEach
            val okCount = list.count { health[it.id]?.status == SourceHealth.Status.OK }
            val warnCount = list.count { health[it.id]?.status == SourceHealth.Status.WARN }
            val failCount = list.count { health[it.id]?.status == SourceHealth.Status.FAIL }
            val head = android.widget.TextView(activity).apply {
                text = buildString {
                    append(MusicSource.trackLabel(track))
                    append(" · 可用 ").append(okCount).append("/").append(list.size)
                    if (warnCount > 0) append(" · 异常 ").append(warnCount)
                    if (failCount > 0) append(" · 失效 ").append(failCount)
                }
                setTextColor(ContextCompat.getColor(activity, R.color.ink))
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(2), dp(8), dp(2), dp(4))
            }
            binding.llHealthList.addView(
                head,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            list.forEach { source ->
                val record = health[source.id]
                val row = ItemHealthRowBinding.inflate(inflater, binding.llHealthList, false)
                row.tvHealthName.text = source.displayName
                // v4.3.3：状态后附带失败类别，避免只显示「失效」看不出原因
                val kind = healthKind(record?.detail)
                val (label, colorRes) = when (record?.status) {
                    SourceHealth.Status.OK -> "可用" to R.color.ok
                    SourceHealth.Status.WARN -> (if (kind != null) "异常（$kind）" else "异常") to R.color.warn
                    SourceHealth.Status.FAIL -> (if (kind != null) "失效（$kind）" else "失效") to R.color.bad
                    else -> "未检测" to R.color.ink_tertiary
                }
                row.tvHealthStatus.text = label
                row.tvHealthStatus.setTextColor(ContextCompat.getColor(activity, colorRes))
                row.tvHealthDot.background = dot(colorRes)
                row.tvHealthDetail.text = record?.detail?.takeIf { it.isNotBlank() } ?: "尚未检测"
                binding.llHealthList.addView(
                    row.root,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(4) }
                )
            }
        }
        val latest = health.values.maxOfOrNull { it.updatedAt } ?: 0L
        binding.tvHealthUpdated.text = if (latest <= 0L) {
            "尚未检测 · 点「重新检测全部」开始"
        } else {
            "状态更新于 " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(latest))
        }
    }

    /**
     * 音源可用性检测（v4.3.2 重做）。
     *
     * 旧实现逐个串行检测：导入的 lx 源每个都要在 WebView 里加载脚本，失败路径最长 ~35s，
     * 5 个源串行就会长期停在「检测中…」（issue 截图即此现象），用户只能判定为「音源全部不可用」。
     * 现改为：内置源 + 导入源并发（最多 4 路并行），每完成一个立刻刷新列表，
     * 单个源异常只影响自己那一行，不阻塞其它源。
     */
    private fun runHealthCheck(binding: DialogSourceHealthBinding) {
        if (!binding.btnRecheck.isEnabled) return
        binding.btnRecheck.isEnabled = false
        binding.btnRecheck.text = I18n.t("src_health_checking")
        scope.launch {
            val sources = withContext(Dispatchers.IO) {
                ensureSourcesLoaded()
                repo.all()
            }
            if (sources.isEmpty()) {
                binding.btnRecheck.isEnabled = true
                binding.btnRecheck.text = I18n.t("src_health_recheck")
                binding.tvHealthUpdated.text = I18n.t("src_health_none")
                toast(I18n.t("src_health_none"))
                return@launch
            }
            var done = 0
            binding.tvHealthUpdated.text = I18n.t("src_health_progress", sources.size)
            coroutineScope {
                val gate = Semaphore(4)
                sources.forEach { source ->
                    launch(Dispatchers.IO) {
                        gate.withPermit {
                            val pair = runCatching { source.checkHealth() }
                                .getOrElse { false to (it.message ?: "检测异常") }
                            val record = SourceHealth(
                                sourceId = source.id,
                                name = source.displayName,
                                status = healthStatusOf(pair.first, pair.second),
                                detail = pair.second,
                                updatedAt = System.currentTimeMillis()
                            )
                            runCatching { repo.updateHealth(record) }
                            withContext(Dispatchers.Main) {
                                done++
                                binding.tvHealthUpdated.text =
                                    "已完成 " + done + "/" + sources.size + "：" + source.displayName
                                renderHealth(binding)
                            }
                        }
                    }
                }
            }
            binding.btnRecheck.isEnabled = true
            binding.btnRecheck.text = I18n.t("src_health_recheck")
            renderHealth(binding)
            toast(I18n.t("src_health_done", sources.size))
        }
    }

    private fun healthStatusOf(ok: Boolean, detail: String): SourceHealth.Status = when {
        !ok -> SourceHealth.Status.FAIL
        detail.contains("未声明") || detail.contains("无响应") || detail.contains("取不到") ->
            SourceHealth.Status.WARN
        else -> SourceHealth.Status.OK
    }

    // ------------------------------------------------------------------ 工具

    private fun ensureSourcesLoaded() {
        if (sourcesLoaded) return
        runCatching { repo.loadAll() }
            .onFailure { LogBus.warn("加载音源失败：${it.message}") }
        sourcesLoaded = true
    }

    private fun refreshSourceEntry() {
        val all = repo.all()
        val enabled = all.count { repo.isEnabled(it.id) }
        // v4.3.3：顶栏不再显示音源计数（音源管理入口改为长按顶栏右侧图标按钮）
        LogBus.info("音源就绪：可用 $enabled / 共 ${all.size}")
    }

    private fun ensureAudioPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.READ_MEDIA_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted || audioPermRequested) return
        audioPermRequested = true
        runCatching {
            activity.requestPermissions(arrayOf(Manifest.permission.READ_MEDIA_AUDIO), 4301)
        }
    }

    private fun setStatus(text: String) {
        page.tvMusicStatus.text = text
    }

    private fun dot(colorRes: Int): Drawable {
        val size = dp(10)
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(activity, colorRes))
            setSize(size, size)
        }
    }

    private fun copyToClipboard(text: String) {
        runCatching {
            val manager = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            manager.setPrimaryClip(android.content.ClipData.newPlainText("music_source_url", text))
            toast(I18n.t("src_toast_link_copied"))
        }
    }

    /**
     * v4.3.2 音乐模块全局兜底：任何 UI 入口抛出的异常都不得冒泡成进程崩溃。
     *
     * 触发场景（issue 反馈「点搜索结果闪退」）：解析音源、创建播放器、弹窗渲染、
     * 权限请求等环节在特定机型/特定源上会抛 RuntimeException，
     * 原先直接运行在点击回调里会直接把进程带崩；这里统一捕获并给出可见提示。
     */
    private inline fun guard(tag: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            val reason = t.message ?: t.javaClass.simpleName
            MusicSourceErrors.last = "音乐模块异常[$tag]：" + reason
            runCatching { LogBus.error("音乐模块异常[$tag]：" + reason) }
            runCatching { toast(I18n.t("guard_failed", tag, reason)) }
        }
    }

    /** 统一的点击入口：把回调包进 [guard]，异常只提示不崩溃 */
    private fun View.safeClick(tag: String, action: () -> Unit) {
        setOnClickListener { guard(tag) { action() } }
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
