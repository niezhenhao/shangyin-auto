package com.shangyin.auto.music

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * v4.3.3：lx 脚本音源（洛雪自定义音源规范）。
 *
 * 与 v4.3.1 / v4.3.2 的关键差别：
 *  - **搜索改由脚本自身提供**：v4.3.1 用 [PlatformSearch] 直连各平台官方检索接口（酷我/网易云/
 *    QQ/酷狗/咪咕），这些接口在 2026 年已大面积失效或需 VIP，是「搜索接口无响应」的直接原因。
 *    本版统一调用脚本的 `search` action，平台检索能力由脚本内部实现，宿主不再直连官方接口。
 *  - **解析链**：脚本 musicUrl 逐音质降级 → 直链真实探测（Content-Type 含 audio、非 HTML
 *    错误页、非 4xx）→ 才交给播放器；失败时把真实原因回写到 [lastError]。
 *  - **内置脚本支持**：[builtin] 为 true 时来源显示为「内置」。
 */
class JsMusicSource(
    private val context: Context,
    val file: File,
    override val origin: String,
    val sourceUrl: String = "",
    override val builtin: Boolean = false
) : MusicSource {

    private val rawCode: String = runCatching { file.readText() }.getOrElse { "" }

    private val headerName: String = parseMeta("name") ?: file.nameWithoutExtension
    private val headerVersion: String = parseMeta("version") ?: ""
    private val headerAuthor: String = parseMeta("author") ?: ""

    private val DEFAULT_PLATFORMS = listOf("wy", "kw", "tx", "kg", "mg")

    private val engineLazy = lazy { LxSourceEngine(context, rawCode, file.name) }

    val engine: LxSourceEngine
        get() = engineLazy.value

    /** v4.3.3：lx 脚本音源全部属于轨道B（含内置脚本与用户导入的 .js） */
    override val track: String = MusicSource.TRACK_B

    override val id: String = file.nameWithoutExtension
    override val displayName: String
        get() = engine.takeIf { it.isStarted }?.metaName?.takeIf { it.isNotBlank() } ?: headerName
    override val version: String
        get() = engine.takeIf { it.isStarted }?.metaVersion?.takeIf { it.isNotBlank() } ?: headerVersion
    override val author: String
        get() = engine.takeIf { it.isStarted }?.metaAuthor?.takeIf { it.isNotBlank() } ?: headerAuthor
    override val supportedSources: List<String>
        get() = (engine.takeIf { it.isStarted }?.sources?.takeIf { it.isNotEmpty() } ?: preParseSources())
            .ifEmpty { DEFAULT_PLATFORMS }
    override val qualities: List<String>
        get() = engine.takeIf { it.isStarted }?.qualities.orEmpty()
    override val searchable: Boolean
        get() = rawCode.isNotBlank()

    override val lastError: String?
        get() = engine.takeIf { it.isStarted }?.lastError ?: lastErrorInternal

    private fun parseMeta(key: String): String? {
        val head = rawCode.take(4000)
        val m = Regex("@$key\\s+([^\\r\\n*]+)").find(head) ?: return null
        return m.groupValues[1].trim().ifBlank { null }
    }

    private fun preParseSources(): List<String> {
        val head = rawCode.take(20000)
        val idx = head.indexOf("sources")
        val window = if (idx >= 0) head.substring(idx, minOf(head.length, idx + 4000)) else head
        val keys = mutableListOf<String>()
        Regex("(?:^|[{,\\s])[\"']?(wy|kw|tx|kg|mg)[\"']?\\s*:").findAll(window).forEach {
            keys.add(it.groupValues[1])
        }
        return keys.filter { it in DEFAULT_PLATFORMS }.distinct()
    }

    // ------------------------------------------------------------------ 搜索

    /**
     * 搜索：调用脚本 `search` action。脚本返回 `{"list":[...]}` 或裸数组。
     * 平台按脚本声明顺序逐个尝试，首个返回结果的平台即停止（避免多平台重复请求拖慢搜索）。
     */
    override fun search(keyword: String): List<Song> {
        if (keyword.isBlank()) return emptyList()
        if (rawCode.isBlank()) {
            lastErrorInternal = "脚本文件为空或不可读"
            return emptyList()
        }
        if (!engine.ensureStarted(20000)) {
            lastErrorInternal = engine.lastError ?: "脚本加载失败"
            return emptyList()
        }
        lastErrorInternal = null
        val platforms = supportedSources.ifEmpty { DEFAULT_PLATFORMS }
        val out = mutableListOf<Song>()
        var lastReason = ""
        for (platform in platforms) {
            val raw = engine.searchByScript(platform, keyword, 22000)
            if (raw.isNullOrBlank()) {
                lastReason = engine.lastError ?: "脚本搜索无响应"
                continue
            }
            val list = parseSearchResult(raw, platform)
            if (list.isEmpty()) {
                lastReason = "脚本搜索返回 0 条"
                continue
            }
            out.addAll(list)
            if (out.size >= 30) break
        }
        if (out.isEmpty()) {
            lastErrorInternal = lastReason.ifBlank { "脚本没有返回搜索结果" }
        }
        return out
    }

    private fun parseSearchResult(raw: String, platform: String): List<Song> {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return emptyList()
        val arr: JSONArray = runCatching {
            if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                val o = JSONObject(trimmed)
                o.optJSONArray("list")
                    ?: o.optJSONObject("data")?.optJSONArray("list")
                    ?: o.optJSONArray("songs")
                    ?: JSONArray()
            }
        }.getOrElse { JSONArray() }
        val out = mutableListOf<Song>()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val title = (it.optString("name").ifBlank { it.optString("title") }).trim()
            if (title.isBlank()) continue
            val artist = it.optString("singer").ifBlank { it.optString("artist") }.trim()
            val mid = it.optString("songmid").ifBlank {
                it.optString("id").ifBlank { it.optString("songId") }
            }
            val album = it.optString("albumName").ifBlank { it.optString("album") }
            val img = it.optString("img").ifBlank { it.optString("pic") }.ifBlank { it.optString("picurl") }
            val intervalSec = it.optString("interval").ifBlank { it.optString("duration") }
            val durationMs = intervalSec.filter { it.isDigit() }.toLongOrNull()?.let { it * 1000 } ?: 0L
            val extra = mutableMapOf(
                "songmid" to mid,
                "songId" to mid,
                "source" to platform,
                "img" to img
            )
            if (album.isNotBlank()) extra["album"] = album
            val albumId = it.optString("albumId").ifBlank { it.optString("album_id") }
            if (albumId.isNotBlank()) extra["album_id"] = albumId
            it.optString("hash").takeIf { h -> h.isNotBlank() }?.let { h -> extra["hash"] = h }
            it.optString("copyrightId").takeIf { c -> c.isNotBlank() }?.let { c -> extra["copyrightId"] = c }
            out.add(
                Song(
                    id = "${id}_${platform}_$mid",
                    title = title,
                    artist = artist,
                    sourceId = id,
                    sourceName = "${displayName}·${platformName(platform)}",
                    album = album,
                    durationMs = durationMs,
                    extra = extra
                )
            )
        }
        return out
    }

    // ------------------------------------------------------------------ 解析播放地址

    override fun resolvePlayUrl(song: Song): String? {
        if (song.playUrl?.isNotBlank() == true) return song.playUrl
        val platform = song.platform.takeIf { it.isNotBlank() } ?: supportedSources.firstOrNull().orEmpty()
        if (platform.isBlank()) {
            lastErrorInternal = "音源未声明可支持的平台"
            return null
        }
        if (!engine.ensureStarted(20000)) {
            lastErrorInternal = engine.lastError ?: "脚本加载失败"
            return null
        }
        // v4.3.3 第③段第二批：按用户音质偏好把所选档位排到首位（脚本不支持时保持原顺序）
        val qualityList = SongResolver.orderedQualities(qualities.ifEmpty { listOf("128k", "320k") })
        val info = buildMusicInfo(song, platform)
        val raw = runCatching { engine.resolveMusicUrl(platform, info, qualityList) }.getOrNull()
        if (raw.isNullOrBlank()) {
            lastErrorInternal = "脚本未返回地址（" + (engine.lastError ?: "handler 无响应") + "）"
            return null
        }
        val check = HttpUtil.verifyMedia(raw, mapOf("Referer" to refererOf(platform)), 15000)
        if (check.ok) {
            lastErrorInternal = null
            return check.finalUrl.ifBlank { raw }
        }
        lastErrorInternal = "返回地址不可播放（" + check.reason + "）"
        return null
    }

    private var lastErrorInternal: String? = null

    private fun buildMusicInfo(song: Song, platform: String): JSONObject {
        val info = JSONObject()
        info.put("name", song.title)
        info.put("singer", song.artist)
        info.put("album", song.album)
        info.put("source", platform)
        val mid = song.extra["songmid"] ?: song.extra["hash"] ?: song.extra["rid"] ?: ""
        info.put("songmid", mid)
        info.put("hash", song.extra["hash"] ?: "")
        info.put("rid", song.extra["rid"] ?: "")
        info.put("songId", song.extra["songId"] ?: mid)
        info.put("duration", (song.durationMs / 1000).toString())
        info.put("interval", (song.durationMs / 1000).toString())
        info.put("albumId", song.extra["album_id"] ?: "")
        info.put("album_id", song.extra["album_id"] ?: "")
        info.put("copyrightId", song.extra["copyrightId"] ?: "")
        // v4.3.13：曲目封面统一从 extra 的 pic / img 读取，避免播放页与列表封面缺失
        val coverForScript = song.extra["pic"]?.takeIf { it.isNotBlank() }
            ?: song.extra["img"]?.takeIf { it.isNotBlank() } ?: ""
        info.put("img", coverForScript)
        info.put("pic", coverForScript)
        song.extra.forEach { (k, v) ->
            if (!info.has(k) && v.isNotBlank()) info.put(k, v)
        }
        return info
    }

    /**
     * v4.3.3：取歌词（走 lx 脚本的 lyric 动作）。
     *
     * 脚本返回结构不统一：可能是 {lyric, tlyric}，也可能是纯 LRC 字符串，
     * 这里统一解成 Pair(原文, 译文)；拿不到返回 null，界面显示「暂无歌词」。
     */
    fun lyric(song: Song): Pair<String, String>? {
        val platform = song.platform.takeIf { it.isNotBlank() } ?: supportedSources.firstOrNull().orEmpty()
        if (platform.isBlank()) return null
        if (!engine.ensureStarted(20000)) return null
        val raw = runCatching { engine.call(platform, "lyric", buildMusicInfo(song, platform).toString(), 15000) }.getOrNull()
        if (raw.isNullOrBlank()) return null
        val text = raw.trim()
        if (text.startsWith("{")) {
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
            val lrc = o.optString("lyric").ifBlank { o.optString("lrc") }
            val tlrc = o.optString("tlyric").ifBlank { o.optString("tlyricText") }
            return if (lrc.isBlank()) null else lrc to tlrc
        }
        return if (text.startsWith("[")) text to "" else null
    }

    /** 取封面图地址（脚本 pic 动作，拿不到时回退搜索结果里的 img） */
    fun pic(song: Song): String? {
        val cached = song.extra["img"]
        if (!cached.isNullOrBlank()) return cached
        val platform = song.platform.takeIf { it.isNotBlank() } ?: return null
        if (!engine.ensureStarted(15000)) return null
        val raw = runCatching { engine.call(platform, "pic", buildMusicInfo(song, platform).toString(), 12000) }.getOrNull()
        val text = raw?.trim().orEmpty()
        return when {
            text.startsWith("{") -> runCatching { JSONObject(text).optString("url") }.getOrNull()?.takeIf { it.isNotBlank() }
            text.startsWith("http") -> text
            else -> null
        }
    }

    private fun refererOf(platform: String): String = when (platform) {
        "kw" -> "http://www.kuwo.cn/"
        "kg" -> "https://www.kugou.com/"
        "tx" -> "https://y.qq.com/"
        "mg" -> "https://music.migu.cn/"
        else -> "https://music.163.com/"
    }

    private fun platformName(code: String): String = when (code) {
        "wy" -> "网易云"
        "kw" -> "酷我"
        "tx" -> "QQ"
        "kg" -> "酷狗"
        "mg" -> "咪咕"
        else -> code
    }

    // ------------------------------------------------------------------ 可用性检测

    override fun checkHealth(): Pair<Boolean, String> {
        if (rawCode.isBlank()) return false to "脚本文件为空或不可读"
        if (!engine.ensureStarted(20000)) {
            return false to (engine.lastError ?: "脚本加载失败（超时）")
        }
        val platforms = supportedSources.ifEmpty { DEFAULT_PLATFORMS }
        var lastReason = "未取到可播放地址"
        for (platform in platforms.take(3)) {
            val raw = engine.searchByScript(platform, "周杰伦", 22000)
            if (raw.isNullOrBlank()) {
                lastReason = "${platformName(platform)} 搜索无响应（${engine.lastError ?: "超时"}）"
                continue
            }
            val list = parseSearchResult(raw, platform)
            if (list.isEmpty()) {
                lastReason = "${platformName(platform)} 搜索返回 0 条"
                continue
            }
            val song = list.first()
            val url = resolvePlayUrl(song)
            if (url != null) {
                return true to "脚本已加载（v${version.ifBlank { "?" }}），${platformName(platform)} 可搜可播：${song.title} - ${song.artist}"
            }
            lastReason = lastErrorInternal ?: engine.lastError ?: lastReason
        }
        return false to "脚本可加载，但取不到可播放地址：$lastReason"
    }

    override fun close() {
        runCatching { engineLazy.value.close() }
    }

    override fun toString(): String = "JsMusicSource(${file.name}, origin=$origin, builtin=$builtin)"
}
