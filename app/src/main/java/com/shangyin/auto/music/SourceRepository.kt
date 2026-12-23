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

        /** v4.3.3：音源在轨道内的自定义顺序（id 数组） */
        const val KEY_ORDER = "track_order_v433"
        private const val HEALTH_KEY = "health_json"
        private const val LEGACY_DEMO = "内置示例音源.js"

        /** v4.3.3：随 App 内置的 lx 脚本音源（assets/lx/builtin-lx-source.js 解压到脚本目录） */
        const val BUILTIN_SCRIPT = "lx 内置脚本.js"

        /** 旧版本内置脚本文件名（升级后清理，避免被当成用户导入源重复出现） */
        private val LEGACY_SCRIPTS = listOf("上音内置音源.js")
        private const val BUILTIN_ASSET = "lx/builtin-lx-source.js"
        private const val BUILTIN_STAMP = ".builtin_script_version"
        private const val BUILTIN_SCRIPT_VERSION = "1.3.2"

        /**
         * v4.3.6：随 App 内置的「默认聚合音源」——开源合并版 lx 脚本（kw/kg/tx/wy/mg/qs）。
         * 与 [BUILTIN_SCRIPT] 不同，它在首次启动时就释放并**默认启用**，直接参与解析链，
         * 用于覆盖酷狗 / 酷我 / 咪咕等内置脚本未声明的平台。
         */
        const val DEFAULT_PRESET_SCRIPT = "聚合音源脚本.js"
        private const val DEFAULT_PRESET_ASSET = "lx/presets/p112.js"
        private const val DEFAULT_PRESET_STAMP = ".default_preset_version"
        private const val DEFAULT_PRESET_VERSION = "1.0.5"
    }

    private val appContext: Context = context.applicationContext ?: context
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val dir: File by lazy {
        File(appContext.filesDir, DIR_NAME).apply { if (!exists()) runCatching { mkdirs() } }
    }

    private val builtinSources: List<MusicSource> = listOf(
        BuiltinAggregateSource(appContext),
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
        ensureBuiltinScript()
        ensureDefaultPreset()
        val files = runCatching {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".js", true) }?.sortedBy { it.name.lowercase() }
                ?: emptyList()
        }.getOrDefault(emptyList())
        customSources = files.map { f ->
            val key = f.nameWithoutExtension
            val isBuiltin = f.name == BUILTIN_SCRIPT
            JsMusicSource(
                context = appContext,
                file = f,
                origin = if (isBuiltin) "内置" else (prefs.getString("origin_$key", null) ?: "本地文件"),
                sourceUrl = prefs.getString("url_$key", null) ?: "",
                builtin = isBuiltin
            )
        }
        loadedOnce = true
        return all()
    }

    /**
     * v4.3.3：把 assets 里的内置 lx 音源脚本释放到脚本目录。
     * 版本号变化时覆盖，保证升级后用户拿到的是最新内置脚本。
     */
    private fun ensureBuiltinScript() {
        runCatching {
            LEGACY_SCRIPTS.forEach { legacy ->
                val old = File(dir, legacy)
                if (old.exists() && legacy != BUILTIN_SCRIPT) {
                    if (runCatching { old.delete() }.getOrDefault(false)) {
                        LogBus.info("已清理旧版内置脚本：$legacy")
                    }
                }
            }
            val target = File(dir, BUILTIN_SCRIPT)
            val stamp = File(dir, BUILTIN_STAMP)
            val current = if (stamp.exists()) runCatching { stamp.readText().trim() }.getOrDefault("") else ""
            // v4.3.3 阶段二：除版本号外再比对脚本字节数，脚本内容微调后也能自动覆盖，避免旧脚本残留
            val assetBytes = appContext.assets.open(BUILTIN_ASSET).use { it.readBytes() }
            val upToDate = target.exists() &&
                current == BUILTIN_SCRIPT_VERSION &&
                target.length() == assetBytes.size.toLong()
            if (upToDate) return
            target.writeBytes(assetBytes)
            stamp.writeText(BUILTIN_SCRIPT_VERSION)
            LogBus.info("已释放内置 lx 音源脚本 v$BUILTIN_SCRIPT_VERSION（${target.length()} 字节）")
        }.onFailure { LogBus.warn("释放内置音源脚本失败：${it.message}") }
    }

    /**
     * v4.3.6：释放「默认聚合音源脚本」到脚本目录，并默认启用。
     *
     * 解决「导入歌单后只有 QQ 音乐能播」的根因：内置 lx 脚本只声明 kw/wy/tx 三平台，
     * 酷狗 / 酷我 / 咪咕 / 汽水的曲目没有可用的 musicUrl handler。这里把覆盖六平台的开源
     * 合并版脚本内置进来，首次启动即参与解析链，无需用户手动导入。
     * 已存在且字节数一致时不覆盖，避免每次启动重置用户对该音源的启停设置。
     */
    private fun ensureDefaultPreset() {
        runCatching {
            val target = File(dir, DEFAULT_PRESET_SCRIPT)
            val stamp = File(dir, DEFAULT_PRESET_STAMP)
            val current = if (stamp.exists()) runCatching { stamp.readText().trim() }.getOrDefault("") else ""
            val assetBytes = appContext.assets.open(DEFAULT_PRESET_ASSET).use { it.readBytes() }
            val upToDate = target.exists() &&
                current == DEFAULT_PRESET_VERSION &&
                target.length() == assetBytes.size.toLong()
            if (upToDate) return
            target.writeBytes(assetBytes)
            val key = target.nameWithoutExtension
            prefs.edit()
                .putString("origin_$key", "内置")
                .putString("url_$key", "")
                .putBoolean("enabled_$key", true)
                .apply()
            stamp.writeText(DEFAULT_PRESET_VERSION)
            LogBus.info("已释放默认聚合音源脚本 v$DEFAULT_PRESET_VERSION（${target.length()} 字节，已启用）")
        }.onFailure { LogBus.warn("释放默认聚合音源脚本失败：${it.message}") }
    }

    fun all(): List<MusicSource> {
        if (!loadedOnce) loadAll()
        return applyTrackOrder(builtinSources + customSources)
    }

    /** v4.3.3：按轨道分组（A → B → L），组内遵循用户自定义排序 */
    fun grouped(): LinkedHashMap<String, List<MusicSource>> {
        val list = all()
        val map = LinkedHashMap<String, List<MusicSource>>()
        map[MusicSource.TRACK_A] = list.filter { it.track == MusicSource.TRACK_A }
        map[MusicSource.TRACK_B] = list.filter { it.track == MusicSource.TRACK_B }
        val local = list.filter { it.track == MusicSource.TRACK_LOCAL }
        if (local.isNotEmpty()) map[MusicSource.TRACK_LOCAL] = local
        return map
    }

    /** 轨道A 当前实例（供端点配置、轨道级自检使用） */
    fun aggregate(): BuiltinAggregateSource? =
        all().firstOrNull { it is BuiltinAggregateSource } as? BuiltinAggregateSource

    private fun orderIds(): List<String> = runCatching {
        val raw = prefs.getString(KEY_ORDER, null) ?: return emptyList()
        val arr = JSONArray(raw)
        (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    fun saveOrder(ids: List<String>) {
        prefs.edit().putString(KEY_ORDER, JSONArray(ids).toString()).apply()
    }

    private fun applyTrackOrder(list: List<MusicSource>): List<MusicSource> {
        val order = orderIds()
        if (order.isEmpty()) return list
        val pos = HashMap<String, Int>()
        order.forEachIndexed { i, id -> pos[id] = i }
        return list.withIndex()
            .sortedWith(compareBy({ pos[it.value.id] ?: Int.MAX_VALUE }, { it.index }))
            .map { it.value }
    }

    /** 在同一轨道内上移/下移一个音源（delta = -1 上移，+1 下移） */
    fun moveSourceWithinTrack(id: String, delta: Int) {
        val src = find(id) ?: return
        val trackIds = all().filter { it.track == src.track }.map { it.id }.toMutableList()
        val pos = trackIds.indexOf(id)
        if (pos < 0) return
        val target = (pos + delta).coerceIn(0, trackIds.size - 1)
        if (target == pos) return
        val item = trackIds.removeAt(pos)
        trackIds.add(target, item)
        val full = all().map { it.id }.toMutableList()
        val trackSet = trackIds.toHashSet()
        var cursor = 0
        for (i in full.indices) {
            if (full[i] in trackSet) {
                full[i] = trackIds[cursor]
                cursor++
            }
        }
        saveOrder(full)
    }

    /** 轨道整体上移/下移：把某轨道的全部音源在总顺序里前移/后移一位 */
    fun moveTrack(track: String, delta: Int) {
        val ids = all().map { it.id }.toMutableList()
        val trackIds = all().filter { it.track == track }.map { it.id }
        if (trackIds.size < 2) return
        if (delta < 0) {
            val first = ids.indexOf(trackIds.first())
            val prev = (first - 1).coerceAtLeast(0)
            if (prev == first) return
            val block = trackIds.toMutableList()
            ids.removeAll(block.toSet())
            ids.addAll(prev, block)
        } else {
            val last = ids.indexOf(trackIds.last())
            val next = (last + 1).coerceAtMost(ids.size - 1)
            if (next == last) return
            val block = trackIds.toMutableList()
            ids.removeAll(block.toSet())
            val insertAt = (ids.size).coerceAtMost(next - block.size + 1).coerceAtLeast(0)
            ids.addAll(insertAt, block)
        }
        saveOrder(ids)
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
        // v4.3.5：音源总开关关闭时只保留本机音乐，在线音源全部不参与检索
        val onlineOn = MusicStore.sourceEnabled
        val sources = all().filter {
            it.searchable && isEnabled(it.id) && (onlineOn || it.track == MusicSource.TRACK_LOCAL)
        }
        if (sources.isEmpty() && !onlineOn) {
            return SearchOutcome(emptyList(), emptyList(), "在线音源已关闭，可在「设置 → 音源设置」重新开启")
        }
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

    /**
     * v4.3.3：按用户指定的音源解析（单曲选源）。
     *
     * 与 [resolve] 的区别：忽略 song.sourceId，强制走 [sourceId]，
     * 并把 Song 的 sourceId/sourceName 改写为指定源，避免脚本侧拿到错误的平台。
     */
    fun resolveWith(song: Song, sourceId: String): String? {
        val source = find(sourceId) ?: return null
        val candidate = song.copy(sourceId = source.id, sourceName = source.displayName, playUrl = null)
        return runCatching { source.resolvePlayUrl(candidate) }.getOrNull()
    }

    /**
     * 取某个歌曲可用的歌词。
     * 优先走 lx 脚本 lyric 动作；脚本拿不到时按「歌名 + 歌手」走公开接口兜底（LyricFetcher）。
     * 本机音乐无歌词，返回 null 由界面显示占位文案。
     */
    fun lyricOf(song: Song): Pair<String, String>? {
        val source = find(song.sourceId)
        if (source is JsMusicSource) {
            val scripted = runCatching { source.lyric(song) }.getOrNull()
            if (scripted != null && scripted.first.isNotBlank()) return scripted
        }
        return runCatching { LyricFetcher.fetch(song) }.getOrNull()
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

    /** 单次解析尝试的记录，用于界面「解析记录」与自检面板 */
    data class ResolveTrial(
        val sourceId: String,
        val sourceName: String,
        val track: String,
        val ok: Boolean,
        val reason: String
    ) {
        fun label(): String = "${displayTrack()} · $sourceName ${if (ok) "成功" else "失败：$reason"}"

        private fun displayTrack(): String = when (track) {
            MusicSource.TRACK_A -> "A轨"
            MusicSource.TRACK_B -> "B轨"
            else -> "本机"
        }
    }

    /**
     * v4.3.3 跨轨自动降级解析。
     *
     * 顺序规则：指定音源（单曲手动选源）→ 歌曲原音源 → A/B 两轨按「轨道内自定义顺序」交替
     * （A 轨第 1 个 → B 轨第 1 个 → A 轨第 2 个 → B 轨第 2 个 …），首个拿到可播直链的音源即返回。
     * 每次尝试都会通过 [onTrial] 回传真实结果与失败原因。
     */
    fun resolveAcrossTracks(
        song: Song,
        preferredId: String? = null,
        onTrial: ((ResolveTrial) -> Unit)? = null,
        onSuccess: ((MusicSource) -> Unit)? = null
    ): String? {
        // v4.3.5：音源总开关关闭时只允许本机音乐解析（本地文件直读，不走在线脚本）
        val onlineOn = MusicStore.sourceEnabled
        val sources = enabledSources().filter {
            onlineOn || it.track == MusicSource.TRACK_LOCAL || song.localUri?.isNotBlank() == true
        }
        if (sources.isEmpty()) return null
        val ordered = ArrayList<MusicSource>()
        preferredId?.let { pid -> sources.firstOrNull { it.id == pid }?.let { ordered.add(it) } }
        sources.firstOrNull { it.id == song.sourceId }?.let { if (!ordered.contains(it)) ordered.add(it) }
        val a = sources.filter { it.track == MusicSource.TRACK_A && !ordered.contains(it) }
        val b = sources.filter { it.track == MusicSource.TRACK_B && !ordered.contains(it) }
        // v4.3.3 双轨顺序：A 轨全部启用项按自定义顺序跑完，再进入 B 轨全部启用项
        ordered.addAll(a)
        ordered.addAll(b)
        for (s in ordered) {
            val candidate = song.copy(sourceId = s.id, sourceName = s.displayName, playUrl = null)
            val url = runCatching { s.resolvePlayUrl(candidate) }.getOrNull()
            if (!url.isNullOrBlank()) {
                onTrial?.invoke(ResolveTrial(s.id, s.displayName, s.track, true, "ok"))
                // v4.3.3 阶段二：把真正出流的音源回传，供播放页显示「实际解析音源」
                onSuccess?.invoke(s)
                return url
            }
            val why = runCatching { s.lastError }.getOrNull()?.takeIf { it.isNotBlank() } ?: "未取到可播直链"
            onTrial?.invoke(ResolveTrial(s.id, s.displayName, s.track, false, why))
        }
        return null
    }

    /** 轨道级自检：逐轨给出真实状态（A 轨按通道、B 轨按脚本） */
    data class TrackHealth(val track: String, val ok: Boolean, val sources: List<SourceHealth>)

    fun closeAll() {
        customSources.forEach { runCatching { it.close() } }
    }
}
