package com.shangyin.auto.music

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.shangyin.auto.R
import com.shangyin.auto.databinding.ActivityMainBinding
import com.shangyin.auto.databinding.ItemSongBinding
import com.shangyin.auto.util.LogBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * v4.3.0 音乐模块：界面控制器。
 *
 * 职责边界（严格不触碰既有自动化链路）：
 * - 底部导航：把原有主界面整体作为「首页」，右侧新增「音乐」页，仅切换 visibility；
 * - 顶部搜索栏：关键词搜索歌曲（内置音源 + 启用的自定义音源）；
 * - 音乐页底部中央播放控件：未播放时显示歌名文字，点一下切成圆形播放/暂停按钮（对齐参考样式）；
 * - 音源管理：查看、导入 .js、启用/停用、删除；加载与解析全部在工作线程，异常只做可见提示。
 */
class MusicHub(
    private val activity: AppCompatActivity,
    private val b: ActivityMainBinding
) {

    private val repo = SourceRepository(activity)
    private val playback = MusicPlayback(activity)
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var sourcesLoaded = false
    private var selectedSong: Song? = null
    private var lastResults: List<Song> = emptyList()
    private var sourceDialog: AlertDialog? = null
    private var lastStatus: String = ""
    /** 读取本地音频权限只主动申请一次，避免反复打扰 */
    private var audioPermRequested = false

    private val importLauncher = activity.registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) { importFromUri(uri) }
            result.fold(
                onSuccess = { src ->
                    toast(
                        if (src.loadOk) "已导入：${src.displayName}"
                        else "已导入，但脚本加载失败：${src.loadError ?: "未知原因"}"
                    )
                },
                onFailure = { toast("导入失败：${it.message ?: "无法读取脚本"}") }
            )
            refreshSourceEntry()
            showSourceManager()
        }
    }

    fun install() {
        switchTab(TAB_HOME)
        setupSearch()
        setupPlayer()
        b.musicPage.tvNowPlaying.text = "暂无播放 · 搜索后点歌"
        setStatus("输入关键词搜索，点选歌曲即可播放")
        scope.launch {
            withContext(Dispatchers.IO) { ensureSourcesLoaded() }
            refreshSourceEntry()
        }
    }

    fun destroy() {
        runCatching { sourceDialog?.dismiss() }
        sourceDialog = null
        playback.release()
        scope.cancel()
    }

    // ------------------------------------------------------------------ 底部导航

    private fun setupNav() {
        // 已在 switchTab 中绑定点击，这里保留占位以便后续扩展
    }

    private fun switchTab(tab: Int) {
        val home = tab == TAB_HOME
        b.homeContent.visibility = if (home) View.VISIBLE else View.GONE
        b.musicPage.root.visibility = if (home) View.GONE else View.VISIBLE

        val brandDark = ContextCompat.getColor(activity, R.color.brand_dark)
        val tertiary = ContextCompat.getColor(activity, R.color.ink_tertiary)

        b.bottomNav.ivNavHome.imageTintList = ColorStateList.valueOf(if (home) brandDark else tertiary)
        b.bottomNav.tvNavHome.setTextColor(if (home) brandDark else tertiary)
        b.bottomNav.tvNavHome.setTypeface(null, if (home) Typeface.BOLD else Typeface.NORMAL)

        b.bottomNav.musicCircle.background = ContextCompat.getDrawable(
            activity, if (home) R.drawable.bg_nav_item_on else R.drawable.bg_circle_play
        )
        b.bottomNav.ivNavMusic.imageTintList =
            ColorStateList.valueOf(if (home) brandDark else Color.WHITE)
        b.bottomNav.tvNavMusic.setTextColor(if (home) tertiary else brandDark)
        b.bottomNav.tvNavMusic.setTypeface(null, if (home) Typeface.NORMAL else Typeface.BOLD)

        b.bottomNav.navHome.setOnClickListener { switchTab(TAB_HOME) }
        b.bottomNav.navMusic.setOnClickListener { switchTab(TAB_MUSIC) }
    }

    // ------------------------------------------------------------------ 搜索

    private fun setupSearch() {
        setupNav()
        b.searchBar.btnSearch.setOnClickListener { performSearch() }
        b.searchBar.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch()
                true
            } else {
                false
            }
        }
        b.searchBar.btnSources.setOnClickListener { showSourceManager() }
        refreshSourceEntry()
    }

    private fun performSearch() {
        val keyword = b.searchBar.etSearch.text?.toString()?.trim().orEmpty()
        if (keyword.isEmpty()) {
            toast("请输入搜索关键词")
            return
        }
        ensureAudioPermission()
        switchTab(TAB_MUSIC)
        setStatus("正在搜索「$keyword」…")
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { repo.searchAll(keyword) }
            lastResults = outcome.songs
            renderResults(outcome.songs, keyword, outcome.note)
        }
    }

    /** 申请读取本地音频权限（仅影响「本机音乐」音源；失败或拒绝时在线音源仍可用） */
    private fun ensureAudioPermission() {
        runCatching {
            val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_AUDIO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            val granted = ContextCompat.checkSelfPermission(activity, perm) ==
                PackageManager.PERMISSION_GRANTED
            if (granted || audioPermRequested) return
            audioPermRequested = true
            ActivityCompat.requestPermissions(activity, arrayOf(perm), REQ_AUDIO)
        }.onFailure {
            LogBus.warn("读取本地音频权限申请失败：${it.message ?: "未知原因"}")
        }
    }

    private fun renderResults(songs: List<Song>, keyword: String, note: String?) {
        val container = b.musicPage.llSearchResult
        container.removeAllViews()
        val inflater = LayoutInflater.from(activity)
        songs.forEach { song ->
            val item = ItemSongBinding.inflate(inflater, container, false)
            item.tvSongTitle.text = song.title
            item.tvSongArtist.text = song.subtitle
            item.tvSongTag.text = song.sourceName
            item.root.setOnClickListener { selectSong(song) }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(8)
            container.addView(item.root, lp)
        }
        when {
            songs.isNotEmpty() && !note.isNullOrBlank() -> setStatus("找到 ${songs.size} 首 · $note")
            songs.isNotEmpty() -> setStatus("找到 ${songs.size} 首，点歌后按底部按钮播放")
            else -> setStatus(note ?: "没有搜到「$keyword」，换个关键词试试")
        }
    }

    // ------------------------------------------------------------------ 播放控件

    private fun setupPlayer() {
        playback.onChange = { song, playing, error -> updatePlayerUi(song, playing, error) }
        b.musicPage.tvNowPlaying.setOnClickListener {
            val target = selectedSong ?: lastResults.firstOrNull()
            startPlay(target)
        }
        b.musicPage.btnPlayDisc.setOnClickListener {
            if (playback.current == null) {
                startPlay(selectedSong ?: lastResults.firstOrNull())
            } else {
                playback.toggle()
            }
        }
    }

    private fun selectSong(song: Song) {
        selectedSong = song
        b.musicPage.tvNowPlaying.text = song.title
        showTextMode()
        val artist = if (song.artist.isBlank()) "" else " - ${song.artist}"
        setStatus("已选：${song.title}$artist，点底部按钮播放")
    }

    private fun startPlay(song: Song?) {
        if (song == null) {
            toast("先搜索并点选一首歌")
            return
        }
        selectedSong = song
        setStatus("正在解析播放地址…")
        scope.launch {
            val url = withContext(Dispatchers.IO) { repo.resolve(song) }
            if (url.isNullOrBlank()) {
                showTextMode()
                setStatus(repo.lastResolveError ?: "解析播放地址失败")
                return@launch
            }
            val ok = playback.play(song, url)
            if (ok) {
                b.musicPage.tvDiscTitle.text = song.title
                showDiscMode()
            } else {
                showTextMode()
            }
        }
    }

    private fun showTextMode() {
        b.musicPage.tvNowPlaying.visibility = View.VISIBLE
        b.musicPage.playerDisc.visibility = View.GONE
    }

    private fun showDiscMode() {
        b.musicPage.tvNowPlaying.visibility = View.GONE
        b.musicPage.playerDisc.visibility = View.VISIBLE
    }

    private fun updatePlayerUi(song: Song?, playing: Boolean, error: String?) {
        song?.let { b.musicPage.tvDiscTitle.text = it.title }
        b.musicPage.ivPlayState.setImageResource(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play
        )
        when {
            error != null -> {
                showTextMode()
                setStatus(error)
            }
            playing -> {
                showDiscMode()
                setStatus("正在播放：${song?.title ?: ""}")
            }
            else -> setStatus("已暂停：${song?.title ?: ""}")
        }
    }

    private fun setStatus(text: String) {
        lastStatus = text
        b.musicPage.tvMusicStatus.text = text
    }

    // ------------------------------------------------------------------ 音源管理

    private fun ensureSourcesLoaded() {
        if (sourcesLoaded) return
        repo.loadAll()
        sourcesLoaded = true
        repo.jsSources().forEach { src ->
            if (!src.loadOk) {
                LogBus.warn("自定义音源加载失败（${src.file.name}）：${src.loadError ?: "未知原因"}")
            }
        }
    }

    private fun refreshSourceEntry() {
        val enabledJs = repo.jsSources().count { repo.isEnabled(it.id) }
        b.searchBar.btnSources.text = if (enabledJs > 0) "音源 $enabledJs" else "音源"
    }

    private fun showSourceManager() {
        runCatching { sourceDialog?.dismiss() }
        sourceDialog = null
        scope.launch {
            withContext(Dispatchers.IO) { ensureSourcesLoaded() }
            refreshSourceEntry()
            val dialog = buildSourceDialog()
            sourceDialog = dialog
            dialog.show()
        }
    }

    private fun importFromUri(uri: Uri): Result<JsMusicSource> = runCatching {
        val name = queryDisplayName(uri) ?: "custom_${System.currentTimeMillis()}.js"
        val bytes = activity.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("无法读取所选文件")
        if (bytes.size > 512 * 1024) throw IllegalStateException("脚本超过 512KB，已阻止导入")
        repo.importSource(name, bytes).getOrThrow()
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()

    private fun buildSourceDialog(): AlertDialog {
        val ctx = activity
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(6), dp(18), dp(6))
        }
        root.addView(
            noticeText(
                "自定义音源遵循洛雪音乐 .js 规范：脚本导出 name / version / author 与 musicUrl 处理器，" +
                    "播放时由脚本解析出播放地址。内置音源默认可用，导入的音源可启用、停用或删除。"
            )
        )

        repo.builtinSources().forEach { src ->
            val subtitle = when (src.id) {
                "builtin_local" -> "内置 · 扫描本机音频库，直接播放本地文件"
                else -> "内置 · 在线检索并返回可直接播放的试听地址"
            }
            root.addView(sourceRow(src, subtitle, deletable = false))
        }

        val jsSources = repo.jsSources()
        if (jsSources.isEmpty()) {
            root.addView(noticeText("还没有导入自定义音源。"))
        } else {
            jsSources.forEach { src ->
                val meta = buildString {
                    append("自定义 .js")
                    if (src.version.isNotBlank()) append(" · v").append(src.version)
                    if (src.author.isNotBlank()) append(" · ").append(src.author)
                    append(if (src.loadOk) " · 已加载" else " · 加载失败：${src.loadError ?: "未知原因"}")
                }
                root.addView(sourceRow(src, meta, deletable = true))
            }
        }

        val importRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(4))
        }
        importRow.addView(pillButton("导入 .js 音源") {
            runCatching { sourceDialog?.dismiss() }
            sourceDialog = null
            importLauncher.launch("*/*")
        })
        importRow.addView(pillButton("重新加载全部音源") {
            scope.launch {
                withContext(Dispatchers.IO) {
                    sourcesLoaded = false
                    ensureSourcesLoaded()
                }
                refreshSourceEntry()
                showSourceManager()
            }
        })
        root.addView(importRow)

        val scroll = ScrollView(ctx).apply {
            addView(root)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(380)
            )
        }
        return AlertDialog.Builder(ctx)
            .setTitle("自定义音源")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .create()
    }

    private fun sourceRow(src: MusicSource, subtitle: String, deletable: Boolean): View {
        val ctx = activity
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val title = TextView(ctx).apply {
            text = src.displayName
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(ctx, R.color.ink))
        }
        val sub = TextView(ctx).apply {
            text = subtitle
            textSize = 11f
            setTextColor(ContextCompat.getColor(ctx, R.color.ink_secondary))
            setPadding(0, dp(2), 0, dp(5))
        }
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val enabled = repo.isEnabled(src.id)
        row.addView(pillButton(if (enabled) "已启用 · 点击停用" else "已停用 · 点击启用") {
            repo.setEnabled(src.id, !enabled)
            refreshSourceEntry()
            showSourceManager()
        })
        if (deletable) {
            row.addView(pillButton("删除") {
                val ok = repo.deleteSource(src.id)
                refreshSourceEntry()
                toast(if (ok) "已删除：${src.displayName}" else "删除失败")
                showSourceManager()
            })
        }
        wrap.addView(title)
        wrap.addView(sub)
        wrap.addView(row)
        return wrap
    }

    private fun noticeText(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 12f
        setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
        setPadding(0, dp(4), 0, dp(6))
    }

    private fun pillButton(text: String, onClick: () -> Unit): TextView {
        val ctx = activity
        return TextView(ctx).apply {
            this.text = text
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(ctx, R.color.brand_dark))
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_pill)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            isClickable = true
            isFocusable = true
            setOnClickListener { runCatching { onClick() } }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    companion object {
        private const val TAB_HOME = 0
        private const val TAB_MUSIC = 1
        private const val REQ_AUDIO = 4201
    }
}
