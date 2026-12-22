package com.shangyin.auto.music

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * v4.3.3：在线目录接口层。
 *
 * 这里只负责「元数据与目录」——搜索、专辑、歌单、MV、排行榜、bilibili 音视频信息，
 * 全部为实测可用的公开接口（网易云 Web 目录接口、QQ 音乐榜单接口、bilibili WBI 接口）。
 * 音频直链的获取仍交给 lx 脚本宿主（[JsMusicSource]）或 bilibili 播放地址接口，
 * 两者分工明确：目录不取流，取流不走目录。
 *
 * 所有方法均为阻塞式网络调用，必须在 IO 线程执行。
 */
object CatalogApi {

    private const val UA_PC =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    /** 网易云目录接口请求头 */
    private val NETEASE_HEADERS = mapOf(
        "User-Agent" to UA_PC,
        "Referer" to "https://music.163.com/",
        "Accept" to "application/json, text/plain, */*"
    )

    /** bilibili 接口请求头（缺 Referer 会被拒绝） */
    val BILI_HEADERS = mapOf(
        "User-Agent" to UA_PC,
        "Referer" to "https://www.bilibili.com/",
        "Origin" to "https://www.bilibili.com"
    )

    private val QQ_HEADERS = mapOf(
        "User-Agent" to UA_PC,
        "Referer" to "https://y.qq.com/",
        "Content-Type" to "application/json"
    )

    // ------------------------------------------------------------------ 数据模型

    data class AlbumRef(val id: Long, val name: String, val cover: String, val artist: String, val count: Int)

    data class PlaylistRef(val id: Long, val name: String, val cover: String, val creator: String, val count: Int)

    data class MvRef(val id: Long, val name: String, val cover: String, val artist: String, val playCount: Long)

    data class BiliRef(val bvid: String, val title: String, val author: String, val cover: String, val durationSec: Int)

    data class ChartRef(val id: Int, val name: String, val cover: String = "")

    data class MvSource(val url: String, val name: String, val cover: String)

    // ------------------------------------------------------------------ 工具

    private fun json(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

    private fun neteaseGet(url: String, timeout: Int = 15000): JSONObject? {
        val resp = runCatching { HttpUtil.get(url, NETEASE_HEADERS, timeout) }.getOrNull() ?: return null
        if (resp.statusCode !in 200..299) return null
        return json(resp.body)
    }

    /** 网易云歌曲 JSON → [Song]（sourceId 为 catalog_wy，解析时再交给 lx 脚本） */
    private fun songFromNetease(o: JSONObject): Song? {
        val id = o.optLong("id", 0L)
        val name = o.optString("name", o.optString("title", ""))
        if (name.isBlank()) return null
        val artists = StringBuilder()
        val ar = o.optJSONArray("artists") ?: o.optJSONArray("ar")
        if (ar != null) {
            for (i in 0 until ar.length()) {
                val a = ar.optJSONObject(i) ?: continue
                if (artists.isNotEmpty()) artists.append('/')
                artists.append(a.optString("name", ""))
            }
        }
        val albumObj = o.optJSONObject("album") ?: o.optJSONObject("al")
        val album = albumObj?.optString("name", "") ?: ""
        val dur = o.optLong("duration", o.optLong("dt", 0L))
        val extra = LinkedHashMap<String, String>()
        extra["platform"] = "wy"
        extra["songId"] = id.toString()
        extra["resolver"] = "lx"
        val pic = albumObj?.optString("picUrl", "") ?: ""
        if (pic.isNotBlank()) extra["pic"] = pic
        return Song(
            id = "wy_$id",
            title = name,
            artist = artists.toString(),
            sourceId = SOURCE_ID_WY,
            sourceName = "上音内置音源",
            playUrl = "",
            localUri = "",
            album = album,
            durationMs = dur,
            extra = extra
        )
    }

    const val SOURCE_ID_WY = "catalog_wy"
    const val SOURCE_ID_TX = "catalog_tx"
    const val SOURCE_ID_BILI = "catalog_bili"

    // ------------------------------------------------------------------ 搜索：音乐

    /** 网易云单曲搜索（元数据），最多 [limit] 条 */
    fun searchSongs(keyword: String, limit: Int = 30, offset: Int = 0): List<Song> {
        val url = "https://music.163.com/api/search/get/web?s=${HttpUtil.enc(keyword)}" +
            "&type=1&limit=$limit&offset=$offset"
        val root = neteaseGet(url) ?: return emptyList()
        val result = root.optJSONObject("result") ?: return emptyList()
        val arr = result.optJSONArray("songs") ?: return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            songFromNetease(o)?.let { out.add(it) }
        }
        return out
    }

    // ------------------------------------------------------------------ 搜索：专辑 / 歌单 / MV

    fun searchAlbums(keyword: String, limit: Int = 20): List<AlbumRef> {
        val url = "https://music.163.com/api/search/get/web?s=${HttpUtil.enc(keyword)}" +
            "&type=10&limit=$limit&offset=0"
        val arr = neteaseGet(url)?.optJSONObject("result")?.optJSONArray("albums") ?: return emptyList()
        val out = ArrayList<AlbumRef>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val artist = o.optJSONObject("artist")?.optString("name", "")
                ?: o.optString("artistName", "")
            out.add(
                AlbumRef(
                    id = o.optLong("id", 0L),
                    name = o.optString("name", ""),
                    cover = o.optString("picUrl", o.optString("blurPicUrl", "")),
                    artist = artist,
                    count = o.optInt("size", 0)
                )
            )
        }
        return out
    }

    fun searchPlaylists(keyword: String, limit: Int = 20): List<PlaylistRef> {
        val url = "https://music.163.com/api/search/get/web?s=${HttpUtil.enc(keyword)}" +
            "&type=1000&limit=$limit&offset=0"
        val arr = neteaseGet(url)?.optJSONObject("result")?.optJSONArray("playlists") ?: return emptyList()
        val out = ArrayList<PlaylistRef>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                PlaylistRef(
                    id = o.optLong("id", 0L),
                    name = o.optString("name", ""),
                    cover = o.optString("coverImgUrl", o.optString("picUrl", "")),
                    creator = o.optJSONObject("creator")?.optString("nickname", "") ?: "",
                    count = o.optInt("trackCount", o.optInt("songCount", 0))
                )
            )
        }
        return out
    }

    fun searchMvs(keyword: String, limit: Int = 20): List<MvRef> {
        val url = "https://music.163.com/api/search/get/web?s=${HttpUtil.enc(keyword)}" +
            "&type=1004&limit=$limit&offset=0"
        val arr = neteaseGet(url)?.optJSONObject("result")?.optJSONArray("mvs") ?: return emptyList()
        val out = ArrayList<MvRef>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                MvRef(
                    id = o.optLong("id", 0L),
                    name = o.optString("name", ""),
                    cover = o.optString("cover", o.optString("picUrl", "")),
                    artist = o.optString("artistName", ""),
                    playCount = o.optLong("playCount", 0L)
                )
            )
        }
        return out
    }

    // ------------------------------------------------------------------ 专辑 / 歌单曲目

    fun albumSongs(albumId: Long): List<Song> {
        val root = neteaseGet("https://music.163.com/api/album/$albumId") ?: return emptyList()
        val album = root.optJSONObject("album") ?: return emptyList()
        val albumName = album.optString("name", "")
        val arr = album.optJSONArray("songs") ?: return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val s = songFromNetease(o) ?: continue
            out.add(if (s.album.isBlank()) s.copy(album = albumName) else s)
        }
        return out
    }

    /**
     * 歌单全部曲目：先取 playlist detail 拿 trackIds（tracks 只回前 10 条），
     * 再用 song/detail 批量补元数据，避免「歌单只显示 10 首」的残缺。
     */
    fun playlistSongs(playlistId: Long): List<Song> {
        val root = neteaseGet(
            "https://music.163.com/api/v6/playlist/detail?id=$playlistId&n=1000&s=0", 20000
        ) ?: return emptyList()
        val pl = root.optJSONObject("playlist") ?: return emptyList()
        val ids = ArrayList<Long>()
        pl.optJSONArray("trackIds")?.let { arr ->
            for (i in 0 until arr.length()) {
                val id = arr.optJSONObject(i)?.optLong("id", 0L) ?: 0L
                if (id > 0) ids.add(id)
            }
        }
        if (ids.isEmpty()) {
            val tracks = pl.optJSONArray("tracks") ?: return emptyList()
            val out = ArrayList<Song>(tracks.length())
            for (i in 0 until tracks.length()) {
                val o = tracks.optJSONObject(i) ?: continue
                songFromNetease(o)?.let { out.add(it) }
            }
            return out
        }
        val out = ArrayList<Song>(ids.size)
        ids.chunked(100).forEach { chunk ->
            val c = JSONArray()
            chunk.forEach { id -> c.put(JSONObject().put("id", id)) }
            val resp = runCatching {
                HttpUtil.postForm(
                    "https://music.163.com/api/v3/song/detail",
                    NETEASE_HEADERS,
                    mapOf("c" to c.toString()),
                    20000
                )
            }.getOrNull() ?: return@forEach
            val songs = json(resp.body)?.optJSONArray("songs") ?: return@forEach
            for (i in 0 until songs.length()) {
                val o = songs.optJSONObject(i) ?: continue
                songFromNetease(o)?.let { out.add(it) }
            }
        }
        return out
    }

    // ------------------------------------------------------------------ MV 播放地址

    /** 取 MV 播放地址（优先生成 480P，失败回退 240P） */
    fun mvSource(mvId: Long): MvSource? {
        val detail = neteaseGet("https://music.163.com/api/mv/detail?id=$mvId&type=mp4")
        val d = detail?.optJSONObject("data")
        val name = d?.optString("name", "") ?: ""
        val cover = d?.optString("cover", "") ?: ""
        val urlRoot = neteaseGet("https://music.163.com/api/song/enhance/play/mv/url?id=$mvId&r=1080")
        val url = urlRoot?.optJSONObject("data")?.optString("url", "") ?: ""
        if (url.isBlank()) return null
        return MvSource(url, name, cover)
    }

    // ------------------------------------------------------------------ 排行榜（QQ 音乐，实测可用）

    private data class CacheEntry(val songs: List<Song>, val timestamp: Long)
    private val chartCache = ConcurrentHashMap<Int, CacheEntry>()
    private const val CHART_CACHE_TTL_MS = 24 * 60 * 60 * 1000L // 24 小时，每天自动更新

    /** 榜单列表：QQ 音乐 GetDetail 接口的 GetAll 返回真实榜单目录 */
    fun charts(): List<ChartRef> {
        val payload = JSONObject().apply {
            put("comm", JSONObject().put("ct", 24).put("cv", 0))
            put(
                "req_1", JSONObject()
                    .put("module", "musicToplist.ToplistInfoServer")
                    .put("method", "GetAll")
                    .put("param", JSONObject().put("offset", 0).put("num", 30).put("period", ""))
            )
        }.toString()
        val resp = runCatching {
            HttpUtil.postJson("https://u.y.qq.com/cgi-bin/musicu.fcg", QQ_HEADERS, payload, 15000)
        }.getOrNull() ?: return defaultCharts()
        val root = json(resp.body) ?: return defaultCharts()
        val data = root.optJSONObject("req_1")?.optJSONObject("data") ?: return defaultCharts()
        val groups = data.optJSONArray("group") ?: return defaultCharts()
        val out = ArrayList<ChartRef>()
        for (i in 0 until groups.length()) {
            val g = groups.optJSONObject(i) ?: continue
            val list = g.optJSONArray("toplist") ?: continue
            for (j in 0 until list.length()) {
                val o = list.optJSONObject(j) ?: continue
                val id = o.optInt("topId", 0)
                val name = o.optString("title", "")
                if (id > 0 && name.isNotBlank() && out.none { it.id == id }) {
                    out.add(ChartRef(id, name, o.optString("headPicUrl", o.optString("frontPicUrl", ""))))
                }
                if (out.size >= 24) break
            }
        }
        return if (out.isEmpty()) defaultCharts() else out
    }

    /** 榜单接口不可用时的兜底目录（榜单 id 为 QQ 音乐公开常量） */
    private fun defaultCharts(): List<ChartRef> = listOf(
        ChartRef(26, "热歌榜"),
        ChartRef(62, "飙升榜"),
        ChartRef(27, "新歌榜"),
        ChartRef(4, "流行指数榜"),
        ChartRef(201, "MV榜"),
        ChartRef(5, "内地榜"),
        ChartRef(59, "香港地区榜"),
        ChartRef(61, "台湾地区榜"),
        ChartRef(3, "欧美榜"),
        ChartRef(16, "韩国榜"),
        ChartRef(17, "日本榜")
    )

    /** 榜单曲目（取前 [limit] 首），结果按榜单 id 缓存 24 小时，每天自动更新 */
    fun chartSongs(chartId: Int, limit: Int = 50): List<Song> {
        val cached = chartCache[chartId]
        if (cached != null
            && cached.timestamp + CHART_CACHE_TTL_MS > System.currentTimeMillis()
            && cached.songs.size >= minOf(limit, 20)
        ) return cached.songs
        val payload = JSONObject().apply {
            put("comm", JSONObject().put("ct", 24).put("cv", 0))
            put(
                "detail", JSONObject()
                    .put("module", "musicToplist.ToplistInfoServer")
                    .put("method", "GetDetail")
                    .put("param", JSONObject().put("topId", chartId).put("offset", 0).put("num", limit).put("period", ""))
            )
        }.toString()
        val resp = runCatching {
            HttpUtil.postJson("https://u.y.qq.com/cgi-bin/musicu.fcg", QQ_HEADERS, payload, 15000)
        }.getOrNull() ?: return emptyList()
        val root = json(resp.body) ?: return emptyList()
        val data = root.optJSONObject("detail")?.optJSONObject("data") ?: return emptyList()
        val arr = data.optJSONArray("songInfoList") ?: return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title", "")
            if (title.isBlank()) continue
            val mid = o.optString("mid", "")
            val singers = StringBuilder()
            o.optJSONArray("singer")?.let { s ->
                for (k in 0 until s.length()) {
                    val n = s.optJSONObject(k)?.optString("name", "") ?: ""
                    if (n.isNotBlank()) {
                        if (singers.isNotEmpty()) singers.append('/')
                        singers.append(n)
                    }
                }
            }
            val extra = LinkedHashMap<String, String>()
            extra["platform"] = "tx"
            extra["songmid"] = mid
            extra["resolver"] = "lx"
            val album = o.optJSONObject("album")?.optString("name", "") ?: ""
            o.optJSONObject("album")?.optString("pmid", "")?.takeIf { it.isNotBlank() }?.let { extra["albumMid"] = it }
            out.add(
                Song(
                    id = "tx_$mid",
                    title = title,
                    artist = singers.toString(),
                    sourceId = SOURCE_ID_TX,
                    sourceName = "上音内置音源",
                    playUrl = "",
                    localUri = "",
                    album = album,
                    durationMs = o.optLong("interval", 0L) * 1000L,
                    extra = extra
                )
            )
        }
        if (out.isNotEmpty()) chartCache[chartId] = CacheEntry(out, System.currentTimeMillis())
        return out
    }

    // ------------------------------------------------------------------ bilibili（WBI 签名）

    private class WbiKeys(val mixinKey: String, val expiresAt: Long)

    @Volatile
    private var wbi: WbiKeys? = null

    private val MIXIN_TABLE = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    )

    private fun md5Hex(text: String): String {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        bytes.forEach { b ->
            val v = b.toInt() and 0xFF
            if (v < 16) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }

    /** 取 WBI 混入密钥（缓存 30 分钟） */
    private fun wbiKey(): String? {
        val cached = wbi
        if (cached != null && cached.expiresAt > System.currentTimeMillis()) return cached.mixinKey
        val resp = runCatching {
            HttpUtil.get("https://api.bilibili.com/x/web-interface/nav", BILI_HEADERS, 12000)
        }.getOrNull() ?: return cached?.mixinKey
        val root = json(resp.body) ?: return cached?.mixinKey
        val img = root.optJSONObject("data")?.optJSONObject("wbi_img")?.optString("img_url", "") ?: ""
        val sub = root.optJSONObject("data")?.optJSONObject("wbi_img")?.optString("sub_url", "") ?: ""
        if (img.isBlank() || sub.isBlank()) return cached?.mixinKey
        val imgName = img.substringAfterLast('/').substringBefore('.')
        val subName = sub.substringAfterLast('/').substringBefore('.')
        val orig = imgName + subName
        val sb = StringBuilder()
        MIXIN_TABLE.forEach { idx -> if (idx < orig.length) sb.append(orig[idx]) }
        val key = sb.toString()
        if (key.isBlank()) return cached?.mixinKey
        wbi = WbiKeys(key, System.currentTimeMillis() + 30 * 60 * 1000L)
        return key
    }

    /** bilibili 视频搜索（WBI 签名） */
    fun searchBili(keyword: String, page: Int = 1): List<BiliRef> {
        val mixin = wbiKey() ?: return emptyList()
        val params = linkedMapOf(
            "search_type" to "video",
            "keyword" to keyword,
            "page" to page.toString(),
            "page_size" to "30",
            "wts" to (System.currentTimeMillis() / 1000).toString()
        )
        val query = params.entries.joinToString("&") { (k, v) ->
            "$k=${HttpUtil.enc(v.filterNot { it in "!'()*" })}"
        }
        val url = "https://api.bilibili.com/x/web-interface/wbi/search/type?$query&w_rid=${md5Hex(query + mixin)}"
        val resp = runCatching { HttpUtil.get(url, BILI_HEADERS, 15000) }.getOrNull() ?: return emptyList()
        val root = json(resp.body) ?: return emptyList()
        val result = root.optJSONObject("data")?.optJSONArray("result") ?: return emptyList()
        val out = ArrayList<BiliRef>(result.length())
        for (i in 0 until result.length()) {
            val o = result.optJSONObject(i) ?: continue
            val bvid = o.optString("bvid", "")
            if (bvid.isBlank()) continue
            val title = o.optString("title", "")
                .replace("<em class=\"keyword\">", "").replace("</em>", "")
                .replace("&quot;", "\"")
            val pic = o.optString("pic", "").let { if (it.startsWith("//")) "https:$it" else it }
            out.add(
                BiliRef(
                    bvid = bvid,
                    title = title,
                    author = o.optString("author", ""),
                    cover = pic,
                    durationSec = parseDuration(o.optString("duration", "0:00"))
                )
            )
        }
        return out
    }

    private fun parseDuration(text: String): Int {
        val parts = text.split(':')
        return runCatching {
            when (parts.size) {
                2 -> parts[0].toInt() * 60 + parts[1].toInt()
                3 -> parts[0].toInt() * 3600 + parts[1].toInt() * 60 + parts[2].toInt()
                else -> text.toInt()
            }
        }.getOrDefault(0)
    }

    /** bilibili 分区排行榜（音乐区 rid=3） */
    fun biliRanking(): List<BiliRef> {
        val resp = runCatching {
            HttpUtil.get("https://api.bilibili.com/x/web-interface/ranking/v2?rid=3&type=all", BILI_HEADERS, 15000)
        }.getOrNull() ?: return emptyList()
        val root = json(resp.body) ?: return emptyList()
        val list = root.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        val out = ArrayList<BiliRef>(list.length())
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val bvid = o.optString("bvid", "")
            if (bvid.isBlank()) continue
            val pic = o.optString("pic", "").let { if (it.startsWith("//")) "https:$it" else it }
            out.add(
                BiliRef(
                    bvid = bvid,
                    title = o.optString("title", ""),
                    author = o.optJSONObject("owner")?.optString("name", "") ?: "",
                    cover = pic,
                    durationSec = o.optInt("duration", 0)
                )
            )
            if (out.size >= 50) break
        }
        return out
    }

    /** bilibili 音频直链：dash.audio 中取最高码率可播的一条 */
    fun biliAudio(bvid: String): Pair<String, String>? {
        val viewResp = runCatching {
            HttpUtil.get("https://api.bilibili.com/x/web-interface/view?bvid=$bvid", BILI_HEADERS, 15000)
        }.getOrNull() ?: return null
        val view = json(viewResp.body)?.optJSONObject("data") ?: return null
        val cid = view.optLong("cid", 0L)
        if (cid <= 0L) return null
        val playResp = runCatching {
            HttpUtil.get(
                "https://api.bilibili.com/x/player/playurl?bvid=$bvid&cid=$cid&fnval=16&fourk=1",
                BILI_HEADERS, 15000
            )
        }.getOrNull() ?: return null
        val data = json(playResp.body)?.optJSONObject("data") ?: return null
        val audios = data.optJSONObject("dash")?.optJSONArray("audio") ?: return null
        if (audios.length() == 0) return null
        // 按 bandwidth 升序尝试，优先最低码率（成功率高、加载快），失败由上层再换
        val candidates = ArrayList<Pair<Int, String>>()
        for (i in 0 until audios.length()) {
            val a = audios.optJSONObject(i) ?: continue
            val url = a.optString("baseUrl", a.optString("base_url", ""))
            if (url.isNotBlank()) candidates.add(a.optInt("bandwidth", 0) to url)
        }
        candidates.sortBy { it.first }
        candidates.forEach { (_, url) ->
            val check = runCatching { HttpUtil.verifyMedia(url, BILI_HEADERS, 12000) }.getOrNull()
            if (check != null && check.ok) return check.finalUrl.ifBlank { url } to url
        }
        return candidates.firstOrNull()?.let { it.second to it.second }
    }

    /** 首页推荐：榜单热歌 + 新歌混合去重（真实数据，非伪造） */
    fun recommend(limit: Int = 30): List<Song> {
        val out = LinkedHashMap<String, Song>()
        runCatching { chartSongs(26, 30) }.getOrDefault(emptyList()).forEach {
            out.putIfAbsent(it.title + "|" + it.artist, it)
        }
        if (out.size < limit) {
            runCatching { chartSongs(27, 20) }.getOrDefault(emptyList()).forEach {
                out.putIfAbsent(it.title + "|" + it.artist, it)
            }
        }
        return out.values.take(limit)
    }

    /**
     * 每日推荐：每次调用都直接从 QQ 音乐拉最新榜单（绕过缓存），池子 ~200+ 首。
     * - 不同天结果天然不同
     * - 同一天内每点一次自动换一批（shuffle + 偏移量）
     */
    private var dailyRefreshCounter = 0
    fun dailyRecommend(limit: Int = 20): List<Song> {
        val pool = LinkedHashMap<String, Song>()
        // 直接拉，绕过缓存，保证每次都是最新榜单
        listOf(26, 62, 27, 4).forEach { id ->
            runCatching { chartSongsFresh(id, 60) }.getOrDefault(emptyList()).forEach {
                pool.putIfAbsent(it.title + "|" + it.artist, it)
            }
        }
        if (pool.isEmpty()) return emptyList()
        val all = pool.values.toMutableList()
        dailyRefreshCounter++
        // 用 counter 做种子，保证每次 shuffle 结果不同
        val rnd = java.util.Random(dailyRefreshCounter * 31L)
        all.shuffle(rnd)
        // 如果池子 > limit，用 counter 做偏移，保证每次结果更分散
        val offset = if (all.size > limit * 2) (dailyRefreshCounter * limit) % all.size else 0
        val rotated = if (offset > 0) {
            val head = all.subList(offset, all.size)
            val tail = all.subList(0, offset)
            (head + tail).toMutableList()
        } else all
        return rotated.take(limit)
    }

    /** 绕过缓存直接拉榜单（用于每日推荐手动刷新） */
    private fun chartSongsFresh(chartId: Int, limit: Int): List<Song> {
        // 临时清缓存强制刷新
        chartCache.remove(chartId)
        return chartSongs(chartId, limit)
    }
}
