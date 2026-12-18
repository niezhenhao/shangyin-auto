package com.shangyin.auto.music

import android.content.Context
import com.shangyin.auto.util.LogBus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * v4.3.1：音源仓库。
 *
 * 职责：内置音源 + 已导入 .js 音源的统一管理（导入 / 启停 / 删除 / 搜索 / 解析 / 可用性状态持久化）。
 * 相对 v4.3.0 的变化：
 *  - 内置音源改为「酷我音乐 + 网易云音乐 + 本机音乐」三个真实源（酷我为主力直链源，实测可直接出声）；
 *  - 支持在线 URL 导入（含 GitHub → gh-proxy 自动回退、大小上限、超时）；
 *  - 记录脚本来源（内置 / URL / 本地文件）与来源地址；
 *  - 新增可用性状态持久化。
 */
class SourceRepository(private val context: Context) {

    companion object {
        const val PREFS = "music_sources_v431"
        const val DIR_NAME = "music_sources"
        const val MAX_SCRIPT_BYTES = 2 * 1024 * 1024
        private const val HEALTH_KEY = "health_json"
        private const val LEGACY_DEMO = "内置示例音源.js"
    }

    private val appContext: Context = context.applicationContext ?: context
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val dir: File by lazy {
        File(appContext.filesDir, DIR_NAME).apply { if (!exists()) runCatching { mkdirs() } }
    }

    private val builtinSources: List<MusicSource> = listOf(
        BuiltinKuwoSource(),
        BuiltinWyySource(),
        BuiltinLocalSource(appContext)
    )

    @Volatile
    private var customSources: List<JsMusicSource> = emptyList()

    @Volatile
    private var loadedOnce = false

    // ------------------------------------------------------------------ 加载 / 列表

    @Synchronized
    fun loadAll(): List<MusicSource> {
        customSources.forEach { runCatching { it.close() } }
        cleanupLegacyDemo()
        val files = runCatching {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".js", true) }?.sortedBy { it.name.lowercase() }
                ?: emptyList()
        }.getOrDefault(emptyList())
        customSources = files.map { f ->
            val key = f.nameWithoutExtension
            JsMusicSource(
                context = appContext,
                file = f,
                origin = prefs.getString("origin_$key", null) ?: "本地文件",
                sourceUrl = prefs.getString("url_$key", null) ?: ""
            )
        }
        loadedOnce = true
        return all()
    }

    fun all(): List<MusicSource> {
        if (!loadedOnce) loadAll()
        return builtinSources + customSources
    }

    fun custom(): List<JsMusicSource> = customSources

    fun enabledSources(): List<MusicSource> = all().filter { isEnabled(it.id) }

    fun find(id: String): MusicSource? = all().firstOrNull { it.id == id }

    /** v4.3.0 遗留的占位示例脚本，避免与新音源混淆，加载时自动移除 */
    private fun cleanupLegacyDemo() {
        runCatching {
            val legacy = File(dir, LEGACY_DEMO)
            if (legacy.exists()) {
                legacy.delete()
                prefs.edit().remove("enabled_${LEGACY_DEMO.removeSuffix(".js")}").apply()
                LogBus.info("已移除 v4.3.0 的占位示例音源脚本")
            }
        }
    }

    // ------------------------------------------------------------------ 启用 / 删除

    fun isEnabled(id: String): Boolean = prefs.getBoolean("enabled_$id", true)

    fun setEnabled(id: String, enabled: Boolean) {
        prefs.edit().putBoolean("enabled_$id", enabled).apply()
        if (!enabled) runCatching { customSources.firstOrNull { it.id == id }?.close() }
    }

    fun deleteSource(id: String): Boolean {
        val target = customSources.firstOrNull { it.id == id } ?: return false
        val file = target.file
        runCatching { target.close() }
        val deleted = runCatching { file.delete() }.getOrDefault(false)
        prefs.edit().remove("enabled_$id").remove("origin_$id").remove("url_$id").apply()
        customSources = customSources.filterNot { it.id == id }
        return deleted
    }

    // ------------------------------------------------------------------ 导入：本地文件

    fun importFromBytes(
        fileName: String,
        bytes: ByteArray,
        origin: String = "本地文件",
        sourceUrl: String = ""
    ): Result<JsMusicSource> {
        if (bytes.isEmpty()) return Result.failure(IllegalArgumentException("文件内容为空"))
        if (bytes.size > MAX_SCRIPT_BYTES) {
            return Result.failure(IllegalArgumentException("脚本过大（${bytes.size / 1024}KB），上限 2MB"))
        }
        val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrElse {
            return Result.failure(IllegalArgumentException("文件不是 UTF-8 文本"))
        }
        if (looksBinary(text)) return Result.failure(IllegalArgumentException("文件不是文本脚本"))
        return saveScript(text, fileName, origin, sourceUrl)
    }

    private fun looksBinary(text: String): Boolean {
        val sample = text.take(400)
        val bad = sample.count { it.code < 9 || (it.code in 14..31) }
        return bad > sample.length / 10
    }

    private fun saveScript(
        text: String,
        suggestedName: String,
        origin: String,
        sourceUrl: String
    ): Result<JsMusicSource> {
        val metaName = Regex("@name\\s+([^\\r\\n*]+)").find(text.take(4000))?.groupValues?.get(1)?.trim()
        val base = sanitize(metaName?.takeIf { it.isNotBlank() } ?: suggestedName.removeSuffix(".js"))
            .ifBlank { "音源" }
            .take(40)
        var target = File(dir, "$base.js")
        var counter = 1
        while (target.exists()) {
            target = File(dir, "${base}_$counter.js")
            counter++
        }
        return runCatching {
            target.writeText(text, Charsets.UTF_8)
            val key = target.nameWithoutExtension
            prefs.edit().putString("origin_$key", origin).putString("url_$key", sourceUrl)
                .putBoolean("enabled_$key", true).apply()
            val source = JsMusicSource(appContext, target, origin, sourceUrl)
            customSources = (customSources.filterNot { it.id == source.id } + source)
                .sortedBy { it.id.lowercase() }
            source
        }
    }

    private fun sanitize(name: String): String {
        val blocked = charArrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|', '\u0000')
        return name.map { if (it in blocked || it.isISOControl()) '_' else it }
            .joinToString("")
            .trim()
            .trim('.')
    }

    // ------------------------------------------------------------------ 导入：在线 URL

    /** 把 GitHub 原始地址转换为若干候选加速地址 */
    fun candidateUrls(url: String): List<String> {
        val out = mutableListOf(url)
        val rawPrefix = "https://raw.githubusercontent.com/"
        if (url.startsWith(rawPrefix)) {
            out.add("https://gh-proxy.org/" + url)
            out.add("https://gh.llkk.cc/" + url)
            out.add("https://github.moeyy.xyz/" + url)
            out.add("https://ghproxy.net/" + url)
            out.add("https://ghproxy.cn/" + url)
        } else if (url.contains("github.com") && url.contains("/blob/")) {
            val raw = url.replace("https://github.com/", rawPrefix).replace("/blob/", "/")
            out.add(raw)
            out.add("https://gh-proxy.org/$raw")
        }
        return out.distinct()
    }

    data class ImportResult(val ok: Boolean, val message: String, val sourceName: String = "")

    /** 在线导入（同步执行，调用方放在工作线程）：输入地址 → 下载 → 校验 → 落盘 */
    fun importFromUrl(url: String, catalogTitle: String = ""): ImportResult {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return ImportResult(false, "请输入以 http:// 或 https:// 开头的脚本地址")
        }
        if (!trimmed.contains(".js", true) && !trimmed.contains(".json", true) &&
            !trimmed.contains("raw.githubusercontent.com", true)
        ) {
            return ImportResult(false, "地址不像落雪音源脚本（应以 .js 结尾）")
        }
        var lastReason = "下载失败"
        for (candidate in candidateUrls(trimmed)) {
            val resp = HttpUtil.get(candidate, mapOf("Accept" to "*/*"), 20000, HttpUtil.UA_DESKTOP)
            if (resp.statusCode !in 200..299 || resp.body.isBlank()) {
                lastReason = "HTTP ${resp.statusCode}"
                continue
            }
            if (resp.body.length > MAX_SCRIPT_BYTES) {
                return ImportResult(false, "脚本过大（${resp.body.length / 1024}KB），上限 2MB")
            }
            if (!looksLikeLxScript(resp.body)) {
                lastReason = "返回内容不是落雪音源脚本"
                continue
            }
            val name = catalogTitle.ifBlank {
                Regex("@name\\s+([^\\r\\n*]+)").find(resp.body.take(4000))?.groupValues?.get(1)?.trim()
                    ?: trimmed.substringAfterLast('/').substringBefore('?')
            }
            val saved = saveScript(resp.body, name, "URL", candidate)
            return saved.fold(
                onSuccess = { ImportResult(true, "已导入：${it.displayName}", it.displayName) },
                onFailure = { ImportResult(false, it.message ?: "保存失败") }
            )
        }
        return ImportResult(false, "导入失败：$lastReason（已尝试原始与加速地址）")
    }

    private fun looksLikeLxScript(text: String): Boolean {
        if (text.length < 50) return false
        val hit = text.contains("lx.") || text.contains("lx.send") || text.contains("on(\"request") ||
            text.contains("on('request'") || text.contains("@name")
        return hit
    }

    // ------------------------------------------------------------------ 搜索 / 解析

    data class SearchOutcome(
        val songs: List<Song>,
        val usedSources: List<String>,
        val note: String
    )

    /**
     * 跨音源搜索。逐个音源串行执行（每个源内部完成自己的网络请求），
     * 结果按「曲名+歌手」去重，保留先出现的来源。
     */
    fun searchAll(keyword: String): SearchOutcome {
        val sources = all().filter { it.searchable && isEnabled(it.id) }
        if (sources.isEmpty()) return SearchOutcome(emptyList(), emptyList(), "没有可用的音源，请先在「音源」里启用")
        val merged = LinkedHashMap<String, Song>()
        val used = mutableListOf<String>()
        val failures = mutableListOf<String>()
        for (source in sources) {
            val list = runCatching { source.search(keyword) }.getOrDefault(emptyList())
            if (list.isEmpty()) {
                source.lastError?.let { failures.add("${source.displayName}：$it") }
                continue
            }
            used.add(source.displayName)
            list.forEach { song ->
                val key = (song.title + "|" + song.artist).lowercase()
                if (!merged.containsKey(key)) merged[key] = song
            }
        }
        val note = when {
            merged.isEmpty() && failures.isNotEmpty() -> failures.joinToString("；")
            merged.isEmpty() -> "没有搜到「$keyword」"
            failures.isNotEmpty() -> "部分音源失败：${failures.joinToString("；")}"
            else -> ""
        }
        return SearchOutcome(merged.values.toList(), used, note)
    }

    /** 解析播放地址：优先用搜索阶段已带上的直链，否则交给对应音源解析 */
    fun resolve(song: Song): String? {
        song.playUrl?.takeIf { it.isNotBlank() }?.let { return it }
        val source = find(song.sourceId) ?: return null
        return runCatching { source.resolvePlayUrl(song) }.getOrNull()
    }

    // ------------------------------------------------------------------ 可用性状态

    fun saveHealth(list: List<SourceHealth>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(HEALTH_KEY, arr.toString()).apply()
    }

    fun loadHealth(): Map<String, SourceHealth> {
        val raw = prefs.getString(HEALTH_KEY, null) ?: return emptyMap()
        return runCatching {
            val arr = JSONArray(raw)
            val map = mutableMapOf<String, SourceHealth>()
            // 旧记录逐步补正，只取最后一个
            for (i in 0 until arr.length()) {
                val h = SourceHealth.fromJson(arr.optJSONObject(i) ?: continue)
                map[h.sourceId] = h
            }
            map
        }.getOrDefault(emptyMap())
    }

    fun updateHealth(health: SourceHealth) {
        val map = loadHealth().toMutableMap()
        map[health.sourceId] = health
        saveHealth(map.values.toList())
    }

    fun dropHealth(sourceId: String) {
        val map = loadHealth().toMutableMap()
        if (map.remove(sourceId) != null) saveHealth(map.values.toList())
    }

    fun closeAll() {
        customSources.forEach { runCatching { it.close() } }
    }
}
