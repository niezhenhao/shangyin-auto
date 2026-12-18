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
import com.shangyin.auto.databinding.DialogOnlineImportBinding
import com.shangyin.auto.databinding.DialogSourceHealthBinding
import com.shangyin.auto.databinding.DialogSourceManagerBinding
import com.shangyin.auto.databinding.ItemCatalogEntryBinding
import com.shangyin.auto.databinding.ItemHealthRowBinding
import com.shangyin.auto.databinding.ItemSongBinding
import com.shangyin.auto.databinding.ItemSourceRowBinding
import com.shangyin.auto.util.LogBus
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
    private val b: ActivityMainBinding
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
            runCatching { toast("音乐模块异常：" + reason) }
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

    private val playerListener: (MusicPlayer.State) -> Unit = { state -> renderPlayer(state) }

    private val importLauncher = activity.registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) importLocalFile(uri)
    }

    // ------------------------------------------------------------------ 生命周期

    fun install() {
        setupNav()
        setupSearch()
        setupPlayerControls()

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
        b.musicPage.sbVolume.progress = (MusicPlayer.currentVolume() * 100).toInt()
        tintVolume(b.musicPage.sbVolume.progress)
        MusicPlayer.addListener(playerListener)

        switchTab(TAB_HOME)
        scope.launch {
            withContext(Dispatchers.IO) { ensureSourcesLoaded() }
            refreshSourceEntry()
            renderPlayer(MusicPlayer.state)
        }
    }

    fun destroy() {
        runCatching { MusicPlayer.removeListener(playerListener) }
        runCatching { managerDialog?.dismiss() }
        runCatching { importDialog?.dismiss() }
        runCatching { healthDialog?.dismiss() }
        managerDialog = null
        importDialog = null
        healthDialog = null
        scope.cancel()
    }

    // ------------------------------------------------------------------ 顶部导航

    private fun setupNav() {
        b.bottomNav.navHome.setOnClickListener { switchTab(TAB_HOME) }
        b.bottomNav.navMusic.setOnClickListener { switchTab(TAB_MUSIC) }
    }

    private fun switchTab(tab: Int) {
        val home = tab == TAB_HOME
        b.homeContent.visibility = if (home) View.VISIBLE else View.GONE
        b.musicPage.root.visibility = if (home) View.GONE else View.VISIBLE

        val activeColor = ContextCompat.getColor(activity, R.color.brand)
        val idleColor = ContextCompat.getColor(activity, R.color.ink_tertiary)
        b.bottomNav.ivNavHome.setColorFilter(if (home) activeColor else idleColor)
        b.bottomNav.tvNavHome.setTextColor(if (home) activeColor else idleColor)
        b.bottomNav.tvNavHome.setTypeface(null, if (home) Typeface.BOLD else Typeface.NORMAL)
        b.bottomNav.ivNavMusic.setColorFilter(if (home) idleColor else activeColor)
        b.bottomNav.tvNavMusic.setTextColor(if (home) idleColor else activeColor)
        b.bottomNav.tvNavMusic.setTypeface(null, if (home) Typeface.NORMAL else Typeface.BOLD)
    }

    // ------------------------------------------------------------------ 搜索

    private fun setupSearch() {
        b.musicPage.btnSearch.setOnClickListener { performSearch() }
        b.musicPage.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch()
                true
            } else {
                false
            }
        }
        b.musicPage.btnSources.setOnClickListener { openSourceManager() }
    }

    private fun performSearch() {
        val keyword = b.musicPage.etSearch.text?.toString()?.trim().orEmpty()
        if (keyword.isEmpty()) {
            toast("请输入搜索关键词")
            return
        }
        ensureAudioPermission()
        setStatus("正在搜索「$keyword」…")
        b.musicPage.svSearchResult.visibility = View.VISIBLE
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                ensureSourcesLoaded()
                repo.searchAll(keyword)
            }
            lastResults = outcome.songs
            renderResults(outcome.songs, keyword, outcome.note)
        }
    }

    private fun renderResults(songs: List<Song>, keyword: String, note: String) {
        val container = b.musicPage.llSearchResult
        container.removeAllViews()
        if (songs.isEmpty()) {
            setStatus(if (note.isBlank()) "没有搜到「$keyword」，换个关键词或换音源试试" else note)
            return
        }
        setStatus("「$keyword」共 ${songs.size} 首 · 点一下即可播放")
        val inflater = LayoutInflater.from(activity)
        songs.forEachIndexed { index, song ->
            val item = ItemSongBinding.inflate(inflater, container, false)
            item.tvSongTitle.text = song.title
            item.tvSongArtist.text = if (song.artist.isBlank()) "未知歌手" else song.artist
            item.tvSongTag.text = song.sourceName
            item.root.setOnClickListener { playFromList(index) }
            container.addView(
                item.root,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            )
        }
        if (note.isNotBlank()) LogBus.warn("音乐搜索提示：$note")
    }

    // ------------------------------------------------------------------ 播放

    private fun setupPlayerControls() {
        b.musicPage.btnPlayDisc.setOnClickListener {
            if (MusicPlayer.state.song == null) playFromList(0) else MusicPlayer.toggle()
        }
        b.musicPage.tvNowPlaying.setOnClickListener {
            if (MusicPlayer.state.song == null) playFromList(0) else MusicPlayer.toggle()
        }
        b.musicPage.btnPrev.setOnClickListener {
            MusicPlayer.prev()
            ensureService()
        }
        b.musicPage.btnNext.setOnClickListener {
            MusicPlayer.next()
            ensureService()
        }
        b.musicPage.tvMode.setOnClickListener {
            val mode = MusicPlayer.cycleMode()
            toast("播放模式：${mode.label}")
        }
        b.musicPage.sbProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                dragging = true
                val dur = MusicPlayer.state.durationMs
                b.musicPage.tvPos.text = MusicPlayer.formatTime(dur * progress / 100)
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
        b.musicPage.sbVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (progress > 0) mutedVolume = progress
                MusicPlayer.setVolume(progress / 100f)
                tintVolume(progress)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit

            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        b.musicPage.ivVolume.setOnClickListener {
            val current = (MusicPlayer.currentVolume() * 100).toInt()
            val target = if (current > 0) 0 else mutedVolume.coerceAtLeast(30)
            b.musicPage.sbVolume.progress = target
            MusicPlayer.setVolume(target / 100f)
            tintVolume(target)
        }
    }

    private fun playFromList(index: Int) {
        if (lastResults.isEmpty()) {
            toast("先搜索歌曲，再点歌播放")
            return
        }
        val idx = index.coerceIn(0, lastResults.lastIndex)
        ensureAudioPermission()
        runCatching { MusicPlayer.setQueue(lastResults, idx, autoPlay = true) }
            .onFailure { toast("播放失败：" + (it.message ?: it.javaClass.simpleName)) }
        ensureService()
    }

    private fun renderPlayer(state: MusicPlayer.State) {
        val song = state.song
        b.musicPage.tvNowPlaying.text = song?.title ?: "未在播放"
        b.musicPage.tvNowPlayingSub.text = when {
            song == null -> "搜索后点歌即可播放"
            song.artist.isBlank() -> song.sourceName
            else -> "${song.artist} · ${song.sourceName}"
        }
        b.musicPage.ivPlayState.setImageResource(
            if (state.playing) R.drawable.ic_pause else R.drawable.ic_play
        )
        b.musicPage.tvMode.text = state.mode.label
        b.musicPage.tvDur.text = MusicPlayer.formatTime(state.durationMs)
        if (!dragging) {
            b.musicPage.sbProgress.progress = state.progressPercent
            b.musicPage.tvPos.text = MusicPlayer.formatTime(state.positionMs)
        }
        if (state.preparing) setStatus("正在解析播放地址…")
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
        b.musicPage.ivVolume.alpha = if (progress <= 0) 0.35f else 1f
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

        val all = repo.all()
        val enabled = all.count { repo.isEnabled(it.id) }
        val health = repo.loadHealth()
        binding.tvSourceSummary.text = "共 ${all.size} 个音源 · 已启用 $enabled 个"

        binding.llSourceList.removeAllViews()
        val inflater = LayoutInflater.from(activity)
        all.forEach { source ->
            val row = sourceRow(inflater, source, health[source.id], dialog)
            binding.llSourceList.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            )
        }

        binding.btnOnlineImport.setOnClickListener { openOnlineImport() }
        binding.btnImportLocal.setOnClickListener {
            runCatching { importLauncher.launch("*/*") }
                .onFailure { toast("无法打开文件选择器：${it.message}") }
        }
        binding.btnHealthCheck.setOnClickListener { openHealthDialog() }
        binding.btnSourceClose.setOnClickListener { dialog.dismiss() }

        managerDialog = dialog
        dialog.setOnDismissListener { if (managerDialog === dialog) managerDialog = null }
        dialog.show()
    }

    private fun sourceRow(
        inflater: LayoutInflater,
        source: MusicSource,
        health: SourceHealth?,
        dialog: AlertDialog
    ): View {
        val row = ItemSourceRowBinding.inflate(inflater)
        row.tvRowTitle.text = source.displayName
        row.tvRowOrigin.text = "来源：" + source.origin

        val meta = buildString {
            if (source.version.isNotBlank()) append("v").append(source.version).append(" · ")
            if (source.author.isNotBlank()) append(source.author).append(" · ")
            if (source.supportedSources.isNotEmpty()) {
                append("平台 ").append(source.supportedSources.joinToString("/")).append(" · ")
            }
            if (source.qualities.isNotEmpty()) append("音质 ").append(source.qualities.joinToString("/"))
        }.trim().trimEnd('·').trim()
        row.tvRowMeta.text = meta.ifBlank { if (source.builtin) "原生实现 · 内置音源" else "未声明版本信息" }

        val url = (source as? JsMusicSource)?.sourceUrl.orEmpty()
        if (url.isBlank()) {
            row.tvRowUrl.visibility = View.GONE
        } else {
            row.tvRowUrl.visibility = View.VISIBLE
            row.tvRowUrl.text = url
            row.tvRowUrl.setOnClickListener { copyToClipboard(url) }
        }

        val enabled = repo.isEnabled(source.id)
        row.btnRowToggle.text = if (enabled) "已启用" else "已停用"
        row.btnRowToggle.setOnClickListener {
            repo.setEnabled(source.id, !enabled)
            dialog.dismiss()
            openSourceManager()
        }

        if (source.builtin) {
            row.btnRowDelete.visibility = View.GONE
        } else {
            row.btnRowDelete.visibility = View.VISIBLE
            row.btnRowDelete.setOnClickListener {
                val ok = repo.deleteSource(source.id)
                repo.dropHealth(source.id)
                toast(if (ok) "已删除音源：${source.displayName}" else "删除失败，文件可能已被占用")
                dialog.dismiss()
                openSourceManager()
            }
        }

        val (label, colorRes) = when (health?.status) {
            SourceHealth.Status.OK -> "可用" to R.color.ok
            SourceHealth.Status.WARN -> "异常" to R.color.warn
            SourceHealth.Status.FAIL -> "失效" to R.color.bad
            else -> "未检测" to R.color.ink_tertiary
        }
        row.tvRowState.text = label
        row.tvRowState.setTextColor(ContextCompat.getColor(activity, colorRes))
        return row.root
    }

    // ------------------------------------------------------------------ 音源：在线导入

    private fun openOnlineImport() {
        val binding = DialogOnlineImportBinding.inflate(LayoutInflater.from(activity))
        val dialog = AlertDialog.Builder(activity).setView(binding.root).create()
        binding.btnImportClose.setOnClickListener { dialog.dismiss() }
        binding.tvImportHint.text = "每种音源都提供 GitHub 原始链接与加速链接，任一可用即可导入"

        binding.llCatalogList.removeAllViews()
        val inflater = LayoutInflater.from(activity)
        OnlineCatalog.entries.forEach { entry ->
            val item = ItemCatalogEntryBinding.inflate(inflater, binding.llCatalogList, false)
            item.tvCatalogTitle.text = entry.title
            item.tvCatalogUrl.text = entry.rawUrl
            item.tvCatalogUrl.setOnClickListener { copyToClipboard(entry.rawUrl) }
            item.btnCatalogRaw.setOnClickListener { startImport(binding, entry.rawUrl, entry.title) }
            item.btnCatalogProxy.setOnClickListener { startImport(binding, entry.proxyUrl, entry.title) }
            binding.llCatalogList.addView(
                item.root,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            )
        }

        binding.btnDoImport.setOnClickListener {
            val url = binding.etImportUrl.text?.toString()?.trim().orEmpty()
            startImport(binding, url, "")
        }

        importDialog = dialog
        dialog.setOnDismissListener { if (importDialog === dialog) importDialog = null }
        dialog.show()
    }

    private fun startImport(binding: DialogOnlineImportBinding, url: String, title: String) {
        if (url.isBlank()) {
            binding.tvImportHint.text = "请输入落雪音源脚本 URL（以 .js 结尾）"
            return
        }
        binding.tvImportHint.text = "正在下载并校验脚本…"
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
                onSuccess = { toast("已导入：${it.displayName}") },
                onFailure = { toast("导入失败：${it.message ?: "脚本不可用"}") }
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
        binding.btnHealthClose.setOnClickListener { dialog.dismiss() }
        binding.btnRecheck.setOnClickListener { runHealthCheck(binding) }
        healthDialog = dialog
        dialog.setOnDismissListener { if (healthDialog === dialog) healthDialog = null }
        dialog.show()

        renderHealth(binding)
        if (repo.loadHealth().isEmpty()) runHealthCheck(binding)
    }

    private fun renderHealth(binding: DialogSourceHealthBinding) {
        val health = repo.loadHealth()
        binding.llHealthList.removeAllViews()
        val inflater = LayoutInflater.from(activity)
        repo.all().forEach { source ->
            val record = health[source.id]
            val row = ItemHealthRowBinding.inflate(inflater, binding.llHealthList, false)
            row.tvHealthName.text = source.displayName
            val (label, colorRes) = when (record?.status) {
                SourceHealth.Status.OK -> "可用" to R.color.ok
                SourceHealth.Status.WARN -> "异常" to R.color.warn
                SourceHealth.Status.FAIL -> "失效" to R.color.bad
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
        val latest = health.values.maxOfOrNull { it.updatedAt } ?: 0L
        binding.tvHealthUpdated.text = if (latest <= 0L) {
            "尚未检测 · 点「重新检测全部」开始"
        } else {
            "状态更新于 " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(latest))
        }
    }

    private fun runHealthCheck(binding: DialogSourceHealthBinding) {
        if (!binding.btnRecheck.isEnabled) return
        binding.btnRecheck.isEnabled = false
        binding.btnRecheck.text = "检测中…"
        scope.launch {
            val sources = withContext(Dispatchers.IO) {
                ensureSourcesLoaded()
                repo.all()
            }
            for (source in sources) {
                binding.tvHealthUpdated.text = "正在检测：${source.displayName}"
                val pair = withContext(Dispatchers.IO) {
                    runCatching { source.checkHealth() }
                        .getOrElse { false to (it.message ?: "检测异常") }
                }
                val record = SourceHealth(
                    sourceId = source.id,
                    name = source.displayName,
                    status = healthStatusOf(pair.first, pair.second),
                    detail = pair.second,
                    updatedAt = System.currentTimeMillis()
                )
                withContext(Dispatchers.IO) { repo.updateHealth(record) }
                renderHealth(binding)
            }
            binding.btnRecheck.isEnabled = true
            binding.btnRecheck.text = "重新检测全部"
            renderHealth(binding)
            toast("音源检测完成，共 ${sources.size} 个")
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
        b.musicPage.btnSources.text = if (enabled > 0) "音源 $enabled" else "音源"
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
        b.musicPage.tvMusicStatus.text = text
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
            toast("链接已复制")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
