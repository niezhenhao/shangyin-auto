package com.shangyin.auto.music

import org.json.JSONObject

/**
 * v4.3.1：洛雪音源在线导入清单（与 pdone/lx-music-source README 的「在线导入」一节保持一致）。
 *
 * 每条同时给出 GitHub 原始链接与 gh-proxy 加速链接，UI 同屏展示，导入失败自动回退加速链接。
 */
object OnlineCatalog {

    data class Entry(
        /** README 中的锚点 id，如 changqing */
        val key: String,
        /** 中文名称，如 华语常青 */
        val title: String,
        /** 目录名（与 key 一致） */
        val path: String
    ) {
        val rawUrl: String
            get() = "https://raw.githubusercontent.com/pdone/lx-music-source/main/$path/latest.js"

        val proxyUrl: String
            get() = "https://gh-proxy.org/raw.githubusercontent.com/pdone/lx-music-source/main/$path/latest.js"

        /** 备用加速域名，主加速失败时逐个回退 */
        val fallbackUrls: List<String>
            get() = listOf(
                "https://gh.llkk.cc/https://raw.githubusercontent.com/pdone/lx-music-source/main/$path/latest.js",
                "https://github.moeyy.xyz/https://raw.githubusercontent.com/pdone/lx-music-source/main/$path/latest.js",
                "https://ghproxy.net/https://raw.githubusercontent.com/pdone/lx-music-source/main/$path/latest.js",
                "https://ghproxy.cn/https://raw.githubusercontent.com/pdone/lx-music-source/main/$path/latest.js"
            )
    }

    val entries: List<Entry> = listOf(
        Entry("changqing", "华语常青", "changqing"),
        Entry("feichangdao", "飞长道", "feichangdao"),
        Entry("fish", "鱼类", "fish"),
        Entry("flower", "花", "flower"),
        Entry("grass", "草", "grass"),
        Entry("helloworld", "HelloWorld", "helloworld"),
        Entry("huanyin", "幻音", "huanyin"),
        Entry("huibq", "汇宝琴", "huibq"),
        Entry("hyw", "鸿运屋", "hyw"),
        Entry("jiexiang", "杰翔", "jiexiang"),
        Entry("juhe", "聚合API", "juhe"),
        Entry("qdy", "QDY", "qdy"),
        Entry("qingliang", "清凉", "qingliang"),
        Entry("suyin", "苏音", "suyin"),
        Entry("xinghai", "星海", "xinghai"),
        Entry("xinglan", "星蓝", "xinglan"),
        Entry("yuningxi", "雨凝曦", "yuningxi")
    )

    fun find(key: String): Entry? = entries.firstOrNull { it.key == key }
}

/**
 * v4.3.1：音源可用性状态。
 */
data class SourceHealth(
    val sourceId: String,
    val name: String,
    val status: Status,
    val detail: String,
    val updatedAt: Long
) {
    enum class Status(val label: String) {
        OK("可用"),
        WARN("异常"),
        FAIL("失效")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", sourceId)
        put("name", name)
        put("status", status.name)
        put("detail", detail)
        put("updatedAt", updatedAt)
    }

    companion object {
        fun fromJson(o: JSONObject): SourceHealth = SourceHealth(
            sourceId = o.optString("id"),
            name = o.optString("name"),
            status = runCatching { Status.valueOf(o.optString("status")) }.getOrDefault(Status.WARN),
            detail = o.optString("detail"),
            updatedAt = o.optLong("updatedAt")
        )
    }
}
