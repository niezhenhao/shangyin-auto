package com.shangyin.auto.music

import android.content.Context
import org.json.JSONObject

/**
 * v4.3.5：内置音源库。
 *
 * assets/lx/presets/ 下打包了一批经沙箱实测可正常初始化（lx.send('inited', status=true) 且声明了 sources）
 * 的 LX 音源脚本，index.json 里记录了显示名与支持的平台。
 * 用户在「音源管理 → 内置音源库」里可以按需一键导入，导入后与本地导入的 .js 音源完全等价（轨道B）。
 */
object PresetSources {

    data class Item(
        val id: String,
        val file: String,
        val name: String,
        val platforms: List<String>,
        val kb: Int
    ) {
        /** 例如：fish音源 v1.0.1 · 酷我/酷狗/QQ/网易/咪咕 */
        fun label(): String =
            name + if (platforms.isEmpty()) "" else " · " + platforms.joinToString("/") { platformLabel(it) }
    }

    private var cache: List<Item>? = null

    fun all(context: Context): List<Item> {
        cache?.let { return it }
        val parsed = runCatching { parse(context) }.getOrElse { emptyList() }
        cache = parsed
        return parsed
    }

    private fun parse(context: Context): List<Item> {
        val text = context.assets.open("lx/presets/index.json").use { it.readBytes() }
            .toString(Charsets.UTF_8)
        val root = JSONObject(text)
        val arr = root.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<Item>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val file = o.optString("file")
            if (id.isBlank() || file.isBlank()) continue
            val srcs = ArrayList<String>(4)
            o.optJSONArray("sources")?.let { a ->
                for (k in 0 until a.length()) {
                    val s = a.optString(k)
                    if (s.isNotBlank()) srcs.add(s)
                }
            }
            out.add(
                Item(
                    id = id,
                    file = file,
                    name = o.optString("name", file),
                    platforms = srcs,
                    kb = o.optInt("kb", 0)
                )
            )
        }
        return out
    }

    /** 读取某个预设脚本的字节内容，失败返回 null。 */
    fun read(context: Context, item: Item): ByteArray? = runCatching {
        context.assets.open("lx/presets/" + item.file).use { it.readBytes() }
    }.getOrNull()

    fun platformLabel(code: String): String = when (code) {
        "kw" -> "酷我"
        "kg" -> "酷狗"
        "tx" -> "QQ"
        "wy" -> "网易"
        "mg" -> "咪咕"
        "git" -> "Git"
        "local" -> "本地"
        else -> code
    }
}
