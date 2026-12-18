package com.shangyin.auto.music

import org.json.JSONArray
import org.json.JSONObject

/**
 * v4.3.1：洛雪音源平台搜索器。
 *
 * 洛雪自定义音源脚本通常只提供 musicUrl 换链接口（不提供 search），
 * 因此搜索结果由本类按平台（kw / kg / tx / wy）原生检索得到，
 * 再把平台标识（songmid / hash / rid / songId）完整交给脚本解析，
 * 从而让「在线导入的音源」在 App 内真正能搜到歌、点得动。
 */
object PlatformSearch {

    data class Track(
        val source: String,
        val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val extra: Map<String, String>
    )

    private const val UA_WY_REFERER = "https://music.163.com/"
    private const val UA_KG_REFERER = "https://www.kugou.com/"
    private const val UA_KW_REFERER = "http://www.kuwo.cn/"
    private const val UA_TX_REFERER = "https://y.qq.com/"

    fun search(source: String, keyword: String, limit: Int = 20): List<Track> {
        if (keyword.isBlank()) return emptyList()
        val list = runCatching {
            when (source.lowercase()) {
                "wy" -> wy(keyword, limit)
                "kg" -> kg(keyword, limit)
                "kw" -> kw(keyword, limit)
                "tx" -> tx(keyword, limit)
                else -> emptyList()
            }
        }.getOrDefault(emptyList())
        return list
    }

    // ------------------------------------------------------------------ 网易云

    private fun wy(keyword: String, limit: Int): List<Track> {
        val resp = HttpUtil.postForm(
            "https://music.163.com/api/search/get/web?csrf_token=",
            headers = mapOf("Referer" to UA_WY_REFERER),
            form = mapOf(
                "s" to keyword,
                "type" to "1",
                "offset" to "0",
                "limit" to limit.toString()
            )
        )
        if (resp.statusCode !in 200..299) return emptyList()
        val songs = JSONObject(resp.body).optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        val out = mutableListOf<Track>()
        for (i in 0 until songs.length()) {
            val o = songs.optJSONObject(i) ?: continue
            val sid = o.optString("id")
            if (sid.isBlank()) continue
            val artists = mutableListOf<String>()
            (o.optJSONArray("artists") ?: o.optJSONArray("ar"))?.let { arr ->
                for (j in 0 until arr.length()) {
                    val a = arr.optJSONObject(j)?.optString("name").orEmpty()
                    if (a.isNotBlank()) artists.add(a)
                }
            }
            val album = o.optJSONObject("album")?.optString("name")
                ?: o.optJSONObject("al")?.optString("name").orEmpty()
            out.add(
                Track(
                    source = "wy",
                    id = sid,
                    title = o.optString("name").ifBlank { "未知曲目" },
                    artist = artists.joinToString("/"),
                    album = album,
                    durationMs = o.optLong("duration"),
                    extra = mapOf("songmid" to sid, "songId" to sid, "album" to album)
                )
            )
        }
        return out
    }

    // ------------------------------------------------------------------ 酷狗

    private fun kg(keyword: String, limit: Int): List<Track> {
        val url = "https://songsearch.kugou.com/song_search_v2" +
            "?keyword=${HttpUtil.enc(keyword)}&page=1&pagesize=$limit" +
            "&platform=WebFilter&userid=-1&clientver=2000&iscorrection=1" +
            "&privilege_filter=0&filter=10&area_code=1&tag=1&identity=0&serialize=1"
        val resp = HttpUtil.get(url, mapOf("Referer" to UA_KG_REFERER), ua = HttpUtil.UA_DESKTOP)
        if (resp.statusCode !in 200..299) return emptyList()
        val lists = JSONObject(resp.body).optJSONObject("data")?.optJSONArray("lists") ?: return emptyList()
        val out = mutableListOf<Track>()
        for (i in 0 until lists.length()) {
            val o = lists.optJSONObject(i) ?: continue
            val hash = o.optString("FileHash").ifBlank { o.optString("EMixSongID") }
            if (hash.isBlank()) continue
            val singer = mutableListOf<String>()
            o.optJSONArray("Singers")?.let { arr ->
                for (j in 0 until arr.length()) {
                    arr.optJSONObject(j)?.optString("name")?.takeIf { it.isNotBlank() }?.let { singer.add(it) }
                }
            }
            val artist = singer.joinToString("/").ifBlank { o.optString("SingerName") }
            out.add(
                Track(
                    source = "kg",
                    id = hash,
                    title = o.optString("SongName").ifBlank { "未知曲目" },
                    artist = artist,
                    album = o.optString("AlbumName"),
                    durationMs = o.optLong("Duration") * 1000,
                    extra = mapOf(
                        "hash" to hash,
                        "songmid" to hash,
                        "album_id" to o.optString("AlbumID"),
                        "album" to o.optString("AlbumName")
                    )
                )
            )
        }
        return out
    }

    // ------------------------------------------------------------------ 酷我

    private fun kw(keyword: String, limit: Int): List<Track> {
        val url = "http://search.kuwo.cn/r.s?all=${HttpUtil.enc(keyword)}" +
            "&ft=music&itemset=web_2013&client=kt&pn=0&rn=$limit&rformat=json&encoding=utf8"
        val resp = HttpUtil.get(url, mapOf("Referer" to UA_KW_REFERER))
        if (resp.statusCode !in 200..299 || resp.body.isBlank()) return emptyList()
        // 该接口返回单引号伪 JSON：先定位 abslist 数组并按 "},{" 切分成单曲块，再逐块取值
        val body = resp.body
        val start = body.indexOf("'abslist':[")
        val arrayText = if (start >= 0) body.substring(start + 11) else body
        val ridRegex = Regex("'MUSICRID':'MUSIC_(\\d+)'")
        val out = mutableListOf<Track>()
        for (block in arrayText.split("},{")) {
            val rid = ridRegex.find(block)?.groupValues?.get(1) ?: continue
            val name = unescape(field(block, "NAME"))
            if (name.isBlank()) continue
            val artist = unescape(field(block, "ARTIST"))
            val album = unescape(field(block, "ALBUM"))
            val dur = field(block, "DURATION").toLongOrNull() ?: 0L
            out.add(
                Track(
                    source = "kw",
                    id = rid,
                    title = name,
                    artist = artist,
                    album = album,
                    durationMs = dur * 1000,
                    extra = mapOf("rid" to rid, "songmid" to rid, "album" to album)
                )
            )
            if (out.size >= limit) break
        }
        return out
    }

    private fun field(block: String, key: String): String {
        val m = Regex("'$key':'([^']*)'").find(block) ?: return ""
        return m.groupValues[1]
    }

    /** 酷我接口会返回 &nbsp;、\u0026、HTML 实体等转义，统一还原成可读文本 */
    private fun unescape(raw: String): String {
        var s = raw.replace('\u00A0', ' ').replace("&nbsp;", " ")
        s = s.replace("\\\\u0026", "&").replace("\\u0026", "&")
        s = s.replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        return s.trim()
    }

    // ------------------------------------------------------------------ QQ 音乐

    private fun tx(keyword: String, limit: Int): List<Track> {
        val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp" +
            "?p=1&n=$limit&w=${HttpUtil.enc(keyword)}&format=json&cr=1&new_json=1&aggr=1&lossless=0"
        val resp = HttpUtil.get(url, mapOf("Referer" to UA_TX_REFERER), ua = HttpUtil.UA_DESKTOP)
        if (resp.statusCode !in 200..299) return emptyList()
        val lists = JSONObject(resp.body).optJSONObject("data")
            ?.optJSONObject("song")?.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<Track>()
        for (i in 0 until lists.length()) {
            val o = lists.optJSONObject(i) ?: continue
            val mid = o.optString("mid").ifBlank { o.optString("songmid") }
            if (mid.isBlank()) continue
            val singer = mutableListOf<String>()
            o.optJSONArray("singer")?.let { arr ->
                for (j in 0 until arr.length()) {
                    arr.optJSONObject(j)?.optString("name")?.takeIf { it.isNotBlank() }?.let { singer.add(it) }
                }
            }
            val album = o.optJSONObject("album")?.optString("name").orEmpty()
                .ifBlank { o.optString("albumname") }
            out.add(
                Track(
                    source = "tx",
                    id = mid,
                    title = o.optString("name").ifBlank { o.optString("songname") }.ifBlank { "未知曲目" },
                    artist = singer.joinToString("/"),
                    album = album,
                    durationMs = o.optLong("interval") * 1000,
                    extra = mapOf("songmid" to mid, "album" to album)
                )
            )
        }
        return out
    }

    /** 供 UI 展示平台名 */
    fun platformName(source: String): String = when (source.lowercase()) {
        "kw" -> "酷我"
        "kg" -> "酷狗"
        "tx" -> "QQ音乐"
        "wy" -> "网易云"
        "mg" -> "咪咕"
        else -> source.uppercase()
    }
}
