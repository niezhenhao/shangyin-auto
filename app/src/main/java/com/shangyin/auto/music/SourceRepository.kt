package com.shangyin.auto.music

import android.content.Context
import java.io.File

/**
 * v4.3.0 音乐模块：音源仓库。
 *
 * - 内置音源：本机音乐、在线试听（随包自带，默认启用）；
 * - 自定义音源：用户从本地导入的 .js（洛雪规范），存放于 filesDir/music_sources，支持启用 / 停用 / 删除；
 * - 首次加载会把随包示例音源释放到该目录，向用户演示 .js 音源规范。
 *
 * 所有磁盘与初始化动作都在工作线程执行，任何异常只记录不外抛。
 */
class SourceRepository(private val context: Context) {

    companion object {
        private const val PREFS = "music_sources_v430"
        private const val SEED_FLAG = "demo_seeded_flag"
        private const val DIR_NAME = "music_sources"
        private const val DEMO_ASSET = "lx-source-demo.js"
        private const val DEMO_FILE_NAME = "内置示例音源.js"
    }

    data class SearchOutcome(val songs: List<Song>, val note: String?)

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val local = BuiltinLocalSource(context)
    private val online = BuiltinOnlineSource()
    private val jsList = mutableListOf<JsMusicSource>()

    var lastResolveError: String? = null
        private set

    val sourceDir: File
        get() = File(context.filesDir, DIR_NAME).apply { if (!exists()) runCatching { mkdirs() } }

    fun builtinSources(): List<MusicSource> = listOf(local, online)
    fun all(): List<MusicSource> = listOf(local, online) + jsList
    fun jsSources(): List<JsMusicSource> = jsList.toList()

    fun isEnabled(id: String): Boolean = prefs.getBoolean("enabled_$id", true)

    fun setEnabled(id: String, enabled: Boolean) {
        prefs.edit().putBoolean("enabled_$id", enabled).apply()
    }

    /** 载入内置示例音源与已导入的自定义音源（工作线程调用） */
    fun loadAll() {
        jsList.forEach { runCatching { it.close() } }
        jsList.clear()
        seedDemoIfNeeded()
        runCatching {
            val files = sourceDir.listFiles { f -> f.isFile && f.name.endsWith(".js", true) }
            files?.sortedBy { it.name }?.forEach { f ->
                val src = JsMusicSource(f)
                runCatching { src.load() }
                jsList.add(src)
            }
        }
    }

    /** 关键词搜索：遍历启用且支持搜索的音源（工作线程调用） */
    fun searchAll(keyword: String): SearchOutcome {
        val songs = mutableListOf<Song>()
        val notes = mutableListOf<String>()
        all().forEach { src ->
            if (!src.searchable || !isEnabled(src.id)) return@forEach
            val result = runCatching { src.search(keyword) }.getOrDefault(emptyList())
            songs.addAll(result)
            src.lastError?.takeIf { it.isNotBlank() }?.let { notes.add("${src.displayName}：$it") }
        }
        return SearchOutcome(songs, notes.takeIf { it.isNotEmpty() }?.joinToString("；"))
    }

    /** 解析播放地址：歌曲自带地址 > 内置音源 > 启用的自定义 .js 音源（工作线程调用） */
    fun resolve(song: Song): String? {
        lastResolveError = null
        song.playUrl?.takeIf { it.isNotBlank() }?.let { return it }
        song.localUri?.takeIf { it.isNotBlank() }?.let { return it }

        val sameSource = all().firstOrNull { it.id == song.sourceId }
        sameSource?.resolvePlayUrl(song)?.takeIf { it.isNotBlank() }?.let { return it }

        val jsErrors = mutableListOf<String>()
        jsList.filter { isEnabled(it.id) }.forEach { js ->
            val url = runCatching { js.resolvePlayUrl(song) }.getOrNull()
            if (!url.isNullOrBlank()) return url
            js.lastError?.takeIf { it.isNotBlank() }?.let { jsErrors.add("${js.displayName}：$it") }
        }
        lastResolveError = jsErrors.firstOrNull()
            ?: sameSource?.lastError?.takeIf { it.isNotBlank() }
            ?: "这首歌没有可用音源能解析出播放地址"
        return null
    }

    /** 导入 .js 音源（工作线程调用）；失败返回 Result.failure 并带可读原因 */
    fun importSource(fileName: String, bytes: ByteArray): Result<JsMusicSource> = runCatching {
        val text = bytes.toString(Charsets.UTF_8)
        require(text.isNotBlank()) { "文件内容为空" }
        require(!text.contains("\u0000")) { "不是有效的文本脚本" }
        val rawName = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "custom.js" }
        val base = rawName.removeSuffix(".js").removeSuffix(".JS")
            .replace(Regex("[^\\w\\u4e00-\\u9fa5\\-]"), "_")
            .take(48)
            .ifBlank { "custom" }
        var target = File(sourceDir, "$base.js")
        var index = 1
        while (target.exists()) {
            target = File(sourceDir, "${base}_$index.js")
            index++
        }
        target.writeText(text, Charsets.UTF_8)
        val src = JsMusicSource(target)
        src.load()
        jsList.add(src)
        setEnabled(src.id, true)
        src
    }

    fun deleteSource(id: String): Boolean {
        val src = jsList.firstOrNull { it.id == id } ?: return false
        runCatching { src.file.delete() }
        runCatching { src.close() }
        jsList.remove(src)
        prefs.edit().remove("enabled_$id").apply()
        return true
    }

    private fun seedDemoIfNeeded() {
        if (prefs.getBoolean(SEED_FLAG, false)) return
        runCatching {
            val target = File(sourceDir, DEMO_FILE_NAME)
            if (!target.exists()) {
                context.assets.open(DEMO_ASSET).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            prefs.edit().putBoolean(SEED_FLAG, true).apply()
        }
    }
}
