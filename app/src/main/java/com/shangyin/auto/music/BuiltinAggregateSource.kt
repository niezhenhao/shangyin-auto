package com.shangyin.auto.music

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * v4.3.3 轨道A：上音内置音源（Kotlin 原生聚合实现）。
 *
 * 与轨道B（lx 脚本音源）的区别：
 * - 本实现完全在 Kotlin 侧完成检索与取流，不依赖 WebView / lx 宿主；
 * - 每个通道的端点由 [AggregateEndpoints] 配置，主用失败自动切到备用端点；
 * - 对外统一显示「上音内置音源」，不展示具体平台名（平台标识只放进 Song.extra 供取流使用）。
 */
class BuiltinAggregateSource(private val context: Context) : MusicSource {

    override val id: String = ID
    override val displayName: String = "上音内置音源"
    override val builtin: Boolean = true
    override val track: String = MusicSource.TRACK_A
    override val searchable: Boolean = true
    override val qualities: List<String> = listOf("320k", "128k")
    override val origin: String = "内置聚合"

    override var lastError: String? = null
        private set

    /** 各通道最近一次失败原因，自检面板按通道展示 */
    private val channelNotes: MutableMap<String, String> = Collections.synchronizedMap(LinkedHashMap())

    fun channelNote(ch: String): String? = channelNotes[ch]

    fun snapshotNotes(): Map<String, String> = synchronized(channelNotes) { LinkedHashMap(channelNotes) }

    // ------------------------------------------------------------------ 搜索

    override fun search(keyword: String): List<Song> {
        lastError = null
        channelNotes.clear()
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(PLATFORMS.size)
        return try {
            val futures = PLATFORMS.map { p ->
                pool.submit(Callable {
                    runCatching { searchPlatform(p, kw) }.getOrElse { e ->
                        channelNotes[AggregateEndpoints.searchChannelOf(p)] = reason(e)
                        emptyList()
                    }
                })
            }
            val out = ArrayList<Song>()
            val seen = HashSet<String>()
            for (f in futures) {
                val part = runCatching { f.get(SEARCH_BUDGET_MS, TimeUnit.MILLISECONDS) }.getOrElse { emptyList<Song>() }
                for (s in part) {
                    val key = "${s.title}|${s.artist}"
                    if (seen.add(key)) out.add(s)
                }
            }
            if (out.isEmpty()) {
                val detail = snapshotNotes().entries.joinToString("；") { "${AggregateEndpoints.label(it.key)}：${it.value}" }
                lastError = detail.ifBlank { "聚合通道均无结果" }
            }
            out.take(MAX_RESULT)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun searchPlatform(platform: String, keyword: String): List<Song> {
        val ch = AggregateEndpoints.searchChannelOf(platform)
        val eps = AggregateEndpoints.endpoints(context, ch)
        val notes = ArrayList<String>()
        for ((index, ep) in eps.withIndex()) {
            val url = ep.replace("{kw}", HttpUtil.enc(keyword))
            val attempt = runCatching { fetchSearchList(platform, url) }
            attempt.getOrNull()?.let {
                if (it.isNotEmpty()) {
                    channelNotes[ch] = "可搜（${it.size} 条，端点${index + 1}）"
                    return it
                }
            }
            val why = attempt.exceptionOrNull()?.let { reason(it) } ?: "返回 0 条"
            notes.add("端点${index + 1} $why")
        }
        val msg = notes.joinToString("，").ifBlank { "无可用端点" }
        channelNotes[ch] = msg
        throw IllegalStateException(msg)
    }

    private fun fetchSearchList(platform: String, url: String): List<Song> {
        val resp = HttpUtil.get(url, AggregateEndpoints.headersFor(AggregateEndpoints.searchChannelOf(platform)), SEARCH_TIMEOUT_MS)
        if (!resp.ok) throw IllegalStateException("接口错误码 ${resp.statusCode}")
        val j = parseJson(resp.body)
        return when (platform) {
            "kw" -> parseKwSearch(j)
            "wy" -> parseWySearch(j)
            else -> parseTxSearch(j)
        }
    }

    private fun parseKwSearch(j: JSONObject): List<Song> {
        val arr = j.optJSONArray("abslist")
            ?: j.optJSONObject("data")?.optJSONArray("abslist")
            ?: JSONArray()
        val list = ArrayList<Song>()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val name = clean(it.optString("SONGNAME").ifBlank { it.optString("name") })
            val rid = it.optString("MUSICRID").ifBlank { it.optString("rid") }.removePrefix("MUSIC_").trim()
            if (name.isBlank() || rid.isBlank()) continue
            val dur = it.optString("DURATION").toLongOrNull() ?: 0L
            list.add(
                Song(
                    id = "agg_kw_$rid",
                    title = name,
                    artist = clean(it.optString("ARTIST")),
                    sourceId = id,
                    sourceName = displayName,
                    album = clean(it.optString("ALBUM")),
                    durationMs = if (dur > 0 && dur < 10_000) dur * 1000 else dur,
                    extra = mapOf(
                        "source" to "kw",
                        "rid" to rid,
                        "songmid" to rid,
                        "album_id" to it.optString("ALBUMID")
                    )
                )
            )
        }
        return list
    }

    private fun parseWySearch(j: JSONObject): List<Song> {
        val arr = j.optJSONObject("result")?.optJSONArray("songs") ?: JSONArray()
        val list = ArrayList<Song>()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val name = clean(it.optString("name"))
            val sid = it.optString("id")
            if (name.isBlank() || sid.isBlank()) continue
            val artists = it.optJSONArray("artists") ?: it.optJSONArray("ar") ?: JSONArray()
            val names = ArrayList<String>()
            for (k in 0 until artists.length()) {
                val a = artists.optJSONObject(k)?.optString("name").orEmpty()
                if (a.isNotBlank()) names.add(a)
            }
            val album = it.optJSONObject("album") ?: it.optJSONObject("al")
            list.add(
                Song(
                    id = "agg_wy_$sid",
                    title = name,
                    artist = clean(names.joinToString("/")),
                    sourceId = id,
                    sourceName = displayName,
                    album = clean(album?.optString("name").orEmpty()),
                    durationMs = it.optLong("duration", 0L),
                    extra = mapOf(
                        "source" to "wy",
                        "songId" to sid,
                        "songmid" to sid,
                        "album_id" to (album?.optString("id") ?: "")
                    )
                )
            )
        }
        return list
    }

    private fun parseTxSearch(j: JSONObject): List<Song> {
        val arr = j.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") ?: JSONArray()
        val list = ArrayList<Song>()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val name = clean(it.optString("title").ifBlank { it.optString("name") })
            val mid = it.optString("mid").ifBlank { it.optString("songmid") }
            if (name.isBlank() || mid.isBlank()) continue
            val singers = it.optJSONArray("singer") ?: JSONArray()
            val names = ArrayList<String>()
            for (k in 0 until singers.length()) {
                val s = singers.optJSONObject(k)?.optString("name").orEmpty()
                if (s.isNotBlank()) names.add(s)
            }
            val album = it.optJSONObject("album")
            list.add(
                Song(
                    id = "agg_tx_$mid",
                    title = name,
                    artist = clean(names.joinToString("/")),
                    sourceId = id,
                    sourceName = displayName,
                    album = clean(album?.optString("name").orEmpty()),
                    durationMs = it.optLong("interval", 0L) * 1000,
                    extra = mapOf(
                        "source" to "tx",
                        "songmid" to mid,
                        "songId" to mid,
                        "album_id" to (album?.optString("id") ?: "")
                    )
                )
            )
        }
        return list
    }

    // ------------------------------------------------------------------ 取流

    override fun resolvePlayUrl(song: Song): String? {
        lastError = null
        val platform = song.platform.ifBlank { platformFromId(song.id) }
        val ch = if (platform.isBlank()) AggregateEndpoints.CH_TX_RESOLVE else AggregateEndpoints.resolveChannelOf(platform)
        val eps = AggregateEndpoints.endpoints(context, ch)
        val notes = ArrayList<String>()
        for ((index, ep) in eps.withIndex()) {
            val attempt = runCatching { fetchPlayUrl(platform.ifBlank { "tx" }, ep, song) }
            val raw = attempt.getOrNull()
            if (!raw.isNullOrBlank()) {
                val check = runCatching {
                    HttpUtil.verifyMedia(raw, mapOf("User-Agent" to HttpUtil.UA_MOBILE), VERIFY_TIMEOUT_MS)
                }.getOrNull()
                if (check != null && check.ok) return check.finalUrl
                notes.add("端点${index + 1} 直链不可播（${check?.reason ?: "校验异常"}）")
                continue
            }
            val why = attempt.exceptionOrNull()?.let { reason(it) } ?: "未取到直链"
            notes.add("端点${index + 1} $why")
        }
        lastError = notes.joinToString("；").ifBlank { "无可用取流端点" }
        return null
    }

    /**
     * v4.3.3 双轨：带占位符的端点走 GET 直取。
     * - kw + {id}：酷我官方 anti 接口，响应体为纯文本直链；
     * - tx + {vkey}：QQ 官方 musicu.fcg，解析 midurlinfo[0].purl 与 sip。
     * 返回 null 表示该端点不是模板端点，交由原聚合 POST 协议处理。
     */
    private fun fetchTemplateUrl(platform: String, endpoint: String, song: Song): String? {
        if (platform == "kw" && endpoint.contains("{id}")) {
            val rid = ridOf(song)
            if (rid.isBlank()) throw IllegalStateException("缺少歌曲 rid")
            val url = endpoint.replace("{id}", rid)
            val resp = HttpUtil.get(
                url,
                AggregateEndpoints.headersFor(AggregateEndpoints.CH_KW_RESOLVE),
                RESOLVE_TIMEOUT_MS
            )
            if (!resp.ok) throw IllegalStateException("接口错误码 ${resp.statusCode}")
            return directOf(resp.body, "直链")
        }
        if (platform == "tx" && endpoint.contains("{vkey}")) {
            val sid = song.extra["songmid"].orEmpty()
                .ifBlank { song.id.removePrefix("agg_tx_") }.trim()
            if (sid.isBlank()) throw IllegalStateException("缺少歌曲 songmid")
            val vkey = runCatching {
                java.net.URLEncoder.encode(AggregateEndpoints.vkeyPayload(sid), "UTF-8")
            }.getOrElse { throw IllegalStateException("vkey 参数编码失败") }
            val url = endpoint.replace("{vkey}", vkey)
            val resp = HttpUtil.get(
                url,
                AggregateEndpoints.headersFor(AggregateEndpoints.CH_TX_RESOLVE),
                RESOLVE_TIMEOUT_MS
            )
            if (!resp.ok) throw IllegalStateException("接口错误码 ${resp.statusCode}")
            val j = parseJson(resp.body)
            val data = j.optJSONObject("req_0")?.optJSONObject("data")
            val info = data?.optJSONArray("midurlinfo")?.optJSONObject(0)
            val purl = info?.optString("purl").orEmpty().trim()
            if (purl.isBlank()) {
                val ret = info?.optLong("result", 0L) ?: 0L
                throw IllegalStateException(
                    if (ret != 0L) "无版权（result=$ret）" else "无版权（接口未返回 purl）"
                )
            }
            val sip = data?.optJSONArray("sip")?.optString(0).orEmpty()
            return if (purl.startsWith("http")) purl else sip + purl
        }
        return null
    }

    /** 纯文本直链响应：直链原样返回；HTML / 无版权按分类抛错 */
    private fun directOf(body: String, what: String): String {
        val s = body.replace("\uFEFF", "").trim()
        if (s.startsWith("http")) return s.lineSequence().first().trim()
        if (s.startsWith("<")) throw IllegalStateException("返回 HTML（非${what}响应）")
        runCatching { firstUrl(JSONObject(s), 0) }.getOrNull()
            ?.let { return it }
        throw IllegalStateException("无版权（接口未给出${what}）")
    }

    private fun ridOf(song: Song): String = song.extra["rid"].orEmpty()
        .ifBlank { song.extra["songmid"].orEmpty() }
        .ifBlank { song.id.removePrefix("agg_kw_") }
        .removePrefix("MUSIC_")
        .trim()

    private fun fetchPlayUrl(platform: String, endpoint: String, song: Song): String {
        // 模板端点（含 {id} / {vkey} 占位符）走官方直取，非模板端点返回 null 继续原协议
        fetchTemplateUrl(platform, endpoint, song)?.let { return it }
        return when (platform) {
            "kw" -> {
                val rid = song.extra["rid"].orEmpty()
                    .ifBlank { song.extra["songmid"].orEmpty() }
                    .ifBlank { song.id.removePrefix("agg_kw_") }
                    .removePrefix("MUSIC_")
                    .trim()
                if (rid.isBlank()) throw IllegalStateException("缺少歌曲 rid")
                val payload = JSONObject().apply {
                    put("source", "kw")
                    put("type", "320k")
                    put(
                        "musicInfo",
                        JSONObject().apply {
                            put("source", "kw")
                            put("songmid", rid)
                            put("rid", rid)
                            put("name", song.title)
                            put("singer", song.artist)
                        }
                    )
                }
                val resp = HttpUtil.postJson(endpoint, AggregateEndpoints.headersFor(AggregateEndpoints.CH_KW_RESOLVE), payload.toString(), RESOLVE_TIMEOUT_MS)
                if (!resp.ok) throw IllegalStateException("接口错误码 ${resp.statusCode}")
                pickKwUrl(parseJson(resp.body))
                    ?: throw IllegalStateException("无版权（接口未给出直链）")
            }
            "wy" -> {
                val sid = song.extra["songId"].orEmpty()
                    .ifBlank { song.extra["songmid"].orEmpty() }
                    .ifBlank { song.id.removePrefix("agg_wy_") }
                if (sid.isBlank()) throw IllegalStateException("缺少歌曲 id")
                endpoint.replace("{id}", sid).replace("{name}", HttpUtil.enc(song.title))
            }
            else -> {
                val nm = song.title.trim()
                if (nm.isBlank()) throw IllegalStateException("缺少歌名")
                val url = endpoint.replace("{name}", HttpUtil.enc(nm))
                    .replace("{id}", song.extra["songmid"].orEmpty())
                val resp = HttpUtil.get(url, AggregateEndpoints.headersFor(AggregateEndpoints.CH_TX_RESOLVE), RESOLVE_TIMEOUT_MS)
                if (!resp.ok) throw IllegalStateException("接口错误码 ${resp.statusCode}")
                val j = parseJson(resp.body)
                val code = j.optString("code")
                val u = j.optString("music_url").ifBlank { j.optString("url") }
                    .ifBlank { j.optJSONObject("data")?.optString("url").orEmpty() }
                    .ifBlank { j.optJSONObject("data")?.optString("music_url").orEmpty() }
                if (u.startsWith("http")) u
                else throw IllegalStateException("无版权（接口 code=$code 未给出直链）")
            }
        }
    }

    /** 解析 kw 聚合接口响应：200 直出，303 走二段式二次请求 */
    private fun pickKwUrl(j: JSONObject): String? {
        val code = j.optInt("code", -1)
        if (code == 200) {
            val d = j.opt("data")
            if (d is String && d.startsWith("http")) return d
            val o = d as? JSONObject
            o?.optString("url")?.takeIf { it.startsWith("http") }?.let { return it }
        }
        if (code == 303) {
            val data = j.optJSONObject("data") ?: return null
            val req = data.optJSONObject("request") ?: return null
            val next = req.optString("url")
            if (!next.startsWith("http")) return null
            val opts = req.optJSONObject("options") ?: JSONObject()
            val headers = LinkedHashMap<String, String>()
            opts.optJSONObject("headers")?.let { h ->
                val keys = h.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    headers[k] = h.optString(k)
                }
            }
            if (headers.keys.none { it.equals("User-Agent", true) }) {
                headers["User-Agent"] = HttpUtil.UA_MOBILE
            }
            val method = opts.optString("method", "GET").uppercase()
            val second = if (method == "POST") {
                val body = when (val b = opts.opt("body")) {
                    is JSONObject -> b.toString()
                    is String -> b
                    else -> "{}"
                }
                HttpUtil.postJson(next, headers, body, RESOLVE_TIMEOUT_MS)
            } else {
                HttpUtil.get(next, headers, RESOLVE_TIMEOUT_MS)
            }
            if (!second.ok) return null
            val up = runCatching { JSONObject(second.body) }.getOrNull() ?: return null
            data.optJSONObject("response")?.optString("url")
                ?.replace("\\/", "/")
                ?.takeIf { it.startsWith("http") }?.let { return it }
            return firstUrl(up, 0)
        }
        return firstUrl(j, 0)
    }

    /** 在任意 JSON 结构里找第一个 http(s) 地址，优先取字段名含 url 的值 */
    private fun firstUrl(node: Any?, depth: Int): String? {
        if (depth > 6 || node == null) return null
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = node.opt(k)
                    if (v is String && v.startsWith("http") && k.contains("url", true)) return v
                }
                val keys2 = node.keys()
                while (keys2.hasNext()) {
                    val k = keys2.next()
                    firstUrl(node.opt(k), depth + 1)?.let { return it }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    firstUrl(node.opt(i), depth + 1)?.let { return it }
                }
            }
            is String -> if (node.startsWith("http") && node.length > 12) return node
        }
        return null
    }

    // ------------------------------------------------------------------ 自检

    override fun checkHealth(): Pair<Boolean, String> {
        channelNotes.clear()
        val probeKw = "发如雪"
        val lines = ArrayList<String>()
        var okCount = 0
        for (p in PLATFORMS) {
            val ch = AggregateEndpoints.searchChannelOf(p)
            val r = runCatching { searchPlatform(p, probeKw) }
            val songs = r.getOrNull().orEmpty()
            if (songs.isEmpty()) {
                val why = r.exceptionOrNull()?.let { reason(it) } ?: channelNotes[ch] ?: "无结果"
                lines.add("${AggregateEndpoints.label(ch)} 搜索失败：$why")
                continue
            }
            val first = songs.first()
            val played = runCatching { resolvePlayUrl(first) }.getOrNull()
            if (!played.isNullOrBlank()) {
                okCount++
                lines.add("${AggregateEndpoints.label(ch)} 可搜可播：${first.title} - ${first.artist}")
            } else {
                lines.add("${AggregateEndpoints.label(ch)} 可搜不可播：${lastError ?: "取流失败"}")
            }
        }
        val detail = lines.joinToString("；")
        val ok = okCount > 0
        if (!ok) lastError = detail
        return ok to (if (ok) "聚合通道可用（$okCount/${PLATFORMS.size} 路）：$detail" else "聚合通道全部失败：$detail")
    }

    // ------------------------------------------------------------------ 工具

    private fun platformFromId(songId: String): String = when {
        songId.startsWith("agg_kw_") -> "kw"
        songId.startsWith("agg_wy_") -> "wy"
        songId.startsWith("agg_tx_") -> "tx"
        else -> ""
    }

    private fun parseJson(text: String): JSONObject {
        val s = text.replace("\uFEFF", "").trim()
        if (s.isEmpty()) throw IllegalStateException("响应为空")
        runCatching { return JSONObject(s) }
        val i = s.indexOf('{')
        val j = s.lastIndexOf('}')
        if (i >= 0 && j > i) runCatching { return JSONObject(s.substring(i, j + 1)) }
        throw IllegalStateException(
            if (s.startsWith("<")) "返回 HTML（非接口 JSON）" else "返回非 JSON：${s.take(60)}"
        )
    }

    private fun clean(v: String): String =
        v.replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("<[^>]+>"), "")
            .trim()

    private fun reason(t: Throwable): String {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 5) {
            val msg = cur.message.orEmpty()
            val low = msg.lowercase()
            if (cur is java.net.SocketTimeoutException ||
                low.contains("timed out") || low.contains("timeout") || msg.contains("超时")
            ) {
                return "超时（${RESOLVE_TIMEOUT_MS / 1000}s 无响应）"
            }
            cur = cur.cause
            depth++
        }
        val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return if (msg.startsWith("<")) "返回 HTML（非接口 JSON）" else msg
    }

    companion object {
        const val ID = "builtin_aggregate"

        private val PLATFORMS = listOf("kw", "wy", "tx")
        private const val MAX_RESULT = 40
        private const val SEARCH_TIMEOUT_MS = 12_000
        private const val SEARCH_BUDGET_MS = 16_000L
        private const val RESOLVE_TIMEOUT_MS = 15_000
        private const val VERIFY_TIMEOUT_MS = 12_000
    }
}
