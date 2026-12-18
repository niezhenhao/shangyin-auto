package com.shangyin.auto.music

import android.content.Context
import java.io.File

/**
 * v4.3.1：已导入的 .js 音源（洛雪自定义音源规范）。
 *
 * 与 v4.3.0 的关键差别：
 *  - 执行方式改为 [LxSourceEngine]（WebView + 原生 Promise），async/await 脚本不再卡死；
 *  - **可参与搜索**：脚本本身通常不提供 search，本类按其声明支持的平台走 [PlatformSearch] 原生检索，
 *    并把 songmid / hash / rid / songId 等平台标识完整放进 [Song.extra]；
 *  - 解析播放地址时把上述标识原样透传给脚本的 musicUrl handler，再对返回地址做一次真实探测，
 *    确保「点得动、放得出声」。
 */
class JsMusicSource(
    private val context: Context,
    val file: File,
    override val origin: String,
    val sourceUrl: String = ""
) : MusicSource {

    /** 文件原始内容（构造时读取一次；重新加载会重建实例） */
    private val rawCode: String = runCatching { file.readText() }.getOrElse { "" }

    private val headerName: String = parseMeta("name") ?: file.nameWithoutExtension
    private val headerVersion: String = parseMeta("version") ?: ""
    private val headerAuthor: String = parseMeta("author") ?: ""

    private val engineLazy = lazy { LxSourceEngine(context, rawCode, file.name) }

    val engine: LxSourceEngine
        get() = engineLazy.value

    override val id: String = file.nameWithoutExtension
    override val displayName: String
        get() = engine.takeIf { it.isStarted }?.metaName?.takeIf { it.isNotBlank() } ?: headerName
    override val builtin: Boolean = false
    override val version: String
        get() = engine.takeIf { it.isStarted }?.metaVersion?.takeIf { it.isNotBlank() } ?: headerVersion
    override val author: String
        get() = engine.takeIf { it.isStarted }?.metaAuthor?.takeIf { it.isNotBlank() } ?: headerAuthor
    override val supportedSources: List<String>
        get() = engine.takeIf { it.isStarted }?.sources ?: preParseSources()
    override val qualities: List<String>
        get() = engine.takeIf { it.isStarted }?.qualities.orEmpty()
    override val searchable: Boolean
        get() = supportedSources.isNotEmpty()

    override val lastError: String?
        get() = engine.lastError

    private fun parseMeta(key: String): String? {
        val head = rawCode.take(4000)
        val m = Regex("@$key\\s+([^\\r\\n*]+)").find(head) ?: return null
        return m.groupValues[1].trim().ifBlank { null }
    }

    /** 启动前粗解析脚本声明了哪些平台，用于 UI 展示与搜索路由 */
    private fun preParseSources(): List<String> {
        val keys = mutableListOf<String>()
        val m = Regex("sources\\s*:\\s*\\{([^{}]*)\\}").find(rawCode) ?: return keys
        Regex("\\b(kw|kg|tx|wy|mg)\\b\\s*:").findAll(m.groupValues[1]).forEach { keys.add(it.groupValues[1]) }
        return keys.distinct()
    }

    // ------------------------------------------------------------------ 搜索

    override fun search(keyword: String): List<Song> {
        if (keyword.isBlank()) return emptyList()
        val platforms = supportedSources.take(2)
        if (platforms.isEmpty()) {
            return emptyList()
        }
        val out = mutableListOf<Song>()
        for (platform in platforms) {
            val tracks = PlatformSearch.search(platform, keyword, 10)
            tracks.forEach { t ->
                out.add(
                    Song(
                        id = "${id}_${t.source}_${t.id}",
                        title = t.title,
                        artist = t.artist,
                        sourceId = id,
                        sourceName = "${displayName}·${PlatformSearch.platformName(t.source)}",
                        album = t.album,
                        durationMs = t.durationMs,
                        extra = t.extra + ("source" to t.source)
                    )
                )
            }
        }
        return out
    }

    // ------------------------------------------------------------------ 解析播放地址

    override fun resolvePlayUrl(song: Song): String? {
        val platform = song.platform.ifBlank { supportedSources.firstOrNull() ?: return null }
        val info = buildMusicInfo(song, platform)
        val raw = engine.resolveMusicUrl(platform, info, qualities.ifEmpty { listOf("320k", "128k") })
            ?: return null
        val probe = HttpUtil.probe(raw, mapOf("Referer" to refererOf(platform)), 15000)
        if (!probe.ok) {
            lastErrorInternal = "脚本返回的地址不可播放（${probe.reason}）"
            return null
        }
        lastErrorInternal = null
        return probe.finalUrl.ifBlank { raw }
    }

    private var lastErrorInternal: String? = null

    private fun buildMusicInfo(song: Song, platform: String): org.json.JSONObject {
        val info = org.json.JSONObject()
        info.put("name", song.title)
        info.put("singer", song.artist)
        info.put("album", song.album)
        info.put("source", platform)
        info.put("songmid", song.extra["songmid"] ?: song.extra["hash"] ?: song.extra["rid"] ?: "")
        info.put("hash", song.extra["hash"] ?: "")
        info.put("rid", song.extra["rid"] ?: "")
        info.put("songId", song.extra["songId"] ?: song.extra["songmid"] ?: "")
        info.put("duration", (song.durationMs / 1000).toString())
        info.put("interval", (song.durationMs / 1000).toString())
        info.put("albumId", song.extra["album_id"] ?: "")
        info.put("copyrightId", song.extra["copyrightId"] ?: "")
        info.put("img", "")
        // 兜底：把搜索阶段拿到的全部平台标识原样带过去
        song.extra.forEach { (k, v) ->
            if (!info.has(k) && v.isNotBlank()) info.put(k, v)
        }
        return info
    }

    private fun refererOf(platform: String): String = when (platform) {
        "kw" -> "http://www.kuwo.cn/"
        "kg" -> "https://www.kugou.com/"
        "tx" -> "https://y.qq.com/"
        "wy" -> "https://music.163.com/"
        else -> "https://music.163.com/"
    }

    // ------------------------------------------------------------------ 可用性检测

    override fun checkHealth(): Pair<Boolean, String> {
        if (rawCode.isBlank()) return false to "脚本文件为空或不可读"
        if (!engine.ensureStarted(35000)) {
            return false to (engine.lastError ?: "脚本加载失败")
        }
        val platforms = supportedSources
        if (platforms.isEmpty()) {
            return true to "脚本已加载（v${version.ifBlank { "?" }}），未声明平台能力"
        }
        val platform = platforms.first()
        val tracks = PlatformSearch.search(platform, "周杰伦", 3)
        if (tracks.isEmpty()) {
            return true to "脚本已加载，${PlatformSearch.platformName(platform)}搜索无响应"
        }
        val t = tracks.first()
        val song = Song(
            id = "${id}_${t.source}_${t.id}",
            title = t.title,
            artist = t.artist,
            sourceId = id,
            sourceName = displayName,
            album = t.album,
            durationMs = t.durationMs,
            extra = t.extra + ("source" to t.source)
        )
        val url = resolvePlayUrl(song)
        return if (url != null) {
            true to "可搜索并可解析播放地址（${t.title}）"
        } else {
            false to "脚本可加载，但取不到可播放地址：${engine.lastError ?: lastErrorInternal ?: "未知原因"}"
        }
    }

    override fun close() {
        runCatching { engineLazy.value.close() }
    }

    override fun toString(): String = "JsMusicSource(${file.name}, origin=$origin)"
}
