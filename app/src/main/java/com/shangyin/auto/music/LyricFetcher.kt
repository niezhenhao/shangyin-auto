package com.shangyin.auto.music

import com.shangyin.auto.util.LogBus
import org.json.JSONObject

/**
 * v4.3.3 阶段二-2：歌词兜底抓取。
 *
 * lx 脚本源取歌词可能失败（脚本未实现 lyric 动作 / 接口变更），此时按「歌名 + 歌手」
 * 走网易云公开歌词接口兜底，保证沉浸歌词页与桌面歌词有内容可显示。
 * 纯 IO 调用，必须在后台线程使用；失败一律返回 null，由界面显示占位文案。
 */
object LyricFetcher {

    private const val TAG = "LyricFetcher"
    private const val REFERER_WY = "https://music.163.com/"

    /**
     * 抓取歌词，返回 Pair(原文 LRC, 译文 LRC)；拿不到返回 null。
     * 优先按平台 id 直取（网易云歌曲自带 songId），否则按「标题 歌手」搜索后取首个命中。
     */
    fun fetch(song: Song): Pair<String, String>? {
        if (!song.localUri.isNullOrBlank()) return null
        val directId = wyIdOf(song)
        if (directId.isNotBlank()) {
            byId(directId)?.let { return it }
        }
        val keyword = listOf(song.title, song.artist)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()
        if (keyword.isBlank()) return null
        val id = search(keyword) ?: return null
        return byId(id)
    }

    /** 网易云歌曲 id：A 轨网易搜索结果在 extra["songId"]，B 轨脚本源在 extra 里也可能带 */
    private fun wyIdOf(song: Song): String {
        val platform = song.extra["source"].orEmpty()
            .ifBlank { song.extra["platform"].orEmpty() }
            .ifBlank { song.platform.orEmpty() }
        if (platform != "wy") return ""
        val id = song.extra["songId"].orEmpty().ifBlank { song.extra["id"].orEmpty() }
        if (id.isNotBlank() && id.all { it.isDigit() }) return id
        val raw = song.id.substringAfter("wy_", "")
        return if (raw.isNotBlank() && raw.all { it.isDigit() }) raw else ""
    }

    private fun search(keyword: String): String? {
        return runCatching {
            val url = "https://music.163.com/api/search/get/web?s=" + HttpUtil.enc(keyword) + "&type=1&limit=5"
            val resp = HttpUtil.get(url, mapOf("Referer" to REFERER_WY), 12000)
            if (resp.statusCode !in 200..299) return null
            val body = resp.body.trim()
            if (!body.startsWith("{")) return null
            val songs = JSONObject(body).optJSONObject("result")?.optJSONArray("songs") ?: return null
            for (i in 0 until songs.length()) {
                val o = songs.optJSONObject(i) ?: continue
                val name = o.optString("name", "")
                if (name.isBlank()) continue
                val id = o.optLong("id", 0L)
                if (id > 0L) return id.toString()
            }
            null
        }.getOrElse {
            LogBus.warn("[" + TAG + "] 搜索歌词失败 " + it.javaClass.simpleName)
            null
        }
    }

    private fun byId(id: String): Pair<String, String>? {
        return runCatching {
            val url = "https://music.163.com/api/song/lyric?id=" + id + "&lv=1&kv=1&tv=-1"
            val resp = HttpUtil.get(url, mapOf("Referer" to REFERER_WY), 12000)
            if (resp.statusCode !in 200..299) return null
            val body = resp.body.trim()
            if (!body.startsWith("{")) return null
            val o = JSONObject(body)
            val lrc = o.optJSONObject("lrc")?.optString("lyric", "").orEmpty()
            if (lrc.isBlank()) return null
            val tlyric = o.optJSONObject("tlyric")?.optString("lyric", "").orEmpty()
            lrc to tlyric
        }.getOrElse {
            LogBus.warn("[" + TAG + "] 获取歌词失败 " + it.javaClass.simpleName)
            null
        }
    }
}
