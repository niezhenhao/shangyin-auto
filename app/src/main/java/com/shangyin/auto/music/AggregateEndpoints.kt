package com.shangyin.auto.music

import android.content.Context
import org.json.JSONArray

/**
 * v4.3.3 轨道A（上音内置音源）聚合端点配置。
 *
 * 设计要点：
 * 1. 每个通道都可以配置多个端点：列表第一个为主用，其余为备用；
 * 2. 取流/搜索时按顺序尝试，某个端点失败立即切到下一个，并把失败原因带出去；
 * 3. 配置持久化在独立 SharedPreferences 中，UI 可改可重置，默认值来自 v1.2.0 脚本里已实测可用的端点。
 */
object AggregateEndpoints {

    const val CH_KW_SEARCH = "kw_search"
    const val CH_KW_RESOLVE = "kw_resolve"
    const val CH_WY_SEARCH = "wy_search"
    const val CH_WY_RESOLVE = "wy_resolve"
    const val CH_TX_SEARCH = "tx_search"
    const val CH_TX_RESOLVE = "tx_resolve"

    /** 界面展示顺序（按通道归档，与内部平台标识解耦） */
    val CHANNELS: List<String> = listOf(
        CH_KW_SEARCH, CH_KW_RESOLVE,
        CH_WY_SEARCH, CH_WY_RESOLVE,
        CH_TX_SEARCH, CH_TX_RESOLVE
    )

    private const val PREFS = "music_aggregate_endpoints_v433"

    private const val KW_UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"

    /** 默认端点：来自 v1.2.0 脚本中实测可用的接口；{kw} / {id} / {name} 为占位符 */
    // v4.3.3 双轨：每个取流通道至少配 1 个备用端点，主用端点失败自动切到下一个
    const val KW_ANTI = "http://antiserver.kuwo.cn/anti.s?type=convert_url&format=mp3&response=url&rid=MUSIC_{id}"
    const val TX_VKEY = "https://u.y.qq.com/cgi-bin/musicu.fcg?format=json&data={vkey}"

    /** QQ 官方 vkey 取流请求体：songmid 填入后整体 URL 编码替换 {vkey} 占位符 */
    fun vkeyPayload(songmid: String): String =
        "{\"req_0\":{\"module\":\"vkey.GetVkeyServer\",\"method\":\"CgiGetVkey\",\"param\":{" +
            "\"guid\":\"10000\",\"songmid\":[\"" + songmid + "\"],\"songtype\":[0],\"uin\":\"0\"," +
            "\"loginflag\":1,\"platform\":\"20\"}}}"

    val DEFAULTS: Map<String, List<String>> = mapOf(
        CH_KW_SEARCH to listOf(
            "https://search.kuwo.cn/r.s?client=kt&all={kw}&pn=0&rn=30&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1"
        ),
        CH_KW_RESOLVE to listOf(
            "https://api.music.lerd.dpdns.org/kw", KW_ANTI
        ),
        CH_WY_SEARCH to listOf(
            "https://music.163.com/api/search/get/web?s={kw}&type=1&limit=30"
        ),
        CH_WY_RESOLVE to listOf(
            "https://api.bileizhen.top/api/netease?id={id}",
            "https://music.163.com/song/media/outer/url?id={id}.mp3"
        ),
        CH_TX_SEARCH to listOf(
            "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?p=1&n=30&w={kw}&format=json&cr=1&new_json=1&aggr=1&lossless=0&catZhida=1&platform=yqq.json"
        ),
        CH_TX_RESOLVE to listOf(
            "https://api.xunhuisi.store/API/QQMusic/Song.php?name={name}&n=1", TX_VKEY
        )
    )

    /** 端点所属通道号（1/2/3），界面用「通道N」代替平台名 */
    fun channelNo(ch: String): Int = when (ch) {
        CH_KW_SEARCH, CH_KW_RESOLVE -> 1
        CH_WY_SEARCH, CH_WY_RESOLVE -> 2
        else -> 3
    }

    fun isResolve(ch: String): Boolean =
        ch == CH_KW_RESOLVE || ch == CH_WY_RESOLVE || ch == CH_TX_RESOLVE

    fun label(ch: String): String =
        "通道${channelNo(ch)} · ${if (isResolve(ch)) "取流" else "搜索"}"

    /** 平台标识（内部使用，不展示给用户） */
    fun platformOf(ch: String): String = when (ch) {
        CH_KW_SEARCH, CH_KW_RESOLVE -> "kw"
        CH_WY_SEARCH, CH_WY_RESOLVE -> "wy"
        else -> "tx"
    }

    fun searchChannelOf(platform: String): String = when (platform) {
        "kw" -> CH_KW_SEARCH
        "wy" -> CH_WY_SEARCH
        else -> CH_TX_SEARCH
    }

    fun resolveChannelOf(platform: String): String = when (platform) {
        "kw" -> CH_KW_RESOLVE
        "wy" -> CH_WY_RESOLVE
        else -> CH_TX_RESOLVE
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun endpoints(context: Context, ch: String): List<String> {
        val raw = prefs(context).getString(ch, null)
        val parsed = if (raw.isNullOrBlank()) emptyList() else runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.optString(it, "").trim() }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
        return parsed.ifEmpty { DEFAULTS[ch].orEmpty() }
    }

    fun setEndpoints(context: Context, ch: String, list: List<String>) {
        val clean = list.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) {
            prefs(context).edit().remove(ch).apply()
            return
        }
        prefs(context).edit().putString(ch, JSONArray(clean).toString()).apply()
    }

    fun addEndpoint(context: Context, ch: String, url: String) {
        val cur = endpoints(context, ch).toMutableList()
        val v = url.trim()
        if (v.isEmpty() || cur.contains(v)) return
        cur.add(v)
        setEndpoints(context, ch, cur)
    }

    fun removeEndpoint(context: Context, ch: String, url: String) {
        val cur = endpoints(context, ch).toMutableList()
        if (!cur.remove(url)) return
        setEndpoints(context, ch, cur)
    }

    fun moveUp(context: Context, ch: String, url: String) {
        val cur = endpoints(context, ch).toMutableList()
        val i = cur.indexOf(url)
        if (i <= 0) return
        val t = cur[i - 1]
        cur[i - 1] = cur[i]
        cur[i] = t
        setEndpoints(context, ch, cur)
    }

    fun reset(context: Context, ch: String) {
        prefs(context).edit().remove(ch).apply()
    }

    fun resetAll(context: Context) {
        prefs(context).edit().clear().apply()
    }

    fun summary(context: Context, ch: String): String {
        val n = endpoints(context, ch).size
        return if (n <= 1) "1 个端点" else "1 主用 + ${n - 1} 备用"
    }

    fun headersFor(ch: String): Map<String, String> = when (ch) {
        CH_KW_SEARCH -> mapOf("Referer" to "http://www.kuwo.cn/", "User-Agent" to KW_UA)
        CH_WY_SEARCH -> mapOf("Referer" to "https://music.163.com/", "User-Agent" to KW_UA)
        CH_TX_SEARCH -> mapOf("Referer" to "https://y.qq.com/", "User-Agent" to KW_UA)
        else -> mapOf("User-Agent" to KW_UA)
    }
}
